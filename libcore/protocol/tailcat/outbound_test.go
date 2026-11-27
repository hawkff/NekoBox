package tailcat

import (
	"context"
	"fmt"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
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

// The outbound's log lines name no destination: the app's log never holds an address a Tailcat app reached.
func TestOutboundLogsNoDestination(t *testing.T) {
	t.Chdir(t.TempDir())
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
