package libcore

import (
	"bufio"
	"bytes"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"net/netip"
	"os"
	"path/filepath"
	"slices"
	"sort"
	"strings"
	"unicode/utf8"
)

const (
	dnsListMagic   = "NBD1"
	dnsListHeader  = len(dnsListMagic) + sha256.Size
	dnsListBytes   = 24 << 20
	dnsListEntries = 1_000_000
)

// Greater rank wins; equal ranks retain the first source in policy order.
const (
	dnsBlock byte = iota + 1
	dnsAllow
	dnsImportantBlock
	dnsImportantAllow
)

var errDNSList = errors.New("invalid or oversized DNS filter list")

type dnsListRecord struct {
	name            string
	exact, children byte
}

func parseDNSListLine(line string) []dnsListRecord {
	if i := strings.IndexByte(line, '#'); i > 0 && (line[i-1] == ' ' || line[i-1] == '\t') {
		line = strings.TrimSpace(line[:i])
	}
	if strings.ContainsAny(line, " \t") {
		fields := strings.Fields(line)
		address, err := netip.ParseAddr(fields[0])
		if err != nil || !(address.IsUnspecified() || address.IsLoopback()) {
			return nil
		}
		records := make([]dnsListRecord, 0, len(fields)-1)
		for _, field := range fields[1:] {
			name := dnsFilterName(field)
			if name == "" {
				return nil
			}
			if strings.Contains(name, ".") {
				records = append(records, dnsListRecord{name: name, exact: dnsBlock})
			}
		}
		return records
	}
	// Never turn a conditional rule into an unconditional one. Only anchored
	// AdGuard expressions have the same semantics as the DNS matcher.
	text, exception := strings.CutPrefix(line, "@@")
	text, important := strings.CutSuffix(text, "$important")
	rank := dnsBlock
	if exception {
		rank = dnsAllow
	}
	if important {
		rank += dnsImportantBlock - dnsBlock
	}
	record := dnsListRecord{exact: rank}
	switch {
	case strings.HasPrefix(text, "||") && strings.HasSuffix(text, "^"):
		text, record.children = text[2:len(text)-1], rank
	case len(text) > 2 && strings.HasPrefix(text, "|") && strings.HasSuffix(text, "|"):
		text = text[1 : len(text)-1]
	case exception || important:
		return nil
	case strings.HasPrefix(text, "*."):
		text, record.exact, record.children = text[2:], 0, rank
	}
	record.name = dnsFilterName(text)
	if !strings.Contains(record.name, ".") {
		return nil
	}
	return []dnsListRecord{record}
}

// CompileDnsList publishes only complete snapshots. The sorted records are
// length, two 4-bit ranks (exact and descendants), and canonical ASCII name.
func CompileDnsList(inputPath, outputPath string) (string, error) {
	input, err := os.Open(inputPath)
	if err != nil {
		return "", errors.New("cannot open DNS filter list")
	}
	defer input.Close()
	limited := &io.LimitedReader{R: input, N: dnsListBytes + 1}
	reader := bufio.NewReaderSize(limited, 8192)
	var records []dnsListRecord
	ignored := 0
	for err == nil {
		var raw []byte
		raw, err = reader.ReadSlice('\n')
		if err == bufio.ErrBufferFull {
			// Skip a long cosmetic rule as a whole; never interpret its tail as a domain.
			for err == bufio.ErrBufferFull {
				_, err = reader.ReadSlice('\n')
			}
			ignored++
			continue
		}
		line := strings.TrimSpace(strings.TrimPrefix(string(raw), "\uFEFF"))
		if !utf8.ValidString(line) || strings.ContainsRune(line, '\x00') {
			return "", errDNSList
		}
		if line == "" || line[0] == '#' || line[0] == '!' || strings.HasPrefix(line, "[Adblock") {
			continue
		}
		parsed := parseDNSListLine(line)
		if len(parsed) == 0 {
			ignored++
			continue
		}
		if len(records)+len(parsed) > dnsListEntries {
			return "", errDNSList
		}
		records = append(records, parsed...)
	}
	if err != io.EOF || limited.N == 0 || len(records) == 0 {
		return "", errDNSList
	}
	slices.SortFunc(records, func(a, b dnsListRecord) int { return strings.Compare(a.name, b.name) })
	count, size := 0, dnsListHeader
	for _, record := range records {
		if count > 0 && records[count-1].name == record.name {
			prev := &records[count-1]
			prev.exact = max(prev.exact, record.exact)
			prev.children = max(prev.children, record.children)
			continue
		}
		records[count] = record
		count++
		size += 2 + len(record.name)
	}
	if size > dnsListBytes {
		return "", errDNSList
	}
	data := make([]byte, dnsListHeader, size)
	copy(data, dnsListMagic)
	for _, record := range records[:count] {
		data = append(data, byte(len(record.name)), record.exact<<4|record.children)
		data = append(data, record.name...)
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
	return fmt.Sprintf(`{"accepted":%d,"ignored":%d}`, count, ignored), nil
}

type dnsList struct {
	id      string
	data    []byte
	offsets []uint32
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
	if _, err := io.ReadFull(file, data); err != nil || string(data[:len(dnsListMagic)]) != dnsListMagic {
		return dnsList{}, errDNSList
	}
	sum := sha256.Sum256(data[dnsListHeader:])
	if !bytes.Equal(data[len(dnsListMagic):dnsListHeader], sum[:]) {
		return dnsList{}, errDNSList
	}
	list := dnsList{data: data}
	var previous []byte
	for offset := dnsListHeader; offset < len(data); {
		end := offset + 2 + int(data[offset])
		if end > len(data) || len(list.offsets) >= dnsListEntries {
			return dnsList{}, errDNSList
		}
		ranks := data[offset+1]
		name := data[offset+2 : end]
		if ranks == 0 || ranks>>4 > dnsImportantAllow || ranks&15 > dnsImportantAllow ||
			bytes.Compare(previous, name) >= 0 || bytes.IndexByte(name, '.') < 0 || !validDNSFilterName(string(name)) {
			return dnsList{}, errDNSList
		}
		list.offsets = append(list.offsets, uint32(offset))
		previous, offset = name, end
	}
	return list, nil
}

func (l *dnsList) match(name string) byte {
	var best byte
	for suffix := name; ; {
		index, found := sort.Find(len(l.offsets), func(i int) int {
			offset := l.offsets[i]
			return bytes.Compare([]byte(suffix), l.data[offset+2:offset+2+uint32(l.data[offset])])
		})
		if found {
			ranks := l.data[l.offsets[index]+1]
			if suffix == name {
				best = ranks >> 4
			} else {
				best = max(best, ranks&15)
			}
		}
		_, suffix, _ = strings.Cut(suffix, ".")
		if !strings.Contains(suffix, ".") || best == dnsImportantAllow {
			return best
		}
	}
}
