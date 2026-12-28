package xray

import (
	"context"
	"errors"
	"net"
	"syscall"
	"testing"
	"time"

	M "github.com/sagernet/sing/common/metadata"
	"github.com/xtls/xray-core/common/buf"
)

func TestDatagramBoundaries(t *testing.T) {
	local, peer := net.Pipe()
	defer peer.Close()
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	conn := &packetConn{&connection{local, cancel}, M.ParseSocksaddr("192.0.2.1:53"), singleXUDPPayload, buf.Size}
	defer conn.Close()
	conn.SetDeadline(time.Now().Add(2 * time.Second))
	if _, err := conn.WriteTo([]byte("wrong target"), M.ParseSocksaddr("192.0.2.2:53")); !errors.Is(err, net.ErrWriteToConnected) {
		t.Fatalf("unexpected target: %v", err)
	}
	if _, err := conn.Write(make([]byte, buf.Size)); !errors.Is(err, syscall.EMSGSIZE) {
		t.Fatalf("oversized datagram: %v", err)
	}
	go func() {
		peer.Write([]byte("first"))
		peer.Write([]byte("next"))
	}()
	for _, want := range []string{"fi", "ne"} {
		var p [2]byte
		n, _, err := conn.ReadFrom(p[:])
		if err != nil || string(p[:n]) != want {
			t.Fatalf("read %q, %v; want %q", p[:n], err, want)
		}
	}
	conn.Close()
	if ctx.Err() == nil {
		t.Fatal("closing a link did not cancel its dispatch")
	}
}
