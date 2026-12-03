package main

import (
	"github.com/tailscale/tailcat"
	"tailscale.com/net/netmon"
)

// interfacesRequired: an Android config must carry the interface list; netmon never asks the system there.
var interfacesRequired = true

// installInterfaces makes l netmon's interface source and gives it the client's network monitor
// (tailcat.NetMonHook, from tailcat-android.patch): Android lets an app neither bind netlink nor watch it. With a
// getter registered netmon consults neither net.Interfaces nor tailcat's fallback, whose UDP dial is unprotected.
func installInterfaces(l *interfaceList) {
	netmon.RegisterInterfaceGetter(l.get)
	tailcat.NetMonHook = l.watch
}

// setDefaultRouteInterface is the only source of netmon's default route on Android; a change is major (sockets are
// rebound) only when that interface is up.
func setDefaultRouteInterface(name string) {
	netmon.UpdateLastKnownDefaultRouteInterface(name)
}
