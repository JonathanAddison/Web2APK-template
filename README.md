# Website-to-APK wrapper

This repository builds a lightweight Android WebView app for one HTTPS website. The APK loads the website at runtime; it does not crawl the site or turn its server-side code into an offline native application.

## Build on GitHub

1. Create a GitHub repository and upload the contents of this folder to its root.
2. Open **Actions** → **Build website Android APK** → **Run workflow**.
3. Enter the HTTPS URL, app label, unique package ID, and version.
4. Open the finished run and download the `website-apk-*` artifact. The archive contains the debug APK and its SHA-256 checksum.

The generated debug APK is signed with the standard Android debug key and can be installed for testing. A Play Store or production release should be built as a separately signed release APK/AAB using a private keystore stored in GitHub Secrets.

## Included behavior

- HTTP/HTTPS navigation, including links to other domains and `target="_blank"`, is routed back into the app's WebView.
- HTML file inputs use Android's system document picker and support multiple selection.
- Image inputs also offer a camera capture intent; audio inputs can offer a compatible recorder intent when one is installed.
- Web pages can request microphone/camera access through WebView permissions. Android runtime permission is requested only after the page asks, and only HTTPS origins on the configured host or its subdomains can receive it.
- HTTP/HTTPS downloads use Android `DownloadManager`, carry the WebView user agent and available session cookies, and save to the public Downloads folder.
- The app uses a dark Android theme and enables WebView algorithmic darkening when the installed WebView supports it.
- Cleartext HTTP, mixed content, local file access from web content, third-party cookies, and WebView debugging are disabled.

## Known boundaries

- The website itself must support mobile layouts and the relevant upload/audio/camera HTML or Web APIs. A wrapper cannot invent website features that are absent from the site.
- The page and its CSS/JavaScript/assets are fetched from the website when the app runs, so this is not an offline snapshot.
- Ordinary HTTP/HTTPS downloads are handled. `blob:` downloads and custom website-specific download APIs need site-specific JavaScript integration and are not covered by the generic DownloadManager listener.
- `mailto:`, `tel:`, and other non-HTTP schemes are handed to their matching Android app; they cannot be displayed as ordinary web pages inside WebView.
- Third-party cookies are disabled by default. A site that depends on cross-site embedded login may need a deliberate policy change.
- The workflow builds a debug APK, not a Play Store release. Keep signing keys out of the repository.

## Build stack

- Android Gradle Plugin 9.5.3 / Gradle 9.6.0 / JDK 17
- Android compile/target SDK 36; minimum SDK 24
- AndroidX WebKit 1.18.0 and AndroidX Core 1.19.1
- GitHub Actions with read-only repository contents permission
