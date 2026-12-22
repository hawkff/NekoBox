#!/usr/bin/env bash
set -e

source "buildScript/init/env.sh"
export CGO_ENABLED=1
export GO386=softfloat

cd libcore
./build.sh || exit 1
