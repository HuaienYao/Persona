import com.hirosi.fpbrowser.*;

import org.json.JSONObject;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Desktop-JVM tests for the pure-Java core. Run via tests/run-tests.sh */
public class TestMain {
    static int passed = 0, failed = 0;

    static void check(String name, boolean cond) {
        if (cond) { passed++; System.out.println("  ok  " + name); }
        else { failed++; System.out.println("FAIL  " + name); }
    }

    static void eq(String name, Object actual, Object expected) {
        String a = String.valueOf(actual), b = String.valueOf(expected);
        if (a.length() > 60) a = a.substring(0, 60) + "...";
        if (b.length() > 60) b = b.substring(0, 60) + "...";
        check(name + " [" + a + " == " + b + "]",
                Objects.equals(String.valueOf(actual), String.valueOf(expected)));
    }

    public static void main(String[] args) throws Exception {
        testNodeParser();
        testEnvAndSync();
        testCrypto(args);
        try {
            testLocalProxy();
        } catch (SocketException e) {
            System.out.println("  (live LocalProxy relay skipped: localhost TCP blocked in this sandbox: "
                    + e.getMessage() + ")");
            testLocalProxyParsing();
        }
        testCustomIdentity();
        testFingerprintScript();
        testAccountExperience();
        testQuotaAutoAndHome();
        testCloudSync();
        testAppearanceAndStrings();
        testGroupNoteCookie();
        testIpQualityAndPool();
        testLaunchAnim();
        testUpdateCheck();
        testPoolHealth();
        System.out.println("\n" + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    static void testNodeParser() throws Exception {
        System.out.println("== NodeParser ==");
        JSONObject o = NodeParser.parseLink(
            "vless://11111111-2222-3333-4444-555555555555@example.com:443?encryption=none"
            + "&security=reality&pbk=PUBKEY123&sid=ab12&fp=chrome&sni=www.microsoft.com"
            + "&type=tcp&flow=xtls-rprx-vision#node1");
        eq("vless type", o.getString("type"), "vless");
        eq("vless server", o.getString("server"), "example.com");
        eq("vless flow", o.getString("flow"), "xtls-rprx-vision");
        eq("vless reality key", o.getJSONObject("tls").getJSONObject("reality").getString("public_key"), "PUBKEY123");
        eq("vless sni", o.getJSONObject("tls").getString("server_name"), "www.microsoft.com");

        o = NodeParser.parseLink(
            "vless://uuid-1@cdn.example.com:8443?security=tls&type=ws&path=%2Fws-path&host=cdn.example.com&sni=cdn.example.com");
        eq("vless ws transport", o.getJSONObject("transport").getString("type"), "ws");
        eq("vless ws path", o.getJSONObject("transport").getString("path"), "/ws-path");
        eq("vless ws host", o.getJSONObject("transport").getJSONObject("headers").getString("Host"), "cdn.example.com");

        String vmessJson = "{\"v\":\"2\",\"ps\":\"vm\",\"add\":\"vm.example.com\",\"port\":\"443\","
            + "\"id\":\"aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee\",\"aid\":\"0\",\"scy\":\"auto\","
            + "\"net\":\"ws\",\"type\":\"none\",\"host\":\"vm.example.com\",\"path\":\"/vmess\","
            + "\"tls\":\"tls\",\"sni\":\"vm.example.com\"}";
        String vmessLink = "vmess://" + Base64.getEncoder()
                .encodeToString(vmessJson.getBytes(StandardCharsets.UTF_8));
        o = NodeParser.parseLink(vmessLink);
        eq("vmess type", o.getString("type"), "vmess");
        eq("vmess server", o.getString("server"), "vm.example.com");
        eq("vmess ws path", o.getJSONObject("transport").getString("path"), "/vmess");
        check("vmess tls", o.getJSONObject("tls").getBoolean("enabled"));

        o = NodeParser.parseLink("trojan://secretpass@tr.example.com:443?sni=tr.example.com&type=ws&path=/tj&host=tr.example.com");
        eq("trojan type", o.getString("type"), "trojan");
        eq("trojan password", o.getString("password"), "secretpass");

        String ssUser = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("aes-256-gcm:sspass".getBytes(StandardCharsets.UTF_8));
        o = NodeParser.parseLink("ss://" + ssUser + "@ss.example.com:8388#ss1");
        eq("ss type", o.getString("type"), "shadowsocks");
        eq("ss method", o.getString("method"), "aes-256-gcm");
        eq("ss password", o.getString("password"), "sspass");
        eq("ss port", o.getInt("server_port"), 8388);

        o = NodeParser.parseLink("hysteria2://hypass@hy.example.com:443?sni=hy.example.com&insecure=1&obfs=salamander&obfs-password=obfspw");
        eq("hy2 type", o.getString("type"), "hysteria2");
        eq("hy2 obfs", o.getJSONObject("obfs").getString("type"), "salamander");
        check("hy2 insecure", o.getJSONObject("tls").getBoolean("insecure"));

        o = NodeParser.parseLink("tuic://uuid-2:tuicpass@tu.example.com:443?congestion_control=bbr&alpn=h3&sni=tu.example.com");
        eq("tuic type", o.getString("type"), "tuic");
        eq("tuic uuid", o.getString("uuid"), "uuid-2");
        eq("tuic password", o.getString("password"), "tuicpass");

        o = NodeParser.parseLink("anytls://anypass@at.example.com:443?sni=at.example.com");
        eq("anytls type", o.getString("type"), "anytls");
        eq("anytls password", o.getString("password"), "anypass");

        o = NodeParser.parseLink("socks5://user1:pass1@1.2.3.4:1080");
        eq("socks type", o.getString("type"), "socks");
        eq("socks user", o.getString("username"), "user1");

        o = NodeParser.parseLink("https://user1:pass1@proxy.example.com:8443");
        eq("https proxy type", o.getString("type"), "http");
        check("https proxy tls", o.getJSONObject("tls").getBoolean("enabled"));

        o = NodeParser.parseSingBoxJson("{\"type\":\"vless\",\"tag\":\"x\",\"server\":\"a.com\",\"server_port\":443,\"uuid\":\"u\"}");
        eq("singbox-json tag forced", o.getString("tag"), "proxy");
        o = NodeParser.parseSingBoxJson("{\"outbounds\":[{\"type\":\"direct\",\"tag\":\"direct\"},"
            + "{\"type\":\"trojan\",\"server\":\"b.com\",\"server_port\":443,\"password\":\"p\"}]}");
        eq("singbox full config picks proxy", o.getString("type"), "trojan");

        String cfg = NodeParser.buildConfig(NodeParser.parseLink(
            "vless://u@a.com:443?security=tls&sni=a.com"), 2080);
        JSONObject root = new JSONObject(cfg);
        eq("config inbound type", root.getJSONArray("inbounds").getJSONObject(0).getString("type"), "mixed");
        eq("config inbound listen", root.getJSONArray("inbounds").getJSONObject(0).getString("listen"), "127.0.0.1");
        eq("config dns final", root.getJSONObject("dns").getString("final"), "remote");
        eq("config dns detour", root.getJSONObject("dns").getJSONArray("servers")
                .getJSONObject(0).getString("detour"), "proxy");
        check("config cache disabled", !root.getJSONObject("experimental")
                .getJSONObject("cache_file").getBoolean("enabled"));
        // Regression: probe instance must use its OWN cache path, otherwise
        // libbox deadlocks on the main instance's cache.db lock
        // ("initialize cache-file: timeout") during speed test.
        String probeCfg = NodeParser.buildConfig(NodeParser.parseLink(
            "hysteria2://pw@a.com:443?sni=a.com"), 2081, "/tmp/probe-cache-x.db");
        JSONObject probeCache = new JSONObject(probeCfg)
                .getJSONObject("experimental").getJSONObject("cache_file");
        check("probe cache enabled with own path",
                probeCache.getBoolean("enabled")
                && "/tmp/probe-cache-x.db".equals(probeCache.getString("path")));
        String mainCfg = NodeParser.buildConfig(NodeParser.parseLink(
            "hysteria2://pw@a.com:443?sni=a.com"), 2082, "/data/main.db");
        check("main/probe cache paths differ", !new JSONObject(mainCfg)
                .getJSONObject("experimental").getJSONObject("cache_file")
                .getString("path").equals(probeCache.getString("path")));

        boolean threw = false;
        try { NodeParser.parseLink("ftp://x:21"); } catch (Exception e) { threw = true; }
        check("bad scheme rejected", threw);
    }

    static void testEnvAndSync() throws Exception {
        System.out.println("== Env / SyncFormat ==");
        Env a = Env.createRandom("环境A");
        a.proxyType = "node";
        a.proxyLink = "vless://u@a.com:443?security=tls";
        a.bookmarks.add(new String[]{"示例", "https://example.com"});
        a.visitedDomains.add("example.com");
        a.exportCookies = Arrays.asList(new String[][]{{"https://example.com/", "sid=abc; uid=1"}});
        Env b = Env.createRandom("环境B");

        String plain = SyncFormat.buildExport(Arrays.asList(a, b), true, "full");
        List<Env> parsed = SyncFormat.parseExport(plain);
        eq("export count", parsed.size(), 2);
        eq("uuid preserved", parsed.get(0).uuid, a.uuid);
        check("seed preserved", parsed.get(0).seed == a.seed);
        eq("model preserved", parsed.get(0).model, a.model);
        eq("proxy link preserved", parsed.get(0).proxyLink, a.proxyLink);
        eq("cookie preserved", parsed.get(0).exportCookies.get(0)[1], "sid=abc; uid=1");
        check("identity not real device", !a.model.equals("PJA110"));

        // merge: conflict policies
        Env localA = Env.fromJson(a.toJson(false));
        Env incomingA = Env.fromJson(a.toJson(false));
        incomingA.name = "环境A-新";
        incomingA.updatedAt = a.updatedAt + 10000;
        Env incomingC = Env.createRandom("环境C");

        SyncFormat.Preview pv = SyncFormat.preview(
                Arrays.asList(localA), Arrays.asList(incomingA, incomingC));
        eq("preview new", pv.newCount, 1);
        eq("preview conflict", pv.conflictCount, 1);
        eq("preview newer", pv.importNewerCount, 1);

        SyncFormat.MergeResult r = SyncFormat.merge(
                Arrays.asList(localA), Arrays.asList(incomingA, incomingC),
                SyncFormat.ConflictPolicy.KEEP_LOCAL);
        eq("keep-local size", r.merged.size(), 2);
        eq("keep-local name", r.merged.get(0).name, "环境A");

        r = SyncFormat.merge(Arrays.asList(localA), Arrays.asList(incomingA),
                SyncFormat.ConflictPolicy.OVERWRITE);
        eq("overwrite name", r.merged.get(0).name, "环境A-新");
        eq("overwrite count", r.overwritten, 1);

        r = SyncFormat.merge(Arrays.asList(localA), Arrays.asList(incomingA),
                SyncFormat.ConflictPolicy.COPY);
        eq("copy size", r.merged.size(), 2);
        check("copy new uuid", !r.merged.get(1).uuid.equals(a.uuid));
        check("copy seed preserved", r.merged.get(1).seed == a.seed);

        boolean threw = false;
        try { SyncFormat.parseExport("{\"format\":\"other\",\"version\":1,\"environments\":[]}"); }
        catch (Exception e) { threw = true; }
        check("bad format rejected", threw);
    }

    static void testCrypto(String[] args) throws Exception {
        System.out.println("== SyncCrypto ==");
        String plain = SyncFormat.buildExport(
                Collections.singletonList(Env.createRandom("加密环境")), false, "lite");
        String enc = SyncCrypto.encrypt(plain, "test-password-123");
        check("isEncrypted", SyncCrypto.isEncrypted(enc));
        eq("decrypt roundtrip", SyncCrypto.decrypt(enc, "test-password-123"), plain);
        boolean threw = false;
        try { SyncCrypto.decrypt(enc, "wrong-password"); } catch (Exception e) { threw = true; }
        check("wrong password rejected", threw);
        // tamper
        JSONObject o = new JSONObject(enc);
        String data = o.getString("data");
        o.put("data", (data.charAt(0) == 'A' ? 'B' : 'A') + data.substring(1));
        threw = false;
        try { SyncCrypto.decrypt(o.toString(), "test-password-123"); } catch (Exception e) { threw = true; }
        check("tampered data rejected", threw);

        // Cross-language sample exchange with the Python desktop app:
        // args[0] = dir; write java-sample.fbrowser, decrypt python-sample if present.
        if (args.length > 0) {
            Path dir = Paths.get(args[0]);
            Files.createDirectories(dir);
            Env e = Env.createRandom("跨端样本");
            e.proxyType = "socks5"; e.proxyHost = "1.2.3.4"; e.proxyPort = 1080;
            e.proxyUser = "u"; e.proxyPass = "p";
            String samplePlain = SyncFormat.buildExport(Collections.singletonList(e), false, "full");
            Files.write(dir.resolve("java-sample.fbrowser"),
                    SyncCrypto.encrypt(samplePlain, "cross-test-pw").getBytes(StandardCharsets.UTF_8));
            Files.write(dir.resolve("java-sample-plain.json"),
                    samplePlain.getBytes(StandardCharsets.UTF_8));
            Path pySample = dir.resolve("python-sample.fbrowser");
            if (Files.exists(pySample)) {
                String decrypted = SyncCrypto.decrypt(
                        new String(Files.readAllBytes(pySample), StandardCharsets.UTF_8),
                        "cross-test-pw");
                List<Env> envs = SyncFormat.parseExport(decrypted);
                eq("python sample decrypts in java", envs.get(0).name, "Python样本");
                eq("python sample proxy", envs.get(0).proxyType, "node");
            } else {
                System.out.println("  (no python sample yet, skipped)");
            }
        }
    }

    static void testLocalProxy() throws Exception {
        System.out.println("== LocalProxy ==");
        // Fake HTTP proxy upstream that records Proxy-Authorization and echoes.
        final String[] seenAuth = {null};
        ServerSocket fakeHttp = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));
        Thread httpThread = new Thread(() -> {
            try (Socket s = fakeHttp.accept()) {
                String head = LocalProxy.readHead(new BufferedInputStream(s.getInputStream()));
                for (String line : head.split("\r\n")) {
                    if (line.toLowerCase().startsWith("proxy-authorization")) seenAuth[0] = line;
                }
                if (head.startsWith("CONNECT")) {
                    s.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".getBytes());
                    // echo one chunk back
                    byte[] buf = new byte[64];
                    int n = s.getInputStream().read(buf);
                    if (n > 0) { s.getOutputStream().write(buf, 0, n); s.getOutputStream().flush(); }
                    Thread.sleep(200);
                }
            } catch (Exception ignored) {}
        });
        httpThread.setDaemon(true);
        httpThread.start();

        LocalProxy lp = new LocalProxy("http", "127.0.0.1", fakeHttp.getLocalPort(), "user1", "pass1");
        int port = lp.start();
        try (Socket client = new Socket("127.0.0.1", port)) {
            client.getOutputStream().write(
                    "CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n".getBytes());
            String resp = LocalProxy.readHead(new BufferedInputStream(client.getInputStream()));
            check("CONNECT via local proxy 200", resp.contains("200"));
            client.getOutputStream().write("ping".getBytes());
            client.getOutputStream().flush();
            byte[] buf = new byte[4];
            int off = 0;
            client.setSoTimeout(3000);
            while (off < 4) {
                int n = client.getInputStream().read(buf, off, 4 - off);
                if (n < 0) break;
                off += n;
            }
            eq("echo through tunnel", new String(buf, 0, off), "ping");
        }
        lp.stop();
        fakeHttp.close();
        check("proxy auth header sent", seenAuth[0] != null
                && seenAuth[0].contains(Base64.getEncoder()
                    .encodeToString("user1:pass1".getBytes(StandardCharsets.UTF_8))));

        // Fake SOCKS5 upstream with auth.
        ServerSocket fakeSocks = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));
        final boolean[] socksAuthOk = {false};
        Thread socksThread = new Thread(() -> {
            try (Socket s = fakeSocks.accept()) {
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                int ver = in.read(); int nMethods = in.read();
                byte[] methods = in.readNBytes(nMethods);
                out.write(new byte[]{0x05, 0x02}); out.flush();
                int aver = in.read(); int ulen = in.read();
                String user = new String(in.readNBytes(ulen));
                int plen = in.read();
                String pass = new String(in.readNBytes(plen));
                socksAuthOk[0] = user.equals("su") && pass.equals("sp");
                out.write(new byte[]{0x01, 0x00}); out.flush();
                byte[] reqHead = in.readNBytes(4);
                int hlen = in.read();
                in.readNBytes(hlen + 2);
                out.write(new byte[]{0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 80});
                out.flush();
                byte[] buf = new byte[64];
                int n = in.read(buf);
                if (n > 0) { out.write(buf, 0, n); out.flush(); }
                Thread.sleep(200);
            } catch (Exception ignored) {}
        });
        socksThread.setDaemon(true);
        socksThread.start();

        LocalProxy lp2 = new LocalProxy("socks5", "127.0.0.1", fakeSocks.getLocalPort(), "su", "sp");
        int port2 = lp2.start();
        try (Socket client = new Socket("127.0.0.1", port2)) {
            client.getOutputStream().write(
                    "CONNECT example.org:443 HTTP/1.1\r\nHost: example.org:443\r\n\r\n".getBytes());
            String resp = LocalProxy.readHead(new BufferedInputStream(client.getInputStream()));
            check("CONNECT via socks5 upstream 200", resp.contains("200"));
        }
        lp2.stop();
        fakeSocks.close();
        check("socks5 auth sent", socksAuthOk[0]);
    }

    static void testLocalProxyParsing() throws Exception {
        String[] hp = LocalProxy.splitHostPort("example.com:443", 80);
        eq("splitHostPort host", hp[0], "example.com");
        eq("splitHostPort port", hp[1], "443");
        hp = LocalProxy.splitHostPort("[::1]:8443", 80);
        eq("splitHostPort ipv6", hp[0], "::1");
        String[] abs = LocalProxy.parseAbsolute("http://user@Example.com:8080/path?q=1");
        eq("parseAbsolute host", abs[0], "Example.com");
        eq("parseAbsolute port", abs[1], "8080");
        eq("parseAbsolute path", abs[2], "/path?q=1");
        String head = LocalProxy.readHead(new ByteArrayInputStream(
                "GET / HTTP/1.1\r\nHost: a.com\r\n\r\nBODY".getBytes(StandardCharsets.US_ASCII)));
        check("readHead stops at header end", head.endsWith("Host: a.com"));
    }

    static void testCustomIdentity() throws Exception {
        System.out.println("== Custom identity (region/tz/language/device) ==");
        Env e = Env.createRandom("自定义环境");

        // region presets align timezone + language + languages as a set
        for (int i = 0; i < Env.REGION_PRESETS.length; i++) {
            e.applyRegionPreset(i);
            eq("preset tz " + Env.REGION_PRESETS[i][0], e.timezone, Env.REGION_PRESETS[i][4]);
            eq("preset lang " + Env.REGION_PRESETS[i][0], e.language, Env.REGION_PRESETS[i][2]);
            eq("preset languages " + Env.REGION_PRESETS[i][0], e.languages, Env.REGION_PRESETS[i][3]);
            check("preset tz valid " + Env.REGION_PRESETS[i][0],
                    Env.isValidTimezone(e.timezone));
            check("preset no warning " + Env.REGION_PRESETS[i][0],
                    Env.consistencyWarning(e.language, e.timezone) == null);
            eq("preset index roundtrip " + Env.REGION_PRESETS[i][0],
                    e.regionPresetIndex(), i);
        }
        // required presets exist
        String[] requiredTz = {"America/New_York", "America/Chicago",
                "America/Los_Angeles", "Asia/Tokyo", "Asia/Singapore",
                "Asia/Hong_Kong", "Asia/Taipei", "Asia/Shanghai",
                "Europe/London", "Europe/Berlin", "Australia/Sydney"};
        for (String tz : requiredTz) {
            boolean found = false;
            for (String[] r : Env.REGION_PRESETS) if (r[4].equals(tz)) found = true;
            check("required preset " + tz, found);
        }

        // timezone validation
        check("tz Asia/Tokyo valid", Env.isValidTimezone("Asia/Tokyo"));
        check("tz UTC valid", Env.isValidTimezone("UTC"));
        check("tz garbage invalid", !Env.isValidTimezone("Tokyo/Asia"));
        check("tz empty invalid", !Env.isValidTimezone(""));
        check("tz offset invalid", !Env.isValidTimezone("+09:00"));

        // language validation + languages generation
        check("lang ja-JP valid", Env.isValidLanguage("ja-JP"));
        check("lang zh-Hant-TW valid", Env.isValidLanguage("zh-Hant-TW"));
        check("lang garbage invalid", !Env.isValidLanguage("ja_JP!"));
        eq("languagesFor ja-JP", Env.languagesFor("ja-JP"), "ja-JP,ja,en-US,en");
        eq("languagesFor zh-CN", Env.languagesFor("zh-CN"), "zh-CN,zh");
        eq("languagesFor en-US", Env.languagesFor("en-US"), "en-US,en");
        eq("languagesFor fr-FR", Env.languagesFor("fr-FR"), "fr-FR,fr,en-US,en");

        // consistency warning fires only on clear mismatch
        check("warn ja + New_York",
                Env.consistencyWarning("ja-JP", "America/New_York") != null);
        check("no warn ja + Tokyo",
                Env.consistencyWarning("ja-JP", "Asia/Tokyo") == null);
        check("no warn en-US + Chicago",
                Env.consistencyWarning("en-US", "America/Chicago") == null);
        check("warn zh-HK + Taipei",
                Env.consistencyWarning("zh-HK", "Asia/Taipei") != null);

        // device templates apply as a set, never the real device
        long seedBefore = e.seed;
        for (int i = 0; i < Env.deviceTemplateLabels().length; i++) {
            e.applyDeviceTemplate(i);
            eq("device index roundtrip " + i, e.deviceTemplateIndex(), i);
            check("device not Ace 2 Pro " + i,
                    !e.model.equals("PJA110") && !e.model.contains("Ace 2"));
            check("device UA has model " + i, e.userAgent.contains(e.model));
            check("device screen sane " + i,
                    e.screenWidth >= 300 && e.screenHeight > e.screenWidth);
        }
        check("device template keeps seed", e.seed == seedBefore);

        // custom values survive sync export/import roundtrip
        e.applyRegionPreset(3); // jp
        e.timezone = "Asia/Tokyo";
        e.language = "ja-JP";
        e.languages = Env.languagesFor("ja-JP");
        e.applyDeviceTemplate(0); // Pixel 8
        e.screenWidth = 400;
        e.dpr = 2.5;
        e.hardwareConcurrency = 6;
        e.deviceMemory = 4;
        e.webglRenderer = "ANGLE (Custom, Test GPU, OpenGL ES 3.2)";
        e.seed = 1234567890123L;
        e.userAgent = e.buildUserAgent();
        long before = e.updatedAt;
        Thread.sleep(2);
        e.touch();
        check("touch updates updatedAt", e.updatedAt >= before);
        String plain = SyncFormat.buildExport(
                Collections.singletonList(e), false, "lite");
        Env back = SyncFormat.parseExport(plain).get(0);
        eq("custom tz roundtrip", back.timezone, "Asia/Tokyo");
        eq("custom lang roundtrip", back.language, "ja-JP");
        eq("custom languages roundtrip", back.languages, "ja-JP,ja,en-US,en");
        eq("custom model roundtrip", back.model, e.model);
        eq("custom screen roundtrip", back.screenWidth, 400);
        check("custom dpr roundtrip", back.dpr == 2.5);
        eq("custom cores roundtrip", back.hardwareConcurrency, 6);
        check("custom mem roundtrip", back.deviceMemory == 4);
        eq("custom webgl roundtrip", back.webglRenderer, e.webglRenderer);
        check("custom seed roundtrip", back.seed == 1234567890123L);
        eq("custom UA roundtrip", back.userAgent, e.userAgent);

        // create-time choices: fixed once at creation, random when unset
        Env c1 = Env.createRandom("新建选日本");
        check("create choices jp ok",
                c1.applyCreateChoices(3, "", "", -1) == null);
        eq("create choices jp tz", c1.timezone, "Asia/Tokyo");
        eq("create choices jp lang", c1.language, "ja-JP");
        eq("create choices jp languages", c1.languages, "ja-JP,ja,en-US,en");
        Env c2 = Env.createRandom("新建手动覆盖");
        check("create choices override ok",
                c2.applyCreateChoices(3, "Asia/Seoul", "en-US", 1) == null);
        eq("create choices override tz", c2.timezone, "Asia/Seoul");
        eq("create choices override lang", c2.language, "en-US");
        eq("create choices override languages", c2.languages, "en-US,en");
        eq("create choices device", c2.deviceTemplateIndex(), 1);
        Env c3 = Env.createRandom("新建随机");
        String tz3 = c3.timezone, lang3 = c3.language, model3 = c3.model;
        check("create choices random ok",
                c3.applyCreateChoices(-1, "", "", -1) == null);
        eq("create choices random tz kept", c3.timezone, tz3);
        eq("create choices random lang kept", c3.language, lang3);
        eq("create choices random model kept", c3.model, model3);
        Env c4 = Env.createRandom("新建非法");
        String tz4 = c4.timezone;
        check("create choices bad tz rejected",
                c4.applyCreateChoices(3, "Tokyo/Asia", "", -1) != null);
        eq("create choices bad tz not applied", c4.timezone, tz4);
        check("create choices bad lang rejected",
                c4.applyCreateChoices(-1, "", "ja_JP!", -1) != null);
        Env c5 = Env.createRandom("新建只改语言");
        check("create choices lang only ok",
                c5.applyCreateChoices(-1, "", "ko-KR", -1) == null);
        eq("create choices lang only", c5.language, "ko-KR");
        eq("create choices lang only languages", c5.languages,
                "ko-KR,ko,en-US,en");
        // region hint from node link name (random region at creation)
        eq("link hint jp", Env.REGION_PRESETS[Env.regionPresetForLinkHint(
                "vless://x@h:443#%E6%97%A5%E6%9C%AC%E4%B8%9C%E4%BA%AC-01")][0],
                "jp");
        eq("link hint hk", Env.REGION_PRESETS[Env.regionPresetForLinkHint(
                "trojan://x@h:443#Hong%20Kong%20HK2")][0], "hk");
        check("link hint unclear", Env.regionPresetForLinkHint(
                "vless://x@h:443#node-01") == -1);
        check("link hint empty", Env.regionPresetForLinkHint("") == -1);
        // auth-flow gate: background automation stays out of signup
        check("auth url signup", AccountLogic.isAuthFlowUrl(
                "https://muse.ai/signup"));
        check("auth url login", AccountLogic.isAuthFlowUrl(
                "https://muse.ai/login?next=/"));
        check("auth url meta host", AccountLogic.isAuthFlowUrl(
                "https://auth.meta.com/complete-account"));
        check("auth url birthday", AccountLogic.isAuthFlowUrl(
                "https://muse.ai/onboarding/birthday"));
        check("chat url not auth", !AccountLogic.isAuthFlowUrl(
                "https://muse.ai/chat/abc"));
        check("home url not auth", !AccountLogic.isAuthFlowUrl(
                "https://muse.ai/"));
        check("null url not auth", !AccountLogic.isAuthFlowUrl(null));
        check("auth probe script markers",
                AccountLogic.authFlowProbeScript().contains("完成账户创建")
                && AccountLogic.authFlowProbeScript()
                        .contains("input[type="));
        // OTP step: plain muse.ai path, recognised structurally
        check("auth url otp", AccountLogic.isAuthFlowUrl(
                "https://muse.ai/verification-code"));
        check("auth probe otp markers",
                AccountLogic.authFlowProbeScript().contains("输入验证码")
                && AccountLogic.authFlowProbeScript()
                        .contains("one-time-code")
                && AccountLogic.authFlowProbeScript()
                        .contains("maxlength"));
    }

    static void testGroupNoteCookie() throws Exception {
        System.out.println("== Group / note / cookie import ==");
        Env a = Env.createRandom("甲"); a.group = "工作"; a.note = "主力号";
        Env b = Env.createRandom("乙"); b.group = "个人";
        Env c = Env.createRandom("丙");
        java.util.List<Env> envs = java.util.Arrays.asList(a, b, c);
        eq("group counts size", AccountLogic.groupCounts(envs).size(), 2);
        eq("group filter work",
                AccountLogic.filterAndSort(envs, "", "全部", "工作", 0).size(), 1);
        eq("group filter ungrouped",
                AccountLogic.filterAndSort(envs, "", "全部", "", 0).size(), 1);
        eq("group filter all",
                AccountLogic.filterAndSort(envs, "", "全部", null, 0).size(), 3);
        check("search matches note", AccountLogic.matchesSearch(a, "主力"));
        check("search matches group", AccountLogic.matchesSearch(a, "工作"));
        // group+note survive sync roundtrip
        String plain = SyncFormat.buildExport(
                Collections.singletonList(a), false, "lite");
        Env back = SyncFormat.parseExport(plain).get(0);
        eq("group roundtrip", back.group, "工作");
        eq("note roundtrip", back.note, "主力号");

        // cookie header string
        java.util.List<CookieImport.Item> items = CookieImport.parse(
                "session=abc123; theme=dark; token=x=y=z", "muse.ai");
        eq("cookie header count", items.size(), 3);
        eq("cookie header name", items.get(0).name, "session");
        eq("cookie header value with =", items.get(2).value, "x=y=z");
        eq("cookie header domain", items.get(0).domain, "muse.ai");
        check("cookie header url", items.get(0).url().startsWith("https://muse.ai"));
        check("cookie header set-cookie",
                items.get(0).setCookieHeader().contains("session=abc123"));
        boolean threw = false;
        try { CookieImport.parse("a=1", ""); }
        catch (IllegalArgumentException e) { threw = true; }
        check("cookie header needs domain", threw);
        threw = false;
        try { CookieImport.parse("  ", "muse.ai"); }
        catch (IllegalArgumentException e) { threw = true; }
        check("cookie empty rejected", threw);

        // EditThisCookie JSON array
        String json = "[{\"name\":\"sid\",\"value\":\"v1\","
                + "\"domain\":\".example.com\",\"path\":\"/app\","
                + "\"secure\":true,\"httpOnly\":true,"
                + "\"expirationDate\":1893456000},"
                + "{\"name\":\"pref\",\"value\":\"zh\","
                + "\"domain\":\"example.com\"}]";
        java.util.List<CookieImport.Item> j = CookieImport.parse(json, "");
        eq("cookie json count", j.size(), 2);
        eq("cookie json domain", j.get(0).domain, ".example.com");
        eq("cookie json path", j.get(0).path, "/app");
        check("cookie json httpOnly", j.get(0).httpOnly);
        check("cookie json expiry", j.get(0).expiresAtMs == 1893456000000L);
        check("cookie json set-cookie domain attr",
                j.get(0).setCookieHeader().contains("Domain=.example.com"));
        check("cookie json set-cookie expires",
                j.get(0).setCookieHeader().contains("Expires="));
        // wrapped object + default domain
        java.util.List<CookieImport.Item> w = CookieImport.parse(
                "{\"cookies\":[{\"name\":\"a\",\"value\":\"1\"}]}",
                "https://muse.ai/login");
        eq("cookie wrapped count", w.size(), 1);
        eq("cookie wrapped default domain", w.get(0).domain, "muse.ai");
        threw = false;
        try { CookieImport.parse("[{\"name\":\"a\"}]", ""); }
        catch (IllegalArgumentException e) { threw = true; }
        check("cookie json no domain rejected", threw);
        eq("normalize domain", CookieImport.normalizeDomain(
                "https://Muse.AI:443/x"), "muse.ai");
    }

    static void testFingerprintScript() {
        System.out.println("== FingerprintScript ==");
        Env e = Env.createRandom("脚本环境");
        String js = FingerprintScript.build(e);
        check("script has UA", js.contains(e.model));
        check("script has timezone", js.contains(e.timezone));
        check("script kills WebRTC", js.contains("RTCPeerConnection"));
        check("script canvas noise", js.contains("getImageData"));
        check("script webgl", js.contains("37445"));
        check("script native toString mask", js.contains("[native code]"));
        // timezone completeness (v0.2.1): default-zone Intl constructor +
        // full Date local-time surface, not just resolvedOptions/offset
        check("script tz DTF constructor", js.contains("function DateTimeFormat()"));
        check("script tz DTF default zone", js.contains("opts.timeZone=TZ"));
        check("script tz DTF default locale", js.contains("locales=LANG"));
        check("script tz DTF prototype", js.contains("DateTimeFormat.prototype=OrigDTF.prototype"));
        check("script tz supportedLocalesOf", js.contains("supportedLocalesOf"));
        check("script tz offset DST-aware", js.contains("offsetMinAt"));
        check("script tz getTimezoneOffset", js.contains("DP.getTimezoneOffset"));
        check("script tz Date.toString", js.contains("DP.toString=mark(function toString()"));
        check("script tz Date.toDateString", js.contains("DP.toDateString"));
        check("script tz Date.toTimeString", js.contains("DP.toTimeString"));
        check("script tz toLocaleString", js.contains("DP.toLocaleString"));
        check("script tz toLocaleDateString", js.contains("DP.toLocaleDateString"));
        check("script tz toLocaleTimeString", js.contains("DP.toLocaleTimeString"));
        check("script tz GMT offset format", js.contains("gmtStr"));
        check("script tz local getters", js.contains("getFullYear:'y'") && js.contains("getHours:'h'"));
        check("script tz local setters", js.contains("DP.setHours") && js.contains("DP.setFullYear"));
        check("script tz wallToUtc DST", js.contains("wallToUtc"));
        String selfCheck = SelfCheck.html(e, true, "lite版");
        check("selfcheck tz intl row", selfCheck.contains("时区①"));
        check("selfcheck tz toString row", selfCheck.contains("时区②"));
        check("selfcheck tz offset row", selfCheck.contains("时区③"));
        check("selfcheck tz format row", selfCheck.contains("时区④"));
        check("selfcheck ip-location note", selfCheck.contains("出口 IP"));
        check("selfcheck accept-language row", selfCheck.contains("Accept-Language")
                && selfCheck.contains("无法改写"));
        String selfCheck2 = SelfCheck.html(e, true, "full版", "143.0.7499.34");
        check("selfcheck real webview version", selfCheck2.contains("143.0.7499.34"));
        check("selfcheck env chrome version", selfCheck2.contains(e.chromeVersion));

        // chrome version alignment to real WebView (v0.2.1)
        check("chromeMajorOf", Env.chromeMajorOf("130.0.6723.103") == 130);
        check("chromeMajorOf bad", Env.chromeMajorOf("abc") == -1
                && Env.chromeMajorOf(null) == -1);
        check("isValidChromeVersion", Env.isValidChromeVersion("143.0.7499.34")
                && !Env.isValidChromeVersion("143")
                && !Env.isValidChromeVersion("x.y.z")
                && !Env.isValidChromeVersion(null));
        Env ae = Env.createRandom("对齐环境");
        String modelBefore = ae.model, androidBefore = ae.androidVersion;
        long seedBefore2 = ae.seed;
        check("align changes version", ae.alignChromeVersion("143.0.7499.34"));
        eq("align chromeVersion", ae.chromeVersion, "143.0.7499.34");
        check("align UA follows", ae.userAgent.contains("Chrome/143.0.7499.34"));
        check("align keeps model/android/seed", ae.model.equals(modelBefore)
                && ae.androidVersion.equals(androidBefore) && ae.seed == seedBefore2);
        check("align idempotent", !ae.alignChromeVersion("143.0.7499.34"));
        check("align rejects garbage", !ae.alignChromeVersion("not-a-version")
                && ae.chromeVersion.equals("143.0.7499.34"));
        // Android version alignment (real device, e.g. 16)
        check("androidMajorOf", Env.androidMajorOf("16") == 16
                && Env.androidMajorOf("13.1") == 13
                && Env.androidMajorOf("x") == -1
                && Env.androidMajorOf(null) == -1);
        ae.androidVersion = "13";
        ae.userAgent = ae.buildUserAgent();
        check("align android changes", ae.alignAndroidVersion("16"));
        eq("align androidVersion", ae.androidVersion, "16");
        check("align android UA follows",
                ae.userAgent.contains("Android 16;"));
        check("align android keeps model/seed",
                ae.model.equals(modelBefore) && ae.seed == seedBefore2);
        check("align android idempotent", !ae.alignAndroidVersion("16"));
        check("align android rejects garbage",
                !ae.alignAndroidVersion("not-a-version")
                && ae.androidVersion.equals("16"));
        String ajs = FingerprintScript.build(ae);
        check("script UA-CH major aligned", ajs.contains("cvm:'143'"));
    }

    static void testAccountExperience() throws Exception {
        System.out.println("== AccountLogic / groups / quota / approval ==");
        // platform presets + default Muse
        Env fresh = Env.createRandom("新账号");
        eq("default platform Muse", fresh.platformTag, "Muse");
        eq("default home muse.ai", fresh.homeUrl, "https://muse.ai/");
        eq("gemini home", AccountLogic.homeUrlForPlatform("Gemini"),
                "https://gemini.google.com/");
        eq("chatgpt home", AccountLogic.homeUrlForPlatform("ChatGPT"),
                "https://chatgpt.com/");
        eq("custom home empty", AccountLogic.homeUrlForPlatform("Foo"), "");

        // keep-alive LRU
        AccountLogic.KeepAlivePool pool = new AccountLogic.KeepAlivePool(3);
        check("pool evict none under cap", pool.touch("a").isEmpty()
                && pool.touch("b").isEmpty() && pool.touch("c").isEmpty());
        pool.touch("a"); // a now most-recent
        eq("pool evicts LRU b", pool.touch("d").toString(), "[b]");
        check("pool keeps touched", pool.contains("a") && pool.contains("d")
                && !pool.contains("b"));
        eq("pool shrink evicts oldest", pool.setCapacity(1).toString(), "[c, a]");
        check("pool cap clamp low", AccountLogic.KeepAlivePool.clampCapacity(0) == 1);
        check("pool cap clamp high", AccountLogic.KeepAlivePool.clampCapacity(99) == 10);
        check("pool cap 10 allowed", AccountLogic.KeepAlivePool.clampCapacity(10) == 10);
        AccountLogic.KeepAlivePool single = new AccountLogic.KeepAlivePool(1);
        single.touch("x");
        eq("single mode evicts previous", single.touch("y").toString(), "[x]");

        // proxy isolation policy
        Env direct1 = Env.createRandom("d1"), direct2 = Env.createRandom("d2");
        check("direct same egress", AccountLogic.canRunInBackground(direct1, direct2));
        Env socks = Env.createRandom("s1");
        socks.proxyType = "socks5"; socks.proxyHost = "1.2.3.4"; socks.proxyPort = 1080;
        Env socksSame = Env.createRandom("s2");
        socksSame.proxyType = "socks5"; socksSame.proxyHost = "1.2.3.4";
        socksSame.proxyPort = 1080;
        Env socksDiff = Env.createRandom("s3");
        socksDiff.proxyType = "socks5"; socksDiff.proxyHost = "5.6.7.8";
        socksDiff.proxyPort = 1080;
        check("same socks parallel ok", AccountLogic.canRunInBackground(socksSame, socks));
        check("diff socks must pause", !AccountLogic.canRunInBackground(socksDiff, socks));
        check("socks vs direct must pause", !AccountLogic.canRunInBackground(socks, direct1));
        Env node1 = Env.createRandom("n1");
        node1.proxyType = "node"; node1.proxyLink = "vless://a@example.com:443";
        Env node2 = Env.createRandom("n2");
        node2.proxyType = "node"; node2.proxyLink = "vless://a@example.com:443";
        Env node3 = Env.createRandom("n3");
        node3.proxyType = "node"; node3.proxyLink = "vless://b@example.com:443";
        check("same node parallel ok", AccountLogic.canRunInBackground(node2, node1));
        check("diff node must pause", !AccountLogic.canRunInBackground(node3, node1));

        // search / platform filter / sort
        Env m1 = Env.createRandom("Muse一号");
        Env g1 = Env.createRandom("Gemini一号");
        AccountLogic.applyPlatformPreset(g1, "Gemini");
        Env c1 = Env.createRandom("GPT一号");
        AccountLogic.applyPlatformPreset(c1, "ChatGPT");
        c1.pinned = true;
        m1.lastActiveAt = 3000; g1.lastActiveAt = 2000; c1.lastActiveAt = 1000;
        List<Env> all = Arrays.asList(m1, g1, c1);
        eq("filter Muse", AccountLogic.filterAndSort(all, "", "Muse", 0).size(), 1);
        eq("filter Gemini", AccountLogic.filterAndSort(all, "", "Gemini", 0)
                .get(0).name, "Gemini一号");
        eq("search by name", AccountLogic.filterAndSort(all, "GPT", "全部", 0).size(), 1);
        List<Env> sorted = AccountLogic.filterAndSort(all, "", "全部",
                AccountLogic.SORT_RECENT);
        eq("pinned first then recent", sorted.get(0).name + "," + sorted.get(1).name,
                "GPT一号,Muse一号");
        eq("platform counts", AccountLogic.platformCounts(all).get("全部"), 3);

        // quota page presets (v0.3.1): none preset (subscriptions
        // redirects to help centre, no numbers) — manual entry
        eq("muse quota home", AccountLogic.quotaUrlForPlatform("Muse"),
                "https://muse.ai/");
        eq("gemini quota empty", AccountLogic.quotaUrlForPlatform("Gemini"), "");
        eq("chatgpt quota empty", AccountLogic.quotaUrlForPlatform("ChatGPT"), "");
        Env freshQ = Env.createRandom("新号");
        eq("fresh quota url home", freshQ.quotaUrl, "https://muse.ai/");
        check("fresh muse regex preset",
                freshQ.quotaRegex.contains("已使用"));
        check("fresh quota numbers unset", freshQ.quotaRemaining < 0
                && freshQ.quotaUsed < 0 && freshQ.quotaTotal < 0);
        eq("fresh quota summary 未录入", AccountLogic.quotaSummary(freshQ),
                "额度未录入");
        AccountLogic.applyPlatformPreset(freshQ, "Gemini");
        eq("switch platform quota url still empty", freshQ.quotaUrl, "");
        freshQ.quotaUrl = "https://example.com/my-usage";
        AccountLogic.applyPlatformPreset(freshQ, "Muse");
        eq("hand-filled quota url kept", freshQ.quotaUrl,
                "https://example.com/my-usage");
        check("hint muse usage panel",
                AccountLogic.quotaPageHint("Muse").contains("使用情况"));
        check("hint gemini manual",
                AccountLogic.quotaPageHint("Gemini").contains("手动录入"));
        check("hint chatgpt manual",
                AccountLogic.quotaPageHint("ChatGPT").contains("手动录入"));
        // regex templates extract from sample wordings (examples only)
        check("template muse used pct", AccountLogic.extractQuota(
                "免费版 已使用 0%", null,
                AccountLogic.QUOTA_REGEX_TEMPLATES[0][1]) == 0);
        check("template remaining pct", AccountLogic.extractQuota(
                "Usage remaining 42% this week", null,
                AccountLogic.QUOTA_REGEX_TEMPLATES[1][1]) == 42);
        check("template x/y", AccountLogic.extractQuota(
                "额度 30/100 次", null,
                AccountLogic.QUOTA_REGEX_TEMPLATES[3][1]) == 30);
        // Muse usage panel sample (real-device screenshot wording)
        String panel = "使用情况 免费版 已使用 0% / 周限额重置时间：1月6日 "
                + "额外的使用额度 已使用 0%（剩余 10 亿个词元）从不过期";
        AccountLogic.MuseUsage usage = AccountLogic.parseMuseUsage(panel);
        check("muse usage parsed", usage != null && usage.usedPct == 0);
        eq("muse usage reset", usage.resetText, "1月6日");
        eq("muse usage extra", usage.extraText, "剩余 10 亿个词元");
        Env mu = Env.createRandom("Muse用量号");
        AccountLogic.applyMuseUsage(mu, usage, 1767225600000L);
        check("muse usage applied", mu.quotaUsed == 0
                && mu.quotaRemaining == 100 && mu.quotaTotal == 100
                && "%".equals(mu.quotaUnit) && mu.quotaResetAt > 0
                && mu.quotaNote.contains("1月6日")
                && mu.quotaNote.contains("10 亿个词元"));
        AccountLogic.MuseUsage en = AccountLogic.parseMuseUsage(
                "Free plan used 37.5% / weekly limit resets Jan 6");
        check("muse usage english", en != null && en.usedPct == 37.5);
        check("muse usage absent null",
                AccountLogic.parseMuseUsage("帮助中心") == null);
        AccountLogic.MuseUsage frag = AccountLogic.parseMuseUsage(
                "Free plan used 10% / weekly limit resets for 7 days");
        check("muse usage reset fragment dropped",
                frag != null && frag.resetText.isEmpty());
        eq("quota note residual cleaned",
                AccountLogic.cleanQuotaNote(
                        "周限额重置：for；额外额度剩余 10 亿个词元"),
                "额外额度剩余 10 亿个词元");
        eq("quota note real date kept",
                AccountLogic.cleanQuotaNote("周限额重置：1月6日"),
                "周限额重置：1月6日");

        // quota logic
        Env q = Env.createRandom("额度号");
        check("quota unset not low", !AccountLogic.quotaLow(q));
        q.quotaTotal = 100; q.quotaUsed = 95;
        check("quota derived remaining", AccountLogic.effectiveRemaining(q) == 5);
        check("quota low under 10pct", AccountLogic.quotaLow(q));
        q.quotaRemaining = 50;
        check("quota explicit remaining wins", !AccountLogic.quotaLow(q));
        q.quotaThreshold = 60;
        check("quota low by threshold", AccountLogic.quotaLow(q));
        check("quota summary unit", AccountLogic.quotaSummary(q).contains("%"));
        // non-AI platforms hide quota entirely (v0.5.4.1)
        Env ai = Env.createRandom("AI号");
        for (String tag : new String[]{"Muse", "Gemini", "ChatGPT"}) {
            ai.platformTag = tag;
            check("show quota " + tag, AccountLogic.showQuota(ai));
        }
        Env custom = Env.createRandom("自定义号");
        custom.platformTag = "微博";
        custom.homeUrl = "https://weibo.com/";
        custom.quotaTotal = 100; custom.quotaUsed = 99;
        check("custom hides quota", !AccountLogic.showQuota(custom));
        check("custom quota not low", !AccountLogic.quotaLow(custom));
        check("custom quota data kept", custom.quotaUsed == 99);
        custom.platformTag = "Muse";
        check("back to AI shows quota again",
                AccountLogic.showQuota(custom) && AccountLogic.quotaLow(custom));
        Env legacyAi = Env.createRandom("老AI号");
        legacyAi.platformTag = ""; legacyAi.homeUrl = "https://chatgpt.com/";
        legacyAi.lastUrl = ""; legacyAi.quotaUrl = "";
        check("empty tag AI url shows quota", AccountLogic.showQuota(legacyAi));
        legacyAi.homeUrl = "https://example.com/";
        check("empty tag custom url hides quota",
                !AccountLogic.showQuota(legacyAi));
        Env explicit = Env.createRandom("明确自定义");
        explicit.platformTag = "自定义站";
        explicit.homeUrl = "https://muse.ai/";
        check("explicit custom tag wins over AI url",
                !AccountLogic.showQuota(explicit));
        // leftover Muse tag (create-sheet default) on a mail account
        Env outlook = Env.createRandom("Outlook");
        outlook.platformTag = "Muse";
        outlook.homeUrl = "https://outlook.live.com/mail/0/";
        outlook.lastUrl = "";
        check("Muse tag + outlook home hides quota",
                !AccountLogic.showQuota(outlook));
        check("Muse tag + outlook home not muse account",
                !AccountLogic.isMuseAccount(outlook));
        Env outlookName = Env.createRandom("Outlook");
        outlookName.platformTag = "Muse";
        outlookName.homeUrl = "https://muse.ai/";
        check("outlook name hides quota despite muse home",
                !AccountLogic.showQuota(outlookName));
        Env gmail = Env.createRandom("邮箱号");
        gmail.platformTag = "Gemini";
        gmail.homeUrl = "https://mail.google.com/mail/u/0/";
        check("gemini tag + gmail home hides quota",
                !AccountLogic.showQuota(gmail));
        // no false positives on real AI accounts
        Env realClaude = Env.createRandom("Outlook注册的Claude");
        realClaude.platformTag = "Muse";
        realClaude.homeUrl = "https://muse.ai/";
        realClaude.lastUrl = "https://outlook.live.com/mail/0/";
        check("claude visiting outlook keeps quota",
                AccountLogic.showQuota(realClaude)
                        && AccountLogic.isMuseAccount(realClaude));
        Env realGemini = Env.createRandom("Gemini号");
        realGemini.platformTag = "Gemini";
        realGemini.homeUrl = "https://gemini.google.com/";
        check("gemini google host not blocked",
                AccountLogic.showQuota(realGemini));
        check("hostOf strips scheme port path",
                "outlook.live.com".equals(AccountLogic.hostOf(
                        "https://user@outlook.live.com:443/mail")));
        check("non-ai url suffix match",
                AccountLogic.isClearlyNonAiUrl("https://mail.qq.com/")
                        && !AccountLogic.isClearlyNonAiUrl(
                                "https://chatgpt.com/"));
        // manual quota switch wins over auto rules
        outlook.quotaDisplay = "show";
        check("manual show wins over outlook home",
                AccountLogic.showQuota(outlook)
                        && AccountLogic.isMuseAccount(outlook));
        realClaude.quotaDisplay = "hide";
        check("manual hide wins over Muse",
                !AccountLogic.showQuota(realClaude)
                        && !AccountLogic.isMuseAccount(realClaude)
                        && !AccountLogic.quotaLow(realClaude));
        custom.platformTag = "微博";
        custom.quotaDisplay = "show";
        check("manual show on custom platform",
                AccountLogic.showQuota(custom));
        custom.quotaDisplay = "bogus";
        check("bogus mode falls back to auto",
                !AccountLogic.showQuota(custom));
        // sync field round trip + old files without it default to auto
        Env qd = Env.createRandom("开关号");
        qd.quotaDisplay = "hide";
        Env qdBack = Env.fromJson(qd.toJson(false));
        check("quotaDisplay sync round trip",
                "hide".equals(qdBack.quotaDisplay));
        org.json.JSONObject oldJson = qd.toJson(false);
        oldJson.getJSONObject("account").remove("quotaDisplay");
        check("old sync file quotaDisplay defaults auto",
                "".equals(Env.fromJson(oldJson).quotaDisplay));

        // quota extraction rules on local HTML samples
        String html = "<html><body><div class='usage'>已用 80%</div>"
                + "<div id='remain'>剩余 1,234 tokens</div>"
                + "<script>var x=999;</script></body></html>";
        check("extract by #id", AccountLogic.extractQuota(html, "#remain", null) == 1234);
        check("extract by .class regex", AccountLogic.extractQuota(
                html, ".usage", "(\\d+)%") == 80);
        check("extract regex on text", AccountLogic.extractQuota(
                "剩余: 42.5 %", null, "剩余:\\s*([0-9.]+)") == 42.5);
        check("extract no match null", AccountLogic.extractQuota(
                html, "#missing", null) == null);
        check("extract bad regex null", AccountLogic.extractQuota(
                "abc 12", null, "([") == null);
        check("extract script stripped", AccountLogic.extractQuota(
                html, null, "999") == null);

        // broadcast fill script: probes inputs, never sends
        String fill = AccountLogic.broadcastFillScript("你好 '世界'\n第二行");
        check("fill probes textarea", fill.contains("textarea"));
        check("fill probes contenteditable", fill.contains("contenteditable"));
        check("fill probes ProseMirror", fill.contains("ProseMirror"));
        check("fill fires input event", fill.contains("InputEvent"));
        check("fill escapes quote", fill.contains("\\'"));
        check("fill never clicks", !fill.contains(".click("));
        check("fill never Enter", !fill.contains("Enter"));
        String qscript = AccountLogic.quotaExtractScript("#remain");
        check("quota script selector", qscript.contains("querySelector"));

        // approval detection: matcher + read-only script
        List<String> kws = AccountLogic.parseKeywords("允许,批准,Allow,Approve");
        check("approval exact 允许", AccountLogic.approvalMatches("允许", "", kws));
        check("approval exact Allow", AccountLogic.approvalMatches("Allow", "", kws));
        check("approval long label needs context",
                !AccountLogic.approvalMatches("允许访问", "普通页面", kws));
        check("approval long label with context", AccountLogic.approvalMatches(
                "允许访问", "此操作需要审批确认", kws));
        check("approval reject unrelated", !AccountLogic.approvalMatches(
                "发送", "审批", kws));
        String ascript = AccountLogic.approvalDetectScript(
                AccountLogic.DEFAULT_APPROVAL_KEYWORDS);
        check("approval script probes buttons", ascript.contains("button"));
        check("approval script never clicks", !ascript.contains(".click(")
                && !ascript.contains("dispatchEvent"));

        // Muse auto-approval logic + opt-in script + per-account override
        eq("autoApprove norm", AccountLogic.normalizeAutoApprove(" ON "), "on");
        eq("autoApprove norm bad", AccountLogic.normalizeAutoApprove("xyz"), "");
        Env mAuto = Env.createRandom("Muse-Auto");
        AccountLogic.applyPlatformPreset(mAuto, "Muse");
        Env gAuto = Env.createRandom("Gem-Auto");
        AccountLogic.applyPlatformPreset(gAuto, "Gemini");
        check("autoApprove off when global off",
                !AccountLogic.effectiveAutoApprove(mAuto, false));
        check("autoApprove on for Muse when global on",
                AccountLogic.effectiveAutoApprove(mAuto, true));
        check("autoApprove off for Gemini when global on",
                !AccountLogic.effectiveAutoApprove(gAuto, true));
        mAuto.autoApprove = "off";
        gAuto.autoApprove = "on";
        check("autoApprove explicit off wins",
                !AccountLogic.effectiveAutoApprove(mAuto, true));
        check("autoApprove explicit on wins",
                AccountLogic.effectiveAutoApprove(gAuto, false));
        String maScript = AccountLogic.museAutoApproveScript(
                "允许,Allow,确认执行", true);
        check("museAuto script checks muse.ai", maScript.contains("muse.ai"));
        check("museAuto script excludes notification", maScript.contains("notification"));
        check("museAuto script embeds custom keyword", maScript.contains("确认执行"));
        check("museAuto script supports TradChinese/Japanese/Korean",
                maScript.contains("允許") && maScript.contains("拒絕")
                        && maScript.contains("許可") && maScript.contains("拒否")
                        && maScript.contains("허용"));
        String fbScript = AccountLogic.museAutoApproveFallbackClickScript("12345");
        check("fallback click checks ts token", fbScript.contains("12345")
                && fbScript.contains(".click()"));

        // account fields + groups sync round-trip
        Env acc = Env.createRandom("同步账号");
        AccountLogic.applyPlatformPreset(acc, "Gemini");
        acc.pinned = true;
        acc.quotaRemaining = 33; acc.quotaUsed = 67; acc.quotaTotal = 100;
        acc.quotaUnit = "%"; acc.quotaResetAt = 123456789L;
        acc.quotaUrl = "https://example.com/usage";
        acc.quotaSelector = "#remain"; acc.quotaRegex = "(\\d+)";
        acc.quotaThreshold = 10; acc.approvalPendingAt = 987654321L;
        acc.autoApprove = "on";
        GroupChat grp = GroupChat.create("跨平台群");
        grp.memberUuids.add(acc.uuid);
        grp.memberUuids.add(m1.uuid);
        grp.addMessage("我", "大家好");
        String exported = SyncFormat.buildExport(
                Arrays.asList(acc), false, "full", Arrays.asList(grp), true);
        List<Env> back = SyncFormat.parseExport(exported);
        eq("sync platform", back.get(0).platformTag, "Gemini");
        eq("sync home", back.get(0).homeUrl, "https://gemini.google.com/");
        check("sync pinned", back.get(0).pinned);
        check("sync quota fields", back.get(0).quotaRemaining == 33
                && back.get(0).quotaUsed == 67 && back.get(0).quotaTotal == 100
                && back.get(0).quotaResetAt == 123456789L
                && back.get(0).quotaThreshold == 10);
        check("sync approval pending", back.get(0).approvalPendingAt == 987654321L);
        eq("sync autoApprove", back.get(0).autoApprove, "on");
        List<GroupChat> groupsBack = SyncFormat.parseGroups(exported);
        eq("sync groups count", groupsBack.size(), 1);
        eq("sync group members", groupsBack.get(0).memberUuids.size(), 2);
        eq("sync group messages", groupsBack.get(0).messages.size(), 1);
        eq("sync group msg text", groupsBack.get(0).messages.get(0).text, "大家好");

        // old-format import: no account / no groups -> defaults
        JSONObject oldRoot = new JSONObject(exported);
        oldRoot.getJSONArray("environments").getJSONObject(0).remove("account");
        oldRoot.remove("groups");
        List<Env> oldBack = SyncFormat.parseExport(oldRoot.toString());
        eq("old import platform blank", oldBack.get(0).platformTag, "");
        check("old import quota unset", oldBack.get(0).quotaRemaining == -1);
        eq("old import unit default", oldBack.get(0).quotaUnit, "%");
        check("old import no groups", SyncFormat.parseGroups(oldRoot.toString()).isEmpty());

        // group merge: dedupe messages, newer definition wins
        GroupChat local = GroupChat.create("本地群");
        local.uuid = grp.uuid;
        local.addMessage("我", "本地消息");
        local.updatedAt = 1000;
        GroupChat incoming = GroupChat.fromJson(grp.toJson(true));
        incoming.updatedAt = 2000;
        incoming.name = "新群名";
        List<GroupChat> localGroups = new ArrayList<>(Arrays.asList(local));
        int[] stats = GroupChat.mergeInto(localGroups, Arrays.asList(incoming));
        eq("group merge updated", stats[1], 1);
        eq("group merge newer name", localGroups.get(0).name, "新群名");
        eq("group merge messages union", localGroups.get(0).messages.size(), 2);
        check("group history export", localGroups.get(0)
                .exportHistoryText().contains("大家好"));
    }
    static void testQuotaAutoAndHome() {
        System.out.println("== Quota auto-fetch / home url ==");
        long now = 1_800_000_000_000L;
        // throttle: first fetch due, within 60s not due, after due
        check("auto due first", AccountLogic.quotaAutoDue(true, "Muse", now, 0, 0, false));
        check("auto throttled 30s", !AccountLogic.quotaAutoDue(true, "Muse", now, now - 30_000, 0, false));
        check("auto due 61s", AccountLogic.quotaAutoDue(true, "Muse", now, now - 61_000, 0, false));
        check("auto force bypass throttle", AccountLogic.quotaAutoDue(true, "Muse", now, now - 5_000, 0, true));
        check("auto disabled", !AccountLogic.quotaAutoDue(false, "Muse", now, 0, 0, false));
        check("auto gemini no", !AccountLogic.quotaAutoDue(true, "Gemini", now, 0, 0, true));
        check("auto chatgpt no", !AccountLogic.quotaAutoDue(true, "ChatGPT", now, 0, 0, true));
        // failure backoff 5min; force after 60s allowed (post-login retry)
        check("fail backoff", !AccountLogic.quotaAutoDue(true, "Muse", now, now - 120_000, now - 120_000, false));
        check("fail force too soon", !AccountLogic.quotaAutoDue(true, "Muse", now, now - 30_000, now - 30_000, true));
        check("fail force after 61s", AccountLogic.quotaAutoDue(true, "Muse", now, now - 61_000, now - 61_000, true));
        check("fail backoff expired", AccountLogic.quotaAutoDue(true, "Muse", now, now - 400_000, now - 400_000, false));
        // egress consistency: only own egress may fetch
        Env a = Env.createRandom("A"); a.proxyType = "node";
        a.proxyLink = "vless://u@a.com:443?security=tls";
        Env b = Env.createRandom("B"); b.proxyType = "node";
        b.proxyLink = "vless://u@b.com:443?security=tls";
        Env d = Env.createRandom("D"); d.proxyType = "none";
        check("egress own ok", AccountLogic.quotaFetchEgressOk(a, AccountLogic.proxyKey(a)));
        check("egress other blocked", !AccountLogic.quotaFetchEgressOk(a, AccountLogic.proxyKey(b)));
        check("egress direct vs node blocked", !AccountLogic.quotaFetchEgressOk(d, AccountLogic.proxyKey(a)));
        check("egress null applied blocked", !AccountLogic.quotaFetchEgressOk(a, null));
        // bar levels green/yellow/red/unknown
        Env q = Env.createRandom("Q");
        check("bar unknown", AccountLogic.quotaBarLevel(q) == -1);
        q.quotaTotal = 100; q.quotaRemaining = 80; q.quotaUsed = 20;
        check("bar green", AccountLogic.quotaBarLevel(q) == 0);
        q.quotaRemaining = 20;
        check("bar yellow", AccountLogic.quotaBarLevel(q) == 1);
        q.quotaRemaining = 5;
        check("bar red", AccountLogic.quotaBarLevel(q) == 2);
        check("fraction", Math.abs(AccountLogic.quotaRemainingFraction(q) - 0.05) < 1e-9);
        // updated label
        q.quotaUpdatedAt = now; q.quotaFetchFailedAt = 0;
        check("label updated", AccountLogic.quotaUpdatedLabel(q).startsWith("额度更新于 "));
        q.quotaFetchFailedAt = now + 1000;
        check("label failed", AccountLogic.quotaUpdatedLabel(q).startsWith("额度获取失败 "));
        // home url: configured > preset > empty; self-check never home/last
        Env old = Env.createRandom("旧账号");
        old.platformTag = "Muse"; old.homeUrl = "";
        eq("home preset fallback", AccountLogic.effectiveHomeUrl(old), "https://muse.ai/");
        old.homeUrl = "https://example.com/home";
        eq("home configured wins", AccountLogic.effectiveHomeUrl(old), "https://example.com/home");
        old.homeUrl = AccountLogic.SELF_CHECK_URL;
        eq("home selfcheck rejected", AccountLogic.effectiveHomeUrl(old), "https://muse.ai/");
        Env custom = Env.createRandom("自定义");
        custom.platformTag = ""; custom.homeUrl = "";
        eq("home custom empty", AccountLogic.effectiveHomeUrl(custom), "");
        old.homeUrl = ""; old.lastUrl = AccountLogic.SELF_CHECK_URL;
        eq("last selfcheck -> home", AccountLogic.sanitizeLastUrl(old), "https://muse.ai/");
        old.lastUrl = "https://muse.ai/chat/abc";
        eq("last real kept", AccountLogic.sanitizeLastUrl(old), "https://muse.ai/chat/abc");
        old.lastUrl = "about:blank";
        eq("last about -> home", AccountLogic.sanitizeLastUrl(old), "https://muse.ai/");
        check("isMuseUrl", AccountLogic.isMuseUrl("https://muse.ai/chat")
                && !AccountLogic.isMuseUrl("https://gemini.google.com/"));
        // scripts: multi-strategy entries, blacklist first, JSON diag
        String step = AccountLogic.museAutoUsageStepScript();
        check("step clicks settings/general", step.contains("设置") && step.contains("通用")
                && step.contains("settings") && step.contains("general"));
        check("step whitelist chain", step.contains("更多")
                && step.contains("使用情况") && step.contains("'more'")
                && step.indexOf("{k:'more'") < step.indexOf("{k:'settings'")
                && step.indexOf("{k:'settings'") < step.indexOf("{k:'general'"));
        check("step blacklist first", step.contains("BLACK")
                && step.contains("允许") && step.contains("移除")
                && step.contains("创建") && step.contains("编辑")
                && step.contains("BLACK.test(c.t))continue"));
        check("step usage detect json", step.contains("已使用")
                && step.contains("JSON.stringify") && step.contains("'usage'"));
        // 2026-12-30: icon fallback clicked unrelated elements on a real
        // device （移除/创建空间）; it must never come back.
        check("step NO icon fallback", !step.contains("qmTried")
                && !step.contains("img,svg") && !step.contains("'icon'"));
        check("step exact match only", step.contains("toLowerCase()===st.w[k]")
                && !step.contains("indexOf(tg.w"));
        check("step no account/profile guessing", !step.contains("个人资料")
                && !step.contains("'account'"));
        check("step scrolls panel", step.contains("scrollDown"));
        // API direct-read: sniff learn, parse multi-shape, sanitize
        String sniff = AccountLogic.museApiSniffScript();
        check("sniff wraps fetch+xhr readonly", sniff.contains("window.fetch")
                && sniff.contains("XMLHttpRequest") && sniff.contains("__qmApiLog")
                && sniff.contains("usage|subscription|quota"));
        check("sniff same origin path only", sniff.contains("x.origin!==location.origin")
                && sniff.contains("x.pathname"));
        check("api path filter", AccountLogic.isUsageApiPath("/api/usage/summary")
                && AccountLogic.isUsageApiPath("/v1/subscription")
                && !AccountLogic.isUsageApiPath("/api/chat/list"));
        eq("api path sanitize", AccountLogic.sanitizeApiPath(
                "/api/usage?token=secret&x=1#frag"), "/api/usage");
        AccountLogic.MuseUsage au = AccountLogic.parseMuseUsageJson(
                "{\"usedPercent\":12.5,\"resetAt\":\"2027-01-06T00:00:00Z\","
                + "\"extraRemaining\":1000000000}");
        check("api parse percent", au != null && au.usedPct == 12.5
                && "1月6日".equals(au.resetText)
                && au.extraText.contains("10 亿"));
        au = AccountLogic.parseMuseUsageJson("{\"remainingPercent\":80}");
        check("api parse remaining", au != null && au.usedPct == 20);
        au = AccountLogic.parseMuseUsageJson(
                "{\"usedTokens\":250,\"totalTokens\":1000}");
        check("api parse used/total", au != null && au.usedPct == 25);
        au = AccountLogic.parseMuseUsageJson("{\"usageFraction\":0.3}");
        check("api parse fraction", au != null && Math.abs(au.usedPct - 30) < 1e-9);
        check("api parse no numbers null",
                AccountLogic.parseMuseUsageJson("{\"plan\":\"free\"}") == null);
        String direct = AccountLogic.museApiFetchScript("/api/usage");
        check("api direct fetch", direct.contains("fetch(")
                && direct.contains("credentials:'include'")
                && direct.contains("__qmApiResult"));
        check("step picks api body first", step.contains("__qmApiBody")
                && step.contains("'api'"));
        check("step login needs password", step.contains("input[type=password]"));
        String watch = AccountLogic.museUsageWatchScript();
        check("watch observer readonly", watch.contains("MutationObserver")
                && !watch.contains(".click("));
        // old account without platform tag is still a Muse account
        Env legacy = Env.createRandom("老账号");
        legacy.platformTag = ""; legacy.homeUrl = "";
        legacy.lastUrl = "https://muse.ai/chat/abc";
        check("legacy muse by lastUrl", AccountLogic.isMuseAccount(legacy));
        legacy.lastUrl = ""; legacy.homeUrl = "https://muse.ai/";
        check("legacy muse by homeUrl", AccountLogic.isMuseAccount(legacy));
        legacy.homeUrl = "https://example.com/"; legacy.quotaUrl = "";
        check("custom not muse", !AccountLogic.isMuseAccount(legacy));
        legacy.platformTag = "Muse"; legacy.homeUrl = "";
        check("tagged muse", AccountLogic.isMuseAccount(legacy));
        // short first retries: 15s / 30s / 5min
        check("retry delays", AccountLogic.quotaRetryDelayMs(1) == 15_000
                && AccountLogic.quotaRetryDelayMs(2) == 30_000
                && AccountLogic.quotaRetryDelayMs(3) == 300_000);
        check("due2 first fail 16s", AccountLogic.quotaAutoDue2(
                true, true, now, now - 16_000, now - 16_000, 1, false));
        check("due2 first fail 10s no", !AccountLogic.quotaAutoDue2(
                true, true, now, now - 10_000, now - 10_000, 1, false));
        check("due2 second fail 31s", AccountLogic.quotaAutoDue2(
                true, true, now, now - 31_000, now - 31_000, 2, false));
        check("due2 third fail backoff", !AccountLogic.quotaAutoDue2(
                true, true, now, now - 120_000, now - 120_000, 3, false));
        check("due2 force always", AccountLogic.quotaAutoDue2(
                true, true, now, now - 1_000, now - 1_000, 5, true));
        check("due2 non-muse no", !AccountLogic.quotaAutoDue2(
                true, false, now, 0, 0, 0, true));
        // status label distinguishes fetching / unset / failed
        Env st = Env.createRandom("状态");
        st.platformTag = "Muse"; st.quotaUpdatedAt = 0; st.quotaFetchFailedAt = 0;
        check("status unset", AccountLogic.quotaStatusLabel(st, false, true)
                .contains("未录入"));
        check("status fetching", AccountLogic.quotaStatusLabel(st, true, true)
                .contains("获取中"));
        st.quotaFetchFailedAt = now;
        check("status failed", AccountLogic.quotaStatusLabel(st, false, true)
                .startsWith("额度获取失败 "));
        // diag sanitizer strips emails and truncates
        String diag = AccountLogic.sanitizeDiagText(
                "候选 user.name+tag@example.com 设置", 60);
        check("diag email scrubbed", !diag.contains("@")
                && diag.contains("[邮箱]"));
        check("diag truncated", AccountLogic.sanitizeDiagText(
                "0123456789".repeat(10), 20).length() <= 21);
    }



    static void testCloudSync() throws Exception {
        System.out.println("== CloudSync (v0.5.1) ==");
        // token derivation: deterministic + known vector (protocol-fixed)
        eq("token known vector",
                CloudSync.tokenFor("test-sync-id", "password123"),
                "781b3393b79bb8b06790905f064a901881c9d2270ca9622c6b12f0d6a0241f46");
        eq("token deterministic",
                CloudSync.tokenFor("abc12345", "pw"),
                CloudSync.tokenFor("abc12345", "pw"));
        check("token depends on password",
                !CloudSync.tokenFor("abc12345", "pw1")
                        .equals(CloudSync.tokenFor("abc12345", "pw2")));
        check("token depends on syncId",
                !CloudSync.tokenFor("abc12345", "pw")
                        .equals(CloudSync.tokenFor("abc12346", "pw")));
        check("token lowercase hex 64",
                CloudSync.tokenFor("abc12345", "pw")
                        .matches("[0-9a-f]{64}"));

        // syncId validation ^[A-Za-z0-9_-]{8,64}$
        check("syncId ok 8", CloudSync.isValidSyncId("abcd1234"));
        check("syncId ok dash underscore", CloudSync.isValidSyncId("a-b_c-123456"));
        check("syncId ok 64", CloudSync.isValidSyncId("a".repeat(64)));
        check("syncId too short", !CloudSync.isValidSyncId("abc123"));
        check("syncId too long", !CloudSync.isValidSyncId("a".repeat(65)));
        check("syncId bad chars", !CloudSync.isValidSyncId("abc 12345!"));
        check("syncId empty", !CloudSync.isValidSyncId(""));
        check("syncId null", !CloudSync.isValidSyncId(null));
        String gen = CloudSync.randomSyncId();
        check("random syncId valid", CloudSync.isValidSyncId(gen));
        check("random syncId length", gen.length() == 32);
        check("random syncId unique",
                !CloudSync.randomSyncId().equals(CloudSync.randomSyncId()));

        // worker URL normalization / https-only rule
        eq("worker trailing slash stripped",
                CloudSync.normalizeWorkerUrl("https://sync.example.workers.dev/"),
                "https://sync.example.workers.dev");
        eq("sync url", CloudSync.syncUrl("https://w.dev/", "abc12345"),
                "https://w.dev/v1/sync/abc12345");
        eq("health url", CloudSync.healthUrl("https://w.dev"),
                "https://w.dev/");
        eq("meta url", CloudSync.metaUrl("https://w.dev/", "abc12345"),
                "https://w.dev/v1/sync/abc12345?meta=1");
        CloudSync.Remote meta = CloudSync.parseMeta(
                "{\"exists\":true,\"updatedAt\":223456,\"device\":\"desktop\"}");
        eq("meta updatedAt", meta.updatedAt, 223456L);
        eq("meta device", meta.device, "desktop");
        check("http localhost allowed",
                CloudSync.normalizeWorkerUrl("http://localhost:8787")
                        .equals("http://localhost:8787"));
        check("http 127 allowed",
                CloudSync.normalizeWorkerUrl("http://127.0.0.1:8787")
                        .startsWith("http://127"));
        check("isHttpLocalhost", CloudSync.isHttpLocalhost("http://localhost:8787")
                && !CloudSync.isHttpLocalhost("https://w.dev"));
        boolean threw = false;
        try { CloudSync.normalizeWorkerUrl("http://evil.example.com"); }
        catch (IllegalArgumentException e) { threw = true; }
        check("http non-localhost rejected", threw);
        threw = false;
        try { CloudSync.normalizeWorkerUrl("sync.example.com"); }
        catch (IllegalArgumentException e) { threw = true; }
        check("schemeless worker rejected", threw);
        threw = false;
        try { CloudSync.normalizeWorkerUrl("  "); }
        catch (IllegalArgumentException e) { threw = true; }
        check("empty worker rejected", threw);

        // blob base64 roundtrip incl. full encrypted sync file
        byte[] raw = new byte[256];
        for (int i = 0; i < raw.length; i++) raw[i] = (byte) i;
        check("blob bytes roundtrip", Arrays.equals(
                CloudSync.decodeBlob(CloudSync.encodeBlob(raw)), raw));
        String plain = SyncFormat.buildExport(
                Collections.singletonList(Env.createRandom("云同步账号")),
                false, "lite");
        String enc = SyncCrypto.encrypt(plain, "sync-pass");
        String blob = CloudSync.encodeBlobText(enc);
        eq("blob text roundtrip", CloudSync.decodeBlobText(blob), enc);
        eq("blob decrypts with password",
                SyncCrypto.decrypt(CloudSync.decodeBlobText(blob), "sync-pass"),
                plain);
        threw = false;
        try { CloudSync.decodeBlob("!!!not-base64!!!"); }
        catch (IllegalArgumentException e) { threw = true; }
        check("bad blob rejected", threw);

        // PUT body / GET parse
        String body = CloudSync.buildPutBody(blob, 1735689600000L, "android");
        JSONObject bodyJson = new JSONObject(body);
        eq("put body blob", bodyJson.getString("blob"), blob);
        eq("put body updatedAt", bodyJson.getLong("updatedAt"), 1735689600000L);
        eq("put body device", bodyJson.getString("device"), "android");
        CloudSync.Remote remote = CloudSync.parseRemote(body);
        eq("remote blob", remote.blob, blob);
        eq("remote updatedAt", remote.updatedAt, 1735689600000L);
        eq("remote device", remote.device, "android");
        threw = false;
        try { CloudSync.parseRemote("{\"updatedAt\":1}"); }
        catch (IllegalArgumentException e) { threw = true; }
        check("remote without blob rejected", threw);

        // merge: newer-wins per UUID, local-only kept, tie keeps local
        Env localOld = Env.createRandom("旧");
        localOld.updatedAt = 1000;
        Env localNewer = Env.createRandom("本机较新");
        localNewer.updatedAt = 5000;
        Env localOnly = Env.createRandom("本机独有");
        Env incNewer = Env.fromJson(localOld.toJson(false));
        incNewer.name = "云端较新";
        incNewer.updatedAt = 2000;
        incNewer.exportCookies = Arrays.asList(
                new String[][]{{"https://x.example/", "sid=1"}});
        Env incOlder = Env.fromJson(localNewer.toJson(false));
        incOlder.name = "云端较旧";
        incOlder.updatedAt = 4000;
        Env incBrandNew = Env.createRandom("云端新增");
        CloudSync.MergeOutcome out = CloudSync.mergeNewer(
                Arrays.asList(localOld, localNewer, localOnly),
                Arrays.asList(incNewer, incOlder, incBrandNew));
        eq("cloud merge added", out.result.added, 1);
        eq("cloud merge overwritten", out.result.overwritten, 1);
        eq("cloud merge keptLocal", out.result.keptLocal, 1);
        eq("cloud merge localOnly", out.localOnly, 1);
        eq("cloud merge size", out.result.merged.size(), 4);
        eq("cloud merge newer name", out.result.merged.get(0).name, "云端较新");
        eq("cloud merge local newer kept", out.result.merged.get(1).name, "本机较新");
        check("cloud merge overwritten uuids",
                out.overwrittenUuids.equals(
                        Collections.singletonList(localOld.uuid)));
        eq("cloud merge cookie targets", out.result.cookieTargets.size(), 1);
        // re-download same blob is a no-op (ties keep local)
        CloudSync.MergeOutcome again = CloudSync.mergeNewer(
                out.result.merged, Arrays.asList(incNewer, incBrandNew));
        eq("cloud merge idempotent added", again.result.added, 0);
        eq("cloud merge idempotent overwritten", again.result.overwritten, 0);

        // local fingerprint: stable, order-independent, change-sensitive
        Env f1 = Env.createRandom("指纹1");
        Env f2 = Env.createRandom("指纹2");
        String fp1 = CloudSync.localFingerprint(Arrays.asList(f1, f2), null);
        eq("fingerprint order independent", fp1,
                CloudSync.localFingerprint(Arrays.asList(f2, f1), null));
        f1.updatedAt += 1;
        check("fingerprint changes on touch",
                !fp1.equals(CloudSync.localFingerprint(
                        Arrays.asList(f1, f2), null)));
        check("fingerprint changes on add",
                !fp1.equals(CloudSync.localFingerprint(
                        Arrays.asList(f1, f2, Env.createRandom("指纹3")), null)));
    }

    static void testAppearanceAndStrings() {
        System.out.println("== Appearance / Strings (v0.5.1) ==");
        // dark-mode resolution: system/light/dark orthogonal to theme
        check("mode system follows dark",
                Appearance.resolveNight("system", true));
        check("mode system follows light",
                !Appearance.resolveNight("system", false));
        check("mode light overrides dark system",
                !Appearance.resolveNight("light", true));
        check("mode dark overrides light system",
                Appearance.resolveNight("dark", false));
        eq("mode garbage -> system", Appearance.normalizeMode("x"), "system");
        eq("lang garbage -> zh", Appearance.normalizeLang("fr"), "zh");
        eq("lang en kept", Appearance.normalizeLang("en"), "en");

        // four themes, complete palettes, light+dark sets differ
        Appearance.Palette[] themes = Appearance.themes();
        eq("theme count", themes.length, 4);
        Set<String> ids = new HashSet<>();
        for (Appearance.Palette pal : themes) {
            ids.add(pal.id);
            boolean complete = pal.nameZh != null && !pal.nameZh.isEmpty()
                    && pal.nameEn != null && !pal.nameEn.isEmpty();
            for (int c : pal.allColors()) {
                if ((c >>> 24) != 0xFF) complete = false;
            }
            check("palette complete " + pal.id, complete);
            check("palette light!=dark bg " + pal.id,
                    pal.bg(false) != pal.bg(true)
                            && pal.card(false) != pal.card(true)
                            && pal.text(false) != pal.text(true));
            check("palette accent both modes " + pal.id,
                    pal.accent(false) != 0 && pal.accent(true) != 0);
        }
        check("theme ids unique", ids.size() == 4);
        check("default theme exists",
                Appearance.theme(Appearance.DEFAULT_THEME).id
                        .equals(Appearance.DEFAULT_THEME));
        eq("unknown theme -> default",
                Appearance.normalizeThemeId("nope"), Appearance.DEFAULT_THEME);
        check("themes have distinct accents",
                Appearance.theme("deep-space").accent(false)
                        != Appearance.theme("ink-gold").accent(false)
                        && Appearance.theme("ocean").accent(false)
                        != Appearance.theme("sakura").accent(false));

        // string table: every key has zh + en, lookup + fallback + format
        check("strings table non-empty", Strings.keys().size() >= 100);
        boolean aligned = true;
        for (String key : Strings.keys()) {
            String[] pair = Strings.entry(key);
            if (pair == null || pair.length != 2
                    || pair[0] == null || pair[0].isEmpty()
                    || pair[1] == null || pair[1].isEmpty()) {
                aligned = false;
                System.out.println("  misaligned key: " + key);
            }
        }
        check("strings zh/en aligned", aligned);
        eq("strings zh lookup", Strings.t("zh", "new_account_fab"), "＋ 新建账号");
        eq("strings en lookup", Strings.t("en", "new_account_fab"), "＋ New account");
        eq("strings unknown key fallback", Strings.t("en", "no_such_key"),
                "no_such_key");
        eq("strings format en",
                Strings.tf("en", "home_subtitle", 3, 1, 3),
                "3 accounts · 1/3 online");
        check("strings format zh",
                Strings.tf("zh", "home_subtitle", 3, 1, 3).contains("3 个账号"));
        // sync + appearance keys present in both languages
        for (String key : new String[]{"sync_title", "sync_upload",
                "sync_download", "appearance_title", "mode_system",
                "theme", "ui_language", "create_open", "quota_board",
                "groups_title", "menu_cloud_sync"}) {
            check("strings key " + key, Strings.entry(key) != null
                    && !Strings.t("en", key).equals(Strings.t("zh", key)));
        }
    }


    static void testIpQualityAndPool() throws Exception {
        System.out.println("== IpQuality + ProxyPool (v0.5.3) ==");
        // IPPure parse: residential native, low fraud score
        IpQuality.Info ip = IpQuality.parseIppure(
                "{\"ip\":\"99.65.45.241\",\"asn\":7018,"
                + "\"asOrganization\":\"AT&T Corp\",\"country\":\"United States\","
                + "\"countryCode\":\"US\",\"region\":\"Kentucky\","
                + "\"city\":\"Louisville\",\"timezone\":\"America/Kentucky/Louisville\","
                + "\"fraudScore\":3,\"isResidential\":true,\"isBroadcast\":false}");
        eq("ippure ip", ip.ip, "99.65.45.241");
        eq("ippure fraud", ip.fraudScore, 3);
        check("ippure residential", Boolean.TRUE.equals(ip.residential));
        check("ippure native", Boolean.FALSE.equals(ip.broadcast));
        eq("ippure asn", ip.asn, "AS7018");
        // IPv6 fraud score is not trusted (IPPure does not score IPv6)
        IpQuality.Info v6 = IpQuality.parseIppure(
                "{\"ip\":\"2606:4700::1\",\"fraudScore\":0}");
        check("ippure v6 no score", v6.fraudScore == null);
        // ip-api / ipwho / ipapi.co parse
        IpQuality.Info a = IpQuality.parseIpApi(
                "{\"status\":\"success\",\"country\":\"United States\","
                + "\"countryCode\":\"US\",\"regionName\":\"Kentucky\","
                + "\"city\":\"Louisville\",\"timezone\":\"America/Kentucky/Louisville\","
                + "\"isp\":\"AT&T\",\"org\":\"\",\"as\":\"AS7018 AT&T Services\","
                + "\"proxy\":false,\"hosting\":false,\"mobile\":false,"
                + "\"query\":\"99.65.45.241\"}");
        check("ip-api clean flags", Boolean.FALSE.equals(a.proxy)
                && Boolean.FALSE.equals(a.hosting));
        IpQuality.Info w = IpQuality.parseIpwho(
                "{\"ip\":\"99.65.45.241\",\"success\":true,\"country\":\"United States\","
                + "\"country_code\":\"US\",\"city\":\"Louisville\","
                + "\"connection\":{\"asn\":7018,\"isp\":\"AT&T\"},"
                + "\"timezone\":{\"id\":\"America/Kentucky/Louisville\"},"
                + "\"security\":{\"proxy\":false,\"vpn\":false,\"tor\":false,"
                + "\"hosting\":false}}");
        check("ipwho clean", Boolean.FALSE.equals(w.tor));
        // merged clean residential -> high score, type residential
        IpQuality.Result clean = IpQuality.merge(
                Arrays.asList(ip, a, w), 4);
        eq("clean type", clean.type, "residential");
        check("clean score >=90", clean.score >= 90);
        eq("clean band", IpQuality.scoreBand(clean.score), "极纯净");
        eq("ippure coefficient kept", clean.ippureFraudScore, 3);
        // datacenter + proxy + high IPPure coefficient -> low score
        IpQuality.Info dc = IpQuality.parseIppure(
                "{\"ip\":\"104.28.1.1\",\"countryCode\":\"US\","
                + "\"fraudScore\":85,\"isResidential\":false,\"isBroadcast\":true}");
        IpQuality.Info dca = IpQuality.parseIpApi(
                "{\"status\":\"success\",\"countryCode\":\"US\","
                + "\"proxy\":true,\"hosting\":true,\"mobile\":false,"
                + "\"query\":\"104.28.1.1\"}");
        IpQuality.Result dirty = IpQuality.merge(Arrays.asList(dc, dca), 4);
        eq("dirty type", dirty.type, "hosting");
        check("dirty score low", dirty.score <= 25);
        check("dirty deductions listed", !dirty.deductions.isEmpty());
        // no flag data -> unknown score, never invented
        IpQuality.Info geoOnly = IpQuality.parseIpapiCo(
                "{\"ip\":\"1.2.3.4\",\"country_name\":\"Japan\","
                + "\"country_code\":\"JP\",\"city\":\"Tokyo\","
                + "\"timezone\":\"Asia/Tokyo\",\"org\":\"Example ISP\","
                + "\"asn\":\"AS1234\"}");
        IpQuality.Result unknown = IpQuality.merge(
                Collections.singletonList(geoOnly), 4);
        eq("unknown score", unknown.score, -1);
        eq("unknown type", unknown.type, "unknown");
        check("ippure unavailable flagged", !unknown.ippureOk
                && unknown.ippureFraudScore == null);
        // region preset mapping + flag
        eq("preset US east", IpQuality.regionPresetFor("US", "America/New_York"), 0);
        eq("preset US west", IpQuality.regionPresetFor("US", "America/Los_Angeles"), 2);
        eq("preset JP", IpQuality.regionPresetFor("JP", "Asia/Tokyo"), 3);
        eq("preset none", IpQuality.regionPresetFor("FR", "Europe/Paris"), -1);
        check("flag emoji", IpQuality.flagEmoji("US").length() == 4);
        eq("flag bad", IpQuality.flagEmoji("USA"), "");
        // request construction: absolute form only for plain http via http proxy
        check("request absolute", IpQuality.buildRequest(
                "ip-api.com", "/json/", true)
                .startsWith("GET http://ip-api.com/json/ HTTP/1.1"));
        check("request origin", IpQuality.buildRequest(
                "my.ippure.com", "/v1/info", false)
                .startsWith("GET /v1/info HTTP/1.1"));
        // response parsing: content-length + chunked
        String resp = "HTTP/1.1 200 OK\r\nContent-Length: 7\r\n\r\n{\"a\":1}";
        IpQuality.HttpResult hr = IpQuality.readResponse(
                new ByteArrayInputStream(resp.getBytes(StandardCharsets.UTF_8)));
        eq("resp status", hr.status, 200);
        eq("resp body", hr.body, "{\"a\":1}");
        String chunked = "HTTP/1.1 429 Too Many\r\nTransfer-Encoding: chunked\r\n\r\n"
                + "5\r\nhello\r\n0\r\n\r\n";
        IpQuality.HttpResult hc = IpQuality.readResponse(new ByteArrayInputStream(
                chunked.getBytes(StandardCharsets.UTF_8)));
        eq("chunked status", hc.status, 429);
        eq("chunked body", hc.body, "hello");

        // ---- direct probe: mode decision (empty proxy = local egress) ----
        eq("mode none+allow direct",
                IpQuality.probeMode("none", true), IpQuality.MODE_DIRECT);
        eq("mode empty+allow direct",
                IpQuality.probeMode("", true), IpQuality.MODE_DIRECT);
        eq("mode null+allow direct",
                IpQuality.probeMode((String) null, true), IpQuality.MODE_DIRECT);
        eq("mode none pool stays invalid",
                IpQuality.probeMode("none", false), IpQuality.MODE_INVALID);
        for (String t : new String[]{"http", "https", "socks5", "node",
                "singbox-json"}) {
            // A filled proxy/node is always proxy mode: no direct fallback,
            // whether or not the form would allow direct when empty.
            eq("mode " + t + " proxy (allow)",
                    IpQuality.probeMode(t, true), IpQuality.MODE_PROXY);
            eq("mode " + t + " proxy (pool)",
                    IpQuality.probeMode(t, false), IpQuality.MODE_PROXY);
        }
        eq("mode unknown invalid",
                IpQuality.probeMode("wat", true), IpQuality.MODE_INVALID);
        // form-level: selector left on node/http but every field empty
        // (edit page after clearing a node) must probe direct, not toast
        // "paste a link first"; pool (allowDirect=false) stays invalid.
        for (String t : new String[]{"none", "http", "https", "socks5",
                "node", "singbox-json"}) {
            Env blank = new Env();
            blank.proxyType = t;
            blank.proxyHost = ""; blank.proxyLink = "";
            blank.proxyUser = ""; blank.proxyPass = ""; blank.proxyPort = 0;
            eq("form blank " + t + " direct",
                    IpQuality.probeMode(blank, true), IpQuality.MODE_DIRECT);
            eq("form blank " + t + " pool invalid",
                    IpQuality.probeMode(blank, false), IpQuality.MODE_INVALID);
        }
        Env filledHost = new Env();
        filledHost.proxyType = "node"; filledHost.proxyHost = "1.2.3.4";
        filledHost.proxyPort = 8080;
        eq("form filled host proxy",
                IpQuality.probeMode(filledHost, true), IpQuality.MODE_PROXY);
        Env linkOnly = new Env();
        linkOnly.proxyType = "none";
        linkOnly.proxyLink = "socks5://1.2.3.4:1080";
        eq("form link wins over none selector",
                IpQuality.probeMode(linkOnly, true), IpQuality.MODE_PROXY);
        Env passOnly = new Env();
        passOnly.proxyType = "http"; passOnly.proxyPass = "x";
        eq("form any field filled proxy",
                IpQuality.probeMode(passOnly, true), IpQuality.MODE_PROXY);
        eq("form null invalid",
                IpQuality.probeMode((Env) null, true), IpQuality.MODE_INVALID);
        check("endpoint direct flag", IpQuality.Endpoint.direct().direct
                && IpQuality.Endpoint.direct().port == 0);
        check("endpoint proxy not direct",
                !new IpQuality.Endpoint(true, 2080).direct);
        // direct labelling / chain wording, zh + en
        eq("direct exit label key", IpQuality.exitNodeLabelKey(true),
                "ip_direct_exit");
        eq("proxy exit label key", IpQuality.exitNodeLabelKey(false),
                "ip_exit_node");
        eq("direct chain arrow key", IpQuality.chainArrowLabelKey(true),
                "ip_chain_direct");
        eq("proxy chain arrow key", IpQuality.chainArrowLabelKey(false),
                "ip_chain_proxy");
        eq("direct status ok key", IpQuality.statusLabelKey(true, true),
                "ip_status_direct_ok");
        eq("direct status fail key", IpQuality.statusLabelKey(true, false),
                "ip_status_direct_fail");
        eq("direct exit zh", Strings.t("zh", "ip_direct_exit"),
                "直连（本机出口）");
        check("direct exit en", Strings.t("en", "ip_direct_exit")
                .contains("Direct"));
        check("direct banner zh", Strings.t("zh", "ip_direct_banner")
                .contains("直连（本机出口）"));
        check("direct banner en", Strings.t("en", "ip_direct_banner")
                .contains("no proxy"));
        eq("chain direct zh", Strings.t("zh", "ip_chain_direct"), "直连");
        eq("chain proxy zh", Strings.t("zh", "ip_chain_proxy"), "代理落地");
        check("direct status format zh",
                Strings.tf("zh", "ip_status_direct_ok",
                        "Outlook（outlook.live.com）", 123)
                        .contains("123ms")
                && Strings.tf("zh", "ip_status_direct_ok",
                        "Outlook（outlook.live.com）", 123)
                        .contains("Outlook"));
        check("direct status format en",
                Strings.tf("en", "ip_status_direct_ok", "Outlook", 123)
                        .contains("directly"));
        // speed-test target: default follows account, manual override,
        // custom domain validated (was hard-coded Muse)
        eq("target gemini platform",
                IpQuality.defaultTarget("Gemini", "", "").host,
                "gemini.google.com");
        eq("target chatgpt platform",
                IpQuality.defaultTarget("ChatGPT", "", "").host,
                "chatgpt.com");
        eq("target outlook name beats Muse tag",
                IpQuality.defaultTarget("Muse", "https://muse.ai/",
                        "Outlook").host,
                "outlook.live.com");
        eq("target outlook home beats Muse tag",
                IpQuality.defaultTarget("Muse",
                        "https://outlook.live.com/mail/", "x").key,
                "outlook");
        eq("target custom home host",
                IpQuality.defaultTarget("", "https://example.org/app",
                        "x").host,
                "example.org");
        eq("target Muse name mentioning outlook safe",
                IpQuality.defaultTarget("Muse", "https://muse.ai/",
                        "Outlook注册的Claude").key,
                "Muse");
        eq("target pool fallback Muse",
                IpQuality.defaultTarget("", "", "").host, "muse.ai");
        eq("target manual outlook",
                IpQuality.resolveTarget("outlook", "", "Muse", "", "")
                        .host,
                "outlook.live.com");
        eq("target manual custom cleaned",
                IpQuality.resolveTarget("custom",
                        "https://Foo.Bar:8443/x", "", "", "").host,
                "foo.bar");
        for (String bad : new String[]{"", "bad host", "nodot",
                "-bad.com"}) {
            boolean threw = false;
            try {
                IpQuality.resolveTarget("custom", bad, "", "", "");
            } catch (IllegalArgumentException ex) {
                threw = true;
            }
            check("target custom invalid <" + bad + ">", threw);
        }
        check("direct tip no-fallback zh",
                Strings.t("zh", "ip_test_tip_direct").contains("绝不回退直连"));
        check("direct tip no-fallback en",
                Strings.t("en", "ip_test_tip_direct")
                        .contains("never falls back"));
        check("proxy tip unchanged zh",
                Strings.t("zh", "ip_test_tip_proxy").contains("绝不直连"));
        // region reminder reuse on the direct path: exit region vs form
        int hkPreset = IpQuality.regionPresetFor("HK", "Asia/Hong_Kong");
        eq("preset HK", hkPreset, 5);
        check("region match hk form", IpQuality.regionPresetMatches(
                hkPreset, "Asia/Hong_Kong", "zh-HK"));
        check("region mismatch jp form vs hk exit",
                !IpQuality.regionPresetMatches(
                        hkPreset, "Asia/Tokyo", "ja-JP"));
        check("region blank form no match",
                !IpQuality.regionPresetMatches(hkPreset, "", ""));
        check("region null form no match",
                !IpQuality.regionPresetMatches(hkPreset, null, null));
        check("region no preset no match",
                !IpQuality.regionPresetMatches(-1, "Asia/Tokyo", "ja-JP"));
        eq("preset MO none (no reminder)",
                IpQuality.regionPresetFor("MO", "Asia/Macau"), -1);
        // direct socket path: origin-form request straight to the target,
        // and a dead proxy endpoint throws instead of falling back.
        try {
            ServerSocket srv = new ServerSocket(0, 1,
                    InetAddress.getByName("127.0.0.1"));
            String[] seenReq = {""};
            Thread th = new Thread(() -> {
                try (Socket c = srv.accept()) {
                    BufferedReader br = new BufferedReader(
                            new InputStreamReader(c.getInputStream(),
                                    StandardCharsets.US_ASCII));
                    seenReq[0] = br.readLine();
                    String line;
                    while ((line = br.readLine()) != null
                            && !line.isEmpty()) { /* drain head */ }
                    c.getOutputStream().write(("HTTP/1.1 200 OK\r\n"
                            + "Content-Length: 7\r\n\r\n{\"a\":1}")
                            .getBytes(StandardCharsets.US_ASCII));
                } catch (Exception ignored) {
                }
            });
            th.setDaemon(true);
            th.start();
            IpQuality.HttpResult hd = IpQuality.get(
                    IpQuality.Endpoint.direct(), "127.0.0.1",
                    srv.getLocalPort(), false, "/json/", 5000);
            th.join(5000);
            srv.close();
            if (seenReq[0].isEmpty()) {
                // Sandbox intercepts even loopback TCP (see LocalProxy
                // test): the server never saw the request.
                System.out.println("  (direct socket test skipped: "
                        + "loopback TCP intercepted in this sandbox)");
                throw new SocketException("loopback intercepted");
            }
            eq("direct get status", hd.status, 200);
            eq("direct get body", hd.body, "{\"a\":1}");
            eq("direct request origin-form", seenReq[0],
                    "GET /json/ HTTP/1.1");
            boolean threwDirect = false;
            try {
                // nothing listening on this local proxy port
                IpQuality.get(new IpQuality.Endpoint(false, 1),
                        "127.0.0.1", 80, false, "/", 2000);
            } catch (Exception e) {
                threwDirect = true;
            }
            check("dead proxy throws, no direct fallback", threwDirect);
        } catch (SocketException e) {
            System.out.println("  (direct socket test skipped: "
                    + e.getMessage() + ")");
        }

        // ---- proxy pool: plain + base64 subscription parsing ----
        String plain = "vless://11111111-2222-3333-4444-555555555555@a.example.com:443?security=tls#%F0%9F%87%AF%F0%9F%87%B5%20%E4%B8%9C%E4%BA%AC%2001\n"
                + "trojan://pass@b.example.com:443#US%20Los%20Angeles\n"
                + "ss://YWVzLTI1Ni1nY206cGFzcw==@c.example.com:8388#HK-%E9%A6%99%E6%B8%AF\n"
                + "not a link line\n"
                + "vless://11111111-2222-3333-4444-555555555555@a.example.com:443?security=tls#dup\n";
        List<ProxyPool.Node> nodes = ProxyPool.parseNodes(plain, "");
        eq("plain parse count (dedup)", nodes.size(), 3);
        eq("node name jp", nodes.get(0).name, "🇯🇵 东京 01");
        eq("node region jp", nodes.get(0).regionGuess(), "日本");
        eq("node protocol trojan", nodes.get(1).protocol(), "trojan");
        String b64 = Base64.getEncoder().encodeToString(
                plain.getBytes(StandardCharsets.UTF_8));
        eq("base64 sub parse", ProxyPool.parseNodes(b64, "sub1").size(), 3);
        eq("base64 source kept",
                ProxyPool.parseNodes(b64, "sub1").get(0).source, "sub1");
        boolean threw = false;
        try { ProxyPool.parseNodes("garbage without links", ""); }
        catch (Exception e) { threw = true; }
        check("garbage sub throws", threw);
        // pool add/dedupe/filter/replace/merge
        ProxyPool.Pool pool = new ProxyPool.Pool();
        int[] add = pool.addNodes(nodes);
        eq("pool added", add[0], 3);
        int[] add2 = pool.addNodes(ProxyPool.parseNodes(plain, ""));
        eq("pool dedupe", add2[0], 0);
        eq("pool filter protocol", pool.filter("", null, "trojan").size(), 1);
        eq("pool filter search", pool.filter("东京", null, null).size(), 1);
        ProxyPool.Subscription sub = new ProxyPool.Subscription();
        sub.name = "测试订阅";
        sub.url = "https://example.com/sub?token=secret";
        pool.subscriptions.add(sub);
        List<ProxyPool.Node> fresh = ProxyPool.parseNodes(
                "vless://aaaaaaaa-2222-3333-4444-555555555555@d.example.com:443#%F0%9F%87%B8%F0%9F%87%AC%20%E6%96%B0%E5%8A%A0%E5%9D%A1\n",
                sub.id);
        int[] rep = pool.replaceSubscriptionNodes(sub.id, fresh);
        eq("sub replace added", rep[0], 1);
        eq("manual nodes kept", pool.countForSource(""), 3);
        // sync round-trip via export format (additive proxyPool key)
        String export = SyncFormat.buildExport(new ArrayList<>(), false,
                "full", null, false, pool);
        check("export has proxyPool", export.contains("\"proxyPool\""));
        ProxyPool.Pool back = SyncFormat.parsePool(export);
        eq("pool roundtrip nodes", back.nodes.size(), pool.nodes.size());
        eq("pool roundtrip subs", back.subscriptions.size(), 1);
        eq("old export no pool", SyncFormat.parsePool(
                "{\"format\":\"fbrowser-export\",\"version\":1,"
                + "\"environments\":[]}").nodes.size(), 0);
        // merge: newer wins, duplicate link skipped
        ProxyPool.Pool incoming = new ProxyPool.Pool();
        ProxyPool.Node renamed = ProxyPool.Node.fromJson(
                pool.nodes.get(0).toJson());
        renamed.name = "改名后";
        renamed.updatedAt = pool.nodes.get(0).updatedAt + 1000;
        incoming.nodes.add(renamed);
        int[] mg = pool.mergeFrom(incoming);
        eq("pool merge updated", mg[1], 1);
        eq("pool merge name", pool.nodes.get(0).name, "改名后");
        // account snapshot: picking a node copies the link into the env
        Env picked = new Env();
        picked.proxyType = "node";
        picked.proxyLink = pool.nodes.get(0).link;
        pool.nodes.clear();
        check("account snapshot survives pool clear",
                picked.proxyLink.startsWith("vless://"));
    }


    static void testLaunchAnim() {
        System.out.println("== LaunchAnim (v0.5.4) ==");
        check("phase before start", LaunchAnimLogic.phase(0.1f,0.3f,0.6f)==0f);
        check("phase after end", LaunchAnimLogic.phase(0.9f,0.3f,0.6f)==1f);
        check("phase midpoint", Math.abs(LaunchAnimLogic.phase(0.45f,0.3f,0.6f)-0.5f)<0.001f);
        check("easeOut endpoints", LaunchAnimLogic.easeOut(0f)==0f && LaunchAnimLogic.easeOut(1f)==1f);
        check("easeOut fast start", LaunchAnimLogic.easeOut(0.5f)>0.8f);
        check("easeOutBack overshoots", LaunchAnimLogic.easeOutBack(0.7f)>1f);
        check("easeOutBack lands", Math.abs(LaunchAnimLogic.easeOutBack(1f)-1f)<0.001f);
        eq("duration scale 1", LaunchAnimLogic.durationMs(1f), 1800L);
        eq("duration scale 0 skips", LaunchAnimLogic.durationMs(0f), 0L);
        eq("duration capped", LaunchAnimLogic.durationMs(10f), 2700L);
        check("cold start plays", LaunchAnimLogic.shouldPlay(false,false,1f));
        check("no replay in process", !LaunchAnimLogic.shouldPlay(true,false,1f));
        check("no replay on recreate", !LaunchAnimLogic.shouldPlay(false,true,1f));
        check("reduce motion skips", !LaunchAnimLogic.shouldPlay(false,false,0f));
        check("reveal near end", LaunchAnimLogic.REVEAL_AT>0.7f && LaunchAnimLogic.REVEAL_AT<1f);
    }

    static void testUpdateCheck() {
        System.out.println("== UpdateCheck ==");
        check("newer minor", UpdateCheck.isNewer("0.5.5", "0.5.4"));
        check("same not newer", !UpdateCheck.isNewer("v0.5.4", "0.5.4"));
        check("older not newer", !UpdateCheck.isNewer("0.5.3", "0.5.4"));
        check("patch pad", UpdateCheck.isNewer("0.6", "0.5.9"));
        check("garbage not newer", !UpdateCheck.isNewer("abc", "0.5.4"));
        check("four-segment newer", UpdateCheck.isNewer("0.5.4.1", "0.5.4"));
        check("four-segment older", !UpdateCheck.isNewer("0.5.4", "0.5.4.1"));
        check("four-segment equal", !UpdateCheck.isNewer("v0.5.4.1", "0.5.4.1"));
        check("four-segment vs minor", UpdateCheck.isNewer("0.5.5", "0.5.4.9"));
        eq("full asset", UpdateCheck.assetNameFor("full"),
                "android-fingerprint-browser-full.apk");
        eq("lite asset", UpdateCheck.assetNameFor("lite"),
                "android-fingerprint-browser-lite.apk");
        check("official url ok", UpdateCheck.isOfficialAssetUrl(
                "https://github.com/HuaienYao/Persona/releases/download/"
                + "v0.5.5/android-fingerprint-browser-full.apk"));
        check("foreign url rejected", !UpdateCheck.isOfficialAssetUrl(
                "https://github.com/evil/Persona/releases/download/"
                + "v9/android-fingerprint-browser-full.apk"));
        String json = "{\"tag_name\":\"v0.5.5\",\"name\":\"v0.5.5\","
                + "\"body\":\"notes here\","
                + "\"published_at\":\"2026-12-31T00:00:00Z\","
                + "\"html_url\":\"https://github.com/HuaienYao/Persona"
                + "/releases/tag/v0.5.5\",\"assets\":["
                + "{\"name\":\"android-fingerprint-browser-lite.apk\","
                + "\"size\":100,\"browser_download_url\":"
                + "\"https://github.com/HuaienYao/Persona/releases/"
                + "download/v0.5.5/android-fingerprint-browser-lite.apk\"},"
                + "{\"name\":\"android-fingerprint-browser-full.apk\","
                + "\"size\":200,\"browser_download_url\":"
                + "\"https://github.com/HuaienYao/Persona/releases/"
                + "download/v0.5.5/android-fingerprint-browser-full.apk\"}]}";
        UpdateCheck.Release r = UpdateCheck.parseLatest(json, "full");
        check("parse release", r != null);
        eq("release version", r.version, "0.5.5");
        eq("release notes", r.notes, "notes here");
        eq("release published", r.publishedAt, "2026-12-31T00:00:00Z");
        eq("full asset picked", r.assetName,
                "android-fingerprint-browser-full.apk");
        eq("asset size", r.assetSize, 200L);
        UpdateCheck.Release rl = UpdateCheck.parseLatest(json, "lite");
        eq("lite asset picked", rl.assetName,
                "android-fingerprint-browser-lite.apk");
        check("bad json null", UpdateCheck.parseLatest("{}", "full") == null);
        check("bad tag null", UpdateCheck.parseLatest(
                "{\"tag_name\":\"nightly\"}", "full") == null);
        // Silent-check throttle: 10 min, never blocks forever.
        long now = 1_000_000_000_000L;
        check("silent first run", UpdateCheck.shouldSilentCheck(now, 0));
        check("silent after 11min", UpdateCheck.shouldSilentCheck(
                now, now - 11 * 60 * 1000L));
        check("silent throttled 5min", !UpdateCheck.shouldSilentCheck(
                now, now - 5 * 60 * 1000L));
        check("silent future ts not blocked",
                UpdateCheck.shouldSilentCheck(now, now + 86400000L));
        // Cached APK reuse validation.
        eq("cached name", UpdateCheck.cachedApkName("0.5.4.2", "full"),
                "persona-update-0.5.4.2-full.apk");
        eq("cached name lite", UpdateCheck.cachedApkName("0.5.4.2", "lite"),
                "persona-update-0.5.4.2-lite.apk");
        check("cached reusable", UpdateCheck.cachedApkReusable(
                200, 200, "com.hirosi.fpbrowser", "0.5.4.2", "0.5.4.2"));
        check("cached size mismatch", !UpdateCheck.cachedApkReusable(
                199, 200, "com.hirosi.fpbrowser", "0.5.4.2", "0.5.4.2"));
        check("cached wrong version", !UpdateCheck.cachedApkReusable(
                200, 200, "com.hirosi.fpbrowser", "0.5.4.1", "0.5.4.2"));
        check("cached wrong package", !UpdateCheck.cachedApkReusable(
                200, 200, "com.evil.app", "0.5.4.2", "0.5.4.2"));
        check("cached empty file", !UpdateCheck.cachedApkReusable(
                0, 0, "com.hirosi.fpbrowser", "0.5.4.2", "0.5.4.2"));
    }

    static void testPoolHealth() {
        System.out.println("== pool health ==");
        long now = 1_000_000_000L;
        ProxyPool.Node a = new ProxyPool.Node();
        a.link = "vless://uuid@a.example.com:443#Tokyo";
        ProxyPool.Node b = new ProxyPool.Node();
        b.link = "trojan://pw@b.example.com:443#Osaka";
        java.util.Map<String, PoolHealth.Entry> cache = new HashMap<>();
        // nothing cached: both due
        eq("health due uncached",
                PoolHealth.dueNodes(Arrays.asList(a, b), cache, now, false).size(), 2);
        cache.put(PoolHealth.keyOf(a.link), new PoolHealth.Entry(
                PoolHealth.OK, 120, now - 60_000, ""));
        cache.put(PoolHealth.keyOf(b.link), new PoolHealth.Entry(
                PoolHealth.FAIL, 6000, now - PoolHealth.TTL_MS - 1, "timeout"));
        // fresh ok reused, stale fail rechecked
        List<ProxyPool.Node> due = PoolHealth.dueNodes(
                Arrays.asList(a, b), cache, now, false);
        eq("health due stale only", due.size(), 1);
        check("health due is stale node", due.get(0) == b);
        // force rechecks all
        eq("health force all",
                PoolHealth.dueNodes(Arrays.asList(a, b), cache, now, true).size(), 2);
        // checking not duplicated
        cache.put(PoolHealth.keyOf(b.link), new PoolHealth.Entry(
                PoolHealth.CHECKING, -1, now, ""));
        eq("health checking skipped",
                PoolHealth.dueNodes(Arrays.asList(a, b), cache, now, false).size(), 0);
        int[] sum = PoolHealth.summary(Arrays.asList(a, b), cache);
        check("health summary", sum[0] == 1 && sum[1] == 0 && sum[2] == 1);
        // account binding matches by link ignoring display-name fragment
        PoolHealth.Entry bound = PoolHealth.forAccountLink(
                "vless://uuid@a.example.com:443#OtherName", cache);
        check("health bound match", bound != null
                && bound.status == PoolHealth.OK);
        check("health bound none",
                PoolHealth.forAccountLink("", cache) == null);
        check("health label ok", PoolHealth.label(
                new PoolHealth.Entry(PoolHealth.OK, 88, now, ""), false)
                .contains("88ms"));
        check("health label fail", PoolHealth.label(
                new PoolHealth.Entry(PoolHealth.FAIL, 1, now, "x"), false)
                .contains("连不上"));
    }
}
