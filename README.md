# Lightweight isolated Website APK wrapper

This project builds a small native Android shell around the device's Android System WebView. The site HTML, CSS, JavaScript and media are loaded from the server at runtime; this is not an offline copy of the website.

## Three separate accounts / isolated app instances

Build each APK with a **different `package_id`**. For example:

- `com.example.portal.accountone`
- `com.example.portal.accounttwo`
- `com.example.portal.accountthree`

Android assigns installed apps separate Linux UIDs and private app data areas. Different application IDs therefore give each installed APK its own WebView cookies, local storage, IndexedDB, cache and app files. Sign in to a different website account in each APK. Do not reuse the same package ID when you need the apps installed side by side.

The wrapper does not copy, sync or share cookies between these APKs. Third-party cookies are enabled inside each app for compatibility with embedded SSO; that does not merge storage across different package IDs.

## Build on GitHub Actions

1. Put the contents of this folder at the root of a GitHub repository.
2. Open **Actions** → **Build website Android APK** → **Run workflow**.
3. Enter the HTTPS site URL, app label, a **unique** package ID, version name and version code.
4. During the build, the workflow reads the site's declared favicon / touch icon / web-app manifest icon and generates Android launcher icon resources. If the site exposes no usable public image icon, icon generation fails rather than silently substituting an unrelated logo.\n5. Download the `website-apk-*` artifact from the completed run. It contains a minified, resource-shrunk APK plus a SHA-256 checksum.

### Persistent signing for upgrades

For repeat builds of the **same** package ID that must install as updates without uninstalling and losing app data, create a private Android keystore and add these GitHub Actions repository secrets:

- `ANDROID_KEYSTORE_BASE64` — base64-encoded `.jks` or `.keystore` file
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

When those secrets are absent, Actions signs the APK with the runner's debug key for testing. That key is ephemeral, so the resulting APK is not suitable for in-place upgrades across separate workflow runs. Different package IDs can still be installed side by side. Never commit a keystore or its passwords to the repository.

## Included native integrations

- All HTTP/HTTPS page links, including other domains, remain in the app's WebView. `target="_blank"` popups are forwarded into the primary view.
- HTML file input supports Android's system document picker and multiple selection.
- Image input can offer camera capture; audio input can offer a system recorder when one is installed.
- Web camera/microphone requests are limited to HTTPS origins and show an in-app origin-specific consent dialog before Android runtime permission is requested.
- HTTP/HTTPS downloads use Android `DownloadManager` and include the WebView user agent and available cookies.
- Full dark Android shell plus WebView algorithmic darkening when supported by the installed WebView.
- Pull-to-refresh using AndroidX SwipeRefreshLayout; it reloads the existing WebView and keeps the current app storage/session.
- Optional in-app HTTP/HTTPS proxy configuration for WebView traffic, with comma-separated bypass rules. Availability depends on the installed Android System WebView. This does not proxy Android DownloadManager downloads, and authenticated proxy credentials are not supported by this settings UI.\n- Proxy Control dashboard: manage multiple HTTPS proxy-list sources (view, add, edit, enable/disable, delete, restore defaults), watch live source-fetch and per-proxy HTTPS test events, and select a verified HTTP CONNECT proxy with measured latency and exit IP. Default feeds are ProxyScrape's HTTPS-capable HTTP JSON shard, monosans' hourly rechecked HTTP list, and TheSpeedX's community HTTP list. The source repositories are maintained list publishers; individual public proxies are not trusted or guaranteed. Each candidate is independently tested from the device. This build currently accepts HTTP proxies only; SOCKS feeds are not used by the WebView ProxyController integration.\n- Proxy discovery can fetch ProxyScrape's public HTTPS-capable HTTP proxy catalog, test candidates with a real HTTPS request, and list successful endpoints by the catalog's country metadata and measured verification latency. The mobile scan is intentionally bounded to the 120 fastest source candidates and displays at most 30 verified results per scan; it does not scan the entire public pool. It tests HTTP CONNECT proxies only (not SOCKS), and a successful connectivity test does not make a public proxy private or trustworthy. The selected proxy is applied through the existing WebView ProxyController integration.
- On-device page translation from the toolbar. Source language is detected automatically and the target defaults to Persian (fa), configurable with an ML Kit language tag. Translation models are downloaded on demand (roughly 30 MB per model) and run locally after download; translated page text is not sent to a translation website. This first implementation translates eligible text nodes in the top-level document; it does not translate text embedded in images/canvas, form controls, or cross-origin iframes, and newly inserted dynamic content may require translating again.
- Inline video autoplay is enabled to improve sites that use muted hover previews. This cannot guarantee previews on every site: site-specific JavaScript, media codecs, DRM, mixed-content policy, and server-side restrictions still apply.
- Hardware acceleration is enabled. If Android kills a WebView renderer under memory pressure, the app tears down and recreates the view instead of retaining a dead renderer.
- Mixed content, cleartext traffic, local file access from web content, app backup and WebView debugging are disabled.

## Compatibility, performance and limits

- **Minimum Android: API 26 (Android 8.0). Compile SDK: 37; target SDK: 36.** Compile SDK is upgraded to satisfy AndroidX Core 1.19.1. Keeping target SDK at 36 avoids opting into API 37 target behavior solely for compiling against the newer APIs.
- The APK does not bundle Chromium or an NDK library. Android System WebView supplies the Chromium renderer and is updated independently by the device vendor / Play Store. This keeps the APK small and lets it use a newer engine without rebuilding the wrapper. The installed WebView provider and Android version still determine which browser APIs are available.
- WebView is not identical to the full Chrome browser. Sites that require browser-only APIs, unsupported DRM, custom certificates, special WebAuthn/Passkey flows, WebUSB/WebBluetooth, or browser extensions may not behave exactly as they do in Chrome. No generic wrapper can guarantee that every site accepts WebView or never throttles / blocks it.
- Actual smoothness depends on the device GPU/RAM, installed WebView version, network, and the site's JavaScript. The wrapper avoids embedding a second browser engine and keeps its native layer small; it cannot make a server-heavy page or poorly optimized website render instantly.
- Standard HTTP/HTTPS downloads are supported. `blob:` downloads and website-specific fetch/stream download mechanisms need site-specific integration.
- The site must itself implement responsive layouts and the relevant upload, camera, microphone and audio features.
- Non-web schemes such as `mailto:` and `tel:` are handed to their matching Android app rather than rendered as web pages.

## Build stack

- Android Gradle Plugin 9.5.3 / Gradle 9.6.0 / JDK 17
- Android compile SDK 37 / target SDK 36; **minimum SDK 26**
- AndroidX WebKit 1.18.0 and AndroidX Core 1.19.1
- Java Android host; no Compose, bundled Chromium, NDK or custom native `.so` libraries
