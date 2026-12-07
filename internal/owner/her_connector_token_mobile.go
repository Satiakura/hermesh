package owner

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"
	"unicode"

	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
)

type MobileHerConnectorTokenTarget struct {
	Owner, Device, Machine   string
	Name, Address, Transport string
}

var tokenConnectorName = regexp.MustCompile(`^[a-z0-9_-]{1,32}$`)
var tokenConnectorVersion = regexp.MustCompile(`^(absent|[0-9a-f]{16})$`)
var errTokenConnector = errors.New("connector setup could not be completed")

type tokenConnectorConfig struct {
	Config json.RawMessage
	Layers []struct {
		Layer, Version string
		Writable       bool
	}
}

func (t MobileHerConnectorTokenTarget) valid() bool {
	if !screenID(t.Owner, 'o') || !screenID(t.Machine, 'm') || !tokenConnectorName.MatchString(t.Name) ||
		len(t.Address) > 1024 || strings.ContainsAny(t.Address, "?#") || t.Transport != "streamable_http" && t.Transport != "sse" {
		return false
	}
	u, err := url.Parse(t.Address)
	if err != nil || !mobileOAuthHTTPS(u) || u.ForceQuery || u.RawQuery != "" || u.Opaque != "" ||
		strings.ContainsAny(u.Path, `\`) || strings.ContainsFunc(u.Path, func(c rune) bool {
		return unicode.IsControl(c) || unicode.Is(unicode.Cf, c)
	}) {
		return false
	}
	host := strings.ToLower(strings.TrimSuffix(u.Hostname(), "."))
	if host == "localhost" || strings.HasSuffix(host, ".localhost") {
		return false
	}
	if port := u.Port(); port != "" {
		n, err := strconv.Atoi(port)
		if err != nil || n <= 0 || n > 65535 {
			return false
		}
	}
	return !strings.Contains(t.Address, "${")
}

func mobileBearerToken(token []byte) bool {
	if len(token) == 0 || len(token) > 4096 {
		return false
	}
	for _, c := range token {
		if c < 0x21 || c > 0x7e || c == '\\' || c == '"' {
			return false
		}
	}
	return true
}

// AddMobileHerConnectorToken uses one captured trusted profile and execution
// computer. The clear-text token travels only in credentials/set to that computer.
func (d *Device) AddMobileHerConnectorToken(ctx context.Context, target MobileHerConnectorTokenTarget, token []byte) error {
	if !target.valid() || !mobileBearerToken(token) {
		return errTokenConnector
	}
	o := d.owner()
	active := func() bool {
		if ctx.Err() != nil || o == nil || d.owner() != o {
			return false
		}
		o.mu.Lock()
		defer o.mu.Unlock()
		return o.ownerID == target.Owner && o.rootPub != nil && identity.KeyID(o.rootPub) == target.Device &&
			!o.removed && !o.signedOut && o.leavingPhase == ""
	}
	call := func(ctx context.Context, method string, params []byte, output any) error {
		reply, err := o.HerCall(ctx, target.Machine, &herv1.CallRequest{
			Request: &herv1.Request{Method: method, Params: params},
		})
		if err != nil || reply.GetResponse() == nil || reply.GetResponse().GetError() != nil {
			return errTokenConnector // Never surface an error or response that can echo the token.
		}
		if output != nil && json.Unmarshal(reply.GetResponse().GetResult(), output) != nil {
			return errTokenConnector
		}
		return nil
	}
	marshal := func(value any) []byte {
		result, _ := json.Marshal(value)
		return result
	}
	read := func(ctx context.Context) (tokenConnectorConfig, error) {
		var config tokenConnectorConfig
		err := call(ctx, "config/read", []byte(`{"layers":true}`), &config)
		return config, err
	}
	if !active() {
		return errTokenConnector
	}
	config, err := read(ctx)
	version := config.version(target.Name)
	if err != nil || version == "" || !active() {
		return errTokenConnector
	}

	// A distinct slot prevents a failed/retried setup from overwriting existing credentials.
	slot := "mcp." + target.Name + "." + randomHex(16)
	reference := "${credential:" + slot + "}"
	connector := map[string]any{"url": target.Address, "transport": target.Transport,
		"headers": map[string]string{"Authorization": "Bearer " + reference}}
	committed, writeAttempted := false, false
	defer func() {
		if committed {
			return
		}
		// Cleanup targets only the captured original profile, even if the application switched accounts.
		cleanup, cancel := context.WithTimeout(context.Background(), 8*time.Second)
		defer cancel()
		if writeAttempted {
			fresh, err := read(cleanup)
			if err != nil || len(fresh.Config) == 0 || bytes.Contains(fresh.Config, []byte(reference)) {
				return // The write may have succeeded; do not delete a token that a connector could use.
			}
		}
		_ = call(cleanup, "credentials/delete", marshal(map[string]string{"name": slot}), nil)
	}()
	secret := make([]byte, 0, len(slot)+len(token)+24)
	secret = append(secret, `{"name":"`...)
	secret = append(secret, slot...)
	secret = append(secret, `","value":"`...)
	secret = append(secret, token...)
	secret = append(secret, `"}`...)
	err = call(ctx, "credentials/set", secret, nil)
	clear(secret)
	if err != nil || !active() {
		return errTokenConnector
	}
	probe := map[string]any{"name": target.Name, "url": target.Address, "transport": target.Transport,
		"headers": connector["headers"]}
	var checked struct {
		Kind, Transport string
		Error           *string
	}
	err = call(ctx, "mcp/probe", marshal(map[string]any{"probe_id": randomHex(16), "server": probe}), &checked)
	if err != nil || checked.Error != nil || checked.Kind != "remote" || checked.Transport != target.Transport || !active() {
		return errTokenConnector
	}
	var written struct{ Status string }
	writeAttempted = true
	err = call(ctx, "config/write", marshal(map[string]any{
		"layer": "user", "expected_version": version, "edits": []any{map[string]any{
			"key_path": "mcp_servers." + target.Name, "value": connector, "merge": "replace",
		}},
	}), &written)
	if err != nil || written.Status != "ok" {
		return errTokenConnector
	}
	committed = true
	return nil
}

func (v tokenConnectorConfig) version(name string) string {
	if len(v.Config) == 0 || v.Config[0] != '{' {
		return ""
	}
	var config struct {
		Servers map[string]json.RawMessage `json:"mcp_servers"`
	}
	if json.Unmarshal(v.Config, &config) != nil {
		return ""
	}
	for key := range config.Servers {
		if strings.EqualFold(key, name) {
			return ""
		}
	}
	version := ""
	for _, layer := range v.Layers {
		if layer.Layer != "user" {
			continue
		}
		if version != "" || !layer.Writable || !tokenConnectorVersion.MatchString(layer.Version) {
			return ""
		}
		version = layer.Version
	}
	return version
}
