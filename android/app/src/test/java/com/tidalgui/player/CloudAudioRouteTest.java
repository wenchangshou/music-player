package com.tidalgui.player;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.List;

import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.Test;
import static org.junit.Assert.*;

public class CloudAudioRouteTest {
    private final Request server = new Request.Builder().url("https://server.example/api/stream/42?q=3")
            .header("User-Agent", "Player")
            .header("Authorization", "Bearer test")
            .header("X-Client-ID", "test-client")
            .build();
    private final CloudAudioRoute route = new CloudAudioRoute(server);
    private final List<Request> sent = new ArrayList<>();

    private OkHttpClient client(int status, String... redirects) {
        return route.client(new OkHttpClient()).newBuilder().addInterceptor(chain -> {
            sent.add(chain.request());
            Response.Builder response = new Response.Builder().protocol(Protocol.HTTP_1_1)
                    .message("test").request(chain.request())
                    .body(ResponseBody.create("audio", null));
            if (sent.size() <= redirects.length) {
                return response.code(302).header("Location", redirects[sent.size() - 1]).build();
            }
            return response.code(status).build();
        }).build();
    }

    private Response load(OkHttpClient client, String range) throws IOException {
        Request.Builder input = new Request.Builder().url(server.url());
        if (range != null) input.header("Range", range);
        return client.newCall(input.build()).execute();
    }

    @Test public void homeAndProxyGetAudioInOneRequestAndKeepAuthOnSeek() throws IOException {
        OkHttpClient client = client(200);
        try (Response first = load(client, null)) {
            assertEquals("audio", first.body().string());
        }
        assertEquals(1, sent.size());
        assertNull(sent.get(0).header("Range"));
        try (Response seek = load(client, "bytes=123-")) {
            assertEquals("bytes=123-", seek.request().header("Range"));
        }
        assertEquals(2, sent.size());
        for (Request r : sent) assertEquals("Bearer test", r.header("Authorization"));
        assertFalse(route.isDirect());
    }

    @Test public void directAudioKeepsRangeAndSeeksWithoutAnotherServerRequest() throws IOException {
        OkHttpClient client = client(206, "/relay", "https://cdn.example/audio");
        try (Response first = load(client, "bytes=1-50")) {
            assertEquals(206, first.code());
        }
        assertTrue(route.isDirect());
        assertEquals("Bearer test", sent.get(0).header("Authorization"));
        try (Response seek = load(client, "bytes=200-")) {
            assertEquals("https://cdn.example/audio", seek.request().url().toString());
        }
        assertEquals(4, sent.size());
        for (int i = 1; i < sent.size(); i++) {
            Request r = sent.get(i);
            assertNull(r.header("Authorization"));
            assertNull(r.header("X-Client-ID"));
            assertEquals("Player", r.header("User-Agent"));
            assertEquals(i == 3 ? "bytes=200-" : "bytes=1-50", r.header("Range"));
        }
    }

    @Test public void distinguishesServerDenialFromExpiredSignedUrl() throws IOException {
        try (Response denied = load(client(403), null)) {
            assertEquals(403, denied.code());
            assertFalse(route.isDirect());
        }
        sent.clear();
        try (Response expired = load(client(403, "https://cdn.example/audio"), null)) {
            assertEquals(403, expired.code());
            assertTrue(route.isDirect());
        }
    }

    @Test public void initialTimeoutUsesAppBackoffButPlaybackKeepsItsBuffer() {
        assertFalse(route.retryInPlayer(0));
        assertFalse(route.retryInPlayer(502));
        route.markReady();
        assertTrue(route.retryInPlayer(0));
        assertTrue(route.retryInPlayer(502));
        assertFalse(route.retryInPlayer(401));
        assertFalse(route.retryInPlayer(403));
        assertFalse(route.retryInPlayer(429));
        assertFalse(route.retryInPlayer(503));
    }

    private static Response.Builder reply(Request request, int code, byte[] audio) {
        return new Response.Builder().protocol(Protocol.HTTP_1_1).message("audio").request(request)
                .code(code).body(ResponseBody.create(audio, null));
    }

    private static Response redirect(Request request, String link) {
        return reply(request, 302, new byte[0]).header("Location", link).build();
    }

    private OkHttpClient mock(Interceptor server) {
        return new OkHttpClient.Builder().addInterceptor(chain -> {
            sent.add(chain.request());
            return server.intercept(chain);
        }).build();
    }

    @Test public void expiredLinkOnSeekRenewsOnlyTheDirectRoute() throws IOException {
        assertFalse(route.renewDirectLink(403));
        OkHttpClient client = route.client(mock(chain -> {
            Request r = chain.request();
            switch (sent.size()) {
                case 1: return redirect(r, "https://cdn.example/first");
                case 3: return reply(r, 403, new byte[0]).build();
                case 4: return redirect(r, "https://cdn.example/new");
                default: return reply(r, 206, new byte[1]).build();
            }
        }));
        try (Response first = load(client, null)) {
            assertEquals(206, first.code());
            assertTrue(route.renewDirectLink(403));
            assertTrue(route.renewDirectLink(401));
            assertTrue(route.renewDirectLink(410));
            assertFalse(route.renewDirectLink(429));
        }
        route.markReady();
        String range = "bytes=5000000000-";
        try (Response seek = load(client, range)) {
            assertEquals(206, seek.code());
            assertEquals("https://cdn.example/new", seek.request().url().toString());
        }
        assertEquals(5, sent.size());
        assertEquals("1", sent.get(3).url().queryParameter("renew"));
        assertEquals("Bearer test", sent.get(3).header("Authorization"));
        for (int i = 2; i <= 4; i++) {
            assertEquals(range, sent.get(i).header("Range"));
            if (i == 3) continue;
            assertNull(sent.get(i).header("Authorization"));
            assertNull(sent.get(i).header("X-Client-ID"));
        }
    }

    @Test public void renewalDenialIsNotAnotherDirectLinkError() throws IOException {
        try (Response first = load(client(206, "https://cdn.example/first"), null)) {
            assertTrue(route.isDirect());
        }
        try (Response seek = load(client(403), "bytes=128-")) {
            assertEquals("1", seek.request().url().queryParameter("renew"));
            assertEquals(403, seek.code());
            assertFalse(route.isDirect());
            assertFalse(route.retryInPlayer(403));
            assertFalse(route.renewDirectLink(403));
        }
        assertEquals(4, sent.size());
    }

    @Test public void largeSeekFallsBackToAuthenticatedOriginOnlyWhenCdnIgnoresRange() throws IOException {
        String range = "bytes=5000000000-5000000002";
        OkHttpClient client = route.client(mock(chain -> {
            Request r = chain.request();
            if (sent.size() == 1) return redirect(r, "https://cdn.example/first");
            if (sent.size() == 2) return reply(r, 200, new byte[100]).build();
            return reply(r, 206, new byte[3]).header("Content-Range", "bytes 5000000000-5000000002/5000000050").build();
        }));
        try (Response response = load(client, range)) {
            assertEquals(206, response.code());
            assertEquals(3, response.body().contentLength());
        }
        assertEquals(3, sent.size());
        for (Request r : sent) assertEquals(range, r.header("Range"));
        assertNull(sent.get(1).header("Authorization"));
        assertEquals("1", sent.get(2).url().queryParameter("proxy"));
        assertEquals("Bearer test", sent.get(2).header("Authorization"));
        assertFalse(route.isDirect());
    }

    private static final int SIZE = AudioPrefix.SIZE;
    private static final byte[] MUSIC = new byte[SIZE + 129];
    static {
        for (int i = 0; i < MUSIC.length; i++) MUSIC[i] = (byte) (i % 197);
    }

    private static Response bytes(Request request, String etag) {
        String range = request.header("Range");
        if (range == null) return reply(request, 200, MUSIC).header("Accept-Ranges", "bytes")
                .header("ETag", etag).build();
        int start = range.equals(AudioPrefix.RANGE) ? 0 : SIZE;
        int end = start == 0 ? SIZE : MUSIC.length;
        return reply(request, 206, Arrays.copyOfRange(MUSIC, start, end))
                .header("Content-Range", "bytes " + start + "-" + (end - 1) + "/" + MUSIC.length)
                .header("ETag", etag).build();
    }

    private void play(OkHttpClient client) throws IOException {
        try (Response response = load(client, null)) {
            assertEquals(200, response.code());
            assertNull(response.header("Content-Range"));
            assertEquals(MUSIC.length, response.body().contentLength());
            assertArrayEquals(MUSIC, response.body().bytes());
        }
    }

    @Test public void homeFirstGetStreamsImmediatelyAndReplayUsesConsumedPrefix() throws IOException {
        CloudAudioRoute.Cache cache = new CloudAudioRoute.Cache();
        OkHttpClient shared = mock(chain -> bytes(chain.request(), "1"));
        play(new CloudAudioRoute(server, cache).client(shared));
        assertEquals(1, sent.size());
        assertNull(sent.get(0).header("Range"));
        play(new CloudAudioRoute(server, cache).client(shared));
        assertEquals(2, sent.size());
        assertEquals("bytes=" + SIZE + "-", sent.get(1).header("Range"));
        assertEquals("Bearer test", sent.get(1).header("Authorization"));
    }

    @Test public void coldPlayClosedBeforeConsumingPrefixIsNotCached() throws IOException {
        CloudAudioRoute.Cache cache = new CloudAudioRoute.Cache();
        OkHttpClient shared = mock(chain -> bytes(chain.request(), "1"));
        try (Response response = load(new CloudAudioRoute(server, cache).client(shared), null)) {
            response.body().source().readByte();
        }
        play(new CloudAudioRoute(server, cache).client(shared));
        assertNull(sent.get(1).header("Range"));
    }

    @Test public void prefetchAndReplayReuseDirectLinkAndPrefixWithoutSharingCredentials() throws IOException {
        CloudAudioRoute.Cache cache = new CloudAudioRoute.Cache();
        OkHttpClient shared = mock(chain -> {
            Request r = chain.request();
            return sent.size() == 1 ? redirect(r, "https://cdn.example/audio") : bytes(r, "abc");
        });
        new CloudAudioRoute(server, cache).prefetch(shared);
        new CloudAudioRoute(server, cache).prefetch(shared);
        assertEquals(2, sent.size());
        play(new CloudAudioRoute(server, cache).client(shared));
        assertEquals(3, sent.size());
        assertEquals(AudioPrefix.RANGE, sent.get(0).header("Range"));
        assertEquals(AudioPrefix.RANGE, sent.get(1).header("Range"));
        assertEquals("bytes=" + SIZE + "-", sent.get(2).header("Range"));
        assertEquals("cdn.example", sent.get(2).url().host());
        for (Request r : sent.subList(1, 3)) {
            assertNull(r.header("Authorization"));
            assertNull(r.header("X-Client-ID"));
        }
    }

    @Test public void ignoredRangeUsesWholeResponseAndNeverDuplicatesPrefix() throws IOException {
        CloudAudioRoute.Cache cache = new CloudAudioRoute.Cache();
        OkHttpClient shared = mock(chain -> sent.size() == 1 ? bytes(chain.request(), "1")
                : reply(chain.request(), 200, MUSIC).build());
        new CloudAudioRoute(server, cache).prefetch(shared);
        play(new CloudAudioRoute(server, cache).client(shared));
        assertEquals(2, sent.size());
        assertEquals("bytes=" + SIZE + "-", sent.get(1).header("Range"));
        play(new CloudAudioRoute(server, cache).client(shared));
        assertNull(sent.get(2).header("Range"));
    }

    @Test public void changedOrInvalidTailFallsBackToUnrangedGet() throws IOException {
        for (int scenario = 0; scenario < 4; scenario++) {
            int which = scenario;
            sent.clear();
            CloudAudioRoute.Cache cache = new CloudAudioRoute.Cache();
            OkHttpClient shared = mock(chain -> {
                Request r = chain.request();
                if (sent.size() == 2) {
                    if (which == 0) return bytes(r, "changed");
                    if (which == 1) return reply(r, 416, new byte[0]).build();
                    if (which == 2) return bytes(r, "1").newBuilder().header("Content-Range", "bytes 0-128/129").build();
                    return bytes(r, "1").newBuilder().header("Content-Range", "bytes " + SIZE + "-262272/999999").build();
                }
                return bytes(r, "1");
            });
            new CloudAudioRoute(server, cache).prefetch(shared);
            play(new CloudAudioRoute(server, cache).client(shared));
            assertEquals(3, sent.size());
            assertNull(sent.get(2).header("Range"));
        }
    }

    @Test public void isolationByProfileVersionHostQualityAndAuthHeaders() throws IOException {
        OkHttpClient shared = mock(chain -> {
            Request r = chain.request();
            if (sent.size() == 1) return redirect(r, "https://cdn.example/first");
            return bytes(r, "1");
        });
        for (int i = 0; i < 7; i++) {
            sent.clear();
            CloudAudioRoute.Cache cache = new CloudAudioRoute.Cache();
            new CloudAudioRoute(server, cache, "v1").prefetch(shared);
            Request.Builder b = server.newBuilder();
            if (i == 2) b.header("Authorization", "Bearer rotated");
            if (i == 3) b.header("User-Agent", "Other player");
            if (i == 4) b.header("X-Client-ID", "other-client");
            if (i == 5) b.url(server.url().newBuilder().host("home.example").build());
            if (i == 6) b.url(server.url().newBuilder().setQueryParameter("q", "1").build());
            Request request = b.build();
            CloudAudioRoute other = new CloudAudioRoute(request, i == 0 ? new CloudAudioRoute.Cache() : cache,
                    i == 1 ? "v2" : "v1");
            try (Response response = other.client(shared).newCall(request).execute()) {
                assertEquals(request.url(), response.request().url());
                assertNull(response.request().header("Range"));
            }
        }
    }

    @Test public void aBadSeekResponseCannotFeedWrongOffsetIntoPlayer() throws IOException {
        OkHttpClient shared = mock(chain -> reply(chain.request(), 206, new byte[64])
                .header("Content-Range", "bytes 0-63/10000").build());
        assertThrows(java.net.ProtocolException.class, () -> load(route.client(shared), "bytes=123-"));
        assertEquals(1, sent.size());
    }

    @Test public void ignoredOrDeniedPrefetchIsThrottledAndDoesNotDelayRealPlay() throws IOException {
        for (int status : new int[]{200, 403, 429}) {
            sent.clear();
            CloudAudioRoute.Cache cache = new CloudAudioRoute.Cache();
            OkHttpClient shared = mock(chain -> sent.size() == 1
                    ? reply(chain.request(), status, MUSIC).build() : bytes(chain.request(), "1"));
            for (int i = 0; i < 4; i++) new CloudAudioRoute(server, cache).prefetch(shared);
            assertEquals(1, sent.size());
            play(new CloudAudioRoute(server, cache).client(shared));
            assertNull(sent.get(1).header("Range"));
        }
    }

    @Test public void noStoreResponsesDoNotPopulateAudioOrLinkCache() throws IOException {
        CloudAudioRoute.Cache cache = new CloudAudioRoute.Cache();
        OkHttpClient shared = mock(chain -> sent.size() == 1 ? redirect(chain.request(), "https://cdn.example/a")
                : bytes(chain.request(), "1").newBuilder().header("Cache-Control", "private, no-store").build());
        play(new CloudAudioRoute(server, cache).client(shared));
        play(new CloudAudioRoute(server, cache).client(shared));
        assertEquals(3, sent.size());
        assertEquals(server.url(), sent.get(2).url());
        assertNull(sent.get(2).header("Range"));
    }

    @Test public void atMostFourEntriesRemainAndNoneSurviveTwoMinutes() throws IOException {
        AtomicLong now = new AtomicLong(1800000000000L);
        CloudAudioRoute.Cache cache = new CloudAudioRoute.Cache(now::get);
        OkHttpClient shared = mock(chain -> bytes(chain.request(), "1"));
        for (int i = 1; i <= 5; i++) play(new CloudAudioRoute(server, cache, "v" + i).client(shared));
        play(new CloudAudioRoute(server, cache, "v2").client(shared));
        assertEquals("bytes=" + SIZE + "-", sent.get(5).header("Range"));
        play(new CloudAudioRoute(server, cache, "v1").client(shared));
        assertNull(sent.get(6).header("Range"));
        now.addAndGet(120_000);
        play(new CloudAudioRoute(server, cache, "v2").client(shared));
        assertNull(sent.get(7).header("Range"));
    }

    @Test public void clearPreventsStalePlaybackAndLateResponseFromRepopulating() throws IOException {
        CloudAudioRoute.Cache cache = new CloudAudioRoute.Cache();
        CloudAudioRoute previous = new CloudAudioRoute(server, cache);
        OkHttpClient shared = mock(chain -> {
            if (sent.size() == 1) return redirect(chain.request(), "https://cdn.example/first");
            if (sent.size() == 2) cache.clear();
            return bytes(chain.request(), "1");
        });
        play(previous.client(shared));
        play(new CloudAudioRoute(server, cache).client(shared));
        assertEquals(server.url(), sent.get(2).url());
        assertNull(sent.get(2).header("Range"));
        cache.clear();
        play(previous.client(shared));
        play(new CloudAudioRoute(server, cache).client(shared));
        assertNull(sent.get(4).header("Range"));
    }

    @Test public void signedDeadlineIsNotExtendedBySuccessfulReplay() throws IOException {
        AtomicLong now = new AtomicLong(1800000000000L);
        CloudAudioRoute.Cache cache = new CloudAudioRoute.Cache(now::get);
        OkHttpClient shared = mock(chain -> {
            if (sent.size() == 1) return redirect(chain.request(), "https://cdn.example/first?t=1800000045");
            return bytes(chain.request(), "1");
        });
        play(new CloudAudioRoute(server, cache).client(shared));
        now.addAndGet(20_000);
        play(new CloudAudioRoute(server, cache).client(shared));
        assertEquals("cdn.example", sent.get(2).url().host());
        now.addAndGet(11_000);
        play(new CloudAudioRoute(server, cache).client(shared));
        assertEquals("server.example", sent.get(3).url().host());
        assertEquals("1", sent.get(3).url().queryParameter("renew"));
        assertNull(sent.get(3).header("Range"));
    }

    @Test public void cancelPrefetchLeavesNoPartialBytes() throws Exception {
        CloudAudioRoute.Cache cache = new CloudAudioRoute.Cache();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        OkHttpClient shared = mock(chain -> {
            started.countDown();
            try {
                if (!done.await(3, TimeUnit.SECONDS)) throw new IOException("timeout");
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            return bytes(chain.request(), "1");
        });
        Thread worker = new Thread(() -> new CloudAudioRoute(server, cache).prefetch(shared));
        worker.start();
        assertTrue(started.await(3, TimeUnit.SECONDS));
        cache.cancelPrefetch();
        done.countDown();
        worker.join(3000);
        assertFalse(worker.isAlive());
        play(new CloudAudioRoute(server, cache).client(shared));
        assertNull(sent.get(1).header("Range"));
    }
}
