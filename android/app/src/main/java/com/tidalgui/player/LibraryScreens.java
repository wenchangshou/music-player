package com.tidalgui.player;

import android.app.AlertDialog;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.media3.common.util.UnstableApi;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.GOLD;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;

/** Part of {@link MainActivity}: folders, smart playlists, duplicate cleanup and listening statistics. */
@UnstableApi
final class LibraryScreens {
    /** The 「文件夹」 tab of the library, after the categories {@link LocalLibrary#groupFor} knows. */
    static final int FOLDER_TAB = 7;

    final MainActivity ui;

    LibraryScreens(MainActivity ui) {
        this.ui = ui;
    }

    // ───────────── folders ─────────────

    /** Each track's folder ("primary:Music/Album" or "cloud:115音乐下载/Artist/Album"). */
    static Map<Long, String> folders(List<TidalClient.Track> tracks) {
        Map<Long, String> folders = new HashMap<>();
        for (TidalClient.Track track : tracks) {
            if (track.localUri != null) {
                try {
                    folders.put(track.id, LibraryInsights.parentOf(DocumentsContract.getDocumentId(track.localUri)));
                } catch (RuntimeException notADocument) {
                    // Files picked one by one may not be documents of a scanned tree.
                }
            } else if (track.payload != null) {
                String cf = track.payload.optString("cloud_folder", "").trim();
                if (!cf.isEmpty()) folders.put(track.id, cf);
            }
        }
        return folders;
    }

    static String cloudRootOf(String folder) {
        if (folder == null || !folder.startsWith("cloud:")) return "";
        int slash = folder.indexOf('/');
        return slash > 0 ? folder.substring(0, slash) : folder;
    }

    static List<String> roots(LocalLibrary library, List<TidalClient.Track> tracks, boolean cloudMode) {
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
        if (cloudMode) {
            List<String> cloudRoots = new ArrayList<>();
            for (TidalClient.Track t : tracks) {
                if (t.payload == null) continue;
                String r = cloudRootOf(t.payload.optString("cloud_folder", "").trim());
                if (!r.isEmpty() && set.add(r)) cloudRoots.add(r);
            }
            java.text.Collator collator = java.text.Collator.getInstance();
            java.util.Collections.sort(cloudRoots, (a, b) -> collator.compare(
                    LibraryInsights.folderName(a), LibraryInsights.folderName(b)));
            return cloudRoots;
        }
        for (Uri tree : library.standardFolders()) {
            try {
                set.add(DocumentsContract.getTreeDocumentId(tree));
            } catch (RuntimeException ignored) {}
        }
        return new ArrayList<>(set);
    }

    static final class FolderPage {
        final LibraryInsights.FolderView view;
        final String parent;
        final List<TidalClient.Track> allRecursiveTracks;

        FolderPage(LibraryInsights.FolderView view, String parent, List<TidalClient.Track> allRecursiveTracks) {
            this.view = view;
            this.parent = parent;
            this.allRecursiveTracks = allRecursiveTracks;
        }
    }

    static FolderPage prepareFolder(LocalLibrary library, String path, boolean cloudMode) {
        // In cloud mode include both standard and classical mounted folders so every cloud directory is browsable.
        List<TidalClient.Track> tracks = cloudMode ? library.search("", null) : library.searchPopular("");
        Map<Long, String> map = folders(tracks);
        List<String> roots = roots(library, tracks, cloudMode);
        LibraryInsights.FolderView view = LibraryInsights.browse(tracks, map, roots, path);
        LocalLibraryScreens.sortAlbum(view.tracks);
        List<TidalClient.Track> recursive = new ArrayList<>();
        if (path != null) {
            for (TidalClient.Track t : tracks) {
                String f = map.get(t.id);
                if (f != null && LibraryInsights.within(f, path)) recursive.add(t);
            }
            LocalLibraryScreens.sortAlbum(recursive);
        }
        return new FolderPage(view, LibraryInsights.up(path, roots), recursive);
    }

    /** One level of the folder tree, subfolders first, then the songs in it. */
    void folderTab(String path, FolderPage folderPage, boolean cloudMode) {
        LibraryInsights.FolderView view = folderPage.view;
        if (path != null) {
            String up = folderPage.parent;
            List<android.widget.Button> barBtns = new ArrayList<>();
            barBtns.add(ui.withIcon(ui.secondary(
                    up == null ? "全部目录" : "上一级 · " + LibraryInsights.folderName(up), () -> { ui.backNavigation = true; openFolder(up); }),
                    "back", ACCENT));
            if (!folderPage.allRecursiveTracks.isEmpty()) {
                barBtns.add(ui.withIcon(ui.primary("播放本目录",
                        () -> ui.catalogueScreens.playList(folderPage.allRecursiveTracks, 0, false)),
                        "play", ListeningRoomColors.BG));
                barBtns.add(ui.withIcon(ui.secondary("随机",
                        () -> ui.catalogueScreens.playList(folderPage.allRecursiveTracks, 0, true)),
                        "shuffle", ACCENT));
            }
            ui.content.addView(ui.toolbar(barBtns.toArray(new android.widget.Button[0])));
            String displayPath = path.startsWith("cloud:") ? path.substring("cloud:".length()) : LibraryInsights.folderName(path);
            ui.section(displayPath + (folderPage.allRecursiveTracks.isEmpty() ? "" : " · " + folderPage.allRecursiveTracks.size() + " 首"));
        }
        if (view.folders.isEmpty() && view.tracks.isEmpty()) {
            if (path == null) {
                if (cloudMode) {
                    ui.empty("云端目录索引待同步", "点击下方刷新同步最新云端目录结构，即可按文件夹逐级浏览播放。");
                    ui.content.addView(ui.toolbar(ui.withIcon(ui.primary("刷新云端曲库",
                            () -> MediaServerClient.syncWithUi(ui, true)),
                            "refresh", ListeningRoomColors.BG)));
                } else {
                    ui.empty("还没有音乐文件夹", "选择音乐目录后，可按原有的文件夹层级浏览歌曲。");
                    ui.content.addView(ui.toolbar(ui.withIcon(ui.primary("扫描文件夹", ui.importExport::pickFolder),
                            "folder", ListeningRoomColors.BG)));
                }
            } else {
                ui.empty("这个文件夹里没有歌曲", "");
            }
            return;
        }
        if (view.folders.size() >= LibraryRows.THRESHOLD) {
            ui.content.addView(new LibraryRows(ui, view.folders.size(), LibraryRows.Style.ENTRY, index -> {
                LibraryInsights.Folder folder = view.folders.get(index);
                return linkRow("folder", folder.sample, folder.name, folder.songs + " 首歌曲", () -> openFolder(folder.path));
            }), new LinearLayout.LayoutParams(-1, -2));
            if (!view.tracks.isEmpty()) {
                ui.section("本文件夹的歌曲");
                ui.catalogueScreens.showTracks(view.tracks, false);
            }
            return;
        }
        RangeDrawer drawFolders = (from, to) -> {
            for (int index = from; index < to; index++) {
                LibraryInsights.Folder folder = view.folders.get(index);
                libraryLink("folder", folder.sample, folder.name, folder.songs + " 首歌曲", () -> openFolder(folder.path));
            }
        };
        if (view.tracks.isEmpty()) {
            ui.catalogueScreens.showGrowing(view.folders.size(), drawFolders);
        } else {
            drawFolders.draw(0, view.folders.size());
            if (!view.folders.isEmpty()) ui.section("本文件夹的歌曲");
            ui.catalogueScreens.showTracks(view.tracks, false);
        }
    }

    /** Navigational rows take one tap or keyboard focus, including the trailing chevron. */
    private void libraryLink(String icon, TidalClient.Track coverTrack, String title, String detail, Runnable open) {
        ui.content.addView(linkRow(icon, coverTrack, title, detail, open));
    }

    private LinearLayout linkRow(String icon, TidalClient.Track coverTrack, String title, String detail, Runnable open) {
        LinearLayout row = ui.entry(title, detail, "", open);
        ImageView symbol = (ImageView) row.getChildAt(0);
        if (coverTrack != null) {
            ui.artwork.load(symbol, coverTrack, 160);
        } else {
            symbol.setScaleType(ImageView.ScaleType.CENTER);
            symbol.setImageDrawable(new PlayerIcon(icon, ACCENT, ui.dp(20)));
        }
        ImageView next = new ImageView(ui);
        next.setImageDrawable(new PlayerIcon("forward", MUTED, ui.dp(16)));
        next.setScaleType(ImageView.ScaleType.CENTER);
        next.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(next, new LinearLayout.LayoutParams(ui.dp(32), ui.dp(32)));
        row.setFocusable(true);
        row.setContentDescription(title + "，" + detail);
        return row;
    }

    private void openFolder(String path) {
        ui.localFolder = path;
        ui.render();
    }

    /** Back from a folder: to its parent, or out of the folder tree. True when handled. */
    boolean folderBack(LocalLibrary library, boolean cloudMode) {
        if (ui.localTab != FOLDER_TAB || ui.localFolder == null) return false;
        // The cloud root is the first component. Rebuilding it from every track
        // on the UI thread made Back as expensive as opening the library.
        List<String> roots = cloudMode ? java.util.Collections.singletonList(cloudRootOf(ui.localFolder))
                : roots(library, java.util.Collections.emptyList(), false);
        ui.localFolder = LibraryInsights.up(ui.localFolder, roots);
        ui.render();
        return true;
    }

    // ───────────── smart playlists ─────────────

    /** Smart playlists, above the user's playlists in the 「歌单」 tab. */
    void smartSection() {
        ui.section("智能歌单");
        for (LibraryInsights.Smart kind : LibraryInsights.Smart.values()) {
            libraryLink("queue", null, kind.title, kind.about, () -> {
                ui.pushCurrentForBack();
                ui.localSmart = kind;
                ui.render();
            });
        }
        ui.section("我的歌单");
    }

    /** One smart playlist's songs; the listening log is read off the main thread. */
    void smartPage(LocalLibrary library) {
        LibraryInsights.Smart kind = ui.localSmart;
        ui.content.addView(ui.text(kind.about + " · 随曲库和聆听记录自动更新", 13, MUTED, false));
        TextView loading = ui.text("正在整理…", 13, ACCENT, false);
        ui.content.addView(loading);
        LinearLayout destination = ui.content;
        List<TidalClient.Track> all = library.search("", null);
        android.content.Context context = ui.getApplicationContext();
        ui.worker.submit(() -> {
            List<ListeningLog.Entry> log = ListeningLog.get(context).entries();
            List<TidalClient.Track> tracks = LibraryInsights.smart(kind, all, log, System.currentTimeMillis());
            ui.runOnUiThread(() -> {
                if (ui.isDestroyed() || ui.content != destination || ui.localSmart != kind) return;
                destination.removeView(loading);
                if (tracks.isEmpty()) {
                    ui.empty("暂时没有歌曲", kind == LibraryInsights.Smart.MOST || kind == LibraryInsights.Smart.FORGOTTEN
                            ? "多听一段时间后，这里会根据聆听记录自动生成。" : "");
                    return;
                }
                destination.addView(ui.text(tracks.size() + " 首歌曲", 13, MUTED, false));
                ui.catalogueScreens.showTracks(tracks, false);
            });
        });
    }

    // ───────────── duplicates ─────────────

    void duplicatesPage() {
        LocalLibrary library = ui.playback == null ? null : ui.playback.localLibrary;
        if (library == null) return;
        ui.content.addView(ui.text("同一首歌（歌名、艺人相同，时长相差 3 秒以内）的多个文件。每组第一份音质最好，建议保留。"
                + "删除会移除手机上的文件。", 13, MUTED, false));
        TextView loading = ui.text("正在查找重复歌曲…", 13, ACCENT, false);
        ui.content.addView(loading);
        LinearLayout destination = ui.content;
        List<TidalClient.Track> all = library.search("", null);
        ui.worker.submit(() -> {
            List<List<TidalClient.Track>> groups = LibraryInsights.duplicates(all);
            ui.runOnUiThread(() -> {
                if (ui.isDestroyed() || ui.content != destination || ui.page != Page.DUPLICATES) return;
                destination.removeView(loading);
                showDuplicates(groups);
            });
        });
    }

    private void showDuplicates(List<List<TidalClient.Track>> groups) {
        if (groups.isEmpty()) {
            ui.empty("没有重复歌曲", "曲库里每首歌只有一份。");
            return;
        }
        if (ui.playback == null) return;
        LocalLibrary library = ui.playback.localLibrary;
        List<TidalClient.Track> extra = new ArrayList<>();
        int locked = 0;
        long bytes = 0;
        for (List<TidalClient.Track> group : groups) {
            for (int i = 1; i < group.size(); i++) {
                if (!library.deletable(group.get(i))) {
                    locked++;
                    continue;
                }
                extra.add(group.get(i));
                bytes += group.get(i).payload.optLong("scan_size");
            }
        }
        String freed = bytes > 0 ? "，可释放约 " + megabytes(bytes) : "";
        ui.section(groups.size() + " 首歌有重复 · 可删除 " + extra.size() + " 个文件" + freed);
        if (locked > 0) {
            ui.content.addView(ui.text(locked + " 个文件不在扫描的音乐文件夹里（单独选择的文件、WebDAV 或 SMB），"
                    + "这里不能删除。", 12, MUTED, false));
        }
        if (!extra.isEmpty()) {
            ui.content.addView(ui.toolbar(ui.primary("每组只保留最好的一份", () -> confirmDelete(extra))));
        }
        for (List<TidalClient.Track> group : groups) {
            LinearLayout box = ui.panel(group.get(0).title, group.get(0).artist);
            for (int i = 0; i < group.size(); i++) {
                TidalClient.Track copy = group.get(i);
                LinearLayout line = ui.row();
                line.setGravity(Gravity.CENTER_VERTICAL);
                line.setPadding(0, ui.dp(3), 0, ui.dp(3));
                LinearLayout info = ui.column();
                info.addView(ui.single((i == 0 ? "✓ 保留 · " : "") + describe(copy), 13, i == 0 ? GOLD : INK, i == 0));
                info.addView(ui.single(copy.album.isEmpty() ? copy.payload.optString("file_name") : copy.album + " · "
                        + copy.payload.optString("file_name"), 11, MUTED, false));
                line.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
                line.addView(ui.action("试听", "试听 " + copy.title, () ->
                        ui.catalogueScreens.playList(java.util.Collections.singletonList(copy), 0, false)));
                if (i > 0 && library.deletable(copy)) {
                    line.addView(ui.action("删除", "删除这个文件", () ->
                            confirmDelete(java.util.Collections.singletonList(copy))));
                } else if (i > 0) {
                    line.addView(ui.text("不能删除", 11, MUTED, false));
                }
                box.addView(line);
            }
        }
    }

    static String describe(TidalClient.Track track) {
        String name = track.payload.optString("file_name");
        int dot = name.lastIndexOf('.');
        String format = dot >= 0 ? name.substring(dot + 1).toUpperCase(java.util.Locale.ROOT) : "";
        StringBuilder text = new StringBuilder(format.isEmpty() ? "音频" : format);
        text.append(track.payload.optBoolean("lossless") ? " · 无损" : " · 有损");
        long size = track.payload.optLong("scan_size");
        if (size > 0) text.append(" · ").append(megabytes(size));
        long duration = track.payload.optLong("duration");
        if (duration > 0) text.append(" · ").append(UiKit.formatTime(duration * 1000));
        return text.toString();
    }

    static String megabytes(long bytes) {
        return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1048576.0);
    }

    private void confirmDelete(List<TidalClient.Track> copies) {
        if (copies.isEmpty()) return;
        new AlertDialog.Builder(ui).setTitle("删除 " + copies.size() + " 个重复文件？")
                .setMessage("文件会从手机上删除，无法恢复。每首歌音质最好的那一份会保留。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (dialog, which) -> delete(copies)).show();
    }

    private void delete(List<TidalClient.Track> copies) {
        PlaybackService playback = ui.playback;
        if (playback == null) return;
        LocalLibrary library = playback.localLibrary;
        ui.toast("正在删除 " + copies.size() + " 个文件…");
        ui.worker.submit(() -> {
            java.util.Set<Long> deleted = new java.util.HashSet<>();
            int failed = 0;
            String reason = "";
            for (TidalClient.Track copy : copies) {
                try {
                    library.deleteFile(copy.id);
                    deleted.add(copy.id);
                } catch (Exception problem) {
                    failed++;
                    if (reason.isEmpty()) reason = UiKit.readable(problem);
                }
            }
            int missed = failed;
            String why = reason;
            ui.runOnUiThread(() -> {
                if (!deleted.isEmpty() && ui.playback != null) ui.playback.filesDeleted(deleted);
                if (ui.isDestroyed()) return;
                if (missed == 0) {
                    ui.toast("已删除 " + deleted.size() + " 个文件");
                } else {
                    // A dialog, not a toast: the reason has to be read to be fixed.
                    new AlertDialog.Builder(ui).setTitle(deleted.isEmpty() ? "文件没有删除" : "部分文件没有删除")
                            .setMessage("已删除 " + deleted.size() + " 个，" + missed + " 个没有删除。\n\n原因：" + why)
                            .setPositiveButton("知道了", null).show();
                }
                if (ui.page == Page.DUPLICATES) ui.render();
            });
        });
    }

    // ───────────── listening statistics ─────────────

    LibraryInsights.Period statsPeriod = LibraryInsights.Period.MONTH;

    void statsPage() {
        LibraryInsights.Period[] periods = LibraryInsights.Period.values();
        String[] names = new String[periods.length];
        for (int i = 0; i < periods.length; i++) names[i] = periods[i].label;
        LinearLayout.LayoutParams filter = new LinearLayout.LayoutParams(-1, -2);
        filter.bottomMargin = ui.dp(8);
        ui.content.addView(ui.pills(names, statsPeriod.ordinal(), index -> {
            statsPeriod = periods[index];
            ui.render();
        }), filter);
        TextView loading = ui.text("正在统计…", 13, ACCENT, false);
        ui.content.addView(loading);
        LinearLayout destination = ui.content;
        LibraryInsights.Period period = statsPeriod;
        android.content.Context context = ui.getApplicationContext();
        ui.worker.submit(() -> {
            long now = System.currentTimeMillis();
            TimeZone zone = TimeZone.getDefault();
            LibraryInsights.Stats stats = LibraryInsights.stats(ListeningLog.get(context).entries(),
                    LibraryInsights.periodStart(period, now, zone), now, zone);
            ui.runOnUiThread(() -> {
                if (ui.isDestroyed() || ui.content != destination || statsPeriod != period) return;
                destination.removeView(loading);
                showStats(stats, period);
            });
        });
    }

    private void showStats(LibraryInsights.Stats stats, LibraryInsights.Period period) {
        if (stats.seconds < 60) {
            ui.empty(period.label + "还没有聆听记录", "播放过的歌会记在本机，统计完全离线。");
            return;
        }
        LinearLayout summary = ui.panel(LibraryInsights.hoursText(stats.seconds), period.label + "的聆听时长");
        summary.addView(ui.text(stats.plays + " 次播放 · " + stats.songs + " 首不同的歌 · " + stats.days + " 天有聆听",
                14, INK, false));
        if (stats.peakHour >= 0) {
            summary.addView(ui.text("最常在 " + stats.peakHour + ":00–" + (stats.peakHour + 1) + ":00 听歌",
                    13, MUTED, false));
        }
        summary.addView(hourChart(stats.hours));
        ranking("最常听的歌", stats.topSongs);
        ranking("最常听的专辑", stats.topAlbums);
        ranking("最常听的艺人", stats.topArtists);
        ui.content.addView(ui.text("统计来自本机的聆听记录（保留约 400 天），不上传。", 12, MUTED, false));
    }

    /** Listening per hour of the day as 24 small bars. */
    private LinearLayout hourChart(double[] hours) {
        LinearLayout chart = ui.row();
        chart.setGravity(Gravity.BOTTOM);
        chart.setPadding(0, ui.dp(10), 0, ui.dp(2));
        double peak = 0;
        for (double value : hours) peak = Math.max(peak, value);
        int height = ui.dp(48);
        for (int hour = 0; hour < 24; hour++) {
            android.view.View bar = new android.view.View(ui);
            bar.setBackground(ui.shape(hours[hour] == peak && peak > 0 ? GOLD : ACCENT, 2));
            int barHeight = peak <= 0 ? 0 : (int) Math.max(hours[hour] > 0 ? ui.dp(2) : 0, height * hours[hour] / peak);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, barHeight, 1);
            params.setMarginEnd(ui.dp(1));
            chart.addView(bar, params);
        }
        chart.setMinimumHeight(height);
        chart.setContentDescription("一天中各时段的聆听时长");
        LinearLayout box = ui.column();
        box.addView(chart, new LinearLayout.LayoutParams(-1, height + ui.dp(12)));
        LinearLayout axis = ui.row();
        for (String label : new String[] {"0 点", "6 点", "12 点", "18 点", "24 点"}) {
            TextView text = ui.text(label, 10, MUTED, false);
            text.setGravity(label.startsWith("0") ? Gravity.START : label.startsWith("24") ? Gravity.END : Gravity.CENTER);
            axis.addView(text, new LinearLayout.LayoutParams(0, -2, 1));
        }
        box.addView(axis);
        return box;
    }

    private void ranking(String title, List<LibraryInsights.Ranked> items) {
        if (items.isEmpty()) return;
        ui.section(title);
        for (int i = 0; i < items.size(); i++) {
            LibraryInsights.Ranked item = items.get(i);
            LinearLayout line = ui.row();
            line.setGravity(Gravity.CENTER_VERTICAL);
            line.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4));
            TextView rank = ui.text(String.valueOf(i + 1), 15, i < 3 ? GOLD : MUTED, true);
            rank.setGravity(Gravity.CENTER);
            line.addView(rank, new LinearLayout.LayoutParams(ui.dp(28), -2));
            LinearLayout info = ui.column();
            info.addView(ui.single(item.name, 14, INK, true));
            if (!item.detail.isEmpty()) info.addView(ui.single(item.detail, 12, MUTED, false));
            line.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
            line.addView(ui.text(item.plays + " 次 · " + Math.round(item.minutes) + " 分钟", 12, MUTED, false));
            ui.content.addView(line);
        }
    }
}
