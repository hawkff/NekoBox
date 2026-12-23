package libcore

import (
	"errors"
	"fmt"
	"io"
	"strings"

	"github.com/oschwald/maxminddb-golang"
)

// CheckRuleSet reads the whole database at candidate, one to replace current, both a geosite.db or both a
// geoip.db. It fails when the file is damaged, or lacks one of lists (one a line) that current has: a
// missing list stops the core from starting.
func CheckRuleSet(isGeosite bool, candidate, current, lists string) error {
	read := geoipLists
	if isGeosite {
		read = geositeLists
	}
	fresh, err := read(candidate, true)
	if err != nil {
		return err
	}
	if len(fresh) == 0 {
		return errors.New("the database holds no lists")
	}
	// Without a readable current file there is nothing to lose.
	old, err := read(current, false)
	if err != nil {
		return nil
	}
	has := func(names map[string]bool, name string) bool {
		return names[name] || isGeosite && names["category-"+name]
	}
	for _, name := range strings.Fields(strings.ToLower(lists)) {
		if has(old, name) && !has(fresh, name) {
			return fmt.Errorf("the database lacks the list %s, which your rules use", name)
		}
	}
	return nil
}

// geositeLists returns the names of the lists; with whole, each has been read.
func geositeLists(path string, whole bool) (map[string]bool, error) {
	g := new(geosite)
	if err := g.Open(path); err != nil {
		return nil, err
	}
	defer g.geositeReader.Upstream().(io.Closer).Close()
	names := make(map[string]bool, len(g.codes))
	for _, code := range g.codes {
		if whole {
			if _, err := g.geositeReader.Read(code); err != nil {
				return nil, fmt.Errorf("list %s: %w", code, err)
			}
		}
		names[code] = true
	}
	return names, nil
}

// geoipLists has to walk the whole database either way: it has no index of countries.
func geoipLists(path string, _ bool) (map[string]bool, error) {
	reader, err := maxminddb.Open(path)
	if err != nil {
		return nil, err
	}
	defer reader.Close()
	names := make(map[string]bool)
	networks := reader.Networks(maxminddb.SkipAliasedNetworks)
	for networks.Next() {
		var country string
		if _, err := networks.Network(&country); err != nil {
			return nil, err
		}
		names[country] = true
	}
	return names, networks.Err()
}
