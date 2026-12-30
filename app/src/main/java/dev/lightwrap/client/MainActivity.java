package dev.lightwrap.client;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Message;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.core.view.WindowCompat;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;
import androidx.webkit.WebSettingsCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import androidx.webkit.WebViewOutcomeReceiver;
import androidx.webkit.WebViewStartUpConfig;
import androidx.webkit.WebViewStartUpResult;
import androidx.webkit.WebViewStartupException;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A minimal native host for the device's Android System WebView.
 *
 * The Activity intentionally has no native toolbar, translation UI or proxy UI.
 * Website rendering and web platform features come from the installed WebView
 * provider, while this class provides Android integration for navigation,
 * files, media permissions, downloads and renderer recovery.
 */
public final class MainActivity extends Activity {
    private static final int REQUEST_FILE_CHOOSER = 4101;
    private static final int REQUEST_WEB_PERMISSIONS = 4102;
    private static final int REQUEST_DOWNLOAD_PERMISSION = 4103;
    private static final int REQUEST_GEOLOCATION_PERMISSION = 4104;

    private FrameLayout root;
    private SwipeRefreshLayout swipeRefreshLayout;
    private ProgressBar progressBar;
    private WebView webView;
    private final List<WebView> transientPopupViews = new ArrayList<>();

    private ValueCallback<Uri[]> filePathCallback;
    private Uri cameraOutputUri;
    private File cameraOutputFile;

    private PermissionRequest pendingWebPermissionRequest;
    private AlertDialog pendingPermissionDialog;
    private String[] pendingWebResources = new String[0];

    private GeolocationPermissions.Callback pendingGeolocationCallback;
    private String pendingGeolocationOrigin;
    private AlertDialog pendingGeolocationDialog;

    private final ArrayList<DownloadSpec> pendingDownloads = new ArrayList<>();
    private boolean downloadPermissionRequestPending;

    private View fullscreenCustomView;
    private WebChromeClient.CustomViewCallback fullscreenCustomViewCallback;
    private int previousSystemUiVisibility;
    private boolean windowWasKeepingScreenOn;
    private int previousRequestedOrientation;
    private boolean fullscreenChangedOrientation;
    private PlatformBackHandler platformBackHandler;
    private boolean activityDestroyed;

    private ExecutorService webViewStartupExecutor;
    private boolean webViewStartupComplete;
    private long lastUserInteractionAtMs;

    private String startUrl;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Remove preferences written by the retired proxy and translation UI
        // when an existing installation upgrades to this menu-free build.
        deleteSharedPreferences("web2apk_settings");
        startUrl = decodeStartUrl();
        Window window = getWindow();
        WindowCompat.setDecorFitsSystemWindows(window, true);
        window.setStatusBarColor(Color.BLACK);
        window.setNavigationBarColor(Color.BLACK);
        window.getDecorView().setSystemUiVisibility(0);

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        swipeRefreshLayout = new SwipeRefreshLayout(this);
        swipeRefreshLayout.setColorSchemeColors(Color.rgb(128, 203, 196));
        swipeRefreshLayout.setOnChildScrollUpCallback((parent, child) ->
                webView != null && webView.canScrollVertically(-1)
        );
        swipeRefreshLayout.setOnRefreshListener(() -> {
            if (webView != null) {
                webView.reload();
            } else {
                swipeRefreshLayout.setRefreshing(false);
            }
        });
        root.addView(swipeRefreshLayout, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        progressBar.setProgressTintList(android.content.res.ColorStateList.valueOf(
                Color.rgb(128, 203, 196)));
        progressBar.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(
                Color.rgb(128, 203, 196)));
        root.addView(progressBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(2),
                Gravity.TOP
        ));

        setContentView(root);
        startWebViewStartup(savedInstanceState);
    }

    /**
     * Starts WebView's provider initialization before constructing the first
     * WebView. No android.webkit/androidx.webkit API (including feature checks)
     * is called until the startup callback is delivered.
     */
    private void startWebViewStartup(Bundle savedInstanceState) {
        webViewStartupExecutor = Executors.newSingleThreadExecutor();
        try {
            WebViewStartUpConfig config = new WebViewStartUpConfig.Builder(
                    webViewStartupExecutor
            ).build();

            WebViewCompat.startUpWebView(
                    getApplicationContext(),
                    config,
                    new WebViewOutcomeReceiver<WebViewStartUpResult, WebViewStartupException>() {
                        @Override
                        public void onResult(WebViewStartUpResult result) {
                            webViewStartupComplete = true;
                            shutdownWebViewStartupExecutor();
                            if (isFinishing() || isDestroyed() || webView != null) return;
                            initializeWebView(savedInstanceState, null);
                        }

                        @Override
                        public void onError(WebViewStartupException error) {
                            shutdownWebViewStartupExecutor();
                            if (isFinishing() || isDestroyed()) return;
                            showStartupFailure();
                        }
                    }
            );
        } catch (RuntimeException error) {
            shutdownWebViewStartupExecutor();
            showStartupFailure();
        }
    }

    private void shutdownWebViewStartupExecutor() {
        ExecutorService executor = webViewStartupExecutor;
        webViewStartupExecutor = null;
        if (executor != null) executor.shutdown();
    }

    private void showStartupFailure() {
        progressBar.setVisibility(View.GONE);
        TextView errorView = new TextView(this);
        errorView.setText(
                "موتور وب دستگاه راه‌اندازی نشد.\n"
                        + "Android System WebView یا ارائه‌دهندهٔ WebView دستگاه را به‌روزرسانی کن."
        );
        errorView.setTextColor(Color.WHITE);
        errorView.setTextSize(15);
        errorView.setGravity(Gravity.CENTER);
        errorView.setPadding(dp(28), dp(24), dp(28), dp(24));
        root.addView(errorView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));
    }

    private void initializeWebView(Bundle savedInstanceState, String recoveryUrl) {
        if (webView != null || isFinishing() || isDestroyed()) return;

        try {
            WebView created = new WebView(this);
            created.setBackgroundColor(Color.BLACK);
            webView = created;
            swipeRefreshLayout.addView(created, 0, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
            ));

            configureWebView(created);

            if (!TextUtils.isEmpty(recoveryUrl)) {
                created.loadUrl(recoveryUrl);
            } else if (savedInstanceState != null && created.restoreState(savedInstanceState) != null) {
                // The previous WebView navigation stack and state were restored.
            } else {
                created.loadUrl(startUrl);
            }
        } catch (RuntimeException error) {
            if (webView != null) {
                detachAndDestroyWebView(webView);
                webView = null;
            }
            showStartupFailure();
        }
    }

    private void configureWebView(WebView target) {
        WebSettings settings = target.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setLoadsImagesAutomatically(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        settings.setSupportMultipleWindows(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setGeolocationEnabled(true);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        // Keep pinch zoom available for accessibility while hiding legacy zoom buttons.
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);
        settings.setSupportZoom(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);

        // Safe Browsing is available from Android 8.0, the project's minimum API.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            settings.setSafeBrowsingEnabled(true);
        }

        // Preserve the website's own color-scheme first; darken only as a fallback.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, true);
        }

        // The wrapper never displays favicons, so avoid their extra requests/cache use.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOWNLOAD_FAVICONS_ENABLED)) {
            WebSettingsCompat.setDownloadFaviconsEnabled(settings, false);
        }

        // Keep eligible pages alive for fast history navigation on providers that support it.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.BACK_FORWARD_CACHE)) {
            WebSettingsCompat.setBackForwardCacheEnabled(settings, true);
        }

        CookieManager cookieManager = CookieManager.getInstance();
        cookieManager.setAcceptCookie(true);
        // Some embedded SSO providers require third-party cookies. Different APK
        // package IDs still have separate UIDs and isolated WebView data directories.
        cookieManager.setAcceptThirdPartyCookies(target, true);

        // Enable remote inspection only in debug variants, never in release APKs.
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG);

        // Web Share is not exposed by stock Android WebView. Provide a small,
        // origin-restricted native implementation only for the configured site.
        // If the installed provider lacks the required Jetpack WebKit features,
        // the site continues normally and navigator.share remains unavailable.
        WebShareBridge.install(this, target, startUrl);

        target.setWebViewClient(new WebViewClient() {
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
                updateBackCallbackRegistration();
                super.onPageStarted(view, url, favicon);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                progressBar.setProgress(100);
                progressBar.setVisibility(View.GONE);
                if (swipeRefreshLayout != null) swipeRefreshLayout.setRefreshing(false);
                updateBackCallbackRegistration();
                super.onPageFinished(view, url);
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                updateBackCallbackRegistration();
                super.doUpdateVisitedHistory(view, url, isReload);
            }

            @Override
            public void onReceivedError(
                    WebView view,
                    WebResourceRequest request,
                    WebResourceError error
            ) {
                if (request.isForMainFrame()) {
                    progressBar.setVisibility(View.GONE);
                    if (swipeRefreshLayout != null) swipeRefreshLayout.setRefreshing(false);
                }
                super.onReceivedError(view, request, error);
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                String restoreUrl = view.getUrl();
                hideFullscreenCustomView(false);
                clearPendingFileChooser();
                clearPendingWebPermission(true);
                finishPendingGeolocation(false);

                if (webView == view) webView = null;
                updateBackCallbackRegistration();
                detachAndDestroyWebView(view);
                progressBar.setVisibility(View.VISIBLE);
                progressBar.setProgress(0);

                // WebView startup has already completed in this process, so a replacement
                // instance can now be created directly on the main thread.
                initializeWebView(null, TextUtils.isEmpty(restoreUrl) ? startUrl : restoreUrl);
                showToast("موتور صفحه دوباره راه‌اندازی شد.");
                return true;
            }
        });

        target.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                progressBar.setProgress(newProgress);
                progressBar.setVisibility(newProgress >= 100 ? View.GONE : View.VISIBLE);
            }

            @Override
            public boolean onShowFileChooser(
                    WebView view,
                    ValueCallback<Uri[]> callback,
                    FileChooserParams params
            ) {
                clearPendingFileChooser();
                filePathCallback = callback;
                cameraOutputUri = null;
                cameraOutputFile = null;
                try {
                    launchFileChooser(params);
                    return true;
                } catch (Exception error) {
                    clearPendingFileChooser();
                    showToast("باز کردن انتخاب‌گر فایل ممکن نشد.");
                    return true;
                }
            }

            @Override
            public boolean onCreateWindow(
                    WebView view,
                    boolean isDialog,
                    boolean isUserGesture,
                    Message resultMsg
            ) {
                // Match browser popup blocking: an explicit user gesture is required.
                return isUserGesture && routePopupIntoMainWebView(resultMsg);
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> handleWebPermissionRequest(request));
            }

            @Override
            public void onPermissionRequestCanceled(PermissionRequest request) {
                runOnUiThread(() -> {
                    if (pendingWebPermissionRequest == request) {
                        clearPendingWebPermission(false);
                    }
                });
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(
                    String origin,
                    GeolocationPermissions.Callback callback
            ) {
                showGeolocationPermissionPrompt(origin, callback);
            }

            @Override
            public void onGeolocationPermissionsHidePrompt() {
                finishPendingGeolocation(false);
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                showFullscreenCustomView(
                        view,
                        ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
                        callback
                );
            }

            @Override
            public void onShowCustomView(
                    View view,
                    int requestedOrientation,
                    CustomViewCallback callback
            ) {
                showFullscreenCustomView(view, requestedOrientation, callback);
            }

            @Override
            public void onHideCustomView() {
                hideFullscreenCustomView(false);
            }
        });

        target.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) ->
                enqueueDownload(url, userAgent, contentDisposition, mimeType)
        );
        target.setFocusable(true);
        target.setFocusableInTouchMode(true);
    }

    private void showFullscreenCustomView(
            View view,
            int requestedOrientation,
            WebChromeClient.CustomViewCallback callback
    ) {
        if (view == null || callback == null) return;
        if (fullscreenCustomView != null) {
            callback.onCustomViewHidden();
            return;
        }

        if (view.getParent() instanceof ViewGroup) {
            ((ViewGroup) view.getParent()).removeView(view);
        }

        fullscreenCustomView = view;
        fullscreenCustomViewCallback = callback;
        fullscreenChangedOrientation = requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                && requestedOrientation != getRequestedOrientation();
        if (fullscreenChangedOrientation) {
            previousRequestedOrientation = getRequestedOrientation();
            setRequestedOrientation(requestedOrientation);
        }
        Window window = getWindow();
        View decor = window.getDecorView();
        previousSystemUiVisibility = decor.getSystemUiVisibility();
        windowWasKeepingScreenOn = (window.getAttributes().flags
                & WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0;

        swipeRefreshLayout.setVisibility(View.GONE);
        progressBar.setVisibility(View.GONE);
        root.addView(view, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
        ));
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        );
        updateBackCallbackRegistration();
    }

    /**
     * @param notifyWebView true only when Android UI (for example Back) dismisses
     *                      the custom view; WebView's onHideCustomView callback
     *                      already represents the page-initiated dismissal.
     */
    private void hideFullscreenCustomView(boolean notifyWebView) {
        View customView = fullscreenCustomView;
        if (customView == null) return;

        fullscreenCustomView = null;
        if (customView.getParent() instanceof ViewGroup) {
            ((ViewGroup) customView.getParent()).removeView(customView);
        }
        if (swipeRefreshLayout != null) swipeRefreshLayout.setVisibility(View.VISIBLE);
        if (fullscreenChangedOrientation) {
            fullscreenChangedOrientation = false;
            setRequestedOrientation(previousRequestedOrientation);
        }

        Window window = getWindow();
        if (window != null) {
            window.getDecorView().setSystemUiVisibility(previousSystemUiVisibility);
            if (!windowWasKeepingScreenOn) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
        }

        WebChromeClient.CustomViewCallback callback = fullscreenCustomViewCallback;
        fullscreenCustomViewCallback = null;
        updateBackCallbackRegistration();
        if (notifyWebView && callback != null) callback.onCustomViewHidden();
    }

    /**
     * Ordinary HTTP(S) navigation remains inside the WebView. Device-specific
     * schemes (tel:, mailto:, geo:, intent:, etc.) are handed to Android apps.
     */
    private boolean routeNavigation(Uri uri) {
        if (uri == null) return true;
        String scheme = uri.getScheme();
        if (scheme == null) return true;

        if ("http".equalsIgnoreCase(scheme)
                || "https".equalsIgnoreCase(scheme)
                || "about".equalsIgnoreCase(scheme)
                || "data".equalsIgnoreCase(scheme)
                || "blob".equalsIgnoreCase(scheme)
                || "javascript".equalsIgnoreCase(scheme)) {
            return false;
        }

        try {
            if ("intent".equalsIgnoreCase(scheme)) {
                Intent intent = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME);
                // Never allow an embedded URI to force an explicit component or selector.
                intent.setComponent(null);
                intent.setSelector(null);
                intent.addCategory(Intent.CATEGORY_BROWSABLE);
                String fallbackUrl = intent.getStringExtra("browser_fallback_url");
                try {
                    startActivity(intent);
                } catch (ActivityNotFoundException missingHandler) {
                    if (isHttpsUrl(fallbackUrl) && webView != null) {
                        webView.loadUrl(fallbackUrl);
                    } else {
                        showToast("برای باز کردن این لینک برنامه‌ای پیدا نشد.");
                    }
                }
                return true;
            }

            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException | URISyntaxException error) {
            showToast("برای این نوع لینک برنامه‌ای پیدا نشد.");
        }
        return true;
    }

    private boolean isHttpsUrl(String value) {
        if (TextUtils.isEmpty(value)) return false;
        Uri candidate = Uri.parse(value);
        return "https".equalsIgnoreCase(candidate.getScheme())
                && !TextUtils.isEmpty(candidate.getHost());
    }

    /**
     * Handles target="_blank" by letting a lightweight hidden WebView resolve
     * the popup URL and then forwarding it to the primary WebView.
     */
    private boolean routePopupIntoMainWebView(Message resultMsg) {
        if (resultMsg == null || !(resultMsg.obj instanceof WebView.WebViewTransport)) {
            return false;
        }

        WebView popup;
        try {
            popup = new WebView(this);
        } catch (RuntimeException error) {
            return false;
        }
        popup.setVisibility(View.INVISIBLE);
        popup.getSettings().setJavaScriptEnabled(true);
        popup.getSettings().setDomStorageEnabled(true);
        popup.getSettings().setJavaScriptCanOpenWindowsAutomatically(true);
        popup.getSettings().setMediaPlaybackRequiresUserGesture(false);
        popup.getSettings().setAllowFileAccess(false);
        popup.getSettings().setAllowContentAccess(true);
        popup.getSettings().setAllowFileAccessFromFileURLs(false);
        popup.getSettings().setAllowUniversalAccessFromFileURLs(false);
        popup.getSettings().setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        popup.getSettings().setSupportMultipleWindows(false);
        popup.getSettings().setSupportZoom(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            popup.getSettings().setSafeBrowsingEnabled(true);
        }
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
                    if (webView != null) webView.loadUrl(url);
                } else {
                    routeNavigation(destination);
                }
                destroyPopup(popup);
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

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                destroyPopup(popup);
                return true;
            }
        };
        popup.setWebViewClient(popupClient);
        transientPopupViews.add(popup);

        WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
        transport.setWebView(popup);
        resultMsg.sendToTarget();
        return true;
    }

    private void destroyPopup(WebView popup) {
        if (popup == null || !transientPopupViews.remove(popup)) return;
        detachAndDestroyWebView(popup);
    }

    private String decodeStartUrl() {
        try {
            byte[] decoded = android.util.Base64.decode(
                    BuildConfig.START_URL_B64,
                    android.util.Base64.DEFAULT
            );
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

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void launchFileChooser(WebChromeClient.FileChooserParams params) throws IOException {
        String[] acceptedTypes = normalizeAcceptTypes(params.getAcceptTypes());
        boolean acceptsImage = acceptsMime(acceptedTypes, "image/");
        boolean acceptsAudio = acceptsMime(acceptedTypes, "audio/");

        Intent documentPicker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        documentPicker.addCategory(Intent.CATEGORY_OPENABLE);
        documentPicker.setType(acceptedTypes.length == 1 ? acceptedTypes[0] : "*/*");
        documentPicker.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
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
            throw new IOException("Cannot create camera capture directory");
        }
        cameraOutputFile = File.createTempFile("site_photo_", ".jpg", captureDir);
        cameraOutputUri = FileProvider.getUriForFile(
                this,
                getPackageName() + ".fileprovider",
                cameraOutputFile
        );
        capture.putExtra(MediaStore.EXTRA_OUTPUT, cameraOutputUri);
        capture.setClipData(ClipData.newRawUri("camera-output", cameraOutputUri));
        capture.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        return capture;
    }

    private String[] normalizeAcceptTypes(String[] rawTypes) {
        Set<String> types = new LinkedHashSet<>();
        if (rawTypes != null) {
            for (String raw : rawTypes) {
                if (raw == null) continue;
                for (String part : raw.split(",")) {
                    String value = part.trim().toLowerCase(Locale.ROOT);
                    if (value.matches("[a-z0-9.+*-]+/[a-z0-9.+*-]+")) types.add(value);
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
                ArrayList<Uri> selected = new ArrayList<>(clipData.getItemCount());
                for (int i = 0; i < clipData.getItemCount(); i++) {
                    Uri item = clipData.getItemAt(i).getUri();
                    if (item != null) selected.add(item);
                }
                if (!selected.isEmpty()) results = selected.toArray(new Uri[0]);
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
            //noinspection ResultOfMethodCallIgnored
            cameraOutputFile.delete();
        }
        cameraOutputUri = null;
        cameraOutputFile = null;
    }

    private void clearPendingFileChooser() {
        if (filePathCallback != null) {
            ValueCallback<Uri[]> callback = filePathCallback;
            filePathCallback = null;
            try {
                callback.onReceiveValue(null);
            } catch (RuntimeException ignored) {
                // The WebView may already have been destroyed with its renderer.
            }
        }
        if (cameraOutputFile != null) {
            //noinspection ResultOfMethodCallIgnored
            cameraOutputFile.delete();
        }
        cameraOutputUri = null;
        cameraOutputFile = null;
    }

    private boolean isUsableUri(Uri uri) {
        try (android.os.ParcelFileDescriptor descriptor =
                     getContentResolver().openFileDescriptor(uri, "r")) {
            return descriptor != null && descriptor.getStatSize() > 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void handleWebPermissionRequest(PermissionRequest request) {
        if (request == null) return;
        if (isFinishing() || isDestroyed()) {
            request.deny();
            return;
        }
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
            // Explicitly allow only resources implemented by this host. Never
            // pass request.getResources() wholesale: future WebView resources
            // must remain denied until deliberately reviewed and integrated.
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)
                    || PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(resource)
                    || PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID.equals(resource)) {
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
        if (allowedResources.contains(PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID)) {
            if (requested.length() > 0) requested.append(" و ");
            requested.append("شناسهٔ رسانهٔ محافظت‌شده (DRM/EME)");
        }
        String origin = request.getOrigin().toString();
        String explanation = "برای استفاده از " + requested + " اجازه می‌دهی؟";
        if (allowedResources.contains(PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID)) {
            explanation += "\n\nاین اجازه فقط دسترسی مبدأ به قابلیت شناسهٔ رسانهٔ محافظت‌شده را فعال می‌کند؛ پخش DRM به پشتیبانی دستگاه، CDM، کدک و سرور لایسنس هم وابسته است.";
        }
        pendingPermissionDialog = new AlertDialog.Builder(this)
                .setTitle("درخواست دسترسی صفحه")
                .setMessage(origin + "\n\n" + explanation)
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
            requestPermissions(androidPermissions.stream().distinct().toArray(String[]::new),
                    REQUEST_WEB_PERMISSIONS);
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
            // This resource requires the origin-specific WebView consent above,
            // but no Android runtime permission of its own. The EME/CDM and
            // license path must still be supported by the provider and device.
            if (PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID.equals(resource)) {
                grantedResources.add(resource);
            }
        }
        pendingWebPermissionRequest = null;
        pendingWebResources = new String[0];
        if (grantedResources.isEmpty()) request.deny();
        else request.grant(grantedResources.toArray(new String[0]));
    }

    private void showGeolocationPermissionPrompt(
            String origin,
            GeolocationPermissions.Callback callback
    ) {
        if (callback == null) return;
        if (isFinishing() || isDestroyed() || TextUtils.isEmpty(origin)
                || !isSecureOrigin(Uri.parse(origin))) {
            invokeGeolocationCallback(callback, origin, false);
            return;
        }
        if (pendingGeolocationCallback != null) {
            invokeGeolocationCallback(callback, origin, false);
            return;
        }

        pendingGeolocationOrigin = origin;
        pendingGeolocationCallback = callback;
        pendingGeolocationDialog = new AlertDialog.Builder(this)
                .setTitle("درخواست موقعیت مکانی")
                .setMessage(origin + "\n\nاین وب‌سایت درخواست دسترسی به موقعیت مکانی دارد. اجازه می‌دهی؟")
                .setNegativeButton("رد کردن", (dialog, which) -> finishPendingGeolocation(false))
                .setPositiveButton("اجازه", (dialog, which) -> requestAndroidLocationPermission())
                .setOnCancelListener(dialog -> finishPendingGeolocation(false))
                .create();
        pendingGeolocationDialog.show();
    }

    private void requestAndroidLocationPermission() {
        pendingGeolocationDialog = null;
        if (pendingGeolocationCallback == null) return;

        boolean hasCoarse = ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED;
        boolean hasFine = ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED;

        if (hasCoarse || hasFine) {
            finishPendingGeolocation(true);
            return;
        }

        requestPermissions(
                new String[]{
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                        Manifest.permission.ACCESS_FINE_LOCATION
                },
                REQUEST_GEOLOCATION_PERMISSION
        );
    }

    private void finishPendingGeolocation(boolean allow) {
        GeolocationPermissions.Callback callback = pendingGeolocationCallback;
        String origin = pendingGeolocationOrigin;
        pendingGeolocationCallback = null;
        pendingGeolocationOrigin = null;

        if (pendingGeolocationDialog != null) {
            AlertDialog dialog = pendingGeolocationDialog;
            pendingGeolocationDialog = null;
            dialog.setOnCancelListener(null);
            dialog.dismiss();
        }

        if (callback != null) invokeGeolocationCallback(callback, origin, allow);
    }

    private void invokeGeolocationCallback(
            GeolocationPermissions.Callback callback,
            String origin,
            boolean allow
    ) {
        try {
            callback.invoke(origin, allow, false);
        } catch (RuntimeException ignored) {
            // The WebView may have navigated away or its renderer may have exited.
        }
    }

    private void denyPendingWebPermission(PermissionRequest request) {
        if (pendingWebPermissionRequest != request) return;
        pendingWebPermissionRequest = null;
        pendingWebResources = new String[0];
        pendingPermissionDialog = null;
        try {
            request.deny();
        } catch (RuntimeException ignored) {
            // The browser request can be canceled concurrently by the renderer.
        }
    }

    private void clearPendingWebPermission(boolean deny) {
        PermissionRequest request = pendingWebPermissionRequest;
        pendingWebPermissionRequest = null;
        pendingWebResources = new String[0];
        if (pendingPermissionDialog != null) {
            AlertDialog dialog = pendingPermissionDialog;
            pendingPermissionDialog = null;
            dialog.setOnCancelListener(null);
            dialog.dismiss();
        }
        if (deny && request != null) {
            try {
                request.deny();
            } catch (RuntimeException ignored) {
                // The provider may already have canceled the request with its renderer.
            }
        }
    }

    private boolean isSecureOrigin(Uri origin) {
        return origin != null
                && "https".equalsIgnoreCase(origin.getScheme())
                && !TextUtils.isEmpty(origin.getHost());
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode,
            String[] permissions,
            int[] grantResults
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);

        if (requestCode == REQUEST_DOWNLOAD_PERMISSION) {
            downloadPermissionRequestPending = false;
            ArrayList<DownloadSpec> downloads = new ArrayList<>(pendingDownloads);
            pendingDownloads.clear();
            if (grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                for (DownloadSpec download : downloads) enqueueDownloadNow(download);
            } else if (!downloads.isEmpty()) {
                showToast("مجوز ذخیرهٔ دانلود داده نشد.");
            }
            return;
        }

        if (requestCode == REQUEST_GEOLOCATION_PERMISSION) {
            boolean hasCoarse = ContextCompat.checkSelfPermission(
                    this, Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED;
            boolean hasFine = ContextCompat.checkSelfPermission(
                    this, Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED;
            finishPendingGeolocation(hasCoarse || hasFine);
            return;
        }

        if (requestCode == REQUEST_WEB_PERMISSIONS && pendingWebPermissionRequest != null) {
            grantPendingWebResources(pendingWebPermissionRequest);
        }
    }

    private void enqueueDownload(
            String url,
            String userAgent,
            String contentDisposition,
            String mimeType
    ) {
        Uri uri = Uri.parse(url);
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            showToast("این نوع لینک دانلود مستقیم پشتیبانی نمی‌شود.");
            return;
        }

        DownloadSpec download = new DownloadSpec(
                url,
                userAgent,
                contentDisposition,
                mimeType,
                webView == null ? null : webView.getUrl()
        );

        // Public Downloads needs WRITE_EXTERNAL_STORAGE on Android 8/9 only.
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P
                && ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            pendingDownloads.add(download);
            if (!downloadPermissionRequestPending) {
                downloadPermissionRequestPending = true;
                requestPermissions(
                        new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE},
                        REQUEST_DOWNLOAD_PERMISSION
                );
            }
            return;
        }
        enqueueDownloadNow(download);
    }

    private void enqueueDownloadNow(DownloadSpec download) {
        try {
            String fileName = android.webkit.URLUtil.guessFileName(
                    download.url,
                    download.contentDisposition,
                    download.mimeType
            );
            fileName = sanitizeFileName(fileName);
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(download.url));
            request.setTitle(fileName);
            request.setDescription("در حال دریافت فایل");
            request.setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
            );
            request.setAllowedOverMetered(true);
            request.setAllowedOverRoaming(false);
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName);
            if (!TextUtils.isEmpty(download.mimeType)) request.setMimeType(download.mimeType);
            if (!TextUtils.isEmpty(download.userAgent)) {
                request.addRequestHeader("User-Agent", download.userAgent);
            }

            String cookie = CookieManager.getInstance().getCookie(download.url);
            if (!TextUtils.isEmpty(cookie)) request.addRequestHeader("Cookie", cookie);
            if (!TextUtils.isEmpty(download.referer)) {
                request.addRequestHeader("Referer", download.referer);
            }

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

    private void detachAndDestroyWebView(WebView view) {
        if (view == null) return;
        if (view.getParent() instanceof ViewGroup) {
            ((ViewGroup) view.getParent()).removeView(view);
        }
        view.stopLoading();
        view.setDownloadListener(null);
        view.setWebChromeClient(null);
        view.setWebViewClient(null);
        view.destroy();
    }

    private static final class DownloadSpec {
        final String url;
        final String userAgent;
        final String contentDisposition;
        final String mimeType;
        final String referer;

        DownloadSpec(
                String url,
                String userAgent,
                String contentDisposition,
                String mimeType,
                String referer
        ) {
            this.url = url;
            this.userAgent = userAgent;
            this.contentDisposition = contentDisposition;
            this.mimeType = mimeType;
            this.referer = referer;
        }
    }

    /**
     * Register a platform Back callback only while this Activity has an in-app
     * Back action. At the root page the system keeps its normal Back-to-home
     * behavior and predictive transition.
     */
    private void updateBackCallbackRegistration() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return;
        if (activityDestroyed || isFinishing() || isDestroyed()) {
            if (platformBackHandler != null) {
                platformBackHandler.unregister();
                platformBackHandler = null;
            }
            return;
        }
        boolean needsCustomBack = fullscreenCustomView != null
                || (webView != null && webView.canGoBack());

        if (needsCustomBack && platformBackHandler == null) {
            // Isolate API-33-only platform types in a separate class so API 26-32
            // devices never need to resolve android.window classes.
            platformBackHandler = new PlatformBackHandler(this, this::handleBackNavigation);
        } else if (!needsCustomBack && platformBackHandler != null) {
            platformBackHandler.unregister();
            platformBackHandler = null;
        }
    }

    private void handleBackNavigation() {
        if (fullscreenCustomView != null) {
            hideFullscreenCustomView(true);
        } else if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            // Normally the platform callback is unregistered at the root.
            finish();
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        handleBackNavigation();
    }

    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        lastUserInteractionAtMs = android.os.SystemClock.elapsedRealtime();
    }

    /**
     * Consumes one recent Android-dispatched user interaction. This native
     * check prevents page scripts from opening repeated share sheets by calling
     * the injected message object directly instead of navigator.share().
     */
    boolean consumeRecentUserInteraction() {
        long now = android.os.SystemClock.elapsedRealtime();
        long elapsed = now - lastUserInteractionAtMs;
        if (lastUserInteractionAtMs == 0L || elapsed < 0L || elapsed > 5000L) {
            return false;
        }
        lastUserInteractionAtMs = 0L;
        return true;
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
        activityDestroyed = true;
        updateBackCallbackRegistration();
        hideFullscreenCustomView(false);
        clearPendingFileChooser();
        clearPendingWebPermission(true);
        finishPendingGeolocation(false);
        pendingDownloads.clear();
        downloadPermissionRequestPending = false;

        for (WebView popup : new ArrayList<>(transientPopupViews)) {
            destroyPopup(popup);
        }
        transientPopupViews.clear();

        // The startup callback owns final executor shutdown if initialization is
        // still in flight. Shutting it down here could reject provider startup work.
        if (webViewStartupComplete) shutdownWebViewStartupExecutor();

        if (webView != null) {
            WebView old = webView;
            webView = null;
            detachAndDestroyWebView(old);
        }
        super.onDestroy();
    }
}
