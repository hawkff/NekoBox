package libcore

import (
	"context"
	"net"
	"os"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/endpoint"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/openconnect"
	"github.com/sagernet/sing-box/protocol/openvpn"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/json/badoption"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

func registerVPNClients(registry *endpoint.Registry) {
	endpoint.Register(registry, C.TypeOpenVPNClient, newOpenVPNClient)
	endpoint.Register(registry, C.TypeOpenConnect, newOpenConnectClient)
}

// sing-box rejects unknown endpoint fields. Only expose inline credentials and
// the server resolver, never file paths, scripts, system devices or dialer overrides.
type vpnClientOptions struct {
	Server         string                       `json:"server"`
	Username       string                       `json:"username,omitempty"`
	Password       string                       `json:"password,omitempty"`
	DomainResolver *option.DomainResolveOptions `json:"domain_resolver,omitempty"`
}

func (o vpnClientOptions) TakeDialerOptions() option.DialerOptions {
	var options option.DialerOptions
	options.DomainResolver = o.DomainResolver
	return options
}

func (o *vpnClientOptions) ReplaceDialerOptions(options option.DialerOptions) {
	o.DomainResolver = options.DomainResolver
}

func requireVPNProtection(ctx context.Context) error {
	manager := service.FromContext[adapter.NetworkManager](ctx)
	if manager == nil || !manager.AutoDetectInterface() || manager.ProtectFunc() == nil {
		return E.New("VPN clients require route.auto_detect_interface and platform socket protection")
	}
	return nil
}

type openVPNClientOptions struct {
	vpnClientOptions
	ServerPort uint16 `json:"server_port"`
	Network    string `json:"network,omitempty"`
	Auth       string `json:"auth,omitempty"`
	TLS        struct {
		ServerName        string                     `json:"server_name,omitempty"`
		Certificate       badoption.Listable[string] `json:"certificate,omitempty"`
		PeerFingerprint   badoption.Listable[string] `json:"peer_fingerprint,omitempty"`
		ClientCertificate badoption.Listable[string] `json:"client_certificate,omitempty"`
		ClientKey         badoption.Listable[string] `json:"client_key,omitempty"`
		ControlWrap       *struct {
			Type      string                     `json:"type"`
			Key       badoption.Listable[string] `json:"key"`
			Direction string                     `json:"direction,omitempty"`
		} `json:"control_wrap,omitempty"`
	} `json:"tls"`
}

func newOpenVPNClient(ctx context.Context, router adapter.Router, logger log.ContextLogger, tag string, o openVPNClientOptions) (adapter.Endpoint, error) {
	server := option.ServerOptions{Server: o.Server, ServerPort: o.ServerPort}
	if o.Server == "" || o.ServerPort == 0 || server.ServerIsDomain() && !M.IsDomainName(o.Server) {
		return nil, E.New("OpenVPN requires a server and server_port")
	}
	switch o.Auth {
	case "", "SHA1", "SHA224", "SHA256", "SHA384", "SHA512":
	default:
		return nil, E.New("unsupported OpenVPN auth digest")
	}
	tls := &option.OpenVPNOutboundTLSOptions{
		ServerName:           o.TLS.ServerName,
		Certificate:          o.TLS.Certificate,
		PeerFingerprint:      o.TLS.PeerFingerprint,
		ClientCertificate:    o.TLS.ClientCertificate,
		ClientKey:            o.TLS.ClientKey,
		RemoteCertificateTLS: "server",
		CertificateProfile:   "preferred",
	}
	if len(tls.PeerFingerprint) == 0 {
		if len(tls.Certificate) == 0 {
			return nil, E.New("OpenVPN requires tls.certificate or tls.peer_fingerprint")
		}
		if tls.ServerName == "" {
			tls.ServerName = o.Server
		}
	}
	if wrap := o.TLS.ControlWrap; wrap != nil {
		tls.ControlWrap = &option.OpenVPNControlWrapOptions{Type: wrap.Type, Key: wrap.Key, Direction: wrap.Direction}
	}
	if err := requireVPNProtection(ctx); err != nil {
		return nil, err
	}
	return openvpn.NewClientEndpoint(ctx, vpnClientRouter{router}, logger, tag, option.OpenVPNClientEndpointOptions{
		DialerOptions: o.TakeDialerOptions(),
		ServerOptions: server,
		Network:       o.Network,
		Auth:          o.Auth,
		Username:      o.Username,
		Password:      o.Password,
		TLS:           tls,
		RouteNoPull:   true,
	})
}

type openConnectClientOptions struct {
	vpnClientOptions
	Flavor    string `json:"flavor"`
	AuthGroup string `json:"auth_group,omitempty"`
	Cookie    string `json:"cookie,omitempty"`
	NoUDP     bool   `json:"no_udp,omitempty"`
	TLS       struct {
		ServerName           string                     `json:"server_name,omitempty"`
		CertificateAuthority badoption.Listable[string] `json:"certificate_authority,omitempty"`
		ClientCertificate    badoption.Listable[string] `json:"client_certificate,omitempty"`
		ClientKey            badoption.Listable[string] `json:"client_key,omitempty"`
	} `json:"tls,omitempty"`
}

func newOpenConnectClient(ctx context.Context, router adapter.Router, logger log.ContextLogger, tag string, o openConnectClientOptions) (adapter.Endpoint, error) {
	// Other flavors can run built-in host scans even without a configured wrapper.
	switch o.Flavor {
	case "fortinet", "f5", "pulse":
	default:
		return nil, E.New("OpenConnect requires flavor fortinet, f5 or pulse")
	}
	if err := requireVPNProtection(ctx); err != nil {
		return nil, err
	}
	return openconnect.NewEndpoint(ctx, vpnClientRouter{router}, logger, tag, option.OpenConnectEndpointOptions{
		DialerOptions:        o.TakeDialerOptions(),
		Server:               o.Server,
		Flavor:               o.Flavor,
		Username:             o.Username,
		Password:             o.Password,
		AuthGroup:            o.AuthGroup,
		Cookie:               o.Cookie,
		NoUDP:                o.NoUDP,
		LocalHostname:        "localhost",
		ExternalAuthDisabled: true,
		TLS: option.OpenConnectTLSOptions{
			ServerName:           o.TLS.ServerName,
			CertificateAuthority: o.TLS.CertificateAuthority,
			ClientCertificate:    o.TLS.ClientCertificate,
			ClientKey:            o.TLS.ClientKey,
		},
	})
}

// Endpoints are bidirectional. Drop new flows from the peer, including flows
// addressed to the tunnel IP that the native clients redirect to loopback.
type vpnClientRouter struct{ adapter.Router }

func (vpnClientRouter) PreMatch(adapter.InboundContext, []byte) adapter.PreMatchResult {
	return adapter.PreMatchResult{Action: adapter.PreMatchDrop}
}

func (vpnClientRouter) RouteConnectionEx(_ context.Context, conn net.Conn, _ adapter.InboundContext, onClose N.CloseHandlerFunc) {
	N.CloseOnHandshakeFailure(conn, onClose, os.ErrPermission)
}

func (vpnClientRouter) RoutePacketConnectionEx(_ context.Context, conn N.PacketConn, _ adapter.InboundContext, onClose N.CloseHandlerFunc) {
	N.CloseOnHandshakeFailure(conn, onClose, os.ErrPermission)
}

func (vpnClientRouter) HijackDNSPacket(context.Context, []byte, N.PacketWriter, adapter.InboundContext) {
}
