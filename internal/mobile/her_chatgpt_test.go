package mobile

import (
	"encoding/json"
	"strings"
	"testing"
	"time"
)

func TestAndroidHerChatGPTWireBindsAttemptToProfileAndMachine(t *testing.T) {
	c := &Core{}
	const id = "12345678-1234-1234-1234-123456789abc"
	const args = `{"id":"` + id + `","owner":"scope","device":"this-phone","machine":"this-computer"`
	for _, method := range []string{"AndroidHerChatGPTBegin", "AndroidHerChatGPTPoll", "AndroidHerChatGPTCancel"} {
		for _, malformed := range []string{
			args + `,"code":"no"}`,
			args + `,"redirect_uri":"http://example.invalid"}`,
			args + `,"page":"https://example.invalid"}`,
			args + `} {}`,
			strings.ReplaceAll(args, `"device":"this-phone"`, `"device":""`) + `}`,
		} {
			if _, code, _ := c.InvokeUnaryJSON(method, []byte(malformed), time.Second); code != "invalid_argument" {
				t.Fatalf("unscoped or caller-supplied OAuth content accepted by %s: %s", method, code)
			}
		}
	}
	if _, code, _ := c.InvokeUnaryJSON("AndroidHerChatGPTBegin", []byte(args+`}`), time.Second); code != "failed_precondition" {
		t.Fatalf("ChatGPT sign-in began while paused: %s", code)
	}
	c.cancel = func() {}
	c.connectorAuth = &mobileConnectorOp{id: id, cancel: func() {}}
	if _, code, _ := c.InvokeUnaryJSON("AndroidHerChatGPTBegin", []byte(args+`}`), time.Second); code != "failed_precondition" {
		t.Fatalf("a concurrent connector attempt was replaced: %s", code)
	}
	ended := false
	c.connectorAuth = &mobileConnectorOp{cancel: func() { ended = true }}
	op := c.connectorAuth
	if err := json.Unmarshal([]byte(args+`}`), &op.chatGPTScope); err != nil {
		t.Fatal(err)
	}
	wrong := strings.ReplaceAll(args, "this-computer", "other-computer") + `}`
	if _, code, _ := c.InvokeUnaryJSON("AndroidHerChatGPTPoll", []byte(wrong), time.Second); code != "failed_precondition" {
		t.Fatalf("another machine polled an active sign-in: %s", code)
	}
	c.InvokeUnaryJSON("AndroidHerChatGPTCancel", []byte(wrong), time.Second)
	c.InvokeUnaryJSON("AndroidConnectorCancel", []byte(`{"id":"`+id+`"}`), time.Second)
	if ended || c.connectorAuth != op {
		t.Fatal("a different scope or connector canceled the attempt")
	}
	if data, code, _ := c.InvokeUnaryJSON("AndroidHerChatGPTCancel", []byte(args+`}`), time.Second); code != "" || string(data) != "{}" || !ended || c.connectorAuth != nil {
		t.Fatal("the owning operation could not cancel its own attempt")
	}
}
