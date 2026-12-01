import asyncio
import copy
import io
import json
import sys
import tempfile
import threading
import unittest
from concurrent.futures import Future
from contextlib import ExitStack
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "backup" / "app"))
import backup_engine
import cloud_uploader
import config_manager
import logger_utils
import restic_engine
import scheduler
from telegram_bot import TelegramManager


class BackupReliabilityTests(unittest.TestCase):
    def setUp(self):
        stack = ExitStack()
        self.addCleanup(stack.close)
        runtime = ROOT / "test-runtime"
        runtime.mkdir(exist_ok=True)
        self.root = Path(stack.enter_context(tempfile.TemporaryDirectory(dir=runtime)))
        self.patch = lambda obj, attr, **kwargs: stack.enter_context(mock.patch.object(obj, attr, **kwargs))
        self.cfg = copy.deepcopy(config_manager.DEFAULT_CONFIG)
        self.cfg["telegram"]["send_report"] = False
        self.archive = self.root / "Backup_fixture.zip"
        self.archive.write_bytes(b"fixture")
        self.patch(logger_utils, "LOG_DIR", new=str(self.root / "logs"))
        self.patch(scheduler, "RESULT_FILE", new=str(self.root / "last_result.json"))
        self.patch(scheduler, "STATE_FILE", new=str(self.root / "last_run.json"))
        self.patch(scheduler, "run_hook", return_value=True)
        self.patch(scheduler.monitor, "ping")
        self.cleanup_local = self.patch(backup_engine, "cleanup_old_local")
        self.create = self.patch(backup_engine, "create_backup", return_value=([str(self.archive)], "ok"))
        self.patch(backup_engine, "LAST_STATS", new={
            "archive": str(self.archive), "encrypted": True, "verified": True, "size": 2 * 1024**2,
        })
        self.patch(cloud_uploader, "is_available", return_value=True)
        self.patch(scheduler.time, "sleep")

    def read_result(self):
        return json.loads((self.root / "last_result.json").read_text(encoding="utf-8"))

    def test_reload_during_upload_keeps_retention_on_original_destination(self):
        self.cfg["cloud"].update(remotes=["drive:"], remote_folder="original", allow_share_links=False)
        self.patch(cloud_uploader, "RCLONE_CONFIG", new="original.conf")
        deletion = []

        def copy_archive(args, **kwargs):
            self.assertEqual(args[2], "drive:original")
            self.assertEqual(cloud_uploader.base_args()[-1], "original.conf")
            replacement = copy.deepcopy(self.cfg)
            replacement["cloud"].update(remote_folder="replacement", rclone_config="replacement.conf")
            with mock.patch.object(cloud_uploader, "_detect_config_path", return_value=""):
                cloud_uploader.configure(replacement, active=self.cfg)
            return True, ""

        def run(args, **kwargs):
            if args[0] == "delete":
                deletion.append((args[1], cloud_uploader.base_args()[-1]))
            return True, ""

        self.patch(cloud_uploader, "_run_progress", side_effect=copy_archive)
        self.patch(cloud_uploader, "_run", side_effect=run)
        self.assertEqual(scheduler.run_full_backup(self.cfg), "ok")
        self.assertEqual(deletion, [("drive:original", "original.conf")])
        self.assertEqual(cloud_uploader.base_args()[-1], "replacement.conf")

    def test_restic_reload_keeps_repository_password_and_rclone_identity(self):
        self.cfg["backup"].update(engine="restic", sources=[str(self.archive)])
        self.cfg["restic"].update(repository="fixture-a", password="fixture-a")
        self.patch(cloud_uploader, "RCLONE_CONFIG", new="original.conf")
        steps = []

        def run(cfg, args, **kwargs):
            env = restic_engine._env(cfg)
            steps.append((args[0], env["RESTIC_REPOSITORY"], env["RESTIC_PASSWORD"], env["RCLONE_CONFIG"]))
            if args[0] == "cat":
                self.cfg["restic"].update(repository="fixture-b", password="fixture-b")
                cloud_uploader.RCLONE_CONFIG = "replacement.conf"
            return 0, ""

        self.patch_restic_process()
        self.patch(restic_engine, "_run", side_effect=run)
        self.assertEqual(scheduler.run_full_backup(self.cfg), "ok")
        self.assertEqual(steps, [(operation, "fixture-a", "fixture-a", "original.conf")
                                 for operation in ("cat", "check", "forget")])

    def patch_restic_process(self):
        proc = mock.Mock(returncode=0)
        proc.stdout = io.StringIO('{"message_type": "summary", "snapshot_id": "fixture"}\n')
        proc.stderr = io.StringIO("")
        self.patch(restic_engine, "validate", return_value=None)
        self.patch(restic_engine, "_base", return_value=["fixture-restic"])
        return self.patch(restic_engine.subprocess, "Popen", return_value=proc)

    def test_restic_requires_all_sources_by_default(self):
        self.cfg["backup"].pop("require_all_sources")
        self.cfg["backup"]["sources"] = [str(self.archive), str(self.root / "missing")]
        launch = self.patch_restic_process()
        run = self.patch(restic_engine, "_run", return_value=(0, ""))
        result = restic_engine.run_backup(self.cfg)
        self.assertEqual(result["status"], "error")
        self.assertIn("missing", result["message"])
        launch.assert_not_called()
        run.assert_not_called()

    def test_restic_optional_missing_source_warns_and_skips_prune(self):
        self.cfg["backup"].update(require_all_sources=False,
                                  sources=[str(self.archive), str(self.root / "missing")])
        launch = self.patch_restic_process()
        run = self.patch(restic_engine, "_run", return_value=(0, ""))
        result = restic_engine.run_backup(self.cfg)
        self.assertEqual(result["status"], "warn")
        self.assertEqual(result["missing"], [str(self.root / "missing")])
        self.assertEqual(launch.call_args.args[0][-1], str(self.archive))
        self.assertEqual([call.args[1][0] for call in run.call_args_list], ["cat", "check"])

    def test_cloud_retries_only_the_failed_destination_on_the_same_archive(self):
        self.cfg["cloud"].update(remotes=["first:", "second:"], allow_share_links=False)
        self.cfg["schedule"]["retry_count"] = 2
        steps = []

        def upload(path, cfg, *args, **kwargs):
            remotes = cfg["cloud"]["remotes"]
            steps.append(("upload", path, tuple(remotes)))
            if len(steps) == 1:
                return [("first:", True, "ok"), ("second:", False, "failed")]
            return [(remote, True, "ok") for remote in remotes]

        self.patch(cloud_uploader, "upload_to_cloud", side_effect=upload)
        self.patch(cloud_uploader, "apply_retention",
                   side_effect=lambda remote, *args, **kwargs: steps.append(("prune", remote)))
        self.assertEqual(scheduler.run_with_retries(self.cfg), "ok")
        self.create.assert_called_once()
        self.assertEqual(steps, [("upload", str(self.archive), ("first:", "second:")),
                                 ("upload", str(self.archive), ("second:",)),
                                 ("prune", "first:"), ("prune", "second:")])
        self.assertEqual(self.read_result()["cloud_ok"], 2)

    def test_partial_capture_stays_partial_even_when_all_deliveries_succeed(self):
        self.cfg["cloud"].update(remotes=["drive:"], allow_share_links=False)
        self.create.return_value = ([str(self.archive)], "partial")
        upload = self.patch(cloud_uploader, "upload_to_cloud", return_value=[("drive:", True, "ok")])
        retain = self.patch(cloud_uploader, "apply_retention")
        self.assertEqual(scheduler.run_with_retries(self.cfg), "partial")
        self.create.assert_called_once()
        upload.assert_called_once()
        retain.assert_not_called()
        self.cleanup_local.assert_not_called()

    def telegram(self, send_message):
        self.cfg["telegram"].update(bot_token="fixture", api_id="1", api_hash="fixture",
                                    chat_id="123", direct_max_mb=1, delivery_timeout=2)
        manager = TelegramManager(self.cfg)
        manager.loop = asyncio.new_event_loop()
        self.addCleanup(manager.loop.close)
        worker = threading.Thread(target=manager.loop.run_forever)
        worker.start()
        self.addCleanup(worker.join, 2)
        def stop_loop():
            async def drain():
                tasks = [task for task in asyncio.all_tasks() if task is not asyncio.current_task()]
                for task in tasks:
                    task.cancel()
                await asyncio.gather(*tasks, return_exceptions=True)

            try:
                asyncio.run_coroutine_threadsafe(drain(), manager.loop).result(2)
            finally:
                manager.loop.call_soon_threadsafe(manager.loop.stop)

        self.addCleanup(stop_loop)
        manager._running = True
        manager.client = mock.Mock(send_message=send_message)
        return manager

    def prepare_links(self):
        self.cfg["cloud"].update(remotes=["drive:"], allow_share_links=True)
        upload = self.patch(cloud_uploader, "upload_to_cloud", return_value=[("drive:", True, "ok")])
        links = self.patch(cloud_uploader, "get_share_link",
                           return_value={"drive:": "https://example.invalid/fixture"})
        retention = self.patch(cloud_uploader, "apply_retention")
        return upload, links, retention

    def test_async_link_failure_is_partial_and_does_not_prune(self):
        _, _, retention = self.prepare_links()
        send = mock.AsyncMock(side_effect=RuntimeError("fixture rejection"))
        manager = self.telegram(send)
        self.assertEqual(scheduler.run_full_backup(self.cfg, tg=manager), "partial")
        send.assert_awaited_once()
        self.assertEqual(self.read_result()["telegram_failed"], 1)
        self.assertEqual(manager.delivery_failures, 0)
        retention.assert_not_called()

    def test_async_link_retry_reuses_completed_cloud_upload_and_link(self):
        upload, links, retention = self.prepare_links()
        self.cfg["schedule"]["retry_count"] = 2
        send = mock.AsyncMock(side_effect=[RuntimeError("fixture rejection"), None])
        manager = self.telegram(send)
        self.assertEqual(scheduler.run_with_retries(self.cfg, tg=manager), "ok")
        self.create.assert_called_once()
        upload.assert_called_once()
        links.assert_called_once()
        retention.assert_called_once()
        self.assertEqual(send.await_count, 2)
        self.assertEqual(self.read_result()["telegram_delivered"], 1)

    def test_cancellation_during_delivery_backoff_skips_retention_and_retry(self):
        self.cfg["cloud"].update(remotes=["drive:"], allow_share_links=False)
        cancel = threading.Event()

        def during_backoff(timeout):
            cancel.set()
            return True

        upload = self.patch(cloud_uploader, "upload_to_cloud", return_value=[("drive:", False, "failed")])
        retain = self.patch(cloud_uploader, "apply_retention")
        with mock.patch.object(cancel, "wait", side_effect=during_backoff):
            self.assertEqual(scheduler.run_with_retries(self.cfg, cancel_event=cancel), "cancelled")
        upload.assert_called_once()
        retain.assert_not_called()

    def test_telegram_retry_only_sends_unconfirmed_multipart_documents(self):
        manager = self.telegram(mock.AsyncMock(return_value=mock.Mock(id=1)))
        self.cfg["telegram"]["direct_max_mb"] = 45
        self.cfg["schedule"]["retry_count"] = 2
        paths = [Path(f"{self.archive}.part001"), Path(f"{self.archive}.part002")]
        for path in paths:
            path.write_bytes(b"fixture")
        split = self.patch(backup_engine, "split_file", return_value=list(map(str, paths)))
        manager.client.send_document = mock.AsyncMock(
            side_effect=[None, RuntimeError("fixture rejection"), None])

        self.assertEqual(scheduler.run_with_retries(self.cfg, tg=manager), "ok")
        self.create.assert_called_once()
        split.assert_called_once()
        self.assertEqual([call.args[1] for call in manager.client.send_document.await_args_list],
                         [str(paths[0]), str(paths[1]), str(paths[1])])
        self.assertEqual(self.read_result()["telegram_delivered"], 1)

    def test_cancellation_interrupts_in_flight_link_without_retry(self):
        _, _, retention = self.prepare_links()
        cancel = threading.Event()
        stopped = threading.Event()

        async def send(_chat, text):
            if text == "Backup cancelled by user.":
                return None
            try:
                cancel.set()
                await asyncio.Event().wait()
            finally:
                stopped.set()

        manager = self.telegram(mock.AsyncMock(side_effect=send))
        self.assertEqual(scheduler.run_with_retries(self.cfg, tg=manager, cancel_event=cancel),
                         "cancelled")
        self.assertTrue(stopped.wait(1))
        self.create.assert_called_once()
        retention.assert_not_called()

    def test_unconfirmed_timed_out_link_does_not_prune_or_resend(self):
        _, _, retention = self.prepare_links()
        manager = self.telegram(mock.AsyncMock())
        self.cfg["telegram"]["delivery_timeout"] = 0

        future = Future()
        with mock.patch.object(manager, "queue_backup_message", return_value=future) as queue:
            self.assertEqual(scheduler.run_with_retries(self.cfg, tg=manager), "partial")
        queue.assert_called_once()
        self.assertTrue(future.cancelled())
        retention.assert_not_called()

    def test_telegram_recipient_stays_fixed_when_config_changes_during_upload(self):
        _, _, _ = self.prepare_links()
        send = mock.AsyncMock()
        manager = self.telegram(send)
        manager._connection = (manager.client, manager._identity(self.cfg["telegram"]))

        def update_during_upload(*args, **kwargs):
            replacement = copy.deepcopy(self.cfg)
            replacement["telegram"]["chat_id"] = "456"
            config_manager.replace_config(self.cfg, replacement)
            return [("drive:", True, "ok")]

        self.patch(cloud_uploader, "upload_to_cloud", side_effect=update_during_upload)
        self.assertEqual(scheduler.run_full_backup(self.cfg, tg=manager), "ok")
        send.assert_awaited_once()
        self.assertEqual(send.await_args.args[0], 123)
        self.assertEqual(self.cfg["telegram"]["chat_id"], "456")

    def test_ordinary_telegram_reports_keep_queue_semantics_and_file_counters(self):
        manager = self.telegram(mock.AsyncMock(side_effect=RuntimeError("fixture rejection")))
        self.assertIs(manager.send_message("ordinary report"), True)
        self.assertTrue(manager.wait_pending_uploads(1))
        self.assertEqual((manager.delivery_success, manager.delivery_failures), (0, 0))

    def test_silent_rclone_upload_can_be_cancelled(self):
        cancel = threading.Event()
        reading = threading.Event()
        killed = threading.Event()

        class SilentOutput:
            def __enter__(self):
                return self

            def __exit__(self, *exc):
                pass

            def __iter__(self):
                reading.set()
                killed.wait(3)
                yield from ()

        self.cfg["cloud"].update(remotes=["drive:"], allow_share_links=False)
        self.patch(cloud_uploader, "find_rclone", return_value="fixture-rclone")
        process = mock.Mock(stdout=SilentOutput(), returncode=1)
        process.kill.side_effect = killed.set
        self.patch(cloud_uploader.subprocess, "Popen", return_value=process)
        keep = self.patch(cloud_uploader, "apply_retention")

        def cancel_while_reading():
            if reading.wait(1):
                cancel.set()

        canceller = threading.Thread(target=cancel_while_reading)
        canceller.start()
        self.addCleanup(canceller.join, 2)
        self.assertEqual(scheduler.run_full_backup(self.cfg, cancel_event=cancel), "cancelled")
        process.kill.assert_called_once()
        keep.assert_not_called()


    def test_silent_restic_backup_can_be_cancelled_before_prune(self):
        cancel = threading.Event()
        stopped = threading.Event()
        self.cfg["backup"].update(engine="restic", sources=[str(self.archive)])

        def read_stdout():
            cancel.set()
            stopped.wait(0.7)
            yield from ()

        self.patch(restic_engine, "validate", return_value=None)
        self.patch(restic_engine, "_base", return_value=["fixture-restic"])
        process = mock.Mock(returncode=1, stdout=read_stdout(), stderr=io.StringIO(""))
        self.patch(restic_engine.subprocess, "Popen", return_value=process)
        terminate = self.patch(restic_engine, "_terminate_tree", side_effect=lambda proc: stopped.set())
        commands = self.patch(restic_engine, "_run", return_value=(0, ""))

        self.assertEqual(scheduler.run_full_backup(self.cfg, cancel_event=cancel), "cancelled")
        terminate.assert_called_once_with(process)
        self.assertEqual([call.args[1] for call in commands.call_args_list], [["cat", "config"]])
