package main

import (
	"errors"
	"net"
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
	protectTimeout    = 5 * time.Second // the protect server's own deadline
)

// protector hands each INET socket to libcore's protect server (VpnService.protect) before it is used and
// remembers the kernel inodes of the sockets it protected, which audit compares with the open ones.
type protector struct {
	path   string
	ev     *events
	mu     sync.Mutex
	inodes map[uint64]bool
}

// protect sends fd with one data byte over SCM_RIGHTS and requires the answer 1. Anything else fails the dial
// that owns the socket, so the socket is closed, never used.
func (p *protector) protect(fd int) error {
	var stat syscall.Stat_t
	if err := syscall.Fstat(fd, &stat); err != nil {
		return err
	}
	if err := p.send(fd); err != nil {
		p.ev.fail("protect_refused")
		return errors.Join(errProtectRefused, err)
	}
	p.mu.Lock()
	p.inodes[uint64(stat.Ino)] = true
	p.mu.Unlock()
	return nil
}

func (p *protector) send(fd int) error {
	conn, err := net.DialUnix("unix", nil, &net.UnixAddr{Name: p.path, Net: "unix"})
	if err != nil {
		return err
	}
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

// audit counts this process's open INET sockets and those among them that were never protected, by socket
// inode, and forgets protected inodes that are no longer open.
func (p *protector) audit() (inet, unprotected int) {
	entries, _ := os.ReadDir("/proc/self/fd")
	open := map[uint64]bool{}
	for _, entry := range entries {
		link, err := os.Readlink("/proc/self/fd/" + entry.Name())
		inode, found := strings.CutPrefix(link, "socket:[")
		if err != nil || !found {
			continue
		}
		number, err := strconv.ParseUint(strings.TrimSuffix(inode, "]"), 10, 64)
		fd, fdErr := strconv.Atoi(entry.Name())
		if err != nil || fdErr != nil {
			continue
		}
		domain, err := unix.GetsockoptInt(fd, unix.SOL_SOCKET, unix.SO_DOMAIN)
		if err != nil || (domain != unix.AF_INET && domain != unix.AF_INET6) {
			continue
		}
		// The descriptor number is only a handle for this instant; the inode names the socket.
		if after, err := os.Readlink("/proc/self/fd/" + entry.Name()); err != nil || after != link {
			continue
		}
		open[number] = true
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	for inode := range p.inodes {
		if !open[inode] {
			delete(p.inodes, inode)
		}
	}
	for inode := range open {
		inet++
		if !p.inodes[inode] {
			unprotected++
		}
	}
	return inet, unprotected
}
