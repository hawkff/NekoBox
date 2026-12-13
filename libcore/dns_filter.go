package libcore

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/netip"
	"path/filepath"
	"regexp"
	"strings"
	"unicode/utf8"

	"github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/nekoutils"
	"github.com/sagernet/sing-box/route/rule"
	"golang.org/x/net/idna"
)

type dnsPolicy struct {
	Standalone bool               `json:"standalone"`
	Builtin    bool               `json:"builtin"`
	CNAME      bool               `json:"cname"`
	History    bool               `json:"history"`
	Allow      []string           `json:"allow"`
	Deny       []string           `json:"deny"`
	ExemptApps map[int32][]string `json:"exemptApps"`
	Hosts      []string           `json:"hosts"`
	Sources    []struct {
		ID   string `json:"id"`
		Path string `json:"path"`
	} `json:"sources"`
}

// Only activity changes after the session starts. Each list owns its bytes, even
// when the file is replaced or removed during an exchange.
type dnsFilter struct {
	standalone bool
	cname      bool
	manual     map[string]bool
	hosts      map[string]bool
	exempt     map[int32][]string
	lists      []dnsList
	builtin    []adapter.HeadlessRule
	activity   dnsActivity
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
	f := &dnsFilter{standalone: policy.Standalone, cname: policy.CNAME, manual: make(map[string]bool), hosts: make(map[string]bool), exempt: policy.ExemptApps}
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
	for i, rules := range [][]string{policy.Allow, policy.Deny} {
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
			if other, ok := f.manual[name]; ok && other != deny {
				return nil, errors.New("conflicting DNS filter rules")
			}
			f.manual[name] = deny
		}
	}
	seen := map[string]bool{"app": true, "allow": true, "deny": true, "builtin": true}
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

type dnsDecision struct {
	Blocked bool   `json:"blocked"`
	Source  string `json:"source"`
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
	// Exact first, then the longest matching *.suffix (not its apex).
	for i := range name {
		if i == 0 || name[i] == '.' {
			if deny, ok := f.manual[name[i:]]; ok {
				if deny {
					return dnsDecision{true, "deny"}
				}
				return dnsDecision{Source: "allow"}
			}
		}
	}
	var best byte
	var source string
	for _, list := range f.lists {
		if rank := list.match(name); rank > best {
			best, source = rank, list.id
		}
	}
	if best != 0 {
		return dnsDecision{best == dnsBlock || best == dnsImportantBlock, source}
	}
	for _, matcher := range f.builtin {
		if matcher.Match(&adapter.InboundContext{Domain: name}) {
			return dnsDecision{true, "builtin"}
		}
	}
	return dnsDecision{}
}

func CheckDnsFilter(policyJSON, domain string, uid int32) (string, error) {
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
		decision = f.decide(name, dns.TypeA, dnsAppUID(uid))
	}
	result, err := json.Marshal(decision)
	return string(result), err
}
