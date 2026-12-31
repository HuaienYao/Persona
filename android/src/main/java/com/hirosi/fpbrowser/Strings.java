package com.hirosi.fpbrowser;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * UI string table (v0.5.1 中英切换). t(lang, key) returns the English text
 * when lang=en and an English entry exists, otherwise Chinese (long-tail
 * strings that were never given a key stay Chinese in the UI — documented
 * fallback). This is the APP interface language only: it has nothing to do
 * with an environment's fingerprint language, quota-fetch keywords or
 * approval-detection keywords, which keep both languages regardless.
 */
public final class Strings {
    private static final Map<String, String[]> TABLE = new LinkedHashMap<>();

    private Strings() {}

    private static void put(String key, String zh, String en) {
        TABLE.put(key, new String[]{zh, en});
    }

    static {
        // ---- common
        put("cancel", "取消", "Cancel");
        put("close", "关闭", "Close");
        put("save", "保存", "Save");
        put("ok", "好", "OK");
        put("delete", "删除", "Delete");
        put("copy", "复制", "Copy");
        put("copied", "已复制", "Copied");
        put("custom", "自定义", "Custom");
        put("online", "在线", "Online");
        put("offline", "离线", "Offline");
        put("current", "当前", "Current");
        put("pinned", "置顶", "Pinned");
        put("pending_approval", "待审批", "Approval pending");
        put("direct", "直连", "Direct");
        put("node", "节点", "Node");
        put("proxy", "代理", "Proxy");
        put("enabled", "已开启", "On");
        put("disabled", "已关闭", "Off");
        put("unnamed_account", "未命名账号", "Unnamed account");
        put("account_n", "账号 %d", "Account %d");

        // ---- home
        put("slogan", "千人千面 · 每个账号一张独立的脸",
                "A distinct face for every account");
        put("search_hint", "搜索账号 / 平台 / 备注",
                "Search accounts / platform / notes");
        put("new_account_fab", "＋ 新建账号", "＋ New account");
        put("home_subtitle", "%d 个账号 · 在线 %d/%d",
                "%d accounts · %d/%d online");
        put("home_low_quota", " · %d 个额度将耗尽",
                " · %d running low on quota");
        put("home_no_multiprofile", " · 多Profile不支持",
                " · multi-profile unsupported");
        put("sort_recent", "排序·最近", "Sort · Recent");
        put("sort_name", "排序·名称", "Sort · Name");
        put("home_empty", "还没有账号\n点右下角「＋ 新建账号」，选平台、绑节点，一号一环境一 IP。",
                "No accounts yet\nTap “＋ New account”, pick a platform and bind a node — one account, one environment, one IP.");
        put("custom_platform", "自定义平台", "Custom platform");
        put("quota_remaining", "额度剩余 %s%s", "Quota left %s%s");
        put("quota_used_suffix", " · 已用 %s%s", " · used %s%s");
        put("quota_fetching", "额度获取中…", "Fetching quota…");
        put("quota_failed_at", "额度获取失败 %s", "Quota fetch failed %s");
        put("quota_unset_auto", "额度未录入 · 登录后自动获取",
                "No quota yet · auto-fetched after login");
        put("quota_unset", "额度未录入", "No quota recorded");
        put("quota_updated_at", "额度更新于 %s", "Quota updated %s");
        put("switch_account", "切换账号", "Switch account");
        put("account_home", "账号首页", "Accounts");

        // ---- browser chrome / tool panel
        put("address_hint", "输入网址或搜索", "Enter URL or search");
        put("go", "前往", "Go");
        put("back", "后退", "Back");
        put("forward", "前进", "Forward");
        put("refresh", "刷新", "Refresh");
        put("accounts", "账号", "Accounts");
        put("groups", "群聊", "Groups");
        put("more", "更多", "More");
        put("broadcast_next", "广播 ›", "Broadcast ›");
        put("approval_btn", "待审批", "Approval");
        put("browse", "浏览", "Browse");
        put("accounts_tools", "账号与工具", "Accounts & tools");
        put("switch_account_tile", "切账号", "Switch");
        put("quota_board", "额度看板", "Quota board");
        put("selfcheck", "指纹自查", "Fingerprint check");
        put("bookmarks", "书签", "Bookmarks");
        put("refresh_quota", "刷新额度", "Refresh quota");
        put("more_menu", "更多菜单", "More");
        put("quota_diag", "额度诊断", "Quota diagnostics");
        put("approval_pending_n", "待审批 %d 个", "%d approvals pending");
        put("approval_tap_manual", "跳过去由你手动点允许",
                "Jump there and tap Allow yourself");
        put("broadcasting", "广播进行中", "Broadcast in progress");
        put("broadcast_next_hint", "填充下一个账号（手动发送）",
                "Fill the next account (send manually)");

        // ---- main menu
        put("menu", "菜单", "Menu");
        put("menu_common", "常用", "Common");
        put("menu_tools", "工具", "Tools");
        put("menu_sync", "同步", "Sync");
        put("menu_settings", "设置", "Settings");
        put("menu_danger", "危险操作", "Danger zone");
        put("menu_account_list", "账号列表", "Account list");
        put("menu_account_list_sub", "%d 个账号 · 在线 %d/%d",
                "%d accounts · %d/%d online");
        put("menu_quota_sub", "各账号额度进度与重置时间",
                "Quota progress and reset times");
        put("menu_groups_sub", "本地群组，广播填充到各账号",
                "Local groups, broadcast-fill to accounts");
        put("open_account_home", "打开账号首页", "Open account home");
        put("menu_selfcheck", "指纹自查页", "Fingerprint self-check");
        put("menu_selfcheck_sub", "核对 UA / 时区 / 语言 / Canvas",
                "Verify UA / timezone / language / Canvas");
        put("menu_add_bookmark", "添加当前页为书签", "Bookmark this page");
        put("menu_add_bookmark_sub", "保存到当前账号", "Saved to current account");
        put("menu_bookmarks_sub", "当前账号的书签", "Bookmarks of current account");
        put("menu_quota_diag", "额度抓取诊断", "Quota fetch diagnostics");
        put("menu_quota_diag_sub", "最近一次自动抓取的步骤日志",
                "Step log of the last auto-fetch");
        put("menu_copy_url", "复制当前网址", "Copy current URL");
        put("menu_cloud_sync", "账号同步（Cloudflare）", "Account sync (Cloudflare)");
        put("menu_cloud_sync_sub_unset", "未配置 · 端到端加密，服务器只存密文",
                "Not set up · end-to-end encrypted, server stores ciphertext only");
        put("menu_cloud_sync_sub", "上次同步 %s · 自动同步%s",
                "Last sync %s · auto-sync %s");
        put("menu_export_all", "导出同步 · 全部账号", "Export sync · all accounts");
        put("menu_export_all_sub", "含群组，密码加密",
                "Includes groups, password-encrypted");
        put("menu_export_one", "导出同步 · 当前账号", "Export sync · current account");
        put("menu_export_one_sub", "只导出这一个账号", "Export this account only");
        put("menu_import", "导入同步", "Import sync");
        put("menu_import_sub", "从加密文件合并账号", "Merge accounts from an encrypted file");
        put("menu_appearance", "外观与语言", "Appearance & language");
        put("menu_appearance_sub", "深浅模式 · 主题 · 界面语言",
                "Dark mode · theme · interface language");
        put("menu_ui_mode", "界面模式", "Interface mode");
        put("menu_ui_mode_sub", "网页全屏 + 悬浮球，或常驻工具栏",
                "Fullscreen page + floating ball, or resident toolbars");
        put("immersive", "沉浸全屏", "Immersive");
        put("resident_toolbar", "常驻工具栏", "Toolbars");
        put("menu_auto_quota", "自动获取额度", "Auto-fetch quota");
        put("menu_auto_quota_sub", "Muse 登录后自动刷新额度看板",
                "Refresh quota board after Muse login");
        put("menu_keepalive", "保活数量", "Keep-alive count");
        put("menu_keepalive_sub", "同时在线账号数，16GB 运存推荐 3",
                "Accounts online at once; 3 recommended on 16GB RAM");
        put("n_accounts", "%d 个", "%d");
        put("menu_approval", "审批提醒与自动允许", "Approval alerts & auto-allow");
        put("menu_approval_sub", "Muse 可开启全自动允许，关闭则仅提醒",
                "Optional Muse auto-allow; alerts only when off");
        put("auto_approve_badge", "⚡ 自动允许", "⚡ Auto-Allow");
        put("manual_approve_badge", "🛡 仅手动", "🛡 Manual");
        put("menu_storage", "存储占用", "Storage usage");
        put("menu_storage_sub", "应用数据与缓存大小", "App data and cache size");
        put("menu_about", "关于与局限说明", "About & limitations");
        put("menu_update", "检查更新", "Check for updates");
        put("menu_update_sub", "当前 v%s · GitHub 最新版",
                "Current v%s · latest on GitHub");
        put("menu_update_new", "新版 v%s", "v%s available");
        put("menu_github", "GitHub 项目", "GitHub project");
        put("menu_auto_update", "启动时检查更新", "Check on launch");
        put("menu_auto_update_sub", "静默检查，有新版菜单显示红点",
                "Silent check; red dot in menu when an update exists");
        put("menu_clear_cache", "一键清缓存", "Clear cache");
        put("menu_clear_cache_sub", "释放缓存空间，登录态不受影响",
                "Free cache space; logins unaffected");
        put("menu_clear_data", "清当前账号数据", "Clear current account data");
        put("menu_clear_data_sub", "退出登录，配置与指纹保留",
                "Logs out; settings and fingerprint kept");
        put("menu_new_fingerprint", "当前账号换一套新指纹",
                "New fingerprint for current account");
        put("menu_new_fingerprint_sub", "网站会看到新设备，可能触发验证",
                "Sites will see a new device; may trigger verification");
        put("flavor_suffix", "%s版", "%s build");

        // ---- appearance page
        put("appearance_title", "外观与语言", "Appearance & language");
        put("appearance_sub", "立即生效，不用重启；与环境指纹语言无关",
                "Applies instantly; unrelated to fingerprint language");
        put("dark_mode", "深浅模式", "Dark mode");
        put("mode_system", "跟随系统", "Follow system");
        put("mode_light", "浅色", "Light");
        put("mode_dark", "深色", "Dark");
        put("theme", "主题", "Theme");
        put("ui_language", "界面语言", "Interface language");
        put("lang_zh", "中文", "中文 (Chinese)");
        put("lang_en", "English", "English");
        put("appearance_applied", "外观已更新", "Appearance updated");

        // ---- new account
        put("new_account_title", "新建账号", "New account");
        put("new_account_sub", "随机生成一套内部一致的设备指纹",
                "Generates one internally consistent device fingerprint");
        put("platform", "平台", "Platform");
        put("name", "名称", "Name");
        put("account_name_hint", "账号名称", "Account name");
        put("proxy_node_optional", "代理 / 节点（可选）", "Proxy / node (optional)");
        put("proxy_link_hint", "粘贴节点/代理链接（vless://、socks5:// 等）",
                "Paste a node/proxy link (vless://, socks5://, …)");
        put("paste", "粘贴", "Paste");
        put("proxy_formats", "支持 vless:// vmess:// trojan:// ss:// hysteria2:// tuic:// anytls://、socks5://user:pass@host:port、host:port[:user:pass]；留空 = 直连。",
                "Supports vless:// vmess:// trojan:// ss:// hysteria2:// tuic:// anytls://, socks5://user:pass@host:port, host:port[:user:pass]; empty = direct.");
        put("new_account_tip", "默认 Muse 预设，首页自动填好。Gemini/ChatGPT 登录风控较严：一号一环境一 IP，不要频繁切换出口。",
                "Muse preset by default, home page prefilled. Gemini/ChatGPT are stricter: one account, one environment, one IP — don't switch egress often.");
        put("create_open", "创建并打开", "Create & open");
        put("create_only", "仅创建", "Create only");
        put("created_only_toast", "已创建「%s」，未打开。配好代理/要素后再点开首次登录。",
                "Created “%s” without opening it. Finish proxy/environment setup, then open it to log in.");
        put("env_choices", "环境要素（可选，不选则随机）",
                "Environment (optional; random if unset)");
        put("env_choices_tip", "创建时一次性定型，首次打开前就生效；地区预设成套对齐时区+语言，也可单独改时区/语言。时区语言要和代理 IP 所在地一致。安卓/Chrome 版本自动对齐真机；手动改过的值不会被自动覆盖。",
                "Fixed at creation, before the first page opens. A region preset aligns timezone + language; you can also override each. Keep them aligned with the proxy IP location. Android/Chrome versions auto-align to this device; manual edits are never overwritten.");
        put("region_random", "地区：随机", "Region: random");
        put("device_random", "机型：随机", "Device: random");
        put("tz_optional_hint", "时区（可空，如 Asia/Tokyo）",
                "Timezone (optional, e.g. Asia/Tokyo)");
        put("lang_optional_hint", "语言（可空，如 ja-JP）",
                "Language (optional, e.g. ja-JP)");
        put("group_label", "分组（可选）", "Group (optional)");
        put("group_hint", "分组名，如 工作 / 个人（可自由输入）",
                "Group name, e.g. Work / Personal");
        put("note_label", "备注（可选）", "Note (optional)");
        put("note_optional_hint", "备注，如用途/邮箱提示",
                "Note, e.g. purpose / email hint");
        put("all_groups", "全部分组", "All groups");
        put("ungrouped", "未分组", "Ungrouped");
        put("cookie_import_optional", "导入 Cookie（可选，导入后即登录态）",
                "Import cookies (optional; logged in on open)");
        put("cookie_import_label", "Cookie 内容", "Cookie content");
        put("cookie_import_hint", "粘贴 Cookie 头（name=value; ...）或 EditThisCookie 导出的 JSON 数组",
                "Paste a Cookie header (name=value; …) or EditThisCookie JSON array");
        put("cookie_domain_label", "域名", "Domain");
        put("cookie_domain_hint", "域名（可空，默认平台域名，如 muse.ai）",
                "Domain (optional; platform domain by default, e.g. muse.ai)");
        put("cookie_import_tip", "支持两种格式：Cookie 头字符串、EditThisCookie/Cookie-Editor 的 JSON 数组。⚠ Cookie 等同登录凭证，只存本机与加密同步，不要发给任何人。",
                "Two formats: Cookie header string, or EditThisCookie/Cookie-Editor JSON array. ⚠ Cookies are login credentials — stored only locally and in encrypted sync; never share them.");
        put("cookie_import_btn", "导入 Cookie", "Import cookies");
        put("cookie_import_sub", "粘贴 Cookie 头或 JSON，打开即登录态",
                "Paste a Cookie header or JSON; logged in on open");
        put("cookie_import_title", "导入 Cookie · %s", "Import cookies · %s");
        put("cookie_imported_toast", "已导入 %s 条 Cookie，打开账号即登录态",
                "Imported %s cookies; open the account to use the session");
        put("clipboard_empty", "剪贴板是空的", "Clipboard is empty");
        put("pasted", "已粘贴", "Pasted");

        // ---- account options / edit
        put("account_actions", "账号操作", "Account actions");
        put("edit_account", "编辑账号", "Edit account");
        put("edit_account_sub", "平台 / 时区 / 语言 / 机型 / 代理 / 额度",
                "Platform / timezone / language / device / proxy / quota");
        put("quota_entry", "额度录入 / 抓取", "Quota entry / fetch");
        put("quota_entry_muse_sub", "Muse 登录后自动获取，也可手动校准",
                "Auto-fetched after Muse login; manual calibration too");
        put("quota_entry_sub", "手动录入或配置提取规则",
                "Manual entry or extraction rules");
        put("unpin", "取消置顶", "Unpin");
        put("pin_sub", "置顶账号排在列表最前", "Pinned accounts sort first");
        put("clone_account", "克隆为新账号", "Clone as new account");
        put("clone_sub", "新指纹种子，登录态不复制",
                "New fingerprint seed; login state not copied");
        put("cloned_toast", "已克隆（新指纹种子，登录态不复制）",
                "Cloned (new fingerprint seed, login state not copied)");
        put("copy_suffix", " 副本", " copy");
        put("export_this", "导出此账号", "Export this account");
        put("export_this_sub", "加密同步文件，可导入电脑版",
                "Encrypted sync file, importable on desktop");
        put("clear_this_data", "清除此账号数据", "Clear this account's data");
        put("clear_this_data_sub", "删除 Cookie 等登录态，相当于退出登录",
                "Deletes cookies/login state, like logging out");
        put("delete_account", "删除账号", "Delete account");
        put("delete_account_sub", "账号与全部登录数据一并删除，不可恢复",
                "Deletes account and all login data; irreversible");
        put("no_home_yet", "尚未设置首页", "No home page set");
        put("edit_env_title", "编辑环境 · %s", "Edit environment · %s");
        put("test_parse", "识别链接并测试解析", "Detect link & test parse");
        put("saved", "已保存", "Saved");

        // ---- quota
        put("quota_board_sub", "%d 个账号 · 在线 %d 个",
                "%d accounts · %d online");
        put("quota_board_low", " · %d 个额度将耗尽", " · %d running low");
        put("quota_board_hint", "\nMuse 登录后自动获取，刷新/切回账号自动更新；点卡片可手动校准。",
                "\nAuto-fetched after Muse login and on refresh/switch-back; tap a card to calibrate manually.");
        put("quota_board_empty", "没有 AI 平台账号（Muse / Gemini / ChatGPT）；自定义账号不显示额度。",
                "No AI-platform accounts (Muse / Gemini / ChatGPT); custom accounts have no quota.");
        put("quota_of", "额度 · %s", "Quota · %s");
        put("save_and_fetch", "保存并抓取", "Save & fetch");
        put("quota_saved", "额度已保存", "Quota saved");

        // ---- groups
        put("groups_title", "群聊（本地群组，可跨平台）",
                "Groups (local, cross-platform)");
        put("new_group", "＋ 建群", "＋ New group");
        put("groups_empty", "还没有群组\n点「＋ 建群」拉几个账号进来，消息可广播填充到各账号输入框。",
                "No groups yet\nTap “＋ New group” and add accounts; messages can be broadcast-filled into each account's input box.");
        put("group_meta", "%d 个账号 · %d 条本地消息",
                "%d accounts · %d local messages");
        put("group_actions", "群组操作", "Group actions");
        put("edit_members", "编辑成员", "Edit members");
        put("export_history", "导出消息历史", "Export message history");
        put("delete_group", "删除群组", "Delete group");
        put("delete_group_sub", "账号不受影响", "Accounts unaffected");
        put("group_deleted", "已删除群组（账号不受影响）",
                "Group deleted (accounts unaffected)");
        put("new_group_title", "新建本地群组", "New local group");
        put("group_name_hint", "群组名称，如 Muse 三号群",
                "Group name, e.g. Muse trio");
        put("next_pick_members", "下一步选成员", "Next: pick members");
        put("pick_members", "选择成员 · %s（可跨平台）",
                "Pick members · %s (cross-platform)");
        put("local_group", "本地群组", "Local group");
        put("send_to_group", "发到本地群", "Send to group");
        put("broadcast_to_accounts", "广播到账号", "Broadcast to accounts");

        // ---- bookmarks / storage / about / confirms
        put("bookmarks_of", "书签 · %s", "Bookmarks · %s");
        put("no_bookmarks", "当前环境还没有书签（菜单里可添加）",
                "No bookmarks in this environment yet (add via menu)");
        put("bookmark_deleted", "已删除书签", "Bookmark deleted");
        put("bookmark_added", "已添加书签到「%s」", "Bookmarked to “%s”");
        put("storage_title", "存储占用", "Storage usage");
        put("clear_cache_now", "一键清缓存", "Clear cache now");
        put("cache_cleared", "缓存已清理，释放约 %s（登录态不受影响）",
                "Cache cleared, freed about %s (logins unaffected)");
        put("about_title", "关于与局限", "About & limitations");
        put("confirm_clear_title", "清除环境数据", "Clear environment data");
        put("clear", "清除", "Clear");
        put("confirm_delete_title", "删除环境", "Delete environment");
        put("deleted", "已删除", "Deleted");
        put("new_fingerprint_title", "换一套新指纹", "New fingerprint");
        put("do_new_fingerprint", "换新指纹", "Replace fingerprint");

        // ---- export / import
        put("export_title", "导出同步（%d 个账号）", "Export sync (%d accounts)");
        put("save_to_file", "保存到文件", "Save to file");
        put("share_send", "分享发送", "Share");
        put("import_preview", "导入预览", "Import preview");
        put("confirm_import", "确认导入", "Import");
        put("file_encrypted", "文件已加密", "File is encrypted");
        put("decrypt_import", "解密导入", "Decrypt & import");
        put("import_password", "导入密码", "Import password");

        // ---- cloud sync
        put("sync_title", "账号同步", "Account sync");
        put("sync_sub", "Cloudflare Worker · 端到端加密，服务器只存密文",
                "Cloudflare Worker · end-to-end encrypted, server stores ciphertext only");
        put("sync_worker", "Worker 地址", "Worker URL");
        put("sync_worker_hint", "https://persona-sync.你的账号.workers.dev",
                "https://persona-sync.your-account.workers.dev");
        put("sync_id", "同步 ID", "Sync ID");
        put("sync_id_hint", "8–64 位字母/数字/-/_，各端填同一个",
                "8–64 chars of letters/digits/-/_; same on every device");
        put("generate", "随机生成", "Generate");
        put("sync_password", "同步密码", "Sync password");
        put("sync_password_hint", "同时是加密密码，各端填同一个；不明文保存、不上传",
                "Also the encryption password; same on every device; never stored in plaintext or uploaded");
        put("show_password", "显示密码", "Show password");
        put("sync_auto", "自动同步", "Auto-sync");
        put("sync_auto_sub", "启动时拉取合并，数据变更后防抖推送",
                "Pull & merge on launch; debounced push after changes");
        put("sync_upload", "上传到云端", "Upload");
        put("sync_download", "下载并合并", "Download & merge");
        put("sync_test", "测试连接", "Test connection");
        put("sync_save_config", "保存配置", "Save settings");
        put("sync_clear_cloud", "清除云端数据", "Delete cloud data");
        put("sync_status", "同步状态", "Sync status");
        put("sync_never", "尚未同步", "Never synced");
        put("sync_last", "上次同步 %s", "Last sync %s");
        put("sync_cloud_meta", "云端更新 %s · 设备 %s",
                "Cloud updated %s · device %s");
        put("sync_cloud_unknown", "云端状态未知（点测试连接或下载查看）",
                "Cloud state unknown (test connection or download to check)");
        put("sync_note", "全部账号+群组加密后上传（AES-256-GCM，密码即密钥）。同步请求走系统直连网络，不走任何账号的代理/节点，不会串 IP。只允许 https（http 仅 localhost 调试）。",
                "All accounts + groups are encrypted before upload (AES-256-GCM, password is the key). Sync requests use the direct system network, never an account's proxy/node, so IPs never mix. HTTPS only (http allowed for localhost debugging).");
        put("sync_http_warn", "警告：当前是 http://localhost 调试地址，正式使用请换 https Worker 地址。",
                "Warning: http://localhost debug address — use an https Worker URL for real use.");
        put("sync_config_saved", "同步配置已保存", "Sync settings saved");
        put("sync_id_generated", "已生成同步 ID，记得在其他端填同一个",
                "Sync ID generated — use the same one on other devices");
        put("sync_busy", "同步进行中，请稍候", "Sync in progress, please wait");
        put("sync_uploading", "正在加密并上传…", "Encrypting and uploading…");
        put("sync_downloading", "正在下载云端数据…", "Downloading cloud data…");
        put("sync_uploaded", "已上传到云端（%d 个账号）",
                "Uploaded to cloud (%d accounts)");
        put("sync_downloaded", "下载合并完成：新增 %d，更新 %d，冲突保留本机 %d",
                "Download merged: %d added, %d updated, %d conflicts kept local");
        put("sync_no_cloud", "云端暂无数据（404）：先在任意一端上传一次",
                "No cloud data yet (404): upload once from any device first");
        put("sync_wrong_password", "密码错误或无权限：请核对同步 ID 与密码（各端须一致）",
                "Wrong password or no permission: check sync ID and password (must match on all devices)");
        put("sync_network_error", "网络错误：%s", "Network error: %s");
        put("sync_server_error", "服务器错误（HTTP %d）：%s",
                "Server error (HTTP %d): %s");
        put("sync_health_ok", "连接正常：Worker 可达", "Connected: Worker reachable");
        put("sync_health_fail", "连接失败：%s", "Connection failed: %s");
        put("sync_cleared", "云端数据已清除", "Cloud data deleted");
        put("sync_preview_title", "下载预览", "Download preview");
        put("sync_merge_now", "合并（较新胜）", "Merge (newer wins)");
        put("sync_fill_all", "请填 Worker 地址、同步 ID 和密码",
                "Fill in Worker URL, sync ID and password");
        put("sync_bad_id", "同步 ID 须为 8–64 位字母/数字/-/_",
                "Sync ID must be 8–64 chars of letters/digits/-/_");
        put("sync_password_empty", "请填写同步密码", "Enter the sync password");

        // ---- keep-alive / approval settings
        put("keepalive_title", "保活数量", "Keep-alive count");
        put("keepalive_sub", "代理是全局的：同出口真并行，不同出口后台自动暂停，绝不串代理",
                "Proxy is global: same egress runs in parallel, different-egress background accounts pause — never mixed");
        put("keepalive_group", "同时在线账号数", "Accounts online at once");
        put("approval_settings", "审批提醒设置", "Approval alert settings");
        put("approval_saved", "审批提醒设置已保存", "Approval settings saved");
        put("quota_diag_title", "额度抓取诊断", "Quota fetch diagnostics");
        put("copy_log", "复制日志", "Copy log");
        put("diag_copied", "诊断日志已复制", "Diagnostics copied");
        put("refresh_quota_now", "立即刷新额度", "Refresh quota now");

        // ---- speed & IP probe (proxy + direct)
        put("ip_test", "⚡ 测速查 IP", "⚡ Test speed & IP");
        put("ip_test_again", "⚡ 重新测速查 IP", "⚡ Test again");
        put("ip_testing", "测速中…", "Testing…");
        put("ip_test_tip_direct",
                "代理字段全空时直连测本机出口（与代理类型选择无关）；填了代理/节点则只经该代理探测"
                + "（失败绝不回退直连）。测出口 IP、IPPure 纯净度系数、"
                + "IP 质量与目标平台延迟（默认按账号平台/主页，可手动切换），出口 IP 会被 IPPure/ip-api/"
                + "ipwho.is/ipapi.co 看到。",
                "With all proxy fields empty, tests this device's direct egress (whatever the type selector shows); with a "
                + "proxy/node filled in, probes through it only (never "
                + "falls back to direct on failure). Exit IP, IPPure "
                + "coefficient, IP quality and target-platform latency (defaults to account platform/home, switchable); the exit IP "
                + "is visible to IPPure/ip-api/ipwho.is/ipapi.co.");
        put("ip_test_tip_proxy",
                "只经此代理探测（绝不直连）：出口 IP、IPPure 纯净度系数、"
                + "IP 质量与目标平台延迟（可手动切换目标）。出口 IP 会被 IPPure/ip-api/"
                + "ipwho.is/ipapi.co 看到。",
                "Probes through this proxy only (never direct): exit IP, "
                + "IPPure coefficient, purity and target-platform latency (target switchable). The exit "
                + "IP is visible to IPPure/ip-api/ipwho.is/ipapi.co.");
        put("ip_paste_first", "请先粘贴代理/节点链接",
                "Paste a proxy/node link first");
        put("ip_probing_direct", "  直连探测本机出口中（IPPure + 三源交叉）…",
                "  Probing direct egress (IPPure + 3 sources)…");
        put("ip_probing_proxy", "  经代理探测出口中（IPPure + 三源交叉）…",
                "  Probing exit via proxy (IPPure + 3 sources)…");
        put("ip_failed_direct", "✗ 测速失败（直连）",
                "✗ Probe failed (direct)");
        put("ip_failed_proxy", "✗ 测速失败（未直连泄露本机 IP）",
                "✗ Probe failed (no direct fallback)");
        put("ip_direct_exit", "直连（本机出口）",
                "Direct (this device's egress)");
        put("ip_direct_banner", "直连（本机出口）· 未经代理",
                "Direct (this device's egress) · no proxy");
        put("ip_exit_node", "落地节点", "Exit node");
        put("ip_this_device", "本机", "This device");
        put("ip_current_device", "当前设备", "current device");
        put("ip_chain_direct", "直连", "direct");
        put("ip_chain_proxy", "代理落地", "proxy");
        put("ip_chain_probe", "探测", "probe");
        put("ip_unreachable", "未连通", "unreachable");
        put("ip_status_direct_ok", "✓ 已直连连通 %s · 延迟 %dms",
                "✓ Connected to %s directly · %dms");
        put("ip_status_proxy_ok", "✓ 已通过落地节点连通 %s · 延迟 %dms",
                "✓ Connected to %s via exit node · %dms");
        put("ip_status_direct_fail", "✗ 直连未连通 %s：%s",
                "✗ %s unreachable directly: %s");
        put("ip_status_proxy_fail", "✗ 经此代理未连通 %s：%s",
                "✗ %s unreachable via this proxy: %s");
        put("ip_final_exit_direct", "直连出口（本机）：%s",
                "Direct exit (this device): %s");
        put("ip_final_exit_proxy", "最终出口：%s", "Final exit: %s");
        put("ip_proxy_banner", "代理/节点出口 · 未直连",
                "Proxy/node exit · no direct");
        put("ip_direct_note", "未经代理，测本机出口",
                "No proxy; measuring this device");
        put("ip_proxy_note", "只走代理，失败不回退直连",
                "Proxy only; never falls back to direct");
        put("ip_waiting", "等待…", "waiting…");
        put("ip_probing_short", "探测中…", "probing…");
        put("ip_elapsed", "已用 %.1fs", "%.1fs elapsed");
        put("ip_stage_link", "经代理建立链路…", "Opening proxy chain…");
        put("ip_stage_direct", "直连探测本机出口…",
                "Probing direct egress…");
        put("ip_stage_exit", "探测落地出口…", "Probing exit…");
        put("ip_stage_sources", "IPPure + 三源交叉验证…",
                "IPPure + 3-source cross-check…");
        put("ip_stage_target", "测 %s 延迟…", "Measuring %s latency…");
        put("ip_stage_score", "汇总质量评分…", "Scoring IP quality…");
        put("ip_purity_bar", "纯净度", "Purity");
        put("ip_risk_bar", "风险", "Risk");
        put("ip_unknown", "未知", "unknown");
        put("ip_ippure_hint", "越低越纯净", "lower = cleaner");
        put("ip_ippure_na_hint", "数据源未返回，不编造",
                "not returned; never fabricated");
    }

    public static Set<String> keys() {
        return TABLE.keySet();
    }

    /** Raw {zh, en} pair or null; for tests. */
    public static String[] entry(String key) {
        return TABLE.get(key);
    }

    public static String t(String lang, String key) {
        String[] pair = TABLE.get(key);
        if (pair == null) return key;
        if (Appearance.LANG_EN.equals(lang)
                && pair[1] != null && !pair[1].isEmpty()) {
            return pair[1];
        }
        return pair[0];
    }

    public static String tf(String lang, String key, Object... args) {
        return String.format(java.util.Locale.ROOT, t(lang, key), args);
    }
}
