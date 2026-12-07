#!/bin/sh
set -eu

android_dir=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
out=${1:-"$android_dir/app/libs/hermesh-mobile.aar"}
case $out in /*) ;; *) out="$PWD/$out" ;; esac

ndk=${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}
if [ -z "$ndk" ]; then
    case $(uname -s) in
        Darwin) default_sdk="$HOME/Library/Android/sdk" ;;
        *) default_sdk="$HOME/Android/Sdk" ;;
    esac
    sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$default_sdk}}
    best_revision=0
    for candidate in "$sdk"/ndk/*; do
        if [ -f "$candidate/source.properties" ]; then
            version=$(awk -F '[=.]' '/^Pkg.Revision/ { printf "%.0f\n", ($2 + 0) * 1000000000000 + ($3 + 0) * 100000000 + ($4 + 0) }' "$candidate/source.properties")
            if [ "${version:-0}" -gt "$best_revision" ]; then
                ndk=$candidate
                best_revision=$version
            fi
        fi
    done
fi
if [ -z "$ndk" ] || [ ! -f "$ndk/source.properties" ]; then
    echo "Android NDK r28 or newer was not found. Install it with SDK Manager or set ANDROID_NDK_HOME." >&2
    exit 1
fi
major=$(awk -F '[=.]' '/^Pkg.Revision/ { print $2 + 0 }' "$ndk/source.properties")
if [ "${major:-0}" -lt 28 ]; then
    echo "Android NDK r28 or newer is required: $ndk" >&2
    exit 1
fi
case $(uname -s) in
    Darwin) toolchain=darwin-x86_64 ;;
    Linux) toolchain=linux-x86_64 ;;
    *) echo "Use build-core.ps1 on Windows." >&2; exit 1 ;;
esac
clang="$ndk/toolchains/llvm/prebuilt/$toolchain/bin/clang"
if [ ! -x "$clang" ]; then
    echo "NDK clang was not found: $clang" >&2
    exit 1
fi
clang="$(CDPATH='' cd -- "$(dirname -- "$clang")" && pwd)/clang"

temp="$(mktemp -d)"
trap 'rm -f "$temp/libhermeshcore.so" "$temp/libhermeshcore.h"; rmdir "$temp"' 0
cd "$android_dir/.."
# Pion's anet v0.0.5 requires -checklinkname=0 to use Go and x/net's private
# IPv6 zone caches. Recheck their layout before upgrading Go, x/net or anet.
GOOS=android GOARCH=arm64 GOARM64=v8.0 CGO_ENABLED=1 CC="\"$clang\" --target=aarch64-linux-android31" \
    go build -trimpath -tags sqlite_omit_load_extension -buildmode=c-shared '-ldflags=-s -w -checklinkname=0 -extldflags=-Wl,-z,max-page-size=16384' \
    -o "$temp/libhermeshcore.so" ./cmd/hermesh-android
go run ./android/corepack "$temp/libhermeshcore.so" "$out"
