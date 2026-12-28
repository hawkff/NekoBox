package libcore

import (
	"os"
	"path/filepath"
	"strconv"
	"sync"

	"golang.org/x/sys/unix"
)

const (
	geoipDat       = "geoip.db"
	geositeDat     = "geosite.db"
	geoipVersion   = "geoip.version.txt"
	geositeVersion = "geosite.version.txt"
)

const apkAssetPrefixSingBox = "sing-box/"

var internalAssetsPath string
var externalAssetsPath string

func needsBundledAsset(path, marker, version string, official bool) (bool, error) {
	if _, err := os.Stat(path); err != nil {
		if os.IsNotExist(err) {
			return true, nil
		}
		return false, err
	}
	if !official {
		return false, nil
	}
	b, err := os.ReadFile(marker)
	if os.IsNotExist(err) {
		return true, nil
	}
	if err != nil {
		return false, err
	}
	local := string(b)
	if local == "Custom" || local == version {
		return false, nil
	}
	bundled, err := strconv.ParseUint(version, 10, 64)
	if err != nil {
		return true, nil
	}
	installed, err := strconv.ParseUint(local, 10, 64)
	return err != nil || bundled > installed, nil
}

var bundleAccess sync.Mutex

func installBundledAsset(path, marker, version string, official bool, unpack func(string) error) error {
	// Only :bg unpacks these files. Reclaim its staging file after an interrupted start.
	bundleAccess.Lock()
	defer bundleAccess.Unlock()
	fresh := path + ".bundle.tmp"
	if err := os.Remove(fresh); err != nil && !os.IsNotExist(err) {
		return err
	}
	if needed, err := needsBundledAsset(path, marker, version, official); err != nil || !needed {
		return err
	}
	defer os.Remove(fresh)
	if err := unpack(fresh); err != nil {
		return err
	}

	// The UI's RuleSetUpdates takes the same POSIX lock with FileChannel.lock.
	lock, err := os.OpenFile(filepath.Join(internalAssetsPath, "rule-sets.lock"), os.O_CREATE|os.O_RDWR, 0o600)
	if err != nil {
		return err
	}
	defer lock.Close()
	for {
		err = unix.FcntlFlock(lock.Fd(), unix.F_SETLKW, &unix.Flock_t{Type: unix.F_WRLCK})
		if err != unix.EINTR {
			break
		}
	}
	if err != nil {
		return err
	}
	// An import or provider update may have won while the archive was unpacking.
	if needed, err := needsBundledAsset(path, marker, version, official); err != nil || !needed {
		return err
	}
	if err := os.Rename(fresh, path); err != nil {
		return err
	}
	return os.WriteFile(marker, []byte(version), 0o644)
}
