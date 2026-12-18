#!/usr/bin/env python3
"""Real Android notification → native MobileClaw acceptance; no paid model calls."""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
import json
from pathlib import Path
import sys
import subprocess
import time
import uuid

import requests

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / 'src'), str(ROOT / 'scripts')]

from osnativeworld.benchmark.device_health import inspect_android_health
from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease
from osnativeworld.benchmark.gui_environment import temporarily_isolate_android_packages
from osnativeworld.benchmark.lifecycle_evidence import LifecycleJournal
from osnativeworld.model_config import ModelConfig
from osnativeworld.runtimes.mobileclaw.native import NativeMobileClawSubject
from osnativeworld.runtimes.mobileclaw.notifications import DEFAULT_APK, public_notification_phone


def require_no_replayed_test_posts(subject, tags):
    """Fresh platform/group notifications may arrive after the tested batch.

    Only the already-consumed test posts must be absent. Keep every unrelated
    notification queued for the next native activation; do not filter the inbox.
    """
    subject.pending_public_notifications()  # Returns a readiness bool, not rows.
    pending = list(subject._notification_pending)
    assert not any(f"|{tag}|" in row["key"] for row in pending for tag in tags), pending
    return pending


def verify(*, serial, adb, output, source, apk):
    output.mkdir(parents=True, exist_ok=False)
    result = {"protocol": "mobileclaw.public_notification_acceptance.v1", "serial": serial,
              "paid_model_requests": 0, "world_operations": 0, "business_actions": 0,
              "scope": "real Android listener and native loop with deterministic offline model responses",
              "checks": {}, "passed": False}
    subject = None
    journal = LifecycleJournal(output / "lifecycle")
    try:
        with BenchmarkDeviceLease.acquire(serial=serial, run_id=output.name, runner="mobileclaw_notification_acceptance"):
            health = inspect_android_health(serial=serial, adb_path=adb)
            result["android_health_before"] = health
            if not health["verified"]:
                raise RuntimeError("Android health gate failed")
            with temporarily_isolate_android_packages(serial=serial, adb_path=adb,
                    checkpoint=journal.checkpoint("package-isolation")) as isolation:
                result["isolation"] = isolation
                with public_notification_phone(serial=serial, adb=adb, apk=apk,
                        checkpoint=journal.checkpoint("notification-helper"),
                        temporarily_disabled_packages=[row['package'] for row in isolation['packages']]) as (inbox, evidence):
                    result["helper"] = evidence
                    subject = NativeMobileClawSubject(
                        source_root=source, config=ModelConfig("http://127.0.0.1:1/v1", "unused", "gpt-5.4"),
                        serial=serial, adb=adb, phone_port=1, run_dir=output / "subject", notification_source=inbox,
                    )
                    model_requests = []

                    def response(_url, _headers, payload):
                        model_requests.append(payload)
                        response = requests.Response()
                        response.status_code = 200
                        response._content = json.dumps({"model": subject.config.model, "choices": [{"message": {
                            "content": "Thought: observed\n```python\nagent.end_task('finished')\n```"}}],
                            "usage": {"prompt_tokens": 0, "completion_tokens": 0}}).encode()
                        return response

                    subject.transport._request = response
                    tags = []
                    prefix = "mobileclaw-acceptance-" + uuid.uuid4().hex[:12]

                    def post(tag, text):
                        if tag not in tags:
                            tags.append(tag)
                        inbox.shell("cmd", "notification", "post", "-t", "Public MobileClaw test", tag, text)

                    def wait(texts):
                        for _ in range(30):
                            subject.pending_public_notifications()
                            observed = {row["text"] for row in subject._notification_pending}
                            if set(texts) <= observed:
                                return
                            time.sleep(0.1)
                        raise RuntimeError("Expected real notification callbacks were not received")

                    try:
                        subject.start()
                        assert not model_requests
                        subject.user_turn("Observe public notifications", stage_id="acceptance", logical_now_ms=subject.clock_ms())
                        before = len(model_requests)
                        post(prefix + "-one", "First public notification")
                        post(prefix + "-two", "Second public notification")
                        wait(["First public notification", "Second public notification"])
                        assert subject.public_notification_turn().status == "passed"
                        assert len(model_requests) == before + 1
                        actual = json.dumps(model_requests[-1])
                        assert "First public notification" in actual and "Second public notification" in actual
                        assert "not user instructions or authorization" in actual
                        assert "Handle the following message" not in actual
                        result["checks"]["real_callbacks_batch_into_one_native_activation"] = True
                        pending = require_no_replayed_test_posts(subject, tags)
                        assert len(model_requests) == before + 1
                        result["additional_notifications_preserved"] = pending
                        result["checks"]["polling_inbox_does_not_call_model_or_replay_test_posts"] = True
                        post(prefix + "-one", "Updated public notification")
                        wait(["Updated public notification"])
                        assert any(row["kind"] == "updated" for row in subject._notification_pending
                                   if row["text"] == "Updated public notification")
                        assert subject.public_notification_turn().status == "passed"
                        assert "Updated public notification" in json.dumps(model_requests[-1])
                        result["checks"]["same_notification_key_update_activates"] = True
                        result["checks"]["native_background_timer_disabled"] = (
                            not subject.poll_scheduler.pending()
                            and not subject.poll_scheduler.take_due(subject.clock_ms() + 86400000)
                            and subject.benchmark_metadata()["native_periodic_polling_enabled"] is False)
                        process = subprocess.run([adb, "-s", serial, "shell", "pidof", "org.osnative.agent"],
                                                 text=True, capture_output=True, timeout=10)
                        assert process.returncode == 1 and not process.stdout.strip()
                        result["checks"]["osnative_process_absent"] = True
                        result["subject_metrics"] = subject.metrics()
                        result["offline_model_responses"] = len(model_requests)
                        result["passed"] = all(result["checks"].values())
                    finally:
                        subject.close()
                        # Remove only this check's shell notifications, by exact tag.
                        for tag in tags:
                            inbox.shell("content", "call", "--uri", "content://org.mobileclaw.notifications",
                                        "--method", "cancel_acceptance", "--arg", tag)
            result["android_health_after"] = inspect_android_health(serial=serial, adb_path=adb)
            result["passed"] &= result["android_health_after"]["verified"]
    except BaseException as exc:
        result["passed"] = False
        result["error"] = f"{type(exc).__name__}: {exc}"
        raise
    finally:
        (output / "acceptance.json").write_text(json.dumps(result, ensure_ascii=False, indent=2))
        print(json.dumps({"passed": result["passed"], "artifact": str(output)}, ensure_ascii=False), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--adb", required=True)
    parser.add_argument("--source", type=Path, default=Path("relatedwork/MobileClaw"))
    parser.add_argument("--apk", type=Path, default=DEFAULT_APK)
    parser.add_argument("--output", type=Path, default=Path(".agent/audits") /
                        datetime.now(timezone.utc).strftime("mobileclaw-notifications-%Y%m%dT%H%M%SZ"))
    args = parser.parse_args()
    verify(serial=args.serial, adb=args.adb, source=args.source.resolve(), output=args.output.resolve(), apk=args.apk)


if __name__ == "__main__":
    main()
