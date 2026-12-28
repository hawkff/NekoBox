package warpmasque

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/netip"
	"strings"
	"sync/atomic"
	"syscall"
	"testing"
	"testing/synctest"
	"time"

	"github.com/sagernet/quic-go"
	"github.com/sagernet/quic-go/http3"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/endpoint"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common/buf"
	"github.com/sagernet/sing/common/control"
	"github.com/sagernet/sing/common/json"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
)

type protectedNetwork struct {
	adapter.NetworkManager
	allow     string
	protected *atomic.Bool
}

func (protectedNetwork) InterfaceFinder() control.InterfaceFinder { return nil }
func (protectedNetwork) DefaultOptions() adapter.NetworkOptions   { return adapter.NetworkOptions{} }
func (protectedNetwork) AutoRedirectOutputMarkFunc() control.Func { return nil }
func (protectedNetwork) AutoDetectInterface() bool                { return true }
func (n protectedNetwork) ProtectFunc() control.Func {
	return func(_ string, address string, _ syscall.RawConn) error {
		if n.allow == "" || address != n.allow {
			return errors.New("unexpected test socket")
		}
		n.protected.Store(true)
		return nil
	}
}
func (n protectedNetwork) AutoDetectInterfaceFunc() control.Func { return n.ProtectFunc() }

type bootstrap struct{ adapter.DNSTransport }
type transports struct{ adapter.DNSTransportManager }

func (transports) Transport(tag string) (adapter.DNSTransport, bool) {
	return bootstrap{}, tag == "bootstrap"
}

type offlineDNS struct {
	adapter.DNSRouter
	lookups int
}

func (d *offlineDNS) Lookup(_ context.Context, host string, options adapter.DNSQueryOptions) ([]netip.Addr, error) {
	if _, ok := options.Transport.(bootstrap); ok && host == "warp.example" {
		d.lookups++
	}
	return nil, net.ErrClosed
}

func offlineContext(t *testing.T) context.Context {
	ctx := service.ContextWith[adapter.NetworkManager](t.Context(), protectedNetwork{})
	ctx = service.ContextWith[adapter.DNSTransportManager](ctx, transports{})
	return service.ContextWith[adapter.DNSRouter](ctx, new(offlineDNS))
}

func testOptions(t *testing.T) Options {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	private, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		t.Fatal(err)
	}
	public, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
	if err != nil {
		t.Fatal(err)
	}
	return Options{
		ServerOptions:               option.ServerOptions{Server: "192.0.2.1"},
		Address:                     []netip.Prefix{netip.MustParsePrefix("10.0.0.2/32")},
		PrivateKey:                  base64.StdEncoding.EncodeToString(private),
		PeerPublicKey:               base64.StdEncoding.EncodeToString(public),
		OutboundTLSOptionsContainer: option.OutboundTLSOptionsContainer{TLS: &option.OutboundTLSOptions{Enabled: true, ServerName: "warp.example"}},
	}
}

func TestRegisterEndpoint(t *testing.T) {
	registry := endpoint.NewRegistry()
	RegisterEndpoint(registry)
	ctx := service.ContextWith[option.EndpointOptionsRegistry](offlineContext(t), registry)
	o := testOptions(t)
	raw := fmt.Sprintf(`{"type":"masque","tag":"warp","server":"warp.example","address":"10.0.0.2/32","private_key":%q,"peer_public_key":%q,"tls":{"enabled":true,"server_name":"warp.example"},"domain_resolver":"bootstrap"}`, o.PrivateKey, o.PeerPublicKey)
	var parsed option.Endpoint
	if err := json.UnmarshalContext(ctx, []byte(raw), &parsed); err != nil {
		t.Fatal(err)
	}
	options := parsed.Options.(*Options)
	if options.DomainResolver == nil || options.DomainResolver.Server != "bootstrap" {
		t.Fatal("missing domain resolver")
	}
	ep, err := registry.Create(ctx, nil, log.NewNOPFactory().Logger(), parsed.Tag, parsed.Type, options)
	if err != nil {
		t.Fatal(err)
	}
	client := ep.(*Endpoint)
	if client.server.Port != 443 || client.config.MTU != 1280 || client.http2Only || !client.fallback || client.Tag() != "warp" {
		t.Fatal("incorrect WARP defaults")
	}
	if _, inbound := ep.(tun.Handler); inbound {
		t.Fatal("endpoint must not handle peer-initiated flows")
	}
	if _, err := client.connect(ctx); err == nil || service.FromContext[adapter.DNSRouter](ctx).(*offlineDNS).lookups != 2 {
		t.Fatal("HTTP/3 and HTTP/2 must both use the configured sing-box resolver")
	}
}

func TestEndpointRejectsUnsafeOptions(t *testing.T) {
	if _, err := NewEndpoint(t.Context(), nil, log.NewNOPFactory().Logger(), "warp", testOptions(t)); err == nil {
		t.Fatal("accepted missing platform protection")
	}
	for name, mutate := range map[string]func(*Options){
		"host tunnel":          func(o *Options) { o.System = true },
		"detour":               func(o *Options) { o.Detour = "proxy" },
		"unprotected socket":   func(o *Options) { o.BindInterface = "wlan0" },
		"server":               func(o *Options) { o.Server = "" },
		"missing address":      func(o *Options) { o.Address = nil },
		"loopback":             func(o *Options) { o.Address[0] = netip.MustParsePrefix("127.0.0.1/32") },
		"mtu":                  func(o *Options) { o.MTU = 1 << 31 },
		"invalid HTTP version": func(o *Options) { o.HTTPVersion = 1 },
		"invalid packet size":  func(o *Options) { o.InitialPacketSize = -1 },
		"missing TLS":          func(o *Options) { o.TLS = nil },
		"insecure TLS":         func(o *Options) { o.TLS.Insecure = true },
		"override client key":  func(o *Options) { o.TLS.ClientKey = []string{"key"} },
		"conflicting pin":      func(o *Options) { o.TLS.CertificatePublicKeySHA256 = [][]byte{make([]byte, 32)} },
		"bad peer key":         func(o *Options) { o.PeerPublicKey = "AAAA" },
		"bad private key":      func(o *Options) { o.PrivateKey = "AAAA" },
	} {
		t.Run(name, func(t *testing.T) {
			o := testOptions(t)
			mutate(&o)
			if _, err := NewEndpoint(offlineContext(t), nil, log.NewNOPFactory().Logger(), "warp", o); err == nil {
				t.Fatal("configuration accepted")
			}
		})
	}
}

func TestClientTLSRejectsFilesAndRedactsErrors(t *testing.T) {
	const secret = "sensitive-credential"
	for name, mutate := range map[string]func(*Options){
		"certificate path":        func(o *Options) { o.TLS.CertificatePath = secret },
		"client certificate path": func(o *Options) { o.TLS.ClientCertificatePath = secret },
		"client key path":         func(o *Options) { o.TLS.ClientKeyPath = secret },
		"disabled ECH path":       func(o *Options) { o.TLS.ECH = &option.OutboundECHOptions{ConfigPath: secret} },
		"empty certificate":       func(o *Options) { o.TLS.Certificate = []string{""} },
		"invalid certificate":     func(o *Options) { o.TLS.Certificate = []string{secret} },
		"invalid private key":     func(o *Options) { o.PrivateKey = secret },
		"invalid peer key":        func(o *Options) { o.PeerPublicKey = secret },
	} {
		t.Run(name, func(t *testing.T) {
			o := testOptions(t)
			o.PeerPublicKey = ""
			mutate(&o)
			_, err := o.clientTLS(t.Context(), log.NewNOPFactory().Logger())
			if err == nil || strings.Contains(err.Error(), secret) {
				t.Fatal("expected rejection without exposing supplied credentials")
			}
		})
	}
}

func TestClientTLSPeerVerification(t *testing.T) {
	o := testOptions(t)
	config, err := o.clientTLS(t.Context(), log.NewNOPFactory().Logger())
	if err != nil {
		t.Fatal(err)
	}
	std, err := config.Clone().STDConfig()
	if err != nil {
		t.Fatal(err)
	}
	cert, err := std.GetClientCertificate(nil)
	if err != nil {
		t.Fatal(err)
	}
	if std.VerifyPeerCertificate == nil || std.VerifyPeerCertificate(cert.Certificate, nil) != nil {
		t.Fatal("expected the generated certificate's public key to match")
	}
	other := testOptions(t)
	other.PeerPublicKey = o.PeerPublicKey
	otherConfig, err := other.clientTLS(t.Context(), log.NewNOPFactory().Logger())
	if err != nil {
		t.Fatal(err)
	}
	otherStd, err := otherConfig.STDConfig()
	if err != nil {
		t.Fatal(err)
	}
	wrongCert, err := otherStd.GetClientCertificate(nil)
	if err != nil {
		t.Fatal(err)
	}
	if std.VerifyPeerCertificate(wrongCert.Certificate, nil) == nil {
		t.Fatal("unrecognized key accepted")
	}
	o.PeerPublicKey = ""
	config, err = o.clientTLS(t.Context(), log.NewNOPFactory().Logger())
	if err != nil {
		t.Fatal(err)
	}
	std, err = config.STDConfig()
	if err != nil || std.InsecureSkipVerify || std.ServerName != "warp.example" {
		t.Fatal("normal PKI verification must remain enabled without a pin")
	}
}

func TestWaitReadyFollowsReconnectWithinOriginalDeadline(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		e := &Endpoint{ctx: t.Context(), ready: make(chan struct{})}
		e.once.Do(func() {}) // Drive the attempt transitions here instead of dialing.
		result := make(chan error, 1)
		start := time.Now()
		go func() { result <- e.waitReady(t.Context()) }()
		synctest.Wait()
		time.Sleep(C.TCPTimeout / 2)
		e.mu.Lock()
		close(e.ready)
		e.ready = make(chan struct{})
		e.mu.Unlock()
		if err := <-result; !errors.Is(err, context.DeadlineExceeded) || time.Since(start) != C.TCPTimeout {
			t.Fatalf("reconnect wait: %v after %v", err, time.Since(start))
		}
	})
}

func TestAddressedToTunnel(t *testing.T) {
	v4 := netip.MustParseAddr("10.0.0.2")
	v6 := netip.MustParseAddr("2001:db8::2")
	packet := make([]byte, 20)
	packet[0], packet[3] = 0x45, 20
	for _, destination := range []string{"10.0.0.2", "127.0.0.1", "192.168.1.1"} {
		addr := netip.MustParseAddr(destination)
		copy(packet[16:], addr.AsSlice())
		if addressedToTunnel(packet, v4, v6) != (addr == v4) {
			t.Fatalf("incorrect acceptance for %s", addr)
		}
	}
	packet = make([]byte, 40)
	packet[0] = 0x60
	copy(packet[24:], v6.AsSlice())
	if !addressedToTunnel(packet, v4, v6) || addressedToTunnel(packet[:39], v4, v6) {
		t.Fatal("incorrect IPv6 length validation")
	}
	copy(packet[24:], netip.IPv6Loopback().AsSlice())
	if addressedToTunnel(packet, v4, v6) {
		t.Fatal("loopback packet accepted")
	}
}

func TestHTTP2TunnelReadPacket(t *testing.T) {
	var wire bytes.Buffer
	for _, capsule := range []struct {
		typ  http3.CapsuleType
		body []byte
	}{
		{1, []byte{1}}, {0, make([]byte, 50)}, {0, nil}, {0, []byte{0x45, 0x12}},
	} {
		if err := http3.WriteCapsule(&wire, capsule.typ, capsule.body); err != nil {
			t.Fatal(err)
		}
	}
	conn := &http2Tunnel{parser: http3.NewCapsuleParser(&wire)}
	packet := buf.With(make([]byte, 20))
	if err := conn.readPacket(packet); err != nil || !bytes.Equal(packet.Bytes(), []byte{0x45, 0x12}) {
		t.Fatalf("got packet %x, err %v", packet.Bytes(), err)
	}
}

type failedDialer struct{ calls string }

func (d *failedDialer) DialContext(context.Context, string, M.Socksaddr) (net.Conn, error) {
	d.calls += "2"
	return nil, net.ErrClosed
}

func (d *failedDialer) ListenPacket(context.Context, M.Socksaddr) (net.PacketConn, error) {
	d.calls += "3"
	return nil, net.ErrClosed
}

func TestConnectHTTPVersionFallback(t *testing.T) {
	for _, tc := range []struct {
		version int
		disable bool
		calls   string
	}{
		{0, false, "32"}, {3, false, "32"}, {3, true, "3"}, {2, false, "2"},
	} {
		o := testOptions(t)
		o.HTTPVersion, o.DisableVersionFallback = tc.version, tc.disable
		ep, err := NewEndpoint(offlineContext(t), nil, log.NewNOPFactory().Logger(), "warp", o)
		if err != nil {
			t.Fatal(err)
		}
		client := ep.(*Endpoint)
		d := new(failedDialer)
		client.dialer = d
		if _, err := client.connect(t.Context()); err == nil || d.calls != tc.calls {
			t.Fatalf("expected %s, got %s, err %v", tc.calls, d.calls, err)
		}
	}
}

func TestHTTP3TunnelUDP(t *testing.T) {
	if !tun.WithGVisor {
		t.Skip("requires userspace stack")
	}
	t.Run("RFC9297", func(t *testing.T) { testHTTP3TunnelUDP(t, false) })
	t.Run("draft-only", func(t *testing.T) { testHTTP3TunnelUDP(t, true) })
}

func testHTTP3TunnelUDP(t *testing.T, draftOnly bool) {
	// The only real socket destination is this loopback fixture. The inner
	// datagram stays inside gVisor and is echoed without dialing its target.
	socket, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer socket.Close()
	var protected atomic.Bool
	manager := protectedNetwork{allow: socket.LocalAddr().String(), protected: &protected}
	ctx, cancel := context.WithTimeout(service.ContextWith[adapter.NetworkManager](offlineContext(t), manager), 5*time.Second)
	defer cancel()
	o := testOptions(t)
	o.Server, o.ServerPort = "127.0.0.1", M.SocksaddrFromNet(socket.LocalAddr()).Port
	o.DisableVersionFallback = true
	logger := log.NewNOPFactory().Logger()
	ep, err := NewEndpoint(ctx, nil, logger, "warp", o)
	if err != nil {
		t.Fatal(err)
	}
	config, err := ep.(*Endpoint).tls.STDConfig()
	if err != nil {
		t.Fatal(err)
	}
	cert, err := config.GetClientCertificate(nil)
	if err != nil {
		t.Fatal(err)
	}
	server := http3.Server{
		TLSConfig:       &tls.Config{Certificates: []tls.Certificate{*cert}, ClientAuth: tls.RequireAnyClientCert},
		QUICConfig:      &quic.Config{EnableDatagrams: true},
		EnableDatagrams: !draftOnly,
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.Method != http.MethodConnect || r.Proto != "cf-connect-ip" || r.Host != "cloudflareaccess.com" || r.Header.Get(http3.CapsuleProtocolHeader) != "?1" {
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			w.WriteHeader(http.StatusOK)
			stream := w.(http3.HTTPStreamer).HTTPStream()
			defer stream.Close()
			data, err := stream.ReceiveDatagram(ctx)
			if err != nil || len(data) != 33 || data[0] != 0 || data[1] != 0x45 || data[10] != 17 || string(data[29:]) != "ping" {
				return
			}
			// Swap IPv4 addresses and UDP ports; both checksums are unchanged.
			ip := data[1:]
			for i := 12; i < 16; i++ {
				ip[i], ip[i+4] = ip[i+4], ip[i]
			}
			ip[20], ip[21], ip[22], ip[23] = ip[22], ip[23], ip[20], ip[21]
			if stream.SendDatagram(data) == nil {
				select {
				case <-r.Context().Done():
				case <-ctx.Done():
				}
			}
		}),
	}
	if draftOnly {
		server.AdditionalSettings = map[uint64]uint64{0x276: 1}
	}
	go server.Serve(socket)
	defer server.Close()
	scope := adapter.NewScope(ctx, logger)
	defer scope.Close()
	if err := ep.Start(adapter.StartStateInitialize, scope); err != nil {
		t.Fatal(err)
	}
	conn, err := ep.DialContext(ctx, "udp", M.ParseSocksaddr("192.0.2.1:1234"))
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	if !protected.Load() {
		t.Fatal("transport skipped platform protection")
	}
	if err := conn.SetDeadline(time.Now().Add(3 * time.Second)); err != nil {
		t.Fatal(err)
	}
	if _, err := conn.Write([]byte("ping")); err != nil {
		t.Fatal(err)
	}
	var reply [16]byte
	if n, err := conn.Read(reply[:]); err != nil || string(reply[:n]) != "ping" {
		t.Fatalf("UDP echo: %q, err %v", reply[:n], err)
	}
}
