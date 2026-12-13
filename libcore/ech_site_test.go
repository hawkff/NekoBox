package libcore

import (
	"fmt"
	"strings"
	"testing"

	"github.com/miekg/dns"
)

func siteEchMessage(t *testing.T, query *SiteEchResult, answers ...string) *dns.Msg {
	t.Helper()
	var request dns.Msg
	if query.Status != "query" || request.Unpack(query.Question) != nil || len(request.Question) != 1 {
		t.Fatalf("expected one question, got %q", query.Status)
	}
	msg := new(dns.Msg).SetReply(&request)
	for _, text := range answers {
		rr, err := dns.NewRR(text)
		if err != nil {
			t.Fatal(err)
		}
		msg.Answer = append(msg.Answer, rr)
	}
	msg.Compress = true
	return msg
}

func siteEchReply(t *testing.T, query *SiteEchResult, msg *dns.Msg) *SiteEchResult {
	t.Helper()
	packet, err := msg.Pack()
	if err != nil {
		t.Fatal(err)
	}
	return query.Answer(packet, int32(msg.Rcode))
}

func TestSiteEchQuestion(t *testing.T) {
	for _, bad := range []string{"", ".", "localhost", "a.local", "home.arpa", "a.internal", "a.onion", "name.ts.net", "a.invalid", "a.test", "a.lan",
		"10.0.0.1", "127.1", "[::1]", "a..com", "-a.com", "_service.example.com", "*.example.com", "a.com:443", "https://a.com", "u@a.com", "a.com/path", "a.com?x", strings.Repeat("a", 64) + ".com"} {
		if r := SiteEchStart(bad, true); r.Status != "invalid" || r.Question != nil {
			t.Errorf("unexpected question for %q", bad)
		}
	}
	for https, typ := range map[bool]uint16{true: dns.TypeHTTPS, false: dns.TypeSVCB} {
		query := SiteEchStart(" BÜCHER.Example.COM. ", https)
		q := siteEchMessage(t, query).Question[0]
		if q.Name != "xn--bcher-kva.example.com." || q.Qtype != typ || q.Qclass != dns.ClassINET {
			t.Errorf("wrong question: %+v", q)
		}
	}
}

func TestSiteEchReachableBindings(t *testing.T) {
	r := SiteEchStart("example.com", true)
	msg := siteEchMessage(t, r,
		`other.example.com. 2 IN HTTPS 1 . ech=YWJj`,
		`end.example.com. 40 IN HTTPS 2 . ech=AAE=`,
		`end.example.com. 40 IN HTTPS 1 . ech=AQIDBA==`,
		`example.com. 10 IN CNAME hop.example.com.`,
		`hop.example.com. 20 IN HTTPS 1 . ech=YWJj`,
		`hop.example.com. 20 IN HTTPS 0 end.example.com.`,
	)
	got := siteEchReply(t, r, msg)
	if got.Status != "configs" || got.Configs != "AAE=\nAQIDBA==" || got.Ttl != 10 || got.Question != nil {
		t.Fatal("wrong candidates or TTL")
	}
	r = SiteEchStart("example.com", false)
	r = siteEchReply(t, r, siteEchMessage(t, r, `example.com. 0 IN SVCB 0 next.example.com.`))
	msg = siteEchMessage(t, r, `next.example.com. 30 IN SVCB 1 . ech=AAE=`)
	if q := msg.Question[0]; q.Name != "next.example.com." || q.Qtype != dns.TypeSVCB {
		t.Fatalf("wrong follow-up: %+v", q)
	}
	if got = siteEchReply(t, r, msg); got.Status != "configs" || got.Ttl != 0 {
		t.Fatal("lost zero TTL")
	}
}

func TestSiteEchAliasBounds(t *testing.T) {
	r := SiteEchStart("example.com", true)
	for _, target := range []string{"example.com.", "local.", "a.local.", "host.ts.net.", "127.0.0.1."} {
		msg := siteEchMessage(t, r, "example.com. 10 IN HTTPS 0 "+target)
		if got := siteEchReply(t, r, msg); got.Status != "failed" || got.Question != nil {
			t.Errorf("unsafe alias %q", target)
		}
	}
	for i := 1; i <= 6; i++ {
		text := fmt.Sprintf("%s 20 IN CNAME hop%d.example.com.", r.names[len(r.names)-1], i)
		r = siteEchReply(t, r, siteEchMessage(t, r, text))
	}
	if r.Status != "failed" || r.Question != nil {
		t.Fatal("followed more than five aliases")
	}
}

func TestSiteEchNegativeAnswers(t *testing.T) {
	r := SiteEchStart("example.com", true)
	for _, tc := range []struct {
		answer string
		rcode  int
		want   string
	}{
		{"", dns.RcodeRefused, "blocked"},
		{"", dns.RcodeNameError, "missing"},
		{"", dns.RcodeServerFailure, "failed"},
		{"", 0, "empty"},
		{"example.com. 60 IN HTTPS 0 .", 0, "disabled"},
		{"example.com. 60 IN HTTPS 1 . alpn=h2", 0, "absent"},
		{"example.com. 60 IN SVCB 1 . ech=AAE=", 0, "failed"},
		{"unrelated.com. 60 IN HTTPS 1 . ech=AAE=", 0, "failed"},
	} {
		msg := siteEchMessage(t, r)
		if tc.answer != "" {
			msg = siteEchMessage(t, r, tc.answer)
		}
		msg.Rcode = tc.rcode
		if got := siteEchReply(t, r, msg); got.Status != tc.want {
			t.Errorf("%+v: got %s", tc, got.Status)
		}
	}
	msg := siteEchMessage(t, r, "example.com. 30 IN SOA ns.example.com. hostmaster.example.com. 1 2 3 4 5")
	msg.Ns, msg.Answer = msg.Answer, nil
	if got := siteEchReply(t, r, msg); got.Status != "absent" {
		t.Error("NODATA with matching SOA")
	}
	msg.SetEdns0(1232, false)
	msg.IsEdns0().Option = []dns.EDNS0{&dns.EDNS0_EDE{InfoCode: 17}}
	if got := siteEchReply(t, r, msg); got.Status != "blocked" {
		t.Error("filtered NODATA")
	}
}

func TestSiteEchRejectsMalformedAnswers(t *testing.T) {
	r := SiteEchStart("example.com", true)
	msg := siteEchMessage(t, r, "example.com. 30 IN HTTPS 1 . ech=AAE=")
	packet, err := msg.Pack()
	if err != nil {
		t.Fatal(err)
	}
	for size := range len(packet) {
		if got := r.Answer(packet[:size], 0); got.Status == "configs" || got.Question != nil {
			t.Errorf("accepted truncated reply of length %d", size)
		}
	}
	if got := r.Answer(packet, 3); got.Status != "failed" {
		t.Error("mismatched rcode")
	}
	for _, mutate := range []func(*dns.Msg){
		func(m *dns.Msg) { m.Truncated = true },
		func(m *dns.Msg) { m.Response = false },
		func(m *dns.Msg) { m.Question[0].Name = "another.com." },
		func(m *dns.Msg) { m.Question[0].Qclass = dns.ClassCHAOS },
		func(m *dns.Msg) { m.Question[0].Qtype = dns.TypeSVCB },
	} {
		copy := msg.Copy()
		mutate(copy)
		if got := siteEchReply(t, r, copy); got.Status != "failed" {
			t.Error("accepted mismatched or incomplete answer")
		}
	}
}
