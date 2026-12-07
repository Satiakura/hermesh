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

type MobileHerRoutineRemoveTarget struct {
	MobileHerReviewTarget
	Routine, Locale string
}

func (t MobileHerRoutineRemoveTarget) Valid() bool {
	return t.MobileHerReviewTarget.Valid() && herhost.ValidRoutineRemoveID(t.Routine) && len(t.Locale) <= 64
}

type mobileHerRoutineRemoveProof struct {
	target        MobileHerRoutineRemoveTarget
	lease         context.Context
	token, digest string
	until         time.Time
}

type mobileHerRoutineRemoveOffer struct {
	Routine string `json:"routine"`
	Token   string `json:"token"`
	Name    string `json:"name"`
	When    string `json:"when"`
	State   string `json:"state"`
}

type mobileHerRoutineRemoveResult struct {
	Routine string `json:"routine"`
	Removed bool   `json:"removed"`
}

func mobileRoutineChanged() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted Her conversation or reviewed task changed"))
}

func (scope *mobileHerHistoryScope) removeRoutineCall(ctx context.Context, active func() bool,
	target MobileHerRoutineRemoveTarget, method, digest string, out any,
) error {
	if !active() {
		return mobileRoutineChanged()
	}
	params, _ := json.Marshal(herhost.RoutineRemoveRequest{
		BotID: target.Bot, RoutineID: target.Routine, SessionID: target.Session, Digest: digest,
	})
	callCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	defer context.AfterFunc(scope.ctx, cancel)()
	reply, err := scope.host.HerCall(callCtx, &herv1.CallRequest{ConnectionId: scope.connection.id, Locale: target.Locale,
		Request: &herv1.Request{Method: method, Params: params}})
	if !active() {
		return mobileRoutineChanged()
	}
	if err != nil {
		return connect.NewError(connect.CodeOf(err), errors.New("could not verify the Her task operation"))
	}
	response := reply.GetResponse()
	if response.GetError().GetCode() == -32601 {
		return connect.NewError(connect.CodeUnimplemented, errors.New("this Her version does not support reviewed task removal"))
	}
	raw := response.GetResult()
	if response == nil || response.GetError() != nil || len(raw) > 8192 || !utf8.Valid(raw) || json.Unmarshal(raw, out) != nil {
		return mobileRoutineChanged()
	}
	return nil
}

func (d *Device) PrepareMobileHerRoutineRemove(ctx, lease context.Context, target MobileHerRoutineRemoveTarget) (*mobileHerRoutineRemoveOffer, error) {
	if !target.Valid() {
		return nil, mobileRoutineChanged()
	}
	scope, active, err := d.boundMobileHerReview(ctx, lease, target.MobileHerReviewTarget)
	if err != nil {
		return nil, err
	}
	scope.removeTask.Store(nil)
	var plan herhost.RoutineRemovePlan
	started := time.Now()
	if err := scope.removeRoutineCall(ctx, active, target, herhost.RoutineRemovePrepareMethod, "", &plan); err != nil {
		return nil, err
	}
	if !plan.Valid(target.Bot, target.Routine) {
		return nil, mobileRoutineChanged()
	}
	offer := mobileHerRoutineRemoveOffer{Routine: target.Routine, Token: randomHex(32), Name: plan.Name, When: plan.When, State: plan.State}
	scope.removeTask.Store(&mobileHerRoutineRemoveProof{target: target, lease: lease, token: offer.Token,
		digest: plan.Digest, until: started.Add(herhost.RoutineRemoveReviewTTL)})
	return &offer, nil
}

func (d *Device) CommitMobileHerRoutineRemove(ctx, lease context.Context, target MobileHerRoutineRemoveTarget, token string) (*mobileHerRoutineRemoveResult, error) {
	if !target.Valid() || !herhost.ValidMemoryClearToken(token) {
		return nil, mobileRoutineChanged()
	}
	scope, active, err := d.boundMobileHerReview(ctx, lease, target.MobileHerReviewTarget)
	if err != nil {
		return nil, err
	}
	proof := scope.removeTask.Load()
	if proof == nil || proof.target != target || proof.lease != lease || proof.token != token ||
		!time.Now().Before(proof.until) || !scope.removeTask.CompareAndSwap(proof, nil) {
		return nil, mobileRoutineChanged()
	}
	var receipt herhost.RoutineRemoveReceipt
	if err := scope.removeRoutineCall(ctx, active, target, herhost.RoutineRemoveCommitMethod, proof.digest, &receipt); err != nil {
		return nil, err
	}
	// The gateway has already checked the exact receipt and confirmed a new
	// prepare on the same held connection reports that the task is absent.
	if !receipt.Matches(target.Bot, target.Routine, proof.digest) {
		return nil, mobileRoutineChanged()
	}
	return &mobileHerRoutineRemoveResult{Routine: target.Routine, Removed: true}, nil
}
