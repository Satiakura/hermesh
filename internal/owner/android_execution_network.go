package owner

import (
	"context"
	"errors"
	"slices"
	"strings"
	"time"
	"unicode"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/types/known/timestamppb"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	machinev1 "github.com/hermeshai/hermesh/gen/go/hermesh/machine/v1"
	"github.com/hermeshai/hermesh/internal/machine"
	"github.com/hermeshai/hermesh/internal/netproxy"
	"github.com/hermeshai/hermesh/internal/peer"
	"github.com/hermeshai/hermesh/pkg/identity"
)

type AndroidExecutionNetworkTarget struct {
	Owner, Device, Machine, Agent string
}

type AndroidExecutionProxyState struct {
	Mode              string   `json:"mode"`
	URL               string   `json:"url"`
	Username          string   `json:"username"`
	HasPassword       bool     `json:"hasPassword"`
	BypassList        []string `json:"bypassList"`
	DetectedSystemURL string   `json:"detectedSystemUrl,omitempty"`
}

type AndroidExecutionNetwork struct {
	Machines []androidExecutionNetworkMachine `json:"machines"`
}

type androidExecutionNetworkMachine struct {
	ID     string                        `json:"machineId"`
	Name   string                        `json:"machineName"`
	Online bool                          `json:"online"`
	Status androidExecutionNetworkStatus `json:"status"`
}

type androidExecutionNetworkStatus struct {
	Methods []string                       `json:"methods"`
	Proxy   *AndroidExecutionProxyState    `json:"networkProxy,omitempty"`
	Agents  []androidExecutionNetworkAgent `json:"agents"`
}

type androidExecutionNetworkAgent struct {
	Name  string                      `json:"name"`
	Proxy *AndroidExecutionProxyState `json:"networkProxy,omitempty"`
}

type AndroidExecutionNetworkProbe struct {
	Machine string `json:"machineId"`
	Agent   string `json:"agent"`
	OK      bool   `json:"ok"`
	Millis  uint32 `json:"millis"`
}

var (
	errExecutionNetworkChanged     = connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected workspace, computer or network settings changed"))
	errExecutionNetworkInvalid     = connect.NewError(connect.CodeInvalidArgument, errors.New("invalid execution network setting"))
	errExecutionNetworkUnavailable = connect.NewError(connect.CodeUnavailable, errors.New("could not verify execution network settings"))
)

func (t AndroidExecutionNetworkTarget) valid() bool {
	return screenID(t.Owner, 'o') && editGrantDevice.MatchString(t.Device) && screenID(t.Machine, 'm') &&
		(t.Agent == "" || slices.Contains(machine.AgentNames(), t.Agent))
}

func (d *Device) ReadAndroidExecutionNetwork(ctx context.Context, target AndroidExecutionNetworkTarget) (*AndroidExecutionNetwork, error) {
	p, current, err := d.androidExecutionNetworkPeer(ctx, target)
	if err != nil {
		return nil, err
	}
	return readAndroidExecutionNetwork(ctx, p, current, target)
}

func (d *Device) SetAndroidExecutionNetwork(ctx context.Context, target AndroidExecutionNetworkTarget,
	config *identityv1.NetworkProxyConfig, expected AndroidExecutionProxyState) (*AndroidExecutionNetwork, error) {
	p, current, err := d.androidExecutionNetworkPeer(ctx, target)
	if err != nil {
		return nil, err
	}
	actual, err := readAndroidExecutionNetwork(ctx, p, current, target)
	if err != nil {
		return nil, err
	}
	before, err := actual.config(target.Agent)
	if err != nil {
		return nil, err
	}
	if !before.same(expected) || !current() {
		return nil, errExecutionNetworkChanged
	}
	want, err := validateAndroidExecutionProxy(config, before, target.Agent)
	if err != nil {
		return nil, err
	}
	if !current() {
		return nil, errExecutionNetworkChanged
	}
	cmd := &identityv1.AdminCommand{OwnerId: target.Owner, TargetMachineId: target.Machine,
		CommandId: identity.RandomCode(16), ExpiresAt: timestamppb.New(time.Now().Add(time.Minute)),
		Command: &identityv1.AdminCommand_SetNetworkProxy{SetNetworkProxy: &identityv1.SetNetworkProxy{
			Agent: target.Agent, Config: config,
		}},
	}
	if _, err := p.Admin.ApplyAdminCommand(ctx, &machinev1.ApplyAdminCommandRequest{Settings: cmd}); err != nil {
		return nil, olderMachine(err)
	}
	after, err := readAndroidExecutionNetwork(ctx, p, current, target)
	if err != nil {
		return nil, err
	}
	saved, err := after.config(target.Agent)
	if err != nil || !want.same(saved) {
		return nil, errExecutionNetworkUnavailable
	}
	return after, nil
}

func (d *Device) TestAndroidExecutionNetwork(ctx context.Context, target AndroidExecutionNetworkTarget,
	config *identityv1.NetworkProxyConfig, expected *AndroidExecutionProxyState) (*AndroidExecutionNetworkProbe, error) {
	p, current, err := d.androidExecutionNetworkPeer(ctx, target)
	if err != nil {
		return nil, err
	}
	if config.GetKeepPassword() && expected == nil {
		return nil, errExecutionNetworkInvalid
	}
	actual, err := readAndroidExecutionNetwork(ctx, p, current, target)
	if err != nil {
		return nil, err
	}
	before, err := actual.config(target.Agent)
	if err != nil {
		return nil, err
	}
	if expected != nil && !before.same(*expected) {
		return nil, errExecutionNetworkChanged
	}
	// The host's test treats unspecified as system (not the saved default).
	// Inherit is therefore not a draft that this existing procedure can test.
	if config.GetMode() == identityv1.ProxyMode_PROXY_MODE_UNSPECIFIED {
		return nil, errExecutionNetworkInvalid
	}
	if _, err := validateAndroidExecutionProxy(config, before, target.Agent); err != nil {
		return nil, err
	}
	if !current() {
		return nil, errExecutionNetworkChanged
	}
	result, err := p.Admin.TestNetworkProxy(ctx, &machinev1.TestNetworkProxyRequest{Agent: target.Agent, Config: config})
	if err != nil {
		return nil, olderMachine(err)
	}
	if result == nil || !current() {
		return nil, errExecutionNetworkChanged
	}
	// Detail from an outbound connection failure may contain its URL or
	// proxy credentials. Only the result and duration cross this boundary.
	return &AndroidExecutionNetworkProbe{Machine: target.Machine, Agent: target.Agent, OK: result.Ok, Millis: result.Millis}, nil
}

func (d *Device) androidExecutionNetworkPeer(ctx context.Context, target AndroidExecutionNetworkTarget) (*peer.Machine, func() bool, error) {
	if !target.valid() {
		return nil, nil, errExecutionNetworkInvalid
	}
	o := d.owner()
	current := func() bool {
		if o == nil || ctx.Err() != nil || d.owner() != o {
			return false
		}
		o.mu.Lock()
		defer o.mu.Unlock()
		if o.ownerID != target.Owner || o.rootPub == nil || o.trust == nil ||
			o.removed || o.signedOut || o.wiping || o.leavingPhase != "" {
			return false
		}
		key := identity.MarshalPublicKey(o.rootPub)
		return identity.Fingerprint(key) == target.Device && hasKey(o.trust.Root(), key)
	}
	if !current() {
		return nil, nil, errExecutionNetworkChanged
	}
	p, err := o.machineClient(ctx, target.Machine)
	if err != nil {
		return nil, nil, err
	}
	if p == nil || p.MachineID != target.Machine || !current() {
		return nil, nil, errExecutionNetworkChanged
	}
	return p, current, nil
}

func readAndroidExecutionNetwork(ctx context.Context, p *peer.Machine, current func() bool,
	target AndroidExecutionNetworkTarget) (*AndroidExecutionNetwork, error) {
	info, err := p.Info.GetInfo(ctx, &machinev1.GetInfoRequest{})
	if err != nil {
		return nil, err
	}
	status := info.GetStatus()
	if info.GetMachineId() != target.Machine || status == nil || !current() {
		return nil, errExecutionNetworkChanged
	}
	row := androidExecutionNetworkMachine{
		ID: target.Machine, Name: info.GetMachineName(), Online: true,
		Status: androidExecutionNetworkStatus{Methods: append([]string{}, status.GetMethods()...), Agents: []androidExecutionNetworkAgent{}},
	}
	if status.GetNetworkProxy() == nil || len(status.GetMethods()) != 0 && !slices.Contains(status.GetMethods(), "TestNetworkProxy") {
		return nil, connect.NewError(connect.CodeUnimplemented, errors.New("this computer does not support network settings"))
	}
	if row.Status.Proxy, err = projectAndroidExecutionProxy(status.GetNetworkProxy(), false); err != nil {
		return nil, err
	}
	known := machine.AgentNames()
	seen := make(map[string]bool)
	for _, a := range status.GetAgents() {
		name := a.GetName()
		if !slices.Contains(known, name) {
			continue
		}
		if seen[name] {
			return nil, errExecutionNetworkUnavailable
		}
		seen[name] = true
		agent := androidExecutionNetworkAgent{Name: name}
		if a.GetNetworkProxy() != nil {
			if agent.Proxy, err = projectAndroidExecutionProxy(a.GetNetworkProxy(), true); err != nil {
				return nil, err
			}
		}
		row.Status.Agents = append(row.Status.Agents, agent)
	}
	return &AndroidExecutionNetwork{Machines: []androidExecutionNetworkMachine{row}}, nil
}

func (n *AndroidExecutionNetwork) config(agent string) (AndroidExecutionProxyState, error) {
	state := n.Machines[0].Status
	if state.Proxy == nil || len(state.Methods) != 0 && !slices.Contains(state.Methods, "TestNetworkProxy") {
		return AndroidExecutionProxyState{}, connect.NewError(connect.CodeUnimplemented, errors.New("this computer does not support network settings"))
	}
	if agent == "" {
		return *state.Proxy, nil
	}
	for _, entry := range state.Agents {
		if entry.Name == agent && entry.Proxy != nil {
			return *entry.Proxy, nil
		}
	}
	return AndroidExecutionProxyState{Mode: identityv1.ProxyMode_PROXY_MODE_UNSPECIFIED.String(), BypassList: []string{}}, nil
}

func (s AndroidExecutionProxyState) same(other AndroidExecutionProxyState) bool {
	return s.Mode == other.Mode && s.URL == other.URL && s.Username == other.Username &&
		s.HasPassword == other.HasPassword && slices.Equal(s.BypassList, other.BypassList)
}

func projectAndroidExecutionProxy(st *machinev1.NetworkProxyStatus, override bool) (*AndroidExecutionProxyState, error) {
	mode := st.GetMode()
	if mode == identityv1.ProxyMode_PROXY_MODE_UNSPECIFIED && !override {
		mode = identityv1.ProxyMode_PROXY_MODE_SYSTEM
	}
	switch mode {
	case identityv1.ProxyMode_PROXY_MODE_UNSPECIFIED, identityv1.ProxyMode_PROXY_MODE_SYSTEM,
		identityv1.ProxyMode_PROXY_MODE_CUSTOM, identityv1.ProxyMode_PROXY_MODE_DIRECT:
	default:
		return nil, errExecutionNetworkUnavailable
	}
	url := st.GetUrl()
	if url != "" {
		clean, user, pass, err := netproxy.ParseServerURL(url)
		if err != nil || clean != url || user != "" || pass != "" {
			return nil, errExecutionNetworkUnavailable
		}
	} else if mode == identityv1.ProxyMode_PROXY_MODE_CUSTOM {
		return nil, errExecutionNetworkUnavailable
	}
	user := st.GetUsername()
	bypass, err := netproxy.NormalizeBypassList(st.GetBypassList())
	if err != nil || !slices.Equal(bypass, st.GetBypassList()) ||
		len(user) > 512 || strings.ContainsFunc(user, unicode.IsControl) || st.GetHasPassword() && user == "" {
		return nil, errExecutionNetworkUnavailable
	}
	projected := &AndroidExecutionProxyState{Mode: mode.String(), URL: url, Username: user, HasPassword: st.GetHasPassword(),
		BypassList: append([]string{}, bypass...)}
	if detected := st.GetDetectedSystemUrl(); !override && detected != "" {
		if clean, user, password, err := netproxy.ParseServerURL(detected); err == nil && user == "" && password == "" {
			projected.DetectedSystemURL = clean
		}
	}
	return projected, nil
}

func validateAndroidExecutionProxy(config *identityv1.NetworkProxyConfig, before AndroidExecutionProxyState, agent string) (AndroidExecutionProxyState, error) {
	if config == nil {
		return AndroidExecutionProxyState{}, errExecutionNetworkInvalid
	}
	if config.Mode != identityv1.ProxyMode_PROXY_MODE_CUSTOM {
		if config.Url != "" || config.Username != "" || config.Password != "" || config.KeepPassword || len(config.BypassList) != 0 {
			return AndroidExecutionProxyState{}, errExecutionNetworkInvalid
		}
		switch config.Mode {
		case identityv1.ProxyMode_PROXY_MODE_DIRECT:
		case identityv1.ProxyMode_PROXY_MODE_SYSTEM:
			if agent != "" { // Named overrides use the one explicit inherit value.
				return AndroidExecutionProxyState{}, errExecutionNetworkInvalid
			}
		case identityv1.ProxyMode_PROXY_MODE_UNSPECIFIED:
			if agent == "" {
				return AndroidExecutionProxyState{}, errExecutionNetworkInvalid
			}
			return AndroidExecutionProxyState{Mode: config.Mode.String(), BypassList: []string{}}, nil
		default:
			return AndroidExecutionProxyState{}, errExecutionNetworkInvalid
		}
		before.Mode = config.Mode.String()
		return before, nil // The host keeps the dormant custom draft for these modes.
	}
	clean, user, pass, err := netproxy.ParseServerURL(config.Url)
	if err != nil || clean != config.Url || user != "" || pass != "" || config.Username != strings.TrimSpace(config.Username) ||
		config.Username == "" && (config.Password != "" || config.KeepPassword) || config.Password != "" && config.KeepPassword {
		return AndroidExecutionProxyState{}, errExecutionNetworkInvalid
	}
	// Never read a saved password. A stand-in here makes the existing host
	// validator check the exact URL + username of any keep-password action.
	old := &netproxy.StoredConfig{URL: before.URL, Username: before.Username}
	if before.HasPassword {
		old.Password = "stored"
	}
	next, err := netproxy.ValidateAndMerge(config, old, agent != "")
	if err != nil || next == nil {
		return AndroidExecutionProxyState{}, errExecutionNetworkInvalid
	}
	state, err := projectAndroidExecutionProxy(next.ToStatus(""), agent != "")
	if err != nil {
		return AndroidExecutionProxyState{}, err
	}
	return *state, nil
}
