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
	"github.com/hermeshai/hermesh/pkg/identity"
)

type MobileHerReviewTarget struct {
	Owner, Device, Machine, Bot, Session, Connection string
}

type MobileHerMemoryClearTarget = MobileHerReviewTarget

func (target MobileHerReviewTarget) Valid() bool {
	return screenID(target.Owner, 'o') && len(target.Device) == 52 && screenID(target.Machine, 'm') &&
		herhost.ValidMemoryClearBot(target.Bot) && validHerManualID(target.Session) && validHerManualID(target.Connection)
}

type mobileHerMemoryClearOffer struct {
	Bot        string `json:"bot"`
	Token      string `json:"token,omitempty"`
	FileCount  int    `json:"fileCount"`
	TotalBytes uint64 `json:"totalBytes"`
}

type mobileHerMemoryClearResult struct {
	Bot       string `json:"bot"`
	Cleared   bool   `json:"cleared"`
	FileCount int    `json:"fileCount"`
}

type mobileHerMemoryClearProof struct {
	target MobileHerMemoryClearTarget
	lease  context.Context
	offer  mobileHerMemoryClearOffer
	digest string
	until  time.Time
}

func mobileHerMemoryClearChanged() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted Her conversation or memory changed"))
}

func (d *Device) mobileHerReviewOwner(ctx, lease context.Context, target MobileHerReviewTarget) (*Owner, func() bool) {
	o := d.owner()
	current := func() bool {
		if o == nil || ctx.Err() != nil || lease == nil || lease.Err() != nil || d.owner() != o {
			return false
		}
		o.mu.Lock()
		defer o.mu.Unlock()
		return o.ownerID == target.Owner && o.rootPub != nil && identity.KeyID(o.rootPub) == target.Device &&
			!o.signedOut && !o.removed && !o.wiping && o.leavingPhase == ""
	}
	return o, current
}

func (d *Device) boundMobileHerReview(ctx, lease context.Context, target MobileHerReviewTarget) (*mobileHerHistoryScope, func() bool, error) {
	if lease == nil || !target.Valid() {
		return nil, nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her conversation review"))
	}
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted Her conversation changed"))
	o, current := d.mobileHerReviewOwner(ctx, lease, target)
	if !current() {
		return nil, nil, changed
	}
	value, _ := o.herHistory.Load(mobileHerConnection{target.Machine, target.Connection})
	scope, _ := value.(*mobileHerHistoryScope)
	if scope == nil || scope.ctx.Err() != nil || scope.bot != target.Bot || scope.session != target.Session {
		return nil, nil, changed
	}
	return scope, func() bool { return current() && scope.ctx.Err() == nil }, nil
}

func (scope *mobileHerHistoryScope) clearMemoryCall(ctx context.Context, active func() bool, method string, params []byte,
	limit int, out any,
) error {
	if !active() {
		return mobileHerMemoryClearChanged()
	}
	callCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	defer context.AfterFunc(scope.ctx, cancel)()
	reply, err := scope.host.HerCall(callCtx, &herv1.CallRequest{ConnectionId: scope.connection.id,
		Request: &herv1.Request{Method: method, Params: params}})
	if !active() {
		return mobileHerMemoryClearChanged()
	}
	if err != nil {
		return connect.NewError(connect.CodeOf(err), errors.New("could not verify the Her memory operation"))
	}
	response := reply.GetResponse()
	if response.GetError().GetCode() == -32601 {
		return connect.NewError(connect.CodeUnimplemented, errors.New("this Her version does not support reviewed memory clearing"))
	}
	raw := response.GetResult()
	if response == nil || response.GetError() != nil || len(raw) > limit ||
		!utf8.Valid(raw) || json.Unmarshal(raw, out) != nil {
		return mobileHerMemoryClearChanged()
	}
	return nil
}

func (d *Device) PrepareMobileHerMemoryClear(ctx, lease context.Context, target MobileHerMemoryClearTarget) (*mobileHerMemoryClearOffer, error) {
	scope, active, err := d.boundMobileHerReview(ctx, lease, target)
	if err != nil {
		return nil, err
	}
	scope.clearMemory.Store(nil)
	params, _ := json.Marshal(herhost.MemoryClearRequest{BotID: target.Bot, SessionID: target.Session})
	var plan herhost.MemoryClearPlan
	started := time.Now()
	if err := scope.clearMemoryCall(ctx, active, herhost.MemoryClearPrepareMethod, params, 2048, &plan); err != nil {
		return nil, err
	}
	if !plan.Valid(target.Bot) {
		return nil, mobileHerMemoryClearChanged()
	}
	offer := mobileHerMemoryClearOffer{Bot: target.Bot, FileCount: *plan.FileCount, TotalBytes: *plan.TotalBytes}
	if offer.FileCount != 0 {
		offer.Token = randomHex(32)
		scope.clearMemory.Store(&mobileHerMemoryClearProof{target: target, lease: lease, offer: offer,
			digest: plan.Digest, until: started.Add(herhost.MemoryClearReviewTTL)})
	}
	return &offer, nil
}

func (d *Device) CommitMobileHerMemoryClear(ctx, lease context.Context, target MobileHerMemoryClearTarget, token string) (*mobileHerMemoryClearResult, error) {
	if !herhost.ValidMemoryClearToken(token) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her memory review token"))
	}
	scope, active, err := d.boundMobileHerReview(ctx, lease, target)
	if err != nil {
		return nil, err
	}
	proof := scope.clearMemory.Load()
	if proof == nil || proof.target != target || proof.lease != lease || proof.offer.Token != token ||
		!time.Now().Before(proof.until) || !scope.clearMemory.CompareAndSwap(proof, nil) {
		return nil, mobileHerMemoryClearChanged()
	}
	params, _ := json.Marshal(herhost.MemoryClearRequest{BotID: target.Bot, SessionID: target.Session, Digest: proof.digest})
	var receipt herhost.MemoryClearReceipt
	if err := scope.clearMemoryCall(ctx, active, herhost.MemoryClearCommitMethod, params, 2048, &receipt); err != nil {
		return nil, err
	}
	if !receipt.Matches(target.Bot, proof.digest, proof.offer.FileCount) {
		return nil, mobileHerMemoryClearChanged()
	}
	params, _ = json.Marshal(map[string]string{"bot_id": target.Bot})
	var catalog struct {
		Text  *string
		Pages []json.RawMessage
	}
	if err := scope.clearMemoryCall(ctx, active, "bots/memory", params, 2<<20, &catalog); err != nil {
		return nil, err
	}
	if catalog.Text == nil || *catalog.Text != "" || len(catalog.Pages) != 0 {
		return nil, mobileHerMemoryClearChanged()
	}
	return &mobileHerMemoryClearResult{Bot: target.Bot, Cleared: true, FileCount: proof.offer.FileCount}, nil
}
