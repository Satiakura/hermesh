package owner

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
)

const (
	// These constants mirror the bundled release Her implementation in
	// her/crates/her-connections/src/chatgpt.rs, not any URL supplied by a workspace.
	mobileChatGPTAuthority  = "auth.openai.com"
	mobileChatGPTAuthorize  = "/api/accounts/authorize"
	mobileChatGPTResource   = "https://api.openai.com/v1"
	mobileChatGPTScopes     = "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct"
	mobileChatGPTCallback   = "/auth/callback"
	mobileChatGPTDynamic    = "dynamic_agent_client"
	mobileChatGPTConnection = "chatgpt-api"
)

type MobileHerChatGPTTarget struct{ Owner, Device, Machine string }

type mobileChatGPTStatus struct {
	State         string
	LoginID       string `json:"login_id"`
	Page          string `json:"authorize_url"`
	DisconnectRef string `json:"disconnect_ref"`
	Connection    *struct {
		ID    string `json:"connection_id"`
		State string
	}
}

func (s mobileChatGPTStatus) ready() bool {
	return s.Connection != nil && s.Connection.ID == mobileChatGPTConnection && s.Connection.State == "ready"
}

func (s mobileChatGPTStatus) canBegin() bool {
	if s.ready() || s.Connection != nil && s.Connection.State != "" && s.Connection.ID != mobileChatGPTConnection {
		return false
	}
	switch s.State {
	case "idle", "failed", "cancelled", "connected":
		return true
	default:
		return false
	}
}

type mobileChatGPTCallbackValue struct {
	code, client string
	denied       bool
}

// MobileHerChatGPTLogin retains a single callback only in Go memory. The
// account, PKCE verifier, exchange, and credential storage stay on the Her host.
type MobileHerChatGPTLogin struct {
	host              herMachine
	workspace         func() bool
	lifetime          context.Context
	cancel            context.CancelFunc
	callback          chan mobileChatGPTCallbackValue
	once              sync.Once
	confirmed         atomic.Bool
	id, state, client string
}

func (d *Device) BeginMobileHerChatGPT(ctx, lifetime context.Context, target MobileHerChatGPTTarget) (*MobileHerChatGPTLogin, string, error) {
	if !screenID(target.Owner, 'o') || !screenID(target.Machine, 'm') || len(target.Device) != 52 {
		return nil, "", connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her environment"))
	}
	o := d.owner()
	active := func() bool {
		if o == nil || d.owner() != o {
			return false
		}
		o.mu.Lock()
		defer o.mu.Unlock()
		return o.ownerID == target.Owner && o.rootPub != nil && identity.KeyID(o.rootPub) == target.Device &&
			!o.signedOut && !o.removed && !o.wiping && o.leavingPhase == ""
	}
	if !active() {
		return nil, "", mobileChatGPTChanged()
	}
	host, err := o.herOn(ctx, target.Machine)
	if err != nil {
		return nil, "", err
	}
	flow, cancel := context.WithTimeout(lifetime, 5*time.Minute)
	s := &MobileHerChatGPTLogin{host: host, workspace: active, lifetime: flow, cancel: cancel,
		callback: make(chan mobileChatGPTCallbackValue, 1)}
	keep := false
	defer func() {
		if !keep {
			cancel()
		}
	}()
	var before mobileChatGPTStatus
	if err := s.call(ctx, "chatgpt/status", struct{}{}, &before); err != nil {
		return nil, "", err
	}
	if before.State == "pending" || before.ready() {
		return nil, "", connect.NewError(connect.CodeAlreadyExists, errors.New("an active ChatGPT connection or sign-in already exists"))
	}
	if !before.canBegin() {
		return nil, "", connect.NewError(connect.CodeFailedPrecondition, errors.New("unknown ChatGPT sign-in state"))
	}
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return nil, "", connect.NewError(connect.CodeUnavailable, errors.New("could not open the local sign-in callback"))
	}
	defer func() {
		if !keep {
			_ = listener.Close()
		}
	}()
	address := listener.Addr().String()
	redirect := "http://" + address + mobileChatGPTCallback
	var started mobileChatGPTStatus
	err = s.call(ctx, "chatgpt/login", map[string]string{"redirect_uri": redirect}, &started)
	state, client := mobileChatGPTPage(started.Page, redirect)
	if err != nil || started.State != "pending" || !mobileConnectorLoginID.MatchString(started.LoginID) ||
		started.LoginID == before.LoginID || state == "" || !s.active() {
		// The host may have started while the reply was lost. Cancel only a
		// login that proves it belongs to the redirect opened by this attempt.
		go s.cancelUnconfirmed(redirect)
		if err != nil {
			return nil, "", err
		}
		return nil, "", connect.NewError(connect.CodeFailedPrecondition, errors.New("the host did not return a valid ChatGPT sign-in"))
	}
	s.id, s.state, s.client = started.LoginID, state, client
	server := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		s.catch(w, r, address)
	}), ReadHeaderTimeout: 5 * time.Second, WriteTimeout: 5 * time.Second, MaxHeaderBytes: 16 << 10,
		ErrorLog: log.New(io.Discard, "", 0)}
	go func() {
		<-flow.Done()
		_ = server.Close()
		if !s.confirmed.Load() {
			s.cancelHost(s.id)
		}
		select {
		case <-s.callback:
		default:
		}
	}()
	go func() {
		if err := server.Serve(listener); err != nil {
			s.cancel()
		}
	}()
	keep = true
	return s, started.Page, nil
}

func mobileChatGPTPage(raw, redirect string) (state, client string) {
	if len(raw) > 12<<10 || strings.Contains(raw, "#") {
		return "", ""
	}
	page, err := url.Parse(raw)
	if err != nil || page.Scheme != "https" || page.Host != mobileChatGPTAuthority ||
		page.User != nil || page.Opaque != "" || page.EscapedPath() != mobileChatGPTAuthorize {
		return "", ""
	}
	q, err := url.ParseQuery(page.RawQuery)
	if err != nil {
		return "", ""
	}
	for key, values := range q {
		if len(values) != 1 {
			return "", ""
		}
		switch key {
		case "client_id", "response_type", "redirect_uri", "scope", "resource", "state", "nonce",
			"code_challenge", "code_challenge_method", "ext_agent_host_id", "agent_name_hint", "prompt":
		default:
			return "", ""
		}
	}
	client, state = q.Get("client_id"), q.Get("state")
	if !mobileChatGPTValue(client, 511) || !mobileChatGPTRandom(state) || !mobileChatGPTRandom(q.Get("nonce")) ||
		!mobileChatGPTRandom(q.Get("code_challenge")) || q.Get("response_type") != "code" ||
		q.Get("code_challenge_method") != "S256" || q.Get("redirect_uri") != redirect ||
		q.Get("scope") != mobileChatGPTScopes || q.Get("resource") != mobileChatGPTResource ||
		!strings.HasPrefix(q.Get("ext_agent_host_id"), "urn:uuid:") ||
		!mobileConnectorLoginID.MatchString(strings.TrimPrefix(q.Get("ext_agent_host_id"), "urn:uuid:")) ||
		client == mobileChatGPTDynamic && q.Get("agent_name_hint") != "Hermesh" ||
		client != mobileChatGPTDynamic && q.Has("agent_name_hint") ||
		q.Has("prompt") && q.Get("prompt") != "consent" {
		return "", ""
	}
	return state, client
}

func mobileChatGPTRandom(s string) bool {
	raw, err := base64.RawURLEncoding.Strict().DecodeString(s)
	return err == nil && len(raw) == 32 && len(s) == 43
}

func mobileChatGPTValue(s string, limit int) bool {
	return len(s) > 0 && len(s) <= limit && !strings.ContainsFunc(s, func(r rune) bool { return r < 0x21 || r > 0x7e })
}

func (s *MobileHerChatGPTLogin) catch(w http.ResponseWriter, r *http.Request, address string) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Referrer-Policy", "no-referrer")
	w.Header().Set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'")
	q, ok := mobileOAuthCallbackValues(r, mobileChatGPTCallback, s.state)
	if !ok || !s.active() || r.Host != address ||
		len(q["code"]) > 1 || len(q["error"]) > 1 || len(q["client_id"]) > 1 ||
		len(q["iss"]) > 1 || q.Has("iss") && q.Get("iss") != "https://"+mobileChatGPTAuthority ||
		q.Has("code") == q.Has("error") {
		http.NotFound(w, r)
		return
	}
	browser := mobileChatGPTCallbackValue{code: q.Get("code"), client: q.Get("client_id"), denied: q.Has("error")}
	if browser.denied && !mobileChatGPTValue(q.Get("error"), 128) ||
		!browser.denied && (!mobileChatGPTValue(browser.code, 8192) ||
			q.Has("client_id") && !mobileChatGPTValue(browser.client, 511) ||
			s.client == mobileChatGPTDynamic && (browser.client == "" || browser.client == mobileChatGPTDynamic) ||
			s.client != mobileChatGPTDynamic && q.Has("client_id") && browser.client != s.client) {
		http.NotFound(w, r)
		return
	}
	delivered := false
	s.once.Do(func() {
		if s.active() {
			delivered = true
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			_, _ = io.WriteString(w, signinPageFor(r.Header.Get("Accept-Language")))
			s.callback <- browser
		}
	})
	if !delivered {
		http.NotFound(w, r)
	}
}

func (s *MobileHerChatGPTLogin) active() bool {
	return s.lifetime.Err() == nil && s.workspace()
}

func mobileChatGPTChanged() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
}

func (s *MobileHerChatGPTLogin) call(ctx context.Context, method string, params any, out *mobileChatGPTStatus) error {
	if !s.active() {
		return mobileChatGPTChanged()
	}
	err := callMobileChatGPTHost(ctx, s.host, method, params, out)
	if !s.active() {
		return mobileChatGPTChanged()
	}
	return err
}

func callMobileChatGPTHost(ctx context.Context, host herMachine, method string, params any, out *mobileChatGPTStatus) error {
	body, _ := json.Marshal(params)
	reply, err := host.HerCall(ctx, &herv1.CallRequest{Request: &herv1.Request{Method: method, Params: body}})
	if err != nil {
		return connect.NewError(connect.CodeOf(err), errors.New("ChatGPT sign-in is unavailable"))
	}
	r := reply.GetResponse()
	if r.GetError().GetCode() == -32601 {
		return connect.NewError(connect.CodeUnimplemented, errors.New("ChatGPT sign-in is not supported by this host"))
	}
	if r == nil || r.GetError() != nil || len(r.GetResult()) > 128<<10 ||
		out != nil && json.Unmarshal(r.GetResult(), out) != nil {
		return connect.NewError(connect.CodeFailedPrecondition, errors.New("the ChatGPT sign-in could not be confirmed"))
	}
	return nil
}

// Wait confirms the exact completed attempt with fresh status from its Her host.
func (s *MobileHerChatGPTLogin) Wait(ctx context.Context) (pending bool, err error) {
	if !s.active() {
		return false, mobileChatGPTChanged()
	}
	select {
	case <-s.lifetime.Done():
		return false, mobileChatGPTChanged()
	case <-ctx.Done():
		if !s.active() {
			return false, mobileChatGPTChanged()
		}
		return true, nil
	case got := <-s.callback:
		defer s.cancel()
		if got.denied {
			return false, connect.NewError(connect.CodeCanceled, errors.New("authorization declined in the browser"))
		}
		complete, cancel := context.WithTimeout(s.lifetime, 35*time.Second)
		defer cancel()
		payload := map[string]string{"login_id": s.id, "state": s.state, "code": got.code}
		if got.client != "" {
			payload["client_id"] = got.client
		}
		var end mobileChatGPTStatus
		if err := s.call(complete, "chatgpt/complete", payload, &end); err != nil {
			return false, err
		}
		if end.LoginID != s.id || end.State != "connected" || !end.ready() {
			return false, connect.NewError(connect.CodeFailedPrecondition, errors.New("ChatGPT sign-in did not complete"))
		}
		var current mobileChatGPTStatus
		if err := s.call(complete, "chatgpt/status", struct{}{}, &current); err != nil {
			return false, err
		}
		if current.LoginID != s.id || current.State != "connected" || !current.ready() {
			return false, connect.NewError(connect.CodeFailedPrecondition, errors.New("ChatGPT is not connected on this computer"))
		}
		s.confirmed.Store(true)
		return false, nil
	}
}

func (s *MobileHerChatGPTLogin) cancelHost(id string) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	_ = callMobileChatGPTHost(ctx, s.host, "chatgpt/cancel", map[string]string{"login_id": id}, nil)
}

func (s *MobileHerChatGPTLogin) cancelUnconfirmed(redirect string) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	var status mobileChatGPTStatus
	if callMobileChatGPTHost(ctx, s.host, "chatgpt/status", struct{}{}, &status) == nil &&
		status.State == "pending" && mobileConnectorLoginID.MatchString(status.LoginID) {
		if state, _ := mobileChatGPTPage(status.Page, redirect); state != "" {
			s.cancelHost(status.LoginID)
		}
	}
}

func (s *MobileHerChatGPTLogin) Close() { s.cancel() }
