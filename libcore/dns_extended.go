package libcore

import (
	"regexp/syntax"
	"slices"
	"strings"

	"github.com/AdguardTeam/urlfilter"
	"github.com/AdguardTeam/urlfilter/filterlist"
	"github.com/AdguardTeam/urlfilter/rules"
)

const (
	dnsExtendedBytes     = 128 << 10
	dnsExtendedRules     = 1024
	dnsExtendedLineBytes = 1024
	dnsExtendedRegexps   = 256
	dnsRegexpLimit       = 512
	dnsExtendedCost      = 8192
)

type dnsExtended struct {
	normal, rewrites *urlfilter.DNSEngine
	responses        map[string]dnsRewriteResponse
}

type dnsExtendedLine struct {
	text     string
	matcher  string
	response *dnsRewriteResponse
}

type dnsExtendedBuilder struct {
	lines                       []dnsExtendedLine
	disabled                    map[string]int
	bytes, count, regexps, cost int
	attempts                    int
}

func isDNSExtendedLine(line string) bool {
	text := strings.TrimPrefix(line, "@@")
	if strings.HasPrefix(text, "/") || strings.HasPrefix(text, "*$") || strings.HasPrefix(text, "$") {
		return true
	}
	pattern, options, _ := strings.Cut(text, "$")
	return dnsPartialMask(pattern) || strings.HasPrefix(pattern, "|") && (strings.Contains(options, "denyallow=") || strings.Contains(options, "dnsrewrite"))
}

// Keep explicit partial hostname masks on the broader engine. Never convert a
// prefix like ||ads. to an exact domain, or treat a plain hosts entry as a substring.
func dnsPartialMask(pattern string) bool {
	if len(pattern) < 4 || len(pattern) > 256 || !strings.Contains(pattern, ".") || strings.Count(pattern, "*") > 4 || strings.Contains(pattern, "**") {
		return false
	}
	start := strings.TrimPrefix(strings.TrimPrefix(pattern, "|"), "|")
	name := strings.TrimSuffix(strings.TrimSuffix(start, "|"), "^")
	if (start == pattern && name == start) || (start != pattern && (strings.HasSuffix(start, "|") || strings.HasPrefix(pattern, "||") && strings.HasSuffix(start, "^"))) {
		return false
	}
	if len(strings.Trim(name, ".*")) < 2 {
		return false
	}
	for i := range len(name) {
		c := name[i]
		if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-' || c == '_' || c == '.' || c == '*') {
			return false
		}
	}
	return true
}

// The engine compiles lazily. Budget the expanded expression before any counted
// repetitions are expanded, including nested groups and character classes.
func dnsRegexpCost(re *syntax.Regexp) int {
	cost := 1 + len(re.Rune)
	for _, sub := range re.Sub {
		cost += dnsRegexpCost(sub)
		if cost > dnsRegexpLimit {
			return dnsRegexpLimit + 1
		}
	}
	if re.Op == syntax.OpRepeat {
		cost *= max(re.Min+1, re.Max)
	}
	return cost
}

func dnsRegexEnd(body string) int {
	for i := 0; i < len(body); i++ {
		switch body[i] {
		case '\\':
			i++
		case '/':
			return i
		}
	}
	return -1
}

func dnsExtendedPattern(text string) (pattern, options string, cost int) {
	if body, regex := strings.CutPrefix(text, "/"); regex {
		end := dnsRegexEnd(body)
		if end <= 0 || end > dnsRegexpLimit {
			return "", "", 0
		}
		body, tail := body[:end], body[end+1:]
		if strings.Contains(body, `\p`) || strings.Contains(body, `\P`) {
			return "", "", 0
		}
		if tail != "" {
			// A trailing slash makes urlfilter treat the options as regex text.
			if strings.HasSuffix(tail, "/") {
				return "", "", 0
			}
			var found bool
			options, found = strings.CutPrefix(tail, "$")
			if !found || options == "" {
				return "", "", 0
			}
		}
		re, err := syntax.Parse("(?i)"+body, syntax.Perl)
		if err != nil {
			return "", "", 0
		}
		return "/" + body + "/", options, dnsRegexpCost(re)
	}
	pattern, options, _ = strings.Cut(text, "$")
	if strings.HasSuffix(text, "$") {
		return "", "", 0
	}
	if dnsPartialMask(pattern) {
		return strings.ToLower(pattern), options, 0
	}
	if pattern == "" || pattern == "*" {
		return "*", options, 0
	}
	if !strings.HasPrefix(pattern, "|") {
		return "", "", 0
	}
	parsed, reason := parseDNSListLine(nil, pattern)
	if reason != "" || len(parsed) != 1 || !parsed[0].anchored {
		return "", "", 0
	}
	if parsed[0].children != 0 {
		return "||" + parsed[0].key + "^", options, 0
	}
	return "|" + parsed[0].key + "|", options, 0
}

// IsHostLevelNetworkRule alone also permits client, response and some browser
// conditions. Admit only modifiers that can be evaluated from a DNS question.
func dnsExtendedOptions(options string, exception bool) (suffix string, badfilter, ok bool) {
	if options == "" {
		return "", false, true
	}
	options = strings.ReplaceAll(options, `\,`, "\x00")
	if strings.ContainsAny(options, `$\`) {
		return "", false, false
	}
	var mods, seen []string
	for mod := range strings.SplitSeq(options, ",") {
		key, value, assigned := strings.Cut(mod, "=")
		if slices.Contains(seen, key) {
			return "", false, false
		}
		seen = append(seen, key)
		switch key {
		case "badfilter", "important":
			if assigned {
				return "", false, false
			}
			if key == "badfilter" {
				badfilter = true
				continue
			}
		case "dnstype", "denyallow":
			value = strings.ToLower(value)
			parts := strings.Split(value, "|")
			if key == "dnstype" {
				if dnsListTypeSet(value) == "" {
					return "", false, false
				}
			} else {
				for _, name := range parts {
					if !validDNSFilterName(strings.TrimSuffix(name, ".*")) {
						return "", false, false
					}
				}
			}
			slices.Sort(parts)
			mod = key + "=" + strings.Join(slices.Compact(parts), "|")
		case "dnsrewrite":
			if value == "" && (!exception || assigned) {
				return "", false, false
			}
			mod = strings.ReplaceAll(mod, "\x00", `\,`)
		default:
			return "", false, false
		}
		mods = append(mods, mod)
	}
	if len(mods) != 0 {
		slices.Sort(mods)
		suffix = "$" + strings.Join(mods, ",")
	}
	return suffix, badfilter, true
}

func (b *dnsExtendedBuilder) add(line string) (reason string, err error) {
	// Never propagate parser diagnostics (which include the input rule).
	defer func() {
		if recover() != nil {
			reason, err = "", errDNSList
		}
	}()
	if len(line) > dnsExtendedLineBytes {
		return "length", nil
	}
	for _, c := range line {
		if c < ' ' || c > '~' || c == '#' {
			return "syntax", nil
		}
	}
	// Bound parsing work even for a list of entirely invalid expressions.
	b.attempts++
	if b.attempts > 8192 {
		return "", errDNSList
	}
	text, exception := strings.CutPrefix(line, "@@")
	pattern, options, cost := dnsExtendedPattern(text)
	if pattern == "" || cost > dnsRegexpLimit {
		return "pattern", nil
	}
	suffix, badfilter, ok := dnsExtendedOptions(options, exception)
	if !ok {
		return "modifier", nil
	}
	text = pattern + suffix
	if exception {
		text = "@@" + text
	}
	if len(text) > dnsExtendedLineBytes {
		return "length", nil
	}
	matcher := strings.TrimSuffix(text, suffix) + dnsMatcherSuffix(suffix)
	r, parseErr := rules.NewRule(matcher, 1)
	nr, ok := r.(*rules.NetworkRule)
	if parseErr != nil || !ok || nr.Text() != matcher || !nr.IsHostLevelNetworkRule() || nr.IsRegexRule() != (cost > 0) {
		return "modifier", nil
	}
	entry := dnsExtendedLine{text: text, matcher: matcher}
	if nr.DNSRewrite != nil {
		entry.response = dnsRewriteFromRule(nr.DNSRewrite, suffix)
		if entry.response == nil {
			return "modifier", nil
		}
	}
	b.count++
	b.bytes += len(text) + 1
	if cost > 0 {
		b.regexps++
		b.cost += cost
	}
	if b.bytes > dnsExtendedBytes || b.count > dnsExtendedRules || b.regexps > dnsExtendedRegexps || b.cost > dnsExtendedCost {
		// Never publish a partial update that could have dropped an exception.
		return "", errDNSList
	}
	// Resolve badfilter within this list. urlfilter's network badfilter
	// comparison does not distinguish dnstype, denyallow or rewrite values.
	if badfilter {
		if b.disabled == nil {
			b.disabled = make(map[string]int)
		}
		b.disabled[text]++
	} else {
		b.lines = append(b.lines, entry)
	}
	return "", nil
}

func (b *dnsExtendedBuilder) snapshot(counts *dnsListCounts) string {
	var lines []string
	seen := make(map[string]bool)
	for _, entry := range b.lines {
		if _, disabled := b.disabled[entry.text]; disabled {
			counts.Reasons["disabled"]++
			b.disabled[entry.text] = 0
			continue
		}
		if !seen[entry.text] {
			seen[entry.text] = true
			lines = append(lines, entry.text)
			if entry.response != nil && !strings.HasPrefix(entry.text, "@@") {
				counts.Rewrites++
			}
		}
	}
	for _, n := range b.disabled {
		if n != 0 {
			counts.Reasons["modifier"] += n
		}
	}
	counts.Accepted += len(lines)
	return strings.Join(lines, "\n")
}

func readDNSExtended(data []byte, remaining int) (extended *dnsExtended, err error) {
	defer func() {
		if recover() != nil {
			extended, err = nil, errDNSList
		}
	}()
	if len(data) == 0 || len(data) >= dnsExtendedBytes {
		return nil, errDNSList
	}
	var b dnsExtendedBuilder
	raw := string(data)
	for line := range strings.SplitSeq(raw, "\n") {
		if !isDNSExtendedLine(line) || len(b.lines) >= remaining {
			return nil, errDNSList
		}
		if reason, err := b.add(line); err != nil || reason != "" || b.disabled != nil {
			return nil, errDNSList
		}
	}
	// Only canonical, unique rules can be emitted by the compiler.
	if b.snapshot(&dnsListCounts{}) != raw {
		return nil, errDNSList
	}
	extended = &dnsExtended{}
	var normal, rewrites []string
	for _, entry := range b.lines {
		text := entry.matcher
		// Disable urlfilter's heuristic literal shortcut for regexes: a
		// literal from one branch of an alternation need not occur in another.
		if strings.HasPrefix(text, "/") || strings.HasPrefix(text, "@@/") {
			text = strings.Replace(text, "/", "/(?i)", 1)
		}
		if entry.response == nil {
			normal = append(normal, text)
		} else {
			if extended.responses == nil {
				extended.responses = make(map[string]dnsRewriteResponse)
			}
			entry.response.order = len(rewrites)
			extended.responses[text] = *entry.response
			rewrites = append(rewrites, text)
		}
	}
	extended.normal, err = dnsExtendedEngine(normal)
	if err != nil {
		return nil, err
	}
	extended.rewrites, err = dnsExtendedEngine(rewrites)
	return extended, err
}

func dnsExtendedEngine(lines []string) (*urlfilter.DNSEngine, error) {
	if len(lines) == 0 {
		return nil, nil
	}
	list := filterlist.NewString(&filterlist.StringConfig{ID: 1, RulesText: strings.Join(lines, "\n"), IgnoreCosmetic: true})
	storage, err := filterlist.NewRuleStorage([]filterlist.Interface{list})
	if err != nil {
		return nil, errDNSList
	}
	engine := urlfilter.NewDNSEngine(storage)
	if engine.RulesCount() != uint64(len(lines)) {
		return nil, errDNSList
	}
	return engine, nil
}

func dnsMatchedPattern(rule *rules.NetworkRule) string {
	text := strings.TrimPrefix(rule.Text(), "@@")
	if body, regex := strings.CutPrefix(text, "/(?i)"); regex {
		if end := dnsRegexEnd(body); end >= 0 {
			return "/" + body[:end+1]
		}
		return ""
	}
	pattern, _, _ := strings.Cut(text, "$")
	return pattern
}

func (e *dnsExtended) match(name string, qtype uint16) (byte, string) {
	var result urlfilter.DNSResult
	e.normal.MatchRequestInto(&urlfilter.DNSRequest{Hostname: name, DNSType: qtype}, &result)
	rule := result.NetworkRule
	if rule == nil {
		return 0, ""
	}
	rank := dnsBlock
	if rule.Whitelist {
		rank = dnsAllow
	}
	if rule.IsOptionEnabled(rules.OptionImportant) {
		rank += dnsImportantBlock - dnsBlock
	}
	return rank, dnsMatchedPattern(rule)
}
