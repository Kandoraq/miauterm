#!/usr/bin/env bash
set -euo pipefail
script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
repo_root="$(cd "$script_dir/.." && pwd -P)"
source_file="$repo_root/app/src/main/cpp/miauterm-portmap.c"
out_root="$repo_root/app/build/generated/port-remap-assets/portmap"

declare -A compilers=(
    [arm64-v8a]="${ARM64_GLIBC_CC:-aarch64-linux-gnu-gcc}"
    [armeabi-v7a]="${ARMHF_GLIBC_CC:-arm-linux-gnueabihf-gcc}"
    [x86_64]="${AMD64_GLIBC_CC:-gcc}"
)

for abi in arm64-v8a armeabi-v7a x86_64; do
    compiler="${compilers[$abi]}"
    if ! command -v "$compiler" >/dev/null; then
        echo "glibc compiler not found for $abi: $compiler" >&2
        exit 1
    fi
    out="$out_root/$abi/libmiauterm-portmap.so"
    mkdir -p "$(dirname "$out")"
    "$compiler" -shared -fPIC -O2 -Wall -Wextra -Werror \
        -Wl,-z,relro,-z,now -Wl,--no-undefined \
        "$source_file" -ldl -o "$out"
    case "$abi" in
        arm64-v8a) expected='AArch64' ;;
        armeabi-v7a) expected='ARM' ;;
        x86_64) expected='x86-64' ;;
    esac
    readelf -h "$out" | grep -F "$expected"
    printf 'Built guest port mapping library: %s\n' "$out"
done
