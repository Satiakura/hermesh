package mobile

import (
	"strings"
	"testing"
)

func TestAndroidRecoverCodingTurnRejectsUnscopedOrUnreviewedInput(t *testing.T) {
	const valid = `{"ownerId":"owner","deviceKeyId":"device","request":{"machineId":"m_aaaaaaaaaaaaaaaaaaaaaaaa","sessionId":"s_session","failedRunId":"run_failed","locale":"en","expectedFailureKind":"FAILURE_KIND_QUOTA","modelSelection":{"instanceId":"provider-alt","model":"family/model"}}}`
	var core Core
	for _, tc := range []struct{ name, json, code string }{
		{"foreground required", valid, "unavailable"},
		{"owner required", strings.Replace(valid, `"ownerId":"owner"`, `"ownerId":""`, 1), "invalid_argument"},
		{"device required", strings.Replace(valid, `"deviceKeyId":"device"`, `"deviceKeyId":null`, 1), "invalid_argument"},
		{"exact machine form", strings.Replace(valid, `m_aaaaaaaaaaaaaaaaaaaaaaaa`, "unbound", 1), "invalid_argument"},
		{"exact run form", strings.Replace(valid, `run_failed`, "run_", 1), "invalid_argument"},
		{"exact enum", strings.Replace(valid, `FAILURE_KIND_QUOTA`, "QUOTA", 1), "invalid_argument"},
		{"auth failure", strings.Replace(valid, `FAILURE_KIND_QUOTA`, "FAILURE_KIND_AUTH", 1), "invalid_argument"},
		{"refusal", strings.Replace(valid, `FAILURE_KIND_QUOTA`, "FAILURE_KIND_REFUSED", 1), "invalid_argument"},
		{"known locale", strings.Replace(valid, `"en"`, `"unsupported"`, 1), "invalid_argument"},
		{"coded provider only", strings.Replace(valid, `provider-alt`, "her", 1), "invalid_argument"},
		{"visible model token", strings.Replace(valid, `family/model`, `family/\u202Emodel`, 1), "invalid_argument"},
		{"model value required", strings.Replace(valid, `"model":"family/model"`, `"model":null`, 1), "invalid_argument"},
		{"provider options unsupported", strings.Replace(valid, `"model":"family/model"`, `"model":"family/model","options":{}`, 1), "invalid_argument"},
		{"request command id unsupported", strings.Replace(valid, `"locale":"en"`, `"locale":"en","commandId":"client-choice"`, 1), "invalid_argument"},
		{"raw continuation text unsupported", strings.Replace(valid, `"locale":"en"`, `"locale":"en","text":"arbitrary text"`, 1), "invalid_argument"},
		{"offline request unsupported", strings.Replace(valid, `"locale":"en"`, `"locale":"en","queueOffline":true`, 1), "invalid_argument"},
		{"extra envelope property", strings.Replace(valid, `"ownerId"`, `"debug":true,"ownerId"`, 1), "invalid_argument"},
		{"trailing document", valid + ` {}`, "invalid_argument"},
		{"size limit", valid + strings.Repeat(" ", 2048), "invalid_argument"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			data, code, _ := core.recoverAndroidCodingTurn([]byte(tc.json), 0)
			if code != tc.code || data != nil {
				t.Fatalf("got bridge code %q and %d response bytes; want %q", code, len(data), tc.code)
			}
		})
	}
}
