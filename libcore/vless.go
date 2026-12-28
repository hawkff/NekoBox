package libcore

import (
	"context"
	"errors"
	"net"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/vless"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

type vlessOptions struct {
	option.VLESSOutboundOptions
	StrictVision bool `json:"strict_vision,omitempty"`
}

func registerVLESS(registry *outbound.Registry) {
	outbound.Register(registry, C.TypeVLESS, func(ctx context.Context, router adapter.Router, logger log.ContextLogger, tag string, options vlessOptions) (adapter.Outbound, error) {
		if !options.StrictVision {
			return vless.NewOutbound(ctx, router, logger, tag, options.VLESSOutboundOptions)
		}
		allow := options.Flow == "xtls-rprx-vision-udp443"
		if allow {
			options.Flow = "xtls-rprx-vision"
		}
		client, err := vless.NewStrictVisionOutbound(ctx, router, logger, tag, options.VLESSOutboundOptions)
		if err != nil {
			return nil, err
		}
		if allow {
			return client, nil
		}
		return &visionOutbound{client}, nil
	})
}

// Automatic keeps the standard Vision flow's UDP/443 policy on this hop only.
type visionOutbound struct{ *vless.Outbound }

var errVisionUDP443 = errors.New("Vision rejects UDP/443")

func (o *visionOutbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	if N.NetworkName(network) != N.NetworkUDP {
		return o.Outbound.DialContext(ctx, network, destination)
	}
	if destination.Port == 443 {
		return nil, errVisionUDP443
	}
	conn, err := o.Outbound.DialContext(ctx, network, destination)
	if err != nil {
		return nil, err
	}
	// A connected UDP caller must not get the underlying multi-destination writer.
	return visionConn{conn}, nil
}

func (o *visionOutbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	if destination.Port == 443 {
		return nil, errVisionUDP443
	}
	conn, err := o.Outbound.ListenPacket(ctx, destination)
	if err != nil {
		return nil, err
	}
	return visionPackets{conn}, nil
}

type visionConn struct{ net.Conn }

type visionPackets struct{ net.PacketConn }

// XUDP reads framed packets and needs a deadline wrapper even after the port guard.
func (c visionConn) NeedAdditionalReadDeadline() bool    { return true }
func (c visionPackets) NeedAdditionalReadDeadline() bool { return true }

func (c visionPackets) WriteTo(p []byte, addr net.Addr) (int, error) {
	if M.SocksaddrFromNet(addr).Port == 443 {
		return 0, errVisionUDP443
	}
	return c.PacketConn.WriteTo(p, addr)
}
