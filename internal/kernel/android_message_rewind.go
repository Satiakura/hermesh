package kernel

import (
	"context"
	"encoding/json"
	"errors"
	"regexp"
	"strings"
	"unicode/utf8"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/wrapperspb"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel/store"
)

const androidMessageRewindMethod = "ApplyMessageRewind"
const androidMessageRewindTextLimit = 32 << 10

var androidMessageRewindCommand = regexp.MustCompile(`^[A-Za-z0-9_-]{8,80}$`)

type AndroidMessageRewindTarget struct {
	MachineID, SessionID, ItemID, RunID string
	ItemSeq                             uint64
}

type AndroidMessageRewindReview struct {
	Target                AndroidMessageRewindTarget
	Mode                  string
	BeforeRunOrdinal      uint32
	ExpectedLastEventSeq  uint64
	ExpectedTailRunID     string
	ExpectedTailOrdinal   uint32
	LaterRunCount         uint32
	DraftText             string
	CheckpointID          string
	WorkspaceToken        string
	WorkspaceChangedFiles uint32
	WorkspaceTurnCount    uint32
	WorkspaceFileChanges  AndroidWorkspaceRewindFileChanges
}

// Presence distinguishes a detailed review from an older modified-only one.
// Keep this a value so persisted confirmations remain comparable.
type AndroidWorkspaceRewindFileChanges struct {
	Present                                    bool
	ReplacedFiles, RestoredFiles, RemovedFiles uint32
	// Use a canonical newline-delimited value: names cannot contain newlines,
	// and both new and persisted confirmations remain comparable.
	RemovedPathList string
}

type AndroidMessageRewindConfirm struct {
	Target                       AndroidMessageRewindTarget
	BeforeRunOrdinal             uint32
	ExpectedLastEventSeq         uint64
	ExpectedTailRunID            string
	ExpectedTailOrdinal          uint32
	CommandID                    string
	Mode                         string
	ExpectedCheckpointID         string
	ExpectedWorkspaceToken       string
	ExpectedDraftSHA256          string
	ExpectedWorkspaceFileChanges AndroidWorkspaceRewindFileChanges
}

type AndroidMessageRewindReceipt struct {
	Review  AndroidMessageRewindReview
	Session *sessionv1.Session
}

type savedAndroidMessageRewind struct {
	Device  string
	Confirm AndroidMessageRewindConfirm
	Review  AndroidMessageRewindReview
	Session []byte // The exact protobuf response written in the rewind transaction.
}

// PrepareAndroidMessageRewind reads an exact source and its consequences from the machine.
func (e *Engine) PrepareAndroidMessageRewind(ctx context.Context, p *Principal,
	target *AndroidMessageRewindTarget, mode string,
) (*AndroidMessageRewindReview, error) {
	if err := e.authorizeAndroidMessageRewind(p, target); err != nil {
		return nil, err
	}
	mode, err := androidRewindMode(mode)
	if err != nil {
		return nil, err
	}
	defer e.lockSession(target.SessionID)()
	review, session, err := e.reviewAndroidMessageRewindLocked(*target, mode)
	if err == nil && mode != "conversation" {
		_, err = e.reviewAndroidWorkspaceRewind(ctx, p, review, session)
	}
	if err != nil {
		return nil, err
	}
	return review, err
}

// ConfirmAndroidMessageRewind applies the exact reviewed conversation or file change.
func (e *Engine) ConfirmAndroidMessageRewind(ctx context.Context, p *Principal,
	req *AndroidMessageRewindConfirm,
) (*AndroidMessageRewindReceipt, error) {
	if req == nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the reviewed message rewind is required"))
	}
	if err := e.authorizeAndroidMessageRewind(p, &req.Target); err != nil {
		return nil, err
	}
	mode, err := androidRewindMode(req.Mode)
	if err != nil {
		return nil, err
	}
	if mode != "conversation" && (req.ExpectedCheckpointID == "" || !androidWorkspaceTokenPattern.MatchString(req.ExpectedWorkspaceToken)) ||
		mode == "conversation" && (req.ExpectedCheckpointID != "" || req.ExpectedWorkspaceToken != "" ||
			req.ExpectedWorkspaceFileChanges != (AndroidWorkspaceRewindFileChanges{})) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid reviewed workspace confirmation"))
	}
	if mode == "both" && !androidWorkspaceTokenPattern.MatchString(req.ExpectedDraftSHA256) ||
		mode != "both" && req.ExpectedDraftSHA256 != "" {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid reviewed message draft digest"))
	}
	if !req.ExpectedWorkspaceFileChanges.valid() {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid reviewed file removal paths"))
	}
	if !androidMessageRewindCommand.MatchString(req.CommandID) || req.ExpectedLastEventSeq == 0 ||
		req.BeforeRunOrdinal == 0 || req.ExpectedTailRunID == "" || req.ExpectedTailOrdinal < req.BeforeRunOrdinal {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the reviewed revision and command id are required"))
	}
	defer e.lockCommand(req.CommandID)()
	defer e.lockSession(req.Target.SessionID)()

	var receipt wrapperspb.BytesValue
	if exists, err := e.st.GetReceipt(req.CommandID, androidMessageRewindMethod, &receipt); err != nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, err)
	} else if exists {
		var saved savedAndroidMessageRewind
		if err := json.Unmarshal(receipt.Value, &saved); err != nil {
			return nil, err
		}
		replayed := *req
		replayed.Mode = mode
		saved.Confirm.Mode, _ = androidRewindMode(saved.Confirm.Mode)
		if saved.Device != p.Actor.GetId() || saved.Confirm != replayed {
			return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("this command id is bound to another rewind"))
		}
		if saved.Review.Mode == "" && mode == "conversation" {
			saved.Review.Mode = mode
		}
		var session sessionv1.Session
		if err := proto.Unmarshal(saved.Session, &session); err != nil {
			return nil, err
		}
		return &AndroidMessageRewindReceipt{Review: saved.Review, Session: &session}, nil
	}

	review, session, err := e.reviewAndroidMessageRewindLocked(req.Target, mode)
	if err != nil {
		return nil, err
	}
	if review.ExpectedLastEventSeq != req.ExpectedLastEventSeq || review.BeforeRunOrdinal != req.BeforeRunOrdinal ||
		review.ExpectedTailRunID != req.ExpectedTailRunID || review.ExpectedTailOrdinal != req.ExpectedTailOrdinal {
		return nil, rewindReviewChanged()
	}
	var files *androidWorkspaceRewindChange
	if mode != "conversation" {
		files, err = e.checkedAndroidWorkspaceRewind(ctx, p, req, review, session)
		if err != nil {
			return nil, err
		}
		if mode == "workspace" {
			return e.applyAndroidWorkspaceRewind(ctx, p, req, review, session, files)
		}
	}

	res, err := e.rollbackCheckpointLocked(ctx, p, &sessionv1.RollbackCheckpointRequest{
		SessionId: req.Target.SessionID, MachineId: req.Target.MachineID, BeforeRunOrdinal: review.BeforeRunOrdinal,
		Mode: sessionv1.RewindMode_REWIND_MODE_CONVERSATION_ONLY,
	}, session, &checkpointRewindGuard{restoreFiles: files != nil, beforeMutation: func(current *sessionv1.Session) error {
		if !e.androidMessageRewindIdle(req.Target, current) ||
			current.GetProgress().GetLastEventSeq() != review.ExpectedLastEventSeq {
			return rewindReviewChanged()
		}
		if files != nil {
			return files.apply(ctx, current, session, review)
		}
		return nil
	}}, func(tx *store.Tx, reply *sessionv1.RollbackCheckpointResponse) error {
		return saveAndroidRewindReceipt(tx, p, req, review, reply.GetSession())
	})
	if err != nil {
		if files != nil {
			err = files.compensate(err)
		}
		return nil, err
	}
	return &AndroidMessageRewindReceipt{Review: *review, Session: res.GetSession()}, nil
}

func androidRewindMode(mode string) (string, error) {
	switch mode {
	case "", "conversation":
		return "conversation", nil
	case "workspace", "both":
		return mode, nil
	default:
		return "", connect.NewError(connect.CodeInvalidArgument, errors.New("invalid rewind mode"))
	}
}

func saveAndroidRewindReceipt(tx *store.Tx, p *Principal, req *AndroidMessageRewindConfirm,
	review *AndroidMessageRewindReview, session *sessionv1.Session,
) error {
	wire, err := proto.Marshal(session)
	if err != nil {
		return err
	}
	body, err := json.Marshal(savedAndroidMessageRewind{
		Device: p.Actor.GetId(), Confirm: *req, Review: *review, Session: wire,
	})
	if err != nil {
		return err
	}
	return tx.PutReceipt(req.CommandID, androidMessageRewindMethod, wrapperspb.Bytes(body))
}

func (e *Engine) authorizeAndroidMessageRewind(p *Principal, target *AndroidMessageRewindTarget) error {
	if p == nil || p.Actor.GetId() == "" {
		return connect.NewError(connect.CodeUnauthenticated, errors.New("a trusted owner is required"))
	}
	if p.Actor.GetKind() != sessionv1.ActorKind_ACTOR_KIND_OWNER {
		return connect.NewError(connect.CodePermissionDenied, errors.New("only a trusted owner can rewind a message"))
	}
	if target == nil || target.MachineID == "" || target.SessionID == "" ||
		target.ItemID == "" || target.RunID == "" || target.ItemSeq == 0 {
		return connect.NewError(connect.CodeInvalidArgument, errors.New("the exact machine, session and source message are required"))
	}
	if target.MachineID != e.currentMachineID() {
		return connect.NewError(connect.CodeNotFound, errors.New("the selected session is not on this machine"))
	}
	return nil
}

func (e *Engine) androidMessageRewindIdle(target AndroidMessageRewindTarget, s *sessionv1.Session) bool {
	return e.androidMessageRewindScope(target, s) && s.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_IDLE &&
		s.GetActiveRunId() == "" && s.GetQueuedRunCount() == 0
}

func (e *Engine) androidMessageRewindScope(target AndroidMessageRewindTarget, s *sessionv1.Session) bool {
	return s.GetMachineId() == target.MachineID && s.GetMachineId() == e.currentMachineID() &&
		s.GetSessionId() == target.SessionID && s.GetCreatedBy() == "owner" &&
		s.GetActor().GetKind() == sessionv1.ActorKind_ACTOR_KIND_OWNER &&
		!isHerConversation(s) && s.GetModelSelection().GetInstanceId() != "" &&
		s.GetRuntimeMode() == identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED &&
		s.GetEffectiveRuntimeMode() == identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED &&
		!s.GetOfflineQueued() && s.GetPendingRequestId() == "" &&
		s.GetActiveBackgroundCount() == 0 && s.GetActiveDaemonCount() == 0
}

func messageRewindSourceMatches(item *sessionv1.TurnItem, target AndroidMessageRewindTarget) bool {
	return item.GetItemId() == target.ItemID && item.GetSessionId() == target.SessionID &&
		item.GetRunId() == target.RunID && item.GetSeq() == target.ItemSeq &&
		item.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE &&
		item.GetActor().GetKind() == sessionv1.ActorKind_ACTOR_KIND_OWNER &&
		item.GetStatus() == "completed" && !item.GetStreaming()
}

func messageRewindRunMatches(run *sessionv1.Run, item *sessionv1.TurnItem) bool {
	return run.GetRunId() == item.GetRunId() && run.GetSessionId() == item.GetSessionId() &&
		run.GetAuthor().GetKind() == sessionv1.ActorKind_ACTOR_KIND_OWNER &&
		run.GetAuthor().GetId() == item.GetActor().GetId() && run.GetPrompt() == item.GetText()
}

func (e *Engine) reviewAndroidMessageRewindLocked(target AndroidMessageRewindTarget, mode string) (
	*AndroidMessageRewindReview, *sessionv1.Session, error,
) {
	sess, err := e.st.Session(target.SessionID)
	if err != nil {
		return nil, nil, androidMessageRewindReadError(err)
	}
	if !e.androidMessageRewindIdle(target, sess) || sess.GetProgress().GetLastEventSeq() == 0 {
		return nil, nil, connect.NewError(connect.CodeFailedPrecondition,
			errors.New("only an idle supervised owner coding session can be rewound"))
	}
	item, err := e.st.TurnItem(target.SessionID, target.ItemID)
	if err != nil {
		return nil, nil, androidMessageRewindReadError(err)
	}
	draft := item.GetText()
	if !messageRewindSourceMatches(item, target) {
		return nil, nil, connect.NewError(connect.CodeFailedPrecondition,
			errors.New("the selected message is not a retained owner prompt"))
	}
	if mode != "workspace" && (len(item.GetAttachments()) != 0 ||
		len(item.GetQuotes()) != 0 || strings.TrimSpace(draft) == "" || strings.HasPrefix(strings.TrimSpace(draft), "!") ||
		len(draft) > androidMessageRewindTextLimit || !utf8.ValidString(draft)) {
		return nil, nil, connect.NewError(connect.CodeFailedPrecondition,
			errors.New("the selected message is not an available text-only owner prompt"))
	}

	runs, err := e.st.Runs(target.SessionID)
	if err != nil {
		return nil, nil, err
	}
	var selected, tail *sessionv1.Run
	retained := make(map[uint32]bool, len(runs))
	for _, run := range runs {
		switch run.GetStatus() {
		case sessionv1.RunStatus_RUN_STATUS_CANCELLED, sessionv1.RunStatus_RUN_STATUS_ROLLED_BACK:
			continue
		case sessionv1.RunStatus_RUN_STATUS_COMPLETED, sessionv1.RunStatus_RUN_STATUS_INTERRUPTED, sessionv1.RunStatus_RUN_STATUS_FAILED:
		default:
			return nil, nil, rewindReviewChanged()
		}
		ordinal := run.GetOrdinal()
		if ordinal == 0 || run.GetSessionId() != target.SessionID || run.GetRunId() == "" || retained[ordinal] {
			return nil, nil, rewindReviewChanged()
		}
		retained[ordinal] = true
		if tail == nil || ordinal > tail.GetOrdinal() {
			tail = run
		}
		if run.GetRunId() == target.RunID {
			selected = run
		}
	}
	if !messageRewindRunMatches(selected, item) ||
		mode != "workspace" && (len(selected.GetAttachments()) != 0 || len(selected.GetQuotes()) != 0) {
		return nil, nil, connect.NewError(connect.CodeFailedPrecondition,
			errors.New("the selected message did not start this owner turn"))
	}
	if err := e.androidRewindNoOtherWork(target.SessionID); err != nil {
		return nil, nil, err
	}
	var later uint32
	for ordinal := range retained {
		if ordinal > selected.GetOrdinal() {
			later++
		}
	}
	if mode == "workspace" {
		draft = ""
	}
	return &AndroidMessageRewindReview{
		Target: target, BeforeRunOrdinal: selected.GetOrdinal(), ExpectedLastEventSeq: sess.GetProgress().GetLastEventSeq(),
		ExpectedTailRunID: tail.GetRunId(), ExpectedTailOrdinal: tail.GetOrdinal(), LaterRunCount: later, DraftText: draft,
		Mode: mode,
	}, sess, nil
}

func (e *Engine) androidRewindNoOtherWork(sessionID string) error {
	requests, err := e.st.RuntimeRequests(sessionID)
	if err != nil {
		return err
	}
	for _, request := range requests {
		if request.GetStatus() == sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_PENDING {
			return rewindReviewChanged()
		}
	}
	tasks, err := e.st.BackgroundTasks(sessionID)
	if err != nil {
		return err
	}
	for _, task := range tasks {
		if task.GetStatus() == sessionv1.BackgroundTaskStatus_BACKGROUND_TASK_STATUS_RUNNING {
			return rewindReviewChanged()
		}
	}
	return nil
}

func rewindReviewChanged() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("the conversation changed; reopen the message and review again"))
}

func androidMessageRewindReadError(err error) error {
	if errors.Is(err, store.ErrNotFound) {
		return connect.NewError(connect.CodeNotFound, errors.New("the session or source message no longer exists"))
	}
	return err
}
