package main

import (
	"io"
	"net"
	"net/netip"
	"os"
	"slices"
	"strings"
	"testing"
	"time"

	"tailscale.com/net/netmon"
	"tailscale.com/util/eventbus"
)

const wlanList = `{"cmd":"interfaces","default_interface":"wlan0","interfaces":[
	{"name":"lo","index":1,"mtu":65536,"up":true,"loopback":true,"addresses":["127.0.0.1/8","::1/128"]},
	{"name":"wlan0","index":3,"mtu":1500,"up":true,"multicast":true,"addresses":["192.0.2.10/24","2001:db8::10/64"]},
	{"name":"rmnet0","index":7,"mtu":1400,"pointToPoint":true,"addresses":[]}]}`

func TestInterfaceListKeepsTheLastValidList(t *testing.T) {
	l := &interfaceList{}
	if err := l.update([]byte(wlanList)); err != nil {
		t.Fatal(err)
	}
	list, err := l.get()
	if err != nil || len(list) != 3 {
		t.Fatalf("list %v %v", list, err)
	}
	lo, wlan, cell := list[0], list[1], list[2]
	if !lo.IsLoopback() || !lo.IsUp() || len(lo.AltAddrs) != 2 {
		t.Fatalf("lo %+v %v", lo.Interface, lo.AltAddrs)
	}
	if wlan.Name != "wlan0" || wlan.Index != 3 || wlan.MTU != 1500 || !wlan.IsUp() || wlan.Flags&net.FlagMulticast == 0 {
		t.Fatalf("wlan0 %+v", wlan.Interface)
	}
	if len(wlan.AltAddrs) != 2 || wlan.AltAddrs[0].String() != "192.0.2.10/24" || wlan.AltAddrs[1].String() != "2001:db8::10/64" {
		t.Fatalf("wlan0 addresses %v", wlan.AltAddrs)
	}
	// No addresses is an empty list, never nil: nil would have netmon ask the kernel.
	if cell.IsUp() || cell.Flags&net.FlagPointToPoint == 0 || cell.AltAddrs == nil || len(cell.AltAddrs) != 0 {
		t.Fatalf("rmnet0 %+v %v", cell.Interface, cell.AltAddrs)
	}

	for _, malformed := range []string{
		`not json`,
		`{"cmd":"interfaces"}`,
		`{"cmd":"interfaces","interfaces":null}`,
		`{"cmd":"interfaces","interfaces":{"name":"wlan0"}}`,
		`{"cmd":"interfaces","interfaces":[{"name":"","addresses":[]}]}`,
		`{"cmd":"interfaces","interfaces":[{"name":"wlan0"},{"name":"wlan0"}]}`,
		`{"cmd":"interfaces","interfaces":[{"name":"wlan0","addresses":["192.0.2.10"]}]}`,
		`{"cmd":"interfaces","interfaces":[{"name":"wlan0","addresses":["fe80::1%wlan0/64"]}]}`,
		`{"cmd":"interfaces","interfaces":[{"name":"wlan0","mtu":"1500"}]}`,
	} {
		if err := l.update([]byte(malformed)); err == nil {
			t.Fatalf("accepted %s", malformed)
		}
		if again, _ := l.get(); len(again) != len(list) || again[1].Interface != wlan.Interface {
			t.Fatalf("%s replaced the list: %v", malformed, again)
		}
	}

	// A device without networks is a list too.
	if err := l.update([]byte(`{"cmd":"interfaces","interfaces":[]}`)); err != nil {
		t.Fatal(err)
	}
	if list, err := l.get(); err != nil || list == nil || len(list) != 0 {
		t.Fatalf("empty list %v %v", list, err)
	}
}

// The getter never asks the system: before a list and with an empty one netmon sees no interface at all, where the
// host's own (net.Interfaces, or tailcat's fallback) would show some.
func TestInterfaceGetterNeverAsksTheSystem(t *testing.T) {
	l := &interfaceList{}
	netmon.RegisterInterfaceGetter(l.get)
	t.Cleanup(func() { netmon.RegisterInterfaceGetter(nil) })
	if list, err := netmon.GetInterfaceList(); err != nil || len(list) != 0 {
		t.Fatalf("before a list: %d %v", len(list), err)
	}
	if err := l.update([]byte(`{"cmd":"interfaces","interfaces":[]}`)); err != nil {
		t.Fatal(err)
	}
	if list, err := netmon.GetInterfaceList(); err != nil || len(list) != 0 {
		t.Fatalf("empty list: %d %v", len(list), err)
	}
}

// A new list reaches the client's network monitor at once, also one that came while the monitor was being made; the
// same list again and a malformed one change nothing.
func TestInterfaceListTellsTheMonitorAboutChanges(t *testing.T) {
	l := &interfaceList{}
	netmon.RegisterInterfaceGetter(l.get)
	t.Cleanup(func() { netmon.RegisterInterfaceGetter(nil) })
	bus := eventbus.New()
	t.Cleanup(bus.Close)
	monitor, err := netmon.New(bus, t.Logf)
	if err != nil {
		t.Skipf("no network monitor on this host: %v", err)
	}
	t.Cleanup(func() { monitor.Close() })
	changes := make(chan *netmon.State, 8)
	monitor.RegisterChangeCallback(func(delta *netmon.ChangeDelta) { changes <- delta.CurrentState() })
	monitor.Start()

	next := func(want bool) *netmon.State {
		t.Helper()
		wait := 5 * time.Second
		if !want {
			wait = 2500 * time.Millisecond // past the monitor's one-second debounce
		}
		select {
		case state := <-changes:
			if !want {
				t.Fatalf("unexpected change %v", state)
			}
			return state
		case <-time.After(wait):
			if want {
				t.Fatal("no change")
			}
			return nil
		}
	}
	// The monitor has read its first state, and tailcat has not handed it over yet.
	if err := l.update([]byte(wlanList)); err != nil {
		t.Fatal(err)
	}
	l.watch(monitor)
	state := next(true)
	if !slices.Contains(state.InterfaceIPs["wlan0"], netip.MustParsePrefix("192.0.2.10/24")) || !state.AnyInterfaceUp() {
		t.Fatalf("state %v", state)
	}
	l.update([]byte(wlanList))
	l.update([]byte(`{"cmd":"interfaces","interfaces":[{"name":"wlan0","addresses":["bogus"]}]}`))
	next(false)

	moved := `{"cmd":"interfaces","default_interface":"wlan0","interfaces":[{"name":"wlan0","index":3,"mtu":1500,"up":true,"addresses":["198.51.100.7/24"]}]}`
	if err := l.update([]byte(moved)); err != nil {
		t.Fatal(err)
	}
	state = next(true)
	if ips := state.InterfaceIPs["wlan0"]; len(ips) != 1 || ips[0] != netip.MustParsePrefix("198.51.100.7/24") || state.Interface["lo"].Interface != nil {
		t.Fatalf("state %v", state)
	}
}

// The command neither answers nor stops the sidecar, well formed or not.
func TestRunTakesInterfaceLists(t *testing.T) {
	c := startChild(t, shortDir(t), baseConfig(t))
	if event := c.next(t); event["event"] != "listening" {
		t.Fatalf("event %v", event)
	}
	io.WriteString(c.stdin, strings.ReplaceAll(wlanList, "\n", "")+"\n")
	io.WriteString(c.stdin, "{\"cmd\":\"interfaces\",\"interfaces\":7}\n{\"cmd\":\"audit\"}\n")
	if event := c.next(t); event["event"] != "audit" {
		t.Fatalf("event %v", event)
	}
	c.stdin.Close()
	if code := c.wait(t); code != exitStop {
		t.Fatalf("exit %d", code)
	}
}

// The Android build (here through the switch it sets) serves nothing until the config brings a valid list: without
// one, or with a malformed one, the start is refused before it touches anything; with an empty one it listens.
func TestRunNeedsTheInterfacesInTheConfigOnAndroid(t *testing.T) {
	for _, interfaces := range []any{nil, []any{map[string]any{"name": ""}}, "wlan0"} {
		dir := shortDir(t)
		config := baseConfig(t)
		if interfaces != nil {
			config["interfaces"] = interfaces
		}
		c := startChild(t, dir, config, "LIBTAILCAT_TEST_INTERFACES=required")
		if code := c.wait(t); code != exitConfig {
			t.Fatalf("%v: exit %d", interfaces, code)
		}
		if entries, _ := os.ReadDir(dir); len(entries) != 0 {
			t.Fatalf("%v: a refused start changed its directory", interfaces)
		}
	}
	config := baseConfig(t)
	config["default_interface"] = ""
	config["interfaces"] = []any{}
	c := startChild(t, shortDir(t), config, "LIBTAILCAT_TEST_INTERFACES=required")
	if event := c.next(t); event["event"] != "listening" {
		t.Fatalf("event %v", event)
	}
	c.stdin.Close()
	if code := c.wait(t); code != exitStop {
		t.Fatalf("exit %d", code)
	}
}
