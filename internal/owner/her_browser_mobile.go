package owner

import (
	"context"
	"errors"
	"path"
	"regexp"
	"strings"

	"connectrpc.com/connect"
)

// MobileHerBrowser is the Browser settings projection. The
// native browser APIs also report tabs, URLs, profiles, local paths and
// unrelated configuration, none of which belong in the Android response.
type MobileHerBrowser struct {
	Control    string                `json:"control"`
	Default    string                `json:"default"`
	Extension  string                `json:"extension"`
	Program    string                `json:"program"`
	Window     bool                  `json:"window"`
	SitePolicy string                `json:"sitePolicy"`
	Exceptions map[string]int        `json:"exceptions,omitempty"`
	Install    *mobileBrowserInstall `json:"install,omitempty"`
	CanInstall bool                  `json:"canInstall"`

	SettingsWritable       bool   `json:"settingsWritable"`
	SavedControl           string `json:"savedControl"`
	SavedDefault           string `json:"savedDefault"`
	CanEnableControl       bool   `json:"canEnableControl"`
	CanUseExtensionDefault bool   `json:"canUseExtensionDefault"`
	CanAskFirst            bool   `json:"canAskFirst"`
}

type mobileBrowserInstall struct {
	Received uint64 `json:"received"`
	Total    uint64 `json:"total,omitempty"`
}

type mobileBrowserWire struct {
	Embedded, Window bool
	Program          string
	OS, Arch         string
	Install          *mobileBrowserInstall
	Extension        *struct{ Problem string }
	CanInstall       bool `json:"can_install"`
}

type mobileBrowserConfig struct {
	Config *struct {
		Browser struct {
			Enabled, Extension *bool
			Default, Backend   string
			Executable         string
			Sites              map[string]string
		}
	}
	Origins map[string]string
	Layers  []struct {
		Layer, Version string
		Writable       bool
	}
}

var mobileBrowserDevice = regexp.MustCompile(`^[a-z2-7]{52}$`)

// ReadMobileHerBrowser reads exactly browser/status and config/read using
// the same activated profile and Her machine, without changing any settings.
func (d *Device) ReadMobileHerBrowser(ctx context.Context, ownerID, deviceID, machineID string) (*MobileHerBrowser, error) {
	return d.ReadScopedMobileHerBrowser(ctx, MobileHerModelTarget{Owner: ownerID, Device: deviceID, Machine: machineID})
}

func (d *Device) ReadScopedMobileHerBrowser(ctx context.Context, target MobileHerModelTarget) (*MobileHerBrowser, error) {
	if !mobileBrowserDevice.MatchString(target.Device) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid browser environment"))
	}
	call, err := d.mobileHerEnvironment(ctx, target)
	if err != nil {
		return nil, err
	}
	status, config, err := call.readBrowser(ctx)
	if err != nil {
		return nil, err
	}
	return projectMobileHerBrowser(status, config), nil
}

func (call mobileHerEnvironmentCall) readBrowser(ctx context.Context) (mobileBrowserWire, mobileBrowserConfig, error) {
	var status mobileBrowserWire
	if err := call(ctx, "browser/status", []byte("{}"), &status); err != nil {
		return status, mobileBrowserConfig{}, err
	}
	config, err := call.readBrowserConfig(ctx)
	if err != nil {
		if ctx.Err() != nil || connect.CodeOf(err) == connect.CodeFailedPrecondition {
			return status, config, err
		}
		// Older Her can still report its built-in browser and connected
		// extension. Do not guess which policies are in effect.
		config = mobileBrowserConfig{}
	}
	return status, config, nil
}

func (call mobileHerEnvironmentCall) readBrowserConfig(ctx context.Context) (mobileBrowserConfig, error) {
	var config mobileBrowserConfig
	err := call(ctx, "config/read", []byte(`{"layers":true}`), &config)
	return config, err
}

func projectMobileHerBrowser(status mobileBrowserWire, config mobileBrowserConfig) *MobileHerBrowser {
	out := &MobileHerBrowser{Control: "unknown", Default: "unknown", SitePolicy: "unknown",
		Program: mobileBrowserProgram(status.Program), Window: status.Window, Extension: "not_connected",
		SavedControl: "unknown", SavedDefault: "unknown"}
	if p := status.Install; p != nil && p.Received <= 16<<30 && p.Total <= 16<<30 && (p.Total == 0 || p.Received <= p.Total) {
		out.Install = p
	}
	connected := status.Extension != nil && status.Extension.Problem == ""
	switch {
	case connected:
		out.Extension = "connected"
	case status.Extension != nil:
		switch status.Extension.Problem {
		case "update_her":
			out.Extension = "update_her"
		case "update_extension":
			out.Extension = "update_extension"
		default:
			out.Extension = "incompatible"
		}
	}
	if config.Config == nil {
		return out
	}
	browser := config.Config.Browser
	used := browser.Backend == "extension"
	if browser.Extension != nil {
		used = *browser.Extension
	}
	if connected && used {
		out.Extension = "in_use"
	} else if status.Extension == nil && used {
		out.Extension = "disconnected"
	}
	control := status.Embedded || used
	if browser.Enabled != nil {
		control = *browser.Enabled
	}
	out.Control = "off"
	if control {
		out.Control = "on"
	}
	out.Default = "builtin"
	if browser.Default == "yours" && out.Extension == "in_use" {
		out.Default = "extension"
	}
	out.SitePolicy = "ask"
	if all := browser.Sites["*"]; all == "navigate" || all == "act" {
		out.SitePolicy = all
	}
	out.Exceptions = map[string]int{}
	for origin, policy := range browser.Sites {
		if origin != "*" {
			switch policy {
			case "ask", "deny", "navigate", "act":
				out.Exceptions[policy]++
			}
		}
	}
	out.SettingsWritable = config.userVersion() != ""
	out.SavedControl = config.savedControl()
	out.SavedDefault = config.savedDefault()
	out.CanAskFirst = config.userWildcard() != ""
	out.CanInstall = mobileBrowserCanInstall(status, config, out)
	return out
}

// Report a known program family, never the configurable executable path.
func mobileBrowserProgram(program string) string {
	switch strings.ToLower(path.Base(strings.ReplaceAll(program, `\`, "/"))) {
	case ".":
		return "missing"
	case "chrome", "chrome.exe", "google chrome", "google-chrome", "google-chrome-stable",
		"google chrome for testing", "google-chrome-for-testing":
		return "chrome"
	case "chromium", "chromium-browser", "chromium.exe":
		return "chromium"
	case "microsoft edge", "microsoft-edge", "microsoft-edge-stable", "msedge.exe":
		return "edge"
	case "brave browser", "brave-browser", "brave.exe":
		return "brave"
	case "vivaldi", "vivaldi.exe":
		return "vivaldi"
	default:
		return "available"
	}
}
