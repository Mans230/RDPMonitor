"""Regressions: the firewall must never open RDP while a restriction is reported.

Covers four integrity gaps:
  * the panel allow-list API must not drop the last address into "no restriction"
  * firewall rollback must restore the previous allow-list, not a general rule
  * an RDP port change must not report success with the restriction unapplied
  * saving backup settings must not unregister the suite scheduled tasks
"""

import sys
import time
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

import tkinter.messagebox as tk_messagebox


ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "backup" / "app"))
import rdp_monitor as rm  # noqa: E402
import main as backup_main  # noqa: E402


class Result:
    def __init__(self, stdout=b"", stderr=b"", returncode=0):
        self.stdout = stdout
        self.stderr = stderr
        self.returncode = returncode


class AllowListPanelTests(unittest.TestCase):
    def setUp(self):
        self.old_config = rm.config
        rm.config = {
            "rdp_port": 3389,
            "rdp_allowed_ips": ["198.51.100.10"],
            "rdp_allow_active": True,
            "learned_ips": {},
            "learn_for_lockdown": False,
            "rdpallow_disabled_rules": [],
            "pre_default_inbound": {},
        }

    def tearDown(self):
        rm.config = self.old_config

    def test_panel_remove_refuses_to_drop_the_last_address_while_restricted(self):
        with mock.patch.object(rm, "apply_rdp_allow") as apply, \
                mock.patch.object(rm, "save_config") as save, \
                mock.patch.object(rm, "audit_record"):
            ok, message = rm.api_rdp_allow_remove("198.51.100.10")
        self.assertFalse(ok)
        self.assertIn("last", message)
        apply.assert_not_called()
        save.assert_not_called()
        self.assertEqual(rm.config["rdp_allowed_ips"], ["198.51.100.10"])
        self.assertTrue(rm.config["rdp_allow_active"])

    def test_panel_remove_keeps_saved_list_when_the_firewall_rejects_it(self):
        rm.config["rdp_allowed_ips"] = ["198.51.100.10", "198.51.100.11"]
        with mock.patch.object(rm, "apply_rdp_allow", return_value=False), \
                mock.patch.object(rm, "save_config") as save, \
                mock.patch.object(rm, "audit_record"):
            ok, _ = rm.api_rdp_allow_remove("198.51.100.11")
        self.assertFalse(ok)
        save.assert_not_called()
        self.assertIn("198.51.100.11", rm.config["rdp_allowed_ips"])

    def test_panel_remove_last_address_is_allowed_when_not_restricted(self):
        rm.config["rdp_allow_active"] = False
        with mock.patch.object(rm, "apply_rdp_allow") as apply, \
                mock.patch.object(rm, "save_config"), \
                mock.patch.object(rm, "audit_record"):
            ok, _ = rm.api_rdp_allow_remove("198.51.100.10")
        self.assertTrue(ok)
        apply.assert_not_called()
        self.assertEqual(rm.config["rdp_allowed_ips"], [])

    def test_panel_add_saves_only_after_the_firewall_accepts_it(self):
        with mock.patch.object(rm, "apply_rdp_allow", return_value=False) as apply, \
                mock.patch.object(rm, "save_config") as save, \
                mock.patch.object(rm, "audit_record"):
            ok, _ = rm.api_rdp_allow_add("198.51.100.12")
        self.assertFalse(ok)
        apply.assert_called_once_with(["198.51.100.10", "198.51.100.12"])
        save.assert_not_called()
        self.assertNotIn("198.51.100.12", rm.config["rdp_allowed_ips"])

    def test_bot_commands_cannot_remove_the_last_address_during_lockdown(self):
        rm.config.update(lockdown_until=time.time() + 600)
        with mock.patch.object(rm, "apply_rdp_allow") as apply, \
                mock.patch.object(rm, "save_config") as save, \
                mock.patch.object(rm, "send_message"), \
                mock.patch.object(rm, "send_buttons"), \
                mock.patch.object(rm, "audit_record"):
            rm.handle_command("/rdpallow del 198.51.100.10")
            rm.handle_command("/whitelist del 198.51.100.10")
        apply.assert_not_called()
        save.assert_not_called()
        self.assertEqual(rm.config["rdp_allowed_ips"], ["198.51.100.10"])
        self.assertTrue(rm.lockdown_active())


class FirewallRollbackTests(unittest.TestCase):
    def setUp(self):
        self.old_config = rm.config
        rm.config = {
            "rdp_port": 3389,
            "rdp_allowed_ips": ["198.51.100.10"],
            "rdp_allow_active": True,
            "learned_ips": {},
            "learn_for_lockdown": False,
            "rdpallow_disabled_rules": [],
            "pre_default_inbound": {},
        }

    def tearDown(self):
        rm.config = self.old_config

    def test_rollback_reinstalls_the_previous_allow_list(self):
        with mock.patch.object(rm, "_delete_allow_rules") as delete, \
                mock.patch.object(rm, "_create_trusted_rules",
                                  return_value=(True, "")) as trusted, \
                mock.patch.object(rm, "_create_general_rdp_rule") as general, \
                mock.patch.object(rm, "save_config"):
            ok = rm._rollback_rdp_allow(3389, [], [], ["198.51.100.10"], True)
        self.assertTrue(ok)
        delete.assert_called_once_with(3389)
        trusted.assert_called_once_with(3389, ["198.51.100.10"])
        general.assert_not_called()

    def test_rollback_fails_closed_when_the_previous_list_is_unknown(self):
        with mock.patch.object(rm, "_delete_allow_rules"), \
                mock.patch.object(rm, "_create_trusted_rules") as trusted, \
                mock.patch.object(rm, "_create_general_rdp_rule") as general, \
                mock.patch.object(rm, "save_config"):
            ok = rm._rollback_rdp_allow(3389, [], [], [], True)
        self.assertFalse(ok)
        trusted.assert_not_called()
        general.assert_not_called()

    def test_rollback_restores_an_open_port_only_when_it_was_open_before(self):
        with mock.patch.object(rm, "_delete_allow_rules"), \
                mock.patch.object(rm, "_create_trusted_rules") as trusted, \
                mock.patch.object(rm, "_create_general_rdp_rule",
                                  return_value=(True, "")) as general, \
                mock.patch.object(rm, "save_config"):
            ok = rm._rollback_rdp_allow(3389, [], [], [], False)
        self.assertTrue(ok)
        trusted.assert_not_called()
        general.assert_called_once_with(3389)

    def test_failed_apply_restores_the_previous_restriction(self):
        with mock.patch.object(rm, "_create_trusted_rules",
                               return_value=(True, "")) as trusted, \
                mock.patch.object(rm, "_scan_broad_rules", return_value=(None, [])), \
                mock.patch.object(rm, "_netsh", return_value=(True, "")), \
                mock.patch.object(rm, "_delete_allow_rules"), \
                mock.patch.object(rm, "_create_general_rdp_rule") as general, \
                mock.patch.object(rm, "save_config"):
            self.assertFalse(rm.apply_rdp_allow(
                ["198.51.100.10", "198.51.100.11"]))
        general.assert_not_called()
        self.assertEqual(trusted.call_args_list[-1],
                         mock.call(3389, ["198.51.100.10"]))

    def test_first_time_apply_failure_is_not_reported_as_a_restored_restriction(self):
        rm.config.update(rdp_allow_active=False, rdp_allowed_ips=[])
        with mock.patch.object(rm, "_create_trusted_rules",
                               return_value=(False, "netsh denied")), \
                mock.patch.object(rm, "_create_general_rdp_rule") as general, \
                mock.patch.object(rm, "_firewall_rule_count", return_value=1), \
                mock.patch.object(rm, "save_config"):
            self.assertFalse(rm.apply_rdp_allow(["198.51.100.10"]))
        self.assertIn("netsh denied", rm._allow_fail_info)
        general.assert_not_called()


class ChangePortTests(unittest.TestCase):
    def setUp(self):
        self.old_config = rm.config
        rm.config = {
            "rdp_port": 3389,
            "rdp_allowed_ips": ["198.51.100.10"],
            "rdp_allow_active": True,
            "learned_ips": {},
            "learn_for_lockdown": False,
            "rdpallow_disabled_rules": [],
            "pre_default_inbound": {},
        }

    def tearDown(self):
        rm.config = self.old_config

    def test_port_change_refused_before_touching_anything_when_list_is_empty(self):
        rm.config.update(rdp_allow_active=True, rdp_allowed_ips=[])
        with mock.patch.object(rm.psutil, "net_connections", return_value=[]), \
                mock.patch.object(rm, "ps_ok") as ps:
            res = rm.change_rdp_port(34567)
        self.assertFalse(res["reg"])
        self.assertIn("allow-list", res["error"])
        ps.assert_not_called()

    def test_port_change_reports_a_failed_restriction_and_fails_closed(self):
        listener = SimpleNamespace(status=rm.psutil.CONN_LISTEN,
                                   laddr=SimpleNamespace(port=34567), pid=4321)
        scans = iter([[], [listener]])
        with mock.patch.object(rm.psutil, "net_connections",
                               side_effect=lambda *a, **k: next(scans, [listener])), \
                mock.patch.object(rm, "ps_ok", return_value=True), \
                mock.patch.object(rm.subprocess, "run", return_value=Result(b"4321")), \
                mock.patch.object(rm, "apply_rdp_allow", return_value=False), \
                mock.patch.object(rm, "_allow_fail_info", ""), \
                mock.patch.object(rm, "_netsh", return_value=(True, "")) as netsh, \
                mock.patch.object(rm, "save_config"):
            res = rm.change_rdp_port(34567)
        self.assertTrue(res["listen"])
        self.assertFalse(res["allow"])
        self.assertIn("34567", res["error"])
        deleted = [" ".join(call.args[0]) for call in netsh.call_args_list]
        self.assertTrue(any("delete" in cmd and "RDPMonitor RDP 34567" in cmd
                            for cmd in deleted))
        self.assertEqual(rm.config["rdp_port"], 34567)


class BackupAutostartTests(unittest.TestCase):
    def make_app(self, desired, saved):
        app = object.__new__(backup_main.BackupApp)
        app.cfg = {"general": {"autostart": saved}}
        app.autostart_var = SimpleNamespace(get=lambda: desired)
        app._autostart_saved = saved
        return app

    def run_save(self, app, apply_ok=True):
        with mock.patch.object(backup_main.BackupApp, "_collect_into_cfg",
                               return_value={}), \
                mock.patch.object(backup_main, "save_config"), \
                mock.patch.object(backup_main, "replace_config"), \
                mock.patch.object(backup_main.BackupApp, "_apply_autostart",
                                  return_value=apply_ok) as apply_autostart, \
                mock.patch.object(tk_messagebox, "showinfo"), \
                mock.patch.object(tk_messagebox, "showerror"):
            self.assertTrue(app.on_save())
        return apply_autostart

    def test_saving_settings_does_not_touch_suite_tasks(self):
        app = self.make_app(False, False)
        apply_autostart = self.run_save(app)
        apply_autostart.assert_not_called()

    def test_changing_the_autostart_switch_still_registers_or_removes(self):
        app = self.make_app(False, True)
        apply_autostart = self.run_save(app)
        apply_autostart.assert_called_once_with()
        self.assertFalse(app._autostart_saved)

    def test_failed_installer_keeps_the_previous_baseline_for_a_retry(self):
        app = self.make_app(True, False)
        apply_autostart = self.run_save(app, apply_ok=False)
        apply_autostart.assert_called_once_with()
        self.assertFalse(app._autostart_saved)


if __name__ == "__main__":
    unittest.main()
