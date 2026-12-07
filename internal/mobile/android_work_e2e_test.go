package mobile

import (
	"context"
	"encoding/json"
	"fmt"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"

	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/machine"
	"github.com/hermeshai/hermesh/internal/workstats"
)

// Read the Android screen's three QueryWork questions from the mobile replica
// after a real paired machine records a fixture turn with known input/output.
func verifyAndroidWorkOverview(t *testing.T, ctx context.Context, core *Core, host *machine.Local, machine, session string) {
	t.Helper()
	const svc = "/hermesh.session.v1.SessionService/"
	// Larger than the preceding scripted turns combined; a stale snapshot cannot pass.
	const input, output = 5419, 1139
	var submitted sessionv1.DispatchMessageResponse
	if err := androidTestJSONCall(core, svc+"DispatchMessage", &sessionv1.DispatchMessageRequest{
		MachineId: machine, SessionId: session, CommandId: "android-work-overview",
		Text: fmt.Sprintf("tokens %d %d", input, output), Intent: sessionv1.DispatchIntent_DISPATCH_INTENT_QUEUE,
	}, &submitted); err != nil {
		t.Fatal(err)
	}
	runID := submitted.GetRun().GetRunId()
	if submitted.GetQueuedOffline() || runID == "" {
		t.Fatal("fixture usage turn must reach the machine")
	}
	var completed time.Time
	for completed.IsZero() {
		var view sessionv1.GetSessionResponse
		err := androidTestJSONCall(core, svc+"GetSession", &sessionv1.GetSessionRequest{
			MachineId: machine, SessionId: session, Compact: true, ItemLimit: 80,
		}, &view)
		if err == nil && !view.GetFromCache() {
			for _, run := range view.GetProjection().GetRuns() {
				if run.GetRunId() == runID && run.GetStatus() == sessionv1.RunStatus_RUN_STATUS_COMPLETED &&
					run.GetCompletedAt() != nil && run.GetUsage().GetInputTokens() == input && run.GetUsage().GetOutputTokens() == output {
					completed = run.GetCompletedAt().AsTime().UTC()
				}
			}
		}
		if completed.IsZero() {
			select {
			case <-ctx.Done():
				t.Fatalf("fixture usage turn did not end with its counts (%v): %v", err, view.GetProjection())
			case <-time.After(50 * time.Millisecond):
			}
		}
	}

	day := completed.Truncate(24 * time.Hour)
	_, whole, err := workstats.Buckets("UTC", day.Format(time.DateOnly), 1, false)
	if err != nil {
		t.Fatal(err)
	}
	// The kernel publishes the committed run before the machine records its
	// work counters. Wait for the counters before starting a fresh replica
	// feed, whose first pull would otherwise take the earlier turn totals
	// and throttle the missing update for a minute.
	for {
		_, counts, _, err := host.CountWork(ctx, workstats.Ask{Whole: whole, TurnsOnly: true})
		recorded := false
		for _, count := range counts {
			recorded = recorded || count.InputTokens >= input && count.OutputTokens >= output
		}
		if err == nil && recorded {
			break
		}
		select {
		case <-ctx.Done():
			t.Fatalf("the machine did not record the fixture work before replication (%v): %v", err, counts)
		case <-time.After(50 * time.Millisecond):
		}
	}

	// Resume the normal replica pull without its live-fetch cooldown, as an
	// Android screen does after the app came back to the foreground.
	core.Pause()
	core.Resume()
	watch := core.OpenJSONStream("Watch", []byte(`{}`))
	stopped := make(chan struct{})
	go func() {
		defer close(stopped)
		for {
			_, done, code, _ := core.NextStreamFrame(watch)
			if done || code != "" {
				return
			}
		}
	}()
	defer func() {
		core.CloseStream(watch)
		<-stopped
	}()
	query := func(body map[string]any) *localv1.QueryWorkResponse {
		t.Helper()
		bytes, err := json.Marshal(body)
		if err != nil {
			t.Fatal(err)
		}
		value, code, problem := core.InvokeUnaryJSON("/hermesh.local.v1.LocalService/QueryWork", bytes, 6*time.Second)
		if code != "" {
			t.Fatalf("QueryWork: %s (%s)", code, problem)
		}
		var response localv1.QueryWorkResponse
		if err := protojson.Unmarshal(value, &response); err != nil {
			t.Fatal(err)
		}
		return &response
	}
	menuRequest := map[string]any{
		"days": 1, "firstDay": day.Format(time.DateOnly), "timeZone": "UTC", "bucket": "WORK_BUCKET_NONE",
		"groupBy": []string{"WORK_DIMENSION_CLIENT", "WORK_DIMENSION_AGENT", "WORK_DIMENSION_MACHINE", "WORK_DIMENSION_PROJECT"},
	}
	const project = "scratch"
	var choice *localv1.WorkGroup
	for choice == nil {
		response := query(menuRequest)
		if len(response.GetSessions()) != 0 || len(response.GetTurns()) != 0 {
			t.Fatal("the filter-menu question should not get per-bucket rows")
		}
		for _, count := range response.GetRangeTurns() {
			group := count.GetGroup()
			if group.GetMachineId() == machine && group.GetProjectId() == project && group.GetClient() != "" &&
				group.GetAgent() != "" && count.GetInputTokens() >= input && count.GetOutputTokens() >= output {
				choice = group
			}
		}
		if choice == nil {
			select {
			case <-ctx.Done():
				t.Fatalf("mobile replica did not record the work for the filter menus: %v", response)
			case <-time.After(100 * time.Millisecond):
			}
		}
	}
	compound := map[string]any{"machineId": machine, "projectId": project, "agent": choice.GetAgent(), "client": choice.GetClient()}
	page := query(map[string]any{
		"days": 1, "firstDay": day.Format(time.DateOnly), "timeZone": "UTC", "bucket": "WORK_BUCKET_HOUR",
		"groupBy": []string{"WORK_DIMENSION_CLIENT", "WORK_DIMENSION_AGENT"}, "filter": compound, "previous": true,
	})
	hour := uint32(completed.Hour())
	hourFound := false
	for _, count := range page.GetTurns() {
		hourFound = hourFound || count.GetBucket() == hour && count.GetInputTokens() >= input && count.GetOutputTokens() >= output
	}
	if len(page.GetRangeSessions()) == 0 || len(page.GetRangeTurns()) != 1 || !hourFound ||
		page.GetRangeTurns()[0].GetInputTokens() < input || page.GetRangeTurns()[0].GetOutputTokens() < output {
		t.Fatalf("compound page filter did not return the expected work: %v", page)
	}
	first := day.AddDate(0, 0, -int(day.Weekday())-17*7)
	weeks := int(day.Sub(first)/(24*time.Hour)) + 1
	heatmap := query(map[string]any{
		"days": weeks, "firstDay": first.Format(time.DateOnly), "timeZone": "UTC", "bucket": "WORK_BUCKET_DAY",
		"filter": compound, "turnsOnly": true,
	})
	dayFound := false
	for _, count := range heatmap.GetTurns() {
		dayFound = dayFound || int(count.GetBucket()) == weeks-1 && count.GetInputTokens() >= input &&
			count.GetOutputTokens() >= output
	}
	if len(heatmap.GetSessions())+len(heatmap.GetRangeSessions()) != 0 || !dayFound {
		t.Fatalf("18-week heatmap did not return the expected turns-only counts: %v", heatmap)
	}
}
