package com.hirosi.fpbrowser;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.webkit.Profile;
import androidx.webkit.ProfileStore;
import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Executors;

/**
 * Lightweight fingerprint browser.
 * - Unlimited environments/accounts, each a WebView multi-Profile.
 * - Keep-alive pool (default 3, settable 1-5; 1 = old single mode):
 *   switching to a pooled account does not reload its page. LRU eviction
 *   destroys the least-recently-used WebView.
 * - ProxyController is GLOBAL, not per-WebView: only the foreground
 *   account's egress is applied. Background accounts with the same egress
 *   keep running; different-egress background accounts are paused
 *   (onPause + stopLoading) so their traffic can never leave through
 *   another account's proxy.
 * - Per-environment proxy: HTTP/HTTPS/SOCKS5 via LocalProxy (auth capable),
 *   node links (VLESS/VMess/...) via embedded sing-box in the full flavor.
 * - If a proxy fails, pages are NOT loaded directly (no silent IP leak).
 */
public class MainActivity extends Activity {
    private static final int REQ_EXPORT_SAF = 1001;
    private static final int REQ_IMPORT_SAF = 1002;
    private static final int REQ_FILE_CHOOSER = 1003;

    private EnvStore store;
    private Env current;
    private WebView webView; // foreground view (also in poolViews)
    private final Map<String, WebView> poolViews = new LinkedHashMap<>();
    private AccountLogic.KeepAlivePool pool;
    private final Map<String, Boolean> pageFinished = new HashMap<>();
    private final Map<String, Runnable> pendingReady = new HashMap<>();
    private String appliedProxyKey; // egress currently in ProxyController
    private String pendingQuotaUuid;
    private Button broadcastBtn;
    private Button approvalBtn;
    private final android.os.Handler approvalHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable approvalPoll = new Runnable() {
        @Override public void run() {
            pollApprovalCards();
            if (current != null && webView != null && !homeVisible) {
                probeForegroundUsage(current, webView);
            }
            processQuotaQueue();
            if (current != null && !homeVisible
                    && AccountLogic.isMuseAccount(current)) {
                maybeAutoQuota(current, false, "定时检查");
            }
            approvalHandler.postDelayed(this, 5000);
        }
    };
    private List<String> broadcastQueue;
    private String broadcastText;
    private int broadcastIdx;
    private FrameLayout container;
    private EditText addressBar;
    private TextView statusBar;
    private Button envButton;
    // v0.4.0 叠号式界面：账号首页覆盖层 + 浏览器页
    private LinearLayout homePage;
    private LinearLayout homeCards;
    private TextView homeSubtitle;
    private EditText homeSearch;
    private LinearLayout homeChips;
    private TextView topTitle;
    private TextView topSubtitle;
    private TextView topAvatar;
    private LinearLayout addressRow;
    private boolean homeVisible = true;
    private ProgressBar progress;
    private boolean multiProfile;
    private boolean docStartScript;
    private LocalProxy localProxy;
    private final SingBoxManager singBox = new SingBoxManager();
    private int switchGeneration = 0;
    private String pendingExportText;
    private boolean pendingGroupMessages = true;
    private String pendingExportName;
    private ValueCallback<Uri[]> fileChooserCallback;

    private String cachedRealChromeVersion;

    /**
     * Real system WebView Chrome version (e.g. "143.0.7499.34"), or null.
     * New/regenerated envs align their template chromeVersion to this:
     * Sec-CH-UA request headers carry the real version and cannot be
     * rewritten, so a far-off template version gets flagged (BrowserScan
     * "Browser" row) even though UA/UA-CH are internally consistent.
     */
    private String realWebViewChromeVersion() {
        if (cachedRealChromeVersion != null) return cachedRealChromeVersion;
        try {
            PackageInfo pi = WebView.getCurrentWebViewPackage();
            if (pi != null && Env.isValidChromeVersion(pi.versionName)) {
                cachedRealChromeVersion = pi.versionName.trim();
                return cachedRealChromeVersion;
            }
        } catch (Exception ignored) {}
        try {
            String ua = WebSettings.getDefaultUserAgent(this);
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("Chrome/([0-9]+(?:\\.[0-9]+)+)").matcher(ua);
            if (m.find() && Env.isValidChromeVersion(m.group(1))) {
                cachedRealChromeVersion = m.group(1);
            }
        } catch (Exception ignored) {}
        return cachedRealChromeVersion;
    }

    /** Align a fresh identity's Chrome version to the real WebView. */
    private void alignToRealWebView(Env e) {
        String real = realWebViewChromeVersion();
        if (real != null) e.alignChromeVersion(real);
    }

    // ------------------------------------------------------------ lifecycle
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = new EnvStore(this);
        if (store.envs.isEmpty()) {
            Env e = Env.createRandom("环境 1");
            alignToRealWebView(e);
            store.envs.add(e);
            store.currentUuid = e.uuid;
            store.save();
        }
        current = store.current();
        pool = new AccountLogic.KeepAlivePool(store.keepAliveCount);
        multiProfile = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE);
        docStartScript = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT);
        buildUi();
        registerBackCallback();
        String start = AccountLogic.sanitizeLastUrl(current);
        if (start.isEmpty()) start = SelfCheck.URL;
        switchToEnv(current, start);
        if (!multiProfile) {
            toast("警告：本机 WebView 不支持多 Profile，环境间登录态可能互通，请升级系统 WebView");
        }
        approvalHandler.postDelayed(approvalPoll, 3000);
        refreshApprovalBanner();
    }

    @Override protected void onPause() {
        super.onPause();
        for (WebView wv : poolViews.values()) wv.onPause();
        persistCurrentUrl();
        store.save();
    }

    @Override protected void onResume() {
        super.onResume();
        resumePoolViews();
    }

    /** Foreground + same-egress background accounts run; others stay paused. */
    private void resumePoolViews() {
        for (Map.Entry<String, WebView> en : poolViews.entrySet()) {
            Env e = store.byUuid(en.getKey());
            if (e != null && current != null
                    && AccountLogic.canRunInBackground(e, current)) {
                en.getValue().onResume();
            }
        }
    }

    @Override protected void onDestroy() {
        approvalHandler.removeCallbacks(approvalPoll);
        cleanupHiddenQuota();
        destroyAllWebViews();
        stopProxies();
        super.onDestroy();
    }

    private void registerBackCallback() {
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, () -> {
                        if (!homeVisible && webView != null && webView.canGoBack()) {
                            webView.goBack();
                        } else if (!homeVisible) {
                            showHome(true);
                        } else {
                            finish();
                        }
                    });
        }
    }

    @Override public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    // ------------------------------------------------------------ UI
    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    // ------------------------------------------------------------ v0.4.0 visual system
    private boolean night() {
        return (getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }
    private int cBg() { return night() ? 0xFF0E0F1A : 0xFFF4F4FA; }
    private int cCard() { return night() ? 0xFF1A1C2B : 0xFFFFFFFF; }
    private int cText() { return night() ? 0xFFF2F3F5 : 0xFF17191C; }
    private int cMuted() { return night() ? 0xFF9AA3AF : 0xFF6B7280; }
    private int cBorder() { return night() ? 0xFF2C2F45 : 0xFFE4E4F0; }
    private int cAccent() { return 0xFF6C5CE7; }
    private int platformColor(String tag) {
        if (tag == null) return cAccent();
        if (tag.equalsIgnoreCase("Muse")) return 0xFFD97757;
        if (tag.equalsIgnoreCase("Gemini")) return 0xFF4285F4;
        if (tag.equalsIgnoreCase("ChatGPT")) return 0xFF10A37F;
        return cAccent();
    }
    private GradientDrawable rounded(int fill, int stroke, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp((int) radiusDp));
        if (stroke != 0) g.setStroke(Math.max(1, dp(1)), stroke);
        return g;
    }
    private android.graphics.drawable.Drawable rippleBg(int fill, int stroke,
                                                         float radiusDp) {
        int ripple = night() ? 0x33FFFFFF : 0x22000000;
        return new RippleDrawable(ColorStateList.valueOf(ripple),
                rounded(fill, stroke, radiusDp), null);
    }
    private TextView text(String t, int sp, int color, boolean bold) {
        TextView v = new TextView(this);
        v.setText(t);
        v.setTextSize(sp);
        v.setTextColor(color);
        if (bold) v.setTypeface(Typeface.DEFAULT_BOLD);
        return v;
    }
    private TextView avatarView(Env e, int sizeDp) {
        TextView v = new TextView(this);
        String name = e.name == null || e.name.trim().isEmpty()
                ? "?" : e.name.trim();
        v.setText(name.substring(0, 1).toUpperCase());
        v.setTextColor(Color.WHITE);
        v.setTextSize(sizeDp / 2.2f);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setGravity(Gravity.CENTER);
        int pc = platformColor(e.platformTag);
        GradientDrawable g = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{pc, (pc & 0x00FFFFFF) | 0xFF000000});
        // lighten second stop toward brand purple for depth
        g.setColors(new int[]{pc, blend(pc, cBrand2())});
        g.setShape(GradientDrawable.OVAL);
        v.setBackground(g);
        v.setElevation(dp(2));
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        return v;
    }
    private TextView chip(String t, int color, boolean filled) {
        TextView v = text(t, 11, filled ? Color.WHITE : color, true);
        v.setPadding(dp(8), dp(3), dp(8), dp(3));
        v.setBackground(rounded(filled ? color : (night() ? 0xFF262A31 : 0xFFF1F2F4),
                filled ? 0 : cBorder(), 999));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, dp(6), 0);
        v.setLayoutParams(lp);
        return v;
    }
    private LinearLayout cardLayout() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        card.setBackground(rippleBg(cCard(), cBorder(), 20));
        card.setElevation(dp(2));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(16), dp(6), dp(16), dp(6));
        card.setLayoutParams(lp);
        return card;
    }
    private Button iconBtn(String symbol, String label,
                           View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(symbol + "\n" + label);
        b.setTextSize(11);
        b.setAllCaps(false);
        b.setTextColor(cText());
        b.setBackground(rippleBg(Color.TRANSPARENT, 0, 14));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(4), dp(6), dp(4), dp(6));
        b.setOnClickListener(l);
        b.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return b;
    }

    private Button btn(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTextColor(cText());
        b.setBackground(rippleBg(cCard(), cBorder(), 999));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(14), dp(8), dp(14), dp(8));
        b.setOnClickListener(l);
        return b;
    }

    private int blend(int a, int b) {
        int r = (Color.red(a) + Color.red(b)) / 2;
        int g = (Color.green(a) + Color.green(b)) / 2;
        int bl = (Color.blue(a) + Color.blue(b)) / 2;
        return Color.rgb(r, g, bl);
    }

    // ------------------------------------------------------------ v0.5.0 visual system
    // Deep-space purple brand. Persona = 千面英文名.
    private int cBrand1() { return 0xFF2B1055; }
    private int cBrand2() { return 0xFF6C5CE7; }
    private int cBrand3() { return 0xFF00C2FF; }
    private GradientDrawable gradient(int[] colors, float radiusDp) {
        GradientDrawable g = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR, colors);
        g.setCornerRadius(dp((int) radiusDp));
        return g;
    }
    private GradientDrawable brandGradient(float radiusDp) {
        return gradient(new int[]{cBrand1(), cBrand2(), 0xFF3D5AFE}, radiusDp);
    }
    private GradientDrawable softGradient(float radiusDp) {
        return night()
                ? gradient(new int[]{0xFF241B4D, 0xFF171A2E}, radiusDp)
                : gradient(new int[]{0xFFEFEBFF, 0xFFE3F2FF}, radiusDp);
    }
    private int quotaBarColor(Env e) {
        switch (AccountLogic.quotaBarLevel(e)) {
            case 2: return 0xFFE5484D;
            case 1: return 0xFFF5A623;
            case 0: return 0xFF2E9E5B;
            default: return cMuted();
        }
    }
    /** Quota progress bar: track + coloured fill + 已用/剩余/更新时间 row. */
    private LinearLayout quotaBarView(Env e, boolean detailed) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        double rem = AccountLogic.effectiveRemaining(e);
        double frac = AccountLogic.quotaRemainingFraction(e);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        String unit = e.quotaUnit == null || e.quotaUnit.isEmpty() ? "" : e.quotaUnit;
        String left;
        if (frac >= 0) {
            left = "额度剩余 " + trimNum(rem) + unit
                    + (e.quotaUsed >= 0 ? " · 已用 " + trimNum(e.quotaUsed) + unit : "");
        } else {
            left = AccountLogic.quotaStatusLabel(e,
                    quotaFetching.contains(e.uuid),
                    store != null && store.autoQuotaEnabled);
        }
        TextView lt = text(left, 12, frac >= 0 ? cText() : cMuted(), frac >= 0);
        head.addView(lt, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (frac >= 0) {
            head.addView(text(Math.round(frac * 100) + "%", 13,
                    quotaBarColor(e), true));
        }
        box.addView(head);
        FrameLayout track = new FrameLayout(this);
        track.setBackground(rounded(night() ? 0xFF2A2E3A : 0xFFE9EAF2, 0, 999));
        LinearLayout.LayoutParams trackLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(8));
        trackLp.setMargins(0, dp(6), 0, 0);
        track.setLayoutParams(trackLp);
        if (frac > 0) {
            View fill = new View(this);
            int col = quotaBarColor(e);
            fill.setBackground(gradient(new int[]{col,
                    col == 0xFF2E9E5B ? 0xFF34D399
                            : col == 0xFFF5A623 ? 0xFFFBBF24 : 0xFFF87171}, 999));
            FrameLayout.LayoutParams fillLp = new FrameLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT);
            track.addView(fill, fillLp);
            final double f = Math.max(0.03, frac);
            track.post(() -> {
                fillLp.width = (int) (track.getWidth() * f);
                fill.setLayoutParams(fillLp);
            });
        }
        box.addView(track);
        if (detailed) {
            StringBuilder meta = new StringBuilder();
            if (e.quotaResetAt > 0) {
                meta.append("重置 ").append(new java.text.SimpleDateFormat(
                        "MM-dd", java.util.Locale.ROOT)
                        .format(new java.util.Date(e.quotaResetAt)));
            }
            if (e.quotaNote != null && !e.quotaNote.isEmpty()) {
                if (meta.length() > 0) meta.append(" · ");
                meta.append(e.quotaNote);
            }
            String upd = AccountLogic.quotaUpdatedLabel(e);
            if (!upd.isEmpty()) {
                if (meta.length() > 0) meta.append(" · ");
                meta.append(upd);
            }
            if (meta.length() > 0) {
                TextView m = text(meta.toString(), 11,
                        e.quotaFetchFailedAt > e.quotaUpdatedAt
                                ? 0xFFE5484D : cMuted(), false);
                m.setPadding(0, dp(5), 0, 0);
                box.addView(m);
            }
        }
        return box;
    }

    /** Minimal line icons drawn on canvas (no emoji, no image assets). */
    private class IconView extends View {
        private final String kind;
        private final int color;
        IconView(String kind, int color, int sizeDp) {
            super(MainActivity.this);
            this.kind = kind;
            this.color = color;
            setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        }
        @Override protected void onDraw(android.graphics.Canvas c) {
            super.onDraw(c);
            float w = getWidth(), h = getHeight();
            float u = Math.min(w, h) / 24f;
            android.graphics.Paint p = new android.graphics.Paint(
                    android.graphics.Paint.ANTI_ALIAS_FLAG);
            p.setColor(color);
            p.setStyle(android.graphics.Paint.Style.STROKE);
            p.setStrokeWidth(1.9f * u);
            p.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            p.setStrokeJoin(android.graphics.Paint.Join.ROUND);
            android.graphics.Path path = new android.graphics.Path();
            switch (kind) {
                case "home":
                    path.moveTo(4*u,11*u); path.lineTo(12*u,4*u); path.lineTo(20*u,11*u);
                    path.moveTo(6.5f*u,9.5f*u); path.lineTo(6.5f*u,20*u);
                    path.lineTo(17.5f*u,20*u); path.lineTo(17.5f*u,9.5f*u);
                    break;
                case "grid":
                    c.drawRoundRect(4*u,4*u,11*u,11*u,2*u,2*u,p);
                    c.drawRoundRect(13*u,4*u,20*u,11*u,2*u,2*u,p);
                    c.drawRoundRect(4*u,13*u,11*u,20*u,2*u,2*u,p);
                    c.drawRoundRect(13*u,13*u,20*u,20*u,2*u,2*u,p);
                    return;
                case "chat":
                    path.moveTo(4*u,5*u); path.lineTo(20*u,5*u); path.lineTo(20*u,16*u);
                    path.lineTo(12*u,16*u); path.lineTo(7*u,20*u); path.lineTo(7*u,16*u);
                    path.lineTo(4*u,16*u); path.close();
                    break;
                case "gauge":
                    path.addArc(new android.graphics.RectF(4*u,5*u,20*u,21*u),180,180);
                    path.moveTo(12*u,13*u); path.lineTo(16.5f*u,8.5f*u);
                    c.drawPath(path,p);
                    p.setStyle(android.graphics.Paint.Style.FILL);
                    c.drawCircle(12*u,13*u,1.6f*u,p);
                    return;
                case "shield":
                    path.moveTo(12*u,3.5f*u); path.lineTo(19*u,6*u);
                    path.lineTo(19*u,12*u);
                    path.quadTo(19*u,18*u,12*u,20.5f*u);
                    path.quadTo(5*u,18*u,5*u,12*u);
                    path.lineTo(5*u,6*u); path.close();
                    path.moveTo(9*u,12*u); path.lineTo(11.2f*u,14.2f*u);
                    path.lineTo(15.5f*u,9.8f*u);
                    break;
                case "bookmark":
                    path.moveTo(6.5f*u,4*u); path.lineTo(17.5f*u,4*u);
                    path.lineTo(17.5f*u,20*u); path.lineTo(12*u,16*u);
                    path.lineTo(6.5f*u,20*u); path.close();
                    break;
                case "refresh":
                    path.addArc(new android.graphics.RectF(5*u,5*u,19*u,19*u),-60,300);
                    path.moveTo(19.5f*u,4.5f*u); path.lineTo(19.2f*u,9*u);
                    path.lineTo(14.8f*u,8.2f*u);
                    break;
                case "back":
                    path.moveTo(15*u,5*u); path.lineTo(8*u,12*u); path.lineTo(15*u,19*u);
                    break;
                case "forward":
                    path.moveTo(9*u,5*u); path.lineTo(16*u,12*u); path.lineTo(9*u,19*u);
                    break;
                case "search":
                    c.drawCircle(10.5f*u,10.5f*u,6*u,p);
                    path.moveTo(15*u,15*u); path.lineTo(20*u,20*u);
                    break;
                case "plus":
                    path.moveTo(12*u,5*u); path.lineTo(12*u,19*u);
                    path.moveTo(5*u,12*u); path.lineTo(19*u,12*u);
                    break;
                case "pin":
                    path.moveTo(12*u,20*u); path.lineTo(12*u,11*u);
                    path.moveTo(7*u,11*u); path.lineTo(17*u,11*u);
                    path.moveTo(9*u,11*u); path.lineTo(9.8f*u,4.5f*u);
                    path.lineTo(14.2f*u,4.5f*u); path.lineTo(15*u,11*u);
                    break;
                case "copy":
                    c.drawRoundRect(8*u,8*u,20*u,20*u,2*u,2*u,p);
                    path.moveTo(16*u,8*u); path.lineTo(16*u,6*u);
                    path.quadTo(16*u,4*u,14*u,4*u); path.lineTo(6*u,4*u);
                    path.quadTo(4*u,4*u,4*u,6*u); path.lineTo(4*u,14*u);
                    path.quadTo(4*u,16*u,6*u,16*u); path.lineTo(8*u,16*u);
                    break;
                case "export":
                    path.moveTo(12*u,15*u); path.lineTo(12*u,4*u);
                    path.moveTo(7*u,8.5f*u); path.lineTo(12*u,3.8f*u);
                    path.lineTo(17*u,8.5f*u);
                    path.moveTo(5*u,14*u); path.lineTo(5*u,19*u);
                    path.quadTo(5*u,20.5f*u,6.5f*u,20.5f*u);
                    path.lineTo(17.5f*u,20.5f*u);
                    path.quadTo(19*u,20.5f*u,19*u,19*u); path.lineTo(19*u,14*u);
                    break;
                case "import":
                    path.moveTo(12*u,4*u); path.lineTo(12*u,15*u);
                    path.moveTo(7*u,10.5f*u); path.lineTo(12*u,15.2f*u);
                    path.lineTo(17*u,10.5f*u);
                    path.moveTo(5*u,14*u); path.lineTo(5*u,19*u);
                    path.quadTo(5*u,20.5f*u,6.5f*u,20.5f*u);
                    path.lineTo(17.5f*u,20.5f*u);
                    path.quadTo(19*u,20.5f*u,19*u,19*u); path.lineTo(19*u,14*u);
                    break;
                case "trash":
                    path.moveTo(4.5f*u,6.5f*u); path.lineTo(19.5f*u,6.5f*u);
                    path.moveTo(9.5f*u,6.5f*u); path.lineTo(10*u,4*u);
                    path.lineTo(14*u,4*u); path.lineTo(14.5f*u,6.5f*u);
                    path.moveTo(6.5f*u,6.5f*u); path.lineTo(7.5f*u,20*u);
                    path.lineTo(16.5f*u,20*u); path.lineTo(17.5f*u,6.5f*u);
                    path.moveTo(10*u,10*u); path.lineTo(10.4f*u,16.5f*u);
                    path.moveTo(14*u,10*u); path.lineTo(13.6f*u,16.5f*u);
                    break;
                case "edit":
                    path.moveTo(15.5f*u,5.5f*u); path.lineTo(18.5f*u,8.5f*u);
                    path.lineTo(9*u,18*u); path.lineTo(5*u,19*u);
                    path.lineTo(6*u,15*u); path.close();
                    break;
                case "user":
                    c.drawCircle(12*u,8.5f*u,3.8f*u,p);
                    path.addArc(new android.graphics.RectF(5*u,14*u,19*u,26*u),180,180);
                    break;
                case "layers":
                    path.moveTo(12*u,4*u); path.lineTo(20*u,8.5f*u);
                    path.lineTo(12*u,13*u); path.lineTo(4*u,8.5f*u); path.close();
                    path.moveTo(4.5f*u,13*u); path.lineTo(12*u,17.2f*u);
                    path.lineTo(19.5f*u,13*u);
                    path.moveTo(4.5f*u,17*u); path.lineTo(12*u,21.2f*u);
                    path.lineTo(19.5f*u,17*u);
                    break;
                case "settings":
                    c.drawCircle(12*u,12*u,3.2f*u,p);
                    for (int i = 0; i < 8; i++) {
                        double a = i * Math.PI / 4;
                        path.moveTo((float)(12 + 6.2*Math.cos(a))*u,
                                (float)(12 + 6.2*Math.sin(a))*u);
                        path.lineTo((float)(12 + 8.6*Math.cos(a))*u,
                                (float)(12 + 8.6*Math.sin(a))*u);
                    }
                    break;
                case "check":
                    path.moveTo(5*u,12.5f*u); path.lineTo(10*u,17.5f*u);
                    path.lineTo(19*u,6.5f*u);
                    break;
                case "alert":
                    path.moveTo(12*u,4*u); path.lineTo(21*u,20*u);
                    path.lineTo(3*u,20*u); path.close();
                    path.moveTo(12*u,10*u); path.lineTo(12*u,15*u);
                    c.drawPath(path,p);
                    p.setStyle(android.graphics.Paint.Style.FILL);
                    c.drawCircle(12*u,17.6f*u,1.1f*u,p);
                    return;
                case "clock":
                    c.drawCircle(12*u,12*u,8.5f*u,p);
                    path.moveTo(12*u,7.5f*u); path.lineTo(12*u,12*u);
                    path.lineTo(15.5f*u,14*u);
                    break;
                case "globe":
                    c.drawCircle(12*u,12*u,8.5f*u,p);
                    path.moveTo(3.5f*u,12*u); path.lineTo(20.5f*u,12*u);
                    path.addOval(new android.graphics.RectF(8*u,3.5f*u,16*u,20.5f*u),
                            android.graphics.Path.Direction.CW);
                    break;
                case "switch":
                    path.moveTo(5*u,8*u); path.lineTo(16*u,8*u);
                    path.moveTo(13*u,4.8f*u); path.lineTo(16.2f*u,8*u);
                    path.lineTo(13*u,11.2f*u);
                    path.moveTo(19*u,16*u); path.lineTo(8*u,16*u);
                    path.moveTo(11*u,12.8f*u); path.lineTo(7.8f*u,16*u);
                    path.lineTo(11*u,19.2f*u);
                    break;
                case "sparkle":
                    path.moveTo(12*u,4*u);
                    path.quadTo(13.5f*u,10.5f*u,20*u,12*u);
                    path.quadTo(13.5f*u,13.5f*u,12*u,20*u);
                    path.quadTo(10.5f*u,13.5f*u,4*u,12*u);
                    path.quadTo(10.5f*u,10.5f*u,12*u,4*u);
                    break;
                case "dots":
                    p.setStyle(android.graphics.Paint.Style.FILL);
                    c.drawCircle(5.5f*u,12*u,1.7f*u,p);
                    c.drawCircle(12*u,12*u,1.7f*u,p);
                    c.drawCircle(18.5f*u,12*u,1.7f*u,p);
                    return;
                default:
                    c.drawCircle(12*u,12*u,7*u,p);
                    return;
            }
            c.drawPath(path, p);
        }
    }

    private FrameLayout iconBadge(String kind, int color) {
        FrameLayout f = new FrameLayout(this);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor((color & 0x00FFFFFF) | (night() ? 0x33000000 : 0x1F000000));
        f.setBackground(g);
        IconView iv = new IconView(kind, color, 20);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(20), dp(20));
        lp.gravity = Gravity.CENTER;
        f.addView(iv, lp);
        f.setLayoutParams(new LinearLayout.LayoutParams(dp(38), dp(38)));
        return f;
    }

    // Bottom-sheet menu (replaces grey AlertDialog text lists everywhere).
    private static class MenuItem {
        final String icon, title, subtitle, badge;
        final boolean danger;
        final Runnable action;
        MenuItem(String icon, String title, String subtitle, String badge,
                 boolean danger, Runnable action) {
            this.icon = icon; this.title = title; this.subtitle = subtitle;
            this.badge = badge; this.danger = danger; this.action = action;
        }
    }
    private static class MenuGroup {
        final String label;
        final List<MenuItem> items = new ArrayList<>();
        MenuGroup(String label) { this.label = label; }
        MenuGroup add(String icon, String title, String subtitle, Runnable a) {
            items.add(new MenuItem(icon, title, subtitle, null, false, a));
            return this;
        }
        MenuGroup addBadge(String icon, String title, String subtitle,
                           String badge, Runnable a) {
            items.add(new MenuItem(icon, title, subtitle, badge, false, a));
            return this;
        }
        MenuGroup addDanger(String icon, String title, String subtitle,
                            Runnable a) {
            items.add(new MenuItem(icon, title, subtitle, null, true, a));
            return this;
        }
    }

    private android.app.Dialog sheetDialog(View content) {
        android.app.Dialog d = new android.app.Dialog(this);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        d.setContentView(content);
        android.view.Window win = d.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                    Color.TRANSPARENT));
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            win.setGravity(Gravity.BOTTOM);
            win.setDimAmount(0.45f);
        }
        return d;
    }

    private LinearLayout sheetContainer() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(cCard());
        float r = dp(26);
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        layout.setBackground(bg);
        layout.setPadding(dp(18), dp(10), dp(18), dp(22));
        View handle = new View(this);
        handle.setBackground(rounded(night() ? 0xFF3A3F4D : 0xFFD8DAE3, 0, 999));
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(dp(42), dp(5));
        hLp.gravity = Gravity.CENTER_HORIZONTAL;
        hLp.setMargins(0, dp(2), 0, dp(14));
        handle.setLayoutParams(hLp);
        layout.addView(handle);
        return layout;
    }

    private void showMenuSheet(String title, String subtitle,
                               View headerExtra, List<MenuGroup> groups) {
        LinearLayout layout = sheetContainer();
        layout.addView(text(title, 19, cText(), true));
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView st = text(subtitle, 12, cMuted(), false);
            st.setPadding(0, dp(3), 0, 0);
            layout.addView(st);
        }
        if (headerExtra != null) {
            LinearLayout.LayoutParams heLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            heLp.setMargins(0, dp(12), 0, dp(2));
            headerExtra.setLayoutParams(heLp);
            layout.addView(headerExtra);
        }
        ScrollView scroll = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        final android.app.Dialog[] dlg = new android.app.Dialog[1];
        for (MenuGroup g : groups) {
            if (g.items.isEmpty()) continue;
            TextView gl = text(g.label, 11, cMuted(), true);
            gl.setLetterSpacing(0.12f);
            gl.setPadding(dp(4), dp(16), 0, dp(6));
            body.addView(gl);
            LinearLayout groupCard = new LinearLayout(this);
            groupCard.setOrientation(LinearLayout.VERTICAL);
            groupCard.setBackground(rounded(
                    night() ? 0xFF1B1E2A : 0xFFF7F7FB, cBorder(), 18));
            groupCard.setPadding(dp(6), dp(4), dp(6), dp(4));
            for (int i = 0; i < g.items.size(); i++) {
                final MenuItem item = g.items.get(i);
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(8), dp(9), dp(8), dp(9));
                row.setBackground(rippleBg(Color.TRANSPARENT, 0, 14));
                int col = item.danger ? 0xFFE5484D : cAccent();
                row.addView(iconBadge(item.icon, col));
                LinearLayout col2 = new LinearLayout(this);
                col2.setOrientation(LinearLayout.VERTICAL);
                col2.setPadding(dp(12), 0, dp(8), 0);
                col2.addView(text(item.title, 15,
                        item.danger ? 0xFFE5484D : cText(), false));
                if (item.subtitle != null && !item.subtitle.isEmpty()) {
                    col2.addView(text(item.subtitle, 11, cMuted(), false));
                }
                row.addView(col2, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                if (item.badge != null && !item.badge.isEmpty()) {
                    row.addView(chip(item.badge, cAccent(), true));
                }
                TextView chev = text("›", 18, cMuted(), false);
                row.addView(chev);
                row.setOnClickListener(v -> {
                    if (dlg[0] != null) dlg[0].dismiss();
                    if (item.action != null) item.action.run();
                });
                groupCard.addView(row);
                if (i < g.items.size() - 1) {
                    View div = new View(this);
                    div.setBackgroundColor(cBorder());
                    LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, 1);
                    dLp.setMargins(dp(58), 0, dp(8), 0);
                    div.setLayoutParams(dLp);
                    groupCard.addView(div);
                }
            }
            body.addView(groupCard);
        }
        scroll.addView(body);
        layout.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        dlg[0] = sheetDialog(layout);
        dlg[0].show();
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(cBg());
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });

        // ---------- browser page ----------
        LinearLayout browser = new LinearLayout(this);
        browser.setOrientation(LinearLayout.VERTICAL);
        browser.setBackgroundColor(cBg());

        LinearLayout topBar = new LinearLayout(this);
        topBarView = topBar;
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(14), dp(10), dp(10), dp(6));
        topAvatar = new TextView(this);
        topAvatar.setGravity(Gravity.CENTER);
        topAvatar.setTextColor(Color.WHITE);
        topAvatar.setTypeface(Typeface.DEFAULT_BOLD);
        topAvatar.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
        topAvatar.setOnClickListener(v -> showAccountDrawer());
        topBar.addView(topAvatar);
        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.setPadding(dp(10), 0, dp(6), 0);
        topTitle = text("", 17, cText(), true);
        topTitle.setSingleLine(true);
        topSubtitle = text("", 12, cMuted(), false);
        topSubtitle.setSingleLine(true);
        titleCol.addView(topTitle);
        titleCol.addView(topSubtitle);
        titleCol.setOnClickListener(v -> showAccountDrawer());
        topBar.addView(titleCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        broadcastBtn = btn("广播 ›", v -> broadcastNext());
        broadcastBtn.setVisibility(View.GONE);
        topBar.addView(broadcastBtn);
        approvalBtn = btn("待审批", v -> jumpToPendingApproval());
        approvalBtn.setTextColor(0xFFD64545);
        approvalBtn.setVisibility(View.GONE);
        topBar.addView(approvalBtn);
        Button addrToggle = btn("⌕", v -> {
            addressRow.setVisibility(addressRow.getVisibility() == View.VISIBLE
                    ? View.GONE : View.VISIBLE);
            if (addressRow.getVisibility() == View.VISIBLE) {
                addressBar.requestFocus();
                addressBar.selectAll();
            }
        });
        topBar.addView(addrToggle);
        topBar.addView(btn("⋯", v -> showMenu()));
        browser.addView(topBar);

        addressRow = new LinearLayout(this);
        addressRow.setOrientation(LinearLayout.HORIZONTAL);
        addressRow.setGravity(Gravity.CENTER_VERTICAL);
        addressRow.setPadding(dp(14), dp(2), dp(14), dp(8));
        addressRow.setVisibility(View.GONE);
        addressBar = new EditText(this);
        addressBar.setSingleLine(true);
        addressBar.setHint("输入网址或搜索");
        addressBar.setTextSize(14);
        addressBar.setTextColor(cText());
        addressBar.setHintTextColor(cMuted());
        addressBar.setBackground(rounded(cCard(), cBorder(), 999));
        addressBar.setPadding(dp(16), dp(10), dp(16), dp(10));
        addressBar.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI);
        addressBar.setOnEditorActionListener((v, actionId, event) -> {
            navigate(addressBar.getText().toString());
            addressRow.setVisibility(View.GONE);
            return true;
        });
        addressRow.addView(addressBar, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button goBtn = btn("前往", v -> {
            navigate(addressBar.getText().toString());
            addressRow.setVisibility(View.GONE);
        });
        LinearLayout.LayoutParams goLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        goLp.setMargins(dp(8), 0, 0, 0);
        goBtn.setLayoutParams(goLp);
        addressRow.addView(goBtn);
        browser.addView(addressRow);

        progress = new ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setVisibility(View.GONE);
        browser.addView(progress, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(3)));

        container = new FrameLayout(this);
        browser.addView(container, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout bottomBar = new LinearLayout(this);
        bottomBarView = bottomBar;
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setBackgroundColor(cCard());
        bottomBar.setPadding(dp(6), dp(2), dp(6), dp(2));
        bottomBar.addView(iconBtn("‹", "后退",
                v -> { if (webView != null && webView.canGoBack()) webView.goBack(); }));
        bottomBar.addView(iconBtn("›", "前进",
                v -> { if (webView != null && webView.canGoForward()) webView.goForward(); }));
        bottomBar.addView(iconBtn("⟳", "刷新",
                v -> { if (webView != null) webView.reload(); }));
        bottomBar.addView(iconBtn("◎", "账号", v -> showEnvManager()));
        bottomBar.addView(iconBtn("☰", "群聊", v -> showGroups()));
        bottomBar.addView(iconBtn("⋯", "更多", v -> showMenu()));
        browser.addView(bottomBar);
        root.addView(browser, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        // ---------- account home (overlay, shown first) ----------
        homePage = new LinearLayout(this);
        homePage.setOrientation(LinearLayout.VERTICAL);
        homePage.setBackgroundColor(cBg());
        LinearLayout homeHead = new LinearLayout(this);
        homeHead.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable headBg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF1B0B3B, 0xFF4A2FBF, 0xFF2563EB});
        float hr = dp(28);
        headBg.setCornerRadii(new float[]{0, 0, 0, 0, hr, hr, hr, hr});
        homeHead.setBackground(headBg);
        homeHead.setPadding(dp(22), dp(22), dp(22), dp(20));
        homeHead.setElevation(dp(4));
        LinearLayout brandRow = new LinearLayout(this);
        brandRow.setOrientation(LinearLayout.HORIZONTAL);
        brandRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView brand = text("千面", 30, Color.WHITE, true);
        brandRow.addView(brand);
        TextView persona = text("PERSONA", 13, 0xFFBFD4FF, true);
        persona.setLetterSpacing(0.28f);
        persona.setPadding(dp(12), dp(8), 0, 0);
        brandRow.addView(persona);
        homeHead.addView(brandRow);
        TextView slogan = text("千人千面 · 每个账号一张独立的脸", 12, 0xFFD8DEFF, false);
        slogan.setPadding(0, dp(4), 0, 0);
        homeHead.addView(slogan);
        homeSubtitle = text("", 13, Color.WHITE, true);
        homeSubtitle.setPadding(0, dp(14), 0, 0);
        homeHead.addView(homeSubtitle);
        homePage.addView(homeHead);

        homeSearch = new EditText(this);
        homeSearch.setHint("搜索账号 / 平台 / 备注");
        homeSearch.setSingleLine(true);
        homeSearch.setTextSize(14);
        homeSearch.setTextColor(cText());
        homeSearch.setHintTextColor(cMuted());
        homeSearch.setBackground(rounded(cCard(), cBorder(), 999));
        homeSearch.setPadding(dp(18), dp(12), dp(18), dp(12));
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        searchLp.setMargins(dp(16), dp(10), dp(16), dp(4));
        homeSearch.setLayoutParams(searchLp);
        homeSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence a, int b, int c, int d) {}
            @Override public void onTextChanged(CharSequence a, int b, int c, int d) {}
            @Override public void afterTextChanged(Editable a) { refreshHome(); }
        });
        homePage.addView(homeSearch);

        homeChips = new LinearLayout(this);
        homeChips.setOrientation(LinearLayout.HORIZONTAL);
        homeChips.setPadding(dp(16), dp(8), dp(16), dp(2));
        homePage.addView(homeChips);

        ScrollView homeScroll = new ScrollView(this);
        homeCards = new LinearLayout(this);
        homeCards.setOrientation(LinearLayout.VERTICAL);
        homeCards.setPadding(0, dp(4), 0, dp(96));
        homeScroll.addView(homeCards);
        homePage.addView(homeScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(homePage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        Button fab = new Button(this);
        fab.setText("＋ 新建账号");
        fab.setAllCaps(false);
        fab.setTextColor(Color.WHITE);
        fab.setTextSize(15);
        fab.setTypeface(Typeface.DEFAULT_BOLD);
        fab.setBackground(brandGradient(999));
        fab.setElevation(dp(6));
        fab.setPadding(dp(22), dp(14), dp(22), dp(14));
        fab.setOnClickListener(v -> promptNewEnv());
        FrameLayout.LayoutParams fabLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        fabLp.gravity = Gravity.BOTTOM | Gravity.END;
        fabLp.setMargins(0, 0, dp(20), dp(24));
        fab.setLayoutParams(fabLp);
        // FAB only belongs to the home page: toggle with it via tag on root
        fab.setTag("homeFab");
        root.addView(fab);
        homeFab = fab;

        buildFloatBall(root);
        applyImmersive();
        statusBar = new TextView(this); // kept for detail drawer text reuse
        envButton = new Button(this);  // legacy field, not shown
        setContentView(root);
        refreshHome();
    }

    private Button homeFab;
    private LinearLayout topBarView;
    private LinearLayout bottomBarView;
    private FrameLayout floatBall;
    private TextView floatBadge;
    private final android.os.Handler idleHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable idleFade = () -> {
        if (floatBall != null && floatBall.getVisibility() == View.VISIBLE) {
            floatBall.animate().alpha(0.35f).scaleX(0.82f).scaleY(0.82f)
                    .setDuration(300).start();
        }
    };

    /** Floating ball: the only resident control in immersive mode. */
    private void buildFloatBall(FrameLayout root) {
        floatBall = new FrameLayout(this);
        TextView ball = new TextView(this);
        ball.setText("◍");
        ball.setTextColor(Color.WHITE);
        ball.setTextSize(20);
        ball.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{0xE62B1055, 0xE66C5CE7, 0xE62563EB});
        g.setShape(GradientDrawable.OVAL);
        g.setStroke(Math.max(1, dp(1)), 0x88FFFFFF);
        ball.setBackground(g);
        ball.setElevation(dp(6));
        floatBall.addView(ball, new FrameLayout.LayoutParams(dp(48), dp(48)));
        floatBadge = new TextView(this);
        floatBadge.setText("!");
        floatBadge.setTextColor(Color.WHITE);
        floatBadge.setTextSize(10);
        floatBadge.setTypeface(Typeface.DEFAULT_BOLD);
        floatBadge.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0xFFD64545);
        floatBadge.setBackground(bg);
        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(dp(18), dp(18));
        badgeLp.gravity = Gravity.TOP | Gravity.END;
        floatBadge.setLayoutParams(badgeLp);
        floatBadge.setVisibility(View.GONE);
        floatBall.addView(floatBadge);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(52), dp(52));
        floatBall.setLayoutParams(lp);
        root.addView(floatBall);
        // position: saved, else right edge middle (away from page inputs)
        root.post(() -> {
            int w = root.getWidth(), h = root.getHeight();
            float x = store.ballX >= 0 ? store.ballX : w - dp(60);
            float y = store.ballY >= 0 ? store.ballY : h / 2f - dp(26);
            floatBall.setX(Math.max(0, Math.min(x, w - dp(52))));
            floatBall.setY(Math.max(0, Math.min(y, h - dp(52))));
        });
        final float[] down = new float[4];
        final boolean[] moved = {false};
        floatBall.setOnTouchListener((v, ev) -> {
            wakeBall();
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    down[0] = ev.getRawX(); down[1] = ev.getRawY();
                    down[2] = v.getX(); down[3] = v.getY();
                    moved[0] = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = ev.getRawX() - down[0];
                    float dy = ev.getRawY() - down[1];
                    if (Math.abs(dx) + Math.abs(dy) > dp(8)) moved[0] = true;
                    View parent = (View) v.getParent();
                    v.setX(Math.max(0, Math.min(down[2] + dx,
                            parent.getWidth() - v.getWidth())));
                    v.setY(Math.max(0, Math.min(down[3] + dy,
                            parent.getHeight() - v.getHeight())));
                    return true;
                }
                case MotionEvent.ACTION_UP: {
                    if (!moved[0]) {
                        showToolPanel();
                    } else {
                        View parent = (View) v.getParent();
                        float snapX = v.getX() + v.getWidth() / 2f
                                < parent.getWidth() / 2f
                                ? dp(4) : parent.getWidth() - v.getWidth() - dp(4);
                        v.animate().x(snapX).setDuration(160).start();
                        store.ballX = (int) snapX;
                        store.ballY = (int) v.getY();
                        store.save();
                    }
                    scheduleIdleFade();
                    return true;
                }
                default:
                    return false;
            }
        });
        scheduleIdleFade();
    }

    private void wakeBall() {
        idleHandler.removeCallbacks(idleFade);
        if (floatBall != null) {
            floatBall.animate().alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(150).start();
        }
    }

    private void scheduleIdleFade() {
        idleHandler.removeCallbacks(idleFade);
        idleHandler.postDelayed(idleFade, 3000);
    }

    /** Immersive = webpage fullscreen + floating ball; else toolbars. */
    private void applyImmersive() {
        boolean imm = store != null && store.immersive;
        if (topBarView != null) {
            topBarView.setVisibility(imm ? View.GONE : View.VISIBLE);
        }
        if (bottomBarView != null) {
            bottomBarView.setVisibility(imm ? View.GONE : View.VISIBLE);
        }
        if (addressRow != null && imm) addressRow.setVisibility(View.GONE);
        if (floatBall != null) {
            floatBall.setVisibility(imm && !homeVisible
                    ? View.VISIBLE : View.GONE);
            if (imm) { wakeBall(); scheduleIdleFade(); }
        }
    }

    /** Tool panel opened from the floating ball: bottom sheet + icon grid. */
    private void showToolPanel() {
        LinearLayout layout = sheetContainer();
        // account header card (brand gradient)
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setBackground(brandGradient(20));
        head.setPadding(dp(16), dp(14), dp(16), dp(14));
        head.setElevation(dp(3));
        LinearLayout headRow = new LinearLayout(this);
        headRow.setOrientation(LinearLayout.HORIZONTAL);
        headRow.setGravity(Gravity.CENTER_VERTICAL);
        if (current != null) headRow.addView(avatarView(current, 46));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(12), 0, 0, 0);
        col.addView(text(current == null ? "" : current.name, 17,
                Color.WHITE, true));
        col.addView(text(current == null ? "" : current.platformTag + " · "
                + current.timezone + " · " + proxyLabel(current),
                12, 0xFFD8DEFF, false));
        headRow.addView(col, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (current != null && current.approvalPendingAt > 0) {
            headRow.addView(chip("待审批", 0xFFE5484D, true));
        }
        head.addView(headRow);
        if (current != null) {
            LinearLayout q = quotaBarView(current, true);
            // recolour quota texts for gradient bg
            for (int i = 0; i < q.getChildCount(); i++) {
                View v = q.getChildAt(i);
                if (v instanceof LinearLayout) {
                    LinearLayout r = (LinearLayout) v;
                    for (int j = 0; j < r.getChildCount(); j++) {
                        if (r.getChildAt(j) instanceof TextView) {
                            ((TextView) r.getChildAt(j))
                                    .setTextColor(Color.WHITE);
                        }
                    }
                } else if (v instanceof TextView) {
                    ((TextView) v).setTextColor(0xFFD8DEFF);
                }
            }
            LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            qLp.setMargins(0, dp(12), 0, 0);
            q.setLayoutParams(qLp);
            head.addView(q);
        }
        layout.addView(head);

        EditText addr = textField("输入网址或搜索",
                webView == null || webView.getUrl() == null
                        ? "" : webView.getUrl());
        addr.setBackground(rounded(night() ? 0xFF1B1E2A : 0xFFF7F7FB,
                cBorder(), 999));
        LinearLayout.LayoutParams addrLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        addrLp.setMargins(0, dp(14), 0, dp(6));
        addr.setLayoutParams(addrLp);
        layout.addView(addr);

        final android.app.Dialog[] dlg = new android.app.Dialog[1];
        addr.setOnEditorActionListener((v, a, ev) -> {
            navigate(addr.getText().toString());
            if (dlg[0] != null) dlg[0].dismiss();
            return true;
        });

        // alerts first (broadcast / approval), as tinted cards
        int pending = 0;
        for (Env e : store.envs) if (e.approvalPendingAt > 0) pending++;
        if (pending > 0) {
            final int fp = pending;
            layout.addView(alertCard("alert", 0xFFE5484D,
                    "待审批 " + fp + " 个", "跳过去由你手动点允许", () -> {
                        if (dlg[0] != null) dlg[0].dismiss();
                        jumpToPendingApproval();
                    }));
        }
        if (broadcastQueue != null && broadcastIdx < broadcastQueue.size()) {
            layout.addView(alertCard("chat", cAccent(),
                    "广播进行中", "填充下一个账号（手动发送）", () -> {
                        if (dlg[0] != null) dlg[0].dismiss();
                        broadcastNext();
                    }));
        }

        layout.addView(gridLabel("浏览"));
        LinearLayout grid1 = new LinearLayout(this);
        grid1.setOrientation(LinearLayout.HORIZONTAL);
        grid1.addView(iconTile("back", "后退", () -> {
            if (webView != null && webView.canGoBack()) webView.goBack();
            if (dlg[0] != null) dlg[0].dismiss();
        }));
        grid1.addView(iconTile("forward", "前进", () -> {
            if (webView != null && webView.canGoForward()) webView.goForward();
            if (dlg[0] != null) dlg[0].dismiss();
        }));
        grid1.addView(iconTile("refresh", "刷新", () -> {
            if (webView != null) webView.reload();
            if (dlg[0] != null) dlg[0].dismiss();
        }));
        grid1.addView(iconTile("home", "账号首页", () -> {
            if (dlg[0] != null) dlg[0].dismiss();
            if (current != null) {
                openAccountHome(current);
            }
        }));
        layout.addView(grid1);

        layout.addView(gridLabel("账号与工具"));
        LinearLayout grid2 = new LinearLayout(this);
        grid2.setOrientation(LinearLayout.HORIZONTAL);
        grid2.addView(iconTile("layers", "账号", () -> {
            if (dlg[0] != null) dlg[0].dismiss();
            showEnvManager();
        }));
        grid2.addView(iconTile("switch", "切账号", () -> {
            if (dlg[0] != null) dlg[0].dismiss();
            showAccountDrawer();
        }));
        grid2.addView(iconTile("chat", "群聊", () -> {
            if (dlg[0] != null) dlg[0].dismiss();
            showGroups();
        }));
        grid2.addView(iconTile("gauge", "额度看板", () -> {
            if (dlg[0] != null) dlg[0].dismiss();
            showQuotaBoard();
        }));
        layout.addView(grid2);
        LinearLayout grid3 = new LinearLayout(this);
        grid3.setOrientation(LinearLayout.HORIZONTAL);
        grid3.addView(iconTile("shield", "指纹自查", () -> {
            loadUrl(SelfCheck.URL);
            if (dlg[0] != null) dlg[0].dismiss();
        }));
        grid3.addView(iconTile("bookmark", "书签", () -> {
            if (dlg[0] != null) dlg[0].dismiss();
            showBookmarks();
        }));
        grid3.addView(iconTile("sparkle", "刷新额度", () -> {
            if (dlg[0] != null) dlg[0].dismiss();
            if (current != null) manualQuotaRefresh(current);
        }));
        grid3.addView(iconTile("dots", "更多菜单", () -> {
            if (dlg[0] != null) dlg[0].dismiss();
            showMenu();
        }));
        layout.addView(grid3);
        LinearLayout grid4 = new LinearLayout(this);
        grid4.setOrientation(LinearLayout.HORIZONTAL);
        grid4.addView(iconTile("gauge", "额度诊断", () -> {
            if (dlg[0] != null) dlg[0].dismiss();
            showQuotaDiag();
        }));
        layout.addView(grid4);

        dlg[0] = sheetDialog(layout);
        dlg[0].show();
    }

    private TextView gridLabel(String t) {
        TextView v = text(t, 11, cMuted(), true);
        v.setLetterSpacing(0.12f);
        v.setPadding(dp(4), dp(14), 0, dp(6));
        return v;
    }

    private LinearLayout iconTile(String icon, String label, Runnable action) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER);
        tile.setPadding(dp(4), dp(12), dp(4), dp(10));
        tile.setBackground(rippleBg(night() ? 0xFF1B1E2A : 0xFFF7F7FB,
                cBorder(), 18));
        tile.addView(iconBadge(icon, cAccent()));
        TextView lt = text(label, 12, cText(), false);
        lt.setPadding(0, dp(7), 0, 0);
        tile.addView(lt);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        lp.setMargins(dp(4), dp(4), dp(4), dp(4));
        tile.setLayoutParams(lp);
        tile.setOnClickListener(v -> action.run());
        return tile;
    }

    private LinearLayout alertCard(String icon, int color, String title,
                                   String subtitle, Runnable action) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        card.setBackground(rippleBg(
                (color & 0x00FFFFFF) | (night() ? 0x2E000000 : 0x14000000),
                (color & 0x00FFFFFF) | 0x55000000, 16));
        card.addView(iconBadge(icon, color));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(12), 0, 0, 0);
        col.addView(text(title, 15, color, true));
        col.addView(text(subtitle, 11, cMuted(), false));
        card.addView(col, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        card.addView(text("›", 18, cMuted(), false));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(10), 0, 0);
        card.setLayoutParams(lp);
        card.setOnClickListener(v -> action.run());
        return card;
    }

    private void showHome(boolean show) {
        homeVisible = show;
        if (homePage != null) {
            homePage.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) {
                homePage.setAlpha(0f);
                homePage.animate().alpha(1f).setDuration(180).start();
                refreshHome();
            }
        }
        if (homeFab != null) {
            homeFab.setVisibility(show ? View.VISIBLE : View.GONE);
        }
        applyImmersive();
    }

    /** Account home cards (叠号式). */
    private void refreshHome() {
        if (homeCards == null || store == null) return;
        int low = 0;
        for (Env e : store.envs) if (AccountLogic.quotaLow(e)) low++;
        homeSubtitle.setText(store.envs.size() + " 个账号 · 在线 "
                + poolViews.size() + "/" + pool.capacity()
                + (low > 0 ? " · " + low + " 个额度将耗尽" : "")
                + (multiProfile ? "" : " · 多Profile不支持"));
        // platform chips
        homeChips.removeAllViews();
        Map<String, Integer> counts = AccountLogic.platformCounts(store.envs);
        for (Map.Entry<String, Integer> en : counts.entrySet()) {
            String key = en.getKey();
            TextView c = chip(key + " " + en.getValue(),
                    platformColor(key), key.equals(accountPlatformFilter));
            c.setOnClickListener(v -> {
                accountPlatformFilter = key;
                refreshHome();
            });
            homeChips.addView(c);
        }
        TextView sortChip = chip(accountSortMode == AccountLogic.SORT_RECENT
                ? "排序·最近" : "排序·名称", cMuted(), false);
        sortChip.setOnClickListener(v -> {
            accountSortMode = accountSortMode == AccountLogic.SORT_RECENT
                    ? AccountLogic.SORT_NAME : AccountLogic.SORT_RECENT;
            refreshHome();
        });
        homeChips.addView(sortChip);
        homeCards.removeAllViews();
        List<Env> shown = AccountLogic.filterAndSort(store.envs,
                homeSearch == null ? "" : homeSearch.getText().toString(),
                accountPlatformFilter, accountSortMode);
        if (shown.isEmpty()) {
            TextView empty = text("还没有账号\n点右下角「＋ 新建账号」，"
                    + "选平台、绑节点，一号一环境一 IP。", 14, cMuted(), false);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(32), dp(64), dp(32), dp(32));
            homeCards.addView(empty);
            return;
        }
        for (Env e : shown) homeCards.addView(accountCard(e));
    }

    private View accountCard(Env e) {
        LinearLayout card = cardLayout();
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(avatarView(e, 48));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(12), 0, 0, 0);
        LinearLayout nameRow = new LinearLayout(this);
        nameRow.setOrientation(LinearLayout.HORIZONTAL);
        nameRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = text(e.name, 17, cText(), true);
        name.setSingleLine(true);
        nameRow.addView(name);
        if (e.pinned) nameRow.addView(chip("置顶", cAccent(), false));
        col.addView(nameRow);
        LinearLayout tagRow = new LinearLayout(this);
        tagRow.setOrientation(LinearLayout.HORIZONTAL);
        tagRow.setPadding(0, dp(4), 0, 0);
        if (e.platformTag != null && !e.platformTag.isEmpty()) {
            tagRow.addView(chip(e.platformTag,
                    platformColor(e.platformTag), true));
        }
        boolean online = poolViews.containsKey(e.uuid);
        tagRow.addView(chip(e == current ? "当前" : online ? "在线" : "离线",
                online ? 0xFF2E9E5B : cMuted(), false));
        if (e.approvalPendingAt > 0) {
            tagRow.addView(chip("待审批", 0xFFD64545, true));
        }
        col.addView(tagRow);
        row.addView(col, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        card.addView(row);

        LinearLayout qBox = quotaBarView(e, true);
        LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        qLp.setMargins(0, dp(12), 0, 0);
        qBox.setLayoutParams(qLp);
        card.addView(qBox);
        TextView meta = text("◷ " + e.timezone + "   文 " + e.language
                + "   ⤴ " + proxyLabel(e)
                + (e.note != null && !e.note.isEmpty() ? "   " + e.note : ""),
                11, cMuted(), false);
        meta.setPadding(0, dp(8), 0, 0);
        card.addView(meta);
        card.setOnClickListener(v -> {
            showHome(false);
            if (e != current) openAccount(e);
            updateChrome();
        });
        card.setOnLongClickListener(v -> {
            showEnvOptions(e);
            return true;
        });
        return card;
    }

    /** Bottom-sheet style account switcher from the browser top bar. */
    private void showAccountDrawer() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(cBg());
        layout.setPadding(0, dp(8), 0, dp(16));
        TextView head = text("切换账号", 18, cText(), true);
        head.setPadding(dp(20), dp(8), dp(20), dp(4));
        layout.addView(head);
        ScrollView scroll = new ScrollView(this);
        LinearLayout cards = new LinearLayout(this);
        cards.setOrientation(LinearLayout.VERTICAL);
        for (Env e : AccountLogic.filterAndSort(store.envs, "", "全部",
                accountSortMode)) {
            cards.addView(accountCard(e));
        }
        scroll.addView(cards);
        layout.addView(scroll);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setView(layout)
                .setPositiveButton("账号首页", (d, w) -> showHome(true))
                .setNegativeButton("关闭", null)
                .create();
        // card clicks inside the drawer should also close it
        for (int i = 0; i < cards.getChildCount(); i++) {
            View card = cards.getChildAt(i);
            View.OnClickListener orig = null;
            card.setOnClickListener(v -> dialog.dismiss());
        }
        dialog.show();
        // rewire: dismiss then open (accountCard already handles open via
        // its own listener, replaced above, so do it explicitly here)
        final List<Env> ordered = AccountLogic.filterAndSort(
                store.envs, "", "全部", accountSortMode);
        for (int i = 0; i < cards.getChildCount() && i < ordered.size(); i++) {
            final Env e = ordered.get(i);
            cards.getChildAt(i).setOnClickListener(v -> {
                dialog.dismiss();
                showHome(false);
                if (e != current) openAccount(e);
                updateChrome();
            });
        }
    }

    private void updateChrome() {
        if (current == null) return;
        if (topTitle != null) {
            topTitle.setText(current.name);
            String platform = current.platformTag == null
                    || current.platformTag.isEmpty()
                    ? "" : current.platformTag + " · ";
            topSubtitle.setText(platform + (poolViews.containsKey(current.uuid)
                    ? "在线" : "离线") + " · " + current.timezone
                    + " · " + proxyLabel(current));
            String nm = current.name == null || current.name.trim().isEmpty()
                    ? "?" : current.name.trim();
            topAvatar.setText(nm.substring(0, 1).toUpperCase());
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(platformColor(current.platformTag));
            topAvatar.setBackground(g);
        }
        if (statusBar != null) {
            statusBar.setText(current.summary());
        }
        if (homeVisible) refreshHome();
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }

    // ------------------------------------------------------------ browsing core
    private void navigate(String input) {
        String s = input == null ? "" : input.trim();
        if (s.isEmpty()) return;
        if (!s.contains("://")) {
            if (s.contains(".") && !s.contains(" ")) s = "https://" + s;
            else s = "https://www.google.com/search?q=" + Uri.encode(s);
        }
        loadUrl(s);
    }

    private void loadUrl(String url) {
        if (webView != null) webView.loadUrl(url);
    }

    private void persistCurrentUrl() {
        if (webView != null && current != null) {
            String u = webView.getUrl();
            if (u != null && !u.startsWith("https://fpbrowser.local")
                    && !u.startsWith("about:") && !u.startsWith("data:")) {
                current.lastUrl = u;
            }
        }
    }

    private void switchToEnv(Env env, String urlToLoad) {
        switchToEnv(env, urlToLoad, null, false);
    }

    /**
     * Bring an account to the foreground. Pooled accounts keep their page
     * (no reload unless forceLoad / urlToLoad given for a fresh view).
     * The global ProxyController rule is switched to this account's egress
     * BEFORE it resumes/loads; different-egress background accounts are
     * paused first, so no account's traffic uses another's proxy.
     */
    private void switchToEnv(Env env, String urlToLoad, Runnable onReady,
                             boolean forceLoad) {
        persistCurrentUrl();
        current = env;
        env.lastActiveAt = System.currentTimeMillis();
        store.currentUuid = env.uuid;
        store.save();
        final int gen = ++switchGeneration;

        for (String evicted : pool.touch(env.uuid)) {
            Env ev = store.byUuid(evicted);
            if (ev != null && ev != env) destroyEnvView(ev);
        }
        WebView view = poolViews.get(env.uuid);
        final boolean fresh = view == null;
        if (fresh) {
            view = createWebView(env);
            poolViews.put(env.uuid, view);
            container.addView(view, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
        }
        webView = view;
        // Show foreground; pause different-egress backgrounds.
        for (Map.Entry<String, WebView> en : poolViews.entrySet()) {
            WebView wv = en.getValue();
            if (wv == view) {
                wv.setVisibility(View.VISIBLE);
            } else {
                wv.setVisibility(View.GONE);
                Env other = store.byUuid(en.getKey());
                if (other == null || !AccountLogic.canRunInBackground(other, env)) {
                    wv.stopLoading();
                    wv.onPause();
                }
            }
        }
        updateChrome();
        if (view.getUrl() != null) addressBar.setText(view.getUrl());
        else if (urlToLoad != null) addressBar.setText(urlToLoad);

        String fallback = AccountLogic.sanitizeLastUrl(env);
        final String target = (urlToLoad == null || urlToLoad.isEmpty())
                ? (fallback.isEmpty() ? SelfCheck.URL : fallback) : urlToLoad;
        final boolean needLoad = fresh || forceLoad
                || !Boolean.TRUE.equals(pageFinished.get(env.uuid));
        if (onReady != null) pendingReady.put(env.uuid, onReady);

        String key = AccountLogic.proxyKey(env);
        if (key.equals(appliedProxyKey)) {
            // Same egress already applied globally: resume + maybe load.
            resumePoolViews();
            if (needLoad) view.loadUrl(target);
            else runPendingReady(env.uuid);
            quotaHandler.postDelayed(() -> {
                processQuotaQueue();
                if (!needLoad) maybeAutoQuota(env, false);
            }, 600);
            return;
        }
        // Egress changes: keep target paused until its proxy is in place.
        view.onPause();
        stopProxies();
        appliedProxyKey = null;
        new Thread(() -> {
            String error = null;
            String proxyRule = null;
            try {
                proxyRule = prepareProxy(env);
            } catch (Exception e) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final String fError = error;
            final String fRule = proxyRule;
            runOnUiThread(() -> {
                if (gen != switchGeneration || current != env) return;
                if (fError != null) {
                    showProxyError(env, fError);
                    return;
                }
                applyProxyRule(fRule, () -> {
                    if (gen != switchGeneration || current != env) return;
                    appliedProxyKey = key;
                    resumePoolViews();
                    WebView v = poolViews.get(env.uuid);
                    if (v == null) return;
                    if (needLoad) v.loadUrl(target);
                    else runPendingReady(env.uuid);
                    quotaHandler.postDelayed(() -> {
                        processQuotaQueue();
                        if (!needLoad) maybeAutoQuota(env, false);
                    }, 600);
                });
            });
        }, "proxy-setup").start();
    }

    private void runPendingReady(String uuid) {
        Runnable r = pendingReady.remove(uuid);
        if (r != null) r.run();
    }

    /** Open an account: pooled = instant switch, offline = load home/last. */
    private void openAccount(Env env) {
        showHome(false);
        if (poolViews.containsKey(env.uuid)) {
            switchToEnv(env, null);
        } else {
            String url = AccountLogic.sanitizeLastUrl(env);
            if (url.isEmpty()) url = SelfCheck.URL;
            switchToEnv(env, url);
        }
    }

    /**
     * Open the account's platform home (configured home or platform
     * preset) — never the self-check page. Custom accounts with no home
     * configured get guided to edit instead of a wrong page.
     */
    private void openAccountHome(Env env) {
        String home = AccountLogic.effectiveHomeUrl(env);
        if (home.isEmpty()) {
            toast("「" + env.name + "」还没设置账号首页，请在编辑里填平台或首页网址");
            showEditEnv(env);
            return;
        }
        showHome(false);
        switchToEnv(env, home, null, true);
    }

    private WebView createWebView(Env env) {
        WebView wv = new WebView(this);
        if (multiProfile) {
            try {
                ProfileStore.getInstance().getOrCreateProfile(env.profileName());
                WebViewCompat.setProfile(wv, env.profileName());
            } catch (Exception e) {
                toast("设置环境 Profile 失败：" + e.getMessage());
            }
        }
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setUserAgentString(env.userAgent);
        s.setMediaPlaybackRequiresUserGesture(true);
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        // Storage is tight on the target device: default cache, but disk
        // cache is cleared when a pooled view is destroyed (see destroyEnvView).
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setGeolocationEnabled(false);
        s.setSaveFormData(false);
        s.setSavePassword(false);
        if (Build.VERSION.SDK_INT >= 26) s.setSafeBrowsingEnabled(true);

        CookieManager cm = cookieManagerFor(env);
        if (cm != null) {
            cm.setAcceptCookie(true);
            cm.setAcceptThirdPartyCookies(wv, true);
        }

        if (docStartScript) {
            try {
                WebViewCompat.addDocumentStartJavaScript(wv,
                        FingerprintScript.build(env)
                                + ";" + AccountLogic.museApiSniffScript(),
                        Collections.singleton("*"));
            } catch (Exception ignored) {
            }
        }

        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                String url = req.getUrl().toString();
                if (url.startsWith("http://") || url.startsWith("https://")) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                } catch (Exception e) {
                    toast("无法打开链接：" + url);
                }
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                if (SelfCheck.URL.equals(req.getUrl().toString())) {
                    String html = SelfCheck.html(env, multiProfile,
                            SingBoxManager.FLAVOR + " · " + SingBoxManager.version(),
                            realWebViewChromeVersion());
                    return new WebResourceResponse("text/html", "utf-8",
                            new ByteArrayInputStream(html.getBytes(StandardCharsets.UTF_8)));
                }
                return null;
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                pageFinished.put(env.uuid, false);
                if (view == webView) addressBar.setText(url);
                recordDomain(env, url);
                if (!docStartScript) {
                    // Fallback only: runs after page scripts may have started.
                    view.evaluateJavascript(FingerprintScript.build(env), null);
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageFinished.put(env.uuid, true);
                if (view == webView) addressBar.setText(url);
                recordDomain(env, url);
                if (!AccountLogic.isSelfCheckUrl(url)) {
                    env.lastUrl = url;
                    store.save();
                }
                CookieManager cm2 = cookieManagerFor(env);
                if (cm2 != null) cm2.flush();
                runPendingReady(env.uuid);
                if (env.uuid.equals(pendingQuotaUuid)) {
                    pendingQuotaUuid = null;
                    extractQuotaNow(env);
                }
                // 登录后/刷新后自动获取额度（节流+出口一致才跑）
                if (AccountLogic.isMuseUrl(url)) {
                    // 老账号无平台标签：见到 muse.ai 就认作 Muse 账号，
                    // 否则自动抓取永远不会触发（真机 bug 根因之一）。
                    if (env.platformTag == null
                            || env.platformTag.trim().isEmpty()) {
                        AccountLogic.applyPlatformPreset(env, "Muse");
                        store.save();
                        if (homeVisible) refreshHome();
                    }
                    probeForegroundUsage(env, view);
                    final boolean firstOrFailed = env.quotaUpdatedAt == 0
                            || env.quotaFetchFailedAt > env.quotaUpdatedAt;
                    quotaHandler.postDelayed(() -> maybeAutoQuota(env,
                            firstOrFailed, "页面加载完成"), 2500);
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest req,
                                        android.webkit.WebResourceError error) {
                if (req.isForMainFrame() && view == webView) {
                    toast("加载失败：" + error.getDescription()
                            + "（检查代理/IP 是否可用）");
                }
            }

            @Override
            public void onReceivedSslError(WebView view, android.webkit.SslErrorHandler handler,
                                           android.net.http.SslError error) {
                handler.cancel();
                toast("SSL 证书错误，已拦截：" + error.getUrl());
            }
        });

        wv.setWebChromeClient(new WebChromeClient() {
            @Override public void onProgressChanged(WebView view, int newProgress) {
                if (view != webView) return;
                progress.setProgress(newProgress);
                progress.setVisibility(newProgress >= 100 ? View.GONE : View.VISIBLE);
            }
            @Override public void onGeolocationPermissionsShowPrompt(
                    String origin, GeolocationPermissions.Callback callback) {
                callback.invoke(origin, false, false);
            }
            @Override public void onPermissionRequest(PermissionRequest request) {
                request.deny();
            }
            @Override public boolean onShowFileChooser(WebView view,
                    ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileChooserCallback != null) fileChooserCallback.onReceiveValue(null);
                fileChooserCallback = callback;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                try {
                    startActivityForResult(intent, REQ_FILE_CHOOSER);
                    return true;
                } catch (Exception e) {
                    fileChooserCallback = null;
                    return false;
                }
            }
        });

        wv.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) -> {
            toast("下载链接已复制（v0.1 不内置下载，避免占用存储）");
            copyToClipboard(url);
        });
        return wv;
    }

    /** Destroy one account's pooled WebView (eviction / clear / delete). */
    private void destroyEnvView(Env env) {
        WebView wv = poolViews.remove(env.uuid);
        pool.remove(env.uuid);
        pageFinished.remove(env.uuid);
        pendingReady.remove(env.uuid);
        if (wv == null) return;
        try {
            wv.stopLoading();
            wv.clearCache(true);
            container.removeView(wv);
            wv.removeAllViews();
            wv.destroy();
        } catch (Exception ignored) {
        }
        if (webView == wv) webView = null;
    }

    private void destroyAllWebViews() {
        for (Env e : new ArrayList<>(store.envs)) destroyEnvView(e);
        // Any orphan views not in store (shouldn't happen) still get freed.
        for (WebView wv : new ArrayList<>(poolViews.values())) {
            try { container.removeView(wv); wv.destroy(); } catch (Exception ignored) {}
        }
        poolViews.clear();
        webView = null;
    }

    private CookieManager cookieManagerFor(Env env) {
        try {
            if (multiProfile) {
                Profile p = ProfileStore.getInstance().getOrCreateProfile(env.profileName());
                return p.getCookieManager();
            }
            return CookieManager.getInstance();
        } catch (Exception e) {
            return null;
        }
    }

    private void recordDomain(Env env, String url) {
        try {
            Uri uri = Uri.parse(url);
            String host = uri.getHost();
            if (host == null || host.equals("fpbrowser.local")) return;
            if (env.visitedDomains.add(host)) {
                while (env.visitedDomains.size() > 200) {
                    env.visitedDomains.remove(env.visitedDomains.iterator().next());
                }
                store.save();
            }
        } catch (Exception ignored) {
        }
    }

    private void showProxyError(Env env, String error) {
        String html = "<html><head><meta charset='utf-8'>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1'></head>"
                + "<body style='font-family:sans-serif;margin:20px;line-height:1.6'>"
                + "<h3>代理启动失败，已停止加载</h3><p>" + escapeHtml(error) + "</p>"
                + "<p>为防止真实 IP 泄露，本页<b>没有</b>改用直连打开。"
                + "请检查环境「" + escapeHtml(env.name) + "」的代理/节点配置后重试。</p>"
                + "</body></html>";
        if (webView != null) webView.loadDataWithBaseURL(null, html, "text/html", "utf-8", null);
        toast("代理失败：" + error);
    }

    private static String escapeHtml(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    // ------------------------------------------------------------ proxy wiring
    /**
     * Prepare the proxy for env (blocking; call off UI thread).
     * Returns ProxyController rule like "socks5://127.0.0.1:port", or null = direct.
     */
    private String prepareProxy(Env env) throws Exception {
        switch (env.proxyType) {
            case "none":
                return null;
            case "http":
            case "https":
            case "socks5": {
                if (env.proxyHost.isEmpty() || env.proxyPort <= 0) {
                    throw new IllegalStateException("代理地址/端口未填写");
                }
                localProxy = new LocalProxy(env.proxyType, env.proxyHost, env.proxyPort,
                        env.proxyUser, env.proxyPass);
                int port = localProxy.start();
                return "http://127.0.0.1:" + port;
            }
            case "node":
            case "singbox-json": {
                if (!SingBoxManager.isAvailable()) {
                    throw new IllegalStateException(
                            "当前是 lite 版，不含 sing-box 内核，无法使用 VLESS/VMess 等节点。"
                                    + "请安装 full 版（同包名可覆盖安装，环境数据保留），"
                                    + "或把本环境改成 HTTP/HTTPS/SOCKS5 代理。");
                }
                JSONObject outbound = NodeParser.outboundForEnv(env);
                int port = pickFreePort();
                String config = NodeParser.buildConfig(outbound, port);
                SingBoxManager.checkConfig(config);
                int actual = singBox.start(this, config);
                return "socks5://127.0.0.1:" + actual;
            }
            default:
                throw new IllegalStateException("未知代理类型：" + env.proxyType);
        }
    }

    private int pickFreePort() throws Exception {
        try (java.net.ServerSocket s = new java.net.ServerSocket(
                0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            return s.getLocalPort();
        }
    }

    private void applyProxyRule(String rule, Runnable then) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            if (rule != null) toast("警告：本机 WebView 不支持 ProxyController，代理可能不生效");
            then.run();
            return;
        }
        if (rule == null) {
            ProxyController.getInstance().clearProxyOverride(
                    Executors.newSingleThreadExecutor(), () -> runOnUiThread(then));
        } else {
            ProxyConfig config = new ProxyConfig.Builder()
                    .addProxyRule(rule)
                    .addBypassRule("localhost")
                    .addBypassRule("127.0.0.1")
                    .build();
            ProxyController.getInstance().setProxyOverride(config,
                    Executors.newSingleThreadExecutor(), () -> runOnUiThread(then));
        }
    }

    private void stopProxies() {
        if (localProxy != null) { localProxy.stop(); localProxy = null; }
        singBox.stop();
    }

    // ------------------------------------------------------------ account list
    private int accountSortMode = AccountLogic.SORT_RECENT;
    private String accountPlatformFilter = "全部";

    private String domainOf(String url) {
        try {
            String host = Uri.parse(url == null ? "" : url).getHost();
            return host == null ? "" : host;
        } catch (Exception e) {
            return "";
        }
    }

    private String accountCardText(Env e) {
        boolean online = poolViews.containsKey(e.uuid);
        StringBuilder sb = new StringBuilder();
        sb.append(e == current ? "● " : online ? "◉ " : "○ ");
        if (e.pinned) sb.append("📌");
        sb.append(e.name);
        if (e.platformTag != null && !e.platformTag.isEmpty()) {
            sb.append("  [").append(e.platformTag).append(']');
        }
        sb.append(online ? "  在线" : "  离线");
        if (e.approvalPendingAt > 0) {
            sb.append("  🔴待审批 ").append(new java.text.SimpleDateFormat(
                    "HH:mm", java.util.Locale.ROOT)
                    .format(new java.util.Date(e.approvalPendingAt)));
        }
        if (e.note != null && !e.note.isEmpty()) sb.append("\n").append(e.note);
        sb.append("\n").append(e.timezone).append(" · ").append(e.language)
                .append(" · ").append(proxyLabel(e));
        String domain = domainOf(e.lastUrl);
        if (!domain.isEmpty()) sb.append(" · ").append(domain);
        sb.append("\n").append(AccountLogic.quotaSummary(e));
        if (e.lastActiveAt > 0) {
            sb.append(" · 最近活跃 ").append(new java.text.SimpleDateFormat(
                    "MM-dd HH:mm", java.util.Locale.ROOT)
                    .format(new java.util.Date(e.lastActiveAt)));
        }
        return sb.toString();
    }

    private String proxyLabel(Env e) {
        if ("none".equals(e.proxyType)) return "直连";
        if ("node".equals(e.proxyType)) return "节点";
        if ("singbox-json".equals(e.proxyType)) return "sing-box JSON";
        return e.proxyType.toUpperCase() + " " + e.proxyHost + ":" + e.proxyPort;
    }

    /** 叠号式账号首页（卡片列表）。 */
    private void showEnvManager() {
        showHome(true);
    }

    private void showEnvOptions(Env e) {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setBackground(softGradient(18));
        header.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout hRow = new LinearLayout(this);
        hRow.setOrientation(LinearLayout.HORIZONTAL);
        hRow.setGravity(Gravity.CENTER_VERTICAL);
        hRow.addView(avatarView(e, 44));
        LinearLayout hCol = new LinearLayout(this);
        hCol.setOrientation(LinearLayout.VERTICAL);
        hCol.setPadding(dp(12), 0, 0, 0);
        hCol.addView(text(e.name, 16, cText(), true));
        hCol.addView(text((e.platformTag == null || e.platformTag.isEmpty()
                ? "自定义平台" : e.platformTag) + " · " + e.timezone
                + " · " + proxyLabel(e), 11, cMuted(), false));
        hRow.addView(hCol);
        header.addView(hRow);
        LinearLayout q = quotaBarView(e, true);
        LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        qLp.setMargins(0, dp(10), 0, 0);
        q.setLayoutParams(qLp);
        header.addView(q);

        List<MenuGroup> groups = new ArrayList<>();
        groups.add(new MenuGroup("账号操作")
                .add("home", "打开账号首页",
                        AccountLogic.effectiveHomeUrl(e).isEmpty()
                                ? "尚未设置首页" : AccountLogic.effectiveHomeUrl(e),
                        () -> openAccountHome(e))
                .add("edit", "编辑账号", "平台 / 时区 / 语言 / 机型 / 代理 / 额度",
                        () -> showEditEnv(e))
                .add("gauge", "额度录入 / 抓取",
                        AccountLogic.isMuseAccount(e)
                                ? "Muse 登录后自动获取，也可手动校准"
                                : "手动录入或配置提取规则",
                        () -> showQuotaEdit(e))
                .addBadge("pin", e.pinned ? "取消置顶" : "置顶",
                        "置顶账号排在列表最前",
                        e.pinned ? "已置顶" : null, () -> {
                            e.pinned = !e.pinned;
                            e.touch();
                            store.save();
                            showEnvManager();
                        })
                .add("copy", "克隆为新账号", "新指纹种子，登录态不复制", () -> {
                    Env copy = e.copyAsNew(e.name + " 副本");
                    store.envs.add(copy);
                    store.save();
                    toast("已克隆（新指纹种子，登录态不复制）");
                    showEnvManager();
                })
                .add("export", "导出此账号", "加密同步文件，可导入电脑版",
                        () -> showExportOptions(Collections.singletonList(e))));
        groups.add(new MenuGroup("危险操作")
                .addDanger("trash", "清除此账号数据", "删除 Cookie 等登录态，相当于退出登录",
                        () -> confirmClearEnvData(e))
                .addDanger("alert", "删除账号", "账号与全部登录数据一并删除，不可恢复",
                        () -> confirmDeleteEnv(e)));
        showMenuSheet(e.name, null, header, groups);
    }

    private void promptNewEnv() {
        EditText nameInput = new EditText(this);
        nameInput.setHint("账号名称");
        nameInput.setText("账号 " + (store.envs.size() + 1));
        Spinner platformSpinner = new Spinner(this);
        String[] platforms = {"Muse", "Gemini", "ChatGPT", "自定义（编辑里填）"};
        platformSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, platforms));
        EditText linkInput = new EditText(this);
        linkInput.setHint("可选：粘贴节点/代理链接（vless://、socks5:// 等）");
        TextView tip = new TextView(this);
        tip.setText("默认 Muse 预设，首页自动填好。Gemini/ChatGPT 登录风控较严："
                + "一号一环境一 IP，不要频繁切换出口。");
        tip.setTextSize(12);
        LinearLayout layout = vertical(label("平台"), platformSpinner,
                label("名称"), nameInput, label("代理/节点（可选）"), linkInput, tip);
        new AlertDialog.Builder(this)
                .setTitle("新建账号（随机生成一套一致的设备指纹）")
                .setView(layout)
                .setPositiveButton("创建并打开", (d, w) -> {
                    Env e = Env.createRandom(nameInput.getText().toString().trim().isEmpty()
                            ? "未命名账号" : nameInput.getText().toString().trim());
                    alignToRealWebView(e);
                    int pos = platformSpinner.getSelectedItemPosition();
                    if (pos < 3) {
                        AccountLogic.applyPlatformPreset(e, platforms[pos]);
                    } else {
                        e.platformTag = "";
                        e.homeUrl = "";
                    }
                    String link = linkInput.getText().toString().trim();
                    if (!link.isEmpty()) applyLinkToEnv(e, link);
                    store.envs.add(e);
                    store.save();
                    showHome(false);
                    switchToEnv(e, AccountLogic.effectiveHomeUrl(e).isEmpty()
                                    ? SelfCheck.URL : AccountLogic.effectiveHomeUrl(e));
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** Classify a pasted link into env proxy fields. Returns description. */
    private String applyLinkToEnv(Env e, String link) {
        String s = link.trim();
        if (s.startsWith("{")) {
            e.proxyType = "singbox-json";
            e.proxyLink = s;
            return "已识别为 sing-box JSON";
        }
        if (NodeParser.isNodeLink(s)) {
            e.proxyType = "node";
            e.proxyLink = s;
            return "已识别为节点链接（full 版可用）";
        }
        String lower = s.toLowerCase();
        if (lower.startsWith("socks://") || lower.startsWith("socks5://")
                || lower.startsWith("http://") || lower.startsWith("https://")) {
            try {
                JSONObject o = NodeParser.parseLink(s);
                e.proxyType = lower.startsWith("socks") ? "socks5"
                        : (lower.startsWith("https") ? "https" : "http");
                e.proxyHost = o.optString("server");
                e.proxyPort = o.optInt("server_port");
                e.proxyUser = o.optString("username");
                e.proxyPass = o.optString("password");
                e.proxyLink = s;
                return "已识别为 " + e.proxyType.toUpperCase() + " 代理";
            } catch (Exception ex) {
                return "链接解析失败：" + ex.getMessage();
            }
        }
        String[] parts = s.split(":");
        if (parts.length == 2 || parts.length == 4) {
            try {
                e.proxyType = "socks5";
                e.proxyHost = parts[0];
                e.proxyPort = Integer.parseInt(parts[1]);
                if (parts.length == 4) { e.proxyUser = parts[2]; e.proxyPass = parts[3]; }
                return "已按 SOCKS5 解析 host:port 格式（可在编辑里改类型）";
            } catch (NumberFormatException ignored) {
            }
        }
        e.proxyType = "node";
        e.proxyLink = s;
        return "未能识别，已按节点链接保存，保存前请点「测试解析」";
    }

    private void showEditEnv(Env e) {
        EditText nameInput = textField("名称", e.name);
        EditText noteInput = textField("备注（可选）", e.note);

        // ---------- 账号（平台/首页/置顶/额度） ----------
        Spinner platformSpinner = new Spinner(this);
        String[] platformLabels = {"平台预设：Muse", "平台预设：Gemini",
                "平台预设：ChatGPT", "自定义平台（下方手填）"};
        platformSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, platformLabels));
        int presetIdx = 3;
        for (int i = 0; i < AccountLogic.PLATFORM_PRESETS.length; i++) {
            if (AccountLogic.PLATFORM_PRESETS[i][0].equalsIgnoreCase(e.platformTag)) {
                presetIdx = i;
            }
        }
        platformSpinner.setSelection(presetIdx);
        EditText platformInput = textField("平台标签（如 Muse）", e.platformTag);
        EditText homeInput = textField("账号首页 URL", e.homeUrl);
        CheckBox pinnedBox = new CheckBox(this);
        pinnedBox.setText("置顶（账号列表排前面）");
        pinnedBox.setChecked(e.pinned);
        EditText quotaRemInput = decimalField("额度剩余（空=未录入）",
                e.quotaRemaining < 0 ? "" : trimNum(e.quotaRemaining));
        EditText quotaUsedInput = decimalField("额度已用（空=未录入）",
                e.quotaUsed < 0 ? "" : trimNum(e.quotaUsed));
        EditText quotaTotalInput = decimalField("额度总额（空=未录入）",
                e.quotaTotal < 0 ? "" : trimNum(e.quotaTotal));
        EditText quotaUnitInput = textField("额度单位（% / tokens / 次）", e.quotaUnit);
        EditText quotaResetInput = textField("重置时间（yyyy-MM-dd HH:mm，可空）",
                e.quotaResetAt > 0 ? new java.text.SimpleDateFormat(
                        "yyyy-MM-dd HH:mm", java.util.Locale.ROOT)
                        .format(new java.util.Date(e.quotaResetAt)) : "");
        EditText quotaNoteInput = textField("额度备注", e.quotaNote);
        EditText quotaUrlInput = textField("额度页 URL（抓取用，需先登录核对）", e.quotaUrl);
        EditText quotaSelectorInput = textField("提取选择器 CSS（可空）", e.quotaSelector);
        EditText quotaRegexInput = textField("提取正则（组1=数字，可空）", e.quotaRegex);
        EditText quotaThresholdInput = decimalField("低额度提醒阈值（空=不提醒）",
                e.quotaThreshold < 0 ? "" : trimNum(e.quotaThreshold));
        TextView quotaHint = new TextView(this);
        quotaHint.setTextSize(12);
        quotaHint.setText(AccountLogic.quotaPageHint(e.platformTag));
        platformSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            private boolean first = true;
            @Override public void onItemSelected(AdapterView<?> parent, View v,
                                                 int pos, long id) {
                if (first) { first = false; return; }
                if (pos < 3) {
                    platformInput.setText(AccountLogic.PLATFORM_PRESETS[pos][0]);
                    homeInput.setText(AccountLogic.PLATFORM_PRESETS[pos][1]);
                    // 额度页预置：手填过的不覆盖，空的/旧预置的跟随平台
                    String curQuota = quotaUrlInput.getText().toString().trim();
                    if (curQuota.isEmpty()
                            || AccountLogic.isPresetQuotaUrl(curQuota)) {
                        quotaUrlInput.setText(
                                AccountLogic.PLATFORM_PRESETS[pos][3]);
                    }
                    quotaHint.setText(AccountLogic.quotaPageHint(
                            AccountLogic.PLATFORM_PRESETS[pos][0]));
                }
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        // ---------- 环境信息（地区/时区/语言/机型/高级） ----------
        Spinner regionSpinner = new Spinner(this);
        String[] regionLabels = new String[Env.REGION_PRESETS.length + 1];
        regionLabels[0] = "地区预设（选择后时区+语言成套套用）";
        for (int i = 0; i < Env.REGION_PRESETS.length; i++) {
            regionLabels[i + 1] = Env.REGION_PRESETS[i][1] + " · "
                    + Env.REGION_PRESETS[i][2] + " · " + Env.REGION_PRESETS[i][4];
        }
        regionSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, regionLabels));

        Spinner tzSpinner = new Spinner(this);
        String[] tzLabels = new String[Env.COMMON_TIMEZONES.length + 1];
        tzLabels[0] = "常用时区（选择后填入下方）";
        System.arraycopy(Env.COMMON_TIMEZONES, 0, tzLabels, 1,
                Env.COMMON_TIMEZONES.length);
        tzSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, tzLabels));
        EditText tzInput = textField("时区（IANA 名，如 Asia/Tokyo）", e.timezone);

        Spinner langSpinner = new Spinner(this);
        String[] langLabels = new String[Env.COMMON_LANGUAGES.length + 1];
        langLabels[0] = "常用语言（选择后填入下方）";
        System.arraycopy(Env.COMMON_LANGUAGES, 0, langLabels, 1,
                Env.COMMON_LANGUAGES.length);
        langSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, langLabels));
        EditText langInput = textField("语言（如 ja-JP）", e.language);
        EditText langsInput = textField("语言列表 languages（逗号分隔）", e.languages);

        TextView warnView = new TextView(this);
        warnView.setTextSize(12);
        warnView.setTextColor(0xFFB26A00);
        Runnable refreshWarning = () -> {
            String w = Env.consistencyWarning(
                    langInput.getText().toString(), tzInput.getText().toString());
            warnView.setText(w == null ? "" : w);
            warnView.setVisibility(w == null ? View.GONE : View.VISIBLE);
        };

        Spinner deviceSpinner = new Spinner(this);
        String[] deviceLabels = new String[Env.deviceTemplateLabels().length + 1];
        deviceLabels[0] = "机型模板（选择后屏幕/DPR/CPU/内存/WebGL 成套套用）";
        System.arraycopy(Env.deviceTemplateLabels(), 0, deviceLabels, 1,
                deviceLabels.length - 1);
        deviceSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, deviceLabels));

        EditText brandInput = textField("品牌 brand", e.brand);
        EditText modelInput = textField("机型 model", e.model);
        EditText androidVerInput = textField("安卓版本（如 14）", e.androidVersion);
        EditText chromeVerInput = textField("Chrome 版本", e.chromeVersion);
        EditText uaInput = new EditText(this);
        uaInput.setHint("User-Agent（留空按机型自动生成）");
        uaInput.setText(e.userAgent);
        uaInput.setMinLines(2);
        uaInput.setMaxLines(4);
        final String originalUa = e.userAgent;
        EditText screenWInput = numberField("屏幕宽（CSS px）", String.valueOf(e.screenWidth));
        EditText screenHInput = numberField("屏幕高（CSS px）", String.valueOf(e.screenHeight));
        EditText dprInput = decimalField("DPR（设备像素比）", trimNum(e.dpr));
        EditText coresInput = numberField("CPU 核数", String.valueOf(e.hardwareConcurrency));
        EditText memInput = decimalField("内存 deviceMemory（GB）", trimNum(e.deviceMemory));
        EditText webglVendorInput = textField("WebGL vendor", e.webglVendor);
        EditText webglRendererInput = textField("WebGL renderer", e.webglRenderer);
        EditText seedInput = textField("指纹种子 seed（整数，改了等于换噪声指纹）",
                String.valueOf(e.seed));
        seedInput.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_FLAG_SIGNED);
        Button reseedBtn = btn("重新随机种子", v ->
                seedInput.setText(String.valueOf(new Random().nextLong())));
        final String realChrome = realWebViewChromeVersion();
        TextView chromeWarnView = new TextView(this);
        chromeWarnView.setTextSize(12);
        chromeWarnView.setTextColor(0xFFB26A00);
        Runnable refreshChromeWarn = () -> {
            int envMajor = Env.chromeMajorOf(chromeVerInput.getText().toString());
            int realMajor = Env.chromeMajorOf(realChrome);
            boolean mismatch = realMajor > 0 && envMajor > 0 && envMajor != realMajor;
            chromeWarnView.setText(mismatch
                    ? "注意：真机 WebView 是 Chrome " + realChrome
                      + "，环境是 Chrome " + chromeVerInput.getText().toString().trim()
                      + "。Sec-CH-UA 请求头带的是真机版本、改不了，版本矛盾会被"
                      + " BrowserScan 等检测标红，建议点下面一键对齐（机型/安卓版本不变）。"
                    : "");
            chromeWarnView.setVisibility(mismatch ? View.VISIBLE : View.GONE);
        };
        chromeVerInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { refreshChromeWarn.run(); }
        });
        refreshChromeWarn.run();
        Button alignChromeBtn = btn(
                "一键对齐真机 WebView Chrome 版本"
                        + (realChrome == null ? "（未能检测到真机版本）" : "（" + realChrome + "）"),
                v -> {
                    if (realChrome == null) { toast("未能检测到真机 WebView 版本"); return; }
                    chromeVerInput.setText(realChrome);
                    Env probe = new Env();
                    probe.model = modelInput.getText().toString().trim().isEmpty()
                            ? e.model : modelInput.getText().toString().trim();
                    probe.androidVersion = androidVerInput.getText().toString().trim();
                    probe.chromeVersion = realChrome;
                    uaInput.setText(probe.buildUserAgent());
                    refreshChromeWarn.run();
                    toast("已对齐为 Chrome " + realChrome + "，保存后生效");
                });

        // Preset pickers write into the text fields; fields stay editable.
        regionSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (pos == 0) return;
                String[] r = Env.REGION_PRESETS[pos - 1];
                langInput.setText(r[2]);
                langsInput.setText(r[3]);
                tzInput.setText(r[4]);
                refreshWarning.run();
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        tzSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (pos > 0) tzInput.setText(Env.COMMON_TIMEZONES[pos - 1]);
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        langSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (pos > 0) langInput.setText(Env.COMMON_LANGUAGES[pos - 1]);
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        deviceSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (pos == 0) return;
                Env probe = new Env();
                probe.androidVersion = androidVerInput.getText().toString().trim();
                probe.chromeVersion = chromeVerInput.getText().toString().trim();
                probe.applyDeviceTemplate(pos - 1);
                brandInput.setText(probe.brand);
                modelInput.setText(probe.model);
                screenWInput.setText(String.valueOf(probe.screenWidth));
                screenHInput.setText(String.valueOf(probe.screenHeight));
                dprInput.setText(trimNum(probe.dpr));
                coresInput.setText(String.valueOf(probe.hardwareConcurrency));
                memInput.setText(trimNum(probe.deviceMemory));
                webglVendorInput.setText(probe.webglVendor);
                webglRendererInput.setText(probe.webglRenderer);
                uaInput.setText(probe.userAgent);
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        // Language edits auto-regenerate the languages list.
        final boolean[] langWatcherReady = {false};
        langInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                if (langWatcherReady[0]) {
                    langsInput.setText(Env.languagesFor(s.toString().trim()));
                }
                refreshWarning.run();
            }
        });
        tzInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { refreshWarning.run(); }
        });
        langWatcherReady[0] = true;
        refreshWarning.run();

        // ---------- 代理 ----------
        Spinner typeSpinner = new Spinner(this);
        String[] types = {"直连", "HTTP 代理", "HTTPS 代理", "SOCKS5 代理",
                "节点链接（VLESS/VMess/Trojan/SS/Hy2/TUIC/AnyTLS）", "sing-box JSON（高级）"};
        String[] typeValues = {"none", "http", "https", "socks5", "node", "singbox-json"};
        typeSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, types));
        for (int i = 0; i < typeValues.length; i++) {
            if (typeValues[i].equals(e.proxyType)) typeSpinner.setSelection(i);
        }
        EditText hostInput = textField("代理服务器 host（HTTP/HTTPS/SOCKS5 用）", e.proxyHost);
        EditText portInput = textField("端口", e.proxyPort > 0 ? String.valueOf(e.proxyPort) : "");
        portInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditText userInput = textField("账号（可空）", e.proxyUser);
        EditText passInput = textField("密码（可空）", e.proxyPass);
        passInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        EditText linkInput = new EditText(this);
        linkInput.setHint("粘贴分享链接或 sing-box outbound JSON");
        linkInput.setText(e.proxyLink);
        linkInput.setMinLines(2);
        linkInput.setMaxLines(5);

        LinearLayout layout = vertical(
                label("名称"), nameInput, label("备注"), noteInput,
                label("—— 账号 ——"),
                label("平台预设"), platformSpinner,
                label("平台标签"), platformInput,
                label("账号首页 URL"), homeInput, pinnedBox,
                label("—— 额度 ——"),
                label("剩余"), quotaRemInput,
                label("已用"), quotaUsedInput,
                label("总额"), quotaTotalInput,
                label("单位"), quotaUnitInput,
                label("重置时间"), quotaResetInput,
                label("备注"), quotaNoteInput,
                label("—— 自动提取规则 ——"),
                quotaHint,
                label("额度页 URL"), quotaUrlInput,
                label("提取选择器 CSS"), quotaSelectorInput,
                label("提取正则"), quotaRegexInput,
                label("低额度提醒阈值"), quotaThresholdInput,
                label("—— 环境信息 ——"),
                label("地区预设"), regionSpinner,
                label("时区"), tzSpinner, tzInput,
                label("语言"), langSpinner, langInput, langsInput,
                warnView,
                label("机型模板（当前：" + e.brand + " " + e.model + "）"), deviceSpinner,
                label("—— 高级（手动改） ——"),
                label("品牌"), brandInput,
                label("机型"), modelInput,
                label("安卓版本"), androidVerInput,
                label("Chrome 版本"), chromeVerInput,
                chromeWarnView, alignChromeBtn,
                label("User-Agent"), uaInput,
                label("屏幕宽"), screenWInput,
                label("屏幕高"), screenHInput,
                label("DPR"), dprInput,
                label("CPU 核数"), coresInput,
                label("内存 GB"), memInput,
                label("WebGL vendor"), webglVendorInput,
                label("WebGL renderer"), webglRendererInput,
                label("指纹种子"), seedInput, reseedBtn,
                label("—— 代理 ——"),
                label("代理类型"), typeSpinner,
                label("代理主机"), hostInput,
                label("代理端口"), portInput,
                label("代理账号"), userInput,
                label("代理密码"), passInput,
                label("节点链接 / JSON"), linkInput);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(layout);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("编辑环境 · " + e.name + "\n" + e.summary())
                .setView(scroll)
                .setPositiveButton("保存", null)
                .setNeutralButton("识别链接并测试解析", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.setOnShowListener(d -> {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                String link = linkInput.getText().toString().trim();
                if (link.isEmpty()) { toast("请先粘贴链接"); return; }
                Env probe = new Env();
                String desc = applyLinkToEnv(probe, link);
                for (int i = 0; i < typeValues.length; i++) {
                    if (typeValues[i].equals(probe.proxyType)) typeSpinner.setSelection(i);
                }
                if (!probe.proxyHost.isEmpty()) hostInput.setText(probe.proxyHost);
                if (probe.proxyPort > 0) portInput.setText(String.valueOf(probe.proxyPort));
                userInput.setText(probe.proxyUser);
                passInput.setText(probe.proxyPass);
                testParse(probe, desc);
            });
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                // Validate identity fields first; abort without saving on error.
                String tz = tzInput.getText().toString().trim();
                if (!Env.isValidTimezone(tz)) {
                    toast("时区不合法，请输入 IANA 时区名，如 Asia/Tokyo");
                    return;
                }
                String lang = langInput.getText().toString().trim();
                if (!Env.isValidLanguage(lang)) {
                    toast("语言格式不对，如 ja-JP / en-US / zh-CN");
                    return;
                }
                int screenW, screenH, cores;
                double dpr, mem;
                long seed;
                try {
                    screenW = Integer.parseInt(screenWInput.getText().toString().trim());
                    screenH = Integer.parseInt(screenHInput.getText().toString().trim());
                    cores = Integer.parseInt(coresInput.getText().toString().trim());
                    dpr = Double.parseDouble(dprInput.getText().toString().trim());
                    mem = Double.parseDouble(memInput.getText().toString().trim());
                    seed = Long.parseLong(seedInput.getText().toString().trim());
                } catch (NumberFormatException ex) {
                    toast("高级项有非数字内容，请检查屏幕/DPR/CPU/内存/种子");
                    return;
                }
                if (screenW < 100 || screenW > 4000 || screenH < 100 || screenH > 4000
                        || cores < 1 || cores > 32 || dpr < 0.5 || dpr > 5
                        || mem < 0.25 || mem > 64) {
                    toast("高级项数值超出合理范围（屏幕100-4000、DPR 0.5-5、CPU 1-32、内存0.25-64）");
                    return;
                }
                double qRem, qUsed, qTotal, qThreshold;
                long qReset;
                try {
                    qRem = parseQuotaField(quotaRemInput);
                    qUsed = parseQuotaField(quotaUsedInput);
                    qTotal = parseQuotaField(quotaTotalInput);
                    qThreshold = parseQuotaField(quotaThresholdInput);
                    qReset = parseResetTime(quotaResetInput.getText().toString().trim());
                } catch (Exception ex) {
                    toast("额度字段格式不对：" + ex.getMessage());
                    return;
                }
                e.name = nameInput.getText().toString().trim().isEmpty()
                        ? e.name : nameInput.getText().toString().trim();
                e.note = noteInput.getText().toString().trim();
                e.platformTag = platformInput.getText().toString().trim();
                e.homeUrl = homeInput.getText().toString().trim();
                e.pinned = pinnedBox.isChecked();
                if (qRem != e.quotaRemaining || qUsed != e.quotaUsed
                        || qTotal != e.quotaTotal) {
                    e.quotaUpdatedAt = System.currentTimeMillis();
                }
                e.quotaRemaining = qRem;
                e.quotaUsed = qUsed;
                e.quotaTotal = qTotal;
                e.quotaUnit = quotaUnitInput.getText().toString().trim();
                e.quotaResetAt = qReset;
                e.quotaNote = quotaNoteInput.getText().toString().trim();
                e.quotaUrl = quotaUrlInput.getText().toString().trim();
                e.quotaSelector = quotaSelectorInput.getText().toString().trim();
                e.quotaRegex = quotaRegexInput.getText().toString().trim();
                e.quotaThreshold = qThreshold;
                // identity
                e.timezone = tz;
                e.language = lang;
                String langs = langsInput.getText().toString().trim();
                e.languages = langs.isEmpty() ? Env.languagesFor(lang) : langs;
                e.brand = brandInput.getText().toString().trim();
                e.model = modelInput.getText().toString().trim().isEmpty()
                        ? e.model : modelInput.getText().toString().trim();
                e.androidVersion = androidVerInput.getText().toString().trim();
                e.chromeVersion = chromeVerInput.getText().toString().trim();
                String ua = uaInput.getText().toString().trim();
                // UA untouched but model/version changed -> rebuild to stay consistent.
                e.userAgent = (ua.isEmpty() || ua.equals(originalUa))
                        ? e.buildUserAgent() : ua;
                e.screenWidth = screenW;
                e.screenHeight = screenH;
                e.dpr = dpr;
                e.hardwareConcurrency = cores;
                e.deviceMemory = mem;
                e.webglVendor = webglVendorInput.getText().toString().trim();
                e.webglRenderer = webglRendererInput.getText().toString().trim();
                e.seed = seed;
                // proxy
                e.proxyType = typeValues[typeSpinner.getSelectedItemPosition()];
                e.proxyHost = hostInput.getText().toString().trim();
                try {
                    e.proxyPort = Integer.parseInt(portInput.getText().toString().trim());
                } catch (NumberFormatException ex) {
                    e.proxyPort = 0;
                }
                e.proxyUser = userInput.getText().toString().trim();
                e.proxyPass = passInput.getText().toString();
                e.proxyLink = linkInput.getText().toString().trim();
                e.touch();
                store.save();
                dialog.dismiss();
                String w = Env.consistencyWarning(e.language, e.timezone);
                toast(w == null ? "已保存" : "已保存（注意语言/时区地区不一致）");
                destroyEnvView(e);
                if (e == current) {
                    appliedProxyKey = null;
                    String restore = AccountLogic.sanitizeLastUrl(e);
                    switchToEnv(e, restore.isEmpty() ? SelfCheck.URL : restore,
                            null, true);
                } else updateChrome();
            });
        });
        dialog.show();
    }

    private EditText numberField(String hint, String value) {
        EditText e = textField(hint, value);
        e.setInputType(InputType.TYPE_CLASS_NUMBER);
        return e;
    }

    private EditText decimalField(String hint, String value) {
        EditText e = textField(hint, value);
        e.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        return e;
    }

    private static String trimNum(double v) {
        if (v == Math.floor(v)) return String.valueOf((long) v);
        return String.valueOf(v);
    }

    private static double parseQuotaField(EditText input) {
        String t = input.getText().toString().trim();
        if (t.isEmpty()) return -1;
        double v = Double.parseDouble(t);
        if (v < 0) throw new IllegalArgumentException("额度不能为负数");
        return v;
    }

    private static long parseResetTime(String t) throws Exception {
        if (t == null || t.isEmpty()) return 0;
        String[] patterns = {"yyyy-MM-dd HH:mm", "yyyy-MM-dd"};
        for (String pat : patterns) {
            try {
                java.text.SimpleDateFormat f = new java.text.SimpleDateFormat(
                        pat, java.util.Locale.ROOT);
                f.setLenient(false);
                return f.parse(t).getTime();
            } catch (Exception ignored) {
            }
        }
        throw new IllegalArgumentException("重置时间格式应为 yyyy-MM-dd HH:mm");
    }

    private void testParse(Env probe, String desc) {
        new Thread(() -> {
            String result;
            try {
                if ("node".equals(probe.proxyType) || "singbox-json".equals(probe.proxyType)) {
                    JSONObject outbound = NodeParser.outboundForEnv(probe);
                    String config = NodeParser.buildConfig(outbound, 2080);
                    SingBoxManager.checkConfig(config);
                    result = desc + "\n解析成功：type=" + outbound.optString("type")
                            + " server=" + outbound.optString("server")
                            + ":" + outbound.optInt("server_port")
                            + (SingBoxManager.isAvailable()
                                ? "\nsing-box 配置校验通过（libbox check）"
                                : "\nlite 版仅做结构校验，节点运行需 full 版");
                } else {
                    result = desc + "\n" + probe.proxyType.toUpperCase() + " "
                            + probe.proxyHost + ":" + probe.proxyPort
                            + (probe.proxyUser.isEmpty() ? "（无认证）" : "（带认证）");
                }
            } catch (Exception ex) {
                result = desc + "\n解析失败：" + ex.getMessage();
            }
            final String r = result;
            runOnUiThread(() -> new AlertDialog.Builder(this)
                    .setTitle("解析结果").setMessage(r)
                    .setPositiveButton("好", null).show());
        }).start();
    }

    private void confirmClearEnvData(Env e) {
        new AlertDialog.Builder(this)
                .setTitle("清除环境数据")
                .setMessage("将删除环境「" + e.name + "」的全部 Cookie / LocalStorage / IndexedDB，"
                        + "相当于退出所有登录。环境配置、指纹和书签保留。确定？")
                .setPositiveButton("清除", (d, w) -> {
                    boolean wasCurrent = (e == current);
                    destroyEnvView(e);
                    deleteProfile(e);
                    e.visitedDomains.clear();
                    e.lastUrl = "";
                    e.touch();
                    store.save();
                    toast("已清除「" + e.name + "」的数据");
                    if (wasCurrent) switchToEnv(e, SelfCheck.URL);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmDeleteEnv(Env e) {
        new AlertDialog.Builder(this)
                .setTitle("删除环境")
                .setMessage("删除「" + e.name + "」及其全部登录数据？此操作不可恢复。")
                .setPositiveButton("删除", (d, w) -> {
                    boolean wasCurrent = (e == current);
                    destroyEnvView(e);
                    deleteProfile(e);
                    store.envs.remove(e);
                    for (GroupChat g : store.groups) g.memberUuids.remove(e.uuid);
                    if (store.envs.isEmpty()) {
                        Env fresh = Env.createRandom("环境 1");
                        alignToRealWebView(fresh);
                        store.envs.add(fresh);
                    }
                    store.save();
                    toast("已删除");
                    if (wasCurrent) {
                        Env next = store.envs.get(0);
                        switchToEnv(next, AccountLogic.sanitizeLastUrl(next).isEmpty()
                                ? SelfCheck.URL : AccountLogic.sanitizeLastUrl(next));
                    } else {
                        updateChrome();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void deleteProfile(Env e) {
        if (!multiProfile) {
            CookieManager cm = CookieManager.getInstance();
            if (cm != null) cm.removeAllCookies(null);
            return;
        }
        try {
            ProfileStore.getInstance().deleteProfile(e.profileName());
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------ menu / bookmarks
    private void showMenu() {
        LinearLayout header = null;
        if (current != null) {
            header = new LinearLayout(this);
            header.setOrientation(LinearLayout.VERTICAL);
            header.setBackground(brandGradient(18));
            header.setPadding(dp(14), dp(12), dp(14), dp(12));
            LinearLayout hRow = new LinearLayout(this);
            hRow.setOrientation(LinearLayout.HORIZONTAL);
            hRow.setGravity(Gravity.CENTER_VERTICAL);
            hRow.addView(avatarView(current, 42));
            LinearLayout hCol = new LinearLayout(this);
            hCol.setOrientation(LinearLayout.VERTICAL);
            hCol.setPadding(dp(12), 0, 0, 0);
            hCol.addView(text(current.name, 16, Color.WHITE, true));
            hCol.addView(text(current.platformTag + " · " + current.timezone
                    + " · " + proxyLabel(current) + " · "
                    + SingBoxManager.FLAVOR + "版", 11, 0xFFD8DEFF, false));
            hRow.addView(hCol);
            header.addView(hRow);
            LinearLayout q = quotaBarView(current, true);
            for (int i = 0; i < q.getChildCount(); i++) {
                View v = q.getChildAt(i);
                if (v instanceof LinearLayout) {
                    LinearLayout r = (LinearLayout) v;
                    for (int j = 0; j < r.getChildCount(); j++) {
                        if (r.getChildAt(j) instanceof TextView) {
                            ((TextView) r.getChildAt(j)).setTextColor(Color.WHITE);
                        }
                    }
                } else if (v instanceof TextView) {
                    ((TextView) v).setTextColor(0xFFD8DEFF);
                }
            }
            LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            qLp.setMargins(0, dp(10), 0, 0);
            q.setLayoutParams(qLp);
            header.addView(q);
        }
        List<MenuGroup> groups = new ArrayList<>();
        groups.add(new MenuGroup("常用")
                .add("layers", "账号列表", store.envs.size() + " 个账号 · 在线 "
                        + poolViews.size() + "/" + pool.capacity(),
                        () -> showEnvManager())
                .add("gauge", "额度看板", "各账号额度进度与重置时间",
                        () -> showQuotaBoard())
                .add("chat", "群聊", "本地群组，广播填充到各账号",
                        () -> showGroups())
                .add("home", "打开账号首页",
                        current == null ? "" : AccountLogic.effectiveHomeUrl(current),
                        () -> { if (current != null) openAccountHome(current); }));
        groups.add(new MenuGroup("工具")
                .add("shield", "指纹自查页", "核对 UA / 时区 / 语言 / Canvas",
                        () -> loadUrl(SelfCheck.URL))
                .add("bookmark", "添加当前页为书签", "保存到当前账号",
                        () -> addBookmark())
                .add("bookmark", "书签列表", "当前账号的书签",
                        () -> showBookmarks())
                .add("gauge", "额度抓取诊断", "最近一次自动抓取的步骤日志",
                        () -> showQuotaDiag())
                .add("copy", "复制当前网址", webView == null ? "" : webView.getUrl(),
                        () -> {
                            if (webView != null) {
                                copyToClipboard(webView.getUrl());
                                toast("已复制");
                            }
                        }));
        groups.add(new MenuGroup("同步")
                .add("export", "导出同步 · 全部账号", "含群组，密码加密",
                        () -> showExportOptions(new ArrayList<>(store.envs)))
                .add("export", "导出同步 · 当前账号", "只导出这一个账号",
                        () -> showExportOptions(Collections.singletonList(current)))
                .add("import", "导入同步", "从加密文件合并账号",
                        () -> startImport()));
        groups.add(new MenuGroup("设置")
                .addBadge("sparkle", "界面模式", "网页全屏 + 悬浮球，或常驻工具栏",
                        store.immersive ? "沉浸全屏" : "常驻工具栏", () -> {
                            store.immersive = !store.immersive;
                            store.save();
                            applyImmersive();
                            toast(store.immersive
                                    ? "已切换沉浸全屏：点悬浮球打开工具面板"
                                    : "已切换常驻工具栏");
                        })
                .addBadge("gauge", "自动获取额度", "Muse 登录后自动刷新额度看板",
                        store.autoQuotaEnabled ? "已开启" : "已关闭", () -> {
                            store.autoQuotaEnabled = !store.autoQuotaEnabled;
                            store.save();
                            toast(store.autoQuotaEnabled
                                    ? "已开启：登录/刷新/切回账号时自动获取额度"
                                    : "已关闭自动获取额度");
                            if (store.autoQuotaEnabled && current != null) {
                                maybeAutoQuota(current, true);
                            }
                        })
                .addBadge("layers", "保活数量", "同时在线账号数，16GB 运存推荐 3",
                        pool.capacity() + " 个", () -> showKeepAliveSettings())
                .addBadge("alert", "审批提醒", "只提醒不自动点，由你手动确认",
                        store.approvalDetectEnabled ? "已开启" : "已关闭",
                        () -> showApprovalSettings())
                .add("settings", "存储占用", "应用数据与缓存大小",
                        () -> showStorage())
                .add("user", "关于与局限说明", "千面 Persona v0.5.0",
                        () -> showAbout()));
        groups.add(new MenuGroup("危险操作")
                .addDanger("refresh", "一键清缓存", "释放缓存空间，登录态不受影响",
                        () -> clearCache())
                .addDanger("trash", "清当前账号数据", "退出登录，配置与指纹保留",
                        () -> confirmClearEnvData(current))
                .addDanger("sparkle", "当前账号换一套新指纹",
                        "网站会看到新设备，可能触发验证",
                        () -> confirmRegenerateIdentity()));
        showMenuSheet("菜单", "千面 Persona", header, groups);
    }

    private void addBookmark() {
        if (webView == null || webView.getUrl() == null) return;
        String title = webView.getTitle() == null ? webView.getUrl() : webView.getTitle();
        current.bookmarks.add(new String[]{title, webView.getUrl()});
        current.touch();
        store.save();
        toast("已添加书签到「" + current.name + "」");
    }

    private void showBookmarks() {
        if (current.bookmarks.isEmpty()) {
            toast("当前环境还没有书签（菜单里可添加）");
            return;
        }
        List<String> labels = new ArrayList<>();
        for (String[] b : current.bookmarks) labels.add(b[0] + "\n" + b[1]);
        ListView list = new ListView(this);
        list.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, labels));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("书签 · " + current.name)
                .setView(list)
                .setNegativeButton("关闭", null)
                .create();
        list.setOnItemClickListener((p, v, pos, id) -> {
            dialog.dismiss();
            loadUrl(current.bookmarks.get(pos)[1]);
        });
        list.setOnItemLongClickListener((p, v, pos, id) -> {
            current.bookmarks.remove(pos);
            current.touch();
            store.save();
            dialog.dismiss();
            toast("已删除书签");
            return true;
        });
        dialog.show();
    }

    private void clearCache() {
        long before = dirSize(getCacheDir());
        for (WebView wv : poolViews.values()) wv.clearCache(true);
        deleteRecursively(getCacheDir(), false);
        long freed = Math.max(0, before - dirSize(getCacheDir()));
        toast("缓存已清理，释放约 " + formatSize(freed) + "（登录态不受影响）");
    }

    private void showStorage() {
        long data = appDataSize();
        long cache = dirSize(getCacheDir());
        new AlertDialog.Builder(this)
                .setTitle("存储占用")
                .setMessage("应用数据（含各环境登录态）约 " + formatSize(data)
                        + "\n缓存约 " + formatSize(cache)
                        + "\n\n本应用克制占用：保活池默认 3 个 WebView（菜单可调 1-5）、"
                        + "视图销毁时清磁盘缓存、"
                        + "sing-box 不启用 cache.db。环境越多登录态数据越多，"
                        + "不用了的环境请在环境管理里删除。")
                .setPositiveButton("一键清缓存", (d, w) -> clearCache())
                .setNegativeButton("关闭", null)
                .show();
    }

    private void confirmRegenerateIdentity() {
        new AlertDialog.Builder(this)
                .setTitle("换一套新指纹")
                .setMessage("当前环境将换成随机新机型/语言/时区/种子。登录数据保留，"
                        + "但网站会看到一台「新设备」，可能触发重新验证。确定？")
                .setPositiveButton("换新指纹", (d, w) -> {
                    current.regenerateIdentity(new Random());
                    alignToRealWebView(current);
                    store.save();
                    destroyEnvView(current);
                    switchToEnv(current, SelfCheck.URL, null, true);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showAbout() {
        new AlertDialog.Builder(this)
                .setTitle("关于与局限")
                .setMessage("千面 Persona v0.5.0（2026-12-30 小修：额度自动获取加固+诊断，版本号不变 · Qianmian · " + SingBoxManager.FLAVOR + "版）\n千人千面：每个账号一张独立的脸。\n"
                        + SingBoxManager.version() + "\n\n"
                        + "· 不限账号，每账号独立 Profile 隔离；保活池默认 3 个同时在线（可调 1-5）。\n"
                        + "· 代理是全局的：同出口账号可真并行，不同出口的后台账号自动暂停，"
                        + "绝不串代理；切回前台自动恢复。\n"
                        + "· 群聊为本地群组+广播填充，不自动发送；Muse 额度登录后自动获取（菜单可关），Gemini/ChatGPT 手动录入。\n"
                        + "· 无账号、无遥测、无广告；同步靠加密导出/导入文件。\n"
                        + "· 这是系统 WebView + JS 层指纹伪装，不是内核级：改不掉 Accept-Language 请求头、"
                        + "X-Requested-With 包名头、TLS 指纹和真实 GPU 渲染，深检测仍可能识破。\n"
                        + "· 注册账号仍需每环境配独立干净的代理 IP；代理失败时不会自动直连。\n"
                        + "· WebRTC 已禁用以防真实 IP 泄露。")
                .setPositiveButton("好", null)
                .show();
    }

    // ------------------------------------------------------------ small helpers
    private LinearLayout vertical(View... views) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(16), dp(8), dp(16), dp(8));
        for (View v : views) l.addView(v);
        return l;
    }

    private TextView label(String text) {
        boolean section = text.startsWith("——") || text.startsWith("—");
        TextView t = new TextView(this);
        t.setText(section ? text.replace("——", "").replace("—", "").trim() : text);
        t.setTextSize(section ? 15 : 12);
        t.setTextColor(section ? cText() : cMuted());
        if (section) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(section ? 18 : 12), 0, dp(4));
        return t;
    }

    private EditText textField(String hint, String value) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value == null ? "" : value);
        e.setSingleLine(true);
        e.setTextSize(14);
        e.setTextColor(cText());
        e.setHintTextColor(cMuted());
        e.setBackground(rounded(cCard(), cBorder(), 14));
        e.setPadding(dp(14), dp(11), dp(14), dp(11));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(2), 0, dp(2));
        e.setLayoutParams(lp);
        return e;
    }

    private void copyToClipboard(String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("fpbrowser", text));
    }

    private long appDataSize() {
        File dataDir = getDataDir();
        return dirSize(dataDir);
    }

    private long dirSize(File dir) {
        if (dir == null || !dir.exists()) return 0;
        long[] total = {0};
        int[] count = {0};
        dirSizeRec(dir, total, count);
        return total[0];
    }

    private void dirSizeRec(File f, long[] total, int[] count) {
        if (count[0]++ > 30000) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) dirSizeRec(k, total, count);
        } else {
            total[0] += f.length();
        }
    }

    private void deleteRecursively(File f, boolean deleteSelf) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRecursively(k, true);
        }
        if (deleteSelf) f.delete();
    }

    private String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / 1048576.0);
        return String.format("%.2f GB", bytes / 1073741824.0);
    }

    // ------------------------------------------------------------ quota auto-fetch
    /**
     * Muse quota auto-refresh: hidden WebView (same profile/cookies,
     * INVISIBLE behind the foreground page) opens muse.ai and walks
     * Settings -> General by label, reads Usage, updates the board.
     * Runs ONLY while this account's egress is the globally applied one;
     * otherwise queued until switch-back. Silent: no toasts, failures
     * show on the card as 获取失败 HH:mm with backoff.
     */
    private final Map<String, Long> quotaAttemptAt = new HashMap<>();
    private final Map<String, Integer> quotaFailCount = new HashMap<>();
    private final java.util.Set<String> quotaFetching =
            new java.util.HashSet<>();
    private final java.util.LinkedHashSet<String> quotaQueue =
            new java.util.LinkedHashSet<>();
    private WebView hiddenQuotaView;
    private Env hiddenQuotaEnv;
    private int hiddenQuotaSteps;
    private boolean hiddenQuotaManual;
    private boolean hiddenQuotaStepScheduled;
    private boolean hiddenQuotaApiTried;
    private final android.os.Handler quotaHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    // Last-fetch diagnostic log (persisted, email-scrubbed) for screenshots.
    private final List<String> quotaDiag = new ArrayList<>();

    private void quotaDiagLog(String line) {
        String t = new java.text.SimpleDateFormat("HH:mm:ss",
                java.util.Locale.ROOT).format(new java.util.Date());
        quotaDiag.add(t + " " + AccountLogic.sanitizeDiagText(line, 220));
        while (quotaDiag.size() > 60) quotaDiag.remove(0);
        try {
            StringBuilder sb = new StringBuilder();
            for (String l : quotaDiag) sb.append(l).append('\n');
            getSharedPreferences("quota_diag", MODE_PRIVATE).edit()
                    .putString("log", sb.toString()).apply();
        } catch (Exception ignored) {}
    }

    private String quotaDiagText() {
        if (quotaDiag.isEmpty()) {
            try {
                String saved = getSharedPreferences("quota_diag", MODE_PRIVATE)
                        .getString("log", "");
                if (saved != null && !saved.isEmpty()) return saved;
            } catch (Exception ignored) {}
            return "还没有抓取记录。点「刷新额度」后，这里会记录每一步："
                    + "触发原因、页面、找到的入口、点了什么、失败原因。";
        }
        StringBuilder sb = new StringBuilder();
        for (String l : quotaDiag) sb.append(l).append('\n');
        return sb.toString();
    }

    private void showQuotaDiag() {
        TextView tv = new TextView(this);
        tv.setText(quotaDiagText());
        tv.setTextSize(12);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setTextColor(cText());
        tv.setPadding(dp(16), dp(12), dp(16), dp(12));
        tv.setTextIsSelectable(true);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle("额度抓取诊断")
                .setView(scroll)
                .setPositiveButton("复制日志", (d, w) -> {
                    copyToClipboard(quotaDiagText());
                    toast("诊断日志已复制");
                })
                .setNeutralButton("立即刷新额度", (d, w) -> {
                    if (current != null) manualQuotaRefresh(current);
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void maybeAutoQuota(Env env, boolean force) {
        maybeAutoQuota(env, force, force ? "手动/强制" : "自动检查");
    }

    private void maybeAutoQuota(Env env, boolean force, String reason) {
        if (env == null || store == null) return;
        if (!AccountLogic.isMuseAccount(env)) {
            if (force) quotaDiagLog("跳过：不是 Muse 账号（标签="
                    + env.platformTag + "，首页=" + env.homeUrl + "）");
            return;
        }
        if (!store.autoQuotaEnabled && !force) return;
        if (hiddenQuotaEnv == env) return;
        if (!AccountLogic.quotaFetchEgressOk(env, appliedProxyKey)) {
            quotaQueue.add(env.uuid); // wait until its egress is applied
            if (force) quotaDiagLog("排队：该账号出口未生效，等切回该账号再抓");
            return;
        }
        long now = System.currentTimeMillis();
        Long last = quotaAttemptAt.get(env.uuid);
        Integer fails = quotaFailCount.get(env.uuid);
        if (!AccountLogic.quotaAutoDue2(store.autoQuotaEnabled || force,
                true, now, last == null ? 0 : last, env.quotaFetchFailedAt,
                fails == null ? 0 : fails, force)) {
            return;
        }
        if (hiddenQuotaView != null) {
            quotaQueue.add(env.uuid);
            return;
        }
        startHiddenQuotaFetch(env, reason, force);
    }

    private void manualQuotaRefresh(Env env) {
        if (!AccountLogic.isMuseAccount(env)
                && !(webView != null
                        && AccountLogic.isMuseUrl(webView.getUrl()))) {
            toast(AccountLogic.quotaPageHint(env.platformTag));
            showQuotaEdit(env);
            return;
        }
        toast("正在后台获取「" + env.name + "」额度…");
        maybeAutoQuota(env, true, "手动刷新");
    }

    private void processQuotaQueue() {
        if (hiddenQuotaView != null || quotaQueue.isEmpty()) return;
        for (String uuid : new ArrayList<>(quotaQueue)) {
            Env e = store.byUuid(uuid);
            if (e == null) { quotaQueue.remove(uuid); continue; }
            if (AccountLogic.quotaFetchEgressOk(e, appliedProxyKey)) {
                quotaQueue.remove(uuid);
                maybeAutoQuota(e, true, "排队轮到");
                return;
            }
        }
    }

    private void startHiddenQuotaFetch(Env env, String reason, boolean manual) {
        quotaAttemptAt.put(env.uuid, System.currentTimeMillis());
        quotaFetching.add(env.uuid);
        hiddenQuotaEnv = env;
        hiddenQuotaSteps = 0;
        hiddenQuotaManual = manual;
        hiddenQuotaStepScheduled = false;
        hiddenQuotaApiTried = false;
        quotaDiag.clear();
        quotaDiagLog("开始抓取「" + env.name + "」触发=" + reason
                + " 标签=" + (env.platformTag == null
                        || env.platformTag.isEmpty() ? "(空)" : env.platformTag)
                + " 出口=" + proxyLabel(env)
                + (env.quotaApiPath == null || env.quotaApiPath.isEmpty()
                        ? " 路线=导航监听学习接口"
                        : " 路线=接口直读 " + env.quotaApiPath));
        if (homeVisible) refreshHome();
        updateChrome();
        WebView wv = new WebView(this);
        hiddenQuotaView = wv;
        if (multiProfile) {
            try {
                ProfileStore.getInstance().getOrCreateProfile(env.profileName());
                WebViewCompat.setProfile(wv, env.profileName());
            } catch (Exception ignored) {}
        }
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setUserAgentString(env.userAgent);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setGeolocationEnabled(false);
        s.setSaveFormData(false);
        s.setSavePassword(false);
        CookieManager cm = cookieManagerFor(env);
        if (cm != null) {
            cm.setAcceptCookie(true);
            cm.setAcceptThirdPartyCookies(wv, true);
        }
        if (docStartScript) {
            try {
                WebViewCompat.addDocumentStartJavaScript(wv,
                        FingerprintScript.build(env)
                                + ";" + AccountLogic.museApiSniffScript(),
                        Collections.singleton("*"));
            } catch (Exception ignored) {}
        }
        wv.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                if (view != hiddenQuotaView) return;
                quotaDiagLog("页面加载完成 " + diagUrl(url));
                view.evaluateJavascript(
                        AccountLogic.museApiSniffScript(), null);
                Env he = hiddenQuotaEnv;
                if (he != null && !hiddenQuotaApiTried
                        && he.quotaApiPath != null
                        && !he.quotaApiPath.isEmpty()
                        && AccountLogic.isMuseUrl(url)) {
                    hiddenQuotaApiTried = true;
                    quotaDiagLog("接口直读 " + he.quotaApiPath);
                    view.evaluateJavascript(
                            "window.__qmApiDirectPath="
                            + org.json.JSONObject.quote(he.quotaApiPath)
                            + ";" + AccountLogic.museApiFetchScript(
                                    he.quotaApiPath), null);
                }
                scheduleHiddenQuotaStep(1500);
            }
            @Override public void onReceivedError(WebView view,
                    WebResourceRequest req,
                    android.webkit.WebResourceError error) {
                if (view == hiddenQuotaView && req.isForMainFrame()) {
                    quotaDiagLog("页面加载错误：" + error.getDescription());
                    finishHiddenQuota(false, "页面加载错误");
                }
            }
            @Override public void onReceivedSslError(WebView view,
                    android.webkit.SslErrorHandler handler,
                    android.net.http.SslError error) {
                handler.cancel();
                if (view == hiddenQuotaView) {
                    quotaDiagLog("SSL 错误，已拦截");
                    finishHiddenQuota(false, "SSL 错误");
                }
            }
        });
        // VISIBLE (near-transparent, behind the foreground page) so the
        // page actually renders and lazy-loads; INVISIBLE views may
        // never paint, leaving settings entries unmounted.
        wv.setVisibility(View.VISIBLE);
        wv.setAlpha(0.02f);
        wv.setFocusable(false);
        wv.setFocusableInTouchMode(false);
        wv.setOnTouchListener((v, ev) -> true);
        container.addView(wv, 0, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        wv.loadUrl("https://muse.ai/");
        quotaHandler.postDelayed(() -> {
            if (hiddenQuotaView == wv) {
                quotaDiagLog("超时 45 秒未完成");
                finishHiddenQuota(false, "超时");
            }
        }, 45000);
    }

    private static String diagUrl(String url) {
        if (url == null) return "(空)";
        try {
            Uri u = Uri.parse(url);
            return u.getScheme() + "://" + u.getHost()
                    + (u.getPath() == null ? "" : u.getPath());
        } catch (Exception ex) {
            return AccountLogic.sanitizeDiagText(url, 80);
        }
    }

    private void scheduleHiddenQuotaStep(long delayMs) {
        if (hiddenQuotaStepScheduled) return;
        hiddenQuotaStepScheduled = true;
        quotaHandler.postDelayed(() -> {
            hiddenQuotaStepScheduled = false;
            hiddenQuotaStep();
        }, delayMs);
    }

    private void hiddenQuotaStep() {
        WebView wv = hiddenQuotaView;
        Env env = hiddenQuotaEnv;
        if (wv == null || env == null) return;
        if (!AccountLogic.quotaFetchEgressOk(env, appliedProxyKey)) {
            quotaDiagLog("出口已切换，中止并重新排队（防串代理）");
            quotaQueue.add(env.uuid);
            quotaFetching.remove(env.uuid);
            cleanupHiddenQuota();
            if (homeVisible) refreshHome();
            return;
        }
        if (++hiddenQuotaSteps > 30) {
            quotaDiagLog("步数用尽（30 步）仍未看到使用情况");
            finishHiddenQuota(false, "未找到使用情况入口");
            return;
        }
        wv.evaluateJavascript(AccountLogic.museAutoUsageStepScript(), value -> {
            if (hiddenQuotaView != wv) return;
            String r = decodeJsString(value);
            org.json.JSONObject o;
            try {
                o = new org.json.JSONObject(r);
            } catch (Exception ex) {
                quotaDiagLog("第" + hiddenQuotaSteps + "步 脚本返回无法解析："
                        + AccountLogic.sanitizeDiagText(r, 80));
                scheduleHiddenQuotaStep(1100);
                return;
            }
            String st = o.optString("s", "");
            if ("usage".equals(st)) {
                AccountLogic.MuseUsage usage = AccountLogic.parseMuseUsage(
                        o.optString("text", ""));
                if (usage != null) {
                    quotaDiagLog("看到使用情况：已使用 " + usage.usedPct + "%"
                            + (usage.resetText.isEmpty() ? ""
                                    : "，重置 " + usage.resetText));
                    applyAutoUsage(env, usage);
                    finishHiddenQuota(true, "");
                } else {
                    quotaDiagLog("看到用量文字但解析失败");
                    finishHiddenQuota(false, "用量文字解析失败");
                }
            } else if ("api".equals(st)) {
                String apiPath = AccountLogic.sanitizeApiPath(
                        o.optString("path", ""));
                String apiBody = o.optString("body", "");
                AccountLogic.MuseUsage usage =
                        AccountLogic.parseMuseUsageJson(apiBody);
                if (usage == null) {
                    usage = AccountLogic.parseMuseUsage(apiBody);
                }
                if (usage != null && o.optInt("status", 200) == 200) {
                    if (!apiPath.isEmpty()) {
                        env.quotaApiPath = apiPath;
                    }
                    quotaDiagLog("接口直读成功 " + apiPath
                            + " 已使用 " + usage.usedPct + "%"
                            + "（后续优先接口，不再导航）");
                    applyAutoUsage(env, usage);
                    finishHiddenQuota(true, "");
                } else {
                    quotaDiagLog("接口响应无用量数字 " + apiPath
                            + " status=" + o.optInt("status", 0)
                            + " 字段=" + o.optJSONArray("keys")
                            + "，回退白名单导航");
                    scheduleHiddenQuotaStep(600);
                }
            } else if ("clicked".equals(st)) {
                quotaDiagLog("第" + hiddenQuotaSteps + "步 点击 "
                        + o.optString("k") + "「"
                        + o.optString("label") + "」候选(未点击)="
                        + o.optJSONArray("cand"));
                scheduleHiddenQuotaStep(1300);
            } else if ("login".equals(st)) {
                quotaDiagLog("页面是登录表单（未登录或登录态失效）候选(未点击)="
                        + o.optJSONArray("cand"));
                finishHiddenQuota(false, "未登录");
            } else if ("error".equals(st)) {
                quotaDiagLog("第" + hiddenQuotaSteps + "步 脚本错误 "
                        + o.optString("msg"));
                scheduleHiddenQuotaStep(1100);
            } else {
                if (hiddenQuotaSteps == 1 || hiddenQuotaSteps % 5 == 0) {
                    quotaDiagLog("第" + hiddenQuotaSteps + "步 未找到入口"
                            + " hasUsage=" + o.optBoolean("hasUsage")
                            + " 候选(未点击)=" + o.optJSONArray("cand")
                            + " 接口监听=" + o.optJSONArray("apiLog"));
                }
                scheduleHiddenQuotaStep(1100);
            }
        });
    }

    private void applyAutoUsage(Env env, AccountLogic.MuseUsage usage) {
        AccountLogic.applyMuseUsage(env, usage, System.currentTimeMillis());
        env.quotaFetchFailedAt = 0;
        quotaFailCount.remove(env.uuid);
        env.touch();
        store.save();
        if (homeVisible) refreshHome();
        updateChrome();
    }

    private void finishHiddenQuota(boolean success, String failReason) {
        Env env = hiddenQuotaEnv;
        boolean manual = hiddenQuotaManual;
        if (env != null) {
            quotaFetching.remove(env.uuid);
            if (success) {
                quotaDiagLog("抓取成功，额度已更新看板");
                if (manual) toast("额度已更新：「" + env.name + "」剩余 "
                        + trimNum(env.quotaRemaining) + env.quotaUnit);
            } else {
                env.quotaFetchFailedAt = System.currentTimeMillis();
                Integer f = quotaFailCount.get(env.uuid);
                int fails = (f == null ? 0 : f) + 1;
                quotaFailCount.put(env.uuid, fails);
                store.save();
                long delay = AccountLogic.quotaRetryDelayMs(fails);
                quotaDiagLog("抓取失败：" + failReason + "（第" + fails
                        + "次，" + (delay / 1000) + "秒后可重试）");
                if (manual) toast("额度获取失败：" + failReason
                        + "（菜单→额度抓取诊断看详情）");
                // short first retries so a slow panel/login still lands
                if (fails <= 2 && store.autoQuotaEnabled) {
                    final Env fe = env;
                    quotaHandler.postDelayed(
                            () -> maybeAutoQuota(fe, false, "失败重试"),
                            delay + 500);
                }
            }
            if (homeVisible) refreshHome();
            updateChrome();
        }
        cleanupHiddenQuota();
        processQuotaQueue();
    }

    private void cleanupHiddenQuota() {
        WebView wv = hiddenQuotaView;
        hiddenQuotaView = null;
        hiddenQuotaEnv = null;
        hiddenQuotaManual = false;
        hiddenQuotaStepScheduled = false;
        if (wv != null) {
            try {
                wv.stopLoading();
                container.removeView(wv);
                wv.destroy();
            } catch (Exception ignored) {}
        }
    }

    /**
     * Foreground page watch: if the user opens Settings -> Usage
     * themselves (or it renders after login), pick the numbers up
     * automatically via the MutationObserver probe.
     */
    private void probeForegroundUsage(Env env, WebView view) {
        if (env == null || view == null) return;
        if (!AccountLogic.isMuseAccount(env)) return;
        if (!AccountLogic.isMuseUrl(view.getUrl())) return;
        view.evaluateJavascript(AccountLogic.museUsageWatchScript(), value -> {
            String text = decodeJsString(value);
            if (text.isEmpty()) return;
            AccountLogic.MuseUsage usage = AccountLogic.parseMuseUsage(text);
            if (usage == null) return;
            long now = System.currentTimeMillis();
            boolean changed = Math.abs(usage.usedPct - env.quotaUsed) > 0.001
                    || env.quotaUpdatedAt == 0;
            if (changed || now - env.quotaUpdatedAt
                    >= AccountLogic.QUOTA_AUTO_MIN_INTERVAL_MS) {
                applyAutoUsage(env, usage);
            }
        });
    }

    // ------------------------------------------------------------ quota board
    private void showQuotaBoard() {
        int low = 0;
        for (Env e : store.envs) if (AccountLogic.quotaLow(e)) low++;
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(cBg());
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setBackground(brandGradient(20));
        header.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        hLp.setMargins(dp(16), dp(14), dp(16), dp(6));
        header.setLayoutParams(hLp);
        header.addView(text("额度看板", 20, Color.WHITE, true));
        header.addView(text(store.envs.size() + " 个账号 · 在线 "
                + poolViews.size() + " 个"
                + (low > 0 ? " · " + low + " 个额度将耗尽" : "")
                + "\nMuse 登录后自动获取，刷新/切回账号自动更新；"
                + "点卡片可手动校准。", 12, 0xFFD8DEFF, false));
        layout.addView(header);
        ScrollView scroll = new ScrollView(this);
        LinearLayout cards = new LinearLayout(this);
        cards.setOrientation(LinearLayout.VERTICAL);
        cards.setPadding(0, dp(4), 0, dp(16));
        List<Env> sorted = AccountLogic.filterAndSort(
                store.envs, "", "全部", AccountLogic.SORT_RECENT);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("额度看板")
                .setView(layout)
                .setNegativeButton("关闭", null)
                .create();
        if (sorted.isEmpty()) {
            TextView empty = text("还没有账号，先新建账号再录额度。",
                    14, cMuted(), false);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(32), dp(48), dp(32), dp(48));
            cards.addView(empty);
        }
        for (Env e : sorted) {
            LinearLayout card = cardLayout();
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.addView(avatarView(e, 40));
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setPadding(dp(12), 0, 0, 0);
            col.addView(text(e.name, 16, cText(), true));
            col.addView(text(e.platformTag == null || e.platformTag.isEmpty()
                    ? "自定义平台" : e.platformTag, 11, cMuted(), false));
            row.addView(col, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            if (e.platformTag != null && !e.platformTag.isEmpty()) {
                row.addView(chip(e.platformTag,
                        platformColor(e.platformTag), true));
            }
            card.addView(row);
            LinearLayout qBox = quotaBarView(e, true);
            LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            qLp.setMargins(0, dp(12), 0, 0);
            qBox.setLayoutParams(qLp);
            card.addView(qBox);
            card.setOnClickListener(v -> {
                dialog.dismiss();
                showQuotaEdit(e);
            });
            cards.addView(card);
        }
        scroll.addView(cards);
        layout.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        dialog.show();
    }

    private void showQuotaEdit(Env e) {
        EditText rem = decimalField("剩余（空=未录入）",
                e.quotaRemaining < 0 ? "" : trimNum(e.quotaRemaining));
        EditText used = decimalField("已用（空=未录入）",
                e.quotaUsed < 0 ? "" : trimNum(e.quotaUsed));
        EditText total = decimalField("总额（空=未录入）",
                e.quotaTotal < 0 ? "" : trimNum(e.quotaTotal));
        EditText unit = textField("单位（% / tokens / 次）", e.quotaUnit);
        EditText reset = textField("重置时间 yyyy-MM-dd HH:mm（可空）",
                e.quotaResetAt > 0 ? new java.text.SimpleDateFormat(
                        "yyyy-MM-dd HH:mm", java.util.Locale.ROOT)
                        .format(new java.util.Date(e.quotaResetAt)) : "");
        EditText note = textField("备注", e.quotaNote);
        String presetQuotaUrl = (e.quotaUrl == null
                || e.quotaUrl.trim().isEmpty()
                || AccountLogic.isPresetQuotaUrl(e.quotaUrl))
                ? AccountLogic.quotaUrlForPlatform(e.platformTag) : e.quotaUrl;
        EditText url = textField("额度页 URL（抓取用）", presetQuotaUrl);
        EditText selector = textField("提取选择器 CSS（可空）", e.quotaSelector);
        EditText regex = textField("提取正则 组1=数字（可空）", e.quotaRegex);
        Spinner regexTemplate = new Spinner(this);
        String[] templateLabels =
                new String[AccountLogic.QUOTA_REGEX_TEMPLATES.length + 1];
        templateLabels[0] = "正则模板示例（点选填入，可改；未在真实平台验证）";
        for (int i = 0; i < AccountLogic.QUOTA_REGEX_TEMPLATES.length; i++) {
            templateLabels[i + 1] = AccountLogic.QUOTA_REGEX_TEMPLATES[i][0];
        }
        regexTemplate.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, templateLabels));
        regexTemplate.setOnItemSelectedListener(
                new AdapterView.OnItemSelectedListener() {
            private boolean first = true;
            @Override public void onItemSelected(AdapterView<?> parent, View v,
                                                 int pos, long id) {
                if (first) { first = false; return; }
                if (pos > 0) {
                    regex.setText(
                            AccountLogic.QUOTA_REGEX_TEMPLATES[pos - 1][1]);
                }
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        Button openQuotaPage = btn("打开额度页核对（用本账号）", null);
        Button fetchCurrentPage = btn("从当前页面抓取（先打开使用情况面板）", null);
        fetchCurrentPage.setTextColor(Color.WHITE);
        fetchCurrentPage.setTypeface(Typeface.DEFAULT_BOLD);
        fetchCurrentPage.setBackground(rippleBg(cAccent(), 0, 999));
        EditText threshold = decimalField("低额度提醒阈值（空=不提醒）",
                e.quotaThreshold < 0 ? "" : trimNum(e.quotaThreshold));
        TextView tip = new TextView(this);
        tip.setText(AccountLogic.quotaPageHint(e.platformTag)
                + "\nMuse 账号登录后会自动获取额度并更新看板，"
                + "每次刷新/切回账号自动刷新（菜单可关）。"
                + "也可打开使用情况面板后点「从当前页面抓取」手动校准。"
                + "或填 URL 后「打开额度页核对」看清数字"
                + "写法，再选正则模板"
                + "或自己改；模板只是示例，未在真实平台验证。"
                + "额度数字不预填，没录入就显示「未录入」。");
        tip.setTextSize(12);
        LinearLayout layout = vertical(tip,
                label("剩余"), rem,
                label("已用"), used,
                label("总额"), total,
                label("单位"), unit,
                label("重置时间"), reset,
                label("备注"), note,
                label("—— 自动提取 ——"),
                label("额度页 URL"),
                url, openQuotaPage, fetchCurrentPage,
                label("提取选择器 CSS"), selector,
                label("正则模板"), regexTemplate,
                label("提取正则"), regex,
                label("低额度提醒阈值"), threshold);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(layout);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("额度 · " + e.name)
                .setView(scroll)
                .setPositiveButton("保存", null)
                .setNeutralButton("保存并抓取", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.setOnShowListener(d -> {
            Runnable save = () -> {
                try {
                    e.quotaRemaining = parseQuotaField(rem);
                    e.quotaUsed = parseQuotaField(used);
                    e.quotaTotal = parseQuotaField(total);
                    e.quotaThreshold = parseQuotaField(threshold);
                    e.quotaResetAt = parseResetTime(reset.getText().toString().trim());
                } catch (Exception ex) {
                    toast("额度格式不对：" + ex.getMessage());
                    return;
                }
                e.quotaUnit = unit.getText().toString().trim();
                e.quotaNote = note.getText().toString().trim();
                e.quotaUrl = url.getText().toString().trim();
                e.quotaSelector = selector.getText().toString().trim();
                e.quotaRegex = regex.getText().toString().trim();
                e.quotaUpdatedAt = System.currentTimeMillis();
                e.touch();
                store.save();
                dialog.dismiss();
                toast("额度已保存");
            };
            openQuotaPage.setOnClickListener(v -> {
                String target = url.getText().toString().trim();
                if (target.isEmpty()) {
                    toast(AccountLogic.quotaPageHint(e.platformTag));
                    return;
                }
                save.run();
                if (!dialog.isShowing()) {
                    toast("正在用「" + e.name + "」打开额度页，"
                            + "看清额度数字的写法再回来配规则");
                    switchToEnv(e, target, null, true);
                }
            });
            fetchCurrentPage.setOnClickListener(v -> {
                if (current != e || poolViews.get(e.uuid) == null) {
                    toast("先切到「" + e.name + "」账号，打开设置→通用→"
                            + "使用情况面板，再回来抓取");
                    return;
                }
                save.run();
                if (!dialog.isShowing()) extractQuotaNow(e);
            });
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                    .setOnClickListener(v -> save.run());
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
                    .setOnClickListener(v -> {
                        save.run();
                        if (!dialog.isShowing()) fetchQuota(e);
                    });
        });
        dialog.show();
    }

    /** Open the account's configured quota page and extract on load. */
    private void fetchQuota(Env e) {
        if (e.quotaUrl == null || e.quotaUrl.trim().isEmpty()) {
            toast(AccountLogic.quotaPageHint(e.platformTag));
            return;
        }
        pendingQuotaUuid = e.uuid;
        toast("正在用「" + e.name + "」打开额度页抓取…");
        switchToEnv(e, e.quotaUrl.trim(), null, true);
    }

    private void extractQuotaNow(Env e) {
        WebView view = poolViews.get(e.uuid);
        if (view == null) return;
        // Give SPA quota pages a moment to render numbers.
        view.postDelayed(() -> {
            WebView v = poolViews.get(e.uuid);
            if (v == null) return;
            v.evaluateJavascript(
                    AccountLogic.quotaExtractScript(
                                    AccountLogic.isMuseAccount(e)
                                            ? "" : e.quotaSelector), value -> {
                        String text = decodeJsString(value);
                        if (AccountLogic.isMuseAccount(e)) {
                            AccountLogic.MuseUsage usage =
                                    AccountLogic.parseMuseUsage(text);
                            if (usage != null) {
                                AccountLogic.applyMuseUsage(e, usage,
                                        System.currentTimeMillis());
                                e.quotaFetchFailedAt = 0;
                                e.touch();
                                store.save();
                                toast("「" + e.name + "」周限额已使用 "
                                        + trimNum(usage.usedPct)
                                        + "%，剩余 " + trimNum(e.quotaRemaining)
                                        + "%"
                                        + (usage.resetText.isEmpty() ? ""
                                                : "，重置 " + usage.resetText));
                                updateChrome();
                                return;
                            }
                        }
                        Double num = AccountLogic.extractQuota(
                                text, null, e.quotaRegex);
                        if (num == null) {
                            toast(AccountLogic.isMuseAccount(e)
                                    ? "抓取失败：先在该账号打开设置→通用→"
                                            + "使用情况面板，再点从当前页面抓取"
                                    : "额度抓取失败：页面里没匹配到数字，"
                                            + "请登录后核对额度页与提取规则");
                            return;
                        }
                        e.quotaRemaining = num;
                        e.quotaUpdatedAt = System.currentTimeMillis();
                        e.touch();
                        store.save();
                        toast("「" + e.name + "」额度剩余已更新为 "
                                + trimNum(num) + " " + e.quotaUnit);
                        updateChrome();
                    });
        }, 1200);
    }

    private static String decodeJsString(String value) {
        if (value == null || value.equals("null")) return "";
        try {
            return new org.json.JSONArray("[" + value + "]").optString(0, "");
        } catch (Exception ex) {
            return value;
        }
    }

    // ------------------------------------------------------------ keep-alive settings
    private void showKeepAliveSettings() {
        MenuGroup g = new MenuGroup("同时在线账号数");
        for (int i = 1; i <= 5; i++) {
            final int cap = i;
            String sub = i == 1 ? "单活动，最省内存"
                    : i == 3 ? "推荐 · 16GB 运存" : "每号约 50–150MB 内存";
            g.addBadge("layers", cap + " 个", sub,
                    cap == pool.capacity() ? "当前" : null, () -> {
                        store.keepAliveCount = cap;
                        for (String evicted : pool.setCapacity(cap)) {
                            Env ev = store.byUuid(evicted);
                            if (ev != null && ev != current) destroyEnvView(ev);
                        }
                        store.save();
                        updateChrome();
                        toast("保活数量已设为 " + cap);
                    });
        }
        List<MenuGroup> groups = new ArrayList<>();
        groups.add(g);
        showMenuSheet("保活数量",
                "代理是全局的：同出口真并行，不同出口后台自动暂停，绝不串代理",
                null, groups);
    }

    // ------------------------------------------------------------ groups / broadcast
    private void showGroups() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(cBg());
        ScrollView scroll = new ScrollView(this);
        LinearLayout cards = new LinearLayout(this);
        cards.setOrientation(LinearLayout.VERTICAL);
        cards.setPadding(0, dp(8), 0, dp(16));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("群聊（本地群组，可跨平台）")
                .setView(layout)
                .setPositiveButton("＋ 建群", (d, w) -> promptNewGroup())
                .setNegativeButton("关闭", null)
                .create();
        if (store.groups.isEmpty()) {
            TextView empty = text("还没有群组\n点「＋ 建群」拉几个账号进来，"
                    + "消息可广播填充到各账号输入框。", 14, cMuted(), false);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(32), dp(48), dp(32), dp(48));
            cards.addView(empty);
        }
        for (GroupChat g : store.groups) {
            LinearLayout card = cardLayout();
            card.addView(text(g.name, 17, cText(), true));
            TextView meta = text(g.memberUuids.size() + " 个账号 · "
                    + g.messages.size() + " 条本地消息", 12, cMuted(), false);
            meta.setPadding(0, dp(4), 0, 0);
            card.addView(meta);
            card.setOnClickListener(v -> {
                dialog.dismiss();
                showGroup(g);
            });
            card.setOnLongClickListener(v -> {
                dialog.dismiss();
                List<MenuGroup> gs = new ArrayList<>();
                gs.add(new MenuGroup("群组操作")
                        .add("user", "编辑成员", g.memberUuids.size() + " 个账号",
                                () -> promptEditGroupMembers(g))
                        .add("export", "导出消息历史", g.messages.size() + " 条本地消息",
                                () -> shareText(g.exportHistoryText(),
                                        g.name + " 历史")));
                gs.add(new MenuGroup("危险操作")
                        .addDanger("trash", "删除群组", "账号不受影响", () -> {
                            store.groups.remove(g);
                            store.save();
                            toast("已删除群组（账号不受影响）");
                            showGroups();
                        }));
                showMenuSheet(g.name, "本地群组", null, gs);
                return true;
            });
            cards.addView(card);
        }
        scroll.addView(cards);
        layout.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        dialog.show();
    }

    private void promptNewGroup() {
        EditText name = new EditText(this);
        name.setHint("群组名称，如 Muse 三号群");
        new AlertDialog.Builder(this)
                .setTitle("新建本地群组")
                .setView(vertical(name))
                .setPositiveButton("下一步选成员", (d, w) -> {
                    GroupChat g = GroupChat.create(name.getText().toString());
                    store.groups.add(g);
                    store.save();
                    promptEditGroupMembers(g);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void promptEditGroupMembers(GroupChat g) {
        String[] labels = new String[store.envs.size()];
        boolean[] checked = new boolean[store.envs.size()];
        for (int i = 0; i < store.envs.size(); i++) {
            Env e = store.envs.get(i);
            labels[i] = e.name + (e.platformTag.isEmpty()
                    ? "" : " [" + e.platformTag + "]");
            checked[i] = g.memberUuids.contains(e.uuid);
        }
        new AlertDialog.Builder(this)
                .setTitle("选择成员 · " + g.name + "（可跨平台）")
                .setMultiChoiceItems(labels, checked,
                        (d, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton("保存", (d, w) -> {
                    g.memberUuids.clear();
                    for (int i = 0; i < store.envs.size(); i++) {
                        if (checked[i]) g.memberUuids.add(store.envs.get(i).uuid);
                    }
                    g.touch();
                    store.save();
                    toast("群组「" + g.name + "」共 " + g.memberUuids.size() + " 个成员");
                    showGroup(g);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showGroup(GroupChat g) {
        TextView history = new TextView(this);
        history.setTextSize(13);
        StringBuilder sb = new StringBuilder();
        sb.append("成员：");
        boolean first = true;
        for (String uuid : g.memberUuids) {
            Env e = store.byUuid(uuid);
            if (e == null) continue;
            if (!first) sb.append("、");
            sb.append(e.name);
            if (!e.platformTag.isEmpty()) sb.append('[').append(e.platformTag).append(']');
            first = false;
        }
        sb.append("\n本地群组：消息只存本机；广播会把文本依次填入各账号"
                + "聊天输入框，不自动发送，你逐个确认发送。\n\n");
        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat(
                "MM-dd HH:mm", java.util.Locale.ROOT);
        int from = Math.max(0, g.messages.size() - 100);
        for (int i = from; i < g.messages.size(); i++) {
            GroupChat.Message m = g.messages.get(i);
            sb.append('[').append(fmt.format(new java.util.Date(m.ts))).append("] ")
                    .append(m.sender).append("：").append(m.text).append('\n');
        }
        if (g.messages.isEmpty()) sb.append("（暂无消息）");
        history.setText(sb.toString());
        ScrollView scroll = new ScrollView(this);
        scroll.addView(history);
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        EditText input = new EditText(this);
        input.setHint("输入消息（发到本地群 / 广播填充到各账号）");
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        layout.addView(input);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(g.name)
                .setView(layout)
                .setPositiveButton("发到本地群", null)
                .setNeutralButton("广播到账号", null)
                .setNegativeButton("关闭", null)
                .create();
        dialog.setOnShowListener(d -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                String text = input.getText().toString().trim();
                if (text.isEmpty()) { toast("先输入消息"); return; }
                g.addMessage("我", text);
                store.save();
                dialog.dismiss();
                showGroup(g);
            });
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                String text = input.getText().toString().trim();
                if (text.isEmpty()) { toast("先输入要广播的消息"); return; }
                if (g.memberUuids.isEmpty()) { toast("群里还没有成员"); return; }
                g.addMessage("我（广播）", text);
                store.save();
                dialog.dismiss();
                startBroadcast(g, text);
            });
        });
        dialog.show();
    }

    /**
     * Broadcast: visit each member account in turn and fill the text into
     * its chat input (generic textarea/contenteditable probe). Never
     * auto-sends — after each fill the user reviews, sends manually, then
     * taps 广播▶ for the next account.
     */
    private void startBroadcast(GroupChat g, String text) {
        broadcastQueue = new ArrayList<>();
        for (String uuid : g.memberUuids) {
            if (store.byUuid(uuid) != null) broadcastQueue.add(uuid);
        }
        broadcastText = text;
        broadcastIdx = 0;
        broadcastBtn.setVisibility(View.VISIBLE);
        broadcastBtn.setText("广播▶");
        toast("广播开始：共 " + broadcastQueue.size()
                + " 个账号，逐个填入，你确认后手动发送，再点「广播▶」下一个");
        broadcastStep();
    }

    private void broadcastNext() {
        if (broadcastQueue == null) return;
        broadcastIdx++;
        if (broadcastIdx >= broadcastQueue.size()) {
            endBroadcast();
            toast("广播完成");
            return;
        }
        broadcastStep();
    }

    private void broadcastStep() {
        Env e = store.byUuid(broadcastQueue.get(broadcastIdx));
        if (e == null) { broadcastNext(); return; }
        broadcastBtn.setText("广播 " + (broadcastIdx + 1) + "/"
                + broadcastQueue.size() + " ▶");
        Runnable fill = () -> {
            WebView view = poolViews.get(e.uuid);
            if (view == null) return;
            view.postDelayed(() -> {
                WebView v = poolViews.get(e.uuid);
                if (v == null) return;
                v.evaluateJavascript(
                        AccountLogic.broadcastFillScript(broadcastText), value -> {
                            String r = decodeJsString(value);
                            if (r.startsWith("filled")) {
                                toast("已填入「" + e.name + "」输入框，"
                                        + "请检查并手动发送，然后点「广播▶」");
                            } else {
                                toast("「" + e.name + "」没找到聊天输入框"
                                        + "（先登录并打开聊天页），点「广播▶」跳过");
                            }
                        });
            }, 800);
        };
        if (poolViews.containsKey(e.uuid)
                && Boolean.TRUE.equals(pageFinished.get(e.uuid))) {
            switchToEnv(e, null, fill, false);
        } else {
            String url = AccountLogic.sanitizeLastUrl(e);
            if (url.isEmpty()) url = SelfCheck.URL;
            switchToEnv(e, url, fill, true);
        }
    }

    private void endBroadcast() {
        broadcastQueue = null;
        broadcastText = null;
        broadcastIdx = 0;
        broadcastBtn.setVisibility(View.GONE);
    }

    private void shareText(String text, String title) {
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_SUBJECT, title);
        intent.putExtra(Intent.EXTRA_TEXT, text);
        try {
            startActivity(Intent.createChooser(intent, title));
        } catch (Exception e) {
            copyToClipboard(text);
            toast("已复制到剪贴板");
        }
    }


    // ------------------------------------------------------------ approval reminder
    /**
     * Poll pooled (running) accounts for suspected approval cards.
     * Detection + reminder ONLY: this never clicks or simulates clicks on
     * Allow/Approve — the user jumps to the account and taps it manually.
     * Paused different-egress backgrounds are not polled (their pages are
     * frozen anyway); they are checked when brought to the foreground.
     */
    private void pollApprovalCards() {
        if (!store.approvalDetectEnabled || current == null) return;
        String script = AccountLogic.approvalDetectScript(store.approvalKeywords);
        for (Map.Entry<String, WebView> en
                : new ArrayList<>(poolViews.entrySet())) {
            Env e = store.byUuid(en.getKey());
            if (e == null) continue;
            if (!AccountLogic.canRunInBackground(e, current)) continue;
            if (!Boolean.TRUE.equals(pageFinished.get(e.uuid))) continue;
            en.getValue().evaluateJavascript(script, value -> {
                String r = decodeJsString(value);
                boolean found = r.startsWith("approval:");
                if (found && e.approvalPendingAt == 0) {
                    e.approvalPendingAt = System.currentTimeMillis();
                    e.approvalPendingText = r.substring("approval:".length());
                    store.save();
                    toast("⚠「" + e.name + "」出现疑似审批卡（"
                            + e.approvalPendingText
                            + "），点顶部「⚠待审批」跳过去手动处理");
                } else if (!found && e.approvalPendingAt > 0
                        && e == current) {
                    // Only clear from the foreground account's live page:
                    // a paused background page can't prove it went away.
                    e.approvalPendingAt = 0;
                    e.approvalPendingText = "";
                    store.save();
                }
                refreshApprovalBanner();
            });
        }
    }

    private void refreshApprovalBanner() {
        if (approvalBtn == null) return;
        int count = 0;
        for (Env e : store.envs) if (e.approvalPendingAt > 0) count++;
        approvalBtn.setVisibility(count > 0 ? View.VISIBLE : View.GONE);
        approvalBtn.setText(count > 1 ? "待审批×" + count : "待审批");
        if (floatBadge != null) {
            floatBadge.setVisibility(count > 0 ? View.VISIBLE : View.GONE);
            floatBadge.setText(count > 9 ? "9+" : String.valueOf(count));
            if (count > 0) wakeBall();
        }
    }

    private void jumpToPendingApproval() {
        Env target = null;
        for (Env e : store.envs) {
            if (e.approvalPendingAt > 0
                    && (target == null
                        || e.approvalPendingAt < target.approvalPendingAt)) {
                target = e;
            }
        }
        if (target == null) { refreshApprovalBanner(); return; }
        toast("已跳到「" + target.name + "」，请手动点审批卡上的允许/批准");
        openAccount(target);
    }

    private void showApprovalSettings() {
        CheckBox enableBox = new CheckBox(this);
        enableBox.setText("启用审批卡检测与提醒");
        enableBox.setChecked(store.approvalDetectEnabled);
        EditText keywords = textField("按钮关键词（逗号分隔）",
                store.approvalKeywords);
        TextView tip = new TextView(this);
        tip.setText("检测到疑似审批卡时：账号卡片标🔴待审批、顶部出现提醒按钮，"
                + "点它跳到该账号页面，由你手动点允许/批准。\n"
                + "本应用不会自动点击或绕过审批——审批是安全确认，必须本人操作。"
                + "误报多时可改关键词或关闭检测。");
        tip.setTextSize(12);
        new AlertDialog.Builder(this)
                .setTitle("审批提醒设置")
                .setView(vertical(tip, enableBox,
                        label("关键词"), keywords))
                .setPositiveButton("保存", (d, w) -> {
                    store.approvalDetectEnabled = enableBox.isChecked();
                    String kw = keywords.getText().toString().trim();
                    store.approvalKeywords = kw.isEmpty()
                            ? AccountLogic.DEFAULT_APPROVAL_KEYWORDS : kw;
                    if (!store.approvalDetectEnabled) {
                        for (Env e : store.envs) {
                            e.approvalPendingAt = 0;
                            e.approvalPendingText = "";
                        }
                    }
                    store.save();
                    refreshApprovalBanner();
                    toast("审批提醒设置已保存");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ------------------------------------------------------------ export / import sync
    private void showExportOptions(List<Env> envs) {
        CheckBox cookieBox = new CheckBox(this);
        cookieBox.setText("包含可收集的 Cookie（按访问过的域名收集，敏感）");
        cookieBox.setChecked(true);
        CheckBox groupMsgBox = new CheckBox(this);
        groupMsgBox.setText("包含群组定义与本地消息历史");
        groupMsgBox.setChecked(true);
        CheckBox encryptBox = new CheckBox(this);
        encryptBox.setText("密码加密（AES-256-GCM，推荐）");
        encryptBox.setChecked(true);
        EditText pass1 = textField("导出密码（加密时必填）", "");
        pass1.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        EditText pass2 = textField("再次输入密码", "");
        pass2.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        TextView warn = new TextView(this);
        warn.setText("导出含指纹身份、代理/节点凭据" + "与书签。同步到另一台设备导入后，"
                + "同一环境指纹种子不变。LocalStorage/IndexedDB 无法导出，个别站点可能需重新登录。");
        warn.setTextSize(12);
        LinearLayout layout = vertical(warn, cookieBox, groupMsgBox, encryptBox, pass1, pass2);

        new AlertDialog.Builder(this)
                .setTitle("导出同步（" + envs.size() + " 个账号）")
                .setView(layout)
                .setPositiveButton("保存到文件", (d, w) -> {
                        pendingGroupMessages = groupMsgBox.isChecked();
                        doExport(envs, cookieBox.isChecked(), encryptBox.isChecked(),
                                pass1.getText().toString(), pass2.getText().toString(), false);
                })
                .setNeutralButton("分享发送", (d, w) -> {
                        pendingGroupMessages = groupMsgBox.isChecked();
                        doExport(envs, cookieBox.isChecked(), encryptBox.isChecked(),
                                pass1.getText().toString(), pass2.getText().toString(), true);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void doExport(List<Env> envs, boolean includeCookies, boolean encrypt,
                          String pass1, String pass2, boolean share) {
        if (encrypt) {
            if (pass1.isEmpty()) { toast("加密导出必须设置密码"); return; }
            if (!pass1.equals(pass2)) { toast("两次密码不一致"); return; }
        }
        Runnable build = () -> {
            try {
                if (includeCookies) collectCookies(envs);
                String plain = SyncFormat.buildExport(envs, includeCookies,
                        SingBoxManager.FLAVOR, store.groups, pendingGroupMessages);
                String text = encrypt ? SyncCrypto.encrypt(plain, pass1) : plain;
                String name = "fpbrowser-export-" + System.currentTimeMillis() + ".fbrowser";
                runOnUiThread(() -> {
                    if (share) shareExportFile(text, name);
                    else {
                        pendingExportText = text;
                        pendingExportName = name;
                        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                        intent.addCategory(Intent.CATEGORY_OPENABLE);
                        intent.setType("application/octet-stream");
                        intent.putExtra(Intent.EXTRA_TITLE, name);
                        try {
                            startActivityForResult(intent, REQ_EXPORT_SAF);
                        } catch (Exception e) {
                            toast("无法打开文件选择器：" + e.getMessage());
                        }
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> toast("导出失败：" + e.getMessage()));
            }
        };
        if (!encrypt) {
            new AlertDialog.Builder(this)
                    .setTitle("明文导出警告")
                    .setMessage("明文文件包含节点凭据" + (includeCookies ? "和登录 Cookie" : "")
                            + "，任何拿到文件的人都能使用。确定明文导出？")
                    .setPositiveButton("确定明文", (d, w) -> new Thread(build).start())
                    .setNegativeButton("取消", null)
                    .show();
        } else {
            new Thread(build).start();
        }
    }

    /** CookieManager cannot enumerate cookies: collect per visited domain. */
    private void collectCookies(List<Env> envs) {
        for (Env e : envs) {
            List<String[]> cookies = new ArrayList<>();
            CookieManager cm = cookieManagerFor(e);
            if (cm != null) {
                for (String domain : e.visitedDomains) {
                    for (String scheme : new String[]{"https://", "http://"}) {
                        String url = scheme + domain + "/";
                        try {
                            String cookie = cm.getCookie(url);
                            if (cookie != null && !cookie.isEmpty()) {
                                cookies.add(new String[]{url, cookie});
                                break;
                            }
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
            e.exportCookies = cookies;
        }
    }

    private void shareExportFile(String text, String name) {
        try {
            File dir = new File(getCacheDir(), "share");
            dir.mkdirs();
            File f = new File(dir, name);
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
            Uri uri = Uri.parse("content://com.hirosi.fpbrowser.share/" + name);
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("application/octet-stream");
            intent.putExtra(Intent.EXTRA_STREAM, uri);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(intent, "发送同步文件"));
        } catch (Exception e) {
            toast("分享失败：" + e.getMessage());
        }
    }

    private void startImport() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            startActivityForResult(intent, REQ_IMPORT_SAF);
        } catch (Exception e) {
            toast("无法打开文件选择器：" + e.getMessage());
        }
    }

    private void handleImportText(String text) {
        if (SyncCrypto.isEncrypted(text)) {
            EditText pass = textField("导入密码", "");
            pass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            new AlertDialog.Builder(this)
                    .setTitle("文件已加密")
                    .setView(vertical(pass))
                    .setPositiveButton("解密导入", (d, w) -> {
                        String password = pass.getText().toString();
                        new Thread(() -> {
                            try {
                                String plain = SyncCrypto.decrypt(text, password);
                                runOnUiThread(() -> previewImport(plain));
                            } catch (Exception e) {
                                runOnUiThread(() -> toast("解密失败：密码错误或文件损坏"));
                            }
                        }).start();
                    })
                    .setNegativeButton("取消", null)
                    .show();
        } else {
            previewImport(text);
        }
    }

    private void previewImport(String plain) {
        final List<Env> incoming;
        try {
            incoming = SyncFormat.parseExport(plain);
        } catch (Exception e) {
            toast("导入失败：" + e.getMessage());
            return;
        }
        SyncFormat.Preview preview = SyncFormat.preview(store.envs, incoming);
        final List<GroupChat> incomingGroups = SyncFormat.parseGroups(plain);
        RadioGroup group = new RadioGroup(this);
        String[] labels = {
                "保留本机（冲突环境不导入）",
                "用导入覆盖本机（推荐：导入较新 " + preview.importNewerCount + " 个）",
                "冲突时另存为副本（新 UUID）"};
        RadioButton[] radios = new RadioButton[3];
        for (int i = 0; i < 3; i++) {
            radios[i] = new RadioButton(this);
            radios[i].setText(labels[i]);
            radios[i].setId(i + 1);
            group.addView(radios[i]);
        }
        // Default suggestion: newer wins.
        int defaultIdx = preview.importNewerCount > 0 ? 1 : 0;
        radios[defaultIdx].setChecked(true);
        TextView info = new TextView(this);
        info.setText("文件含 " + incoming.size() + " 个账号：新增 " + preview.newCount
                + " 个，冲突 " + preview.conflictCount + " 个（其中导入版本较新 "
                + preview.importNewerCount + " 个）"
                + (incomingGroups.isEmpty() ? "" : "，群组 " + incomingGroups.size() + " 个")
                + "。\n冲突处理方式：");
        info.setTextSize(13);
        LinearLayout layout = vertical(info, group);

        new AlertDialog.Builder(this)
                .setTitle("导入预览")
                .setView(layout)
                .setPositiveButton("确认导入", (d, w) -> {
                    int checked = group.getCheckedRadioButtonId() - 1;
                    SyncFormat.ConflictPolicy policy = checked == 1
                            ? SyncFormat.ConflictPolicy.OVERWRITE
                            : checked == 2 ? SyncFormat.ConflictPolicy.COPY
                            : SyncFormat.ConflictPolicy.KEEP_LOCAL;
                    applyImport(incoming, policy, incomingGroups);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void applyImport(List<Env> incoming, SyncFormat.ConflictPolicy policy,
                             List<GroupChat> incomingGroups) {
        SyncFormat.MergeResult result = SyncFormat.merge(store.envs, incoming, policy);
        store.envs.clear();
        store.envs.addAll(result.merged);
        // Keep current selection if it still exists.
        Env cur = store.current();
        if (cur == null && !store.envs.isEmpty()) cur = store.envs.get(0);
        store.currentUuid = cur == null ? null : cur.uuid;
        store.save();
        // Write cookies back into the matching profiles.
        for (Env target : result.cookieTargets) {
            CookieManager cm = cookieManagerFor(target);
            if (cm == null || target.exportCookies == null) continue;
            for (String[] c : target.exportCookies) {
                try {
                    for (String pair : c[1].split(";")) {
                        String p = pair.trim();
                        if (!p.isEmpty()) cm.setCookie(c[0], p);
                    }
                } catch (Exception ignored) {
                }
            }
            cm.flush();
        }
        int[] groupStats = GroupChat.mergeInto(store.groups, incomingGroups);
        store.save();
        toast("导入完成：新增 " + result.added + "，覆盖 " + result.overwritten
                + "，保留本机 " + result.keptLocal + "，副本 " + result.copied
                + (incomingGroups.isEmpty() ? ""
                    : "；群组新增 " + groupStats[0] + "，更新 " + groupStats[1]));
        if (cur != null) {
            String restore = AccountLogic.sanitizeLastUrl(cur);
            switchToEnv(cur, restore.isEmpty() ? SelfCheck.URL : restore);
        }
    }

    // ------------------------------------------------------------ activity results
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE_CHOOSER) {
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                result = new Uri[]{data.getData()};
            }
            if (fileChooserCallback != null) {
                fileChooserCallback.onReceiveValue(result);
                fileChooserCallback = null;
            }
            return;
        }
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (requestCode == REQ_EXPORT_SAF && pendingExportText != null) {
            String text = pendingExportText;
            pendingExportText = null;
            new Thread(() -> {
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    out.write(text.getBytes(StandardCharsets.UTF_8));
                    runOnUiThread(() -> toast("同步文件已保存：" + pendingExportName));
                } catch (Exception e) {
                    runOnUiThread(() -> toast("保存失败：" + e.getMessage()));
                }
            }).start();
        } else if (requestCode == REQ_IMPORT_SAF) {
            new Thread(() -> {
                try (InputStream in = getContentResolver().openInputStream(uri)) {
                    byte[] buf = new byte[8192];
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        bos.write(buf, 0, n);
                        if (bos.size() > 20 * 1024 * 1024) throw new Exception("文件过大");
                    }
                    String text = bos.toString("UTF-8");
                    runOnUiThread(() -> handleImportText(text));
                } catch (Exception e) {
                    runOnUiThread(() -> toast("读取导入文件失败：" + e.getMessage()));
                }
            }).start();
        }
    }
}
