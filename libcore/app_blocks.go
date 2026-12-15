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

func applyAppBlocks(config *option.Options, raw string) error {
	var policy struct {
		UIDs   []int32        `json:"uids"`
		Routed []netip.Prefix `json:"routed"`
	}
	if err := json.Unmarshal([]byte(raw), &policy); err != nil || len(policy.UIDs) == 0 {
		return errors.New("invalid VPN app selection")
	}
	for _, uid := range policy.UIDs {
		if dnsAppUID(uid) == -1 {
			return errors.New("invalid VPN app UID")
		}
	}
	if config.Route == nil {
		config.Route = new(option.RouteOptions)
	}
	config.Route.FindProcess = true
	block := option.Rule{Type: C.RuleTypeDefault}
	block.DefaultOptions.UserID = policy.UIDs
	block.DefaultOptions.Action = C.RuleActionTypeReject
	block.DefaultOptions.RejectOptions.Method = C.RuleActionRejectMethodDefault
	rules := []option.Rule{block}

	// Android selects routes for the whole VPN. When it captures LAN too, send only the
	// previously excluded destinations direct, after the app block and only from the TUN.
	if len(policy.Routed) > 0 {
		bypass := appBlockNetworks(true)
		for _, prefix := range policy.Routed {
			if !prefix.IsValid() {
				return errors.New("invalid VPN route")
			}
			bypass.RemovePrefix(prefix)
		}
		set, err := bypass.IPSet()
		if err != nil {
			return err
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
	return nil
}
