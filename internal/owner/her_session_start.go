package owner

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"errors"
	"strings"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel"
	"github.com/hermeshai/hermesh/internal/peer"
)

func herStartWithAttachments(req *sessionv1.StartSessionRequest) bool {
	return req.GetModelSelection().GetInstanceId() == "her" && len(req.GetAttachments()) != 0
}

func herStartAttachmentUnavailable() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("a saved attachment for the new Her conversation could not be verified"))
}

func (o *Owner) herStartBlobs(ctx context.Context, refs []*sessionv1.AttachmentRef) ([]*sessionv1.UploadBlobRequest, error) {
	if len(refs) > 10 {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("too many attachments for the new Her conversation"))
	}
	var total int
	blobs := make([]*sessionv1.UploadBlobRequest, 0, len(refs))
	for _, ref := range refs {
		blob := new(sessionv1.UploadBlobRequest)
		key := ref.GetBlobSha256()
		err := o.st.db.QueryRowContext(ctx, `SELECT name, mime_type, data FROM sessions_blobs WHERE sha256 = ?`, key).
			Scan(&blob.Name, &blob.MimeType, &blob.Data)
		if errors.Is(err, sql.ErrNoRows) {
			if eng, _ := o.localEngineFor(""); eng != nil {
				blob.Data, blob.Name, blob.MimeType, err = eng.Store().GetBlob(key)
			}
		}
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		if err != nil || len(blob.Data) == 0 || ref.GetSizeBytes() != 0 && ref.GetSizeBytes() != uint64(len(blob.Data)) {
			return nil, herStartAttachmentUnavailable()
		}
		total += len(blob.Data)
		if total > 40<<20 {
			return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("Her attachments exceed the total size limit"))
		}
		digest := sha256.Sum256(blob.Data)
		if hex.EncodeToString(digest[:]) != key {
			return nil, herStartAttachmentUnavailable()
		}
		if ref.GetName() != "" {
			blob.Name = ref.GetName()
		}
		if ref.GetMimeType() != "" {
			blob.MimeType = ref.GetMimeType()
		}
		blobs = append(blobs, blob)
	}
	return blobs, nil
}

func (o *Owner) syncHerStartBlobs(ctx context.Context, pm *peer.Machine, req *sessionv1.StartSessionRequest,
	blobs []*sessionv1.UploadBlobRequest) error {
	if machine := req.GetMachineId(); machine != "" && machine != pm.MachineID {
		return connect.NewError(connect.CodeFailedPrecondition, errors.New("this new Her conversation belongs to another computer"))
	}
	for _, blob := range blobs {
		if strings.HasPrefix(blob.GetMimeType(), "image/") {
			continue // Inline images worked even before Her advertised SupportsImages.
		}
		project := req.GetProjectId()
		if project == "" {
			project = kernel.ScratchProjectID
		}
		catalog, err := pm.Session.ListProviders(ctx, &sessionv1.ListProvidersRequest{
			MachineId: pm.MachineID, ProjectId: project, Refresh: true,
		})
		if err != nil {
			if connect.CodeOf(err) == connect.CodeUnimplemented {
				return herStartFilesUnsupported()
			}
			return err
		}
		found := false
		for _, p := range catalog.GetProviders() {
			if p.GetInstanceId() != "her" {
				continue
			}
			if found || p.GetDriver() != "her" || !p.GetEnabled() || !p.GetCapabilities().GetSupportsFiles() {
				return herStartFilesUnsupported()
			}
			found = true
		}
		if !found {
			return herStartFilesUnsupported()
		}
		break
	}
	for i, blob := range blobs {
		reply, err := pm.Session.UploadBlob(ctx, blob)
		if err != nil {
			return err
		}
		ref := reply.GetAttachment()
		if ref.GetBlobSha256() != req.GetAttachments()[i].GetBlobSha256() ||
			ref.GetSizeBytes() != uint64(len(blob.GetData())) {
			return herStartAttachmentUnavailable()
		}
	}
	return nil
}

func herStartFilesUnsupported() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("this computer does not support files in a new Her conversation; update the execution host"))
}

// Persist the visible failure and the same command's receipt together. Leave
// the original attachments in the local projection until explicit discard.
func (o *Owner) failHerSessionStart(item outboxRow, sess *sessionv1.Session, proj *sessionv1.SessionProjection) error {
	tx, err := o.st.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var old []byte
	err = tx.QueryRow(`SELECT response FROM session_start_receipts WHERE command_id=? AND
		machine_id=? AND provisional_id=? AND real_id='' AND cancelled=0`,
		item.commandID, item.machineID, item.sessionID).Scan(&old)
	if errors.Is(err, sql.ErrNoRows) {
		// A legacy outbox may predate durable start receipts.
		_ = tx.Rollback()
		o.cacheSession(sess, proj)
		return nil
	}
	if err != nil {
		return err
	}
	receipt, err := readStartResponse(old)
	if err != nil || receipt.GetSession().GetSessionId() != item.sessionID || !receipt.GetQueuedOffline() {
		return errors.New("the queued Her start receipt changed")
	}
	receipt.Session = sess
	if run := receipt.GetInitialRun(); run != nil {
		run.Status = sessionv1.RunStatus_RUN_STATUS_FAILED
		run.ErrorMessage = sess.GetError()
		run.CompletedAt = sess.GetUpdatedAt()
		if proj != nil && len(proj.GetRuns()) > 0 && proj.GetRuns()[0].GetRunId() == run.GetRunId() {
			proj.Runs[0] = run
		}
	}
	rawReceipt, err := proto.Marshal(receipt)
	if err != nil {
		return err
	}
	header, err := proto.Marshal(sess)
	if err != nil {
		return err
	}
	var projected []byte
	if proj != nil {
		projected, err = proto.Marshal(proj)
		if err != nil {
			return err
		}
	}
	if _, err := tx.Exec(`UPDATE session_start_receipts SET response=? WHERE command_id=?`, rawReceipt, item.commandID); err != nil {
		return err
	}
	if _, err := tx.Exec(`UPDATE sessions_cache SET updated_at=?, session_payload=?, projection_payload=COALESCE(?, projection_payload)
		WHERE session_id=? AND machine_id=?`, sess.GetUpdatedAt().AsTime().UnixMilli(), header, projected, item.sessionID, item.machineID); err != nil {
		return err
	}
	if _, err := tx.Exec(`DELETE FROM sessions_outbox WHERE seq=?`, item.seq); err != nil {
		return err
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	if proj != nil {
		o.projCacheMu.Lock()
		if !o.projCacheClosed {
			o.putHotProjectionLocked(sess.GetSessionId(), proj)
			delete(o.projDirty, sess.GetSessionId())
		}
		o.projCacheMu.Unlock()
	}
	o.notifyCachedSession(sess)
	return nil
}
