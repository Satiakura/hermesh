package herhost

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"regexp"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
)

const (
	MemoryClearPrepareMethod = "bots/memory_clear_prepare"
	MemoryClearCommitMethod  = "bots/memory_clear_commit"
	MemoryClearReviewTTL     = 2 * time.Minute
)

type MemoryClearRequest struct {
	BotID     string `json:"bot_id"`
	SessionID string `json:"session_id"`
	Digest    string `json:"digest,omitempty"`
}

type MemoryClearPlan struct {
	BotID      string  `json:"bot_id"`
	Digest     string  `json:"digest"`
	FileCount  *int    `json:"file_count"`
	TotalBytes *uint64 `json:"total_bytes"`
}

func (plan MemoryClearPlan) Valid(bot string) bool {
	return plan.BotID == bot && ValidMemoryClearToken(plan.Digest) && plan.FileCount != nil && *plan.FileCount >= 0 &&
		*plan.FileCount <= 4096 && plan.TotalBytes != nil && *plan.TotalBytes <= 64<<20 &&
		(*plan.FileCount != 0 || *plan.TotalBytes == 0)
}

type MemoryClearReceipt struct {
	BotID     string `json:"bot_id"`
	Digest    string `json:"digest"`
	FileCount *int   `json:"file_count"`
	Cleared   bool   `json:"cleared"`
}

func (receipt MemoryClearReceipt) Matches(bot, digest string, files int) bool {
	return receipt.BotID == bot && receipt.Digest == digest && receipt.Cleared &&
		receipt.FileCount != nil && *receipt.FileCount == files
}

var memoryClearDigest = regexp.MustCompile(`^[0-9a-f]{64}$`)

func ValidMemoryClearToken(token string) bool { return memoryClearDigest.MatchString(token) }
func ValidMemoryClearBot(bot string) bool     { return botID.MatchString(bot) }

type memoryClearProof struct {
	digest string
	files  int
	until  time.Time
}

func (h *Host) clearMemoryCall(ctx context.Context, connection, method string, params []byte) (*herv1.CallResponse, error) {
	var input struct {
		BotID     string          `json:"bot_id"`
		SessionID string          `json:"session_id"`
		Digest    json.RawMessage `json:"digest"`
	}
	commit := method == MemoryClearCommitMethod
	var digest string
	decoder := json.NewDecoder(bytes.NewReader(params))
	decoder.DisallowUnknownFields()
	if len(params) > 1024 || !utf8.Valid(params) || decoder.Decode(&input) != nil || decoder.Decode(new(any)) != io.EOF ||
		!botID.MatchString(input.BotID) || input.SessionID == "" || len(input.SessionID) > 256 ||
		commit && (json.Unmarshal(input.Digest, &digest) != nil || !ValidMemoryClearToken(digest)) ||
		!commit && input.Digest != nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her memory review"))
	}
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the attached Her conversation or reviewed memory changed"))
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
	var proof *memoryClearProof
	if commit {
		proof = scope.clear.Load()
		if proof == nil || proof.digest != digest || !time.Now().Before(proof.until) || !scope.clear.CompareAndSwap(proof, nil) {
			return nil, changed
		}
	} else {
		scope.clear.Store(nil)
	}
	// Only the selected bot and optional reviewed digest cross the daemon
	// boundary. The attachment is checked by this gateway, not user input to Rust.
	body, _ := json.Marshal(struct {
		BotID  string `json:"bot_id"`
		Digest string `json:"digest,omitempty"`
	}{input.BotID, digest})
	reply, err := c.call(ctx, method, body)
	if !active() {
		return nil, changed
	}
	if err != nil || reply == nil || len(reply.GetResult()) > 2048 {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("could not verify the Her memory operation"))
	}
	if reply.GetError().GetCode() == -32601 {
		return nil, connect.NewError(connect.CodeUnimplemented, errors.New("this Her version does not support reviewed memory clearing"))
	}
	if reply.GetError() != nil {
		return nil, changed
	}
	if commit {
		var receipt MemoryClearReceipt
		if json.Unmarshal(reply.GetResult(), &receipt) != nil || !receipt.Matches(input.BotID, digest, proof.files) {
			return nil, changed
		}
		body, _ = json.Marshal(receipt)
	} else {
		var plan MemoryClearPlan
		if json.Unmarshal(reply.GetResult(), &plan) != nil || !plan.Valid(input.BotID) {
			return nil, changed
		}
		if *plan.FileCount > 0 {
			scope.clear.Store(&memoryClearProof{digest: plan.Digest, files: *plan.FileCount, until: time.Now().Add(MemoryClearReviewTTL)})
		}
		body, _ = json.Marshal(plan)
	}
	return &herv1.CallResponse{Response: &herv1.Response{Result: body}}, nil
}
