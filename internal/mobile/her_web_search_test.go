package mobile

import (
	"testing"
	"time"
)

func TestAndroidHerWebSearchRejectsUntypedSettings(t *testing.T) {
	core := &Core{}
	target := `{"owner":"owner","device":"device","machine":"machine","locale":"en"`
	for _, tc := range []struct{ method, body, want string }{
		{"AndroidHerWebSearchStatus", target + `}`, "unavailable"},
		{"AndroidSetHerWebSearchEnabled", target + `,"enabled":false}`, "unavailable"},
		{"AndroidSetHerWebSearchProvider", target + `,"source":"brave","enabled":false}`, "unavailable"},
		{"AndroidMoveHerWebSearchProvider", target + `,"source":"brave","direction":"up"}`, "unavailable"},
		{"AndroidTestHerWebSearchProvider", target + `,"source":"brave"}`, "unavailable"},
		{"AndroidHerWebSearchStatus", `{"owner":"owner","device":"device"}`, "invalid_argument"},
		{"AndroidHerWebSearchStatus", target + `,"source":"brave"}`, "invalid_argument"},
		{"AndroidSetHerWebSearchEnabled", target + `,"enabled":null}`, "invalid_argument"},
		{"AndroidSetHerWebSearchEnabled", target + `,"enabled":"false"}`, "invalid_argument"},
		{"AndroidSetHerWebSearchProvider", target + `,"enabled":true}`, "invalid_argument"},
		{"AndroidSetHerWebSearchProvider", target + `,"source":"brave","enabled":true,"key_path":"tools.policy"}`, "invalid_argument"},
		{"AndroidSetHerWebSearchProvider", target + `,"source":"brave","enabled":true,"edits":[]}`, "invalid_argument"},
		{"AndroidMoveHerWebSearchProvider", target + `,"source":"brave","direction":"top"}`, "invalid_argument"},
		{"AndroidMoveHerWebSearchProvider", target + `,"source":"brave","direction":"up","enabled":true}`, "invalid_argument"},
		{"AndroidTestHerWebSearchProvider", target + `,"source":"https://example.invalid"}`, "invalid_argument"},
		{"AndroidTestHerWebSearchProvider", target + `,"source":"brave","query":"custom"}`, "invalid_argument"},
		{"AndroidTestHerWebSearchProvider", target + `,"source":"brave","key":"secret"}`, "invalid_argument"},
		{"AndroidTestHerWebSearchProvider", target + `,"source":"brave","method":"config/write"}`, "invalid_argument"},
		{"AndroidTestHerWebSearchProvider", target + `,"source":"brave"}{}`, "invalid_argument"},
	} {
		data, code, _ := core.InvokeUnaryJSON(tc.method, []byte(tc.body), time.Second)
		if code != tc.want || data != nil {
			t.Errorf("%s %s: wanted %s, got %s (%s)", tc.method, tc.body, tc.want, code, data)
		}
	}
}
