package dev.lightwrap.client;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.text.TextUtils;
import android.webkit.WebView;

import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;
import java.util.Locale;
import java.util.Set;

/**
 * A minimal Web Share API adapter for stock Android WebView.
 *
 * The bridge is registered for the exact HTTPS origin configured at build time.
 * It is never installed for arbitrary navigated origins, never accepts iframe
 * messages, and supports text/title/URL only (not file attachments).
 */
final class WebShareBridge {
    private static final String JS_OBJECT_NAME = "LightwrapNativeShare";
    private static final int MAX_MESSAGE_LENGTH = 8192;
    private static final int MAX_TITLE_LENGTH = 256;
    private static final int MAX_TEXT_LENGTH = 4096;
    private static final int MAX_URL_LENGTH = 2048;

    private static final String DOCUMENT_START_SCRIPT =
            "(function(){\n" +
            "  'use strict';\n" +
            "  if (window !== window.top) return;\n" +
            "  var bridge = window.LightwrapNativeShare;\n" +
            "  if (!bridge || typeof navigator.share === 'function') return;\n" +
            "  var pending = new Map();\n" +
            "  var sequence = 0;\n" +
            "  var fallbackGestureUntil = 0;\n" +
            "  ['pointerup', 'touchend', 'click', 'keydown', 'keyup'].forEach(function(type) {\n" +
            "    document.addEventListener(type, function(event) { if (event.isTrusted) fallbackGestureUntil = Date.now() + 1000; }, true);\n" +
            "  });\n" +
            "  bridge.onmessage = function(event) {\n" +
            "    var response;\n" +
            "    try { response = JSON.parse(String(event.data)); } catch (_) { return; }\n" +
            "    var key = String(response.id || '');\n" +
            "    var task = pending.get(key);\n" +
            "    if (!task) return;\n" +
            "    pending.delete(key);\n" +
            "    if (response.ok) task.resolve();\n" +
            "    else task.reject(new DOMException(String(response.error || 'Share failed'), 'AbortError'));\n" +
            "  };\n" +
            "  function validate(data) {\n" +
            "    if (!data || typeof data !== 'object' || Array.isArray(data)) return false;\n" +
            "    if (data.files && data.files.length) return false;\n" +
            "    var hasText = typeof data.text === 'string' && data.text.length > 0;\n" +
            "    var hasUrl = typeof data.url === 'string' && data.url.length > 0;\n" +
            "    var hasTitle = typeof data.title === 'string' && data.title.length > 0;\n" +
            "    if (!hasText && !hasUrl && !hasTitle) return false;\n" +
            "    if ((data.text && data.text.length > 4096) || (data.title && data.title.length > 256) || (data.url && data.url.length > 2048)) return false;\n" +
            "    if (hasUrl) { try { var u = new URL(data.url, location.href); if ((u.protocol !== 'https:' && u.protocol !== 'http:') || u.username || u.password) return false; } catch (_) { return false; } }\n" +
            "    return true;\n" +
            "  }\n" +
            "  try {\n" +
            "    Object.defineProperty(navigator, 'canShare', { configurable: true, value: function(data) { return validate(data); } });\n" +
            "    Object.defineProperty(navigator, 'share', { configurable: true, value: function(data) {\n" +
            "      if (!validate(data)) return Promise.reject(new TypeError('Unsupported share data. Only title, text and HTTP(S) URL are supported.'));\n" +
            "      if (navigator.userActivation) {\n" +
            "        if (!navigator.userActivation.isActive) return Promise.reject(new DOMException('A user gesture is required.', 'NotAllowedError'));\n" +
            "      } else {\n" +
            "        if (Date.now() > fallbackGestureUntil) return Promise.reject(new DOMException('A user gesture is required.', 'NotAllowedError'));\n" +
            "        fallbackGestureUntil = 0;\n" +
            "      }\n" +
            "      var id = String(++sequence) + '-' + String(Date.now());\n" +
            "      return new Promise(function(resolve, reject) {\n" +
            "        pending.set(id, {resolve: resolve, reject: reject});\n" +
            "        try { var normalizedUrl = data.url ? new URL(data.url, location.href).href : ''; bridge.postMessage(JSON.stringify({id:id, title:data.title || '', text:data.text || '', url:normalizedUrl})); }\n" +
            "        catch (error) { pending.delete(id); reject(error); }\n" +
            "      });\n" +
            "    } });\n" +
            "  } catch (_) { /* A provider-specific Navigator implementation wins. */ }\n" +
            "})();";

    private WebShareBridge() {
    }

    static void install(Activity activity, WebView webView, String configuredStartUrl) {
        if (activity == null || webView == null) return;

        Uri configuredOrigin = parseHttpsOrigin(configuredStartUrl);
        if (configuredOrigin == null) return;

        // Both APIs are provider-gated. Do not try a weaker unrestricted bridge
        // when the installed WebView provider does not support them.
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
                || !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            return;
        }

        String originRule = toOriginRule(configuredOrigin);
        Set<String> allowedOrigins = Collections.singleton(originRule);

        try {
            WebViewCompat.addWebMessageListener(
                    webView,
                    JS_OBJECT_NAME,
                    allowedOrigins,
                    (view, message, sourceOrigin, isMainFrame, replyProxy) -> {
                        if (view != webView || !isMainFrame
                                || !sameOrigin(configuredOrigin, sourceOrigin)) {
                            reply(replyProxy, "", false, "Origin is not allowed.");
                            return;
                        }
                        if (!(activity instanceof MainActivity)
                                || !((MainActivity) activity).consumeRecentUserInteraction()) {
                            reply(replyProxy, extractRequestId(message), false,
                                    "A recent user interaction is required.");
                            return;
                        }
                        handleShare(activity, message, replyProxy);
                    }
            );
            WebViewCompat.addDocumentStartJavaScript(
                    webView,
                    DOCUMENT_START_SCRIPT,
                    allowedOrigins
            );
        } catch (RuntimeException ignored) {
            // A provider can report a feature but still fail initialization.
            // The page must remain usable even if this optional adapter fails.
        }
    }

    private static String extractRequestId(WebMessageCompat message) {
        if (message == null || message.getData() == null
                || message.getData().length() > MAX_MESSAGE_LENGTH) return "";
        try {
            return bounded(new JSONObject(message.getData()).optString("id", ""), 96);
        } catch (JSONException ignored) {
            return "";
        }
    }

    private static void handleShare(
            Activity activity,
            WebMessageCompat message,
            JavaScriptReplyProxy replyProxy
    ) {
        String requestId = "";
        try {
            if (message == null || message.getData() == null
                    || message.getData().length() > MAX_MESSAGE_LENGTH) {
                reply(replyProxy, requestId, false, "Share request is too large.");
                return;
            }

            JSONObject payload = new JSONObject(message.getData());
            requestId = bounded(payload.optString("id", ""), 96);
            String title = bounded(payload.optString("title", ""), MAX_TITLE_LENGTH);
            String text = bounded(payload.optString("text", ""), MAX_TEXT_LENGTH);
            String url = bounded(payload.optString("url", ""), MAX_URL_LENGTH);

            if (TextUtils.isEmpty(requestId)) {
                reply(replyProxy, "", false, "Invalid share request.");
                return;
            }
            if (TextUtils.isEmpty(title) && TextUtils.isEmpty(text) && TextUtils.isEmpty(url)) {
                reply(replyProxy, requestId, false, "Nothing to share.");
                return;
            }
            if (!TextUtils.isEmpty(url) && !isHttpUrl(url)) {
                reply(replyProxy, requestId, false, "Only HTTP(S) URLs can be shared.");
                return;
            }

            StringBuilder sharedContent = new StringBuilder();
            if (!TextUtils.isEmpty(text)) sharedContent.append(text);
            if (!TextUtils.isEmpty(url)) {
                if (sharedContent.length() > 0) sharedContent.append('\n');
                sharedContent.append(url);
            }
            if (sharedContent.length() == 0) sharedContent.append(title);

            Intent sendIntent = new Intent(Intent.ACTION_SEND);
            sendIntent.setType("text/plain");
            sendIntent.putExtra(Intent.EXTRA_TEXT, sharedContent.toString());
            if (!TextUtils.isEmpty(title)) {
                sendIntent.putExtra(Intent.EXTRA_SUBJECT, title);
            }

            String chooserTitle = TextUtils.isEmpty(title)
                    ? "اشتراک‌گذاری"
                    : title;
            activity.startActivity(Intent.createChooser(sendIntent, chooserTitle));
            // WebView's native provider does not implement Web Share. The custom
            // adapter resolves when Android accepts and opens the system chooser.
            reply(replyProxy, requestId, true, "");
        } catch (JSONException | RuntimeException error) {
            reply(replyProxy, requestId, false, "Android could not open the share sheet.");
        }
    }

    private static Uri parseHttpsOrigin(String value) {
        if (TextUtils.isEmpty(value)) return null;
        try {
            Uri uri = Uri.parse(value);
            if (!"https".equalsIgnoreCase(uri.getScheme())
                    || TextUtils.isEmpty(uri.getHost())
                    || !TextUtils.isEmpty(uri.getUserInfo())) {
                return null;
            }
            return uri;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String toOriginRule(Uri uri) {
        String host = uri.getHost();
        if (host == null) return "";
        if (host.indexOf(':') >= 0 && !host.startsWith("[")) host = "[" + host + "]";
        int port = uri.getPort();
        String portSuffix = port == -1 || port == 443 ? "" : ":" + port;
        return "https://" + host.toLowerCase(Locale.ROOT) + portSuffix;
    }

    private static boolean sameOrigin(Uri expected, Uri actual) {
        if (expected == null || actual == null) return false;
        String expectedScheme = expected.getScheme();
        String actualScheme = actual.getScheme();
        String expectedHost = expected.getHost();
        String actualHost = actual.getHost();
        if (!"https".equalsIgnoreCase(expectedScheme)
                || !"https".equalsIgnoreCase(actualScheme)
                || expectedHost == null || actualHost == null
                || !expectedHost.equalsIgnoreCase(actualHost)) {
            return false;
        }
        return normalizedPort(expected) == normalizedPort(actual);
    }

    private static int normalizedPort(Uri uri) {
        int port = uri.getPort();
        return port == -1 ? 443 : port;
    }

    private static boolean isHttpUrl(String value) {
        try {
            Uri uri = Uri.parse(value);
            String scheme = uri.getScheme();
            return ("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))
                    && !TextUtils.isEmpty(uri.getHost())
                    && TextUtils.isEmpty(uri.getUserInfo());
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static String bounded(String value, int maximumLength) {
        if (value == null) return "";
        String trimmed = value.trim();
        return trimmed.length() <= maximumLength
                ? trimmed
                : trimmed.substring(0, maximumLength);
    }

    private static void reply(
            JavaScriptReplyProxy replyProxy,
            String requestId,
            boolean success,
            String error
    ) {
        if (replyProxy == null) return;
        try {
            JSONObject response = new JSONObject();
            response.put("id", requestId == null ? "" : requestId);
            response.put("ok", success);
            if (!success) response.put("error", error == null ? "Share failed." : error);
            replyProxy.postMessage(response.toString());
        } catch (JSONException | RuntimeException ignored) {
            // The requesting frame may have navigated away or its renderer exited.
        }
    }
}
