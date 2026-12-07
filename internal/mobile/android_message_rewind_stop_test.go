package mobile

import (
	"context"
	"testing"
	"time"
)

func TestAndroidMessageRewindStopAliasesAdmitOnlyTheStopContract(t *testing.T) {
	core := &Core{}
	target := `{"machineId":"machine","sessionId":"session","itemId":"item","runId":"run","itemSeq":"9"}`
	review := `{"target":` + target + `,"activeRunId":"current","activeRunOrdinal":2,"expectedLastEventSeq":"15"}`
	confirm := `{"review":` + review + `,"commandId":"fixture-command"}`
	for _, tc := range []struct{ method, request, code string }{
		{"AndroidPreviewMessageRewindStop", `{"target":` + target + `,"activeRunId":"current"}`, "unavailable"},
		{"AndroidRequestMessageRewindStop", confirm, "unavailable"},
		{"AndroidPreviewMessageRewindStop", `{"target":` + target + `,"activeRunId":"current","force":true}`, "invalid_argument"},
		{"AndroidRequestMessageRewindStop", confirm[:len(confirm)-1] + `,"interruptActive":true}`, "invalid_argument"},
		{"AndroidRequestMessageRewindStop", confirm[:len(confirm)-1] + `,"holdQueue":false}`, "invalid_argument"},
		{"AndroidRequestMessageRewindStop", confirm[:len(confirm)-1] + `,"expectedWorkspaceToken":"token"}`, "invalid_argument"},
		{"AndroidApplyMessageRewind", confirm, "invalid_argument"},
	} {
		envelope := `{"ownerId":"owner","deviceKeyId":"device","request":` + tc.request + `}`
		data, code, message := core.InvokeUnaryJSON(tc.method, []byte(envelope), time.Second)
		if data != nil || code != tc.code {
			t.Errorf("%s %s: got %s %s %s, wanted %s", tc.method, tc.request, data, code, message, tc.code)
		}
	}
}

func TestAndroidMessageRewindStopForegroundLeaseExpiresOnTransition(t *testing.T) {
	core := &Core{cancel: func() {}}
	first := core.mobileForegroundLease()
	if first == nil || first.Err() != nil {
		t.Fatal("foreground scope unavailable")
	}
	core.mu.Lock()
	core.screenTransition++
	core.resetForegroundLeaseLocked()
	core.mu.Unlock()
	if first.Err() != context.Canceled || core.mobileForegroundLease() != nil {
		t.Fatal("profile transition was able to retain or recreate old authority")
	}
	core.mu.Lock()
	core.screenTransition--
	core.mu.Unlock()
	second := core.mobileForegroundLease()
	if second == first || second == nil || second.Err() != nil {
		t.Fatal("a new foreground scope must not restore the expired authority")
	}
}
