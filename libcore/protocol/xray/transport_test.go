package xray

import (
	"crypto/x509"
	"net"
	"net/http/httptest"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"

	xnet "github.com/xtls/xray-core/common/net"
	xtls "github.com/xtls/xray-core/transport/internet/tls"
)

type transportRoots struct {
	adapter.CertificateStore
	pool *x509.CertPool
}

func (r transportRoots) Pool() *x509.CertPool { return r.pool }

func TestTransportVisionTLS(t *testing.T) {
	server := httptest.NewTLSServer(nil)
	defer server.Close()
	addr := M.SocksaddrFromNet(server.Listener.Addr()).Unwrap()
	target := option.ServerOptions{Server: addr.AddrString(), ServerPort: addr.Port}
	roots := x509.NewCertPool()
	roots.AddCert(server.Certificate())
	ctx := service.ContextWith[adapter.CertificateStore](t.Context(), transportRoots{pool: roots})
	dial := func(name string, utls bool) (net.Conn, error) {
		security := &option.OutboundTLSOptions{Enabled: true, ServerName: name, UTLS: &option.OutboundUTLSOptions{Enabled: utls, Fingerprint: "chrome"}}
		tr, err := newTransport(ctx, log.NewNOPFactory().Logger(), target, option.DialerOptions{}, security, nil, true)
		if err != nil {
			t.Fatal(err)
		}
		return tr.Dial(ctx, xnet.Destination{})
	}
	for _, utls := range []bool{false, true} {
		conn, err := dial("example.com", utls)
		if err != nil {
			t.Fatal(err)
		}
		conn.Close()
		_, standard := conn.(*xtls.Conn)
		_, fingerprinted := conn.(*xtls.UConn)
		if utls && !fingerprinted || !utls && !standard {
			t.Fatalf("uTLS=%t: got %T", utls, conn)
		}
		if conn, err := dial("wrong.invalid", utls); err == nil {
			conn.Close()
			t.Fatalf("uTLS=%t: accepted mismatched certificate", utls)
		}
	}
}

func TestTransportValidation(t *testing.T) {
	server := option.ServerOptions{Server: "192.0.2.1", ServerPort: 443}
	logger := log.NewNOPFactory().Logger()
	build := func(security *option.OutboundTLSOptions, stream *option.V2RayTransportOptions, vision bool) error {
		tr, err := newTransport(t.Context(), logger, server, option.DialerOptions{}, security, stream, vision)
		if err == nil {
			tr.Close()
		}
		return err
	}
	for _, security := range []*option.OutboundTLSOptions{
		nil, {}, {Enabled: true, Insecure: true}, {Enabled: true, Fragment: true},
		{Enabled: true, CertificateSHA256: []option.CertificateHash{make([]byte, 32)}},
		{Enabled: true, ECH: &option.OutboundECHOptions{Enabled: true}},
		{Enabled: true, UTLS: &option.OutboundUTLSOptions{Enabled: true, Fingerprint: "unsafe"}},
	} {
		if err := build(security, nil, true); err == nil {
			t.Errorf("Vision accepted unsupported TLS settings: %+v", security)
		}
	}
	if err := build(&option.OutboundTLSOptions{Enabled: true}, &option.V2RayTransportOptions{Type: "ws"}, true); err == nil {
		t.Error("Vision accepted WebSocket")
	}
	if err := build(&option.OutboundTLSOptions{Enabled: true, CertificateSHA256: []option.CertificateHash{{1}}}, nil, false); err == nil {
		t.Error("non-Vision skipped sing-box pin validation")
	}
	r := &option.OutboundRealityOptions{Enabled: true, PublicKey: "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8", ShortID: "ab12"}
	security := &option.OutboundTLSOptions{Enabled: true, ServerName: "example.org", Reality: r, UTLS: &option.OutboundUTLSOptions{Enabled: true}}
	if err := build(security, nil, true); err != nil {
		t.Fatal(err)
	}
	for _, id := range []string{"a", "gg", "001122334455667788"} {
		r.ShortID = id
		if err := build(security, nil, true); err == nil {
			t.Errorf("Vision accepted invalid REALITY short ID %q", r.ShortID)
		}
	}
	r.ShortID, r.PublicKey = "", "bad"
	if err := build(security, nil, true); err == nil {
		t.Error("Vision accepted invalid REALITY public key")
	}
}
