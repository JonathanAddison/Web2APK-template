# Web platform compatibility notes

This project is a native Android shell around the device's active Android System WebView provider. It does not ship a private Chromium binary. The provider determines the Chromium version and therefore the actual HTML, CSS, JavaScript, graphics, codec and Web API surface.

## Viewport-driven lazy video

The terms `Viewport-Centered Autoplay`, `Dynamic Video Preview on Hover/Scroll`, and `Lazy Video Injection` describe frontend design patterns, not Android APIs. A site usually combines:

1. `IntersectionObserver` to determine which media card is entering or leaving the viewport.
2. A placeholder/poster or metadata-only `<video>` element to avoid eagerly downloading every media source.
3. A source injection or `src` assignment once the card is near the viewport.
4. `video.play()` when the card reaches its chosen visibility threshold, with `pause()` when it leaves.
5. A rejected-Promise fallback when browser autoplay policy blocks playback.

Android WebView has shipped `IntersectionObserver` support since Chromium/WebView 51. In a maintained provider this is a long-established browser capability. The wrapper intentionally does not polyfill it, monkey-patch it, add scroll listeners, add `<video>` tags, replace site elements, or rewrite video source URLs. Doing that from the host would duplicate or conflict with the website's own visibility controller.

Host-side support already present in `MainActivity`:

- JavaScript enabled.
- DOM storage enabled.
- Hardware acceleration enabled at the Android application level.
- Automatic image loading enabled.
- No extra Android user-gesture requirement for media playback.
- A native fullscreen surface through `WebChromeClient`; requested video orientation is applied temporarily and restored on exit.
- Platform `OnBackInvokedCallback` on Android 13+ while fullscreen or WebView history needs in-app Back handling; it is removed at the root so default system Back remains available.
- Camera and microphone prompts tied to HTTPS origins and Android runtime permissions.
- Protected-media-ID (EME) permission requests tied to an HTTPS origin and an explicit native consent prompt; DRM playback still requires a compatible CDM, device provisioning and license path.
- No custom request interception of the page, media, manifest or service-worker resources.

The site still controls whether playback actually occurs. Muted autoplay is commonly permitted, but audible autoplay and iframe playback remain subject to Chromium autoplay policy, user activation, and iframe delegation (`allow="autoplay"`). The page should always handle the Promise returned by `HTMLMediaElement.play()`.

A hover preview is not a reliable mobile interaction primitive: touchscreens may not generate hover. Mobile implementations should use intersection/visibility, tap state or pointer-capability media queries.

## Other web-platform areas

| Area | Wrapper posture | Important dependency or limitation |
|---|---|---|
| Modern JavaScript / ES modules | Enabled by the installed provider | Provider Chromium version and page CSP |
| IntersectionObserver / ResizeObserver / MutationObserver | Left native and unmodified | Provider version |
| CSS Grid, Flexbox, container queries, modern viewport units | Left native and unmodified | Provider version |
| WebAssembly / SIMD | Left native and unmodified | Provider V8/WebAssembly implementation |
| WebAssembly threads / SharedArrayBuffer | No security relaxation | Requires correct origin isolation and response headers; this app does not weaken renderer isolation |
| WebGL / WebGL2 | Hardware acceleration remains enabled | GPU driver, provider and device capability |
| WebGPU | Not force-enabled | Provider build, GPU backend, device and security policy |
| Fetch / XHR / WebSocket / EventSource | Left native and unmodified | HTTPS/CSP/CORS/server configuration |
| Service Workers / Cache API / IndexedDB | Left native and unmodified; no request interceptor is installed | Secure origin and site registration/lifecycle logic |
| WebRTC camera/microphone | Native permission flow implemented | HTTPS, hardware, site permissions policy and Android permission |
| MSE / HLS or DASH through MSE | Provider media engine is used | Codec, MediaSource support, content type and server CORS/range behavior |
| WebCodecs | Not polyfilled | Provider version and supported codec profile |
| EME / protected media | HTTPS-origin-scoped `RESOURCE_PROTECTED_MEDIA_ID` consent is implemented for the current WebView instance | CDM availability, device provisioning, supported codecs, license server, account entitlement and provider restrictions still determine actual playback |
| Geolocation | Native origin-scoped prompt and Android permission | HTTPS and device location service |
| Vibration | Normal Android `VIBRATE` permission declared | Provider must expose API and hardware must contain a vibrator |
| Web Share | Native adapter for configured start origin | Title/text/HTTP(S) URL only; files not implemented |
| Web Push / Notification permission UX | Not implemented | Android WebView does not expose the full Chrome Web Push product surface; needs app/service-specific native integration |
| WebUSB / WebBluetooth / Web Serial / Web NFC | Not implemented | Provider exposure and native device permission/chooser integrations are not generic |
| WebAuthn / passkeys | Not force-enabled | Website/app association, Digital Asset Links, signing identity and platform Credential Manager path may be required |
| Picture-in-Picture | Native fullscreen only | WebView does not provide universal Chrome-style PiP behavior |
| File input / camera capture | Native file chooser integration | The site must use an HTML file input and provide appropriate accept/capture hints |
| Standard HTTP(S) download | DownloadManager integration | `blob:` and app-specific streaming exports need site-specific transfer code |

## Web Share adapter security model

Stock Android WebView does not expose `navigator.share()` in the same way as Chrome Android. This project adds a narrow adapter only when the active provider supports both `WEB_MESSAGE_LISTENER` and `DOCUMENT_START_SCRIPT`.

- It is registered for the exact HTTPS origin from the build-time `SITE_URL_B64`.
- It rejects messages not originating from the expected main frame and origin.
- It does not expose file access, cookies, arbitrary filesystem paths, arbitrary Android intents or generic native method dispatch.
- It accepts only bounded title/text fields and an absolute HTTP(S) URL.
- The JavaScript side requires transient user activation when `navigator.userActivation` is exposed (and records trusted input events as a fallback on older providers).
- The native handler independently consumes a recent Android `Activity.onUserInteraction()` event, so direct calls to the injected message object cannot open repeat share sheets without an actual app-window interaction.
- The system Android share chooser is opened with `ACTION_SEND` and `text/plain`.
- `navigator.canShare({files:[...]})` returns false; file attachments are not supported.
- If WebView provider features are missing, this optional adapter is skipped and the page still loads normally.

Because a share sheet is an Android activity, the Promise resolves when the chooser has been opened, not after the chosen target confirms a completed upload or message send. This is documented behavior for this adapter, not a claim of full Web Share spec conformance.

## Testing on a real device

Host `tests/web-platform-capability-probe.html` on an HTTPS origin and set that URL as the workflow start URL. The page reports API exposure from the active provider without prompting for sensor permissions, capturing media, registering a service worker, or triggering autoplay. A result marked `Present` only indicates that the API surface exists; it does not prove hardware, permissions, codec licensing, CSP, server headers or runtime operation.

For lazy video, also test the real site and verify:

- The video source is not downloaded before the site's threshold is crossed.
- `IntersectionObserver` callbacks fire while scrolling in the WebView.
- Preview playback starts only for the intended center/visibility threshold.
- Videos leaving the viewport are paused by the site's own logic.
- The site handles `play()` Promise rejection and muted/unmuted transitions.
- An iframe player has the required `allow="autoplay; fullscreen; camera; microphone"` policy as appropriate.
- Fullscreen enter/exit, app background/foreground and Android Back do not leave the UI stuck.

No emulator or physical-device result is inferred from a static source check.
