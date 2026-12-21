#!/usr/bin/env bash
# Deploy the on-device Agent runtime onto an API 37 emulator/device.
#
# Layout on the device: Termux (GitHub debug build) provides the bootstrap and
# proot-distro; a Debian rootfs (glibc) hosts Node.js 24 and the prebuilt
# runtime tarball from scripts/android/package_runtime_ondevice.sh. The Android
# Adapter (org.osnative.agent) connects to 127.0.0.1:37437 on the device;
# model inference uses the configured remote endpoint from inside proot.
#
# APK sources (pinned, same github-debug signing key so Termux:Boot can share
# the Termux user id when --boot is used):
#   Termux      https://github.com/termux/termux-app/releases/download/v0.118.0/termux-app_v0.118.0+github-debug_<abi>.apk
#   Termux:Boot https://github.com/termux/termux-boot/releases/download/v0.8.1/termux-boot-app_v0.8.1+github.debug.apk
#
# AppFunctions bridge executor, chosen empirically: the script first tests
# `/system/xbin/su -c id` from inside proot (AOSP userdebug su may only accept
# shell/root callers). If su rejects the Termux uid, it falls back to an adb
# loopback: adbd listens on tcp:5555, the Debian `adb` client inside proot
# connects to 127.0.0.1:5555 with a pre-authorized key, and the runtime keeps
# executor=adb with OSA_ANDROID_SERIAL=127.0.0.1:5555.
#
# Device-side steps run as pushed script files (never as nested quoting):
# helper scripts land in $TERMUX_HOME/osnative-deploy/ and inside the rootfs at
# /root/osnative-deploy/.

set -Eeuo pipefail
umask 077

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
BUILD_ROOT="$PROJECT_ROOT/build/ondevice-runtime"

TERMUX_VERSION="v0.118.0"
TERMUX_BOOT_VERSION="v0.8.1"
TERMUX_BOOT_URL="https://github.com/termux/termux-boot/releases/download/$TERMUX_BOOT_VERSION/termux-boot-app_$TERMUX_BOOT_VERSION+github.debug.apk"
NODE_VERSION="v24.13.0"
DISTRO="debian"
# proot-distro 5.x pulls rootfs images from Docker Hub by default, which is
# unreachable from some networks. The pinned v4.17.3 release tarball is the
# same Debian bookworm rootfs proot-distro shipped before the registry switch.
ROOTFS_VERSION="v4.17.3"
ROOTFS_SHA256_x64="675e534333adcbf369e97abda3088927651e5d91612ae5727c52ff2284f4b8c8"
ROOTFS_SHA256_arm64="3a841a794ae5999b33e33b329582ed0379d4f54ca62c6ce5a8eb9cff5ef8900b"

TERMUX_PREFIX="/data/data/com.termux/files/usr"
TERMUX_HOME="/data/data/com.termux/files/home"
ROOTFS="$TERMUX_PREFIX/var/lib/proot-distro/containers/$DISTRO/rootfs"
RUNTIME_DST="$ROOTFS/root/osnative-runtime"
STATE_DST="$ROOTFS/root/osnative-state"
RUNTIME_INCOMING="$RUNTIME_DST.incoming"
PROOT_RUNTIME="/root/osnative-runtime"
DEPLOY_TMP="$TERMUX_HOME/osnative-deploy"
PROOT_DEPLOY_TMP="/root/osnative-deploy"

SERIAL=""
MODEL_ENV="$PROJECT_ROOT/.env"
OSA_DEPLOY_ARGS=("$@")
TARBALL=""
INSTALL_BOOT=0
SKIP_AGENT=0
RUN_QUERY=1
INSTALL_CLOCK=0

usage() {
    cat <<'EOF'
Usage: scripts/android/deploy_runtime_ondevice.sh --serial SERIAL [options]

Options:
  --serial SERIAL      Target API 37 emulator/device (required)
  --env-file FILE      Private model configuration for first install (default: repository .env)
  --tarball FILE       Runtime tarball (default: build/ondevice-runtime/osnative-runtime-ondevice-<arch>.tar.gz)
  --boot               Also install Termux:Boot and register boot autostart
  --skip-agent         Do not install/provision org.osnative.agent
  --no-query           Stop after link status verification (skip model query)
  --installation-clock Temporarily use real time for package TLS; restore scenario time on exit
  -h, --help           Show this help

On first install, model credentials, API format, observation mode and model
parameters are read from --env-file and written to private ondevice.env
(mode 0600). Existing device settings are preserved on redeployment.
Use runtime_ondevice.py initialize --sync-model-env to update them while idle.
EOF
}

die() {
    echo "ERROR: $*" >&2
    exit 1
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --serial) SERIAL="${2:?missing value for --serial}"; shift 2 ;;
        --env-file) MODEL_ENV="${2:?missing value for --env-file}"; shift 2 ;;
        --tarball) TARBALL="${2:?missing value for --tarball}"; shift 2 ;;
        --boot) INSTALL_BOOT=1; shift ;;
        --skip-agent) SKIP_AGENT=1; shift ;;
        --no-query) RUN_QUERY=0; shift ;;
        --installation-clock) INSTALL_CLOCK=1; shift ;;
        -h|--help) usage; exit 0 ;;
        *) echo "ERROR: unknown argument: $1" >&2; usage >&2; exit 2 ;;
    esac
done

[[ -n "$SERIAL" ]] || die "--serial is required"
[[ "$SERIAL" =~ ^[A-Za-z0-9._:-]+$ ]] || die "invalid serial: $SERIAL"
if [[ ${OSA_DEPLOY_LEASE_HELD:-} != "$SERIAL" ]]; then
    exec python3 - "$PROJECT_ROOT" "$SERIAL" "$INSTALL_CLOCK" "$SCRIPT_DIR/deploy_runtime_ondevice.sh" "${OSA_DEPLOY_ARGS[@]}" <<'PY'
import os, subprocess, sys
from contextlib import nullcontext
sys.path.insert(0, sys.argv[1] + '/src')
from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease
from osnativeworld.benchmark.ondevice_runtime import OnDeviceRuntime
from osnativeworld.benchmark.install_clock import installation_clock
serial = sys.argv[2]
with BenchmarkDeviceLease.acquire(serial=serial, run_id='ondevice-deploy', runner='ondevice-deploy'):
    clock = installation_clock(OnDeviceRuntime(serial)) if sys.argv[3] == '1' else nullcontext()
    with clock:
        code = subprocess.call(['bash', *sys.argv[4:]], env={**os.environ, 'OSA_DEPLOY_LEASE_HELD': serial})
raise SystemExit(code)
PY
fi
command -v adb >/dev/null || die "adb is required"
command -v curl >/dev/null || die "curl is required"
command -v python3 >/dev/null || die "python3 is required"

ADB=(adb -s "$SERIAL")
"${ADB[@]}" get-state >/dev/null 2>&1 || die "device unavailable: $SERIAL"
API_LEVEL="$("${ADB[@]}" shell getprop ro.build.version.sdk | tr -d '\r')"
[[ "$API_LEVEL" == "37" ]] || die "$SERIAL is API $API_LEVEL; on-device deployment is verified on API 37"
ABI="$("${ADB[@]}" shell getprop ro.product.cpu.abi | tr -d '\r')"
case "$ABI" in
    arm64-v8a) ARCH=arm64; TERMUX_ABI=arm64-v8a; PD_ARCH=aarch64; ROOTFS_SHA256="$ROOTFS_SHA256_arm64" ;;
    x86_64) ARCH=x64; TERMUX_ABI=x86_64; PD_ARCH=x86_64; ROOTFS_SHA256="$ROOTFS_SHA256_x64" ;;
    *) die "unsupported ABI: $ABI" ;;
esac
ROOTFS_NAME="debian-bookworm-$PD_ARCH-pd-$ROOTFS_VERSION.tar.xz"
ROOTFS_URL="https://github.com/termux/proot-distro/releases/download/$ROOTFS_VERSION/$ROOTFS_NAME"

# The bridge executor needs a privilege escalation path; the deployment target
# is a userdebug emulator image with /system/xbin/su.
"${ADB[@]}" root >/dev/null 2>&1 || true
"${ADB[@]}" wait-for-device
ROOT_ID="$("${ADB[@]}" shell su 0 id 2>/dev/null | tr -d '\r')"
[[ "$ROOT_ID" == *"uid=0"* ]] || die "root shell unavailable on $SERIAL; a userdebug image is required"

TERMUX_URL="https://github.com/termux/termux-app/releases/download/$TERMUX_VERSION/termux-app_$TERMUX_VERSION+github-debug_$TERMUX_ABI.apk"
[[ -z "$TARBALL" ]] && TARBALL="$BUILD_ROOT/osnative-runtime-ondevice-$ARCH.tar.gz"
[[ -f "$TARBALL" ]] || die "tarball not found: $TARBALL (run scripts/android/package_runtime_ondevice.sh --arch $ARCH first)"

HOST_TMP="$(mktemp -d)"
trap 'rm -rf "$HOST_TMP"' EXIT

# --- helpers ---------------------------------------------------------------

EXEC_MODE=""
detect_exec_mode() {
    if [[ -z "$EXEC_MODE" ]]; then
        if "${ADB[@]}" shell run-as com.termux id >/dev/null 2>&1; then
            EXEC_MODE="run-as"
        else
            EXEC_MODE="root"
            echo "run-as unavailable; running Termux-side steps as root (files are re-owned afterwards)"
        fi
    fi
}

# Run a Termux-side script file as the Termux app user.
termux_script() {
    detect_exec_mode
    local script="$1"
    shift
    if [[ "$EXEC_MODE" == "run-as" ]]; then
        "${ADB[@]}" shell run-as com.termux sh "$script" "$@"
    else
        "${ADB[@]}" shell su 0 sh "$script" "$@"
    fi
}

# Run a root shell snippet. adb shell re-joins argv and drops one quoting
# layer, so the snippet travels on stdin instead of `sh -c "..."`.
run_root() {
    printf '%s\n' "$1" | "${ADB[@]}" shell su 0 sh -s
}

termux_uidgid() {
    "${ADB[@]}" shell stat -c '%u:%g' /data/data/com.termux | tr -d '\r'
}

# Push a host file into the Termux home (as root, then re-own).
push_termux_file() {
    local src="$1" name="$2"
    "${ADB[@]}" push "$src" "/data/local/tmp/$name" >/dev/null
    run_root "mkdir -p $DEPLOY_TMP && mv /data/local/tmp/$name $DEPLOY_TMP/$name && chmod 700 $DEPLOY_TMP/$name && chown -R $(termux_uidgid) $DEPLOY_TMP"
}

# Push a host file into the Debian rootfs /root/osnative-deploy/.
push_proot_file() {
    local src="$1" name="$2"
    "${ADB[@]}" push "$src" "/data/local/tmp/$name" >/dev/null
    run_root "mkdir -p $ROOTFS$PROOT_DEPLOY_TMP && mv /data/local/tmp/$name $ROOTFS$PROOT_DEPLOY_TMP/$name && chmod 700 $ROOTFS$PROOT_DEPLOY_TMP/$name && chown -R $(termux_uidgid) $ROOTFS$PROOT_DEPLOY_TMP"
}

# Run a script inside the Debian rootfs, as the Termux user.
proot_script() {
    termux_script "$DEPLOY_TMP/proot-run.sh" "$1"
}

chown_termux() {
    local uidgid
    uidgid="$("${ADB[@]}" shell stat -c '%u:%g' /data/data/com.termux | tr -d '\r')"
    "${ADB[@]}" shell su 0 chown -R "$uidgid" "$TERMUX_HOME" "$ROOTFS/root" 2>/dev/null || true
    # Root-created state/config entries need the package's SELinux categories,
    # not just its Unix uid. Keep SELinux enforcing.
    "${ADB[@]}" shell su 0 restorecon -DRF "$TERMUX_HOME" "$ROOTFS/root"
}

# Termux environment prelude shared by every Termux-side script.
write_termux_prelude() {
    cat <<EOF
#!/data/data/com.termux/files/usr/bin/sh
set -eu
export HOME='$TERMUX_HOME' PREFIX='$TERMUX_PREFIX' TMPDIR='$TERMUX_PREFIX/tmp'
export LD_LIBRARY_PATH='$TERMUX_PREFIX/lib'
export PATH='$TERMUX_PREFIX/bin:\$PATH'
EOF
}

# --- [1] Termux ------------------------------------------------------------

if "${ADB[@]}" shell pm path com.termux >/dev/null 2>&1; then
    echo "[1/9] Termux already installed"
else
    echo "[1/9] Installing Termux $TERMUX_VERSION ($TERMUX_ABI)"
    echo "      source: $TERMUX_URL"
    mkdir -p "$BUILD_ROOT/apks"
    APK_LOCAL="$BUILD_ROOT/apks/termux-$TERMUX_VERSION-$TERMUX_ABI.apk"
    [[ -f "$APK_LOCAL" ]] || curl -fSL --retry 3 -o "$APK_LOCAL" "$TERMUX_URL"
    "${ADB[@]}" install -r "$APK_LOCAL" >/dev/null
fi

# First launch extracts the Termux bootstrap; wait for the prefix to appear.
if ! "${ADB[@]}" shell su 0 test -x "$TERMUX_PREFIX/bin/sh" 2>/dev/null; then
    "${ADB[@]}" shell monkey -p com.termux -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || true
    for _ in $(seq 1 90); do
        "${ADB[@]}" shell su 0 test -x "$TERMUX_PREFIX/bin/sh" 2>/dev/null && break
        sleep 1
    done
    "${ADB[@]}" shell su 0 test -x "$TERMUX_PREFIX/bin/sh" || die "Termux bootstrap was not extracted"
fi

echo "[2/9] Installing proot-distro and the $DISTRO rootfs"
write_termux_prelude > "$HOST_TMP/termux-setup.sh"
cat >> "$HOST_TMP/termux-setup.sh" <<EOF
# TERMUX_APP_PACKAGE_MANAGER is required by Termux's dpkg hooks; openssl
# provides libssl.so.3 for proot-distro 5.x's Python download helpers. A fresh
# bootstrap ships stale libraries (libcurl expects libssl.so.1.1), so the
# package set is fully upgraded against the current Termux repo first.
export TERMUX_APP_PACKAGE_MANAGER=apt DEBIAN_FRONTEND=noninteractive
# Old bootstraps point at packages.termux.org. Use the current Termux origin
# with bounded network waits; preserve TLS and signed-package verification.
printf '%s\n' 'deb https://packages.termux.dev/apt/termux-main stable main' > '$TERMUX_PREFIX/etc/apt/sources.list'
printf '%s\n' 'Acquire::Retries "1";' 'Acquire::https::Timeout "20";' 'Acquire::http::Timeout "20";' > '$TERMUX_PREFIX/etc/apt/apt.conf.d/99-osnative-timeouts'
dpkg --configure -a
apt-get update -qq
apt-get full-upgrade -y -qq --no-install-recommends -o Dpkg::Options::=--force-confold
apt-get install -y -qq --no-install-recommends -o Dpkg::Options::=--force-confold openssl proot-distro
[ -d '$ROOTFS/usr' ] || sh '$DEPLOY_TMP/rootfs-install.sh'
EOF
# The rootfs installer runs on the device but downloads through the host:
# verify the pinned hash on both sides.
mkdir -p "$BUILD_ROOT/rootfs"
ROOTFS_LOCAL="$BUILD_ROOT/rootfs/$ROOTFS_NAME"
if [[ ! -f "$ROOTFS_LOCAL" ]]; then
    echo "      downloading $ROOTFS_NAME"
    curl -fSL --retry 3 -o "$ROOTFS_LOCAL" "$ROOTFS_URL"
fi
echo "$ROOTFS_SHA256  $ROOTFS_LOCAL" | sha256sum -c - >/dev/null \
    || die "rootfs tarball hash mismatch: $ROOTFS_LOCAL"
write_termux_prelude > "$HOST_TMP/rootfs-install.sh"
cat >> "$HOST_TMP/rootfs-install.sh" <<EOF
echo '$ROOTFS_SHA256  $DEPLOY_TMP/$ROOTFS_NAME' | sha256sum -c -
proot-distro install -n $DISTRO '$DEPLOY_TMP/$ROOTFS_NAME'
EOF
write_termux_prelude > "$HOST_TMP/rootfs-install.sh"
cat >> "$HOST_TMP/rootfs-install.sh" <<EOF
echo '$ROOTFS_SHA256  $DEPLOY_TMP/$ROOTFS_NAME' | sha256sum -c -
proot-distro install -n $DISTRO '$DEPLOY_TMP/$ROOTFS_NAME'
EOF
push_termux_file "$HOST_TMP/termux-setup.sh" termux-setup.sh
push_termux_file "$HOST_TMP/rootfs-install.sh" rootfs-install.sh
if ! "${ADB[@]}" shell su 0 test -d "$ROOTFS/usr" 2>/dev/null; then
    "${ADB[@]}" push "$ROOTFS_LOCAL" "/data/local/tmp/$ROOTFS_NAME" >/dev/null
    run_root "mv /data/local/tmp/$ROOTFS_NAME $DEPLOY_TMP/$ROOTFS_NAME && chown -R $(termux_uidgid) $DEPLOY_TMP"
fi
termux_script "$DEPLOY_TMP/termux-setup.sh"
"${ADB[@]}" shell su 0 test -d "$ROOTFS/usr" || die "$DISTRO rootfs missing after proot-distro install"

# proot-run.sh: thin wrapper to execute a rootfs script as the Termux user.
write_termux_prelude > "$HOST_TMP/proot-run.sh"
cat >> "$HOST_TMP/proot-run.sh" <<'EOF'
exec proot-distro login DISTRO_NAME -- /bin/sh "$1"
EOF
sed -i "s/DISTRO_NAME/$DISTRO/" "$HOST_TMP/proot-run.sh"
push_termux_file "$HOST_TMP/proot-run.sh" proot-run.sh

# --- [2] Node.js inside proot ----------------------------------------------

echo "[3/9] Ensuring Node.js $NODE_VERSION (linux-$ARCH) inside proot"
cat > "$HOST_TMP/install-node.sh" <<EOF
#!/bin/sh
set -eu
export PATH="/opt/node/bin:/usr/local/bin:\$PATH"
export DEBIAN_FRONTEND=noninteractive
if [ "\$(node --version 2>/dev/null)" = "$NODE_VERSION" ]; then
    echo "node $NODE_VERSION already installed"
    exit 0
fi
apt-get update -qq
apt-get install -y -qq curl xz-utils ca-certificates >/dev/null
cd /tmp
curl -fSL --retry 3 -o 'node-$NODE_VERSION-linux-$ARCH.tar.xz' 'https://nodejs.org/dist/$NODE_VERSION/node-$NODE_VERSION-linux-$ARCH.tar.xz'
curl -fSL --retry 3 -o SHASUMS256.txt 'https://nodejs.org/dist/$NODE_VERSION/SHASUMS256.txt'
grep 'node-$NODE_VERSION-linux-$ARCH.tar.xz' SHASUMS256.txt | sha256sum -c -
mkdir -p /opt/node
tar -xJf 'node-$NODE_VERSION-linux-$ARCH.tar.xz' -C /opt/node --strip-components=1
ln -sf /opt/node/bin/node /usr/local/bin/node
rm -f 'node-$NODE_VERSION-linux-$ARCH.tar.xz' SHASUMS256.txt
node --version
EOF
push_proot_file "$HOST_TMP/install-node.sh" install-node.sh
proot_script "$PROOT_DEPLOY_TMP/install-node.sh"
proot_script "$PROOT_DEPLOY_TMP/check-node.sh" 2>/dev/null || true
cat > "$HOST_TMP/check-node.sh" <<EOF
#!/bin/sh
export PATH="/opt/node/bin:/usr/local/bin:\$PATH"
node --version
EOF
push_proot_file "$HOST_TMP/check-node.sh" check-node.sh
NODE_CHECK="$(proot_script "$PROOT_DEPLOY_TMP/check-node.sh" | tr -d '\r')"
[[ "$NODE_CHECK" == "$NODE_VERSION" ]] || die "Node.js $NODE_VERSION is not available inside proot (got: $NODE_CHECK)"

# --- [3] runtime tarball -----------------------------------------------------

echo "[4/9] Unpacking the runtime tarball into the rootfs"
# Extraction must use Termux's GNU tar as the Termux user: Android's toybox
# tar cannot recreate the pnpm hardlink entries in node_modules. Any stale
# root-owned tree from a previous attempt is removed first.
"${ADB[@]}" push "$TARBALL" /data/local/tmp/osnative-runtime.tar.gz >/dev/null
run_root "rm -rf $RUNTIME_INCOMING && mv /data/local/tmp/osnative-runtime.tar.gz $DEPLOY_TMP/osnative-runtime.tar.gz && chown -R $(termux_uidgid) $DEPLOY_TMP $ROOTFS/root"
write_termux_prelude > "$HOST_TMP/extract-runtime.sh"
cat >> "$HOST_TMP/extract-runtime.sh" <<EOF
mkdir -p '$RUNTIME_INCOMING'
tar -xzf '$DEPLOY_TMP/osnative-runtime.tar.gz' -C '$RUNTIME_INCOMING' --strip-components=1
rm -f '$DEPLOY_TMP/osnative-runtime.tar.gz'
EOF
push_termux_file "$HOST_TMP/extract-runtime.sh" extract-runtime.sh
termux_script "$DEPLOY_TMP/extract-runtime.sh"
run_root "test -f $RUNTIME_INCOMING/start.mjs && test -f $RUNTIME_INCOMING/dsh-osnative/lib/index.js" \
    || die "staged runtime payload is incomplete"
# Stop the old process before moving state or changing its executable tree.
run_root "pkill -f 'proot.*osnative-runtime/ondevice/start-runtime.sh' || true; pkill -f 'node start.mjs' || true"
for _ in $(seq 1 30); do
    run_root 'grep -qi ":923D .* 0A " /proc/net/tcp /proc/net/tcp6' 2>/dev/null || break
    sleep 1
done
if run_root 'grep -qi ":923D .* 0A " /proc/net/tcp /proc/net/tcp6' 2>/dev/null; then
    die "previous runtime is still listening on 37437"
fi
run_root "set -eu
if [ -d $RUNTIME_DST/.state ] && [ ! -L $RUNTIME_DST/.state ]; then
    [ ! -e $STATE_DST ] || { echo 'conflicting runtime state directories' >&2; exit 1; }
    mv $RUNTIME_DST/.state $STATE_DST
fi
mkdir -p $STATE_DST
chmod 700 $STATE_DST
ln -s ../osnative-state $RUNTIME_INCOMING/.state
rm -rf $RUNTIME_DST.previous
if [ -d $RUNTIME_DST ]; then mv $RUNTIME_DST $RUNTIME_DST.previous; fi
mv $RUNTIME_INCOMING $RUNTIME_DST"
chown_termux
cat > "$HOST_TMP/check-payload.sh" <<'EOF'
#!/bin/sh
test -f /root/osnative-runtime/start.mjs && test -f /root/osnative-runtime/dsh-osnative/lib/index.js
EOF
push_proot_file "$HOST_TMP/check-payload.sh" check-payload.sh
proot_script "$PROOT_DEPLOY_TMP/check-payload.sh" || die "runtime payload is incomplete inside proot"

# --- [4] bridge executor probe ----------------------------------------------

echo "[5/9] Probing the AppFunctions bridge executor"
cat > "$HOST_TMP/probe-su.sh" <<'EOF'
#!/bin/sh
/system/xbin/su -c id 2>&1 || true
EOF
push_proot_file "$HOST_TMP/probe-su.sh" probe-su.sh
BRIDGE_ENV=""
if proot_script "$PROOT_DEPLOY_TMP/probe-su.sh" | grep -q 'uid=0'; then
    echo "      su mode: /system/xbin/su accepts the Termux uid"
    BRIDGE_ENV="OSA_APPFN_BRIDGE_EXEC=su"
else
    echo "      su rejected the Termux uid; setting up the adb loopback fallback"
    "${ADB[@]}" tcpip 5555 >/dev/null 2>&1 || true
    sleep 2
    cat > "$HOST_TMP/adb-loopback.sh" <<'EOF'
#!/bin/sh
set -eu
export PATH="/opt/node/bin:/usr/local/bin:$PATH"
command -v adb >/dev/null 2>&1 || { apt-get update -qq; apt-get install -y -qq adb >/dev/null 2>&1 || apt-get install -y -qq android-tools-adb >/dev/null; }
adb connect 127.0.0.1:5555 >/dev/null 2>&1 || true
cat /root/.android/adbkey.pub
EOF
    push_proot_file "$HOST_TMP/adb-loopback.sh" adb-loopback.sh
    PUBKEY="$(proot_script "$PROOT_DEPLOY_TMP/adb-loopback.sh" | tr -d '\r')"
    [[ -n "$PUBKEY" ]] || die "adb client key was not generated inside proot"
    run_root "grep -qF \"$PUBKEY\" /data/misc/adb/adb_keys 2>/dev/null || echo \"$PUBKEY\" >> /data/misc/adb/adb_keys"
    "${ADB[@]}" shell su 0 setprop ctl.restart adbd
    sleep 3
    "${ADB[@]}" wait-for-device
    cat > "$HOST_TMP/adb-loopback-check.sh" <<'EOF'
#!/bin/sh
adb connect 127.0.0.1:5555 >/dev/null 2>&1 || true
adb -s 127.0.0.1:5555 shell id
EOF
    push_proot_file "$HOST_TMP/adb-loopback-check.sh" adb-loopback-check.sh
    proot_script "$PROOT_DEPLOY_TMP/adb-loopback-check.sh" | grep -q 'uid=' \
        || die "adb loopback authorization failed"
    BRIDGE_ENV="OSA_APPFN_BRIDGE_EXEC=adb
OSA_ANDROID_SERIAL=127.0.0.1:5555"
fi

# --- [5] model credentials ----------------------------------------------------

echo "[6/9] Preserving device model configuration, or provisioning it on first install"
if run_root "test -s $STATE_DST/ondevice.env"; then
    "${ADB[@]}" exec-out su 0 cat "$STATE_DST/ondevice.env" > "$HOST_TMP/ondevice.env"
else
[[ -f "$MODEL_ENV" ]] || die "model configuration not found: copy .env.example to .env"
PYTHONPATH="$PROJECT_ROOT/src${PYTHONPATH:+:$PYTHONPATH}" python3 - "$MODEL_ENV" <<'PY' > "$HOST_TMP/ondevice.env"
import shlex, sys
from osnativeworld.model_config import runtime_model_env
for key, value in runtime_model_env(dotenv_path=sys.argv[1], environ={}).items():
    print(key + '=' + shlex.quote(value))
PY
fi
printf '\n%s\n' "$BRIDGE_ENV" >> "$HOST_TMP/ondevice.env"
chmod 600 "$HOST_TMP/ondevice.env"
"${ADB[@]}" push "$HOST_TMP/ondevice.env" /data/local/tmp/ondevice.env >/dev/null
run_root "mkdir -p $STATE_DST && mv /data/local/tmp/ondevice.env $STATE_DST/ondevice.env && chmod 700 $STATE_DST && chmod 600 $STATE_DST/ondevice.env"
chown_termux

# --- [6] start the runtime ----------------------------------------------------

# TLS uses an independent real-time anchor; Android keeps the scenario clock.
PYTHONPATH="$PROJECT_ROOT/src${PYTHONPATH:+:$PYTHONPATH}" python3 - "$SERIAL" <<'PY'
import sys
from osnativeworld.benchmark.ondevice_runtime import OnDeviceRuntime
from osnativeworld.benchmark.ondevice_tls_clock import synchronize_tls_clock
synchronize_tls_clock(OnDeviceRuntime(sys.argv[1]))
PY

echo "[7/9] Starting the runtime inside proot"
# State and pairing credentials survive the payload replacement above.
write_termux_prelude > "$HOST_TMP/start-runtime-termux.sh"
cat >> "$HOST_TMP/start-runtime-termux.sh" <<EOF
mkdir -p '$STATE_DST/logs'
setsid nohup proot-distro login $DISTRO -- /bin/sh $PROOT_RUNTIME/ondevice/start-runtime.sh \
    >> '$STATE_DST/logs/launcher.log' 2>&1 < /dev/null &
EOF
push_termux_file "$HOST_TMP/start-runtime-termux.sh" start-runtime-termux.sh
termux_script "$DEPLOY_TMP/start-runtime-termux.sh"

# 37437 = 0x923D. The link listener is the authoritative readiness signal; the
# cordis logger line does not always reach the launcher log.
deadline=$((SECONDS + 180))
link_up=0
while (( SECONDS < deadline )); do
    if run_root 'grep -qi ":923D .* 0A " /proc/net/tcp /proc/net/tcp6' 2>/dev/null; then
        link_up=1
        break
    fi
    sleep 1
done
if [[ $link_up -ne 1 ]]; then
    die "runtime did not open the Android link on the device"
fi
PAIRING_CODE=""
for _ in $(seq 1 30); do
    PAIRING_CODE="$("${ADB[@]}" shell su 0 cat "$STATE_DST/logs/launcher.log" 2>/dev/null | sed -n 's/^Android pairing code: //p' | tail -1 | tr -d '\r')"
    [[ "$PAIRING_CODE" =~ ^[0-9]{8}$ ]] && break
    sleep 1
done
[[ "$PAIRING_CODE" =~ ^[0-9]{8}$ ]] || die "pairing code not found in the runtime launcher log"
echo "      runtime is listening on 127.0.0.1:37437"

# A kernel wake lock keeps the emulator from suspending the proot process;
# Termux:Boot (--boot) re-runs the start entry after reboots.
run_root 'echo osnative_runtime > /sys/power/wake_lock' 2>/dev/null \
    && echo "      wake lock: osnative_runtime" \
    || echo "      warning: could not take /sys/power/wake_lock" >&2

# --- [7] Agent APK and pairing --------------------------------------------------

echo "[8/9] Preparing org.osnative.agent and pairing with 127.0.0.1:37437"
if [[ $SKIP_AGENT -eq 0 ]]; then
    AGENT_APK="$PROJECT_ROOT/apps/osagent/app/build/outputs/apk/debug/app-debug.apk"
    [[ -f "$AGENT_APK" ]] || die "Agent debug APK missing: build apps/osagent first"
    "${ADB[@]}" install -r "$AGENT_APK" >/dev/null
    python3 "$PROJECT_ROOT/scripts/provision_agent_permissions.py" --serial "$SERIAL" >/dev/null \
        || die "agent permission provisioning failed"
fi
"${ADB[@]}" shell am start -W -n org.osnative.agent/.ui.AgentActivity >/dev/null
ENDPOINT_B64="$(printf '127.0.0.1:37437' | base64 -w0)"
PAIR_RESULT="$("${ADB[@]}" shell content call \
    --uri content://org.osnative.agent.research.provider \
    --method benchmark_pair \
    --extra "endpoint_b64:s:$ENDPOINT_B64" \
    --extra "code:s:$PAIRING_CODE")"
python3 -c '
import json, sys
raw = sys.argv[1].strip().removeprefix("Result: ").strip()
prefix, suffix = "Bundle[{result_json=", "}]"
if not raw.startswith(prefix) or not raw.endswith(suffix):
    raise SystemExit("unexpected provider reply: " + raw[:200])
value = json.loads(raw[len(prefix):-len(suffix)])
raise SystemExit(0 if value.get("ok") is True else "pairing failed: " + json.dumps(value))
' "$PAIR_RESULT" || die "benchmark_pair rejected the pairing"
echo "      paired"

if [[ $INSTALL_BOOT -eq 1 ]]; then
    BOOT_APK_LOCAL="$BUILD_ROOT/apks/termux-boot-$TERMUX_BOOT_VERSION.apk"
    if ! "${ADB[@]}" shell pm path com.termux.boot >/dev/null 2>&1; then
        echo "      Installing Termux:Boot $TERMUX_BOOT_VERSION"
        mkdir -p "$BUILD_ROOT/apks"
        [[ -f "$BOOT_APK_LOCAL" ]] || curl -fSL --retry 3 -o "$BOOT_APK_LOCAL" "$TERMUX_BOOT_URL"
        "${ADB[@]}" install -r "$BOOT_APK_LOCAL" >/dev/null
    fi
    write_termux_prelude > "$HOST_TMP/osnative-boot.sh"
    cat >> "$HOST_TMP/osnative-boot.sh" <<EOF
# Autostart the on-device OS-native runtime after boot (installed by
# scripts/android/deploy_runtime_ondevice.sh --boot).
sleep 15
mkdir -p '$STATE_DST/logs'
setsid nohup proot-distro login $DISTRO -- /bin/sh $PROOT_RUNTIME/ondevice/start-runtime.sh \
    >> '$STATE_DST/logs/launcher.log' 2>&1 < /dev/null &
EOF
    "${ADB[@]}" push "$HOST_TMP/osnative-boot.sh" /data/local/tmp/osnative-boot.sh >/dev/null
    run_root "mkdir -p $TERMUX_HOME/.termux/boot && mv /data/local/tmp/osnative-boot.sh $TERMUX_HOME/.termux/boot/osnative-runtime.sh && chmod 700 $TERMUX_HOME/.termux/boot/osnative-runtime.sh"
    chown_termux
fi

# --- [8] verify --------------------------------------------------------------
# Uses an ephemeral, device-specific forward and keeps the bearer token in memory.
echo "[9/9] Verifying device-local ADB, Android link and Accessibility"
python3 "$SCRIPT_DIR/runtime_ondevice.py" initialize --serial "$SERIAL" --no-build-install
if [[ $RUN_QUERY -eq 1 ]]; then
    python3 "$SCRIPT_DIR/runtime_ondevice.py" query --serial "$SERIAL" --text 'Reply with exactly: ondevice ok' --wait-for-completion --wait 300
fi
echo "On-device runtime deployed on $SERIAL; persistent state: /root/osnative-state"
