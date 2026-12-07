package herhost

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"regexp"
	"slices"
	"strconv"
	"unicode/utf8"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
)

const (
	HerModelKeyOfferMethod  = "auth/keyOffer"
	HerModelKeyAddMethod    = "auth/addKey"
	HerModelKeyUpdateMethod = "auth/updateKey"
)

var herModelKeyToken = regexp.MustCompile(`^[0-9a-f]{64}$`)

func ValidHerModelKeyProvider(provider string) bool {
	switch provider {
	case "deepseek", "openai", "anthropic", "google", "qwen", "kimi", "glm", "openrouter":
		return true
	default:
		return false
	}
}

func isReviewedHerModelKeyMethod(method string) bool {
	return method == HerModelKeyOfferMethod || method == HerModelKeyAddMethod || method == HerModelKeyUpdateMethod
}

type herModelKeyOffer struct {
	Provider string `json:"provider"`
	Action   string `json:"action,omitempty"`
	Token    string `json:"token"`
}

type herModelKeyReceipt struct {
	Provider string `json:"provider"`
	Saved    bool   `json:"saved"`
	Verified bool   `json:"verified"`
	Models   int    `json:"models"`
}

type herModelKeyUpdateReceipt struct {
	Provider string `json:"provider"`
	Action   string `json:"action"`
	Updated  bool   `json:"updated"`
	Verified bool   `json:"verified,omitempty"`
	Models   int    `json:"models,omitempty"`
}

// The machine's HerService admits only the workspace owner role. These
// environment operations use a fresh daemon connection because initial model
// setup may precede a live conversation.
func (h *Host) modelKeyCall(ctx context.Context, connection, method string, raw []byte) (*herv1.CallResponse, error) {
	badInput := connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her model key request"))
	if connection != "" {
		return nil, badInput
	}
	add, update := method == HerModelKeyAddMethod, method == HerModelKeyUpdateMethod
	fields := map[string]json.RawMessage{"provider": nil}
	if !add {
		fields["action"] = nil
	}
	if add || update {
		fields["token"], fields["key"] = nil, nil
	}
	if !readHerModelKeyObject(raw, 4096*6+512, fields) {
		clear(fields["key"])
		return nil, badInput
	}
	defer clear(fields["key"])
	var args herModelKeyOffer
	lifecycle := fields["action"] != nil
	if json.Unmarshal(fields["provider"], &args.Provider) != nil || !ValidHerModelKeyProvider(args.Provider) ||
		(update && !lifecycle) ||
		(lifecycle && (json.Unmarshal(fields["action"], &args.Action) != nil || args.Action != "replace" && args.Action != "remove")) ||
		((add || update) && (json.Unmarshal(fields["token"], &args.Token) != nil || !herModelKeyToken.MatchString(args.Token))) ||
		((add || update && args.Action == "replace") && !validHerModelKeyJSON(fields["key"])) ||
		(update && args.Action == "remove" && fields["key"] != nil) {
		return nil, badInput
	}
	unverified := connect.NewError(connect.CodeUnavailable, errors.New("could not verify the Her model key operation"))
	unsupported := connect.NewError(connect.CodeUnimplemented, errors.New("this Her version does not support reviewed model key setup"))
	c, err := h.dial(ctx, false)
	if err != nil {
		return nil, unverified
	}
	defer c.Close()
	// This connection belongs to one review or commit. Closing it on
	// cancellation interrupts a blocked write as well as a pending reply.
	stop := context.AfterFunc(ctx, func() { c.close(ctx.Err()) })
	defer stop()
	mutation := HerModelKeyAddMethod
	if lifecycle {
		mutation = HerModelKeyUpdateMethod
	}
	if !slices.Contains(c.methods, HerModelKeyOfferMethod) || !slices.Contains(c.methods, mutation) {
		return nil, unsupported
	}
	if ctx.Err() != nil {
		return nil, unverified
	}
	// Only the exact checked fields cross IPC. Keep the candidate encoded
	// rather than decoding it to an immutable Go string.
	for name, value := range fields {
		if value == nil {
			delete(fields, name)
		}
	}
	params, err := json.Marshal(fields)
	if err != nil {
		return nil, badInput
	}
	defer clear(params)
	reply, err := c.call(ctx, method, params)
	if err != nil || reply == nil || ctx.Err() != nil {
		return nil, unverified
	}
	if rpcErr := reply.GetError(); rpcErr != nil {
		return nil, herModelKeyCallError(rpcErr, add || update && args.Action == "replace", unverified, unsupported)
	}
	r := reply.GetResult()
	if len(r) > 1024 {
		return nil, unverified
	}
	var result any
	switch {
	case add:
		var receipt herModelKeyReceipt
		if json.Unmarshal(r, &receipt) != nil || receipt.Provider != args.Provider ||
			!receipt.Saved || !receipt.Verified || receipt.Models < 1 {
			return nil, unverified
		}
		result = receipt
	case update:
		receipt, ok := readHerModelKeyUpdateReceipt(r, args.Provider, args.Action)
		if !ok {
			return nil, unverified
		}
		result = receipt
	case lifecycle:
		fields := map[string]json.RawMessage{"provider": nil, "action": nil, "token": nil}
		var offer herModelKeyOffer
		if !readHerModelKeyObject(r, 1024, fields) || json.Unmarshal(r, &offer) != nil ||
			offer.Provider != args.Provider || offer.Action != args.Action || !herModelKeyToken.MatchString(offer.Token) {
			return nil, unverified
		}
		result = offer
	default:
		var offer herModelKeyOffer
		if json.Unmarshal(r, &offer) != nil || offer.Provider != args.Provider || !herModelKeyToken.MatchString(offer.Token) {
			return nil, unverified
		}
		result = herModelKeyOffer{Provider: offer.Provider, Token: offer.Token}
	}
	body, _ := json.Marshal(result)
	return &herv1.CallResponse{Response: &herv1.Response{Result: body}}, nil
}

func readHerModelKeyUpdateReceipt(raw []byte, provider, action string) (herModelKeyUpdateReceipt, bool) {
	fields := map[string]json.RawMessage{"provider": nil, "action": nil, "updated": nil}
	if action == "replace" {
		fields["verified"], fields["models"] = nil, nil
	}
	var receipt herModelKeyUpdateReceipt
	if !readHerModelKeyObject(raw, 1024, fields) || json.Unmarshal(raw, &receipt) != nil ||
		receipt.Provider != provider || receipt.Action != action || !receipt.Updated ||
		action == "replace" && (!receipt.Verified || receipt.Models < 1) {
		return herModelKeyUpdateReceipt{}, false
	}
	return receipt, true
}

func herModelKeyCallError(e *herv1.Error, hasCandidate bool, unverified, unsupported error) error {
	if e.GetCode() == -32601 {
		return unsupported
	}
	var data struct {
		Kind string `json:"kind"`
	}
	if raw := e.GetData(); len(raw) < 1024 && json.Unmarshal(raw, &data) == nil {
		switch data.Kind {
		case "key_rejected":
			if hasCandidate {
				return connect.NewError(connect.CodePermissionDenied, errors.New("the provider rejected this model key"))
			}
		case "model_key_stale":
			return connect.NewError(connect.CodeFailedPrecondition, errors.New("the Her model key review expired or setup changed"))
		}
	}
	return unverified
}

// Require exact field names and reject duplicates before the secret can be
// forwarded. encoding/json's usual struct decoding also accepts case aliases
// and duplicate keys, neither of which is part of this protocol.
func readHerModelKeyObject(raw []byte, max int, fields map[string]json.RawMessage) bool {
	if len(raw) > max || !utf8.Valid(raw) {
		return false
	}
	d := json.NewDecoder(bytes.NewReader(raw))
	if open, err := d.Token(); err != nil || open != json.Delim('{') {
		return false
	}
	for d.More() {
		token, err := d.Token()
		name, ok := token.(string)
		if err != nil || !ok {
			return false
		}
		prior, expected := fields[name]
		if !expected || prior != nil {
			return false
		}
		var value json.RawMessage
		if err := d.Decode(&value); err != nil {
			return false
		}
		fields[name] = value
	}
	end, err := d.Token()
	return err == nil && end == json.Delim('}') && d.Decode(new(any)) == io.EOF
}

// RawMessage parsing guarantees escapes have valid form.
// Count the visible ASCII bytes without materializing another secret copy.
func validHerModelKeyJSON(raw []byte) bool {
	if len(raw) < 3 || raw[0] != '"' || raw[len(raw)-1] != '"' {
		return false
	}
	key := raw[1 : len(raw)-1]
	count := 0
	for i := 0; i < len(key); i++ {
		b := key[i]
		if b == '\\' {
			i++
			if i >= len(key) {
				return false
			}
			switch b = key[i]; b {
			case '"', '\\', '/':
			case 'u':
				if len(key)-i < 5 {
					return false
				}
				n, err := strconv.ParseUint(string(key[i+1:i+5]), 16, 8)
				if err != nil {
					return false
				}
				b = byte(n)
				i += 4
			default:
				return false
			}
		}
		count++
		if b < 0x21 || b > 0x7e || count > 4096 {
			return false
		}
	}
	return count > 0
}
