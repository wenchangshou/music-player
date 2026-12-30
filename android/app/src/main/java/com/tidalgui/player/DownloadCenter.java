package com.tidalgui.player;

import android.app.AlertDialog;
import android.text.format.Formatter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.media3.common.util.UnstableApi;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@UnstableApi
final class DownloadCenter {
    private final MainActivity ui;
    private final List<TidalClient.Track> saved = new ArrayList<>();
    private final Map<String, Group> albums = new LinkedHashMap<>();
    private final Map<String, Group> artists = new LinkedHashMap<>();
    private volatile OfflineIndex index;

    private static final class Group {
        final List<TidalClient.Track> songs = new ArrayList<>();
        final List<TidalClient.Track> available = new ArrayList<>();
        long bytes;
    }

    DownloadCenter(MainActivity ui) { this.ui = ui; }

    private String size(long bytes) { return Formatter.formatShortFileSize(ui, bytes); }

    void open() { new QueuePanel(ui).show(); }

    private CloudMusicKind category;
    private SavedRecordings recordings;

    void savedLibrary(CloudMusicKind kind) {
        category = kind;
        LocalLibrary library = ui.playback == null ? null : ui.playback.mediaServerLibrary;
        if (library == null || !library.isReady()) {
            ui.toast("曲库正在加载，请稍后再试");
            return;
        }
        LinearLayout box = ui.column();
        box.setPadding(ui.dp(18), ui.dp(8), ui.dp(18), 0);
        TextView summary = new TextView(ui);
        summary.setText("正在读取下载记录…");
        box.addView(summary);
        android.widget.ScrollView scroll = new android.widget.ScrollView(ui);
        scroll.addView(box);
        AlertDialog dialog = new AlertDialog.Builder(ui).setTitle(kind == null ? "已下载" : "已下载 · " + kind.label)
                .setView(scroll).setNegativeButton("关闭", null)
                .setNeutralButton("下载设置", (d, w) -> settings()).show();
        ui.worker.submit(() -> {
            index = CloudOfflineCache.index(ui);
            List<TidalClient.Track> all = library.search("", null);
            int[] counts = new int[2];
            long[] sizes = new long[2];
            for (TidalClient.Track t : all) {
                Long bytes = index.saved.get(Math.abs(t.id));
                if (bytes == null) continue;
                CloudMusicKind source = CloudMusicKind.of(t);
                counts[source.ordinal()]++;
                sizes[source.ordinal()] += bytes;
                if (source != kind) continue;
                saved.add(t);
                Group album = albums.computeIfAbsent(albumKey(t), k -> new Group());
                Group artist = artists.computeIfAbsent(t.artist, k -> new Group());
                album.available.add(t);
                artist.available.add(t);
                album.bytes += bytes;
                artist.bytes += bytes;
            }
            if (kind != null) for (TidalClient.Track t : all) {
                if (CloudMusicKind.of(t) != kind) continue;
                Group album = albums.get(albumKey(t));
                if (album != null) album.songs.add(t);
            }
            if (kind == CloudMusicKind.CLASSICAL && !saved.isEmpty()) {
                recordings = new SavedRecordings(ui.classicalScreens.catalogue(library), index.saved.keySet());
            }
            ui.runOnUiThread(() -> {
                if (ui.isDestroyed() || !dialog.isShowing()) return;
                int complete = 0;
                for (Group g : albums.values()) if (g.available.size() == g.songs.size()) complete++;
                if (kind == null) {
                    summary.setText("离线音乐 " + size(index.savedBytes) + " · 播放预取 " + size(index.temporaryBytes)
                            + (counts[0] + counts[1] < index.saved.size() ? "\n部分下载未匹配当前曲库" : ""));
                    for (CloudMusicKind source : CloudMusicKind.values()) {
                        int n = source.ordinal();
                        add(box, dialog, source.label + " · " + counts[n] + (n == 0 ? " 首" : " 个乐章")
                                + " · " + size(sizes[n]), () -> new DownloadCenter(ui).savedLibrary(source));
                    }
                    return;
                }
                boolean classical = kind == CloudMusicKind.CLASSICAL;
                summary.setText(saved.size() + (classical ? " 个乐章" : " 首") + " · " + size(sizes[kind.ordinal()])
                        + "\n完整专辑 " + complete + " 张 · 部分下载 " + (albums.size() - complete) + " 张"
                        + "\n目录 " + StorageLocations.get(ui, kind.storage).label);
                if (!saved.isEmpty()) {
                    if (recordings != null) {
                        summary.append("\n" + recordings.works + " 部作品 · " + recordings.complete + " 个完整录音 · "
                                + (recordings.versions.size() - recordings.complete) + " 个待补全");
                        add(box, dialog, "作品与录音版本", () -> versions(recordings.versions));
                        add(box, dialog, "作曲家", () -> credits("作曲家", recordings.byComposer));
                        if (!recordings.byPerformer.isEmpty())
                            add(box, dialog, "指挥、乐团与演奏家", () -> credits("演出者", recordings.byPerformer));
                    }
                    add(box, dialog, (classical ? "乐章" : "歌曲") + " · " + saved.size(), () -> songs("已下载", saved));
                    add(box, dialog, "专辑 · " + albums.size(), () -> groups(albums, true));
                    if (!classical) add(box, dialog, "艺人 · " + artists.size(), () -> groups(artists, false));
                } else {
                    summary.append("\n在歌曲菜单或专辑页选择「离线下载」");
                }

            });
        });
    }

    private void credits(String title, Map<String, List<SavedRecordings.Recording>> credits) {
        String[] names = credits.keySet().toArray(new String[0]);
        new AlertDialog.Builder(ui).setTitle(title).setItems(names, (d,i) -> versions(credits.get(names[i])))
                .setNegativeButton("返回", (d,i) -> new DownloadCenter(ui).savedLibrary(category)).show();
    }

    private void versions(List<SavedRecordings.Recording> items) {
        String[] labels = new String[items.size()];
        for (int i = 0; i < labels.length; i++) {
            SavedRecordings.Recording r = items.get(i);
            labels[i] = r.title + " · " + (r.missing.isEmpty() ? "已完整下载" : "缺 " + r.missing.size() + " 个乐章");
        }
        new AlertDialog.Builder(ui).setTitle("作品与录音版本").setItems(labels, (d,i) -> {
            SavedRecordings.Recording r = items.get(i);
            if (r.missing.isEmpty()) songs(r.title, r.saved);
            else new AlertDialog.Builder(ui).setTitle(r.title)
                    .setItems(new String[]{"查看已下载乐章", "补全此版本 · " + r.missing.size() + " 个乐章"}, (a,j) -> {
                        if (j == 0) songs(r.title, r.saved);
                        else CloudOfflineCache.cacheTracksAsync(ui, r.missing, r.title);
                    }).show();
        }).setNegativeButton("返回", (d,i) -> new DownloadCenter(ui).savedLibrary(category)).show();
    }

    private static String albumKey(TidalClient.Track t) {
        return t.album + "\n" + t.payload.optString("album_artist") + "\n"
                + t.payload.optString("cloud_folder") + "\n" + t.albumId;
    }

    private void add(LinearLayout box, AlertDialog dialog, String name, Runnable run) {
        Button b = new Button(ui);
        b.setText(name);
        b.setOnClickListener(v -> { dialog.dismiss(); run.run(); });
        box.addView(b);
    }

    private void groups(Map<String, Group> map, boolean album) {
        List<Group> list = new ArrayList<>(map.values());
        list.sort((a,b) -> Long.compare(b.bytes, a.bytes));
        String[] labels = new String[list.size()];
        for (int i = 0; i < labels.length; i++) {
            Group g = list.get(i);
            TidalClient.Track t = g.available.get(0);
            labels[i] = (album ? t.album + " · " : "") + t.artist + " · " + g.available.size()
                    + (album ? "/" + g.songs.size() : "") + " 首 · " + size(g.bytes);
        }
        new AlertDialog.Builder(ui).setTitle((album ? "专辑" : "艺人") + " · 按占用空间")
                .setItems(labels, (d, i) -> {
                    Group g = list.get(i);
                    if (!album || g.songs.size() == g.available.size()) songs(labels[i], g.available);
                    else new AlertDialog.Builder(ui).setTitle(labels[i])
                            .setItems(new String[]{"查看已下载歌曲", "补全专辑"}, (a, choice) -> {
                                if (choice == 0) songs(labels[i], g.available);
                                else CloudOfflineCache.cacheTracksAsync(ui, g.songs, g.songs.get(0).album);
                            }).show();
                }).setNegativeButton("返回", (d,i) -> new DownloadCenter(ui).savedLibrary(category)).show();
    }

    private static String[] names(List<TidalClient.Track> tracks) {
        String[] names = new String[tracks.size()];
        for (int i = 0; i < names.length; i++) names[i] = tracks.get(i).title + " · " + tracks.get(i).artist;
        return names;
    }

    private void songs(String title, List<TidalClient.Track> tracks) {
        String[] labels = names(tracks);
        new AlertDialog.Builder(ui).setTitle(title).setItems(labels, (d,i) -> {
                    if (ui.playback == null) return;
                    if (ui.queuePanel != null) ui.queuePanel.dismiss();
                    ui.playback.replaceQueueAt(tracks, i);
                    ui.open(Page.PLAYER);
                })
                .setNeutralButton("批量移除", (d,w) -> {
                    boolean[] checked = new boolean[tracks.size()];
                    AlertDialog select = new AlertDialog.Builder(ui).setTitle("选择要移除的下载")
                            .setMultiChoiceItems(labels, checked, (a,i,on) -> checked[i] = on)
                            .setNeutralButton("全选", null).setNegativeButton("取消", null)
                            .setPositiveButton("下一步", (a,i) -> {
                                List<TidalClient.Track> chosen = new ArrayList<>();
                                for (int j = 0; j < checked.length; j++) if (checked[j]) chosen.add(tracks.get(j));
                                if (!chosen.isEmpty()) confirmRemove(ui, chosen);
                            }).show();
                    select.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                        for (int j = 0; j < checked.length; j++) select.getListView().setItemChecked(j, checked[j] = true);
                    });
                }).setNegativeButton("返回", (d,w) -> new DownloadCenter(ui).savedLibrary(category)).show();
    }

    static void confirmRemove(MainActivity ui, List<TidalClient.Track> tracks) {
        new AlertDialog.Builder(ui).setTitle("移除 " + tracks.size() + " 首离线下载？")
                .setMessage("只移除手机里的离线副本。云端原曲、本机导入和导出的文件均保留。")
                .setNegativeButton("取消", null).setPositiveButton("移除", (d,w) -> {
                    if (CloudOfflineCache.isBusy()) { ui.toast("请等待下载完成"); return; }
                    ui.worker.submit(() -> {
                        int n = CloudOfflineCache.removeTracks(ui, tracks);
                        ui.runOnUiThread(() -> {
                            if (!ui.isDestroyed()) { ui.toast("已移除 " + n + " 首下载"); ui.render(); }
                        });
                    });
                }).show();
    }

    static String saveOnPlayBlocked(MainActivity ui) {
        String user = MediaServerClient.username(ui);
        if (MediaServerClient.canSavePlaying(ui, user)) return null;
        if (PureLocal.on(ui)) return "纯本地模式下暂停下载";
        if (user.isEmpty() || !MediaServerClient.isLoggedIn(ui)) return "请先登录媒体服务器";
        if (!MediaServerClient.isCloudAuthorized(ui)) return "当前账号无云端曲库权限";
        return MediaServerClient.canDownload(ui) ? "等待服务器确认下载权限" : "当前账号无下载权限";
    }

    static String saveOnPlaySummary(MainActivity ui) {
        if (saveOnPlayBlocked(ui) != null) return "不可用";
        boolean standard = CloudOfflineCache.saveOnPlay(ui, CloudMusicKind.STANDARD);
        boolean classical = CloudOfflineCache.saveOnPlay(ui, CloudMusicKind.CLASSICAL);
        if (standard && classical) return "标准和古典";
        return standard ? "仅标准" : classical ? "仅古典" : "已关闭";
    }

    static CloudMusicKind playingCloudKind(MainActivity ui) {
        TidalClient.Track track = ui.playback == null ? null : ui.playback.playingLibraryTrack();
        return track == null ? null : CloudMusicKind.of(track);
    }

    private CheckBox saveOnPlayOption(LinearLayout box, CloudMusicKind kind, boolean available) {
        CheckBox option = new CheckBox(box.getContext());
        option.setMinHeight(ui.dp(48));
        option.setText(kind.label);
        option.setChecked(CloudOfflineCache.saveOnPlay(ui, kind));
        option.setEnabled(available || option.isChecked());
        box.addView(option, new LinearLayout.LayoutParams(-1, -2));
        return option;
    }

    void chooseSaveOnPlay() {
        ServerProfiles.Profile owner = ServerProfiles.current();
        String account = MediaServerClient.username(ui);
        String blocked = saveOnPlayBlocked(ui);
        AlertDialog.Builder dialog = new AlertDialog.Builder(ui).setTitle("边听边下载");
        ScrollView scroll = new ScrollView(dialog.getContext());
        LinearLayout box = new LinearLayout(dialog.getContext());
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(ui.dp(22), ui.dp(12), ui.dp(22), ui.dp(8));
        scroll.addView(box);

        String hint = "";
        if (blocked != null) hint = blocked + "。\n";
        else if (ui.remoteScreens.remoteMode()) hint = "此设置仅影响本机，不会下载遥控设备播放的歌曲。\n";
        else if (ui.page == Page.PLAYER) {
            CloudMusicKind kind = playingCloudKind(ui);
            hint = kind == null ? "当前歌曲不属于此服务器的云端曲库。\n" : "当前歌曲属于" + kind.label + "。\n";
        }
        TextView explanation = new TextView(box.getContext());
        explanation.setText(hint + "在本机播放云端曲目时，按类别保存到对应的离线目录。"
                + (blocked == null ? "可多选。" : ""));
        box.addView(explanation);
        CheckBox standard = saveOnPlayOption(box, CloudMusicKind.STANDARD, blocked == null);
        CheckBox classical = saveOnPlayOption(box, CloudMusicKind.CLASSICAL, blocked == null);
        TextView detail = new TextView(box.getContext());
        detail.setText("仅 Wi-Fi 下载 · " + (CloudOfflineCache.wifiOnly(ui) ? "已开启" : "已关闭")
                + "\n不限首数和总容量，空间不足时停止新增。\n全部取消即可关闭，已下载的歌曲会保留。");
        box.addView(detail);
        dialog.setView(scroll);
        if (blocked != null && !standard.isChecked() && !classical.isChecked()) {
            dialog.setNegativeButton("关闭", null).show();
            return;
        }
        dialog.setNegativeButton("取消", null).setPositiveButton("保存", (d, w) -> {
            if (!owner.active() || !account.equals(MediaServerClient.username(ui))) {
                ui.toast("服务器或账号已切换，请重新设置");
                return;
            }
            boolean saveStandard = standard.isChecked(), saveClassical = classical.isChecked();
            boolean wasStandard = CloudOfflineCache.saveOnPlay(ui, CloudMusicKind.STANDARD);
            boolean wasClassical = CloudOfflineCache.saveOnPlay(ui, CloudMusicKind.CLASSICAL);
            if (saveStandard == wasStandard && saveClassical == wasClassical) return;
            String reason = saveOnPlayBlocked(ui);
            if (reason != null && ((saveStandard && !wasStandard) || (saveClassical && !wasClassical))) {
                ui.toast(reason);
                return;
            }
            CloudOfflineCache.setSaveOnPlay(ui, saveStandard, saveClassical);
            if (ui.playback != null) ui.playback.onSaveOnPlayChanged();
            ui.nowPlaying.refreshSaveOnPlay();
            ui.settingsScreens.refreshSaveOnPlay();
            if (!saveStandard && !saveClassical) ui.toast("已关闭边听边下载，保留已有下载");
            else ui.toast(reason == null ? "边听边下载 · " + saveOnPlaySummary(ui) : "已保存设置，" + reason);
        }).show();
    }

    void settings() {
        ServerProfiles.Profile owner = ServerProfiles.current();
        Page page = ui.page;
        ui.worker.submit(owner.wrap(() -> {
            String standard = StorageLocations.get(ui, StorageLocations.AUDIO).label;
            String classical = StorageLocations.get(ui, StorageLocations.CLASSICAL).label;
            long temporary = CloudOfflineCache.index(ui).temporaryBytes;
            ui.runOnUiThread(() -> {
                if (owner.active() && !ui.isDestroyed() && !ui.isFinishing() && ui.page == page)
                    showSettings(standard, classical, temporary);
            });
        }));
    }

    private void showSettings(String standard, String classical, long temporary) {
        boolean wifi = CloudOfflineCache.wifiOnly(ui);
        new AlertDialog.Builder(ui).setTitle("下载设置")
                .setItems(new String[]{"仅 Wi-Fi 下载 · " + (wifi ? "已开启" : "已关闭"),
                        "手动下载上限 · " + CloudOfflineCache.maxBytesLabel(ui),
                        "收藏时自动下载 · " + (CloudOfflineCache.saveLikes(ui) ? "已开启" : "已关闭"),
                        "边听边下载 · " + saveOnPlaySummary(ui),
                        "标准离线目录 · " + standard,
                        "古典离线目录 · " + classical,
                        "清理播放预取 · " + size(temporary)},
                        (d,i) -> {
                            if (i == 0) {
                                CloudOfflineCache.setWifiOnly(ui, !wifi);
                                settings();
                            } else if (i == 1) {
                                int[] gb = {1, 4, 8, 16, 32, 64, 128, 256, 0};
                                String[] labels = new String[gb.length];
                                for (int j = 0; j < gb.length; j++) labels[j] = gb[j] == 0 ? "不限" : gb[j] + " GB";
                                new AlertDialog.Builder(ui).setTitle("达到上限后暂停新增手动下载")
                                        .setItems(labels, (a,j) -> {
                                            CloudOfflineCache.setMaxBytes(ui, gb[j] * 1073741824L);
                                            settings();
                                        }).show();
                            } else if (i == 2) {
                                CloudOfflineCache.setSaveLikes(ui, !CloudOfflineCache.saveLikes(ui));
                                settings();
                            } else if (i == 3) {
                                chooseSaveOnPlay();
                            } else if (i == 4) {
                                StorageLocations.choose(ui, StorageLocations.AUDIO);
                            } else if (i == 5) {
                                StorageLocations.choose(ui, StorageLocations.CLASSICAL);
                            } else {
                                CloudOfflineCache.clearTemporary(ui.getApplicationContext());
                                ui.toast("正在清理临时预取，保留已下载的音乐");
                            }
                        }).setNegativeButton("关闭", null).show();
    }
}
