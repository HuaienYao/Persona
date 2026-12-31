package com.hirosi.fpbrowser;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Cloudflare account-sync protocol (shared verbatim with the Worker and the
 * desktop app). Pure Java + org.json so it is unit-testable on a desktop JVM;
 * all Android/network code lives in MainActivity.
 *
 * Protocol:
 *   PUT/GET/DELETE {workerUrl}/v1/sync/{syncId}
 *   Header: Authorization: Bearer <token>
 *   token = lower-hex(SHA-256("persona-sync-token:" + syncId + ":" + password))
 *   PUT body / GET response JSON:
 *     {"blob":"<base64 of the encrypted sync-file bytes>",
 *      "updatedAt":<epoch ms>,"device":"android"}
 *   GET {workerUrl}/ is the health check.
 *
 * The password doubles as the blob encryption password (SyncCrypto /
 * SyncFormat v1, AES-256-GCM). The server only ever sees ciphertext and
 * (a hash of) the token — never the password or plaintext.
 */
public final class CloudSync {
    public static final String DEVICE = "android";
    public static final Pattern SYNC_ID_PATTERN =
            Pattern.compile("^[A-Za-z0-9_-]{8,64}$");
    private static final String ID_CHARS =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-";

    private CloudSync() {}

    // ------------------------------------------------------------ sync id
    public static boolean isValidSyncId(String syncId) {
        return syncId != null && SYNC_ID_PATTERN.matcher(syncId.trim()).matches();
    }

    /** Random sync id (32 chars from the allowed alphabet). */
    public static String randomSyncId() {
        return randomSyncId(new SecureRandom());
    }

    static String randomSyncId(SecureRandom rnd) {
        StringBuilder sb = new StringBuilder(32);
        for (int i = 0; i < 32; i++) {
            sb.append(ID_CHARS.charAt(rnd.nextInt(ID_CHARS.length())));
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ token
    /** Lowercase hex SHA-256 of "persona-sync-token:{syncId}:{password}". */
    public static String tokenFor(String syncId, String password) {
        try {
            String material = "persona-sync-token:" + syncId + ":" + password;
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    // ------------------------------------------------------------ worker url
    /**
     * Normalize + validate a Worker base URL. Only https is allowed, except
     * http on localhost/127.0.0.1/[::1] for local debugging (callers should
     * warn via {@link #isHttpLocalhost}). Trailing slashes are stripped.
     * Throws IllegalArgumentException with a user-facing Chinese message.
     */
    public static String normalizeWorkerUrl(String raw) {
        return normalizeWorkerUrl(raw, false);
    }

    public static String normalizeWorkerUrl(String raw, boolean en) {
        if (raw == null || raw.trim().isEmpty()) {
            throw new IllegalArgumentException(en ? "Enter the Worker URL" : "请填写 Worker 地址");
        }
        String url = raw.trim();
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        String lower = url.toLowerCase(Locale.ROOT);
        boolean https = lower.startsWith("https://");
        boolean http = lower.startsWith("http://");
        if (!https && !http) {
            throw new IllegalArgumentException(en
                    ? "Worker URL must start with https:// (e.g. https://persona-sync.your-account.workers.dev)"
                    : "Worker 地址须以 https:// 开头（如 https://persona-sync.你的账号.workers.dev）");
        }
        String host = hostOf(url);
        if (host.isEmpty()) {
            throw new IllegalArgumentException(en ? "Worker URL is incomplete (missing host)" : "Worker 地址不完整，缺少域名");
        }
        if (http && !isLocalHost(host)) {
            throw new IllegalArgumentException(en
                    ? "Only https URLs are allowed (http only for localhost debugging)"
                    : "为安全起见只允许 https 地址（http 仅限 localhost 调试）");
        }
        if (url.contains("?") || url.contains("#") || url.contains(" ")) {
            throw new IllegalArgumentException(en ? "Worker URL must not contain query/fragment or spaces" : "Worker 地址不要带路径参数或空格");
        }
        return url;
    }

    public static boolean isHttpLocalhost(String workerUrl) {
        if (workerUrl == null) return false;
        String lower = workerUrl.trim().toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") && isLocalHost(hostOf(workerUrl.trim()));
    }

    private static boolean isLocalHost(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        return h.equals("localhost") || h.equals("127.0.0.1") || h.equals("[::1]");
    }

    private static String hostOf(String url) {
        int schemeEnd = url.indexOf("://");
        if (schemeEnd < 0) return "";
        String rest = url.substring(schemeEnd + 3);
        int slash = rest.indexOf('/');
        String authority = slash >= 0 ? rest.substring(0, slash) : rest;
        int at = authority.lastIndexOf('@');
        if (at >= 0) authority = authority.substring(at + 1);
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            return close >= 0 ? authority.substring(0, close + 1) : authority;
        }
        int colon = authority.indexOf(':');
        return colon >= 0 ? authority.substring(0, colon) : authority;
    }

    public static String syncUrl(String workerUrl, String syncId) {
        return normalizeWorkerUrl(workerUrl) + "/v1/sync/" + syncId.trim();
    }

    /** Lightweight poll URL: updatedAt/device only, no blob (?meta=1). */
    public static String metaUrl(String workerUrl, String syncId) {
        return syncUrl(workerUrl, syncId) + "?meta=1";
    }

    public static String healthUrl(String workerUrl) {
        return normalizeWorkerUrl(workerUrl) + "/";
    }

    // ------------------------------------------------------------ blob
    /** Base64 of the encrypted sync-file bytes (the PUT "blob" field). */
    public static String encodeBlob(byte[] encryptedBytes) {
        return Base64.getEncoder().encodeToString(encryptedBytes);
    }

    public static String encodeBlobText(String encryptedText) {
        return encodeBlob(encryptedText.getBytes(StandardCharsets.UTF_8));
    }

    public static byte[] decodeBlob(String blobBase64) {
        if (blobBase64 == null || blobBase64.trim().isEmpty()) {
            throw new IllegalArgumentException("云端数据为空");
        }
        try {
            return Base64.getDecoder().decode(blobBase64.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("云端数据损坏（base64 解码失败）");
        }
    }

    public static String decodeBlobText(String blobBase64) {
        return new String(decodeBlob(blobBase64), StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------ payload
    public static String buildPutBody(String blobBase64, long updatedAt,
                                      String device) throws Exception {
        JSONObject o = new JSONObject();
        o.put("blob", blobBase64);
        o.put("updatedAt", updatedAt);
        o.put("device", device == null ? DEVICE : device);
        return o.toString();
    }

    public static class Remote {
        public String blob;
        public long updatedAt;
        public String device = "";
    }

    /** Parse a GET response body; throws with a Chinese message if malformed. */
    public static Remote parseRemote(String json) {
        try {
            JSONObject o = new JSONObject(json.trim());
            Remote r = new Remote();
            r.blob = o.optString("blob", "");
            r.updatedAt = o.optLong("updatedAt", 0);
            r.device = o.optString("device", "");
            if (r.blob.isEmpty()) {
                throw new IllegalArgumentException("云端返回的数据缺少 blob 字段");
            }
            return r;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("云端返回的数据无法解析：" + e.getMessage());
        }
    }

    /** Parse a ?meta=1 response (no blob field required). */
    public static Remote parseMeta(String json) {
        try {
            JSONObject o = new JSONObject(json.trim());
            Remote r = new Remote();
            r.blob = o.optString("blob", "");
            r.updatedAt = o.optLong("updatedAt", 0);
            r.device = o.optString("device", "");
            return r;
        } catch (Exception e) {
            throw new IllegalArgumentException("云端返回的数据无法解析：" + e.getMessage());
        }
    }

    // ------------------------------------------------------------ merge
    public static class MergeOutcome {
        public final SyncFormat.MergeResult result = new SyncFormat.MergeResult();
        /** UUIDs whose local copy was replaced by a newer incoming copy. */
        public final List<String> overwrittenUuids = new ArrayList<>();
        /** Local accounts that do not exist in the incoming set at all. */
        public int localOnly;
    }

    /**
     * Cloud merge: per-UUID newer-wins (the UUID + updatedAt conflict
     * strategy). New accounts are added; a conflict keeps whichever copy has
     * the larger updatedAt (ties keep local, so re-downloading the same blob
     * is a no-op). Never deletes local-only accounts.
     */
    public static MergeOutcome mergeNewer(List<Env> local, List<Env> incoming) {
        MergeOutcome out = new MergeOutcome();
        SyncFormat.MergeResult r = out.result;
        Map<String, Env> byUuid = new HashMap<>();
        for (Env e : local) {
            r.merged.add(e);
            byUuid.put(e.uuid, e);
        }
        Set<String> incomingUuids = new HashSet<>();
        for (Env inc : incoming) {
            incomingUuids.add(inc.uuid);
            Env cur = byUuid.get(inc.uuid);
            if (cur == null) {
                r.merged.add(inc);
                byUuid.put(inc.uuid, inc);
                r.added++;
                if (inc.exportCookies != null && !inc.exportCookies.isEmpty()) {
                    r.cookieTargets.add(inc);
                }
            } else if (inc.updatedAt > cur.updatedAt) {
                int idx = r.merged.indexOf(cur);
                r.merged.set(idx, inc);
                byUuid.put(inc.uuid, inc);
                r.overwritten++;
                out.overwrittenUuids.add(inc.uuid);
                if (inc.exportCookies != null && !inc.exportCookies.isEmpty()) {
                    r.cookieTargets.add(inc);
                }
            } else {
                r.keptLocal++;
            }
        }
        for (Env e : local) {
            if (!incomingUuids.contains(e.uuid)) out.localOnly++;
        }
        return out;
    }

    /**
     * Cheap change fingerprint of the local account/group set, used to
     * detect edits for auto-sync without hashing full exports. Order
     * independent; changes whenever an account/group is added, removed or
     * touched (updatedAt moves).
     */
    public static String localFingerprint(List<Env> envs, List<GroupChat> groups) {
        return localFingerprint(envs, groups, null);
    }

    public static String localFingerprint(List<Env> envs, List<GroupChat> groups,
                                          ProxyPool.Pool pool) {
        List<String> parts = new ArrayList<>();
        for (Env e : envs) parts.add("e:" + e.uuid + ":" + e.updatedAt);
        if (groups != null) {
            for (GroupChat g : groups) parts.add("g:" + g.uuid + ":" + g.updatedAt);
        }
        if (pool != null) {
            for (ProxyPool.Node n : pool.nodes) {
                parts.add("n:" + n.id + ":" + n.updatedAt);
            }
            for (ProxyPool.Subscription sub : pool.subscriptions) {
                parts.add("s:" + sub.id + ":" + sub.updatedAt);
            }
        }
        java.util.Collections.sort(parts);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                    String.join("\n", parts).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                hex.append(Character.forDigit((digest[i] >> 4) & 0xF, 16));
                hex.append(Character.forDigit(digest[i] & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            return String.valueOf(parts.hashCode());
        }
    }
}
