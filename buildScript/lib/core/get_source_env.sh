export COMMIT_SING_BOX="7a4b6f8dfaf5f5b5016a8896cff590b59d7a38a1"
# Human-readable sing-box version for the About screen. Pinned alongside the commit so the
# build does not depend on tags being present in the CI clone (git describe there only
# resolves a bare hash). Update this together with COMMIT_SING_BOX. Matches `git describe
# --tags` on the nyaakuza fork at the pinned commit.
export VERSION_SING_BOX="1.14.12-82-g7a4b6f8df"
