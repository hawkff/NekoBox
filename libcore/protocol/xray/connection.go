package xray

import (
	"context"
	"io"
	"net"
	"syscall"

	sbuf "github.com/sagernet/sing/common/buf"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/xtls/xray-core/common/buf"
)

// Let Xray interrupt either half of the pipe, including a pending UDP read.
type linkEnd struct {
	buf.Reader
	buf.Writer
	io.Closer
}

type connection struct {
	net.Conn
	cancel context.CancelFunc
}

func (c *connection) Close() error {
	c.cancel()
	return c.Conn.Close()
}

// The single-session XUDP writer reserves its largest possible header in the
// payload buffer. Native multiplex writes its header in a separate buffer.
const singleXUDPPayload = buf.Size - 666

// Each dispatched Xray link has one fixed destination.
type packetConn struct {
	net.Conn
	destination M.Socksaddr
	maxRequest  int
	maxResponse int
}

func (c *packetConn) Write(p []byte) (int, error) {
	if len(p) == 0 || len(p) > c.maxRequest {
		return 0, syscall.EMSGSIZE
	}
	return c.Conn.Write(p)
}

func (c *packetConn) Read(p []byte) (int, error) {
	if len(p) >= c.maxResponse {
		return c.Conn.Read(p)
	}
	// Drain the datagram even when the caller supplied a short buffer.
	b := sbuf.Get(c.maxResponse)
	defer sbuf.Put(b)
	n, err := c.Conn.Read(b)
	return copy(p, b[:n]), err
}

// The VLESS length reader returns a single packet in several buffers above buf.Size.
type vlessPacketWriter struct{ io.Writer }

func (w vlessPacketWriter) WriteMultiBuffer(mb buf.MultiBuffer) error {
	defer buf.ReleaseMulti(mb)
	if mb.IsEmpty() {
		return nil
	}
	if len(mb) == 1 {
		_, err := w.Write(mb[0].Bytes())
		return err
	}
	packet := sbuf.Get(int(mb.Len()))
	defer sbuf.Put(packet)
	mb.Copy(packet)
	_, err := w.Write(packet)
	return err
}

func (c *client) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	conn, err := c.DialContext(ctx, N.NetworkUDP, destination)
	if err != nil {
		return nil, err
	}
	return conn.(*packetConn), nil
}

func (c *packetConn) RemoteAddr() net.Addr {
	if c.destination.IsIP() {
		return c.destination.UDPAddr()
	}
	return c.destination
}

func (c *packetConn) ReadFrom(p []byte) (int, net.Addr, error) {
	n, err := c.Read(p)
	return n, c.RemoteAddr(), err
}

func (c *packetConn) WriteTo(p []byte, addr net.Addr) (int, error) {
	if M.SocksaddrFromNet(addr).Unwrap() != c.destination.Unwrap() {
		return 0, net.ErrWriteToConnected
	}
	return c.Write(p)
}
