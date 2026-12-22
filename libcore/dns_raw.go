package libcore

import (
	"context"
	"time"

	"golang.org/x/sys/unix"
)

// rawQueryFunc sends one packed query to the system resolver of a network. It is nil before Android 10.
var rawQueryFunc func(networkHandle int64, request []byte) ([]byte, error)

// queryRaw returns when ctx ends, though the query it leaves behind holds its thread until its own timeout.
func queryRaw(ctx context.Context, networkHandle int64, request []byte) ([]byte, error) {
	type result struct {
		packet []byte
		err    error
	}
	done := make(chan result, 1)
	go func() {
		packet, err := rawQueryFunc(networkHandle, request)
		done <- result{packet, err}
	}()
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case r := <-done:
		return r.packet, r.err
	}
}

// pollReadable waits until fd can be read. A signal to the thread, such as the Go runtime's own, does not end the wait.
func pollReadable(fd int, timeout time.Duration) error {
	deadline := time.Now().Add(timeout)
	fds := []unix.PollFd{{Fd: int32(fd), Events: unix.POLLIN | unix.POLLERR}}
	for {
		ready, err := unix.Poll(fds, int(max(0, time.Until(deadline).Milliseconds())))
		switch {
		case err == unix.EINTR:
			continue
		case err != nil:
			return err
		case ready == 0:
			return context.DeadlineExceeded
		}
		return nil
	}
}
