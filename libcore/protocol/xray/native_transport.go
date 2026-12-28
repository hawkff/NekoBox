package xray

import (
	"context"
	"crypto/tls"
	"errors"
	"net"
	"runtime"
	"slices"
	"sync"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/dialer"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"

	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/browser_dialer"
	"github.com/xtls/xray-core/transport/internet/grpc"
	"github.com/xtls/xray-core/transport/internet/httpupgrade"
	"github.com/xtls/xray-core/transport/internet/raw"
	"github.com/xtls/xray-core/transport/internet/splithttp"
	"github.com/xtls/xray-core/transport/internet/stat"
	xtls "github.com/xtls/xray-core/transport/internet/tls"
	"github.com/xtls/xray-core/transport/internet/websocket"
)

type nativeTransport struct {
	ctx            context.Context
	server         M.Socksaddr
	dialer         N.Dialer
	downloadDialer N.Dialer
	settings       *internet.MemoryStreamConfig
	vision         bool

	mu     sync.RWMutex
	closed bool
	pool   *nativePool
}

type nativePool struct {
	internet.Dialer
	owner       context.Context
	cancel      context.CancelFunc
	key         *internet.SocketConfig
	downloadKey *internet.SocketConfig
	closeOnce   sync.Once
	closeErr    error
}

func newNativeTransport(ctx context.Context, server option.ServerOptions, opts option.DialerOptions, raw []byte, vision bool, downloadResolver ...*option.DomainResolveOptions) (clientTransport, error) {
	target := server.Build().Unwrap()
	if target.Port == 0 || target.Addr.Zone() != "" || target.Addr.IsUnspecified() || (!target.IsIP() && !validNativeDomain(target.Fqdn)) {
		return nil, errors.New("invalid Xray stream server or port")
	}
	settings, err := nativeStreamSettings(raw, vision)
	if err != nil {
		return nil, err
	}
	if opts.BindInterface != "" || opts.Inet4BindAddress != nil || opts.Inet6BindAddress != nil || opts.BindAddressNoPort ||
		opts.UDPBindPort != 0 || opts.NetNs != "" || opts.ProtectPath != "" || opts.RoutingMark != 0 ||
		opts.NetworkStrategy != nil || len(opts.NetworkType) != 0 || len(opts.FallbackNetworkType) != 0 {
		return nil, errors.New("Xray streams cannot override platform socket protection")
	}
	if C.IsAndroid && opts.Detour == "" {
		manager := service.FromContext[adapter.NetworkManager](ctx)
		if manager == nil || !manager.AutoDetectInterface() || manager.ProtectFunc() == nil || manager.AutoDetectInterfaceFunc() == nil {
			return nil, errors.New("Xray streams require route.auto_detect_interface and platform socket protection")
		}
	}
	downloadOpts := opts
	for _, resolver := range downloadResolver {
		if resolver != nil {
			if settings.DownloadSettings == nil {
				return nil, errors.New("Xray download resolver requires downloadSettings")
			}
			downloadOpts.DomainResolver = resolver
			break
		}
	}
	d, err := newNativeDialer(ctx, opts, target.IsDomain())
	if err != nil {
		return nil, err
	}
	t := &nativeTransport{ctx: ctx, server: target, dialer: d, settings: settings, vision: vision}
	if download := settings.DownloadSettings; download != nil {
		t.downloadDialer, err = newNativeDialer(ctx, downloadOpts, download.Destination.Address.Family().IsDomain())
		if err != nil {
			return nil, err
		}
	}
	return t, nil
}

func newNativeDialer(ctx context.Context, opts option.DialerOptions, domain bool) (N.Dialer, error) {
	// Detours without an explicit resolver take the domain unchanged.
	explicit := opts.DomainResolver != nil && opts.DomainResolver.Server != ""
	if domain && (opts.Detour == "" || explicit) && (service.FromContext[adapter.DNSRouter](ctx) == nil ||
		service.FromContext[adapter.DNSTransportManager](ctx) == nil || !explicit && service.FromContext[adapter.NetworkManager](ctx) == nil) {
		return nil, errors.New("missing Xray stream resolver")
	}
	return dialer.New(ctx, opts, domain)
}

// A dialer and its socket capabilities belong to one profile and one network.
func (t *nativeTransport) currentPool() (*nativePool, error) {
	t.mu.RLock()
	current := t.pool
	t.mu.RUnlock()
	if current != nil {
		if current.owner.Err() != nil {
			return nil, net.ErrClosed
		}
		return current, nil
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.closed || t.ctx.Err() != nil {
		return nil, net.ErrClosed
	}
	if t.pool != nil {
		return t.pool, nil
	}
	settings := *t.settings
	var create internet.NewDialerFunc
	switch settings.ProtocolName {
	case "raw":
		create = internet.DialerFromFunc(raw.Dial)
	case "websocket":
		create = internet.DialerFromFunc(websocket.Dial)
	case "httpupgrade":
		create = internet.DialerFromFunc(httpupgrade.Dial)
	case "grpc":
		create = grpc.NewDialer
	case "xhttp":
		create = splithttp.NewDialer
	default:
		return nil, errors.New("unsupported Xray stream transport")
	}
	owner, cancel := context.WithCancel(t.ctx)
	settings.OwnerCtx, settings.SocketSettings = owner, new(internet.SocketConfig)
	if settings.DownloadSettings != nil {
		download := *settings.DownloadSettings
		download.OwnerCtx, download.SocketSettings = owner, new(internet.SocketConfig)
		settings.DownloadSettings = &download
	}
	d, err := create(owner, &settings)
	if err != nil {
		cancel()
		return nil, errors.New("cannot create Xray stream dialer")
	}
	pool := &nativePool{Dialer: d, owner: owner, cancel: cancel, key: settings.SocketSettings}
	pool.bindSocket(&settings, t.server, t.dialer)
	if download := settings.DownloadSettings; download != nil {
		pool.downloadKey = download.SocketSettings
		dest := download.Destination
		pool.bindSocket(download, M.ParseSocksaddrHostPort(dest.Address.String(), uint16(dest.Port)), t.downloadDialer)
	}
	context.AfterFunc(owner, func() { pool.close() })
	t.pool = pool
	return pool, nil
}

func (p *nativePool) bindSocket(settings *internet.MemoryStreamConfig, server M.Socksaddr, d N.Dialer) {
	network := xnet.Network_TCP
	if nativeHTTP3(settings) {
		network = xnet.Network_UDP
	}
	protectedSockets.Store(settings.SocketSettings, protectedSocket{network, server, func(ctx context.Context, network string, server M.Socksaddr) (net.Conn, error) {
		return p.dialSocket(ctx, d, network, server)
	}})
}

func (p *nativePool) dialSocket(ctx context.Context, d N.Dialer, network string, server M.Socksaddr) (net.Conn, error) {
	if p.owner.Err() != nil || d == nil {
		return nil, net.ErrClosed
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	dialCtx, stop := context.WithTimeout(ctx, C.TCPTimeout)
	defer stop()
	defer context.AfterFunc(p.owner, stop)()
	conn, err := d.DialContext(dialCtx, network, server)
	if err != nil || conn == nil {
		common.Close(conn)
		return nil, errors.New("protected Xray dial failed")
	}
	// REALITY and XHTTP inspect the physical socket addresses during setup.
	if dialCtx.Err() != nil || p.owner.Err() != nil || conn.LocalAddr() == nil || conn.RemoteAddr() == nil {
		conn.Close()
		return nil, errors.New("unavailable Xray stream socket")
	}
	closeSocket := sync.OnceValue(conn.Close)
	unbind := context.AfterFunc(p.owner, func() { closeSocket() })
	socket := &nativeSocket{Conn: conn, close: func() error { unbind(); return closeSocket() }}
	if network == N.NetworkUDP {
		return connectedNativeUDP(socket, server), nil
	}
	if handshake, ok := ctx.Value(p.key).(*nativeHandshake); ok {
		handshake.stop = context.AfterFunc(ctx, func() { socket.Close() })
	} else {
		// XHTTP can discard raw HTTP/1 upload sockets via sync.Pool without Close.
		runtime.AddCleanup(socket, func(close func() error) { close() }, socket.close)
	}
	return socket, nil
}

// PacketConnFromConn otherwise uses FakePacketConn, losing domain peers and the
// local address. Keep the connected dialer's deadlines and fixed destination.
func connectedNativeUDP(conn net.Conn, server M.Socksaddr) net.Conn {
	var peer net.Addr = server
	if server.IsIP() {
		peer = server.UDPAddr()
	} else {
		// A detour may resolve the domain remotely and report only its own socket.
		switch remote := conn.RemoteAddr().(type) {
		case *net.UDPAddr:
			if remote != nil && remote.Port == int(server.Port) && remote.IP.To16() != nil && !remote.IP.IsUnspecified() {
				peer = remote
			}
		case M.Socksaddr:
			if remote.IsIP() && !remote.Addr.IsUnspecified() && remote.Port == server.Port {
				peer = remote.Unwrap().UDPAddr()
			}
		}
	}
	return &xnet.PacketConnWrapper{PacketConn: &nativeDatagram{conn, peer}, Dest: peer}
}

type nativeDatagram struct {
	net.Conn
	peer net.Addr
}

func (c *nativeDatagram) ReadFrom(b []byte) (int, net.Addr, error) {
	n, err := c.Read(b)
	return n, c.peer, err
}

func (c *nativeDatagram) WriteTo(b []byte, addr net.Addr) (int, error) {
	if addr != c.peer && M.SocksaddrFromNet(addr).Unwrap() != M.SocksaddrFromNet(c.peer).Unwrap() {
		return 0, net.ErrWriteToConnected
	}
	return c.Write(b)
}

type nativeSocket struct {
	net.Conn
	close func() error
}

func (c *nativeSocket) Read(b []byte) (int, error) {
	defer runtime.KeepAlive(c)
	return c.Conn.Read(b)
}

func (c *nativeSocket) Write(b []byte) (int, error) {
	defer runtime.KeepAlive(c)
	return c.Conn.Write(b)
}

func (c *nativeSocket) Close() error { return c.close() }

// gRPC forbids concurrent SendMsg and CloseSend. The outer nativeSocket
// cancels the stream before Close waits for a flow-controlled send to finish.
type nativeGRPCStream struct {
	net.Conn
	send sync.Mutex
}

func (s *nativeGRPCStream) Write(b []byte) (int, error) {
	s.send.Lock()
	defer s.send.Unlock()
	return s.Conn.Write(b)
}

func (s *nativeGRPCStream) Close() error {
	s.send.Lock()
	defer s.send.Unlock()
	return s.Conn.Close()
}

// XHTTP detaches the HTTP request from the dial context before waiting for
// GotConn. Hand off only a wanted stream; never cancel the shared HTTP pool.
func (p *nativePool) dialXHTTP(ctx context.Context, dest xnet.Destination) (stat.Connection, error) {
	type result struct {
		conn stat.Connection
		err  error
	}
	ready := make(chan result)
	go func() {
		conn, err := p.Dial(ctx, dest)
		select {
		case ready <- result{conn, err}:
		case <-ctx.Done():
			common.Close(conn)
		}
	}()
	select {
	case r := <-ready:
		return r.conn, r.err
	case <-ctx.Done():
		return nil, ctx.Err()
	case <-p.owner.Done():
		return nil, net.ErrClosed
	}
}

type nativeHandshake struct{ stop func() bool }

func (t *nativeTransport) Dial(ctx context.Context, _ xnet.Destination) (stat.Connection, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if browser_dialer.HasBrowserDialer() {
		return nil, errors.New("external Xray browser dialer is unsupported")
	}
	pool, err := t.currentPool()
	if err != nil {
		return nil, err
	}
	dest := xnet.TCPDestination(xnet.ParseAddress(t.server.AddrString()), xnet.Port(t.server.Port))
	// gRPC streams and deferred WebSocket writes outlive the caller's dial context.
	ws, _ := t.settings.ProtocolSettings.(*websocket.Config)
	longLived := t.settings.ProtocolName == "grpc" || ws != nil && ws.Ed > 0
	streamCtx, cancel := context.WithCancel(context.WithoutCancel(ctx))
	stopCaller := context.AfterFunc(ctx, cancel)
	timer := time.AfterFunc(C.TCPTimeout, cancel)
	var handshake nativeHandshake
	dial := pool.Dial
	if t.settings.ProtocolName == "xhttp" {
		dial = pool.dialXHTTP
	} else if !longLived {
		// Close a failed handshake even when the upstream dialer returns no connection.
		streamCtx = context.WithValue(streamCtx, pool.key, &handshake)
	}
	conn, err := dial(streamCtx, dest)
	inTime := timer.Stop()
	if !stopCaller() || ctx.Err() != nil {
		inTime = false
	}
	// XHTTP returns a wait-reader with no peer even if the physical dial failed.
	if err != nil || !inTime || pool.owner.Err() != nil || t.settings.ProtocolName == "xhttp" && conn.RemoteAddr() == nil {
		cancel()
		common.Close(conn)
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		return nil, errors.New("Xray stream connection failed")
	}
	if longLived {
		if t.settings.ProtocolName == "grpc" {
			conn = &nativeGRPCStream{Conn: conn}
		}
		stop := context.AfterFunc(pool.owner, cancel)
		return &nativeSocket{Conn: conn, close: sync.OnceValue(func() error { stop(); cancel(); return conn.Close() })}, nil
	}
	if handshake.stop != nil {
		handshake.stop()
	}
	cancel()
	if config := xtls.ConfigFromStreamSettings(t.settings); config != nil && t.settings.ProtocolName == "raw" {
		secured, ok := conn.(*xtls.UConn)
		if !ok || !validRawTLSState(secured.ConnectionState(), config, t.vision) {
			conn.Close()
			return nil, errors.New("unexpected Xray TLS version or protocol")
		}
	}
	return conn, nil
}

func validRawTLSState(state tls.ConnectionState, config *xtls.Config, vision bool) bool {
	if (vision || config.MinVersion == "1.3") && state.Version != tls.VersionTLS13 || config.MaxVersion == "1.2" && state.Version != tls.VersionTLS12 {
		return false
	}
	return state.Version >= tls.VersionTLS12 && (len(config.NextProtocol) == 0 || slices.Contains(config.NextProtocol, state.NegotiatedProtocol))
}

func (t *nativeTransport) reset(closeTransport bool) error {
	t.mu.Lock()
	t.closed = t.closed || closeTransport
	pool := t.pool
	if pool == nil {
		t.mu.Unlock()
		return nil
	}
	t.pool = nil
	pool.cancel()
	t.mu.Unlock()
	return pool.close()
}

func (p *nativePool) close() error {
	p.closeOnce.Do(func() {
		protectedSockets.Delete(p.key)
		if p.downloadKey != nil {
			protectedSockets.Delete(p.downloadKey)
		}
		p.closeErr = common.Close(p.Dialer)
	})
	return p.closeErr
}

func (t *nativeTransport) InterfaceUpdated(context.Context) { t.reset(false) }
func (t *nativeTransport) Close() error                     { return t.reset(true) }
