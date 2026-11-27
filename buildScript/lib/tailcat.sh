#!/bin/bash
# Build the Tailcat sidecar (libtailcat/) for all Android ABIs and install it as a bundled native executable
# (app/executableSo/<abi>/libtailcat.so).
#
# The tailcat module comes from the Go module proxy, checked against libtailcat/go.sum, then
# tailcat-android.patch is applied to a copy of it; the build fails if the patch does not apply.
#
# Usage: buildScript/lib/tailcat.sh (from the repository root)
set -e
set -o pipefail

source "buildScript/init/env.sh"

if [ -z "$ANDROID_NDK_HOME" ]; then
  echo "Error: ANDROID_NDK_HOME is not set (NDK required to cross-compile the Tailcat sidecar)." >&2
  exit 1
fi

DEPS="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
# macOS NDK host dirs are darwin-x86_64 / darwin-arm64; fall back if linux is absent.
if [ ! -d "$DEPS" ]; then
  DEPS="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/darwin-x86_64/bin"
fi
if [ ! -d "$DEPS" ]; then
  DEPS="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/darwin-arm64/bin"
fi
if [ ! -d "$DEPS" ]; then
  echo "Error: NDK LLVM toolchain not found under $ANDROID_NDK_HOME (unsupported host or NDK layout)." >&2
  exit 1
fi

ROOT="$(pwd)"
WORK="$ROOT/.tailcat-build"
OUT="$ROOT/app/executableSo"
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
TAGS="$(cat "$WORK/tailcat/build-tags.txt")"

# A copy of libtailcat's go.mod points tailcat at the patched copy; the tracked files stay untouched.
cp "$ROOT/libtailcat/go.mod" "$ROOT/libtailcat/go.sum" "$WORK/"
go mod edit -replace "github.com/tailscale/tailcat=$WORK/tailcat" "$WORK/go.mod"

build_abi() {
  local abi="$1" goarch="$2" cc="$3" goarm="$4"
  echo ">> building libtailcat.so for $abi"
  mkdir -p "$OUT/$abi"
  (cd "$ROOT/libtailcat" && env GOOS=android GOARCH="$goarch" ${goarm:+GOARM=$goarm} CGO_ENABLED=1 \
    CC="$DEPS/$cc" \
    go build -modfile="$WORK/go.mod" -trimpath -tags "$TAGS" -ldflags='-s -w' \
      -o "$OUT/$abi/libtailcat.so" .)
}

build_abi "arm64-v8a"   "arm64" "aarch64-linux-android21-clang"
build_abi "armeabi-v7a" "arm"   "armv7a-linux-androideabi21-clang" "7"
build_abi "x86"         "386"   "i686-linux-android21-clang"
build_abi "x86_64"      "amd64" "x86_64-linux-android21-clang"

echo ">> installed Tailcat sidecar binaries:"
ls -la "$OUT"/*/libtailcat.so
