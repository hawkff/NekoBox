package main

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"regexp"
	"strings"
	"sync"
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

// clientTunnel makes the client and brings it up on first use and reports the outcome as events.
type clientTunnel struct {
	newClient func(ctx context.Context) (*tailcat.Client, error)
	ev        *events
	mu        sync.Mutex
	client    *tailcat.Client // set once up has made it
	isUp      atomic.Bool
}

func (t *clientTunnel) up(ctx context.Context) error {
	if t.isUp.Load() {
		return nil
	}
	t.mu.Lock()
	if t.client == nil {
		client, err := t.newClient(ctx)
		if err != nil {
			t.mu.Unlock()
			t.ev.fail("map_unavailable")
			return err
		}
		t.client = client
	}
	t.mu.Unlock()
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
			relay = relayLabel(region.RegionCode)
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

var regionCode = regexp.MustCompile(`^[a-z]{2,8}$`)

// relayLabel returns a relay's region code when it is fit to print: a short lowercase word, as the default relay
// list uses. Anything else is not printed: a custom list or an embedded relay can put a host name or an address
// there.
func relayLabel(code string) string {
	if regionCode.MatchString(code) {
		return code
	}
	return ""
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
	address, err = s.lookup(ctx, name)
	return false, address, err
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
