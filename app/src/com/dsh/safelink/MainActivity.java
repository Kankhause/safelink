package com.dsh.safelink;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.ClientCertRequest;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.HttpAuthHandler;
import android.webkit.DownloadListener;
import android.webkit.GeolocationPermissions;
import android.webkit.PermissionRequest;
import android.webkit.SslErrorHandler;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebViewDatabase;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 沙盒链接：把不确定安全的链接放进独立、零权限的 WebView 里打开。
 *
 * 隔离手段（这里就是安全边界，改代码前先想清楚）：
 *  - 独立 App / 独立 UID / 只申请 INTERNET + ACCESS_NETWORK_STATE 两条普通权限；
 *  - 不给 WebView 挂任何 JavascriptInterface，网页碰不到原生代码；
 *  - 禁止文件/内容访问；临时存储（DOM storage/数据库/Cookie）默认关（最严），
 *    页面疑似缺存储白屏时**弹窗询问**，用户确认后才临时开启并重试；第三方 Cookie 始终关，离开 App 尽力清空；
 *  - 禁下载、禁文件选择、拒绝网页权限申请、拒绝定位；
 *  - 只允许 http/https 导航，其余 scheme（intent/tel/market/file...）全部拦截；
 *  - 证书错误直接取消，混合内容永不加载；
 *  - 退出即清 Cookie / 缓存 / 历史 / 表单 / WebStorage；
 *  - 默认仅 HTTPS，拦截明文 http；
 *  - 拦截指向本机/局域网（127.0.0.1、192.168.x.x、*.local、路由器后台）的请求；
 *  - 注入脚本关掉 WebRTC，防止本机内网 IP 经 ICE 候选泄漏；
 *  - FLAG_SECURE：最近任务缩略图与截屏不显示页面内容；
 *  - 顶部显示「VPN 已连接 / 未检测到 VPN」：公网 IP 只能靠代理/VPN 隐藏，App 内无法伪造，
 *    这里只负责如实告诉用户当前出口有没有被代理。
 */
public class MainActivity extends Activity {

    private static final int C_BG = 0xFF0C1017;
    private static final int C_SURFACE = 0xFF161C26;
    private static final int C_INPUT = 0xFF1E2633;
    private static final int C_TEXT = 0xFFE6EDF3;
    private static final int C_MUTED = 0xFF8B98A9;
    private static final int C_ACCENT = 0xFF4C8DFF;
    private static final int C_WARN = 0xFFD29922;
    private static final int C_DANGER = 0xFFF85149;
    private static final int C_OK = 0xFF3FB950;

    private static final String WELCOME_HTML =
        "<!doctype html><html><head><meta charset='utf-8'>"
        + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
        + "<style>body{margin:0;background:#0C1017;color:#E6EDF3;"
        + "font-family:-apple-system,'Noto Sans SC','PingFang SC',sans-serif;padding:26px 18px}"
        + ".icon{font-size:54px;text-align:center;line-height:1.15}"
        + "h1{font-size:19px;margin:12px 0 6px;text-align:center;font-weight:600}"
        + "p.sub{color:#8B98A9;text-align:center;margin:0 0 20px;font-size:13px;line-height:1.6}"
        + ".box{background:#161C26;border-radius:14px;padding:13px 15px;margin-bottom:11px}"
        + "h2{font-size:12px;color:#4C8DFF;margin:0 0 7px;letter-spacing:.6px;font-weight:600}"
        + "ul{margin:0;padding-left:17px}li{font-size:12.5px;color:#C9D1D9;line-height:1.85}"
        + ".foot{color:#8B98A9;font-size:11.5px;line-height:1.65;margin-top:15px}"
        + "</style></head><body>"
        + "<div class='icon'>\uD83D\uDEE1\uFE0F</div>"
        + "<h1>沙盒链接</h1>"
        + "<p class='sub'>不确定安全的链接，粘到上面，在这个孤岛里打开。</p>"
        + "<div class='box'><h2>已隔开</h2><ul>"
        + "<li>不能读写手机文件，不能下载落地文件</li>"
        + "<li>无定位 / 相机 / 麦克风 / 通讯录</li>"
        + "<li>禁止跳转到其他 App（intent://、tel: 等）</li>"
        + "<li>证书错误直接拦下，混合内容不加载</li>"
        + "<li>已尽力关闭 WebRTC（iframe 等仍可能绕过）</li>"
        + "<li>直接写出的本机/局域网地址会被拦</li>"
        + "<li>默认仅 HTTPS；最近任务与截屏不显示页面</li>"
        + "</ul></div>"
        + "<div class='box'><h2>离开即清空</h2><ul>"
        + "<li>Cookie、缓存、历史、表单、本地存储</li>"
        + "<li>按「清空并关闭」、回桌面、锁屏、全屏切走都会清</li>"
        + "<li>临时存储默认关（最严）；打不开的站会先问你，确认后才临时开启，离开仍清空</li>"
        + "</ul></div>"
        + "<div class='foot'>提示：手机上最实在的隔离是「独立 App + 零权限」，"
        + "但同一 WiFi 层面的网络攻击、以及你自己主动输进去的账号密码不在保护范围内。"
        + "涉及钱和账号的页面，看完就关；打开前把剪贴板里的密码/验证码清掉。</div>"
        + "<div class='foot' style='margin-top:10px'>顶部「未检测到 VPN」只表示没看到 VPN 连接，"
        + "不代表真实公网 IP 一定暴露（系统代理检测不到）。App 内无法伪造 IP，"
        + "要让网站看不到真实出口，得用 VPN/代理把这个 App 也代理出去。</div>"
        + "</body></html>";

    private WebView web;
    private EditText urlInput;
    private TextView statusView;
    private boolean welcomeShown = true;
    private boolean wiped = false;
    private boolean needWeb = false;
    private FrameLayout webSlot;
    private volatile boolean httpsOnly = true;   // v1.4 默认只走 HTTPS（后台线程也会读）
    private boolean tempStorage = false;         // v1.9 默认严格关；白屏时自动临时开启重试（离开仍清）
    private TextView storageChip;
    private TextView debugView;
    private final StringBuilder debugLog = new StringBuilder();
    private boolean retriedWithStorage = false;   // 本次链接是否已弹过存储确认框
    private AlertDialog storageDialog;            // 存储确认框（生命周期内需 dismiss）
    private int pageGeneration = 0;               // 导航代次，用于丢弃过期的探针
    private String lastLoadedUrl;                 // 主框架 URL，用于自动重试
    private static final int DEBUG_MAX = 1500;
    private TextView httpsChip;
    private TextView vpnChip;
    private volatile long lastBlockAt = 0;

    /** 页面一加载就注入：关 WebRTC（防止内网 IP 经 ICE 泄漏）、封 getUserMedia。 */
    private static final String STEALTH_JS =
        "(function(){try{"
        + "['RTCPeerConnection','webkitRTCPeerConnection','RTCDataChannel',"
        + "'RTCSessionDescription','RTCIceCandidate','webkitRTCIceCandidate']"
        + ".forEach(function(k){try{window[k]=undefined;}catch(e){}});"
        + "if(navigator.mediaDevices){"
        + "navigator.mediaDevices.getUserMedia=function(){"
        + "return Promise.reject(new DOMException('blocked','NotAllowedError'));};"
        + "navigator.mediaDevices.getDisplayMedia=navigator.mediaDevices.getUserMedia;"
        + "navigator.mediaDevices.enumerateDevices=function(){return Promise.resolve([]);};"
        + "}"
        + "if(navigator.getUserMedia)navigator.getUserMedia=undefined;"
        + "if(navigator.clipboard){"
        + "var deny=function(){return Promise.reject(new DOMException('blocked','NotAllowedError'));};"
        + "navigator.clipboard.readText=deny;navigator.clipboard.read=deny;"
        + "navigator.clipboard.writeText=deny;navigator.clipboard.write=deny;"
        + "}"
        + "window.__sl=window.__sl||[];"
        + "try{addEventListener('error',function(e){try{window.__sl.push('ERR '+(e.message||'')"
        + "+' @'+String(e.filename||'').split('/').pop()+':'+(e.lineno||0));}catch(z){}});"
        + "addEventListener('unhandledrejection',function(e){try{window.__sl.push('REJ '+"
        + "String((e.reason&&(e.reason.message||e.reason))||''));}catch(z){}});}catch(z){}"
        + "}catch(e){}})();";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WebView.setWebContentsDebuggingEnabled(false);
        // 防截屏 / 防最近任务缩略图泄露页面内容
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE);
        wipeDisk();   // 上次进程被杀可能留下的残留，先删
        buildUi();
    }

    // ---------------------------------------------------------------- UI

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private int systemDimen(String name) {
        int id = getResources().getIdentifier(name, "dimen", "android");
        return id == 0 ? 0 : getResources().getDimensionPixelSize(id);
    }

    private TextView label(String text, float sp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        if (bold) {
            tv.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return tv;
    }

    private void roundBg(View v, int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        v.setBackground(g);
    }

    private TextView chip(String text, int fg, int bgColor) {
        TextView tv = label(text, 13f, fg, false);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(12), 0, dp(12), 0);
        roundBg(tv, bgColor, 11);
        tv.setClickable(true);
        tv.setFocusable(true);
        return tv;
    }

    private void buildUi() {
        getWindow().setStatusBarColor(C_BG);
        getWindow().setNavigationBarColor(C_BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);
        root.setPadding(dp(14),
                systemDimen("status_bar_height") + dp(10),
                dp(14),
                systemDimen("navigation_bar_height") + dp(10));

        // 顶栏
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(label("\uD83D\uDEE1 沙盒", 17f, C_TEXT, true));
        head.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        vpnChip = label("", 10f, C_WARN, false);
        vpnChip.setGravity(Gravity.CENTER);
        vpnChip.setPadding(dp(8), dp(3), dp(8), dp(3));
        GradientDrawable vpnBg = new GradientDrawable();
        vpnBg.setColor(0x1AFFFFFF);
        vpnBg.setCornerRadius(dp(8));
        vpnChip.setBackground(vpnBg);
        LinearLayout.LayoutParams vpnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vpnLp.rightMargin = dp(6);
        head.addView(vpnChip, vpnLp);
        updateVpnChip();
        TextView badge = label("隔离中", 11f, C_OK, false);
        badge.setPadding(dp(8), dp(3), dp(8), dp(3));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor(0x263FB950);
        badgeBg.setCornerRadius(dp(8));
        badge.setBackground(badgeBg);
        head.addView(badge);
        root.addView(head);

        // 地址栏
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        barLp.topMargin = dp(12);

        urlInput = new EditText(this);
        urlInput.setHint("粘贴可疑链接，在沙盒里打开");
        urlInput.setHintTextColor(C_MUTED);
        urlInput.setTextColor(C_TEXT);
        urlInput.setTextSize(14f);
        urlInput.setSingleLine(true);
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        urlInput.setImeOptions(EditorInfo.IME_ACTION_GO);
        urlInput.setPadding(dp(12), dp(11), dp(12), dp(11));
        roundBg(urlInput, C_INPUT, 11);
        urlInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_GO
                        || actionId == EditorInfo.IME_ACTION_DONE
                        || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                    openFromInput();
                    return true;
                }
                return false;
            }
        });
        bar.addView(urlInput, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView paste = chip("粘贴", C_TEXT, C_SURFACE);
        paste.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pasteAndOpen();
            }
        });
        LinearLayout.LayoutParams pasteLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        pasteLp.leftMargin = dp(6);
        bar.addView(paste, pasteLp);

        TextView open = chip("打开", 0xFFFFFFFF, C_ACCENT);
        open.setTypeface(Typeface.DEFAULT_BOLD);
        open.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openFromInput();
            }
        });
        LinearLayout.LayoutParams openLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        openLp.leftMargin = dp(6);
        bar.addView(open, openLp);

        root.addView(bar, barLp);

        statusView = label("就绪 · 把链接放进上面的框", 12f, C_MUTED, false);
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.topMargin = dp(9);
        root.addView(statusView, statusLp);

        debugView = label("", 9f, C_DANGER, false);
        debugView.setTypeface(Typeface.MONOSPACE);
        debugView.setTextIsSelectable(true);
        debugView.setBackgroundColor(C_SURFACE);
        debugView.setPadding(dp(8), dp(6), dp(8), dp(6));
        debugView.setVisibility(View.GONE);
        debugView.setMaxLines(10);
        debugView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams debugLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        debugLp.topMargin = dp(6);
        root.addView(debugView, debugLp);

        LinearLayout toolRow = new LinearLayout(this);
        toolRow.setOrientation(LinearLayout.HORIZONTAL);
        toolRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams toolLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        toolLp.topMargin = dp(3);
        TextView caps = label("无文件权限 · 禁下载 · 离开即清空",
                11f, C_MUTED, false);
        caps.setSingleLine(true);
        caps.setEllipsize(TextUtils.TruncateAt.END);
        toolRow.addView(caps, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        storageChip = label("", 10f, C_OK, false);
        storageChip.setGravity(Gravity.CENTER);
        storageChip.setPadding(dp(8), dp(5), dp(8), dp(5));
        roundBg(storageChip, C_SURFACE, 9);
        storageChip.setClickable(true);
        storageChip.setFocusable(true);
        updateStorageChip();
        storageChip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                tempStorage = !tempStorage;
                updateStorageChip();
                wipe();
                wiped = false;
                needWeb = true;
                ensureWeb();
                setStatus(tempStorage
                                ? "临时存储已开：登录/会话可用，离开 App 仍会清空"
                                : "临时存储已关：Cookie 与本地存储不可用",
                        tempStorage ? C_WARN : C_OK);
            }
        });
        LinearLayout.LayoutParams storageLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        storageLp.rightMargin = dp(6);
        toolRow.addView(storageChip, storageLp);

        httpsChip = label("", 11f, C_OK, false);
        httpsChip.setGravity(Gravity.CENTER);
        httpsChip.setPadding(dp(9), dp(5), dp(9), dp(5));
        roundBg(httpsChip, C_SURFACE, 9);
        httpsChip.setClickable(true);
        httpsChip.setFocusable(true);
        updateHttpsChip();
        httpsChip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                httpsOnly = !httpsOnly;
                updateHttpsChip();
                setStatus(httpsOnly
                                ? "已开启仅 HTTPS：明文 http 链接会被拦"
                                : "已关闭仅 HTTPS：允许明文 http，注意被篡改风险",
                        httpsOnly ? C_OK : C_WARN);
            }
        });
        toolRow.addView(httpsChip);
        root.addView(toolRow, toolLp);

        webSlot = new FrameLayout(this);
        LinearLayout.LayoutParams webLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        webLp.topMargin = dp(10);
        root.addView(webSlot, webLp);
        ensureWeb();

        // 底栏
        LinearLayout foot = new LinearLayout(this);
        foot.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams footLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        footLp.topMargin = dp(10);

        TextView back = chip("\u2190 后退", C_TEXT, C_SURFACE);
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                goBackOrHome();
            }
        });
        foot.addView(back, new LinearLayout.LayoutParams(0, dp(42), 1f));

        TextView wipe = chip("\uD83E\uDDF9 清空并关闭", 0xFFFFB4AB, C_SURFACE);
        wipe.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                wipe();
                finish();
            }
        });
        LinearLayout.LayoutParams wipeLp = new LinearLayout.LayoutParams(0, dp(42), 1f);
        wipeLp.leftMargin = dp(8);
        foot.addView(wipe, wipeLp);

        root.addView(foot, footLp);
        setContentView(root);
    }

    // ----------------------------------------------------------- WebView

    /** 建一个全新的 WebView 并放进槽位；wipe 之后靠它重建。 */
    private void ensureWeb() {
        if (web != null || webSlot == null) {
            return;
        }
        web = new WebView(this);
        configureWeb();
        webSlot.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        loadWelcome();
    }

    private void configureWeb() {
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setDomStorageEnabled(tempStorage);
        s.setDatabaseEnabled(tempStorage);
        s.setGeolocationEnabled(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setSaveFormData(false);
        s.setSupportMultipleWindows(false);
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setDefaultTextEncodingName("UTF-8");
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setMediaPlaybackRequiresUserGesture(true);
        // 不追加自定义标识，少一个「这台设备在用沙盒」的唯一指纹
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            s.setSafeBrowsingEnabled(true);
            // 不让系统的密码自动填充钻进沙盒页面（防假登录框套走已存密码）
            web.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        }

        web.setBackgroundColor(C_BG);
        web.setLongClickable(false);
        web.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                return true;
            }
        });

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(tempStorage);
        cm.setAcceptThirdPartyCookies(web, false);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleNav(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return handleNav(Uri.parse(url));
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view,
                                                              WebResourceRequest request) {
                return interceptRequest(request.getUrl());
            }

            @Override
            public void onReceivedHttpAuthRequest(WebView view, HttpAuthHandler handler,
                                                  String host, String realm) {
                handler.cancel();
                blocked("已拦截 HTTP 认证请求");
            }

            @Override
            public void onReceivedClientCertRequest(WebView view, ClientCertRequest request) {
                request.cancel();
            }


            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                pageGeneration++;
                clearDebug();
                if (url != null && url.startsWith("http")) {
                    lastLoadedUrl = url;
                }
                view.evaluateJavascript(STEALTH_JS, null);
                updateVpnChip();
                if (url != null && url.startsWith("http")) {
                    setStatus("加载中 · " + hostOf(url), C_MUTED);
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                view.evaluateJavascript(STEALTH_JS, null);   // 补一次，防止早期脚本抢跑
                if (url != null && url.startsWith("http")) {
                    final int gen = pageGeneration;
                    view.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            // 只在同一代导航、且当前仍是 http(s) 页面时探测
                            if (gen == pageGeneration && isHttpUrl(web)) {
                                probePage();
                            }
                        }
                    }, 1500);
                }
                if (url != null && url.startsWith("http")) {
                    boolean tls = url.startsWith("https");
                    setStatus((tls ? "\uD83D\uDD12 已隔离 · " : "\u26A0 非加密连接 · ") + hostOf(url),
                            tls ? C_OK : C_WARN);
                }
            }

            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                handler.cancel();
                setStatus("\u26D4 证书错误，已阻止加载", C_DANGER);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request,
                                        WebResourceError error) {
                if (request.isForMainFrame()) {
                    setStatus("\u26A0 打不开：" + error.getDescription(), C_DANGER);
                }
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage msg) {
                if (msg != null && msg.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    recordDebug("console: " + msg.message()
                            + (msg.sourceId() == null ? "" : " @"
                            + msg.sourceId().substring(msg.sourceId().lastIndexOf('/') + 1)
                            + ":" + msg.lineNumber()));
                }
                return true;
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                request.deny();
                setStatus("已拒绝网页申请的权限", C_WARN);
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(String origin,
                                                           GeolocationPermissions.Callback callback) {
                callback.invoke(origin, false, false);
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (callback != null) {
                    callback.onReceiveValue(null);
                }
                blocked("已阻止网页选取文件");
                return true;
            }
        });

        web.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimetype, long contentLength) {
                blocked("已阻止下载（沙盒不写文件）");
            }
        });
    }

    /**
     * 顶部显示当前 App 的网络是否走了 VPN。
     * 注意：只看连接层，系统级代理（HTTP 代理）检测不到；VPN=true 也不等于公网 IP 一定被藏住。
     */
    private void updateStorageChip() {
        if (storageChip == null) {
            return;
        }
        if (tempStorage) {
            storageChip.setText("\uD83D\uDCBE 存储：开");
            storageChip.setTextColor(C_WARN);
        } else {
            storageChip.setText("\uD83D\uDCBE 存储：关");
            storageChip.setTextColor(C_OK);
        }
    }

    private void clearDebug() {
        debugLog.setLength(0);
        if (debugView != null) {
            debugView.setText("");
            debugView.setVisibility(View.GONE);
        }
    }

    private void recordDebug(final String line) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                String one = line.length() > 400 ? line.substring(0, 400) + "…" : line;
                if (debugLog.length() > DEBUG_MAX) {
                    debugLog.setLength(0);
                }
                debugLog.append(one).append('\n');
            }
        });
    }

    /** 只在真白屏/脚本崩溃时把诊断条亮出来。 */
    private void showDebug() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (debugView != null && debugLog.length() > 0) {
                    debugView.setText(debugLog.toString());
                    debugView.setVisibility(View.VISIBLE);
                }
            }
        });
    }

    private static boolean isHttpUrl(WebView view) {
        try {
            String u = view == null ? null : view.getUrl();
            return u != null && u.startsWith("http");
        } catch (Throwable t) {
            return false;
        }
    }

    private void dismissStorageDialog() {
        try {
            if (storageDialog != null) {
                if (storageDialog.isShowing()) {
                    storageDialog.dismiss();
                }
                storageDialog = null;
            }
        } catch (Throwable ignored) {
        }
    }

    /** 疑似存储缺失白屏：先弹窗问用户，确认后才临时开存储并重试。 */
    private void askEnableStorage(final String url) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        try {
            storageDialog = new AlertDialog.Builder(this)
                    .setTitle("页面可能是空白")
                    .setMessage("这个站点疑似需要 Cookie / 本地存储才能显示。\n\n"
                            + "要临时开启存储并重新加载吗？只在本次使用期间有效，"
                            + "离开 App 时仍会清空。")
                    .setPositiveButton("开启并重试", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            storageDialog = null;
                            if (isFinishing() || isDestroyed()) {
                                return;
                            }
                            setStatus("已临时开启存储，正在重试", C_WARN);
                            enableStorageAndReload(url);
                        }
                    })
                    .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            storageDialog = null;
                            setStatus("已取消：保持严格模式（可手动点「存储」开关）", C_MUTED);
                        }
                    })
                    .setOnCancelListener(new DialogInterface.OnCancelListener() {
                        @Override
                        public void onCancel(DialogInterface dialog) {
                            storageDialog = null;
                            setStatus("已取消：保持严格模式（可手动点「存储」开关）", C_MUTED);
                        }
                    })
                    .setCancelable(true)
                    .create();
            storageDialog.show();
        } catch (Throwable t) {
            storageDialog = null;
            recordDebug("弹窗失败: " + t);
        }
    }

    /** 用户确认后：临时开存储 + 重载一次（离开仍清空）。 */
    private void enableStorageAndReload(final String url) {
        if (url == null || isFinishing() || isDestroyed()) {
            return;
        }
        tempStorage = true;
        updateStorageChip();
        wipe();
        wiped = false;
        needWeb = true;
        ensureWeb();
        if (urlInput != null) {
            urlInput.setText(url);
        }
        if (web != null) {
            welcomeShown = false;
            web.loadUrl(url);
        }
    }

    /** 页面加载完 1.5s 后探一下：存储 API 是否可用、body 有没有渲染、页面报了什么错。 */
    private void probePage() {
        if (web == null) {
            return;
        }
        web.evaluateJavascript(
                "(function(){try{var ls='?',ss='?';"
                + "try{ls=typeof localStorage}catch(e){ls='throw'}try{ss=typeof sessionStorage}catch(e){ss='throw'}"
                + "var body=(document.body?document.body.innerText.length:-1);"
                + "var errs=(window.__sl||[]).slice(0,6);"
                + "return {ls:ls,ss:ss,body:body,errs:errs}}catch(e){return {fail:String(e)}}})()",
                new ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        if (value == null) {
                            return;
                        }
                        int bodyLen = -2;
                        int bi = value.indexOf("\"body\":");
                        if (bi >= 0) {
                            int j = bi + 7;
                            int k = j;
                            while (k < value.length()
                                    && (Character.isDigit(value.charAt(k)) || value.charAt(k) == '-')) {
                                k++;
                            }
                            try {
                                bodyLen = Integer.parseInt(value.substring(j, k));
                            } catch (Exception ignored) {
                            }
                        }
                        boolean bad = value.contains("throw") || value.contains("ERR ")
                                || value.contains("REJ ") || value.contains("fail")
                                || bodyLen < 50;
                        if (!bad) {
                            return;
                        }
                        // 只有证据指向存储 API 时才询问，避免任意空白页骗开存储
                        boolean storageSuspect = value.contains("getItem")
                                || value.contains("localStorage")
                                || value.contains("sessionStorage")
                                || value.contains("Storage")
                                || value.contains("\"ls\":\"throw\"")
                                || value.contains("\"ss\":\"throw\"");
                        if (storageSuspect && !tempStorage && !retriedWithStorage
                                && lastLoadedUrl != null) {
                            retriedWithStorage = true;
                            setStatus("页面疑似空白：等你确认是否临时开启存储", C_WARN);
                            askEnableStorage(lastLoadedUrl);
                            return;
                        }
                        recordDebug("（页面）探针: " + value);
                        showDebug();
                    }
                });
    }

    private void updateVpnChip() {
        if (vpnChip == null) {
            return;
        }
        if (vpnActive()) {
            vpnChip.setText("\uD83D\uDD12 VPN 已连接");
            vpnChip.setTextColor(C_OK);
        } else {
            vpnChip.setText("\u26A0 未检测到 VPN");
            vpnChip.setTextColor(C_WARN);
        }
    }

    /** 当前 App 的默认网络是不是 VPN（分应用代理下也能反映本 App 是否被覆盖）。 */
    private boolean vpnActive() {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return false;
            }
            Network network = cm.getActiveNetwork();
            if (network == null) {
                return false;
            }
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
        } catch (Throwable t) {
            return false;
        }
    }

    private void updateHttpsChip() {
        if (httpsChip == null) {
            return;
        }
        if (httpsOnly) {
            httpsChip.setText("\uD83D\uDD10 仅 HTTPS：开");
            httpsChip.setTextColor(C_OK);
        } else {
            httpsChip.setText("\uD83D\uDD13 仅 HTTPS：关");
            httpsChip.setTextColor(C_WARN);
        }
    }

    /** 每个子资源请求都会经过这里：拦明文 http（仅 HTTPS 模式）、拦本机/局域网地址。 */
    private WebResourceResponse interceptRequest(Uri uri) {
        if (uri == null) {
            return null;
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (httpsOnly && scheme.equals("http")) {
            noteBlocked("已拦截明文 http 请求");
            return blockedResponse();
        }
        if (isLocalTarget(uri)) {
            noteBlocked("已拦截本机/局域网地址请求");
            return blockedResponse();
        }
        return null;
    }

    private static WebResourceResponse blockedResponse() {
        try {
            return new WebResourceResponse("text/plain", "utf-8", 403, "Blocked",
                    null, new ByteArrayInputStream(
                            "blocked by sandbox".getBytes(StandardCharsets.UTF_8)));
        } catch (Throwable e) {
            // 失败关闭：就算构造异常也返回空响应，绝不放行
            return new WebResourceResponse("text/plain", "utf-8",
                    new ByteArrayInputStream(new byte[0]));
        }
    }

    /** 目标是不是本机/局域网（防网页探测路由器后台、本机服务）。 */
    private static boolean isLocalTarget(Uri uri) {
        String host = uri.getHost();
        if (host == null) {
            return false;
        }
        host = host.toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        while (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);   // 归一化尾点：localhost. → localhost
        }
        if (host.equals("localhost") || host.endsWith(".localhost")
                || host.equals("local") || host.endsWith(".local")
                || host.endsWith(".lan") || host.endsWith(".internal")
                || host.equals("home.arpa") || host.endsWith(".home.arpa")) {
            return true;
        }
        if (host.indexOf(':') >= 0) {
            return isPrivateIpv6(host);
        }
        return isPrivateIpv4(host);
    }

    private static boolean isPrivateIpv4(String host) {
        String[] parts = host.split("\\.");
        if (parts.length != 4) {
            return false;
        }
        int[] n = new int[4];
        for (int i = 0; i < 4; i++) {
            try {
                n[i] = Integer.parseInt(parts[i]);
            } catch (NumberFormatException e) {
                return false;
            }
            if (n[i] < 0 || n[i] > 255) {
                return false;
            }
        }
        if (n[0] == 0 || n[0] == 10 || n[0] == 127) {
            return true;
        }
        if (n[0] == 169 && n[1] == 254) {
            return true;
        }
        if (n[0] == 172 && n[1] >= 16 && n[1] <= 31) {
            return true;
        }
        if (n[0] == 192 && n[1] == 168) {
            return true;
        }
        if (n[0] == 100 && n[1] >= 64 && n[1] <= 127) {
            return true;   // 运营商级 NAT 段，也可能是内网
        }
        if (n[0] == 198 && (n[1] == 18 || n[1] == 19)) {
            return true;
        }
        return n[0] >= 224;   // 组播 / 保留段
    }

    private static boolean isPrivateIpv6(String host) {
        if (host.equals("::1") || host.equals("::")) {
            return true;
        }
        if (host.startsWith("::ffff:")) {
            return isPrivateIpv4(host.substring(7));
        }
        if (host.startsWith("fe8") || host.startsWith("fe9")
                || host.startsWith("fea") || host.startsWith("feb")) {
            return true;   // fe80::/10 链路本地
        }
        return host.startsWith("fc") || host.startsWith("fd");   // fc00::/7 ULA
    }

    /** 后台线程调用，节流 + 切回主线程更新状态条。 */
    private void noteBlocked(final String msg) {
        long now = System.currentTimeMillis();
        if (now - lastBlockAt < 4000) {
            return;
        }
        lastBlockAt = now;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                setStatus("\uD83D\uDED1 " + msg, C_WARN);
            }
        });
    }

    private static String hostOf(String url) {
        try {
            String host = Uri.parse(url).getHost();
            return host == null ? url : host;
        } catch (Exception e) {
            return url;
        }
    }

    private boolean handleNav(Uri uri) {
        if (uri == null) {
            return true;
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (scheme.equals("http") || scheme.equals("https")) {
            if (isLocalTarget(uri)) {
                blocked("已拦截本机/局域网地址");
                return true;
            }
            if (scheme.equals("http") && httpsOnly) {
                blocked("已拦截明文 http（点下方「仅 HTTPS」可放行）");
                return true;
            }
            return false;
        }
        blocked("已拦截跳转：" + (scheme.isEmpty() ? uri.toString() : scheme + ":"));
        return true;
    }

    // ------------------------------------------------------------- 操作

    private void pasteAndOpen() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            ClipData clip = cm == null ? null : cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) {
                Toast.makeText(this, "剪贴板是空的", Toast.LENGTH_SHORT).show();
                return;
            }
            CharSequence text = clip.getItemAt(0).coerceToText(this);
            String s = text == null ? "" : text.toString().trim();
            if (s.isEmpty()) {
                Toast.makeText(this, "剪贴板是空的", Toast.LENGTH_SHORT).show();
                return;
            }
            urlInput.setText(s);
            openFromInput();
        } catch (Exception e) {
            Toast.makeText(this, "读不到剪贴板，请手动长按粘贴", Toast.LENGTH_SHORT).show();
        }
    }

    private void openFromInput() {
        String url = normalizeUrl(urlInput.getText().toString());
        if (url == null) {
            setStatus("\u26A0 没识别出 http/https 链接", C_DANGER);
            Toast.makeText(this, "只接受 http/https 链接", Toast.LENGTH_SHORT).show();
            return;
        }
        Uri parsed = Uri.parse(url);
        String scheme = parsed.getScheme() == null ? "" : parsed.getScheme().toLowerCase(Locale.ROOT);
        if (scheme.equals("http") && httpsOnly) {
            setStatus("\u26A0 仅 HTTPS 模式：已拒绝明文 http 链接（可点下方开关放行）", C_WARN);
            Toast.makeText(this, "仅 HTTPS 模式：请改用 https 链接", Toast.LENGTH_SHORT).show();
            return;
        }
        if (isLocalTarget(parsed)) {
            setStatus("\u26A0 本机/局域网地址不在沙盒允许范围", C_DANGER);
            Toast.makeText(this, "本机/局域网地址已拦截", Toast.LENGTH_SHORT).show();
            return;
        }
        hideKeyboard();
        urlInput.setText(url);
        urlInput.clearFocus();
        if (web == null) {
            ensureWeb();
        }
        if (web == null) {
            setStatus("\u26A0 页面容器没准备好，请返回重进", C_DANGER);
            return;
        }
        welcomeShown = false;
        retriedWithStorage = false;
        lastLoadedUrl = url;
        web.loadUrl(url);
    }

    /** 从任意粘进来的文本里抠出 http(s) 链接；只有 host 的裸域名补 https://。 */
    static String normalizeUrl(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return null;
        }
        String low = s.toLowerCase(Locale.ROOT);
        int httpsIdx = low.indexOf("https://");
        int httpIdx = low.indexOf("http://");
        int idx;
        if (httpsIdx >= 0 && (httpIdx < 0 || httpsIdx <= httpIdx)) {
            idx = httpsIdx;
        } else {
            idx = httpIdx;
        }

        if (idx >= 0) {
            s = s.substring(idx);
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c <= ' ' || c == '"' || c == '\u3000') {
                    s = s.substring(0, i);
                    break;
                }
            }
        } else {
            if (s.indexOf(' ') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\t') >= 0) {
                return null;
            }
            if (s.contains("://")) {
                return null;
            }
            s = "https://" + s;
        }

        // 去掉分享文本末尾的标点
        while (!s.isEmpty()) {
            char c = s.charAt(s.length() - 1);
            if (c == ')' || c == ']' || c == '>' || c == ',' || c == '\u3002'
                    || c == '\uFF0C' || c == '\uFF09' || c == '\u3001') {
                s = s.substring(0, s.length() - 1);
            } else {
                break;
            }
        }

        Uri u;
        try {
            u = Uri.parse(s);
        } catch (Exception e) {
            return null;
        }
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            return null;
        }
        String host = u.getHost();
        if (host == null || host.isEmpty() || host.indexOf('.') < 0) {
            return null;
        }
        return s;
    }

    private void goBackOrHome() {
        if (web != null && web.canGoBack()) {
            web.goBack();
        } else if (!welcomeShown) {
            loadWelcome();
        } else {
            finish();
        }
    }

    private void loadWelcome() {
        welcomeShown = true;
        setStatus("就绪 · 把链接放进上面的框", C_MUTED);
        if (web != null) {
            web.loadDataWithBaseURL(null, WELCOME_HTML, "text/html", "UTF-8", null);
        }
    }

    private void setStatus(String text, int color) {
        if (statusView != null) {
            statusView.setText(text);
            statusView.setTextColor(color);
        }
    }

    private void blocked(String msg) {
        setStatus("\uD83D\uDED1 " + msg, C_WARN);
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private void hideKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager)
                    getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null && urlInput != null) {
                imm.hideSoftInputFromWindow(urlInput.getWindowToken(), 0);
            }
        } catch (Exception ignored) {
        }
    }

    // ----------------------------------------------------------- 生命周期

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
            return;
        }
        if (!welcomeShown) {
            loadWelcome();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (web != null) {
            web.onPause();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateVpnChip();
        if (web != null) {
            web.onResume();
        } else if (needWeb) {
            needWeb = false;
            ensureWeb();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        // 真正看不见了（回桌面/切 App/锁屏）就清空；单纯旋转屏幕不算
        if (!isChangingConfigurations() && !isFinishing()) {
            wipe();
            wiped = false;
            needWeb = true;
        }
    }

    @Override
    protected void onDestroy() {
        wipe();
        super.onDestroy();
    }

    /** 清空一切可能残留的网页状态，然后销毁 WebView。 */
    private void wipe() {
        if (wiped) {
            return;
        }
        wiped = true;
        clearDebug();
        dismissStorageDialog();
        WebView old = web;
        web = null;
        try {
            if (old != null) {
                old.stopLoading();
                old.loadUrl("about:blank");
                old.clearHistory();
                old.clearCache(true);
                old.clearFormData();
                old.clearSslPreferences();
            }
            CookieManager cm = CookieManager.getInstance();
            cm.removeAllCookies(null);
            cm.removeSessionCookies(null);
            WebStorage.getInstance().deleteAllData();
            WebViewDatabase.getInstance(this).clearHttpAuthUsernamePassword();
        } catch (Throwable ignored) {
        }
        try {
            if (old != null) {
                old.destroy();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (webSlot != null) {
                webSlot.removeAllViews();
            }
            if (urlInput != null) {
                urlInput.setText("");
            }
        } catch (Throwable ignored) {
        }
        wipeDisk();
    }

    /** 清掉 WebView 在应用私有目录落下的东西（缓存、Code Cache、Service Worker 等）。 */
    private void wipeDisk() {
        try {
            File dataDir = getDataDir();
            deleteChildren(new File(dataDir, "app_webview"));
            deleteChildren(new File(dataDir, "app_textures"));
            deleteChildren(new File(dataDir, "cache"));
            deleteChildren(getCacheDir());
        } catch (Throwable ignored) {
        }
    }

    private static void deleteChildren(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return;
        }
        File[] kids = dir.listFiles();
        if (kids == null) {
            return;
        }
        for (File kid : kids) {
            deleteRecursively(kid);
        }
    }

    private static void deleteRecursively(File f) {
        if (f == null) {
            return;
        }
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File kid : kids) {
                    deleteRecursively(kid);
                }
            }
        }
        // 删不掉（被 Chromium 进程占用）就下次再删，不抛错
        f.delete();
    }
}
