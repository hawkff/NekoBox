package main

import (
	"encoding/json"
	"errors"
	"net"
	"net/netip"
	"sync"

	"tailscale.com/net/netmon"
)

// platformInterface is one interface as the app lists them: the shape libcore's Tailscale getter reads.
type platformInterface struct {
	Name         string   `json:"name"`
	Index        int      `json:"index"`
	MTU          int      `json:"mtu"`
	Up           bool     `json:"up"`
	Loopback     bool     `json:"loopback"`
	PointToPoint bool     `json:"pointToPoint"`
	Multicast    bool     `json:"multicast"`
	Addresses    []string `json:"addresses"`
}

// interfaceList is the device's network interfaces as the app last sent them: in the config line, then in each
// {"cmd":"interfaces"}. The Android build serves it to netmon in place of net.Interfaces, whose netlink bind SELinux
// denies to apps, from before the sidecar serves anything (the config must carry a list there), and never asks the
// system. The addresses are data: netmon and magicsock read them, nothing here binds or dials them.
type interfaceList struct {
	mu      sync.Mutex
	list    []netmon.Interface
	monitor *netmon.Monitor // the client's, once it made one
}

// get is the interface getter: the last list.
func (l *interfaceList) get() ([]netmon.Interface, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.list, nil
}

// watch keeps the client's network monitor, which set asks to look again. The monitor read its first state before
// it got here, so it looks again now: a list that came in between is not missed.
func (l *interfaceList) watch(monitor *netmon.Monitor) {
	l.mu.Lock()
	l.monitor = monitor
	l.mu.Unlock()
	monitor.Poll()
}

// update takes an {"cmd":"interfaces","default_interface":"wlan0","interfaces":[...]} command. A malformed one changes
// nothing.
func (l *interfaceList) update(command []byte) error {
	var request struct {
		DefaultInterface string               `json:"default_interface"`
		Interfaces       *[]platformInterface `json:"interfaces"`
	}
	if err := json.Unmarshal(command, &request); err != nil {
		return err
	}
	return l.set(request.DefaultInterface, request.Interfaces)
}

// set replaces the list, sets the default route interface and asks the monitor to compare: it tells the client only
// when something changed. Every name must be set and unique and every address a prefix, or the whole list is refused;
// no list at all is refused too, and an empty list is a device without networks.
func (l *interfaceList) set(defaultName string, interfaces *[]platformInterface) error {
	if interfaces == nil {
		return errors.New("interfaces: no list")
	}
	list := make([]netmon.Interface, 0, len(*interfaces))
	names := map[string]bool{}
	for _, it := range *interfaces {
		if it.Name == "" || names[it.Name] {
			return errors.New("interfaces: a name is empty or repeated")
		}
		names[it.Name] = true
		var flags net.Flags
		if it.Up {
			flags |= net.FlagUp | net.FlagRunning
		}
		if it.Loopback {
			flags |= net.FlagLoopback
		}
		if it.PointToPoint {
			flags |= net.FlagPointToPoint
		}
		if it.Multicast {
			flags |= net.FlagMulticast
		}
		// Never nil: an interface without AltAddrs has netmon ask the kernel for its addresses.
		addresses := make([]net.Addr, 0, len(it.Addresses))
		for _, address := range it.Addresses {
			prefix, err := netip.ParsePrefix(address)
			if err != nil {
				return err
			}
			addresses = append(addresses, &net.IPNet{IP: prefix.Addr().AsSlice(), Mask: net.CIDRMask(prefix.Bits(), prefix.Addr().BitLen())})
		}
		list = append(list, netmon.Interface{
			Interface: &net.Interface{Index: it.Index, MTU: it.MTU, Name: it.Name, Flags: flags},
			AltAddrs:  addresses,
		})
	}
	l.mu.Lock()
	l.list = list
	monitor := l.monitor
	l.mu.Unlock()
	setDefaultRouteInterface(defaultName)
	if monitor != nil {
		monitor.Poll()
	}
	return nil
}
