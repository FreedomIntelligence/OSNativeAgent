#!/usr/bin/env bash
# Start and stabilize the canonical WSL-hosted Android 17 / API 37 emulator.

set -Eeuo pipefail
umask 077

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

EXPECTED_EMULATOR_REVISION=37.1.11
EXPECTED_PLATFORM_TOOLS_REVISION=37.0.1
TASK_SNAPSHOT_TRANSACTION=137

AVD_NAME="OSNativeWorld_API37_Dev"
PORT=5554
BOOT_TIMEOUT_S=180
STABILITY_WINDOW_S=8
DETACH=0
SHOW_WINDOW=0
MEMORY_MB="${OSNATIVE_PHONE_MEMORY_MB:-3072}"
CPU_CORES="${OSNATIVE_PHONE_CORES:-4}"
WIFI_BACKEND="default"
original_args=( "$@" )

usage() {
    cat <<'EOF'
Usage: scripts/start_emulator.sh [options]

Options:
  --name AVD          Existing API 37 AVD (default: OSNativeWorld_API37_Dev)
  --port PORT         Even emulator console port (default: 5554)
  --timeout SECONDS   Boot timeout (default: 180)
  --memory-mb MB      Android RAM for a cold boot (default: $OSNATIVE_PHONE_MEMORY_MB or 3072; minimum: 1024)
  --cores N           Virtual CPUs for a cold boot (default: $OSNATIVE_PHONE_CORES or 4)
  --wifi-backend MODE Wi-Fi backend: default, legacy, or netsim (cold boot only)
  --window            Open the graphical emulator window (default: headless)
  --detach            Return after checks instead of supervising the process
  -h, --help          Show this help

The script starts the emulator, waits for Android to boot, disables the API 37
task-snapshot path that crashes under WSL gfxstream, and checks framework
process stability. By default it then supervises the emulator in the current
terminal; use another terminal for experiments. If the requested device is
already online, it only validates and stabilizes that device.
EOF
}

die() {
    echo "ERROR: $*" >&2
    exit 1
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --name) AVD_NAME="${2:?missing value for --name}"; shift 2 ;;
        --port) PORT="${2:?missing value for --port}"; shift 2 ;;
        --timeout) BOOT_TIMEOUT_S="${2:?missing value for --timeout}"; shift 2 ;;
        --memory-mb) MEMORY_MB="${2:?missing value for --memory-mb}"; shift 2 ;;
        --cores) CPU_CORES="${2:?missing value for --cores}"; shift 2 ;;
        --wifi-backend) WIFI_BACKEND="${2:?missing value for --wifi-backend}"; shift 2 ;;
        --window) SHOW_WINDOW=1; shift ;;
        --detach) DETACH=1; shift ;;
        -h|--help) usage; exit 0 ;;
        *) die "unknown argument: $1" ;;
    esac
done

[[ "$AVD_NAME" =~ ^[A-Za-z0-9._-]+$ ]] || die "invalid AVD name: $AVD_NAME"
[[ "$PORT" =~ ^[0-9]+$ ]] || die "port must be numeric"
(( PORT >= 5554 && PORT <= 5682 && PORT % 2 == 0 )) \
    || die "port must be an even emulator console port between 5554 and 5682"
[[ "$BOOT_TIMEOUT_S" =~ ^[0-9]+$ ]] && (( BOOT_TIMEOUT_S > 0 )) \
    || die "timeout must be a positive integer"
[[ "$MEMORY_MB" =~ ^[0-9]+$ ]] && (( MEMORY_MB >= 1024 )) \
    || die "memory-mb must be an integer of at least 1024"
[[ "$CPU_CORES" =~ ^[0-9]+$ ]] && (( CPU_CORES >= 1 )) \
    || die "cores must be a positive integer"
case "$WIFI_BACKEND" in
    default|legacy|netsim) ;;
    *) die "wifi-backend must be default, legacy, or netsim" ;;
esac

ANDROID_SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
EMULATOR="$ANDROID_SDK/emulator/emulator"
ADB="$ANDROID_SDK/platform-tools/adb"
SERIAL="emulator-$PORT"
LOG_DIR="$PROJECT_ROOT/.agent/logs"
LOG_PATH="$LOG_DIR/emulator_${AVD_NAME}_${PORT}.log"

[[ -x "$EMULATOR" ]] || die "Android emulator was not found: $EMULATOR"
[[ -x "$ADB" ]] || die "ADB was not found: $ADB"

emulator_revision="$($EMULATOR -version 2>&1 | sed -nE 's/^Android emulator version ([^ ]+).*/\1/p' | head -1)"
[[ "$emulator_revision" == "$EXPECTED_EMULATOR_REVISION"* ]] \
    || die "expected emulator $EXPECTED_EMULATOR_REVISION, found ${emulator_revision:-unknown}"
platform_tools_revision="$($ADB version 2>&1 | sed -nE 's/^Version ([0-9.]+).*/\1/p' | head -1)"
[[ "$platform_tools_revision" == "$EXPECTED_PLATFORM_TOOLS_REVISION" ]] \
    || die "expected platform-tools $EXPECTED_PLATFORM_TOOLS_REVISION, found ${platform_tools_revision:-unknown}"

if [[ "${OSA_DEPLOY_LEASE_HELD:-}" != "$SERIAL" ]]; then
    exec "$PROJECT_ROOT/.venv/bin/python" - "$PROJECT_ROOT" "$SERIAL" "$SCRIPT_DIR/start_emulator.sh" "${original_args[@]}" <<'PY'
import os, subprocess, sys
from pathlib import Path
root, serial, script, *arguments = sys.argv[1:]
sys.path.insert(0, str(Path(root) / 'src'))
from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease
with BenchmarkDeviceLease.acquire(serial=serial, run_id='start-emulator', runner='stable-emulator-start'):
    result = subprocess.call(['bash', script, *arguments], env={**os.environ, 'OSA_DEPLOY_LEASE_HELD': serial})
raise SystemExit(result)
PY
fi

# Cold boots compete with SystemUI service startup deadlines. Serialize the
# complete boot/health phase across launchers; scenario execution stays parallel.
mkdir -p "$PROJECT_ROOT/.agent/locks"
exec {boot_lock_fd}>"$PROJECT_ROOT/.agent/locks/android-cold-boot.lock"
flock -w 600 "$boot_lock_fd" || die "another emulator startup still owns the boot lock"

adb_target() {
    "$ADB" -s "$SERIAL" "$@"
}

device_online() {
    [[ "$(adb_target get-state 2>/dev/null || true)" == "device" ]]
}

started_here=0
emulator_pid=""

cleanup_failed_launch() {
    local status=$?
    if (( status != 0 && started_here == 1 )); then
        adb_target emu kill >/dev/null 2>&1 || true
        if [[ -n "$emulator_pid" ]]; then
            kill "$emulator_pid" >/dev/null 2>&1 || true
        fi
    fi
    exit "$status"
}
trap cleanup_failed_launch EXIT

if device_online; then
    [[ "$WIFI_BACKEND" == "default" ]] \
        || die "explicit Wi-Fi backend selection requires a cold boot; existing device left unchanged"
    echo "Using existing device: $SERIAL"
    echo "Memory is unchanged for an existing device; --memory-mb applies to cold boots only."
else
    $EMULATOR -list-avds | grep -Fxq "$AVD_NAME" || die "AVD does not exist: $AVD_NAME"
    mkdir -p "$LOG_DIR"
    echo "Starting $AVD_NAME as $SERIAL"
    echo "Android guest RAM: $MEMORY_MB MiB; vCPUs: $CPU_CORES"
    echo "Emulator log: $LOG_PATH"
    emulator_args=(
        -avd "$AVD_NAME" \
        -port "$PORT" \
        -memory "$MEMORY_MB" -cores "$CPU_CORES" \
        -no-audio -no-snapstorage -no-boot-anim \
        -gpu swiftshader -feature -Vulkan \
        -feature GLDirectMem \
        -feature HasSharedSlotsHostMemoryAllocator \
        -screen multi-touch
    )
    # SDK-supported fallback for netsimd proxy-timeout crashes. Guest Wi-Fi
    # remains enabled; existing proxy configuration is left untouched.
    # Default deliberately preserves the SDK choice for existing callers.
    case "$WIFI_BACKEND" in
        legacy) emulator_args+=( -feature -WiFiPacketStream ) ;;
        netsim) emulator_args+=( -feature WiFiPacketStream ) ;;
    esac
    echo "Wi-Fi backend: $WIFI_BACKEND"
    if (( SHOW_WINDOW == 0 )); then
        emulator_args+=( -no-window )
    else
        echo "Emulator window: enabled"
    fi
    # A detached emulator must also leave the launcher's process group; nohup
    # alone does not survive a job/session supervisor cleaning up that group.
    nohup setsid "$EMULATOR" "${emulator_args[@]}" \
        >"$LOG_PATH" 2>&1 </dev/null {boot_lock_fd}>&- &
    emulator_pid=$!
    started_here=1
fi

deadline=$((SECONDS + BOOT_TIMEOUT_S))
while (( SECONDS < deadline )); do
    if device_online; then
        boot_completed="$(adb_target shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')"
        [[ "$boot_completed" == "1" ]] && break
    fi
    if (( started_here == 1 )) && ! kill -0 "$emulator_pid" 2>/dev/null; then
        tail -n 80 "$LOG_PATH" >&2 || true
        die "emulator exited before Android boot completed"
    fi
    sleep 2
done

device_online || die "$SERIAL did not become ready within ${BOOT_TIMEOUT_S}s"
[[ "$(adb_target shell getprop sys.boot_completed | tr -d '\r')" == "1" ]] \
    || die "$SERIAL did not complete Android boot within ${BOOT_TIMEOUT_S}s"
[[ "$(adb_target shell getprop ro.build.version.sdk | tr -d '\r')" == "37" ]] \
    || die "$SERIAL is not API 37"
[[ "$(adb_target shell getprop ro.kernel.qemu | tr -d '\r')" == "1" ]] \
    || die "$SERIAL is not an Android emulator"
actual_avd="$(adb_target emu avd name | head -1 | tr -d '\r')"
[[ "$actual_avd" == "$AVD_NAME" ]] || die "$SERIAL belongs to $actual_avd, not $AVD_NAME"

framework_is_stable() {
    local system_server_before surfaceflinger_before system_server_after surfaceflinger_after
    system_server_before="$(adb_target shell pidof system_server | tr -d '\r')"
    surfaceflinger_before="$(adb_target shell pidof surfaceflinger | tr -d '\r')"
    [[ "$system_server_before" =~ ^[0-9]+$ ]] || return 1
    [[ "$surfaceflinger_before" =~ ^[0-9]+$ ]] || return 1
    sleep "$STABILITY_WINDOW_S"
    system_server_after="$(adb_target shell pidof system_server | tr -d '\r')"
    surfaceflinger_after="$(adb_target shell pidof surfaceflinger | tr -d '\r')"
    [[ "$system_server_before" == "$system_server_after" \
        && "$surfaceflinger_before" == "$surfaceflinger_after" ]]
}

# Android 17 image CE2A.260420.019 aborts system_server in
# TaskSnapshotPersister under the WSL gfxstream path. This exact hidden API is
# read from the image's IWindowManager contract; transaction 137 is
# setTaskSnapshotEnabled(boolean). It is evaluator setup state, is not exposed
# to the Agent, and must be restored after every system_server restart.
snapshot_result="$(adb_target shell service call window "$TASK_SNAPSHOT_TRANSACTION" i32 0 2>&1)"
[[ "$snapshot_result" == Result:* && "$snapshot_result" != *Exception* ]] \
    || die "could not disable API 37 task snapshots: $snapshot_result"

window_dump="$(adb_target shell dumpsys window 2>&1)"
task_snapshot_state="$(awk '
    /mSnapshotEnabled=/ { state=$0; next }
    /SnapshotCache Task/ { gsub(/^[[:space:]]+|[[:space:]]+$/, "", state); print state; exit }
' <<< "$window_dump")"
[[ "$task_snapshot_state" == "mSnapshotEnabled=false" ]] \
    || die "task-snapshot disable readback failed: ${task_snapshot_state:-missing}"

framework_is_stable || die "Android framework processes changed during the stability window"

health_output="$LOG_DIR/health_${AVD_NAME}_${PORT}_$(date +%s%N).json"
mkdir -p "$LOG_DIR"
"$PROJECT_ROOT/.venv/bin/python" "$PROJECT_ROOT/scripts/verify_android_health.py" \
    --serial "$SERIAL" --adb "$ADB" --stability-window 8 --lease-held \
    --output "$health_output" || die "Android framework health failed; preserve logs and repair before RESET"

crash_dump="$(adb_target logcat -d -b crash -t 500 2>&1 || true)"
if grep -Eq 'TaskSnapshotPer|hasReadColorBufferDma|Cmdline: system_server' <<< "$crash_dump"; then
    die "system_server crash evidence exists in the current boot; restart with this script"
fi

echo "Ready: $SERIAL / $AVD_NAME / API 37"
echo "Task snapshots: disabled and read back"
echo "Framework: stable for ${STABILITY_WINDOW_S}s"
echo "Framework health report: $health_output"
flock -u "$boot_lock_fd"
exec {boot_lock_fd}>&-

if (( started_here == 1 && DETACH == 0 )); then
    echo "Supervising emulator PID $emulator_pid; keep this terminal open."
    wait "$emulator_pid"
fi

trap - EXIT
