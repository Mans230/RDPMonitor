import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
import sys

from test_connect import keys


@unittest.skipUnless(sys.platform == "win32", "Windows preview")
class LocalPreview(unittest.TestCase):
    def test_https_discovery_with_loopback_certificate(self):
        import local
        import requests
        from threading import Thread
        def verify(token, transport, audience):
            return dict(sub="one", email="me@example.com", email_verified=True, aud=audience)
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            with patch.multiple(local, DATA=root, DB=root/"test.db", CERT=root/"raw/local.pem"):
                context = local.tls_context(local.prepare())
                app = local.preview("me@example.com", "phone", verify)
                with local.make_server("127.0.0.1", 0, app, ssl_context=context) as server:
                    from threading import Event
                    from queue import Queue
                    pending, accepted = Queue(), Queue()
                    waiting, release = Event(), Event()
                    def delayed_input(message):
                        waiting.set()
                        return "yes" if release.wait(10) else "no"
                    thread = Thread(target=server.serve_forever, daemon=True)
                    thread.start()
                    try:
                        with requests.Session() as session:
                            session.trust_env = False
                            response = session.post(f"https://localhost:{server.server_port}/v1/discover",
                                headers={"Authorization":"Bearer fixture"}, json={"pub":keys()[2]},
                                verify=str(local.CERT), timeout=5)
                            self.assertEqual(response.status_code, 200)
                            self.assertFalse(response.json()["servers"][0]["online"])
                            with patch("builtins.input", side_effect=delayed_input):
                                pending.put("fixture")
                                worker = Thread(target=local.prompt_approvals, args=(pending, accepted), daemon=True)
                                worker.start()
                                self.assertTrue(waiting.wait(2))
                                try:
                                    retry = session.send(response.request.copy(), verify=str(local.CERT), timeout=5)
                                    self.assertEqual(retry.status_code, 200)
                                    self.assertTrue(accepted.empty())
                                finally:
                                    release.set()
                                self.assertEqual(accepted.get(timeout=2), "fixture")
                    finally:
                        server.shutdown()
                        thread.join()

    def test_only_selected_verified_account_can_discover(self):
        import local
        def verify(token, transport, audience):
            return dict(sub=token, email="me@example.com" if token != "other" else "other@example.com",
                        email_verified=token != "unverified", aud=audience)
        with tempfile.TemporaryDirectory() as folder, patch.object(local, "DB", Path(folder)/"test.db"):
            client = local.preview("me@example.com", "phone", verify).test_client()
            pub = keys()[2]
            def discover(token):
                return client.post("/v1/discover", headers={"Authorization":"Bearer "+token}, json={"pub":pub})
            self.assertEqual(discover("other").status_code,401)
            self.assertEqual(discover("unverified").status_code,401)
            self.assertEqual(discover("one").json["servers"][0]["vm"],"local")
            self.assertEqual(discover("different-subject").status_code,401)
            self.assertEqual(client.post("/v1/enroll").status_code,404)
            self.assertEqual(client.post("/v1/publish").status_code,404)
