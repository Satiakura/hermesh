package owner

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/internal/herhost"
	"github.com/hermeshai/hermesh/pkg/identity"
)

type androidPermissionModeSide struct {
	androidMemoryClearSide
	mode            string
	ackWithoutWrite bool
	changed         int
}

func (s *androidPermissionModeSide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var fields map[string]string
	bad := connect.NewError(connect.CodeFailedPrecondition, errors.New("unexpected permission mode fixture operation"))
	call := req.GetRequest()
	if req.GetConnectionId() != "fixture-memory-connection" || json.Unmarshal(call.GetParams(), &fields) != nil ||
		fields["bot_id"] != "bot-memory" || fields["session_id"] != "fixture-memory-session" {
		return nil, bad
	}
	reply := map[string]string{"session_id": fields["session_id"], "private": "fixture-private-daemon-data"}
	switch call.GetMethod() {
	case herhost.HerPermissionModeReadMethod:
		if len(fields) != 2 {
			return nil, bad
		}
		s.reads++
		reply["mode"] = s.mode
	case herhost.HerPermissionModeAskMethod:
		s.writes++
		if len(fields) != 3 || !herhost.ValidHerPermissionMode(fields["expected_mode"]) || fields["expected_mode"] == "manual" {
			return nil, bad
		}
		if fields["expected_mode"] != s.mode {
			return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("fixture-private-daemon-data"))
		}
		reply["mode"], reply["previous_mode"] = "manual", s.mode
		if !s.ackWithoutWrite {
			s.mode = "manual"
			s.changed++
		}
	default:
		return nil, bad
	}
	raw, err := json.Marshal(reply)
	if err != nil {
		return nil, err
	}
	return &herv1.CallResponse{Response: &herv1.Response{Result: raw}}, nil
}

func TestAndroidHerPermissionModeReadsCurrentAndOnlyReducesTLS(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
	defer cancel()
	side := &androidPermissionModeSide{mode: "auto"}
	d, joined := androidWebSearchRelay(t, ctx, side)
	o := d.owner()
	lease, pause := context.WithCancel(ctx)
	defer pause()
	opened, ended := make(chan string, 1), make(chan error, 1)
	go func() {
		ended <- o.HerOpen(WithMobileHerHistory(lease), joined.Machine, &herv1.OpenRequest{Setup: []*herv1.Request{
			{Method: "bots/open", Params: []byte(`{"bot_id":"bot-memory"}`)},
		}}, func(event *herv1.OpenEvent) error {
			if attached := event.GetOpened(); attached != nil {
				opened <- attached.GetConnectionId()
			}
			return nil
		})
	}()
	target := MobileHerReviewTarget{Owner: joined.Owner, Device: joined.Device, Machine: joined.Machine,
		Bot: "bot-memory", Session: "fixture-memory-session"}
	select {
	case target.Connection = <-opened:
	case err := <-ended:
		t.Fatalf("could not attach to the exact conversation: %v", err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	for _, change := range []func(*MobileHerReviewTarget){
		func(s *MobileHerReviewTarget) { s.Owner = identity.OwnerID([]byte("other owner")) },
		func(s *MobileHerReviewTarget) { s.Device = strings.Repeat("z", 52) },
		func(s *MobileHerReviewTarget) { s.Machine = identity.MachineID([]byte("other machine")) },
		func(s *MobileHerReviewTarget) { s.Bot = "other-bot" },
		func(s *MobileHerReviewTarget) { s.Session = "other-session" },
		func(s *MobileHerReviewTarget) { s.Connection = "other-connection" },
	} {
		wrong := target
		change(&wrong)
		if _, err := d.ReadMobileHerPermissionMode(ctx, lease, wrong); connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("a different attachment could read the status: %v", err)
		}
		if _, err := d.RestoreMobileHerPermissionMode(ctx, lease, wrong, "auto"); connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("a different attachment could change the status: %v", err)
		}
	}
	for _, invalid := range []string{"", "manual", "unrecognized"} {
		if _, err := d.RestoreMobileHerPermissionMode(ctx, lease, target, invalid); connect.CodeOf(err) != connect.CodeInvalidArgument {
			t.Fatalf("invalid reduction was not rejected locally: %v", err)
		}
	}
	side.mu.Lock()
	leaked := side.reads != 0 || side.writes != 0
	side.mu.Unlock()
	if leaked {
		t.Fatal("unscoped permission requests reached the signed host")
	}

	set := func(mode string, falseAck bool) {
		side.mu.Lock()
		defer side.mu.Unlock()
		side.mode, side.ackWithoutWrite = mode, falseAck
	}
	check := func(got *MobileHerPermissionStatus, err error, mode, previous string) {
		t.Helper()
		if err != nil || got == nil || got.Bot != target.Bot || got.Session != target.Session ||
			got.Mode != mode || got.PreviousMode != previous {
			t.Fatalf("expected exact mode %q (previous %q): got %v, %v", mode, previous, got, err)
		}
		raw, err := json.Marshal(got)
		if err != nil || strings.Contains(string(raw), "fixture-private-daemon-data") {
			t.Fatal("raw daemon fields leaked into the Android projection")
		}
	}
	for _, current := range []string{"manual", "accept-edits", "auto", "bypass-permissions"} {
		set(current, false)
		got, err := d.ReadMobileHerPermissionMode(ctx, lease, target)
		check(got, err, current, "")
	}

	set("accept-edits", false)
	if _, err := d.RestoreMobileHerPermissionMode(ctx, lease, target, "auto"); connect.CodeOf(err) != connect.CodeFailedPrecondition ||
		strings.Contains(err.Error(), "fixture-private-daemon-data") {
		t.Fatalf("a stale expected mode was accepted or leaked daemon details: %v", err)
	}
	set("auto", true)
	if _, err := d.RestoreMobileHerPermissionMode(ctx, lease, target, "auto"); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("a successful acknowledgement without a matching readback was trusted: %v", err)
	}
	for _, current := range []string{"accept-edits", "auto", "bypass-permissions"} {
		set(current, false)
		got, err := d.RestoreMobileHerPermissionMode(ctx, lease, target, current)
		check(got, err, "manual", current)
	}
	if _, err := d.RestoreMobileHerPermissionMode(ctx, lease, target, "bypass-permissions"); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("a reduction using the previous permissive state was replayed: %v", err)
	}
	pause()
	select {
	case <-ended:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	if _, err := d.RestoreMobileHerPermissionMode(ctx, lease, target, "auto"); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("a closed attachment could change permissions: %v", err)
	}
	rows, err := o.st.herWaiting(target.Machine, target.Bot)
	side.mu.Lock()
	defer side.mu.Unlock()
	if err != nil || len(rows) != 0 || side.mode != "manual" || side.reads != 8 || side.writes != 6 || side.changed != 3 {
		t.Fatalf("unexpected Her mode/read/write results or queued operation: mode=%q, reads=%d, writes=%d, changed=%d (%v)",
			side.mode, side.reads, side.writes, side.changed, err)
	}
}
