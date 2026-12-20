package libcore

import (
	"context"
	"errors"
	"time"

	"github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	boxdns "github.com/sagernet/sing-box/dns"
	R "github.com/sagernet/sing-box/route/rule"
	"github.com/sagernet/sing/service"
)

// CheckEncryptedResolver asks only the selected live transport for the DNS root.
// It must neither retry on the other provider nor take a cached answer.
func (b *BoxInstance) CheckEncryptedResolver(secondary bool) (ok bool) {
	defer deferPanicToError("CheckEncryptedResolver", func(error) { ok = false })
	if b.dnsFilter == nil || !b.dnsFilter.standalone || secondary && !b.dnsFilter.fallback {
		return false
	}
	b.access.Lock()
	parent, done, err := b.admitCoreWorkLocked()
	b.access.Unlock()
	if err != nil {
		return false
	}
	defer done()
	tag := "encrypted"
	if secondary {
		tag = "encrypted-secondary"
	}
	manager := service.FromContext[adapter.DNSTransportManager](parent)
	if manager == nil {
		return false
	}
	transport, found := manager.Transport(tag)
	if !found || !encryptedDNSType(transport.Type()) {
		return false
	}
	ctx, cancel := context.WithTimeout(parent, 5*time.Second)
	defer cancel()
	answer, err := transport.Exchange(ctx, new(dns.Msg).SetQuestion(".", dns.TypeNS))
	return err == nil && answer != nil && answer.Response && answer.Rcode == dns.RcodeSuccess && len(answer.Answer) > 0
}

// The standalone resolvers. Never treat a plain or system transport as one.
func encryptedDNSType(kind string) bool {
	switch kind {
	case C.DNSTypeHTTPS, C.DNSTypeTLS, dnsTypeDNSCrypt, dnsTypeODoH:
		return true
	}
	return false
}

func (r *filteredDNSRouter) fallbackQuery(ctx context.Context, message *dns.Msg, options *adapter.DNSQueryOptions) (*dns.Msg, adapter.DNSTransport) {
	if !r.filter.standalone || !r.filter.fallback || r.manager == nil {
		return nil, nil
	}
	secondary, ok := r.manager.Transport("encrypted-secondary")
	if !ok || secondary == nil || !encryptedDNSType(secondary.Type()) {
		return nil, nil
	}
	// sing-box enforces Timeout per attempt. Leave room for both before the 10s hijack timeout.
	budget := 8 * time.Second
	if options.Timeout != 0 {
		budget = min(budget, options.Timeout)
	}
	if deadline, ok := ctx.Deadline(); ok {
		budget = min(budget, time.Until(deadline))
	}
	if budget/2 <= 0 {
		return nil, nil
	}
	options.Timeout = budget / 2
	// The primary may rewrite the ID or EDNS options before completing asynchronously.
	return message.Copy(), secondary
}

func retryDNSFailure(ctx context.Context, response *dns.Msg, err error) bool {
	if ctx.Err() != nil || errors.Is(err, context.Canceled) || R.IsRejected(err) || errors.Is(err, R.ErrDrop) ||
		errors.Is(err, boxdns.ErrResponseRejected) || errors.Is(err, boxdns.ErrResponseRejectedCached) {
		return false
	}
	if response == nil {
		return true
	}
	// Negative answers, aliases and explicit failures such as filtering or DNSSEC errors are final.
	if response.Rcode != dns.RcodeServerFailure || len(response.Answer) != 0 {
		return false
	}
	if opt := response.IsEdns0(); opt != nil {
		for _, option := range opt.Option {
			if option.Option() == dns.EDNS0EDE {
				return false
			}
		}
	}
	return true
}
