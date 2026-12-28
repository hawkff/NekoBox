package masque

import (
	"context"
	"encoding/pem"
	"errors"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/apernet/quic-go/http3"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/endpoint"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	tun "github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common/control"
	"github.com/sagernet/sing/common/json"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
	"github.com/xtls/xray-core/transport/internet/masque/connectip"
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

func TestMasqueClientOptions(t *testing.T) {
	protect := func(string, string, syscall.RawConn) error { return errors.New("unexpected test socket") }
	o := options{ServerOptions: option.ServerOptions{Server: "192.0.2.1"}}
	for name, manager := range map[string]adapter.NetworkManager{
		"missing manager":     nil,
		"auto-detect off":     testNetwork{protect: protect, detect: protect},
		"missing protection":  testNetwork{autoDetect: true, detect: protect},
		"missing auto-detect": testNetwork{autoDetect: true, protect: protect},
	} {
		ctx := service.ContextWith[adapter.NetworkManager](t.Context(), manager)
		if _, err := newClient(ctx, nil, log.NewNOPFactory().Logger(), "test", o); err == nil {
			t.Errorf("accepted %s", name)
		}
	}
	ctx := service.ContextWith[adapter.NetworkManager](t.Context(), testNetwork{autoDetect: true, protect: protect, detect: protect})
	registry := endpoint.NewRegistry()
	RegisterEndpoint(registry)
	create := func(config string) (adapter.Endpoint, error) {
		o, ok := registry.CreateOptions("masque-client")
		if !ok {
			t.Fatal("missing masque-client endpoint")
		}
		if err := json.UnmarshalContextDisallowUnknownFields(t.Context(), []byte(config), o); err != nil {
			return nil, err
		}
		return registry.Create(ctx, nil, log.NewNOPFactory().Logger(), "test", "masque-client", o)
	}
	ep, err := create(`{"server":"2001:db8::1","tls":{"enabled":true,"server_name":"proxy.test"},"version":3,"disable_version_fallback":true,"path":"/ip/{target}/{ipproto}/","headers":{"Authorization":"Bearer test"},"address":"192.0.2.1/32"}`)
	if err != nil {
		t.Fatal(err)
	}
	c := ep.(*client)
	if c.uri != "https://[2001:db8::1]:443/ip/*/*/" || c.headers.Get("Authorization") != "Bearer test" || c.tls.ServerName != "proxy.test" || c.tls.InsecureSkipVerify {
		t.Fatal("unexpected CONNECT-IP request or TLS configuration")
	}
	for _, field := range []string{
		`"tls":{"insecure":true}`, `"tls":{"enabled":false}`, `"tls":{"alpn":"h2"}`,
		`"tls":{"client_key_path":"/key"}`, `"detour":"direct"`, `"system":true`, `"version":2`,
		`"protocol":"cf-connect-ip"`, `"mtu":1279`, `"address":"127.0.0.1/32"`,
		`"headers":{"Capsule-Protocol":"?0"}`, `"headers":{"Host":"user@other.test"}`,
		`"username":"alice","headers":{"Authorization":"other"}`, `"path":"https://other.test/"`,
	} {
		if _, err := create(`{"server":"192.0.2.1",` + field + `}`); err == nil {
			t.Errorf("accepted %s", field)
		}
	}
}

func TestMasqueClientTLSRedactsCertificateErrors(t *testing.T) {
	o := tlsOptions{Certificate: []string{"sensitive-certificate-input"}}
	_, err := o.config(t.Context(), log.NewNOPFactory().Logger(), "proxy.test")
	if err == nil || err.Error() != "invalid MASQUE TLS configuration" {
		t.Fatal("expected a generic TLS error for an invalid certificate")
	}
}

func TestLocalPacketRejectsForwarding(t *testing.T) {
	local := netip.MustParseAddr("192.0.2.2")
	packet := make([]byte, 20)
	packet[0] = 0x45
	for _, dst := range []string{"192.0.2.2", "192.0.2.3", "127.0.0.1", "192.168.1.1"} {
		addr := netip.MustParseAddr(dst)
		copy(packet[16:], addr.AsSlice())
		if localPacket(packet, local, netip.Addr{}) != (addr == local) {
			t.Errorf("unexpected result for %s", dst)
		}
	}
}

type testDNS struct{ adapter.DNSRouter }

func (testDNS) Lookup(context.Context, string, adapter.DNSQueryOptions) ([]netip.Addr, error) {
	return []netip.Addr{netip.MustParseAddr("192.0.2.1")}, nil
}

func startTestClient(t *testing.T, serve func(context.Context, *connectip.Conn) error) (context.Context, adapter.Endpoint) {
	t.Helper()
	fixture := httptest.NewTLSServer(nil)
	fixture.Close()
	certificate := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: fixture.Certificate().Raw})
	socket, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { socket.Close() })
	var protected atomic.Bool
	protect := func(_ string, address string, _ syscall.RawConn) error {
		if address != socket.LocalAddr().String() {
			return errors.New("unexpected test socket")
		}
		protected.Store(true)
		return nil
	}
	ctx := service.ContextWith[adapter.NetworkManager](t.Context(), testNetwork{autoDetect: true, protect: protect, detect: protect})
	ctx, cancel := context.WithTimeout(service.ContextWith[adapter.DNSRouter](ctx, testDNS{}), 5*time.Second)
	t.Cleanup(cancel)
	server := http3.Server{TLSConfig: fixture.TLS.Clone(), EnableDatagrams: true}
	server.Handler = http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		req, err := connectip.ParseProxyRequest(r)
		if err != nil || r.URL.Path != "/.well-known/masque/ip/*/*/" || r.Header.Get("Authorization") != "Basic dTpw" {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		conn, err := (&connectip.Proxy{}).Proxy(w, req)
		if err != nil {
			t.Error(err)
			return
		}
		defer conn.Close()
		if !protected.Load() {
			t.Error("MASQUE socket was not protected")
		}
		if err := serve(ctx, conn); err != nil {
			t.Error(err)
			return
		}
		select {
		case <-r.Context().Done():
		case <-ctx.Done():
		}
	})
	go server.Serve(socket)
	t.Cleanup(func() { server.Close() })
	logger := log.NewNOPFactory().Logger()
	ep, err := newClient(ctx, nil, logger, "test", options{
		ServerOptions: option.ServerOptions{Server: "127.0.0.1", ServerPort: M.SocksaddrFromNet(socket.LocalAddr()).Port},
		Username:      "u",
		Password:      "p",
		TLS:           tlsOptions{Certificate: []string{string(certificate)}},
	})
	if err != nil {
		t.Fatal(err)
	}
	scope := adapter.NewScope(ctx, logger)
	t.Cleanup(func() { scope.Close() })
	if err := ep.Start(adapter.StartStateInitialize, scope); err != nil {
		t.Fatal(err)
	}
	return ctx, ep
}

func TestMasqueClientAddressRejection(t *testing.T) {
	ctx, ep := startTestClient(t, func(ctx context.Context, conn *connectip.Conn) error {
		req, err := conn.ReceiveAddressRequest(ctx)
		if err != nil {
			return err
		}
		return req.Respond([]netip.Prefix{{}, {}}, nil)
	})
	if _, err := ep.DialContext(ctx, "udp", M.ParseSocksaddr("target.test:1234")); !errors.Is(err, errAddressesRejected) {
		t.Fatalf("expected explicit address rejection, got %v", err)
	}
}

func TestMasqueClientUDP(t *testing.T) {
	if !tun.WithGVisor {
		t.Skip("requires the userspace stack")
	}
	ctx, ep := startTestClient(t, echoUDP)
	conn, err := ep.DialContext(ctx, "udp", M.ParseSocksaddr("target.test:1234"))
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	if err := conn.SetDeadline(time.Now().Add(3 * time.Second)); err != nil {
		t.Fatal(err)
	}
	if _, err := conn.Write([]byte("ping")); err != nil {
		t.Fatal(err)
	}
	var b [64]byte
	if n, err := conn.Read(b[:]); err != nil || string(b[:n]) != "ping" {
		t.Fatalf("UDP echo: %q, %v", b[:n], err)
	}
}

func echoUDP(ctx context.Context, conn *connectip.Conn) error {
	req, err := conn.ReceiveAddressRequest(ctx)
	if err != nil {
		return err
	}
	dst := netip.MustParseAddr("192.0.2.1")
	if err := conn.AdvertiseRoute([]connectip.IPRoute{{StartIP: dst, EndIP: dst}}); err != nil {
		return err
	}
	// Unsolicited assignments (ID zero) must not reject the pending requests.
	if err := conn.AssignAddresses([]netip.Prefix{netip.MustParsePrefix("0.0.0.0/32"), netip.MustParsePrefix("::/128")}); err != nil {
		return err
	}
	if err := req.Respond([]netip.Prefix{netip.MustParsePrefix("192.0.2.2/32"), {}}, nil); err != nil {
		return err
	}
	packet := make([]byte, 1500)
	n, err := conn.ReadPacket(packet)
	if err != nil {
		return err
	}
	if n != 32 || packet[0] != 0x45 || packet[9] != 17 || string(packet[28:n]) != "ping" {
		return errors.New("unexpected IPv4 UDP packet")
	}
	// Swapping both addresses and both ports preserves the UDP checksum.
	for i := 12; i < 16; i++ {
		packet[i], packet[i+4] = packet[i+4], packet[i]
	}
	packet[20], packet[21], packet[22], packet[23] = packet[22], packet[23], packet[20], packet[21]
	_, err = conn.WritePacket(packet[:n])
	return err
}
