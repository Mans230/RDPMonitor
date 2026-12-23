import json
import os
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "webconsole"))
os.environ["RDPWC_NO_INIT"] = "1"
import RDPWebConsole as wc


class SamplingTests(unittest.TestCase):
    def test_history_retention_and_disk_format(self):
        rows = [{"t": t, "nics": {"Réseau": {"up": 1.5}}}
                for t in (0, 60, 86400, 3 * 86400 + 60)]
        history = wc.MinuteHistory(rows)
        self.assertEqual(history.tail(2), rows[-2:])
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "history.json"
            wc.atomic_write(str(path), history)
            self.assertEqual(json.loads(path.read_text()), rows[1:])

    def test_empty_results_cached_until_due(self):
        reader = mock.Mock(side_effect=[[], ["session"]])
        with mock.patch.object(wc, "_prev", {}), mock.patch.object(
                wc.time, "monotonic", side_effect=[2, 11, 12]):
            for expected in ([], [], ["session"]):
                self.assertEqual(wc._rdp_sample("sessions", reader, 10), expected)
        self.assertEqual(reader.call_count, 2)

    def test_only_visible_processes_need_account_and_status_lookups(self):
        before = {"t": None, "net_t": None, "net": {}, "disk": {}, "cpu_times": None}
        lookup = mock.Mock(return_value="fixture")
        processes = [SimpleNamespace(pid=i, username=lookup, status=lookup,
                     info={"name": "worker.exe", "create_time": 10,
                           "cpu_times": SimpleNamespace(user=1, system=0),
                           "memory_info": SimpleNamespace(rss=1024)}) for i in range(55)]
        with mock.patch.multiple(wc, LIVE={}, _prev=before, proc_cpu_prev={99: (1, 2, 3)},
                                 LAST_ERR=None, LIVE_RESOURCES=wc.collections.deque(),
                                 rdp_sessions=lambda: [], get_rdp_ips=lambda: []), \
                mock.patch.object(wc.psutil, "process_iter", return_value=processes):
            wc.sample_once()
            self.assertIsNone(wc.LAST_ERR)
            self.assertEqual(len(wc.LIVE["procs"]), 40)
            self.assertEqual(wc.LIVE["apps"][0]["procs"], 55)
            self.assertEqual(lookup.call_count, 80)
            self.assertNotIn(99, wc.proc_cpu_prev)
