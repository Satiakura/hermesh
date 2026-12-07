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

type MobileHerManualCardTarget struct {
	MobileHerReviewTarget
	Card string
}

func (t MobileHerManualCardTarget) Valid() bool {
	return t.MobileHerReviewTarget.Valid() && herhost.ValidHerManualCardID(t.Card)
}

type MobileHerManualCardReview struct {
	Bot        string `json:"bot"`
	Session    string `json:"session"`
	Card       string `json:"card"`
	Mode       string `json:"mode"`
	State      string `json:"state"`
	Origin     string `json:"origin"`
	Host       string `json:"host"`
	ExpiresAt  string `json:"expiresAt"`
	VerifyOnly bool   `json:"verifyOnly"`
	AskedBy    string `json:"askedBy"`
	Digest     string `json:"digest"`
}

type MobileHerManualCardDecline struct {
	Bot      string `json:"bot"`
	Session  string `json:"session"`
	Card     string `json:"card"`
	Digest   string `json:"digest"`
	Declined bool   `json:"declined"`
}

type mobileHerManualCardProof struct {
	lease        context.Context
	card, digest string
	until        time.Time
}

func mobileHerManualCardChanged() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("the attached Her conversation or sign-in request changed"))
}

func (scope *mobileHerHistoryScope) manualCardCall(ctx context.Context, active func() bool,
	method, card, digest string, result any,
) error {
	callCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	defer context.AfterFunc(scope.ctx, cancel)()
	if !active() {
		return mobileHerManualCardChanged()
	}
	params, _ := json.Marshal(herhost.HerManualCardRequest{
		BotID: scope.bot, SessionID: scope.session, CardID: card, Digest: digest,
	})
	reply, err := scope.host.HerCall(callCtx, &herv1.CallRequest{ConnectionId: scope.connection.id,
		Request: &herv1.Request{Method: method, Params: params}})
	if !active() {
		return mobileHerManualCardChanged()
	}
	if err != nil {
		return connect.NewError(connect.CodeOf(err), errors.New("could not verify the Her sign-in request"))
	}
	response := reply.GetResponse()
	if response.GetError().GetCode() == -32601 {
		return connect.NewError(connect.CodeUnimplemented, errors.New("this Her version does not support reviewed sign-in declines"))
	}
	raw := response.GetResult()
	if response.GetError() != nil || len(raw) > 2048 || !utf8.Valid(raw) || json.Unmarshal(raw, result) != nil {
		return mobileHerManualCardChanged()
	}
	return nil
}

func (d *Device) ReviewMobileHerManualCard(ctx, lease context.Context, target MobileHerManualCardTarget) (*MobileHerManualCardReview, error) {
	if !target.Valid() {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her sign-in review"))
	}
	scope, active, err := d.boundMobileHerReview(ctx, lease, target.MobileHerReviewTarget)
	if err != nil {
		return nil, err
	}
	scope.manualCard.Store(nil)
	var review herhost.HerManualCardReview
	started := time.Now()
	if err := scope.manualCardCall(ctx, active, herhost.HerManualCardReviewMethod, target.Card, "", &review); err != nil {
		return nil, err
	}
	expires, valid := review.Validate(target.Session, target.Card)
	until := started.Add(herhost.HerManualCardReviewTTL)
	if expires.Before(until) {
		until = expires
	}
	if !valid || !active() || !time.Now().Before(until) {
		return nil, mobileHerManualCardChanged()
	}
	scope.manualCard.Store(&mobileHerManualCardProof{lease: lease, card: target.Card, digest: review.Digest,
		until: until})
	return &MobileHerManualCardReview{Bot: target.Bot, Session: target.Session, Card: target.Card, Mode: review.Mode,
		State: review.State, Origin: review.Origin, Host: review.Host, ExpiresAt: review.ExpiresAt,
		VerifyOnly: *review.VerifyOnly, AskedBy: review.AskedBy, Digest: review.Digest}, nil
}

func (d *Device) DeclineMobileHerManualCard(ctx, lease context.Context, target MobileHerManualCardTarget, digest string) (*MobileHerManualCardDecline, error) {
	if !target.Valid() || !herhost.ValidHerManualCardDigest(digest) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her sign-in review"))
	}
	scope, active, err := d.boundMobileHerReview(ctx, lease, target.MobileHerReviewTarget)
	if err != nil {
		return nil, err
	}
	proof := scope.manualCard.Load()
	if proof == nil || proof.lease != lease || proof.card != target.Card || proof.digest != digest ||
		!time.Now().Before(proof.until) || !scope.manualCard.CompareAndSwap(proof, nil) {
		return nil, mobileHerManualCardChanged()
	}
	var receipt herhost.HerManualCardDecline
	if err := scope.manualCardCall(ctx, active, herhost.HerManualCardDeclineMethod, target.Card, digest, &receipt); err != nil {
		return nil, err
	}
	if !receipt.Matches(target.Session, target.Card, digest) || !active() {
		return nil, mobileHerManualCardChanged()
	}
	return &MobileHerManualCardDecline{Bot: target.Bot, Session: target.Session, Card: target.Card,
		Digest: digest, Declined: true}, nil
}
