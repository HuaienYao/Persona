package com.hirosi.fpbrowser;

/** Local fingerprint self-check page, served via shouldInterceptRequest. */
public final class SelfCheck {
    public static final String URL = "https://fpbrowser.local/selfcheck";

    private SelfCheck() {}

    public static String html(Env e, boolean multiProfile, String flavor) {
        return html(e, multiProfile, flavor, null);
    }

    public static String html(Env e, boolean multiProfile, String flavor,
                              String realWebViewChromeVersion) {
        return html(e, multiProfile, flavor, realWebViewChromeVersion,
                "zh", false, 0xFF6C5CE7);
    }

    /**
     * UI-language / dark-mode / accent aware variant (v0.5.1). The page
     * language follows the APP interface language; the fingerprint values
     * it reports (navigator.language etc.) are the environment's own.
     */
    public static String html(Env e, boolean multiProfile, String flavor,
                              String realWebViewChromeVersion,
                              String uiLang, boolean night, int accent) {
        return html(e, multiProfile, flavor, realWebViewChromeVersion,
                uiLang, night, accent, null);
    }

    public static String html(Env e, boolean multiProfile, String flavor,
                              String realWebViewChromeVersion,
                              String uiLang, boolean night, int accent,
                              String realAndroidVersion) {
        boolean en = "en".equals(uiLang);
        String accentCss = String.format("#%06x", accent & 0xFFFFFF);
        return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<title>指纹自查</title><style>"
            + "body{font-family:sans-serif;margin:0;padding:20px 16px 32px;"
            + "line-height:1.55;background:#f6f7f9;color:#17191c}"
            + "h2{font-size:22px;margin:4px 0 8px}"
            + "table{border-collapse:separate;border-spacing:0;width:100%;"
            + "font-size:13px;background:#fff;border:1px solid #e5e7eb;"
            + "border-radius:16px;overflow:hidden}"
            + "td{border-bottom:1px solid #eef0f2;padding:10px 12px;"
            + "word-break:break-all;vertical-align:top}"
            + "tr:last-child td{border-bottom:none}"
            + "td:first-child{color:#6b7280;width:34%}"
            + ".warn{background:#fff7e8;border:1px solid #f3dfae;padding:12px;"
            + "border-radius:16px}"
            + "a{color:#6c5ce7;text-decoration:none;font-weight:600}"
            + "@media(prefers-color-scheme:dark){body{background:#121417;color:#f2f3f5}"
            + "table{background:#1e2126;border-color:#2c3038}"
            + "td{border-bottom-color:#262a31}td:first-child{color:#9aa3af}"
            + ".warn{background:#2a2417;border-color:#4a3f22}}"
            + "a{color:" + accentCss + "}"
            + (night
                    ? "body{background:#121417;color:#f2f3f5}"
                            + "table{background:#1e2126;border-color:#2c3038}"
                            + "td{border-bottom-color:#262a31}"
                            + "td:first-child{color:#9aa3af}"
                            + ".warn{background:#2a2417;border-color:#4a3f22}"
                    : "body{background:#f6f7f9;color:#17191c}"
                            + "table{background:#fff;border-color:#e5e7eb}"
                            + "td{border-bottom-color:#eef0f2}"
                            + "td:first-child{color:#6b7280}"
                            + ".warn{background:#fff7e8;border-color:#f3dfae}")
            + "</style></head><body>"
            + "<h2>" + (en ? "Fingerprint check" : "指纹自查") + " · " + esc(e.name) + "</h2>"
            + (en ? "<p>Values <b>actually read by web pages</b>. Switch "
                    + "environments and compare: Canvas hash / model / timezone "
                    + "/ language should change per environment and stay stable "
                    + "within one.</p>"
                    : "<p>下面是<b>网页实际读到</b>的值。切换环境后回到本页对比，"
                    + "Canvas 哈希 / 机型 / 时区 / 语言应该随环境变化，同一环境多次打开应保持一致。</p>")
            + "<table id='t'></table>"
            + "<p class='warn'>" + (en ? "Multi-profile isolation: " : "多 Profile 隔离：")
            + (multiProfile
                    ? (en ? "supported ✅ (separate cookies/storage per environment)"
                            : "本机 WebView 支持 ✅（每环境独立 Cookie/存储）")
                    : (en ? "<b>not supported</b> ❌ login state may leak between "
                            + "environments; upgrade the system WebView"
                            : "本机 WebView <b>不支持</b> ❌ 环境间登录态可能互通，请升级系统 WebView"))
            + "<br>" + (en ? "Version: " : "版本：") + esc(flavor)
            + (en ? " · Proxy: " : " · 代理：") + esc(e.summary()) + "</p>"
            + "<p>" + (en ? "Check egress IP (visits external sites): "
                    : "查出口 IP（会访问外部站点）：")
            + "<a href='https://ipapi.co/json/'>ipapi.co</a>"
            + " · <a href='https://browserleaks.com/ip'>browserleaks</a></p>"
            + "<script>"
            + "function row(k,v){var tr=document.createElement('tr');"
            + "tr.innerHTML='<td>'+k+'</td><td></td>';tr.children[1].textContent=String(v);"
            + "document.getElementById('t').appendChild(tr);}"
            + "function canvasHash(){try{var c=document.createElement('canvas');c.width=280;c.height=60;"
            + "var x=c.getContext('2d');x.fillStyle='#f60';x.fillRect(10,10,120,40);"
            + "x.font='16px Arial';x.fillStyle='#069';x.fillText('fpbrowser ✓ 123',12,35);"
            + "x.beginPath();x.arc(220,30,20,0,Math.PI*2);x.fillStyle='rgba(0,128,0,.6)';x.fill();"
            + "var s=c.toDataURL();var h=0;for(var i=0;i<s.length;i++){h=((h<<5)-h+s.charCodeAt(i))|0;}"
            + "return (h>>>0).toString(16);}catch(err){return 'err '+err;}}"
            + "function gl(){try{var c=document.createElement('canvas');"
            + "var g=c.getContext('webgl2')||c.getContext('webgl');if(!g)return 'no webgl';"
            + "var ext=g.getExtension('WEBGL_debug_renderer_info');"
            + "return g.getParameter(ext?ext.UNMASKED_VENDOR_WEBGL:g.VENDOR)+' | '"
            + "+g.getParameter(ext?ext.UNMASKED_RENDERER_WEBGL:g.RENDERER);}catch(err){return 'err';}}"
            + "row('User-Agent',navigator.userAgent);"
            + "row('" + (en ? "Language navigator.language" : "语言 navigator.language") + "',navigator.language+' / '+(navigator.languages||[]).join(','));"
            + "row('" + (en ? "Header Accept-Language" : "请求头 Accept-Language") + "','系统语言（WebView 无法改写，HTTPS 下改不了）；"
            + "环境语言 " + esc(e.language) + " 只影响 navigator.language。"
            + "BrowserScan 的 language 项读的是请求头，所以会显示系统语言，这是已知限制');"
            + "row('" + (en ? "Environment Chrome version" : "环境 Chrome 版本") + "','" + esc(e.chromeVersion) + "');"
            + "row('" + (en ? "Real WebView Chrome version" : "真机 WebView Chrome 版本") + "','"
            + esc(realWebViewChromeVersion == null ? "未能检测" : realWebViewChromeVersion)
            + "（与环境大版本不一致时，Sec-CH-UA 请求头会露馅，"
            + "请在编辑环境里一键对齐）');"
            + "row('" + (en ? "Environment Android version" : "环境安卓版本") + "','" + esc(e.androidVersion) + "');"
            + "row('" + (en ? "Real device Android version" : "真机安卓版本") + "','"
            + esc(realAndroidVersion == null ? "未能检测" : realAndroidVersion)
            + "（与环境大版本不一致时旧系统配新 Chrome 可能被风控拒绝，"
            + "请在编辑环境里一键对齐；导入环境不会被自动修改）');"
            + "row('" + (en ? "Environment timezone/language" : "环境设定时区/语言") + "','" + esc(e.timezone) + " / " + esc(e.language) + "（下面四项应与此一致）');"
            + "row('" + (en ? "Timezone 1 Intl resolvedOptions" : "时区① Intl resolvedOptions") + "',Intl.DateTimeFormat().resolvedOptions().timeZone"
            + "+' / '+Intl.DateTimeFormat().resolvedOptions().locale);"
            + "row('" + (en ? "Timezone 2 Date.toString" : "时区② Date.toString") + "',new Date().toString());"
            + "row('" + (en ? "Timezone 3 getTimezoneOffset" : "时区③ getTimezoneOffset") + "',new Date().getTimezoneOffset()+' 分钟');"
            + "row('" + (en ? "Timezone 4 Intl formatted now" : "时区④ Intl 格式化当前时间") + "',"
            + "(function(){try{return new Intl.DateTimeFormat(undefined,"
            + "{dateStyle:'full',timeStyle:'long'}).format(new Date());}"
            + "catch(err){return new Intl.DateTimeFormat().format(new Date());}})());"
            + "row('" + (en ? "Screen" : "屏幕") + "',screen.width+'x'+screen.height+' DPR '+window.devicePixelRatio);"
            + "row('" + (en ? "CPU threads / memory" : "CPU 线程 / 内存") + "',navigator.hardwareConcurrency+' / '+navigator.deviceMemory+' GB');"
            + "row('" + (en ? "Touch points" : "触摸点") + "',navigator.maxTouchPoints);"
            + "row('" + (en ? "Platform" : "平台") + "',navigator.platform+' vendor='+navigator.vendor);"
            + "row('" + (en ? "UA-CH model" : "UA-CH 型号") + "',(navigator.userAgentData?navigator.userAgentData.platform:'-'));"
            + "if(navigator.userAgentData&&navigator.userAgentData.getHighEntropyValues){"
            + "navigator.userAgentData.getHighEntropyValues(['model','platformVersion','uaFullVersion'])"
            + ".then(function(v){row('" + (en ? "UA-CH high entropy" : "UA-CH 高熵") + "',JSON.stringify(v));});}"
            + "row('" + (en ? "Canvas hash" : "Canvas 哈希") + "',canvasHash());"
            + "row('WebGL',gl());"
            + "row('WebRTC',typeof RTCPeerConnection);"
            + "row('webdriver',navigator.webdriver);"
            + "</script>"
            + "<p class='warn'>注意：Google 搜 my time zone 这类结果是按<b>出口 IP 的地理位置</b>"
            + "在服务端生成的，时区设置只改浏览器报告的时区（上面四项）。"
            + "想让 Google 显示东京，必须给本环境配日本代理/节点，不能直连。</p>"
            + "</body></html>";
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
