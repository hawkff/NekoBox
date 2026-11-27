package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"syscall"
	"time"

	"tailscale.com/tailcfg"
)

// resolveFunc resolves a name once for both families (lookupBoth over the sidecar's DNS endpoint).
type resolveFunc func(ctx context.Context, name string) (v4, v6 netip.Addr, err error)

const (
	maxRelayMap         = 8 << 20          // bounds a fetched relay list, as tailcat's own fetch does
	httpDialTimeout     = 30 * time.Second // for all of one dial of the relay list host
	optionalLookupBound = time.Second      // for the other family of a relay that already has a number
)

// dnsBudget is how long a lookup made on behalf of a dial may take: half of what is left of ctx, at most
// dnsTimeout, so the dial keeps the rest.
func dnsBudget(ctx context.Context) time.Duration {
	if deadline, ok := ctx.Deadline(); ok {
		return min(time.Until(deadline)/2, dnsTimeout)
	}
	return dnsTimeout
}

// fillRelayAddresses gives each relay node named only by host the addresses the sidecar resolves for it, once
// per name and for both families: the first A record and the first AAAA record, "none" for a family without
// one (the library's "do not use this family"). The library then dials numbers and never asks Go's resolver
// for a relay (see installResolvers). A name that cannot be resolved fails the whole fill, so no node is left
// for the library to resolve.
func fillRelayAddresses(ctx context.Context, resolve resolveFunc, regions []*tailcfg.DERPRegion) error {
	type addresses struct {
		v4, v6 netip.Addr
		err    error
	}
	resolved := map[string]addresses{}
	for _, region := range regions {
		if region == nil {
			continue
		}
		for _, node := range region.Nodes {
			if node == nil || node.HostName == "" || node.IPv4 != "" && node.IPv6 != "" {
				continue
			}
			name := normalizeName(node.HostName)
			found, ok := resolved[name]
			if !ok {
				if literal, err := netip.ParseAddr(name); err == nil {
					if literal.Unmap().Is4() {
						found.v4 = literal.Unmap()
					} else {
						found.v6 = literal
					}
				} else {
					// A node that already has a number only looks up the other family as an option: that lookup
					// gets a short bound of its own, so it never eats the time the dial needs.
					bound := dnsBudget(ctx)
					if numeric(node.IPv4) || numeric(node.IPv6) {
						bound = min(bound, optionalLookupBound)
					}
					lookupCtx, cancel := context.WithTimeout(ctx, bound)
					v4, v6, err := resolve(lookupCtx, name)
					cancel()
					found = addresses{v4, v6, err}
				}
				resolved[name] = found
			}
			// A node that already has a number for one family keeps it when the name does not resolve; only a node
			// left with nothing to dial fails the fill.
			if found.err != nil && !numeric(node.IPv4) && !numeric(node.IPv6) {
				return fmt.Errorf("relay address: %w", found.err)
			}
			if node.IPv4 == "" {
				node.IPv4 = addressOrNone(found.v4)
			}
			if node.IPv6 == "" {
				node.IPv6 = addressOrNone(found.v6)
			}
		}
	}
	return nil
}

func numeric(field string) bool {
	_, err := netip.ParseAddr(field)
	return err == nil
}

func addressOrNone(address netip.Addr) string {
	if !address.IsValid() {
		return "none"
	}
	return address.String()
}

// relayListTransport fills relay addresses into every relay list the library fetches (http.DefaultClient is
// only used for that), before tailcat decodes and caches it.
type relayListTransport struct {
	base    http.RoundTripper
	resolve resolveFunc
}

func (t *relayListTransport) RoundTrip(request *http.Request) (*http.Response, error) {
	response, err := t.base.RoundTrip(request)
	if err != nil || response.StatusCode != http.StatusOK {
		return response, err
	}
	body, err := io.ReadAll(io.LimitReader(response.Body, maxRelayMap+1))
	response.Body.Close()
	if err != nil || len(body) > maxRelayMap {
		return nil, errors.New("relay list unreadable or too large")
	}
	var relays tailcfg.DERPMap
	if json.Unmarshal(body, &relays) == nil && len(relays.Regions) > 0 {
		regions := make([]*tailcfg.DERPRegion, 0, len(relays.Regions))
		for _, region := range relays.Regions {
			regions = append(regions, region)
		}
		if err := fillRelayAddresses(request.Context(), t.resolve, regions); err != nil {
			return nil, err
		}
		if body, err = json.Marshal(&relays); err != nil {
			return nil, err
		}
	}
	response.Body = io.NopCloser(bytes.NewReader(body))
	response.ContentLength = int64(len(body))
	response.Header.Del("Content-Length")
	return response, nil
}

// httpDialer dials the relay list host at a number the sidecar resolved itself, IPv4 first, with protect's
// control on every socket when the VPN runs.
type httpDialer struct {
	resolve resolveFunc
	dialer  net.Dialer
}

func (d *httpDialer) dial(ctx context.Context, network, address string) (net.Conn, error) {
	host, port, err := net.SplitHostPort(address)
	if err != nil {
		return nil, err
	}
	var candidates []netip.Addr
	if literal, err := netip.ParseAddr(host); err == nil {
		candidates = []netip.Addr{literal}
	} else {
		v4, v6, err := d.resolve(ctx, host)
		if err != nil {
			return nil, err
		}
		for _, candidate := range []netip.Addr{v4, v6} {
			if candidate.IsValid() {
				candidates = append(candidates, candidate)
			}
		}
	}
	// Each attempt gets its share of what is left, so an address that never answers leaves time for the next.
	deadline, ok := ctx.Deadline()
	if !ok {
		deadline = time.Now().Add(httpDialTimeout)
	}
	var lastErr error
	for i, candidate := range candidates {
		attempt, cancel := context.WithTimeout(ctx, time.Until(deadline)/time.Duration(len(candidates)-i))
		conn, err := d.dialer.DialContext(attempt, network, net.JoinHostPort(candidate.String(), port))
		cancel()
		if err == nil {
			return conn, nil
		}
		lastErr = err
	}
	return nil, lastErr
}

// protectControl hands each socket of a dial to p before it connects; a refusal fails the dial.
func protectControl(p *protector) func(network, address string, raw syscall.RawConn) error {
	return func(_, _ string, raw syscall.RawConn) error {
		var protectErr error
		if err := raw.Control(func(fd uintptr) { protectErr = p.protect(int(fd)) }); err != nil {
			return err
		}
		return protectErr
	}
}

// installHTTP sets up http.DefaultTransport, which only the relay list fetch uses: no proxy, numbers the sidecar
// resolved itself, protection when p is set, and relay addresses filled into the fetched list.
func installHTTP(resolve resolveFunc, p *protector) {
	base := http.DefaultTransport.(*http.Transport)
	dialer := &httpDialer{resolve: resolve, dialer: net.Dialer{KeepAlive: 30 * time.Second}}
	if p != nil {
		dialer.dialer.Control = protectControl(p)
	}
	base.Proxy = nil
	base.DialContext = dialer.dial
	http.DefaultTransport = &relayListTransport{base: base, resolve: resolve}
}
