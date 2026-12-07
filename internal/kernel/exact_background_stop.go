package kernel

import (
	"bytes"
	"context"
	"crypto/sha256"
	"errors"
	"strings"
	"time"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/wrapperspb"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel/store"
	"github.com/hermeshai/hermesh/internal/runtime"
)

const exactBackgroundStopMethod = "StopExactBackgroundTask"

const (
	exactBackgroundPending byte = iota + 1
	exactBackgroundRejected
	exactBackgroundAcknowledged
)

// CheckStopBackgroundTask resolves the exact live provider without touching
// the task. Its response supplies the provider binding required by Stop.
func (e *Engine) CheckStopBackgroundTask(ctx context.Context, p *Principal,
	target *sessionv1.ExactBackgroundTaskTarget,
) (*sessionv1.ExactBackgroundTaskTarget, error) {
	if err := e.authorizeExactBackgroundTask(p, target, false); err != nil {
		return nil, err
	}
	defer e.lockSession(target.GetSessionId())()
	bound, err := e.readExactBackgroundTask(ctx, target, nil)
	if err != nil {
		return nil, err
	}
	if _, err := e.exactBackgroundController(bound); err != nil {
		return nil, err
	}
	return bound, nil
}

// StopExactBackgroundTask only invokes a provider interface that promises a
// single-task stop. The task row changes through ordinary provider events.
func (e *Engine) StopExactBackgroundTask(ctx context.Context, p *Principal,
	req *sessionv1.StopExactBackgroundTaskRequest,
) (*sessionv1.StopExactBackgroundTaskResponse, error) {
	target := req.GetTarget()
	if err := e.authorizeExactBackgroundTask(p, target, true); err != nil {
		return nil, err
	}
	if !androidMessageRewindCommand.MatchString(req.GetCommandId()) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("a background task stop command id is required"))
	}
	wire, err := (proto.MarshalOptions{Deterministic: true}).Marshal(target)
	if err != nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid exact task binding"))
	}
	hash := sha256.New()
	hash.Write([]byte(p.Actor.GetId()))
	hash.Write([]byte{0})
	hash.Write(wire)
	digest := hash.Sum(nil)
	response := &sessionv1.StopExactBackgroundTaskResponse{
		Target: proto.Clone(target).(*sessionv1.ExactBackgroundTaskTarget), StopRequested: true,
	}
	defer e.lockCommand(req.GetCommandId())()
	defer e.lockSession(target.GetSessionId())()
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	var receipt wrapperspb.BytesValue
	if found, err := e.st.GetReceipt(req.GetCommandId(), exactBackgroundStopMethod, &receipt); err != nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, err)
	} else if found {
		if len(receipt.Value) != 1+len(digest) || !bytes.Equal(receipt.Value[1:], digest) {
			return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("this command id is bound to another task stop"))
		}
		switch receipt.Value[0] {
		case exactBackgroundAcknowledged:
			return response, nil
		case exactBackgroundRejected:
			return nil, exactBackgroundTaskChanged()
		default:
			return nil, exactBackgroundUnconfirmed()
		}
	}
	bound, err := e.readExactBackgroundTask(ctx, target, nil)
	if err != nil {
		return nil, err
	}
	handle, err := e.exactBackgroundController(bound)
	if err != nil {
		return nil, err
	}
	record := func(tx *store.Tx, state byte) error {
		return tx.PutReceipt(req.GetCommandId(), exactBackgroundStopMethod, wrapperspb.Bytes(append([]byte{state}, digest...)))
	}
	// The claim is durable before sending. A lost process or response
	// cannot replay a control write whose delivery is unknown.
	if _, err := e.readExactBackgroundTask(ctx, bound, func(tx *store.Tx) error {
		return record(tx, exactBackgroundPending)
	}); err != nil {
		return nil, err
	}
	if again, err := e.exactBackgroundController(bound); err != nil || again.lease != handle.lease || again.nativeItem != handle.nativeItem {
		return nil, exactBackgroundTaskChanged()
	}
	call, cancel := context.WithTimeout(ctx, 6*time.Second)
	defer cancel()
	acknowledged, err := handle.controller.StopExactBackgroundTask(call, target.GetTaskId(), handle.nativeItem)
	if err != nil {
		return nil, exactBackgroundUnconfirmed()
	}
	state := exactBackgroundRejected
	if acknowledged {
		state = exactBackgroundAcknowledged
	}
	if _, err := e.st.Mutate(func(tx *store.Tx) error { return record(tx, state) }); err != nil {
		return nil, exactBackgroundUnconfirmed()
	}
	if !acknowledged {
		return nil, exactBackgroundTaskChanged()
	}
	return response, nil
}

func (e *Engine) authorizeExactBackgroundTask(p *Principal, target *sessionv1.ExactBackgroundTaskTarget, stopping bool) error {
	if p == nil || p.Actor.GetId() == "" {
		return connect.NewError(connect.CodeUnauthenticated, errors.New("a trusted owner is required"))
	}
	if p.Actor.GetKind() != sessionv1.ActorKind_ACTOR_KIND_OWNER {
		return connect.NewError(connect.CodePermissionDenied, errors.New("only a trusted owner can stop this background task"))
	}
	if !exactBackgroundID(target.GetMachineId(), 128, false) || !exactBackgroundID(target.GetSessionId(), 128, false) ||
		!exactBackgroundID(target.GetTaskId(), 128, false) || !exactBackgroundID(target.GetRunId(), 128, false) ||
		!exactBackgroundID(target.GetItemId(), 320, true) || target.GetStartedAt() == nil || !target.GetStartedAt().IsValid() ||
		(stopping && !exactBackgroundID(target.GetProviderSessionId(), 128, false)) ||
		(!stopping && target.GetProviderSessionId() != "") {
		return connect.NewError(connect.CodeInvalidArgument, errors.New("the exact background task is required"))
	}
	if target.GetMachineId() != e.currentMachineID() {
		return connect.NewError(connect.CodeNotFound, errors.New("the selected session is not on this machine"))
	}
	return nil
}

func exactBackgroundID(value string, max int, item bool) bool {
	return value != "" && len(value) <= max && !strings.ContainsFunc(value, func(r rune) bool {
		return !(r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || r == '-' || r == '_' || item && r == ':')
	})
}

func (e *Engine) readExactBackgroundTask(ctx context.Context, target *sessionv1.ExactBackgroundTaskTarget,
	record func(*store.Tx) error,
) (*sessionv1.ExactBackgroundTaskTarget, error) {
	bound := proto.Clone(target).(*sessionv1.ExactBackgroundTaskTarget)
	_, err := e.st.Mutate(func(tx *store.Tx) error {
		if err := ctx.Err(); err != nil {
			return err
		}
		sess, err := tx.GetSession(target.GetSessionId())
		if err != nil {
			return err
		}
		switch sess.GetStatus() {
		case sessionv1.SessionStatus_SESSION_STATUS_IDLE, sessionv1.SessionStatus_SESSION_STATUS_RUNNING,
			sessionv1.SessionStatus_SESSION_STATUS_WAITING_INPUT:
		default:
			return exactBackgroundTaskChanged()
		}
		if sess.GetMachineId() != target.GetMachineId() || sess.GetMachineId() != e.currentMachineID() ||
			sess.GetOfflineQueued() || isHerConversation(sess) || sess.GetActiveProviderSessionId() == "" ||
			(e.cfg.IsPaused != nil && e.cfg.IsPaused()) {
			return exactBackgroundTaskChanged()
		}
		task, err := tx.GetBackgroundTask(target.GetSessionId(), target.GetTaskId())
		if err != nil {
			return err
		}
		if task.GetSessionId() != target.GetSessionId() || task.GetTaskId() != target.GetTaskId() ||
			task.GetRunId() != target.GetRunId() || task.GetItemId() != target.GetItemId() ||
			!proto.Equal(task.GetStartedAt(), target.GetStartedAt()) ||
			task.GetStatus() != sessionv1.BackgroundTaskStatus_BACKGROUND_TASK_STATUS_RUNNING ||
			task.GetStopScope() != sessionv1.BackgroundTaskStopScope_BACKGROUND_TASK_STOP_SCOPE_SINGLE {
			return exactBackgroundTaskChanged()
		}
		run, err := tx.GetRun(target.GetRunId())
		if err != nil {
			return err
		}
		item, err := tx.GetTurnItem(target.GetSessionId(), target.GetItemId())
		if err != nil {
			return err
		}
		if run.GetSessionId() != target.GetSessionId() || run.GetRunId() != target.GetRunId() || run.GetOrdinal() == 0 ||
			run.GetProviderSessionId() != sess.GetActiveProviderSessionId() ||
			(target.GetProviderSessionId() != "" && target.GetProviderSessionId() != run.GetProviderSessionId()) ||
			item.GetSessionId() != target.GetSessionId() || item.GetRunId() != target.GetRunId() ||
			item.GetItemId() != target.GetItemId() || item.GetStatus() != "running" ||
			(item.GetKind() != sessionv1.TurnItemKind_TURN_ITEM_KIND_TOOL_CALL &&
				item.GetKind() != sessionv1.TurnItemKind_TURN_ITEM_KIND_COMMAND_EXECUTION) {
			return exactBackgroundTaskChanged()
		}
		bound.ProviderSessionId = run.GetProviderSessionId()
		if record != nil {
			return record(tx)
		}
		return nil
	})
	if errors.Is(err, store.ErrNotFound) {
		return nil, exactBackgroundTaskChanged()
	}
	return bound, err
}

type exactBackgroundHandle struct {
	lease      *runtime.LeaseEntry
	controller runtime.ExactBackgroundController
	nativeItem string
}

func (e *Engine) exactBackgroundController(target *sessionv1.ExactBackgroundTaskTarget) (*exactBackgroundHandle, error) {
	id := target.GetProviderSessionId()
	lease := e.sup.Get(id)
	pump := e.getLeasePump(id)
	if lease == nil || lease.SessionID != target.GetSessionId() || pump == nil || pump.lease != lease || !lease.Session.Alive() {
		return nil, exactBackgroundTaskChanged()
	}
	controller, ok := lease.Session.(runtime.ExactBackgroundController)
	if !ok {
		return nil, connect.NewError(connect.CodeUnimplemented, errors.New("this provider cannot safely stop one exact task"))
	}
	var nativeItem string
	pump.mu.Lock()
	for raw, scoped := range pump.itemScopes {
		if scoped != target.GetItemId() {
			continue
		}
		if nativeItem != "" {
			nativeItem = ""
			break
		}
		nativeItem = raw
	}
	pump.mu.Unlock()
	if nativeItem == "" || !controller.CanStopExactBackgroundTask(target.GetTaskId(), nativeItem) {
		return nil, exactBackgroundTaskChanged()
	}
	return &exactBackgroundHandle{lease, controller, nativeItem}, nil
}

func exactBackgroundTaskChanged() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected background task can no longer be stopped individually"))
}

func exactBackgroundUnconfirmed() error {
	return connect.NewError(connect.CodeUnavailable, errors.New("the provider did not confirm the exact stop; refresh the task before trying again"))
}
