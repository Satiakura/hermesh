package owner

import (
	"errors"
	"sync"

	screenv1 "github.com/hermeshai/hermesh/gen/go/hermesh/screen/v1"
)

const (
	screenInputsMax  = 24
	screenInputBytes = 128 << 10
)

var errScreenInputLost = errors.New("remote input stopped")

// ScreenInput is one validated Android input event, already encoded for the
// host. Button metadata lets the transport close safely if it loses a drag.
type ScreenInput struct {
	Data   []byte
	Move   bool
	Button screenv1.MouseButton
	Down   bool
}

// ScreenControls is the mailbox for one explicitly interactive mobile screen.
// Local activation can only narrow the host's current permission.
type ScreenControls struct {
	mu            sync.Mutex
	ready         chan struct{}
	queue         []ScreenInput
	bytes         int
	held          uint8
	active        bool
	connected     bool
	everConnected bool
	permitted     bool
	failed        bool
}

func NewScreenControls() *ScreenControls { return &ScreenControls{ready: make(chan struct{}, 1)} }

func (c *ScreenControls) SetActive(active bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.active = active
	if !active {
		c.discardLocked()
	}
}

func (c *ScreenControls) Allowed() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.allowedLocked()
}

func (c *ScreenControls) allowedLocked() bool {
	return c.active && c.connected && c.permitted && !c.failed
}

func (c *ScreenControls) connection(connected bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.connected = connected
	if connected {
		c.everConnected = true
	} else {
		c.permitted = false
		c.discardLocked()
	}
}

func (c *ScreenControls) permission(allowed bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	// The first State can arrive just before the first connection callback.
	// A disconnected stream that has already connected needs fresh State.
	c.permitted = allowed && (c.connected || !c.everConnected)
	if !c.permitted {
		c.discardLocked()
	}
}

func (c *ScreenControls) discardLocked() {
	for _, input := range c.queue {
		clear(input.Data)
	}
	clear(c.queue)
	c.queue = c.queue[:0]
	c.bytes = 0
	if c.held != 0 {
		// Don't synthesize an input after permission loss. Closing the host
		// session makes its helper release outstanding buttons.
		c.failed = true
		c.wake()
	}
}

func (c *ScreenControls) Submit(input ScreenInput) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	if !c.allowedLocked() || len(input.Data) == 0 || len(input.Data) > screenInputBytes {
		return false
	}
	last := len(c.queue) - 1
	if last >= 0 && input.Move && c.queue[last].Move {
		size := c.bytes + len(input.Data) - len(c.queue[last].Data)
		if size > screenInputBytes {
			return false
		}
		c.bytes = size
		c.queue[last] = input
		return true
	}
	if len(c.queue) >= screenInputsMax || c.bytes+len(input.Data) > screenInputBytes {
		if !input.Move {
			c.failed = true
			c.discardLocked()
			c.wake()
		}
		return false
	}
	c.queue = append(c.queue, input)
	c.bytes += len(input.Data)
	c.wake()
	return true
}

func (c *ScreenControls) dispatch(send func(ScreenInput) error) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.failed {
		return errScreenInputLost
	}
	if !c.allowedLocked() || len(c.queue) == 0 {
		return nil
	}
	input := c.queue[0]
	c.queue[0], c.queue = ScreenInput{}, c.queue[1:]
	c.bytes -= len(input.Data)
	if err := send(input); err != nil && !input.Move {
		c.failed = true
		c.discardLocked()
		return err
	} else if err == nil && input.Button != screenv1.MouseButton_MOUSE_BUTTON_UNSPECIFIED {
		bit := uint8(1) << input.Button
		if input.Down {
			c.held |= bit
		} else {
			c.held &^= bit
		}
	}
	if len(c.queue) != 0 {
		c.wake()
	}
	return nil
}

func (c *ScreenControls) wake() {
	select {
	case c.ready <- struct{}{}:
	default:
	}
}
