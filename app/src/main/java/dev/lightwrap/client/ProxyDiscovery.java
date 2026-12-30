package dev.lightwrap.client;

import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Bounded, cancellable discovery with per-candidate live test events. */
public final class ProxyDiscovery implements AutoCloseable {
    private static final String VERIFY_URL = "https://api.ipify.org?format=json";
    private static final int MAX_SOURCE_BYTES = 5 * 1024 * 1024;
    private static final int MAX_PER_SOURCE = 70;
    private static final int MAX_TOTAL_CANDIDATES = 180;
    private static final int MAX_RESULTS = 60;
    private static final int CONNECT_TIMEOUT_MS = 4500;
    private static final int READ_TIMEOUT_MS = 4500;

    public interface Callback {
        void onEvent(Event event);
        void onComplete(List<ProxyEntry> working, String error);
    }

    public static final class ProxyEntry {
        public final String ip;
        public final int port;
        public final String country;
        public final String countryCode;
        public final long verifiedLatencyMs;
        public final String exitIp;
        public final String sourceName;

        ProxyEntry(String ip, int port, String country, String countryCode,
                   long verifiedLatencyMs, String exitIp, String sourceName) {
            this.ip = ip;
            this.port = port;
            this.country = country;
            this.countryCode = countryCode;
            this.verifiedLatencyMs = verifiedLatencyMs;
            this.exitIp = exitIp;
            this.sourceName = sourceName;
        }

        public String endpoint() {
            String host = ip.contains(":") ? "[" + ip + "]" : ip;
            return "http://" + host + ":" + port;
        }

        public String displayName() {
            String location = TextUtils.isEmpty(country) ? "کشور نامشخص" : country;
            if (!TextUtils.isEmpty(countryCode)) location += " (" + countryCode + ")";
            String host = ip.contains(":") ? "[" + ip + "]" : ip;
            return location + " · " + verifiedLatencyMs + " ms · " + host + ":" + port;
        }
    }

    public static final class Event {
        public static final String SOURCE_START = "source_start";
        public static final String SOURCE_DONE = "source_done";
        public static final String TEST_START = "test_start";
        public static final String TEST_DONE = "test_done";
        public static final String INFO = "info";

        public final String type;
        public final String message;
        public final int tested;
        public final int passed;
        public final int failed;
        public final int total;
        public final ProxyEntry result;

        Event(String type, String message, int tested, int passed, int failed,
              int total, ProxyEntry result) {
            this.type = type;
            this.message = message;
            this.tested = tested;
            this.passed = passed;
            this.failed = failed;
            this.total = total;
            this.result = result;
        }
    }

    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final ExecutorService coordinator = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    public void start(List<ProxySourceStore.Source> sources, Callback callback) {
        coordinator.execute(() -> runScan(sources, callback));
    }

    private void runScan(List<ProxySourceStore.Source> sources, Callback callback) {
        List<Candidate> candidates = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        List<String> sourceErrors = new ArrayList<>();
        String error = null;
        int tested = 0;
        int passed = 0;
        int failed = 0;

        try {
            List<ProxySourceStore.Source> enabledSources = new ArrayList<>();
            for (ProxySourceStore.Source source : sources) {
                if (source.enabled) enabledSources.add(source);
            }
            if (enabledSources.isEmpty()) {
                throw new IllegalStateException("هیچ منبع فعالی وجود ندارد.");
            }

            for (ProxySourceStore.Source source : enabledSources) {
                if (cancelled.get()) break;
                emit(callback, new Event(Event.SOURCE_START,
                        "دریافت: " + source.name, 0, 0, 0, 0, null));
                try {
                    List<Candidate> fromSource = fetchCandidates(source);
                    int added = 0;
                    for (Candidate candidate : fromSource) {
                        String key = candidate.host.toLowerCase(java.util.Locale.ROOT)
                                + ":" + candidate.port;
                        if (seen.add(key)) {
                            candidates.add(candidate);
                            added++;
                            if (added >= MAX_PER_SOURCE
                                    || candidates.size() >= MAX_TOTAL_CANDIDATES) break;
                        }
                    }
                    emit(callback, new Event(Event.SOURCE_DONE,
                            source.name + " · " + fromSource.size() + " مورد خوانده شد، "
                                    + added + " مورد جدید به صف آزمایش رفت.",
                            0, 0, 0, candidates.size(), null));
                } catch (Exception sourceError) {
                    String message = source.name + ": " + safeMessage(sourceError);
                    sourceErrors.add(message);
                    emit(callback, new Event(Event.INFO, "خطای منبع: " + message,
                            0, 0, 0, candidates.size(), null));
                }
                if (candidates.size() >= MAX_TOTAL_CANDIDATES) break;
            }

            if (cancelled.get()) return;
            if (candidates.isEmpty()) {
                throw new IllegalStateException(sourceErrors.isEmpty()
                        ? "از منابع فعال پراکسی قابل آزمایشی دریافت نشد."
                        : "دریافت منابع ناموفق بود: " + String.join(" | ", sourceErrors));
            }

            final int total = candidates.size();
            emit(callback, new Event(Event.INFO,
                    "آزمایش HTTPS شروع شد · " + total + " کاندیدا · حداکثر ۸ اتصال هم‌زمان",
                    0, 0, 0, total, null));

            ExecutorService workers = Executors.newFixedThreadPool(8);
            try {
                CompletionService<TestResult> completion = new ExecutorCompletionService<>(workers);
                for (Candidate candidate : candidates) {
                    if (cancelled.get()) break;
                    emit(callback, new Event(Event.TEST_START,
                            "در حال آزمایش " + candidate.host + ":" + candidate.port
                                    + " · " + candidate.sourceName,
                            tested, passed, failed, total, null));
                    completion.submit(() -> verify(candidate));
                }

                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(75);
                int completed = 0;
                while (completed < total && !cancelled.get()
                        && System.nanoTime() < deadline) {
                    Future<TestResult> future = completion.poll(250, TimeUnit.MILLISECONDS);
                    if (future == null) continue;
                    completed++;
                    tested++;
                    TestResult result;
                    try {
                        result = future.get();
                    } catch (Exception taskError) {
                        result = TestResult.failure("خطای داخلی آزمایش");
                    }

                    if (result.entry != null) {
                        passed++;
                        emit(callback, new Event(Event.TEST_DONE,
                                "✓ فعال · " + result.entry.ip + ":" + result.entry.port
                                        + " · " + result.entry.verifiedLatencyMs + " ms",
                                tested, passed, failed, total, result.entry));
                    } else {
                        failed++;
                        emit(callback, new Event(Event.TEST_DONE,
                                "× ناموفق · " + result.host + ":" + result.port
                                        + " · " + result.reason,
                                tested, passed, failed, total, null));
                    }
                }
                if (!cancelled.get() && tested < total) {
                    emit(callback, new Event(Event.INFO,
                            "مهلت اسکن تمام شد؛ " + (total - tested) + " مورد در صف/در حال اجرا باقی ماند.",
                            tested, passed, failed, total, null));
                }
            } finally {
                workers.shutdownNow();
            }
        } catch (Exception scanError) {
            error = safeMessage(scanError);
        }

        if (!cancelled.get()) {
            List<ProxyEntry> result = new ArrayList<>();
            // Successful entries are also accumulated from a thread-safe scan result list below.
            synchronized (successfulEntries) {
                result.addAll(successfulEntries);
                successfulEntries.clear();
            }
            result.sort(Comparator.comparingLong(p -> p.verifiedLatencyMs));
            if (result.size() > MAX_RESULTS) {
                result = new ArrayList<>(result.subList(0, MAX_RESULTS));
            }
            final List<ProxyEntry> finalResult = result;
            final String finalError = error;
            final int finalTested = tested;
            final int finalPassed = passed;
            final int finalFailed = failed;
            mainHandler.post(() -> {
                callback.onEvent(new Event(Event.INFO,
                        "پایان اسکن · تست‌شده: " + finalTested + " · فعال: "
                                + finalPassed + " · ناموفق: " + finalFailed,
                        finalTested, finalPassed, finalFailed, finalTested, null));
                callback.onComplete(finalResult, finalError);
            });
        }
    }

    private final List<ProxyEntry> successfulEntries =
            java.util.Collections.synchronizedList(new ArrayList<>());

    private void emit(Callback callback, Event event) {
        if (cancelled.get()) return;
        mainHandler.post(() -> {
            if (!cancelled.get()) callback.onEvent(event);
        });
    }

    private List<Candidate> fetchCandidates(ProxySourceStore.Source source) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(source.url).openConnection();
        connection.setConnectTimeout(9000);
        connection.setReadTimeout(14000);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("Accept", "application/json,text/plain,*/*");
        connection.setRequestProperty("User-Agent", "Web2APK-ProxyManager/2.0");
        try {
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IllegalStateException("HTTP " + status);
            }
            int declaredLength = connection.getContentLength();
            if (declaredLength > MAX_SOURCE_BYTES) {
                throw new IllegalStateException("پاسخ منبع بیش از ۵ مگابایت است.");
            }
            byte[] bytes = readBounded(connection.getInputStream(), MAX_SOURCE_BYTES);
            String body = new String(bytes, StandardCharsets.UTF_8).trim();
            List<Candidate> result = body.startsWith("[") || body.startsWith("{")
                    ? parseJson(body, source.name)
                    : parseText(body, source.name);
            if (result.isEmpty()) throw new IllegalStateException("هیچ پراکسی HTTP قابل‌استفاده‌ای در قالب منبع پیدا نشد.");
            return result;
        } finally {
            connection.disconnect();
        }
    }

    private List<Candidate> parseJson(String body, String sourceName) throws Exception {
        JSONArray array;
        if (body.startsWith("[")) {
            array = new JSONArray(body);
        } else {
            JSONObject root = new JSONObject(body);
            array = root.optJSONArray("proxies");
            if (array == null) array = root.optJSONArray("data");
            if (array == null) throw new IllegalStateException("ساختار JSON ناشناخته است؛ انتظار آرایه پراکسی‌ها می‌رفت.");
        }

        List<Candidate> result = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.optJSONObject(i);
            if (item == null) continue;
            String protocol = item.optString("protocol", "http").toLowerCase(java.util.Locale.ROOT);
            if (!"http".equals(protocol) && !"https".equals(protocol)) continue;

            String host = firstNonEmpty(item.optString("ip", ""), item.optString("host", ""));
            int port = item.optInt("port", -1);
            if (!isValidHost(host) || port < 1 || port > 65535) continue;

            String country = item.optString("country", "");
            String countryCode = item.optString("country_code", "");
            JSONObject geo = item.optJSONObject("geolocation");
            if (geo != null) {
                JSONObject countryObject = geo.optJSONObject("country");
                if (countryObject != null) {
                    if (TextUtils.isEmpty(countryCode)) countryCode = countryObject.optString("iso_code", "");
                    JSONObject names = countryObject.optJSONObject("names");
                    if (TextUtils.isEmpty(country) && names != null) country = names.optString("en", "");
                }
            }
            result.add(new Candidate(host, port, country, countryCode, sourceName));
        }
        return result;
    }

    private List<Candidate> parseText(String body, String sourceName) {
        List<Candidate> result = new ArrayList<>();
        String[] lines = body.split("\\r?\\n");
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue;
            if (line.startsWith("http://")) line = line.substring(7);
            else if (line.startsWith("https://")) line = line.substring(8);
            if (line.contains("@") || line.contains("/") || line.contains("?")) continue;
            int colon = line.lastIndexOf(':');
            if (colon <= 0 || colon == line.length() - 1) continue;
            String host = line.substring(0, colon).trim();
            try {
                int port = Integer.parseInt(line.substring(colon + 1).trim());
                if (isValidHost(host) && port > 0 && port <= 65535) {
                    result.add(new Candidate(host, port, "", "", sourceName));
                }
            } catch (NumberFormatException ignored) { }
        }
        return result;
    }

    private TestResult verify(Candidate candidate) {
        if (cancelled.get()) return TestResult.failure(candidate.host, candidate.port, "لغو شد");
        HttpURLConnection connection = null;
        long started = System.nanoTime();
        try {
            Proxy proxy = new Proxy(Proxy.Type.HTTP,
                    new InetSocketAddress(candidate.host, candidate.port));
            connection = (HttpURLConnection) new URL(VERIFY_URL).openConnection(proxy);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Cache-Control", "no-cache");
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                return TestResult.failure(candidate.host, candidate.port, "HTTP " + status);
            }
            byte[] body = readBounded(connection.getInputStream(), 512);
            JSONObject json = new JSONObject(new String(body, StandardCharsets.UTF_8));
            String exitIp = json.optString("ip", "");
            if (!isValidHost(exitIp)) {
                return TestResult.failure(candidate.host, candidate.port, "پاسخ Exit IP معتبر نبود");
            }
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            ProxyEntry entry = new ProxyEntry(candidate.host, candidate.port,
                    candidate.country, candidate.countryCode, elapsed, exitIp, candidate.sourceName);
            successfulEntries.add(entry);
            return TestResult.success(entry);
        } catch (java.net.SocketTimeoutException timeout) {
            return TestResult.failure(candidate.host, candidate.port, "Timeout");
        } catch (javax.net.ssl.SSLException tls) {
            return TestResult.failure(candidate.host, candidate.port, "TLS: " + shortClass(tls));
        } catch (Exception error) {
            return TestResult.failure(candidate.host, candidate.port, shortClass(error));
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static String firstNonEmpty(String first, String second) {
        return TextUtils.isEmpty(first) ? second : first;
    }

    private static boolean isValidHost(String value) {
        if (TextUtils.isEmpty(value) || value.length() > 253 || value.contains(" ")
                || value.startsWith(".") || value.endsWith(".")) return false;
        if (value.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) {
            String[] octets = value.split("\\.");
            for (String octet : octets) {
                try {
                    int number = Integer.parseInt(octet);
                    if (number < 0 || number > 255) return false;
                } catch (NumberFormatException ignored) { return false; }
            }
            return true;
        }
        if (value.contains(":") && value.matches("[0-9a-fA-F:]+")) {
            try {
                return InetAddress.getByName(value) instanceof java.net.Inet6Address;
            } catch (Exception ignored) { return false; }
        }
        return value.matches("(?i)[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?");
    }

    private static byte[] readBounded(InputStream input, int limit) throws Exception {
        try (InputStream in = input; java.io.ByteArrayOutputStream out =
                new java.io.ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int total = 0;
            int count;
            while ((count = in.read(buffer)) != -1) {
                total += count;
                if (total > limit) throw new IllegalStateException("پاسخ منبع بیش از حد بزرگ است.");
                out.write(buffer, 0, count);
            }
            return out.toByteArray();
        }
    }

    private static String safeMessage(Exception error) {
        return error.getMessage() == null ? shortClass(error) : error.getMessage();
    }

    private static String shortClass(Exception error) {
        String name = error.getClass().getSimpleName();
        return TextUtils.isEmpty(name) ? "خطای اتصال" : name;
    }

    @Override
    public void close() {
        cancelled.set(true);
        coordinator.shutdownNow();
        synchronized (successfulEntries) {
            successfulEntries.clear();
        }
    }

    private static final class Candidate {
        final String host;
        final int port;
        final String country;
        final String countryCode;
        final String sourceName;

        Candidate(String host, int port, String country, String countryCode, String sourceName) {
            this.host = host;
            this.port = port;
            this.country = country;
            this.countryCode = countryCode;
            this.sourceName = sourceName;
        }
    }

    private static final class TestResult {
        final ProxyEntry entry;
        final String host;
        final int port;
        final String reason;

        private TestResult(ProxyEntry entry, String host, int port, String reason) {
            this.entry = entry;
            this.host = host;
            this.port = port;
            this.reason = reason;
        }

        static TestResult success(ProxyEntry entry) {
            return new TestResult(entry, entry.ip, entry.port, "");
        }

        static TestResult failure(String host, int port, String reason) {
            return new TestResult(null, host, port, reason);
        }

        static TestResult failure(String reason) {
            return new TestResult(null, "unknown", -1, reason);
        }
    }
}
