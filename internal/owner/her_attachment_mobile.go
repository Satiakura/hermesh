package owner

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	"google.golang.org/protobuf/proto"
)

type MobileHerAttachment struct {
	StageID string `json:"stageId"`
	Name    string `json:"name"`
	Kind    string `json:"kind"`
	Size    int64  `json:"size"`
	SHA256  string `json:"sha256"`
}

type MobileHerAttachedSend struct {
	MobileHerQuotedSend
	Attachments []MobileHerAttachment `json:"attachments"`
}

func (send MobileHerAttachedSend) Valid() bool {
	if !send.MobileHerQuotedSend.valid(true) || len(send.Attachments) == 0 || len(send.Attachments) > 8 {
		return false
	}
	var total, photos int64
	seen := make(map[string]bool, len(send.Attachments))
	for _, a := range send.Attachments {
		if !herAttachmentHex(a.StageID, 32) || seen[a.StageID] || !herAttachmentHex(a.SHA256, 64) ||
			!validHerAttachmentName(a.Name) || a.Size <= 0 || a.Size > 25<<20 {
			return false
		}
		switch a.Kind {
		case "photo":
			photos += a.Size
		case "file":
		default:
			return false
		}
		total += a.Size
		seen[a.StageID] = true
	}
	return total <= 40<<20 && photos <= herPictureMax
}

// StageScope is the Android private folder for this paired participant and
// actual Her session, not for a reusable name such as "main".
func (send MobileHerAttachedSend) StageScope() string {
	return mobileHerAttachmentHash(send.Owner, send.Device, send.Machine, send.Bot, send.Session)
}

func mobileHerAttachmentHash(parts ...string) string {
	sum := sha256.Sum256([]byte(strings.Join(parts, "\x00")))
	return hex.EncodeToString(sum[:])
}

func herAttachmentHex(text string, length int) bool {
	return len(text) == length && strings.IndexFunc(text, func(c rune) bool {
		return !(c >= '0' && c <= '9' || c >= 'a' && c <= 'f')
	}) < 0
}

func validHerAttachmentName(name string) bool {
	return name != "" && len(name) <= 180 && utf8.ValidString(name) && name == strings.TrimSpace(name) &&
		name != "." && name != ".." && !strings.HasSuffix(name, ".") &&
		!strings.ContainsAny(name, `<>:"/\|?*`) && strings.IndexFunc(name, func(c rune) bool {
		return unicode.IsControl(c) || unicode.Is(unicode.Cf, c) || c == '\u2028' || c == '\u2029'
	}) < 0
}

func (d *Device) SendMobileHerAttachments(ctx context.Context, send MobileHerAttachedSend,
	open func(MobileHerAttachment) (io.ReadCloser, error)) (*localv1.HerSendResponse, error) {
	if !send.Valid() || open == nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her attachments"))
	}
	return d.sendMobileHer(ctx, send.MobileHerQuotedSend, &mobileHerAttachments{files: send.Attachments, open: open}, false)
}

type mobileHerAttachments struct {
	files       []MobileHerAttachment
	open        func(MobileHerAttachment) (io.ReadCloser, error)
	admit       func(func() error) error
	enqueueOnly bool
}

func (o *Owner) mobileHerWaitingFolder(w *localv1.HerWaiting) string {
	return filepath.Join(o.cfg.DataDir, "her-attachments",
		mobileHerAttachmentHash(w.MachineId, w.BotId, w.Conversation, w.Id))
}

func (o *Owner) dropMobileHerWaitingFiles(w *localv1.HerWaiting) {
	// This is an exact hashed directory inside the current owner profile.
	if err := os.RemoveAll(o.mobileHerWaitingFolder(w)); err != nil {
		o.log.Warn("Her attachment copies could not be removed")
	}
}

func mobileHerWaitingPath(dir string, a MobileHerAttachment, index int) string {
	return filepath.Join(dir, a.Kind, strconv.Itoa(index)+"-"+a.SHA256, a.Name)
}

func (batch *mobileHerAttachments) matches(o *Owner, waiting *localv1.HerWaiting, req *localv1.HerSendRequest) bool {
	if waiting.Text != req.Text || len(waiting.LocalPaths) != len(batch.files) ||
		!slices.EqualFunc(waiting.Quotes, req.Quotes, func(a, b *localv1.HerReply) bool { return proto.Equal(a, b) }) {
		return false
	}
	dir := o.mobileHerWaitingFolder(waiting)
	for i, a := range batch.files {
		if waiting.LocalPaths[i] != mobileHerWaitingPath(dir, a, i) {
			return false
		}
	}
	return true
}

func (batch *mobileHerAttachments) keep(ctx context.Context, o *Owner, waiting *localv1.HerWaiting) error {
	dir := o.mobileHerWaitingFolder(waiting)
	o.dropMobileHerWaitingFiles(waiting) // a prior process may have stopped before committing its row
	for i, a := range batch.files {
		path := mobileHerWaitingPath(dir, a, i)
		if err := batch.keepOne(ctx, path, a); err != nil {
			o.dropMobileHerWaitingFiles(waiting)
			return connect.NewError(connect.CodeFailedPrecondition, errors.New("a selected attachment could not be verified"))
		}
		waiting.LocalPaths = append(waiting.LocalPaths, path)
	}
	return nil
}

func (batch *mobileHerAttachments) keepOne(ctx context.Context, path string, a MobileHerAttachment) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	reader, err := batch.open(a)
	if err != nil {
		return err
	}
	defer reader.Close()
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return err
	}
	file, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return err
	}
	defer file.Close()
	digest := sha256.New()
	n, err := io.Copy(io.MultiWriter(file, digest), io.LimitReader(herAttachmentReader{ctx, reader}, a.Size+1))
	if err != nil || n != a.Size || hex.EncodeToString(digest.Sum(nil)) != a.SHA256 {
		return errors.New("attachment changed")
	}
	if a.Kind == "photo" {
		check, err := os.Open(path)
		if err != nil {
			return err
		}
		var header [512]byte
		read, readErr := io.ReadFull(check, header[:])
		check.Close()
		if read == 0 || readErr != nil && readErr != io.ErrUnexpectedEOF || mobileHerPhotoType(header[:read]) == "" {
			return errors.New("attachment is not a supported photo")
		}
	}
	return file.Sync()
}

type herAttachmentReader struct {
	ctx context.Context
	io.Reader
}

func (r herAttachmentReader) Read(dst []byte) (int, error) {
	if err := r.ctx.Err(); err != nil {
		return 0, err
	}
	return r.Reader.Read(dst)
}

func (o *Owner) isMobileHerPhoto(w *localv1.HerWaiting, path string) bool {
	return strings.HasPrefix(path, filepath.Join(o.mobileHerWaitingFolder(w), "photo")+string(filepath.Separator))
}

func mobileHerPhotoType(content []byte) string {
	switch mime := http.DetectContentType(content); mime {
	case "image/jpeg", "image/png", "image/gif", "image/webp":
		return mime
	default:
		return ""
	}
}

func readMobileHerPhoto(path string) (map[string]any, error) {
	f, size, err := openFile(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, herPictureMax+1))
	if err != nil || uint64(len(data)) != size || len(data) > herPictureMax {
		return nil, errors.New("a prepared Her photo could not be read")
	}
	mime := mobileHerPhotoType(data)
	if mime == "" {
		return nil, errors.New("a prepared Her photo could not be verified")
	}
	return map[string]any{"type": "image", "mime_type": mime, "data": base64.StdEncoding.EncodeToString(data)}, nil
}
