package com.hirosi.fpbrowser;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

import io.nekohasekai.libbox.BridgeOptions;
import io.nekohasekai.libbox.BridgeSession;
import io.nekohasekai.libbox.CommandServer;
import io.nekohasekai.libbox.CommandServerHandler;
import io.nekohasekai.libbox.ConnectionOwner;
import io.nekohasekai.libbox.ExchangeContext;
import io.nekohasekai.libbox.InterfaceUpdateListener;
import io.nekohasekai.libbox.Libbox;
import io.nekohasekai.libbox.LocalDNSTransport;
import io.nekohasekai.libbox.NeighborUpdateListener;
import io.nekohasekai.libbox.NetworkInterfaceIterator;
import io.nekohasekai.libbox.Notification;
import io.nekohasekai.libbox.OverrideOptions;
import io.nekohasekai.libbox.PlatformInterface;
import io.nekohasekai.libbox.PlatformUser;
import io.nekohasekai.libbox.SetupOptions;
import io.nekohasekai.libbox.ShellSession;
import io.nekohasekai.libbox.StringIterator;
import io.nekohasekai.libbox.SystemProxyStatus;
import io.nekohasekai.libbox.TunOptions;
import io.nekohasekai.libbox.WIFIState;

/**
 * Full flavor: embedded sing-box core (libbox, GPL-3.0) running ONLY a local
 * mixed inbound on 127.0.0.1. No VpnService / TUN: the WebView points at the
 * local SOCKS5 endpoint via ProxyController, so only this browser's traffic
 * goes through the node and it never fights the user's system proxy apps.
 *
 * The core is started on demand for node environments and stopped (service
 * closed) when switching to a direct/plain-proxy environment, so old
 * connections cannot leak into the next environment.
 */
public class SingBoxManager {
    public static final boolean AVAILABLE = true;
    public static final String FLAVOR = "full";

    private static boolean setupDone = false;
    private CommandServer server;
    private boolean running = false;

    public static boolean isAvailable() { return true; }

    public static String version() {
        try {
            return "sing-box " + Libbox.version();
        } catch (Throwable t) {
            return "sing-box（libbox）";
        }
    }

    public static void checkConfig(String configJson) throws Exception {
        Libbox.checkConfig(configJson);
    }

    /**
     * Start or reload the core with the given config. The caller picks the
     * listen port inside the config; returns that port by parsing it back.
     */
    public synchronized int start(Context ctx, String configJson) throws Exception {
        ensureSetup(ctx);
        if (server == null) {
            server = Libbox.newCommandServer(new Handler(), new Platform(ctx));
            server.start();
        }
        server.startOrReloadService(configJson, new OverrideOptions());
        running = true;
        org.json.JSONObject root = new org.json.JSONObject(configJson);
        return root.getJSONArray("inbounds").getJSONObject(0).getInt("listen_port");
    }

    public synchronized void stop() {
        if (server != null && running) {
            try { server.closeService(); } catch (Exception ignored) {}
        }
        running = false;
    }

    private static synchronized void ensureSetup(Context ctx) throws Exception {
        if (setupDone) return;
        File base = new File(ctx.getFilesDir(), "sing-box");
        File work = new File(base, "working");
        File temp = new File(ctx.getCacheDir(), "sing-box-temp");
        base.mkdirs(); work.mkdirs(); temp.mkdirs();
        SetupOptions options = new SetupOptions();
        options.setBasePath(base.getAbsolutePath());
        options.setWorkingPath(work.getAbsolutePath());
        options.setTempPath(temp.getAbsolutePath());
        options.setFixAndroidStack(true);
        options.setLogMaxLines(200);
        options.setAppVersion("0.1.0");
        options.setAppMarketingVersion("0.1.0");
        Libbox.setup(options);
        setupDone = true;
    }

    private static class Handler implements CommandServerHandler {
        @Override public int connectSSHAgent() { return -1; }
        @Override public SystemProxyStatus getSystemProxyStatus() {
            SystemProxyStatus s = new SystemProxyStatus();
            s.setAvailable(false);
            s.setEnabled(false);
            return s;
        }
        @Override public void serviceReload() {}
        @Override public void serviceStop() {}
        @Override public void setSystemProxyEnabled(boolean enabled) {}
        @Override public void triggerNativeCrash() {}
        @Override public void writeDebugMessage(String message) {}
    }

    /** Minimal platform bridge: no TUN, no shell, no notifications. */
    private static class Platform implements PlatformInterface {
        private final Context ctx;
        Platform(Context ctx) { this.ctx = ctx.getApplicationContext(); }

        @Override public void autoDetectInterfaceControl(int fd) {}
        @Override public void cancelNotification(String tag, int id) {}
        @Override public void checkPlatformShell() throws Exception {
            throw new Exception("platform shell not supported");
        }
        @Override public void clearDNSCache() {}
        @Override public void closeDefaultInterfaceMonitor(InterfaceUpdateListener listener) {}
        @Override public void closeNeighborMonitor(NeighborUpdateListener listener) {}
        @Override public BridgeSession createBridge(BridgeOptions options) throws Exception {
            throw new Exception("bridge not supported");
        }
        @Override public ConnectionOwner findConnectionOwner(int ipProtocol, String sourceAddress,
                int sourcePort, String destinationAddress, int destinationPort) throws Exception {
            throw new Exception("findConnectionOwner not supported");
        }
        @Override public NetworkInterfaceIterator getInterfaces() {
            final List<io.nekohasekai.libbox.NetworkInterface> list = new ArrayList<>();
            try {
                Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
                while (ifaces.hasMoreElements()) {
                    NetworkInterface ni = ifaces.nextElement();
                    if (!ni.isUp() || ni.isLoopback()) continue;
                    io.nekohasekai.libbox.NetworkInterface out =
                            new io.nekohasekai.libbox.NetworkInterface();
                    out.setIndex(ni.getIndex());
                    out.setName(ni.getName());
                    out.setMTU(ni.getMTU());
                    List<String> addrs = new ArrayList<>();
                    for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                        addrs.add(a.getHostAddress());
                    }
                    out.setAddresses(stringIterator(addrs));
                    out.setType(ni.getName().startsWith("wlan")
                            ? Libbox.InterfaceTypeWIFI : Libbox.InterfaceTypeCellular);
                    list.add(out);
                }
            } catch (Exception ignored) {
            }
            return new NetworkInterfaceIterator() {
                private int i = 0;
                @Override public boolean hasNext() { return i < list.size(); }
                @Override public io.nekohasekai.libbox.NetworkInterface next() { return list.get(i++); }
            };
        }
        @Override public boolean includeAllNetworks() { return false; }
        @Override public LocalDNSTransport localDNSTransport() {
            // Remote DNS (detour via proxy) is the configured final resolver;
            // this local transport is only a last-resort fallback.
            return new LocalDNSTransport() {
                @Override public void exchange(ExchangeContext context, byte[] message) throws Exception {
                    throw new Exception("local DNS exchange not supported");
                }
                @Override public void lookup(ExchangeContext context, String network, String domain) {
                    try {
                        InetAddress[] addrs = InetAddress.getAllByName(domain);
                        StringBuilder sb = new StringBuilder();
                        for (InetAddress a : addrs) {
                            if (sb.length() > 0) sb.append('\n');
                            sb.append(a.getHostAddress());
                        }
                        context.success(sb.toString());
                    } catch (Exception e) {
                        context.errorCode(2);
                    }
                }
                @Override public boolean raw() { return false; }
            };
        }
        @Override public String lookupSFTPServer() { return ""; }
        @Override public PlatformUser lookupUser(String username) throws Exception {
            throw new Exception("lookupUser not supported");
        }
        @Override public ShellSession openShellSession(PlatformUser user, String command,
                StringIterator environ, String term, int rows, int cols) throws Exception {
            throw new Exception("shell not supported");
        }
        @Override public int openTun(TunOptions options) throws Exception {
            // Deliberate: this app never creates a TUN/VPN interface.
            throw new Exception("TUN not supported in this app");
        }
        @Override public String readSystemSSHHostKey() { return ""; }
        @Override public WIFIState readWIFIState() { return new WIFIState("", ""); }
        @Override public void registerMyInterface(String name) {}
        @Override public void sendNotification(Notification notification) {}
        @Override public void startDefaultInterfaceMonitor(InterfaceUpdateListener listener) {}
        @Override public void startNeighborMonitor(NeighborUpdateListener listener) {}
        @Override public String tailscaleHostname() { return Build.MODEL; }
        @Override public boolean underAppStore() { return false; }
        @Override public boolean underNetworkExtension() { return false; }
        @Override public boolean usePlatformAutoDetectInterfaceControl() { return false; }
        @Override public boolean usePlatformBridge() { return false; }
        @Override public boolean usePlatformShell() { return false; }
    }

    private static StringIterator stringIterator(final List<String> items) {
        return new StringIterator() {
            private int i = 0;
            @Override public boolean hasNext() { return i < items.size(); }
            @Override public int len() { return items.size(); }
            @Override public String next() { return items.get(i++); }
        };
    }
}
