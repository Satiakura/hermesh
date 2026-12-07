package machine

import (
	"context"
	"errors"
	"strings"

	"connectrpc.com/connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel"
	"github.com/hermeshai/hermesh/internal/kernel/vcs"
)

type messageRewindService struct{ n *Machine }

func (s *messageRewindService) access(ctx context.Context, target *sessionv1.MessageRewindTarget) (*kernel.Engine, *kernel.Principal, error) {
	return s.n.ownerSessionAccess(ctx, target.GetMachineId())
}

func (s *messageRewindService) PreviewMessageRewind(ctx context.Context, request *sessionv1.MessageRewindTarget) (*sessionv1.MessageRewindReview, error) {
	if request.GetMode() != "" && request.GetMode() != "conversation" {
		return nil, invalidMessageRewindMode()
	}
	return s.previewMessageRewind(ctx, request, "conversation")
}

func (s *messageRewindService) PreviewWorkspaceMessageRewind(ctx context.Context, request *sessionv1.MessageRewindTarget) (*sessionv1.MessageRewindReview, error) {
	if request.GetMode() != "workspace" {
		return nil, invalidMessageRewindMode()
	}
	return s.previewMessageRewind(ctx, request, "workspace")
}

func (s *messageRewindService) PreviewCombinedMessageRewind(ctx context.Context, request *sessionv1.MessageRewindTarget) (*sessionv1.MessageRewindReview, error) {
	if request.GetMode() != "both" {
		return nil, invalidMessageRewindMode()
	}
	return s.previewMessageRewind(ctx, request, "both")
}

func (s *messageRewindService) previewMessageRewind(ctx context.Context, request *sessionv1.MessageRewindTarget, mode string) (*sessionv1.MessageRewindReview, error) {
	engine, principal, err := s.access(ctx, request)
	if err != nil {
		return nil, err
	}
	target := kernelMessageRewindTarget(request)
	review, err := engine.PrepareAndroidMessageRewind(ctx, principal, &target, mode)
	if err != nil {
		return nil, err
	}
	return messageRewindReview(review, request.GetMode()), nil
}

func (s *messageRewindService) ApplyMessageRewind(ctx context.Context, request *sessionv1.ApplyMessageRewindRequest) (*sessionv1.ApplyMessageRewindResponse, error) {
	mode := request.GetTarget().GetMode()
	if mode != "" && mode != "conversation" || request.GetExpectedCheckpointId() != "" ||
		request.GetExpectedWorkspaceToken() != "" || request.GetExpectedDraftSha256() != "" || request.GetExpectedWorkspaceFileChanges() != nil {
		return nil, invalidMessageRewindMode()
	}
	return s.applyMessageRewind(ctx, request)
}

func (s *messageRewindService) ApplyWorkspaceMessageRewind(ctx context.Context, request *sessionv1.ApplyMessageRewindRequest) (*sessionv1.ApplyMessageRewindResponse, error) {
	if request.GetTarget().GetMode() != "workspace" || request.GetExpectedCheckpointId() == "" ||
		request.GetExpectedWorkspaceToken() == "" || request.GetExpectedDraftSha256() != "" {
		return nil, invalidMessageRewindMode()
	}
	return s.applyMessageRewind(ctx, request)
}

func (s *messageRewindService) ApplyCombinedMessageRewind(ctx context.Context, request *sessionv1.ApplyMessageRewindRequest) (*sessionv1.ApplyMessageRewindResponse, error) {
	if request.GetTarget().GetMode() != "both" || request.GetExpectedCheckpointId() == "" ||
		request.GetExpectedWorkspaceToken() == "" || request.GetExpectedDraftSha256() == "" {
		return nil, invalidMessageRewindMode()
	}
	return s.applyMessageRewind(ctx, request)
}

func (s *messageRewindService) applyMessageRewind(ctx context.Context, request *sessionv1.ApplyMessageRewindRequest) (*sessionv1.ApplyMessageRewindResponse, error) {
	engine, principal, err := s.access(ctx, request.GetTarget())
	if err != nil {
		return nil, err
	}
	changes := request.GetExpectedWorkspaceFileChanges()
	if changes != nil && !vcs.ValidAndroidRewindRemovedPaths(changes.GetRemovedPaths(), changes.GetRemovedFiles()) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid reviewed file removal paths"))
	}
	receipt, err := engine.ConfirmAndroidMessageRewind(ctx, principal, &kernel.AndroidMessageRewindConfirm{
		Target: kernelMessageRewindTarget(request.GetTarget()), CommandID: request.GetCommandId(),
		BeforeRunOrdinal: request.GetBeforeRunOrdinal(), ExpectedLastEventSeq: request.GetExpectedLastEventSeq(),
		ExpectedTailRunID: request.GetExpectedTailRunId(), ExpectedTailOrdinal: request.GetExpectedTailOrdinal(),
		Mode: request.GetTarget().GetMode(), ExpectedCheckpointID: request.GetExpectedCheckpointId(),
		ExpectedWorkspaceToken: request.GetExpectedWorkspaceToken(), ExpectedDraftSHA256: request.GetExpectedDraftSha256(),
		ExpectedWorkspaceFileChanges: kernelWorkspaceFileChanges(changes),
	})
	if err != nil {
		return nil, err
	}
	return &sessionv1.ApplyMessageRewindResponse{
		Review: messageRewindReview(&receipt.Review, request.GetTarget().GetMode()), Session: receipt.Session,
	}, nil
}

func invalidMessageRewindMode() error {
	return connect.NewError(connect.CodeInvalidArgument, errors.New("this rewind mode does not match the authorized procedure"))
}

func kernelMessageRewindTarget(target *sessionv1.MessageRewindTarget) kernel.AndroidMessageRewindTarget {
	return kernel.AndroidMessageRewindTarget{
		MachineID: target.GetMachineId(), SessionID: target.GetSessionId(), ItemID: target.GetItemId(),
		RunID: target.GetRunId(), ItemSeq: target.GetItemSeq(),
	}
}

func messageRewindReview(review *kernel.AndroidMessageRewindReview, requestedMode string) *sessionv1.MessageRewindReview {
	reply := &sessionv1.MessageRewindReview{
		Target: &sessionv1.MessageRewindTarget{
			MachineId: review.Target.MachineID, SessionId: review.Target.SessionID, ItemId: review.Target.ItemID,
			RunId: review.Target.RunID, ItemSeq: review.Target.ItemSeq, Mode: requestedMode,
		},
		BeforeRunOrdinal: review.BeforeRunOrdinal, ExpectedLastEventSeq: review.ExpectedLastEventSeq,
		ExpectedTailRunId: review.ExpectedTailRunID, ExpectedTailOrdinal: review.ExpectedTailOrdinal,
		LaterRunCount: review.LaterRunCount, DraftText: review.DraftText,
		Mode: review.Mode, CheckpointId: review.CheckpointID, WorkspaceToken: review.WorkspaceToken,
		WorkspaceChangedFiles: review.WorkspaceChangedFiles, WorkspaceTurnCount: review.WorkspaceTurnCount,
	}
	if changes := review.WorkspaceFileChanges; changes.Present {
		reply.WorkspaceFileChanges = &sessionv1.WorkspaceRewindFileChanges{
			ReplacedFiles: changes.ReplacedFiles, RestoredFiles: changes.RestoredFiles, RemovedFiles: changes.RemovedFiles,
			RemovedPaths: changes.RemovedPaths(),
		}
	}
	return reply
}

func kernelWorkspaceFileChanges(changes *sessionv1.WorkspaceRewindFileChanges) kernel.AndroidWorkspaceRewindFileChanges {
	return kernel.AndroidWorkspaceRewindFileChanges{
		Present: changes != nil, ReplacedFiles: changes.GetReplacedFiles(),
		RestoredFiles: changes.GetRestoredFiles(), RemovedFiles: changes.GetRemovedFiles(),
		RemovedPathList: strings.Join(changes.GetRemovedPaths(), "\n"),
	}
}
