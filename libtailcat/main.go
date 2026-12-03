// Command libtailcat is NekoBox's Tailcat sidecar: one tailcat client behind a SOCKS5 server on a private unix
// socket. The contract with the app (commands, stdin config, events, exit codes) is described in README.md.
package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/netip"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/tailscale/tailcat"
	"golang.org/x/sys/unix"
	"tailscale.com/envknob"
	"tailscale.com/types/key"
	"tailscale.com/types/logger"

	_ "libtailcat/cleanenv"
)

const (
	exitStop         = 0
	exitCrash        = 1 // also the early exit that diag.exit_after_ms asks for
	exitConfig       = 2 // cannot listen or config unreadable: the supervisor does not restart
	exitKeyBusy      = 3
	lockWait         = 3 * time.Second
	defaultExitDNS   = "1.1.1.1"
	maxConfigLength  = 64 << 10
	maxCommandLength = 64 << 10
	lockDir          = "tailcat-locks" // the app's identity leases
)

type config struct {
	V          int    `json:"v"`
	Address    string `json:"address"`
	ClientKey  string `json:"client_key"`
	DERPMapURL string `json:"derp_map_url"`
	ExitNode   bool   `json:"exit_node"`
	ExitDNS    string `json:"exit_dns"`
	Socket     string `json:"socket"`
	DNSSocket  string `json:"dns_socket"`
	CacheDir   string `json:"cache_dir"` // accepted and unused: no relay list is kept (noRelayListCache)
	Diag       struct {
		RelayOnly      bool `json:"relay_only"`
		RelayWebsocket bool `json:"relay_websocket"`
		ExitAfterMs    int  `json:"exit_after_ms"`
		SocketEvents   bool `json:"socket_events"`
	} `json:"diag"`
	// The device's interfaces when the app started this generation; required on Android (interfacesRequired).
	DefaultInterface string               `json:"default_interface"`
	Interfaces       *[]platformInterface `json:"interfaces"`
}

func main() {
	log.SetOutput(io.Discard)
	if len(os.Args) != 2 {
		os.Exit(exitConfig)
	}
	switch os.Args[1] {
	case "run":
		os.Exit(run(os.Stdin, os.Stdout))
	case "genkey", "pubkey", "parse":
		time.AfterFunc(toolDeadline, func() { os.Exit(exitCrash) })
		os.Exit(runTool(os.Args[1], os.Stdin, os.Stdout))
	}
	os.Exit(exitConfig)
}

// events writes the JSON lines the launcher reads. Nothing else is ever printed.
type events struct {
	mu        sync.Mutex
	out       io.Writer
	lastError string
}

func (e *events) emit(event map[string]any) {
	line, _ := json.Marshal(event)
	e.mu.Lock()
	defer e.mu.Unlock()
	e.out.Write(append(line, '\n'))
}

// fail prints an error event once per state: again only after another error or after the tunnel came up.
func (e *events) fail(code string) {
	e.mu.Lock()
	repeated := e.lastError == code
	e.lastError = code
	e.mu.Unlock()
	if !repeated {
		e.emit(map[string]any{"event": "error", "code": code})
	}
}

// up names no relay: a relay's label comes from the address or the relay list and can be a host name.
func (e *events) up(path string) {
	e.mu.Lock()
	e.lastError = ""
	e.mu.Unlock()
	e.emit(map[string]any{"event": "up", "path": path})
}

func readConfig(line []byte) (*config, error) {
	var cfg config
	if err := json.Unmarshal(line, &cfg); err != nil {
		return nil, err
	}
	// lock_file is refused whatever its value, null included, and in any letter case (field names match
	// case-insensitively): the identity lock is derived from the key.
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(line, &fields); err != nil {
		return nil, err
	}
	for name := range fields {
		if strings.EqualFold(name, "lock_file") {
			return nil, errors.New("config: lock_file is not accepted; the identity lock is derived from the key")
		}
	}
	if cfg.V != 1 {
		return nil, errors.New("config: unsupported version")
	}
	if !inDir(cfg.Socket, socketDir) || !inDir(cfg.DNSSocket, socketDir) || cfg.Socket == cfg.DNSSocket {
		return nil, errors.New("config: socket and dns_socket must be two names in " + socketDir + "/")
	}
	if cfg.ExitDNS == "" {
		cfg.ExitDNS = defaultExitDNS
	}
	if _, err := netip.ParseAddr(cfg.ExitDNS); err != nil {
		return nil, fmt.Errorf("config: exit_dns: %w", err)
	}
	return &cfg, nil
}

func run(stdin io.Reader, stdout io.Writer) int {
	ev := &events{out: stdout}
	lines := bufio.NewReader(stdin)
	line, tooLong, err := readLine(lines, maxConfigLength)
	if err != nil || tooLong {
		return exitConfig
	}
	cfg, err := readConfig(line)
	if err != nil {
		return exitConfig
	}
	// Protection is off only in the host build's test mode, when no protect path is set at all. An Android run
	// without one, or any run with an empty one, is a broken launch, not a request to run unprotected; a set path
	// that does not answer fails every dial.
	protectPath, protectSet := os.LookupEnv("TAILCAT_PROTECT_PATH")
	if protectSet && protectPath == "" || !protectSet && protectPathRequired {
		return exitConfig
	}
	// The list is netmon's only source on Android from before anything is served: a config without a valid one is
	// refused there.
	interfaces := &interfaceList{}
	if cfg.Interfaces != nil || interfacesRequired {
		if err := interfaces.set(cfg.DefaultInterface, cfg.Interfaces); err != nil {
			return exitConfig
		}
	}
	installInterfaces(interfaces)
	var clientKey key.NodePrivate
	if cfg.ClientKey != "" {
		if err := clientKey.UnmarshalText([]byte(cfg.ClientKey)); err != nil {
			return exitConfig
		}
	} else {
		// One key for the life of the process, so reconnects inside one run keep the same identity.
		clientKey = key.NewNode()
	}

	// The identity lock proves no other process runs this identity: a saved key's lock is named after its public
	// key, so two socket names cannot run one key; a keyless run's is its socket's generation lock.
	lockPath := cfg.Socket + ".lock"
	if cfg.ClientKey != "" {
		lockPath = identityLockPath(clientKey.Public())
	}
	if err := ensurePrivateDir(socketDir); err != nil {
		return exitConfig
	}
	identityLock, err = lockGeneration(lockPath, lockWait)
	if errors.Is(err, errLockBusy) {
		ev.fail("key_busy")
		return exitKeyBusy
	}
	if err != nil {
		return exitConfig
	}
	// Every binder of a socket path holds its path lock from before the stale check until it exits, so two
	// starts naming one path are serialized whatever their identities. A keyless run's identity lock is it.
	socketLock = identityLock
	if cfg.ClientKey != "" {
		socketLock, err = lockGeneration(cfg.Socket+".lock", lockWait)
		if errors.Is(err, errLockBusy) {
			ev.fail("socket_busy")
			return exitKeyBusy
		}
		if err != nil {
			return exitConfig
		}
	}
	listener, err := listenPrivate(cfg.Socket)
	if err != nil {
		return exitConfig
	}

	protect := &protector{path: protectPath, ev: ev, trace: cfg.Diag.SocketEvents, inodes: map[uint64]bool{}}
	bootstrap := installResolvers(cfg.DNSSocket, ev)
	lookup := func(ctx context.Context, name string) *familyLookup { return lookupFamilies(ctx, bootstrap, name) }
	resolve := func(ctx context.Context, name string) (netip.Addr, netip.Addr, error) {
		return lookupBoth(ctx, bootstrap, name)
	}
	if protect.path != "" {
		installProtect(protect)
		installHTTP(lookup, resolve, protect)
	} else {
		installHTTP(lookup, resolve, nil)
	}
	if protect.trace {
		go protect.traceClosed()
	}
	if cfg.Diag.RelayOnly {
		envknob.Setenv("TS_DEBUG_ALWAYS_USE_DERP", "true")
	}
	if cfg.Diag.RelayWebsocket {
		envknob.Setenv("TS_DEBUG_DERP_WS_CLIENT", "true")
	}

	s := &sidecar{exitNode: cfg.ExitNode, ev: ev}
	if info, err := tailcat.ParseAddr(tailcat.Addr(cfg.Address)); err != nil {
		ev.fail("address_invalid")
	} else if info.ServerDiscoPublic.IsZero() {
		ev.fail("address_legacy")
	} else {
		// The client is made on first use: relays the address names only by host get their addresses then.
		newClient := func(ctx context.Context) (*tailcat.Client, error) {
			if err := fillRelayAddresses(ctx, resolve, info.Region); err != nil {
				return nil, err
			}
			return &tailcat.Client{
				Server:       info.Addr(),
				Key:          clientKey,
				Logf:         logger.Discard,
				DERPMapURL:   cfg.DERPMapURL,
				DERPMapCache: noRelayListCache{},
			}, nil
		}
		s.tunnel = &clientTunnel{newClient: newClient, ev: ev}
		exchange := exitExchange(s.tunnel, netip.MustParseAddr(cfg.ExitDNS))
		s.lookup = func(ctx context.Context, name string) (netip.Addr, error) { return exitLookup(ctx, exchange, name) }
	}

	go s.serve(listener)
	ev.emit(map[string]any{"event": "listening"})

	exit := make(chan int, 1)
	if cfg.Diag.ExitAfterMs > 0 {
		time.AfterFunc(time.Duration(cfg.Diag.ExitAfterMs)*time.Millisecond, func() { exit <- exitCrash })
	}
	signals := make(chan os.Signal, 1)
	signal.Notify(signals, syscall.SIGTERM, syscall.SIGINT)
	go func() {
		<-signals
		exit <- exitStop
	}()
	go func() {
		for {
			line, tooLong, err := readLine(lines, maxCommandLength)
			if err != nil {
				break
			}
			if tooLong {
				ev.emit(map[string]any{"event": "error", "code": "command_too_long"})
				continue
			}
			var request struct {
				Cmd string `json:"cmd"`
			}
			if json.Unmarshal(line, &request) != nil {
				continue
			}
			switch request.Cmd {
			case "audit":
				if inet, unprotected, err := protect.audit(); err != nil {
					ev.emit(map[string]any{"event": "audit", "error": "incomplete"})
				} else {
					ev.emit(map[string]any{"event": "audit", "inet": inet, "unprotected": unprotected, "oversize": s.oversize.Load()})
				}
			case "interfaces":
				interfaces.update(line) // a malformed list is ignored like any other unreadable line
			}
		}
		exit <- exitStop
	}()
	code := <-exit
	listener.Close()
	return code
}

// readLine returns the next line of r without its newline. A line over limit bytes is read to its end, returned
// empty with tooLong, and the stream stays usable; err is io.EOF only once the input has ended.
func readLine(r *bufio.Reader, limit int) (line []byte, tooLong bool, err error) {
	for {
		chunk, err := r.ReadSlice('\n')
		if !tooLong {
			// The limit counts the line's bytes, not its newline, whether or not one ends it.
			if line = append(line, chunk...); len(bytes.TrimSuffix(line, []byte("\n"))) > limit {
				tooLong, line = true, nil
			}
		}
		if errors.Is(err, bufio.ErrBufferFull) {
			continue
		}
		if err != nil && len(line) == 0 && !tooLong {
			return nil, false, err
		}
		return bytes.TrimSuffix(line, []byte("\n")), tooLong, nil
	}
}

var errLockBusy = errors.New("lock held by another process")

// identityLock stays open until the process exits, which is the only thing that releases the lock: tunnel
// streams may still run while run returns, and the file's finalizer must not close it earlier. Lock files are
// never removed, so every generation locks the same inode.
var identityLock, socketLock *os.File

// identityLockPath names a saved key's lock: tailcat-locks/id-<first 32 hex digits of SHA-256 of the 32 bytes of
// the node public key>.lock. The app computes the same name for its own check.
func identityLockPath(public key.NodePublic) string {
	raw := public.Raw32()
	sum := sha256.Sum256(raw[:])
	return lockDir + "/id-" + hex.EncodeToString(sum[:])[:32] + ".lock"
}

// lockGeneration takes a write record lock on the whole file at path. An open file description lock conflicts
// with the POSIX locks Java's FileChannel.tryLock takes, so the app sees a live child; kernels before 3.15 lack
// OFD locks and get a POSIX lock instead. The lock lasts until the process exits, however it exits.
func lockGeneration(path string, wait time.Duration) (*os.File, error) {
	if err := ensureLockDir(filepath.Dir(path)); err != nil {
		return nil, err
	}
	file, err := os.OpenFile(path, os.O_RDWR|os.O_CREATE|syscall.O_NOFOLLOW, 0o600)
	if err != nil {
		return nil, err
	}
	whole := unix.Flock_t{Type: unix.F_WRLCK, Whence: io.SeekStart}
	deadline := time.Now().Add(wait)
	for {
		err = unix.FcntlFlock(file.Fd(), unix.F_OFD_SETLK, &whole)
		if errors.Is(err, unix.EINVAL) {
			err = unix.FcntlFlock(file.Fd(), unix.F_SETLK, &whole)
		}
		if err == nil {
			return file, nil
		}
		if !errors.Is(err, unix.EAGAIN) && !errors.Is(err, unix.EACCES) {
			file.Close()
			return nil, err
		}
		if time.Now().After(deadline) {
			file.Close()
			return nil, errLockBusy
		}
		time.Sleep(100 * time.Millisecond)
	}
}

// ensureLockDir creates dir 0700, or accepts it only as a directory (not a link) of this UID that neither group
// nor others can write, so nobody else can replace a lock file. A refused directory is left as it is.
func ensureLockDir(dir string) error {
	if err := os.Mkdir(dir, 0o700); err != nil && !errors.Is(err, os.ErrExist) {
		return err
	}
	info, err := os.Lstat(dir)
	if err != nil {
		return err
	}
	if stat, _ := info.Sys().(*syscall.Stat_t); !info.IsDir() || stat == nil || int(stat.Uid) != os.Getuid() || info.Mode().Perm()&0o022 != 0 {
		return errors.New(dir + ": not a directory of this UID closed to others' writes")
	}
	return nil
}

// noRelayListCache keeps no relay list: every list the library uses is fetched fresh, through relayListTransport,
// which resolves its relays named only by host. A cached list (tailcat's process-wide one or a file) would reach
// the library without that, and a cached rewritten list would keep old DNS answers across revalidation.
type noRelayListCache struct{}

func (noRelayListCache) Get(string) (data []byte, etag string, storedAt time.Time, ok bool) { return }
func (noRelayListCache) Put(string, []byte, string) error                                   { return nil }
