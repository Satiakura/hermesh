package herhost

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
)

const (
	MainClearPrepareMethod = "bots/clear_prepare"
	MainClearCommitMethod  = "bots/clear_commit"
	MainClearReviewTTL     = 2 * time.Minute
)

type MainClearRequest struct {
	BotID     string `json:"bot_id"`
	SessionID string `json:"session_id"`
	Digest    string `json:"digest,omitempty"`
}

type MainClearPlan struct {
	BotID        string `json:"bot_id"`
	SessionID    string `json:"session_id"`
	Digest       string `json:"digest"`
	MessageCount *int   `json:"message_count"`
}

func (p MainClearPlan) Valid(bot, session string) bool {
	return p.BotID == bot && p.SessionID == session && ValidMemoryClearToken(p.Digest) &&
		p.MessageCount != nil && *p.MessageCount >= 0 && *p.MessageCount <= 100_000_000
}

type MainClearReceipt struct {
	BotID     string `json:"bot_id"`
	SessionID string `json:"session_id"`
	Digest    string `json:"digest"`
	Cleared   bool   `json:"cleared"`
}

func (r MainClearReceipt) Matches(bot, session, digest string) bool {
	return r.BotID == bot && r.SessionID == session && r.Digest == digest && r.Cleared
}

type mainClearProof struct {
	digest string
	until  time.Time
}

func (h *Host) clearMainCall(ctx context.Context, connection, method string, raw []byte) (*herv1.CallResponse, error) {
	var input struct {
		BotID     string          `json:"bot_id"`
		SessionID string          `json:"session_id"`
		Digest    json.RawMessage `json:"digest"`
	}
	commit := method == MainClearCommitMethod
	var digest string
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.DisallowUnknownFields()
	if len(raw) > 1024 || !utf8.Valid(raw) || decoder.Decode(&input) != nil || decoder.Decode(new(any)) != io.EOF ||
		!botID.MatchString(input.BotID) || input.SessionID == "" || len(input.SessionID) > 256 ||
		commit && (json.Unmarshal(input.Digest, &digest) != nil || !ValidMemoryClearToken(digest)) ||
		!commit && input.Digest != nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her main conversation review"))
	}
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the reviewed Her main conversation changed"))
	c := h.held(connection)
	if c == nil {
		return nil, changed
	}
	scope := c.memory.Load()
	if scope == nil || scope.BotID != input.BotID || scope.SessionID != input.SessionID {
		return nil, changed
	}
	active := func() bool {
		select {
		case <-c.done:
			return false
		default:
			return ctx.Err() == nil && h.held(connection) == c && c.memory.Load() == scope
		}
	}
	if !active() {
		return nil, changed
	}
	var verifier *conn
	if commit {
		p := scope.mainClear.Load()
		if p == nil || p.digest != digest || !time.Now().Before(p.until) || !scope.mainClear.CompareAndSwap(p, nil) {
			return nil, changed
		}
		var err error
		verifier, err = h.dial(ctx, false)
		if err != nil {
			return nil, err
		}
		defer verifier.Close()
		if !active() {
			return nil, changed
		}
	} else {
		scope.mainClear.Store(nil)
	}
	body, _ := json.Marshal(MainClearRequest{BotID: input.BotID, SessionID: input.SessionID, Digest: digest})
	reply, err := c.call(ctx, method, body)
	unverified := connect.NewError(connect.CodeUnavailable, errors.New("could not verify clearing the Her conversation"))
	if ctx.Err() != nil || err != nil || reply == nil || len(reply.GetResult()) > 2048 || !utf8.Valid(reply.GetResult()) {
		return nil, unverified
	}
	if reply.GetError().GetCode() == -32601 {
		return nil, connect.NewError(connect.CodeUnimplemented, errors.New("this Her version cannot review conversation clearing"))
	}
	if reply.GetError() != nil {
		return nil, changed
	}
	if !commit {
		var plan MainClearPlan
		if !active() || json.Unmarshal(reply.GetResult(), &plan) != nil || !plan.Valid(input.BotID, input.SessionID) {
			return nil, changed
		}
		scope.mainClear.Store(&mainClearProof{digest: plan.Digest, until: time.Now().Add(MainClearReviewTTL)})
		body, _ = json.Marshal(plan)
	} else {
		var receipt MainClearReceipt
		if json.Unmarshal(reply.GetResult(), &receipt) != nil || !receipt.Matches(input.BotID, input.SessionID, digest) {
			return nil, unverified
		}
		// Clearing is expected to detach the old native conversation. The
		// separate authenticated connection asks only about that exact old ID.
		probe, _ := json.Marshal(MainClearRequest{BotID: input.BotID, SessionID: input.SessionID})
		result, err := verifier.call(ctx, MainClearPrepareMethod, probe)
		if err != nil || !mainClearAbsent(result.GetError()) {
			return nil, unverified
		}
		body, _ = json.Marshal(receipt)
	}
	return &herv1.CallResponse{Response: &herv1.Response{Result: body}}, nil
}

func mainClearAbsent(err *herv1.Error) bool {
	var fields struct{ Kind string }
	return err.GetCode() == -32002 && len(err.GetData()) <= 256 &&
		json.Unmarshal(err.GetData(), &fields) == nil && fields.Kind == "session_not_found"
}
