package libcore

import (
	"encoding/binary"
	"net/netip"
	"slices"
	"strings"

	"github.com/miekg/dns"
)

// Keep the common case to one string per record. A conditional key is the
// canonical name, a NUL (not a DNS name character), then a sorted type set.
type dnsListRecord struct {
	key                 string
	exact, children     byte
	anchored, badfilter bool
}

const (
	dnsListMaxTypes = 16
	dnsListNegated  = 0x80
)

// A type set is a count (high bit means exclusion) and big-endian uint16s.
// Accept either an allowlist or a denylist, never partly parse a mixed set.
func dnsListTypeSet(value string) string {
	var types [dnsListMaxTypes]uint16
	n := 0
	negative := strings.HasPrefix(value, "~")
	for part := range strings.SplitSeq(value, "|") {
		name, negated := strings.CutPrefix(part, "~")
		typ, ok := dns.StringToType[strings.ToUpper(name)]
		if !ok || typ == 0 || negated != negative || n == len(types) {
			return ""
		}
		types[n] = typ
		n++
	}
	slices.Sort(types[:n])
	unique := slices.Compact(types[:n])
	data := make([]byte, 1, 1+2*len(unique))
	data[0] = byte(len(unique))
	if negative {
		data[0] |= dnsListNegated
	}
	for _, typ := range unique {
		data = binary.BigEndian.AppendUint16(data, typ)
	}
	return string(data)
}

func readDNSListTypeSet(data []byte) []byte {
	if len(data) == 0 {
		return nil
	}
	count := int(data[0] &^ dnsListNegated)
	if count == 0 || count > dnsListMaxTypes || 1+2*count > len(data) {
		return nil
	}
	types := data[:1+2*count]
	var last uint16
	for i := 1; i < len(types); i += 2 {
		typ := binary.BigEndian.Uint16(types[i:])
		if typ <= last || dns.TypeToString[typ] == "" {
			return nil
		}
		last = typ
	}
	return types
}

func dnsListTypeMatches(types []byte, qtype uint16) bool {
	if len(types) == 0 {
		return true
	}
	negative := types[0]&dnsListNegated != 0
	for i := 1; i < len(types); i += 2 {
		if binary.BigEndian.Uint16(types[i:]) == qtype {
			return !negative
		}
	}
	return negative
}

// Plain names and hosts are exact; *.name excludes the apex. Only |name|
// (exact) and ||name^ (label suffix) can carry globs, @@ or modifiers.
// Appends the line's records, or none and gives the reason.
func parseDNSListLine(records []dnsListRecord, line string) ([]dnsListRecord, string) {
	if i := strings.IndexByte(line, '#'); i > 0 && (line[i-1] == ' ' || line[i-1] == '\t') {
		line = strings.TrimSpace(line[:i])
	}
	if strings.ContainsAny(line, " \t") {
		fields := strings.Fields(line)
		address, err := netip.ParseAddr(fields[0])
		if err != nil || !(address.IsUnspecified() || address.IsLoopback()) {
			return records, "syntax"
		}
		start := len(records)
		for _, field := range fields[1:] {
			name := dnsFilterName(field)
			if name == "" {
				return records[:start], "syntax"
			}
			if strings.Contains(name, ".") {
				records = append(records, dnsListRecord{key: name, exact: dnsBlock})
			}
		}
		if len(records) == start {
			return records, "syntax"
		}
		return records, ""
	}
	text, exception := strings.CutPrefix(line, "@@")
	text, modifiers, modified := strings.Cut(text, "$")
	var record dnsListRecord
	var types string
	important := false
	if modified {
		for mod := range strings.SplitSeq(modifiers, ",") {
			switch {
			case mod == "important" && !important:
				important = true
			case mod == "badfilter" && !record.badfilter:
				record.badfilter = true
			case strings.HasPrefix(mod, "dnstype=") && types == "":
				types = dnsListTypeSet(mod[len("dnstype="):])
				if types == "" {
					return records, "modifier"
				}
			default:
				// Never turn a conditional block or exception into a broader rule.
				return records, "modifier"
			}
		}
	}
	rank := dnsBlock
	if exception {
		rank = dnsAllow
	}
	if important {
		rank += dnsImportantBlock - dnsBlock
	}
	record.exact = rank
	// A DNS name has no path after it. The separator followed by an end anchor
	// is common in published exceptions, both for a suffix and for an exact name.
	if strings.HasSuffix(text, "^|") && strings.HasPrefix(text, "|") {
		if strings.HasPrefix(text, "||") {
			text = strings.TrimSuffix(text, "|")
		} else {
			text = strings.TrimSuffix(text, "^|") + "|"
		}
	}
	switch {
	case strings.HasPrefix(text, "||") && strings.HasSuffix(text, "^"):
		text, record.children, record.anchored = text[2:len(text)-1], rank, true
	case len(text) > 2 && strings.HasPrefix(text, "|") && strings.HasSuffix(text, "|"):
		text, record.anchored = text[1:len(text)-1], true
	case exception || modified:
		return records, "syntax"
	case strings.HasPrefix(text, "*."):
		text, record.exact, record.children = text[2:], 0, rank
	}
	if strings.Contains(text, "*") {
		record.key = strings.ToLower(strings.TrimSuffix(text, "."))
		if !record.anchored || dnsListPatternLabel(record.key) == "" {
			return records, "pattern"
		}
	} else {
		record.key = dnsFilterName(text)
		if !strings.Contains(record.key, ".") {
			return records, "syntax"
		}
	}
	if types != "" {
		record.key += "\x00" + types
	}
	return append(records, record), ""
}

// Resolve badfilter within one name and type set before merging priorities.
// Anchored exact rules are distinct from plain names and hosts entries.
func mergeDNSListRecords(group []dnsListRecord, reasons map[string]int) dnsListRecord {
	var disabled, present [dnsImportantAllow + 1][dnsImportantAllow + 1]bool
	for _, record := range group {
		if record.badfilter {
			disabled[record.exact][record.children] = true
		} else if record.anchored {
			present[record.exact][record.children] = true
		}
	}
	merged := dnsListRecord{key: group[0].key}
	for _, record := range group {
		if record.badfilter {
			if !present[record.exact][record.children] {
				reasons["modifier"]++
			}
			continue
		}
		if record.anchored && disabled[record.exact][record.children] {
			reasons["disabled"]++
			continue
		}
		merged.exact = max(merged.exact, record.exact)
		merged.children = max(merged.children, record.children)
	}
	return merged
}
