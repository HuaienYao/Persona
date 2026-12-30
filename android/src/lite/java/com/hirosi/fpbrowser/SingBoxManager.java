package com.hirosi.fpbrowser;

import android.content.Context;

/**
 * Lite flavor stub: no embedded sing-box core (keeps APK at a few MB).
 * Node environments (VLESS/VMess/...) need the full flavor; HTTP/HTTPS/
 * SOCKS5 environments work via LocalProxy in both flavors.
 */
public class SingBoxManager {
    public static final boolean AVAILABLE = false;
    public static final String FLAVOR = "lite";

    public static boolean isAvailable() { return false; }

    public static String version() { return "lite（无 sing-box 内核）"; }

    /** Returns local mixed-inbound port. Never called successfully in lite. */
    public synchronized int start(Context ctx, String configJson) throws Exception {
        throw new IllegalStateException(
                "lite 版不含 sing-box 内核，VLESS/VMess 等节点请安装 full 版；"
                        + "HTTP/HTTPS/SOCKS5 代理在 lite 版可正常使用。");
    }

    public synchronized void stop() {}

    public static void checkConfig(String configJson) throws Exception {
        // Structural check only in lite; full flavor uses libbox checkConfig.
        new org.json.JSONObject(configJson);
    }
}
