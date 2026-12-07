package machine

import (
	"strings"
	"testing"

	"connectrpc.com/connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

func TestAndroidCombinedMessageRewindUsesOnlyDedicatedOwnerProcedures(t *testing.T) {
	service := &messageRewindService{}
	both := &sessionv1.MessageRewindTarget{Mode: "both"}
	workspace := &sessionv1.MessageRewindTarget{Mode: "workspace"}
	conversation := &sessionv1.MessageRewindTarget{Mode: "conversation"}
	combined := &sessionv1.ApplyMessageRewindRequest{
		Target: both, ExpectedCheckpointId: "checkpoint",
		ExpectedWorkspaceToken: strings.Repeat("0", 64), ExpectedDraftSha256: strings.Repeat("a", 64),
	}
	files := &sessionv1.ApplyMessageRewindRequest{
		Target: workspace, ExpectedCheckpointId: "checkpoint", ExpectedWorkspaceToken: strings.Repeat("0", 64),
	}
	// Mode and proof mismatches must fail before authorization or an engine
	// lookup. An exact combined request still reaches owner authentication.
	_, legacyPreview := service.PreviewMessageRewind(t.Context(), both)
	_, workspacePreview := service.PreviewWorkspaceMessageRewind(t.Context(), both)
	_, combinedPreviewWorkspace := service.PreviewCombinedMessageRewind(t.Context(), workspace)
	_, combinedPreviewConversation := service.PreviewCombinedMessageRewind(t.Context(), conversation)
	_, legacyApply := service.ApplyMessageRewind(t.Context(), combined)
	_, workspaceApply := service.ApplyWorkspaceMessageRewind(t.Context(), combined)
	_, combinedFilesApply := service.ApplyCombinedMessageRewind(t.Context(), files)
	_, combinedNoDigest := service.ApplyCombinedMessageRewind(t.Context(), &sessionv1.ApplyMessageRewindRequest{
		Target: both, ExpectedCheckpointId: files.ExpectedCheckpointId, ExpectedWorkspaceToken: files.ExpectedWorkspaceToken,
	})
	_, workspaceDigest := service.ApplyWorkspaceMessageRewind(t.Context(), &sessionv1.ApplyMessageRewindRequest{
		Target: workspace, ExpectedCheckpointId: files.ExpectedCheckpointId, ExpectedWorkspaceToken: files.ExpectedWorkspaceToken,
		ExpectedDraftSha256: combined.ExpectedDraftSha256,
	})
	_, conversationDigest := service.ApplyMessageRewind(t.Context(), &sessionv1.ApplyMessageRewindRequest{
		Target: conversation, ExpectedDraftSha256: combined.ExpectedDraftSha256,
	})
	for name, err := range map[string]error{
		"legacy preview": legacyPreview, "workspace preview": workspacePreview,
		"combined preview workspace": combinedPreviewWorkspace, "combined preview conversation": combinedPreviewConversation,
		"legacy apply": legacyApply, "workspace apply": workspaceApply, "combined files apply": combinedFilesApply,
		"combined without digest": combinedNoDigest, "workspace with digest": workspaceDigest,
		"conversation with digest": conversationDigest,
	} {
		if connect.CodeOf(err) != connect.CodeInvalidArgument {
			t.Errorf("%s: unexpected admission: %v", name, err)
		}
	}
	_, unauthenticatedPreview := service.PreviewCombinedMessageRewind(t.Context(), both)
	_, unauthenticatedApply := service.ApplyCombinedMessageRewind(t.Context(), combined)
	if connect.CodeOf(unauthenticatedPreview) != connect.CodeUnauthenticated ||
		connect.CodeOf(unauthenticatedApply) != connect.CodeUnauthenticated {
		t.Fatalf("exact combined requests did not reach owner authentication: %v / %v", unauthenticatedPreview, unauthenticatedApply)
	}
}
