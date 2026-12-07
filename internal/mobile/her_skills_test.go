package mobile

import (
	"strings"
	"testing"
	"time"
)

func TestAndroidHerSkillAliasesRejectFilePathsAndOtherOperations(t *testing.T) {
	core := &Core{}
	target := `{"owner":"owner","device":"device","machine":"machine","locale":"en"`
	ref := `,"ref":"` + strings.Repeat("a", 64) + `"`
	for _, tc := range []struct{ method, body, want string }{
		{"AndroidHerSkills", target + `}`, "unavailable"},
		{"AndroidReadHerSkill", target + ref + `}`, "unavailable"},
		{"AndroidHerSkills", target + `,"cwd":"/private"}`, "invalid_argument"},
		{"AndroidHerSkills", target + ref + `}`, "invalid_argument"},
		{"AndroidReadHerSkill", target + `}`, "invalid_argument"},
		{"AndroidReadHerSkill", target + `,"ref":"/private/skill"}`, "invalid_argument"},
		{"AndroidReadHerSkill", target + ref + `,"path":"/private/skill"}`, "invalid_argument"},
		{"AndroidReadHerSkill", target + ref + `,"file":"script.sh"}`, "invalid_argument"},
		{"AndroidReadHerSkill", target + ref + `,"method":"skills/install"}`, "invalid_argument"},
		{"AndroidSetHerSkillEnabled", target + ref + `,"expectedEnabled":true,"enabled":false}`, "unavailable"},
		{"AndroidSetHerSkillEnabled", target + ref + `,"expectedEnabled":false,"enabled":true}`, "unavailable"},
		{"AndroidSetHerSkillEnabled", target + ref + `,"enabled":true}`, "invalid_argument"},
		{"AndroidSetHerSkillEnabled", target + ref + `,"expectedEnabled":true,"enabled":true}`, "invalid_argument"},
		{"AndroidSetHerSkillEnabled", target + ref + `,"expectedEnabled":null,"enabled":true}`, "invalid_argument"},
		{"AndroidSetHerSkillEnabled", target + ref + `,"path":"/private/skill","expectedEnabled":true,"enabled":false}`, "invalid_argument"},
		{"AndroidSetHerSkillEnabled", target + `,"expectedEnabled":true,"enabled":false}`, "invalid_argument"},
		{"AndroidRemoveHerSkill", target + ref + `}`, "unavailable"},
		{"AndroidRemoveHerSkill", target + `}`, "invalid_argument"},
		{"AndroidRemoveHerSkill", target + ref + `,"path":"/private/skill"}`, "invalid_argument"},
		{"AndroidRemoveHerSkill", target + ref + `,"permanent":true}`, "invalid_argument"},
	} {
		data, code, _ := core.InvokeUnaryJSON(tc.method, []byte(tc.body), time.Second)
		if code != tc.want || data != nil {
			t.Errorf("%s %s: wanted %s, got %s (%s)", tc.method, tc.body, tc.want, code, data)
		}
	}
}
