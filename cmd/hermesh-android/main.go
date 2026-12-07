//go:build android && arm64 && cgo

// The Android app embeds only Hermesh's owner role. JNI calls dispatch in
// process through the same LocalService handler that serves the desktop app.
package main

/*
#include <stdint.h>
*/
import "C"

import (
	"bytes"
	"log/slog"
	"sync"
	"sync/atomic"
	"time"
	_ "time/tzdata" // Android does not expose zoneinfo in the standard Unix path.
	"unsafe"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	"github.com/hermeshai/hermesh/internal/mobile"
	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/reflect/protoreflect"
	"google.golang.org/protobuf/reflect/protoregistry"
)

var (
	lifecycle sync.Mutex
	current   atomic.Pointer[mobile.Core]
)

func main() {}

//export hermeshAndroidStart
func hermeshAndroidStart(dir unsafe.Pointer, dirLen C.int, code, message **C.char) {
	lifecycle.Lock()
	defer lifecycle.Unlock()
	if current.Load() != nil {
		return
	}
	core, err := mobile.StartInProcess(goString(dir, dirLen), slog.New(slog.DiscardHandler))
	if err != nil {
		writeError(code, message, "unavailable", err.Error())
		return
	}
	current.Store(core)
}

//export hermeshAndroidResume
func hermeshAndroidResume() {
	lifecycle.Lock()
	defer lifecycle.Unlock()
	if core := current.Load(); core != nil {
		core.Resume()
	}
}

//export hermeshAndroidPause
func hermeshAndroidPause() {
	lifecycle.Lock()
	defer lifecycle.Unlock()
	if core := current.Load(); core != nil {
		core.Pause()
	}
}

//export hermeshAndroidNetworkChanged
func hermeshAndroidNetworkChanged() {
	if core := current.Load(); core != nil {
		core.Reconnect()
	}
}

//export hermeshAndroidPathChanged
func hermeshAndroidPathChanged() {
	if core := current.Load(); core != nil {
		core.PathChanged()
	}
}

//export hermeshAndroidSetCellularOnly
func hermeshAndroidSetCellularOnly(value C.int) {
	if core := current.Load(); core != nil {
		core.SetCellularOnly(value != 0)
	}
}

//export hermeshAndroidUnary
func hermeshAndroidUnary(method unsafe.Pointer, methodLen C.int, req unsafe.Pointer, reqLen, timeoutMs C.int, out *unsafe.Pointer, outLen *C.int, code, message **C.char) {
	core := current.Load()
	if core == nil {
		writeError(code, message, "unavailable", "Hermesh core is not running")
		return
	}
	res, errCode, errMessage := core.InvokeUnaryJSON(goString(method, methodLen), C.GoBytes(req, reqLen), time.Duration(timeoutMs)*time.Millisecond)
	if errCode != "" {
		writeError(code, message, errCode, errMessage)
		return
	}
	writeBytes(out, outLen, res)
}

//export hermeshAndroidOpenStream
func hermeshAndroidOpenStream(method unsafe.Pointer, methodLen C.int, req unsafe.Pointer, reqLen C.int, code, message **C.char) C.int64_t {
	core := current.Load()
	if core == nil {
		writeError(code, message, "unavailable", "Hermesh core is not running")
		return 0
	}
	return C.int64_t(core.OpenJSONStream(goString(method, methodLen), C.GoBytes(req, reqLen)))
}

//export hermeshAndroidNextFrame
func hermeshAndroidNextFrame(id C.int64_t, out *unsafe.Pointer, outLen *C.int, code, message **C.char) C.int {
	core := current.Load()
	if core == nil {
		writeError(code, message, "unavailable", "Hermesh core is not running")
		return -1
	}
	res, done, errCode, errMessage := core.NextStreamFrame(int64(id))
	if errCode != "" {
		writeError(code, message, errCode, errMessage)
		return -1
	}
	if done {
		return 0
	}
	writeBytes(out, outLen, res)
	return 1
}

//export hermeshAndroidCloseStream
func hermeshAndroidCloseStream(id C.int64_t) {
	if core := current.Load(); core != nil {
		core.CloseStream(int64(id))
	}
}

//export hermeshAndroidSigningBody
func hermeshAndroidSigningBody(name unsafe.Pointer, nameLen C.int, body unsafe.Pointer, bodyLen C.int, out *unsafe.Pointer, outLen *C.int, code, message **C.char) {
	typeName := goString(name, nameLen)
	switch typeName {
	case "hermesh.identity.v1.PairingRequest", "hermesh.identity.v1.OwnerDeviceCert",
		"hermesh.identity.v1.RootCert", "hermesh.identity.v1.MachineCert", "hermesh.identity.v1.Grant",
		"hermesh.identity.v1.EraseOrder", "hermesh.identity.v1.AdminCommand":
	default:
		writeError(code, message, "invalid_argument", "Unsupported Android signing request")
		return
	}
	mt, err := protoregistry.GlobalTypes.FindMessageByName(protoreflect.FullName(typeName))
	if err != nil {
		writeError(code, message, "invalid_argument", "Unsupported Hermesh identity message")
		return
	}
	msg := mt.New()
	raw := C.GoBytes(body, bodyLen)
	if err := proto.Unmarshal(raw, msg.Interface()); err != nil || !knownFields(msg) {
		writeError(code, message, "invalid_argument", "Cannot fully decode the signing request")
		return
	}
	if cmd, ok := msg.Interface().(*identityv1.AdminCommand); ok {
		her := cmd.GetSetHer()
		if cmd.GetOpenScreen() == nil && cmd.GetMaintainProvider() == nil && (her == nil || her.GetErase()) {
			writeError(code, message, "invalid_argument", "Unsupported Android admin command")
			return
		}
	}
	if canonical, err := (proto.MarshalOptions{Deterministic: true}).Marshal(msg.Interface()); err != nil || !bytes.Equal(canonical, raw) {
		writeError(code, message, "invalid_argument", "Cannot verify the signed fields")
		return
	}
	data, err := protojson.Marshal(msg.Interface())
	if err != nil {
		writeError(code, message, "invalid_argument", "Cannot display the signing request")
		return
	}
	writeBytes(out, outLen, data)
}

//export hermeshAndroidNoticePublicKey
func hermeshAndroidNoticePublicKey(private unsafe.Pointer, privateLen C.int, out *unsafe.Pointer, outLen *C.int, code, message **C.char) {
	if privateLen != 32 {
		writeError(code, message, "invalid_argument", "Invalid notification key")
		return
	}
	secret := C.GoBytes(private, privateLen)
	defer clear(secret)
	public, err := mobile.NoticePublicKey(secret)
	if err != nil {
		writeError(code, message, "invalid_argument", "Invalid notification key")
		return
	}
	writeBytes(out, outLen, public)
}

//export hermeshAndroidOpenNotice
func hermeshAndroidOpenNotice(private unsafe.Pointer, privateLen C.int, sealed unsafe.Pointer, sealedLen C.int, out *unsafe.Pointer, outLen *C.int, code, message **C.char) {
	if privateLen != 32 || sealedLen <= 48 || sealedLen > 3000 {
		writeError(code, message, "invalid_argument", "Invalid notification")
		return
	}
	secret := C.GoBytes(private, privateLen)
	defer clear(secret)
	notice, err := mobile.OpenNoticeJSON(secret, C.GoBytes(sealed, sealedLen))
	if err != nil {
		writeError(code, message, "invalid_argument", "Invalid notification")
		return
	}
	writeBytes(out, outLen, notice)
}

// Fail closed when a remote peer supplies fields or enum values the Android
// client cannot display before signing, including those on nested messages.
func knownFields(msg protoreflect.Message) bool {
	if len(msg.GetUnknown()) != 0 {
		return false
	}
	known := true
	msg.Range(func(fd protoreflect.FieldDescriptor, v protoreflect.Value) bool {
		switch {
		case fd.IsList():
			list := v.List()
			for i := 0; i < list.Len(); i++ {
				if !knownValue(fd, list.Get(i)) {
					known = false
					break
				}
			}
		case fd.IsMap():
			v.Map().Range(func(_ protoreflect.MapKey, item protoreflect.Value) bool {
				known = knownValue(fd.MapValue(), item)
				return known
			})
		default:
			known = knownValue(fd, v)
		}
		return known
	})
	return known
}

func knownValue(fd protoreflect.FieldDescriptor, v protoreflect.Value) bool {
	switch fd.Kind() {
	case protoreflect.MessageKind, protoreflect.GroupKind:
		return knownFields(v.Message())
	case protoreflect.EnumKind:
		return fd.Enum().Values().ByNumber(v.Enum()) != nil
	default:
		return true
	}
}

func goString(p unsafe.Pointer, n C.int) string { return string(C.GoBytes(p, n)) }

func writeError(code, message **C.char, errCode, errMessage string) {
	*code, *message = C.CString(errCode), C.CString(errMessage)
}

func writeBytes(out *unsafe.Pointer, outLen *C.int, data []byte) {
	*outLen = C.int(len(data))
	if len(data) != 0 {
		*out = C.CBytes(data)
	}
}
