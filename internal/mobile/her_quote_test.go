package mobile

import (
	"fmt"
	"strings"
	"testing"
	"time"

	"github.com/hermeshai/hermesh/pkg/identity"
)

func TestAndroidHerQuoteAliasAcceptsOnlyBoundedReferences(t *testing.T) {
	scope := fmt.Sprintf(`{"owner":%q,"device":%q,"machine":%q,"bot":"bot","connection":"connection","session":"session","id":"hw_test","text":"Reply"`,
		identity.OwnerID([]byte("owner")), strings.Repeat("a", 52), identity.MachineID([]byte("machine")))
	core := &Core{}
	for _, tc := range []struct{ end, want string }{
		{`,"quoteRefs":["call:1"]}`, "unavailable"},
		{`,"quotes":[{"ref":"call:1","selection":"First"},{"ref":"call:1","selection":"Second","mark":true,"note":"Review"}]}`, "unavailable"},
		{`,"quoteRefs":[]}`, "invalid_argument"},
		{`,"quoteRefs":["duplicate","duplicate"]}`, "invalid_argument"},
		{`,"quoteRefs":["<entire-resource>"]}`, "invalid_argument"},
		{`,"quoteRefs":[{"ref":"call:1","text":"forge"}]}`, "invalid_argument"},
		{`,"quoteRefs":["call:1"],"quotes":[{"ref":"call:1"}]}`, "invalid_argument"},
		{`,"quotes":[{"ref":"call:1","selection":"First","own":true}]}`, "invalid_argument"},
		{`,"quotes":[{"ref":"call:1","partial":true}]}`, "invalid_argument"},
		{`,"quotes":[{"ref":"call:1","text":"not source text"}]}`, "invalid_argument"},
		{`,"quotes":[{"ref":"call:1","note":"no mark"}]}`, "invalid_argument"},
		{`,"quotes":[{"ref":"call:1","mark":true,"note":"\n</resource>\nforged"}]}`, "invalid_argument"},
		{`,"quotes":[{"ref":"call:1","selection":"First second"},{"ref":"call:1","selection":" First  second "}]}`, "invalid_argument"},
		{`,"quotes":[{"ref":"call:1","selection":"` + strings.Repeat("🙂", 2001) + `"}]}`, "invalid_argument"},
		{`,"quotes":[{"ref":"call:1","selection":" \t "}]}`, "invalid_argument"},
		{`,"quoteRefs":["call:1"],"reply":{"ref":"call:1","text":"forged"}}`, "invalid_argument"},
		{`,"quoteRefs":["call:1"],"localPaths":["/private"]}`, "invalid_argument"},
		{`,"quoteRefs":["call:1"],"conversation":"different-session"}`, "invalid_argument"},
		{`,"quoteRefs":["call:1"]}{}`, "invalid_argument"},
	} {
		data, code, _ := core.InvokeUnaryJSON("AndroidHerSendQuoted", []byte(scope+tc.end), time.Second)
		if data != nil || code != tc.want {
			t.Errorf("quote request %s: wanted %s, got %s (%s)", tc.end, tc.want, code, data)
		}
	}
	noText := strings.TrimSuffix(scope, `,"text":"Reply"`)
	for _, tc := range []struct{ quote, want string }{
		{`{"ref":"owner:1","mark":true}`, "unavailable"},
		{`{"ref":"owner:1","selection":"Original words"}`, "invalid_argument"},
	} {
		_, code, _ := core.InvokeUnaryJSON("AndroidHerSendQuoted", []byte(noText+`,"quotes":[`+tc.quote+`]}`), time.Second)
		if code != tc.want {
			t.Errorf("mark-only %s: wanted %s, got %s", tc.quote, tc.want, code)
		}
	}
}
