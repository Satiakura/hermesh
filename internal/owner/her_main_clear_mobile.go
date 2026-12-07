package owner

import (
	"context"
	"encoding/json"
	"errors"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/internal/herhost"
)

type mobileHerMainClearProof struct {
	target        MobileHerReviewTarget
	lease         context.Context
	token, digest string
	until         time.Time
}

type mobileHerMainClearOffer struct {
	Bot          string `json:"bot"`
	OldSession   string `json:"oldSession"`
	Token        string `json:"token"`
	MessageCount int    `json:"messageCount"`
}

type mobileHerMainClearResult struct {
	Bot        string `json:"bot"`
	OldSession string `json:"oldSession"`
	Cleared    bool   `json:"cleared"`
}

func mobileHerMainChanged() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("the reviewed Her main conversation changed"))
}

// The bot's delivery lock excludes both immediate sends and replay while an
// idle clear is in progress. Never let an old logical-main row attach to a
// replacement native conversation.
func (o *Owner) checkMobileHerMainWaiting(target MobileHerReviewTarget) error {
	rows, err := o.st.herWaiting(target.Machine, target.Bot)
	if err != nil {
		return connect.NewError(connect.CodeUnavailable, errors.New("could not verify the local Her outbox"))
	}
	for _, row := range rows {
		if route := row.GetConversation(); route == "" || route == target.Session {
			return connect.NewError(connect.CodeFailedPrecondition, errors.New("send or discard waiting messages in this Her conversation first"))
		}
	}
	return nil
}

func (scope *mobileHerHistoryScope) mainClearCall(ctx context.Context, target MobileHerReviewTarget,
	method, digest string, out any,
) error {
	params, _ := json.Marshal(herhost.MainClearRequest{BotID: target.Bot, SessionID: target.Session, Digest: digest})
	reply, err := scope.host.HerCall(ctx, &herv1.CallRequest{ConnectionId: scope.connection.id,
		Request: &herv1.Request{Method: method, Params: params}})
	if err != nil {
		return connect.NewError(connect.CodeOf(err), errors.New("could not confirm clearing the Her conversation"))
	}
	response := reply.GetResponse()
	if response.GetError().GetCode() == -32601 {
		return connect.NewError(connect.CodeUnimplemented, errors.New("this Her version cannot review conversation clearing"))
	}
	raw := response.GetResult()
	if response == nil || response.GetError() != nil || len(raw) > 2048 || !utf8.Valid(raw) || json.Unmarshal(raw, out) != nil {
		return mobileHerMainChanged()
	}
	return nil
}

func (d *Device) PrepareMobileHerMainClear(ctx, lease context.Context, target MobileHerReviewTarget) (*mobileHerMainClearOffer, error) {
	scope, active, err := d.boundMobileHerReview(ctx, lease, target)
	if err != nil {
		return nil, err
	}
	o, current := d.mobileHerReviewOwner(ctx, lease, target)
	if scope.conversation != "" || !active() || !current() {
		return nil, mobileHerMainChanged()
	}
	scope.clearMain.Store(nil)
	if err := o.checkMobileHerMainWaiting(target); err != nil {
		return nil, err
	}
	var plan herhost.MainClearPlan
	started := time.Now()
	reviewCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	defer context.AfterFunc(scope.ctx, cancel)()
	if err := scope.mainClearCall(reviewCtx, target, herhost.MainClearPrepareMethod, "", &plan); err != nil {
		return nil, err
	}
	if !active() || !plan.Valid(target.Bot, target.Session) {
		return nil, mobileHerMainChanged()
	}
	offer := mobileHerMainClearOffer{Bot: target.Bot, OldSession: target.Session, Token: randomHex(32), MessageCount: *plan.MessageCount}
	scope.clearMain.Store(&mobileHerMainClearProof{target: target, lease: lease, token: offer.Token,
		digest: plan.Digest, until: started.Add(herhost.MainClearReviewTTL)})
	return &offer, nil
}

func (d *Device) CommitMobileHerMainClear(ctx, lease context.Context, target MobileHerReviewTarget, token string) (*mobileHerMainClearResult, error) {
	if !herhost.ValidMemoryClearToken(token) {
		return nil, mobileHerMainChanged()
	}
	scope, active, err := d.boundMobileHerReview(ctx, lease, target)
	if err != nil {
		return nil, err
	}
	o, current := d.mobileHerReviewOwner(ctx, lease, target)
	if scope.conversation != "" || !active() || !current() {
		return nil, mobileHerMainChanged()
	}
	proof := scope.clearMain.Load()
	if proof == nil || proof.target != target || proof.lease != lease || proof.token != token ||
		!time.Now().Before(proof.until) || !scope.clearMain.CompareAndSwap(proof, nil) {
		return nil, mobileHerMainChanged()
	}
	bot := o.herBotLock(target.Machine, target.Bot)
	bot.Lock()
	defer bot.Unlock()
	if !active() || !current() {
		return nil, mobileHerMainChanged()
	}
	if err := o.checkMobileHerMainWaiting(target); err != nil {
		return nil, err
	}
	var receipt herhost.MainClearReceipt
	// The commit itself is allowed to detach the old conversation. Keep
	// the independently verified response tied to the same workspace lease.
	if err := scope.mainClearCall(ctx, target, herhost.MainClearCommitMethod, proof.digest, &receipt); err != nil {
		return nil, err
	}
	if !current() || !receipt.Matches(target.Bot, target.Session, proof.digest) {
		return nil, mobileHerMainChanged()
	}
	o.forgetMobileHerAttachment(target.Machine, target.Bot, target.Session)
	o.dropClearedHerSnapshot(target.Machine, target.Session)
	return &mobileHerMainClearResult{Bot: target.Bot, OldSession: target.Session, Cleared: true}, nil
}

func (o *Owner) dropClearedHerSnapshot(machine, session string) {
	_, raw, err := o.st.herKept(machine)
	var snapshot struct {
		Session struct {
			ID string `json:"session_id"`
		} `json:"session"`
	}
	if err == nil && json.Unmarshal(raw, &snapshot) == nil && snapshot.Session.ID == session {
		_, _ = o.st.db.Exec(`DELETE FROM her_conversations WHERE machine_id=? AND snapshot=?`, machine, raw)
	}
}
