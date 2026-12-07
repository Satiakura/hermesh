package owner

import (
	"context"
	"encoding/json"
	"errors"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	"github.com/hermeshai/hermesh/pkg/identity"
)

const privateChatGPTFixture = "fixture-private-chatgpt-identity"

type androidChatGPTDisconnectHost struct {
	herv1connect.UnimplementedHerServiceHandler
	mu         sync.Mutex
	calls      []string
	reference  string
	state      string
	connection string
	fault      string
	attempts   int
}

func (h *androidChatGPTDisconnectHost) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	h.mu.Lock()
	defer h.mu.Unlock()
	call := req.GetRequest()
	method := call.GetMethod()
	h.calls = append(h.calls, method)
	bad := func() (*herv1.CallResponse, error) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("unexpected fixture disconnect request"))
	}
	if req.GetLocale() != "en" || req.GetConnectionId() != "" {
		return bad()
	}
	var result any
	switch method {
	case "models/list":
		if string(call.GetParams()) != "{}" {
			return bad()
		}
		result = map[string]any{"providers": []any{}, "models": []any{}}
	case "chatgpt/status":
		if string(call.GetParams()) != "{}" {
			return bad()
		}
		status := map[string]any{"state": h.state, "account": privateChatGPTFixture, "message": privateChatGPTFixture}
		if h.connection != "" {
			status["connection"] = map[string]any{"connection_id": h.connection, "state": "ready",
				"provider_id": privateChatGPTFixture}
		}
		if h.reference != "" {
			status["disconnect_ref"] = h.reference
		}
		result = status
	case mobileChatGPTDisconnectMethod:
		var body map[string]any
		if json.Unmarshal(call.GetParams(), &body) != nil || len(body) != 1 || body["disconnect_ref"] != h.reference ||
			h.connection != mobileChatGPTConnection || h.state != "connected" {
			return bad()
		}
		h.attempts++
		switch h.fault {
		case "unknown":
			return &herv1.CallResponse{Response: &herv1.Response{Error: &herv1.Error{Code: -32601}}}, nil
		case "false receipt":
			result = map[string]any{"disconnected": false, "revocation_confirmed": true}
		case "stale":
			result = map[string]any{"disconnected": true, "revocation_confirmed": true}
		default:
			h.state, h.connection, h.reference = "idle", "", ""
			result = map[string]any{"disconnected": true, "revocation_confirmed": h.fault != "remote not confirmed",
				"message": privateChatGPTFixture}
		}
	default:
		return bad()
	}
	raw, err := json.Marshal(result)
	return &herv1.CallResponse{Response: &herv1.Response{Result: raw}}, err
}

func TestAndroidHerChatGPTDisconnectUsesExactSignedRelayAndReadback(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
	defer cancel()
	hostRef := strings.Repeat("a", 64)
	host := &androidChatGPTDisconnectHost{state: "connected", connection: mobileChatGPTConnection, reference: hostRef}
	d, target := androidWebSearchRelay(t, ctx, host)
	target.Locale = "en"
	status, err := d.ReadMobileHerModels(ctx, target)
	if err != nil || status.Subscription != "connected" || status.SubscriptionCanSignIn ||
		!ValidMobileHerChatGPTDisconnect(target, status.SubscriptionDisconnectRef) || status.SubscriptionDisconnectRef == hostRef {
		t.Fatalf("ready connection should offer a fresh workspace-scoped reference: %v", err)
	}
	raw, _ := json.Marshal(status)
	if strings.Contains(string(raw), privateChatGPTFixture) || strings.Contains(string(raw), hostRef) {
		t.Fatal("account, raw reference, or provider metadata leaked to the client")
	}
	ref := status.SubscriptionDisconnectRef
	reset := func(state, connection, reference, fault string, attempts int, calls ...string) {
		t.Helper()
		host.mu.Lock()
		defer host.mu.Unlock()
		if attempts != host.attempts || !slices.Equal(host.calls, calls) {
			t.Fatalf("unexpected signed Her calls %v, attempt count %d; want %v, %d", host.calls, host.attempts, calls, attempts)
		}
		host.state, host.connection, host.reference, host.fault = state, connection, reference, fault
		host.calls, host.attempts = nil, 0
	}
	reject := func(scope MobileHerModelTarget, ref string, code connect.Code) {
		t.Helper()
		receipt, err := d.DisconnectMobileHerChatGPT(ctx, scope, ref)
		if receipt != nil || err == nil || code != 0 && connect.CodeOf(err) != code ||
			strings.Contains(err.Error(), privateChatGPTFixture) {
			t.Fatalf("unexpected disconnect rejection %s, expected %s", connect.CodeOf(err), code)
		}
	}
	reset("connected", mobileChatGPTConnection, hostRef, "", 0, "models/list", "chatgpt/status")
	wrongOwner, wrongDevice, wrongMachine := target, target, target
	wrongOwner.Owner = identity.OwnerID([]byte("other workspace"))
	wrongDevice.Device = strings.Repeat("z", 52)
	wrongMachine.Machine = identity.MachineID([]byte("other Her host"))
	reject(wrongOwner, ref, connect.CodeFailedPrecondition)
	reject(wrongDevice, ref, connect.CodeFailedPrecondition)
	reject(wrongMachine, ref, 0)
	reject(target, "chatgpt-api", connect.CodeInvalidArgument)

	reset("pending", mobileChatGPTConnection, hostRef, "", 0)
	reject(target, ref, connect.CodeFailedPrecondition)
	reset("connected", "other-managed-provider", hostRef, "", 0, "chatgpt/status")
	reject(target, ref, connect.CodeFailedPrecondition)
	reset("connected", mobileChatGPTConnection, strings.Repeat("c", 64), "", 0, "chatgpt/status")
	reject(target, ref, connect.CodeFailedPrecondition)
	reset("connected", mobileChatGPTConnection, hostRef, "unknown", 0, "chatgpt/status")
	reject(target, ref, connect.CodeUnimplemented)
	reset("connected", mobileChatGPTConnection, hostRef, "false receipt", 1, "chatgpt/status", mobileChatGPTDisconnectMethod)
	reject(target, ref, connect.CodeFailedPrecondition)
	reset("connected", mobileChatGPTConnection, hostRef, "stale", 1, "chatgpt/status", mobileChatGPTDisconnectMethod)
	reject(target, ref, connect.CodeFailedPrecondition)
	reset("connected", mobileChatGPTConnection, hostRef, "remote not confirmed", 1,
		"chatgpt/status", mobileChatGPTDisconnectMethod, "chatgpt/status")
	disconnected := func(revoked bool) {
		t.Helper()
		receipt, err := d.DisconnectMobileHerChatGPT(ctx, target, ref)
		if err != nil || receipt == nil || !receipt.Disconnected || receipt.DisconnectRef != ref || receipt.RevocationConfirmed != revoked {
			t.Fatalf("local disconnect and remote revocation must be reported separately: %v", err)
		}
	}
	disconnected(false)
	reject(target, ref, connect.CodeFailedPrecondition) // Old confirmation cannot be replayed.
	reset("connected", mobileChatGPTConnection, hostRef, "", 1,
		"chatgpt/status", mobileChatGPTDisconnectMethod, "chatgpt/status", "chatgpt/status")
	disconnected(true)
	reset("idle", "", "", "", 1, "chatgpt/status", mobileChatGPTDisconnectMethod, "chatgpt/status")
}
