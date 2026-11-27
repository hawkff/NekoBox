//go:build !android

package main

// installProtect does nothing off Android, where netns has no protect hook; the relay list fetch still gets
// the protect server from installHTTP, so host tests can trace that fetch's sockets.
func installProtect(*protector) {}
