package libcore

import (
	"fmt"
	"net"
	"testing"
	"time"
)

func startedCore(t *testing.T, config string) *BoxInstance {
	t.Helper()
	previous := intfBox
	intfBox = socketProtectionPlatform{}
	t.Cleanup(func() { intfBox = previous })
	core, err := NewSingBoxInstance(config, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { core.Close() })
	if err := core.Start(); err != nil {
		t.Fatal(err)
	}
	return core
}

func TestServerAddresses(t *testing.T) {
	t.Chdir(t.TempDir())
	// Hosts servers answer without a network: the route's default and an outbound's own resolver
	// give the same name different addresses, so the answer shows which resolver was asked.
	config := `{
		"dns": {"servers": [
			{"type": "hosts", "tag": "dns-direct", "predefined": {"node.example": "192.0.2.5"}},
			{"type": "hosts", "tag": "dns-sub-1", "predefined": {"node.example": "198.51.100.7"}}
		]},
		"route": {"default_domain_resolver": "dns-direct"},
		"outbounds": [
			{"type": "vless", "tag": "proxy", "server": "node.example", "server_port": 443, "uuid": "00000000-0000-4000-8000-000000000001"},
			{"type": "vless", "tag": "subscription", "server": "node.example", "server_port": 443, "uuid": "00000000-0000-4000-8000-000000000001", "domain_resolver": "dns-sub-1"},
			{"type": "direct", "tag": "direct"}
		]
	}`
	core := startedCore(t, config)
	for _, query := range []struct{ tag, name, want string }{
		{"proxy", "node.example", "192.0.2.5"},
		{"subscription", "node.example", "198.51.100.7"},
		// A sidecar's outbound has no resolver of its own: the route's default answers.
		{"direct", "node.example", "192.0.2.5"},
		{"proxy", "::ffff:192.0.2.9", "192.0.2.9"},
	} {
		got, err := ResolveServer(core, query.tag, query.name)
		if err != nil {
			t.Fatalf("%s %s: %v", query.tag, query.name, err)
		}
		if got != query.want {
			t.Fatalf("%s %s: ResolveServer = %q, want %q", query.tag, query.name, got, query.want)
		}
	}
	if _, err := ResolveServer(core, "missing", "node.example"); err == nil {
		t.Fatal("missing: want an error")
	}
}

// A lookup is core work: Close ends it and waits for it before it closes the core.
func TestClosingEndsAServerLookup(t *testing.T) {
	t.Chdir(t.TempDir())
	silent, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer silent.Close()
	core := startedCore(t, fmt.Sprintf(`{
		"dns": {"servers": [{"type": "udp", "tag": "silent", "server": "127.0.0.1", "server_port": %d}]},
		"route": {"default_domain_resolver": "silent"},
		"outbounds": [{"type": "direct", "tag": "direct"}]
	}`, silent.LocalAddr().(*net.UDPAddr).Port))
	looked := make(chan error, 1)
	go func() {
		_, err := ResolveServer(core, "direct", "node.example")
		looked <- err
	}()
	silent.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, _, err := silent.ReadFrom(make([]byte, 512)); err != nil {
		t.Fatal("the lookup asked nothing:", err)
	}
	idle := make(chan struct{})
	go func() {
		core.coreWork.Wait()
		close(idle)
	}()
	select {
	case <-idle:
		t.Fatal("the core does not know of the lookup")
	case <-time.After(100 * time.Millisecond):
	}
	core.Close()
	select {
	case err := <-looked:
		if err == nil {
			t.Fatal("an unanswered lookup succeeded")
		}
	case <-time.After(5 * time.Second):
		t.Fatal("the lookup outlived the core")
	}
	if _, err := ResolveServer(core, "direct", "node.example"); err == nil {
		t.Fatal("a closed core looked a server up")
	}
}
