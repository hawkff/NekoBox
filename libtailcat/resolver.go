package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/netip"
	"sync"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"tailscale.com/net/dnscache"
)

const (
	dnsTimeout       = 10 * time.Second
	udpAnswerTimeout = 3 * time.Second
	maxDNSMessage    = 65535
)

var (
	errReservedName = errors.New("names under .tailcat are never resolved")
	errBadAnswer    = errors.New("unexpected DNS answer")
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
		defer context.AfterFunc(ctx, func() { conn.Close() })()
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
// The answer must echo the question (name, type, class IN) and the record must belong to the name or to a name
// its CNAME records lead to; anything else is not an answer to this question.
func firstAddress(ctx context.Context, exchange dnsExchange, name string, qtype dnsmessage.Type) (netip.Addr, error) {
	name = normalizeName(name)
	if reservedName(name) {
		return netip.Addr{}, errReservedName
	}
	query, id, err := newQuery(name, qtype)
	if err != nil {
		return netip.Addr{}, err
	}
	raw, err := exchange(ctx, query)
	if err != nil {
		return netip.Addr{}, err
	}
	var answer dnsmessage.Message
	if err := answer.Unpack(raw); err != nil || answer.ID != id || !answer.Response || len(answer.Questions) != 1 {
		return netip.Addr{}, errBadAnswer
	}
	if question := answer.Questions[0]; normalizeName(question.Name.String()) != name || question.Type != qtype || question.Class != dnsmessage.ClassINET {
		return netip.Addr{}, errBadAnswer
	}
	if answer.RCode != dnsmessage.RCodeSuccess {
		return netip.Addr{}, errors.New("DNS answer: " + answer.RCode.String())
	}
	// The IN-class aliases, indexed once (the first per owner), are walked from the question's name with a visited
	// set: linear in the answer's size, and a loop ends.
	aliases := map[string]string{}
	for _, record := range answer.Answers {
		if cname, ok := record.Body.(*dnsmessage.CNAMEResource); ok && record.Header.Class == dnsmessage.ClassINET {
			if owner := normalizeName(record.Header.Name.String()); aliases[owner] == "" {
				aliases[owner] = normalizeName(cname.CNAME.String())
			}
		}
	}
	chain := map[string]bool{name: true}
	for at := name; aliases[at] != "" && !chain[aliases[at]]; at = aliases[at] {
		chain[aliases[at]] = true
	}
	for _, record := range answer.Answers {
		if record.Header.Class != dnsmessage.ClassINET || !chain[normalizeName(record.Header.Name.String())] {
			continue
		}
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

// exitLookup resolves name with the exit node's DNS server: its first IPv4 address, else its first IPv6 one,
// within the DNS share of ctx (dnsBudget) so the dial keeps the rest.
func exitLookup(ctx context.Context, exchange dnsExchange, name string) (netip.Addr, error) {
	budget, cancel := context.WithTimeout(ctx, dnsBudget(ctx))
	defer cancel()
	lookup := lookupFamilies(budget, exchange, name)
	if v4, err := lookup.get(budget, familyV4); err == nil && v4.IsValid() {
		return v4, nil
	}
	v6, err := lookup.get(budget, familyV6)
	if err == nil && !v6.IsValid() {
		err = errors.New("no addresses")
	}
	return v6, err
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

var answerBuffers = sync.Pool{New: func() any { return new([maxDNSMessage]byte) }}

func udpExchange(ctx context.Context, t tunnel, destination netip.AddrPort, query []byte) ([]byte, error) {
	conn, err := t.DialUDP(ctx, destination)
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	defer context.AfterFunc(ctx, func() { conn.Close() })()
	conn.SetDeadline(exchangeDeadline(ctx, udpAnswerTimeout))
	if _, err := conn.Write(query); err != nil {
		return nil, err
	}
	answer := answerBuffers.Get().(*[maxDNSMessage]byte)
	defer answerBuffers.Put(answer)
	n, err := conn.Read(answer[:])
	return bytes.Clone(answer[:n]), err
}

const (
	familyV4 = 0
	familyV6 = 1
)

// familyLookup is one name's A and AAAA queries, asked at once. Until a family answers it is pending, which is
// not the same as having no address: a caller can use the family that answered and still wait for the other.
type familyLookup struct{ families [2]familyAnswer }

type familyAnswer struct {
	done    chan struct{} // closed once address and err are set
	address netip.Addr
	err     error
}

// lookupFamilies starts both queries for name through exchange; they end when ctx does.
func lookupFamilies(ctx context.Context, exchange dnsExchange, name string) *familyLookup {
	lookup := &familyLookup{}
	for family, qtype := range [2]dnsmessage.Type{dnsmessage.TypeA, dnsmessage.TypeAAAA} {
		answer := &lookup.families[family]
		answer.done = make(chan struct{})
		go func() {
			answer.address, answer.err = firstAddress(ctx, exchange, name, qtype)
			close(answer.done)
		}()
	}
	return lookup
}

// get waits for family's answer until ctx ends; a family still pending then is an error, not "no address". An
// answer that has arrived wins even when ctx has ended too.
func (l *familyLookup) get(ctx context.Context, family int) (netip.Addr, error) {
	answer := &l.families[family]
	select {
	case <-answer.done:
		return answer.address, answer.err
	default:
	}
	select {
	case <-answer.done:
		return answer.address, answer.err
	case <-ctx.Done():
		return netip.Addr{}, ctx.Err()
	}
}

// knownEmpty reports whether family has answered and has no address.
func (l *familyLookup) knownEmpty(family int) bool {
	answer := &l.families[family]
	select {
	case <-answer.done:
		return !answer.address.IsValid()
	default:
		return false
	}
}

// lookupBoth resolves name once for both families through exchange: its first A record and its first AAAA
// record, each zero when there is none or when it has not answered by the end of ctx. It fails only when
// neither family has an address.
func lookupBoth(ctx context.Context, exchange dnsExchange, name string) (v4, v6 netip.Addr, err error) {
	lookup := lookupFamilies(ctx, exchange, name)
	v4, err4 := lookup.get(ctx, familyV4)
	v6, err6 := lookup.get(ctx, familyV6)
	if !v4.IsValid() && !v6.IsValid() {
		if err = errors.Join(err4, err6); err == nil {
			err = errors.New("no addresses")
		}
	}
	return v4, v6, err
}

var errLibraryLookup = errors.New("the sidecar resolves names itself")

// installResolvers takes name resolution away from Go's resolver and returns the sidecar's own: a query to the
// core's DNS endpoint on dnsSocket, which never asks the system resolver and never enters the VPN. Go's
// resolver sorts two or more addresses by RFC 6724 (net/addrselect.go), opening a plain UDP socket per
// candidate that no protect hook sees, and reads the hosts file before any DNS server. So the sidecar dials
// numbers only: it resolves the relay list host itself (installHTTP) and fills in the addresses of relays named
// only by host before the library sees them (fillRelayAddresses). net.DefaultResolver and dnscache's resolver
// then refuse every DNS question, so a path that still asked them fails instead of falling through; dnscache's
// bootstrap fallback over Tailscale's relays (net/dnsfallback), installed only by Tailscale's control client
// that tailcat never creates, is cleared too.
func installResolvers(dnsSocket string, ev *events) dnsExchange {
	refusing := &net.Resolver{PreferGo: true, Dial: func(context.Context, string, string) (net.Conn, error) {
		ev.fail("lookup_refused")
		return nil, errLibraryLookup
	}}
	net.DefaultResolver.PreferGo = true
	net.DefaultResolver.Dial = refusing.Dial
	dnscache.Get().Forward = refusing
	dnscache.Get().LookupIPFallback = nil
	return streamExchange(func(ctx context.Context) (net.Conn, error) {
		conn, err := dialOwnSocket(ctx, dnsSocket)
		if err != nil {
			ev.fail("dns_unavailable")
		}
		return conn, err
	})
}
