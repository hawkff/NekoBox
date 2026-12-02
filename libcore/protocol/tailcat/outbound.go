// Package tailcat is the core side of a Tailcat profile: it dials the libtailcat sidecar's unix socket (SOCKS5
// CONNECT, UDP over TCP v2) and answers the sidecar's own name lookups on a second unix socket.
package tailcat

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/common/uot"
	"github.com/sagernet/sing/protocol/socks"
	"github.com/sagernet/sing/service"

	mDNS "github.com/miekg/dns"
	"golang.org/x/sys/unix"
)

const TypeTailcat = "tailcat"

// dnsIdleTimeout ends a lookup connection the sidecar leaves open without asking anything.
const dnsIdleTimeout = 30 * time.Second

// dnsWriteTimeout ends a session whose client stops reading its answers.
const dnsWriteTimeout = 5 * time.Second

type OutboundOptions struct {
	Socket    string `json:"socket"`
	DNSSocket string `json:"dns_socket"`
	DNSServer string `json:"dns_server"`
}

func RegisterOutbound(registry *outbound.Registry) {
	outbound.Register[OutboundOptions](registry, TypeTailcat, NewOutbound)
}

var _ adapter.Outbound = (*Outbound)(nil)

type Outbound struct {
	outbound.Adapter
	ctx       context.Context
	logger    logger.ContextLogger
	client    *socks.Client
	uotClient *uot.Client
	options   OutboundOptions
	dnsServer adapter.DNSTransport
	sessions  dnsSessions
}

// enabled is process-wide: off (the default) the outbound cannot be created, whatever the
// configuration that asks for it. The app turns it on at core init (libcore.SetTailcatOutboundEnabled).
var enabled atomic.Bool

// errDisabled is the fixed error of a configuration that asks for the outbound while it is off.
var errDisabled = E.New("tailcat outbound is not available in this build")

// SetEnabled turns the outbound on or off for every core of the process.
func SetEnabled(on bool) { enabled.Store(on) }

// holds are the owners that hold each tag (Hold); process-wide, like enabled. A tag is held while any owner holds it.
var holds = struct {
	sync.RWMutex
	owners map[string]map[string]struct{}
}{owners: map[string]map[string]struct{}{}}

// errHeld is the fixed error of a connection to a held outbound.
var errHeld = E.New("tailcat: profile held while a package change is applied")

// Hold holds the outbounds tagged tag for owner. A held outbound refuses each connection and each lookup of its
// sidecar from the call on, whatever its sidecar still does.
func Hold(tag, owner string) {
	holds.Lock()
	defer holds.Unlock()
	owners := holds.owners[tag]
	if owners == nil {
		owners = map[string]struct{}{}
		holds.owners[tag] = owners
	}
	owners[owner] = struct{}{}
}

// Release ends owner's hold of tag; the tag stays held while another owner holds it.
func Release(tag, owner string) {
	holds.Lock()
	defer holds.Unlock()
	delete(holds.owners[tag], owner)
	if len(holds.owners[tag]) == 0 {
		delete(holds.owners, tag)
	}
}

func (o *Outbound) held() bool {
	holds.RLock()
	defer holds.RUnlock()
	return len(holds.owners[o.Tag()]) > 0
}

func NewOutbound(ctx context.Context, router adapter.Router, logger log.ContextLogger, tag string, options OutboundOptions) (adapter.Outbound, error) {
	if !enabled.Load() {
		return nil, errDisabled
	}
	if !inSocketDir(options.Socket) || !inSocketDir(options.DNSSocket) || options.Socket == options.DNSSocket {
		return nil, E.New("tailcat: socket and dns_socket must be two names in ", socketDir, "/")
	}
	if options.DNSServer == "" {
		return nil, E.New("tailcat: dns_server is required")
	}
	// The address is a placeholder: the dialer always opens the sidecar's socket.
	client := socks.NewClient(unixDialer(options.Socket), M.ParseSocksaddrHostPort("localhost", 1080), socks.Version5, "", "")
	return &Outbound{
		Adapter:   outbound.NewAdapter(TypeTailcat, tag, []string{N.NetworkTCP, N.NetworkUDP}, nil),
		ctx:       ctx,
		logger:    logger,
		client:    client,
		uotClient: &uot.Client{Dialer: client, Version: uot.Version},
		options:   options,
	}, nil
}

// unixDialer opens the sidecar's socket for every stream; nothing here ever dials an INET address.
type unixDialer string

func (d unixDialer) DialContext(ctx context.Context, _ string, _ M.Socksaddr) (net.Conn, error) {
	// Only the sidecar's own socket: never through a link, never another kind of file.
	if !ownSocket(string(d)) {
		return nil, E.New("tailcat: no sidecar socket")
	}
	var dialer net.Dialer
	return dialer.DialContext(ctx, "unix", string(d))
}

func (d unixDialer) ListenPacket(context.Context, M.Socksaddr) (net.PacketConn, error) {
	return nil, os.ErrInvalid
}

// Start opens the DNS endpoint once the DNS servers exist. The outbound manager closes only what it started, so
// the endpoint's close is scoped here: it removes the socket and ends every accepted session.
func (o *Outbound) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage != adapter.StartStateStart {
		return nil
	}
	dnsServer, err := o.directDNSServer(o.options.DNSServer, map[string]bool{})
	if err != nil {
		return err
	}
	o.dnsServer = dnsServer
	pathLock, err := lockSocketPath(o.options.DNSSocket)
	if err != nil {
		return E.Cause(err, "tailcat: lock ", o.options.DNSSocket)
	}
	listener, err := listenPrivate(o.options.DNSSocket)
	if err != nil {
		pathLock.Close()
		return E.Cause(err, "tailcat: listen ", o.options.DNSSocket)
	}
	o.sessions.conns = map[net.Conn]struct{}{}
	scope.Add(func() error {
		err := listener.Close()
		o.sessions.close()
		pathLock.Close() // only after the socket is gone
		return err
	})
	go o.serveDNS(listener)
	return nil
}

// directDNSTypes are the DNS servers that talk to a resolver over the network themselves.
var directDNSTypes = []string{C.DNSTypeUDP, C.DNSTypeTCP, C.DNSTypeTLS, C.DNSTypeHTTPS, C.DNSTypeQUIC, C.DNSTypeHTTP3, C.DNSTypeLocal}

// directDNSServer finds the server tagged tag and requires that it, and every server it resolves its own name
// with, leaves directly: a network type, and no detour other than a direct outbound with no detour of its
// own. A detour through a selector or an automatic group could reach this outbound again.
func (o *Outbound) directDNSServer(tag string, seen map[string]bool) (adapter.DNSTransport, error) {
	seen[tag] = true
	server, found := service.FromContext[adapter.DNSTransportManager](o.ctx).Transport(tag)
	if !found {
		return nil, E.New("tailcat: dns server not found: ", tag)
	}
	if !slices.Contains(directDNSTypes, server.Type()) {
		return nil, E.New("tailcat: dns server ", tag, " is not a direct server (", server.Type(), ")")
	}
	if referrer, ok := server.(adapter.Referrer); ok {
		detours, _ := referrer.References()
		outbounds := service.FromContext[adapter.OutboundManager](o.ctx)
		for _, detour := range detours {
			outbound, found := outbounds.Outbound(detour)
			if !found || outbound.Type() != C.TypeDirect || len(outbound.Dependencies()) > 0 {
				return nil, E.New("tailcat: dns server ", tag, " leaves through ", detour, ", not a direct outbound")
			}
		}
	}
	for _, dependency := range server.Dependencies() {
		if !seen[dependency] {
			if _, err := o.directDNSServer(dependency, seen); err != nil {
				return nil, err
			}
		}
	}
	return server, nil
}

// dnsSessions are the accepted connections of the DNS endpoint, closed together with it.
type dnsSessions struct {
	mu     sync.Mutex
	closed bool
	conns  map[net.Conn]struct{}
}

func (s *dnsSessions) add(conn net.Conn) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return false
	}
	s.conns[conn] = struct{}{}
	return true
}

func (s *dnsSessions) remove(conn net.Conn) {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.conns, conn)
}

func (s *dnsSessions) close() {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.closed = true
	for conn := range s.conns {
		conn.Close()
	}
}

// socketDir holds every Tailcat socket, relative to the core's working directory (the app's no_backup/). A
// configuration, generated or custom, can only name entries directly in it.
const socketDir = "tailcat"

var socketName = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`)

// inSocketDir reports whether path names a socket directly in socketDir; a name ending in .lock is reserved for
// the lock every socket has beside it (<socket>.lock).
func inSocketDir(path string) bool {
	parent, name := filepath.Split(path)
	return parent == socketDir+"/" && socketName.MatchString(name) && !strings.HasSuffix(name, ".lock")
}

// pathLockWait is how long a start waits for another binder of the same socket path to finish.
const pathLockWait = 3 * time.Second

// The path lock must be an open file description lock. A POSIX record lock belongs to the process, so a second
// core in the same process would get it too, and closing any descriptor of the file would release it: without
// OFD locks (kernels before 3.15) the DNS endpoint does not start. ofdSetLock is a variable for that test.
var (
	ofdSetLock    = unix.F_OFD_SETLK
	errNoOFDLocks = E.New("tailcat: this kernel has no open file description locks")
)

// lockSocketPath takes the path lock every binder of a Tailcat socket holds (<path>.lock, an open file description
// write lock on the whole file, the one the sidecar takes): from before its stale check until its socket is gone,
// so two binders of one path, in this process or another, never interleave check, unlink and bind. It creates
// the socket directory first.
func lockSocketPath(path string) (*os.File, error) {
	if err := os.Mkdir(socketDir, 0o700); err != nil && !os.IsExist(err) {
		return nil, err
	}
	if err := checkOwned(socketDir, true, 0o700); err != nil {
		return nil, err
	}
	file, err := os.OpenFile(path+".lock", os.O_RDWR|os.O_CREATE|syscall.O_NOFOLLOW, 0o600)
	if err != nil {
		return nil, err
	}
	whole := unix.Flock_t{Type: unix.F_WRLCK, Whence: io.SeekStart}
	deadline := time.Now().Add(pathLockWait)
	for {
		err = unix.FcntlFlock(file.Fd(), ofdSetLock, &whole)
		if errors.Is(err, unix.EINVAL) {
			file.Close()
			return nil, errNoOFDLocks
		}
		if err == nil {
			return file, nil
		}
		if (!errors.Is(err, unix.EAGAIN) && !errors.Is(err, unix.EACCES)) || time.Now().After(deadline) {
			file.Close()
			return nil, E.Cause(err, "socket path busy")
		}
		time.Sleep(100 * time.Millisecond)
	}
}

// listenPrivate binds path in the socket directory, a directory (not a link) of this UID with mode 0700. The
// caller holds the path lock. It changes nothing it refuses: the only file it removes is a socket of this UID
// that refuses connections, left by a core that was killed. The socket's mode is left as bind makes it: a
// change by path could follow a link and an fchmod reaches the socket, not its name; the 0700 directory and the
// peer UID check are what keep others out.
func listenPrivate(path string) (*net.UnixListener, error) {
	if err := checkOwned(socketDir, true, 0o700); err != nil {
		return nil, err
	}
	if _, err := os.Lstat(path); err == nil {
		if !ownSocket(path) {
			return nil, E.New(path, ": not a socket of this UID")
		}
		conn, err := net.Dial("unix", path)
		if err == nil {
			conn.Close()
			return nil, E.New(path, ": a process listens on it")
		}
		if !errors.Is(err, syscall.ECONNREFUSED) {
			return nil, err
		}
		if err := os.Remove(path); err != nil {
			return nil, err
		}
	} else if !os.IsNotExist(err) {
		return nil, err
	}
	listener, err := net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
	if err != nil {
		return nil, err
	}
	if !ownSocket(path) {
		listener.Close()
		return nil, E.New(path, ": replaced after bind")
	}
	return listener, nil
}

// ownSocket reports whether path, not followed, is a socket owned by this UID.
func ownSocket(path string) bool {
	info, err := os.Lstat(path)
	if err != nil {
		return false
	}
	stat, _ := info.Sys().(*syscall.Stat_t)
	return info.Mode()&os.ModeSocket != 0 && stat != nil && int(stat.Uid) == os.Getuid()
}

// checkOwned fails unless path, not followed, is a directory or a socket of this UID with exactly perm.
func checkOwned(path string, directory bool, perm os.FileMode) error {
	info, err := os.Lstat(path)
	if err != nil {
		return err
	}
	stat, _ := info.Sys().(*syscall.Stat_t)
	kindOK := info.IsDir() == directory && (directory || info.Mode()&os.ModeSocket != 0)
	if !kindOK || stat == nil || int(stat.Uid) != os.Getuid() || info.Mode().Perm() != perm {
		return E.New(path, ": want ", perm.String(), " owned by uid ", os.Getuid(), ", have ", info.Mode().String())
	}
	return nil
}

// handshakeTimeout bounds the sidecar's SOCKS handshake, which a sidecar that accepts and then freezes would hold
// forever. sing's SOCKS client watches the dial context only until the handshake returns, and the UoT client reads it
// only for that dial, so the deadline never ends an opened connection. A variable for the tests.
var handshakeTimeout = C.TCPTimeout

func (o *Outbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	if o.held() {
		return nil, errHeld
	}
	ctx, metadata := adapter.ExtendContext(ctx)
	metadata.Outbound = o.Tag()
	metadata.Destination = destination
	ctx, cancel := context.WithTimeout(ctx, handshakeTimeout)
	defer cancel()
	switch N.NetworkName(network) {
	case N.NetworkTCP:
		o.logger.InfoContext(ctx, "outbound connection")
		return o.client.DialContext(ctx, network, destination)
	case N.NetworkUDP:
		o.logger.InfoContext(ctx, "outbound UoT connect packet connection")
		return o.uotClient.DialContext(ctx, network, destination)
	}
	return nil, E.Extend(N.ErrUnknownNetwork, network)
}

func (o *Outbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	if o.held() {
		return nil, errHeld
	}
	ctx, metadata := adapter.ExtendContext(ctx)
	metadata.Outbound = o.Tag()
	metadata.Destination = destination
	ctx, cancel := context.WithTimeout(ctx, handshakeTimeout)
	defer cancel()
	o.logger.InfoContext(ctx, "outbound UoT packet connection")
	return o.uotClient.ListenPacket(ctx, destination)
}

func (o *Outbound) serveDNS(listener *net.UnixListener) {
	for {
		conn, err := listener.AcceptUnix()
		if err != nil {
			return
		}
		go o.serveDNSConn(conn)
	}
}

// serveDNSConn answers length-prefixed DNS messages from a process of this app's UID.
func (o *Outbound) serveDNSConn(conn *net.UnixConn) {
	defer conn.Close()
	if !samePeerUID(conn) || !o.sessions.add(conn) {
		return
	}
	defer o.sessions.remove(conn)
	for {
		conn.SetReadDeadline(time.Now().Add(dnsIdleTimeout))
		var length uint16
		if binary.Read(conn, binary.BigEndian, &length) != nil {
			return
		}
		message := make([]byte, length)
		if _, err := io.ReadFull(conn, message); err != nil {
			return
		}
		query := new(mDNS.Msg)
		if query.Unpack(message) != nil {
			return
		}
		response, err := o.exchange(query).Pack()
		if err != nil {
			return
		}
		conn.SetWriteDeadline(time.Now().Add(dnsWriteTimeout))
		if _, err := conn.Write(append(binary.BigEndian.AppendUint16(nil, uint16(len(response))), response...)); err != nil {
			return
		}
	}
}

// exchange asks the configured server directly, outside the DNS rules, with a context of its own: no connection
// metadata from an app, bounded by the core's DNS timeout, ended when the core closes.
func (o *Outbound) exchange(query *mDNS.Msg) *mDNS.Msg {
	if len(query.Question) != 1 || reservedName(query.Question[0].Name) || o.held() {
		return reply(query, mDNS.RcodeRefused)
	}
	ctx, cancel := context.WithTimeout(o.ctx, C.DNSTimeout)
	defer cancel()
	response, err := o.dnsServer.Exchange(ctx, query)
	if err != nil {
		o.logger.Debug("tailcat dns: exchange failed") // the error text can name the server
		return reply(query, mDNS.RcodeServerFailure)
	}
	response = response.Copy()
	response.Id = query.Id
	return response
}

func reply(query *mDNS.Msg, rcode int) *mDNS.Msg {
	response := new(mDNS.Msg)
	response.SetRcode(query, rcode)
	return response
}

func reservedName(name string) bool {
	name = strings.ToLower(strings.TrimSuffix(name, "."))
	return name == "tailcat" || strings.HasSuffix(name, ".tailcat")
}

// samePeerUID reports whether the process at the other end runs as this UID (SO_PEERCRED).
func samePeerUID(conn *net.UnixConn) bool {
	raw, err := conn.SyscallConn()
	if err != nil {
		return false
	}
	var cred *syscall.Ucred
	var credErr error
	if err := raw.Control(func(fd uintptr) {
		cred, credErr = syscall.GetsockoptUcred(int(fd), syscall.SOL_SOCKET, syscall.SO_PEERCRED)
	}); err != nil || credErr != nil {
		return false
	}
	return int(cred.Uid) == os.Getuid()
}
