package owner

import (
	"context"
	"encoding/base64"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
)

// A confirmed Android choice is a text prompt on the exact connection.
// The owner must not open another conversation or store it for offline replay.
func TestAndroidHerQuestionReplyUsesOnlyTheLiveConnection(t *testing.T) {
	h := &herSide{}
	d, _, _, _ := herOwner(t, h)
	handler := d.LocalHandler()
	send := func(connection, id string) *httptest.ResponseRecorder {
		t.Helper()
		params := fmt.Sprintf(`{"session_id":"conv-b1","op":{"type":"prompt","id":%q,"input":[{"type":"text","text":"中文版"}]}}`, id)
		body := fmt.Sprintf(`{"machineId":"m_1","call":{"connectionId":%q,"locale":"zh-CN","request":{"method":"session/op","params":%q}}}`,
			connection, base64.StdEncoding.EncodeToString([]byte(params)))
		req := httptest.NewRequest(http.MethodPost, "http://inproc/hermesh.local.v1.LocalService/HerCall", strings.NewReader(body))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Connect-Protocol-Version", "1")
		response := httptest.NewRecorder()
		handler.ServeHTTP(response, req)
		return response
	}
	if response := send("app_live", "hw_answer"); response.Code != http.StatusOK {
		t.Fatalf("reply on its live connection: HTTP %d: %s", response.Code, response.Body)
	}
	if response := send("gone_after_confirmation", "hw_disconnected"); response.Code != http.StatusNotFound {
		t.Fatalf("disconnected reply should fail: HTTP %d: %s", response.Code, response.Body)
	}
	prompts := h.prompts(t)
	if !equal(prompts, []string{"conv-b1: 中文版"}) {
		t.Fatalf("expected exactly one text reply, got %q", prompts)
	}
	waiting, err := (&localService{d: d}).ListHerWaiting(context.Background(), &localv1.ListHerWaitingRequest{MachineId: "m_1"})
	if err != nil || len(waiting.GetWaiting()) != 0 {
		t.Fatalf("a disconnected choice entered the outbox: %v %v", waiting, err)
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if len(h.opens) != 0 {
		t.Fatalf("answer opened a replacement conversation: %q", h.opens)
	}
}
