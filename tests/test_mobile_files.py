import http.client
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest import mock
from urllib.parse import urlencode


@unittest.skipUnless(os.name == "nt", "Windows transfer handles")
class MobileFilesTests(unittest.TestCase):
    def setUp(self):
        self.enterContext(mock.patch.dict(os.environ, {"RDPWC_NO_INIT": "1"}))
        sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "webconsole"))
        self.addCleanup(sys.path.remove, sys.path[0])
        import RDPWebConsole as wc
        self.wc = wc
        from mobile_files import MobileFiles

        workspace = Path(__file__).resolve().parents[1] / "test-runtime"
        workspace.mkdir(exist_ok=True)
        self.temp = self.enterContext(tempfile.TemporaryDirectory(dir=workspace))
        self.root = Path(self.temp) / "mobile-transfers"
        self.root.mkdir()
        self.now = 100
        self.files = MobileFiles(self.temp, clock=lambda: self.now)
        self.addCleanup(self.files.close)
        self.origin = "https://files.tail.ts.net"
        self.addr = "100.64.1.2"
        self.state = dict(auth_mode="passkey", trusted_proxy_origin=self.origin,
                          passkey_origin=self.origin, mobile_files_enabled=True)
        self.enterContext(mock.patch.multiple(wc, STATE=self.state, BIND="127.0.0.1",
                                              _mobile_files=self.files, _sessions={}, USAGE_FILE=str(Path(self.temp) / "usage.jsonl")))
        self.passkeys = self.enterContext(mock.patch.object(wc, "passkey_store"))
        self.store = self.passkeys.return_value
        self.store.active.return_value = True
        self.server = wc.LimitedThreadingHTTPServer(("127.0.0.1", 0), wc.Handler)
        thread = threading.Thread(target=self.server.serve_forever)
        thread.start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(thread.join)
        self.addCleanup(self.server.shutdown)
        self.owner = wc.create_session(self.addr, credential_hash="passkey:owner")
        self.base = "/api/files/v1/"

    def request(self, method, route, body=None, session=None, headers=None, raw=False):
        sid, csrf = session if session is not None else self.owner
        request_headers = {"Host": "files.tail.ts.net", "X-Forwarded-Proto": "https",
                           "X-Forwarded-For": self.addr, "Origin": self.origin,
                           "Cookie": "rdpwc_session=" + sid, "X-CSRF-Token": csrf}
        request_headers.update(headers or {})
        conn = http.client.HTTPConnection(*self.server.server_address, timeout=5)
        try:
            conn.request(method, self.base + route, json.dumps(body) if isinstance(body, dict)
                         else body, request_headers)
            response = conn.getresponse()
            data = response.read()
            return response.status, response.headers, data if raw else json.loads(data)
        finally:
            conn.close()

    def start(self, name="result.txt", size=6, path="", **kwargs):
        return self.request("POST", "uploads", dict(root="transfer", path=path, name=name,
                                                    size=size), **kwargs)

    def put(self, upload, offset, data, **kwargs):
        headers = {"X-RDP-Offset": str(offset)} | kwargs.pop("headers", {})
        return self.request("PUT", "uploads/" + upload, data, headers=headers, **kwargs)

    def test_feature_gate_and_scopes(self):
        self.state["mobile_files_enabled"] = False
        self.assertEqual(self.request("GET", "roots")[0], 404)
        self.state["mobile_files_enabled"] = True
        self.state["mobile_test_runner"] = True
        self.assertEqual(self.request("GET", "roots")[0], 404)
        del self.state["mobile_test_runner"]
        self.assertEqual(self.request("GET", "roots", headers={"Cookie": ""})[0], 401)
        operator = self.wc.create_session(self.addr, "operator:test", "passkey:operator")
        self.assertEqual(self.request("GET", "roots", session=operator)[0], 403)
        monitor = self.wc.create_session(self.addr, credential_hash="passkey:owner", mobile=True)
        self.assertEqual(self.request("GET", "roots", session=monitor)[0], 403)
        self.state["mobile_files_monitoring_read"] = True
        status, _, info = self.request("GET", "roots", session=monitor)
        self.assertEqual(status, 200)
        self.assertFalse(info["roots"][0]["can_upload"])
        self.assertLessEqual(info["chunk_bytes"], 1048576)
        self.assertEqual(self.start(session=monitor)[0], 403)
        upload = self.start()[2]["id"]
        self.assertEqual(self.request("GET", "uploads/" + upload, session=monitor)[0], 403)
        self.assertEqual(self.put(upload, 0, b"abcdef", session=monitor)[0], 403)
        admin = self.wc.create_session(self.addr, credential_hash="passkey:owner", mobile=True,
                                  mobile_scope="administration")
        self.assertTrue(self.request("GET", "roots", session=admin)[2]["roots"][0]["can_upload"])
        self.assertEqual(self.start(headers={"Origin": "https://other.invalid"})[0], 404)
        self.assertEqual(self.start(headers={"X-CSRF-Token": ""})[0], 403)
        self.store.active.return_value = False
        self.assertEqual(self.request("GET", "roots", session=admin)[0], 401)

    def test_verified_owner_passkey_and_revocation(self):
        from passkey_auth import Passkeys
        from test_passkey_auth import Authenticator

        store = Passkeys(Path(self.temp) / "keys.db", self.origin)
        self.passkeys.return_value = store
        authenticator = Authenticator(self.origin)
        options, nonce = store.begin("register", self.addr)
        result = store.complete("register", nonce, self.addr, authenticator.response(options, True))
        fingerprint = store.approve(result["pending_id"])
        options, nonce = store.begin("login", self.addr)
        result = store.complete("login", nonce, self.addr, authenticator.response(options))
        owner = self.wc.create_session(self.addr, **result)
        self.assertEqual(self.request("GET", "roots", session=owner)[0], 200)
        upload = self.start(session=owner)[2]["id"]
        store.revoke(fingerprint)
        self.assertEqual(self.put(upload, 0, b"abcdef", session=owner)[0], 401)
        self.assertFalse((self.root / "result.txt").exists())

    def test_confined_paths_listing_and_missing_root(self):
        (self.root / "sub").mkdir()
        (self.root / "sub" / "own.txt").write_bytes(b"inside")
        other = Path(self.temp) / "elsewhere.txt"
        other.write_bytes(b"outside")
        os.link(other, self.root / "linked.txt")
        junction = self.root / "external"
        subprocess.run(["cmd.exe", "/c", "mklink", "/J", str(junction), str(self.root.parent)],
                       check=True, capture_output=True)
        from mobile_files import FilesError, MobileFiles
        with self.assertRaises(FilesError) as rejected:
            MobileFiles(junction).roots(True)
        self.assertEqual(rejected.exception.status, 404)
        status, _, listing = self.request("GET", "list?root=transfer&path=")
        self.assertEqual(status, 200)
        self.assertEqual(listing["entries"],
                         [dict(name="sub", path="sub", kind="folder", size=None, etag=None)])
        for path in ("../elsewhere.txt", "sub/../linked.txt", "external/elsewhere.txt",
                     "linked.txt", "sub/own.txt:stream", "sub/own.txt.", "CON.txt", "sub\\own.txt"):
            route = "download?" + urlencode(dict(root="transfer", path=path))
            self.assertIn(self.request("GET", route)[0], (400, 404))
        self.assertEqual(self.request("GET", "list?root=other&path=")[0], 404)
        self.root.rename(self.root.with_name("moved"))
        self.assertEqual(self.request("GET", "roots")[0], 404)

    def test_filename_search_is_bounded_and_ranks_exact_names(self):
        (self.root / "docs").mkdir()
        (self.root / "docs" / "Quarterly Report.pdf").write_bytes(b"report")
        (self.root / "report.txt").write_bytes(b"report")
        (self.root / "unrelated.exe").write_bytes(b"binary")
        result = self.files.search("report")
        self.assertEqual(result["total"], 2)
        self.assertEqual([row["path"] for row in result["items"]],
                         ["report.txt", "docs/Quarterly Report.pdf"])
        self.assertFalse(result["items"][0]["folder"])
        self.assertEqual(self.files.search("REPORT", limit=1)["truncated"], True)
        self.assertEqual(self.files.search("r")["total"], 0)
        truncated = self.files.search("report", max_entries=2)
        self.assertTrue(truncated["truncated"])

    def test_list_cursor_and_encoded_file_names(self):
        names = [f"file-{index:03}.txt" for index in range(101)] + ["plus + name.txt"]
        for name in names:
            (self.root / name).write_bytes(b"file")
        route = "list?root=transfer&path="
        first = self.request("GET", route)[2]
        second = self.request("GET", route + "&" + urlencode({"cursor": first["next_cursor"]}))[2]
        self.assertEqual([row["name"] for row in first["entries"] + second["entries"]], names)
        self.assertIsNone(second["next_cursor"])
        self.assertEqual(self.request("GET", "download?" +
                                      urlencode({"root": "transfer", "path": names[-1]}), raw=True)[2],
                         b"file")

    def test_upload_to_existing_subfolder_and_directory_replacement(self):
        folder = self.root / "sub"
        folder.mkdir()
        upload = self.start(path="sub")[2]["id"]
        folder.rename(self.root / "original")
        folder.mkdir()
        self.assertEqual(self.put(upload, 0, b"abcdef")[0], 409)
        self.assertFalse((folder / "result.txt").exists())
        upload = self.start(path="sub")[2]["id"]
        self.assertEqual(self.put(upload, 0, b"abcdef")[0], 200)
        self.assertEqual((folder / "result.txt").read_bytes(), b"abcdef")

    def test_download_ranges_and_strong_validator(self):
        (self.root / "test.bin").write_bytes(b"abcdef")
        route = "download?root=transfer&path=test.bin"
        status, headers, data = self.request("GET", route, raw=True)
        self.assertEqual((status, data, headers["Content-Length"]), (200, b"abcdef", "6"))
        tag = headers["ETag"]
        self.assertRegex(tag, '^"[^"]+"$')
        status, headers, data = self.request("GET", route,
                                             headers={"Range": "bytes=2-", "If-Match": tag}, raw=True)
        self.assertEqual((status, data), (206, b"cdef"))
        self.assertEqual(headers["Content-Range"], "bytes 2-5/6")
        self.assertEqual(headers["Content-Length"], "4")
        self.assertEqual(self.request("GET", route, headers={"Range": "bytes=6-"})[1]
                         ["Content-Range"], "bytes */6")
        self.assertEqual(self.request("GET", route, headers={"If-Match": "W/" + tag})[0], 412)
        (self.root / "test.bin").write_bytes(b"fedcba")
        self.assertEqual(self.request("GET", route, headers={"If-Match": tag})[0], 412)

    def test_download_rejects_files_over_the_advertised_limit(self):
        (self.root / "large.bin").write_bytes(b"abcdef")
        with mock.patch.object(self.wc.mobile_files, "MAX_BYTES", 5):
            self.assertEqual(self.request("GET", "download?root=transfer&path=large.bin")[0], 413)

    def test_upload_resume_and_session_isolation(self):
        status, _, created = self.start()
        self.assertEqual(status, 201)
        upload = created["id"]
        self.assertEqual(created, {"id": upload, "offset": 0, "complete": False})
        self.assertEqual(self.put(upload, 0, b"abc")[2], {"offset": 3, "complete": False})
        self.assertFalse((self.root / "result.txt").exists())
        self.assertEqual(self.put(upload, 0, b"abc")[0], 409)
        self.assertEqual(self.put(upload, 3, b"def", headers={"Transfer-Encoding": "chunked"})[0], 400)
        self.assertEqual(self.put(upload, 3, b"def", headers={"X-RDP-Offset": "+3"})[0], 400)
        self.assertEqual(self.put(upload, 3, b"defg")[0], 409)
        other = self.wc.create_session(self.addr, credential_hash="passkey:owner")
        self.assertEqual(self.request("GET", "uploads/" + upload, session=other)[0], 404)
        self.assertEqual(self.put(upload, 3, b"def", session=other)[0], 404)
        self.assertEqual(self.request("GET", "uploads/" + upload)[2]["offset"], 3)
        self.assertEqual(self.put(upload, 3, b"def")[2], {"offset": 6, "complete": True})
        self.assertEqual((self.root / "result.txt").read_bytes(), b"abcdef")
        self.assertEqual(self.request("GET", "uploads/" + upload)[2],
                         {"offset": 6, "complete": True})

    def test_no_overwrites_empty_files_and_expiry(self):
        first = self.start(size=1)[2]["id"]
        second = self.start(size=1)[2]["id"]
        results = []
        contenders = [threading.Thread(target=lambda upload=upload:
                      results.append(self.put(upload, 0, b"x")[0]))
                      for upload in (first, second)]
        for thread in contenders:
            thread.start()
        for thread in contenders:
            thread.join()
        self.assertCountEqual(results, [200, 409])
        self.assertEqual(self.start()[0], 409)
        self.assertEqual(self.start(name="empty.txt", size=0)[2]["complete"], True)
        stale = self.start(name="abandoned.txt")[2]["id"]
        self.assertEqual(self.put(stale, 0, b"abc")[0], 200)
        self.now += 3600
        self.files.expire()
        self.assertEqual(self.request("GET", "uploads/" + stale)[0], 404)
        self.assertCountEqual([path.name for path in self.root.iterdir()],
                              ["result.txt", "empty.txt"])

    def test_monitoring_read_session_browses_and_downloads_without_write(self):
        (self.root / "notes.txt").write_bytes(b"abcdef")
        self.state["mobile_files_monitoring_read"] = True
        monitor = self.wc.create_session(self.addr, credential_hash="passkey:owner", mobile=True)
        status, _, listing = self.request("GET", "list?root=transfer&path=", session=monitor)
        self.assertEqual((status, [row["name"] for row in listing["entries"]]), (200, ["notes.txt"]))
        route = "download?" + urlencode(dict(root="transfer", path="notes.txt"))
        status, headers, data = self.request("GET", route, session=monitor, raw=True)
        self.assertEqual((status, data), (200, b"abcdef"))
        status, headers, data = self.request("GET", route, session=monitor,
                                             headers={"Range": "bytes=4-", "If-Match": headers["ETag"]}, raw=True)
        self.assertEqual((status, data, headers["Content-Range"]), (206, b"ef", "bytes 4-5/6"))
        self.assertEqual(self.request("POST", "uploads", dict(root="transfer", path="", name="new.txt", size=1),
                                      session=monitor)[0], 403)
        self.assertEqual(self.request("GET", "uploads/" + "u" * 32, session=monitor)[0], 403)

    def test_configured_permission_and_unavailable_states_stay_distinct(self):
        monitor = self.wc.create_session(self.addr, credential_hash="passkey:owner", mobile=True)
        status, _, body = self.request("GET", "roots", session=monitor)
        self.assertEqual((status, body["error"]), (403, "File transfer is not available for this session."))
        self.state["mobile_files_enabled"] = False
        status, _, body = self.request("GET", "roots", session=monitor)
        self.assertEqual((status, body["error"]), (404, "File transfer is unavailable."))
        self.state["mobile_files_enabled"] = True
        self.state["mobile_files_monitoring_read"] = True
        self.assertEqual(self.request("GET", "roots", session=monitor)[0], 200)
        status, _, body = self.request("POST", "uploads", dict(root="transfer", path="", name="x.txt", size=1),
                                       session=monitor)
        self.assertEqual((status, body["error"]), (403, "Owner administration required for uploads."))
        admin = self.wc.create_session(self.addr, credential_hash="passkey:owner", mobile=True,
                                       mobile_scope="administration")
        self.assertTrue(self.request("GET", "roots", session=admin)[2]["roots"][0]["can_upload"])
        self.assertFalse(self.request("GET", "roots", session=monitor)[2]["roots"][0]["can_upload"])

    def upload_in_chunks(self, name, payload, upload=None):
        """Send a payload the way the phone does: fixed 1 MiB chunks, offset after every receipt."""
        upload = upload or self.start(name=name, size=len(payload))[2]["id"]
        for offset in range(0, len(payload), self.wc.mobile_files.CHUNK_BYTES):
            piece = payload[offset:offset + self.wc.mobile_files.CHUNK_BYTES]
            receipt = {"offset": offset + len(piece), "complete": offset + len(piece) == len(payload)}
            self.assertEqual(self.put(upload, offset, piece)[2], receipt)
        return upload

    def test_multi_chunk_upload_reports_every_offset_and_commits_once(self):
        payload = bytes(index % 251 for index in range(2 * self.wc.mobile_files.CHUNK_BYTES + 7))
        status, _, created = self.start(name="multi.bin", size=len(payload))
        self.assertEqual((status, created["offset"], created["complete"]), (201, 0, False))
        upload = self.upload_in_chunks("multi.bin", payload, created["id"])
        self.assertEqual(self.request("GET", "uploads/" + upload)[2],
                         {"offset": len(payload), "complete": True})
        self.assertEqual((self.root / "multi.bin").read_bytes(), payload)
        self.assertEqual([row for row in self.request("GET", "list?root=transfer&path=")[2]["entries"]
                          if row["name"] == "multi.bin"],
                         [dict(name="multi.bin", path="multi.bin", kind="file", size=len(payload), etag=None)])
        self.assertEqual(sorted(path.name for path in self.root.iterdir()), ["multi.bin"])

    def test_download_resumes_at_a_chunk_boundary_with_a_stable_validator(self):
        chunk = self.wc.mobile_files.CHUNK_BYTES
        payload = bytes((index * 7 + 11) % 256 for index in range(chunk + 5))
        self.upload_in_chunks("resume.bin", payload)
        route = "download?" + urlencode({"root": "transfer", "path": "resume.bin"})
        status, headers, data = self.request("GET", route, raw=True)
        self.assertEqual((status, data, headers["Content-Length"]), (200, payload, str(len(payload))))
        tag = headers["ETag"]
        self.assertEqual(self.request("GET", route, raw=True)[1]["ETag"], tag)
        status, headers, data = self.request("GET", route, headers={"Range": "bytes=%d-" % chunk,
                                                                   "If-Match": tag}, raw=True)
        self.assertEqual((status, data), (206, payload[chunk:]))
        self.assertEqual(headers["Content-Range"], "bytes %d-%d/%d" % (chunk, len(payload) - 1, len(payload)))
        self.assertEqual(self.request("GET", route, headers={"Range": "bytes=3-", "If-Match": tag}, raw=True)[2],
                         payload[3:])
        (self.root / "resume.bin").write_bytes(b"changed")
        self.assertEqual(self.request("GET", route, headers={"Range": "bytes=1-", "If-Match": tag})[0], 412)

    def test_upload_chunk_size_and_declared_size_are_bounded_on_the_wire(self):
        # A body over the advertised chunk is refused before it is read, so keep the rejected body
        # tiny: an in-flight megabyte would be reset rather than answered.
        with mock.patch.object(self.wc.mobile_files, "CHUNK_BYTES", 8):
            upload = self.start(name="chunk.bin", size=16)[2]["id"]
            self.assertEqual(self.put(upload, 0, b"a" * 8)[2], {"offset": 8, "complete": False})
            status, _, body = self.put(upload, 8, b"a" * 9)
            self.assertEqual((status, body["error"]), (413, "Request body is too large."))
            self.assertEqual(self.put(upload, 8, b"a" * 8)[2], {"offset": 16, "complete": True})
        self.assertEqual((self.root / "chunk.bin").read_bytes(), b"a" * 16)
        upload = self.start(name="short.bin", size=3)[2]["id"]
        self.assertEqual(self.put(upload, 0, b"abcd")[0], 409)
        self.assertEqual(self.put(upload, 0, b"abc")[2], {"offset": 3, "complete": True})
        self.assertEqual((self.root / "short.bin").read_bytes(), b"abc")

    def test_expired_upload_record_disappears_and_the_name_can_be_uploaded_again(self):
        stale = self.start(name="retry.bin", size=4)[2]["id"]
        self.assertEqual(self.put(stale, 0, b"ab")[2], {"offset": 2, "complete": False})
        self.now += 3600
        self.files.expire()
        self.assertEqual(self.request("GET", "uploads/" + stale)[0], 404)
        self.assertEqual(self.put(stale, 2, b"cd")[0], 404)
        self.assertEqual(sorted(path.name for path in self.root.iterdir()), [])
        status, _, created = self.start(name="retry.bin", size=2)
        self.assertEqual(status, 201)
        self.assertEqual(self.put(created["id"], 0, b"cd")[2], {"offset": 2, "complete": True})
        self.assertEqual((self.root / "retry.bin").read_bytes(), b"cd")

    def test_listing_hides_staging_names_and_round_trips_unicode_names(self):
        name = "\u0645\u0647\u0645-\u00e9\u00e0\U0001F680.txt"
        staging = self.wc.mobile_files.PART_PREFIX + "A" * 24
        (self.root / name).write_bytes(b"data")
        (self.root / staging).write_bytes(b"partial")
        listing = self.request("GET", "list?root=transfer&path=")[2]
        self.assertEqual([row["name"] for row in listing["entries"]], [name])
        route = "download?" + urlencode({"root": "transfer", "path": name})
        self.assertEqual(self.request("GET", route, raw=True)[2], b"data")
        self.assertEqual(self.request("GET", "download?" + urlencode({"root": "transfer", "path": staging}))[0], 400)
        upload = self.start(name=name + "x", size=4)[2]["id"]
        self.assertEqual(self.put(upload, 0, b"data")[2], {"offset": 4, "complete": True})
        self.assertEqual((self.root / (name + "x")).read_bytes(), b"data")

    def test_upload_accepts_a_whole_chunk_and_commits_the_tail(self):
        from mobile_files import CHUNK_BYTES
        size = CHUNK_BYTES + 3
        upload = self.start(name="big.bin", size=size)[2]["id"]
        chunk = b"a" * CHUNK_BYTES
        self.assertEqual(self.put(upload, 0, chunk)[2], {"offset": CHUNK_BYTES, "complete": False})
        self.assertFalse((self.root / "big.bin").exists())
        self.assertEqual(self.put(upload, CHUNK_BYTES, b"b" * 3)[2], {"offset": size, "complete": True})
        self.assertEqual((self.root / "big.bin").stat().st_size, size)
        self.assertEqual(self.request("GET", "uploads/" + upload)[2], {"offset": size, "complete": True})


if __name__ == "__main__":
    unittest.main()
