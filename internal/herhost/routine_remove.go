package herhost

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"regexp"
	"strings"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
)

const (
	RoutineRemovePrepareMethod = "bots/routine_delete_prepare"
	RoutineRemoveCommitMethod  = "bots/routine_delete_commit"
	RoutineRemoveReviewTTL     = 2 * time.Minute
)

var routineRemoveID = regexp.MustCompile(`^[A-Za-z0-9_.-]{1,128}$`)

func ValidRoutineRemoveID(id string) bool {
	return routineRemoveID.MatchString(id) && id != "." && id != ".."
}

type RoutineRemoveRequest struct {
	BotID     string `json:"bot_id"`
	RoutineID string `json:"routine_id"`
	SessionID string `json:"session_id,omitempty"`
	Digest    string `json:"digest,omitempty"`
}

type RoutineRemovePlan struct {
	BotID     string `json:"bot_id"`
	RoutineID string `json:"routine_id"`
	Digest    string `json:"digest"`
	Name      string `json:"name"`
	When      string `json:"when"`
	State     string `json:"state"`
}

func (p RoutineRemovePlan) Valid(bot, routine string) bool {
	return p.BotID == bot && p.RoutineID == routine && ValidMemoryClearToken(p.Digest) &&
		strings.TrimSpace(p.Name) != "" && len(p.Name) <= 1024 && len(p.When) <= 4096 &&
		(p.State == "active" || p.State == "paused" || p.State == "finished")
}

type RoutineRemoveReceipt struct {
	BotID     string `json:"bot_id"`
	RoutineID string `json:"routine_id"`
	Digest    string `json:"digest"`
	Removed   bool   `json:"removed"`
}

func (r RoutineRemoveReceipt) Matches(bot, routine, digest string) bool {
	return r.BotID == bot && r.RoutineID == routine && r.Digest == digest && r.Removed
}

type routineRemoveProof struct {
	routine, digest string
	until           time.Time
}

func (h *Host) removeRoutineCall(ctx context.Context, connection, method string, raw []byte) (*herv1.CallResponse, error) {
	var input struct {
		BotID     string          `json:"bot_id"`
		RoutineID string          `json:"routine_id"`
		SessionID string          `json:"session_id"`
		Digest    json.RawMessage `json:"digest"`
	}
	commit := method == RoutineRemoveCommitMethod
	var digest string
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.DisallowUnknownFields()
	if len(raw) > 1536 || !utf8.Valid(raw) || decoder.Decode(&input) != nil || decoder.Decode(new(any)) != io.EOF ||
		!botID.MatchString(input.BotID) || !ValidRoutineRemoveID(input.RoutineID) ||
		input.SessionID == "" || len(input.SessionID) > 256 ||
		commit && (json.Unmarshal(input.Digest, &digest) != nil || !ValidMemoryClearToken(digest)) ||
		!commit && input.Digest != nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her task review"))
	}
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the attached Her conversation or reviewed task changed"))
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
	if commit {
		proof := scope.routine.Load()
		if proof == nil || proof.routine != input.RoutineID || proof.digest != digest ||
			!time.Now().Before(proof.until) || !scope.routine.CompareAndSwap(proof, nil) {
			return nil, changed
		}
	} else {
		scope.routine.Store(nil)
	}
	body, _ := json.Marshal(RoutineRemoveRequest{BotID: input.BotID, RoutineID: input.RoutineID, Digest: digest})
	reply, err := c.call(ctx, method, body)
	if !active() {
		return nil, changed
	}
	unverified := connect.NewError(connect.CodeUnavailable, errors.New("could not verify the Her task removal"))
	if err != nil || reply == nil || len(reply.GetResult()) > 8192 || !utf8.Valid(reply.GetResult()) {
		return nil, unverified
	}
	switch reply.GetError().GetCode() {
	case -32601:
		return nil, connect.NewError(connect.CodeUnimplemented, errors.New("this Her version does not support reviewed task removal"))
	case -32044:
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the scheduled task is running"))
	}
	if reply.GetError() != nil {
		return nil, changed
	}
	if !commit {
		var plan RoutineRemovePlan
		if json.Unmarshal(reply.GetResult(), &plan) != nil || !plan.Valid(input.BotID, input.RoutineID) {
			return nil, unverified
		}
		scope.routine.Store(&routineRemoveProof{routine: input.RoutineID, digest: plan.Digest, until: time.Now().Add(RoutineRemoveReviewTTL)})
		body, _ = json.Marshal(plan)
	} else {
		var receipt RoutineRemoveReceipt
		if json.Unmarshal(reply.GetResult(), &receipt) != nil || !receipt.Matches(input.BotID, input.RoutineID, digest) {
			return nil, unverified
		}
		probe, _ := json.Marshal(RoutineRemoveRequest{BotID: input.BotID, RoutineID: input.RoutineID})
		current, err := c.call(ctx, RoutineRemovePrepareMethod, probe)
		if !active() {
			return nil, changed
		}
		if err != nil || !routineAbsent(current.GetError()) {
			return nil, unverified
		}
		body, _ = json.Marshal(receipt)
	}
	return &herv1.CallResponse{Response: &herv1.Response{Result: body}}, nil
}

func routineAbsent(err *herv1.Error) bool {
	var result struct{ Kind string }
	return err.GetCode() == -32043 && len(err.GetData()) <= 256 &&
		json.Unmarshal(err.GetData(), &result) == nil && result.Kind == "routine_not_found"
}
