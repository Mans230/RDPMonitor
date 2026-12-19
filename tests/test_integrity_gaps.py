"""Regression tests for enforcement paths that previously reported success
without proving the requested security state."""
import contextlib
import copy
import datetime
import importlib.metadata as metadata
import importlib.util
import re
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "backup" / "app"))
import rdp_monitor as rm  # noqa: E402
import restore  # noqa: E402
import restic_engine  # noqa: E402


def result(stdout=b"", code=0):
    return mock.Mock(stdout=stdout, stderr=b"", returncode=code)


def release_needs_all_jobs(text):
    """True when release depends on every other job in the workflow."""
    jobs_start = text.find("\njobs:\n")
    if jobs_start < 0:
        return False
    jobs = set(re.findall(r"^  ([A-Za-z0-9_-]+):$", text[jobs_start:],
                          re.MULTILINE))
    jobs.discard("release")
    start = text.find("\n  release:")
    if start < 0:
        return False
    needs = re.search(r"\n    needs: \[(.*?)\]", text[start:])
    if needs is None:
        return False
    declared = {item.strip() for item in needs.group(1).split(",")}
    return declared == jobs


class MonitorEnforcementTests(unittest.TestCase):
    def setUp(self):
        self.stack = contextlib.ExitStack()
        self.addCleanup(self.stack.close)
        runtime = tempfile.TemporaryDirectory()
        self.addCleanup(runtime.cleanup)
        self.stack.enter_context(mock.patch.object(
            rm, "AUTO_BANS_FILE", runtime.name + "/auto_bans.json"))
        self.stack.enter_context(mock.patch.object(
            rm, "BLOCKED_FILE", runtime.name + "/blocked.json"))
        cfg = copy.deepcopy(rm.DEFAULT_CONFIG)
        cfg.update(failed_login_block=False, failed_login_block_threshold=10,
                   failed_login_alerts=False, subnetblock=False, trap_users=[],
                   failed_login_window=15, rdp_allowed_ips=[],
                   rdp_port=3389, rdphours="", rdpsched_blocked=False,
                   lockdown_until=time.time() + 600, panic_active=False)
        for name, value in (("config", cfg), ("_seen_4625", {}),
                            ("_failed_logins", {}), ("_blocked", {})):
            self.stack.enter_context(mock.patch.object(rm, name, value))
        for name in ("save_config", "send_message", "send_buttons",
                     "audit_record", "block_subnet"):
            setattr(self, name, self.stack.enter_context(
                mock.patch.object(rm, name)))
        self.native = self.stack.enter_context(
            mock.patch.object(rm.subprocess, "run", return_value=result()))
        self.netsh = self.stack.enter_context(
            mock.patch.object(rm, "_netsh", return_value=(True, "")))

    def row(self, ip="203.0.113.23", user="guest"):
        stamp = datetime.datetime.fromtimestamp(
            time.time(), datetime.timezone.utc).isoformat()
        return (user + "|" + ip + "|" + stamp + "\n").encode()

    def test_lockdown_blocks_the_first_attempt_without_the_global_switch(self):
        self.assertFalse(rm.config["failed_login_block"])
        self.native.return_value = result(self.row())
        with mock.patch.object(rm, "block_ip",
                               return_value=(True, "added")) as block:
            rm._check_failed_logons_impl()
        block.assert_called_once_with("203.0.113.23", automatic=True)

    def test_lockdown_scan_runs_even_when_alerting_and_blocking_are_off(self):
        with mock.patch.object(rm, "_check_start", return_value=True), \
                mock.patch.object(rm, "_check_end"), \
                mock.patch.object(rm, "expire_auto_bans"), \
                mock.patch.object(rm, "_check_failed_logons_impl") as scan:
            rm.check_failed_logons()
        scan.assert_called_once()

    def test_panic_rule_must_be_enabled_inbound_tcp_block_on_the_current_port(self):
        with mock.patch.object(rm, "_firewall_rule_check",
                               return_value=1) as check:
            self.assertTrue(rm._panic_rule_exists())
        check.assert_called_once_with(
            rm.PANIC_RULE, enabled=True, direction="Inbound", action="Block",
            port=3389, protocol="TCP")

    def test_disabled_or_unreadable_panic_rule_is_not_proof(self):
        for count, gone in ((0, True), (None, False)):
            with self.subTest(count=count), \
                    mock.patch.object(rm, "_firewall_rule_check",
                                      return_value=count):
                self.assertFalse(rm._panic_rule_exists())
                self.assertEqual(rm._panic_rule_gone(), gone)

    def test_panic_on_does_not_activate_without_an_effective_rule(self):
        with mock.patch.object(rm, "ps_ok", return_value=True), \
                mock.patch.object(rm, "_panic_rule_exists", return_value=False):
            rm.panic_on()
        self.assertFalse(rm.config["panic_active"])
        self.save_config.assert_not_called()
        self.assertIn("Not activated", self.send_message.call_args.args[0])

    def test_panic_on_activates_only_after_verification(self):
        with mock.patch.object(rm, "ps_ok", return_value=True), \
                mock.patch.object(rm, "_panic_rule_exists", return_value=True):
            rm.panic_on()
        self.assertTrue(rm.config["panic_active"])
        self.save_config.assert_called_once()

    def test_panic_off_keeps_state_until_the_rule_is_proven_gone(self):
        rm.config["panic_active"] = True
        with mock.patch.object(rm, "_panic_rule_gone", return_value=False):
            rm.panic_off()
        self.assertTrue(rm.config["panic_active"])
        self.save_config.assert_not_called()

    def test_allow_sync_failure_alerts_once_until_a_success(self):
        rm.config.update(rdp_allow_active=True, rdp_allowed_ips=["198.51.100.10"],
                         lockdown_until=0)
        self.native.return_value = result(b"3389")
        with mock.patch.object(rm, "_rdp_registry_port", return_value=3390), \
                mock.patch.object(rm, "apply_rdp_allow", return_value=False), \
                mock.patch.object(rm, "_allow_sync_failure_reported", False):
            rm.check_rdp_allow_sync()
            rm.check_rdp_allow_sync()
        self.send_message.assert_called_once()

    def test_schedule_does_not_report_open_when_verification_fails(self):
        rm.config.update(rdphours="1-5", rdpsched_blocked=True)
        fixed = datetime.datetime(2026, 1, 1, 3, 0)
        with mock.patch.object(rm, "datetime",
                               mock.Mock(now=mock.Mock(return_value=fixed))), \
                mock.patch.object(rm, "_scheduled_rule_active",
                                  return_value=None):
            rm.rdp_schedule_tick()
        self.assertTrue(rm.config["rdpsched_blocked"])
        self.send_message.assert_not_called()

    def test_schedule_reports_open_only_after_zero_matching_rules(self):
        rm.config.update(rdphours="1-5", rdpsched_blocked=True)
        fixed = datetime.datetime(2026, 1, 1, 3, 0)
        with mock.patch.object(rm, "datetime",
                               mock.Mock(now=mock.Mock(return_value=fixed))), \
                mock.patch.object(rm, "_scheduled_rule_active", return_value=0):
            rm.rdp_schedule_tick()
        self.assertFalse(rm.config["rdpsched_blocked"])
        self.assertIn("opened", self.send_message.call_args.args[0])

    def test_schedule_does_not_report_closed_without_an_effective_rule(self):
        rm.config.update(rdphours="9-17", rdpsched_blocked=False)
        fixed = datetime.datetime(2026, 1, 1, 3, 0)
        with mock.patch.object(rm, "datetime",
                               mock.Mock(now=mock.Mock(return_value=fixed))), \
                mock.patch.object(rm, "_scheduled_rule_active",
                                  return_value=None):
            rm.rdp_schedule_tick()
        self.send_message.assert_not_called()

    def test_schedule_does_not_record_blocked_when_command_failed(self):
        rm.config.update(rdphours="9-17", rdpsched_blocked=False)
        self.netsh.return_value = (False, "denied")
        fixed = datetime.datetime(2026, 1, 1, 3, 0)
        with mock.patch.object(rm, "datetime",
                               mock.Mock(now=mock.Mock(return_value=fixed))), \
                mock.patch.object(rm, "_scheduled_rule_active",
                                  return_value=None):
            rm.rdp_schedule_tick()
        self.assertFalse(rm.config["rdpsched_blocked"])


class BackupDrillTests(unittest.TestCase):
    def setUp(self):
        runtime = tempfile.TemporaryDirectory()
        self.addCleanup(runtime.cleanup)
        self.root = Path(runtime.name)

    def cfg(self, engine):
        return {"backup": {"engine": engine}, "restore_drill": {"keep": False}}

    def test_restic_drill_uses_restic_and_never_a_local_zip(self):
        with mock.patch.object(restore, "list_backups") as local, \
                mock.patch.object(restic_engine, "restore_drill",
                                  return_value={"status": "ok",
                                                "message": "verified"}) as drill:
            res = restore.run_drill(self.cfg("restic"), str(self.root))
        local.assert_not_called()
        drill.assert_called_once()
        self.assertEqual(res["status"], "ok")

    def test_restic_drill_failure_is_surfaced_instead_of_falling_back(self):
        with mock.patch.object(restore, "list_backups") as local, \
                mock.patch.object(restic_engine, "restore_drill",
                                  return_value={"status": "error",
                                                "message": "no snapshots"}):
            res = restore.run_drill(self.cfg("restic"), str(self.root))
        local.assert_not_called()
        self.assertEqual(res["status"], "error")
        self.assertIn("no snapshots", res["message"])

    def test_zip_drill_still_uses_local_archives(self):
        with mock.patch.object(restore, "list_backups",
                               return_value=[]) as local, \
                mock.patch.object(restic_engine, "restore_drill") as drill:
            res = restore.run_drill(self.cfg("zip"), str(self.root))
        local.assert_called_once()
        drill.assert_not_called()
        self.assertEqual(res["status"], "error")


class ReleaseGateTests(unittest.TestCase):
    def test_release_waits_for_every_validation_job(self):
        text = (ROOT / ".github" / "workflows" / "tests.yml").read_text(
            encoding="utf-8")
        self.assertTrue(release_needs_all_jobs(text),
                        "release does not wait for every validation job")
        probe = "ungated_validation_probe"
        self.assertNotIn(probe, text)
        with_probe = text.replace(
            "\n  release:", f"\n  {probe}:\n    runs-on: windows-latest\n"
            "    steps: []\n\n  release:", 1)
        self.assertFalse(release_needs_all_jobs(with_probe),
                         "a newly added validation job escaped the release gate")

    def test_install_docs_install_passkeys_and_enable_private_panel_first(self):
        text = (ROOT / "README.md").read_text(encoding="utf-8")
        self.assertIn(
            "python -m pip install -r requirements.txt -r requirements-passkey.txt",
            text)
        self.assertIn(
            "python webconsole\\RDPWebConsole.py private-enable https://machine.tailnet.ts.net",
            text)
        install = text.index("**2. Install the dependencies.**")
        private = text.index("private-enable", install)
        tasks = text.index("**6. Register the Windows tasks.**")
        self.assertLess(private, tasks)


class DependencyLockTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        path = ROOT / "scripts" / "lock_dependencies.py"
        spec = importlib.util.spec_from_file_location("lock_dependencies", path)
        cls.lock = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(cls.lock)

    def read_pins(self, path):
        pins = {}
        for line in path.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if line and not line.startswith("#"):
                name, _, version = line.partition("==")
                pins[self.lock.canonicalize_name(name)] = version
        return pins

    def test_passkey_dependencies_are_part_of_the_gate(self):
        self.assertIn("requirements-passkey.txt",
                      self.lock.RUNTIME_REQUIREMENTS)
        locked = self.read_pins(ROOT / "requirements.lock.txt")
        for requirement in self.lock.requirements(
                ROOT / "requirements-passkey.txt"):
            name = self.lock.canonicalize_name(requirement.name)
            self.assertIn(name, locked, "passkey dependency is not locked")
            self.assertIn(locked[name], requirement.specifier,
                          "lock and requirements-passkey.txt disagree")

    def test_changed_passkey_pin_fails_the_snapshot_check(self):
        try:
            metadata.distribution("fido2")
        except metadata.PackageNotFoundError:
            self.skipTest("fido2 is not installed in this environment")
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / "requirements.txt").write_text("", encoding="utf-8")
            (root / "requirements-passkey.txt").write_text(
                "fido2==0.0.1\n", encoding="utf-8")
            with mock.patch.object(self.lock, "ROOT", root):
                with self.assertRaises(ValueError):
                    self.lock.installed_closure()


if __name__ == "__main__":
    unittest.main()
