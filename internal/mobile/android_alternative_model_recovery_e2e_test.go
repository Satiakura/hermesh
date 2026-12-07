package mobile

import (
	"context"
	"encoding/json"
	"slices"
	"strings"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel"
	"github.com/hermeshai/hermesh/internal/machine"
	"github.com/hermeshai/hermesh/pkg/identity"
)

func verifyAndroidAlternativeModelRecovery(t *testing.T, core *Core, host *machine.Machine) {
	t.Helper()
	const svc = "/hermesh.session.v1.SessionService/"
	const action = "AndroidRecoverCodingTurn"
	const provider, original, alternative = "scripted", "scripted-fast", "scripted-pro"
	const quotaProvider = "scripted-quota-alternative"
	const fixedPrompt = "Continue the interrupted task."
	const failure = sessionv1.FailureKind_FAILURE_KIND_MODEL_UNAVAILABLE
	const quota = sessionv1.FailureKind_FAILURE_KIND_QUOTA
	machineID := host.MachineID()
	rpc := func(method string, req, res proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(core, method, req, res); err != nil {
			t.Fatal(err)
		}
	}
	var profile localv1.GetStatusResponse
	rpc("GetStatus", &localv1.GetStatusRequest{}, &profile)
	if !profile.GetInitialized() || profile.GetOwnerId() == "" || profile.GetDeviceKeyId() == "" {
		t.Fatal("fixture is not paired")
	}
	ownerID, deviceID := profile.GetOwnerId(), profile.GetDeviceKeyId()
	// Configure a separate instance on the isolated machine using its actual
	// provider service and the already registered second Scripted driver.
	if _, err := host.Sessions().UpsertProviderInstance(t.Context(), kernel.OwnerPrincipal("recovery-fixture", "Test"),
		&sessionv1.ProviderInstanceConfig{
			InstanceId: quotaProvider, Driver: "fake", DisplayName: "Quota recovery fixture", Enabled: true,
		}); err != nil {
		t.Fatal(err)
	}
	invoke := func(method, owner, device string, request any, response proto.Message, want string) {
		t.Helper()
		body, err := json.Marshal(map[string]any{"ownerId": owner, "deviceKeyId": device, "request": request})
		if err != nil {
			t.Fatal(err)
		}
		data, code, msg := core.InvokeUnaryJSON(method, body, 12*time.Second)
		if code != want || (want != "" && len(data) != 0) {
			t.Fatalf("%s: wanted %q; got %q (%s; %d bytes)", method, want, code, msg, len(data))
		}
		if response != nil {
			if err := protojson.Unmarshal(data, response); err != nil {
				t.Fatal(err)
			}
		}
	}
	var catalog sessionv1.ListProvidersResponse
	invoke(svc+"ListProvidersScoped", ownerID, deviceID,
		map[string]string{"machineId": machineID, "projectId": "scratch"}, &catalog, "")
	for _, instance := range []string{provider, quotaProvider} {
		if !slices.ContainsFunc(catalog.GetProviders(), func(p *sessionv1.ProviderInstance) bool {
			return p.GetInstanceId() == instance && p.GetEnabled() && p.GetInstalled() && p.GetAuthenticated() &&
				slices.ContainsFunc(p.GetModels(), func(m *sessionv1.ModelCatalogEntry) bool { return m.GetSlug() == alternative })
		}) {
			t.Fatalf("paired host did not advertise the alternate model for %s", instance)
		}
	}

	wait := func(sessionID string, settled func(*sessionv1.SessionProjection) bool) *sessionv1.SessionProjection {
		t.Helper()
		ctx, cancel := context.WithTimeout(t.Context(), 12*time.Second)
		defer cancel()
		for {
			var res sessionv1.GetSessionResponse
			rpc(svc+"GetSession", &sessionv1.GetSessionRequest{
				MachineId: machineID, SessionId: sessionID, Compact: true,
			}, &res)
			if !res.GetFromCache() && settled(res.GetProjection()) {
				return res.GetProjection()
			}
			select {
			case <-ctx.Done():
				t.Fatalf("waiting for signed coding history: %v", &res)
			case <-time.After(40 * time.Millisecond):
			}
		}
	}
	startFailure := func(command string, want sessionv1.FailureKind, attachments ...*sessionv1.AttachmentRef) (*sessionv1.Session, *sessionv1.Run) {
		t.Helper()
		prompt := "fail provider_error|There's an issue with the selected model. It may not exist."
		if want == quota {
			prompt = "fail provider_error|API Error 402: provider quota exhausted"
		}
		var started sessionv1.StartSessionResponse
		rpc(svc+"StartSession", &sessionv1.StartSessionRequest{
			MachineId: machineID, ProjectId: "scratch", CommandId: command,
			ModelSelection:  &sessionv1.ModelSelection{InstanceId: provider, Model: original},
			RuntimeMode:     identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
			InteractionMode: sessionv1.InteractionMode_INTERACTION_MODE_PLAN,
			InitialPrompt:   prompt, Attachments: attachments,
		}, &started)
		id, runID := started.GetSession().GetSessionId(), started.GetInitialRun().GetRunId()
		if started.GetQueuedOffline() || id == "" || runID == "" {
			t.Fatalf("expected a signed online start: %v", &started)
		}
		projection := wait(id, func(p *sessionv1.SessionProjection) bool {
			runs := p.GetRuns()
			return p.GetSession().GetActiveRunId() == "" && len(runs) == 1 && runs[0].GetRunId() == runID &&
				runs[0].GetStatus() == sessionv1.RunStatus_RUN_STATUS_FAILED && runs[0].GetProviderSessionId() != "" &&
				runs[0].GetFailure().GetKind() == want
		})
		return projection.GetSession(), projection.GetRuns()[0]
	}
	requestFor := func(sessionID, failedRun string, kind sessionv1.FailureKind, instance string) map[string]any {
		return map[string]any{
			"machineId": machineID, "sessionId": sessionID, "failedRunId": failedRun,
			"locale": "en", "expectedFailureKind": kind.String(),
			"modelSelection": map[string]string{"instanceId": instance, "model": alternative},
		}
	}

	before, failed := startFailure("android-alt-model-recovery-start", failure)
	id, failedID := before.GetSessionId(), failed.GetRunId()
	req := requestFor(id, failedID, failure, provider)
	invoke(action, identity.OwnerID([]byte("other recovery owner")), deviceID, req, nil, "failed_precondition")
	invoke(action, ownerID, identity.Fingerprint([]byte("other recovery device")), req, nil, "failed_precondition")
	req["machineId"] = identity.MachineID([]byte("other recovery machine"))
	invoke(action, ownerID, deviceID, req, nil, "unavailable")
	req["machineId"] = machineID
	req["sessionId"] = id + "_other"
	invoke(action, ownerID, deviceID, req, nil, "not_found")
	req["sessionId"] = id
	req["expectedFailureKind"] = sessionv1.FailureKind_FAILURE_KIND_PROVIDER_ERROR.String()
	invoke(action, ownerID, deviceID, req, nil, "failed_precondition")
	req["expectedFailureKind"] = failure.String()
	for key, value := range map[string]any{
		"text": "Unsent workspace draft", "attachments": []any{}, "runtimeMode": "RUNTIME_MODE_FULL_ACCESS",
		"commandId": "caller-controlled-command",
	} {
		req[key] = value
		invoke(action, ownerID, deviceID, req, nil, "invalid_argument")
		delete(req, key)
	}
	req["modelSelection"] = map[string]string{"instanceId": provider, "model": original}
	invoke(action, ownerID, deviceID, req, nil, "failed_precondition")
	req["modelSelection"] = map[string]string{"instanceId": provider, "model": "never-listed-by-the-machine"}
	invoke(action, ownerID, deviceID, req, nil, "failed_precondition")
	req["modelSelection"] = map[string]string{"instanceId": provider, "model": alternative}

	var recovered sessionv1.DispatchMessageResponse
	invoke(action, ownerID, deviceID, req, &recovered, "")
	next, nextSession := recovered.GetRun(), recovered.GetSession()
	if recovered.GetQueuedOffline() || recovered.GetSteeredActiveRun() || next.GetRunId() == "" ||
		next.GetRunId() == failedID || next.GetRecoveryOfRunId() != failedID ||
		next.GetSessionId() != id || nextSession.GetSessionId() != id ||
		nextSession.GetMachineId() != machineID || next.GetPrompt() != fixedPrompt ||
		len(next.GetAttachments()) != 0 || len(next.GetQuotes()) != 0 ||
		next.GetModelSelection().GetInstanceId() != provider || next.GetModelSelection().GetModel() != alternative ||
		next.GetRuntimeMode() != failed.GetRuntimeMode() || next.GetInteractionMode() != failed.GetInteractionMode() {
		t.Fatalf("recovery did not enqueue a single fixed continuation on the verified model: %v", &recovered)
	}
	var replay sessionv1.DispatchMessageResponse
	invoke(action, ownerID, deviceID, req, &replay, "")
	if replay.GetRun().GetRunId() != next.GetRunId() {
		t.Fatalf("duplicate recovery created another run: %v", &replay)
	}
	settled := wait(id, func(p *sessionv1.SessionProjection) bool {
		return p.GetSession().GetActiveRunId() == "" && slices.ContainsFunc(p.GetRuns(), func(run *sessionv1.Run) bool {
			return run.GetRunId() == next.GetRunId() && run.GetRecoveryOfRunId() == failedID &&
				run.GetStatus() == sessionv1.RunStatus_RUN_STATUS_COMPLETED
		})
	})
	var switched, sent uint64
	for _, item := range settled.GetItems() {
		if item.GetRunId() != next.GetRunId() {
			continue
		}
		if item.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_MODEL_SWITCH &&
			item.GetFromSelection().GetModel() == original && item.GetToSelection().GetModel() == alternative {
			switched = item.GetSeq()
		}
		if item.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE && item.GetText() == fixedPrompt {
			sent = item.GetSeq()
		}
	}
	if len(settled.GetRuns()) != 2 || settled.GetRuns()[0].GetRunId() != failedID ||
		settled.GetRuns()[0].GetStatus() != sessionv1.RunStatus_RUN_STATUS_FAILED ||
		settled.GetRuns()[0].GetModelSelection().GetModel() != original ||
		settled.GetSession().GetRuntimeMode() != before.GetRuntimeMode() ||
		settled.GetSession().GetInteractionMode() != before.GetInteractionMode() || switched == 0 || sent <= switched {
		t.Fatalf("expected the original failure plus exactly one completed model-switch continuation: %v", settled)
	}

	staleSession, staleRun := startFailure("android-alt-model-recovery-stale", failure)
	staleID := staleSession.GetSessionId()
	var manual sessionv1.DispatchMessageResponse
	rpc(svc+"DispatchMessage", &sessionv1.DispatchMessageRequest{
		MachineId: machineID, SessionId: staleID, CommandId: "android-alt-model-recovery-manual",
		Text: "say Selected a newer turn manually",
	}, &manual)
	wait(staleID, func(p *sessionv1.SessionProjection) bool {
		return p.GetSession().GetActiveRunId() == "" && slices.ContainsFunc(p.GetRuns(), func(run *sessionv1.Run) bool {
			return run.GetRunId() == manual.GetRun().GetRunId() && run.GetStatus() == sessionv1.RunStatus_RUN_STATUS_COMPLETED
		})
	})
	invoke(action, ownerID, deviceID, requestFor(staleID, staleRun.GetRunId(), failure, provider), nil, "failed_precondition")

	const privateName = "quota-original-only-attachment.txt"
	var uploaded sessionv1.UploadBlobResponse
	rpc(svc+"UploadBlob", &sessionv1.UploadBlobRequest{
		MachineId: machineID, Name: privateName, MimeType: "text/plain", Data: []byte("Original attachment scope fixture."),
	}, &uploaded)
	if uploaded.GetAttachment().GetName() != privateName {
		t.Fatalf("expected the staged original attachment: %v", &uploaded)
	}
	quotaSession, quotaRun := startFailure("android-alt-quota-recovery-start", quota, uploaded.GetAttachment())
	quotaID, quotaRunID := quotaSession.GetSessionId(), quotaRun.GetRunId()
	if len(quotaRun.GetAttachments()) != 1 || quotaRun.GetAttachments()[0].GetName() != privateName {
		t.Fatalf("fixture original failed turn did not contain its attachment: %v", quotaRun)
	}
	invoke(action, ownerID, deviceID, requestFor(quotaID, quotaRunID, quota, provider), nil, "failed_precondition")
	var resumed sessionv1.DispatchMessageResponse
	quotaReq := requestFor(quotaID, quotaRunID, quota, quotaProvider)
	invoke(action, ownerID, deviceID, quotaReq, &resumed, "")
	accepted := resumed.GetRun()
	if resumed.GetQueuedOffline() || resumed.GetSteeredActiveRun() || accepted.GetRunId() == "" ||
		accepted.GetRecoveryOfRunId() != quotaRunID || accepted.GetSessionId() != quotaID ||
		accepted.GetModelSelection().GetInstanceId() != quotaProvider || accepted.GetModelSelection().GetModel() != alternative ||
		accepted.GetPrompt() != fixedPrompt || len(accepted.GetAttachments()) != 0 {
		t.Fatalf("quota continuation did not move to the other verified provider: %v", &resumed)
	}
	finalQuota := wait(quotaID, func(p *sessionv1.SessionProjection) bool {
		return len(p.GetRuns()) == 2 && p.GetRuns()[1].GetRunId() == accepted.GetRunId() &&
			p.GetRuns()[1].GetStatus() == sessionv1.RunStatus_RUN_STATUS_COMPLETED && p.GetSession().GetActiveRunId() == ""
	})
	finalRun := finalQuota.GetRuns()[1]
	if finalRun.GetProviderSessionId() == "" || finalRun.GetProviderSessionId() == quotaRun.GetProviderSessionId() ||
		finalRun.GetRecoveryOfRunId() != quotaRunID ||
		!slices.ContainsFunc(finalQuota.GetItems(), func(item *sessionv1.TurnItem) bool {
			return item.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_HANDOFF && item.GetRunId() == finalRun.GetRunId() &&
				item.GetFromSelection().GetInstanceId() == provider && item.GetToSelection().GetInstanceId() == quotaProvider
		}) || strings.Contains(finalRun.GetHandoffSummary(), privateName) ||
		strings.Contains(finalRun.GetHandoffSummary(), uploaded.GetAttachment().GetBlobSha256()) {
		t.Fatalf("quota recovery should hand off conversation without the original attachment reference: %v", finalRun)
	}
}
