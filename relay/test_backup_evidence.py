"""Synthetic evidence only. No installed backup worker, task or live telemetry."""
from datetime import datetime
import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import backup_evidence as evidence
import windows_account


class WireTest(unittest.TestCase):
    def test_absence_and_nullable_fields(self):
        for value in (None, {}, {"last_success": None, "drill_ok": None}):
            self.assertIsNone(evidence.validate(value, 200))
        self.assertEqual(evidence.validate({"last_drill": 200, "drill_ok": False}, 200),
                         dict(last_success=None, last_failure=None, last_drill=200, drill_ok=False))
        self.assertEqual(evidence.validate({"last_failure": 100}, 200),
                         dict(last_success=None, last_failure=100, last_drill=None, drill_ok=None))

    def test_malformed_wire_evidence(self):
        for value in (False, [], "ok", {"last_success": 1, "summary": "private"},
                      {"last_drill": 20}, {"drill_ok": True}, {"last_drill": 23, "drill_ok": 0},
                      {"last_drill": 23, "drill_ok": "false"}):
            with self.subTest(value=value), self.assertRaises(ValueError):
                evidence.validate(value, 200)
        for key in ("last_success", "last_failure", "last_drill"):
            for value in (True, False, -1, 0, 201, 1.0, float("nan"), float("inf"), "100", {}, []):
                item = {key: value}
                if key == "last_drill":
                    item["drill_ok"] = True
                with self.subTest(key=key, value=value), self.assertRaises(ValueError):
                    evidence.validate(item, 200)


class ReaderTest(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory(dir=Path(__file__).resolve().parent)
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        (self.root / "logs").mkdir()
        (self.root / "control").mkdir()
        self.now = int(datetime(2025, 1, 8, 12).timestamp())
        self.tick = 100
        self.enterContext(patch.dict(os.environ, RDPMONITOR_BACKUP_DIR=str(self.root)))
        self.enterContext(patch.object(evidence, "_cache", None))
        clock = self.enterContext(patch.object(evidence, "time"))
        clock.time.return_value = self.now
        clock.monotonic.side_effect = lambda: self.tick

    def write(self, name, **row):
        (self.root / name).write_text(json.dumps(row), encoding="utf-8")
        self.tick += 61

    def test_publisher_whitelists_evidence(self):
        self.write("logs/last_run.json", last_success="2025-01-08T11:00:00", summary="private")
        self.write("control/last_result.json", time="2025-01-08 11:30:00", status="partial",
                   archive="private", links={"private": "private"}, log_tail=["private"])
        self.write("logs/last_drill.json", ts=self.now - 0.1, status="error",
                   archive="private", message="private")
        with patch.object(windows_account, "psutil") as metrics:
            metrics.disk_partitions.return_value = []
            metrics.virtual_memory.return_value.total = 1024
            metrics.virtual_memory.return_value.available = 128
            metrics.boot_time.return_value = self.now - 100
            metrics.cpu_percent.return_value = 10
            row, _ = windows_account.sample(None)
        self.assertEqual(row["backup"], dict(last_success=self.now - 3600, last_failure=self.now - 1800,
                                             last_drill=self.now - 1, drill_ok=False))
        self.assertNotIn("private", json.dumps(row))

    def test_attempt_zip_verification_and_worker_state_never_imply_success(self):
        self.write("logs/last_run.json", last_attempt="2025-01-08T11:30:00")
        self.write("control/last_result.json", time="2025-01-08 11:30:00", status="ok", verified=True)
        self.write("control/status.json", state="ok", updated=self.now)
        self.write("control/progress.json", state="done", kind="manual", updated=self.now, percent=100)
        self.assertIsNone(evidence.read())
        self.write("logs/last_drill.json", ts=self.now, status="ok")
        self.assertEqual(evidence.read(), dict(last_success=None, last_failure=None,
                                               last_drill=self.now, drill_ok=True))

    def test_manual_failure_uses_completion_and_excludes_cancelled_or_busy(self):
        for state in ("busy", "cancelled", "unknown", "error", "partial"):
            self.write("control/progress.json", kind="manual", state="error",
                       updated=self.now - 1.3, message=f"Finished ({state})")
            if state in ("error", "partial"):
                self.assertEqual(evidence.read()["last_failure"], self.now - 2)
            else:
                self.assertIsNone(evidence.read())
        self.write("control/last_result.json", status="partial", time="2025-01-08 11:59:59")
        self.assertEqual(evidence.read()["last_failure"], self.now - 1)

    def test_bad_file_does_not_hide_independent_success(self):
        self.write("logs/last_run.json", last_success="2025-01-08T11:00:00")
        for raw in (b"{", b"\xff", b"[]", b"[" * 3000 + b"]" * 3000,
                    b'{"ts":1,"status":"error","status":"ok"}', b'{"ts":1,"status":"ok","x":NaN}',
                    b'{"ts":1,"status":"ok"}' + b" " * 65536):
            (self.root / "logs/last_drill.json").write_bytes(raw)
            self.tick += 61
            self.assertEqual(evidence.read(), dict(last_success=self.now - 3600, last_failure=None,
                                                   last_drill=None, drill_ok=None))

    def test_invalid_or_future_records_are_unknown(self):
        self.write("control/last_result.json", time="2025-01-08 12:00:10", status="partial")
        for value in ("2025-01-08", "2025-01-08 10:00:00", "2025-02-31T12:00:00",
                      "2025-01-08T12:00:01", True, self.now):
            self.write("logs/last_run.json", last_success=value)
            self.assertIsNone(evidence.read())
        for stamp in ("12", True, -1, 0, self.now + 1, float("inf"), float("nan"), []):
            self.write("logs/last_drill.json", ts=stamp, status="ok")
            self.assertIsNone(evidence.read())
        for status in ("cancelled", None, True, "success", {}, []):
            self.write("logs/last_drill.json", ts=self.now, status=status)
            self.assertIsNone(evidence.read())

    def test_cached_reads_expire_and_permission_errors_are_unknown(self):
        self.assertIsNone(evidence.read())
        (self.root / "logs/last_drill.json").write_text('{"ts": 123, "status": "ok"}')
        with patch.object(evidence, "_load", side_effect=AssertionError):
            self.assertIsNone(evidence.read())
        self.tick += 60
        result = evidence.read()
        result["drill_ok"] = False
        self.assertTrue(evidence.read()["drill_ok"])
        self.tick += 60
        with patch.object(Path, "open", side_effect=PermissionError):
            self.assertIsNone(evidence.read())

    def test_invalid_directory_never_accesses_files(self):
        with patch.object(evidence, "_load", side_effect=AssertionError):
            for directory in ("", "relative", r"\\fixture\share\backup"):
                os.environ["RDPMONITOR_BACKUP_DIR"] = directory
                self.assertIsNone(evidence.read())


if __name__ == "__main__":
    unittest.main()
