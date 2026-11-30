import base64
from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path
import struct
import tempfile
import unittest
from unittest import mock
import zlib

from webconsole import app_icons


ROOT = Path(__file__).resolve().parents[1]


class AppIconTests(unittest.TestCase):
    def setUp(self):
        windows = mock.patch.object(app_icons, "_WINDOWS", True)
        cache = mock.patch.dict(app_icons._CACHE, clear=True)
        process = mock.patch.object(app_icons.psutil, "Process")
        extract = mock.patch.object(app_icons, "_extract_png")
        clock = mock.patch.object(app_icons.time, "monotonic", return_value=1000)
        for patch in (windows, cache, process, extract, clock):
            self.addCleanup(patch.stop)
        windows.start()
        cache.start()
        self.process = process.start()
        self.extract = extract.start()
        self.clock = clock.start()
        self.candidates = {}
        self.process.side_effect = self.lookup
        self.extract.return_value = b"synthetic icon"

    def lookup(self, pid):
        if pid not in self.candidates:
            raise app_icons.psutil.NoSuchProcess(pid)
        return self.candidates[pid]

    def candidate(self, pid, *, name="fixture.exe", created=10, path=None):
        process = mock.Mock(pid=pid)
        process.name.return_value = name
        process.exe.return_value = path or "C:\\Synthetic\\" + name
        process.create_time.return_value = created
        self.candidates[pid] = process
        return process

    def test_missing_candidates_and_input_bounds(self):
        self.candidate(101)
        self.assertIsNone(app_icons.get_icon(r"C:\Synthetic\fixture.exe", [101]))
        self.process.assert_not_called()
        self.assertIsNone(app_icons.get_icon("fixture.exe", [1, 2, 3, 4, 101]))
        self.assertEqual(self.process.call_args_list, [mock.call(pid) for pid in (1, 2, 3, 4)])
        self.assertEqual(base64.b64decode(app_icons.get_icon("FIXTURE.EXE", [True, -1, 101])), b"synthetic icon")

    def test_skips_other_apps_and_unsafe_executable_paths(self):
        paths = (
            r"\\remote\share\fixture.exe", r"\\?\C:\fixture.exe", r"\\.\C:\fixture.exe",
            r"C:fixture.exe", r"C:\dir\..\fixture.exe", r"C:\dir.\fixture.exe",
            r"C:\dir\fixture.exe:stream", r"C:\NUL\fixture.exe", r"C:\dir\another.exe",
        )
        for pid, path in enumerate(paths, 100):
            with self.subTest(path=path):
                self.candidate(pid, path=path)
                self.assertIsNone(app_icons.get_icon("fixture.exe", [pid]))
        other = self.candidate(120, name="another.exe")
        self.assertIsNone(app_icons.get_icon("fixture.exe", [120]))
        other.exe.assert_not_called()
        self.extract.assert_not_called()

    def test_cache_is_bounded_and_expires_positive_and_negative_results(self):
        with mock.patch.object(app_icons, "_CACHE_SIZE", 2):
            self.candidate(1)
            self.candidate(2)
            self.candidate(3)
            self.assertIsNotNone(app_icons.get_icon("fixture.exe", [1]))
            self.assertIsNotNone(app_icons.get_icon("fixture.exe", [2]))
            self.assertIsNotNone(app_icons.get_icon("fixture.exe", [1]))
            self.extract.return_value = None
            self.assertIsNone(app_icons.get_icon("fixture.exe", [3]))
            self.assertIsNone(app_icons.get_icon("fixture.exe", [3]))
            self.assertEqual(list(app_icons._CACHE), [("fixture.exe", 1, 10), ("fixture.exe", 3, 10)])
            self.assertEqual(self.extract.call_count, 3)
            self.clock.return_value += app_icons._MISS_TTL
            self.extract.return_value = b"retry"
            self.assertEqual(base64.b64decode(app_icons.get_icon("fixture.exe", [3])), b"retry")
            self.clock.return_value += app_icons._TTL
            self.assertEqual(base64.b64decode(app_icons.get_icon("fixture.exe", [1])), b"retry")

    def test_cache_separates_pid_reuse_other_pids_and_app_names(self):
        self.candidate(1)
        self.assertIsNotNone(app_icons.get_icon("fixture.exe", [1]))
        self.assertIsNone(app_icons.get_icon("other.exe", [1]))
        self.candidate(2)
        self.extract.return_value = b"other path"
        self.assertEqual(base64.b64decode(app_icons.get_icon("fixture.exe", [2])), b"other path")
        self.candidate(1, created=20)
        self.extract.return_value = b"reused PID"
        self.assertEqual(base64.b64decode(app_icons.get_icon("fixture.exe", [1])), b"reused PID")

    def test_discards_icon_if_process_goes_away_during_extraction(self):
        self.candidate(1)

        def finish(_path):
            del self.candidates[1]
            return b"stale"

        self.extract.side_effect = finish
        self.assertIsNone(app_icons.get_icon("fixture.exe", [1]))
        self.assertFalse(app_icons._CACHE)

    def test_concurrent_requests_share_extraction(self):
        process = self.candidate(1)
        with ThreadPoolExecutor(max_workers=8) as executor:
            results = list(executor.map(lambda _: app_icons.get_icon("fixture.exe", [1]), range(16)))
        self.assertEqual(results, [base64.b64encode(b"synthetic icon").decode()] * 16)
        process.exe.assert_called_once()
        self.extract.assert_called_once()

    def test_oversized_results_and_non_windows_fall_back(self):
        self.candidate(1)
        self.extract.return_value = b"x" * (16 * 1024 + 1)
        self.assertIsNone(app_icons.get_icon("fixture.exe", [1]))
        self.process.reset_mock()
        with mock.patch.object(app_icons, "_WINDOWS", False):
            self.assertIsNone(app_icons.get_icon("fixture.exe", [1]))
        self.process.assert_not_called()


def _fixture_executable():
    # Minimal PE resource file with one 32-bit bitmap and group. It has no code.
    dib = struct.pack("<IiiHHIIIIII", 40, 32, 64, 1, 32, 0, 0, 0, 0, 0, 0)
    dib += b"\x00\x00\xff\xff" * (32 * 32) + bytes(4 * 32)
    group = struct.pack("<HHHBBBBHHIH", 0, 1, 1, 32, 32, 0, 0, 1, 32, len(dib), 1)
    resources = bytearray(160)

    def directory(offset, *entries):
        struct.pack_into("<H", resources, offset + 14, len(entries))
        for index, (entry, target) in enumerate(entries):
            struct.pack_into("<II", resources, offset + 16 + index * 8, entry, target)

    directory(0, (3, 0x80000020), (14, 0x80000050))
    directory(32, (1, 0x80000038))
    directory(56, (1033, 128))
    directory(80, (1, 0x80000068))
    directory(104, (1033, 144))
    struct.pack_into("<II", resources, 128, 0x1000 + 160, len(dib))
    struct.pack_into("<II", resources, 144, 0x1000 + 160 + len(dib), len(group))
    resources.extend(dib + group)

    pe = bytearray(512)
    pe[:2] = b"MZ"
    struct.pack_into("<I", pe, 60, 64)
    pe[64:68] = b"PE\0\0"
    struct.pack_into("<H", pe, 70, 1)
    struct.pack_into("<H", pe, 84, 224)
    struct.pack_into("<H", pe, 88, 0x10B)
    struct.pack_into("<I", pe, 88 + 92, 16)
    struct.pack_into("<II", pe, 88 + 112, 0x1000, len(resources))
    struct.pack_into("<IIII", pe, 88 + 224 + 8, len(resources), 0x1000, len(resources), len(pe))
    return pe + resources


@unittest.skipUnless(os.name == "nt", "Windows native icon extraction")
class WindowsIconTests(unittest.TestCase):
    def setUp(self):
        runtime = ROOT / "test-runtime"
        runtime.mkdir(exist_ok=True)
        directory = tempfile.TemporaryDirectory(dir=runtime)
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.path = self.root / "fixture.exe"
        self.path.write_bytes(_fixture_executable())

    def test_native_extraction_returns_only_a_small_rgba_png(self):
        process = mock.Mock(pid=123)
        process.name.return_value = self.path.name
        process.exe.return_value = str(self.path)
        process.create_time.return_value = 10
        with mock.patch.object(app_icons.psutil, "Process", return_value=process), mock.patch.dict(
            app_icons._CACHE, clear=True
        ):
            encoded = app_icons.get_icon(self.path.name, [123])
        self.assertIsNotNone(encoded)
        png = base64.b64decode(encoded, validate=True)
        self.assertLessEqual(len(png), 16 * 1024)
        self.assertEqual(png[:8], b"\x89PNG\r\n\x1a\n")
        self.assertEqual(struct.unpack_from(">IIBB", png, 16), (32, 32, 8, 6))
        size, kind = struct.unpack_from(">I4s", png, 33)
        self.assertEqual(kind, b"IDAT")
        self.assertEqual(zlib.decompress(png[41:41 + size]),
                         (b"\x00" + b"\xff\x00\x00\xff" * 32) * 32)
        self.assertEqual(png[45 + size:53 + size], b"\x00\x00\x00\x00IEND")
        self.path.unlink()  # The extraction must release the file handle.

    def test_native_open_rejects_non_volume_drive_mappings_before_open(self):
        open_file = mock.Mock()
        for mapping in (r"\Device\Mup\remote\share", r"\??\C:\path"):
            with self.subTest(mapping=mapping):
                def query(_drive, target, _length):
                    target.value = mapping
                    return len(mapping)

                api = {"QueryDosDeviceW": query, "NtOpenFile": open_file}
                self.assertIsNone(app_icons._open_local_exe(str(self.path), api))
        open_file.assert_not_called()

    def test_native_open_rejects_file_and_directory_reparse_points(self):
        file_link = self.root / "linked.exe"
        directory_link = self.root / "linked_dir"
        target_directory = self.root / "target_dir"
        target_directory.mkdir()
        (target_directory / self.path.name).write_bytes(self.path.read_bytes())
        try:
            file_link.symlink_to(self.path)
            directory_link.symlink_to(target_directory, target_is_directory=True)
        except OSError as exc:
            if getattr(exc, "winerror", None) == 1314:
                self.skipTest("Windows symbolic link creation privilege required")
            raise
        self.assertIsNone(app_icons._extract_png(str(file_link)))
        self.assertIsNone(app_icons._extract_png(str(directory_link / self.path.name)))

    def test_rejects_truncated_headers_and_bounded_bitmap_layout(self):
        self.path.write_bytes(b"MZ" + bytes(62))
        with self.assertRaises(ValueError):
            app_icons._extract_png(str(self.path))
        executable = _fixture_executable()
        struct.pack_into("<i", executable, 512 + 160 + 4, 2**31 - 1)
        self.path.write_bytes(executable)
        self.assertIsNone(app_icons._extract_png(str(self.path)))


if __name__ == "__main__":
    unittest.main()
