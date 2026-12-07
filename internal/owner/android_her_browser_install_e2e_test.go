package owner

import (
	"context"
	"encoding/json"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	herv1connect "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	"github.com/hermeshai/hermesh/pkg/identity"
)

type androidBrowserInstallSide struct {
	herv1connect.UnimplementedHerServiceHandler
	mu             sync.Mutex
	calls          []string
	status, config string
	progress, done string
	ack            string
	busy, release  chan struct{}
}

func (s *androidBrowserInstallSide) Call(ctx context.Context, r *herv1.CallRequest) (*herv1.CallResponse, error) {
	method := r.GetRequest().GetMethod()
	params := string(r.GetRequest().GetParams())
	if r.GetConnectionId() != "" ||
		(method == "config/read" && params != `{"layers":true}` || method != "config/read" && params != "{}") {
		return nil, connect.NewError(connect.CodeInvalidArgument, nil)
	}
	s.mu.Lock()
	s.calls = append(s.calls, method)
	switch method {
	case "browser/status":
		result := s.status
		s.mu.Unlock()
		return fixtureBrowserResult(result), nil
	case "config/read":
		result := s.config
		s.mu.Unlock()
		return fixtureBrowserResult(result), nil
	case "browser/install":
		if s.progress != "" {
			s.status = s.progress
		}
		ack, busy, release := s.ack, s.busy, s.release
		s.mu.Unlock()
		if busy != nil {
			close(busy)
			select {
			case <-release:
			case <-ctx.Done():
				return nil, ctx.Err()
			}
		}
		s.mu.Lock()
		if s.done != "" {
			s.status = s.done
		}
		s.mu.Unlock()
		if ack == "unsupported" {
			return &herv1.CallResponse{Response: &herv1.Response{Error: &herv1.Error{Code: -32601}}}, nil
		}
		return fixtureBrowserResult(ack), nil
	default:
		s.mu.Unlock()
		return nil, connect.NewError(connect.CodePermissionDenied, nil)
	}
}

func fixtureBrowserResult(result string) *herv1.CallResponse {
	return &herv1.CallResponse{Response: &herv1.Response{Result: []byte(result)}}
}

func TestAndroidHerBrowserInstallUsesFreshScopedHostAndReadback(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 35*time.Second)
	defer cancel()
	const (
		missing      = `{"os":"windows","arch":"x86_64","can_install":true,"window":true}`
		ready        = `{"os":"windows","arch":"x86_64","can_install":true,"window":true,"program":"C:/Users/private-user/Chrome For Testing/chrome.exe"}`
		working      = `{"os":"windows","arch":"x86_64","can_install":true,"install":{"received":3145728,"total":12582912}}`
		brokenCounts = `{"os":"windows","arch":"x86_64","can_install":true,"install":{"received":8,"total":7}}`
		on           = `{"config":{"browser":{"enabled":true}}}`
		off          = `{"config":{"browser":{"enabled":false}}}`
	)
	side := &androidBrowserInstallSide{status: missing, config: on}
	d, target := androidWebSearchRelay(t, ctx, side)
	for _, wrong := range []MobileHerModelTarget{
		{Owner: identity.OwnerID([]byte("another workspace")), Device: target.Device, Machine: target.Machine},
		{Owner: target.Owner, Device: strings.Repeat("a", 52), Machine: target.Machine},
		{Owner: target.Owner, Device: target.Device, Machine: identity.MachineID([]byte("another computer"))},
	} {
		if _, err := d.InstallMobileHerBrowser(ctx, wrong); err == nil {
			t.Fatal("wrong workspace, device or machine was admitted")
		}
	}
	if len(side.calls) != 0 {
		t.Fatal("invalid scope reached Her")
	}

	for _, test := range []struct{ name, status, config string }{
		{"no capability", `{"os":"windows","arch":"x86_64"}`, on},
		{"unknown architecture", `{"os":"windows","can_install":true}`, on},
		{"unsupported architecture", `{"os":"linux","arch":"aarch64","can_install":true}`, on},
		{"installed meanwhile", ready, on},
		{"another download", working, on},
		{"malformed active progress", brokenCounts, on},
		{"control off", missing, off},
		{"unknown control", missing, `{}`},
		{"custom executable", missing, `{"config":{"browser":{"enabled":true,"executable":"/example-fixture"}}}`},
		{"embedded only", missing, `{"config":{"browser":{"enabled":true,"backend":"embedded"}}}`},
	} {
		t.Run(test.name, func(t *testing.T) {
			side.mu.Lock()
			side.status, side.config, side.calls = test.status, test.config, nil
			side.mu.Unlock()
			if _, err := d.InstallMobileHerBrowser(ctx, target); connect.CodeOf(err) != connect.CodeFailedPrecondition {
				t.Fatalf("unexpected gate result: %v", err)
			}
			side.mu.Lock()
			defer side.mu.Unlock()
			if !slices.Equal(side.calls, []string{"browser/status", "config/read"}) {
				t.Fatal("precondition failure did not stop before the install RPC")
			}
		})
	}

	side.mu.Lock()
	side.status, side.config, side.calls = missing, on, nil
	side.progress, side.done, side.ack = working, ready, "{}"
	side.busy, side.release = make(chan struct{}), make(chan struct{})
	busy, release := side.busy, side.release
	side.mu.Unlock()
	initial, err := d.ReadScopedMobileHerBrowser(ctx, target)
	if err != nil || !initial.CanInstall || initial.Program != "missing" || initial.Install != nil {
		t.Fatalf("eligible host did not advertise the install action: %+v (%v)", initial, err)
	}
	type result struct {
		status *MobileHerBrowser
		err    error
	}
	completed := make(chan result, 1)
	go func() {
		status, err := d.InstallMobileHerBrowser(ctx, target)
		completed <- result{status, err}
	}()
	select {
	case <-busy:
	case <-ctx.Done():
		t.Fatal("the install never reached the fixture")
	}
	progress, readErr := d.ReadScopedMobileHerBrowser(ctx, target)
	close(release)
	got := <-completed
	if readErr != nil || progress.CanInstall || progress.Program != "missing" || progress.Install == nil ||
		progress.Install.Received != 3145728 || progress.Install.Total != 12582912 {
		t.Fatalf("host did not provide truthful in-flight progress: %+v (%v)", progress, readErr)
	}
	if got.err != nil || got.status.Program != "chrome" || got.status.CanInstall || got.status.Install != nil {
		t.Fatalf("unexpected status after acknowledgement: %+v (%v)", got.status, got.err)
	}
	wire, _ := json.Marshal(got.status)
	if strings.Contains(string(wire), "private-user") || strings.Contains(string(wire), ".exe") {
		t.Fatal("a private executable path crossed the mobile projection")
	}

	side.mu.Lock()
	if !slices.Equal(side.calls, []string{"browser/status", "config/read", "browser/status", "config/read",
		"browser/install", "browser/status", "config/read", "browser/status", "config/read"}) {
		t.Errorf("unexpected RPC sequence: %v", side.calls)
	}
	side.status, side.config, side.calls = missing, on, nil
	side.progress, side.done, side.ack, side.busy, side.release = "", "", "{}", nil, nil
	side.mu.Unlock()
	if status, err := d.InstallMobileHerBrowser(ctx, target); status != nil || connect.CodeOf(err) != connect.CodeUnavailable {
		t.Fatalf("empty acknowledgement without readback evidence implied success: %v", err)
	}

	side.mu.Lock()
	side.ack = "unsupported"
	side.mu.Unlock()
	if status, err := d.InstallMobileHerBrowser(ctx, target); status != nil || connect.CodeOf(err) != connect.CodeUnimplemented {
		t.Fatalf("older host did not fail closed: %v", err)
	}
}
