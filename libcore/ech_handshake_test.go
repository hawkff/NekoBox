package libcore

import (
	"crypto/tls"
	"encoding/pem"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"

	"github.com/miekg/dns"
	boxTLS "github.com/sagernet/sing-box/common/tls"
	"golang.org/x/crypto/cryptobyte"
)

func echFixture(t *testing.T) (string, tls.EncryptedClientHelloKey) {
	t.Helper()
	config, key, err := boxTLS.ECHKeygenDefault("cover.example.org")
	if err != nil {
		t.Fatal(err)
	}
	block, _ := pem.Decode([]byte(key))
	data := cryptobyte.String(block.Bytes)
	var secret, entry cryptobyte.String
	if !data.ReadUint16LengthPrefixed(&secret) || !data.ReadUint16LengthPrefixed(&entry) || !data.Empty() {
		t.Fatal("invalid ECH fixture")
	}
	return config, tls.EncryptedClientHelloKey{Config: entry, PrivateKey: secret}
}

// Require the resolver to observe the inner name on a real TLS 1.3 handshake, not merely an ECH option in JSON.
func TestEncryptedResolverHandshake(t *testing.T) {
	t.Chdir(t.TempDir())
	previous := intfBox
	intfBox = socketProtectionPlatform{}
	t.Cleanup(func() { intfBox = previous })
	config, echKey := echFixture(t)
	var accepted atomic.Int32
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.TLS == nil || !r.TLS.ECHAccepted || r.TLS.ServerName != "example.com" {
			t.Error("resolver request arrived without the expected ECH handshake")
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		packet, err := io.ReadAll(io.LimitReader(r.Body, dns.MaxMsgSize))
		var question dns.Msg
		if err != nil || question.Unpack(packet) != nil || len(question.Question) != 1 || question.Question[0].Qtype != dns.TypeNS {
			t.Error("invalid DNS request")
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		answer := new(dns.Msg).SetReply(&question)
		answer.Answer = []dns.RR{&dns.NS{Hdr: dns.RR_Header{Name: ".", Rrtype: dns.TypeNS, Class: dns.ClassINET}, Ns: "ns.example.org."}}
		body, err := answer.Pack()
		if err != nil {
			t.Error(err)
			return
		}
		accepted.Add(1)
		w.Header().Set("Content-Type", "application/dns-message")
		_, _ = w.Write(body)
	}))
	srv.TLS = &tls.Config{MinVersion: tls.VersionTLS13, EncryptedClientHelloKeys: []tls.EncryptedClientHelloKey{echKey}}
	srv.StartTLS()
	defer srv.Close()
	cert := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: srv.Certificate().Raw})
	settings := fmt.Sprintf(`{"log":{"disabled":true},"outbounds":[{"type":"direct","tag":"direct"}],"dns":{"final":"encrypted","servers":[{"type":"https","tag":"encrypted","server":"127.0.0.1","server_port":%d,"tls":{"enabled":true,"server_name":"example.com","certificate":%q,"ech":{"enabled":true,"config":%q}}}]}}`, srv.Listener.Addr().(*net.TCPAddr).Port, cert, config)
	instance, err := NewFilteredSingBoxInstance(settings, nil, `{"standalone":true}`)
	if err != nil {
		t.Fatal(err)
	}
	defer instance.Close()
	if err = instance.Start(); err != nil {
		t.Fatal(err)
	}
	if !instance.CheckEncryptedResolver(false) || accepted.Load() != 1 {
		t.Fatal("resolver did not complete the ECH exchange")
	}
}
