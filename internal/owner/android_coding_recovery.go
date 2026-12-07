package owner

import (
	"context"
	"errors"
	"strings"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

func ValidAndroidCodingRecoveryRequest(req *sessionv1.RecoverCodingTurnRequest) bool {
	selection := req.GetModelSelection()
	if !screenID(req.GetMachineId(), 'm') || !mobileConversationID(req.GetSessionId(), 128) ||
		!mobileConversationID(req.GetFailedRunId(), 128) || !strings.HasPrefix(req.GetFailedRunId(), "run_") ||
		len(req.GetFailedRunId()) <= len("run_") || (req.GetLocale() != "en" && req.GetLocale() != "zh-CN") ||
		!validAndroidRecoveryChoice(selection.GetInstanceId(), 128) || !validAndroidRecoveryChoice(selection.GetModel(), 256) ||
		selection.GetInstanceId() == "her" || len(selection.GetOptions()) != 0 {
		return false
	}
	switch req.GetExpectedFailureKind() {
	case sessionv1.FailureKind_FAILURE_KIND_NETWORK, sessionv1.FailureKind_FAILURE_KIND_RATE_LIMIT,
		sessionv1.FailureKind_FAILURE_KIND_PROVIDER_ERROR, sessionv1.FailureKind_FAILURE_KIND_TIMEOUT,
		sessionv1.FailureKind_FAILURE_KIND_STALLED, sessionv1.FailureKind_FAILURE_KIND_MODEL_UNAVAILABLE,
		sessionv1.FailureKind_FAILURE_KIND_CONTEXT_OVERFLOW, sessionv1.FailureKind_FAILURE_KIND_QUOTA:
		return true
	default:
		return false
	}
}

func validAndroidRecoveryChoice(value string, limit int) bool {
	return value != "" && len(value) <= limit && utf8.ValidString(value) && !strings.ContainsFunc(value, func(c rune) bool {
		return unicode.IsControl(c) || unicode.IsSpace(c) || unicode.Is(unicode.Cf, c)
	})
}

// RecoverAndroidCodingTurn sends only the reviewed failure and one explicit
// model choice to their exact live host. The host checks freshness and owns
// the continuation and idempotency; nothing enters the owner's outbox.
func (d *Device) RecoverAndroidCodingTurn(ctx context.Context, owner, device string,
	req *sessionv1.RecoverCodingTurnRequest) (*sessionv1.DispatchMessageResponse, error) {
	if !ValidAndroidCodingRecoveryRequest(req) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the exact failed turn and a recovery model are required"))
	}
	_, machine, current, err := d.mobileActiveTurn(ctx, owner, device, req.GetMachineId(), req.GetSessionId(), req.GetFailedRunId())
	if err != nil {
		return nil, err
	}
	reply, err := machine.ActiveTurn.RecoverCodingTurn(ctx, req)
	if err != nil {
		return nil, err
	}
	if err := current(); err != nil {
		return nil, err
	}
	session, run := reply.GetSession(), reply.GetRun()
	selection := req.GetModelSelection()
	if session.GetMachineId() != req.GetMachineId() || session.GetSessionId() != req.GetSessionId() ||
		session.GetOfflineQueued() || reply.GetQueuedOffline() || reply.GetSteeredActiveRun() ||
		run.GetSessionId() != req.GetSessionId() || !mobileConversationID(run.GetRunId(), 128) ||
		!strings.HasPrefix(run.GetRunId(), "run_") || len(run.GetRunId()) <= len("run_") ||
		run.GetRunId() == req.GetFailedRunId() || run.GetRecoveryOfRunId() != req.GetFailedRunId() ||
		run.GetModelSelection().GetInstanceId() != selection.GetInstanceId() ||
		run.GetModelSelection().GetModel() != selection.GetModel() {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("the selected execution machine did not confirm recovery"))
	}
	// A replay can return the original receipt. Watch updates the current
	// state independently; do not replace a newer cached session with it.
	return reply, nil
}
