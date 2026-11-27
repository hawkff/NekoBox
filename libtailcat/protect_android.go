package main

import (
	"net"
	"net/http"
	"syscall"
	"time"

	"tailscale.com/net/netns"
)

// installProtect routes every INET socket through p: the library's sockets through netns (kept enabled on
// Android by tailcat-android.patch), the relay list fetch through http.DefaultTransport.
func installProtect(p *protector) {
	netns.SetAndroidProtectFunc(p.protect)
	dialer := &net.Dialer{Timeout: 30 * time.Second, KeepAlive: 30 * time.Second, Control: func(_, _ string, raw syscall.RawConn) error {
		var protectErr error
		if err := raw.Control(func(fd uintptr) { protectErr = p.protect(int(fd)) }); err != nil {
			return err
		}
		return protectErr
	}}
	http.DefaultTransport.(*http.Transport).DialContext = dialer.DialContext
}
