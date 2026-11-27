package tailcat

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"

	mDNS "github.com/miekg/dns"
)

// recordingLogger keeps the outbound's connection log lines; nothing else is called on it.
type recordingLogger struct {
	logger.ContextLogger
	mu    sync.Mutex
	lines []string
}

func (l *recordingLogger) InfoContext(_ context.Context, args ...any) {
	l.mu.Lock()
	defer l.mu.Unlock()
	l.lines = append(l.lines, fmt.Sprint(args...))
}

func (l *recordingLogger) Debug(args ...any) { l.InfoContext(context.Background(), args...) }

// failingDNSServer fails every exchange with an error that names its server.
type failingDNSServer struct{ adapter.DNSTransport }

func (failingDNSServer) Exchange(context.Context, *mDNS.Msg) (*mDNS.Msg, error) {
	return nil, errors.New("dial udp 203.0.113.53:53: connection refused")
}

// A failed exchange answers SERVFAIL and logs a fixed reason, not the error text that names the server.
func TestDNSFailureLogsNoServer(t *testing.T) {
	enable(t)
	recorder := &recordingLogger{}
	created, err := NewOutbound(context.Background(), nil, recorder, "tc", OutboundOptions{Socket: "tailcat/t.sock", DNSSocket: "tailcat/t.dns.sock", DNSServer: "dns-direct"})
	if err != nil {
		t.Fatal(err)
	}
	outbound := created.(*Outbound)
	outbound.dnsServer = failingDNSServer{}
	query := new(mDNS.Msg)
	query.SetQuestion("example.test.", mDNS.TypeA)
	if response := outbound.exchange(query); response.Rcode != mDNS.RcodeServerFailure {
		t.Fatalf("rcode %d", response.Rcode)
	}
	if len(recorder.lines) != 1 || strings.Contains(recorder.lines[0], "203.0.113") {
		t.Fatalf("log lines %q", recorder.lines)
	}
}

// Off by default: the outbound cannot be created until the switch is on.
func TestOutboundIsOffByDefault(t *testing.T) {
	if _, err := NewOutbound(context.Background(), nil, &recordingLogger{}, "tc", OutboundOptions{Socket: "tailcat/t.sock", DNSSocket: "tailcat/t.dns.sock", DNSServer: "dns-direct"}); err != errDisabled {
		t.Fatalf("created while off: %v", err)
	}
}

// enable turns the outbound on for one test.
func enable(t *testing.T) {
	SetEnabled(true)
	t.Cleanup(func() { SetEnabled(false) })
}

// The outbound's log lines name no destination: the app's log never holds an address a Tailcat app reached.
func TestOutboundLogsNoDestination(t *testing.T) {
	t.Chdir(t.TempDir())
	enable(t)
	recorder := &recordingLogger{}
	outbound, err := NewOutbound(context.Background(), nil, recorder, "tc", OutboundOptions{Socket: "tailcat/t.sock", DNSSocket: "tailcat/t.dns.sock", DNSServer: "dns-direct"})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	destination := M.ParseSocksaddrHostPort("secret-host.example", 2222)
	outbound.DialContext(ctx, N.NetworkTCP, destination)
	outbound.DialContext(ctx, N.NetworkUDP, destination)
	outbound.ListenPacket(ctx, destination)
	if len(recorder.lines) != 3 {
		t.Fatalf("log lines %q", recorder.lines)
	}
	for _, line := range recorder.lines {
		if strings.Contains(line, "secret-host") || strings.Contains(line, "2222") {
			t.Fatalf("log line %q names the destination", line)
		}
	}
}

// Without open file description locks the DNS endpoint's path lock fails closed; there is no POSIX fallback.
func TestPathLockNeedsOFDLocks(t *testing.T) {
	t.Chdir(t.TempDir())
	previous := ofdSetLock
	ofdSetLock = 1 << 20 // an fcntl command the kernel rejects with EINVAL, as one without OFD locks rejects F_OFD_SETLK
	defer func() { ofdSetLock = previous }()
	if lock, err := lockSocketPath("tailcat/t.dns.sock"); err != errNoOFDLocks {
		if lock != nil {
			lock.Close()
		}
		t.Fatalf("lock without OFD locks: %v", err)
	}
	ofdSetLock = previous
	lock, err := lockSocketPath("tailcat/t.dns.sock")
	if err != nil {
		t.Fatal(err)
	}
	lock.Close()
}
