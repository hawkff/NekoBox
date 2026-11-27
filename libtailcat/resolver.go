package main

import (
	"context"
	"errors"
	"net"

	"golang.org/x/net/dns/dnsmessage"
)

var errReservedName = errors.New("names under .tailcat are never resolved")

// bootstrapResolver answers the sidecar's own lookups (relay list host, relays named only by host, STUN) through
// the core's DNS endpoint on dnsSocket, so the system resolver is never asked and nothing enters the VPN.
func bootstrapResolver(dnsSocket string, ev *events) *net.Resolver {
	return &net.Resolver{PreferGo: true, Dial: func(ctx context.Context, _, _ string) (net.Conn, error) {
		var dialer net.Dialer
		conn, err := dialer.DialContext(ctx, "unix", dnsSocket)
		if err != nil {
			ev.fail("dns_unavailable")
			return nil, err
		}
		return &bootstrapConn{streamConn{conn}}, nil
	}}
}

// bootstrapConn carries length-prefixed DNS messages (the unix stream hidden behind streamConn) and refuses to
// send a question for a reserved name.
type bootstrapConn struct{ streamConn }

// Write receives one whole length-prefixed query, as the Go resolver writes it; anything it cannot parse is refused.
func (c *bootstrapConn) Write(b []byte) (int, error) {
	var parser dnsmessage.Parser
	if len(b) < 2 {
		return 0, errReservedName
	}
	if _, err := parser.Start(b[2:]); err != nil {
		return 0, errReservedName
	}
	questions, err := parser.AllQuestions()
	if err != nil {
		return 0, errReservedName
	}
	for _, question := range questions {
		if reservedName(normalizeName(question.Name.String())) {
			return 0, errReservedName
		}
	}
	return c.Conn.Write(b)
}
