package mobile

import (
	"strings"
	"testing"
	"time"
)

func TestAndroidHerRoutineStopRejectsExtraOperationsAndMissingScope(t *testing.T) {
	core := &Core{}
	valid := `{"owner":"owner","device":"device","machine":"machine","bot":"bot","routine":"task","connection":"stream","locale":"en"}`
	for _, body := range []string{
		strings.Replace(valid, `"routine":"task",`, "", 1),
		strings.Replace(valid, `"connection":"stream",`, "", 1),
		strings.Replace(valid, `"routine":"task"`, `"routine":42`, 1),
		valid + `{}`,
		strings.TrimSuffix(valid, "}") + `,"run_id":"a-run"}`,
		strings.TrimSuffix(valid, "}") + `,"force":true}`,
		strings.TrimSuffix(valid, "}") + `,"enabled":false}`,
		strings.TrimSuffix(valid, "}") + `,"method":"bots/routine_set_enabled"}`,
	} {
		if reply, code, message := core.InvokeUnaryJSON("AndroidHerRoutineStop", []byte(body), time.Second); code != "invalid_argument" || reply != nil {
			t.Fatalf("unsafely accepted %s: %s %s %s", body, reply, code, message)
		}
	}
	if reply, code, message := core.InvokeUnaryJSON("AndroidHerRoutineStop", []byte(valid), time.Second); code != "unavailable" || reply != nil {
		t.Fatalf("paused core accepted a stop: %s %s %s", reply, code, message)
	}
}
