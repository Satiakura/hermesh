package mobile

import (
	"testing"
	"time"
)

func TestAndroidHerDeliverySeenAcceptsOnlyExactReadScope(t *testing.T) {
	core := &Core{}
	prefix := `{"owner":"owner","device":"device","machine":"machine","bot":"her"`
	for _, suffix := range []string{`}`, `,"seq":0}`, `,"seq":-2}`, `,"seq":"3"}`, `,"seq":3.5}`,
		`,"seq":3,"latest":15}`, `,"seq":3,"intent":"markAll"}`, `,"seq":3} {}`} {
		if _, code, _ := core.InvokeUnaryJSON("AndroidMarkHerDeliveriesSeen", []byte(prefix+suffix), time.Second); code != "invalid_argument" {
			t.Errorf("invalid read scope %s returned %q", suffix, code)
		}
	}
	if _, code, _ := core.InvokeUnaryJSON("AndroidMarkHerDeliveriesSeen", []byte(prefix+`,"seq":3}`), time.Second); code != "unavailable" {
		t.Errorf("mark can only run in a foreground workspace, got %q", code)
	}
}
