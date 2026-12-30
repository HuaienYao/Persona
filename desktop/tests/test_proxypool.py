import base64
import io
import json
import sys
import tempfile
import unittest
import urllib.error
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import app  # noqa: E402
import cloudsync  # noqa: E402
import proxypool  # noqa: E402
import syncformat  # noqa: E402

JP = "vless://123e4567-e89b-12d3-a456-426614174000@jp.example:443?security=tls#%F0%9F%87%AF%F0%9F%87%B5%20%E4%B8%9C%E4%BA%AC-01"
US = "trojan://secret@us.example:443#US Los Angeles"
SS = "ss://YWVzLTI1Ni1nY206cGFzcw@hk.example:8388#香港-01"


class NameProtocolRegionTest(unittest.TestCase):
    def test_name_from_fragment(self):
        self.assertEqual(proxypool.name_from_link(JP), "🇯🇵 东京-01")
        self.assertEqual(proxypool.name_from_link(SS), "香港-01")
        self.assertEqual(
            proxypool.name_from_link("socks5://1.2.3.4:1080"), "1.2.3.4:1080")

    def test_vmess_ps_name(self):
        payload = base64.b64encode(json.dumps({
            "v": "2", "ps": "新加坡 VMess", "add": "sg.example",
            "port": "443", "id": "123e4567-e89b-12d3-a456-426614174000",
            "aid": "0", "net": "tcp"}).encode()).decode()
        self.assertEqual(proxypool.name_from_link(f"vmess://{payload}"),
                         "新加坡 VMess")

    def test_protocol(self):
        self.assertEqual(proxypool.protocol_of(JP), "vless")
        self.assertEqual(proxypool.protocol_of("hy2://x@h:443"), "hysteria2")
        self.assertEqual(proxypool.protocol_of('{"type":"vless"}'),
                         "singbox-json")

    def test_guess_region(self):
        self.assertEqual(proxypool.guess_region("🇯🇵 东京-01"), "JP")
        self.assertEqual(proxypool.guess_region("香港-01"), "HK")
        self.assertEqual(proxypool.guess_region("US Los Angeles"), "US")
        self.assertEqual(proxypool.guess_region("[SG] node"), "SG")
        # plus/aus 里含 us 不应误判
        self.assertEqual(proxypool.guess_region("plus-node"), "")
        self.assertEqual(proxypool.guess_region("普通节点"), "")


class SubscriptionParseTest(unittest.TestCase):
    def test_plain_multiline(self):
        text = f"{JP}\n{US}\n\nnot a link\n{SS}\n"
        self.assertEqual(proxypool.parse_subscription_text(text),
                         [JP, US, SS])

    def test_base64_subscription(self):
        plain = f"{JP}\n{US}\n"
        encoded = base64.b64encode(plain.encode()).decode()
        self.assertEqual(proxypool.parse_subscription_text(encoded),
                         [JP, US])

    def test_base64_urlsafe_no_padding_wrapped(self):
        plain = f"{JP}\n{SS}\n"
        encoded = base64.urlsafe_b64encode(plain.encode()).decode()
        encoded = encoded.rstrip("=")
        wrapped = "\n".join(encoded[i:i + 40]
                            for i in range(0, len(encoded), 40))
        self.assertEqual(proxypool.parse_subscription_text(wrapped),
                         [JP, SS])

    def test_invalid_subscription_errors(self):
        with self.assertRaises(ValueError):
            proxypool.parse_subscription_text("")
        with self.assertRaises(ValueError):
            proxypool.parse_subscription_text("hello world, no links")

    def test_fetch_subscription_injected(self):
        body = base64.b64encode(f"{JP}\n".encode())

        class Resp(io.BytesIO):
            def __enter__(self):
                return self

            def __exit__(self, *a):
                self.close()

        links = proxypool.fetch_subscription(
            "https://sub.example/token",
            opener=lambda req, timeout: Resp(body))
        self.assertEqual(links, [JP])

        def fail(req, timeout):
            raise urllib.error.HTTPError(req.full_url, 403, "x", None, None)
        with self.assertRaises(ValueError) as ctx:
            proxypool.fetch_subscription("https://sub.example/token",
                                         opener=fail)
        self.assertIn("HTTP 403", str(ctx.exception))
        with self.assertRaises(ValueError):
            proxypool.fetch_subscription("ftp://sub.example/x")


class PoolOpsTest(unittest.TestCase):
    def test_add_dedupe_by_link(self):
        nodes, added, skipped = proxypool.add_nodes(
            [], [proxypool.make_node(JP), proxypool.make_node(JP),
                 proxypool.make_node(US)])
        self.assertEqual((added, skipped, len(nodes)), (2, 1, 2))

    def test_refresh_preserves_custom_name_and_removes_gone(self):
        sub = proxypool.make_subscription("机场", "https://sub.example/t")
        nodes, _ = proxypool.refresh_subscription_nodes(
            [], sub["id"], [JP, US], now=1000)
        jp_node = next(n for n in nodes if n["link"] == JP)
        nodes = proxypool.rename_node(nodes, jp_node["id"],
                                      name="我的东京", note="主力", now=2000)
        nodes, stats = proxypool.refresh_subscription_nodes(
            nodes, sub["id"], [JP, SS], now=3000)
        self.assertEqual(stats, {"added": 1, "removed": 1, "kept": 1})
        kept = next(n for n in nodes if n["link"] == JP)
        self.assertEqual(kept["id"], jp_node["id"])
        self.assertEqual(kept["name"], "我的东京")
        self.assertEqual(kept["note"], "主力")
        self.assertFalse(any(n["link"] == US for n in nodes))

    def test_filter_search_source_protocol(self):
        sub = proxypool.make_subscription("机场", "https://sub.example/t")
        nodes = [proxypool.make_node(JP, source=sub["id"]),
                 proxypool.make_node(US),
                 proxypool.make_node(SS, note="备用")]
        self.assertEqual(len(proxypool.filter_nodes(nodes, query="东京")), 1)
        self.assertEqual(len(proxypool.filter_nodes(nodes, query="备用")), 1)
        self.assertEqual(len(proxypool.filter_nodes(
            nodes, source_filter="manual")), 2)
        self.assertEqual(len(proxypool.filter_nodes(
            nodes, source_filter=sub["id"])), 1)
        self.assertEqual(len(proxypool.filter_nodes(
            nodes, protocol_filter="ss")), 1)

    def test_choice_labels_disambiguate_duplicates(self):
        nodes = [proxypool.make_node(JP, name="节点"),
                 proxypool.make_node(US, name="节点"),
                 proxypool.make_node(SS, name="香港")]
        labels = [label for label, _n in proxypool.pool_choice_labels(nodes)]
        self.assertEqual(len(set(labels)), 3)
        self.assertIn("香港", labels)

    def test_account_snapshot_survives_node_removal(self):
        node = proxypool.make_node(JP)
        snapshot = proxypool.account_proxy_text(node)
        # 订阅刷新把节点删掉后，账号表单里存的快照仍可解析保存
        nodes, _stats = proxypool.refresh_subscription_nodes(
            [dict(node, source="sub1")], "sub1", [US])
        self.assertFalse(any(n["link"] == JP for n in nodes))
        proxy, proxy_node = app.parse_proxy_or_node(snapshot)
        self.assertIsNone(proxy)
        self.assertEqual(proxy_node, JP)


class MergeSyncTest(unittest.TestCase):
    def _pool(self, updated=1000, name="东京"):
        node = proxypool.make_node(JP, name=name, now=updated)
        node["id"] = "node-1"
        sub = proxypool.make_subscription("机场", "https://sub.example/t",
                                          now=updated)
        sub["id"] = "sub-1"
        return {"nodes": [node], "subscriptions": [sub]}

    def test_merge_by_id_newer_wins(self):
        local = self._pool(updated=1000, name="旧名")
        incoming = self._pool(updated=2000, name="新名")
        extra = proxypool.make_node(US, now=500)
        incoming["nodes"].append(extra)
        merged, stats = proxypool.merge_pool(local, incoming)
        self.assertEqual(len(merged["nodes"]), 2)
        self.assertEqual(
            next(n for n in merged["nodes"] if n["id"] == "node-1")["name"],
            "新名")
        self.assertEqual(stats["nodes"]["updated"], 1)
        self.assertEqual(stats["nodes"]["added"], 1)
        # 旧的 incoming 不覆盖新的 local
        merged2, stats2 = proxypool.merge_pool(incoming, local)
        self.assertEqual(
            next(n for n in merged2["nodes"] if n["id"] == "node-1")["name"],
            "新名")
        self.assertEqual(stats2["nodes"]["kept"], 1)

    def test_normalize_old_and_garbage(self):
        self.assertEqual(proxypool.normalize_pool(None),
                         {"nodes": [], "subscriptions": []})
        self.assertEqual(proxypool.normalize_pool({"nodes": [{"link": ""}]}),
                         {"nodes": [], "subscriptions": []})

    def test_sync_export_roundtrip_and_old_compat(self):
        pool = self._pool()
        text = syncformat.build_export([], groups=[], proxy_pool=pool)
        root = json.loads(text)
        self.assertEqual(set(root["proxyPool"]["nodes"][0]),
                         set(proxypool.NODE_KEYS))
        self.assertEqual(set(root["proxyPool"]["subscriptions"][0]),
                         set(proxypool.SUB_KEYS))
        parsed = syncformat.parse_proxy_pool(text)
        self.assertEqual(parsed["nodes"][0]["link"], JP)
        # 旧版文件无 proxyPool 键：不报错、空池
        old_text = syncformat.build_export([], groups=[])
        self.assertNotIn("proxyPool", json.loads(old_text))
        self.assertEqual(syncformat.parse_proxy_pool(old_text),
                         {"nodes": [], "subscriptions": []})
        merged, _stats = syncformat.merge_proxy_pool(
            pool, syncformat.parse_proxy_pool(old_text))
        self.assertEqual(len(merged["nodes"]), 1)

    def test_cloud_merge_payload_with_pool(self):
        pool = self._pool(updated=2000, name="云端名")
        plain = syncformat.build_export([], groups=[], proxy_pool=pool)
        local_pool = self._pool(updated=1000, name="本机名")
        merged, groups, merged_pool, stats = \
            cloudsync.merge_cloud_payload([], [], plain,
                                          proxy_pool=local_pool)
        self.assertEqual(merged_pool["nodes"][0]["name"], "云端名")
        self.assertEqual(stats["proxy_pool"]["nodes"]["updated"], 1)
        # 不传 proxy_pool 时旧签名不变（3 元组）
        result = cloudsync.merge_cloud_payload([], [], plain)
        self.assertEqual(len(result), 3)

    def test_store_persistence(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = app.Store(tmp)
            self.assertEqual(store.proxy_pool,
                             {"nodes": [], "subscriptions": []})
            store.proxy_pool["nodes"].append(proxypool.make_node(JP))
            store.save_proxy_pool()
            store2 = app.Store(tmp)
            self.assertEqual(len(store2.proxy_pool["nodes"]), 1)
            self.assertEqual(store2.proxy_pool["nodes"][0]["link"], JP)


if __name__ == "__main__":
    unittest.main()
