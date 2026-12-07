//go:build android && arm64 && cgo

package main

/*
#include <stdint.h>
*/
import "C"

import (
	"context"
	"errors"
	"unsafe"

	"connectrpc.com/connect"

	"github.com/hermeshai/hermesh/internal/mobile"
)

//export hermeshAndroidOpenScreen
func hermeshAndroidOpenScreen(owner unsafe.Pointer, ownerLen C.int, machine unsafe.Pointer, machineLen C.int, interactive C.int,
	code, message **C.char) C.int64_t {
	core := current.Load()
	if core == nil {
		writeError(code, message, "unavailable", "Hermesh core is not running")
		return 0
	}
	if ownerLen <= 0 || machineLen <= 0 || ownerLen > 128 || machineLen > 128 {
		writeError(code, message, "invalid_argument", "Invalid workspace or machine")
		return 0
	}
	id, err := core.OpenScreen(goString(owner, ownerLen), goString(machine, machineLen), interactive != 0)
	if err != nil {
		screenError(code, message, err)
		return 0
	}
	return C.int64_t(id)
}

//export hermeshAndroidSetScreenInputActive
func hermeshAndroidSetScreenInputActive(id C.int64_t, active C.int) {
	if core := current.Load(); core != nil {
		core.SetScreenInputActive(int64(id), active != 0)
	}
}

//export hermeshAndroidSendScreenInput
func hermeshAndroidSendScreenInput(id C.int64_t, data unsafe.Pointer, length C.int) C.int {
	core := current.Load()
	if core == nil || length <= 0 || length > mobile.MaxScreenInputJSON {
		return 0
	}
	body := C.GoBytes(data, length)
	defer clear(body)
	if core.SendScreenInput(int64(id), body) {
		return 1
	}
	return 0
}

//export hermeshAndroidNextScreenPacket
func hermeshAndroidNextScreenPacket(id C.int64_t, out *unsafe.Pointer, outLen *C.int,
	code, message **C.char) C.int {
	core := current.Load()
	if core == nil {
		writeError(code, message, "unavailable", "Hermesh core is not running")
		return -1
	}
	packet, err := core.NextScreenPacket(int64(id))
	if err != nil {
		screenError(code, message, err)
		return -1
	}
	if packet == nil {
		return 0
	}
	writeBytes(out, outLen, packet)
	return 1
}

//export hermeshAndroidCloseScreen
func hermeshAndroidCloseScreen(id C.int64_t) {
	if core := current.Load(); core != nil {
		core.CloseScreen(int64(id))
	}
}

//export hermeshAndroidRequestScreenKeyframe
func hermeshAndroidRequestScreenKeyframe(id C.int64_t) {
	if core := current.Load(); core != nil {
		core.RequestScreenKeyframe(int64(id))
	}
}

func screenError(code, message **C.char, err error) {
	switch {
	case errors.Is(err, context.DeadlineExceeded):
		writeError(code, message, "deadline_exceeded", "Remote desktop authorization expired")
	case errors.Is(err, context.Canceled):
		writeError(code, message, "canceled", "Remote desktop was closed")
	default:
		errCode := connect.CodeOf(err)
		var rpc *connect.Error
		if errors.As(err, &rpc) {
			writeError(code, message, errCode.String(), rpc.Message())
		} else {
			writeError(code, message, errCode.String(), err.Error())
		}
	}
}
