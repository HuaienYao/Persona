package com.hirosi.fpbrowser;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLSocketFactory;

/**
 * Tiny local forwarding proxy (127.0.0.1, ephemeral port).
 *
 * Why it exists: AndroidX ProxyController cannot do proxy authentication,
 * and only speaks HTTP/SOCKS5 to a fixed endpoint. This forwarder accepts
 * HTTP proxy requests + CONNECT from the WebView and relays them through
 * the environment's upstream HTTP / HTTPS / SOCKS5 proxy, adding
 * Proxy-Authorization or SOCKS5 username/password auth as needed.
 * DNS for CONNECT targets is resolved by the upstream proxy, not locally.
 *
 * Used by the lite flavor for all proxy types, and by the full flavor for
 * plain HTTP/HTTPS/SOCKS5 environments (so the sing-box core only runs
 * when a node environment is active).
 */
public class LocalProxy {
    private final String upstreamType; // http | https | socks5
    private final String upstreamHost;
    private final int upstreamPort;
    private final String user;
    private final String pass;

    private ServerSocket server;
    private ExecutorService pool;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private int port = -1;

    public LocalProxy(String type, String host, int port, String user, String pass) {
        this.upstreamType = type;
        this.upstreamHost = host;
        this.upstreamPort = port;
        this.user = user == null ? "" : user;
        this.pass = pass == null ? "" : pass;
    }

    public synchronized int start() throws IOException {
        if (running.get()) return port;
        server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        port = server.getLocalPort();
        pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "local-proxy");
            t.setDaemon(true);
            return t;
        });
        running.set(true);
        Thread accept = new Thread(() -> {
            while (running.get()) {
                try {
                    Socket client = server.accept();
                    pool.execute(() -> handle(client));
                } catch (IOException e) {
                    if (running.get()) {
                        try { Thread.sleep(50); } catch (InterruptedException ignored) {}
                    }
                }
            }
        }, "local-proxy-accept");
        accept.setDaemon(true);
        accept.start();
        return port;
    }

    public synchronized void stop() {
        running.set(false);
        try { if (server != null) server.close(); } catch (IOException ignored) {}
        if (pool != null) pool.shutdownNow();
        server = null;
        port = -1;
    }

    public int getPort() { return port; }

    // ---------------------------------------------------------------- handling
    private void handle(Socket client) {
        Socket upstream = null;
        try {
            client.setTcpNoDelay(true);
            InputStream cin = new BufferedInputStream(client.getInputStream());
            String head = readHead(cin);
            if (head == null) { client.close(); return; }
            String[] lines = head.split("\r\n");
            String[] req = lines[0].split(" ");
            if (req.length < 2) { client.close(); return; }
            String method = req[0];
            String target = req[1];

            if ("CONNECT".equalsIgnoreCase(method)) {
                String[] hp = splitHostPort(target, 443);
                upstream = connectUpstream(hp[0], Integer.parseInt(hp[1]), true);
                OutputStream cout = client.getOutputStream();
                cout.write("HTTP/1.1 200 Connection Established\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                cout.flush();
                relay(client, cin, upstream);
            } else {
                // Plain HTTP absolute-URI request.
                String[] hp = parseAbsolute(target);
                if ("socks5".equals(upstreamType)) {
                    upstream = connectUpstream(hp[0], Integer.parseInt(hp[1]), false);
                    String path = hp[2];
                    StringBuilder sb = new StringBuilder();
                    sb.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
                    for (int i = 1; i < lines.length; i++) {
                        String l = lines[i];
                        if (l.toLowerCase().startsWith("proxy-")) continue;
                        sb.append(l).append("\r\n");
                    }
                    sb.append("\r\n");
                    upstream.getOutputStream().write(sb.toString().getBytes(StandardCharsets.US_ASCII));
                } else {
                    upstream = connectUpstream(hp[0], Integer.parseInt(hp[1]), false);
                    StringBuilder sb = new StringBuilder();
                    sb.append(lines[0]).append("\r\n");
                    for (int i = 1; i < lines.length; i++) {
                        if (lines[i].toLowerCase().startsWith("proxy-authorization")) continue;
                        sb.append(lines[i]).append("\r\n");
                    }
                    String auth = proxyAuthHeader();
                    if (auth != null) sb.append(auth).append("\r\n");
                    sb.append("\r\n");
                    upstream.getOutputStream().write(sb.toString().getBytes(StandardCharsets.US_ASCII));
                }
                upstream.getOutputStream().flush();
                relay(client, cin, upstream);
            }
        } catch (Exception e) {
            System.err.println("LocalProxy handle error: " + e);
            try { client.close(); } catch (IOException ignored) {}
            try { if (upstream != null) upstream.close(); } catch (IOException ignored) {}
        }
    }

    /**
     * Open a socket to the target through the upstream proxy.
     * For HTTP(S) upstream + CONNECT, issues CONNECT with auth.
     * For HTTP(S) upstream + plain HTTP, returns socket to the proxy itself
     * (request is forwarded in absolute form by the caller).
     */
    private Socket connectUpstream(String targetHost, int targetPort, boolean isConnect)
            throws IOException {
        if ("socks5".equals(upstreamType)) {
            Socket s = new Socket();
            s.connect(new InetSocketAddress(upstreamHost, upstreamPort), 15000);
            s.setTcpNoDelay(true);
            socks5Handshake(s, targetHost, targetPort);
            return s;
        }
        Socket s = new Socket();
        s.connect(new InetSocketAddress(upstreamHost, upstreamPort), 15000);
        s.setTcpNoDelay(true);
        if ("https".equals(upstreamType)) {
            s = ((SSLSocketFactory) SSLSocketFactory.getDefault())
                    .createSocket(s, upstreamHost, upstreamPort, true);
            ((javax.net.ssl.SSLSocket) s).startHandshake();
        }
        if (isConnect) {
            StringBuilder sb = new StringBuilder();
            sb.append("CONNECT ").append(targetHost).append(':').append(targetPort)
                    .append(" HTTP/1.1\r\n");
            sb.append("Host: ").append(targetHost).append(':').append(targetPort).append("\r\n");
            String auth = proxyAuthHeader();
            if (auth != null) sb.append(auth).append("\r\n");
            sb.append("Proxy-Connection: keep-alive\r\n\r\n");
            OutputStream out = s.getOutputStream();
            out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String respHead = readHead(new BufferedInputStream(s.getInputStream()));
            // Note: readHead consumed exactly the header; any buffered bytes
            // beyond it would be a problem, but a CONNECT 200 has no body and
            // the TLS ServerHello only arrives after we relay ClientHello.
            if (respHead == null || !respHead.contains(" 200")) {
                s.close();
                throw new IOException("上游代理 CONNECT 失败: "
                        + (respHead == null ? "无响应" : respHead.split("\r\n")[0]));
            }
        }
        return s;
    }

    private void socks5Handshake(Socket s, String targetHost, int targetPort) throws IOException {
        InputStream in = s.getInputStream();
        OutputStream out = s.getOutputStream();
        boolean hasAuth = !user.isEmpty();
        if (hasAuth) out.write(new byte[]{0x05, 0x02, 0x00, 0x02});
        else out.write(new byte[]{0x05, 0x01, 0x00});
        out.flush();
        byte[] resp = readN(in, 2);
        if (resp[0] != 0x05) throw new IOException("SOCKS5 握手失败");
        if (resp[1] == 0x02) {
            byte[] u = user.getBytes(StandardCharsets.UTF_8);
            byte[] p = pass.getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            b.write(0x01); b.write(u.length); b.write(u); b.write(p.length); b.write(p);
            out.write(b.toByteArray());
            out.flush();
            byte[] ar = readN(in, 2);
            if (ar[1] != 0x00) throw new IOException("SOCKS5 认证失败（账号/密码错误）");
        } else if (resp[1] != 0x00) {
            throw new IOException("SOCKS5 代理拒绝连接，方法=" + resp[1]);
        }
        byte[] hostBytes = targetHost.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream req = new ByteArrayOutputStream();
        req.write(0x05); req.write(0x01); req.write(0x00);
        req.write(0x03); req.write(hostBytes.length); req.write(hostBytes);
        req.write((targetPort >> 8) & 0xff); req.write(targetPort & 0xff);
        out.write(req.toByteArray());
        out.flush();
        byte[] head = readN(in, 4);
        if (head[1] != 0x00) throw new IOException("SOCKS5 连接目标失败，状态=" + head[1]);
        int atyp = head[3];
        if (atyp == 0x01) readN(in, 4 + 2);
        else if (atyp == 0x03) { int len = in.read(); readN(in, len + 2); }
        else if (atyp == 0x04) readN(in, 16 + 2);
    }

    private String proxyAuthHeader() {
        if (user.isEmpty()) return null;
        String token = Base64.getEncoder().encodeToString(
                (user + ":" + pass).getBytes(StandardCharsets.UTF_8));
        return "Proxy-Authorization: Basic " + token;
    }

    private void relay(Socket client, InputStream cin, Socket upstream) {
        Thread up = new Thread(() -> pump(cin, upstream), "proxy-up");
        up.setDaemon(true);
        up.start();
        try {
            pump(upstream.getInputStream(), client);
        } catch (IOException ignored) {
        } finally {
            try { client.close(); } catch (IOException ignored) {}
            try { upstream.close(); } catch (IOException ignored) {}
        }
    }

    private void pump(InputStream in, Socket outSock) {
        byte[] buf = new byte[16384];
        try {
            OutputStream out = outSock.getOutputStream();
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {
        } finally {
            try { outSock.shutdownOutput(); } catch (IOException ignored) {}
        }
    }

    // ---------------------------------------------------------------- parsing
    /** Read HTTP header block terminated by CRLFCRLF. Returns without terminator. */
    public static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int state = 0;
        int c;
        while ((c = in.read()) != -1) {
            b.write(c);
            if (b.size() > 65536) throw new IOException("请求头过大");
            if (state == 0 && c == '\r') state = 1;
            else if (state == 1 && c == '\n') state = 2;
            else if (state == 2 && c == '\r') state = 3;
            else if (state == 3 && c == '\n') {
                byte[] raw = b.toByteArray();
                return new String(raw, 0, raw.length - 4, StandardCharsets.US_ASCII);
            } else state = (c == '\r') ? 1 : 0;
        }
        return b.size() == 0 ? null : b.toString("US-ASCII");
    }

    private static byte[] readN(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) throw new IOException("连接提前关闭");
            off += r;
        }
        return buf;
    }

    public static String[] splitHostPort(String hp, int defaultPort) {
        hp = hp.trim();
        if (hp.startsWith("[")) {
            int end = hp.indexOf(']');
            String host = hp.substring(1, end);
            int port = defaultPort;
            if (hp.length() > end + 1 && hp.charAt(end + 1) == ':') {
                port = Integer.parseInt(hp.substring(end + 2));
            }
            return new String[]{host, String.valueOf(port)};
        }
        int colon = hp.lastIndexOf(':');
        if (colon < 0) return new String[]{hp, String.valueOf(defaultPort)};
        return new String[]{hp.substring(0, colon), hp.substring(colon + 1)};
    }

    /** Returns [host, port, path] for an absolute http URI. */
    public static String[] parseAbsolute(String target) {
        String t = target;
        int schemeEnd = t.indexOf("://");
        if (schemeEnd >= 0) t = t.substring(schemeEnd + 3);
        int slash = t.indexOf('/');
        String authority = slash >= 0 ? t.substring(0, slash) : t;
        String path = slash >= 0 ? t.substring(slash) : "/";
        int at = authority.lastIndexOf('@');
        if (at >= 0) authority = authority.substring(at + 1);
        String[] hp = splitHostPort(authority, 80);
        return new String[]{hp[0], hp[1], path};
    }
}
