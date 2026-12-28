package xray

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"

	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/protocol/tls/cert"
	"github.com/xtls/xray-core/infra/conf"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/grpc"
	"github.com/xtls/xray-core/transport/internet/httpupgrade"
	"github.com/xtls/xray-core/transport/internet/raw"
	"github.com/xtls/xray-core/transport/internet/splithttp"
	"github.com/xtls/xray-core/transport/internet/stat"
	xtls "github.com/xtls/xray-core/transport/internet/tls"
	"github.com/xtls/xray-core/transport/internet/websocket"
)

// Only the protected dialer knows how to reach the peer. Never resolve the profile name.
type maskPeerDialer struct {
	N.Dialer
	peer     net.Addr
	target   M.Socksaddr
	called   atomic.Bool
	rejected atomic.Bool
}

func (d *maskPeerDialer) DialContext(ctx context.Context, network string, server M.Socksaddr) (net.Conn, error) {
	if network != d.peer.Network() || server != d.target || !M.SocksaddrFromNet(d.peer).Addr.IsLoopback() {
		d.rejected.Store(true)
		return nil, errors.New("unexpected mask peer destination")
	}
	d.called.Store(true)
	return new(net.Dialer).DialContext(ctx, network, d.peer.String())
}

func maskPeerClient(t *testing.T, ctx context.Context, peer net.Addr, settings *internet.MemoryStreamConfig) *nativeTransport {
	t.Helper()
	d := &maskPeerDialer{peer: peer, target: M.ParseSocksaddrHostPort("mask.invalid", M.SocksaddrFromNet(peer).Port)}
	tr := &nativeTransport{ctx: ctx, server: d.target, dialer: d, settings: settings}
	t.Cleanup(func() {
		tr.Close()
		if !d.called.Load() || d.rejected.Load() {
			t.Error("mask did not use only the protected profile destination")
		}
	})
	return tr
}

func maskPeerListen(t *testing.T, ctx context.Context, listen internet.ListenFunc, settings *internet.MemoryStreamConfig, udp bool) net.Addr {
	t.Helper()
	echo := func(_ context.Context, conn stat.Connection) {
		go func() {
			defer conn.Close()
			io.Copy(conn, conn)
		}()
	}
	if !udp {
		port := listenXrayPeerTCP(t, ctx, listen, settings, echo)
		return &net.TCPAddr{IP: xnet.LocalHostIP.IP(), Port: int(port)}
	}
	listener, err := listen(ctx, xnet.LocalHostIP, 0, settings, echo)
	peerCheck(t, err)
	t.Cleanup(func() { listener.Close() })
	return listener.Addr()
}

const (
	maskPeerTCPHeader  = `{"tcp":[{"type":"header-custom","settings":{"clients":[[{"type":"str","packet":"hello"}]],"servers":[[{"type":"str","packet":"welcome"}]]}}]}`
	maskPeerFragment   = `{"tcp":[{"type":"fragment","settings":{"packets":"1-1","length":2,"delay":0}}]}`
	maskPeerUDPHeader  = `{"udp":[{"type":"header-custom","settings":{"mode":"prefix","client":[{"type":"str","packet":"up"}],"server":[{"type":"str","packet":"down"}]}}]}`
	maskPeerSalamander = `{"udp":[{"type":"salamander","settings":{"password":"mask-peer"}}]}`
	maskPeerGecko      = `{"udp":[{"type":"salamander","settings":{"password":"mask-peer","packetSize":"512-1200"}}]}`
	maskPeerTCPBinary  = `{"tcp":[{"type":"header-custom","settings":{"clients":[[{"type":"hex","packet":"00ff1234"}]],"servers":[[{"type":"base64","packet":"ADP/AA=="}]]}}]}`
	maskPeerUDPBinary  = `{"udp":[{"type":"header-custom","settings":{"client":[{"type":"base64","packet":"AP8SNA=="}],"server":[{"type":"hex","packet":"0033ff00"}]}}]}`
)

func TestNativeFinalMaskPeer(t *testing.T) {
	const xhttp = `"network":"xhttp","xhttpSettings":{"path":"/mask","mode":"stream-one"}`
	for _, tc := range []struct {
		name, stream, mask, alpn string
		listen                   internet.ListenFunc
	}{
		{"raw/header-custom", `"network":"raw","rawSettings":{}`, maskPeerTCPHeader, "", raw.ListenTCP},
		{"raw/fragment", `"network":"raw","rawSettings":{}`, maskPeerFragment, "", raw.ListenTCP},
		{"ws/header-custom", `"network":"ws","wsSettings":{"path":"/mask"}`, maskPeerTCPHeader, "", websocket.ListenWS},
		{"httpupgrade/header-custom", `"network":"httpupgrade","httpupgradeSettings":{"path":"/mask"}`, maskPeerTCPHeader, "", httpupgrade.ListenHTTPUpgrade},
		{"grpc/header-custom", `"network":"grpc","grpcSettings":{"serviceName":"mask"}`, maskPeerTCPHeader, "h2", grpc.Listen},
		{"xhttp/header-custom", `"network":"xhttp","xhttpSettings":{"path":"/mask","mode":"packet-up"}`, maskPeerTCPHeader, "", splithttp.ListenXH},
		{"h3/header-custom", xhttp, maskPeerUDPHeader, "h3", splithttp.ListenXH},
		{"h3/salamander", xhttp, maskPeerSalamander, "h3", splithttp.ListenXH},
		{"h3/gecko", xhttp, maskPeerGecko, "h3", splithttp.ListenXH},
		{"h3/binary-header", xhttp, maskPeerUDPBinary, "h3", splithttp.ListenXH},
		{"raw/binary-header", `"network":"raw","rawSettings":{}`, maskPeerTCPBinary, "", raw.ListenTCP},
	} {
		t.Run(tc.name, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
			defer cancel()
			// Build the server independently with Xray's own JSON loader.
			profile := `{` + tc.stream + `,"finalMask":` + tc.mask
			var config conf.StreamConfig
			peerCheck(t, json.Unmarshal([]byte(profile+`}`), &config))
			built, err := config.Build()
			peerCheck(t, err)
			server, err := internet.ToMemoryStreamConfig(built)
			peerCheck(t, err)
			if tc.alpn != "" {
				certificate, pin := cert.MustGenerate(nil, cert.DNSNames("mask.invalid"))
				server.SecurityType = "tls"
				entry := xtls.ParseCertificate(certificate)
				entry.OneTimeLoading = true
				server.SecuritySettings = &xtls.Config{Certificate: []*xtls.Certificate{entry}, NextProtocol: []string{tc.alpn}}
				profile += fmt.Sprintf(`,"security":"tls","tlsSettings":{"serverName":"mask.invalid","alpn":[%q],"pinnedPeerCertSha256":"%x"}`, tc.alpn, pin)
			}
			client, err := nativeStreamSettings([]byte(profile+`}`), false)
			peerCheck(t, err)
			if !server.HasMasks() || !client.HasMasks() {
				t.Fatal("missing final mask")
			}
			udp := tc.alpn == "h3"
			addr := maskPeerListen(t, ctx, tc.listen, server, udp)
			tr := maskPeerClient(t, ctx, addr, client)
			conn, err := tr.Dial(ctx, xnet.Destination{})
			peerCheck(t, err)
			defer conn.Close()
			defer context.AfterFunc(ctx, func() { conn.Close() })()
			for _, payload := range [][]byte{[]byte("first"), bytes.Repeat([]byte{0, 0xff, 1}, 2048)} {
				_, err := conn.Write(payload)
				peerCheck(t, err)
				reply := make([]byte, len(payload))
				_, err = io.ReadFull(conn, reply)
				peerCheck(t, err)
				if !bytes.Equal(reply, payload) {
					t.Fatal("masked stream echo mismatch")
				}
			}
			blocked := new(blockedXDriveDialer)
			other := &nativeTransport{ctx: ctx, server: tr.server, dialer: blocked, settings: client}
			defer other.Close()
			if c, err := other.Dial(ctx, xnet.Destination{}); err == nil {
				c.Close()
				t.Fatal("masked stream bypassed blocked profile dialer")
			} else if !blocked.called.Load() || strings.Contains(err.Error(), "test-secret") {
				t.Fatal("masked dial was not isolated or leaked the dialer error")
			}
			if udp {
				maskPeerPackets(t, ctx, server.FinalMask, client)
			}
		})
	}
}

// Check the UDP carrier directly: an HTTP/3 stream doesn't expose datagram boundaries.
func maskPeerPackets(t *testing.T, ctx context.Context, server internet.FinalMask, client *internet.MemoryStreamConfig) {
	t.Helper()
	peer, err := server.ListenUDP(ctx, &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	peerCheck(t, err)
	defer peer.Close()
	tr := maskPeerClient(t, ctx, peer.LocalAddr(), client)
	pool, err := tr.currentPool()
	peerCheck(t, err)
	mask := client.FinalMask
	mask.SocketSettings = pool.key
	dest := xnet.UDPDestination(xnet.DomainAddress(tr.server.Fqdn), xnet.Port(tr.server.Port))
	conn, err := mask.DialUDP(ctx, dest)
	peerCheck(t, err)
	defer conn.Close()
	deadline, _ := ctx.Deadline()
	peerCheck(t, peer.SetDeadline(deadline))
	peerCheck(t, conn.SetDeadline(deadline))
	var buf [2048]byte
	for _, packet := range [][]byte{{1}, bytes.Repeat([]byte{2, 0, 0xff}, 480), bytes.Repeat([]byte{0xc0, 0, 1}, 400), {3, 4}} {
		written, err := conn.Write(packet)
		peerCheck(t, err)
		if written != len(packet) {
			t.Fatalf("reported %d bytes for %d-byte datagram", written, len(packet))
		}
		n, from, err := peer.ReadFrom(buf[:])
		peerCheck(t, err)
		if !bytes.Equal(buf[:n], packet) {
			t.Fatalf("upload packet: got %d bytes, want %d", n, len(packet))
		}
		_, err = peer.WriteTo(buf[:n], from)
		peerCheck(t, err)
		n, err = conn.Read(buf[:])
		peerCheck(t, err)
		if !bytes.Equal(buf[:n], packet) {
			t.Fatalf("download packet: got %d bytes, want %d", n, len(packet))
		}
	}
	packets, _ := internet.PacketConnFromConn(conn)
	if _, err := packets.WriteTo([]byte{1}, &net.UDPAddr{IP: xnet.LocalHostIP.IP(), Port: 1}); !errors.Is(err, net.ErrWriteToConnected) {
		t.Fatalf("masked UDP write to another peer: %v", err)
	}
	for _, bad := range []xnet.Destination{xnet.TCPDestination(dest.Address, dest.Port), xnet.UDPDestination(dest.Address, 1), xnet.UDPDestination(xnet.DomainAddress("other.invalid"), dest.Port)} {
		if c, err := internet.DialSystem(ctx, bad, pool.key); err == nil {
			c.Close()
			t.Fatal("masked UDP capability allowed a different destination or network")
		}
	}
	tr.InterfaceUpdated(ctx)
	if c, err := internet.DialSystem(ctx, dest, pool.key); err == nil {
		c.Close()
		t.Fatal("masked UDP capability survived interface change")
	}
}
