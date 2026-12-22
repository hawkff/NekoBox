package libcore

import (
	"testing"

	"github.com/sagernet/sing-box/adapter"
)

type ownerPlatform struct {
	BoxPlatformInterface
	uid int32
}

func (p ownerPlatform) FindConnectionOwner(int32, string, int32, string, int32) (int32, error) {
	return p.uid, nil
}

func (ownerPlatform) PackageNameByUid(int32) (string, error) { return "android", nil }

func TestUnknownConnectionOwnerIsNoPackage(t *testing.T) {
	platform, procfs := intfBox, useProcfs
	t.Cleanup(func() { intfBox, useProcfs = platform, procfs })
	useProcfs = false
	wrapper := newBoxPlatformInterfaceWrapper()
	intfBox = ownerPlatform{uid: -1}
	if owner, err := wrapper.FindConnectionOwner(&adapter.FindConnectionOwnerRequest{}); err == nil {
		t.Fatalf("an unknown owner is %+v", owner)
	}
	intfBox = ownerPlatform{uid: 1000}
	if owner, err := wrapper.FindConnectionOwner(&adapter.FindConnectionOwnerRequest{}); err != nil || owner.UserId != 1000 || len(owner.AndroidPackageNames) != 1 {
		t.Fatalf("the system's owner: %+v, %v", owner, err)
	}
}
