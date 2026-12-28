package xray

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"io"
	"net"
	"net/http/httptest"
	"sync"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/transport/trojan"
	"github.com/sagernet/sing-vmess"
	"github.com/sagernet/sing-vmess/vless"
	"github.com/sagernet/sing/common/buf"
	"github.com/sagernet/sing/common/bufio"
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

func TestOutboundInterop(t *testing.T) {
	for _, protocol := range []string{"vless", "vmess", "trojan", "vless-mux-skip", "vmess-xudp"} {
		t.Run(protocol, func(t *testing.T) { testOutboundInterop(t, protocol) })
	}
}

func testOutboundInterop(t *testing.T, protocol string) {
	check := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	var servers sync.WaitGroup
	defer servers.Wait()
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	check(err)
	defer listener.Close()
	server := option.ServerOptions{Server: "127.0.0.1", ServerPort: M.SocksaddrFromNet(listener.Addr()).Port}
	// Outside ports 53 and 443, Xray uses XUDP for VLESS and VMess.
	destination := M.ParseSocksaddr("127.0.0.1:7")
	if protocol == "vmess-xudp" {
		destination.Port = 443
	}
	lengthFramed := M.ParseSocksaddr("127.0.0.1:53")
	if protocol == "vless-mux-skip" {
		lengthFramed.Port = 443
	}
	large := bytes.Repeat([]byte{0x5a}, 9000)
	handler := adapter.NewUpstreamContextHandler(
		func(_ context.Context, conn net.Conn, metadata adapter.InboundContext, _ N.CloseHandlerFunc) {
			if metadata.Destination == destination {
				_, _ = io.Copy(conn, conn)
			}
		},
		func(_ context.Context, conn N.PacketConn, metadata adapter.InboundContext, _ N.CloseHandlerFunc) {
			if metadata.Destination == destination {
				_, _ = bufio.CopyPacket(conn, conn)
			} else if metadata.Destination == lengthFramed {
				packet := buf.NewPacket()
				defer packet.Release()
				if _, err := conn.ReadPacket(packet); err == nil {
					reply := buf.NewSize(len(large) + 2)
					reply.Resize(2, 0)
					reply.Write(large)
					_ = conn.WritePacket(reply, lengthFramed)
				}
			}
		},
	)
	const uuid = "profile-with-a-custom-id-longer-than-thirty-bytes"
	logger := log.NewNOPFactory().Logger()
	var serve func(context.Context, net.Conn, M.Socksaddr, N.CloseHandlerFunc) error
	var outbound adapter.Outbound
	switch protocol {
	case "vless", "vision", "vless-mux-skip":
		opts := option.VLESSOutboundOptions{ServerOptions: server, UUID: uuid}
		if protocol == "vision" {
			cert := httptest.NewTLSServer(nil)
			cert.Close()
			listener = tls.NewListener(listener, cert.TLS.Clone())
			roots := x509.NewCertPool()
			roots.AddCert(cert.Certificate())
			ctx = service.ContextWith[adapter.CertificateStore](ctx, transportRoots{pool: roots})
			opts.Flow = vless.FlowVision
			opts.TLS = &option.OutboundTLSOptions{Enabled: true, ServerName: "example.com"}
		}
		s := vless.NewService[int](logger, handler)
		s.UpdateUsers([]int{0}, []string{uuid}, []string{opts.Flow})
		serve = s.NewConnection
		profile := vlessOptions{VLESSOutboundOptions: opts}
		if protocol == "vless-mux-skip" {
			profile.XrayMultiplex = []byte(`{"maxInnerConns":4,"xudpProxyUDP443":"skip"}`)
		}
		outbound, err = newVLESS(ctx, nil, logger, protocol, profile)
	case "vmess", "vmess-xudp":
		s := vmess.NewService[int](handler)
		check(s.UpdateUsers([]int{0}, []string{uuid}, []int{0}))
		check(s.Start())
		defer s.Close()
		serve = s.NewConnection
		profile := vmessOptions{VMessOutboundOptions: option.VMessOutboundOptions{ServerOptions: server, UUID: uuid, Security: "aes-128-gcm"}}
		if protocol == "vmess-xudp" {
			profile.XrayMultiplex = []byte(`{"xudpMaxInnerConns":2,"xudpProxyUDP443":"allow"}`)
		}
		outbound, err = newVMess(ctx, nil, logger, protocol, profile)
	case "trojan":
		s := trojan.NewService[int](handler, nil, logger)
		check(s.UpdateUsers([]int{0}, []string{"password"}))
		serve = s.NewConnection
		outbound, err = newTrojan(ctx, nil, logger, protocol, trojanOptions{TrojanOutboundOptions: option.TrojanOutboundOptions{ServerOptions: server, Password: "password"}})
	}
	check(err)
	scope := adapter.NewScope(ctx, logger)
	defer scope.Close()
	for _, stage := range adapter.ListStartStages {
		check(scope.Start(protocol, outbound.(adapter.Lifecycle), stage))
	}
	count := 2
	if protocol == "vless" {
		count++
	}
	for range count {
		servers.Go(func() {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			defer conn.Close()
			context.AfterFunc(ctx, func() { conn.Close() })
			if err := serve(ctx, conn, M.SocksaddrFromNet(conn.RemoteAddr()), nil); err != nil && !E.IsClosedOrCanceled(err) {
				t.Error(err)
			}
		})
	}

	tcp, err := outbound.DialContext(ctx, "tcp", destination)
	check(err)
	context.AfterFunc(ctx, func() { tcp.Close() })
	const request = "tcp echo"
	_, err = io.WriteString(tcp, request)
	check(err)
	var reply [256]byte
	_, err = io.ReadFull(tcp, reply[:len(request)])
	check(err)
	if got := string(reply[:len(request)]); got != request {
		t.Fatalf("TCP echo = %q", got)
	}

	if protocol == "vless" || protocol == "vless-mux-skip" {
		connected, err := outbound.DialContext(ctx, "udp", lengthFramed)
		check(err)
		defer connected.Close()
		check(connected.SetDeadline(time.Now().Add(2 * time.Second)))
		if M.SocksaddrFromNet(connected.RemoteAddr()).Unwrap() != lengthFramed {
			t.Fatalf("connected UDP peer = %v", connected.RemoteAddr())
		}
		_, err = connected.Write([]byte("query"))
		check(err)
		data := make([]byte, len(large))
		n, err := connected.Read(data)
		check(err)
		if !bytes.Equal(data[:n], large) {
			t.Fatalf("UDP response split at %d bytes", n)
		}
	}

	if protocol == "vless-mux-skip" {
		// The UDP child must still use the TCP carrier after its first child closes.
		check(tcp.Close())
	}
	udp, err := outbound.ListenPacket(ctx, destination)
	check(err)
	context.AfterFunc(ctx, func() { udp.Close() })
	packets := []string{"a", "second datagram", "\x00\xff\x00"}
	for _, packet := range packets {
		_, err = udp.WriteTo([]byte(packet), destination.UDPAddr())
		check(err)
	}
	for _, want := range packets {
		n, from, err := udp.ReadFrom(reply[:])
		check(err)
		if got := string(reply[:n]); got != want || M.SocksaddrFromNet(from).Unwrap() != destination {
			t.Fatalf("UDP echo = %q from %v, want %q from %v", got, from, want, destination)
		}
	}
	if protocol == "vless-mux-skip" || protocol == "vmess-xudp" {
		check(udp.SetReadDeadline(time.Now().Add(time.Second)))
		outbound.(adapter.InterfaceUpdateListener).InterfaceUpdated(ctx)
		if _, _, err := udp.ReadFrom(reply[:]); !E.IsClosed(err) {
			t.Fatalf("network change did not retire the pooled connection: %v", err)
		}
	}
}
