package sstp

import (
	"context"
	"net"
	"testing"
	"time"

	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

type pipeDialer struct {
	N.Dialer
	conn net.Conn
}

func (d pipeDialer) DialContext(context.Context, string, M.Socksaddr) (net.Conn, error) {
	return d.conn, nil
}

func TestSessionCancellationStopsStalledWrite(t *testing.T) {
	client, peer := net.Pipe()
	defer peer.Close()
	defer client.Close()
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	conn, err := (sessionDialer{pipeDialer{conn: client}}).DialContext(ctx, N.NetworkTCP, M.Socksaddr{})
	if err != nil {
		t.Fatal(err)
	}
	done := make(chan error, 1)
	go func() {
		_, err := conn.Write([]byte("data"))
		done <- err
	}()
	if _, err := peer.Read(make([]byte, 1)); err != nil {
		t.Fatal(err)
	}
	cancel()
	select {
	case err := <-done:
		if err == nil {
			t.Fatal("stalled write unexpectedly succeeded")
		}
	case <-time.After(time.Second):
		t.Fatal("session cancellation did not unblock write")
	}
}
