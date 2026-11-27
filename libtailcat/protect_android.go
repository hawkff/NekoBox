package main

import "tailscale.com/net/netns"

// installProtect routes the library's sockets through p by netns (kept enabled on Android by
// tailcat-android.patch); the relay list fetch gets p from installHTTP.
func installProtect(p *protector) {
	netns.SetAndroidProtectFunc(p.protect)
}
