package kernel

import (
	"bytes"
	"context"
	"crypto/sha256"
	"errors"
	"regexp"
	"slices"
	"strings"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/wrapperspb"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel/policy"
	"github.com/hermeshai/hermesh/internal/kernel/store"
)

// AndroidCodingRecoveryAbility opts into the dedicated, live owner route.
const AndroidCodingRecoveryAbility = "session_coding_recovery"

const androidRecoveryPrefix = "android-coding-recover/"
const androidRecoveryMethod = "RecoverCodingTurn"

var androidRecoveryID = regexp.MustCompile(`^[A-Za-z0-9_-]{1,160}$`)

func (e *Engine) RecoverCodingTurn(ctx context.Context, p *Principal, req *sessionv1.RecoverCodingTurnRequest) (*sessionv1.DispatchMessageResponse, error) {
	if p == nil || p.Actor.GetId() == "" {
		return nil, connect.NewError(connect.CodeUnauthenticated, errors.New("a trusted owner is required"))
	}
	if p.Actor.GetKind() != sessionv1.ActorKind_ACTOR_KIND_OWNER {
		return nil, connect.NewError(connect.CodePermissionDenied, errors.New("only a trusted owner can continue the failed turn"))
	}
	sel := req.GetModelSelection()
	if !androidRecoveryID.MatchString(req.GetMachineId()) || !androidRecoveryID.MatchString(req.GetSessionId()) ||
		!androidRecoveryID.MatchString(req.GetFailedRunId()) || !strings.HasPrefix(req.GetFailedRunId(), "run_") ||
		(req.GetLocale() != "en" && req.GetLocale() != "zh-CN") ||
		!androidRecoveryID.MatchString(sel.GetInstanceId()) || sel.GetModel() == "" || len(sel.GetModel()) > 256 ||
		!utf8.ValidString(sel.GetModel()) || strings.ContainsFunc(sel.GetModel(), func(r rune) bool {
		return unicode.IsSpace(r) || unicode.IsControl(r) || unicode.Is(unicode.Cf, r)
	}) || len(sel.GetOptions()) != 0 || !androidRecoveryFailure(req.GetExpectedFailureKind()) ||
		len(req.ProtoReflect().GetUnknown()) != 0 || len(sel.ProtoReflect().GetUnknown()) != 0 {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("an exact failed turn and alternative coding model are required"))
	}
	if req.GetMachineId() != e.currentMachineID() {
		return nil, connect.NewError(connect.CodeNotFound, errors.New("the selected session is not on this machine"))
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	dispatch := AndroidCodingRetryRequest(req.GetMachineId(), req.GetSessionId(), req.GetFailedRunId(), req.GetLocale())
	dispatch.CommandId = androidRecoveryPrefix + req.GetSessionId() + "/" + req.GetFailedRunId()
	dispatch.ModelSelection = proto.Clone(sel).(*sessionv1.ModelSelection)
	return e.dispatchMessage(ctx, p, dispatch, req, nil)
}

func androidRecoveryFailure(kind sessionv1.FailureKind) bool {
	switch kind {
	case sessionv1.FailureKind_FAILURE_KIND_QUOTA, sessionv1.FailureKind_FAILURE_KIND_MODEL_UNAVAILABLE,
		sessionv1.FailureKind_FAILURE_KIND_CONTEXT_OVERFLOW, sessionv1.FailureKind_FAILURE_KIND_NETWORK,
		sessionv1.FailureKind_FAILURE_KIND_RATE_LIMIT, sessionv1.FailureKind_FAILURE_KIND_PROVIDER_ERROR,
		sessionv1.FailureKind_FAILURE_KIND_TIMEOUT, sessionv1.FailureKind_FAILURE_KIND_STALLED:
		return true
	default:
		return false
	}
}

func androidRecoveryChanged() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("the failed coding turn or selected model changed"))
}

func (e *Engine) androidRecoveryReceipt(p *Principal, request *sessionv1.RecoverCodingTurnRequest, command string) (
	*sessionv1.DispatchMessageResponse, func(*store.Tx, *sessionv1.DispatchMessageResponse) error, error,
) {
	wire, err := (proto.MarshalOptions{Deterministic: true}).Marshal(request)
	if err != nil {
		return nil, nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid coding recovery review"))
	}
	proof := sha256.Sum256(append(append([]byte(p.Actor.GetId()), 0), wire...))
	var cached wrapperspb.BytesValue
	if ok, err := e.st.GetReceipt(command, androidRecoveryMethod, &cached); err != nil {
		return nil, nil, connect.NewError(connect.CodeInvalidArgument, err)
	} else if ok {
		if len(cached.Value) <= len(proof) || !bytes.Equal(cached.Value[:len(proof)], proof[:]) {
			return nil, nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("that failed turn was already continued"))
		}
		var response sessionv1.DispatchMessageResponse
		err := proto.Unmarshal(cached.Value[len(proof):], &response)
		return &response, nil, err
	}
	return nil, func(tx *store.Tx, response *sessionv1.DispatchMessageResponse) error {
		payload, err := proto.Marshal(response)
		if err != nil {
			return err
		}
		return tx.PutReceipt(command, androidRecoveryMethod, wrapperspb.Bytes(append(proof[:], payload...)))
	}, nil
}

// prepareAndroidCodingRecovery runs under the same session lock as dispatch.
func (e *Engine) prepareAndroidCodingRecovery(ctx context.Context, p *Principal, sess *sessionv1.Session,
	req *sessionv1.RecoverCodingTurnRequest) (*sessionv1.ProviderInstanceConfig, error) {
	if sess.GetMachineId() != req.GetMachineId() {
		return nil, connect.NewError(connect.CodeNotFound, errors.New("the selected session is not on this machine"))
	}
	if isHerConversation(sess) || sess.GetOfflineQueued() || sess.GetQueueHeld() || sess.GetQueuedRunCount() != 0 ||
		sess.GetActiveRunId() != "" || sess.GetPendingRequestId() != "" ||
		sess.GetActiveBackgroundCount() != 0 || sess.GetActiveDaemonCount() != 0 ||
		(sess.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_IDLE && sess.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_CRASHED) {
		return nil, androidRecoveryChanged()
	}
	runs, err := e.st.Runs(sess.GetSessionId())
	if err != nil {
		return nil, err
	}
	var last *sessionv1.Run
	for _, run := range runs {
		if run.GetOrdinal() > last.GetOrdinal() && run.GetStatus() != sessionv1.RunStatus_RUN_STATUS_ROLLED_BACK {
			last = run
		}
	}
	old, next := last.GetModelSelection(), req.GetModelSelection()
	effective := policy.EffectiveMode(e.machineMax(), p.GrantCeiling, sess.GetRuntimeMode())
	if last.GetRunId() != req.GetFailedRunId() || last.GetSessionId() != sess.GetSessionId() ||
		last.GetStatus() != sessionv1.RunStatus_RUN_STATUS_FAILED ||
		last.GetAuthor().GetKind() != sessionv1.ActorKind_ACTOR_KIND_OWNER || last.GetAuthor().GetId() != p.Actor.GetId() ||
		last.GetFailure().GetKind() != req.GetExpectedFailureKind() ||
		!proto.Equal(last.GetFailure(), sess.GetProgress().GetLastFailure()) ||
		old.GetInstanceId() == "" || !SelectionsEqual(old, sess.GetModelSelection()) ||
		(old.GetInstanceId() == next.GetInstanceId() && (old.GetModel() == next.GetModel() ||
			req.GetExpectedFailureKind() == sessionv1.FailureKind_FAILURE_KIND_QUOTA)) ||
		policy.Rank(effective) == 0 || policy.Rank(last.GetRuntimeMode()) == 0 ||
		policy.Rank(effective) > policy.Rank(last.GetRuntimeMode()) ||
		sess.GetInteractionMode() != last.GetInteractionMode() {
		return nil, androidRecoveryChanged()
	}
	if _, shell := ParseShellShortcut(last.GetAuthor(), last.GetPrompt()); shell {
		return nil, androidRecoveryChanged()
	}
	cfg, _, err := e.resolveInstanceConfig(p, sess.GetProjectId(), next.GetInstanceId())
	if err != nil || cfg.GetDriver() == "her" {
		return nil, androidRecoveryChanged()
	}
	if err := e.projectAllowsInstance(sess.GetProjectId(), cfg.GetInstanceId()); err != nil {
		return nil, err
	}
	ws, err := e.st.Workspace(sess.GetProjectId())
	if err != nil {
		return nil, androidRecoveryChanged()
	}
	provider := e.cat.ResolveInstance(ctx, cfg, ws.Path, true)
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if !provider.GetEnabled() || !provider.GetInstalled() || !provider.GetAuthenticated() ||
		provider.GetCompatibility() == sessionv1.CompatibilityStatus_COMPATIBILITY_STATUS_UNSUPPORTED ||
		provider.GetCompatibility() == sessionv1.CompatibilityStatus_COMPATIBILITY_STATUS_BROKEN ||
		!slices.Contains(provider.GetCapabilities().GetSupportedRuntimeModes(), effective) ||
		!slices.ContainsFunc(provider.GetModels(), func(model *sessionv1.ModelCatalogEntry) bool {
			return model.GetSlug() == next.GetModel()
		}) {
		return nil, androidRecoveryChanged()
	}
	return cfg, nil
}

func (e *Engine) checkAndroidCodingRecoveryCommit(ctx context.Context, tx *store.Tx, before, session *sessionv1.Session,
	provider *sessionv1.ProviderInstanceConfig,
) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	if !proto.Equal(before, session) || (e.cfg.IsPaused != nil && e.cfg.IsPaused()) {
		return androidRecoveryChanged()
	}
	// Store.Mutate serializes provider and project writes too. Ensure that the
	// provider we probed has not been disabled or reconfigured before we commit.
	now, _, err := e.resolveInstanceConfig(nil, session.GetProjectId(), provider.GetInstanceId())
	if err != nil || !proto.Equal(now, provider) {
		return androidRecoveryChanged()
	}
	if err := e.projectAllowsInstance(session.GetProjectId(), provider.GetInstanceId()); err != nil {
		return err
	}
	queued, err := tx.QueuedRuns(session.GetSessionId())
	if err != nil {
		return err
	}
	awaited, daemon, err := tx.RefreshSessionBackgroundCounts(session)
	if err != nil {
		return err
	}
	if len(queued) != 0 || awaited != 0 || daemon != 0 {
		return androidRecoveryChanged()
	}
	return nil
}
