package main

import (
	"bytes"
	"io"
	"net"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"
)

// fakeProtectServer accepts protect requests at path and answers each with answer (nil: no byte). With
// closeFirst it hangs up before reading anything.
func fakeProtectServer(t *testing.T, path string, answer []byte, closeFirst bool) {
	t.Helper()
	listener, err := net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { listener.Close() })
	go func() {
		for {
			conn, err := listener.AcceptUnix()
			if err != nil {
				return
			}
			go func() {
				defer conn.Close()
				if closeFirst {
					return
				}
				oob := make([]byte, syscall.CmsgSpace(4))
				_, oobn, _, _, err := conn.ReadMsgUnix(make([]byte, 1), oob)
				if err != nil {
					return
				}
				messages, _ := syscall.ParseSocketControlMessage(oob[:oobn])
				if len(messages) != 1 {
					t.Error("no descriptor sent")
					return
				}
				fds, _ := syscall.ParseUnixRights(&messages[0])
				for _, fd := range fds {
					syscall.Close(fd)
				}
				if answer != nil {
					conn.Write(answer)
					return
				}
				time.Sleep(2 * time.Second)
			}()
		}
	}()
}

func udpSocket(t *testing.T) (*net.UDPConn, int) {
	t.Helper()
	conn, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	raw, _ := conn.SyscallConn()
	var fd int
	raw.Control(func(descriptor uintptr) { fd = int(descriptor) })
	return conn, fd
}

func TestProtectClient(t *testing.T) {
	previous := protectTimeout
	protectTimeout = 300 * time.Millisecond
	defer func() { protectTimeout = previous }()
	for _, test := range []struct {
		name       string
		answer     []byte
		closeFirst bool
		missing    bool
		ok         bool
	}{
		{name: "protected", answer: []byte{1}, ok: true},
		{name: "no byte"},
		{name: "refused", answer: []byte{0}},
		{name: "wrong byte", answer: []byte{2}},
		{name: "closed", closeFirst: true},
		{name: "missing", missing: true},
	} {
		t.Run(test.name, func(t *testing.T) {
			path := filepath.Join(shortDir(t), "protect.sock")
			if !test.missing {
				fakeProtectServer(t, path, test.answer, test.closeFirst)
			}
			var out bytes.Buffer
			p := &protector{path: path, ev: &events{out: &out}, inodes: map[uint64]bool{}}
			_, fd := udpSocket(t)
			err := p.protect(fd)
			if (err == nil) != test.ok {
				t.Fatalf("protect: %v", err)
			}
			refused := strings.Contains(out.String(), `{"code":"protect_refused","event":"error"}`)
			if refused == test.ok || len(p.inodes) != map[bool]int{true: 1}[test.ok] {
				t.Fatalf("events %q, protected inodes %d", out.String(), len(p.inodes))
			}
		})
	}
}

func TestAuditCountsSocketsByInode(t *testing.T) {
	path := filepath.Join(shortDir(t), "protect.sock")
	fakeProtectServer(t, path, []byte{1}, false)
	p := &protector{path: path, ev: &events{out: io.Discard}, inodes: map[uint64]bool{}}
	inet, unprotected := p.audit()
	protected, fd := udpSocket(t)
	if err := p.protect(fd); err != nil {
		t.Fatal(err)
	}
	udpSocket(t)
	tcp, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer tcp.Close()
	if gotInet, gotUnprotected := p.audit(); gotInet != inet+3 || gotUnprotected != unprotected+2 {
		t.Fatalf("audit %d/%d, before %d/%d", gotInet, gotUnprotected, inet, unprotected)
	}
	// A new socket that reuses the closed one's descriptor number is still unprotected.
	protected.Close()
	reused, _ := udpSocket(t)
	defer reused.Close()
	if gotInet, gotUnprotected := p.audit(); gotInet != inet+3 || gotUnprotected != unprotected+3 || len(p.inodes) != 0 {
		t.Fatalf("after reuse: audit %d/%d, protected inodes %d", gotInet, gotUnprotected, len(p.inodes))
	}
}
