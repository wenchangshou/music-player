package com.tidalgui.player;

import java.io.IOException;
import java.net.ProtocolException;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import okhttp3.Call;
import okhttp3.Headers;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/** One route per MediaItem, with a small memory cache owned by its server profile. */
final class CloudAudioRoute implements Interceptor {
    private static final long REUSE_MS = 120_000;
    private static final long LARGE_SEEK = 1024 * 1024;
    private final Request server;
    private final Cache cache;
    private final long generation;
    private final Key key;
    private volatile boolean direct;
    private volatile boolean ready;

    private static final class Key {
        final HttpUrl url;
        final Headers headers;
        final String revision;

        Key(Request request, String revision) {
            url = request.url().newBuilder().removeAllQueryParameters("renew").build();
            headers = request.headers();
            this.revision = revision;
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Key)) return false;
            Key that = (Key) other;
            return url.equals(that.url) && headers.equals(that.headers) && Objects.equals(revision, that.revision);
        }

        @Override public int hashCode() {
            return Objects.hash(url, headers, revision);
        }
    }

    private static final class Entry {
        final HttpUrl cdn;
        final long created;
        final long expires;
        volatile AudioPrefix prefix;

        Entry(HttpUrl cdn, long now, int maxAgeSeconds) {
            this.cdn = cdn;
            created = now;
            long deadline = now + REUSE_MS;
            if (maxAgeSeconds >= 0) deadline = Math.min(deadline, now + maxAgeSeconds * 1000L);
            // Signed cloud drive links can have less time left than the server's
            // redirect cache. Leave a margin and never extend the TTL on seek.
            if (cdn != null) {
                for (String name : new String[]{"expires", "Expires", "expiry", "exp", "e", "t"}) {
                    String value = cdn.queryParameter(name);
                    if (value == null || !value.matches("[0-9]{10}([0-9]{3})?")) continue;
                    long timestamp = Long.parseLong(value) * (value.length() == 10 ? 1000 : 1);
                    deadline = Math.min(deadline, timestamp - 15_000);
                }
            }
            expires = deadline;
        }

        boolean valid(long now) {
            return now >= created && now < expires;
        }
    }

    static final class Cache {
        // At most 1 MiB of audio per profile. No credentials, URLs or audio on disk.
        private final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>(4, .75f, true);
        private final LongSupplier clock;
        private volatile long generation;
        private Call prefetch;
        private Key lastPrefetch;
        private long lastPrefetchAt;

        Cache() { this(System::currentTimeMillis); }

        Cache(LongSupplier clock) { this.clock = clock; }

        synchronized void cancelPrefetch() {
            if (prefetch != null) prefetch.cancel();
            prefetch = null;
        }

        synchronized void clear() {
            generation++;
            entries.clear();
            lastPrefetch = null;
            cancelPrefetch();
        }

        synchronized Entry get(CloudAudioRoute route) {
            return generation == route.generation ? entries.get(route.key) : null;
        }

        synchronized void remove(CloudAudioRoute route, Entry stale) {
            if (stale != null && get(route) == stale) entries.remove(route.key);
        }

        synchronized void put(CloudAudioRoute route, Entry entry) {
            if (generation != route.generation || !entry.valid(clock.getAsLong())) return;
            entries.put(route.key, entry);
            if (entries.size() > 4) entries.remove(entries.keySet().iterator().next());
        }
    }

    CloudAudioRoute(Request server) { this(server, new Cache()); }

    CloudAudioRoute(Request server, Cache cache) { this(server, cache, ""); }

    CloudAudioRoute(Request server, Cache cache, String revision) {
        this.server = server;
        this.cache = cache;
        generation = cache.generation;
        key = new Key(server, revision);
        if ("1".equals(server.url().queryParameter("renew"))) cache.remove(this, cache.get(this));
    }

    OkHttpClient client(OkHttpClient shared) {
        OkHttpClient.Builder builder = shared.newBuilder().followRedirects(false).followSslRedirects(false);
        builder.interceptors().add(0, this);
        return builder.build();
    }

    /** Called on the queue worker. An ignored Range never downloads the whole song. */
    void prefetch(OkHttpClient shared) {
        Call call;
        synchronized (cache) {
            if (cache.generation != generation || cache.prefetch != null) return;
            long now = cache.clock.getAsLong();
            // A non-seekable transcode, small file or 429 should not trigger a
            // fresh prefetch on every queue timer tick. Playback bypasses this.
            if (key.equals(cache.lastPrefetch) && now >= cache.lastPrefetchAt
                    && now - cache.lastPrefetchAt < 60_000) return;
            Entry entry = cache.get(this);
            if (entry != null && entry.valid(now) && entry.prefix != null) return;
            call = client(shared).newCall(server.newBuilder().header("Range", AudioPrefix.RANGE).build());
            call.timeout().timeout(12, TimeUnit.SECONDS);
            cache.prefetch = call;
        }
        try (Response response = call.execute()) {
            Entry entry = cache.get(this);
            if (entry == null || !response.request().url().equals(entry.cdn == null ? server.url() : entry.cdn)) return;
            AudioPrefix prefix = AudioPrefix.prefetch(response);
            synchronized (cache) {
                if (prefix != null && cache.prefetch == call && !call.isCanceled()) entry.prefix = prefix;
            }
        } catch (IOException ignored) {
            // Background warming must never affect playback error/backoff state.
        } finally {
            synchronized (cache) {
                if (cache.prefetch == call) {
                    cache.prefetch = null;
                    cache.lastPrefetch = key;
                    cache.lastPrefetchAt = cache.clock.getAsLong();
                }
            }
        }
    }

    boolean isDirect() {
        return direct;
    }

    void markReady() {
        ready = true;
    }

    // Startup failures need visible app-level backoff. After the first READY,
    // let Media3 keep its buffer and retry transient errors even across seeks.
    boolean retryInPlayer(int status) {
        return ready && status != 503 && (status < 400 || status >= 500);
    }

    boolean renewDirectLink(int status) {
        return isDirect() && (status == 401 || status == 403 || status == 410);
    }

    @Override public Response intercept(Chain chain) throws IOException {
        Request input = chain.request();
        if (!server.url().equals(input.url())) throw new IOException("播放地址已变化");
        String range = input.header("Range");
        Entry entry = cache.get(this);
        HttpUrl origin = server.url();
        if (entry != null && !entry.valid(cache.clock.getAsLong())) {
            if (entry.cdn != null) origin = withFlag(origin, "renew");
            cache.remove(this, entry);
            entry = null;
        }
        AudioPrefix prefix = entry != null && range == null ? entry.prefix : null;
        HttpUrl cdn = entry == null ? null : entry.cdn;
        Response response;
        try {
            response = fetch(chain, origin, cdn, prefix == null ? range : "bytes=" + AudioPrefix.SIZE + "-");
        } catch (IOException failure) {
            if (!chain.call().isCanceled()) cache.remove(this, entry);
            throw failure;
        }
        if (cdn != null && renewDirectLink(response.code())) {
            // Only a reused direct URL gets one transparent renewal. Keep the
            // original Range, and surface real account denials from the origin.
            response.close();
            cache.remove(this, entry);
            entry = null;
            prefix = null;
            response = fetch(chain, withFlag(origin, "renew"), null, range);
        }
        if (direct && largeSeek(range) && (response.code() == 200 || wrongOffset(response, range))) {
            // Avoid discarding gigabytes from a CDN that ignored Range or
            // feeding Media3 bytes at an incorrect byte offset.
            response.close();
            cache.remove(this, entry);
            entry = null;
            response = fetch(chain, withFlag(origin, "proxy"), null, range);
        }
        if (wrongOffset(response, range)) {
            response.close();
            cache.remove(this, entry);
            throw new ProtocolException("音频分段起点错误");
        }
        if (prefix != null) {
            HttpUrl expected = cdn == null ? origin : cdn;
            if (cache.get(this) == entry && expected.equals(response.request().url())) {
                Response joined = prefix.prepend(response);
                if (joined != null) return joined;
            }
            entry.prefix = null;
            if (response.code() == 206 || response.code() == 416) {
                response.close();
                response = fetch(chain, origin, cache.get(this) == entry ? cdn : null, null);
            }
            // A 200 already contains the whole file. Never prepend twice.
        }
        if (!response.isSuccessful() || !AudioPrefix.cacheable(response) || chain.call().isCanceled()) {
            cache.remove(this, entry);
            return response;
        }
        HttpUrl target = direct ? response.request().url() : null;
        if (entry == null || !Objects.equals(target, entry.cdn)) {
            entry = new Entry(target, cache.clock.getAsLong(), response.cacheControl().maxAgeSeconds());
            cache.put(this, entry);
        }
        if (range != null) return response;
        Entry saved = entry;
        return AudioPrefix.capture(response, start -> saved.prefix = start);
    }

    private static boolean wrongOffset(Response response, String range) {
        if (response.code() != 206 || range == null) return false;
        String content = response.header("Content-Range");
        if (content == null || !content.regionMatches(true, 0, "bytes ", 0, 6)) return false;
        long expected = offset(range);
        return expected >= 0 && offset(content) != expected;
    }

    private static boolean largeSeek(String range) {
        return range != null && range.startsWith("bytes=") && offset(range) >= LARGE_SEEK;
    }

    private static long offset(String range) {
        int end = range.indexOf('-', 6);
        if (end <= 6) return -1;
        try {
            return Long.parseLong(range.substring(6, end));
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static HttpUrl withFlag(HttpUrl url, String flag) {
        return url.newBuilder().setQueryParameter(flag, "1").build();
    }

    private Response fetch(Chain chain, HttpUrl origin, HttpUrl cdn, String range) throws IOException {
        for (int hop = 0; hop <= 10; hop++) {
            direct = cdn != null;
            // Never forward the account token or device ID to a redirect, even
            // a relative one. Only the User-Agent and playback range travel.
            Request.Builder outgoing = cdn != null ? new Request.Builder().url(cdn)
                    : server.newBuilder().url(origin);
            if (cdn != null && server.header("User-Agent") != null) outgoing.header("User-Agent", server.header("User-Agent"));
            outgoing.header("Accept-Encoding", "identity");
            if (range != null) outgoing.header("Range", range);
            Response response = chain.proceed(outgoing.build());
            if (!response.isRedirect()) return response;
            try (Response redirect = response) {
                String location = redirect.header("Location");
                cdn = location == null ? null : redirect.request().url().resolve(location);
                if (cdn == null) throw new ProtocolException("媒体服务返回无效跳转地址");
            }
        }
        throw new ProtocolException("媒体服务跳转次数过多");
    }
}
