package libcore

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/miekg/dns"
)

func TestDNSExtendedMatch(t *testing.T) {
	list, _ := compileDNSListFixture(t, `||fast.test^
||ad*.fast.test^$dnstype=TXT,important
@@/^ads[0-9]+\.fast\.test$/$dnstype=A|TXT
@@/^ads1\.fast\.test$/$dnstype=TXT,important
/^first\.test$|^second\.test$/
||zone.test^$denyallow=Trusted.ZONE.test|cdn.zone.test,dnstype=~TXT
|exact.test|$denyallow=else.test
*$dnstype=MX,denyallow=mail.test
/blocked\.test$/$dnstype=A|AAAA,important
/blocked\.test$/$important,badfilter,dnstype=AAAA|A
/blocked\.test$/$dnstype=HTTPS,important`)
	if string(list.data[:4]) != "NBD3" || len(list.offsets) != 1 || len(list.patterns) != 1 {
		t.Fatal("lost compact indexes")
	}
	for _, tc := range []struct {
		name  string
		qtype uint16
		rank  byte
	}{
		{"ads1.fast.test", dns.TypeA, dnsAllow},
		{"ads1.fast.test", dns.TypeAAAA, dnsBlock},
		{"ads1.fast.test", dns.TypeTXT, dnsImportantAllow},
		{"ads2.fast.test", dns.TypeTXT, dnsImportantBlock},
		{"first.test", dns.TypeA, dnsBlock},
		{"second.test", dns.TypeA, dnsBlock},
		{"x.second.test", dns.TypeA, 0},
		{"x.zone.test", dns.TypeA, dnsBlock},
		{"x.zone.test", dns.TypeTXT, 0},
		{"x.trusted.zone.test", dns.TypeA, 0},
		{"cdn.zone.test", dns.TypeAAAA, 0},
		{"exact.test", dns.TypeA, dnsBlock},
		{"sub.exact.test", dns.TypeA, 0},
		{"sub.mail.test", dns.TypeMX, 0},
		{"other.test", dns.TypeMX, dnsBlock},
		{"blocked.test", dns.TypeA, 0},
		{"blocked.test", dns.TypeHTTPS, dnsImportantBlock},
	} {
		if got, pattern := list.matchQuery(tc.name, tc.qtype); got != tc.rank || (got == 0) != (pattern == "") {
			t.Errorf("%s/%d: got %d %q, want %d", tc.name, tc.qtype, got, pattern, tc.rank)
		}
	}
}

func TestDNSEscapedSlash(t *testing.T) {
	const pattern = `/^ads\.test$|a\/b/`
	list, _ := compileDNSListFixture(t, pattern+"$dnstype=A")
	if rank, matched := list.matchQuery("ads.test", dns.TypeA); rank != dnsBlock || matched != pattern {
		t.Fatal(rank, matched)
	}
	if rank, _ := list.matchQuery("ads.test", dns.TypeAAAA); rank != 0 {
		t.Fatal("lost type restriction")
	}
}

func TestDNSPublisherEndAnchorsAndPartialNames(t *testing.T) {
	list, counts := compileDNSListFixture(t, `||provider.test^
@@||mail.provider.test^|
@@|news.provider.test^|
@@||cdn*.provider.test^|
@@exact.provider.test^|
||sponsor.
|metrics.
.partner.test^`)
	if !strings.Contains(counts, `"ignored":0`) {
		t.Fatal(counts)
	}
	for _, name := range []string{"mail.provider.test", "api.mail.provider.test", "news.provider.test", "cdn4.provider.test", "exact.provider.test"} {
		if rank := list.match(name); rank != dnsAllow {
			t.Errorf("exception %s: %d", name, rank)
		}
	}
	for _, name := range []string{"api.news.provider.test", "notmail.provider.test", "img.sponsor.test", "metrics.test", "cdn.partner.test"} {
		if rank := list.match(name); rank != dnsBlock {
			t.Errorf("block %s: %d", name, rank)
		}
	}
	for _, name := range []string{"notsponsor.test", "img.metrics.test", "partner.test"} {
		if list.match(name) != 0 {
			t.Errorf("overbroad match %s", name)
		}
	}
}

func TestDNSExtendedUnsupported(t *testing.T) {
	rules := []string{
		`||private.test^$denyallow=safe.test,client=~desktop`,
		`||private.test^$denyallow=~safe.test`,
		`||private.test^$denyallow=a.test,denyallow=b.test`,
		`/private/$dnstype=HTTPS,script`, `/private/$~image`, `/private/$ctag=~work`,
		`/private/$domain=~safe.test`, `/private/$respgeo=~us`, `/private/$dnstype=A,dnstype=AAAA`,
		`/private/$dnstype=A,important=1`, `/private/$badfilter,third-party`,
		`/private/$dnstype=A$important`, `private.test##.ad`, `||private.test/*$denyallow=safe.test`,
		`/private(?=\.test)/`, `/private(/`, `/private{500}/`, `/private/$`,
		`||private.test^$dnsrewrite`, `||private.test^$dnsrewrite=`,
		`||private.test^$dnsrewrite=NOERROR;NS;ns.test`, `||private.test^$dnsrewrite=NOERROR;A;::1`,
		`||private.test^$dnsrewrite=NXDOMAIN;A;192.0.2.1`, `||private.test^$dnsrewrite=NOERROR;HTTPS;1 . port=1 port=2`,
		`||private.test^$dnsrewrite=NOERROR;TXT;` + strings.Repeat("x", 256),
		`192.0.2.1 private.test`, `@@/safe/$client=~desktop`,
	}
	list, counts := compileDNSListFixture(t, "safe.test\n"+strings.Join(rules, "\n"))
	list.rewriteEnabled = true
	if list.extended != nil || list.match("private.test") != 0 || list.match("safe.test") != dnsBlock ||
		!strings.Contains(counts, fmt.Sprintf(`"ignored":%d,`, len(rules))) || !strings.Contains(counts, `"exception":1`) {
		t.Fatal(counts)
	}
}

func TestDNSRewriteQuery(t *testing.T) {
	list, counts := compileDNSListFixture(t, `||address.test^$dnsrewrite=192.0.2.1
||address.test^$dnsrewrite=NOERROR;A;192.0.2.2
||address.test^$dnsrewrite=2001:db8::1
@@||one.address.test^$dnsrewrite=192.0.2.2
@@||none.address.test^$dnsrewrite
||none.address.test^$dnsrewrite=192.0.2.3,badfilter
||none.address.test^$dnsrewrite=192.0.2.3
||forced.none.address.test^$important,dnsrewrite=192.0.2.4
@@||except.forced.none.address.test^$dnsrewrite,important
/^single\.test$/$dnsrewrite=192.0.2.5`)
	if counts != `{"accepted":8,"ignored":1,"reasons":{"disabled":1},"rewrites":5}` || list.match("address.test") != 0 {
		t.Fatal(counts)
	}
	if _, _, _, ok := list.rewriteQuery("address.test", dns.TypeA); ok {
		t.Fatal("rewrote without permission")
	}
	list.rewriteEnabled = true
	for _, tc := range []struct {
		name  string
		qtype uint16
		count int
	}{
		{"address.test", dns.TypeA, 2}, {"address.test", dns.TypeAAAA, 1}, {"address.test", dns.TypeANY, 3},
		{"one.address.test", dns.TypeA, 1}, {"none.address.test", dns.TypeA, 0},
		{"forced.none.address.test", dns.TypeA, 1}, {"except.forced.none.address.test", dns.TypeA, 0},
		{"single.test", dns.TypeA, 1}, {"single.test", dns.TypeAAAA, 0},
		{"single.test", dns.TypeHTTPS, 0}, {"single.test", dns.TypeSVCB, 0},
	} {
		pattern, rcode, answers, ok := list.rewriteQuery(tc.name, tc.qtype)
		if ok != (tc.count > 0) || len(answers) != tc.count || rcode != 0 || (pattern != "") != ok || strings.Contains(pattern, "dnsrewrite") || strings.Contains(pattern, "192.0.2") {
			t.Errorf("%s/%d: %s %d %v %t", tc.name, tc.qtype, pattern, rcode, answers, ok)
		}
	}
	_, _, answers, _ := list.rewriteQuery("one.address.test", dns.TypeA)
	answers[0].(*dns.A).A[0] = 0
	_, _, fresh, _ := list.rewriteQuery("one.address.test", dns.TypeA)
	if fresh[0].(*dns.A).A.String() != "192.0.2.1" {
		t.Fatal("response shared mutable state or disabled the wrong address")
	}
}

func TestDNSRewriteRecords(t *testing.T) {
	list, _ := compileDNSListFixture(t, `||records.test^$dnsrewrite=NOERROR;MX;10 mail.test
@@||skip.records.test^$dnsrewrite=NOERROR;MX;10 mail.test
||records.test^$dnsrewrite=NOERROR;SRV;10 20 443 service.test
||records.test^$dnsrewrite=NOERROR;PTR;target.test
||records.test^$dnsrewrite=NOERROR;TXT;hello\, world
||records.test^$dnsrewrite=NOERROR;HTTPS;1 . alpn=h2\,h3
||records.test^$dnsrewrite=NOERROR;SVCB;1 service.test port=443
||alias.test^$dnsrewrite=target.test
||target.test^$dnsrewrite=192.0.2.2
||alias.test^$dnsrewrite=192.0.2.3
||empty.test^$dnsrewrite=NOERROR;;
||missing.test^$dnstype=AAAA,dnsrewrite=NXDOMAIN
||fail.test^$dnsrewrite=SERVFAIL
||deny.test^$dnsrewrite=REFUSED`)
	list.rewriteEnabled = true
	for _, typ := range []uint16{dns.TypeMX, dns.TypeSRV, dns.TypePTR, dns.TypeTXT, dns.TypeHTTPS, dns.TypeSVCB} {
		_, rcode, answers, ok := list.rewriteQuery("records.test", typ)
		if !ok || rcode != dns.RcodeSuccess || len(answers) != 1 {
			t.Fatalf("%d: %v %v %v", typ, rcode, answers, ok)
		}
		h := answers[0].Header()
		if h.Name != "records.test." || h.Rrtype != typ || h.Class != dns.ClassINET || h.Ttl != 0 {
			t.Fatal(h)
		}
		if _, err := (&dns.Msg{Answer: answers}).Pack(); err != nil {
			t.Fatal(err)
		}
	}
	if _, _, _, ok := list.rewriteQuery("skip.records.test", dns.TypeMX); ok {
		t.Fatal("selective MX exception missed")
	}
	if _, _, _, ok := list.rewriteQuery("missing.test", dns.TypeA); ok {
		t.Fatal("ignored dnstype restriction")
	}
	if _, _, answers, ok := list.rewriteQuery("alias.test", dns.TypeA); !ok || len(answers) != 1 || answers[0].(*dns.CNAME).Target != "target.test." {
		t.Fatal("missing or chased alias", answers)
	}
	for name, want := range map[string]int{"empty.test": 0, "missing.test": dns.RcodeNameError, "fail.test": dns.RcodeServerFailure, "deny.test": dns.RcodeRefused} {
		if _, code, answers, ok := list.rewriteQuery(name, dns.TypeAAAA); !ok || code != want || len(answers) != 0 {
			t.Fatal(name, code, answers, ok)
		}
	}
}

func TestDNSServiceRewrites(t *testing.T) {
	list, counts := compileDNSListFixture(t, `||disabled.test^$dnsrewrite=NOERROR;HTTPS;0 .
||records.test^$dnsrewrite=NOERROR;HTTPS;1 . alpn=h2 port=443 ech=AQIDBA==
@@||skip.records.test^$dnsrewrite=NOERROR;HTTPS;1 . ech=AQIDBA== port=443 alpn=h2
||records.test^$dnsrewrite=NOERROR;SVCB;1 . key65400=a=b,important
||invalid.test^$dnsrewrite=NOERROR;HTTPS;0 . alpn=h2`)
	if !strings.Contains(counts, `"accepted":4,"ignored":1`) {
		t.Fatal(counts)
	}
	list.rewriteEnabled = true
	for _, tc := range []struct {
		name string
		typ  uint16
		want string
	}{
		{"disabled.test", dns.TypeHTTPS, "0 ."},
		{"records.test", dns.TypeHTTPS, "AQIDBA=="},
		{"records.test", dns.TypeSVCB, "a=b"},
	} {
		_, _, answers, ok := list.rewriteQuery(tc.name, tc.typ)
		if !ok || len(answers) != 1 || !strings.Contains(answers[0].String(), tc.want) {
			t.Fatal(tc, answers)
		}
	}
	if _, _, _, ok := list.rewriteQuery("skip.records.test", dns.TypeHTTPS); ok {
		t.Fatal("missed reordered exception")
	}
}

func TestDNSExtendedLimitsPreserveSnapshot(t *testing.T) {
	dir := t.TempDir()
	input, output := filepath.Join(dir, "input"), filepath.Join(dir, "snapshot")
	compile := func(text string) error {
		t.Helper()
		if err := os.WriteFile(input, []byte(text), 0600); err != nil {
			t.Fatal(err)
		}
		_, err := CompileDnsList(input, output)
		return err
	}
	if err := compile(`good.test`); err != nil {
		t.Fatal(err)
	}
	for _, text := range []string{
		strings.Repeat(`/abc/`+"\n", dnsExtendedRegexps) + `@@/abc/`,
		strings.Repeat(`/a{100}/`+"\n", 100),
		strings.Repeat(`||x.test^$denyallow=a.test`+"\n", dnsExtendedRules+1),
		strings.Repeat(`||x.test^$dnsrewrite=NOERROR;TXT;`+strings.Repeat("x", 200)+"\n", 600),
	} {
		if err := compile(text); err == nil {
			t.Fatal("published oversized update")
		}
	}
	if list, err := readDNSList(output, dnsListBytes); err != nil || list.match("good.test") != dnsBlock {
		t.Fatal("lost previous snapshot", err)
	}
}
