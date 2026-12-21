package com.tidalgui.player;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.os.SystemClock;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Emulator-only fixture. Never send real account data to the loopback server. */
final class LibraryRefreshSmoke {
    static String verify(Context real) throws Exception {
        Context isolated = new ContextWrapper(real) {
            @Override public Context getApplicationContext() { return this; }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return super.getSharedPreferences("refresh_test_" + name, mode);
            }
        };
        isolated.getSharedPreferences(ServerProfiles.key("media_server"),0).edit().clear().commit();
        String previous = ServerProfiles.origin();
        AtomicInteger full = new AtomicInteger(), checks = new AtomicInteger();
        try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            String loopback = "http://127.0.0.1:" + server.getLocalPort();
            ServerProfiles.activate(loopback);
            AtomicInteger deltas = new AtomicInteger();
            AtomicInteger downloads = new AtomicInteger();
            Thread responder = new Thread(() -> {
                while (!server.isClosed()) {
                    try (Socket socket = server.accept()) {
                        BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                        String request = in.readLine(), header;
                        int length = 0;
                        boolean auth = false, client = false;
                        String range = "";
                        while (!(header = in.readLine()).isEmpty()) {
                            if (header.startsWith("Authorization: ")) auth = true;
                            if (header.startsWith("X-Client-ID: ")) client = true;
                            if (header.startsWith("Range: ")) range = header.substring(7);
                            if (header.startsWith("Content-Length: ")) length = Integer.parseInt(header.substring(16));
                        }
                        while (length-- > 0) in.read();
                        BufferedWriter out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
                        if (request.contains("/api/stream/") || request.startsWith("GET /cdn ")) {
                            int hop = downloads.incrementAndGet();
                            boolean valid = (hop == 3 || hop == 5) ? !auth && !client && request.startsWith("GET /cdn ")
                                    : auth && client && request.contains("raw=1") && request.contains("download=1");
                            valid &= range.equals(hop == 1 ? "" : "bytes=8-");
                            if (hop == 4) valid &= request.contains("renew=1");
                            if (!valid) out.write("HTTP/1.1 400 Invalid\r\nConnection: close\r\n\r\n");
                            else if (hop == 3) out.write("HTTP/1.1 403 Expired\r\nConnection: close\r\n\r\n");
                            else if (hop == 2 || hop == 4) out.write("HTTP/1.1 302 Found\r\nLocation: /cdn\r\nConnection: close\r\n\r\n");
                            else out.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\naudio");
                            out.flush();
                            continue;
                        }
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n");
                        if (request.contains("/api/mobile-library?rev=demo") && checks.incrementAndGet()==1) {
                            out.write("{\"revision\":\"demo\",\"upToDate\":true}");
                        } else if (request.contains("?rev=d1-next&delta=1")) {
                            deltas.incrementAndGet();
                            out.write("{\"delta\": true, \"baseRevision\": \"d1-next\", \"revision\": \"d1-changed\", \"total\": 28558, \"idsHash\": \"977efeb0aa6dce7dcb15a925f96b50bc496ab6dcfee5641cf22bf99b7fc22363\", \"removed\": [-7], \"upserts\": [{\"id\": -4, \"title\": \"改名\", \"cover\": \"/artwork/m/test.jpg?v=new\"}, {\"id\": -30001, \"title\": \"新曲\"}], \"positions\": [3, 5], \"playlistsUnchanged\": true}");
                        } else if (request.contains("?rev=d1-changed&delta=1")) {
                            deltas.incrementAndGet();
                            out.write("{\"delta\": true, \"baseRevision\": \"d1-changed\", \"revision\": \"d1-bad\", \"total\": 28558, \"idsHash\": \"bad\", \"removed\": [-7], \"upserts\": [{\"id\": -4, \"title\": \"改名\", \"cover\": \"/artwork/m/test.jpg?v=new\"}, {\"id\": -30001, \"title\": \"新曲\"}], \"positions\": [3, 5], \"playlistsUnchanged\": true}");
                        } else if (request.contains("/api/mobile-library")) {
                            int generation = full.incrementAndGet();
                            out.write(generation == 2
                                    ? "{\"revision\":\"d1-next\",\"playlists\":{},\"total\":28558,\"idsHash\":\"05b08ed084283961d7f9b37b5b67f7b40b6e02587cf577da6c03b46bf2ef321c\",\"tracks\":["
                                    : "{\"revision\":\"demo\",\"tracks\":[");
                            for (int i=1;i<=28556+generation;i++) {
                                if (i>1) out.write(',');
                                out.write("{\"id\":-"+i+",\"title\":\"歌曲 "+i+"\",\"album\":\"Album "+i/12+"\",\"artist\":\"Artist "+i/60+"\"}");
                            }
                            out.write("]}");
                        } else if (request.contains("/account/bootstrap")) {
                            out.write("{\"authenticated\":true}");
                        } else {
                            out.write("{\"favorites\":[-1],\"playlists\":{\"Demo\":[-2,-2,-3]}}");
                        }
                        out.flush();
                    } catch (IOException e) { if (!server.isClosed()) throw new RuntimeException(e); }
                }
            });
            responder.start();
            LocalLibrary lib = new LocalLibrary(isolated,"refresh_fixture",false);
            CountDownLatch ready = new CountDownLatch(1);
            lib.whenReady(ready::countDown);
            if (!ready.await(30,TimeUnit.SECONDS)) throw new AssertionError("load timeout");
            isolated.getSharedPreferences("tidal",0).edit().putString(ServerProfiles.key("relay_key"),"fixture").commit();
            if (!ServerProfiles.origin().equals("http://127.0.0.1:" + server.getLocalPort())) throw new AssertionError("fixture lost loopback origin");
            for (long offset : new long[]{0,8}) {
                try (okhttp3.Response response = CloudOfflineCache.openDownload(isolated,
                        loopback + "/api/stream/1",offset,false)) {
                    if (!response.isSuccessful() || !"audio".equals(response.body().string()))
                        throw new AssertionError("download headers at hop " + downloads.get());
                }
            }
            if (downloads.get()!=5) throw new AssertionError("unexpected download probe");
            long start = SystemClock.elapsedRealtime();
            MediaServerClient.performSync(isolated,lib,true);
            long middle = SystemClock.elapsedRealtime(), revision = lib.revision();
            MediaServerClient.performSync(isolated,lib,false);
            long end = SystemClock.elapsedRealtime();
            if (lib.size()!=28557 || lib.revision()!=revision || full.get()!=1 || checks.get()!=1
                    || !lib.liked(-1) || lib.playlistSizes().get("Demo")!=2) throw new AssertionError("refresh mismatch");
            if (lib.search("歌曲 2855",null).isEmpty() || lib.search("歌曲 28558",null).size()!=0)
                throw new AssertionError("prefix search");
            MediaServerClient.performSync(isolated,lib,false);
            if (lib.search("歌曲 28558",null).size()!=1) throw new AssertionError("stale search");
            if (lib.size()!=28558 || checks.get()!=2 || full.get()!=2 || lib.revision()==revision)
                throw new AssertionError("modified catalogue was not loaded");
            lib.flushSave();
            File base = isolated.getDatabasePath("refresh_fixture.sqlite3");
            if (!base.isFile()) throw new AssertionError("full sync did not create SQLite");
            try (android.database.sqlite.SQLiteDatabase db = android.database.sqlite.SQLiteDatabase.openDatabase(
                    base.getPath(), null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE)) {
                // Abort if a small patch touches an unaffected track.
                db.execSQL("CREATE TRIGGER guard_unchanged BEFORE DELETE ON tracks WHEN OLD.id=-5 "
                         + "BEGIN SELECT RAISE(ABORT,'unexpected full rewrite'); END");
                db.execSQL("CREATE TRIGGER guard_update BEFORE UPDATE ON tracks WHEN OLD.id=-5 "
                         + "BEGIN SELECT RAISE(ABORT,'unexpected track update'); END");
            }
            TidalClient.Track unchanged = lib.track(-5);
            long dt = SystemClock.elapsedRealtime();
            MediaServerClient.performSync(isolated,lib,false);
            dt = SystemClock.elapsedRealtime()-dt;
            java.util.List<TidalClient.Track> all = lib.search("",null);
            if (lib.size()!=28558 || deltas.get()!=1 || full.get()!=2 || unchanged!=lib.track(-5)
                    || !lib.track(-4).title.equals("改名") || !lib.track(-4).cover.endsWith("?v=new")
                    || all.get(5).id!=-30001 || !lib.search("歌曲 7",null).stream().noneMatch(t -> t.id==-7)
                    || !lib.liked(-1) || lib.playlistSizes().get("Demo")!=2)
                throw new AssertionError("delta mismatch");
            lib.flushSave();
            for (String suffix : new String[]{".json",".bin",".delta",".recovery"}) {
                if (new File(isolated.getFilesDir(), "refresh_fixture" + suffix).exists())
                    throw new AssertionError("unexpected snapshot fallback " + suffix);
            }
            try (android.database.sqlite.SQLiteDatabase db = android.database.sqlite.SQLiteDatabase.openDatabase(
                    base.getPath(), null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE)) {
                db.execSQL("DROP TRIGGER guard_update");
                db.execSQL("DROP TRIGGER guard_unchanged");
            }
            LocalLibrary reloaded = new LocalLibrary(isolated,"refresh_fixture",false);
            CountDownLatch loaded = new CountDownLatch(1);
            reloaded.whenReady(loaded::countDown);
            if (!loaded.await(30,TimeUnit.SECONDS) || !"d1-changed".equals(reloaded.mobileRevision())
                    || !reloaded.track(-4).title.equals("改名")) throw new AssertionError("restart mismatch");
            MediaServerClient.performSync(isolated,reloaded,false);
            if (deltas.get()!=2 || full.get()!=3 || reloaded.size()!=28559)
                throw new AssertionError("bad delta did not trigger a full refresh");
            verifyCancellation(isolated, reloaded);
            return "stalled request cancelled, SQLite delta without rewriting unaffected track, delta="+dt+"ms, edit + add + delete + cover + restart + fallback OK; single GET + redirected renewal + resume OK, search OK, 28557 tracks, full="+(middle-start)+"ms, unchanged="+(end-middle)+"ms, no index rewrite; changed revision loaded 28558 tracks";
        } finally { ServerProfiles.activate(previous); }
    }

    private static void verifyCancellation(Context ctx, LocalLibrary lib) throws Exception {
        try (ServerSocket stalled = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            stalled.setSoTimeout(4000);
            ServerProfiles.activate("http://127.0.0.1:" + stalled.getLocalPort());
            MediaServerClient.State owner = MediaServerClient.state();
            owner.lastPermsRefreshMs = System.currentTimeMillis();
            java.util.concurrent.FutureTask<Boolean> job = new java.util.concurrent.FutureTask<>(() -> {
                try {
                    MediaServerClient.performSync(ctx, lib, false);
                    return false;
                } catch (IOException cancelled) {
                    return owner.leaving;
                }
            });
            Thread request = new Thread(ServerProfiles.scoped(job));
            request.start();
            try (Socket held = stalled.accept()) {
                held.setSoTimeout(3000);
                if (held.getInputStream().read() < 0) throw new AssertionError("missing sync request");
                owner.leave();
                ServerProfiles.activate(ServerProfiles.HOME);
                if (!job.get(2, TimeUnit.SECONDS) || MediaServerClient.state().leaving)
                    throw new AssertionError("sync survived switch or affected new server");
            }
        }
    }
}
