package libcore

import (
	"bufio"
	"context"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	mDNS "github.com/miekg/dns"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/protocol/socks"
	"golang.org/x/sys/unix"
)

// tailcatTestDir is a temporary directory with a path short enough for unix sockets, made the working directory
// as the app's no_backup/ is for the core.
func tailcatTestDir(t *testing.T) string {
	t.Helper()
	dir, err := os.MkdirTemp("/tmp", "tcb")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(dir) })
	t.Chdir(dir)
	SetTailcatOutboundEnabled(true)
	t.Cleanup(func() { SetTailcatOutboundEnabled(false) })
	return dir
}

// Off by default, the release boundary refuses every configuration with a tailcat outbound, a full custom one
// included, with a fixed error; on, the same configuration builds.
func TestTailcatOutboundIsOffByDefault(t *testing.T) {
	tailcatTestDir(t)
	SetTailcatOutboundEnabled(false)
	config := `{"log": {"disabled": true},
  "dns": {"servers": [{"type": "udp", "tag": "dns-direct", "server": "127.0.0.1"}]},
  "outbounds": [{"type": "direct", "tag": "direct"},
    {"type": "tailcat", "tag": "tc", "socket": "tailcat/t.sock", "dns_socket": "tailcat/t.dns.sock", "dns_server": "dns-direct"}],
  "route": {"final": "direct"}}`
	if instance, err := NewSingBoxInstance(config, nil); err == nil {
		instance.Close()
		t.Fatal("a tailcat outbound was built while the switch is off")
	} else if !strings.Contains(err.Error(), "tailcat outbound is not available in this build") {
		t.Fatalf("error %v", err)
	}
	SetTailcatOutboundEnabled(true)
	instance, err := NewSingBoxInstance(config, nil)
	if err != nil {
		t.Fatal(err)
	}
	instance.Close()
}

func freePort(t *testing.T) int {
	t.Helper()
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	return listener.Addr().(*net.TCPAddr).Port
}

// fakeUDPDNS answers A queries for example.test with 192.0.2.80 and records every question.
func fakeUDPDNS(t *testing.T) (port int, asked func() []string) {
	t.Helper()
	conn, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	var mu sync.Mutex
	var questions []string
	go func() {
		buffer := make([]byte, 1500)
		for {
			n, from, err := conn.ReadFrom(buffer)
			if err != nil {
				return
			}
			query := new(mDNS.Msg)
			if query.Unpack(buffer[:n]) != nil || len(query.Question) == 0 {
				continue
			}
			mu.Lock()
			questions = append(questions, query.Question[0].Name)
			mu.Unlock()
			response := new(mDNS.Msg)
			response.SetReply(query)
			if query.Question[0].Name == "example.test." && query.Question[0].Qtype == mDNS.TypeA {
				record, _ := mDNS.NewRR("example.test. 60 IN A 192.0.2.80")
				response.Answer = append(response.Answer, record)
			}
			packed, _ := response.Pack()
			conn.WriteTo(packed, from)
		}
	}()
	return conn.LocalAddr().(*net.UDPAddr).Port, func() []string {
		mu.Lock()
		defer mu.Unlock()
		return append([]string(nil), questions...)
	}
}

// askTailcatDNS sends one query over the outbound's DNS endpoint, as the sidecar's resolver does.
func askTailcatDNS(t *testing.T, path string, name string, qtype uint16) *mDNS.Msg {
	t.Helper()
	conn, err := net.Dial("unix", path)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	conn.SetDeadline(time.Now().Add(15 * time.Second))
	query := new(mDNS.Msg)
	query.SetQuestion(name, qtype)
	packed, _ := query.Pack()
	conn.Write(append(binary.BigEndian.AppendUint16(nil, uint16(len(packed))), packed...))
	var length uint16
	if err := binary.Read(conn, binary.BigEndian, &length); err != nil {
		t.Fatal(err)
	}
	raw := make([]byte, length)
	if _, err := io.ReadFull(conn, raw); err != nil {
		t.Fatal(err)
	}
	response := new(mDNS.Msg)
	if err := response.Unpack(raw); err != nil {
		t.Fatal(err)
	}
	if response.Id != query.Id {
		t.Fatalf("response id %d, query id %d", response.Id, query.Id)
	}
	return response
}

func startTailcatBox(t *testing.T, config string) *BoxInstance {
	t.Helper()
	instance, err := NewSingBoxInstance(config, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { instance.Close() })
	if err := instance.Start(); err != nil {
		t.Fatal(err)
	}
	return instance
}

func TestTailcatOutboundDNSEndpoint(t *testing.T) {
	tailcatTestDir(t)
	port, asked := fakeUDPDNS(t)
	dnsSocket := "tailcat/t.dns.sock"
	instance := startTailcatBox(t, fmt.Sprintf(`{
  "log": {"disabled": true},
  "dns": {"servers": [{"type": "udp", "tag": "dns-direct", "server": "127.0.0.1", "server_port": %d}]},
  "outbounds": [{"type": "tailcat", "tag": "tc", "socket": %q, "dns_socket": %q, "dns_server": "dns-direct"}]
}`, port, "tailcat/t.sock", dnsSocket))

	// The directory keeps others out; the socket's own mode is left as bind makes it.
	if info, err := os.Lstat(filepath.Dir(dnsSocket)); err != nil || info.Mode() != 0o700|os.ModeDir {
		t.Fatalf("socket directory: %v %v", info.Mode(), err)
	}
	if info, err := os.Lstat(dnsSocket); err != nil || info.Mode()&os.ModeSocket == 0 {
		t.Fatalf("DNS socket: %v %v", info.Mode(), err)
	}
	response := askTailcatDNS(t, dnsSocket, "example.test.", mDNS.TypeA)
	if len(response.Answer) != 1 || response.Answer[0].(*mDNS.A).A.String() != "192.0.2.80" {
		t.Fatalf("answer %v", response.Answer)
	}
	for _, name := range []string{"server.tailcat.", "x.Tailcat.", "tailcat."} {
		if response := askTailcatDNS(t, dnsSocket, name, mDNS.TypeA); response.Rcode != mDNS.RcodeRefused {
			t.Fatalf("%s: rcode %d", name, response.Rcode)
		}
	}
	if questions := asked(); len(questions) != 1 || questions[0] != "example.test." {
		t.Fatalf("the DNS server was asked %v", questions)
	}

	// No sidecar listens: a dial is a plain error, not a hang or a fallback.
	tc, _ := instance.Outbound().Outbound("tc")
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if _, err := tc.DialContext(ctx, N.NetworkTCP, M.ParseSocksaddrHostPort("server.tailcat", 22)); err == nil {
		t.Fatal("dial without a sidecar succeeded")
	}
	if _, err := tc.ListenPacket(ctx, M.ParseSocksaddrHostPort("server.tailcat", 53)); err == nil {
		t.Fatal("packet dial without a sidecar succeeded")
	}

	instance.Close()
	if _, err := os.Lstat(dnsSocket); !os.IsNotExist(err) {
		t.Fatalf("DNS socket after close: %v", err)
	}
}

// startTailcatCore builds and starts a core whose tailcat outbound uses socket and dnsSocket, and closes it.
func startTailcatCore(socket, dnsSocket string) error {
	port := 53
	instance, err := NewSingBoxInstance(fmt.Sprintf(`{
  "log": {"disabled": true},
  "dns": {"servers": [{"type": "udp", "tag": "dns-direct", "server": "127.0.0.1", "server_port": %d}]},
  "outbounds": [{"type": "tailcat", "tag": "tc", "socket": %q, "dns_socket": %q, "dns_server": "dns-direct"}]
}`, port, socket, dnsSocket), nil)
	if err != nil {
		return err
	}
	defer instance.Close()
	return instance.Start()
}

// A configuration, generated or custom, can only put the outbound's sockets directly in tailcat/, and a refused
// start leaves what it found there as it was.
func TestTailcatOutboundConfinesSocketPaths(t *testing.T) {
	dir := tailcatTestDir(t)
	for _, path := range []string{filepath.Join(dir, "t.sock"), "../t.sock", "tailcat/../t.sock", "tailcat/a/t.sock", "t.sock", "tailcat/.t"} {
		if startTailcatCore(path, "tailcat/t.dns.sock") == nil || startTailcatCore("tailcat/t.sock", path) == nil {
			t.Fatalf("accepted %s", path)
		}
	}
	if startTailcatCore("tailcat/same.sock", "tailcat/same.sock") == nil {
		t.Fatal("accepted one path for both sockets")
	}
	// A socket name ending in .lock could be the other socket's lock file: refused in either order.
	for _, pair := range [][2]string{{"tailcat/t.sock", "tailcat/t.sock.lock"}, {"tailcat/t.sock.lock", "tailcat/t.sock"}, {"tailcat/a.sock", "tailcat/b.lock"}} {
		if startTailcatCore(pair[0], pair[1]) == nil {
			t.Fatalf("accepted %v", pair)
		}
	}

	os.Mkdir("elsewhere", 0o755)
	os.Chmod("elsewhere", 0o755)
	os.Symlink(filepath.Join(dir, "elsewhere"), "tailcat")
	if startTailcatCore("tailcat/t.sock", "tailcat/t.dns.sock") == nil {
		t.Fatal("started through a linked socket directory")
	}
	if info, err := os.Stat("elsewhere"); err != nil || info.Mode().Perm() != 0o755 {
		t.Fatalf("the link target changed: %v %v", info.Mode(), err)
	}
	if entries, _ := os.ReadDir("elsewhere"); len(entries) != 0 {
		t.Fatal("a socket was created through the link")
	}
	os.Remove("tailcat")

	os.Mkdir("tailcat", 0o700)
	os.WriteFile("tailcat/file.sock", []byte("keep"), 0o600)
	if startTailcatCore("tailcat/t.sock", "tailcat/file.sock") == nil {
		t.Fatal("replaced a regular file")
	}
	if content, err := os.ReadFile("tailcat/file.sock"); err != nil || string(content) != "keep" {
		t.Fatalf("regular file after a refused start: %q %v", content, err)
	}
	live, err := net.Listen("unix", "tailcat/live.sock")
	if err != nil {
		t.Fatal(err)
	}
	defer live.Close()
	if startTailcatCore("tailcat/t.sock", "tailcat/live.sock") == nil {
		t.Fatal("took a live listener's path")
	}
	go func() {
		if conn, err := live.Accept(); err == nil {
			conn.Close()
		}
	}()
	if conn, err := net.Dial("unix", "tailcat/live.sock"); err != nil {
		t.Fatalf("the live listener lost its path: %v", err)
	} else {
		conn.Close()
	}
	stale, err := net.ListenUnix("unix", &net.UnixAddr{Name: "tailcat/stale.sock", Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	stale.SetUnlinkOnClose(false)
	stale.Close()
	if err := startTailcatCore("tailcat/t.sock", "tailcat/stale.sock"); err != nil {
		t.Fatalf("a stale socket was not replaced: %v", err)
	}
}

// The sidecar's lookups must leave directly: a DNS server that is missing, is not a network server, or leaves
// (itself or through the server that resolves its name) through anything but a plain direct outbound is refused.
// Binders of one DNS socket path are serialized by its path lock: a start that finds the lock held neither
// removes the socket left there nor binds, and a second core cannot take a live core's path.
func TestTailcatOutboundSerializesBindersOfOnePath(t *testing.T) {
	tailcatTestDir(t)
	os.Mkdir("tailcat", 0o700)
	stale, err := net.ListenUnix("unix", &net.UnixAddr{Name: "tailcat/t.dns.sock", Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	stale.SetUnlinkOnClose(false)
	stale.Close()
	lock, err := os.OpenFile("tailcat/t.dns.sock.lock", os.O_RDWR|os.O_CREATE, 0o600)
	if err != nil {
		t.Fatal(err)
	}
	whole := unix.Flock_t{Type: unix.F_WRLCK, Whence: io.SeekStart}
	if err := unix.FcntlFlock(lock.Fd(), unix.F_OFD_SETLK, &whole); err != nil {
		t.Fatal(err)
	}
	if startTailcatCore("tailcat/t.sock", "tailcat/t.dns.sock") == nil {
		t.Fatal("started while another binder holds the path lock")
	}
	if info, err := os.Lstat("tailcat/t.dns.sock"); err != nil || info.Mode()&os.ModeSocket == 0 {
		t.Fatalf("the stale socket was touched without the path lock: %v", err)
	}
	lock.Close()

	port, _ := fakeUDPDNS(t)
	config := fmt.Sprintf(`{
  "log": {"disabled": true},
  "dns": {"servers": [{"type": "udp", "tag": "dns-direct", "server": "127.0.0.1", "server_port": %d}]},
  "outbounds": [{"type": "tailcat", "tag": "tc", "socket": "tailcat/t.sock", "dns_socket": "tailcat/t.dns.sock", "dns_server": "dns-direct"}]
}`, port)
	startTailcatBox(t, config)
	if startTailcatCore("tailcat/t.sock", "tailcat/t.dns.sock") == nil {
		t.Fatal("a second core took a live core's DNS socket path")
	}
	if response := askTailcatDNS(t, "tailcat/t.dns.sock", "example.test.", mDNS.TypeA); len(response.Answer) != 1 {
		t.Fatal("the first core lost its DNS socket")
	}
}

func TestTailcatOutboundRequiresADirectDNSServer(t *testing.T) {
	tailcatTestDir(t)
	start := func(servers string) error {
		instance, err := NewSingBoxInstance(fmt.Sprintf(`{
  "log": {"disabled": true},
  "dns": {"servers": %s},
  "outbounds": [
    {"type": "tailcat", "tag": "tc", "socket": "tailcat/t.sock", "dns_socket": "tailcat/t.dns.sock", "dns_server": "dns-direct"},
    {"type": "direct", "tag": "direct"},
    {"type": "direct", "tag": "direct-timed", "connect_timeout": "5s"},
    {"type": "selector", "tag": "proxy", "outbounds": ["direct", "tc"], "default": "direct"},
    {"type": "urltest", "tag": "auto", "outbounds": ["direct", "tc"]}
  ]
}`, servers), nil)
		if err != nil {
			return err
		}
		defer instance.Close()
		return instance.Start()
	}
	for _, servers := range []string{
		`[{"type": "udp", "tag": "other", "server": "127.0.0.1"}]`,
		`[{"type": "udp", "tag": "dns-direct", "server": "127.0.0.1", "detour": "tc"}]`,
		`[{"type": "udp", "tag": "dns-direct", "server": "127.0.0.1", "detour": "proxy"}]`,
		`[{"type": "udp", "tag": "dns-direct", "server": "127.0.0.1", "detour": "auto"}]`,
		`[{"type": "https", "tag": "dns-direct", "server": "dns.example", "domain_resolver": "boot"},
		  {"type": "udp", "tag": "boot", "server": "127.0.0.1", "detour": "proxy"}]`,
		`[{"type": "fakeip", "tag": "dns-direct", "inet4_range": "198.18.0.0/15"}]`,
	} {
		if start(servers) == nil {
			t.Fatalf("started with DNS servers %s", servers)
		}
	}
	for _, servers := range []string{
		`[{"type": "udp", "tag": "dns-direct", "server": "127.0.0.1"}]`,
		// sing-box itself refuses a detour to a direct outbound without options.
		`[{"type": "udp", "tag": "dns-direct", "server": "127.0.0.1", "detour": "direct-timed"}]`,
		`[{"type": "https", "tag": "dns-direct", "server": "dns.example", "domain_resolver": "boot"},
		  {"type": "udp", "tag": "boot", "server": "127.0.0.1"}]`,
	} {
		if err := start(servers); err != nil {
			t.Fatalf("DNS servers %s: %v", servers, err)
		}
	}
}

// A session that stops reading answers ends on its own without holding up others, and a session still open when
// the core closes is closed with it.
func TestTailcatDNSEndpointSessionsAreBounded(t *testing.T) {
	tailcatTestDir(t)
	port, _ := fakeUDPDNS(t)
	instance := startTailcatBox(t, fmt.Sprintf(`{
  "log": {"disabled": true},
  "dns": {"servers": [{"type": "udp", "tag": "dns-direct", "server": "127.0.0.1", "server_port": %d}]},
  "outbounds": [{"type": "tailcat", "tag": "tc", "socket": "tailcat/t.sock", "dns_socket": "tailcat/t.dns.sock", "dns_server": "dns-direct"}]
}`, port))

	flood, err := net.Dial("unix", "tailcat/t.dns.sock")
	if err != nil {
		t.Fatal(err)
	}
	defer flood.Close()
	query := new(mDNS.Msg)
	query.SetQuestion("example.test.", mDNS.TypeA)
	packed, _ := query.Pack()
	framed := append(binary.BigEndian.AppendUint16(nil, uint16(len(packed))), packed...)
	flooded := make(chan error, 1)
	go func() {
		flood.SetWriteDeadline(time.Now().Add(30 * time.Second))
		for {
			if _, err := flood.Write(framed); err != nil {
				flooded <- err
				return
			}
		}
	}()
	time.Sleep(time.Second)
	if response := askTailcatDNS(t, "tailcat/t.dns.sock", "example.test.", mDNS.TypeA); len(response.Answer) != 1 {
		t.Fatal("another session was not answered during the flood")
	}
	select {
	case err := <-flooded:
		if os.IsTimeout(err) {
			t.Fatal("the endpoint kept a session that does not read its answers")
		}
	case <-time.After(15 * time.Second):
		t.Fatal("the endpoint kept a session that does not read its answers")
	}

	held, err := net.Dial("unix", "tailcat/t.dns.sock")
	if err != nil {
		t.Fatal(err)
	}
	defer held.Close()
	time.Sleep(200 * time.Millisecond)
	instance.Close()
	held.SetReadDeadline(time.Now().Add(3 * time.Second))
	if _, err := held.Read(make([]byte, 1)); err == nil || os.IsTimeout(err) {
		t.Fatalf("a session outlived the core: %v", err)
	}
}

// sidecarProcess runs the host libtailcat binary in dir with one config line on stdin.
type sidecarProcess struct {
	cmd    *exec.Cmd
	stdin  io.WriteCloser
	events chan map[string]any
}

func startSidecarProcess(t *testing.T, binary, dir string, config map[string]any) *sidecarProcess {
	t.Helper()
	p := &sidecarProcess{cmd: exec.Command(binary, "run"), events: make(chan map[string]any, 16)}
	p.cmd.Dir = dir
	p.cmd.Env = []string{}
	p.stdin, _ = p.cmd.StdinPipe()
	stdout, _ := p.cmd.StdoutPipe()
	if err := p.cmd.Start(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { p.cmd.Process.Kill(); p.cmd.Wait() })
	go func() {
		lines := bufio.NewScanner(stdout)
		for lines.Scan() {
			var event map[string]any
			json.Unmarshal(lines.Bytes(), &event)
			p.events <- event
		}
		close(p.events)
	}()
	line, _ := json.Marshal(config)
	p.stdin.Write(append(line, '\n'))
	select {
	case event := <-p.events:
		if event["event"] != "listening" {
			t.Fatalf("sidecar: %v", event)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("sidecar did not listen")
	}
	return p
}

func readTrimmed(t *testing.T, path string) string {
	t.Helper()
	content, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	return strings.TrimSpace(string(content))
}

// TestTailcatSidecarEndToEnd runs a core with the tailcat outbound against the host sidecar and `tailcat serve`
// peers. TAILCAT_SIDECAR is the host libtailcat binary; TAILCAT_PORTS_ADDRESS and TAILCAT_EXIT_ADDRESS name files
// holding the addresses of a peer serving port 8080 and of an exit-node peer whose host runs a UDP echo on
// 127.0.0.1:7777. The sidecar's own lookups (the relay list host) go through the outbound's DNS endpoint.
func TestTailcatSidecarEndToEnd(t *testing.T) {
	binary := os.Getenv("TAILCAT_SIDECAR")
	if binary == "" {
		t.Skip("TAILCAT_SIDECAR is not set")
	}
	dir := tailcatTestDir(t)
	portsPort, exitPort := freePort(t), freePort(t)
	instance := startTailcatBox(t, fmt.Sprintf(`{
  "log": {"disabled": true},
  "dns": {"servers": [{"type": "udp", "tag": "dns-direct", "server": "1.1.1.1"}]},
  "inbounds": [
    {"type": "mixed", "tag": "in-ports", "listen": "127.0.0.1", "listen_port": %d},
    {"type": "mixed", "tag": "in-exit", "listen": "127.0.0.1", "listen_port": %d}
  ],
  "outbounds": [
    {"type": "tailcat", "tag": "ports", "socket": "tailcat/p.sock", "dns_socket": "tailcat/p.dns.sock", "dns_server": "dns-direct"},
    {"type": "tailcat", "tag": "exit", "socket": "tailcat/e.sock", "dns_socket": "tailcat/e.dns.sock", "dns_server": "dns-direct"}
  ],
  "route": {"rules": [{"inbound": ["in-ports"], "outbound": "ports"}, {"inbound": ["in-exit"], "outbound": "exit"}]}
}`, portsPort, exitPort))
	if response := askTailcatDNS(t, filepath.Join(dir, "tailcat", "p.dns.sock"), "tailcat.dev.", mDNS.TypeA); len(response.Answer) == 0 {
		t.Fatalf("DNS endpoint through dns-direct: rcode %d, no answer", response.Rcode)
	}
	ports := startSidecarProcess(t, binary, dir, map[string]any{"v": 1, "address": readTrimmed(t, os.Getenv("TAILCAT_PORTS_ADDRESS")),
		"socket": "tailcat/p.sock", "dns_socket": "tailcat/p.dns.sock"})
	exit := startSidecarProcess(t, binary, dir, map[string]any{"v": 1, "address": readTrimmed(t, os.Getenv("TAILCAT_EXIT_ADDRESS")),
		"exit_node": true, "socket": "tailcat/e.sock", "dns_socket": "tailcat/e.dns.sock"})

	proxy, _ := url.Parse(fmt.Sprintf("http://127.0.0.1:%d", portsPort))
	client := &http.Client{Timeout: 30 * time.Second, Transport: &http.Transport{Proxy: http.ProxyURL(proxy)}}
	response, err := client.Get("http://server.tailcat:8080/")
	if err != nil {
		t.Fatal("TCP through the mixed inbound: ", err)
	}
	body, _ := io.ReadAll(response.Body)
	response.Body.Close()
	if !strings.Contains(string(body), "tailcat-w1b-ok") {
		t.Fatalf("server.tailcat:8080 answered %q", body)
	}

	socksClient := socks.NewClient(N.SystemDialer, M.ParseSocksaddrHostPort("127.0.0.1", uint16(exitPort)), socks.Version5, "", "")
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	for _, datagram := range [][]byte{[]byte("hi"), make([]byte, 1200)} {
		packetConn, err := socksClient.ListenPacket(ctx, M.ParseSocksaddrHostPort("127.0.0.1", 7777))
		if err != nil {
			t.Fatal("UDP through the mixed inbound: ", err)
		}
		packetConn.SetDeadline(time.Now().Add(15 * time.Second))
		echo := M.ParseSocksaddrHostPort("127.0.0.1", 7777).UDPAddr()
		packetConn.WriteTo(datagram, echo)
		buffer := make([]byte, 2048)
		n, _, err := packetConn.ReadFrom(buffer)
		packetConn.Close()
		if err != nil || n != len(datagram)+5 || string(buffer[:5]) != "echo:" {
			t.Fatalf("UDP echo of %d bytes: %d bytes %v", len(datagram), n, err)
		}
	}

	latency, err := UrlTestOutbound(instance, "ports", "http://status.tailcat/", 5000)
	if err != nil {
		t.Fatal("status through the ports profile: ", err)
	}
	t.Log("status.tailcat latency:", latency, "ms")

	instance.Close()
	for _, name := range []string{"p.dns.sock", "e.dns.sock"} {
		if _, err := os.Lstat(filepath.Join(dir, "tailcat", name)); !os.IsNotExist(err) {
			t.Fatalf("%s after close: %v", name, err)
		}
	}
	for _, sidecar := range []*sidecarProcess{ports, exit} {
		sidecar.stdin.Close()
		if err := sidecar.cmd.Wait(); err != nil {
			t.Fatal("sidecar exit: ", err)
		}
	}
}
