package com.tidalgui.player;

import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.view.View;

import androidx.core.content.FileProvider;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.util.UnstableApi;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

@UnstableApi
public final class PlaybackSmoke extends Instrumentation {
    private PlaybackService playback;
    private String scenario;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        scenario = arguments == null ? null : arguments.getString("scenario");
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        waitForIdleSync(); // let Application.onCreate finish selecting the startup profile
        Context context = getTargetContext();
        try {
            if ("save-on-play".equals(scenario)) {
                result.putString("stream", SaveOnPlaySmoke.verify(context));
                finish(android.app.Activity.RESULT_OK, result);
                return;
            }
            if ("download-selection".equals(scenario)) {
                result.putString("stream", DownloadSelectionSmoke.verify(this));
                finish(android.app.Activity.RESULT_OK, result);
                return;
            }
            if ("download-progress".equals(scenario)) {
                result.putString("stream", DownloadProgressSmoke.verify(this));
                finish(android.app.Activity.RESULT_OK, result);
                return;
            }
            if ("artwork-scroll".equals(scenario)) {
                result.putString("stream", ArtworkScrollSmoke.verify(this));
                finish(android.app.Activity.RESULT_OK, result);
                return;
            }
            if ("artwork-cache".equals(scenario)) {
                result.putString("stream", ArtworkSmoke.verify(this));
                finish(android.app.Activity.RESULT_OK, result);
                return;
            }
            if ("search-index".equals(scenario)) {
                result.putString("stream", SearchSmoke.verify(context));
                finish(android.app.Activity.RESULT_OK, result);
                return;
            }
            if ("classical-filters".equals(scenario) || "smart-search".equals(scenario)) {
                result.putString("stream", SearchExperienceSmoke.verify(this, "smart-search".equals(scenario)));
                finish(android.app.Activity.RESULT_OK, result);
                return;
            }
            if ("library-browse".equals(scenario)) {
                result.putString("stream", LibraryBrowseSmoke.verify(this));
                finish(android.app.Activity.RESULT_OK, result);
                return;
            }
            if ("published-upgrade".equals(scenario)) {
                // Opt-in network smoke, run only on the previous APK after an OTA publish.
                JSONObject release = AppUpdate.latest();
                ServerProfiles.activate(ServerProfiles.HOME);
                JSONObject fromHome = AppUpdate.latest();
                if (!release.getString("sha256").equals(fromHome.getString("sha256")))
                    throw new AssertionError("Different update offered while using Home");
                File apk = AppUpdate.download(context, fromHome);
                result.putString("stream", "Verified update from both profiles, downloaded and checked "
                        + fromHome.getString("versionName") + " " + apk.length() + " bytes.");
                finish(android.app.Activity.RESULT_OK, result);
                return;
            }
            if ("seed-legacy".equals(scenario) || "verify-upgrade".equals(scenario)) {
                result.putString("stream", MirrorUpgradeSmoke.run(context, "seed-legacy".equals(scenario)));
                finish(android.app.Activity.RESULT_OK, result);
                return;
            }
            if ("mobile-sqlite".equals(scenario)) {
                result.putString("stream", MobileSqliteSmoke.verify(context));
                finish(android.app.Activity.RESULT_OK, result);
                return;
            }
            if ("cloud-retry".equals(scenario) || "cloud-offline".equals(scenario)) {
                result.putString("stream", CloudRetrySmoke.verify(this, "cloud-offline".equals(scenario)));
                finish(android.app.Activity.RESULT_OK, result);
                return;
            }
            if ("cloud-resume".equals(scenario)) {
                result.putString("stream", CloudResumeSmoke.verify(this));
                finish(android.app.Activity.RESULT_OK, result);
                return;
            }
            if ("cloud-prefetch".equals(scenario)) {
                result.putString("stream", CloudPrefetchSmoke.verify(this));
                finish(android.app.Activity.RESULT_OK, result);
                return;
            }
            if ("cloud-audio".equals(scenario)) {
                result.putString("stream", CloudAudioSmoke.verify(this));
                finish(android.app.Activity.RESULT_OK, result);
                return;
            }
            if ("server-switch".equals(scenario) || "server-upgrade".equals(scenario)) {
                result.putString("stream", "server-upgrade".equals(scenario) ? ServerSwitchSmoke.afterUpgrade(this)
                        : ServerSwitchSmoke.verify(this));
                finish(android.app.Activity.RESULT_OK, result);
                return;
            }
            if ("library-refresh".equals(scenario)) {
                result.putString("stream", LibraryRefreshSmoke.verify(context));
                finish(android.app.Activity.RESULT_OK, result);
                return;
            }
            if ("listening-flow".equals(scenario)) {
                ListeningFlowSmoke.verify(this);
                result.putString("stream", "Verified album search, local playback, timed lyrics, queue editing and return position.");
                finish(android.app.Activity.RESULT_OK, result);
                return;
            }
            Intent launch = new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            MainActivity activity = (MainActivity) startActivitySync(launch);
            CountDownLatch bound = new CountDownLatch(1);
            ServiceConnection connection = new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName name, IBinder service) {
                    playback = ((PlaybackService.LocalBinder) service).service();
                    bound.countDown();
                }
                @Override public void onServiceDisconnected(ComponentName name) {}
            };
            context.bindService(new Intent(context, PlaybackService.class).setAction(PlaybackService.LOCAL_BIND),
                    connection, Context.BIND_AUTO_CREATE);
            if (!bound.await(8, TimeUnit.SECONDS)) throw new AssertionError("Playback service disconnected");

            File sharedCache = new File(context.getCacheDir(), "updates");
            if (!sharedCache.isDirectory() && !sharedCache.mkdirs()) throw new AssertionError("Cannot create fixture directory");
            File audio = File.createTempFile("background-smoke-", ".wav", sharedCache);
            Uri audioUri = FileProvider.getUriForFile(context, context.getPackageName() + ".updates", audio);
            writeSilentWav(audio);

            if ("pure-local".equals(scenario)) {
                try {
                    new PureLocalPlaybackSmoke(this, playback).verify(audioUri);
                } finally {
                    runOnMainSync(() -> {
                        context.unbindService(connection);
                        activity.finish();
                    });
                    audio.delete();
                }
                result.putString("stream", "Verified pure-local playback controls, queue navigation and downloaded copies.");
                finish(android.app.Activity.RESULT_OK, result);
                return;
            }

            runOnMainSync(() -> {
                playback.player.setMediaItem(new MediaItem.Builder().setUri(audioUri).setMediaId("-1")
                        .setMediaMetadata(new MediaMetadata.Builder().setTitle("Background smoke test").build()).build());
                playback.player.prepare();
                playback.player.play();
            });
            Thread.sleep(2400);

            boolean[] playing = {false};
            runOnMainSync(() -> {
                playing[0] = playback.player.isPlaying() && playback.isPlaybackOngoing();
                activity.moveTaskToBack(true);
            });
            if (!playing[0]) throw new AssertionError("Playback did not become a foreground media session");
            Thread.sleep(700);

            long[] position = {-1};
            runOnMainSync(() -> {
                if (playback.player.isPlaying()) position[0] = playback.player.getCurrentPosition();
            });
            if (position[0] <= 0) throw new AssertionError("Audio stopped in background");

            getUiAutomation().executeShellCommand("cmd media_session dispatch pause").close();
            Thread.sleep(650);
            runOnMainSync(() -> playing[0] = playback.player.isPlaying());
            if (playing[0]) throw new AssertionError("Media session pause did not reach service");
            verifyClearUpcoming(activity, audioUri);

            getUiAutomation().executeShellCommand("cmd media_session dispatch play").close();
            Thread.sleep(650);
            runOnMainSync(() -> playing[0] = playback.player.isPlaying());
            if (!playing[0]) throw new AssertionError("Media session play did not reach service");

            runOnMainSync(() -> {
                playback.player.stop();
                context.unbindService(connection);
                activity.finish();
            });
            audio.delete();
            result.putString("stream", "Verified background playback, media pause/resume and clearing the paused queue.");
            finish(android.app.Activity.RESULT_OK, result);
        } catch (Throwable error) {
            result.putString("stream", android.util.Log.getStackTraceString(error));
            finish(android.app.Activity.RESULT_CANCELED, result);
        }
    }

    static void writeSilentWav(File audio) throws java.io.IOException {
        int samples = 8000 * 40;
        ByteBuffer data = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN);
        data.putInt(0x46464952).putInt(36 + samples * 2).putInt(0x45564157).putInt(0x20746d66);
        data.putInt(16).putShort((short) 1).putShort((short) 1).putInt(8000).putInt(16000);
        data.putShort((short) 2).putShort((short) 16).putInt(0x61746164).putInt(samples * 2);
        try (FileOutputStream out = new FileOutputStream(audio)) { out.write(data.array()); }
    }

    private void verifyClearUpcoming(MainActivity activity, Uri audioUri) throws Exception {
        FutureTask<Void> check = new FutureTask<>(() -> {
            if (activity.remoteScreens.remoteMode()) throw new AssertionError("Select local playback for this test");
            int originalSize = playback.queue.size();
            int originalIndex = playback.index;
            TidalClient.Track current = new TidalClient.Track(new JSONObject().put("id", -1)
                    .put("local_uri", audioUri.toString()).put("title", "Smoke current"));
            TidalClient.Track upcoming = new TidalClient.Track(new JSONObject().put("id", -2)
                    .put("local_uri", audioUri.toString()).put("title", "Smoke next"));
            long position = playback.player.getCurrentPosition();
            try {
                playback.queue.add(current);
                playback.queue.add(upcoming);
                playback.index = originalSize;
                activity.open(Page.PLAYER);
                activity.playerQueueBtn.performClick();
                if (activity.page != Page.QUEUE) throw new AssertionError("Player did not open the shared queue");
                ArrayList<View> matches = new ArrayList<>();
                activity.content.findViewsWithText(matches, "清空待播", View.FIND_VIEWS_WITH_TEXT);
                if (matches.size() != 1 || !matches.get(0).performClick()) throw new AssertionError("Missing clear action");
                if (playback.current() != current || playback.queue.size() != originalSize + 1
                        || playback.player.getPlayWhenReady() || playback.player.getCurrentPosition() != position) {
                    throw new AssertionError("Clearing upcoming songs changed the paused track or its position");
                }
            } finally {
                playback.index = originalIndex;
                while (playback.queue.size() > originalSize) playback.remove(playback.queue.size() - 1);
            }
            return null;
        });
        runOnMainSync(check);
        check.get();
    }
}
