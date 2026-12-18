from __future__ import annotations

import argparse
import json
import os
import subprocess
import time
from pathlib import Path
from typing import Any, Mapping
from urllib import request

from osnativeworld.model_config import ModelConfig
from osnativeworld.runtimes.phoneharness import BoundedPhoneHarnessGuiAdapter, LocalPhoneHarnessGuiProxy
from osnativeworld.runtimes.phoneharness.compatibility import inspect_external_phoneharness


DISPLAY_EVIDENCE = {
    "brightness level",
    "adaptive brightness",
    "dark theme",
    "screen timeout",
    "screen saver",
    "display size and text",
    "lock screen",
}


def _display_verifier(nodes: tuple[Mapping[str, Any], ...]) -> bool:
    visible = {str(node["text"]).casefold().strip() for node in nodes}
    return len(visible & DISPLAY_EVIDENCE) >= 2


def _screenshot(proxy_url: str, destination: Path) -> None:
    with request.urlopen(proxy_url + "/screenshot/raw", timeout=30) as response:
        data = response.read()
    if not data.startswith(b"\x89PNG"):
        raise RuntimeError("GUI proxy did not return a PNG screenshot")
    destination.write_bytes(data)


def run_demo(args: argparse.Namespace) -> dict[str, Any]:
    config = ModelConfig.from_env(dotenv_path=args.env_file)
    info = inspect_external_phoneharness(args.phoneharness_root)
    run_dir = Path(args.output_dir).resolve() / time.strftime("%Y%m%d_%H%M%S")
    run_dir.mkdir(parents=True, exist_ok=False)
    subprocess.run(
        [args.adb, "-s", args.serial, "shell", "am", "force-stop", "com.android.settings"],
        check=True,
        capture_output=True,
        text=True,
        timeout=30,
    )
    subprocess.run(
        [args.adb, "-s", args.serial, "shell", "am", "start", "-a", "android.settings.SETTINGS"],
        check=True,
        capture_output=True,
        text=True,
        timeout=30,
    )
    time.sleep(1)
    events: list[Mapping[str, Any]] = []
    with LocalPhoneHarnessGuiProxy(info, serial=args.serial, adb=args.adb) as proxy:
        adapter = BoundedPhoneHarnessGuiAdapter(
            config,
            phoneharness_root=args.phoneharness_root,
            proxy_url=proxy.url,
            allow_unlicensed_local=args.allow_unlicensed_local,
        )
        result = adapter.run(
            "The Android Settings home page is open. Open the Display settings page. Finish only after display-specific controls are visible.",
            verifier=_display_verifier,
            max_steps=args.max_steps,
            on_event=events.append,
        )
        _screenshot(proxy.url, run_dir / "final_display_page.png")

    foreground = subprocess.run(
        [args.adb, "-s", args.serial, "shell", "dumpsys", "activity", "activities"],
        check=True,
        capture_output=True,
        text=True,
        timeout=30,
    ).stdout
    foreground_settings = "com.android.settings" in foreground
    ok = result.ok and foreground_settings and _display_verifier(result.final_nodes)
    summary = {
        "ok": ok,
        "integration_boundary": "external_model_transport_plus_loopback_gui_proxy",
        "publication_eligible": False,
        "phoneharness_revision": info.revision,
        "model": adapter.config.public_dict(),
        "android": {
            "serial": args.serial,
            "foreground_settings": foreground_settings,
            "display_evidence": sorted(
                {str(node["text"]).casefold().strip() for node in result.final_nodes} & DISPLAY_EVIDENCE
            ),
        },
        "run": {
            "steps": result.steps,
            "actions": list(result.actions),
            "error": result.error,
        },
        "artifacts": {
            "directory": str(run_dir),
            "screenshot": str(run_dir / "final_display_page.png"),
            "events": str(run_dir / "events.jsonl"),
        },
    }
    (run_dir / "events.jsonl").write_text(
        "\n".join(json.dumps(event, ensure_ascii=False) for event in events) + "\n",
        encoding="utf-8",
    )
    (run_dir / "summary.json").write_text(json.dumps(summary, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    if not ok:
        raise RuntimeError(json.dumps(summary, ensure_ascii=False))
    return summary


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Bounded PhoneHarness GUI proxy demo on real Android Settings")
    parser.add_argument("--env-file", default=".env")
    parser.add_argument("--phoneharness-root", default="relatedwork/PhoneHarness")
    parser.add_argument("--output-dir", default=".agent/demos/phoneharness_gui_settings")
    parser.add_argument("--serial", default=os.environ.get("ADB_SERIAL", "emulator-5554"))
    parser.add_argument("--adb", default=os.environ.get("OSNATIVEWORLD_ADB", "adb"))
    parser.add_argument("--max-steps", type=int, default=8)
    parser.add_argument("--allow-unlicensed-local", action="store_true")
    return parser


def main(argv: list[str] | None = None) -> int:
    print(json.dumps(run_demo(build_parser().parse_args(argv)), ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
