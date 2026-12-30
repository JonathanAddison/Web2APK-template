package dev.lightwrap.client;

import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Discovers HTTP CONNECT proxies from ProxyScrape's public HTTPS-capable shard,
 * then verifies each candidate with a real HTTPS request through that proxy.
 *
 * The source's country/latency values are metadata, not proof of reachability.
 * Only candidates that return HTTP 200 from the HTTPS verification endpoint
 * are delivered to the UI.
 */
public final class ProxyDiscovery implements AutoCloseable {
    private static final String CATALOG_URL =
            "https://cdn.jsdelivr.net/gh/proxyscrape/free-proxy-list@main/proxies/protocols/https/data.json";
    private static final String VERIFY_URL = "https://api.ipify.org?format=json";
    private static final int MAX_CATALOG_BYTES = 2 * 1024 * 1024;
    private static final int MAX_CANDIDATES = 120;
    private static final int MAX_RESULTS = 30;
    private static final int CONNECT_TIMEOUT_MS = 4500;
    private static final int READ_TIMEOUT_MS = 4500;

    public interface Callback {
        void onComplete(List<ProxyEntry> working, String error);
    }

    public static final class ProxyEntry {
        public final String ip;
        public final int port;
        public final String country;
        public final String countryCode;
        public final double sourceLatencyMs;
        public final long verifiedLatencyMs;
        public final String exitIp;

        ProxyEntry(String ip, int port, String country, String countryCode,
                   double sourceLatencyMs, long verifiedLatencyMs, String exitIp) {
            this.ip = ip;
            this.port = port;
            this.country = country;
            this.countryCode = countryCode;
            this.sourceLatencyMs = sourceLatencyMs;
            this.verifiedLatencyMs = verifiedLatencyMs;
            this.exitIp = exitIp;
        }

        public String endpoint() {
            return "http://" + ip + ":" + port;
        }

        public String displayName() {
            String location = TextUtils.isEmpty(country) ? "کشور نامشخص" : country;
            if (!TextUtils.isEmpty(countryCode)) location += " (" + countryCode + ")";
            return location + " — " + ip + ":" + port
                    + " — " + verifiedLatencyMs + " ms";
        }
    }

    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final ExecutorService coordinator = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    public void start(Callback callback) {
        coordinator.execute(() -> {
            List<ProxyEntry> working = new ArrayList<>();
            String error = null;
            ExecutorService workers = Executors.newFixedThreadPool(8);
            try {
                List<ProxyCandidate> candidates = fetchCandidates();
                if (candidates.isEmpty()) {
                    throw new IllegalStateException("فهرست پراکسی از منبع دریافت نشد.");
                }

                List<Future<ProxyEntry>> futures = new ArrayList<>();
                for (ProxyCandidate candidate : candidates) {
                    if (cancelled.get()) break;
                    futures.add(workers.submit(() -> verify(candidate)));
                }

                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(48);
                for (Future<ProxyEntry> future : futures) {
                    if (cancelled.get() || System.nanoTime() >= deadline) break;
                    try {
                        ProxyEntry result = future.get(
                                Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                        if (result != null) {
                            working.add(result);
                            if (working.size() >= MAX_RESULTS) break;
                        }
                    } catch (Exception ignored) {
                        // A failed, timed-out, or malformed proxy is not listed as working.
                    }
                }
                working.sort(Comparator.comparingLong(p -> p.verifiedLatencyMs));
            } catch (Exception e) {
                error = e.getMessage() == null ? "خطا در دریافت یا آزمایش پراکسی‌ها." : e.getMessage();
            } finally {
                workers.shutdownNow();
            }

            final List<ProxyEntry> result = working;
            final String failure = error;
            if (!cancelled.get()) {
                mainHandler.post(() -> callback.onComplete(result, failure));
            }
        });
    }

    private List<ProxyCandidate> fetchCandidates() throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(CATALOG_URL).openConnection();
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(10000);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("User-Agent", "Web2APK-ProxyDiscovery/1.0");
        try {
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IllegalStateException("منبع فهرست پراکسی HTTP " + status + " برگرداند.");
            }
            int declaredLength = connection.getContentLength();
            if (declaredLength > MAX_CATALOG_BYTES) {
                throw new IllegalStateException("فهرست پراکسی بیش از حد بزرگ است.");
            }
            byte[] bytes = readBounded(connection.getInputStream(), MAX_CATALOG_BYTES);
            JSONArray array = new JSONArray(new String(bytes, StandardCharsets.UTF_8));
            List<ProxyCandidate> candidates = new ArrayList<>();
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null || !"http".equalsIgnoreCase(item.optString("protocol"))) continue;
                if (!item.optBoolean("ssl", false)) continue;
                String ip = item.optString("ip", "");
                int port = item.optInt("port", -1);
                if (!isValidIpLiteral(ip) || port < 1 || port > 65535) continue;
                candidates.add(new ProxyCandidate(
                        ip, port,
                        item.optString("country", ""),
                        item.optString("country_code", ""),
                        item.optDouble("latency_ms", Double.MAX_VALUE)
                ));
            }
            candidates.sort(Comparator.comparingDouble(p -> p.sourceLatencyMs));
            if (candidates.size() > MAX_CANDIDATES) {
                return new ArrayList<>(candidates.subList(0, MAX_CANDIDATES));
            }
            return candidates;
        } finally {
            connection.disconnect();
        }
    }

    private ProxyEntry verify(ProxyCandidate candidate) {
        if (cancelled.get()) return null;
        HttpURLConnection connection = null;
        long started = System.nanoTime();
        try {
            Proxy proxy = new Proxy(Proxy.Type.HTTP,
                    new InetSocketAddress(candidate.ip, candidate.port));
            connection = (HttpURLConnection) new URL(VERIFY_URL).openConnection(proxy);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Cache-Control", "no-cache");
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) return null;
            byte[] body = readBounded(connection.getInputStream(), 512);
            JSONObject json = new JSONObject(new String(body, StandardCharsets.UTF_8));
            String exitIp = json.optString("ip", "");
            if (!isValidIpLiteral(exitIp)) return null;
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            return new ProxyEntry(candidate.ip, candidate.port, candidate.country,
                    candidate.countryCode, candidate.sourceLatencyMs, elapsed, exitIp);
        } catch (Exception ignored) {
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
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

    private static boolean isValidIpLiteral(String value) {
        if (TextUtils.isEmpty(value) || value.length() > 45) return false;
        // Reject hostnames and malformed IPv4 literals before opening sockets.
        if (value.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) {
            String[] octets = value.split("\\.");
            for (String octet : octets) {
                try {
                    int number = Integer.parseInt(octet);
                    if (number < 0 || number > 255) return false;
                } catch (NumberFormatException ignored) {
                    return false;
                }
            }
            return true;
        }
        if (!value.contains(":") || !value.matches("[0-9a-fA-F:]+")) return false;
        try {
            return java.net.InetAddress.getByName(value) instanceof java.net.Inet6Address;
        } catch (Exception ignored) {
            return false;
        }
    }

    @Override
    public void close() {
        cancelled.set(true);
        coordinator.shutdownNow();
    }

    private static final class ProxyCandidate {
        final String ip;
        final int port;
        final String country;
        final String countryCode;
        final double sourceLatencyMs;

        ProxyCandidate(String ip, int port, String country, String countryCode,
                       double sourceLatencyMs) {
            this.ip = ip;
            this.port = port;
            this.country = country;
            this.countryCode = countryCode;
            this.sourceLatencyMs = sourceLatencyMs;
        }
    }
}
