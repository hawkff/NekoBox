//go:build !android

package main

// installInterfaces does nothing off Android: netmon keeps net.Interfaces, and the host build's tests run as before.
func installInterfaces(*interfaceList) {}

func setDefaultRouteInterface(string) {}
