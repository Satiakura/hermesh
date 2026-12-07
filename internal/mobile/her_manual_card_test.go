package mobile

import (
	"strings"
	"testing"
)

func TestAndroidHerManualCardAliasesRequireExactScopeAndForeground(t *testing.T) {
	const review = "AndroidReviewHerBrowserManualDefer"
	const decline = "AndroidDeferHerBrowserManual"
	const scope = `{"owner":"o_aaaaaaaaaaaaaaaaaaaaaaaa","device":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","machine":"m_aaaaaaaaaaaaaaaaaaaaaaaa","bot":"her","session":"her-main","connection":"held-chat","card":"c_ab1234xyzt"`
	digest := `,"digest":"` + strings.Repeat("a", 64) + `"`
	var core Core
	for _, tc := range []struct{ name, method, json, code string }{
		{"review needs foreground", review, scope + "}", "unavailable"},
		{"decline needs foreground", decline, scope + digest + "}", "unavailable"},
		{"review rejects digest", review, scope + digest + "}", "invalid_argument"},
		{"card ID bound", review, strings.Replace(scope, "c_ab1234xyzt", "../other", 1) + "}", "invalid_argument"},
		{"connection required", review, strings.Replace(scope, "held-chat", "", 1) + "}", "invalid_argument"},
		{"decline review required", decline, scope + "}", "invalid_argument"},
		{"digest is exact lower hex", decline, scope + `,"digest":"` + strings.Repeat("A", 64) + `"}`, "invalid_argument"},
		{"never accepts URL", decline, scope + digest + `,"url":"https://accounts.example.test"}`, "invalid_argument"},
		{"never accepts fields", decline, scope + digest + `,"values":{"email":"synthetic" }}`, "invalid_argument"},
		{"never accepts browser commands", review, scope + `,"method":"unknown"}`, "invalid_argument"},
		{"one envelope", review, scope + "}{}", "invalid_argument"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			data, code, _ := core.InvokeUnaryJSON(tc.method, []byte(tc.json), 0)
			if code != tc.code || len(data) != 0 {
				t.Fatalf("expected %s and no payload, received %s and %d bytes", tc.code, code, len(data))
			}
		})
	}
}
