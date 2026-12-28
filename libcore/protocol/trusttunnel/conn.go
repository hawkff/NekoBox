// UDP framing adapted from throneproj/sing-box 2cfd02932e41, transport/trusttunnel.
// Copyright (C) 2022 by nekohasekai <contact-sagernet@sekai.icu>
// SPDX-License-Identifier: GPL-3.0-or-later
package trusttunnel

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/netip"
	"time"

	"github.com/sagernet/sing/common/buf"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

type streamConn struct {
	net.Conn // request pipe writer
	body     io.ReadCloser
	cancel   context.CancelFunc
	remote   M.Socksaddr
}

func (c *streamConn) Read(p []byte) (int, error) { return c.body.Read(p) }
func (c *streamConn) RemoteAddr() net.Addr       { return c.remote }

func (c *streamConn) Close() error {
	c.cancel()
	c.Conn.Close()
	return c.body.Close()
}

type tcpConn struct {
	N.ExtendedConn
	writer net.Conn
}

func (c *tcpConn) CloseWrite() error { return c.writer.Close() }

func (c *tcpConn) SetDeadline(t time.Time) error {
	return errors.Join(c.SetReadDeadline(t), c.SetWriteDeadline(t))
}

type udpConn struct{ N.NetPacketConn }

func (c *udpConn) SetDeadline(t time.Time) error {
	return errors.Join(c.SetReadDeadline(t), c.SetWriteDeadline(t))
}

// _udp2 length excludes itself; only client frames carry an app name.
const (
	serverHeader = 4 + 2*(16+2)
	clientHeader = serverHeader + 1
	maxPayload   = 65535 - 20 - 8
)

type packetConn struct{ net.Conn }

func (c *packetConn) WriteTo(p []byte, addr net.Addr) (int, error) {
	destination := M.SocksaddrFromNet(addr).Unwrap()
	if !destination.IsIP() || destination.Port == 0 {
		return 0, errors.New("TrustTunnel UDP requires an IP and port")
	}
	if len(p) > maxPayload {
		return 0, errors.New("TrustTunnel UDP payload too large")
	}
	packet := buf.NewSize(clientHeader + len(p))
	defer packet.Release()
	frame := packet.Extend(clientHeader + len(p))
	binary.BigEndian.PutUint32(frame, uint32(len(frame)-4))
	clear(frame[4:38]) // empty source, zero-padded IPv4 (not IPv4-mapped IPv6)
	ip := destination.Addr.AsSlice()
	copy(frame[38-len(ip):38], ip)
	binary.BigEndian.PutUint16(frame[38:], destination.Port)
	frame[40] = 0
	copy(frame[clientHeader:], p)
	// One pipe write keeps concurrent datagrams from interleaving.
	if n, err := c.Write(frame); err != nil {
		if n > 0 {
			c.Close()
		}
		return 0, err
	}
	return len(p), nil
}

func (c *packetConn) ReadFrom(p []byte) (int, net.Addr, error) {
	var header [serverHeader]byte
	if _, err := io.ReadFull(c, header[:]); err != nil {
		return 0, nil, err
	}
	length := binary.BigEndian.Uint32(header[:])
	if length < serverHeader-4 || length > serverHeader-4+maxPayload {
		c.Close()
		return 0, nil, errors.New("invalid TrustTunnel UDP frame length")
	}
	ip := netip.AddrFrom16([16]byte(header[4:20]))
	if [12]byte(header[4:16]) == [12]byte{} && ip != netip.IPv6Loopback() {
		ip = netip.AddrFrom4([4]byte(header[16:20]))
	}
	source := M.SocksaddrFrom(ip.Unmap(), binary.BigEndian.Uint16(header[20:22]))
	size := int(length) - (serverHeader - 4)
	n, err := io.ReadFull(c, p[:min(size, len(p))])
	if err == nil && n < size {
		_, err = io.CopyN(io.Discard, c, int64(size-n))
	}
	return n, source.UDPAddr(), err
}
