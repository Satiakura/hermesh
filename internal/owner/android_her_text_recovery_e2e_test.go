package owner

import (
	"context"
	"errors"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
)

type androidHerTextRecoverySide struct {
	androidHerAttachedSide
	mode atomic.Int32
}

func (s *androidHerTextRecoverySide) Call(ctx context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	response, err := s.androidHerAttachedSide.Call(ctx, req)
	if err != nil {
		return nil, err
	}
	switch s.mode.Load() {
	case 1:
		return &herv1.CallResponse{Response: &herv1.Response{
			Error: &herv1.Error{Code: -32001, Message: "fixture Her did not take the message"},
		}}, nil
	case 2:
		return nil, connect.NewError(connect.CodeInternal, errors.New("fixture transport did not produce a Her receipt"))
	default:
		return response, nil
	}
}

func TestAndroidHerTextDefinitiveRefusalAndRetryTLS(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 25*time.Second)
	defer cancel()
	side := &androidHerTextRecoverySide{}
	d, target := androidWebSearchRelay(t, ctx, side)
	connection, detach := trackAndroidAttachmentConversation(t, ctx, d, target.Machine, attachedMain)
	defer detach()
	attempt := MobileHerQuotedSend{MobileHerModelTarget: target, Bot: attachedBot, Connection: connection,
		Session: attachedMain, ID: "hw_text_recovery_fixture", Text: "Keep this exact text: 请保留原文。"}
	wrong := attempt
	wrong.Session = "old-main-must-not-receive-this"
	if row, err := d.SendMobileHerText(ctx, wrong); row != nil || connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("old native conversation was not rejected: %v, %v", row, err)
	}
	side.mode.Store(1)
	if row, err := d.SendMobileHerText(ctx, attempt); row != nil || !errors.Is(err, ErrMobileHerTextRefused) {
		t.Fatalf("explicit refusal was not distinguished: %v, %v", row, err)
	}
	if kept, err := d.owner().herKeptOne(target.Machine, attachedBot, attempt.ID); kept != nil || err != nil {
		t.Fatalf("editing could replace a still-waiting message: %v, %v", kept, err)
	}
	side.mode.Store(0)
	if row, err := d.SendMobileHerText(ctx, attempt); !row.GetDelivered() || err != nil {
		t.Fatalf("confirmed retry did not deliver: %v, %v", row, err)
	}
	side.mu.Lock()
	prompts := append([]attachedPrompt(nil), side.prompts...)
	side.mu.Unlock()
	if len(prompts) != 2 {
		t.Fatalf("want exactly one refused attempt and one retry, got %d", len(prompts))
	}
	for _, p := range prompts {
		if p.Session != attachedMain || p.Op.ID != attempt.ID || len(p.Op.Input) != 1 ||
			p.Op.Input[0].Type != "text" || p.Op.Input[0].Text != attempt.Text {
			t.Fatalf("retry changed the destination, original text, or message ID: %v", p)
		}
	}
	side.mode.Store(2)
	attempt.ID = "hw_text_recovery_unknown"
	if row, err := d.SendMobileHerText(ctx, attempt); row.GetWaiting().GetId() != attempt.ID ||
		row.GetWaiting().GetConversation() != attachedMain || err != nil {
		t.Fatalf("ambiguous receipt must retain the exact durable waiting message: %v, %v", row, err)
	}
}
