package mobile

import (
	"strings"
	"testing"
	"time"
)

func TestAndroidHerSkillFileAliasesRejectPathArguments(t *testing.T) {
	core := &Core{}
	target := `{"owner":"owner","device":"device","machine":"machine","locale":"en"`
	ref := `,"ref":"` + strings.Repeat("a", 64) + `"`
	file := `,"fileRef":"` + strings.Repeat("b", 64) + `"`
	for _, tc := range []struct{ method, body, want string }{
		{"AndroidHerSkillFiles", target + ref + `}`, "unavailable"},
		{"AndroidReadHerSkillFile", target + ref + file + `}`, "unavailable"},
		{"AndroidHerSkillFiles", target + `}`, "invalid_argument"},
		{"AndroidHerSkillFiles", target + ref + file + `}`, "invalid_argument"},
		{"AndroidHerSkillFiles", target + ref + `,"fileRef":null}`, "invalid_argument"},
		{"AndroidHerSkillFiles", target + ref + `,"path":"/private"}`, "invalid_argument"},
		{"AndroidReadHerSkillFile", target + ref + `}`, "invalid_argument"},
		{"AndroidReadHerSkillFile", target + ref + `,"fileRef":null}`, "invalid_argument"},
		{"AndroidReadHerSkillFile", target + ref + `,"fileRef":"references/note.md"}`, "invalid_argument"},
		{"AndroidReadHerSkillFile", target + ref + `,"fileRef":"` + strings.Repeat("B", 64) + `"}`, "invalid_argument"},
		{"AndroidReadHerSkillFile", target + ref + file + `,"file":"../../other"}`, "invalid_argument"},
		{"AndroidReadHerSkillFile", target + ref + file + `,"method":"skills/remove"}`, "invalid_argument"},
		{"AndroidReadHerSkillFile", target + ref + file + `}{}`, "invalid_argument"},
	} {
		data, code, _ := core.InvokeUnaryJSON(tc.method, []byte(tc.body), time.Second)
		if code != tc.want || data != nil {
			t.Errorf("%s %s: wanted %s, got %s (%s)", tc.method, tc.body, tc.want, code, data)
		}
	}
}
