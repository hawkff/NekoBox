package libcore

import (
	"context"
	"errors"
	"testing"
	"time"

	"github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	R "github.com/sagernet/sing-box/route/rule"
	"github.com/sagernet/sing/service"
)

// Capture the real box's registered transports, but never dial a resolver.
type fallbackTestRouter struct {
	adapter.DNSRouter
	exchange func(*dns.Msg, adapter.DNSQueryOptions) (*dns.Msg, error)
}

func (r fallbackTestRouter) Exchange(_ context.Context, message *dns.Msg, options adapter.DNSQueryOptions) (*dns.Msg, error) {
	return r.exchange(message, options)
}

func (r fallbackTestRouter) ExchangeAsync(_ context.Context, message *dns.Msg, options adapter.DNSQueryOptions, callback func(*dns.Msg, error)) {
	callback(r.exchange(message, options))
}

func TestIsolatedDNSOnlyForTrustedNames(t *testing.T) {
	t.Chdir(t.TempDir())
	for _, policy := range []string{"", `{"standalone":true,"allow":["private.example"]}`} {
		box, err := NewVpnBoxInstance(firewallTestConfig, nil, policy, `{"isolated":[10042],"trusted":{"10042":["allowed.example","*.host.example"]}}`)
		if err != nil {
			t.Fatal(err)
		}
		defer box.Close()
		router := service.FromContext[adapter.DNSRouter](box.ctx).(*filteredDNSRouter)
		if router.filter != nil {
			list, _ := compileDNSListFixture(t, "||alias.host.example^$dnsrewrite=private.example")
			list.id, list.rewriteEnabled = "fixture", true
			router.filter.lists = []dnsList{list}
			router.filter.rewrites = true
		}
		calls := 0
		router.DNSRouter = fallbackTestRouter{exchange: func(req *dns.Msg, _ adapter.DNSQueryOptions) (*dns.Msg, error) {
			calls++
			return new(dns.Msg).SetReply(req), nil
		}}
		ctx := adapter.WithContext(t.Context(), &adapter.InboundContext{InboundType: "tun", ProcessInfo: &adapter.ConnectionOwner{UserId: 10042}})
		for _, async := range []bool{false, true} {
			for _, name := range []string{"private.example.", "host.example.", "allowed.example.", "a.host.example.", "alias.host.example."} {
				want := name == "allowed.example." || name == "a.host.example." || name == "alias.host.example." && policy == ""
				req := new(dns.Msg).SetQuestion(name, dns.TypeA)
				before := calls
				check := func(res *dns.Msg, err error) {
					if err != nil || res == nil || (res.Rcode == dns.RcodeRefused) == want || (calls != before) != want {
						t.Fatalf("name=%s policy=%t async=%t forwarded=%d: %v", name, policy != "", async, calls-before, err)
					}
				}
				if async {
					router.ExchangeAsync(ctx, req, adapter.DNSQueryOptions{}, check)
				} else {
					check(router.Exchange(ctx, req, adapter.DNSQueryOptions{}))
				}
			}
		}
	}
}

func TestDNSFallback(t *testing.T) {
	t.Chdir(t.TempDir())
	const config = `{"log":{"disabled":true},"outbounds":[{"type":"direct","tag":"direct"}],"dns":{"final":"encrypted","servers":[
		{"type":"https","tag":"encrypted","server":"192.0.2.1","tls":{"enabled":true,"server_name":"primary.test"}},
		{"type":"tls","tag":"encrypted-secondary","server":"192.0.2.2","tls":{"enabled":true,"server_name":"secondary.test"}}]}}`
	box, err := NewFilteredSingBoxInstance(config, nil, `{"standalone":true,"fallback":true,"cname":true,"deny":["blocked.test"]}`)
	if err != nil {
		t.Fatal(err)
	}
	defer box.Close()
	if err := box.PreStart(); err != nil {
		t.Fatal(err)
	}
	registered := service.FromContext[adapter.DNSRouter](box.ctx).(*filteredDNSRouter)
	if registered.manager == nil || registered.manager != service.FromContext[adapter.DNSTransportManager](box.ctx) {
		t.Fatal("wrong DNS transport manager")
	}
	secondary, ok := registered.manager.Transport("encrypted-secondary")
	if !ok || secondary.Type() != "tls" || registered.manager.Default().Tag() != "encrypted" {
		t.Fatal("wrong standalone transports")
	}
	for _, server := range []adapter.DNSTransport{registered.manager.Default(), secondary} {
		if _, ok := server.(adapter.IdleConnectionKeeper); !ok {
			t.Fatal("lost resolver idle connection management")
		}
		if _, ok := server.(adapter.Referrer); !ok {
			t.Fatal("lost resolver route references")
		}
	}
	for _, router := range []filteredDNSRouter{
		{manager: registered.manager, filter: &dnsFilter{standalone: true}},
		{manager: registered.manager, filter: &dnsFilter{fallback: true}},
		{filter: registered.filter},
		{manager: unencryptedTestManager{registered.manager}, filter: registered.filter},
	} {
		options := adapter.DNSQueryOptions{}
		if retry, secondary := router.fallbackQuery(box.ctx, new(dns.Msg), &options); retry != nil || secondary != nil || options.Timeout != 0 {
			t.Fatal("enabled fallback without both consent and an encrypted transport")
		}
	}
	for _, async := range []bool{false, true} {
		for _, tc := range []struct {
			name  string
			calls int
			rcode int
		}{
			{"blocked", 0, dns.RcodeSuccess}, {"nodata", 1, dns.RcodeSuccess}, {"alias", 1, dns.RcodeSuccess},
			{"nxdomain", 1, dns.RcodeNameError}, {"refused", 1, dns.RcodeRefused}, {"canceled", 1, 0},
			{"servfail", 2, dns.RcodeSuccess}, {"timeout", 2, dns.RcodeSuccess}, {"both-fail", 2, dns.RcodeServerFailure},
		} {
			ctx, cancel := context.WithCancel(adapter.WithContext(box.ctx, &adapter.InboundContext{InboundType: "tun", Inbound: "tun-in"}))
			message := new(dns.Msg).SetQuestion(tc.name+".test.", dns.TypeA).SetEdns0(1232, true)
			id, question := message.Id, message.Question[0]
			calls, callbacks := 0, 0
			router := *registered
			router.DNSRouter = fallbackTestRouter{exchange: func(req *dns.Msg, options adapter.DNSQueryOptions) (*dns.Msg, error) {
				calls++
				if options.Timeout <= 0 || options.Timeout > time.Second || req.Id != id || req.Question[0] != question || !req.IsEdns0().Do() {
					t.Fatal("wrong budget or modified query")
				}
				answer := new(dns.Msg).SetReply(req)
				if calls == 1 {
					if options.Transport != nil {
						t.Fatal("bypassed primary")
					}
					switch tc.name {
					case "alias":
						answer.Answer = []dns.RR{&dns.CNAME{Hdr: dns.RR_Header{Name: question.Name, Rrtype: dns.TypeCNAME, Class: dns.ClassINET}, Target: "blocked.test."}}
					case "timeout", "both-fail":
						req.Id++
						req.Question[0].Name = "changed.test."
						req.IsEdns0().SetUDPSize(0)
						return nil, context.DeadlineExceeded
					case "canceled":
						cancel()
						return nil, errors.New("closed")
					case "servfail":
						answer.Rcode = dns.RcodeServerFailure
					default:
						answer.Rcode = tc.rcode
					}
				} else if options.Transport != secondary || req.IsEdns0().UDPSize() != 1232 {
					t.Fatal("wrong retry transport or EDNS")
				} else if tc.name == "both-fail" {
					return nil, context.DeadlineExceeded
				}
				return answer, nil
			}}
			finish := func(answer *dns.Msg, err error) {
				callbacks++
				if tc.name == "canceled" {
					if !errors.Is(err, context.Canceled) || answer != nil {
						t.Fatal("lost cancellation")
					}
				} else if err != nil || answer == nil || answer.Id != id || answer.Rcode != tc.rcode || len(answer.Answer) != 0 {
					t.Fatalf("%s async=%t: %v, %v", tc.name, async, answer, err)
				}
			}
			options := adapter.DNSQueryOptions{Timeout: 2 * time.Second}
			if async {
				router.ExchangeAsync(ctx, message, options, finish)
			} else {
				finish(router.Exchange(ctx, message, options))
			}
			cancel()
			if tc.name == "both-fail" {
				failure := router.filter.activity.batch.Failure
				if failure == nil || failure.Location != "secondary" || failure.Reason != "timeout" {
					t.Fatalf("wrong fallback failure: %+v", failure)
				}
			}
			if calls != tc.calls || callbacks != 1 {
				t.Fatalf("%s async=%t: %d attempts, %d completions", tc.name, async, calls, callbacks)
			}
		}
	}
}

type unencryptedTestManager struct{ adapter.DNSTransportManager }

type unencryptedTestTransport struct{ adapter.DNSTransport }

func (unencryptedTestTransport) Type() string { return "udp" }

func (m unencryptedTestManager) Transport(tag string) (adapter.DNSTransport, bool) {
	transport, ok := m.DNSTransportManager.Transport(tag)
	return unencryptedTestTransport{transport}, ok
}

func TestRetryDNSFailureRejectsDenials(t *testing.T) {
	ctx := context.Background()
	for _, err := range []error{context.Canceled, R.ErrDrop, &R.RejectedError{Cause: errors.New("rule")}} {
		if retryDNSFailure(ctx, nil, err) {
			t.Fatal("retried denial", err)
		}
	}
	answer := new(dns.Msg).SetEdns0(1232, false)
	answer.Rcode = dns.RcodeServerFailure
	answer.IsEdns0().Option = append(answer.IsEdns0().Option, &dns.EDNS0_EDE{InfoCode: dns.ExtendedErrorCodeFiltered})
	if retryDNSFailure(ctx, answer, nil) {
		t.Fatal("retried explicit filtering")
	}
}
