package libcore

import (
	"bytes"
	"os"
	"path/filepath"
	"testing"

	geosites "github.com/sagernet/sing-box/common/geosite"
)

func TestCheckRuleSet(t *testing.T) {
	dir := t.TempDir()
	write := func(name string, codes ...string) string {
		lists := make(map[string][]geosites.Item)
		for _, code := range codes {
			lists[code] = []geosites.Item{{Type: geosites.RuleTypeDomainSuffix, Value: code + ".example"}}
		}
		var buffer bytes.Buffer
		if err := geosites.Write(&buffer, lists); err != nil {
			t.Fatal(err)
		}
		path := filepath.Join(dir, name)
		if err := os.WriteFile(path, buffer.Bytes(), 0o600); err != nil {
			t.Fatal(err)
		}
		return path
	}
	current := write("current", "google", "ru", "old")
	fresh := write("fresh", "google", "category-ru")
	whole, err := os.ReadFile(fresh)
	if err != nil {
		t.Fatal(err)
	}
	cut := filepath.Join(dir, "cut")
	if err := os.WriteFile(cut, whole[:len(whole)-4], 0o600); err != nil {
		t.Fatal(err)
	}
	missing := filepath.Join(dir, "missing")
	for _, tc := range []struct {
		name, candidate, current, lists string
		ok                              bool
	}{
		{"lists in use stay", fresh, current, "Google\nru", true},
		{"a list in use goes", fresh, current, "google\nold", false},
		{"a list neither has", fresh, current, "never", true},
		{"nothing to replace", fresh, missing, "old", true},
		{"cut short", cut, current, "", false},
		{"no file", missing, current, "", false},
		{"no lists", write("empty"), current, "", false},
	} {
		if err := CheckRuleSet(true, tc.candidate, tc.current, tc.lists); (err == nil) != tc.ok {
			t.Errorf("%s: %v", tc.name, err)
		}
	}
	if CheckRuleSet(false, fresh, missing, "") == nil {
		t.Error("a geosite database passed as geoip")
	}
}

func TestCheckRuleSetReadsTheBundledGeoIP(t *testing.T) {
	db := filepath.Join(t.TempDir(), geoipDat)
	if err := Unxz(filepath.Join("..", "app", "src", "main", "assets", "sing-box", geoipDat+".xz"), db); err != nil {
		t.Skip("bundled database missing:", err)
	}
	if err := CheckRuleSet(false, db, db, "ru\ncn"); err != nil {
		t.Fatal(err)
	}
	names, err := geoipLists(db, true)
	if err != nil || !names["ru"] || names["nowhere"] {
		t.Fatalf("%d countries, %v", len(names), err)
	}
}
