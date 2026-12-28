package xray

import (
	"bytes"
	"context"
	"encoding/binary"
	"io"
	"net"
	"sync"
	"syscall"

	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing/common/buf"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/finalmask/fragment"
	"github.com/xtls/xray-core/transport/internet/finalmask/header/custom"
	"github.com/xtls/xray-core/transport/internet/finalmask/salamander"
)

// Keep upstream wire settings, adapting the client masks before the pool binds its socket.
func nativeMemoryStream(config *internet.StreamConfig) (*internet.MemoryStreamConfig, error) {
	settings, err := internet.ToMemoryStreamConfig(config)
	if err != nil {
		return nil, err
	}
	if len(config.Udpmasks) == 1 {
		m, err := config.Udpmasks[0].GetInstance()
		if err != nil {
			return nil, err
		}
		switch m := m.(type) {
		case *custom.UDPConfig:
			// Don't share mutable capture state between QUIC readers and writers.
			settings.FinalMask = internet.NewFinalMask(nil, []internet.UDPMask{fixedUDPHeader{m}}, nil)
		case *salamander.GeckoConfig:
			settings.FinalMask = internet.NewFinalMask(nil, []internet.UDPMask{nativeGecko{m}}, nil)
		}
	} else if len(config.Tcpmasks) == 1 {
		m, err := config.Tcpmasks[0].GetInstance()
		if err != nil {
			return nil, err
		}
		switch m := m.(type) {
		case *custom.TCPConfig:
			settings.FinalMask = internet.NewFinalMask([]internet.TCPMask{eagerTCPHeader{m}}, nil, nil)
		case *fragment.Config:
			mask, err := boundedFragmentMask(m)
			if err != nil {
				return nil, err
			}
			settings.FinalMask = internet.NewFinalMask([]internet.TCPMask{mask}, nil, nil)
		}
	}
	return settings, nil
}

type eagerTCPHeader struct{ *custom.TCPConfig }

func (h eagerTCPHeader) WrapConnClient(ctx context.Context, conn net.Conn, dest *xnet.Destination, d *internet.MaskDialer) (net.Conn, error) {
	// Xray's reader waits for the first Write, even on Close. Complete the
	// exchange before handing a stream to a transport that can read first.
	wrapped, err := h.TCPConfig.WrapConnClient(ctx, conn, dest, d)
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithTimeout(ctx, C.TCPTimeout)
	defer cancel()
	stop := context.AfterFunc(ctx, func() { conn.Close() })
	_, err = wrapped.Write(nil)
	if !stop() {
		return nil, ctx.Err()
	}
	if err != nil {
		return nil, err
	}
	return conn, nil
}

type fixedUDPHeader struct{ *custom.UDPConfig }

func (h fixedUDPHeader) WrapPacketConnClient(_ context.Context, conn net.PacketConn, _ *xnet.Destination, _ *internet.MaskDialer) (net.PacketConn, error) {
	return &prefixedDatagrams{conn, h.Client[0].Packet, h.Server[0].Packet}, nil
}

type prefixedDatagrams struct {
	net.PacketConn
	send, receive []byte
}

func (c *prefixedDatagrams) ReadFrom(p []byte) (int, net.Addr, error) {
	b := buf.Get(internet.UDPSize)
	defer buf.Put(b)
	for {
		n, addr, err := c.PacketConn.ReadFrom(b)
		if err != nil {
			return 0, addr, err
		}
		if data, ok := bytes.CutPrefix(b[:n], c.receive); ok {
			return copy(p, data), addr, nil
		}
	}
}

func (c *prefixedDatagrams) WriteTo(p []byte, addr net.Addr) (int, error) {
	size := len(c.send) + len(p)
	if size > internet.UDPSize {
		return 0, syscall.EMSGSIZE
	}
	b := buf.Get(size)
	defer buf.Put(b)
	copy(b, c.send)
	copy(b[len(c.send):], p)
	n, err := c.PacketConn.WriteTo(b, addr)
	if err != nil {
		return 0, err
	}
	if n != size {
		return 0, io.ErrShortWrite
	}
	return len(p), nil
}

type nativeGecko struct{ *salamander.GeckoConfig }

func (g nativeGecko) WrapPacketConnClient(ctx context.Context, conn net.PacketConn, dest *xnet.Destination, d *internet.MaskDialer) (net.PacketConn, error) {
	wrapped, err := g.GeckoConfig.WrapPacketConnClient(ctx, completeDatagrams{conn}, dest, d)
	if err != nil {
		return nil, err
	}
	// Closing only the underlying socket leaves Gecko's reassembly ticker running.
	closeConn := sync.OnceValue(wrapped.Close)
	result := &geckoDatagrams{wrapped, closeConn}
	if owner := d.Owner(); owner != nil {
		stop := context.AfterFunc(owner, func() { closeConn() })
		result.close = func() error { stop(); return closeConn() }
	}
	return result, nil
}

// Gecko checks errors but not byte counts for individual fragments.
type completeDatagrams struct{ net.PacketConn }

func (c completeDatagrams) WriteTo(p []byte, addr net.Addr) (int, error) {
	if len(p) > internet.UDPSize {
		return 0, syscall.EMSGSIZE
	}
	n, err := c.PacketConn.WriteTo(p, addr)
	if err == nil && n != len(p) {
		return 0, io.ErrShortWrite
	}
	return n, err
}

type geckoDatagrams struct {
	net.PacketConn
	close func() error
}

func (c *geckoDatagrams) Close() error { return c.close() }

func (c *geckoDatagrams) WriteTo(p []byte, addr net.Addr) (int, error) {
	if len(p) > internet.UDPSize {
		return 0, syscall.EMSGSIZE
	}
	// Upstream counts wire bytes for short headers and payload bytes for long ones.
	if _, err := c.PacketConn.WriteTo(p, addr); err != nil {
		return 0, err
	}
	return len(p), nil
}

const (
	maxFragmentSplits  = 4096
	maxFragmentDelayMS = 5000
)

type boundedFragment struct {
	*fragment.Config
	maxPayload int
}

// Xray repeats the last length and delay, and sleeps even after the last segment.
// A zero maxSplit is unlimited; precompute the largest safe write for that case.
func boundedFragmentMask(f *fragment.Config) (boundedFragment, error) {
	mask := boundedFragment{Config: f}
	var delay int64
	for i := range maxFragmentSplits {
		if f.MaxSplitMax != 0 && int64(i) == f.MaxSplitMax {
			break
		}
		delay += f.DelaysMax[min(i, len(f.DelaysMax)-1)]
		if delay > maxFragmentDelayMS {
			if f.MaxSplitMax != 0 {
				return boundedFragment{}, errNativeStream
			}
			break
		}
		mask.maxPayload += int(f.LengthsMin[min(i, len(f.LengthsMin)-1)])
	}
	return mask, nil
}

func (m boundedFragment) WrapConnClient(ctx context.Context, conn net.Conn, dest *xnet.Destination, d *internet.MaskDialer) (net.Conn, error) {
	wrapped, err := m.Config.WrapConnClient(ctx, conn, dest, d)
	if err != nil {
		return nil, err
	}
	return &fragmentWriter{Conn: wrapped, mask: m}, nil
}

type fragmentWriter struct {
	net.Conn
	mask   boundedFragment
	mu     sync.Mutex
	writes int64
}

func (c *fragmentWriter) RawConn() net.Conn { return c.Conn }
func (c *fragmentWriter) Splice() bool      { return true }

func (m boundedFragment) overBudget(p []byte, write int64) bool {
	if m.MaxSplitMax != 0 || len(p) <= m.maxPayload {
		return false
	}
	if m.PacketsFrom == 0 && m.PacketsTo == 1 {
		// Xray fragments only the first complete handshake record, not trailing data.
		if write != 1 || len(p) <= 5 || p[0] != 22 {
			return false
		}
		size := int(binary.BigEndian.Uint16(p[3:5]))
		return size <= len(p)-5 && size > m.maxPayload
	}
	return m.PacketsFrom == 0 || write >= m.PacketsFrom && write <= m.PacketsTo
}

func (c *fragmentWriter) Write(p []byte) (int, error) {
	// Keep the preflight and Xray's write counter in lockstep across concurrent writes.
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.mask.overBudget(p, c.writes+1) {
		return 0, syscall.EMSGSIZE
	}
	c.writes++
	return c.Conn.Write(p)
}
