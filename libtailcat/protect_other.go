//go:build !android

package main

// installProtect does nothing off Android: there is no VpnService to keep sockets out of.
func installProtect(*protector) {}
