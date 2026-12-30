package com.tidalgui.player;

import android.app.AlertDialog;
import android.util.SparseBooleanArray;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckedTextView;
import android.widget.ListView;

import androidx.media3.common.util.UnstableApi;

import java.util.ArrayList;
import java.util.List;

import static com.tidalgui.player.CloudPersonal.Change;

/** Shared feedback actions for the song list, personal shelves and album page. */
@UnstableApi
final class PersonalFeedback {
    private PersonalFeedback() {}

    static void choices(MainActivity ui, TidalClient.Track track, List<String> options, List<Runnable> actions) {
        CloudPersonal.Feedback prefs = MediaServerClient.state().feedback;
        boolean paused = prefs.paused(track.id, System.currentTimeMillis() / 1000L);
        boolean similar = prefs.similar.contains(track.id);
        boolean dislike = prefs.disliked.contains(track.id);
        boolean muted = prefs.muted.contains(track.id);
        options.add(paused ? "提前恢复推荐" : "暂停推荐 30 天");
        actions.add(() -> MediaServerClient.editPersonal(ui, track, Change.SNOOZE, !paused, null));
        options.add(similar ? "撤销多推荐类似" : "多推荐类似的歌");
        actions.add(() -> MediaServerClient.editPersonal(ui, track, Change.SIMILAR, !similar, null));
        options.add(dislike ? "撤销不喜欢" : "不喜欢这首歌");
        actions.add(() -> MediaServerClient.editPersonal(ui, track, Change.DISLIKE, !dislike, null));
        if (!track.artist.trim().isEmpty()) {
            options.add(muted ? "恢复推荐该歌手" : "不推荐该歌手");
            actions.add(() -> MediaServerClient.editPersonal(ui, track, Change.ARTIST, !muted, null));
        }
        if (knownAlbum(track.album)) {
            options.add("整张专辑仅收录 / 恢复推荐");
            actions.add(() -> album(ui, track));
        }
    }

    static boolean knownAlbum(String raw) {
        String name = AutoDj.norm(raw);
        return !name.isEmpty() && !"未知专辑".equals(name) && !"unknown album".equals(name)
                && !"unknown".equals(name) && !"未知".equals(name);
    }

    static void album(MainActivity ui, TidalClient.Track track) {
        if (!knownAlbum(track.album)) { ui.toast("未知专辑，请按歌曲选择"); return; }
        String user = CloudPersonal.account(ui);
        ActionSheet.show(ui, track.album, new String[]{"整张专辑仅收录", "恢复整张专辑推荐"}, which ->
                confirm(ui, user, track, null, which == 0));
    }

    private static void confirm(MainActivity ui, String user, TidalClient.Track sample, List<Long> ids, boolean archive) {
        String scope = ids == null ? "整张专辑《" + sample.album + "》 · " + AutoDj.albumArtist(sample)
                : "选中的 " + ids.size() + " 首歌";
        String description = archive ? "将" + scope + "设为仅收录？会取消这些歌的红心和「多推荐类似」，仍可在曲库中查找与播放。"
                : "取消" + scope + "的仅收录标记？暂停推荐、不喜欢和歌手屏蔽仍然有效。";
        new AlertDialog.Builder(ui).setTitle(archive ? "确认仅收录" : "确认恢复推荐").setMessage(description)
                .setNegativeButton("取消", null).setPositiveButton(archive ? "仅收录" : "恢复推荐", (dialog, which) -> {
                    if (!user.isEmpty() && user.equals(CloudPersonal.account(ui)))
                        MediaServerClient.editPersonal(ui, sample, ids == null ? Change.ALBUM : Change.BATCH, archive, ids);
                }).show();
    }

    static Button batchButton(MainActivity ui, List<TidalClient.Track> songs) {
        return ui.secondary("批量仅收录 / 恢复", () -> select(ui, songs));
    }

    private static void select(MainActivity ui, List<TidalClient.Track> songs) {
        String user = CloudPersonal.account(ui);
        if (user.isEmpty()) return;
        // Use a recycled row, not a view or formatted string for every song in a large library.
        ListView list = new ListView(ui);
        list.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        list.setAdapter(new ArrayAdapter<TidalClient.Track>(ui, android.R.layout.simple_list_item_multiple_choice, songs) {
            @Override public View getView(int index, View recycled, ViewGroup parent) {
                CheckedTextView row = recycled == null ? (CheckedTextView) ui.getLayoutInflater().inflate(
                        android.R.layout.simple_list_item_multiple_choice, parent, false) : (CheckedTextView) recycled;
                TidalClient.Track song = getItem(index);
                row.setText(song.title + " · " + song.artist);
                row.setChecked(list.isItemChecked(index));
                return row;
            }
        });
        AlertDialog picker = new AlertDialog.Builder(ui).setTitle("选择歌曲").setView(list)
                .setNegativeButton("取消", null).setNeutralButton("恢复推荐", null)
                .setPositiveButton("仅收录", null).show();
        list.setOnItemClickListener((parent, view, index, id) -> {
            if (list.getCheckedItemCount() > CloudPersonal.MAX_BATCH) {
                list.setItemChecked(index, false);
                ui.toast("每次最多选择 " + CloudPersonal.MAX_BATCH + " 首");
            }
            picker.setTitle("已选 " + list.getCheckedItemCount() + " 首");
        });
        for (int which : new int[]{AlertDialog.BUTTON_NEUTRAL, AlertDialog.BUTTON_POSITIVE}) {
            picker.getButton(which).setOnClickListener(view -> {
                List<Long> ids = new ArrayList<>();
                TidalClient.Track first = null;
                SparseBooleanArray checked = list.getCheckedItemPositions();
                for (int i = 0; i < checked.size(); i++) {
                    if (!checked.valueAt(i)) continue;
                    TidalClient.Track song = songs.get(checked.keyAt(i));
                    if (!CloudPersonal.cloudTrack(song)) { ui.toast("请选择云端曲目"); return; }
                    if (first == null) first = song;
                    ids.add(song.id);
                }
                if (first == null) { ui.toast("请先选择歌曲"); return; }
                picker.dismiss();
                confirm(ui, user, first, ids, which == AlertDialog.BUTTON_POSITIVE);
            });
        }
    }
}
