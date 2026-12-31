package com.hirosi.fpbrowser;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Exit-IP quality probe for the new/edit account sheets ("测速查 IP").
 *
 * Two explicit modes, chosen by the caller from the form state:
 *   - Proxy mode: callers hand in a local proxy endpoint (127.0.0.1:port,
 *     HTTP CONNECT or SOCKS5) that already forwards through the account's
 *     upstream proxy/node, and every request below goes through it with
 *     the target hostname in the CONNECT/SOCKS handshake, so DNS is
 *     resolved at the exit, not on this device. If the proxy fails, the
 *     probe fails — there is NO direct fallback that would leak the
 *     real IP.
 *   - Direct mode (Endpoint.direct(), only when the account form has no
 *     proxy/node at all): requests go straight from this device, so the
 *     result measures the local egress itself and is labelled as such.
 *     A filled-in proxy/node never silently degrades to this mode.
 *
 * Data sources (all keyless public APIs, one request each per probe,
 * no retries — rate limits are respected, failures degrade gracefully):
 *   - IPPure  https://my.ippure.com/v1/info  (official public API;
 *     fraudScore 0-100, lower = cleaner; isResidential; isBroadcast)
 *   - ip-api  http://ip-api.com/json/        (proxy/hosting/mobile flags)
 *   - ipwho.is https://ipwho.is/             (security proxy/vpn/tor/hosting)
 *   - ipapi.co https://ipapi.co/json/        (geo/ASN cross-check)
 * Unknown fields stay unknown (null) and are shown as such; the purity
 * score is a transparent deduction table over the flags actually returned,
 * never invented. IPPure's own coefficient is shown separately as-is.
 *
 * Pure Java + org.json: unit-tested on a desktop JVM.
 */
public final class IpQuality {
    private IpQuality() {}

    /** One source's view of the exit IP. Null Boolean = source didn't say. */
    public static class Info {
        public String source = "";
        public String ip = "";
        public String country = "";
        public String countryCode = "";
        public String region = "";
        public String city = "";
        public String timezone = "";
        public String isp = "";
        public String org = "";
        public String asn = "";           // e.g. "AS7018"
        public Boolean proxy;             // known proxy/VPN exit
        public Boolean vpn;
        public Boolean tor;
        public Boolean hosting;           // datacenter/hosting
        public Boolean mobile;
        public Boolean residential;       // IPPure isResidential
        public Boolean broadcast;         // IPPure isBroadcast (false = native)
        public Integer fraudScore;        // IPPure coefficient, lower = cleaner

        boolean hasGeo() { return !ip.isEmpty() && !countryCode.isEmpty(); }
    }

    /** Merged multi-source result + derived score/classification. */
    public static class Result {
        public String ip = "";
        public String country = "";
        public String countryCode = "";
        public String region = "";
        public String city = "";
        public String timezone = "";
        public String isp = "";
        public String asn = "";
        public Boolean proxy, vpn, tor, hosting, mobile, residential, broadcast;
        public Integer ippureFraudScore;  // null = IPPure unavailable
        public boolean ippureOk;
        public int sourcesOk;             // sources that answered with geo
        public int sourcesTried;
        public boolean ipMismatch;        // sources saw different exit IPs
        public int score = -1;            // 0-100 purity, higher = cleaner; -1 unknown
        public int risk = -1;             // 100 - score (derived, labelled as such)
        public String type = "unknown";   // residential|mobile|hosting|proxy|unknown
        public final List<String> deductions = new ArrayList<>();
    }

    // ------------------------------------------------------------ parsing
    public static Info parseIppure(String json) throws Exception {
        JSONObject o = new JSONObject(json);
        Info i = new Info();
        i.source = "IPPure";
        i.ip = o.optString("ip");
        i.country = o.optString("country");
        i.countryCode = o.optString("countryCode");
        i.region = o.optString("region");
        i.city = o.optString("city");
        i.timezone = o.optString("timezone");
        i.org = o.optString("asOrganization");
        i.isp = i.org;
        if (o.has("asn") && !o.isNull("asn")) i.asn = "AS" + o.optInt("asn");
        if (o.has("fraudScore") && !o.isNull("fraudScore")) {
            int fs = o.optInt("fraudScore", -1);
            // IPv6 exits get no IPPure score; only trust a 0-100 IPv4 value.
            if (fs >= 0 && fs <= 100 && i.ip.indexOf(':') < 0) i.fraudScore = fs;
        }
        if (o.has("isResidential") && !o.isNull("isResidential")) {
            i.residential = o.optBoolean("isResidential");
            i.hosting = !i.residential;
        }
        if (o.has("isBroadcast") && !o.isNull("isBroadcast")) {
            i.broadcast = o.optBoolean("isBroadcast");
        }
        return i;
    }

    public static Info parseIpApi(String json) throws Exception {
        JSONObject o = new JSONObject(json);
        if (!"success".equals(o.optString("status"))) {
            throw new IOException("ip-api: " + o.optString("message", "fail"));
        }
        Info i = new Info();
        i.source = "ip-api";
        i.ip = o.optString("query");
        i.country = o.optString("country");
        i.countryCode = o.optString("countryCode");
        i.region = o.optString("regionName");
        i.city = o.optString("city");
        i.timezone = o.optString("timezone");
        i.isp = o.optString("isp");
        i.org = o.optString("org");
        String as = o.optString("as");    // "AS7018 AT&T Services, Inc."
        if (as.startsWith("AS")) {
            int sp = as.indexOf(' ');
            i.asn = sp > 0 ? as.substring(0, sp) : as;
            if (i.org.isEmpty() && sp > 0) i.org = as.substring(sp + 1);
        }
        if (o.has("proxy")) i.proxy = o.optBoolean("proxy");
        if (o.has("hosting")) i.hosting = o.optBoolean("hosting");
        if (o.has("mobile")) i.mobile = o.optBoolean("mobile");
        return i;
    }

    public static Info parseIpwho(String json) throws Exception {
        JSONObject o = new JSONObject(json);
        if (o.has("success") && !o.optBoolean("success", true)) {
            throw new IOException("ipwho.is: " + o.optString("message", "fail"));
        }
        Info i = new Info();
        i.source = "ipwho.is";
        i.ip = o.optString("ip");
        i.country = o.optString("country");
        i.countryCode = o.optString("country_code");
        i.region = o.optString("region");
        i.city = o.optString("city");
        JSONObject tz = o.optJSONObject("timezone");
        if (tz != null) i.timezone = tz.optString("id");
        JSONObject conn = o.optJSONObject("connection");
        if (conn != null) {
            i.isp = conn.optString("isp");
            i.org = conn.optString("org");
            if (conn.has("asn") && !conn.isNull("asn")) {
                i.asn = "AS" + conn.optInt("asn");
            }
        }
        JSONObject sec = o.optJSONObject("security");
        if (sec != null) {
            if (sec.has("proxy")) i.proxy = sec.optBoolean("proxy");
            if (sec.has("vpn")) i.vpn = sec.optBoolean("vpn");
            if (sec.has("tor")) i.tor = sec.optBoolean("tor");
            if (sec.has("hosting")) i.hosting = sec.optBoolean("hosting");
        }
        return i;
    }

    public static Info parseIpapiCo(String json) throws Exception {
        JSONObject o = new JSONObject(json);
        if (o.optBoolean("error", false)) {
            throw new IOException("ipapi.co: " + o.optString("reason", "error"));
        }
        Info i = new Info();
        i.source = "ipapi.co";
        i.ip = o.optString("ip");
        i.country = o.optString("country_name");
        i.countryCode = o.optString("country_code");
        i.region = o.optString("region");
        i.city = o.optString("city");
        i.timezone = o.optString("timezone");
        i.org = o.optString("org");
        i.isp = i.org;
        i.asn = o.optString("asn");
        return i;
    }

    // ------------------------------------------------------------ merging
    private static Boolean orFlag(Boolean a, Boolean b) {
        if (Boolean.TRUE.equals(a) || Boolean.TRUE.equals(b)) return Boolean.TRUE;
        if (a != null) return a;
        return b;
    }

    private static String firstNonEmpty(String a, String b) {
        return a == null || a.isEmpty() ? (b == null ? "" : b) : a;
    }

    /**
     * Merge source views (IPPure first when present — its geo/ASN wins)
     * and derive score/type. Deduction table (documented in README):
     *   Tor exit -60 · known proxy -35 · VPN -30 · hosting/datacenter -40
     *   IPPure broadcast IP -10 · sources disagree on exit IP -10
     *   IPPure fraudScore also caps the score at 100-fraudScore+10 so a
     *   dirty IPPure coefficient can't hide behind clean flags elsewhere.
     * No flag data at all -> score stays -1 (unknown), never guessed.
     */
    public static Result merge(List<Info> infos, int sourcesTried) {
        Result r = new Result();
        r.sourcesTried = sourcesTried;
        for (Info i : infos) {
            if (i == null) continue;
            if (i.hasGeo()) r.sourcesOk++;
            if (!i.ip.isEmpty()) {
                if (r.ip.isEmpty()) r.ip = i.ip;
                else if (!r.ip.equals(i.ip)) r.ipMismatch = true;
            }
            r.country = firstNonEmpty(r.country, i.country);
            r.countryCode = firstNonEmpty(r.countryCode, i.countryCode);
            r.region = firstNonEmpty(r.region, i.region);
            r.city = firstNonEmpty(r.city, i.city);
            r.timezone = firstNonEmpty(r.timezone, i.timezone);
            r.isp = firstNonEmpty(r.isp, i.isp);
            r.asn = firstNonEmpty(r.asn, i.asn);
            r.proxy = orFlag(r.proxy, i.proxy);
            r.vpn = orFlag(r.vpn, i.vpn);
            r.tor = orFlag(r.tor, i.tor);
            r.hosting = orFlag(r.hosting, i.hosting);
            r.mobile = orFlag(r.mobile, i.mobile);
            r.residential = orFlag(r.residential, i.residential);
            if (r.broadcast == null) r.broadcast = i.broadcast;
            if ("IPPure".equals(i.source)) {
                r.ippureOk = i.hasGeo() || !i.ip.isEmpty();
                if (i.fraudScore != null) r.ippureFraudScore = i.fraudScore;
            }
        }
        boolean anyFlag = r.proxy != null || r.vpn != null || r.tor != null
                || r.hosting != null || r.mobile != null
                || r.residential != null || r.ippureFraudScore != null;
        if (!anyFlag) return r;
        int score = 100;
        if (Boolean.TRUE.equals(r.tor)) { score -= 60; r.deductions.add("Tor 出口 -60"); }
        if (Boolean.TRUE.equals(r.proxy)) { score -= 35; r.deductions.add("已知代理出口 -35"); }
        if (Boolean.TRUE.equals(r.vpn)) { score -= 30; r.deductions.add("VPN 出口 -30"); }
        if (Boolean.TRUE.equals(r.hosting)) { score -= 40; r.deductions.add("机房/托管 IP -40"); }
        if (Boolean.TRUE.equals(r.broadcast)) { score -= 10; r.deductions.add("广播 IP -10"); }
        if (r.ipMismatch) { score -= 10; r.deductions.add("多源出口 IP 不一致 -10"); }
        if (r.ippureFraudScore != null) {
            int cap = 100 - r.ippureFraudScore + 10;
            if (score > cap) {
                r.deductions.add("IPPure 系数 " + r.ippureFraudScore
                        + " 封顶 " + Math.max(0, cap));
                score = cap;
            }
        }
        r.score = Math.max(0, Math.min(100, score));
        r.risk = 100 - r.score;
        if (Boolean.TRUE.equals(r.mobile)) r.type = "mobile";
        else if (Boolean.TRUE.equals(r.hosting)) r.type = "hosting";
        else if (Boolean.TRUE.equals(r.proxy) || Boolean.TRUE.equals(r.vpn)
                || Boolean.TRUE.equals(r.tor)) r.type = "proxy";
        else if (Boolean.TRUE.equals(r.residential)
                || Boolean.FALSE.equals(r.hosting)) r.type = "residential";
        return r;
    }

    /** Purity band label for a 0-100 score (-1 = unknown). */
    public static String scoreBand(int score) {
        if (score < 0) return "未知";
        if (score >= 90) return "极纯净";
        if (score >= 75) return "纯净";
        if (score >= 55) return "一般";
        if (score >= 35) return "风险";
        return "高风险";
    }

    public static String typeLabel(String type) {
        switch (type == null ? "" : type) {
            case "residential": return "住宅 ISP";
            case "mobile": return "移动网络";
            case "hosting": return "机房 IP";
            case "proxy": return "代理/VPN";
            default: return "类型未知";
        }
    }

    /** Flag emoji from an ISO country code ("" when unknown). */
    public static String flagEmoji(String countryCode) {
        if (countryCode == null || countryCode.length() != 2) return "";
        String cc = countryCode.toUpperCase(Locale.ROOT);
        char a = cc.charAt(0), b = cc.charAt(1);
        if (a < 'A' || a > 'Z' || b < 'A' || b > 'Z') return "";
        return new String(Character.toChars(0x1F1E6 + a - 'A'))
                + new String(Character.toChars(0x1F1E6 + b - 'A'));
    }

    /**
     * Region-preset index (Env.REGION_PRESETS) matching an exit location,
     * or -1 when no preset fits. US/CA split by timezone; others by country.
     */
    public static int regionPresetFor(String countryCode, String timezone) {
        String cc = countryCode == null ? "" : countryCode.toUpperCase(Locale.ROOT);
        String tz = timezone == null ? "" : timezone;
        switch (cc) {
            case "US":
                if (tz.contains("Los_Angeles") || tz.contains("Anchorage")
                        || tz.contains("Honolulu") || tz.contains("Phoenix")) return 2;
                if (tz.contains("Chicago") || tz.contains("Denver")
                        || tz.contains("Boise")) return 1;
                return 0;
            case "JP": return 3;
            case "SG": return 4;
            case "HK": return 5;
            case "TW": return 6;
            case "CN": return 7;
            case "GB": return 8;
            case "DE": return 9;
            case "AU": return 10;
            case "CA": return 11;
            case "KR": return 12;
            default: return -1;
        }
    }

    /**
     * Whether the form's timezone/language already match a region preset
     * (the "exit region vs form" reminder in the result card; shared by
     * the proxy and direct paths). Null/blank form values never match.
     */
    public static boolean regionPresetMatches(int preset, String timezone,
                                              String language) {
        if (preset < 0 || preset >= Env.REGION_PRESETS.length) return false;
        String[] rp = Env.REGION_PRESETS[preset];
        return rp[4].equals(timezone == null ? "" : timezone.trim())
                && rp[2].equals(language == null ? "" : language.trim());
    }

    // ------------------------------------------------------------ probing
    /** Probe path chosen from the account form's proxy state. */
    public static final int MODE_DIRECT = 0;   // no proxy: local egress
    public static final int MODE_PROXY = 1;    // via proxy/node only
    public static final int MODE_INVALID = 2;  // nothing valid to test

    /**
     * Decide direct vs proxy probing. Direct is allowed only when the
     * caller says so (new/edit account forms) AND no proxy/node is set
     * (proxyType "none"/empty). Any filled proxy/node stays MODE_PROXY,
     * so a proxy failure can never fall back to direct; the proxy-pool
     * node test passes allowDirect=false and is unchanged.
     */
    /**
     * Form-level decision: when every proxy field is empty the account is
     * direct, whatever the proxy-type selector happens to show (it can be
     * left on "node"/"http" with blank fields, e.g. after clearing a node).
     * Any filled field keeps proxy mode, so a proxy failure still never
     * falls back to direct. Pool node tests pass allowDirect=false.
     */
    public static int probeMode(Env probe, boolean allowDirect) {
        if (probe == null) return MODE_INVALID;
        boolean empty = isBlank(probe.proxyHost) && isBlank(probe.proxyLink)
                && isBlank(probe.proxyUser) && isBlank(probe.proxyPass)
                && probe.proxyPort <= 0;
        if (empty) return allowDirect ? MODE_DIRECT : MODE_INVALID;
        if (!isBlank(probe.proxyLink)
                && ("none".equals(probe.proxyType)
                    || isBlank(probe.proxyType))) {
            return MODE_PROXY; // pasted link wins over a "direct" selector
        }
        return probeMode(probe.proxyType, allowDirect);
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    public static int probeMode(String proxyType, boolean allowDirect) {
        String t = proxyType == null ? "" : proxyType.trim();
        if (t.isEmpty() || "none".equals(t)) {
            return allowDirect ? MODE_DIRECT : MODE_INVALID;
        }
        switch (t) {
            case "http":
            case "https":
            case "socks5":
            case "node":
            case "singbox-json":
                return MODE_PROXY;
            default:
                return MODE_INVALID;
        }
    }

    /** Strings key labelling the exit node in the result-card chain. */
    public static String exitNodeLabelKey(boolean direct) {
        return direct ? "ip_direct_exit" : "ip_exit_node";
    }

    /** Strings key for the first chain arrow (device -> exit). */
    public static String chainArrowLabelKey(boolean direct) {
        return direct ? "ip_chain_direct" : "ip_chain_proxy";
    }

    // ------------------------------------------------------------ target
    /**
     * Latency-probe target: the platform the exit is tested against.
     * Used to be hard-coded to Muse, so an Outlook/custom account's
     * probe still measured muse.ai (2026-12-31 real-device report).
     * Now the default follows the account (platform tag / home host /
     * clearly-non-AI name) and the form lets the user override it,
     * including a custom domain.
     */
    public static class Target {
        public final String key;    // Muse|gemini|chatgpt|outlook|custom
        public final String label;  // shown in the chain / status line
        public final String host;   // probed on 443 with TLS
        public Target(String key, String label, String host) {
            this.key = key; this.label = label; this.host = host;
        }
        /** "Outlook（outlook.live.com）" / just host for custom. */
        public String display() {
            return label.equals(host) ? host : label + "（" + host + "）";
        }
    }

    /** {key, label, host} presets offered in the target selector. */
    public static final String[][] TARGET_PRESETS = {
        {"Muse", "Muse", "muse.ai"},
        {"gemini", "Gemini", "gemini.google.com"},
        {"chatgpt", "ChatGPT", "chatgpt.com"},
        {"outlook", "Outlook", "outlook.live.com"},
    };

    public static Target presetTarget(String key) {
        for (String[] p : TARGET_PRESETS) {
            if (p[0].equals(key)) return new Target(p[0], p[1], p[2]);
        }
        return null;
    }

    /**
     * Clean a user-typed custom target into a bare hostname: scheme,
     * userinfo, port and path are stripped. Returns "" when what is
     * left is not a plausible hostname (no dot, spaces, bad labels,
     * non-ASCII — TLS SNI needs punycode, we don't guess it).
     */
    public static String sanitizeHost(String raw) {
        String h = AccountLogic.hostOf(raw == null ? "" : raw.trim());
        if (h.isEmpty() || h.length() > 253 || h.indexOf('.') < 0) return "";
        for (String label : h.split("\\.", -1)) {
            if (label.isEmpty() || label.length() > 63
                    || label.startsWith("-") || label.endsWith("-")
                    || !label.matches("[a-z0-9-]+")) {
                return "";
            }
        }
        return h;
    }

    /**
     * Default target for an account form. A clearly non-AI name/home
     * (Outlook, Gmail…) wins over a leftover Muse tag — same rule as
     * quota hiding; then the platform preset; then the home host as a
     * custom target; Muse only as the last resort (proxy-pool test
     * with no account context).
     */
    public static Target defaultTarget(String platformTag, String homeUrl,
                                       String name) {
        String n = name == null ? "" : name.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[\\s\\-_·:：]+", " ").trim();
        if (n.matches("(outlook|hotmail)( 账号| 邮箱| mail| \\d+)?")) {
            return presetTarget("outlook");
        }
        if (n.matches("(gmail|google mail)( 账号| 邮箱| mail| \\d+)?")) {
            return new Target("custom", "Gmail", "mail.google.com");
        }
        String host = AccountLogic.hostOf(homeUrl);
        Target byHost = targetForHost(host);
        if (byHost != null) return byHost;
        String tag = platformTag == null ? "" : platformTag.trim();
        for (String[] p : TARGET_PRESETS) {
            if (p[1].equalsIgnoreCase(tag)) return presetTarget(p[0]);
        }
        if (!host.isEmpty()) {
            String clean = sanitizeHost(host);
            if (!clean.isEmpty()) return new Target("custom", clean, clean);
        }
        return presetTarget("Muse");
    }

    /** Preset target for a known platform/mail host, else null. */
    private static Target targetForHost(String host) {
        if (host == null || host.isEmpty()) return null;
        if (host.equals("muse.ai") || host.endsWith(".muse.ai")) {
            return presetTarget("Muse");
        }
        if (host.equals("gemini.google.com")) return presetTarget("gemini");
        if (host.equals("chatgpt.com") || host.endsWith(".chatgpt.com")
                || host.equals("chat.openai.com")) {
            return presetTarget("chatgpt");
        }
        if (host.equals("outlook.live.com") || host.equals("outlook.com")
                || host.endsWith(".outlook.com") || host.equals("live.com")
                || host.endsWith(".live.com") || host.equals("hotmail.com")
                || host.endsWith(".hotmail.com")) {
            return presetTarget("outlook");
        }
        if (host.equals("mail.google.com") || host.equals("gmail.com")) {
            return new Target("custom", "Gmail", "mail.google.com");
        }
        return null;
    }

    /**
     * Resolve the selector choice: "auto" (or blank) follows the
     * account, a preset key picks that platform, "custom" uses the
     * typed domain. Throws IllegalArgumentException with a user-facing
     * message for an invalid custom domain — before any request runs.
     */
    public static Target resolveTarget(String choice, String customHost,
                                       String platformTag, String homeUrl,
                                       String name) {
        String c = choice == null ? "" : choice.trim().toLowerCase(Locale.ROOT);
        if (c.isEmpty() || c.equals("auto")) {
            return defaultTarget(platformTag, homeUrl, name);
        }
        if (c.equals("custom")) {
            String host = sanitizeHost(customHost);
            if (host.isEmpty()) {
                throw new IllegalArgumentException(
                        "测速目标域名不合法，请输入如 example.com 的域名");
            }
            Target known = targetForHost(host);
            return known != null ? known : new Target("custom", host, host);
        }
        Target preset = presetTarget(c);
        if (preset == null) {
            throw new IllegalArgumentException("未知测速目标：" + choice);
        }
        return preset;
    }

    /** Strings key for the target reachability status line. */
    public static String statusLabelKey(boolean direct, boolean ok) {
        if (direct) return ok ? "ip_status_direct_ok" : "ip_status_direct_fail";
        return ok ? "ip_status_proxy_ok" : "ip_status_proxy_fail";
    }

    /**
     * Where probe requests go: a local proxy endpoint (127.0.0.1:port),
     * or — only via direct() — straight from this device.
     */
    public static class Endpoint {
        public final boolean socks;   // true=SOCKS5, false=HTTP CONNECT
        public final int port;        // local forwarder port (proxy mode)
        public final boolean direct;  // true = no proxy, local egress
        public Endpoint(boolean socks, int port) {
            this(socks, port, false);
        }
        public Endpoint(boolean socks, int port, boolean direct) {
            this.socks = socks;
            this.port = port;
            this.direct = direct;
        }
        /** Direct endpoint: measure this device's own egress. */
        public static Endpoint direct() {
            return new Endpoint(false, 0, true);
        }
    }

    public static class HttpResult {
        public int status;
        public String body = "";
        public long millis;
    }

    /** Build the HTTP request head (unit-tested). */
    public static String buildRequest(String host, String path, boolean absolute) {
        String target = absolute ? "http://" + host + path : path;
        return "GET " + target + " HTTP/1.1\r\n"
                + "Host: " + host + "\r\n"
                + "User-Agent: Mozilla/5.0 (Linux; Android 14) Persona/0.5.3\r\n"
                + "Accept: application/json\r\n"
                + "Connection: close\r\n\r\n";
    }

    /**
     * One HTTP(S) GET via the endpoint. Proxy mode: hostname goes into
     * the CONNECT/SOCKS handshake (remote DNS) and any failure throws —
     * never falls back to direct. Direct mode: plain connection from
     * this device (local DNS), measuring the local egress. TLS SNI/cert
     * check use the real hostname in both modes.
     */
    public static HttpResult get(Endpoint ep, String host, int port,
                                 boolean tls, String path, int timeoutMs)
            throws IOException {
        long t0 = System.currentTimeMillis();
        Socket sock = new Socket();
        try {
            sock.connect(ep.direct
                    ? new InetSocketAddress(host, port)
                    : new InetSocketAddress("127.0.0.1", ep.port), timeoutMs);
            sock.setSoTimeout(timeoutMs);
            sock.setTcpNoDelay(true);
            if (ep.direct) {
                // No handshake: already connected to the target itself.
            } else if (ep.socks) {
                socks5Connect(sock, host, port);
            } else if (tls) {
                OutputStream out = sock.getOutputStream();
                out.write(("CONNECT " + host + ":" + port + " HTTP/1.1\r\n"
                        + "Host: " + host + ":" + port + "\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                String head = LocalProxy.readHead(
                        new BufferedInputStream(sock.getInputStream()));
                if (head == null || !head.contains(" 200")) {
                    throw new IOException("本地转发 CONNECT 失败: "
                            + (head == null ? "无响应" : head.split("\r\n")[0]));
                }
            }
            Socket io = sock;
            if (tls) {
                SSLSocket ssl = (SSLSocket) ((SSLSocketFactory)
                        SSLSocketFactory.getDefault())
                        .createSocket(sock, host, port, true);
                ssl.setSoTimeout(timeoutMs);
                ssl.startHandshake();
                io = ssl;
            }
            OutputStream out = io.getOutputStream();
            out.write(buildRequest(host, path, !ep.direct && !ep.socks && !tls)
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            HttpResult r = readResponse(new BufferedInputStream(io.getInputStream()));
            r.millis = System.currentTimeMillis() - t0;
            return r;
        } finally {
            try { sock.close(); } catch (IOException ignored) {}
        }
    }

    private static void socks5Connect(Socket s, String host, int port)
            throws IOException {
        InputStream in = s.getInputStream();
        OutputStream out = s.getOutputStream();
        out.write(new byte[]{0x05, 0x01, 0x00});
        out.flush();
        byte[] resp = readN(in, 2);
        if (resp[0] != 0x05 || resp[1] != 0x00) {
            throw new IOException("本地 SOCKS5 握手失败");
        }
        byte[] hb = host.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream req = new ByteArrayOutputStream();
        req.write(0x05); req.write(0x01); req.write(0x00);
        req.write(0x03); req.write(hb.length); req.write(hb);
        req.write((port >> 8) & 0xff); req.write(port & 0xff);
        out.write(req.toByteArray());
        out.flush();
        byte[] head = readN(in, 4);
        if (head[1] != 0x00) {
            throw new IOException("SOCKS5 连接目标失败，状态=" + head[1]);
        }
        int atyp = head[3];
        if (atyp == 0x01) readN(in, 6);
        else if (atyp == 0x03) { int len = in.read(); readN(in, len + 2); }
        else if (atyp == 0x04) readN(in, 18);
    }

    private static byte[] readN(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) throw new IOException("连接提前关闭");
            off += r;
        }
        return buf;
    }

    /** Parse an HTTP response (status + body; chunked or content-length). */
    public static HttpResult readResponse(InputStream in) throws IOException {
        String head = LocalProxy.readHead(in);
        if (head == null) throw new IOException("无响应");
        HttpResult r = new HttpResult();
        String[] lines = head.split("\r\n");
        String[] first = lines[0].split(" ");
        r.status = first.length > 1 ? parseIntSafe(first[1]) : 0;
        long contentLength = -1;
        boolean chunked = false;
        for (int i = 1; i < lines.length; i++) {
            String l = lines[i].toLowerCase(Locale.ROOT);
            if (l.startsWith("content-length:")) {
                contentLength = parseLongSafe(l.substring(15).trim());
            } else if (l.startsWith("transfer-encoding:") && l.contains("chunked")) {
                chunked = true;
            }
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        if (chunked) {
            while (true) {
                String sizeLine = readLine(in);
                if (sizeLine == null) break;
                int semi = sizeLine.indexOf(';');
                if (semi >= 0) sizeLine = sizeLine.substring(0, semi);
                int size;
                try { size = Integer.parseInt(sizeLine.trim(), 16); }
                catch (NumberFormatException e) { break; }
                if (size <= 0) { readLine(in); break; }
                int remain = size;
                while (remain > 0) {
                    int n = in.read(buf, 0, Math.min(buf.length, remain));
                    if (n < 0) break;
                    body.write(buf, 0, n);
                    remain -= n;
                }
                readLine(in); // trailing CRLF
                if (body.size() > 512 * 1024) break;
            }
        } else {
            long remain = contentLength;
            int n;
            while ((n = in.read(buf)) != -1) {
                body.write(buf, 0, n);
                if (body.size() > 512 * 1024) break;
                if (remain > 0) {
                    remain -= n;
                    if (remain <= 0) break;
                }
            }
        }
        r.body = new String(body.toByteArray(), StandardCharsets.UTF_8);
        return r;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        boolean any = false;
        while ((c = in.read()) != -1) {
            any = true;
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 8192) break;
        }
        return any ? new String(b.toByteArray(), StandardCharsets.US_ASCII) : null;
    }

    private static int parseIntSafe(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return 0; }
    }

    private static long parseLongSafe(String s) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return -1; }
    }

    /** Full probe outcome: merged quality + target latency. */
    public static class Probe {
        public Result result;
        public boolean direct;            // true = local egress, no proxy
        public Target target = presetTarget("Muse");
        public long targetMillis = -1;    // -1 = target unreachable
        public String targetError = "";
        // Legacy aliases, kept in sync with targetMillis/targetError.
        public long museMillis = -1;
        public String museError = "";
        public final List<String> sourceErrors = new ArrayList<>();
    }

    /** Probe with the default (Muse) target; see probe(ep, ms, target). */
    public static Probe probe(Endpoint ep, int timeoutMs) throws Exception {
        return probe(ep, timeoutMs, presetTarget("Muse"));
    }

    /**
     * Run the probe via ep (proxy endpoint or Endpoint.direct()):
     * IPPure + ip-api + ipwho.is + ipapi.co (one request each, failures
     * recorded and degraded), then a latency check to {@code target}
     * over the same path. Throws only when every source failed.
     */
    public static Probe probe(Endpoint ep, int timeoutMs, Target target)
            throws Exception {
        Probe p = new Probe();
        p.direct = ep.direct;
        if (target != null) p.target = target;
        List<Info> infos = new ArrayList<>();
        int tried = 0;
        // IPPure first: its coefficient/type are the headline numbers.
        tried++;
        try {
            HttpResult h = get(ep, "my.ippure.com", 443, true, "/v1/info", timeoutMs);
            if (h.status == 429) throw new IOException("IPPure 限流（429）");
            if (h.status != 200) throw new IOException("IPPure HTTP " + h.status);
            infos.add(parseIppure(h.body));
        } catch (Exception e) {
            p.sourceErrors.add("IPPure 暂不可用：" + msg(e));
        }
        tried++;
        try {
            HttpResult h = get(ep, "ip-api.com", 80, false,
                    "/json/?fields=status,message,country,countryCode,regionName,"
                            + "city,timezone,isp,org,as,proxy,hosting,mobile,query",
                    timeoutMs);
            if (h.status != 200) throw new IOException("ip-api HTTP " + h.status);
            infos.add(parseIpApi(h.body));
        } catch (Exception e) {
            p.sourceErrors.add("ip-api：" + msg(e));
        }
        tried++;
        try {
            HttpResult h = get(ep, "ipwho.is", 443, true, "/", timeoutMs);
            if (h.status != 200) throw new IOException("ipwho.is HTTP " + h.status);
            infos.add(parseIpwho(h.body));
        } catch (Exception e) {
            p.sourceErrors.add("ipwho.is：" + msg(e));
        }
        tried++;
        try {
            HttpResult h = get(ep, "ipapi.co", 443, true, "/json/", timeoutMs);
            if (h.status == 429) throw new IOException("ipapi.co 限流（429）");
            if (h.status != 200) throw new IOException("ipapi.co HTTP " + h.status);
            infos.add(parseIpapiCo(h.body));
        } catch (Exception e) {
            p.sourceErrors.add("ipapi.co：" + msg(e));
        }
        p.result = merge(infos, tried);
        if (p.result.ip.isEmpty()) {
            throw new IOException((p.direct
                    ? "直连出口无响应（全部数据源失败）："
                    : "代理出口无响应（全部数据源失败）：")
                    + String.join("；", p.sourceErrors));
        }
        try {
            HttpResult h = get(ep, p.target.host, 443, true, "/",
                    timeoutMs);
            p.targetMillis = h.millis; // any HTTP status = reachable
        } catch (Exception e) {
            p.targetError = msg(e);
        }
        p.museMillis = p.targetMillis;
        p.museError = p.targetError;
        return p;
    }

    private static String msg(Exception e) {
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }
}
