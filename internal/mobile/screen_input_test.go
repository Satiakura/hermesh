package mobile

import (
	"encoding/json"
	"strings"
	"testing"

	"google.golang.org/protobuf/proto"

	screenv1 "github.com/hermeshai/hermesh/gen/go/hermesh/screen/v1"
	"github.com/hermeshai/hermesh/internal/owner"
	"github.com/hermeshai/hermesh/internal/screen"
)

func TestAndroidScreenInputUsesBoundedTypedWireEvents(t *testing.T) {
	for _, body := range []string{
		`{"move":{"x":0,"y":1}}`,
		`{"button":{"x":0.3,"y":0.1,"button":"MOUSE_BUTTON_LEFT","down":false,"clicks":2}}`,
		`{"wheel":{"x":0.3,"y":0.1,"dx":0,"dy":-145}}`,
		`{"key":{"key":"NAMED_KEY_BACKSPACE"}}`,
		`{"key":{"character":"你","shift":true}}`,
		`{"text":{"text":"你好 🌍\n","paste":"PASTE_APP"}}`,
		`{"clipboard":{"text":"草稿","paste":"PASTE_UNSPECIFIED"}}`,
	} {
		packet, ok := decodeScreenInput([]byte(body))
		var in screenv1.Input
		if !ok || proto.Unmarshal(packet.Data, &in) != nil || in.GetEvent() == nil {
			t.Errorf("valid typed input did not encode: %s", body)
		}
	}
	for _, body := range []string{
		`{"move":{"x":"NaN","y":0}}`, `{"move":{"x":0,"y":1.1}}`, `{"move":{"x":0}}`, `{"move":{"x":null,"y":0}}`,
		`{"move":{"x":0,"x":1,"y":0}}`, `{"move":{"x":0,"y":0,"extra":true}}`, `{"move":{"x":0,"y":0},"key":null}`,
		`{"button":{"x":0,"y":0,"button":"MOUSE_BUTTON_LEFT","clicks":1}}`,
		`{"wheel":{"x":0,"y":0,"dx":0,"dy":4000}}`, `{"key":{"character":"two"}}`, `{"key":{"key":555}}`,
		`{"key":{"key":"NAMED_KEY_RETURN","character":"a"}}`,
		`{"text":{"text":"word","paste":"PASTE_TERMINAL"}}`, `{"clipboard":{"text":"\u0000","paste":"PASTE_APP"}}`,
	} {
		if _, ok := decodeScreenInput([]byte(body)); ok {
			t.Errorf("invalid input was accepted: %s", body)
		}
	}
	clip := func(text string) []byte {
		body, _ := json.Marshal(map[string]any{"clipboard": map[string]any{"text": text, "paste": "PASTE_APP"}})
		return body
	}
	long := strings.Repeat("文", screen.ClipboardMax/len("文"))
	if _, ok := decodeScreenInput(clip(long)); !ok {
		t.Fatal("clipboard must accept the full documented UTF-8 byte limit")
	}
	if _, ok := decodeScreenInput(clip(long + "x")); ok {
		t.Fatal("clipboard over the UTF-8 byte limit must be refused")
	}
}

func TestAndroidScreenViewOnlyCannotAcceptInput(t *testing.T) {
	c := &Core{screen: &screenPackets{id: 5, ctx: t.Context()}}
	c.SetScreenInputActive(5, true)
	for _, input := range []string{`{"move":{"x":0,"y":1}}`, `{"showPointer":{"shown":false}}`} {
		if c.SendScreenInput(5, []byte(input)) {
			t.Fatal("the frontend cannot grant input capability to a read-only screen")
		}
	}
}

func TestAndroidScreenPointerVisibilityUsesReliableExplicitBoolean(t *testing.T) {
	for _, tc := range []struct {
		json  string
		shown bool
	}{
		{`{"showPointer":{"shown":false}}`, false},
		{`{"showPointer":{"shown":true}}`, true},
	} {
		packet, ok := decodeScreenInput([]byte(tc.json))
		var input screenv1.Input
		if !ok || packet.Move || proto.Unmarshal(packet.Data, &input) != nil ||
			input.GetShowPointer() == nil || input.GetShowPointer().GetShown() != tc.shown {
			t.Fatalf("pointer visibility should be a reliable ShowPointer event: %s", tc.json)
		}
	}
	for _, input := range []string{
		`{"showPointer":{}}`,
		`{"showPointer":{"shown":null}}`,
		`{"showPointer":{"shown":"false"}}`,
		`{"showPointer":{"shown":true,"extra":false}}`,
		`{"showPointer":{"shown":true},"move":{"x":0,"y":0}}`,
	} {
		if _, ok := decodeScreenInput([]byte(input)); ok {
			t.Fatalf("invalid pointer visibility was accepted: %s", input)
		}
	}
}

func TestAndroidScreenRevocationDropsAwaitingClipboard(t *testing.T) {
	clipboard := []byte(`x{"text":"fixture"}`)
	s := &screenPackets{ctx: t.Context(), controls: owner.NewScreenControls(),
		queue: [][]byte{clipboard}, bytes: len(clipboard)}
	s.push(screen.KindState, []byte(`{"canControl":false}`))
	if len(s.queue) != 1 || s.queue[0][0] != byte(screen.KindState) {
		t.Fatal("clipboard queued under the old permission survived its withdrawal")
	}
}
