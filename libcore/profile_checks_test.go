package libcore

import (
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/netip"
	"strings"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/miekg/dns"
)

type profileFixture func(*http.Request) (*http.Response, error)

func (f profileFixture) RoundTrip(req *http.Request) (*http.Response, error) { return f(req) }

func profileReply(status int, content string) *http.Response {
	return &http.Response{StatusCode: status, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(content))}
}

func TestProfileCheckRequiresAnExplicitProxy(t *testing.T) {
	instance := newLocationTestInstance(t)
	for _, tag := range []string{"", "missing", "direct"} {
		if result, err := PrepareProfileCheck().Run(instance, tag, false); err == nil || result != nil {
			t.Fatalf("accepted %q", tag)
		}
	}
}

func TestProfileCheckOnlyDialsResolverLiteralsWhenDNSFails(t *testing.T) {
	for _, speed := range []bool{false, true} {
		var v4, v6 atomic.Int32
		outbound := &http.Transport{DialContext: func(_ context.Context, _, address string) (net.Conn, error) {
			switch address {
			case "1.1.1.1:443":
				v4.Add(1)
			case "[2606:4700:4700::1111]:443":
				v6.Add(1)
			default:
				t.Errorf("unexpected outbound dial: %s", address)
			}
			return nil, errors.New("resolver unavailable")
		}}
		client := &http.Client{Transport: profileTargetTransport(t.Context(), outbound, speed)}
		got := runProfileCheck(t.Context(), client, speed)
		if *got != (ProfileCheckResult{}) || v4.Load() == 0 || v6.Load() == 0 {
			t.Fatalf("expected fail-closed checks after both bootstraps: %+v", got)
		}
	}
}

func TestProfileCheckUsesOnlyVerifiedQuestionAddresses(t *testing.T) {
	for _, test := range []struct {
		qtype   uint16
		answers []string
		want    string
	}{
		{dns.TypeA, []string{"target.example. 60 IN A 192.0.2.1"}, "192.0.2.1:443"},
		{dns.TypeAAAA, []string{"target.example. 60 IN AAAA 2001:db8::1"}, "[2001:db8::1]:443"},
		{dns.TypeA, []string{"target.example. 60 IN A 127.0.0.1"}, ""},
		{dns.TypeA, []string{"target.example. 60 IN AAAA 2001:db8::1"}, ""},
		{dns.TypeAAAA, []string{"target.example. 60 IN A 192.0.2.1"}, ""},
		{dns.TypeAAAA, []string{"target.example. 60 IN AAAA ::ffff:192.0.2.1"}, ""},
		{dns.TypeA, []string{"target.example. 60 CH A 192.0.2.1"}, ""},
		{dns.TypeA, []string{"target.example. 60 IN CNAME missing.example."}, ""},
		{dns.TypeA, []string{"other.example. 60 IN A 192.0.2.2"}, ""},
		{dns.TypeAAAA, []string{"other.example. 60 IN AAAA 2001:db8::2"}, ""},
		{dns.TypeA, []string{
			"other.example. 60 IN A 192.0.2.2",
			"final.example. 60 IN A 192.0.2.1",
			"alias.example. 60 IN CNAME final.example.",
			"TARGET.example. 60 IN CNAME Alias.example.",
		}, "192.0.2.1:443"},
		{dns.TypeAAAA, []string{
			"target.example. 60 IN CNAME alias.example.",
			"alias.example. 60 IN AAAA 2001:db8::1",
		}, "[2001:db8::1]:443"},
		{dns.TypeA, []string{
			"target.example. 60 CH CNAME alias.example.",
			"alias.example. 60 IN A 192.0.2.2",
		}, ""},
		{dns.TypeA, []string{
			"target.example. 60 IN CNAME alias.example.",
			"alias.example. 60 IN CNAME TARGET.example.",
			"other.example. 60 IN A 192.0.2.2",
		}, ""},
		{dns.TypeA, []string{
			"target.example. 60 IN CNAME alias.example.",
			"target.example. 60 IN CNAME other.example.",
			"alias.example. 60 IN A 192.0.2.2",
		}, ""},
		{dns.TypeA, []string{
			"target.example. 60 IN A 192.0.2.2",
			"target.example. 60 IN CNAME target.example.",
		}, ""},
	} {
		wrongQuestion := false
		resolver := profileFixture(func(req *http.Request) (*http.Response, error) {
			if req.Method != http.MethodPost || req.URL.String() != "https://cloudflare-dns.com/dns-query" || req.Header.Get("Content-Type") != "application/dns-message" {
				t.Fatal("unexpected DNS request")
			}
			defer req.Body.Close()
			packet, err := io.ReadAll(req.Body)
			var query dns.Msg
			if err != nil || query.Unpack(packet) != nil || len(query.Question) != 1 || query.Question[0].Name != "target.example." || query.Question[0].Qtype != test.qtype {
				t.Fatal("unexpected DNS question")
			}
			reply := new(dns.Msg).SetReply(&query)
			if wrongQuestion {
				reply.Question[0].Name = "other.example."
			}
			for _, answer := range test.answers {
				rr, err := dns.NewRR(answer)
				if err != nil {
					t.Fatal(err)
				}
				reply.Answer = append(reply.Answer, rr)
			}
			answer, err := reply.Pack()
			if err != nil {
				t.Fatal(err)
			}
			response := profileReply(200, string(answer))
			response.Header.Set("Content-Type", "application/dns-message")
			return response, nil
		})
		ip := profileLookup(t.Context(), resolver, "target.example", test.qtype)
		var dialed string
		outbound := &http.Transport{DialContext: func(_ context.Context, _, address string) (net.Conn, error) {
			dialed = address
			return nil, errors.New("offline fixture")
		}}
		pinned := profilePinnedTransport(t.Context(), outbound, map[string]netip.Addr{"target.example:443": ip})
		_, _ = pinned.DialContext(t.Context(), "tcp", "target.example:443")
		if dialed != test.want {
			t.Fatalf("%v dialed %q, want %q", test.answers, dialed, test.want)
		}
		wrongQuestion = true
		if profileLookup(t.Context(), resolver, "target.example", test.qtype).IsValid() {
			t.Fatal("accepted an answer for another name")
		}
	}
}

func TestProfileCheckCancellationEndsPendingResolverDial(t *testing.T) {
	check := PrepareProfileCheck()
	defer check.Cancel()
	var attempts atomic.Int32
	done := make(chan struct{})
	outbound := &http.Transport{DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
		if attempts.Add(1) == 1 {
			check.Cancel()
			<-ctx.Done()
			close(done)
		}
		return nil, context.Canceled
	}}
	profileTargetTransport(check.ctx, outbound, false)
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("resolver dial outlived the check")
	}
	if attempts.Load() != 1 {
		t.Fatal("retried a canceled check")
	}
}

func TestProfileCheckServices(t *testing.T) {
	client := &http.Client{Transport: profileFixture(func(req *http.Request) (*http.Response, error) {
		if req.Method != http.MethodGet || req.Header.Get("Authorization") != "" || req.Header.Get("Cookie") != "" {
			t.Fatal("unexpected credentials or method")
		}
		switch req.URL.String() {
		case "https://www.cloudflare.com/cdn-cgi/trace":
			return profileReply(200, "ip=192.0.2.1\nloc=JP\n"), nil
		case "https://www.gstatic.com/generate_204":
			return profileReply(204, ""), nil
		case "https://api.github.com/":
			return profileReply(200, `{"current_user_url":"https://api.github.com/user"}`), nil
		case "https://api.openai.com/v1/models":
			return profileReply(403, `{"error":{"code":"unsupported_country_region_territory"}}`), nil
		default:
			t.Fatalf("unexpected target %s", req.URL)
			return nil, nil
		}
	})}
	got := runProfileCheck(context.Background(), client, false)
	want := ProfileCheckResult{Region: "JP", Google: 204, Github: 200, Openai: 403, RegionDenied: true}
	if *got != want {
		t.Fatalf("unexpected result %+v", got)
	}
}

func TestProfileCheckDoesNotFollowRedirectsOrTrustUnexpectedBodies(t *testing.T) {
	client := &http.Client{Transport: profileFixture(func(req *http.Request) (*http.Response, error) {
		switch req.URL.String() {
		case profileTraceURL:
			return profileReply(200, "loc=US\n"+strings.Repeat("x", profileAnswerLimit)), nil
		case profileGoogleURL:
			response := profileReply(302, "")
			response.Header.Set("Location", "https://portal.invalid/login")
			return response, nil
		case profileGithubURL:
			return profileReply(200, "<html>Sign in</html>"), nil
		case profileOpenaiURL:
			return profileReply(403, "Forbidden"), nil
		default:
			t.Fatal("followed redirect")
			return nil, nil
		}
	})}
	if got := runProfileCheck(context.Background(), client, false); *got != (ProfileCheckResult{Google: 302, Openai: 403}) {
		t.Fatalf("unexpected result %+v", got)
	}
}

func TestProfileCheckSpeedRequiresCompleteTransfers(t *testing.T) {
	for _, complete := range []bool{true, false} {
		var downloads, uploads int
		client := &http.Client{Transport: profileFixture(func(req *http.Request) (*http.Response, error) {
			switch req.URL.String() {
			case "https://speed.cloudflare.com/__down?bytes=4194304":
				downloads++
				if !complete {
					return profileReply(200, "short"), nil
				}
				return profileReply(200, strings.Repeat("x", 4<<20)), nil
			case "https://speed.cloudflare.com/__up":
				uploads++
				if req.Method != http.MethodPost || req.ContentLength != 1<<20 {
					t.Fatal("unexpected upload budget")
				}
				defer req.Body.Close()
				if complete {
					if n, err := io.Copy(io.Discard, req.Body); err != nil || n != 1<<20 {
						t.Fatalf("upload: %d bytes, %v", n, err)
					}
					httptrace.ContextClientTrace(req.Context()).WroteRequest(httptrace.WroteRequestInfo{})
				} else {
					httptrace.ContextClientTrace(req.Context()).WroteRequest(httptrace.WroteRequestInfo{Err: io.ErrShortWrite})
				}
				return profileReply(200, ""), nil
			default:
				t.Fatalf("unexpected target %s", req.URL)
				return nil, nil
			}
		})}
		got := runProfileCheck(context.Background(), client, true)
		if downloads != 1 || uploads != 1 || (got.DownloadMbps > 0) != complete || (got.UploadMbps > 0) != complete {
			t.Fatalf("complete %t: %d downloads, %d uploads, %+v", complete, downloads, uploads, got)
		}
	}
}

func TestProfileCheckWaitsForUploadAfterEarlyResponse(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		for _, complete := range []bool{true, false} {
			client := &http.Client{Transport: profileFixture(func(req *http.Request) (*http.Response, error) {
				defer req.Body.Close()
				if complete {
					if n, err := io.Copy(io.Discard, req.Body); err != nil || n != profileUploadBytes {
						t.Fatal("incomplete upload")
					}
					trace := httptrace.ContextClientTrace(req.Context())
					time.AfterFunc(time.Millisecond, func() { trace.WroteRequest(httptrace.WroteRequestInfo{}) })
				}
				return profileReply(200, ""), nil
			})}
			start := time.Now()
			if got := profileTransfer(t.Context(), client, true); (got > 0) != complete {
				t.Fatalf("complete %t: got %f Mbps", complete, got)
			}
			if !complete && time.Since(start) != 20*time.Second {
				t.Fatal("missing write callback did not honor the transfer deadline")
			}
		}
	})
}

func TestProfileCheckCancellationStopsRemainingRequests(t *testing.T) {
	for _, speed := range []bool{true, false} {
		check := PrepareProfileCheck()
		requests := 0
		client := &http.Client{Transport: profileFixture(func(req *http.Request) (*http.Response, error) {
			requests++
			check.Cancel()
			if req.Context().Err() == nil {
				t.Fatal("request was not canceled")
			}
			return nil, errors.New("private network error")
		})}
		if got := runProfileCheck(check.ctx, client, speed); *got != (ProfileCheckResult{}) || requests != 1 {
			t.Fatalf("got %+v after %d requests", got, requests)
		}
	}
}
