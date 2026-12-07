package mobile

import (
	"strings"
	"testing"
	"time"
)

func TestAndroidHerPermissionModeAllowsReadAndReviewOnly(t *testing.T) {
	core := &Core{}
	scope := `{"owner":"o_aaaaaaaaaaaaaaaaaaaaaaaa","device":"` + strings.Repeat("b", 52) +
		`","machine":"m_aaaaaaaaaaaaaaaaaaaaaaaa","bot":"her","session":"real-session","connection":"live-stream"`
	read, write := "AndroidHerPermissionMode", "AndroidHerRestorePermissionMode"
	for _, tc := range []struct{ procedure, suffix string }{
		{read, `,"mode":"auto"}`},
		{read, `,"provider":"other"}`},
		{write, `,"expectedMode":"manual","mode":"auto"}`},
		{write, `,"expectedMode":"auto","mode":"bypass-permissions"}`},
		{write, `,"expectedMode":"unknown","mode":"manual"}`},
		{write, `,"expectedMode":"auto"}`},
		{write, `,"expectedMode":null,"mode":"manual"}`},
		{write, `,"expectedMode":"auto","mode":"manual","command":"arbitrary"}`},
	} {
		if _, code, _ := core.InvokeUnaryJSON(tc.procedure, []byte(scope+tc.suffix), time.Second); code != "invalid_argument" {
			t.Errorf("%s accepted invalid mode or parameters: %q", tc.procedure, code)
		}
	}
	for _, tc := range []struct{ procedure, suffix string }{
		{read, `}`},
		{write, `,"expectedMode":"auto","mode":"manual"}`},
		{write, `,"expectedMode":"bypass-permissions","mode":"manual"}`},
		{write, `,"expectedMode":"accept-edits","mode":"manual"}`},
	} {
		if _, code, _ := core.InvokeUnaryJSON(tc.procedure, []byte(scope+tc.suffix), time.Second); code != "unavailable" {
			t.Errorf("%s did not require current foreground workspace: %q", tc.procedure, code)
		}
	}
}
