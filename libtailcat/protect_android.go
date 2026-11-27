package main

import "tailscale.com/net/netns"

// installProtect routes every INET socket through p: the library's sockets through netns (kept enabled on
// Android by tailcat-android.patch), the relay list fetch through http.DefaultTransport.
func installProtect(p *protector) {
	netns.SetAndroidProtectFunc(p.protect)
	installHTTPProtect(p)
}
