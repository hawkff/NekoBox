//go:build with_utls

package libcore

import (
	"context"
	"crypto/sha256"
	"crypto/tls"
	"errors"
	"fmt"
	"net"
	"net/http/httptest"
	"sync"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-vmess/vless"
	"github.com/sagernet/sing/common/bufio"
	"github.com/sagernet/sing/common/bufio/deadline"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

func TestVisionUDP443Policy(t *testing.T) {
	cert := httptest.NewTLSServer(nil)
	cert.Close()
	listener, err := tls.Listen("tcp4", "127.0.0.1:0", cert.TLS.Clone())
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	end, _ := ctx.Deadline()
	const id = "00000000-0000-4000-8000-000000000001"
	peer := vless.NewService[int](logger.NOP(), adapter.NewUpstreamContextHandler(nil,
		func(_ context.Context, conn N.PacketConn, _ adapter.InboundContext, _ N.CloseHandlerFunc) {
			_, _ = bufio.CopyPacket(conn, conn)
		}))
	peer.UpdateUsers([]int{0}, []string{id}, []string{vless.FlowVision})
	var workers sync.WaitGroup
	defer workers.Wait()
	defer listener.Close()
	defer cancel()
	for _, reject := range []bool{true, false} {
		flow := vless.FlowVision
		if !reject {
			flow += "-udp443"
		}
		instance, err := NewSingBoxInstance(fmt.Sprintf(`{
			"log":{"disabled":true},
			"outbounds":[{"type":"vless","tag":"vision","server":"127.0.0.1","server_port":%d,
			"uuid":%q,"flow":%q,"packet_encoding":"xudp","strict_vision":true,
			"tls":{"enabled":true,"server_name":"example.com","certificate_sha256":["%x"],
			"utls":{"enabled":true,"fingerprint":"chrome"}}}]}`,
			listener.Addr().(*net.TCPAddr).Port, id, flow, sha256.Sum256(cert.Certificate().Raw)), nil)
		if err != nil {
			t.Fatal(err)
		}
		defer instance.Close()
		if err := instance.Start(); err != nil {
			t.Fatal(err)
		}
		client := instance.Outbound().Default()
		quic := M.ParseSocksaddr("127.0.0.1:443")
		dst := quic
		if reject {
			if _, err := client.DialContext(ctx, "udp", quic); !errors.Is(err, errVisionUDP443) {
				t.Fatalf("connected UDP/443: %v", err)
			}
			if _, err := client.ListenPacket(ctx, quic); !errors.Is(err, errVisionUDP443) {
				t.Fatalf("packet UDP/443: %v", err)
			}
			dst.Port = 9
		}
		workers.Go(func() {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			defer conn.Close()
			conn.SetDeadline(end)
			_ = peer.NewConnection(ctx, conn, M.SocksaddrFromNet(conn.RemoteAddr()), nil)
		})
		conn, err := client.ListenPacket(ctx, dst)
		if err != nil {
			t.Fatal(err)
		}
		defer conn.Close()
		conn.SetDeadline(end)
		if !deadline.NeedAdditionalReadDeadline(conn) {
			t.Fatal("lost XUDP read deadline handling")
		}
		if reject {
			if _, err := conn.WriteTo([]byte("blocked"), quic.UDPAddr()); !errors.Is(err, errVisionUDP443) {
				t.Fatalf("retargeted UDP/443: %v", err)
			}
		}
		for i := range 12 {
			if _, err := conn.WriteTo([]byte{byte(i)}, dst.UDPAddr()); err != nil {
				t.Fatal(err)
			}
			var reply [64]byte
			if n, from, err := conn.ReadFrom(reply[:]); err != nil || n != 1 || reply[0] != byte(i) || M.SocksaddrFromNet(from).Unwrap() != dst {
				t.Fatalf("Vision echo %d on port %d: n=%d from=%v err=%v", i, dst.Port, n, from, err)
			}
		}
	}
}
