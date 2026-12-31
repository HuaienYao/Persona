import hashlib
import json
import os
import sys
import tempfile
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import app  # noqa: E402
import cloudsync  # noqa: E402
import syncformat  # noqa: E402


class MockWorker:
    """按统一协议实现的内存版 Worker：只存密文 blob + token 哈希。"""

    def __init__(self):
        self.records = {}  # sync_id -> {token_hash, blob, updatedAt, device}
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def _send(self, code, obj=None):
                body = json.dumps(obj).encode() if obj is not None else b""
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def _token_hash(self):
                auth = self.headers.get("Authorization", "")
                token = auth.removeprefix("Bearer ")
                return hashlib.sha256(token.encode()).hexdigest()

            def do_GET(self):
                if self.path == "/":
                    return self._send(200, {"ok": True})
                sync_id = self.path.removeprefix(
                    "/v1/sync/").split("?")[0]
                rec = outer.records.get(sync_id)
                if rec is None:
                    return self._send(404, {"error": "not found"})
                if self._token_hash() != rec["token_hash"]:
                    return self._send(401, {"error": "unauthorized"})
                if "meta=1" in self.path:
                    return self._send(200, {
                        "exists": True,
                        "updatedAt": rec["updatedAt"],
                        "device": rec["device"]})
                return self._send(200, {"blob": rec["blob"],
                                        "updatedAt": rec["updatedAt"],
                                        "device": rec["device"]})

            def do_PUT(self):
                sync_id = self.path.removeprefix("/v1/sync/")
                length = int(self.headers.get("Content-Length") or 0)
                body = json.loads(self.rfile.read(length) or b"{}")
                rec = outer.records.get(sync_id)
                if rec is not None and self._token_hash() != rec["token_hash"]:
                    return self._send(401, {"error": "unauthorized"})
                outer.records[sync_id] = {
                    "token_hash": self._token_hash(),
                    "blob": body["blob"], "updatedAt": body["updatedAt"],
                    "device": body["device"]}
                return self._send(200, {"ok": True})

            def do_DELETE(self):
                sync_id = self.path.removeprefix("/v1/sync/")
                rec = outer.records.get(sync_id)
                if rec is None:
                    return self._send(404, {"error": "not found"})
                if self._token_hash() != rec["token_hash"]:
                    return self._send(401, {"error": "unauthorized"})
                del outer.records[sync_id]
                return self._send(200, {"ok": True})

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://127.0.0.1:{self.server.server_address[1]}"
        self.thread = threading.Thread(target=self.server.serve_forever,
                                       daemon=True)

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, *args):
        self.server.shutdown()
        self.server.server_close()


def make_profile(name, uuid_, updated_at=100):
    return {"id": uuid_[:12], "uuid": uuid_, "name": name, "notes": "",
            "created_at_ms": 1, "updated_at": updated_at, "proxy": None,
            "proxy_node": "", "start_url": "", "bookmarks": [],
            "visited_domains": [],
            "fingerprint": app.make_fingerprint(seed="a" * 16)}


class TokenAndIdTest(unittest.TestCase):
    def test_token_derivation(self):
        expected = hashlib.sha256(
            "persona-sync-token:my-sync-id:secret-pw".encode()).hexdigest()
        self.assertEqual(cloudsync.derive_token("my-sync-id", "secret-pw"),
                         expected)
        self.assertEqual(expected, expected.lower())
        self.assertNotEqual(cloudsync.derive_token("my-sync-id", "other"),
                            expected)
        self.assertNotEqual(cloudsync.derive_token("other-id", "secret-pw"),
                            expected)

    def test_sync_id_validation(self):
        for good in ("abcd1234", "A" * 64, "a_b-c9xYz", "12345678"):
            self.assertTrue(cloudsync.is_valid_sync_id(good), good)
        for bad in ("", "short12", "A" * 65, "has space1", "中文同步id123",
                    "a/b/c/d/e/f", "dot.name1", None):
            self.assertFalse(cloudsync.is_valid_sync_id(bad), bad)

    def test_generate_sync_id(self):
        ids = {cloudsync.generate_sync_id() for _ in range(50)}
        self.assertEqual(len(ids), 50)
        for sync_id in ids:
            self.assertTrue(cloudsync.is_valid_sync_id(sync_id))


class WorkerUrlTest(unittest.TestCase):
    def test_https_ok_and_trailing_slash(self):
        url, warning = cloudsync.normalize_worker_url(
            "https://sync.example.workers.dev/")
        self.assertEqual(url, "https://sync.example.workers.dev")
        self.assertIsNone(warning)

    def test_http_remote_rejected_localhost_warned(self):
        with self.assertRaises(cloudsync.CloudSyncError):
            cloudsync.normalize_worker_url("http://sync.example.com")
        url, warning = cloudsync.normalize_worker_url("http://127.0.0.1:8787")
        self.assertEqual(url, "http://127.0.0.1:8787")
        self.assertIn("http", warning)

    def test_bad_urls(self):
        for bad in ("", "sync.example.com", "ftp://x.example.com",
                    "https://user:pw@x.example.com",
                    "https://x.example.com/?a=1"):
            with self.assertRaises(cloudsync.CloudSyncError, msg=bad):
                cloudsync.normalize_worker_url(bad)


class ConfigTest(unittest.TestCase):
    def test_password_encrypted_roundtrip(self):
        with tempfile.TemporaryDirectory() as tmp:
            cfg = cloudsync.default_config()
            cfg.update({"worker_url": "https://x.workers.dev",
                        "sync_id": "my-sync-id", "auto": True,
                        "password": "top-secret-pw"})
            cloudsync.save_config(tmp, cfg)
            raw = (Path(tmp) / "cloudsync.json").read_text(encoding="utf-8")
            self.assertNotIn("top-secret-pw", raw)
            loaded = cloudsync.load_config(tmp)
            self.assertEqual(loaded["password"], "top-secret-pw")
            self.assertEqual(loaded["worker_url"], "https://x.workers.dev")
            self.assertTrue(loaded["auto"])
            self.assertTrue(cloudsync.config_ready(loaded))
            if not sys.platform.startswith("win"):
                key_mode = os.stat(Path(tmp) / ".cloudsync.key").st_mode
                self.assertEqual(key_mode & 0o777, 0o600)
            # 清除密码
            cloudsync.save_config(tmp, loaded, password="")
            self.assertEqual(cloudsync.load_config(tmp)["password"], "")

    def test_load_missing_or_broken(self):
        with tempfile.TemporaryDirectory() as tmp:
            cfg = cloudsync.load_config(tmp)
            self.assertEqual(cfg["worker_url"], "")
            self.assertFalse(cloudsync.config_ready(cfg))
            (Path(tmp) / "cloudsync.json").write_text("{broken",
                                                      encoding="utf-8")
            self.assertEqual(cloudsync.load_config(tmp)["sync_id"], "")


class MergeConflictTest(unittest.TestCase):
    def test_newer_wins_older_kept_new_added(self):
        local = [make_profile("甲-旧", "aaaaaaaa-0000-0000-0000-000000000001",
                              updated_at=100),
                 make_profile("乙-本地新", "bbbbbbbb-0000-0000-0000-000000000002",
                              updated_at=500)]
        incoming = [
            syncformat.profile_to_sync_env(make_profile(
                "甲-远端新", "aaaaaaaa-0000-0000-0000-000000000001",
                updated_at=999)),
            syncformat.profile_to_sync_env(make_profile(
                "乙-远端旧", "bbbbbbbb-0000-0000-0000-000000000002",
                updated_at=200)),
            syncformat.profile_to_sync_env(make_profile(
                "丙-新增", "cccccccc-0000-0000-0000-000000000003",
                updated_at=50)),
        ]
        groups = [{"uuid": "g1", "name": "群", "member_uuids": [],
                   "created_at": 1, "updated_at": 10,
                   "messages": [{"id": "m1", "ts": 1, "sender": "我",
                                 "text": "本地"}]}]
        plain = json.dumps({
            "format": "fbrowser-export", "version": 1, "exportedAt": 1,
            "app": "android", "environments": incoming,
            "groups": [{"uuid": "g1", "name": "群", "memberUuids": [],
                        "createdAt": 1, "updatedAt": 20,
                        "messages": [{"id": "m2", "ts": 2, "sender": "我",
                                      "text": "远端"}]}],
        }, ensure_ascii=False)
        merged, merged_groups, stats = cloudsync.merge_cloud_payload(
            local, groups, plain)
        names = {p["uuid"]: p["name"] for p in merged}
        self.assertEqual(names["aaaaaaaa-0000-0000-0000-000000000001"],
                         "甲-远端新")
        self.assertEqual(names["bbbbbbbb-0000-0000-0000-000000000002"],
                         "乙-本地新")
        self.assertEqual(names["cccccccc-0000-0000-0000-000000000003"],
                         "丙-新增")
        # 覆盖保留本地 id（浏览器数据目录不变）
        self.assertEqual(merged[0]["id"], local[0]["id"])
        self.assertEqual((stats["added"], stats["overwritten"],
                          stats["kept"]), (1, 1, 1))
        self.assertEqual([m["id"] for m in merged_groups[0]["messages"]],
                         ["m1", "m2"])


class MockHttpSyncTest(unittest.TestCase):
    def test_push_pull_roundtrip_and_errors(self):
        with MockWorker() as worker:
            sync_id, password = "my-sync-id", "secret-pw"
            # 远端无数据：404 -> status exists False / pull None
            self.assertEqual(cloudsync.health_check(worker.url),
                             {"ok": True})
            remote = cloudsync.remote_status(worker.url, sync_id, password)
            self.assertFalse(remote["exists"])
            self.assertIsNone(cloudsync.pull_and_merge(
                worker.url, sync_id, password, [], []))

            profiles = [make_profile(
                "甲", "aaaaaaaa-0000-0000-0000-000000000001")]
            result = cloudsync.push(worker.url, sync_id, password,
                                    profiles, [])
            self.assertEqual(result["env_count"], 1)
            # 服务端只见密文：blob 解开 base64 后不含明文环境名
            import base64
            blob_text = base64.b64decode(
                worker.records[sync_id]["blob"]).decode()
            self.assertNotIn("甲", blob_text)
            self.assertTrue(syncformat.is_encrypted(blob_text))
            self.assertEqual(worker.records[sync_id]["device"], "desktop")

            remote = cloudsync.remote_status(worker.url, sync_id, password)
            self.assertTrue(remote["exists"])
            self.assertEqual(remote["device"], "desktop")

            got = cloudsync.pull_and_merge(worker.url, sync_id, password,
                                           [], [])
            merged, _, stats, meta = got
            self.assertEqual([p["name"] for p in merged], ["甲"])
            self.assertEqual(stats["added"], 1)

            # 密码错误 -> 401 中文错误
            with self.assertRaises(cloudsync.CloudSyncError) as ctx:
                cloudsync.pull_plain(worker.url, sync_id, "wrong-pw")
            self.assertIn("401", str(ctx.exception))
            with self.assertRaises(cloudsync.CloudSyncError):
                cloudsync.push(worker.url, sync_id, "wrong-pw", profiles, [])

            # 删除后回到 404
            self.assertTrue(cloudsync.delete_remote(
                worker.url, sync_id, password))
            self.assertFalse(cloudsync.remote_status(
                worker.url, sync_id, password)["exists"])
            self.assertFalse(cloudsync.delete_remote(
                worker.url, sync_id, password))

    def test_unreachable_worker_chinese_error(self):
        with self.assertRaises(cloudsync.CloudSyncError) as ctx:
            cloudsync.health_check("https://127.0.0.1:9", timeout=2)
        self.assertIn("Worker", str(ctx.exception))


class CliSyncTest(unittest.TestCase):
    def test_cli_push_pull_status(self):
        with MockWorker() as worker, \
                tempfile.TemporaryDirectory() as tmp1, \
                tempfile.TemporaryDirectory() as tmp2:
            store = app.Store(tmp1)
            store.create("账号1", "jp", "windows")
            rc = app.cli(["--data-dir", tmp1, "sync-push",
                          "--url", worker.url, "--id", "cli-sync-id",
                          "--password", "cli-pw", "--auto"])
            self.assertEqual(rc, 0)
            # 配置已保存（密码加密），第二次不带参数也能查状态
            cfg = cloudsync.load_config(tmp1)
            self.assertEqual(cfg["password"], "cli-pw")
            self.assertTrue(cfg["auto"])
            self.assertEqual(app.cli(["--data-dir", tmp1, "sync-status"]), 0)
            # 另一台电脑拉取
            rc = app.cli(["--data-dir", tmp2, "sync-pull",
                          "--url", worker.url, "--id", "cli-sync-id",
                          "--password", "cli-pw"])
            self.assertEqual(rc, 0)
            self.assertEqual([p["name"] for p in app.Store(tmp2).profiles],
                             ["账号1"])
            # 密码错误返回 1
            rc = app.cli(["--data-dir", tmp2, "sync-pull",
                          "--password", "wrong", "--no-save"])
            self.assertEqual(rc, 1)


class ThrottledPusherTest(unittest.TestCase):
    def test_coalesces_and_flush(self):
        calls = []
        pusher = cloudsync.ThrottledPusher(lambda: calls.append(1),
                                           delay=0.05)
        pusher.schedule()
        pusher.schedule()
        pusher.schedule()
        time.sleep(0.2)
        self.assertEqual(calls, [1])
        pusher.schedule()
        self.assertTrue(pusher.flush())
        self.assertEqual(calls, [1, 1])
        self.assertFalse(pusher.flush())


if __name__ == "__main__":
    unittest.main()
