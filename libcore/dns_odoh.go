package libcore

import (
	"bytes"
	"context"
	"errors"
	"io"
	"mime"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/cloudflare/odoh-go"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/common/tls"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing-box/dns/transport"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common"
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"

	mDNS "github.com/miekg/dns"
	"golang.org/x/net/http2"
)

const (
	dnsTypeODoH        = "odoh"
	odohMessageType    = "application/oblivious-dns-message"
	odohConfigPath     = "/.well-known/odohconfigs"
	odohConfigLifetime = 6 * time.Hour
	odohMaxBody        = 64 << 10
	odohPaddingBlock   = 128
)

var (
	errODoHMessage = errors.New("invalid ODoH message")
	errODoHKey     = errors.New("ODoH target rejected its key")
)

// The relay is the dialed server. The target is reached through it, except to fetch its public key.
type odohServerOptions struct {
	option.RemoteTLSDNSServerOptions
	Path   string            `json:"path,omitempty"`
	Target odohTargetOptions `json:"target"`
}

type odohTargetOptions struct {
	option.DNSServerAddressOptions
	option.OutboundTLSOptionsContainer
	Path string `json:"path,omitempty"`
}

func registerODoHTransport(registry *dns.TransportRegistry) {
	dns.RegisterTransport[odohServerOptions](registry, dnsTypeODoH, newODoHTransport)
}

type odohTransport struct {
	dns.TransportAdapter
	dialer        N.Dialer
	relayDialer   N.Dialer
	relayAddress  M.Socksaddr
	targetDialer  N.Dialer
	targetAddress M.Socksaddr
	queryURL      string
	configURL     string

	access sync.Mutex
	relay  *transport.HTTPSTransportWrapper
	target *transport.HTTPSTransportWrapper

	configAccess  sync.Mutex
	config        *odoh.ObliviousDoHConfigContents
	configExpires time.Time
	fetch         *odohKeyFetch
}

type odohKeyFetch struct {
	ready chan struct{}
	key   odoh.ObliviousDoHConfigContents
	err   error
	// The query that ran the fetch gave up, which says nothing about the target.
	abandoned bool
}

func newODoHTransport(ctx context.Context, logger log.ContextLogger, tag string, options odohServerOptions) (adapter.DNSTransport, error) {
	relayAddress := odohAddress(options.DNSServerAddressOptions)
	targetAddress := odohAddress(options.Target.DNSServerAddressOptions)
	if !relayAddress.IsIP() || !targetAddress.IsIP() {
		return nil, E.New("ODoH needs IP addresses for the relay and the target")
	}
	relayTLS := common.PtrValueOrDefault(options.TLS)
	targetTLS := common.PtrValueOrDefault(options.Target.TLS)
	relayTLS.Enabled, targetTLS.Enabled = true, true
	relayName, targetName := relayTLS.ServerName, targetTLS.ServerName
	if relayName == "" || targetName == "" {
		return nil, E.New("ODoH needs server names for the relay and the target")
	}
	// A relay that is also the target sees both the device address and the names.
	if strings.EqualFold(strings.TrimSuffix(relayName, "."), strings.TrimSuffix(targetName, ".")) || relayAddress == targetAddress {
		return nil, E.New("ODoH relay and target must differ")
	}
	transportDialer, err := dns.NewRemoteDialer(ctx, options.RemoteDNSServerOptions)
	if err != nil {
		return nil, err
	}
	clientTLS := func(options option.OutboundTLSOptions) (tls.Config, error) {
		config, err := tls.NewClientWithOptions(tls.ClientOptions{Context: ctx, Logger: logger, ServerAddress: options.ServerName, Options: options, DirectResolver: true})
		if err != nil {
			return nil, err
		}
		if len(config.NextProtos()) == 0 {
			config.SetNextProtos([]string{http2.NextProtoTLS, "http/1.1"})
		}
		return config, nil
	}
	relayConfig, err := clientTLS(relayTLS)
	if err != nil {
		return nil, err
	}
	targetConfig, err := clientTLS(targetTLS)
	if err != nil {
		return nil, err
	}
	relayPath, targetPath := options.Path, options.Target.Path
	if relayPath == "" {
		relayPath = "/"
	}
	if targetPath == "" {
		targetPath = "/dns-query"
	}
	path, err := url.PathUnescape(relayPath)
	if err != nil {
		return nil, E.New("invalid ODoH relay path")
	}
	query := url.URL{Scheme: "https", Host: odohHost(relayName, relayAddress.Port), Path: path, RawPath: relayPath,
		RawQuery: url.Values{"targethost": {targetName}, "targetpath": {targetPath}}.Encode()}
	config := url.URL{Scheme: "https", Host: odohHost(targetName, targetAddress.Port), Path: odohConfigPath}
	t := &odohTransport{
		TransportAdapter: dns.NewTransportAdapterWithRemoteOptions(dnsTypeODoH, tag, options.RemoteDNSServerOptions),
		dialer:           transportDialer,
		relayDialer:      tls.NewDialer(transportDialer, relayConfig),
		relayAddress:     relayAddress,
		targetDialer:     tls.NewDialer(transportDialer, targetConfig),
		targetAddress:    targetAddress,
		queryURL:         query.String(),
		configURL:        config.String(),
	}
	t.relay, t.target = t.newClients()
	return t, nil
}

func odohAddress(options option.DNSServerAddressOptions) M.Socksaddr {
	address := options.Build()
	if address.Port == 0 {
		address.Port = 443
	}
	return address
}

func odohHost(name string, port uint16) string {
	if port == 443 {
		return name
	}
	return name + ":" + strconv.Itoa(int(port))
}

func (t *odohTransport) newClients() (relay, target *transport.HTTPSTransportWrapper) {
	return transport.NewHTTPSTransportWrapper(t.relayDialer, t.relayAddress, new(atomic.Bool)),
		transport.NewHTTPSTransportWrapper(t.targetDialer, t.targetAddress, new(atomic.Bool))
}

func (t *odohTransport) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage != adapter.StartStateStart {
		return nil
	}
	scope.Add(func() error {
		t.access.Lock()
		defer t.access.Unlock()
		t.relay.Close()
		t.target.Close()
		return nil
	})
	return dialer.InitializeDetour(t.dialer)
}

func (t *odohTransport) Reset() {
	relay, target := t.newClients()
	t.access.Lock()
	oldRelay, oldTarget := t.relay, t.target
	t.relay, t.target = relay, target
	t.access.Unlock()
	oldRelay.Close()
	oldTarget.Close()
}

func (t *odohTransport) clients() (relay, target *transport.HTTPSTransportWrapper) {
	t.access.Lock()
	defer t.access.Unlock()
	return t.relay, t.target
}

func (t *odohTransport) ExchangeAsync(ctx context.Context, message *mDNS.Msg, callback func(*mDNS.Msg, error)) {
	go func() { callback(t.Exchange(ctx, message)) }()
}

func (t *odohTransport) Exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
	key, err := t.targetKey(ctx)
	if err != nil {
		return nil, err
	}
	query := message.Copy()
	query.Id = 0
	packed, err := query.Pack()
	if err != nil {
		return nil, err
	}
	var sealed odoh.ObliviousDNSMessage
	var opener odoh.QueryContext
	err = odohSafely(func() (err error) {
		padding := (odohPaddingBlock - len(packed)%odohPaddingBlock) % odohPaddingBlock
		sealed, opener, err = key.EncryptQuery(odoh.CreateObliviousDNSQuery(packed, uint16(padding)))
		return err
	})
	if err != nil {
		return nil, err
	}
	body, err := t.post(ctx, sealed.Marshal())
	if err != nil {
		if errors.Is(err, errODoHKey) {
			t.dropKey(key)
		}
		return nil, err
	}
	var plain []byte
	err = odohSafely(func() error {
		answer, err := odoh.UnmarshalDNSMessage(body)
		if err == nil {
			plain, err = opener.OpenAnswer(answer)
		}
		return err
	})
	if err != nil {
		return nil, errODoHMessage
	}
	response := new(mDNS.Msg)
	if response.Unpack(plain) != nil || !response.Response {
		return nil, errODoHMessage
	}
	response.Id = message.Id
	return response, nil
}

func (t *odohTransport) post(ctx context.Context, sealed []byte) ([]byte, error) {
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, t.queryURL, bytes.NewReader(sealed))
	if err != nil {
		return nil, err
	}
	request.Header.Set("Content-Type", odohMessageType)
	request.Header.Set("Accept", odohMessageType)
	request.Header.Set("Cache-Control", "no-cache, no-store")
	relay, _ := t.clients()
	response, err := relay.RoundTrip(request)
	if err != nil {
		return nil, err
	}
	defer response.Body.Close()
	switch {
	// RFC 9230: the target answers 401 when it cannot decrypt with its current key.
	case response.StatusCode == http.StatusUnauthorized:
		return nil, errODoHKey
	case response.StatusCode != http.StatusOK:
		return nil, E.New("unexpected status: ", response.Status)
	}
	if kind, _, err := mime.ParseMediaType(response.Header.Get("Content-Type")); err != nil || kind != odohMessageType {
		return nil, errODoHMessage
	}
	return readODoHBody(response.Body)
}

func readODoHBody(body io.Reader) ([]byte, error) {
	data, err := io.ReadAll(io.LimitReader(body, odohMaxBody+1))
	if err != nil {
		return nil, err
	}
	if len(data) > odohMaxBody {
		return nil, errODoHMessage
	}
	return data, nil
}

func (t *odohTransport) targetKey(ctx context.Context) (odoh.ObliviousDoHConfigContents, error) {
	t.configAccess.Lock()
	for {
		if key := t.config; key != nil && time.Now().Before(t.configExpires) {
			t.configAccess.Unlock()
			return *key, nil
		}
		pending := t.fetch
		if pending == nil {
			break
		}
		t.configAccess.Unlock()
		select {
		case <-ctx.Done():
			return odoh.ObliviousDoHConfigContents{}, ctx.Err()
		case <-pending.ready:
			if !pending.abandoned {
				return pending.key, pending.err
			}
		}
		t.configAccess.Lock()
	}
	pending := &odohKeyFetch{ready: make(chan struct{})}
	t.fetch = pending
	t.config = nil
	t.configAccess.Unlock()

	pending.key, pending.err = t.fetchKey(ctx)
	pending.abandoned = pending.err != nil && ctx.Err() != nil
	t.configAccess.Lock()
	if pending.err == nil {
		t.config, t.configExpires = &pending.key, time.Now().Add(odohConfigLifetime)
	}
	t.fetch = nil
	close(pending.ready)
	t.configAccess.Unlock()
	return pending.key, pending.err
}

// The target sees the device address here, never a query.
func (t *odohTransport) fetchKey(ctx context.Context) (odoh.ObliviousDoHConfigContents, error) {
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, t.configURL, nil)
	if err != nil {
		return odoh.ObliviousDoHConfigContents{}, err
	}
	_, target := t.clients()
	response, err := target.RoundTrip(request)
	if err != nil {
		return odoh.ObliviousDoHConfigContents{}, E.Cause(err, "fetch ODoH target key")
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return odoh.ObliviousDoHConfigContents{}, E.New("fetch ODoH target key: unexpected status: ", response.Status)
	}
	data, err := readODoHBody(response.Body)
	if err != nil {
		return odoh.ObliviousDoHConfigContents{}, err
	}
	return parseODoHConfigs(data)
}

// Take the first X25519 configuration. The HPKE library's NIST curves use generic, variable-time arithmetic.
func parseODoHConfigs(data []byte) (key odoh.ObliviousDoHConfigContents, err error) {
	if len(data) < 2 || int(data[0])<<8|int(data[1]) != len(data)-2 {
		return key, errODoHMessage
	}
	var configs odoh.ObliviousDoHConfigs
	if odohSafely(func() (err error) {
		configs, err = odoh.UnmarshalObliviousDoHConfigs(data)
		return err
	}) != nil {
		return key, errODoHMessage
	}
	for _, config := range configs.Configs {
		if _, err := config.Contents.CipherSuite(); err == nil && config.Contents.KemID == odoh.ODOH_DEFAULT_KEMID {
			return config.Contents, nil
		}
	}
	return key, E.New("no supported ODoH target key")
}

func (t *odohTransport) dropKey(key odoh.ObliviousDoHConfigContents) {
	t.configAccess.Lock()
	defer t.configAccess.Unlock()
	if t.config != nil && bytes.Equal(t.config.PublicKeyBytes, key.PublicKeyBytes) {
		t.config = nil
	}
}

// The codec slices peer-controlled lengths without checking them all.
func odohSafely(work func() error) (err error) {
	defer func() {
		if recover() != nil {
			err = errODoHMessage
		}
	}()
	return work()
}

var _ adapter.DNSTransport = (*odohTransport)(nil)
