package com.hirosi.fpbrowser;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Parse user-pasted cookies for import into an account profile
 * (叠号-style). Two formats:
 *  1. Cookie header string: "name=value; name2=value2"
 *  2. JSON array (EditThisCookie / Cookie-Editor export):
 *     [{"name":..,"value":..,"domain":".example.com","path":"/",
 *       "secure":true,"httpOnly":true,"expirationDate":1234567890}, ...]
 *     Also accepts {"cookies":[...]}.
 * Cookies are login credentials: callers must only store them locally /
 * in encrypted sync, never log values.
 */
public final class CookieImport {
    private CookieImport() {}

    public static class Item {
        public String name = "";
        public String value = "";
        public String domain = "";   // may start with "." for host-wide
        public String path = "/";
        public boolean secure;
        public boolean httpOnly;
        public long expiresAtMs;     // 0 = session cookie

        /** URL to hand to CookieManager.setCookie for this cookie. */
        public String url() {
            String host = domain.startsWith(".") ? domain.substring(1) : domain;
            return (secure ? "https://" : "https://") + host
                    + (path == null || path.isEmpty() ? "/" : path);
        }

        /** Set-Cookie header value for CookieManager.setCookie(url, ...). */
        public String setCookieHeader() {
            StringBuilder sb = new StringBuilder();
            sb.append(name).append('=').append(value);
            if (domain.startsWith(".")) sb.append("; Domain=").append(domain);
            sb.append("; Path=")
                    .append(path == null || path.isEmpty() ? "/" : path);
            if (expiresAtMs > 0) {
                SimpleDateFormat f = new SimpleDateFormat(
                        "EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
                f.setTimeZone(TimeZone.getTimeZone("GMT"));
                sb.append("; Expires=").append(f.format(new Date(expiresAtMs)));
            }
            if (secure) sb.append("; Secure");
            if (httpOnly) sb.append("; HttpOnly");
            return sb.toString();
        }
    }

    /**
     * Parse pasted text. defaultDomain is used for header-string cookies
     * and JSON items without a domain (e.g. the platform domain).
     * Throws IllegalArgumentException with a user-facing message.
     */
    public static List<Item> parse(String text, String defaultDomain) {
        if (text == null || text.trim().isEmpty()) {
            throw new IllegalArgumentException("请先粘贴 Cookie 内容");
        }
        String s = text.trim();
        String def = normalizeDomain(defaultDomain);
        if (s.startsWith("[") || s.startsWith("{")) {
            return parseJson(s, def);
        }
        return parseHeader(s, def);
    }

    public static String normalizeDomain(String domain) {
        if (domain == null) return "";
        String d = domain.trim().toLowerCase(Locale.ROOT);
        if (d.startsWith("https://")) d = d.substring(8);
        if (d.startsWith("http://")) d = d.substring(7);
        int slash = d.indexOf('/');
        if (slash >= 0) d = d.substring(0, slash);
        int colon = d.indexOf(':');
        if (colon >= 0) d = d.substring(0, colon);
        return d;
    }

    private static List<Item> parseHeader(String s, String def) {
        if (def.isEmpty()) {
            throw new IllegalArgumentException(
                    "Cookie 头字符串没有域名信息，请填写域名（如 muse.ai）");
        }
        List<Item> out = new ArrayList<>();
        for (String part : s.split(";")) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            int eq = p.indexOf('=');
            if (eq <= 0) continue; // stray attribute without value
            String name = p.substring(0, eq).trim();
            String value = p.substring(eq + 1).trim();
            if (name.isEmpty() || isAttribute(name)) continue;
            Item it = new Item();
            it.name = name;
            it.value = value;
            it.domain = def;
            it.secure = true;
            out.add(it);
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException(
                    "没解析到 Cookie，应为 name=value; name2=value2 格式");
        }
        return out;
    }

    private static boolean isAttribute(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.equals("path") || n.equals("domain") || n.equals("expires")
                || n.equals("max-age") || n.equals("secure")
                || n.equals("httponly") || n.equals("samesite");
    }

    private static List<Item> parseJson(String s, String def) {
        JSONArray arr;
        try {
            if (s.startsWith("{")) {
                JSONObject o = new JSONObject(s);
                arr = o.optJSONArray("cookies");
                if (arr == null) {
                    // single cookie object
                    arr = new JSONArray();
                    arr.put(o);
                }
            } else {
                arr = new JSONArray(s);
            }
        } catch (Exception e) {
            throw new IllegalArgumentException("JSON 解析失败：" + e.getMessage());
        }
        List<Item> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String name = o.optString("name", "").trim();
            if (name.isEmpty()) continue;
            Item it = new Item();
            it.name = name;
            it.value = o.optString("value", "");
            String domain = normalizeDomain(o.optString("domain", ""));
            it.domain = domain.isEmpty() ? def : domain;
            if (it.domain.isEmpty()) {
                throw new IllegalArgumentException(
                        "第 " + (i + 1) + " 条 Cookie 没有域名，请填写域名");
            }
            it.path = o.optString("path", "/");
            if (it.path.isEmpty()) it.path = "/";
            it.secure = o.optBoolean("secure", true);
            it.httpOnly = o.optBoolean("httpOnly", false);
            double exp = o.optDouble("expirationDate", 0);
            if (exp <= 0) exp = o.optDouble("expires", 0);
            if (exp > 0) {
                // seconds vs milliseconds heuristic
                it.expiresAtMs = exp > 1e12 ? (long) exp : (long) (exp * 1000);
            }
            out.add(it);
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException(
                    "JSON 里没找到 Cookie（需要 name/value/domain 字段）");
        }
        return out;
    }
}
