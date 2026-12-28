package libcore

import (
	"os"
	"path/filepath"
	"testing"
)

func TestBundledAssetRechecksOwnershipAfterUnpacking(t *testing.T) {
	saved := internalAssetsPath
	internalAssetsPath = t.TempDir()
	t.Cleanup(func() { internalAssetsPath = saved })

	for _, concurrent := range []string{"Custom", "3", ""} {
		t.Run("replacement="+concurrent, func(t *testing.T) {
			dir := t.TempDir()
			path, marker := filepath.Join(dir, geositeDat), filepath.Join(dir, geositeVersion)
			write := func(name, value string) {
				t.Helper()
				if err := os.WriteFile(name, []byte(value), 0o600); err != nil {
					t.Fatal(err)
				}
			}
			write(path, "old")
			write(marker, "1")
			write(path+".bundle.tmp", "interrupted")
			err := installBundledAsset(path, marker, "2", true, func(staged string) error {
				if _, err := os.Stat(staged); !os.IsNotExist(err) {
					t.Fatal("stale staging file")
				}
				if concurrent != "" {
					write(marker, concurrent)
					write(path, "replacement")
				}
				return os.WriteFile(staged, []byte("bundled"), 0o600)
			})
			if err != nil {
				t.Fatal(err)
			}
			want, version := "replacement", concurrent
			if concurrent == "" {
				want, version = "bundled", "2"
			}
			for name, expected := range map[string]string{path: want, marker: version} {
				if b, err := os.ReadFile(name); err != nil || string(b) != expected {
					t.Fatalf("%s = %q, %v; want %q", name, b, err, expected)
				}
			}
			if files, err := os.ReadDir(dir); err != nil || len(files) != 2 {
				t.Fatalf("staging files left behind: %v, %v", files, err)
			}
		})
	}
}
