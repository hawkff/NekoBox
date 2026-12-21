package libcore

import (
	"context"
	"errors"
	"strings"
	"sync/atomic"

	"github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	boxdns "github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing-box/log"
)

// The router can return a cached or predefined answer without reaching a resolver.
// Match the question too: a bootstrap lookup may inherit the same context.
type dnsUpstreamAnswer struct {
	question dns.Question
	order    *atomic.Uint64
	received atomic.Uint64
}

type dnsAnswerKey struct{}

func (q *dnsFilterQuery) trackAnswer(ctx context.Context, message *dns.Msg, activity *dnsActivity) context.Context {
	q.answer = &dnsUpstreamAnswer{question: message.Question[0], order: &activity.order}
	return context.WithValue(ctx, dnsAnswerKey{}, q.answer)
}

func dnsAnswered(response *dns.Msg, err error) bool {
	return err == nil && response != nil && (response.Rcode == dns.RcodeSuccess || response.Rcode == dns.RcodeNameError)
}

func (a *dnsUpstreamAnswer) matches(message *dns.Msg) bool {
	if a == nil || message == nil || len(message.Question) != 1 {
		return false
	}
	q := message.Question[0]
	return a.question.Qtype == q.Qtype && a.question.Qclass == q.Qclass && strings.EqualFold(a.question.Name, q.Name)
}

func trackedDNSAnswer(ctx context.Context, request *dns.Msg) *dnsUpstreamAnswer {
	answer, _ := ctx.Value(dnsAnswerKey{}).(*dnsUpstreamAnswer)
	if !answer.matches(request) {
		return nil
	}
	return answer
}

func (a *dnsUpstreamAnswer) note(transport adapter.DNSTransport, response *dns.Msg, err error) {
	if a == nil {
		return
	}
	if err != nil {
		// Before Android 10, UnknownHostException maps both offline and missing names to NXDOMAIN.
		if local, ok := transport.(*platformLocalDNSTransport); ok && !local.raw {
			return
		}
		var rcode boxdns.RcodeError
		if !errors.As(err, &rcode) || int(rcode) != dns.RcodeNameError {
			return
		}
	} else if !dnsAnswered(response, nil) || !a.matches(response) {
		return
	}
	// Another query can fail before the router finishes processing this response.
	a.received.Store(a.order.Add(1))
}

type dnsRecoveryRegistry struct{ adapter.DNSTransportRegistry }

func (r dnsRecoveryRegistry) CreateDNSTransport(ctx context.Context, logger log.ContextLogger, tag, kind string, options any) (adapter.DNSTransport, error) {
	transport, err := r.DNSTransportRegistry.CreateDNSTransport(ctx, logger, tag, kind, options)
	if err != nil {
		return nil, err
	}
	switch kind {
	case C.DNSTypeUDP, C.DNSTypeTCP, C.DNSTypeHTTPS, C.DNSTypeTLS, C.DNSTypeHTTP3, C.DNSTypeQUIC, dnsTypeDNSCrypt, dnsTypeODoH:
	case C.DNSTypeLocal:
		if _, platform := transport.(*platformLocalDNSTransport); !platform {
			return transport, nil
		}
	default:
		// Tailscale mixes local MagicDNS and forwarded answers. Use expiry until it exposes the distinction.
		return transport, nil
	}
	wrapped := &dnsRecoveryTransport{transport}
	if keeper, ok := transport.(adapter.IdleConnectionKeeper); ok {
		return struct {
			*dnsRecoveryTransport
			adapter.IdleConnectionKeeper
		}{wrapped, keeper}, nil
	}
	return wrapped, nil
}

type dnsRecoveryTransport struct{ adapter.DNSTransport }

func (t *dnsRecoveryTransport) References() ([]string, []string) {
	if ref, ok := t.DNSTransport.(adapter.Referrer); ok {
		return ref.References()
	}
	return nil, nil
}

func (t *dnsRecoveryTransport) Exchange(ctx context.Context, message *dns.Msg) (*dns.Msg, error) {
	answer := trackedDNSAnswer(ctx, message)
	response, err := t.DNSTransport.Exchange(ctx, message)
	answer.note(t.DNSTransport, response, err)
	return response, err
}

func (t *dnsRecoveryTransport) ExchangeAsync(ctx context.Context, message *dns.Msg, callback func(*dns.Msg, error)) {
	answer := trackedDNSAnswer(ctx, message)
	t.DNSTransport.ExchangeAsync(ctx, message, func(response *dns.Msg, err error) {
		answer.note(t.DNSTransport, response, err)
		callback(response, err)
	})
}
