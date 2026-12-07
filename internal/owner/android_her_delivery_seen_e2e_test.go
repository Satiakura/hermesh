package owner

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"sync"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	"github.com/hermeshai/hermesh/pkg/identity"
)

type androidHerDeliverySeenHost struct {
	herv1connect.UnimplementedHerServiceHandler
	mu             sync.Mutex
	latest, seen   int64
	reads          int
	writes         []int64
	ackWithoutMark bool
}

func (s *androidHerDeliverySeenHost) Call(_ context.Context, call *herv1.CallRequest) (*herv1.CallResponse, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var input struct {
		Bot   string `json:"bot_id"`
		Limit int    `json:"limit"`
		Seq   int64  `json:"seq"`
	}
	bad := connect.NewError(connect.CodeFailedPrecondition, errors.New("unexpected delivery scope"))
	request := call.GetRequest()
	if call.GetConnectionId() != "" || json.Unmarshal(request.GetParams(), &input) != nil || input.Bot != "her-delivery" {
		return nil, bad
	}
	var body []byte
	switch request.GetMethod() {
	case "deliveries/list":
		if input.Limit != 1 || input.Seq != 0 {
			return nil, bad
		}
		s.reads++
		body, _ = json.Marshal(map[string]any{"seen": s.seen, "files": []any{
			map[string]any{"versions": []any{map[string]any{"seq": s.latest, "path": "not part of the receipt"}}},
		}})
	case "deliveries/seen":
		if input.Limit != 0 || input.Seq <= 0 || input.Seq > s.latest {
			return nil, bad
		}
		s.writes = append(s.writes, input.Seq)
		if !s.ackWithoutMark && input.Seq > s.seen {
			s.seen = input.Seq
		}
		body = []byte("{}")
	default:
		return nil, bad
	}
	return &herv1.CallResponse{Response: &herv1.Response{Result: body}}, nil
}

func TestAndroidHerDeliverySeenUsesScopedWatermarkReadbackTLS(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
	defer cancel()
	host := &androidHerDeliverySeenHost{latest: 40, seen: 20}
	d, joined := androidWebSearchRelay(t, ctx, host)
	db := d.owner().st
	if _, err := db.db.Exec(`INSERT INTO her_bots(machine_id,bot) VALUES(?,?)`, joined.Machine, []byte(`{"id":"her-delivery"}`)); err != nil {
		t.Fatal(err)
	}
	if _, err := db.db.Exec(`INSERT INTO her_deliveries(machine_id,page) VALUES(?,?)`, joined.Machine, []byte(`{"seen":20,"files":[]}`)); err != nil {
		t.Fatal(err)
	}
	target := MobileHerDeliverySeenTarget{
		Owner: joined.Owner, Device: joined.Device, Machine: joined.Machine, Bot: "her-delivery", Seq: 31,
	}
	for _, change := range []func(*MobileHerDeliverySeenTarget){
		func(s *MobileHerDeliverySeenTarget) { s.Owner = identity.OwnerID([]byte("other owner")) },
		func(s *MobileHerDeliverySeenTarget) { s.Device = strings.Repeat("z", 52) },
		func(s *MobileHerDeliverySeenTarget) { s.Machine = identity.MachineID([]byte("other machine")) },
		func(s *MobileHerDeliverySeenTarget) { s.Bot = "other-bot" },
		func(s *MobileHerDeliverySeenTarget) { s.Seq = 0 },
	} {
		wrong := target
		change(&wrong)
		if result, err := d.MarkMobileHerDeliveriesSeen(ctx, wrong); result != nil || err == nil {
			t.Fatalf("out-of-scope watermark accepted: %+v, %v", result, err)
		}
	}
	host.mu.Lock()
	if host.reads != 0 || len(host.writes) != 0 {
		t.Fatalf("wrong scope reached the Her daemon: reads %d, writes %v", host.reads, host.writes)
	}
	host.mu.Unlock()
	mark := func(seq int64) (*MobileHerDeliverySeenReceipt, error) {
		exact := target
		exact.Seq = seq
		return d.MarkMobileHerDeliveriesSeen(ctx, exact)
	}
	if result, err := mark(41); result != nil || connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("watermark beyond currently available files was accepted: %+v, %v", result, err)
	}
	host.mu.Lock()
	host.ackWithoutMark = true
	if len(host.writes) != 0 {
		t.Fatalf("unseen latest file caused a write: %v", host.writes)
	}
	host.mu.Unlock()
	if result, err := mark(31); result != nil || connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("an unconfirmed change was reported as saved: %+v, %v", result, err)
	}
	assertKept := func(want int64) {
		t.Helper()
		raw, err := db.herDeliveries(joined.Machine)
		var kept mobileDeliveryHead
		if err != nil || json.Unmarshal(raw, &kept) != nil || kept.Seen == nil || *kept.Seen != want {
			t.Fatalf("wrong cached file mark, want %d: %s, %v", want, raw, err)
		}
	}
	assertKept(20)
	host.mu.Lock()
	host.ackWithoutMark = false
	host.latest = 43 // One file arrived after the owner viewed the list.
	host.mu.Unlock()
	for _, seq := range []int64{31, 31, 25} {
		result, err := mark(seq)
		if err != nil || result == nil || result.Bot != target.Bot || result.Seen != 31 {
			t.Fatalf("marking/readback of exact delivery ceiling %d: %+v, %v", seq, result, err)
		}
	}
	assertKept(31)
	host.mu.Lock()
	defer host.mu.Unlock()
	if len(host.writes) != 2 || host.writes[0] != 31 || host.writes[1] != 31 || host.latest <= host.seen {
		t.Fatalf("duplicate writes or newer file marked seen: writes %v, highest %d, seen %d", host.writes, host.latest, host.seen)
	}
}
