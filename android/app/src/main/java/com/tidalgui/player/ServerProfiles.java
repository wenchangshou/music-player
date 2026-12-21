package com.tidalgui.player;

import android.content.Context;
import android.content.SharedPreferences;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Each player generation has one immutable origin. Stream keeps the original storage names. */
final class ServerProfiles {
    static final String STREAM = BuildConfig.TIDAL_RELAY_ORIGIN.isEmpty()
            ? "https://stream.5ifly.art" : BuildConfig.TIDAL_RELAY_ORIGIN;
    static final String HOME = "http://home.wcs.icu:8880";
    static final class Profile {
        final String origin, suffix;
        final MediaServerClient.State media;
        final CloudAudioRoute.Cache audioCache = new CloudAudioRoute.Cache();
        final CloudOfflineCache.State offline = new CloudOfflineCache.State();
        ListeningLog listening;
        volatile boolean saving;
        volatile StorageLocations audio, classical;

        Profile(String origin) {
            this.origin = origin;
            this.suffix = suffix(origin);
            media = new MediaServerClient.State(origin);
        }

        boolean active() { return this == selected; }

        // Even if a job finishes after A -> B -> A, it must use the original profile's
        // URL, credentials and storage together. Shared pools restore the previous scope.
        Runnable wrap(Runnable job) {
            return () -> {
                Profile previous = bound.get();
                bound.set(this);
                try { job.run(); }
                finally {
                    if (previous == null) bound.remove();
                    else bound.set(previous);
                }
            };
        }
    }

    private static final ThreadLocal<Profile> bound = new ThreadLocal<>();
    private static volatile Profile selected = new Profile(STREAM);

    static Profile current() {
        Profile owner = bound.get();
        return owner == null ? selected : owner;
    }

    static Runnable scoped(Runnable job) { return current().wrap(job); }

    /** Use only on pools whose lifetime is tied to one Activity, service or relay. */
    static java.util.concurrent.ThreadFactory workers() {
        Profile owner = current();
        java.util.concurrent.ThreadFactory factory = java.util.concurrent.Executors.defaultThreadFactory();
        return task -> factory.newThread(owner.wrap(task));
    }

    static String origin() { return current().origin; }

    static void activate(String url) {
        selected = new Profile(url);
        AiProxy.resetOfflineBackoff();
        try {
            LanRemote.clearArtworkCache();
        } catch (Throwable ignored) {
            // Pure JVM unit tests stub android.util.LruCache.
        }
    }

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("server_profiles", Context.MODE_PRIVATE);
    }

    static Map<String,String> list(Context context) {
        Map<String,String> servers = new LinkedHashMap<>();
        servers.put(STREAM, "Stream");
        servers.put(HOME, "Home");
        for (Map.Entry<String,?> item : prefs(context).getAll().entrySet()) {
            if (item.getKey().startsWith("name:"))
                servers.put(item.getKey().substring(5), String.valueOf(item.getValue()));
        }
        return servers;
    }

    static String label(Context context) {
        return list(context).get(origin());
    }

    static void init(Context context) {
        String current = prefs(context).getString("selected", STREAM);
        if (!list(context).containsKey(current)) current = STREAM;
        activate(current);
    }

    static String suffix(String origin) {
        if (STREAM.equals(origin)) return "";
        if (HOME.equals(origin)) return "_home";
        return "_" + java.util.UUID.nameUUIDFromBytes(origin.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    static String key(String original) { return original + current().suffix; }

    static String normalize(String value) {
        String raw = value.trim();
        URI uri = URI.create(raw.contains("://") ? raw : "https://" + raw);
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getQuery() != null
                || uri.getFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535
                || !(uri.getPath().isEmpty() || "/".equals(uri.getPath())))
            throw new IllegalArgumentException("请输入服务器根地址，不要包含路径或账号");
        String base = uri.getScheme().toLowerCase(Locale.ROOT) + "://" + uri.getRawAuthority().toLowerCase(Locale.ROOT);
        if (!base.startsWith("https://") && !HOME.equals(base))
            throw new IllegalArgumentException("自定义服务器请使用 HTTPS");
        return base.endsWith(":443") ? base.substring(0, base.length()-4) : base;
    }
}
