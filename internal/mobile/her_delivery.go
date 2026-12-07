package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"os"
	"path/filepath"
	"strings"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	"github.com/hermeshai/hermesh/internal/owner"
)

type mobileDeliveryOp struct {
	id     string
	cancel context.CancelFunc
	path   string // assigned only after the file has been verified and closed
	expiry *time.Timer
}

func cleanHerDeliveryStages(dir string) {
	entries, _ := os.ReadDir(dir)
	for _, entry := range entries {
		if !entry.IsDir() && strings.HasPrefix(entry.Name(), "sent-") {
			_ = os.Remove(filepath.Join(dir, entry.Name()))
		}
	}
}

func (c *Core) closeHerDeliveryLocked() {
	if op := c.herDelivery; op != nil {
		c.herDelivery = nil
		op.cancel()
		if op.expiry != nil {
			op.expiry.Stop()
		}
		if op.path != "" {
			_ = os.Remove(op.path)
		}
	}
}

func (c *Core) herDeliveryRequest(method string, raw []byte) ([]byte, string, string) {
	var req struct {
		ID string
		owner.AndroidHerDelivery
	}
	if len(raw) > 8192 || json.Unmarshal(raw, &req) != nil || !connectorOperationID.MatchString(req.ID) {
		return nil, "invalid_argument", "Invalid sent file request."
	}
	c.mu.Lock()
	if method == "AndroidHerDeliveryRelease" {
		c.herDeliveryEnded = req.ID
		if c.herDelivery != nil && c.herDelivery.id == req.ID {
			c.closeHerDeliveryLocked()
		}
		c.mu.Unlock()
		return []byte("{}"), "", ""
	}
	if c.herDelivery != nil || c.herDeliveryDir == "" || c.cancel == nil || c.screenTransition != 0 ||
		req.ID == c.herDeliveryEnded {
		c.mu.Unlock()
		return nil, "failed_precondition", "The selected workspace is not ready for this export."
	}
	ctx, cancel := context.WithTimeout(context.Background(), 120*time.Second)
	defer cancel()
	op := &mobileDeliveryOp{id: req.ID, cancel: cancel}
	c.herDelivery = op
	c.mu.Unlock()
	ready := false
	defer func() {
		c.mu.Lock()
		if !ready && c.herDelivery == op {
			c.closeHerDeliveryLocked()
		}
		c.mu.Unlock()
	}()
	if err := os.MkdirAll(c.herDeliveryDir, 0700); err != nil {
		return nil, "internal", "Could not prepare temporary storage for this file."
	}
	f, err := os.CreateTemp(c.herDeliveryDir, "sent-")
	if err != nil {
		return nil, "internal", "Could not prepare temporary storage for this file."
	}
	defer func() {
		if !ready {
			_ = os.Remove(f.Name())
		}
	}()
	err = c.o.DownloadAndroidHerDelivery(ctx, req.AndroidHerDelivery, f)
	closeErr := f.Close()
	if err != nil || closeErr != nil || ctx.Err() != nil {
		return nil, "failed_precondition", "Could not verify the complete sent version."
	}
	c.mu.Lock()
	if c.herDelivery != op {
		c.mu.Unlock()
		return nil, "cancelled", "This export has ended."
	}
	op.path = f.Name()
	op.expiry = time.AfterFunc(10*time.Minute, func() {
		c.mu.Lock()
		if c.herDelivery == op {
			c.closeHerDeliveryLocked()
		}
		c.mu.Unlock()
	})
	ready = true
	c.mu.Unlock()
	result, _ := json.Marshal(map[string]string{"path": f.Name()})
	return result, "", ""
}

func (c *Core) herDeliveryImageRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var target owner.MobileHerDeliveryImageTarget
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 8192 || !utf8.Valid(input) || decoder.Decode(&target) != nil ||
		decoder.Decode(new(any)) != io.EOF || target.Device == "" || target.Connection == "" {
		return nil, "invalid_argument", "A trusted Her image reference is required."
	}
	lease := c.mobileForegroundLease()
	if lease == nil || lease.Err() != nil {
		return nil, "unavailable", "The workspace is paused or changing."
	}
	if timeout <= 0 || timeout > 30*time.Second {
		timeout = 30 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	// The local binary reply avoids another encoded copy of the image.
	body, err := c.o.ReadMobileHerDeliveryImage(ctx, lease, target)
	if err != nil {
		return nil, connect.CodeOf(err).String(), "Could not verify the sent image."
	}
	if ctx.Err() != nil {
		return nil, "unavailable", "The workspace is paused or changing."
	}
	return body, "", ""
}
