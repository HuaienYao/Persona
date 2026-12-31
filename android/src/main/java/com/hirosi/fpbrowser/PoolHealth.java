package com.hirosi.fpbrowser;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Proxy-pool connectivity health (v0.5.4.3): pure logic, unit-tested.
 *
 * On cold start the app lightly probes each pool node through its own
 * temporary forwarder (never the foreground account's egress, never a
 * direct fallback) and caches the result per node link. Fresh results
 * are reused so reopening the app does not re-probe everything.
 */
public final class PoolHealth {
    private PoolHealth() {}

    public static final int UNKNOWN = 0;
    public static final int CHECKING = 1;
    public static final int OK = 2;
    public static final int FAIL = 3;

    /** Cached results younger than this are reused on cold start. */
    public static final long TTL_MS = 30L * 60 * 1000;
    /** Probe concurrency cap (each node gets its own forwarder). */
    public static final int MAX_PARALLEL = 3;
    /** Per-node probe timeout. */
    public static final int TIMEOUT_MS = 6000;
    /** Lightweight reachability target (any HTTP status = reachable). */
    public static final String PROBE_HOST = "www.gstatic.com";
    public static final String PROBE_PATH = "/generate_204";

    public static class Entry {
        public int status = UNKNOWN;
        public long millis = -1;
        public long at = 0;
        public String error = "";

        public Entry() {}
        public Entry(int status, long millis, long at, String error) {
            this.status = status;
            this.millis = millis;
            this.at = at;
            this.error = error == null ? "" : error;
        }
    }

    /** Cache key for a node/account link (display-name fragment ignored). */
    public static String keyOf(String link) {
        return ProxyPool.dedupeKey(link);
    }

    /** True when the cached entry is missing or older than the TTL. */
    public static boolean needsCheck(Entry e, long now, boolean force) {
        if (force) return true;
        if (e == null) return true;
        if (e.status == CHECKING) return false;
        if (e.status == UNKNOWN) return true;
        return now - e.at >= TTL_MS;
    }

    /** Nodes from the pool that should be probed now. */
    public static List<ProxyPool.Node> dueNodes(
            List<ProxyPool.Node> nodes, Map<String, Entry> cache,
            long now, boolean force) {
        List<ProxyPool.Node> out = new ArrayList<>();
        if (nodes == null) return out;
        for (ProxyPool.Node n : nodes) {
            if (n.link == null || n.link.trim().isEmpty()) continue;
            if (needsCheck(cache == null ? null : cache.get(keyOf(n.link)),
                    now, force)) {
                out.add(n);
            }
        }
        return out;
    }

    /** [ok, fail, checking, unknown] over the given nodes. */
    public static int[] summary(List<ProxyPool.Node> nodes,
                                Map<String, Entry> cache) {
        int[] r = new int[4];
        if (nodes == null) return r;
        for (ProxyPool.Node n : nodes) {
            Entry e = cache == null ? null : cache.get(keyOf(n.link));
            int s = e == null ? UNKNOWN : e.status;
            if (s == OK) r[0]++;
            else if (s == FAIL) r[1]++;
            else if (s == CHECKING) r[2]++;
            else r[3]++;
        }
        return r;
    }

    /**
     * Health of the node an account is bound to (matched by link
     * snapshot). Returns null when the account has no node link or the
     * link is not in the pool / never checked.
     */
    public static Entry forAccountLink(String accountLink,
                                       Map<String, Entry> cache) {
        if (accountLink == null || accountLink.trim().isEmpty()
                || cache == null) {
            return null;
        }
        return cache.get(keyOf(accountLink));
    }

    /** Small status label for pool rows / cards. */
    public static String label(Entry e, boolean en) {
        if (e == null || e.status == UNKNOWN) {
            return en ? "Not checked" : "未检测";
        }
        switch (e.status) {
            case CHECKING:
                return en ? "Checking…" : "检测中…";
            case OK:
                return (en ? "● Reachable" : "● 连通")
                        + (e.millis >= 0 ? " · " + e.millis + "ms" : "");
            case FAIL:
                return en ? "● Unreachable" : "● 连不上";
            default:
                return en ? "Not checked" : "未检测";
        }
    }
}
