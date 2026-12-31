package com.hirosi.fpbrowser;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Persists the environment list as one small JSON file in app-private storage. */
public class EnvStore {
    private final File file;
    public final List<Env> envs = new ArrayList<>();
    public final List<GroupChat> groups = new ArrayList<>();
    /** Proxy pool: saved nodes + subscriptions (v0.5.3). */
    public ProxyPool.Pool pool = new ProxyPool.Pool();
    public String currentUuid;
    /** Keep-alive WebView pool size, 1..5 (default 3; 1 = single mode). */
    public int keepAliveCount = 3;
    /** Approval-card detection + reminder + optional Muse auto-click. */
    public boolean approvalDetectEnabled = true;
    public boolean approvalAutoClick = false;
    public String approvalKeywords = AccountLogic.DEFAULT_APPROVAL_KEYWORDS;
    /** Immersive fullscreen browser (floating ball) vs resident toolbars. */
    public boolean immersive = true;
    /** Auto-fetch Muse quota after login / page refresh (default on). */
    public boolean autoQuotaEnabled = true;
    /** Cold-start proxy-pool connectivity auto-check (default on). */
    public boolean poolHealthEnabled = true;
    /** Floating ball position in px; -1 = default (right edge, middle). */
    public int ballX = -1;
    public int ballY = -1;

    public EnvStore(Context ctx) {
        file = new File(ctx.getFilesDir(), "environments.json");
        load();
    }

    public void load() {
        envs.clear();
        groups.clear();
        try {
            if (!file.exists()) return;
            byte[] data = new byte[(int) file.length()];
            try (FileInputStream in = new FileInputStream(file)) {
                int off = 0;
                while (off < data.length) {
                    int n = in.read(data, off, data.length - off);
                    if (n < 0) break;
                    off += n;
                }
            }
            JSONObject root = new JSONObject(new String(data, StandardCharsets.UTF_8));
            currentUuid = root.optString("currentUuid", null);
            keepAliveCount = AccountLogic.KeepAlivePool.clampCapacity(
                    root.optInt("keepAliveCount", 3));
            approvalDetectEnabled = root.optBoolean("approvalDetectEnabled", true);
            approvalAutoClick = root.optBoolean("approvalAutoClick", false);
            approvalKeywords = root.optString("approvalKeywords",
                    AccountLogic.DEFAULT_APPROVAL_KEYWORDS);
            immersive = root.optBoolean("immersive", true);
            autoQuotaEnabled = root.optBoolean("autoQuotaEnabled", true);
            poolHealthEnabled = root.optBoolean("poolHealthEnabled", true);
            ballX = root.optInt("ballX", -1);
            ballY = root.optInt("ballY", -1);
            JSONArray garr = root.optJSONArray("groups");
            if (garr != null) {
                for (int i = 0; i < garr.length(); i++) {
                    JSONObject go = garr.optJSONObject(i);
                    if (go != null) groups.add(GroupChat.fromJson(go));
                }
            }
            pool = ProxyPool.Pool.fromJson(root.optJSONObject("proxyPool"));
            JSONArray arr = root.optJSONArray("environments");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) envs.add(Env.fromJson(arr.getJSONObject(i)));
            }
        } catch (Exception e) {
            // Corrupt store: start empty rather than crash; file kept for inspection.
        }
    }

    public void save() {
        try {
            JSONObject root = new JSONObject();
            root.put("version", 1);
            if (currentUuid != null) root.put("currentUuid", currentUuid);
            root.put("keepAliveCount", keepAliveCount);
            root.put("approvalDetectEnabled", approvalDetectEnabled);
            root.put("approvalAutoClick", approvalAutoClick);
            root.put("approvalKeywords", approvalKeywords);
            root.put("immersive", immersive);
            root.put("autoQuotaEnabled", autoQuotaEnabled);
            root.put("poolHealthEnabled", poolHealthEnabled);
            root.put("ballX", ballX);
            root.put("ballY", ballY);
            JSONArray garr = new JSONArray();
            for (GroupChat g : groups) garr.put(g.toJson(true));
            root.put("groups", garr);
            root.put("proxyPool", pool.toJson());
            JSONArray arr = new JSONArray();
            for (Env e : envs) arr.put(e.toJson(false));
            root.put("environments", arr);
            File tmp = new File(file.getParentFile(), "environments.json.tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(root.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(file)) {
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(root.toString().getBytes(StandardCharsets.UTF_8));
                }
                tmp.delete();
            }
        } catch (Exception ignored) {
        }
    }

    public Env byUuid(String uuid) {
        if (uuid == null) return null;
        for (Env e : envs) if (uuid.equals(e.uuid)) return e;
        return null;
    }

    public GroupChat groupByUuid(String uuid) {
        if (uuid == null) return null;
        for (GroupChat g : groups) if (uuid.equals(g.uuid)) return g;
        return null;
    }

    public Env current() {
        for (Env e : envs) if (e.uuid.equals(currentUuid)) return e;
        return envs.isEmpty() ? null : envs.get(0);
    }
}
