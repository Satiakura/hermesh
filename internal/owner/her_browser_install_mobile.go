package owner

import (
	"context"
	"encoding/json"
	"errors"
	"strings"

	"connectrpc.com/connect"
)

// This matches her_browser::launch::testing_platform. Missing OS or architecture
// is unknown, even when a host mistakes another build for an installable one.
func mobileBrowserCanInstall(status mobileBrowserWire, config mobileBrowserConfig, out *MobileHerBrowser) bool {
	if !status.CanInstall || status.Program != "" || status.Install != nil || out.Control != "on" ||
		config.Config == nil || strings.TrimSpace(config.Config.Browser.Executable) != "" ||
		config.Config.Browser.Backend == "embedded" {
		return false
	}
	switch status.OS {
	case "macos":
		return status.Arch == "aarch64" || status.Arch == "x86_64"
	case "linux":
		return status.Arch == "x86_64"
	case "windows":
		return status.Arch == "x86_64" || status.Arch == "x86"
	default:
		return false
	}
}

// InstallMobileHerBrowser uses the selected Her machine's built-in package
// installer. Nothing in an Android request can choose a URL, path or program.
func (d *Device) InstallMobileHerBrowser(ctx context.Context, target MobileHerModelTarget) (*MobileHerBrowser, error) {
	if !mobileBrowserDevice.MatchString(target.Device) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid browser environment"))
	}
	call, err := d.mobileHerEnvironment(ctx, target)
	if err != nil {
		return nil, err
	}
	before, cfg, err := call.readBrowser(ctx)
	if err != nil {
		return nil, err
	}
	if !projectMobileHerBrowser(before, cfg).CanInstall {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the browser is not ready to install; refresh its status"))
	}
	var receipt map[string]json.RawMessage
	if err := call(ctx, "browser/install", []byte("{}"), &receipt); err != nil {
		return nil, err
	}
	if receipt == nil || len(receipt) != 0 {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("the browser installation receipt did not match"))
	}
	after, cfg, err := call.readBrowser(ctx)
	if err != nil {
		return nil, err
	}
	status := projectMobileHerBrowser(after, cfg)
	if status.Program == "missing" && status.Install == nil {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("the machine did not report an installed browser or installation progress"))
	}
	return status, nil
}
