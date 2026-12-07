package owner

import (
	"errors"
	"slices"
	"testing"

	"google.golang.org/protobuf/proto"

	screenv1 "github.com/hermeshai/hermesh/gen/go/hermesh/screen/v1"
)

func TestAndroidScreenInputRequiresLocalAndFreshHostPermission(t *testing.T) {
	c := NewScreenControls()
	ordinary := ScreenInput{Data: []byte("key")}
	if c.Submit(ordinary) {
		t.Fatal("a pending screen cannot queue input")
	}
	c.permission(true)
	c.connection(true)
	if c.Submit(ordinary) {
		t.Fatal("host permission alone cannot activate an invisible screen")
	}
	c.SetActive(true)
	events := []ScreenInput{
		{Move: true, Data: []byte("move1")},
		{Move: true, Data: []byte("move2")},
		ordinary,
		{Move: true, Data: []byte("move3")},
	}
	for _, ev := range events {
		if !c.Submit(ev) {
			t.Fatal("a permitted foreground screen should accept valid input")
		}
	}
	var sent []string
	dispatch := func(input ScreenInput) error {
		sent = append(sent, string(input.Data))
		return nil
	}
	for range len(events) {
		if err := c.dispatch(dispatch); err != nil {
			t.Fatal(err)
		}
	}
	if !slices.Equal(sent, []string{"move2", "key", "move3"}) {
		t.Fatalf("only adjacent pointer moves may be coalesced: %q", sent)
	}
	if !c.Submit(ScreenInput{Data: []byte("pending key")}) {
		t.Fatal("expected a live input")
	}
	c.permission(false)
	c.SetActive(true)
	pointer, err := proto.Marshal(&screenv1.Input{
		Event: &screenv1.Input_ShowPointer{ShowPointer: &screenv1.ShowPointer{Shown: false}},
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := c.dispatch(dispatch); err != nil || len(sent) != 3 ||
		c.Submit(ordinary) || c.Submit(ScreenInput{Data: pointer}) {
		t.Fatal("permission withdrawal clears pending input and cannot be reversed by the frontend")
	}
	c.connection(false)
	c.connection(true)
	if c.Submit(ordinary) {
		t.Fatal("reconnection cannot reuse an earlier permission")
	}
	c.permission(true)
	if !c.Submit(ScreenInput{Data: []byte("new input")}) {
		t.Fatal("a fresh host State can restore explicitly active input")
	}
	c.SetActive(false)
	if err := c.dispatch(dispatch); err != nil || len(sent) != 3 {
		t.Fatal("late local disarming must discard, not flush, pending input")
	}
}

func TestAndroidScreenDisarmingOrFailedReliableSendNeverReplaysHeldInput(t *testing.T) {
	c := NewScreenControls()
	c.connection(true)
	c.permission(true)
	c.SetActive(true)
	if !c.Submit(ScreenInput{Data: []byte("down"), Button: screenv1.MouseButton_MOUSE_BUTTON_LEFT, Down: true}) {
		t.Fatal("a foreground drag should start")
	}
	if err := c.dispatch(func(ScreenInput) error { return nil }); err != nil {
		t.Fatal(err)
	}
	c.SetActive(false)
	if err := c.dispatch(func(ScreenInput) error {
		t.Error("disarming must not synthesize a host release")
		return nil
	}); !errors.Is(err, errScreenInputLost) {
		t.Fatalf("the transport should close so the host releases the held button: %v", err)
	}
	c = NewScreenControls()
	c.connection(true)
	c.permission(true)
	c.SetActive(true)
	if !c.Submit(ScreenInput{Data: []byte("first")}) || !c.Submit(ScreenInput{Data: []byte("second")}) {
		t.Fatal("expected valid inputs")
	}
	writes := 0
	send := func(ScreenInput) error { writes++; return errors.New("write failed") }
	if c.dispatch(send) == nil || c.dispatch(send) == nil || writes != 1 || c.Allowed() {
		t.Fatal("a failed reliable send stops the session without retrying or flushing the rest")
	}
}
