package owner

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"regexp"
	"strings"
	"unicode"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
)

// AndroidHerDeliveryLimit matches Her's immutable sent-copy size limit.
const AndroidHerDeliveryLimit = 100 << 20
const androidHerImageReadLimit = 8 << 20

var (
	mobileDeliveryBot  = regexp.MustCompile(`^[A-Za-z0-9_-]{1,64}$`)
	mobileDeliveryHash = regexp.MustCompile(`^[0-9a-f]{64}$`)
)

// AndroidHerDelivery identifies one send and the immutable bytes recorded for it.
type AndroidHerDelivery struct {
	Owner, Machine, Bot, Session, Call, Snapshot, Name, SHA256 string
	Size                                                       uint64
}

// MobileHerDeliveryImageTarget additionally binds an inline read to the
// mobile connection on which this message was opened.
type MobileHerDeliveryImageTarget struct {
	AndroidHerDelivery
	Device     string
	Connection string
}

func (r AndroidHerDelivery) valid() bool {
	if !screenID(r.Owner, 'o') || !screenID(r.Machine, 'm') || !mobileDeliveryBot.MatchString(r.Bot) ||
		!mobileDeliveryHash.MatchString(r.SHA256) || r.Size > AndroidHerDeliveryLimit ||
		!deliveryText(r.Session, 128) || !deliveryText(r.Call, 256) || !deliveryText(r.Name, 720) ||
		strings.ContainsAny(r.Name, `/\`) || !deliveryText(r.Snapshot, 4096) {
		return false
	}
	path := strings.ReplaceAll(r.Snapshot, `\`, "/")
	if len(path) >= 3 && path[1:3] == ":/" &&
		(path[0] >= 'a' && path[0] <= 'z' || path[0] >= 'A' && path[0] <= 'Z') {
		path = path[2:]
	} else if path != r.Snapshot {
		return false
	}
	if !strings.HasPrefix(path, "/") || strings.Contains(path, ":") {
		return false
	}
	for _, part := range strings.Split(path[1:], "/") {
		if part == "" || part == "." || part == ".." {
			return false
		}
	}
	return strings.HasSuffix(path, "/bots/"+r.Bot+"/sent/"+r.SHA256+"/"+r.Name)
}

func deliveryText(s string, max int) bool {
	return s != "" && len(s) <= max && strings.TrimSpace(s) == s && !strings.ContainsFunc(s, func(r rune) bool {
		return unicode.IsControl(r) || unicode.In(r, unicode.Cf, unicode.Zl, unicode.Zp)
	})
}

// DownloadAndroidHerDelivery verifies that the current trusted workspace's
// machine recorded this send, then streams and verifies the content.
// The caller must discard dst unless this method succeeds.
func (d *Device) DownloadAndroidHerDelivery(ctx context.Context, req AndroidHerDelivery, dst io.Writer) error {
	if !req.valid() {
		return connect.NewError(connect.CodeInvalidArgument, errors.New("invalid sent file"))
	}
	o := d.owner()
	active := func() bool { return ctx.Err() == nil && d.screenOwnerActive(o, req.Owner) }
	inactive := connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
	if !active() {
		return inactive
	}
	h, err := o.herOn(ctx, req.Machine)
	if err != nil {
		return err
	}
	return readAndroidHerDelivery(ctx, req, h, active, dst)
}

// ReadMobileHerDeliveryImage reads the exact sent copy over the live Her
// transport. Inline thumbnails do not share the user's staged export slot.
func (d *Device) ReadMobileHerDeliveryImage(ctx, lease context.Context, target MobileHerDeliveryImageTarget) ([]byte, error) {
	req := target.AndroidHerDelivery
	if !req.valid() || req.Size == 0 {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid sent image"))
	}
	if req.Size > androidHerImageReadLimit {
		return nil, connect.NewError(connect.CodeResourceExhausted, errors.New("sent image is too large"))
	}
	scope, active, err := d.boundMobileHerReview(ctx, lease, MobileHerReviewTarget{
		Owner: req.Owner, Device: target.Device, Machine: req.Machine, Bot: req.Bot,
		Connection: target.Connection, Session: req.Session,
	})
	if err != nil {
		return nil, err
	}
	readCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	defer context.AfterFunc(scope.ctx, cancel)()
	var body bytes.Buffer
	if err := readAndroidHerDelivery(readCtx, req, scope.host, active, &body); err != nil {
		return nil, err
	}
	data := body.Bytes()
	if attachmentImageMIME(data) == "" || !active() {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the sent image could not be verified"))
	}
	return data, nil
}

func readAndroidHerDelivery(ctx context.Context, req AndroidHerDelivery, h herMachine, active func() bool, dst io.Writer) error {
	inactive := connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
	if !active() {
		return inactive
	}
	if err := req.confirm(ctx, h); err != nil {
		return err
	}
	if !active() {
		return inactive
	}
	hash := sha256.New()
	write := io.MultiWriter(dst, hash)
	started, remaining := false, req.Size
	err := h.HerDownload(ctx, &herv1.DownloadRequest{BotId: req.Bot, Path: req.Snapshot}, func(piece *herv1.DownloadResponse) error {
		if !active() {
			return inactive
		}
		switch p := piece.GetPart().(type) {
		case *herv1.DownloadResponse_Start:
			if started || p.Start == nil || p.Start.GetName() != req.Name || p.Start.GetSize() != req.Size {
				return errors.New("the sent file metadata changed")
			}
			started = true
		case *herv1.DownloadResponse_Data:
			if !started || uint64(len(p.Data)) > remaining {
				return errors.New("the sent file length changed")
			}
			if _, err := write.Write(p.Data); err != nil {
				return err
			}
			remaining -= uint64(len(p.Data))
		default:
			return errors.New("unknown sent file stream frame")
		}
		return nil
	})
	if err != nil {
		return err
	}
	if !active() {
		return inactive
	}
	if !started || remaining != 0 || hex.EncodeToString(hash.Sum(nil)) != req.SHA256 {
		return connect.NewError(connect.CodeFailedPrecondition, errors.New("the sent file is incomplete or failed its integrity check"))
	}
	return nil
}

func (r AndroidHerDelivery) confirm(ctx context.Context, h herMachine) error {
	query := struct {
		Bot    string `json:"bot_id"`
		Query  string `json:"query"`
		Limit  int    `json:"limit"`
		Before uint64 `json:"before,omitempty"`
	}{Bot: r.Bot, Query: r.Name, Limit: 30}
	for range 10 {
		var page struct {
			Next  uint64
			Files []struct {
				Name     string
				Versions []struct {
					Session  string `json:"session_id"`
					Call     string `json:"call_id"`
					Snapshot string
					SHA256   string
					Size     *uint64
				}
			}
		}
		params, _ := json.Marshal(query)
		res, err := h.HerCall(ctx, &herv1.CallRequest{
			Request: &herv1.Request{Method: "deliveries/list", Params: params},
		})
		if err != nil {
			return err
		}
		data, err := herResult(res.GetResponse())
		if err != nil {
			return err
		}
		if len(data) > 4<<20 || json.Unmarshal(data, &page) != nil {
			return errors.New("could not verify the sent file record")
		}
		for _, file := range page.Files {
			if file.Name != r.Name {
				continue
			}
			for _, version := range file.Versions {
				if version.Session == r.Session && version.Call == r.Call && version.Snapshot == r.Snapshot &&
					version.SHA256 == r.SHA256 && version.Size != nil && *version.Size == r.Size {
					return nil
				}
			}
		}
		if page.Next == 0 || query.Before != 0 && page.Next >= query.Before {
			break
		}
		query.Before = page.Next
	}
	return connect.NewError(connect.CodeNotFound, errors.New("the recorded sent version is no longer listed"))
}
