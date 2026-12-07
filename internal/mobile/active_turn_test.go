package mobile

import (
	"testing"
	"time"
)

func TestAndroidInterruptAndDispatchRequiresExactTypedScope(t *testing.T) {
	core := &Core{}
	const target = `{"owner":"owner","device":"device","machine":"machine","session":"session","run":"run"`
	for _, tc := range []struct {
		method string
		body   string
		code   string
	}{
		{"AndroidCheckInterruptAndDispatch", target + `}`, "unavailable"},
		{"AndroidCheckInterruptAndDispatch", target + `,"text":null}`, "invalid_argument"},
		{"AndroidCheckInterruptAndDispatch", target + `,"force":true}`, "invalid_argument"},
		{"AndroidCheckInterruptAndDispatch", `{"owner":"owner","device":"device","machine":"machine","session":"session"}`, "invalid_argument"},
		{"AndroidInterruptAndDispatch", target + `}`, "invalid_argument"},
		{"AndroidInterruptAndDispatch", target + `,"commandId":"command-001","text":"continue"}`, "unavailable"},
		{"AndroidInterruptAndDispatch", target + `,"commandId":"command-001","intent":"DISPATCH_INTENT_AUTO"}`, "invalid_argument"},
		{"AndroidInterruptAndDispatch", target + `,"commandId":"command-001","attachments":[{"path":"/private"}]}`, "invalid_argument"},
	} {
		result, code, _ := core.InvokeUnaryJSON(tc.method, []byte(tc.body), time.Second)
		if code != tc.code || result != nil {
			t.Errorf("%s for %s: received %s, expected %s", tc.method, tc.body, code, tc.code)
		}
	}
}
