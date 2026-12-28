package xray

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"

	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/grpc"
	"github.com/xtls/xray-core/transport/internet/reality"
	"github.com/xtls/xray-core/transport/internet/splithttp"
	"github.com/xtls/xray-core/transport/internet/stat"
	xtls "github.com/xtls/xray-core/transport/internet/tls"
)

func TestNativeStreamSettings(t *testing.T) {
	for _, raw := range []string{`{}`, `{"method":"tcp","rawSettings":{"header":{"type":"none"}}}`, `{"network":"ws","wsSettings":{"path":"/socket?ed=2048","headers":{"Host":"cdn.example"}}}`, `{"network":"httpupgrade","httpupgradeSettings":{"host":"cdn.example","path":"/upgrade"}}`, `{"network":"grpc","security":"tls","tlsSettings":{"fingerprint":"edge","verifyPeerCertByName":"one.example,two.example"}}`} {
		if _, err := nativeStreamSettings([]byte(raw), false); err != nil {
			t.Errorf("%s: %v", raw, err)
		}
	}
	settings, err := nativeStreamSettings([]byte(`{"network":"splithttp","splithttpSettings":{"path":"/rpc","mode":"packet-up","extra":{"sessionIDPlacement":"query","sessionIDTable":"Base62","sessionIDLength":"10-16","xPaddingBytes":"16-64","noGRPCHeader":true,"xmux":{"maxConnections":2}}}}`), false)
	if err != nil {
		t.Fatal(err)
	}
	x := settings.ProtocolSettings.(*splithttp.Config)
	if x.Path != "/rpc" || x.SessionIDPlacement != "query" || x.SessionIDLength.To != 16 || x.XPaddingBytes.From != 16 || !x.NoGRPCHeader || x.Xmux.MaxConnections.To != 2 {
		t.Fatal("lost native XHTTP options")
	}
	settings, err = nativeStreamSettings([]byte(`{"network":"grpc","grpcSettings":{"serviceName":"/service/Tun|Custom","authority":"cdn.example:443","multiMode":true,"initial_windows_size":65536}}`), false)
	if err != nil {
		t.Fatal(err)
	}
	g := settings.ProtocolSettings.(*grpc.Config)
	if g.ServiceName != "/service/Tun|Custom" || g.Authority != "cdn.example:443" || !g.MultiMode || g.InitialWindowsSize != 65536 {
		t.Fatal("lost native gRPC options")
	}
	settings, err = nativeStreamSettings([]byte(`{"security":"reality","realitySettings":{"serverName":"cdn.example","password":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8","fingerprint":"hellochrome_155"}}`), true)
	if err != nil {
		t.Fatal(err)
	}
	r := settings.SecuritySettings.(*reality.Config)
	if len(r.ShortId) != 8 || len(r.SpiderY) != 10 || r.SpiderX != "/" || len(r.PublicKey) != 32 {
		t.Fatal("missing REALITY defaults")
	}
}

func TestNativeStreamRejectsUnsafeSettings(t *testing.T) {
	for _, raw := range []string{
		`null`, `{} {}`, `{"network":"grpc","network":"tcp"}`, `{"network":"tcp","method":"raw"}`,
		`{"network":"kcp"}`, `{"network":"xdrive"}`, `{"network":"ws","grpcSettings":{}}`, `{"port":443}`, `{"address":"env:private"}`, `{"sockopt":{"dialerProxy":"direct"}}`,
		`{"security":"tls","tlsSettings":{"allowInsecure":true}}`, `{"security":"tls","tlsSettings":{"certificates":[{"certificateFile":"private"}]}}`,
		`{"security":"tls","tlsSettings":{"masterKeyLog":"private"}}`, `{"security":"tls","tlsSettings":{"echConfigList":"https://private"}}`,
		`{"security":"tls","tlsSettings":{"fingerprint":"unsafe"}}`, `{"security":"tls","tlsSettings":{"verifyPeerCertByName":"fromMitm"}}`,
		`{"security":"tls","tlsSettings":{"pinnedPeerCertSha256":"private"}}`, `{"security":"tls","tlsSettings":{"pinnedPeerCertSha256":", "}}`,
		`{"security":"reality","realitySettings":{"show":true}}`, `{"security":"reality","realitySettings":{"serverName":"cdn.example","publicKey":"private","spiderX":"/%"}}`,
		`{"tlsSettings":{"serverName":"private"}}`, `{"network":"grpc","grpcSettings":{"unknown":true}}`,
		`{"network":"xhttp","security":"tls","tlsSettings":{"alpn":["h2"]}}`,
		`{"network":"xhttp","security":"tls","tlsSettings":{"alpn":["h3","h2"]}}`, `{"network":"xhttp","xhttpSettings":{"extra":{"downloadSettings":{"address":"private"}}}}`,
		`{"network":"xhttp","xhttpSettings":{"headers":{"private":"secret"},"extra":{}}}`, `{"network":"xhttp","xhttpSettings":{"extra":{"xmux":{"unknown":true}}}}`,
		`{"network":"xhttp","xhttpSettings":{"sessionIDTable":"hex","sessionIDLength":2147483647}}`, `{"network":"xhttp","xhttpSettings":{"xPaddingBytes":"4294967297"}}`,
		`{"finalmask":{"udp":[]}}`, `{"finalmask":{"tcp":[{"type":"filter","settings":{"script":"private"}}]}}`, `{"finalmask":{"tcp":[{"type":"fragment","settings":{"lengths":[-1,2]}}]}}`,
	} {
		if _, err := nativeStreamSettings([]byte(raw), false); !errors.Is(err, errNativeStream) {
			t.Errorf("expected sanitized failure for %s", raw)
		}
	}
	for _, raw := range []string{`{}`, `{"network":"grpc","security":"tls"}`, `{"network":"raw","security":"tls","tlsSettings":{"maxVersion":"1.2"}}`} {
		if _, err := nativeStreamSettings([]byte(raw), true); err == nil {
			t.Errorf("Vision accepted %s", raw)
		}
	}
}

type nativePipeDialer struct {
	N.Dialer
	server M.Socksaddr
	peer   net.Conn
}

func (d *nativePipeDialer) DialContext(_ context.Context, network string, server M.Socksaddr) (net.Conn, error) {
	if network != N.NetworkTCP || server != d.server {
		return nil, errors.New("incorrect target")
	}
	local, remote := net.Pipe()
	d.peer = remote
	return local, nil
}

func TestNativeTransportSocketIsolation(t *testing.T) {
	ctx := t.Context()
	target := M.ParseSocksaddrHostPort("never-resolve.invalid", 443)
	settings, err := nativeStreamSettings([]byte(`{"network":"raw","finalMask":{"tcp":[{"type":"fragment","settings":{"packets":"1-1","length":2,"delay":0}}]}}`), false)
	if err != nil {
		t.Fatal(err)
	}
	d := &nativePipeDialer{server: target}
	first := &nativeTransport{ctx: ctx, server: target, dialer: d, settings: settings}
	defer first.Close()
	blocked := new(blockedXDriveDialer)
	second := &nativeTransport{ctx: ctx, server: target, dialer: blocked, settings: settings}
	defer second.Close()
	conn, err := first.Dial(ctx, xnet.Destination{})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	defer d.peer.Close()
	d.peer.SetDeadline(time.Now().Add(3 * time.Second))
	written := make(chan error, 1)
	go func() { _, err := conn.Write([]byte("test")); written <- err }()
	buf := make([]byte, 4)
	for _, want := range []string{"te", "st"} {
		if n, err := d.peer.Read(buf); err != nil || string(buf[:n]) != want {
			t.Fatalf("fragment: %q, %v", buf[:n], err)
		}
	}
	if err := <-written; err != nil {
		t.Fatal(err)
	}
	if _, err = second.Dial(ctx, xnet.Destination{}); err == nil || !blocked.called.Load() || strings.Contains(err.Error(), "test-secret") {
		t.Fatal("profile dialer not isolated or error not sanitized")
	}
	key := first.pool.key
	dest := xnet.TCPDestination(xnet.ParseAddress(target.Fqdn), 443)
	for _, bad := range []xnet.Destination{xnet.TCPDestination(dest.Address, 444), xnet.UDPDestination(dest.Address, 443), xnet.TCPDestination(xnet.ParseAddress("other.invalid"), 443)} {
		if _, err := internet.DialSystem(ctx, bad, key); err == nil {
			t.Fatal("accepted a different destination")
		}
	}
	first.InterfaceUpdated(ctx)
	if _, err := d.peer.Read(buf); err != io.EOF {
		t.Fatalf("old physical socket was not closed: %v", err)
	}
	if _, err := internet.DialSystem(ctx, dest, key); err == nil {
		t.Fatal("old socket key still usable")
	}
	conn2, err := first.Dial(ctx, xnet.Destination{})
	if err != nil {
		t.Fatal(err)
	}
	defer conn2.Close()
	defer d.peer.Close()
	if first.pool.key == key {
		t.Fatal("reused socket capability after network change")
	}
	first.Close()
	first.InterfaceUpdated(ctx)
	if _, err := first.Dial(ctx, dest); err == nil {
		t.Fatal("resurrected closed transport")
	}
}

func TestNativeTransportDefaultRawTLS(t *testing.T) {
	server := httptest.NewTLSServer(nil)
	defer server.Close()
	addr := M.SocksaddrFromNet(server.Listener.Addr()).Unwrap()
	target := option.ServerOptions{Server: addr.AddrString(), ServerPort: addr.Port}
	// The pinned Xray dialer selects Chrome uTLS even when fingerprint is omitted.
	stream := `{"network":"raw","security":"tls","tlsSettings":{"serverName":"example.com","pinnedPeerCertSha256":"` + xtls.GenerateCertHashHex(server.Certificate()) + `"}}`
	for _, vision := range []bool{false, true} {
		tr, err := newNativeTransport(t.Context(), target, option.DialerOptions{}, []byte(stream), vision)
		peerCheck(t, err)
		defer tr.Close()
		conn, err := tr.Dial(t.Context(), xnet.Destination{})
		peerCheck(t, err)
		defer conn.Close()
		if _, ok := conn.(*xtls.UConn); !ok {
			t.Fatalf("default raw TLS (vision=%t): got %T", vision, conn)
		}
	}
}

func TestNativeTransportVisionTLS(t *testing.T) {
	server := httptest.NewTLSServer(nil)
	defer server.Close()
	addr := M.SocksaddrFromNet(server.Listener.Addr()).Unwrap()
	target := option.ServerOptions{Server: addr.AddrString(), ServerPort: addr.Port}
	for _, pin := range []string{"", strings.Repeat("ab", 32), xtls.GenerateCertHashHex(server.Certificate())} {
		tls := `{"network":"tcp","security":"tls","tlsSettings":{"serverName":"example.com","fingerprint":"chrome","pinnedPeerCertSha256":"` + pin + `"}}`
		tr, err := newNativeTransport(t.Context(), target, option.DialerOptions{}, []byte(tls), true)
		if err != nil {
			t.Fatal(err)
		}
		defer tr.Close()
		conn, err := tr.Dial(t.Context(), xnet.Destination{})
		if pin == xtls.GenerateCertHashHex(server.Certificate()) {
			if err != nil {
				t.Fatal(err)
			}
			defer conn.Close()
			if _, ok := conn.(*xtls.UConn); !ok {
				t.Fatalf("Vision lost concrete TLS connection: %T", conn)
			}
		} else if err == nil {
			conn.Close()
			t.Fatal("accepted mismatched or untrusted certificate")
		}
	}
}

func TestNativeTransportXHTTPPoolIsolation(t *testing.T) {
	server := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Host != "cdn.example" || r.URL.Path != "/stream/" {
			t.Error("unexpected XHTTP authority or path")
		}
		w.Write([]byte("ok"))
	}))
	server.EnableHTTP2 = true
	server.StartTLS()
	defer server.Close()
	addr := M.SocksaddrFromNet(server.Listener.Addr()).Unwrap()
	target := option.ServerOptions{Server: addr.AddrString(), ServerPort: addr.Port}
	raw := `{"network":"xhttp","security":"tls","tlsSettings":{"serverName":"example.com","pinnedPeerCertSha256":"` + xtls.GenerateCertHashHex(server.Certificate()) + `"},"xhttpSettings":{"host":"cdn.example","path":"/stream","mode":"stream-one","xmux":{"maxConnections":1}}}`
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	first, err := newNativeTransport(ctx, target, option.DialerOptions{}, []byte(raw), false)
	if err != nil {
		t.Fatal(err)
	}
	defer first.Close()
	conn, err := first.Dial(ctx, xnet.Destination{})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	b := make([]byte, 2)
	if _, err := io.ReadFull(conn, b); err != nil || string(b) != "ok" {
		t.Fatalf("XHTTP response: %q, %v", b, err)
	}
	blocked := new(blockedXDriveDialer)
	second := &nativeTransport{ctx: ctx, server: target.Build(), settings: first.(*nativeTransport).settings, dialer: blocked}
	defer second.Close()
	if _, err := second.Dial(ctx, xnet.Destination{}); err == nil || !blocked.called.Load() {
		t.Fatal("shared XHTTP connection between different protected dialers")
	}
}

func TestNativeTransportGRPCMultiMode(t *testing.T) {
	server := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Host != "cdn.example:443" || r.URL.Path != "/service/Custom" {
			t.Error("unexpected gRPC authority or stream path")
		}
		// Echo one length-prefixed gRPC message without decoding the hunk.
		var frame [5]byte
		if _, err := io.ReadFull(r.Body, frame[:]); err != nil {
			return
		}
		w.Header().Set("Content-Type", "application/grpc")
		w.Header().Set("Trailer", "Grpc-Status")
		w.Write(frame[:])
		io.CopyN(w, r.Body, int64(binary.BigEndian.Uint32(frame[1:])))
		w.Header().Set("Grpc-Status", "0")
	}))
	server.EnableHTTP2 = true
	server.StartTLS()
	defer server.Close()
	addr := M.SocksaddrFromNet(server.Listener.Addr()).Unwrap()
	target := option.ServerOptions{Server: addr.AddrString(), ServerPort: addr.Port}
	raw := `{"network":"grpc","security":"tls","tlsSettings":{"serverName":"example.com","pinnedPeerCertSha256":"` + xtls.GenerateCertHashHex(server.Certificate()) + `"},"grpcSettings":{"serviceName":"/service/Tun|Custom","authority":"cdn.example:443","multiMode":true}}`
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	tr, err := newNativeTransport(ctx, target, option.DialerOptions{}, []byte(raw), false)
	if err != nil {
		t.Fatal(err)
	}
	defer tr.Close()
	dialCtx, stop := context.WithCancel(ctx)
	conn, err := tr.Dial(dialCtx, xnet.Destination{})
	stop()
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	if _, err := conn.Write([]byte("test")); err != nil {
		t.Fatal(err)
	}
	b := make([]byte, 4)
	if _, err := io.ReadFull(conn, b); err != nil || string(b) != "test" {
		t.Fatalf("gRPC echo: %q, %v", b, err)
	}
}

func TestNativeTransportXHTTPCanceledEstablishment(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	settings, err := nativeStreamSettings([]byte(`{"network":"xhttp"}`), false)
	if err != nil {
		t.Fatal(err)
	}
	live, livePeer := net.Pipe()
	defer livePeer.Close()
	late, latePeer := net.Pipe()
	defer latePeer.Close()
	started, release := make(chan struct{}), make(chan struct{})
	first := true
	d, err := internet.DialerFromFunc(func(context.Context, xnet.Destination, *internet.MemoryStreamConfig) (stat.Connection, error) {
		if first {
			first = false
			return live, nil
		}
		close(started)
		// Simulate OpenStream waiting for GotConn without the probe's cancellation.
		select {
		case <-release:
		case <-ctx.Done():
		}
		return late, nil
	})(ctx, settings)
	if err != nil {
		t.Fatal(err)
	}
	tr := &nativeTransport{ctx: ctx, server: M.ParseSocksaddrHostPort("never-resolve.invalid", 443), settings: settings,
		pool: &nativePool{Dialer: d, owner: ctx, cancel: cancel, key: new(internet.SocketConfig)}}
	defer tr.Close()
	conn, err := tr.Dial(ctx, xnet.Destination{})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	probe, stop := context.WithCancel(ctx)
	defer stop()
	returned := make(chan error, 1)
	go func() { _, err := tr.Dial(probe, xnet.Destination{}); returned <- err }()
	select {
	case <-started:
	case <-ctx.Done():
		t.Fatal("probe did not start")
	}
	stop()
	select {
	case err := <-returned:
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("probe cancellation: %v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("probe waited for detached establishment")
	}
	close(release)
	latePeer.SetReadDeadline(time.Now().Add(time.Second))
	buf := make([]byte, 1)
	if _, err := latePeer.Read(buf); err != io.EOF {
		t.Fatalf("late stream was not closed: %v", err)
	}
	go livePeer.Write([]byte("x"))
	conn.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := io.ReadFull(conn, buf); err != nil || buf[0] != 'x' || ctx.Err() != nil {
		t.Fatal("canceled an unrelated XHTTP stream")
	}
}

func TestNativeTransportGRPCCloseDuringSend(t *testing.T) {
	for _, multi := range []string{"false", "true"} {
		t.Run("multiMode="+multi, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
			defer cancel()
			started := make(chan struct{})
			server := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				var frame [5]byte
				if _, err := io.ReadFull(r.Body, frame[:]); err != nil {
					return
				}
				close(started)
				// Leave the request body unread so gRPC eventually blocks on flow control.
				select {
				case <-r.Context().Done():
				case <-ctx.Done():
				}
			}))
			server.EnableHTTP2 = true
			server.StartTLS()
			defer server.Close()
			addr := M.SocksaddrFromNet(server.Listener.Addr()).Unwrap()
			target := option.ServerOptions{Server: addr.AddrString(), ServerPort: addr.Port}
			raw := `{"network":"grpc","security":"tls","tlsSettings":{"serverName":"example.com","pinnedPeerCertSha256":"` + xtls.GenerateCertHashHex(server.Certificate()) + `"},"grpcSettings":{"serviceName":"service","multiMode":` + multi + `}}`
			tr, err := newNativeTransport(ctx, target, option.DialerOptions{}, []byte(raw), false)
			if err != nil {
				t.Fatal(err)
			}
			defer tr.Close()
			conn, err := tr.Dial(ctx, xnet.Destination{})
			if err != nil {
				t.Fatal(err)
			}
			defer conn.Close()
			sent := make(chan struct{})
			go func() {
				defer close(sent)
				payload := make([]byte, 64<<10)
				for {
					if _, err := conn.Write(payload); err != nil {
						return
					}
				}
			}()
			select {
			case <-started:
			case <-sent:
				t.Fatal("send ended before cancellation")
			case <-ctx.Done():
				t.Fatal("gRPC send did not start")
			}
			conn.Close()
			select {
			case <-sent:
			case <-ctx.Done():
				t.Fatal("gRPC send did not unblock")
			}
			if ctx.Err() != nil {
				t.Fatal("close waited for pool shutdown")
			}
		})
	}
}
