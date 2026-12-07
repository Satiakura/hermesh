package mobile

import (
	"context"
	"encoding/json"
	"strings"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

// The Java client sends plain text and MessageQuote fields; the execution
// machine owns formatting and the session records the same structure.
func verifyAndroidSessionQuotes(t *testing.T, ctx context.Context, core *Core, machine, session string) {
	t.Helper()
	const service = "/hermesh.session.v1.SessionService/"
	wait := func(check func(*sessionv1.SessionProjection) bool) {
		t.Helper()
		for {
			var get sessionv1.GetSessionResponse
			err := androidTestJSONCall(core, service+"GetSession",
				&sessionv1.GetSessionRequest{MachineId: machine, SessionId: session, Compact: true, ItemLimit: 80}, &get)
			if err == nil && !get.GetFromCache() && check(get.GetProjection()) {
				return
			}
			select {
			case <-ctx.Done():
				t.Fatalf("quote conversation did not reach expected state (%v): %v", err, get.GetProjection())
			case <-time.After(50 * time.Millisecond):
			}
		}
	}
	var source *sessionv1.TurnItem
	wait(func(projection *sessionv1.SessionProjection) bool {
		for _, item := range projection.GetItems() {
			if item.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_ASSISTANT_MESSAGE && strings.TrimSpace(item.GetText()) != "" {
				source = item
			}
		}
		return source != nil && projection.GetSession().GetActiveRunId() == ""
	})
	selected := []rune(strings.TrimSpace(source.GetText()))
	if len(selected) > 12 {
		selected = selected[:12]
	}
	words := strings.TrimSpace(string(selected))
	send := func(commandID, text string, marked bool) *sessionv1.Run {
		t.Helper()
		note := ""
		if marked {
			note = "What about landscape?"
		}
		body, err := json.Marshal(map[string]any{
			"machineId": machine, "sessionId": session, "commandId": commandID, "text": text,
			"locale": "en-US", "quotes": []map[string]any{{
				"itemId": source.GetItemId(), "own": false, "text": words,
				"partial": true, "note": note, "mark": marked,
			}},
		})
		if err != nil {
			t.Fatal(err)
		}
		value, code, problem := core.InvokeUnaryJSON(service+"DispatchMessage", body, 10*time.Second)
		if code != "" {
			t.Fatalf("DispatchMessage with quotes: %s (%s)", code, problem)
		}
		var reply sessionv1.DispatchMessageResponse
		if err := protojson.Unmarshal(value, &reply); err != nil {
			t.Fatal(err)
		}
		run := reply.GetRun()
		if reply.GetQueuedOffline() || run.GetRunId() == "" || run.GetPrompt() != text ||
			len(run.GetQuotes()) != 1 || run.GetQuotes()[0].GetNote() != note || run.GetQuotes()[0].GetMark() != marked {
			t.Fatalf("machine did not retain quote structure: %v", &reply)
		}
		return run
	}
	reply := send("android-fixture-quote", "echo-prompt", false)
	wait(func(projection *sessionv1.SessionProjection) bool {
		var userItem, assistantItem bool
		for _, item := range projection.GetItems() {
			if item.GetRunId() != reply.GetRunId() {
				continue
			}
			switch item.GetKind() {
			case sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE:
				quotes := item.GetQuotes()
				userItem = item.GetText() == "echo-prompt" && len(quotes) == 1 &&
					quotes[0].GetItemId() == source.GetItemId() && quotes[0].GetText() == words && quotes[0].GetPartial()
			case sessionv1.TurnItemKind_TURN_ITEM_KIND_ASSISTANT_MESSAGE:
				assistantItem = strings.HasPrefix(item.GetText(), "echo-prompt\n\n[Replying to this part of your earlier message:]\n> ")
			}
		}
		return userItem && assistantItem && projection.GetSession().GetActiveRunId() == ""
	})
	mark := send("android-fixture-mark", "", true)
	wait(func(projection *sessionv1.SessionProjection) bool {
		for _, item := range projection.GetItems() {
			quotes := item.GetQuotes()
			if item.GetRunId() == mark.GetRunId() && item.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE &&
				item.GetText() == "" && len(quotes) == 1 && quotes[0].GetMark() && quotes[0].GetNote() == "What about landscape?" {
				return true
			}
		}
		return false
	})
}
