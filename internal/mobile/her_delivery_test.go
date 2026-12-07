package mobile

import (
	"encoding/json"
	"log/slog"
	"os"
	"strings"
	"testing"
	"time"
)

func TestAndroidHerDeliveryNeverPublishesAnUnverifiedStage(t *testing.T) {
	c, err := StartInProcess(t.TempDir(), slog.New(slog.DiscardHandler))
	if err != nil {
		t.Fatal(err)
	}
	defer c.o.Close()
	defer c.Pause()
	id, hash := "12345678-1234-4234-8234-123456789abc", strings.Repeat("a", 64)
	req, _ := json.Marshal(map[string]any{"id": id, "owner": "o_" + strings.Repeat("a", 24),
		"machine": "m_" + strings.Repeat("a", 24), "bot": "her", "call": "assistant-call", "session": "session",
		"snapshot": "/home/test/bots/her/sent/" + hash + "/data.bin", "name": "data.bin", "sha256": hash, "size": 9 << 20})
	if body, code, _ := c.InvokeUnaryJSON("AndroidHerDeliveryStage", req, time.Second); code == "" || len(body) != 0 {
		t.Fatalf("an unsigned workspace obtained a stage: %s %s", body, code)
	}
	files, err := os.ReadDir(c.herDeliveryDir)
	if err != nil || len(files) != 0 {
		t.Fatalf("stage files were retained: %v, %v", files, err)
	}
	if _, code, _ := c.InvokeUnaryJSON("AndroidHerDeliveryRelease", req, time.Second); code != "" {
		t.Fatal(code)
	}
	if body, code, _ := c.InvokeUnaryJSON("AndroidHerDeliveryStage", req, time.Second); code == "" || len(body) != 0 {
		t.Fatal("a cancelled export could begin")
	}
}
