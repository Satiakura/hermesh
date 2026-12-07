package owner

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"regexp"

	"connectrpc.com/connect"
)

const mobileChatGPTDisconnectMethod = "chatgpt/disconnect_exact"

var mobileChatGPTDisconnectDigest = regexp.MustCompile(`^[0-9a-f]{64}$`)

func ValidMobileHerChatGPTDisconnect(target MobileHerModelTarget, ref string) bool {
	return screenID(target.Owner, 'o') && mobileBrowserDevice.MatchString(target.Device) && screenID(target.Machine, 'm') &&
		len(target.Locale) <= 64 && mobileChatGPTDisconnectDigest.MatchString(ref)
}

func (s mobileChatGPTStatus) disconnectRef(target MobileHerModelTarget) string {
	if s.State != "connected" || !s.ready() || !mobileChatGPTDisconnectDigest.MatchString(s.DisconnectRef) {
		return ""
	}
	h := sha256.New()
	for _, part := range []string{"mobile-her-chatgpt-disconnect", target.Owner, target.Device, target.Machine, s.DisconnectRef} {
		h.Write([]byte(part))
		h.Write([]byte{0})
	}
	return hex.EncodeToString(h.Sum(nil))
}

type mobileChatGPTDisconnectReceipt struct {
	DisconnectRef       string `json:"disconnectRef"`
	Disconnected        bool   `json:"disconnected"`
	RevocationConfirmed bool   `json:"revocationConfirmed"`
}

func (d *Device) DisconnectMobileHerChatGPT(ctx context.Context, target MobileHerModelTarget, ref string) (*mobileChatGPTDisconnectReceipt, error) {
	if !ValidMobileHerChatGPTDisconnect(target, ref) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("review the connected ChatGPT subscription"))
	}
	call, err := d.mobileHerEnvironment(ctx, target)
	if err != nil {
		return nil, err
	}
	var before mobileChatGPTStatus
	if err := call(ctx, "chatgpt/status", []byte("{}"), &before); err != nil {
		return nil, err
	}
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected ChatGPT connection changed"))
	if before.disconnectRef(target) != ref {
		return nil, changed
	}
	body, _ := json.Marshal(struct {
		Ref string `json:"disconnect_ref"`
	}{before.DisconnectRef})
	var applied struct {
		Disconnected        *bool
		RevocationConfirmed *bool `json:"revocation_confirmed"`
	}
	if err := call(ctx, mobileChatGPTDisconnectMethod, body, &applied); err != nil {
		return nil, err
	}
	if applied.Disconnected == nil || !*applied.Disconnected || applied.RevocationConfirmed == nil {
		return nil, changed
	}
	var after mobileChatGPTStatus
	if err := call(ctx, "chatgpt/status", []byte("{}"), &after); err != nil {
		return nil, err
	}
	if after.State != "idle" || after.Connection != nil || after.DisconnectRef != "" || after.LoginID != "" || after.Page != "" {
		return nil, changed
	}
	return &mobileChatGPTDisconnectReceipt{ref, true, *applied.RevocationConfirmed}, nil
}
