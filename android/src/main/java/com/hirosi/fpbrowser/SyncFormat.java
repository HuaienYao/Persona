package com.hirosi.fpbrowser;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Versioned export format + import merge logic (no-account multi-device sync).
 * Plain payload:
 * {format:"fbrowser-export", version:1, exportedAt:..., app:"lite|full",
 *  environments:[ Env.toJson(...) ]}
 * Encrypted payload wraps this via SyncCrypto.
 */
public final class SyncFormat {
    public static final String FORMAT = "fbrowser-export";
    public static final int VERSION = 1;

    public enum ConflictPolicy { KEEP_LOCAL, OVERWRITE, COPY }

    private SyncFormat() {}

    public static String buildExport(List<Env> envs, boolean includeCookies, String appFlavor)
            throws JSONException {
        return buildExport(envs, includeCookies, appFlavor, null, true);
    }

    /**
     * v0.3.0: optional "groups" array (local group definitions + optional
     * message history). Still format version 1 — older builds ignore the
     * unknown key, and account fields inside each env are likewise
     * additive, so old files import here and new files import there.
     */
    public static String buildExport(List<Env> envs, boolean includeCookies, String appFlavor,
                                     List<GroupChat> groups, boolean includeGroupMessages)
            throws JSONException {
        return buildExport(envs, includeCookies, appFlavor, groups,
                includeGroupMessages, null);
    }

    /**
     * v0.5.3: optional "proxyPool" object (nodes + subscriptions).
     * Additive like "groups": format stays v1, old builds ignore it.
     * Subscription URLs embed credentials — exports should be encrypted.
     */
    public static String buildExport(List<Env> envs, boolean includeCookies, String appFlavor,
                                     List<GroupChat> groups, boolean includeGroupMessages,
                                     ProxyPool.Pool pool)
            throws JSONException {
        JSONObject root = new JSONObject();
        root.put("format", FORMAT);
        root.put("version", VERSION);
        root.put("exportedAt", System.currentTimeMillis());
        root.put("app", appFlavor);
        JSONArray arr = new JSONArray();
        for (Env e : envs) arr.put(e.toJson(includeCookies));
        root.put("environments", arr);
        if (groups != null && !groups.isEmpty()) {
            JSONArray garr = new JSONArray();
            for (GroupChat g : groups) garr.put(g.toJson(includeGroupMessages));
            root.put("groups", garr);
        }
        if (pool != null && (!pool.nodes.isEmpty()
                || !pool.subscriptions.isEmpty())) {
            root.put("proxyPool", pool.toJson());
        }
        return root.toString(2);
    }

    /** Groups from an export payload; empty for pre-v0.3.0 files. */
    public static List<GroupChat> parseGroups(String text) {
        List<GroupChat> out = new ArrayList<>();
        try {
            JSONObject root = new JSONObject(text.trim());
            JSONArray arr = root.optJSONArray("groups");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject go = arr.optJSONObject(i);
                    if (go != null) out.add(GroupChat.fromJson(go));
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** Proxy pool from an export payload; empty for pre-v0.5.3 files. */
    public static ProxyPool.Pool parsePool(String text) {
        try {
            JSONObject root = new JSONObject(text.trim());
            return ProxyPool.Pool.fromJson(root.optJSONObject("proxyPool"));
        } catch (Exception ignored) {
            return new ProxyPool.Pool();
        }
    }

    public static List<Env> parseExport(String text) throws JSONException {
        JSONObject root = new JSONObject(text.trim());
        if (!FORMAT.equals(root.optString("format"))) {
            throw new JSONException("不是本应用的导出文件（format 不匹配）");
        }
        int v = root.optInt("version", 0);
        if (v > VERSION) throw new JSONException("导出文件版本 v" + v + " 高于本应用支持的 v" + VERSION);
        JSONArray arr = root.optJSONArray("environments");
        if (arr == null) throw new JSONException("导出文件缺少 environments");
        List<Env> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) out.add(Env.fromJson(arr.getJSONObject(i)));
        return out;
    }

    public static class Preview {
        public int newCount;
        public int conflictCount;
        public int importNewerCount;
        public final List<Env> incoming = new ArrayList<>();
    }

    public static Preview preview(List<Env> local, List<Env> incoming) {
        Map<String, Env> byUuid = new HashMap<>();
        for (Env e : local) byUuid.put(e.uuid, e);
        Preview p = new Preview();
        p.incoming.addAll(incoming);
        for (Env inc : incoming) {
            Env cur = byUuid.get(inc.uuid);
            if (cur == null) p.newCount++;
            else {
                p.conflictCount++;
                if (inc.updatedAt > cur.updatedAt) p.importNewerCount++;
            }
        }
        return p;
    }

    public static class MergeResult {
        public final List<Env> merged = new ArrayList<>();
        public int added;
        public int overwritten;
        public int keptLocal;
        public int copied;
        /** Envs whose cookies should be written back after merge. */
        public final List<Env> cookieTargets = new ArrayList<>();
    }

    /**
     * Merge incoming into local by UUID. Does not mutate the input lists'
     * Env objects except reusing them in the result.
     */
    public static MergeResult merge(List<Env> local, List<Env> incoming, ConflictPolicy policy) {
        MergeResult r = new MergeResult();
        Map<String, Env> byUuid = new HashMap<>();
        for (Env e : local) {
            r.merged.add(e);
            byUuid.put(e.uuid, e);
        }
        for (Env inc : incoming) {
            Env cur = byUuid.get(inc.uuid);
            if (cur == null) {
                r.merged.add(inc);
                byUuid.put(inc.uuid, inc);
                r.added++;
                if (inc.exportCookies != null && !inc.exportCookies.isEmpty()) r.cookieTargets.add(inc);
            } else if (policy == ConflictPolicy.KEEP_LOCAL) {
                r.keptLocal++;
            } else if (policy == ConflictPolicy.OVERWRITE) {
                int idx = r.merged.indexOf(cur);
                r.merged.set(idx, inc);
                byUuid.put(inc.uuid, inc);
                r.overwritten++;
                if (inc.exportCookies != null && !inc.exportCookies.isEmpty()) r.cookieTargets.add(inc);
            } else { // COPY
                Env copy = inc;
                copy.uuid = UUID.randomUUID().toString();
                copy.name = inc.name + "（导入副本）";
                copy.touch();
                r.merged.add(copy);
                byUuid.put(copy.uuid, copy);
                r.copied++;
                if (copy.exportCookies != null && !copy.exportCookies.isEmpty()) r.cookieTargets.add(copy);
            }
        }
        return r;
    }
}
