export COMMIT_SING_BOX="b9ed8a9541e25354b8171ca11b9cb40cf81b401d"
# Human-readable sing-box version for the About screen. Pinned alongside the commit so the
# build does not depend on tags being present in the CI clone (git describe there only
# resolves a bare hash). Update this together with COMMIT_SING_BOX. Matches `git describe
# --tags` on the nyaakuza fork at the pinned commit.
export VERSION_SING_BOX="1.14.11-78-gb9ed8a954"
