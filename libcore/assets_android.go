//go:build android

package libcore

import (
	"bufio"
	"fmt"
	"io"
	"log"
	"os"
	"path/filepath"

	"github.com/sagernet/gomobile/asset"
	"github.com/sagernet/sing-box/option"
)

// The first preview may run before :bg has unpacked its assets, or a custom
// geosite database may omit the built-in ad category. Don't overwrite either.
func bundledAdRules() ([]option.HeadlessRule, error) {
	dir, err := os.MkdirTemp(filepath.Dir(geoipCacheDir), "dns-baseline-")
	if err != nil {
		return nil, err
	}
	defer os.RemoveAll(dir)
	path := filepath.Join(dir, geositeDat)
	if err = extractArchive(apkAssetPrefixSingBox+geositeDat+".xz", path); err != nil {
		return nil, err
	}
	g := new(geosite)
	if err = g.Open(path); err != nil {
		return nil, err
	}
	defer g.geositeReader.Upstream().(io.Closer).Close()
	return g.Rules("category-ads-all")
}

func extractAssets() {
	// Builds before 2.0.0 unpacked a web dashboard here.
	_ = os.RemoveAll(internalAssetsPath + "yacd")
	_ = os.Remove(internalAssetsPath + "yacd.version.txt")
	useOfficialAssets := appPlatform.UseOfficialAssets()
	for _, name := range []string{geoipDat, geositeDat} {
		if err := extractAssetName(name, useOfficialAssets); err != nil {
			log.Println("Extract", name, "failed:", err)
		}
	}
}

// extractAssetName copies a rule database out of the APK into the external assets directory, where
// other sources may replace it.
func extractAssetName(name string, useOfficialAssets bool) error {
	version := geositeVersion
	if name == geoipDat {
		version = geoipVersion
	}
	b, err := readAsset(apkAssetPrefixSingBox + version)
	if err != nil {
		return fmt.Errorf("read version in assets: %v", err)
	}
	return installBundledAsset(externalAssetsPath+name, externalAssetsPath+version, string(b), useOfficialAssets, func(path string) error {
		return extractArchive(apkAssetPrefixSingBox+name+".xz", path)
	})
}

func readAsset(name string) ([]byte, error) {
	f, err := asset.Open(name)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	return io.ReadAll(f)
}

// Both callers supply a private staging path, never the installed database.
func extractArchive(name, path string) error {
	i, err := asset.Open(name)
	if err != nil {
		return err
	}
	defer i.Close()
	o, err := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	err = unpackXZ(o, bufio.NewReader(i))
	if closeErr := o.Close(); err == nil {
		err = closeErr
	}
	return err
}
