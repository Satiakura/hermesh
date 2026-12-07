package mobile

import (
	"log/slog"
	"testing"
	"time"
)

func TestAndroidHerBrowserStatusHasNoNetworkOrWriteArguments(t *testing.T) {
	c, err := StartInProcess(t.TempDir(), slog.New(slog.DiscardHandler))
	if err != nil {
		t.Fatal(err)
	}
	defer c.o.Close()
	defer c.Pause()
	for _, raw := range []string{`{"method":"config/write"}`, `{"url":"https://example.test"}`, `{} {}`} {
		if _, code, _ := c.InvokeUnaryJSON("AndroidHerBrowserStatus", []byte(raw), time.Second); code != "invalid_argument" {
			t.Fatalf("read accepted an arbitrary argument: code=%s", code)
		}
	}
}
