package libcore

import (
	"context"
	"slices"

	"github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	R "github.com/sagernet/sing-box/route/rule"
	"github.com/sagernet/sing/service"
)

type dnsFilterRegistry struct {
	service.Registry
	filter *dnsFilter
}

func (r *dnsFilterRegistry) Register(serviceType, value any) any {
	if serviceType == (*adapter.DNSRouter)(nil) {
		value = &filteredDNSRouter{value.(adapter.DNSRouter), r.filter}
	}
	return r.Registry.Register(serviceType, value)
}

func (r *dnsFilterRegistry) Clone() service.Registry {
	return &dnsFilterRegistry{r.Registry.Clone(), r.filter}
}

type filteredDNSRouter struct {
	adapter.DNSRouter
	filter *dnsFilter
}

type dnsFilterQuery struct {
	header   dns.MsgHdr
	question dns.Question
	domain   string
	uid      int32
	history  uint64
	dnsDecision
}

func (r *filteredDNSRouter) prepare(ctx context.Context, message *dns.Msg, options adapter.DNSQueryOptions) dnsFilterQuery {
	// Both hijack handlers clear Destination. A dialer's bootstrap or ECH
	// lookup can inherit inbound metadata, but isn't a captured question.
	metadata := adapter.ContextFrom(ctx)
	if metadata == nil || metadata.Destination.IsValid() || metadata.QueryType != 0 || options.Transport != nil ||
		!(metadata.InboundType == C.TypeTun || metadata.Inbound == "mixed-in" && metadata.InboundType == C.TypeMixed) ||
		len(message.Question) != 1 || message.Response || message.Opcode != dns.OpcodeQuery {
		return dnsFilterQuery{}
	}
	question := message.Question[0]
	name := dnsFilterName(question.Name)
	if name == "" {
		return dnsFilterQuery{}
	}
	uid := int32(-1)
	if owner := metadata.ProcessInfo; owner != nil {
		uid = dnsAppUID(owner.UserId)
		// Android may recycle a UID after uninstall. Require a package from
		// the original shared UID, or apply the ordinary rules.
		if packages := r.filter.exempt[uid]; len(packages) > 0 && !slices.ContainsFunc(owner.AndroidPackageNames, func(name string) bool {
			return name != "" && slices.Contains(packages, name)
		}) {
			uid = -1
		}
	}
	// Retain values, not the request's mutable header and question slice.
	return dnsFilterQuery{message.MsgHdr, question, name, uid, r.filter.activity.history.Load(), r.filter.decide(name, question.Qtype, uid)}
}

func (r *filteredDNSRouter) Exchange(ctx context.Context, message *dns.Msg, options adapter.DNSQueryOptions) (*dns.Msg, error) {
	q := r.prepare(ctx, message, options)
	if q.domain == "" {
		return r.DNSRouter.Exchange(ctx, message, options)
	}
	if q.Blocked || ctx.Err() != nil {
		return r.finish(ctx, q, nil, nil)
	}
	response, err := r.DNSRouter.Exchange(ctx, message, options)
	return r.finish(ctx, q, response, err)
}

func (r *filteredDNSRouter) ExchangeAsync(ctx context.Context, message *dns.Msg, options adapter.DNSQueryOptions, callback func(*dns.Msg, error)) {
	q := r.prepare(ctx, message, options)
	if q.domain == "" {
		r.DNSRouter.ExchangeAsync(ctx, message, options, callback)
		return
	}
	if q.Blocked || ctx.Err() != nil {
		callback(r.finish(ctx, q, nil, nil))
		return
	}
	r.DNSRouter.ExchangeAsync(ctx, message, options, func(response *dns.Msg, err error) {
		callback(r.finish(ctx, q, response, err))
	})
}

func (r *filteredDNSRouter) finish(ctx context.Context, q dnsFilterQuery, response *dns.Msg, err error) (*dns.Msg, error) {
	if ctx.Err() != nil {
		return nil, ctx.Err()
	}
	var alias string
	var overflow bool
	if err == nil && response != nil && r.filter.cname && q.Source == "" && !r.filter.protected(q.domain, q.question.Qtype) {
		alias, overflow = r.filter.checkAliases(&q, response.Answer)
	}
	// Standalone has no secondary resolver. Report failure promptly instead of waiting for a client retry.
	failed := !q.Blocked && (err != nil || overflow || response == nil || response.Rcode == dns.RcodeServerFailure) && !R.IsRejected(err)
	if failed {
		q.Source = "resolver_error"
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
			if decision := f.decide(target, q.question.Qtype, q.uid); decision.Blocked {
				q.dnsDecision = decision
				return target, false
			}
			chain[count] = target
			count++
		}
	}
	return "", false
}
