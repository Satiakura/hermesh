package owner

import (
	"context"
	"errors"
	"regexp"
	"time"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	relayv1 "github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1/relayv1connect"
	"github.com/hermeshai/hermesh/pkg/identity"
)

type AndroidAgentWakeTarget struct {
	Owner, Device, GrantID, ClientID string
}

func (t AndroidAgentWakeTarget) Valid() bool {
	return screenID(t.Owner, 'o') && editGrantDevice.MatchString(t.Device) &&
		editGrantID.MatchString(t.GrantID) && screenID(t.ClientID, 'c')
}

type AndroidAgentWakes struct {
	GrantID            string                 `json:"grantId"`
	ClientID           string                 `json:"clientId"`
	Wakes              []androidAgentWake     `json:"wakes"`
	SupportsCheckExact bool                   `json:"supportsCheckExact,omitempty"`
	Check              *androidAgentWakeCheck `json:"check,omitempty"`
}

type androidAgentWakeCheck struct {
	OK     bool  `json:"ok"`
	Status int32 `json:"status"`
}

type androidAgentWake struct {
	Name       string                 `json:"name"`
	Revision   string                 `json:"revision,omitempty"`
	State      string                 `json:"state"`
	LastRingAt string                 `json:"lastRingAt,omitempty"`
	LastStatus int32                  `json:"lastStatus"`
	Waiting    uint32                 `json:"waiting"`
	Recent     []androidAgentWakeRing `json:"recent"`
}

type androidAgentWakeRing struct {
	At     string `json:"at"`
	Check  bool   `json:"check"`
	As     string `json:"as"`
	Status int32  `json:"status"`
}

var (
	errAndroidWakeGrantChanged = connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected workspace or grant changed"))
	errAndroidWakeChanged      = connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected wake configuration changed"))
	errAndroidWakeInvalid      = connect.NewError(connect.CodeUnavailable, errors.New("could not verify wake status"))
	androidWakeRevision        = regexp.MustCompile(`^[0-9a-f]{64}$`)
)

// ReadAndroidAgentWakes exposes only the selected grant's wake state and
// history. The ListWakes projection used by desktop also carries the webhook
// URL and free-form failure text, so it must not cross the Android UI boundary.
func (d *Device) ReadAndroidAgentWakes(ctx context.Context, target AndroidAgentWakeTarget) (*AndroidAgentWakes, error) {
	if !target.Valid() {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the exact workspace, trusted device, and grant are required"))
	}
	ctl, current, err := d.androidWakeControl(ctx, target)
	if err != nil {
		return nil, err
	}
	original, err := readAndroidWakeGrant(ctx, ctl, current, target)
	if err != nil {
		return nil, err
	}
	wakes, err := ctl.ListWakes(ctx, &relayv1.ListWakesRequest{ClientId: target.ClientID})
	if connect.CodeOf(err) == connect.CodeUnimplemented {
		// Self-hosted relays without an MCP gateway have no wake settings.
		wakes = &relayv1.ListWakesResponse{}
	} else if err != nil {
		return nil, err
	}
	if err := verifyAndroidWakeGrant(ctx, ctl, current, target, original); err != nil {
		return nil, err
	}
	return projectAndroidWakes(target, wakes)
}

// ValidAndroidWakeSelection accepts only an exact normalized name and an
// opaque relay revision. An empty name denotes the agent's default wake.
func ValidAndroidWakeSelection(name, revision string) bool {
	return androidWakeName(name) && androidWakeRevision.MatchString(revision)
}

// CheckAndroidAgentWake asks the relay to wake one already configured address
// once. The relay must compare both revisions before sending the request.
func (d *Device) CheckAndroidAgentWake(ctx context.Context, target AndroidAgentWakeTarget, name, revision string,
	grantVersion uint64) (*AndroidAgentWakes, error) {
	if !target.Valid() || !ValidAndroidWakeSelection(name, revision) || grantVersion == 0 {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the exact wake configuration is required"))
	}
	ctl, current, err := d.androidWakeControl(ctx, target)
	if err != nil {
		return nil, err
	}
	original, err := readAndroidWakeGrant(ctx, ctl, current, target)
	if err != nil {
		return nil, err
	}
	if original.GetVersion() != grantVersion {
		return nil, errAndroidWakeGrantChanged
	}
	before, err := listAndroidAgentWakes(ctx, ctl, target)
	if err != nil {
		return nil, err
	}
	if !before.SupportsCheckExact {
		return nil, connect.NewError(connect.CodeUnimplemented, errors.New("the relay does not support exact manual wakes"))
	}
	if selected := before.find(name); selected == nil || selected.Revision != revision {
		return nil, errAndroidWakeChanged
	}
	if current() == nil {
		return nil, errAndroidWakeGrantChanged
	}
	result, err := ctl.CheckWakeExact(ctx, &relayv1.CheckWakeExactRequest{
		ClientId: target.ClientID, Name: name, ExpectedRevision: revision,
		GrantId: target.GrantID, GrantVersion: grantVersion,
	})
	if err != nil {
		return nil, err
	}
	checked, wake := result.GetCheck(), result.GetWake()
	status := checked.GetStatus()
	if checked == nil || wake.GetClientId() != target.ClientID || wake.GetName() != name ||
		wake.GetRevision() != revision || !wake.GetLastRingAt().IsValid() || wake.GetLastStatus() != status ||
		!androidWakeStatus(status) || checked.GetOk() != (status >= 200 && status < 300) {
		return nil, errAndroidWakeInvalid
	}
	after, err := listAndroidAgentWakes(ctx, ctl, target)
	if err != nil {
		return nil, err
	}
	if err := verifyAndroidWakeGrant(ctx, ctl, current, target, original); err != nil {
		return nil, err
	}
	if selected := after.find(name); selected == nil || selected.Revision != revision {
		return nil, errAndroidWakeChanged
	}
	if !after.SupportsCheckExact {
		return nil, errAndroidWakeInvalid
	}
	after.Check = &androidAgentWakeCheck{OK: checked.GetOk(), Status: status}
	return after, nil
}

// StopAndroidAgentWake removes exactly the configuration just reviewed by
// the device. The relay compares the grant and wake revisions before making
// the change, and a fresh list must confirm the exact wake no longer exists.
func (d *Device) StopAndroidAgentWake(ctx context.Context, target AndroidAgentWakeTarget, name, revision string) (*AndroidAgentWakes, error) {
	if !target.Valid() || !ValidAndroidWakeSelection(name, revision) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the exact wake configuration is required"))
	}
	ctl, current, err := d.androidWakeControl(ctx, target)
	if err != nil {
		return nil, err
	}
	original, err := readAndroidWakeGrant(ctx, ctl, current, target)
	if err != nil {
		return nil, err
	}
	before, err := listAndroidAgentWakes(ctx, ctl, target)
	if err != nil {
		return nil, err
	}
	selected := before.find(name)
	if selected == nil || selected.Revision != revision {
		return nil, errAndroidWakeChanged
	}
	if current() == nil {
		return nil, errAndroidWakeGrantChanged
	}
	if _, err := ctl.ClearWakeExact(ctx, &relayv1.ClearWakeExactRequest{
		ClientId: target.ClientID, Name: name, ExpectedRevision: revision,
		GrantId: target.GrantID, GrantVersion: original.GetVersion(),
	}); err != nil {
		return nil, err
	}
	after, err := listAndroidAgentWakes(ctx, ctl, target)
	if err != nil {
		return nil, err
	}
	if err := verifyAndroidWakeGrant(ctx, ctl, current, target, original); err != nil {
		return nil, err
	}
	if after.find(name) != nil {
		return nil, errAndroidWakeInvalid
	}
	return after, nil
}

func listAndroidAgentWakes(ctx context.Context, ctl relayv1connect.OwnerControlServiceClient,
	target AndroidAgentWakeTarget) (*AndroidAgentWakes, error) {
	wakes, err := ctl.ListWakes(ctx, &relayv1.ListWakesRequest{ClientId: target.ClientID})
	if err != nil {
		return nil, err
	}
	return projectAndroidWakes(target, wakes)
}

func (w *AndroidAgentWakes) find(name string) *androidAgentWake {
	for i := range w.Wakes {
		if w.Wakes[i].Name == name {
			return &w.Wakes[i]
		}
	}
	return nil
}

func (d *Device) androidWakeControl(ctx context.Context, target AndroidAgentWakeTarget) (
	relayv1connect.OwnerControlServiceClient, func() *identity.Trust, error,
) {
	o := d.owner()
	current := func() *identity.Trust {
		if o == nil || ctx.Err() != nil || d.owner() != o {
			return nil
		}
		o.mu.Lock()
		defer o.mu.Unlock()
		if o.ownerID != target.Owner || o.rootPub == nil || o.trust == nil ||
			o.removed || o.signedOut || o.wiping || o.leavingPhase != "" {
			return nil
		}
		key := identity.MarshalPublicKey(o.rootPub)
		if identity.Fingerprint(key) != target.Device || !hasKey(o.trust.Root(), key) {
			return nil
		}
		return o.trust
	}
	if current() == nil {
		return nil, nil, errAndroidWakeGrantChanged
	}
	ctl, err := o.wakeControl(ctx)
	return ctl, current, err
}

func verifyAndroidWakeGrant(ctx context.Context, ctl relayv1connect.OwnerControlServiceClient,
	current func() *identity.Trust, target AndroidAgentWakeTarget, original *identityv1.Grant) error {
	latest, err := readAndroidWakeGrant(ctx, ctl, current, target)
	if err != nil {
		return err
	}
	if !proto.Equal(original, latest) || current() == nil {
		return errAndroidWakeGrantChanged
	}
	return nil
}

func readAndroidWakeGrant(ctx context.Context, ctl relayv1connect.OwnerControlServiceClient,
	current func() *identity.Trust, target AndroidAgentWakeTarget) (*identityv1.Grant, error) {
	all, err := ctl.ListClients(ctx, &relayv1.ListClientsRequest{})
	if err != nil {
		return nil, err
	}
	trust := current()
	if trust == nil {
		return nil, errAndroidWakeGrantChanged
	}
	var found *identityv1.Grant
	now := time.Now()
	for _, entry := range all.GetClients() {
		signed := entry.GetGrant()
		var unverified identityv1.Grant
		if identity.Unverified(signed, &unverified) != nil || unverified.GetGrantId() != target.GrantID {
			continue
		}
		grant, _, err := trust.VerifyGrant(signed, now)
		if err != nil || found != nil || entry.GetRevoked() || grant.GetVersion() == 0 ||
			grant.GetOwnerId() != target.Owner || grant.GetClientId() != target.ClientID ||
			!grant.GetExpiresAt().IsValid() || !now.Before(grant.GetExpiresAt().AsTime()) ||
			grant.GetNotBefore() != nil && (!grant.GetNotBefore().IsValid() || now.Before(grant.GetNotBefore().AsTime())) {
			return nil, errAndroidWakeGrantChanged
		}
		found = grant
	}
	if found == nil {
		return nil, errAndroidWakeGrantChanged
	}
	return found, nil
}

func projectAndroidWakes(target AndroidAgentWakeTarget, response *relayv1.ListWakesResponse) (*AndroidAgentWakes, error) {
	if response == nil {
		return nil, errAndroidWakeInvalid
	}
	wakes := response.GetWakes()
	result := &AndroidAgentWakes{GrantID: target.GrantID, ClientID: target.ClientID, SupportsCheckExact: response.GetSupportsCheckExact(),
		Wakes: make([]androidAgentWake, 0, len(wakes))}
	seen := make(map[string]bool, len(wakes))
	for _, wake := range wakes {
		name := wake.GetName()
		if wake.GetClientId() != target.ClientID || !androidWakeName(name) || seen[name] ||
			(wake.GetState() != "on" && wake.GetState() != "broken") || !androidWakeStatus(wake.GetLastStatus()) {
			return nil, errAndroidWakeInvalid
		}
		seen[name] = true
		revision := wake.GetRevision()
		if revision != "" && !androidWakeRevision.MatchString(revision) {
			return nil, errAndroidWakeInvalid
		}
		row := androidAgentWake{Name: name, Revision: revision, State: wake.GetState(), LastStatus: wake.GetLastStatus(), Waiting: wake.GetWaiting(),
			Recent: make([]androidAgentWakeRing, 0, len(wake.GetRecent()))}
		if at := wake.GetLastRingAt(); at != nil {
			if !at.IsValid() {
				return nil, errAndroidWakeInvalid
			}
			row.LastRingAt = at.AsTime().Format(time.RFC3339Nano)
		}
		for _, ring := range wake.GetRecent() {
			if !ring.GetAt().IsValid() || !androidWakeName(ring.GetAs()) || !androidWakeStatus(ring.GetStatus()) {
				return nil, errAndroidWakeInvalid
			}
			row.Recent = append(row.Recent, androidAgentWakeRing{At: ring.GetAt().AsTime().Format(time.RFC3339Nano),
				Check: ring.GetCheck(), As: ring.GetAs(), Status: ring.GetStatus()})
		}
		result.Wakes = append(result.Wakes, row)
	}
	return result, nil
}

func androidWakeName(name string) bool {
	if name == "" {
		return true
	}
	canonical, err := identity.NormalizeName(name)
	return err == nil && canonical == name
}

func androidWakeStatus(code int32) bool { return code == 0 || code >= 100 && code <= 999 }
