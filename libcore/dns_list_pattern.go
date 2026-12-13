package libcore

import "strings"

const (
	dnsListMaxPatterns = 4096
	dnsListMaxPerLabel = 64
	dnsListMaxVariants = 64
)

// Index by the longest whole literal label, even for patterns like tracker.*.
// A star spans zero or more characters, including dots, in a canonical name.
func dnsListPatternLabel(pattern string) string {
	if len(pattern) > 253 || !strings.Contains(pattern, ".") || strings.Count(pattern, "*") > 4 ||
		strings.Contains(pattern, "**") || !validDNSFilterName(strings.ReplaceAll(pattern, "*", "a")) {
		return ""
	}
	var longest string
	for label := range strings.SplitSeq(pattern, ".") {
		if len(label) > len(longest) && !strings.Contains(label, "*") {
			longest = label
		}
	}
	return longest
}

// A repeated label must not multiply the work of matching an entire bucket.
func dnsListHasLabel(name, label string) bool {
	for part := range strings.SplitSeq(name, ".") {
		if part == label {
			return true
		}
	}
	return false
}

type dnsListPattern struct {
	name            string
	types           []byte
	exact, children byte
}

// Choose the earliest possible start and interior literals. A following star
// can absorb any remaining text, so no search ever needs to backtrack.
func (p dnsListPattern) match(name string) byte {
	prefix, rest, _ := strings.Cut(p.name, "*")
	rank := p.exact
	for !strings.HasPrefix(name, prefix) {
		if p.children == 0 {
			return 0
		}
		rank = p.children
		var ok bool
		_, name, ok = strings.Cut(name, ".")
		if !ok {
			return 0
		}
	}
	name = name[len(prefix):]
	for {
		literal, tail, more := strings.Cut(rest, "*")
		if !more {
			if strings.HasSuffix(name, literal) {
				return rank
			}
			return 0
		}
		var found bool
		_, name, found = strings.Cut(name, literal)
		if !found {
			return 0
		}
		rest = tail
	}
}
