package xray

import (
	"context"
	"errors"
	"net"
	"strings"
	"sync"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"

	manager "github.com/xtls/xray-core/app/proxyman/outbound"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/serial"
	"github.com/xtls/xray-core/infra/conf"
	"github.com/xtls/xray-core/proxy"
	vlessout "github.com/xtls/xray-core/proxy/vless/outbound"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/stat"
	"github.com/xtls/xray-core/transport/internet/xdrive"
	"google.golang.org/protobuf/proto"
)

const xdriveType = "xray-xdrive"

func RegisterXDrive(registry *outbound.Registry) {
	outbound.Register(registry, xdriveType, newXDrive)
}

type xdriveOptions struct {
	option.DialerOptions
	option.ServerOptions
	Network    option.NetworkList    `json:"network,omitempty"`
	UUID       string                `json:"uuid"`
	Encryption string                `json:"encryption"`
	Multiplex  *conf.MultiplexConfig `json:"multiplex,omitempty"`
	XDrive     conf.XDriveConfig     `json:"xdrive"`
}

func (o xdriveOptions) build() (*vlessout.Config, *xdrive.Config, error) {
	if o.ServerPort == 0 || (!o.Build().IsIP() && !M.IsDomainName(o.Server)) || strings.TrimSpace(o.UUID) == "" {
		return nil, nil, errors.New("invalid XDRIVE server, port or VLESS ID")
	}
	if o.Encryption == "" || o.Encryption == "none" || !boundedPadding(o.Encryption) {
		return nil, nil, errors.New("XDRIVE requires VLESS encryption")
	}
	if o.Multiplex == nil {
		o.Multiplex = &conf.MultiplexConfig{MaxInnerConns: 128}
	}
	v, err := (&conf.VLessOutboundConfig{
		Address: conf.Address{Address: xnet.ParseAddress(o.Server)}, Port: o.ServerPort,
		Id: o.UUID, Encryption: o.Encryption, Multiplex: o.Multiplex,
	}).Build()
	if err != nil {
		return nil, nil, errors.New("invalid XDRIVE VLESS encryption or multiplex settings")
	}
	config := v.(*vlessout.Config)
	if config.Multiplex == nil || config.Multiplex.XudpProxyUDP443 == "skip" {
		return nil, nil, errors.New("XDRIVE requires native VLESS multiplex without bypass")
	}
	drive := &o.XDrive
	switch drive.Service {
	case "google-drive", "Google Drive":
		if drive.S3 != nil || strings.Trim(drive.RemoteFolder, "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_") != "" {
			return nil, nil, errors.New("invalid XDRIVE Google Drive folder or settings")
		}
	case "s3":
		if drive.S3 == nil || !strings.HasPrefix(drive.S3.Endpoint, "https://") {
			return nil, nil, errors.New("XDRIVE requires an HTTPS S3 endpoint")
		}
	default:
		return nil, nil, errors.New("XDRIVE supports only Google Drive and S3")
	}
	if strings.TrimSpace(drive.RemoteFolder) == "" || len(drive.Template) != 0 {
		return nil, nil, errors.New("XDRIVE requires a remote folder and no template")
	}
	for _, secret := range drive.Secrets {
		if strings.TrimSpace(secret) == "" {
			return nil, nil, errors.New("empty XDRIVE credential")
		}
	}
	// Drive allocates one lane per connection before it makes the first request.
	if drive.Xmux.MaxConnections.From < 0 || drive.Xmux.MaxConnections.To > 64 || drive.Concurrency > 256 || drive.SegmentBytes > 16<<20 {
		return nil, nil, errors.New("invalid XDRIVE connection or segment limits")
	}
	x, err := drive.Build()
	if err != nil {
		return nil, nil, errors.New("invalid XDRIVE storage settings")
	}
	return config, x.(*xdrive.Config), nil
}

func newXDrive(ctx context.Context, _ adapter.Router, _ log.ContextLogger, tag string, o xdriveOptions) (adapter.Outbound, error) {
	config, drive, err := o.build()
	if err != nil {
		return nil, err
	}
	d, err := dialer.New(ctx, o.DialerOptions, o.ServerIsDomain())
	if err != nil {
		return nil, err
	}
	t := newXDriveTransport(ctx, drive, o.Build().Unwrap(), d)
	return newClient(ctx, xdriveType, tag, o.DialerOptions, o.Network, t, func(ctx context.Context, _ *serial.TypedMessage) (proxy.Outbound, proto.Message, error) {
		// Xray selects the XDRIVE-specific native multiplex pool at construction.
		parent := manager.FromContext(ctx)
		parent.StreamSettings.ProtocolName = "xdrive"
		parent.Transport = t
		p, err := vlessout.New(ctx, config)
		return p, config, err
	})
}

// Xray may dial outside the original request (e.g. gRPC reconnects and OAuth).
// Bind its process-wide hook by socket identity, never by tag or URL.
var protectedSockets sync.Map // *internet.SocketConfig -> protectedSocket

type protectedSocket struct {
	network xnet.Network
	server  M.Socksaddr
	dial    func(context.Context, string, M.Socksaddr) (net.Conn, error)
}

type protectedSystemDialer struct{}

func init() {
	internet.UseAlternativeSystemDialer(protectedSystemDialer{})
}

func (protectedSystemDialer) DestIpAddress() net.IP { return nil }

func (protectedSystemDialer) Dial(ctx context.Context, _ xnet.Address, dest xnet.Destination, key *internet.SocketConfig) (net.Conn, error) {
	value, ok := protectedSockets.Load(key)
	if !ok || dest.Address == nil {
		return nil, errors.New("unbound Xray socket")
	}
	s := value.(protectedSocket)
	if dest.Network != s.network || M.ParseSocksaddrHostPort(dest.Address.String(), uint16(dest.Port)) != s.server {
		return nil, errors.New("unexpected Xray destination")
	}
	return s.dial(ctx, s.network.SystemString(), s.server)
}

// An opaque mask opts out of Xray's shared storage/HTTP pool. Its cache key
// otherwise ignores the resolver and detour even for distinct socket pointers.
type xdriveIsolation struct{}

func (xdriveIsolation) WrapConnClient(_ context.Context, conn net.Conn, _ *xnet.Destination, _ *internet.MaskDialer) (net.Conn, error) {
	return conn, nil
}

func (xdriveIsolation) WrapConnServer(context.Context, net.Conn) (net.Conn, error) {
	return nil, errors.New("XDRIVE is outbound only")
}

type xdriveTransport struct {
	ctx      context.Context
	mu       sync.Mutex
	settings internet.MemoryStreamConfig
	cancel   context.CancelFunc
}

func newXDriveTransport(ctx context.Context, config *xdrive.Config, server M.Socksaddr, d N.Dialer) *xdriveTransport {
	key := new(internet.SocketConfig)
	protectedSockets.Store(key, protectedSocket{xnet.Network_TCP, server, d.DialContext})
	t := &xdriveTransport{ctx: ctx, settings: internet.MemoryStreamConfig{
		ProtocolName: "xdrive", ProtocolSettings: config,
		FinalMask: internet.NewFinalMask([]internet.TCPMask{xdriveIsolation{}}, nil, key),
	}}
	t.settings.OwnerCtx, t.cancel = context.WithCancel(ctx)
	return t
}

func (t *xdriveTransport) Dial(ctx context.Context, dest xnet.Destination) (stat.Connection, error) {
	t.mu.Lock()
	settings := t.settings
	t.mu.Unlock()
	if err := settings.OwnerCtx.Err(); err != nil {
		return nil, err
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	defer context.AfterFunc(settings.OwnerCtx, cancel)()
	conn, err := xdrive.Dial(ctx, dest, &settings)
	if err != nil {
		return nil, errors.New("XDRIVE session failed")
	}
	return conn, nil
}

func (t *xdriveTransport) InterfaceUpdated(context.Context) {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.settings.OwnerCtx.Err() == nil {
		t.cancel()
		t.settings.OwnerCtx, t.cancel = context.WithCancel(t.ctx)
	}
}

func (t *xdriveTransport) Close() error {
	t.mu.Lock()
	defer t.mu.Unlock()
	protectedSockets.Delete(t.settings.SocketSettings)
	t.cancel()
	return nil
}
