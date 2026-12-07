package owner

import (
	"context"
	"encoding/json"
	"errors"
	"maps"
	"regexp"

	"connectrpc.com/connect"
)

const (
	mobileBrowserControlKey = "browser.enabled"
	mobileBrowserDefaultKey = "browser.default"
	mobileBrowserAllSites   = `browser.sites."*"`
)

var mobileBrowserVersion = regexp.MustCompile(`^(absent|[0-9a-f]{16})$`)

func (config mobileBrowserConfig) userVersion() string {
	if config.Config == nil || config.Origins == nil {
		return ""
	}
	version := ""
	for _, row := range config.Layers {
		if row.Layer != "user" {
			continue
		}
		if version != "" || !row.Writable || !mobileBrowserVersion.MatchString(row.Version) {
			return ""
		}
		version = row.Version
	}
	return version
}

func (config mobileBrowserConfig) savedControl() string {
	if config.userVersion() == "" {
		return "unknown"
	}
	value := config.Config.Browser.Enabled
	if value == nil && config.Origins[mobileBrowserControlKey] == "" {
		return "automatic"
	}
	if value == nil || config.Origins[mobileBrowserControlKey] != "user" {
		return "unknown"
	}
	if *value {
		return "on"
	}
	return "off"
}

func (config mobileBrowserConfig) savedDefault() string {
	if config.userVersion() == "" {
		return "unknown"
	}
	value := config.Config.Browser.Default
	if value == "" && config.Origins[mobileBrowserDefaultKey] == "" {
		return "automatic"
	}
	if config.Origins[mobileBrowserDefaultKey] == "user" {
		switch value {
		case "builtin":
			return "builtin"
		case "yours":
			return "extension"
		}
	}
	return "unknown"
}

func (config mobileBrowserConfig) userWildcard() string {
	if config.userVersion() != "" && config.Origins[mobileBrowserAllSites] == "user" {
		switch policy := config.Config.Browser.Sites["*"]; policy {
		case "navigate", "act":
			return policy
		}
	}
	return ""
}

func ValidMobileHerBrowserSettings(action, expected, value string) bool {
	switch action {
	case "control":
		return value == "off" && (expected == "on" || expected == "off" || expected == "automatic")
	case "default":
		return value == "builtin" && (expected == "builtin" || expected == "extension" || expected == "automatic")
	case "sitePolicy":
		return value == "ask" && (expected == "navigate" || expected == "act")
	}
	return false
}

func (config mobileBrowserConfig) matchesBrowserSetting(action, expected string) bool {
	switch action {
	case "control":
		return config.savedControl() == expected
	case "default":
		return config.savedDefault() == expected
	case "sitePolicy":
		return config.userWildcard() == expected
	}
	return false
}

// UpdateMobileHerBrowser changes one user-layer setting on the currently
// trusted Her computer. It does not start a browser or give an agent authority
// to use one. Bypass/auto sessions do not universally honor Ask on legacy hosts.
func (d *Device) UpdateMobileHerBrowser(ctx context.Context, target MobileHerModelTarget, action, expected, value string) (*MobileHerBrowser, error) {
	if !mobileBrowserDevice.MatchString(target.Device) || !ValidMobileHerBrowserSettings(action, expected, value) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her browser setting"))
	}
	call, err := d.mobileHerEnvironment(ctx, target)
	if err != nil {
		return nil, err
	}
	before, err := call.readBrowserConfig(ctx)
	if err != nil {
		return nil, err
	}
	status, current, err := call.readBrowser(ctx)
	if err != nil {
		return nil, err
	}
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the Her browser setting changed or could not be verified"))
	version := before.userVersion()
	if version == "" || current.userVersion() != version || !before.matchesBrowserSetting(action, expected) ||
		!current.matchesBrowserSetting(action, expected) {
		return nil, changed
	}
	if expected == value {
		return projectMobileHerBrowser(status, current), nil
	}
	type edit struct {
		Key   string `json:"key_path"`
		Value any    `json:"value"`
	}
	set := edit{Key: mobileBrowserAllSites, Value: nil}
	switch action {
	case "control":
		set = edit{Key: mobileBrowserControlKey, Value: false}
	case "default":
		set = edit{Key: mobileBrowserDefaultKey, Value: "builtin"}
	}
	params, _ := json.Marshal(struct {
		Layer   string `json:"layer"`
		Version string `json:"expected_version"`
		Edits   []edit `json:"edits"`
	}{"user", version, []edit{set}})
	var written struct{ Status, Version string }
	if err := call(ctx, "config/write", params, &written); err != nil {
		return nil, err
	}
	if written.Status != "ok" || written.Version == "absent" || !mobileBrowserVersion.MatchString(written.Version) {
		return nil, changed
	}
	status, after, err := call.readBrowser(ctx)
	if err != nil {
		return nil, err
	}
	if after.userVersion() != written.Version {
		return nil, changed
	}
	if action == "sitePolicy" {
		named := maps.Clone(current.Config.Browser.Sites)
		delete(named, "*")
		if after.Origins[mobileBrowserAllSites] != "" || !maps.Equal(named, after.Config.Browser.Sites) {
			return nil, changed
		}
	} else if !after.matchesBrowserSetting(action, value) {
		return nil, changed
	}
	return projectMobileHerBrowser(status, after), nil
}
