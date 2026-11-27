#!/bin/bash
# Sourced (from the repository root) by tailcat.sh, tailcat-notices.sh and tailcat-vulncheck.sh, so all three use the
# source the sidecar is built from: the tailcat module from the Go module proxy, checked against libtailcat/go.sum,
# copied to $WORK/tailcat with tailcat-android.patch applied (fails if the patch does not apply). Sets ROOT, WORK,
# PATCH and TAGS (tailcat's build-tags.txt). WORK is $TAILCAT_WORK when set (the checks use a private temporary
# directory, so they never replace the .tailcat-build a running build reads), else .tailcat-build.

ROOT="$(pwd)"
WORK="${TAILCAT_WORK:-$ROOT/.tailcat-build}"
PATCH="$ROOT/buildScript/lib/tailcat-android.patch"

# go mod verify checks the extracted module cache against go.sum, so the copy below is the pinned source.
module_dir="$(cd "$ROOT/libtailcat" && go mod download github.com/tailscale/tailcat && go mod verify >&2 && go list -m -f '{{.Dir}}' github.com/tailscale/tailcat)"
if [ -z "$module_dir" ] || [ ! -f "$module_dir/build-tags.txt" ]; then
  echo "Error: tailcat module source not found" >&2
  exit 1
fi

rm -rf "$WORK"
mkdir -p "$WORK"
cp -R "$module_dir" "$WORK/tailcat"
chmod -R u+w "$WORK/tailcat"
# Its own repository, so git apply resolves the patch's paths against the module, not this checkout.
git init -q "$WORK/tailcat"
if ! (cd "$WORK/tailcat" && git apply --check "$PATCH" && git apply "$PATCH"); then
  echo "Error: tailcat patch does not match the source: $(basename "$PATCH")" >&2
  exit 1
fi
# shellcheck disable=SC2034 # used by the sourcing scripts
TAGS="$(cat "$WORK/tailcat/build-tags.txt")"

# use_patched_module_cache: points the go command at a module cache in $WORK filled from the local one, in which
# github.com/tailscale/tailcat at its pinned version is the patched copy. Packages then load from the patched source
# while the module keeps its upstream path and version, which govulncheck matches advisories against (a directory
# replace, as tailcat.sh builds with, has neither).
use_patched_module_cache() {
  local proxy dir
  (cd "$ROOT/libtailcat" && go mod download)
  proxy="file://$(go env GOMODCACHE)/cache/download"
  export GOMODCACHE="$WORK/modcache" GOPROXY="$proxy" GOFLAGS="${GOFLAGS:+$GOFLAGS }-modcacherw"
  dir="$(cd "$ROOT/libtailcat" && go mod download github.com/tailscale/tailcat && go list -m -f '{{.Dir}}' github.com/tailscale/tailcat)"
  if [ -z "$dir" ] || [ ! -f "$dir/build-tags.txt" ]; then
    echo "Error: tailcat module not found in $GOMODCACHE" >&2
    exit 1
  fi
  rm -rf "$dir"
  cp -R "$WORK/tailcat" "$dir"
  rm -rf "$dir/.git"
}
