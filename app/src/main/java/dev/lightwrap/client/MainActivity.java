package dev.lightwrap.client;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Message;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceError;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;
import android.widget.TextView;
import android.widget.ScrollView;
import android.widget.Switch;

import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.core.view.WindowCompat;
import androidx.webkit.WebSettingsCompat;
import androidx.webkit.WebViewFeature;
import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class MainActivity extends Activity {
    private static final int REQUEST_FILE_CHOOSER = 4101;
    private static final int REQUEST_WEB_PERMISSIONS = 4102;

    private FrameLayout root;
    private WebView webView;
    private ProgressBar progressBar;
    private SwipeRefreshLayout swipeRefreshLayout;
    private Button translateButton;
    private SharedPreferences preferences;
    private PageTranslationBridge translationBridge;
    private boolean pageTranslated;
    private ProxyDiscovery proxyDiscovery;

    private ValueCallback<Uri[]> filePathCallback;
    private Uri cameraOutputUri;
    private File cameraOutputFile;

    private PermissionRequest pendingWebPermissionRequest;
    private AlertDialog pendingPermissionDialog;
    private String[] pendingWebResources = new String[0];

    private String startUrl;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        startUrl = decodeStartUrl();
        Window window = getWindow();
        WindowCompat.setDecorFitsSystemWindows(window, true);
        window.setStatusBarColor(Color.BLACK);
        window.setNavigationBarColor(Color.BLACK);
        window.getDecorView().setSystemUiVisibility(0);

        preferences = getSharedPreferences("web2apk_settings", MODE_PRIVATE);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        LinearLayout pageLayout = new LinearLayout(this);
        pageLayout.setOrientation(LinearLayout.VERTICAL);
        root.addView(pageLayout, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        LinearLayout toolbar = new LinearLayout(this);
        toolbar.setOrientation(LinearLayout.HORIZONTAL);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setBackgroundColor(Color.rgb(20, 20, 20));
        Button refreshButton = createToolbarButton("⟳");
        refreshButton.setOnClickListener(v -> {
            if (webView != null) webView.reload();
        });
        translateButton = createToolbarButton("ترجمه");
        translateButton.setOnClickListener(v -> togglePageTranslation());
        Button settingsButton = createToolbarButton("⚙");
        settingsButton.setOnClickListener(v -> showSettingsDialog());
        toolbar.addView(refreshButton, new LinearLayout.LayoutParams(0, dp(44), 1f));
        toolbar.addView(translateButton, new LinearLayout.LayoutParams(0, dp(44), 2f));
        toolbar.addView(settingsButton, new LinearLayout.LayoutParams(0, dp(44), 1f));
        pageLayout.addView(toolbar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
        ));

        swipeRefreshLayout = new SwipeRefreshLayout(this);
        swipeRefreshLayout.setColorSchemeColors(Color.rgb(128, 203, 196));
        swipeRefreshLayout.setOnChildScrollUpCallback((parent, child) ->
                webView != null && webView.canScrollVertically(-1)
        );
        swipeRefreshLayout.setOnRefreshListener(() -> {
            if (webView != null) webView.reload();
            else swipeRefreshLayout.setRefreshing(false);
        });

        webView = new WebView(this);
        webView.setBackgroundColor(Color.BLACK);
        swipeRefreshLayout.addView(webView, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));
        pageLayout.addView(swipeRefreshLayout, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ));

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        progressBar.setProgressTintList(android.content.res.ColorStateList.valueOf(Color.rgb(128, 203, 196)));
        progressBar.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(Color.rgb(128, 203, 196)));
        FrameLayout.LayoutParams progressParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(2),
                Gravity.TOP
        );
        root.addView(progressBar, progressParams);
        setContentView(root);

        attachTranslationBridge();
        configureWebView();

        applyProxySettings(false, () -> {
            if (isFinishing() || isDestroyed()) return;
            if (savedInstanceState != null && webView.restoreState(savedInstanceState) != null) {
                // Restored WebView history/state.
            } else {
                webView.loadUrl(startUrl);
            }
        });
    }

    private Button createToolbarButton(String label) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextColor(Color.rgb(128, 203, 196));
        button.setBackgroundColor(Color.TRANSPARENT);
        return button;
    }

    private void attachTranslationBridge() {
        if (translationBridge != null) translationBridge.close();
        String target = preferences.getString("translation_target", "fa");
        translationBridge = new PageTranslationBridge(this, webView, target,
                (success, message) -> {
                    pageTranslated = success;
                    if (translateButton != null) {
                        translateButton.setText(pageTranslated ? "بازگردانی" : "ترجمه");
                    }
                });
        webView.addJavascriptInterface(translationBridge, "NativePageTranslator");
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private String decodeStartUrl() {
        try {
            byte[] decoded = android.util.Base64.decode(BuildConfig.START_URL_B64, android.util.Base64.DEFAULT);
            String value = new String(decoded, StandardCharsets.UTF_8).trim();
            Uri uri = Uri.parse(value);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || TextUtils.isEmpty(uri.getHost())) {
                return "https://example.com";
            }
            return value;
        } catch (RuntimeException error) {
            return "https://example.com";
        }
    }

    private void configureWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setLoadsImagesAutomatically(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        settings.setSupportMultipleWindows(true);
        // Allow user-initiated and inline autoplay previews used by modern video sites.
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            settings.setSafeBrowsingEnabled(true);
        }

        // The Android theme is dark. WebView first honors the site's own dark CSS,
        // then applies algorithmic darkening when the site has no dark theme.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, true);
        }

        CookieManager cookieManager = CookieManager.getInstance();
        cookieManager.setAcceptCookie(true);
        // Some SSO and embedded web apps rely on third-party cookies. Each APK
        // still has its own app UID and private WebView data directory.
        cookieManager.setAcceptThirdPartyCookies(webView, true);

        // WebView debugging is intentionally disabled in distributed builds.
        WebView.setWebContentsDebuggingEnabled(false);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return routeNavigation(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return routeNavigation(Uri.parse(url));
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                progressBar.setVisibility(View.VISIBLE);
                progressBar.setProgress(5);
                pageTranslated = false;
                if (translationBridge != null) translationBridge.cancelPendingTranslation();
                if (translateButton != null) translateButton.setText("ترجمه");
                super.onPageStarted(view, url, favicon);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                CookieManager.getInstance().flush();
                progressBar.setProgress(100);
                progressBar.setVisibility(View.GONE);
                if (swipeRefreshLayout != null) swipeRefreshLayout.setRefreshing(false);
                super.onPageFinished(view, url);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) {
                    if (swipeRefreshLayout != null) swipeRefreshLayout.setRefreshing(false);
                    progressBar.setVisibility(View.GONE);
                }
                super.onReceivedError(view, request, error);
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                // A Chromium renderer can be reclaimed by Android under memory pressure.
                // Tear down the dead view completely and recreate it rather than leaving
                // the Activity stuck on a blank page or crashing the host process.
                String restoreUrl = view.getUrl();
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                    filePathCallback = null;
                }
                if (pendingWebPermissionRequest != null) {
                    pendingWebPermissionRequest.deny();
                    pendingWebPermissionRequest = null;
                    pendingWebResources = new String[0];
                }
                if (pendingPermissionDialog != null) {
                    pendingPermissionDialog.dismiss();
                    pendingPermissionDialog = null;
                }
                ViewGroup parent = (ViewGroup) view.getParent();
                if (parent != null) parent.removeView(view);
                view.stopLoading();
                view.setWebChromeClient(null);
                view.setWebViewClient(null);
                view.destroy();

                webView = new WebView(MainActivity.this);
                webView.setBackgroundColor(Color.BLACK);
                swipeRefreshLayout.addView(webView, 0, new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                ));
                attachTranslationBridge();
                configureWebView();
                webView.loadUrl(TextUtils.isEmpty(restoreUrl) ? startUrl : restoreUrl);
                showToast("موتور صفحه دوباره راه‌اندازی شد.");
                return true;
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                progressBar.setProgress(newProgress);
                if (newProgress >= 100) {
                    progressBar.setVisibility(View.GONE);
                } else if (progressBar.getVisibility() != View.VISIBLE) {
                    progressBar.setVisibility(View.VISIBLE);
                }
            }

            @Override
            public boolean onShowFileChooser(
                    WebView view,
                    ValueCallback<Uri[]> callback,
                    FileChooserParams params
            ) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                cameraOutputUri = null;
                cameraOutputFile = null;

                try {
                    launchFileChooser(params);
                    return true;
                } catch (Exception error) {
                    filePathCallback = null;
                    callback.onReceiveValue(null);
                    showToast("باز کردن انتخاب‌گر فایل ممکن نشد.");
                    return false;
                }
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                return routePopupIntoMainWebView(resultMsg);
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> handleWebPermissionRequest(request));
            }

            @Override
            public void onPermissionRequestCanceled(PermissionRequest request) {
                runOnUiThread(() -> {
                    if (pendingWebPermissionRequest == request) {
                        pendingWebPermissionRequest = null;
                        pendingWebResources = new String[0];
                        if (pendingPermissionDialog != null) {
                            pendingPermissionDialog.dismiss();
                            pendingPermissionDialog = null;
                        }
                    }
                });
            }
        });

        webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) ->
                enqueueDownload(url, userAgent, contentDisposition, mimeType)
        );

        webView.setFocusable(true);
        webView.setFocusableInTouchMode(true);
    }

    /**
     * All ordinary web links (including links to other domains) stay in this WebView.
     * Non-web schemes such as tel: and mailto: are handed to their matching Android app.
     */
    private boolean routeNavigation(Uri uri) {
        String scheme = uri.getScheme();
        if (scheme == null) return true;

        if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)
                || "about".equalsIgnoreCase(scheme)
                || "data".equalsIgnoreCase(scheme)
                || "blob".equalsIgnoreCase(scheme)
                || "javascript".equalsIgnoreCase(scheme)) {
            return false;
        }

        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException error) {
            showToast("برای این نوع لینک برنامه‌ای پیدا نشد.");
        }
        return true;
    }

    private boolean routePopupIntoMainWebView(Message resultMsg) {
        if (resultMsg == null || !(resultMsg.obj instanceof WebView.WebViewTransport)) {
            return false;
        }

        WebView popup = new WebView(this);
        popup.setVisibility(View.INVISIBLE);
        popup.getSettings().setJavaScriptEnabled(true);
        popup.getSettings().setDomStorageEnabled(true);
        popup.getSettings().setMediaPlaybackRequiresUserGesture(false);
        CookieManager.getInstance().setAcceptThirdPartyCookies(popup, true);
        root.addView(popup, new FrameLayout.LayoutParams(1, 1));

        final boolean[] forwarded = {false};
        WebViewClient popupClient = new WebViewClient() {
            private void forward(String url) {
                if (forwarded[0] || url == null || "about:blank".equals(url)) return;
                forwarded[0] = true;
                Uri destination = Uri.parse(url);
                if ("http".equalsIgnoreCase(destination.getScheme())
                        || "https".equalsIgnoreCase(destination.getScheme())) {
                    webView.loadUrl(url);
                } else {
                    routeNavigation(destination);
                }
                root.removeView(popup);
                popup.destroy();
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                forward(request.getUrl().toString());
                return true;
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                forward(url);
            }
        };
        popup.setWebViewClient(popupClient);

        WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
        transport.setWebView(popup);
        resultMsg.sendToTarget();
        return true;
    }

    private void togglePageTranslation() {
        if (webView == null) return;
        if (pageTranslated) {
            webView.evaluateJavascript(
                    "if(window.__nativeUndoTranslation){window.__nativeUndoTranslation();}",
                    value -> {
                        pageTranslated = false;
                        translateButton.setText("ترجمه");
                    }
            );
            return;
        }
        if (translationBridge != null) translationBridge.armForUserGesture();
        String script = "(function(){"
                + "if(!document.body||!window.NativePageTranslator)return;"
                + "var nodes=[],texts=[],total=0;"
                + "var skip='script,style,noscript,textarea,input,select,option,code,pre,svg,[contenteditable=\"true\"],[aria-hidden=\"true\"]';"
                + "var walker=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT);"
                + "var n;while((n=walker.nextNode())&&nodes.length<250&&total<18000){"
                + "var p=n.parentElement,t=n.nodeValue||'';"
                + "if(!p||!t.trim()||t.trim().length<2||t.length>1200||p.closest(skip))continue;"
                + "nodes.push(n);texts.push(t);total+=t.length;}"
                + "if(!nodes.length){NativePageTranslator.translatePage('[]');return;}"
                + "window.__nativeTranslateNodes=nodes;"
                + "window.__nativeOriginalTexts=nodes.map(function(x){return x.nodeValue;});"
                + "window.__nativeApplyTranslations=function(json){try{var a=JSON.parse(json);"
                + "for(var i=0;i<nodes.length&&i<a.length;i++){if(nodes[i].isConnected)nodes[i].nodeValue=a[i];}}catch(e){}};"
                + "window.__nativeUndoTranslation=function(){for(var i=0;i<nodes.length&&i<window.__nativeOriginalTexts.length;i++)"
                + "{if(nodes[i].isConnected)nodes[i].nodeValue=window.__nativeOriginalTexts[i];}};"
                + "NativePageTranslator.translatePage(JSON.stringify(texts));"
                + "})();";
        webView.evaluateJavascript(script, null);
    }

    private void showSettingsDialog() {
        new AlertDialog.Builder(this)
                .setTitle("تنظیمات")
                .setItems(new String[]{"مدیریت پراکسی و منابع", "تنظیم دستی پراکسی", "زبان ترجمه"}, (dialog, which) -> {
                    if (which == 0) showProxyManagerDialog();
                    else if (which == 1) showProxyDialog();
                    else showTranslationLanguageDialog();
                })
                .setNegativeButton("بستن", null)
                .show();
    }

    private void showProxyManagerDialog() {
        final List<ProxySourceStore.Source> sources = ProxySourceStore.load(preferences);
        final Dialog manager = new Dialog(this);
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setPadding(dp(18), dp(14), dp(18), dp(14));
        shell.setBackground(proxyDrawable(Color.rgb(10, 17, 22), dp(24)));

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        TextView title = proxyText("PROXY CONTROL", 18, Color.WHITE, true);
        TextView subtitle = proxyText("منابع، آزمایش زنده و اتصال WebView", 12, Color.rgb(153, 174, 181), false);
        titleBox.addView(title);
        titleBox.addView(subtitle);
        header.addView(titleBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button close = proxyButton("✕");
        close.setOnClickListener(v -> manager.dismiss());
        header.addView(close, new LinearLayout.LayoutParams(dp(44), dp(42)));
        shell.addView(header);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, dp(12), 0, dp(12));
        scroll.addView(content);
        shell.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout sourceCard = proxyCard();
        LinearLayout sourceHeader = new LinearLayout(this);
        sourceHeader.setGravity(Gravity.CENTER_VERTICAL);
        TextView sourceTitle = proxyText("منابع فهرست", 16, Color.WHITE, true);
        sourceHeader.addView(sourceTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button addSource = proxyButton("+ افزودن");
        sourceHeader.addView(addSource);
        sourceCard.addView(sourceHeader);
        TextView sourceHint = proxyText("منابع فعال در اسکن بعدی خوانده می‌شوند. URL باید HTTPS باشد.", 12,
                Color.rgb(145, 165, 174), false);
        sourceCard.addView(sourceHint);
        LinearLayout sourceRows = new LinearLayout(this);
        sourceRows.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams sourceRowsParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sourceRowsParams.topMargin = dp(8);
        sourceCard.addView(sourceRows, sourceRowsParams);
        content.addView(sourceCard);

        LinearLayout liveCard = proxyCard();
        TextView liveTitle = proxyText("آزمایش زنده", 16, Color.WHITE, true);
        TextView liveStatus = proxyText("آماده · هنوز اسکن شروع نشده", 13, Color.rgb(128, 203, 196), true);
        TextView liveStats = proxyText("0 تست‌شده   ·   0 فعال   ·   0 ناموفق", 12, Color.rgb(170, 190, 197), false);
        ProgressBar liveProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        liveProgress.setMax(100);
        liveProgress.setProgress(0);
        liveProgress.setProgressTintList(android.content.res.ColorStateList.valueOf(Color.rgb(80, 220, 190)));
        liveProgress.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.rgb(39, 57, 64)));
        TextView liveLog = proxyText("گزارش رویدادهای اسکن اینجا نمایش داده می‌شود.", 11,
                Color.rgb(180, 198, 204), false);
        liveLog.setGravity(Gravity.TOP | Gravity.START);
        liveLog.setMaxLines(9);
        liveLog.setMinLines(5);
        liveLog.setBackground(proxyDrawable(Color.rgb(5, 11, 15), dp(12)));
        liveLog.setPadding(dp(12), dp(10), dp(12), dp(10));
        liveCard.addView(liveTitle);
        liveCard.addView(liveStatus);
        LinearLayout.LayoutParams statsParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statsParams.topMargin = dp(6);
        liveCard.addView(liveStats, statsParams);
        LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(6));
        progressParams.topMargin = dp(10);
        liveCard.addView(liveProgress, progressParams);
        LinearLayout.LayoutParams logParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        logParams.topMargin = dp(10);
        liveCard.addView(liveLog, logParams);
        LinearLayout.LayoutParams liveCardParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        liveCardParams.topMargin = dp(12);
        content.addView(liveCard, liveCardParams);

        LinearLayout actions = new LinearLayout(this);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        Button scanButton = proxyButton("▶  شروع اسکن");
        actions.addView(scanButton, new LinearLayout.LayoutParams(0, dp(48), 1f));
        Button resetSources = proxyButton("بازنشانی منابع");
        LinearLayout.LayoutParams resetParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
        resetParams.leftMargin = dp(8);
        actions.addView(resetSources, resetParams);
        LinearLayout.LayoutParams actionsParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actionsParams.topMargin = dp(12);
        content.addView(actions, actionsParams);

        LinearLayout resultsCard = proxyCard();
        TextView resultsTitle = proxyText("پراکسی‌های تأییدشده", 16, Color.WHITE, true);
        TextView resultsHint = proxyText("فقط مواردی نمایش داده می‌شوند که درخواست HTTPS واقعی را با موفقیت عبور داده‌اند.",
                12, Color.rgb(145, 165, 174), false);
        LinearLayout resultRows = new LinearLayout(this);
        resultRows.setOrientation(LinearLayout.VERTICAL);
        resultsCard.addView(resultsTitle);
        resultsCard.addView(resultsHint);
        resultsCard.addView(resultRows);
        LinearLayout.LayoutParams resultsParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        resultsParams.topMargin = dp(12);
        content.addView(resultsCard, resultsParams);

        Switch enabledSwitch = new Switch(this);
        enabledSwitch.setText("فعال‌سازی پراکسی انتخاب‌شده برای WebView");
        enabledSwitch.setTextColor(Color.WHITE);
        enabledSwitch.setChecked(preferences.getBoolean("proxy_enabled", false));
        LinearLayout connectionCard = proxyCard();
        TextView selectedLabel = proxyText("اتصال فعلی: "
                + preferences.getString("proxy_endpoint", "بدون پراکسی"), 12,
                Color.rgb(170, 190, 197), false);
        connectionCard.addView(enabledSwitch);
        connectionCard.addView(selectedLabel);
        LinearLayout.LayoutParams connectionParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        connectionParams.topMargin = dp(12);
        content.addView(connectionCard, connectionParams);

        manager.setContentView(shell);
        manager.setOnDismissListener(dialog -> {
            if (proxyDiscovery != null) {
                proxyDiscovery.close();
                proxyDiscovery = null;
            }
        });
        manager.show();
        if (manager.getWindow() != null) {
            manager.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            manager.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }

        Runnable[] refreshSources = new Runnable[1];
        refreshSources[0] = () -> {
            sourceRows.removeAllViews();
            for (int i = 0; i < sources.size(); i++) {
                final int index = i;
                ProxySourceStore.Source source = sources.get(i);
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(dp(10), dp(10), dp(10), dp(10));
                row.setBackground(proxyDrawable(Color.rgb(17, 29, 36), dp(14)));
                LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rowParams.topMargin = dp(6);
                sourceRows.addView(row, rowParams);

                LinearLayout rowTop = new LinearLayout(this);
                rowTop.setGravity(Gravity.CENTER_VERTICAL);
                TextView name = proxyText(source.name, 13, Color.WHITE, true);
                rowTop.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                Switch active = new Switch(this);
                active.setChecked(source.enabled);
                active.setOnCheckedChangeListener((button, checked) -> {
                    sources.set(index, source.withEnabled(checked));
                    ProxySourceStore.save(preferences, sources);
                });
                rowTop.addView(active);
                row.addView(rowTop);
                TextView url = proxyText(source.url, 10, Color.rgb(145, 165, 174), false);
                url.setTextIsSelectable(true);
                row.addView(url);
                LinearLayout rowActions = new LinearLayout(this);
                rowActions.setGravity(Gravity.END);
                Button edit = proxyButton("ویرایش");
                edit.setOnClickListener(v -> showProxySourceEditor(source, (nameValue, urlValue) -> {
                    sources.set(index, source.withValues(nameValue, urlValue));
                    ProxySourceStore.save(preferences, sources);
                    refreshSources[0].run();
                }));
                Button remove = proxyButton("حذف");
                remove.setOnClickListener(v -> new AlertDialog.Builder(this)
                        .setTitle("حذف منبع")
                        .setMessage("منبع «" + source.name + "» از فهرست حذف شود؟")
                        .setNegativeButton("لغو", null)
                        .setPositiveButton("حذف", (d, w) -> {
                            sources.remove(index);
                            ProxySourceStore.save(preferences, sources);
                            refreshSources[0].run();
                        }).show());
                rowActions.addView(edit);
                rowActions.addView(remove);
                row.addView(rowActions);
            }
            if (sources.isEmpty()) {
                TextView empty = proxyText("منبعی ثبت نشده است؛ یک URL اضافه کن یا منابع پیش‌فرض را بازگردان.",
                        12, Color.rgb(145, 165, 174), false);
                sourceRows.addView(empty);
            }
        };
        refreshSources[0].run();

        addSource.setOnClickListener(v -> showProxySourceEditor(null, (nameValue, urlValue) -> {
            sources.add(ProxySourceStore.create(nameValue, urlValue));
            ProxySourceStore.save(preferences, sources);
            refreshSources[0].run();
        }));
        resetSources.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("بازنشانی منابع")
                .setMessage("فهرست فعلی با سه منبع پیش‌فرض جایگزین شود؟")
                .setNegativeButton("انصراف", null)
                .setPositiveButton("بازنشانی", (d, w) -> {
                    sources.clear();
                    sources.addAll(ProxySourceStore.defaults());
                    ProxySourceStore.save(preferences, sources);
                    refreshSources[0].run();
                }).show());

        enabledSwitch.setOnCheckedChangeListener((button, checked) -> {
            preferences.edit().putBoolean("proxy_enabled", checked).apply();
            applyProxySettings(true, null);
        });

        final ArrayList<String> logLines = new ArrayList<>();
        final ArrayList<ProxyDiscovery.ProxyEntry> discovered = new ArrayList<>();
        final boolean[] scanning = {false};
        scanButton.setOnClickListener(v -> {
            if (scanning[0]) {
                if (proxyDiscovery != null) proxyDiscovery.close();
                proxyDiscovery = null;
                scanning[0] = false;
                scanButton.setText("▶  شروع اسکن");
                liveStatus.setText("اسکن لغو شد.");
                return;
            }
            ArrayList<ProxySourceStore.Source> activeSources = new ArrayList<>();
            for (ProxySourceStore.Source source : sources) if (source.enabled) activeSources.add(source);
            if (activeSources.isEmpty()) {
                liveStatus.setText("ابتدا حداقل یک منبع را فعال کن.");
                return;
            }
            discovered.clear();
            resultRows.removeAllViews();
            logLines.clear();
            liveLog.setText("");
            liveProgress.setProgress(0);
            liveProgress.setMax(100);
            liveStatus.setText("در حال دریافت فهرست منابع…");
            liveStats.setText("0 تست‌شده   ·   0 فعال   ·   0 ناموفق");
            scanning[0] = true;
            scanButton.setText("■  لغو اسکن");
            if (proxyDiscovery != null) proxyDiscovery.close();
            proxyDiscovery = new ProxyDiscovery();
            ProxyDiscovery activeDiscovery = proxyDiscovery;
            activeDiscovery.start(activeSources, new ProxyDiscovery.Callback() {
                @Override
                public void onEvent(ProxyDiscovery.Event event) {
                    if (!manager.isShowing() || activeDiscovery != proxyDiscovery) return;
                    if (event.total > 0) {
                        liveProgress.setMax(event.total);
                        liveProgress.setProgress(Math.min(event.tested, event.total));
                    }
                    liveStats.setText(event.tested + " تست‌شده   ·   "
                            + event.passed + " فعال   ·   " + event.failed + " ناموفق");
                    liveStatus.setText(event.message);
                    logLines.add(event.message);
                    while (logLines.size() > 35) logLines.remove(0);
                    StringBuilder output = new StringBuilder();
                    for (String line : logLines) output.append("› ").append(line).append('\n');
                    liveLog.setText(output.toString());
                    if (event.result != null) {
                        discovered.add(event.result);
                        addProxyResultRow(resultRows, event.result, selectedLabel, enabledSwitch, manager);
                    }
                }

                @Override
                public void onComplete(List<ProxyDiscovery.ProxyEntry> working, String error) {
                    if (!manager.isShowing() || activeDiscovery != proxyDiscovery) return;
                    scanning[0] = false;
                    scanButton.setText("↻  اسکن دوباره");
                    proxyDiscovery = null;
                    activeDiscovery.close();
                    if (working == null || working.isEmpty()) {
                        liveStatus.setText(TextUtils.isEmpty(error)
                                ? "پراکسی فعالی پیدا نشد." : "اسکن تمام شد: " + error);
                    } else {
                        liveStatus.setText("اسکن تمام شد · " + working.size() + " پراکسی فعال پیدا شد.");
                    }
                }
            });
        });
    }

    private void addProxyResultRow(LinearLayout parent, ProxyDiscovery.ProxyEntry entry,
                                   TextView selectedLabel, Switch enabledSwitch, Dialog manager) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(10), dp(10), dp(10), dp(10));
        row.setBackground(proxyDrawable(Color.rgb(17, 29, 36), dp(14)));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(7);
        parent.addView(row, params);

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView country = proxyText(TextUtils.isEmpty(entry.country) ? "🌐 کشور نامشخص" : "🌐 " + entry.country
                + (TextUtils.isEmpty(entry.countryCode) ? "" : " · " + entry.countryCode),
                14, Color.WHITE, true);
        top.addView(country, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView latency = proxyText(entry.verifiedLatencyMs + " ms", 12,
                entry.verifiedLatencyMs < 1200 ? Color.rgb(80, 220, 170) : Color.rgb(255, 195, 95), true);
        top.addView(latency);
        row.addView(top);
        row.addView(proxyText(entry.ip + ":" + entry.port + "   ·   Exit: " + entry.exitIp,
                11, Color.rgb(155, 178, 185), false));
        row.addView(proxyText("منبع: " + entry.sourceName, 10, Color.rgb(125, 149, 157), false));
        Button use = proxyButton("استفاده از این پراکسی");
        use.setOnClickListener(v -> {
            preferences.edit()
                    .putBoolean("proxy_enabled", true)
                    .putString("proxy_endpoint", entry.endpoint())
                    .putString("proxy_selected_country", entry.country)
                    .putString("proxy_selected_country_code", entry.countryCode)
                    .apply();
            enabledSwitch.setChecked(true);
            selectedLabel.setText("اتصال فعلی: " + entry.endpoint());
            applyProxySettings(true, null);
            manager.dismiss();
        });
        row.addView(use);
    }

    private interface ProxySourceSaveCallback {
        void onSave(String name, String url);
    }

    private void showProxySourceEditor(ProxySourceStore.Source source, ProxySourceSaveCallback callback) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(18), dp(8), dp(18), 0);
        EditText name = new EditText(this);
        name.setSingleLine(true);
        name.setHint("نام منبع");
        EditText url = new EditText(this);
        url.setSingleLine(true);
        url.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        url.setHint("https://example.com/proxies.json");
        if (source != null) {
            name.setText(source.name);
            url.setText(source.url);
        }
        form.addView(name);
        form.addView(url);
        AlertDialog editor = new AlertDialog.Builder(this)
                .setTitle(source == null ? "افزودن منبع پراکسی" : "ویرایش منبع")
                .setView(form)
                .setNegativeButton("انصراف", null)
                .setPositiveButton("ذخیره", null)
                .create();
        editor.setOnShowListener(ignored -> editor.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String nameValue = name.getText().toString().trim();
            String urlValue = url.getText().toString().trim();
            if (nameValue.isEmpty()) {
                name.setError("نام منبع الزامی است");
                return;
            }
            if (!ProxySourceStore.isValidSourceUrl(urlValue)) {
                url.setError("آدرس معتبر HTTPS وارد کن");
                return;
            }
            editor.dismiss();
            callback.onSave(nameValue, urlValue);
        }));
        editor.show();
    }

    private LinearLayout proxyCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        card.setBackground(proxyDrawable(Color.rgb(14, 24, 30), dp(18)));
        return card;
    }

    private TextView proxyText(String value, int sizeSp, int color, boolean bold) {
        TextView text = new TextView(this);
        text.setText(value);
        text.setTextSize(sizeSp);
        text.setTextColor(color);
        if (bold) text.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        text.setPadding(0, dp(3), 0, dp(3));
        return text;
    }

    private Button proxyButton(String label) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(12);
        button.setAllCaps(false);
        button.setTextColor(Color.rgb(128, 203, 196));
        button.setBackground(proxyDrawable(Color.rgb(26, 49, 55), dp(12)));
        button.setPadding(dp(10), 0, dp(10), 0);
        return button;
    }

    private GradientDrawable proxyDrawable(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(radius);
        drawable.setStroke(dp(1), Color.rgb(35, 57, 64));
        return drawable;
    }

    private void showProxyDialog() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int padding = dp(18);
        form.setPadding(padding, dp(8), padding, 0);

        CheckBox enabled = new CheckBox(this);
        enabled.setText("فعال‌سازی پروکسی برای WebView");
        enabled.setTextColor(Color.WHITE);
        enabled.setChecked(preferences.getBoolean("proxy_enabled", false));
        form.addView(enabled);

        EditText endpoint = new EditText(this);
        endpoint.setSingleLine(true);
        endpoint.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        endpoint.setHint("http://proxy.example:8080");
        endpoint.setText(preferences.getString("proxy_endpoint", ""));
        form.addView(endpoint);

        EditText bypass = new EditText(this);
        bypass.setSingleLine(false);
        bypass.setMinLines(1);
        bypass.setHint("دامنه‌های مستقیم، جداشده با کاما (اختیاری)");
        bypass.setText(preferences.getString("proxy_bypass", "localhost,127.0.0.1"));
        form.addView(bypass);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("پروکسی داخلی WebView")
                .setView(form)
                .setNegativeButton("انصراف", null)
                .setNeutralButton("مدیریت منابع و تست زنده", (ignored, which) -> showProxyManagerDialog())
                .setPositiveButton("ذخیره", null)
                .create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            boolean useProxy = enabled.isChecked();
            String value = endpoint.getText().toString().trim();
            if (useProxy && !isValidProxyEndpoint(value)) {
                endpoint.setError("آدرس باید مانند http://host:port یا https://host:port باشد");
                return;
            }
            preferences.edit()
                    .putBoolean("proxy_enabled", useProxy)
                    .putString("proxy_endpoint", value)
                    .putString("proxy_bypass", bypass.getText().toString().trim())
                    .apply();
            dialog.dismiss();
            applyProxySettings(true, null);
        }));
        dialog.show();
    }

    private void discoverWorkingProxies() {
        if (proxyDiscovery != null) proxyDiscovery.close();
        proxyDiscovery = new ProxyDiscovery();

        AlertDialog progress = new AlertDialog.Builder(this)
                .setTitle("بررسی پراکسی‌های عمومی")
                .setMessage("فهرست دریافت می‌شود و اتصال HTTPS هر پراکسی جداگانه آزمایش خواهد شد. این کار ممکن است تا حدود یک دقیقه طول بکشد.")
                .setNegativeButton("لغو", (dialog, which) -> {
                    if (proxyDiscovery != null) {
                        proxyDiscovery.close();
                        proxyDiscovery = null;
                    }
                })
                .create();
        progress.setOnCancelListener(dialog -> {
            if (proxyDiscovery != null) {
                proxyDiscovery.close();
                proxyDiscovery = null;
            }
        });
        progress.show();

        ProxyDiscovery activeDiscovery = proxyDiscovery;
        activeDiscovery.start((working, error) -> {
            if (isFinishing() || isDestroyed() || activeDiscovery != proxyDiscovery) return;
            progress.dismiss();
            proxyDiscovery = null;
            activeDiscovery.close();

            if (working == null || working.isEmpty()) {
                showToast(TextUtils.isEmpty(error)
                        ? "در این نوبت پراکسی قابل استفاده‌ای پیدا نشد."
                        : error);
                return;
            }

            String[] labels = new String[working.size()];
            for (int i = 0; i < working.size(); i++) {
                labels[i] = working.get(i).displayName();
            }
            new AlertDialog.Builder(this)
                    .setTitle("پراکسی‌های تأییدشده (" + working.size() + ")")
                    .setItems(labels, (dialog, which) -> {
                        ProxyDiscovery.ProxyEntry selected = working.get(which);
                        preferences.edit()
                                .putBoolean("proxy_enabled", true)
                                .putString("proxy_endpoint", selected.endpoint())
                                .putString("proxy_selected_country", selected.country)
                                .putString("proxy_selected_country_code", selected.countryCode)
                                .apply();
                        applyProxySettings(true, null);
                        showToast("پراکسی " + (TextUtils.isEmpty(selected.country)
                                ? "انتخاب‌شده" : selected.country) + " انتخاب شد.");
                    })
                    .setNegativeButton("بستن", null)
                    .show();
        });
    }

    private boolean isValidProxyEndpoint(String value) {
        try {
            Uri uri = Uri.parse(value);
            String scheme = uri.getScheme();
            int port = uri.getPort();
            return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    && !TextUtils.isEmpty(uri.getHost())
                    && TextUtils.isEmpty(uri.getUserInfo())
                    && (port == -1 || (port >= 1 && port <= 65535));
        } catch (RuntimeException error) {
            return false;
        }
    }

    private void applyProxySettings(boolean reload, Runnable afterApplied) {
        boolean enabled = preferences.getBoolean("proxy_enabled", false);
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            if (enabled && !isFinishing() && !isDestroyed()) {
                showToast("نسخه WebView دستگاه از تنظیم پروکسی پشتیبانی نمی‌کند.");
            }
            if (afterApplied != null && !isFinishing() && !isDestroyed()) afterApplied.run();
            return;
        }

        try {
            ProxyController controller = ProxyController.getInstance();
            if (enabled) {
                String endpoint = preferences.getString("proxy_endpoint", "");
                if (!isValidProxyEndpoint(endpoint)) {
                    showToast("تنظیمات پروکسی معتبر نیست.");
                    if (afterApplied != null) afterApplied.run();
                    return;
                }
                ProxyConfig.Builder builder = new ProxyConfig.Builder().addProxyRule(endpoint);
                String bypass = preferences.getString("proxy_bypass", "");
                for (String rule : bypass.split("[,\\s]+")) {
                    String normalized = rule.trim();
                    if (!normalized.isEmpty()) builder.addBypassRule(normalized);
                }
                controller.setProxyOverride(builder.build(), ContextCompat.getMainExecutor(this), () -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (reload && webView != null) webView.reload();
                    if (afterApplied != null) afterApplied.run();
                    if (reload) showToast("پروکسی فعال شد.");
                });
            } else {
                controller.clearProxyOverride(ContextCompat.getMainExecutor(this), () -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (reload && webView != null) webView.reload();
                    if (afterApplied != null) afterApplied.run();
                    if (reload) showToast("پروکسی اختصاصی غیرفعال شد.");
                });
            }
        } catch (RuntimeException error) {
            if (!isFinishing() && !isDestroyed()) {
                showToast("اعمال تنظیم پروکسی ناموفق بود.");
                if (afterApplied != null) afterApplied.run();
            }
        }
    }

    private void showTranslationLanguageDialog() {
        EditText language = new EditText(this);
        language.setSingleLine(true);
        language.setInputType(InputType.TYPE_CLASS_TEXT);
        language.setHint("کد زبان مانند fa، en، de");
        language.setText(preferences.getString("translation_target", "fa"));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("زبان مقصد ترجمه")
                .setMessage("کد زبان مقصد را وارد کن. زبان مبدأ هر صفحه خودکار تشخیص داده می‌شود.")
                .setView(language)
                .setNegativeButton("انصراف", null)
                .setPositiveButton("ذخیره", null)
                .create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String code = language.getText().toString().trim().toLowerCase(Locale.ROOT);
            if (!PageTranslationBridge.isSupportedLanguage(code)) {
                language.setError("کد زبان پشتیبانی نمی‌شود؛ نمونه: fa، en، de");
                return;
            }
            if (pageTranslated && webView != null) {
                webView.evaluateJavascript(
                        "if(window.__nativeUndoTranslation){window.__nativeUndoTranslation();}",
                        null
                );
            }
            preferences.edit().putString("translation_target", code).apply();
            if (translationBridge != null) translationBridge.setTargetLanguage(code);
            pageTranslated = false;
            translateButton.setText("ترجمه");
            dialog.dismiss();
            showToast("زبان مقصد ذخیره شد.");
        }));
        dialog.show();
    }

    private void launchFileChooser(WebChromeClient.FileChooserParams params) throws IOException {
        String[] acceptedTypes = normalizeAcceptTypes(params.getAcceptTypes());
        boolean acceptsImage = acceptsMime(acceptedTypes, "image/");
        boolean acceptsAudio = acceptsMime(acceptedTypes, "audio/");

        Intent documentPicker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        documentPicker.addCategory(Intent.CATEGORY_OPENABLE);
        documentPicker.setType(acceptedTypes.length == 1 ? acceptedTypes[0] : "*/*");
        if (acceptedTypes.length > 1) {
            documentPicker.putExtra(Intent.EXTRA_MIME_TYPES, acceptedTypes);
        }
        if (params.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
            documentPicker.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        }

        Intent chooser = Intent.createChooser(documentPicker, "انتخاب فایل");
        ArrayList<Intent> extraIntents = new ArrayList<>();

        if (acceptsImage) {
            Intent cameraIntent = createCameraIntent();
            if (cameraIntent != null) extraIntents.add(cameraIntent);
        }

        if (acceptsAudio) {
            Intent recorderIntent = new Intent("android.provider.MediaStore.RECORD_SOUND");
            if (recorderIntent.resolveActivity(getPackageManager()) != null) {
                extraIntents.add(recorderIntent);
            }
        }

        if (!extraIntents.isEmpty()) {
            chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, extraIntents.toArray(new Intent[0]));
        }

        startActivityForResult(chooser, REQUEST_FILE_CHOOSER);
    }

    private Intent createCameraIntent() throws IOException {
        Intent capture = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        if (capture.resolveActivity(getPackageManager()) == null) return null;

        File captureDir = new File(getCacheDir(), "captures");
        if (!captureDir.exists() && !captureDir.mkdirs()) {
            throw new IOException("Cannot create capture directory");
        }
        cameraOutputFile = File.createTempFile("site_photo_", ".jpg", captureDir);
        cameraOutputUri = FileProvider.getUriForFile(
                this,
                getPackageName() + ".fileprovider",
                cameraOutputFile
        );

        capture.putExtra(MediaStore.EXTRA_OUTPUT, cameraOutputUri);
        capture.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        return capture;
    }

    private String[] normalizeAcceptTypes(String[] rawTypes) {
        Set<String> types = new LinkedHashSet<>();
        if (rawTypes != null) {
            for (String raw : rawTypes) {
                if (raw == null) continue;
                for (String part : raw.split(",")) {
                    String value = part.trim().toLowerCase(Locale.ROOT);
                    if (value.matches("[a-z0-9.+*-]+/[a-z0-9.+*-]+")) {
                        types.add(value);
                    }
                }
            }
        }
        if (types.isEmpty()) types.add("*/*");
        return types.toArray(new String[0]);
    }

    private boolean acceptsMime(String[] acceptedTypes, String prefix) {
        for (String type : acceptedTypes) {
            if ("*/*".equals(type) || type.startsWith(prefix)) return true;
        }
        return false;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_FILE_CHOOSER) return;

        Uri[] results = null;
        if (resultCode == RESULT_OK) {
            if (cameraOutputUri != null && isUsableUri(cameraOutputUri)) {
                results = new Uri[]{cameraOutputUri};
            } else if (data != null && data.getClipData() != null) {
                ClipData clipData = data.getClipData();
                results = new Uri[clipData.getItemCount()];
                for (int i = 0; i < clipData.getItemCount(); i++) {
                    results[i] = clipData.getItemAt(i).getUri();
                }
            } else if (data != null && data.getData() != null) {
                results = new Uri[]{data.getData()};
            }
        }

        if (filePathCallback != null) {
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
        }

        boolean selectedCameraFile = results != null && results.length > 0
                && cameraOutputUri != null && cameraOutputUri.equals(results[0]);
        if (!selectedCameraFile && cameraOutputFile != null) {
            // An unused camera capture should not remain in the app cache.
            //noinspection ResultOfMethodCallIgnored
            cameraOutputFile.delete();
        }
        cameraOutputUri = null;
        cameraOutputFile = null;
    }

    private boolean isUsableUri(Uri uri) {
        try (android.os.ParcelFileDescriptor descriptor = getContentResolver().openFileDescriptor(uri, "r")) {
            return descriptor != null && descriptor.getStatSize() > 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void handleWebPermissionRequest(PermissionRequest request) {
        if (request == null) return;
        if (pendingWebPermissionRequest != null) {
            request.deny();
            return;
        }
        if (!isSecureOrigin(request.getOrigin())) {
            request.deny();
            return;
        }

        ArrayList<String> allowedResources = new ArrayList<>();
        for (String resource : request.getResources()) {
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)
                    || PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(resource)) {
                allowedResources.add(resource);
            }
        }
        if (allowedResources.isEmpty()) {
            request.deny();
            return;
        }

        pendingWebPermissionRequest = request;
        pendingWebResources = allowedResources.toArray(new String[0]);

        StringBuilder requested = new StringBuilder();
        if (allowedResources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) {
            requested.append("دوربین");
        }
        if (allowedResources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) {
            if (requested.length() > 0) requested.append(" و ");
            requested.append("میکروفون");
        }
        String origin = request.getOrigin().toString();

        pendingPermissionDialog = new AlertDialog.Builder(this)
                .setTitle("درخواست دسترسی صفحه")
                .setMessage(origin + "\n\nبرای استفاده از " + requested + " اجازه می‌دهی؟")
                .setNegativeButton("رد کردن", (dialog, which) -> denyPendingWebPermission(request))
                .setPositiveButton("اجازه", (dialog, which) -> requestWebAndroidPermissions(request))
                .setOnCancelListener(dialog -> denyPendingWebPermission(request))
                .create();
        pendingPermissionDialog.show();
    }

    private void requestWebAndroidPermissions(PermissionRequest request) {
        if (pendingWebPermissionRequest != request) return;
        pendingPermissionDialog = null;

        ArrayList<String> androidPermissions = new ArrayList<>();
        for (String resource : pendingWebResources) {
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)
                    && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                androidPermissions.add(Manifest.permission.RECORD_AUDIO);
            }
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(resource)
                    && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                    != PackageManager.PERMISSION_GRANTED) {
                androidPermissions.add(Manifest.permission.CAMERA);
            }
        }

        if (androidPermissions.isEmpty()) {
            grantPendingWebResources(request);
        } else {
            String[] permissions = androidPermissions.stream().distinct().toArray(String[]::new);
            requestPermissions(permissions, REQUEST_WEB_PERMISSIONS);
        }
    }

    private void grantPendingWebResources(PermissionRequest request) {
        if (pendingWebPermissionRequest != request) return;
        ArrayList<String> grantedResources = new ArrayList<>();
        for (String resource : pendingWebResources) {
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)
                    && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED) {
                grantedResources.add(resource);
            }
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(resource)
                    && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED) {
                grantedResources.add(resource);
            }
        }
        pendingWebPermissionRequest = null;
        pendingWebResources = new String[0];
        if (grantedResources.isEmpty()) {
            request.deny();
        } else {
            request.grant(grantedResources.toArray(new String[0]));
        }
    }

    private void denyPendingWebPermission(PermissionRequest request) {
        if (pendingWebPermissionRequest != request) return;
        pendingWebPermissionRequest = null;
        pendingWebResources = new String[0];
        pendingPermissionDialog = null;
        request.deny();
    }

    private boolean isSecureOrigin(Uri origin) {
        return origin != null
                && "https".equalsIgnoreCase(origin.getScheme())
                && !TextUtils.isEmpty(origin.getHost());
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_WEB_PERMISSIONS || pendingWebPermissionRequest == null) return;

        PermissionRequest request = pendingWebPermissionRequest;
        grantPendingWebResources(request);
    }

    private void enqueueDownload(String url, String userAgent, String contentDisposition, String mimeType) {
        Uri uri = Uri.parse(url);
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            showToast("این نوع لینک دانلود مستقیم پشتیبانی نمی‌شود.");
            return;
        }

        try {
            String fileName = android.webkit.URLUtil.guessFileName(url, contentDisposition, mimeType);
            fileName = sanitizeFileName(fileName);
            DownloadManager.Request request = new DownloadManager.Request(uri);
            request.setTitle(fileName);
            request.setDescription("در حال دریافت فایل");
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setAllowedOverMetered(true);
            request.setAllowedOverRoaming(false);
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName);
            if (!TextUtils.isEmpty(mimeType)) request.setMimeType(mimeType);
            if (!TextUtils.isEmpty(userAgent)) request.addRequestHeader("User-Agent", userAgent);

            String cookie = CookieManager.getInstance().getCookie(url);
            if (!TextUtils.isEmpty(cookie)) request.addRequestHeader("Cookie", cookie);
            String referer = webView.getUrl();
            if (!TextUtils.isEmpty(referer)) request.addRequestHeader("Referer", referer);

            DownloadManager manager = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            if (manager == null) throw new IllegalStateException("Download service unavailable");
            manager.enqueue(request);
            showToast("دانلود به پوشهٔ Downloads اضافه شد.");
        } catch (Exception error) {
            showToast("شروع دانلود ممکن نشد.");
        }
    }

    private String sanitizeFileName(String name) {
        String safe = name == null ? "download" : name;
        safe = safe.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        if (safe.isEmpty() || ".".equals(safe) || "..".equals(safe)) safe = "download";
        if (safe.length() > 120) safe = safe.substring(0, 120);
        return safe;
    }

    private void showToast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) webView.onResume();
    }

    @Override
    protected void onPause() {
        if (webView != null) webView.onPause();
        super.onPause();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        if (webView != null) webView.saveState(outState);
        super.onSaveInstanceState(outState);
    }

    @Override
    protected void onDestroy() {
        if (filePathCallback != null) {
            filePathCallback.onReceiveValue(null);
            filePathCallback = null;
        }
        if (pendingWebPermissionRequest != null) {
            pendingWebPermissionRequest.deny();
            pendingWebPermissionRequest = null;
        }
        if (pendingPermissionDialog != null) {
            pendingPermissionDialog.dismiss();
            pendingPermissionDialog = null;
        }
        if (proxyDiscovery != null) {
            proxyDiscovery.close();
            proxyDiscovery = null;
        }
        if (translationBridge != null) {
            translationBridge.close();
            translationBridge = null;
        }
        if (webView != null) {
            webView.stopLoading();
            webView.setWebChromeClient(null);
            webView.setWebViewClient(null);
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
