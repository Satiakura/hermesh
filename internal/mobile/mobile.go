// Package mobile runs the owner role inside the iPhone app, in the app's own
// process: hermeshd's owner without a local machine (an iPhone approves,
// it never runs agents). It serves LocalService on a loopback port; only a
// caller with the token minted at each start may use it, since every app on
// the phone shares the loopback interface.
package mobile

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/hex"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"path/filepath"
	"sync"
	"time"

	"github.com/hermeshai/hermesh/internal/owner"
)

// Core is the running owner role.
type Core struct {
	o       *owner.Device
	handler http.Handler
	port    int
	srv     *http.Server
	token   string
	log     *slog.Logger

	mu     sync.Mutex
	ln     net.Listener // while in front (listen)
	cancel context.CancelFunc
	done   chan struct{}

	nextScreenID          int64
	screen                *screenPackets
	screenTransition      int
	connectorAuth         *mobileConnectorOp
	herDeliveryDir        string
	herDelivery           *mobileDeliveryOp
	herDeliveryEnded      string
	privateDataDir        string
	herSkillArchiveReview *mobileHerSkillArchiveProof
	herWebSearchKey       *mobileHerWebSearchKeyProof
	herModelKey           *mobileHerModelKeyProof
	herBrowserInstalling  bool
	foregroundLease       context.Context
	cancelForegroundLease context.CancelFunc

	streamsMu sync.Mutex
	nextID    int64
	streams   map[int64]*ffiStream
}

// Start opens the owner's data under dataDir, serves LocalService and keeps
// the relay connection up (Resume).
func Start(dataDir string, log *slog.Logger) (*Core, error) {
	c, err := open(dataDir, log, false)
	if err != nil {
		return nil, err
	}
	b := make([]byte, 32)
	rand.Read(b)
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		c.o.Close()
		return nil, err
	}
	c.port, c.token = ln.Addr().(*net.TCPAddr).Port, hex.EncodeToString(b)
	var protocols http.Protocols
	protocols.SetHTTP1(true)
	protocols.SetUnencryptedHTTP2(true)
	mux := http.NewServeMux()
	mux.Handle("/", c.handler)
	mux.Handle("/screen/", c.o.ScreenHandler()) // Computer Control's picture and input (owner.ScreenHandler)
	c.srv = &http.Server{Handler: c.authorize(mux), Protocols: &protocols}
	c.mu.Lock()
	c.serveLocked(ln)
	c.mu.Unlock()
	c.Resume()
	return c, nil
}

// StartInProcess opens the owner core without a TCP listener. The app uses
// the InvokeUnary and OpenStream bridges and keeps all LocalService traffic
// private to its own process.
func StartInProcess(dataDir string, log *slog.Logger) (*Core, error) {
	c, err := open(dataDir, log, true)
	if err != nil {
		return nil, err
	}
	c.Resume()
	return c, nil
}

func open(dataDir string, log *slog.Logger, inProcess bool) (*Core, error) {
	cfg := owner.Config{DataDir: filepath.Join(dataDir, "owner"), Logger: log, NoLocalMachine: true}
	if inProcess {
		cfg.OnWorkspaceErase = func(ownerID string) {
			if err := noteWorkspaceErase(dataDir, ownerID); err != nil {
				log.Warn("could not record app workspace cleanup", "err", err)
			}
		}
	}
	o, err := owner.Open(cfg)
	if err != nil {
		return nil, err
	}
	stage := filepath.Join(dataDir, "her-staged")
	cleanHerDeliveryStages(stage)
	c := &Core{o: o, handler: o.LocalHandler(), log: log, streams: map[int64]*ffiStream{}, herDeliveryDir: stage}
	if inProcess && filepath.IsAbs(dataDir) {
		c.privateDataDir = dataDir
	}
	return c, nil
}

// Port is the loopback port LocalService is served on (zero in process mode).
func (c *Core) Port() int { return c.port }

// listenLocked serves LocalService on its port again, unless it is.
func (c *Core) listenLocked() {
	if c.srv == nil || c.ln != nil {
		return
	}
	ln, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", c.port))
	if err != nil {
		c.log.Error("local API not served", "err", err)
		return
	}
	c.serveLocked(ln)
}

func (c *Core) serveLocked(ln net.Listener) {
	c.ln = ln
	go func() {
		if err := c.srv.Serve(ln); err != nil && !errors.Is(err, net.ErrClosed) {
			c.log.Error("local API stopped", "err", err)
		}
	}()
}

// Token is what callers send as "Authorization: Bearer <token>".
func (c *Core) Token() string { return c.token }

// Resume serves LocalService again and keeps the owner's relay connection
// up (the app is in front).
func (c *Core) Resume() {
	started := time.Now()
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.srv != nil {
		c.srv.SetKeepAlivesEnabled(true)
		c.listenLocked()
	}
	if c.cancel != nil {
		return
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	c.cancel, c.done = cancel, done
	c.log.Info("mobile: core resume", "listen_ms", time.Since(started).Milliseconds())
	go func() {
		defer close(done)
		c.o.Run(ctx)
	}()
}

// Pause stops listening and following the machines, and keeps the relay
// connection to try again first (the app went to the background). iOS may
// take a suspended app's listening socket back without a word, to listen
// no more after it resumed (Apple's TN2277), so it is closed here and
// opened again by Resume; calls under way go on.
func (c *Core) Pause() {
	started := time.Now()
	c.mu.Lock()
	cancel, done := c.cancel, c.done
	c.cancel, c.done = nil, nil
	c.closeScreenLocked()
	c.closeConnectorAuthLocked()
	c.closeMobileHerHistoryStreams()
	c.resetForegroundLeaseLocked()
	// Android's file picker can cover the app; only an already verified
	// stage may survive that pause.
	if c.herDelivery != nil && c.herDelivery.path == "" {
		c.closeHerDeliveryLocked()
	}
	if c.ln != nil {
		c.ln.Close()
		c.ln = nil
	}
	if c.srv != nil {
		c.srv.SetKeepAlivesEnabled(false) // nor on a connection kept open for the next call
	}
	c.mu.Unlock()
	c.o.Pause()
	if cancel != nil {
		cancel()
		<-done
	}
	c.log.Info("mobile: core pause", "after_ms", time.Since(started).Milliseconds())
}

// Guards scoped mobile actions and proofs against pause and profile changes.
func (c *Core) mobileForegroundLease() context.Context {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.cancel == nil || c.screenTransition != 0 {
		return nil
	}
	if c.foregroundLease == nil {
		c.foregroundLease, c.cancelForegroundLease = context.WithCancel(context.Background())
	}
	return c.foregroundLease
}

func (c *Core) resetForegroundLeaseLocked() {
	if c.cancelForegroundLease != nil {
		c.cancelForegroundLease()
	}
	c.foregroundLease, c.cancelForegroundLease = nil, nil
	c.herSkillArchiveReview = nil
	c.herWebSearchKey = nil
	c.herModelKey = nil
}

// SetCellularOnly records whether the phone currently uses cellular only (no
// Wi-Fi or wired interface) so direct dialing skips unreachable RFC1918 LAN IPs.
func (c *Core) SetCellularOnly(v bool) { c.o.SetCellularOnly(v) }

// Reconnect connects to the relay and the machines again: the network
// changed (Wi-Fi to cellular, say).
func (c *Core) Reconnect() { c.o.Reconnect() }

// PathChanged is Reconnect when the device's addresses changed: the system
// reports a change of the network that left its interfaces as they were.
func (c *Core) PathChanged() { c.o.PathChanged() }

func (c *Core) authorize(next http.Handler) http.Handler {
	want := []byte("Bearer " + c.token)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if subtle.ConstantTimeCompare([]byte(r.Header.Get("Authorization")), want) != 1 {
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusUnauthorized)
			w.Write([]byte(`{"code":"unauthenticated","message":"missing or wrong token"}`))
			return
		}
		next.ServeHTTP(w, r)
	})
}
