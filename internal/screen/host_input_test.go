package screen

import (
	"bufio"
	"bytes"
	"strings"
	"testing"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	screenv1 "github.com/hermeshai/hermesh/gen/go/hermesh/screen/v1"
)

type inputPipeBuffer struct{ bytes.Buffer }

func (*inputPipeBuffer) Close() error { return nil }

func TestAndroidScreenHostGatesInputAndReleasesButtons(t *testing.T) {
	pipe := &inputPipeBuffer{}
	session := &hostSession{stdin: pipe}
	mouse := &screenv1.Input{Event: &screenv1.Input_Button{Button: &screenv1.Button{
		Button: screenv1.MouseButton_MOUSE_BUTTON_LEFT, Down: true, X: 0.2, Y: 0.3,
	}}}
	move := &screenv1.Input{Event: &screenv1.Input_Move{Move: &screenv1.Move{X: 0.4, Y: 0.5}}}
	clipboard := func(size int) *screenv1.Input {
		return &screenv1.Input{Event: &screenv1.Input_Clipboard{Clipboard: &screenv1.Clipboard{Text: strings.Repeat("x", size)}}}
	}
	state := func(canControl bool, reason string) {
		session.setHelperState(&screenv1.ScreenEvent{Event: &screenv1.ScreenEvent_State{State: &screenv1.State{
			CanControl: canControl, Error: reason,
		}}})
	}
	send := func(in *screenv1.Input, lossy bool) {
		t.Helper()
		wire, err := proto.Marshal(in)
		if err != nil {
			t.Fatal(err)
		}
		session.onInput(wire, lossy)
	}
	send(mouse, false)
	state(false, "")
	send(clipboard(1), false)
	state(true, "capture")
	send(mouse, false)
	state(true, "")
	send(mouse, true)
	send(clipboard(ClipboardMax+1), false)
	if pipe.Len() != 0 {
		t.Fatal("input reached the helper before permission, despite capture failure, or outside its channel or size")
	}
	send(mouse, false)
	send(move, true)
	send(clipboard(2), false)
	state(false, "")
	send(move, true)
	state(true, "")
	send(mouse, false)
	session.releaseButtons() // delayed worker from the old permission loss
	state(false, "")
	session.releaseButtons()
	session.releaseButtons() // idempotent when there is no remaining release

	reader := bufio.NewReader(pipe)
	read := func() *screenv1.Input {
		t.Helper()
		kind, data, err := ReadMessage(reader)
		if err != nil || kind != KindInput {
			t.Fatalf("unexpected helper pipe operation: %v %v", kind, err)
		}
		var in screenv1.Input
		if err := protojson.Unmarshal(data, &in); err != nil {
			t.Fatal(err)
		}
		return &in
	}
	if !proto.Equal(read(), mouse) || !proto.Equal(read(), move) || !proto.Equal(read(), clipboard(2)) {
		t.Fatal("valid typed controls did not reach the helper")
	}
	up := read().GetButton()
	if up == nil || up.Down || up.Button != mouse.GetButton().Button || up.X != move.GetMove().X || up.Y != move.GetMove().Y {
		t.Fatalf("the pressed button was not released at the last known pointer: %v", up)
	}
	if !proto.Equal(read(), mouse) {
		t.Fatal("the new gesture started before release of the old one")
	}
	up = read().GetButton()
	if up == nil || up.Down || up.Button != mouse.GetButton().Button || up.X != mouse.GetButton().X || up.Y != mouse.GetButton().Y {
		t.Fatalf("the later permission loss did not release the new gesture: %v", up)
	}
	if reader.Buffered() != 0 || pipe.Len() != 0 {
		t.Fatal("an input after permission loss or a duplicate release reached the helper")
	}
}
