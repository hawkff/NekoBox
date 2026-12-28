// SPDX-License-Identifier: GPL-3.0-or-later
// Adapted from throneproj/sing-box@2cfd02932e41, transport/warpmasque.
// Copyright (C) 2022 by nekohasekai <contact-sagernet@sekai.icu>

package warpmasque

import (
	"context"
	"errors"
	"io"
	"net/http"
	"net/url"
	"sync"
	"time"

	"github.com/sagernet/quic-go"
	"github.com/sagernet/quic-go/http3"
	"github.com/sagernet/quic-go/quicvarint"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/common/tls"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing/common/buf"
	E "github.com/sagernet/sing/common/exceptions"
	N "github.com/sagernet/sing/common/network"

	"golang.org/x/net/http2"
)

const (
	connectHost         = "cloudflareaccess.com"
	connectProtocol     = "cf-connect-ip"
	settingH3Datagram00 = 0x276
)

type tunnel interface {
	readPacket(*buf.Buffer) error
	writePacket([]byte) error
	close()
}

func (e *Endpoint) connect(lifetime context.Context) (tunnel, error) {
	ctx, cancel := context.WithTimeout(lifetime, C.TCPTimeout)
	defer cancel()
	if e.http2Only {
		return e.connectHTTP2(ctx, lifetime)
	}
	if !e.fallback {
		return e.connectHTTP3(ctx)
	}
	// Leave time for TCP CONNECT when the network silently drops UDP.
	udpCtx, cancelUDP := context.WithTimeout(ctx, 3*time.Second)
	conn, udpErr := e.connectHTTP3(udpCtx)
	cancelUDP()
	if udpErr == nil || ctx.Err() != nil {
		return conn, udpErr
	}
	conn, err := e.connectHTTP2(ctx, lifetime)
	if err != nil {
		return nil, errors.Join(E.Cause(udpErr, "HTTP/3"), E.Cause(err, "HTTP/2"))
	}
	return conn, nil
}

type http2Tunnel struct {
	client *http2.ClientConn
	writer *io.PipeWriter
	body   io.ReadCloser
	parser *http3.CapsuleParser
	once   sync.Once
}

func (e *Endpoint) connectHTTP2(ctx, lifetime context.Context) (tunnel, error) {
	opts := e.transport
	transport, err := http2.ConfigureTransports(&http.Transport{HTTP2: &http.HTTP2Config{
		MaxReceiveBufferPerStream:     int(opts.StreamReceiveWindow.Value()),
		MaxReceiveBufferPerConnection: int(opts.ConnectionReceiveWindow.Value()),
		MaxConcurrentStreams:          opts.MaxConcurrentStreams,
		SendPingTimeout:               time.Duration(opts.KeepAlivePeriod),
		PingTimeout:                   time.Duration(opts.IdleTimeout),
	}})
	if err != nil {
		return nil, err
	}
	transport.DisableCompression = true
	raw, err := e.dialer.DialContext(ctx, N.NetworkTCP, e.server)
	if err != nil {
		return nil, err
	}
	config := e.tls.Clone()
	config.SetNextProtos([]string{http2.NextProtoTLS})
	secured, err := tls.ClientHandshake(ctx, raw, config)
	if err != nil {
		raw.Close()
		return nil, err
	}
	// The WARP edge may complete TLS without selecting an ALPN protocol.
	if proto := secured.ConnectionState().NegotiatedProtocol; proto != "" && proto != http2.NextProtoTLS {
		secured.Close()
		return nil, E.New("expected HTTP/2, negotiated ", proto)
	}
	// The CONNECT body is the tunnel. Stop enforcing the dial deadline once it opens.
	reader, writer := io.Pipe()
	stop := context.AfterFunc(ctx, func() {
		writer.CloseWithError(ctx.Err())
		raw.Close()
	})
	client, err := transport.NewClientConn(secured)
	if err != nil {
		stop()
		writer.Close()
		secured.Close()
		return nil, err
	}
	conn := &http2Tunnel{client: client, writer: writer}
	const authority = connectHost + ":443"
	req := &http.Request{
		Method: http.MethodConnect,
		Host:   authority,
		URL:    &url.URL{Scheme: "https", Host: authority},
		Header: http.Header{
			"Cf-Connect-Proto": {connectProtocol},
			"Pq-Enabled":       {"false"},
			"User-Agent":       {""},
		},
		Body: reader, ContentLength: -1,
	}
	resp, err := client.RoundTrip(req.WithContext(lifetime))
	if resp != nil {
		conn.body = resp.Body
	}
	if !stop() {
		err = ctx.Err()
	}
	if err == nil && resp.StatusCode/100 != 2 {
		err = E.New("HTTP/2 CONNECT status: ", resp.StatusCode)
	}
	if err != nil {
		conn.close()
		return nil, err
	}
	conn.parser = http3.NewCapsuleParser(resp.Body)
	return conn, nil
}

func (c *http2Tunnel) close() {
	c.once.Do(func() {
		c.writer.Close()
		c.client.Close()
		if c.body != nil {
			c.body.Close()
		}
	})
}

func (c *http2Tunnel) readPacket(packet *buf.Buffer) error {
	for {
		typ, reader, err := c.parser.Next()
		if err != nil {
			return err
		}
		size := reader.Remaining()
		if typ != 0 || size == 0 || size > int64(packet.FreeLen()) {
			if err := reader.Discard(); err != nil {
				return err
			}
			continue
		}
		_, err = packet.ReadFullFrom(reader, int(size))
		return err
	}
}

func (c *http2Tunnel) writePacket(packet []byte) error {
	// A single pipe write keeps concurrent capsule headers and payloads together.
	frame := buf.NewSize(1 + quicvarint.Len(uint64(len(packet))) + len(packet))
	defer frame.Release()
	if err := http3.WriteCapsule(frame, 0, packet); err != nil {
		return err
	}
	_, err := c.writer.Write(frame.Bytes())
	return err
}

type http3Tunnel struct {
	transport      *quic.Transport
	conn           *quic.Conn
	stream         *http3.RequestStream
	draftDatagrams bool
	once           sync.Once
}

func (e *Endpoint) connectHTTP3(ctx context.Context) (tunnel, error) {
	config := e.tls.Clone()
	config.SetNextProtos([]string{http3.NextProtoH3})
	std, err := config.STDConfig()
	if err != nil {
		return nil, err
	}
	server := e.server
	transport := &quic.Transport{ConnectionIDLength: 20}
	if server.IsDomain() {
		// Use sing-box's resolver and the protected socket, without a domain NAT wrapper.
		resolver, ok := e.dialer.(dialer.PacketDialerWithDestination)
		if !ok {
			return nil, E.New("missing UDP server resolver")
		}
		transport.Conn, server.Addr, err = resolver.ListenPacketWithDestination(ctx, server)
		server.Fqdn = ""
	} else {
		transport.Conn, err = e.dialer.ListenPacket(ctx, server)
	}
	if err != nil {
		return nil, err
	}
	transport.SetCreatedConn(true)
	transport.SetSingleUse(true)
	opts := e.transport
	conn, err := transport.Dial(ctx, server.UDPAddr(), std, &quic.Config{
		HandshakeIdleTimeout:           config.HandshakeTimeout(),
		MaxIdleTimeout:                 time.Duration(opts.IdleTimeout),
		KeepAlivePeriod:                time.Duration(opts.KeepAlivePeriod),
		InitialStreamReceiveWindow:     opts.StreamReceiveWindow.Value(),
		MaxStreamReceiveWindow:         opts.StreamReceiveWindow.Value(),
		InitialConnectionReceiveWindow: opts.ConnectionReceiveWindow.Value(),
		MaxConnectionReceiveWindow:     opts.ConnectionReceiveWindow.Value(),
		MaxIncomingStreams:             int64(opts.MaxConcurrentStreams),
		InitialPacketSize:              uint16(opts.InitialPacketSize),
		DisablePathMTUDiscovery:        opts.DisablePathMTUDiscovery,
		EnableDatagrams:                true,
	})
	if err != nil {
		transport.Close()
		return nil, err
	}
	t := &http3Tunnel{transport: transport, conn: conn}
	// SETTINGS and ReadResponse do not take a context.
	stop := context.AfterFunc(ctx, t.close)
	stream, err := t.openStream(ctx)
	if !stop() {
		err = ctx.Err()
	}
	if err != nil {
		t.close()
		return nil, err
	}
	t.stream = stream
	go func() {
		// Drain control capsules and stop receiving datagrams when CONNECT ends.
		_, _ = io.Copy(io.Discard, stream)
		t.close()
	}()
	return t, nil
}

func (c *http3Tunnel) openStream(ctx context.Context) (*http3.RequestStream, error) {
	conn := c.conn
	transport := &http3.Transport{
		EnableDatagrams: true, DisableCompression: true,
		AdditionalSettings: map[uint64]uint64{settingH3Datagram00: 1},
	}
	client := transport.NewClientConn(conn)
	select {
	case <-client.ReceivedSettings():
	case <-conn.Context().Done():
		return nil, context.Cause(conn.Context())
	}
	settings := client.Settings()
	if !conn.ConnectionState().SupportsDatagrams.Remote || !settings.EnableDatagrams && settings.Other[settingH3Datagram00] != 1 {
		return nil, E.New("server did not enable HTTP/3 datagrams")
	}
	// quic-go demultiplexes datagrams only when the peer advertises RFC 9297.
	c.draftDatagrams = !settings.EnableDatagrams
	stream, err := client.OpenRequestStream(ctx)
	if err != nil {
		return nil, err
	}
	err = stream.SendRequestHeader(&http.Request{
		Method: http.MethodConnect, Proto: connectProtocol, Host: connectHost,
		URL:    &url.URL{Scheme: "https", Host: connectHost, Path: "/"},
		Header: http.Header{http3.CapsuleProtocolHeader: {"?1"}, "User-Agent": {""}},
	})
	if err != nil {
		return nil, err
	}
	resp, err := stream.ReadResponse()
	if err != nil {
		return nil, err
	}
	if resp.StatusCode/100 != 2 {
		return nil, E.New("HTTP/3 CONNECT status: ", resp.StatusCode)
	}
	return stream, nil
}

func (c *http3Tunnel) close() {
	c.once.Do(func() {
		c.conn.CloseWithError(0, "")
		c.transport.Close()
	})
}

func (c *http3Tunnel) readPacket(packet *buf.Buffer) error {
	receive := c.stream.ReceiveDatagram
	if c.draftDatagrams {
		receive = c.conn.ReceiveDatagram
	}
	for {
		data, err := receive(c.conn.Context())
		if err != nil {
			return err
		}
		if c.draftDatagrams {
			quarterID, n, err := quicvarint.Parse(data)
			if err != nil || quarterID != uint64(c.stream.StreamID()/4) {
				continue
			}
			data = data[n:]
		}
		contextID, n, err := quicvarint.Parse(data)
		if err != nil || contextID != 0 || n == len(data) || len(data)-n > packet.FreeLen() {
			continue
		}
		_, err = packet.Write(data[n:])
		return err
	}
}

func (c *http3Tunnel) writePacket(packet []byte) error {
	frame := buf.NewSize(1 + len(packet))
	defer frame.Release()
	frame.Extend(1)[0] = 0 // IP context ID
	copy(frame.Extend(len(packet)), packet)
	return c.stream.SendDatagram(frame.Bytes())
}
