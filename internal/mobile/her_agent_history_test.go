package mobile

import (
	"io"
	"log/slog"
	"net/http"
	"strings"
	"testing"
	"time"
)

func TestAndroidHerAgentHistoryRejectsExtraFieldsAndPausedCore(t *testing.T) {
	c := &Core{}
	const target = `{"owner":"o","device":"d","machine":"m","bot":"b","session":"s","connection":"c","agent":"a","before":"a/i4"`
	for _, raw := range []string{
		target + `,"method":"session/op"}`, target + `,"limit":3000}`, target + `} {}`,
		`{"owner":"o","device":"d","machine":"m","bot":"b","session":"s","agent":"a","before":"a/i4"}`,
	} {
		if _, code, _ := c.InvokeUnaryJSON("AndroidHerAgentHistory", []byte(raw), time.Second); code != "invalid_argument" {
			t.Fatalf("unscoped or arbitrary history fields were accepted: %s", code)
		}
	}
	if _, code, _ := c.InvokeUnaryJSON("AndroidHerAgentHistory", []byte(target+`}`), time.Second); code != "unavailable" {
		t.Fatalf("history was accepted from a paused workspace: %s", code)
	}
}

func TestAndroidHerAgentHistoryStreamEndsOnPauseAndProfileChange(t *testing.T) {
	core, err := StartInProcess(t.TempDir(), slog.New(slog.DiscardHandler))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(core.o.Close)
	t.Cleanup(core.Pause)
	started := make(chan string, 3)
	core.handler = http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == localServicePrefix+"SwitchProfile" {
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{}`))
			return
		}
		body, _ := io.ReadAll(r.Body)
		started <- string(body)
		<-r.Context().Done()
	})
	open := func(method string) int64 {
		t.Helper()
		id := core.OpenJSONStream("HerOpen", []byte(`{"machineId":"fixture","open":{"setup":[{"method":"`+method+`"}]}}`))
		select {
		case seen := <-started:
			if !strings.Contains(seen, method) {
				t.Fatalf("wrong stream %q", seen)
			}
		case <-time.After(2 * time.Second):
			t.Fatalf("the %s stream did not start", method)
		}
		t.Cleanup(func() { core.CloseStream(id) })
		return id
	}
	closed := func(id int64) bool {
		core.streamsMu.Lock()
		defer core.streamsMu.Unlock()
		return core.streams[id] == nil
	}
	subscription := open("bots/subscribe")
	old := open("bots/open")
	core.Pause()
	if !closed(old) || closed(subscription) {
		t.Fatal("pause should release only the sub-agent history conversation stream")
	}
	paused := core.OpenJSONStream("HerOpen", []byte(`{"machineId":"fixture","open":{"setup":[{"method":"bots/open"}]}}`))
	if _, _, code, _ := core.NextStreamFrame(paused); code != "unavailable" {
		t.Fatalf("a stream opened during pause: %s", code)
	}
	core.Resume()
	if _, done, _, _ := core.NextStreamFrame(old); !done {
		t.Fatal("a previous handle survived pause and resume")
	}
	replacement := open("bots/open")
	if _, code, msg := core.InvokeUnaryJSON("SwitchProfile", []byte(`{"id":"fixture"}`), time.Second); code != "" {
		t.Fatalf("fixture profile switch: %s (%s)", code, msg)
	}
	if !closed(replacement) || closed(subscription) {
		t.Fatal("a profile change left a conversation stream usable or closed a separate subscription")
	}
}
