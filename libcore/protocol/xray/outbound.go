// Package xray runs Xray's outbound protocols over sing-box's protected transports.
package xray

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"strconv"
	"strings"
	"sync"

	"github.com/gofrs/uuid/v5"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common"
	sjson "github.com/sagernet/sing/common/json"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"

	"github.com/xtls/xray-core/app/policy"
	"github.com/xtls/xray-core/app/proxyman"
	manager "github.com/xtls/xray-core/app/proxyman/outbound"
	"github.com/xtls/xray-core/common/buf"
	xctx "github.com/xtls/xray-core/common/ctx"
	xlog "github.com/xtls/xray-core/common/log"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/protocol"
	"github.com/xtls/xray-core/common/serial"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/core/configpb"
	"github.com/xtls/xray-core/core/runtime"
	"github.com/xtls/xray-core/infra/conf"
	"github.com/xtls/xray-core/proxy"
	"github.com/xtls/xray-core/proxy/trojan"
	"github.com/xtls/xray-core/proxy/vless"
	vlessout "github.com/xtls/xray-core/proxy/vless/outbound"
	vmessout "github.com/xtls/xray-core/proxy/vmess/outbound"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/stat"
	"google.golang.org/protobuf/proto"
)

func RegisterOutbound(registry *outbound.Registry) {
	outbound.Register(registry, "xray-vless", newVLESS)
	outbound.Register(registry, "xray-vmess", newVMess)
	outbound.Register(registry, "xray-trojan", newTrojan)
}

// Xray's default logger writes destinations to stdout, outside the app's log controls.
type discardLog struct{}

func (discardLog) Handle(xlog.Message)     {}
func (discardLog) Severity() xlog.Severity { return 0 }

type streamKey struct{}

func init() {
	xlog.RegisterHandler(discardLog{})
	// A pre-dialed stream belongs to one dispatch, including during concurrent probes.
	internet.Transports["nekobox"] = internet.Transport{
		NewConfig: func() any { return nil },
		NewDialer: internet.DialerFromFunc(func(ctx context.Context, _ xnet.Destination, _ *internet.MemoryStreamConfig) (stat.Connection, error) {
			stream, ok := ctx.Value(streamKey{}).(net.Conn)
			if !ok {
				return nil, errors.New("missing protected Xray stream")
			}
			return stream, nil
		}),
	}
}

// Match sing-vmess for custom IDs, including those longer than Xray's 30-byte limit.
func accountID(id string) string {
	if id == "" {
		return ""
	}
	parsed, err := uuid.FromString(id)
	if err != nil {
		parsed = uuid.NewV5(uuid.Nil, id)
	}
	return parsed.String()
}

type nativeOptions struct {
	XrayStream       json.RawMessage              `json:"xray_stream,omitempty"`
	DownloadResolver *option.DomainResolveOptions `json:"xray_download_resolver,omitempty"`
}

type vlessOptions struct {
	option.VLESSOutboundOptions
	nativeOptions
	XrayMultiplex json.RawMessage `json:"xray_multiplex,omitempty"`
}

type vmessOptions struct {
	option.VMessOutboundOptions
	nativeOptions
	XrayMultiplex json.RawMessage `json:"xray_multiplex,omitempty"`
}

type trojanOptions struct {
	option.TrojanOutboundOptions
	nativeOptions
}

func parseMultiplex(raw json.RawMessage) (*conf.MultiplexConfig, error) {
	if raw == nil {
		return nil, nil
	}
	var mux *conf.MultiplexConfig
	if err := sjson.UnmarshalDisallowUnknownFields(raw, &mux); err != nil || mux == nil || (mux.MaxInnerConns == 0 && mux.XudpMaxInnerConns == 0) {
		return nil, errors.New("invalid Xray multiplex settings")
	}
	return mux, nil
}

// Xray sleeps through padding gaps even if the client canceled. One handshake can hold a whole pool.
func boundedPadding(encryption string) bool {
	const headerFields, maxPaddingFields = 3, 32
	budget := 2000 // milliseconds
	for i, field := range strings.SplitN(encryption, ".", headerFields+maxPaddingFields+2) {
		if i < headerFields {
			continue
		}
		if len(field) >= 20 {
			break // first key
		}
		if i >= headerFields+maxPaddingFields {
			return false
		}
		parts := strings.Split(field, "-")
		if len(parts) != 3 {
			return false
		}
		chance, err := strconv.ParseUint(parts[0], 10, 8)
		if err != nil || chance > 100 {
			return false
		}
		low, err := strconv.ParseUint(parts[1], 10, 32)
		if err != nil || low > 65553 {
			return false
		}
		high, err := strconv.ParseUint(parts[2], 10, 32)
		if err != nil || high > 65553 {
			return false
		}
		if (i-headerFields)%2 == 1 {
			budget -= int(max(low, high))
			if budget < 0 {
				return false
			}
		}
	}
	return true
}

func newVLESS(ctx context.Context, _ adapter.Router, logger log.ContextLogger, tag string, o vlessOptions) (adapter.Outbound, error) {
	mux, err := parseMultiplex(o.XrayMultiplex)
	if err != nil {
		return nil, err
	}
	if o.Encryption == "" {
		o.Encryption = "none"
	} else if !boundedPadding(o.Encryption) {
		return nil, errors.New("invalid or excessive Xray VLESS padding")
	}
	config, err := (&conf.VLessOutboundConfig{
		Address: conf.Address{Address: xnet.ParseAddress(o.Server)}, Port: o.ServerPort,
		Id: accountID(o.UUID), Flow: o.Flow, Encryption: o.Encryption, Multiplex: mux,
	}).Build()
	if err != nil {
		return nil, errors.New("invalid Xray VLESS account, encryption, flow or multiplex settings")
	}
	return newOutbound(ctx, logger, "xray-vless", tag, o.DialerOptions, o.ServerOptions, o.Network, o.TLS, o.Transport, o.Multiplex, common.PtrValueOrDefault(o.PacketEncoding), o.nativeOptions, config, o.Flow)
}

func newVMess(ctx context.Context, _ adapter.Router, logger log.ContextLogger, tag string, o vmessOptions) (adapter.Outbound, error) {
	if o.AlterId != 0 {
		return nil, errors.New("Xray requires VMess AEAD")
	}
	switch o.Security {
	case "", "auto", "aes-128-gcm", "chacha20-poly1305":
	default:
		return nil, errors.New("unsupported Xray VMess security")
	}
	mux, err := parseMultiplex(o.XrayMultiplex)
	if err != nil {
		return nil, err
	}
	vm := &conf.VMessOutboundConfig{
		Address: conf.Address{Address: xnet.ParseAddress(o.Server)}, Port: o.ServerPort,
		ID: accountID(o.UUID), Security: o.Security, Multiplex: mux,
	}
	if o.AuthenticatedLength {
		vm.Experiments = "AuthenticatedLength"
	}
	config, err := vm.Build()
	if err != nil {
		return nil, errors.New("invalid Xray VMess account or multiplex settings")
	}
	return newOutbound(ctx, logger, "xray-vmess", tag, o.DialerOptions, o.ServerOptions, o.Network, o.TLS, o.Transport, o.Multiplex, o.PacketEncoding, o.nativeOptions, config, "")
}

func newTrojan(ctx context.Context, _ adapter.Router, logger log.ContextLogger, tag string, o trojanOptions) (adapter.Outbound, error) {
	if o.Password == "" {
		return nil, errors.New("missing Xray Trojan password")
	}
	config := &trojan.ClientConfig{Server: &protocol.ServerEndpoint{
		Address: xnet.NewIPOrDomain(xnet.ParseAddress(o.Server)), Port: uint32(o.ServerPort),
		User: &protocol.User{Account: serial.ToTypedMessage(&trojan.Account{Password: o.Password})},
	}}
	return newOutbound(ctx, logger, "xray-trojan", tag, o.DialerOptions, o.ServerOptions, o.Network, o.TLS, o.Transport, o.Multiplex, "", o.nativeOptions, config, "")
}

type clientTransport interface {
	internet.Dialer
	adapter.InterfaceUpdateListener
	Close() error
}

type client struct {
	outbound.Adapter
	transport clientTransport
	handler   *manager.Handler
	flow      string
	pool      *multiplexDialer
}

func newOutbound(ctx context.Context, logger log.ContextLogger, kind, tag string, opts option.DialerOptions, server option.ServerOptions, network option.NetworkList, tls *option.OutboundTLSOptions, stream *option.V2RayTransportOptions, mux *option.OutboundMultiplexOptions, encoding string, native nativeOptions, config proto.Message, flow string) (adapter.Outbound, error) {
	if mux != nil && mux.Enabled || encoding != "" && encoding != "xudp" {
		return nil, errors.New("unsupported sing-box multiplex or packet encoding for Xray")
	}
	var multiplex *vless.Multiplex
	if settings, ok := config.(interface{ GetMultiplex() *vless.Multiplex }); ok {
		multiplex = settings.GetMultiplex()
	}
	// Xray's Vision inbound accepts only UDP children on a multiplex connection.
	if flow != "" && multiplex.GetMaxInnerConns() > 0 {
		return nil, errors.New("Xray Vision supports only an XUDP pool")
	}
	var t clientTransport
	var err error
	if native.XrayStream != nil {
		if tls != nil || stream != nil {
			return nil, errors.New("xray_stream replaces both tls and transport")
		}
		t, err = newNativeTransport(ctx, server, opts, native.XrayStream, flow != "", native.DownloadResolver)
	} else if native.DownloadResolver != nil {
		return nil, errors.New("Xray download resolver requires a split XHTTP stream")
	} else {
		t, err = newTransport(ctx, logger, server, opts, tls, stream, flow != "")
	}
	if err != nil {
		return nil, err
	}
	var pool *multiplexDialer
	out, err := newClient(ctx, kind, tag, opts, network, t, func(ctx context.Context, _ *serial.TypedMessage) (proxy.Outbound, proto.Message, error) {
		if multiplex != nil {
			pool = &multiplexDialer{transport: t, config: multiplex, ctx: ctx}
			pool.reset()
			manager.FromContext(ctx).Transport = pool
		}
		switch config := config.(type) {
		case *vlessout.Config:
			p, err := vlessout.New(ctx, config)
			return p, config, err
		case *vmessout.Config:
			p, err := vmessout.New(ctx, config)
			return p, config, err
		case *trojan.ClientConfig:
			p, err := trojan.NewClient(ctx, config)
			return p, config, err
		default:
			return nil, nil, errors.New("unknown Xray outbound configuration")
		}
	})
	if err != nil {
		return nil, err
	}
	c := out.(*client)
	c.flow, c.pool = flow, pool
	return c, nil
}

// A physical carrier lives until Xray retires it or the network changes, not
// until the first logical connection closes. Keep concrete Vision types intact.
type multiplexDialer struct {
	transport clientTransport
	config    *vless.Multiplex
	ctx       context.Context
	mu        sync.Mutex
	network   context.Context
	cancel    context.CancelFunc
}

func (d *multiplexDialer) reset() {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.cancel != nil {
		d.cancel()
	}
	d.network, d.cancel = context.WithCancel(d.ctx)
}

func (d *multiplexDialer) Dial(ctx context.Context, dest xnet.Destination) (stat.Connection, error) {
	if stream, ok := ctx.Value(streamKey{}).(net.Conn); ok {
		return stream, nil
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	d.mu.Lock()
	network := d.network
	d.mu.Unlock()
	dialCtx, cancel := xctx.ContextWithParents(ctx, network)
	defer cancel()
	conn, err := d.transport.Dial(dialCtx, dest)
	if err != nil {
		return nil, err
	}
	stop := context.AfterFunc(network, func() { conn.Close() })
	context.AfterFunc(ctx, func() { stop() })
	return conn, nil
}

func newClient(ctx context.Context, kind, tag string, opts option.DialerOptions, network option.NetworkList, t clientTransport, create manager.CreateProxy) (adapter.Outbound, error) {
	instance := &runtime.Instance{Policy: new(policy.Instance)}
	ctx = runtime.ContextWithInstance(ctx, instance)
	config := &configpb.OutboundHandlerConfig{Tag: tag, SenderSettings: serial.ToTypedMessage(&proxyman.SenderConfig{
		StreamSettings: &internet.StreamConfig{ProtocolName: "nekobox"},
	})}
	h, err := manager.NewHandler(ctx, config, instance.Policy, nil, create)
	if err != nil {
		t.Close()
		// Upstream parse errors can contain the raw account ID.
		return nil, errors.New("invalid Xray outbound configuration")
	}
	return &client{Adapter: outbound.NewAdapterWithDialerOptions(kind, tag, network.Build(), opts), transport: t, handler: h.(*manager.Handler)}, nil
}

func (c *client) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage == adapter.StartStateInitialize {
		scope.Add(c.transport.Close)
		scope.Add(c.handler.Close)
		return c.handler.Start()
	}
	return nil
}

func (c *client) InterfaceUpdated(ctx context.Context) {
	c.transport.InterfaceUpdated(ctx)
	if c.pool != nil {
		c.pool.reset()
	}
}

func (c *client) MultiplexEnabled() bool {
	return c.pool != nil && c.pool.config.MaxInnerConns > 0
}

func (c *client) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	if !destination.IsValid() || len(destination.Fqdn) > 255 || destination.Port == 0 {
		return nil, errors.New("invalid Xray destination")
	}
	target := xnet.TCPDestination(xnet.ParseAddress(destination.AddrString()), xnet.Port(destination.Port))
	switch N.NetworkName(network) {
	case N.NetworkTCP:
	case N.NetworkUDP:
		target.Network = xnet.Network_UDP
	default:
		return nil, N.ErrUnknownNetwork
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	pooled := c.Type() == xdriveType || c.MultiplexEnabled()
	if target.Network == xnet.Network_UDP && c.pool != nil {
		// With no dedicated XUDP pool, Xray shares the regular pool.
		pooled = true
		if destination.Port == 443 {
			switch c.pool.config.XudpProxyUDP443 {
			case "reject":
				return nil, errors.New("Xray multiplex rejects UDP/443")
			case "skip":
				pooled = false
			}
		}
	}
	if !pooled && target.Network == xnet.Network_UDP && destination.Port == 443 && c.flow == vless.XRV {
		return nil, errors.New("Xray Vision rejects UDP/443")
	}
	base := c.handler.Ctx
	if err := base.Err(); err != nil {
		return nil, err
	}
	var stream net.Conn
	if !pooled {
		ctx, metadata := adapter.ExtendContext(ctx)
		metadata.Outbound, metadata.Destination = c.Tag(), destination
		var err error
		dialCtx, stop := xctx.ContextWithParents(ctx, base)
		defer stop()
		stream, err = c.transport.Dial(dialCtx, xnet.Destination{})
		if err != nil {
			return nil, err
		}
		base = context.WithValue(base, streamKey{}, stream)
	}
	ctx, cancel := context.WithCancel(base)
	ctx = session.ContextWithOutbounds(ctx, []*session.Outbound{{Target: target, OriginalTarget: target}})
	local, remote := net.Pipe()
	end := &linkEnd{buf.NewReader(remote), buf.NewWriter(remote), remote}
	var conn net.Conn = &connection{Conn: local, cancel: cancel}
	if target.Network == xnet.Network_UDP {
		packet := &packetConn{Conn: conn, destination: destination, maxRequest: singleXUDPPayload, maxResponse: buf.Size}
		if pooled && c.pool != nil {
			packet.maxRequest = buf.Size
		}
		if !pooled && c.Type() == "xray-vless" && c.flow == "" && (destination.Port == 53 || destination.Port == 443) {
			end.Writer = vlessPacketWriter{remote}
			packet.maxRequest = buf.Size - 2
			packet.maxResponse = 65535
		}
		conn = packet
	}
	go func() {
		defer cancel()
		defer remote.Close()
		defer common.Close(stream)
		c.handler.Dispatch(ctx, &buf.Link{Reader: end, Writer: end})
	}()
	return conn, nil
}
