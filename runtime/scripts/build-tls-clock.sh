#!/usr/bin/env bash
set -Eeuo pipefail
osa_clock_arch="${1:?target arch required}"
osa_clock_out="${2:?output directory required}"
osa_clock_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
osa_clock_host="$(node -p process.arch)"
osa_clock_headers="${OSA_NODE_INCLUDE:-$(node -p 'require("path").resolve(require("path").dirname(process.execPath), "../include/node")')}"
[[ "$(node -p 'process.versions.node.split(".")[0]')" == 24 ]] || {
    echo 'TLS clock build requires Node 24 headers, matching the on-device Node 24 runtime.' >&2
    exit 1
}
[[ -f "$osa_clock_headers/node.h" ]] || { echo "Node headers missing: $osa_clock_headers" >&2; exit 1; }
if [[ "$osa_clock_arch" == "$osa_clock_host" ]]; then
    osa_clock_cxx="${OSA_TLS_CXX:-c++}"
elif [[ "$osa_clock_arch" == arm64 ]]; then
    osa_clock_cxx="${OSA_TLS_CXX:-aarch64-linux-gnu-g++}"
elif [[ "$osa_clock_arch" == x64 ]]; then
    osa_clock_cxx="${OSA_TLS_CXX:-x86_64-linux-gnu-g++}"
else
    echo "Unsupported TLS clock architecture: $osa_clock_arch" >&2
    exit 1
fi
mkdir -p "$osa_clock_out"
"$osa_clock_cxx" -shared -fPIC -std=c++20 -O2 -isystem "$osa_clock_headers" \
    "$osa_clock_root/ondevice/tls-clock.cc" -o "$osa_clock_out/tls-clock.node"
cp "$osa_clock_root/ondevice/tls-clock.mjs" "$osa_clock_out/tls-clock.mjs"
