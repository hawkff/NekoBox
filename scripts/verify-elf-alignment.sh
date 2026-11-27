#!/usr/bin/env bash
# Checks native libraries: ELF class and machine must match the ABI directory, LOAD segments must be aligned to
# 16 KB on 64-bit ABIs (16 KB page devices) and 4 KB on 32-bit.
# An AAR must hold jni/<abi>/libgojni.so for arm64-v8a and x86_64. APKs, given together (one per ABI split or a
# universal one), must cover the four ABIs; each lib/<abi>/ must hold the core and the bundled executables, and
# every lib/<abi>/*.so in it is checked. Each APK must carry assets/licenses/libtailcat.txt equal to the tracked file.
set -euo pipefail

if [ "$#" -lt 1 ]; then
    echo "Usage: $0 <libcore.aar> | <app.apk>..." >&2
    exit 2
fi

for command in unzip readelf; do
    if ! command -v "$command" >/dev/null 2>&1; then
        echo "Error: required command is unavailable: $command" >&2
        exit 1
    fi
done

apk_abis="arm64-v8a armeabi-v7a x86 x86_64"
apk_libs="libgojni.so libmieru.so libnaive.so libtailcat.so"
apk_notices=assets/licenses/libtailcat.txt
tracked_notices="$(cd "$(dirname "$0")/.." && pwd)/app/src/main/$apk_notices"

tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT

# check_so FILE ABI LABEL: the ELF class and machine must be the ABI's; prints the minimum LOAD alignment, fails below
# the ABI's page size.
check_so() {
    local so=$1 abi=$2 label=$3 need class machine header min="" alignment decimal readelf_output
    case $abi in
        arm64-v8a) need=16384 class=ELF64 machine=AArch64 ;;
        x86_64) need=16384 class=ELF64 machine="Advanced Micro Devices X86-64" ;;
        armeabi-v7a) need=4096 class=ELF32 machine=ARM ;;
        x86) need=4096 class=ELF32 machine="Intel 80386" ;;
        *)
            echo "::error::$label: unknown ABI $abi" >&2
            return 1
            ;;
    esac
    if ! readelf_output=$(LC_ALL=C readelf -hlW "$so" 2>&1); then
        echo "::error::$label is not a readable ELF file" >&2
        return 1
    fi
    header=$(awk -F': +' '$1 ~ /^ *Class$/ {c = $2} $1 ~ /^ *Machine$/ {m = $2} END {print c "/" m}' <<< "$readelf_output")
    if [ "$header" != "$class/$machine" ]; then
        echo "::error::$label is $header, not $class/$machine" >&2
        return 1
    fi
    for alignment in $(awk '$1 == "LOAD" {print $NF}' <<< "$readelf_output"); do
        decimal=$(printf '%d' "$alignment")
        if [ -z "$min" ] || [ "$decimal" -lt "$min" ]; then
            min=$decimal
        fi
    done
    if [ -z "$min" ]; then
        echo "::error::$label has no LOAD segments" >&2
        return 1
    fi
    if [ "$min" -lt "$need" ]; then
        echo "::error::$label is NOT $((need / 1024)) KB aligned ($min)" >&2
        return 1
    fi
    printf '%s min LOAD align = %d (0x%x)\n' "$label" "$min" "$min"
}

failed=0
seen_abis=" "
n=0
for archive in "$@"; do
    n=$((n + 1))
    if [ ! -f "$archive" ]; then
        echo "Error: file not found: $archive" >&2
        failed=1
        continue
    fi
    dir="$tmp/$n"
    case $archive in
        *.aar)
            unzip -o -q "$archive" -d "$dir"
            for abi in arm64-v8a x86_64; do
                so="$dir/jni/$abi/libgojni.so"
                if [ ! -f "$so" ]; then
                    echo "::error::missing required native lib jni/$abi/libgojni.so" >&2
                    failed=1
                    continue
                fi
                check_so "$so" "$abi" "$abi libgojni.so" || failed=1
            done
            ;;
        *.apk)
            # unzip exits 11 when a pattern matches nothing; what is missing is reported below.
            unzip -o -q "$archive" 'lib/*' "$apk_notices" -d "$dir" || [ "$?" -eq 11 ]
            name=$(basename "$archive")
            if [ ! -f "$dir/$apk_notices" ]; then
                echo "::error::$name: missing $apk_notices" >&2
                failed=1
            elif ! cmp -s "$dir/$apk_notices" "$tracked_notices"; then
                echo "::error::$name: $apk_notices differs from app/src/main/$apk_notices" >&2
                failed=1
            fi
            found=0
            for abi_dir in "$dir"/lib/*/; do
                [ -d "$abi_dir" ] || continue
                found=1
                abi=$(basename "$abi_dir")
                seen_abis="$seen_abis$abi "
                for lib in $apk_libs; do
                    if [ ! -f "$abi_dir/$lib" ]; then
                        echo "::error::$name: missing lib/$abi/$lib" >&2
                        failed=1
                    fi
                done
                for so in "$abi_dir"*.so; do
                    [ -f "$so" ] || continue
                    check_so "$so" "$abi" "$name lib/$abi/$(basename "$so")" || failed=1
                done
            done
            if [ "$found" -eq 0 ]; then
                echo "::error::$name has no native libraries under lib/" >&2
                failed=1
            fi
            apk_given=1
            ;;
        *)
            echo "Error: not an .aar or .apk: $archive" >&2
            failed=1
            ;;
    esac
done

if [ -n "${apk_given:-}" ]; then
    for abi in $apk_abis; do
        if [[ $seen_abis != *" $abi "* ]]; then
            echo "::error::no APK carries lib/$abi/" >&2
            failed=1
        fi
    done
fi

exit "$failed"
