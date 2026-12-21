package libcore

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/netip"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"sync/atomic"
	"unicode/utf8"

	"github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/nekoutils"
	"github.com/sagernet/sing-box/route/rule"
	"golang.org/x/net/idna"
)

type dnsAppPolicy struct {
	Packages []string `json:"packages"`
	Allow    []string `json:"allow"`
	Deny     []string `json:"deny"`
}

type dnsPolicy struct {
	Fallback   bool                   `json:"fallback"`
	AppRules   map[int32]dnsAppPolicy `json:"appRules"`
	Standalone bool                   `json:"standalone"`
	Captive    bool                   `json:"captive"`
	Builtin    bool                   `json:"builtin"`
	CNAME      bool                   `json:"cname"`
	History    bool                   `json:"history"`
	Allow      []string               `json:"allow"`
	Deny       []string               `json:"deny"`
	ExemptApps map[int32][]string     `json:"exemptApps"`
	Hosts      []string               `json:"hosts"`
	Sources    []struct {
		ID       string `json:"id"`
		Path     string `json:"path"`
		Rewrites bool   `json:"rewrites"`
	} `json:"sources"`
}

// Only activity changes after the session starts. Each list owns its bytes, even
// when the file is replaced or removed during an exchange.
type dnsFilter struct {
	standalone  bool
	fallback    bool
	rewrites    bool
	appRules    map[int32]dnsManualRules
	appPackages map[int32][]string
	cname       bool
	manual      dnsManualRules
	hosts       map[string]bool
	exempt      map[int32][]string
	lists       []dnsList
	builtin     []adapter.HeadlessRule
	activity    dnsActivity
	// The captive portal exception is opt-in and only for standalone modes.
	captive        bool
	captiveNetwork atomic.Int64
}

var (
	errDNSPolicy = errors.New("invalid DNS filter policy")
	dnsSourceID  = regexp.MustCompile(`^[a-zA-Z0-9_-]{1,128}$`)
)

func newDNSFilter(policyJSON string) (filter *dnsFilter, err error) {
	// Never forward asset parser panics or errors containing individual names.
	defer func() {
		if recover() != nil {
			filter, err = nil, errDNSPolicy
		}
	}()
	if len(policyJSON) > 2<<20 || !utf8.ValidString(policyJSON) {
		return nil, errDNSPolicy
	}
	var policy *dnsPolicy
	decoder := json.NewDecoder(strings.NewReader(policyJSON))
	decoder.DisallowUnknownFields()
	if decoder.Decode(&policy) != nil || policy == nil || decoder.Decode(new(any)) != io.EOF || len(policy.Sources) > 12 {
		return nil, errDNSPolicy
	}
	f := &dnsFilter{standalone: policy.Standalone, fallback: policy.Standalone && policy.Fallback, cname: policy.CNAME,
		hosts: make(map[string]bool), exempt: policy.ExemptApps, captive: policy.Standalone && policy.Captive,
		appRules: make(map[int32]dnsManualRules), appPackages: make(map[int32][]string)}
	f.manual, err = parseDNSManual(policy.Allow, policy.Deny)
	if err != nil {
		return nil, err
	}
	for uid, app := range policy.AppRules {
		if dnsAppUID(uid) == -1 || len(app.Packages) == 0 {
			continue
		}
		rules, err := parseDNSManual(app.Allow, app.Deny)
		if err != nil {
			return nil, err
		}
		f.appRules[uid], f.appPackages[uid] = rules, app.Packages
	}
	for uid := range f.exempt {
		if dnsAppUID(uid) == -1 {
			delete(f.exempt, uid)
		}
	}
	for _, host := range policy.Hosts {
		// A legacy rewrite outside the filter's name syntax is already passed through.
		if name := dnsFilterName(host); name != "" {
			f.hosts[name] = true
		}
	}
	seen := map[string]bool{"app": true, "allow": true, "deny": true, "builtin": true, "app_allow": true, "app_deny": true, "resolver_error": true, "probe": true, "reserved": true}
	remaining := 48 << 20
	for _, src := range policy.Sources {
		if seen[src.ID] || !dnsSourceID.MatchString(src.ID) || !filepath.IsAbs(src.Path) {
			return nil, errDNSPolicy
		}
		seen[src.ID] = true
		list, err := readDNSList(src.Path, remaining)
		if err != nil {
			return nil, err
		}
		remaining -= len(list.data)
		list.id = src.ID
		list.rewriteEnabled = src.Rewrites
		f.rewrites = f.rewrites || src.Rewrites
		f.lists = append(f.lists, list)
	}
	if policy.Builtin {
		rules, err := nekoutils.GetGeoSiteHeadlessRules("category-ads-all")
		if err != nil || len(rules) == 0 {
			rules, err = bundledAdRules()
		}
		if err != nil || len(rules) == 0 {
			return nil, errors.New("DNS filter baseline unavailable")
		}
		for _, options := range rules {
			matcher, err := rule.NewHeadlessRule(context.Background(), options)
			if err != nil {
				return nil, errors.New("invalid DNS filter baseline")
			}
			f.builtin = append(f.builtin, matcher)
		}
	}
	f.activity.setHistory(policy.History)
	return f, nil
}

// Android assigns application IDs within each user's 100000-UID range. A
// system resolver or isolated process must not inherit another app's exemption.
func dnsAppUID(uid int32) int32 {
	if id := uid % 100000; id >= 10000 && id <= 19999 {
		return uid
	}
	return -1
}

func dnsFilterName(raw string) string {
	if len(raw) > 1024 {
		return ""
	}
	for i := 0; i < len(raw); i++ {
		if raw[i] >= utf8.RuneSelf {
			ascii, err := idna.Lookup.ToASCII(raw)
			if err != nil {
				return ""
			}
			raw = ascii
			break
		}
	}
	name := strings.ToLower(strings.TrimSuffix(raw, "."))
	if !validDNSFilterName(name) {
		return ""
	}
	return name
}

func validDNSFilterName(name string) bool {
	if len(name) == 0 || len(name) > 253 {
		return false
	}
	for label := range strings.SplitSeq(name, ".") {
		if len(label) == 0 || len(label) > 63 || label[0] == '-' || label[len(label)-1] == '-' {
			return false
		}
		for i := range len(label) {
			c := label[i]
			if !(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '_') {
				return false
			}
		}
		if strings.HasPrefix(label, "xn--") {
			if ascii, err := idna.Lookup.ToASCII(label); err != nil || label != ascii {
				return false
			}
		}
	}
	if name[0] >= '0' && name[0] <= '9' {
		_, err := netip.ParseAddr(name)
		return err != nil
	}
	return true
}

type dnsManualRules map[string]bool

func parseDNSManual(allow, deny []string) (dnsManualRules, error) {
	out := make(dnsManualRules, len(allow)+len(deny))
	for i, rules := range [][]string{allow, deny} {
		for _, text := range rules {
			raw, wildcard := strings.CutPrefix(strings.TrimSpace(text), "*.")
			name := dnsFilterName(raw)
			if name == "" {
				return nil, errDNSPolicy
			}
			if wildcard {
				name = "." + name
			}
			deny := i == 1
			if other, ok := out[name]; ok && other != deny {
				return nil, errors.New("conflicting DNS filter rules")
			}
			out[name] = deny
		}
	}
	return out, nil
}

// Exact name first, then the longest matching *.suffix (not its apex).
func (rules dnsManualRules) match(name string, allow, deny string) dnsDecision {
	for i := range name {
		if i != 0 && name[i] != '.' {
			continue
		}
		key := name[i:]
		if blocked, ok := rules[key]; ok {
			source := allow
			if blocked {
				source = deny
			}
			if i != 0 {
				key = "*" + key
			}
			return dnsDecision{Blocked: blocked, Source: source, Rule: key}
		}
	}
	return dnsDecision{}
}

type dnsDecision struct {
	Rule      string `json:"rule,omitempty"`
	Blocked   bool   `json:"blocked"`
	Source    string `json:"source"`
	Rewritten bool   `json:"rewritten,omitempty"`
}

func (f *dnsFilter) protected(name string, qtype uint16) bool {
	if (qtype == dns.TypeA || qtype == dns.TypeAAAA) && f.hosts[name] {
		return true
	}
	for _, zone := range []string{"localhost", "local", "tailcat", "ts.net", "home.arpa", "in-addr.arpa", "ip6.arpa", "resolver.arpa"} {
		if name == zone || strings.HasSuffix(name, "."+zone) {
			return true
		}
	}
	return false
}

func (f *dnsFilter) decide(name string, qtype uint16, uid int32) dnsDecision {
	if len(f.exempt[uid]) > 0 {
		return dnsDecision{Source: "app"}
	}
	if f.protected(name, qtype) {
		return dnsDecision{}
	}
	if rules := f.appRules[uid]; len(rules) > 0 {
		if d := rules.match(name, "app_allow", "app_deny"); d.Source != "" {
			return d
		}
	}
	if d := f.manual.match(name, "allow", "deny"); d.Source != "" {
		return d
	}
	var best byte
	var source, matched string
	for i := range f.lists {
		list := &f.lists[i]
		if rank, pattern := list.matchQuery(name, qtype); rank > best {
			best, source, matched = rank, list.id, pattern
		}
	}
	if best != 0 {
		return dnsDecision{Blocked: best == dnsBlock || best == dnsImportantBlock, Source: source, Rule: matched}
	}
	for _, matcher := range f.builtin {
		if matcher.Match(&adapter.InboundContext{Domain: name}) {
			return dnsDecision{Blocked: true, Source: "builtin"}
		}
	}
	return dnsDecision{}
}

// Resolve only explicitly trusted aliases. Ordinary policy takes priority at every
// hop. The final target, if any, uses the same router and privacy constraints as
// the original request, never the system resolver.
func (f *dnsFilter) resolve(name string, qtype uint16, uid int32) (dnsDecision, *dns.Msg, string) {
	decision := f.decide(name, qtype, uid)
	if decision.Source != "" || f.protected(name, qtype) || !f.rewrites {
		return decision, nil, ""
	}
	var local *dns.Msg
	var chain [9]string
	for depth := range chain {
		chain[depth] = name
		var target string
		for i := range f.lists {
			list := &f.lists[i]
			if !list.rewriteEnabled {
				continue
			}
			pattern, code, answers, ok := list.rewriteQuery(name, qtype)
			if !ok {
				continue
			}
			if local == nil {
				decision = dnsDecision{Source: list.id, Rule: pattern, Rewritten: true}
				local = new(dns.Msg)
			}
			local.Rcode = code
			local.Answer = append(local.Answer, answers...)
			if len(answers) != 1 {
				return decision, local, ""
			}
			alias, isAlias := answers[0].(*dns.CNAME)
			if !isAlias {
				return decision, local, ""
			}
			target = dnsFilterName(alias.Target)
			if target == "" || slices.Contains(chain[:depth+1], target) || f.protected(target, qtype) {
				return invalidDNSRewrite()
			}
			if f.cname {
				if deny := f.decide(target, dns.TypeCNAME, uid); deny.Blocked {
					return deny, nil, ""
				}
			}
			if next := f.decide(target, qtype, uid); next.Blocked {
				return next, nil, ""
			} else if qtype == dns.TypeCNAME || qtype == dns.TypeANY {
				return decision, local, ""
			} else if next.Source != "" {
				return decision, local, target
			}
			break
		}
		if target == "" {
			if local == nil {
				return decision, nil, ""
			}
			return decision, local, name
		}
		name = target
	}
	return invalidDNSRewrite()
}

func invalidDNSRewrite() (dnsDecision, *dns.Msg, string) {
	return dnsDecision{Source: "resolver_error"}, &dns.Msg{MsgHdr: dns.MsgHdr{Rcode: dns.RcodeServerFailure}}, ""
}

func CheckDnsFilter(policyJSON, domain string, uid int32) (string, error) {
	return inspectDNSFilter(policyJSON, domain, uid, dns.TypeA, false)
}

// InspectDnsFilter evaluates saved rules without contacting a resolver or recording activity.
func InspectDnsFilter(policyJSON, domain string, uid int32, recordType string) (string, error) {
	qtype, ok := dns.StringToType[recordType]
	if !ok {
		return "", errDNSPolicy
	}
	return inspectDNSFilter(policyJSON, domain, uid, qtype, true)
}

func inspectDNSFilter(policyJSON, domain string, uid int32, qtype uint16, details bool) (string, error) {
	name := dnsFilterName(strings.TrimSpace(domain))
	if name == "" {
		return "", errors.New("invalid DNS filter domain")
	}
	var decision dnsDecision
	if policyJSON != "" {
		f, err := newDNSFilter(policyJSON)
		if err != nil {
			return "", err
		}
		decision, _, _ = f.resolve(name, qtype, dnsAppUID(uid))
		if !details {
			decision.Rule = ""
		} else if decision.Source == "" && f.protected(name, qtype) {
			decision.Source = "reserved"
		}
	}
	result, err := json.Marshal(decision)
	return string(result), err
}
