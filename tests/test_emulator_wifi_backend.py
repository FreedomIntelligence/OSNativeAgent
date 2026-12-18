"""Exercise launcher arguments without a real SDK or Android device."""
from __future__ import annotations

import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

import pytest


ROOT = Path(__file__).resolve().parents[1]


@pytest.fixture
def launcher(tmp_path):
    script = tmp_path / "scripts/start_emulator.sh"
    script.parent.mkdir()
    shutil.copy2(ROOT / "scripts/start_emulator.sh", script)
    sdk = tmp_path / "sdk"
    emulator = sdk / "emulator/emulator"
    adb = sdk / "platform-tools/adb"
    emulator.parent.mkdir(parents=True)
    adb.parent.mkdir(parents=True)
    emulator.write_text(
        f"#!{sys.executable}\n"
        "import sys, os, json, time\n"
        "from pathlib import Path\n"
        "if '-version' in sys.argv: print('Android emulator version 37.1.11.0')\n"
        "elif '-list-avds' in sys.argv: print('OSNativeWorld_API37_Dev')\n"
        "else:\n"
        " Path(os.environ['TEST_LAUNCH_ARGS']).write_text(json.dumps(sys.argv[1:]))\n"
        " time.sleep(20)\n"
    )
    adb.write_text(
        f"#!{sys.executable}\n"
        "import sys, os\n"
        "if 'version' in sys.argv: print('Version 37.0.1')\n"
        "elif 'get-state' in sys.argv:\n"
        " if os.environ.get('TEST_DEVICE_ONLINE'): print('device')\n"
        " else: sys.exit(1)\n"
    )
    emulator.chmod(0o755)
    adb.chmod(0o755)
    captured = tmp_path / "launch-args.json"
    env = {
        **os.environ,
        "ANDROID_SDK_ROOT": str(sdk),
        "OSA_DEPLOY_LEASE_HELD": "emulator-5554",
        "TEST_LAUNCH_ARGS": str(captured),
        "http_proxy": "http://127.0.0.1:7897",
    }

    def run(*args, online=False):
        process_env = dict(env)
        if online:
            process_env["TEST_DEVICE_ONLINE"] = "1"
        result = subprocess.run(
            ["bash", str(script), "--timeout", "1", "--detach", *args],
            env=process_env, capture_output=True, text=True, timeout=12,
        )
        # Offline fixture deliberately fails the boot gate after capturing argv.
        assert result.returncode != 0
        return result, json.loads(captured.read_text()) if captured.exists() else None

    return run


@pytest.mark.parametrize("mode,expected", [
    (None, None), ("legacy", "-WiFiPacketStream"), ("netsim", "WiFiPacketStream"),
])
def test_backend_changes_only_requested_network_feature(launcher, mode, expected):
    result, args = launcher(*(["--wifi-backend", mode] if mode else []))
    assert "did not become ready" in result.stderr
    assert args is not None
    features = [args[i + 1] for i, value in enumerate(args) if value == "-feature"]
    assert set(features) == {
        "-Vulkan", "GLDirectMem", "HasSharedSlotsHostMemoryAllocator",
        *([expected] if expected else []),
    }
    assert args[args.index("-memory") + 1] == "3072"
    assert "-wipe-data" not in args
    assert "-no-window" in args


def test_invalid_backend_rejected_before_sdk_launch(launcher):
    result, args = launcher("--wifi-backend", "typo")
    assert "wifi-backend must be" in result.stderr
    assert args is None


def test_cannot_claim_live_device_backend_changed(launcher):
    result, args = launcher("--wifi-backend", "legacy", online=True)
    assert "requires a cold boot" in result.stderr
    assert args is None
