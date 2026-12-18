#!/usr/bin/env bash
# Build and install one frozen OS-native phone profile on one explicit emulator.

set -Eeuo pipefail
umask 077

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
CATALOG="$PROJECT_ROOT/src/osnativeworld/benchmark/catalog/mobile_world_catalog.json"
SERIAL=""
PROFILE=""
BUILD_APKS=1
FRESH=0
RESET_WORLD=0
HIDE_PREINSTALLED=1
original_args=("$@")

usage() {
    cat <<'EOF'
Usage: scripts/install_apks.sh --serial SERIAL --profile PROFILE [options]

Profiles:
  dynamicworld-13   Frozen 13-App World/reset set: 11 product + Calendar/Messages
  osnative-18       Complete phone: 11 product + 7 system Apps
  agent-base        The single org.osnative.agent APK only
  system-apps       Five additional system surfaces; Calendar/Messages are in dw13
  bundled-apps      Additional published Apps, including Email

Options:
  --no-build        Install existing debug APKs without rebuilding
  --keep-preinstalled  Skip hiding selected preinstalled launcher entries
  --reset           RESET the selected product/system baseline
  --fresh           Reinstall workspace APKs, normalize launcher icons, and
                    RESET the selected baseline; system-image Apps are verified
  -h, --help        Show this help

Examples:
  scripts/install_apks.sh --serial emulator-5556 --profile dynamicworld-13 --fresh
  scripts/install_apks.sh --serial emulator-5556 --profile osnative-18 --fresh
  scripts/install_apks.sh --serial emulator-5556 --profile agent-base
  scripts/install_apks.sh --serial emulator-5556 --profile system-apps

Every world-profile install enables missing required launchers and verifies them.
World profiles hide selected preinstalled consumer-App launcher components.
Required/registered Apps are protected; no packages are uninstalled.
Other extra launchers remain record-only warnings. Use --keep-preinstalled to skip.
The dynamicworld-13 and osnative-18 profiles never install Gallery, Harness,
AgentHost, Termux, test APKs, mkeep, or mths. Files and Photos are pinned parts
of the API 37 system image and are never replaced by workspace APKs. Agent
runtime startup is a separate step: scripts/initialize_agent.sh --serial SERIAL.
EOF
}

die() {
    echo "ERROR: $*" >&2
    exit 1
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --serial) SERIAL="${2:?missing value for --serial}"; shift 2 ;;
        --profile) PROFILE="${2:?missing value for --profile}"; shift 2 ;;
        --no-build) BUILD_APKS=0; shift ;;
        --keep-preinstalled) HIDE_PREINSTALLED=0; shift ;;
        --reset) RESET_WORLD=1; shift ;;
        --fresh) FRESH=1; RESET_WORLD=1; shift ;;
        -h|--help) usage; exit 0 ;;
        *) die "unknown argument: $1" ;;
    esac
done

[[ -n "$SERIAL" ]] || die "--serial is required"
[[ "$SERIAL" =~ ^[A-Za-z0-9._:-]+$ ]] || die "invalid Android serial: $SERIAL"
case "$PROFILE" in
    dynamicworld-13|osnative-18|agent-base|system-apps|bundled-apps) ;;
    "") die "--profile is required" ;;
    *) die "unsupported profile: $PROFILE" ;;
esac
[[ $PROFILE != agent-base || $RESET_WORLD -eq 0 ]] \
    || die "--reset/--fresh do not apply to agent-base"
[[ $PROFILE != bundled-apps || $RESET_WORLD -eq 0 ]] \
    || die "--reset/--fresh do not apply to bundled-apps; use the App's World command explicitly"

PYTHON_BIN="$PROJECT_ROOT/.venv/bin/python"
[[ -x "$PYTHON_BIN" ]] || PYTHON_BIN=python3
if [[ "${OSA_DEPLOY_LEASE_HELD:-}" != "$SERIAL" ]]; then
    exec "$PYTHON_BIN" - "$PROJECT_ROOT" "$SERIAL" "$SCRIPT_DIR/install_apks.sh" "${original_args[@]}" <<'PY'
import os, subprocess, sys
from pathlib import Path
root, serial, script, *arguments = sys.argv[1:]
sys.path.insert(0, str(Path(root) / 'src'))
from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease
with BenchmarkDeviceLease.acquire(serial=serial, run_id='install-apks', runner='phone-app-install'):
    result = subprocess.call(['bash', script, *arguments], env={**os.environ, 'OSA_DEPLOY_LEASE_HELD': serial})
raise SystemExit(result)
PY
fi

command -v adb >/dev/null 2>&1 || die "adb was not found"
command -v python3 >/dev/null 2>&1 || die "python3 was not found"
ADB=(adb -s "$SERIAL")
"${ADB[@]}" get-state >/dev/null 2>&1 || die "device is unavailable: $SERIAL"
API_LEVEL="$("${ADB[@]}" shell getprop ro.build.version.sdk | tr -d '\r')"
[[ "$API_LEVEL" == 37 ]] || die "$SERIAL is API $API_LEVEL; frozen profiles require API 37"
[[ "$("${ADB[@]}" shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]] \
    || die "$SERIAL is not an Android emulator"

ensure_java() {
    if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" ]]; then
        export PATH="$JAVA_HOME/bin:$PATH"
        return
    fi
    local candidate
    for candidate in \
        "$HOME/jdk/jdk-17.0.13+11" \
        /usr/lib/jvm/java-17-openjdk-amd64 \
        /opt/android-studio/jbr; do
        if [[ -x "$candidate/bin/java" ]]; then
            export JAVA_HOME="$candidate"
            export PATH="$JAVA_HOME/bin:$PATH"
            return
        fi
    done
    command -v java >/dev/null 2>&1 || die "JDK 17 was not found; set JAVA_HOME"
}

EXPECTED_WORLD_IDS="calendar fooddelivery healthmanager hotelbooking mdidi mgaode mqq mweibo payment shopping smarthome sms ticketbooking"
EXPECTED_SYSTEM_IDS="alarm notes files collections photos"
APP_ROWS=""
if [[ "$PROFILE" == dynamicworld-13 || "$PROFILE" == osnative-18 || "$PROFILE" == system-apps ]]; then
    APP_ROWS="$(python3 - "$CATALOG" "$PROFILE" "$EXPECTED_WORLD_IDS" "$EXPECTED_SYSTEM_IDS" <<'PY'
import json
import sys

catalog = json.load(open(sys.argv[1], encoding="utf-8"))
requested = sys.argv[2]
world_apps = set(sys.argv[3].split())
systems = tuple(sys.argv[4].split())
profile_name = "dynamicworld-13" if requested == "dynamicworld-13" else "osnative-18"
profile = catalog["profiles"].get(profile_name)
if not isinstance(profile, dict):
    raise SystemExit(f"catalog is missing profiles.{profile_name}")
profile_ids = [
    *profile.get("first_party", []),
    *profile.get("external", []),
    *profile.get("system", []),
]
if requested == "dynamicworld-13":
    ids = profile_ids
    expected = world_apps
elif requested == "system-apps":
    ids = list(profile.get("system", []))
    expected = set(systems)
else:
    ids = profile_ids
    expected = world_apps | set(systems)
expected_count = {"dynamicworld-13": 13, "system-apps": 5, "osnative-18": 18}[requested]
if len(ids) != expected_count or set(ids) != expected:
    raise SystemExit(f"frozen {requested} roster mismatch: {ids}")
if requested != "dynamicworld-13" and tuple(profile.get("system", [])) != systems:
    raise SystemExit(f"frozen system roster order mismatch: {profile.get('system', [])}")
apps = {app["id"]: app for app in catalog["apps"]}
for app_id in ids:
    app = apps[app_id]
    print("\t".join((
        app_id,
        app["install_selector"],
        app["package"],
        app.get("install_source", "workspace_apk"),
        str(app.get("frozen_version_name", "-")),
        str(app.get("frozen_apk_sha256", "-")),
    )))
PY
)" || die "could not load frozen $PROFILE roster"
elif [[ "$PROFILE" == agent-base ]]; then
    APP_ROWS=$'osagent\tosagent\torg.osnative.agent\tworkspace_apk\t-\t-'
elif [[ "$PROFILE" == bundled-apps ]]; then
    if [[ $BUILD_APKS -eq 0 ]]; then
        "$PYTHON_BIN" "$SCRIPT_DIR/osnative_apps.py" prepare-bundled
    fi
    APP_ROWS="$("$PYTHON_BIN" "$SCRIPT_DIR/osnative_apps.py" bundled-rows)" \
        || die "could not load published Apps"
    if [[ -z "$APP_ROWS" ]]; then
        echo "No additional published Apps."
        exit 0
    fi
fi

mapfile -t APPS <<< "$APP_ROWS"
case "$PROFILE" in
    dynamicworld-13) [[ ${#APPS[@]} -eq 13 ]] || die "dynamicworld-13 must contain exactly 13 Apps" ;;
    osnative-18) [[ ${#APPS[@]} -eq 18 ]] || die "osnative-18 must contain exactly 18 Apps" ;;
    system-apps) [[ ${#APPS[@]} -eq 5 ]] || die "system-apps must contain exactly five Apps" ;;
    agent-base) [[ ${#APPS[@]} -eq 1 ]] || die "agent-base must contain exactly one App" ;;
    bundled-apps) [[ ${#APPS[@]} -gt 0 ]] || die "bundled-apps has no Apps" ;;
esac

echo "Target emulator: $SERIAL (API 37)"
echo "Install profile: $PROFILE"
echo "Build APKs:     $([[ $BUILD_APKS -eq 1 ]] && echo yes || echo no)"
echo "Fresh profile:  $([[ $FRESH -eq 1 ]] && echo yes || echo no)"
echo "RESET baseline: $([[ $RESET_WORLD -eq 1 ]] && echo yes || echo no)"
echo "Apps:"
for row in "${APPS[@]}"; do
    IFS=$'\t' read -r app_id _ package source _ _ <<< "$row"
    printf '  %-15s %-42s %s\n' "$app_id" "$package" "$source"
done

apk_path() {
    local module="$1"
    case "$module" in
        alarm|notes|collections)
            printf '%s/apps/%s/app/build/outputs/apk/debug/%s-debug.apk\n' \
                "$PROJECT_ROOT" "$module" "$module"
            ;;
        *) printf '%s/apps/%s/app/build/outputs/apk/debug/app-debug.apk\n' "$PROJECT_ROOT" "$module" ;;
    esac
}

if [[ $BUILD_APKS -eq 1 ]]; then
    ensure_java
    for row in "${APPS[@]}"; do
        IFS=$'\t' read -r app_id module _ source _ _ <<< "$row"
        if [[ "$source" == system_image ]]; then
            echo "==> Using frozen API 37 system image for $app_id"
            continue
        fi
        echo "==> Building $app_id"
        if [[ "$module" == alarm || "$module" == notes || "$module" == collections ]]; then
            (
                cd "$PROJECT_ROOT/apps/osagent"
                ./gradlew ":$module:assembleDebug" --no-daemon --console=plain --quiet
            )
        else
            [[ -x "$PROJECT_ROOT/apps/$module/gradlew" ]] \
                || die "missing Gradle wrapper for $app_id"
            (
                cd "$PROJECT_ROOT/apps/$module"
                ./gradlew :app:assembleDebug --no-daemon --console=plain --quiet
            )
        fi
    done
fi

for row in "${APPS[@]}"; do
    IFS=$'\t' read -r app_id module _ source _ _ <<< "$row"
    [[ "$source" == system_image ]] && continue
    [[ -f "$(apk_path "$module")" ]] || die "missing APK for $app_id: $(apk_path "$module")"
done

EXCLUDED_PACKAGES=(
    com.dynamicworld.gallery
    com.dynamicworld.gallery.test
    com.dynamicworld.harness
    com.dynamicworld.settings
    org.osnative.agenthost
    org.osnative.agenthost.test
    org.osnative.agenthost.core.test
    org.osnative.sandboxhost
    com.termux
    com.phoneuse.mkeep
    com.phoneuse.mths
)

if [[ $FRESH -eq 1 ]]; then
    echo "==> Removing workspace APK state for $PROFILE"
    for row in "${APPS[@]}"; do
        IFS=$'\t' read -r _ _ package source _ _ <<< "$row"
        [[ "$source" == system_image ]] && continue
        "${ADB[@]}" uninstall "$package" >/dev/null 2>&1 || true
    done
    if [[ "$PROFILE" == dynamicworld-13 || "$PROFILE" == osnative-18 ]]; then
        echo "==> Removing packages excluded from the frozen product roster"
        for package in "${EXCLUDED_PACKAGES[@]}"; do
            "${ADB[@]}" uninstall "$package" >/dev/null 2>&1 || true
        done
    fi
fi

for row in "${APPS[@]}"; do
    IFS=$'\t' read -r app_id module package source _ _ <<< "$row"
    if [[ "$source" == system_image ]]; then
        echo "==> Enabling frozen system-image App $app_id ($package)"
        "${ADB[@]}" shell pm enable --user 0 "$package" >/dev/null 2>&1 || true
        continue
    fi
    apk="$(apk_path "$module")"
    echo "==> Installing $app_id ($package)"
    output="$("${ADB[@]}" install -r -t "$apk" 2>&1)" \
        || die "install failed for $app_id: $output"
    [[ "$output" == *Success* ]] || die "install failed for $app_id: $output"
done

grant_if_declared() {
    local package="$1" permission="$2" details
    details="$("${ADB[@]}" shell dumpsys package "$package" 2>/dev/null | tr -d '\r')"
    grep -Fq "$permission" <<< "$details" || return 0
    "${ADB[@]}" shell pm grant "$package" "$permission" >/dev/null 2>&1 \
        || die "could not grant declared permission $permission to $package"
}

verify_grant_if_declared() {
    local package="$1" permission="$2" details
    details="$("${ADB[@]}" shell dumpsys package "$package" 2>/dev/null | tr -d '\r')"
    grep -Fq "$permission" <<< "$details" || return 0
    grep -Fq "$permission: granted=true" <<< "$details" \
        || die "declared runtime permission was not granted: $package $permission"
}

if [[ "$PROFILE" == dynamicworld-13 || "$PROFILE" == osnative-18 ]]; then
    echo "==> Applying the fixed product permissions"
    PRODUCT_PERMISSION_SPECS=(
        com.dynamicworld.fooddelivery:android.permission.ACCESS_COARSE_LOCATION
        com.dynamicworld.fooddelivery:android.permission.ACCESS_FINE_LOCATION
        com.dynamicworld.hotelbooking:android.permission.ACCESS_COARSE_LOCATION
        com.dynamicworld.hotelbooking:android.permission.ACCESS_FINE_LOCATION
        com.phoneuse.mgaode:android.permission.ACCESS_COARSE_LOCATION
        com.phoneuse.mgaode:android.permission.ACCESS_FINE_LOCATION
        com.dynamicworld.smarthome:android.permission.BLUETOOTH_SCAN
        com.dynamicworld.smarthome:android.permission.BLUETOOTH_CONNECT
        com.dynamicworld.healthmanager:android.permission.BLUETOOTH_CONNECT
        com.dynamicworld.calendar:android.permission.READ_CALENDAR
        com.dynamicworld.calendar:android.permission.WRITE_CALENDAR
        com.dynamicworld.sms:android.permission.READ_CONTACTS
        com.dynamicworld.sms:android.permission.WRITE_CONTACTS
    )
    for row in "${APPS[@]}"; do
        IFS=$'\t' read -r _ _ package _ _ _ <<< "$row"
        grant_if_declared "$package" android.permission.POST_NOTIFICATIONS
    done
    for spec in "${PRODUCT_PERMISSION_SPECS[@]}"; do
        package="${spec%%:*}"
        permission="${spec#*:}"
        grant_if_declared "$package" "$permission"
    done
    for row in "${APPS[@]}"; do
        IFS=$'\t' read -r _ _ package _ _ _ <<< "$row"
        verify_grant_if_declared "$package" android.permission.POST_NOTIFICATIONS
    done
    for spec in "${PRODUCT_PERMISSION_SPECS[@]}"; do
        package="${spec%%:*}"
        permission="${spec#*:}"
        verify_grant_if_declared "$package" "$permission"
    done
    echo "World baseline runtime permissions granted and read back"
fi

if [[ "$PROFILE" == bundled-apps ]]; then
    for row in "${APPS[@]}"; do
        IFS=$'\t' read -r app_id _ package _ _ _ <<< "$row"
        grant_if_declared "$package" android.permission.POST_NOTIFICATIONS
        verify_grant_if_declared "$package" android.permission.POST_NOTIFICATIONS
        resolved="$("${ADB[@]}" shell cmd package resolve-activity --brief \
            -a android.intent.action.MAIN -c android.intent.category.LAUNCHER "$package" | tr -d '\r')"
        [[ "$resolved" == *"$package/"* ]] || die "$app_id has no reachable Launcher activity"
    done
fi

if [[ "$PROFILE" == system-apps || "$PROFILE" == osnative-18 ]]; then
    echo "==> Applying OS App runtime permissions"
    grant_if_declared org.osnative.alarm android.permission.POST_NOTIFICATIONS
    verify_grant_if_declared org.osnative.alarm android.permission.POST_NOTIFICATIONS

    "${ADB[@]}" root >/dev/null
    "${ADB[@]}" wait-for-device
    [[ "$("${ADB[@]}" shell id -u | tr -d '\r')" == 0 ]] \
        || die "adbd root is required to expose the frozen Files/Photos launchers"
    "${ADB[@]}" shell pm enable --user 0 \
        com.google.android.documentsui/com.android.documentsui.LauncherActivity >/dev/null
    "${ADB[@]}" shell pm enable --user 0 \
        com.google.android.apps.photos/.home.HomeActivity >/dev/null
    "${ADB[@]}" unroot >/dev/null 2>&1 || true
    "${ADB[@]}" wait-for-device
    [[ "$("${ADB[@]}" shell id -u | tr -d '\r')" == 2000 ]] \
        || die "adbd did not return to the shell identity after system App setup"

    verify_launcher() {
        local app_id="$1" package="$2" expected="$3" resolved
        resolved="$("${ADB[@]}" shell cmd package resolve-activity --brief \
            -a android.intent.action.MAIN -c android.intent.category.LAUNCHER "$package" | tr -d '\r')"
        [[ "$resolved" == *"$expected"* ]] \
            || die "$app_id has no reachable Launcher activity: $resolved"
    }
    verify_binding() {
        local app_id="$1" package="$2" authority="$3" details
        details="$("${ADB[@]}" shell dumpsys package "$package" | tr -d '\r')"
        grep -Fq "[$authority]:" <<< "$details" \
            || die "$app_id binding provider is not registered: $authority"
    }

    verify_launcher alarm org.osnative.alarm org.osnative.alarm/.ui.MainActivity
    verify_launcher notes org.osnative.notes org.osnative.notes/.ui.MainActivity
    verify_launcher files com.google.android.documentsui \
        com.google.android.documentsui/com.android.documentsui.LauncherActivity
    verify_launcher collections org.osnative.collections org.osnative.collections/.ui.MainActivity
    verify_launcher photos com.google.android.apps.photos com.google.android.apps.photos/.home.HomeActivity
    verify_binding alarm org.osnative.alarm org.osnative.alarm.binding
    verify_binding notes org.osnative.notes org.osnative.notes.binding
    verify_binding collections org.osnative.collections org.osnative.collections.binding

    ALARM_PACKAGE="$("${ADB[@]}" shell dumpsys package org.osnative.alarm | tr -d '\r')"
    grep -Fq 'android.permission.USE_EXACT_ALARM: granted=true' <<< "$ALARM_PACKAGE" \
        || die "OS Alarm exact-alarm access is not granted"
    echo "Five system App launchers, three bindings, and Alarm permissions verified"
fi


ensure_home_launcher() {
    local package home_component
    # The HOME surface is infrastructure, not a benchmark product App.  Keep it
    # enabled even while hiding non-roster stock App icons from the app drawer.
    for package in \
        com.google.android.apps.nexuslauncher \
        com.android.launcher3 \
        com.android.launcher; do
        if "${ADB[@]}" shell pm path "$package" >/dev/null 2>&1; then
            "${ADB[@]}" shell pm enable --user 0 "$package" >/dev/null
        fi
    done
    home_component="$(
        "${ADB[@]}" shell cmd package resolve-activity --brief --user 0 \
            -a android.intent.action.MAIN -c android.intent.category.HOME 2>/dev/null \
            | tr -d '\r' \
            | sed -nE 's/^[[:space:]]*([A-Za-z0-9_.]+\/[^[:space:]]+).*$/\1/p' \
            | tail -1
    )"
    [[ -n "$home_component" && "$home_component" != com.android.settings/.FallbackHome ]] \
        || die "no usable Android HOME launcher is enabled: ${home_component:-missing}"
    echo "Android HOME launcher verified: $home_component"
}

if [[ $FRESH -eq 1 && ( "$PROFILE" == dynamicworld-13 || "$PROFILE" == osnative-18 ) ]]; then
    echo "==> Verifying cold launch before the final RESET"
    for row in "${APPS[@]}"; do
        IFS=$'\t' read -r app_id _ package _ _ _ <<< "$row"
        launch="$(timeout 20 "${ADB[@]}" shell monkey -p "$package" -c android.intent.category.LAUNCHER 1 2>&1)" \
            || die "cold launch failed for $app_id: $launch"
        grep -Fq 'Events injected: 1' <<< "$launch" \
            || die "cold launch failed for $app_id: $launch"
        # Do not force-stop here: Android marks a force-stopped package as
        # stopped and will then suppress its explicit RESET broadcast.
        "${ADB[@]}" shell input keyevent KEYCODE_HOME >/dev/null
    done
fi

if [[ "$PROFILE" == dynamicworld-13 || "$PROFILE" == osnative-18 ]]; then
    ensure_home_launcher
    echo "==> Normalizing and verifying the shared App launcher boundary"
    boundary_lease_args=()
    if [[ "${OSA_DEPLOY_LEASE_HELD:-}" == "$SERIAL" ]]; then
        boundary_lease_args+=(--lease-held)
    fi
    python3 "$PROJECT_ROOT/scripts/provision_app_boundary.py" --serial "$SERIAL" --profile "$PROFILE" --normalize "${boundary_lease_args[@]}"
    if [[ $HIDE_PREINSTALLED -eq 1 ]]; then
        echo "==> Hiding selected preinstalled App launcher entries (packages/data preserved)"
        python3 "$PROJECT_ROOT/scripts/provision_preinstalled_launchers.py" --serial "$SERIAL" "${boundary_lease_args[@]}"
    fi
fi

if [[ $RESET_WORLD -eq 1 ]]; then
    PYTHON_BIN="$PROJECT_ROOT/.venv/bin/python"
    [[ -x "$PYTHON_BIN" ]] || PYTHON_BIN=python3
    if [[ "$PROFILE" == dynamicworld-13 || "$PROFILE" == osnative-18 ]]; then
        echo "==> Restoring the frozen 13-App World baseline"
        PYTHONPATH="$PROJECT_ROOT/src${PYTHONPATH:+:$PYTHONPATH}" \
            "$PYTHON_BIN" "$SCRIPT_DIR/provision_product_baseline.py" \
            --serial "$SERIAL" --adb "$(command -v adb)"
    fi
    if [[ "$PROFILE" == system-apps || "$PROFILE" == osnative-18 ]]; then
        echo "==> Restoring the five-system-App baseline"
        "$PYTHON_BIN" "$SCRIPT_DIR/provision_system_app_baseline.py" \
            --serial "$SERIAL" --adb "$(command -v adb)"
    fi
fi

echo "==> Verifying installed APK identities"
for row in "${APPS[@]}"; do
    IFS=$'\t' read -r app_id module package source expected_version expected_sha <<< "$row"
    device_apk="$("${ADB[@]}" shell pm path "$package" | tr -d '\r' | sed -n 's/^package://p' | head -1)"
    [[ -n "$device_apk" ]] || die "$package is not installed"
    if [[ "${OSNATIVE_VALIDATION:-standard}" != audit && "$PROFILE" != bundled-apps ]]; then
        printf '  PASS %-15s installed\n' "$app_id"
        continue
    fi
    device_sha="$("${ADB[@]}" shell sha256sum "$device_apk" | tr -d '\r' | awk '{print $1}')"
    if [[ "$source" == system_image ]]; then
        version_name="$("${ADB[@]}" shell dumpsys package "$package" | tr -d '\r' \
            | sed -n 's/^[[:space:]]*versionName=//p' | head -1)"
        [[ "$version_name" == "$expected_version" ]] \
            || die "frozen version mismatch for $app_id: $version_name != $expected_version"
        [[ "$device_sha" == "$expected_sha" ]] \
            || die "frozen system-image hash mismatch for $app_id"
        printf '  PASS %-15s %s version=%s system_image\n' "$app_id" "$device_sha" "$version_name"
    else
        local_apk="$(apk_path "$module")"
        local_sha="$(sha256sum "$local_apk" | awk '{print $1}')"
        [[ "$local_sha" == "$device_sha" ]] \
            || die "APK hash mismatch for $app_id"
        printf '  PASS %-15s %s workspace_apk\n' "$app_id" "$local_sha"
    fi
done

if [[ $FRESH -eq 1 && ( "$PROFILE" == dynamicworld-13 || "$PROFILE" == osnative-18 ) ]]; then
    for package in "${EXCLUDED_PACKAGES[@]}"; do
        if "${ADB[@]}" shell pm path "$package" >/dev/null 2>&1; then
            die "excluded package is still installed: $package"
        fi
    done
fi

"${ADB[@]}" shell input keyevent KEYCODE_HOME >/dev/null 2>&1 || true
echo "Profile $PROFILE is ready on $SERIAL."
