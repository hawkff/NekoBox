//go:build with_quic

package libcore

import (
	"context"
	"crypto/tls"
	"encoding/pem"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/miekg/dns"
	"github.com/sagernet/quic-go"
	M "github.com/sagernet/sing/common/metadata"
)

// TUIC uses the QUIC dialers rather than the TCP TLS handshake. Require actual
// acceptance of the key learned from the HTTPS record on both dial paths.
func TestTUICAutoECH(t *testing.T) {
	t.Chdir(t.TempDir())
	previous := intfBox
	intfBox = socketProtectionPlatform{}
	t.Cleanup(func() { intfBox = previous })
	cfg, key := echFixture(t)
	block, _ := pem.Decode([]byte(cfg))
	pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	dnsServer := &dns.Server{PacketConn: pc, Handler: dns.HandlerFunc(func(w dns.ResponseWriter, m *dns.Msg) {
		answer := new(dns.Msg).SetReply(m)
		if len(m.Question) == 1 && m.Question[0].Name == "example.com." && m.Question[0].Qtype == dns.TypeHTTPS {
			answer.Answer = []dns.RR{&dns.HTTPS{SVCB: dns.SVCB{
				Hdr:      dns.RR_Header{Name: "example.com.", Rrtype: dns.TypeHTTPS, Class: dns.ClassINET, Ttl: 30},
				Priority: 1, Target: ".", Value: []dns.SVCBKeyValue{&dns.SVCBECHConfig{ECH: block.Bytes}},
			}}}
		}
		_ = w.WriteMsg(answer)
	})}
	go dnsServer.ActivateAndServe()
	defer dnsServer.Shutdown()
	fixture := httptest.NewTLSServer(http.NotFoundHandler())
	defer fixture.Close()
	cert := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: fixture.Certificate().Raw})
	for _, early := range []bool{false, true} {
		t.Run(fmt.Sprintf("early=%t", early), func(t *testing.T) {
			server, err := quic.ListenAddr("127.0.0.1:0", &tls.Config{
				Certificates: fixture.TLS.Certificates, NextProtos: []string{"h3"},
				EncryptedClientHelloKeys: []tls.EncryptedClientHelloKey{key},
			}, &quic.Config{EnableDatagrams: true})
			if err != nil {
				t.Fatal(err)
			}
			defer server.Close()
			config := fmt.Sprintf(`{"log":{"disabled":true},"dns":{"servers":[{"type":"udp","tag":"fixture","server":"127.0.0.1","server_port":%d}]},
				"route":{"default_domain_resolver":"fixture"},"outbounds":[{"type":"tuic","tag":"proxy","server":"127.0.0.1","server_port":%d,
				"uuid":"00000000-0000-4000-8000-000000000001","password":"fixture","zero_rtt_handshake":%t,
				"tls":{"enabled":true,"alpn":["h3"],"server_name":"example.com","certificate":%q,"ech":{"enabled":true}}}]}`,
				pc.LocalAddr().(*net.UDPAddr).Port, server.Addr().(*net.UDPAddr).Port, early, cert)
			instance, err := NewSingBoxInstance(config, nil)
			if err != nil {
				t.Fatal(err)
			}
			defer instance.Close()
			if err = instance.Start(); err != nil {
				t.Fatal(err)
			}
			outbound, ok := instance.Outbound().Outbound("proxy")
			if !ok {
				t.Fatal("missing TUIC outbound")
			}
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			stream, err := outbound.DialContext(ctx, "tcp", M.ParseSocksaddr("192.0.2.1:443"))
			if err != nil {
				t.Fatal(err)
			}
			defer stream.Close()
			conn, err := server.Accept(ctx)
			if err != nil {
				t.Fatal(err)
			}
			defer conn.CloseWithError(0, "")
			if state := conn.ConnectionState().TLS; !state.ECHAccepted || state.ServerName != "example.com" {
				t.Fatal("automatic ECH was not negotiated by TUIC")
			}
		})
	}
}
