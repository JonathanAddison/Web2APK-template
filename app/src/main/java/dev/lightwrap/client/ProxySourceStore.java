package dev.lightwrap.client;

import android.content.SharedPreferences;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Persistent user-editable catalog of public proxy-list endpoints. */
public final class ProxySourceStore {
    private static final String KEY = "proxy_sources_v2";

    public static final class Source {
        public final String id;
        public final String name;
        public final String url;
        public final boolean enabled;

        public Source(String id, String name, String url, boolean enabled) {
            this.id = id;
            this.name = name;
            this.url = url;
            this.enabled = enabled;
        }

        public Source withEnabled(boolean value) {
            return new Source(id, name, url, value);
        }

        public Source withValues(String newName, String newUrl) {
            return new Source(id, newName, newUrl, enabled);
        }
    }

    private ProxySourceStore() { }

    public static List<Source> load(SharedPreferences preferences) {
        String encoded = preferences.getString(KEY, null);
        if (TextUtils.isEmpty(encoded)) {
            List<Source> defaults = defaults();
            save(preferences, defaults);
            return defaults;
        }
        try {
            JSONArray array = new JSONArray(encoded);
            List<Source> result = new ArrayList<>();
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null) continue;
                String id = item.optString("id", "");
                String name = item.optString("name", "").trim();
                String url = item.optString("url", "").trim();
                if (id.isEmpty() || name.isEmpty() || !isValidSourceUrl(url)) continue;
                result.add(new Source(id, name, url, item.optBoolean("enabled", true)));
            }
            return result;
        } catch (Exception ignored) {
            List<Source> defaults = defaults();
            save(preferences, defaults);
            return defaults;
        }
    }

    public static void save(SharedPreferences preferences, List<Source> sources) {
        JSONArray array = new JSONArray();
        for (Source source : sources) {
            JSONObject item = new JSONObject();
            try {
                item.put("id", source.id);
                item.put("name", source.name);
                item.put("url", source.url);
                item.put("enabled", source.enabled);
                array.put(item);
            } catch (Exception ignored) { }
        }
        preferences.edit().putString(KEY, array.toString()).apply();
    }

    public static Source create(String name, String url) {
        return new Source(UUID.randomUUID().toString(), name.trim(), url.trim(), true);
    }

    public static boolean isValidSourceUrl(String value) {
        try {
            URI uri = URI.create(value);
            return "https".equalsIgnoreCase(uri.getScheme())
                    && uri.getHost() != null
                    && uri.getUserInfo() == null
                    && uri.getFragment() == null;
        } catch (RuntimeException error) {
            return false;
        }
    }

    public static List<Source> defaults() {
        List<Source> result = new ArrayList<>();
        result.add(new Source(
                "builtin-proxyscrape",
                "ProxyScrape · HTTPS-capable HTTP",
                "https://cdn.jsdelivr.net/gh/proxyscrape/free-proxy-list@main/proxies/protocols/https/data.json",
                true
        ));
        result.add(new Source(
                "builtin-monosans",
                "monosans · hourly rechecked HTTP",
                "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/http.txt",
                true
        ));
        result.add(new Source(
                "builtin-thespeedx",
                "TheSpeedX · HTTP community list",
                "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/http.txt",
                true
        ));
        return result;
    }
}
