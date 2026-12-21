package libcore

import (
	"context"
	"net/netip"
	"strings"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	R "github.com/sagernet/sing-box/route/rule"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
)

func TestBlockedAppRoutesPreserveDiscovery(t *testing.T) {
	for _, ipv6 := range []bool{false, true} {
		routes, err := BlockedAppRoutes(ipv6)
		if err != nil {
			t.Fatal(err)
		}
		for address, want := range map[string]bool{
			"10.0.0.2": true, "192.168.1.1": true, "8.8.8.8": true, "172.19.0.2": true,
			"169.254.1.2": false, "224.0.0.251": false, "239.255.255.250": false, "255.255.255.255": false,
			"fe80::1": false, "ff02::fb": false, "fd00::1": ipv6, "2001:db8::1": ipv6,
		} {
			var routed bool
			for _, route := range strings.Split(routes, "\n") {
				if netip.MustParsePrefix(route).Contains(netip.MustParseAddr(address)) {
					routed = true
				}
			}
			if routed != want {
				t.Errorf("ipv6=%t address=%s routed=%t", ipv6, address, routed)
			}
		}
	}
}

func TestAppBlocks(t *testing.T) {
	config := option.Options{
		Inbounds:  []option.Inbound{{Type: C.TypeTun, Tag: "vpn"}},
		Outbounds: []option.Outbound{{Type: C.TypeDirect, Tag: "vpn-lan-bypass"}},
		Route:     &option.RouteOptions{Final: "vpn-lan-bypass", Rules: []option.Rule{{Type: C.RuleTypeLogical}}},
	}
	if _, err := applyAppBlocks(&config, `{"uids":[10042],"routed":["0.0.0.0/1","128.0.0.0/2","192.168.2.0/24","2000::/3"]}`); err != nil {
		t.Fatal(err)
	}
	if !config.Route.FindProcess || len(config.Route.Rules) != 3 || config.Route.Rules[2].Type != C.RuleTypeLogical ||
		len(config.Outbounds) != 2 || config.Outbounds[1].Type != C.TypeDirect || config.Outbounds[1].Tag == config.Route.Final ||
		config.Route.Rules[1].DefaultOptions.RouteOptions.Outbound != config.Outbounds[1].Tag {
		t.Fatal("block and LAN bypass must precede existing rules without changing the default")
	}
	ctx := service.ContextWithDefaultRegistry(context.Background())
	logger := log.NewNOPFactory().Logger()
	var rules []adapter.Rule
	for _, options := range config.Route.Rules[:2] {
		rule, err := R.NewRule(ctx, logger, options, true)
		if err != nil {
			t.Fatal(err)
		}
		rules = append(rules, rule)
	}
	for _, network := range []string{"tcp", "udp"} {
		for _, tc := range []struct {
			uid                   int32
			inbound, host, action string
		}{
			{10042, "vpn", "8.8.8.8", "reject"},
			{10042, "vpn", "192.168.1.1", "reject"},
			{10042, "vpn", "fd00::1", "reject"},
			{10042, "vpn", "2001:db8::1", "reject"},
			{10042, "mixed", "8.8.8.8", "reject"},
			{10043, "vpn", "8.8.8.8", ""},
			{10043, "vpn", "192.168.1.1", "route"},
			{10043, "vpn", "192.168.2.1", ""},
			{10043, "vpn", "fd00::1", "route"},
			{10043, "vpn", "2001:db8::1", ""},
			{10043, "mixed", "192.168.1.1", ""},
			{-1, "vpn", "8.8.8.8", ""},
		} {
			metadata := adapter.InboundContext{Inbound: tc.inbound, Network: network, Destination: M.ParseSocksaddrHostPort(tc.host, 443)}
			if tc.uid >= 0 {
				metadata.ProcessInfo = &adapter.ConnectionOwner{UserId: tc.uid}
			}
			var got string
			for _, rule := range rules {
				metadata.ResetRuleCache()
				if rule.Match(&metadata) {
					got = rule.Action().Type()
					if reject, ok := rule.Action().(*R.RuleActionReject); ok && reject.Error(ctx) == nil {
						t.Fatal("reject action allowed traffic")
					}
					break
				}
			}
			if got != tc.action {
				t.Errorf("%s %+v: got %q", network, tc, got)
			}
		}
	}
}

func TestAppBlocksBeforeCustomCatchAll(t *testing.T) {
	t.Chdir(t.TempDir())
	const config = `{"log":{"disabled":true},"outbounds":[{"type":"direct","tag":"custom"}],
		"route":{"rules":[{"network":["tcp","udp"],"outbound":"custom"}]}}`
	for _, blocks := range []string{"", `{"uids":[10042]}`} {
		box, err := NewVpnBoxInstance(config, nil, "", blocks)
		if err != nil {
			t.Fatal(err)
		}
		defer box.Close()
		if err := box.PreStart(); err != nil {
			t.Fatal(err)
		}
		for _, network := range []string{"tcp", "udp"} {
			for _, uid := range []int32{10042, 10043} {
				metadata := adapter.InboundContext{
					Network: network, ProcessInfo: &adapter.ConnectionOwner{UserId: uid},
					Source: M.ParseSocksaddrHostPort("172.19.0.1", 4000), Destination: M.ParseSocksaddrHostPort("192.168.1.10", 443),
				}
				action := box.Router().PreMatch(metadata, nil).Action
				if (action == adapter.PreMatchReject) != (blocks != "" && uid == 10042) {
					t.Fatalf("uid=%d %s unexpected pre-match action: %v", uid, network, action)
				}
			}
		}
	}
}

func TestAppBlocksNeverInstallAnEmptyMatcher(t *testing.T) {
	for _, invalid := range []string{`{}`, `{"uids":[]}`, `{"uids":[1000]}`, `{"uids":[-1]}`, `{"uids":[10042],"routed":["invalid"]}`} {
		var config option.Options
		if _, err := applyAppBlocks(&config, invalid); err == nil || config.Route != nil {
			t.Fatal("invalid app list accepted")
		}
	}
	var config option.Options
	if _, err := applyAppBlocks(&config, `{"uids":[10042]}`); err != nil || len(config.Route.Rules) != 1 || len(config.Outbounds) != 0 {
		t.Fatal("unexpected LAN bypass without a LAN exception", err)
	}
}
