package owner

import (
	"context"
	"encoding/json"
	"errors"
	"maps"
	"regexp"
	"sort"
	"strconv"
	"strings"

	"connectrpc.com/connect"
)

const maxMobileHerBrowserSites = 128

var browserSiteDNSLabel = regexp.MustCompile(`^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$`)

type mobileHerBrowserSiteScope struct {
	Owner   string `json:"owner"`
	Device  string `json:"device"`
	Machine string `json:"machine"`
}

type MobileHerBrowserSitePermission struct {
	Origin string `json:"origin"`
	Level  string `json:"level"`
}

type MobileHerBrowserSitePermissions struct {
	mobileHerBrowserSiteScope
	Version string                           `json:"version"`
	Sites   []MobileHerBrowserSitePermission `json:"sites"`
}

type MobileHerBrowserSitePermissionReceipt struct {
	mobileHerBrowserSiteScope
	MobileHerBrowserSitePermission
	Version string `json:"version"`
}

// Accept only an already-canonical HTTPS DNS origin, never a pattern, path,
// credentials, URL spelling alias, or a string that would need TOML escaping.
func validMobileHerBrowserSite(origin string) bool {
	host, ok := strings.CutPrefix(origin, "https://")
	if !ok || len(origin) > len("https://")+253+6 {
		return false
	}
	if name, port, hasPort := strings.Cut(host, ":"); hasPort {
		n, err := strconv.ParseUint(port, 10, 16)
		if err != nil || n == 0 || n == 443 || strconv.FormatUint(n, 10) != port {
			return false
		}
		host = name
	}
	labels := strings.Split(host, ".")
	if len(host) > 253 || len(labels) < 2 {
		return false
	}
	last := labels[len(labels)-1]
	if last == "" || last[0] < 'a' || last[0] > 'z' || last == "local" || last == "localhost" || last == "localdomain" {
		return false
	}
	for _, label := range labels {
		if !browserSiteDNSLabel.MatchString(label) {
			return false
		}
	}
	return true
}

func ValidMobileHerBrowserSiteRevocation(origin, level, version string) bool {
	return validMobileHerBrowserSite(origin) && (level == "act" || level == "navigate") &&
		version != "absent" && mobileBrowserVersion.MatchString(version)
}

func browserSiteKey(origin string) string { return `browser.sites."` + origin + `"` }

func browserSiteScope(t MobileHerModelTarget) mobileHerBrowserSiteScope {
	return mobileHerBrowserSiteScope{Owner: t.Owner, Device: t.Device, Machine: t.Machine}
}

func (d *Device) ListMobileHerBrowserSitePermissions(ctx context.Context, target MobileHerModelTarget) (*MobileHerBrowserSitePermissions, error) {
	if !mobileBrowserDevice.MatchString(target.Device) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her browser environment"))
	}
	call, err := d.mobileHerEnvironment(ctx, target)
	if err != nil {
		return nil, err
	}
	cfg, err := call.readBrowserConfig(ctx)
	if err != nil {
		return nil, err
	}
	version := cfg.userVersion()
	if version == "" {
		return nil, connect.NewError(connect.CodeUnimplemented, errors.New("Her does not report versioned user site permissions"))
	}
	sites := make([]MobileHerBrowserSitePermission, 0)
	if version != "absent" {
		for origin, level := range cfg.Config.Browser.Sites {
			if !ValidMobileHerBrowserSiteRevocation(origin, level, version) || cfg.Origins[browserSiteKey(origin)] != "user" {
				continue
			}
			if len(sites) == maxMobileHerBrowserSites {
				return nil, connect.NewError(connect.CodeResourceExhausted, errors.New("too many saved Her site permissions"))
			}
			sites = append(sites, MobileHerBrowserSitePermission{Origin: origin, Level: level})
		}
	}
	sort.Slice(sites, func(i, j int) bool { return sites[i].Origin < sites[j].Origin })
	return &MobileHerBrowserSitePermissions{mobileHerBrowserSiteScope: browserSiteScope(target), Version: version, Sites: sites}, nil
}

func (d *Device) RevokeMobileHerBrowserSitePermission(ctx context.Context, target MobileHerModelTarget, origin, level, version string) (*MobileHerBrowserSitePermissionReceipt, error) {
	if !mobileBrowserDevice.MatchString(target.Device) || !ValidMobileHerBrowserSiteRevocation(origin, level, version) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her site permission"))
	}
	call, err := d.mobileHerEnvironment(ctx, target)
	if err != nil {
		return nil, err
	}
	cfg, err := call.readBrowserConfig(ctx)
	if err != nil {
		return nil, err
	}
	key := browserSiteKey(origin)
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected Her site permission changed"))
	if cfg.userVersion() != version || cfg.Origins[key] != "user" || cfg.Config.Browser.Sites[origin] != level {
		return nil, changed
	}
	type edit struct {
		Key   string `json:"key_path"`
		Value string `json:"value"`
	}
	params, _ := json.Marshal(struct {
		Layer   string `json:"layer"`
		Version string `json:"expected_version"`
		Edits   []edit `json:"edits"`
	}{"user", version, []edit{{Key: key, Value: "ask"}}})
	var written struct{ Status, Version string }
	if err := call(ctx, "config/write", params, &written); err != nil {
		return nil, err
	}
	if written.Status != "ok" || written.Version == version || written.Version == "absent" || !mobileBrowserVersion.MatchString(written.Version) {
		return nil, changed
	}
	after, err := call.readBrowserConfig(ctx)
	if err != nil {
		return nil, err
	}
	want := maps.Clone(cfg.Config.Browser.Sites)
	want[origin] = "ask"
	if after.userVersion() != written.Version || after.Origins[key] != "user" || !maps.Equal(after.Config.Browser.Sites, want) {
		return nil, changed
	}
	return &MobileHerBrowserSitePermissionReceipt{mobileHerBrowserSiteScope: browserSiteScope(target),
		MobileHerBrowserSitePermission: MobileHerBrowserSitePermission{Origin: origin, Level: "ask"},
		Version:                        written.Version}, nil
}
