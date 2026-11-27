#!/bin/bash
# govulncheck on the Tailcat sidecar as buildScript/lib/tailcat.sh builds it: the patched source from
# tailcat-source.sh (at tailcat's upstream module version, so advisories still match), tailcat's build tags, cgo with
# the NDK compilers, for each of the four Android targets. Fails if any target has a finding or the scan fails.
#
# Usage: buildScript/lib/tailcat-vulncheck.sh (from the repository root)
set -euo pipefail

source "buildScript/init/env.sh"

GOVULNCHECK_VERSION=v1.10.0
go install "golang.org/x/vuln/cmd/govulncheck@$GOVULNCHECK_VERSION"
bin="$(go env GOBIN)"
govulncheck="${bin:-$(go env GOPATH)/bin}/govulncheck"

tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
TAILCAT_WORK="$tmp/work" source "buildScript/lib/tailcat-source.sh"
use_patched_module_cache
cd libtailcat
echo ">> tailcat source: $(go list -m -f '{{.Path}} {{.Version}} {{.Dir}}' github.com/tailscale/tailcat)"

failed=0
for target in "arm64 $ANDROID_ARM64_CC" "arm $ANDROID_ARM_CC" "386 $ANDROID_X86_CC" "amd64 $ANDROID_X86_64_CC"; do
  read -r goarch cc <<< "$target"
  echo ">> govulncheck android/$goarch"
  GOOS=android GOARCH="$goarch" GOARM=7 CGO_ENABLED=1 CC="$cc" "$govulncheck" -tags "$TAGS" ./... || failed=1
done
exit "$failed"
