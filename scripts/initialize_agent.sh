#!/usr/bin/env bash
# Rebuild, start, and reset the single OS-native Agent without touching product-App state.

set -Eeuo pipefail
umask 077

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# The device mode owns only its selected Android instance and preserves state.
OSA_INIT_ARGS=("$@")
for ((osa_arg_index=0; osa_arg_index<${#OSA_INIT_ARGS[@]}; osa_arg_index++)); do
    if [[ ${OSA_INIT_ARGS[osa_arg_index]} == --deployment && ${OSA_INIT_ARGS[osa_arg_index+1]:-} == ondevice ]]; then
        exec python3 "$SCRIPT_DIR/android/runtime_ondevice.py" initialize "${OSA_INIT_ARGS[@]:0:osa_arg_index}" "${OSA_INIT_ARGS[@]:osa_arg_index+2}"
    fi
done
AGENT_DIR="$PROJECT_ROOT/apps/osagent"
RUNTIME_DIR="$PROJECT_ROOT/runtime"
SERIAL="${ADB_SERIAL:-}"
BUILD_INSTALL=1
INSTALL_DEPS=0
RESTART_RUNTIME=0
ENABLE_AGENT=1
WAIT_SECONDS=90
MODEL_OVERRIDE=""

usage() {
    cat <<'EOF'
Usage: scripts/initialize_agent.sh [options]

Rebuild and reinstall org.osnative.agent, start the computer-side runtime,
clear transient Agent test state, enable activation, and verify the connection.
Pairing, Android permissions, historical trajectories, and all product-App data
are preserved. Because the runtime has one active Android link, Agent packages
on other attached emulators are paused until this script targets them again.

Options:
  --deployment ondevice    Operate the installed Android runtime; preserve state and other devices
  --serial SERIAL          Required Android device (or explicit ADB_SERIAL)
  --no-build-install       Keep the currently installed Agent APK
  --install-deps           Run pnpm install --frozen-lockfile first
  --restart-runtime        Restart a runtime previously started by this script
  --model MODEL            Override .env OPENAI_MODEL for this runtime start only
  --leave-disabled         Clear state but do not enable Agent activation
  --wait SECONDS           Connection timeout (default: 90)
  -h, --help               Show this help

When starting a new runtime, the script reads OPENAI_API_KEY,
OPENAI_BASE_URL, and OPENAI_MODEL from $OSNATIVE_ENV_FILE (default: the
repository-root .env), applies an
optional non-persistent --model override, maps them to the runtime-only
OSA_MODEL_* variables, and never prints secret values.
EOF
}

die() {
    echo "ERROR: $*" >&2
    exit 1
}

require_command() {
    command -v "$1" >/dev/null 2>&1 || die "required command not found: $1"
}

ensure_java_environment() {
    if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" ]]; then
        export PATH="$JAVA_HOME/bin:$PATH"
        return
    fi
    if command -v java >/dev/null 2>&1; then
        return
    fi

    local user_dir candidate
    user_dir="$(getent passwd "$(id -u)" | cut -d: -f6)"
    for candidate in \
        "$user_dir/jdk/jdk-17.0.13+11" \
        /usr/lib/jvm/java-17-openjdk-amd64 \
        /opt/android-studio/jbr; do
        if [[ -x "$candidate/bin/java" ]]; then
            export JAVA_HOME="$candidate"
            export PATH="$JAVA_HOME/bin:$PATH"
            return
        fi
    done
    die "JDK 17 was not found; set JAVA_HOME"
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --deployment) [[ ${2:-} == host ]] || die 'deployment must be host or ondevice'; shift 2 ;;
        --serial) SERIAL="${2:?missing value for --serial}"; shift 2 ;;
        --no-build-install) BUILD_INSTALL=0; shift ;;
        --install-deps) INSTALL_DEPS=1; shift ;;
        --restart-runtime) RESTART_RUNTIME=1; shift ;;
        --model) MODEL_OVERRIDE="${2:?missing value for --model}"; shift 2 ;;
        --leave-disabled) ENABLE_AGENT=0; shift ;;
        --wait) WAIT_SECONDS="${2:?missing value for --wait}"; shift 2 ;;
        -h|--help) usage; exit 0 ;;
        *) echo "ERROR: unknown argument: $1" >&2; usage >&2; exit 2 ;;
    esac
done

[[ "$WAIT_SECONDS" =~ ^[1-9][0-9]*$ ]] || die "--wait must be a positive integer"
[[ -n "$SERIAL" ]] || die "explicit --serial or ADB_SERIAL is required; no default device is selected"
[[ "$SERIAL" =~ ^[A-Za-z0-9._:-]+$ ]] || die "invalid Android serial: $SERIAL"
if [[ -n "$MODEL_OVERRIDE" && ! "$MODEL_OVERRIDE" =~ ^[A-Za-z0-9._:/-]+$ ]]; then
    die "invalid model identifier"
fi

require_command adb
require_command curl
require_command node
require_command python3

STATE_DIR="$(PYTHONPATH="$PROJECT_ROOT/src${PYTHONPATH:+:$PYTHONPATH}" python3 -c \
    'from osnativeworld.benchmark.osnative_live import default_runtime_state_root; print(default_runtime_state_root())')" \
    || die 'Cannot resolve the runtime state directory'
export DSH_HOME="$STATE_DIR"
mapfile -t OSA_PORTS < <(PYTHONPATH="$PROJECT_ROOT/src${PYTHONPATH:+:$PYTHONPATH}" python3 -c \
    'from osnativeworld.runtime_endpoints import runtime_ports; print(*runtime_ports(), sep="\n")')
[[ ${#OSA_PORTS[@]} -eq 2 ]] || die 'Invalid runtime ports'
export OSA_LINK_PORT="${OSA_PORTS[0]}" OSA_CLIENT_PORT="${OSA_PORTS[1]}"
LOG_DIR="$STATE_DIR/logs"
LAUNCH_LOG="$LOG_DIR/launcher.log"
PID_FILE="$STATE_DIR/runtime.pid"
CLIENT_TOKEN_FILE="$STATE_DIR/agent-client.token"

python3 "$SCRIPT_DIR/runtime_target.py" --serial "$SERIAL" --state-dir "$STATE_DIR"

ADB=(adb -s "$SERIAL")
"${ADB[@]}" get-state >/dev/null 2>&1 || die "Android device is unavailable: $SERIAL"

API_LEVEL="$("${ADB[@]}" shell getprop ro.build.version.sdk | tr -d '\r')"
[[ "$API_LEVEL" == "37" ]] || die "$SERIAL is API $API_LEVEL; docs/agent requires stock API 37"

mkdir -p "$STATE_DIR" "$LOG_DIR"
chmod 700 "$STATE_DIR" "$LOG_DIR"

select_target_agent() {
    "${ADB[@]}" root >/dev/null
    "${ADB[@]}" wait-for-device
    "${ADB[@]}" shell pm enable --user 0 org.osnative.agent </dev/null >/dev/null
}

ensure_adb_shell_uid() {
    local uid
    uid="$("${ADB[@]}" shell id -u | tr -d '\r')" \
        || die "Cannot inspect the ADB shell identity on $SERIAL"
    if [[ "$uid" == "0" ]]; then
        "${ADB[@]}" unroot >/dev/null \
            || die "Cannot restore the ADB shell identity on $SERIAL"
        "${ADB[@]}" wait-for-device \
            || die "Android device did not reconnect after unroot: $SERIAL"
        uid="$("${ADB[@]}" shell id -u | tr -d '\r')" \
            || die "Cannot inspect the ADB shell identity on $SERIAL"
    fi
    [[ "$uid" == "2000" ]] \
        || die "AppFunction transport requires ADB shell UID 2000 on $SERIAL (got $uid)"
}

verify_appfunctions_ready() {
    python3 -c '
import json, sys
value = json.load(sys.stdin)
bridge = value.get("appfunctions_bridge", {})
raw = sys.argv[2].strip().removeprefix("Result: ").strip()
prefix, suffix = "Bundle[{result_json=", "}]"
if not raw.startswith(prefix) or not raw.endswith(suffix):
    raise SystemExit(1)
adb_result = json.loads(raw[len(prefix):-len(suffix)])
identity = adb_result.get("device_identity", {})
ok = bridge.get("enabled") is True and bridge.get("serial") == sys.argv[1]
ok = ok and bridge.get("transport_ready") is True and bridge.get("transport_uid") == "2000"
ok = ok and adb_result.get("ok") is True and all(identity.get(k) for k in ("device_id", "state_instance_id"))
ok = ok and value.get("device_identity") == identity
raise SystemExit(0 if ok else 1)
' "$1" "$2"
}

append_secure_component() {
    local setting="$1" component="$2" current
    current="$("${ADB[@]}" shell settings get secure "$setting" | tr -d '\r')"
    if [[ -z "$current" || "$current" == "null" ]]; then
        current="$component"
    elif [[ ":$current:" != *":$component:"* ]]; then
        current="$current:$component"
    fi
    "${ADB[@]}" shell settings put secure "$setting" "$current"
}

configure_os_registration() {
    python3 "$SCRIPT_DIR/provision_agent_permissions.py" --serial "$SERIAL"
}

if [[ $BUILD_INSTALL -eq 1 ]]; then
    ensure_java_environment
    echo "[1/6] Building org.osnative.agent"
    (
        cd "$AGENT_DIR"
        ./gradlew :app:assembleDebug --no-daemon
    )
    APK="$AGENT_DIR/app/build/outputs/apk/debug/app-debug.apk"
    [[ -f "$APK" ]] || die "Agent APK was not produced: $APK"
    echo "[2/6] Installing Agent APK on $SERIAL (app data and pairing are preserved)"
    "${ADB[@]}" install -r "$APK" >/dev/null
else
    echo "[1/6] Skipping Agent build/install"
    "${ADB[@]}" shell pm path org.osnative.agent >/dev/null 2>&1 \
        || die "org.osnative.agent is not installed; rerun without --no-build-install"
fi

select_target_agent
configure_os_registration
# Provisioning uses root; AppFunction app_process must run as com.android.shell.
ensure_adb_shell_uid

agent_api_up() {
    local code
    code="$(curl --noproxy '127.0.0.1,localhost' --silent --output /dev/null --write-out '%{http_code}' \
        --max-time 2 "http://127.0.0.1:${OSA_CLIENT_PORT:-37438}/__probe__" || true)"
    [[ "$code" == "401" ]]
}

managed_runtime_pid() {
    [[ -s "$PID_FILE" ]] || return 1
    local pid
    pid="$(<"$PID_FILE")"
    [[ "$pid" =~ ^[1-9][0-9]*$ ]] || return 1
    [[ -r "/proc/$pid/cmdline" ]] || return 1
    [[ "$(readlink -f "/proc/$pid/cwd")" == "$RUNTIME_DIR" ]] || return 1
    tr '\0' ' ' < "/proc/$pid/cmdline" | grep -Fq 'start.mjs' || return 1
    printf '%s\n' "$pid"
}

load_model_config() {
    # An experiment may select its own dotenv (OSNATIVE_ENV_FILE, as the worker pool and
    # benchmark runner do); the Agent runtime must use that same endpoint, key and model.
    local model_env="${OSNATIVE_ENV_FILE:-$PROJECT_ROOT/.env}"
    [[ -f "$model_env" ]] \
        || die "model configuration not found: $model_env (copy .env.example to .env)"

    local -a model_values=()
    local index count
    mapfile -d '' -t model_values < <(
        PYTHONPATH="$PROJECT_ROOT/src${PYTHONPATH:+:$PYTHONPATH}" python3 - "$model_env" "$MODEL_OVERRIDE" <<'PY'
import os, re, sys
from osnativeworld.model_config import read_dotenv, runtime_model_env
values = read_dotenv(sys.argv[1])
overrides = {'OPENAI_MODEL': sys.argv[2]} if sys.argv[2] else {}
if 'OSA_ACTIVATION_MODE' in os.environ:
    overrides['OSA_ACTIVATION_MODE'] = os.environ['OSA_ACTIVATION_MODE']
values.update(runtime_model_env(sys.argv[1], environ=overrides))
values['OPENAI_MODEL'] = values['OSA_MODEL_ID']
entries = []
for key, value in values.items():
    if key in {'DSH_HOME', 'OSA_LINK_PORT', 'OSA_CLIENT_PORT', 'OSA_TRAJECTORY_ROOT', 'OSA_TRAINING_DIR'} or key.startswith('OSA_RATE_LIMIT_'):
        continue  # Worker isolation is inherited from the launcher, never .env.
    if not re.fullmatch(r'[A-Za-z_][A-Za-z0-9_]*', key):
        raise ValueError('Invalid model configuration key')
    if key.startswith(('OPENAI_', 'OSA_', 'OSNATIVEWORLD_', 'DSH_')):
        if any(c in value for c in '\r\n\0'):
            raise ValueError('Model configuration requires single-line values')
        entries.extend((key, value))
sys.stdout.buffer.write(('\0'.join(entries + ['__OSNATIVE_MODEL_CONFIG_OK__']) + '\0').encode())
PY
    )
    count=${#model_values[@]}
    [[ $count -gt 0 && ${model_values[count-1]} == __OSNATIVE_MODEL_CONFIG_OK__ ]] \
        || die "Cannot read model configuration from $model_env"
    unset OPENAI_API_KEY OPENAI_BASE_URL OPENAI_MODEL OPENAI_API_FORMAT
    unset OSA_MODEL_API_KEY OSA_MODEL_BASE_URL OSA_MODEL_ID OSA_MODEL_API
    unset OSA_OBSERVATION_MODE OSA_MODEL_INPUT OSA_MODEL_REASONING_EFFORT OSA_MODEL_TEMPERATURE
    for ((index=0; index<count-1; index+=2)); do
        export "${model_values[index]}=${model_values[index+1]}"
    done
    export DSH_HOME="$STATE_DIR"

    if [[ -n "$MODEL_OVERRIDE" ]]; then
        OPENAI_MODEL="$MODEL_OVERRIDE"
    fi

    [[ -n "${OPENAI_API_KEY:-}" ]] || die "OPENAI_API_KEY is required in $model_env"
    [[ -n "${OPENAI_BASE_URL:-}" ]] || die "OPENAI_BASE_URL is required in $model_env"
    [[ -n "${OPENAI_MODEL:-}" ]] || die "OPENAI_MODEL is required in $model_env"

    export OSA_MODEL_ID="$OPENAI_MODEL"
    export OSA_ANDROID_SERIAL="$SERIAL"
}

if [[ $RESTART_RUNTIME -eq 1 ]]; then
    if PID="$(managed_runtime_pid)"; then
        echo "[3/6] Stopping managed runtime PID $PID"
        kill -TERM "$PID"
        for _ in $(seq 1 50); do
            kill -0 "$PID" >/dev/null 2>&1 || break
            sleep 0.1
        done
        kill -0 "$PID" >/dev/null 2>&1 && die "managed runtime did not stop: PID $PID"
    elif agent_api_up; then
        die "port $OSA_CLIENT_PORT belongs to an unmanaged runtime; stop it explicitly or omit --restart-runtime"
    fi
fi

if agent_api_up; then
    managed_runtime_pid >/dev/null \
        || die "port $OSA_CLIENT_PORT belongs to an unmanaged runtime; stop it before initialization"
    echo "[3/6] Reusing the managed computer runtime"
else
    load_model_config

    if [[ $INSTALL_DEPS -eq 1 || ! -x "$RUNTIME_DIR/node_modules/.bin/tsc" ]]; then
        require_command corepack
        echo "[3/6] Installing pinned runtime dependencies"
        (cd "$RUNTIME_DIR" && corepack pnpm install --frozen-lockfile)
    else
        echo "[3/6] Starting the computer runtime"
    fi

    : > "$LAUNCH_LOG"
    (
        cd "$RUNTIME_DIR"
        nohup setsid node start.mjs >> "$LAUNCH_LOG" 2>&1 < /dev/null &
        printf '%s\n' "$!" > "$PID_FILE"
    )

    HTTP_READY=0
    for _ in $(seq 1 300); do
        if agent_api_up; then HTTP_READY=1; break; fi
        if PID="$(managed_runtime_pid)"; then
            kill -0 "$PID" >/dev/null 2>&1 || break
        fi
        sleep 0.1
    done
    if [[ $HTTP_READY -ne 1 ]]; then
        tail -40 "$LAUNCH_LOG" >&2 || true
        die "runtime did not open 127.0.0.1:$OSA_CLIENT_PORT"
    fi
fi

echo "[4/6] Starting the Android Agent UI and runtime client"
if [[ "$SERIAL" == emulator-* ]]; then
    "${ADB[@]}" reverse "tcp:$OSA_LINK_PORT" "tcp:$OSA_LINK_PORT" >/dev/null
fi
# Open the Activity without force-stopping the package: OS registration was
# provisioned above, and force-stop can tear down its accessibility/listener
# bindings. Runtime/session reset is handled through the authenticated API.
"${ADB[@]}" shell am start -W -n org.osnative.agent/.ui.AgentActivity >/dev/null

for _ in $(seq 1 100); do
    [[ -s "$CLIENT_TOKEN_FILE" ]] && break
    sleep 0.1
done
[[ -s "$CLIENT_TOKEN_FILE" ]] || die "Agent Client token was not created: $CLIENT_TOKEN_FILE"
TOKEN="$(<"$CLIENT_TOKEN_FILE")"
[[ ${#TOKEN} -ge 32 ]] || die "Agent Client token is malformed"

agent_control() {
    local operation="$1"
    curl --noproxy '127.0.0.1,localhost' --fail --silent --show-error --max-time 12 \
        -H "Authorization: Bearer $TOKEN" \
        -H 'Content-Type: application/json' \
        --data "{\"operation\":\"$operation\"}" \
        "http://127.0.0.1:${OSA_CLIENT_PORT:-37438}/v1/control"
}

echo "[5/6] Waiting for the authenticated Android link"
STATUS=""
DEADLINE=$((SECONDS + WAIT_SECONDS))
AUTO_PAIR_AT=$((SECONDS + 5))
AUTO_PAIR_ATTEMPTED=0
while (( SECONDS < DEADLINE )); do
    if STATUS="$(agent_control status 2>/dev/null)" \
        && python3 -c 'import json,sys; raise SystemExit(0 if json.load(sys.stdin).get("ok") is True else 1)' <<< "$STATUS"; then
        break
    fi
    STATUS=""
    if [[ "$SERIAL" == emulator-* && $AUTO_PAIR_ATTEMPTED -eq 0 ]] && (( SECONDS >= AUTO_PAIR_AT )); then
        AUTO_PAIR_ATTEMPTED=1
        echo "Pairing the selected emulator automatically through ADB"
        if ! python3 "$SCRIPT_DIR/pair_agent.py" --serial "$SERIAL" --launcher-log "$LAUNCH_LOG"; then
            echo "Open OS-native Agent and pair manually with 10.0.2.2:$OSA_LINK_PORT; do not share the code below." >&2
            sed -n 's/^Android pairing code: /Android pairing code: /p' "$LAUNCH_LOG" | tail -1 >&2
        fi
    fi
    sleep 1
done
if [[ -z "$STATUS" ]]; then
    PAIRING_HINT="$(sed -n 's/^Android pairing code: /Android pairing code: /p' "$LAUNCH_LOG" | tail -1)"
    [[ -n "$PAIRING_HINT" ]] && echo "$PAIRING_HINT" >&2
    echo "Open org.osnative.agent and pair with 10.0.2.2:$OSA_LINK_PORT if this is a fresh installation." >&2
    die "Android Agent did not connect within ${WAIT_SECONDS}s"
fi

# An authenticated Android link and the host AppFunctions bridge are separate
# transports. Reusing a runtime configured for another device is not safe.
HOST_STATUS="$(curl --noproxy '127.0.0.1,localhost' --fail --silent --show-error --max-time 12 \
    -H "Authorization: Bearer $TOKEN" "http://127.0.0.1:${OSA_CLIENT_PORT:-37438}/v1/status")"
python3 -c '
import json, sys
catalog = json.load(sys.stdin).get("capability_catalog", {})
if catalog.get("ready") is not True:
    raise SystemExit("Capability catalog is not ready: " + str(catalog))
' <<< "$HOST_STATUS" || die "Android is connected but its tool catalog was not accepted"
ADB_IDENTITY="$("${ADB[@]}" shell content call \
    --uri content://org.osnative.agent.research.provider --method benchmark_device_identity)"
verify_appfunctions_ready "$SERIAL" "$ADB_IDENTITY" <<< "$HOST_STATUS" \
    || die "runtime/ADB/AppFunctions transport is not ready with shell UID 2000 on $SERIAL; verify device binding and restart runtime"
echo "Verified: Android link, ADB and AppFunctions target the same running device ($SERIAL)"
python3 "$SCRIPT_DIR/provision_agent_permissions.py" --serial "$SERIAL" --check-only

CLEAR_RESULT="$(agent_control clear)"
python3 -c '
import json, sys
value = json.load(sys.stdin)
ok = value.get("ok") is True and value.get("agent_enabled") is False
ok = ok and value.get("session_count") == 0 and value.get("monitor_count") == 0
raise SystemExit(0 if ok else 1)
' <<< "$CLEAR_RESULT" || die "clear did not produce disabled/zero-session/zero-monitor state: $CLEAR_RESULT"

if [[ $ENABLE_AGENT -eq 1 ]]; then
    ENABLE_RESULT="$(agent_control enable)"
    python3 -c '
import json, sys
value = json.load(sys.stdin)
ok = value.get("ok") is True and value.get("agent_enabled") is True
ok = ok and value.get("session_count") == 0 and value.get("monitor_count") == 0
raise SystemExit(0 if ok else 1)
' <<< "$ENABLE_RESULT" || die "enable did not preserve the clean state: $ENABLE_RESULT"
fi

# Enabled in Settings is not the same as bound: package replacement or a
# stopped/crashed process can leave Android's accessibility registration stale.
# Recover only our component, preserving every other enabled service.
FINAL_STATUS="$(agent_control status)"
if ! python3 -c 'import json,sys; raise SystemExit(0 if json.load(sys.stdin).get("accessibility_connected") is True else 1)' <<< "$FINAL_STATUS"; then
    echo "Rebinding the Agent Accessibility service"
    ACCESSIBILITY_COMPONENT="org.osnative.agent/org.osnative.agent.gui.AgentAccessibilityService"
    ACCESSIBILITY_PREVIOUS="$("${ADB[@]}" shell settings get secure enabled_accessibility_services | tr -d '\r')"
    ACCESSIBILITY_WITHOUT_AGENT="$(python3 -c 'import sys; print(":".join(x for x in sys.argv[1].split(":") if x and x != sys.argv[2] and x != "null"))' "$ACCESSIBILITY_PREVIOUS" "$ACCESSIBILITY_COMPONENT")"
    "${ADB[@]}" shell settings put secure enabled_accessibility_services "${ACCESSIBILITY_WITHOUT_AGENT:-null}"
    sleep 0.3
    append_secure_component enabled_accessibility_services "$ACCESSIBILITY_COMPONENT"
    "${ADB[@]}" shell settings put secure accessibility_enabled 1
    for _ in $(seq 1 20); do
        FINAL_STATUS="$(agent_control status)"
        if python3 -c 'import json,sys; raise SystemExit(0 if json.load(sys.stdin).get("accessibility_connected") is True else 1)' <<< "$FINAL_STATUS"; then break; fi
        sleep 0.5
    done
fi
python3 -c 'import json,sys; raise SystemExit(0 if json.load(sys.stdin).get("accessibility_connected") is True else 1)' <<< "$FINAL_STATUS" \
    || die "Agent Accessibility service is registered but not connected; GUI is unavailable"

echo "[6/6] Verifying OS registration"
ACCESSIBILITY="$("${ADB[@]}" shell settings get secure enabled_accessibility_services | tr -d '\r')"
NOTIFICATIONS="$("${ADB[@]}" shell settings get secure enabled_notification_listeners | tr -d '\r')"
ASSISTANT="$("${ADB[@]}" shell settings get secure voice_interaction_service | tr -d '\r')"
ASSISTANT_ROLE="$("${ADB[@]}" shell cmd role get-role-holders android.app.role.ASSISTANT | tr -d '\r')"

[[ "$ACCESSIBILITY" == *"org.osnative.agent/org.osnative.agent.gui.AgentAccessibilityService"* ]] \
    || die "Agent Accessibility service is not enabled"
[[ "$NOTIFICATIONS" == *"org.osnative.agent/org.osnative.agent.notifications.AgentNotificationListener"* ]] \
    || die "Agent Notification Listener is not enabled"
[[ "$ASSISTANT" == "org.osnative.agent/.assistant.AgentVoiceInteractionService" ]] \
    || die "Agent VoiceInteractionService is not active"
[[ "$ASSISTANT_ROLE" == *"org.osnative.agent"* ]] \
    || die "Agent does not hold the Android Assistant role"

echo "Agent initialized on $SERIAL:"
python3 -m json.tool <<< "$FINAL_STATUS"
echo "Runtime launcher log: $LAUNCH_LOG"
