package com.hirosi.fpbrowser;

import android.animation.Animator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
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
import android.widget.AutoCompleteTextView;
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
import android.widget.HorizontalScrollView;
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
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.security.KeyStore;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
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
 * - Keep-alive pool (default 3, settable 1-10; 1 = old single mode):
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
    private final Map<String, Integer> autoApprovedCounts = new HashMap<>();
    private final List<String> autoApproveLogs = new ArrayList<>();
    private final Map<String, Long> autoApproveCooldown = new HashMap<>();
    private TextView homeAutoApprovePill;
    private final android.os.Handler approvalHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    // Auth freeze: while the foreground account is in a login/signup/
    // verification flow, ALL background activity stops — quota hidden
    // page, approval polling/auto-click, sync poll/push/merge, pool
    // health probes, other keep-alive pages — and the egress is never
    // switched. The signup session gets the account exclusively; the
    // previous fix only gated the quota fetch (and its OTP page was
    // not even recognised), so other accounts' same-egress pages and
    // queued force-fetches kept running through code entry.
    private String authFreezeUuid;
    private boolean authProbeInFlight;

    private boolean authFrozen() {
        return authFreezeUuid != null && current != null
                && authFreezeUuid.equals(current.uuid);
    }

    private void setAuthFreeze(boolean on) {
        if (on) {
            if (current == null) return;
            if (authFreezeUuid != null
                    && authFreezeUuid.equals(current.uuid)) return;
            authFreezeUuid = current.uuid;
            cleanupHiddenQuota();
            for (Map.Entry<String, WebView> en : poolViews.entrySet()) {
                if (!en.getKey().equals(current.uuid)) {
                    en.getValue().onPause();
                }
            }
            quotaDiagLog("注册/登录流程冻结：暂停额度/审批/同步/保活后台活动，"
                    + "当前账号独占出口");
        } else if (authFreezeUuid != null) {
            authFreezeUuid = null;
            resumePoolViews();
        }
    }

    /** Re-evaluate the freeze from the foreground page (URL + probe). */
    private void refreshAuthFreeze() { refreshAuthFreeze(null); }

    private void refreshAuthFreeze(Runnable after) {
        if (current == null || webView == null
                || poolViews.get(current.uuid) != webView) {
            if (authFreezeUuid != null
                    && (current == null
                            || !authFreezeUuid.equals(current.uuid))) {
                setAuthFreeze(false);
            }
            if (after != null) after.run();
            return;
        }
        String url = webView.getUrl();
        if (AccountLogic.isAuthFlowUrl(url)) {
            setAuthFreeze(true);
            if (after != null) after.run();
            return;
        }
        if (!AccountLogic.isMuseUrl(url)) {
            setAuthFreeze(false);
            if (after != null) after.run();
            return;
        }
        if (authProbeInFlight) return;
        authProbeInFlight = true;
        final Env env = current;
        final WebView fg = webView;
        fg.evaluateJavascript(AccountLogic.authFlowProbeScript(), value -> {
            authProbeInFlight = false;
            if (current != env || webView != fg) return;
            setAuthFreeze("auth".equals(decodeJsString(value)));
            if (after != null) after.run();
        });
    }

    private final Runnable approvalPoll = new Runnable() {
        @Override public void run() {
            // Determine auth state first; background work below runs
            // only after the probe answers, so it never races onto a
            // just-loaded OTP page before the freeze is set.
            refreshAuthFreeze(this::backgroundWork);
            boolean fast = store != null && store.approvalAutoClick;
            if (!fast && store != null) {
                for (Env pe : store.envs) {
                    if ("on".equals(pe.autoApprove)) { fast = true; break; }
                }
            }
            approvalHandler.postDelayed(this, fast ? 1800 : 5000);
        }

        private void backgroundWork() {
            if (authFrozen()) return;
            pollApprovalCards();
            if (current != null && webView != null && !homeVisible) {
                probeForegroundUsage(current, webView);
            }
            processQuotaQueue();
            checkSyncDirtiness();
            maybeCloudPoll();
            if (current != null && !homeVisible
                    && AccountLogic.isMuseAccount(current)) {
                maybeAutoQuota(current, false, "定时检查");
            }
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
    private FrameLayout rootView;
    private LaunchAnimView launchAnim;
    private static boolean launchAnimPlayed; // cold start only, per process
    private TextView homeSubtitle;
    private View homeUpdateDot; // red dot on home menu btn when update known
    private boolean updateDownloading;
    // B 极简首页 (v0.5.4.3): banner keeps brand + counts + icons only;
    // search / platform / group / sort live in a bottom sheet.
    private String homeQuery = "";
    private TextView homeFilterHint;
    private TextView homePoolHint;
    // Proxy-pool connectivity health (cold-start auto check).
    private final java.util.Map<String, PoolHealth.Entry> poolHealth =
            new java.util.concurrent.ConcurrentHashMap<>();
    private boolean poolHealthRunning;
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

    // v0.5.1 appearance: dark-mode pref + theme + UI language (persisted).
    private String uiMode = Appearance.MODE_SYSTEM;
    private String uiThemeId = Appearance.DEFAULT_THEME;
    private String uiLang = Appearance.LANG_ZH;
    private String t(String key) { return Strings.t(uiLang, key); }
    private String tf(String key, Object... args) {
        return Strings.tf(uiLang, key, args);
    }
    private boolean en() { return Appearance.LANG_EN.equals(uiLang); }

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

    /** Real device Android release, e.g. "16". */
    private String realAndroidVersion() {
        String v = Build.VERSION.RELEASE;
        return Env.isValidAndroidVersion(v) ? v.trim() : null;
    }

    /**
     * Align a fresh identity's Chrome + Android versions to the real
     * device. Only for new/regenerated identities: existing, imported
     * or manually edited environments are never silently changed
     * (editor shows a warning + one-tap align instead).
     */
    private void alignToRealWebView(Env e) {
        String real = realWebViewChromeVersion();
        if (real != null) e.alignChromeVersion(real);
        String realAndroid = realAndroidVersion();
        if (realAndroid != null) e.alignAndroidVersion(realAndroid);
    }

    // ------------------------------------------------------------ lifecycle
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        loadAppearance();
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
        maybePlayLaunchAnim(savedInstanceState != null);
        registerBackCallback();
        String start = AccountLogic.sanitizeLastUrl(current);
        if (start.isEmpty()) start = SelfCheck.URL;
        switchToEnv(current, start);
        if (!multiProfile) {
            toast(en() ? "Warning: this WebView lacks multi-profile; login state may leak between environments — upgrade the system WebView" : "警告：本机 WebView 不支持多 Profile，环境间登录态可能互通，请升级系统 WebView");
        }
        approvalHandler.postDelayed(approvalPoll, 3000);
        refreshApprovalBanner();
        // Cloud auto-sync: pull-merge shortly after launch (cloud newer only).
        approvalHandler.postDelayed(() -> maybeAutoSyncPull("启动"), 1500);
        // Silent update check (direct, throttled; red dot only).
        refreshUpdateDot();
        approvalHandler.postDelayed(() -> maybeSilentUpdateCheck(false), 800);
        // Proxy-pool connectivity: light background probe after launch
        // animation, cached results reused (PoolHealth.TTL_MS).
        loadPoolHealth();
        approvalHandler.postDelayed(() -> maybePoolHealthCheck(false), 2600);
    }

    /**
     * Launch animation (v0.5.4): cold start only, tap to skip, honours the
     * system animator scale (0 = animations off -> skip entirely). It is a
     * pure overlay: data loading / first page load proceed underneath.
     */
    private void maybePlayLaunchAnim(boolean hasSavedState) {
        float scale = 1f;
        try {
            scale = Settings.Global.getFloat(getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
        } catch (Exception ignored) {}
        if (!LaunchAnimLogic.shouldPlay(launchAnimPlayed, hasSavedState,
                scale) || rootView == null) {
            return;
        }
        launchAnimPlayed = true;
        launchAnim = new LaunchAnimView(this, palette(), t("slogan"),
                new LaunchAnimView.Callback() {
                    @Override public void onReveal() { staggerHomeIn(); }
                    @Override public void onFinish() {
                        if (launchAnim != null
                                && launchAnim.getParent() instanceof ViewGroup) {
                            ((ViewGroup) launchAnim.getParent())
                                    .removeView(launchAnim);
                        }
                        launchAnim = null;
                    }
                });
        launchAnim.setElevation(dp(24));
        rootView.addView(launchAnim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        launchAnim.start(LaunchAnimLogic.durationMs(scale));
    }

    /** Home account cards + FAB pop in one by one as the splash fades. */
    private void staggerHomeIn() {
        if (homeCards != null) {
            int n = Math.min(homeCards.getChildCount(), 8);
            for (int i = 0; i < n; i++) {
                View card = homeCards.getChildAt(i);
                card.setAlpha(0f);
                card.setTranslationY(dp(34));
                card.animate().alpha(1f).translationY(0f)
                        .setStartDelay(i * 70L).setDuration(420)
                        .setInterpolator(new OvershootInterpolator(1.1f))
                        .start();
            }
        }
        if (homeFab != null) {
            homeFab.setScaleX(0.6f);
            homeFab.setScaleY(0.6f);
            homeFab.setAlpha(0f);
            homeFab.animate().alpha(1f).scaleX(1f).scaleY(1f)
                    .setStartDelay(260).setDuration(380)
                    .setInterpolator(new OvershootInterpolator(1.6f))
                    .start();
        }
    }

    @Override protected void onPause() {
        super.onPause();
        activityResumed = false;
        for (WebView wv : poolViews.values()) wv.onPause();
        persistCurrentUrl();
        store.save();
        // Going to background: push pending changes (throttled inside).
        maybeAutoSyncPushOnPause();
    }

    @Override protected void onResume() {
        super.onResume();
        activityResumed = true;
        resumePoolViews();
        maybeCloudPoll();
    }

    /** Foreground + same-egress background accounts run; others stay paused.
     *  During an auth freeze only the foreground account runs. */
    private void resumePoolViews() {
        for (Map.Entry<String, WebView> en : poolViews.entrySet()) {
            Env e = store.byUuid(en.getKey());
            if (e == null || current == null) continue;
            if (authFrozen() && !en.getKey().equals(current.uuid)) continue;
            if (AccountLogic.canRunInBackground(e, current)) {
                en.getValue().onResume();
            }
        }
    }

    @Override protected void onDestroy() {
        if (launchAnim != null) launchAnim.cancel();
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
    private boolean systemNight() {
        return (getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }
    private boolean night() {
        return Appearance.resolveNight(uiMode, systemNight());
    }
    private Appearance.Palette palette() { return Appearance.theme(uiThemeId); }
    private int cBg() { return palette().bg(night()); }
    private int cCard() { return palette().card(night()); }
    private int cText() { return palette().text(night()); }
    private int cMuted() { return palette().muted(night()); }
    private int cBorder() { return palette().border(night()); }
    private int cAccent() { return palette().accent(night()); }
    private int cTile() { return palette().tile(night()); }

    // ------------------------------------------------ appearance (v0.5.1)
    private void loadAppearance() {
        try {
            SharedPreferences sp = getSharedPreferences("appearance", MODE_PRIVATE);
            uiMode = Appearance.normalizeMode(sp.getString("mode", Appearance.MODE_SYSTEM));
            uiThemeId = Appearance.normalizeThemeId(sp.getString("theme", Appearance.DEFAULT_THEME));
            uiLang = Appearance.normalizeLang(sp.getString("lang", Appearance.LANG_ZH));
        } catch (Exception ignored) {}
    }

    private void saveAppearance() {
        try {
            getSharedPreferences("appearance", MODE_PRIVATE).edit()
                    .putString("mode", uiMode)
                    .putString("theme", uiThemeId)
                    .putString("lang", uiLang)
                    .apply();
        } catch (Exception ignored) {}
    }

    /** Status/nav bar follow theme + effective night; called on rebuild. */
    private void applyWindowColors() {
        try {
            android.view.Window win = getWindow();
            win.setStatusBarColor(cBg());
            win.setNavigationBarColor(cBg());
            int flags = win.getDecorView().getSystemUiVisibility();
            if (night()) {
                flags &= ~android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                flags &= ~android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            } else {
                flags |= android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                flags |= android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            win.getDecorView().setSystemUiVisibility(flags);
        } catch (Exception ignored) {}
    }

    /**
     * Rebuild the programmatic UI in place (theme/mode/language switch):
     * pooled WebViews are detached and re-attached, so pages, logins,
     * current account and home/browser state all survive — no restart.
     */
    private void rebuildUi() {
        boolean wasHome = homeVisible;
        for (WebView wv : poolViews.values()) {
            if (wv.getParent() instanceof ViewGroup) {
                ((ViewGroup) wv.getParent()).removeView(wv);
            }
        }
        buildUi();
        for (Map.Entry<String, WebView> en : poolViews.entrySet()) {
            WebView wv = en.getValue();
            container.addView(wv, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            wv.setVisibility(current != null
                    && en.getKey().equals(current.uuid)
                    ? View.VISIBLE : View.GONE);
        }
        if (addressBar != null && webView != null && webView.getUrl() != null) {
            addressBar.setText(webView.getUrl());
        }
        showHome(wasHome);
        updateChrome();
        applyWindowColors();
    }

    private void setAppearance(String mode, String themeId, String lang) {
        if (mode != null) uiMode = Appearance.normalizeMode(mode);
        if (themeId != null) uiThemeId = Appearance.normalizeThemeId(themeId);
        if (lang != null) uiLang = Appearance.normalizeLang(lang);
        saveAppearance();
        rebuildUi();
        toast(t("appearance_applied"));
    }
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
        v.setSingleLine(true);
        v.setGravity(Gravity.CENTER);
        v.setPadding(dp(8), dp(3), dp(8), dp(3));
        v.setBackground(rounded(filled ? color : cTile(),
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
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        card.setBackground(rippleBg(cCard(), cBorder(), 16));
        card.setElevation(dp(2));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(12), dp(4), dp(12), dp(4));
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
    private int cBrand1() { return palette().brand1; }
    private int cBrand2() { return palette().brand2; }
    private int cBrand3() { return palette().brand3; }
    private GradientDrawable gradient(int[] colors, float radiusDp) {
        GradientDrawable g = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR, colors);
        g.setCornerRadius(dp((int) radiusDp));
        return g;
    }
    private GradientDrawable brandGradient(float radiusDp) {
        return gradient(new int[]{cBrand1(), cBrand2(), cBrand3()}, radiusDp);
    }
    private GradientDrawable softGradient(float radiusDp) {
        return gradient(new int[]{palette().soft1(night()),
                palette().soft2(night())}, radiusDp);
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
            left = tf("quota_remaining", trimNum(rem), unit)
                    + (e.quotaUsed >= 0
                            ? tf("quota_used_suffix", trimNum(e.quotaUsed), unit) : "");
        } else if (quotaFetching.contains(e.uuid)) {
            left = t("quota_fetching");
        } else if (e.quotaFetchFailedAt > e.quotaUpdatedAt
                && e.quotaFetchFailedAt > 0) {
            left = tf("quota_failed_at", new java.text.SimpleDateFormat(
                    "HH:mm", java.util.Locale.ROOT)
                    .format(new java.util.Date(e.quotaFetchFailedAt)));
        } else if (AccountLogic.isMuseAccount(e)
                && store != null && store.autoQuotaEnabled) {
            left = t("quota_unset_auto");
        } else {
            left = t("quota_unset");
        }
        TextView lt = text(left, 12, frac >= 0 ? cText() : cMuted(), frac >= 0);
        head.addView(lt, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (frac >= 0) {
            head.addView(text(Math.round(frac * 100) + "%", 12,
                    quotaBarColor(e), true));
        }
        box.addView(head);
        FrameLayout track = new FrameLayout(this);
        track.setBackground(rounded(cTile(), 0, 999));
        LinearLayout.LayoutParams trackLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(5));
        trackLp.setMargins(0, dp(4), 0, 0);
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
                meta.append(en() ? "Resets " : "重置 ").append(new java.text.SimpleDateFormat(
                        "MM-dd", java.util.Locale.ROOT)
                        .format(new java.util.Date(e.quotaResetAt)));
            }
            String cleanNote = AccountLogic.cleanQuotaNote(e.quotaNote);
            if (!cleanNote.isEmpty()) {
                if (meta.length() > 0) meta.append(" · ");
                meta.append(cleanNote);
            }
            String upd;
            if (e.quotaFetchFailedAt > e.quotaUpdatedAt
                    && e.quotaFetchFailedAt > 0) {
                upd = tf("quota_failed_at", new java.text.SimpleDateFormat(
                        "HH:mm", java.util.Locale.ROOT)
                        .format(new java.util.Date(e.quotaFetchFailedAt)));
            } else if (e.quotaUpdatedAt > 0) {
                upd = tf("quota_updated_at", new java.text.SimpleDateFormat(
                        "HH:mm", java.util.Locale.ROOT)
                        .format(new java.util.Date(e.quotaUpdatedAt)));
            } else upd = "";
            if (!upd.isEmpty()) {
                if (meta.length() > 0) meta.append(" · ");
                meta.append(upd);
            }
            if (meta.length() > 0) {
                TextView m = text(meta.toString(), 11,
                        e.quotaFetchFailedAt > e.quotaUpdatedAt
                                ? 0xFFE5484D : cMuted(), false);
                m.setSingleLine(true);
                m.setEllipsize(android.text.TextUtils.TruncateAt.END);
                m.setPadding(0, dp(3), 0, 0);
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
                case "filter":
                    path.moveTo(4*u,6*u); path.lineTo(20*u,6*u);
                    path.lineTo(14.5f*u,12.5f*u); path.lineTo(14.5f*u,19*u);
                    path.lineTo(9.5f*u,19*u); path.lineTo(9.5f*u,12.5f*u);
                    path.close();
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
                case "cloud":
                    path.addArc(new android.graphics.RectF(3.5f*u,9*u,13*u,18.5f*u),90,180);
                    path.addArc(new android.graphics.RectF(8*u,5.5f*u,17.5f*u,15*u),180,160);
                    path.addArc(new android.graphics.RectF(13*u,10*u,20.5f*u,18.5f*u),270,180);
                    path.moveTo(8.2f*u,18.5f*u); path.lineTo(16.8f*u,18.5f*u);
                    break;
                case "palette":
                    c.drawCircle(12*u,12*u,8.5f*u,p);
                    p.setStyle(android.graphics.Paint.Style.FILL);
                    c.drawCircle(8.5f*u,9.5f*u,1.4f*u,p);
                    c.drawCircle(14.5f*u,8*u,1.4f*u,p);
                    c.drawCircle(16.5f*u,13*u,1.4f*u,p);
                    return;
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


    /** Bottom-sheet container with drag-down-to-dismiss: drag the handle /
     *  top area, or pull down when the content is scrolled to the top.
     *  Follows the finger, dismisses past a threshold (or on a fast fling),
     *  otherwise springs back. Scrolling content keeps priority. */
    private class SheetLayout extends LinearLayout {
        android.app.Dialog dialog;
        private float downX, downY, lastY;
        private long lastT;
        private float velocity;
        private boolean downInTopZone, dragging;
        private final int slop = android.view.ViewConfiguration
                .get(getContext()).getScaledTouchSlop();

        SheetLayout() { super(MainActivity.this); }

        private boolean scrollAtTop(View v) {
            if (v instanceof ScrollView && v.canScrollVertically(-1)) {
                return false;
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    if (!scrollAtTop(g.getChildAt(i))) return false;
                }
            }
            return true;
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent ev) {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = ev.getRawX(); downY = ev.getRawY();
                    lastY = downY; lastT = ev.getEventTime();
                    velocity = 0; dragging = false;
                    // Handle / header zone always drags; elsewhere only
                    // when scrollable content is at the top.
                    downInTopZone = ev.getY() < dp(96);
                    break;
                case MotionEvent.ACTION_MOVE: {
                    float dy = ev.getRawY() - downY;
                    float dx = ev.getRawX() - downX;
                    long dt = Math.max(1, ev.getEventTime() - lastT);
                    velocity = (ev.getRawY() - lastY) / dt;
                    lastY = ev.getRawY(); lastT = ev.getEventTime();
                    if (!dragging && !downInTopZone && !scrollAtTop(this)) {
                        // Content still scrolling: measure the pull from
                        // the moment it reaches the top, so one continuous
                        // gesture can scroll to top then drag to dismiss.
                        downX = ev.getRawX(); downY = ev.getRawY();
                        dy = 0; dx = 0;
                    }
                    if (!dragging && dy > slop
                            && dy > Math.abs(dx) * 1.5f
                            && (downInTopZone || scrollAtTop(this))) {
                        dragging = true;
                        MotionEvent cancel = MotionEvent.obtain(ev);
                        cancel.setAction(MotionEvent.ACTION_CANCEL);
                        super.dispatchTouchEvent(cancel);
                        cancel.recycle();
                    }
                    if (dragging) {
                        float ty = Math.max(0, dy - slop);
                        setTranslationY(ty);
                        if (dialog != null && dialog.getWindow() != null
                                && getHeight() > 0) {
                            float f = Math.min(1f, ty / getHeight());
                            dialog.getWindow().setDimAmount(0.45f * (1 - f));
                        }
                        return true;
                    }
                    break;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (dragging) {
                        dragging = false;
                        float ty = getTranslationY();
                        boolean dismiss = ty > Math.min(dp(110),
                                getHeight() / 4f)
                                || (velocity > 0.8f && ty > dp(36));
                        if (dismiss && dialog != null) {
                            animate().translationY(getHeight())
                                    .setDuration(180)
                                    .withEndAction(() -> {
                                        dialog.dismiss();
                                        setTranslationY(0);
                                    }).start();
                        } else {
                            animate().translationY(0).setDuration(200)
                                    .setInterpolator(
                                            new DecelerateInterpolator())
                                    .start();
                            if (dialog != null
                                    && dialog.getWindow() != null) {
                                dialog.getWindow().setDimAmount(0.45f);
                            }
                        }
                        return true;
                    }
                    break;
            }
            return super.dispatchTouchEvent(ev);
        }
    }

    private android.app.Dialog sheetDialog(View content) {
        android.app.Dialog d = new android.app.Dialog(this);
        if (content instanceof SheetLayout) {
            ((SheetLayout) content).dialog = d;
            content.setTranslationY(0);
        }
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
            win.setSoftInputMode(android.view.WindowManager.LayoutParams
                    .SOFT_INPUT_ADJUST_RESIZE);
        }
        return d;
    }

    private LinearLayout sheetContainer() {
        LinearLayout layout = new SheetLayout();
        layout.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(cCard());
        float r = dp(26);
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        layout.setBackground(bg);
        layout.setPadding(dp(18), dp(10), dp(18), dp(22));
        View handle = new View(this);
        handle.setBackground(rounded(cBorder(), 0, 999));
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
            groupCard.setBackground(rounded(cTile(), cBorder(), 18));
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

    // ------------------------------------------------ bottom-sheet forms
    // One form style for every dialog (v0.5.1): brand gradient header,
    // rounded fields, pill buttons — same language as the menu sheet.
    // System AlertDialog is no longer used anywhere.
    private interface SheetAction { boolean run(); } // true = dismiss

    private static class SheetForm {
        android.app.Dialog dialog;
        Button primaryBtn;
        Button secondaryBtn;
        Button cancelBtn;
    }

    private LinearLayout brandHeader(String title, String subtitle) {
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setBackground(brandGradient(20));
        head.setPadding(dp(18), dp(16), dp(18), dp(16));
        head.setElevation(dp(3));
        head.addView(text(title, 19, Color.WHITE, true));
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView st = text(subtitle, 12, 0xE6FFFFFF, false);
            st.setPadding(0, dp(4), 0, 0);
            st.setLineSpacing(0, 1.15f);
            head.addView(st);
        }
        return head;
    }

    private Button primaryBtn(String label, int color,
                              View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(Color.WHITE);
        b.setBackground(rippleBg(color, 0, 999));
        b.setMinWidth(0); b.setMinimumWidth(0);
        b.setMinHeight(0); b.setMinimumHeight(0);
        b.setPadding(dp(18), dp(13), dp(18), dp(13));
        b.setElevation(dp(3));
        b.setOnClickListener(l);
        return b;
    }

    private Button ghostBtn(String label, View.OnClickListener l) {
        Button b = btn(label, l);
        b.setTextSize(14);
        b.setPadding(dp(18), dp(12), dp(18), dp(12));
        b.setBackground(rippleBg(cTile(), cBorder(), 999));
        return b;
    }

    /**
     * Bottom-sheet form: brand header + scrollable body + fixed button row.
     * primary/secondary actions return false to keep the sheet open
     * (validation errors). cancelText may be null (info sheets).
     */
    private SheetForm showFormSheet(String title, String subtitle,
                                    View bodyContent, boolean tall,
                                    String primaryText, int primaryColor,
                                    SheetAction primary,
                                    String secondaryText,
                                    SheetAction secondary,
                                    String cancelText) {
        LinearLayout layout = sheetContainer();
        layout.addView(brandHeader(title, subtitle));
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(false);
        if (bodyContent.getParent() instanceof ViewGroup) {
            ((ViewGroup) bodyContent.getParent()).removeView(bodyContent);
        }
        scroll.addView(bodyContent);
        int screenH = getResources().getDisplayMetrics().heightPixels;
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                tall ? (int) (screenH * 0.58f)
                        : ViewGroup.LayoutParams.WRAP_CONTENT);
        scrollLp.setMargins(0, dp(6), 0, 0);
        layout.addView(scroll, scrollLp);
        if (!tall) {
            // Cap short forms so buttons never get pushed off-screen.
            scroll.post(() -> {
                int max = (int) (screenH * 0.62f);
                if (scroll.getHeight() > max) {
                    scrollLp.height = max;
                    scroll.setLayoutParams(scrollLp);
                }
            });
        }

        SheetForm form = new SheetForm();
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(0, dp(14), 0, 0);
        row.setLayoutParams(rowLp);
        if (cancelText != null) {
            form.cancelBtn = ghostBtn(cancelText,
                    v -> form.dialog.dismiss());
            row.addView(form.cancelBtn);
        }
        if (secondaryText != null) {
            form.secondaryBtn = ghostBtn(secondaryText, v -> {
                if (secondary == null || secondary.run()) form.dialog.dismiss();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(dp(8), 0, 0, 0);
            form.secondaryBtn.setLayoutParams(lp);
            row.addView(form.secondaryBtn);
        }
        if (primaryText != null) {
            form.primaryBtn = primaryBtn(primaryText, primaryColor, v -> {
                if (primary == null || primary.run()) form.dialog.dismiss();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            lp.setMargins(dp(8), 0, 0, 0);
            form.primaryBtn.setLayoutParams(lp);
            row.addView(form.primaryBtn);
        }
        layout.addView(row);
        form.dialog = sheetDialog(layout);
        form.dialog.show();
        return form;
    }

    private SheetForm showFormSheet(String title, String subtitle,
                                    View bodyContent, boolean tall,
                                    String primaryText, SheetAction primary) {
        return showFormSheet(title, subtitle, bodyContent, tall,
                primaryText, cAccent(), primary, null, null, t("cancel"));
    }

    /** Confirmation sheet (danger = red primary). */
    private void confirmSheet(String title, String message,
                              String positiveText, boolean danger,
                              Runnable action) {
        TextView msg = text(message, 14, cText(), false);
        msg.setLineSpacing(0, 1.25f);
        msg.setPadding(dp(4), dp(12), dp(4), dp(4));
        showFormSheet(title, null, msg, false, positiveText,
                danger ? 0xFFE5484D : cAccent(),
                () -> { if (action != null) action.run(); return true; },
                null, null, t("cancel"));
    }

    /** Info sheet with a single OK-style button. */
    private void infoSheet(String title, String message) {
        TextView msg = text(message, 14, cText(), false);
        msg.setLineSpacing(0, 1.25f);
        msg.setPadding(dp(4), dp(12), dp(4), dp(4));
        msg.setTextIsSelectable(true);
        showFormSheet(title, null, msg, false, t("ok"), cAccent(),
                () -> true, null, null, null);
    }

    private TextView tipText(String s) {
        TextView v = text(s, 12, cMuted(), false);
        v.setLineSpacing(0, 1.2f);
        v.setPadding(dp(2), dp(8), dp(2), dp(2));
        return v;
    }

    private EditText multiField(String hint, String value, int min, int max) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value == null ? "" : value);
        e.setTextSize(14);
        e.setTextColor(cText());
        e.setHintTextColor(cMuted());
        e.setBackground(rounded(cCard(), cBorder(), 14));
        e.setPadding(dp(14), dp(11), dp(14), dp(11));
        e.setMinLines(min);
        e.setMaxLines(max);
        e.setGravity(Gravity.TOP);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(2), 0, dp(2));
        e.setLayoutParams(lp);
        return e;
    }

    /** Spinner adapter whose rows follow the app theme (not the system one). */
    private ArrayAdapter<String> themedAdapter(String[] items) {
        return new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, items) {
            @Override public View getView(int pos, View convert, ViewGroup parent) {
                TextView v = (TextView) super.getView(pos, convert, parent);
                v.setTextColor(cText());
                v.setTextSize(14);
                v.setPadding(dp(14), dp(11), dp(14), dp(11));
                return v;
            }
            @Override public View getDropDownView(int pos, View convert,
                                                  ViewGroup parent) {
                TextView v = (TextView) super.getDropDownView(pos, convert, parent);
                v.setTextColor(cText());
                v.setBackgroundColor(cCard());
                v.setTextSize(14);
                v.setPadding(dp(16), dp(13), dp(16), dp(13));
                return v;
            }
        };
    }

    private Spinner styledSpinner(Spinner sp) {
        sp.setBackground(rounded(cTile(), cBorder(), 14));
        sp.setPadding(dp(4), dp(2), dp(4), dp(2));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(2), 0, dp(2));
        sp.setLayoutParams(lp);
        return sp;
    }

    /** Per-account quota switch: auto / show / hide (manual wins). */
    private Spinner quotaDisplaySpinner(String current) {
        Spinner sp = new Spinner(this);
        sp.setAdapter(themedAdapter(en()
                ? new String[]{"Auto (AI shows, non-AI hides)",
                        "Always show quota", "Always hide quota"}
                : new String[]{"自动（AI 显示 / 非 AI 隐藏）",
                        "显示额度", "隐藏额度"}));
        sp.setSelection("show".equals(current) ? 1
                : "hide".equals(current) ? 2 : 0);
        return styledSpinner(sp);
    }

    private static String quotaDisplayValue(Spinner sp) {
        int pos = sp.getSelectedItemPosition();
        return pos == 1 ? "show" : pos == 2 ? "hide" : "";
    }

    /** Per-account auto-approve switch: follow global / always on / manual only. */
    private Spinner autoApproveSpinner(String currentMode) {
        Spinner sp = new Spinner(this);
        boolean gOn = store != null && store.approvalAutoClick;
        sp.setAdapter(themedAdapter(en()
                ? new String[]{
                        "Follow global (currently " + (gOn ? "ON" : "OFF") + ")",
                        "Always auto-allow",
                        "Manual only (alerts)"}
                : new String[]{
                        "跟随全局（当前：" + (gOn ? "开启" : "关闭") + "）",
                        "始终自动允许",
                        "仅提醒不自动点"}));
        sp.setSelection("on".equals(currentMode) ? 1
                : "off".equals(currentMode) ? 2 : 0);
        return styledSpinner(sp);
    }

    private static String autoApproveValue(Spinner sp) {
        int pos = sp.getSelectedItemPosition();
        return pos == 1 ? "on" : pos == 2 ? "off" : "";
    }

    private CheckBox styledCheck(CheckBox cb) {
        cb.setTextColor(cText());
        cb.setTextSize(14);
        cb.setButtonTintList(ColorStateList.valueOf(cAccent()));
        cb.setPadding(dp(2), dp(7), dp(2), dp(7));
        return cb;
    }

    private RadioButton styledRadio(RadioButton rb) {
        rb.setTextColor(cText());
        rb.setTextSize(14);
        rb.setButtonTintList(ColorStateList.valueOf(cAccent()));
        rb.setPadding(dp(2), dp(7), dp(2), dp(7));
        return rb;
    }

    /** Platform selector chips: Muse 陶土橙 / Gemini 蓝 / ChatGPT 绿 / 自定义. */
    private class PlatformPicker {
        final LinearLayout view = new LinearLayout(MainActivity.this);
        int selected;
        private final List<LinearLayout> chips = new ArrayList<>();
        private final String[] names = {"Muse", "Gemini", "ChatGPT", null};

        PlatformPicker(int initial, java.util.function.IntConsumer onPick) {
            selected = Math.max(0, Math.min(3, initial));
            view.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = 0; i < 4; i++) {
                final int idx = i;
                LinearLayout chipBox = new LinearLayout(MainActivity.this);
                chipBox.setOrientation(LinearLayout.HORIZONTAL);
                chipBox.setGravity(Gravity.CENTER);
                chipBox.setPadding(dp(6), dp(11), dp(6), dp(11));
                View dot = new View(MainActivity.this);
                GradientDrawable dg = new GradientDrawable();
                dg.setShape(GradientDrawable.OVAL);
                dg.setColor(names[i] == null ? cMuted()
                        : platformColor(names[i]));
                dot.setBackground(dg);
                dot.setLayoutParams(new LinearLayout.LayoutParams(dp(9), dp(9)));
                chipBox.addView(dot);
                TextView label = text(names[i] == null ? t("custom") : names[i],
                        13, cText(), true);
                label.setPadding(dp(6), 0, 0, 0);
                label.setSingleLine(true);
                chipBox.addView(label);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
                lp.setMargins(i == 0 ? 0 : dp(6), dp(2), 0, dp(2));
                chipBox.setLayoutParams(lp);
                chipBox.setOnClickListener(v -> {
                    selected = idx;
                    refresh();
                    if (onPick != null) onPick.accept(idx);
                });
                chips.add(chipBox);
                view.addView(chipBox);
            }
            refresh();
        }

        private void refresh() {
            for (int i = 0; i < chips.size(); i++) {
                boolean sel = i == selected;
                int col = names[i] == null ? cAccent()
                        : platformColor(names[i]);
                chips.get(i).setBackground(rippleBg(
                        sel ? col : cTile(), sel ? 0 : cBorder(), 999));
                chips.get(i).setElevation(sel ? dp(3) : 0);
                for (int j = 0; j < chips.get(i).getChildCount(); j++) {
                    View child = chips.get(i).getChildAt(j);
                    if (child instanceof TextView) {
                        ((TextView) child).setTextColor(
                                sel ? Color.WHITE : cText());
                    } else if (sel) {
                        GradientDrawable dg = new GradientDrawable();
                        dg.setShape(GradientDrawable.OVAL);
                        dg.setColor(Color.WHITE);
                        child.setBackground(dg);
                    } else {
                        GradientDrawable dg = new GradientDrawable();
                        dg.setShape(GradientDrawable.OVAL);
                        dg.setColor(names[i] == null ? cMuted()
                                : platformColor(names[i]));
                        child.setBackground(dg);
                    }
                }
            }
        }
    }

    /** Selectable option row (appearance / language pickers). */
    private LinearLayout optionRow(String title, String subtitle,
                                   int swatch1, int swatch2,
                                   boolean selected, Runnable action) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(12), dp(14), dp(12));
        row.setBackground(rippleBg(selected ? cTile() : cCard(),
                selected ? cAccent() : cBorder(), 16));
        if (swatch1 != 0) {
            View sw = new View(this);
            sw.setBackground(gradient(new int[]{swatch1, swatch2}, 999));
            LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                    dp(34), dp(34));
            swLp.setMargins(0, 0, dp(12), 0);
            sw.setLayoutParams(swLp);
            row.addView(sw);
        }
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.addView(text(title, 15, cText(), selected));
        if (subtitle != null && !subtitle.isEmpty()) {
            col.addView(text(subtitle, 11, cMuted(), false));
        }
        row.addView(col, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (selected) {
            row.addView(new IconView("check", cAccent(), 20));
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, dp(4));
        row.setLayoutParams(lp);
        row.setOnClickListener(v -> action.run());
        return row;
    }


    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        rootView = root;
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
        broadcastBtn = btn(t("broadcast_next"), v -> broadcastNext());
        broadcastBtn.setVisibility(View.GONE);
        topBar.addView(broadcastBtn);
        approvalBtn = btn(t("approval_btn"), v -> jumpToPendingApproval());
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
        addressBar.setHint(t("address_hint"));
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
        Button goBtn = btn(t("go"), v -> {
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
        progress.setProgressTintList(ColorStateList.valueOf(cAccent()));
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
        bottomBar.addView(iconBtn("‹", t("back"),
                v -> { if (webView != null && webView.canGoBack()) webView.goBack(); }));
        bottomBar.addView(iconBtn("›", t("forward"),
                v -> { if (webView != null && webView.canGoForward()) webView.goForward(); }));
        bottomBar.addView(iconBtn("⟳", t("refresh"),
                v -> { if (webView != null) webView.reload(); }));
        bottomBar.addView(iconBtn("◎", t("accounts"), v -> showEnvManager()));
        bottomBar.addView(iconBtn("☰", t("groups"), v -> showGroups()));
        bottomBar.addView(iconBtn("⋯", t("more"), v -> showMenu()));
        browser.addView(bottomBar);
        root.addView(browser, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        // ---------- account home (overlay, shown first) ----------
        // B 极简版 (v0.5.4.3): banner = brand line + counts + search /
        // filter / menu icons. Search, platform & group chips and sort
        // live in a bottom sheet (showHomeFilterSheet), so account
        // cards start right under the banner.
        homePage = new LinearLayout(this);
        homePage.setOrientation(LinearLayout.VERTICAL);
        homePage.setBackgroundColor(cBg());
        LinearLayout homeHead = new LinearLayout(this);
        homeHead.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable headBg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{cBrand1(), cBrand2(), cBrand3()});
        float hr = dp(22);
        headBg.setCornerRadii(new float[]{0, 0, 0, 0, hr, hr, hr, hr});
        homeHead.setBackground(headBg);
        homeHead.setPadding(dp(18), dp(12), dp(10), dp(12));
        homeHead.setElevation(dp(4));
        LinearLayout brandRow = new LinearLayout(this);
        brandRow.setOrientation(LinearLayout.HORIZONTAL);
        brandRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView brand = text("千面", 23, Color.WHITE, true);
        brandRow.addView(brand);
        TextView persona = text("PERSONA", 11, 0xCCFFFFFF, true);
        persona.setLetterSpacing(0.28f);
        persona.setPadding(dp(10), dp(5), 0, 0);
        brandRow.addView(persona);
        brandRow.addView(new View(this), new LinearLayout.LayoutParams(
                0, 1, 1));
        brandRow.addView(homeIconBtn("search",
                en() ? "Search accounts" : "搜索账号",
                v -> showHomeFilterSheet(true)));
        brandRow.addView(homeIconBtn("filter",
                en() ? "Filter & sort" : "筛选与排序",
                v -> showHomeFilterSheet(false)));
        FrameLayout menuWrap = new FrameLayout(this);
        Button homeMenu = new Button(this);
        homeMenu.setText("⋯");
        homeMenu.setAllCaps(false);
        homeMenu.setTextColor(Color.WHITE);
        homeMenu.setTextSize(22);
        homeMenu.setBackgroundColor(Color.TRANSPARENT);
        homeMenu.setMinWidth(0);
        homeMenu.setMinimumWidth(0);
        homeMenu.setPadding(dp(10), dp(2), dp(8), dp(2));
        homeMenu.setOnClickListener(v -> showMenu());
        menuWrap.addView(homeMenu);
        homeUpdateDot = new View(this);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(0xFFE5484D);
        homeUpdateDot.setBackground(dotBg);
        FrameLayout.LayoutParams dotLp = new FrameLayout.LayoutParams(
                dp(9), dp(9), Gravity.TOP | Gravity.END);
        dotLp.setMargins(0, dp(4), dp(2), 0);
        menuWrap.addView(homeUpdateDot, dotLp);
        brandRow.addView(menuWrap);
        refreshUpdateDot();
        homeHead.addView(brandRow);
        homeSubtitle = text("", 12, Color.WHITE, true);
        homeSubtitle.setPadding(0, dp(4), 0, 0);
        homeHead.addView(homeSubtitle);

        LinearLayout quickBar = new LinearLayout(this);
        quickBar.setOrientation(LinearLayout.HORIZONTAL);
        quickBar.setGravity(Gravity.CENTER_VERTICAL);
        quickBar.setPadding(0, dp(8), 0, 0);
        homeAutoApprovePill = text("", 11, Color.WHITE, true);
        homeAutoApprovePill.setPadding(dp(11), dp(5), dp(11), dp(5));
        homeAutoApprovePill.setOnClickListener(v -> {
            store.approvalAutoClick = !store.approvalAutoClick;
            store.save();
            refreshAutoApprovePill();
            refreshHome();
            toast(store.approvalAutoClick
                    ? (en() ? "Muse auto-allow ON (no manual tap needed)"
                            : "已开启 Muse 自动审批（无需手动点允许）")
                    : (en() ? "Muse auto-allow OFF (alerts only)"
                            : "已关闭 Muse 自动审批（改为仅提醒）"));
        });
        quickBar.addView(homeAutoApprovePill);
        TextView apprRulesBtn = text(en() ? "⚙ Rules / Log" : "⚙ 规则/日志",
                11, 0xEEFFFFFF, true);
        apprRulesBtn.setPadding(dp(10), dp(5), dp(10), dp(5));
        GradientDrawable rulesBg = new GradientDrawable();
        rulesBg.setColor(0x26FFFFFF);
        rulesBg.setCornerRadius(dp(999));
        apprRulesBtn.setBackground(rulesBg);
        LinearLayout.LayoutParams rulesLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        rulesLp.setMargins(dp(8), 0, 0, 0);
        apprRulesBtn.setLayoutParams(rulesLp);
        apprRulesBtn.setOnClickListener(v -> showApprovalSettings());
        quickBar.addView(apprRulesBtn);
        homeHead.addView(quickBar);
        refreshAutoApprovePill();

        homePage.addView(homeHead);

        // Active-filter hint (only when filtering) + pool-health hint
        // (only when nodes are unreachable / being checked).
        homeFilterHint = text("", 11, cAccent(), false);
        homeFilterHint.setPadding(dp(18), dp(7), dp(18), 0);
        homeFilterHint.setVisibility(View.GONE);
        homeFilterHint.setOnClickListener(v -> {
            homeQuery = "";
            accountPlatformFilter = "全部";
            accountGroupFilter = null;
            refreshHome();
        });
        homePage.addView(homeFilterHint);
        homePoolHint = text("", 11, 0xFFE5484D, false);
        homePoolHint.setPadding(dp(18), dp(5), dp(18), 0);
        homePoolHint.setVisibility(View.GONE);
        homePoolHint.setOnClickListener(v -> showProxyPool());
        homePage.addView(homePoolHint);

        ScrollView homeScroll = new ScrollView(this);
        homeCards = new LinearLayout(this);
        homeCards.setOrientation(LinearLayout.VERTICAL);
        homeCards.setPadding(0, 0, 0, dp(96));
        homeScroll.addView(homeCards);
        homePage.addView(homeScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(homePage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        Button fab = new Button(this);
        fab.setText(t("new_account_fab"));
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
        applyWindowColors();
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
                new int[]{(cBrand1() & 0x00FFFFFF) | 0xE6000000,
                        (cBrand2() & 0x00FFFFFF) | 0xE6000000,
                        (cBrand3() & 0x00FFFFFF) | 0xE6000000});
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
        col.setPadding(dp(10), 0, 0, 0);
        col.addView(text(current == null ? "" : current.name, 17,
                Color.WHITE, true));
        col.addView(text(current == null ? "" : current.platformTag + " · "
                + current.timezone + " · " + proxyLabel(current),
                12, 0xE6FFFFFF, false));
        headRow.addView(col, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (current != null && current.approvalPendingAt > 0) {
            headRow.addView(chip(t("pending_approval"), 0xFFE5484D, true));
        }
        head.addView(headRow);
        if (current != null && AccountLogic.showQuota(current)) {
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
                    ((TextView) v).setTextColor(0xE6FFFFFF);
                }
            }
            LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            qLp.setMargins(0, dp(8), 0, 0);
            q.setLayoutParams(qLp);
            head.addView(q);
        }
        layout.addView(head);

        EditText addr = textField(t("address_hint"),
                webView == null || webView.getUrl() == null
                        ? "" : webView.getUrl());
        addr.setBackground(rounded(cTile(), cBorder(), 999));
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

        // alerts first (broadcast / approval / auto-approve quick toggle), as tinted cards
        if (current != null && (AccountLogic.isMuseAccount(current)
                || !AccountLogic.normalizeAutoApprove(current.autoApprove).isEmpty())) {
            boolean eff = AccountLogic.effectiveAutoApprove(
                    current, store.approvalAutoClick);
            layout.addView(alertCard("sparkle",
                    eff ? 0xFF1F9D63 : cAccent(),
                    eff ? (en() ? "Muse auto-allow: ON" : "⚡ Muse 自动允许：已开启")
                        : (en() ? "Muse auto-allow: OFF" : "🛡 Muse 自动允许：已关闭"),
                    eff ? (en() ? "Tap to switch this account to manual alerts"
                                : "点此关闭当前账号自动允许（改为仅提醒）")
                        : (en() ? "Tap to enable automatic Allow clicks for this account"
                                : "点此为当前账号开启全自动点允许"),
                    () -> {
                        current.autoApprove = eff ? "off" : "on";
                        current.touch();
                        store.save();
                        if (dlg[0] != null) dlg[0].dismiss();
                        toast(eff
                                ? (en() ? "Auto-allow OFF for " + current.name
                                        : "已关闭「" + current.name + "」自动允许")
                                : (en() ? "Auto-allow ON for " + current.name
                                        : "已开启「" + current.name + "」自动允许"));
                    }));
        }
        int pending = 0;
        for (Env e : store.envs) if (e.approvalPendingAt > 0) pending++;
        if (pending > 0) {
            final int fp = pending;
            layout.addView(alertCard("alert", 0xFFE5484D,
                    tf("approval_pending_n", fp), t("approval_tap_manual"), () -> {
                        if (dlg[0] != null) dlg[0].dismiss();
                        jumpToPendingApproval();
                    }));
        }
        if (broadcastQueue != null && broadcastIdx < broadcastQueue.size()) {
            layout.addView(alertCard("chat", cAccent(),
                    t("broadcasting"), t("broadcast_next_hint"), () -> {
                        if (dlg[0] != null) dlg[0].dismiss();
                        broadcastNext();
                    }));
        }

        layout.addView(gridLabel(t("browse")));
        LinearLayout grid1 = new LinearLayout(this);
        grid1.setOrientation(LinearLayout.HORIZONTAL);
        grid1.addView(iconTile("back", t("back"), () -> {
            if (webView != null && webView.canGoBack()) webView.goBack();
            if (dlg[0] != null) dlg[0].dismiss();
        }));
        grid1.addView(iconTile("forward", t("forward"), () -> {
            if (webView != null && webView.canGoForward()) webView.goForward();
            if (dlg[0] != null) dlg[0].dismiss();
        }));
        grid1.addView(iconTile("refresh", t("refresh"), () -> {
            if (webView != null) webView.reload();
            if (dlg[0] != null) dlg[0].dismiss();
        }));
        grid1.addView(iconTile("home", t("account_home"), () -> {
            if (dlg[0] != null) dlg[0].dismiss();
            if (current != null) {
                openAccountHome(current);
            }
        }));
        layout.addView(grid1);

        layout.addView(gridLabel(t("accounts_tools")));
        // All tool tiles share the same grid card (78dp, centred icon +
        // label), quota diagnostics included; rows of four, the last row
        // padded with invisible spacers so tiles keep the same size.
        List<LinearLayout> toolTiles = new ArrayList<>();
        toolTiles.add(iconTile("layers", t("accounts"), () -> {
            if (dlg[0] != null) dlg[0].dismiss();
            showEnvManager();
        }));
        toolTiles.add(iconTile("switch", t("switch_account_tile"), () -> {
            if (dlg[0] != null) dlg[0].dismiss();
            showAccountDrawer();
        }));
        toolTiles.add(iconTile("chat", t("groups"), () -> {
            if (dlg[0] != null) dlg[0].dismiss();
            showGroups();
        }));
        toolTiles.add(iconTile("gauge", t("quota_board"), () -> {
            if (dlg[0] != null) dlg[0].dismiss();
            showQuotaBoard();
        }));
        toolTiles.add(iconTile("shield", t("selfcheck"), () -> {
            loadUrl(SelfCheck.URL);
            if (dlg[0] != null) dlg[0].dismiss();
        }));
        toolTiles.add(iconTile("bookmark", t("bookmarks"), () -> {
            if (dlg[0] != null) dlg[0].dismiss();
            showBookmarks();
        }));
        if (current == null || AccountLogic.showQuota(current)) {
            toolTiles.add(iconTile("sparkle", t("refresh_quota"), () -> {
                if (dlg[0] != null) dlg[0].dismiss();
                if (current != null) manualQuotaRefresh(current);
            }));
        }
        toolTiles.add(iconTile("gauge", t("quota_diag"), () -> {
            if (dlg[0] != null) dlg[0].dismiss();
            showQuotaDiag();
        }));
        toolTiles.add(iconTile("dots", t("more_menu"), () -> {
            if (dlg[0] != null) dlg[0].dismiss();
            showMenu();
        }));
        for (int r = 0; r < toolTiles.size(); r += 4) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < 4; c++) {
                if (r + c < toolTiles.size()) {
                    row.addView(toolTiles.get(r + c));
                } else {
                    View spacer = new View(this);
                    LinearLayout.LayoutParams spLp =
                            new LinearLayout.LayoutParams(0, dp(78), 1);
                    spLp.setMargins(dp(4), dp(4), dp(4), dp(4));
                    spacer.setLayoutParams(spLp);
                    row.addView(spacer);
                }
            }
            layout.addView(row);
        }

        dlg[0] = sheetDialog(layout);
        dlg[0].show();
    }

    private TextView gridLabel(String t) {
        TextView v = text(t, 11, cMuted(), true);
        v.setLetterSpacing(0.12f);
        v.setPadding(dp(6), dp(16), 0, dp(4));
        return v;
    }

    private LinearLayout iconTile(String icon, String label, Runnable action) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER);
        tile.setPadding(dp(4), dp(10), dp(4), dp(9));
        tile.setBackground(rippleBg(cTile(), cBorder(), 18));
        tile.addView(iconBadge(icon, cAccent()));
        TextView lt = text(label, 12, cText(), false);
        lt.setGravity(Gravity.CENTER);
        lt.setSingleLine(true);
        lt.setEllipsize(android.text.TextUtils.TruncateAt.END);
        // Explicit wrap-content params: without them a vertical
        // LinearLayout gives the label MATCH_PARENT width and the text
        // hugs the left edge while the icon stays centred (looked crooked).
        LinearLayout.LayoutParams ltLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        ltLp.gravity = Gravity.CENTER_HORIZONTAL;
        ltLp.setMargins(0, dp(6), 0, 0);
        tile.addView(lt, ltLp);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, dp(78), 1);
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
    /** Round translucent icon button on the home banner. */
    private FrameLayout homeIconBtn(String icon, String desc,
                                    View.OnClickListener l) {
        FrameLayout f = new FrameLayout(this);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(0x33FFFFFF);
        f.setBackground(g);
        f.setContentDescription(desc);
        IconView iv = new IconView(icon, Color.WHITE, 20);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(20), dp(20));
        lp.gravity = Gravity.CENTER;
        f.addView(iv, lp);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(dp(38), dp(38));
        flp.setMargins(dp(4), 0, 0, 0);
        f.setLayoutParams(flp);
        f.setOnClickListener(l);
        return f;
    }

    private boolean homeFilterActive() {
        return !homeQuery.trim().isEmpty()
                || !"全部".equals(accountPlatformFilter)
                || accountGroupFilter != null;
    }

    private String homeFilterSummary() {
        java.util.List<String> parts = new ArrayList<>();
        if (!homeQuery.trim().isEmpty()) {
            parts.add((en() ? "Search \u201c" : "搜索「")
                    + homeQuery.trim() + (en() ? "\u201d" : "」"));
        }
        if (!"全部".equals(accountPlatformFilter)) {
            parts.add(("其他".equals(accountPlatformFilter) && en()
                    ? "Other" : accountPlatformFilter));
        }
        if (accountGroupFilter != null) {
            parts.add(accountGroupFilter.isEmpty()
                    ? t("ungrouped") : accountGroupFilter);
        }
        return String.join(" · ", parts);
    }

    /**
     * Search / platform / group / sort bottom sheet (B 极简首页).
     * Changes apply live to the card list behind the sheet.
     */
    private void showHomeFilterSheet(boolean focusSearch) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(2), dp(4), dp(2), dp(2));
        EditText search = textField(t("search_hint"), homeQuery);
        search.setSingleLine(true);
        search.setSelection(search.getText().length());
        layout.addView(search);
        LinearLayout chipsBox = new LinearLayout(this);
        chipsBox.setOrientation(LinearLayout.VERTICAL);
        layout.addView(chipsBox);
        final Runnable[] rebuild = new Runnable[1];
        rebuild[0] = () -> {
            chipsBox.removeAllViews();
            chipsBox.addView(label(en() ? "Platform" : "平台"));
            chipsBox.addView(chipScroll(platformChips(rebuild[0])));
            Map<String, Integer> groups =
                    AccountLogic.groupCounts(store.envs);
            if (!groups.isEmpty()) {
                chipsBox.addView(label(en() ? "Group" : "分组"));
                chipsBox.addView(chipScroll(groupChips(groups, rebuild[0])));
            }
            chipsBox.addView(label(en() ? "Sort" : "排序"));
            LinearLayout sortRow = new LinearLayout(this);
            sortRow.setOrientation(LinearLayout.HORIZONTAL);
            TextView recent = chip(t("sort_recent"), cAccent(),
                    accountSortMode == AccountLogic.SORT_RECENT);
            recent.setOnClickListener(v -> {
                accountSortMode = AccountLogic.SORT_RECENT;
                refreshHome(); rebuild[0].run();
            });
            TextView byName = chip(t("sort_name"), cAccent(),
                    accountSortMode == AccountLogic.SORT_NAME);
            byName.setOnClickListener(v -> {
                accountSortMode = AccountLogic.SORT_NAME;
                refreshHome(); rebuild[0].run();
            });
            sortRow.addView(recent);
            sortRow.addView(byName);
            chipsBox.addView(sortRow);
        };
        rebuild[0].run();
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence a, int b, int c, int d) {}
            @Override public void onTextChanged(CharSequence a, int b, int c, int d) {}
            @Override public void afterTextChanged(Editable a) {
                homeQuery = a.toString();
                refreshHome();
            }
        });
        showFormSheet(en() ? "Search & filter" : "搜索与筛选",
                en() ? "Applies live to the account list"
                        : "改动实时生效到账号列表",
                layout, false, t("ok"), cAccent(), () -> true,
                en() ? "Clear filters" : "清除筛选", () -> {
                    homeQuery = "";
                    accountPlatformFilter = "全部";
                    accountGroupFilter = null;
                    search.setText("");
                    refreshHome();
                    rebuild[0].run();
                    return false; // keep sheet open
                }, null);
        if (focusSearch) {
            search.requestFocus();
            search.postDelayed(() -> {
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager)
                                getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imm.showSoftInput(search,
                            android.view.inputmethod.InputMethodManager
                                    .SHOW_IMPLICIT);
                }
            }, 250);
        }
    }

    private HorizontalScrollView chipScroll(LinearLayout row) {
        HorizontalScrollView sv = new HorizontalScrollView(this);
        sv.setHorizontalScrollBarEnabled(false);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sv.addView(row, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return sv;
    }

    private LinearLayout platformChips(Runnable rebuild) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(2), dp(6), dp(2));
        for (Map.Entry<String, Integer> en
                : AccountLogic.platformCounts(store.envs).entrySet()) {
            String key = en.getKey();
            String keyLabel = "全部".equals(key)
                    ? (en() ? "All" : "全部")
                    : "其他".equals(key) ? (en() ? "Other" : "其他") : key;
            TextView c = chip(keyLabel + " " + en.getValue(),
                    platformColor(key), key.equals(accountPlatformFilter));
            c.setOnClickListener(v -> {
                accountPlatformFilter = key;
                refreshHome();
                if (rebuild != null) rebuild.run();
            });
            row.addView(c);
        }
        return row;
    }

    private LinearLayout groupChips(Map<String, Integer> groups,
                                    Runnable rebuild) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(2), dp(6), dp(2));
        TextView all = chip(t("all_groups"), cAccent(),
                accountGroupFilter == null);
        all.setOnClickListener(v -> {
            accountGroupFilter = null;
            refreshHome();
            if (rebuild != null) rebuild.run();
        });
        row.addView(all);
        for (Map.Entry<String, Integer> en : groups.entrySet()) {
            TextView c = chip(en.getKey() + " " + en.getValue(),
                    cAccent(), en.getKey().equals(accountGroupFilter));
            c.setOnClickListener(v -> {
                accountGroupFilter = en.getKey();
                refreshHome();
                if (rebuild != null) rebuild.run();
            });
            row.addView(c);
        }
        int ungrouped = 0;
        for (Env e : store.envs) {
            if (e.group == null || e.group.trim().isEmpty()) ungrouped++;
        }
        if (ungrouped > 0) {
            TextView c = chip(t("ungrouped") + " " + ungrouped,
                    cMuted(), "".equals(accountGroupFilter));
            c.setOnClickListener(v -> {
                accountGroupFilter = "";
                refreshHome();
                if (rebuild != null) rebuild.run();
            });
            row.addView(c);
        }
        return row;
    }

    private void refreshHome() {
        if (homeCards == null || store == null) return;
        int low = 0;
        for (Env e : store.envs) if (AccountLogic.quotaLow(e)) low++;
        homeSubtitle.setText(tf("home_subtitle", store.envs.size(),
                poolViews.size(), pool.capacity())
                + (low > 0 ? tf("home_low_quota", low) : "")
                + (multiProfile ? "" : t("home_no_multiprofile")));
        if (homeFilterHint != null) {
            boolean active = homeFilterActive();
            homeFilterHint.setVisibility(active ? View.VISIBLE : View.GONE);
            if (active) {
                homeFilterHint.setText((en() ? "Filtering: " : "筛选中：")
                        + homeFilterSummary()
                        + (en() ? "  ·  tap to clear" : "  ·  点此清除"));
            }
        }
        refreshPoolHint();
        refreshAutoApprovePill();
        homeCards.removeAllViews();
        List<Env> shown = AccountLogic.filterAndSort(store.envs,
                homeQuery, accountPlatformFilter, accountGroupFilter,
                accountSortMode);
        if (shown.isEmpty()) {
            TextView empty = text(t("home_empty"), 14, cMuted(), false);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(32), dp(64), dp(32), dp(32));
            homeCards.addView(empty);
            return;
        }
        for (Env e : shown) homeCards.addView(accountCard(e));
    }

    private void refreshAutoApprovePill() {
        if (homeAutoApprovePill == null || store == null) return;
        boolean on = store.approvalAutoClick;
        int totalCnt = 0;
        for (Integer c : autoApprovedCounts.values()) totalCnt += c;
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(999));
        bg.setColor(on ? 0xE61F9D63 : 0x26FFFFFF);
        if (!on) bg.setStroke(Math.max(1, dp(1)), 0x44FFFFFF);
        homeAutoApprovePill.setBackground(bg);
        homeAutoApprovePill.setText(on
                ? (en() ? "⚡ Muse Auto-Allow: ON"
                        + (totalCnt > 0 ? " (" + totalCnt + ")" : "")
                        : "⚡ Muse 自动审批：已开启"
                        + (totalCnt > 0 ? "（已允许 " + totalCnt + "）" : ""))
                : (en() ? "🛡 Muse Auto-Allow: OFF (tap)"
                        : "🛡 Muse 自动审批：已关闭（点此开启）"));
    }

    /** Pool-health summary line under the banner (tap -> proxy pool). */
    private void refreshPoolHint() {
        if (homePoolHint == null || store == null) return;
        int[] sum = PoolHealth.summary(store.pool.nodes, poolHealth);
        if (sum[1] > 0) {
            homePoolHint.setTextColor(0xFFE5484D);
            homePoolHint.setText(en()
                    ? "⚠ Proxy pool: " + sum[1] + " node(s) unreachable"
                            + (sum[2] > 0 ? ", checking " + sum[2] : "")
                            + " · tap to view"
                    : "⚠ 代理池 " + sum[1] + " 个节点连不上"
                            + (sum[2] > 0 ? "，检测中 " + sum[2] : "")
                            + " · 点此查看");
            homePoolHint.setVisibility(View.VISIBLE);
        } else if (sum[2] > 0) {
            homePoolHint.setTextColor(cMuted());
            homePoolHint.setText(en()
                    ? "Checking proxy pool connectivity… (" + sum[2] + ")"
                    : "正在检测代理池连通性…（" + sum[2] + " 个）");
            homePoolHint.setVisibility(View.VISIBLE);
        } else {
            homePoolHint.setVisibility(View.GONE);
        }
    }

    private void addWrappedChips(LinearLayout parent, List<TextView> chips) {
        if (chips.isEmpty()) return;
        LinearLayout row = null;
        for (int i = 0; i < chips.size(); i++) {
            if (i % 3 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, dp(3), 0, 0);
                parent.addView(row);
            }
            row.addView(chips.get(i));
        }
    }

    private View accountCard(Env e) {
        LinearLayout card = cardLayout();
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(avatarView(e, 38));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(12), 0, 0, 0);
        LinearLayout nameRow = new LinearLayout(this);
        nameRow.setOrientation(LinearLayout.HORIZONTAL);
        nameRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = text(e.name, 15, cText(), true);
        name.setSingleLine(true);
        nameRow.addView(name);
        if (e.pinned) nameRow.addView(chip(t("pinned"), cAccent(), false));
        col.addView(nameRow);
        List<TextView> tagChips = new ArrayList<>();
        if (e.platformTag != null && !e.platformTag.isEmpty()) {
            tagChips.add(chip(e.platformTag,
                    platformColor(e.platformTag), true));
        }
        boolean online = poolViews.containsKey(e.uuid);
        tagChips.add(chip(t(e == current ? "current"
                : online ? "online" : "offline"),
                online ? 0xFF2E9E5B : cMuted(), false));
        if (e.group != null && !e.group.trim().isEmpty()) {
            tagChips.add(chip(e.group.trim(), cAccent(), false));
        }
        boolean autoEff = store != null && AccountLogic.effectiveAutoApprove(
                e, store.approvalAutoClick);
        if (autoEff) {
            Integer cnt = autoApprovedCounts.get(e.uuid);
            String lbl = t("auto_approve_badge")
                    + (cnt != null && cnt > 0 ? " · " + cnt : "");
            tagChips.add(chip(lbl, 0xFF1F9D63, false));
        } else if ("off".equals(AccountLogic.normalizeAutoApprove(e.autoApprove))) {
            tagChips.add(chip(t("manual_approve_badge"), cMuted(), false));
        }
        if (e.approvalPendingAt > 0) {
            tagChips.add(chip(t("pending_approval"), 0xFFD64545, true));
        }
        addWrappedChips(col, tagChips);
        if (e.note != null && !e.note.trim().isEmpty()) {
            TextView noteView = text(e.note.trim(), 11, cMuted(), false);
            noteView.setSingleLine(true);
            noteView.setEllipsize(android.text.TextUtils.TruncateAt.END);
            noteView.setPadding(0, dp(3), 0, 0);
            col.addView(noteView);
        }
        row.addView(col, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        card.addView(row);

        if (AccountLogic.showQuota(e)) {
            LinearLayout qBox = quotaBarView(e, true);
            LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            qLp.setMargins(0, dp(12), 0, 0);
            qBox.setLayoutParams(qLp);
            card.addView(qBox);
        }
        TextView meta = text("◷ " + e.timezone + "   文 " + e.language
                + "   ⤴ " + proxyLabel(e)
                + "", 
                11, cMuted(), false);
        meta.setSingleLine(true);
        meta.setEllipsize(android.text.TextUtils.TruncateAt.END);
        meta.setPadding(0, dp(5), 0, 0);
        card.addView(meta);
        PoolHealth.Entry boundHealth =
                PoolHealth.forAccountLink(e.proxyLink, poolHealth);
        if (boundHealth != null
                && boundHealth.status == PoolHealth.FAIL) {
            TextView warn = text(en()
                    ? "⚠ Bound proxy node unreachable (pool check)"
                    : "⚠ 绑定的代理节点连不上（代理池检测）",
                    11, 0xFFE5484D, false);
            warn.setSingleLine(true);
            warn.setEllipsize(android.text.TextUtils.TruncateAt.END);
            warn.setPadding(0, dp(3), 0, 0);
            card.addView(warn);
        }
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

    /** Bottom-sheet account switcher from the browser top bar. */
    private void showAccountDrawer() {
        LinearLayout cards = new LinearLayout(this);
        cards.setOrientation(LinearLayout.VERTICAL);
        cards.setPadding(0, dp(6), 0, dp(6));
        final List<Env> ordered = AccountLogic.filterAndSort(
                store.envs, "", "全部", accountSortMode);
        final SheetForm[] form = new SheetForm[1];
        for (Env e : ordered) {
            View card = accountCard(e);
            // cards carry 16dp side margins; tighten inside the sheet
            LinearLayout.LayoutParams lp =
                    (LinearLayout.LayoutParams) card.getLayoutParams();
            if (lp != null) lp.setMargins(0, dp(5), 0, dp(5));
            card.setOnClickListener(v -> {
                if (form[0] != null) form[0].dialog.dismiss();
                showHome(false);
                if (e != current) openAccount(e);
                updateChrome();
            });
            cards.addView(card);
        }
        form[0] = showFormSheet(t("switch_account"),
                tf("home_subtitle", store.envs.size(),
                        poolViews.size(), pool.capacity()),
                cards, true, t("account_home"), cAccent(),
                () -> { showHome(true); return true; },
                null, null, t("close"));
    }

    private void updateChrome() {
        if (current == null) return;
        if (topTitle != null) {
            topTitle.setText(current.name);
            String platform = current.platformTag == null
                    || current.platformTag.isEmpty()
                    ? "" : current.platformTag + " · ";
            topSubtitle.setText(platform + t(poolViews.containsKey(current.uuid)
                    ? "online" : "offline") + " · " + current.timezone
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
        // User explicitly switching accounts ends any auth freeze for
        // the previous account (its flow is abandoned/paused by hand).
        if (authFreezeUuid != null && !authFreezeUuid.equals(env.uuid)) {
            authFreezeUuid = null;
        }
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
                if (other == null || authFrozen()
                        || !AccountLogic.canRunInBackground(other, env)) {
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

        // First-ever open of a brand-new environment: force the egress
        // to be (re)prepared and re-applied before the first page loads,
        // exactly like edit-save does (destroy + appliedProxyKey=null +
        // force reload). Reusing the previous account's still-running
        // proxy instance just because the key matches meant the new
        // account's first signup attempt shared the previous account's
        // live egress session; only after an edit-save (which restarts
        // the proxy) did submit succeed.
        boolean firstOpen = fresh
                && (env.lastUrl == null || env.lastUrl.isEmpty());
        if (firstOpen) appliedProxyKey = null;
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
            toast(en() ? "\u201c" + env.name + "\u201d has no home page yet; set platform or home URL in Edit" : "「" + env.name + "」还没设置账号首页，请在编辑里填平台或首页网址");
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
                toast((en() ? "Failed to set environment profile: " : "设置环境 Profile 失败：") + e.getMessage());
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
                    toast((en() ? "Cannot open link: " : "无法打开链接：") + url);
                }
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                if (SelfCheck.URL.equals(req.getUrl().toString())) {
                    String html = SelfCheck.html(env, multiProfile,
                            SingBoxManager.FLAVOR + " · " + SingBoxManager.version(),
                            realWebViewChromeVersion(), uiLang, night(),
                            cAccent(), realAndroidVersion());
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
                if (view == webView) refreshAuthFreeze();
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
                    // Never FORCE a quota fetch on page finish: on a
                    // brand-new account quotaUpdatedAt==0 made this a
                    // forced hidden-WebView load of muse.ai in the same
                    // profile, in parallel with the Meta signup flow,
                    // which disturbed the signup session (submit failed
                    // until an edit-save reload, by when the attempt was
                    // throttled). Automatic fetch respects the normal
                    // throttle/backoff and the auth-flow gate; after
                    // signup completes and lands on the chat page, the
                    // next page-finish triggers it normally.
                    if (!AccountLogic.isAuthFlowUrl(url)) {
                        quotaHandler.postDelayed(() -> maybeAutoQuota(env,
                                false, "页面加载完成"), 2500);
                    }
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
                toast((en() ? "SSL certificate error, blocked: " : "SSL 证书错误，已拦截：") + error.getUrl());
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
            toast(en() ? "Download link copied (no built-in downloader, to save storage)" : "下载链接已复制（v0.1 不内置下载，避免占用存储）");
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
        toast((en() ? "Proxy failed: " : "代理失败：") + error);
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
                String config = NodeParser.buildConfig(outbound, port,
                        new java.io.File(getFilesDir(), "sing-box-main.db")
                                .getAbsolutePath());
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
            if (rule != null) toast(en() ? "Warning: WebView lacks ProxyController; proxy may not apply" : "警告：本机 WebView 不支持 ProxyController，代理可能不生效");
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
    private String accountGroupFilter = null; // null=全部分组, ""=未分组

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
        if (AccountLogic.showQuota(e)) {
            sb.append("\n").append(AccountLogic.quotaSummary(e));
        }
        if (e.lastActiveAt > 0) {
            sb.append(" · 最近活跃 ").append(new java.text.SimpleDateFormat(
                    "MM-dd HH:mm", java.util.Locale.ROOT)
                    .format(new java.util.Date(e.lastActiveAt)));
        }
        return sb.toString();
    }

    private String proxyLabel(Env e) {
        if ("none".equals(e.proxyType)) return t("direct");
        if ("node".equals(e.proxyType)) return t("node");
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
                ? t("custom_platform") : e.platformTag) + " · " + e.timezone
                + " · " + proxyLabel(e), 11, cMuted(), false));
        hRow.addView(hCol);
        header.addView(hRow);
        if (AccountLogic.showQuota(e)) {
            LinearLayout q = quotaBarView(e, true);
            LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            qLp.setMargins(0, dp(10), 0, 0);
            q.setLayoutParams(qLp);
            header.addView(q);
        }

        List<MenuGroup> groups = new ArrayList<>();
        MenuGroup actions = new MenuGroup(t("account_actions"))
                .add("home", t("open_account_home"),
                        AccountLogic.effectiveHomeUrl(e).isEmpty()
                                ? t("no_home_yet") : AccountLogic.effectiveHomeUrl(e),
                        () -> openAccountHome(e))
                .add("edit", t("edit_account"), t("edit_account_sub"),
                        () -> showEditEnv(e));
        if (AccountLogic.showQuota(e)) {
            actions.add("gauge", t("quota_entry"),
                    t(AccountLogic.isMuseAccount(e)
                            ? "quota_entry_muse_sub" : "quota_entry_sub"),
                    () -> showQuotaEdit(e));
        }
        boolean curAuto = AccountLogic.effectiveAutoApprove(
                e, store.approvalAutoClick);
        groups.add(actions
                .addBadge("sparkle",
                        curAuto ? (en() ? "Turn off auto-allow"
                                        : "关闭此账号自动审批")
                                : (en() ? "Turn on auto-allow"
                                        : "开启此账号自动审批"),
                        en() ? "Auto-click Allow on Muse approval cards"
                             : "Muse 出现审批卡时自动点击允许",
                        curAuto ? t("enabled") : t("disabled"), () -> {
                            e.autoApprove = curAuto ? "off" : "on";
                            e.touch();
                            store.save();
                            toast(curAuto
                                    ? (en() ? "Auto-allow OFF for " + e.name
                                            : "已关闭「" + e.name + "」自动允许")
                                    : (en() ? "Auto-allow ON for " + e.name
                                            : "已开启「" + e.name + "」自动允许"));
                            showEnvManager();
                        })
                .addBadge("pin", t(e.pinned ? "unpin" : "pinned"),
                        t("pin_sub"),
                        e.pinned ? t("pinned") : null, () -> {
                            e.pinned = !e.pinned;
                            e.touch();
                            store.save();
                            showEnvManager();
                        })
                .add("copy", t("clone_account"), t("clone_sub"), () -> {
                    Env copy = e.copyAsNew(e.name + t("copy_suffix"));
                    store.envs.add(copy);
                    store.save();
                    toast(t("cloned_toast"));
                    showEnvManager();
                })
                .add("import", t("cookie_import_btn"), t("cookie_import_sub"),
                        () -> showCookieImport(e))
                .add("export", t("export_this"), t("export_this_sub"),
                        () -> showExportOptions(Collections.singletonList(e))));
        groups.add(new MenuGroup(t("menu_danger"))
                .addDanger("trash", t("clear_this_data"), t("clear_this_data_sub"),
                        () -> confirmClearEnvData(e))
                .addDanger("alert", t("delete_account"), t("delete_account_sub"),
                        () -> confirmDeleteEnv(e)));
        showMenuSheet(e.name, null, header, groups);
    }

    private void promptNewEnv() {
        String[] platforms = {"Muse", "Gemini", "ChatGPT"};
        PlatformPicker picker = new PlatformPicker(0, null);
        EditText nameInput = textField(t("account_name_hint"),
                tf("account_n", store.envs.size() + 1));
        nameInput.setSelectAllOnFocus(true);
        EditText linkInput = multiField(t("proxy_link_hint"), "", 2, 4);
        linkInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI);
        Button pasteBtn = ghostBtn(t("paste"), v -> {
            ClipboardManager cm = (ClipboardManager)
                    getSystemService(Context.CLIPBOARD_SERVICE);
            CharSequence clip = cm != null && cm.hasPrimaryClip()
                    && cm.getPrimaryClip().getItemCount() > 0
                    ? cm.getPrimaryClip().getItemAt(0).coerceToText(this)
                    : null;
            if (clip == null || clip.toString().trim().isEmpty()) {
                toast(t("clipboard_empty"));
                return;
            }
            linkInput.setText(clip.toString().trim());
            linkInput.setSelection(linkInput.getText().length());
            toast(t("pasted"));
        });
        LinearLayout linkRow = new LinearLayout(this);
        linkRow.setOrientation(LinearLayout.HORIZONTAL);
        linkRow.setGravity(Gravity.CENTER_VERTICAL);
        linkRow.addView(linkInput, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        LinearLayout.LayoutParams pasteLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        pasteLp.setMargins(dp(8), 0, 0, 0);
        pasteBtn.setLayoutParams(pasteLp);
        linkRow.addView(pasteBtn);

        // ---------- 环境要素（创建时定型，首次打开前生效） ----------
        Spinner regionSpinner = new Spinner(this);
        String[] regionLabels = new String[Env.REGION_PRESETS.length + 1];
        regionLabels[0] = t("region_random");
        for (int i = 0; i < Env.REGION_PRESETS.length; i++) {
            regionLabels[i + 1] = Env.REGION_PRESETS[i][1] + " · "
                    + Env.REGION_PRESETS[i][2] + " · " + Env.REGION_PRESETS[i][4];
        }
        regionSpinner.setAdapter(themedAdapter(regionLabels));
        EditText tzInput = textField(t("tz_optional_hint"), "");
        EditText langInput = textField(t("lang_optional_hint"), "");
        TextView warnView = new TextView(this);
        warnView.setTextSize(12);
        warnView.setTextColor(0xFFB26A00);
        warnView.setVisibility(View.GONE);
        Runnable refreshWarning = () -> {
            String w = Env.consistencyWarning(
                    langInput.getText().toString(), tzInput.getText().toString());
            warnView.setText(w == null ? "" : w);
            warnView.setVisibility(w == null ? View.GONE : View.VISIBLE);
        };
        regionSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (pos == 0) return;
                String[] r = Env.REGION_PRESETS[pos - 1];
                langInput.setText(r[2]);
                tzInput.setText(r[4]);
                refreshWarning.run();
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        TextWatcher warnWatcher = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { refreshWarning.run(); }
        };
        tzInput.addTextChangedListener(warnWatcher);
        langInput.addTextChangedListener(warnWatcher);
        EditText noteInput = textField(t("note_optional_hint"), "");
        AutoCompleteTextView groupInput = groupInput("");
        EditText cookieInput = multiField(t("cookie_import_hint"), "", 2, 5);
        EditText cookieDomainInput = textField(t("cookie_domain_hint"), "");
        Spinner deviceSpinner = new Spinner(this);
        String[] deviceLabels = new String[Env.deviceTemplateLabels().length + 1];
        deviceLabels[0] = t("device_random");
        System.arraycopy(Env.deviceTemplateLabels(), 0, deviceLabels, 1,
                deviceLabels.length - 1);
        deviceSpinner.setAdapter(themedAdapter(deviceLabels));

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(2), dp(4), dp(2), dp(2));
        layout.addView(label(t("platform")));
        layout.addView(picker.view);
        layout.addView(tipText(en()
                ? "Muse / Gemini / ChatGPT show quota; pick Custom for "
                        + "Outlook, Gmail and other non-AI accounts (no quota)."
                : "Muse / Gemini / ChatGPT 显示额度；Outlook、Gmail 等"
                        + "非 AI 账号选「自定义」，不显示额度。"));
        Spinner quotaDisplaySpinner = quotaDisplaySpinner("");
        layout.addView(label(en() ? "Show quota" : "显示额度"));
        layout.addView(quotaDisplaySpinner);
        Spinner autoApproveSp = autoApproveSpinner("");
        layout.addView(label(en() ? "Muse auto-allow" : "Muse 自动审批（自动点允许）"));
        layout.addView(autoApproveSp);
        layout.addView(label(t("name")));
        layout.addView(nameInput);
        layout.addView(label(t("group_label")));
        layout.addView(groupInput);
        layout.addView(label(t("note_label")));
        layout.addView(noteInput);
        layout.addView(label(t("env_choices")));
        layout.addView(styledSpinner(regionSpinner));
        layout.addView(tzInput);
        layout.addView(langInput);
        layout.addView(warnView);
        layout.addView(styledSpinner(deviceSpinner));
        layout.addView(tipText(t("env_choices_tip")));
        layout.addView(label(t("proxy_node_optional")));
        layout.addView(linkRow);
        layout.addView(tipText(t("proxy_formats")));
        layout.addView(btn(en() ? "📡 Pick from proxy pool" : "📡 从代理池选择",
                v -> showPoolPicker(node -> {
                    linkInput.setText(node.link);
                    linkInput.setSelection(linkInput.getText().length());
                })));
        layout.addView(proxyTestView(() -> {
            String link = linkInput.getText().toString().trim();
            Env probe = new Env(); // empty link: proxyType stays "none" = direct
            if (!link.isEmpty()) applyLinkToEnv(probe, link);
            return probe;
        }, idx -> regionSpinner.setSelection(idx + 1),
                () -> new String[]{tzInput.getText().toString(),
                        langInput.getText().toString()}, true,
                () -> new String[]{
                        picker.selected < 3 ? platforms[picker.selected] : "",
                        picker.selected < 3
                                ? AccountLogic.PLATFORM_PRESETS[picker.selected][1]
                                : "",
                        nameInput.getText().toString()}));
        layout.addView(label(t("cookie_import_optional")));
        layout.addView(cookieInput);
        layout.addView(cookieDomainInput);
        layout.addView(tipText(t("cookie_import_tip")));
        layout.addView(tipText(t("new_account_tip")));

        // open=true: 创建并打开；open=false: 仅创建，停留在账号列表，
        // 让用户先配好代理/要素再首次打开（要素创建时已定型）。
        SheetAction createAndOpen = () -> createNewAccount(
                platforms, picker, nameInput, linkInput, regionSpinner,
                tzInput, langInput, deviceSpinner, noteInput, groupInput,
                cookieInput, cookieDomainInput, quotaDisplaySpinner,
                autoApproveSp, true);
        SheetAction createOnly = () -> createNewAccount(
                platforms, picker, nameInput, linkInput, regionSpinner,
                tzInput, langInput, deviceSpinner, noteInput, groupInput,
                cookieInput, cookieDomainInput, quotaDisplaySpinner,
                autoApproveSp, false);
        showFormSheet(t("new_account_title"), t("new_account_sub"),
                layout, true, t("create_open"), cAccent(), createAndOpen,
                t("create_only"), createOnly, t("cancel"));
    }

    /**
     * Create the account from the new-account sheet. Environment choices
     * are fixed here, before any page opens. open=false keeps the user on
     * the account list. Returns false to keep the sheet open on bad input.
     */
    private boolean createNewAccount(String[] platforms, PlatformPicker picker,
                                     EditText nameInput, EditText linkInput,
                                     Spinner regionSpinner, EditText tzInput,
                                     EditText langInput, Spinner deviceSpinner,
                                     EditText noteInput,
                                     AutoCompleteTextView groupInput,
                                     EditText cookieInput,
                                     EditText cookieDomainInput,
                                     Spinner quotaDisplaySpinner,
                                     Spinner autoApproveSp,
                                     boolean open) {
        String name = nameInput.getText().toString().trim();
        Env e = Env.createRandom(name.isEmpty()
                ? t("unnamed_account") : name);
        String err = e.applyCreateChoices(
                regionSpinner.getSelectedItemPosition() - 1,
                tzInput.getText().toString(),
                langInput.getText().toString(),
                deviceSpinner.getSelectedItemPosition() - 1);
        if (err != null) {
            toast(en() ? "Invalid timezone/language; check the format" : err);
            return false;
        }
        alignToRealWebView(e);
        // Region left on "random" + no manual tz/language: don't ship a
        // random timezone/language that contradicts the egress IP (a
        // signup-rejection signal the user then had to fix via edit).
        // Node link naming its country -> that preset; direct (no
        // proxy) -> the real device timezone/language, consistent
        // with the direct IP and the unchangeable Accept-Language
        // request header. Explicit user choices are never overridden.
        if (regionSpinner.getSelectedItemPosition() == 0
                && tzInput.getText().toString().trim().isEmpty()
                && langInput.getText().toString().trim().isEmpty()) {
            String linkText = linkInput.getText().toString().trim();
            int hint = Env.regionPresetForLinkHint(linkText);
            if (hint >= 0) {
                e.applyRegionPreset(hint);
            } else if (linkText.isEmpty()) {
                String devTz = java.util.TimeZone.getDefault().getID();
                String devLang = java.util.Locale.getDefault()
                        .toLanguageTag();
                if (Env.isValidTimezone(devTz)) e.timezone = devTz;
                if (Env.isValidLanguage(devLang)) {
                    e.language = devLang;
                    e.languages = Env.languagesFor(devLang);
                }
                e.touch();
            }
        }
        int pos = picker.selected;
        if (pos < 3) {
            AccountLogic.applyPlatformPreset(e, platforms[pos]);
        } else {
            e.platformTag = "";
            e.homeUrl = "";
        }
        e.note = noteInput.getText().toString().trim();
        e.group = groupInput.getText().toString().trim();
        e.quotaDisplay = quotaDisplayValue(quotaDisplaySpinner);
        e.autoApprove = autoApproveValue(autoApproveSp);
        String link = linkInput.getText().toString().trim();
        String linkDesc = link.isEmpty() ? null : applyLinkToEnv(e, link);
        // Validate cookies before creating so bad input keeps the sheet open.
        java.util.List<CookieImport.Item> cookies = null;
        String cookieText = cookieInput.getText().toString().trim();
        if (!cookieText.isEmpty()) {
            try {
                cookies = CookieImport.parse(cookieText,
                        cookieDomainOrDefault(e, cookieDomainInput));
            } catch (IllegalArgumentException ex) {
                toast(ex.getMessage());
                return false;
            }
        }
        store.envs.add(e);
        store.save();
        if (cookies != null) {
            int n = writeImportedCookies(e, cookies);
            toast(tf("cookie_imported_toast", n));
        }
        if (linkDesc != null) toast(linkDesc);
        if (open) {
            showHome(false);
            switchToEnv(e, AccountLogic.effectiveHomeUrl(e).isEmpty()
                    ? SelfCheck.URL
                    : AccountLogic.effectiveHomeUrl(e));
        } else {
            toast(tf("created_only_toast", e.name));
            showHome(true);
        }
        return true;
    }

    /** Group field: free text with existing groups as suggestions. */
    private AutoCompleteTextView groupInput(String value) {
        AutoCompleteTextView v = new AutoCompleteTextView(this);
        v.setHint(t("group_hint"));
        v.setText(value == null ? "" : value);
        v.setSingleLine(true);
        v.setTextSize(14);
        v.setTextColor(cText());
        v.setHintTextColor(cMuted());
        v.setBackground(rounded(cCard(), cBorder(), 14));
        v.setPadding(dp(14), dp(11), dp(14), dp(11));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(2), 0, dp(2));
        v.setLayoutParams(lp);
        String[] groups = AccountLogic.groupCounts(store.envs)
                .keySet().toArray(new String[0]);
        v.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_dropdown_item_1line, groups));
        v.setThreshold(0);
        v.setOnFocusChangeListener((view, hasFocus) -> {
            if (hasFocus && groups.length > 0) v.showDropDown();
        });
        v.setOnClickListener(view -> {
            if (groups.length > 0) v.showDropDown();
        });
        return v;
    }

    private String cookieDomainOrDefault(Env e, EditText domainInput) {
        String d = domainInput == null ? ""
                : CookieImport.normalizeDomain(
                        domainInput.getText().toString());
        if (!d.isEmpty()) return d;
        String home = AccountLogic.effectiveHomeUrl(e);
        String host = domainOf(home);
        return host;
    }

    /** Write parsed cookies into the account profile. Returns count. */
    private int writeImportedCookies(Env e,
                                     java.util.List<CookieImport.Item> items) {
        CookieManager cm = cookieManagerFor(e);
        if (cm == null) return 0;
        cm.setAcceptCookie(true);
        int n = 0;
        for (CookieImport.Item it : items) {
            try {
                cm.setCookie(it.url(), it.setCookieHeader());
                String host = it.domain.startsWith(".")
                        ? it.domain.substring(1) : it.domain;
                e.visitedDomains.add(host);
                n++;
            } catch (Exception ignored) {
            }
        }
        cm.flush();
        e.touch();
        store.save();
        return n;
    }

    /** Import cookies into an existing account (叠号-style). */
    private void showCookieImport(Env e) {
        EditText cookieInput = multiField(t("cookie_import_hint"), "", 3, 8);
        EditText domainInput = textField(t("cookie_domain_hint"),
                cookieDomainOrDefault(e, null));
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(2), dp(4), dp(2), dp(2));
        layout.addView(label(t("cookie_import_label")));
        layout.addView(cookieInput);
        layout.addView(label(t("cookie_domain_label")));
        layout.addView(domainInput);
        layout.addView(tipText(t("cookie_import_tip")));
        showFormSheet(tf("cookie_import_title", e.name), null, layout, true,
                t("cookie_import_btn"), cAccent(), () -> {
                    try {
                        java.util.List<CookieImport.Item> items =
                                CookieImport.parse(
                                        cookieInput.getText().toString(),
                                        cookieDomainOrDefault(e, domainInput));
                        int n = writeImportedCookies(e, items);
                        toast(tf("cookie_imported_toast", n));
                        return true;
                    } catch (IllegalArgumentException ex) {
                        toast(ex.getMessage());
                        return false;
                    }
                }, null, null, t("cancel"));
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
        EditText nameInput = textField(en() ? "Name" : "名称", e.name);
        EditText noteInput = textField(en() ? "Note (optional)" : "备注（可选）", e.note);
        AutoCompleteTextView groupInput = groupInput(e.group);
        Button cookieImportBtn = btn(t("cookie_import_btn"),
                v -> showCookieImport(e));

        // ---------- 账号（平台/首页/置顶/额度） ----------
        int presetIdx = 3;
        for (int i = 0; i < AccountLogic.PLATFORM_PRESETS.length; i++) {
            if (AccountLogic.PLATFORM_PRESETS[i][0].equalsIgnoreCase(e.platformTag)) {
                presetIdx = i;
            }
        }
        EditText platformInput = textField(en() ? "Platform tag (e.g. Muse)" : "平台标签（如 Muse）", e.platformTag);
        EditText homeInput = textField(en() ? "Account home URL" : "账号首页 URL", e.homeUrl);
        CheckBox pinnedBox = new CheckBox(this);
        pinnedBox.setText(en() ? "Pinned (first in account list)" : "置顶（账号列表排前面）");
        styledCheck(pinnedBox);
        pinnedBox.setChecked(e.pinned);
        EditText quotaRemInput = decimalField(en() ? "Quota remaining (empty = unset)" : "额度剩余（空=未录入）",
                e.quotaRemaining < 0 ? "" : trimNum(e.quotaRemaining));
        EditText quotaUsedInput = decimalField(en() ? "Quota used (empty = unset)" : "额度已用（空=未录入）",
                e.quotaUsed < 0 ? "" : trimNum(e.quotaUsed));
        EditText quotaTotalInput = decimalField(en() ? "Quota total (empty = unset)" : "额度总额（空=未录入）",
                e.quotaTotal < 0 ? "" : trimNum(e.quotaTotal));
        EditText quotaUnitInput = textField(en() ? "Quota unit (% / tokens / times)" : "额度单位（% / tokens / 次）", e.quotaUnit);
        EditText quotaResetInput = textField(en() ? "Reset time (yyyy-MM-dd HH:mm, optional)" : "重置时间（yyyy-MM-dd HH:mm，可空）",
                e.quotaResetAt > 0 ? new java.text.SimpleDateFormat(
                        "yyyy-MM-dd HH:mm", java.util.Locale.ROOT)
                        .format(new java.util.Date(e.quotaResetAt)) : "");
        EditText quotaNoteInput = textField(en() ? "Quota note" : "额度备注", e.quotaNote);
        EditText quotaUrlInput = textField(en() ? "Quota page URL (for fetching; verify after login)" : "额度页 URL（抓取用，需先登录核对）", e.quotaUrl);
        EditText quotaSelectorInput = textField(en() ? "Extraction CSS selector (optional)" : "提取选择器 CSS（可空）", e.quotaSelector);
        EditText quotaRegexInput = textField(en() ? "Extraction regex (group 1 = number, optional)" : "提取正则（组1=数字，可空）", e.quotaRegex);
        EditText quotaThresholdInput = decimalField(en() ? "Low-quota threshold (empty = off)" : "低额度提醒阈值（空=不提醒）",
                e.quotaThreshold < 0 ? "" : trimNum(e.quotaThreshold));
        TextView quotaHint = tipText("");
        quotaHint.setText(AccountLogic.quotaPageHint(e.platformTag));
        // Quota section only for AI platforms; hidden for custom/other.
        // Inputs keep their values while hidden, so stored quota data
        // survives a switch to custom and back.
        LinearLayout quotaSection = vertical(
                label(en() ? "—— Quota ——" : "—— 额度 ——"),
                label(en() ? "Remaining" : "剩余"), quotaRemInput,
                label(en() ? "Used" : "已用"), quotaUsedInput,
                label(en() ? "Total" : "总额"), quotaTotalInput,
                label(en() ? "Unit" : "单位"), quotaUnitInput,
                label(en() ? "Reset time" : "重置时间"), quotaResetInput,
                label(en() ? "Note" : "备注"), quotaNoteInput,
                label(en() ? "—— Auto-extraction ——" : "—— 自动提取规则 ——"),
                quotaHint,
                label(en() ? "Quota page URL" : "额度页 URL"), quotaUrlInput,
                label(en() ? "Extraction CSS selector" : "提取选择器 CSS"), quotaSelectorInput,
                label(en() ? "Extraction regex" : "提取正则"), quotaRegexInput,
                label(en() ? "Low-quota alert threshold" : "低额度提醒阈值"), quotaThresholdInput);
        quotaSection.setVisibility(AccountLogic.showQuota(e)
                ? View.VISIBLE : View.GONE);
        TextView platformHint = tipText("");
        Spinner quotaDisplaySpinner = quotaDisplaySpinner(e.quotaDisplay);
        Spinner autoApproveSp = autoApproveSpinner(e.autoApprove);
        // Live quota visibility from the form itself: a clearly non-AI
        // home/name (Outlook, Gmail…) hides quota even if the tag still
        // says Muse (create-sheet default), matching showQuota().
        Runnable refreshQuotaVisibility = () -> {
            Env probe = new Env();
            probe.name = nameInput.getText().toString();
            probe.platformTag = platformInput.getText().toString();
            probe.homeUrl = homeInput.getText().toString();
            probe.quotaDisplay = quotaDisplayValue(quotaDisplaySpinner);
            boolean show = AccountLogic.showQuota(probe);
            quotaSection.setVisibility(show ? View.VISIBLE : View.GONE);
            platformHint.setText(!probe.quotaDisplay.isEmpty()
                    ? (en() ? "Manual quota switch on: it wins over the "
                            + "automatic platform rule."
                            : "已手动设置显示额度：以手动为准，不受平台"
                            + "自动判定影响。")
                    : AccountLogic.isClearlyNonAiAccount(probe)
                    ? (en() ? "Non-AI account (mail/productivity): quota "
                            + "hidden, no auto-fetch. Pick Custom to make "
                            + "the platform explicit."
                            : "非 AI 账号（邮箱/办公）：不显示额度、不自动"
                            + "抓取。平台选「自定义」更明确。")
                    : (en() ? "Muse / Gemini / ChatGPT show quota; "
                            + "Custom (Outlook, Gmail, …) hides it."
                            : "Muse / Gemini / ChatGPT 显示额度；自定义"
                            + "（Outlook、Gmail 等）不显示。"));
        };
        PlatformPicker platformPicker = new PlatformPicker(presetIdx, pos -> {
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
            } else {
                // Custom: clear the preset tag (home URL kept), so a
                // leftover "Muse" tag cannot resurrect quota on save.
                platformInput.setText("");
            }
            refreshQuotaVisibility.run();
        });
        TextWatcher quotaVisWatcher = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                refreshQuotaVisibility.run();
            }
        };
        platformInput.addTextChangedListener(quotaVisWatcher);
        homeInput.addTextChangedListener(quotaVisWatcher);
        nameInput.addTextChangedListener(quotaVisWatcher);
        quotaDisplaySpinner.setOnItemSelectedListener(
                new AdapterView.OnItemSelectedListener() {
                    @Override public void onItemSelected(AdapterView<?> p,
                            View v, int pos, long id) {
                        refreshQuotaVisibility.run();
                    }
                    @Override public void onNothingSelected(AdapterView<?> p) {}
                });
        refreshQuotaVisibility.run();

        // ---------- 环境信息（地区/时区/语言/机型/高级） ----------
        Spinner regionSpinner = new Spinner(this);
        String[] regionLabels = new String[Env.REGION_PRESETS.length + 1];
        regionLabels[0] = "地区预设（选择后时区+语言成套套用）";
        for (int i = 0; i < Env.REGION_PRESETS.length; i++) {
            regionLabels[i + 1] = Env.REGION_PRESETS[i][1] + " · "
                    + Env.REGION_PRESETS[i][2] + " · " + Env.REGION_PRESETS[i][4];
        }
        regionSpinner.setAdapter(themedAdapter(regionLabels));

        Spinner tzSpinner = new Spinner(this);
        String[] tzLabels = new String[Env.COMMON_TIMEZONES.length + 1];
        tzLabels[0] = "常用时区（选择后填入下方）";
        System.arraycopy(Env.COMMON_TIMEZONES, 0, tzLabels, 1,
                Env.COMMON_TIMEZONES.length);
        tzSpinner.setAdapter(themedAdapter(tzLabels));
        EditText tzInput = textField(en() ? "Timezone (IANA name, e.g. Asia/Tokyo)" : "时区（IANA 名，如 Asia/Tokyo）", e.timezone);

        Spinner langSpinner = new Spinner(this);
        String[] langLabels = new String[Env.COMMON_LANGUAGES.length + 1];
        langLabels[0] = "常用语言（选择后填入下方）";
        System.arraycopy(Env.COMMON_LANGUAGES, 0, langLabels, 1,
                Env.COMMON_LANGUAGES.length);
        langSpinner.setAdapter(themedAdapter(langLabels));
        EditText langInput = textField(en() ? "Language (e.g. ja-JP)" : "语言（如 ja-JP）", e.language);
        EditText langsInput = textField(en() ? "Languages list (comma-separated)" : "语言列表 languages（逗号分隔）", e.languages);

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
        deviceSpinner.setAdapter(themedAdapter(deviceLabels));

        EditText brandInput = textField(en() ? "Brand" : "品牌 brand", e.brand);
        EditText modelInput = textField(en() ? "Model" : "机型 model", e.model);
        EditText androidVerInput = textField(en() ? "Android version (e.g. 14)" : "安卓版本（如 14）", e.androidVersion);
        EditText chromeVerInput = textField(en() ? "Chrome version" : "Chrome 版本", e.chromeVersion);
        EditText uaInput = multiField(en()
                ? "User-Agent (empty = generated from model)"
                : "User-Agent（留空按机型自动生成）", e.userAgent, 2, 4);
        final String originalUa = e.userAgent;
        EditText screenWInput = numberField(en() ? "Screen width (CSS px)" : "屏幕宽（CSS px）", String.valueOf(e.screenWidth));
        EditText screenHInput = numberField(en() ? "Screen height (CSS px)" : "屏幕高（CSS px）", String.valueOf(e.screenHeight));
        EditText dprInput = decimalField(en() ? "DPR (device pixel ratio)" : "DPR（设备像素比）", trimNum(e.dpr));
        EditText coresInput = numberField(en() ? "CPU cores" : "CPU 核数", String.valueOf(e.hardwareConcurrency));
        EditText memInput = decimalField(en() ? "Memory deviceMemory (GB)" : "内存 deviceMemory（GB）", trimNum(e.deviceMemory));
        EditText webglVendorInput = textField("WebGL vendor", e.webglVendor);
        EditText webglRendererInput = textField("WebGL renderer", e.webglRenderer);
        EditText seedInput = textField(en() ? "Fingerprint seed (integer; changing = new noise fingerprint)" : "指纹种子 seed（整数，改了等于换噪声指纹）",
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
                    if (realChrome == null) { toast(en() ? "Could not detect real WebView version" : "未能检测到真机 WebView 版本"); return; }
                    chromeVerInput.setText(realChrome);
                    Env probe = new Env();
                    probe.model = modelInput.getText().toString().trim().isEmpty()
                            ? e.model : modelInput.getText().toString().trim();
                    probe.androidVersion = androidVerInput.getText().toString().trim();
                    probe.chromeVersion = realChrome;
                    uaInput.setText(probe.buildUserAgent());
                    refreshChromeWarn.run();
                    toast(en() ? "Aligned to Chrome " + realChrome + "; save to apply" : "已对齐为 Chrome " + realChrome + "，保存后生效");
                });

        final String realAndroid = realAndroidVersion();
        TextView androidWarnView = new TextView(this);
        androidWarnView.setTextSize(12);
        androidWarnView.setTextColor(0xFFB26A00);
        Runnable refreshAndroidWarn = () -> {
            int envMajor = Env.androidMajorOf(androidVerInput.getText().toString());
            int realMajor = Env.androidMajorOf(realAndroid);
            boolean mismatch = realMajor > 0 && envMajor > 0 && envMajor != realMajor;
            androidWarnView.setText(mismatch
                    ? "注意：真机是安卓 " + realAndroid + "，环境是安卓 "
                      + androidVerInput.getText().toString().trim()
                      + "。旧安卓版本配新版 Chrome 组合不合理，可能被风控拒绝"
                      + "（实测 Meta 注册因此被拒）。建议一键对齐真机；"
                      + "手动填写的值不会被自动覆盖。"
                    : "");
            androidWarnView.setVisibility(mismatch ? View.VISIBLE : View.GONE);
        };
        androidVerInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { refreshAndroidWarn.run(); }
        });
        refreshAndroidWarn.run();
        Button alignAndroidBtn = btn(
                "一键对齐真机安卓版本"
                        + (realAndroid == null ? "（未能检测）" : "（安卓 " + realAndroid + "）"),
                v -> {
                    if (realAndroid == null) { toast("未能检测到真机安卓版本"); return; }
                    androidVerInput.setText(realAndroid);
                    Env probe = new Env();
                    probe.model = modelInput.getText().toString().trim().isEmpty()
                            ? e.model : modelInput.getText().toString().trim();
                    probe.androidVersion = realAndroid;
                    probe.chromeVersion = chromeVerInput.getText().toString().trim();
                    uaInput.setText(probe.buildUserAgent());
                    refreshAndroidWarn.run();
                    toast("已对齐为安卓 " + realAndroid + "，保存后生效");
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
        typeSpinner.setAdapter(themedAdapter(types));
        for (int i = 0; i < typeValues.length; i++) {
            if (typeValues[i].equals(e.proxyType)) typeSpinner.setSelection(i);
        }
        EditText hostInput = textField(en() ? "Proxy host (HTTP/HTTPS/SOCKS5)" : "代理服务器 host（HTTP/HTTPS/SOCKS5 用）", e.proxyHost);
        EditText portInput = textField(en() ? "Port" : "端口", e.proxyPort > 0 ? String.valueOf(e.proxyPort) : "");
        portInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditText userInput = textField(en() ? "Username (optional)" : "账号（可空）", e.proxyUser);
        EditText passInput = textField(en() ? "Password (optional)" : "密码（可空）", e.proxyPass);
        passInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        EditText linkInput = multiField(en()
                ? "Paste a share link or sing-box outbound JSON"
                : "粘贴分享链接或 sing-box outbound JSON", e.proxyLink, 2, 5);

        LinearLayout layout = vertical(
                label(en() ? "Name" : "名称"), nameInput, label(en() ? "Note" : "备注"), noteInput,
                label(t("group_label")), groupInput, cookieImportBtn,
                label(en() ? "—— Account ——" : "—— 账号 ——"),
                label(en() ? "Platform preset" : "平台预设"), platformPicker.view,
                platformHint,
                label(en() ? "Platform tag" : "平台标签"), platformInput,
                label(en() ? "Account home URL" : "账号首页 URL"), homeInput, pinnedBox,
                label(en() ? "Show quota" : "显示额度"), quotaDisplaySpinner,
                label(en() ? "Muse auto-allow" : "Muse 自动审批（自动点允许）"), autoApproveSp,
                quotaSection,
                label(en() ? "—— Environment ——" : "—— 环境信息 ——"),
                label(en() ? "Region preset" : "地区预设"), styledSpinner(regionSpinner),
                label(en() ? "Timezone" : "时区"), styledSpinner(tzSpinner), tzInput,
                label(en() ? "Language" : "语言"), styledSpinner(langSpinner), langInput, langsInput,
                warnView,
                label("机型模板（当前：" + e.brand + " " + e.model + "）"), styledSpinner(deviceSpinner),
                label(en() ? "—— Advanced (manual) ——" : "—— 高级（手动改） ——"),
                label(en() ? "Brand" : "品牌"), brandInput,
                label(en() ? "Model" : "机型"), modelInput,
                label(en() ? "Android version" : "安卓版本"), androidVerInput,
                androidWarnView, alignAndroidBtn,
                label(en() ? "Chrome version" : "Chrome 版本"), chromeVerInput,
                chromeWarnView, alignChromeBtn,
                label("User-Agent"), uaInput,
                label(en() ? "Screen width" : "屏幕宽"), screenWInput,
                label(en() ? "Screen height" : "屏幕高"), screenHInput,
                label("DPR"), dprInput,
                label(en() ? "CPU cores" : "CPU 核数"), coresInput,
                label(en() ? "Memory GB" : "内存 GB"), memInput,
                label("WebGL vendor"), webglVendorInput,
                label("WebGL renderer"), webglRendererInput,
                label(en() ? "Fingerprint seed" : "指纹种子"), seedInput, reseedBtn,
                label(en() ? "—— Proxy ——" : "—— 代理 ——"),
                label(en() ? "Proxy type" : "代理类型"), styledSpinner(typeSpinner),
                label(en() ? "Proxy host" : "代理主机"), hostInput,
                label(en() ? "Proxy port" : "代理端口"), portInput,
                label(en() ? "Proxy username" : "代理账号"), userInput,
                label(en() ? "Proxy password" : "代理密码"), passInput,
                label(en() ? "Node link / JSON" : "节点链接 / JSON"), linkInput);
        layout.addView(btn(en() ? "📡 Pick from proxy pool" : "📡 从代理池选择",
                v -> showPoolPicker(node -> {
                    Env probe = new Env();
                    applyLinkToEnv(probe, node.link);
                    for (int i = 0; i < typeValues.length; i++) {
                        if (typeValues[i].equals(probe.proxyType)) {
                            typeSpinner.setSelection(i);
                        }
                    }
                    hostInput.setText(probe.proxyHost);
                    portInput.setText(probe.proxyPort > 0
                            ? String.valueOf(probe.proxyPort) : "");
                    userInput.setText(probe.proxyUser);
                    passInput.setText(probe.proxyPass);
                    linkInput.setText(node.link);
                })));
        layout.addView(proxyTestView(() -> {
            Env probe = new Env();
            String link = linkInput.getText().toString().trim();
            String type = typeValues[typeSpinner.getSelectedItemPosition()];
            if ("node".equals(type) || "singbox-json".equals(type)) {
                probe.proxyType = type;
                probe.proxyLink = link;
                probe.proxyHost = hostInput.getText().toString().trim();
                try {
                    probe.proxyPort = Integer.parseInt(
                            portInput.getText().toString().trim());
                } catch (NumberFormatException ex) {
                    probe.proxyPort = 0;
                }
                probe.proxyUser = userInput.getText().toString().trim();
                probe.proxyPass = passInput.getText().toString();
                if (link.isEmpty() && !probe.proxyHost.isEmpty()) {
                    probe.proxyType = "http";
                }
            } else if ("none".equals(type)) {
                // All fields empty = direct: probe the local egress.
                // A pasted link still wins and is probed as a proxy;
                // a filled host (stale field) is probed as HTTP proxy.
                probe.proxyType = "none";
                probe.proxyHost = hostInput.getText().toString().trim();
                try {
                    probe.proxyPort = Integer.parseInt(
                            portInput.getText().toString().trim());
                } catch (NumberFormatException ex) {
                    probe.proxyPort = 0;
                }
                probe.proxyUser = userInput.getText().toString().trim();
                probe.proxyPass = passInput.getText().toString();
                if (!link.isEmpty()) applyLinkToEnv(probe, link);
                else if (!probe.proxyHost.isEmpty()) probe.proxyType = "http";
            } else {
                probe.proxyType = type;
                probe.proxyHost = hostInput.getText().toString().trim();
                try {
                    probe.proxyPort = Integer.parseInt(
                            portInput.getText().toString().trim());
                } catch (NumberFormatException ex) {
                    probe.proxyPort = 0;
                }
                probe.proxyUser = userInput.getText().toString().trim();
                probe.proxyPass = passInput.getText().toString();
                probe.proxyLink = link;
                if (probe.proxyHost.isEmpty() && !link.isEmpty()) {
                    applyLinkToEnv(probe, link);
                }
            }
            return probe;
        }, idx -> regionSpinner.setSelection(idx + 1),
                () -> new String[]{tzInput.getText().toString(),
                        langInput.getText().toString()}, true,
                () -> new String[]{platformInput.getText().toString(),
                        homeInput.getText().toString(),
                        nameInput.getText().toString()}));
        layout.setPadding(dp(2), dp(2), dp(2), dp(8));
        showFormSheet(tf("edit_env_title", e.name), e.summary(),
                layout, true, t("save"), cAccent(), () -> {
            // Validate identity fields first; abort without saving on error.
            String tz = tzInput.getText().toString().trim();
            if (!Env.isValidTimezone(tz)) {
                toast(en() ? "Invalid timezone; enter an IANA name like Asia/Tokyo" : "时区不合法，请输入 IANA 时区名，如 Asia/Tokyo");
                return false;
            }
            String lang = langInput.getText().toString().trim();
            if (!Env.isValidLanguage(lang)) {
                toast(en() ? "Bad language format, e.g. ja-JP / en-US / zh-CN" : "语言格式不对，如 ja-JP / en-US / zh-CN");
                return false;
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
                toast(en() ? "Advanced fields contain non-numbers; check screen/DPR/CPU/memory/seed" : "高级项有非数字内容，请检查屏幕/DPR/CPU/内存/种子");
                return false;
            }
            if (screenW < 100 || screenW > 4000 || screenH < 100 || screenH > 4000
                    || cores < 1 || cores > 32 || dpr < 0.5 || dpr > 5
                    || mem < 0.25 || mem > 64) {
                toast(en() ? "Advanced values out of range (screen 100-4000, DPR 0.5-5, CPU 1-32, memory 0.25-64)" : "高级项数值超出合理范围（屏幕100-4000、DPR 0.5-5、CPU 1-32、内存0.25-64）");
                return false;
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
                toast((en() ? "Bad quota format: " : "额度字段格式不对：") + ex.getMessage());
                return false;
            }
            e.name = nameInput.getText().toString().trim().isEmpty()
                    ? e.name : nameInput.getText().toString().trim();
            e.note = noteInput.getText().toString().trim();
            e.group = groupInput.getText().toString().trim();
            e.platformTag = platformInput.getText().toString().trim();
            e.homeUrl = homeInput.getText().toString().trim();
            e.pinned = pinnedBox.isChecked();
            e.quotaDisplay = quotaDisplayValue(quotaDisplaySpinner);
            e.autoApprove = autoApproveValue(autoApproveSp);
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
            String w = Env.consistencyWarning(e.language, e.timezone);
            toast(w == null ? t("saved") : (en() ? "Saved (note: language/timezone region mismatch)" : "已保存（注意语言/时区地区不一致）"));
            destroyEnvView(e);
            if (e == current) {
                appliedProxyKey = null;
                String restore = AccountLogic.sanitizeLastUrl(e);
                switchToEnv(e, restore.isEmpty() ? SelfCheck.URL : restore,
                        null, true);
            } else updateChrome();
                    return true;
                }, t("test_parse"), () -> {
            String link = linkInput.getText().toString().trim();
            if (link.isEmpty()) { toast(en() ? "Paste a link first" : "请先粘贴链接"); return false; }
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
                    return false;
                }, t("cancel"));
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

    // ------------------------------------------------------------ 测速查 IP
    /** Proxy-only variant (proxy-pool node test: never direct). */
    private LinearLayout proxyTestView(
            java.util.function.Supplier<Env> probeEnv,
            java.util.function.IntConsumer applyRegion,
            java.util.function.Supplier<String[]> currentTzLang) {
        // Proxy-pool node test: no account context, target defaults to
        // Muse but stays switchable in the selector below.
        return proxyTestView(probeEnv, applyRegion, currentTzLang, false,
                () -> new String[]{"", "", ""});
    }

    /**
     * "测速查 IP" block: button + result card. probeEnv builds a throwaway
     * Env from the current form fields (null = nothing to test);
     * applyRegion applies a REGION_PRESETS index to the form;
     * currentTzLang returns {timezone, language} currently chosen.
     * Proxy mode runs through a TEMPORARY local forwarder (own LocalProxy /
     * own SingBoxManager) so the foreground account's egress is untouched,
     * and never falls back to a direct connection. When allowDirect (new /
     * edit account sheets) and the form has no proxy/node, the probe goes
     * direct and measures this device's own egress, labelled as such.
     */
    private LinearLayout proxyTestView(
            java.util.function.Supplier<Env> probeEnv,
            java.util.function.IntConsumer applyRegion,
            java.util.function.Supplier<String[]> currentTzLang,
            boolean allowDirect,
            java.util.function.Supplier<String[]> accountInfo) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams boxLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        boxLp.setMargins(0, dp(8), 0, dp(4));
        box.setLayoutParams(boxLp);
        Button testBtn = btn(t("ip_test"), null);
        testBtn.setTextColor(Color.WHITE);
        testBtn.setBackground(rippleBg(cAccent(), 0, 999));
        LinearLayout resultBox = new LinearLayout(this);
        resultBox.setOrientation(LinearLayout.VERTICAL);
        resultBox.setVisibility(View.GONE);
        // Latency target: auto follows the account platform/home/name
        // (Outlook account -> outlook.live.com, custom -> home host);
        // the user can pin a platform or type a custom domain.
        final String[] targetChoices = {"auto", "Muse", "gemini",
                "chatgpt", "outlook", "custom"};
        Spinner targetSpinner = new Spinner(this);
        targetSpinner.setAdapter(themedAdapter(en()
                ? new String[]{"Auto (by account platform/home)",
                        "Muse · muse.ai", "Gemini · gemini.google.com",
                        "ChatGPT · chatgpt.com",
                        "Outlook · outlook.live.com", "Custom domain…"}
                : new String[]{"自动（按账号平台/主页）",
                        "Muse · muse.ai", "Gemini · gemini.google.com",
                        "ChatGPT · chatgpt.com",
                        "Outlook · outlook.live.com", "自定义域名…"}));
        EditText targetCustomInput = textField(en()
                ? "Custom target domain (e.g. example.com)"
                : "自定义测速域名（如 example.com）", "");
        targetCustomInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI);
        targetCustomInput.setVisibility(View.GONE);
        targetSpinner.setOnItemSelectedListener(
                new AdapterView.OnItemSelectedListener() {
                    @Override public void onItemSelected(AdapterView<?> p,
                            View v, int pos, long id) {
                        targetCustomInput.setVisibility(
                                pos == targetChoices.length - 1
                                        ? View.VISIBLE : View.GONE);
                    }
                    @Override public void onNothingSelected(AdapterView<?> p) {}
                });
        box.addView(label(en() ? "Speed-test target" : "测速目标"));
        box.addView(styledSpinner(targetSpinner));
        box.addView(targetCustomInput);
        box.addView(testBtn);
        box.addView(tipText(t(allowDirect
                ? "ip_test_tip_direct" : "ip_test_tip_proxy")));
        box.addView(resultBox);
        final boolean[] running = {false};
        testBtn.setOnClickListener(v -> {
            if (running[0]) return;
            Env probe = probeEnv.get();
            int mode = IpQuality.probeMode(probe, allowDirect);
            if (mode == IpQuality.MODE_INVALID) {
                toast(t("ip_paste_first"));
                return;
            }
            final boolean direct = mode == IpQuality.MODE_DIRECT;
            String[] acct = accountInfo.get();
            final IpQuality.Target target;
            try {
                target = IpQuality.resolveTarget(
                        targetChoices[targetSpinner
                                .getSelectedItemPosition()],
                        targetCustomInput.getText().toString(),
                        acct[0], acct[1], acct[2]);
            } catch (IllegalArgumentException ex) {
                toast(ex.getMessage());
                return;
            }
            running[0] = true;
            testBtn.setEnabled(false);
            testBtn.setText(t("ip_testing"));
            hideKeyboard(testBtn);
            resultBox.setVisibility(View.VISIBLE);
            resultBox.removeAllViews();
            final List<Animator> probeAnims = new ArrayList<>();
            resultBox.addView(ipLoadingCard(direct, target, probeAnims, running));
            // Bring the loading animation into view: the result card sits
            // below the fold in the tall new/edit sheets, so without this
            // the user has to scroll down by hand to see it.
            scrollResultIntoView(resultBox, true);
            new Thread(() -> {
                IpQuality.Probe result = null;
                String error = null;
                LocalProxy tmpProxy = null;
                SingBoxManager tmpBox = null;
                java.io.File probeCache = null;
                try {
                    IpQuality.Endpoint ep;
                    switch (direct ? "none" : probe.proxyType) {
                        case "none":
                            // Direct account: measure the local egress.
                            ep = IpQuality.Endpoint.direct();
                            break;
                        case "http":
                        case "https":
                        case "socks5": {
                            if (probe.proxyHost.isEmpty() || probe.proxyPort <= 0) {
                                throw new IllegalStateException(
                                        "代理地址/端口未填写");
                            }
                            tmpProxy = new LocalProxy(probe.proxyType,
                                    probe.proxyHost, probe.proxyPort,
                                    probe.proxyUser, probe.proxyPass);
                            ep = new IpQuality.Endpoint(false, tmpProxy.start());
                            break;
                        }
                        case "node":
                        case "singbox-json": {
                            if (!SingBoxManager.isAvailable()) {
                                throw new IllegalStateException(
                                        "当前是 lite 版，不含 sing-box 内核，"
                                        + "节点测速请安装 full 版；"
                                        + "HTTP/HTTPS/SOCKS5 代理可直接测。");
                            }
                            JSONObject outbound = NodeParser.outboundForEnv(probe);
                            probeCache = new java.io.File(getCacheDir(),
                                    "probe-cache-" + System.nanoTime() + ".db");
                            String config = NodeParser.buildConfig(
                                    outbound, pickFreePort(),
                                    probeCache.getAbsolutePath());
                            SingBoxManager.checkConfig(config);
                            tmpBox = new SingBoxManager();
                            int actual = tmpBox.start(this, config);
                            ep = new IpQuality.Endpoint(true, actual);
                            break;
                        }
                        default:
                            throw new IllegalStateException(
                                    "未知代理类型：" + probe.proxyType);
                    }
                    result = IpQuality.probe(ep, 10000, target);
                } catch (Exception e) {
                    error = e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage();
                } finally {
                    if (tmpProxy != null) tmpProxy.stop();
                    if (tmpBox != null) tmpBox.stop();
                    if (probeCache != null) {
                        //noinspection ResultOfMethodCallIgnored
                        probeCache.delete();
                    }
                }
                final IpQuality.Probe fr = result;
                final String fe = error;
                runOnUiThread(() -> {
                    running[0] = false;
                    for (Animator a : probeAnims) a.cancel();
                    testBtn.setEnabled(true);
                    testBtn.setText(t("ip_test_again"));
                    resultBox.removeAllViews();
                    if (fe != null) {
                        LinearLayout err = new LinearLayout(this);
                        err.setOrientation(LinearLayout.VERTICAL);
                        err.setPadding(dp(14), dp(12), dp(14), dp(12));
                        err.setBackground(rounded(cCard(), 0xFFE5484D, 18));
                        err.addView(text(t(direct
                                ? "ip_failed_direct" : "ip_failed_proxy"),
                                13, 0xFFE5484D, true));
                        err.addView(text(fe, 12, cMuted(), false));
                        resultBox.addView(err);
                        fadeUp(err, 0);
                        if (!reducedMotion()) {
                            ValueAnimator shake = ValueAnimator.ofFloat(
                                    -dp(7), dp(5), -dp(3), 0f);
                            shake.setDuration(animDur(420));
                            shake.addUpdateListener(a ->
                                    err.setTranslationX(
                                            (Float) a.getAnimatedValue()));
                            shake.start();
                        }
                    } else {
                        resultBox.addView(proxyResultCard(
                                fr, applyRegion, currentTzLang));
                    }
                    // Result card is taller than the loading card; if it
                    // is not fully in view (user scrolled away, keyboard
                    // resize, …) scroll to it once more.
                    scrollResultIntoView(resultBox, false);
                });
            }, "proxy-probe").start();
        });
        return box;
    }

    private void hideKeyboard(View anchor) {
        try {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager)
                            getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null && anchor.getWindowToken() != null) {
                imm.hideSoftInputFromWindow(anchor.getWindowToken(), 0);
            }
            View focus = getCurrentFocus();
            if (focus != null) focus.clearFocus();
        } catch (Exception ignored) {
        }
    }

    /**
     * Smooth-scroll the enclosing sheet ScrollView so {@code target}
     * (the probe animation / result card) is fully visible. With
     * {@code force=false} this is a no-op when the card is already
     * fully in view, so a user who scrolled up to edit the form while
     * the probe ran is only pulled back if the result is off-screen.
     * Delayed a beat so layout (and the keyboard-dismiss resize) has
     * settled before measuring.
     */
    private void scrollResultIntoView(View target, boolean force) {
        target.postDelayed(() -> {
            ScrollView scroll = null;
            View v = target;
            while (v.getParent() instanceof View) {
                v = (View) v.getParent();
                if (v instanceof ScrollView) {
                    scroll = (ScrollView) v;
                    break;
                }
            }
            if (scroll == null || scroll.getChildCount() == 0) return;
            View content = scroll.getChildAt(0);
            int top = 0;
            View u = target;
            while (u != null && u != content) {
                top += u.getTop();
                u = u.getParent() instanceof View
                        ? (View) u.getParent() : null;
            }
            int bottom = top + target.getHeight();
            int viewTop = scroll.getScrollY() + scroll.getPaddingTop();
            int viewBottom = scroll.getScrollY() + scroll.getHeight()
                    - scroll.getPaddingBottom();
            if (!force && top >= viewTop && bottom <= viewBottom) return;
            int margin = dp(10);
            int dest;
            if (target.getHeight() + margin * 2
                    >= viewBottom - viewTop) {
                // Taller than the viewport: align its top.
                dest = top - margin;
            } else {
                // Align its bottom so the whole card shows.
                dest = bottom + margin - (viewBottom - viewTop);
            }
            int max = Math.max(0, content.getHeight()
                    - (viewBottom - viewTop));
            dest = Math.max(0, Math.min(dest, max));
            if (reducedMotion()) {
                scroll.scrollTo(0, dest);
            } else {
                scroll.smoothScrollTo(0, dest);
            }
        }, 260);
    }

    private int scoreColor(int score) {
        if (score < 0) return cMuted();
        if (score >= 75) return 0xFF2E9E5B;
        if (score >= 55) return 0xFFF5A623;
        return 0xFFE5484D;
    }

    // ------------------------------------------------ 测速动画 helpers
    /** System animator duration scale (0 = animations off in settings /
     *  developer options): all probe animation respects it, so low-end
     *  devices / reduced-motion users get a static card, no jank. */
    private float animScale() {
        try {
            return Settings.Global.getFloat(getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
        } catch (Exception e) {
            return 1f;
        }
    }

    private boolean reducedMotion() { return animScale() == 0f; }

    private long animDur(long ms) {
        float scale = animScale();
        return scale <= 0 ? 0 : Math.max(1, Math.round(ms * scale));
    }

    private void popIn(View v, long delayMs) {
        if (reducedMotion()) return;
        v.setAlpha(0f);
        v.setScaleX(0.65f);
        v.setScaleY(0.65f);
        v.setTranslationY(dp(10));
        v.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                .setStartDelay(animDur(delayMs))
                .setDuration(animDur(460))
                .setInterpolator(new OvershootInterpolator(1.5f)).start();
    }

    private void fadeUp(View v, long delayMs) {
        if (reducedMotion()) return;
        v.setAlpha(0f);
        v.setTranslationY(dp(13));
        v.animate().alpha(1f).translationY(0f)
                .setStartDelay(animDur(delayMs))
                .setDuration(animDur(400))
                .setInterpolator(new DecelerateInterpolator()).start();
    }

    /** Number roll-up (score / latency / IPPure coefficient). */
    private void countUp(TextView v, long target, String suffix,
                         long delayMs) {
        if (reducedMotion()) {
            v.setText(target + suffix);
            return;
        }
        v.setText("0" + suffix);
        ValueAnimator a = ValueAnimator.ofInt(0, (int) target);
        a.setStartDelay(animDur(delayMs));
        a.setDuration(animDur(950));
        a.setInterpolator(new DecelerateInterpolator());
        a.addUpdateListener(an ->
                v.setText(an.getAnimatedValue() + suffix));
        a.start();
    }

    /** Animated score ring: arc sweep fills to score/100 of a circle. */
    private class ScoreRingView extends View {
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint prog = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private float sweep = 0f;

        ScoreRingView(int color) {
            super(MainActivity.this);
            track.setStyle(Paint.Style.STROKE);
            track.setStrokeWidth(dp(7));
            track.setColor(cTile());
            prog.setStyle(Paint.Style.STROKE);
            prog.setStrokeWidth(dp(7));
            prog.setStrokeCap(Paint.Cap.ROUND);
            prog.setColor(color);
        }

        void animateTo(float targetSweep, long delayMs) {
            if (reducedMotion()) {
                sweep = targetSweep;
                invalidate();
                return;
            }
            ValueAnimator a = ValueAnimator.ofFloat(0f, targetSweep);
            a.setStartDelay(animDur(delayMs));
            a.setDuration(animDur(1150));
            a.setInterpolator(new DecelerateInterpolator());
            a.addUpdateListener(an -> {
                sweep = (Float) an.getAnimatedValue();
                invalidate();
            });
            a.start();
        }

        @Override protected void onDraw(Canvas canvas) {
            float inset = dp(5);
            rect.set(inset, inset, getWidth() - inset,
                    getHeight() - inset);
            canvas.drawArc(rect, 0, 360, false, track);
            if (sweep > 0) {
                canvas.drawArc(rect, -90, sweep, false, prog);
            }
        }
    }

    /** Purity/risk meter row: label + animated fill + value. */
    private LinearLayout meterRow(String label, float frac, int color,
                                  String value, long delayMs) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(0, dp(4), 0, 0);
        row.setLayoutParams(rowLp);
        TextView lab = text(label, 11, cMuted(), true);
        row.addView(lab, new LinearLayout.LayoutParams(
                dp(42), ViewGroup.LayoutParams.WRAP_CONTENT));
        FrameLayout track = new FrameLayout(this);
        track.setBackground(rounded(cTile(), 0, 999));
        row.addView(track, new LinearLayout.LayoutParams(
                0, dp(8), 1));
        View fill = new View(this);
        int lighter = blend(color, 0xFFFFFFFF);
        fill.setBackground(gradient(new int[]{color, lighter}, 999));
        FrameLayout.LayoutParams fillLp = new FrameLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT);
        track.addView(fill, fillLp);
        final float f = Math.max(0f, Math.min(1f, frac));
        track.post(() -> {
            int targetW = (int) (track.getWidth() * f);
            if (reducedMotion() || targetW <= 0) {
                fillLp.width = targetW;
                fill.setLayoutParams(fillLp);
                return;
            }
            ValueAnimator a = ValueAnimator.ofInt(0, targetW);
            a.setStartDelay(animDur(delayMs));
            a.setDuration(animDur(1000));
            a.setInterpolator(new DecelerateInterpolator());
            a.addUpdateListener(an -> {
                fillLp.width = (Integer) an.getAnimatedValue();
                fill.setLayoutParams(fillLp);
            });
            a.start();
        });
        TextView val = text(value, 11, cText(), true);
        val.setGravity(Gravity.END);
        row.addView(val, new LinearLayout.LayoutParams(
                dp(36), ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }

    /**
     * Loading card while probing: 本机 → 出口 → Muse nodes light up in
     * sequence (one ValueAnimator drives node pulse + scan bar +
     * skeleton shimmer, cheap on low-end), stage text rotates and the
     * elapsed timer rolls — never a bare spinner. Animators are added
     * to {@code bag} so the caller cancels them when the probe ends;
     * detach also cancels. Static when system animation scale is 0.
     */
    private LinearLayout ipLoadingCard(boolean direct,
                                       IpQuality.Target target,
                                       List<Animator> bag,
                                       boolean[] running) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(14));
        card.setBackground(rounded(cCard(), cBorder(), 18));
        card.setElevation(dp(2));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.setMargins(0, dp(6), 0, 0);
        card.setLayoutParams(cardLp);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(chip(t(direct ? "ip_direct_exit" : "ip_proxy_banner"),
                direct ? 0xFFE8A13A : cAccent(), true));
        head.addView(text(t(direct ? "ip_direct_note" : "ip_proxy_note"),
                11, cMuted(), false));
        card.addView(head);

        LinearLayout chain = new LinearLayout(this);
        chain.setOrientation(LinearLayout.HORIZONTAL);
        chain.setGravity(Gravity.TOP);
        LinearLayout.LayoutParams chainLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        chainLp.setMargins(0, dp(12), 0, 0);
        chain.setLayoutParams(chainLp);
        LinearLayout n0 = chainNode("⌘", t("ip_this_device"),
                t("ip_current_device"), cAccent());
        LinearLayout n1 = chainNode("◎",
                t(direct ? "ip_direct_exit" : "ip_exit_node"),
                t("ip_probing_short"), 0xFF2E9E5B);
        LinearLayout n2 = chainNode("●", target.label,
                t("ip_waiting"), cAccent());
        TextView a0 = chainArrow(t(IpQuality.chainArrowLabelKey(direct)));
        TextView a1 = chainArrow(t("ip_chain_probe"));
        chain.addView(n0);
        chain.addView(a0);
        chain.addView(n1);
        chain.addView(a1);
        chain.addView(n2);
        card.addView(chain);
        final View[] badges = {n0.getChildAt(0), n1.getChildAt(0),
                n2.getChildAt(0)};

        LinearLayout stageRow = new LinearLayout(this);
        stageRow.setOrientation(LinearLayout.HORIZONTAL);
        stageRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams stageLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        stageLp.setMargins(0, dp(12), 0, 0);
        stageRow.setLayoutParams(stageLp);
        final String[] stages = direct
                ? new String[]{t("ip_stage_direct"), t("ip_stage_sources"),
                        tf("ip_stage_target", target.label),
                        t("ip_stage_score")}
                : new String[]{t("ip_stage_link"), t("ip_stage_exit"),
                        t("ip_stage_sources"),
                        tf("ip_stage_target", target.label),
                        t("ip_stage_score")};
        TextView stage = text(stages[0], 12, cMuted(), true);
        stageRow.addView(stage, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView elapsed = text(tf("ip_elapsed", 0.0), 12, cText(), true);
        stageRow.addView(elapsed);
        card.addView(stageRow);

        FrameLayout scanTrack = new FrameLayout(this);
        scanTrack.setBackground(rounded(cTile(), 0, 999));
        LinearLayout.LayoutParams scanLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(6));
        scanLp.setMargins(0, dp(8), 0, 0);
        scanTrack.setLayoutParams(scanLp);
        View scanFill = new View(this);
        scanFill.setBackground(gradient(
                new int[]{cAccent(), 0xFF2E9E5B}, 999));
        FrameLayout.LayoutParams scanFillLp =
                new FrameLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT);
        scanTrack.addView(scanFill, scanFillLp);
        scanTrack.post(() -> {
            scanFillLp.width = (int) (scanTrack.getWidth() * 0.38f);
            scanFill.setLayoutParams(scanFillLp);
        });
        card.addView(scanTrack);

        final View[] skels = new View[3];
        float[] skelFrac = {1f, 0.78f, 0.56f};
        for (int i = 0; i < 3; i++) {
            LinearLayout skRow = new LinearLayout(this);
            skRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams skLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(13));
            skLp.setMargins(0, dp(9), 0, 0);
            skRow.setLayoutParams(skLp);
            View bar = new View(this);
            bar.setBackground(rounded(cTile(), 0, 7));
            skRow.addView(bar, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, skelFrac[i]));
            skRow.addView(new View(this), new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT,
                    1f - skelFrac[i]));
            skels[i] = bar;
            card.addView(skRow);
        }

        final long t0 = System.currentTimeMillis();
        final Handler handler = new Handler(Looper.getMainLooper());
        final Runnable[] tick = new Runnable[1];
        tick[0] = () -> {
            if (!running[0] || card.getParent() == null) return;
            double sec = (System.currentTimeMillis() - t0) / 1000.0;
            elapsed.setText(tf("ip_elapsed", sec));
            int si = Math.min(stages.length - 1, (int) (sec / 1.5));
            stage.setText(stages[si]);
            handler.postDelayed(tick[0], 120);
        };
        handler.postDelayed(tick[0], 120);

        if (!reducedMotion()) {
            ValueAnimator pulse = ValueAnimator.ofFloat(0f, 1f);
            pulse.setDuration(animDur(1900));
            pulse.setRepeatCount(ValueAnimator.INFINITE);
            pulse.setInterpolator(new android.view.animation
                    .LinearInterpolator());
            pulse.addUpdateListener(an -> {
                float frac = (Float) an.getAnimatedValue();
                for (int i = 0; i < 3; i++) {
                    float local = frac * 3f - i;
                    float k = (local >= 0f && local <= 0.55f)
                            ? (float) Math.sin(Math.PI * local / 0.55f)
                            : 0f;
                    float scale = 1f + 0.17f * k;
                    badges[i].setScaleX(scale);
                    badges[i].setScaleY(scale);
                    badges[i].setAlpha(0.55f + 0.45f * Math.max(k,
                            i == 0 ? 0.6f : 0f));
                }
                float tri = frac < 0.5f ? frac * 2f : (1f - frac) * 2f;
                int travel = Math.max(0,
                        scanTrack.getWidth() - scanFillLp.width);
                scanFill.setTranslationX(travel * tri);
                for (int i = 0; i < 3; i++) {
                    skels[i].setAlpha(0.45f + 0.5f * (float) Math.abs(
                            Math.sin(Math.PI * (frac + i * 0.18f))));
                }
            });
            bag.add(pulse);
            pulse.start();
        }
        card.addOnAttachStateChangeListener(
                new View.OnAttachStateChangeListener() {
                    @Override public void onViewAttachedToWindow(View v) {}
                    @Override public void onViewDetachedFromWindow(View v) {
                        for (Animator a : bag) a.cancel();
                    }
                });
        fadeUp(card, 0);
        return card;
    }

    private LinearLayout chainNode(String icon, String title, String sub,
                                   int iconColor) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView badge = text(icon, 16, iconColor, true);
        badge.setGravity(Gravity.CENTER);
        GradientDrawable ring = new GradientDrawable();
        ring.setShape(GradientDrawable.OVAL);
        ring.setColor(cTile());
        ring.setStroke(dp(2), iconColor);
        badge.setBackground(ring);
        col.addView(badge, new LinearLayout.LayoutParams(dp(42), dp(42)));
        TextView t = text(title, 12, cText(), true);
        t.setGravity(Gravity.CENTER);
        col.addView(t);
        TextView s = text(sub, 10, cMuted(), false);
        s.setGravity(Gravity.CENTER);
        col.addView(s);
        col.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return col;
    }

    private TextView chainArrow(String label) {
        TextView v = text(label + "\n─ ─ ─▶", 9, cAccent(), false);
        v.setGravity(Gravity.CENTER);
        v.setPadding(0, dp(8), 0, 0);
        return v;
    }

    private void addChipRow(LinearLayout parent, List<TextView> chips,
                            long baseDelayMs) {
        LinearLayout row = null;
        int used = 0;
        for (TextView c : chips) {
            int w = c.getText().length();
            if (row == null || used + w > 22) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.setMargins(0, dp(5), 0, 0);
                row.setLayoutParams(lp);
                parent.addView(row);
                used = 0;
            }
            row.addView(c);
            popIn(c, baseDelayMs + chips.indexOf(c) * 75L);
            used += w + 2;
        }
    }

    /** 叠号-style result card: chain + status + quality ring/chips. */
    private LinearLayout proxyResultCard(IpQuality.Probe p,
            java.util.function.IntConsumer applyRegion,
            java.util.function.Supplier<String[]> currentTzLang) {
        IpQuality.Result r = p.result;
        boolean en = en();
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        card.setBackground(rounded(cCard(), cBorder(), 18));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.setMargins(0, dp(6), 0, 0);
        card.setLayoutParams(cardLp);

        String place = (r.country.isEmpty() ? "?" : r.country)
                + (r.city.isEmpty() ? "" : " · " + r.city);
        String flag = IpQuality.flagEmoji(r.countryCode);
        // Mode badge: amber = direct (local egress, unmistakable),
        // accent = proxy/node exit. Plus flag + place headline.
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(chip(p.direct
                        ? "⌘ " + t("ip_direct_banner")
                        : "⇢ " + t("ip_proxy_banner"),
                p.direct ? 0xFFE8A13A : cAccent(), true));
        TextView placeHead = text((flag.isEmpty() ? "" : flag + " ")
                + place, 15, cText(), true);
        head.addView(placeHead);
        LinearLayout.LayoutParams headLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        headLp.setMargins(0, 0, 0, dp(10));
        head.setLayoutParams(headLp);
        card.addView(head);
        popIn(head, 0);
        LinearLayout chain = new LinearLayout(this);
        chain.setOrientation(LinearLayout.HORIZONTAL);
        chain.setGravity(Gravity.TOP);
        LinearLayout node0 = chainNode("⌘", t("ip_this_device"),
                t("ip_current_device"), cAccent());
        TextView arrow0 = chainArrow(
                t(IpQuality.chainArrowLabelKey(p.direct)));
        LinearLayout node1 = chainNode(flag.isEmpty() ? "◎" : flag,
                t(IpQuality.exitNodeLabelKey(p.direct)), place, 0xFF2E9E5B);
        TextView arrow1 = chainArrow(t("ip_chain_probe"));
        LinearLayout node2 = chainNode("●", p.target.label,
                p.targetMillis >= 0 ? p.targetMillis + "ms"
                        : t("ip_unreachable"),
                p.targetMillis >= 0 ? 0xFF2E9E5B : 0xFFE5484D);
        chain.addView(node0);
        chain.addView(arrow0);
        chain.addView(node1);
        chain.addView(arrow1);
        chain.addView(node2);
        card.addView(chain);
        popIn(node0, 60);
        fadeUp(arrow0, 170);
        popIn(node1, 220);
        fadeUp(arrow1, 330);
        popIn(node2, 380);
        if (p.targetMillis >= 0) {
            countUp((TextView) node2.getChildAt(2),
                    p.targetMillis, "ms", 520);
        }

        TextView status = text(p.targetMillis >= 0
                ? tf(IpQuality.statusLabelKey(p.direct, true),
                        p.target.display(), p.targetMillis)
                : tf(IpQuality.statusLabelKey(p.direct, false),
                        p.target.display(), p.targetError),
                13, p.targetMillis >= 0 ? 0xFF2E9E5B : 0xFFE5484D, true);
        status.setPadding(0, dp(10), 0, 0);
        card.addView(status);
        fadeUp(status, 430);
        TextView finalExit = text(tf(p.direct
                        ? "ip_final_exit_direct" : "ip_final_exit_proxy",
                        (flag.isEmpty() ? "" : flag + " ") + place
                                + " · " + r.ip)
                + (r.ipMismatch
                    ? (en ? " (sources saw different exits!)"
                          : "（多源出口不一致，出口可能轮换/分流）") : ""),
                12, cText(), false);
        card.addView(finalExit);
        fadeUp(finalExit, 500);

        // ---- quality inner card: score ring + chips ----
        LinearLayout quality = new LinearLayout(this);
        quality.setOrientation(LinearLayout.HORIZONTAL);
        quality.setGravity(Gravity.CENTER_VERTICAL);
        quality.setPadding(dp(12), dp(10), dp(12), dp(10));
        quality.setBackground(rounded(cTile(), cBorder(), 16));
        LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        qLp.setMargins(0, dp(10), 0, 0);
        quality.setLayoutParams(qLp);
        fadeUp(quality, 320);

        FrameLayout ringBox = new FrameLayout(this);
        ScoreRingView ring = new ScoreRingView(scoreColor(r.score));
        ringBox.addView(ring, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        ring.animateTo(r.score < 0 ? 0f : r.score * 3.6f, 380);
        TextView scoreText = text(r.score < 0 ? "?" : String.valueOf(r.score)
                + "\n/100", r.score < 0 ? 20 : 17, cText(), true);
        if (r.score >= 0) {
            countUp(scoreText, r.score, "\n/100", 380);
        }
        scoreText.setGravity(Gravity.CENTER);
        ringBox.addView(scoreText, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        quality.addView(ringBox, new LinearLayout.LayoutParams(dp(84), dp(84)));

        LinearLayout qCol = new LinearLayout(this);
        qCol.setOrientation(LinearLayout.VERTICAL);
        qCol.setPadding(dp(12), 0, 0, 0);
        qCol.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        List<TextView> chips1 = new ArrayList<>();
        chips1.add(chip(IpQuality.scoreBand(r.score),
                scoreColor(r.score), true));
        chips1.add(chip(IpQuality.typeLabel(r.type), cAccent(), false));
        chips1.add(chip(Boolean.FALSE.equals(r.broadcast)
                        ? (en ? "Native IP" : "原生 IP")
                        : Boolean.TRUE.equals(r.broadcast)
                            ? (en ? "Broadcast IP" : "广播 IP")
                            : (en ? "Native ?" : "原生未知"),
                cAccent(), false));
        addChipRow(qCol, chips1, 480);
        // Purity / risk meters (animated fill; unknown = empty + 未知)
        qCol.addView(meterRow(t("ip_purity_bar"),
                r.score < 0 ? 0f : r.score / 100f, scoreColor(r.score),
                r.score < 0 ? t("ip_unknown") : String.valueOf(r.score),
                520));
        qCol.addView(meterRow(t("ip_risk_bar"),
                r.risk < 0 ? 0f : r.risk / 100f,
                r.risk < 0 ? cMuted()
                        : r.risk <= 25 ? 0xFF2E9E5B
                        : r.risk >= 60 ? 0xFFE5484D : 0xFFF5A623,
                r.risk < 0 ? t("ip_unknown") : String.valueOf(r.risk),
                600));
        // IPPure coefficient, prominent; unavailable shown as-is
        LinearLayout ippureRow = new LinearLayout(this);
        ippureRow.setOrientation(LinearLayout.HORIZONTAL);
        ippureRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams ipLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        ipLp.setMargins(0, dp(7), 0, 0);
        ippureRow.setLayoutParams(ipLp);
        ippureRow.addView(text(en ? "IPPure risk" : "IPPure 系数",
                12, cMuted(), true));
        if (r.ippureFraudScore != null) {
            int fc = r.ippureFraudScore <= 25 ? 0xFF2E9E5B
                    : r.ippureFraudScore >= 60 ? 0xFFE5484D : 0xFFF5A623;
            TextView big = text(String.valueOf(r.ippureFraudScore),
                    27, fc, true);
            big.setPadding(dp(9), 0, dp(7), 0);
            ippureRow.addView(big);
            countUp(big, r.ippureFraudScore, "", 620);
            ippureRow.addView(text(t("ip_ippure_hint"),
                    11, cMuted(), false));
        } else {
            TextView na = text(en ? "n/a" : "暂不可用", 18, cMuted(), true);
            na.setPadding(dp(9), 0, dp(7), 0);
            ippureRow.addView(na);
            ippureRow.addView(text(t("ip_ippure_na_hint"),
                    11, cMuted(), false));
        }
        qCol.addView(ippureRow);
        fadeUp(ippureRow, 620);
        qCol.addView(text(r.ip + (r.asn.isEmpty() ? "" : "  " + r.asn)
                + (r.isp.isEmpty() ? "" : " · " + r.isp), 11, cMuted(), false));
        qCol.addView(text((en ? "Sources " : "数据源 ")
                + r.sourcesOk + "/" + r.sourcesTried
                + (en ? " cross-checked" : " 源交叉验证")
                + (r.timezone.isEmpty() ? "" : " · " + r.timezone),
                10, cMuted(), false));
        List<TextView> chips2 = new ArrayList<>();
        boolean proxyBad = Boolean.TRUE.equals(r.proxy)
                || Boolean.TRUE.equals(r.vpn);
        chips2.add(chip(r.proxy == null && r.vpn == null
                        ? (en ? "Proxy/VPN ?" : "代理/VPN 未知")
                        : proxyBad ? (en ? "✗ Known proxy/VPN" : "✗ 已知代理/VPN")
                                   : (en ? "✓ Proxy/VPN clean" : "✓ 代理/VPN 干净"),
                proxyBad ? 0xFFE5484D : 0xFF2E9E5B, false));
        chips2.add(chip(r.tor == null ? (en ? "Tor ?" : "Tor 未知")
                        : Boolean.TRUE.equals(r.tor) ? "✗ Tor"
                        : (en ? "✓ Not Tor" : "✓ 非 Tor 节点"),
                Boolean.TRUE.equals(r.tor) ? 0xFFE5484D : 0xFF2E9E5B, false));
        chips2.add(chip(r.hosting == null ? (en ? "Hosting ?" : "机房未知")
                        : Boolean.TRUE.equals(r.hosting)
                            ? (en ? "✗ Datacenter" : "✗ 机房托管")
                            : (en ? "✓ Not datacenter" : "✓ 非机房托管"),
                Boolean.TRUE.equals(r.hosting) ? 0xFFE5484D : 0xFF2E9E5B,
                false));
        if (r.risk >= 0) {
            chips2.add(chip((en ? "Risk (derived) " : "风险评估 ")
                    + r.risk + "/100",
                    r.risk <= 25 ? 0xFF2E9E5B
                            : r.risk >= 60 ? 0xFFE5484D : 0xFFF5A623, false));
        }
        addChipRow(qCol, chips2, 760);
        quality.addView(qCol);
        card.addView(quality);

        fadeUp(card, 0);
        if (!r.deductions.isEmpty()) {
            card.addView(tipText((en ? "Score basis: " : "评分依据：")
                    + String.join(en ? "; " : "；", r.deductions)));
        }
        for (String err : p.sourceErrors) {
            card.addView(tipText("· " + err));
        }

        // ---- timezone/language vs exit region ----
        int preset = IpQuality.regionPresetFor(r.countryCode, r.timezone);
        String[] cur = currentTzLang.get();
        String curTz = cur != null && cur.length > 0 ? cur[0].trim() : "";
        String curLang = cur != null && cur.length > 1 ? cur[1].trim() : "";
        if (preset >= 0) {
            String[] rp = Env.REGION_PRESETS[preset];
            boolean match = IpQuality.regionPresetMatches(
                    preset, curTz, curLang);
            if (match) {
                TextView ok = text(en()
                        ? "✓ Timezone/language match the exit region"
                        : "✓ 时区语言与出口地区一致", 12, 0xFF2E9E5B, true);
                ok.setPadding(0, dp(8), 0, 0);
                card.addView(ok);
                fadeUp(ok, 900);
            } else {
                TextView warn = text((en
                        ? "⚠ Exit is " + place + " but timezone/language are "
                            + (curTz.isEmpty() ? "(unset)" : curTz) + " / "
                            + (curLang.isEmpty() ? "(unset)" : curLang)
                        : "⚠ 出口在" + place + "，但时区语言是 "
                            + (curTz.isEmpty() ? "（未选/随机）" : curTz) + " / "
                            + (curLang.isEmpty() ? "（未选/随机）" : curLang)),
                        12, night() ? 0xFFF2C14E : 0xFF7A5200, true);
                warn.setPadding(dp(12), dp(10), dp(12), dp(10));
                warn.setBackground(rounded(
                        night() ? 0xFF332B10 : 0xFFFFF0C4,
                        0xFFE8A13A, 12));
                LinearLayout.LayoutParams warnLp =
                        new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT);
                warnLp.setMargins(0, dp(10), 0, 0);
                warn.setLayoutParams(warnLp);
                card.addView(warn);
                fadeUp(warn, 900);
                if (!reducedMotion()) {
                    ValueAnimator shake = ValueAnimator.ofFloat(
                            -dp(8), dp(4), 0f);
                    shake.setStartDelay(animDur(1050));
                    shake.setDuration(animDur(380));
                    shake.addUpdateListener(a -> warn.setTranslationX(
                            (Float) a.getAnimatedValue()));
                    shake.start();
                }
                Button apply = btn(en
                        ? "Apply region preset: " + rp[1]
                        : "一键套用地区预设：" + rp[1], v -> {
                    applyRegion.accept(preset);
                    toast(en ? "Region preset applied; save/create to keep"
                            : "已套用地区预设，创建/保存后生效");
                });
                LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                aLp.setMargins(0, dp(6), 0, 0);
                apply.setLayoutParams(aLp);
                card.addView(apply);
                fadeUp(apply, 1020);
            }
        }
        return card;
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
            runOnUiThread(() -> infoSheet(
                    en() ? "Parse result" : "解析结果", r));
        }).start();
    }

    // ------------------------------------------------------------ 代理池
    /** Fetch a subscription payload (direct; the sub server sees this
     *  device's IP, as with any subscription client). Cap 2MB, 15s. */
    private String fetchSubscription(String url) throws Exception {
        String current = url.trim();
        for (int hop = 0; hop < 5; hop++) {
            HttpURLConnection c = (HttpURLConnection)
                    new URL(current).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(15000);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("User-Agent", "Persona/0.5.3");
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null) throw new java.io.IOException(
                        "订阅重定向无 Location（HTTP " + code + "）");
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            if (code != 200) {
                c.disconnect();
                throw new java.io.IOException("订阅拉取失败 HTTP " + code
                        + "（链接可能已失效或被限流）");
            }
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    if (out.size() > 2 * 1024 * 1024) {
                        throw new java.io.IOException("订阅内容超过 2MB，已中止");
                    }
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            } finally {
                c.disconnect();
            }
        }
        throw new java.io.IOException("订阅重定向次数过多");
    }

    private void refreshSubscription(ProxyPool.Subscription sub,
                                     Runnable done) {
        toast(en() ? "Fetching subscription…" : "正在拉取订阅…");
        new Thread(() -> {
            String error = null;
            int[] stats = null;
            try {
                String body = fetchSubscription(sub.url);
                List<ProxyPool.Node> fresh =
                        ProxyPool.parseNodes(body, sub.id);
                stats = store.pool.replaceSubscriptionNodes(sub.id, fresh);
                sub.updatedAt = System.currentTimeMillis();
                store.save();
            } catch (Exception e) {
                error = e.getMessage() == null
                        ? e.getClass().getSimpleName() : e.getMessage();
            }
            final String fe = error;
            final int[] fs = stats;
            runOnUiThread(() -> {
                if (fe != null) {
                    toast((en() ? "Subscription failed: " : "订阅拉取失败：")
                            + fe);
                } else {
                    toast(en()
                            ? "Subscription updated: " + fs[0] + " nodes"
                            : "订阅已更新：" + fs[0] + " 个节点（旧 "
                                    + fs[1] + " 个已替换，账号保存的链接快照不受影响）");
                }
                if (done != null) done.run();
            });
        }, "sub-fetch").start();
    }


    // ---------------------------------------------------- pool health
    /**
     * Proxy-pool connectivity auto-check (v0.5.4.3). Cold start probes
     * due nodes in the background through each node's OWN temporary
     * forwarder — the foreground account's egress is untouched and a
     * node failure never falls back to direct (that would misreport a
     * dead node as reachable and leak the local IP). Results cache per
     * link for PoolHealth.TTL_MS in SharedPreferences (not synced:
     * reachability is a property of this device/network).
     */
    private void loadPoolHealth() {
        try {
            String raw = getSharedPreferences("pool_health", MODE_PRIVATE)
                    .getString("entries", "");
            if (raw == null || raw.isEmpty()) return;
            JSONObject root = new JSONObject(raw);
            java.util.Iterator<String> keys = root.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                JSONObject o = root.optJSONObject(k);
                if (o == null) continue;
                int st = o.optInt("s", PoolHealth.UNKNOWN);
                if (st == PoolHealth.CHECKING) st = PoolHealth.UNKNOWN;
                poolHealth.put(k, new PoolHealth.Entry(st,
                        o.optLong("m", -1), o.optLong("at", 0),
                        o.optString("e", "")));
            }
        } catch (Exception ignored) {
        }
    }

    private void savePoolHealth() {
        try {
            JSONObject root = new JSONObject();
            for (Map.Entry<String, PoolHealth.Entry> en
                    : poolHealth.entrySet()) {
                PoolHealth.Entry e = en.getValue();
                if (e.status == PoolHealth.CHECKING) continue;
                JSONObject o = new JSONObject();
                o.put("s", e.status);
                o.put("m", e.millis);
                o.put("at", e.at);
                o.put("e", e.error);
                root.put(en.getKey(), o);
            }
            getSharedPreferences("pool_health", MODE_PRIVATE).edit()
                    .putString("entries", root.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** Start a background check of due nodes (no-op when disabled/fresh). */
    private void maybePoolHealthCheck(boolean force) {
        if (!force && authFrozen()) return; // auto probes wait out auth
        if (store == null || poolHealthRunning) return;
        if (!force && !store.poolHealthEnabled) return;
        List<ProxyPool.Node> due = PoolHealth.dueNodes(
                store.pool.nodes, poolHealth,
                System.currentTimeMillis(), force);
        if (due.isEmpty()) {
            refreshPoolHint();
            return;
        }
        poolHealthRunning = true;
        for (ProxyPool.Node n : due) {
            poolHealth.put(PoolHealth.keyOf(n.link),
                    new PoolHealth.Entry(PoolHealth.CHECKING, -1,
                            System.currentTimeMillis(), ""));
        }
        refreshPoolHint();
        if (homeVisible) refreshHome();
        java.util.concurrent.ExecutorService exec =
                java.util.concurrent.Executors.newFixedThreadPool(
                        PoolHealth.MAX_PARALLEL);
        final java.util.concurrent.atomic.AtomicInteger left =
                new java.util.concurrent.atomic.AtomicInteger(due.size());
        for (ProxyPool.Node node : due) {
            exec.execute(() -> {
                PoolHealth.Entry result = probePoolNode(node);
                poolHealth.put(PoolHealth.keyOf(node.link), result);
                if (left.decrementAndGet() == 0) {
                    poolHealthRunning = false;
                    exec.shutdown();
                    savePoolHealth();
                    runOnUiThread(() -> {
                        refreshPoolHint();
                        if (homeVisible) refreshHome();
                    });
                } else {
                    runOnUiThread(this::refreshPoolHint);
                }
            });
        }
    }

    /** One node probe via its own temporary forwarder; never direct. */
    private PoolHealth.Entry probePoolNode(ProxyPool.Node node) {
        long t0 = System.currentTimeMillis();
        LocalProxy tmpProxy = null;
        SingBoxManager tmpBox = null;
        java.io.File cache = null;
        try {
            Env probe = new Env();
            applyLinkToEnv(probe, node.link);
            IpQuality.Endpoint ep;
            switch (probe.proxyType) {
                case "http":
                case "https":
                case "socks5": {
                    if (probe.proxyHost.isEmpty() || probe.proxyPort <= 0) {
                        throw new IllegalStateException("代理地址/端口未填写");
                    }
                    tmpProxy = new LocalProxy(probe.proxyType,
                            probe.proxyHost, probe.proxyPort,
                            probe.proxyUser, probe.proxyPass);
                    ep = new IpQuality.Endpoint(false, tmpProxy.start());
                    break;
                }
                case "node":
                case "singbox-json": {
                    if (!SingBoxManager.isAvailable()) {
                        // Lite build cannot judge nodes: report unknown,
                        // not unreachable.
                        return new PoolHealth.Entry(PoolHealth.UNKNOWN,
                                -1, System.currentTimeMillis(),
                                "lite 版无 sing-box 内核，未检测");
                    }
                    JSONObject outbound = NodeParser.outboundForEnv(probe);
                    cache = new java.io.File(getCacheDir(),
                            "pool-health-" + System.nanoTime() + ".db");
                    String config = NodeParser.buildConfig(outbound,
                            pickFreePort(), cache.getAbsolutePath());
                    SingBoxManager.checkConfig(config);
                    tmpBox = new SingBoxManager();
                    ep = new IpQuality.Endpoint(true, tmpBox.start(this, config));
                    break;
                }
                default:
                    throw new IllegalStateException(
                            "未知代理类型：" + probe.proxyType);
            }
            IpQuality.HttpResult r = IpQuality.get(ep,
                    PoolHealth.PROBE_HOST, 443, true,
                    PoolHealth.PROBE_PATH, PoolHealth.TIMEOUT_MS);
            return new PoolHealth.Entry(PoolHealth.OK, r.millis,
                    System.currentTimeMillis(), "");
        } catch (Exception e) {
            String msg = e.getMessage() == null
                    ? e.getClass().getSimpleName() : e.getMessage();
            return new PoolHealth.Entry(PoolHealth.FAIL,
                    System.currentTimeMillis() - t0,
                    System.currentTimeMillis(), msg);
        } finally {
            if (tmpProxy != null) tmpProxy.stop();
            if (tmpBox != null) tmpBox.stop();
            if (cache != null) {
                //noinspection ResultOfMethodCallIgnored
                cache.delete();
            }
        }
    }

    private void showProxyPool() {
        boolean en = en();
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(2), dp(4), dp(2), dp(2));
        EditText search = textField(en ? "Search nodes" : "搜索节点名/备注/地区", "");
        Spinner sourceSpinner = new Spinner(this);
        List<String> sourceLabels = new ArrayList<>();
        List<String> sourceValues = new ArrayList<>();
        sourceLabels.add(en ? "All sources" : "全部来源");
        sourceValues.add(null);
        sourceLabels.add(en ? "Manual" : "手动添加");
        sourceValues.add("");
        for (ProxyPool.Subscription s : store.pool.subscriptions) {
            sourceLabels.add((en ? "Sub: " : "订阅：") + s.name);
            sourceValues.add(s.id);
        }
        sourceSpinner.setAdapter(themedAdapter(
                sourceLabels.toArray(new String[0])));
        Spinner protoSpinner = new Spinner(this);
        List<String> protos = new ArrayList<>();
        protos.add(en ? "All protocols" : "全部协议");
        for (ProxyPool.Node n : store.pool.nodes) {
            if (!protos.contains(n.protocol())) protos.add(n.protocol());
        }
        protoSpinner.setAdapter(themedAdapter(protos.toArray(new String[0])));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        final SheetForm[] formRef = new SheetForm[1];
        Runnable reopen = () -> {
            if (formRef[0] != null && formRef[0].dialog != null) {
                formRef[0].dialog.dismiss();
            }
            showProxyPool();
        };
        Button addBtn = btn(en ? "＋ Node" : "＋ 添加节点", v -> {
            if (formRef[0] != null) formRef[0].dialog.dismiss();
            showAddPoolNodes(false);
        });
        Button batchBtn = btn(en ? "Batch paste" : "批量粘贴", v -> {
            if (formRef[0] != null) formRef[0].dialog.dismiss();
            showAddPoolNodes(true);
        });
        Button subBtn = btn(en ? "＋ Subscription" : "＋ 订阅", v -> {
            if (formRef[0] != null) formRef[0].dialog.dismiss();
            showAddSubscription();
        });
        actions.addView(addBtn);
        actions.addView(batchBtn);
        actions.addView(subBtn);
        LinearLayout healthRow = new LinearLayout(this);
        healthRow.setOrientation(LinearLayout.HORIZONTAL);
        healthRow.setGravity(Gravity.CENTER_VERTICAL);
        int[] hSum = PoolHealth.summary(store.pool.nodes, poolHealth);
        TextView healthText = text(en()
                ? "Connectivity: " + hSum[0] + " ok · " + hSum[1]
                        + " unreachable"
                        + (hSum[2] > 0 ? " · checking " + hSum[2] : "")
                : "连通性：" + hSum[0] + " 通 · " + hSum[1] + " 连不上"
                        + (hSum[2] > 0 ? " · 检测中 " + hSum[2] : ""),
                11, hSum[1] > 0 ? 0xFFE5484D : cMuted(), false);
        healthRow.addView(healthText, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        healthRow.addView(btn(en() ? "Check all" : "全部检测", v -> {
            maybePoolHealthCheck(true);
            toast(en() ? "Checking pool connectivity…"
                    : "正在检测代理池连通性…");
            reopen.run();
        }));
        healthRow.addView(btn(store.poolHealthEnabled
                ? (en() ? "Auto: on" : "自动检测：开")
                : (en() ? "Auto: off" : "自动检测：关"), v -> {
            store.poolHealthEnabled = !store.poolHealthEnabled;
            store.save();
            if (store.poolHealthEnabled) maybePoolHealthCheck(false);
            reopen.run();
        }));

        LinearLayout listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        Runnable rebuild = () -> {
            listBox.removeAllViews();
            // subscriptions
            for (ProxyPool.Subscription sub : store.pool.subscriptions) {
                LinearLayout card = new LinearLayout(this);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setPadding(dp(12), dp(10), dp(12), dp(10));
                card.setBackground(rounded(cTile(), cBorder(), 16));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.setMargins(0, dp(6), 0, 0);
                card.setLayoutParams(lp);
                card.addView(text("📡 " + sub.name, 13, cText(), true));
                card.addView(text((en ? "Nodes " : "节点 ")
                        + store.pool.countForSource(sub.id)
                        + (sub.updatedAt > 0
                            ? (en ? " · updated " : " · 更新于 ")
                                + new java.text.SimpleDateFormat(
                                        "MM-dd HH:mm", java.util.Locale.ROOT)
                                        .format(new java.util.Date(sub.updatedAt))
                            : (en ? " · never fetched" : " · 未拉取")),
                        11, cMuted(), false));
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.addView(btn(en ? "Refresh" : "刷新订阅",
                        v -> refreshSubscription(sub, reopen)));
                row.addView(btn(en ? "Delete" : "删除订阅", v ->
                        confirmSheet(en ? "Delete subscription" : "删除订阅",
                                en ? "Delete subscription “" + sub.name
                                        + "” and its nodes? Accounts keep "
                                        + "their saved link snapshots."
                                   : "删除订阅「" + sub.name + "」及其节点？"
                                        + "已选该节点的账号保存的是链接快照，不受影响。",
                                t("delete"), true, () -> {
                                    store.pool.nodes.removeIf(
                                            n -> sub.id.equals(n.source));
                                    store.pool.subscriptions.remove(sub);
                                    store.save();
                                    reopen.run();
                                })));
                card.addView(row);
                listBox.addView(card);
            }
            String src = sourceValues.get(
                    sourceSpinner.getSelectedItemPosition());
            String proto = protoSpinner.getSelectedItemPosition() == 0
                    ? null : protos.get(protoSpinner.getSelectedItemPosition());
            List<ProxyPool.Node> nodes = store.pool.filter(
                    search.getText().toString(), src, proto);
            listBox.addView(tipText((en ? "Nodes " : "节点 ")
                    + nodes.size() + " / " + store.pool.nodes.size()));
            for (ProxyPool.Node node : nodes) {
                LinearLayout card = new LinearLayout(this);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setPadding(dp(12), dp(10), dp(12), dp(10));
                card.setBackground(rounded(cCard(), cBorder(), 16));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.setMargins(0, dp(6), 0, 0);
                card.setLayoutParams(lp);
                card.addView(text(node.displayName(), 13, cText(), true));
                ProxyPool.Subscription owner =
                        store.pool.subscriptionById(node.source);
                String meta = node.protocol().toUpperCase()
                        + (node.regionGuess().isEmpty() ? ""
                            : " · " + node.regionGuess())
                        + " · " + (owner == null
                            ? (en ? "manual" : "手动") : owner.name)
                        + (node.note.isEmpty() ? "" : " · " + node.note);
                card.addView(text(meta, 11, cMuted(), false));
                PoolHealth.Entry he = poolHealth.get(
                        PoolHealth.keyOf(node.link));
                int hColor = he != null
                        && he.status == PoolHealth.FAIL ? 0xFFE5484D
                        : he != null && he.status == PoolHealth.OK
                                ? 0xFF2E9E5B : cMuted();
                String hLabel = PoolHealth.label(he, en)
                        + (he != null && he.at > 0
                                && he.status != PoolHealth.CHECKING
                                ? " · " + new java.text.SimpleDateFormat(
                                        "HH:mm", java.util.Locale.ROOT)
                                        .format(new java.util.Date(he.at))
                                : "");
                card.addView(text(hLabel, 11, hColor, false));
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.addView(btn(en ? "⚡ Test" : "⚡ 测速查 IP", v -> {
                    if (formRef[0] != null) formRef[0].dialog.dismiss();
                    showPoolNodeTest(node);
                }));
                row.addView(btn(en ? "Edit" : "编辑", v -> {
                    if (formRef[0] != null) formRef[0].dialog.dismiss();
                    showEditPoolNode(node);
                }));
                row.addView(btn(en ? "Delete" : "删除", v -> {
                    store.pool.nodes.remove(node);
                    store.save();
                    toast(en ? "Node deleted" : "节点已删除");
                    reopen.run();
                }));
                card.addView(row);
                listBox.addView(card);
            }
            if (store.pool.nodes.isEmpty()
                    && store.pool.subscriptions.isEmpty()) {
                listBox.addView(tipText(en
                        ? "Pool is empty. Add a node, paste many lines, "
                          + "or add a subscription link."
                        : "代理池还是空的：添加单个节点、批量粘贴多行，"
                          + "或添加订阅链接自动拉取。"));
            }
        };
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { rebuild.run(); }
        });
        AdapterView.OnItemSelectedListener filterListener =
                new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v,
                                                 int pos, long id) {
                rebuild.run();
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        };
        sourceSpinner.setOnItemSelectedListener(filterListener);
        protoSpinner.setOnItemSelectedListener(filterListener);

        layout.addView(search);
        LinearLayout filterRow = new LinearLayout(this);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        filterRow.addView(styledSpinner(sourceSpinner),
                new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        filterRow.addView(styledSpinner(protoSpinner),
                new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        layout.addView(filterRow);
        layout.addView(actions);
        layout.addView(healthRow);
        layout.addView(tipText(en
                ? "Subscription URLs embed credentials — keep them private. "
                  + "Pool syncs via encrypted export/cloud sync."
                : "订阅链接含凭据，别外泄。代理池会随加密导出/云同步一起同步。"));
        layout.addView(listBox);
        rebuild.run();
        formRef[0] = showFormSheet(en ? "Proxy pool" : "代理池",
                en ? store.pool.nodes.size() + " nodes · "
                        + store.pool.subscriptions.size() + " subscriptions"
                   : store.pool.nodes.size() + " 个节点 · "
                        + store.pool.subscriptions.size() + " 个订阅",
                layout, true, t("ok"), cAccent(), () -> true,
                null, null, null);
    }

    private void showAddPoolNodes(boolean batch) {
        boolean en = en();
        EditText input = multiField(batch
                ? (en ? "Paste many node links, one per line"
                      : "粘贴多行节点链接，每行一个")
                : (en ? "Paste a node/proxy link"
                      : "粘贴节点/代理链接（vless/vmess/trojan/ss/…）"),
                "", batch ? 6 : 3, 10);
        LinearLayout layout = vertical(input,
                tipText(en ? "Duplicates are skipped automatically."
                        : "与池中已有链接重复的会自动跳过。"));
        showFormSheet(batch ? (en ? "Batch add nodes" : "批量添加节点")
                        : (en ? "Add node" : "添加节点"),
                null, layout, true, en ? "Add" : "添加", cAccent(), () -> {
                    try {
                        List<ProxyPool.Node> nodes = ProxyPool.parseNodes(
                                input.getText().toString(), "");
                        int[] r = store.pool.addNodes(nodes);
                        store.save();
                        toast(en ? "Added " + r[0] + ", skipped "
                                        + r[1] + " duplicates"
                                 : "已添加 " + r[0] + " 个，跳过重复 "
                                        + r[1] + " 个");
                        showProxyPool();
                        return true;
                    } catch (Exception e) {
                        toast(e.getMessage());
                        return false;
                    }
                }, null, null, t("cancel"));
    }

    private void showAddSubscription() {
        boolean en = en();
        EditText nameInput = textField(en ? "Subscription name" : "订阅名称", "");
        EditText urlInput = multiField(en
                ? "Subscription URL (https://…)"
                : "订阅链接（https://…，含凭据勿外泄）", "", 2, 4);
        LinearLayout layout = vertical(
                label(en ? "Name" : "名称"), nameInput,
                label(en ? "URL" : "订阅链接"), urlInput,
                tipText(en ? "Supports base64 and plain subscriptions. "
                        + "Fetching reveals this device's IP to the "
                        + "subscription server."
                        : "支持 base64 与明文订阅。拉取时订阅服务器会看到本机 IP。"));
        showFormSheet(en ? "Add subscription" : "添加订阅", null, layout,
                true, en ? "Add & fetch" : "添加并拉取", cAccent(), () -> {
                    String url = urlInput.getText().toString().trim();
                    if (!url.startsWith("http://")
                            && !url.startsWith("https://")) {
                        toast(en ? "Subscription URL must start with http(s)://"
                                : "订阅链接需以 http(s):// 开头");
                        return false;
                    }
                    ProxyPool.Subscription sub = new ProxyPool.Subscription();
                    String name = nameInput.getText().toString().trim();
                    sub.name = name.isEmpty()
                            ? (en ? "Subscription " : "订阅 ")
                                + (store.pool.subscriptions.size() + 1)
                            : name;
                    sub.url = url;
                    store.pool.subscriptions.add(sub);
                    store.save();
                    refreshSubscription(sub, this::showProxyPool);
                    return true;
                }, null, null, t("cancel"));
    }

    private void showEditPoolNode(ProxyPool.Node node) {
        boolean en = en();
        EditText nameInput = textField(en ? "Name" : "节点名", node.name);
        EditText noteInput = textField(en ? "Note" : "备注", node.note);
        EditText linkInput = multiField(en ? "Link" : "节点链接",
                node.link, 2, 5);
        LinearLayout layout = vertical(
                label(en ? "Name" : "节点名"), nameInput,
                label(en ? "Note" : "备注"), noteInput,
                label(en ? "Link" : "链接"), linkInput);
        showFormSheet(en ? "Edit node" : "编辑节点", null, layout, true,
                t("save"), cAccent(), () -> {
                    String link = linkInput.getText().toString().trim();
                    if (!ProxyPool.isSupportedLink(link)) {
                        toast(en ? "Unsupported link format"
                                : "链接格式不支持");
                        return false;
                    }
                    node.name = nameInput.getText().toString().trim();
                    node.note = noteInput.getText().toString().trim();
                    node.link = link;
                    node.updatedAt = System.currentTimeMillis();
                    store.save();
                    toast(t("saved"));
                    showProxyPool();
                    return true;
                }, null, null, t("cancel"));
    }

    private void showPoolNodeTest(ProxyPool.Node node) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.addView(text(node.displayName() + " · "
                + node.protocol().toUpperCase()
                + (node.regionGuess().isEmpty() ? ""
                    : " · " + node.regionGuess()), 13, cText(), true));
        layout.addView(proxyTestView(() -> {
            Env probe = new Env();
            applyLinkToEnv(probe, node.link);
            return probe;
        }, idx -> toast(en()
                ? "Apply the region preset in the account editor"
                : "地区预设请在账号新建/编辑里套用"),
                () -> new String[]{"", ""}));
        showFormSheet(en() ? "Node test" : "节点测速查 IP", null, layout,
                true, t("ok"), cAccent(), () -> {
                    showProxyPool();
                    return true;
                }, null, null, null);
    }

    /** Pick a pool node for an account form; callback gets the node. */
    private void showPoolPicker(
            java.util.function.Consumer<ProxyPool.Node> onPick) {
        boolean en = en();
        if (store.pool.nodes.isEmpty()) {
            toast(en ? "Proxy pool is empty — add nodes in Menu → Proxy pool"
                    : "代理池是空的，先到菜单 → 代理池添加节点/订阅");
            return;
        }
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        EditText search = textField(en ? "Search nodes" : "搜索节点", "");
        LinearLayout listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        final SheetForm[] formRef = new SheetForm[1];
        Runnable rebuild = () -> {
            listBox.removeAllViews();
            for (ProxyPool.Node node : store.pool.filter(
                    search.getText().toString(), null, null)) {
                ProxyPool.Subscription owner =
                        store.pool.subscriptionById(node.source);
                Button b = btn(node.displayName() + "\n"
                        + node.protocol().toUpperCase()
                        + (node.regionGuess().isEmpty() ? ""
                            : " · " + node.regionGuess())
                        + " · " + (owner == null
                            ? (en ? "manual" : "手动") : owner.name), v -> {
                    if (formRef[0] != null) formRef[0].dialog.dismiss();
                    onPick.accept(node);
                    toast(en ? "Node selected (link snapshot saved "
                                    + "with the account)"
                             : "已选节点（账号保存链接快照，订阅刷新不影响）");
                });
                PoolHealth.Entry phe = poolHealth.get(
                        PoolHealth.keyOf(node.link));
                if (phe != null && phe.status == PoolHealth.FAIL) {
                    b.setText(b.getText() + (en
                            ? "\n⚠ Unreachable (pool check)"
                            : "\n⚠ 连不上（代理池检测）"));
                }
                b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.setMargins(0, dp(5), 0, 0);
                b.setLayoutParams(lp);
                listBox.addView(b);
            }
        };
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { rebuild.run(); }
        });
        layout.addView(search);
        layout.addView(listBox);
        rebuild.run();
        formRef[0] = showFormSheet(en ? "Pick from proxy pool" : "从代理池选择",
                en ? "The account keeps a link snapshot"
                   : "账号保存所选节点的链接快照",
                layout, true, null, cAccent(), null,
                null, null, t("cancel"));
    }

    private void confirmClearEnvData(Env e) {
        confirmSheet(t("confirm_clear_title"),
                en() ? "Delete all cookies / local storage / IndexedDB of \u201c"
                        + e.name + "\u201d, like logging out everywhere. "
                        + "Settings, fingerprint and bookmarks are kept. Continue?"
                        : "将删除环境「" + e.name + "」的全部 Cookie / LocalStorage / IndexedDB，"
                        + "相当于退出所有登录。环境配置、指纹和书签保留。确定？",
                t("clear"), true, () -> {
                    boolean wasCurrent = (e == current);
                    destroyEnvView(e);
                    deleteProfile(e);
                    e.visitedDomains.clear();
                    e.lastUrl = "";
                    e.touch();
                    store.save();
                    toast(en() ? "Cleared data of \u201c" + e.name + "\u201d"
                            : "已清除「" + e.name + "」的数据");
                    if (wasCurrent) switchToEnv(e, SelfCheck.URL);
                });
    }

    private void confirmDeleteEnv(Env e) {
        confirmSheet(t("confirm_delete_title"),
                en() ? "Delete \u201c" + e.name + "\u201d and all its login data? "
                        + "This cannot be undone."
                        : "删除「" + e.name + "」及其全部登录数据？此操作不可恢复。",
                t("delete"), true, () -> {
                    boolean wasCurrent = (e == current);
                    destroyEnvView(e);
                    deleteProfile(e);
                    store.envs.remove(e);
                    for (GroupChat g : store.groups) g.memberUuids.remove(e.uuid);
                    if (store.envs.isEmpty()) {
                        Env fresh = Env.createRandom(tf("account_n", 1));
                        alignToRealWebView(fresh);
                        store.envs.add(fresh);
                    }
                    store.save();
                    toast(t("deleted"));
                    if (wasCurrent) {
                        Env next = store.envs.get(0);
                        switchToEnv(next, AccountLogic.sanitizeLastUrl(next).isEmpty()
                                ? SelfCheck.URL : AccountLogic.sanitizeLastUrl(next));
                    } else {
                        updateChrome();
                    }
                });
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
                    + tf("flavor_suffix", SingBoxManager.FLAVOR),
                    11, 0xE6FFFFFF, false));
            hRow.addView(hCol);
            header.addView(hRow);
            if (AccountLogic.showQuota(current)) {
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
                    ((TextView) v).setTextColor(0xE6FFFFFF);
                }
            }
            LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            qLp.setMargins(0, dp(10), 0, 0);
            q.setLayoutParams(qLp);
            header.addView(q);
            }
        }
        List<MenuGroup> groups = new ArrayList<>();
        groups.add(new MenuGroup(t("menu_common"))
                .add("layers", t("menu_account_list"),
                        tf("menu_account_list_sub", store.envs.size(),
                                poolViews.size(), pool.capacity()),
                        () -> showEnvManager())
                .add("gauge", t("quota_board"), t("menu_quota_sub"),
                        () -> showQuotaBoard())
                .add("chat", t("groups"), t("menu_groups_sub"),
                        () -> showGroups())
                .add("home", t("open_account_home"),
                        current == null ? "" : AccountLogic.effectiveHomeUrl(current),
                        () -> { if (current != null) openAccountHome(current); }));
        groups.add(new MenuGroup(t("menu_tools"))
                .add("shield", t("menu_selfcheck"), t("menu_selfcheck_sub"),
                        () -> loadUrl(SelfCheck.URL))
                .add("bookmark", t("menu_add_bookmark"), t("menu_add_bookmark_sub"),
                        () -> addBookmark())
                .add("bookmark", t("bookmarks"), t("menu_bookmarks_sub"),
                        () -> showBookmarks())
                .addBadge("layers", en() ? "Proxy pool" : "代理池",
                        en() ? store.pool.nodes.size() + " nodes · "
                                + store.pool.subscriptions.size()
                                + " subscriptions"
                             : store.pool.nodes.size() + " 个节点 · "
                                + store.pool.subscriptions.size() + " 个订阅",
                        PoolHealth.summary(store.pool.nodes, poolHealth)[1] > 0
                                ? (en() ? PoolHealth.summary(
                                        store.pool.nodes, poolHealth)[1]
                                        + " unreachable"
                                     : PoolHealth.summary(
                                        store.pool.nodes, poolHealth)[1]
                                        + " 个连不上")
                                : null,
                        () -> showProxyPool())
                .add("gauge", t("menu_quota_diag"), t("menu_quota_diag_sub"),
                        () -> showQuotaDiag())
                .add("copy", t("menu_copy_url"), webView == null ? "" : webView.getUrl(),
                        () -> {
                            if (webView != null) {
                                copyToClipboard(webView.getUrl());
                                toast(t("copied"));
                            }
                        }));
        groups.add(new MenuGroup(t("menu_sync"))
                .addBadge("cloud", t("menu_cloud_sync"), cloudSyncMenuSubtitle(),
                        cloudSyncAutoEnabled() ? t("sync_auto") : null,
                        () -> showCloudSync())
                .add("export", t("menu_export_all"), t("menu_export_all_sub"),
                        () -> showExportOptions(new ArrayList<>(store.envs)))
                .add("export", t("menu_export_one"), t("menu_export_one_sub"),
                        () -> showExportOptions(Collections.singletonList(current)))
                .add("import", t("menu_import"), t("menu_import_sub"),
                        () -> startImport()));
        groups.add(new MenuGroup(t("menu_settings"))
                .addBadge("palette", t("menu_appearance"), t("menu_appearance_sub"),
                        palette().name(uiLang), () -> showAppearance())
                .addBadge("sparkle", t("menu_ui_mode"), t("menu_ui_mode_sub"),
                        t(store.immersive ? "immersive" : "resident_toolbar"), () -> {
                            store.immersive = !store.immersive;
                            store.save();
                            applyImmersive();
                            toast(en() ? (store.immersive
                                            ? "Immersive fullscreen: tap the floating ball for tools"
                                            : "Resident toolbars on")
                                    : (store.immersive
                                            ? "已切换沉浸全屏：点悬浮球打开工具面板"
                                            : "已切换常驻工具栏"));
                        })
                .addBadge("gauge", t("menu_auto_quota"), t("menu_auto_quota_sub"),
                        t(store.autoQuotaEnabled ? "enabled" : "disabled"), () -> {
                            store.autoQuotaEnabled = !store.autoQuotaEnabled;
                            store.save();
                            toast(en() ? (store.autoQuotaEnabled
                                            ? "On: quota auto-fetches on login/refresh/switch-back"
                                            : "Auto quota fetch off")
                                    : (store.autoQuotaEnabled
                                            ? "已开启：登录/刷新/切回账号时自动获取额度"
                                            : "已关闭自动获取额度"));
                            if (store.autoQuotaEnabled && current != null) {
                                maybeAutoQuota(current, true);
                            }
                        })
                .addBadge("globe",
                        en() ? "Pool connectivity check"
                                : "代理池连通性检测",
                        en() ? "Probe pool nodes on launch, flag "
                                + "unreachable ones"
                             : "打开 app 自动检测代理池节点，连不上小字提醒",
                        t(store.poolHealthEnabled ? "enabled" : "disabled"),
                        () -> {
                            store.poolHealthEnabled =
                                    !store.poolHealthEnabled;
                            store.save();
                            toast(en()
                                    ? (store.poolHealthEnabled
                                        ? "On: pool nodes checked on launch"
                                        : "Pool connectivity check off")
                                    : (store.poolHealthEnabled
                                        ? "已开启：打开 app 自动检测代理池"
                                        : "已关闭代理池连通性检测"));
                            if (store.poolHealthEnabled) {
                                maybePoolHealthCheck(false);
                            } else {
                                refreshPoolHint();
                            }
                        })
                .addBadge("layers", t("menu_keepalive"), t("menu_keepalive_sub"),
                        tf("n_accounts", pool.capacity()), () -> showKeepAliveSettings())
                .addBadge("alert", t("menu_approval"), t("menu_approval_sub"),
                        store.approvalAutoClick ? t("auto_approve_badge")
                                : t(store.approvalDetectEnabled ? "enabled" : "disabled"),
                        () -> showApprovalSettings())
                .add("settings", t("menu_storage"), t("menu_storage_sub"),
                        () -> showStorage())
                .addBadge("refresh", t("menu_update"),
                        tf("menu_update_sub", currentVersion()),
                        knownUpdateVersion() != null
                                ? tf("menu_update_new", knownUpdateVersion())
                                : null,
                        () -> checkUpdate(true))
                .addBadge("sparkle", t("menu_auto_update"),
                        t("menu_auto_update_sub"),
                        t(autoUpdateCheckEnabled() ? "enabled" : "disabled"),
                        () -> {
                            boolean on = !autoUpdateCheckEnabled();
                            updatePrefs().edit()
                                    .putBoolean("auto", on).apply();
                            toast(en() ? (on
                                            ? "Launch update check on"
                                            : "Launch update check off")
                                    : (on ? "已开启启动时检查更新"
                                          : "已关闭启动时检查更新"));
                            if (on) maybeSilentUpdateCheck(true);
                        })
                .add("copy", t("menu_github"), "github.com/HuaienYao/Persona",
                        () -> openExternal(UpdateCheck.REPO_URL))
                .add("user", t("menu_about"),
                        "千面 Persona v" + currentVersion(),
                        () -> showAbout()));
        groups.add(new MenuGroup(t("menu_danger"))
                .addDanger("refresh", t("menu_clear_cache"), t("menu_clear_cache_sub"),
                        () -> clearCache())
                .addDanger("trash", t("menu_clear_data"), t("menu_clear_data_sub"),
                        () -> confirmClearEnvData(current))
                .addDanger("sparkle", t("menu_new_fingerprint"),
                        t("menu_new_fingerprint_sub"),
                        () -> confirmRegenerateIdentity()));
        showMenuSheet(t("menu"), "千面 Persona", header, groups);
    }

    private void addBookmark() {
        if (webView == null || webView.getUrl() == null) return;
        String title = webView.getTitle() == null ? webView.getUrl() : webView.getTitle();
        current.bookmarks.add(new String[]{title, webView.getUrl()});
        current.touch();
        store.save();
        toast(tf("bookmark_added", current.name));
    }

    private void showBookmarks() {
        if (current.bookmarks.isEmpty()) {
            toast(t("no_bookmarks"));
            return;
        }
        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        final SheetForm[] form = new SheetForm[1];
        for (String[] b : new ArrayList<>(current.bookmarks)) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(14), dp(12), dp(14), dp(12));
            row.setBackground(rippleBg(cTile(), cBorder(), 16));
            row.addView(iconBadge("bookmark", cAccent()));
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setPadding(dp(12), 0, dp(8), 0);
            TextView title = text(b[0], 15, cText(), false);
            title.setSingleLine(true);
            col.addView(title);
            TextView url = text(b[1], 11, cMuted(), false);
            url.setSingleLine(true);
            col.addView(url);
            row.addView(col, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            TextView del = text("\u00d7", 20, 0xFFE5484D, true);
            del.setPadding(dp(10), dp(4), dp(4), dp(4));
            del.setOnClickListener(v -> {
                current.bookmarks.remove(b);
                current.touch();
                store.save();
                if (form[0] != null) form[0].dialog.dismiss();
                toast(t("bookmark_deleted"));
            });
            row.addView(del);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, dp(4), 0, dp(4));
            row.setLayoutParams(lp);
            row.setOnClickListener(v -> {
                if (form[0] != null) form[0].dialog.dismiss();
                loadUrl(b[1]);
            });
            rows.addView(row);
        }
        form[0] = showFormSheet(tf("bookmarks_of", current.name), null,
                rows, true, t("close"), cAccent(), () -> true,
                null, null, null);
    }

    private void clearCache() {
        long before = dirSize(getCacheDir());
        for (WebView wv : poolViews.values()) wv.clearCache(true);
        deleteRecursively(getCacheDir(), false);
        long freed = Math.max(0, before - dirSize(getCacheDir()));
        toast(tf("cache_cleared", formatSize(freed)));
    }

    private void showStorage() {
        long data = appDataSize();
        long cache = dirSize(getCacheDir());
        String msg = en()
                ? "App data (incl. login state) about " + formatSize(data)
                        + "\nCache about " + formatSize(cache)
                        + "\n\nFrugal by design: keep-alive pool of 3 WebViews "
                        + "(adjustable 1-10), disk cache cleared when views are "
                        + "destroyed, sing-box cache.db disabled. More environments "
                        + "mean more login data — delete unused ones."
                : "应用数据（含各环境登录态）约 " + formatSize(data)
                        + "\n缓存约 " + formatSize(cache)
                        + "\n\n本应用克制占用：保活池默认 3 个 WebView（菜单可调 1-10）、"
                        + "视图销毁时清磁盘缓存、"
                        + "sing-box 不启用 cache.db。环境越多登录态数据越多，"
                        + "不用了的环境请在环境管理里删除。";
        TextView body = text(msg, 14, cText(), false);
        body.setLineSpacing(0, 1.25f);
        body.setPadding(dp(4), dp(12), dp(4), dp(4));
        showFormSheet(t("storage_title"), null, body, false,
                t("clear_cache_now"), cAccent(),
                () -> { clearCache(); return true; },
                null, null, t("close"));
    }

    private void confirmRegenerateIdentity() {
        confirmSheet(t("new_fingerprint_title"),
                en() ? "This environment gets a random new model/language/"
                        + "timezone/seed. Login data is kept, but sites will "
                        + "see a \u201cnew device\u201d and may ask to verify again. Continue?"
                        : "当前环境将换成随机新机型/语言/时区/种子。登录数据保留，"
                        + "但网站会看到一台「新设备」，可能触发重新验证。确定？",
                t("do_new_fingerprint"), false, () -> {
                    current.regenerateIdentity(new Random());
                    alignToRealWebView(current);
                    store.save();
                    destroyEnvView(current);
                    switchToEnv(current, SelfCheck.URL, null, true);
                });
    }

    // ------------------------------------------------------------ 检查更新
    private SharedPreferences updatePrefs() {
        return getSharedPreferences("update_check", MODE_PRIVATE);
    }

    private String currentVersion() {
        try {
            PackageInfo pi = getPackageManager()
                    .getPackageInfo(getPackageName(), 0);
            if (pi.versionName != null) return pi.versionName;
        } catch (Exception ignored) {
        }
        return "0.5.5.1";
    }

    private boolean autoUpdateCheckEnabled() {
        return updatePrefs().getBoolean("auto", true);
    }

    /** Known newer version from the last check, or null. */
    private String knownUpdateVersion() {
        String v = updatePrefs().getString("latest", "");
        return UpdateCheck.isNewer(v, currentVersion()) ? v : null;
    }

    private void refreshUpdateDot() {
        if (homeUpdateDot != null) {
            homeUpdateDot.setVisibility(knownUpdateVersion() != null
                    ? View.VISIBLE : View.GONE);
        }
    }

    private void openExternal(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            copyToClipboard(url);
            toast(en() ? "No browser found; link copied"
                    : "没找到浏览器，链接已复制");
        }
    }

    /**
     * Silent launch check: failures stay silent. Throttle is short
     * (UpdateCheck.SILENT_MIN_INTERVAL_MS) so a release published after
     * an earlier check still shows its badge on the next cold start;
     * force=true (user just turned the toggle on) always checks.
     */
    private void maybeSilentUpdateCheck(boolean force) {
        if (!autoUpdateCheckEnabled()) return;
        long last = updatePrefs().getLong("checked_at", 0);
        if (!force && !UpdateCheck.shouldSilentCheck(
                System.currentTimeMillis(), last)) {
            refreshUpdateDot();
            return;
        }
        fetchLatestRelease((rel, err) -> {
            if (rel != null) rememberRelease(rel);
            refreshUpdateDot();
        });
    }

    private interface ReleaseCallback {
        void done(UpdateCheck.Release rel, String error);
    }

    /**
     * Fetch the official repo's latest release DIRECTLY (never through
     * an account proxy — ProxyController only affects WebViews, and
     * this uses Proxy.NO_PROXY explicitly). Callback on UI thread.
     */
    private void fetchLatestRelease(ReleaseCallback cb) {
        new Thread(() -> {
            UpdateCheck.Release rel = null;
            String error = null;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(UpdateCheck.API_LATEST)
                        .openConnection(Proxy.NO_PROXY);
                c.setConnectTimeout(10000);
                c.setReadTimeout(15000);
                c.setRequestProperty("Accept",
                        "application/vnd.github+json");
                c.setRequestProperty("User-Agent", "Persona-Android");
                int code = c.getResponseCode();
                if (code != 200) {
                    throw new java.io.IOException("GitHub HTTP " + code);
                }
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                try (InputStream in = c.getInputStream()) {
                    byte[] b = new byte[8192];
                    int n;
                    while ((n = in.read(b)) > 0) {
                        buf.write(b, 0, n);
                        if (buf.size() > 1024 * 1024) {
                            throw new java.io.IOException("响应过大");
                        }
                    }
                }
                rel = UpdateCheck.parseLatest(
                        buf.toString(StandardCharsets.UTF_8.name()),
                        SingBoxManager.FLAVOR);
                if (rel == null) {
                    throw new java.io.IOException(en()
                            ? "Unexpected release data"
                            : "Release 数据无法解析");
                }
            } catch (Exception e) {
                error = e.getMessage() == null
                        ? e.getClass().getSimpleName() : e.getMessage();
            } finally {
                if (c != null) c.disconnect();
            }
            final UpdateCheck.Release fr = rel;
            final String fe = error;
            runOnUiThread(() -> cb.done(fr, fe));
        }, "update-check").start();
    }

    private void rememberRelease(UpdateCheck.Release rel) {
        updatePrefs().edit()
                .putString("latest", rel.version)
                .putLong("checked_at", System.currentTimeMillis())
                .apply();
    }

    /** Manual check from the menu: always reports a result. */
    private void checkUpdate(boolean manual) {
        if (manual) toast(en() ? "Checking GitHub…" : "正在检查 GitHub…");
        fetchLatestRelease((rel, err) -> {
            if (rel == null) {
                if (manual) {
                    toast(en() ? "Update check failed (direct): " + err
                            : "检查更新失败（直连）：" + err);
                }
                return;
            }
            rememberRelease(rel);
            refreshUpdateDot();
            showUpdateSheet(rel);
        });
    }

    private String formatPublished(String iso) {
        if (iso == null || iso.length() < 16) return "";
        try {
            java.text.SimpleDateFormat in = new java.text.SimpleDateFormat(
                    "yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.ROOT);
            in.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            java.util.Date d = in.parse(iso);
            java.text.SimpleDateFormat out = new java.text.SimpleDateFormat(
                    "yyyy-MM-dd HH:mm", java.util.Locale.ROOT);
            return out.format(d);
        } catch (Exception e) {
            return iso.substring(0, 10);
        }
    }

    /**
     * Update drawer: version, publish time, scrollable release notes.
     * New version -> [下载更新] [去项目页面] [稍后]; already latest ->
     * current version + latest notes + project page entry.
     */
    private void showUpdateSheet(UpdateCheck.Release rel) {
        boolean newer = UpdateCheck.isNewer(rel.version, currentVersion());
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        String head = newer
                ? (en() ? "New version v" + rel.version + " available"
                        : "发现新版 v" + rel.version)
                : (en() ? "Already on the latest version"
                        : "已是最新版");
        body.addView(text(head, 17, cText(), true));
        StringBuilder meta = new StringBuilder();
        meta.append(en() ? "Current v" : "当前 v").append(currentVersion())
                .append(" · ").append(SingBoxManager.FLAVOR)
                .append(en() ? " build" : "版");
        meta.append(en() ? "\nLatest v" : "\n最新 v").append(rel.version);
        String pub = formatPublished(rel.publishedAt);
        if (!pub.isEmpty()) {
            meta.append(en() ? " · published " : " · 发布于 ").append(pub);
        }
        if (newer && rel.assetSize > 0) {
            meta.append(en() ? "\nDownload " : "\n下载包 ")
                    .append(formatSize(rel.assetSize));
        }
        final File cachedApk = newer ? cachedUpdateApk(rel) : null;
        if (cachedApk != null) {
            meta.append(en()
                    ? "\nAlready downloaded — tap to install, no re-download."
                    : "\n已下载好，点击直接安装，不用重新下载。");
        }
        TextView metaTv = text(meta.toString(), 13, cMuted(), false);
        metaTv.setPadding(0, dp(6), 0, dp(4));
        body.addView(metaTv);
        body.addView(label(en() ? "—— Release notes" : "—— 更新说明"));
        TextView notes = text(rel.notes.isEmpty()
                ? (en() ? "(no notes)" : "（无更新说明）") : rel.notes,
                13, cText(), false);
        notes.setLineSpacing(0, 1.3f);
        notes.setTextIsSelectable(true);
        notes.setPadding(dp(2), dp(4), dp(2), dp(8));
        body.addView(notes);
        if (newer && rel.assetUrl.isEmpty()) {
            body.addView(tipText(en()
                    ? "No matching APK asset in this release; "
                            + "download from the project page."
                    : "该 Release 没有匹配当前版本的 APK，请去项目页面下载。"));
        }
        SheetAction primary = () -> {
            if (cachedApk != null) {
                installApk(cachedApk);
            } else if (newer && !rel.assetUrl.isEmpty()) {
                downloadAndInstall(rel);
            } else {
                openExternal(rel.htmlUrl);
            }
            return true;
        };
        showFormSheet(t("menu_update"), "github.com/HuaienYao/Persona",
                body, true,
                cachedApk != null
                        ? (en() ? "Install downloaded update"
                                : "已下载，点击安装")
                        : newer && !rel.assetUrl.isEmpty()
                                ? (en() ? "Download update" : "下载更新")
                                : (en() ? "Project page" : "去项目页面"),
                cAccent(), primary,
                newer && !rel.assetUrl.isEmpty()
                        ? (en() ? "Project page" : "去项目页面") : null,
                () -> { openExternal(rel.htmlUrl); return true; },
                en() ? "Later" : "稍后");
    }

    /** In-app APK download (direct) with progress, then install. */
    private void downloadAndInstall(UpdateCheck.Release rel) {
        if (!UpdateCheck.isOfficialAssetUrl(rel.assetUrl)) {
            toast(en() ? "Refusing non-official download URL"
                    : "下载地址不是官方仓库，已拒绝");
            return;
        }
        if (updateDownloading) return;
        File already = cachedUpdateApk(rel);
        if (already != null) {
            installApk(already);
            return;
        }
        updateDownloading = true;
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        TextView status = text(en()
                ? "Downloading v" + rel.version + " (" + rel.assetName + ")…"
                : "正在下载 v" + rel.version + "（" + rel.assetName + "）…",
                14, cText(), false);
        body.addView(status);
        ProgressBar bar = new ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgressTintList(ColorStateList.valueOf(cAccent()));
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(6));
        barLp.setMargins(0, dp(14), 0, dp(6));
        body.addView(bar, barLp);
        TextView pct = text("0%", 13, cMuted(), false);
        body.addView(pct);
        body.addView(tipText(en()
                ? "Direct download from the official GitHub release; "
                        + "installing keeps all account data."
                : "直连官方 GitHub Release 下载；覆盖安装保留全部账号数据。"));
        SheetForm[] form = new SheetForm[1];
        form[0] = showFormSheet(t("menu_update"), null, body, false,
                null, cAccent(), null, null, null,
                en() ? "Hide" : "后台下载");
        new Thread(() -> {
            String error = null;
            File out = null;
            HttpURLConnection c = null;
            try {
                File dir = updateCacheDir();
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                out = new File(dir, UpdateCheck.cachedApkName(
                        rel.version, SingBoxManager.FLAVOR));
                File part = new File(dir, out.getName() + ".part");
                c = (HttpURLConnection) new URL(rel.assetUrl)
                        .openConnection(Proxy.NO_PROXY);
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent", "Persona-Android");
                int code = c.getResponseCode();
                if (code != 200) {
                    throw new java.io.IOException("HTTP " + code);
                }
                long total = c.getContentLengthLong();
                if (total <= 0) total = rel.assetSize;
                long done = 0;
                try (InputStream in = c.getInputStream();
                     FileOutputStream fos = new FileOutputStream(part)) {
                    byte[] b = new byte[16384];
                    int n;
                    while ((n = in.read(b)) > 0) {
                        fos.write(b, 0, n);
                        done += n;
                        if (total > 0) {
                            final int p = (int) Math.min(100,
                                    done * 100 / total);
                            final long fd = done;
                            final long ft = total;
                            runOnUiThread(() -> {
                                bar.setProgress(p);
                                pct.setText(p + "% · " + formatSize(fd)
                                        + " / " + formatSize(ft));
                            });
                        }
                    }
                }
                if (rel.assetSize > 0 && part.length() != rel.assetSize) {
                    //noinspection ResultOfMethodCallIgnored
                    part.delete();
                    throw new java.io.IOException(en()
                            ? "Download incomplete (" + part.length()
                                    + "/" + rel.assetSize + ")"
                            : "下载不完整（" + part.length() + "/"
                                    + rel.assetSize + "）");
                }
                // Only a complete download becomes the reusable cache;
                // older versions' cached APKs are dropped.
                if (out.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    out.delete();
                }
                if (!part.renameTo(out)) {
                    throw new java.io.IOException(en()
                            ? "Could not save downloaded APK"
                            : "下载包保存失败");
                }
                final String keepName = out.getName();
                File[] olds = dir.listFiles((d, n) ->
                        n.startsWith("persona-update-")
                                && !n.equals(keepName));
                if (olds != null) {
                    for (File old : olds) {
                        //noinspection ResultOfMethodCallIgnored
                        old.delete();
                    }
                }
            } catch (Exception e) {
                error = e.getMessage() == null
                        ? e.getClass().getSimpleName() : e.getMessage();
            } finally {
                if (c != null) c.disconnect();
            }
            final String fe = error;
            final File fOut = out;
            runOnUiThread(() -> {
                updateDownloading = false;
                if (form[0] != null && form[0].dialog != null) {
                    form[0].dialog.dismiss();
                }
                if (fe != null) {
                    toast(en() ? "Download failed (direct): " + fe
                            : "下载失败（直连）：" + fe);
                } else {
                    installApk(fOut);
                }
            });
        }, "update-download").start();
    }

    /** Downloaded update APKs live in filesDir (cacheDir can be purged). */
    private File updateCacheDir() {
        return new File(getFilesDir(), "update");
    }

    /**
     * The already-downloaded APK for this release, or null. Validates
     * size + package + versionName from the APK itself; a corrupt or
     * mismatched file is deleted so the next attempt re-downloads.
     */
    private File cachedUpdateApk(UpdateCheck.Release rel) {
        if (rel == null || rel.version.isEmpty()) return null;
        File f = new File(updateCacheDir(), UpdateCheck.cachedApkName(
                rel.version, SingBoxManager.FLAVOR));
        if (!f.exists()) return null;
        String pkg = null;
        String ver = null;
        try {
            PackageInfo pi = getPackageManager()
                    .getPackageArchiveInfo(f.getAbsolutePath(), 0);
            if (pi != null) {
                pkg = pi.packageName;
                ver = pi.versionName;
            }
        } catch (Exception ignored) {
        }
        if (UpdateCheck.cachedApkReusable(f.length(), rel.assetSize,
                pkg, ver, rel.version)) {
            return f;
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
        return null;
    }

    private void installApk(File apk) {
        if (Build.VERSION.SDK_INT >= 26
                && !getPackageManager().canRequestPackageInstalls()) {
            confirmSheet(en() ? "Allow installing updates" : "允许安装更新",
                    en() ? "Android needs \"install unknown apps\" "
                                    + "permission for Persona to install "
                                    + "the downloaded update. Grant it, "
                                    + "then come back and tap Install — "
                                    + "the package is already downloaded."
                            : "安卓需要先允许千面「安装未知应用」，"
                                    + "才能安装下载好的更新包。"
                                    + "授权后回来点「已下载，点击安装」即可，"
                                    + "不用重新下载。",
                    en() ? "Open settings" : "去授权", false, () -> {
                        try {
                            Intent i = new Intent(
                                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + getPackageName()));
                            startActivity(i);
                        } catch (Exception e) {
                            toast(en() ? "Open system settings manually"
                                    : "请到系统设置里手动授权");
                        }
                    });
            return;
        }
        try {
            Uri uri = Uri.parse("content://com.hirosi.fpbrowser.share/"
                    + apk.getName());
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri,
                    "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            toast(en() ? "Could not open installer: " + e.getMessage()
                    : "无法拉起安装器：" + e.getMessage());
        }
    }

    private void showAbout() {
        String msg = en()
                ? "千面 Persona v" + currentVersion() + " (Qianmian · " + SingBoxManager.FLAVOR + " build)\n"
                        + "A distinct face for every account.\n"
                        + SingBoxManager.version() + "\n\n"
                        + "· Unlimited accounts, each isolated in its own profile; "
                        + "keep-alive pool of 3 online at once (adjustable 1-10).\n"
                        + "· Proxy is global: same-egress accounts run in parallel, "
                        + "different-egress background accounts pause — never mixed.\n"
                        + "· Groups are local + broadcast-fill, never auto-send; Muse "
                        + "quota auto-fetches after login (can be turned off).\n"
                        + "· No account, no telemetry, no ads; sync via encrypted "
                        + "export files or your own Cloudflare Worker (end-to-end "
                        + "encrypted).\n"
                        + "· Appearance: dark mode (system/light/dark), 4 themes, "
                        + "Chinese/English UI.\n"
                        + "· This is system WebView + JS-layer fingerprinting, not "
                        + "kernel-level: Accept-Language, X-Requested-With, TLS "
                        + "fingerprint and real GPU rendering cannot be changed.\n"
                        + "· Each environment still needs its own clean proxy IP; "
                        + "proxy failure never falls back to direct.\n"
                        + "· WebRTC is disabled to prevent real-IP leaks."
                : "千面 Persona v" + currentVersion() + "（Qianmian · " + SingBoxManager.FLAVOR + "版）\n"
                        + "千人千面：每个账号一张独立的脸。\n"
                        + SingBoxManager.version() + "\n\n"
                        + "· 不限账号，每账号独立 Profile 隔离；保活池默认 3 个同时在线（可调 1-10）。\n"
                        + "· 代理是全局的：同出口账号可真并行，不同出口的后台账号自动暂停，"
                        + "绝不串代理；切回前台自动恢复。\n"
                        + "· 群聊为本地群组+广播填充，不自动发送；Muse 额度登录后自动获取（菜单可关），Gemini/ChatGPT 手动录入。\n"
                        + "· 无账号、无遥测、无广告；同步靠加密导出/导入文件，或自建 Cloudflare Worker 账号同步（端到端加密）。\n"
                        + "· 外观：深浅模式（跟随系统/浅色/深色）、4 套主题、中英界面。\n"
                        + "· 这是系统 WebView + JS 层指纹伪装，不是内核级：改不掉 Accept-Language 请求头、"
                        + "X-Requested-With 包名头、TLS 指纹和真实 GPU 渲染，深检测仍可能识破。\n"
                        + "· 注册账号仍需每环境配独立干净的代理 IP；代理失败时不会自动直连。\n"
                        + "· WebRTC 已禁用以防真实 IP 泄露。";
        infoSheet(t("about_title"), msg);
    }

    // ------------------------------------------------------------ small helpers
    private LinearLayout vertical(View... views) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(2), dp(4), dp(2), dp(4));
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
        tv.setBackground(rounded(cTile(), cBorder(), 14));
        tv.setPadding(dp(14), dp(12), dp(14), dp(12));
        tv.setTextIsSelectable(true);
        showFormSheet(t("quota_diag_title"), null, tv, true,
                t("copy_log"), cAccent(), () -> {
                    copyToClipboard(quotaDiagText());
                    toast(t("diag_copied"));
                    return true;
                }, t("refresh_quota_now"), () -> {
                    if (current != null) manualQuotaRefresh(current);
                    return true;
                }, t("close"));
    }

    private void maybeAutoQuota(Env env, boolean force) {
        maybeAutoQuota(env, force, force ? "手动/强制" : "自动检查");
    }

    private void maybeAutoQuota(Env env, boolean force, String reason) {
        if (env == null || store == null) return;
        if (!AccountLogic.showQuota(env)) return; // non-AI: never fetch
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
        // Auth-flow gate (ALL fetches, including queued force-fetches
        // from processQuotaQueue, which previously bypassed this gate
        // entirely): while this account's foreground page is in a
        // login/signup/verification flow, do NOT load muse.ai in a
        // parallel hidden WebView of the same profile. URL markers
        // first, then a read-only content probe for flows hiding
        // behind a plain muse.ai path (OTP step). Deferring records
        // no attempt, so the post-signup page triggers fetch.
        if (authFrozen() && env == current) {
            quotaDiagLog("跳过额度：注册/登录流程冻结中");
            return;
        }
        if (env == current && webView != null
                && poolViews.get(env.uuid) == webView) {
            if (AccountLogic.isAuthFlowUrl(webView.getUrl())) return;
            final WebView fg = webView;
            fg.evaluateJavascript(AccountLogic.authFlowProbeScript(),
                    value -> {
                        if ("auth".equals(decodeJsString(value))) {
                            quotaDiagLog("跳过自动额度：前台在登录/注册流程中，"
                                    + "不并行加载隐藏页打扰");
                            return;
                        }
                        if (hiddenQuotaView == null
                                && hiddenQuotaEnv != env
                                && env == current
                                && !authFrozen()
                                && AccountLogic.quotaFetchEgressOk(
                                        env, appliedProxyKey)) {
                            startHiddenQuotaFetch(env, reason, false);
                        }
                    });
            return;
        }
        startHiddenQuotaFetch(env, reason, force);
    }

    private void manualQuotaRefresh(Env env) {
        if (!AccountLogic.showQuota(env)) return;
        if (!AccountLogic.isMuseAccount(env)
                && !(webView != null
                        && AccountLogic.isMuseUrl(webView.getUrl()))) {
            toast(AccountLogic.quotaPageHint(env.platformTag));
            showQuotaEdit(env);
            return;
        }
        toast(en() ? "Fetching quota for \u201c" + env.name + "\u201d in background…" : "正在后台获取「" + env.name + "」额度…");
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
                if (manual) toast(en() ? "Quota updated: \u201c" + env.name
                                + "\u201d " + trimNum(env.quotaRemaining)
                                + env.quotaUnit + " left"
                        : "额度已更新：「" + env.name + "」剩余 "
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
                if (manual) toast(en() ? "Quota fetch failed: " + failReason
                                + " (see Menu \u2192 Quota diagnostics)"
                        : "额度获取失败：" + failReason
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
        if (!AccountLogic.showQuota(env)) return;
        if (!AccountLogic.isMuseAccount(env)) return;
        if (!AccountLogic.isMuseUrl(view.getUrl())) return;
        if (AccountLogic.isAuthFlowUrl(view.getUrl())) return;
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
        LinearLayout cards = new LinearLayout(this);
        cards.setOrientation(LinearLayout.VERTICAL);
        cards.setPadding(0, dp(6), 0, dp(6));
        List<Env> sorted = new ArrayList<>();
        for (Env e : AccountLogic.filterAndSort(
                store.envs, "", "全部", AccountLogic.SORT_RECENT)) {
            if (AccountLogic.showQuota(e)) sorted.add(e);
        }
        final SheetForm[] form = new SheetForm[1];
        if (sorted.isEmpty()) {
            TextView empty = text(t("quota_board_empty"),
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
                    ? t("custom_platform") : e.platformTag, 11, cMuted(), false));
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
            LinearLayout.LayoutParams cardLp =
                    (LinearLayout.LayoutParams) card.getLayoutParams();
            if (cardLp != null) cardLp.setMargins(0, dp(5), 0, dp(5));
            card.setOnClickListener(v -> {
                if (form[0] != null) form[0].dialog.dismiss();
                showQuotaEdit(e);
            });
            cards.addView(card);
        }
        form[0] = showFormSheet(t("quota_board"),
                tf("quota_board_sub", sorted.size(), poolViews.size())
                        + (low > 0 ? tf("quota_board_low", low) : "")
                        + t("quota_board_hint"),
                cards, true, t("close"), cAccent(), () -> true,
                null, null, null);
    }

    private void showQuotaEdit(Env e) {
        EditText rem = decimalField(en() ? "Remaining (empty = unset)" : "剩余（空=未录入）",
                e.quotaRemaining < 0 ? "" : trimNum(e.quotaRemaining));
        EditText used = decimalField(en() ? "Used (empty = unset)" : "已用（空=未录入）",
                e.quotaUsed < 0 ? "" : trimNum(e.quotaUsed));
        EditText total = decimalField(en() ? "Total (empty = unset)" : "总额（空=未录入）",
                e.quotaTotal < 0 ? "" : trimNum(e.quotaTotal));
        EditText unit = textField(en() ? "Unit (% / tokens / times)" : "单位（% / tokens / 次）", e.quotaUnit);
        EditText reset = textField(en() ? "Reset time yyyy-MM-dd HH:mm (optional)" : "重置时间 yyyy-MM-dd HH:mm（可空）",
                e.quotaResetAt > 0 ? new java.text.SimpleDateFormat(
                        "yyyy-MM-dd HH:mm", java.util.Locale.ROOT)
                        .format(new java.util.Date(e.quotaResetAt)) : "");
        EditText note = textField(en() ? "Note" : "备注", e.quotaNote);
        String presetQuotaUrl = (e.quotaUrl == null
                || e.quotaUrl.trim().isEmpty()
                || AccountLogic.isPresetQuotaUrl(e.quotaUrl))
                ? AccountLogic.quotaUrlForPlatform(e.platformTag) : e.quotaUrl;
        EditText url = textField(en() ? "Quota page URL (for fetching)" : "额度页 URL（抓取用）", presetQuotaUrl);
        EditText selector = textField(en() ? "Extraction CSS selector (optional)" : "提取选择器 CSS（可空）", e.quotaSelector);
        EditText regex = textField(en() ? "Extraction regex, group 1 = number (optional)" : "提取正则 组1=数字（可空）", e.quotaRegex);
        Spinner regexTemplate = new Spinner(this);
        String[] templateLabels =
                new String[AccountLogic.QUOTA_REGEX_TEMPLATES.length + 1];
        templateLabels[0] = en() ? "Regex templates (tap to fill, editable; unverified)" : "正则模板示例（点选填入，可改；未在真实平台验证）";
        for (int i = 0; i < AccountLogic.QUOTA_REGEX_TEMPLATES.length; i++) {
            templateLabels[i + 1] = AccountLogic.QUOTA_REGEX_TEMPLATES[i][0];
        }
        regexTemplate.setAdapter(themedAdapter(templateLabels));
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
        Button openQuotaPage = ghostBtn(en() ? "Open quota page to verify (this account)" : "打开额度页核对（用本账号）", null);
        Button fetchCurrentPage = ghostBtn(en() ? "Fetch from current page (open usage panel first)" : "从当前页面抓取（先打开使用情况面板）", null);
        fetchCurrentPage.setTextColor(Color.WHITE);
        fetchCurrentPage.setTypeface(Typeface.DEFAULT_BOLD);
        fetchCurrentPage.setBackground(rippleBg(cAccent(), 0, 999));
        EditText threshold = decimalField(en() ? "Low-quota threshold (empty = off)" : "低额度提醒阈值（空=不提醒）",
                e.quotaThreshold < 0 ? "" : trimNum(e.quotaThreshold));
        TextView tip = tipText("");
        tip.setText((en() ? "Muse quota auto-fetches after login and updates "
                        + "the board on refresh/switch-back (menu can turn it off). "
                        + "Or open the usage panel and tap fetch-from-current-page. "
                        + "Templates are examples only, unverified on real platforms. "
                        + "Quota numbers are never prefilled."
                        : AccountLogic.quotaPageHint(e.platformTag))
                + "\nMuse 账号登录后会自动获取额度并更新看板，"
                + "每次刷新/切回账号自动刷新（菜单可关）。"
                + "也可打开使用情况面板后点「从当前页面抓取」手动校准。"
                + "或填 URL 后「打开额度页核对」看清数字"
                + "写法，再选正则模板"
                + "或自己改；模板只是示例，未在真实平台验证。"
                + (en() ? "" : "额度数字不预填，没录入就显示「未录入」。"));
        LinearLayout layout = vertical(tip,
                label(en() ? "Remaining" : "剩余"), rem,
                label(en() ? "Used" : "已用"), used,
                label(en() ? "Total" : "总额"), total,
                label(en() ? "Unit" : "单位"), unit,
                label(en() ? "Reset time" : "重置时间"), reset,
                label(en() ? "Note" : "备注"), note,
                label(en() ? "—— Auto-extraction ——" : "—— 自动提取 ——"),
                label(en() ? "Quota page URL" : "额度页 URL"),
                url, openQuotaPage, fetchCurrentPage,
                label(en() ? "Extraction CSS selector" : "提取选择器 CSS"), selector,
                label(en() ? "Regex template" : "正则模板"), styledSpinner(regexTemplate),
                label(en() ? "Extraction regex" : "提取正则"), regex,
                label(en() ? "Low-quota alert threshold" : "低额度提醒阈值"), threshold);
        final SheetForm[] form = new SheetForm[1];
        SheetAction save = () -> {
            try {
                e.quotaRemaining = parseQuotaField(rem);
                e.quotaUsed = parseQuotaField(used);
                e.quotaTotal = parseQuotaField(total);
                e.quotaThreshold = parseQuotaField(threshold);
                e.quotaResetAt = parseResetTime(reset.getText().toString().trim());
            } catch (Exception ex) {
                toast((en() ? "Bad quota format: " : "额度格式不对：")
                        + ex.getMessage());
                return false;
            }
            e.quotaUnit = unit.getText().toString().trim();
            e.quotaNote = note.getText().toString().trim();
            e.quotaUrl = url.getText().toString().trim();
            e.quotaSelector = selector.getText().toString().trim();
            e.quotaRegex = regex.getText().toString().trim();
            e.quotaUpdatedAt = System.currentTimeMillis();
            e.touch();
            store.save();
            toast(t("quota_saved"));
            return true;
        };
        openQuotaPage.setOnClickListener(v -> {
            String target = url.getText().toString().trim();
            if (target.isEmpty()) {
                toast(AccountLogic.quotaPageHint(e.platformTag));
                return;
            }
            if (save.run()) {
                if (form[0] != null) form[0].dialog.dismiss();
                toast(en() ? "Opening quota page with \u201c" + e.name
                                + "\u201d — check the number format, then come back"
                        : "正在用「" + e.name + "」打开额度页，"
                                + "看清额度数字的写法再回来配规则");
                switchToEnv(e, target, null, true);
            }
        });
        fetchCurrentPage.setOnClickListener(v -> {
            if (current != e || poolViews.get(e.uuid) == null) {
                toast(en() ? "Switch to \u201c" + e.name + "\u201d first, open "
                                + "Settings \u2192 General \u2192 Usage, then fetch"
                        : "先切到「" + e.name + "」账号，打开设置→通用→"
                                + "使用情况面板，再回来抓取");
                return;
            }
            if (save.run()) {
                if (form[0] != null) form[0].dialog.dismiss();
                extractQuotaNow(e);
            }
        });
        form[0] = showFormSheet(tf("quota_of", e.name),
                e.platformTag == null || e.platformTag.isEmpty()
                        ? t("custom_platform") : e.platformTag,
                layout, true, t("save"), cAccent(), save,
                t("save_and_fetch"), () -> {
                    if (!save.run()) return false;
                    fetchQuota(e);
                    return true;
                }, t("cancel"));
    }

    /** Open the account's configured quota page and extract on load. */
    private void fetchQuota(Env e) {
        if (e.quotaUrl == null || e.quotaUrl.trim().isEmpty()) {
            toast(AccountLogic.quotaPageHint(e.platformTag));
            return;
        }
        pendingQuotaUuid = e.uuid;
        toast(en() ? "Opening quota page with \u201c" + e.name + "\u201d…" : "正在用「" + e.name + "」打开额度页抓取…");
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
        MenuGroup g = new MenuGroup(t("keepalive_group"));
        for (int i = 1; i <= 10; i++) {
            final int cap = i;
            String sub = en()
                    ? (i == 1 ? "Single active, least memory"
                             : i == 3 ? "Recommended · 16GB RAM"
                            : i >= 8 ? "High memory · about 50-150MB per account"
                            : "About 50-150MB per account")
                    : (i == 1 ? "单活动，最省内存"
                             : i == 3 ? "推荐 · 16GB 运存"
                            : i >= 8 ? "内存占用高 · 每号约 50–150MB" : "每号约 50–150MB 内存");
            g.addBadge("layers", tf("n_accounts", cap), sub,
                    cap == pool.capacity() ? t("current") : null, () -> {
                        store.keepAliveCount = cap;
                        for (String evicted : pool.setCapacity(cap)) {
                            Env ev = store.byUuid(evicted);
                            if (ev != null && ev != current) destroyEnvView(ev);
                        }
                        store.save();
                        updateChrome();
                        toast(en() ? "Keep-alive set to " + cap : "保活数量已设为 " + cap);
                    });
        }
        List<MenuGroup> groups = new ArrayList<>();
        groups.add(g);
        showMenuSheet(t("keepalive_title"), t("keepalive_sub"),
                null, groups);
    }

    // ------------------------------------------------------------ groups / broadcast
    private void showGroups() {
        LinearLayout cards = new LinearLayout(this);
        cards.setOrientation(LinearLayout.VERTICAL);
        cards.setPadding(0, dp(6), 0, dp(6));
        final SheetForm[] form = new SheetForm[1];
        if (store.groups.isEmpty()) {
            TextView empty = text(t("groups_empty"), 14, cMuted(), false);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(32), dp(48), dp(32), dp(48));
            cards.addView(empty);
        }
        for (GroupChat g : store.groups) {
            LinearLayout card = cardLayout();
            LinearLayout.LayoutParams cardLp =
                    (LinearLayout.LayoutParams) card.getLayoutParams();
            if (cardLp != null) cardLp.setMargins(0, dp(5), 0, dp(5));
            card.addView(text(g.name, 17, cText(), true));
            TextView meta = text(tf("group_meta", g.memberUuids.size(),
                    g.messages.size()), 12, cMuted(), false);
            meta.setPadding(0, dp(4), 0, 0);
            card.addView(meta);
            card.setOnClickListener(v -> {
                if (form[0] != null) form[0].dialog.dismiss();
                showGroup(g);
            });
            card.setOnLongClickListener(v -> {
                if (form[0] != null) form[0].dialog.dismiss();
                List<MenuGroup> gs = new ArrayList<>();
                gs.add(new MenuGroup(t("group_actions"))
                        .add("user", t("edit_members"),
                                tf("n_accounts", g.memberUuids.size()),
                                () -> promptEditGroupMembers(g))
                        .add("export", t("export_history"),
                                tf("group_meta", 0, g.messages.size())
                                        .replaceFirst("^\\d+[^·]*· ", ""),
                                () -> shareText(g.exportHistoryText(),
                                        g.name + (en() ? " history" : " 历史"))));
                gs.add(new MenuGroup(t("menu_danger"))
                        .addDanger("trash", t("delete_group"),
                                t("delete_group_sub"), () -> {
                            store.groups.remove(g);
                            store.save();
                            toast(t("group_deleted"));
                            showGroups();
                        }));
                showMenuSheet(g.name, t("local_group"), null, gs);
                return true;
            });
            cards.addView(card);
        }
        form[0] = showFormSheet(t("groups_title"), null, cards, true,
                t("new_group"), cAccent(),
                () -> { promptNewGroup(); return true; },
                null, null, t("close"));
    }

    private void promptNewGroup() {
        EditText name = textField(t("group_name_hint"), "");
        LinearLayout layout = vertical(label(t("name")), name);
        showFormSheet(t("new_group_title"), t("local_group"), layout, false,
                t("next_pick_members"), cAccent(), () -> {
                    GroupChat g = GroupChat.create(name.getText().toString());
                    store.groups.add(g);
                    store.save();
                    promptEditGroupMembers(g);
                    return true;
                }, null, null, t("cancel"));
    }

    private void promptEditGroupMembers(GroupChat g) {
        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        List<CheckBox> boxes = new ArrayList<>();
        for (Env e : store.envs) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(8), dp(12), dp(8));
            row.setBackground(rippleBg(cTile(), cBorder(), 16));
            row.addView(avatarView(e, 36));
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setPadding(dp(12), 0, dp(8), 0);
            col.addView(text(e.name, 15, cText(), false));
            col.addView(text(e.platformTag == null || e.platformTag.isEmpty()
                    ? t("custom_platform") : e.platformTag, 11, cMuted(), false));
            row.addView(col, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            CheckBox box = styledCheck(new CheckBox(this));
            box.setChecked(g.memberUuids.contains(e.uuid));
            boxes.add(box);
            row.addView(box);
            row.setOnClickListener(v -> box.setChecked(!box.isChecked()));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, dp(4), 0, dp(4));
            row.setLayoutParams(lp);
            rows.addView(row);
        }
        showFormSheet(tf("pick_members", g.name), null, rows, true,
                t("save"), cAccent(), () -> {
                    g.memberUuids.clear();
                    for (int i = 0; i < store.envs.size(); i++) {
                        if (boxes.get(i).isChecked()) {
                            g.memberUuids.add(store.envs.get(i).uuid);
                        }
                    }
                    g.touch();
                    store.save();
                    toast(en() ? "Group \u201c" + g.name + "\u201d: "
                                    + g.memberUuids.size() + " members"
                            : "群组「" + g.name + "」共 "
                                    + g.memberUuids.size() + " 个成员");
                    showGroup(g);
                    return true;
                }, null, null, t("cancel"));
    }

    private void showGroup(GroupChat g) {
        TextView history = new TextView(this);
        history.setTextSize(13);
        StringBuilder sb = new StringBuilder();
        sb.append(en() ? "Members: " : "成员：");
        boolean first = true;
        for (String uuid : g.memberUuids) {
            Env e = store.byUuid(uuid);
            if (e == null) continue;
            if (!first) sb.append("、");
            sb.append(e.name);
            if (!e.platformTag.isEmpty()) sb.append('[').append(e.platformTag).append(']');
            first = false;
        }
        sb.append(en() ? "\nLocal group: messages stay on this device; "
                        + "broadcast fills each account's chat input in turn, "
                        + "never auto-sends.\n\n"
                        : "\n本地群组：消息只存本机；广播会把文本依次填入各账号"
                        + "聊天输入框，不自动发送，你逐个确认发送。\n\n");
        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat(
                "MM-dd HH:mm", java.util.Locale.ROOT);
        int from = Math.max(0, g.messages.size() - 100);
        for (int i = from; i < g.messages.size(); i++) {
            GroupChat.Message m = g.messages.get(i);
            sb.append('[').append(fmt.format(new java.util.Date(m.ts))).append("] ")
                    .append(m.sender).append("：").append(m.text).append('\n');
        }
        if (g.messages.isEmpty()) sb.append(en() ? "(no messages yet)" : "（暂无消息）");
        history.setText(sb.toString());
        history.setTextColor(cText());
        history.setBackground(rounded(cTile(), cBorder(), 14));
        history.setPadding(dp(14), dp(12), dp(14), dp(12));
        history.setTextIsSelectable(true);
        EditText input = multiField(en()
                ? "Message (to group / broadcast-fill to accounts)"
                : "输入消息（发到本地群 / 广播填充到各账号）", "", 2, 4);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.addView(history);
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        inputLp.setMargins(0, dp(10), 0, 0);
        input.setLayoutParams(inputLp);
        layout.addView(input);
        showFormSheet(g.name, t("local_group"), layout, true,
                t("send_to_group"), cAccent(), () -> {
                    String text = input.getText().toString().trim();
                    if (text.isEmpty()) {
                        toast(en() ? "Type a message first" : "先输入消息");
                        return false;
                    }
                    g.addMessage(en() ? "Me" : "我", text);
                    store.save();
                    showGroup(g);
                    return true;
                }, t("broadcast_to_accounts"), () -> {
                    String text = input.getText().toString().trim();
                    if (text.isEmpty()) {
                        toast(en() ? "Type a message to broadcast first"
                                : "先输入要广播的消息");
                        return false;
                    }
                    if (g.memberUuids.isEmpty()) {
                        toast(en() ? "Group has no members yet" : "群里还没有成员");
                        return false;
                    }
                    g.addMessage(en() ? "Me (broadcast)" : "我（广播）", text);
                    store.save();
                    startBroadcast(g, text);
                    return true;
                }, t("close"));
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
        toast(en() ? "Broadcast started: " + broadcastQueue.size()
                        + " accounts; review and send manually, then tap Broadcast for the next"
                : "广播开始：共 " + broadcastQueue.size()
                        + " 个账号，逐个填入，你确认后手动发送，再点「广播▶」下一个");
        broadcastStep();
    }

    private void broadcastNext() {
        if (broadcastQueue == null) return;
        broadcastIdx++;
        if (broadcastIdx >= broadcastQueue.size()) {
            endBroadcast();
            toast(en() ? "Broadcast done" : "广播完成");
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
                                toast(en() ? "Filled \u201c" + e.name
                                                + "\u201d input; review, send manually, then tap Broadcast"
                                        : "已填入「" + e.name + "」输入框，"
                                                + "请检查并手动发送，然后点「广播▶」");
                            } else {
                                toast(en() ? "No chat input found in \u201c"
                                                + e.name + "\u201d (log in and open chat first); tap Broadcast to skip"
                                        : "「" + e.name + "」没找到聊天输入框"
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
            toast(en() ? "Copied to clipboard" : "已复制到剪贴板");
        }
    }


    // ------------------------------------------------------------ approval & auto-allow
    /**
     * Poll pooled (running) accounts for approval cards.
     * When Muse auto-approval is active for an account, dispatches a trusted
     * tap (MotionEvent when laid out, JS click fallback for pooled views)
     * inside muse.ai approval cards and logs the action. Otherwise runs the
     * read-only detection + alert reminder.
     */
    private void pollApprovalCards() {
        if (current == null || store == null) return;
        String detectScript = AccountLogic.approvalDetectScript(store.approvalKeywords);
        String autoScript = AccountLogic.museAutoApproveScript(
                store.approvalKeywords, true);
        for (Map.Entry<String, WebView> en
                : new ArrayList<>(poolViews.entrySet())) {
            Env e = store.byUuid(en.getKey());
            WebView wv = en.getValue();
            if (e == null || wv == null) continue;
            // Never run approval detection/auto-click scripts on
            // login/signup pages (e.g. Meta 完成账户创建 确认 step).
            if (AccountLogic.isAuthFlowUrl(wv.getUrl())) continue;
            if (!AccountLogic.canRunInBackground(e, current)) continue;
            if (!Boolean.TRUE.equals(pageFinished.get(e.uuid))) continue;
            boolean auto = AccountLogic.effectiveAutoApprove(
                    e, store.approvalAutoClick);
            if (!auto && !store.approvalDetectEnabled) continue;
            if (auto) {
                wv.evaluateJavascript(autoScript, value -> {
                    String raw = decodeJsString(value);
                    if (raw == null || raw.isEmpty()) return;
                    try {
                        org.json.JSONObject res = new org.json.JSONObject(raw);
                        if (!"click".equals(res.optString("action"))) return;
                        String label = res.optString("label", "Allow");
                        String tsToken = res.optString("ts", "");
                        String cdKey = e.uuid + "|" + label;
                        long now = System.currentTimeMillis();
                        Long prev = autoApproveCooldown.get(cdKey);
                        if (prev != null && now - prev < 2500L) return;
                        autoApproveCooldown.put(cdKey, now);
                        double cx = res.optDouble("cx", -1);
                        double cy = res.optDouble("cy", -1);
                        double vw = res.optDouble("vw", 0);
                        double vh = res.optDouble("vh", 0);
                        boolean tapped = dispatchWebViewTrustedTap(
                                wv, cx, cy, vw, vh);
                        if (!tapped || res.optInt("tries", 0) >= 1) {
                            wv.evaluateJavascript(
                                    AccountLogic.museAutoApproveFallbackClickScript(tsToken),
                                    null);
                        }
                        Integer oldCnt = autoApprovedCounts.get(e.uuid);
                        autoApprovedCounts.put(e.uuid, (oldCnt == null ? 0 : oldCnt) + 1);
                        String timeStr = new java.text.SimpleDateFormat(
                                "HH:mm:ss", java.util.Locale.ROOT)
                                .format(new java.util.Date(now));
                        autoApproveLogs.add(0, timeStr + " · " + e.name
                                + " [" + label + "] · "
                                + res.optString("host", "muse.ai"));
                        while (autoApproveLogs.size() > 30) {
                            autoApproveLogs.remove(autoApproveLogs.size() - 1);
                        }
                        if (e.approvalPendingAt > 0) {
                            e.approvalPendingAt = 0;
                            e.approvalPendingText = "";
                            store.save();
                        }
                        refreshApprovalBanner();
                        if (homeVisible) refreshHome();
                        toast(en() ? "⚡ Auto-allowed \u201c" + e.name + "\u201d (" + label + ")"
                                : "⚡ 已自动允许「" + e.name + "」（" + label + "）");
                    } catch (Exception ignored) {
                    }
                });
                continue;
            }
            wv.evaluateJavascript(detectScript, value -> {
                String r = decodeJsString(value);
                boolean found = r.startsWith("approval:");
                if (found && e.approvalPendingAt == 0) {
                    e.approvalPendingAt = System.currentTimeMillis();
                    e.approvalPendingText = r.substring("approval:".length());
                    store.save();
                    toast(en() ? "⚠ Suspected approval card in \u201c"
                                    + e.name + "\u201d (" + e.approvalPendingText
                                    + "); tap the approval button to handle it manually"
                            : "⚠「" + e.name + "」出现疑似审批卡（"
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

    /** Synthesize a trusted touch tap at viewport CSS coordinates if laid out. */
    private boolean dispatchWebViewTrustedTap(WebView wv, double cx, double cy,
                                              double vw, double vh) {
        if (wv == null || vw <= 0 || vh <= 0 || cx < 0 || cy < 0) return false;
        int w = wv.getWidth();
        int h = wv.getHeight();
        if (w <= 0 || h <= 0 || wv.getVisibility() != View.VISIBLE) return false;
        float x = (float) (cx / vw * w);
        float y = (float) (cy / vh * h);
        long downTime = android.os.SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(
                downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0);
        MotionEvent up = MotionEvent.obtain(
                downTime, downTime + 35, MotionEvent.ACTION_UP, x, y, 0);
        try {
            boolean dOk = wv.dispatchTouchEvent(down);
            boolean uOk = wv.dispatchTouchEvent(up);
            return dOk || uOk;
        } finally {
            down.recycle();
            up.recycle();
        }
    }

    private void refreshApprovalBanner() {
        if (approvalBtn == null) return;
        int count = 0;
        for (Env e : store.envs) if (e.approvalPendingAt > 0) count++;
        approvalBtn.setVisibility(count > 0 ? View.VISIBLE : View.GONE);
        approvalBtn.setText(count > 1 ? t("approval_btn") + "×" + count : t("approval_btn"));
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
        toast(en() ? "Jumped to \u201c" + target.name + "\u201d — tap Allow/Approve on the card yourself" : "已跳到「" + target.name + "」，请手动点审批卡上的允许/批准");
        openAccount(target);
    }

    private void showApprovalSettings() {
        CheckBox autoBox = styledCheck(new CheckBox(this));
        autoBox.setText(en()
                ? "⚡ Muse auto-allow (automatically tap Allow)"
                : "⚡ Muse 全自动审批（自动点允许）");
        autoBox.setChecked(store.approvalAutoClick);
        CheckBox enableBox = styledCheck(new CheckBox(this));
        enableBox.setText(en() ? "Enable approval-card detection & alerts when manual"
                : "未开启自动审批时检测并标红提醒");
        enableBox.setChecked(store.approvalDetectEnabled);
        EditText keywords = textField(en() ? "Button keywords (comma-separated)"
                        : "按钮关键词（逗号分隔）",
                store.approvalKeywords);
        TextView tip = tipText(en()
                ? "When Muse auto-allow is ON, Allow/Approve buttons on muse.ai "
                        + "approval cards are tapped automatically (~1.8s poll). "
                        + "Notification/mic/cookie prompts are excluded, and you "
                        + "can override per account. Note: background accounts "
                        + "with a different proxy stay paused until opened."
                : "开启「Muse 全自动审批」后，muse.ai 出现审批卡时自动点击允许（约 1.8 秒探测），"
                        + "无需手动确认；已排除通知/定位/麦克风等权限弹窗，也可在账号编辑页单独开关。\n"
                        + "注：不同代理出口的后台账号会暂停以防串代理，切到前台后自动处理。");
        LinearLayout layout = vertical(tip, autoBox, enableBox,
                label(en() ? "Keywords" : "关键词"), keywords,
                label(en() ? "Recent auto-approvals (" + autoApproveLogs.size() + ")"
                        : "最近自动审批记录（" + autoApproveLogs.size() + "）"));
        if (autoApproveLogs.isEmpty()) {
            layout.addView(tipText(en() ? "No auto-approvals yet" : "暂无自动审批记录"));
        } else {
            StringBuilder sb = new StringBuilder();
            for (String line : autoApproveLogs) sb.append(line).append('\n');
            TextView logTv = text(sb.toString().trim(), 12, cText(), false);
            logTv.setPadding(dp(12), dp(10), dp(12), dp(10));
            logTv.setBackground(rounded(cTile(), cBorder(), 14));
            layout.addView(logTv);
        }
        showFormSheet(t("approval_settings"), null, layout, false,
                t("save"), cAccent(), () -> {
                    store.approvalAutoClick = autoBox.isChecked();
                    store.approvalDetectEnabled = enableBox.isChecked();
                    String kw = keywords.getText().toString().trim();
                    store.approvalKeywords = kw.isEmpty()
                            ? AccountLogic.DEFAULT_APPROVAL_KEYWORDS : kw;
                    if (!store.approvalDetectEnabled && !store.approvalAutoClick) {
                        for (Env e : store.envs) {
                            e.approvalPendingAt = 0;
                            e.approvalPendingText = "";
                        }
                    }
                    store.save();
                    refreshApprovalBanner();
                    if (homeVisible) refreshHome();
                    else refreshAutoApprovePill();
                    toast(t("approval_saved"));
                    return true;
                },
                autoApproveLogs.isEmpty() ? null : (en() ? "Clear log" : "清空记录"),
                autoApproveLogs.isEmpty() ? null : () -> {
                    autoApproveLogs.clear();
                    autoApprovedCounts.clear();
                    if (homeVisible) refreshHome();
                    toast(en() ? "Cleared" : "已清空记录");
                    return true;
                }, t("cancel"));
    }

    // ------------------------------------------------------------ appearance page
    private void showAppearance() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        final SheetForm[] form = new SheetForm[1];
        Runnable reopen = () -> {
            if (form[0] != null) form[0].dialog.dismiss();
            showAppearance();
        };

        body.addView(label(t("dark_mode")));
        String[][] modes = {
                {Appearance.MODE_SYSTEM, t("mode_system"),
                        en() ? "Currently " + (systemNight() ? "dark" : "light")
                                : "当前为" + (systemNight() ? "深色" : "浅色")},
                {Appearance.MODE_LIGHT, t("mode_light"), ""},
                {Appearance.MODE_DARK, t("mode_dark"), ""}};
        for (String[] m : modes) {
            final String mode = m[0];
            body.addView(optionRow(m[1], m[2], 0, 0,
                    mode.equals(uiMode), () -> {
                        setAppearance(mode, null, null);
                        reopen.run();
                    }));
        }

        body.addView(label(t("theme")));
        for (Appearance.Palette pal : Appearance.themes()) {
            body.addView(optionRow(pal.name(uiLang),
                    Appearance.DEFAULT_THEME.equals(pal.id)
                            ? (en() ? "Default" : "默认") : "",
                    pal.brand2, pal.brand3,
                    pal.id.equals(uiThemeId), () -> {
                        setAppearance(null, pal.id, null);
                        reopen.run();
                    }));
        }

        body.addView(label(t("ui_language")));
        body.addView(optionRow(t("lang_zh"),
                en() ? "Interface in Chinese" : "界面显示中文", 0, 0,
                Appearance.LANG_ZH.equals(uiLang), () -> {
                    setAppearance(null, null, Appearance.LANG_ZH);
                    reopen.run();
                }));
        body.addView(optionRow(t("lang_en"),
                en() ? "Interface in English" : "界面显示英文", 0, 0,
                Appearance.LANG_EN.equals(uiLang), () -> {
                    setAppearance(null, null, Appearance.LANG_EN);
                    reopen.run();
                }));
        body.addView(tipText(en()
                ? "Interface language only — each environment's fingerprint "
                        + "language, quota-fetch keywords and approval keywords "
                        + "are unaffected."
                : "只改界面语言：各环境的指纹语言、额度抓取关键词、审批检测关键词"
                        + "都不受影响。"));

        form[0] = showFormSheet(t("appearance_title"), t("appearance_sub"),
                body, true, t("close"), cAccent(), () -> true,
                null, null, null);
    }

    // ------------------------------------------------------------ cloud sync
    // Cloudflare Worker account sync (protocol in CloudSync.java).
    // Requests use Proxy.NO_PROXY on the direct system network: they never
    // go through any account's proxy/node (ProxyController only affects
    // WebViews anyway), so sync traffic cannot mix account IPs.
    private final java.util.concurrent.atomic.AtomicBoolean cloudSyncBusy =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private TextView cloudStatusView;
    private String cachedSyncPassword;
    private String lastSeenSyncFingerprint;
    private long lastSyncChangeAt;
    private volatile boolean activityResumed;
    private long lastCloudPollAt;

    private SharedPreferences cloudPrefs() {
        return getSharedPreferences("cloud_sync", MODE_PRIVATE);
    }

    private boolean cloudSyncAutoEnabled() {
        return cloudPrefs().getBoolean("auto", false);
    }

    private boolean cloudConfigured() {
        SharedPreferences sp = cloudPrefs();
        return !sp.getString("workerUrl", "").isEmpty()
                && CloudSync.isValidSyncId(sp.getString("syncId", ""))
                && !decryptStoredSyncPassword().isEmpty();
    }

    private String formatSyncTime(long ts) {
        if (ts <= 0) return t("sync_never");
        return new java.text.SimpleDateFormat("MM-dd HH:mm",
                java.util.Locale.ROOT).format(new java.util.Date(ts));
    }

    private String cloudSyncMenuSubtitle() {
        if (!cloudConfigured()) return t("menu_cloud_sync_sub_unset");
        SharedPreferences sp = cloudPrefs();
        return tf("menu_cloud_sync_sub",
                formatSyncTime(sp.getLong("lastSyncAt", 0)),
                t(sp.getBoolean("auto", false) ? "enabled" : "disabled"));
    }

    private String cloudStatusText() {
        SharedPreferences sp = cloudPrefs();
        StringBuilder sb = new StringBuilder();
        long last = sp.getLong("lastSyncAt", 0);
        sb.append(last > 0 ? tf("sync_last", formatSyncTime(last))
                : t("sync_never"));
        long cloudAt = sp.getLong("cloudUpdatedAt", 0);
        sb.append('\n').append(cloudAt > 0
                ? tf("sync_cloud_meta", formatSyncTime(cloudAt),
                        sp.getString("cloudDevice", ""))
                : t("sync_cloud_unknown"));
        String status = sp.getString("lastStatus", "");
        if (status != null && !status.isEmpty()) {
            sb.append('\n').append(status);
        }
        return sb.toString();
    }

    private void setCloudStatus(String status) {
        cloudPrefs().edit().putString("lastStatus", status).apply();
        runOnUiThread(() -> {
            if (cloudStatusView != null) {
                cloudStatusView.setText(cloudStatusText());
            }
        });
    }

    // Password at rest: AES-GCM key in AndroidKeyStore, ciphertext in prefs.
    private SecretKey syncPasswordKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        String alias = "persona_cloud_sync_pw";
        if (ks.containsAlias(alias)) {
            return ((KeyStore.SecretKeyEntry) ks.getEntry(alias, null))
                    .getSecretKey();
        }
        KeyGenerator gen = KeyGenerator.getInstance(
                android.security.keystore.KeyProperties.KEY_ALGORITHM_AES,
                "AndroidKeyStore");
        gen.init(new android.security.keystore.KeyGenParameterSpec.Builder(
                alias,
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT
                        | android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(android.security.keystore.KeyProperties
                        .BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore
                        .KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return gen.generateKey();
    }

    private String encryptSyncPassword(String password) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, syncPasswordKey());
            byte[] iv = cipher.getIV();
            byte[] data = cipher.doFinal(
                    password.getBytes(StandardCharsets.UTF_8));
            byte[] joined = new byte[iv.length + data.length];
            System.arraycopy(iv, 0, joined, 0, iv.length);
            System.arraycopy(data, 0, joined, iv.length, data.length);
            return Base64.getEncoder().encodeToString(joined);
        } catch (Exception e) {
            return "";
        }
    }

    private String decryptStoredSyncPassword() {
        if (cachedSyncPassword != null) return cachedSyncPassword;
        String stored = cloudPrefs().getString("passwordEnc", "");
        if (stored == null || stored.isEmpty()) return "";
        try {
            byte[] joined = Base64.getDecoder().decode(stored);
            byte[] iv = java.util.Arrays.copyOfRange(joined, 0, 12);
            byte[] data = java.util.Arrays.copyOfRange(joined, 12, joined.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, syncPasswordKey(),
                    new GCMParameterSpec(128, iv));
            cachedSyncPassword = new String(cipher.doFinal(data),
                    StandardCharsets.UTF_8);
            return cachedSyncPassword;
        } catch (Exception e) {
            return "";
        }
    }

    /** Validate + persist config. Returns {worker, syncId, password} or null. */
    private String[] saveCloudConfig(String workerRaw, String syncIdRaw,
                                     String password, boolean auto) {
        String worker;
        try {
            worker = CloudSync.normalizeWorkerUrl(workerRaw, en());
        } catch (IllegalArgumentException e) {
            toast(e.getMessage());
            return null;
        }
        String syncId = syncIdRaw == null ? "" : syncIdRaw.trim();
        if (!CloudSync.isValidSyncId(syncId)) {
            toast(t("sync_bad_id"));
            return null;
        }
        if (password == null || password.isEmpty()) {
            toast(t("sync_password_empty"));
            return null;
        }
        String enc = encryptSyncPassword(password);
        if (enc.isEmpty()) {
            toast(en() ? "Could not store password securely (KeyStore error)"
                    : "密码安全存储失败（KeyStore 错误）");
            return null;
        }
        cachedSyncPassword = password;
        cloudPrefs().edit()
                .putString("workerUrl", worker)
                .putString("syncId", syncId)
                .putString("passwordEnc", enc)
                .putBoolean("auto", auto)
                .apply();
        return new String[]{worker, syncId, password};
    }

    private void showCloudSync() {
        SharedPreferences sp = cloudPrefs();
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        LinearLayout statusCard = new LinearLayout(this);
        statusCard.setOrientation(LinearLayout.VERTICAL);
        statusCard.setBackground(softGradient(16));
        statusCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        statusCard.addView(text(t("sync_status"), 12, cMuted(), true));
        cloudStatusView = text(cloudStatusText(), 13, cText(), false);
        cloudStatusView.setLineSpacing(0, 1.25f);
        cloudStatusView.setPadding(0, dp(4), 0, 0);
        statusCard.addView(cloudStatusView);
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.setMargins(0, dp(8), 0, dp(4));
        statusCard.setLayoutParams(statusLp);
        body.addView(statusCard);

        EditText workerInput = textField(t("sync_worker_hint"),
                sp.getString("workerUrl", ""));
        workerInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI);
        EditText idInput = textField(t("sync_id_hint"),
                sp.getString("syncId", ""));
        EditText passInput = textField(t("sync_password_hint"),
                decryptStoredSyncPassword());
        passInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        CheckBox showPass = styledCheck(new CheckBox(this));
        showPass.setText(t("show_password"));
        showPass.setOnCheckedChangeListener((v, checked) -> {
            int pos = passInput.getSelectionStart();
            passInput.setInputType(InputType.TYPE_CLASS_TEXT | (checked
                    ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    : InputType.TYPE_TEXT_VARIATION_PASSWORD));
            passInput.setSelection(Math.max(0, pos));
        });
        CheckBox autoBox = styledCheck(new CheckBox(this));
        autoBox.setText(t("sync_auto") + " · " + t("sync_auto_sub"));
        autoBox.setChecked(sp.getBoolean("auto", false));

        Button genBtn = ghostBtn(t("generate"), v -> {
            idInput.setText(CloudSync.randomSyncId());
            toast(t("sync_id_generated"));
        });
        Button copyIdBtn = ghostBtn(t("copy"), v -> {
            copyToClipboard(idInput.getText().toString().trim());
            toast(t("copied"));
        });
        LinearLayout idRow = new LinearLayout(this);
        idRow.setOrientation(LinearLayout.HORIZONTAL);
        idRow.setGravity(Gravity.CENTER_VERTICAL);
        idRow.addView(idInput, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        LinearLayout.LayoutParams genLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        genLp.setMargins(dp(8), 0, 0, 0);
        genBtn.setLayoutParams(genLp);
        idRow.addView(genBtn);
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        copyLp.setMargins(dp(8), 0, 0, 0);
        copyIdBtn.setLayoutParams(copyLp);
        idRow.addView(copyIdBtn);

        TextView httpWarn = tipText(t("sync_http_warn"));
        httpWarn.setTextColor(0xFFB26A00);
        Runnable refreshWarn = () -> httpWarn.setVisibility(
                CloudSync.isHttpLocalhost(workerInput.getText().toString())
                        ? View.VISIBLE : View.GONE);
        workerInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence a, int b, int c, int d) {}
            @Override public void onTextChanged(CharSequence a, int b, int c, int d) {}
            @Override public void afterTextChanged(Editable a) { refreshWarn.run(); }
        });
        refreshWarn.run();

        body.addView(label(t("sync_worker")));
        body.addView(workerInput);
        body.addView(httpWarn);
        body.addView(label(t("sync_id")));
        body.addView(idRow);
        body.addView(label(t("sync_password")));
        body.addView(passInput);
        body.addView(showPass);
        body.addView(autoBox);

        java.util.function.Supplier<String[]> readConfig = () ->
                saveCloudConfig(workerInput.getText().toString(),
                        idInput.getText().toString(),
                        passInput.getText().toString(),
                        autoBox.isChecked());

        Button uploadBtn = primaryBtn(t("sync_upload"), cAccent(), v -> {
            String[] cfg = readConfig.get();
            if (cfg != null) doCloudUpload(cfg, false, true);
        });
        LinearLayout.LayoutParams upLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        upLp.setMargins(0, dp(14), 0, 0);
        uploadBtn.setLayoutParams(upLp);
        body.addView(uploadBtn);

        Button downloadBtn = ghostBtn(t("sync_download"), v -> {
            String[] cfg = readConfig.get();
            if (cfg != null) doCloudDownload(cfg, true);
        });
        LinearLayout.LayoutParams dlLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        dlLp.setMargins(0, dp(8), 0, 0);
        downloadBtn.setLayoutParams(dlLp);
        body.addView(downloadBtn);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button testBtn = ghostBtn(t("sync_test"), v -> {
            String worker;
            try {
                worker = CloudSync.normalizeWorkerUrl(
                        workerInput.getText().toString(), en());
            } catch (IllegalArgumentException e) {
                toast(e.getMessage());
                return;
            }
            doCloudHealthCheck(worker);
        });
        row.addView(testBtn, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button clearBtn = ghostBtn(t("sync_clear_cloud"), v -> {
            String[] cfg = readConfig.get();
            if (cfg == null) return;
            confirmSheet(t("sync_clear_cloud"),
                    en() ? "Delete the encrypted blob stored on the Worker? "
                            + "Local accounts are unaffected. Other devices "
                            + "will no longer be able to download it."
                            : "删除 Worker 上保存的加密数据？本机账号不受影响，"
                            + "其他设备将无法再下载这份数据。",
                    t("delete"), true, () -> doCloudDelete(cfg));
        });
        clearBtn.setTextColor(0xFFE5484D);
        LinearLayout.LayoutParams clearLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        clearLp.setMargins(dp(8), 0, 0, 0);
        clearBtn.setLayoutParams(clearLp);
        row.addView(clearBtn);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(0, dp(8), 0, 0);
        row.setLayoutParams(rowLp);
        body.addView(row);
        body.addView(tipText(t("sync_note")));

        SheetForm form = showFormSheet(t("sync_title"), t("sync_sub"),
                body, true, t("sync_save_config"), cAccent(), () -> {
                    if (readConfig.get() == null) return false;
                    toast(t("sync_config_saved"));
                    if (cloudStatusView != null) {
                        cloudStatusView.setText(cloudStatusText());
                    }
                    return true;
                }, null, null, t("close"));
        form.dialog.setOnDismissListener(d -> cloudStatusView = null);
    }

    // ---- HTTP (direct system network, Proxy.NO_PROXY)
    private static class HttpResult {
        final int code;
        final String body;
        HttpResult(int code, String body) { this.code = code; this.body = body; }
    }

    private HttpResult cloudHttp(String method, String url, String token,
                                 String jsonBody) throws Exception {
        HttpURLConnection conn = (HttpURLConnection)
                new URL(url).openConnection(Proxy.NO_PROXY);
        conn.setRequestMethod(method);
        conn.setConnectTimeout(10_000);
        conn.setReadTimeout(20_000);
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("User-Agent", "Persona/0.5.1 (Android)");
        if (token != null) {
            conn.setRequestProperty("Authorization", "Bearer " + token);
        }
        if (jsonBody != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(bytes);
            }
        }
        int code = conn.getResponseCode();
        InputStream in = code >= 400 ? conn.getErrorStream()
                : conn.getInputStream();
        String body = "";
        if (in != null) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
                if (bos.size() > 20 * 1024 * 1024) {
                    throw new Exception(en() ? "Cloud data too large"
                            : "云端数据过大");
                }
            }
            in.close();
            body = bos.toString("UTF-8");
        }
        conn.disconnect();
        return new HttpResult(code, body);
    }

    private String cloudErrorMessage(HttpResult r) {
        if (r.code == 401 || r.code == 403) return t("sync_wrong_password");
        if (r.code == 404) return t("sync_no_cloud");
        if (r.code == 413) {
            return en() ? "Data too large for the Worker (HTTP 413)"
                    : "数据过大，Worker 拒绝保存（HTTP 413）";
        }
        if (r.code == 429) {
            return en() ? "Too many requests, try again later (HTTP 429)"
                    : "请求太频繁，请稍后再试（HTTP 429）";
        }
        String snippet = r.body == null ? "" : r.body.trim();
        if (snippet.length() > 120) snippet = snippet.substring(0, 120) + "…";
        return tf("sync_server_error", r.code, snippet);
    }

    private void cloudToast(String msg) {
        runOnUiThread(() -> toast(msg));
    }

    private void doCloudHealthCheck(String worker) {
        if (!cloudSyncBusy.compareAndSet(false, true)) {
            toast(t("sync_busy"));
            return;
        }
        new Thread(() -> {
            try {
                HttpResult r = cloudHttp("GET",
                        CloudSync.healthUrl(worker), null, null);
                if (r.code >= 200 && r.code < 300) {
                    setCloudStatus(t("sync_health_ok"));
                    cloudToast(t("sync_health_ok"));
                } else {
                    String msg = tf("sync_health_fail", cloudErrorMessage(r));
                    setCloudStatus(msg);
                    cloudToast(msg);
                }
            } catch (Exception e) {
                String msg = tf("sync_health_fail",
                        tf("sync_network_error", String.valueOf(e.getMessage())));
                setCloudStatus(msg);
                cloudToast(msg);
            } finally {
                cloudSyncBusy.set(false);
            }
        }, "cloud-health").start();
    }

    private void doCloudDelete(String[] cfg) {
        if (!cloudSyncBusy.compareAndSet(false, true)) {
            toast(t("sync_busy"));
            return;
        }
        new Thread(() -> {
            try {
                String token = CloudSync.tokenFor(cfg[1], cfg[2]);
                HttpResult r = cloudHttp("DELETE",
                        CloudSync.syncUrl(cfg[0], cfg[1]), token, null);
                if ((r.code >= 200 && r.code < 300) || r.code == 404) {
                    cloudPrefs().edit()
                            .putLong("cloudUpdatedAt", 0)
                            .putString("cloudDevice", "")
                            .putString("baselineFingerprint", "")
                            .apply();
                    setCloudStatus(t("sync_cleared"));
                    cloudToast(t("sync_cleared"));
                } else {
                    String msg = cloudErrorMessage(r);
                    setCloudStatus(msg);
                    cloudToast(msg);
                }
            } catch (Exception e) {
                String msg = tf("sync_network_error",
                        String.valueOf(e.getMessage()));
                setCloudStatus(msg);
                cloudToast(msg);
            } finally {
                cloudSyncBusy.set(false);
            }
        }, "cloud-delete").start();
    }

    /**
     * Upload all accounts + groups, encrypted. Unless force, first checks
     * the cloud: manual uploads warn before overwriting newer cloud data;
     * auto uploads pull-merge it first so nothing is lost.
     */
    private void doCloudUpload(String[] cfg, boolean force, boolean manual) {
        if (!cloudSyncBusy.compareAndSet(false, true)) {
            if (manual) toast(t("sync_busy"));
            return;
        }
        if (manual) toast(t("sync_uploading"));
        new Thread(() -> {
            boolean[] released = {false};
            try {
                String token = CloudSync.tokenFor(cfg[1], cfg[2]);
                String url = CloudSync.syncUrl(cfg[0], cfg[1]);
                if (!force) {
                    HttpResult check = cloudHttp("GET", url, token, null);
                    if (check.code == 200) {
                        CloudSync.Remote remote =
                                CloudSync.parseRemote(check.body);
                        long known = cloudPrefs().getLong("cloudUpdatedAt", 0);
                        if (remote.updatedAt > known) {
                            if (manual) {
                                cloudSyncBusy.set(false);
                                released[0] = true;
                                runOnUiThread(() -> confirmSheet(
                                        t("sync_upload"),
                                        (en() ? "The cloud has newer data ("
                                                + formatSyncTime(remote.updatedAt)
                                                + ", device " + remote.device
                                                + "). Download & merge first is "
                                                + "recommended; uploading now "
                                                + "overwrites it."
                                                : "云端有较新数据（"
                                                + formatSyncTime(remote.updatedAt)
                                                + "，设备 " + remote.device
                                                + "）。建议先下载合并；直接上传会覆盖它。"),
                                        en() ? "Upload anyway" : "仍要上传覆盖",
                                        true,
                                        () -> doCloudUpload(cfg, true, true)));
                                return;
                            }
                            // auto: pull-merge newer cloud data, then upload
                            String plain = decryptCloudBlob(remote, cfg[2]);
                            List<Env> incoming = SyncFormat.parseExport(plain);
                            List<GroupChat> groups = SyncFormat.parseGroups(plain);
                            pendingCloudPool = SyncFormat.parsePool(plain);
                            mergeCloudOnUiAndWait(incoming, groups, remote);
                        }
                    } else if (check.code != 404) {
                        String msg = cloudErrorMessage(check);
                        setCloudStatus(msg);
                        if (manual) cloudToast(msg);
                        return;
                    }
                }
                String fingerprint = CloudSync.localFingerprint(
                        store.envs, store.groups, store.pool);
                List<Env> snapshot = new ArrayList<>(store.envs);
                collectCookies(snapshot);
                String plain = SyncFormat.buildExport(snapshot, true,
                        SingBoxManager.FLAVOR, store.groups, true, store.pool);
                String encrypted = SyncCrypto.encrypt(plain, cfg[2]);
                long now = System.currentTimeMillis();
                String body = CloudSync.buildPutBody(
                        CloudSync.encodeBlobText(encrypted), now,
                        CloudSync.DEVICE);
                HttpResult r = cloudHttp("PUT", url, token, body);
                if (r.code >= 200 && r.code < 300) {
                    cloudPrefs().edit()
                            .putLong("lastSyncAt", now)
                            .putLong("lastUploadAt", now)
                            .putLong("cloudUpdatedAt", now)
                            .putString("cloudDevice", CloudSync.DEVICE)
                            .putString("baselineFingerprint", fingerprint)
                            .apply();
                    setCloudStatus(tf("sync_uploaded", snapshot.size()));
                    if (manual) {
                        cloudToast(tf("sync_uploaded", snapshot.size()));
                    }
                } else {
                    String msg = cloudErrorMessage(r);
                    setCloudStatus(msg);
                    if (manual) cloudToast(msg);
                }
            } catch (Exception e) {
                String msg = tf("sync_network_error",
                        String.valueOf(e.getMessage()));
                setCloudStatus(msg);
                if (manual) cloudToast(msg);
            } finally {
                if (!released[0]) cloudSyncBusy.set(false);
            }
        }, "cloud-upload").start();
    }

    private String decryptCloudBlob(CloudSync.Remote remote, String password)
            throws Exception {
        String encrypted = CloudSync.decodeBlobText(remote.blob);
        return SyncCrypto.decrypt(encrypted, password);
    }

    /** Download; manual shows a preview sheet, auto merges if cloud newer. */
    private void doCloudDownload(String[] cfg, boolean manual) {
        if (!cloudSyncBusy.compareAndSet(false, true)) {
            if (manual) toast(t("sync_busy"));
            return;
        }
        if (manual) toast(t("sync_downloading"));
        new Thread(() -> {
            boolean[] released = {false};
            try {
                String token = CloudSync.tokenFor(cfg[1], cfg[2]);
                HttpResult r = cloudHttp("GET",
                        CloudSync.syncUrl(cfg[0], cfg[1]), token, null);
                if (r.code == 404) {
                    setCloudStatus(t("sync_no_cloud"));
                    if (manual) cloudToast(t("sync_no_cloud"));
                    return;
                }
                if (r.code < 200 || r.code >= 300) {
                    String msg = cloudErrorMessage(r);
                    setCloudStatus(msg);
                    if (manual) cloudToast(msg);
                    return;
                }
                CloudSync.Remote remote = CloudSync.parseRemote(r.body);
                long known = cloudPrefs().getLong("cloudUpdatedAt", 0);
                if (!manual && remote.updatedAt <= known) {
                    return; // auto pull: cloud not newer, nothing to do
                }
                String plain;
                try {
                    plain = decryptCloudBlob(remote, cfg[2]);
                } catch (Exception e) {
                    setCloudStatus(t("sync_wrong_password"));
                    cloudToast(t("sync_wrong_password"));
                    return;
                }
                List<Env> incoming = SyncFormat.parseExport(plain);
                List<GroupChat> groups = SyncFormat.parseGroups(plain);
                pendingCloudPool = SyncFormat.parsePool(plain);
                if (manual) {
                    cloudSyncBusy.set(false);
                    released[0] = true;
                    runOnUiThread(() -> showCloudDownloadPreview(
                            incoming, groups, remote));
                } else {
                    // Auth freeze may have started while downloading:
                    // merging can destroy/reload the foreground view,
                    // so defer (cloudUpdatedAt untouched, retried by
                    // the next poll after the flow ends).
                    if (authFrozen()) return;
                    CloudSync.MergeOutcome outcome =
                            mergeCloudOnUiAndWait(incoming, groups, remote);
                    if (outcome != null && (outcome.result.added > 0
                            || outcome.result.overwritten > 0)) {
                        cloudToast(tf("sync_downloaded", outcome.result.added,
                                outcome.result.overwritten,
                                outcome.result.keptLocal));
                    }
                }
            } catch (Exception e) {
                String msg = tf("sync_network_error",
                        String.valueOf(e.getMessage()));
                setCloudStatus(msg);
                if (manual) cloudToast(msg);
            } finally {
                if (!released[0]) cloudSyncBusy.set(false);
            }
        }, "cloud-download").start();
    }

    private ProxyPool.Pool pendingCloudPool;

    private void showCloudDownloadPreview(List<Env> incoming,
                                          List<GroupChat> groups,
                                          CloudSync.Remote remote) {
        SyncFormat.Preview preview = SyncFormat.preview(store.envs, incoming);
        String msg = en()
                ? "Cloud updated " + formatSyncTime(remote.updatedAt)
                        + " · device " + remote.device + "\n"
                        + incoming.size() + " accounts: " + preview.newCount
                        + " new, " + preview.conflictCount + " conflicts ("
                        + preview.importNewerCount + " newer in cloud)"
                        + (groups.isEmpty() ? "" : ", " + groups.size() + " groups")
                        + ".\nMerge rule: per account, the newer copy wins; "
                        + "local-only accounts are kept."
                : "云端更新 " + formatSyncTime(remote.updatedAt)
                        + " · 设备 " + remote.device + "\n"
                        + "共 " + incoming.size() + " 个账号：新增 "
                        + preview.newCount + " 个，冲突 " + preview.conflictCount
                        + " 个（其中云端较新 " + preview.importNewerCount + " 个）"
                        + (groups.isEmpty() ? "" : "，群组 " + groups.size() + " 个")
                        + "。\n合并规则：每账号较新者胜；本机独有账号保留。";
        TextView body = text(msg, 14, cText(), false);
        body.setLineSpacing(0, 1.3f);
        body.setPadding(dp(4), dp(12), dp(4), dp(4));
        showFormSheet(t("sync_preview_title"), null, body, false,
                t("sync_merge_now"), cAccent(), () -> {
                    CloudSync.MergeOutcome outcome =
                            applyCloudMerge(incoming, groups, remote);
                    toast(tf("sync_downloaded", outcome.result.added,
                            outcome.result.overwritten,
                            outcome.result.keptLocal));
                    return true;
                }, null, null, t("cancel"));
    }

    /** Merge on the UI thread and wait (auto-sync sequencing). */
    private CloudSync.MergeOutcome mergeCloudOnUiAndWait(
            List<Env> incoming, List<GroupChat> groups,
            CloudSync.Remote remote) {
        final CloudSync.MergeOutcome[] out = new CloudSync.MergeOutcome[1];
        java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(1);
        runOnUiThread(() -> {
            try {
                out[0] = applyCloudMerge(incoming, groups, remote);
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(15, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {}
        return out[0];
    }

    /** Apply a downloaded merge (UI thread). Newer-wins per UUID. */
    private CloudSync.MergeOutcome applyCloudMerge(List<Env> incoming,
                                                   List<GroupChat> groups,
                                                   CloudSync.Remote remote) {
        CloudSync.MergeOutcome outcome =
                CloudSync.mergeNewer(store.envs, incoming);
        String currentUuid = current == null ? null : current.uuid;
        boolean currentOverwritten = currentUuid != null
                && outcome.overwrittenUuids.contains(currentUuid);
        store.envs.clear();
        store.envs.addAll(outcome.result.merged);
        GroupChat.mergeInto(store.groups, groups);
        if (pendingCloudPool != null) {
            store.pool.mergeFrom(pendingCloudPool);
            pendingCloudPool = null;
        }
        Env cur = store.byUuid(currentUuid);
        if (cur == null && !store.envs.isEmpty()) cur = store.envs.get(0);
        store.currentUuid = cur == null ? null : cur.uuid;
        store.save();
        writeCookiesBack(outcome.result.cookieTargets);
        long now = System.currentTimeMillis();
        SharedPreferences.Editor ed = cloudPrefs().edit()
                .putLong("lastSyncAt", now)
                .putLong("lastDownloadAt", now)
                .putLong("cloudUpdatedAt", remote.updatedAt)
                .putString("cloudDevice", remote.device);
        // Fully in sync only if nothing local-only/newer remains unpushed.
        if (outcome.localOnly == 0 && outcome.result.keptLocal == 0) {
            ed.putString("baselineFingerprint",
                    CloudSync.localFingerprint(store.envs, store.groups, store.pool));
        }
        ed.apply();
        setCloudStatus(tf("sync_downloaded", outcome.result.added,
                outcome.result.overwritten, outcome.result.keptLocal));
        if (cur != null && currentOverwritten) {
            destroyEnvView(cur);
            current = cur;
            appliedProxyKey = null;
            String restore = AccountLogic.sanitizeLastUrl(cur);
            switchToEnv(cur, restore.isEmpty() ? SelfCheck.URL : restore,
                    null, true);
        } else {
            if (cur != null) current = cur;
            updateChrome();
            if (homeVisible) refreshHome();
        }
        return outcome;
    }

    private String[] storedCloudConfig() {
        SharedPreferences sp = cloudPrefs();
        String worker = sp.getString("workerUrl", "");
        String syncId = sp.getString("syncId", "");
        String password = decryptStoredSyncPassword();
        if (worker.isEmpty() || !CloudSync.isValidSyncId(syncId)
                || password.isEmpty()) return null;
        return new String[]{worker, syncId, password};
    }

    /** Auto-sync pull on launch: merge only when the cloud is newer. */
    private void maybeAutoSyncPull(String reason) {
        if (authFrozen()) return;
        if (!cloudSyncAutoEnabled()) return;
        String[] cfg = storedCloudConfig();
        if (cfg == null) return;
        doCloudDownload(cfg, false);
    }

    /**
     * Near-real-time sync: while foreground and auto-sync is on, poll the
     * cloud meta (?meta=1, no blob) every ~30s; download-merge only when
     * the cloud is newer. Skipped while local edits are unpushed — the
     * auto-upload path pull-merges newer cloud data first, so nothing is
     * overwritten. Merge itself is per-UUID newer-wins.
     */
    private void maybeCloudPoll() {
        if (authFrozen()) return; // auth freeze: no sync activity
        if (!activityResumed || store == null || !cloudSyncAutoEnabled()
                || cloudSyncBusy.get()) return;
        long now = System.currentTimeMillis();
        if (now - lastCloudPollAt < 30_000) return;
        String[] cfg = storedCloudConfig();
        if (cfg == null) return;
        String fp = CloudSync.localFingerprint(store.envs, store.groups,
                store.pool);
        String baseline = cloudPrefs().getString("baselineFingerprint", "");
        if (!fp.equals(baseline)) return; // local dirty: push path converges
        lastCloudPollAt = now;
        new Thread(() -> {
            try {
                String token = CloudSync.tokenFor(cfg[1], cfg[2]);
                HttpResult r = cloudHttp("GET",
                        CloudSync.metaUrl(cfg[0], cfg[1]), token, null);
                if (r.code < 200 || r.code >= 300) return;
                CloudSync.Remote meta = CloudSync.parseMeta(r.body);
                long known = cloudPrefs().getLong("cloudUpdatedAt", 0);
                if (meta.updatedAt > known) {
                    doCloudDownload(cfg, false);
                }
            } catch (Exception ignored) {
                // network blip: next poll retries
            }
        }, "cloud-poll").start();
    }

    /**
     * Auto-sync push detection, polled every few seconds: fingerprint the
     * account/group set; after 12s of quiet (debounce) and at most one
     * auto-upload per 30s, push. Manual uploads are exempt from throttling.
     */
    private void checkSyncDirtiness() {
        if (authFrozen()) return;
        if (store == null || !cloudSyncAutoEnabled()
                || storedCloudConfig() == null) return;
        String fp = CloudSync.localFingerprint(store.envs, store.groups, store.pool);
        String baseline = cloudPrefs().getString("baselineFingerprint", "");
        if (fp.equals(baseline)) {
            lastSeenSyncFingerprint = fp;
            return;
        }
        long now = System.currentTimeMillis();
        if (!fp.equals(lastSeenSyncFingerprint)) {
            lastSeenSyncFingerprint = fp;
            lastSyncChangeAt = now;
            return;
        }
        long lastUpload = cloudPrefs().getLong("lastUploadAt", 0);
        if (now - lastSyncChangeAt >= 12_000 && now - lastUpload >= 30_000
                && !cloudSyncBusy.get()) {
            String[] cfg = storedCloudConfig();
            if (cfg != null) doCloudUpload(cfg, false, false);
        }
    }

    /** Push pending changes when going to background (min 10s apart). */
    private void maybeAutoSyncPushOnPause() {
        if (authFrozen()) return;
        if (store == null || !cloudSyncAutoEnabled()) return;
        String[] cfg = storedCloudConfig();
        if (cfg == null) return;
        String fp = CloudSync.localFingerprint(store.envs, store.groups, store.pool);
        String baseline = cloudPrefs().getString("baselineFingerprint", "");
        long lastUpload = cloudPrefs().getLong("lastUploadAt", 0);
        if (!fp.equals(baseline)
                && System.currentTimeMillis() - lastUpload >= 10_000) {
            doCloudUpload(cfg, false, false);
        }
    }

    // ------------------------------------------------------------ export / import sync
    private void showExportOptions(List<Env> envs) {
        CheckBox cookieBox = styledCheck(new CheckBox(this));
        cookieBox.setText(en() ? "Include collectable cookies (by visited domain, sensitive)" : "包含可收集的 Cookie（按访问过的域名收集，敏感）");
        cookieBox.setChecked(true);
        CheckBox groupMsgBox = styledCheck(new CheckBox(this));
        groupMsgBox.setText(en() ? "Include group definitions and local message history" : "包含群组定义与本地消息历史");
        groupMsgBox.setChecked(true);
        CheckBox encryptBox = styledCheck(new CheckBox(this));
        encryptBox.setText(en() ? "Password encryption (AES-256-GCM, recommended)" : "密码加密（AES-256-GCM，推荐）");
        encryptBox.setChecked(true);
        EditText pass1 = textField(en() ? "Export password (required when encrypting)" : "导出密码（加密时必填）", "");
        pass1.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        EditText pass2 = textField(en() ? "Repeat password" : "再次输入密码", "");
        pass2.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        TextView warn = tipText(en()
                ? "Export includes fingerprint identity, proxy/node credentials "
                        + "and bookmarks. Imported on another device, the same "
                        + "environment keeps its fingerprint seed. LocalStorage/"
                        + "IndexedDB cannot be exported; some sites may need "
                        + "re-login."
                : "导出含指纹身份、代理/节点凭据与书签。同步到另一台设备导入后，"
                        + "同一环境指纹种子不变。LocalStorage/IndexedDB 无法导出，个别站点可能需重新登录。");
        LinearLayout layout = vertical(warn, cookieBox, groupMsgBox, encryptBox, pass1, pass2);

        showFormSheet(tf("export_title", envs.size()), null, layout, false,
                t("save_to_file"), cAccent(), () -> {
                    pendingGroupMessages = groupMsgBox.isChecked();
                    doExport(envs, cookieBox.isChecked(), encryptBox.isChecked(),
                            pass1.getText().toString(),
                            pass2.getText().toString(), false);
                    return true;
                }, t("share_send"), () -> {
                    pendingGroupMessages = groupMsgBox.isChecked();
                    doExport(envs, cookieBox.isChecked(), encryptBox.isChecked(),
                            pass1.getText().toString(),
                            pass2.getText().toString(), true);
                    return true;
                }, t("cancel"));
    }

    private void doExport(List<Env> envs, boolean includeCookies, boolean encrypt,
                          String pass1, String pass2, boolean share) {
        if (encrypt) {
            if (pass1.isEmpty()) { toast(en() ? "Encrypted export needs a password" : "加密导出必须设置密码"); return; }
            if (!pass1.equals(pass2)) { toast(en() ? "Passwords do not match" : "两次密码不一致"); return; }
        }
        Runnable build = () -> {
            try {
                if (includeCookies) collectCookies(envs);
                String plain = SyncFormat.buildExport(envs, includeCookies,
                        SingBoxManager.FLAVOR, store.groups, pendingGroupMessages,
                        store.pool);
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
                            toast((en() ? "Cannot open file picker: " : "无法打开文件选择器：") + e.getMessage());
                        }
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> toast((en() ? "Export failed: " : "导出失败：") + e.getMessage()));
            }
        };
        if (!encrypt) {
            confirmSheet(en() ? "Plaintext export warning" : "明文导出警告",
                    en() ? "The plaintext file contains node credentials"
                            + (includeCookies ? " and login cookies" : "")
                            + "; anyone with the file can use them. Export anyway?"
                            : "明文文件包含节点凭据" + (includeCookies ? "和登录 Cookie" : "")
                            + "，任何拿到文件的人都能使用。确定明文导出？",
                    en() ? "Export plaintext" : "确定明文", true,
                    () -> new Thread(build).start());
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
            toast((en() ? "Share failed: " : "分享失败：") + e.getMessage());
        }
    }

    private void startImport() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            startActivityForResult(intent, REQ_IMPORT_SAF);
        } catch (Exception e) {
            toast((en() ? "Cannot open file picker: " : "无法打开文件选择器：") + e.getMessage());
        }
    }

    private void handleImportText(String text) {
        if (SyncCrypto.isEncrypted(text)) {
            EditText pass = textField(t("import_password"), "");
            pass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            showFormSheet(t("file_encrypted"), null, vertical(pass), false,
                    t("decrypt_import"), cAccent(), () -> {
                        String password = pass.getText().toString();
                        new Thread(() -> {
                            try {
                                String plain = SyncCrypto.decrypt(text, password);
                                runOnUiThread(() -> previewImport(plain));
                            } catch (Exception e) {
                                runOnUiThread(() -> toast(en()
                                        ? "Decrypt failed: wrong password or corrupted file"
                                        : "解密失败：密码错误或文件损坏"));
                            }
                        }).start();
                        return true;
                    }, null, null, t("cancel"));
        } else {
            previewImport(text);
        }
    }

    private void previewImport(String plain) {
        final List<Env> incoming;
        try {
            incoming = SyncFormat.parseExport(plain);
        } catch (Exception e) {
            toast((en() ? "Import failed: " : "导入失败：") + e.getMessage());
            return;
        }
        SyncFormat.Preview preview = SyncFormat.preview(store.envs, incoming);
        final List<GroupChat> incomingGroups = SyncFormat.parseGroups(plain);
        final ProxyPool.Pool incomingPool = SyncFormat.parsePool(plain);
        RadioGroup group = new RadioGroup(this);
        String[] labels = en() ? new String[]{
                "Keep local (skip conflicting environments)",
                "Overwrite local with import (recommended: "
                        + preview.importNewerCount + " newer)",
                "Save conflicts as copies (new UUID)"}
                : new String[]{
                "保留本机（冲突环境不导入）",
                "用导入覆盖本机（推荐：导入较新 " + preview.importNewerCount + " 个）",
                "冲突时另存为副本（新 UUID）"};
        RadioButton[] radios = new RadioButton[3];
        for (int i = 0; i < 3; i++) {
            radios[i] = styledRadio(new RadioButton(this));
            radios[i].setText(labels[i]);
            radios[i].setId(i + 1);
            group.addView(radios[i]);
        }
        // Default suggestion: newer wins.
        int defaultIdx = preview.importNewerCount > 0 ? 1 : 0;
        radios[defaultIdx].setChecked(true);
        TextView info = tipText(en()
                ? "File has " + incoming.size() + " accounts: " + preview.newCount
                        + " new, " + preview.conflictCount + " conflicts ("
                        + preview.importNewerCount + " newer in import)"
                        + (incomingGroups.isEmpty() ? ""
                                : ", " + incomingGroups.size() + " groups")
                        + ".\nConflict handling:"
                : "文件含 " + incoming.size() + " 个账号：新增 " + preview.newCount
                        + " 个，冲突 " + preview.conflictCount + " 个（其中导入版本较新 "
                        + preview.importNewerCount + " 个）"
                        + (incomingGroups.isEmpty() ? "" : "，群组 " + incomingGroups.size() + " 个")
                        + "。\n冲突处理方式：");
        info.setTextSize(13);
        info.setTextColor(cText());
        LinearLayout layout = vertical(info, group);

        showFormSheet(t("import_preview"), null, layout, false,
                t("confirm_import"), cAccent(), () -> {
                    int checked = group.getCheckedRadioButtonId() - 1;
                    SyncFormat.ConflictPolicy policy = checked == 1
                            ? SyncFormat.ConflictPolicy.OVERWRITE
                            : checked == 2 ? SyncFormat.ConflictPolicy.COPY
                            : SyncFormat.ConflictPolicy.KEEP_LOCAL;
                    applyImport(incoming, policy, incomingGroups, incomingPool);
                    return true;
                }, null, null, t("cancel"));
    }

    /** Write imported cookies back into the matching profiles. */
    private void writeCookiesBack(List<Env> targets) {
        for (Env target : targets) {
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
    }

    private void applyImport(List<Env> incoming, SyncFormat.ConflictPolicy policy,
                             List<GroupChat> incomingGroups,
                             ProxyPool.Pool incomingPool) {
        SyncFormat.MergeResult result = SyncFormat.merge(store.envs, incoming, policy);
        store.envs.clear();
        store.envs.addAll(result.merged);
        // Keep current selection if it still exists.
        Env cur = store.current();
        if (cur == null && !store.envs.isEmpty()) cur = store.envs.get(0);
        store.currentUuid = cur == null ? null : cur.uuid;
        store.save();
        writeCookiesBack(result.cookieTargets);
        int[] groupStats = GroupChat.mergeInto(store.groups, incomingGroups);
        int[] poolStats = incomingPool == null ? new int[]{0, 0}
                : store.pool.mergeFrom(incomingPool);
        store.save();
        toast(en() ? "Import done: " + result.added + " added, "
                        + result.overwritten + " overwritten, "
                        + result.keptLocal + " kept local, "
                        + result.copied + " copies"
                        + (incomingGroups.isEmpty() ? ""
                                : "; groups " + groupStats[0] + " added, "
                                        + groupStats[1] + " updated")
                : "导入完成：新增 " + result.added + "，覆盖 " + result.overwritten
                        + "，保留本机 " + result.keptLocal + "，副本 " + result.copied
                        + (incomingGroups.isEmpty() ? ""
                                : "；群组新增 " + groupStats[0]
                                        + "，更新 " + groupStats[1]));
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
                    runOnUiThread(() -> toast((en() ? "Sync file saved: " : "同步文件已保存：") + pendingExportName));
                } catch (Exception e) {
                    runOnUiThread(() -> toast((en() ? "Save failed: " : "保存失败：") + e.getMessage()));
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
                    runOnUiThread(() -> toast((en() ? "Failed to read import file: " : "读取导入文件失败：") + e.getMessage()));
                }
            }).start();
        }
    }
}
