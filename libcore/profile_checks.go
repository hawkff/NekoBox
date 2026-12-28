package libcore

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
)

const (
	profileDownloadBytes = 4 << 20
	profileUploadBytes   = 1 << 20
	profileAnswerLimit   = 16 << 10
	profileSpeedURL      = "https://speed.cloudflare.com"
	profileTraceURL      = "https://www.cloudflare.com/cdn-cgi/trace"
	profileGoogleURL     = "https://www.gstatic.com/generate_204"
	profileGithubURL     = "https://api.github.com/"
	profileOpenaiURL     = "https://api.openai.com/v1/models"
)

// ProfileCheck can be canceled from another JNI call without closing the probe's box under it.
type ProfileCheck struct {
	ctx    context.Context
	cancel context.CancelFunc
}

func PrepareProfileCheck() *ProfileCheck {
	ctx, cancel := context.WithCancel(context.Background())
	return &ProfileCheck{ctx, cancel}
}

func (c *ProfileCheck) Cancel() { c.cancel() }

// Zero means no complete measurement or no usable HTTP response. No body or address crosses JNI.
type ProfileCheckResult struct {
	DownloadMbps, UploadMbps float64
	Region                   string
	Google, Github, Openai   int32
	RegionDenied             bool
}

func (c *ProfileCheck) Run(i *BoxInstance, tag string, speed bool) (result *ProfileCheckResult, err error) {
	unavailable := errors.New("profile check unavailable")
	defer deferPanicToError("ProfileCheck.Run", func(error) { err = unavailable })
	defer c.Cancel()
	if tag == "" || c.ctx.Err() != nil {
		return nil, unavailable
	}
	client, lifetime, release, err := outboundHTTPClient(i, tag)
	if err != nil {
		return nil, unavailable
	}
	defer release()
	outbound, ok := i.Box.Outbound().Outbound(tag)
	_, group := outbound.(adapter.OutboundGroup)
	if !ok || group || outbound.Type() == C.TypeDirect || outbound.Type() == C.TypeBlock {
		return nil, unavailable
	}
	defer context.AfterFunc(lifetime, c.Cancel)()
	transport := client.Transport.(*http.Transport)
	transport.DisableCompression = true
	transport.DisableKeepAlives = true
	transport.MaxResponseHeaderBytes = 32 << 10
	awaitTrustedRoots(c.ctx)
	client.Transport = profileTargetTransport(c.ctx, transport, speed)
	return runProfileCheck(c.ctx, client, speed), nil
}

// An IP-only outbound such as WireGuard would resolve names through the probe's direct DNS.
// Resolve synchronously before measuring, outside net/http's detached dial goroutines and upload trace.
func profileTargetTransport(ctx context.Context, outbound *http.Transport, speed bool) *http.Transport {
	links := []string{profileTraceURL, profileGoogleURL, profileGithubURL, profileOpenaiURL}
	if speed {
		links = []string{profileSpeedURL}
	}
	addresses := make(map[string]netip.Addr)
	for _, link := range links {
		target, err := url.Parse(link)
		if err != nil || ctx.Err() != nil {
			break
		}
		for _, resolver := range []struct {
			ip    string
			qtype uint16
		}{{"1.1.1.1", dns.TypeA}, {"2606:4700:4700::1111", dns.TypeAAAA}} {
			lookupCtx, cancel := context.WithTimeout(ctx, 4*time.Second)
			doh := profilePinnedTransport(lookupCtx, outbound, map[string]netip.Addr{"cloudflare-dns.com:443": netip.MustParseAddr(resolver.ip)})
			ip := profileLookup(lookupCtx, doh, target.Hostname(), resolver.qtype)
			cancel()
			doh.CloseIdleConnections()
			if ip.IsValid() {
				addresses[target.Hostname()+":443"] = ip
				break
			}
			if ctx.Err() != nil {
				break
			}
		}
	}
	return profilePinnedTransport(ctx, outbound, addresses)
}

// Keep the URL hostname for Host, SNI and certificate verification. Only literals reach the admitted tag dialer.
func profilePinnedTransport(ctx context.Context, outbound *http.Transport, addresses map[string]netip.Addr) *http.Transport {
	transport := outbound.Clone()
	transport.DialContext = func(dialCtx context.Context, network, address string) (net.Conn, error) {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		ip := addresses[address]
		if !ip.IsValid() {
			return nil, errors.New("profile check address unavailable")
		}
		dialCtx, cancel := context.WithCancel(dialCtx)
		defer cancel()
		defer context.AfterFunc(ctx, cancel)()
		return outbound.DialContext(dialCtx, network, netip.AddrPortFrom(ip, 443).String())
	}
	return transport
}

func profileLookup(ctx context.Context, resolver http.RoundTripper, host string, qtype uint16) netip.Addr {
	query := new(dns.Msg).SetQuestion(dns.Fqdn(host), qtype)
	query.Id = 0
	wire, err := query.Pack()
	if err != nil {
		return netip.Addr{}
	}
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, "https://cloudflare-dns.com/dns-query", bytes.NewReader(wire))
	if err != nil {
		return netip.Addr{}
	}
	request.Header.Set("Content-Type", "application/dns-message")
	request.Header.Set("Accept", "application/dns-message")
	response, err := resolver.RoundTrip(request)
	if err != nil {
		return netip.Addr{}
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK || response.Header.Get("Content-Type") != "application/dns-message" {
		return netip.Addr{}
	}
	body, err := readAllLimited(response.Body, profileAnswerLimit)
	var reply dns.Msg
	if err != nil || reply.Unpack(body) != nil || !reply.Response || reply.Truncated || reply.Rcode != dns.RcodeSuccess ||
		reply.Id != query.Id || len(reply.Question) != 1 || reply.Question[0] != query.Question[0] {
		return netip.Addr{}
	}
	return profileAnswerAddress(query.Question[0], reply.Answer)
}

func profileAnswerAddress(question dns.Question, answers []dns.RR) netip.Addr {
	byOwner := make(map[string][]dns.RR)
	for _, rr := range answers {
		if h := rr.Header(); h.Class == dns.ClassINET {
			name := dns.CanonicalName(h.Name)
			byOwner[name] = append(byOwner[name], rr)
		}
	}
	name := dns.CanonicalName(question.Name)
	for {
		records := byOwner[name]
		delete(byOwner, name) // A cycle ends like a missing answer, without another lookup.
		var alias string
		var address netip.Addr
		var hasAddress bool
		for _, rr := range records {
			var ip net.IP
			switch r := rr.(type) {
			case *dns.CNAME:
				target := dns.CanonicalName(r.Target)
				if r.Target == "" || alias != "" && alias != target {
					return netip.Addr{}
				}
				alias = target
				continue
			case *dns.A:
				ip = r.A.To4()
			case *dns.AAAA:
				ip = r.AAAA
			default:
				continue
			}
			hasAddress = true
			if address.IsValid() || rr.Header().Rrtype != question.Qtype {
				continue
			}
			if addr, ok := netip.AddrFromSlice(ip); ok && !addr.Is4In6() && addr.IsGlobalUnicast() && !addr.IsPrivate() {
				address = addr
			}
		}
		if alias == "" {
			return address
		}
		if hasAddress {
			return netip.Addr{}
		}
		name = alias
	}
}

func runProfileCheck(ctx context.Context, client *http.Client, speed bool) *ProfileCheckResult {
	defer client.CloseIdleConnections()
	client.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	if speed {
		return &ProfileCheckResult{
			DownloadMbps: profileTransfer(ctx, client, false),
			UploadMbps:   profileTransfer(ctx, client, true),
		}
	}
	client.Timeout = 8 * time.Second
	result := new(ProfileCheckResult)
	status, trace := profileResponse(ctx, client, profileTraceURL)
	if status == http.StatusOK {
		for line := range strings.Lines(string(trace)) {
			region, found := strings.CutPrefix(strings.TrimSpace(line), "loc=")
			if found && len(region) == 2 && region[0] >= 'A' && region[0] <= 'Z' && region[1] >= 'A' && region[1] <= 'Z' && region != "XX" {
				result.Region = region
			}
		}
	}
	result.Google, _ = profileResponse(ctx, client, profileGoogleURL)
	var body []byte
	result.Github, body = profileResponse(ctx, client, profileGithubURL)
	if result.Github == http.StatusOK {
		var root struct {
			CurrentUserURL string `json:"current_user_url"`
		}
		if json.Unmarshal(body, &root) != nil || root.CurrentUserURL != profileGithubURL+"user" {
			result.Github = 0
		}
	}
	result.Openai, body = profileResponse(ctx, client, profileOpenaiURL)
	if result.Openai == http.StatusForbidden {
		var reply struct {
			Error struct {
				Code string `json:"code"`
			} `json:"error"`
		}
		result.RegionDenied = json.Unmarshal(body, &reply) == nil && reply.Error.Code == "unsupported_country_region_territory"
	}
	return result
}

func profileResponse(ctx context.Context, client *http.Client, link string) (int32, []byte) {
	if ctx.Err() != nil {
		return 0, nil
	}
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, link, nil)
	if err != nil {
		return 0, nil
	}
	response, err := client.Do(request)
	if err != nil {
		return 0, nil
	}
	defer response.Body.Close()
	body, _ := readAllLimited(response.Body, profileAnswerLimit)
	return int32(response.StatusCode), body
}

// Cloudflare Speed Test's __down and __up. Measure the whole request including connection setup.
func profileTransfer(ctx context.Context, client *http.Client, upload bool) float64 {
	if ctx.Err() != nil {
		return 0
	}
	// Keep the same deadline through the write callback, even if response headers arrive first.
	ctx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	method, link := http.MethodGet, profileSpeedURL+"/__down?bytes="+strconv.Itoa(profileDownloadBytes)
	var body io.Reader
	var sent chan bool
	if upload {
		method, link = http.MethodPost, profileSpeedURL+"/__up"
		body = io.LimitReader(rand.Reader, profileUploadBytes)
		// A server can reply before the transport has finished sending the body.
		sent = make(chan bool, 1)
		ctx = httptrace.WithClientTrace(ctx, &httptrace.ClientTrace{WroteRequest: func(info httptrace.WroteRequestInfo) { sent <- info.Err == nil }})
	}
	request, err := http.NewRequestWithContext(ctx, method, link, body)
	if err != nil {
		return 0
	}
	request.Header.Set("Cache-Control", "no-store")
	if upload {
		request.ContentLength = profileUploadBytes
		request.Header.Set("Content-Type", "application/octet-stream")
	}
	start := time.Now()
	response, err := client.Do(request)
	if err != nil {
		return 0
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK || strings.HasPrefix(strings.ToLower(response.Header.Get("Content-Type")), "text/html") {
		return 0
	}
	bytes := profileDownloadBytes
	if upload {
		select {
		case ok := <-sent:
			if !ok {
				return 0
			}
		case <-ctx.Done():
			return 0
		}
		bytes = profileUploadBytes
	} else if n, err := copyLimited(io.Discard, response.Body, profileDownloadBytes); err != nil || n != profileDownloadBytes {
		return 0
	}
	elapsed := time.Since(start)
	if elapsed <= 0 || ctx.Err() != nil {
		return 0
	}
	return float64(bytes*8) / elapsed.Seconds() / 1e6
}
