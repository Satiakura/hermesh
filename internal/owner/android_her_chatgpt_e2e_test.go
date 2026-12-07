package owner

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/transport"
)

const (
	chatGPTFixtureLogin  = "12345678-1234-1234-1234-123456789abc"
	chatGPTChangedLogin  = "12345678-1234-1234-1234-123456789def"
	chatGPTFixtureClient = "fixture-client"
	chatGPTFixtureCode   = "fixture-authorization-code"
)

var chatGPTFixtureState = chatGPTWords(1)

func chatGPTWords(n byte) string {
	return base64.RawURLEncoding.EncodeToString(append([]byte{n}, make([]byte, 31)...))
}

func chatGPTFixturePage(redirect, client string) string {
	q := url.Values{
		"client_id":             {client},
		"response_type":         {"code"},
		"redirect_uri":          {redirect},
		"scope":                 {mobileChatGPTScopes},
		"resource":              {mobileChatGPTResource},
		"state":                 {chatGPTFixtureState},
		"nonce":                 {chatGPTWords(2)},
		"code_challenge":        {chatGPTWords(3)},
		"code_challenge_method": {"S256"},
		"ext_agent_host_id":     {"urn:uuid:" + chatGPTFixtureLogin},
	}
	if client == mobileChatGPTDynamic {
		q.Set("agent_name_hint", "Hermesh")
	}
	return "https://" + mobileChatGPTAuthority + mobileChatGPTAuthorize + "?" + q.Encode()
}

type androidHerChatGPTSide struct {
	herv1connect.UnimplementedHerServiceHandler
	mu                                      sync.Mutex
	state, redirect, page                   string
	starts, completes, statusCalls, cancels int
	staleReadback                           bool
	cancelled                               chan string
}

func (s *androidHerChatGPTSide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	if req.GetConnectionId() != "" || req.GetLocale() != "" {
		return nil, connect.NewError(connect.CodeInvalidArgument, nil)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	r := req.GetRequest()
	var args map[string]string
	if json.Unmarshal(r.GetParams(), &args) != nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, nil)
	}
	reply := map[string]any{}
	switch r.GetMethod() {
	case "chatgpt/status":
		if len(args) != 0 {
			return nil, connect.NewError(connect.CodeInvalidArgument, nil)
		}
		s.statusCalls++
		reply["state"] = s.state
		if s.state == "pending" {
			reply["login_id"], reply["authorize_url"] = chatGPTFixtureLogin, s.page
		} else if s.state == "connected" {
			id := chatGPTFixtureLogin
			if s.staleReadback {
				id = chatGPTChangedLogin
			}
			reply["login_id"], reply["connection"] = id, map[string]string{"connection_id": "chatgpt-api", "state": "ready"}
		}
	case "chatgpt/login":
		addr, err := url.Parse(args["redirect_uri"])
		if len(args) != 1 || err != nil || addr.Scheme != "http" || addr.Hostname() != "127.0.0.1" ||
			addr.Port() == "" || addr.Path != mobileChatGPTCallback || addr.RawQuery != "" || addr.Fragment != "" ||
			s.state == "pending" || s.state == "connected" {
			return nil, connect.NewError(connect.CodeInvalidArgument, nil)
		}
		s.starts++
		s.redirect, s.state = args["redirect_uri"], "pending"
		s.page = chatGPTFixturePage(s.redirect, mobileChatGPTDynamic)
		reply["state"], reply["login_id"], reply["authorize_url"] = s.state, chatGPTFixtureLogin, s.page
	case "chatgpt/complete":
		if len(args) != 4 || args["login_id"] != chatGPTFixtureLogin || args["state"] != chatGPTFixtureState ||
			args["client_id"] != chatGPTFixtureClient || args["code"] != chatGPTFixtureCode || s.state != "pending" {
			return nil, connect.NewError(connect.CodeInvalidArgument, nil)
		}
		s.completes++
		s.state = "connected"
		reply["state"], reply["login_id"] = "connected", chatGPTFixtureLogin
		reply["connection"] = map[string]string{"connection_id": "chatgpt-api", "state": "ready"}
	case "chatgpt/cancel":
		if len(args) != 1 || args["login_id"] != chatGPTFixtureLogin {
			return nil, connect.NewError(connect.CodeInvalidArgument, nil)
		}
		s.cancels++
		if s.state == "pending" {
			s.state = "cancelled"
		}
		reply["state"] = s.state
		s.cancelled <- args["login_id"]
	default:
		return nil, connect.NewError(connect.CodePermissionDenied, nil)
	}
	reply["account"] = "fixture@example.invalid"
	reply["access_token"] = "fixture-token-should-never-return"
	wire, _ := json.Marshal(reply)
	return &herv1.CallResponse{Response: &herv1.Response{Result: wire}}, nil
}

func androidHerChatGPTFixture(t *testing.T, state string) (context.Context, *Device, MobileHerChatGPTTarget, *androidHerChatGPTSide) {
	t.Helper()
	ctx, cancel := context.WithTimeout(t.Context(), 12*time.Second)
	t.Cleanup(cancel)
	d, err := Open(Config{DataDir: t.TempDir(), NoLocalMachine: true})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(d.Close)
	key, err := identity.GenerateKey()
	if err != nil {
		t.Fatal(err)
	}
	o := d.owner()
	o.ownerID, o.rootPub = identity.OwnerID(identity.MarshalPublicKey(key.Public())), key.Public()
	target := MobileHerChatGPTTarget{Owner: o.ownerID, Device: identity.KeyID(o.rootPub), Machine: identity.MachineID([]byte("isolated chatgpt fixture"))}
	side := &androidHerChatGPTSide{state: state, cancelled: make(chan string, 2)}
	mux := http.NewServeMux()
	mux.Handle(herv1connect.NewHerServiceHandler(side))
	a, b := net.Pipe()
	go transport.ServeH2(ctx, a, mux)
	h2, err := transport.NewH2Client(b)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { h2.Close() })
	o.herReach = func(_ context.Context, machine string) (herMachine, error) {
		if machine != target.Machine {
			return nil, connect.NewError(connect.CodeNotFound, nil)
		}
		return herRemote{her: herv1connect.NewHerServiceClient(h2, "https://her-fixture", transport.ClientNoCompression),
			forget: func() {}}, nil
	}
	return ctx, d, target, side
}

func TestAndroidHerChatGPTThroughScopedLoopback(t *testing.T) {
	ctx, d, target, side := androidHerChatGPTFixture(t, "idle")
	for _, wrong := range []MobileHerChatGPTTarget{
		{Owner: identity.OwnerID([]byte("other workspace")), Device: target.Device, Machine: target.Machine},
		{Owner: target.Owner, Device: strings.Repeat("a", 52), Machine: target.Machine},
		{Owner: target.Owner, Device: target.Device, Machine: identity.MachineID([]byte("other fixture"))},
	} {
		if _, _, err := d.BeginMobileHerChatGPT(ctx, ctx, wrong); err == nil {
			t.Fatal("sign-in on a different trusted scope was accepted")
		}
	}
	flow, page, err := d.BeginMobileHerChatGPT(ctx, ctx, target)
	if err != nil {
		t.Fatal(err)
	}
	defer flow.Close()
	// Parse the authorize URL, without visiting it. Only the Go-owned loopback
	// endpoint is used by this stand-in browser.
	u, err := url.Parse(page)
	if err != nil || u.Host != "auth.openai.com" || strings.Contains(page, "fixture-token") ||
		strings.Contains(page, "fixture@example") {
		t.Fatal("wrong or unprojected authorization page")
	}
	redirect := u.Query().Get("redirect_uri")
	waitCtx, cancel := context.WithTimeout(ctx, time.Millisecond)
	pending, err := flow.Wait(waitCtx)
	cancel()
	if !pending || err != nil {
		t.Fatal("the sign-in completed before the browser returned")
	}
	accept := url.Values{"state": {chatGPTFixtureState}, "code": {chatGPTFixtureCode}, "client_id": {chatGPTFixtureClient}}.Encode()
	call := func(raw, host string) (int, string, string) {
		t.Helper()
		r, err := http.NewRequestWithContext(ctx, http.MethodGet, raw, nil)
		if err != nil {
			t.Fatal(err)
		}
		if host != "" {
			r.Host = host
		}
		res, err := (&http.Client{Transport: &http.Transport{Proxy: nil}, Timeout: time.Second}).Do(r)
		if err != nil {
			t.Fatal("loopback stand-in failed")
		}
		defer res.Body.Close()
		data, err := io.ReadAll(res.Body)
		if err != nil {
			t.Fatal("could not read loopback response")
		}
		return res.StatusCode, string(data), res.Header.Get("Cache-Control")
	}
	for _, wrong := range []struct{ raw, host string }{
		{redirect + "?" + accept + "&state=duplicate", ""},
		{redirect + "?" + strings.Replace(accept, chatGPTFixtureState, chatGPTWords(4), 1), ""},
		{redirect + "?" + accept + "&code=duplicate", ""},
		{redirect + "?" + accept + "&client_id=duplicate", ""},
		{redirect + "?state=" + chatGPTFixtureState + "&code=code-without-registration", ""},
		{redirect + "?" + accept + "&error=denied", ""},
		{redirect + "?" + accept + "&iss=https%3A%2F%2Fexample.invalid", ""},
		{redirect + "?" + accept, "example.invalid"},
		{strings.Replace(redirect, "/auth/callback", "/other/callback", 1) + "?" + accept, ""},
	} {
		if status, _, _ := call(wrong.raw, wrong.host); status != http.StatusNotFound {
			t.Fatal("a forged or ambiguous loopback callback was accepted")
		}
	}
	if status, text, cache := call(redirect+"?"+accept, ""); status != http.StatusOK ||
		cache != "no-store" || strings.Contains(text, chatGPTFixtureCode) || !strings.Contains(text, "Hermesh") {
		t.Fatal("the callback did not return a safe, nonsecret completion page")
	}
	if status, _, _ := call(redirect+"?"+accept, ""); status != http.StatusNotFound {
		t.Fatal("the one-use callback was replayed")
	}
	pending, err = flow.Wait(ctx)
	if pending || err != nil {
		t.Fatalf("the selected Her host did not confirm sign-in: %v", err)
	}
	side.mu.Lock()
	defer side.mu.Unlock()
	if side.starts != 1 || side.completes != 1 || side.statusCalls != 2 || side.cancels != 0 {
		t.Fatal("sign-in changed or skipped a protocol step")
	}
}

func TestAndroidHerChatGPTDoesNotReplacePendingOrReady(t *testing.T) {
	for _, state := range []string{"pending", "connected"} {
		t.Run(state, func(t *testing.T) {
			ctx, d, target, side := androidHerChatGPTFixture(t, state)
			if _, page, err := d.BeginMobileHerChatGPT(ctx, ctx, target); connect.CodeOf(err) != connect.CodeAlreadyExists || page != "" {
				t.Fatal("begin replaced an existing ChatGPT connection or attempt")
			}
			side.mu.Lock()
			defer side.mu.Unlock()
			if side.starts != 0 || side.cancels != 0 {
				t.Fatal("other sign-in was changed")
			}
		})
	}
}

func TestAndroidHerChatGPTCancelAndUnconfirmedReadback(t *testing.T) {
	for _, stale := range []bool{false, true} {
		name := "canceled"
		if stale {
			name = "different_readback_login"
		}
		t.Run(name, func(t *testing.T) {
			ctx, d, target, side := androidHerChatGPTFixture(t, "idle")
			flow, page, err := d.BeginMobileHerChatGPT(ctx, ctx, target)
			if err != nil {
				t.Fatal(err)
			}
			defer flow.Close()
			if stale {
				side.mu.Lock()
				side.staleReadback = true
				side.mu.Unlock()
				u, _ := url.Parse(page)
				browser := url.Values{"state": {chatGPTFixtureState}, "code": {chatGPTFixtureCode}, "client_id": {chatGPTFixtureClient}}
				req, _ := http.NewRequestWithContext(ctx, http.MethodGet, u.Query().Get("redirect_uri")+"?"+browser.Encode(), nil)
				resp, err := (&http.Client{Transport: &http.Transport{Proxy: nil}, Timeout: time.Second}).Do(req)
				if err != nil {
					t.Fatal("the loopback browser could not return")
				}
				_ = resp.Body.Close()
				if pending, err := flow.Wait(ctx); pending || connect.CodeOf(err) != connect.CodeFailedPrecondition {
					t.Fatal("a different host login was treated as confirmed")
				}
			} else {
				flow.Close()
				if pending, err := flow.Wait(ctx); pending || err == nil {
					t.Fatal("a canceled flow could still complete")
				}
			}
			select {
			case id := <-side.cancelled:
				if id != chatGPTFixtureLogin {
					t.Fatal("cancellation went to another attempt")
				}
			case <-ctx.Done():
				t.Fatal("the host was not asked to cancel this operation")
			}
		})
	}
}

func TestAndroidHerChatGPTRejectsUnapprovedAuthorizeURL(t *testing.T) {
	redirect := "http://127.0.0.1:12345/auth/callback"
	page := chatGPTFixturePage(redirect, chatGPTFixtureClient)
	if state, client := mobileChatGPTPage(page, redirect); state != chatGPTFixtureState || client != chatGPTFixtureClient {
		t.Fatal("the bundled authorize URL shape is not accepted")
	}
	for _, bad := range []struct{ name, page string }{
		{"cleartext", strings.Replace(page, "https://", "http://", 1)},
		{"impostor-host", strings.Replace(page, "auth.openai.com", "auth.openai.com.example.invalid", 1)},
		{"explicit-port", strings.Replace(page, "auth.openai.com", "auth.openai.com:443", 1)},
		{"userinfo", strings.Replace(page, "auth.openai.com", "user@auth.openai.com", 1)},
		{"different-path", strings.Replace(page, "accounts/authorize", "accounts/wrong", 1)},
		{"no-S256", strings.Replace(page, "S256", "plain", 1)},
		{"different-callback", chatGPTFixturePage("http://127.0.0.1:12346/auth/callback", chatGPTFixtureClient)},
		{"repeat-state", page + "&state=duplicate"},
		{"extra-redirect", page + "&return_to=https://example.invalid"},
		{"fragment", page + "#fragment"},
		{"repeat-client", chatGPTFixturePage(redirect, mobileChatGPTDynamic) + "&client_id=other"},
	} {
		t.Run(bad.name, func(t *testing.T) {
			if state, _ := mobileChatGPTPage(bad.page, redirect); state != "" {
				t.Fatal("an unexpected authorize destination or scope was accepted")
			}
		})
	}
}
