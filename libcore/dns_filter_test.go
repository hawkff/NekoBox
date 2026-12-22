package libcore

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	geosites "github.com/sagernet/sing-box/common/geosite"
	R "github.com/sagernet/sing-box/route/rule"
	"github.com/sagernet/sing/service"
)

func TestCompileDnsList(t *testing.T) {
	dir := t.TempDir()
	input := filepath.Join(dir, "raw")
	compile := func(id, text, want string) {
		t.Helper()
		if err := os.WriteFile(input, []byte(text), 0600); err != nil {
			t.Fatal(err)
		}
		got, err := CompileDnsList(input, filepath.Join(dir, id))
		if got != want || (err != nil) != (want == "") {
			t.Fatalf("compile %s: %q, %v; want %q", id, got, err, want)
		}
	}
	compile("one", `! test
0.0.0.0 Ad.Example. track.example # hosts
example.org
||suffix.example^
@@||ok.suffix.example^
||force.example^$important
@@||force.example^
@@||override.example^$important
*.wild.example
bücher.test
||conditional.example^$important,third-party
@@||ad.example^$client=desktop
192.0.2.1 redirect.example
`, `{"accepted":9,"ignored":3,"reasons":{"exception":1,"modifier":1,"syntax":1}}`)
	compile("two", `||override.example^$important
@@||track.example^
||suffix.example^
||force.example^`, `{"accepted":4,"ignored":0}`)
	compile("one", "||ad.example^$badfilter", "")
	compile("long", "ok.example\n"+strings.Repeat("x", 16384)+"tail.example\nend.example", `{"accepted":2,"ignored":1,"reasons":{"length":1}}`)
	policy := fmt.Sprintf(`{"sources":[{"id":"one","path":%q},{"id":"two","path":%q}],"allow":["allow.force.example"],"deny":["deny.override.example"]}`, filepath.Join(dir, "one"), filepath.Join(dir, "two"))
	filter, err := newDNSFilter(policy)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Truncate(filepath.Join(dir, "one"), int64(dnsListHeader+1)); err != nil {
		t.Fatal(err)
	}
	if _, err := newDNSFilter(policy); err == nil {
		t.Fatal("truncated file loaded")
	}
	for _, tc := range []struct {
		name    string
		blocked bool
		source  string
	}{
		{"ad.example", true, "one"}, {"track.example", false, "two"},
		{"child.example.org", false, ""}, {"suffix.example", true, "one"},
		{"ok.suffix.example", false, "one"}, {"notsuffix.example", false, ""},
		{"force.example", true, "one"}, {"override.example", false, "one"},
		{"allow.force.example", false, "allow"}, {"deny.override.example", true, "deny"},
		{"wild.example", false, ""}, {"child.wild.example", true, "one"},
		{"conditional.example", false, ""}, {"xn--bcher-kva.test", true, "one"},
	} {
		if got := filter.decide(tc.name, dns.TypeA, -1); got.Blocked != tc.blocked || got.Source != tc.source {
			t.Errorf("%s: %+v", tc.name, got)
		}
	}
}

func TestInspectDnsFilter(t *testing.T) {
	var db bytes.Buffer
	if err := geosites.Write(&db, map[string][]geosites.Item{"category-ads-all": {{Type: geosites.RuleTypeDomainSuffix, Value: "ads.test"}}}); err != nil {
		t.Fatal(err)
	}
	saved := externalAssetsPath
	externalAssetsPath = t.TempDir()
	t.Cleanup(func() { externalAssetsPath = saved })
	if err := os.WriteFile(filepath.Join(externalAssetsPath, geositeDat), db.Bytes(), 0600); err != nil {
		t.Fatal(err)
	}
	const policy = `{"builtin":true,"allow":["*.ads.test"],"deny":["one.ads.test","*.bad.ads.test","server.tailcat","host.test"],"hosts":["HOST.test.","xn--0.test"],"exemptApps":{"10100":["app.example"],"-1":["bad"],"1000":["bad"],"101000":["bad"]}}`
	for _, tc := range []struct {
		name    string
		uid     int32
		blocked bool
		source  string
	}{
		{"ADS.test.", -1, true, "builtin"}, {"two.ads.test", 10101, false, "allow"},
		{"one.ads.test", 10100, false, "app"}, {"one.ads.test", 110100, true, "deny"},
		{"one.ads.test", 1000, true, "deny"}, {"x.bad.ads.test", 101000, true, "deny"},
		{"host.test", -1, false, "reserved"}, {"server.tailcat", 10101, false, "reserved"},
	} {
		got, err := InspectDnsFilter(policy, tc.name, tc.uid, "A")
		if err != nil || !strings.HasSuffix(got, fmt.Sprintf(`"blocked":%t,"source":%q}`, tc.blocked, tc.source)) {
			t.Errorf("%s, uid %d: %s %v", tc.name, tc.uid, got, err)
		}
	}
	for _, invalid := range []string{`null`, `{"deny":["*."]}`, `{"allow":["BÜCHER.test."],"deny":["xn--bcher-kva.test"]}`, `{"sources":[{"id":"https://invalid","path":"/tmp"}]}`} {
		if _, err := InspectDnsFilter(invalid, "example.test", -1, "A"); err == nil {
			t.Error("invalid policy accepted")
		}
	}
}

func TestFilteredDNSRouter(t *testing.T) {
	t.Chdir(t.TempDir())
	// Use the actual registered router with only offline transports and answers.
	const config = `{"log":{"disabled":true},"outbounds":[{"type":"direct","tag":"direct"}],"dns":{
		"servers":[{"type":"hosts","tag":"hosts","predefined":{"blocked.test":"192.0.2.1"}}],
		"rules":[{"domain":"alias.test","action":"predefined","answer":["hop.test. 60 IN CNAME blocked.test.","alias.test. 60 IN CNAME hop.test.","blocked.test. 60 IN A 192.0.2.2"]}]}}`
	const policy = `{"cname":true,"deny":["blocked.test"],"exemptApps":{"10100":["app.example","shared.example"]}}`
	for _, enabled := range []string{"", policy, `{"cname":true,"allow":["alias.test"],"deny":["blocked.test"],"exemptApps":{"10100":["app.example","shared.example"]}}`} {
		box, err := NewFilteredSingBoxInstance(config, nil, enabled)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { box.Close() })
		if err := box.PreStart(); err != nil {
			t.Fatal(err)
		}
		router := service.FromContext[adapter.DNSRouter](box.ctx)
		ctx := adapter.WithContext(box.ctx, &adapter.InboundContext{InboundType: "tun", Inbound: "tun-in"})
		app := adapter.WithContext(ctx, &adapter.InboundContext{InboundType: "tun", ProcessInfo: &adapter.ConnectionOwner{UserId: 10100, AndroidPackageNames: []string{"shared.example"}}})
		query := func(ctx context.Context, name string, typ uint16, async bool, want int) {
			t.Helper()
			msg := new(dns.Msg).SetQuestion(name, typ)
			msg.AuthenticatedData = true
			var answer *dns.Msg
			var err error
			if async {
				done := make(chan struct{})
				router.ExchangeAsync(ctx, msg, adapter.DNSQueryOptions{}, func(reply *dns.Msg, e error) {
					answer, err = reply, e
					close(done)
				})
				select {
				case <-done:
				case <-time.After(3 * time.Second):
					t.Fatal("missing callback")
				}
			} else {
				answer, err = router.Exchange(ctx, msg, adapter.DNSQueryOptions{})
			}
			if err != nil || answer == nil || !answer.Response || answer.Rcode != dns.RcodeSuccess || answer.Id != msg.Id || len(answer.Answer) != want || (want == 0 && (answer.AuthenticatedData || len(answer.Extra)+len(answer.Ns) != 0)) {
				t.Fatalf("%s %d async=%t: %v, %v", name, typ, async, answer, err)
			}
		}
		query(box.ctx, "blocked.test.", dns.TypeA, false, 1)
		query(app, "blocked.test.", dns.TypeA, true, 1)
		if enabled == "" {
			query(ctx, "blocked.test.", dns.TypeA, true, 1)
			if box.dnsFilter != nil {
				t.Fatal("installed a filter without policy")
			}
			continue
		}
		if enabled != policy {
			query(ctx, "alias.test.", dns.TypeA, true, 3)
			query(ctx, "alias.test.", dns.TypeA, false, 3)
			continue
		}
		for _, typ := range []uint16{dns.TypeA, dns.TypeAAAA, dns.TypeHTTPS, dns.TypeSVCB, dns.TypeTXT, dns.TypeANY} {
			query(ctx, "blocked.test.", typ, false, 0)
			query(ctx, "blocked.test.", typ, true, 0)
		}
		if got := box.DrainDnsActivity(); got != `{"total":13,"blocked":12,"dropped":0,"events":[]}` {
			t.Fatal(got)
		}
		box.SetDnsHistory(true)
		query(ctx, "alias.test.", dns.TypeA, true, 0)
		query(app, "alias.test.", dns.TypeA, true, 3)
		query(ctx, "alias.test.", dns.TypeA, false, 0)
		var batch dnsActivityBatch
		if err := json.Unmarshal([]byte(box.DrainDnsActivity()), &batch); err != nil || batch.Total != 16 || batch.Blocked != 14 || len(batch.Events) != 3 || batch.Events[0].Alias != "blocked.test" || batch.Events[1].Source != "app" || batch.Events[2].UID != -1 {
			t.Fatal(batch, err)
		}
		for _, owner := range []string{"other.example", ""} {
			reused := adapter.WithContext(ctx, &adapter.InboundContext{InboundType: "tun", ProcessInfo: &adapter.ConnectionOwner{UserId: 10100, AndroidPackageNames: []string{owner}}})
			query(reused, "blocked.test.", dns.TypeA, false, 0)
		}
		canceled, cancel := context.WithCancel(ctx)
		cancel()
		msg := new(dns.Msg).SetQuestion("blocked.test.", dns.TypeA)
		if _, err := router.Exchange(canceled, msg, adapter.DNSQueryOptions{}); !errors.Is(err, context.Canceled) {
			t.Fatal(err)
		}
		calls := 0
		router.ExchangeAsync(canceled, msg, adapter.DNSQueryOptions{}, func(reply *dns.Msg, err error) {
			calls++
			if reply != nil || !errors.Is(err, context.Canceled) {
				t.Fatal(reply, err)
			}
		})
		if calls != 1 {
			t.Fatal("canceled query not completed once")
		}
	}
}

func TestDNSAppPolicyAndCoverage(t *testing.T) {
	const policy = `{"deny":["blocked.example"],"allow":["*.trusted.example"],"appRules":{
		"10123":{"packages":["example.one","example.two"],"allow":["blocked.example"],"deny":["*.trusted.example"]},
		"1000":{"packages":["android"],"allow":["blocked.example"]}}}`
	f, err := newDNSFilter(policy)
	if err != nil {
		t.Fatal(err)
	}
	r := &filteredDNSRouter{filter: f}
	ctx := func(uid int32, pkg string) context.Context {
		owner := &adapter.ConnectionOwner{UserId: uid, AndroidPackageNames: []string{pkg}}
		return adapter.WithContext(context.Background(), &adapter.InboundContext{InboundType: "tun", ProcessInfo: owner})
	}
	for _, tc := range []struct {
		uid                     int32
		pkg, name, source, rule string
		blocked                 bool
	}{
		{10123, "example.one", "blocked.example.", "app_allow", "blocked.example", false},
		{10123, "example.two", "www.trusted.example.", "app_deny", "*.trusted.example", true},
		{10123, "example.other", "blocked.example.", "deny", "blocked.example", true},
		{10123, "", "blocked.example.", "deny", "blocked.example", true},
		{1000, "android", "blocked.example.", "deny", "blocked.example", true},
		{-1, "", "www.trusted.example.", "allow", "*.trusted.example", false},
	} {
		q := r.prepare(ctx(tc.uid, tc.pkg), new(dns.Msg).SetQuestion(tc.name, dns.TypeA), adapter.DNSQueryOptions{})
		if q.Source != tc.source || q.Blocked != tc.blocked || q.Rule != tc.rule {
			t.Errorf("%+v: %+v", tc, q.dnsDecision)
		}
	}
	f.activity.setHistory(true)
	probe := new(dns.Msg).SetQuestion(strings.Repeat("a", 32)+".probe.nekobox.invalid.", dns.TypeTXT)
	check := func(reply *dns.Msg, err error) {
		t.Helper()
		if err != nil || reply == nil || reply.Id != probe.Id || !reply.Response || len(reply.Answer) != 1 || reply.Answer[0].(*dns.TXT).Txt[0] != "nekobox-filter/1" {
			t.Fatalf("bad local response: %v %v", reply, err)
		}
	}
	check(r.Exchange(ctx(-1, ""), probe, adapter.DNSQueryOptions{}))
	r.ExchangeAsync(ctx(-1, ""), probe, adapter.DNSQueryOptions{}, check)
	if f.activity.batch.Total != 0 || len(f.activity.batch.Events) != 0 {
		t.Fatal("coverage probe entered activity")
	}
	if raw, err := InspectDnsFilter(policy, "www.trusted.example", 10123, "HTTPS"); err != nil || !strings.Contains(raw, `"rule":"*.trusted.example"`) {
		t.Fatal(raw, err)
	}
}

func TestDNSAliasUsesAnswerType(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "compiled")
	raw := filepath.Join(dir, "list")
	if err := os.WriteFile(raw, []byte("||ads.example^$dnstype=CNAME\n"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := CompileDnsList(raw, path); err != nil {
		t.Fatal(err)
	}
	policy := fmt.Sprintf(`{"cname":true,"sources":[{"id":"one","path":%q}]}`, path)
	f, err := newDNSFilter(policy)
	if err != nil {
		t.Fatal(err)
	}
	if f.decide("ads.example", dns.TypeA, -1).Blocked {
		t.Fatal("CNAME-only rule blocked A request")
	}
	q := dnsFilterQuery{question: dns.Question{Qclass: dns.ClassINET, Qtype: dns.TypeA}, domain: "page.example", uid: -1}
	rr := &dns.CNAME{Hdr: dns.RR_Header{Name: "page.example.", Class: dns.ClassINET, Rrtype: dns.TypeCNAME}, Target: "ads.example."}
	if name, _ := f.checkAliases(&q, []dns.RR{rr}); name != "ads.example" || !q.Blocked || q.Source != "one" || q.Rule == "" {
		t.Fatalf("CNAME rule not attributed: %+v", q)
	}
}

func TestTrustedDNSRewrites(t *testing.T) {
	dir := t.TempDir()
	input, snapshot := filepath.Join(dir, "source"), filepath.Join(dir, "compiled")
	rules := `||changed.example^$dnsrewrite=192.0.2.42
||mapped.example^$dnsrewrite=bad.example
||missing.example^$dnsrewrite=NXDOMAIN
||local^$dnsrewrite=192.0.2.42
||blocked.example^$dnsrewrite=192.0.2.42
||allowed.example^$dnsrewrite=192.0.2.42
||hosts.example^$dnsrewrite=192.0.2.42`
	if err := os.WriteFile(input, []byte(rules), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := CompileDnsList(input, snapshot); err != nil {
		t.Fatal(err)
	}
	ctx := adapter.WithContext(context.Background(), &adapter.InboundContext{InboundType: "tun"})
	for _, trusted := range []bool{false, true} {
		policy := fmt.Sprintf(`{"sources":[{"id":"one","path":%q,"rewrites":%t}],"allow":["allowed.example"],"deny":["blocked.example","bad.example"],"cname":true,"history":true,"hosts":["hosts.example"]}`, snapshot, trusted)
		filter, err := newDNSFilter(policy)
		if err != nil {
			t.Fatal(err)
		}
		calls := 0
		router := &filteredDNSRouter{filter: filter, DNSRouter: fallbackTestRouter{exchange: func(req *dns.Msg, _ adapter.DNSQueryOptions) (*dns.Msg, error) {
			calls++
			return new(dns.Msg).SetReply(req), nil
		}}}
		for _, async := range []bool{false, true} {
			for _, tc := range []struct {
				host           string
				qtype          uint16
				upstream       bool
				answers, rcode int
			}{
				{"changed.example", dns.TypeA, !trusted, 0, 0},
				{"changed.example", dns.TypeHTTPS, true, 0, 0},
				{"changed.example", dns.TypeAAAA, true, 0, 0},
				{"blocked.example", dns.TypeA, false, 0, 0},
				{"allowed.example", dns.TypeA, true, 0, 0},
				{"hosts.example", dns.TypeA, true, 0, 0},
				{"mapped.example", dns.TypeA, !trusted, 0, 0},
				{"mapped.example", dns.TypeCNAME, !trusted, 0, 0},
				{"mapped.example", dns.TypeANY, !trusted, 0, 0},
				{"missing.example", dns.TypeA, !trusted, 0, 0},
			} {
				if trusted && tc.host == "changed.example" && tc.qtype == dns.TypeA {
					tc.answers = 1
				}
				if trusted && tc.host == "missing.example" {
					tc.rcode = dns.RcodeNameError
				}
				before := calls
				msg := new(dns.Msg).SetQuestion(dns.Fqdn(tc.host), tc.qtype)
				msg.AuthenticatedData = true
				completed := 0
				finish := func(answer *dns.Msg, err error) {
					completed++
					if err != nil || answer == nil || answer.Id != msg.Id || !answer.Response || len(answer.Answer) != tc.answers || answer.Rcode != tc.rcode ||
						(!tc.upstream && answer.AuthenticatedData) || (calls != before) != tc.upstream {
						t.Fatalf("trust=%t async=%t %+v: %v, %v", trusted, async, tc, answer, err)
					}
				}
				if async {
					router.ExchangeAsync(ctx, msg, adapter.DNSQueryOptions{}, finish)
				} else {
					finish(router.Exchange(ctx, msg, adapter.DNSQueryOptions{}))
				}
				if completed != 1 {
					t.Fatal("missing or repeated callback")
				}
			}
		}
		inspection, err := InspectDnsFilter(policy, "changed.example", -1, "A")
		if err != nil || strings.Contains(inspection, `"rewritten":true`) != trusted || strings.Contains(inspection, "192.0.2.42") {
			t.Fatal(inspection, err)
		}
		activity := (&BoxInstance{dnsFilter: filter}).DrainDnsActivity()
		if strings.Contains(activity, "192.0.2.42") || strings.Contains(activity, `"rewritten":true`) != trusted {
			t.Fatal("wrong activity metadata")
		}
	}
}

func TestDNSRewriteAliasResolvesOnce(t *testing.T) {
	list, _ := compileDNSListFixture(t, `||web.test^$dnsrewrite=target.test
||inline.test^$dnsrewrite=address.test
||address.test^$dnsrewrite=192.0.2.3
||loop.test^$dnsrewrite=loop.test
||api.test^$dnsrewrite=internal.local`)
	list.id = "fixture"
	list.rewriteEnabled = true
	f, err := newDNSFilter(`{"deny":["blocked.test"],"cname":true}`)
	if err != nil {
		t.Fatal(err)
	}
	f.lists = []dnsList{list}
	f.rewrites = true
	ctx := adapter.WithContext(context.Background(), &adapter.InboundContext{InboundType: "tun"})
	calls := 0
	var cached *dns.Msg
	r := filteredDNSRouter{filter: f, DNSRouter: fallbackTestRouter{exchange: func(req *dns.Msg, _ adapter.DNSQueryOptions) (*dns.Msg, error) {
		calls++
		if req.Question[0].Name != "target.test." {
			t.Fatal("unexpected upstream query", req.Question)
		}
		cached = new(dns.Msg).SetReply(req)
		cached.AuthenticatedData = true
		cached.Answer = []dns.RR{&dns.A{Hdr: dns.RR_Header{Name: "target.test.", Rrtype: dns.TypeA, Class: dns.ClassINET}, A: []byte{192, 0, 2, 4}}}
		return cached, nil
	}}}
	for _, async := range []bool{false, true} {
		message := new(dns.Msg).SetQuestion("web.test.", dns.TypeA)
		before := calls
		check := func(answer *dns.Msg, err error) {
			if err != nil || len(answer.Answer) != 2 || answer.Question[0].Name != "web.test." || message.Question[0].Name != "web.test." ||
				answer.Id != message.Id || answer.AuthenticatedData || calls != before+1 || !cached.AuthenticatedData || len(cached.Answer) != 1 {
				t.Fatalf("bad redirect response: %v %v", answer, err)
			}
		}
		if async {
			r.ExchangeAsync(ctx, message, adapter.DNSQueryOptions{}, check)
		} else {
			check(r.Exchange(ctx, message, adapter.DNSQueryOptions{}))
		}
	}
	for _, qtype := range []uint16{dns.TypeCNAME, dns.TypeANY} {
		answer, err := r.Exchange(ctx, new(dns.Msg).SetQuestion("web.test.", qtype), adapter.DNSQueryOptions{})
		if err != nil || len(answer.Answer) != 1 || answer.Answer[0].Header().Rrtype != dns.TypeCNAME {
			t.Fatalf("expected alias only: %v %v", answer, err)
		}
	}
	for name, want := range map[string]int{"inline.test.": dns.RcodeSuccess, "loop.test.": dns.RcodeServerFailure, "api.test.": dns.RcodeServerFailure} {
		answer, err := r.Exchange(ctx, new(dns.Msg).SetQuestion(name, dns.TypeA), adapter.DNSQueryOptions{})
		if err != nil || answer.Rcode != want || want == dns.RcodeSuccess && len(answer.Answer) != 2 {
			t.Fatalf("%s: %v %v", name, answer, err)
		}
	}
	for _, class := range []uint16{dns.ClassCHAOS, dns.ClassANY} {
		msg := new(dns.Msg).SetQuestion("blocked.test.", dns.TypeA)
		msg.Question[0].Qclass = class
		if reply, err := r.Exchange(ctx, msg, adapter.DNSQueryOptions{}); err != nil || len(reply.Answer) != 0 {
			t.Fatal("non-IN bypassed block")
		}
		msg.Question[0].Name = "inline.test."
		if q := r.prepare(ctx, msg, adapter.DNSQueryOptions{}); q.local != nil || q.Rewritten {
			t.Fatal("rewrote non-IN class")
		}
	}
	if calls != 2 {
		t.Fatal("wrong number of upstream exchanges", calls)
	}
}

func TestStandaloneResolverFailure(t *testing.T) {
	f, err := newDNSFilter(`{"standalone":true}`)
	if err != nil {
		t.Fatal(err)
	}
	router := &filteredDNSRouter{filter: f}
	q := dnsFilterQuery{question: dns.Question{Name: "resolver.test.", Qtype: dns.TypeA, Qclass: dns.ClassINET}}
	rejected := &R.RejectedError{Cause: errors.New("profile rule")}
	if _, err := router.finish(context.Background(), q, nil, rejected); err != rejected || f.activity.batch.Failures != 0 {
		t.Fatal("profile rejection counted as resolver failure")
	}
	answer, err := router.finish(context.Background(), q, nil, context.DeadlineExceeded)
	if err != nil || answer.Rcode != dns.RcodeServerFailure || f.activity.batch.Failures != 1 {
		t.Fatalf("expected SERVFAIL with no fallback, got %v, %v", answer, err)
	}
}

func TestDNSFilterCachedAliasAndHistory(t *testing.T) {
	filter, err := newDNSFilter(`{"cname":true,"history":true,"deny":["bad.test","host.test"],"hosts":["host.test"]}`)
	if err != nil {
		t.Fatal(err)
	}
	if filter.decide("host.test", dns.TypeAAAA, -1).Blocked || !filter.decide("host.test", dns.TypeHTTPS, -1).Blocked {
		t.Fatal("hosts exemption not scoped to address questions")
	}
	box := &BoxInstance{dnsFilter: filter}
	router := &filteredDNSRouter{filter: filter}
	ctx := adapter.WithContext(context.Background(), &adapter.InboundContext{InboundType: "mixed", Inbound: "mixed-in"})
	msg := new(dns.Msg).SetQuestion("Start.test.", dns.TypeHTTPS)
	q := router.prepare(ctx, msg, adapter.DNSQueryOptions{})
	originalID := msg.Id
	msg.Id++
	msg.Question[0].Name = "changed.test."
	alias := func(from, to string) dns.RR {
		return &dns.CNAME{Hdr: dns.RR_Header{Name: from, Rrtype: dns.TypeCNAME, Class: dns.ClassINET}, Target: to}
	}
	cached := &dns.Msg{MsgHdr: dns.MsgHdr{AuthenticatedData: true}, Answer: []dns.RR{
		alias("unrelated.test.", "bad.test."), alias("start.test.", "hop.test."), alias("hop.test.", "start.test."),
	}, Extra: []dns.RR{alias("start.test.", "bad.test.")}}
	if got, err := router.finish(ctx, q, cached, nil); err != nil || got != cached {
		t.Fatal("blocked unrelated record or loop", err)
	}
	cached.Answer = append(cached.Answer, alias("HOP.test.", "BAD.test."))
	box.SetDnsHistory(false)
	box.SetDnsHistory(true)
	got, err := router.finish(ctx, q, cached, nil)
	if err != nil || got == cached || len(got.Answer) != 0 || got.AuthenticatedData || got.Id != originalID || got.Question[0].Name != "Start.test." || len(cached.Answer) != 4 {
		t.Fatal("reused mutable request or altered cache", got, err)
	}
	if batch := box.DrainDnsActivity(); batch != `{"total":2,"blocked":1,"dropped":0,"events":[]}` {
		t.Fatal("retained entries across consent change", batch)
	}
	long := &dns.Msg{}
	from := "start.test."
	for i := range 17 {
		to := fmt.Sprintf("hop%d.test.", i)
		long.Answer = append(long.Answer, alias(from, to))
		from = to
	}
	if got, err := router.finish(ctx, q, long, nil); err != nil || got.Rcode != dns.RcodeServerFailure || len(got.Answer) != 0 {
		t.Fatal("returned unchecked chain", got, err)
	}
	q = router.prepare(ctx, msg, adapter.DNSQueryOptions{})
	for range dnsActivityLimit + 1 {
		filter.activity.record(q, "")
	}
	var batch dnsActivityBatch
	if err := json.Unmarshal([]byte(box.DrainDnsActivity()), &batch); err != nil || batch.Dropped != 1 || len(batch.Events) != dnsActivityLimit {
		t.Fatal("wrong history limit or dropped count", err)
	}
}
