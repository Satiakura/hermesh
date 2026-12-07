package owner

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"strings"
	"unicode/utf8"

	"connectrpc.com/connect"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/session/v1/sessionv1connect"
	"github.com/hermeshai/hermesh/internal/kernel/vcs"
	"google.golang.org/protobuf/proto"
)

func (d *Device) androidMessageRewindRoute(ctx context.Context, ownerID, device string, target *sessionv1.MessageRewindTarget) (
	*Owner, sessionv1connect.MessageRewindServiceClient, func() error, error) {
	if !screenID(ownerID, 'o') || len(device) != 52 || !screenID(target.GetMachineId(), 'm') ||
		!mobileConversationID(target.GetSessionId(), 128) || !mobileConversationID(target.GetItemId(), 128) ||
		!mobileConversationID(target.GetRunId(), 128) || target.GetItemSeq() == 0 ||
		normalizeAndroidMessageRewindMode(target.GetMode()) == "" {
		return nil, nil, nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the trusted device and exact source message are required"))
	}
	service := &ownerSessionService{d: d}
	scoped := WithSessionScope(ctx, ownerID, device)
	o, err := service.scopedOwner(scoped)
	if err != nil {
		return nil, nil, nil, err
	}
	current := func() error {
		active, err := service.scopedOwner(scoped)
		if err != nil {
			return err
		}
		o.mu.Lock()
		changing := o.wiping || o.leavingPhase != ""
		o.mu.Unlock()
		if active != o || changing {
			return connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
		}
		return ctx.Err()
	}
	if err := current(); err != nil {
		return nil, nil, nil, err
	}
	// Dial only the explicitly selected machine, without a cached identity
	// redirect, offline queue, legacy operation, or discovery on other machines.
	machine, err := o.dialRemoteSessionMachine(ctx, target.GetMachineId())
	if err != nil {
		return nil, nil, nil, err
	}
	if machine.MachineID != target.GetMachineId() || machine.Rewind == nil {
		return nil, nil, nil, connect.NewError(connect.CodeUnimplemented, errors.New("guarded message rewind is unavailable"))
	}
	if err := current(); err != nil {
		return nil, nil, nil, err
	}
	return o, machine.Rewind, current, nil
}

func (d *Device) PreviewAndroidMessageRewind(ctx context.Context, ownerID, device string, target *sessionv1.MessageRewindTarget) (*sessionv1.MessageRewindReview, error) {
	_, client, current, err := d.androidMessageRewindRoute(ctx, ownerID, device, target)
	if err != nil {
		return nil, err
	}
	preview := client.PreviewMessageRewind
	// Explicit procedures prevent an older host silently performing a
	// conversation rewind after ignoring newer workspace proof fields.
	switch target.GetMode() {
	case "workspace":
		preview = client.PreviewWorkspaceMessageRewind
	case "both":
		preview = client.PreviewCombinedMessageRewind
	}
	review, err := preview(ctx, target)
	if err != nil {
		return nil, err
	}
	if err := current(); err != nil {
		return nil, err
	}
	if !exactAndroidMessageRewindReview(target, review) {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("the machine did not confirm the selected message"))
	}
	return review, nil
}

func (d *Device) ApplyAndroidMessageRewind(ctx context.Context, ownerID, device string, request *sessionv1.ApplyMessageRewindRequest) (*sessionv1.ApplyMessageRewindResponse, error) {
	target := request.GetTarget()
	mode := normalizeAndroidMessageRewindMode(target.GetMode())
	files := mode == "workspace" || mode == "both"
	draft, token := request.GetExpectedDraftSha256(), request.GetExpectedWorkspaceToken()
	expectedFileChanges := request.GetExpectedWorkspaceFileChanges()
	if len(request.GetCommandId()) < 8 || !mobileConversationID(request.GetCommandId(), 64) || request.GetBeforeRunOrdinal() == 0 ||
		request.GetExpectedLastEventSeq() == 0 || request.GetExpectedTailOrdinal() < request.GetBeforeRunOrdinal() ||
		!mobileConversationID(request.GetExpectedTailRunId(), 128) ||
		files && !validAndroidWorkspaceRewindProof(request.GetExpectedCheckpointId(), token) ||
		!files && (request.GetExpectedCheckpointId() != "" || token != "" || expectedFileChanges != nil) ||
		expectedFileChanges != nil && !vcs.ValidAndroidRewindRemovedPaths(expectedFileChanges.GetRemovedPaths(), expectedFileChanges.GetRemovedFiles()) ||
		mode == "both" && (!validAndroidRewindSHA256(draft) || !validAndroidRewindSHA256(token)) ||
		mode != "both" && draft != "" {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the exact preview and a confirmation ID are required"))
	}
	o, client, current, err := d.androidMessageRewindRoute(ctx, ownerID, device, target)
	if err != nil {
		return nil, err
	}
	apply := client.ApplyMessageRewind
	switch mode {
	case "workspace":
		apply = client.ApplyWorkspaceMessageRewind
	case "both":
		apply = client.ApplyCombinedMessageRewind
	}
	receipt, err := apply(ctx, request)
	if err != nil {
		return nil, err
	}
	if err := current(); err != nil {
		return nil, err
	}
	review, session := receipt.GetReview(), receipt.GetSession()
	expectedTurnCount := request.GetBeforeRunOrdinal() - 1
	if mode == "workspace" {
		expectedTurnCount = review.GetWorkspaceTurnCount()
	}
	if !exactAndroidMessageRewindReview(target, review) ||
		review.GetBeforeRunOrdinal() != request.GetBeforeRunOrdinal() ||
		review.GetExpectedLastEventSeq() != request.GetExpectedLastEventSeq() ||
		review.GetExpectedTailRunId() != request.GetExpectedTailRunId() ||
		review.GetExpectedTailOrdinal() != request.GetExpectedTailOrdinal() ||
		review.GetCheckpointId() != request.GetExpectedCheckpointId() ||
		review.GetWorkspaceToken() != token ||
		!exactAndroidRewindFileChanges(expectedFileChanges, review.GetWorkspaceFileChanges()) ||
		mode == "both" && androidRewindDraftDigest(review.GetDraftText()) != draft ||
		session.GetSessionId() != target.GetSessionId() || session.GetMachineId() != target.GetMachineId() ||
		session.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_IDLE || session.GetActiveRunId() != "" ||
		session.GetPendingRequestId() != "" || session.GetQueuedRunCount() != 0 ||
		session.GetActiveBackgroundCount() != 0 || session.GetActiveDaemonCount() != 0 ||
		files && (review.GetWorkspaceChangedFiles() == 0 ||
			session.GetWorkspaceStrategy().GetMode() != identityv1.Workspace_WORKSPACE_WORKTREE ||
			session.GetWorkspaceStrategy().GetWorktreePath() == "") ||
		session.GetProgress().GetLastEventSeq() <= request.GetExpectedLastEventSeq() ||
		session.GetProgress().GetTurnCount() != expectedTurnCount {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("the machine did not confirm the exact message rewind"))
	}
	o.cacheSession(session, nil)
	return receipt, nil
}

func exactAndroidMessageRewindReview(target *sessionv1.MessageRewindTarget, review *sessionv1.MessageRewindReview) bool {
	mode := normalizeAndroidMessageRewindMode(target.GetMode())
	source := review.GetTarget()
	if target == nil || source == nil || mode == "" || mode != normalizeAndroidMessageRewindMode(review.GetMode()) ||
		mode != normalizeAndroidMessageRewindMode(source.GetMode()) ||
		target.GetMachineId() != source.GetMachineId() || target.GetSessionId() != source.GetSessionId() ||
		target.GetItemId() != source.GetItemId() || target.GetRunId() != source.GetRunId() || target.GetItemSeq() != source.GetItemSeq() ||
		review.GetBeforeRunOrdinal() == 0 || review.GetExpectedLastEventSeq() == 0 ||
		!mobileConversationID(review.GetExpectedTailRunId(), 128) ||
		review.GetExpectedTailOrdinal() < review.GetBeforeRunOrdinal() ||
		review.GetLaterRunCount() > review.GetExpectedTailOrdinal()-review.GetBeforeRunOrdinal() {
		return false
	}
	text := review.GetDraftText()
	draft := len(text) <= androidForkDraftLimit && utf8.ValidString(text) && strings.TrimSpace(text) != ""
	changes := review.GetWorkspaceFileChanges()
	switch mode {
	case "workspace", "both":
		total := uint64(changes.GetReplacedFiles()) + uint64(changes.GetRestoredFiles()) + uint64(changes.GetRemovedFiles())
		return (mode == "workspace" && text == "" || mode == "both" && draft && validAndroidRewindSHA256(review.GetWorkspaceToken())) &&
			(changes == nil || total == uint64(review.GetWorkspaceChangedFiles()) &&
				vcs.ValidAndroidRewindRemovedPaths(changes.GetRemovedPaths(), changes.GetRemovedFiles())) &&
			review.GetWorkspaceTurnCount() > 0 && validAndroidWorkspaceRewindProof(review.GetCheckpointId(), review.GetWorkspaceToken())
	default:
		return changes == nil && review.GetCheckpointId() == "" && review.GetWorkspaceToken() == "" &&
			review.GetWorkspaceChangedFiles() == 0 && review.GetWorkspaceTurnCount() == 0 && draft
	}
}

func exactAndroidRewindFileChanges(expected, receipt *sessionv1.WorkspaceRewindFileChanges) bool {
	if expected == nil {
		// Older reviews may omit the categories, but cannot approve additions
		// or removals just because the old total happens to match.
		return receipt.GetRestoredFiles() == 0 && receipt.GetRemovedFiles() == 0 && len(receipt.GetRemovedPaths()) == 0
	}
	return proto.Equal(expected, receipt)
}

func normalizeAndroidMessageRewindMode(mode string) string {
	switch mode {
	case "", "conversation":
		return "conversation"
	case "workspace", "both":
		return mode
	default:
		return ""
	}
}

func validAndroidRewindSHA256(digest string) bool {
	return len(digest) == sha256.Size*2 && strings.IndexFunc(digest, func(r rune) bool {
		return (r < '0' || r > '9') && (r < 'a' || r > 'f')
	}) == -1
}

func androidRewindDraftDigest(text string) string {
	sum := sha256.Sum256([]byte(text))
	return hex.EncodeToString(sum[:])
}

func validAndroidWorkspaceRewindProof(checkpoint, token string) bool {
	return mobileConversationID(checkpoint, 128) && token != "" && len(token) <= 256 &&
		utf8.ValidString(token) && strings.TrimSpace(token) == token
}
