package xray

import (
	"context"
	stdtls "crypto/tls"
	"encoding/base64"
	"encoding/hex"
	"net"
	"reflect"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/common/tls"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/transport/v2ray"
	"github.com/sagernet/sing/common"
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/common/ntp"

	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/reality"
	"github.com/xtls/xray-core/transport/internet/stat"
	xtls "github.com/xtls/xray-core/transport/internet/tls"
)

var _ internet.Dialer = (*transport)(nil)

type transport struct {
	server           M.Socksaddr
	dialer           N.Dialer
	client           adapter.V2RayClientTransport
	handshake        func(context.Context, net.Conn) (net.Conn, error)
	handshakeTimeout time.Duration
}

func newTransport(ctx context.Context, logger log.ContextLogger, server option.ServerOptions, opts option.DialerOptions, tlsOptions *option.OutboundTLSOptions, transportOptions *option.V2RayTransportOptions, vision bool) (*transport, error) {
	if server.Server == "" || server.ServerPort == 0 {
		return nil, E.New("missing Xray server address or port")
	}
	d, err := dialer.New(ctx, opts, server.ServerIsDomain())
	if err != nil {
		return nil, err
	}
	t := &transport{server: server.Build(), dialer: d}
	security := common.PtrValueOrDefault(tlsOptions)
	// Both clients decode into a fixed eight-byte short ID.
	if r := security.Reality; r != nil && r.Enabled && len(r.ShortID) > 16 {
		return nil, E.New("REALITY short_id exceeds 8 bytes")
	}
	stream := common.PtrValueOrDefault(transportOptions)
	if vision {
		if stream.Type != "" || !security.Enabled {
			return nil, E.New("Xray Vision requires TCP with TLS or REALITY")
		}
		if err := t.configureVision(ctx, security); err != nil {
			return nil, err
		}
		return t, nil
	}
	config, err := tls.NewClientWithOptions(tls.ClientOptions{
		Context: ctx, Logger: logger, ServerAddress: server.Server, Options: security,
		DomainResolver: opts.DomainResolver, KTLSCompatible: stream.Type == "",
	})
	if err != nil {
		return nil, err
	}
	if stream.Type != "" {
		t.client, err = v2ray.NewClientTransport(ctx, d, t.server, stream, config)
		if err != nil {
			return nil, E.Cause(err, "create client transport: ", stream.Type)
		}
	} else if config != nil {
		t.dialer = tls.NewDialer(d, config)
	}
	return t, nil
}

// Vision accesses the TLS buffers through Xray's concrete connection types.
func (t *transport) configureVision(ctx context.Context, o option.OutboundTLSOptions) error {
	// Allowlist settings so no unsupported verification option is silently lost.
	if !reflect.DeepEqual(o, option.OutboundTLSOptions{
		Enabled: true, ServerName: o.ServerName, ALPN: o.ALPN,
		UTLS: o.UTLS, Reality: o.Reality, HandshakeTimeout: o.HandshakeTimeout,
	}) {
		return E.New("Xray Vision requires verified TLS and only supports server_name, alpn, handshake_timeout, utls and reality")
	}
	t.handshakeTimeout = o.HandshakeTimeout.Build()
	if t.handshakeTimeout <= 0 {
		t.handshakeTimeout = C.TCPTimeout
	}
	name := o.ServerName
	if name == "" {
		name = t.server.AddrString()
	}
	u := common.PtrValueOrDefault(o.UTLS)
	if u.Enabled {
		// REALITY needs a modern TLS 1.3 key share; uTLS supplies its own ALPN.
		switch u.Fingerprint {
		case "", "chrome", "firefox", "safari", "random":
		default:
			return E.New("unsupported Xray Vision fingerprint")
		}
		if len(o.ALPN) != 0 {
			return E.New("Xray Vision with uTLS does not support custom ALPN")
		}
	}
	if r := o.Reality; r != nil && r.Enabled {
		if !u.Enabled || name == "." || !M.IsDomainName(name) {
			return E.New("Xray Vision REALITY requires uTLS and a domain server_name")
		}
		if len(r.PublicKey) != base64.RawURLEncoding.EncodedLen(32) {
			return E.New("invalid REALITY public_key length")
		}
		key, err := base64.RawURLEncoding.Strict().DecodeString(r.PublicKey)
		if err != nil || len(key) != 32 {
			return E.New("invalid REALITY public_key")
		}
		config := &reality.Config{
			ServerName: name, Fingerprint: u.Fingerprint, PublicKey: key, ShortId: make([]byte, 8),
			// Xray indexes five ranges on verification failure.
			SpiderX: "/", SpiderY: make([]int64, 10),
		}
		if _, err := hex.Decode(config.ShortId, []byte(r.ShortID)); err != nil {
			return E.New("invalid REALITY short_id")
		}
		dest := xnet.TCPDestination(xnet.ParseAddress(t.server.AddrString()), xnet.Port(t.server.Port))
		t.handshake = func(ctx context.Context, conn net.Conn) (net.Conn, error) {
			// UClient calls LocalAddr().String() even when logging is disabled.
			if conn.LocalAddr() == nil {
				return nil, E.New("REALITY requires a connection with a local address")
			}
			return reality.UClient(conn, config, ctx, dest)
		}
		return nil
	}
	config := &stdtls.Config{
		ServerName: name, RootCAs: adapter.RootPoolFromContext(ctx), Time: ntp.TimeFuncFromContext(ctx),
		NextProtos: o.ALPN, MinVersion: stdtls.VersionTLS13,
	}
	t.handshake = func(ctx context.Context, conn net.Conn) (net.Conn, error) {
		var client tls.Conn
		if u.Enabled {
			client = xtls.UClient(conn, config, xtls.GetFingerprint(u.Fingerprint)).(*xtls.UConn)
		} else {
			client = xtls.Client(conn, config).(*xtls.Conn)
		}
		if err := client.HandshakeContext(ctx); err != nil {
			return nil, err
		}
		if client.ConnectionState().Version != stdtls.VersionTLS13 {
			return nil, E.New("Xray Vision requires TLS 1.3")
		}
		return client, nil
	}
	return nil
}

func (t *transport) Dial(ctx context.Context, _ xnet.Destination) (stat.Connection, error) {
	if t.client != nil {
		return t.client.DialContext(ctx)
	}
	conn, err := t.dialer.DialContext(ctx, N.NetworkTCP, t.server)
	if err != nil || t.handshake == nil {
		return conn, err
	}
	ctx, cancel := context.WithTimeout(ctx, t.handshakeTimeout)
	defer cancel()
	secured, err := t.handshake(ctx, conn)
	if err != nil {
		conn.Close()
		return nil, err
	}
	return secured, nil
}

func (t *transport) Close() error {
	return common.Close(t.client)
}

func (t *transport) InterfaceUpdated(context.Context) {
	t.Close()
}
