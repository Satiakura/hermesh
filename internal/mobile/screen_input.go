package mobile

import (
	"encoding/json"
	"math"
	"unicode"
	"unicode/utf8"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	screenv1 "github.com/hermeshai/hermesh/gen/go/hermesh/screen/v1"
	"github.com/hermeshai/hermesh/internal/owner"
	"github.com/hermeshai/hermesh/internal/screen"
)

// JSON can escape each character to six bytes. Enforce the real protocol
// byte limit after it has been decoded, before encoding the protobuf.
const MaxScreenInputJSON = 6*screen.ClipboardMax + 1024

func decodeScreenInput(body []byte) (owner.ScreenInput, bool) {
	var out owner.ScreenInput
	if len(body) == 0 || len(body) > MaxScreenInputJSON || !utf8.Valid(body) {
		return out, false
	}
	in := &screenv1.Input{}
	if err := protojson.Unmarshal(body, in); err != nil {
		return out, false
	}
	// Proto defaults would otherwise turn a missing position into the top
	// left corner, or a missing button state into a release.
	var shape map[string]map[string]json.RawMessage
	if err := json.Unmarshal(body, &shape); err != nil || len(shape) != 1 {
		return out, false
	}
	switch event := in.GetEvent().(type) {
	case *screenv1.Input_Move:
		v := event.Move
		if !present(shape["move"], "x", "y") || !viewportPosition(v.GetX(), v.GetY()) {
			return out, false
		}
		out.Move = true
	case *screenv1.Input_Button:
		v := event.Button
		b := v.GetButton()
		if !present(shape["button"], "x", "y", "button", "down", "clicks") ||
			!viewportPosition(v.GetX(), v.GetY()) || (v.GetClicks() != 1 && v.GetClicks() != 2) ||
			(b != screenv1.MouseButton_MOUSE_BUTTON_LEFT && b != screenv1.MouseButton_MOUSE_BUTTON_RIGHT) {
			return out, false
		}
		out.Button, out.Down = b, v.GetDown()
	case *screenv1.Input_Wheel:
		v := event.Wheel
		if !present(shape["wheel"], "x", "y", "dx", "dy") || !viewportPosition(v.GetX(), v.GetY()) ||
			!wheelDelta(v.GetDx()) || !wheelDelta(v.GetDy()) || (v.GetDx() == 0 && v.GetDy() == 0) {
			return out, false
		}
	case *screenv1.Input_Key:
		v := event.Key
		k := v.GetKey()
		r, n := utf8.DecodeRuneInString(v.GetCharacter())
		if k != screenv1.NamedKey_NAMED_KEY_UNSPECIFIED {
			if k.Descriptor().Values().ByNumber(k.Number()) == nil || v.GetCharacter() != "" {
				return out, false
			}
		} else if n == 0 || n != len(v.GetCharacter()) || !unicode.IsPrint(r) {
			return out, false
		}
	case *screenv1.Input_Text:
		v := event.Text
		if v.GetPaste() != screenv1.Paste_PASTE_APP || !safeScreenText(v.GetText()) {
			return out, false
		}
	case *screenv1.Input_Clipboard:
		v := event.Clipboard
		if (v.GetPaste() != screenv1.Paste_PASTE_UNSPECIFIED && v.GetPaste() != screenv1.Paste_PASTE_APP) ||
			!safeScreenText(v.GetText()) {
			return out, false
		}
	case *screenv1.Input_ShowPointer:
		// An omitted boolean must not accidentally hide the captured pointer.
		if !present(shape["showPointer"], "shown") {
			return out, false
		}
	default:
		return out, false
	}
	data, err := proto.Marshal(in)
	out.Data = data
	return out, err == nil
}

func present(fields map[string]json.RawMessage, keys ...string) bool {
	for _, key := range keys {
		if value := fields[key]; len(value) == 0 || string(value) == "null" {
			return false
		}
	}
	return true
}

func viewportPosition(x, y float64) bool { return x >= 0 && x <= 1 && y >= 0 && y <= 1 }

func wheelDelta(v float64) bool { return math.Abs(v) <= 2048 }

func safeScreenText(text string) bool {
	if len(text) == 0 || len(text) > screen.ClipboardMax {
		return false
	}
	for _, c := range text {
		if unicode.IsControl(c) && c != '\n' && c != '\r' && c != '\t' {
			return false
		}
	}
	return true
}
