package owner

import (
	"context"
	"errors"
	"regexp"
	"strings"
	"time"
	"unicode"

	"connectrpc.com/connect"
	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	relayv1 "github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
)

type AndroidMachinePairingTarget struct {
	Owner, Device, Code, Subject string
}

var androidPairingCode = regexp.MustCompile(`^[0-9A-HJKMNP-TV-Z]{4}(-[0-9A-HJKMNP-TV-Z]{4}){2}$`)

// The relay's read endpoint only sees pending requests owned by this workspace.
// Unlike code entry via LookupPairing, opening a review neither claims a request
// nor records that the person compared a code.
func (d *Device) androidMachinePairing(ctx context.Context, target AndroidMachinePairingTarget) (
	*Owner, *identityv1.PairingRequest, *localv1.PairingDetails, func() error, error,
) {
	code := identity.NormalizePairingCode(target.Code)
	if !androidPairingCode.MatchString(code) || !screenID(target.Owner, 'o') || len(target.Device) != 52 ||
		!screenID(target.Subject, 'm') {
		return nil, nil, nil, nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid machine pairing review"))
	}
	o := d.owner()
	check := func() error {
		if ctx.Err() != nil || o == nil || d.owner() != o {
			return connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
		}
		o.mu.Lock()
		defer o.mu.Unlock()
		if o.ownerID != target.Owner || o.rootPub == nil || identity.KeyID(o.rootPub) != target.Device ||
			o.signedOut || o.removed || o.wiping || o.leavingPhase != "" {
			return connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
		}
		return nil
	}
	if err := check(); err != nil {
		return nil, nil, nil, nil, err
	}
	control, _, err := o.control(ctx)
	if err != nil {
		return nil, nil, nil, nil, err
	}
	response, err := control.GetPairingRequest(ctx, &relayv1.GetPairingRequestRequest{Code: code})
	if err != nil {
		return nil, nil, nil, nil, err
	}
	pr, details, err := o.pairingDetails(code, response.GetRequest(), response.GetExpiresAt())
	if err != nil {
		return nil, nil, nil, nil, err
	}
	if details.GetKind() != identityv1.PairingKind_PAIRING_KIND_MACHINE || details.GetSubjectId() != target.Subject {
		return nil, nil, nil, nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the reviewed machine changed"))
	}
	pending := func() error {
		if err := check(); err != nil {
			return err
		}
		if response.GetExpiresAt() == nil || response.GetExpiresAt().CheckValid() != nil ||
			!response.GetExpiresAt().AsTime().After(time.Now()) {
			return connect.NewError(connect.CodeFailedPrecondition, errors.New("the pairing request expired"))
		}
		return nil
	}
	if err := pending(); err != nil {
		return nil, nil, nil, nil, err
	}
	o.mu.Lock()
	details.Confirmed = o.byCode[code]
	o.mu.Unlock()
	return o, pr, details, pending, nil
}

func (d *Device) PreviewAndroidMachinePairing(ctx context.Context, target AndroidMachinePairingTarget) (*localv1.LookupPairingResponse, error) {
	_, _, details, _, err := d.androidMachinePairing(ctx, target)
	if err != nil {
		return nil, err
	}
	details.Label = SanitizeMachineName(details.Label)
	details.Hostname = androidPairingLabel(details.Hostname)
	details.Platform = androidPairingLabel(details.Platform)
	return &localv1.LookupPairingResponse{Details: details}, nil
}

func (d *Device) ApproveAndroidMachinePairing(ctx context.Context, target AndroidMachinePairingTarget, name string) (*localv1.ApproveMachinePairingResponse, error) {
	o, pr, _, pending, err := d.androidMachinePairing(ctx, target)
	if err != nil {
		return nil, err
	}
	id, match, err := o.approveMachineRequest(ctx, target.Code, name, pr, pending)
	o.wrote(ctx, err, true)
	if err != nil {
		return nil, err
	}
	return &localv1.ApproveMachinePairingResponse{MachineId: id, MatchCode: match}, nil
}

func androidPairingLabel(text string) string {
	text = strings.TrimSpace(strings.Map(func(r rune) rune {
		if unicode.IsControl(r) || unicode.Is(unicode.Cf, r) {
			return ' '
		}
		return r
	}, text))
	count := 0
	for i := range text {
		if count == 128 {
			return text[:i]
		}
		count++
	}
	return text
}
