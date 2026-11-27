package main

import (
	"context"
	"errors"
	"net"
	"net/http"
	"os"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"golang.org/x/sys/unix"
)

var (
	errProtectRefused = errors.New("socket protection refused")
	errScanIncomplete = errors.New("socket scan incomplete")
	protectTimeout    = 5 * time.Second // the protect server's own deadline
	procFDDir         = "/proc/self/fd"
	afterSnapshot     = func() {} // tests: runs while audit holds the ledger
)

const (
	ledgerPruneAt     = 64                     // protected inodes kept before closed ones are forgotten
	socketTraceEvery  = 500 * time.Millisecond // how often diag.socket_events looks for closed sockets
	fdChangedAttempts = 3
)

// protector hands each INET socket to libcore's protect server (VpnService.protect) before it is used and
// keeps a ledger of the kernel inodes of the sockets it protected, which audit compares with the open ones.
// With trace (diag.socket_events, debug builds only) it prints each socket's inode when it is protected or
// refused and when it is seen closed, so a test can match every socket with the protect server's answers.
type protector struct {
	path   string
	ev     *events
	trace  bool
	mu     sync.Mutex
	inodes map[uint64]bool
}

func (p *protector) traceEvent(inode uint64, state string) {
	if p.trace {
		p.ev.emit(map[string]any{"event": "socket", "inode": inode, "state": state})
	}
}

// protect sends fd with one data byte over SCM_RIGHTS and requires the answer 1. Anything else fails the dial
// that owns the socket, so the socket is closed, never used.
func (p *protector) protect(fd int) error {
	var stat syscall.Stat_t
	if err := syscall.Fstat(fd, &stat); err != nil {
		return err
	}
	inode := uint64(stat.Ino)
	if err := p.send(fd); err != nil {
		p.ev.fail("protect_refused")
		p.traceEvent(inode, "refused")
		return errors.Join(errProtectRefused, err)
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	p.inodes[inode] = true
	p.traceEvent(inode, "protected")
	if len(p.inodes) > ledgerPruneAt {
		if open, err := openSockets(); err == nil {
			p.forgetClosedLocked(open)
		}
	}
	return nil
}

// installHTTPProtect gives the relay list fetch (http.DefaultClient, outside netns) the same protection.
func installHTTPProtect(p *protector) {
	dialer := &net.Dialer{Timeout: 30 * time.Second, KeepAlive: 30 * time.Second, Control: func(_, _ string, raw syscall.RawConn) error {
		var protectErr error
		if err := raw.Control(func(fd uintptr) { protectErr = p.protect(int(fd)) }); err != nil {
			return err
		}
		return protectErr
	}}
	http.DefaultTransport.(*http.Transport).DialContext = dialer.DialContext
}

func (p *protector) send(fd int) error {
	ctx, cancel := context.WithTimeout(context.Background(), protectTimeout)
	defer cancel()
	dialed, err := dialOwnSocket(ctx, p.path)
	if err != nil {
		return err
	}
	conn := dialed.(*net.UnixConn)
	defer conn.Close()
	conn.SetDeadline(time.Now().Add(protectTimeout))
	if _, _, err := conn.WriteMsgUnix([]byte{1}, syscall.UnixRights(fd), nil); err != nil {
		return err
	}
	answer := make([]byte, 1)
	if n, err := conn.Read(answer); err != nil || n != 1 || answer[0] != 1 {
		return errors.Join(errProtectRefused, err)
	}
	return nil
}

// openSockets lists the inodes of this process's open INET sockets. The descriptor number is only a handle for
// the instant of the scan; a descriptor whose target changes during the scan is read again. Any failure but a
// descriptor that closed meanwhile makes the scan incomplete.
func openSockets() (map[uint64]bool, error) {
	entries, err := os.ReadDir(procFDDir)
	if err != nil {
		return nil, errors.Join(errScanIncomplete, err)
	}
	open := map[uint64]bool{}
	for _, entry := range entries {
		fd, err := strconv.Atoi(entry.Name())
		if err != nil {
			return nil, errScanIncomplete
		}
		for attempt := 0; ; attempt++ {
			if attempt == fdChangedAttempts {
				return nil, errScanIncomplete
			}
			link, err := os.Readlink(procFDDir + "/" + entry.Name())
			if errors.Is(err, os.ErrNotExist) {
				break
			}
			if err != nil {
				return nil, errors.Join(errScanIncomplete, err)
			}
			inodeText, isSocket := strings.CutPrefix(link, "socket:[")
			if !isSocket {
				break
			}
			inode, err := strconv.ParseUint(strings.TrimSuffix(inodeText, "]"), 10, 64)
			if err != nil {
				return nil, errScanIncomplete
			}
			domain, domainErr := unix.GetsockoptInt(fd, unix.SOL_SOCKET, unix.SO_DOMAIN)
			if after, err := os.Readlink(procFDDir + "/" + entry.Name()); err != nil || after != link {
				continue
			}
			if domainErr != nil {
				return nil, errors.Join(errScanIncomplete, domainErr)
			}
			if domain == unix.AF_INET || domain == unix.AF_INET6 {
				open[inode] = true
			}
			break
		}
	}
	return open, nil
}

// forgetClosedLocked drops ledger entries of sockets not in open. p.mu is held, so no protection registered
// after the scan can be dropped.
func (p *protector) forgetClosedLocked(open map[uint64]bool) {
	for inode := range p.inodes {
		if !open[inode] {
			delete(p.inodes, inode)
			p.traceEvent(inode, "closed")
		}
	}
}

// audit counts this process's open INET sockets and those among them that were never protected, by socket
// inode. The ledger stays locked from the scan to the count, so a protection that completes meanwhile is
// counted by the next audit, never forgotten. A socket whose protection is still in flight counts as
// unprotected: it is not used before the answer.
func (p *protector) audit() (inet, unprotected int, err error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	open, err := openSockets()
	if err != nil {
		return 0, 0, err
	}
	afterSnapshot()
	p.forgetClosedLocked(open)
	for inode := range open {
		inet++
		if !p.inodes[inode] {
			unprotected++
		}
	}
	return inet, unprotected, nil
}

// traceClosed reports protected sockets as they close, by looking every socketTraceEvery.
func (p *protector) traceClosed() {
	for range time.Tick(socketTraceEvery) {
		p.mu.Lock()
		if open, err := openSockets(); err == nil {
			p.forgetClosedLocked(open)
		}
		p.mu.Unlock()
	}
}
