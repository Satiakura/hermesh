package runtime_test

import (
	"context"
	"os"
	"path/filepath"
	"testing"
	"time"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/runtime"
	"github.com/hermeshai/hermesh/internal/runtime/codex"
)

func TestAndroidCodexExactBackgroundStopRequiresNativeAcknowledgment(t *testing.T) {
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	for _, mode := range []string{"confirmed", "rejected", "missing"} {
		t.Run(mode, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
			defer cancel()
			folder := t.TempDir()
			record := filepath.Join(folder, "exact-terminal-id")
			drv := codex.NewDriver("")
			sess, err := drv.StartSession(ctx, runtime.StartSpec{
				SessionID: "native-exact-background-fixture", Workdir: folder, ResumeCursor: "fixture-resume",
				Instance: &sessionv1.ProviderInstanceConfig{
					InstanceId: "codex", Driver: "codex", BinaryPath: exe,
					LaunchArgs: []string{"-test.run=TestHelperMockCLI", "--", "app-server"},
					Env: map[string]string{
						"HERMESH_MOCK_DRIVER": "codex", "MOCK_CODEX_RESUMED_BG": "1",
						"MOCK_CODEX_TERM_REC": record, "MOCK_CODEX_TERM_ACK": mode,
					},
				},
			})
			if err != nil {
				t.Fatal(err)
			}
			defer sess.Close()
			if err := sess.StartTurn(ctx, runtime.TurnInput{RunID: "run_exact", Prompt: "codex_bg_and_collab"}); err != nil {
				t.Fatal(err)
			}
			finished := false
			for !finished {
				select {
				case ev := <-sess.Events():
					finished = ev.Kind == runtime.EventTurnCompleted
				case <-ctx.Done():
					t.Fatal("Codex fixture did not settle the foreground")
				}
			}
			exact, ok := sess.(runtime.ExactBackgroundController)
			if !ok || !exact.CanStopExactBackgroundTask("cmd_dev_1", "cmd_dev_1") ||
				exact.CanStopExactBackgroundTask("pty_resumed_1", "pty_resumed_1") ||
				exact.CanStopExactBackgroundTask("cmd_dev_1", "other-item") {
				t.Fatal("Codex task provenance is not exact")
			}
			if ack, err := exact.StopExactBackgroundTask(ctx, "pty_resumed_1", "pty_resumed_1"); ack || err != nil {
				t.Fatalf("Codex accepted a list-only process ID: %v %v", ack, err)
			}
			if _, err := os.Stat(record); !os.IsNotExist(err) {
				t.Fatalf("unbound task called the native stop procedure: %v", err)
			}
			ack, err := exact.StopExactBackgroundTask(ctx, "cmd_dev_1", "cmd_dev_1")
			if ack != (mode == "confirmed") || (err != nil) != (mode == "missing") {
				t.Fatalf("incorrect acknowledgment for %s: %v %v", mode, ack, err)
			}
			if got, err := os.ReadFile(record); string(got) != "pty_real_77" || err != nil {
				t.Fatalf("native stop did not use the known PTY identifier: %q %v", got, err)
			}
			if exact.CanStopExactBackgroundTask("cmd_dev_1", "cmd_dev_1") {
				t.Fatal("a dispatched generation offered a second stop")
			}
			select {
			case ev := <-sess.Events():
				if ev.Kind == runtime.EventBackgroundTask || ev.Kind == runtime.EventToolCompleted {
					t.Fatalf("adapter invented a terminal update without a provider event: %+v", ev)
				}
			case <-time.After(40 * time.Millisecond):
			}
		})
	}
}
