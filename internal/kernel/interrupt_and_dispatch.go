package kernel

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"os"
	"strings"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
	"google.golang.org/protobuf/types/known/wrapperspb"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel/policy"
	"github.com/hermeshai/hermesh/internal/kernel/store"
)

const interruptAndDispatchMethod = "InterruptAndDispatch"
const interruptAndDispatchReason = "interrupted by owner to send the next message"

// CheckInterruptAndDispatch reports whether the exact active turn would accept
// this operation. Apply repeats all checks under the session lock.
func (e *Engine) CheckInterruptAndDispatch(ctx context.Context, p *Principal, target *sessionv1.InterruptAndDispatchTarget) error {
	if err := e.authorizeInterruptAndDispatch(p, target); err != nil {
		return err
	}
	defer e.lockSession(target.GetSessionId())()
	if err := ctx.Err(); err != nil {
		return err
	}
	_, err := e.interruptAndDispatchActive(p, target)
	return err
}

// InterruptAndDispatch puts one ordinary prompt first in the machine queue,
// then cancels only the reviewed run. It never sends to a provider lease
// directly, starts an idle turn, widens its settings or defers delivery offline.
func (e *Engine) InterruptAndDispatch(ctx context.Context, p *Principal,
	req *sessionv1.InterruptAndDispatchRequest,
) (*sessionv1.InterruptAndDispatchResponse, error) {
	target := req.GetTarget()
	if err := e.authorizeInterruptAndDispatch(p, target); err != nil {
		return nil, err
	}
	_, shell := ParseShellShortcut(p.Actor, req.GetText())
	if !androidMessageRewindCommand.MatchString(req.GetCommandId()) || shell || len(req.GetText()) > 128<<10 ||
		!utf8.ValidString(req.GetText()) || strings.ContainsRune(req.GetText(), 0) ||
		len(req.GetLocale()) > 64 || !utf8.ValidString(req.GetLocale()) ||
		strings.ContainsFunc(req.GetLocale(), unicode.IsControl) ||
		len(req.GetAttachments()) > 10 || len(req.GetQuotes()) > quotesMax || proto.Size(req) > 256<<10 {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("an ordinary coding message and command id are required"))
	}
	wire, err := (proto.MarshalOptions{Deterministic: true}).Marshal(req)
	if err != nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid coding message"))
	}
	digest := sha256.New()
	digest.Write([]byte(p.Actor.GetId()))
	digest.Write([]byte{0})
	digest.Write(wire)
	proof := digest.Sum(nil)

	defer e.lockCommand(req.GetCommandId())()
	defer e.lockSession(target.GetSessionId())()
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	var cached wrapperspb.BytesValue
	if ok, err := e.st.GetReceipt(req.GetCommandId(), interruptAndDispatchMethod, &cached); err != nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, err)
	} else if ok {
		if len(cached.Value) <= len(proof) || !bytes.Equal(cached.Value[:len(proof)], proof) {
			return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("this command id is bound to a different interrupt and send"))
		}
		var res sessionv1.InterruptAndDispatchResponse
		return &res, proto.Unmarshal(cached.Value[len(proof):], &res)
	}
	active, err := e.interruptAndDispatchActive(p, target)
	if err != nil {
		return nil, err
	}
	quotes, err := e.checkQuotes(target.GetSessionId(), req.GetQuotes())
	if err != nil {
		return nil, err
	}
	if strings.TrimSpace(req.GetText()) == "" && len(req.GetAttachments()) == 0 && !hasMark(quotes) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("message text or attachment is required"))
	}
	if err := e.checkInterruptAndDispatchAttachments(req.GetAttachments()); err != nil {
		return nil, err
	}
	var res *sessionv1.InterruptAndDispatchResponse
	events, err := e.st.Mutate(func(tx *store.Tx) error {
		if err := ctx.Err(); err != nil {
			return err
		}
		sess, err := tx.GetSession(target.GetSessionId())
		if err != nil {
			return err
		}
		run, err := tx.GetRun(target.GetRunId())
		if err != nil {
			return err
		}
		if !e.interruptAndDispatchScope(p, target, sess, run) ||
			run.GetOrdinal() != active.ordinal || run.GetProviderSessionId() != active.provider ||
			active.pump.getActive() != active.turn || active.pump.isAwaitingWakeup(run.GetRunId()) ||
			!rewindRunContextLive(active.done) {
			return interruptAndDispatchChanged()
		}
		awaited, daemon, err := tx.RefreshSessionBackgroundCounts(sess)
		if err != nil {
			return err
		}
		if awaited != 0 || daemon != 0 {
			return interruptAndDispatchChanged()
		}
		queued, err := tx.QueuedRuns(sess.GetSessionId())
		if err != nil {
			return err
		}
		order := 1000.0
		if len(queued) != 0 {
			order = queued[0].GetQueueOrder() - 1000.0
		}
		replacement := &sessionv1.Run{
			RunId: newID("run"), SessionId: sess.GetSessionId(), Status: sessionv1.RunStatus_RUN_STATUS_QUEUED,
			QueueOrder: order, Author: proto.Clone(p.Actor).(*sessionv1.Actor), Prompt: req.GetText(),
			Attachments: req.GetAttachments(), Quotes: quotes, ModelSelection: proto.Clone(run.GetModelSelection()).(*sessionv1.ModelSelection),
			RuntimeMode: run.GetRuntimeMode(), InteractionMode: run.GetInteractionMode(),
			Intent: sessionv1.DispatchIntent_DISPATCH_INTENT_QUEUE, CreatedAt: timestamppb.Now(),
		}
		if err := tx.PutRun(replacement); err != nil {
			return err
		}
		if err := tx.SetRunGrantCeiling(replacement.GetRunId(), p.GrantCeiling); err != nil {
			return err
		}
		sess.QueuedRunCount = uint32(len(queued) + 1)
		if err := putSessionSynced(tx, sess); err != nil {
			return err
		}
		if err := tx.AppendEvent(&sessionv1.SessionEvent{
			SessionId: sess.GetSessionId(), Type: "run.queued", Session: sess, Run: replacement,
		}); err != nil {
			return err
		}
		res = &sessionv1.InterruptAndDispatchResponse{
			Target: proto.Clone(target).(*sessionv1.InterruptAndDispatchTarget), Session: sess, Run: replacement,
		}
		payload, err := proto.Marshal(res)
		if err != nil {
			return err
		}
		return tx.PutReceipt(req.GetCommandId(), interruptAndDispatchMethod, wrapperspb.Bytes(append(proof, payload...)))
	})
	if err != nil {
		return nil, err
	}
	e.mu.Lock()
	if e.runDoneChs[target.GetRunId()] == active.done {
		e.runInterruptedBy[target.GetRunId()] = interruptAndDispatchReason
	}
	e.mu.Unlock()
	// The normal cancellation path owns provider cleanup and starts the first
	// pending run. A lease-wide interrupt after unlocking could hit that run.
	active.cancel()
	e.publish(events, nil)
	return res, nil
}

func (e *Engine) authorizeInterruptAndDispatch(p *Principal, target *sessionv1.InterruptAndDispatchTarget) error {
	if p == nil || p.Actor.GetId() == "" {
		return connect.NewError(connect.CodeUnauthenticated, errors.New("a trusted owner is required"))
	}
	if p.Actor.GetKind() != sessionv1.ActorKind_ACTOR_KIND_OWNER {
		return connect.NewError(connect.CodePermissionDenied, errors.New("only a trusted owner can interrupt and send"))
	}
	if target.GetMachineId() == "" || target.GetSessionId() == "" || target.GetRunId() == "" {
		return connect.NewError(connect.CodeInvalidArgument, errors.New("the exact machine, coding session, and active run are required"))
	}
	if target.GetMachineId() != e.currentMachineID() {
		return connect.NewError(connect.CodeNotFound, errors.New("the selected session is not on this machine"))
	}
	return nil
}

type interruptAndDispatchTurn struct {
	ordinal  uint32
	provider string
	pump     *leasePump
	turn     *activeTurnHandle
	cancel   context.CancelFunc
	done     <-chan struct{}
}

func (e *Engine) interruptAndDispatchActive(p *Principal, target *sessionv1.InterruptAndDispatchTarget) (*interruptAndDispatchTurn, error) {
	sess, err := e.st.Session(target.GetSessionId())
	if errors.Is(err, store.ErrNotFound) {
		return nil, connect.NewError(connect.CodeNotFound, errors.New("the selected coding session no longer exists"))
	}
	if err != nil {
		return nil, err
	}
	if sess.GetActiveRunId() != target.GetRunId() {
		return nil, interruptAndDispatchChanged()
	}
	run, err := e.st.Run(target.GetRunId())
	if err != nil {
		return nil, err
	}
	if !e.interruptAndDispatchScope(p, target, sess, run) {
		return nil, interruptAndDispatchChanged()
	}
	cfg, driver, err := e.resolveInstanceConfig(p, sess.GetProjectId(), run.GetModelSelection().GetInstanceId())
	if err != nil {
		return nil, err
	}
	capabilities := driver.Capabilities(cfg.GetAcpFlavor())
	if capabilities == nil || capabilities.GetMidTurnSteer() {
		return nil, interruptAndDispatchChanged()
	}
	if err := e.projectAllowsInstance(sess.GetProjectId(), cfg.GetInstanceId()); err != nil {
		return nil, err
	}
	provider := sess.GetActiveProviderSessionId()
	lease := e.sup.Get(provider)
	pump := e.getLeasePump(provider)
	if lease == nil || lease.SessionID != target.GetSessionId() || lease.DriverKind != cfg.GetDriver() || pump == nil || pump.lease != lease ||
		!SelectionsEqual(lease.Selection, run.GetModelSelection()) {
		return nil, interruptAndDispatchChanged()
	}
	turn := pump.getActive()
	if turn == nil || turn.runID != target.GetRunId() || !turn.sent.Load() || pump.isAwaitingWakeup(turn.runID) {
		return nil, interruptAndDispatchChanged()
	}
	e.mu.Lock()
	cancel, done := e.runCancels[turn.runID], e.runDoneChs[turn.runID]
	e.mu.Unlock()
	if cancel == nil || !rewindRunContextLive(done) {
		return nil, interruptAndDispatchChanged()
	}
	return &interruptAndDispatchTurn{run.GetOrdinal(), provider, pump, turn, cancel, done}, nil
}

func (e *Engine) interruptAndDispatchScope(p *Principal, target *sessionv1.InterruptAndDispatchTarget, sess *sessionv1.Session, run *sessionv1.Run) bool {
	mode := run.GetRuntimeMode()
	return sess.GetSessionId() == target.GetSessionId() && sess.GetMachineId() == target.GetMachineId() &&
		sess.GetMachineId() == e.currentMachineID() && sess.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_RUNNING &&
		sess.GetActiveRunId() == target.GetRunId() && sess.GetActiveProviderSessionId() != "" && !sess.GetQueueHeld() &&
		sess.GetCreatedBy() == "owner" && sess.GetActor().GetKind() == sessionv1.ActorKind_ACTOR_KIND_OWNER &&
		!sess.GetOfflineQueued() && !isHerConversation(sess) && sess.GetPendingRequestId() == "" &&
		sess.GetActiveBackgroundCount() == 0 && sess.GetActiveDaemonCount() == 0 &&
		mode != identityv1.RuntimeMode_RUNTIME_MODE_UNSPECIFIED && sess.GetEffectiveRuntimeMode() == mode &&
		policy.EffectiveMode(e.machineMax(), p.GrantCeiling, sess.GetRuntimeMode()) == mode &&
		(e.cfg.IsPaused == nil || !e.cfg.IsPaused()) && run.GetRunId() == target.GetRunId() &&
		run.GetSessionId() == sess.GetSessionId() && run.GetOrdinal() > 0 && run.GetOrdinal() == sess.GetProgress().GetTurnCount() &&
		run.GetStatus() == sessionv1.RunStatus_RUN_STATUS_RUNNING && run.GetAuthor().GetKind() == sessionv1.ActorKind_ACTOR_KIND_OWNER &&
		run.GetProviderSessionId() == sess.GetActiveProviderSessionId() &&
		run.GetModelSelection().GetInstanceId() != "" && SelectionsEqual(run.GetModelSelection(), sess.GetModelSelection()) &&
		run.GetInteractionMode() == sess.GetInteractionMode()
}

func interruptAndDispatchChanged() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected turn no longer supports interrupt and send"))
}

func (e *Engine) checkInterruptAndDispatchAttachments(refs []*sessionv1.AttachmentRef) error {
	left := int64(32 << 20)
	for _, ref := range refs {
		digest := ref.GetBlobSha256()
		raw, err := hex.DecodeString(digest)
		if err != nil || len(raw) != sha256.Size || strings.ToLower(digest) != digest ||
			ref.GetSizeBytes() > uint64(left) || len(ref.GetName()) > 255 ||
			strings.ContainsAny(ref.GetName(), `/\`) || strings.ContainsFunc(ref.GetName(), unicode.IsControl) ||
			len(ref.GetMimeType()) > 128 || strings.ContainsFunc(ref.GetMimeType(), unicode.IsControl) {
			return connect.NewError(connect.CodeInvalidArgument, errors.New("invalid coding message attachment"))
		}
		stat, err := os.Stat(e.st.BlobPath(digest))
		if err != nil || !stat.Mode().IsRegular() || stat.Size() != int64(ref.GetSizeBytes()) {
			return connect.NewError(connect.CodeFailedPrecondition, errors.New("an attachment is no longer on this machine"))
		}
		data, _, _, err := e.st.GetBlob(digest)
		if err != nil || len(data) != int(stat.Size()) || sha256.Sum256(data) != [sha256.Size]byte(raw) {
			return connect.NewError(connect.CodeFailedPrecondition, errors.New("an attachment no longer matches its uploaded content"))
		}
		left -= stat.Size()
	}
	return nil
}
