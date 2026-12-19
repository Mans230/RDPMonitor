import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock


ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "webconsole"))
os.environ["RDPWC_NO_INIT"] = "1"
import RDPWebConsole as wc  # noqa: E402


class SearchTermTests(unittest.TestCase):
    def test_terms_are_trimmed_collapsed_and_bounded(self):
        self.assertEqual(wc.clean_search_term("  chrome   exe  "), "chrome exe")
        self.assertEqual(wc.clean_search_term("x" * 200), "x" * wc.SEARCH_MAX_CHARS)
        self.assertEqual(wc.clean_search_term(None), "")
        self.assertEqual(wc.clean_search_term(17), "")

    def test_rank_prefers_exact_then_prefix_then_substring(self):
        self.assertEqual(wc.search_rank("Chrome.exe", "chrome.exe"), 0)
        self.assertEqual(wc.search_rank("chrome.exe", "chr"), 1)
        self.assertEqual(wc.search_rank("google chrome", "chrome"), 2)
        self.assertIsNone(wc.search_rank("chrome", "firefox"))
        self.assertIsNone(wc.search_rank("chrome", ""))


class SearchRowTests(unittest.TestCase):
    def test_process_rows_rank_exact_first_and_are_limited(self):
        rows = [{"pid": 1, "name": "chrome-helper.exe", "cpu": 20},
                {"pid": 2, "name": "chrome.exe", "cpu": 1},
                {"pid": 3, "name": "other.exe", "cpu": 99},
                {"pid": 4, "name": "mychrome.exe", "cpu": 5}]
        result = wc.search_process_rows(rows, "chrome", limit=2)
        self.assertEqual([row["pid"] for row in result["items"]], [2, 1])
        self.assertEqual(result["total"], 3)
        self.assertTrue(result["truncated"])

    def test_process_rows_match_a_pid(self):
        result = wc.search_process_rows([{"pid": 4321, "name": "svchost.exe", "cpu": 0}], "4321")
        self.assertEqual(result["items"][0]["pid"], 4321)
        self.assertFalse(result["truncated"])

    def test_app_rows_only_match_application_names(self):
        rows = [{"app": "python.exe", "cpu": 2.0}, {"app": "explorer.exe", "cpu": 1.0}]
        self.assertEqual(wc.search_app_rows(rows, "py")["total"], 1)
        self.assertEqual(wc.search_app_rows(rows, "exe")["total"], 2)
        self.assertEqual(wc.search_app_rows(rows, "absent")["total"], 0)

    def test_event_rows_are_newest_first_within_the_same_rank_and_match_actor(self):
        rows = [{"t": 10, "action": "login", "detail": "old needle", "actor": "owner"},
                {"t": 30, "action": "login", "detail": "new needle", "actor": "owner"},
                {"t": 20, "action": "backup", "detail": "ok", "actor": "needle-admin"}]
        result = wc.search_event_rows(rows, "needle", limit=5)
        # An actor-prefix match outranks a detail substring; equal ranks read newest first.
        self.assertEqual([row["t"] for row in result["items"]], [20, 30, 10])
        self.assertFalse(result["truncated"])

    def test_live_process_search_covers_every_running_process_not_only_the_sample(self):
        result = wc.search_live_processes(str(os.getpid()), limit=5)
        self.assertTrue(any(row["pid"] == os.getpid() for row in result["items"]))
        self.assertFalse(result["truncated"])

    def test_live_process_search_reports_a_deadline_cut_as_truncated(self):
        result = wc.search_live_processes("a", limit=5, deadline=0)
        self.assertEqual(result["items"], [])
        self.assertTrue(result["truncated"])
        self.assertFalse(result["complete"])

    def test_activity_requires_administration_for_a_mobile_monitoring_session(self):
        monitoring = {"actor": "owner", "mobile": True, "mobile_scope": "monitoring:read"}
        with mock.patch.object(wc, "read_audit_tail", return_value=([], False)):
            result = wc.search_activity("needle", monitoring)
        self.assertFalse(result["available"])
        self.assertIn("administration", result["error"])
        self.assertTrue(wc.search_activity("needle", {"actor": "owner"})["available"])
        self.assertTrue(wc.search_activity(
            "needle", {"actor": "owner", "mobile": True, "mobile_scope": "administration"})["available"])


class SearchAuditFileTests(unittest.TestCase):
    def test_tail_ignores_a_torn_final_line_and_is_bounded(self):
        with tempfile.TemporaryDirectory() as folder:
            audit = Path(folder) / "audit.jsonl"
            with audit.open("w", encoding="utf-8") as stream:
                for index in range(5):
                    stream.write(json.dumps({"t": index, "action": "login", "detail": "line"}) + "\n")
                stream.write('{"t": broken')
            with mock.patch.object(wc, "AUDIT_FILE", str(audit)):
                records, older = wc.read_audit_tail(limit=3)
        self.assertEqual([row["t"] for row in records], [2, 3, 4])
        self.assertTrue(older)

    def test_missing_journal_is_an_empty_search_not_an_error(self):
        with mock.patch.object(wc, "AUDIT_FILE", str(Path(tempfile.gettempdir()) / "absent-search.jsonl")):
            self.assertEqual(wc.read_audit_tail(), ([], False))


class SearchFileTests(unittest.TestCase):
    def test_files_are_unavailable_until_the_transfer_folder_is_enabled(self):
        session = {"actor": "owner"}
        with mock.patch.object(wc, "STATE", {"mobile_files_enabled": False}), \
                mock.patch.object(wc, "passkey_mode", return_value=False):
            result = wc.search_transfer_files("report", session)
        self.assertFalse(result["available"])
        self.assertIn("transfer folder", result["error"])

    def test_enabled_transfer_search_is_bounded_by_the_file_layer(self):
        session = {"actor": "owner"}
        files = mock.Mock()
        files.search.return_value = {"items": [{"name": "report.pdf", "path": "docs/report.pdf",
                                                "folder": False, "size": 10}],
                                     "total": 1, "truncated": False}
        with mock.patch.object(wc, "STATE", {"mobile_files_enabled": True}), \
                mock.patch.object(wc, "passkey_mode", return_value=True), \
                mock.patch.object(wc, "_mobile_files", files):
            result = wc.search_transfer_files("report", session)
        self.assertTrue(result["available"])
        self.assertEqual(result["items"][0]["path"], "docs/report.pdf")
        self.assertEqual(files.search.call_args.kwargs["limit"], wc.SEARCH_LIMIT)

    def test_enabled_transfer_search_still_refuses_monitoring_when_reads_are_off(self):
        session = {"actor": "owner", "mobile": True, "mobile_scope": "monitoring:read"}
        with mock.patch.object(wc, "STATE", {"mobile_files_enabled": True}), \
                mock.patch.object(wc, "passkey_mode", return_value=True), \
                mock.patch("mobile_files.access", side_effect=wc.mobile_files.FilesError(403, "Owner administration required.")):
            result = wc.search_transfer_files("report", session)
        self.assertFalse(result["available"])
        self.assertIn("administration", result["error"])


class SearchPayloadTests(unittest.TestCase):
    def test_payload_carries_every_group_with_limits_and_elapsed_time(self):
        processes = {"items": [{"pid": 7, "name": "needle.exe"}], "total": 1, "truncated": False}
        files = {"items": [], "total": 0, "truncated": False, "available": False, "error": "off"}
        events = {"items": [], "total": 0, "truncated": False, "available": True}
        with mock.patch.object(wc, "search_live_processes", return_value=processes), \
                mock.patch.object(wc, "search_transfer_files", return_value=files), \
                mock.patch.object(wc, "search_activity", return_value=events), \
                mock.patch.object(wc, "LIVE", {"apps": [{"app": "needle.exe", "cpu": 1.0}]}):
            payload = wc.search_snapshot("needle", {"actor": "owner"})
        self.assertEqual(payload["query"], "needle")
        self.assertEqual(payload["limit"], wc.SEARCH_LIMIT)
        self.assertEqual(payload["processes"]["items"][0]["pid"], 7)
        self.assertEqual(payload["apps"]["items"][0]["app"], "needle.exe")
        self.assertFalse(payload["files"]["available"])
        self.assertIn("elapsed_ms", payload)


if __name__ == "__main__":
    unittest.main()
