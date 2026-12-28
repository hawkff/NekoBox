package xray

import (
	"context"
	"errors"
	"io"
	"net"
	"os"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/json/badoption"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"

	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/transport/internet"
)

const nativeSplitSockets = `{"network":"xhttp","security":"tls","xhttpSettings":{"mode":"packet-up","downloadSettings":{"address":"download.invalid","port":8443,"network":"xhttp","security":"tls","tlsSettings":{"alpn":["h3"]}}}}`

type socketDetourManager struct {
	adapter.OutboundManager
	out adapter.Outbound
}

func (m socketDetourManager) Outbound(tag string) (adapter.Outbound, bool) {
	return m.out, tag == "chain"
}

type socketDetour struct {
	adapter.Outbound
	dials  []xnet.Destination
	peers  []net.Conn
	cancel context.CancelFunc
}

func (d *socketDetour) DialContext(_ context.Context, network string, server M.Socksaddr) (net.Conn, error) {
	dest := xnet.TCPDestination(xnet.ParseAddress(server.AddrString()), xnet.Port(server.Port))
	if network == N.NetworkUDP {
		dest.Network = xnet.Network_UDP
	} else if network != N.NetworkTCP {
		return nil, N.ErrUnknownNetwork
	}
	local, peer := net.Pipe()
	d.dials = append(d.dials, dest)
	d.peers = append(d.peers, peer)
	if d.cancel != nil {
		d.cancel()
	}
	return local, nil
}

func TestNativeSplitSocketCapabilities(t *testing.T) {
	d := new(socketDetour)
	ctx, cancel := context.WithCancel(service.ContextWith[adapter.OutboundManager](t.Context(), socketDetourManager{out: d}))
	defer cancel()
	server := option.ServerOptions{Server: "192.0.2.1", ServerPort: 443}
	transport, err := newNativeTransport(ctx, server, option.DialerOptions{Detour: "chain"}, []byte(nativeSplitSockets), false)
	if err != nil {
		t.Fatal(err)
	}
	tr := transport.(*nativeTransport)
	defer tr.Close()
	pool, err := tr.currentPool()
	if err != nil {
		t.Fatal(err)
	}
	if pool.key == pool.downloadKey || tr.settings.SocketSettings != nil || tr.settings.DownloadSettings.SocketSettings != nil || tr.settings.DownloadSettings.OwnerCtx != nil {
		t.Fatal("socket capabilities must not be shared with another leg or the profile")
	}
	up := xnet.TCPDestination(xnet.ParseAddress(server.Server), 443)
	down := xnet.UDPDestination(xnet.ParseAddress("download.invalid"), 8443)
	type leg struct {
		key  *internet.SocketConfig
		dest xnet.Destination
	}
	for _, bad := range []leg{
		{pool.key, xnet.UDPDestination(up.Address, up.Port)},
		{pool.downloadKey, xnet.TCPDestination(down.Address, down.Port)},
		{pool.key, xnet.TCPDestination(down.Address, down.Port)},
		{pool.downloadKey, xnet.UDPDestination(up.Address, up.Port)},
		{pool.downloadKey, xnet.UDPDestination(down.Address, 443)},
		{nil, down},
	} {
		if _, err := internet.DialSystem(ctx, bad.dest, bad.key); err == nil {
			t.Fatal("accepted an unbound destination or network")
		}
	}
	if len(d.dials) != 0 {
		t.Fatal("invalid capability reached the detour")
	}
	for _, leg := range []leg{{pool.key, up}, {pool.downloadKey, down}} {
		conn, err := internet.DialSystem(ctx, leg.dest, leg.key)
		if err != nil {
			t.Fatal(err)
		}
		defer conn.Close()
	}
	if len(d.dials) != 2 || d.dials[0] != up || d.dials[1] != down {
		t.Fatal("the detour did not receive both configured endpoints")
	}
	tr.InterfaceUpdated(ctx)
	for _, peer := range d.peers {
		defer peer.Close()
		peer.SetReadDeadline(time.Now().Add(time.Second))
		if _, err := peer.Read(make([]byte, 1)); err != io.EOF {
			t.Fatalf("socket survived reset: %v", err)
		}
	}
	for _, key := range []*internet.SocketConfig{pool.key, pool.downloadKey} {
		if _, bound := protectedSockets.Load(key); bound {
			t.Fatal("stale socket capability")
		}
	}
	next, err := tr.currentPool()
	if err != nil || next.key == pool.key || next.downloadKey == pool.downloadKey {
		t.Fatal("did not rotate both capabilities")
	}
	cancel()
	deadline := time.Now().Add(time.Second)
	for _, key := range []*internet.SocketConfig{next.key, next.downloadKey} {
		for {
			if _, bound := protectedSockets.Load(key); !bound {
				break
			}
			if time.Now().After(deadline) {
				t.Fatal("owner cancellation retained socket capability")
			}
			time.Sleep(time.Millisecond)
		}
	}
}

func TestNativeXHTTPRealityHandshakeTimeout(t *testing.T) {
	const reality = `"network":"xhttp","security":"reality","realitySettings":{"serverName":"cdn.example","fingerprint":"chrome","publicKey":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"}`
	for _, tc := range []struct{ name, raw, target string }{
		{"primary", `{` + reality + `,"xhttpSettings":{"mode":"stream-one"}}`, "up.invalid:443"},
		{"download", `{"network":"xhttp","security":"tls","xhttpSettings":{"mode":"packet-up","downloadSettings":{"address":"down.invalid","port":8443,` + reality + `}}}`, "down.invalid:8443"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				settings, err := nativeStreamSettings([]byte(tc.raw), false)
				if err != nil {
					t.Fatal(err)
				}
				d := &nativePipeDialer{server: M.ParseSocksaddr(tc.target)}
				tr := &nativeTransport{ctx: t.Context(), server: M.ParseSocksaddr("up.invalid:443"), settings: settings, dialer: d, downloadDialer: d}
				defer tr.Close()
				ctx, cancel := context.WithCancel(t.Context())
				defer cancel()
				returned := make(chan error, 1)
				go func() { _, err := tr.Dial(ctx, xnet.Destination{}); returned <- err }()
				synctest.Wait()
				if d.peer == nil {
					t.Fatal("REALITY did not dial the configured leg")
				}
				defer d.peer.Close()
				buf := make([]byte, 16<<10)
				d.peer.SetReadDeadline(time.Now().Add(time.Second))
				if n, err := d.peer.Read(buf); err != nil || n == 0 || buf[0] != 0x16 {
					t.Fatalf("expected ClientHello before cancellation: %v", err)
				}
				cancel()
				select {
				case err := <-returned:
					if !errors.Is(err, context.Canceled) {
						t.Fatalf("caller cancellation: %v", err)
					}
				case <-time.After(time.Second):
					t.Fatal("caller waited for the detached handshake")
				}
				// REALITY uses Xray's 30-second tls.UConn.HandshakeContext even
				// when XHTTP detaches the request. The pool must remain live.
				d.peer.SetReadDeadline(time.Now().Add(31 * time.Second))
				if _, err := io.Copy(io.Discard, d.peer); err != nil {
					t.Fatalf("silent REALITY socket survived its handshake timeout: %v", err)
				}
				if tr.pool.owner.Err() != nil {
					t.Fatal("handshake timeout canceled the shared pool")
				}
			})
		})
	}
}

func TestNativeCanceledUDPDialClosesLateSocket(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	d := &socketDetour{cancel: cancel}
	pool := &nativePool{owner: t.Context()}
	if conn, err := pool.dialSocket(ctx, d, N.NetworkUDP, M.ParseSocksaddr("192.0.2.1:443")); err == nil || conn != nil {
		t.Fatal("accepted a socket after cancellation")
	}
	peer := d.peers[0]
	defer peer.Close()
	peer.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := peer.Read(make([]byte, 1)); err != io.EOF {
		t.Fatalf("late socket not closed: %v", err)
	}
}

type socketPeerConn struct {
	net.Conn
	peer net.Addr
}

func (c socketPeerConn) RemoteAddr() net.Addr { return c.peer }

func TestNativeConnectedUDPPacketConn(t *testing.T) {
	server := M.ParseSocksaddrHostPort("never-resolve.invalid", 443)
	for _, want := range []net.Addr{server, M.ParseSocksaddr("[2001:db8::1]:443").UDPAddr()} {
		t.Run(want.Network(), func(t *testing.T) {
			local, peer := net.Pipe()
			defer peer.Close()
			raw := connectedNativeUDP(socketPeerConn{local, want}, server)
			packet, addr := internet.PacketConnFromConn(raw)
			defer packet.Close()
			if addr.String() != want.String() || addr.Network() != want.Network() || packet.LocalAddr() != local.LocalAddr() {
				t.Fatal("lost connected socket identity")
			}
			packet.SetWriteDeadline(time.Now().Add(time.Second))
			if _, err := packet.WriteTo([]byte("x"), &net.UDPAddr{IP: net.IPv4(192, 0, 2, 1), Port: 443}); !errors.Is(err, net.ErrWriteToConnected) {
				t.Fatalf("accepted a different QUIC peer: %v", err)
			}
			packet.SetReadDeadline(time.Now())
			buf := make([]byte, 3)
			if _, _, err := packet.ReadFrom(buf); !errors.Is(err, os.ErrDeadlineExceeded) {
				t.Fatalf("read deadline: %v", err)
			}
			packet.SetDeadline(time.Now().Add(time.Second))
			go func() { io.Copy(peer, peer) }()
			if _, err := packet.WriteTo([]byte("udp"), addr); err != nil {
				t.Fatal(err)
			}
			n, from, err := packet.ReadFrom(buf)
			if err != nil || from != addr || string(buf[:n]) != "udp" {
				t.Fatalf("unexpected datagram: %v, %v", from, err)
			}
		})
	}
}

func TestNativeSocketRejectsBindingOverrides(t *testing.T) {
	server := option.ServerOptions{Server: "192.0.2.1", ServerPort: 443}
	for _, opts := range []option.AbstractDialerOptions{
		{BindInterface: "wlan0"}, {Inet4BindAddress: new(badoption.Addr)}, {Inet6BindAddress: new(badoption.Addr)},
		{NetNs: "private"}, {ProtectPath: "private"}, {RoutingMark: 1}, {BindAddressNoPort: true},
		{UDPBindPort: 42}, {NetworkStrategy: new(option.NetworkStrategy)},
	} {
		_, err := newNativeTransport(t.Context(), server, option.DialerOptions{AbstractDialerOptions: opts}, []byte(nativeSplitSockets), false)
		if err == nil || !strings.Contains(err.Error(), "cannot override") || strings.Contains(err.Error(), "private") {
			t.Fatalf("expected sanitized socket protection error, got %v", err)
		}
	}
}

func TestXDriveSocketRemainsTCPOnly(t *testing.T) {
	d := new(blockedXDriveDialer)
	server := M.ParseSocksaddr("192.0.2.1:443")
	tr := newXDriveTransport(t.Context(), nil, server, d)
	defer tr.Close()
	dest := xnet.UDPDestination(xnet.ParseAddress(server.AddrString()), 443)
	if _, err := internet.DialSystem(t.Context(), dest, tr.settings.SocketSettings); err == nil || d.called.Load() {
		t.Fatal("XDRIVE received UDP capability")
	}
}
