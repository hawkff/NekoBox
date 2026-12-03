//go:build !android

package main

// interfacesRequired is false off Android only, where netmon keeps net.Interfaces; tests set it as the build would.
var interfacesRequired = false

// installInterfaces does nothing off Android: netmon keeps net.Interfaces, and the host build's tests run as before.
func installInterfaces(*interfaceList) {}

func setDefaultRouteInterface(string) {}
