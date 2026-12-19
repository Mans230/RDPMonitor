"""Validate the portable app and launcher without running the suite or the GUI."""
import hashlib
import os
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import zipfile

import rdp_suite

ROOT = Path(__file__).resolve().parents[1]


class DesktopLauncherTests(unittest.TestCase):
    def setUp(self):
        folder = ROOT / "test-runtime"
        folder.mkdir(exist_ok=True)
        session = tempfile.TemporaryDirectory(prefix="desktop suite ", dir=folder)
        self.addCleanup(session.cleanup)
        self.root = Path(session.name)
        self.message = mock.Mock()
        for patch in (mock.patch.object(rdp_suite, "ROOT", str(self.root)),
                      mock.patch("sys.argv", ["rdp_suite.py", "desktop"]),
                      mock.patch("builtins.print", self.message)):
            patch.start()
            self.addCleanup(patch.stop)

    def test_missing_app_shows_setup_instructions_without_running_the_suite(self):
        with mock.patch.object(rdp_suite.subprocess, "Popen") as start:
            self.assertEqual(rdp_suite.main(), 1)
            start.assert_not_called()
            self.assertIn("RDPMonitor.exe" if os.name == "nt" else "Windows", self.message.call_args.args[0])

    @unittest.skipUnless(os.name == "nt", "Windows launcher")
    def test_portable_and_source_outputs_open_without_a_shell(self):
        for relative in ("RDPMonitor.exe", "windows/bin/Release/RDPMonitor.exe", "windows/bin/Release/2.1.0/RDPMonitor.exe"):
            with self.subTest(path=relative):
                exe = self.root / relative
                exe.parent.mkdir(parents=True, exist_ok=True)
                exe.touch()
                with mock.patch.object(rdp_suite.subprocess, "Popen") as start:
                    self.assertEqual(rdp_suite.main(), 0)
                    start.assert_called_once_with([str(exe), "--suite", str(self.root)], cwd=str(self.root))
                exe.unlink()

    @unittest.skipUnless(os.name == "nt", "Windows launcher")
    def test_unlaunchable_binary_does_not_fall_back_to_another_action(self):
        # A second executable must not silently take over after a launch failure.
        source = self.root / "windows/bin/Release/2.1.0/RDPMonitor.exe"
        source.parent.mkdir(parents=True)
        source.touch()
        (self.root / "RDPMonitor.exe").touch()
        for error, hint in ((PermissionError(), "permission"),
                            (OSError(None, "Bad image", None, 193), "x64"),
                            (OSError(), "Could not launch")):
            with self.subTest(error=error), mock.patch.object(
                    rdp_suite.subprocess, "Popen", side_effect=error) as start:
                self.assertEqual(rdp_suite.main(), 1)
                self.assertEqual(start.call_count, 1)
                self.assertIn(hint, self.message.call_args.args[0])


@unittest.skipUnless(os.environ.get("RDP_DESKTOP_PACKAGE"), "Run after packaging the Windows app")
class DesktopPackageTests(unittest.TestCase):
    def test_portable_zip_contains_only_the_checked_binary_and_documentation(self):
        package = Path(os.environ["RDP_DESKTOP_PACKAGE"])
        digest = hashlib.sha256(package.read_bytes()).hexdigest()
        checksum = Path(str(package) + ".sha256").read_text(encoding="ascii").strip()
        self.assertEqual(checksum, f"{digest}  {package.name}")
        desktop = ROOT / "windows"
        files = (desktop / "bin/Release/2.1.0/RDPMonitor.exe", desktop / "README.md",
                 ROOT / "LICENSE", desktop / "Fonts/Geist-OFL.txt", desktop / "Fonts/GeistMono-OFL.txt")
        with zipfile.ZipFile(package) as archive:
            self.assertCountEqual(archive.namelist(), [file.name for file in files])
            for file in files:
                with self.subTest(entry=file.name):
                    self.assertEqual(archive.read(file.name), file.read_bytes())
