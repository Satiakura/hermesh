package mobile

import (
	"strings"
	"testing"
	"time"
)

func TestAndroidHerRefreshProviderRequiresExactForegroundScope(t *testing.T) {
	c := &Core{}
	const scope = `{"owner":"o_aaaaaaaaaaaaaaaaaaaaaaaa","device":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","machine":"m_cccccccccccccccccccccccc","locale":"en"`
	ref := `,"refreshRef":"` + strings.Repeat("a", 64) + `"`
	for _, raw := range []string{
		scope + `}`, scope + `,"refreshRef":"` + strings.Repeat("A", 64) + `"}`, scope + `,"refreshRef":"nope"}`,
		scope + ref + `,"provider":"other"}`, scope + ref + `,"catalog":true}`, scope + ref + `,"exact":false}`,
		scope + ref + `,"url":"https://example.invalid"}`, scope + ref + `,"key":"secret"}`, scope + ref + `} {}`,
	} {
		if _, code, _ := c.InvokeUnaryJSON("AndroidHerRefreshProvider", []byte(raw), time.Second); code != "invalid_argument" {
			t.Fatalf("provider refresh accepted a missing selector or caller-selected target/action: %s", code)
		}
	}
	if _, code, _ := c.InvokeUnaryJSON("AndroidHerRefreshProvider", []byte(scope+ref+`}`), time.Second); code != "unavailable" {
		t.Fatalf("provider refresh must fail while paused: %s", code)
	}
}
