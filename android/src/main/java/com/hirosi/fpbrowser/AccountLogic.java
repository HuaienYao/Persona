package com.hirosi.fpbrowser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure logic for the "叠号式" account experience: platform presets,
 * keep-alive LRU pool, proxy-isolation policy, account search/sort,
 * quota extraction rules and the broadcast-fill / quota-extract page
 * scripts. No Android imports — unit-testable on a desktop JVM.
 */
public final class AccountLogic {
    private AccountLogic() {}

    // ---------------------------------------------------------- platform presets
    /**
     * {label, homeUrl, defaultQuotaUnit, quotaPageUrl}.
     * Home URLs are the public entries. Muse usage lives in the
     * in-page Settings -> General -> Usage panel on muse.ai itself
     * (no separate URL; /subscriptions redirects to the help centre),
     * so its quota "page" preset is the home page and extraction runs
     * on the current page. Gemini/ChatGPT show usage inside their
     * settings with no preset page: manual entry.
     */
    public static final String[][] PLATFORM_PRESETS = {
        {"Muse",    "https://muse.ai/",           "%",
         "https://muse.ai/"},
        {"Gemini",  "https://gemini.google.com/",   "%", ""},
        {"ChatGPT", "https://chatgpt.com/",         "%", ""},
    };

    /** Preset quota-page URL for a platform, "" if none is public. */
    public static String quotaUrlForPlatform(String platformTag) {
        if (platformTag == null) return "";
        for (String[] p : PLATFORM_PRESETS) {
            if (p[0].equalsIgnoreCase(platformTag.trim())) return p[3];
        }
        return "";
    }

    /**
     * True if {@code url} is a preset quota page (safe to swap/clear).
     * Includes the legacy muse.ai/subscriptions value: it redirects to
     * the help centre with no quota numbers, so it is cleared rather
     * than kept as a fetch target.
     */
    public static boolean isPresetQuotaUrl(String url) {
        if (url == null) return false;
        if ("https://muse.ai/subscriptions".equals(url.trim())) return true;
        for (String[] p : PLATFORM_PRESETS) {
            if (!p[3].isEmpty() && p[3].equals(url.trim())) return true;
        }
        return false;
    }

    /** User-facing note on where a platform shows its usage/quota. */
    public static String quotaPageHint(String platformTag) {
        String tag = platformTag == null ? "" : platformTag.trim();
        if (tag.equalsIgnoreCase("Muse")) {
            return "Muse 用量在 muse.ai 登录后的设置「通用」→「使用情况」"
                    + "卡片里（页内面板，无独立链接；/subscriptions 会跳转"
                    + "帮助中心，不要用它抓取）。登录后会自动获取并更新"
                    + "看板（菜单可关），也可手动从当前页面抓取。";
        }
        if (tag.equalsIgnoreCase("Gemini")) {
            return "Gemini 没有公开额度页，用量在账号/订阅设置里看，"
                    + "请手动录入（或自己填一个能看到数字的页面 URL）。";
        }
        if (tag.equalsIgnoreCase("ChatGPT")) {
            return "ChatGPT 没有公开额度页，用量/限额在设置里看，"
                    + "请手动录入（或自己填一个能看到数字的页面 URL）。";
        }
        return "自定义平台：填一个登录后能看到额度数字的页面 URL，"
                + "或直接手动录入。";
    }

    /**
     * Example extraction regexes (group 1 = number) offered in the quota
     * editor. Examples only — NOT verified against any real platform
     * page; the user must open the quota page and check the wording.
     */
    public static final String[][] QUOTA_REGEX_TEMPLATES = {
        {"Muse 已使用百分比（已使用 x%，剩余自动=100−已用）",
         "已使用\\s*(\\d+(?:\\.\\d+)?)\\s*%"},
        {"剩余百分比（remaining/剩余 x%）",
         "(?:remaining|剩余)[^0-9]{0,20}([0-9]+(?:\\.[0-9]+)?)\\s*%"},
        {"已用百分比（used/已用 x%，抓到的是已用）",
         "(?:used|已用)[^0-9]{0,20}([0-9]+(?:\\.[0-9]+)?)\\s*%"},
        {"x/y 格式（取 x）",
         "([0-9]+(?:\\.[0-9]+)?)\\s*/\\s*[0-9]+"},
        {"任意百分比（x%）",
         "([0-9]+(?:\\.[0-9]+)?)\\s*%"},
        {"任意数字",
         "([0-9]+(?:\\.[0-9]+)?)"},
    };
    public static final String DEFAULT_PLATFORM = "Muse";

    public static String homeUrlForPlatform(String platformTag) {
        if (platformTag == null) return "";
        for (String[] p : PLATFORM_PRESETS) {
            if (p[0].equalsIgnoreCase(platformTag.trim())) return p[1];
        }
        return "";
    }

    public static boolean isPresetPlatform(String platformTag) {
        return !homeUrlForPlatform(platformTag).isEmpty();
    }

    /**
     * Well-known mail / productivity hosts that are clearly not an AI
     * platform. Matched by host suffix, so outlook.live.com, mail.qq.com
     * etc. count. Deliberately NOT google.com as a whole (that would
     * hit gemini.google.com) — only mail.google.com / gmail hosts.
     */
    private static final String[] NON_AI_HOST_SUFFIXES = {
        "outlook.com", "live.com", "hotmail.com", "microsoft.com",
        "microsoftonline.com", "office.com", "office365.com", "msn.com",
        "mail.google.com", "gmail.com", "googlemail.com",
        "mail.yahoo.com", "yahoo.com", "icloud.com", "me.com",
        "qq.com", "163.com", "126.com", "proton.me", "protonmail.com",
        "zoho.com", "aol.com", "gmx.com", "yandex.com", "yandex.ru",
        "mail.ru", "sina.com", "sohu.com", "aliyun.com", "foxmail.com",
    };

    /** Host part of a URL (scheme/userinfo/port/path stripped), "" if none. */
    public static String hostOf(String url) {
        if (url == null) return "";
        String u = url.trim().toLowerCase(Locale.ROOT);
        int scheme = u.indexOf("://");
        if (scheme >= 0) u = u.substring(scheme + 3);
        int at = u.lastIndexOf('@');
        if (at >= 0) u = u.substring(at + 1);
        int end = u.length();
        for (char c : new char[]{'/', '?', '#', ':'}) {
            int i = u.indexOf(c);
            if (i >= 0 && i < end) end = i;
        }
        u = u.substring(0, end);
        return u.startsWith("www.") ? u.substring(4) : u;
    }

    /** True if the URL host is a known mail/productivity (non-AI) host. */
    public static boolean isClearlyNonAiUrl(String url) {
        String host = hostOf(url);
        if (host.isEmpty()) return false;
        for (String suffix : NON_AI_HOST_SUFFIXES) {
            if (host.equals(suffix) || host.endsWith("." + suffix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * True if the account NAME alone clearly says mail/productivity,
     * e.g. exactly "Outlook", "Gmail 2", "QQ邮箱". Only near-exact
     * names count: "Outlook注册的Claude" is a Muse account and must
     * not be hidden.
     */
    public static boolean isClearlyNonAiName(String name) {
        if (name == null) return false;
        String n = name.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[\\s\\-_·:：]+", " ").trim();
        return n.matches("(outlook|hotmail|gmail|google mail|yahoo mail"
                + "|icloud mail|qq邮箱|163邮箱|126邮箱|foxmail|proton mail)"
                + "( 账号| 邮箱| mail| \\d+)?");
    }

    /**
     * Clearly not an AI account, whatever the platform tag says: the
     * create sheet defaults to Muse, so a user who adds an Outlook
     * account without touching the platform chips ends up tagged Muse
     * with an Outlook home/name — quota must still hide and never
     * auto-fetch (2026-12-31 real-device report). Home URL wins; the
     * last-visited URL is only consulted when no home is set, so a
     * Muse account that merely visited Outlook for a code keeps quota.
     */
    public static boolean isClearlyNonAiAccount(Env e) {
        if (e == null) return false;
        if (isClearlyNonAiName(e.name)) return true;
        if (e.homeUrl != null && !e.homeUrl.trim().isEmpty()) {
            return isClearlyNonAiUrl(e.homeUrl);
        }
        return isClearlyNonAiUrl(e.lastUrl);
    }

    /**
     * Quota UI only makes sense for AI platforms (Muse / Gemini /
     * ChatGPT presets). Custom/other accounts hide every quota element
     * (card bar, board, menu entries, auto-fetch); stored quota data
     * is kept untouched and reappears if the account is switched back
     * to an AI platform. An explicit non-preset tag always wins; only
     * old accounts with an empty tag are recognised by their AI home /
     * last URL (same compat rule as isMuseAccount). A clearly non-AI
     * home/name (Outlook, Gmail, …) wins over a leftover preset tag.
     */
    /** Manual per-account quota switch: "show"/"hide", "" = auto. */
    public static String quotaDisplayMode(Env e) {
        if (e == null || e.quotaDisplay == null) return "";
        String m = e.quotaDisplay.trim().toLowerCase(Locale.ROOT);
        return ("show".equals(m) || "hide".equals(m)) ? m : "";
    }

    public static boolean showQuota(Env e) {
        if (e == null) return false;
        // Manual switch wins over every automatic rule below.
        String mode = quotaDisplayMode(e);
        if ("show".equals(mode)) return true;
        if ("hide".equals(mode)) return false;
        if (isClearlyNonAiAccount(e)) return false;
        String tag = e.platformTag == null ? "" : e.platformTag.trim();
        if (!tag.isEmpty()) return isPresetPlatform(tag);
        return isAiUrl(e.homeUrl) || isAiUrl(e.lastUrl)
                || isMuseUrl(e.quotaUrl);
    }

    /** AI platform home URLs (for empty-tag old accounts). */
    public static boolean isAiUrl(String url) {
        if (url == null) return false;
        String u = url.trim().toLowerCase(Locale.ROOT);
        return isMuseUrl(u)
                || u.startsWith("https://gemini.google.com/")
                || u.equals("https://gemini.google.com")
                || u.startsWith("https://chatgpt.com/")
                || u.equals("https://chatgpt.com");
    }

    /**
     * Apply a preset: label + home + quota unit + preset quota page.
     * A quota URL the user typed themselves is never overwritten; an
     * empty one (or another platform's preset) follows the preset.
     * Quota numbers are left unset (-1 = 未录入), never prefilled.
     */
    public static void applyPlatformPreset(Env e, String platformTag) {
        e.platformTag = platformTag == null ? "" : platformTag.trim();
        String home = homeUrlForPlatform(e.platformTag);
        if (!home.isEmpty()) e.homeUrl = home;
        if (e.quotaUnit == null || e.quotaUnit.isEmpty()) e.quotaUnit = "%";
        String presetQuota = quotaUrlForPlatform(e.platformTag);
        if (e.quotaUrl == null || e.quotaUrl.trim().isEmpty()
                || isPresetQuotaUrl(e.quotaUrl)) {
            e.quotaUrl = presetQuota;
        }
        if ("Muse".equalsIgnoreCase(e.platformTag)
                && (e.quotaRegex == null || e.quotaRegex.trim().isEmpty())) {
            e.quotaRegex = QUOTA_REGEX_TEMPLATES[0][1];
        }
    }

    // ---------------------------------------------------------- home url / last url
    public static final String SELF_CHECK_URL = "https://fpbrowser.local/selfcheck";

    public static boolean isSelfCheckUrl(String url) {
        return url != null && (url.startsWith("https://fpbrowser.local")
                || url.startsWith("about:") || url.startsWith("data:"));
    }

    /**
     * The account's real platform home: configured homeUrl first, then
     * the platform preset (old accounts created before presets have an
     * empty homeUrl — falling back to the self-check page there was the
     * "打开账号首页还是显示自查" bug). "" only for custom accounts with
     * nothing configured.
     */
    public static String effectiveHomeUrl(Env e) {
        if (e == null) return "";
        if (e.homeUrl != null && !e.homeUrl.trim().isEmpty()
                && !isSelfCheckUrl(e.homeUrl.trim())) {
            return e.homeUrl.trim();
        }
        return homeUrlForPlatform(e.platformTag);
    }

    /** lastUrl to restore on entry: never the self-check/local page. */
    public static String sanitizeLastUrl(Env e) {
        if (e == null || e.lastUrl == null || e.lastUrl.trim().isEmpty()
                || isSelfCheckUrl(e.lastUrl.trim())) {
            return effectiveHomeUrl(e);
        }
        return e.lastUrl.trim();
    }

    // ---------------------------------------------------------- keep-alive pool
    /**
     * LRU set of account UUIDs whose WebViews stay alive. Capacity is
     * clamped to 1..5 (default 3). touch() marks an account most-recently
     * used and returns the UUIDs evicted beyond capacity (oldest first),
     * which the caller must destroy. Capacity 1 == old single-WebView mode.
     */
    public static class KeepAlivePool {
        private int capacity;
        private final LinkedHashMap<String, Boolean> lru =
                new LinkedHashMap<String, Boolean>(16, 0.75f, true);

        public KeepAlivePool(int capacity) { setCapacity(capacity); }

        public static int clampCapacity(int c) {
            return Math.max(1, Math.min(10, c));
        }

        public int capacity() { return capacity; }
        public int size() { return lru.size(); }
        public boolean contains(String uuid) { return lru.containsKey(uuid); }

        public List<String> uuidsOldestFirst() {
            return new ArrayList<>(lru.keySet());
        }

        /** Mark used; returns evicted UUIDs (never includes {@code uuid}). */
        public List<String> touch(String uuid) {
            lru.put(uuid, Boolean.TRUE);
            return trim(uuid);
        }

        public void remove(String uuid) { lru.remove(uuid); }

        /** Change capacity; returns evicted UUIDs beyond the new capacity. */
        public List<String> setCapacity(int c) {
            capacity = clampCapacity(c);
            return trim(null);
        }

        private List<String> trim(String protect) {
            List<String> evicted = new ArrayList<>();
            while (lru.size() > capacity) {
                String eldest = null;
                for (String k : lru.keySet()) {
                    if (!k.equals(protect)) { eldest = k; break; }
                }
                if (eldest == null) break;
                lru.remove(eldest);
                evicted.add(eldest);
            }
            return evicted;
        }
    }

    // ---------------------------------------------------------- proxy isolation
    /**
     * Identity of an env's egress. Two envs with the same key may share the
     * single global ProxyController rule and run in parallel; different
     * keys must never be live at once, because ProxyController is global
     * (not per-WebView) — background accounts with a different proxy are
     * paused (onPause + stopLoading) so their traffic can never egress
     * through the foreground account's proxy.
     */
    public static String proxyKey(Env e) {
        if (e == null || "none".equals(e.proxyType)) return "direct";
        if ("node".equals(e.proxyType) || "singbox-json".equals(e.proxyType)) {
            return e.proxyType + ":" + (e.proxyLink == null ? "" : e.proxyLink.trim());
        }
        return e.proxyType + "://" + e.proxyUser + "@" + e.proxyHost + ":"
                + e.proxyPort + "/" + e.proxyPass;
    }

    public static boolean sameEgress(Env a, Env b) {
        return proxyKey(a).equals(proxyKey(b));
    }

    /** May {@code background} keep running while {@code foreground} is shown? */
    public static boolean canRunInBackground(Env background, Env foreground) {
        return background == foreground || sameEgress(background, foreground);
    }

    // ---------------------------------------------------------- list search / sort / filter
    public static boolean matchesSearch(Env e, String query) {
        if (query == null || query.trim().isEmpty()) return true;
        String q = query.trim().toLowerCase(Locale.ROOT);
        return contains(e.name, q) || contains(e.note, q)
                || contains(e.group, q)
                || contains(e.platformTag, q) || contains(e.timezone, q)
                || contains(e.language, q) || contains(e.model, q)
                || contains(e.homeUrl, q);
    }

    private static boolean contains(String s, String q) {
        return s != null && s.toLowerCase(Locale.ROOT).contains(q);
    }

    /** platformFilter: null/"全部" = all; a preset label; "其他" = non-preset. */
    public static boolean matchesPlatform(Env e, String platformFilter) {
        if (platformFilter == null || platformFilter.isEmpty()
                || "全部".equals(platformFilter)) return true;
        if ("其他".equals(platformFilter)) return !isPresetPlatform(e.platformTag);
        return platformFilter.equalsIgnoreCase(
                e.platformTag == null ? "" : e.platformTag.trim());
    }

    /** groupFilter: null/"全部" = all; "" = ungrouped; else exact label. */
    public static boolean matchesGroup(Env e, String groupFilter) {
        if (groupFilter == null || "全部".equals(groupFilter)) return true;
        String g = e.group == null ? "" : e.group.trim();
        return groupFilter.trim().equals(g);
    }

    /** Distinct user groups with counts, first-seen order. */
    public static Map<String, Integer> groupCounts(List<Env> envs) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Env e : envs) {
            String g = e.group == null ? "" : e.group.trim();
            if (!g.isEmpty()) {
                counts.put(g, counts.containsKey(g) ? counts.get(g) + 1 : 1);
            }
        }
        return counts;
    }

    public static final int SORT_RECENT = 0;
    public static final int SORT_NAME = 1;

    /** Pinned first, then recent-active (or name). Returns a new list. */
    public static List<Env> filterAndSort(List<Env> envs, String query,
                                          String platformFilter, int sortMode) {
        return filterAndSort(envs, query, platformFilter, null, sortMode);
    }

    public static List<Env> filterAndSort(List<Env> envs, String query,
                                          String platformFilter,
                                          String groupFilter, int sortMode) {
        List<Env> out = new ArrayList<>();
        for (Env e : envs) {
            if (matchesSearch(e, query) && matchesPlatform(e, platformFilter)
                    && matchesGroup(e, groupFilter)) out.add(e);
        }
        Collections.sort(out, new Comparator<Env>() {
            @Override public int compare(Env a, Env b) {
                if (a.pinned != b.pinned) return a.pinned ? -1 : 1;
                if (sortMode == SORT_NAME) {
                    return String.CASE_INSENSITIVE_ORDER.compare(
                            a.name == null ? "" : a.name, b.name == null ? "" : b.name);
                }
                long ta = Math.max(a.lastActiveAt, a.updatedAt);
                long tb = Math.max(b.lastActiveAt, b.updatedAt);
                return Long.compare(tb, ta);
            }
        });
        return out;
    }

    /** Per-platform counts for the filter row, presets first then 其他. */
    public static Map<String, Integer> platformCounts(List<Env> envs) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("全部", envs.size());
        for (String[] p : PLATFORM_PRESETS) counts.put(p[0], 0);
        counts.put("其他", 0);
        for (Env e : envs) {
            String key = null;
            for (String[] p : PLATFORM_PRESETS) {
                if (p[0].equalsIgnoreCase(
                        e.platformTag == null ? "" : e.platformTag.trim())) key = p[0];
            }
            counts.put(key == null ? "其他" : key,
                    counts.get(key == null ? "其他" : key) + 1);
        }
        return counts;
    }

    // ---------------------------------------------------------- quota
    /** Effective remaining: explicit, or total-used when both are set; -1 unknown. */
    public static double effectiveRemaining(Env e) {
        if (e.quotaRemaining >= 0) return e.quotaRemaining;
        if (e.quotaTotal >= 0 && e.quotaUsed >= 0) {
            return Math.max(0, e.quotaTotal - e.quotaUsed);
        }
        return -1;
    }

    /** Low-quota warning: at/below user threshold, or under 10% of total. */
    public static boolean quotaLow(Env e) {
        if (!showQuota(e)) return false; // non-AI accounts: no quota UI
        double rem = effectiveRemaining(e);
        if (rem < 0) return false;
        if (e.quotaThreshold >= 0 && rem <= e.quotaThreshold) return true;
        return e.quotaTotal > 0 && rem / e.quotaTotal < 0.10;
    }

    public static String quotaSummary(Env e) {
        double rem = effectiveRemaining(e);
        if (rem < 0 && e.quotaTotal < 0 && e.quotaUsed < 0) return "额度未录入";
        String unit = e.quotaUnit == null || e.quotaUnit.isEmpty() ? "" : e.quotaUnit;
        StringBuilder sb = new StringBuilder("额度 ");
        sb.append(rem < 0 ? "?" : trimNum(rem));
        if (e.quotaTotal >= 0) sb.append(" / ").append(trimNum(e.quotaTotal));
        if (!unit.isEmpty()) sb.append(' ').append(unit);
        if (e.quotaUsed >= 0) sb.append("（已用 ").append(trimNum(e.quotaUsed)).append(')');
        if (quotaLow(e)) sb.append(" ⚠将耗尽");
        return sb.toString();
    }

    static String trimNum(double v) {
        if (v == Math.floor(v) && Math.abs(v) < 1e15) {
            return String.valueOf((long) v);
        }
        return String.valueOf(Math.round(v * 100.0) / 100.0);
    }

    /**
     * Extract a quota number from page text/HTML using the user's rule.
     * Selector (simple subset: #id, .class, tag, tag.class, tag#id) picks
     * an element's inner text from HTML; regex then captures group 1 (or
     * the whole match) from that text — or from the full text when no
     * selector. Without a regex, the first number in the text is used.
     * Returns null when nothing parseable is found. Never invents data.
     */
    public static Double extractQuota(String htmlOrText, String selector, String regex) {
        if (htmlOrText == null) return null;
        String text = htmlOrText;
        if (selector != null && !selector.trim().isEmpty()) {
            text = selectInnerText(htmlOrText, selector.trim());
            if (text == null) return null;
        } else if (looksLikeHtml(htmlOrText)) {
            text = stripTags(htmlOrText);
        }
        if (regex != null && !regex.trim().isEmpty()) {
            try {
                Matcher m = Pattern.compile(regex.trim()).matcher(text);
                if (!m.find()) return null;
                String g = m.groupCount() >= 1 && m.group(1) != null
                        ? m.group(1) : m.group();
                return parseNumber(g);
            } catch (Exception ex) {
                return null;
            }
        }
        Matcher m = Pattern.compile("-?\\d[\\d,]*\\.?\\d*").matcher(text);
        return m.find() ? parseNumber(m.group()) : null;
    }

    /** Parsed Muse Settings->General->Usage panel values. */
    public static class MuseUsage {
        public double usedPct = -1;      // weekly limit used %
        public String resetText = "";    // e.g. 1月6日
        public String extraText = "";    // e.g. 剩余 10 亿个词元
    }

    /**
     * Parse the Muse usage panel text, e.g.
     * "免费版 已使用 0% / 周限额重置时间：1月6日" and
     * "额外的使用额度 已使用 0%（剩余 10 亿个词元）从不过期".
     * First 已使用/used x% is the weekly limit. Returns null if absent.
     * English UI ("used x%", "resets ...") is matched loosely too.
     */
    public static MuseUsage parseMuseUsage(String text) {
        if (text == null) return null;
        Matcher m = Pattern.compile(
                "(?:已使用|used)\\s*(\\d+(?:\\.\\d+)?)\\s*%",
                Pattern.CASE_INSENSITIVE).matcher(text);
        if (!m.find()) return null;
        MuseUsage u = new MuseUsage();
        try {
            u.usedPct = Double.parseDouble(m.group(1));
        } catch (NumberFormatException ex) {
            return null;
        }
        Matcher r = Pattern.compile(
                "(?:周限额重置时间|重置时间|resets?(?:\\s+on)?)[:：]?\\s*"
                        + "([0-9]+月[0-9]+日|(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Sept|Oct|Nov|Dec)[a-z]*\\.?\\s+[0-9]{1,2})",
                Pattern.CASE_INSENSITIVE).matcher(text);
        if (r.find()) u.resetText = r.group(1).trim();
        Matcher x = Pattern.compile(
                "剩余\\s*([0-9]+(?:\\.[0-9]+)?)\\s*亿个词元").matcher(text);
        if (x.find()) u.extraText = "剩余 " + x.group(1) + " 亿个词元";
        return u;
    }

    /**
     * Drop residual reset segments from a stored quota note: a
     * "周限额重置：X" part is kept only when X is a real date
     * (M月D日 or English month + day); fragments like "for" from
     * older loose parsing are removed instead of displayed.
     */
    public static String cleanQuotaNote(String note) {
        if (note == null) return "";
        StringBuilder out = new StringBuilder();
        for (String part : note.split("[；;]")) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            Matcher m = Pattern.compile(
                    "^(?:周限额重置|重置)[:：]\\s*(.+)$").matcher(p);
            if (m.matches()) {
                String v = m.group(1).trim();
                boolean date = v.matches("[0-9]+月[0-9]+日.*")
                        || v.matches("(?i)(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug"
                                + "|Sep|Sept|Oct|Nov|Dec)[a-z]*\\.?\\s+[0-9]{1,2}.*");
                if (!date) continue;
            }
            if (out.length() > 0) out.append("；");
            out.append(p);
        }
        return out.toString();
    }

    /** Apply parsed Muse usage: remaining=100-used, total=100, unit %. */
    public static void applyMuseUsage(Env e, MuseUsage u, long nowMs) {
        e.quotaUsed = u.usedPct;
        e.quotaTotal = 100;
        e.quotaRemaining = Math.max(0, 100 - u.usedPct);
        e.quotaUnit = "%";
        StringBuilder note = new StringBuilder();
        if (!u.resetText.isEmpty()) {
            note.append("周限额重置：").append(u.resetText);
            long resetAt = parseMonthDay(u.resetText, nowMs);
            if (resetAt > 0) e.quotaResetAt = resetAt;
        }
        if (!u.extraText.isEmpty()) {
            if (note.length() > 0) note.append("；");
            note.append("额外额度").append(u.extraText);
        }
        if (note.length() > 0) e.quotaNote = note.toString();
        e.quotaUpdatedAt = nowMs;
    }

    /** "1月6日" -> epoch ms of next such date (local), 0 if unparsable. */
    public static long parseMonthDay(String text, long nowMs) {
        Matcher m = Pattern.compile("([0-9]+)月([0-9]+)日").matcher(
                text == null ? "" : text);
        if (!m.find()) return 0;
        try {
            int month = Integer.parseInt(m.group(1));
            int day = Integer.parseInt(m.group(2));
            java.util.Calendar c = java.util.Calendar.getInstance();
            c.setTimeInMillis(nowMs);
            c.set(java.util.Calendar.MONTH, month - 1);
            c.set(java.util.Calendar.DAY_OF_MONTH, day);
            c.set(java.util.Calendar.HOUR_OF_DAY, 0);
            c.set(java.util.Calendar.MINUTE, 0);
            c.set(java.util.Calendar.SECOND, 0);
            c.set(java.util.Calendar.MILLISECOND, 0);
            if (c.getTimeInMillis() < nowMs - 86400000L) {
                c.add(java.util.Calendar.YEAR, 1);
            }
            return c.getTimeInMillis();
        } catch (Exception ex) {
            return 0;
        }
    }

    public static Double parseNumber(String s) {
        if (s == null) return null;
        String t = s.replace(",", "").replace("%", "").trim();
        Matcher m = Pattern.compile("-?\\d+(\\.\\d+)?").matcher(t);
        if (!m.find()) return null;
        try {
            return Double.parseDouble(m.group());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static boolean looksLikeHtml(String s) {
        return s.contains("<") && s.contains(">");
    }

    public static String stripTags(String html) {
        String t = html.replaceAll("(?is)<script.*?</script>", " ");
        t = t.replaceAll("(?is)<style.*?</style>", " ");
        t = t.replaceAll("(?s)<[^>]+>", " ");
        return decodeEntities(t).replaceAll("\\s+", " ").trim();
    }

    private static String decodeEntities(String s) {
        return s.replace("&nbsp;", " ").replace("&amp;", "&")
                .replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'");
    }

    /**
     * Minimal selector support over raw HTML: #id, .class, tag, tag.class,
     * tag#id. Returns the first match's inner text, or null.
     */
    public static String selectInnerText(String html, String selector) {
        String tag = null, id = null, cls = null;
        String sel = selector.trim();
        int hash = sel.indexOf('#');
        int dot = sel.indexOf('.');
        if (hash == 0) id = sel.substring(1);
        else if (dot == 0) cls = sel.substring(1);
        else if (hash > 0) { tag = sel.substring(0, hash); id = sel.substring(hash + 1); }
        else if (dot > 0) { tag = sel.substring(0, dot); cls = sel.substring(dot + 1); }
        else tag = sel;
        if (id != null) id = id.split("[^A-Za-z0-9_-]")[0];
        if (cls != null) cls = cls.split("[^A-Za-z0-9_-]")[0];
        if (tag != null) tag = tag.split("[^A-Za-z0-9-]")[0];

        String tagPat = tag == null || tag.isEmpty() ? "[A-Za-z][A-Za-z0-9-]*"
                : Pattern.quote(tag);
        Pattern open = Pattern.compile("(?is)<(" + tagPat + ")\\b([^>]*)>");
        Matcher m = open.matcher(html);
        while (m.find()) {
            String attrs = m.group(2);
            if (attrs.trim().endsWith("/")) continue; // self-closing
            if (id != null && !attrMatches(attrs, "id", id, false)) continue;
            if (cls != null && !attrMatches(attrs, "class", cls, true)) continue;
            // Inner text up to the matching close tag (nesting-aware).
            String elTag = m.group(1);
            Pattern scan = Pattern.compile(
                    "(?is)<(/?)" + Pattern.quote(elTag) + "\\b[^>]*>");
            Matcher sm = scan.matcher(html);
            sm.region(m.end(), html.length());
            int depth = 1;
            while (sm.find()) {
                if ("/".equals(sm.group(1))) {
                    if (--depth == 0) {
                        return stripTags(html.substring(m.end(), sm.start()));
                    }
                } else if (!sm.group().endsWith("/>")) {
                    depth++;
                }
            }
            return stripTags(html.substring(m.end()));
        }
        return null;
    }

    private static boolean attrMatches(String attrs, String name, String value,
                                       boolean tokenList) {
        Matcher m = Pattern.compile(
                "(?i)" + name + "\\s*=\\s*\"([^\"]*)\"|" + name + "\\s*=\\s*'([^']*)'")
                .matcher(attrs);
        if (!m.find()) return false;
        String v = m.group(1) != null ? m.group(1) : m.group(2);
        if (!tokenList) return value.equals(v);
        for (String t : v.split("\\s+")) if (value.equals(t)) return true;
        return false;
    }

    // ---------------------------------------------------------- page scripts
    private static String jsString(String s) {
        StringBuilder sb = new StringBuilder("'");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '\'': sb.append("\\'"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '<': sb.append("\\x3c"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('\'').toString();
    }

    /**
     * Broadcast fill script: probe the chat input generically (visible
     * textarea / contenteditable / ProseMirror / textbox role, preferring
     * the largest near the bottom — Claude/Gemini/ChatGPT all use one of
     * these), fill the text and fire input events. NEVER clicks send and
     * never presses Enter: the user reviews and sends manually.
     * Evaluates to "filled:<kind>" or "not-found".
     */
    public static String broadcastFillScript(String text) {
        return "(function(){"
                + "var text=" + jsString(text == null ? "" : text) + ";"
                + "function visible(el){var r=el.getBoundingClientRect();"
                + "var st=getComputedStyle(el);"
                + "return r.width>80&&r.height>10&&st.display!=='none'"
                + "&&st.visibility!=='hidden'&&!el.disabled&&!el.readOnly;}"
                + "var cands=[];"
                + "var sels=['textarea','[contenteditable=\"true\"]',"
                + "'[contenteditable=\"\"]','.ProseMirror','[role=\"textbox\"]',"
                + "'input[type=\"text\"]'];"
                + "for(var i=0;i<sels.length;i++){"
                + "var els=document.querySelectorAll(sels[i]);"
                + "for(var j=0;j<els.length;j++){if(visible(els[j]))cands.push(els[j]);}}"
                + "if(!cands.length)return 'not-found';"
                + "cands.sort(function(a,b){var ra=a.getBoundingClientRect(),"
                + "rb=b.getBoundingClientRect();"
                + "var sa=ra.width*Math.min(ra.height,200)+(ra.bottom>innerHeight*0.5?100000:0);"
                + "var sb=rb.width*Math.min(rb.height,200)+(rb.bottom>innerHeight*0.5?100000:0);"
                + "return sb-sa;});"
                + "var el=cands[0];el.focus();"
                + "var kind=el.tagName.toLowerCase();"
                + "if(el.isContentEditable){"
                + "document.execCommand('selectAll',false,null);"
                + "var ok=document.execCommand('insertText',false,text);"
                + "if(!ok){el.textContent=text;}"
                + "kind='contenteditable';"
                + "}else{"
                + "var proto=el.tagName==='TEXTAREA'"
                + "?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;"
                + "var setter=Object.getOwnPropertyDescriptor(proto,'value');"
                + "if(setter&&setter.set)setter.set.call(el,text);else el.value=text;"
                + "}"
                + "el.dispatchEvent(new InputEvent('input',{bubbles:true,"
                + "inputType:'insertText',data:text}));"
                + "el.dispatchEvent(new Event('change',{bubbles:true}));"
                + "return 'filled:'+kind;"
                + "})()";
    }

    /**
     * Quota extract script run inside the account's own WebView after the
     * user-configured quota page loads. Uses the real DOM querySelector
     * (full CSS) when a selector is set, else body text; returns the raw
     * text for {@link #extractQuota} to parse. No platform-internal API.
     */
    public static String quotaExtractScript(String selector) {
        String sel = selector == null ? "" : selector.trim();
        return "(function(){try{"
                + "var sel=" + jsString(sel) + ";"
                + "if(sel){var el=document.querySelector(sel);"
                + "if(!el)return '';"
                + "return (el.innerText||el.textContent||'').trim();}"
                + "return (document.body?document.body.innerText:'')||'';"
                + "}catch(e){return '';}})()";
    }

    // ---------------------------------------------------------- quota auto-fetch
    /**
     * Automatic Muse quota refresh (v0.5.0). After login / page load /
     * switching back to an account, a hidden WebView sharing the SAME
     * profile (cookies) opens muse.ai and navigates Settings -> General
     * by label matching, then reads the Usage panel text. Proxy safety:
     * ProxyController is global, so a fetch may only run while the
     * account's own egress is the applied one; otherwise it queues until
     * that account (or a same-egress account) is foreground. The script
     * only ever clicks elements labelled 设置/Settings or 通用/General —
     * never approval/allow buttons or anything else.
     */
    public static final long QUOTA_AUTO_MIN_INTERVAL_MS = 60_000L;
    public static final long QUOTA_AUTO_FAIL_BACKOFF_MS = 5 * 60_000L;

    public static boolean isMusePlatform(String platformTag) {
        return platformTag != null && "Muse".equalsIgnoreCase(platformTag.trim());
    }

    public static boolean isMuseUrl(String url) {
        if (url == null) return false;
        String u = url.trim().toLowerCase(Locale.ROOT);
        return u.startsWith("https://muse.ai/")
                || u.equals("https://muse.ai")
                || u.startsWith("https://www.muse.ai/");
    }

    /**
     * Login / signup / verification flow URL. While the foreground page
     * is in such a flow, background automation must stay out of the way:
     * the hidden quota WebView loading muse.ai in the same profile in
     * parallel (forced on a brand-new account's first page, since no
     * quota was ever recorded) can disturb the Meta signup session and
     * make the final submit fail; after an edit-save reload the quota
     * attempt was already throttled, so the retry went through.
     * Approval polling likewise must not run on signup pages.
     */
    public static boolean isAuthFlowUrl(String url) {
        if (url == null) return false;
        String u = url.trim().toLowerCase(Locale.ROOT);
        if (!u.startsWith("https://") && !u.startsWith("http://")) return false;
        String rest = u.substring(u.indexOf("://") + 3);
        int slash = rest.indexOf('/');
        String host = slash < 0 ? rest : rest.substring(0, slash);
        String path = slash < 0 ? "/" : rest.substring(slash);
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        if (host.startsWith("auth.") || host.startsWith("accounts.")
                || host.startsWith("login.") || host.startsWith("signup.")) {
            return true;
        }
        String[] markers = {"/login", "/signin", "/sign-in", "/signup",
                "/sign-up", "/register", "/registration", "/auth",
                "/oauth", "/checkpoint", "/challenge", "/verify",
                "/verification", "/birthday", "/complete-account",
                "/create-account", "/account-creation", "/onboarding",
                "/otp", "/two-factor", "/2fa", "/confirm-email",
                "/email-code", "/sms-code", "/verification-code"};
        for (String m : markers) {
            if (path.contains(m)) return true;
        }
        return false;
    }

    /**
     * Page-content probe for auth flows whose URL gives nothing away
     * (Meta "完成账户创建" name/birthday step can live on a plain
     * muse.ai path). Returns 'auth' when a password field or signup /
     * login wording is present, else ''. Read-only.
     */
    public static String authFlowProbeScript() {
        // Structural signals first: the OTP step (输入验证码来注册) lives
        // on a plain muse.ai path with no password field, so the old
        // keyword-only probe missed it and background automation kept
        // running through the code-entry step. Strong phrases require a
        // form control on the page, so a chat merely discussing codes
        // (no inputs) does not freeze automation.
        return "(function(){try{"
            + "if(document.querySelector('input[type=\"password\"]'))return 'auth';"
            + "if(document.querySelector('input[autocomplete=\"one-time-code\"]'))return 'auth';"
            + "if(document.querySelector('input[type=\"email\"]'))return 'auth';"
            + "var singles=document.querySelectorAll('input[maxlength=\"1\"]');"
            + "if(singles.length>=4)return 'auth';"
            + "var hasForm=!!document.querySelector('input,select');"
            + "if(!hasForm)return '';"
            + "var t=(document.body&&document.body.innerText||'').slice(0,4000);"
            + "var kw=['完成账户创建','完成帳戶建立','创建账户','建立帳戶','出生日期',"
            + "'输入验证码','輸入驗證碼','重发验证码','重發驗證碼','记住此设备','記住此裝置',"
            + "'Complete account creation','Create your account','Date of birth',"
            + "'verification code','enter the code','one-time code',"
            + "'confirm your email','check your email',"
            + "'アカウント作成','生年月日','認証コード','계정 만들기','생년월일','인증 코드'];"
            + "var tl=t.toLowerCase();"
            + "for(var i=0;i<kw.length;i++){if(tl.indexOf(kw[i].toLowerCase())>=0)return 'auth';}"
            + "return '';}catch(e){return '';}})()";
    }

    /**
     * Is this account a Muse account for auto quota? Tag OR any known
     * URL on muse.ai. Old accounts created before platform presets have
     * an empty tag (shown as 其他) — requiring the tag meant auto-fetch
     * silently never ran for them (2026-12-30 real-device bug).
     */
    public static boolean isMuseAccount(Env e) {
        if (e == null) return false;
        // Manual hide: no quota UI and no auto-fetch. Manual show on a
        // Muse-tagged account re-enables fetch even if name/home look
        // like mail (user explicitly asked for quota on this account).
        String mode = quotaDisplayMode(e);
        if ("hide".equals(mode)) return false;
        if ("show".equals(mode)) {
            return isMusePlatform(e.platformTag) || isMuseUrl(e.homeUrl)
                    || isMuseUrl(e.lastUrl) || isMuseUrl(e.quotaUrl);
        }
        // Leftover Muse tag on an Outlook/Gmail account: never fetch.
        if (isClearlyNonAiAccount(e)) return false;
        if (isMusePlatform(e.platformTag)) return true;
        return isMuseUrl(e.homeUrl) || isMuseUrl(e.lastUrl)
                || isMuseUrl(e.quotaUrl);
    }

    /** Retry delay after the n-th consecutive failure (1-based). */
    public static long quotaRetryDelayMs(int consecutiveFails) {
        if (consecutiveFails <= 1) return 15_000L;
        if (consecutiveFails == 2) return 30_000L;
        return QUOTA_AUTO_FAIL_BACKOFF_MS;
    }

    /**
     * Due check with short first retries: fail #1 retries after 15s,
     * #2 after 30s, then 5-minute backoff. Force (login/manual) always
     * due. Success path keeps the 60s minimum interval.
     */
    public static boolean quotaAutoDue2(boolean enabled, boolean museAccount,
                                        long nowMs, long lastAttemptAt,
                                        long lastFailedAt, int consecutiveFails,
                                        boolean force) {
        if (!enabled || !museAccount) return false;
        if (force) return true;
        if (lastFailedAt > 0 && lastFailedAt >= lastAttemptAt) {
            return nowMs - lastFailedAt >= quotaRetryDelayMs(consecutiveFails);
        }
        return lastAttemptAt <= 0
                || nowMs - lastAttemptAt >= QUOTA_AUTO_MIN_INTERVAL_MS;
    }

    /** Card status when no quota recorded yet. */
    public static String quotaStatusLabel(Env e, boolean fetching,
                                          boolean autoEnabled) {
        if (fetching) return "额度获取中…";
        if (e != null && e.quotaFetchFailedAt > e.quotaUpdatedAt
                && e.quotaFetchFailedAt > 0) {
            return "额度获取失败 " + new java.text.SimpleDateFormat(
                    "HH:mm", Locale.ROOT)
                    .format(new java.util.Date(e.quotaFetchFailedAt));
        }
        if (isMuseAccount(e) && autoEnabled) return "额度未录入 · 登录后自动获取";
        return "额度未录入";
    }

    /** Diagnostic text hygiene: strip emails, collapse space, truncate. */
    public static String sanitizeDiagText(String s, int maxLen) {
        if (s == null) return "";
        String t = s.replaceAll(
                "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}", "[邮箱]");
        t = t.replaceAll("\\s+", " ").trim();
        if (t.length() > maxLen) t = t.substring(0, maxLen) + "…";
        return t;
    }

    /**
     * Throttle decision. {@code lastAttemptAt} is when a fetch last
     * started, {@code lastFailedAt} the last failure (longer backoff so a
     * broken page layout is not hammered). Login transitions pass
     * {@code force=true} to bypass the 60s interval (but never the
     * failure backoff unless the user explicitly retries).
     */
    public static boolean quotaAutoDue(boolean enabled, String platformTag,
                                       long nowMs, long lastAttemptAt,
                                       long lastFailedAt, boolean force) {
        if (!enabled || !isMusePlatform(platformTag)) return false;
        if (lastFailedAt > 0 && nowMs - lastFailedAt < QUOTA_AUTO_FAIL_BACKOFF_MS
                && lastFailedAt >= lastAttemptAt) {
            return force && nowMs - lastFailedAt >= QUOTA_AUTO_MIN_INTERVAL_MS;
        }
        if (force) return true;
        return lastAttemptAt <= 0
                || nowMs - lastAttemptAt >= QUOTA_AUTO_MIN_INTERVAL_MS;
    }

    /**
     * May a hidden quota fetch for {@code env} run right now? Only when
     * the globally applied egress is exactly this account's egress —
     * otherwise its traffic would leave through another account's proxy.
     */
    public static boolean quotaFetchEgressOk(Env env, String appliedProxyKey) {
        return env != null && appliedProxyKey != null
                && proxyKey(env).equals(appliedProxyKey);
    }

    /** Remaining fraction 0..1, or -1 when quota is not recorded. */
    public static double quotaRemainingFraction(Env e) {
        double rem = effectiveRemaining(e);
        if (rem < 0 || e.quotaTotal <= 0) return -1;
        return Math.max(0, Math.min(1, rem / e.quotaTotal));
    }

    /** Progress-bar colour level: 0 green, 1 yellow, 2 red, -1 unknown. */
    public static int quotaBarLevel(Env e) {
        double f = quotaRemainingFraction(e);
        if (f < 0) return -1;
        if (f < 0.10) return 2;
        if (f < 0.30) return 1;
        return 0;
    }

    /** "额度更新于 19:22" / "额度获取失败 19:22" / "" when never fetched. */
    public static String quotaUpdatedLabel(Env e) {
        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat(
                "HH:mm", Locale.ROOT);
        if (e.quotaFetchFailedAt > e.quotaUpdatedAt && e.quotaFetchFailedAt > 0) {
            return "额度获取失败 " + fmt.format(new java.util.Date(e.quotaFetchFailedAt));
        }
        if (e.quotaUpdatedAt > 0) {
            return "额度更新于 " + fmt.format(new java.util.Date(e.quotaUpdatedAt));
        }
        return "";
    }


    // ---------------------------------------------- quota API direct read
    /**
     * API direct-read route (like 叠号's native protocol): no verified
     * usage endpoint is hardcoded. On first navigation the hidden page
     * sniffs its own same-origin fetch/XHR traffic (read-only wrapper);
     * paths containing usage/subscription/quota/billing/plan/credit/
     * token are recorded (path only, query stripped) with status and
     * response field NAMES for diagnostics. If a response carries usage
     * numbers it is parsed and the path is saved per account; later
     * fetches call that path directly with same-origin fetch and only
     * fall back to whitelist navigation when the API read fails.
     */
    public static boolean isUsageApiPath(String path) {
        if (path == null) return false;
        String p = path.toLowerCase(Locale.ROOT);
        return p.contains("usage") || p.contains("subscription")
                || p.contains("quota") || p.contains("billing")
                || p.contains("plan") || p.contains("credit")
                || p.contains("token");
    }

    /** Strip query/fragment and any email-looking segment from a path. */
    public static String sanitizeApiPath(String url) {
        if (url == null) return "";
        String p = url.trim();
        int q = p.indexOf('?'); if (q >= 0) p = p.substring(0, q);
        int h = p.indexOf('#'); if (h >= 0) p = p.substring(0, h);
        p = p.replaceAll("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}",
                "[邮箱]");
        return p.length() > 120 ? p.substring(0, 120) : p;
    }

    /** Parse usage numbers out of an API JSON body (multi-shape). */
    public static MuseUsage parseMuseUsageJson(String json) {
        if (json == null || json.isEmpty()) return null;
        MuseUsage u = new MuseUsage();
        Double usedPct = jsonNum(json,
                "usedPercent|usagePercent|percentUsed|usedPercentage"
                + "|usagePercentage|used_percent|percent_used");
        if (usedPct == null) {
            Double frac = jsonNum(json,
                    "usedFraction|usageFraction|usedRatio|usageRatio");
            if (frac != null) usedPct = frac <= 1 ? frac * 100 : frac;
        }
        if (usedPct == null) {
            Double remPct = jsonNum(json,
                    "remainingPercent|percentRemaining|remainingPercentage"
                    + "|remaining_percent");
            if (remPct != null) usedPct = 100 - remPct;
        }
        if (usedPct == null) {
            Double used = jsonNum(json,
                    "usedAmount|usedTokens|usedCredits|usedUnits|consumed");
            Double total = jsonNum(json,
                    "totalAmount|totalTokens|totalCredits|totalUnits|limit|quota");
            if (used != null && total != null && total > 0) {
                usedPct = used / total * 100;
            }
        }
        if (usedPct == null || usedPct < 0 || usedPct > 100) return null;
        u.usedPct = usedPct;
        Matcher rm = Pattern.compile(
                "\"(?:resetAt|resetsAt|reset_at|renewsAt|renewalDate"
                + "|periodEnd|expiresAt)\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        if (rm.find()) {
            Matcher dm = Pattern.compile("(\\d{4})-(\\d{2})-(\\d{2})")
                    .matcher(rm.group(1));
            if (dm.find()) {
                u.resetText = Integer.parseInt(dm.group(2)) + "月"
                        + Integer.parseInt(dm.group(3)) + "日";
            }
        }
        if (u.resetText.isEmpty()) {
            Double epoch = jsonNum(json, "resetAt|resetsAt|reset_at|renewsAt");
            if (epoch != null && epoch > 0) {
                long ms = epoch > 1e12 ? epoch.longValue()
                        : (long) (epoch * 1000);
                java.util.Calendar c = java.util.Calendar.getInstance();
                c.setTimeInMillis(ms);
                u.resetText = (c.get(java.util.Calendar.MONTH) + 1) + "月"
                        + c.get(java.util.Calendar.DAY_OF_MONTH) + "日";
            }
        }
        Double extra = jsonNum(json,
                "extraRemaining|extraCredits|creditsRemaining"
                + "|tokensRemaining|bonusRemaining|extraTokens");
        if (extra != null && extra > 0) {
            u.extraText = extra >= 1e8
                    ? "剩余 " + trimApiNum(extra / 1e8) + " 亿个词元"
                    : "剩余 " + trimApiNum(extra) + " 词元";
        }
        return u;
    }

    private static String trimApiNum(double v) {
        if (v == Math.floor(v)) return String.valueOf((long) v);
        return String.format(Locale.ROOT, "%.2f", v)
                .replaceAll("0+$", "").replaceAll("\\.$", "");
    }

    private static Double jsonNum(String json, String keys) {
        Matcher m = Pattern.compile(
                "\"(?:" + keys + ")\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)",
                Pattern.CASE_INSENSITIVE).matcher(json);
        if (!m.find()) return null;
        try {
            return Double.parseDouble(m.group(1));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /**
     * Read-only fetch/XHR sniffer injected into the hidden quota page
     * (document-start). Records same-origin usage-ish requests into
     * window.__qmApiLog [{path,status,keys}] and the last matching
     * response body into window.__qmApiBody/__qmApiPath for parsing.
     * Never alters requests or responses.
     */
    public static String museApiSniffScript() {
        return "(function(){try{if(window.__qmSniff)return 'on';"
        + "window.__qmSniff=1;window.__qmApiLog=[];"
        + "var KW=/(usage|subscription|quota|billing|plan|credit|token)/i;"
        + "function pathOf(u){try{var x=new URL(u,location.href);"
        + "if(x.origin!==location.origin)return null;"
        + "return x.pathname;}catch(e){return null;}}"
        + "function keysOf(t){var ks=[];try{var o=JSON.parse(t);"
        + "(function walk(v,d){if(!v||typeof v!=='object'||d>4)return;"
        + "for(var k in v){if(ks.length<24&&ks.indexOf(k)<0)ks.push(k);"
        + "walk(v[k],d+1);}})(o,0);}catch(e){}return ks;}"
        + "function record(path,status,text){if(!path||!KW.test(path))return;"
        + "var rec={path:path,status:status,keys:keysOf(text||'')};"
        + "window.__qmApiLog.push(rec);"
        + "if(text&&text.length<20000){window.__qmApiBody=text;"
        + "window.__qmApiPath=path;window.__qmApiKeys=rec.keys;}}"
        + "var of=window.fetch;"
        + "if(of){window.fetch=function(){var args=arguments;"
        + "var url=(args[0]&&args[0].url)||args[0];var p=pathOf(url);"
        + "return of.apply(this,args).then(function(r){"
        + "if(p&&KW.test(p)){try{r.clone().text().then(function(t){"
        + "record(p,r.status,t);}).catch(function(){});}catch(e){}}"
        + "return r;});};}"
        + "var oo=XMLHttpRequest.prototype.open;"
        + "var os=XMLHttpRequest.prototype.send;"
        + "XMLHttpRequest.prototype.open=function(m,u){this.__qmPath=pathOf(u);"
        + "return oo.apply(this,arguments);};"
        + "XMLHttpRequest.prototype.send=function(){var x=this;"
        + "if(x.__qmPath&&KW.test(x.__qmPath)){"
        + "x.addEventListener('load',function(){"
        + "try{record(x.__qmPath,x.status,x.responseText);}catch(e){}});}"
        + "return os.apply(this,arguments);};"
        + "return 'on';}catch(e){return 'err';}})()";
    }

    /**
     * Direct same-origin fetch of a previously learned usage API path.
     * Result lands in window.__qmApiResult; the step script picks it up.
     */
    public static String museApiFetchScript(String path) {
        return "(function(){try{window.__qmApiResult=null;"
        + "fetch(" + jsString(path) + ",{credentials:'include',"
        + "headers:{'accept':'application/json'}})"
        + ".then(function(r){return r.text().then(function(t){"
        + "window.__qmApiResult={status:r.status,body:t.slice(0,20000)};});})"
        + ".catch(function(e){window.__qmApiResult={status:0,body:''};});"
        + "return 'started';}catch(e){return 'err';}})()";
    }

    /**
     * One step of the hidden-page navigation state machine.
     * Real-device log (2026-12-30 19:41) proved the muse.ai mobile
     * entry chain is: bottom-nav 更多 -> 设置 -> 通用 -> 使用情况 text,
     * and that the previous icon/avatar fallback clicked unrelated
     * elements （聊天/动态/移除/创建空间…), mutating the user's feed.
     * That fallback is REMOVED. Only whitelist labels are ever clicked,
     * exact-match only （更多 != 更多选项）, in order, each at most once:
     * 更多/More -> 设置/Settings -> 通用/General -> 使用情况/Usage.
     * A blacklist （允许/批准/确认/删除/移除/创建/编辑/发送/购买/升级/
     * 退出… and English equivalents) is checked FIRST. Any step that
     * times out fails silently with diagnostics; nothing else is tried.
     * Returns JSON {s:"usage"|"clicked"|"login"|"notfound"|"error",...};
     * candidate labels are diagnostic only and are NOT clicked.
     */
    public static String museAutoUsageStepScript() {
        return "(function(){try{"
        + "function clean(t){return (t||'').replace(/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}/g,'[邮箱]').replace(/\\s+/g,' ').trim().slice(0,28);}"
        + "function out(o){return JSON.stringify(o);}"
        + "if(window.__qmApiResult){var ar=window.__qmApiResult;"
        + "window.__qmApiResult=null;"
        + "return out({s:'api',path:window.__qmApiDirectPath||'',"
        + "status:ar.status,body:ar.body||'',direct:1});}"
        + "if(window.__qmApiBody){var ab=window.__qmApiBody;"
        + "var ap=window.__qmApiPath||'';var ak=window.__qmApiKeys||[];"
        + "window.__qmApiBody=null;"
        + "return out({s:'api',path:ap,status:200,body:ab,keys:ak});}"
        + "var body=document.body?document.body.innerText:'';"
        + "var hasUsage=/(使用情况|usage|周限额|weekly limit|额外的使用额度)/i.test(body);"
        + "var m=body.match(/(已使用|used)\\s*\\d+(\\.\\d+)?\\s*%/i);"
        + "if(m&&hasUsage){var i=body.indexOf(m[0]);"
        + "return out({s:'usage',text:body.slice(Math.max(0,i-600),i+1800)});}"
        // blacklist first: never click these, whatever else matches
        + "var BLACK=/(允许|批准|确认|删除|移除|创建|编辑|退出|注销|发送|购买|订阅|升级|付款|allow|approve|confirm|delete|remove|create|edit|log ?out|sign ?out|send|subscribe|upgrade|pay)/i;"
        + "function vis(el){var r=el.getBoundingClientRect();var st=getComputedStyle(el);"
        + "return r.width>8&&r.height>8&&st.display!=='none'&&st.visibility!=='hidden'"
        + "&&st.opacity!=='0'&&!el.disabled&&r.bottom>0&&r.top<innerHeight+400;}"
        // separate label fields; exact match against any single field
        + "function fields(el){var f=[];var push=function(v){if(v){v=(''+v).replace(/\\s+/g,' ').trim();if(v)f.push(v);}};"
        + "push(el.innerText);push(el.getAttribute('aria-label'));"
        + "push(el.getAttribute('title'));push(el.getAttribute('alt'));push(el.value);"
        + "var lines=(el.innerText||'').split('\\n');for(var i=0;i<lines.length;i++)push(lines[i]);"
        + "return f;}"
        + "var els=document.querySelectorAll('button,a,[role=button],[role=menuitem],"
        + "[role=tab],[role=link],input[type=button],input[type=submit]');"
        + "var cands=[];"
        + "for(var i=0;i<els.length;i++){var el=els[i];if(!vis(el))continue;"
        + "var f=fields(el);var joined=f.join(' ');"
        + "cands.push({el:el,f:f,t:joined.slice(0,60),r:el.getBoundingClientRect()});}"
        + "var candNames=[];for(var i=0;i<cands.length&&candNames.length<14;i++){"
        + "var n=clean(cands[i].f[0]||cands[i].t);"
        + "if(n&&candNames.indexOf(n)<0)candNames.push(n);}"
        + "window.__qmStep=(window.__qmStep||0)+1;"
        + "window.__qmClicked=window.__qmClicked||{};"
        + "function scrollDown(){try{window.scrollBy(0,innerHeight*0.7);}catch(e){}"
        + "var all=document.querySelectorAll('div,section,main');var n=0;"
        + "for(var i=0;i<all.length&&n<6;i++){var d=all[i];"
        + "if(d.scrollHeight>d.clientHeight+80&&d.clientHeight>120){"
        + "d.scrollTop+=d.clientHeight*0.7;n++;}}}"
        + "if(hasUsage||window.__qmClicked['general'])scrollDown();"
        // whitelist state machine, in order; later stage visible = skip ahead
        + "var stages=["
        + "{k:'more',w:['更多','more'],bottom:true},"
        + "{k:'settings',w:['设置','settings']},"
        + "{k:'general',w:['通用','general']},"
        + "{k:'usage',w:['使用情况','usage']}];"
        + "function findStage(st){var best=null,bestScore=-1;"
        + "for(var i=0;i<cands.length;i++){var c=cands[i];"
        + "if(BLACK.test(c.t))continue;"
        + "var hit=null;for(var j=0;j<c.f.length&&!hit;j++){"
        + "for(var k=0;k<st.w.length;k++){"
        + "if(c.f[j].toLowerCase()===st.w[k]){hit=c.f[j];break;}}}"
        + "if(!hit)continue;"
        + "var score=0;"
        + "if(st.bottom&&c.r.bottom>innerHeight*0.82)score+=2;"
        + "if(c.f[0]&&st.w.indexOf(c.f[0].toLowerCase())>=0)score+=1;"
        + "if(score>bestScore){bestScore=score;best={c:c,label:hit};}}"
        + "return best;}"
        // furthest-along available stage first （通用 visible => no need 更多）
        + "for(var ti=stages.length-1;ti>=0;ti--){var st=stages[ti];"
        + "if(window.__qmClicked[st.k])continue;"
        + "var found=findStage(st);"
        + "if(found){window.__qmClicked[st.k]=1;"
        + "for(var pi=0;pi<ti;pi++)window.__qmClicked[stages[pi].k]=1;"
        + "try{found.c.el.scrollIntoView({block:'center'});}catch(e){}"
        + "found.c.el.click();"
        + "return out({s:'clicked',k:st.k,label:clean(found.label),"
        + "cand:candNames,hasUsage:hasUsage,step:window.__qmStep});}}"
        + "var pw=document.querySelector('input[type=password]');"
        + "if(pw&&vis(pw))return out({s:'login',cand:candNames,step:window.__qmStep});"
        + "return out({s:'notfound',cand:candNames,hasUsage:hasUsage,"
        + "step:window.__qmStep,bodyLen:body.length,"
        + "clicked:Object.keys(window.__qmClicked).join(','),"
        + "apiLog:(window.__qmApiLog||[]).slice(-6)});"
        + "}catch(e){return JSON.stringify({s:'error',msg:String(e).slice(0,80)});}})()";
    }

    /**
     * Foreground watcher: installs a MutationObserver (once per page)
     * that remembers usage-panel text into window.__qmUsage whenever it
     * appears (e.g. the user opens Settings themselves), so the app can
     * pick it up on its poll without rescanning the whole DOM. Read-only:
     * never clicks anything. Evaluates to the remembered text or "".
     */
    public static String museUsageWatchScript() {
        return "(function(){try{"
                + "function scan(){var b=document.body?document.body.innerText:'';"
                + "if(/(已使用|used)\\s*\\d+(\\.\\d+)?\\s*%/i.test(b)"
                + "&&/(周限额|使用情况|usage|weekly|额外的使用额度|extra)/i.test(b))"
                + "window.__qmUsage=b.slice(0,6000);}"
                + "if(!window.__qmWatch){window.__qmWatch=1;scan();"
                + "var t=null;var ob=new MutationObserver(function(){"
                + "if(t)return;t=setTimeout(function(){t=null;scan();},800);});"
                + "if(document.body)ob.observe(document.body,"
                + "{childList:true,subtree:true,characterData:true});}"
                + "return window.__qmUsage||'';"
                + "}catch(e){return '';}})()";
    }

    // ---------------------------------------------------------- approval detection
    /**
     * Approval-card DETECTION + reminder only. This app never auto-clicks,
     * simulates clicks on, or bypasses approval/consent cards — the user
     * always taps Allow/Approve themselves. Detection is a generic probe:
     * a visible button whose label matches a configured keyword AND whose
     * surrounding card/dialog context looks like an approval request.
     */
    public static final String DEFAULT_APPROVAL_KEYWORDS =
            "允许,允許,批准,許可,承認,Allow,Approve,허용";

    private static final String[] APPROVAL_CONTEXT_WORDS = {
        "审批", "審批", "批准", "允许", "允許", "权限", "權限",
        "请求", "請求", "授权", "授權", "确认", "確認", "确认执行",
        "分享资讯", "分享資訊", "分享信息", "需要批准",
        "許可", "承認", "権限", "リクエスト", "要求", "共有", "情報", "承認が必要",
        "허용", "승인", "권한", "요청", "공유",
        "approve", "approval", "permission", "allow", "request", "consent",
    };

    public static List<String> parseKeywords(String keywords) {
        List<String> out = new ArrayList<>();
        if (keywords == null) return out;
        for (String k : keywords.split("[,，;；]")) {
            String t = k.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    /** Pure matcher (unit-tested): button label + nearby context. */
    public static boolean approvalMatches(String buttonText, String contextText,
                                          List<String> keywords) {
        if (buttonText == null || keywords == null || keywords.isEmpty()) return false;
        String btn = buttonText.trim();
        if (btn.isEmpty() || btn.length() > 40) return false;
        boolean keywordHit = false;
        for (String k : keywords) {
            if (btn.equalsIgnoreCase(k) || btn.contains(k)) { keywordHit = true; break; }
        }
        if (!keywordHit) return false;
        // Exact short labels (允许/Allow) are strong enough alone; longer
        // labels need approval-ish context to avoid false positives.
        for (String k : keywords) {
            if (btn.equalsIgnoreCase(k)) return true;
        }
        if (contextText == null) return false;
        String ctx = contextText.toLowerCase(Locale.ROOT);
        for (String w : APPROVAL_CONTEXT_WORDS) {
            if (ctx.contains(w)) return true;
        }
        return false;
    }

    /**
     * Page probe script: returns "approval:<buttonText>" when a suspected
     * approval card is visible, else "". Read-only DOM scan — it does not
     * click, focus, or dispatch events on anything.
     */
    public static String approvalDetectScript(String keywordsCsv) {
        StringBuilder kw = new StringBuilder("[");
        List<String> kws = parseKeywords(keywordsCsv);
        for (int i = 0; i < kws.size(); i++) {
            if (i > 0) kw.append(',');
            kw.append(jsString(kws.get(i)));
        }
        kw.append(']');
        return "(function(){try{"
                + "var rawKws=" + kw + ";"
                + "var syn=[['允许','允許'],['确认','確認'],['授权','授權']];"
                + "var allowGrp=['允许','允許','許可','allow','허용'];"
                + "var approveGrp=['批准','承認','approve','승인'];"
                + "var kws=[];function addKw(v){if(v&&kws.indexOf(v)<0)kws.push(v);}"
                + "for(var i=0;i<rawKws.length;i++){var k=rawKws[i];if(!k)continue;addKw(k);"
                + "for(var s=0;s<syn.length;s++){"
                + "if(k.indexOf(syn[s][0])>=0)addKw(k.split(syn[s][0]).join(syn[s][1]));"
                + "if(k.indexOf(syn[s][1])>=0)addKw(k.split(syn[s][1]).join(syn[s][0]));}"
                + "var kl=k.toLowerCase();"
                + "if(allowGrp.indexOf(kl)>=0)for(var a=0;a<allowGrp.length;a++)addKw(allowGrp[a]);"
                + "if(approveGrp.indexOf(kl)>=0)for(var b=0;b<approveGrp.length;b++)addKw(approveGrp[b]);}"
                + "var neg=['不许','不允許','不允许','不許可','許可しない','拒绝','拒絕','拒否','거부',\"don't allow\",'disallow'];"
                + "var ctxWords=['审批','審批','批准','允许','允許','权限','權限',"
                + "'请求','請求','授权','授權','确认','確認','确认执行','分享资讯','分享資訊','分享信息','需要批准',"
                + "'許可','承認','権限','リクエスト','要求','共有','情報','承認が必要',"
                + "'허용','승인','권한','요청','공유',"
                + "'approve','approval','permission','allow','request','consent'];"
                + "function visible(el){var r=el.getBoundingClientRect();"
                + "var st=getComputedStyle(el);"
                + "return r.width>20&&r.height>10&&st.display!=='none'"
                + "&&st.visibility!=='hidden'&&!el.disabled;}"
                + "var els=document.querySelectorAll("
                + "'button,[role=button],input[type=button],input[type=submit]');"
                + "for(var i=0;i<els.length;i++){var el=els[i];"
                + "if(!visible(el))continue;"
                + "var label=(el.innerText||el.value||el.getAttribute('aria-label')||'')"
                + ".trim();"
                + "if(!label||label.length>40)continue;"
                + "var llow=label.toLowerCase(),bad=false;"
                + "for(var n=0;n<neg.length;n++){if(llow.indexOf(neg[n])>=0){bad=true;break;}}"
                + "if(bad)continue;"
                + "var hit=false,exact=false;"
                + "for(var j=0;j<kws.length;j++){"
                + "if(llow===kws[j].toLowerCase()){hit=true;exact=true;}"
                + "else if(llow.indexOf(kws[j].toLowerCase())>=0)hit=true;}"
                + "if(!hit)continue;"
                + "if(exact)return 'approval:'+label;"
                + "var node=el,ctx='';"
                + "for(var d=0;d<5&&node;d++){node=node.parentElement;"
                + "if(node&&node.innerText){ctx=node.innerText;if(ctx.length>20)break;}}"
                + "var low=ctx.toLowerCase();"
                + "for(var c=0;c<ctxWords.length;c++){"
                + "if(low.indexOf(ctxWords[c])>=0)return 'approval:'+label;}"
                + "}"
                + "return '';"
                + "}catch(e){return '';}})()";
    }

    // ---------------------------------------------------------- Muse auto-approval
    /** Normalize per-account auto-approve override: "on", "off", or "". */
    public static String normalizeAutoApprove(String mode) {
        if (mode == null) return "";
        String m = mode.trim().toLowerCase(Locale.ROOT);
        return ("on".equals(m) || "off".equals(m)) ? m : "";
    }

    /** Whether auto-clicking Allow is active for {@code env} right now. */
    public static boolean effectiveAutoApprove(Env e, boolean globalAutoClick) {
        if (e == null) return false;
        String mode = normalizeAutoApprove(e.autoApprove);
        if ("off".equals(mode)) return false;
        if ("on".equals(mode)) return true;
        return globalAutoClick && isMuseAccount(e);
    }

    /**
     * Muse auto-approval script (opt-in by user). Locates an Allow/Approve
     * button inside an approval card on muse.ai (unless {@code museOnly} is
     * false for testing), excludes notification/permission prompts and
     * negative buttons, supports Simplified/Traditional Chinese, English,
     * Japanese, and Korean, enforces approval context or paired reject button
     * + 3s cooldown, marks the button with {@code data-persona-appr-ts}, and
     * returns JSON {@code {action:"click",label,cx,cy,vw,vh,host,ts,tries}}.
     */
    public static String museAutoApproveScript(String keywordsCsv, boolean museOnly) {
        List<String> kws = parseKeywords(keywordsCsv);
        if (kws.isEmpty()) kws = parseKeywords(DEFAULT_APPROVAL_KEYWORDS);
        StringBuilder kw = new StringBuilder("[");
        for (int i = 0; i < kws.size(); i++) {
            if (i > 0) kw.append(',');
            kw.append(jsString(kws.get(i)));
        }
        kw.append(']');
        return "(function(){try{"
                + "var host=(location.hostname||'').toLowerCase();"
                + "var museOnly=" + (museOnly ? "true" : "false") + ";"
                + "if(museOnly&&!(host==='muse.ai'||host.endsWith('.muse.ai')))"
                + "return JSON.stringify({action:'skip_domain',host:host});"
                + "var rawKws=" + kw + ";"
                + "var syn=[['允许','允許'],['确认','確認'],['授权','授權']];"
                + "var allowGrp=['允许','允許','許可','allow','허용'];"
                + "var approveGrp=['批准','承認','approve','승인'];"
                + "var kws=[];function addKw(v){if(v&&kws.indexOf(v)<0)kws.push(v);}"
                + "for(var i=0;i<rawKws.length;i++){var k=rawKws[i];if(!k)continue;addKw(k);"
                + "for(var s=0;s<syn.length;s++){"
                + "if(k.indexOf(syn[s][0])>=0)addKw(k.split(syn[s][0]).join(syn[s][1]));"
                + "if(k.indexOf(syn[s][1])>=0)addKw(k.split(syn[s][1]).join(syn[s][0]));}"
                + "var kl=k.toLowerCase();"
                + "if(allowGrp.indexOf(kl)>=0)for(var a=0;a<allowGrp.length;a++)addKw(allowGrp[a]);"
                + "if(approveGrp.indexOf(kl)>=0)for(var b=0;b<approveGrp.length;b++)addKw(approveGrp[b]);}"
                + "var excl=['通知','notification','cookie','位置','location','位置情報','위치',"
                + "'麦克风','麥克風','microphone','マイク','마이크',"
                + "'摄像头','攝影機','攝像頭','camera','カメラ','카메라',"
                + "'剪贴板','剪貼簿','剪貼板','clipboard','クリップボード','클립보드'];"
                + "var ctxWords=['审批','審批','批准','允许','允許','权限','權限',"
                + "'请求','請求','授权','授權','确认','確認','分享资讯','分享資訊','分享信息','需要批准',"
                + "'工具','命令','执行','執行',"
                + "'許可','承認','権限','リクエスト','要求','共有','情報','ツール',"
                + "'コマンド','実行','確認','承認が必要',"
                + "'허용','승인','권한','요청','공유','도구','명령','실행','확인',"
                + "'approve','approval','permission','allow','share',"
                + "'request','consent','tool','command','execute','run'];"
                + "var rejWords=['拒绝','拒絕','不允许','不允許','不批准','不同意','取消','否认','否認','驳回','駁回','禁止',"
                + "'拒否','許可しない','不許可','承認しない','キャンセル','ブロック','却下','同意しない',"
                + "'거부','거절','허용 안 함','허용안함','허용하지 않음','취소','차단',"
                + "'deny','decline','reject','cancel','disallow',\"don't allow\",'do not allow','block','refuse'];"
                + "var onceWords=['一次','once','今回のみ','1回のみ','今回だけ','1回だけ','한 번','한번','이번만'];"
                + "var alwaysWords=['一律','always','常に','いつも','항상','모든','永遠','永久'];"
                + "function vis(el){var r=el.getBoundingClientRect();"
                + "if(!r||r.width<20||r.height<14)return false;"
                + "var st=getComputedStyle(el);"
                + "return st.display!=='none'&&st.visibility!=='hidden'"
                + "&&st.opacity!=='0'&&st.pointerEvents!=='none';}"
                + "function dis(el){return !!el.disabled||(el.getAttribute&&el.getAttribute('aria-disabled')==='true');}"
                + "function txt(el){return ((el.innerText||el.textContent||el.value||el.getAttribute('aria-label')||'')+'').trim().replace(/\\s+/g,' ');}"
                + "var SEL='button,[role=button],input[type=button],input[type=submit]';"
                + "var els=[];function collect(root){if(!root||!root.querySelectorAll)return;"
                + "var list=root.querySelectorAll(SEL);for(var li=0;li<list.length;li++){if(els.indexOf(list[li])<0)els.push(list[li]);}"
                + "var all=root.querySelectorAll('*');for(var ai=0;ai<all.length;ai++){if(all[ai].shadowRoot)collect(all[ai].shadowRoot);}}"
                + "collect(document);"
                + "var now=Date.now(),best=null;"
                + "for(var i=0;i<els.length;i++){var el=els[i];"
                + "if(!vis(el)||dis(el))continue;"
                + "var ts=Number((el.dataset&&el.dataset.personaApprTs)||0);"
                + "if(ts&&now-ts<3000)continue;"
                + "var t=txt(el);if(!t||t.length>24)continue;"
                + "var low=t.toLowerCase();"
                + "var bad=false;for(var x=0;x<excl.length;x++){if(low.indexOf(excl[x])>=0){bad=true;break;}}"
                + "if(!bad){for(var rj=0;rj<rejWords.length;rj++){if(low===rejWords[rj]||low.indexOf(rejWords[rj])>=0){bad=true;break;}}}"
                + "if(bad)continue;"
                + "var exact=false,prefix=false,contains=false;"
                + "for(var j=0;j<kws.length;j++){var kl=kws[j].toLowerCase();"
                + "if(low===kl){exact=true;break;}"
                + "if(low.indexOf(kl)===0)prefix=true;"
                + "else if(low.indexOf(kl)>=0)contains=true;}"
                + "if(!exact&&!prefix&&!contains)continue;"
                + "var node=el,ctx='',hasRej=false;"
                + "for(var d=0;d<6&&node;d++){node=node.parentElement||(node.getRootNode&&node.getRootNode().host)||null;if(!node)break;"
                + "var nt=(node.innerText||node.textContent||'').trim();if(nt&&nt.length>ctx.length)ctx=nt;"
                + "var sibs=node.querySelectorAll?node.querySelectorAll(SEL):[];"
                + "if(sibs.length>=2&&sibs.length<=8){"
                + "for(var s=0;s<sibs.length;s++){if(sibs[s]===el||!vis(sibs[s]))continue;"
                + "var stxt=txt(sibs[s]).toLowerCase();"
                + "for(var rw=0;rw<rejWords.length;rw++){"
                + "if(stxt===rejWords[rw]||stxt.indexOf(rejWords[rw])===0||stxt.indexOf(rejWords[rw])>=0){hasRej=true;break;}}"
                + "if(hasRej)break;}}"
                + "if(hasRej&&ctx.length>16)break;}"
                + "var ctxLow=ctx.toLowerCase(),hasCtx=false;"
                + "for(var c=0;c<ctxWords.length;c++){if(ctxLow.indexOf(ctxWords[c])>=0){hasCtx=true;break;}}"
                + "if(!hasRej&&!hasCtx)continue;"
                + "var score=(exact?4:prefix?1:0)+(hasRej?1:0);"
                + "for(var ow=0;ow<onceWords.length;ow++){if(low.indexOf(onceWords[ow])>=0){score+=3;break;}}"
                + "var isAlw=false;for(var aw=0;aw<alwaysWords.length;aw++){if(low.indexOf(alwaysWords[aw])>=0){isAlw=true;break;}}"
                + "if(!isAlw)score+=2;"
                + "if(!best||score>best.score)best={el:el,t:t,score:score};}"
                + "if(!best)return JSON.stringify({action:'none',host:host});"
                + "var el=best.el,t=best.t;"
                + "try{el.scrollIntoView({block:'center',inline:'center',behavior:'instant'});}catch(ex){try{el.scrollIntoView(false);}catch(ex2){}}"
                + "var r=el.getBoundingClientRect();"
                + "if(!r||r.width<=0||r.height<=0)return JSON.stringify({action:'none',host:host});"
                + "var tries=Number((el.dataset&&el.dataset.personaApprTries)||0);"
                + "if(el.dataset){el.dataset.personaApprTs=String(now);el.dataset.personaApprTries=String(tries+1);}"
                + "return JSON.stringify({action:'click',label:t,ts:String(now),tries:tries,"
                + "cx:r.left+r.width/2,cy:r.top+r.height/2,"
                + "vw:window.innerWidth||0,vh:window.innerHeight||0,host:host});"
                + "}catch(e){return JSON.stringify({action:'error'});}})()";
    }

    /** Fallback JS click for background/off-screen WebViews without layout bounds. */
    public static String museAutoApproveFallbackClickScript(String tsToken) {
        return "(function(){try{var els=document.querySelectorAll('[data-persona-appr-ts]');"
                + "var tok=" + jsString(tsToken == null ? "" : tsToken) + ";"
                + "for(var i=0;i<els.length;i++){"
                + "if(!tok||els[i].dataset.personaApprTs===tok){els[i].click();return 'clicked';}}"
                + "return 'missing';}catch(e){return 'err';}})()";
    }
}
