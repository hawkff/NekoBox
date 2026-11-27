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
)

const TypeTailcat = "tailcat"

// dnsIdleTimeout ends a lookup connection the sidecar leaves open without asking anything.
const dnsIdleTimeout = 30 * time.Second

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
}

func NewOutbound(ctx context.Context, router adapter.Router, logger log.ContextLogger, tag string, options OutboundOptions) (adapter.Outbound, error) {
	if !inSocketDir(options.Socket) || !inSocketDir(options.DNSSocket) || options.Socket == options.DNSSocket {
		return nil, E.New("tailcat: socket and dns_socket must be two names in ", socketDir, "/")
	}
	if options.DNSServer == "" {
		return nil, E.New("tailcat: dns_server is required")
	}
	// The address is a placeholder: the dialer always opens the sidecar's socket.
	client := socks.NewClient(unixDialer(options.Socket), M.ParseSocksaddrHostPort("localhost", 1080), socks.Version5, "", "")
	client.SetHandshakeTimeout(C.TCPTimeout)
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
	var dialer net.Dialer
	return dialer.DialContext(ctx, "unix", string(d))
}

func (d unixDialer) ListenPacket(context.Context, M.Socksaddr) (net.PacketConn, error) {
	return nil, os.ErrInvalid
}

// Start opens the DNS endpoint once the DNS servers exist; the outbound manager closes only what it started,
// so the endpoint's close is scoped here and removes the socket.
func (o *Outbound) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage != adapter.StartStateStart {
		return nil
	}
	dnsServer, found := service.FromContext[adapter.DNSTransportManager](o.ctx).Transport(o.options.DNSServer)
	if !found {
		return E.New("tailcat: dns server not found: ", o.options.DNSServer)
	}
	// The sidecar's lookups must leave directly, never through a Tailcat profile again.
	if referrer, ok := dnsServer.(adapter.Referrer); ok {
		if detours, _ := referrer.References(); slices.Contains(detours, o.Tag()) {
			return E.New("tailcat: dns server ", o.options.DNSServer, " detours through ", o.Tag())
		}
	}
	o.dnsServer = dnsServer
	listener, err := listenPrivate(o.options.DNSSocket)
	if err != nil {
		return E.Cause(err, "tailcat: listen ", o.options.DNSSocket)
	}
	scope.Add(listener.Close)
	go o.serveDNS(listener)
	return nil
}

// socketDir holds every Tailcat socket, relative to the core's working directory (the app's no_backup/). A
// configuration, generated or custom, can only name entries directly in it.
const socketDir = "tailcat"

var socketName = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`)

func inSocketDir(path string) bool {
	parent, name := filepath.Split(path)
	return parent == socketDir+"/" && socketName.MatchString(name)
}

// listenPrivate binds path in the socket directory, which it creates 0700 or accepts only as a directory (not a
// link) of this UID with that mode. It changes nothing it refuses: the only file it removes is a socket of this
// UID that refuses connections, left by a core that was killed. The socket is made 0600 after bind rather than
// through umask, which is process-wide; it is a socket this call just created in a directory only this UID can
// enter, checked again without following links.
func listenPrivate(path string) (*net.UnixListener, error) {
	if err := os.Mkdir(socketDir, 0o700); err != nil && !os.IsExist(err) {
		return nil, err
	}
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
	if err := os.Chmod(path, 0o600); err != nil {
		listener.Close()
		return nil, err
	}
	if err := checkOwned(path, false, 0o600); err != nil {
		listener.Close()
		return nil, err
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

func (o *Outbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	ctx, metadata := adapter.ExtendContext(ctx)
	metadata.Outbound = o.Tag()
	metadata.Destination = destination
	switch N.NetworkName(network) {
	case N.NetworkTCP:
		o.logger.InfoContext(ctx, "outbound connection to ", destination)
		return o.client.DialContext(ctx, network, destination)
	case N.NetworkUDP:
		o.logger.InfoContext(ctx, "outbound UoT connect packet connection to ", destination)
		return o.uotClient.DialContext(ctx, network, destination)
	}
	return nil, E.Extend(N.ErrUnknownNetwork, network)
}

func (o *Outbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	ctx, metadata := adapter.ExtendContext(ctx)
	metadata.Outbound = o.Tag()
	metadata.Destination = destination
	o.logger.InfoContext(ctx, "outbound UoT packet connection to ", destination)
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
	if !samePeerUID(conn) {
		return
	}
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
		if _, err := conn.Write(append(binary.BigEndian.AppendUint16(nil, uint16(len(response))), response...)); err != nil {
			return
		}
	}
}

// exchange asks the configured server directly, outside the DNS rules, with a context of its own: no connection
// metadata from an app, bounded by the core's DNS timeout, ended when the core closes.
func (o *Outbound) exchange(query *mDNS.Msg) *mDNS.Msg {
	if len(query.Question) != 1 || reservedName(query.Question[0].Name) {
		return reply(query, mDNS.RcodeRefused)
	}
	ctx, cancel := context.WithTimeout(o.ctx, C.DNSTimeout)
	defer cancel()
	response, err := o.dnsServer.Exchange(ctx, query)
	if err != nil {
		o.logger.Debug("tailcat dns: ", err)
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
