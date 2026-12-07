package mobile

import (
	"bytes"
	"context"
	"strings"
	"testing"
	"time"

	"github.com/hermeshai/hermesh/internal/owner"
)

func TestAndroidHerWebSearchKeyFramingAndPrivateBody(t *testing.T) {
	core := &Core{}
	target := `{"owner":"owner","device":"device","machine":"machine","source":"brave","locale":"en"`
	token := `,"token":"` + strings.Repeat("c", 64) + `"`
	add := target + `,"action":"add"` + token
	remove := target + `,"action":"remove"` + token
	for _, tc := range []struct {
		update     bool
		body, want string
	}{
		{false, target + `,"action":"add"}`, "unavailable"},
		{false, target + `,"action":"replace"`, "invalid_argument"},
		{false, target + `,"action":"replace","token":null}`, "invalid_argument"},
		{false, target + `,"action":"replace","key":"synthetic"}`, "invalid_argument"},
		{false, target + `,"action":"create"}`, "invalid_argument"},
		{true, add + "}\nsynthetic", "unavailable"},
		{true, add + `}`, "invalid_argument"},
		{true, add + "}\n", "invalid_argument"},
		{true, add + "}\nrejected\rvalue", "invalid_argument"},
		{true, add + "}\n" + strings.Repeat("A", 4097), "invalid_argument"},
		{true, add + `,"key":"synthetic"}`, "invalid_argument"},
		{true, add + `,"url":"https://example.invalid"}` + "\nsynthetic", "invalid_argument"},
		{true, remove + `}`, "unavailable"},
		{true, remove + "}\nsynthetic", "invalid_argument"},
		{true, remove + `,"name":"another-credential"}`, "invalid_argument"},
	} {
		method := "AndroidHerWebSearchKeyOffer"
		if tc.update {
			method = "AndroidUpdateHerWebSearchKey"
		}
		input := []byte(tc.body)
		data, code, message := core.InvokeUnaryJSON(method, input, time.Second)
		if code != tc.want || data != nil || strings.Contains(message, "synthetic") {
			t.Errorf("%s: wanted %s and a redacted result, got %s", method, tc.want, code)
		}
		if tc.update && len(bytes.Trim(input, "\x00")) != 0 {
			t.Errorf("%s left candidate data in its input buffer", method)
		}
	}
}

func TestAndroidHerWebSearchKeyReviewRequiresScopeAndForeground(t *testing.T) {
	lease, cancel := context.WithCancel(t.Context())
	defer cancel()
	request := mobileHerWebSearchKeyRequest{
		MobileHerModelTarget: owner.MobileHerModelTarget{Owner: "owner", Device: "device", Machine: "machine"},
		Source:               "brave",
		Action:               "remove",
		Token:                strings.Repeat("d", 64),
	}
	core := &Core{
		foregroundLease: lease, cancelForegroundLease: cancel,
		herWebSearchKey: &mobileHerWebSearchKeyProof{request: request, lease: lease},
	}
	other := request
	other.Device = "another"
	if core.takeHerWebSearchKeyProof(lease, other) || !core.takeHerWebSearchKeyProof(lease, request) ||
		core.takeHerWebSearchKeyProof(lease, request) {
		t.Fatal("a review must be tied to the same device and consumed once")
	}
	core.herWebSearchKey = &mobileHerWebSearchKeyProof{request: request, lease: lease}
	core.resetForegroundLeaseLocked()
	if core.takeHerWebSearchKeyProof(lease, request) || core.herWebSearchKey != nil {
		t.Fatal("a review survived its foreground lease")
	}
}
