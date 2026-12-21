package com.tidalgui.player;

import android.app.Instrumentation;
import android.net.Uri;
import android.os.SystemClock;
import androidx.media3.common.MediaItem;
import androidx.media3.common.util.UnstableApi;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;

/** Run PlaybackSmoke with "-e scenario pure-local" on a fresh test installation. */
@UnstableApi
final class PureLocalPlaybackSmoke {
    private final Instrumentation instrumentation;
    private final PlaybackService service;
    private final DownloadTasks downloads;
    private final List<DownloadTasks.Job> fixtures = new ArrayList<>();

    PureLocalPlaybackSmoke(Instrumentation instrumentation, PlaybackService service) {
        this.instrumentation = instrumentation;
        this.service = service;
        downloads = DownloadTasks.get(service);
    }

    void verify(Uri file) throws Exception {
        boolean originallyLocal = main(() -> {
            require(service.queue.isEmpty() && service.history.isEmpty() && downloads.snapshot().isEmpty()
                    && service.player.getMediaItemCount() == 0,
                    "Run the pure-local scenario on a fresh test installation");
            return PureLocal.on(service);
        });
        boolean autoDj = main(() -> service.autoDj);
        boolean shuffle = main(() -> service.shuffle);
        TidalClient.Track online = track(10101, null);
        TidalClient.Track a = track(-10102, file);
        Uri missingFile = file.buildUpon().appendPath("missing.wav").build();
        TidalClient.Track missingLocal = track(-10103, missingFile);
        TidalClient.Track c = track(-10104, file);
        TidalClient.Track downloaded = track(10105, null);
        List<TidalClient.Track> mixed = Arrays.asList(a, online, missingLocal, c, downloaded);
        MediaItem http = new MediaItem.Builder().setMediaId(Long.toString(online.id))
                .setUri("http://127.0.0.1/pure-local-smoke.wav").build();
        try {
            act(() -> {
                service.autoDj = false;
                service.shuffle = false;
                if (originallyLocal) service.setPureLocal(false);
                service.queue.add(online);
                service.index = 0;
                // Attach an HTTP item without preparing it. No connection or external server is needed.
                service.player.setMediaItem(http);
                service.player.play();
                service.setPureLocal(true);
            });
            await(() -> !service.loading, "Switch did not settle");
            act(() -> {
                require(service.player.getMediaItemCount() == 0, "Switch retained the HTTP media item");
                // Simulate a stale source arriving after the switch so each resume entry is checked independently.
                service.player.setMediaItem(http);
                service.toggle();
            });
            await(() -> !service.loading, "Play button did not settle");
            act(() -> {
                require(service.player.getMediaItemCount() == 0, "Play button reloaded the HTTP media item");
                service.player.setMediaItem(http);
                service.onGetSession(null).getPlayer().play();
            });
            await(() -> !service.loading, "Media session did not settle");
            act(() -> {
                require(service.player.getMediaItemCount() == 0, "Media session reloaded the HTTP media item");
                addCompletedCopy(downloaded, 1, file).hidden = true;
                // The newer copy was removed from storage. The older, hidden one is still playable.
                addCompletedCopy(downloaded, 2, missingFile);
                service.replaceQueue(mixed, 0, false);
            });
            await(() -> atSong(0, a), "Failed to start the first local song");
            act(() -> service.replaceQueueAt(Arrays.asList(online, c), 0));
            await(() -> !service.loading, "Explicit unavailable song selection did not settle");
            act(() -> require(service.queue.equals(mixed) && atSong(0, a)
                    && service.player.getPlayWhenReady(), "Tapping an unavailable song started its neighbour"));
            act(() -> service.replaceQueue(Arrays.asList(online, missingLocal), 0, false));
            await(() -> !service.loading, "Unavailable replacement queue did not settle");
            act(() -> require(service.queue.equals(mixed) && atSong(0, a)
                    && service.player.getPlayWhenReady(), "An unavailable replacement interrupted the local song"));
            act(service::next);
            await(() -> atSong(3, c), "Next did not skip unavailable songs");
            act(() -> {
                service.player.seekTo(0);
                service.previous();
            });
            await(() -> atSong(0, a), "Previous did not skip unavailable songs");
            act(() -> service.playAt(4, 0, true));
            await(() -> {
                MediaItem item = service.player.getCurrentMediaItem();
                return !service.loading && service.index == 4 && item != null
                        && item.localConfiguration != null && file.equals(item.localConfiguration.uri);
            }, "The downloaded catalogue song did not use its local file");
            act(() -> {
                service.setPureLocal(false);
                require(service.queue.equals(mixed) && service.index == 4, "Mode switch changed the logical queue");
                service.setPureLocal(true);
            });
            RemotePureLocalSmoke.verify(service, a, downloaded, this::main);
            verifyCloudCopy(file);
        } finally {
            act(() -> {
                for (DownloadTasks.Job fixture : fixtures) {
                    fixture.state = DownloadTasks.State.CANCELLED;
                    downloads.remove(fixture.id, false);
                }
                if (PureLocal.on(service)) service.setPureLocal(false);
                service.player.pause();
                service.player.stop();
                service.player.clearMediaItems();
                service.queue.clear();
                service.index = -1;
                service.history.clear();
                service.autoDj = autoDj;
                service.shuffle = shuffle;
                if (originallyLocal) service.setPureLocal(true);
                PureLocal.prefs(service).edit().remove("queue").remove("queueIndex").remove("position")
                        .remove("history").apply();
            });
        }
    }

    private void verifyCloudCopy(Uri source) throws Exception {
        long id = -876543211L;
        java.io.File dir = StorageLocations.get(service, StorageLocations.CLASSICAL).target;
        dir.mkdirs();
        java.io.File cached = new java.io.File(dir, "t_" + Math.abs(id) + ".wav");
        require(cached.createNewFile(), "Cloud test fixture already exists");
        try {
            try (java.io.InputStream in = service.getContentResolver().openInputStream(source);
                    java.io.FileOutputStream out = new java.io.FileOutputStream(cached)) {
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) > 0;) out.write(buf, 0, n);
            }
            CloudOfflineCache.changed();
            TidalClient.Track song = new TidalClient.Track(new JSONObject().put("id", id)
                    .put("classical", true).put("title", "Offline smoke").put("file_name", "track.wav")
                    .put("webdav_url", "https://stream.5ifly.art/api/stream/" + id));
            act(() -> service.replaceQueueAt(Collections.singletonList(song), 0));
            await(() -> {
                MediaItem item = service.player.getCurrentMediaItem();
                return service.current() == song && service.playingCached && service.player.isPlaying()
                        && item != null && item.localConfiguration != null
                        && Uri.fromFile(cached).equals(item.localConfiguration.uri);
            }, "Cloud download did not play from disk in pure-local mode");
        } finally {
            cached.delete();
            CloudOfflineCache.changed();
        }
    }

    private boolean atSong(int index, TidalClient.Track expected) {
        TidalClient.Track current = service.current();
        MediaItem media = service.player.getCurrentMediaItem();
        return !service.loading && service.index == index && current != null && current.id == expected.id
                && media != null && media.localConfiguration != null && expected.localUri.equals(media.localConfiguration.uri);
    }

    private DownloadTasks.Job addCompletedCopy(TidalClient.Track track, int quality, Uri file) {
        downloads.add(Collections.singletonList(track), "TIDAL", quality, null, (id, selection) -> {
            throw new AssertionError("Offline fixture attempted to download");
        });
        DownloadTasks.Job job = downloads.job(downloads.snapshot().get(0).id);
        fixtures.add(job);
        job.state = DownloadTasks.State.COMPLETE;
        job.document = file;
        return job;
    }

    private static TidalClient.Track track(long id, Uri file) throws Exception {
        JSONObject data = new JSONObject().put("id", id).put("title", "Smoke " + id);
        if (file != null) data.put("local_uri", file.toString());
        return new TidalClient.Track(data);
    }

    private void await(BooleanSupplier ready, String error) throws Exception {
        long until = SystemClock.elapsedRealtime() + 8000;
        while (!main(ready::getAsBoolean)) {
            require(SystemClock.elapsedRealtime() < until, error);
            SystemClock.sleep(20);
        }
    }

    private void act(Runnable action) throws Exception {
        main(() -> { action.run(); return null; });
    }

    private <T> T main(Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(action);
        instrumentation.runOnMainSync(task);
        return task.get();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
