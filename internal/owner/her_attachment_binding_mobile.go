package owner

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"time"

	"connectrpc.com/connect"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
)

const mobileHerAttachmentBindingsMigration = `
CREATE TABLE mobile_her_attachment_bindings (
  id INTEGER PRIMARY KEY,
  owner_id TEXT NOT NULL,
  device_id TEXT NOT NULL,
  machine_id TEXT NOT NULL,
  bot_id TEXT NOT NULL,
  route TEXT NOT NULL,
  session_id TEXT NOT NULL,
  observed INTEGER NOT NULL,
  UNIQUE(machine_id, bot_id, route)
);`

type MobileHerAttachmentTarget struct {
	Owner, Device, Machine, Bot string
	Conversation                *string
}

func (t MobileHerAttachmentTarget) Valid() bool {
	return screenID(t.Owner, 'o') && len(t.Device) == 52 && screenID(t.Machine, 'm') &&
		validHerManualID(t.Bot) && len(t.Bot) <= 64 && t.Conversation != nil &&
		(*t.Conversation == "" || validHerManualID(*t.Conversation))
}

// Only an authenticated Android bots/open may record a binding. A replicated
// snapshot is display data, and other local callers cannot create these rows.
func (o *Owner) rememberMobileHerAttachment(scope *mobileHerHistoryScope) {
	o.mu.Lock()
	defer o.mu.Unlock()
	if o.rootPub == nil || !screenID(o.ownerID, 'o') || !screenID(scope.connection.machine, 'm') ||
		o.signedOut || o.removed || o.wiping || o.leavingPhase != "" || scope.ctx.Err() != nil {
		return
	}
	o.herMu.Lock()
	defer o.herMu.Unlock()
	if seen := o.herSeen[scope.connection.machine]; seen != nil && !seen.GetEnabled() {
		return
	}
	if _, err := o.st.db.ExecContext(scope.ctx, `INSERT INTO mobile_her_attachment_bindings
		(owner_id,device_id,machine_id,bot_id,route,session_id,observed) VALUES(?,?,?,?,?,?,?)
		ON CONFLICT(machine_id,bot_id,route) DO UPDATE SET owner_id=excluded.owner_id, device_id=excluded.device_id,
		session_id=excluded.session_id, observed=excluded.observed`,
		o.ownerID, identity.KeyID(o.rootPub), scope.connection.machine, scope.bot, scope.conversation, scope.session,
		time.Now().UnixMilli()); err != nil {
		return // the live stream and live sends work even without an offline proof
	}
	// Bounds the retention without deleting the outbox or any attached files.
	_, _ = o.st.db.ExecContext(scope.ctx, `DELETE FROM mobile_her_attachment_bindings WHERE id IN
		(SELECT id FROM mobile_her_attachment_bindings ORDER BY observed DESC,id DESC LIMIT -1 OFFSET 512)`)
	// Her can reconnect while its machine feed and relay are still healthy.
	// Recheck the outbox even if the worker was idle when the user queued it.
	o.wakeHer()
}

func (d *Device) withMobileHerAttachmentBinding(ctx context.Context, target MobileHerAttachmentTarget,
	use func(*Owner, string) error) error {
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted Her conversation changed"))
	d.mu.Lock()
	defer d.mu.Unlock()
	o := d.profiles[d.current]
	if ctx.Err() != nil || o == nil {
		return changed
	}
	o.mu.Lock()
	defer o.mu.Unlock()
	if o.ownerID != target.Owner || o.rootPub == nil || identity.KeyID(o.rootPub) != target.Device ||
		o.signedOut || o.removed || o.wiping || o.leavingPhase != "" {
		return changed
	}
	o.herMu.Lock()
	defer o.herMu.Unlock()
	if seen := o.herSeen[target.Machine]; seen != nil && !seen.GetEnabled() {
		return use(o, "")
	}
	route := *target.Conversation
	var actual string
	err := o.st.db.QueryRowContext(ctx, `SELECT session_id FROM mobile_her_attachment_bindings
		WHERE owner_id=? AND device_id=? AND machine_id=? AND bot_id=? AND route=?`, target.Owner,
		target.Device, target.Machine, target.Bot, route).Scan(&actual)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return err
	}
	if !validHerManualID(actual) || route != "" && route != actual {
		actual = ""
	}
	if ctx.Err() != nil {
		return changed
	}
	return use(o, actual)
}

func (d *Device) MobileHerAttachmentBinding(ctx context.Context, target MobileHerAttachmentTarget) (session string, err error) {
	if !target.Valid() {
		return "", connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her attachment conversation"))
	}
	err = d.withMobileHerAttachmentBinding(ctx, target, func(_ *Owner, actual string) error {
		session = actual
		return nil
	})
	return
}

func (d *Device) enqueueMobileHerAttachments(ctx context.Context, o *Owner, send MobileHerQuotedSend,
	attachments *mobileHerAttachments) (*localv1.HerSendResponse, error) {
	target := MobileHerAttachmentTarget{Owner: send.Owner, Device: send.Device, Machine: send.Machine,
		Bot: send.Bot, Conversation: &send.Conversation}
	attachments.enqueueOnly = true
	attachments.admit = func(write func() error) error {
		return d.withMobileHerAttachmentBinding(ctx, target, func(current *Owner, actual string) error {
			if current != o || actual != send.Session {
				return connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted Her conversation changed"))
			}
			return write()
		})
	}
	return o.herSend(ctx, &localv1.HerSendRequest{
		Id: send.ID, MachineId: send.Machine, BotId: send.Bot, Conversation: send.Session,
		Text: send.Text, Locale: send.Locale,
	}, attachments, nil)
}

func (o *Owner) forgetMobileHerAttachment(machine, bot, session string) {
	o.herMu.Lock()
	defer o.herMu.Unlock()
	_, _ = o.st.db.Exec(`DELETE FROM mobile_her_attachment_bindings WHERE machine_id=?
		AND (?='' OR bot_id=?) AND (?='' OR session_id=?)`, machine, bot, bot, session, session)
}

func (o *Owner) forgetClosedMobileHerAttachment(scope *mobileHerHistoryScope, params []byte) {
	var close struct{ Reason string }
	if json.Unmarshal(params, &close) == nil && close.Reason == "closed" {
		o.forgetMobileHerAttachment(scope.connection.machine, scope.bot, scope.session)
	}
}
