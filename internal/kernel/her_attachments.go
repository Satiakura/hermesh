package kernel

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"

	"connectrpc.com/connect"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/runtime"
)

// Unlike ordinary drivers, Her has no separate way to discover an attachment
// that wasn't loaded into its first prompt. Do not send only the available subset.
func (e *Engine) loadCheckedHerTurnAttachments(refs []*sessionv1.AttachmentRef) ([]runtime.TurnAttachment, error) {
	if len(refs) == 0 {
		return nil, nil
	}
	if len(refs) > 10 {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("too many Her attachments"))
	}
	var total int
	out := make([]runtime.TurnAttachment, 0, len(refs))
	for _, ref := range refs {
		key := ref.GetBlobSha256()
		data, name, mime, err := e.st.GetBlob(key)
		if err != nil || len(data) == 0 || ref.GetSizeBytes() != 0 && ref.GetSizeBytes() != uint64(len(data)) {
			return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("a Her attachment is unavailable"))
		}
		total += len(data)
		if total > 40<<20 {
			return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("Her attachments exceed the total size limit"))
		}
		sum := sha256.Sum256(data)
		if hex.EncodeToString(sum[:]) != key {
			return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("a Her attachment could not be verified"))
		}
		if ref.GetName() != "" {
			name = ref.GetName()
		}
		if ref.GetMimeType() != "" {
			mime = ref.GetMimeType()
		}
		out = append(out, runtime.TurnAttachment{Name: name, MimeType: mime, Data: data})
	}
	return out, nil
}
