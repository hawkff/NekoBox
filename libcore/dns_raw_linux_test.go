package libcore

import (
	"context"
	"errors"
	"os"
	"runtime"
	"testing"
	"time"

	mDNS "github.com/miekg/dns"
	"golang.org/x/sys/unix"
)

type rawTransport struct{ LocalDNSTransport }

func (rawTransport) Raw() bool            { return true }
func (rawTransport) NetworkHandle() int64 { return 0 }

func TestACanceledRawQueryReturnsAtOnce(t *testing.T) {
	previous := rawQueryFunc
	entered, hold, left := make(chan struct{}), make(chan struct{}), make(chan struct{})
	rawQueryFunc = func(int64, []byte) ([]byte, error) {
		defer close(left)
		close(entered)
		<-hold
		return nil, errors.New("no answer")
	}
	t.Cleanup(func() {
		close(hold)
		<-left
		rawQueryFunc = previous
	})
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	transport := &platformLocalDNSTransport{iif: rawTransport{}, raw: true}
	done := make(chan error, 1)
	go func() {
		_, err := transport.Exchange(ctx, new(mDNS.Msg).SetQuestion("example.invalid.", mDNS.TypeA))
		done <- err
	}()
	<-entered
	cancel()
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) {
			t.Fatal(err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("a canceled query waited for the system resolver")
	}
}

func TestPollReadableSurvivesSignals(t *testing.T) {
	reader, writer, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	defer reader.Close()
	defer writer.Close()
	fd := int(reader.Fd())
	thread, result := make(chan int, 1), make(chan error, 1)
	go func() {
		runtime.LockOSThread()
		defer runtime.UnlockOSThread()
		thread <- unix.Gettid()
		result <- pollReadable(fd, 10*time.Second)
	}()
	tid := <-thread
	for range 10 {
		time.Sleep(10 * time.Millisecond)
		// The signal the Go runtime preempts threads with.
		if err := unix.Tgkill(os.Getpid(), tid, unix.SIGURG); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := writer.Write([]byte{1}); err != nil {
		t.Fatal(err)
	}
	if err := <-result; err != nil {
		t.Fatal(err)
	}
	if err := pollReadable(fd, 0); err != nil {
		t.Fatal("a readable pipe:", err)
	}
	if _, err := reader.Read(make([]byte, 1)); err != nil {
		t.Fatal(err)
	}
	if err := pollReadable(fd, 20*time.Millisecond); err != context.DeadlineExceeded {
		t.Fatal("an empty pipe:", err)
	}
}
