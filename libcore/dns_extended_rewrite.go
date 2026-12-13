package libcore

import (
	"encoding/base64"
	"net/netip"
	"slices"
	"strings"

	"github.com/AdguardTeam/urlfilter"
	"github.com/AdguardTeam/urlfilter/rules"
	"github.com/miekg/dns"
)

// Templates are immutable. The key compares the parsed response, not the
// spelling of the rule; an empty key denotes a blanket rewrite exception.
type dnsRewriteResponse struct {
	rr    dns.RR
	key   string
	rcode int
	order int
}

// urlfilter splits service parameters on every '='. Encode values only in
// its matcher; the snapshot and wire parser always use the original data.
func dnsMatcherSuffix(suffix string) string {
	prefix, value, found := strings.Cut(suffix, "dnsrewrite=")
	if !found {
		return suffix
	}
	value, rest, _ := strings.Cut(strings.ReplaceAll(value, `\,`, "\x00"), ",")
	parts := strings.SplitN(value, ";", 3)
	if len(parts) != 3 || !(strings.EqualFold(parts[1], "HTTPS") || strings.EqualFold(parts[1], "SVCB")) {
		return suffix
	}
	fields := strings.Split(parts[2], " ")
	for i := 2; i < len(fields); i++ {
		if key, val, ok := strings.Cut(fields[i], "="); ok {
			fields[i] = key + "=" + base64.RawURLEncoding.EncodeToString([]byte(val))
		}
	}
	if rest != "" {
		rest = "," + rest
	}
	return prefix + "dnsrewrite=" + parts[0] + ";" + parts[1] + ";" + strings.Join(fields, " ") + rest
}

func dnsRewriteFromRule(r *rules.DNSRewrite, suffix string) *dnsRewriteResponse {
	_, value, assigned := strings.Cut(suffix, "dnsrewrite=")
	if !assigned {
		return &dnsRewriteResponse{}
	}
	value, _, _ = strings.Cut(strings.ReplaceAll(value, `\,`, "\x00"), ",")
	value = strings.ReplaceAll(value, "\x00", ",")
	_, fields, full := strings.Cut(value, ";")
	_, data, _ := strings.Cut(fields, ";")
	h := dns.RR_Header{Name: ".", Rrtype: r.RRType, Class: dns.ClassINET}
	var rr dns.RR
	switch {
	case r.NewCNAME != "":
		h.Rrtype = dns.TypeCNAME
		rr = &dns.CNAME{Hdr: h, Target: dns.CanonicalName(r.NewCNAME)}
	case r.RRType == 0:
		if full && fields != ";" {
			return nil
		}
		switch r.RCode {
		case dns.RcodeSuccess, dns.RcodeNameError, dns.RcodeServerFailure, dns.RcodeRefused:
			return &dnsRewriteResponse{key: dns.RcodeToString[r.RCode], rcode: r.RCode}
		default:
			return nil
		}
	default:
		switch v := r.Value.(type) {
		case netip.Addr:
			if v.Zone() != "" {
				return nil
			}
			if v.Is4() {
				rr = &dns.A{Hdr: h, A: v.AsSlice()}
			} else {
				rr = &dns.AAAA{Hdr: h, AAAA: v.AsSlice()}
			}
		case string:
			if r.RRType == dns.TypePTR {
				rr = &dns.PTR{Hdr: h, Ptr: dns.CanonicalName(v)}
			} else if r.RRType == dns.TypeTXT && len(v) <= 255 {
				rr = &dns.TXT{Hdr: h, Txt: []string{v}}
			}
		case *rules.DNSMX:
			rr = &dns.MX{Hdr: h, Preference: v.Preference, Mx: dns.CanonicalName(v.Exchange)}
		case *rules.DNSSRV:
			if strings.Count(data, " ") != 3 {
				return nil
			}
			rr = &dns.SRV{Hdr: h, Priority: v.Priority, Weight: v.Weight, Port: v.Port, Target: dns.CanonicalName(v.Target)}
		case *rules.DNSSVCB:
			// Validate parameter syntax with the wire library too. urlfilter
			// accepts arbitrary keys and collapses duplicate parameters.
			if strings.ContainsAny(data, ";()") || strings.Count(data, " ") != 1+len(v.Params) ||
				v.Priority == 0 && len(v.Params) != 0 {
				return nil
			}
			var err error
			rr, err = dns.NewRR(". 0 IN " + dns.TypeToString[r.RRType] + " " + data)
			if err != nil || rr == nil {
				return nil
			}
			switch record := rr.(type) {
			case *dns.HTTPS:
				record.Target = dns.CanonicalName(record.Target)
			case *dns.SVCB:
				record.Target = dns.CanonicalName(record.Target)
			default:
				return nil
			}
			// Packing orders service parameters by key, independent of presentation.
			wire := make([]byte, 2*dnsExtendedLineBytes)
			n, err := dns.PackRR(rr, wire, 0, nil, false)
			if err != nil {
				return nil
			}
			return &dnsRewriteResponse{rr: rr, key: string(wire[:n])}
		}
	}
	if rr == nil {
		return nil
	}
	return &dnsRewriteResponse{rr: rr, key: rr.String()}
}

func (l *dnsList) rewriteQuery(name string, qtype uint16) (rule string, rcode int, answers []dns.RR, ok bool) {
	e := l.extended
	if !l.rewriteEnabled || e == nil || e.rewrites == nil || !validDNSFilterName(name) {
		return "", 0, nil, false
	}
	var result urlfilter.DNSResult
	// The return flag excludes rewrite-only matches.
	e.rewrites.MatchRequestInto(&urlfilter.DNSRequest{Hostname: name, DNSType: qtype}, &result)
	matches := result.DNSRewritesAll()
	if len(matches) == 0 {
		return "", 0, nil, false
	}
	// DNSRewrites compares pointer-valued MX/SRV/SVCB by identity. Collect
	// exceptions by response instead, before selecting any answers.
	exceptions := make(map[string]bool)
	for _, nr := range matches {
		if nr.Whitelist {
			key := e.responses[nr.Text()].key
			exceptions[key] = exceptions[key] || nr.IsOptionEnabled(rules.OptionImportant)
		}
	}
	slices.SortFunc(matches, func(a, b *rules.NetworkRule) int {
		return e.responses[a.Text()].order - e.responses[b.Text()].order
	})
	const (
		data = iota + 1
		alias
		status
		maxAnswers = 8
	)
	allImportant, all := exceptions[""]
	best := 0
	seen := make(map[string]bool)
	for _, nr := range matches {
		if nr.Whitelist {
			continue
		}
		response, found := e.responses[nr.Text()]
		if !found {
			return "", 0, nil, false
		}
		important := nr.IsOptionEnabled(rules.OptionImportant)
		exactImportant, exact := exceptions[response.key]
		if all && (!important || allImportant) || exact && (!important || exactImportant) {
			continue
		}
		// At equal importance, a status response or alias replaces data.
		kind := data
		if response.rr == nil {
			kind = status
		} else if typ := response.rr.Header().Rrtype; typ == dns.TypeCNAME {
			kind = alias
		} else if typ != qtype && qtype != dns.TypeANY {
			continue
		}
		priority := kind
		if important {
			priority += status
		}
		if priority < best || priority == best && (kind != data || len(answers) == maxAnswers || seen[response.key]) {
			continue
		}
		if priority > best {
			best, rule, rcode, answers = priority, dnsMatchedPattern(nr), response.rcode, nil
			clear(seen)
		}
		if response.rr != nil {
			answer := dns.Copy(response.rr)
			answer.Header().Name = dns.Fqdn(name)
			answers = append(answers, answer)
			seen[response.key] = true
		}
	}
	return rule, rcode, answers, best != 0
}
