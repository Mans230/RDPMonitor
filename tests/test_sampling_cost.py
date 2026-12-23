import json
import os
from pathlib import Path
import sys
import tempfile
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
