package main

import (
	"encoding/json"
	"errors"
	"net"
	"net/netip"
	"sync"

	"tailscale.com/net/netmon"
)

// interfaceList is the device's network interfaces as the app last sent them ({"cmd":"interfaces"}). The Android build
// serves it to netmon in place of net.Interfaces, whose netlink bind SELinux denies to apps. The addresses are data:
// netmon and magicsock read them, nothing here binds or dials them.
type interfaceList struct {
	mu       sync.Mutex
	received bool
	list     []netmon.Interface
	monitor  *netmon.Monitor // the client's, once it made one
}

// get is the interface getter: the last list, or netmon's own source until the first list came. An empty list would
// tell magicsock the network is down.
func (l *interfaceList) get() ([]netmon.Interface, error) {
	l.mu.Lock()
	received, list := l.received, l.list
	l.mu.Unlock()
	if !received {
		return systemInterfaces()
	}
	return list, nil
}

// watch keeps the client's network monitor, which update asks to look again. The monitor read its first state before
// it got here, so it looks again now: a list that came in between is not missed.
func (l *interfaceList) watch(monitor *netmon.Monitor) {
	l.mu.Lock()
	l.monitor = monitor
	l.mu.Unlock()
	monitor.Poll()
}

// update replaces the list with the command's, sets the default route interface and asks the monitor to compare:
// it tells the client only when something changed. A malformed command changes nothing.
func (l *interfaceList) update(command []byte) error {
	list, defaultName, err := parseInterfaces(command)
	if err != nil {
		return err
	}
	l.mu.Lock()
	l.received, l.list = true, list
	monitor := l.monitor
	l.mu.Unlock()
	setDefaultRouteInterface(defaultName)
	if monitor != nil {
		monitor.Poll()
	}
	return nil
}

// parseInterfaces reads {"cmd":"interfaces","default":"wlan0","interfaces":[{"name":"wlan0","index":3,"mtu":1500,
// "up":true,"loopback":false,"pointToPoint":false,"multicast":true,"addresses":["192.0.2.10/24"]}]}, the element
// shape libcore's Tailscale getter reads. Every name must be set and unique and every address a prefix, or the
// whole list is refused; an empty list is a device without networks.
func parseInterfaces(command []byte) (list []netmon.Interface, defaultName string, err error) {
	var request struct {
		Default    string `json:"default"`
		Interfaces *[]struct {
			Name         string   `json:"name"`
			Index        int      `json:"index"`
			MTU          int      `json:"mtu"`
			Up           bool     `json:"up"`
			Loopback     bool     `json:"loopback"`
			PointToPoint bool     `json:"pointToPoint"`
			Multicast    bool     `json:"multicast"`
			Addresses    []string `json:"addresses"`
		} `json:"interfaces"`
	}
	if err := json.Unmarshal(command, &request); err != nil {
		return nil, "", err
	}
	if request.Interfaces == nil {
		return nil, "", errors.New("interfaces: no list")
	}
	list = make([]netmon.Interface, 0, len(*request.Interfaces))
	names := map[string]bool{}
	for _, it := range *request.Interfaces {
		if it.Name == "" || names[it.Name] {
			return nil, "", errors.New("interfaces: a name is empty or repeated")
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
				return nil, "", err
			}
			addresses = append(addresses, &net.IPNet{IP: prefix.Addr().AsSlice(), Mask: net.CIDRMask(prefix.Bits(), prefix.Addr().BitLen())})
		}
		list = append(list, netmon.Interface{
			Interface: &net.Interface{Index: it.Index, MTU: it.MTU, Name: it.Name, Flags: flags},
			AltAddrs:  addresses,
		})
	}
	return list, request.Default, nil
}

// systemInterfaces is netmon's own source: net.Interfaces, else tailcat's Android fallback.
func systemInterfaces() ([]netmon.Interface, error) {
	interfaces, err := net.Interfaces()
	if err != nil {
		if fallback, ok := netmon.HookInterfacesFallback.GetOk(); ok {
			if list, fallbackErr := fallback(); fallbackErr == nil {
				return list, nil
			}
		}
		return nil, err
	}
	list := make([]netmon.Interface, len(interfaces))
	for i := range interfaces {
		list[i].Interface = &interfaces[i]
	}
	return list, nil
}
