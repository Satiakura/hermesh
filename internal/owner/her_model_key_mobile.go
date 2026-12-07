package owner

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"regexp"
	"slices"
	"time"

	"connectrpc.com/connect"
	"github.com/hermeshai/hermesh/internal/herhost"
)

var mobileHerModelKeyRef = regexp.MustCompile(`^[0-9a-f]{64}$`)

type mobileHerModelKeyOffer struct {
	KeyRef       string `json:"keyRef"`
	Token        string `json:"token"`
	ProviderName string `json:"providerName"`
	Action       string `json:"action,omitempty"`
}

type mobileHerModelKeyResult struct {
	KeyRef       string `json:"keyRef"`
	Added        bool   `json:"added"`
	Verified     bool   `json:"verified"`
	Verification string `json:"verification"`
	ModelCount   int    `json:"modelCount"`
}

type mobileHerModelKeyEditResult struct {
	KeyRef     string `json:"keyRef"`
	Action     string `json:"action"`
	Updated    bool   `json:"updated"`
	Verified   bool   `json:"verified,omitempty"`
	ModelCount int    `json:"modelCount,omitempty"`
}

type mobileHerModelKeyProof struct {
	target   MobileHerModelTarget
	owner    *Owner
	offer    mobileHerModelKeyOffer
	provider string
	remote   string
	expires  time.Time
}

func (row mobileHerProviderWire) keyRef(target MobileHerModelTarget) string {
	if !herhost.ValidHerModelKeyProvider(row.ID) || row.Auth != "api_key" || row.Plan != nil || row.Custom != nil ||
		!(row.Credential == "stored" || row.Credential == "missing" && row.MobileKeyAdd) {
		return ""
	}
	h := sha256.New()
	for _, part := range []string{"mobile-her-add-model-key", target.Owner, target.Device, target.Machine, row.ID} {
		h.Write([]byte(part))
		h.Write([]byte{0})
	}
	return hex.EncodeToString(h.Sum(nil))
}

func (row mobileHerProviderWire) allowsKey(action string) bool {
	if action == "" {
		return row.Credential == "missing" && row.MobileKeyAdd
	}
	return validMobileHerModelKeyEdit(action) && row.Credential == "stored" && slices.Contains(row.MobileKeyActions, action)
}

func validMobileHerModelKeyEdit(action string) bool {
	return action == "replace" || action == "remove"
}

func (c mobileHerCatalogWire) exactKeyProvider(target MobileHerModelTarget, ref string) *mobileHerProviderWire {
	var match *mobileHerProviderWire
	for i := range c.Providers {
		row := &c.Providers[i]
		if row.keyRef(target) == ref {
			if match != nil {
				return nil
			}
			match = row
		}
	}
	if match != nil {
		for i := range c.Providers {
			row := &c.Providers[i]
			if row != match && row.ID == match.ID {
				return nil
			}
		}
	}
	return match
}

// Review the selected provider on the authenticated machine. The Rust review
// is bound to that Her environment, and Android receives only a local token.
func (d *Device) PrepareMobileHerModelKey(ctx context.Context, target MobileHerModelTarget, ref string) (*mobileHerModelKeyOffer, error) {
	return d.prepareMobileHerModelKey(ctx, target, ref, "")
}

func (d *Device) PrepareMobileHerModelKeyEdit(ctx context.Context, target MobileHerModelTarget, ref, action string) (*mobileHerModelKeyOffer, error) {
	if !validMobileHerModelKeyEdit(action) {
		return nil, invalidMobileHerModelKey()
	}
	return d.prepareMobileHerModelKey(ctx, target, ref, action)
}

func (d *Device) prepareMobileHerModelKey(ctx context.Context, target MobileHerModelTarget, ref, action string) (*mobileHerModelKeyOffer, error) {
	if !mobileHerModelKeyRef.MatchString(ref) {
		return nil, invalidMobileHerModelKey()
	}
	o := d.owner()
	call, err := d.mobileHerEnvironment(ctx, target)
	if err != nil {
		return nil, safeMobileHerModelKeyError(err)
	}
	catalog, err := call.modelCatalog(ctx)
	if err != nil {
		return nil, safeMobileHerModelKeyError(err)
	}
	row := catalog.exactKeyProvider(target, ref)
	if row == nil || !row.allowsKey(action) {
		return nil, changedMobileHerModelKey()
	}
	name := mobileHerModelLabel(row.Name, row.Names, target.Locale)
	if name == "" {
		return nil, changedMobileHerModelKey()
	}
	params, _ := json.Marshal(struct {
		Provider string `json:"provider"`
		Action   string `json:"action,omitempty"`
	}{row.ID, action})
	var remote struct{ Provider, Action, Token string }
	if err := call(ctx, herhost.HerModelKeyOfferMethod, params, &remote); err != nil {
		return nil, safeMobileHerModelKeyError(err)
	}
	if remote.Provider != row.ID || remote.Action != action || !mobileHerModelKeyRef.MatchString(remote.Token) {
		return nil, changedMobileHerModelKey()
	}
	offer := mobileHerModelKeyOffer{KeyRef: ref, ProviderName: name, Token: randomHex(32), Action: action}
	d.mu.Lock()
	defer d.mu.Unlock()
	if ctx.Err() != nil || d.profiles[d.current] != o {
		return nil, changedMobileHerModelKey()
	}
	d.herModelKey = &mobileHerModelKeyProof{
		target: target, owner: o, offer: offer, provider: row.ID, remote: remote.Token, expires: time.Now().Add(2 * time.Minute),
	}
	return &offer, nil
}

func (d *Device) AddMobileHerModelKey(ctx context.Context, target MobileHerModelTarget, ref, token string, key []byte) (*mobileHerModelKeyResult, error) {
	call, proof, err := d.takeMobileHerModelKeyOffer(ctx, target, ref, "", token, key)
	if err != nil {
		return nil, err
	}
	params := mobileHerModelKeyParams(proof, key)
	var receipt struct {
		Provider        string
		Saved, Verified bool
		Models          int
	}
	err = call(ctx, herhost.HerModelKeyAddMethod, params, &receipt)
	clear(params)
	if err != nil {
		return nil, safeMobileHerModelKeyError(err)
	}
	if receipt.Provider != proof.provider || !receipt.Saved || !receipt.Verified || receipt.Models < 1 || receipt.Models > 1_000_000 ||
		!proof.readback(ctx, call, "stored") {
		return nil, unverifiedMobileHerModelKey()
	}
	return &mobileHerModelKeyResult{KeyRef: ref, Added: true, Verified: true, Verification: "verified", ModelCount: receipt.Models}, nil
}

func (d *Device) UpdateMobileHerModelKey(ctx context.Context, target MobileHerModelTarget, ref, action, token string, key []byte) (*mobileHerModelKeyEditResult, error) {
	if !validMobileHerModelKeyEdit(action) {
		return nil, invalidMobileHerModelKey()
	}
	call, proof, err := d.takeMobileHerModelKeyOffer(ctx, target, ref, action, token, key)
	if err != nil {
		return nil, err
	}
	params := mobileHerModelKeyParams(proof, key)
	var receipt struct {
		Provider, Action string
		Updated          bool
		Verified         *bool
		Models           *int
	}
	err = call(ctx, herhost.HerModelKeyUpdateMethod, params, &receipt)
	clear(params)
	if err != nil {
		return nil, safeMobileHerModelKeyError(err)
	}
	if receipt.Provider != proof.provider || receipt.Action != action || !receipt.Updated {
		return nil, unverifiedMobileHerModelKey()
	}
	result := &mobileHerModelKeyEditResult{KeyRef: ref, Action: action, Updated: true}
	if action == "remove" {
		if receipt.Verified != nil || receipt.Models != nil || !proof.readback(ctx, call, "missing") {
			return nil, unverifiedMobileHerModelKey()
		}
	} else {
		if receipt.Verified == nil || !*receipt.Verified || receipt.Models == nil || *receipt.Models < 1 || *receipt.Models > 1_000_000 ||
			!proof.readback(ctx, call, "stored") {
			return nil, unverifiedMobileHerModelKey()
		}
		result.Verified, result.ModelCount = true, *receipt.Models
	}
	return result, nil
}

func (d *Device) takeMobileHerModelKeyOffer(ctx context.Context, target MobileHerModelTarget, ref, action, token string,
	key []byte,
) (mobileHerEnvironmentCall, *mobileHerModelKeyProof, error) {
	if !mobileHerModelKeyRef.MatchString(ref) || !mobileHerModelKeyRef.MatchString(token) ||
		!validMobileHerSearchKey(key, action == "remove") {
		return nil, nil, invalidMobileHerModelKey()
	}
	d.mu.Lock()
	proof := d.herModelKey
	if proof == nil || proof.owner != d.profiles[d.current] || proof.target != target ||
		proof.offer.KeyRef != ref || proof.offer.Action != action || proof.offer.Token != token ||
		!time.Now().Before(proof.expires) || ctx.Err() != nil {
		d.mu.Unlock()
		return nil, nil, changedMobileHerModelKey()
	}
	// Never retry a credential operation even if the connection or reply is lost.
	d.herModelKey = nil
	d.mu.Unlock()
	call, err := d.mobileHerEnvironment(ctx, target)
	if err != nil {
		return nil, nil, safeMobileHerModelKeyError(err)
	}
	catalog, err := call.modelCatalog(ctx)
	if err != nil {
		return nil, nil, safeMobileHerModelKeyError(err)
	}
	row := catalog.exactKeyProvider(target, ref)
	if row == nil || row.ID != proof.provider || !row.allowsKey(action) ||
		mobileHerModelLabel(row.Name, row.Names, target.Locale) != proof.offer.ProviderName {
		return nil, nil, changedMobileHerModelKey()
	}
	return call, proof, nil
}

func mobileHerModelKeyParams(proof *mobileHerModelKeyProof, key []byte) []byte {
	public, _ := json.Marshal(struct {
		Provider string `json:"provider"`
		Action   string `json:"action,omitempty"`
		Token    string `json:"token"`
	}{proof.provider, proof.offer.Action, proof.remote})
	if len(key) == 0 { // Removal never receives or submits a credential.
		return public
	}
	// Keep the candidate out of Go strings, DTOs and logs. Only the signed
	// machine receives these bytes, as a transient JSON request.
	params := make([]byte, 0, len(public)+9+2*len(key))
	params = append(params, public[:len(public)-1]...)
	params = append(params, `,"key":"`...)
	for _, b := range key {
		if b == '\\' || b == '"' {
			params = append(params, '\\')
		}
		params = append(params, b)
	}
	return append(params, '"', '}')
}

func (proof *mobileHerModelKeyProof) readback(ctx context.Context, call mobileHerEnvironmentCall, credential string) bool {
	after, err := call.modelCatalog(ctx)
	if err != nil {
		return false
	}
	saved := after.exactKeyProvider(proof.target, proof.offer.KeyRef)
	return saved != nil && saved.ID == proof.provider && saved.Credential == credential
}

func invalidMobileHerModelKey() error {
	return connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her model key request"))
}

func changedMobileHerModelKey() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("the Her model key review expired or setup changed"))
}

func unverifiedMobileHerModelKey() error {
	return connect.NewError(connect.CodeUnavailable, errors.New("the Her model key operation could not be verified"))
}

func safeMobileHerModelKeyError(err error) error {
	switch connect.CodeOf(err) {
	case connect.CodePermissionDenied:
		return connect.NewError(connect.CodePermissionDenied, errors.New("the provider rejected this model key"))
	case connect.CodeFailedPrecondition:
		return changedMobileHerModelKey()
	case connect.CodeUnimplemented:
		return connect.NewError(connect.CodeUnimplemented, errors.New("this Her version does not support reviewed model key setup"))
	default:
		return unverifiedMobileHerModelKey()
	}
}
