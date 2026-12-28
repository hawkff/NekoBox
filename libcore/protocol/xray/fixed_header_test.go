package xray

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"syscall"
	"testing"
	"testing/synctest"
	"time"

	M "github.com/sagernet/sing/common/metadata"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/infra/conf"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/finalmask/fragment"
	"github.com/xtls/xray-core/transport/internet/finalmask/header/custom"
	"github.com/xtls/xray-core/transport/internet/finalmask/salamander"
)

func TestFixedTCPHeaderCancellation(t *testing.T) {
	settings, err := nativeStreamSettings([]byte(`{"network":"tcp","finalmask":`+maskPeerTCPHeader+`}`), false)
	peerCheck(t, err)
	target := M.ParseSocksaddr("127.0.0.1:443")
	d := &nativePipeDialer{server: target}
	tr := &nativeTransport{ctx: t.Context(), server: target, dialer: d, settings: settings}
	defer tr.Close()
	ctx, cancel := context.WithTimeout(t.Context(), 50*time.Millisecond)
	defer cancel()
	if conn, err := tr.Dial(ctx, xnet.Destination{}); err == nil {
		conn.Close()
		t.Fatal("returned before the peer acknowledged the header")
	}
	if d.peer == nil {
		t.Fatal("dialer was not called")
	}
	defer d.peer.Close()
	d.peer.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := d.peer.Read(make([]byte, 12)); err != io.EOF {
		t.Fatalf("canceled handshake left a connection open: %v", err)
	}
}

// A repeatable source and sink for full-duplex QUIC packet reads and writes.
type headerPackets struct {
	net.PacketConn
	addr *net.UDPAddr
}

func (p headerPackets) LocalAddr() net.Addr { return p.addr }

func (p headerPackets) ReadFrom(b []byte) (int, net.Addr, error) {
	return copy(b, "downreply"), p.addr, nil
}

func (p headerPackets) WriteTo(b []byte, _ net.Addr) (int, error) {
	if !bytes.HasPrefix(b, []byte("up")) {
		return 0, errors.New("missing client header")
	}
	return len(b), nil
}

func headerFixture(t testing.TB) *custom.UDPConfig {
	var mask conf.FinalMask
	peerCheck(t, json.Unmarshal([]byte(maskPeerUDPHeader), &mask))
	cfg, err := mask.Udp[0].Build(false)
	peerCheck(t, err)
	return cfg.(*custom.UDPConfig)
}

func TestFixedUDPHeaderConcurrentIO(t *testing.T) {
	sink := headerPackets{addr: &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 443}}
	conn, err := (fixedUDPHeader{headerFixture(t)}).WrapPacketConnClient(t.Context(), sink, nil, nil)
	peerCheck(t, err)
	sent := make(chan error, 1)
	go func() {
		for range 100 {
			if _, err := conn.WriteTo([]byte("request"), sink.addr); err != nil {
				sent <- err
				return
			}
		}
		sent <- nil
	}()
	var b [64]byte
	for range 100 {
		n, addr, err := conn.ReadFrom(b[:])
		if err != nil || addr != sink.addr || string(b[:n]) != "reply" {
			t.Fatal("lost the reply or its peer")
		}
	}
	peerCheck(t, <-sent)
	if _, err := conn.WriteTo(make([]byte, internet.UDPSize), sink.addr); !errors.Is(err, syscall.EMSGSIZE) {
		t.Fatal("oversized datagram was not rejected")
	}
}

func BenchmarkFixedHeaderUDP(b *testing.B) {
	cfg := headerFixture(b)
	sink := headerPackets{addr: &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 443}}
	for name, mask := range map[string]internet.UDPMask{"upstream": cfg, "fixed": fixedUDPHeader{cfg}} {
		b.Run(name, func(b *testing.B) {
			conn, err := mask.WrapPacketConnClient(b.Context(), sink, nil, nil)
			peerCheck(b, err)
			packet := make([]byte, 1200)
			b.ReportAllocs()
			b.SetBytes(int64(len(packet)))
			for b.Loop() {
				if _, err := conn.WriteTo(packet, sink.addr); err != nil {
					b.Fatal(err)
				}
			}
		})
	}
}

type geckoSink struct {
	net.PacketConn
	short  bool
	sizes  []int
	closes int
}

func (s *geckoSink) Close() error { s.closes++; return nil }

func (s *geckoSink) WriteTo(p []byte, _ net.Addr) (int, error) {
	s.sizes = append(s.sizes, len(p))
	if s.short {
		return len(p) - 1, nil
	}
	return len(p), nil
}

func TestNativeGeckoDatagrams(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		owner, cancel := context.WithCancel(t.Context())
		defer cancel()
		sink := new(geckoSink)
		mask := nativeGecko{&salamander.GeckoConfig{Password: "example", MinPacketSize: 1200, MaxPacketSize: 1200}}
		conn, err := mask.WrapPacketConnClient(t.Context(), sink, nil, &internet.MaskDialer{OwnerCtx: owner})
		peerCheck(t, err)
		defer conn.Close()
		for _, header := range []byte{0x40, 0xc0} {
			sink.short, sink.sizes = false, nil
			payload := bytes.Repeat([]byte{header}, 1200)
			n, err := conn.WriteTo(payload, nil)
			if err != nil || n != len(payload) {
				t.Fatalf("payload write: %d, %v", n, err)
			}
			if header == 0x40 {
				if len(sink.sizes) != 1 || sink.sizes[0] <= n {
					t.Fatal("short header did not use a single masked packet")
				}
			} else {
				if len(sink.sizes) < 2 || len(sink.sizes) > 8 {
					t.Fatal("unexpected Gecko fragment count")
				}
				for _, size := range sink.sizes {
					if size != 1200 {
						t.Fatal("lost fixed packet size")
					}
				}
			}
			sink.short = true
			if n, err := conn.WriteTo(payload, nil); n != 0 || !errors.Is(err, io.ErrShortWrite) {
				t.Fatal("short UDP write reported success")
			}
		}
		if _, err := conn.WriteTo(make([]byte, internet.UDPSize+1), nil); !errors.Is(err, syscall.EMSGSIZE) {
			t.Fatal("oversized Gecko packet was not rejected")
		}
		cancel()
		synctest.Wait()
		if sink.closes != 1 {
			t.Fatal("owner cancellation did not close the mask")
		}
		peerCheck(t, conn.Close())
		if sink.closes != 1 {
			t.Fatal("closed the packet socket twice")
		}
	})
}

type fragmentSink struct {
	net.Conn
	writes int
}

func (s *fragmentSink) Write(p []byte) (int, error) {
	s.writes++
	return len(p), nil
}

func TestNativeFragmentWriteBudget(t *testing.T) {
	for _, tc := range []struct {
		settings          string
		tooLarge, allowed []byte
	}{
		{`{"length":1,"packets":"1-1"}`, make([]byte, 4097), []byte("ok")},
		{`{"lengths":[2,1],"delays":[0,1000],"packets":"tlshello"}`,
			append([]byte{22, 3, 3, 0, 8}, make([]byte, 8)...), append([]byte{22, 3, 3, 0, 2}, make([]byte, 32)...)},
	} {
		var f conf.FragmentMask
		peerCheck(t, json.Unmarshal([]byte(tc.settings), &f))
		built, err := f.Build()
		peerCheck(t, err)
		mask, err := boundedFragmentMask(built.(*fragment.Config))
		peerCheck(t, err)
		sink := new(fragmentSink)
		conn, err := mask.WrapConnClient(t.Context(), sink, nil, nil)
		peerCheck(t, err)
		if n, err := conn.Write(tc.tooLarge); n != 0 || !errors.Is(err, syscall.EMSGSIZE) || sink.writes != 0 {
			t.Fatal("over-budget fragmentation must fail before any write")
		}
		if n, err := conn.Write(tc.allowed); n != len(tc.allowed) || err != nil || sink.writes != 2 {
			t.Fatal("failed to fragment in-budget write after rejection")
		}
		if n, err := conn.Write(tc.tooLarge); n != len(tc.tooLarge) || err != nil || sink.writes != 3 {
			t.Fatal("applied budget to unfragmented write")
		}
	}
}
