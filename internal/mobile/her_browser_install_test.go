package mobile

import (
	"context"
	"testing"
	"time"
)

func TestAndroidHerBrowserInstallRequiresExactConfirmationAndForeground(t *testing.T) {
	var c Core
	const scope = `{"owner":"owner","device":"device","machine":"machine"`
	for _, raw := range []string{
		scope + `}`, scope + `,"confirmed":false}`, scope + `,"confirmed":"true"}`,
		scope + `,"confirmed":true,"url":"https://fixture.invalid"}`,
		scope + `,"confirmed":true,"path":"/fixture"}`,
		scope + `,"confirmed":true,"method":"config/write"}`,
		scope + `,"confirmed":true} {}`,
	} {
		if _, code, _ := c.InvokeUnaryJSON("AndroidInstallHerBrowser", []byte(raw), time.Second); code != "invalid_argument" {
			t.Fatalf("invalid install input was admitted: %s", code)
		}
	}
	const confirmed = scope + `,"confirmed":true}`
	if _, code, _ := c.InvokeUnaryJSON("AndroidInstallHerBrowser", []byte(confirmed), time.Second); code != "unavailable" {
		t.Fatalf("a paused app admitted an install: %s", code)
	}
	c.cancel = func() {}
	c.foregroundLease = context.Background()
	c.herBrowserInstalling = true
	if _, code, _ := c.InvokeUnaryJSON("AndroidInstallHerBrowser", []byte(confirmed), time.Second); code != "failed_precondition" {
		t.Fatalf("a concurrent app request could start a duplicate install: %s", code)
	}
}
