export COMMIT_SING_BOX="b32423d9d6e7c323c3740765bc503c3e8a1e3eb9"
# Human-readable sing-box version for the About screen. Pinned alongside the commit so the
# build does not depend on tags being present in the CI clone (git describe there only
# resolves a bare hash). Update this together with COMMIT_SING_BOX. Matches `git describe
# --tags` on the nyaakuza fork at the pinned commit.
export VERSION_SING_BOX="1.14.11-80-gb32423d9d"
