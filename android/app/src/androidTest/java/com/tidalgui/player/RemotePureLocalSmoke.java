package com.tidalgui.player;

import android.os.SystemClock;
import androidx.media3.common.util.UnstableApi;
import java.io.IOException;
import org.json.JSONArray;
import org.json.JSONObject;

@UnstableApi
final class RemotePureLocalSmoke {
    static void verify(PlaybackService player, TidalClient.Track local, TidalClient.Track downloaded,
            RemoteLibrary.Dispatcher main) throws Exception {
        long unavailable = 20101;
        long removedLocalId = -20102;
        JSONArray ids = new JSONArray().put(removedLocalId).put(unavailable).put(local.id).put(downloaded.id);
        RemoteLibrary.execute(player, main, new JSONObject().put("action", "play-list").put("ids", ids).put("index", 1));
        long deadline = SystemClock.elapsedRealtime() + 8000;
        while (!main.run(() -> !player.loading && player.queue.size() == 3 && player.queue.get(0).id == unavailable
                && player.index == 1 && player.current() != null && local.localUri.equals(player.current().localUri)
                && player.queue.get(1).id == local.id && player.queue.get(2).id == downloaded.id)) {
            if (SystemClock.elapsedRealtime() >= deadline) throw new AssertionError("Remote mixed list did not skip to the local file");
            SystemClock.sleep(20);
        }

        // A controller cannot turn an unavailable catalogue song into a local file by supplying a URI.
        JSONObject forged = new JSONObject().put("title", "Song").put("local_uri", local.localUri.toString());
        try {
            RemoteLibrary.execute(player, main, new JSONObject().put("action", "song").put("mode", "play")
                    .put("id", unavailable).put("track", forged));
            throw new AssertionError("Remote played an unavailable catalogue song");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("本地副本")) throw expected;
        }
        if (!main.run(() -> player.queue.size() == 3)) throw new AssertionError("A rejected song replaced the queue");

        // The single-song path is also used by LAN 'add'. An ID-only request needs no catalogue login.
        RemoteLibrary.execute(player, main, new JSONObject().put("action", "song").put("mode", "add").put("id", downloaded.id));
        if (!main.run(() -> player.queue.size() == 4 && player.queue.get(3).id == downloaded.id)) {
            throw new AssertionError("Remote could not enqueue a downloaded catalogue song");
        }
    }
}
