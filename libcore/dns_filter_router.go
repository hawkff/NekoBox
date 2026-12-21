package libcore

import (
	"context"
	"crypto/tls"
	"errors"
	"net"
	"regexp"
	"slices"
	"time"

	"github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	R "github.com/sagernet/sing-box/route/rule"
	"github.com/sagernet/sing/service"
)

type dnsFilterRegistry struct {
	service.Registry
	filter   *dnsFilter
	firewall *firewall
}

func (r *dnsFilterRegistry) Register(serviceType, value any) any {
	if serviceType == (*adapter.DNSRouter)(nil) {
		manager, _ := r.Get((*adapter.DNSTransportManager)(nil)).(adapter.DNSTransportManager)
		value = &filteredDNSRouter{DNSRouter: value.(adapter.DNSRouter), filter: r.filter, manager: manager, firewall: r.firewall}
	}
	return r.Registry.Register(serviceType, value)
}

func (r *dnsFilterRegistry) Clone() service.Registry {
	return &dnsFilterRegistry{r.Registry.Clone(), r.filter, r.firewall}
}

type filteredDNSRouter struct {
	adapter.DNSRouter
	filter   *dnsFilter
	manager  adapter.DNSTransportManager
	firewall *firewall
}

var dnsCoverageName = regexp.MustCompile(`^[a-f0-9]{32}\.probe\.nekobox\.invalid$`)

type dnsFilterQuery struct {
	header   dns.MsgHdr
	question dns.Question
	domain   string
	uid      int32
	history  uint64
	local    *dns.Msg
	target   string
	location string
	reason   string
	answer   *dnsUpstreamAnswer
	refused  bool
	dnsDecision
}

func (r *filteredDNSRouter) prepare(ctx context.Context, message *dns.Msg, options adapter.DNSQueryOptions) dnsFilterQuery {
	// Both hijack handlers clear Destination. A dialer's bootstrap or ECH
	// lookup can inherit inbound metadata, but isn't a captured question.
	metadata := adapter.ContextFrom(ctx)
	if metadata == nil || metadata.Destination.IsValid() || metadata.QueryType != 0 || options.Transport != nil ||
		!(metadata.InboundType == C.TypeTun || metadata.Inbound == "mixed-in" && metadata.InboundType == C.TypeMixed) {
		return dnsFilterQuery{}
	}
	valid := len(message.Question) == 1 && !message.Response && message.Opcode == dns.OpcodeQuery
	var name string
	if valid {
		name = dnsFilterName(message.Question[0].Name)
	}
	// The port-53 exception for isolated apps is only for resolving trusted names.
	// Enforce it even on custom profiles and with ordinary DNS filtering turned off.
	var trust *firewallTrust
	if fw := r.firewall; fw != nil && metadata.InboundType == C.TypeTun {
		uid := firewallUID(metadata)
		if fw.isolated[uid] && !fw.permitted(uid, time.Now().UnixMilli()) {
			trust = fw.trusted[uid]
			if !valid || message.Question[0].Qclass != dns.ClassINET || !trust.allows(firewallFlow{domain: name}) {
				return r.refuseIsolated(metadata, name)
			}
		}
	}
	if name == "" || r.filter == nil {
		return dnsFilterQuery{}
	}
	question := message.Question[0]
	if question.Qtype == dns.TypeTXT && question.Qclass == dns.ClassINET && dnsCoverageName.MatchString(name) {
		// Short-circuit the normal exchange. The diagnostic never enters a cache, counter, or log.
		return dnsFilterQuery{header: message.MsgHdr, question: question, domain: name, dnsDecision: dnsDecision{Blocked: true, Source: "probe"}}
	}
	uid := int32(-1)
	if owner := metadata.ProcessInfo; owner != nil {
		uid = dnsAppUID(owner.UserId)
		// Android may recycle a UID after uninstall. Require a package from
		// the original shared UID, or apply the ordinary rules.
		packages := r.filter.exempt[uid]
		if len(packages) == 0 {
			packages = r.filter.appPackages[uid]
		}
		if len(packages) > 0 && !slices.ContainsFunc(owner.AndroidPackageNames, func(name string) bool {
			return name != "" && slices.Contains(packages, name)
		}) {
			uid = -1
		}
	}
	// Retain values, not the request's mutable header and question slice.
	q := dnsFilterQuery{header: message.MsgHdr, question: question, domain: name, uid: uid, history: r.filter.activity.history.Load()}
	if question.Qclass == dns.ClassINET {
		q.dnsDecision, q.local, q.target = r.filter.resolve(name, question.Qtype, uid)
	} else {
		q.dnsDecision = r.filter.decide(name, question.Qtype, uid)
	}
	if trust != nil && q.target != "" && !trust.allows(firewallFlow{domain: q.target}) {
		return r.refuseIsolated(metadata, q.target)
	}
	return q
}

func (r *filteredDNSRouter) refuseIsolated(metadata *adapter.InboundContext, domain string) dnsFilterQuery {
	event := *metadata
	event.Domain = domain
	event.Destination.Port = 53
	r.firewall.record(&event, "isolate")
	return dnsFilterQuery{refused: true}
}

func (q *dnsFilterQuery) upstream(message *dns.Msg) *dns.Msg {
	if q.Blocked || q.local != nil && q.target == "" {
		return nil
	}
	if q.target != "" {
		message = message.Copy()
		message.Question[0].Name = dns.Fqdn(q.target)
	}
	return message
}

func (r *filteredDNSRouter) Exchange(ctx context.Context, message *dns.Msg, options adapter.DNSQueryOptions) (*dns.Msg, error) {
	q := r.prepare(ctx, message, options)
	if q.refused {
		return new(dns.Msg).SetRcode(message, dns.RcodeRefused), nil
	}
	if q.domain == "" {
		return r.DNSRouter.Exchange(ctx, message, options)
	}
	message = q.upstream(message)
	if message == nil || ctx.Err() != nil {
		return r.finish(ctx, q, nil, nil)
	}
	ctx = q.trackAnswer(ctx, message, &r.filter.activity)
	if network := r.filter.captivePortalNetwork(); network != 0 {
		q.location = "captive"
		response, err := exchangeCaptiveDNS(ctx, network, message)
		q.answer.note(nil, response, err)
		return r.finish(ctx, q, response, err)
	}
	retry, secondary := r.fallbackQuery(ctx, message, &options)
	response, err := r.DNSRouter.Exchange(ctx, message, options)
	if retry != nil && retryDNSFailure(ctx, response, err) {
		q.location = "secondary"
		options.Transport = secondary
		response, err = r.DNSRouter.Exchange(ctx, retry, options)
	}
	return r.finish(ctx, q, response, err)
}

func (r *filteredDNSRouter) ExchangeAsync(ctx context.Context, message *dns.Msg, options adapter.DNSQueryOptions, callback func(*dns.Msg, error)) {
	q := r.prepare(ctx, message, options)
	if q.refused {
		callback(new(dns.Msg).SetRcode(message, dns.RcodeRefused), nil)
		return
	}
	if q.domain == "" {
		r.DNSRouter.ExchangeAsync(ctx, message, options, callback)
		return
	}
	message = q.upstream(message)
	if message == nil || ctx.Err() != nil {
		callback(r.finish(ctx, q, nil, nil))
		return
	}
	ctx = q.trackAnswer(ctx, message, &r.filter.activity)
	if network := r.filter.captivePortalNetwork(); network != 0 {
		q.location = "captive"
		go func() {
			response, err := exchangeCaptiveDNS(ctx, network, message)
			q.answer.note(nil, response, err)
			callback(r.finish(ctx, q, response, err))
		}()
		return
	}
	finish := func(response *dns.Msg, err error) {
		callback(r.finish(ctx, q, response, err))
	}
	retry, secondary := r.fallbackQuery(ctx, message, &options)
	if retry == nil {
		r.DNSRouter.ExchangeAsync(ctx, message, options, finish)
		return
	}
	r.DNSRouter.ExchangeAsync(ctx, message, options, func(response *dns.Msg, err error) {
		if retryDNSFailure(ctx, response, err) {
			q.location = "secondary"
			options.Transport = secondary
			r.DNSRouter.ExchangeAsync(ctx, retry, options, finish)
			return
		}
		finish(response, err)
	})
}

func (r *filteredDNSRouter) finish(ctx context.Context, q dnsFilterQuery, response *dns.Msg, err error) (*dns.Msg, error) {
	if ctx.Err() != nil {
		return nil, ctx.Err()
	}
	if q.Source == "probe" {
		return &dns.Msg{
			MsgHdr:   dns.MsgHdr{Id: q.header.Id, Response: true, RecursionDesired: q.header.RecursionDesired, RecursionAvailable: true},
			Question: []dns.Question{q.question},
			Answer:   []dns.RR{&dns.TXT{Hdr: dns.RR_Header{Name: q.question.Name, Rrtype: dns.TypeTXT, Class: dns.ClassINET}, Txt: []string{"nekobox-filter/1"}}},
		}, nil
	}
	if q.target != "" {
		if err == nil && response != nil {
			// A stub resolver needs the target's records in the same response.
			// Never change an upstream packet in the shared cache.
			response = response.Copy()
			response.Question = []dns.Question{q.question}
			response.Id = q.header.Id
			response.AuthenticatedData = false
			response.Authoritative = false
			response.Answer = append(q.local.Answer, response.Answer...)
		}
	} else if q.local != nil {
		if q.Source == "resolver_error" {
			q.location, q.reason = "filter", "rewrite"
		}
		// The history gets the rule identity only. Never log the replacement records.
		r.filter.activity.record(q, "")
		q.local.Id = q.header.Id
		q.local.Response = true
		q.local.RecursionDesired = q.header.RecursionDesired
		q.local.RecursionAvailable = true
		q.local.CheckingDisabled = q.header.CheckingDisabled
		q.local.Question = []dns.Question{q.question}
		return q.local, nil
	}
	var alias string
	var overflow bool
	if err == nil && response != nil && r.filter.cname && (q.Source == "" || q.Rewritten) && !r.filter.protected(q.domain, q.question.Qtype) {
		alias, overflow = r.filter.checkAliases(&q, response.Answer)
		if q.target != "" {
			alias = ""
		}
	}
	// Never hand an encrypted resolver failure to the system resolver.
	failed := !q.Blocked && (err != nil || overflow || response == nil || response.Rcode == dns.RcodeServerFailure) && !R.IsRejected(err)
	if failed {
		q.dnsDecision = dnsDecision{Source: "resolver_error"}
		if overflow {
			q.location, q.reason = "filter", "aliases"
		} else {
			if q.location == "" {
				if r.filter.standalone {
					q.location = "primary"
				} else {
					q.location = "profile"
				}
			}
			q.reason = dnsFailureReason(err, response)
		}
	} else if !dnsAnswered(response, err) {
		q.answer = nil
	}
	r.filter.activity.record(q, alias)
	if !q.Blocked && !overflow && !(r.filter.standalone && failed) {
		return response, err
	}
	rcode := dns.RcodeSuccess
	if failed {
		rcode = dns.RcodeServerFailure
	}
	// A fresh NODATA response has no DNSSEC assertions, addresses, hints or
	// negative cache lifetime to carry a decision across Android app UIDs.
	return &dns.Msg{
		MsgHdr: dns.MsgHdr{Id: q.header.Id, Response: true, RecursionDesired: q.header.RecursionDesired,
			RecursionAvailable: true, CheckingDisabled: q.header.CheckingDisabled, Rcode: rcode},
		Question: []dns.Question{q.question},
	}, nil
}

func dnsFailureReason(err error, response *dns.Msg) string {
	var timeout net.Error
	var certificate *tls.CertificateVerificationError
	switch {
	case errors.As(err, &timeout) && timeout.Timeout():
		return "timeout"
	case errors.As(err, &certificate):
		return "certificate"
	case response != nil && response.Rcode == dns.RcodeServerFailure:
		return "servfail"
	default:
		return "exchange"
	}
}

func (f *dnsFilter) checkAliases(q *dnsFilterQuery, answers []dns.RR) (blockedAlias string, overflow bool) {
	// Answers can be out of order. Only visit targets reachable from the
	// question, once each, without modifying an answer owned by the cache.
	var chain [17]string
	chain[0] = q.domain
	count := 1
	for i := 0; i < count; i++ {
		for _, answer := range answers {
			alias, ok := answer.(*dns.CNAME)
			if !ok || alias.Hdr.Class != q.question.Qclass || dnsFilterName(alias.Hdr.Name) != chain[i] {
				continue
			}
			target := dnsFilterName(alias.Target)
			if target == "" || slices.Contains(chain[:count], target) {
				continue
			}
			if count == len(chain) {
				return "", true
			}
			if decision := f.decide(target, dns.TypeCNAME, q.uid); decision.Blocked {
				q.dnsDecision = decision
				return target, false
			}
			chain[count] = target
			count++
		}
	}
	return "", false
}
