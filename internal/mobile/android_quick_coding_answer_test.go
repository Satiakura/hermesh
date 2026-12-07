package mobile

import (
	"strings"
	"testing"
)

func TestAndroidCodingQuickAnswerRequiresExactForegroundChoice(t *testing.T) {
	const valid = `{"ownerId":"o_aaaaaaaaaaaaaaaaaaaaaaaa","deviceKeyId":"paired-device","request":{"target":{"machineId":"m_aaaaaaaaaaaaaaaaaaaaaaaa","sessionId":"s_aaaaaaaa_turn","runId":"run_live","requestId":"req_current","itemId":"package:manager"},"optionLabel":"Use pnpm"}}`
	var core Core
	for _, tc := range []struct{ name, json, code string }{
		{"paused", valid, "unavailable"},
		{"owner missing", strings.Replace(valid, `"o_aaaaaaaaaaaaaaaaaaaaaaaa"`, `""`, 1), "invalid_argument"},
		{"device missing", strings.Replace(valid, `"paired-device"`, `""`, 1), "invalid_argument"},
		{"exact machine", strings.Replace(valid, `m_aaaaaaaaaaaaaaaaaaaaaaaa`, "unknown", 1), "invalid_argument"},
		{"run missing", strings.Replace(valid, `"run_live"`, `null`, 1), "invalid_argument"},
		{"request missing", strings.Replace(valid, `"req_current"`, `""`, 1), "invalid_argument"},
		{"item missing", strings.Replace(valid, `"package:manager"`, `""`, 1), "invalid_argument"},
		{"option missing", strings.Replace(valid, `"Use pnpm"`, `null`, 1), "invalid_argument"},
		{"option ambiguous", strings.Replace(valid, `"Use pnpm"`, `"Use \u202Epnpm"`, 1), "invalid_argument"},
		{"option repeated", strings.Replace(valid, `"optionLabel":`, `"optionLabel":"Choose npm","optionLabel":`, 1), "invalid_argument"},
		{"not free text", strings.Replace(valid, `"optionLabel":`, `"customText":"unlisted","optionLabel":`, 1), "invalid_argument"},
		{"not an approval", strings.Replace(valid, `"optionLabel":`, `"approvePlan":true,"optionLabel":`, 1), "invalid_argument"},
		{"not a command", strings.Replace(valid, `"optionLabel":`, `"commandId":"caller-choice","optionLabel":`, 1), "invalid_argument"},
		{"bounded payload", valid + strings.Repeat(" ", 8192), "invalid_argument"},
		{"one envelope", valid + "{}", "invalid_argument"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			data, code, _ := core.InvokeUnaryJSON("AndroidSubmitCodingQuickAnswer", []byte(tc.json), 0)
			if code != tc.code || len(data) != 0 {
				t.Fatalf("bridge returned %q and %d response bytes, want %q", code, len(data), tc.code)
			}
		})
	}
}
