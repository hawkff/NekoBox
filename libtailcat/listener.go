package main

import (
	"bufio"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/tailscale/tailcat"
)

// Modes of the socket directory and the socket. Tests widen them to show the peer check holds on its own.
var (
	socketDirMode os.FileMode = 0o700
	socketMode    os.FileMode = 0o600
)

// limits bound a peer of the socket that stops halfway: the SOCKS handshake and the UDP over TCP request, the
// rest of a frame once its first byte arrived and a frame write the peer does not take, and a status request's
// headers and answer.
type limits struct{ handshake, frame, statusHeader time.Duration }

var defaultLimits = limits{handshake: 10 * time.Second, frame: 10 * time.Second, statusHeader: 10 * time.Second}

// limit returns the sidecar's limits: the defaults unless a test set shorter ones.
func (s *sidecar) limit() limits {
	if s.limits == (limits{}) {
		return defaultLimits
	}
	return s.limits
}

const (
	uotMagicAddress = "sp.v2.udp-over-tcp.arpa"
	maxDatagram     = tailcat.MaxUDPPayload
	udpIdleTimeout  = tailcat.DefaultUDPIdleTimeout

	// How long datagrams to a destination that failed to open are dropped before it is tried again, and how
	// many such destinations a stream remembers.
	udpRetryDelay = 5 * time.Second
	maxFailedUDP  = 64

	replySucceeded          = 0x00
	replyGeneralFailure     = 0x01
	replyNotAllowed         = 0x02
	replyHostUnreachable    = 0x04
	replyCommandUnsupported = 0x07
	replyAddressUnsupported = 0x08
)

type sidecar struct {
	tunnel   tunnel // nil when the address cannot be used: every connection fails
	exitNode bool
	lookup   func(ctx context.Context, name string) (netip.Addr, error) // a name behind the exit node
	ev       *events
	oversize atomic.Int64
	limits   limits
}

// socketDir is the directory, relative to the working directory (the app's no_backup/), that holds every
// Tailcat socket. Paths from the config must name an entry directly in it.
const socketDir = "tailcat"

var socketName = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`)

// inDir reports whether path names a socket directly in dir: no absolute path, no "..", no subdirectory, and
// not a name ending in .lock, which is reserved for the lock every socket has beside it (<socket>.lock).
func inDir(path, dir string) bool {
	parent, name := filepath.Split(path)
	return parent == dir+"/" && socketName.MatchString(name) && !strings.HasSuffix(name, ".lock")
}

var errLiveSocket = errors.New("a process listens on the socket path")

// dialOwnSocket connects to the unix socket at path only when path, not followed, is a socket of this UID.
func dialOwnSocket(ctx context.Context, path string) (net.Conn, error) {
	info, err := os.Lstat(path)
	if err != nil {
		return nil, err
	}
	if stat, _ := info.Sys().(*syscall.Stat_t); info.Mode()&os.ModeSocket == 0 || stat == nil || int(stat.Uid) != os.Getuid() {
		return nil, fmt.Errorf("%s: not a socket of this UID", path)
	}
	var dialer net.Dialer
	return dialer.DialContext(ctx, "unix", path)
}

// listenPrivate creates the socket directory (0700, owned by this UID, not a link) or finds it so, then the
// socket in it (0600). Anything else at either path is refused untouched; the only file it removes is a
// socket of this UID that nobody listens on. The caller holds the path's lock (<path>.lock), so no other
// binder is between its own stale check and bind.
func listenPrivate(path string) (*net.UnixListener, error) {
	if err := ensurePrivateDir(filepath.Dir(path)); err != nil {
		return nil, err
	}
	if err := removeStaleSocket(path); err != nil {
		return nil, err
	}
	previous := syscall.Umask(int(0o777 &^ socketMode))
	listener, err := net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
	syscall.Umask(previous)
	if err != nil {
		return nil, err
	}
	if err := checkOwned(path, false, socketMode); err != nil {
		listener.Close()
		return nil, err
	}
	return listener, nil
}

// ensurePrivateDir creates dir with socketDirMode, or accepts it only as a directory (not a link) of this UID
// with exactly that mode. It never changes an existing entry.
func ensurePrivateDir(dir string) error {
	if err := os.Mkdir(dir, socketDirMode); err != nil && !errors.Is(err, os.ErrExist) {
		return err
	}
	return checkOwned(dir, true, socketDirMode)
}

// removeStaleSocket removes path only when it is a socket of this UID that refuses connections (a SIGKILLed
// generation leaves one); a missing path is fine, anything else is an error.
func removeStaleSocket(path string) error {
	info, err := os.Lstat(path)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	if stat, _ := info.Sys().(*syscall.Stat_t); info.Mode()&os.ModeSocket == 0 || stat == nil || int(stat.Uid) != os.Getuid() {
		return fmt.Errorf("%s: not a socket of this UID", path)
	}
	conn, err := net.Dial("unix", path)
	if err == nil {
		conn.Close()
		return errLiveSocket
	}
	if !errors.Is(err, syscall.ECONNREFUSED) {
		return err
	}
	return os.Remove(path)
}

// checkOwned fails unless path (not followed) is a directory or a socket owned by this UID with exactly mode.
func checkOwned(path string, directory bool, mode os.FileMode) error {
	info, err := os.Lstat(path)
	if err != nil {
		return err
	}
	stat, _ := info.Sys().(*syscall.Stat_t)
	kindOK := info.IsDir() == directory && (directory || info.Mode()&os.ModeSocket != 0)
	if !kindOK || stat == nil || int(stat.Uid) != os.Getuid() || info.Mode().Perm() != mode {
		return fmt.Errorf("%s: want %v owned by uid %d, have %v", path, mode, os.Getuid(), info.Mode())
	}
	return nil
}

func (s *sidecar) serve(listener *net.UnixListener) {
	for {
		conn, err := listener.AcceptUnix()
		if err != nil {
			return
		}
		go func() {
			if !samePeerUID(conn) {
				conn.Close()
				return
			}
			s.handle(conn)
		}()
	}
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

func socksReply(conn net.Conn, code byte) error {
	_, err := conn.Write([]byte{5, code, 0, 1, 0, 0, 0, 0, 0, 0})
	return err
}

// handle serves one SOCKS5 connection: no authentication, CONNECT only. CONNECT to the UDP over TCP v2 name
// switches the stream to datagrams.
func (s *sidecar) handle(conn net.Conn) {
	defer conn.Close()
	conn.SetDeadline(time.Now().Add(s.limit().handshake))
	var header [2]byte
	if _, err := io.ReadFull(conn, header[:]); err != nil || header[0] != 5 {
		return
	}
	methods := make([]byte, header[1])
	if _, err := io.ReadFull(conn, methods); err != nil {
		return
	}
	if !containsByte(methods, 0) {
		conn.Write([]byte{5, 0xff})
		return
	}
	if _, err := conn.Write([]byte{5, 0}); err != nil {
		return
	}
	var request [3]byte
	if _, err := io.ReadFull(conn, request[:]); err != nil || request[0] != 5 || request[2] != 0 {
		return
	}
	if request[1] != 1 {
		socksReply(conn, replyCommandUnsupported)
		return
	}
	host, port, err := readSocksAddr(conn)
	if errors.Is(err, errAddressType) {
		socksReply(conn, replyAddressUnsupported)
		return
	}
	if err != nil {
		return
	}
	switch {
	case host == uotMagicAddress:
		// The UDP over TCP request must still arrive within the handshake deadline.
		if socksReply(conn, replySucceeded) == nil {
			s.serveUDP(conn)
		}
	case normalizeName(host) == statusName && port == 80:
		conn.SetDeadline(time.Time{})
		if socksReply(conn, replySucceeded) == nil {
			s.serveStatus(conn)
		}
	default:
		conn.SetDeadline(time.Time{})
		ctx, cancel := context.WithTimeout(context.Background(), dialTimeout)
		remote, err := s.dialTCP(ctx, host, port)
		cancel()
		if err != nil {
			socksReply(conn, replyCode(err))
			return
		}
		if socksReply(conn, replySucceeded) != nil {
			remote.Close()
			return
		}
		tailcat.ProxyConns(conn, remote)
	}
}

func replyCode(err error) byte {
	switch {
	case errors.Is(err, errNotAllowed):
		return replyNotAllowed
	case errors.Is(err, errNoTunnel):
		return replyGeneralFailure
	}
	return replyHostUnreachable
}

func containsByte(list []byte, value byte) bool {
	for _, b := range list {
		if b == value {
			return true
		}
	}
	return false
}

var errAddressType = errors.New("unsupported address type")

// readSocksAddr reads a SOCKS5 address (type byte 1 IPv4, 3 name, 4 IPv6) and a big-endian port. A name comes
// back as it was sent; an address as its text form.
func readSocksAddr(r io.Reader) (host string, port uint16, err error) {
	return readAddr(r, 1, 3, 4)
}

// readAddr reads an address whose type byte is ipv4, name or ipv6, then the port.
func readAddr(r io.Reader, ipv4, name, ipv6 byte) (host string, port uint16, err error) {
	var kind [1]byte
	if _, err = io.ReadFull(r, kind[:]); err != nil {
		return
	}
	switch kind[0] {
	case ipv4, ipv6:
		size := 4
		if kind[0] == ipv6 {
			size = 16
		}
		raw := make([]byte, size)
		if _, err = io.ReadFull(r, raw); err != nil {
			return
		}
		address, _ := netip.AddrFromSlice(raw)
		host = address.Unmap().String()
	case name:
		var length [1]byte
		if _, err = io.ReadFull(r, length[:]); err != nil {
			return
		}
		raw := make([]byte, length[0])
		if _, err = io.ReadFull(r, raw); err != nil {
			return
		}
		host = string(raw)
	default:
		return "", 0, errAddressType
	}
	err = binary.Read(r, binary.BigEndian, &port)
	return
}

// appendUDPAddr writes a UDP over TCP v2 packet address (type byte 0 IPv4, 1 IPv6, 2 name) and port.
func appendUDPAddr(b []byte, host string, port uint16) []byte {
	if address, err := netip.ParseAddr(host); err == nil && address.Is4() {
		b = append(append(b, 0), address.AsSlice()...)
	} else if err == nil {
		b = append(append(b, 1), address.AsSlice()...)
	} else {
		b = append(append(b, 2, byte(len(host))), host...)
	}
	return binary.BigEndian.AppendUint16(b, port)
}

// udpDestination is a destination as the peer names it.
type udpDestination struct {
	host string
	port uint16
}

// udpFlow is one destination of a UDP over TCP stream: a connected datagram socket through the tunnel.
type udpFlow struct {
	udpDestination
	conn       tailcat.ConnPacketConn
	lastActive atomic.Int64
}

func (f *udpFlow) touch() { f.lastActive.Store(time.Now().UnixNano()) }

func isTimeout(err error) bool {
	var timeout net.Error
	return errors.As(err, &timeout) && timeout.Timeout()
}

// udpStream is one UDP over TCP stream; its writes, from every flow's reply copier, are serialized.
type udpStream struct {
	conn       net.Conn
	frame      time.Duration // the frame limit
	writeMu    sync.Mutex
	lastActive atomic.Int64
}

func (u *udpStream) touch() { u.lastActive.Store(time.Now().UnixNano()) }

func (u *udpStream) idle() bool {
	return time.Since(time.Unix(0, u.lastActive.Load())) >= udpIdleTimeout
}

// write sends one frame, or closes the stream when the peer has not taken it within the frame limit.
func (u *udpStream) write(frame []byte) error {
	u.writeMu.Lock()
	defer u.writeMu.Unlock()
	u.conn.SetWriteDeadline(time.Now().Add(u.frame))
	if _, err := u.conn.Write(frame); err != nil {
		u.conn.Close()
		return err
	}
	return nil
}

// serveUDP runs the UDP over TCP v2 protocol of sing (common/uot): a request (connect flag, SOCKS5 address),
// then length-prefixed datagrams, each with its own destination unless the request was a connect. The request
// comes under the handshake deadline; the stream then waits for frames while it has had traffic either way
// within udpIdleTimeout, and the rest of a frame must follow its first byte within the frame limit.
func (s *sidecar) serveUDP(conn net.Conn) {
	reader := bufio.NewReader(conn)
	connect, err := reader.ReadByte()
	if err != nil {
		return
	}
	requestHost, requestPort, err := readSocksAddr(reader)
	if err != nil {
		return
	}
	stream := &udpStream{conn: conn, frame: s.limit().frame}
	stream.touch()
	var flowsMu sync.Mutex
	flows := map[udpDestination]*udpFlow{}
	retryAt := map[udpDestination]time.Time{} // of the destinations that failed; only this goroutine uses it
	defer func() {
		flowsMu.Lock()
		defer flowsMu.Unlock()
		for _, flow := range flows {
			flow.conn.Close()
		}
	}()
	open := func(key udpDestination) *udpFlow {
		flowsMu.Lock()
		flow := flows[key]
		flowsMu.Unlock()
		if flow != nil {
			return flow
		}
		// Opening holds up every flow of the stream, for as long as dialTimeout.
		if time.Now().Before(retryAt[key]) {
			return nil
		}
		ctx, cancel := context.WithTimeout(context.Background(), dialTimeout)
		flowConn, err := s.dialUDP(ctx, key.host, key.port)
		cancel()
		if err != nil {
			if len(retryAt) >= maxFailedUDP {
				clear(retryAt)
			}
			retryAt[key] = time.Now().Add(udpRetryDelay)
			return nil
		}
		flow = &udpFlow{udpDestination: key, conn: flowConn}
		flow.touch()
		flowsMu.Lock()
		flows[key] = flow
		flowsMu.Unlock()
		go func() {
			s.copyReplies(stream, flow, connect != 0)
			flowsMu.Lock()
			delete(flows, key)
			flowsMu.Unlock()
			if connect != 0 {
				conn.Close()
			}
		}()
		return flow
	}
	if connect != 0 && open(udpDestination{requestHost, requestPort}) == nil {
		return
	}
	datagram := make([]byte, 65535)
	for {
		conn.SetReadDeadline(time.Now().Add(udpIdleTimeout))
		if _, err := reader.Peek(1); err != nil {
			if isTimeout(err) && !stream.idle() {
				continue
			}
			return
		}
		conn.SetReadDeadline(time.Now().Add(stream.frame))
		host, port := requestHost, requestPort
		if connect == 0 {
			if host, port, err = readAddr(reader, 0, 2, 1); err != nil {
				return
			}
		}
		var length uint16
		if err := binary.Read(reader, binary.BigEndian, &length); err != nil {
			return
		}
		if _, err := io.ReadFull(reader, datagram[:length]); err != nil {
			return
		}
		stream.touch()
		if int(length) > maxDatagram {
			s.oversize.Add(1)
			continue
		}
		flow := open(udpDestination{host, port})
		if flow == nil {
			if connect != 0 {
				return
			}
			continue
		}
		flow.touch()
		flow.conn.Write(datagram[:length])
	}
}

// copyReplies frames the flow's incoming datagrams onto the stream until the flow has been idle for
// udpIdleTimeout in both directions or fails. A reply over maxDatagram is counted and dropped, like a request.
func (s *sidecar) copyReplies(stream *udpStream, flow *udpFlow, connect bool) {
	defer flow.conn.Close()
	var header []byte
	if !connect {
		header = appendUDPAddr(nil, flow.host, flow.port)
	}
	// One frame for every reply: the address, the length and the datagram.
	start := len(header) + 2
	frame := append(header, make([]byte, 2+maxDatagram+1)...)
	for {
		flow.conn.SetReadDeadline(time.Now().Add(udpIdleTimeout))
		n, err := flow.conn.Read(frame[start:])
		if err != nil {
			if isTimeout(err) && time.Since(time.Unix(0, flow.lastActive.Load())) < udpIdleTimeout {
				continue
			}
			return
		}
		flow.touch()
		stream.touch()
		if n > maxDatagram {
			s.oversize.Add(1)
			continue
		}
		binary.BigEndian.PutUint16(frame[start-2:], uint16(n))
		if stream.write(frame[:start+n]) != nil {
			return
		}
	}
}
