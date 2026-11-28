package libcore

import (
	"context"
	"encoding/json"
	"net/netip"
	"os"
	"path/filepath"
	"slices"
	"testing"

	"github.com/miekg/dns"
	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/certificate"
	"github.com/sagernet/sing-box/option"
	R "github.com/sagernet/sing-box/route/rule"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

// boundaryExpectation is what the app's ConfigBuilderTailcatTest says the core must do with a configuration it wrote.
type boundaryExpectation struct {
	// Tailcat tag -> the UIDs that reach it by server.tailcat.
	Servers map[string][]int32 `json:"servers"`
	// UIDs of apps outside every list.
	Refused []int32 `json:"refused"`
	// The query type server.tailcat is answered in: A, or AAAA in IPv6-only mode.
	Family string `json:"family"`
	// Rules that send a host to a Tailcat profile; a rule for every app also refuses UIDs no package has and
	// connections whose owner is unknown.
	Exits []struct {
		Host        string  `json:"host"`
		Tag         string  `json:"tag"`
		Allowed     []int32 `json:"allowed"`
		Refused     []int32 `json:"refused"`
		ForEveryApp bool    `json:"for_every_app"`
	} `json:"exits"`
}

const boundaryReject = "<reject>"

// TestTailcatBoundary loads every Tailcat configuration the JVM tests generated with its .boundary expectation and
// checks the boundary with the core's own rules: the DNS router answers server.tailcat alike for every app and
// refuses the rest of the reserved suffix, and the route rules, walked as the router's matchRule walks them after
// restoring a FakeIP destination, send only the listed UIDs from the tunnel to the profile.
func TestTailcatBoundary(t *testing.T) {
	root := os.Getenv("NEKOBOX_CONFIG_TEST_DIR")
	if root == "" {
		t.Skip("NEKOBOX_CONFIG_TEST_DIR is not set")
	}
	// Each configuration is read after the test moves to a directory of its own.
	root, err := filepath.Abs(root)
	if err != nil {
		t.Fatal(err)
	}
	SetTailcatOutboundEnabled(true)
	t.Cleanup(func() { SetTailcatOutboundEnabled(false) })
	paths, err := filepath.Glob(filepath.Join(root, "tailcat", "*.json"))
	if err != nil {
		t.Fatal(err)
	}
	count := 0
	for _, path := range paths {
		raw, err := os.ReadFile(path + ".boundary")
		if os.IsNotExist(err) {
			continue
		}
		if err != nil {
			t.Fatal(err)
		}
		var expect boundaryExpectation
		if err := json.Unmarshal(raw, &expect); err != nil {
			t.Fatal(err)
		}
		count++
		t.Run(filepath.Base(path), func(t *testing.T) { checkTailcatBoundary(t, path, expect) })
	}
	if count == 0 {
		t.Fatal("no Tailcat configurations with expectations")
	}
}

func checkTailcatBoundary(t *testing.T, path string, expect boundaryExpectation) {
	// The outbound's DNS endpoint creates tailcat/ in the working directory.
	t.Chdir(t.TempDir())
	content, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	ctx := box.Context(context.Background(), nekoboxAndroidInboundRegistry(), nekoboxAndroidOutboundRegistry(), nekoboxAndroidEndpointRegistry(), nekoboxAndroidDNSTransportRegistry(nil), nekoboxAndroidServiceRegistry(), certificate.NewRegistry())
	ctx = service.ContextWithDefaultRegistry(ctx)
	var options option.Options
	if err := options.UnmarshalJSONContext(ctx, content); err != nil {
		t.Fatal(err)
	}
	if options.Experimental != nil && options.Experimental.CacheFile != nil {
		options.Experimental.CacheFile.Path = filepath.Join(t.TempDir(), "cache.db")
	}
	options.Route.OverrideAndroidVPN = false
	instance, err := box.New(box.Options{Options: options, Context: ctx})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { instance.Close() })
	if err := instance.PreStart(); err != nil {
		t.Fatal(err)
	}

	family := dns.TypeA
	other := dns.TypeAAAA
	if expect.Family == "AAAA" {
		family, other = dns.TypeAAAA, dns.TypeA
	}
	owner := func(uid int32) *adapter.ConnectionOwner { return &adapter.ConnectionOwner{UserId: uid} }
	var listed []*adapter.ConnectionOwner
	for _, uids := range expect.Servers {
		for _, uid := range uids {
			listed = append(listed, owner(uid))
		}
	}
	// Unlisted apps, a UID no package has, and a connection whose owner the system could not tell.
	everyone := slices.Clone(listed)
	for _, uid := range expect.Refused {
		everyone = append(everyone, owner(uid))
	}
	everyone = append(everyone, owner(12345), nil)

	dnsRouter := service.FromContext[adapter.DNSRouter](ctx)
	ask := func(inbound string, from *adapter.ConnectionOwner, name string, qtype uint16) *dns.Msg {
		t.Helper()
		query := new(dns.Msg).SetQuestion(name, qtype)
		response, err := dnsRouter.Exchange(adapter.WithContext(ctx, &adapter.InboundContext{Inbound: inbound, ProcessInfo: from}), query, adapter.DNSQueryOptions{})
		if err != nil {
			t.Fatalf("%s %s: %v", name, dns.TypeToString[qtype], err)
		}
		return response
	}
	// D-C4: one answer for every app; every other type empty; every other reserved name refused.
	var reserved netip.Addr
	for _, from := range everyone {
		response := ask("tun-in", from, "server.tailcat.", family)
		if response.Rcode != dns.RcodeSuccess || len(response.Answer) != 1 {
			t.Fatalf("server.tailcat %s for %v: rcode %d, %v", expect.Family, from, response.Rcode, response.Answer)
		}
		var address netip.Addr
		switch record := response.Answer[0].(type) {
		case *dns.A:
			address, _ = netip.AddrFromSlice(record.A.To4())
		case *dns.AAAA:
			address, _ = netip.AddrFromSlice(record.AAAA)
		}
		if !reserved.IsValid() {
			reserved = address
		} else if address != reserved {
			t.Fatalf("server.tailcat answered %s and %s", reserved, address)
		}
		for _, qtype := range []uint16{other, dns.TypeHTTPS, dns.TypeSVCB, dns.TypeTXT, dns.TypeMX, dns.TypeCNAME, dns.TypeNS, dns.TypeSRV} {
			if response := ask("tun-in", from, "server.tailcat.", qtype); response.Rcode != dns.RcodeSuccess || len(response.Answer) != 0 {
				t.Fatalf("server.tailcat %s: rcode %d, %v", dns.TypeToString[qtype], response.Rcode, response.Answer)
			}
		}
		for _, name := range []string{"status.tailcat.", "x.tailcat.", "a.server.tailcat."} {
			for _, qtype := range []uint16{dns.TypeA, dns.TypeAAAA, dns.TypeHTTPS, dns.TypeTXT} {
				if response := ask("tun-in", from, name, qtype); response.Rcode != dns.RcodeRefused {
					t.Fatalf("%s %s: rcode %d", name, dns.TypeToString[qtype], response.Rcode)
				}
			}
		}
	}
	if (family == dns.TypeA) != reserved.Is4() || !reserved.IsValid() {
		t.Fatalf("server.tailcat answered %s", reserved)
	}
	// The local proxy port's own lookups never get the address.
	if response := ask("mixed-in", listed[0], "server.tailcat.", family); response.Rcode != dns.RcodeSuccess || len(response.Answer) != 0 {
		t.Fatalf("server.tailcat from the mixed inbound: rcode %d, %v", response.Rcode, response.Answer)
	}

	// The defaults the core runs with, as it picks them when the config names none: neither is Tailcat's.
	outbounds := service.FromContext[adapter.OutboundManager](ctx)
	tailcatTags := map[string]bool{}
	for _, outbound := range outbounds.Outbounds() {
		if outbound.Type() == "tailcat" {
			tailcatTags[outbound.Tag()] = true
		}
	}
	defaultOutbound := outbounds.Default().Tag()
	if tailcatTags[defaultOutbound] {
		t.Fatalf("the default outbound is %s", defaultOutbound)
	}
	if referrer, ok := service.FromContext[adapter.DNSTransportManager](ctx).Default().(adapter.Referrer); ok {
		detours, _ := referrer.References()
		for _, detour := range detours {
			if tailcatTags[detour] {
				t.Fatalf("the default DNS server is dialed through %s", detour)
			}
		}
	}

	rules := service.FromContext[adapter.Router](ctx).Rules()
	store := service.FromContext[adapter.DNSTransportManager](ctx).FakeIP().Store()
	sniffs := slices.ContainsFunc(rules, func(rule adapter.Rule) bool {
		_, sniff := rule.Action().(*R.RuleActionSniff)
		return sniff
	})
	// The outbound a TCP connection gets, as route/route.go's prepareMatchMetadata and matchRule decide it; sniffed
	// is the name sniffing reads from its first bytes, and resolve actions look nothing up here.
	connect := func(inbound string, from *adapter.ConnectionOwner, destination M.Socksaddr, sniffed string) string {
		t.Helper()
		metadata := adapter.InboundContext{Inbound: inbound, Network: N.NetworkTCP, Source: M.ParseSocksaddrHostPort("172.19.0.1", 40000), Destination: destination, ProcessInfo: from}
		if destination.IsIP() && store.Contains(destination.Addr) {
			domain, loaded := store.Lookup(destination.Addr)
			if !loaded {
				return boundaryReject
			}
			metadata.OriginDestination = destination
			metadata.Destination = M.Socksaddr{Fqdn: domain, Port: destination.Port}
			metadata.FakeIP = true
		}
		for _, rule := range rules {
			metadata.ResetRuleCache()
			if !rule.Match(&metadata) {
				continue
			}
			switch action := rule.Action().(type) {
			case *R.RuleActionSniff:
				if sniffed != "" && metadata.Protocol == "" {
					metadata.Protocol = "tls"
					metadata.Domain = sniffed
				}
			case *R.RuleActionRoute:
				return action.Outbound
			case *R.RuleActionReject:
				return boundaryReject
			case *R.RuleActionHijackDNS:
				return "hijack-dns"
			}
		}
		return defaultOutbound
	}
	toReserved := M.SocksaddrFrom(reserved, 22)
	for tag, uids := range expect.Servers {
		for _, uid := range uids {
			if outbound := connect("tun-in", owner(uid), toReserved, ""); outbound != tag {
				t.Fatalf("uid %d to the reserved address: %s, want %s", uid, outbound, tag)
			}
			// A TLS name that differs from server.tailcat cannot move the connection.
			if outbound := connect("tun-in", owner(uid), toReserved, "other.example"); outbound != tag {
				t.Fatalf("uid %d with another TLS name: %s, want %s", uid, outbound, tag)
			}
			// The local proxy port cannot tell apps apart.
			if outbound := connect("mixed-in", owner(uid), toReserved, ""); outbound != boundaryReject {
				t.Fatalf("uid %d from the mixed inbound: %s", uid, outbound)
			}
			if outbound := connect("mixed-in", owner(uid), M.ParseSocksaddrHostPort("server.tailcat", 22), ""); outbound != boundaryReject {
				t.Fatalf("uid %d from the mixed inbound by name: %s", uid, outbound)
			}
		}
	}
	for _, from := range everyone[len(listed):] {
		if outbound := connect("tun-in", from, toReserved, "other.example"); outbound != boundaryReject {
			t.Fatalf("%v to the reserved address: %s", from, outbound)
		}
	}
	for _, from := range everyone {
		if outbound := connect("tun-in", from, M.ParseSocksaddrHostPort("status.tailcat", 80), ""); outbound != boundaryReject {
			t.Fatalf("%v to status.tailcat: %s", from, outbound)
		}
		if sniffs {
			// A reserved name sent to another address, server.tailcat's own included, never reaches a user rule.
			for _, name := range []string{"x.tailcat", "server.tailcat"} {
				if outbound := connect("tun-in", from, M.ParseSocksaddrHostPort("192.0.2.80", 443), name); outbound != boundaryReject {
					t.Fatalf("%v sniffed %s: %s", from, name, outbound)
				}
			}
		}
		// An unrelated address in the benchmark range is no reserved one.
		literal := M.ParseSocksaddrHostPort("198.18.5.5", 80)
		if !store.Contains(literal.Addr) {
			if outbound := connect("tun-in", from, literal, ""); outbound == boundaryReject || expect.Servers[outbound] != nil {
				t.Fatalf("%v to %s: %s", from, literal, outbound)
			}
		}
	}
	for _, exit := range expect.Exits {
		destination := M.ParseSocksaddrHostPort(exit.Host, 443)
		for _, uid := range exit.Allowed {
			if outbound := connect("tun-in", owner(uid), destination, ""); outbound != exit.Tag {
				t.Fatalf("uid %d to %s: %s, want %s", uid, exit.Host, outbound, exit.Tag)
			}
			if outbound := connect("mixed-in", owner(uid), destination, ""); outbound != boundaryReject {
				t.Fatalf("uid %d to %s from the mixed inbound: %s", uid, exit.Host, outbound)
			}
		}
		var refused []*adapter.ConnectionOwner
		if exit.ForEveryApp {
			refused = append(refused, owner(12345), nil)
		}
		for _, uid := range exit.Refused {
			refused = append(refused, owner(uid))
		}
		for _, from := range refused {
			if outbound := connect("tun-in", from, destination, ""); outbound != boundaryReject {
				t.Fatalf("%v to %s: %s", from, exit.Host, outbound)
			}
		}
	}
}
