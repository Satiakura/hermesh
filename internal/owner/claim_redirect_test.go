package owner

import (
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1/relayv1connect"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/relay"
)

func TestSetupClaimDoesNotFollowRedirect(t *testing.T) {
	for _, status := range []int{http.StatusTemporaryRedirect, http.StatusPermanentRedirect} {
		t.Run(fmt.Sprint(status), func(t *testing.T) {
			var claims, forwarded atomic.Int32
			target := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				forwarded.Add(1)
				w.WriteHeader(http.StatusForbidden)
			}))
			t.Cleanup(target.Close)
			service, err := relay.New(relay.Config{DataDir: t.TempDir()})
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { _ = service.Close() })
			handler := service.Handler()
			const proof = "fixture-claim-code"
			server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path == relayv1connect.RelayPublicServiceClaimProcedure {
					claims.Add(1)
					http.Redirect(w, r, target.URL+relayv1connect.RelayPublicServiceClaimProcedure, status)
					return
				}
				handler.ServeHTTP(w, r)
			}))
			t.Cleanup(server.Close)

			ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
			defer cancel()
			client := server.Client()
			var redirected atomic.Int32
			client.CheckRedirect = func(*http.Request, []*http.Request) error {
				redirected.Add(1)
				return nil
			}
			d, err := Open(Config{DataDir: t.TempDir(), NoLocalMachine: true, HTTPClient: client})
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(d.Close)
			root, err := identity.GenerateKey()
			if err != nil {
				t.Fatal(err)
			}
			requests, stop := d.hub.watch(false)
			defer stop()
			go func() {
				for {
					select {
					case req := <-requests:
						sig, err := root.SignMessage(req.Message)
						_ = d.hub.complete(&localv1.CompleteSigningRequestRequest{
							RequestId: req.RequestId, Signature: sig, Rejected: err != nil,
						})
					case <-ctx.Done():
						return
					}
				}
			}()
			o := d.owner()
			_, err = o.Setup(ctx, &localv1.SetupRequest{RelayUrl: server.URL, ClaimCode: proof,
				RootPublicKey: identity.MarshalPublicKey(root.Public()), RootLabel: "Android fixture", RootPlatform: "android"})
			if err == nil || !strings.Contains(err.Error(), "claim relay:") || o.Initialized() {
				t.Fatalf("redirected claim did not fail setup: %v", err)
			}
			if claims.Load() != 1 || forwarded.Load() != 0 || redirected.Load() != 0 {
				t.Fatalf("claim requests: reviewed relay %d, redirect target %d, redirects attempted %d",
					claims.Load(), forwarded.Load(), redirected.Load())
			}
		})
	}
}
