# Web2APK-template modernization report

Source archive revision: `eeb9999b56de1e47fb2a073bc7ed1e458fff9d21`

## Removed completely

- Removed the native top toolbar and settings/menu dialog.
- Removed the page-translation bridge and its ML Kit language-identification / translation dependencies.
- Removed proxy discovery, proxy-source catalog, manual proxy controls, proxy application code and proxy-related ProGuard rules.
- Removed the persisted `web2apk_settings` preferences when an existing installation launches this build, so retired proxy/translation values are discarded.
- No general-purpose JavaScript bridge is injected into arbitrary website origins. A narrowly scoped Web Share bridge is installed only for the exact configured HTTPS start origin, only when both required Jetpack WebKit features are supported, and only accepts messages from the main frame.

## WebView and performance work

- Uses stable `androidx.webkit:webkit:1.18.0` APIs. This was the latest stable AndroidX WebKit release checked on December 30, 2026; the newer 1.19 line was still alpha at that time.
- Starts the WebView provider through `WebViewCompat.startUpWebView` and defers all `android.webkit` / `androidx.webkit` calls, including feature checks, until the startup callback.
- Enables Back/Forward Cache only when the installed provider reports support.
- Disables favicon downloads only when the provider exposes the corresponding feature because this shell has no favicon UI.
- Keeps hardware acceleration enabled and does not enable off-screen pre-raster or speculative full-page prerendering by default.
- Keeps pinch zoom available for accessibility while hiding the on-screen zoom buttons.
- Declares the normal Android `VIBRATE` permission so providers exposing the web Vibration API can reach device vibration where supported.
- Removes synchronous `CookieManager.flush()` from every page-finished callback to avoid doing potentially blocking cookie-storage I/O on the WebView UI thread.

## Native website integrations retained or improved

- In-WebView HTTPS navigation, history navigation and pull-to-refresh.
- `target="_blank"` popup forwarding only for popup requests marked as user-gesture initiated, with idempotent cleanup of auxiliary WebViews.
- File input with MIME filtering, multi-select, camera capture through `FileProvider`, and optional system audio recording.
- HTTPS-origin-scoped camera/microphone consent with Android runtime permission checks.
- HTTPS-origin-scoped consent for WebView `RESOURCE_PROTECTED_MEDIA_ID` so EME-capable sites can request protected-media access. The wrapper does not provide a CDM, DRM license, account entitlement or device provisioning; unknown future permission resources and MIDI SysEx remain denied.
- HTTPS-origin-scoped Geolocation consent with Android coarse/fine location permission checks. Website grants are not persisted by the wrapper.
- HTTP/HTTPS `DownloadManager` downloads with user-agent, available cookies and referrer; API 26–28 request the legacy storage permission when needed.
- External app routing for Android-specific schemes, including `intent:` links with a validated HTTPS browser fallback.
- Native fullscreen media, immersive system bars, keep-screen-on while fullscreen, temporary requested video orientation, and Back-to-exit behavior. On API 33+, a conditional `OnBackInvokedCallback` handles only in-app history/fullscreen Back; when at the root, the callback is unregistered so the system can perform its normal Back-to-home transition.
- A limited `navigator.share` / `navigator.canShare` adapter for title, text and HTTP(S) URL, bound to the exact build-time HTTPS origin. File sharing is intentionally not claimed. The native message handler also requires and consumes a recent Android-dispatched user interaction (up to five seconds). The Promise resolves when Android opens the share chooser.
- WebView renderer recovery by destroying the dead instance and reloading the last URL.

## Security and compatibility decisions

- Minimum Android remains API 26. The app does not bundle a second Chromium runtime; rendering capabilities are supplied by the device's active Android System WebView provider.
- JavaScript and DOM storage remain enabled for modern web applications. File URL access and universal file-URL access remain disabled; content URI access remains enabled for file selection.
- Mixed content remains blocked and cleartext traffic remains disabled. The workflow still requires an HTTPS start URL. HTTP links are not redirected externally, but cleartext loads are blocked by the app network policy.
- Web camera/microphone and geolocation requests require secure HTTPS origins and native consent.
- The app does not spoof the Chrome user agent or claim browser-only capabilities that generic WebView does not expose. It does not modify site DOM, monkey-patch `IntersectionObserver`, inject video tags, or intercept media segments; viewport-triggered lazy video remains the site's own frontend behavior.
- WebGPU, WebUSB, WebBluetooth, Web Serial, WebXR, Web Push, successful DRM playback, WebAuthn/passkeys and browser-level Picture-in-Picture remain provider-, device-, origin- or app-association-dependent. EME protected-media-ID consent is supported, but CDM/provisioning/license functionality is not supplied by the wrapper. They cannot be guaranteed by a generic setting in this APK. Web Share is the one browser API receiving a limited native adapter; only title/text/HTTP(S) URL are implemented.
- `tests/web-platform-capability-probe.html` reports API exposure on the actual installed provider without requesting permissions, starting capture, or mutating the site.

## Validation performed in this environment

Passed:

- XML parsing for all Android XML resources and the manifest.
- Python syntax parsing for the icon-generation script.
- YAML parsing of the GitHub Actions workflow.
- Java delimiter, string and comment structural scan.
- Java parser-stage check across `MainActivity.java`, `WebShareBridge.java` and `PlatformBackHandler.java`: no Java syntax/parser diagnostics were found (Android/AndroidX dependencies were unavailable to `javac`).
- Extracted Web Share document-start JavaScript and the capability-probe JavaScript both pass Node.js syntax checking.
- The WebAssembly SIMD probe module passes `WebAssembly.validate` in Node.js.
- Static integration assertions pass for origin-scoped Web Share, native user-gesture gating, HTTPS-only media/DRM permission prompting, explicit `RESOURCE_PROTECTED_MEDIA_ID` grant behavior, API-33 Back callback lifecycle, user-gesture popup gating, fullscreen orientation restoration, and preservation of native media settings.
- Repository scan confirming translation/proxy classes, symbols and ML Kit dependencies are absent.
- Feature-presence scan for async WebView startup, Back/Forward Cache, favicon optimization, file chooser, location permissions, fullscreen media, predictive Back routing and renderer recovery.

Not run / not verified:

- A full Gradle compile, R8/minified release build, or APK install test.
- Runtime tests on Android API 26 or on a recent Android System WebView provider.

The current execution environment did not have Gradle, Android SDK platforms or `android.jar` installed, and external DNS/network access was unavailable to fetch the missing build toolchain. The `javac` invocation therefore could only be used as a syntax-stage check; it could not resolve Android or AndroidX symbols. Do not treat this archive as a build-verified APK release.

## Build

Run the existing GitHub Actions workflow (`Build isolated lightweight website APK`) with an HTTPS site URL, app name, unique package ID, version name and version code. For a local build, install JDK 17, Gradle 9.6.0, Android SDK platform `android-37.0` and Build Tools `36.0.0`, then run:

```bash
gradle --no-daemon :app:assembleRelease
gradle --no-daemon :app:lintRelease
```
