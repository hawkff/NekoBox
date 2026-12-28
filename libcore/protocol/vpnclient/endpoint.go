// Client packet bridge adapted from SagerNet/sing-box and Throne's sing-box
// (2cfd02932e41), Copyright (C) 2022 nekohasekai, GPL-3.0-or-later.
package vpnclient

import (
	"context"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/endpoint"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/common/iponly"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/transport/openvpn"
	"github.com/sagernet/sing/common/buf"
	"github.com/sagernet/sing/common/bufio"
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

type Options struct {
	option.ServerOptions
	Username       string                       `json:"username"`
	Password       string                       `json:"password"`
	MTU            uint32                       `json:"mtu,omitempty"`
	DomainResolver *option.DomainResolveOptions `json:"domain_resolver,omitempty"`
	System         bool                         `json:"system,omitempty"`
	Detour         string                       `json:"detour,omitempty"`
}

type Client[R any] interface {
	adapter.SimpleLifecycle
	WaitReady(context.Context) error
	UpdateNetwork()
	ReadDataPackets(context.Context) ([]*buf.Buffer, error)
	WriteDataPacketBuffers([]*buf.Buffer) ([]R, error)
}

type Endpoint[R any] struct {
	endpoint.Adapter
	Client       Client[R]
	ServerDialer N.Dialer
	logger       log.ContextLogger
	dns          adapter.DNSRouter
	device       openvpn.Device
	started      atomic.Bool
}

func New[R any](ctx context.Context, logger log.ContextLogger, tag, protocol string, options Options) (*Endpoint[R], error) {
	if options.System || options.Detour != "" {
		return nil, E.New(protocol, " does not support system mode or detours")
	}
	if !ValidHost(options.Server) || options.Username == "" || options.Password == "" {
		return nil, E.New(protocol, " requires a valid server, username and password")
	}
	if options.MTU != 0 && (options.MTU < 68 || options.MTU > 65535) {
		return nil, E.New("invalid tunnel MTU")
	}
	if options.DomainResolver != nil && options.DomainResolver.Server == "" {
		return nil, E.New("empty domain_resolver")
	}
	manager := service.FromContext[adapter.NetworkManager](ctx)
	if manager == nil || !manager.AutoDetectInterface() || manager.ProtectFunc() == nil || manager.AutoDetectInterfaceFunc() == nil {
		return nil, E.New(protocol, " requires platform socket protection and route.auto_detect_interface")
	}
	dns := service.FromContext[adapter.DNSRouter](ctx)
	if dns == nil || options.ServerIsDomain() && service.FromContext[adapter.DNSTransportManager](ctx) == nil {
		return nil, E.New("missing sing-box DNS services")
	}
	var dialOptions option.DialerOptions
	dialOptions.DomainResolver = options.DomainResolver
	serverDialer, err := dialer.NewWithOptions(dialer.Options{
		Context: ctx, Options: dialOptions, RemoteIsDomain: options.ServerIsDomain(), NewDialer: true,
	})
	if err != nil {
		return nil, err
	}
	return &Endpoint[R]{
		Adapter:      endpoint.NewAdapter(protocol, tag, []string{N.NetworkTCP, N.NetworkUDP}, nil),
		ServerDialer: serverDialer,
		logger:       logger,
		dns:          dns,
	}, nil
}

func ValidHost(host string) bool {
	addr := M.ParseSocksaddrHostPort(host, 0)
	if addr.IsIP() {
		return addr.Addr.Zone() == ""
	}
	return host != "." && M.IsDomainName(host)
}

func (e *Endpoint[R]) LookupServer(ctx context.Context, domain string) ([]netip.Addr, error) {
	resolver, ok := e.ServerDialer.(dialer.ResolveDialer)
	if !ok {
		return nil, E.New("missing server resolver")
	}
	return e.dns.Lookup(ctx, domain, resolver.QueryOptions())
}

func (e *Endpoint[R]) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	switch stage {
	case adapter.StartStateInitialize:
		// Only use the gVisor device. No handler means peers cannot initiate
		// connections through the router, including to loopback or the LAN.
		device, err := openvpn.NewDevice(openvpn.DeviceOptions{Context: scope.Context(), Logger: e.logger})
		if err != nil {
			return err
		}
		e.device = device
		scope.Add(device.Close)
		device.SetPacketWriter(func(packets []*buf.Buffer) error {
			rejected, err := e.Client.WriteDataPacketBuffers(packets)
			if err == nil && len(rejected) != 0 {
				return E.New("tunnel rejected outbound packet")
			}
			return err
		})
		return device.Start()
	case adapter.StartStatePostStart:
		var reader sync.WaitGroup
		scope.Add(func() error {
			e.started.Store(false)
			err := e.Client.Close()
			reader.Wait()
			return err
		})
		if err := e.Client.Start(); err != nil {
			return err
		}
		reader.Go(func() { e.readPackets(scope.Context()) })
		e.started.Store(true)
	}
	return nil
}

func (e *Endpoint[R]) Configure(mtu uint32, addresses []netip.Prefix) error {
	return e.device.UpdateConfiguration(openvpn.Configuration{MTU: mtu, Address: addresses})
}

func (e *Endpoint[R]) readPackets(ctx context.Context) {
	for ctx.Err() == nil {
		packets, err := e.Client.ReadDataPackets(ctx)
		if err != nil {
			return
		}
		err = e.device.WriteInboundBuffers(packets)
		buf.ReleaseMulti(packets)
		if err != nil {
			e.logger.Debug(E.Cause(err, "write tunnel packet to stack"))
		}
	}
}

func (e *Endpoint[R]) InterfaceUpdated(context.Context) {
	if e.started.Load() {
		e.Client.UpdateNetwork()
	}
}

func (e *Endpoint[R]) waitReady(ctx context.Context, address netip.Addr) error {
	if !e.started.Load() || !address.IsValid() {
		return E.New("tunnel not started or invalid destination")
	}
	ctx, cancel := context.WithTimeout(ctx, C.TCPTimeout)
	defer cancel()
	if err := e.Client.WaitReady(ctx); err != nil {
		return err
	}
	// SSTP can finish negotiating the two address families independently.
	if client, ok := e.Client.(interface {
		WaitAddress(context.Context, netip.Addr) error
	}); ok {
		return client.WaitAddress(ctx, address)
	}
	return nil
}

func (e *Endpoint[R]) lookup(ctx context.Context, domain string) ([]netip.Addr, error) {
	if !e.started.Load() {
		return nil, net.ErrClosed
	}
	addresses, err := e.dns.Lookup(ctx, domain, adapter.DNSQueryOptions{})
	if err == nil && len(addresses) == 0 {
		return nil, E.New("no destination addresses")
	}
	return addresses, err
}

func (e *Endpoint[R]) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	if destination.IsDomain() {
		addresses, err := e.lookup(ctx, destination.Fqdn)
		if err != nil {
			return nil, err
		}
		return N.DialSerial(ctx, e, network, destination, addresses)
	}
	if err := e.waitReady(ctx, destination.Addr); err != nil {
		return nil, err
	}
	return e.device.DialContext(ctx, network, destination)
}

func (e *Endpoint[R]) ListenPacketWithDestination(ctx context.Context, destination M.Socksaddr) (net.PacketConn, netip.Addr, error) {
	if destination.IsDomain() {
		addresses, err := e.lookup(ctx, destination.Fqdn)
		if err != nil {
			return nil, netip.Addr{}, err
		}
		return N.ListenSerial(ctx, e, destination, addresses)
	}
	if err := e.waitReady(ctx, destination.Addr); err != nil {
		return nil, netip.Addr{}, err
	}
	conn, err := e.device.ListenPacket(ctx, destination)
	if err != nil {
		return nil, netip.Addr{}, err
	}
	return iponly.NewPacketConn(e.logger, conn), destination.Addr, nil
}

func (e *Endpoint[R]) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	conn, address, err := e.ListenPacketWithDestination(ctx, destination)
	if err != nil {
		return nil, err
	}
	if destination.IsDomain() {
		return bufio.NewNATPacketConn(bufio.NewPacketConn(conn), M.SocksaddrFrom(address, destination.Port), destination), nil
	}
	return conn, nil
}
