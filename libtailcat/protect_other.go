//go:build !android

package main

// protectPathRequired is false off Android only, where a run without TAILCAT_PROTECT_PATH is the host test mode.
var protectPathRequired = false

// installProtect does nothing off Android, where netns has no protect hook; the relay list fetch still gets
// the protect server from installHTTP, so host tests can trace that fetch's sockets.
func installProtect(*protector) {}
