// SPDX-License-Identifier: GPL-3.0-or-later
// Adapted from throneproj/sing-box@2cfd02932e41, protocol/warpmasque.
// Copyright (C) 2022 by nekohasekai <contact-sagernet@sekai.icu>

package warpmasque

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"sync"
	"time"

	"github.com/sagernet/quic-go"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/endpoint"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/common/iponly"
	"github.com/sagernet/sing-box/common/tls"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/transport/openvpn"
	"github.com/sagernet/sing-tun"
	"github.com/sagernet/sing-tun/gtcpip/header"
	"github.com/sagernet/sing/common/buf"
	"github.com/sagernet/sing/common/bufio"
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

const endpointType = "masque"

func RegisterEndpoint(registry *endpoint.Registry) {
	endpoint.Register(registry, endpointType, NewEndpoint)
}

var (
	_ adapter.FlowOutbound               = (*Endpoint)(nil)
	_ adapter.InterfaceUpdateListener    = (*Endpoint)(nil)
	_ dialer.PacketDialerWithDestination = (*Endpoint)(nil)
)

type Endpoint struct {
	endpoint.Adapter
	ctx       context.Context
	logger    log.ContextLogger
	dns       adapter.DNSRouter
	dialer    N.Dialer
	server    M.Socksaddr
	tls       tls.Config
	transport option.QUICOptions
	http2Only bool
	fallback  bool
	config    openvpn.Configuration
	device    openvpn.Device

	once    sync.Once
	done    chan struct{}
	mu      sync.Mutex
	cancel  context.CancelFunc
	conn    tunnel
	ready   chan struct{}
	dialErr error
}

func NewEndpoint(ctx context.Context, _ adapter.Router, logger log.ContextLogger, tag string, options Options) (adapter.Endpoint, error) {
	if err := options.validate(); err != nil {
		return nil, err
	}
	config, err := options.clientTLS(ctx, logger)
	if err != nil {
		return nil, err
	}
	manager := service.FromContext[adapter.NetworkManager](ctx)
	if manager == nil || !manager.AutoDetectInterface() || manager.ProtectFunc() == nil || manager.AutoDetectInterfaceFunc() == nil {
		return nil, E.New("masque requires route.auto_detect_interface and platform socket protection")
	}
	dns := service.FromContext[adapter.DNSRouter](ctx)
	if dns == nil || options.ServerIsDomain() && service.FromContext[adapter.DNSTransportManager](ctx) == nil {
		return nil, E.New("masque requires sing-box DNS services")
	}
	outbound, err := dialer.NewWithOptions(dialer.Options{
		Context: ctx, Options: options.DialerOptions, RemoteIsDomain: options.ServerIsDomain(), NewDialer: true,
	})
	if err != nil {
		return nil, err
	}
	return &Endpoint{
		Adapter:   endpoint.NewAdapter(endpointType, tag, []string{N.NetworkTCP, N.NetworkUDP, N.NetworkICMP}, nil),
		logger:    logger,
		dns:       dns,
		dialer:    outbound,
		server:    options.ServerOptions.Build().Unwrap(),
		tls:       config,
		transport: options.QUICOptions,
		http2Only: options.HTTPVersion == 2,
		fallback:  !options.DisableVersionFallback,
		config:    openvpn.Configuration{MTU: options.MTU, Address: options.Address},
		ready:     make(chan struct{}),
		done:      make(chan struct{}),
	}, nil
}

func (e *Endpoint) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage != adapter.StartStateInitialize {
		return nil
	}
	e.ctx = scope.Context()
	// Use only sing-box's gVisor device, with no system interface or inbound
	// handler. Unmatched packets must never open connections on the host.
	device, err := openvpn.NewDevice(openvpn.DeviceOptions{
		Context: e.ctx, Logger: e.logger, MTU: e.config.MTU, Configuration: e.config,
	})
	if err != nil {
		return err
	}
	e.device = device
	device.SetPacketWriter(e.writeBuffers)
	scope.Add(func() error {
		e.once.Do(func() { close(e.done) })
		<-e.done
		return device.Close()
	})
	return device.Start()
}

func (e *Endpoint) InterfaceUpdated(context.Context) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.cancel != nil {
		e.cancel()
	}
}

func (e *Endpoint) startLoop() {
	e.once.Do(func() { go e.loop() })
}

func (e *Endpoint) loop() {
	defer close(e.done)
	delay := time.Second
	for e.ctx.Err() == nil {
		ctx, cancel := context.WithCancel(e.ctx)
		e.mu.Lock()
		e.cancel = cancel
		if e.dialErr != nil {
			e.ready = make(chan struct{})
			e.dialErr = nil
		}
		e.mu.Unlock()
		started := time.Now()
		conn, err := e.connect(ctx)
		e.mu.Lock()
		e.conn, e.dialErr = conn, err
		close(e.ready)
		e.mu.Unlock()
		if err == nil {
			stop := context.AfterFunc(ctx, conn.close)
			err = e.readPackets(conn)
			stop()
			e.mu.Lock()
			e.conn, e.ready = nil, make(chan struct{})
			e.mu.Unlock()
			conn.close()
		}
		if ctx.Err() == nil {
			e.logger.Warn("MASQUE tunnel: ", err)
		}
		if time.Since(started) > 30*time.Second {
			delay = time.Second
		}
		select {
		case <-ctx.Done():
			delay = time.Second
		case <-time.After(delay):
			delay = min(2*delay, time.Minute)
		}
		cancel()
	}
}

func (e *Endpoint) waitReady(ctx context.Context) error {
	var timeout <-chan time.Time
	for {
		if e.ctx == nil || e.ctx.Err() != nil {
			return net.ErrClosed
		}
		if err := ctx.Err(); err != nil {
			return err
		}
		e.startLoop()
		e.mu.Lock()
		ready, connected, err := e.ready, e.conn != nil, e.dialErr
		e.mu.Unlock()
		if connected || err != nil {
			return err
		}
		if timeout == nil {
			timeout = time.After(C.TCPTimeout)
		}
		select {
		case <-ready:
			// A reconnect may already have replaced this attempt. Keep the original deadline.
		case <-ctx.Done():
			return ctx.Err()
		case <-e.ctx.Done():
			return net.ErrClosed
		case <-timeout:
			return context.DeadlineExceeded
		}
	}
}

func (e *Endpoint) readPackets(conn tunnel) error {
	v4, v6 := e.device.PortAddresses()
	packet := buf.NewSize(openvpn.PacketHeadroom + int(e.config.MTU))
	defer packet.Release()
	for {
		packet.Resize(openvpn.PacketHeadroom, 0)
		if err := conn.readPacket(packet); err != nil {
			return err
		}
		if !addressedToTunnel(packet.Bytes(), v4, v6) {
			continue
		}
		if err := e.device.WriteInboundBuffers([]*buf.Buffer{packet}); err != nil {
			e.logger.Debug("deliver MASQUE packet: ", err)
		}
	}
}

func addressedToTunnel(packet []byte, v4, v6 netip.Addr) bool {
	switch header.IPVersion(packet) {
	case header.IPv4Version:
		ip := header.IPv4(packet)
		return ip.IsValid(len(packet)) && ip.DestinationAddr() == v4
	case header.IPv6Version:
		ip := header.IPv6(packet)
		return ip.IsValid(len(packet)) && ip.DestinationAddr() == v6
	}
	return false
}

func (e *Endpoint) writeBuffers(buffers []*buf.Buffer) error {
	defer buf.ReleaseMulti(buffers)
	for _, packet := range buffers {
		if err := e.writePacket(packet.Bytes()); err != nil {
			return err
		}
	}
	return nil
}

func (e *Endpoint) writePacket(packet []byte) error {
	e.mu.Lock()
	conn := e.conn
	e.mu.Unlock()
	if conn == nil {
		return net.ErrClosed
	}
	err := conn.writePacket(packet)
	var tooLarge *quic.DatagramTooLargeError
	if err != nil && !errors.As(err, &tooLarge) {
		conn.close()
	}
	return err
}

func (e *Endpoint) PreMatchFlow(network string, destination netip.Addr) adapter.PreMatchAction {
	// The tun inbound probes GSO support without a destination. Do not dial for that probe.
	if destination.IsValid() {
		if e.ctx == nil || e.ctx.Err() != nil {
			return adapter.PreMatchReject
		}
		e.startLoop()
		e.mu.Lock()
		ready := e.conn != nil
		e.mu.Unlock()
		if !ready && network != N.NetworkICMP {
			return adapter.PreMatchContinue
		}
	}
	return adapter.PreMatchFlow
}

func (e *Endpoint) PortAddresses() (netip.Addr, netip.Addr) { return e.device.PortAddresses() }
func (e *Endpoint) PortMTU() uint32                         { return e.device.PortMTU() }
func (e *Endpoint) AttachReturn(path tun.Return) error      { return e.device.AttachReturn(path) }
func (e *Endpoint) DetachReturn(path tun.Return) error      { return e.device.DetachReturn(path) }

func (e *Endpoint) WritePackets(packets [][]byte) error {
	for _, packet := range packets {
		if err := e.writePacket(packet); err != nil {
			return err
		}
	}
	return nil
}

func (e *Endpoint) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	if !destination.IsValid() {
		return nil, E.New("invalid destination")
	}
	if err := e.waitReady(ctx); err != nil {
		return nil, err
	}
	if destination.IsDomain() {
		addresses, err := e.dns.Lookup(ctx, destination.Fqdn, adapter.DNSQueryOptions{})
		if err != nil {
			return nil, err
		}
		return N.DialSerial(ctx, e.device, network, destination, addresses)
	}
	return e.device.DialContext(ctx, network, destination)
}

func (e *Endpoint) ListenPacketWithDestination(ctx context.Context, destination M.Socksaddr) (net.PacketConn, netip.Addr, error) {
	if err := e.waitReady(ctx); err != nil {
		return nil, netip.Addr{}, err
	}
	address := destination.Addr
	var conn net.PacketConn
	var err error
	if destination.IsDomain() {
		addresses, lookupErr := e.dns.Lookup(ctx, destination.Fqdn, adapter.DNSQueryOptions{})
		if lookupErr != nil {
			return nil, netip.Addr{}, lookupErr
		}
		conn, address, err = N.ListenSerial(ctx, e.device, destination, addresses)
	} else {
		conn, err = e.device.ListenPacket(ctx, destination)
	}
	if err != nil {
		return nil, netip.Addr{}, err
	}
	return iponly.NewPacketConn(e.logger, conn), address, nil
}

func (e *Endpoint) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	conn, address, err := e.ListenPacketWithDestination(ctx, destination)
	if err != nil {
		return nil, err
	}
	if destination.IsDomain() {
		return bufio.NewNATPacketConn(bufio.NewPacketConn(conn), M.SocksaddrFrom(address, destination.Port), destination), nil
	}
	return conn, nil
}
