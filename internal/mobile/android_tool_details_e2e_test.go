package mobile

import (
	"bytes"
	"fmt"
	"strings"
	"testing"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel/store"
	"github.com/hermeshai/hermesh/internal/machine"
)

// Exercise the same compact transcript and on-demand payloads as Android, over the paired relay.
func verifyAndroidToolDetails(t *testing.T, core *Core, host *machine.Machine, machineID, sessionID, runID string) {
	t.Helper()
	const service = "/hermesh.session.v1.SessionService/"
	const callID, editID = "android:fixture:tool", "android:fixture:edit"
	input := strings.Repeat("工具输入内容\n", 2000)
	output := strings.Repeat("Output: 验证输出。\n", 3000)
	diff := strings.Repeat("+差异项目\n", 2000)
	if _, err := host.Sessions().Store().Mutate(func(tx *store.Tx) error {
		if err := tx.PutTurnItem(&sessionv1.TurnItem{
			SessionId: sessionID, RunId: runID, ItemId: callID,
			Kind: sessionv1.TurnItemKind_TURN_ITEM_KIND_COMMAND_EXECUTION, Status: "completed", ToolName: "Fixture",
			Input: input, Output: output,
		}); err != nil {
			return err
		}
		return tx.PutTurnItem(&sessionv1.TurnItem{
			SessionId: sessionID, RunId: runID, ItemId: editID,
			Kind: sessionv1.TurnItemKind_TURN_ITEM_KIND_FILE_CHANGE, Status: "completed", FilePath: "fixture.txt", Diff: diff,
		})
	}); err != nil {
		t.Fatal(err)
	}

	var view sessionv1.GetSessionResponse
	err := androidTestJSONCall(core, service+"GetSession",
		&sessionv1.GetSessionRequest{MachineId: machineID, SessionId: sessionID, Compact: true, ItemLimit: 40}, &view)
	if err != nil || view.GetFromCache() {
		t.Fatalf("could not read compact transcript from the paired machine: %v", err)
	}
	var call, edit *sessionv1.TurnItem
	for _, item := range view.GetProjection().GetItems() {
		switch item.GetItemId() {
		case callID:
			call = item
		case editID:
			edit = item
		}
	}
	if call == nil || call.GetSessionId() != sessionID || call.GetInput() != "" || call.GetOutput() != "" ||
		!call.GetInputTruncated() || !call.GetOutputTruncated() || edit == nil || edit.GetDiff() != "" ||
		!edit.GetOutputTruncated() {
		t.Fatal("the compact projection did not defer the tool details")
	}
	for _, test := range []struct {
		item, field, key, data string
		size                   uint64
	}{
		{callID, "in", call.GetInputBlobSha256(), input, call.GetInputSize()},
		{callID, "out", call.GetOutputBlobSha256(), output, call.GetOutputSize()},
		{editID, "diff", edit.GetOutputBlobSha256(), diff, edit.GetOutputSize()},
	} {
		if expected := fmt.Sprintf("turnitem:%s:%s:%s", sessionID, test.item, test.field); test.key != expected ||
			test.size != uint64(len(test.data)) {
			t.Fatalf("unexpected tool detail reference for %s: %q, %d bytes", test.field, test.key, test.size)
		}
		var got sessionv1.DownloadBlobResponse
		err := androidTestJSONCall(core, service+"DownloadBlob",
			&sessionv1.DownloadBlobRequest{MachineId: machineID, SessionId: sessionID, BlobSha256: test.key}, &got)
		if err != nil || !bytes.Equal(got.GetData(), []byte(test.data)) || got.GetSizeBytes() != test.size {
			t.Fatalf("could not read original %s text from the paired machine: %v", test.field, err)
		}
	}
}
