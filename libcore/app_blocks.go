package libcore

import (
	"encoding/json"
	"errors"
	"net/netip"
	"strconv"
	"strings"

	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"
	"go4.org/netipx"
)

// The tunnel cannot forward discovery or link-local traffic. With Bypass LAN on,
// leave these on the physical network for every app, as on older Android versions.
func appBlockNetworks(ipv6 bool) *netipx.IPSetBuilder {
	var networks netipx.IPSetBuilder
	networks.AddPrefix(netip.MustParsePrefix("0.0.0.0/0"))
	networks.RemovePrefix(netip.MustParsePrefix("169.254.0.0/16"))
	networks.RemovePrefix(netip.MustParsePrefix("224.0.0.0/4"))
	networks.RemovePrefix(netip.MustParsePrefix("255.255.255.255/32"))
	if ipv6 {
		networks.AddPrefix(netip.MustParsePrefix("::/0"))
		networks.RemovePrefix(netip.MustParsePrefix("fe80::/10"))
		networks.RemovePrefix(netip.MustParsePrefix("ff00::/8"))
	}
	return &networks
}

func BlockedAppRoutes(ipv6 bool) (string, error) {
	set, err := appBlockNetworks(ipv6).IPSet()
	if err != nil {
		return "", err
	}
	var routes []string
	for _, prefix := range set.Prefixes() {
		routes = append(routes, prefix.String())
	}
	return strings.Join(routes, "\n"), nil
}

// applyAppBlocks puts the firewall's reject rule and the LAN exception before the config's own
// rules. NewVpnBoxInstance then gives that rule the firewall's match.
func applyAppBlocks(config *option.Options, raw string) (*firewall, error) {
	var policy firewallPolicy
	if err := json.Unmarshal([]byte(raw), &policy); err != nil {
		return nil, errors.New("invalid VPN app selection")
	}
	fw, err := newFirewall(policy)
	if err != nil {
		return nil, err
	}
	for _, prefix := range policy.Routed {
		if !prefix.IsValid() {
			return nil, errors.New("invalid VPN route")
		}
	}
	if config.Route == nil {
		config.Route = new(option.RouteOptions)
	}
	config.Route.FindProcess = true
	var rules []option.Rule
	if fw.head {
		// Without app UIDs the rule has no condition and would reject everything until the
		// firewall's match replaces it.
		block := option.Rule{Type: C.RuleTypeDefault}
		block.DefaultOptions.UserID = policy.UIDs
		block.DefaultOptions.Action = C.RuleActionTypeReject
		block.DefaultOptions.RejectOptions.Method = C.RuleActionRejectMethodDefault
		rules = append(rules, block)
	}
	// An isolated app must be able to look up its trusted names. Capture those DNS
	// requests here so the exception can never become direct access to an arbitrary port 53.
	if len(fw.trusted) > 0 {
		dns := option.Rule{Type: C.RuleTypeDefault}
		for _, uid := range policy.Isolated {
			if fw.trusted[uid].hasNames() {
				dns.DefaultOptions.UserID = append(dns.DefaultOptions.UserID, uid)
			}
		}
		if len(dns.DefaultOptions.UserID) > 0 {
			dns.DefaultOptions.Network = []string{"tcp", "udp"}
			dns.DefaultOptions.Port = []uint16{53}
			dns.DefaultOptions.Action = C.RuleActionTypeHijackDNS
			rules = append(rules, dns)
		}
	}
	// Strict DNS and trusted names need the resolver's answers; the history shows them.
	if fw.strictDNS || fw.history || len(fw.trusted) > 0 {
		if config.DNS == nil {
			config.DNS = new(option.DNSOptions)
		}
		config.DNS.ReverseMapping = true
	}

	// Android selects routes for the whole VPN. When it captures LAN too, send only the
	// previously excluded destinations direct, after the app block and only from the TUN.
	if len(policy.Routed) > 0 {
		bypass := appBlockNetworks(true)
		for _, prefix := range policy.Routed {
			bypass.RemovePrefix(prefix)
		}
		set, err := bypass.IPSet()
		if err != nil {
			return nil, err
		}
		lan := option.Rule{Type: C.RuleTypeDefault}
		for i, inbound := range config.Inbounds {
			if inbound.Type == C.TypeTun {
				tag := inbound.Tag
				if tag == "" {
					tag = strconv.Itoa(i)
				}
				lan.DefaultOptions.Inbound = append(lan.DefaultOptions.Inbound, tag)
			}
		}
		for _, prefix := range set.Prefixes() {
			lan.DefaultOptions.IPCIDR = append(lan.DefaultOptions.IPCIDR, prefix.String())
		}
		if len(lan.DefaultOptions.Inbound) > 0 && len(lan.DefaultOptions.IPCIDR) > 0 {
			used := make(map[string]bool)
			for _, outbound := range config.Outbounds {
				used[outbound.Tag] = true
			}
			for _, endpoint := range config.Endpoints {
				used[endpoint.Tag] = true
			}
			tag := "vpn-lan-bypass"
			for used[tag] {
				tag += "-"
			}
			config.Outbounds = append(config.Outbounds, option.Outbound{Type: C.TypeDirect, Tag: tag, Options: new(option.DirectOutboundOptions)})
			lan.DefaultOptions.Action = C.RuleActionTypeRoute
			lan.DefaultOptions.RouteOptions.Outbound = tag
			rules = append(rules, lan)
		}
	}
	config.Route.Rules = append(rules, config.Route.Rules...)
	return fw, nil
}
