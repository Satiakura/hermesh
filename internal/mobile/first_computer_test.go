package mobile

import (
	"strings"
	"testing"
	"time"
)

func TestAndroidCheckFirstComputerRequiresForegroundScope(t *testing.T) {
	core := &Core{}
	scope := `{"owner":"o_aaaaaaaaaaaaaaaaaaaaaaaa","device":"` + strings.Repeat("b", 52) + `"}`
	for _, input := range []string{
		`{}`, `{"owner":"o_aaaaaaaaaaaaaaaaaaaaaaaa"}`, scope + `{}`,
		strings.TrimSuffix(scope, "}") + `,"machine":"some-machine"}`,
		strings.TrimSuffix(scope, "}") + `,"hasMachine":false}`,
	} {
		if _, code, _ := core.InvokeUnaryJSON("AndroidCheckFirstComputer", []byte(input), time.Second); code != "invalid_argument" {
			t.Errorf("unscoped inventory or client-supplied result was not rejected: %q", code)
		}
	}
	if _, code, _ := core.InvokeUnaryJSON("AndroidCheckFirstComputer", []byte(scope), time.Second); code != "unavailable" {
		t.Fatalf("a paused workspace was treated as a known inventory: %q", code)
	}
}
