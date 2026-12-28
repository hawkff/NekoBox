// Client integration adapted from Throne's sing-box (2cfd02932e41),
// Copyright (C) 2022 nekohasekai, GPL-3.0-or-later.
package sstp

import (
	"context"
	"net"
	"strings"
	"time"

	"libcore/protocol/vpnclient"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/endpoint"
	"github.com/sagernet/sing-box/common/tls"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-sstp"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/json/badoption"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

const clientType = "sstp-client"

type Options struct {
	vpnclient.Options
	TLS struct {
		Enabled     bool                       `json:"enabled"`
		Insecure    bool                       `json:"insecure,omitempty"`
		ServerName  string                     `json:"server_name,omitempty"`
		Certificate badoption.Listable[string] `json:"certificate,omitempty"`
	} `json:"tls"`
}

func RegisterEndpoint(registry *endpoint.Registry) {
	endpoint.Register(registry, clientType, newEndpoint)
}

func newEndpoint(ctx context.Context, _ adapter.Router, logger log.ContextLogger, tag string, options Options) (adapter.Endpoint, error) {
	if !options.TLS.Enabled || options.TLS.Insecure {
		return nil, E.New("SSTP requires verified TLS")
	}
	if options.TLS.ServerName != "" && !vpnclient.ValidHost(options.TLS.ServerName) {
		return nil, E.New("invalid SSTP server_name")
	}
	if options.TLS.Certificate != nil && strings.TrimSpace(strings.Join(options.TLS.Certificate, "\n")) == "" {
		return nil, E.New("empty SSTP certificate authority")
	}
	ep, err := vpnclient.New[sstp.RejectedPacket](ctx, logger, tag, clientType, options.Options)
	if err != nil {
		return nil, err
	}
	tlsConfig, err := tls.NewSTDClient(ctx, logger, options.Build().AddrString(), option.OutboundTLSOptions{
		Enabled:     true,
		ServerName:  options.TLS.ServerName,
		Certificate: options.TLS.Certificate,
		ALPN:        []string{"http/1.1"},
	})
	if err != nil {
		// The TLS parser includes the supplied PEM in its error.
		return nil, E.New("invalid SSTP TLS configuration")
	}
	host := tlsConfig.ServerName()
	if options.ServerPort != 0 && options.ServerPort != sstp.DefaultPort {
		host = M.ParseSocksaddrHostPort(host, options.ServerPort).String()
	}
	ep.Client, err = sstp.NewClient(sstp.ClientOptions{
		Context:     ctx,
		Logger:      logger,
		Server:      options.Build(),
		Dialer:      sessionDialer{ep.ServerDialer},
		TLS:         tlsConfig,
		Host:        host,
		Username:    options.Username,
		Password:    options.Password,
		AuthMethods: []string{"mschapv2", "eap-mschapv2"},
		MTU:         options.MTU,
		OnTunnelConfiguration: func(config sstp.TunnelConfiguration) error {
			return ep.Configure(config.MTU, config.Addresses)
		},
	})
	if err != nil {
		return nil, err
	}
	return ep, nil
}

// The pre-gtcpip client has no data write timeout. Unblock stalled writes
// on session cancellation, including while the client is shutting down.
type sessionDialer struct{ N.Dialer }

func (d sessionDialer) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	conn, err := d.Dialer.DialContext(ctx, network, destination)
	if err != nil {
		return nil, err
	}
	context.AfterFunc(ctx, func() { conn.Close() })
	return sessionConn{conn}, nil
}

type sessionConn struct{ net.Conn }

func (c sessionConn) Write(p []byte) (int, error) {
	if err := c.SetWriteDeadline(time.Now().Add(C.TCPTimeout)); err != nil {
		return 0, err
	}
	return c.Conn.Write(p)
}
