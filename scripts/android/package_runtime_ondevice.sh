#!/usr/bin/env bash
# Build a self-contained on-device Agent runtime tarball.
#
# The tarball runs inside Termux proot-distro (Debian/Ubuntu, glibc) on the
# Android device itself. It contains the precompiled dsh-osnative plugin (lib/),
# production node_modules with target-arch prebuilds (sharp, koffi, node-pty),
# the osnative profile, the reviewed skills, and an on-device start entry.
# The computer-side workflow (scripts/initialize_agent.sh) is untouched.
#
# Cross-arch note: the build host is usually x86_64 while a physical phone is
# arm64. pnpm supportedArchitectures makes the staging install resolve optional
# prebuild packages (@img/sharp-*, @koromix/koffi-*, node-pty prebuilds) for the
# TARGET cpu instead of the host cpu, so no proot/qemu is needed at build time.

set -Eeuo pipefail
umask 077

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
RUNTIME_DIR="$PROJECT_ROOT/runtime"

ARCH=""
SERIAL=""
OUTPUT=""
RUNTIME_SRC=""
KEEP_STAGING=0

usage() {
    cat <<'EOF'
Usage: scripts/android/package_runtime_ondevice.sh [options]

Options:
  --arch arm64|x64     Target device CPU (default: detect from --serial,
                       or the host arch when no device is attached)
  --serial SERIAL      Emulator/device used only to auto-detect the target ABI
  --output FILE        Tarball path (default: build/ondevice-runtime/osnative-runtime-ondevice-<arch>.tar.gz)
  --runtime-dir DIR    Pack an alternate runtime tree (default: runtime/)
  --keep-staging       Keep the staging directory for debugging
  -h, --help           Show this help

The tarball never contains model credentials; the deploy script provisions them
on the device from the repository-root .env at install time.
EOF
}

die() {
    echo "ERROR: $*" >&2
    exit 1
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --arch) ARCH="${2:?missing value for --arch}"; shift 2 ;;
        --serial) SERIAL="${2:?missing value for --serial}"; shift 2 ;;
        --output) OUTPUT="${2:?missing value for --output}"; shift 2 ;;
        --runtime-dir) RUNTIME_SRC="${2:?missing value for --runtime-dir}"; shift 2 ;;
        --keep-staging) KEEP_STAGING=1; shift ;;
        -h|--help) usage; exit 0 ;;
        *) echo "ERROR: unknown argument: $1" >&2; usage >&2; exit 2 ;;
    esac
done

if [[ -z "$ARCH" && -n "$SERIAL" ]]; then
    ABI="$(adb -s "$SERIAL" shell getprop ro.product.cpu.abi | tr -d '\r')"
    case "$ABI" in
        arm64-v8a) ARCH=arm64 ;;
        x86_64) ARCH=x64 ;;
        *) die "unsupported device ABI: $ABI" ;;
    esac
fi
if [[ -z "$ARCH" ]]; then
    case "$(uname -m)" in
        aarch64) ARCH=arm64 ;;
        x86_64) ARCH=x64 ;;
        *) die "cannot infer --arch from host $(uname -m)" ;;
    esac
fi
[[ "$ARCH" == "arm64" || "$ARCH" == "x64" ]] || die "--arch must be arm64 or x64"
[[ -n "$RUNTIME_SRC" ]] && RUNTIME_DIR="$(cd "$RUNTIME_SRC" && pwd)"
[[ -f "$RUNTIME_DIR/start.mjs" ]] || die "runtime tree not found: $RUNTIME_DIR"

command -v node >/dev/null || die "node is required"
command -v corepack >/dev/null || die "corepack is required"
command -v rsync >/dev/null || die "rsync is required"

BUILD_ROOT="$PROJECT_ROOT/build/ondevice-runtime"
STAGING="$BUILD_ROOT/staging"
[[ -z "$OUTPUT" ]] && OUTPUT="$BUILD_ROOT/osnative-runtime-ondevice-$ARCH.tar.gz"
mkdir -p "$BUILD_ROOT"

echo "[1/6] Staging a clean runtime copy"
rm -rf "$STAGING"
mkdir -p "$STAGING/dsh-osnative" "$STAGING/profile"
cp -a "$RUNTIME_DIR/package.json" "$RUNTIME_DIR/pnpm-workspace.yaml" \
      "$RUNTIME_DIR/start.mjs" "$RUNTIME_DIR/tsconfig.base.json" "$RUNTIME_DIR/tsconfig.json" \
      "$STAGING/"
cp -a "$RUNTIME_DIR/pnpm-lock.yaml" "$STAGING/pnpm-lock.yaml"
cp -a "$RUNTIME_DIR/patches" "$STAGING/patches"
cp -a "$RUNTIME_DIR/dsh-osnative/package.json" "$RUNTIME_DIR/dsh-osnative/tsconfig.json" "$STAGING/dsh-osnative/"
cp -a "$RUNTIME_DIR/dsh-osnative/src" "$STAGING/dsh-osnative/src"
cp -a "$RUNTIME_DIR/dsh-osnative/skills" "$STAGING/dsh-osnative/skills"
cp -a "$RUNTIME_DIR/profile/package.json" "$RUNTIME_DIR/profile/cordis.yml" \
      "$RUNTIME_DIR/profile/cordis.patch.yml" "$STAGING/profile/"

# The runtime launcher resolves @deepseek-ai/dsh (the headless bin) and the
# profile's plugin loader resolves every @deepseek-ai/* plugin package by
# walking up from the profile directory into the runtime-root node_modules.
# Locally those are devDependencies, so the on-device package promotes all of
# them to production dependencies to survive the prod prune; only the build
# toolchain (typescript, vitest, react for TUI development) is dropped.
python3 - "$STAGING/package.json" <<'EOF'
import json, sys
path = sys.argv[1]
with open(path, encoding='utf-8') as f:
    pkg = json.load(f)
prod = {}
for name, spec in list(pkg['devDependencies'].items()):
    if name.startswith('@deepseek-ai/'):
        prod[name] = pkg['devDependencies'].pop(name)
pkg['dependencies'] = prod
with open(path, 'w', encoding='utf-8') as f:
    json.dump(pkg, f, indent=2)
    f.write('\n')
EOF

# Resolve optional prebuild packages for the target cpu/libc, not the host's.
python3 - "$STAGING/pnpm-workspace.yaml" "$ARCH" <<'EOF'
import sys
path, arch = sys.argv[1], sys.argv[2]
with open(path, encoding='utf-8') as f:
    text = f.read()
text += (
    '\n# On-device packaging: fetch linux/<arch> glibc prebuilds (sharp etc.)\n'
    '# even when the build host has a different architecture.\n'
    'supportedArchitectures:\n'
    '  os: [linux]\n'
    f'  cpu: [{arch}]\n'
    '  libc: [glibc]\n'
)
with open(path, 'w', encoding='utf-8') as f:
    f.write(text)
EOF

echo "[2/6] Installing target-arch dependencies (linux/$ARCH glibc)"
# --ignore-scripts: node-pty/koffi postinstall builds are skipped; both ship
# usable prebuilds, and the headless osnative profile never imports them.
# The lockfile is not frozen here because the staging package.json moved
# @deepseek-ai/dsh between dependency groups; every pin stays exact.
(
    cd "$STAGING"
    corepack pnpm install --ignore-scripts 2>&1 | tail -3
)

echo "[3/6] Precompiling the dsh-osnative plugin"
(
    cd "$STAGING"
    node_modules/.bin/tsc -b dsh-osnative/tsconfig.json --pretty false
)
[[ -f "$STAGING/dsh-osnative/lib/index.js" ]] || die "plugin build produced no lib/index.js"

echo "[4/6] Pruning to production dependencies"
(
    cd "$STAGING"
    CI=true corepack pnpm install --prod --ignore-scripts 2>&1 | tail -3
)
[[ ! -e "$STAGING/node_modules/.bin/tsc" ]] || die "typescript was not pruned"
[[ -d "$STAGING/node_modules/@deepseek-ai/dsh/lib" ]] || die "@deepseek-ai/dsh bin is missing after prune"
rm -rf "$STAGING/dsh-osnative/src"

SHARP_PREBUILD="$STAGING/node_modules/.pnpm/@img+sharp-linux-$ARCH@0.35.4"
[[ -d "$SHARP_PREBUILD" ]] || die "sharp prebuild for linux-$ARCH missing: $SHARP_PREBUILD"
ls "$STAGING/node_modules/.pnpm/@img+sharp-libvips-linux-$ARCH"@* >/dev/null 2>&1 \
    || die "sharp libvips prebuild for linux-$ARCH missing"

echo "[5/6] Adding the on-device entry point and manifest"
mkdir -p "$STAGING/ondevice"
bash "$RUNTIME_DIR/scripts/build-tls-clock.sh" "$ARCH" "$STAGING/ondevice"
cp "$RUNTIME_DIR/scripts/verify-no-output-cap.mjs" "$STAGING/ondevice/verify-no-output-cap.mjs"
cp "$RUNTIME_DIR/scripts/verify-task-store.mjs" "$STAGING/ondevice/verify-task-store.mjs"
cat > "$STAGING/ondevice/start-runtime.sh" <<'ENTRY'
#!/bin/sh
# Runs inside proot-distro (Debian/Ubuntu, glibc) on the Android device.
# Model settings come from the private $DSH_HOME/ondevice.env.
set -eu
RUNTIME_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$RUNTIME_ROOT"
# proot-distro runs this as a non-login shell; make the distro's Node visible.
export PATH="/opt/node/bin:/usr/local/bin:$PATH"
export DSH_HOME="${DSH_HOME:-$RUNTIME_ROOT/.state}"
# The device configuration is authoritative, independent of the launcher env.
unset OSA_MODEL_API_KEY OSA_MODEL_BASE_URL OSA_MODEL_ID OSA_MODEL_API \
    OSA_MODEL_INPUT OSA_OBSERVATION_MODE OSA_MODEL_REASONING_EFFORT \
    OSA_MODEL_TEMPERATURE OSA_MODEL_MAX_TOKENS \
    OSA_MODEL_MAX_RETRIES OSA_MODEL_FIRST_REQUEST_TIMEOUT_S \
    OSA_MODEL_RETRY_REQUEST_TIMEOUT_S OSA_MODEL_RECOVERY_WAIT_S \
    OPENAI_API_KEY OPENAI_BASE_URL OPENAI_MODEL OPENAI_API_FORMAT
# shellcheck disable=SC1090
[ -f "$DSH_HOME/ondevice.env" ] && { set -a; . "$DSH_HOME/ondevice.env"; set +a; }
export OSA_PLUGIN_BUILD=never
export OSA_RUNTIME_MODE=ondevice
export OSA_LINK_BIND_HOST="${OSA_LINK_BIND_HOST:-127.0.0.1}"
export OSA_APPFN_BRIDGE_EXEC="${OSA_APPFN_BRIDGE_EXEC:-su}"
export OSA_ANDROID_SERIAL="${OSA_ANDROID_SERIAL:-ondevice}"
exec node start.mjs
ENTRY
chmod 700 "$STAGING/ondevice/start-runtime.sh"

GIT_SHA="$(git -C "$PROJECT_ROOT" rev-parse HEAD 2>/dev/null || echo unknown)"
GIT_DIRTY="$(git -C "$PROJECT_ROOT" status --porcelain -- runtime 2>/dev/null | wc -l | tr -d ' ')"
DSH_VERSION="$(python3 -c 'import json; print(json.load(open("'"$STAGING"'/package.json"))["dependencies"]["@deepseek-ai/dsh"])')"
python3 - "$STAGING/manifest.json" "$ARCH" "$GIT_SHA" "$GIT_DIRTY" "$DSH_VERSION" <<'EOF'
import json, sys, time
path, arch, sha, dirty, dsh = sys.argv[1:6]
with open(path, 'w', encoding='utf-8') as f:
    json.dump({
        'name': 'osnative-runtime-ondevice',
        'created_at': time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime()),
        'target': f'linux-{arch}-glibc (Termux proot-distro)',
        'dsh_version': dsh,
        'git_sha': sha,
        'runtime_dirty_files': int(dirty),
        'entry': 'ondevice/start-runtime.sh',
        'credentials': 'provisioned on device via $DSH_HOME/ondevice.env; never packed',
    }, f, indent=2)
    f.write('\n')
EOF

echo "[6/6] Packing $OUTPUT"
rm -f "$OUTPUT"
# --hard-dereference: pnpm's node_modules uses hardlinks into the store, but
# Android's SELinux policy denies linkat for app domains, so the tarball must
# carry plain file copies. Symlinks are kept as-is (the pnpm layout needs them).
tar -czf "$OUTPUT" -C "$BUILD_ROOT" --hard-dereference --transform 's/^staging/osnative-runtime/' staging
SIZE="$(du -h "$OUTPUT" | cut -f1)"
echo "Packed $OUTPUT ($SIZE)"
if [[ $KEEP_STAGING -eq 0 ]]; then
    rm -rf "$STAGING"
else
    echo "Staging kept at $STAGING"
fi
