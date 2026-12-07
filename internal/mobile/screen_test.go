package mobile

import (
	"context"
	"testing"
	"time"

	"github.com/hermeshai/hermesh/internal/screen"
)

func TestAndroidScreenPacketsAreBoundedAndRecoverAtKeyframe(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	s := &screenPackets{ctx: ctx, wake: make(chan struct{}, 1), keyframes: make(chan struct{}, 1), needKey: true}
	frame := func(key bool) []byte {
		body := make([]byte, screen.VideoHeader+5)
		if key {
			body[0] = 1
		}
		return body
	}
	s.push(screen.KindVideo, frame(false))
	if len(s.queue) != 0 {
		t.Fatal("an initial dependent frame cannot be decoded")
	}
	s.push(screen.KindFormat, []byte(`{"width":640,"height":480}`))
	select {
	case <-s.keyframes:
	default:
		t.Fatal("a format change should request a fresh keyframe")
	}
	s.push(screen.KindClipboard, []byte("clipboard must never be forwarded"))
	s.push(screen.KindVideo, frame(true))
	for range 2 * maxScreenPackets {
		s.push(screen.KindVideo, frame(false))
	}
	if len(s.queue) != 1 || s.queue[0][0] != 'f' || !s.needKey {
		t.Fatalf("overflow must preserve format and discard the incomplete video group: %v", s.queue)
	}
	select {
	case <-s.keyframes:
	default:
		t.Fatal("decoder recovery must request one fresh keyframe")
	}
	s.push(screen.KindVideo, frame(true))
	s.push(screen.KindVideo, frame(false))
	if len(s.queue) != 3 || s.queue[1][0] != 'v' || s.queue[1][1] != 1 || s.queue[2][1] != 0 {
		t.Fatalf("a fresh keyframe must precede subsequent frames: %v", s.queue)
	}
	s.push(screen.KindVideo, make([]byte, maxScreenVideo+1))
	if len(s.queue) != 1 || s.bytes > maxScreenBytes {
		t.Fatal("an oversized video packet must not expand the queue")
	}
}

func TestAndroidClosingScreenUnblocksReader(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	c := &Core{screen: &screenPackets{id: 7, ctx: ctx, cancel: cancel, wake: make(chan struct{}, 1)}}
	result := make(chan []byte, 1)
	go func() {
		packet, _ := c.NextScreenPacket(7)
		result <- packet
	}()
	c.CloseScreen(7)
	select {
	case packet := <-result:
		if packet != nil || c.findScreen(7) != nil {
			t.Fatal("a closed screen must not return private frames")
		}
	case <-time.After(time.Second):
		t.Fatal("remote-screen reader did not close")
	}
}
