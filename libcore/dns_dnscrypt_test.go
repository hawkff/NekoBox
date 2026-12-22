package libcore

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"fmt"
	"net"
	"net/netip"
	"sync"
	"testing"
	"time"

	"github.com/ameshkov/dnscrypt/v2"
	"github.com/ameshkov/dnsstamps"
	boxdns "github.com/sagernet/sing-box/dns"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"

	mDNS "github.com/miekg/dns"
)

type dnsCryptFixtureHandler struct{}

func (dnsCryptFixtureHandler) ServeDNS(rw dnscrypt.ResponseWriter, request *mDNS.Msg) error {
	answer := new(mDNS.Msg).SetReply(request)
	question := request.Question[0]
	switch question.Qtype {
	case mDNS.TypeNS:
		answer.Answer = []mDNS.RR{&mDNS.NS{Hdr: mDNS.RR_Header{Name: ".", Rrtype: mDNS.TypeNS, Class: mDNS.ClassINET, Ttl: 60}, Ns: "ns.example.org."}}
	case mDNS.TypeA:
		// Too large for the padded UDP query, so the resolver truncates it.
		for i := range 48 {
			answer.Answer = append(answer.Answer, &mDNS.A{Hdr: mDNS.RR_Header{Name: question.Name, Rrtype: mDNS.TypeA, Class: mDNS.ClassINET, Ttl: 60}, A: net.IPv4(192, 0, 2, byte(i+1))})
		}
	}
	return rw.WriteMsg(answer)
}

// A library resolver on one UDP and TCP port, with its stamp.
func dnsCryptFixture(t *testing.T) (string, dnsstamps.ServerStamp) {
	t.Helper()
	config, err := dnscrypt.GenerateResolverConfig("example.org", nil)
	if err != nil {
		t.Fatal(err)
	}
	cert, err := config.CreateCert()
	if err != nil {
		t.Fatal(err)
	}
	server := &dnscrypt.Server{ProviderName: config.ProviderName, ResolverCert: cert, Handler: dnsCryptFixtureHandler{}}
	udp, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	tcp, err := net.ListenTCP("tcp", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: udp.LocalAddr().(*net.UDPAddr).Port})
	if err != nil {
		udp.Close()
		t.Skip("UDP port is taken for TCP:", err)
	}
	// Shutdown can race the library registering a listener during startup.
	var serving sync.WaitGroup
	serving.Go(func() { _ = server.ServeUDP(udp) })
	serving.Go(func() { _ = server.ServeTCP(tcp) })
	t.Cleanup(func() {
		_ = udp.Close()
		_ = tcp.Close()
		serving.Wait()
	})
	stamp, err := config.CreateStamp(udp.LocalAddr().String())
	if err != nil {
		t.Fatal(err)
	}
	return stamp.String(), stamp
}

func testDNSCryptTransport(stamp dnsstamps.ServerStamp) *dnsCryptTransport {
	return newDNSCryptRaw(boxdns.NewTransportAdapter(dnsTypeDNSCrypt, "encrypted", nil), N.SystemDialer, M.ParseSocksaddr(stamp.ServerAddrStr), stamp)
}

func TestDNSCryptCertificateWaitFollowsCancellation(t *testing.T) {
	pending := &dnsCryptFetch{ready: make(chan struct{})}
	transport := &dnsCryptTransport{fetch: pending}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := transport.currentSession(ctx); err != context.Canceled {
		t.Fatal("canceled request waited for a certificate", err)
	}
	transport.Reset()
	if transport.fetch != nil {
		t.Fatal("certificate fetch carried over to a different network")
	}
}

// firstDialHangs holds the first dial until its context ends.
type firstDialHangs struct {
	N.Dialer
	hanging chan struct{}
	once    sync.Once
}

func (d *firstDialHangs) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	d.once.Do(func() {
		close(d.hanging)
		<-ctx.Done()
	})
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	return d.Dialer.DialContext(ctx, network, destination)
}

// The query that fetches the certificate is canceled; another one that waits for it still gets an answer.
func TestDNSCryptCertificateWaitOutlivesTheQueryThatFetchesIt(t *testing.T) {
	_, stamp := dnsCryptFixture(t)
	transport := testDNSCryptTransport(stamp)
	dialer := &firstDialHangs{Dialer: N.SystemDialer, hanging: make(chan struct{})}
	transport.dialer = dialer
	first, cancel := context.WithCancel(t.Context())
	defer cancel()
	canceled, answered := make(chan error, 1), make(chan error, 1)
	exchange := func(ctx context.Context, done chan<- error) {
		_, err := transport.Exchange(ctx, new(mDNS.Msg).SetQuestion("example.", mDNS.TypeNS))
		done <- err
	}
	go exchange(first, canceled)
	<-dialer.hanging
	go exchange(t.Context(), answered)
	time.Sleep(100 * time.Millisecond) // until the second one waits
	cancel()
	if err := <-canceled; err == nil {
		t.Fatal("the canceled query succeeded")
	}
	if err := <-answered; err != nil {
		t.Fatal("the waiting query failed with the canceled one:", err)
	}
}

func TestDNSCryptResetCancelsOutstandingExchange(t *testing.T) {
	sink, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer sink.Close()
	_, stamp := dnsCryptFixture(t)
	stamp.ServerAddrStr = sink.LocalAddr().String()
	transport := testDNSCryptTransport(stamp)
	done := make(chan error, 1)
	go func() {
		_, err := transport.Exchange(t.Context(), new(mDNS.Msg).SetQuestion("example.", mDNS.TypeNS))
		done <- err
	}()
	sink.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, _, err := sink.ReadFromUDP(make([]byte, 1024)); err != nil {
		t.Fatal(err)
	}
	transport.Reset()
	select {
	case err := <-done:
		if err == nil {
			t.Fatal("accepted a response from the old network")
		}
	case <-time.After(time.Second):
		t.Fatal("reset did not close the old socket")
	}
}

func TestDNSCryptTransportRetriesTruncatedAnswersOverTCP(t *testing.T) {
	_, stamp := dnsCryptFixture(t)
	transport := testDNSCryptTransport(stamp)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	query := new(mDNS.Msg).SetQuestion("large.example.", mDNS.TypeA)
	response, err := transport.Exchange(ctx, query)
	if err != nil {
		t.Fatal(err)
	}
	if response.Id != query.Id || response.Truncated || len(response.Answer) != 48 {
		t.Fatalf("unexpected answer: id %d truncated %v answers %d", response.Id, response.Truncated, len(response.Answer))
	}
	if address, _ := netip.AddrFromSlice(response.Answer[47].(*mDNS.A).A.To4()); address != netip.MustParseAddr("192.0.2.48") {
		t.Fatalf("unexpected last address %s", address)
	}
}

func TestDNSCryptTransportRejectsACertificateFromAnotherProvider(t *testing.T) {
	_, stamp := dnsCryptFixture(t)
	other, _, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	stamp.ServerPk = other
	transport := testDNSCryptTransport(stamp)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if _, err = transport.Exchange(ctx, new(mDNS.Msg).SetQuestion("example.", mDNS.TypeNS)); err == nil {
		t.Fatal("accepted a certificate the stamp's provider key did not sign")
	}
}

// The standalone check reaches the resolver through the registered dialer, as on Android.
func TestDNSCryptStandaloneResolver(t *testing.T) {
	t.Chdir(t.TempDir())
	previous := intfBox
	intfBox = socketProtectionPlatform{}
	t.Cleanup(func() { intfBox = previous })
	stamp, _ := dnsCryptFixture(t)
	settings := fmt.Sprintf(`{"log":{"disabled":true},"outbounds":[{"type":"direct","tag":"direct"}],"dns":{"final":"encrypted","servers":[{"type":"dnscrypt","tag":"encrypted","stamp":%q}]}}`, stamp)
	instance, err := NewFilteredSingBoxInstance(settings, nil, `{"standalone":true}`)
	if err != nil {
		t.Fatal(err)
	}
	defer instance.Close()
	if err = instance.Start(); err != nil {
		t.Fatal(err)
	}
	if !instance.CheckEncryptedResolver(false) {
		t.Fatal("DNSCrypt resolver check failed")
	}
}

func TestDNSCryptStampNeedsAnIPAddress(t *testing.T) {
	_, stamp := dnsCryptFixture(t)
	stamp.ServerAddrStr = "resolver.example:443"
	_, err := newDNSCryptTransport(context.Background(), nil, "encrypted", dnsCryptServerOptions{Stamp: stamp.String()})
	if err == nil {
		t.Fatal("accepted a stamp that needs a resolver of its own")
	}
}

func TestDNSTXTBytesKeepsBinaryCertificates(t *testing.T) {
	data := []byte{0, 1, '\\', '"', 0xff, ' '}
	rdata := append([]byte{byte(len(data))}, data...)
	header := mDNS.RR_Header{Name: "2.dnscrypt-cert.example.", Rrtype: mDNS.TypeTXT, Class: mDNS.ClassINET, Rdlength: uint16(len(rdata))}
	rr, _, err := mDNS.UnpackRRWithHeader(header, rdata, 0)
	if err != nil {
		t.Fatal(err)
	}
	got, ok := dnsTXTBytes(rr.(*mDNS.TXT))
	if !ok || string(got) != string(data) {
		t.Fatalf("got %q, want %q", got, data)
	}
}
