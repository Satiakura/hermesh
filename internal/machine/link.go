package machine

import (
	"context"
	"errors"
	"fmt"
	"github.com/hermeshai/hermesh/pkg/metrics"
	"io"
	"math/rand/v2"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"

	"connectrpc.com/connect"
	"github.com/quic-go/quic-go"

	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/machine/v1/machinev1connect"
	relayv1 "github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1/relayv1connect"
	"github.com/hermeshai/hermesh/gen/go/hermesh/screen/v1/screenv1connect"
	"github.com/hermeshai/hermesh/gen/go/hermesh/session/v1/sessionv1connect"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/transport"
)

type tunnel struct {
	principal *Principal
	conn      io.Closer
}

// runLink keeps the relay connection up with jittered exponential backoff.
func (n *Machine) runLink(ctx context.Context) {
	backoff := time.Second
	for ctx.Err() == nil {
		d := &transport.Dialer{RelayURL: n.RelayURL(), Role: relayv1.Role_ROLE_MACHINE, Key: n.currentKey(), Credentials: n.credentials, HTTPClient: n.cfg.HTTPClient}
		conn, err := d.Dial(ctx)
		n.mu.Lock()
		n.refused = gone(err)
		refused := n.refused
		n.mu.Unlock()
		if refused {
			n.stopHerRemoved()
		}
		if refused && n.cfg.SelfErase && n.checkErase(ctx) {
			n.mu.Lock()
			n.erased = true
			n.mu.Unlock()
			return
		}
		if err != nil {
			n.log.Warn("relay connection failed", "err", err, "retry_in", backoff)
		} else {
			start := time.Now()
			n.setConnected(true)
			n.log.Info("connected to relay")
			n.serveConn(ctx, conn)
			n.setConnected(false)
			n.log.Warn("relay connection lost")
			if time.Since(start) > 10*time.Second {
				backoff = time.Second
				continue
			}
		}
		sleep := time.Duration(rand.Int64N(int64(backoff))) + backoff/2
		select {
		case <-ctx.Done():
			return
		case <-time.After(sleep):
		}
		backoff = min(backoff*2, 10*time.Second)
	}
}

func (n *Machine) setConnected(v bool) {
	n.mu.Lock()
	n.connected = v
	n.mu.Unlock()
}

func (n *Machine) serveConn(ctx context.Context, conn *transport.RelayConn) {
	lctx, cancel := context.WithCancel(ctx)
	defer cancel()
	defer conn.Close()
	go func() {
		select {
		case <-lctx.Done():
			conn.Close()
		case <-conn.Done():
			cancel()
		}
	}()
	n.mu.Lock()
	n.conn = conn
	n.mu.Unlock()
	defer func() {
		n.mu.Lock()
		if n.conn == conn {
			n.conn = nil
		}
		n.mu.Unlock()
	}()
	go n.watchUpdates(lctx, conn)
	go n.reportStatus(lctx, conn)
	go n.sendWaitingNotices(conn)
	go n.sendPendingDeltas(conn)
	go n.keepScreenServers(lctx, conn)
	go func() {
		n.registerInbox(lctx, conn)
		n.followInbox(lctx, conn)
	}()
	for {
		st, hdr, err := conn.AcceptStream()
		if err != nil {
			return
		}
		if hdr.Kind != relayv1.StreamKind_STREAM_KIND_TUNNEL {
			st.Close()
			continue
		}
		go n.serveTunnel(lctx, st, "", false)
	}
}

func (n *Machine) control(conn *transport.RelayConn) (relayv1connect.MachineControlServiceClient, error) {
	hc, err := conn.Control()
	if err != nil {
		return nil, err
	}
	return relayv1connect.NewMachineControlServiceClient(hc, "http://relay", transport.ClientNoCompression), nil
}

// reportStatus tells the relay the machine's name and version when it
// connects and again when it is renamed: nothing else about the machine goes
// to the relay (agents and the owner ask it end to end).
func (n *Machine) reportStatus(ctx context.Context, conn *transport.RelayConn) {
	for {
		c, err := n.control(conn)
		if err == nil {
			_, err = c.ReportStatus(ctx, &relayv1.ReportStatusRequest{Name: n.Name(), Version: Version})
		}
		retry := (<-chan time.Time)(nil)
		if err != nil {
			retry = time.After(5 * time.Second)
		}
		select {
		case <-ctx.Done():
			return
		case <-retry:
		case <-n.statusKick:
		}
	}
}

// watchUpdates follows what the relay has for this machine (the root chain,
// revocations, its cert, push targets, grants) while the connection lasts;
// a stream that ends before it is opened again.
func (n *Machine) watchUpdates(ctx context.Context, conn *transport.RelayConn) {
	for {
		if c, err := n.control(conn); err == nil {
			if stream, err := c.WatchUpdates(ctx, &relayv1.WatchUpdatesRequest{}); err == nil {
				for stream.Receive() {
					n.handleUpdate(stream.Msg())
				}
				stream.Close()
			}
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(5 * time.Second):
		}
	}
}

func (n *Machine) handleUpdate(u *relayv1.MachineUpdate) {
	switch v := u.Update.(type) {
	case *relayv1.MachineUpdate_RootChain:
		n.acceptRootChain(v.RootChain)
	case *relayv1.MachineUpdate_Revocations:
		n.applyRevocations(v.Revocations)
	case *relayv1.MachineUpdate_MachineCert:
		n.acceptMachineCert(v.MachineCert)
	case *relayv1.MachineUpdate_PushTargets:
		n.acceptPushTargets(v.PushTargets)
	case *relayv1.MachineUpdate_SyncTargets:
		n.acceptSyncTargets(v.SyncTargets)
	case *relayv1.MachineUpdate_Grants:
		n.acceptGrants(v.Grants)
	}
}

func (n *Machine) acceptRootChain(rc *identityv1.RootChain) {
	trust := n.currentTrust()
	if trust == nil {
		return
	}
	changed, err := trust.AcceptRootChain(rc)
	if err != nil {
		n.log.Warn("ignored root chain", "err", err)
		return
	}
	if changed {
		n.st.SetProto(kRootChain, trust.RootChain())
		n.audit.Log(AuditRecord{Kind: "root_chain", Detail: fmt.Sprintf("the owner's trusted devices changed (root cert v%d)", trust.RootVersion())})
		n.log.Info("adopted a longer owner root chain", "version", trust.RootVersion())
	}
}

func (n *Machine) acceptMachineCert(nc *identityv1.Signed) {
	trust := n.currentTrust()
	if trust == nil {
		return
	}
	_, pub, err := trust.VerifyMachineCert(nc)
	if err != nil || !pub.Equal(n.currentKey().Public()) {
		return
	}
	n.mu.Lock()
	n.machineCert = nc
	n.mu.Unlock()
	n.st.SetProto(kMachineCert, nc)
}

type principalKey struct{}

func principalFrom(ctx context.Context) *Principal {
	p, _ := ctx.Value(principalKey{}).(*Principal)
	return p
}

// tunnelPrincipal applies the same signed identity rules on every transport.
func (n *Machine) tunnelPrincipal(sub *identity.Subject) *Principal {
	if sub.Kind == identity.SubjectClient {
		n.rememberClient(sub.ID, sub.Grant)
		return &Principal{Kind: PrincipalClient, ClientID: sub.ID, Grant: sub.Grant}
	}
	if sub.Kind == identity.SubjectOwnerDevice && sub.PublicKey != nil {
		return &Principal{Kind: PrincipalOwner, ownerID: sub.ID,
			ownerDeviceKey: identity.KeyID(sub.PublicKey), ownerRootKey: sub.DeviceSignerKeyID}
	}
	return &Principal{Kind: PrincipalOwner}
}

// serveTunnel serves an agent or an owner device over raw, a tunnel the
// relay spliced or, with via non-empty, a local or direct connection
// (serveLocal / serveDirect): the end-to-end handshake, then their calls.
func (n *Machine) serveTunnel(ctx context.Context, raw net.Conn, via string, ownerOnly bool) {
	defer raw.Close()
	trust := n.currentTrust()
	if trust == nil {
		return
	}
	hsStart := time.Now()
	tc, sub, err := transport.ServerHandshake(ctx, raw, n.currentKey().CryptoSigner(), n.credentials, trust, func(s *identity.Subject) error {
		if ownerOnly && s.Kind != identity.SubjectOwnerDevice {
			return errors.New("direct tunnel requires owner device")
		}
		if s.Kind == identity.SubjectClient {
			return n.checkGrant(s.Grant)
		}
		return nil
	})
	if err != nil {
		n.audit.Log(AuditRecord{Kind: "tunnel", Decision: "deny", Reason: err.Error(), Detail: via})
		return
	}
	defer tc.Close()
	mHandshake.Since(hsStart)
	mTunnels.Add(1)
	defer mTunnels.Add(-1)
	p := n.tunnelPrincipal(sub)
	t := &tunnel{principal: p, conn: tc}
	n.mu.Lock()
	n.tunnels[t] = struct{}{}
	n.mu.Unlock()
	defer func() {
		n.mu.Lock()
		delete(n.tunnels, t)
		n.mu.Unlock()
	}()
	n.audit.Log(AuditRecord{Kind: "tunnel", Subject: p.ID(), Decision: "allow", Detail: via})
	transport.ServeH2(context.WithValue(ctx, principalKey{}, p), tc, n.handler())
}

// serveQUICTunnel serves an owner device over a direct E2E QUIC/HTTP3 connection.
func (n *Machine) serveQUICTunnel(ctx context.Context, qconn *quic.Conn, via string, ownerOnly bool) {
	defer func() { _ = qconn.CloseWithError(0, "done") }()
	trust := n.currentTrust()
	if trust == nil {
		return
	}
	sub, err := transport.VerifiedQUICSubject(trust, qconn)
	if err != nil {
		n.audit.Log(AuditRecord{Kind: "tunnel", Decision: "deny", Reason: err.Error(), Detail: via})
		return
	}
	if ownerOnly && sub.Kind != identity.SubjectOwnerDevice {
		n.audit.Log(AuditRecord{Kind: "tunnel", Decision: "deny", Reason: "direct QUIC tunnel requires owner device", Detail: via})
		return
	}
	mTunnels.Add(1)
	defer mTunnels.Add(-1)
	p := n.tunnelPrincipal(sub)
	t := &tunnel{principal: p, conn: quicCloser{qconn}}
	n.mu.Lock()
	n.tunnels[t] = struct{}{}
	n.mu.Unlock()
	defer func() {
		n.mu.Lock()
		delete(n.tunnels, t)
		n.mu.Unlock()
	}()
	n.audit.Log(AuditRecord{Kind: "tunnel", Subject: p.ID(), Decision: "allow", Detail: via})
	baseHandler := n.handler()
	h := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		baseHandler.ServeHTTP(w, r.WithContext(context.WithValue(r.Context(), principalKey{}, p)))
	})
	transport.ServeH3(ctx, qconn, h)
}

type quicCloser struct{ q *quic.Conn }

func (c quicCloser) Close() error { return c.q.CloseWithError(0, "closed") }

func (n *Machine) handler() http.Handler {
	mux := http.NewServeMux()
	opts := connect.WithHandlerOptions(connect.WithInterceptors(n.authInterceptor()), transport.NoCompression)
	mux.Handle(sessionv1connect.NewSessionServiceHandler(newMachineSessionService(n), opts))
	mux.Handle(sessionv1connect.NewMessageRewindServiceHandler(&messageRewindService{n: n}, opts))
	mux.Handle(sessionv1connect.NewActiveTurnServiceHandler(&activeTurnService{n: n}, opts))
	mux.Handle(machinev1connect.NewMachineServiceHandler(&machineService{n: n}, opts))
	mux.Handle(machinev1connect.NewMachineAdminServiceHandler(&adminService{n: n}, opts))
	mux.Handle(herv1connect.NewHerServiceHandler(&herService{n: n}, opts))
	mux.Handle(screenv1connect.NewScreenServiceHandler(&screenService{n: n}, opts))
	mux.Handle("/her/console/", n.herConsole())
	return mux
}

var errUnauthenticated = errors.New("unauthenticated")

// authInterceptor re-checks the caller's grant on every request (it may
// have been revoked since the tunnel opened) and keeps admin RPCs, Her's and
// the screen's to the owner.
func (n *Machine) authInterceptor() connect.Interceptor {
	check := func(ctx context.Context, procedure string) error {
		p := principalFrom(ctx)
		if p == nil {
			return connect.NewError(connect.CodeUnauthenticated, errUnauthenticated)
		}
		if p.Kind == PrincipalClient {
			if err := n.checkGrant(p.Grant); err != nil {
				return connect.NewError(connect.CodePermissionDenied, err)
			}
			if len(procedure) > 0 && isAdminProcedure(procedure) {
				return connect.NewError(connect.CodePermissionDenied, errors.New("owner only"))
			}
		}
		return nil
	}
	return &interceptor{check: check}
}

func isAdminProcedure(p string) bool {
	return strings.HasPrefix(p, "/"+machinev1connect.MachineAdminServiceName+"/") || strings.HasPrefix(p, "/"+herv1connect.HerServiceName+"/") ||
		strings.HasPrefix(p, "/"+screenv1connect.ScreenServiceName+"/") || strings.HasPrefix(p, "/"+sessionv1connect.MessageRewindServiceName+"/") ||
		strings.HasPrefix(p, "/"+sessionv1connect.ActiveTurnServiceName+"/")
}

type interceptor struct {
	check func(ctx context.Context, procedure string) error
}

func (i *interceptor) WrapUnary(next connect.UnaryFunc) connect.UnaryFunc {
	return func(ctx context.Context, req connect.AnyRequest) (connect.AnyResponse, error) {
		start := time.Now()
		if err := i.check(ctx, req.Spec().Procedure); err != nil {
			return nil, err
		}
		res, err := next(ctx, req)
		rpcHistogram(req.Spec().Procedure).Since(start)
		return res, err
	}
}

func (i *interceptor) WrapStreamingClient(next connect.StreamingClientFunc) connect.StreamingClientFunc {
	return next
}

func (i *interceptor) WrapStreamingHandler(next connect.StreamingHandlerFunc) connect.StreamingHandlerFunc {
	return func(ctx context.Context, conn connect.StreamingHandlerConn) error {
		if err := i.check(ctx, conn.Spec().Procedure); err != nil {
			return err
		}
		return next(ctx, conn)
	}
}

var (
	mHandshake = metrics.Default.Histogram("hermesh_machine_handshake_seconds")
	mTunnels   = metrics.Default.Gauge("hermesh_machine_tunnels_active")
	rpcHists   sync.Map
)

func rpcHistogram(procedure string) *metrics.Histogram {
	if h, ok := rpcHists.Load(procedure); ok {
		return h.(*metrics.Histogram)
	}
	method := procedure[strings.LastIndexByte(procedure, '/')+1:]
	h := metrics.Default.Histogram(`hermesh_machine_rpc_seconds{method="` + method + `"}`)
	rpcHists.Store(procedure, h)
	return h
}
