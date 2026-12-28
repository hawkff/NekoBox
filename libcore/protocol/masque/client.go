package masque

import (
	"context"
	"crypto/tls"
	"errors"
	"maps"
	"net"
	"net/http"
	"net/netip"
	"slices"
	"sync"
	"time"

	"github.com/apernet/quic-go"
	"github.com/apernet/quic-go/http3"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/endpoint"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/common/iponly"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/transport/wireguard"
	"github.com/sagernet/sing-tun/gtcpip/header"
	"github.com/sagernet/sing/common/bufio"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/xtls/xray-core/transport/internet/masque/connectip"
)

type client struct {
	endpoint.Adapter
	logger    log.ContextLogger
	dialer    N.Dialer
	server    M.Socksaddr
	tls       *tls.Config
	uri       string
	headers   http.Header
	addresses []netip.Prefix
	mtu       uint32

	mu       sync.Mutex
	ctx      context.Context
	current  *session
	sessions sync.WaitGroup
}

type session struct {
	ctx    context.Context
	cancel context.CancelFunc
	ready  chan struct{}
	stack  N.Dialer
	err    error
}

func (c *client) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage == adapter.StartStateInitialize {
		c.mu.Lock()
		c.ctx = scope.Context()
		c.mu.Unlock()
		scope.Add(func() error {
			c.mu.Lock()
			c.ctx = nil
			c.current = nil
			c.mu.Unlock()
			c.sessions.Wait()
			return nil
		})
	}
	return nil
}

func (c *client) InterfaceUpdated(context.Context) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.current != nil {
		c.current.cancel()
	}
}

// One tunnel per endpoint, opened only when sing-box routes traffic to it.
func (c *client) stack(ctx context.Context) (N.Dialer, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	c.mu.Lock()
	if c.ctx == nil || c.ctx.Err() != nil {
		c.mu.Unlock()
		return nil, net.ErrClosed
	}
	s := c.current
	if s == nil || s.ctx.Err() != nil {
		s = &session{ready: make(chan struct{})}
		s.ctx, s.cancel = context.WithCancel(c.ctx)
		c.current = s
		c.sessions.Go(func() { c.run(s) })
	}
	c.mu.Unlock()
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case <-s.ready:
		if s.err != nil {
			return nil, s.err
		}
		return s.stack, s.ctx.Err()
	}
}

func (c *client) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	stack, err := c.stack(ctx)
	if err != nil {
		return nil, err
	}
	return stack.DialContext(ctx, network, destination)
}

func (c *client) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	stack, err := c.stack(ctx)
	if err != nil {
		return nil, err
	}
	return stack.ListenPacket(ctx, destination)
}

type ipStack struct {
	wireguard.Device
	logger log.ContextLogger
}

func (s ipStack) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	conn, err := s.Device.ListenPacket(ctx, destination)
	if err != nil {
		return nil, err
	}
	return iponly.NewPacketConn(s.logger, conn), nil
}

// A delegated prefix isn't permission to forward traffic for other hosts.
func localPacket(packet []byte, ipv4, ipv6 netip.Addr) bool {
	switch header.IPVersion(packet) {
	case header.IPv4Version:
		return len(packet) >= header.IPv4MinimumSize && header.IPv4(packet).DestinationAddr() == ipv4
	case header.IPv6Version:
		return len(packet) >= header.IPv6MinimumSize && header.IPv6(packet).DestinationAddr() == ipv6
	}
	return false
}

func (c *client) run(s *session) {
	var workers sync.WaitGroup
	defer workers.Wait()
	scope := adapter.NewScope(s.ctx, c.logger)
	defer scope.Close()
	defer s.cancel()
	ctx, cancel := context.WithTimeout(s.ctx, C.TCPTimeout)
	conn, device, err := c.connect(ctx, scope)
	cancel()
	if err != nil {
		s.err = err
		close(s.ready)
		return
	}
	s.stack = dialer.NewResolveDialer(s.ctx, ipStack{device, c.logger}, false, "", adapter.DNSQueryOptions{}, 0)
	close(s.ready)
	workers.Go(func() {
		defer s.cancel()
		packet := make([]byte, 65535)
		for {
			n, err := conn.ReadPacket(packet)
			if err != nil {
				return
			}
			if !localPacket(packet[:n], device.Inet4Address(), device.Inet6Address()) {
				continue
			}
			if _, err := device.Write([][]byte{packet[:n]}, 0); err != nil {
				return
			}
		}
	})
	workers.Go(func() {
		defer s.cancel()
		packets, sizes := [][]byte{make([]byte, 65535)}, []int{0}
		for {
			if _, err := device.Read(packets, sizes, 0); err != nil {
				return
			}
			icmp, err := conn.WritePacket(packets[0][:sizes[0]])
			if err != nil {
				return
			}
			if len(icmp) != 0 {
				if _, err := device.Write([][]byte{icmp}, 0); err != nil {
					return
				}
			}
		}
	})
	workers.Go(func() {
		defer s.cancel()
		for {
			req, err := conn.ReceiveAddressRequest(s.ctx)
			if err != nil || req.Respond(make([]netip.Prefix, len(req.Prefixes)), nil) != nil {
				return
			}
		}
	})
	// Never continue sending from an address the proxy has withdrawn.
	for {
		assignment, err := conn.ReceiveAddressAssignment(s.ctx)
		if err != nil {
			return
		}
		for _, addr := range []netip.Addr{device.Inet4Address(), device.Inet6Address()} {
			if addr.IsValid() && !slices.ContainsFunc(assignment, func(a connectip.AssignedAddress) bool {
				return !a.Rejected() && a.IPPrefix.Contains(addr)
			}) {
				return
			}
		}
	}
}

func (c *client) connect(ctx context.Context, scope *adapter.Scope) (*connectip.Conn, wireguard.Device, error) {
	udp, err := c.dialer.DialContext(ctx, N.NetworkUDP, c.server)
	if err != nil {
		return nil, nil, err
	}
	scope.Add(udp.Close)
	q, err := quic.Dial(ctx, bufio.NewUnbindPacketConn(udp), udp.RemoteAddr(), c.tls, &quic.Config{
		EnableDatagrams:    true,
		DisablePathManager: true,
		MaxIncomingStreams: -1,
		// Leave room for a 1280-byte IP packet after QUIC and HTTP/3 framing.
		InitialPacketSize: 1350,
		KeepAlivePeriod:   10 * time.Second,
	})
	if err != nil {
		return nil, nil, err
	}
	closeQUIC := func() error { return q.CloseWithError(quic.ApplicationErrorCode(http3.ErrCodeNoError), "") }
	scope.Add(closeQUIC)
	// ReadResponse on a raw HTTP/3 stream doesn't observe the request context.
	stop := context.AfterFunc(ctx, func() { _ = closeQUIC() })
	defer stop()
	req, err := connectip.NewRequest(ctx, c.uri)
	if err != nil {
		return nil, nil, err
	}
	maps.Copy(req.Header(), c.headers)
	transport := http3.Transport{EnableDatagrams: true, DisableCompression: true}
	conn, response, err := connectip.NewClientConn(transport.NewClientConn(q)).Dial(req)
	if err != nil {
		return nil, nil, err
	}
	scope.Add(conn.Close)
	if response.Header.Get(http3.CapsuleProtocolHeader) != "?1" {
		return nil, nil, errors.New("MASQUE server did not enable capsules")
	}
	mtu := min(int(c.mtu), conn.MaxPacketSize())
	if mtu < minimumMTU {
		return nil, nil, errors.New("MASQUE tunnel cannot carry 1280-byte packets")
	}
	addresses := c.addresses
	if len(addresses) == 0 {
		addresses, err = requestAddresses(ctx, conn)
		if err != nil {
			return nil, nil, err
		}
	} else {
		conn.SetAssignedAddresses(addresses)
	}
	// No system interface, inbound handler or preferred routes: this stack only
	// terminates connections opened through DialContext and ListenPacket.
	device, err := wireguard.NewDevice(wireguard.DeviceOptions{
		Context: scope.Context(),
		Logger:  c.logger,
		MTU:     uint32(mtu),
		Address: addresses,
	})
	if err != nil {
		return nil, nil, err
	}
	scope.Add(device.Close)
	if err := device.Start(); err != nil {
		return nil, nil, err
	}
	if !stop() {
		return nil, nil, ctx.Err()
	}
	return conn, device, nil
}

func validateAddresses(addresses []netip.Prefix) error {
	var has4, has6 bool
	for _, prefix := range addresses {
		addr := prefix.Addr()
		if !addr.IsGlobalUnicast() || addr.Is4In6() || (addr.Is4() && has4) || (addr.Is6() && has6) {
			return errors.New("MASQUE requires at most one unicast address per family")
		}
		has4 = has4 || addr.Is4()
		has6 = has6 || addr.Is6()
	}
	return nil
}

var errAddressesRejected = errors.New("MASQUE server rejected both IPv4 and IPv6 address requests")

func requestAddresses(ctx context.Context, conn *connectip.Conn) ([]netip.Prefix, error) {
	ids, err := conn.RequestAddresses([]netip.Prefix{
		netip.PrefixFrom(netip.IPv4Unspecified(), 32), netip.PrefixFrom(netip.IPv6Unspecified(), 128),
	})
	if err != nil {
		return nil, err
	}
	var rejected4, rejected6 bool
	for {
		assignment, err := conn.ReceiveAddressAssignment(ctx)
		if err != nil {
			return nil, err
		}
		var addresses []netip.Prefix
		for _, a := range assignment {
			if a.Rejected() {
				if a.RequestID == ids[0] && a.IPPrefix.Addr().Is4() {
					rejected4 = true
				}
				if a.RequestID == ids[1] && a.IPPrefix.Addr().Is6() {
					rejected6 = true
				}
				continue
			}
			addr := a.IPPrefix.Addr()
			if !a.IPPrefix.IsSingleIP() {
				// Use the first host in a delegated prefix, as in Xray's MASQUE client.
				addr = a.IPPrefix.Masked().Addr().Next()
			}
			addresses = append(addresses, netip.PrefixFrom(addr, addr.BitLen()))
		}
		if len(addresses) != 0 {
			return addresses, validateAddresses(addresses)
		}
		if rejected4 && rejected6 {
			return nil, errAddressesRejected
		}
	}
}
