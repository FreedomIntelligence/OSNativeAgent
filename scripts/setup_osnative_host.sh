#!/usr/bin/env bash
# Host tools only. Does not boot devices, reset data, or call a model.
set -Eeuo pipefail
umask 077
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SETUP_DIR="${OSNATIVE_SETUP_DIR:-$HOME/.local/share/osnative}"
SDK="${OSNATIVE_ANDROID_SDK:-$SETUP_DIR/android-sdk}"
APT=auto
MODE=install
usage() {
    cat <<'EOF'
Usage: scripts/setup_osnative_host.sh [--no-system-deps | --check]
  --no-system-deps  Skip automatic apt installation (tools already provided).
  --check        Read-only check of tools, pinned SDK and KVM; no downloads.
Default: install pinned SDK, Node, pnpm, Python venv and runtime dependencies.
Target: Linux x86_64 with KVM. Ubuntu/Debian packages are detected, not OS-version pinned.
Run as your normal user, not with sudo. SDK licenses are checked offline; missing acceptance remains interactive.
Override paths with OSNATIVE_SETUP_DIR / OSNATIVE_ANDROID_SDK.
EOF
}
die() { echo "ERROR: $*" >&2; exit 1; }
for arg in "$@"; do
    case "$arg" in
        --system-deps) APT=auto ;; # compatibility with the original guide
        --no-system-deps) APT=skip ;;
        --check) MODE=check ;;
        -h|--help) usage; exit 0 ;;
        *) die "Unknown option: $arg" ;;
    esac
done
[[ $(uname -s) == Linux && $(uname -m) == x86_64 ]] || die 'Linux x86_64 is required.'
(( EUID != 0 )) || die 'Run as your normal user; use --system-deps for apt.'
[[ $SDK == /* && $SETUP_DIR == /* ]] || die 'Setup paths must be absolute.'
if [[ $MODE == check ]]; then
    [[ -f "$SETUP_DIR/env.sh" ]] || die 'Run setup first.'
    source "$SETUP_DIR/env.sh"
    SDK="${OSNATIVE_ANDROID_SDK:-${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$SDK}}}"
    export PATH="$SDK/platform-tools:$SDK/emulator:$JAVA_HOME/bin:$PATH"
    java -version
    python3 --version
    node --version
    pnpm --version
    adb version
    python3 - "$SDK" "$ROOT/scripts/setup/android-sdk.lock.json" <<'PY'
import json,sys
from pathlib import Path
for row in json.loads(Path(sys.argv[2]).read_text())['packages']:
    props = Path(sys.argv[1]).joinpath(*row['package'].split(';'), 'source.properties')
    values = dict(line.split('=',1) for line in props.read_text().splitlines() if '=' in line)
    assert values['Pkg.Revision'].strip() == row['revision'], str(props)
    print('OK',row['package'],row['revision'])
PY
    [[ -r /dev/kvm && -w /dev/kvm ]] || die '/dev/kvm is missing or inaccessible.'
    "$SDK/emulator/emulator" -accel-check
    exit 0
fi
# apt installs only missing packages; existing system tool versions are not upgraded.
if [[ $APT == auto ]] && command -v apt-get >/dev/null; then
    packages=(openjdk-17-jdk python3 python3-venv git curl ca-certificates unzip rsync
        xz-utils build-essential pkg-config cmake util-linux qemu-kvm libgl1
        libnss3 libpulse0 libx11-6 libxcb1 libxcomposite1 libxcursor1 libxi6
        libxtst6 libxrandr2 libxkbcommon0)
    missing=()
    for package in "${packages[@]}"; do
        [[ $(dpkg-query -W -f='${Status}' "$package" 2>/dev/null || true) == 'install ok installed' ]] || missing+=("$package")
    done
    audio_installed=0
    for package in libasound2t64 libasound2; do
        [[ $(dpkg-query -W -f='${Status}' "$package" 2>/dev/null || true) != 'install ok installed' ]] || audio_installed=1
    done
    if (( ${#missing[@]} || ! audio_installed )); then
        command -v sudo >/dev/null || die 'Missing system packages; ask your administrator to install them or provide sudo.'
        sudo apt-get update
        if (( ! audio_installed )); then
            if apt-cache show libasound2t64 >/dev/null 2>&1; then
                missing+=(libasound2t64)
            else
                missing+=(libasound2)
            fi
        fi
        sudo apt-get install -y --no-upgrade "${missing[@]}"
    fi
fi
for tool in python3 curl unzip tar flock; do
    command -v "$tool" >/dev/null || die "Missing $tool; install it with your system package manager and rerun."
done
# Select an installed JDK 17 without changing the system Java default.
java_candidate=""
if command -v javac >/dev/null; then
    java_candidate="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
fi
selected_java=""
for candidate in "${JAVA_HOME:-}" "$java_candidate" /usr/lib/jvm/*; do
    if [[ -x "$candidate/bin/javac" ]] && "$candidate/bin/java" -version 2>&1 | grep -q 'version "17\.'; then
        selected_java="$candidate"
        break
    fi
done
[[ -n $selected_java ]] || die 'JDK 17 is missing. Install it or set JAVA_HOME to your JDK 17 directory.'
export JAVA_HOME="$selected_java"
mkdir -p "$SETUP_DIR"
exec {setup_lock}>"$SETUP_DIR/setup.lock"
flock -n "$setup_lock" || die 'Another setup is running.'
# Older distributions may ship Python 3.10. Keep it intact and provision a
# user-owned Python only when no compatible interpreter is available.
if [[ ! -e "$ROOT/.venv" ]]; then
    if python3 -c 'import sys,venv; assert sys.version_info >= (3,11)' 2>/dev/null; then
        python3 -m venv "$ROOT/.venv"
    else
        [[ -x "$SETUP_DIR/bootstrap/bin/python" ]] || python3 -m venv "$SETUP_DIR/bootstrap"
        "$SETUP_DIR/bootstrap/bin/python" -m pip install 'uv==0.8.22'
        "$SETUP_DIR/bootstrap/bin/uv" venv --python 3.11 --seed "$ROOT/.venv"
    fi
fi
"$ROOT/.venv/bin/python" -c 'import sys; assert sys.version_info >= (3,11), "Existing .venv needs Python 3.11+; preserve it and use a fresh checkout."'
export PATH="$ROOT/.venv/bin:$JAVA_HOME/bin:$PATH"
python3 "$ROOT/scripts/setup/install_android_sdk.py" --sdk "$SDK" --cache "$SETUP_DIR/downloads"
# A fixed Node release satisfying runtime/package.json; verify against publisher checksum.
NODE_VERSION=22.19.0
NODE_DIR="$SETUP_DIR/node-v$NODE_VERSION-linux-x64"
if command -v node >/dev/null && command -v npm >/dev/null && command -v corepack >/dev/null && node -e 'const [a,b]=process.versions.node.split(".").map(Number); process.exit((a===22&&b>=19)||a>=24?0:1)'; then
    NODE_DIR="$(dirname "$(dirname "$(command -v node)")")"
fi
if [[ ! -x "$NODE_DIR/bin/node" ]]; then
    node_archive="node-v$NODE_VERSION-linux-x64.tar.xz"
    curl -fL --retry 3 "https://nodejs.org/dist/v$NODE_VERSION/$node_archive" -o "$SETUP_DIR/downloads/$node_archive"
    curl -fL --retry 3 "https://nodejs.org/dist/v$NODE_VERSION/SHASUMS256.txt" -o "$SETUP_DIR/downloads/node-checksums.txt"
    (cd "$SETUP_DIR/downloads"; grep "  $node_archive\$" node-checksums.txt | sha256sum -c -)
    tar -xJf "$SETUP_DIR/downloads/$node_archive" -C "$SETUP_DIR"
fi
export PATH="$NODE_DIR/bin:$PATH"
PNPM_VERSION="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["packageManager"].split("@")[1])' "$ROOT/runtime/package.json")"
if [[ ! -x "$SETUP_DIR/npm/bin/pnpm" ]] || [[ $("$SETUP_DIR/npm/bin/pnpm" --version) != "$PNPM_VERSION" ]]; then
    npm install --prefix "$SETUP_DIR/npm" --global "pnpm@$PNPM_VERSION"
fi
"$ROOT/.venv/bin/python" -m pip install -e "$ROOT"
{
    printf 'export JAVA_HOME=%q\n' "$JAVA_HOME"
    printf 'export ANDROID_HOME=%q\nexport ANDROID_SDK_ROOT=%q\n' "$SDK" "$SDK"
    printf 'export PATH=%q:"$PATH"\n' "$ROOT/.venv/bin:$JAVA_HOME/bin:$SDK/platform-tools:$SDK/emulator:$SDK/cmdline-tools/23.0/bin:$NODE_DIR/bin:$SETUP_DIR/npm/bin"
} > "$SETUP_DIR/env.sh"
source "$SETUP_DIR/env.sh"
(cd "$ROOT/runtime" && pnpm install --frozen-lockfile && pnpm run verify:native-deps && pnpm run build)
if ! python3 "$ROOT/scripts/setup/check_sdk_licenses.py" --sdk "$SDK"; then
    echo 'Review and accept the missing Android SDK licenses below:'
    sdkmanager --sdk_root="$SDK" --licenses
    python3 "$ROOT/scripts/setup/check_sdk_licenses.py" --sdk "$SDK" \
        || die "Required SDK licenses are still missing in $SDK/licenses."
fi
AVD_NAME=OSNativeWorld_API37_Dev
if ! avdmanager list avd -c | grep -Fxq "$AVD_NAME"; then
    printf 'no\n' | avdmanager create avd --name "$AVD_NAME" \
        --package 'system-images;android-37.0;google_apis;x86_64' --device pixel_6
    avd_root="${ANDROID_AVD_HOME:-${ANDROID_USER_HOME:-$HOME/.android}/avd}"
    python3 "$ROOT/scripts/avd_config.py" "$avd_root/$AVD_NAME.avd/config.ini"
fi
python3 "$ROOT/scripts/prepare_phone_artifacts.py"
[[ -e "$ROOT/.env" ]] || cp "$ROOT/.env.example" "$ROOT/.env"
printf '\nSetup complete. Fill in .env, then run: bash osnative start\n'
if [[ ! -r /dev/kvm || ! -w /dev/kvm ]]; then
    echo 'KVM is not ready: follow the KVM section before starting the emulator.' >&2
fi
