package mobile

import (
	"strings"
	"testing"
	"time"
)

func TestAndroidHerChatGPTDisconnectAcceptsOnlyReviewedScope(t *testing.T) {
	c := &Core{}
	const args = `{"owner":"o_aaaaaaaaaaaaaaaaaaaaaaaa","device":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","machine":"m_cccccccccccccccccccccccc","locale":"en"`
	ref := `,"disconnectRef":"` + strings.Repeat("a", 64) + `"`
	for _, body := range []string{
		args + `}`, args + `,"disconnectRef":"chatgpt-api"}`, args + ref + `,"connection_id":"other"}`,
		args + ref + `,"api_key":"fixture"}`, args + ref + `,"method":"chatgpt/logout"}`,
		args + ref + `} {}`,
	} {
		if _, code, _ := c.InvokeUnaryJSON("AndroidHerChatGPTDisconnect", []byte(body), time.Second); code != "invalid_argument" {
			t.Fatalf("disconnect accepted a missing review or raw operation: %s", code)
		}
	}
	if _, code, _ := c.InvokeUnaryJSON("AndroidHerChatGPTDisconnect", []byte(args+ref+`}`), time.Second); code != "unavailable" {
		t.Fatalf("disconnect should not start in the background: %s", code)
	}
}
