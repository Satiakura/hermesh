package mobile

import (
	"strings"
	"testing"
	"time"
)

func TestAndroidHerSubAgentStopAcceptsOnlyExactForegroundScope(t *testing.T) {
	const alias = "AndroidStopHerSubAgentTask"
	core := &Core{}
	body := `{"owner":"o_aaaaaaaaaaaaaaaaaaaaaaaa","device":"` + strings.Repeat("b", 52) +
		`","machine":"m_aaaaaaaaaaaaaaaaaaaaaaaa","bot":"her","session":"real-session","connection":"live-stream"` +
		`,"agent":"019374e5-01aa-71e3-921a-7fedcba98765","task":"t37"}`
	for _, bad := range []string{
		strings.Replace(body, `"t37"`, `"t0"`, 1),
		strings.Replace(body, `"t37"`, `"t4294967296"`, 1),
		strings.Replace(body, `"019374e5-01aa-71e3-921a-7fedcba98765"`, `"delegate"`, 1),
		strings.Replace(body, `,"connection":"live-stream"`, "", 1),
		strings.TrimSuffix(body, "}") + `,"op":{"type":"interrupt"}}`,
		strings.TrimSuffix(body, "}") + `,"command":"unrelated text"}`,
	} {
		if _, code, _ := core.InvokeUnaryJSON(alias, []byte(bad), time.Second); code != "invalid_argument" {
			t.Errorf("accepted an invalid exact stop: %q", code)
		}
	}
	if _, code, _ := core.InvokeUnaryJSON(alias, []byte(body), time.Second); code != "unavailable" {
		t.Fatalf("an exact request must still require an active foreground profile: %q", code)
	}
}
