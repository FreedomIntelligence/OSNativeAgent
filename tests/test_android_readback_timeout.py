"""A delayed read may retry; ambiguous writes and invalid evidence must not."""
import base64
import json
import subprocess
import unittest
from unittest.mock import Mock, patch

from osnativeworld.benchmark.android_app_world_base import FixedAndroidWorldConfig
from osnativeworld.benchmark.android_payment_world import PaymentAndroidWorldAdapter
from osnativeworld.benchmark.dynamic_world import WorldExecutionError


class ReadbackTimeoutTests(unittest.TestCase):
    def adapter(self, runner):
        return PaymentAndroidWorldAdapter(
            FixedAndroidWorldConfig(adb_path="/fixed/adb", consolidated_snapshot=True),
            process_runner=runner,
        )

    def snapshot_response(self, data=None):
        data = data if data is not None else {
            k: [] for k in ("pending", "methods", "payments", "receipts", "audit", "state")
        }
        encoded = base64.b64encode(json.dumps(data).encode()).decode()
        return subprocess.CompletedProcess([], 0,
            "Result: Bundle[{ok=true, schema_version=1, snapshot_b64=" + encoded + "}]", "")

    def test_payment_timeout_retries_same_snapshot_and_keeps_empty_business_rows(self):
        runner = Mock(side_effect=[subprocess.TimeoutExpired("adb", 10), self.snapshot_response()])
        with patch("osnativeworld.benchmark.android_app_world_base.time.sleep"), self.assertLogs(level="WARNING") as logs:
            result = self.adapter(runner)._read_consolidated_snapshot()
        self.assertEqual(result["payments"], [])
        self.assertEqual([c.kwargs["timeout"] for c in runner.call_args_list], [10, 30])
        self.assertEqual(runner.call_args_list[0].args, runner.call_args_list[1].args)
        self.assertIn("retry=True", logs.output[0])

    def test_three_timeouts_fail_without_empty_snapshot_fallback(self):
        runner = Mock(side_effect=subprocess.TimeoutExpired("adb", 10))
        with patch("osnativeworld.benchmark.android_app_world_base.time.sleep"), self.assertRaisesRegex(WorldExecutionError, "TimeoutExpired"):
            self.adapter(runner)._read_consolidated_snapshot()
        self.assertEqual([c.kwargs["timeout"] for c in runner.call_args_list], [10, 30, 30])

    def test_timeout_does_not_repeat_reset_event_or_content_mutation(self):
        actions = [lambda a: a._broadcast_reset({}), lambda a: a._broadcast_world_event({}),
                   lambda a: a._invoke(("shell", "content", "call", "--uri", "content://test", "--method", "write"))]
        for action in actions:
            with self.subTest(action=action):
                runner = Mock(side_effect=subprocess.TimeoutExpired("adb", 10))
                with self.assertRaisesRegex(WorldExecutionError, "TimeoutExpired"):
                    action(self.adapter(runner))
                self.assertEqual(runner.call_count, 1)

    def test_per_table_read_is_also_retryable(self):
        runner = Mock(side_effect=[subprocess.TimeoutExpired("adb", 10), subprocess.CompletedProcess([], 0, "No result found.", "")])
        with patch("osnativeworld.benchmark.android_app_world_base.time.sleep"):
            self.assertEqual(self.adapter(runner)._query_provider("payments"), [])
        self.assertEqual(runner.call_count, 2)

    def test_shared_snapshot_helper_retries(self):
        runner = Mock(side_effect=[subprocess.TimeoutExpired("adb", 10), self.snapshot_response({"records": []})])
        with patch("osnativeworld.benchmark.android_app_world_base.time.sleep"):
            result = self.adapter(runner)._call_provider_snapshot("test_snapshot", schema_version=1, required_surfaces={"records"})
        self.assertEqual(result, {"records": []})
        self.assertEqual(runner.call_count, 2)

    def test_offline_and_permission_errors_remain_immediate(self):
        for code, error in [(1, "error: device offline"), (0, "Error while accessing provider: SecurityException")]:
            runner = Mock(return_value=subprocess.CompletedProcess([], code, "", error))
            with self.subTest(error=error), self.assertRaises(WorldExecutionError):
                self.adapter(runner)._read_consolidated_snapshot()
            self.assertEqual(runner.call_count, 1)

    def test_missing_surface_after_timeout_is_still_measurement_error(self):
        runner = Mock(side_effect=[subprocess.TimeoutExpired("adb", 10), self.snapshot_response({"payments": []})])
        with patch("osnativeworld.benchmark.android_app_world_base.time.sleep"), self.assertRaisesRegex(WorldExecutionError, "invalid schema"):
            self.adapter(runner)._read_consolidated_snapshot()
        self.assertEqual(runner.call_count, 2)


if __name__ == "__main__":
    unittest.main()
