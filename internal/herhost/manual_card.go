package herhost

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/netip"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
)

const (
	HerManualCardReviewMethod  = "cards/mobile_manual_review"
	HerManualCardDeclineMethod = "cards/mobile_manual_decline"
	HerManualCardReviewTTL     = 2 * time.Minute
)

var (
	herManualCardID = regexp.MustCompile(`^c_[a-z0-9]{10}$`)
	herManualDigest = regexp.MustCompile(`^[0-9a-f]{64}$`)
	herManualDomain = regexp.MustCompile(`^[a-z0-9._-]+$`)
)

func ValidHerManualCardID(card string) bool { return herManualCardID.MatchString(card) }

func ValidHerManualCardDigest(digest string) bool { return herManualDigest.MatchString(digest) }

type HerManualCardRequest struct {
	BotID     string `json:"bot_id,omitempty"`
	SessionID string `json:"session_id"`
	CardID    string `json:"card_id"`
	Digest    string `json:"digest,omitempty"`
}

type HerManualCardReview struct {
	SessionID  string `json:"session_id"`
	CardID     string `json:"card_id"`
	Mode       string `json:"mode"`
	State      string `json:"state"`
	Origin     string `json:"origin"`
	Host       string `json:"host"`
	ExpiresAt  string `json:"expires_at"`
	VerifyOnly *bool  `json:"verify_only"`
	AskedBy    string `json:"asked_by"`
	Digest     string `json:"digest"`
}

func (r HerManualCardReview) Validate(session, card string) (time.Time, bool) {
	expires, err := time.Parse(time.RFC3339, r.ExpiresAt)
	return expires, err == nil && r.SessionID == session && r.CardID == card &&
		r.Mode == "fill" && r.State == "open" && r.VerifyOnly != nil &&
		(r.AskedBy == "owner" || r.AskedBy == "her") && ValidHerManualCardDigest(r.Digest) &&
		validHerManualOrigin(r.Origin, r.Host)
}

type HerManualCardDecline struct {
	SessionID string `json:"session_id"`
	CardID    string `json:"card_id"`
	Digest    string `json:"digest"`
	Declined  bool   `json:"declined"`
}

func (r HerManualCardDecline) Matches(session, card, digest string) bool {
	return r.SessionID == session && r.CardID == card && r.Digest == digest && r.Declined
}

func validHerManualOrigin(origin, host string) bool {
	u, err := url.Parse(origin)
	if err != nil || u == nil || host == "" || len(host) > 253 || host != u.Host ||
		origin != u.Scheme+"://"+host {
		return false
	}
	name, port := u.Hostname(), u.Port()
	if port != "" {
		n, err := strconv.Atoi(port)
		if err != nil || n < 1 || n > 65535 || port != strconv.Itoa(n) ||
			u.Scheme == "https" && n == 443 || u.Scheme == "http" && n == 80 {
			return false
		}
	}
	ip, ipErr := netip.ParseAddr(name)
	if !herManualDomain.MatchString(name) && (ipErr != nil || ip.Zone() != "") {
		return false
	}
	expectedHost := name
	if ip.Is6() {
		expectedHost = "[" + name + "]"
	}
	if port != "" {
		expectedHost += ":" + port
	}
	if host != expectedHost {
		return false
	}
	return u.Scheme == "https" || u.Scheme == "http" && (name == "localhost" || ip.IsLoopback())
}

type herManualCardProof struct {
	card, digest string
	until        time.Time
}

func herManualCardChanged() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("the attached Her conversation or sign-in request changed"))
}

func (h *Host) mobileManualCardCall(ctx context.Context, connection, method string, raw []byte) (*herv1.CallResponse, error) {
	var input struct {
		BotID     string          `json:"bot_id"`
		SessionID string          `json:"session_id"`
		CardID    string          `json:"card_id"`
		Digest    json.RawMessage `json:"digest"`
	}
	declining := method == HerManualCardDeclineMethod
	var digest string
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	if len(raw) > 1536 || !utf8.Valid(raw) || dec.Decode(&input) != nil || dec.Decode(new(any)) != io.EOF ||
		!botID.MatchString(input.BotID) || input.SessionID == "" || len(input.SessionID) > 256 ||
		strings.ContainsFunc(input.SessionID, func(c rune) bool { return unicode.IsControl(c) || unicode.IsSpace(c) }) ||
		!ValidHerManualCardID(input.CardID) ||
		declining && (json.Unmarshal(input.Digest, &digest) != nil || !ValidHerManualCardDigest(digest)) ||
		!declining && input.Digest != nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her sign-in review"))
	}
	c := h.held(connection)
	if c == nil {
		return nil, herManualCardChanged()
	}
	scope := c.memory.Load()
	if scope == nil || scope.BotID != input.BotID || scope.SessionID != input.SessionID {
		return nil, herManualCardChanged()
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
		return nil, herManualCardChanged()
	}
	started := time.Now()
	if declining {
		proof := scope.manualCard.Load()
		if proof == nil || proof.card != input.CardID || proof.digest != digest ||
			!started.Before(proof.until) || !scope.manualCard.CompareAndSwap(proof, nil) {
			return nil, herManualCardChanged()
		}
	} else {
		scope.manualCard.Store(nil)
	}
	body, _ := json.Marshal(HerManualCardRequest{SessionID: input.SessionID, CardID: input.CardID, Digest: digest})
	reply, err := c.call(ctx, method, body)
	if !active() {
		return nil, herManualCardChanged()
	}
	unverified := connect.NewError(connect.CodeUnavailable, errors.New("could not verify the Her sign-in request"))
	if err != nil || reply == nil || len(reply.GetResult()) > 2048 || !utf8.Valid(reply.GetResult()) {
		return nil, unverified
	}
	if reply.GetError().GetCode() == -32601 {
		return nil, connect.NewError(connect.CodeUnimplemented, errors.New("this Her version does not support reviewed sign-in declines"))
	}
	if reply.GetError() != nil {
		return nil, herManualCardChanged()
	}
	if declining {
		var receipt HerManualCardDecline
		if json.Unmarshal(reply.GetResult(), &receipt) != nil || !receipt.Matches(input.SessionID, input.CardID, digest) {
			return nil, unverified
		}
		body, _ = json.Marshal(receipt)
	} else {
		var review HerManualCardReview
		if json.Unmarshal(reply.GetResult(), &review) != nil {
			return nil, unverified
		}
		expires, valid := review.Validate(input.SessionID, input.CardID)
		until := started.Add(HerManualCardReviewTTL)
		if expires.Before(until) {
			until = expires
		}
		if !valid || !time.Now().Before(until) {
			return nil, unverified
		}
		scope.manualCard.Store(&herManualCardProof{card: input.CardID, digest: review.Digest, until: until})
		body, _ = json.Marshal(review)
	}
	return &herv1.CallResponse{Response: &herv1.Response{Result: body}}, nil
}
