package xray

import (
	"bytes"
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"crypto/tls"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httputil"
	"os"
	"sync/atomic"
	"testing"
	"time"

	M "github.com/sagernet/sing/common/metadata"

	"github.com/apernet/quic-go/http3"
	"github.com/xtls/xray-core/common/protocol/tls/cert"
	"github.com/xtls/xray-core/infra/conf"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/raw"
	"github.com/xtls/xray-core/transport/internet/reality"
	"github.com/xtls/xray-core/transport/internet/stat"
	xtls "github.com/xtls/xray-core/transport/internet/tls"
	"golang.org/x/net/http2"
)

const xhttpPeerName = "echo.test"

func xhttpPeerCertificate(t *testing.T) tls.Certificate {
	t.Helper()
	c, err := cert.Generate(nil, cert.DNSNames(xhttpPeerName))
	peerCheck(t, err)
	pair, err := tls.X509KeyPair(c.ToPEM())
	peerCheck(t, err)
	return pair
}

func serveXHTTPPeerTLS(t *testing.T, pair tls.Certificate, handler http.Handler, mask internet.FinalMask) net.Addr {
	t.Helper()
	listener, err := mask.ListenTCP(t.Context(), &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	peerCheck(t, err)
	config := &tls.Config{Certificates: []tls.Certificate{pair}, NextProtos: []string{"h2", "http/1.1"}}
	srv := &http.Server{Handler: handler, ReadHeaderTimeout: 10 * time.Second, ErrorLog: log.New(io.Discard, "", 0)}
	go srv.Serve(tls.NewListener(listener, config))
	t.Cleanup(func() { srv.Close() })
	return listener.Addr()
}

const xhttpPeerFragment = `{"tcp":[{"type":"fragment","settings":{"packets":"tlshello","length":64,"delay":0,"maxSplit":2}}]}`

type xhttpPeerLeg struct {
	name, transport, mask string
}

// REALITY requires CloseWrite, which the upstream header wrapper hides.
// Keep all reads and writes on the mask, forwarding only the TCP half-close.
type xhttpPeerHeader struct{ internet.TCPMask }

func (h xhttpPeerHeader) WrapConnServer(ctx context.Context, conn net.Conn) (net.Conn, error) {
	masked, err := h.TCPMask.WrapConnServer(ctx, conn)
	if err != nil {
		return nil, err
	}
	type halfCloser interface{ CloseWrite() error }
	return struct {
		net.Conn
		halfCloser
	}{masked, conn.(*net.TCPConn)}, nil
}

func (leg xhttpPeerLeg) serverMask(t *testing.T) internet.FinalMask {
	t.Helper()
	if leg.mask == "" || leg.mask == xhttpPeerFragment { // ClientHello fragmentation is client-only.
		return internet.FinalMask{}
	}
	var config conf.FinalMask
	peerCheck(t, json.Unmarshal([]byte(leg.mask), &config))
	if leg.transport == "h3" {
		mask, err := config.Udp[0].Build(false)
		peerCheck(t, err)
		return internet.NewFinalMask(nil, []internet.UDPMask{mask.(internet.UDPMask)}, nil)
	}
	mask, err := config.Tcp[0].Build(true)
	peerCheck(t, err)
	return internet.NewFinalMask([]internet.TCPMask{xhttpPeerHeader{mask.(internet.TCPMask)}}, nil, nil)
}

// Both frontends forward to one Xray XHTTP session manager over loopback h2c.
// A split leg must not silently fall back to the other leg's connection.
func startXHTTPFrontend(t *testing.T, backend http.Handler, target net.Addr, leg xhttpPeerLeg, method string) (uint16, map[string]any) {
	t.Helper()
	proto := 2
	if leg.transport == "h3" {
		proto = 3
	}
	handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.ProtoMajor != proto || r.Host != xhttpPeerName || method != "" && r.Method != method {
			http.Error(w, "unexpected XHTTP leg", http.StatusBadRequest)
			return
		}
		backend.ServeHTTP(w, r)
	})
	stream := map[string]any{"network": "xhttp"}
	if leg.mask != "" {
		stream["finalMask"] = json.RawMessage(leg.mask)
	}
	mask := leg.serverMask(t)
	if leg.transport == "reality" {
		key, err := ecdh.X25519().GenerateKey(rand.Reader)
		peerCheck(t, err)
		shortID := make([]byte, 8)
		_, err = rand.Read(shortID)
		peerCheck(t, err)
		settings := &internet.MemoryStreamConfig{
			FinalMask: mask, ProtocolName: "raw", ProtocolSettings: new(raw.Config),
			SecuritySettings: &reality.Config{
				Type: "tcp", Dest: target.String(), ServerNames: []string{xhttpPeerName},
				PrivateKey: key.Bytes(), ShortIds: [][]byte{shortID},
			},
		}
		port := listenXrayPeerTCP(t, t.Context(), raw.ListenTCP, settings, func(ctx context.Context, conn stat.Connection) {
			defer context.AfterFunc(ctx, func() { conn.Close() })()
			new(http2.Server).ServeConn(conn, &http2.ServeConnOpts{Context: ctx, Handler: handler})
		})
		stream["security"] = "reality"
		stream["realitySettings"] = map[string]string{
			"serverName": xhttpPeerName, "fingerprint": "chrome", "shortId": hex.EncodeToString(shortID),
			"publicKey": base64.RawURLEncoding.EncodeToString(key.PublicKey().Bytes()),
		}
		return port, stream
	}
	pair := xhttpPeerCertificate(t)
	settings := map[string]any{"serverName": xhttpPeerName, "pinnedPeerCertSha256": xtls.GenerateCertHashHex(pair.Certificate[0])}
	stream["security"], stream["tlsSettings"] = "tls", settings
	if leg.transport == "h3" {
		settings["alpn"] = []string{"h3"}
		conn, err := mask.ListenUDP(t.Context(), &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
		peerCheck(t, err)
		srv := &http3.Server{Handler: handler, TLSConfig: &tls.Config{Certificates: []tls.Certificate{pair}}}
		go srv.Serve(conn)
		t.Cleanup(func() { srv.Close(); conn.Close() })
		return M.SocksaddrFromNet(conn.LocalAddr()).Port, stream
	}
	return M.SocksaddrFromNet(serveXHTTPPeerTLS(t, pair, handler, mask)).Port, stream
}

func TestXrayPeerXHTTP(t *testing.T) {
	// REALITY's target and its automatic TLS probes stay on this listener.
	target := serveXHTTPPeerTLS(t, xhttpPeerCertificate(t), http.NotFoundHandler(), internet.FinalMask{})
	legs := []xhttpPeerLeg{
		{"tls", "tls", ""}, {"h3", "h3", ""}, {"reality", "reality", ""},
		{"tls-fragment", "tls", xhttpPeerFragment}, {"tls-header", "tls", maskPeerTCPHeader},
		{"reality-fragment", "reality", xhttpPeerFragment}, {"reality-header", "reality", maskPeerTCPHeader},
		{"h3-header", "h3", maskPeerUDPHeader}, {"h3-salamander", "h3", maskPeerSalamander},
		{"h3-gecko", "h3", maskPeerGecko}, {"h3-binary", "h3", maskPeerUDPBinary},
		{"tls-binary", "tls", maskPeerTCPBinary}, {"reality-binary", "reality", maskPeerTCPBinary},
	}
	full := os.Getenv("NEKOBOX_XHTTP_MATRIX") == "1"
	kinds := []string{"vless"}
	if full {
		kinds = append(kinds, "vmess", "trojan")
	}
	for _, kind := range kinds {
		for _, mode := range []string{"stream-one", "stream-up", "packet-up", "auto"} {
			for _, upload := range legs {
				name := mode + "/" + upload.name + "/"
				if kind != "vless" {
					name = kind + "/" + name
				}
				if full || upload.mask == "" || mode == "auto" {
					t.Run(name+"standalone", func(t *testing.T) { testXHTTPPeer(t, target, kind, mode, upload, xhttpPeerLeg{}) })
				}
				if mode == "stream-one" {
					continue
				}
				for _, download := range legs {
					if full || upload.mask == "" && download.mask == "" || mode == "auto" && upload == download {
						t.Run(name+download.name, func(t *testing.T) { testXHTTPPeer(t, target, kind, mode, upload, download) })
					}
				}
			}
		}
	}
}

type xhttpFixture struct {
	peer                  *xrayPeer
	gets, posts           atomic.Int32
	getStatus, postStatus atomic.Int32
	delay                 atomic.Int64
}

func setupXHTTPPeer(t *testing.T, target net.Addr, kind, mode string, upload, download xhttpPeerLeg) *xhttpFixture {
	t.Helper()
	p := startXrayPeer(t, kind, "xhttp/"+mode, false)
	addr := fmt.Sprintf("127.0.0.1:%d", p.profile["server_port"])
	protocols := new(http.Protocols)
	protocols.SetUnencryptedHTTP2(true)
	transport := &http.Transport{Protocols: protocols}
	t.Cleanup(transport.CloseIdleConnections)
	f := &xhttpFixture{peer: p}
	backend := &httputil.ReverseProxy{
		Transport: transport,
		ErrorLog:  log.New(io.Discard, "", 0),
		ModifyResponse: func(r *http.Response) error {
			if r.Request.Method == http.MethodGet {
				f.getStatus.Store(int32(r.StatusCode))
			} else {
				f.postStatus.Store(int32(r.StatusCode))
			}
			return nil
		},
		Rewrite: func(r *httputil.ProxyRequest) {
			if delay := time.Duration(f.delay.Load()); delay > 0 {
				select {
				case <-time.After(delay):
				case <-r.In.Context().Done():
				}
			}
			switch r.In.Method {
			case http.MethodGet:
				f.gets.Add(1)
			case http.MethodPost:
				f.posts.Add(1)
			}
			r.Out.URL.Scheme, r.Out.URL.Host = "http", addr
		},
	}
	settings := map[string]any{"path": "/echo", "mode": mode}
	var method string
	if download.name != "" {
		method = http.MethodPost
		port, down := startXHTTPFrontend(t, backend, target, download, http.MethodGet)
		down["address"], down["port"] = "127.0.0.1", port
		down["xhttpSettings"] = map[string]string{"path": "/echo"}
		if mode == "packet-up" {
			settings["extra"] = map[string]any{"downloadSettings": down}
		} else {
			settings["downloadSettings"] = down
		}
	}
	port, up := startXHTTPFrontend(t, backend, target, upload, method)
	up["xhttpSettings"] = settings
	p.profile["server_port"], p.profile["xray_stream"] = port, up
	return f
}

func testXHTTPPeer(t *testing.T, target net.Addr, kind, mode string, upload, download xhttpPeerLeg) {
	f := setupXHTTPPeer(t, target, kind, mode, upload, download)
	p := f.peer
	start := time.Now()
	check := func(stage string, n, want int, err error) {
		t.Helper()
		if err != nil || n != want {
			t.Fatalf("%s: %s bytes=%d/%d elapsed=%v GET=%d/%d POST=%d/%d sessions=%d peer=%v first=%d rx=%d tx=%d",
				stage, peerError(err), n, want, time.Since(start), f.gets.Load(), f.getStatus.Load(), f.posts.Load(), f.postStatus.Load(),
				p.accepted.Load(), p.result.Load(), p.firstRead.Load(), p.received.Load(), p.sent.Load())
		}
	}
	client := p.outbound(t, "xray-"+kind)
	ctx, cancel := context.WithTimeout(t.Context(), 12*time.Second)
	defer cancel()
	conn, err := client.DialContext(ctx, "tcp", M.ParseSocksaddr("127.0.0.1:7"))
	check("dial", 0, 0, err)
	defer conn.Close()
	deadline, _ := ctx.Deadline()
	peerCheck(t, conn.SetDeadline(deadline))
	for _, payload := range [][]byte{{1}, bytes.Repeat([]byte{0, 0xff, 2}, 2048)} {
		n, err := conn.Write(payload)
		check("write", n, len(payload), err)
		reply := make([]byte, len(payload))
		n, err = io.ReadFull(conn, reply)
		check("read", n, len(payload), err)
		if !bytes.Equal(reply, payload) {
			t.Fatal("XHTTP echo mismatch")
		}
	}
	if mode == "auto" {
		switch {
		case upload.transport != "reality":
			mode = "packet-up"
		case download.name == "":
			mode = "stream-one"
		default:
			mode = "stream-up"
		}
	}
	get, post := f.gets.Load(), f.posts.Load()
	if mode == "stream-one" && (get != 0 || post != 1) ||
		mode == "stream-up" && (get != 1 || post != 1) ||
		mode == "packet-up" && (get != 1 || post < 2) {
		t.Fatalf("unexpected %s requests: %d GET, %d POST", mode, get, post)
	}
	if n := p.accepted.Load(); n != 1 {
		t.Fatalf("got %d Xray sessions, want one", n)
	}
}
