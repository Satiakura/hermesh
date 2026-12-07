package mobile

import (
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	"github.com/hermeshai/hermesh/internal/owner"
)

func TestAndroidHerAttachmentBridgeRejectsUnscopedOrRawSources(t *testing.T) {
	core := &Core{}
	valid := `{"owner":"o_aaaaaaaaaaaaaaaaaaaaaaaa","device":"` + strings.Repeat("b", 52) +
		`","machine":"m_aaaaaaaaaaaaaaaaaaaaaaaa","bot":"her","connection":"on-1","session":"actual-main","id":"hw_bound",` +
		`"attachments":[{"stageId":"` + strings.Repeat("c", 32) + `","name":"report.txt","kind":"file",` +
		`"size":37,"sha256":"` + strings.Repeat("d", 64) + `"}]}`
	for name, selector := range map[string]string{
		"client path":        strings.Replace(valid, `"kind":"file"`, `"kind":"file","path":"/data/private"`, 1),
		"client content":     strings.Replace(valid, `"kind":"file"`, `"kind":"file","data":"c2VjcmV0"`, 1),
		"stage traversal":    strings.Replace(valid, strings.Repeat("c", 32), "../outside", 1),
		"filename traversal": strings.Replace(valid, "report.txt", "../../report.txt", 1),
		"filename controls":  strings.Replace(valid, "report.txt", `report\u2028fake.txt`, 1),
		"other conversation": strings.Replace(valid, `"session":"actual-main"`, `"session":"actual-main",`+
			`"conversation":"other"`, 1),
		"unknown kind":       strings.Replace(valid, `"kind":"file"`, `"kind":"executable"`, 1),
		"over 25 MiB":        strings.Replace(valid, `"size":37`, `"size":26214401`, 1),
		"unscoped native id": strings.Replace(valid, `"session":"actual-main"`, `"session":""`, 1),
		"wrong residue":      valid + ` {}`,
	} {
		t.Run(name, func(t *testing.T) {
			if _, code, _ := core.InvokeUnaryJSON("AndroidHerSendAttached", []byte(selector), time.Second); code != "invalid_argument" {
				t.Fatalf("code = %q", code)
			}
		})
	}
	if _, code, _ := core.InvokeUnaryJSON("AndroidHerSendAttached", []byte(valid), time.Second); code != "unavailable" {
		t.Fatalf("well-formed stage without active lease code = %q", code)
	}
	offline := strings.Replace(valid, `"connection":"on-1"`, `"connection":""`, 1)
	if _, code, _ := core.InvokeUnaryJSON("AndroidHerSendAttached", []byte(offline), time.Second); code != "unavailable" {
		t.Fatalf("offline form still requires an active workspace lease, code = %q", code)
	}
	offlineQuote := strings.Replace(offline, `"attachments":`, `"quotes":[{"ref":"call_1","mark":true}],"attachments":`, 1)
	if _, code, _ := core.InvokeUnaryJSON("AndroidHerSendAttached", []byte(offlineQuote), time.Second); code != "invalid_argument" {
		t.Fatalf("an offline quote cannot bypass live provenance checking, code = %q", code)
	}
	for _, wire := range []string{`{"localPaths":["/private"]}`, `{"local_paths":["/private"]}`, `{"pictures":[{"data":"AAAA"}]}`} {
		if _, code, _ := core.InvokeUnaryJSON("HerSend", []byte(wire), time.Second); code != "invalid_argument" {
			t.Fatalf("legacy raw source bypass: %q", code)
		}
	}
}

func TestAndroidHerAttachmentBindingRequiresExactLocalLane(t *testing.T) {
	core := &Core{}
	target := `{"owner":"o_aaaaaaaaaaaaaaaaaaaaaaaa","device":"` + strings.Repeat("b", 52) +
		`","machine":"m_aaaaaaaaaaaaaaaaaaaaaaaa","bot":"her"`
	for name, input := range map[string]string{
		"missing explicit lane": target + `}`,
		"null lane":             target + `,"conversation":null}`,
		"client session guess":  target + `,"conversation":"","session":"fake"}`,
		"explicit connection":   target + `,"conversation":"","connection":"foreign"}`,
		"arbitrary destination": target + `,"conversation":"","url":"https://unknown.invalid"}`,
		"invalid named lane":    target + `,"conversation":"   "}`,
	} {
		t.Run(name, func(t *testing.T) {
			if _, code, _ := core.InvokeUnaryJSON("AndroidHerAttachmentBinding", []byte(input), time.Second); code != "invalid_argument" {
				t.Fatalf("invalid proof lookup accepted: %q", code)
			}
		})
	}
	for _, route := range []string{`""`, `"exact-named-task"`} {
		input := target + `,"conversation":` + route + `}`
		if _, code, _ := core.InvokeUnaryJSON("AndroidHerAttachmentBinding", []byte(input), time.Second); code != "unavailable" {
			t.Fatalf("request should need a foreground workspace even to read a proof: %q", code)
		}
	}
}

func TestAndroidHerAttachmentBridgeOpensOnlyExactPrivateStages(t *testing.T) {
	parent := t.TempDir()
	other, scope, stage := strings.Repeat("a", 64), strings.Repeat("b", 64), strings.Repeat("c", 32)
	folder := filepath.Join(parent, herSendStageFolder, scope)
	if err := os.MkdirAll(folder, 0o700); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(folder, stage)
	if err := os.WriteFile(path, []byte("document"), 0o600); err != nil {
		t.Fatal(err)
	}
	f, err := openMobileHerSendStage(parent, scope, stage, 8)
	if err != nil {
		t.Fatal(err)
	}
	data, err := io.ReadAll(f)
	f.Close()
	if err != nil || string(data) != "document" {
		t.Fatalf("private stage read = %q, %v", data, err)
	}
	for _, tc := range []struct {
		scope, stage string
		size         int64
	}{{other, stage, 8}, {scope, "../" + stage, 8}, {scope, stage, 7}, {scope, stage, 9}} {
		if f, err := openMobileHerSendStage(parent, tc.scope, tc.stage, tc.size); err == nil {
			f.Close()
			t.Fatalf("invalid stage opened: %+v", tc)
		}
	}
	t.Run("hard link", func(t *testing.T) {
		linked := strings.Repeat("d", 32)
		if err := os.Link(path, filepath.Join(folder, linked)); err != nil {
			t.Skip(err)
		}
		if f, err := openMobileHerSendStage(parent, scope, linked, 8); !errors.Is(err, errHerSendStage) {
			if f != nil {
				f.Close()
			}
			t.Fatalf("hard link was not rejected: %v", err)
		}
	})
	t.Run("symlinked scope", func(t *testing.T) {
		if err := os.Symlink(folder, filepath.Join(parent, herSendStageFolder, other)); err != nil {
			t.Skip(err)
		}
		if f, err := openMobileHerSendStage(parent, other, stage, 8); !errors.Is(err, errHerSendStage) {
			if f != nil {
				f.Close()
			}
			t.Fatalf("linked scope was not rejected: %v", err)
		}
	})
}

func TestAndroidHerAttachmentBridgeReceiptDoesNotExposePrivatePaths(t *testing.T) {
	send := owner.MobileHerAttachedSend{MobileHerQuotedSend: owner.MobileHerQuotedSend{
		MobileHerModelTarget: owner.MobileHerModelTarget{Machine: "m_1"},
		Bot:                  "her", ID: "hw_1", Session: "selected",
	}, Attachments: []owner.MobileHerAttachment{{}}}
	result := &localv1.HerSendResponse{Waiting: &localv1.HerWaiting{
		Id: send.ID, MachineId: send.Machine, BotId: send.Bot, Conversation: send.Session,
		LocalPaths: []string{"private-file-path"}, Error: "offline",
	}}
	data, code, _ := herAttachmentReceipt(send, result)
	var receipt struct {
		AttachmentCount int
		Session         string
		Waiting         struct {
			ID           string
			Conversation string
			LocalPaths   []string
		}
	}
	ok := json.Unmarshal(data, &receipt) == nil && receipt.AttachmentCount == 1 && receipt.Session == send.Session &&
		receipt.Waiting.ID == send.ID && receipt.Waiting.Conversation == send.Session && receipt.Waiting.LocalPaths == nil
	if code != "" || !ok || strings.Contains(string(data), "private-file-path") {
		t.Fatalf("attachment receipt = %s, %q", data, code)
	}
	result.Waiting.Conversation = "other"
	result.Waiting.LocalPaths = []string{"private-file-path"}
	if data, code, _ := herAttachmentReceipt(send, result); len(data) != 0 || code != "internal" {
		t.Fatalf("wrong conversation receipt = %s, %q", data, code)
	}
}
