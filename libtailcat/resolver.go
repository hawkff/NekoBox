package main

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/netip"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"tailscale.com/net/dnscache"
)

// Every name lookup of the sidecar must yield at most one address. With two or more, Go's resolver sorts them
// by RFC 6724 (net/addrselect.go), which opens a plain UDP socket per candidate to find its source address:
// INET sockets that no protect hook ever sees. Both lookup paths therefore avoid that sort: the exit node's DNS
// is asked without net.Resolver, and the bootstrap resolver answers each query with at most one address.

const (
	dnsTimeout       = 10 * time.Second
	udpAnswerTimeout = 3 * time.Second
	maxDNSMessage    = 65535
)

var (
	errReservedName   = errors.New("names under .tailcat are never resolved")
	errMalformedQuery = errors.New("malformed DNS query")
	errBadAnswer      = errors.New("unexpected DNS answer")
)

// dnsExchange sends one DNS message and returns the answer.
type dnsExchange func(ctx context.Context, query []byte) ([]byte, error)

// exchangeDeadline bounds one exchange by ctx and dnsTimeout, whichever ends first.
func exchangeDeadline(ctx context.Context, limit time.Duration) time.Time {
	deadline := time.Now().Add(limit)
	if ctxDeadline, ok := ctx.Deadline(); ok && ctxDeadline.Before(deadline) {
		return ctxDeadline
	}
	return deadline
}

// streamExchange carries length-prefixed messages over a fresh stream per query.
func streamExchange(dial func(ctx context.Context) (net.Conn, error)) dnsExchange {
	return func(ctx context.Context, query []byte) ([]byte, error) {
		conn, err := dial(ctx)
		if err != nil {
			return nil, err
		}
		defer conn.Close()
		conn.SetDeadline(exchangeDeadline(ctx, dnsTimeout))
		if _, err := conn.Write(append(binary.BigEndian.AppendUint16(nil, uint16(len(query))), query...)); err != nil {
			return nil, err
		}
		var length uint16
		if err := binary.Read(conn, binary.BigEndian, &length); err != nil {
			return nil, err
		}
		answer := make([]byte, length)
		_, err = io.ReadFull(conn, answer)
		return answer, err
	}
}

func newQuery(name string, qtype dnsmessage.Type) ([]byte, uint16, error) {
	fqdn, err := dnsmessage.NewName(name + ".")
	if err != nil {
		return nil, 0, err
	}
	var id [2]byte
	rand.Read(id[:])
	message := dnsmessage.Message{
		Header:    dnsmessage.Header{ID: binary.BigEndian.Uint16(id[:]), RecursionDesired: true},
		Questions: []dnsmessage.Question{{Name: fqdn, Type: qtype, Class: dnsmessage.ClassINET}},
	}
	query, err := message.Pack()
	return query, message.Header.ID, err
}

// firstAddress asks for name's records of qtype (A or AAAA) and returns the first one; none is the zero Addr.
func firstAddress(ctx context.Context, exchange dnsExchange, name string, qtype dnsmessage.Type) (netip.Addr, error) {
	query, id, err := newQuery(name, qtype)
	if err != nil {
		return netip.Addr{}, err
	}
	raw, err := exchange(ctx, query)
	if err != nil {
		return netip.Addr{}, err
	}
	var answer dnsmessage.Message
	if err := answer.Unpack(raw); err != nil || answer.ID != id || !answer.Response {
		return netip.Addr{}, errBadAnswer
	}
	if answer.RCode != dnsmessage.RCodeSuccess {
		return netip.Addr{}, errors.New("DNS answer: " + answer.RCode.String())
	}
	for _, record := range answer.Answers {
		switch body := record.Body.(type) {
		case *dnsmessage.AResource:
			if qtype == dnsmessage.TypeA {
				return netip.AddrFrom4(body.A), nil
			}
		case *dnsmessage.AAAAResource:
			if qtype == dnsmessage.TypeAAAA {
				return netip.AddrFrom16(body.AAAA).Unmap(), nil
			}
		}
	}
	return netip.Addr{}, nil
}

// exitLookup resolves name with the exit node's DNS server: its first IPv4 address, else its first IPv6 one.
func exitLookup(ctx context.Context, exchange dnsExchange, name string) (netip.Addr, error) {
	var lastErr error
	for _, qtype := range []dnsmessage.Type{dnsmessage.TypeA, dnsmessage.TypeAAAA} {
		address, err := firstAddress(ctx, exchange, name, qtype)
		if err == nil && address.IsValid() {
			return address, nil
		}
		if err != nil {
			lastErr = err
		}
	}
	if lastErr == nil {
		lastErr = errors.New("no addresses")
	}
	return netip.Addr{}, lastErr
}

// exitExchange asks server:53 through the tunnel over UDP, and over TCP when the UDP answer is truncated or lost.
func exitExchange(t tunnel, server netip.Addr) dnsExchange {
	destination := netip.AddrPortFrom(server, 53)
	overTCP := streamExchange(func(ctx context.Context) (net.Conn, error) { return t.DialTCP(ctx, destination) })
	return func(ctx context.Context, query []byte) ([]byte, error) {
		if answer, err := udpExchange(ctx, t, destination, query); err == nil {
			var parser dnsmessage.Parser
			if header, err := parser.Start(answer); err == nil && !header.Truncated {
				return answer, nil
			}
		}
		return overTCP(ctx, query)
	}
}

func udpExchange(ctx context.Context, t tunnel, destination netip.AddrPort, query []byte) ([]byte, error) {
	conn, err := t.DialUDP(ctx, destination)
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	conn.SetDeadline(exchangeDeadline(ctx, udpAnswerTimeout))
	if _, err := conn.Write(query); err != nil {
		return nil, err
	}
	answer := make([]byte, maxDNSMessage)
	n, err := conn.Read(answer)
	return answer[:n], err
}

// installResolvers sends the sidecar's own lookups to the core's DNS endpoint: net.DefaultResolver (the relay
// list fetch, any dial by name) and the dnscache resolver the relay client uses. dnscache's bootstrap fallback
// over Tailscale's relays (net/dnsfallback) is installed only by Tailscale's control client, which tailcat
// never creates; it is cleared here so that a failed lookup can only fail.
func installResolvers(dnsSocket string, ev *events) {
	bootstrap := bootstrapResolver(dnsSocket, ev)
	net.DefaultResolver.PreferGo = true
	net.DefaultResolver.Dial = bootstrap.Dial
	dnscache.Get().Forward = bootstrap
	dnscache.Get().LookupIPFallback = nil
}

// bootstrapResolver answers through the core's DNS endpoint on dnsSocket, so the system resolver is never asked
// and nothing enters the VPN, and gives each query at most one address (see the note at the top).
func bootstrapResolver(dnsSocket string, ev *events) *net.Resolver {
	exchange := streamExchange(func(ctx context.Context) (net.Conn, error) {
		var dialer net.Dialer
		conn, err := dialer.DialContext(ctx, "unix", dnsSocket)
		if err != nil {
			ev.fail("dns_unavailable")
		}
		return conn, err
	})
	return &net.Resolver{PreferGo: true, Dial: func(ctx context.Context, _, _ string) (net.Conn, error) {
		return &oneAddressConn{ctx: ctx, exchange: exchange}, nil
	}}
}

// oneAddressConn is what the Go resolver dials: it takes one length-prefixed query per Write and answers it
// itself. It is only a net.Conn, never a net.PacketConn, so the resolver keeps stream framing.
type oneAddressConn struct {
	ctx      context.Context
	exchange dnsExchange
	deadline time.Time
	answer   []byte
}

func (c *oneAddressConn) Write(b []byte) (int, error) {
	if len(b) < 2 || int(binary.BigEndian.Uint16(b)) != len(b)-2 {
		return 0, errMalformedQuery
	}
	ctx := c.ctx
	if !c.deadline.IsZero() {
		var cancel context.CancelFunc
		ctx, cancel = context.WithDeadline(ctx, c.deadline)
		defer cancel()
	}
	answer, err := answerOneAddress(ctx, c.exchange, b[2:])
	if err != nil {
		return 0, err
	}
	c.answer = append(binary.BigEndian.AppendUint16(nil, uint16(len(answer))), answer...)
	return len(b), nil
}

func (c *oneAddressConn) Read(b []byte) (int, error) {
	if len(c.answer) == 0 {
		return 0, io.EOF
	}
	n := copy(b, c.answer)
	c.answer = c.answer[n:]
	return n, nil
}

func (c *oneAddressConn) Close() error                       { return nil }
func (c *oneAddressConn) LocalAddr() net.Addr                { return &net.UnixAddr{Name: "bootstrap", Net: "unix"} }
func (c *oneAddressConn) RemoteAddr() net.Addr               { return &net.UnixAddr{Name: "dns", Net: "unix"} }
func (c *oneAddressConn) SetDeadline(t time.Time) error      { c.deadline = t; return nil }
func (c *oneAddressConn) SetReadDeadline(t time.Time) error  { return nil }
func (c *oneAddressConn) SetWriteDeadline(t time.Time) error { return c.SetDeadline(t) }

// answerOneAddress answers query through exchange with at most one address: an A query keeps its first A
// record, an AAAA query is answered empty when the name has an A record and keeps its first AAAA record
// otherwise. An "ip" lookup asks both, so it ends with one address. Other types pass unchanged; reserved
// names are never sent.
func answerOneAddress(ctx context.Context, exchange dnsExchange, query []byte) ([]byte, error) {
	var request dnsmessage.Message
	if err := request.Unpack(query); err != nil || len(request.Questions) != 1 {
		return nil, errMalformedQuery
	}
	question := request.Questions[0]
	if reservedName(normalizeName(question.Name.String())) {
		return nil, errReservedName
	}
	switch question.Type {
	case dnsmessage.TypeA, dnsmessage.TypeAAAA:
	default:
		return exchange(ctx, query)
	}
	if question.Type == dnsmessage.TypeAAAA {
		if address, err := firstAddress(ctx, exchange, normalizeName(question.Name.String()), dnsmessage.TypeA); err == nil && address.IsValid() {
			empty := dnsmessage.Message{
				Header: dnsmessage.Header{ID: request.ID, Response: true, RecursionDesired: request.RecursionDesired,
					RecursionAvailable: true},
				Questions: request.Questions,
			}
			return empty.Pack()
		}
	}
	raw, err := exchange(ctx, query)
	if err != nil {
		return nil, err
	}
	var answer dnsmessage.Message
	if err := answer.Unpack(raw); err != nil {
		return nil, errBadAnswer
	}
	kept, found := answer.Answers[:0], false
	for _, record := range answer.Answers {
		if record.Header.Type == dnsmessage.TypeA || record.Header.Type == dnsmessage.TypeAAAA {
			if record.Header.Type != question.Type || found {
				continue
			}
			found = true
		}
		kept = append(kept, record)
	}
	answer.Answers, answer.Authorities, answer.Additionals = kept, nil, nil
	return answer.Pack()
}
