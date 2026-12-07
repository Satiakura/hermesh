package kernel

import (
	"errors"
	"strings"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel/policy"
)

const androidRetryPrefix = "android-coding-retry/"
const androidRetryEnglish = "Continue the interrupted task."
const androidRetryChinese = "继续中断的任务。"

// AndroidCodingRetryAbility identifies machines that check and replay a
// scoped continuation under the machine's session lock.
const AndroidCodingRetryAbility = "session_coding_retry"

// AndroidCodingRetryRequest builds the same fixed message for every attempt;
// the command is tied to the session and failed run, never supplied by the UI.
func AndroidCodingRetryRequest(machine, session, run, locale string) *sessionv1.DispatchMessageRequest {
	text := androidRetryEnglish
	if locale == "zh-CN" {
		text = androidRetryChinese
	}
	return &sessionv1.DispatchMessageRequest{
		CommandId: androidRetryPrefix + session + "/" + run, MachineId: machine, SessionId: session,
		Text: text, Locale: locale, Intent: sessionv1.DispatchIntent_DISPATCH_INTENT_QUEUE,
	}
}

// androidCodingRetryTarget checks that the requested run is the latest failed
// human owner turn with known provider context and no broader current modes.
func androidCodingRetryTarget(sess *sessionv1.Session, runs []*sessionv1.Run,
	actor *sessionv1.Actor, runID string, effective identityv1.RuntimeMode) error {
	reject := func() error {
		return connect.NewError(connect.CodeFailedPrecondition, errors.New("the original failed coding turn is no longer available to retry"))
	}
	if sess == nil || isHerConversation(sess) || sess.GetOfflineQueued() || sess.GetQueueHeld() ||
		sess.GetQueuedRunCount() > 0 || sess.GetActiveRunId() != "" || sess.GetPendingRequestId() != "" ||
		(sess.Status != sessionv1.SessionStatus_SESSION_STATUS_IDLE && sess.Status != sessionv1.SessionStatus_SESSION_STATUS_CRASHED) {
		return reject()
	}
	var last *sessionv1.Run
	for _, run := range runs {
		if run.GetOrdinal() > 0 && run.GetStatus() != sessionv1.RunStatus_RUN_STATUS_ROLLED_BACK &&
			(last == nil || run.Ordinal >= last.Ordinal) {
			last = run
		}
	}
	if runID == "" || last.GetRunId() != runID || last.GetSessionId() != sess.SessionId ||
		last.GetStatus() != sessionv1.RunStatus_RUN_STATUS_FAILED || last.GetProviderSessionId() == "" ||
		actor.GetKind() != sessionv1.ActorKind_ACTOR_KIND_OWNER || last.GetAuthor().GetKind() != actor.GetKind() ||
		actor.GetId() == "" || last.GetAuthor().GetId() != actor.GetId() ||
		sess.GetModelSelection().GetInstanceId() == "" || !SelectionsEqual(sess.ModelSelection, last.ModelSelection) ||
		policy.Rank(effective) == 0 || policy.Rank(last.GetRuntimeMode()) == 0 ||
		policy.Rank(effective) > policy.Rank(last.GetRuntimeMode()) ||
		(last.GetInteractionMode() == sessionv1.InteractionMode_INTERACTION_MODE_PLAN &&
			sess.GetInteractionMode() != sessionv1.InteractionMode_INTERACTION_MODE_PLAN) {
		return reject()
	}
	if _, shell := ParseShellShortcut(last.Author, last.Prompt); shell {
		return reject()
	}
	failure := last.GetFailure()
	if (!failure.GetRetryable() && failure.GetKind() != sessionv1.FailureKind_FAILURE_KIND_TIMEOUT) ||
		failure.GetKind() != sess.GetProgress().GetLastFailure().GetKind() {
		return reject()
	}
	switch failure.GetKind() {
	case sessionv1.FailureKind_FAILURE_KIND_NETWORK, sessionv1.FailureKind_FAILURE_KIND_PROVIDER_ERROR,
		sessionv1.FailureKind_FAILURE_KIND_RATE_LIMIT, sessionv1.FailureKind_FAILURE_KIND_TIMEOUT,
		sessionv1.FailureKind_FAILURE_KIND_STALLED, sessionv1.FailureKind_FAILURE_KIND_AGENT_CRASHED:
		return nil
	default:
		return reject()
	}
}

func androidRetryRun(req *sessionv1.DispatchMessageRequest, principal *Principal) (string, error) {
	if !strings.HasPrefix(req.CommandId, androidRetryPrefix) {
		return "", nil
	}
	prefix := androidRetryPrefix + req.SessionId + "/"
	run := strings.TrimPrefix(req.CommandId, prefix)
	if principal.Actor.GetKind() != sessionv1.ActorKind_ACTOR_KIND_OWNER ||
		!strings.HasPrefix(req.CommandId, prefix) || !strings.HasPrefix(run, "run_") || strings.Contains(run, "/") ||
		(req.Locale != "en" && req.Locale != "zh-CN") ||
		!proto.Equal(req, AndroidCodingRetryRequest(req.MachineId, req.SessionId, run, req.Locale)) {
		return "", connect.NewError(connect.CodeInvalidArgument, errors.New("invalid coding turn retry"))
	}
	return run, nil
}
