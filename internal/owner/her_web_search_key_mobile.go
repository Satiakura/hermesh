package owner

import (
	"context"
	"encoding/json"
	"errors"
	"regexp"
	"time"

	"connectrpc.com/connect"
)

var mobileHerSearchKeyToken = regexp.MustCompile(`^[0-9a-f]{64}$`)

type mobileHerWebSearchKeyOffer struct {
	Source string `json:"source"`
	Action string `json:"action"`
	Token  string `json:"token"`
}

type mobileHerWebSearchKeyResult struct {
	Source  string                    `json:"source"`
	Action  string                    `json:"action"`
	Updated bool                      `json:"updated"`
	Test    *mobileHerWebSearchTest   `json:"test,omitempty"`
	Status  *mobileHerWebSearchStatus `json:"status"`
}

type mobileHerWebSearchKeyProof struct {
	scope  MobileHerModelTarget
	offer  mobileHerWebSearchKeyOffer
	remote string
	until  time.Time
}

func (s mobileHerWebSearchSource) managesKey() bool {
	switch s.ID {
	case "brave", "bocha", "tavily":
		return s.Needs == "key" && (s.KeyState == "none" && !s.Configured || s.KeyState == "saved" && s.Configured)
	default:
		return false
	}
}

func (status *mobileHerWebSearchStatus) permitsKey(source, action string) bool {
	i := status.sourceIndex(source)
	if i < 0 || !status.Sources[i].KeyEditable {
		return false
	}
	keyState := status.Sources[i].KeyState
	return action == "add" && keyState == "none" || (action == "replace" || action == "remove") && keyState == "saved"
}

func validMobileHerKeyAction(action string) bool {
	return action == "add" || action == "replace" || action == "remove"
}

func validMobileHerSearchKey(key []byte, remove bool) bool {
	if remove {
		return len(key) == 0
	}
	if len(key) == 0 || len(key) > 4096 {
		return false
	}
	for _, b := range key {
		if b < 0x21 || b > 0x7e {
			return false
		}
	}
	return true
}

// Use an exact local offer as well as the Her daemon's expiring review. A
// host's token is never exposed to Android or used for another workspace.
func (d *Device) PrepareMobileHerWebSearchKey(ctx context.Context, target MobileHerModelTarget, source, action string) (*mobileHerWebSearchKeyOffer, error) {
	if !mobileHerSearchSourceID.MatchString(source) || !validMobileHerKeyAction(action) {
		return nil, mobileHerSearchKeyInput()
	}
	call, err := d.mobileHerEnvironment(ctx, target)
	if err != nil {
		return nil, safeMobileHerKeyError(err)
	}
	status, err := call.webSearchStatus(ctx)
	if err != nil {
		return nil, safeMobileHerKeyError(err)
	}
	if !status.permitsKey(source, action) {
		return nil, mobileHerSearchChanged()
	}
	params, _ := json.Marshal(map[string]string{"source": source, "action": action})
	var remote mobileHerWebSearchKeyOffer
	if err := call(ctx, "web_search/key_offer", params, &remote); err != nil {
		return nil, safeMobileHerKeyError(err)
	}
	if remote.Source != source || remote.Action != action || !mobileHerSearchKeyToken.MatchString(remote.Token) {
		return nil, mobileHerSearchChanged()
	}
	offer := mobileHerWebSearchKeyOffer{Source: source, Action: action, Token: randomHex(32)}
	d.mu.Lock()
	d.herWebSearchKey = &mobileHerWebSearchKeyProof{
		scope: target, offer: offer, remote: remote.Token, until: time.Now().Add(2 * time.Minute),
	}
	d.mu.Unlock()
	return &offer, nil
}

func (d *Device) UpdateMobileHerWebSearchKey(ctx context.Context, target MobileHerModelTarget, source, action, token string, key []byte) (*mobileHerWebSearchKeyResult, error) {
	if !mobileHerSearchSourceID.MatchString(source) || !validMobileHerKeyAction(action) ||
		!mobileHerSearchKeyToken.MatchString(token) || !validMobileHerSearchKey(key, action == "remove") {
		return nil, mobileHerSearchKeyInput()
	}
	call, err := d.mobileHerEnvironment(ctx, target)
	if err != nil {
		return nil, safeMobileHerKeyError(err)
	}
	d.mu.Lock()
	proof := d.herWebSearchKey
	if proof == nil || proof.scope != target ||
		proof.offer != (mobileHerWebSearchKeyOffer{Source: source, Action: action, Token: token}) || !time.Now().Before(proof.until) {
		d.mu.Unlock()
		return nil, mobileHerSearchChanged()
	}
	d.herWebSearchKey = nil
	d.mu.Unlock()
	status, err := call.webSearchStatus(ctx)
	if err != nil {
		return nil, safeMobileHerKeyError(err)
	}
	if !status.permitsKey(source, action) {
		return nil, mobileHerSearchChanged()
	}
	params, _ := json.Marshal(map[string]string{"source": source, "action": action, "token": proof.remote})
	if action != "remove" {
		// Assemble the bounded ASCII candidate in a wipeable buffer without
		// converting it to a string or storing it in the offer.
		encoded := make([]byte, 0, len(params)+9+2*len(key))
		encoded = append(encoded, params[:len(params)-1]...)
		encoded = append(encoded, `,"key":"`...)
		for _, b := range key {
			if b == '\\' || b == '"' {
				encoded = append(encoded, '\\')
			}
			encoded = append(encoded, b)
		}
		params = append(encoded, '"', '}')
	}
	var reply struct {
		Source, Action string
		Updated        *bool
		Test           *struct {
			OK    *bool
			Count *uint32
			Error string
		}
	}
	err = call(ctx, "web_search/update_key", params, &reply)
	clear(params)
	if err != nil {
		return nil, safeMobileHerKeyError(err)
	}
	if reply.Source != source || reply.Action != action || reply.Updated == nil {
		return nil, mobileHerSearchChanged()
	}
	result := &mobileHerWebSearchKeyResult{Source: source, Action: action, Updated: *reply.Updated}
	if action == "remove" {
		if !result.Updated || reply.Test != nil {
			return nil, mobileHerSearchChanged()
		}
	} else {
		test := reply.Test
		if test == nil || test.OK == nil || test.Count == nil || *test.OK != result.Updated ||
			result.Updated && test.Error != "" {
			return nil, mobileHerSearchChanged()
		}
		result.Test = &mobileHerWebSearchTest{OK: *test.OK}
		if result.Updated {
			result.Test.Count = *test.Count
		} else if kind := mobileHerWebSearchKind(test.Error); kind != "" {
			result.Test.Error = kind
		} else {
			result.Test.Error = "unknown"
		}
	}
	next, err := call.webSearchStatus(ctx)
	if err != nil {
		return nil, safeMobileHerKeyError(err)
	}
	expected := "saved"
	if action == "remove" || action == "add" && !result.Updated {
		expected = "none"
	}
	i := next.sourceIndex(source)
	if i < 0 || !next.Sources[i].KeyEditable || next.Sources[i].KeyState != expected {
		return nil, mobileHerSearchChanged()
	}
	result.Status = next
	return result, nil
}

func mobileHerSearchKeyInput() error {
	return connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her search key operation"))
}

func safeMobileHerKeyError(err error) error {
	return connect.NewError(connect.CodeOf(err), errors.New("the Her search key operation could not be verified"))
}
