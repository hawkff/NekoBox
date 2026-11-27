package main

import "tailscale.com/net/netns"

// protectPathRequired: an Android run without TAILCAT_PROTECT_PATH is refused; there is no unprotected mode.
var protectPathRequired = true

// installProtect routes the library's sockets through p by netns (kept enabled on Android by
// tailcat-android.patch); the relay list fetch gets p from installHTTP.
func installProtect(p *protector) {
	netns.SetAndroidProtectFunc(p.protect)
}
