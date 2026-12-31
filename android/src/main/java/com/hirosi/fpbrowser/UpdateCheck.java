package com.hirosi.fpbrowser;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * GitHub Release update check (pure logic, unit-tested on the JVM).
 * Only the official repository is ever consulted and only its own
 * release assets are accepted as download targets — a tampered or
 * unexpected payload can never point the installer elsewhere.
 * The network fetch itself lives in MainActivity and goes direct,
 * never through an account proxy.
 */
public final class UpdateCheck {
    public static final String REPO = "HuaienYao/Persona";
    public static final String REPO_URL = "https://github.com/" + REPO;
    public static final String API_LATEST =
            "https://api.github.com/repos/" + REPO + "/releases/latest";
    private static final String ASSET_PREFIX =
            "https://github.com/" + REPO + "/releases/download/";

    private UpdateCheck() {}

    public static final class Release {
        public String version = "";      // tag without leading v
        public String name = "";
        public String notes = "";
        public String publishedAt = "";  // ISO-8601 from GitHub
        public String htmlUrl = "";
        public String assetName = "";    // APK for this flavor
        public String assetUrl = "";
        public long assetSize = 0;
    }

    /** "v0.5.4" / "0.5.4" -> {0,5,4}; null when unparseable. */
    public static int[] parseVersion(String s) {
        if (s == null) return null;
        String t = s.trim();
        if (t.startsWith("v") || t.startsWith("V")) t = t.substring(1);
        int dash = t.indexOf('-');
        if (dash >= 0) t = t.substring(0, dash);
        if (t.isEmpty()) return null;
        String[] parts = t.split("\\.");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                out[i] = Integer.parseInt(parts[i].trim());
            } catch (NumberFormatException e) {
                return null;
            }
            if (out[i] < 0) return null;
        }
        return out;
    }

    /** >0 when a is newer than b, 0 equal, <0 older; unparseable = 0. */
    public static int compare(String a, String b) {
        int[] va = parseVersion(a);
        int[] vb = parseVersion(b);
        if (va == null || vb == null) return 0;
        int n = Math.max(va.length, vb.length);
        for (int i = 0; i < n; i++) {
            int x = i < va.length ? va[i] : 0;
            int y = i < vb.length ? vb[i] : 0;
            if (x != y) return x > y ? 1 : -1;
        }
        return 0;
    }

    public static boolean isNewer(String latest, String current) {
        return compare(latest, current) > 0;
    }

    /**
     * Silent launch check throttle. Short on purpose: a 6h throttle meant
     * a release published after the morning's check stayed invisible all
     * day (badge only appeared after a manual check). 10 minutes still
     * guards against restart loops / GitHub rate limits, and every cold
     * start beyond that really checks. A future-dated timestamp (clock
     * change) never blocks checking.
     */
    public static final long SILENT_MIN_INTERVAL_MS = 10L * 60 * 1000;

    public static boolean shouldSilentCheck(long now, long lastCheckedAt) {
        return lastCheckedAt <= 0 || lastCheckedAt > now
                || now - lastCheckedAt >= SILENT_MIN_INTERVAL_MS;
    }

    /** Cached update APK file name, keyed by version + flavor. */
    public static String cachedApkName(String version, String flavor) {
        String v = version == null ? "" : version.replaceAll("[^0-9.]", "");
        return "persona-update-" + v + "-"
                + ("lite".equals(flavor) ? "lite" : "full") + ".apk";
    }

    /**
     * A previously downloaded APK may be reused (no re-download) only when
     * it is complete and really is this release of this app: exact size
     * match against the release asset, matching package and versionName
     * read from the APK itself. Anything else is treated as corrupt and
     * downloaded again.
     */
    public static boolean cachedApkReusable(long fileSize, long assetSize,
            String apkPackage, String apkVersion, String releaseVersion) {
        if (fileSize <= 0) return false;
        if (assetSize > 0 && fileSize != assetSize) return false;
        if (!"com.hirosi.fpbrowser".equals(apkPackage)) return false;
        return apkVersion != null && releaseVersion != null
                && compare(apkVersion, releaseVersion) == 0;
    }

    /** Asset file name for a build flavor ("full" / "lite"). */
    public static String assetNameFor(String flavor) {
        return "lite".equals(flavor)
                ? "android-fingerprint-browser-lite.apk"
                : "android-fingerprint-browser-full.apk";
    }

    /** Only official-repo release asset URLs are downloadable. */
    public static boolean isOfficialAssetUrl(String url) {
        return url != null && url.startsWith(ASSET_PREFIX)
                && url.endsWith(".apk");
    }

    /**
     * Parse the GitHub "latest release" JSON and pick the APK matching
     * this build's flavor. Returns null on malformed payloads; a
     * release without a matching official asset still returns (asset
     * fields empty) so the UI can offer the release page instead.
     */
    public static Release parseLatest(String json, String flavor) {
        try {
            JSONObject o = new JSONObject(json);
            Release r = new Release();
            String tag = o.optString("tag_name", "").trim();
            if (parseVersion(tag) == null) return null;
            r.version = tag.startsWith("v") || tag.startsWith("V")
                    ? tag.substring(1) : tag;
            r.name = o.optString("name", "").trim();
            r.notes = o.optString("body", "").trim();
            r.publishedAt = o.optString("published_at", "").trim();
            String html = o.optString("html_url", "").trim();
            r.htmlUrl = html.startsWith(REPO_URL + "/") ? html : REPO_URL;
            String want = assetNameFor(flavor);
            JSONArray assets = o.optJSONArray("assets");
            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject a = assets.optJSONObject(i);
                    if (a == null) continue;
                    if (!want.equals(a.optString("name", ""))) continue;
                    String url = a.optString("browser_download_url", "");
                    if (!isOfficialAssetUrl(url)) continue;
                    r.assetName = want;
                    r.assetUrl = url;
                    r.assetSize = a.optLong("size", 0);
                    break;
                }
            }
            return r;
        } catch (Exception e) {
            return null;
        }
    }
}
