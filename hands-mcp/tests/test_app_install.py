import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import sys
import tempfile
import threading
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import hands_mcp as hands
from test_hands_mcp import TOKEN


class UploadPhone:
    def __init__(self):
        self.uploads = []
        self.commands = []
        phone = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                length = int(self.headers.get("Content-Length", "0"))
                raw = self.rfile.read(length)
                if self.headers.get("Authorization") != "Bearer " + TOKEN:
                    self._send(401, {"ok": False, "error": {"code": "unauthorized", "message": "No"}})
                    return
                if self.path == "/v1/install/upload":
                    uid = f"00000000-0000-0000-0000-{len(phone.uploads) + 1:012d}"
                    sha = hashlib.sha256(raw).hexdigest()
                    phone.uploads.append({
                        "filename": self.headers.get("X-Hands-Filename"),
                        "sha256": self.headers.get("X-Hands-Sha256"),
                        "lease_id": self.headers.get("X-Hands-Lease-Id"),
                        "controller_id": self.headers.get("X-Hands-Controller-Id"),
                        "content_type": self.headers.get("Content-Type"),
                        "bytes": raw,
                        "actual_sha256": sha,
                        "upload_id": uid,
                    })
                    self._send(200, {
                        "ok": True,
                        "result": {
                            "upload_id": uid,
                            "filename": self.headers.get("X-Hands-Filename"),
                            "bytes": len(raw),
                            "sha256": sha,
                        },
                    })
                    return
                body = json.loads(raw)
                phone.commands.append(body)
                if body["action"] == "device.arm":
                    self._send(200, {"ok": True, "result": {"armed": True, "lease_id": "lease-install-1"}})
                elif body["action"] == "device.apps.install":
                    self._send(200, {
                        "ok": True,
                        "result": {
                            "installed": True,
                            "silent": True,
                            "mode": "shizuku_session",
                            "package": "com.example.uploaded",
                            "split_count": len(body["arguments"].get("upload_ids", [1])),
                        },
                    })
                else:
                    self._send(200, {"ok": True, "result": {"executed": body["action"]}})

            def _send(self, code, payload):
                raw = json.dumps(payload).encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.endpoint = f"http://127.0.0.1:{self.server.server_port}"
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2)


class AppInstallUploadTests(unittest.TestCase):
    def setUp(self):
        self.phone = UploadPhone()
        self.addCleanup(self.phone.close)
        self.client = hands.HandsClient(self.phone.endpoint, TOKEN, heartbeat=False)
        self.addCleanup(self.client.close)
        self.tmpdir = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmpdir.cleanup)

    def arm(self):
        self.client.call("mobile_arm", {})
        self.phone.commands.clear()

    def test_single_local_apk_streams_upload_and_sends_upload_id(self):
        self.arm()
        apk = Path(self.tmpdir.name) / "demo-debug.apk"
        payload = b"PK\x03\x04fake-apk-payload" * 1024
        apk.write_bytes(payload)
        expected_sha = hashlib.sha256(payload).hexdigest()

        result = self.client.call("mobile_app_install", {
            "local_path": str(apk),
            "sha256": expected_sha,
            "grant_permissions": True,
            "allow_test_packages": True,
        })
        self.assertTrue(result["ok"])
        self.assertEqual(len(self.phone.uploads), 1)
        upload = self.phone.uploads[0]
        self.assertEqual(upload["filename"], "demo-debug.apk")
        self.assertEqual(upload["sha256"], expected_sha)
        self.assertEqual(upload["actual_sha256"], expected_sha)
        self.assertEqual(upload["lease_id"], "lease-install-1")
        self.assertEqual(upload["content_type"], "application/octet-stream")

        self.assertEqual(len(self.phone.commands), 1)
        cmd = self.phone.commands[0]
        self.assertEqual(cmd["action"], "device.apps.install")
        self.assertEqual(cmd["arguments"]["upload_id"], upload["upload_id"])
        self.assertNotIn("local_path", cmd["arguments"])
        self.assertTrue(cmd["arguments"]["grant_permissions"])
        self.assertTrue(cmd["arguments"]["allow_test_packages"])

    def test_split_local_paths_uploads_all_files_and_sends_upload_ids(self):
        self.arm()
        base = Path(self.tmpdir.name) / "base.apk"
        split = Path(self.tmpdir.name) / "split_config.arm64_v8a.apk"
        base.write_bytes(b"PK\x03\x04base-bytes")
        split.write_bytes(b"PK\x03\x04split-bytes")

        result = self.client.call("mobile_app_install", {
            "local_paths": [str(base), str(split)],
            "require_silent": True,
        })
        self.assertTrue(result["ok"])
        self.assertEqual(len(self.phone.uploads), 2)
        cmd = self.phone.commands[0]
        self.assertEqual(cmd["arguments"]["upload_ids"], [u["upload_id"] for u in self.phone.uploads])
        self.assertTrue(cmd["arguments"]["require_silent"])

    def test_symlink_and_relative_local_paths_are_rejected(self):
        self.arm()
        real_apk = Path(self.tmpdir.name) / "real.apk"
        real_apk.write_bytes(b"PK\x03\x04real")
        link_apk = Path(self.tmpdir.name) / "link.apk"
        os.symlink(real_apk, link_apk)

        with self.assertRaises(hands.BridgeError) as err1:
            self.client.call("mobile_app_install", {"local_path": str(link_apk)})
        self.assertEqual(err1.exception.code, "not_a_file")

        with self.assertRaises(hands.BridgeError) as err2:
            self.client.call("mobile_app_install", {"local_path": "relative/app.apk"})
        self.assertEqual(err2.exception.code, "invalid_arguments")
        self.assertEqual(len(self.phone.uploads), 0)

    def test_install_history_is_passive_without_lease(self):
        # No arm() call: mobile_app_install_history is passive.
        res = self.client.call("mobile_app_install_history", {"limit": 5})
        self.assertTrue(res["ok"])
        self.assertEqual(self.phone.commands[-1]["action"], "device.apps.install_history")
        self.assertNotIn("lease_id", self.phone.commands[-1])


if __name__ == "__main__":
    unittest.main()
