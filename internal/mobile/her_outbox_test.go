package mobile

import (
	"strings"
	"testing"
	"time"
)

func TestAndroidHerOutboxDiscardRequiresExactScopeAndForeground(t *testing.T) {
	core := &Core{}
	const valid = `{"owner":"owner","device":"device","machine":"machine","bot":"bot","conversation":"","id":"hw_message"}`
	for _, body := range []string{
		strings.Replace(valid, `"conversation":"",`, "", 1),
		strings.Replace(valid, `"conversation":""`, `"conversation":null`, 1),
		strings.Replace(valid, `"bot":"bot",`, "", 1),
		strings.Replace(valid, `"id":"hw_message"`, `"id":42`, 1),
		strings.TrimSuffix(valid, "}") + `,"method":"session/op"}`,
		valid + `{}`,
	} {
		if reply, code, msg := core.InvokeUnaryJSON("AndroidDiscardHerWaiting", []byte(body), time.Second); reply != nil || code != "invalid_argument" {
			t.Fatalf("accepted unscoped discard %s: %s %s %s", body, reply, code, msg)
		}
	}
	if reply, code, msg := core.InvokeUnaryJSON("AndroidDiscardHerWaiting", []byte(valid), time.Second); reply != nil || code != "unavailable" {
		t.Fatalf("paused core accepted discard: %s %s %s", reply, code, msg)
	}
}
