package main

import (
	"bufio"
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/tailscale/tailcat"
	"golang.org/x/sys/unix"
	"tailscale.com/envknob"
	"tailscale.com/types/key"
)

// The test binary doubles as the sidecar (LIBTAILCAT_TEST_MODE=main) and as small helpers run in other processes.
func TestMain(m *testing.M) {
	switch os.Getenv("LIBTAILCAT_TEST_MODE") {
	case "main":
		// As the Android build sets it, without its other differences.
		interfacesRequired = os.Getenv("LIBTAILCAT_TEST_INTERFACES") == "required"
		os.Args = []string{os.Args[0], "run"}
		main()
	case "dial":
		helperDial(os.Getenv("LIBTAILCAT_TEST_SOCKET"))
		return
	case "env":
		var knobs bytes.Buffer
		envknob.LogCurrent(func(format string, args ...any) { fmt.Fprintf(&knobs, format, args...) })
		fmt.Printf("knobs=%q https_proxy=%q ts=%q\n", knobs.String(), os.Getenv("HTTPS_PROXY"), os.Getenv("TS_DEBUG_ALWAYS_USE_DERP"))
		return
	}
	os.Exit(m.Run())
}

// helperDial connects to the socket, offers SOCKS5 and prints what came back.
func helperDial(path string) {
	conn, err := net.Dial("unix", path)
	if errors.Is(err, syscall.EACCES) {
		fmt.Print("eacces")
		return
	}
	if err != nil {
		fmt.Print("error: ", err)
		return
	}
	defer conn.Close()
	conn.SetDeadline(time.Now().Add(5 * time.Second))
	conn.Write([]byte{5, 1, 0})
	answer, err := io.ReadAll(conn)
	if errors.Is(err, syscall.ECONNRESET) {
		err = nil // a unix socket closed with unread data resets its peer
	}
	fmt.Printf("closed:%d:%v", len(answer), err)
}

func fictionalAddress(t *testing.T, disco bool) string {
	t.Helper()
	info := tailcat.ConnInfo{ServerPublic: tailcat.NodePublic{NodePublic: key.NewNode().Public()}, PresharedKey: tailcat.NewPresharedKey(), RegionID: 1}
	if disco {
		info.ServerDiscoPublic = tailcat.DiscoPublic{DiscoPublic: key.NewDisco().Public()}
	}
	return string(info.Addr())
}

type child struct {
	cmd    *exec.Cmd
	stdin  io.WriteCloser
	lines  chan map[string]any
	stderr bytes.Buffer
	exited chan error
}

func (c *child) next(t *testing.T) map[string]any {
	t.Helper()
	select {
	case event, ok := <-c.lines:
		if !ok {
			t.Fatal("stdout closed")
		}
		return event
	case <-time.After(10 * time.Second):
		t.Fatal("no event")
	}
	return nil
}

func (c *child) wait(t *testing.T) int {
	t.Helper()
	select {
	case <-c.exited:
	case <-time.After(10 * time.Second):
		t.Fatal("still running")
	}
	return c.cmd.ProcessState.ExitCode()
}

// startChild runs the sidecar in dir with the config line and the extra environment variables env.
func startChild(t *testing.T, dir string, config map[string]any, env ...string) *child {
	t.Helper()
	c := &child{cmd: exec.Command(os.Args[0]), lines: make(chan map[string]any, 16), exited: make(chan error, 1)}
	c.cmd.Dir = dir
	c.cmd.Env = append(append(os.Environ(), "LIBTAILCAT_TEST_MODE=main"), env...)
	c.cmd.Stderr = &c.stderr
	c.stdin, _ = c.cmd.StdinPipe()
	stdout, _ := c.cmd.StdoutPipe()
	if err := c.cmd.Start(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.cmd.Process.Kill() })
	go func() {
		lines := bufio.NewScanner(stdout)
		for lines.Scan() {
			var event map[string]any
			if err := json.Unmarshal(lines.Bytes(), &event); err != nil || event["event"] == nil {
				t.Errorf("not an event on stdout: %q", lines.Text())
			}
			c.lines <- event
		}
		close(c.lines)
		c.exited <- c.cmd.Wait()
	}()
	line, _ := json.Marshal(config)
	c.stdin.Write(append(line, '\n'))
	return c
}

func baseConfig(t *testing.T) map[string]any {
	return map[string]any{"v": 1, "address": fictionalAddress(t, true), "socket": "tailcat/7-test.sock", "dns_socket": "tailcat/7-test.dns.sock"}
}

func TestRunLifecycle(t *testing.T) {
	dir := shortDir(t)
	c := startChild(t, dir, baseConfig(t))
	if event := c.next(t); event["event"] != "listening" {
		t.Fatalf("first event %v", event)
	}
	if err := checkOwned(filepath.Join(dir, "tailcat", "7-test.sock"), false, 0o600); err != nil {
		t.Fatal(err)
	}
	io.WriteString(c.stdin, "not a command\n{\"cmd\":\"audit\"}\n")
	if event := c.next(t); event["event"] != "audit" || event["inet"] == nil || event["unprotected"] == nil || event["oversize"] != 0.0 {
		t.Fatalf("audit %v", event)
	}
	c.stdin.Close()
	if code := c.wait(t); code != exitStop {
		t.Fatalf("exit %d", code)
	}
	if c.stderr.Len() != 0 {
		t.Fatalf("stderr %q", c.stderr.String())
	}
	if _, err := os.Lstat(filepath.Join(dir, "tailcat", "7-test.sock")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("socket left after stop: %v", err)
	}
	// The generation lock file stays, so the next generation locks the same inode.
	if _, err := os.Lstat(filepath.Join(dir, "tailcat", "7-test.sock.lock")); err != nil {
		t.Fatalf("lock file after stop: %v", err)
	}
}

// An oversized stdin command is reported and skipped; the sidecar keeps running and serving requests.
func TestRunSkipsAnOversizedCommand(t *testing.T) {
	c := startChild(t, shortDir(t), baseConfig(t))
	if event := c.next(t); event["event"] != "listening" {
		t.Fatalf("event %v", event)
	}
	io.WriteString(c.stdin, strings.Repeat("x", 100<<10)+"\n{\"cmd\":\"audit\"}\n")
	if event := c.next(t); event["event"] != "error" || event["code"] != "command_too_long" {
		t.Fatalf("event %v", event)
	}
	if event := c.next(t); event["event"] != "audit" {
		t.Fatalf("event %v", event)
	}
	c.stdin.Close()
	if code := c.wait(t); code != exitStop {
		t.Fatalf("exit %d", code)
	}
}

func TestReadLine(t *testing.T) {
	reader := bufio.NewReaderSize(strings.NewReader("short\n"+strings.Repeat("y", 50)+"\nlast"), 16)
	for _, want := range []struct {
		line    string
		tooLong bool
	}{{"short", false}, {"", true}, {"last", false}} {
		line, tooLong, err := readLine(reader, 20)
		if err != nil || string(line) != want.line || tooLong != want.tooLong {
			t.Fatalf("readLine: %q %v %v, want %q %v", line, tooLong, err, want.line, want.tooLong)
		}
	}
	if _, _, err := readLine(reader, 20); err != io.EOF {
		t.Fatalf("at the end: %v", err)
	}
	// Exactly at the limit with or without a newline is a line; one byte more is too long either way.
	for input, tooLong := range map[string]bool{
		strings.Repeat("z", 20) + "\n": false, strings.Repeat("z", 20): false,
		strings.Repeat("z", 21) + "\n": true, strings.Repeat("z", 21): true,
	} {
		line, gotTooLong, err := readLine(bufio.NewReaderSize(strings.NewReader(input), 16), 20)
		if err != nil || gotTooLong != tooLong || !tooLong && len(line) != 20 {
			t.Fatalf("%d bytes: %q %v %v", len(input), line, gotTooLong, err)
		}
	}
}

func TestRunRejectsBadConfig(t *testing.T) {
	for _, config := range []map[string]any{
		{"v": 2, "socket": "tailcat/a.sock", "dns_socket": "tailcat/a.dns.sock"},
		{"v": 1, "dns_socket": "tailcat/a.dns.sock"},
		{"v": 1, "socket": "tailcat/a.sock", "dns_socket": "tailcat/a.dns.sock", "exit_dns": "dns.example"},
		{"v": 1, "socket": "tailcat/a.sock", "dns_socket": "tailcat/a.dns.sock", "client_key": "nodekey:00"},
		{"v": 1, "socket": "tailcat/a.sock", "dns_socket": "tailcat/a.dns.sock", "client_key": testClientKey, "lock_file": "tailcat-locks/key"},
		{"v": 1, "socket": "tailcat/a.sock", "dns_socket": "tailcat/a.dns.sock", "lock_file": "tailcat/b.sock.lock"},
		{"v": 1, "socket": "tailcat/a.sock", "dns_socket": "tailcat/a.dns.sock", "lock_file": ""},
		{"v": 1, "socket": "tailcat/a.sock", "dns_socket": "tailcat/a.dns.sock", "lock_file": nil},
		{"v": 1, "socket": "tailcat/a.sock", "dns_socket": "tailcat/a.dns.sock", "Lock_File": nil},
	} {
		c := startChild(t, shortDir(t), config)
		if code := c.wait(t); code != exitConfig {
			t.Fatalf("%v: exit %d", config, code)
		}
	}
	// A path outside the socket directory is refused before anything touches it.
	dir := shortDir(t)
	victim := filepath.Join(dir, "victim")
	os.WriteFile(victim, []byte("keep"), 0o644)
	config := baseConfig(t)
	config["socket"] = victim
	if code := startChild(t, dir, config).wait(t); code != exitConfig {
		t.Fatalf("exit %d", code)
	}
	if content, err := os.ReadFile(victim); err != nil || string(content) != "keep" {
		t.Fatalf("victim after a refused start: %q %v", content, err)
	}
	if _, err := os.Lstat(filepath.Join(dir, "tailcat")); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("a refused start created the socket directory")
	}
}

func TestRunAddressErrorsKeepListening(t *testing.T) {
	for address, code := range map[string]string{"tcEXAMPLEonlyNOTaREALaddress": "address_invalid", fictionalAddress(t, false): "address_legacy"} {
		config := baseConfig(t)
		config["address"] = address
		c := startChild(t, shortDir(t), config)
		if event := c.next(t); event["event"] != "error" || event["code"] != code {
			t.Fatalf("event %v, want %s", event, code)
		}
		if event := c.next(t); event["event"] != "listening" {
			t.Fatalf("event %v", event)
		}
		c.stdin.Close()
		c.wait(t)
		if c.stderr.Len() != 0 {
			t.Fatalf("stderr %q", c.stderr.String())
		}
	}
}

// A protect path that is set but empty refuses the start: protection is off only without any protect path.
func TestRunRefusesAnEmptyProtectPath(t *testing.T) {
	dir := shortDir(t)
	c := &child{cmd: exec.Command(os.Args[0], "run"), exited: make(chan error, 1)}
	c.cmd.Dir = dir
	c.cmd.Env = append(os.Environ(), "LIBTAILCAT_TEST_MODE=main", "TAILCAT_PROTECT_PATH=")
	line, _ := json.Marshal(baseConfig(t))
	c.cmd.Stdin = bytes.NewReader(append(line, '\n'))
	err := c.cmd.Run()
	if code := c.cmd.ProcessState.ExitCode(); code != exitConfig {
		t.Fatalf("exit %d %v", code, err)
	}
	if _, err := os.Lstat(filepath.Join(dir, "tailcat")); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("a refused start created the socket directory")
	}
}

// The Android build refuses a run without any protect path (here through the same switch the build sets) before
// touching anything.
func TestRunRequiresAProtectPathOnAndroid(t *testing.T) {
	protectPathRequired = true
	defer func() { protectPathRequired = false }()
	t.Setenv("TAILCAT_PROTECT_PATH", "")
	os.Unsetenv("TAILCAT_PROTECT_PATH")
	dir := shortDir(t)
	t.Chdir(dir)
	line, _ := json.Marshal(baseConfig(t))
	if code := run(bytes.NewReader(append(line, '\n')), io.Discard); code != exitConfig {
		t.Fatalf("exit %d", code)
	}
	if entries, _ := os.ReadDir(dir); len(entries) != 0 {
		t.Fatal("a refused start changed its directory")
	}
}

func TestRunExitAfter(t *testing.T) {
	config := baseConfig(t)
	config["diag"] = map[string]any{"exit_after_ms": 300}
	c := startChild(t, shortDir(t), config)
	if code := c.wait(t); code != exitCrash {
		t.Fatalf("exit %d", code)
	}
}

func posixLock(t *testing.T, path string) (*os.File, error) {
	t.Helper()
	file, err := os.OpenFile(path, os.O_RDWR|os.O_CREATE, 0o600)
	if err != nil {
		t.Fatal(err)
	}
	whole := unix.Flock_t{Type: unix.F_WRLCK, Whence: io.SeekStart}
	if err := unix.FcntlFlock(file.Fd(), unix.F_SETLK, &whole); err != nil {
		file.Close()
		return nil, err
	}
	return file, nil
}

// testClientKey is a fictional saved device key.
var testClientKey = "privkey:" + strings.Repeat("1", 64)

// testIdentityLock is the identity lock the sidecar derives for testClientKey, relative to its directory.
func testIdentityLock(t *testing.T) string {
	t.Helper()
	var private key.NodePrivate
	if err := private.UnmarshalText([]byte(testClientKey)); err != nil {
		t.Fatal(err)
	}
	return identityLockPath(private.Public())
}

func TestIdentityLockPath(t *testing.T) {
	var private key.NodePrivate
	private.UnmarshalText([]byte(testClientKey))
	raw := private.Public().Raw32()
	sum := sha256.Sum256(raw[:])
	if got, want := identityLockPath(private.Public()), "tailcat-locks/id-"+hex.EncodeToString(sum[:16])+".lock"; got != want {
		t.Fatalf("%s, want %s", got, want)
	}
}

// A lock directory others could write is refused and left as it is.
func TestRunRefusesAWritableLockDirectory(t *testing.T) {
	dir := shortDir(t)
	os.Mkdir(filepath.Join(dir, "tailcat-locks"), 0o777)
	os.Chmod(filepath.Join(dir, "tailcat-locks"), 0o777)
	config := baseConfig(t)
	config["client_key"] = testClientKey
	if code := startChild(t, dir, config).wait(t); code != exitConfig {
		t.Fatalf("exit %d", code)
	}
	if info, err := os.Lstat(filepath.Join(dir, "tailcat-locks")); err != nil || info.Mode().Perm() != 0o777 {
		t.Fatalf("lock directory after a refused start: %v %v", info.Mode(), err)
	}
	if entries, _ := os.ReadDir(filepath.Join(dir, "tailcat-locks")); len(entries) != 0 {
		t.Fatal("a lock file was created in a writable directory")
	}
}

// One saved key under two socket names: the second child finds the key's lease busy.
func TestRunSameKeyDifferentSocket(t *testing.T) {
	dir := shortDir(t)
	config := baseConfig(t)
	config["client_key"] = testClientKey
	first := startChild(t, dir, config)
	if event := first.next(t); event["event"] != "listening" {
		t.Fatalf("first: %v", event)
	}
	second := baseConfig(t)
	second["client_key"], second["socket"], second["dns_socket"] = testClientKey, "tailcat/8-test.sock", "tailcat/8-test.dns.sock"
	c := startChild(t, dir, second)
	if event := c.next(t); event["code"] != "key_busy" {
		t.Fatalf("second: %v", event)
	}
	if code := c.wait(t); code != exitKeyBusy {
		t.Fatalf("second exit %d", code)
	}
	first.stdin.Close()
	first.wait(t)
}

// A waiter that already opened the lock file and a newcomer that arrives during a clean handover lock the same
// inode, so only one of them runs.
func TestRunCleanHandoverKeepsOneGeneration(t *testing.T) {
	dir := shortDir(t)
	config := baseConfig(t)
	first := startChild(t, dir, config)
	if event := first.next(t); event["event"] != "listening" {
		t.Fatalf("first: %v", event)
	}
	lock := filepath.Join(dir, "tailcat", "7-test.sock.lock")
	before, err := os.Stat(lock)
	if err != nil {
		t.Fatal(err)
	}
	waiter := startChild(t, dir, config)
	time.Sleep(300 * time.Millisecond) // the waiter is polling the lock
	first.stdin.Close()
	first.wait(t)
	newcomer := startChild(t, dir, config)
	listening, busy := 0, 0
	for _, c := range []*child{waiter, newcomer} {
		switch event := c.next(t); {
		case event["event"] == "listening":
			listening++
		case event["code"] == "key_busy":
			busy++
			c.wait(t)
		default:
			t.Fatalf("event %v", event)
		}
	}
	if listening != 1 || busy != 1 {
		t.Fatalf("%d generations listening, %d busy", listening, busy)
	}
	after, err := os.Stat(lock)
	if err != nil || !os.SameFile(before, after) {
		t.Fatalf("the lock file was replaced: %v", err)
	}
}

// Binders of one socket path are serialized by its path lock whatever their identities: a start that finds the
// lock held neither removes the socket left there nor binds, and a second identity cannot take a live child's path.
func TestRunSerializesBindersOfOneSocketPath(t *testing.T) {
	dir := shortDir(t)
	if err := ensurePrivateDir(filepath.Join(dir, "tailcat")); err != nil {
		t.Fatal(err)
	}
	socket := filepath.Join(dir, "tailcat", "7-test.sock")
	stale, err := net.ListenUnix("unix", &net.UnixAddr{Name: socket, Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	stale.SetUnlinkOnClose(false)
	stale.Close()
	held, err := posixLock(t, socket+".lock")
	if err != nil {
		t.Fatal(err)
	}
	config := baseConfig(t)
	config["client_key"] = testClientKey
	c := startChild(t, dir, config)
	if event := c.next(t); event["code"] != "socket_busy" {
		t.Fatalf("event %v", event)
	}
	if code := c.wait(t); code != exitKeyBusy {
		t.Fatalf("exit %d", code)
	}
	if info, err := os.Lstat(socket); err != nil || info.Mode()&os.ModeSocket == 0 {
		t.Fatalf("the stale socket was touched without the path lock: %v", err)
	}
	held.Close()

	winner := startChild(t, dir, config)
	if event := winner.next(t); event["event"] != "listening" {
		t.Fatalf("winner: %v", event)
	}
	other := baseConfig(t)
	other["client_key"] = "privkey:" + strings.Repeat("2", 64)
	loser := startChild(t, dir, other)
	if event := loser.next(t); event["code"] != "socket_busy" {
		t.Fatalf("loser: %v", event)
	}
	loser.wait(t)
	conn, err := net.Dial("unix", socket)
	if err != nil {
		t.Fatalf("the winner lost its socket: %v", err)
	}
	conn.Close()
	winner.stdin.Close()
	winner.wait(t)
}

func TestRunKeyBusy(t *testing.T) {
	dir := shortDir(t)
	os.Mkdir(filepath.Join(dir, "tailcat-locks"), 0o700)
	held, err := posixLock(t, filepath.Join(dir, testIdentityLock(t)))
	if err != nil {
		t.Fatal(err)
	}
	defer held.Close()
	config := baseConfig(t)
	config["client_key"] = testClientKey
	c := startChild(t, dir, config)
	if event := c.next(t); event["event"] != "error" || event["code"] != "key_busy" {
		t.Fatalf("event %v", event)
	}
	if code := c.wait(t); code != exitKeyBusy {
		t.Fatalf("exit %d", code)
	}
	if _, err := os.Lstat(filepath.Join(dir, "tailcat", "7-test.sock")); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("a busy child created its socket")
	}
}

func TestRunLockEndsWithTheChild(t *testing.T) {
	dir := shortDir(t)
	config := baseConfig(t)
	config["client_key"] = testClientKey
	for generation := range 2 {
		c := startChild(t, dir, config)
		if event := c.next(t); event["event"] != "listening" {
			t.Fatalf("generation %d: %v", generation, event)
		}
		if _, err := posixLock(t, filepath.Join(dir, testIdentityLock(t))); !errors.Is(err, unix.EAGAIN) && !errors.Is(err, unix.EACCES) {
			t.Fatalf("the child's lock is not visible to POSIX locks: %v", err)
		}
		c.cmd.Process.Signal(syscall.SIGKILL)
		c.wait(t)
		// SIGKILL leaves the socket behind; the next generation removes it once it holds the lock.
		if _, err := os.Lstat(filepath.Join(dir, "tailcat", "7-test.sock")); err != nil {
			t.Fatal(err)
		}
		free, err := posixLock(t, filepath.Join(dir, testIdentityLock(t)))
		if err != nil {
			t.Fatalf("lock still held after SIGKILL: %v", err)
		}
		free.Close()
	}
}

func TestCleanEnvironment(t *testing.T) {
	cmd := exec.Command(os.Args[0])
	cmd.Env = append(os.Environ(), "LIBTAILCAT_TEST_MODE=env", "TS_DEBUG_ALWAYS_USE_DERP=true", "HTTPS_PROXY=http://192.0.2.9:3128")
	out, err := cmd.Output()
	if err != nil {
		t.Fatal(err)
	}
	if string(out) != "knobs=\"\" https_proxy=\"\" ts=\"\"\n" {
		t.Fatalf("child saw %s", out)
	}
}

// TestPeerCredentials runs a client under a second UID: the socket mode keeps it out, and with the modes
// widened (a traversable test-only parent, a 0666 socket) the peer check still closes before any byte.
func TestPeerCredentials(t *testing.T) {
	if os.Getuid() != 0 {
		t.Skip("needs root to run a client as another UID")
	}
	dir := shortDir(t)
	os.Chmod(dir, 0o755)
	helper := filepath.Join(dir, "helper")
	binary, err := os.ReadFile(os.Args[0])
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(helper, binary, 0o755); err != nil {
		t.Fatal(err)
	}
	dial := func(path string) string {
		cmd := exec.Command(helper)
		cmd.Env = []string{"LIBTAILCAT_TEST_MODE=dial", "LIBTAILCAT_TEST_SOCKET=" + path}
		cmd.SysProcAttr = &syscall.SysProcAttr{Credential: &syscall.Credential{Uid: 65534, Gid: 65534}}
		out, err := cmd.Output()
		if err != nil {
			t.Fatal(err)
		}
		return string(out)
	}
	s := &sidecar{tunnel: &fakeTunnel{}, ev: &events{out: io.Discard}}
	for _, test := range []struct {
		name          string
		dirMode, mode os.FileMode
		want          string
	}{
		{"private modes", 0o700, 0o600, "eacces"},
		{"widened modes", 0o711, 0o666, "closed:0:<nil>"},
	} {
		t.Run(test.name, func(t *testing.T) {
			socketDirMode, socketMode = test.dirMode, test.mode
			defer func() { socketDirMode, socketMode = 0o700, 0o600 }()
			path := filepath.Join(dir, test.name, "t.sock")
			listener, err := listenPrivate(path)
			if err != nil {
				t.Fatal(err)
			}
			defer listener.Close()
			go s.serve(listener)
			if got := dial(path); got != test.want {
				t.Fatalf("second UID got %q, want %q", got, test.want)
			}
		})
	}
}

func TestTools(t *testing.T) {
	tool := func(name, input string) map[string]any {
		var out bytes.Buffer
		if code := runTool(name, strings.NewReader(input), &out); code != exitStop {
			t.Fatalf("%s exit %d", name, code)
		}
		if input != "" && strings.Contains(out.String(), strings.TrimSpace(input)) {
			t.Fatalf("%s echoed its input", name)
		}
		var answer map[string]any
		if err := json.Unmarshal(out.Bytes(), &answer); err != nil {
			t.Fatal(err)
		}
		return answer
	}
	generated := tool("genkey", "")
	private, _ := generated["private"].(string)
	public, _ := generated["public"].(string)
	if !strings.HasPrefix(private, "privkey:") || len(private) != 72 || !strings.HasPrefix(public, "nodekey:") || len(public) != 72 {
		t.Fatalf("genkey %v", generated)
	}
	if derived := tool("pubkey", private+"\n"); derived["public"] != public {
		t.Fatalf("pubkey %v", derived)
	}
	for _, input := range []string{"nodekey:" + strings.Repeat("0", 64), "privkey:zz", ""} {
		if answer := tool("pubkey", input); answer["ok"] != false || answer["code"] != "malformed" {
			t.Fatalf("pubkey %q: %v", input, answer)
		}
	}
	for input, want := range map[string]string{
		fictionalAddress(t, true):        `map[hybrid:false ok:true psk:true relay:default]`,
		fictionalAddress(t, false):       `map[code:legacy ok:false]`,
		"hello":                          `map[code:not_tailcat ok:false]`,
		"tc!!!!":                         `map[code:malformed ok:false]`,
		"tc" + strings.Repeat("A", 2100): `map[code:malformed ok:false]`,
		"tcEXAMPLEonlyNOTaREALaddress\n": `map[code:malformed ok:false]`,
	} {
		if answer := fmt.Sprint(tool("parse", input)); answer != want {
			t.Fatalf("parse: %s, want %s", answer, want)
		}
	}
}
