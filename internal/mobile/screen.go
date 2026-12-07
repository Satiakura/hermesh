package mobile

import (
	"context"
	"errors"
	"sync"

	"connectrpc.com/connect"

	"github.com/hermeshai/hermesh/internal/owner"
	"github.com/hermeshai/hermesh/internal/screen"
)

const (
	maxScreenPackets = 12
	maxScreenBytes   = 8 << 20
	maxScreenVideo   = 4 << 20
)

type screenPackets struct {
	id        int64
	ctx       context.Context
	cancel    context.CancelFunc
	wake      chan struct{}
	keyframes chan struct{}
	controls  *owner.ScreenControls

	mu      sync.Mutex
	queue   [][]byte
	bytes   int
	needKey bool
	ended   bool
	err     error
}

// OpenScreen starts authorization and the selected transport off the
// caller's thread. Only one screen can be open in the mobile frontend.
func (c *Core) OpenScreen(ownerID, machine string, interactive bool) (int64, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.cancel == nil || c.screenTransition != 0 {
		return 0, connect.NewError(connect.CodeFailedPrecondition, errors.New("the workspace is not in front"))
	}
	c.closeScreenLocked()
	c.nextScreenID++
	ctx, cancel := context.WithCancel(context.Background())
	s := &screenPackets{
		id: c.nextScreenID, ctx: ctx, cancel: cancel,
		wake: make(chan struct{}, 1), keyframes: make(chan struct{}, 1), needKey: true,
	}
	if interactive {
		s.controls = owner.NewScreenControls()
	}
	c.screen = s
	go func() {
		defer cancel()
		err := c.o.MobileScreen(ctx, ownerID, machine, s.keyframes, s.controls, s.push)
		s.mu.Lock()
		s.ended, s.err = true, err
		s.remove(screen.KindVideo)
		s.remove(screen.KindClipboard)
		s.mu.Unlock()
		signalScreen(s.wake)
	}()
	return s.id, nil
}

// NextScreenPacket waits for one packet: a kind byte and its payload. A nil
// packet is a closed stream. The caller must run it away from the UI thread.
func (c *Core) NextScreenPacket(id int64) ([]byte, error) {
	s := c.findScreen(id)
	if s == nil {
		return nil, nil
	}
	for {
		s.mu.Lock()
		if len(s.queue) > 0 {
			packet := s.queue[0]
			s.queue[0], s.queue = nil, s.queue[1:]
			s.bytes -= len(packet)
			s.mu.Unlock()
			if packet[0] == byte(screen.KindClipboard) && (s.controls == nil || !s.controls.Allowed()) {
				continue
			}
			return packet, nil
		}
		ended, err := s.ended, s.err
		s.mu.Unlock()
		if ended {
			c.CloseScreen(id)
			return nil, err
		}
		select {
		case <-s.wake:
		case <-s.ctx.Done():
			// Natural closure marks ended and may have a last status/error.
			if c.findScreen(id) == nil {
				return nil, nil
			}
		}
	}
}

func (c *Core) findScreen(id int64) *screenPackets {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.screen != nil && c.screen.id == id {
		return c.screen
	}
	return nil
}

func (c *Core) CloseScreen(id int64) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.screen != nil && c.screen.id == id {
		c.closeScreenLocked()
	}
}

func (c *Core) closeScreenLocked() {
	if c.screen == nil {
		return
	}
	s := c.screen
	c.screen = nil
	s.cancel()
	if s.controls != nil {
		s.controls.SetActive(false)
	}
	s.mu.Lock()
	s.queue, s.bytes = nil, 0
	s.mu.Unlock()
}

// SetScreenInputActive is the frontend's local foreground/visibility gate.
// It never opens a screen, grants host permission, or sends a host event.
func (c *Core) SetScreenInputActive(id int64, active bool) {
	if s := c.findScreen(id); s != nil && s.controls != nil && s.ctx.Err() == nil {
		s.controls.SetActive(active)
		if !active {
			s.mu.Lock()
			s.remove(screen.KindClipboard)
			s.mu.Unlock()
		}
	}
}

// SendScreenInput queues only one typed input for an active interactive
// stream. A true result means accepted locally, never delivered or replayed.
func (c *Core) SendScreenInput(id int64, body []byte) bool {
	s := c.findScreen(id)
	if s == nil || s.controls == nil || !s.controls.Allowed() || s.ctx.Err() != nil {
		return false
	}
	input, ok := decodeScreenInput(body)
	return ok && s.ctx.Err() == nil && s.controls.Submit(input)
}

// RequestScreenKeyframe is a decoder recovery request, never a host input.
func (c *Core) RequestScreenKeyframe(id int64) {
	if s := c.findScreen(id); s != nil {
		s.mu.Lock()
		s.remove(screen.KindVideo)
		s.needKey = true
		s.mu.Unlock()
		signalScreen(s.keyframes)
	}
}

func (s *screenPackets) push(kind screen.Kind, data []byte) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.ended || s.ctx.Err() != nil {
		return
	}
	switch kind {
	case screen.KindVideo:
		if len(data) <= screen.VideoHeader {
			return
		}
		if len(data) > maxScreenVideo || len(s.queue) >= maxScreenPackets || s.bytes+len(data)+1 > maxScreenBytes {
			s.remove(screen.KindVideo)
			s.needKey = true
			signalScreen(s.keyframes)
		}
		if len(data) > maxScreenVideo || s.needKey && data[0]&1 == 0 {
			return
		}
		s.needKey = false
	case screen.KindFormat, screen.KindState, screen.KindStatus:
		if kind != screen.KindFormat && s.controls != nil && !s.controls.Allowed() {
			s.remove(screen.KindClipboard)
		}
		if len(data) > 16<<10 {
			return
		}
		s.remove(kind) // only the newest update of each kind is useful
		if kind == screen.KindFormat || len(s.queue) >= maxScreenPackets || s.bytes+len(data)+1 > maxScreenBytes {
			s.remove(screen.KindVideo)
			s.needKey = true
			signalScreen(s.keyframes)
		}
	case screen.KindClipboard:
		if s.controls == nil || !s.controls.Allowed() || len(data) > MaxScreenInputJSON {
			return
		}
		s.remove(kind)
		if len(s.queue) >= maxScreenPackets || s.bytes+len(data)+1 > maxScreenBytes {
			return
		}
	default:
		return
	}
	packet := make([]byte, 1+len(data))
	packet[0] = byte(kind)
	copy(packet[1:], data)
	s.queue = append(s.queue, packet)
	s.bytes += len(packet)
	signalScreen(s.wake)
}

// remove drops pending packets of a single kind; callers hold s.mu.
func (s *screenPackets) remove(kind screen.Kind) {
	kept := s.queue[:0]
	for _, packet := range s.queue {
		if packet[0] == byte(kind) {
			s.bytes -= len(packet)
		} else {
			kept = append(kept, packet)
		}
	}
	clear(s.queue[len(kept):])
	s.queue = kept
}

func signalScreen(ch chan struct{}) {
	select {
	case ch <- struct{}{}:
	default:
	}
}
