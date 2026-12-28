// TrustTunnel client adapted from throneproj/sing-box 2cfd02932e41,
// protocol/trusttunnel and transport/trusttunnel.
// Copyright (C) 2022 by nekohasekai <contact-sagernet@sekai.icu>
// SPDX-License-Identifier: GPL-3.0-or-later
package trusttunnel

import (
	"context"
	"encoding/base64"
	"net"
	"net/http"
	"net/url"
	"slices"
	"strings"
	"time"

	"github.com/sagernet/quic-go"
	"github.com/sagernet/quic-go/http3"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/conntrack"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/common/tls"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	qtls "github.com/sagernet/sing-quic"
	"github.com/sagernet/sing/common/bufio"
	"github.com/sagernet/sing/common/bufio/deadline"
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"

	"golang.org/x/net/http2"
)

const TypeTrustTunnel = "trusttunnel"

type OutboundOptions struct {
	option.DialerOptions
	option.ServerOptions
	option.OutboundTLSOptionsContainer
	Username string `json:"username"`
	Password string `json:"password"`
	QUIC     bool   `json:"quic,omitempty"`
}

func RegisterOutbound(registry *outbound.Registry) {
	outbound.Register[OutboundOptions](registry, TypeTrustTunnel, NewOutbound)
}

type Outbound struct {
	outbound.Adapter
	dnsRouter     adapter.DNSRouter
	connections   *conntrack.Dialer
	server        M.Socksaddr
	authorization string
	transport     interface {
		http.RoundTripper
		CloseIdleConnections()
	}
}

func NewOutbound(ctx context.Context, _ adapter.Router, logger log.ContextLogger, tag string, options OutboundOptions) (adapter.Outbound, error) {
	if options.TLS == nil || !options.TLS.Enabled {
		return nil, C.ErrTLSRequired
	}
	if options.TLS.Insecure {
		return nil, E.New("TrustTunnel requires TLS verification")
	}
	if options.TLS.CertificatePath != "" || options.TLS.ClientCertificatePath != "" || options.TLS.ClientKeyPath != "" ||
		options.TLS.ECH != nil && options.TLS.ECH.ConfigPath != "" {
		return nil, E.New("TrustTunnel requires inline TLS settings")
	}
	if options.TLS.Certificate != nil && strings.TrimSpace(strings.Join(options.TLS.Certificate, "\n")) == "" {
		return nil, E.New("empty TrustTunnel certificate authority")
	}
	if options.BindInterface != "" || options.Inet4BindAddress != nil || options.Inet6BindAddress != nil || options.BindAddressNoPort ||
		options.UDPBindPort != 0 || options.NetNs != "" || options.ProtectPath != "" || options.RoutingMark != 0 ||
		options.NetworkStrategy != nil || len(options.NetworkType) != 0 || len(options.FallbackNetworkType) != 0 {
		return nil, E.New("TrustTunnel cannot override platform socket binding or protection")
	}
	if strings.TrimSpace(options.Username) == "" || strings.Contains(options.Username, ":") || options.Password == "" {
		return nil, E.New("invalid TrustTunnel username or password")
	}
	server := options.ServerOptions.Build()
	if !server.IsValid() || server.Port == 0 {
		return nil, E.New("invalid TrustTunnel server or port")
	}
	alpn := http2.NextProtoTLS
	if options.QUIC {
		alpn = http3.NextProtoH3
	}
	if len(options.TLS.ALPN) != 0 && !slices.Contains(options.TLS.ALPN, alpn) {
		return nil, E.New("TrustTunnel requires ALPN ", alpn)
	}
	config, err := tls.NewClientWithOptions(tls.ClientOptions{
		Context:        ctx,
		Logger:         logger,
		ServerAddress:  options.Server,
		Options:        *options.TLS,
		DomainResolver: options.DomainResolver,
	})
	if err != nil {
		// The TLS parser may include the supplied PEM in its error.
		return nil, E.New("invalid TrustTunnel TLS configuration")
	}
	config.SetNextProtos([]string{alpn})
	if options.Detour == "" {
		manager := service.FromContext[adapter.NetworkManager](ctx)
		if manager == nil || !manager.AutoDetectInterface() || manager.ProtectFunc() == nil || manager.AutoDetectInterfaceFunc() == nil {
			return nil, E.New("TrustTunnel requires route.auto_detect_interface and platform socket protection")
		}
	}
	d, err := dialer.New(ctx, options.DialerOptions, server.IsDomain())
	if err != nil {
		return nil, err
	}
	o := &Outbound{
		Adapter:       outbound.NewAdapterWithDialerOptions(TypeTrustTunnel, tag, []string{N.NetworkTCP, N.NetworkUDP}, options.DialerOptions),
		dnsRouter:     service.FromContext[adapter.DNSRouter](ctx),
		connections:   &conntrack.Dialer{Dialer: d},
		server:        server,
		authorization: "Basic " + base64.StdEncoding.EncodeToString([]byte(options.Username+":"+options.Password)),
	}
	if options.QUIC {
		if _, err = config.STDConfig(); err != nil {
			return nil, err
		}
		o.transport = &http3.Transport{
			DisableCompression: true,
			QUICConfig:         &quic.Config{MaxIdleTimeout: time.Minute},
			Dial: func(ctx context.Context, _ string, _ *tls.STDConfig, cfg *quic.Config) (*quic.Conn, error) {
				ctx = adapter.ContextForMultiplexSession(ctx)
				raw, err := o.connections.DialContext(ctx, N.NetworkUDP, server)
				if err != nil {
					return nil, err
				}
				conn, err := qtls.Dial(ctx, raw, config, cfg.Clone())
				if err != nil {
					raw.Close()
					return nil, err
				}
				context.AfterFunc(conn.Context(), func() { raw.Close() })
				return conn, nil
			},
		}
	} else {
		tlsDialer := tls.NewDialer(o.connections, config)
		o.transport = &http2.Transport{
			DisableCompression: true,
			IdleConnTimeout:    time.Minute,
			DialTLSContext: func(ctx context.Context, _, _ string, _ *tls.STDConfig) (net.Conn, error) {
				conn, err := tlsDialer.DialTLSContext(adapter.ContextForMultiplexSession(ctx), server)
				if err != nil {
					return nil, err
				}
				if conn.ConnectionState().NegotiatedProtocol != http2.NextProtoTLS {
					conn.Close()
					return nil, E.New("TrustTunnel server did not negotiate HTTP/2")
				}
				return conn, nil
			},
		}
	}
	return o, nil
}

func (o *Outbound) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage == adapter.StartStateInitialize {
		scope.Add(o.connections.Close)
		if transport, ok := o.transport.(*http3.Transport); ok {
			scope.Add(transport.Close)
		}
	}
	return nil
}

func (o *Outbound) InterfaceUpdated(context.Context) {
	o.connections.Reset()
	o.transport.CloseIdleConnections()
}

func (o *Outbound) MultiplexEnabled() bool { return true }

func (o *Outbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	switch N.NetworkName(network) {
	case N.NetworkTCP:
		ctx, metadata := adapter.ExtendContext(ctx)
		metadata.Outbound = o.Tag()
		metadata.Destination = destination
		stream, err := o.connect(ctx, destination, destination.String(), "Android unknown")
		if err != nil {
			return nil, err
		}
		return &tcpConn{deadline.NewConn(stream), stream.Conn}, nil
	case N.NetworkUDP:
		conn, err := o.ListenPacket(ctx, destination)
		if err != nil {
			return nil, err
		}
		return bufio.NewBindPacketConn(conn, destination), nil
	default:
		return nil, E.Extend(N.ErrUnknownNetwork, network)
	}
}

func (o *Outbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	ctx, metadata := adapter.ExtendContext(ctx)
	metadata.Outbound = o.Tag()
	metadata.Destination = destination
	resolved := destination
	if destination.IsDomain() {
		if o.dnsRouter == nil {
			return nil, E.New("missing DNS router for TrustTunnel UDP")
		}
		addresses, err := o.dnsRouter.Lookup(ctx, destination.Fqdn, adapter.DNSQueryOptions{})
		if err != nil {
			return nil, err
		}
		if len(addresses) == 0 {
			return nil, E.New("no addresses found for ", destination.Fqdn)
		}
		resolved = M.SocksaddrFrom(addresses[0], destination.Port)
	}
	stream, err := o.connect(ctx, destination, "_udp2", "Android _udp2")
	if err != nil {
		return nil, err
	}
	conn := deadline.NewPacketConn(bufio.NewPacketConn(&packetConn{stream}))
	if destination.IsDomain() {
		conn = bufio.NewNATPacketConn(conn, resolved, destination)
	}
	return &udpConn{conn}, nil
}

func (o *Outbound) connect(ctx context.Context, destination M.Socksaddr, authority, userAgent string) (*streamConn, error) {
	reader, writer := net.Pipe()
	request := &http.Request{
		Method: http.MethodConnect,
		// Pool by proxy, but send the target as :authority.
		URL:  &url.URL{Scheme: "https", Host: o.server.String()},
		Host: authority,
		Body: reader,
		Header: http.Header{
			"Proxy-Authorization": {o.authorization},
			"User-Agent":          {userAgent},
		},
	}
	// The dial context only owns the handshake, not the established stream.
	handshake, finish := context.WithTimeout(ctx, C.TCPTimeout)
	defer finish()
	streamCtx, cancel := context.WithCancel(context.WithoutCancel(ctx))
	stop := context.AfterFunc(handshake, cancel)
	response, err := o.transport.RoundTrip(request.WithContext(streamCtx))
	if !stop() || handshake.Err() != nil {
		err = handshake.Err()
	} else if err == nil && response.StatusCode != http.StatusOK {
		err = E.New("TrustTunnel CONNECT status: ", response.StatusCode)
	}
	if err != nil {
		cancel()
		writer.Close()
		if response != nil {
			response.Body.Close()
		}
		return nil, err
	}
	return &streamConn{writer, response.Body, cancel, destination}, nil
}
