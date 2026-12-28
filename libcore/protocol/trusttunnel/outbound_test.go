package trusttunnel

import (
	"bytes"
	"context"
	"encoding/pem"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/sagernet/quic-go/http3"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/control"
	"github.com/sagernet/sing/common/json/badoption"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
)

type testNetwork struct {
	adapter.NetworkManager
	autoDetect bool
	protect    control.Func
	detect     control.Func
}

func (testNetwork) InterfaceFinder() control.InterfaceFinder { return nil }
func (testNetwork) DefaultOptions() adapter.NetworkOptions   { return adapter.NetworkOptions{} }
func (testNetwork) AutoRedirectOutputMarkFunc() control.Func { return nil }
func (n testNetwork) AutoDetectInterface() bool              { return n.autoDetect }
func (n testNetwork) ProtectFunc() control.Func              { return n.protect }
func (n testNetwork) AutoDetectInterfaceFunc() control.Func  { return n.detect }

type testDNS struct{ adapter.DNSRouter }

func (testDNS) Lookup(context.Context, string, adapter.DNSQueryOptions) ([]netip.Addr, error) {
	return []netip.Addr{netip.MustParseAddr("192.0.2.1")}, nil
}

func TestOutboundCONNECT(t *testing.T) {
	handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodConnect || r.Header.Get("Proxy-Authorization") != "Basic dTpw" {
			w.WriteHeader(http.StatusProxyAuthRequired)
			return
		}
		if r.Host != "target.test:443" && r.Host != "_udp2" {
			w.WriteHeader(http.StatusForbidden)
			return
		}
		w.WriteHeader(http.StatusOK)
		w.(http.Flusher).Flush()
		if r.Host == "_udp2" {
			var frame [45]byte
			if _, err := io.ReadFull(r.Body, frame[:]); err != nil {
				t.Error(err)
				return
			}
			// 37-byte header after the length, IPv4 padded with zeros, empty app name.
			var want [45]byte
			want[3] = 41
			copy(want[34:], []byte{192, 0, 2, 1, 1, 187, 0, 'p', 'i', 'n', 'g'})
			if frame != want || r.UserAgent() != "Android _udp2" {
				t.Errorf("unexpected UDP request: %x, agent %q", frame, r.UserAgent())
				return
			}
			var reply [44]byte
			reply[3] = 40
			copy(reply[16:], []byte{192, 0, 2, 1, 1, 187})
			copy(reply[40:], "pong")
			w.Write(reply[:])
			return
		}
		var payload [4]byte
		if _, err := io.ReadFull(r.Body, payload[:]); err != nil || string(payload[:]) != "ping" {
			t.Errorf("TCP request: %q, %v", payload, err)
			return
		}
		w.Write([]byte("pong"))
	})
	server := httptest.NewUnstartedServer(handler)
	server.EnableHTTP2 = true
	server.StartTLS()
	defer server.Close()
	certificate := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: server.Certificate().Raw})
	for _, protocol := range []string{"h2", "h3"} {
		t.Run(protocol, func(t *testing.T) {
			address := server.Listener.Addr()
			if protocol == "h3" {
				socket, err := net.ListenPacket("udp4", "127.0.0.1:0")
				if err != nil {
					t.Fatal(err)
				}
				defer socket.Close()
				h3 := &http3.Server{TLSConfig: server.TLS.Clone(), Handler: handler}
				defer h3.Close()
				go h3.Serve(socket)
				address = socket.LocalAddr()
			}
			var protected atomic.Bool
			protect := func(_ string, target string, _ syscall.RawConn) error {
				if target != address.String() {
					return errors.New("unexpected test socket")
				}
				protected.Store(true)
				return nil
			}
			ctx := service.ContextWith[adapter.NetworkManager](t.Context(), testNetwork{autoDetect: true, protect: protect, detect: protect})
			ctx = service.ContextWith[adapter.DNSRouter](ctx, testDNS{})
			logger := log.NewNOPFactory().Logger()
			registry := outbound.NewRegistry()
			RegisterOutbound(registry)
			proxy, err := registry.CreateOutbound(ctx, nil, logger, "test", "trusttunnel", &OutboundOptions{
				ServerOptions: option.ServerOptions{Server: "127.0.0.1", ServerPort: M.SocksaddrFromNet(address).Port},
				Username:      "u", Password: "p", QUIC: protocol == "h3",
				OutboundTLSOptionsContainer: option.OutboundTLSOptionsContainer{TLS: &option.OutboundTLSOptions{
					Enabled: true, Certificate: []string{string(certificate)},
				}},
			})
			if err != nil {
				t.Fatal(err)
			}
			scope := adapter.NewScope(ctx, logger)
			defer scope.Close()
			if err := proxy.(*Outbound).Start(adapter.StartStateInitialize, scope); err != nil {
				t.Fatal(err)
			}
			for _, network := range []string{"tcp", "udp"} {
				dialCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
				conn, err := proxy.DialContext(dialCtx, network, M.ParseSocksaddr("target.test:443"))
				cancel()
				if err != nil {
					t.Fatal(err)
				}
				defer conn.Close()
				if !protected.Load() {
					t.Fatal("transport socket was not protected")
				}
				if err := conn.SetDeadline(time.Now().Add(5 * time.Second)); err != nil {
					t.Fatal(err)
				}
				if _, err := conn.Write([]byte("ping")); err != nil {
					t.Fatal(err)
				}
				var response [4]byte
				if _, err := io.ReadFull(conn, response[:]); err != nil || string(response[:]) != "pong" {
					t.Fatalf("%s response: %q, %v", network, response, err)
				}
			}
			if conn, err := proxy.DialContext(ctx, "tcp", M.ParseSocksaddr("blocked.test:80")); err == nil {
				conn.Close()
				t.Fatal("accepted rejected CONNECT")
			}
		})
	}
}

func TestOutboundRejectsUnsafeOptions(t *testing.T) {
	logger := log.NewNOPFactory().Logger()
	options := OutboundOptions{
		ServerOptions: option.ServerOptions{Server: "127.0.0.1", ServerPort: 443},
		Username:      "u", Password: "p",
		OutboundTLSOptionsContainer: option.OutboundTLSOptionsContainer{TLS: &option.OutboundTLSOptions{Enabled: true}},
	}
	deny := func(string, string, syscall.RawConn) error { return errors.New("test prohibits sockets") }
	for _, manager := range []adapter.NetworkManager{
		nil,
		testNetwork{protect: deny, detect: deny},
		testNetwork{autoDetect: true, detect: deny},
		testNetwork{autoDetect: true, protect: deny},
	} {
		ctx := service.ContextWith[adapter.NetworkManager](t.Context(), manager)
		if _, err := NewOutbound(ctx, nil, logger, "test", options); err == nil {
			t.Fatal("accepted unprotected direct sockets")
		}
	}
	ctx := service.ContextWith[adapter.NetworkManager](t.Context(), testNetwork{autoDetect: true, protect: deny, detect: deny})
	for name, mutate := range map[string]func(*OutboundOptions){
		"bind_interface":          func(o *OutboundOptions) { o.BindInterface = "wlan0" },
		"inet4_bind_address":      func(o *OutboundOptions) { o.Inet4BindAddress = new(badoption.Addr) },
		"inet6_bind_address":      func(o *OutboundOptions) { o.Inet6BindAddress = new(badoption.Addr) },
		"bind_address_no_port":    func(o *OutboundOptions) { o.BindAddressNoPort = true },
		"udp bind port":           func(o *OutboundOptions) { o.UDPBindPort = 1234 },
		"netns":                   func(o *OutboundOptions) { o.NetNs = "other" },
		"protect_path":            func(o *OutboundOptions) { o.ProtectPath = "private" },
		"routing_mark":            func(o *OutboundOptions) { o.RoutingMark = 1 },
		"network_strategy":        func(o *OutboundOptions) { o.NetworkStrategy = new(option.NetworkStrategy) },
		"network_type":            func(o *OutboundOptions) { o.NetworkType = []option.InterfaceType{0} },
		"fallback_network_type":   func(o *OutboundOptions) { o.FallbackNetworkType = []option.InterfaceType{0} },
		"missing TLS":             func(o *OutboundOptions) { o.TLS = nil },
		"disabled TLS":            func(o *OutboundOptions) { o.TLS.Enabled = false },
		"insecure TLS":            func(o *OutboundOptions) { o.TLS.Insecure = true },
		"certificate_path":        func(o *OutboundOptions) { o.TLS.CertificatePath = "private" },
		"client_certificate_path": func(o *OutboundOptions) { o.TLS.ClientCertificatePath = "private" },
		"client_key_path":         func(o *OutboundOptions) { o.TLS.ClientKeyPath = "private" },
		"ech.config_path":         func(o *OutboundOptions) { o.TLS.ECH = &option.OutboundECHOptions{ConfigPath: "private"} },
		"empty CA":                func(o *OutboundOptions) { o.TLS.Certificate = []string{""} },
		"invalid CA":              func(o *OutboundOptions) { o.TLS.Certificate = []string{"private"} },
	} {
		t.Run(name, func(t *testing.T) {
			o := options
			o.TLS = &option.OutboundTLSOptions{Enabled: true}
			mutate(&o)
			_, err := NewOutbound(ctx, nil, logger, "test", o)
			if err == nil || strings.Contains(err.Error(), "private") {
				t.Fatalf("unsafe options accepted or exposed: %v", err)
			}
			if strings.HasSuffix(name, "_path") && name != "protect_path" && err.Error() != "TrustTunnel requires inline TLS settings" {
				t.Fatalf("TLS file option reached the parser: %v", err)
			}
		})
	}
}

func TestPacketConnReadFrom(t *testing.T) {
	reader, writer := net.Pipe()
	defer reader.Close()
	defer writer.Close()
	var frame [44]byte
	frame[3], frame[19], frame[21] = 40, 1, 53 // ::1:53
	copy(frame[40:], "ping")
	go writer.Write(bytes.Join([][]byte{frame[:], frame[:], bytes.Repeat([]byte{0xff}, 40)}, nil))
	conn := &packetConn{reader}
	for _, want := range []string{"pi", "ping"} {
		p := make([]byte, len(want))
		n, addr, err := conn.ReadFrom(p)
		if err != nil || n != len(want) || string(p) != want || addr.String() != "[::1]:53" {
			t.Fatalf("got %q from %v: %v", p, addr, err)
		}
	}
	if _, _, err := conn.ReadFrom(nil); err == nil {
		t.Fatal("accepted oversized frame")
	}
}
