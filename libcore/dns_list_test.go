package libcore

import (
	"crypto/sha256"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/miekg/dns"
)

func compileDNSListFixture(t testing.TB, rules string) (dnsList, string) {
	t.Helper()
	dir := t.TempDir()
	input, output := filepath.Join(dir, "rules"), filepath.Join(dir, "snapshot")
	if err := os.WriteFile(input, []byte(rules), 0600); err != nil {
		t.Fatal(err)
	}
	counts, err := CompileDnsList(input, output)
	if err != nil {
		t.Fatal(err)
	}
	list, err := readDNSList(output, dnsListBytes)
	if err != nil {
		t.Fatal(err)
	}
	return list, counts
}

func (l *dnsList) match(name string) byte {
	rank, _ := l.matchQuery(name, dns.TypeA)
	return rank
}

func TestDNSListMatchQuery(t *testing.T) {
	list, _ := compileDNSListFixture(t, `||types.test^$dnstype=A|aaaa
@@||types.test^$dnstype=AAAA
||types.test^$dnstype=HTTPS,important
@@|types.test|$important,dnstype=HTTPS
|other.test|$dnstype=~TXT|~MX
||Ad*.example.org^$dnstype=A|HTTPS
@@||ads.example.org^
||ads*.example.org^$important,dnstype=HTTPS
@@|ads*.example.org|$dnstype=HTTPS,important
|foo*bar*baz.test|
||track.service.*^
||*.children.test^
*.plain.test`)
	for _, tc := range []struct {
		name    string
		qtype   uint16
		rank    byte
		matched string
	}{
		{"sub.types.test", dns.TypeA, dnsBlock, "types.test"},
		{"sub.types.test", dns.TypeAAAA, dnsAllow, "types.test"},
		{"sub.types.test", dns.TypeHTTPS, dnsImportantBlock, "types.test"},
		{"types.test", dns.TypeHTTPS, dnsImportantAllow, "types.test"},
		{"types.test", dns.TypeTXT, 0, ""},
		{"other.test", dns.TypeTXT, 0, ""},
		{"other.test", dns.TypeMX, 0, ""},
		{"other.test", dns.TypeSVCB, dnsBlock, "other.test"},
		{"x.other.test", dns.TypeA, 0, ""},
		{"x.ad.example.org", dns.TypeA, dnsBlock, "ad*.example.org"},
		{"ad1.cdn.example.org", dns.TypeA, dnsBlock, "ad*.example.org"},
		{"example.ad1.example.org", dns.TypeA, dnsBlock, "ad*.example.org"},
		{"bad.example.org", dns.TypeA, 0, ""},
		{"ad1.example.org.evil", dns.TypeA, 0, ""},
		{"ad1.example.org", dns.TypeAAAA, 0, ""},
		{"ads.example.org", dns.TypeA, dnsAllow, "ads.example.org"},
		{"ads.example.org", dns.TypeHTTPS, dnsImportantAllow, "ads*.example.org"},
		{"x.ads.example.org", dns.TypeHTTPS, dnsImportantBlock, "ads*.example.org"},
		{"foo1bar.bar2baz.test", dns.TypeA, dnsBlock, "foo*bar*baz.test"},
		{"x.foobarbaz.test", dns.TypeA, 0, ""},
		{"foobaz.test", dns.TypeA, 0, ""},
		{"x.track.service.co.uk", dns.TypeA, dnsBlock, "track.service.*"},
		{"x.children.test", dns.TypeA, dnsBlock, "*.children.test"},
		{"children.test", dns.TypeA, 0, ""},
		{"x.plain.test", dns.TypeA, dnsBlock, "plain.test"},
		{"plain.test", dns.TypeA, 0, ""},
	} {
		if rank, matched := list.matchQuery(tc.name, tc.qtype); rank != tc.rank || matched != tc.matched {
			t.Errorf("%s/%d: got (%d, %q), want (%d, %q)", tc.name, tc.qtype, rank, matched, tc.rank, tc.matched)
		}
	}
}

// Names of 40 bytes, which do not fit the buffer Go keeps for short conversions.
func longNameRules(n int) string {
	var rules strings.Builder
	for i := range n {
		fmt.Fprintf(&rules, "||a%06d.%s.example.test^\n", i, strings.Repeat("b", 19))
	}
	return rules.String()
}

func BenchmarkDNSListMatchQuery(b *testing.B) {
	list, _ := compileDNSListFixture(b, longNameRules(10_000))
	name := "cdn.a005000." + strings.Repeat("b", 19) + ".example.test"
	b.ReportAllocs()
	for b.Loop() {
		if rank, _ := list.matchQuery(name, dns.TypeA); rank != dnsBlock {
			b.Fatal("no match")
		}
	}
}

func TestDNSListAllocations(t *testing.T) {
	const names = 2000
	list, _ := compileDNSListFixture(t, longNameRules(names))
	name := "cdn.a001000." + strings.Repeat("b", 19) + ".example.test"
	if allocated := testing.AllocsPerRun(20, func() { list.matchQuery(name, dns.TypeA) }); allocated > 1 {
		t.Errorf("a lookup makes %v allocations", allocated)
	}
	path := filepath.Join(t.TempDir(), "snapshot")
	if err := os.WriteFile(path, list.data, 0600); err != nil {
		t.Fatal(err)
	}
	if allocated := testing.AllocsPerRun(5, func() {
		if _, err := readDNSList(path, dnsListBytes); err != nil {
			t.Error(err)
		}
	}); allocated > names/10 {
		t.Errorf("loading %d names makes %v allocations", names, allocated)
	}
}

// A hosts line that turns out invalid halfway leaves none of its names.
func TestDNSListDropsAnInvalidHostsLineWhole(t *testing.T) {
	list, counts := compileDNSListFixture(t, "first.test\n0.0.0.0 good.test -bad-.test\nlast.test")
	if counts != `{"accepted":2,"ignored":1,"reasons":{"syntax":1}}` || list.match("good.test") != 0 ||
		list.match("first.test") != dnsBlock || list.match("last.test") != dnsBlock {
		t.Fatal(counts)
	}
}

func TestValidDNSFilterName(t *testing.T) {
	for name, valid := range map[string]bool{
		"a.test": true, "a_b.1-c.test": true, "xn--bcher-kva.test": true, "1.2.3.4.test": true, "test": true,
		"": false, ".": false, "a..test": false, "a.test.": false, ".a.test": false, "-a.test": false, "a-.test": false,
		"A.test": false, "a b.test": false, "xn--0.test": false, "xn--.test": false, "192.0.2.1": false,
		strings.Repeat("a", 63) + ".test": true, strings.Repeat("a", 64) + ".test": false, strings.Repeat("a.", 127): false,
	} {
		if validDNSFilterName(name) != valid || validDNSFilterName([]byte(name)) != valid {
			t.Errorf("%q: want %v", name, valid)
		}
	}
}

func TestDNSListBadfilter(t *testing.T) {
	list, counts := compileDNSListFixture(t, `||before.test^$badfilter
||before.test^
||before.test^$dnstype=TXT
||after.test^
@@||after.test^
@@||after.test^$badfilter
||ad*.test^$important,dnstype=A|HTTPS
||ad*.test^$badfilter,dnstype=HTTPS|A,important
|exact.test|$badfilter
|exact.test|
0.0.0.0 exact.test
||other.test^$badfilter`)
	if counts != `{"accepted":3,"ignored":5,"reasons":{"disabled":4,"modifier":1}}` {
		t.Fatal(counts)
	}
	if list.match("before.test") != 0 || list.match("after.test") != dnsBlock || list.match("ads.test") != 0 || list.match("exact.test") != dnsBlock {
		t.Fatal("badfilter disabled the wrong rules")
	}
	if rank, _ := list.matchQuery("before.test", dns.TypeTXT); rank != dnsBlock {
		t.Fatal("disabled a different type set")
	}
	other, _ := compileDNSListFixture(t, "||other.test^")
	if other.match("other.test") != dnsBlock {
		t.Fatal("badfilter crossed sources")
	}
}

func TestDNSListUnsupportedRules(t *testing.T) {
	list, counts := compileDNSListFixture(t, `safe.test
@@||safe.test^$dnstype=A,client=desktop
||private.test^$dnstype=A|unknown
||private.test^$dnstype=~TXT|A
||private.test^$dnstype=
||private.test^$dnstype=A,dnstype=TXT
||private.test^$dnstype=A|
||private.test^$important,third-party
||pri**.test^
||a*b*c*d*e*.test^
||*.*^
private.test$important
`+strings.Repeat("x", 9000)+"private.test")
	if counts != `{"accepted":1,"ignored":12,"reasons":{"exception":1,"length":1,"modifier":6,"pattern":3,"syntax":1}}` {
		t.Fatal(counts)
	}
	if list.match("private.test") != 0 || list.match("safe.test") != dnsBlock {
		t.Fatal("unsupported conditions broadened a rule")
	}
}

func TestDNSListPatternLimitPreservesSnapshot(t *testing.T) {
	dir := t.TempDir()
	input, output := filepath.Join(dir, "rules"), filepath.Join(dir, "snapshot")
	var rules strings.Builder
	for i := range dnsListMaxPerLabel + 1 {
		fmt.Fprintf(&rules, "||ad%d*.example.test^\n", i)
		if i < dnsListMaxPerLabel-1 {
			continue
		}
		if err := os.WriteFile(input, []byte(rules.String()), 0600); err != nil {
			t.Fatal(err)
		}
		counts, err := CompileDnsList(input, output)
		if err != nil || (i == dnsListMaxPerLabel && !strings.Contains(counts, `"pattern":1`)) {
			t.Fatalf("%d patterns: %s, %v", i+1, counts, err)
		}
	}
	rules.WriteString("@@||zzz*.example.test^\n")
	if err := os.WriteFile(input, []byte(rules.String()), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := CompileDnsList(input, output); err == nil {
		t.Fatal("published a snapshot without an exception")
	}
	list, err := readDNSList(output, dnsListBytes)
	if err != nil || list.match("ad0.example.test") != dnsBlock || len(list.patterns["example"]) != dnsListMaxPerLabel {
		t.Fatal("lost last good snapshot", err)
	}
}

func TestDNSListSnapshotValidation(t *testing.T) {
	path := filepath.Join(t.TempDir(), "snapshot")
	read := func(magic, payload string) (dnsList, error) {
		t.Helper()
		sum := sha256.Sum256([]byte(payload))
		if err := os.WriteFile(path, []byte(magic+string(sum[:])+payload), 0600); err != nil {
			t.Fatal(err)
		}
		return readDNSList(path, dnsListBytes)
	}
	list, err := read("NBD1", "\x06\x11a.test")
	if err != nil || list.match("x.a.test") != dnsBlock {
		t.Fatal("legacy snapshot", err)
	}
	const typed = "\x06\x91a.test"
	for _, payload := range []string{
		typed, typed + "\x00", typed + "\x81\x00", typed + "\x01\x00\x00",
		typed + "\x02\x00\x01\x00\x01", "\x03\x11*.*", "\x06\x12*.test",
	} {
		if _, err := read("NBD2", payload); err == nil {
			t.Fatalf("accepted invalid snapshot %x", payload)
		}
	}
	if _, err := read("NBD1", typed+"\x01\x00\x01"); err == nil {
		t.Fatal("accepted extended record in legacy snapshot")
	}
	if list, err := read("NBD2", typed+"\x01\x00\x01"); err != nil || list.match("a.test") != dnsBlock {
		t.Fatal("legacy typed snapshot", err)
	}
	for _, payload := range []string{
		"\x06\x11a.test", "\x00", "\x00/[/", "\x00/abc/\n", "\x00/abc/\x00", "\x00/abc/\r",
		"\x00/abc/\n/abc/", "\x00/abc/$badfilter", "\x00/abc/$client=~home", "\x00/abc/$script",
		"\x00||a.test^$dnsrewrite=NOERROR;A;::1", "\x00/abc{1000}/", "\x00/abc/\n192.0.2.1 a.test",
		"\x00" + strings.Repeat("x", dnsExtendedBytes),
	} {
		if _, err := read("NBD3", payload); err == nil {
			t.Fatalf("accepted invalid advanced payload of length %d", len(payload))
		}
	}
}
