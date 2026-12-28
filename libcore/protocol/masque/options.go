// Package masque implements RFC 9484 CONNECT-IP over HTTP/3.
package masque

import (
	"context"
	"crypto/tls"
	"errors"
	"net/http"
	"net/netip"
	"net/url"
	"strings"

	"github.com/apernet/quic-go/http3"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/endpoint"
	"github.com/sagernet/sing-box/common/dialer"
	boxTLS "github.com/sagernet/sing-box/common/tls"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/json/badoption"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
	"golang.org/x/net/http/httpguts"
)

const (
	endpointType = "masque-client"
	minimumMTU   = 1280
)

func RegisterEndpoint(registry *endpoint.Registry) {
	endpoint.Register(registry, endpointType, newClient)
}

type options struct {
	option.ServerOptions
	DomainResolver         *option.DomainResolveOptions     `json:"domain_resolver,omitempty"`
	Detour                 string                           `json:"detour,omitempty"`
	Username               string                           `json:"username,omitempty"`
	Password               string                           `json:"password,omitempty"`
	Path                   string                           `json:"path,omitempty"`
	Headers                badoption.HTTPHeader             `json:"headers,omitempty"`
	Protocol               string                           `json:"protocol,omitempty"`
	Version                int                              `json:"version,omitempty"`
	DisableVersionFallback bool                             `json:"disable_version_fallback,omitempty"`
	Address                badoption.Listable[netip.Prefix] `json:"address,omitempty"`
	MTU                    uint32                           `json:"mtu,omitempty"`
	TLS                    tlsOptions                       `json:"tls,omitempty"`
}

type tlsOptions struct {
	Enabled           *bool                      `json:"enabled,omitempty"`
	Insecure          bool                       `json:"insecure,omitempty"`
	ServerName        string                     `json:"server_name,omitempty"`
	ALPN              badoption.Listable[string] `json:"alpn,omitempty"`
	Certificate       badoption.Listable[string] `json:"certificate,omitempty"`
	ClientCertificate badoption.Listable[string] `json:"client_certificate,omitempty"`
	ClientKey         badoption.Listable[string] `json:"client_key,omitempty"`
}

func newClient(ctx context.Context, _ adapter.Router, logger log.ContextLogger, tag string, o options) (adapter.Endpoint, error) {
	if o.Detour != "" {
		return nil, errors.New("masque-client does not support detour")
	}
	if o.Version != 0 && o.Version != 3 || o.Protocol != "" && o.Protocol != "connect-ip" {
		return nil, errors.New("masque-client requires HTTP/3 CONNECT-IP")
	}
	if o.ServerPort == 0 {
		o.ServerPort = 443
	}
	server := o.Build().Unwrap()
	if !validHost(server) {
		return nil, errors.New("invalid MASQUE server")
	}
	if o.MTU == 0 {
		o.MTU = minimumMTU
	}
	if o.MTU < minimumMTU || o.MTU > 65535 {
		return nil, errors.New("MASQUE MTU must be between 1280 and 65535")
	}
	if err := validateAddresses(o.Address); err != nil {
		return nil, err
	}
	config, err := o.TLS.config(ctx, logger, server.AddrString())
	if err != nil {
		return nil, err
	}
	uri, headers, err := o.request(server)
	if err != nil {
		return nil, err
	}
	manager := service.FromContext[adapter.NetworkManager](ctx)
	if manager == nil || !manager.AutoDetectInterface() || manager.ProtectFunc() == nil || manager.AutoDetectInterfaceFunc() == nil {
		return nil, errors.New("masque-client requires route.auto_detect_interface and platform socket protection")
	}
	var dialOptions option.DialerOptions
	dialOptions.DomainResolver = o.DomainResolver
	outbound, err := dialer.NewWithOptions(dialer.Options{
		Context:        ctx,
		Options:        dialOptions,
		RemoteIsDomain: server.IsDomain(),
		NewDialer:      true,
	})
	if err != nil {
		return nil, err
	}
	return &client{
		Adapter:   endpoint.NewAdapter(endpointType, tag, []string{N.NetworkTCP, N.NetworkUDP}, nil),
		logger:    logger,
		dialer:    outbound,
		server:    server,
		tls:       config,
		uri:       uri,
		headers:   headers,
		addresses: o.Address,
		mtu:       o.MTU,
	}, nil
}

func validHost(host M.Socksaddr) bool {
	if host.IsIP() {
		return host.Addr.Zone() == "" && !host.Addr.IsUnspecified() && !host.Addr.IsMulticast()
	}
	return host.Fqdn != "." && M.IsDomainName(host.Fqdn)
}

func (o tlsOptions) config(ctx context.Context, logger log.ContextLogger, server string) (*tls.Config, error) {
	if o.Enabled != nil && !*o.Enabled || o.Insecure {
		return nil, errors.New("masque-client requires verified TLS")
	}
	if len(o.ALPN) != 0 && (len(o.ALPN) != 1 || o.ALPN[0] != http3.NextProtoH3) {
		return nil, errors.New("masque-client requires h3 ALPN")
	}
	if o.ServerName != "" {
		name := M.ParseSocksaddrHostPort(o.ServerName, 0).Unwrap()
		if !validHost(name) {
			return nil, errors.New("invalid MASQUE TLS server name")
		}
		o.ServerName = name.AddrString()
	}
	config, err := boxTLS.NewSTDClient(ctx, logger, server, option.OutboundTLSOptions{
		Enabled:           true,
		ServerName:        o.ServerName,
		ALPN:              []string{http3.NextProtoH3},
		MinVersion:        "1.3",
		Certificate:       o.Certificate,
		ClientCertificate: o.ClientCertificate,
		ClientKey:         o.ClientKey,
	})
	if err != nil {
		// sing-box can include the supplied PEM in certificate parsing errors.
		return nil, errors.New("invalid MASQUE TLS configuration")
	}
	return config.STDConfig()
}

func (o options) request(server M.Socksaddr) (string, http.Header, error) {
	path := o.Path
	if path == "" {
		path = "/.well-known/masque/ip/*/*/"
	}
	path = strings.NewReplacer("{target}", "*", "{ipproto}", "*", "{?target,ipproto}", "?target=*&ipproto=*").Replace(path)
	if !strings.HasPrefix(path, "/") || strings.ContainsAny(path, "{}# ") {
		return "", nil, errors.New("invalid MASQUE path or unsupported URI template")
	}
	if _, err := url.ParseRequestURI(path); err != nil {
		return "", nil, errors.New("invalid MASQUE path")
	}
	headers := o.Headers.Build()
	for name, values := range headers {
		if !httpguts.ValidHeaderFieldName(name) {
			return "", nil, errors.New("invalid MASQUE header name")
		}
		switch name {
		case "Capsule-Protocol", "Connection", "Content-Length", "Keep-Alive", "Proxy-Connection", "Transfer-Encoding", "Upgrade":
			return "", nil, errors.New("reserved MASQUE header: " + name)
		}
		for _, value := range values {
			if !httpguts.ValidHeaderFieldValue(value) {
				return "", nil, errors.New("invalid MASQUE header value")
			}
		}
	}
	authority := server.String()
	if hosts := headers.Values("Host"); len(hosts) > 0 {
		host := M.ParseSocksaddr(hosts[0]).Unwrap()
		name := host.AddrString()
		if host.IsIPv6() {
			name = "[" + name + "]"
		}
		if len(hosts) != 1 || !validHost(host) || hosts[0] != name && (host.Port == 0 || hosts[0] != host.String()) {
			return "", nil, errors.New("invalid MASQUE Host header")
		}
		authority = hosts[0]
		headers.Del("Host")
	}
	if len(headers.Values("Authorization")) > 1 {
		return "", nil, errors.New("multiple MASQUE authorization headers")
	}
	if o.Username != "" || o.Password != "" {
		if o.Username == "" || strings.Contains(o.Username, ":") || len(headers.Values("Authorization")) != 0 {
			return "", nil, errors.New("invalid or conflicting MASQUE credentials")
		}
		(&http.Request{Header: headers}).SetBasicAuth(o.Username, o.Password)
	}
	return "https://" + authority + path, headers, nil
}
