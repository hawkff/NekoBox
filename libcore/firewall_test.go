package libcore

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-tun"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

func testFirewall(t *testing.T, raw string) *firewall {
	t.Helper()
	var policy firewallPolicy
	if err := json.Unmarshal([]byte(raw), &policy); err != nil {
		t.Fatal(err)
	}
	f, err := newFirewall(policy)
	if err != nil {
		t.Fatal(err)
	}
	return f
}

func firewallTestMetadata(uid int32, inboundType, network, host string, port uint16) adapter.InboundContext {
	metadata := adapter.InboundContext{
		Inbound: inboundType + "-in", InboundType: inboundType, Network: network,
		Source: M.ParseSocksaddrHostPort("172.19.0.1", 4000), Destination: M.ParseSocksaddrHostPort(host, port),
	}
	if uid >= 0 {
		metadata.ProcessInfo = &adapter.ConnectionOwner{UserId: uid}
	}
	return metadata
}

type firewallCase struct {
	uid          int32
	inbound      string
	network      string
	host         string
	port         uint16
	mappedDomain string
	want         string
}

func checkFirewallCases(t *testing.T, f *firewall, state firewallState, cases []firewallCase) {
	t.Helper()
	for _, tc := range cases {
		metadata := firewallTestMetadata(tc.uid, tc.inbound, tc.network, tc.host, tc.port)
		metadata.Domain = tc.mappedDomain
		if got := f.deny(newFirewallFlow(&metadata), &state); got != tc.want {
			t.Errorf("state %+v, %+v: got %q", state, tc, got)
		}
	}
}

func TestFirewallAppControlsPrecedeExemptions(t *testing.T) {
	permit := time.Now().Add(time.Hour).UnixMilli()
	f := testFirewall(t, fmt.Sprintf(`{"uids":[10001,10007],"newApps":[10002],"blockNew":true,
		"known":[10001,10003,10004,10005,10006,1010003],"wifi":[10003,10006],"mobile":[10004],"isolated":[10005],
		"trusted":{"10005":["192.0.2.0/24","2001:db8::1","exact.example","*.wild.example"]},
		"exempt":[10006],"temporary":{"10007":%d},"lockdown":true}`, permit))
	vpn, mixed, tcp, udp := C.TypeTun, C.TypeMixed, N.NetworkTCP, N.NetworkUDP
	unknown := firewallState{}
	checkFirewallCases(t, f, unknown, []firewallCase{
		{uid: 10007, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443},
		{uid: 10001, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, want: "app"},
		{uid: 10001, inbound: mixed, network: tcp, host: "8.8.8.8", port: 443, want: "app"},
		{uid: 10002, inbound: vpn, network: udp, host: "8.8.8.8", port: 443, want: "new"},
		{uid: 10008, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, want: "new"},
		{uid: 1010001, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, want: "new"},
		{uid: 10008, inbound: mixed, network: tcp, host: "8.8.8.8", port: 443},
		{uid: 10003, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, want: "wifi"},
		{uid: 10004, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, want: "mobile"},
		{uid: 10006, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, want: "wifi"},
		{uid: 1010003, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, want: "lockdown"},
	})
	other := firewallState{network: firewallNetworkOther}
	checkFirewallCases(t, f, other, []firewallCase{
		{uid: 10003, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, want: "lockdown"},
		{uid: 10006, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443},
		{uid: 10005, inbound: vpn, network: tcp, host: "192.0.2.7", port: 443, want: "lockdown"},
		{uid: 10005, inbound: vpn, network: tcp, host: "::ffff:192.0.2.7", port: 443, want: "lockdown"},
		{uid: 10005, inbound: vpn, network: tcp, host: "2001:db8::1", port: 443, want: "lockdown"},
		{uid: 10005, inbound: vpn, network: tcp, host: "203.0.113.1", port: 443, mappedDomain: "EXACT.example.", want: "lockdown"},
		{uid: 10005, inbound: vpn, network: tcp, host: "203.0.113.1", port: 443, mappedDomain: "a.b.wild.example", want: "lockdown"},
		{uid: 10005, inbound: vpn, network: tcp, host: "x.wild.example", port: 443, want: "lockdown"},
		{uid: 10005, inbound: vpn, network: tcp, host: "198.51.100.1", port: 443, want: "isolate"},
		{uid: 10005, inbound: vpn, network: tcp, host: "203.0.113.1", port: 443, mappedDomain: "wild.example", want: "isolate"},
		{uid: 10005, inbound: vpn, network: tcp, host: "203.0.113.1", port: 443, mappedDomain: "other.example", want: "isolate"},
		{uid: -1, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, want: "lockdown"},
		{uid: 1000, inbound: vpn, network: udp, host: "8.8.8.8", port: 123, want: "lockdown"},
	})
	checkFirewallCases(t, f, firewallState{network: firewallNetworkWifi}, []firewallCase{
		{uid: 10003, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, want: "wifi"},
		{uid: 10004, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, want: "lockdown"},
	})
	checkFirewallCases(t, f, firewallState{network: firewallNetworkMobile}, []firewallCase{
		{uid: 10003, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, want: "lockdown"},
		{uid: 10004, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, want: "mobile"},
	})
}

func TestFirewallUniversalControls(t *testing.T) {
	f := testFirewall(t, `{"exempt":[10006,10009],"isolated":[10006],"unknown":true,"lock":true,"background":true,
		"strictDns":true,"blockHttp":true,"blockUdp":true}`)
	vpn, mixed, tcp, udp := C.TypeTun, C.TypeMixed, N.NetworkTCP, N.NetworkUDP
	checkFirewallCases(t, f, firewallState{network: firewallNetworkOther, visible: []int32{10010}}, []firewallCase{
		{uid: 10006, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, want: "isolate"},
		{uid: 10009, inbound: vpn, network: udp, host: "8.8.8.8", port: 9999},
		{uid: -1, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, mappedDomain: "a.example", want: "unknown"},
		{uid: -1, inbound: mixed, network: tcp, host: "8.8.8.8", port: 443},
		{uid: 1000, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, mappedDomain: "a.example"},
		{uid: 10010, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, mappedDomain: "a.example"},
		{uid: 10010, inbound: vpn, network: tcp, host: "a.example", port: 443},
		{uid: 1010010, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, mappedDomain: "a.example", want: "background"},
		{uid: 10011, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, mappedDomain: "a.example", want: "background"},
		{uid: 10010, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, want: "dns"},
		{uid: 10010, inbound: vpn, network: udp, host: "8.8.8.8", port: 53},
		{uid: 10010, inbound: vpn, network: tcp, host: "8.8.8.8", port: 80, mappedDomain: "a.example", want: "http"},
		{uid: 10010, inbound: vpn, network: udp, host: "8.8.8.8", port: 443, mappedDomain: "a.example", want: "udp"},
		{uid: 10010, inbound: vpn, network: udp, host: "8.8.8.8", port: 123, mappedDomain: "a.example", want: "udp"},
		{uid: 1000, inbound: vpn, network: udp, host: "8.8.8.8", port: 123, mappedDomain: "a.example"},
		{uid: -1, inbound: vpn, network: udp, host: "8.8.8.8", port: 123, mappedDomain: "a.example", want: "unknown"},
	})
	checkFirewallCases(t, f, firewallState{network: firewallNetworkOther, locked: true, visible: []int32{10010}}, []firewallCase{
		{uid: 10010, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, mappedDomain: "a.example", want: "locked"},
		{uid: 1000, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, mappedDomain: "a.example", want: "locked"},
		{uid: 10009, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443},
	})
	// Lost foreground information fails closed for apps only.
	checkFirewallCases(t, f, firewallState{network: firewallNetworkOther}, []firewallCase{
		{uid: 10010, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, mappedDomain: "a.example", want: "background"},
		{uid: 1000, inbound: vpn, network: tcp, host: "8.8.8.8", port: 443, mappedDomain: "a.example"},
	})
}

func TestFirewallVisibleWindows(t *testing.T) {
	b := BoxInstance{firewall: testFirewall(t, `{"background":true}`)}
	b.firewall.entries = make(map[*firewallEntry]struct{})
	denied := func(uid int32) string {
		return b.firewall.deny(firewallFlow{tun: true, uid: uid}, b.firewall.state.Load())
	}
	b.SetFirewallState("wifi", false, "10042,10043")
	if denied(10042) != "" || denied(10043) != "" || denied(10044) != "background" {
		t.Fatal("both visible apps, and only those apps, should pass")
	}
	local, peer := net.Pipe()
	defer peer.Close()
	conn := b.firewall.RoutedConnection(t.Context(), local, firewallTestMetadata(10042, C.TypeTun, N.NetworkTCP, "192.0.2.1", 443), nil, nil)
	defer conn.Close()
	b.SetFirewallState("wifi", false, "10043")
	peer.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := peer.Read(make([]byte, 1)); err != io.EOF || denied(10042) != "background" || denied(10043) != "" {
		t.Fatal("leaving split screen must revoke the hidden app's existing and new connections", err)
	}
	for _, empty := range []string{"", "10043,bad", "10043,0"} {
		b.SetFirewallState("wifi", false, empty)
		if denied(10043) != "background" {
			t.Fatal("unknown window owners must not keep earlier grants")
		}
	}
}

func TestFirewallPolicyValidation(t *testing.T) {
	for _, invalid := range []string{
		`{"wifi":[1000]}`, `{"known":[10001]}`, `{"exempt":[10001]}`, `{"temporary":{"10001":1}}`,
		`{"isolated":[10001],"trusted":{"abc":["192.0.2.1"]}}`, `{"isolated":[10001],"trusted":{"10001":["not a host!"]}}`,
		`{"isolated":[10001],"trusted":{"10001":["::ffff:0:0/90"]}}`, `{"lockdown":true,"temporary":{"1000":9999999999999}}`,
	} {
		var config option.Options
		if _, err := applyAppBlocks(&config, invalid); err == nil || config.Route != nil {
			t.Errorf("accepted %s", invalid)
		}
	}
	var config option.Options
	if f, err := applyAppBlocks(&config, `{"history":true}`); err != nil || f.head || len(config.Route.Rules) != 0 || !config.DNS.ReverseMapping {
		t.Fatal("history alone must observe without a firewall rule", err)
	}
	config = option.Options{Route: &option.RouteOptions{Rules: []option.Rule{{Type: C.RuleTypeLogical}}}}
	f, err := applyAppBlocks(&config, `{"lockdown":true,"temporary":{"10001":1}}`)
	if err != nil || !f.head || f.temporary != nil || config.DNS != nil || len(config.Route.Rules) != 2 ||
		config.Route.Rules[0].DefaultOptions.Action != C.RuleActionTypeReject || len(config.Route.Rules[0].DefaultOptions.UserID) != 0 {
		t.Fatal("lockdown must reject at the head and drop expired permits", err)
	}
	config = option.Options{}
	if _, err := applyAppBlocks(&config, `{"strictDns":true}`); err != nil || !config.DNS.ReverseMapping {
		t.Fatal("strict DNS needs reverse mapping", err)
	}
	f = testFirewall(t, `{"isolated":[10001],"trusted":{"10001":["::ffff:192.0.2.0/120"]}}`)
	if len(f.trusted[10001].prefixes) != 1 || f.trusted[10001].prefixes[0].String() != "192.0.2.0/24" {
		t.Fatal("mapped trusted network not unmapped", f.trusted[10001].prefixes)
	}
}

const firewallTestConfig = `{"log":{"disabled":true},"outbounds":[{"type":"direct","tag":"custom"}],
	"route":{"rules":[{"ip_cidr":["192.0.2.0/24"],"action":"reject"},{"network":["tcp","udp"],"outbound":"custom"}]}}`

func TestFirewallFollowsStateInRouter(t *testing.T) {
	t.Chdir(t.TempDir())
	box, err := NewVpnBoxInstance(firewallTestConfig, nil, "", `{"wifi":[10042],"history":true}`)
	if err != nil {
		t.Fatal(err)
	}
	defer box.Close()
	if err := box.PreStart(); err != nil {
		t.Fatal(err)
	}
	if box.Router().Rules()[0].String() != "firewall" {
		t.Fatal("firewall not at the head")
	}
	rejected := func(uid int32, inbound, host string) bool {
		return box.Router().PreMatch(firewallTestMetadata(uid, inbound, N.NetworkTCP, host, 443), nil).Action == adapter.PreMatchReject
	}
	if !rejected(10042, C.TypeTun, "192.168.1.10") || rejected(10042, C.TypeMixed, "192.168.1.10") {
		t.Fatal("unknown network must hold the Wi-Fi rule, for the VPN only")
	}
	box.SetFirewallState("other", false, "")
	if rejected(10042, C.TypeTun, "192.168.1.10") {
		t.Fatal("other network denied")
	}
	box.SetFirewallState("wifi", false, "")
	if !rejected(10042, C.TypeTun, "192.168.1.10") || !rejected(10043, C.TypeTun, "192.0.2.1") || rejected(10043, C.TypeTun, "192.168.1.10") {
		t.Fatal("unexpected decision on Wi-Fi")
	}
	var events []firewallEvent
	if err := json.Unmarshal([]byte(box.DrainFirewallEvents()), &events); err != nil {
		t.Fatal(err)
	}
	if len(events) != 3 || events[0].Reason != "wifi" || events[1].Reason != "wifi" || events[2].Reason != "route" ||
		events[0].UID != 10042 || events[0].IP != "192.168.1.10" || events[0].Port != 443 || events[0].Network != "tcp" ||
		events[2].UID != 10043 || events[2].IP != "192.0.2.1" || events[0].Time == 0 {
		t.Fatalf("unexpected events %+v", events)
	}
	if drained := box.DrainFirewallEvents(); drained != "[]" {
		t.Fatal("events not drained", drained)
	}
}

func TestFirewallRequiresItsRule(t *testing.T) {
	t.Chdir(t.TempDir())
	// A box built from the config alone has no firewall rule at the head to take over.
	f := testFirewall(t, `{"lockdown":true}`)
	box, err := NewVpnBoxInstance(`{"log":{"disabled":true},"outbounds":[{"type":"direct","tag":"custom"}],
		"route":{"rules":[{"network":["tcp","udp"],"outbound":"custom"}]}}`, nil, "", "")
	if err != nil {
		t.Fatal(err)
	}
	defer box.Close()
	if f.install(box.Router()) == nil {
		t.Fatal("installed over an ordinary rule")
	}
}

type firewallTestFlowHandle struct{ closed atomic.Bool }

func (h *firewallTestFlowHandle) CloseFlow() { h.closed.Store(true) }

func TestFirewallClosesDeniedConnections(t *testing.T) {
	t.Chdir(t.TempDir())
	permit := time.Now().Add(time.Hour).UnixMilli()
	box, err := NewVpnBoxInstance(firewallTestConfig, nil, "", fmt.Sprintf(`{"wifi":[10042],"lock":true,"exempt":[10044],"temporary":{"10045":%d}}`, permit))
	if err != nil {
		t.Fatal(err)
	}
	defer box.Close()
	f := box.firewall
	box.SetFirewallState("other", false, "")
	open := func(uid int32, inbound string) (net.Conn, net.Conn) {
		local, remote := net.Pipe()
		return f.RoutedConnection(context.Background(), local, firewallTestMetadata(uid, inbound, N.NetworkTCP, "8.8.8.8", 443), nil, nil), remote
	}
	closed := func(remote net.Conn) bool {
		remote.SetReadDeadline(time.Now().Add(250 * time.Millisecond))
		_, err := remote.Read(make([]byte, 1))
		return err == io.EOF
	}
	wifiApp, wifiRemote := open(10042, C.TypeTun)
	otherApp, otherRemote := open(10043, C.TypeTun)
	exemptApp, _ := open(10044, C.TypeTun)
	mixedApp, _ := open(10042, C.TypeMixed)
	permitted, permittedRemote := open(10045, C.TypeTun)
	if _, tracked := exemptApp.(*firewallConn); tracked {
		t.Fatal("exempt app without a transport rule tracked")
	}
	if _, tracked := mixedApp.(*firewallConn); tracked {
		t.Fatal("non-VPN connection tracked")
	}
	if _, tracked := wifiApp.(*firewallConn); !tracked {
		t.Fatal("Wi-Fi rule app not tracked")
	}
	handle := new(firewallTestFlowHandle)
	flow := f.RoutedFlow(context.Background(), firewallTestMetadata(10042, C.TypeTun, N.NetworkUDP, "8.8.8.8", 443), nil, nil)
	flow.AttachFlow(handle)
	if f.RoutedFlow(context.Background(), firewallTestMetadata(10044, C.TypeTun, N.NetworkUDP, "8.8.8.8", 443), nil, nil) != nil {
		t.Fatal("untracked flow returned a tracker")
	}

	box.SetFirewallState("wifi", false, "")
	if !closed(wifiRemote) || closed(otherRemote) || closed(permittedRemote) || !handle.closed.Load() {
		t.Fatal("Wi-Fi transition closed the wrong connections")
	}
	flow.CloseFlow(tun.FlowCloseReset)
	late, lateRemote := open(10042, C.TypeTun)
	defer late.Close()
	if !closed(lateRemote) {
		t.Fatal("connection registered after the network changed was left open")
	}
	box.SetFirewallState("wifi", true, "")
	if !closed(otherRemote) || closed(permittedRemote) {
		t.Fatal("lock closed the wrong connections")
	}
	f.entryAccess.Lock()
	remaining := len(f.entries)
	f.entryAccess.Unlock()
	if remaining != 1 {
		t.Fatal("closed connections still tracked:", remaining)
	}
	var entry *firewallEntry
	for tracked := range f.entries {
		entry = tracked
	}
	if !entry.permitted || f.closes(entry, f.state.Load(), permit-1) || !f.closes(entry, f.state.Load(), permit) {
		t.Fatal("a permit's connection must last as long as the permit")
	}
	_ = otherApp
	_ = permitted.Close()
}

func TestFirewallEventsAreBounded(t *testing.T) {
	var none BoxInstance
	none.SetFirewallState("wifi", false, "")
	if none.DrainFirewallEvents() != "[]" {
		t.Fatal("events without a firewall")
	}
	quiet := testFirewall(t, `{"lockdown":true}`)
	metadata := firewallTestMetadata(10042, C.TypeTun, N.NetworkUDP, "fake.example", 443)
	quiet.record(&metadata, "lockdown")
	if quiet.drain() != nil {
		t.Fatal("recorded with history off")
	}
	b := BoxInstance{firewall: testFirewall(t, `{"lockdown":true,"history":true}`)}
	metadata.ProcessInfo.AndroidPackageNames = []string{"example.reader", "example.shared"}
	for range firewallEventLimit + 10 {
		b.firewall.record(&metadata, "lockdown")
	}
	if allocated := testing.AllocsPerRun(10, func() { b.firewall.record(&metadata, "lockdown") }); allocated != 0 {
		t.Fatalf("an event there is no room for makes %v allocations", allocated)
	}
	metadata.ProcessInfo.AndroidPackageNames[0] = "example.newowner"
	var events []firewallEvent
	if err := json.Unmarshal([]byte(b.DrainFirewallEvents()), &events); err != nil || len(events) != firewallEventLimit {
		t.Fatal("events not bounded", len(events), err)
	}
	if events[0].Domain != "fake.example" || events[0].IP != "" || events[0].Network != "udp" || events[0].Packages != "example.reader, example.shared" {
		t.Fatalf("unexpected event %+v", events[0])
	}
	if b.DrainFirewallEvents() != "[]" {
		t.Fatal("events not drained")
	}
	b.firewall.record(&metadata, "lockdown")
	b.StopFirewallHistory()
	b.firewall.record(&metadata, "lockdown")
	if b.DrainFirewallEvents() != "[]" {
		t.Fatal("retained events after consent was revoked")
	}
}

func TestFirewallTrustedNamesNeedInterceptedDNS(t *testing.T) {
	t.Chdir(t.TempDir())
	b, err := NewVpnBoxInstance(firewallTestConfig, nil, "", `{"isolated":[10042,10043],"trusted":{"10042":["*.example.org"],"10043":["192.0.2.1"]}}`)
	if err != nil {
		t.Fatal(err)
	}
	defer b.Close()
	if err := b.PreStart(); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		uid    int32
		hijack bool
	}{{10042, true}, {10043, false}} {
		m := firewallTestMetadata(tc.uid, C.TypeTun, N.NetworkUDP, "203.0.113.8", 53)
		action := b.Router().PreMatch(m, nil).Action
		if tc.hijack && action != adapter.PreMatchHijackDNS || !tc.hijack && action != adapter.PreMatchReject {
			t.Fatalf("isolated uid %d: unexpected DNS decision %v", tc.uid, action)
		}
	}
}
