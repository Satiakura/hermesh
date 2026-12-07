package owner

import (
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
)

var mobileConnectorName = regexp.MustCompile(`^[A-Za-z0-9_-]{1,64}$`)
var mobileConnectorLoginID = regexp.MustCompile(`^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$`)

type mobileConnectorView struct {
	Name, Layer, File, Summary, Identity, Connector, Transport, Auth string
	Enabled                                                          bool
	DisabledBy                                                       string `json:"disabled_by"`
}

// MobileHerConnector captures a configured remote OAuth connector and exactly
// the owner profile that selected it. It cannot add a server or run a command.
type MobileHerConnector struct {
	device                 *Device
	owner                  *Owner
	ownerID, machine, name string
	view                   mobileConnectorView
	origin, scope          string
}

func (d *Device) FindMobileHerConnector(ctx context.Context, ownerID, machineID, name, origin, scope string) (*MobileHerConnector, error) {
	if !screenID(ownerID, 'o') || !screenID(machineID, 'm') || !mobileConnectorName.MatchString(name) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid connector selection"))
	}
	m := &MobileHerConnector{device: d, owner: d.owner(), ownerID: ownerID, machine: machineID, name: name, origin: origin, scope: scope}
	view, err := m.current(ctx)
	if err != nil {
		return nil, err
	}
	m.view = view
	return m, nil
}

func (m *MobileHerConnector) active(ctx context.Context) bool {
	return ctx.Err() == nil && m.device.screenOwnerActive(m.owner, m.ownerID)
}

func (m *MobileHerConnector) call(ctx context.Context, method string, args any, output any) error {
	if !m.active(ctx) {
		return connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
	}
	params, err := json.Marshal(args)
	if err != nil {
		return err
	}
	reply, err := m.owner.HerCall(ctx, m.machine, &herv1.CallRequest{Request: &herv1.Request{Method: method, Params: params}})
	if err != nil {
		return err
	}
	data, err := herResult(reply.GetResponse())
	if err == nil && output != nil {
		err = json.Unmarshal(data, output)
	}
	return err
}

func (m *MobileHerConnector) current(ctx context.Context) (mobileConnectorView, error) {
	var rows struct {
		Servers []struct {
			mobileConnectorView
			Status struct{ State string }
		}
	}
	if err := m.call(ctx, "mcp/list", struct{}{}, &rows); err != nil {
		return mobileConnectorView{}, err
	}
	var found mobileConnectorView
	for _, row := range rows.Servers {
		if row.Name != m.name {
			continue
		}
		if row.Status.State == "untrusted" {
			return mobileConnectorView{}, connect.NewError(connect.CodePermissionDenied, errors.New("connector is not trusted"))
		}
		if found.Name != "" {
			return mobileConnectorView{}, connect.NewError(connect.CodeFailedPrecondition, errors.New("connector is not unique"))
		}
		found = row.mobileConnectorView
	}
	address, err := url.Parse(found.Summary)
	if err != nil || !mobileOAuthHTTPS(address) || mobileOAuthOrigin(address) != m.origin || found.Connector != "" ||
		found.Transport != "http" && found.Transport != "sse" || found.Auth != "oauth" ||
		found.fingerprint(m.machine) != m.scope || m.view.Name != "" && found != m.view {
		return mobileConnectorView{}, connect.NewError(connect.CodeFailedPrecondition, errors.New("configured OAuth connector changed or is not supported"))
	}
	return found, nil
}

func mobileOAuthHTTPS(u *url.URL) bool {
	return u != nil && u.Scheme == "https" && u.Hostname() != "" && u.User == nil && u.Fragment == ""
}

func mobileOAuthOrigin(u *url.URL) string { return "https://" + strings.ToLower(u.Host) }

func (v mobileConnectorView) fingerprint(machine string) string {
	h := sha256.New()
	var length [4]byte
	for _, value := range []string{machine, v.Name, v.Layer, v.File, v.Transport, v.Summary, v.Identity,
		v.Connector, v.Auth, strconv.FormatBool(v.Enabled), v.DisabledBy} {
		binary.BigEndian.PutUint32(length[:], uint32(len(value)))
		h.Write(length[:])
		h.Write([]byte(value))
	}
	return base64.RawURLEncoding.EncodeToString(h.Sum(nil))
}

// SignOut revokes this name's authorization on the machine that holds it.
func (m *MobileHerConnector) SignOut(ctx context.Context) error {
	if _, err := m.current(ctx); err != nil {
		return err
	}
	return m.call(ctx, "mcp/logout", map[string]string{"name": m.name}, nil)
}

// MobileHerConnectorLogin is a one-use OAuth redirect. The browser is never
// given a general Her console URL, and the code stays inside the Go core.
type MobileHerConnectorLogin struct {
	connector *MobileHerConnector
	server    *http.Server
	lifetime  context.Context
	cancel    context.CancelFunc
	callback  chan mobileConnectorCallback
	once      sync.Once
	state, id string
}

type mobileConnectorCallback struct {
	code, state, issuer string
	denied              bool
}

// Begin uses Her's own PKCE flow. Only a verified HTTPS authorization URL
// can be handed off to the Android browser.
func (m *MobileHerConnector) Begin(ctx, lifetime context.Context) (*MobileHerConnectorLogin, string, error) {
	if !m.view.Enabled {
		return nil, "", connect.NewError(connect.CodeFailedPrecondition, errors.New("the connector is turned off"))
	}
	if _, err := m.current(ctx); err != nil {
		return nil, "", err
	}
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return nil, "", err
	}
	// A new redirect forces Her to start a new attempt on retry, so a page
	// left open after local cancellation cannot finish a later operation.
	path := "/callback/" + randomHex(16)
	redirect := "http://" + listener.Addr().String() + path
	var reply struct {
		URL string `json:"authorize_url"`
		ID  string `json:"login_id"`
	}
	err = m.call(ctx, "mcp/login", map[string]string{"name": m.name, "redirect_uri": redirect}, &reply)
	if err != nil {
		listener.Close()
		return nil, "", err
	}
	state, err := mobileOAuthPage(reply.URL, redirect, m.view.Summary)
	if err != nil || !mobileConnectorLoginID.MatchString(reply.ID) || !m.active(lifetime) {
		listener.Close()
		return nil, "", errors.New("invalid connector authorization response")
	}
	flow, cancel := context.WithTimeout(lifetime, 5*time.Minute)
	signin := &MobileHerConnectorLogin{connector: m, lifetime: flow, cancel: cancel,
		callback: make(chan mobileConnectorCallback, 1), state: state, id: reply.ID}
	signin.server = &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		signin.catch(w, r, path)
	}), ReadHeaderTimeout: 5 * time.Second, WriteTimeout: 5 * time.Second, MaxHeaderBytes: 16 << 10}
	go func() {
		<-flow.Done()
		_ = signin.server.Close()
	}()
	go signin.server.Serve(listener)
	return signin, reply.URL, nil
}

func mobileOAuthPage(raw, redirect, configured string) (string, error) {
	page, err := url.Parse(raw)
	if err != nil || len(raw) > 12<<10 || !mobileOAuthHTTPS(page) {
		return "", errors.New("invalid connector authorization page")
	}
	query := page.Query()
	state, r, resource := query["state"], query["redirect_uri"], query["resource"]
	if len(state) != 1 || state[0] == "" || len(state[0]) > 256 ||
		len(r) != 1 || r[0] != redirect || len(resource) != 1 ||
		query.Get("response_type") != "code" || query.Get("code_challenge_method") != "S256" ||
		query.Get("code_challenge") == "" {
		return "", errors.New("invalid connector authorization scope")
	}
	target, err := url.Parse(resource[0])
	if err != nil || !mobileOAuthHTTPS(target) {
		return "", errors.New("invalid connector resource")
	}
	target.RawQuery, target.ForceQuery = "", false
	config, err := url.Parse(configured)
	if err != nil {
		return "", errors.New("invalid configured connector")
	}
	config.RawQuery, config.ForceQuery = "", false
	if target.String() != config.String() {
		return "", errors.New("authorization is for a different connector")
	}
	return state[0], nil
}

func (s *MobileHerConnectorLogin) catch(w http.ResponseWriter, r *http.Request, path string) {
	query, ok := mobileOAuthCallbackValues(r, path, s.state)
	codes, denied, issuer := query["code"], query["error"], query["iss"]
	if !ok ||
		len(codes) > 1 || len(denied) > 1 || len(issuer) > 1 || query.Get("code") == "" && query.Get("error") == "" ||
		query.Get("code") != "" && query.Get("error") != "" || !s.connector.active(s.lifetime) {
		http.NotFound(w, r)
		return
	}
	result := mobileConnectorCallback{code: query.Get("code"), state: query.Get("state"), issuer: query.Get("iss"), denied: len(denied) == 1}
	delivered := false
	s.once.Do(func() {
		delivered = true
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("Referrer-Policy", "no-referrer")
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		fmt.Fprint(w, signinPageFor(r.Header.Get("Accept-Language")))
		s.callback <- result
	})
	if !delivered {
		http.NotFound(w, r)
	}
}

// Both mobile OAuth handoffs accept only a matching state on the listener's callback path.
func mobileOAuthCallbackValues(r *http.Request, path, state string) (url.Values, bool) {
	if r.Method != http.MethodGet || r.URL.EscapedPath() != path || len(r.URL.RawQuery) > 12<<10 {
		return nil, false
	}
	query, err := url.ParseQuery(r.URL.RawQuery)
	states := query["state"]
	return query, err == nil && len(states) == 1 && subtle.ConstantTimeCompare([]byte(states[0]), []byte(state)) == 1
}

// Wait polls one time. Once caught, only this connector's login can consume
// the response, and only while its owner and configuration still match.
func (s *MobileHerConnectorLogin) Wait(ctx context.Context) (pending bool, err error) {
	select {
	case <-s.lifetime.Done():
		return false, s.lifetime.Err()
	case <-ctx.Done():
		return true, nil
	case result := <-s.callback:
		defer s.cancel()
		if result.denied {
			return false, errors.New("authorization was declined in the browser")
		}
		// Completion still belongs to this flow after the poll's wait time.
		complete, cancel := context.WithTimeout(s.lifetime, 30*time.Second)
		defer cancel()
		if _, err := s.connector.current(complete); err != nil {
			return false, err
		}
		payload := map[string]string{"login_id": s.id, "state": result.state, "code": result.code}
		if result.issuer != "" {
			payload["iss"] = result.issuer
		}
		return false, s.connector.call(complete, "mcp/login_complete", payload, nil)
	}
}

func (s *MobileHerConnectorLogin) Close() { s.cancel() }
