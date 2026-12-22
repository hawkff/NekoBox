package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/tailscale/tailcat"
	"golang.org/x/net/dns/dnsmessage"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/net/dnscache"
	"tailscale.com/tailcfg"
)

// fakeTunnel records what the sidecar asks of the tunnel and connects every dial to local test servers.
type fakeTunnel struct {
	mu        sync.Mutex
	dials     []string
	tcpTarget string
	udpTarget string
	ping      func(ctx context.Context) (*ipnstate.PingResult, error)
}

func (f *fakeTunnel) record(dial string) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.dials = append(f.dials, dial)
}

func (f *fakeTunnel) recorded() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]string(nil), f.dials...)
}

func (f *fakeTunnel) dialUDP() (tailcat.ConnPacketConn, error) {
	conn, err := net.Dial("udp", f.udpTarget)
	if err != nil {
		return nil, err
	}
	return conn.(*net.UDPConn), nil
}

func (f *fakeTunnel) DialTCPPort(_ context.Context, port uint16) (net.Conn, error) {
	f.record(fmt.Sprint("tcpport:", port))
	return net.Dial("tcp", f.tcpTarget)
}

func (f *fakeTunnel) DialUDPPort(_ context.Context, port uint16) (tailcat.ConnPacketConn, error) {
	f.record(fmt.Sprint("udpport:", port))
	return f.dialUDP()
}

func (f *fakeTunnel) DialTCP(_ context.Context, destination netip.AddrPort) (net.Conn, error) {
	f.record("tcp:" + destination.String())
	return net.Dial("tcp", f.tcpTarget)
}

func (f *fakeTunnel) DialUDP(_ context.Context, destination netip.AddrPort) (tailcat.ConnPacketConn, error) {
	f.record("udp:" + destination.String())
	return f.dialUDP()
}

func (f *fakeTunnel) DiscoPing(ctx context.Context) (*ipnstate.PingResult, error) {
	return f.ping(ctx)
}

// testNames answers names behind the exit node as exitLookup would: the first IPv4 address, else IPv6.
func testNames(_ context.Context, name string) (netip.Addr, error) {
	switch name {
	case "dual.example":
		return netip.MustParseAddr("192.0.2.7"), nil
	case "v6only.example":
		return netip.MustParseAddr("2001:db8::7"), nil
	}
	return netip.Addr{}, errors.New("no such host")
}

// shortDir is a temporary directory with a path short enough for unix sockets.
func shortDir(t *testing.T) string {
	t.Helper()
	dir, err := os.MkdirTemp("/tmp", "tc")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(dir) })
	return dir
}

func startSidecar(t *testing.T, s *sidecar) string {
	t.Helper()
	if s.ev == nil {
		s.ev = &events{out: io.Discard}
	}
	path := filepath.Join(shortDir(t), "tailcat", "t.sock")
	listener, err := listenPrivate(path)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { listener.Close() })
	go s.serve(listener)
	return path
}

func echoTCP(t *testing.T) string {
	t.Helper()
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { listener.Close() })
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			go func() {
				defer conn.Close()
				io.Copy(conn, conn)
			}()
		}
	}()
	return listener.Addr().String()
}

func echoUDP(t *testing.T) string {
	t.Helper()
	conn, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	go func() {
		buffer := make([]byte, 65535)
		for {
			n, from, err := conn.ReadFrom(buffer)
			if err != nil {
				return
			}
			conn.WriteTo(append([]byte("echo:"), buffer[:n]...), from)
		}
	}()
	return conn.LocalAddr().String()
}

func appendSocksAddr(b []byte, host string, port uint16) []byte {
	if address, err := netip.ParseAddr(host); err == nil && address.Is4() {
		b = append(append(b, 1), address.AsSlice()...)
	} else if err == nil {
		b = append(append(b, 4), address.AsSlice()...)
	} else {
		b = append(append(b, 3, byte(len(host))), host...)
	}
	return binary.BigEndian.AppendUint16(b, port)
}

// socksRequest opens the sidecar's socket, offers no authentication and sends command for host:port. It returns
// the connection and the reply code.
func socksRequest(t *testing.T, path string, command byte, host string, port uint16) (net.Conn, byte) {
	t.Helper()
	conn, err := net.Dial("unix", path)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	conn.SetDeadline(time.Now().Add(15 * time.Second))
	conn.Write([]byte{5, 1, 0})
	var method [2]byte
	if _, err := io.ReadFull(conn, method[:]); err != nil || method != [2]byte{5, 0} {
		t.Fatalf("method %v %v", method, err)
	}
	conn.Write(appendSocksAddr([]byte{5, command, 0}, host, port))
	var reply [10]byte
	if _, err := io.ReadFull(conn, reply[:]); err != nil {
		t.Fatalf("reply: %v", err)
	}
	return conn, reply[1]
}

func TestTCPDestinations(t *testing.T) {
	for _, test := range []struct {
		exitNode bool
		host     string
		port     uint16
		reply    byte
		dial     string
	}{
		{false, "server.tailcat", 22, replySucceeded, "tcpport:22"},
		{false, "SERVER.tailcat.", 8080, replySucceeded, "tcpport:8080"},
		{false, "192.0.2.1", 80, replyNotAllowed, ""},
		{false, "dual.example", 80, replyNotAllowed, ""},
		{true, "192.0.2.1", 80, replySucceeded, "tcp:192.0.2.1:80"},
		{true, "2001:db8::1", 443, replySucceeded, "tcp:[2001:db8::1]:443"},
		{true, "dual.example", 80, replySucceeded, "tcp:192.0.2.7:80"},
		{true, "v6only.example", 80, replySucceeded, "tcp:[2001:db8::7]:80"},
		{true, "missing.example", 80, replyHostUnreachable, ""},
		{true, "other.tailcat", 80, replyNotAllowed, ""},
		{true, "status.tailcat", 81, replyNotAllowed, ""},
	} {
		t.Run(fmt.Sprint(test.exitNode, test.host, test.port), func(t *testing.T) {
			tunnel := &fakeTunnel{tcpTarget: echoTCP(t)}
			path := startSidecar(t, &sidecar{tunnel: tunnel, exitNode: test.exitNode, lookup: testNames})
			conn, reply := socksRequest(t, path, 1, test.host, test.port)
			if reply != test.reply {
				t.Fatalf("reply %d, want %d", reply, test.reply)
			}
			if dials := tunnel.recorded(); test.dial == "" && len(dials) != 0 || test.dial != "" && (len(dials) != 1 || dials[0] != test.dial) {
				t.Fatalf("tunnel dials %v, want %q", dials, test.dial)
			}
			if test.reply != replySucceeded {
				return
			}
			conn.Write([]byte("ping"))
			answer := make([]byte, 4)
			if _, err := io.ReadFull(conn, answer); err != nil || string(answer) != "ping" {
				t.Fatalf("echo %q %v", answer, err)
			}
		})
	}
}

func TestNoTunnelFailsConnections(t *testing.T) {
	path := startSidecar(t, &sidecar{exitNode: true})
	if _, reply := socksRequest(t, path, 1, "server.tailcat", 22); reply != replyGeneralFailure {
		t.Fatalf("reply %d", reply)
	}
}

func TestSocksRefusals(t *testing.T) {
	path := startSidecar(t, &sidecar{tunnel: &fakeTunnel{}})
	for _, test := range []struct {
		name  string
		bytes []byte
		want  []byte
	}{
		{"bind", appendSocksAddr([]byte{5, 1, 0, 5, 2, 0}, "server.tailcat", 22), []byte{5, 0, 5, replyCommandUnsupported}},
		{"udp associate", appendSocksAddr([]byte{5, 1, 0, 5, 3, 0}, "192.0.2.1", 53), []byte{5, 0, 5, replyCommandUnsupported}},
		{"address type", []byte{5, 1, 0, 5, 1, 0, 9}, []byte{5, 0, 5, replyAddressUnsupported}},
		{"socks4", []byte{4, 1, 0, 22, 192, 0, 2, 1, 0}, nil},
		{"bad request version", []byte{5, 1, 0, 4, 1, 0, 1, 192, 0, 2, 1, 0, 22}, []byte{5, 0}},
		{"reserved byte", []byte{5, 1, 0, 5, 1, 1, 1, 192, 0, 2, 1, 0, 22}, []byte{5, 0}},
		{"login only", []byte{5, 1, 2}, []byte{5, 0xff}},
	} {
		t.Run(test.name, func(t *testing.T) {
			conn, err := net.Dial("unix", path)
			if err != nil {
				t.Fatal(err)
			}
			defer conn.Close()
			conn.SetDeadline(time.Now().Add(5 * time.Second))
			conn.Write(test.bytes)
			answer, err := io.ReadAll(conn)
			if errors.Is(err, syscall.ECONNRESET) {
				err = nil // a unix socket closed with unread data resets its peer
			}
			if err != nil || !bytes.HasPrefix(answer, test.want) || test.want == nil && len(answer) != 0 {
				t.Fatalf("answer %v %v, want it to start with %v", answer, err, test.want)
			}
		})
	}
}

// uotStream opens a UDP over TCP v2 stream through the sidecar.
func uotStream(t *testing.T, path string, connect bool, host string, port uint16) (net.Conn, *bufio.Reader) {
	t.Helper()
	conn, reply := socksRequest(t, path, 1, uotMagicAddress, 0)
	if reply != replySucceeded {
		t.Fatalf("reply %d", reply)
	}
	flag := byte(0)
	if connect {
		flag = 1
	}
	conn.Write(appendSocksAddr([]byte{flag}, host, port))
	return conn, bufio.NewReader(conn)
}

func readUoT(t *testing.T, reader *bufio.Reader, connect bool) (string, uint16, []byte) {
	t.Helper()
	var host string
	var port uint16
	var err error
	if !connect {
		if host, port, err = readAddr(reader, 0, 2, 1); err != nil {
			t.Fatal(err)
		}
	}
	var length uint16
	if err := binary.Read(reader, binary.BigEndian, &length); err != nil {
		t.Fatal(err)
	}
	payload := make([]byte, length)
	if _, err := io.ReadFull(reader, payload); err != nil {
		t.Fatal(err)
	}
	return host, port, payload
}

func uotFrame(connect bool, host string, port uint16, payload []byte) []byte {
	var frame []byte
	if !connect {
		frame = appendUDPAddr(frame, host, port)
	}
	frame = binary.BigEndian.AppendUint16(frame, uint16(len(payload)))
	return append(frame, payload...)
}

func TestUDPOverTCPConnect(t *testing.T) {
	tunnel := &fakeTunnel{udpTarget: echoUDP(t)}
	s := &sidecar{tunnel: tunnel, lookup: testNames}
	path := startSidecar(t, s)
	conn, reader := uotStream(t, path, true, "server.tailcat", 53)
	conn.Write(uotFrame(true, "", 0, make([]byte, maxDatagram+1)))
	conn.Write(uotFrame(true, "", 0, bytes.Repeat([]byte{7}, maxDatagram-5)))
	if _, _, payload := readUoT(t, reader, true); len(payload) != maxDatagram || string(payload[:5]) != "echo:" {
		t.Fatalf("payload of %d bytes", len(payload))
	}
	if s.oversize.Load() != 1 {
		t.Fatalf("oversize %d", s.oversize.Load())
	}
	if dials := tunnel.recorded(); len(dials) != 1 || dials[0] != "udpport:53" {
		t.Fatalf("dials %v", dials)
	}

	// Exit node off: a connect flow to anything but the server ends the stream at once.
	conn, reader = uotStream(t, path, true, "192.0.2.1", 53)
	if _, err := reader.ReadByte(); err != io.EOF {
		t.Fatalf("stream to a refused destination: %v", err)
	}
}

func TestUDPOverTCPPerDatagram(t *testing.T) {
	tunnel := &fakeTunnel{udpTarget: echoUDP(t)}
	path := startSidecar(t, &sidecar{tunnel: tunnel, exitNode: true, lookup: testNames})
	conn, reader := uotStream(t, path, false, "0.0.0.0", 0)
	conn.Write(uotFrame(false, "other.tailcat", 9, []byte("dropped")))
	for _, destination := range []struct {
		host string
		port uint16
	}{{"192.0.2.1", 7}, {"dual.example", 9}, {"server.tailcat", 53}, {"2001:db8::1", 5353}} {
		conn.Write(uotFrame(false, destination.host, destination.port, []byte(destination.host)))
		host, port, payload := readUoT(t, reader, false)
		if host != destination.host || port != destination.port || string(payload) != "echo:"+destination.host {
			t.Fatalf("reply from %s:%d %q", host, port, payload)
		}
	}
	want := []string{"udp:192.0.2.1:7", "udp:192.0.2.7:9", "udpport:53", "udp:[2001:db8::1]:5353"}
	if dials := tunnel.recorded(); fmt.Sprint(dials) != fmt.Sprint(want) {
		t.Fatalf("dials %v, want %v", dials, want)
	}
}

// A destination that fails to open is not tried again for each datagram: every try holds up the other flows.
func TestUDPOverTCPRemembersAFailedDestination(t *testing.T) {
	var lookups atomic.Int32
	lookup := func(ctx context.Context, name string) (netip.Addr, error) {
		lookups.Add(1)
		return testNames(ctx, name)
	}
	path := startSidecar(t, &sidecar{tunnel: &fakeTunnel{udpTarget: echoUDP(t)}, exitNode: true, lookup: lookup})
	conn, reader := uotStream(t, path, false, "0.0.0.0", 0)
	for range 3 {
		conn.Write(uotFrame(false, "missing.example", 9, []byte("dropped")))
	}
	conn.Write(uotFrame(false, "192.0.2.1", 7, []byte("kept")))
	if host, _, payload := readUoT(t, reader, false); host != "192.0.2.1" || string(payload) != "echo:kept" {
		t.Fatalf("reply from %s %q", host, payload)
	}
	if lookups.Load() != 1 {
		t.Fatalf("looked the failed name up %d times", lookups.Load())
	}
	// Another port is another destination.
	conn.Write(uotFrame(false, "missing.example", 10, []byte("dropped")))
	conn.Write(uotFrame(false, "192.0.2.1", 7, []byte("again")))
	if _, _, payload := readUoT(t, reader, false); string(payload) != "echo:again" || lookups.Load() != 2 {
		t.Fatalf("%q after %d lookups", payload, lookups.Load())
	}
}

// bigThenSmallUDP answers every datagram with one over the payload limit, then "small".
func bigThenSmallUDP(t *testing.T) string {
	t.Helper()
	conn, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	go func() {
		buffer := make([]byte, 2048)
		for {
			_, from, err := conn.ReadFrom(buffer)
			if err != nil {
				return
			}
			conn.WriteTo(make([]byte, maxDatagram+68), from)
			conn.WriteTo([]byte("small"), from)
		}
	}()
	return conn.LocalAddr().String()
}

// A reply over the payload limit is counted and dropped, and the next reply still arrives, in both modes.
func TestUDPOverTCPDropsOversizedReplies(t *testing.T) {
	for _, connect := range []bool{true, false} {
		t.Run(fmt.Sprint("connect=", connect), func(t *testing.T) {
			s := &sidecar{tunnel: &fakeTunnel{udpTarget: bigThenSmallUDP(t)}, exitNode: true, lookup: testNames}
			path := startSidecar(t, s)
			conn, reader := uotStream(t, path, connect, "192.0.2.1", 7)
			conn.Write(uotFrame(connect, "192.0.2.1", 7, []byte("go")))
			if _, _, payload := readUoT(t, reader, connect); string(payload) != "small" {
				t.Fatalf("first reply %d bytes", len(payload))
			}
			if s.oversize.Load() != 1 {
				t.Fatalf("oversize %d", s.oversize.Load())
			}
		})
	}
}

// A peer that stops in the middle of the UDP over TCP request or of a frame loses the stream.
func TestUDPOverTCPBoundsStalledPeers(t *testing.T) {
	path := startSidecar(t, &sidecar{tunnel: &fakeTunnel{udpTarget: echoUDP(t)}, exitNode: true, lookup: testNames,
		limits: limits{handshake: 300 * time.Millisecond, frame: 300 * time.Millisecond, statusHeader: time.Second}})
	for _, partial := range [][]byte{nil, {0}, append(appendSocksAddr([]byte{0}, "0.0.0.0", 0), 0, 192)} {
		conn, reply := socksRequest(t, path, 1, uotMagicAddress, 0)
		if reply != replySucceeded {
			t.Fatalf("reply %d", reply)
		}
		conn.Write(partial)
		started := time.Now()
		conn.SetReadDeadline(time.Now().Add(5 * time.Second))
		if _, err := conn.Read(make([]byte, 1)); err == nil || isTimeout(err) || time.Since(started) > 3*time.Second {
			t.Fatalf("after %d bytes the stream stayed open: %v", len(partial), err)
		}
	}
}

func TestSocketModes(t *testing.T) {
	dir := shortDir(t)
	listener, err := listenPrivate(filepath.Join(dir, "tailcat", "t.sock"))
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	if err := checkOwned(filepath.Join(dir, "tailcat"), true, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := checkOwned(filepath.Join(dir, "tailcat", "t.sock"), false, 0o600); err != nil {
		t.Fatal(err)
	}
}

// listenPrivate refuses a directory or path it does not own as it expects, and changes nothing while refusing.
func TestListenPrivateLeavesOthersAlone(t *testing.T) {
	mode := func(path string) os.FileMode {
		info, err := os.Lstat(path)
		if err != nil {
			t.Fatal(err)
		}
		return info.Mode()
	}
	dir := shortDir(t)
	os.Mkdir(filepath.Join(dir, "wide"), 0o755)
	os.Chmod(filepath.Join(dir, "wide"), 0o755)
	os.Mkdir(filepath.Join(dir, "elsewhere"), 0o755)
	os.Chmod(filepath.Join(dir, "elsewhere"), 0o755)
	os.Symlink(filepath.Join(dir, "elsewhere"), filepath.Join(dir, "link"))
	for _, path := range []string{filepath.Join(dir, "wide", "t.sock"), filepath.Join(dir, "link", "t.sock")} {
		if listener, err := listenPrivate(path); err == nil {
			listener.Close()
			t.Fatalf("%s accepted", path)
		}
	}
	if mode(filepath.Join(dir, "wide")).Perm() != 0o755 || mode(filepath.Join(dir, "elsewhere")).Perm() != 0o755 {
		t.Fatal("a refused directory was changed")
	}
	if _, err := os.Lstat(filepath.Join(dir, "elsewhere", "t.sock")); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("a socket was created through a link")
	}

	private := filepath.Join(dir, "tailcat")
	if err := ensurePrivateDir(private); err != nil {
		t.Fatal(err)
	}
	os.WriteFile(filepath.Join(private, "file.sock"), []byte("keep"), 0o600)
	if listener, err := listenPrivate(filepath.Join(private, "file.sock")); err == nil {
		listener.Close()
		t.Fatal("a regular file at the socket path was replaced")
	}
	if content, err := os.ReadFile(filepath.Join(private, "file.sock")); err != nil || string(content) != "keep" {
		t.Fatalf("regular file after a refused start: %q %v", content, err)
	}
	live, err := net.Listen("unix", filepath.Join(private, "live.sock"))
	if err != nil {
		t.Fatal(err)
	}
	defer live.Close()
	if listener, err := listenPrivate(filepath.Join(private, "live.sock")); !errors.Is(err, errLiveSocket) {
		if listener != nil {
			listener.Close()
		}
		t.Fatalf("a live listener's path: %v", err)
	}
	go func() {
		if conn, err := live.Accept(); err == nil {
			conn.Close()
		}
	}()
	if conn, err := net.Dial("unix", filepath.Join(private, "live.sock")); err != nil {
		t.Fatalf("the live listener lost its path: %v", err)
	} else {
		conn.Close()
	}

	stale, err := net.ListenUnix("unix", &net.UnixAddr{Name: filepath.Join(private, "stale.sock"), Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	stale.SetUnlinkOnClose(false)
	stale.Close()
	listener, err := listenPrivate(filepath.Join(private, "stale.sock"))
	if err != nil {
		t.Fatalf("a stale socket was not replaced: %v", err)
	}
	listener.Close()
}

func TestConfigConfinesSockets(t *testing.T) {
	for _, path := range []string{"/tmp/t.sock", "../t.sock", "tailcat/../t.sock", "tailcat/a/t.sock", "t.sock",
		"tailcat//t.sock", "./tailcat/t.sock", "tailcat/.t.sock", "tailcat/", "tailcat/" + strings.Repeat("a", 65)} {
		for _, config := range []string{
			`{"v":1,"socket":"` + path + `","dns_socket":"tailcat/t.dns.sock"}`,
			`{"v":1,"socket":"tailcat/t.sock","dns_socket":"` + path + `"}`,
		} {
			if _, err := readConfig([]byte(config)); err == nil {
				t.Fatalf("accepted %s", config)
			}
		}
	}
	if _, err := readConfig([]byte(`{"v":1,"socket":"tailcat/t.sock","dns_socket":"tailcat/t.sock"}`)); err == nil {
		t.Fatal("accepted one path for both sockets")
	}
	// A socket name ending in .lock could be the other socket's lock file: refused in either order.
	for _, pair := range [][2]string{{"tailcat/t.sock", "tailcat/t.sock.lock"}, {"tailcat/t.sock.lock", "tailcat/t.sock"}, {"tailcat/a.lock", "tailcat/b.sock"}} {
		if _, err := readConfig([]byte(`{"v":1,"socket":"` + pair[0] + `","dns_socket":"` + pair[1] + `"}`)); err == nil {
			t.Fatalf("accepted %v", pair)
		}
	}
	if _, err := readConfig([]byte(`{"v":1,"socket":"tailcat/7-k3f9.sock","dns_socket":"tailcat/7-k3f9.dns.sock"}`)); err != nil {
		t.Fatal(err)
	}
}

// dnsAnswer builds the response to query; answers maps a question name and type to records. truncate sets TC
// and drops the records.
func dnsAnswer(query []byte, answers map[string][]netip.Addr, truncate bool) ([]byte, string) {
	var parser dnsmessage.Parser
	header, err := parser.Start(query)
	if err != nil {
		return nil, ""
	}
	question, err := parser.Question()
	if err != nil {
		return nil, ""
	}
	builder := dnsmessage.NewBuilder(nil, dnsmessage.Header{ID: header.ID, Response: true, RecursionAvailable: true, Truncated: truncate})
	builder.StartQuestions()
	builder.Question(question)
	builder.StartAnswers()
	resource := dnsmessage.ResourceHeader{Name: question.Name, Class: dnsmessage.ClassINET, TTL: 60}
	for _, address := range answers[question.Name.String()] {
		if truncate {
			break
		}
		if address.Is4() && question.Type == dnsmessage.TypeA {
			builder.AResource(resource, dnsmessage.AResource{A: address.As4()})
		} else if address.Is6() && question.Type == dnsmessage.TypeAAAA {
			builder.AAAAResource(resource, dnsmessage.AAAAResource{AAAA: address.As16()})
		}
	}
	response, _ := builder.Finish()
	return response, question.Name.String()
}

// serveDNSStream answers length-prefixed queries on listener and reports each question name.
func serveDNSStream(listener net.Listener, answers map[string][]netip.Addr, asked chan<- string) {
	for {
		conn, err := listener.Accept()
		if err != nil {
			return
		}
		go func() {
			defer conn.Close()
			for {
				var length uint16
				if binary.Read(conn, binary.BigEndian, &length) != nil {
					return
				}
				query := make([]byte, length)
				if _, err := io.ReadFull(conn, query); err != nil {
					return
				}
				response, name := dnsAnswer(query, answers, false)
				select {
				case asked <- "tcp " + name:
				default:
				}
				conn.Write(append(binary.BigEndian.AppendUint16(nil, uint16(len(response))), response...))
			}
		}()
	}
}

// The exit node's DNS answers multi-address names over TCP after a truncated UDP answer; exitLookup takes the
// first IPv4 address without net.Resolver, so no RFC 6724 route probe sockets are opened.
func TestExitDNSTruncatedAnswerUsesTCP(t *testing.T) {
	answers := map[string][]netip.Addr{
		"big.example.":    {netip.MustParseAddr("192.0.2.53"), netip.MustParseAddr("192.0.2.54"), netip.MustParseAddr("2001:db8::53")},
		"v6only.example.": {netip.MustParseAddr("2001:db8::53"), netip.MustParseAddr("2001:db8::54")},
	}
	for _, server := range []string{"1.1.1.1", "2606:4700:4700::1111"} {
		t.Run(server, func(t *testing.T) {
			asked := make(chan string, 16)
			udp, err := net.ListenPacket("udp", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			defer udp.Close()
			go func() {
				buffer := make([]byte, 1500)
				for {
					n, from, err := udp.ReadFrom(buffer)
					if err != nil {
						return
					}
					// Every answer that has records is too big for UDP here.
					response, name := dnsAnswer(buffer[:n], answers, false)
					if len(answers[name]) > 0 {
						response, _ = dnsAnswer(buffer[:n], answers, true)
					}
					asked <- "udp " + name
					udp.WriteTo(response, from)
				}
			}()
			tcp, err := net.Listen("tcp", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			defer tcp.Close()
			go serveDNSStream(tcp, answers, asked)

			tunnel := &fakeTunnel{tcpTarget: tcp.Addr().String(), udpTarget: udp.LocalAddr().String()}
			exchange := exitExchange(tunnel, netip.MustParseAddr(server))
			ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
			defer cancel()
			address, err := exitLookup(ctx, exchange, "big.example")
			if err != nil || address != netip.MustParseAddr("192.0.2.53") {
				t.Fatalf("big.example: %v %v", address, err)
			}
			// Both families are asked at once, each over UDP and then over TCP after the truncated answer.
			destination := netip.AddrPortFrom(netip.MustParseAddr(server), 53).String()
			seen := map[string]int{}
			for _, dial := range tunnel.recorded() {
				seen[dial]++
			}
			if len(seen) != 2 || seen["udp:"+destination] == 0 || seen["tcp:"+destination] == 0 {
				t.Fatalf("dials %v", tunnel.recorded())
			}
			lookup := func(ctx context.Context, name string) (netip.Addr, error) { return exitLookup(ctx, exchange, name) }
			s := &sidecar{tunnel: tunnel, exitNode: true, lookup: lookup}
			if _, address, err := s.target(ctx, "v6only.example"); err != nil || address != netip.MustParseAddr("2001:db8::53") {
				t.Fatalf("v6only.example: %v %v", address, err)
			}
			if _, _, err := s.target(ctx, "missing.example"); err == nil {
				t.Fatal("a name without addresses resolved")
			}
		})
	}
}

func installBootstrap(t *testing.T, dnsSocket string, ev *events) dnsExchange {
	t.Helper()
	preferGo, dial := net.DefaultResolver.PreferGo, net.DefaultResolver.Dial
	forward, fallback := dnscache.Get().Forward, dnscache.Get().LookupIPFallback
	t.Cleanup(func() {
		net.DefaultResolver.PreferGo, net.DefaultResolver.Dial = preferGo, dial
		dnscache.Get().Forward, dnscache.Get().LookupIPFallback = forward, fallback
	})
	return installResolvers(dnsSocket, ev)
}

// serveDNSSocket answers length-prefixed queries on a unix socket in a fresh directory and reports each name.
func serveDNSSocket(t *testing.T, answers map[string][]netip.Addr) (string, chan string) {
	t.Helper()
	dnsSocket := filepath.Join(shortDir(t), "dns.sock")
	listener, err := net.Listen("unix", dnsSocket)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { listener.Close() })
	asked := make(chan string, 64)
	go serveDNSStream(listener, answers, asked)
	return dnsSocket, asked
}

// The sidecar resolves names itself, once per name for both families, through the core's DNS endpoint; Go's
// resolver (net.DefaultResolver and dnscache) refuses every DNS question and never reaches the endpoint.
func TestSidecarResolvesNamesItself(t *testing.T) {
	dnsSocket, asked := serveDNSSocket(t, map[string][]netip.Addr{
		"relay.example.":   {netip.MustParseAddr("192.0.2.44"), netip.MustParseAddr("192.0.2.45"), netip.MustParseAddr("2001:db8::44"), netip.MustParseAddr("2001:db8::45")},
		"v6relay.example.": {netip.MustParseAddr("2001:db8::46"), netip.MustParseAddr("2001:db8::47")},
	})
	var out bytes.Buffer
	ev := &events{out: &out}
	dnscache.Get().LookupIPFallback = func(context.Context, string) ([]netip.Addr, error) { return nil, errors.New("fallback used") }
	bootstrap := installBootstrap(t, dnsSocket, ev)
	if dnscache.Get().LookupIPFallback != nil {
		t.Fatal("dnscache keeps a bootstrap fallback")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	for _, lookup := range []struct{ name, v4, v6 string }{
		{"relay.example", "192.0.2.44", "2001:db8::44"},
		{"v6relay.example", "invalid IP", "2001:db8::46"},
	} {
		v4, v6, err := lookupBoth(ctx, bootstrap, lookup.name)
		if err != nil || v4.String() != lookup.v4 || v6.String() != lookup.v6 {
			t.Fatalf("%s: %v %v %v", lookup.name, v4, v6, err)
		}
	}
	if _, _, err := lookupBoth(ctx, bootstrap, "relay.tailcat"); err == nil {
		t.Fatal("a .tailcat name was resolved")
	}
	for len(asked) > 0 {
		if name := <-asked; strings.HasSuffix(name, ".tailcat.") {
			t.Fatalf("the DNS endpoint was asked %q", name)
		}
	}

	for _, network := range []string{"ip", "ip4", "ip6"} {
		if addresses, err := net.DefaultResolver.LookupNetIP(ctx, network, "relay.example"); err == nil {
			t.Fatalf("net.DefaultResolver %s answered %v", network, addresses)
		}
	}
	if _, _, _, err := dnscache.Get().LookupIP(ctx, "relay.example"); err == nil {
		t.Fatal("dnscache answered")
	}
	if len(asked) != 0 {
		t.Fatal("Go's resolver reached the DNS endpoint")
	}
	if !strings.Contains(out.String(), `"code":"lookup_refused"`) {
		t.Fatalf("events %q", out.String())
	}

	os.Remove(dnsSocket)
	lookupBoth(ctx, bootstrap, "other.example")
	if !strings.Contains(out.String(), `"code":"dns_unavailable"`) {
		t.Fatalf("events %q", out.String())
	}
}

// testResolve answers like lookupBoth from a table; flaky.example's A query fails every other time.
func testResolve(flaky *atomic.Int32) resolveFunc {
	table := map[string][2]string{
		"dual.example":   {"192.0.2.10", "2001:db8::10"},
		"v4only.example": {"192.0.2.11", ""},
		"v6only.example": {"", "2001:db8::12"},
		"flaky.example":  {"192.0.2.13", "2001:db8::13"},
	}
	return func(_ context.Context, name string) (netip.Addr, netip.Addr, error) {
		entry, ok := table[name]
		if !ok {
			return netip.Addr{}, netip.Addr{}, errors.New("no such host")
		}
		if name == "flaky.example" && flaky.Add(1)%2 == 0 {
			entry[0] = ""
		}
		v4, _ := netip.ParseAddr(entry[0])
		v6, _ := netip.ParseAddr(entry[1])
		return v4, v6, nil
	}
}

// Relays named only by host get both families' addresses from one resolution per name, so the library dials
// numbers: a dual-stack relay keeps its IPv6 address for IPv6 dials, a missing family becomes "none", a name
// asked twice in one fill gets one consistent answer, and a name that does not resolve fails the fill.
func TestFillRelayAddresses(t *testing.T) {
	var flaky atomic.Int32
	node := func(host, v4, v6 string) *tailcfg.DERPNode {
		return &tailcfg.DERPNode{Name: host, HostName: host, IPv4: v4, IPv6: v6}
	}
	regions := []*tailcfg.DERPRegion{
		{RegionID: 900, Nodes: []*tailcfg.DERPNode{node("dual.example", "", ""), node("v4only.example", "", ""), node("v6only.example", "", "")}},
		{RegionID: 901, Nodes: []*tailcfg.DERPNode{node("flaky.example", "", ""), node("flaky.example", "", ""), node("dual.example", "203.0.113.1", ""), node("192.0.2.99", "", "")}},
		nil,
	}
	if err := fillRelayAddresses(context.Background(), testResolve(&flaky), regions); err != nil {
		t.Fatal(err)
	}
	var got []string
	for _, region := range regions[:2] {
		for _, n := range region.Nodes {
			got = append(got, n.HostName+" "+n.IPv4+" "+n.IPv6)
		}
	}
	want := []string{
		"dual.example 192.0.2.10 2001:db8::10", "v4only.example 192.0.2.11 none", "v6only.example none 2001:db8::12",
		"flaky.example 192.0.2.13 2001:db8::13", "flaky.example 192.0.2.13 2001:db8::13", "dual.example 203.0.113.1 2001:db8::10",
		"192.0.2.99 192.0.2.99 none",
	}
	if fmt.Sprint(got) != fmt.Sprint(want) {
		t.Fatalf("filled\n%v\nwant\n%v", got, want)
	}
	if flaky.Load() != 1 {
		t.Fatalf("flaky.example resolved %d times in one fill", flaky.Load())
	}
	missing := []*tailcfg.DERPRegion{{RegionID: 902, Nodes: []*tailcfg.DERPNode{node("missing.example", "", "")}}}
	if err := fillRelayAddresses(context.Background(), testResolve(&flaky), missing); err == nil {
		t.Fatal("an unresolvable relay was left for the library")
	}
}

// Names in the hosts file, two families included, never decide what the sidecar dials: its resolution asks only
// the DNS endpoint. Needs root to edit /etc/hosts for the test.
// addHostsEntries appends entries to /etc/hosts for the test and restores the file afterwards; it fails the test
// when either write fails or the entries are not in the file, so no hosts-file test passes without its fixture.
func addHostsEntries(t *testing.T, entries string) {
	t.Helper()
	original, err := os.ReadFile("/etc/hosts")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := os.WriteFile("/etc/hosts", original, 0o644); err != nil {
			t.Errorf("restoring /etc/hosts: %v", err)
		} else if restored, err := os.ReadFile("/etc/hosts"); err != nil || !bytes.Equal(restored, original) {
			t.Errorf("/etc/hosts not restored: %v", err)
		}
	})
	if err := os.WriteFile("/etc/hosts", append(append([]byte{}, original...), "\n"+entries...), 0o644); err != nil {
		t.Fatal(err)
	}
	if written, err := os.ReadFile("/etc/hosts"); err != nil || !bytes.Contains(written, []byte(entries)) {
		t.Fatalf("the hosts entries are not in /etc/hosts: %v", err)
	}
}

func TestOwnResolutionIgnoresTheHostsFile(t *testing.T) {
	if os.Getuid() != 0 {
		t.Skip("needs root to edit /etc/hosts")
	}
	addHostsEntries(t, "192.0.2.77 hosts.w1ab.test\n2001:db8::77 hosts.w1ab.test\n")
	dnsSocket, _ := serveDNSSocket(t, map[string][]netip.Addr{"hosts.w1ab.test.": {netip.MustParseAddr("192.0.2.88"), netip.MustParseAddr("2001:db8::88")}})
	bootstrap := installBootstrap(t, dnsSocket, &events{out: io.Discard})
	resolve := func(ctx context.Context, name string) (netip.Addr, netip.Addr, error) {
		return lookupBoth(ctx, bootstrap, name)
	}
	regions := []*tailcfg.DERPRegion{{RegionID: 900, Nodes: []*tailcfg.DERPNode{{Name: "h", HostName: "hosts.w1ab.test"}}}}
	if err := fillRelayAddresses(context.Background(), resolve, regions); err != nil {
		t.Fatal(err)
	}
	if n := regions[0].Nodes[0]; n.IPv4 != "192.0.2.88" || n.IPv6 != "2001:db8::88" {
		t.Fatalf("relay filled from the hosts file: %s %s", n.IPv4, n.IPv6)
	}
}

// The relay list the library fetches comes back with its relays' addresses filled in; a relay that cannot be
// resolved fails the fetch.
func TestRelayListTransport(t *testing.T) {
	list := `{"Regions":{"900":{"RegionID":900,"RegionCode":"x","Nodes":[{"Name":"900a","RegionID":900,"HostName":"dual.example"},{"Name":"900b","RegionID":900,"HostName":"other.example","IPv4":"203.0.113.5","IPv6":"2001:db8::5"}]}}}`
	var listMu sync.Mutex
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		listMu.Lock()
		defer listMu.Unlock()
		io.WriteString(w, list)
	}))
	defer server.Close()
	var flaky atomic.Int32
	client := &http.Client{Transport: &relayListTransport{base: http.DefaultTransport, resolve: testResolve(&flaky)}}
	response, err := client.Get(server.URL)
	if err != nil {
		t.Fatal(err)
	}
	var relays tailcfg.DERPMap
	err = json.NewDecoder(response.Body).Decode(&relays)
	response.Body.Close()
	if err != nil {
		t.Fatal(err)
	}
	nodes := relays.Regions[900].Nodes
	if nodes[0].IPv4 != "192.0.2.10" || nodes[0].IPv6 != "2001:db8::10" || nodes[1].IPv4 != "203.0.113.5" {
		t.Fatalf("relay list after the fill: %+v %+v", nodes[0], nodes[1])
	}
	listMu.Lock()
	list = strings.ReplaceAll(list, "dual.example", "missing.example")
	listMu.Unlock()
	if _, err := client.Get(server.URL); err == nil {
		t.Fatal("a relay list with an unresolvable relay was accepted")
	}
}

// The relay list host is dialed at a number the sidecar resolved, never by name.
func TestHTTPDialerDialsNumbers(t *testing.T) {
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	go func() {
		if conn, err := listener.Accept(); err == nil {
			conn.Close()
		}
	}()
	var asked []string
	settled := settledLookup("127.0.0.1", "")
	dialer := &httpDialer{lookup: func(ctx context.Context, name string) *familyLookup {
		asked = append(asked, name)
		return settled(ctx, name)
	}, dial: (&net.Dialer{}).DialContext}
	_, port, _ := net.SplitHostPort(listener.Addr().String())
	conn, err := dialer.dialHost(context.Background(), "tcp", net.JoinHostPort("list.example", port))
	if err != nil {
		t.Fatal(err)
	}
	if conn.RemoteAddr().String() != listener.Addr().String() || fmt.Sprint(asked) != "[list.example]" {
		t.Fatalf("dialed %v after resolving %v", conn.RemoteAddr(), asked)
	}
	conn.Close()
}

// TestBootstrapRealName resolves a real name through a DNS endpoint that forwards to a public resolver over TCP,
// as the core's endpoint does through Direct DNS. Set TAILCAT_TEST_NETWORK=1 to run it.
func TestBootstrapRealName(t *testing.T) {
	if os.Getenv("TAILCAT_TEST_NETWORK") == "" {
		t.Skip("set TAILCAT_TEST_NETWORK=1")
	}
	dnsSocket := filepath.Join(shortDir(t), "dns.sock")
	listener, err := net.Listen("unix", dnsSocket)
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			go func() {
				defer conn.Close()
				upstream, err := net.Dial("tcp", "1.1.1.1:53")
				if err != nil {
					return
				}
				defer upstream.Close()
				go io.Copy(upstream, conn)
				io.Copy(conn, upstream)
			}()
		}
	}()
	bootstrap := installBootstrap(t, dnsSocket, &events{out: io.Discard})
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if v4, v6, err := lookupBoth(ctx, bootstrap, "tailcat.dev"); err != nil || !v4.IsValid() && !v6.IsValid() {
		t.Fatalf("tailcat.dev: %v %v %v", v4, v6, err)
	}
}

func TestStatusResponder(t *testing.T) {
	var mu sync.Mutex
	result := &ipnstate.PingResult{DERPRegionCode: "nyc"}
	var failure error
	set := func(r *ipnstate.PingResult, err error) {
		mu.Lock()
		defer mu.Unlock()
		result, failure = r, err
	}
	tunnel := &fakeTunnel{ping: func(ctx context.Context) (*ipnstate.PingResult, error) {
		time.Sleep(200 * time.Millisecond)
		mu.Lock()
		defer mu.Unlock()
		return result, failure
	}}
	path := startSidecar(t, &sidecar{tunnel: tunnel})
	conn, reply := socksRequest(t, path, 1, statusName, 80)
	if reply != replySucceeded {
		t.Fatalf("reply %d", reply)
	}
	reader := bufio.NewReader(conn)
	// No relay label is printed, a region code or a label that is a host name alike.
	next := []*ipnstate.PingResult{{DERPRegionCode: "relayhost"}, {Endpoint: "192.0.2.1:41641"}}
	for _, want := range []string{"relay ", "relay ", "direct "} {
		started := time.Now()
		io.WriteString(conn, "GET / HTTP/1.1\r\nHost: status.tailcat\r\n\r\n")
		response, err := http.ReadResponse(reader, nil)
		if err != nil {
			t.Fatal(err)
		}
		got := response.Header.Get("X-Tailcat-Path") + " " + response.Header.Get("X-Tailcat-Relay")
		if response.StatusCode != http.StatusNoContent || got != want || time.Since(started) < 200*time.Millisecond {
			t.Fatalf("status %d %q after %v", response.StatusCode, got, time.Since(started))
		}
		if len(next) > 0 {
			set(next[0], nil)
			next = next[1:]
		}
	}
	set(nil, errors.New("no answer"))
	io.WriteString(conn, "GET / HTTP/1.1\r\nHost: status.tailcat\r\n\r\n")
	if rest, err := io.ReadAll(reader); err != nil || len(rest) != 0 {
		t.Fatalf("a failed ping answered %q %v", rest, err)
	}
}

// The up event names the path only, never a relay.
func TestUpEventNamesNoRelay(t *testing.T) {
	var out bytes.Buffer
	(&events{out: &out}).up("relay")
	if out.String() != `{"event":"up","path":"relay"}`+"\n" {
		t.Fatalf("event %q", out.String())
	}
}

// The status responder answers only a bodyless probe: a body, Expect: 100-continue, an oversized header or one
// that never ends closes the connection without a response and without a ping.
func TestStatusRefusesWhatItDoesNotAnswer(t *testing.T) {
	var pings atomic.Int32
	tunnel := &fakeTunnel{ping: func(context.Context) (*ipnstate.PingResult, error) {
		pings.Add(1)
		return &ipnstate.PingResult{Endpoint: "192.0.2.1:41641"}, nil
	}}
	path := startSidecar(t, &sidecar{tunnel: tunnel, limits: limits{handshake: time.Second, frame: time.Second, statusHeader: 300 * time.Millisecond}})
	for name, request := range map[string]string{
		"body":     "POST / HTTP/1.1\r\nHost: status.tailcat\r\nContent-Length: 5\r\n\r\nhello",
		"chunked":  "GET / HTTP/1.1\r\nHost: status.tailcat\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n",
		"expect":   "GET / HTTP/1.1\r\nHost: status.tailcat\r\nContent-Length: 0\r\nExpect: 100-continue\r\n\r\n",
		"big":      "GET / HTTP/1.1\r\nHost: status.tailcat\r\nX-Pad: " + strings.Repeat("a", 9000) + "\r\n\r\n",
		"unending": "GET / HTTP/1.1\r\nHost: status.tailcat\r\n",
	} {
		conn, reply := socksRequest(t, path, 1, statusName, 80)
		if reply != replySucceeded {
			t.Fatalf("%s: reply %d", name, reply)
		}
		io.WriteString(conn, request)
		conn.SetReadDeadline(time.Now().Add(3 * time.Second))
		answer, err := io.ReadAll(conn)
		if errors.Is(err, syscall.ECONNRESET) {
			err = nil
		}
		if err != nil || len(answer) != 0 {
			t.Fatalf("%s: answered %q %v", name, answer, err)
		}
	}
	if pings.Load() != 0 {
		t.Fatalf("%d pings for refused requests", pings.Load())
	}
	conn, _ := socksRequest(t, path, 1, statusName, 80)
	io.WriteString(conn, "GET / HTTP/1.1\r\nHost: status.tailcat\r\nUser-Agent: Go-http-client/1.1\r\nAccept-Encoding: gzip\r\n\r\n")
	if response, err := http.ReadResponse(bufio.NewReader(conn), nil); err != nil || response.StatusCode != http.StatusNoContent {
		t.Fatalf("the URL test's probe: %v", err)
	}
}

// The sidecar's clients of other sockets (the DNS endpoint, the protect server) connect only to a socket of its
// UID, never through a link or to another kind of file.
func TestDialOwnSocket(t *testing.T) {
	dir := shortDir(t)
	listener, err := net.Listen("unix", filepath.Join(dir, "real.sock"))
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	os.Symlink(filepath.Join(dir, "real.sock"), filepath.Join(dir, "link.sock"))
	os.WriteFile(filepath.Join(dir, "file.sock"), nil, 0o600)
	ctx := context.Background()
	for _, name := range []string{"link.sock", "file.sock", "missing.sock"} {
		if conn, err := dialOwnSocket(ctx, filepath.Join(dir, name)); err == nil {
			conn.Close()
			t.Fatalf("dialed %s", name)
		}
	}
	conn, err := dialOwnSocket(ctx, filepath.Join(dir, "real.sock"))
	if err != nil {
		t.Fatal(err)
	}
	conn.Close()
}

// longChain is asked.example -> c1 -> ... -> cN with an A record at cN, listed from the end of the chain.
func longChain(a, cname func(owner, value string) dnsmessage.Resource, n int) []dnsmessage.Resource {
	records := []dnsmessage.Resource{a(fmt.Sprintf("c%d.example.", n), "192.0.2.9")}
	for i := n; i >= 1; i-- {
		owner := "asked.example."
		if i > 1 {
			owner = fmt.Sprintf("c%d.example.", i-1)
		}
		records = append(records, cname(owner, fmt.Sprintf("c%d.example.", i)))
	}
	return records
}

// An answer counts only for the question asked: it must echo the name, type and class, and the address must
// belong to the name or to its CNAME chain, whatever the transaction ID says.
func TestFirstAddressChecksTheAnswer(t *testing.T) {
	a := func(owner, address string) dnsmessage.Resource {
		return dnsmessage.Resource{Header: dnsmessage.ResourceHeader{Name: dnsmessage.MustNewName(owner), Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET},
			Body: &dnsmessage.AResource{A: netip.MustParseAddr(address).As4()}}
	}
	cname := func(owner, target string) dnsmessage.Resource {
		return dnsmessage.Resource{Header: dnsmessage.ResourceHeader{Name: dnsmessage.MustNewName(owner), Type: dnsmessage.TypeCNAME, Class: dnsmessage.ClassINET},
			Body: &dnsmessage.CNAMEResource{CNAME: dnsmessage.MustNewName(target)}}
	}
	question := func(name string, qtype dnsmessage.Type, class dnsmessage.Class) dnsmessage.Question {
		return dnsmessage.Question{Name: dnsmessage.MustNewName(name), Type: qtype, Class: class}
	}
	for _, test := range []struct {
		name      string
		question  dnsmessage.Question
		answers   []dnsmessage.Resource
		want      string
		wantError bool
	}{
		{"direct", question("Asked.example.", dnsmessage.TypeA, dnsmessage.ClassINET), []dnsmessage.Resource{a("asked.example.", "192.0.2.1")}, "192.0.2.1", false},
		{"cname chain", question("asked.example.", dnsmessage.TypeA, dnsmessage.ClassINET),
			[]dnsmessage.Resource{a("target.example.", "192.0.2.3"), cname("mid.example.", "target.example."), cname("asked.example.", "mid.example.")}, "192.0.2.3", false},
		{"other question", question("other.example.", dnsmessage.TypeA, dnsmessage.ClassINET), []dnsmessage.Resource{a("other.example.", "192.0.2.2")}, "", true},
		{"other type", question("asked.example.", dnsmessage.TypeAAAA, dnsmessage.ClassINET), nil, "", true},
		{"other class", question("asked.example.", dnsmessage.TypeA, dnsmessage.ClassCHAOS), []dnsmessage.Resource{a("asked.example.", "192.0.2.1")}, "", true},
		{"unrelated record", question("asked.example.", dnsmessage.TypeA, dnsmessage.ClassINET), []dnsmessage.Resource{a("other.example.", "192.0.2.2")}, "invalid IP", false},
		{"unrelated cname", question("asked.example.", dnsmessage.TypeA, dnsmessage.ClassINET),
			[]dnsmessage.Resource{cname("other.example.", "target.example."), a("target.example.", "192.0.2.3")}, "invalid IP", false},
		{"cname loop", question("asked.example.", dnsmessage.TypeA, dnsmessage.ClassINET),
			[]dnsmessage.Resource{cname("asked.example.", "loop.example."), cname("loop.example.", "asked.example.")}, "invalid IP", false},
		{"long chain in reverse order", question("asked.example.", dnsmessage.TypeA, dnsmessage.ClassINET), longChain(a, cname, 200), "192.0.2.9", false},
	} {
		t.Run(test.name, func(t *testing.T) {
			exchange := func(_ context.Context, query []byte) ([]byte, error) {
				var request dnsmessage.Message
				if err := request.Unpack(query); err != nil {
					return nil, err
				}
				response := dnsmessage.Message{Header: dnsmessage.Header{ID: request.ID, Response: true, RecursionAvailable: true},
					Questions: []dnsmessage.Question{test.question}, Answers: test.answers}
				return response.Pack()
			}
			address, err := firstAddress(context.Background(), exchange, "asked.example", dnsmessage.TypeA)
			if (err != nil) != test.wantError || !test.wantError && address.String() != test.want {
				t.Fatalf("%v %v", address, err)
			}
		})
	}
}

// The 8 KiB header limit holds per request, counting bytes of a pipelined request that were already read with
// the one before: a request of exactly the limit is answered, one byte more is refused, pipelined or not.
func TestStatusHeaderLimitIsExact(t *testing.T) {
	var pings atomic.Int32
	tunnel := &fakeTunnel{ping: func(context.Context) (*ipnstate.PingResult, error) {
		pings.Add(1)
		return &ipnstate.PingResult{Endpoint: "192.0.2.1:41641"}, nil
	}}
	// An idle connection is closed after a second, so each case ends once the responder has had its say.
	path := startSidecar(t, &sidecar{tunnel: tunnel, limits: limits{handshake: time.Second, frame: time.Second, statusHeader: time.Second}})
	sized := func(size int) string {
		head := "GET / HTTP/1.1\r\nHost: status.tailcat\r\nX-Pad: "
		return head + strings.Repeat("a", size-len(head)-4) + "\r\n\r\n"
	}
	short := "GET / HTTP/1.1\r\nHost: status.tailcat\r\n\r\n"
	for _, test := range []struct {
		name    string
		write   string
		answers int
	}{
		{"exact", sized(maxStatusHeader), 1},
		{"one over", sized(maxStatusHeader + 1), 0},
		{"pipelined exact", short + sized(maxStatusHeader), 2},
		{"pipelined over", short + sized(maxStatusHeader+1), 1},
	} {
		conn, reply := socksRequest(t, path, 1, statusName, 80)
		if reply != replySucceeded {
			t.Fatalf("%s: reply %d", test.name, reply)
		}
		io.WriteString(conn, test.write)
		conn.SetReadDeadline(time.Now().Add(5 * time.Second))
		reader := bufio.NewReader(conn)
		answers := 0
		for {
			response, err := http.ReadResponse(reader, nil)
			if err != nil {
				break
			}
			response.Body.Close()
			answers++
		}
		if answers != test.answers {
			t.Fatalf("%s: %d answers, want %d", test.name, answers, test.answers)
		}
	}
}

// With a protect path set, a protect server that does not answer fails the relay list dial: protection is never
// silently off.
func TestHTTPDialFailsWithoutProtection(t *testing.T) {
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	p := &protector{path: filepath.Join(shortDir(t), "missing.sock"), ev: &events{out: io.Discard}, inodes: map[uint64]bool{}}
	dialer := &httpDialer{lookup: settledLookup("127.0.0.1", ""), dial: (&net.Dialer{Control: protectControl(p)}).DialContext}
	_, port, _ := net.SplitHostPort(listener.Addr().String())
	if conn, err := dialer.dialHost(context.Background(), "tcp", net.JoinHostPort("list.example", port)); err == nil || !errors.Is(err, errProtectRefused) {
		if conn != nil {
			conn.Close()
		}
		t.Fatalf("dial without an answering protect server: %v", err)
	}
}

// No relay list is reused: each fetch is fresh and goes through the address fill, so a list cached earlier (by
// tailcat's own cache or a file) never reaches the library, no revalidation keeps old DNS answers, and with the
// DNS endpoint unavailable a relay list naming relays only by host is not delivered at all, whatever the hosts
// file says (checked with a dual-family entry when running as root).
func TestRelayListIsNeverReused(t *testing.T) {
	var requests, conditional atomic.Int32
	list := `{"Regions":{"900":{"RegionID":900,"RegionCode":"x","Nodes":[{"Name":"900a","RegionID":900,"HostName":"dual.example"}]}}}`
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		if r.Header.Get("If-None-Match") != "" {
			conditional.Add(1)
			w.WriteHeader(http.StatusNotModified)
			return
		}
		w.Header().Set("Etag", `"v1"`)
		io.WriteString(w, list)
	}))
	defer server.Close()
	base := http.DefaultTransport
	var flaky atomic.Int32
	http.DefaultTransport = &relayListTransport{base: base, resolve: testResolve(&flaky)}
	defer func() { http.DefaultTransport = base }()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	for range 2 {
		relays, err := tailcat.FetchDERPMap(ctx, tailcat.DERPMapURL(server.URL), noRelayListCache{})
		if err != nil {
			t.Fatal(err)
		}
		if n := relays.Regions[900].Nodes[0]; n.IPv4 != "192.0.2.10" || n.IPv6 != "2001:db8::10" {
			t.Fatalf("delivered relay %+v", n)
		}
	}
	if requests.Load() != 2 || conditional.Load() != 0 {
		t.Fatalf("%d requests, %d revalidations", requests.Load(), conditional.Load())
	}

	if os.Getuid() == 0 {
		addHostsEntries(t, "192.0.2.77 dual.example\n2001:db8::77 dual.example\n")
	}
	bootstrap := installBootstrap(t, filepath.Join(shortDir(t), "missing.sock"), &events{out: io.Discard})
	http.DefaultTransport = &relayListTransport{base: base, resolve: func(ctx context.Context, name string) (netip.Addr, netip.Addr, error) {
		return lookupBoth(ctx, bootstrap, name)
	}}
	if relays, err := tailcat.FetchDERPMap(ctx, tailcat.DERPMapURL(server.URL), noRelayListCache{}); err == nil {
		t.Fatalf("a relay list was delivered without DNS: %+v", relays.Regions[900].Nodes[0])
	}
}

// answeringExchange answers A with 192.0.2.1 and AAAA with 2001:db8::1 for any name, except that the families in
// silent never answer until the caller gives up.
func answeringExchange(silent ...dnsmessage.Type) dnsExchange {
	return func(ctx context.Context, query []byte) ([]byte, error) {
		var request dnsmessage.Message
		if err := request.Unpack(query); err != nil {
			return nil, err
		}
		question := request.Questions[0]
		for _, qtype := range silent {
			if question.Type == qtype {
				<-ctx.Done()
				return nil, ctx.Err()
			}
		}
		response := dnsmessage.Message{Header: dnsmessage.Header{ID: request.ID, Response: true, RecursionAvailable: true}, Questions: request.Questions}
		header := dnsmessage.ResourceHeader{Name: question.Name, Type: question.Type, Class: dnsmessage.ClassINET}
		if question.Type == dnsmessage.TypeA {
			response.Answers = []dnsmessage.Resource{{Header: header, Body: &dnsmessage.AResource{A: [4]byte{192, 0, 2, 1}}}}
		} else {
			response.Answers = []dnsmessage.Resource{{Header: header, Body: &dnsmessage.AAAAResource{AAAA: netip.MustParseAddr("2001:db8::1").As16()}}}
		}
		return response.Pack()
	}
}

// A family that never answers costs at most familyGrace once the other family has answered, and the relay keeps
// the family that did answer; a node that already has a number keeps it when its name does not resolve at all.
func TestASilentFamilyKeepsTheOther(t *testing.T) {
	for _, test := range []struct {
		silent dnsmessage.Type
		v4, v6 string
	}{
		{dnsmessage.TypeAAAA, "192.0.2.1", "none"},
		{dnsmessage.TypeA, "none", "2001:db8::1"},
	} {
		exchange := answeringExchange(test.silent)
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		started := time.Now()
		regions := []*tailcfg.DERPRegion{{RegionID: 900, Nodes: []*tailcfg.DERPNode{{Name: "a", HostName: "relay.example"}}}}
		err := fillRelayAddresses(ctx, func(ctx context.Context, name string) (netip.Addr, netip.Addr, error) {
			return lookupBoth(ctx, exchange, name)
		}, regions)
		cancel()
		// The silent family is waited for within the lookup's half of the time, then counted as having none.
		if n := regions[0].Nodes[0]; err != nil || n.IPv4 != test.v4 || n.IPv6 != test.v6 || time.Since(started) > 2*time.Second {
			t.Fatalf("silent %v: %s %s %v after %v", test.silent, n.IPv4, n.IPv6, err, time.Since(started))
		}
	}

	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	silent := answeringExchange(dnsmessage.TypeA, dnsmessage.TypeAAAA)
	resolve := func(ctx context.Context, name string) (netip.Addr, netip.Addr, error) {
		return lookupBoth(ctx, silent, name)
	}
	regions := []*tailcfg.DERPRegion{{RegionID: 900, Nodes: []*tailcfg.DERPNode{{Name: "a", HostName: "relay.example", IPv4: "203.0.113.1"}}}}
	if err := fillRelayAddresses(ctx, resolve, regions); err != nil || regions[0].Nodes[0].IPv4 != "203.0.113.1" || regions[0].Nodes[0].IPv6 != "none" {
		t.Fatalf("a node with a number lost it: %+v %v", regions[0].Nodes[0], err)
	}
	exitCtx, exitCancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer exitCancel()
	started := time.Now()
	if address, err := exitLookup(exitCtx, answeringExchange(dnsmessage.TypeA), "relay.example"); err != nil || address != netip.MustParseAddr("2001:db8::1") || time.Since(started) > 1500*time.Millisecond {
		t.Fatalf("exit lookup with a silent A family: %v %v after %v", address, err, time.Since(started))
	}
}

// settledLookup is a lookup whose families have already answered with v4 and v6 ("" for none).
func settledLookup(v4, v6 string) lookupFunc {
	return func(context.Context, string) *familyLookup {
		lookup := &familyLookup{}
		for family, text := range []string{v4, v6} {
			lookup.families[family].done = make(chan struct{})
			lookup.families[family].address, _ = netip.ParseAddr(text)
			close(lookup.families[family].done)
		}
		return lookup
	}
}

// delayedExchange answers like answeringExchange, the AAAA question only after delay.
func delayedExchange(delay time.Duration) dnsExchange {
	answer := answeringExchange()
	return func(ctx context.Context, query []byte) ([]byte, error) {
		var request dnsmessage.Message
		if err := request.Unpack(query); err != nil {
			return nil, err
		}
		if request.Questions[0].Type == dnsmessage.TypeAAAA {
			select {
			case <-time.After(delay):
			case <-ctx.Done():
				return nil, ctx.Err()
			}
		}
		return answer(ctx, query)
	}
}

// A family that answers late is pending, not absent: with A prompt and a valid AAAA after 600 ms, a relay keeps
// both, and when only IPv6 is reachable the relay list host is dialed at the late IPv6 address once IPv4 fails.
func TestALateFamilyIsStillUsed(t *testing.T) {
	exchange := delayedExchange(600 * time.Millisecond)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	regions := []*tailcfg.DERPRegion{{RegionID: 900, Nodes: []*tailcfg.DERPNode{{Name: "a", HostName: "relay.example"}}}}
	if err := fillRelayAddresses(ctx, func(ctx context.Context, name string) (netip.Addr, netip.Addr, error) {
		return lookupBoth(ctx, exchange, name)
	}, regions); err != nil || regions[0].Nodes[0].IPv4 != "192.0.2.1" || regions[0].Nodes[0].IPv6 != "2001:db8::1" {
		t.Fatalf("relay with a late AAAA: %+v %v", regions[0].Nodes[0], err)
	}

	var dialed []string
	var mu sync.Mutex
	dialer := &httpDialer{
		lookup: func(ctx context.Context, name string) *familyLookup { return lookupFamilies(ctx, exchange, name) },
		dial: func(_ context.Context, _, address string) (net.Conn, error) {
			mu.Lock()
			dialed = append(dialed, address)
			mu.Unlock()
			if strings.HasPrefix(address, "192.0.2.1:") {
				return nil, errors.New("network is unreachable")
			}
			client, server := net.Pipe()
			server.Close()
			return client, nil
		},
	}
	conn, err := dialer.dialHost(ctx, "tcp", "list.example:443")
	if err != nil {
		t.Fatalf("only IPv6 reachable, its answer late: %v", err)
	}
	conn.Close()
	if fmt.Sprint(dialed) != "[192.0.2.1:443 [2001:db8::1]:443]" {
		t.Fatalf("dialed %v", dialed)
	}
}

// Each address of the relay list host gets its share of the dial's time: an IPv4 attempt that hangs is cut off at
// its own deadline (half of the time, as IPv6 is not known to be absent) and the IPv6 one still gets the rest.
func TestHTTPDialerSharesTheDeadline(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	started := time.Now()
	var v4Waited time.Duration
	var v4Err error
	var dialed []string
	dialer := &httpDialer{lookup: settledLookup("192.0.2.1", "2001:db8::1"), dial: func(attempt context.Context, _, address string) (net.Conn, error) {
		dialed = append(dialed, address)
		if strings.HasPrefix(address, "192.0.2.1:") {
			<-attempt.Done() // the IPv4 address never answers: this attempt ends only at its deadline
			v4Waited, v4Err = time.Since(started), attempt.Err()
			return nil, attempt.Err()
		}
		client, server := net.Pipe()
		server.Close()
		return client, nil
	}}
	conn, err := dialer.dialHost(ctx, "tcp", "list.example:443")
	if err != nil {
		t.Fatalf("the IPv6 address got no time: %v", err)
	}
	conn.Close()
	if !errors.Is(v4Err, context.DeadlineExceeded) || v4Waited < 900*time.Millisecond || v4Waited > 1200*time.Millisecond || ctx.Err() != nil {
		t.Fatalf("IPv4 attempt ended %v after %v; the dial's context: %v", v4Err, v4Waited, ctx.Err())
	}
	if fmt.Sprint(dialed) != "[192.0.2.1:443 [2001:db8::1]:443]" {
		t.Fatalf("dialed %v", dialed)
	}
}

// A relay with a known number looks up its other family only within a short bound of its own: with both families
// silent the fill returns with most of the caller's time left for the dial.
func TestKnownRelayAddressKeepsTheDialBudget(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	silent := answeringExchange(dnsmessage.TypeA, dnsmessage.TypeAAAA)
	resolve := func(ctx context.Context, name string) (netip.Addr, netip.Addr, error) {
		return lookupBoth(ctx, silent, name)
	}
	regions := []*tailcfg.DERPRegion{{RegionID: 900, Nodes: []*tailcfg.DERPNode{{Name: "a", HostName: "relay.example", IPv4: "203.0.113.1"}}}}
	if err := fillRelayAddresses(ctx, resolve, regions); err != nil {
		t.Fatal(err)
	}
	deadline, _ := ctx.Deadline()
	if left := time.Until(deadline); ctx.Err() != nil || left < 2500*time.Millisecond {
		t.Fatalf("the optional lookup left %v of the dial's time", left)
	}
	if n := regions[0].Nodes[0]; n.IPv4 != "203.0.113.1" || n.IPv6 != "none" {
		t.Fatalf("relay %+v", n)
	}
}

// An answer that arrived counts even when the lookup's time has run out by the time it is read.
func TestAnArrivedAnswerWinsOverTheDeadline(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	lookup := settledLookup("192.0.2.1", "2001:db8::1")(ctx, "relay.example")
	cancel()
	for range 100 {
		if address, err := lookup.get(ctx, familyV6); err != nil || address != netip.MustParseAddr("2001:db8::1") {
			t.Fatalf("%v %v", address, err)
		}
	}
}
