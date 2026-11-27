package main

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"strings"
	"sync/atomic"
	"time"

	"github.com/tailscale/tailcat"
	"tailscale.com/ipn/ipnstate"
)

const (
	dialTimeout = 10 * time.Second // the peer drops what it does not serve, it never resets
	serverName  = "server.tailcat"
	statusName  = "status.tailcat"
)

var (
	errNotAllowed = errors.New("destination not allowed")
	errNoTunnel   = errors.New("no usable tailcat address")
)

// tunnel is what the sidecar uses of a tailcat client; tests replace it.
type tunnel interface {
	DialTCPPort(ctx context.Context, port uint16) (net.Conn, error)
	DialUDPPort(ctx context.Context, port uint16) (tailcat.ConnPacketConn, error)
	DialTCP(ctx context.Context, destination netip.AddrPort) (net.Conn, error)
	DialUDP(ctx context.Context, destination netip.AddrPort) (tailcat.ConnPacketConn, error)
	DiscoPing(ctx context.Context) (*ipnstate.PingResult, error)
}

// clientTunnel brings the client up on first use and reports the outcome as events.
type clientTunnel struct {
	client *tailcat.Client
	ev     *events
	isUp   atomic.Bool
}

func (t *clientTunnel) up(ctx context.Context) error {
	if t.isUp.Load() {
		return nil
	}
	if _, err := t.client.Ping(ctx); err != nil {
		if strings.Contains(err.Error(), "fetching DERPMap") {
			t.ev.fail("map_unavailable")
		} else {
			t.ev.fail("no_answer")
		}
		return err
	}
	if t.isUp.CompareAndSwap(false, true) {
		relay := ""
		if region := t.client.DERPRegion(); region != nil {
			relay = region.RegionCode
		}
		t.ev.up("relay", relay) // the first answer always comes through the relay
	}
	return nil
}

func (t *clientTunnel) DialTCPPort(ctx context.Context, port uint16) (net.Conn, error) {
	if err := t.up(ctx); err != nil {
		return nil, err
	}
	return t.client.DialTCPPort(ctx, port)
}

func (t *clientTunnel) DialUDPPort(ctx context.Context, port uint16) (tailcat.ConnPacketConn, error) {
	if err := t.up(ctx); err != nil {
		return nil, err
	}
	return t.client.DialUDPPort(ctx, port)
}

func (t *clientTunnel) DialTCP(ctx context.Context, destination netip.AddrPort) (net.Conn, error) {
	if err := t.up(ctx); err != nil {
		return nil, err
	}
	return t.client.DialTCP(ctx, destination)
}

func (t *clientTunnel) DialUDP(ctx context.Context, destination netip.AddrPort) (tailcat.ConnPacketConn, error) {
	if err := t.up(ctx); err != nil {
		return nil, err
	}
	return t.client.DialUDP(ctx, destination)
}

func (t *clientTunnel) DiscoPing(ctx context.Context) (*ipnstate.PingResult, error) {
	if err := t.up(ctx); err != nil {
		return nil, err
	}
	return t.client.DiscoPing(ctx)
}

func normalizeName(host string) string {
	return strings.ToLower(strings.TrimSuffix(host, "."))
}

func reservedName(name string) bool {
	return name == "tailcat" || strings.HasSuffix(name, ".tailcat")
}

// target maps a destination to the server itself (toServer) or to an address behind the exit node.
func (s *sidecar) target(ctx context.Context, host string) (toServer bool, address netip.Addr, err error) {
	if s.tunnel == nil {
		return false, address, errNoTunnel
	}
	name := normalizeName(host)
	if name == serverName {
		return true, address, nil
	}
	if !s.exitNode || name == "" || reservedName(name) {
		return false, address, errNotAllowed
	}
	if address, err := netip.ParseAddr(host); err == nil {
		return false, address.Unmap(), nil
	}
	// A trailing dot keeps the system's search domains out of the exit node's DNS.
	addresses, err := s.exitDNS.LookupNetIP(ctx, "ip", name+".")
	if err != nil {
		return false, address, err
	}
	if len(addresses) == 0 {
		return false, address, errors.New("no addresses")
	}
	address = addresses[0].Unmap()
	for _, candidate := range addresses {
		if candidate.Unmap().Is4() {
			return false, candidate.Unmap(), nil
		}
	}
	return false, address, nil
}

func (s *sidecar) dialTCP(ctx context.Context, host string, port uint16) (net.Conn, error) {
	toServer, address, err := s.target(ctx, host)
	if err != nil {
		return nil, err
	}
	if toServer {
		return s.tunnel.DialTCPPort(ctx, port)
	}
	return s.tunnel.DialTCP(ctx, netip.AddrPortFrom(address, port))
}

func (s *sidecar) dialUDP(ctx context.Context, host string, port uint16) (tailcat.ConnPacketConn, error) {
	toServer, address, err := s.target(ctx, host)
	if err != nil {
		return nil, err
	}
	if toServer {
		return s.tunnel.DialUDPPort(ctx, port)
	}
	return s.tunnel.DialUDP(ctx, netip.AddrPortFrom(address, port))
}

// exitResolver asks server:53 behind the exit node, with the framing the Go resolver asks for: UDP gets the
// tunnel's datagram socket, TCP (after a truncated UDP answer) a stream.
func exitResolver(t tunnel, server netip.Addr) *net.Resolver {
	destination := netip.AddrPortFrom(server, 53)
	return &net.Resolver{PreferGo: true, Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
		if strings.HasPrefix(network, "udp") {
			return t.DialUDP(ctx, destination)
		}
		conn, err := t.DialTCP(ctx, destination)
		if err != nil {
			return nil, err
		}
		return streamConn{conn}, nil
	}}
}

// streamConn shows only net.Conn: the Go resolver picks datagram framing for anything that is a net.PacketConn.
type streamConn struct{ net.Conn }
