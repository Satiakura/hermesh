package owner

import (
	"bytes"
	"context"
	"crypto/sha256"
	"database/sql"
	"errors"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
)

const sessionStartMigrations = `
CREATE TABLE IF NOT EXISTS session_start_receipts (
  command_id TEXT PRIMARY KEY,
  machine_id TEXT NOT NULL,
  owner_id TEXT NOT NULL,
  request_hash BLOB NOT NULL,
  provisional_id TEXT UNIQUE,
  real_id TEXT NOT NULL DEFAULT '',
  cancelled INTEGER NOT NULL DEFAULT 0,
  response BLOB
);`

type sessionScope struct{ owner, device string }

// WithSessionScope binds an Android in-process session call to the trusted
// profile selected when the user opened it.
func WithSessionScope(ctx context.Context, owner, device string) context.Context {
	return context.WithValue(ctx, sessionScope{}, sessionScope{owner, device})
}

func (s *ownerSessionService) scopedOwner(ctx context.Context) (*Owner, error) {
	o := s.o()
	if scope, ok := ctx.Value(sessionScope{}).(sessionScope); ok {
		o.mu.Lock()
		matches := o.ownerID == scope.owner && o.rootPub != nil &&
			identity.KeyID(o.rootPub) == scope.device && !o.signedOut && !o.removed
		o.mu.Unlock()
		if !matches {
			return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
		}
	}
	return o, nil
}

// Bind the command to its original request before attempting any remote
// call. Host-side command IDs alone cannot protect a retry on another host.
func (o *Owner) claimSessionStart(req *sessionv1.StartSessionRequest, machine string) (*sessionv1.StartSessionResponse, error) {
	body, err := (proto.MarshalOptions{Deterministic: true}).Marshal(req)
	if err != nil {
		return nil, err
	}
	digest := sha256.Sum256(body)
	owner := o.ownerPrincipal().Actor.GetId()
	if _, err := o.st.db.Exec(`INSERT OR IGNORE INTO session_start_receipts(command_id, machine_id, owner_id, request_hash)
		VALUES(?, ?, ?, ?)`, req.CommandId, machine, owner, digest[:]); err != nil {
		return nil, err
	}
	var storedMachine, storedOwner string
	var hash, response []byte
	var cancelled bool
	if err := o.st.db.QueryRow(`SELECT machine_id, owner_id, request_hash, cancelled, response
		FROM session_start_receipts WHERE command_id=?`, req.CommandId).Scan(&storedMachine, &storedOwner, &hash, &cancelled, &response); err != nil {
		return nil, err
	}
	if machine != storedMachine || owner != storedOwner || !bytes.Equal(hash, digest[:]) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("this start command is already bound to a different request"))
	}
	if cancelled {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("this session start was cancelled"))
	}
	res, err := readStartResponse(response)
	if err == nil && res.GetQueuedOffline() && res.GetSession().GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_CRASHED {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New(res.GetSession().GetError()))
	}
	return res, err
}

func readStartResponse(data []byte) (*sessionv1.StartSessionResponse, error) {
	if len(data) == 0 {
		return nil, nil
	}
	res := new(sessionv1.StartSessionResponse)
	return res, proto.Unmarshal(data, res)
}

// The optimistic projection, receipt, and outbox entry appear together; a
// retry or a process restart can never create an orphan optimistic session.
func (o *Owner) queueSessionStart(req *sessionv1.StartSessionRequest, res *sessionv1.StartSessionResponse, proj *sessionv1.SessionProjection) (*sessionv1.StartSessionResponse, error) {
	tx, err := o.st.db.Begin()
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	var prior []byte
	var cancelled bool
	if err := tx.QueryRow(`SELECT response, cancelled FROM session_start_receipts WHERE command_id=?`,
		req.CommandId).Scan(&prior, &cancelled); err != nil {
		return nil, err
	}
	if cancelled {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("this session start was cancelled"))
	}
	if len(prior) != 0 {
		return readStartResponse(prior)
	}
	payload, err := proto.Marshal(req)
	if err != nil {
		return nil, err
	}
	session := res.Session
	sid, machine, now := session.SessionId, session.MachineId, session.UpdatedAt.AsTime().UnixMilli()
	if _, err := tx.Exec(`INSERT INTO sessions_outbox(command_id, machine_id, session_id, method, summary, req_payload, created_at)
		VALUES(?, ?, ?, 'StartSession', ?, ?, ?)`, req.CommandId, machine, sid, session.Title, payload, now); err != nil {
		return nil, err
	}
	header, _ := proto.Marshal(session)
	projection, _ := proto.Marshal(proj)
	if _, err := tx.Exec(`INSERT INTO sessions_cache(session_id, machine_id, updated_at, session_payload, projection_payload)
		VALUES(?, ?, ?, ?, ?)`, sid, machine, now, header, projection); err != nil {
		return nil, err
	}
	response, _ := proto.Marshal(res)
	if _, err := tx.Exec(`UPDATE session_start_receipts SET provisional_id=?, response=? WHERE command_id=?`,
		sid, response, req.CommandId); err != nil {
		return nil, err
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	o.notifyCachedSession(session)
	o.wakeSessionOutbox()
	return res, nil
}

func (o *Owner) finishSessionStart(command string, res *sessionv1.StartSessionResponse) error {
	id := res.GetSession().GetSessionId()
	if id == "" {
		return errors.New("the machine did not return a session")
	}
	response, err := proto.Marshal(res)
	if err != nil {
		return err
	}
	_, err = o.st.db.Exec(`UPDATE session_start_receipts SET real_id=?,
		response=CASE WHEN cancelled=1 THEN NULL ELSE ? END WHERE command_id=?`,
		id, response, command)
	return err
}

func (o *Owner) checkPendingSessionStart(command, machine string) error {
	var owner, storedMachine string
	var cancelled bool
	err := o.st.db.QueryRow(`SELECT owner_id, machine_id, cancelled FROM session_start_receipts WHERE command_id=?`,
		command).Scan(&owner, &storedMachine, &cancelled)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return connect.NewError(connect.CodeUnavailable, err)
	}
	// An older client may already have queued a start before receipts
	// existed; changing its profile still clears its previous outbox.
	if err == nil && (owner != o.ownerPrincipal().Actor.GetId() || storedMachine != machine || cancelled) {
		return connect.NewError(connect.CodeFailedPrecondition, errors.New("this session start no longer belongs to this workspace and machine"))
	}
	return nil
}

func (o *Owner) completedSessionStart(session, machine string) (string, error) {
	var real, storedMachine, owner string
	err := o.st.db.QueryRow(`SELECT real_id, machine_id, owner_id FROM session_start_receipts WHERE provisional_id=? AND real_id<>''`,
		session).Scan(&real, &storedMachine, &owner)
	if errors.Is(err, sql.ErrNoRows) {
		return "", nil
	}
	if err != nil {
		return "", err
	}
	if (machine != "" && machine != storedMachine) || owner != o.ownerPrincipal().Actor.GetId() {
		return "", connect.NewError(connect.CodeInvalidArgument, errors.New("this session started in another workspace or machine"))
	}
	return real, nil
}

func (o *Owner) forgetSessionStartReceipt(session string) error {
	_, err := o.st.db.Exec(`UPDATE session_start_receipts SET cancelled=1, response=NULL WHERE real_id=?`, session)
	return err
}
