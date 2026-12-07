package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"regexp"
	"time"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
	"github.com/hermeshai/hermesh/internal/owner"
)

const (
	herModelKeyOfferAlias     = "AndroidHerModelKeyOffer"
	herModelKeyAddAlias       = "AndroidHerModelKeyAdd"
	herModelKeyEditOfferAlias = "AndroidHerModelKeyEditOffer"
	herModelKeyUpdateAlias    = "AndroidHerModelKeyUpdate"
)

var (
	herModelKeyOwner   = regexp.MustCompile(`^o_[a-z2-7]{24}$`)
	herModelKeyDevice  = regexp.MustCompile(`^[a-z2-7]{52}$`)
	herModelKeyMachine = regexp.MustCompile(`^m_[a-z2-7]{24}$`)
	herModelKeyRef     = regexp.MustCompile(`^[0-9a-f]{64}$`)
)

type mobileHerModelKeyRequest struct {
	target owner.MobileHerModelTarget
	ref    string
	token  string
	action string
}

type mobileHerModelKeyProof struct {
	request mobileHerModelKeyRequest
	lease   context.Context
}

func decodeMobileHerModelKeyHeader(data []byte, write, edit bool) (mobileHerModelKeyRequest, bool) {
	var req mobileHerModelKeyRequest
	if len(data) > 768 || !utf8.Valid(data) {
		return req, false
	}
	dec := json.NewDecoder(bytes.NewReader(data))
	if token, err := dec.Token(); err != nil || token != json.Delim('{') {
		return req, false
	}
	// Use literal keys to reject aliases, duplicate fields, and explicit null
	// instead of the more permissive Go struct JSON decoding.
	fields := map[string]*string{
		"owner": &req.target.Owner, "device": &req.target.Device, "machine": &req.target.Machine,
		"locale": &req.target.Locale, "keyRef": &req.ref,
	}
	if write {
		fields["token"] = &req.token
	}
	if edit {
		fields["action"] = &req.action
	}
	for dec.More() {
		token, err := dec.Token()
		name, stringKey := token.(string)
		dst, ok := fields[name]
		if err != nil || !stringKey || !ok {
			return req, false
		}
		delete(fields, name)
		var value *string
		if dec.Decode(&value) != nil || value == nil {
			return req, false
		}
		*dst = *value
	}
	if closeToken, err := dec.Token(); err != nil || closeToken != json.Delim('}') || dec.Decode(new(any)) != io.EOF ||
		!herModelKeyOwner.MatchString(req.target.Owner) || !herModelKeyDevice.MatchString(req.target.Device) ||
		!herModelKeyMachine.MatchString(req.target.Machine) || !herModelKeyRef.MatchString(req.ref) ||
		len(req.target.Locale) > 64 || bytes.IndexFunc([]byte(req.target.Locale), unicode.IsControl) >= 0 ||
		write && !herModelKeyRef.MatchString(req.token) || edit && req.action != "replace" && req.action != "remove" {
		return req, false
	}
	return req, true
}

func (c *Core) herModelKeyRequest(method string, input []byte, timeout time.Duration) ([]byte, string, string) {
	// Delimit the non-secret JSON header from the key so neither Java nor the
	// Go decoder copies the credential into an immutable string.
	write := method == herModelKeyAddAlias || method == herModelKeyUpdateAlias
	edit := method == herModelKeyEditOfferAlias || method == herModelKeyUpdateAlias
	header := input
	var key []byte
	var split bool
	if write {
		defer clear(input)
		header, key, split = bytes.Cut(input, []byte{'\n'})
	}
	const invalid = "Select a supported Her model provider and review the key action."
	const failure = "Could not confirm the model key change. Refresh the provider before trying again."
	req, valid := decodeMobileHerModelKeyHeader(header, write, edit)
	needsKey := write && req.action != "remove"
	if !valid || split != needsKey || needsKey && (len(key) < 1 || len(key) > 4096 ||
		bytes.IndexFunc(key, func(r rune) bool { return r < 0x21 || r > 0x7E }) >= 0) {
		return nil, "invalid_argument", invalid
	}

	const unavailable = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil || lease.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if timeout <= 0 || timeout > 45*time.Second {
		timeout = 45 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	if c.o == nil {
		return nil, "unavailable", unavailable
	}
	var result any
	var err error
	if write {
		if !c.takeHerModelKeyProof(lease, req) {
			return nil, "failed_precondition", "The model key review expired. Review the provider again."
		}
		if edit {
			result, err = c.o.UpdateMobileHerModelKey(ctx, req.target, req.ref, req.action, req.token, key)
		} else {
			result, err = c.o.AddMobileHerModelKey(ctx, req.target, req.ref, req.token, key)
		}
	} else if edit {
		offer, offerErr := c.o.PrepareMobileHerModelKeyEdit(ctx, req.target, req.ref, req.action)
		if offerErr == nil {
			if offer == nil || offer.KeyRef != req.ref || offer.Action != req.action || !herModelKeyRef.MatchString(offer.Token) {
				return nil, "unavailable", failure
			}
			req.token = offer.Token
			c.rememberHerModelKeyProof(lease, req)
		}
		result, err = offer, offerErr
	} else {
		offer, offerErr := c.o.PrepareMobileHerModelKey(ctx, req.target, req.ref)
		if offerErr == nil {
			req.token = offer.Token
			c.rememberHerModelKeyProof(lease, req)
		}
		result, err = offer, offerErr
	}
	if lease.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if err != nil {
		code := connect.CodeOf(err)
		switch code {
		case connect.CodeUnimplemented:
			return nil, code.String(), "This Her computer does not support protected model key changes."
		case connect.CodePermissionDenied:
			return nil, code.String(), "The model key was not accepted."
		case connect.CodeFailedPrecondition:
			return nil, code.String(), "The model key review expired. Review the provider again."
		default:
			return nil, code.String(), failure
		}
	}
	data, err := json.Marshal(result)
	if err != nil {
		return nil, "internal", failure
	}
	if lease.Err() != nil {
		return nil, "unavailable", unavailable
	}
	return data, "", ""
}

func (c *Core) rememberHerModelKeyProof(lease context.Context, req mobileHerModelKeyRequest) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.foregroundLease == lease && herModelKeyRef.MatchString(req.token) && lease.Err() == nil {
		c.herModelKey = &mobileHerModelKeyProof{request: req, lease: lease}
	}
}

func (c *Core) takeHerModelKeyProof(lease context.Context, req mobileHerModelKeyRequest) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	proof := c.herModelKey
	if proof == nil || c.foregroundLease != lease || lease.Err() != nil || proof.lease != lease || proof.request != req {
		return false
	}
	c.herModelKey = nil
	return true
}
