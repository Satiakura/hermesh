package mobile

import (
	"bytes"
	"context"
	"strings"
	"testing"
	"time"

	"github.com/hermeshai/hermesh/internal/owner"
)

func TestAndroidHerModelKeyFraming(t *testing.T) {
	// A paused core must still distinguish well-formed input from all invalid
	// framing, and must zero every candidate before returning.
	core := &Core{}
	header := `{"owner":"o_` + strings.Repeat("a", 24) + `","device":"` + strings.Repeat("b", 52) +
		`","machine":"m_` + strings.Repeat("c", 24) + `","keyRef":"` + strings.Repeat("f", 64) + `"`
	token := `,"token":"` + strings.Repeat("e", 64) + `"`
	const candidate = "synthetic.key_123-X"
	for _, tc := range []struct {
		name, method, data, code string
	}{
		{"valid review", herModelKeyOfferAlias, header + `}`, "unavailable"},
		{"valid locale", herModelKeyOfferAlias, header + `,"locale":"zh-CN"}`, "unavailable"},
		{"forbidden route", herModelKeyOfferAlias, header + `,"provider":"deepseek"}`, "invalid_argument"},
		{"forbidden URL", herModelKeyOfferAlias, header + `,"url":"https://example.invalid"}`, "invalid_argument"},
		{"explicit null token", herModelKeyOfferAlias, header + `,"token":null}`, "invalid_argument"},
		{"forbidden credential", herModelKeyOfferAlias, header + `,"key":"` + candidate + `"}`, "invalid_argument"},
		{"case alias", herModelKeyOfferAlias, strings.Replace(header, `"keyRef"`, `"keyref"`, 1) + `}`, "invalid_argument"},
		{"duplicate identity", herModelKeyOfferAlias, header + `,"machine":"m_` + strings.Repeat("d", 24) + `"}`, "invalid_argument"},
		{"null locale", herModelKeyOfferAlias, header + `,"locale":null}`, "invalid_argument"},
		{"locale control", herModelKeyOfferAlias, header + `,"locale":"\u0000"}`, "invalid_argument"},
		{"trailing object", herModelKeyOfferAlias, header + `}{}`, "invalid_argument"},
		{"valid add", herModelKeyAddAlias, header + token + "}\n" + candidate, "unavailable"},
		{"max add", herModelKeyAddAlias, header + token + "}\n" + strings.Repeat("A", 4096), "unavailable"},
		{"missing newline", herModelKeyAddAlias, header + token + "}", "invalid_argument"},
		{"missing key", herModelKeyAddAlias, header + token + "}\n", "invalid_argument"},
		{"missing token", herModelKeyAddAlias, header + "}\n" + candidate, "invalid_argument"},
		{"forbidden JSON key", herModelKeyAddAlias, header + token + `,"key":"` + candidate + "\"}\n" + candidate, "invalid_argument"},
		{"newline in key", herModelKeyAddAlias, header + token + "}\n" + candidate + "\nmore", "invalid_argument"},
		{"spaces in key", herModelKeyAddAlias, header + token + "}\n" + candidate + " more", "invalid_argument"},
		{"NUL in key", herModelKeyAddAlias, header + token + "}\n" + candidate + "\x00", "invalid_argument"},
		{"non-ASCII key", herModelKeyAddAlias, header + token + "}\n" + candidate + "\u6d4b", "invalid_argument"},
		{"oversize key", herModelKeyAddAlias, header + token + "}\n" + strings.Repeat("A", 4097), "invalid_argument"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			raw := []byte(tc.data)
			got, code, message := core.InvokeUnaryJSON(tc.method, raw, time.Second)
			if got != nil || code != tc.code || strings.Contains(message, candidate) {
				t.Fatalf("expected a redacted %s result; status is %s", tc.code, code)
			}
			if tc.method == herModelKeyAddAlias && len(bytes.Trim(raw, "\x00")) != 0 {
				t.Fatal("the model key input buffer was not scrubbed")
			}
		})
	}
}

func TestAndroidHerModelKeyEditFraming(t *testing.T) {
	core := &Core{}
	header := `{"owner":"o_` + strings.Repeat("a", 24) + `","device":"` + strings.Repeat("b", 52) +
		`","machine":"m_` + strings.Repeat("c", 24) + `","keyRef":"` + strings.Repeat("f", 64) + `"`
	replace, remove := `,"action":"replace"`, `,"action":"remove"`
	token := `,"token":"` + strings.Repeat("e", 64) + `"`
	const candidate = "synthetic.replacement_123-X"
	for _, tc := range []struct {
		name, method, data, code string
	}{
		{"review replacement", herModelKeyEditOfferAlias, header + replace + `}`, "unavailable"},
		{"review removal", herModelKeyEditOfferAlias, header + remove + `}`, "unavailable"},
		{"review has no token", herModelKeyEditOfferAlias, header + replace + token + `}`, "invalid_argument"},
		{"review without action", herModelKeyEditOfferAlias, header + `}`, "invalid_argument"},
		{"separate first add", herModelKeyOfferAlias, header + replace + `}`, "invalid_argument"},
		{"unknown action", herModelKeyEditOfferAlias, header + `,"action":"add"}`, "invalid_argument"},
		{"null action", herModelKeyEditOfferAlias, header + `,"action":null}`, "invalid_argument"},
		{"case alias", herModelKeyEditOfferAlias, header + `,"Action":"replace"}`, "invalid_argument"},
		{"duplicate action", herModelKeyEditOfferAlias, header + replace + remove + `}`, "invalid_argument"},
		{"valid replacement", herModelKeyUpdateAlias, header + replace + token + "}\n" + candidate, "unavailable"},
		{"valid removal", herModelKeyUpdateAlias, header + remove + token + "}", "unavailable"},
		{"no removal token", herModelKeyUpdateAlias, header + remove + "}", "invalid_argument"},
		{"key not allowed for remove", herModelKeyUpdateAlias, header + remove + token + "}\n" + candidate, "invalid_argument"},
		{"separator not allowed for remove", herModelKeyUpdateAlias, header + remove + token + "}\n", "invalid_argument"},
		{"JSON key not allowed for remove", herModelKeyUpdateAlias, header + remove + token + `,"key":"` + candidate + `"}`, "invalid_argument"},
		{"replacement requires a key", herModelKeyUpdateAlias, header + replace + token + "}", "invalid_argument"},
		{"replacement rejects control bytes", herModelKeyUpdateAlias, header + replace + token + "}\n" + candidate + "\x00", "invalid_argument"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			raw := []byte(tc.data)
			got, code, message := core.InvokeUnaryJSON(tc.method, raw, time.Second)
			if got != nil || code != tc.code || strings.Contains(message, candidate) {
				t.Fatalf("expected a redacted %s result; status is %s", tc.code, code)
			}
			if tc.method == herModelKeyUpdateAlias && len(bytes.Trim(raw, "\x00")) != 0 {
				t.Fatal("the model key update input buffer was not scrubbed")
			}
		})
	}
}

func TestAndroidHerModelKeyProofIsExactAndOneUse(t *testing.T) {
	lease, cancelLease := context.WithCancel(t.Context())
	defer cancelLease()
	target := owner.MobileHerModelTarget{
		Owner: "o_" + strings.Repeat("a", 24), Device: strings.Repeat("b", 52),
		Machine: "m_" + strings.Repeat("c", 24), Locale: "zh-CN",
	}
	request := mobileHerModelKeyRequest{target: target, ref: strings.Repeat("d", 64), token: strings.Repeat("e", 64), action: "replace"}
	core := &Core{foregroundLease: lease, cancelForegroundLease: cancelLease}
	core.rememberHerModelKeyProof(lease, request)
	for _, mutate := range []func(*mobileHerModelKeyRequest){
		func(r *mobileHerModelKeyRequest) { r.target.Owner = "o_" + strings.Repeat("x", 24) },
		func(r *mobileHerModelKeyRequest) { r.target.Device = strings.Repeat("x", 52) },
		func(r *mobileHerModelKeyRequest) { r.target.Machine = "m_" + strings.Repeat("x", 24) },
		func(r *mobileHerModelKeyRequest) { r.target.Locale = "en" },
		func(r *mobileHerModelKeyRequest) { r.ref = strings.Repeat("a", 64) },
		func(r *mobileHerModelKeyRequest) { r.token = strings.Repeat("a", 64) },
		func(r *mobileHerModelKeyRequest) { r.action = "" }, // The original first-add alias.
		func(r *mobileHerModelKeyRequest) { r.action = "remove" },
	} {
		other := request
		mutate(&other)
		if core.takeHerModelKeyProof(lease, other) {
			t.Fatal("a proof was accepted for a different scope or provider")
		}
	}
	if !core.takeHerModelKeyProof(lease, request) || core.takeHerModelKeyProof(lease, request) {
		t.Fatal("the exact proof must remain valid and consumed only once")
	}
	core.rememberHerModelKeyProof(lease, request)
	core.resetForegroundLeaseLocked()
	if core.takeHerModelKeyProof(lease, request) || core.herModelKey != nil || lease.Err() == nil {
		t.Fatal("the model key review survived the foreground lease")
	}
}
