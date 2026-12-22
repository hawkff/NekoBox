package libcore

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/cloudflare/odoh-go"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/service"

	mDNS "github.com/miekg/dns"
)

// One self-signed certificate for both test hosts on 127.0.0.1.
func odohCertificate(t *testing.T) (tls.Certificate, string) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	template := &x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: "odoh test"},
		DNSNames:              []string{"relay.example", "target.example"},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(time.Hour),
		IsCA:                  true,
		BasicConstraintsValid: true,
		KeyUsage:              x509.KeyUsageDigitalSignature | x509.KeyUsageCertSign,
		ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	der, err := x509.CreateCertificate(rand.Reader, template, template, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	return tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key}, string(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}))
}

type odohFixture struct {
	keys          odoh.ObliviousDoHKeyPair
	keyFetches    atomic.Int32
	relayed       atomic.Int32
	targetQueries atomic.Int32
	rejectNext    atomic.Bool
	holdFirstKey  chan struct{} // closed by the first key request, which then gets no answer
	relay, target *httptest.Server
	certificate   string
}

func newODoHFixture(t *testing.T) *odohFixture {
	t.Helper()
	keys, err := odoh.CreateDefaultKeyPair()
	if err != nil {
		t.Fatal(err)
	}
	f := &odohFixture{keys: keys}
	cert, certificate := odohCertificate(t)
	f.certificate = certificate
	f.target = httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodGet && r.URL.Path == odohConfigPath && r.TLS.ServerName == "target.example" {
			if f.keyFetches.Add(1) == 1 && f.holdFirstKey != nil {
				close(f.holdFirstKey)
				<-r.Context().Done()
				return
			}
			_, _ = w.Write(odoh.CreateObliviousDoHConfigs([]odoh.ObliviousDoHConfig{f.keys.Config}).Marshal())
			return
		}
		// Queries must only arrive through the relay.
		f.targetQueries.Add(1)
		w.WriteHeader(http.StatusForbidden)
	}))
	f.relay = httptest.NewUnstartedServer(http.HandlerFunc(f.serveRelay))
	for _, server := range []*httptest.Server{f.target, f.relay} {
		server.EnableHTTP2 = true
		server.TLS = &tls.Config{Certificates: []tls.Certificate{cert}}
		server.StartTLS()
		t.Cleanup(server.Close)
	}
	return f
}

// The test relay decrypts in place of forwarding to the target, which is enough to check the client.
func (f *odohFixture) serveRelay(w http.ResponseWriter, r *http.Request) {
	query := r.URL.Query()
	if r.Method != http.MethodPost || r.URL.Path != "/proxy" || r.TLS.ServerName != "relay.example" || r.Header.Get("Content-Type") != odohMessageType ||
		query.Get("targethost") != "target.example" || query.Get("targetpath") != "/dns-query" {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	f.relayed.Add(1)
	if f.rejectNext.Swap(false) {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	body, err := io.ReadAll(r.Body)
	if err != nil {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	sealed, err := odoh.UnmarshalDNSMessage(body)
	if err != nil {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	plain, responder, err := f.keys.DecryptQuery(sealed)
	if err != nil {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	var request mDNS.Msg
	if request.Unpack(plain.Message()) != nil || request.Id != 0 || len(request.Question) != 1 {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	answer := new(mDNS.Msg).SetReply(&request)
	answer.Answer = []mDNS.RR{&mDNS.NS{Hdr: mDNS.RR_Header{Name: ".", Rrtype: mDNS.TypeNS, Class: mDNS.ClassINET, Ttl: 60}, Ns: "ns.example.org."}}
	packed, err := answer.Pack()
	if err != nil {
		w.WriteHeader(http.StatusInternalServerError)
		return
	}
	reply, err := responder.EncryptResponse(odoh.CreateObliviousDNSResponse(packed, 0))
	if err != nil {
		w.WriteHeader(http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", odohMessageType)
	_, _ = w.Write(reply.Marshal())
}

func (f *odohFixture) settings() string {
	port := func(server *httptest.Server) int { return server.Listener.Addr().(*net.TCPAddr).Port }
	return fmt.Sprintf(`{"log":{"disabled":true},"outbounds":[{"type":"direct","tag":"direct"}],"dns":{"final":"encrypted","servers":[{"type":"odoh","tag":"encrypted","server":"127.0.0.1","server_port":%d,"path":"/proxy","tls":{"enabled":true,"server_name":"relay.example","certificate":%q},"target":{"server":"127.0.0.1","server_port":%d,"path":"/dns-query","tls":{"enabled":true,"server_name":"target.example","certificate":%q}}}]}}`,
		port(f.relay), f.certificate, port(f.target), f.certificate)
}

// The standalone check reaches the relay through the registered dialer, as on Android.
func TestODoHStandaloneResolverRefetchesARejectedKey(t *testing.T) {
	t.Chdir(t.TempDir())
	previous := intfBox
	intfBox = socketProtectionPlatform{}
	t.Cleanup(func() { intfBox = previous })
	f := newODoHFixture(t)
	instance, err := NewFilteredSingBoxInstance(f.settings(), nil, `{"standalone":true}`)
	if err != nil {
		t.Fatal(err)
	}
	defer instance.Close()
	if err = instance.Start(); err != nil {
		t.Fatal(err)
	}
	if !instance.CheckEncryptedResolver(false) {
		t.Fatal("ODoH resolver check failed")
	}
	if !instance.CheckEncryptedResolver(false) || f.keyFetches.Load() != 1 {
		t.Fatalf("fetched the target key %d times for two queries", f.keyFetches.Load())
	}
	f.rejectNext.Store(true)
	if instance.CheckEncryptedResolver(false) {
		t.Fatal("accepted a query the target rejected")
	}
	if !instance.CheckEncryptedResolver(false) || f.keyFetches.Load() != 2 {
		t.Fatalf("did not fetch the rotated key: %d fetches", f.keyFetches.Load())
	}
	if f.relayed.Load() != 4 || f.targetQueries.Load() != 0 {
		t.Fatalf("relayed %d queries, sent %d to the target directly", f.relayed.Load(), f.targetQueries.Load())
	}
}

func TestODoHKeyWaitFollowsCancellation(t *testing.T) {
	pending := &odohKeyFetch{ready: make(chan struct{})}
	transport := &odohTransport{fetch: pending}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, err := transport.targetKey(ctx); err != context.Canceled {
		t.Fatal("canceled query waited for another query's key request", err)
	}
	pending.err = errODoHKey
	close(pending.ready)
	if _, err := transport.targetKey(t.Context()); err != errODoHKey {
		t.Fatal("canceling one waiter discarded the shared result", err)
	}
}

// The query that fetches the key is canceled; another one that waits for it still gets the key.
func TestODoHKeyWaitOutlivesTheQueryThatFetchesIt(t *testing.T) {
	t.Chdir(t.TempDir())
	f := newODoHFixture(t)
	f.holdFirstKey = make(chan struct{})
	instance := startedCore(t, f.settings())
	server, _ := service.FromContext[adapter.DNSTransportManager](instance.ctx).Transport("encrypted")
	transport := server.(*odohTransport)
	first, cancel := context.WithCancel(t.Context())
	defer cancel()
	canceled, answered := make(chan error, 1), make(chan error, 1)
	fetch := func(ctx context.Context, done chan<- error) {
		_, err := transport.targetKey(ctx)
		done <- err
	}
	go fetch(first, canceled)
	<-f.holdFirstKey
	go fetch(t.Context(), answered)
	time.Sleep(100 * time.Millisecond) // until the second one waits
	cancel()
	if err := <-canceled; err == nil {
		t.Fatal("the canceled query got a key")
	}
	if err := <-answered; err != nil {
		t.Fatal("the waiting query failed with the canceled one:", err)
	}
}

func TestODoHRejectsARelayThatIsTheTarget(t *testing.T) {
	var options odohServerOptions
	options.Server, options.ServerPort = "192.0.2.1", 443
	options.TLS = &option.OutboundTLSOptions{Enabled: true, ServerName: "odoh.example"}
	options.Target.Server = "192.0.2.2"
	options.Target.TLS = &option.OutboundTLSOptions{Enabled: true, ServerName: "ODOH.example"}
	if _, err := newODoHTransport(context.Background(), nil, "encrypted", options); err == nil || !strings.Contains(err.Error(), "must differ") {
		t.Fatalf("accepted the target as its own relay: %v", err)
	}
	options.Target.TLS.ServerName = "target.example"
	options.Target.Server = "192.0.2.1"
	if _, err := newODoHTransport(context.Background(), nil, "encrypted", options); err == nil || !strings.Contains(err.Error(), "must differ") {
		t.Fatalf("accepted a relay at the target's address: %v", err)
	}
}

func TestParseODoHConfigsRejectsMalformedLengths(t *testing.T) {
	keys, err := odoh.CreateDefaultKeyPair()
	if err != nil {
		t.Fatal(err)
	}
	valid := odoh.CreateObliviousDoHConfigs([]odoh.ObliviousDoHConfig{keys.Config}).Marshal()
	if key, err := parseODoHConfigs(valid); err != nil || string(key.PublicKeyBytes) != string(keys.Config.Contents.PublicKeyBytes) {
		t.Fatalf("valid configs: %v", err)
	}
	// The inner length points past the end of the buffer.
	broken := append([]byte(nil), valid...)
	broken[4], broken[5] = 0xff, 0xff
	for _, data := range [][]byte{nil, {0}, {0, 9, 0}, valid[:len(valid)-1], broken} {
		if _, err := parseODoHConfigs(data); err == nil {
			t.Fatalf("accepted malformed configs %x", data)
		}
	}
	if odohSafely(func() error {
		_, err := odoh.UnmarshalDNSMessage([]byte{2, 0xff, 0xff})
		return err
	}) == nil {
		t.Fatal("accepted a message with an overflowing length")
	}
}
