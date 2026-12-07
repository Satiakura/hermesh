package owner

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"net/http"
	"time"

	"connectrpc.com/connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

type attachmentImageScope struct{}

const maxAttachmentImageBytes = 8 << 20

// WithAttachmentImageScope is for Android's in-process image viewer, not network callers.
func WithAttachmentImageScope(ctx context.Context, owner, device string) context.Context {
	return context.WithValue(WithSessionScope(ctx, owner, device), attachmentImageScope{}, true)
}

func validAttachmentDigest(value string) bool {
	if len(value) != hex.EncodedLen(sha256.Size) {
		return false
	}
	for i := range len(value) {
		if c := value[i]; !('0' <= c && c <= '9' || 'a' <= c && c <= 'f') {
			return false
		}
	}
	return true
}

func attachmentImageMIME(data []byte) string {
	switch mime := http.DetectContentType(data); mime {
	case "image/png", "image/jpeg", "image/gif", "image/webp", "image/bmp":
		return mime
	}
	if len(data) < 16 || string(data[4:8]) != "ftyp" {
		return ""
	}
	size := int64(binary.BigEndian.Uint32(data[:4]))
	if size < 16 || size > int64(len(data)) || size%4 != 0 {
		return ""
	}
	// Inspect the major brand plus bounded compatible brands, skipping the minor version.
	for i := 8; int64(i+4) <= size && i < 128; i += 4 {
		if i == 12 {
			continue
		}
		switch string(data[i : i+4]) {
		case "avif", "avis":
			return "image/avif"
		case "heic", "heix", "hevc", "hevx":
			return "image/heic"
		case "mif1", "msf1":
			return "image/heif"
		}
	}
	return ""
}

func (s *ownerSessionService) downloadAttachmentImage(ctx context.Context, req *sessionv1.DownloadBlobRequest) (*sessionv1.DownloadBlobResponse, error) {
	machine, session, digest := req.GetMachineId(), req.GetSessionId(), req.GetBlobSha256()
	if !mobileConversationID(machine, 256) || !mobileConversationID(session, 256) || !validAttachmentDigest(digest) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("an exact session, machine and image hash are required"))
	}
	o, err := s.scopedOwner(ctx)
	if err != nil {
		return nil, err
	}
	current := func() bool {
		active, err := s.scopedOwner(ctx)
		if ctx.Err() != nil || err != nil || active != o {
			return false
		}
		o.mu.Lock()
		defer o.mu.Unlock()
		return !o.wiping && o.leavingPhase == ""
	}
	changed := func() error {
		return connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected coding attachment could not be verified"))
	}
	tooLarge := func() error {
		return connect.NewError(connect.CodeResourceExhausted, errors.New("attachment image exceeds the download limit"))
	}
	if !current() {
		return nil, changed()
	}
	eng, _ := o.localEngineFor(machine)
	attachment := func() *sessionv1.AttachmentRef {
		var proj *sessionv1.SessionProjection
		if eng != nil {
			proj, _ = eng.GetSession(ctx, o.ownerPrincipal(), session)
		} else {
			proj = o.cachedProjectionOnly(session)
		}
		if proj.GetSession().GetSessionId() != session || proj.GetSession().GetMachineId() != machine {
			return nil
		}
		for _, item := range proj.GetItems() {
			if item.GetSessionId() == session {
				for _, ref := range item.GetAttachments() {
					if ref.GetBlobSha256() == digest {
						return ref
					}
				}
			}
		}
		return nil
	}
	ref := attachment()
	if ref == nil {
		return nil, changed()
	}
	if ref.GetSizeBytes() > maxAttachmentImageBytes {
		return nil, tooLarge()
	}
	var data []byte
	var size int
	err = o.st.db.QueryRowContext(ctx, `SELECT CASE WHEN length(data)<=? THEN data END, length(data)
		FROM sessions_blobs WHERE sha256=?`, maxAttachmentImageBytes, digest).Scan(&data, &size)
	remote := false
	switch {
	case err == nil:
		if size > maxAttachmentImageBytes {
			return nil, tooLarge()
		}
	case !errors.Is(err, sql.ErrNoRows):
		return nil, changed()
	case eng != nil:
		data, _, _, err = eng.Store().GetBlob(digest)
		if err != nil {
			return nil, changed()
		}
	default:
		pm, err := o.dialRemoteSessionMachine(ctx, machine)
		if err != nil {
			return nil, connect.NewError(connect.CodeUnavailable, errors.New("connect to the selected computer to read this image"))
		}
		if pm.MachineID != machine || !current() {
			return nil, changed()
		}
		reply, err := pm.Session.DownloadBlob(ctx, req)
		if err != nil || reply.GetSizeBytes() != uint64(len(reply.GetData())) {
			return nil, changed()
		}
		data, remote = reply.GetData(), true
	}
	if len(data) > maxAttachmentImageBytes {
		return nil, tooLarge()
	}
	ref = attachment()
	if !current() || ref == nil || len(ref.GetName()) > 4096 ||
		ref.GetSizeBytes() != 0 && ref.GetSizeBytes() != uint64(len(data)) {
		return nil, changed()
	}
	hash := sha256.Sum256(data)
	mime := attachmentImageMIME(data)
	if mime == "" || hex.EncodeToString(hash[:]) != digest || !current() {
		return nil, changed()
	}
	if remote {
		_, _ = o.st.db.ExecContext(ctx, `INSERT OR IGNORE INTO sessions_blobs(sha256, name, mime_type, data, created_at)
			VALUES(?, ?, ?, ?, ?)`, digest, ref.GetName(), mime, data, time.Now().UnixMilli())
	}
	return &sessionv1.DownloadBlobResponse{Data: data, Name: ref.GetName(), MimeType: mime, SizeBytes: uint64(len(data))}, nil
}
