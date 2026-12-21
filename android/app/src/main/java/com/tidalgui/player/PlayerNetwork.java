package com.tidalgui.player;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public final class PlayerNetwork extends Application {
    private static final String PREFS = "player_network";
    private static final String ENDPOINT = "proxy_endpoint";
    private static final String ENABLED = "proxy_enabled";

    static final String SCOPE_TIDAL = "tidal";
    static final String SCOPE_QOBUZ = "qobuz";
    static final String SCOPE_NETEASE = "netease";
    static final String SCOPE_LYRICS = "lyrics";
    static final String SCOPE_OTHER = "other";

    private static volatile String RELAY_HOST = extractHost(ServerProfiles.origin());

    static void serverChanged() { RELAY_HOST = extractHost(ServerProfiles.origin()); }

    private static volatile Proxy configuredProxy;
    private static volatile boolean scopeTidal = true;
    private static volatile boolean scopeQobuz = true;
    private static volatile boolean scopeNetease = false;
    private static volatile boolean scopeLyrics = false;
    private static volatile boolean scopeOther = false;
    private static final ThreadLocal<Boolean> DOWNLOAD_PROXY = new ThreadLocal<>();

    @Override public void onCreate() {
        super.onCreate();
        ServerProfiles.init(this);
        RELAY_HOST = extractHost(ServerProfiles.origin());
        configuredProxy = enabled(this) ? parse(endpoint(this)) : null;
        scopeTidal = scopeEnabled(this, SCOPE_TIDAL);
        scopeQobuz = scopeEnabled(this, SCOPE_QOBUZ);
        scopeNetease = scopeEnabled(this, SCOPE_NETEASE);
        scopeLyrics = scopeEnabled(this, SCOPE_LYRICS);
        scopeOther = scopeEnabled(this, SCOPE_OTHER);
        ProxySelector.setDefault(new RoutingSelector(ProxySelector.getDefault()));
    }

    static String endpoint(Context context) {
        return context.getSharedPreferences(PREFS, MODE_PRIVATE).getString(ENDPOINT, "");
    }

    static boolean enabled(Context context) {
        return context.getSharedPreferences(PREFS, MODE_PRIVATE)
                .getBoolean(ENABLED, !endpoint(context).isEmpty());
    }

    static boolean scopeEnabled(Context context, String scope) {
        SharedPreferences sp = context.getSharedPreferences(PREFS, MODE_PRIVATE);
        String key = "proxy_scope_" + scope;
        if (sp.contains(key)) return sp.getBoolean(key, defaultForScope(scope));
        // Migrate legacy download-only checkboxes seamlessly.
        if (SCOPE_TIDAL.equals(scope) && sp.contains("download_proxy_TIDAL")) {
            return sp.getBoolean("download_proxy_TIDAL", true);
        }
        if (SCOPE_QOBUZ.equals(scope) && sp.contains("download_proxy_Qobuz")) {
            return sp.getBoolean("download_proxy_Qobuz", true);
        }
        return defaultForScope(scope);
    }

    static boolean defaultForScope(String scope) {
        return SCOPE_TIDAL.equals(scope) || SCOPE_QOBUZ.equals(scope);
    }

    static String scopeSummary(Context context) {
        List<String> names = new ArrayList<>();
        if (scopeEnabled(context, SCOPE_TIDAL)) names.add("TIDAL");
        if (scopeEnabled(context, SCOPE_QOBUZ)) names.add("Qobuz");
        if (scopeEnabled(context, SCOPE_NETEASE)) names.add("网易云");
        if (scopeEnabled(context, SCOPE_LYRICS)) names.add("歌词");
        if (scopeEnabled(context, SCOPE_OTHER)) names.add("AI/其他");
        if (names.isEmpty()) return "未勾选范围（全部直连）";
        if (names.size() == 1) return "仅 " + names.get(0);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) sb.append(" · ");
            sb.append(names.get(i));
        }
        return sb.toString();
    }

    static boolean setEnabled(Context context, boolean enabled) {
        return save(context, endpoint(context), enabled,
                scopeEnabled(context, SCOPE_TIDAL),
                scopeEnabled(context, SCOPE_QOBUZ),
                scopeEnabled(context, SCOPE_NETEASE),
                scopeEnabled(context, SCOPE_LYRICS),
                scopeEnabled(context, SCOPE_OTHER));
    }

    static boolean downloadProxyEnabled(Context context, String source) {
        if ("TIDAL".equalsIgnoreCase(source)) return scopeEnabled(context, SCOPE_TIDAL);
        if ("Qobuz".equalsIgnoreCase(source)) return scopeEnabled(context, SCOPE_QOBUZ);
        if ("Netease".equalsIgnoreCase(source) || "网易云".equals(source)) return scopeEnabled(context, SCOPE_NETEASE);
        return scopeEnabled(context, SCOPE_OTHER);
    }

    static void download(String source, Runnable action) {
        Boolean previous = DOWNLOAD_PROXY.get();
        boolean allow;
        if ("TIDAL".equalsIgnoreCase(source)) allow = scopeTidal;
        else if ("Qobuz".equalsIgnoreCase(source)) allow = scopeQobuz;
        else if ("Netease".equalsIgnoreCase(source) || "网易云".equals(source)) allow = scopeNetease;
        else allow = scopeOther;
        DOWNLOAD_PROXY.set(allow);
        try {
            action.run();
        } finally {
            if (previous == null) DOWNLOAD_PROXY.remove();
            else DOWNLOAD_PROXY.set(previous);
        }
    }

    static java.net.URLConnection open(java.net.URL url) throws IOException {
        Proxy proxy = configuredProxy;
        if (proxy == null) return url.openConnection();
        boolean useProxy = shouldUseProxyForHost(
                url.getHost(), DOWNLOAD_PROXY.get(),
                scopeTidal, scopeQobuz, scopeNetease, scopeLyrics, scopeOther);
        return url.openConnection(useProxy ? proxy : Proxy.NO_PROXY);
    }

    static boolean save(Context context, String endpoint, boolean enabled, boolean tidal, boolean qobuz) {
        return save(context, endpoint, enabled, tidal, qobuz,
                scopeEnabled(context, SCOPE_NETEASE),
                scopeEnabled(context, SCOPE_LYRICS),
                scopeEnabled(context, SCOPE_OTHER));
    }

    static boolean save(Context context, String endpoint, boolean enabled,
                        boolean tidal, boolean qobuz, boolean netease, boolean lyrics, boolean other) {
        String value = endpoint.trim();
        Proxy proxy = parse(value);
        if (enabled && proxy == null) throw new IllegalArgumentException("Proxy address is required");
        if (!context.getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(ENDPOINT, value)
                .putBoolean(ENABLED, enabled)
                .putBoolean("proxy_scope_" + SCOPE_TIDAL, tidal)
                .putBoolean("proxy_scope_" + SCOPE_QOBUZ, qobuz)
                .putBoolean("proxy_scope_" + SCOPE_NETEASE, netease)
                .putBoolean("proxy_scope_" + SCOPE_LYRICS, lyrics)
                .putBoolean("proxy_scope_" + SCOPE_OTHER, other)
                .putBoolean("download_proxy_TIDAL", tidal)
                .putBoolean("download_proxy_Qobuz", qobuz)
                .commit()) {
            return false;
        }
        configuredProxy = enabled ? proxy : null;
        scopeTidal = tidal;
        scopeQobuz = qobuz;
        scopeNetease = netease;
        scopeLyrics = lyrics;
        scopeOther = other;
        return true;
    }

    static Proxy parse(String input) {
        if (input.isEmpty()) return null;
        URI uri = URI.create(input);
        String scheme = uri.getScheme();
        Proxy.Type type;
        if ("http".equalsIgnoreCase(scheme)) type = Proxy.Type.HTTP;
        else if ("socks5".equalsIgnoreCase(scheme)) type = Proxy.Type.SOCKS;
        else throw new IllegalArgumentException("Unsupported proxy scheme");
        if (uri.getHost() == null || uri.getPort() < 1 || uri.getPort() > 65535
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || (!uri.getRawPath().isEmpty() && !"/".equals(uri.getRawPath()))) {
            throw new IllegalArgumentException("Invalid proxy address");
        }
        return new Proxy(type, InetSocketAddress.createUnresolved(uri.getHost(), uri.getPort()));
    }

    /** Classifies a remote hostname into one of the configurable proxy scopes. */
    static String classifyHost(String host) {
        if (host == null) return SCOPE_OTHER;
        String h = host.toLowerCase(Locale.ROOT);
        if (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        if (h.equals("tidal.com") || h.endsWith(".tidal.com")
                || h.equals("tidalhifi.com") || h.endsWith(".tidalhifi.com")) {
            return SCOPE_TIDAL;
        }
        if (h.equals("qobuz.com") || h.endsWith(".qobuz.com") || h.contains("qobuz")) {
            return SCOPE_QOBUZ;
        }
        if (h.equals("163.com") || h.endsWith(".163.com")
                || h.equals("126.net") || h.endsWith(".126.net")
                || h.equals("126.com") || h.endsWith(".126.com")
                || h.equals("netease.com") || h.endsWith(".netease.com")) {
            return SCOPE_NETEASE;
        }
        if (h.equals("lrclib.net") || h.endsWith(".lrclib.net")) {
            return SCOPE_LYRICS;
        }
        return SCOPE_OTHER;
    }

    static boolean isRelayHost(String host) {
        return host != null && !RELAY_HOST.isEmpty() && RELAY_HOST.equalsIgnoreCase(host);
    }

    static boolean shouldUseProxyForHost(String host, Boolean downloadOverride,
                                         boolean tidal, boolean qobuz, boolean netease,
                                         boolean lyrics, boolean other) {
        if (host == null || host.isEmpty()) return false;
        if (isLanHost(host) || MediaServerClient.isDirectHost(host) || isRelayHost(host)) return false;
        if (Boolean.FALSE.equals(downloadOverride)) return false;
        String scope = classifyHost(host);
        if (SCOPE_TIDAL.equals(scope)) return tidal;
        if (SCOPE_QOBUZ.equals(scope)) return qobuz;
        if (SCOPE_NETEASE.equals(scope)) return netease;
        if (SCOPE_LYRICS.equals(scope)) return lyrics;
        return other;
    }

    private static String extractHost(String origin) {
        if (origin == null || origin.trim().isEmpty()) return "";
        try {
            String host = URI.create(origin.trim()).getHost();
            return host == null ? "" : host.toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    static boolean isLanHost(String host) {
        String name = host.toLowerCase(Locale.ROOT);
        if (name.endsWith(".")) name = name.substring(0, name.length() - 1);
        if (name.endsWith(".local") || name.endsWith(".lan") || name.endsWith(".home.arpa")) return true;
        if (name.indexOf('.') < 0 && name.indexOf(':') < 0) return true;
        if (name.indexOf(':') < 0 && !name.matches("[0-9]+(?:\\.[0-9]+){3}")) return false;
        try {
            InetAddress address = InetAddress.getByName(name);
            byte[] bytes = address.getAddress();
            return address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                    || address.isSiteLocalAddress() || (bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc);
        } catch (IOException invalidLiteral) {
            return false;
        }
    }

    private static final class RoutingSelector extends ProxySelector {
        private final ProxySelector system;

        RoutingSelector(ProxySelector system) {
            this.system = system;
        }

        @Override public List<Proxy> select(URI uri) {
            String host = uri.getHost();
            String scheme = uri.getScheme();
            Proxy proxy = configuredProxy;
            if (proxy != null && host != null
                    && ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
                boolean useProxy = shouldUseProxyForHost(
                        host, DOWNLOAD_PROXY.get(),
                        scopeTidal, scopeQobuz, scopeNetease, scopeLyrics, scopeOther);
                return Collections.singletonList(useProxy ? proxy : Proxy.NO_PROXY);
            }
            return system == null ? Collections.singletonList(Proxy.NO_PROXY) : system.select(uri);
        }

        @Override public void connectFailed(URI uri, SocketAddress address, IOException failure) {
            if (configuredProxy == null && system != null) system.connectFailed(uri, address, failure);
        }
    }
}
