package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	"github.com/hermeshai/hermesh/internal/owner"
)

const mobileHerLiveBrowserUnavailable = "This Her browser request is no longer available. Reopen it from the conversation."

func mobileHerLiveBrowserJSON(body []byte, limit int, dest any) bool {
	if len(body) > limit || !utf8.Valid(body) {
		return false
	}
	decoder := json.NewDecoder(bytes.NewReader(body))
	decoder.DisallowUnknownFields()
	return decoder.Decode(dest) == nil && decoder.Decode(new(any)) == io.EOF
}

func (c *Core) openHerLiveBrowser(body []byte) int64 {
	lease := c.mobileForegroundLease()
	ctx, cancel := context.WithCancel(context.Background())
	s := &ffiStream{cancel: cancel, frames: make(chan ffiFrame, 3), closed: make(chan struct{}), mobileHerHistory: true}
	c.streamsMu.Lock()
	c.nextID++
	id := c.nextID
	if c.streams == nil {
		c.streams = map[int64]*ffiStream{}
	}
	c.streams[id] = s
	c.streamsMu.Unlock()
	go func() {
		defer close(s.frames)
		defer s.liveBrowser.Store(nil)
		var request struct {
			owner.MobileHerLiveBrowserTarget
			Tab *string `json:"tab"`
		}
		decoded := mobileHerLiveBrowserJSON(body, 3072, &request)
		target := request.MobileHerLiveBrowserTarget
		if request.Tab != nil {
			target.Tab = *request.Tab
		}
		if !decoded || !target.Valid() || request.Tab != nil && target.Tab == "" {
			s.push(ffiFrame{errCode: "invalid_argument", errMsg: "Open a pending Her browser request from the conversation."})
			return
		}
		if lease == nil || lease.Err() != nil {
			s.push(ffiFrame{errCode: "unavailable", errMsg: mobileHerLiveBrowserUnavailable})
			return
		}
		err := c.o.OpenMobileHerLiveBrowser(ctx, lease, target, func(view *owner.MobileHerLiveBrowser) error {
			data, _ := json.Marshal(struct {
				Type string `json:"type"`
				owner.MobileHerLiveBrowserOpened
			}{"opened", view.Opened})
			s.liveBrowser.Store(view)
			if !s.push(ffiFrame{payload: data}) {
				return context.Canceled
			}
			return nil
		}, func(frame owner.MobileHerLiveBrowserFrame) error {
			// A stalled UI should drop images, leaving space for the terminal event.
			if len(s.frames) >= 2 {
				return nil
			}
			data, _ := json.Marshal(struct {
				Type string `json:"type"`
				owner.MobileHerLiveBrowserFrame
			}{"frame", frame})
			if !s.push(ffiFrame{payload: data}) {
				return context.Canceled
			}
			return nil
		})
		if err != nil && ctx.Err() == nil {
			code := connect.CodeOf(err)
			message := mobileHerLiveBrowserUnavailable
			if code == connect.CodeUnimplemented {
				message = "Update Her on the paired computer to open this browser request."
			}
			s.push(ffiFrame{errCode: code.String(), errMsg: message})
		}
	}()
	return id
}

func (c *Core) herLiveBrowserInput(body []byte, timeout time.Duration) ([]byte, string, string) {
	var request struct {
		Handle int64                           `json:"handle"`
		Event  owner.MobileHerLiveBrowserInput `json:"event"`
	}
	if !mobileHerLiveBrowserJSON(body, 25<<10, &request) || request.Handle <= 0 || !request.Event.Valid() {
		return nil, "invalid_argument", "This browser action is not supported."
	}
	return c.callHerLiveBrowser(request.Handle, timeout, 4*time.Second, func(ctx context.Context, view *owner.MobileHerLiveBrowser) error {
		return view.Input(ctx, request.Event)
	})
}

func (c *Core) herLiveBrowserStop(body []byte, timeout time.Duration) ([]byte, string, string) {
	var request struct {
		Handle int64 `json:"handle"`
	}
	if !mobileHerLiveBrowserJSON(body, 128, &request) || request.Handle <= 0 {
		return nil, "invalid_argument", "Open a pending Her browser request from the conversation."
	}
	return c.callHerLiveBrowser(request.Handle, timeout, 6*time.Second, func(ctx context.Context, view *owner.MobileHerLiveBrowser) error {
		return view.Stop(ctx)
	})
}

func (c *Core) callHerLiveBrowser(handle int64, timeout, limit time.Duration,
	call func(context.Context, *owner.MobileHerLiveBrowser) error,
) ([]byte, string, string) {
	c.streamsMu.Lock()
	stream := c.streams[handle]
	c.streamsMu.Unlock()
	if stream == nil {
		return nil, "failed_precondition", mobileHerLiveBrowserUnavailable
	}
	view := stream.liveBrowser.Load()
	if view == nil {
		return nil, "failed_precondition", mobileHerLiveBrowserUnavailable
	}
	if timeout <= 0 || timeout > limit {
		timeout = limit
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	if err := call(ctx, view); err != nil {
		return nil, connect.CodeOf(err).String(), mobileHerLiveBrowserUnavailable
	}
	return []byte("{}"), "", ""
}
