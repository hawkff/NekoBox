//go:build !android

package main

// installProtect protects only the relay list fetch off Android, where netns has no protect hook: enough for
// host tests to trace that fetch's sockets through a protect server.
func installProtect(p *protector) {
	installHTTPProtect(p)
}
