package mcpgw

import (
	"log/slog"
	"path/filepath"
	"testing"
	"time"

	"connectrpc.com/connect"
	"github.com/hermeshai/hermesh/internal/sqlitedb"
)

func TestExactWakeStopPreservesReplacementAndLateRing(t *testing.T) {
	for _, backend := range []string{"memory", "sqlite"} {
		t.Run(backend, func(t *testing.T) {
			ctx := t.Context()
			var store DoorbellBackend = &memoryDoorbells{}
			if backend == "sqlite" {
				db, err := sqlitedb.Open(filepath.Join(t.TempDir(), "mcp.db"), []sqlitedb.Migration{
					{Version: 1, Description: "initial", SQL: Schema(false)},
				})
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() { db.Close() })
				store = &SQLBackend{DB: db}
				sql := store.(*SQLBackend)
				if err := sql.ensureInboxes(ctx); err != nil {
					t.Fatal(err)
				}
			}
			now := time.Date(2026, 12, 7, 0, 0, 0, 0, time.UTC)
			g := &Gateway{cfg: Config{Now: func() time.Time { return now }},
				doorbells: store, log: slog.New(slog.DiscardHandler)}
			set := func(name, sealed string) *Doorbell {
				t.Helper()
				d := &Doorbell{OwnerID: "test-owner", Inbox: "test-agent", Name: name,
					URL: "https://configured.invalid/wake", SealedSecret: []byte(sealed), UpdatedAt: now}
				if err := store.PutDoorbell(ctx, d); err != nil {
					t.Fatal(err)
				}
				return d
			}
			get := func(name string) *Doorbell {
				t.Helper()
				d, err := store.GetDoorbell(ctx, "test-owner", "test-agent", name)
				if err != nil {
					t.Fatal(err)
				}
				return d
			}
			rings := func(name string) []WakeRing {
				t.Helper()
				out, err := store.ListRings(ctx, "test-owner", "test-agent", name)
				if err != nil {
					t.Fatal(err)
				}
				return out
			}

			old := set("reports", "first sealed identity")
			original := doorbellRevision(old)
			g.rang(ctx, old, "reports", 200, nil)
			if len(rings("reports")) != 1 || doorbellRevision(get("reports")) != original {
				t.Fatal("ring bookkeeping changed the reviewed revision or was not recorded")
			}
			keep := set("", "default sealed identity")
			g.rang(ctx, keep, "", 204, nil)
			// The user replaces the configuration while an old confirmation
			// and an in-flight ring still refer to its first incarnation.
			replacement := set("reports", "second sealed identity")
			revised := doorbellRevision(replacement)
			if revised == original || revised == "" {
				t.Fatal("replacement must have a new revision despite reusing the name and URL")
			}
			if err := g.ClearWakeExact(ctx, old.OwnerID, old.Inbox, old.Name, original); connect.CodeOf(err) != connect.CodeFailedPrecondition {
				t.Fatalf("old confirmation stopped replacement: %v", err)
			}
			exact := store.(exactDoorbellBackend)
			if changed, err := exact.DeleteDoorbellExact(ctx, old); err != nil || changed {
				t.Fatalf("conditional store delete did not protect a replacement between read and write: changed=%v error=%v", changed, err)
			}
			now = now.Add(time.Second)
			g.rang(ctx, old, old.Name, 403, nil)
			current := get("reports")
			if doorbellRevision(current) != revised || current.Broken != "" || len(rings("reports")) != 1 {
				t.Fatal("late ring overwrote the replacement or added an unrelated ring")
			}

			if err := g.ClearWakeExact(ctx, old.OwnerID, old.Inbox, old.Name, revised); err != nil {
				t.Fatal(err)
			}
			g.rang(ctx, replacement, replacement.Name, 200, nil)
			if get("reports") != nil || len(rings("reports")) != 0 {
				t.Fatal("late ring resurrected deleted wake or its history")
			}
			if doorbellRevision(get("")) != doorbellRevision(keep) || len(rings("")) != 1 {
				t.Fatal("the agent's other wake and history must remain untouched")
			}
		})
	}
}
