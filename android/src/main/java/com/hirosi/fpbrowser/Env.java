package com.hirosi.fpbrowser;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.UUID;

/**
 * One browser environment ("profile"): a fixed fingerprint identity plus its
 * own proxy/node configuration, bookmarks and visited domains.
 * Pure Java + org.json so it can be unit-tested on a desktop JVM.
 */
public class Env {
    public String uuid;
    public String name;
    public String note = "";
    public long seed;
    public long createdAt;
    public long updatedAt;

    // Device identity (stored explicitly so it never changes unless regenerated)
    public String brand;
    public String model;
    public String androidVersion;   // e.g. "14"
    public String chromeVersion;    // e.g. "131.0.6778.135"
    public String userAgent;
    public String language;         // e.g. "ja-JP"
    public String languages;        // comma separated, e.g. "ja-JP,ja,en-US,en"
    public String timezone;         // e.g. "Asia/Tokyo"
    public int screenWidth;         // CSS pixels reported to pages
    public int screenHeight;
    public double dpr;
    public int hardwareConcurrency;
    public double deviceMemory;     // GB as reported by navigator.deviceMemory
    public String webglVendor;
    public String webglRenderer;
    public int maxTouchPoints = 5;

    // Proxy: type = none | http | https | socks5 | node | singbox-json
    // For node/singbox-json, proxyLink holds the share link or outbound JSON text.
    public String proxyType = "none";
    public String proxyHost = "";
    public int proxyPort = 0;
    public String proxyUser = "";
    public String proxyPass = "";
    public String proxyLink = "";

    public String lastUrl = "";

    // ---- 叠号式 account fields (v0.3.0, sync "account" object) ----
    public String platformTag = "";   // Muse / Gemini / ChatGPT / custom
    public String group = "";         // user-defined group label (free text)
    public String homeUrl = "";       // account home, opened on switch if set
    public boolean pinned = false;
    public long lastActiveAt = 0;
    // Quota board (Muse/Gemini/ChatGPT usage口径): -1 = unset.
    public double quotaRemaining = -1;
    public double quotaUsed = -1;
    public double quotaTotal = -1;
    public String quotaUnit = "%";    // % / tokens / 次 ...
    public long quotaResetAt = 0;
    public String quotaNote = "";
    public long quotaUpdatedAt = 0;
    public long quotaFetchFailedAt = 0; // last auto-fetch failure (0=none)
    public String quotaUrl = "";      // user-configured quota page
    public String quotaSelector = ""; // CSS selector on that page
    public String quotaRegex = "";    // regex, group 1 = number
    public double quotaThreshold = -1; // low-quota warning threshold
    public String quotaApiPath = "";  // learned usage API path (sniffed, no query)
    public String quotaDisplay = "";  // ""=auto, "show"/"hide"=manual override
    /** Approval-card detection (reminder by default; auto-clicks when enabled). */
    public long approvalPendingAt = 0; // when a suspected approval card appeared
    public String approvalPendingText = "";
    public String autoApprove = "";   // ""=follow global, "on"/"off"=override
    public final List<String[]> bookmarks = new ArrayList<>(); // [title, url]
    public final LinkedHashSet<String> visitedDomains = new LinkedHashSet<>();

    // Transient, not persisted in env list (only in export when collected)
    public transient List<String[]> exportCookies; // [url, cookieHeader]

    public Env() {}

    // ---------------------------------------------------------------- templates
    // Deliberately NOT the user's real device (OnePlus Ace 2 Pro / PJA110):
    // environments must not all look like the same physical phone.
    private static final Object[][] DEVICES = {
        // brand, model, screenW(css), screenH(css), dpr, cores, memGB, webglVendor, webglRenderer
        {"Google", "Pixel 8",        412, 915, 2.625, 8, 8, "Google Inc. (ARM)", "ANGLE (ARM, Mali-G715, OpenGL ES 3.2)"},
        {"Google", "Pixel 8 Pro",    448, 998, 2.25,  8, 8, "Google Inc. (ARM)", "ANGLE (ARM, Mali-G715, OpenGL ES 3.2)"},
        {"Google", "Pixel 7",        412, 915, 2.625, 8, 8, "Google Inc. (ARM)", "ANGLE (ARM, Mali-G710, OpenGL ES 3.2)"},
        {"Google", "Pixel 7a",       412, 915, 2.625, 8, 8, "Google Inc. (ARM)", "ANGLE (ARM, Mali-G710, OpenGL ES 3.2)"},
        {"samsung", "SM-S911B",      360, 780, 3.0,   8, 8, "Google Inc. (Qualcomm)", "ANGLE (Qualcomm, Adreno (TM) 740, OpenGL ES 3.2)"},
        {"samsung", "SM-S921B",      360, 780, 3.0,   8, 8, "Google Inc. (Qualcomm)", "ANGLE (Qualcomm, Adreno (TM) 750, OpenGL ES 3.2)"},
        {"samsung", "SM-A546B",      384, 832, 2.8125,8, 8, "Google Inc. (ARM)", "ANGLE (ARM, Mali-G68, OpenGL ES 3.2)"},
        {"Xiaomi", "23127PN0CC",     393, 873, 2.75,  8, 8, "Google Inc. (Qualcomm)", "ANGLE (Qualcomm, Adreno (TM) 750, OpenGL ES 3.2)"},
        {"Xiaomi", "2211133C",       393, 873, 2.75,  8, 8, "Google Inc. (Qualcomm)", "ANGLE (Qualcomm, Adreno (TM) 740, OpenGL ES 3.2)"},
        {"OnePlus", "CPH2581",       412, 919, 2.625, 8, 8, "Google Inc. (Qualcomm)", "ANGLE (Qualcomm, Adreno (TM) 750, OpenGL ES 3.2)"},
        {"motorola", "motorola edge 40", 412, 915, 2.625, 8, 8, "Google Inc. (ARM)", "ANGLE (ARM, Mali-G610, OpenGL ES 3.2)"},
        {"Sony", "XQ-DQ54",          360, 800, 3.0,   8, 8, "Google Inc. (Qualcomm)", "ANGLE (Qualcomm, Adreno (TM) 740, OpenGL ES 3.2)"},
    };

    /**
     * Region presets shared with the desktop app (same labels / language /
     * languages / timezone). Applying one aligns timezone + language +
     * languages as a set; the user can still override each field manually.
     * Columns: id, label, language, languages, timezone.
     */
    public static final String[][] REGION_PRESETS = {
        {"us-east",    "美国东部（纽约）",   "en-US", "en-US,en",            "America/New_York"},
        {"us-central", "美国中部（芝加哥）", "en-US", "en-US,en",            "America/Chicago"},
        {"us-west",    "美国西部（洛杉矶）", "en-US", "en-US,en",            "America/Los_Angeles"},
        {"jp",         "日本（东京）",       "ja-JP", "ja-JP,ja,en-US,en",   "Asia/Tokyo"},
        {"sg",         "新加坡",             "en-SG", "en-SG,en,zh-CN,zh",   "Asia/Singapore"},
        {"hk",         "中国香港",           "zh-HK", "zh-HK,zh,en-US,en",   "Asia/Hong_Kong"},
        {"tw",         "中国台湾（台北）",   "zh-TW", "zh-TW,zh,en-US,en",   "Asia/Taipei"},
        {"cn",         "中国大陆（上海）",   "zh-CN", "zh-CN,zh",            "Asia/Shanghai"},
        {"uk",         "英国（伦敦）",       "en-GB", "en-GB,en",            "Europe/London"},
        {"de",         "德国（柏林）",       "de-DE", "de-DE,de,en-US,en",   "Europe/Berlin"},
        {"au",         "澳大利亚（悉尼）",   "en-AU", "en-AU,en",            "Australia/Sydney"},
        {"ca",         "加拿大（多伦多）",   "en-CA", "en-CA,en,fr-CA",      "America/Toronto"},
        {"kr",         "韩国（首尔）",       "ko-KR", "ko-KR,ko,en-US,en",   "Asia/Seoul"},
    };

    /** Common IANA timezones offered in the editor (free text also allowed). */
    public static final String[] COMMON_TIMEZONES = {
        "America/New_York", "America/Chicago", "America/Denver",
        "America/Los_Angeles", "America/Anchorage", "Pacific/Honolulu",
        "America/Toronto", "America/Vancouver", "America/Mexico_City",
        "America/Sao_Paulo", "Europe/London", "Europe/Paris",
        "Europe/Berlin", "Europe/Moscow", "Asia/Dubai", "Asia/Karachi",
        "Asia/Kolkata", "Asia/Bangkok", "Asia/Singapore", "Asia/Shanghai",
        "Asia/Hong_Kong", "Asia/Taipei", "Asia/Tokyo", "Asia/Seoul",
        "Australia/Sydney", "Australia/Perth", "Pacific/Auckland", "UTC",
    };

    /** Common languages offered in the editor (free text also allowed). */
    public static final String[] COMMON_LANGUAGES = {
        "en-US", "en-GB", "en-SG", "en-AU", "en-CA", "ja-JP", "zh-CN",
        "zh-HK", "zh-TW", "ko-KR", "de-DE", "fr-FR", "es-ES", "pt-BR",
        "ru-RU", "ar-AE", "hi-IN", "th-TH", "vi-VN", "id-ID",
    };

    private static final String[] ANDROID_VERSIONS = {"13", "14", "14", "15"};
    private static final String[] CHROME_VERSIONS = {
        "128.0.6613.146", "130.0.6723.103", "131.0.6778.135", "132.0.6834.163", "133.0.6943.137"
    };

    public static Env createRandom(String name) {
        Env e = new Env();
        e.uuid = UUID.randomUUID().toString();
        e.name = name;
        long now = System.currentTimeMillis();
        e.createdAt = now;
        e.updatedAt = now;
        e.regenerateIdentity(new Random());
        AccountLogic.applyPlatformPreset(e, AccountLogic.DEFAULT_PLATFORM);
        e.lastActiveAt = now;
        return e;
    }

    /** Assign a fresh random-but-self-consistent identity. Seed stays with env. */
    public void regenerateIdentity(Random rnd) {
        seed = rnd.nextLong();
        Object[] d = DEVICES[rnd.nextInt(DEVICES.length)];
        brand = (String) d[0];
        model = (String) d[1];
        screenWidth = (Integer) d[2];
        screenHeight = (Integer) d[3];
        dpr = (Double) d[4];
        hardwareConcurrency = (Integer) d[5];
        deviceMemory = ((Integer) d[6]).doubleValue();
        webglVendor = (String) d[7];
        webglRenderer = (String) d[8];
        String[] r = REGION_PRESETS[rnd.nextInt(REGION_PRESETS.length)];
        language = r[2];
        languages = r[3];
        timezone = r[4];
        androidVersion = ANDROID_VERSIONS[rnd.nextInt(ANDROID_VERSIONS.length)];
        chromeVersion = CHROME_VERSIONS[rnd.nextInt(CHROME_VERSIONS.length)];
        maxTouchPoints = 5;
        userAgent = buildUserAgent();
        touch();
    }

    // ------------------------------------------------- custom identity editing
    /** Labels for the device-template picker, e.g. "Google Pixel 8". */
    public static String[] deviceTemplateLabels() {
        String[] labels = new String[DEVICES.length];
        for (int i = 0; i < DEVICES.length; i++) {
            labels[i] = DEVICES[i][0] + " " + DEVICES[i][1];
        }
        return labels;
    }

    /**
     * Apply a device template: brand/model/screen/DPR/CPU/memory/WebGL move
     * as one consistent set and the UA is rebuilt. Seed, language and
     * timezone are untouched. Templates never match the real Ace 2 Pro.
     */
    public void applyDeviceTemplate(int index) {
        Object[] d = DEVICES[Math.max(0, Math.min(index, DEVICES.length - 1))];
        brand = (String) d[0];
        model = (String) d[1];
        screenWidth = (Integer) d[2];
        screenHeight = (Integer) d[3];
        dpr = (Double) d[4];
        hardwareConcurrency = (Integer) d[5];
        deviceMemory = ((Integer) d[6]).doubleValue();
        webglVendor = (String) d[7];
        webglRenderer = (String) d[8];
        maxTouchPoints = 5;
        userAgent = buildUserAgent();
        touch();
    }

    /** Index of the template matching current brand+model, or -1 if custom. */
    public int deviceTemplateIndex() {
        for (int i = 0; i < DEVICES.length; i++) {
            if (DEVICES[i][0].equals(brand) && DEVICES[i][1].equals(model)) return i;
        }
        return -1;
    }

    /** Apply a region preset: timezone + language + languages as one set. */
    public void applyRegionPreset(int index) {
        String[] r = REGION_PRESETS[Math.max(0, Math.min(index, REGION_PRESETS.length - 1))];
        language = r[2];
        languages = r[3];
        timezone = r[4];
        touch();
    }

    /**
     * Apply the environment choices made in the new-account sheet, once, at
     * creation time (before the account ever opens a page). regionIndex /
     * deviceIndex of -1 keep the random identity; empty timezone/language
     * keep whatever the region preset (or random identity) set, non-empty
     * values override individually. Returns an error message when a manual
     * timezone/language is invalid (nothing is applied then), else null.
     */
    public String applyCreateChoices(int regionIndex, String timezone,
                                     String language, int deviceIndex) {
        String tz = timezone == null ? "" : timezone.trim();
        String lang = language == null ? "" : language.trim();
        if (!tz.isEmpty() && !isValidTimezone(tz)) {
            return "时区不合法，请输入 IANA 时区名，如 Asia/Tokyo";
        }
        if (!lang.isEmpty() && !isValidLanguage(lang)) {
            return "语言格式不对，如 ja-JP / en-US / zh-CN";
        }
        if (regionIndex >= 0) applyRegionPreset(regionIndex);
        if (!tz.isEmpty()) this.timezone = tz;
        if (!lang.isEmpty() && !lang.equals(this.language)) {
            this.language = lang;
            this.languages = languagesFor(lang);
        }
        if (deviceIndex >= 0) applyDeviceTemplate(deviceIndex);
        touch();
        return null;
    }

    /**
     * Region preset index hinted by a proxy share-link's node name
     * (fragment), or -1 when unclear. Used only when the user left the
     * region on "random" at creation: a random timezone/language that
     * contradicts the proxy IP's country is a classic signup-rejection
     * signal, while node names usually state their country/city.
     * Only unambiguous single-preset regions are matched.
     */
    public static int regionPresetForLinkHint(String link) {
        if (link == null) return -1;
        String s = link.toLowerCase(Locale.ROOT);
        try {
            s = java.net.URLDecoder.decode(s, "UTF-8");
        } catch (Exception ignored) {}
        String[][] hints = {
            {"jp", "japan", "tokyo", "osaka", "日本", "东京", "東京", "大阪", "🇯🇵"},
            {"sg", "singapore", "新加坡", "🇸🇬"},
            {"hk", "hong kong", "hongkong", "香港", "🇭🇰"},
            {"tw", "taiwan", "taipei", "台湾", "台灣", "台北", "臺北", "🇹🇼"},
            {"kr", "korea", "seoul", "韩国", "韓國", "首尔", "首爾", "🇰🇷"},
            {"uk", "united kingdom", "london", "英国", "英國", "伦敦", "倫敦", "🇬🇧"},
            {"de", "germany", "frankfurt", "berlin", "德国", "德國", "法兰克福", "🇩🇪"},
            {"au", "australia", "sydney", "澳大利亚", "澳洲", "悉尼", "🇦🇺"},
            {"ca", "canada", "toronto", "加拿大", "多伦多", "🇨🇦"},
        };
        for (String[] h : hints) {
            for (int i = 1; i < h.length; i++) {
                if (s.contains(h[i])) {
                    for (int j = 0; j < REGION_PRESETS.length; j++) {
                        if (REGION_PRESETS[j][0].equals(h[0])) return j;
                    }
                }
            }
        }
        return -1;
    }

    /** Index of the preset matching current language+timezone, or -1. */
    public int regionPresetIndex() {
        for (int i = 0; i < REGION_PRESETS.length; i++) {
            if (REGION_PRESETS[i][2].equals(language)
                    && REGION_PRESETS[i][4].equals(timezone)) return i;
        }
        return -1;
    }

    /**
     * Default languages list for a language tag, matching the region presets
     * where applicable (shared口径 with the desktop app).
     */
    public static String languagesFor(String language) {
        if (language == null) return "en-US,en";
        String lang = language.trim();
        for (String[] r : REGION_PRESETS) {
            if (r[2].equalsIgnoreCase(lang)) return r[3];
        }
        String[] parts = lang.split("-");
        String base = parts[0].toLowerCase(Locale.ROOT);
        if (base.equals("en")) return lang + ",en";
        if (parts.length > 1) return lang + "," + base + ",en-US,en";
        return lang + ",en-US,en";
    }

    /** True for a real IANA timezone name (or UTC). */
    public static boolean isValidTimezone(String tz) {
        if (tz == null) return false;
        String t = tz.trim();
        if (t.isEmpty()) return false;
        if (t.equals("UTC") || t.equals("GMT")) return true;
        return ZoneId.getAvailableZoneIds().contains(t);
    }

    /** Loose BCP-47 check: ja-JP, zh-Hant-TW, en, pt-BR ... */
    public static boolean isValidLanguage(String language) {
        return language != null
                && language.trim().matches("[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*");
    }

    /**
     * Soft consistency check between language region and timezone.
     * Returns a warning string, or null when they look aligned / unknown.
     * Never blocks saving — the user may know better (e.g. expat setups).
     */
    public static String consistencyWarning(String language, String timezone) {
        if (language == null || timezone == null) return null;
        String lang = language.trim();
        String tz = timezone.trim();
        String[] expected = expectedTimezones(lang);
        if (expected == null) return null;
        for (String e : expected) {
            if (e.endsWith("/") ? tz.startsWith(e) : tz.equals(e)) return null;
        }
        return "提示：语言 " + lang + " 与时区 " + tz
                + " 地区不一致，网站可能因此怀疑。建议用地区预设成套设置，"
                + "或确认代理 IP 所在地与时区一致。";
    }

    private static String[] expectedTimezones(String lang) {
        String lower = lang.toLowerCase(Locale.ROOT);
        if (lower.startsWith("ja")) return new String[]{"Asia/Tokyo"};
        if (lower.startsWith("ko")) return new String[]{"Asia/Seoul"};
        if (lower.equals("zh-hk")) return new String[]{"Asia/Hong_Kong"};
        if (lower.equals("zh-tw")) return new String[]{"Asia/Taipei"};
        if (lower.equals("zh-cn") || lower.equals("zh"))
            return new String[]{"Asia/Shanghai", "Asia/Chongqing", "Asia/Urumqi"};
        if (lower.equals("en-us"))
            return new String[]{"America/", "Pacific/Honolulu"};
        if (lower.equals("en-gb")) return new String[]{"Europe/London"};
        if (lower.equals("en-sg")) return new String[]{"Asia/Singapore"};
        if (lower.equals("en-au")) return new String[]{"Australia/"};
        if (lower.equals("en-ca")) return new String[]{"America/"};
        if (lower.startsWith("de")) return new String[]{"Europe/Berlin", "Europe/Vienna", "Europe/Zurich"};
        if (lower.startsWith("fr")) return new String[]{"Europe/Paris"};
        if (lower.startsWith("es")) return new String[]{"Europe/Madrid", "America/"};
        if (lower.startsWith("pt-br")) return new String[]{"America/Sao_Paulo", "America/"};
        if (lower.startsWith("ru")) return new String[]{"Europe/Moscow", "Asia/"};
        if (lower.startsWith("th")) return new String[]{"Asia/Bangkok"};
        if (lower.startsWith("vi")) return new String[]{"Asia/Ho_Chi_Minh"};
        if (lower.startsWith("id")) return new String[]{"Asia/Jakarta", "Asia/Makassar", "Asia/Jayapura"};
        if (lower.startsWith("hi")) return new String[]{"Asia/Kolkata"};
        if (lower.startsWith("ar")) return new String[]{"Asia/Dubai", "Asia/Riyadh", "Africa/Cairo"};
        return null;
    }

    /** "130.0.6723.103" -> 130; unparseable -> -1. */
    public static int chromeMajorOf(String version) {
        if (version == null) return -1;
        String v = version.trim();
        int dot = v.indexOf('.');
        try {
            return Integer.parseInt(dot > 0 ? v.substring(0, dot) : v);
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    public static boolean isValidChromeVersion(String version) {
        return version != null
                && version.trim().matches("\\d{2,3}(\\.\\d+){1,3}");
    }

    /**
     * Align chromeVersion (and the UA rebuilt from it) to the real WebView
     * Chrome version. Model / Android version / seed / region stay as the
     * template's. Why: Sec-CH-UA request headers carry the real WebView
     * version and cannot be rewritten, so a template version far from the
     * real one contradicts the headers and detection sites flag it.
     * Returns true if the version actually changed.
     */
    public static boolean isValidAndroidVersion(String version) {
        return version != null && version.trim().matches("\\d{1,2}(\\.\\d+)?");
    }

    public static int androidMajorOf(String version) {
        if (!isValidAndroidVersion(version)) return -1;
        String v = version.trim();
        int dot = v.indexOf('.');
        try { return Integer.parseInt(dot > 0 ? v.substring(0, dot) : v); }
        catch (NumberFormatException ex) { return -1; }
    }

    /**
     * Align androidVersion (UA rebuilt) to the real device release.
     * Why: template Android 13 + current Chrome is an implausible combo
     * risk systems flag (observed: Meta signup rejected until aligned
     * to the real Android 16). Manual edits are never overwritten by
     * this; callers only invoke it for fresh/regenerated identities or
     * from the explicit one-tap button in the editor.
     */
    public boolean alignAndroidVersion(String realVersion) {
        if (!isValidAndroidVersion(realVersion)) return false;
        String v = realVersion.trim();
        if (v.equals(androidVersion)) return false;
        androidVersion = v;
        userAgent = buildUserAgent();
        touch();
        return true;
    }

    public boolean alignChromeVersion(String realVersion) {
        if (!isValidChromeVersion(realVersion)) return false;
        String v = realVersion.trim();
        if (v.equals(chromeVersion)) return false;
        chromeVersion = v;
        userAgent = buildUserAgent();
        touch();
        return true;
    }

    public String buildUserAgent() {
        return "Mozilla/5.0 (Linux; Android " + androidVersion + "; " + model + ")"
                + " AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + chromeVersion
                + " Mobile Safari/537.36";
    }

    public void touch() { updatedAt = System.currentTimeMillis(); }

    public String profileName() { return "env_" + uuid.replace("-", ""); }

    public String summary() {
        String proxy;
        if ("none".equals(proxyType)) proxy = "直连";
        else if ("node".equals(proxyType)) proxy = "节点";
        else if ("singbox-json".equals(proxyType)) proxy = "sing-box JSON";
        else proxy = proxyType.toUpperCase() + " " + proxyHost + ":" + proxyPort;
        return model + " · " + language + " · " + timezone + " · " + proxy;
    }

    public Env copyAsNew(String newName) {
        try {
            Env e = fromJson(toJson(false));
            e.uuid = UUID.randomUUID().toString();
            e.name = newName;
            long now = System.currentTimeMillis();
            e.createdAt = now;
            e.updatedAt = now;
            e.seed = new Random().nextLong(); // clone gets its own noise seed
            e.lastUrl = "";
            e.visitedDomains.clear();
            e.pinned = false;
            e.lastActiveAt = now;
            e.quotaRemaining = -1;
            e.quotaUsed = -1;
            e.quotaUpdatedAt = 0;
            return e;
        } catch (JSONException ex) {
            throw new RuntimeException(ex);
        }
    }

    // ---------------------------------------------------------------- JSON
    public JSONObject toJson(boolean includeCookies) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("uuid", uuid);
        o.put("name", name);
        o.put("note", note);
        o.put("seed", seed);
        o.put("createdAt", createdAt);
        o.put("updatedAt", updatedAt);
        JSONObject id = new JSONObject();
        id.put("brand", brand);
        id.put("model", model);
        id.put("androidVersion", androidVersion);
        id.put("chromeVersion", chromeVersion);
        id.put("userAgent", userAgent);
        id.put("language", language);
        id.put("languages", languages);
        id.put("timezone", timezone);
        id.put("screenWidth", screenWidth);
        id.put("screenHeight", screenHeight);
        id.put("dpr", dpr);
        id.put("hardwareConcurrency", hardwareConcurrency);
        id.put("deviceMemory", deviceMemory);
        id.put("webglVendor", webglVendor);
        id.put("webglRenderer", webglRenderer);
        id.put("maxTouchPoints", maxTouchPoints);
        o.put("identity", id);
        JSONObject p = new JSONObject();
        p.put("type", proxyType);
        p.put("host", proxyHost);
        p.put("port", proxyPort);
        p.put("user", proxyUser);
        p.put("pass", proxyPass);
        p.put("link", proxyLink);
        o.put("proxy", p);
        o.put("lastUrl", lastUrl);
        JSONObject acc = new JSONObject();
        acc.put("platformTag", platformTag);
        acc.put("group", group);
        acc.put("homeUrl", homeUrl);
        acc.put("pinned", pinned);
        acc.put("lastActiveAt", lastActiveAt);
        acc.put("quotaRemaining", quotaRemaining);
        acc.put("quotaUsed", quotaUsed);
        acc.put("quotaTotal", quotaTotal);
        acc.put("quotaUnit", quotaUnit);
        acc.put("quotaResetAt", quotaResetAt);
        acc.put("quotaNote", quotaNote);
        acc.put("quotaUpdatedAt", quotaUpdatedAt);
        acc.put("quotaFetchFailedAt", quotaFetchFailedAt);
        acc.put("quotaUrl", quotaUrl);
        acc.put("quotaSelector", quotaSelector);
        acc.put("quotaRegex", quotaRegex);
        acc.put("quotaThreshold", quotaThreshold);
        acc.put("quotaApiPath", quotaApiPath);
        acc.put("quotaDisplay", quotaDisplay);
        acc.put("approvalPendingAt", approvalPendingAt);
        acc.put("autoApprove", AccountLogic.normalizeAutoApprove(autoApprove));
        o.put("account", acc);
        JSONArray bm = new JSONArray();
        for (String[] b : bookmarks) {
            JSONObject bo = new JSONObject();
            bo.put("title", b[0]);
            bo.put("url", b[1]);
            bm.put(bo);
        }
        o.put("bookmarks", bm);
        JSONArray vd = new JSONArray();
        for (String d : visitedDomains) vd.put(d);
        o.put("visitedDomains", vd);
        if (includeCookies && exportCookies != null) {
            JSONArray ck = new JSONArray();
            for (String[] c : exportCookies) {
                JSONObject co = new JSONObject();
                co.put("url", c[0]);
                co.put("cookie", c[1]);
                ck.put(co);
            }
            o.put("cookies", ck);
        }
        return o;
    }

    public static Env fromJson(JSONObject o) throws JSONException {
        Env e = new Env();
        e.uuid = o.optString("uuid", UUID.randomUUID().toString());
        e.name = o.optString("name", "未命名环境");
        e.note = o.optString("note", "");
        e.seed = o.optLong("seed", 0L);
        e.createdAt = o.optLong("createdAt", System.currentTimeMillis());
        e.updatedAt = o.optLong("updatedAt", e.createdAt);
        JSONObject id = o.optJSONObject("identity");
        if (id != null) {
            e.brand = id.optString("brand", "Google");
            e.model = id.optString("model", "Pixel 8");
            e.androidVersion = id.optString("androidVersion", "14");
            e.chromeVersion = id.optString("chromeVersion", "131.0.6778.135");
            e.userAgent = id.optString("userAgent", "");
            e.language = id.optString("language", "en-US");
            e.languages = id.optString("languages", "en-US,en");
            e.timezone = id.optString("timezone", "America/New_York");
            e.screenWidth = id.optInt("screenWidth", 412);
            e.screenHeight = id.optInt("screenHeight", 915);
            e.dpr = id.optDouble("dpr", 2.625);
            e.hardwareConcurrency = id.optInt("hardwareConcurrency", 8);
            e.deviceMemory = id.optDouble("deviceMemory", 8);
            e.webglVendor = id.optString("webglVendor", "");
            e.webglRenderer = id.optString("webglRenderer", "");
            e.maxTouchPoints = id.optInt("maxTouchPoints", 5);
        } else {
            e.regenerateIdentity(new Random(e.seed == 0 ? System.nanoTime() : e.seed));
        }
        if (e.userAgent == null || e.userAgent.isEmpty()) e.userAgent = e.buildUserAgent();
        JSONObject p = o.optJSONObject("proxy");
        if (p != null) {
            e.proxyType = p.optString("type", "none");
            e.proxyHost = p.optString("host", "");
            e.proxyPort = p.optInt("port", 0);
            e.proxyUser = p.optString("user", "");
            e.proxyPass = p.optString("pass", "");
            e.proxyLink = p.optString("link", "");
        }
        e.lastUrl = o.optString("lastUrl", "");
        JSONObject acc = o.optJSONObject("account");
        if (acc != null) {
            e.platformTag = acc.optString("platformTag", "");
            e.group = acc.optString("group", "");
            e.homeUrl = acc.optString("homeUrl", "");
            e.pinned = acc.optBoolean("pinned", false);
            e.lastActiveAt = acc.optLong("lastActiveAt", 0);
            e.quotaRemaining = acc.optDouble("quotaRemaining", -1);
            e.quotaUsed = acc.optDouble("quotaUsed", -1);
            e.quotaTotal = acc.optDouble("quotaTotal", -1);
            e.quotaUnit = acc.optString("quotaUnit", "%");
            e.quotaResetAt = acc.optLong("quotaResetAt", 0);
            e.quotaNote = acc.optString("quotaNote", "");
            e.quotaUpdatedAt = acc.optLong("quotaUpdatedAt", 0);
            e.quotaFetchFailedAt = acc.optLong("quotaFetchFailedAt", 0);
            e.quotaUrl = acc.optString("quotaUrl", "");
            e.quotaSelector = acc.optString("quotaSelector", "");
            e.quotaRegex = acc.optString("quotaRegex", "");
            e.quotaThreshold = acc.optDouble("quotaThreshold", -1);
            e.quotaApiPath = acc.optString("quotaApiPath", "");
            e.quotaDisplay = acc.optString("quotaDisplay", "");
            e.approvalPendingAt = acc.optLong("approvalPendingAt", 0);
            e.autoApprove = AccountLogic.normalizeAutoApprove(
                    acc.optString("autoApprove", ""));
        }
        JSONArray bm = o.optJSONArray("bookmarks");
        if (bm != null) {
            for (int i = 0; i < bm.length(); i++) {
                JSONObject bo = bm.optJSONObject(i);
                if (bo != null) e.bookmarks.add(new String[]{
                        bo.optString("title", ""), bo.optString("url", "")});
            }
        }
        JSONArray vd = o.optJSONArray("visitedDomains");
        if (vd != null) {
            for (int i = 0; i < vd.length(); i++) e.visitedDomains.add(vd.optString(i));
        }
        JSONArray ck = o.optJSONArray("cookies");
        if (ck != null) {
            e.exportCookies = new ArrayList<>();
            for (int i = 0; i < ck.length(); i++) {
                JSONObject co = ck.optJSONObject(i);
                if (co != null) e.exportCookies.add(new String[]{
                        co.optString("url", ""), co.optString("cookie", "")});
            }
        }
        return e;
    }
}
