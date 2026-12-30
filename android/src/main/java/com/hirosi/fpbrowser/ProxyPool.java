package com.hirosi.fpbrowser;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Proxy pool: saved nodes + subscriptions, shared口径 with desktop.
 *
 * A node is just a share link snapshot (vless/vmess/trojan/ss/hysteria2/
 * tuic/anytls/socks/http/https or sing-box JSON). Accounts keep their own
 * link snapshot when picked from the pool, so a subscription refresh that
 * drops a node never breaks an account already using it.
 *
 * Subscription payloads: base64 blob (standard airport format) or plain
 * one-link-per-line text; links are also extracted from noisy text.
 * Dedupe is by exact link text. Sync/export carries the pool under the
 * additive "proxyPool" root key (format v1, old builds ignore it).
 * Subscription URLs usually embed credentials — treat like passwords.
 *
 * Pure Java + org.json: unit-tested on a desktop JVM.
 */
public final class ProxyPool {
    private ProxyPool() {}

    public static class Node {
        public String id = UUID.randomUUID().toString();
        public String name = "";
        public String link = "";
        public String note = "";
        public String source = "";   // "" = manual, else subscription id
        public long createdAt = System.currentTimeMillis();
        public long updatedAt = createdAt;

        public String protocol() { return protocolOf(link); }
        public String regionGuess() { return guessRegion(name); }
        public String displayName() {
            return name == null || name.isEmpty() ? protocol() + " 节点" : name;
        }

        public JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("name", name);
            o.put("link", link);
            o.put("note", note);
            o.put("source", source);
            o.put("createdAt", createdAt);
            o.put("updatedAt", updatedAt);
            return o;
        }

        public static Node fromJson(JSONObject o) {
            Node n = new Node();
            n.id = o.optString("id", n.id);
            n.name = o.optString("name");
            n.link = o.optString("link");
            n.note = o.optString("note");
            n.source = o.optString("source");
            n.createdAt = o.optLong("createdAt", n.createdAt);
            n.updatedAt = o.optLong("updatedAt", n.createdAt);
            return n;
        }
    }

    public static class Subscription {
        public String id = UUID.randomUUID().toString();
        public String name = "";
        public String url = "";
        public long updatedAt = 0;   // last successful fetch

        public JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("name", name);
            o.put("url", url);
            o.put("updatedAt", updatedAt);
            return o;
        }

        public static Subscription fromJson(JSONObject o) {
            Subscription s = new Subscription();
            s.id = o.optString("id", s.id);
            s.name = o.optString("name");
            s.url = o.optString("url");
            s.updatedAt = o.optLong("updatedAt", 0);
            return s;
        }
    }

    public static class Pool {
        public final List<Node> nodes = new ArrayList<>();
        public final List<Subscription> subscriptions = new ArrayList<>();

        public JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            JSONArray na = new JSONArray();
            for (Node n : nodes) na.put(n.toJson());
            o.put("nodes", na);
            JSONArray sa = new JSONArray();
            for (Subscription s : subscriptions) sa.put(s.toJson());
            o.put("subscriptions", sa);
            return o;
        }

        public static Pool fromJson(JSONObject o) {
            Pool p = new Pool();
            if (o == null) return p;
            JSONArray na = o.optJSONArray("nodes");
            if (na != null) {
                for (int i = 0; i < na.length(); i++) {
                    JSONObject no = na.optJSONObject(i);
                    if (no != null && !no.optString("link").isEmpty()) {
                        p.nodes.add(Node.fromJson(no));
                    }
                }
            }
            JSONArray sa = o.optJSONArray("subscriptions");
            if (sa != null) {
                for (int i = 0; i < sa.length(); i++) {
                    JSONObject so = sa.optJSONObject(i);
                    if (so != null && !so.optString("url").isEmpty()) {
                        p.subscriptions.add(Subscription.fromJson(so));
                    }
                }
            }
            return p;
        }

        public Subscription subscriptionById(String id) {
            for (Subscription s : subscriptions) if (s.id.equals(id)) return s;
            return null;
        }

        public int countForSource(String source) {
            int n = 0;
            for (Node node : nodes) if (source.equals(node.source)) n++;
            return n;
        }

        /**
         * Add nodes, skipping links already in the pool. Returns
         * [added, skippedDuplicates].
         */
        public int[] addNodes(List<Node> incoming) {
            Map<String, Node> byLink = new LinkedHashMap<>();
            for (Node n : nodes) byLink.put(dedupeKey(n.link), n);
            int added = 0, skipped = 0;
            for (Node n : incoming) {
                String key = dedupeKey(n.link);
                if (key.isEmpty() || byLink.containsKey(key)) {
                    skipped++;
                    continue;
                }
                n.link = n.link.trim();
                nodes.add(n);
                byLink.put(key, n);
                added++;
            }
            return new int[]{added, skipped};
        }

        /**
         * Replace one subscription's nodes with a fresh fetch. Manual
         * nodes and other subscriptions are untouched; accounts keep
         * their own link snapshots regardless. Returns [added, removed].
         */
        public int[] replaceSubscriptionNodes(String subId, List<Node> fresh) {
            int removed = 0;
            for (int i = nodes.size() - 1; i >= 0; i--) {
                if (subId.equals(nodes.get(i).source)) {
                    nodes.remove(i);
                    removed++;
                }
            }
            for (Node n : fresh) n.source = subId;
            int[] r = addNodes(fresh);
            return new int[]{r[0], removed};
        }

        /** Merge an incoming pool (import/cloud): by id, newer updatedAt wins. */
        public int[] mergeFrom(Pool incoming) {
            int added = 0, updated = 0;
            Map<String, Node> nodeById = new LinkedHashMap<>();
            for (Node n : nodes) nodeById.put(n.id, n);
            for (Node inc : incoming.nodes) {
                Node cur = nodeById.get(inc.id);
                if (cur == null) {
                    // Same link under another id = duplicate, skip.
                    boolean dup = false;
                    for (Node n : nodes) {
                        if (dedupeKey(n.link).equals(dedupeKey(inc.link))) {
                            dup = true; break;
                        }
                    }
                    if (!dup) { nodes.add(inc); nodeById.put(inc.id, inc); added++; }
                } else if (inc.updatedAt > cur.updatedAt) {
                    nodes.set(nodes.indexOf(cur), inc);
                    nodeById.put(inc.id, inc);
                    updated++;
                }
            }
            Map<String, Subscription> subById = new LinkedHashMap<>();
            for (Subscription s : subscriptions) subById.put(s.id, s);
            for (Subscription inc : incoming.subscriptions) {
                Subscription cur = subById.get(inc.id);
                if (cur == null) {
                    subscriptions.add(inc);
                    subById.put(inc.id, inc);
                    added++;
                } else if (inc.updatedAt > cur.updatedAt) {
                    subscriptions.set(subscriptions.indexOf(cur), inc);
                    subById.put(inc.id, inc);
                    updated++;
                }
            }
            return new int[]{added, updated};
        }

        /** Search + source/protocol filter for the list UI. */
        public List<Node> filter(String query, String sourceFilter,
                                 String protocolFilter) {
            String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
            List<Node> out = new ArrayList<>();
            for (Node n : nodes) {
                if (sourceFilter != null && !sourceFilter.equals(n.source)) continue;
                if (protocolFilter != null
                        && !protocolFilter.equalsIgnoreCase(n.protocol())) continue;
                if (!q.isEmpty()) {
                    String hay = (n.name + " " + n.note + " " + n.protocol()
                            + " " + n.regionGuess()).toLowerCase(Locale.ROOT);
                    if (!hay.contains(q)) continue;
                }
                out.add(n);
            }
            return out;
        }
    }

    // ------------------------------------------------------------ parsing
    private static final String[] SCHEMES = {
            "vless", "vmess", "trojan", "ss", "hysteria2", "hy2", "tuic",
            "anytls", "socks5", "socks", "https", "http"};

    private static final Pattern LINK_PATTERN = Pattern.compile(
            "(vless|vmess|trojan|ss|hysteria2|hy2|tuic|anytls|socks5|socks|https|http)"
                    + "://[^\\s\"'<>]+", Pattern.CASE_INSENSITIVE);

    /** Identity of a node link: fragment (display name) ignored. */
    public static String dedupeKey(String link) {
        if (link == null) return "";
        String s = link.trim();
        int hash = s.indexOf('#');
        return hash >= 0 ? s.substring(0, hash) : s;
    }

    public static String protocolOf(String link) {
        if (link == null) return "?";
        String s = link.trim();
        if (s.startsWith("{")) return "sing-box";
        int i = s.indexOf("://");
        if (i <= 0) return "?";
        String scheme = s.substring(0, i).toLowerCase(Locale.ROOT);
        if (scheme.equals("hy2")) return "hysteria2";
        if (scheme.equals("socks")) return "socks5";
        return scheme;
    }

    public static boolean isSupportedLink(String link) {
        if (link == null) return false;
        String s = link.trim();
        if (s.startsWith("{")) return true;
        String p = protocolOf(s);
        for (String scheme : SCHEMES) {
            if (scheme.equals(p) || (scheme.equals("hy2")
                    && p.equals("hysteria2"))) return true;
        }
        return false;
    }

    /** Node display name from the link fragment / vmess ps field. */
    public static String nameOf(String link) {
        if (link == null) return "";
        String s = link.trim();
        if (s.toLowerCase(Locale.ROOT).startsWith("vmess://")) {
            try {
                String b64 = s.substring(8);
                int hash = b64.indexOf('#');
                if (hash >= 0) b64 = b64.substring(0, hash);
                String json = new String(Base64.getMimeDecoder().decode(
                        padBase64(b64)), StandardCharsets.UTF_8);
                String ps = new JSONObject(json).optString("ps");
                if (!ps.isEmpty()) return ps;
            } catch (Exception ignored) {
            }
        }
        int hash = s.indexOf('#');
        if (hash >= 0 && hash < s.length() - 1) {
            try {
                return java.net.URLDecoder.decode(
                        s.substring(hash + 1), "UTF-8").trim();
            } catch (Exception e) {
                return s.substring(hash + 1).trim();
            }
        }
        return "";
    }

    private static final String[][] REGION_KEYWORDS = {
            {"🇺🇸", "美国"}, {"美国", "美国"}, {"US", "美国"}, {"USA", "美国"},
            {"🇯🇵", "日本"}, {"日本", "日本"}, {"东京", "日本"}, {"JP", "日本"},
            {"🇭🇰", "香港"}, {"香港", "香港"}, {"HK", "香港"},
            {"🇹🇼", "台湾"}, {"台湾", "台湾"}, {"台北", "台湾"}, {"TW", "台湾"},
            {"🇸🇬", "新加坡"}, {"新加坡", "新加坡"}, {"SG", "新加坡"},
            {"🇰🇷", "韩国"}, {"韩国", "韩国"}, {"首尔", "韩国"}, {"KR", "韩国"},
            {"🇬🇧", "英国"}, {"英国", "英国"}, {"伦敦", "英国"}, {"UK", "英国"},
            {"🇩🇪", "德国"}, {"德国", "德国"}, {"DE", "德国"},
            {"🇨🇦", "加拿大"}, {"加拿大", "加拿大"}, {"CA", "加拿大"},
            {"🇦🇺", "澳大利亚"}, {"澳大利亚", "澳大利亚"}, {"AU", "澳大利亚"},
            {"🇨🇳", "中国"}, {"大陆", "中国"}, {"CN", "中国"},
    };

    /** Rough region guess from the node name; "" when nothing matches. */
    public static String guessRegion(String name) {
        if (name == null || name.isEmpty()) return "";
        for (String[] kv : REGION_KEYWORDS) {
            if (name.contains(kv[0])) return kv[1];
        }
        return "";
    }

    private static String padBase64(String s) {
        String t = s.replaceAll("\\s", "").replace('-', '+').replace('_', '/');
        int rem = t.length() % 4;
        if (rem == 2) t += "==";
        else if (rem == 3) t += "=";
        return t;
    }

    /**
     * Parse subscription / bulk-paste text into nodes. Accepts a base64
     * blob (whole payload), plain one-link-per-line, or noisy text with
     * links embedded. Unsupported lines are ignored; duplicates within
     * the payload are collapsed. Throws when nothing parseable is found.
     */
    public static List<Node> parseNodes(String text, String source)
            throws Exception {
        if (text == null || text.trim().isEmpty()) {
            throw new IllegalArgumentException("内容为空，没有可解析的节点");
        }
        String body = text.trim();
        if (!body.contains("://") && !body.startsWith("{")) {
            // Likely a base64 subscription blob.
            try {
                String decoded = new String(Base64.getMimeDecoder().decode(
                        padBase64(body)), StandardCharsets.UTF_8);
                if (decoded.contains("://")) body = decoded;
            } catch (Exception ignored) {
            }
        }
        Map<String, Node> byLink = new LinkedHashMap<>();
        Matcher m = LINK_PATTERN.matcher(body);
        while (m.find()) {
            String link = m.group().trim();
            // Trim trailing punctuation that is never part of a share link.
            while (link.length() > 0 && ",;。".indexOf(
                    link.charAt(link.length() - 1)) >= 0) {
                link = link.substring(0, link.length() - 1);
            }
            if (!isSupportedLink(link)
                    || byLink.containsKey(dedupeKey(link))) continue;
            Node n = new Node();
            n.link = link;
            n.name = nameOf(link);
            n.source = source == null ? "" : source;
            byLink.put(dedupeKey(link), n);
        }
        if (byLink.isEmpty() && body.startsWith("{")) {
            Node n = new Node();
            n.link = body;
            n.name = "sing-box JSON";
            n.source = source == null ? "" : source;
            byLink.put(body, n);
        }
        if (byLink.isEmpty()) {
            throw new IllegalArgumentException(
                    "未解析出节点：请确认是 base64 订阅或每行一个节点链接");
        }
        return new ArrayList<>(byLink.values());
    }
}
