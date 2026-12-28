// Client integration adapted from Throne's sing-box (2cfd02932e41),
// Copyright (C) 2022 nekohasekai, GPL-3.0-or-later.
package ikev2

import (
	"context"
	"strings"

	"libcore/protocol/vpnclient"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/endpoint"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-ikev2"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/json/badoption"
	"github.com/sagernet/sing/common/ntp"
)

const clientType = "ikev2-client"

type Options struct {
	vpnclient.Options
	Transport   ikev2.Transport            `json:"transport,omitempty"`
	LocalID     string                     `json:"local_id,omitempty"`
	RemoteID    string                     `json:"remote_id,omitempty"`
	Certificate badoption.Listable[string] `json:"certificate,omitempty"`
}

func RegisterEndpoint(registry *endpoint.Registry) {
	endpoint.Register(registry, clientType, newEndpoint)
}

func newEndpoint(ctx context.Context, _ adapter.Router, logger log.ContextLogger, tag string, options Options) (adapter.Endpoint, error) {
	ca := strings.Join(options.Certificate, "\n")
	if options.Certificate != nil && strings.TrimSpace(ca) == "" {
		return nil, E.New("empty IKEv2 certificate authority")
	}
	ep, err := vpnclient.New[ikev2.RejectedPacket](ctx, logger, tag, clientType, options.Options)
	if err != nil {
		return nil, err
	}
	ep.Client, err = ikev2.NewClient(ikev2.ClientOptions{
		Context:              ctx,
		Logger:               logger,
		Time:                 ntp.TimeFuncFromContext(ctx),
		Server:               options.Build(),
		Dialer:               ep.ServerDialer,
		LookupAddresses:      ep.LookupServer,
		Transport:            options.Transport,
		LocalID:              options.LocalID,
		RemoteID:             options.RemoteID,
		RootCAs:              adapter.RootPoolFromContext(ctx),
		CertificateAuthority: []byte(ca),
		Authentication: ikev2.ClientAuthenticationOptions{
			Username: options.Username,
			Password: options.Password,
		},
		MTU: options.MTU,
		OnTunnelConfiguration: func(event ikev2.TunnelConfigurationEvent) error {
			return ep.Configure(event.Configuration.MTU, event.Configuration.Addresses)
		},
	})
	if err != nil {
		return nil, err
	}
	return ep, nil
}
