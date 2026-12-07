package owner

import (
	"context"
	"database/sql"
	"errors"
	"sync"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"

	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
)

type MobileHerOutboxTarget struct {
	Owner        string  `json:"owner"`
	Device       string  `json:"device"`
	Machine      string  `json:"machine"`
	Bot          string  `json:"bot"`
	Conversation *string `json:"conversation"`
	ID           string  `json:"id"`
}

// DiscardMobileHerWaiting stops retrying one exact local outbox entry.
// It never calls the remote host or recalls an already accepted message.
func (d *Device) DiscardMobileHerWaiting(ctx context.Context, target MobileHerOutboxTarget) error {
	if !screenID(target.Owner, 'o') || len(target.Device) != 52 || !screenID(target.Machine, 'm') ||
		!validHerManualID(target.Bot) || target.Conversation == nil ||
		(*target.Conversation != "" && !validHerManualID(*target.Conversation)) || !herInputID(target.ID) {
		return connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her outbox message"))
	}
	var owner *Owner
	var delivery *sync.Mutex
	defer func() {
		if delivery != nil {
			delivery.Unlock()
		}
	}()
	// Keep the profile and root identity pinned through this short local write.
	// Do not wait behind a delivery: by then the message may already be there.
	err := func() error {
		d.mu.Lock()
		defer d.mu.Unlock()
		owner = d.profiles[d.current]
		changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
		if owner == nil || ctx.Err() != nil {
			return changed
		}
		owner.mu.Lock()
		defer owner.mu.Unlock()
		if owner.ownerID != target.Owner || owner.rootPub == nil || identity.KeyID(owner.rootPub) != target.Device ||
			owner.signedOut || owner.removed || owner.wiping || owner.leavingPhase != "" {
			return changed
		}
		bot := owner.herBotLock(target.Machine, target.Bot)
		if !bot.TryLock() {
			return connect.NewError(connect.CodeAborted, errors.New("Her is delivering a waiting message"))
		}
		delivery = bot
		return owner.st.discardHerWaiting(ctx, target)
	}()
	if err != nil {
		return err
	}
	owner.dropPictures(target.ID)
	owner.dropMobileHerWaitingFiles(&localv1.HerWaiting{Id: target.ID, MachineId: target.Machine,
		BotId: target.Bot, Conversation: *target.Conversation})
	owner.wakeHer()
	return nil
}

func (s *store) discardHerWaiting(ctx context.Context, target MobileHerOutboxTarget) error {
	gone := connect.NewError(connect.CodeNotFound, errors.New("the message is no longer in this Her outbox"))
	var wire []byte
	err := s.db.QueryRowContext(ctx, `SELECT waiting FROM her_waiting WHERE id=? AND machine_id=? AND bot_id=?`,
		target.ID, target.Machine, target.Bot).Scan(&wire)
	if errors.Is(err, sql.ErrNoRows) {
		return gone
	}
	if err != nil {
		return err
	}
	row := &localv1.HerWaiting{}
	if proto.Unmarshal(wire, row) != nil || row.Id != target.ID || row.MachineId != target.Machine ||
		row.BotId != target.Bot || row.Conversation != *target.Conversation {
		return gone
	}
	result, err := s.db.ExecContext(ctx, `DELETE FROM her_waiting WHERE id=? AND machine_id=? AND bot_id=? AND waiting=?`,
		target.ID, target.Machine, target.Bot, wire)
	if err != nil {
		return err
	}
	n, err := result.RowsAffected()
	if err != nil {
		return err
	}
	if n != 1 {
		return gone
	}
	return nil
}
