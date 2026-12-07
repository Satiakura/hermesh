package owner

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"errors"
	"regexp"
	"strings"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel"
	"github.com/hermeshai/hermesh/pkg/identity"
	"google.golang.org/protobuf/proto"
)

var queuedHerSessionID = regexp.MustCompile(`^s_(?:[a-z2-7]{8}_)?[0-7][0-9a-hjkmnp-tv-z]{25}$`)
var queuedHerMIME = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9!#$&^_.+-]{0,63}/[a-zA-Z0-9][a-zA-Z0-9!#$&^_.+-]{0,127}$`)

const maxQueuedHerAttachments = 10
const maxQueuedHerAttachmentBytes = 8 << 20

type MobileQueuedHerTarget struct {
	Owner   string `json:"owner"`
	Device  string `json:"device"`
	Machine string `json:"machine"`
	Session string `json:"session"`
}

// A syntactically valid ID still needs a durable original start receipt.
func (t MobileQueuedHerTarget) Valid() bool {
	return screenID(t.Owner, 'o') && keptHerDisplayDevice.MatchString(t.Device) &&
		screenID(t.Machine, 'm') && queuedHerSessionID.MatchString(t.Session) &&
		strings.HasPrefix(t.Session, "s_"+kernel.SessionPrefix(t.Machine)+"_")
}

type MobileQueuedHerAttachment struct {
	Name     string `json:"name"`
	MIMEType string `json:"mimeType"`
	Size     uint64 `json:"size"`
}

type MobileQueuedHerPending struct {
	Text        string                      `json:"text"`
	Attachments []MobileQueuedHerAttachment `json:"attachments"`
}

type MobileQueuedHerDisplay struct {
	Session *sessionv1.Session
	Pending *MobileQueuedHerPending
}

type MobileQueuedHerDiscard struct {
	SessionID string `json:"sessionId"`
	Discarded bool   `json:"discarded"`
}

// MobileReadQueuedHer is an in-process local read. Query the persisted start
// receipt and cache together; neither a live conversation nor a nearby
// conversation in the world list is a substitute for that exact receipt.
func (d *Device) MobileReadQueuedHer(ctx context.Context, t MobileQueuedHerTarget) (*MobileQueuedHerDisplay, error) {
	o, release, err := d.lockQueuedHer(ctx, t)
	if err != nil {
		return nil, err
	}
	defer release()
	row, err := readQueuedHer(ctx, o.st.db, t)
	if err != nil {
		return nil, err
	}
	return &MobileQueuedHerDisplay{Session: row.session, Pending: row.pending}, nil
}

// MobileReadQueuedHerAttachment reads only the selected attachment of an
// original local queued message. The receipt, projection and bytes come from
// the same database snapshot; no host or generic blob lookup is involved.
func (d *Device) MobileReadQueuedHerAttachment(ctx context.Context, t MobileQueuedHerTarget, index int) (*sessionv1.DownloadBlobResponse, error) {
	if index < 0 || index >= maxQueuedHerAttachments {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid queued Her attachment index"))
	}
	o, release, err := d.lockQueuedHer(ctx, t)
	if err != nil {
		return nil, err
	}
	defer release()
	tx, err := o.st.db.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	row, err := readQueuedHer(ctx, tx, t)
	if err != nil {
		return nil, err
	}
	if row.pending == nil || index >= len(row.refs) {
		return nil, missingQueuedHerAttachment()
	}
	ref := row.refs[index]
	digest, declared := ref.GetBlobSha256(), ref.GetSizeBytes()
	if !validAttachmentDigest(digest) || declared == 0 {
		return nil, herStartAttachmentUnavailable()
	}
	tooLarge := func() error {
		return connect.NewError(connect.CodeResourceExhausted, errors.New("the queued Her attachment exceeds the preview limit"))
	}
	if declared > maxQueuedHerAttachmentBytes {
		return nil, tooLarge()
	}
	var data []byte
	var size uint64
	err = tx.QueryRowContext(ctx, `SELECT CASE WHEN length(data)<=? THEN data END, length(data)
		FROM sessions_blobs WHERE sha256=?`, maxQueuedHerAttachmentBytes, digest).Scan(&data, &size)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, missingQueuedHerAttachment()
	}
	if err != nil {
		return nil, err
	}
	if size > maxQueuedHerAttachmentBytes {
		return nil, tooLarge()
	}
	hash := sha256.Sum256(data)
	if uint64(len(data)) != declared || size != declared || hex.EncodeToString(hash[:]) != digest {
		return nil, herStartAttachmentUnavailable()
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	meta := row.pending.Attachments[index]
	return &sessionv1.DownloadBlobResponse{Data: data, Name: meta.Name, MimeType: meta.MIMEType, SizeBytes: size}, nil
}

func (d *Device) MobileDiscardQueuedHer(ctx context.Context, t MobileQueuedHerTarget) (*MobileQueuedHerDiscard, error) {
	o, release, err := d.lockQueuedHer(ctx, t)
	if err != nil {
		return nil, err
	}
	// Replay holds this through delivery, receipt, and queue removal. TryLock
	// avoids waiting for a host RPC while holding the profile locks.
	if !o.sessionReplayMu.TryLock() {
		release()
		return nil, connect.NewError(connect.CodeAborted, errors.New("a pending session is being delivered"))
	}
	defer o.sessionReplayMu.Unlock()
	err = discardQueuedHer(ctx, o, t)
	release()
	if err != nil {
		return nil, err
	}
	o.removeCachedSession(t.Session)
	return &MobileQueuedHerDiscard{SessionID: t.Session, Discarded: true}, nil
}

func discardQueuedHer(ctx context.Context, o *Owner, t MobileQueuedHerTarget) error {
	tx, err := o.st.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	row, err := readQueuedHer(ctx, tx, t)
	if err != nil {
		return err
	}
	if row.pending == nil {
		return changedQueuedHer()
	}
	if row.session.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_QUEUED {
		var attempts int
		err := tx.QueryRowContext(ctx, `SELECT attempts FROM sessions_outbox
			WHERE command_id=? AND machine_id=? AND session_id=? AND method='StartSession'`,
			row.command, t.Machine, t.Session).Scan(&attempts)
		// If a receipt may have been lost, keep the original request so replay
		// can recover its canonical result rather than implying it was recalled.
		if errors.Is(err, sql.ErrNoRows) || err == nil && attempts != 0 {
			return changedQueuedHer()
		}
		if err != nil {
			return err
		}
	}
	res, err := tx.ExecContext(ctx, `UPDATE session_start_receipts SET cancelled=1,response=NULL
		WHERE command_id=? AND owner_id=? AND machine_id=? AND provisional_id=? AND real_id='' AND cancelled=0`,
		row.command, t.Owner, t.Machine, t.Session)
	if err != nil {
		return err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return err
	}
	if n != 1 {
		return changedQueuedHer()
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM sessions_outbox WHERE machine_id=? AND session_id=?`, t.Machine, t.Session); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM sessions_cache WHERE machine_id=? AND session_id=?`, t.Machine, t.Session); err != nil {
		return err
	}
	return tx.Commit()
}

func (d *Device) lockQueuedHer(ctx context.Context, t MobileQueuedHerTarget) (*Owner, func(), error) {
	if !t.Valid() {
		return nil, nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid queued Her conversation target"))
	}
	d.mu.Lock()
	o := d.profiles[d.current]
	if o == nil {
		d.mu.Unlock()
		return nil, nil, changedQueuedHer()
	}
	o.mu.Lock()
	release := func() { o.mu.Unlock(); d.mu.Unlock() }
	if ctx.Err() != nil || o.ownerID != t.Owner || o.rootPub == nil || identity.KeyID(o.rootPub) != t.Device ||
		o.signedOut || o.removed || o.wiping || o.leavingPhase != "" {
		release()
		return nil, nil, changedQueuedHer()
	}
	return o, release, nil
}

type queuedHerRow struct {
	command string
	session *sessionv1.Session
	pending *MobileQueuedHerPending
	refs    []*sessionv1.AttachmentRef
}

type queuedHerQuery interface {
	QueryRowContext(context.Context, string, ...any) *sql.Row
}

func readQueuedHer(ctx context.Context, db queuedHerQuery, t MobileQueuedHerTarget) (*queuedHerRow, error) {
	var command, real string
	var response, projection []byte
	const maxRecordBytes = 1 << 20
	err := db.QueryRowContext(ctx, `SELECT r.command_id,r.real_id,
		CASE WHEN length(r.response)<=? THEN r.response END,
		CASE WHEN r.real_id='' AND length(c.projection_payload)<=? THEN c.projection_payload END
		FROM session_start_receipts r LEFT JOIN sessions_cache c ON c.session_id=r.provisional_id AND c.machine_id=r.machine_id
		WHERE r.owner_id=? AND r.machine_id=? AND r.provisional_id=? AND r.cancelled=0`,
		maxRecordBytes, maxRecordBytes, t.Owner, t.Machine, t.Session).Scan(&command, &real, &response, &projection)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, missingQueuedHer()
	}
	if err != nil {
		return nil, err
	}
	receipt, err := readStartResponse(response)
	if err != nil || receipt == nil || command == "" {
		return nil, missingQueuedHer()
	}
	s := receipt.GetSession()
	if real != "" {
		if real == t.Session || !queuedHerSessionID.MatchString(real) || receipt.GetQueuedOffline() ||
			s.GetOfflineQueued() || !queuedHerSession(s, t.Machine, real) {
			return nil, missingQueuedHer()
		}
		return &queuedHerRow{command: command, session: queuedHerSummary(s)}, nil
	}
	if !receipt.GetQueuedOffline() || !validPendingHer(s, t) || len(projection) == 0 {
		return nil, missingQueuedHer()
	}
	var snapshot sessionv1.SessionProjection
	if proto.Unmarshal(projection, &snapshot) != nil || !validPendingHer(snapshot.GetSession(), t) ||
		s.GetStatus() != snapshot.GetSession().GetStatus() {
		return nil, missingQueuedHer()
	}
	initial := receipt.GetInitialRun()
	if initial.GetRunId() == "" || initial.GetSessionId() != t.Session || initial.GetOrdinal() != 1 {
		return nil, missingQueuedHer()
	}
	var first *sessionv1.TurnItem
	for _, item := range snapshot.GetItems() {
		if item.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE &&
			item.GetSessionId() == t.Session && item.GetRunId() == initial.GetRunId() && item.GetSeq() > 0 {
			if first != nil {
				return nil, missingQueuedHer()
			}
			first = item
		}
	}
	if first == nil || len(first.GetText()) > 128<<10 || !utf8.ValidString(first.GetText()) ||
		len(first.GetAttachments()) > maxQueuedHerAttachments || first.GetText() == "" && len(first.GetAttachments()) == 0 {
		return nil, missingQueuedHer()
	}
	pending := &MobileQueuedHerPending{Text: first.GetText(), Attachments: make([]MobileQueuedHerAttachment, 0, len(first.GetAttachments()))}
	for _, ref := range first.GetAttachments() {
		pending.Attachments = append(pending.Attachments, queuedHerAttachment(ref))
	}
	return &queuedHerRow{command: command, session: queuedHerSummary(snapshot.GetSession()), pending: pending,
		refs: first.GetAttachments()}, nil
}

func queuedHerSession(s *sessionv1.Session, machine, id string) bool {
	agent, instance := s.GetAgent(), s.GetModelSelection().GetInstanceId()
	return s.GetSessionId() == id && s.GetMachineId() == machine && s.GetProjectId() == kernel.ScratchProjectID &&
		(agent == "her" || instance == "her") && (agent == "" || agent == "her") && (instance == "" || instance == "her")
}

func validPendingHer(s *sessionv1.Session, t MobileQueuedHerTarget) bool {
	return queuedHerSession(s, t.Machine, t.Session) && s.GetOfflineQueued() && s.GetProviderSessionRef() == "" &&
		(s.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_QUEUED || s.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_CRASHED)
}

func queuedHerSummary(s *sessionv1.Session) *sessionv1.Session {
	return &sessionv1.Session{
		SessionId: s.GetSessionId(), MachineId: s.GetMachineId(), ProjectId: s.GetProjectId(),
		Agent: "her", Title: queuedHerDisplayLabel(s.GetTitle(), 256), Status: s.GetStatus(),
		OfflineQueued: s.GetOfflineQueued(), ProviderSessionRef: s.GetProviderSessionRef(),
		ModelSelection: &sessionv1.ModelSelection{InstanceId: "her"},
	}
}

func queuedHerAttachment(ref *sessionv1.AttachmentRef) MobileQueuedHerAttachment {
	name := queuedHerDisplayLabel(ref.GetName(), 180)
	if name == "" || strings.ContainsAny(name, "/\\:") || name == "." || name == ".." {
		name = "Attachment"
	}
	mime := ref.GetMimeType()
	if !queuedHerMIME.MatchString(mime) {
		mime = "application/octet-stream"
	}
	return MobileQueuedHerAttachment{Name: name, MIMEType: mime, Size: ref.GetSizeBytes()}
}

func queuedHerDisplayLabel(raw string, limit int) string {
	out := strings.Builder{}
	for _, r := range raw {
		if unicode.IsControl(r) || unicode.In(r, unicode.Cf) || r == '\u2028' || r == '\u2029' {
			continue
		}
		if out.Len()+utf8.RuneLen(r) > limit {
			break
		}
		out.WriteRune(r)
	}
	return strings.TrimSpace(out.String())
}

func missingQueuedHer() error {
	return connect.NewError(connect.CodeNotFound, errors.New("the original queued Her conversation is unavailable"))
}

func missingQueuedHerAttachment() error {
	return connect.NewError(connect.CodeNotFound, errors.New("the original queued Her attachment is unavailable"))
}

func changedQueuedHer() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("the workspace or original queued conversation changed"))
}
