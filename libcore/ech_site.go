package libcore

import (
	"encoding/base64"
	"slices"
	"strings"

	"github.com/miekg/dns"
	"golang.org/x/net/publicsuffix"
)

// SiteEchResult prepares one DNS question at a time. Only Android can send it,
// after rechecking the VPN. No resolver, dialer or cache lives here.
type SiteEchResult struct {
	Status   string
	Question []byte
	Configs  string
	Ttl      int64

	qtype uint16
	names []string
}

func siteEchName(raw string) string {
	name := dnsFilterName(raw)
	dot := strings.LastIndexByte(name, '.')
	if dot < 1 || strings.Contains(name, "_") || dns.IsSubDomain("ts.net.", dns.Fqdn(name)) {
		return ""
	}
	tld := name[dot+1:]
	if _, icann := publicsuffix.PublicSuffix(tld); !icann || tld == "arpa" || tld == "onion" {
		return ""
	}
	return dns.Fqdn(name)
}

func SiteEchStart(host string, https bool) *SiteEchResult {
	name := siteEchName(strings.TrimSpace(host))
	if name == "" {
		return &SiteEchResult{Status: "invalid"}
	}
	r := &SiteEchResult{qtype: dns.TypeSVCB, names: []string{name}, Ttl: 1<<31 - 1}
	if https {
		r.qtype = dns.TypeHTTPS
	}
	return r.question()
}

func (r *SiteEchResult) question() *SiteEchResult {
	msg := new(dns.Msg).SetQuestion(r.names[len(r.names)-1], r.qtype)
	msg.SetEdns0(1232, false)
	packet, err := msg.Pack()
	if err != nil {
		return &SiteEchResult{Status: "failed"}
	}
	r.Status, r.Question = "query", packet
	return r
}

func (r *SiteEchResult) Answer(packet []byte, rcode int32) *SiteEchResult {
	failed := &SiteEchResult{Status: "failed"}
	var msg dns.Msg
	if len(r.names) == 0 || len(packet) > dns.MaxMsgSize || msg.Unpack(packet) != nil || !msg.Response || msg.Truncated ||
		msg.Opcode != dns.OpcodeQuery || msg.Zero || len(msg.Question) != 1 || msg.Rcode != int(rcode) {
		return failed
	}
	// Android owns the transaction ID. Match the entire question, not just the record type.
	name := r.names[len(r.names)-1]
	q := msg.Question[0]
	if q.Qclass != dns.ClassINET || q.Qtype != r.qtype || !strings.EqualFold(q.Name, name) {
		return failed
	}
	if opt := msg.IsEdns0(); opt != nil {
		for _, option := range opt.Option {
			// RFC 8914: Blocked, Censored, Filtered, Prohibited.
			if ede, ok := option.(*dns.EDNS0_EDE); ok && ede.InfoCode >= 15 && ede.InfoCode <= 18 {
				return &SiteEchResult{Status: "blocked"}
			}
		}
	}
	switch msg.Rcode {
	case dns.RcodeRefused:
		return &SiteEchResult{Status: "blocked"}
	case dns.RcodeNameError:
		return &SiteEchResult{Status: "missing"}
	case dns.RcodeSuccess:
	default:
		return failed
	}

	// Follow only a chain rooted at the question, even for out-of-order answers.
	// Five aliases total, whether in one response or across separate queries.
	next := &SiteEchResult{qtype: r.qtype, names: slices.Clone(r.names), Ttl: r.Ttl}
	for {
		var alias string
		var service, cname bool
		var configs []string
		for _, rr := range msg.Answer {
			h := rr.Header()
			if h.Class != dns.ClassINET || !strings.EqualFold(h.Name, name) || h.Rrtype != dns.TypeCNAME && h.Rrtype != r.qtype {
				continue
			}
			if h.Rdlength == 0 {
				return failed
			}
			// RFC 2181: a TTL with the high bit set is treated as zero.
			next.Ttl = min(next.Ttl, max(0, int64(int32(h.Ttl))))
			var binding *dns.SVCB
			switch v := rr.(type) {
			case *dns.CNAME:
				if alias != "" {
					return failed
				}
				alias, cname = v.Target, true
				continue
			case *dns.HTTPS:
				binding = &v.SVCB
			case *dns.SVCB:
				binding = v
			default:
				return failed
			}
			if binding.Priority == 0 {
				if alias != "" {
					return failed
				}
				if binding.Target == "." {
					return &SiteEchResult{Status: "disabled"}
				}
				alias = binding.Target
				continue
			}
			service = true
			for _, value := range binding.Value {
				if ech, ok := value.(*dns.SVCBECHConfig); ok {
					// The shared ECHConfigList validator in the app checks each candidate.
					configs = append(configs, base64.StdEncoding.EncodeToString(ech.ECH))
				}
			}
		}
		if alias != "" {
			name = siteEchName(alias)
			// AliasMode takes precedence over ServiceMode; a CNAME cannot coexist with either.
			if cname && service || name == "" || len(next.names) >= 6 || slices.Contains(next.names, name) {
				return failed
			}
			next.names = append(next.names, name)
			continue
		}
		if len(configs) != 0 {
			return &SiteEchResult{Status: "configs", Configs: strings.Join(configs, "\n"), Ttl: next.Ttl}
		}
		if service {
			return &SiteEchResult{Status: "absent"}
		}
		if len(next.names) != len(r.names) {
			return next.question()
		}
		for _, rr := range msg.Ns {
			if soa, ok := rr.(*dns.SOA); ok && soa.Hdr.Class == dns.ClassINET && dns.IsSubDomain(soa.Hdr.Name, name) {
				return &SiteEchResult{Status: "absent"}
			}
		}
		// The local filter also returns bare NODATA. Do not report it as proof of absence.
		if len(msg.Answer) == 0 && len(msg.Ns) == 0 {
			return &SiteEchResult{Status: "empty"}
		}
		return failed
	}
}
