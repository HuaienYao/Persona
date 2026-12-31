import os, sys, unittest
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import poolhealth as ph
import ipquality

class PoolHealthTest(unittest.TestCase):
    def test_due_and_summary(self):
        now = 1_000_000_000
        nodes = [{"link": "vless://u@a.example.com:443#Tokyo"},
                 {"link": "trojan://p@b.example.com:443#Osaka"}]
        cache = {}
        self.assertEqual(len(ph.due_nodes(nodes, cache, now)), 2)
        cache[ph.key_of(nodes[0]["link"])] = {
            "status": ph.OK, "millis": 120, "at": now - 60000}
        cache[ph.key_of(nodes[1]["link"])] = {
            "status": ph.FAIL, "millis": 6000,
            "at": now - ph.TTL_MS - 1}
        due = ph.due_nodes(nodes, cache, now)
        self.assertEqual([d["link"] for d in due], [nodes[1]["link"]])
        self.assertEqual(len(ph.due_nodes(nodes, cache, now, force=True)), 2)
        cache[ph.key_of(nodes[1]["link"])]["status"] = ph.CHECKING
        self.assertEqual(ph.due_nodes(nodes, cache, now), [])
        self.assertEqual(ph.summary(nodes, cache), [1, 0, 1, 0])

    def test_bound_and_label(self):
        cache = {ph.key_of("vless://u@a.example.com:443#X"):
                 {"status": ph.FAIL, "millis": 1, "at": 1}}
        e = ph.for_account_link("vless://u@a.example.com:443#Other", cache)
        self.assertEqual(e["status"], ph.FAIL)
        self.assertIsNone(ph.for_account_link("", cache))
        self.assertIn("连不上", ph.label(e))
        self.assertIn("88ms", ph.label(
            {"status": ph.OK, "millis": 88, "at": 1}))

    def test_connectivity_proxy_no_direct(self):
        seen = {}
        def fake_latency(proxy, host, timeout):
            seen["proxy"] = proxy; seen["host"] = host
            return 42
        ms = ipquality.check_connectivity(
            "socks5://127.0.0.1:1080", latency_fn=fake_latency)
        self.assertEqual(ms, 42)
        self.assertEqual(seen["host"], "www.gstatic.com")
        # direct text is not probed (never measures local egress)
        self.assertIsNone(ipquality.check_connectivity(
            "", latency_fn=fake_latency))

if __name__ == "__main__":
    unittest.main()
