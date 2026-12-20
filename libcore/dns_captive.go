package libcore

import (
	"context"
	"errors"

	"github.com/miekg/dns"
)

var errCaptiveDNS = errors.New("invalid captive portal DNS answer")

// SetCaptivePortalNetwork sends captured standalone queries to the system resolver of
// one Android network while its captive portal is unvalidated. Zero returns them to the
// encrypted resolver. It reports false, and does nothing, unless the policy allowed the exception.
func (b *BoxInstance) SetCaptivePortalNetwork(networkHandle int64) bool {
	if b.dnsFilter == nil || !b.dnsFilter.captive || rawQueryFunc == nil {
		return false
	}
	b.dnsFilter.captiveNetwork.Store(networkHandle)
	return true
}

func (f *dnsFilter) captivePortalNetwork() int64 {
	if !f.captive {
		return 0
	}
	return f.captiveNetwork.Load()
}

// Bypass the router so portal answers never enter the shared cache.
func exchangeCaptiveDNS(ctx context.Context, networkHandle int64, message *dns.Msg) (*dns.Msg, error) {
	packed, err := message.Copy().Pack()
	if err != nil {
		return nil, err
	}
	type result struct {
		packet []byte
		err    error
	}
	done := make(chan result, 1)
	go func() {
		packet, err := rawQueryFunc(networkHandle, packed)
		done <- result{packet, err}
	}()
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case r := <-done:
		if r.err != nil {
			return nil, r.err
		}
		response := new(dns.Msg)
		if response.Unpack(r.packet) != nil || response.Id != message.Id || !response.Response {
			return nil, errCaptiveDNS
		}
		return response, nil
	}
}
