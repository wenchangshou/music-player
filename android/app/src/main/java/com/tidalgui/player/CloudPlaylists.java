package com.tidalgui.player;

import android.app.AlertDialog;
import android.widget.EditText;
import androidx.media3.common.util.UnstableApi;
import java.util.List;
import java.util.LinkedHashSet;
import org.json.JSONArray;
import org.json.JSONObject;

@UnstableApi
final class CloudPlaylists {
    static final String LIKES = "我喜欢的";

    static void open(MainActivity ui) {
        ui.pushCurrentForBack();
        ui.localGroup = null;
        ui.localPlaylist = null;
        ui.localFolder = null;
        ui.localSmart = null;
        ui.localTab = 2;
        ui.openLocalDetail();
    }

    static String summary(List<TidalClient.Track> tracks) {
        int classical = 0;
        for (TidalClient.Track track : tracks)
            if (CloudMusicKind.of(track) == CloudMusicKind.CLASSICAL) classical++;
        int standard = tracks.size() - classical;
        if (classical == 0) return standard + " 首";
        return (standard == 0 ? "" : "标准 " + standard + " 首 · ") + "古典 " + classical + " 轨";
    }

    static void choose(MainActivity ui, List<TidalClient.Track> tracks) {
        if (ui.playback == null || tracks.isEmpty()) return;
        for (TidalClient.Track t : tracks) {
            if (!t.isWebdav() || !MediaServerClient.isMediaServerStreamUrl(ui, t.webdavUrl)) {
                ui.toast("只能加入云端曲库中的曲目");
                return;
            }
        }
        List<String> names = ui.playback.mediaServerLibrary.playlists();
        names.remove(LIKES);
        if (names.isEmpty()) { create(ui, tracks); return; }
        names.add("新建云端歌单…");
        ActionSheet.list(ui, "加入云端歌单", names.toArray(new String[0]), i -> {
            if (i == names.size() - 1) create(ui, tracks);
            else MediaServerClient.editPlaylist(ui, names.get(i), tracks, false);
        });
    }

    static void create(MainActivity ui, List<TidalClient.Track> tracks) {
        EditText field = new EditText(ui);
        field.setSingleLine(true);
        field.setHint("歌单名称");
        AlertDialog dialog = new AlertDialog.Builder(ui).setTitle("新建云端歌单").setView(field)
                .setNegativeButton("取消", null).setPositiveButton("创建", null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (ui.playback == null) return;
            String name = field.getText().toString().trim();
            if (name.isEmpty() || name.length() > 64 || LIKES.equals(name)
                    || ui.playback.mediaServerLibrary.playlists().contains(name)) {
                field.setError("请输入新的名称（1–64 个字符）");
                return;
            }
            dialog.dismiss();
            MediaServerClient.editPlaylist(ui, name, tracks, false);
        });
    }

    static JSONObject request(String name, List<TidalClient.Track> tracks, boolean remove) throws Exception {
        JSONObject body = new JSONObject().put("op", "profile-sync");
        if (name == null) return body;
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        for (TidalClient.Track track : tracks) ids.add(track.id);
        if (!remove) return body.put("playlists", new JSONObject().put(name, new JSONArray(ids)));
        if (ids.isEmpty()) return body.put("playlistsDelete", new JSONArray().put(name));
        if (LIKES.equals(name)) return body.put("favoritesRemove", new JSONArray(ids));
        return body.put("op", "library").put("action", "playlist-remove")
                .put("playlist", name).put("ids", new JSONArray(ids));
    }
}
