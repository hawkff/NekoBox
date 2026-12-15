package libcore

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"testing"
	"time"

	"github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	boxdns "github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing/service"
)

func TestDNSActivityRecovery(t *testing.T) {
	box := &BoxInstance{dnsFilter: &dnsFilter{standalone: true}}
	r := &filteredDNSRouter{filter: box.dnsFilter}
	q := dnsFilterQuery{domain: "private.test"}
	finish := func(q dnsFilterQuery, response *dns.Msg, err error) {
		_, _ = r.finish(context.Background(), q, response, err)
	}
	drain := func() dnsActivityBatch {
		t.Helper()
		raw := box.DrainDnsActivity()
		var batch dnsActivityBatch
		if strings.Contains(raw, "secret") || json.Unmarshal([]byte(raw), &batch) != nil {
			t.Fatal("unsafe or invalid activity")
		}
		return batch
	}
	finish(q, nil, errors.New("secret"))
	batch := drain()
	if batch.Failure == nil || batch.Failure.Location != "primary" || batch.Failure.Reason != "exchange" || len(batch.Events) != 0 {
		t.Fatal("missing anonymous failure or recorded without consent")
	}
	blocked := q
	blocked.Blocked = true
	finish(blocked, nil, nil)
	local := q
	local.local = new(dns.Msg)
	finish(local, nil, nil)
	if drain().Failure == nil {
		t.Fatal("local decision cleared upstream failure")
	}
	box.SetDnsHistory(true)
	q.history = box.dnsFilter.activity.history.Load()
	finish(q, &dns.Msg{MsgHdr: dns.MsgHdr{Rcode: dns.RcodeServerFailure}}, nil)
	req := new(dns.Msg).SetQuestion("private.test.", dns.TypeA)
	ctx := q.trackAnswer(context.Background(), req, &box.dnsFilter.activity)
	reply := new(dns.Msg).SetReply(req)
	trackedDNSAnswer(ctx, req).note(nil, reply, nil)
	finish(q, reply, nil)
	batch = drain()
	if batch.Failures != 2 || batch.Failure != nil || len(batch.Events) != 2 ||
		batch.Events[0].Failure == nil || batch.Events[0].Failure.Reason != "servfail" || batch.Events[1].Failure != nil {
		t.Fatal("same-batch recovery must preserve the saved failure only")
	}
	finish(q, nil, context.DeadlineExceeded)
	box.dnsFilter.activity.batch.Failure.Time = time.Now().Add(-time.Minute).UnixMilli()
	if drain().Failure != nil {
		t.Fatal("stale warning")
	}
}

func TestDNSRecoveryCannotClearANewerFailure(t *testing.T) {
	r := &filteredDNSRouter{filter: &dnsFilter{}}
	activity := &r.filter.activity
	req := new(dns.Msg).SetQuestion("site.test.", dns.TypeA)
	reply := new(dns.Msg).SetReply(req)
	q := dnsFilterQuery{}
	ctx := q.trackAnswer(context.Background(), req, activity)
	trackedDNSAnswer(ctx, req).note(nil, reply, nil)
	_, _ = r.finish(ctx, dnsFilterQuery{}, nil, context.DeadlineExceeded)
	_, _ = r.finish(ctx, q, reply, nil)
	if activity.batch.Failure == nil {
		t.Fatal("older reply cleared a newer failure")
	}
	ctx = q.trackAnswer(ctx, req, activity)
	trackedDNSAnswer(ctx, req).note(nil, reply, nil)
	_, _ = r.finish(ctx, q, reply, nil)
	if activity.batch.Failure != nil || activity.batch.Failures != 1 {
		t.Fatal("new reply should clear only the warning")
	}
}

func TestDNSRecoveryWithBlockedAlias(t *testing.T) {
	filter, err := newDNSFilter(`{"cname":true,"deny":["blocked.test"]}`)
	if err != nil {
		t.Fatal(err)
	}
	r := &filteredDNSRouter{filter: filter}
	ctx := adapter.WithContext(context.Background(), &adapter.InboundContext{InboundType: "tun"})
	request := new(dns.Msg).SetQuestion("site.test.", dns.TypeA)
	reply := new(dns.Msg).SetReply(request)
	reply.Answer = []dns.RR{&dns.CNAME{
		Hdr: dns.RR_Header{Name: "site.test.", Rrtype: dns.TypeCNAME, Class: dns.ClassINET}, Target: "blocked.test.",
	}}
	q := r.prepare(ctx, request, adapter.DNSQueryOptions{})
	_, _ = r.finish(ctx, q, nil, context.DeadlineExceeded)
	ctx = q.trackAnswer(ctx, request, &filter.activity)
	_, _ = r.finish(ctx, q, reply, nil)
	if filter.activity.batch.Failure == nil || filter.activity.batch.Blocked != 1 {
		t.Fatal("cached alias must count as blocked without clearing the warning")
	}
	trackedDNSAnswer(ctx, request).note(nil, reply, nil)
	_, _ = r.finish(ctx, q, reply, nil)
	if filter.activity.batch.Failure != nil || filter.activity.batch.Blocked != 2 {
		t.Fatal("fresh alias must count as blocked and clear the warning")
	}
}

func TestDNSRecoveryChecksTheQuestion(t *testing.T) {
	request := new(dns.Msg).SetQuestion("MiXeD.test.", dns.TypeA)
	q := dnsFilterQuery{}
	ctx := q.trackAnswer(context.Background(), request, &dnsActivity{})
	answer := trackedDNSAnswer(ctx, request)
	reply := new(dns.Msg).SetReply(request)
	reply.Question[0].Name = "mixed.test."
	answer.note(nil, reply, nil)
	if q.answer.received.Load() == 0 {
		t.Fatal("rejected case-normalized question")
	}
	q.answer.received.Store(0)
	for _, question := range []dns.Question{
		{Name: "bootstrap.test.", Qtype: dns.TypeA, Qclass: dns.ClassINET},
		{Name: "mixed.test.", Qtype: dns.TypeAAAA, Qclass: dns.ClassINET},
		{Name: "mixed.test.", Qtype: dns.TypeA, Qclass: dns.ClassCHAOS},
	} {
		reply.Question[0] = question
		answer.note(nil, reply, nil)
		trackedDNSAnswer(ctx, reply).note(nil, nil, boxdns.RcodeError(dns.RcodeNameError))
	}
	answer.note(nil, nil, boxdns.RcodeError(dns.RcodeServerFailure))
	if q.answer.received.Load() != 0 {
		t.Fatal("unrelated reply or failure counted as recovery")
	}
	answer.note(&platformLocalDNSTransport{raw: true}, nil, boxdns.RcodeError(dns.RcodeNameError))
	if q.answer.received.Load() == 0 {
		t.Fatal("explicit DNS error code did not count as an answer")
	}
}

type negativeLookupTransport struct{ successfulLookupTransport }

func (*negativeLookupTransport) Lookup(ctx *ExchangeContext, network, domain string) error {
	if domain == "missing.test." {
		ctx.ErrorCode(dns.RcodeNameError)
	} else {
		ctx.Success("192.0.2.1")
	}
	return nil
}

func TestDNSRecoveryNeedsTransportAnswer(t *testing.T) {
	t.Chdir(t.TempDir())
	const config = `{"log":{"disabled":true},"outbounds":[{"type":"direct","tag":"direct"}],"dns":{
		"servers":[{"type":"local","tag":"system"}],
		"rules":[{"domain":"blocked.test","action":"predefined","rcode":"NOERROR"}]}}`
	box, err := NewFilteredSingBoxInstance(config, &negativeLookupTransport{}, `{}`)
	if err != nil {
		t.Fatal(err)
	}
	defer box.Close()
	if err := box.PreStart(); err != nil {
		t.Fatal(err)
	}
	router := service.FromContext[adapter.DNSRouter](box.ctx).(*filteredDNSRouter)
	for _, async := range []bool{false, true} {
		ask := func(name string, fresh bool) {
			t.Helper()
			ctx, cancel := context.WithTimeout(adapter.WithContext(box.ctx, &adapter.InboundContext{InboundType: "tun"}), 3*time.Second)
			defer cancel()
			message := new(dns.Msg).SetQuestion(name, dns.TypeA)
			options := adapter.DNSQueryOptions{DisableCache: fresh}
			done := make(chan bool, 1)
			check := func(reply *dns.Msg, err error) { done <- dnsAnswered(reply, err) }
			if async {
				router.ExchangeAsync(ctx, message, options, check)
			} else {
				check(router.Exchange(ctx, message, options))
			}
			select {
			case ok := <-done:
				if !ok {
					t.Fatal("lookup failed", name)
				}
			case <-ctx.Done():
				t.Fatal(ctx.Err())
			}
		}
		ask("cached.test.", false)
		_, _ = router.finish(box.ctx, dnsFilterQuery{}, nil, context.DeadlineExceeded)
		ask("blocked.test.", false)
		ask("cached.test.", false)
		if router.filter.activity.batch.Failure == nil {
			t.Fatal("predefined or cached response cleared the warning")
		}
		ask("fresh.test.", true)
		if router.filter.activity.batch.Failure != nil {
			t.Fatal("transport answer did not clear the warning")
		}
		_, _ = router.finish(box.ctx, dnsFilterQuery{}, nil, context.DeadlineExceeded)
		ask("missing.test.", true)
		if router.filter.activity.batch.Failure == nil {
			t.Fatal("ambiguous legacy lookup cleared the warning")
		}
	}
}
