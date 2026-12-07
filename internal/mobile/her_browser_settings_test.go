package mobile

import (
	"testing"
	"time"
)

func TestAndroidHerBrowserSettingsRejectPrivilegeAndGenericEdits(t *testing.T) {
	core := &Core{}
	scope := `{"owner":"owner","device":"device","machine":"machine","locale":"en"`
	for _, tc := range []struct{ rest, want string }{
		{`,"action":"control","expected":"on","value":"off"}`, "unavailable"},
		{`,"action":"default","expected":"extension","value":"builtin"}`, "unavailable"},
		{`,"action":"sitePolicy","expected":"act","value":"ask"}`, "unavailable"},
		{`,"action":"control","expected":"off","value":"on"}`, "invalid_argument"},
		{`,"action":"default","expected":"builtin","value":"extension"}`, "invalid_argument"},
		{`,"action":"sitePolicy","expected":"ask","value":"act"}`, "invalid_argument"},
		{`,"action":"sitePolicy","expected":"ask","value":"navigate"}`, "invalid_argument"},
		{`,"action":"sitePolicy","expected":"deny","value":"ask"}`, "invalid_argument"},
		{`,"action":"sitePolicy","expected":"act","value":"ask","origin":"https://example.test"}`, "invalid_argument"},
		{`,"action":"control","expected":"on","value":"off","key_path":"browser.script_enabled"}`, "invalid_argument"},
		{`,"action":"control","expected":"on","value":"off","layer":"project"}`, "invalid_argument"},
		{`,"action":"control","expected":"unknown","value":"off"}`, "invalid_argument"},
		{`,"action":"control","expected":"on","value":null}`, "invalid_argument"},
		{`,"action":"allow","expected":"on","value":"off"}`, "invalid_argument"},
		{`,"action":"control","expected":"on","value":"off"}{}`, "invalid_argument"},
	} {
		data, code, _ := core.InvokeUnaryJSON("AndroidUpdateHerBrowser", []byte(scope+tc.rest), time.Second)
		if data != nil || code != tc.want {
			t.Errorf("request %s: wanted %s, got %s (%s)", tc.rest, tc.want, code, data)
		}
	}
}
