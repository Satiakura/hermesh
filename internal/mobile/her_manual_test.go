package mobile

import (
	"strings"
	"testing"
	"time"
)

func TestAndroidHerAskEveryTimeAcceptsOnlyScope(t *testing.T) {
	c := &Core{}
	const scope = `{"owner":"a","device":"b","machine":"c","connection":"d","session":"e","locale":"en"`
	for _, raw := range []string{
		scope + `,"mode":"bypass-permissions"}`,
		scope + `,"op":{"type":"approval","decision":{"type":"approve_for_session","persist":true}}}`,
		scope + `} {}`,
		strings.Replace(scope, `"connection":"d"`, `"connection":""`, 1) + `}`,
	} {
		if _, code, _ := c.InvokeUnaryJSON("AndroidHerAskEveryTime", []byte(raw), time.Second); code != "invalid_argument" {
			t.Fatalf("accepted an unscoped or forbidden permission input: %s", code)
		}
	}
	if _, code, _ := c.InvokeUnaryJSON("AndroidHerAskEveryTime", []byte(scope+`}`), time.Second); code != "unavailable" {
		t.Fatalf("permission input must fail while paused: %s", code)
	}
}
