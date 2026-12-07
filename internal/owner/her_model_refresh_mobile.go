package owner

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"regexp"
	"strings"
	"time"

	"connectrpc.com/connect"
)

var mobileHerRefreshProvider = regexp.MustCompile(`^[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}$`)

type mobileHerRefreshReceipt struct {
	RefreshRef string `json:"refreshRef"`
	Refresh    string `json:"refresh"`
	FetchedAt  int64  `json:"fetchedAt,omitempty"`
}

func ValidMobileHerModelRefreshRef(ref string) bool {
	return len(ref) == sha256.Size*2 && !strings.ContainsFunc(ref, func(r rune) bool {
		return !(r >= '0' && r <= '9' || r >= 'a' && r <= 'f')
	})
}

func (v *mobileHerListingWire) summary() (status string, fetchedAt int64) {
	if v == nil || v.Source == "unsupported" {
		return "unknown", 0
	}
	status = "known"
	if v.Refreshing {
		status = "refreshing"
	} else if v.Error != nil {
		status = "failed"
	}
	if fetched, err := time.Parse(time.RFC3339, v.FetchedAt); err == nil && fetched.Unix() > 0 && fetched.Year() < 2100 {
		fetchedAt = fetched.UnixMilli()
	}
	return status, fetchedAt
}

func (row mobileHerProviderWire) refreshable() bool {
	if row.Listing == nil || !row.Listing.CanRefresh || !mobileHerRefreshProvider.MatchString(row.ID) {
		return false
	}
	switch row.Listing.Source {
	case "provider", "catalog", "config":
	default:
		return false
	}
	switch row.Auth {
	case "api_key":
		return row.Credential == "stored" || row.Credential == "env" || row.Credential == "config"
	case "none":
		return row.Credential == "not_required"
	default:
		return false
	}
}

func (row mobileHerProviderWire) refreshRef(target MobileHerModelTarget) string {
	if !mobileHerRefreshProvider.MatchString(row.ID) {
		return ""
	}
	h := sha256.New()
	for _, part := range []string{"mobile-her-model-refresh", target.Owner, target.Device, target.Machine, row.ID} {
		h.Write([]byte(part))
		h.Write([]byte{0})
	}
	return hex.EncodeToString(h.Sum(nil))
}

func matchMobileHerRefresh(providers []mobileHerProviderWire, target MobileHerModelTarget, ref string) *mobileHerProviderWire {
	var match *mobileHerProviderWire
	for i := range providers {
		row := &providers[i]
		if row.refreshRef(target) == ref {
			if match != nil {
				return nil
			}
			match = row
		}
	}
	return match
}

// RefreshMobileHerModelProvider is user initiated. Only the chosen provider's own
// configured listing may be refreshed; the daemon's exact guard checks it again.
func (d *Device) RefreshMobileHerModelProvider(ctx context.Context, target MobileHerModelTarget,
	ref string,
) (*mobileHerRefreshReceipt, error) {
	if !ValidMobileHerModelRefreshRef(ref) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("select one Her model provider"))
	}
	call, err := d.mobileHerEnvironment(ctx, target)
	if err != nil {
		return nil, err
	}
	before, err := call.modelCatalog(ctx)
	if err != nil {
		return nil, err
	}
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected Her provider changed"))
	row := matchMobileHerRefresh(before.Providers, target, ref)
	if row == nil || !row.refreshable() || row.Listing.Refreshing {
		return nil, changed
	}
	params, _ := json.Marshal(struct {
		Provider string `json:"provider"`
		Exact    bool   `json:"exact"`
	}{row.ID, true})
	var result struct{ Providers []mobileHerProviderWire }
	if err := call(ctx, "models/refresh", params, &result); err != nil {
		return nil, err
	}
	if match := matchMobileHerRefresh(result.Providers, target, ref); match == nil || match.Listing == nil {
		return nil, changed
	}
	after, err := call.modelCatalog(ctx)
	if err != nil {
		return nil, err
	}
	row = matchMobileHerRefresh(after.Providers, target, ref)
	if row == nil || row.Listing == nil {
		return nil, changed
	}
	status, fetchedAt := row.Listing.summary()
	return &mobileHerRefreshReceipt{RefreshRef: ref, Refresh: status, FetchedAt: fetchedAt}, nil
}
