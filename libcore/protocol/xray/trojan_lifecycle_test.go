package xray

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"sync"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"

	"github.com/xtls/xray-core/transport/internet"
)

func TestXrayPeerXHTTPTrojanLifecycle(t *testing.T) {
	target := serveXHTTPPeerTLS(t, xhttpPeerCertificate(t), http.NotFoundHandler(), internet.FinalMask{})
	fixture := setupXHTTPPeer(t, target, "trojan", "stream-up",
		xhttpPeerLeg{"h3", "h3", ""}, xhttpPeerLeg{"reality-header", "reality", maskPeerTCPHeader})
	out := fixture.peer.outbound(t, "xray-trojan")
	defer func() {
		if t.Failed() {
			p := fixture.peer
			t.Logf("GET=%d/%d POST=%d/%d sessions=%d peer=%v first=%d rx=%d tx=%d",
				fixture.gets.Load(), fixture.getStatus.Load(), fixture.posts.Load(), fixture.postStatus.Load(),
				p.accepted.Load(), p.result.Load(), p.firstRead.Load(), p.received.Load(), p.sent.Load())
		}
	}()
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	defer cancel()
	deadline, _ := ctx.Deadline()
	dest := M.ParseSocksaddr("127.0.0.1:7")
	open := func(id byte) (net.Conn, error) {
		conn, err := out.DialContext(ctx, "tcp", dest)
		if err != nil {
			return nil, fmt.Errorf("stream %d dial: %s", id, peerError(err))
		}
		t.Cleanup(func() { conn.Close() })
		if err := conn.SetDeadline(deadline); err != nil {
			return nil, err
		}
		return conn, trojanXHTTPEcho(conn, id)
	}

	fixture.delay.Store(int64(30 * time.Millisecond))
	var streams [3]net.Conn
	var workers sync.WaitGroup
	for i := range streams {
		workers.Go(func() {
			conn, err := open(byte(i + 1))
			if err != nil {
				t.Errorf("delayed stream %d: %v", i, err)
			}
			streams[i] = conn
		})
	}
	workers.Wait()
	if t.Failed() {
		return
	}
	fixture.delay.Store(0)
	peerCheck(t, streams[0].Close())
	for i, conn := range streams[1:] {
		peerCheck(t, trojanXHTTPEcho(conn, byte(10+i)))
	}

	out.(adapter.InterfaceUpdateListener).InterfaceUpdated(ctx)
	fresh, err := open(20)
	peerCheck(t, err)
	for i, conn := range streams[1:] {
		if n, err := conn.Read(make([]byte, 1)); n != 0 || !E.IsClosed(err) {
			t.Fatalf("old stream %d after reset: read %d bytes, %s", i+1, n, peerError(err))
		}
	}
	const want = int32(len(streams) + 1)
	if gets, posts, sessions := fixture.gets.Load(), fixture.posts.Load(), fixture.peer.accepted.Load(); gets != want || posts != want || sessions != want {
		t.Fatalf("got %d GET, %d POST, %d sessions; want %d each", gets, posts, sessions, want)
	}

	// XHTTP detaches establishment from the caller. Cancel before GotConn and
	// release the late request only once the outbound has returned.
	probe, stop := context.WithCancel(ctx)
	defer stop()
	release := make(chan struct{})
	probe = httptrace.WithClientTrace(probe, &httptrace.ClientTrace{GetConn: func(string) {
		stop()
		select {
		case <-release:
		case <-ctx.Done():
		}
	}})
	conn, err := out.DialContext(probe, "tcp", dest)
	close(release)
	if conn != nil {
		conn.Close()
		t.Fatal("canceled dial returned a stream")
	}
	if !errors.Is(err, context.Canceled) || ctx.Err() != nil {
		t.Fatalf("cancel during establishment: %s, test context: %v", peerError(err), ctx.Err())
	}
	peerCheck(t, trojanXHTTPEcho(fresh, 21))
	_, err = open(22)
	peerCheck(t, err)
}

func trojanXHTTPEcho(conn net.Conn, id byte) error {
	for _, payload := range [][]byte{{id}, bytes.Repeat([]byte{0, 0xff, id}, 2048)} {
		if n, err := conn.Write(payload); err != nil || n != len(payload) {
			return fmt.Errorf("stream %d wrote %d/%d bytes: %s", id, n, len(payload), peerError(err))
		}
		reply := make([]byte, len(payload))
		if n, err := io.ReadFull(conn, reply); err != nil {
			return fmt.Errorf("stream %d read %d/%d bytes: %s", id, n, len(payload), peerError(err))
		}
		if !bytes.Equal(reply, payload) {
			return fmt.Errorf("stream %d: mismatched %d-byte echo", id, len(payload))
		}
	}
	return nil
}
