# Lightweight Website APK Wrapper

This repository builds a small native Android application that hosts a website inside the device's **Android System WebView**. The APK contains the Android shell, not a packaged copy of the website. HTML, CSS, JavaScript, WebAssembly, images and media are loaded from the website at runtime.

## Isolated app instances

Build each APK with a different `package_id` when you need separate logins or independent website data. For example:

- `com.example.portal.accountone`
- `com.example.portal.accounttwo`
- `com.example.portal.accountthree`

Android assigns installed applications separate Linux UIDs and private app data areas. Different application IDs therefore give each installed APK its own WebView cookies, local storage, IndexedDB, HTTP cache and application files. The wrapper does not copy or synchronize cookies between APKs.

Third-party cookies are enabled inside each app for compatibility with embedded SSO. This is a compatibility choice, not a cross-app data-sharing mechanism: apps with different package IDs remain isolated by Android.

## Build with GitHub Actions

1. Put the contents of this repository at the root of a GitHub repository.
2. Open **Actions** and select **Build isolated lightweight website APK**.
3. Select **Run workflow** and enter the HTTPS site URL, app label, a unique package ID, version name and version code.
4. The workflow reads the site's declared favicon, touch icon or web-app manifest icon and generates Android launcher icon resources. If the site does not expose a usable public icon, icon generation fails instead of substituting an unrelated image.
5. Download the `website-apk-*` artifact from the completed run. It contains the minified, resource-shrunk APK and a SHA-256 checksum.

The workflow requires an HTTPS start URL. Cleartext traffic is disabled in the Android manifest, and mixed HTTP content is blocked by the WebView configuration.

### Persistent signing for upgrades

For repeat builds of the **same** package ID that must install as in-place updates without uninstalling and losing app data, create a private Android keystore and add these GitHub Actions repository secrets:

- `ANDROID_KEYSTORE_BASE64` — base64-encoded `.jks` or `.keystore` file
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

All four secrets must be set together. When they are absent, Actions signs the APK with the runner's temporary debug key for testing. That ephemeral key is not suitable for upgrading an APK produced by a different workflow run. Different package IDs can still be installed side by side. Never commit a keystore or its passwords to the repository.

## Native Android integrations

- HTTPS page navigations stay inside the primary WebView. HTTP links are not redirected to another browser, but cleartext traffic is blocked by the app network policy. Links using Android-specific schemes, including `tel:`, `mailto:`, `geo:` and `intent:`, are handed to Android; a safe HTTPS `browser_fallback_url` is used when an `intent:` target is unavailable.
- `target="_blank"` windows are resolved in a hidden auxiliary WebView and forwarded to the primary view only when WebView reports a user gesture. Auxiliary views are destroyed after forwarding and when the Activity is destroyed.
- HTML file inputs use Android's document picker and support the page's single/multiple-file mode and accepted MIME types.
- Image file inputs can offer camera capture through `FileProvider`. Audio file inputs can offer the system sound recorder when one is installed.
- Web camera/microphone requests require an HTTPS origin, an origin-specific in-app consent step, and the corresponding Android runtime permission.
- Encrypted Media Extensions (EME) protected-media-ID requests are accepted only for HTTPS origins after a separate origin-visible native consent prompt. This grants the WebView permission to create EME license requests; it does not supply a DRM Content Decryption Module (CDM), device provisioning, codecs, account entitlement or license-server access. Unknown future WebView permission resources and MIDI SysEx remain denied.
- Web Geolocation requests require an HTTPS origin, a separate in-app origin consent step and Android location permission. Approximate location is accepted; the wrapper does not persist the website grant, so the origin is asked again for a later request.
- HTTP/HTTPS downloads use Android `DownloadManager`, forwarding the WebView user agent, available cookies and referring page. Android 8/9 request the legacy external-storage runtime permission only when needed; Android 10 and later use scoped storage behavior.
- HTML5 video fullscreen uses the native immersive window. Android Back exits fullscreen before navigating the WebView history, and the screen is kept awake while fullscreen media is presented. A requested video orientation is temporarily honored and then restored. On Android 13+, a platform Back callback is registered only while fullscreen or WebView history requires in-app handling; at the root, the system default Back transition remains available.
- Autoplay is not blocked by an additional native user-gesture requirement (`setMediaPlaybackRequiresUserGesture(false)`). Chromium autoplay policy, muted state, user activation, iframe `allow="autoplay"`, codec availability and site logic still apply.
- Pinch zoom remains available for accessibility while legacy zoom buttons stay hidden.
- `navigator.share()` / `navigator.canShare()` receive an origin-restricted native adapter for the exact configured HTTPS origin. Text, title and HTTP(S) URL are supported; file attachments are not. The bridge also requires and consumes a recent Android-dispatched user interaction (up to five seconds); the Promise resolves when the Android share chooser opens.
- The Vibration API can be exposed by the installed provider; the app declares the normal Android `VIBRATE` permission.
- Pull-to-refresh reloads the current page without replacing the WebView instance or its app session.
- A crashed or reclaimed WebView renderer is detached and destroyed, then the current page URL is reloaded in a fresh WebView instance.

## Web platform and performance

The wrapper uses `androidx.webkit:webkit:1.18.0`, the latest stable WebKit release as of December 30, 2026 (released October 21, 2026). It intentionally stays on the stable channel rather than adopting the newer 1.19 alpha APIs.

- WebView startup is initiated with the stable asynchronous `WebViewCompat.startUpWebView` API. WebView APIs and feature checks are deferred until the startup callback completes.
- Back/Forward Cache is enabled only when the installed WebView provider reports support. Eligible pages can remain alive during history navigation and return faster.
- Automatic favicon downloads are disabled when the provider exposes the API because this shell does not display favicons; this avoids unnecessary favicon requests and cache use.
- Hardware acceleration is enabled. The app does not force a software rendering layer or enable off-screen pre-raster by default.
- The site keeps its own user agent and browser feature detection. The wrapper does not spoof Chrome and does not install a general-purpose JavaScript bridge. Its only injected bridge is the small Web Share adapter, registered through Jetpack WebKit with an exact HTTPS origin allowlist and main-frame validation.
- JavaScript, DOM storage, IndexedDB, Fetch, WebSocket, Service Workers, modern CSS/HTML, WebAssembly, WebGL, WebRTC and media codecs are provided by the installed Android System WebView / Chromium provider when implemented by that provider, subject to the WebView version, Android release, device hardware, codec support, secure context and website policy. The app deliberately does not install a `ServiceWorkerClient` or intercept page requests, leaving the engine's normal service-worker fetch/cache path intact.
- The website remains responsible for responsive design, service-worker registration, PWA behavior, authentication, upload flows, and application-specific code.

### Viewport-centered autoplay and lazy video

- `IntersectionObserver` is a browser API implemented by Chromium; Android WebView has supported it since Chromium/WebView 51. The wrapper does not need to inject `<video>` elements or a replacement observer. The website should continue to run its own lazy-video injection and visibility state machine unchanged.
- The WebView host enables JavaScript, automatic image loading, hardware acceleration and media playback without an extra Android user-gesture gate. It does not replace `scroll` events, monkey-patch `IntersectionObserver`, rewrite media URLs, intercept HLS/DASH segments, or force playback on every visible video.
- Muted/autoplay rules and `HTMLMediaElement.play()` rejection behavior remain controlled by Chromium and the page. A site should handle the returned Promise, pause videos that leave the viewport, use muted previews where appropriate, and provide a tap-to-play fallback. Iframes may need an explicit `allow="autoplay"` permission from their embedding page.
- On touch devices, CSS/JavaScript `hover` behavior is not equivalent to desktop pointer hover. For mobile preview the site should prefer viewport visibility, touch interaction, or media-query-aware behavior.
- `requestVideoFrameCallback`, Media Source Extensions (MSE), WebCodecs, Encrypted Media Extensions (EME), and Picture-in-Picture are feature-detected by the site; presence varies by WebView provider, hardware decoder, DRM provisioning, and content format. Native fullscreen is supported; browser-level PiP is not guaranteed. For EME, the host can approve the WebView protected-media-ID permission per HTTPS origin, but it does not provide the DRM CDM, provisioning or license.

### Capability verification

`tests/web-platform-capability-probe.html` is a self-contained, read-only diagnostic page. Host it on HTTPS and use it as the workflow's start URL to inspect which JavaScript/CSS APIs the actual device WebView exposes. It does not request sensors, start media, register service workers, or mutate application state. “Present” is not the same as permission-granted or hardware-operational.

### Important WebView boundaries

Android System WebView is Chromium-based but is not the full Chrome browser. The APK does not bundle a second browser engine. Browser extensions, Chrome account sync, tab management and some browser-privileged features are not part of the generic WebView API surface.

Features such as WebGPU, WebUSB, WebBluetooth, Web Serial, WebXR, Web Push notifications, DRM playback and WebAuthn/passkeys depend on the installed provider, Android version, origin policy, hardware and app/site configuration. The wrapper now supports an HTTPS-origin-scoped user consent for WebView’s protected-media-ID permission used by EME, but this does not provide a CDM, device provisioning, codecs, subscriptions or DRM license-server access; successful playback is still not guaranteed. Web Push is not supported by Android WebView's generic browser surface. Web Share is not exposed by stock WebView; this template supplies a limited native text/link adapter for the configured HTTPS origin only. In particular, some passkey integrations require Digital Asset Links and a matching app signing identity. `SharedArrayBuffer` and related cross-origin-isolated APIs also require appropriate server response headers and document isolation policy; the APK does not relax WebView's renderer-isolation security model or manufacture those server-side conditions for an arbitrary site.

The app uses the device's active Android System WebView provider. Keep that provider updated through the device's system app updater. Updating this APK does not itself update Chromium.

## Build stack and compatibility

- Minimum Android version: **API 26 (Android 8.0)**
- Compile SDK: **API 37**
- Target SDK: **API 36**
- Java compatibility: **17**
- Android Gradle Plugin: **9.5.3**
- Gradle used by GitHub Actions: **9.6.0**
- AndroidX Core: **1.19.1**
- AndroidX WebKit: **1.18.0**
- AndroidX SwipeRefreshLayout: **1.2.0**
- Android `VIBRATE` permission: declared as a normal permission for providers exposing the web Vibration API

For a local build, use JDK 17, Gradle 9.6.0 and Android SDK platform `android-37.0` with Build Tools `36.0.0`, then run:

```bash
gradle --no-daemon :app:assembleRelease
```

The generated release APK is minified and resource-shrunk. This repository does not include a Gradle wrapper; GitHub Actions installs the pinned Gradle version in its runner.
