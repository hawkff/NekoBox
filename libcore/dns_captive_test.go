package libcore

import (
	"context"
	"errors"
	"net"
	"sync/atomic"
	"testing"

	"github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
)

func TestCaptivePortalDNSException(t *testing.T) {
	previous := rawQueryFunc
	t.Cleanup(func() { rawQueryFunc = previous })
	var system atomic.Int32
	var queried int64
	rawQueryFunc = func(networkHandle int64, request []byte) ([]byte, error) {
		system.Add(1)
		queried = networkHandle
		var query dns.Msg
		if err := query.Unpack(request); err != nil {
			return nil, err
		}
		answer := new(dns.Msg).SetReply(&query)
		answer.Answer = []dns.RR{&dns.A{Hdr: dns.RR_Header{Name: query.Question[0].Name, Rrtype: dns.TypeA, Class: dns.ClassINET, Ttl: 60}, A: net.IPv4(192, 0, 2, 7)}}
		return answer.Pack()
	}
	var encrypted atomic.Int32
	resolver := fallbackTestRouter{exchange: func(*dns.Msg, adapter.DNSQueryOptions) (*dns.Msg, error) {
		encrypted.Add(1)
		return nil, errors.New("resolver unreachable behind the portal")
	}}
	ctx := adapter.WithContext(context.Background(), &adapter.InboundContext{InboundType: "tun"})
	exchange := func(t *testing.T, router *filteredDNSRouter, name string) *dns.Msg {
		t.Helper()
		answer, err := router.Exchange(ctx, new(dns.Msg).SetQuestion(name, dns.TypeA), adapter.DNSQueryOptions{})
		if err != nil {
			t.Fatal(err)
		}
		return answer
	}

	off, err := newDNSFilter(`{"standalone":true,"deny":["blocked.test"]}`)
	if err != nil {
		t.Fatal(err)
	}
	box := &BoxInstance{dnsFilter: off}
	if box.SetCaptivePortalNetwork(42) {
		t.Fatal("accepted a captive portal network without the opt-in")
	}
	if answer := exchange(t, &filteredDNSRouter{filter: off, DNSRouter: resolver}, "portal.test."); answer.Rcode != dns.RcodeServerFailure || system.Load() != 0 {
		t.Fatal("used system DNS without the opt-in")
	}

	filter, err := newDNSFilter(`{"standalone":true,"captive":true,"deny":["blocked.test"]}`)
	if err != nil {
		t.Fatal(err)
	}
	router := &filteredDNSRouter{filter: filter, DNSRouter: resolver}
	box = &BoxInstance{dnsFilter: filter}
	if !box.SetCaptivePortalNetwork(42) {
		t.Fatal("refused the opted-in captive portal network")
	}
	if answer := exchange(t, router, "portal.test."); len(answer.Answer) != 1 || system.Load() != 1 || queried != 42 {
		t.Fatal("captive portal name did not use the portal network's resolver")
	}
	if answer := exchange(t, router, "blocked.test."); len(answer.Answer) != 0 || system.Load() != 1 {
		t.Fatal("captive portal exception bypassed the filter")
	}
	for _, async := range []bool{false, true} {
		filter.activity.record(dnsFilterQuery{dnsDecision: dnsDecision{Source: "resolver_error"}}, "")
		req := new(dns.Msg).SetQuestion("portal.test.", dns.TypeA)
		if async {
			done := make(chan error, 1)
			router.ExchangeAsync(ctx, req, adapter.DNSQueryOptions{}, func(_ *dns.Msg, err error) { done <- err })
			if err := <-done; err != nil {
				t.Fatal(err)
			}
		} else {
			exchange(t, router, "portal.test.")
		}
		if filter.activity.batch.Failure != nil {
			t.Fatal("live portal answer did not clear the failure")
		}
	}
	before := encrypted.Load()
	count := system.Load()
	box.SetCaptivePortalNetwork(0)
	if answer := exchange(t, router, "portal.test."); answer.Rcode != dns.RcodeServerFailure || system.Load() != count || encrypted.Load() != before+1 {
		t.Fatal("did not return to the encrypted resolver after validation")
	}

	profile, err := newDNSFilter(`{"captive":true}`)
	if err != nil || profile.captive {
		t.Fatal("captive portal exception allowed outside standalone modes")
	}
}
