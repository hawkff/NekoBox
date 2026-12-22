package libcore

import (
	"bufio"
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"slices"
	"sort"
	"strings"
	"unicode/utf8"
)

const (
	dnsListMagic    = "NBD1"
	dnsListExtended = "NBD2"
	dnsListAdvanced = "NBD3"
	dnsListTyped    = 0x80
	dnsListHeader   = len(dnsListMagic) + sha256.Size
	dnsListBytes    = 24 << 20
	dnsListEntries  = 1_000_000
)

// Greater rank wins; equal ranks retain the first source in policy order.
const (
	dnsBlock byte = iota + 1
	dnsAllow
	dnsImportantBlock
	dnsImportantAllow
)

var errDNSList = errors.New("invalid or oversized DNS filter list")

type dnsListCounts struct {
	Accepted int            `json:"accepted"`
	Ignored  int            `json:"ignored"`
	Reasons  map[string]int `json:"reasons,omitempty"`
	Rewrites int            `json:"rewrites,omitempty"`
}

// Enforce the same fan-out limits on import and snapshot load.
type dnsListLimits struct {
	variants, patterns int
	buckets            map[string]int
}

func (l *dnsListLimits) accept(sameName bool, label string) bool {
	if !sameName {
		l.variants = 0
	}
	l.variants++
	if label == "" {
		return l.variants <= dnsListMaxVariants
	}
	if l.buckets == nil {
		l.buckets = make(map[string]int)
	}
	if l.patterns >= dnsListMaxPatterns || l.buckets[label] >= dnsListMaxPerLabel {
		return false
	}
	l.patterns++
	l.buckets[label]++
	return true
}

// CompileDnsList publishes only complete snapshots. NBD1 records are length,
// exact/descendant rank nibbles and canonical ASCII name. NBD2 also allows '*'
// and uses the high rank bit to signal a type set immediately after the name.
// NBD3 appends a zero name length followed by newline-separated DNS rules.
func CompileDnsList(inputPath, outputPath string) (string, error) {
	input, err := os.Open(inputPath)
	if err != nil {
		return "", errors.New("cannot open DNS filter list")
	}
	defer input.Close()
	limited := &io.LimitedReader{R: input, N: dnsListBytes + 1}
	reader := bufio.NewReaderSize(limited, 8192)
	var records []dnsListRecord
	var advanced dnsExtendedBuilder
	counts := dnsListCounts{Reasons: make(map[string]int)}
	for err == nil {
		var raw []byte
		raw, err = reader.ReadSlice('\n')
		if err == bufio.ErrBufferFull {
			// Skip the whole rule; never interpret its tail as a domain.
			reason := "length"
			if bytes.HasPrefix(bytes.TrimSpace(bytes.TrimPrefix(raw, []byte("\uFEFF"))), []byte("@@")) {
				reason = "exception"
			}
			for err == bufio.ErrBufferFull {
				_, err = reader.ReadSlice('\n')
			}
			counts.Reasons[reason]++
			continue
		}
		line := strings.TrimSpace(strings.TrimPrefix(string(raw), "\uFEFF"))
		if !utf8.ValidString(line) || strings.ContainsRune(line, '\x00') {
			return "", errDNSList
		}
		if line == "" || line[0] == '#' || line[0] == '!' || strings.HasPrefix(line, "[Adblock") {
			continue
		}
		var reason string
		records, reason = parseDNSListLine(records, line)
		if reason != "" && isDNSExtendedLine(line) {
			var limitErr error
			reason, limitErr = advanced.add(line)
			if limitErr != nil {
				return "", limitErr
			}
		}
		if reason != "" {
			if strings.HasPrefix(line, "@@") {
				reason = "exception"
			}
			counts.Reasons[reason]++
			continue
		}
		if len(records) > dnsListEntries {
			return "", errDNSList
		}
	}
	if err != io.EOF || limited.N == 0 || len(records)+len(advanced.lines) > dnsListEntries {
		return "", errDNSList
	}
	slices.SortFunc(records, func(a, b dnsListRecord) int { return strings.Compare(a.key, b.key) })
	size := dnsListHeader
	var limits dnsListLimits
	var previous string
	for i := 0; i < len(records); {
		end := i + 1
		for end < len(records) && records[end].key == records[i].key {
			end++
		}
		record := mergeDNSListRecords(records[i:end], counts.Reasons)
		i = end
		if record.exact == 0 && record.children == 0 {
			continue
		}
		name, _, _ := strings.Cut(record.key, "\x00")
		var label string
		if strings.Contains(name, "*") {
			label = dnsListPatternLabel(name)
		}
		if !limits.accept(name == previous, label) {
			// Do not publish a partial update if it would drop an exception.
			if record.exact == dnsAllow || record.exact == dnsImportantAllow || record.children == dnsAllow || record.children == dnsImportantAllow {
				return "", errDNSList
			}
			counts.Reasons["pattern"]++
			continue
		}
		previous = name
		records[counts.Accepted] = record
		counts.Accepted++
		size += 2 + len(record.key)
		if strings.IndexByte(record.key, 0) >= 0 {
			size-- // The in-memory key separator is not stored.
		}
	}
	compact := counts.Accepted
	clear(records[compact:]) // Let go of the names merged away.
	extra := advanced.snapshot(&counts)
	if len(extra) > 0 {
		size += 1 + len(extra)
	}
	if size > dnsListBytes || counts.Accepted == 0 {
		return "", errDNSList
	}
	data := make([]byte, dnsListHeader, size)
	copy(data, dnsListMagic)
	for _, record := range records[:compact] {
		name, types, typed := strings.Cut(record.key, "\x00")
		ranks := record.exact<<4 | record.children
		if typed {
			ranks |= dnsListTyped
		}
		if typed || strings.Contains(name, "*") {
			copy(data, dnsListExtended)
		}
		data = append(data, byte(len(name)), ranks)
		data = append(data, name...)
		data = append(data, types...)
	}
	if len(extra) > 0 {
		copy(data, dnsListAdvanced)
		data = append(data, 0)
		data = append(data, extra...)
	}
	sum := sha256.Sum256(data[dnsListHeader:])
	copy(data[len(dnsListMagic):], sum[:])
	stage, err := os.CreateTemp(filepath.Dir(outputPath), ".dns-list-*")
	if err != nil {
		return "", errors.New("cannot create DNS filter snapshot")
	}
	defer os.Remove(stage.Name())
	_, err = stage.Write(data)
	if closeErr := stage.Close(); err != nil || closeErr != nil || os.Rename(stage.Name(), outputPath) != nil {
		return "", errors.New("cannot save DNS filter snapshot")
	}
	for _, count := range counts.Reasons {
		counts.Ignored += count
	}
	result, err := json.Marshal(counts)
	return string(result), err
}

type dnsList struct {
	id             string
	data           []byte
	offsets        []uint32
	patterns       map[string][]dnsListPattern
	extended       *dnsExtended
	rewriteEnabled bool
}

func readDNSList(path string, remaining int) (dnsList, error) {
	file, err := os.Open(path)
	if err != nil {
		return dnsList{}, errors.New("DNS filter snapshot unavailable")
	}
	defer file.Close()
	stat, err := file.Stat()
	if err != nil || !stat.Mode().IsRegular() || stat.Size() <= int64(dnsListHeader) || stat.Size() > int64(min(remaining, dnsListBytes)) {
		return dnsList{}, errDNSList
	}
	data := make([]byte, stat.Size())
	if _, err := io.ReadFull(file, data); err != nil {
		return dnsList{}, errDNSList
	}
	magic := string(data[:len(dnsListMagic)])
	if magic != dnsListMagic && magic != dnsListExtended && magic != dnsListAdvanced {
		return dnsList{}, errDNSList
	}
	sum := sha256.Sum256(data[dnsListHeader:])
	if !bytes.Equal(data[len(dnsListMagic):dnsListHeader], sum[:]) {
		return dnsList{}, errDNSList
	}
	// A low guess of the names in it: most take fewer than 30 bytes, and the slice still grows.
	list := dnsList{data: data, offsets: make([]uint32, 0, len(data)/32)}
	var limits dnsListLimits
	var previous, previousTypes []byte
	for offset := dnsListHeader; offset < len(data); {
		if magic == dnsListAdvanced && data[offset] == 0 {
			list.extended, err = readDNSExtended(data[offset+1:], dnsListEntries-len(list.offsets)-limits.patterns)
			if err != nil {
				return dnsList{}, errDNSList
			}
			return list, nil
		}
		end := offset + 2 + int(data[offset])
		if end > len(data) || len(list.offsets)+limits.patterns >= dnsListEntries {
			return dnsList{}, errDNSList
		}
		ranks := data[offset+1]
		name := data[offset+2 : end]
		var types []byte
		if ranks&dnsListTyped != 0 {
			types = readDNSListTypeSet(data[end:])
			if magic == dnsListMagic || types == nil {
				return dnsList{}, errDNSList
			}
			ranks &^= dnsListTyped
			end += len(types)
		}
		order := bytes.Compare(previous, name)
		if ranks == 0 || ranks>>4 > dnsImportantAllow || ranks&15 > dnsImportantAllow ||
			order > 0 || order == 0 && bytes.Compare(previousTypes, types) >= 0 || bytes.IndexByte(name, '.') < 0 {
			return dnsList{}, errDNSList
		}
		if bytes.IndexByte(name, '*') >= 0 {
			pattern := string(name)
			label := dnsListPatternLabel(pattern)
			if magic == dnsListMagic || label == "" || ranks>>4 < ranks&15 || !limits.accept(order == 0, label) {
				return dnsList{}, errDNSList
			}
			if list.patterns == nil {
				list.patterns = make(map[string][]dnsListPattern)
			}
			list.patterns[label] = append(list.patterns[label], dnsListPattern{pattern, types, ranks >> 4, ranks & 15})
		} else {
			if !validDNSFilterName(name) || !limits.accept(order == 0, "") {
				return dnsList{}, errDNSList
			}
			list.offsets = append(list.offsets, uint32(offset))
		}
		previous, previousTypes, offset = name, types, end
	}
	if magic == dnsListAdvanced {
		return dnsList{}, errDNSList
	}
	return list, nil
}

// matchQuery expects a canonical DNS name and returns the winning pattern
// without any modifier values. Rewrites never participate in block decisions.
func (l *dnsList) matchQuery(name string, qtype uint16) (best byte, matched string) {
	if len(name) > 253 {
		return 0, ""
	}
	nameBytes := []byte(name)
	for suffix := name; ; {
		key := nameBytes[len(name)-len(suffix):]
		index, found := sort.Find(len(l.offsets), func(i int) int {
			offset := l.offsets[i]
			return bytes.Compare(key, l.data[offset+2:offset+2+uint32(l.data[offset])])
		})
		if found {
			for _, offset := range l.offsets[index:] {
				end := offset + 2 + uint32(l.data[offset])
				if string(l.data[offset+2:end]) != suffix {
					break
				}
				ranks := l.data[offset+1]
				if ranks&dnsListTyped != 0 {
					count := uint32(l.data[end] &^ dnsListNegated)
					if !dnsListTypeMatches(l.data[end:end+1+2*count], qtype) {
						continue
					}
					ranks &^= dnsListTyped
				}
				rank := ranks >> 4
				if suffix != name {
					rank = ranks & 15
				}
				if rank > best {
					best, matched = rank, suffix
				}
			}
		}
		_, suffix, _ = strings.Cut(suffix, ".")
		if !strings.Contains(suffix, ".") || best == dnsImportantAllow {
			break
		}
	}
	if best != dnsImportantAllow && l.extended != nil && l.extended.normal != nil {
		if rank, pattern := l.extended.match(name, qtype); rank > best {
			best, matched = rank, pattern
		}
	}
	if len(l.patterns) == 0 || best == dnsImportantAllow {
		return best, matched
	}
	for tail := name; tail != ""; {
		var label string
		label, tail, _ = strings.Cut(tail, ".")
		bucket := l.patterns[label]
		if len(bucket) == 0 || dnsListHasLabel(tail, label) {
			continue
		}
		for _, pattern := range bucket {
			if pattern.exact <= best || !dnsListTypeMatches(pattern.types, qtype) {
				continue
			}
			if rank := pattern.match(name); rank > best {
				best, matched = rank, pattern.name
			}
		}
	}
	return best, matched
}
