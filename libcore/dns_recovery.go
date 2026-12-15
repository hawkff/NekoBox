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
	received atomic.Bool
}

type dnsAnswerKey struct{}

func (q *dnsFilterQuery) trackAnswer(ctx context.Context, message *dns.Msg) context.Context {
	q.answer = &dnsUpstreamAnswer{question: message.Question[0]}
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

func (a *dnsUpstreamAnswer) note(response *dns.Msg, err error) {
	if a == nil {
		return
	}
	// The Android lookup API can return NXDOMAIN as an error. The DNS client turns it into a reply.
	var rcode boxdns.RcodeError
	if (dnsAnswered(response, err) && a.matches(response)) || (errors.As(err, &rcode) && int(rcode) == dns.RcodeNameError) {
		a.received.Store(true)
	}
}

type dnsRecoveryRegistry struct{ adapter.DNSTransportRegistry }

func (r dnsRecoveryRegistry) CreateDNSTransport(ctx context.Context, logger log.ContextLogger, tag, kind string, options any) (adapter.DNSTransport, error) {
	transport, err := r.DNSTransportRegistry.CreateDNSTransport(ctx, logger, tag, kind, options)
	if err != nil {
		return nil, err
	}
	switch kind {
	case C.DNSTypeUDP, C.DNSTypeTCP, C.DNSTypeHTTPS, C.DNSTypeTLS, C.DNSTypeHTTP3, C.DNSTypeQUIC:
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
	answer.note(response, err)
	return response, err
}

func (t *dnsRecoveryTransport) ExchangeAsync(ctx context.Context, message *dns.Msg, callback func(*dns.Msg, error)) {
	answer := trackedDNSAnswer(ctx, message)
	t.DNSTransport.ExchangeAsync(ctx, message, func(response *dns.Msg, err error) {
		answer.note(response, err)
		callback(response, err)
	})
}
