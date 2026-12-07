package owner

import (
	"context"
	"errors"
	"regexp"
	"strings"
	"unicode/utf8"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel"
	"github.com/hermeshai/hermesh/pkg/identity"
)

var androidHandoffCommand = regexp.MustCompile(`^[A-Za-z0-9_-]{8,128}$`)

const handoffRuntime = identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED
const handoffInteraction = sessionv1.InteractionMode_INTERACTION_MODE_CODE

// StartAndroidHerProviderHandoff starts one new conversation on the selected
// execution computer, never through the normal StartSession offline queue.
func (d *Device) StartAndroidHerProviderHandoff(ctx context.Context, ownerID, device string, req *sessionv1.StartSessionRequest) (*sessionv1.StartSessionResponse, error) {
	if !validAndroidHerProviderHandoff(ownerID, device, req) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("an exact supervised Her handoff is required"))
	}
	o := d.owner()
	current := func() bool {
		if o == nil || d.owner() != o {
			return false
		}
		o.mu.Lock()
		defer o.mu.Unlock()
		return o.ownerID == ownerID && o.rootPub != nil && o.trust != nil && identity.KeyID(o.rootPub) == device &&
			!o.signedOut && !o.removed && !o.wiping && o.leavingPhase == "" &&
			hasKey(o.trust.Root(), identity.MarshalPublicKey(o.rootPub))
	}
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected trusted workspace changed"))
	unverified := connect.NewError(connect.CodeUnavailable, errors.New("could not verify the new Her conversation"))
	if !current() {
		return nil, changed
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	machine := req.GetMachineId()
	if receipt, err := o.claimSessionStart(req, machine); receipt != nil || err != nil {
		if err != nil {
			return nil, err
		}
		if !current() {
			return nil, changed
		}
		if !validAndroidHandoffReceipt(receipt, req) {
			return nil, unverified
		}
		return receipt, nil
	}
	pm, err := o.dialRemoteSessionMachine(ctx, machine)
	if err != nil {
		return nil, err
	}
	catalog, err := pm.Session.ListProviders(ctx, &sessionv1.ListProvidersRequest{
		MachineId: machine, ProjectId: kernel.ScratchProjectID,
	})
	if err != nil {
		return nil, err
	}
	if !androidHandoffHerReady(catalog) {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("Her is not ready on the selected computer"))
	}
	if !current() {
		return nil, changed
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	response, err := pm.Session.StartSession(ctx, req)
	if err != nil {
		return nil, err
	}
	if !validAndroidHandoffReceipt(response, req) {
		return nil, unverified
	}
	if !current() {
		return nil, changed
	}
	if err := o.finishSessionStart(req.GetCommandId(), response); err != nil {
		return nil, unverified
	}
	o.cacheSession(response.GetSession(), nil)
	return response, nil
}

func validAndroidHerProviderHandoff(ownerID, device string, req *sessionv1.StartSessionRequest) bool {
	prompt, locale := req.GetInitialPrompt(), req.GetLocale()
	return screenID(ownerID, 'o') && editGrantDevice.MatchString(device) && screenID(req.GetMachineId(), 'm') &&
		androidHandoffCommand.MatchString(req.GetCommandId()) && prompt != "" && strings.TrimSpace(prompt) == prompt &&
		len(prompt) <= 8<<10 && utf8.ValidString(prompt) && !strings.ContainsRune(prompt, 0) &&
		locale != "" && len(locale) <= 64 && utf8.ValidString(locale) && !strings.ContainsRune(locale, 0) &&
		proto.Equal(req, &sessionv1.StartSessionRequest{
			CommandId: req.GetCommandId(), MachineId: req.GetMachineId(), ProjectId: kernel.ScratchProjectID,
			ModelSelection: &sessionv1.ModelSelection{InstanceId: "her"}, InitialPrompt: prompt, Locale: locale,
			RuntimeMode: handoffRuntime, InteractionMode: handoffInteraction,
			Workspace: &sessionv1.WorkspaceStrategy{Mode: identityv1.Workspace_WORKSPACE_IN_PLACE},
		})
}

func androidHandoffHerReady(catalog *sessionv1.ListProvidersResponse) bool {
	var her *sessionv1.ProviderInstance
	for _, row := range catalog.GetProviders() {
		if row.GetInstanceId() != "her" {
			continue
		}
		if her != nil {
			return false
		}
		her = row
	}
	if her.GetDriver() != "her" || !her.GetEnabled() || !her.GetInstalled() || !her.GetAuthenticated() {
		return false
	}
	switch her.GetCompatibility() {
	case sessionv1.CompatibilityStatus_COMPATIBILITY_STATUS_UNSPECIFIED,
		sessionv1.CompatibilityStatus_COMPATIBILITY_STATUS_SUPPORTED,
		sessionv1.CompatibilityStatus_COMPATIBILITY_STATUS_GRACEFUL:
		return true
	default:
		return false
	}
}

func validAndroidHandoffReceipt(reply *sessionv1.StartSessionResponse, req *sessionv1.StartSessionRequest) bool {
	row, run := reply.GetSession(), reply.GetInitialRun()
	session := row.GetSessionId()
	return !reply.GetQueuedOffline() && !row.GetOfflineQueued() &&
		row.GetMachineId() == req.GetMachineId() && strings.HasPrefix(session, "s_") &&
		kernel.OwnsSession(req.GetMachineId(), session) && row.GetProjectId() == kernel.ScratchProjectID &&
		row.GetModelSelection().GetInstanceId() == "her" && row.GetLineage().GetParentSessionId() == "" &&
		row.GetRuntimeMode() == handoffRuntime && row.GetEffectiveRuntimeMode() == handoffRuntime &&
		run.GetRuntimeMode() == handoffRuntime && run.GetOrdinal() == 1 && run.GetRunId() != "" &&
		run.GetSessionId() == session && run.GetPrompt() == req.GetInitialPrompt()
}
