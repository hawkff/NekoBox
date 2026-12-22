package libcore

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"io"
	"net"
	"strings"
	"sync"
	"time"

	"github.com/ameshkov/dnscrypt/v2"
	"github.com/ameshkov/dnscrypt/v2/xsecretbox"
	"github.com/ameshkov/dnsstamps"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/buf"
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"golang.org/x/crypto/nacl/box"

	mDNS "github.com/miekg/dns"
)

const (
	dnsTypeDNSCrypt    = "dnscrypt"
	dnsCryptTimeout    = 5 * time.Second
	dnsCryptNonceHalf  = 12
	dnsCryptMaxPayload = mDNS.MaxMsgSize
)

var errDNSCryptResponse = errors.New("invalid DNSCrypt response")

type dnsCryptServerOptions struct {
	option.RawLocalDNSServerOptions
	Stamp string `json:"stamp"`
}

func registerDNSCryptTransport(registry *dns.TransportRegistry) {
	dns.RegisterTransport[dnsCryptServerOptions](registry, dnsTypeDNSCrypt, newDNSCryptTransport)
}

// The library's Client dials with net.Dial, which skips Android socket protection
// and interface binding. Use its certificate and message types over the registered dialer.
type dnsCryptTransport struct {
	dns.TransportAdapter
	dialer   N.Dialer
	server   M.Socksaddr
	provider string
	signer   ed25519.PublicKey

	access  sync.Mutex
	session *dnsCryptSession
	fetch   *dnsCryptFetch
	active  map[context.Context]context.CancelFunc
}

type dnsCryptFetch struct {
	ready   chan struct{}
	session *dnsCryptSession
	err     error
	// The query that ran the fetch gave up, which says nothing about the server.
	abandoned bool
}

type dnsCryptSession struct {
	cert      dnscrypt.Cert
	publicKey [32]byte
	sharedKey [32]byte
}

func newDNSCryptTransport(ctx context.Context, _ log.ContextLogger, tag string, options dnsCryptServerOptions) (adapter.DNSTransport, error) {
	stamp, err := dnsstamps.NewServerStampFromString(options.Stamp)
	if err != nil || stamp.Proto != dnsstamps.StampProtoTypeDNSCrypt || len(stamp.ServerPk) != ed25519.PublicKeySize || stamp.ProviderName == "" {
		return nil, E.New("invalid DNSCrypt stamp")
	}
	server := M.ParseSocksaddr(stamp.ServerAddrStr)
	if !server.IsIP() || server.Port == 0 {
		return nil, E.New("DNSCrypt stamp needs an IP address")
	}
	remote := option.RemoteDNSServerOptions{
		RawLocalDNSServerOptions: options.RawLocalDNSServerOptions,
		DNSServerAddressOptions:  option.DNSServerAddressOptions{Server: server.AddrString(), ServerPort: server.Port},
	}
	transportDialer, err := dns.NewRemoteDialer(ctx, remote)
	if err != nil {
		return nil, err
	}
	return newDNSCryptRaw(dns.NewTransportAdapterWithRemoteOptions(dnsTypeDNSCrypt, tag, remote), transportDialer, server, stamp), nil
}

func newDNSCryptRaw(adapter dns.TransportAdapter, dialer N.Dialer, server M.Socksaddr, stamp dnsstamps.ServerStamp) *dnsCryptTransport {
	return &dnsCryptTransport{
		TransportAdapter: adapter,
		dialer:           dialer,
		server:           server,
		provider:         mDNS.Fqdn(stamp.ProviderName),
		signer:           ed25519.PublicKey(bytes.Clone(stamp.ServerPk)),
	}
}

func (t *dnsCryptTransport) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage != adapter.StartStateStart {
		return nil
	}
	scope.Add(func() error { t.Reset(); return nil })
	return dialer.InitializeDetour(t.dialer)
}

// Each exchange uses its own socket. Fetch a fresh certificate after a network change.
func (t *dnsCryptTransport) Reset() {
	t.access.Lock()
	t.fetch = nil
	t.session = nil
	active := t.active
	t.active = nil
	t.access.Unlock()
	for _, cancel := range active {
		cancel()
	}
}

func (t *dnsCryptTransport) ExchangeAsync(ctx context.Context, message *mDNS.Msg, callback func(*mDNS.Msg, error)) {
	go func() { callback(t.Exchange(ctx, message)) }()
}

func (t *dnsCryptTransport) Exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
	ctx, cancel := context.WithCancel(ctx)
	t.access.Lock()
	if t.active == nil {
		t.active = make(map[context.Context]context.CancelFunc)
	}
	t.active[ctx] = cancel
	t.access.Unlock()
	defer func() {
		cancel()
		t.access.Lock()
		delete(t.active, ctx)
		t.access.Unlock()
	}()
	session, err := t.currentSession(ctx)
	if err != nil {
		return nil, err
	}
	response, err := t.exchange(ctx, session, message, N.NetworkUDP)
	// The resolver truncates UDP answers longer than the padded query.
	if err == nil && response.Truncated {
		response, err = t.exchange(ctx, session, message, N.NetworkTCP)
	}
	if errors.Is(err, errDNSCryptResponse) {
		// A rotated certificate also fails to decrypt. Fetch it again for the next query.
		t.access.Lock()
		if t.session == session {
			t.session = nil
		}
		t.access.Unlock()
	}
	return response, err
}

// Share a certificate fetch without holding up network changes or canceled queries.
func (t *dnsCryptTransport) currentSession(ctx context.Context) (*dnsCryptSession, error) {
	t.access.Lock()
	for {
		if session := t.session; session != nil && session.cert.VerifyDate() {
			t.access.Unlock()
			return session, nil
		}
		pending := t.fetch
		if pending == nil {
			break
		}
		t.access.Unlock()
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-pending.ready:
			if !pending.abandoned {
				return pending.session, pending.err
			}
		}
		t.access.Lock()
	}
	pending := &dnsCryptFetch{ready: make(chan struct{})}
	t.fetch = pending
	t.access.Unlock()
	pending.session, pending.err = t.openSession(ctx)
	pending.abandoned = pending.err != nil && ctx.Err() != nil
	t.access.Lock()
	if t.fetch == pending {
		t.session = pending.session
		t.fetch = nil
	} else {
		pending.session, pending.err = nil, net.ErrClosed
	}
	close(pending.ready)
	t.access.Unlock()
	return pending.session, pending.err
}

func (t *dnsCryptTransport) openSession(ctx context.Context) (*dnsCryptSession, error) {
	ctx, cancel := context.WithTimeout(ctx, dnsCryptTimeout)
	defer cancel()
	cert, err := t.fetchCert(ctx)
	if err != nil {
		return nil, err
	}
	publicKey, secretKey, err := box.GenerateKey(rand.Reader)
	if err != nil {
		return nil, err
	}
	session := &dnsCryptSession{cert: *cert, publicKey: *publicKey}
	switch cert.EsVersion {
	case dnscrypt.XChacha20Poly1305:
		session.sharedKey, err = xsecretbox.SharedKey(*secretKey, cert.ResolverPk)
		if err != nil {
			return nil, err
		}
	case dnscrypt.XSalsa20Poly1305:
		box.Precompute(&session.sharedKey, &cert.ResolverPk, secretKey)
	default:
		return nil, dnscrypt.ErrEsVersion
	}
	return session, nil
}

// The certificate travels as a plain TXT answer. Only its signature by the stamp's provider key makes it trusted.
func (t *dnsCryptTransport) fetchCert(ctx context.Context) (*dnscrypt.Cert, error) {
	query := new(mDNS.Msg).SetQuestion(t.provider, mDNS.TypeTXT)
	packed, err := query.Pack()
	if err != nil {
		return nil, err
	}
	var response *mDNS.Msg
	for _, network := range []string{N.NetworkUDP, N.NetworkTCP} {
		raw, err := t.roundTrip(ctx, network, packed)
		if err != nil {
			return nil, E.Cause(err, "fetch DNSCrypt certificate")
		}
		response = new(mDNS.Msg)
		if response.Unpack(raw) != nil || response.Id != query.Id || !response.Response || len(response.Question) != 1 ||
			!strings.EqualFold(response.Question[0].Name, t.provider) || response.Question[0].Qtype != mDNS.TypeTXT {
			return nil, dnscrypt.ErrFailedToFetchCert
		}
		if !response.Truncated {
			break
		}
	}
	if response.Rcode != mDNS.RcodeSuccess {
		return nil, dnscrypt.ErrFailedToFetchCert
	}
	return selectDNSCryptCert(response.Answer, t.provider, t.signer)
}

// Prefer the highest serial, then the newer construction, as the protocol requires.
func selectDNSCryptCert(answers []mDNS.RR, provider string, signer ed25519.PublicKey) (*dnscrypt.Cert, error) {
	var best *dnscrypt.Cert
	for _, answer := range answers {
		txt, ok := answer.(*mDNS.TXT)
		if !ok || !strings.EqualFold(txt.Hdr.Name, provider) {
			continue
		}
		data, ok := dnsTXTBytes(txt)
		if !ok {
			continue
		}
		cert := new(dnscrypt.Cert)
		if cert.Deserialize(data) != nil || !cert.VerifyDate() || !cert.VerifySignature(signer) {
			continue
		}
		if best == nil || cert.Serial > best.Serial || cert.Serial == best.Serial && cert.EsVersion > best.EsVersion {
			best = cert
		}
	}
	if best == nil {
		return nil, dnscrypt.ErrFailedToFetchCert
	}
	return best, nil
}

// Read the raw character strings. The TXT presentation form escapes binary bytes.
func dnsTXTBytes(txt *mDNS.TXT) ([]byte, bool) {
	var raw mDNS.RFC3597
	if raw.ToRFC3597(txt) != nil {
		return nil, false
	}
	rdata, err := hex.DecodeString(raw.Rdata)
	if err != nil {
		return nil, false
	}
	var data []byte
	for len(rdata) > 0 {
		size := int(rdata[0])
		if 1+size > len(rdata) {
			return nil, false
		}
		data = append(data, rdata[1:1+size]...)
		rdata = rdata[1+size:]
	}
	return data, true
}

func (t *dnsCryptTransport) exchange(ctx context.Context, session *dnsCryptSession, message *mDNS.Msg, network string) (*mDNS.Msg, error) {
	// Packing writes into the message, which the router may share with other transports.
	packed, err := message.Copy().Pack()
	if err != nil {
		return nil, err
	}
	query := dnscrypt.EncryptedQuery{EsVersion: session.cert.EsVersion, ClientMagic: session.cert.ClientMagic, ClientPk: session.publicKey}
	encrypted, err := query.Encrypt(packed, session.sharedKey)
	if err != nil {
		return nil, err
	}
	raw, err := t.roundTrip(ctx, network, encrypted)
	if err != nil {
		return nil, err
	}
	reply := dnscrypt.EncryptedResponse{EsVersion: session.cert.EsVersion}
	plain, err := reply.Decrypt(raw, session.sharedKey)
	// The library does not tie the response to its query. The resolver must echo the client's nonce half.
	if err != nil || !bytes.Equal(reply.Nonce[:dnsCryptNonceHalf], query.Nonce[:dnsCryptNonceHalf]) {
		return nil, errDNSCryptResponse
	}
	response := new(mDNS.Msg)
	if response.Unpack(plain) != nil || response.Id != message.Id || !response.Response {
		return nil, errDNSCryptResponse
	}
	return response, nil
}

func (t *dnsCryptTransport) roundTrip(ctx context.Context, network string, payload []byte) ([]byte, error) {
	if len(payload) > dnsCryptMaxPayload {
		return nil, dnscrypt.ErrQueryTooLarge
	}
	conn, err := t.dialer.DialContext(ctx, network, t.server)
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	stop := context.AfterFunc(ctx, func() { conn.Close() })
	defer stop()
	deadline := time.Now().Add(dnsCryptTimeout)
	if limit, ok := ctx.Deadline(); ok && limit.Before(deadline) {
		deadline = limit
	}
	if err = conn.SetDeadline(deadline); err != nil {
		return nil, err
	}
	if network == N.NetworkTCP {
		return dnsCryptTCPRoundTrip(conn, payload)
	}
	if _, err = conn.Write(payload); err != nil {
		return nil, err
	}
	buffer := buf.Get(dnsCryptMaxPayload)
	defer buf.Put(buffer)
	n, err := conn.Read(buffer)
	if err != nil {
		return nil, err
	}
	return bytes.Clone(buffer[:n]), nil
}

func dnsCryptTCPRoundTrip(conn net.Conn, payload []byte) ([]byte, error) {
	frame := binary.BigEndian.AppendUint16(make([]byte, 0, 2+len(payload)), uint16(len(payload)))
	if _, err := conn.Write(append(frame, payload...)); err != nil {
		return nil, err
	}
	var size [2]byte
	if _, err := io.ReadFull(conn, size[:]); err != nil {
		return nil, err
	}
	buffer := make([]byte, binary.BigEndian.Uint16(size[:]))
	if _, err := io.ReadFull(conn, buffer); err != nil {
		return nil, err
	}
	return buffer, nil
}

var _ adapter.DNSTransport = (*dnsCryptTransport)(nil)
