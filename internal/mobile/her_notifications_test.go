package mobile

import "testing"

func TestAndroidHerNotificationsOnlyAcceptsTypedPreference(t *testing.T) {
	core := new(Core)
	for _, input := range []string{
		`{"muted":"true"}`,
		`{"muted":null}`,
		`{"muted":true,"name":"other"}`,
		`{"muted":false,"pinned":true}`,
		`{"muted":true,"method":"bots/delete"}`,
		`{"muted":true} {"muted":false}`,
	} {
		if _, code, _ := core.InvokeUnaryJSON("AndroidHerNotifications", []byte(input), 0); code != "invalid_argument" {
			t.Fatalf("unexpected Android notification mutation passed the bridge: %s (%s)", input, code)
		}
	}
}
