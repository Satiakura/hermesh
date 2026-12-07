package mobile

import (
	"encoding/json"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel"
)

func verifyAndroidCodingRetry(t *testing.T, core *Core, machine string) {
	t.Helper()
	const svc = "/hermesh.session.v1.SessionService/"
	var profile localv1.GetStatusResponse
	if err := androidTestJSONCall(core, "GetStatus", &localv1.GetStatusRequest{}, &profile); err != nil {
		t.Fatal(err)
	}
	var started sessionv1.StartSessionResponse
	if err := androidTestJSONCall(core, svc+"StartSession", &sessionv1.StartSessionRequest{
		CommandId: "android-retry-fixture-start", MachineId: machine, ProjectId: "scratch",
		ModelSelection: &sessionv1.ModelSelection{InstanceId: "scripted", Model: "scripted-fast"},
		RuntimeMode:    identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
		InitialPrompt:  "fail provider_error|fixture provider failure",
	}, &started); err != nil {
		t.Fatal(err)
	}
	sessionID, failedID := started.GetSession().GetSessionId(), started.GetInitialRun().GetRunId()
	deadline := time.Now().Add(10 * time.Second)
	for {
		var found sessionv1.GetSessionResponse
		if err := androidTestJSONCall(core, svc+"GetSession", &sessionv1.GetSessionRequest{
			MachineId: machine, SessionId: sessionID, Compact: true,
		}, &found); err != nil {
			t.Fatal(err)
		}
		runs := found.GetProjection().GetRuns()
		if len(runs) == 1 && runs[0].GetStatus() == sessionv1.RunStatus_RUN_STATUS_FAILED &&
			runs[0].GetFailure().GetRetryable() && runs[0].GetProviderSessionId() != "" {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("the deterministic agent did not leave a retryable failed turn: %v", &found)
		}
		time.Sleep(40 * time.Millisecond)
	}

	invoke := func(device string, request map[string]any) (*sessionv1.DispatchMessageResponse, string) {
		t.Helper()
		body, err := json.Marshal(map[string]any{"ownerId": profile.OwnerId, "deviceKeyId": device, "request": request})
		if err != nil {
			t.Fatal(err)
		}
		data, code, message := core.InvokeUnaryJSON("AndroidRetrySessionTurn", body, 15*time.Second)
		var receipt sessionv1.DispatchMessageResponse
		if code == "" {
			if err := protojson.Unmarshal(data, &receipt); err != nil {
				t.Fatal(err)
			}
		} else {
			t.Logf("Retry rejected: %s (%s)", code, message)
		}
		return &receipt, code
	}
	target := map[string]any{"machineId": machine, "sessionId": sessionID, "runId": failedID, "locale": "en"}
	if _, got := invoke("other-device", target); got != "failed_precondition" {
		t.Fatalf("wrong device was not rejected: %q", got)
	}
	target["machineId"] = "m_aaaaaaaaaaaaaaaaaaaaaaaa"
	if _, got := invoke(profile.DeviceKeyId, target); got != "not_found" {
		t.Fatalf("wrong machine was not rejected: %q", got)
	}
	target["machineId"] = machine
	target["runId"] = "run_some_other_turn"
	if _, got := invoke(profile.DeviceKeyId, target); got != "failed_precondition" {
		t.Fatalf("unrelated failed run was not rejected: %q", got)
	}
	target["runId"] = failedID
	target["text"] = "arbitrary replacement"
	if _, got := invoke(profile.DeviceKeyId, target); got != "invalid_argument" {
		t.Fatalf("an arbitrary text field was not rejected: %q", got)
	}
	delete(target, "text")
	forged := kernel.AndroidCodingRetryRequest(machine, sessionID, failedID, "en")
	forged.Text = "a different message"
	data, err := protojson.Marshal(forged)
	if err != nil {
		t.Fatal(err)
	}
	if _, code, _ := core.InvokeUnaryJSON(svc+"DispatchMessage", data, 15*time.Second); code != "invalid_argument" {
		t.Fatalf("the machine accepted an arbitrary prompt as a retry: %q", code)
	}
	retried, code := invoke(profile.DeviceKeyId, target)
	run := retried.GetRun()
	if code != "" || retried.GetQueuedOffline() || retried.GetSteeredActiveRun() ||
		run.GetRunId() == "" || run.GetRunId() == failedID || run.GetSessionId() != sessionID ||
		run.GetPrompt() != "Continue the interrupted task." || len(run.GetAttachments()) != 0 ||
		run.GetModelSelection().GetModel() != "scripted-fast" ||
		run.GetRuntimeMode() != identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED {
		t.Fatalf("retry did not send one fixed continuation in the original session and permissions: %v (%s)", retried, code)
	}
	if repeated, code := invoke(profile.DeviceKeyId, target); code != "" || repeated.GetRun().GetRunId() != run.GetRunId() {
		t.Fatalf("retrying the same failed run did not return the original receipt: %v (%s)", repeated, code)
	}
}
