import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import app  # noqa: E402
import syncformat  # noqa: E402


def make_profile(name="账号甲", uuid_="aaaaaaaa-0000-0000-0000-000000000001",
                 **account):
    profile = {"id": uuid_[:12], "uuid": uuid_, "name": name, "notes": "",
               "created_at_ms": 1, "updated_at": 100, "proxy": None,
               "proxy_node": "", "start_url": "", "bookmarks": [],
               "visited_domains": [],
               "fingerprint": app.make_fingerprint(seed="a" * 16)}
    profile.update(account)
    return profile


class AccountSyncTest(unittest.TestCase):
    def test_account_roundtrip_all_fields(self):
        p = make_profile(
            platform_tag="Gemini", home_url="https://gemini.google.com/",
            pinned=True, last_active_at=1735689600000,
            quota_remaining=30, quota_used=70, quota_total=100,
            quota_unit="%", quota_reset_at=1736294400000,
            quota_note="周额度", quota_updated_at=1735689600000,
            quota_fetch_failed_at=0,
            quota_url="https://example.com/quota",
            quota_selector=".quota", quota_regex=r"(\d+)%",
            quota_threshold=10, quota_api_path="/api/usage", quota_display="hide",
            approval_pending_at=1735689600000, auto_approve="on")
        env = syncformat.profile_to_sync_env(p)
        self.assertEqual(env["account"], {
            "platformTag": "Gemini", "group": "",
            "homeUrl": "https://gemini.google.com/",
            "pinned": True, "lastActiveAt": 1735689600000,
            "quotaRemaining": 30, "quotaUsed": 70, "quotaTotal": 100,
            "quotaUnit": "%", "quotaResetAt": 1736294400000,
            "quotaNote": "周额度", "quotaUpdatedAt": 1735689600000,
            "quotaFetchFailedAt": 0,
            "quotaUrl": "https://example.com/quota",
            "quotaSelector": ".quota", "quotaRegex": r"(\d+)%",
            "quotaThreshold": 10, "quotaApiPath": "/api/usage",
            "quotaDisplay": "hide",
            "approvalPendingAt": 1735689600000,
            "autoApprove": "on"})
        back = syncformat.sync_env_to_profile(env)
        for key in ("platform_tag", "home_url", "pinned", "last_active_at",
                    "quota_remaining", "quota_used", "quota_total",
                    "quota_unit", "quota_reset_at", "quota_note",
                    "quota_updated_at", "quota_fetch_failed_at", "quota_url",
                    "quota_selector",
                    "quota_regex", "quota_threshold", "quota_api_path", "quota_display",
                    "approval_pending_at", "auto_approve"):
            self.assertEqual(back[key], p[key], key)

    def test_old_env_without_account_gets_defaults(self):
        env = syncformat.profile_to_sync_env(make_profile())
        del env["account"]  # 旧版文件
        back = syncformat.sync_env_to_profile(env)
        self.assertEqual(back["platform_tag"], "")  # 不强改成 Muse
        self.assertEqual(back["home_url"], "")
        self.assertFalse(back["pinned"])
        self.assertEqual(back["last_active_at"], 0)
        self.assertEqual(back["quota_remaining"], -1)
        self.assertEqual(back["quota_used"], -1)
        self.assertEqual(back["quota_total"], -1)
        self.assertEqual(back["quota_unit"], "%")
        self.assertEqual(back["quota_threshold"], -1)
        self.assertEqual(back["quota_reset_at"], 0)
        self.assertEqual(back["approval_pending_at"], 0)
        self.assertEqual(back["auto_approve"], "")

    def test_old_profile_without_account_fields_exports_defaults(self):
        env = syncformat.profile_to_sync_env(make_profile())
        self.assertEqual(env["account"]["platformTag"], "")
        self.assertEqual(env["account"]["quotaUnit"], "%")
        self.assertEqual(env["account"]["quotaRemaining"], -1)
        self.assertEqual(env["account"]["quotaUsed"], -1)
        self.assertFalse(env["account"]["pinned"])

    def test_quota_float_preserved(self):
        p = make_profile(quota_remaining=12.5, quota_unit="tokens")
        back = syncformat.sync_env_to_profile(
            syncformat.profile_to_sync_env(p))
        self.assertEqual(back["quota_remaining"], 12.5)
        self.assertEqual(back["quota_unit"], "tokens")


class GroupsSyncTest(unittest.TestCase):
    def _group(self, name="群一", uuid_="gggggggg-0000-0000-0000-000000000001",
               updated=100, messages=None):
        return {"uuid": uuid_, "name": name,
                "member_uuids": ["aaaaaaaa-0000-0000-0000-000000000001"],
                "created_at": 1, "updated_at": updated,
                "messages": messages or []}

    def test_groups_export_parse_roundtrip(self):
        group = self._group(messages=[
            {"id": "m2", "ts": 200, "sender": "我", "text": "第二条"},
            {"id": "m1", "ts": 100, "sender": "我", "text": "第一条"}])
        text = syncformat.build_export([make_profile()], groups=[group])
        envs = syncformat.parse_export(text)  # 原接口不变
        self.assertEqual(len(envs), 1)
        groups = syncformat.parse_groups(text)
        self.assertEqual(len(groups), 1)
        self.assertEqual(groups[0]["memberUuids"],
                         ["aaaaaaaa-0000-0000-0000-000000000001"])
        self.assertEqual(groups[0]["createdAt"], 1)
        self.assertEqual([m["id"] for m in groups[0]["messages"]],
                         ["m1", "m2"])  # 按 ts 排序

    def test_old_file_without_groups(self):
        text = syncformat.build_export([make_profile()])  # 不带 groups
        self.assertNotIn("groups", json.loads(text))
        self.assertEqual(syncformat.parse_groups(text), [])

    def test_merge_groups_add_conflict_dedupe(self):
        local = [self._group(updated=100, messages=[
            {"id": "m1", "ts": 100, "sender": "我", "text": "本地"}])]
        incoming = [
            {"uuid": "gggggggg-0000-0000-0000-000000000001", "name": "群一改名",
             "memberUuids": ["bbbbbbbb-0000-0000-0000-000000000002"],
             "createdAt": 1, "updatedAt": 300,
             "messages": [
                 {"id": "m1", "ts": 100, "sender": "我", "text": "本地"},
                 {"id": "m2", "ts": 50, "sender": "我", "text": "更早的一条"}]},
            {"uuid": "hhhhhhhh-0000-0000-0000-000000000002", "name": "新群",
             "memberUuids": [], "createdAt": 5, "updatedAt": 5},
        ]
        merged, stats = syncformat.merge_groups(local, incoming)
        self.assertEqual(stats, {"added": 1, "updated": 1, "kept": 0,
                                 "messages_added": 1})
        self.assertEqual(len(merged), 2)
        winner = merged[0]
        self.assertEqual(winner["name"], "群一改名")  # updatedAt 较新者胜
        self.assertEqual(winner["member_uuids"],
                         ["bbbbbbbb-0000-0000-0000-000000000002"])
        self.assertEqual([m["id"] for m in winner["messages"]],
                         ["m2", "m1"])  # 去重 + 按 ts 排序
        self.assertEqual(winner["updated_at"], 300)
        # 输入不被修改
        self.assertEqual(local[0]["name"], "群一")
        self.assertEqual(len(local[0]["messages"]), 1)

    def test_merge_groups_local_newer_kept_but_messages_merged(self):
        local = [self._group(updated=500, messages=[
            {"id": "m1", "ts": 100, "sender": "我", "text": "本地"}])]
        incoming = [{"uuid": "gggggggg-0000-0000-0000-000000000001",
                     "name": "旧名字", "memberUuids": [],
                     "createdAt": 1, "updatedAt": 100,
                     "messages": [{"id": "m9", "ts": 900, "sender": "我",
                                   "text": "手机发的"}]}]
        merged, stats = syncformat.merge_groups(local, incoming)
        self.assertEqual(stats["kept"], 1)
        self.assertEqual(stats["messages_added"], 1)
        self.assertEqual(merged[0]["name"], "群一")
        self.assertEqual([m["id"] for m in merged[0]["messages"]],
                         ["m1", "m9"])


class QuotaLogicTest(unittest.TestCase):
    def test_low_by_threshold(self):
        self.assertTrue(app.quota_low(
            {"platform_tag": "Muse",
             "quota_remaining": 10, "quota_threshold": 10}))
        self.assertFalse(app.quota_low(
            {"platform_tag": "Muse",
             "quota_remaining": 11, "quota_threshold": 10}))

    def test_low_by_ratio(self):
        self.assertTrue(app.quota_low(
            {"platform_tag": "Gemini",
             "quota_remaining": 9, "quota_total": 100}))
        self.assertFalse(app.quota_low(
            {"platform_tag": "Gemini",
             "quota_remaining": 10, "quota_total": 100}))  # 恰好 10% 不算

    def test_low_derived_remaining(self):
        p = {"platform_tag": "ChatGPT", "quota_remaining": -1,
             "quota_used": 95, "quota_total": 100}
        self.assertEqual(app.quota_effective_remaining(p), 5)
        self.assertTrue(app.quota_low(p))
        self.assertIn("推导", app.quota_summary(p))

    def test_show_quota_only_ai_platforms(self):
        for tag in ("Muse", "Gemini", "ChatGPT"):
            self.assertTrue(app.show_quota({"platform_tag": tag}))
        custom = {"platform_tag": "微博", "home_url": "https://weibo.com/",
                  "quota_remaining": 1, "quota_total": 100}
        self.assertFalse(app.show_quota(custom))
        self.assertFalse(app.quota_low(custom))
        self.assertEqual(custom["quota_remaining"], 1)  # 数据保留
        custom["platform_tag"] = "Muse"
        self.assertTrue(app.show_quota(custom))
        self.assertTrue(app.quota_low(custom))
        self.assertTrue(app.show_quota(
            {"platform_tag": "", "home_url": "https://chatgpt.com/"}))
        self.assertFalse(app.show_quota(
            {"platform_tag": "", "home_url": "https://example.com/"}))
        self.assertFalse(app.show_quota(
            {"platform_tag": "自定义站",
             "home_url": "https://muse.ai/"}))
        # 新建默认 Muse 标签残留在邮箱账号上：仍隐藏额度
        self.assertFalse(app.show_quota(
            {"name": "Outlook", "platform_tag": "Muse",
             "home_url": "https://outlook.live.com/mail/0/"}))
        self.assertFalse(app.show_quota(
            {"name": "Outlook", "platform_tag": "Muse",
             "home_url": "https://muse.ai/"}))
        self.assertFalse(app.show_quota(
            {"name": "邮箱号", "platform_tag": "Gemini",
             "home_url": "https://mail.google.com/mail/u/0/"}))
        # 真 AI 账号不误伤：去 Outlook 收过验证码、Gemini 的 google 域名
        self.assertTrue(app.show_quota(
            {"name": "Outlook注册的Claude", "platform_tag": "Muse",
             "home_url": "https://muse.ai/",
             "start_url": "https://outlook.live.com/mail/0/"}))
        self.assertTrue(app.show_quota(
            {"name": "Gemini号", "platform_tag": "Gemini",
             "home_url": "https://gemini.google.com/"}))
        # 每账号手动开关优先于自动判定
        self.assertTrue(app.show_quota(
            {"name": "Outlook", "platform_tag": "Muse",
             "home_url": "https://outlook.live.com/",
             "quota_display": "show"}))
        self.assertFalse(app.show_quota(
            {"name": "Muse号", "platform_tag": "Muse",
             "home_url": "https://muse.ai/",
             "quota_display": "hide"}))
        self.assertTrue(app.show_quota(
            {"name": "微博号", "platform_tag": "微博",
             "quota_display": "show"}))
        self.assertFalse(app.show_quota(
            {"name": "微博号", "platform_tag": "微博",
             "quota_display": "bogus"}))
        # 同步字段往返 + 旧文件缺字段默认自动
        acc = syncformat.account_to_sync({"quota_display": "hide"})
        self.assertEqual(acc["quotaDisplay"], "hide")
        back = syncformat.account_from_sync({"account": acc})
        self.assertEqual(back["quota_display"], "hide")
        old = syncformat.account_from_sync({"account": {"platformTag": "Muse"}})
        self.assertEqual(old["quota_display"], "")

    def test_unset_not_low(self):
        self.assertFalse(app.quota_low({}))
        self.assertIsNone(app.quota_effective_remaining({}))
        self.assertEqual(app.quota_summary({}), "额度未录入")

    def test_parse_inputs(self):
        self.assertEqual(app.parse_quota_number(""), -1)
        self.assertEqual(app.parse_quota_number("30"), 30)
        self.assertEqual(app.parse_quota_number("12.5"), 12.5)
        with self.assertRaises(ValueError):
            app.parse_quota_number("abc")
        with self.assertRaises(ValueError):
            app.parse_quota_number("-5")
        self.assertEqual(app.parse_reset_time(""), 0)
        ms = app.parse_reset_time("2027-01-01 09:00")
        self.assertEqual(app.fmt_ms(ms), "2027-01-01 09:00")
        with self.assertRaises(ValueError):
            app.parse_reset_time("下周一")


class QuotaPresetTest(unittest.TestCase):
    def test_quota_page_presets(self):
        self.assertEqual(app.quota_url_for_platform("Muse"),
                         "https://muse.ai/")
        self.assertEqual(app.quota_url_for_platform("Gemini"), "")
        self.assertEqual(app.quota_url_for_platform("ChatGPT"), "")
        self.assertIn("手动录入", app.quota_page_hint("Muse"))
        self.assertIn("手动录入", app.quota_page_hint("Gemini"))
        self.assertIn("手动录入", app.quota_page_hint("ChatGPT"))

    def test_preset_quota_url_no_overwrite(self):
        self.assertEqual(app.preset_quota_url("Muse", ""),
                         "https://muse.ai/")
        self.assertEqual(app.preset_quota_url(
            "Muse", "https://muse.ai/subscriptions"),
            "https://muse.ai/")
        self.assertEqual(app.preset_quota_url("Gemini", ""), "")
        self.assertIsNone(app.preset_quota_url(
            "Muse", "https://example.com/my-usage"))

    def test_regex_templates(self):
        import re
        samples = ["免费版 已使用 0%", "remaining 42%", "已用 80%",
                   "30/100", "left 12.5%", "剩余 7"]
        for (_label, rx), text in zip(app.QUOTA_REGEX_TEMPLATES, samples):
            self.assertIsNotNone(re.search(rx, text), rx)


class PlatformPresetTest(unittest.TestCase):
    def test_presets(self):
        self.assertEqual(app.PLATFORM_PRESETS, {
            "Muse": "https://muse.ai/",
            "Gemini": "https://gemini.google.com/",
            "ChatGPT": "https://chatgpt.com/"})

    def test_preset_home_not_overwrite_custom(self):
        self.assertEqual(app.preset_home_url("Gemini", ""),
                         "https://gemini.google.com/")
        self.assertEqual(
            app.preset_home_url("ChatGPT", "https://muse.ai/"),
            "https://chatgpt.com/")
        self.assertIsNone(
            app.preset_home_url("Gemini", "https://example.com/my"))
        self.assertIsNone(app.preset_home_url("自定义平台", ""))

    def test_platform_filter(self):
        muse = {"platform_tag": "Muse"}
        custom = {"platform_tag": "某平台"}
        blank = {}
        self.assertTrue(app.profile_matches_platform(muse, "全部"))
        self.assertTrue(app.profile_matches_platform(muse, "Muse"))
        self.assertFalse(app.profile_matches_platform(muse, "Gemini"))
        self.assertTrue(app.profile_matches_platform(custom, "其他"))
        self.assertTrue(app.profile_matches_platform(blank, "其他"))

    def test_approval_badge_only_reminds(self):
        # 只显示徽标提醒；应用不自动点击审批（无相关功能）
        p = make_profile(platform_tag="Muse",
                         approval_pending_at=1735689600000)
        self.assertIn("⏳待审批", app.profile_list_label(p))
        self.assertIn("请手动处理", app.profile_summary(p))
        p["approval_pending_at"] = 0
        self.assertNotIn("待审批", app.profile_list_label(p))

    def test_list_label(self):
        p = make_profile(platform_tag="Muse", pinned=True,
                         quota_remaining=5, quota_total=100)
        label = app.profile_list_label(p)
        self.assertTrue(label.startswith("📌 "))
        self.assertIn("[Muse]", label)
        self.assertIn("剩余 5/100 %", label)
        self.assertIn("⚠", label)


class StoreAccountTest(unittest.TestCase):
    def test_create_defaults_muse(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = app.Store(tmp)
            p = store.create("新账号", "jp", "windows", chrome_major=131)
            self.assertEqual(p["platform_tag"], "Muse")
            self.assertEqual(p["home_url"], "https://muse.ai/")
            self.assertEqual(p["quota_unit"], "%")
            self.assertEqual(p["quota_remaining"], -1)
            self.assertFalse(p["pinned"])

    def test_create_env_choices_fixed_at_creation(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = app.Store(tmp)
            # region preset aligns tz+language as a set
            p = store.create("日本号", "jp", "windows", chrome_major=131)
            self.assertEqual(p["fingerprint"]["timezone"], "Asia/Tokyo")
            self.assertEqual(p["fingerprint"]["language"], "ja-JP")
            # manual tz/language override the preset at creation
            q = store.create("覆盖号", "jp", "windows", chrome_major=131,
                             timezone="Asia/Seoul", language="en-US")
            self.assertEqual(q["fingerprint"]["timezone"], "Asia/Seoul")
            self.assertEqual(q["fingerprint"]["language"], "en-US")
            self.assertEqual(q["fingerprint"]["languages"], ["en-US", "en"])
            # invalid choices rejected, nothing created
            with self.assertRaises(ValueError):
                store.create("坏时区", "jp", "windows", chrome_major=131,
                             timezone="Tokyo/Asia")
            with self.assertRaises(ValueError):
                store.create("坏语言", "jp", "windows", chrome_major=131,
                             language="ja_JP!")
            self.assertEqual(len(store.profiles), 2)

    def test_group_note_and_cookie_import(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = app.Store(tmp)
            p = store.create("甲", "jp", "windows", chrome_major=131,
                             group="工作", notes="主力号")
            q = store.create("乙", "jp", "windows", chrome_major=131)
            self.assertEqual(p["group"], "工作")
            self.assertEqual(p["notes"], "主力号")
            self.assertEqual(app.group_counts(store.profiles), {"工作": 1})
            self.assertTrue(app.profile_matches_group(p, "工作"))
            self.assertTrue(app.profile_matches_group(q, ""))
            self.assertFalse(app.profile_matches_group(q, "工作"))
            self.assertIn("〈工作〉", app.profile_list_label(p))
            self.assertIn("主力号", app.profile_list_label(p))
            # header string
            pending = app.parse_cookie_import("sid=abc; theme=dark", "muse.ai")
            self.assertEqual(pending[0]["url"], "https://muse.ai/")
            self.assertIn("sid=abc", pending[0]["cookie"])
            # EditThisCookie JSON
            pending = app.parse_cookie_import(
                '[{"name":"sid","value":"v","domain":".example.com",'
                '"path":"/app","secure":true}]', "")
            self.assertEqual(pending[0]["url"], "https://example.com/app")
            with self.assertRaises(ValueError):
                app.parse_cookie_import("a=1", "")
            with self.assertRaises(ValueError):
                app.parse_cookie_import("  ", "muse.ai")
            # group sync roundtrip via syncformat
            import syncformat
            plain = syncformat.build_export(store.profiles)
            back = [syncformat.sync_env_to_profile(e)
                    for e in syncformat.parse_export(plain)]
            by_name = {x["name"]: x for x in back}
            self.assertEqual(by_name["甲"]["group"], "工作")
            self.assertEqual(by_name["甲"]["notes"], "主力号")

    def test_create_other_platforms(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = app.Store(tmp)
            g = store.create("g", "us-east", "windows", chrome_major=131,
                             platform_tag="Gemini")
            self.assertEqual(g["home_url"], "https://gemini.google.com/")
            c = store.create("c", "us-east", "windows", chrome_major=131,
                             platform_tag="自定义", pinned=True)
            self.assertEqual(c["home_url"], "")
            self.assertTrue(c["pinned"])

    def test_groups_persist_and_corrupt_tolerant(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = app.Store(tmp)
            p = store.create("甲", "jp", "windows", chrome_major=131)
            group = app.create_group(store, "跨平台群", [p["uuid"]])
            app.add_group_message(store, group, "你好")
            store2 = app.Store(tmp)
            self.assertEqual(len(store2.groups), 1)
            self.assertEqual(store2.groups[0]["messages"][0]["text"], "你好")
            self.assertIn("你好", app.group_history_text(store2,
                                                        store2.groups[0]))
            # groups.json 损坏不影响 profiles 读取
            (Path(tmp) / "groups.json").write_text("{损坏", encoding="utf-8")
            store3 = app.Store(tmp)
            self.assertEqual(store3.groups, [])
            self.assertEqual(len(store3.profiles), 1)

    def test_delete_removes_group_member(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = app.Store(tmp)
            p = store.create("甲", "jp", "windows", chrome_major=131)
            app.create_group(store, "群", [p["uuid"]])
            store.delete(p["id"])
            self.assertEqual(app.Store(tmp).groups[0]["member_uuids"], [])


class CliAccountTest(unittest.TestCase):
    def test_quota_custom_groups_and_sync_roundtrip(self):
        with tempfile.TemporaryDirectory() as tmp_a, \
                tempfile.TemporaryDirectory() as tmp_b:
            store = app.Store(tmp_a)
            p = store.create("账号1", "jp", "windows", chrome_major=131)
            group = app.create_group(store, "测试群", [p["uuid"]])
            app.add_group_message(store, group, "群消息一")

            self.assertEqual(app.cli(
                ["--data-dir", tmp_a, "quota", "账号1",
                 "--used", "95", "--total", "100", "--note", "周额度",
                 "--reset-at", "2027-01-01 09:00"]), 0)
            self.assertEqual(app.cli(["--data-dir", tmp_a, "quota"]), 0)
            self.assertEqual(app.cli(
                ["--data-dir", tmp_a, "custom", "账号1",
                 "--platform", "ChatGPT", "--pinned"]), 0)
            saved = app.Store(tmp_a).get("账号1")
            self.assertEqual(saved["platform_tag"], "ChatGPT")
            self.assertEqual(saved["home_url"], "https://chatgpt.com/")
            self.assertTrue(saved["pinned"])
            self.assertTrue(app.quota_low(saved))  # 推导剩余 5

            self.assertEqual(app.cli(["--data-dir", tmp_a, "groups"]), 0)
            self.assertEqual(app.cli(
                ["--data-dir", tmp_a, "groups", "--history", "测试群"]), 0)

            out = str(Path(tmp_a) / "sync.fbrowser")
            self.assertEqual(app.cli(
                ["--data-dir", tmp_a, "export", "--out", out,
                 "--password", "pw123"]), 0)
            self.assertEqual(app.cli(
                ["--data-dir", tmp_b, "import", out,
                 "--password", "pw123"]), 0)
            store_b = app.Store(tmp_b)
            imported = store_b.get("账号1")
            self.assertEqual(imported["platform_tag"], "ChatGPT")
            self.assertEqual(imported["quota_used"], 95)
            self.assertEqual(imported["quota_note"], "周额度")
            self.assertEqual(len(store_b.groups), 1)
            self.assertEqual(store_b.groups[0]["messages"][0]["text"],
                             "群消息一")


if __name__ == "__main__":
    unittest.main()
