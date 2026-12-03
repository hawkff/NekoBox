package main

import (
	"github.com/tailscale/tailcat"
	"tailscale.com/net/netmon"
)

// installInterfaces makes l netmon's interface source and gives it the client's network monitor
// (tailcat.NetMonHook, from tailcat-android.patch): Android lets an app neither bind netlink nor watch it.
func installInterfaces(l *interfaceList) {
	netmon.RegisterInterfaceGetter(l.get)
	tailcat.NetMonHook = l.watch
}

// setDefaultRouteInterface is the only source of netmon's default route on Android; a change is major (sockets are
// rebound) only when that interface is up.
func setDefaultRouteInterface(name string) {
	netmon.UpdateLastKnownDefaultRouteInterface(name)
}
