package com.tidalgui.player;

import android.app.Application;
import android.content.Context;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public final class PlayerNetwork extends Application {
    private static final String PREFS = "player_network";
    private static final String ENDPOINT = "proxy_endpoint";
    private static final String ENABLED = "proxy_enabled";
    private static volatile Proxy configuredProxy;
    private static volatile boolean tidalDownloads = true;
    private static volatile boolean qobuzDownloads = true;
    private static final ThreadLocal<Boolean> DOWNLOAD_PROXY = new ThreadLocal<>();

    @Override public void onCreate() {
        super.onCreate();
        configuredProxy = enabled(this) ? parse(endpoint(this)) : null;
        tidalDownloads = downloadProxyEnabled(this, "TIDAL");
        qobuzDownloads = downloadProxyEnabled(this, "Qobuz");
        ProxySelector.setDefault(new RoutingSelector(ProxySelector.getDefault()));
    }

    static String endpoint(Context context) {
        return context.getSharedPreferences(PREFS, MODE_PRIVATE).getString(ENDPOINT, "");
    }

    static boolean enabled(Context context) {
        return context.getSharedPreferences(PREFS, MODE_PRIVATE)
                .getBoolean(ENABLED, !endpoint(context).isEmpty());
    }

    static boolean setEnabled(Context context, boolean enabled) {
        return save(context, endpoint(context), enabled,
                downloadProxyEnabled(context, "TIDAL"), downloadProxyEnabled(context, "Qobuz"));
    }

    static boolean downloadProxyEnabled(Context context, String source) {
        return context.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("download_proxy_" + source, true);
    }

    static void download(String source, Runnable action) {
        Boolean previous = DOWNLOAD_PROXY.get();
        DOWNLOAD_PROXY.set(!("TIDAL".equals(source) && !tidalDownloads
                || "Qobuz".equals(source) && !qobuzDownloads));
        try {
            action.run();
        } finally {
            if (previous == null) DOWNLOAD_PROXY.remove();
            else DOWNLOAD_PROXY.set(previous);
        }
    }

    static java.net.URLConnection open(java.net.URL url) throws IOException {
        Boolean downloadProxy = DOWNLOAD_PROXY.get();
        Proxy proxy = configuredProxy;
        if (downloadProxy == null || proxy == null) return url.openConnection();
        return url.openConnection(downloadProxy && !isLanHost(url.getHost()) && !MediaServerClient.isDirectHost(url.getHost()) ? proxy : Proxy.NO_PROXY);
    }

    static boolean save(Context context, String endpoint, boolean enabled, boolean tidal, boolean qobuz) {
        String value = endpoint.trim();
        Proxy proxy = parse(value);
        if (enabled && proxy == null) throw new IllegalArgumentException("Proxy address is required");
        if (!context.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(ENDPOINT, value)
                .putBoolean(ENABLED, enabled)
                .putBoolean("download_proxy_TIDAL", tidal).putBoolean("download_proxy_Qobuz", qobuz).commit()) {
            return false;
        }
        configuredProxy = enabled ? proxy : null;
        tidalDownloads = tidal;
        qobuzDownloads = qobuz;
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
                return Collections.singletonList(isLanHost(host) || MediaServerClient.isDirectHost(host) || Boolean.FALSE.equals(DOWNLOAD_PROXY.get()) ? Proxy.NO_PROXY : proxy);
            }
            return system == null ? Collections.singletonList(Proxy.NO_PROXY) : system.select(uri);
        }

        @Override public void connectFailed(URI uri, SocketAddress address, IOException failure) {
            if (configuredProxy == null && system != null) system.connectFailed(uri, address, failure);
        }
    }
}
