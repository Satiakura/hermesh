package kernel

import (
	"context"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/runtime"
	"github.com/hermeshai/hermesh/internal/runtime/scripted"
)

func TestAndroidCodingRecoveryQuotaUsesOnlyTheReviewedAlternative(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	defer cancel()
	eng, owner, _ := openLivenessTestEngine(t, Config{
		Drivers: map[string]runtime.Driver{"scripted": scripted.NewDriver()}, IncludeScripted: true,
	})
	defer eng.Close()
	const alternative = "fixture-alternative"
	if _, err := eng.UpsertProviderInstance(ctx, owner, &sessionv1.ProviderInstanceConfig{
		InstanceId: alternative, Driver: "scripted", Enabled: true,
	}); err != nil {
		t.Fatal(err)
	}
	ref, err := eng.st.PutBlob("do-not-replay-fixture.txt", "text/plain", []byte("prior attachment bytes"))
	if err != nil {
		t.Fatal(err)
	}
	started, err := eng.StartSession(ctx, owner, &sessionv1.StartSessionRequest{
		ProjectId: "repo", RuntimeMode: identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
		ModelSelection: &sessionv1.ModelSelection{InstanceId: "scripted", Model: "scripted-fast"},
		InitialPrompt:  "fail quota|Individual quota reached. Resets in 97h29m39s.",
		Attachments:    []*sessionv1.AttachmentRef{ref},
	})
	if err != nil {
		t.Fatal(err)
	}
	failed := waitForSessionStatus(t, eng, owner, started.GetSession().GetSessionId(), sessionv1.SessionStatus_SESSION_STATUS_IDLE, sessionv1.SessionStatus_SESSION_STATUS_CRASHED)
	const quota = sessionv1.FailureKind_FAILURE_KIND_QUOTA
	if failed.GetSession().GetProgress().GetLastFailure().GetKind() != quota {
		t.Fatalf("expected quota failure: %v", failed.GetSession().GetProgress().GetLastFailure())
	}
	req := &sessionv1.RecoverCodingTurnRequest{
		MachineId: failed.GetSession().GetMachineId(), SessionId: failed.GetSession().GetSessionId(),
		FailedRunId: started.GetInitialRun().GetRunId(), Locale: "zh-CN", ExpectedFailureKind: quota,
		ModelSelection: &sessionv1.ModelSelection{InstanceId: alternative, Model: "scripted-pro"},
	}
	expectError := func(principal *Principal, change func(req *sessionv1.RecoverCodingTurnRequest), want connect.Code) {
		t.Helper()
		bad := proto.Clone(req).(*sessionv1.RecoverCodingTurnRequest)
		change(bad)
		if result, err := eng.RecoverCodingTurn(ctx, principal, bad); result != nil || connect.CodeOf(err) != want {
			t.Fatalf("recovery: result=%v err=%v, want %v", result, err, want)
		}
	}
	expectError(GrantPrincipal(&identityv1.Grant{ClientId: "other"}), func(*sessionv1.RecoverCodingTurnRequest) {}, connect.CodePermissionDenied)
	expectError(owner, func(req *sessionv1.RecoverCodingTurnRequest) {
		req.ExpectedFailureKind = sessionv1.FailureKind_FAILURE_KIND_MODEL_UNAVAILABLE
	}, connect.CodeFailedPrecondition)
	expectError(owner, func(req *sessionv1.RecoverCodingTurnRequest) {
		req.ModelSelection.InstanceId = "scripted" // switching models cannot fix an instance's quota
	}, connect.CodeFailedPrecondition)
	expectError(owner, func(req *sessionv1.RecoverCodingTurnRequest) {
		req.ModelSelection.Model = "not-in-host-catalog"
	}, connect.CodeFailedPrecondition)
	generic := AndroidCodingRetryRequest(req.GetMachineId(), req.GetSessionId(), req.GetFailedRunId(), req.GetLocale())
	generic.CommandId = androidRecoveryPrefix + req.GetSessionId() + "/" + req.GetFailedRunId()
	if _, err := eng.DispatchMessage(ctx, owner, generic); connect.CodeOf(err) != connect.CodeInvalidArgument {
		t.Fatalf("ordinary dispatch used reserved recovery id: %v", err)
	}

	accepted, err := eng.RecoverCodingTurn(ctx, owner, req)
	run := accepted.GetRun()
	if err != nil || run.GetPrompt() != "继续中断的任务。" || run.GetRecoveryOfRunId() != req.GetFailedRunId() ||
		run.GetRuntimeMode() != identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED ||
		len(run.GetAttachments()) != 0 || len(run.GetQuotes()) != 0 || !proto.Equal(run.GetModelSelection(), req.GetModelSelection()) {
		t.Fatalf("wrong recovery receipt: %v %v", accepted, err)
	}
	ended := waitForSessionStatus(t, eng, owner, req.GetSessionId(), sessionv1.SessionStatus_SESSION_STATUS_IDLE)
	if len(ended.GetRuns()) != 2 {
		t.Fatalf("recovery did not add only one run: %v", ended.GetRuns())
	}
	finished, err := eng.st.Run(run.GetRunId())
	if err != nil || finished.GetStatus() != sessionv1.RunStatus_RUN_STATUS_COMPLETED ||
		!strings.Contains(finished.GetHandoffSummary(), "<context_handoff>") ||
		strings.Contains(finished.GetHandoffSummary(), ref.GetName()) ||
		strings.Contains(finished.GetHandoffSummary(), ref.GetBlobSha256()) {
		t.Fatalf("guarded handoff did not preserve text context without the earlier attachment: %v %v", finished, err)
	}
	if repeated, err := eng.RecoverCodingTurn(ctx, owner, req); err != nil || !proto.Equal(repeated, accepted) {
		t.Fatalf("retransmission did not return the original receipt: %v %v", repeated, err)
	}
	expectError(owner, func(req *sessionv1.RecoverCodingTurnRequest) {
		req.ModelSelection.Model = "scripted-fast"
	}, connect.CodeFailedPrecondition)
}
