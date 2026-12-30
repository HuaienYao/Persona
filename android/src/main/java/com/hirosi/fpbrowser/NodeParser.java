package com.hirosi.fpbrowser;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/**
 * Parses proxy share links (vless/vmess/trojan/ss/hysteria2/tuic/anytls/
 * socks/http/https) into a sing-box outbound JSON object, and builds the
 * full sing-box config used by the embedded libbox core.
 * Pure Java + org.json: unit-testable on a desktop JVM.
 */
public final class NodeParser {
    private NodeParser() {}

    public static boolean isNodeLink(String s) {
        if (s == null) return false;
        String t = s.trim().toLowerCase();
        return t.startsWith("vless://") || t.startsWith("vmess://")
                || t.startsWith("trojan://") || t.startsWith("ss://")
                || t.startsWith("hysteria2://") || t.startsWith("hy2://")
                || t.startsWith("tuic://") || t.startsWith("anytls://");
    }

    /** Parse any supported link into a sing-box outbound (tag "proxy"). */
    public static JSONObject parseLink(String link) throws Exception {
        if (link == null) throw new IllegalArgumentException("链接为空");
        String s = link.trim();
        String lower = s.toLowerCase();
        if (lower.startsWith("vmess://")) return parseVmess(s);
        if (lower.startsWith("ss://")) return parseShadowsocks(s);
        URI uri = new URI(s);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        Map<String, String> q = query(uri.getRawQuery());
        String host = uri.getHost();
        int port = uri.getPort();
        if (host == null || port <= 0) throw new IllegalArgumentException("链接缺少服务器地址或端口: " + s);
        String userInfo = uri.getRawUserInfo() == null ? "" : decode(uri.getRawUserInfo());

        switch (scheme) {
            case "vless": {
                JSONObject o = base("vless", host, port);
                o.put("uuid", userInfo);
                String flow = q.get("flow");
                if (flow != null && !flow.isEmpty()) o.put("flow", flow);
                o.put("packet_encoding", "xudp");
                applyTlsAndTransport(o, q, host);
                return o;
            }
            case "trojan": {
                JSONObject o = base("trojan", host, port);
                o.put("password", userInfo);
                if (!q.containsKey("security")) q.put("security", "tls");
                applyTlsAndTransport(o, q, host);
                return o;
            }
            case "hysteria2":
            case "hy2": {
                JSONObject o = base("hysteria2", host, port);
                o.put("password", userInfo);
                JSONObject tls = new JSONObject();
                tls.put("enabled", true);
                tls.put("server_name", firstNonEmpty(q.get("sni"), q.get("peer"), host));
                if (truthy(q.get("insecure")) || truthy(q.get("allowInsecure"))) tls.put("insecure", true);
                if (q.containsKey("alpn")) tls.put("alpn", new JSONArray(q.get("alpn").split(",")));
                o.put("tls", tls);
                String obfs = q.get("obfs");
                if (obfs != null && !obfs.isEmpty()) {
                    JSONObject ob = new JSONObject();
                    ob.put("type", obfs);
                    ob.put("password", firstNonEmpty(q.get("obfs-password"), q.get("obfsPassword"), ""));
                    o.put("obfs", ob);
                }
                if (q.containsKey("upmbps")) o.put("up_mbps", parseInt(q.get("upmbps"), 0));
                if (q.containsKey("downmbps")) o.put("down_mbps", parseInt(q.get("downmbps"), 0));
                return o;
            }
            case "tuic": {
                JSONObject o = base("tuic", host, port);
                String[] up = splitUserPass(userInfo);
                o.put("uuid", up[0]);
                o.put("password", up[1]);
                o.put("congestion_control", firstNonEmpty(q.get("congestion_control"), q.get("congestionControl"), "bbr"));
                o.put("udp_relay_mode", firstNonEmpty(q.get("udp_relay_mode"), q.get("udpRelayMode"), "native"));
                JSONObject tls = new JSONObject();
                tls.put("enabled", true);
                tls.put("server_name", firstNonEmpty(q.get("sni"), host));
                String alpn = firstNonEmpty(q.get("alpn"), "h3");
                tls.put("alpn", new JSONArray(alpn.split(",")));
                if (truthy(q.get("insecure")) || truthy(q.get("allow_insecure"))) tls.put("insecure", true);
                o.put("tls", tls);
                return o;
            }
            case "anytls": {
                JSONObject o = base("anytls", host, port);
                o.put("password", userInfo);
                JSONObject tls = new JSONObject();
                tls.put("enabled", true);
                tls.put("server_name", firstNonEmpty(q.get("sni"), q.get("peer"), host));
                if (truthy(q.get("insecure")) || truthy(q.get("allowInsecure"))) tls.put("insecure", true);
                if (q.containsKey("alpn")) tls.put("alpn", new JSONArray(q.get("alpn").split(",")));
                o.put("tls", tls);
                return o;
            }
            case "socks":
            case "socks5": {
                JSONObject o = base("socks", host, port);
                o.put("version", "5");
                String[] up = splitUserPass(userInfo);
                if (!up[0].isEmpty()) o.put("username", up[0]);
                if (!up[1].isEmpty()) o.put("password", up[1]);
                return o;
            }
            case "http":
            case "https": {
                JSONObject o = base("http", host, port);
                String[] up = splitUserPass(userInfo);
                if (!up[0].isEmpty()) o.put("username", up[0]);
                if (!up[1].isEmpty()) o.put("password", up[1]);
                if ("https".equals(scheme)) {
                    JSONObject tls = new JSONObject();
                    tls.put("enabled", true);
                    tls.put("server_name", firstNonEmpty(q.get("sni"), host));
                    if (truthy(q.get("insecure"))) tls.put("insecure", true);
                    o.put("tls", tls);
                }
                return o;
            }
            default:
                throw new IllegalArgumentException("不支持的链接类型: " + scheme);
        }
    }

    private static JSONObject parseVmess(String s) throws Exception {
        String b64 = s.substring("vmess://".length()).trim();
        int hash = b64.indexOf('#');
        if (hash >= 0) b64 = b64.substring(0, hash);
        String json = new String(base64DecodeLoose(b64), StandardCharsets.UTF_8);
        JSONObject v = new JSONObject(json);
        String host = v.optString("add");
        int port = v.optInt("port", 0);
        if (host.isEmpty() || port <= 0) throw new IllegalArgumentException("vmess 链接缺少地址/端口");
        JSONObject o = base("vmess", host, port);
        o.put("uuid", v.optString("id"));
        o.put("security", firstNonEmpty(v.optString("scy"), "auto"));
        o.put("alter_id", v.optInt("aid", 0));
        Map<String, String> q = new HashMap<>();
        String net = firstNonEmpty(v.optString("net"), "tcp");
        q.put("type", net);
        if (!v.optString("host").isEmpty()) q.put("host", v.optString("host"));
        if (!v.optString("path").isEmpty()) q.put("path", v.optString("path"));
        if ("tls".equalsIgnoreCase(v.optString("tls"))) q.put("security", "tls");
        if (!v.optString("sni").isEmpty()) q.put("sni", v.optString("sni"));
        if (!v.optString("alpn").isEmpty()) q.put("alpn", v.optString("alpn"));
        if (!v.optString("fp").isEmpty()) q.put("fp", v.optString("fp"));
        if ("grpc".equals(net) && !v.optString("path").isEmpty()) q.put("serviceName", v.optString("path"));
        applyTlsAndTransport(o, q, host);
        return o;
    }

    private static JSONObject parseShadowsocks(String s) throws Exception {
        String body = s.substring("ss://".length());
        int hash = body.indexOf('#');
        if (hash >= 0) body = body.substring(0, hash);
        String queryPart = "";
        int qi = body.indexOf('?');
        if (qi >= 0) {
            queryPart = body.substring(qi + 1);
            body = body.substring(0, qi);
        }
        String method, password, host;
        int port;
        int at = body.lastIndexOf('@');
        if (at >= 0) {
            String userPart = body.substring(0, at);
            String hostPart = body.substring(at + 1);
            String decoded;
            if (userPart.contains(":")) {
                decoded = decode(userPart);
            } else {
                decoded = new String(base64DecodeLoose(userPart), StandardCharsets.UTF_8);
            }
            int colon = decoded.indexOf(':');
            if (colon < 0) throw new IllegalArgumentException("ss 链接格式不正确");
            method = decoded.substring(0, colon);
            password = decoded.substring(colon + 1);
            int pc = hostPart.lastIndexOf(':');
            host = stripBrackets(hostPart.substring(0, pc));
            port = Integer.parseInt(hostPart.substring(pc + 1));
        } else {
            String decoded = new String(base64DecodeLoose(body), StandardCharsets.UTF_8);
            // method:password@host:port
            int at2 = decoded.lastIndexOf('@');
            int colon = decoded.indexOf(':');
            int pc = decoded.lastIndexOf(':');
            method = decoded.substring(0, colon);
            password = decoded.substring(colon + 1, at2);
            host = stripBrackets(decoded.substring(at2 + 1, pc));
            port = Integer.parseInt(decoded.substring(pc + 1));
        }
        JSONObject o = base("shadowsocks", host, port);
        o.put("method", method);
        o.put("password", password);
        Map<String, String> q = query(queryPart);
        String plugin = q.get("plugin");
        if (plugin != null && !plugin.isEmpty()) {
            int semi = plugin.indexOf(';');
            if (semi >= 0) {
                o.put("plugin", plugin.substring(0, semi));
                o.put("plugin_opts", plugin.substring(semi + 1));
            } else {
                o.put("plugin", plugin);
            }
        }
        return o;
    }

    /** TLS (incl. REALITY) + transport (ws/grpc/http/httpupgrade) from query params. */
    private static void applyTlsAndTransport(JSONObject o, Map<String, String> q, String host)
            throws JSONException {
        String security = firstNonEmpty(q.get("security"), "");
        if ("tls".equalsIgnoreCase(security) || "reality".equalsIgnoreCase(security)) {
            JSONObject tls = new JSONObject();
            tls.put("enabled", true);
            tls.put("server_name", firstNonEmpty(q.get("sni"), q.get("peer"), q.get("host"), host));
            if (truthy(q.get("allowInsecure")) || truthy(q.get("insecure"))) tls.put("insecure", true);
            if (q.containsKey("alpn")) tls.put("alpn", new JSONArray(q.get("alpn").split(",")));
            JSONObject utls = new JSONObject();
            utls.put("enabled", true);
            utls.put("fingerprint", firstNonEmpty(q.get("fp"), "chrome"));
            tls.put("utls", utls);
            if ("reality".equalsIgnoreCase(security)) {
                JSONObject reality = new JSONObject();
                reality.put("enabled", true);
                reality.put("public_key", firstNonEmpty(q.get("pbk"), ""));
                reality.put("short_id", firstNonEmpty(q.get("sid"), ""));
                tls.put("reality", reality);
            }
            o.put("tls", tls);
        }
        String type = firstNonEmpty(q.get("type"), q.get("net"), "tcp").toLowerCase();
        switch (type) {
            case "ws": {
                JSONObject t = new JSONObject();
                t.put("type", "ws");
                t.put("path", firstNonEmpty(q.get("path"), "/"));
                String h = q.get("host");
                if (h != null && !h.isEmpty()) {
                    JSONObject headers = new JSONObject();
                    headers.put("Host", h);
                    t.put("headers", headers);
                }
                o.put("transport", t);
                break;
            }
            case "grpc": {
                JSONObject t = new JSONObject();
                t.put("type", "grpc");
                t.put("service_name", firstNonEmpty(q.get("serviceName"), q.get("path"), ""));
                o.put("transport", t);
                break;
            }
            case "http":
            case "h2": {
                JSONObject t = new JSONObject();
                t.put("type", "http");
                String h = q.get("host");
                if (h != null && !h.isEmpty()) t.put("host", new JSONArray(h.split(",")));
                t.put("path", firstNonEmpty(q.get("path"), "/"));
                o.put("transport", t);
                break;
            }
            case "httpupgrade": {
                JSONObject t = new JSONObject();
                t.put("type", "httpupgrade");
                String h = q.get("host");
                if (h != null && !h.isEmpty()) t.put("host", h);
                t.put("path", firstNonEmpty(q.get("path"), "/"));
                o.put("transport", t);
                break;
            }
            default:
                // tcp / raw: no transport object
                break;
        }
    }

    /**
     * Accept a pasted sing-box outbound object, or a full config (first usable
     * outbound is extracted). Returns outbound with tag forced to "proxy".
     */
    public static JSONObject parseSingBoxJson(String text) throws Exception {
        JSONObject root = new JSONObject(text.trim());
        JSONObject outbound = null;
        if (root.has("outbounds")) {
            JSONArray arr = root.getJSONArray("outbounds");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject c = arr.optJSONObject(i);
                if (c == null) continue;
                String t = c.optString("type");
                if ("direct".equals(t) || "block".equals(t) || "dns".equals(t)) continue;
                outbound = c;
                break;
            }
            if (outbound == null) throw new IllegalArgumentException("JSON 里没有可用的 outbound");
        } else if (root.has("type")) {
            outbound = root;
        } else {
            throw new IllegalArgumentException("不是 sing-box outbound / 配置 JSON");
        }
        outbound.put("tag", "proxy");
        return outbound;
    }

    /** Outbound for an environment, or null for direct / local-forward types. */
    public static JSONObject outboundForEnv(Env e) throws Exception {
        if ("node".equals(e.proxyType)) return parseLink(e.proxyLink);
        if ("singbox-json".equals(e.proxyType)) return parseSingBoxJson(e.proxyLink);
        return null;
    }

    /** Full sing-box config: local mixed inbound only, remote DNS via proxy. */
    public static String buildConfig(JSONObject outbound, int listenPort) throws JSONException {
        return buildConfig(outbound, listenPort, null);
    }

    /**
     * cachePath: unique cache.db path for THIS instance. libbox initializes
     * a cache file in the shared working directory even when the config
     * disables it, so a second (probe) instance deadlocks on the main
     * instance's bbolt lock ("initialize cache-file: timeout"). Giving each
     * instance its own cache path avoids the lock entirely.
     */
    public static String buildConfig(JSONObject outbound, int listenPort,
                                     String cachePath) throws JSONException {
        JSONObject root = new JSONObject();
        JSONObject log = new JSONObject();
        log.put("level", "warn");
        log.put("timestamp", true);
        root.put("log", log);

        JSONObject dns = new JSONObject();
        JSONArray servers = new JSONArray();
        JSONObject remote = new JSONObject();
        remote.put("type", "https");
        remote.put("tag", "remote");
        remote.put("server", "8.8.8.8");
        remote.put("detour", "proxy");
        servers.put(remote);
        JSONObject local = new JSONObject();
        local.put("type", "local");
        local.put("tag", "local");
        servers.put(local);
        dns.put("servers", servers);
        dns.put("final", "remote");
        dns.put("strategy", "prefer_ipv4");
        root.put("dns", dns);

        JSONArray inbounds = new JSONArray();
        JSONObject in = new JSONObject();
        in.put("type", "mixed");
        in.put("tag", "mixed-in");
        in.put("listen", "127.0.0.1");
        in.put("listen_port", listenPort);
        inbounds.put(in);
        root.put("inbounds", inbounds);

        JSONArray outbounds = new JSONArray();
        outbounds.put(outbound);
        JSONObject direct = new JSONObject();
        direct.put("type", "direct");
        direct.put("tag", "direct");
        outbounds.put(direct);
        root.put("outbounds", outbounds);

        JSONObject route = new JSONObject();
        route.put("final", "proxy");
        route.put("default_domain_resolver", "remote");
        root.put("route", route);

        JSONObject experimental = new JSONObject();
        JSONObject cache = new JSONObject();
        if (cachePath != null && !cachePath.isEmpty()) {
            cache.put("enabled", true);
            cache.put("path", cachePath);
        } else {
            cache.put("enabled", false); // storage is tight: no cache.db
        }
        experimental.put("cache_file", cache);
        root.put("experimental", experimental);

        return root.toString();
    }

    // ---------------------------------------------------------------- helpers
    private static JSONObject base(String type, String host, int port) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("type", type);
        o.put("tag", "proxy");
        o.put("server", host);
        o.put("server_port", port);
        return o;
    }

    static Map<String, String> query(String raw) {
        Map<String, String> m = new HashMap<>();
        if (raw == null || raw.isEmpty()) return m;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq >= 0) m.put(decode(pair.substring(0, eq)), decode(pair.substring(eq + 1)));
            else m.put(decode(pair), "");
        }
        return m;
    }

    static String decode(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return s;
        }
    }

    static byte[] base64DecodeLoose(String s) {
        String t = s.trim().replace('-', '+').replace('_', '/').replaceAll("\\s", "");
        int pad = (4 - t.length() % 4) % 4;
        for (int i = 0; i < pad; i++) t += "=";
        return Base64.getDecoder().decode(t);
    }

    private static String[] splitUserPass(String userInfo) {
        int c = userInfo.indexOf(':');
        if (c < 0) return new String[]{userInfo, ""};
        return new String[]{userInfo.substring(0, c), userInfo.substring(c + 1)};
    }

    private static String stripBrackets(String h) {
        if (h.startsWith("[") && h.endsWith("]")) return h.substring(1, h.length() - 1);
        return h;
    }

    static String firstNonEmpty(String... vals) {
        for (String v : vals) if (v != null && !v.isEmpty()) return v;
        return "";
    }

    private static boolean truthy(String v) {
        return v != null && (v.equals("1") || v.equalsIgnoreCase("true"));
    }

    private static int parseInt(String v, int def) {
        try { return Integer.parseInt(v); } catch (Exception e) { return def; }
    }
}
