package com.tidalgui.player;

import android.app.AlertDialog;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.media3.common.util.UnstableApi;
import com.tidalgui.player.LocalLibrary.LocalGroup;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;
import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.BG;
import static com.tidalgui.player.ListeningRoomColors.GOLD;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.RAISED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/** Part of {@link MainActivity}: LocalLibraryScreens. */
@UnstableApi
final class LocalLibraryScreens {
    final MainActivity ui;

    LocalLibraryScreens(MainActivity ui) {
        this.ui = ui;
    }

    static final java.util.regex.Pattern YEAR_KEY = java.util.regex.Pattern.compile("(19|20)\\d{2}");
    private static final ThreadLocal<Object> NAME_LATIN = new ThreadLocal<>();

    String filterGenre = "";
    String filterCountry = "";
    String filterArtist = "";
    String filterDecade = "";
    /** Cloud library: show only songs cached on the phone. Null follows the network (on when offline). */
    Boolean filterCachedChoice;
    /** Cached song ids while only cached songs are shown (read once per list, not per song); else null. */
    private java.util.Set<Long> cachedIdsForFilter;

    /** Whether the cloud library shows only the songs that play without a network. */
    boolean cachedOnly() {
        if (PureLocal.on(ui) || !MediaServerClient.isActive(ui)) return false;
        return filterCachedChoice != null ? filterCachedChoice : !CloudOfflineCache.isOnline(ui);
    }

    boolean hasFacetFilters() {
        return !filterGenre.isEmpty() || !filterCountry.isEmpty()
                || !filterArtist.isEmpty() || !filterDecade.isEmpty() || cachedOnly();
    }

    /** Part of the list cache key: the filter, and how many songs are cached while it is on. */
    private String cachedFilterKey() {
        return cachedOnly() ? "cached:" + CloudOfflineCache.totalCacheStats(ui).cachedCount : "";
    }

    private boolean matchesFacetFilters(TidalClient.Track t) {
        if (cachedIdsForFilter != null && !CloudOfflineCache.isCachedId(cachedIdsForFilter, t)) return false;
        if (!filterGenre.isEmpty()) {
            String g = LocalLibrary.trackGenre(t);
            if ("__empty__".equals(filterGenre)) {
                if (!g.isEmpty()) return false;
            } else if (!g.equalsIgnoreCase(filterGenre)) {
                return false;
            }
        }
        if (!filterCountry.isEmpty()) {
            if (!LocalLibrary.trackCountry(t).equalsIgnoreCase(filterCountry)) return false;
        }
        if (!filterArtist.isEmpty()) {
            String target = filterArtist.toLowerCase(Locale.ROOT);
            String a1 = t.artist == null ? "" : t.artist.toLowerCase(Locale.ROOT);
            String a2 = t.payload == null ? "" : t.payload.optString("album_artist", "").toLowerCase(Locale.ROOT);
            if (!a1.contains(target) && !a2.contains(target)) return false;
        }
        if (!filterDecade.isEmpty()) {
            if (!LocalLibrary.trackDecade(t).equals(filterDecade)) return false;
        }
        return true;
    }

    private void addFacetFilterStrip(LocalLibrary library) {
        HorizontalScrollView scroll = new HorizontalScrollView(ui);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout strip = ui.row();
        strip.setGravity(Gravity.CENTER_VERTICAL);
        strip.setPadding(0, ui.dp(2), 0, ui.dp(8));

        if (!PureLocal.on(ui) && MediaServerClient.isActive(ui)) {
            boolean cachedOnly = cachedOnly();
            strip.addView(facetChip("离线", cachedOnly ? "仅已缓存" : "全部", cachedOnly, () -> {
                filterCachedChoice = !cachedOnly;
                ui.render();
            }));
        }
        strip.addView(facetChip("流派", filterGenre.isEmpty() ? "全部" : ("__empty__".equals(filterGenre) ? "未分类" : filterGenre),
                !filterGenre.isEmpty(), () -> openFacetPicker(library, "genre", "筛选流派", filterGenre)));
        strip.addView(facetChip("地区", filterCountry.isEmpty() ? "全部" : filterCountry,
                !filterCountry.isEmpty(), () -> openFacetPicker(library, "country", "筛选国家/地区", filterCountry)));
        strip.addView(facetChip("歌手", filterArtist.isEmpty() ? "全部" : filterArtist,
                !filterArtist.isEmpty(), () -> openFacetPicker(library, "artist", "搜索或选择歌手", filterArtist)));
        strip.addView(facetChip("年代", filterDecade.isEmpty() ? "全部" : filterDecade,
                !filterDecade.isEmpty(), () -> openFacetPicker(library, "decade", "筛选年代", filterDecade)));
        if (hasFacetFilters()) {
            Button clr = ui.action("清除", "清除全部筛选", () -> {
                filterGenre = "";
                filterCountry = "";
                filterArtist = "";
                filterDecade = "";
                filterCachedChoice = CloudOfflineCache.isOnline(ui) ? null : Boolean.FALSE;
                ui.render();
            });
            clr.setTextSize(11.5f);
            clr.setTextColor(ACCENT);
            strip.addView(clr);
        }
        scroll.addView(strip);
        ui.content.addView(scroll);
    }

    private Button facetChip(String prefix, String value, boolean active, Runnable onTap) {
        Button btn = new Button(ui);
        btn.setAllCaps(false);
        btn.setSingleLine(true);
        btn.setText(prefix + " · " + value + " ▾");
        btn.setTextSize(11.5f);
        btn.setTextColor(active ? BG : INK);
        btn.setMinHeight(0);
        btn.setMinimumHeight(ui.dp(30));
        btn.setMinWidth(0);
        btn.setPadding(ui.dp(10), 0, ui.dp(10), 0);
        btn.setBackground(active ? ui.shape(ACCENT, 15) : ui.shapeWithStroke(SURFACE, RAISED, 1, 15));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, ui.dp(30));
        lp.rightMargin = ui.dp(6);
        btn.setLayoutParams(lp);
        btn.setOnClickListener(v -> onTap.run());
        return btn;
    }

    private void openFacetPicker(LocalLibrary library, String field, String title, String currentVal) {
        List<TidalClient.Track> all = library.searchPopular("");
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, String> labels = new HashMap<>();
        int emptyCount = 0;
        for (TidalClient.Track t : all) {
            if ("genre".equals(field)) {
                String g = LocalLibrary.trackGenre(t);
                if (g.isEmpty()) { emptyCount++; continue; }
                String k = g.toLowerCase(Locale.ROOT);
                counts.put(k, counts.getOrDefault(k, 0) + 1);
                if (!labels.containsKey(k)) labels.put(k, g);
            } else if ("country".equals(field)) {
                String c = LocalLibrary.trackCountry(t);
                if (c.isEmpty()) continue;
                String k = c.toLowerCase(Locale.ROOT);
                counts.put(k, counts.getOrDefault(k, 0) + 1);
                if (!labels.containsKey(k)) labels.put(k, c);
            } else if ("artist".equals(field)) {
                String raw = t.payload.optString("album_artist", "").trim();
                if (raw.isEmpty()) raw = t.artist == null ? "" : t.artist.trim();
                for (String a : LocalLibrary.splitArtists(raw)) {
                    String k = a.toLowerCase(Locale.ROOT);
                    if (k.isEmpty()) continue;
                    counts.put(k, counts.getOrDefault(k, 0) + 1);
                    if (!labels.containsKey(k)) labels.put(k, a);
                }
            } else if ("decade".equals(field)) {
                String d = LocalLibrary.trackDecade(t);
                if (d.isEmpty()) continue;
                counts.put(d, counts.getOrDefault(d, 0) + 1);
                labels.put(d, d);
            }
        }
        List<Map.Entry<String, Integer>> ranked = new ArrayList<>(counts.entrySet());
        if ("decade".equals(field)) {
            ranked.sort((a, b) -> b.getKey().compareTo(a.getKey()));
        } else {
            ranked.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        }

        List<String[]> options = new ArrayList<>();
        options.add(new String[]{"", "全部"});
        for (Map.Entry<String, Integer> e : ranked) {
            String val = labels.get(e.getKey());
            options.add(new String[]{val, val + " (" + e.getValue() + ")"});
        }
        if ("genre".equals(field) && emptyCount > 0) {
            options.add(new String[]{"__empty__", "未分类流派 (" + emptyCount + ")"});
        }

        LinearLayout box = ui.column();
        box.setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(4));
        EditText search = new EditText(ui);
        search.setHint("输入关键词搜索" + title.replace("筛选", "") + "…");
        search.setSingleLine(true);
        search.setTextColor(INK);
        search.setHintTextColor(MUTED);
        box.addView(search);

        android.widget.ListView listView = new android.widget.ListView(ui);
        List<String[]> visible = new ArrayList<>(options);
        List<String> visibleLabels = new ArrayList<>();
        for (String[] o : visible) visibleLabels.add(o[1]);
        android.widget.ArrayAdapter<String> adapter = new android.widget.ArrayAdapter<>(
                ui, android.R.layout.simple_list_item_1, visibleLabels);
        listView.setAdapter(adapter);
        box.addView(listView, new LinearLayout.LayoutParams(-1, ui.dp(340)));

        AlertDialog dialog = new AlertDialog.Builder(ui)
                .setTitle(title)
                .setView(box)
                .setNegativeButton("取消", null)
                .create();

        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                String q = s == null ? "" : s.toString().trim().toLowerCase(Locale.ROOT);
                visible.clear();
                visibleLabels.clear();
                for (String[] o : options) {
                    if (q.isEmpty() || o[0].toLowerCase(Locale.ROOT).contains(q)
                            || o[1].toLowerCase(Locale.ROOT).contains(q)) {
                        visible.add(o);
                        visibleLabels.add(o[1]);
                    }
                }
                if (!q.isEmpty() && visible.isEmpty()) {
                    visible.add(new String[]{s.toString().trim(), "按「" + s.toString().trim() + "」筛选"});
                    visibleLabels.add("按「" + s.toString().trim() + "」筛选");
                }
                adapter.notifyDataSetChanged();
            }
        });

        listView.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= visible.size()) return;
            String chosen = visible.get(position)[0];
            if ("genre".equals(field)) filterGenre = chosen;
            else if ("country".equals(field)) filterCountry = chosen;
            else if ("artist".equals(field)) filterArtist = chosen;
            else if ("decade".equals(field)) filterDecade = chosen;
            dialog.dismiss();
            ui.render();
        });
        dialog.show();
    }

    static int displayIndexForTab(int tab) {
        return Math.max(0, Math.min(MainActivity.LIBRARY_TABS.length - 1, tab));
    }

    void localMusic() {
        if (ui.remoteScreens.remoteMode()) {
            ui.remoteScreens.remoteLibraryPage(true);
            return;
        }
        if (ui.playback == null) return;
        LocalLibrary library = ui.activeLibrary();
        if (ui.localSmart != null) {
            ui.libraryScreens.smartPage(library);
            return;
        }
        if (ui.localPlaylist != null || ui.localGroup != null) {
            showDetail(library, ui.localPlaylist, ui.localGroup);
            return;
        }

        pinLibraryTabs();
        browseLibrary(library);
    }

    void browseLibrary(LocalLibrary library) {
        boolean cloudMode = !PureLocal.on(ui) && MediaServerClient.isActive(ui);
        if (library == null || !library.isReady()) {
            ui.panel("正在加载曲库缓存…", "正在后台读取曲目索引，请稍候…");
            return;
        }
        LinearLayout meta = ui.row();
        meta.setGravity(Gravity.CENTER_VERTICAL);
        meta.setPadding(0, 0, 0, ui.dp(4));
        int totalTracks = library.popularSize();
        String folderInfo = cloudMode
                ? (Math.max(1, MediaServerClient.standardSourcesCount(ui)) + " 个网络源")
                : (library.standardFolders().size() + " 个目录");
        TextView info = ui.text(totalTracks + " 首歌曲 · " + folderInfo, 13, MUTED, false);
        meta.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        if (ui.localTab == 0 && totalTracks > 0) {
            Button sort = ui.action("排序 · " + MainActivity.LIBRARY_SORTS[ui.localSort], "歌曲排序", this::chooseLocalSort);
            sort.setTextSize(12);
            meta.addView(sort);
        }
        if (cloudMode) {
            CloudOfflineCache.Stats oc = CloudOfflineCache.totalCacheStats(ui);
            if (MediaServerClient.canDownload(ui) || oc.cachedCount > 0) {
                Button offBtn = ui.action(oc.cachedCount > 0 ? "已离线(" + oc.cachedCount + ")" : "离线缓存",
                        "查看与播放已离线缓存的云端专辑",
                        () -> MediaServerClient.showOfflineCacheManager(ui));
                offBtn.setTextSize(12);
                meta.addView(offBtn);
            }
        }
        ui.content.addView(meta);
        if (!cloudMode && ui.localBusy) ui.content.addView(ui.text(ui.localScanProgress.isEmpty() ? "正在扫描音乐…" : ui.localScanProgress, 12, ACCENT, false));
        // The scan summary is shown once as a toast, not kept on the page.

        if (ui.localTab == 2) {
            ui.content.addView(ui.toolbar(
                    ui.withIcon(ui.secondary("新建歌单", () -> newLocalPlaylist(null)), "plus", ACCENT),
                    ui.secondary("导入 M3U", ui.importExport::pickPlaylistSource)));
            ui.libraryScreens.smartSection();
            prepareTab(library, Collections.singletonList("playlists"), meta, () -> {
                Map<String, Integer> playlists = library.playlistSizes();
                return ignored -> {
                    List<String> names = new ArrayList<>(playlists.keySet());
                    ui.catalogueScreens.showGrowing(names.size(), (from, to) -> {
                        for (int i = from; i < to; i++) {
                            String name = names.get(i);
                            ui.content.addView(ui.entry(name, playlists.get(name) + " 首歌曲", "", () -> {
                                ui.localPlaylist = name;
                                ui.render();
                            }));
                        }
                    });
                };
            });
        } else if (ui.localTab == LibraryScreens.FOLDER_TAB) {
            if (cloudMode) {
                LinearLayout cloudInfo = ui.panel("当前处于云端模式", "云端曲库已自动整理为专辑、歌曲与艺人视图。如需按本机物理目录浏览，请点右上角「☁️ 云端」切回本机。");
                cloudInfo.addView(ui.toolbar(ui.primary("查看云端专辑", () -> { ui.localTab = 1; ui.render(); }),
                        ui.secondary("切回本机", () -> MediaServerClient.switchMode(ui, false))));
            } else {
                String path = ui.localFolder;
                prepareTab(library, Arrays.asList("folder", path), meta, () -> {
                    LibraryScreens.FolderPage folder = LibraryScreens.prepareFolder(library, path);
                    return ignored -> ui.libraryScreens.folderTab(path, folder);
                });
            }
        } else if (totalTracks == 0) {
            if (cloudMode) {
                LinearLayout empty = ui.panel(MediaServerClient.isSyncing() ? "正在加载云端曲库…" : "云端曲库暂无曲目",
                        "正在后台自动同步云端无损曲库。");
                if (!MediaServerClient.isSyncing()) {
                    empty.addView(ui.toolbar(
                            ui.withIcon(ui.primary("刷新", () -> MediaServerClient.syncWithUi(ui, true)), "refresh", BG)));
                }
            } else if (MediaServerClient.isCloudAuthorized(ui)) {
                LinearLayout empty = ui.panel("添加本地音乐", "导入本机歌曲，或点击右上角「📱 本机」一键切到云端曲库串流播放。");
                empty.addView(ui.toolbar(ui.withIcon(ui.primary("扫描文件夹", ui.importExport::pickFolder), "folder", BG),
                        ui.secondary("一键切到云端", () -> MediaServerClient.switchMode(ui, true))));
            } else {
                LinearLayout empty = ui.panel("添加本地音乐", "导入本机歌曲；登录已获云端授权的播放器账号后，将自动开启云端媒体。");
                empty.addView(ui.toolbar(ui.withIcon(ui.primary("扫描文件夹", ui.importExport::pickFolder), "folder", BG)));
            }
        } else if (ui.localTab == 0) {
            addFacetFilterStrip(library);
            int order = ui.localSort;
            String fKey = filterGenre + "|" + filterCountry + "|" + filterArtist + "|" + filterDecade + "|" + cachedFilterKey();
            prepareTab(library, Arrays.asList("popular-songs", order, fKey), meta, () -> {
                List<TidalClient.Track> tracks = library.searchPopular("");
                if (hasFacetFilters()) {
                    cachedIdsForFilter = cachedOnly() ? CloudOfflineCache.cachedIds(ui) : null;
                    tracks.removeIf(t -> !matchesFacetFilters(t));
                }
                sortLocal(tracks, order);
                return ignored -> {
                    if (hasFacetFilters()) {
                        ui.content.addView(ui.text("筛选结果：" + tracks.size() + " 首歌曲", 12, GOLD, false));
                    }
                    ui.catalogueScreens.showTracks(tracks, false);
                };
            });
        } else {
            int category = ui.localTab;
            if (category == 1) addFacetFilterStrip(library);
            String fKey = category == 1 ? (filterGenre + "|" + filterCountry + "|" + filterArtist + "|" + filterDecade + "|" + cachedFilterKey()) : "";
            prepareTab(library, Arrays.asList("popular-groups", category, fKey), meta, () -> {
                List<LocalGroup> rawGroups;
                if (category == 1 && hasFacetFilters()) {
                    List<TidalClient.Track> filtered = library.searchPopular("");
                    cachedIdsForFilter = cachedOnly() ? CloudOfflineCache.cachedIds(ui) : null;
                    filtered.removeIf(t -> !matchesFacetFilters(t));
                    Map<String, LocalGroup> byAlb = new LinkedHashMap<>();
                    for (TidalClient.Track t : filtered) {
                        LocalGroup cand = LocalLibrary.groupFor(t, 1);
                        LocalGroup g = byAlb.get(cand.key);
                        if (g == null) {
                            g = cand;
                            byAlb.put(g.key, g);
                        }
                        g.members.add(t);
                    }
                    rawGroups = new ArrayList<>(byAlb.values());
                    java.text.Collator collator = java.text.Collator.getInstance();
                    rawGroups.sort((a, b) -> collator.compare(a.label, b.label));
                } else {
                    rawGroups = library.cachedPopularGroups(category);
                }
                IndexedGroups groups = new IndexedGroups(rawGroups, category);
                return toolbar -> {
                    if (category == 1 && hasFacetFilters()) {
                        ui.content.addView(ui.text("筛选结果：" + groups.groups.size() + " 张专辑", 12, GOLD, false));
                    }
                    showGroups(toolbar, groups, category);
                };
            });
        }
    }

    private String artistDetailKey = "";
    private int artistDetailTab = 0;

    private void showDetail(LocalLibrary library, String playlist, LocalGroup selected) {
        if (playlist != null) {
            ui.content.addView(ui.toolbar(ui.secondary("导出 M3U", ui.importExport::pickPlaylistDestination),
                    ui.secondary("删除歌单", this::deleteLocalPlaylist)));
        }
        int category = selected == null ? -1 : selected.category;
        String group = selected == null ? null : selected.key;
        int order = ui.localSort;
        prepareTab(library, Arrays.asList("detail", playlist, category, group, order), null, () -> {
            List<TidalClient.Track> tracks = playlist == null
                    ? library.cachedPopularGroupMembers(category, group) : library.search("", playlist);
            if (playlist != null && selected != null) {
                tracks.removeIf(track -> !LocalLibrary.inGroup(track, group, category));
            }
            if (category == 1) sortAlbum(tracks);
            else if (selected != null) sortLocal(tracks, order);
            List<LocalGroup> artistAlbums = (playlist == null && (category == 3 || category == 4))
                    ? buildArtistAlbums(tracks) : null;
            return ignored -> {
                if (tracks.isEmpty()) {
                    ui.empty("暂无歌曲", playlist != null ? "从本地歌曲的更多菜单加入曲目。" : "");
                } else if (category == 1) {
                    renderAlbumDetailView(tracks, selected.label);
                } else if (playlist == null && (category == 3 || category == 4)) {
                    renderArtistDetailView(tracks, artistAlbums, selected);
                } else {
                    ui.content.addView(ui.text(tracks.size() + " 首歌曲", 13, MUTED, false));
                    ui.catalogueScreens.showTracks(tracks, false);
                }
            };
        });
    }

    private List<LocalGroup> buildArtistAlbums(List<TidalClient.Track> tracks) {
        java.util.Map<String, LocalGroup> byAlbum = new LinkedHashMap<>();
        for (TidalClient.Track track : tracks) {
            LocalGroup alb = LocalLibrary.groupFor(track, 1);
            LocalGroup existing = byAlbum.get(alb.key);
            if (existing == null) {
                existing = alb;
                byAlbum.put(alb.key, existing);
            }
            existing.members.add(track);
        }
        List<LocalGroup> albums = new ArrayList<>(byAlbum.values());
        for (LocalGroup alb : albums) sortAlbum(alb.members);
        java.text.Collator collator = java.text.Collator.getInstance();
        albums.sort((a, b) -> {
            String ya = albumYear(a);
            String yb = albumYear(b);
            if (!ya.equals(yb)) {
                if (ya.isEmpty()) return 1;
                if (yb.isEmpty()) return -1;
                return yb.compareTo(ya);
            }
            return collator.compare(a.label, b.label);
        });
        return albums;
    }

    private void renderArtistDetailView(List<TidalClient.Track> tracks, List<LocalGroup> albums, LocalGroup selected) {
        if (tracks.isEmpty()) return;
        String key = selected == null ? "" : selected.key;
        if (!key.equals(artistDetailKey)) {
            artistDetailKey = key;
            artistDetailTab = (albums != null && !albums.isEmpty()) ? 0 : 1;
        }
        if (albums == null || albums.isEmpty()) artistDetailTab = 1;

        TidalClient.Track sample = tracks.get(0);
        LinearLayout banner = ui.row();
        banner.setGravity(Gravity.CENTER_VERTICAL);
        banner.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        banner.setBackground(ui.shape(SURFACE, 12));

        ImageView avatar = ui.art(64);
        avatar.setBackground(ui.shape(RAISED, 32));
        avatar.setClipToOutline(true);
        avatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
        ui.artwork.loadPhoto(avatar, sample, 200);
        banner.addView(avatar, new LinearLayout.LayoutParams(ui.dp(64), ui.dp(64)));

        LinearLayout meta = ui.column();
        meta.setPadding(ui.dp(12), 0, 0, 0);
        String artistName = selected != null && !selected.label.isEmpty() ? selected.label : sample.artist;
        TextView nameView = ui.text(artistName, 17, INK, true);
        nameView.setMaxLines(2);
        nameView.setEllipsize(TextUtils.TruncateAt.END);
        ui.longPressToCopy(nameView, "艺人名", () -> artistName);
        meta.addView(nameView);

        int albumCount = albums == null ? 0 : albums.size();
        String summary = (albumCount > 0 ? albumCount + " 张专辑 · " : "") + tracks.size() + " 首歌曲";
        TextView infoView = ui.text(summary, 12, MUTED, false);
        infoView.setPadding(0, ui.dp(3), 0, 0);
        meta.addView(infoView);
        banner.addView(meta, new LinearLayout.LayoutParams(0, -2, 1));
        ui.content.addView(banner);

        Button playAll = ui.withIcon(ui.primary("播放全部", () -> ui.catalogueScreens.playList(tracks, 0, false)), "play", BG);
        Button shuffleAll = ui.withIcon(ui.secondary("随机播放", () -> ui.catalogueScreens.playList(tracks, 0, true)), "shuffle", ACCENT);
        ui.content.addView(ui.toolbar(playAll, shuffleAll));

        if (albumCount > 0) {
            LinearLayout switcher = ui.row();
            switcher.setPadding(0, ui.dp(2), 0, ui.dp(10));
            String[] tabLabels = {"专辑 (" + albumCount + ")", "全部歌曲 (" + tracks.size() + ")"};
            for (int i = 0; i < tabLabels.length; i++) {
                final int tabIndex = i;
                boolean active = artistDetailTab == tabIndex;
                TextView pill = ui.text(tabLabels[i], 13, active ? BG : MUTED, true);
                pill.setGravity(Gravity.CENTER);
                pill.setBackground(ui.shape(active ? ACCENT : SURFACE, 10));
                pill.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
                pill.setOnClickListener(v -> {
                    if (artistDetailTab != tabIndex) {
                        artistDetailTab = tabIndex;
                        ui.render();
                    }
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
                if (i > 0) lp.leftMargin = ui.dp(8);
                switcher.addView(pill, lp);
            }
            ui.content.addView(switcher);
        }

        if (artistDetailTab == 0 && albums != null && !albums.isEmpty()) {
            int columns = 3;
            for (int i = 0; i < albums.size(); i += columns) {
                LinearLayout row = ui.row();
                for (int c = 0; c < columns; c++) {
                    int idx = i + c;
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
                    if (c > 0) lp.leftMargin = ui.dp(8);
                    lp.bottomMargin = ui.dp(8);
                    if (idx < albums.size()) {
                        LocalGroup alb = albums.get(idx);
                        String yr = albumYear(alb);
                        String sub = (yr.isEmpty() ? "" : yr + " · ") + alb.members.size() + " 首";
                        TidalClient.Track albSample = alb.members.get(0);
                        AlbumViews.Item item = new AlbumViews.Item(
                                alb.label,
                                sub,
                                image -> ui.artwork.load(image, albSample, 240),
                                image -> ui.artwork.load(image, albSample, 1280),
                                () -> openGroup(alb));
                        row.addView(ui.albumViews.card(item), lp);
                    } else {
                        row.addView(new View(ui), lp);
                    }
                }
                ui.content.addView(row);
            }
        } else {
            ui.catalogueScreens.showTracks(tracks, false);
        }
    }

    /** Category labels stay put while the library list scrolls. */
    private void pinLibraryTabs() {
        pinLibraryTabs(MainActivity.LIBRARY_TABS, ui.localTab, ui::switchLocalLibraryTab);
    }

    void pinLibraryTabs(String[] labels, int selected, UiKit.Choice choose) {
        HorizontalScrollView categories = ui.tabs(labels, selected, choose);
        if (labels == MainActivity.LIBRARY_TABS) localTabs = categories;
        categories.setBackgroundColor(BG);
        categories.getChildAt(0).setPadding(ui.dp(8), ui.dp(2), ui.dp(8), ui.dp(4));
        View anchor = ui.listStage != null ? ui.listStage : null;
        int index = anchor == null ? -1 : ui.root.indexOfChild(anchor);
        LinearLayout.LayoutParams bar = new LinearLayout.LayoutParams(-1, -2);
        if (index >= 0) ui.root.addView(categories, index, bar);
        else ui.content.addView(categories, 0, bar);
    }

    void libraryTools() {
        LocalLibrary library = ui.playback == null ? null : ui.playback.localLibrary;
        java.util.List<String> labels = new ArrayList<>();
        labels.add("已下载");
        if (library != null && library.hasStandardFolders()) labels.add(ui.localBusy ? "正在扫描…" : "更新音乐库");
        labels.add("补全歌词");
        labels.add("聆听统计");
        labels.add("重复歌曲");
        ActionSheet.show(ui, "音乐库", labels.toArray(new String[0]), which -> {
                    String choice = labels.get(which);
                    if ("已下载".equals(choice)) {
                        ui.offlineAlbum = null;
                        ui.open(Page.OFFLINE);
                    } else if ("更新音乐库".equals(choice) && library != null) {
                        ui.importExport.scanDirectories(library.standardFolders());
                    } else if ("聆听统计".equals(choice)) {
                        ui.open(Page.STATS);
                    } else if ("重复歌曲".equals(choice)) {
                        ui.open(Page.DUPLICATES);
                    } else if (choice.startsWith("正在")) {
                        ui.toast("正在扫描音乐…");
                    } else {
                        ui.trackExtras.showBatchLyricsFill();
                    }
                });
    }

    private static final class IndexedGroups {
        final List<LocalGroup> groups;
        final String[] keys;
        final LinkedHashMap<String, Integer> index = new LinkedHashMap<>();

        IndexedGroups(List<LocalGroup> groups, int category) {
            this.groups = groups;
            keys = new String[groups.size()];
            for (int i = 0; i < groups.size(); i++) {
                keys[i] = sectionKey(groups.get(i).label, category);
                if (!index.containsKey(keys[i])) index.put(keys[i], i);
            }
        }
    }

    /** Albums, artists and the other groupings, with an index along the side. */
    private void showGroups(LinearLayout meta, IndexedGroups data, int category) {
        List<LocalGroup> groups = data.groups;
        if (groups.isEmpty()) return;
        String[] keys = data.keys;
        boolean albums = category == 1;
        int albumView = albums ? ui.albumViews.mode() : AlbumViews.GRID;
        boolean slides = albumView == AlbumViews.SLIDES;
        if (albums) meta.addView(ui.albumViews.switcher());
        Button locate = ui.action("定位", "快速定位", () -> chooseGroup(groups, slides));
        locate.setTextSize(12);
        meta.addView(locate);
        if (slides) {
            ui.albumViews.slideshow(SLIDES_KEY, new AbstractList<AlbumViews.Item>() {
                @Override public AlbumViews.Item get(int index) { return albumItem(groups.get(index)); }
                @Override public int size() { return groups.size(); }
            });
            return;
        }
        int columns = albums ? (albumView == AlbumViews.LIST ? 1 : 3) : category == 3 ? 3 : 1;
        // Albums and artist grids flow on without letter headings, so rows stay full; the index
        // rail on the side still jumps to each letter.
        boolean headings = !albums && columns == 1;
        LinearLayout[] openRow = new LinearLayout[1];
        ui.catalogueScreens.showGrowing(groups.size(), (from, to) -> {
            int cursor = from;
            while (cursor < to) {
                boolean sectionStart = cursor == 0 || !keys[cursor].equals(keys[cursor - 1]);
                if (sectionStart && headings) {
                    TextView head = ui.text(keys[cursor], 12, GOLD, true);
                    head.setPadding(ui.dp(4), ui.dp(12), ui.dp(36), ui.dp(2));
                    ui.indexAnchors.put(cursor, head);
                    ui.content.addView(head);
                }
                if (albums && albumView == AlbumViews.LIST) {
                    View row = ui.albumViews.row(albumItem(groups.get(cursor)));
                    if (sectionStart) ui.indexAnchors.put(cursor, row);
                    ui.content.addView(row);
                    cursor++;
                    continue;
                }
                if (columns == 1) {
                    LocalGroup group = groups.get(cursor);
                    String detail = group.members.size() + " 首歌曲";
                    if (!group.detail.isEmpty()) detail = group.detail + " · " + detail;
                    ui.content.addView(ui.entry(group.label, detail, "", () -> openGroup(group)));
                    cursor++;
                    continue;
                }
                // Keep filling the last row when the next page of the list is drawn.
                LinearLayout gridRow = openRow[0];
                if (gridRow == null || gridRow.getChildCount() >= columns
                        || ui.content.getChildAt(ui.content.getChildCount() - 1) != gridRow) {
                    gridRow = ui.row();
                    gridRow.setWeightSum(columns);
                    gridRow.setPadding(0, 0, 0, ui.dp(albums ? 6 : 8));
                    ui.content.addView(gridRow);
                    openRow[0] = gridRow;
                }
                while (gridRow.getChildCount() < columns && cursor < to) {
                    // The index rail jumps to the row holding each letter's first entry.
                    if (cursor == 0 || !keys[cursor].equals(keys[cursor - 1])) ui.indexAnchors.put(cursor, gridRow);
                    LocalGroup group = groups.get(cursor);
                    LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(0, -2, 1);
                    if (gridRow.getChildCount() > 0) cell.leftMargin = ui.dp(albums ? 6 : 8);
                    gridRow.addView(albums ? albumCard(group) : artistCard(group), cell);
                    cursor++;
                }
            }
        });
        if (data.index.size() > 1) attachIndex(data.index);
    }

    void attachIndex(java.util.LinkedHashMap<String, Integer> index) {
        if (ui.listStage == null) return;
        boolean wide = false;
        for (String key : index.keySet()) if (key.length() > 1) wide = true;
        ui.content.setPadding(ui.content.getPaddingLeft(), ui.content.getPaddingTop(), ui.dp(wide ? 44 : 28), ui.content.getPaddingBottom());
        LinearLayout rail = ui.column();
        rail.setGravity(Gravity.CENTER_HORIZONTAL);
        rail.setPadding(0, ui.dp(4), ui.dp(2), ui.dp(4));
        for (java.util.Map.Entry<String, Integer> entry : index.entrySet()) {
            TextView tick = ui.text(entry.getKey(), wide ? 8 : 10, MUTED, true);
            tick.setGravity(Gravity.CENTER);
            tick.setIncludeFontPadding(false);
            tick.setContentDescription("定位到 " + entry.getKey());
            int at = entry.getValue();
            tick.setOnClickListener(v -> scrollToSection(at));
            rail.addView(tick, new LinearLayout.LayoutParams(-2, 0, 1));
        }
        ui.listStage.addView(rail, new android.widget.FrameLayout.LayoutParams(-2, -1, Gravity.END | Gravity.CENTER_VERTICAL));
    }

    void scrollToSection(int index) {
        ui.catalogueScreens.fillTo(index);
        View anchor = ui.indexAnchors.get(index);
        if (anchor == null || ui.listScroll == null) return;
        ui.listScroll.post(() -> ui.listScroll.smoothScrollTo(0, anchor.getTop()));
    }

    private static String sectionKey(String label, int category) {
        if (category == 6) {
            java.util.regex.Matcher year = YEAR_KEY.matcher(label == null ? "" : label);
            return year.find() ? year.group() : "#";
        }
        return indexLetter(label);
    }

    /** First letter for the library index. Chinese names use pinyin on Android 10 and later. */
    static String indexLetter(String label) {
        if (label == null) return "#";
        String trimmed = label.trim();
        if (trimmed.isEmpty()) return "#";
        char first = trimmed.charAt(0);
        if (first >= 'a' && first <= 'z') return String.valueOf(Character.toUpperCase(first));
        if (first >= 'A' && first <= 'Z') return String.valueOf(first);
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            try {
                android.icu.text.Transliterator latin = (android.icu.text.Transliterator) NAME_LATIN.get();
                if (latin == null) {
                    latin = android.icu.text.Transliterator.getInstance("Any-Latin; Latin-ASCII; Upper");
                    NAME_LATIN.set(latin);
                }
                int firstCpEnd = Character.offsetByCodePoints(trimmed, 0, 1);
                String converted = latin.transliterate(trimmed.substring(0, firstCpEnd));
                if (!converted.isEmpty()) trimmed = converted;
            } catch (Exception ignored) {}
        }
        int point = trimmed.codePointAt(0);
        if (point >= 'a' && point <= 'z') return String.valueOf((char) (point - 32));
        if (point >= 'A' && point <= 'Z') return String.valueOf((char) point);
        return "#";
    }

    static final String SLIDES_KEY = "local-albums";

    AlbumViews.Item albumItem(LocalGroup group) {
        TidalClient.Track sample = group.members.isEmpty() ? null : group.members.get(0);
        String detail = albumArtist(group);
        String genre = LocalLibrary.dominantField(group.members, "genre");
        String country = LocalLibrary.dominantField(group.members, "country");
        String year = albumYear(group);
        if (!genre.isEmpty()) detail += (detail.isEmpty() ? "" : " · ") + genre;
        if (!country.isEmpty() && !"欧美/国际".equals(country)) detail += (detail.isEmpty() ? "" : " · ") + country;
        if (!year.isEmpty()) detail += (detail.isEmpty() ? "" : " · ") + year;
        return new AlbumViews.Item(group.label, detail,
                sample == null ? null : image -> ui.artwork.load(image, sample, 240),
                sample == null ? null : image -> ui.artwork.load(image, sample, 1280),
                () -> openGroup(group));
    }

    LinearLayout albumCard(LocalGroup group) {
        return ui.albumViews.card(albumItem(group));
    }

    static String albumArtist(LocalGroup group) {
        if (group.members != null && group.members.size() > 1) {
            Map<String, Integer> counts = new LinkedHashMap<>();
            Map<String, String> labels = new HashMap<>();
            int total = 0;
            for (TidalClient.Track m : group.members) {
                String raw = m.payload.optString("album_artist", "").trim();
                if (raw.isEmpty() && m.artist != null) raw = m.artist.trim();
                if (raw.isEmpty()) continue;
                String k = raw.toLowerCase(Locale.ROOT);
                counts.put(k, counts.getOrDefault(k, 0) + 1);
                if (!labels.containsKey(k)) labels.put(k, raw);
                total++;
            }
            if (counts.size() > 1) {
                List<Map.Entry<String, Integer>> ranked = new ArrayList<>(counts.entrySet());
                ranked.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
                Map.Entry<String, Integer> top = ranked.get(0);
                if (top.getValue() * 2 >= total) return labels.get(top.getKey());
                if (ranked.size() <= 3) {
                    return labels.get(ranked.get(0).getKey()) + " / " + labels.get(ranked.get(1).getKey());
                }
                return labels.get(top.getKey()) + " 等 " + ranked.size() + " 位艺人";
            }
        }
        String artist = group.detail;
        if (artist.isEmpty() && !group.members.isEmpty()) artist = group.members.get(0).artist;
        return artist == null ? "" : artist;
    }

    static String albumYear(LocalGroup group) {
        return group.members.isEmpty() ? "" : group.members.get(0).payload.optString("year", "");
    }

    LinearLayout artistCard(LocalGroup group) {
        LinearLayout card = ui.column();
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setBackground(ui.shape(SURFACE, 10));
        card.setPadding(ui.dp(6), ui.dp(10), ui.dp(6), ui.dp(10));
        card.setOnClickListener(v -> openGroup(group));

        ImageView avatar = ui.art(60);
        avatar.setBackground(ui.shape(RAISED, 30));
        avatar.setClipToOutline(true);
        avatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
        if (!group.members.isEmpty()) {
            ui.artwork.loadPhoto(avatar, group.members.get(0), 160);
        }
        card.addView(avatar, new LinearLayout.LayoutParams(ui.dp(60), ui.dp(60)));

        TextView name = ui.single(group.label, 12, INK, true);
        name.setGravity(Gravity.CENTER);
        name.setPadding(0, ui.dp(6), 0, ui.dp(1));
        card.addView(name);

        TextView count = ui.single(group.members.size() + " 首歌曲", 10, MUTED, false);
        count.setGravity(Gravity.CENTER);
        card.addView(count);
        return card;
    }

    private void releaseNotes(List<TidalClient.Track> tracks) {
        String description = "";
        String label = "";
        String copyright = "";
        String upc = "";
        for (TidalClient.Track track : tracks) {
            if (description.isEmpty()) description = track.payload.optString("description").trim();
            if (label.isEmpty()) label = track.payload.optString("label").trim();
            if (copyright.isEmpty()) copyright = track.payload.optString("copyright").trim();
            if (upc.isEmpty()) upc = track.payload.optString("upc").trim();
        }
        if (description.isEmpty() && label.isEmpty() && copyright.isEmpty() && upc.isEmpty()) return;
        if (!label.isEmpty() || !copyright.isEmpty() || !upc.isEmpty()) {
            StringBuilder line = new StringBuilder();
            if (!label.isEmpty()) line.append(label);
            if (!copyright.isEmpty()) {
                if (line.length() > 0) line.append(" · ");
                line.append(copyright);
            }
            if (!upc.isEmpty()) {
                if (line.length() > 0) line.append(" · ");
                line.append("UPC ").append(upc);
            }
            TextView facts = ui.text(line.toString(), 11, MUTED, false);
            facts.setPadding(ui.dp(4), ui.dp(8), ui.dp(4), 0);
            facts.setTextIsSelectable(true);
            ui.content.addView(facts);
        }
        if (description.isEmpty()) return;
        TextView essay = ui.text(description, 13, INK, false);
        essay.setPadding(ui.dp(4), ui.dp(6), ui.dp(4), ui.dp(2));
        essay.setMaxLines(6);
        essay.setEllipsize(TextUtils.TruncateAt.END);
        essay.setOnClickListener(view -> {
            if (essay.getMaxLines() == 6) {
                essay.setMaxLines(Integer.MAX_VALUE);
                essay.setEllipsize(null);
            } else {
                essay.setMaxLines(6);
                essay.setEllipsize(TextUtils.TruncateAt.END);
            }
        });
        ui.content.addView(essay);
    }

    /** Only promote a track badge to the album header when it describes every track. */
    static AudioSpec commonAlbumSpec(List<TidalClient.Track> tracks) {
        if (tracks.isEmpty()) return null;
        AudioSpec common = AudioSpec.catalogue(tracks.get(0));
        if (common.badge.isEmpty()) return null;
        for (int index = 1; index < tracks.size(); index++) {
            AudioSpec next = AudioSpec.catalogue(tracks.get(index));
            if (!common.badge.equals(next.badge) || !common.format.equals(next.format)) return null;
        }
        return common;
    }

    void renderAlbumDetailView(List<TidalClient.Track> tracks, String albumName) {
        if (tracks.isEmpty()) return;
        TidalClient.Track sample = tracks.get(0);
        LinearLayout banner = ui.row();
        banner.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        banner.setBackground(ui.shape(SURFACE, 12));

        ImageView coverView = ui.art(84);
        coverView.setBackground(ui.shape(RAISED, 8));
        ui.artwork.load(coverView, sample, 320);
        coverView.setContentDescription("放大封面");
        coverView.setOnClickListener(v -> ui.zoomCover(coverView, large -> ui.artwork.load(large, sample, 1280)));
        banner.addView(coverView);

        LinearLayout meta = ui.column();
        meta.setPadding(ui.dp(12), 0, 0, 0);

        String resolvedAlbum = sample.album.isEmpty() ? albumName : sample.album;
        TextView aTitle = ui.text(resolvedAlbum, 16, INK, true);
        aTitle.setMaxLines(2);
        aTitle.setEllipsize(TextUtils.TruncateAt.END);
        ui.longPressToCopy(aTitle, "专辑名", () -> resolvedAlbum);
        meta.addView(aTitle);

        TextView aArtist = ui.text(sample.artist, 12, ACCENT, false);
        aArtist.setPadding(0, ui.dp(2), 0, ui.dp(4));
        ui.longPressToCopy(aArtist, "演奏家", () -> sample.artist);
        meta.addView(aArtist);

        LinearLayout badges = ui.row();
        badges.setGravity(Gravity.CENTER_VERTICAL);
        AudioSpec common = commonAlbumSpec(tracks);
        AudioBadge spec = common == null ? null : ui.audioBadge(common);
        if (spec != null) {
            TextView bView = ui.text(spec.text, 8, spec.textColor, true);
            bView.setPadding(ui.dp(4), ui.dp(1), ui.dp(4), ui.dp(1));
            bView.setBackground(ui.shapeWithStroke(spec.bgColor, spec.borderColor, 1, 3));
            badges.addView(bView);
        }
        String year = sample.payload.optString("year", "");
        String infoText = (year.isEmpty() ? "" : year + " · ") + tracks.size() + " 首歌曲";
        TextView iView = ui.text(infoText, 10, MUTED, false);
        iView.setPadding(ui.dp(6), 0, 0, 0);
        badges.addView(iView);
        meta.addView(badges);

        banner.addView(meta, new LinearLayout.LayoutParams(0, -2, 1));
        ui.content.addView(banner);
        releaseNotes(tracks);

        boolean classicalAlbum = !ClassicalMeta.groupAlbumByWork(tracks).isEmpty();
        Button all = ui.withIcon(ui.primary("播放全部", () -> ui.catalogueScreens.playList(tracks, 0, false)), "play", BG);
        Button random = ui.withIcon(ui.secondary(classicalAlbum ? "按作品随机" : "随机播放", () -> {
            if (classicalAlbum) {
                ui.catalogueScreens.playList(ClassicalMeta.shuffleByWork(tracks), 0, false);
                ui.toast("按整部作品随机连播");
            } else {
                ui.catalogueScreens.playList(tracks, 0, true);
            }
        }), "shuffle", ACCENT);
        if (sample.isWebdav() && MediaServerClient.isMediaServerStreamUrl(ui, sample.webdavUrl)
                && MediaServerClient.canDownload(ui)) {
            CloudOfflineCache.Stats cacheStats = CloudOfflineCache.albumCacheStats(ui, tracks);
            boolean allCached = cacheStats.cachedCount >= cacheStats.totalCount && cacheStats.totalCount > 0;
            String dlLabel = allCached ? "下载 · 已离线" : "下载专辑";
            Button dlBtn = ui.withIcon(ui.secondary(dlLabel, () -> {
                String[] opts = new String[]{
                        "下载到本机下载目录（原盘无损）",
                        allCached
                                ? "清除应用内离线缓存 (" + android.text.format.Formatter.formatShortFileSize(ui, cacheStats.bytes) + ")"
                                : (cacheStats.cachedCount > 0
                                        ? "续缓应用内离线缓存 (" + cacheStats.cachedCount + "/" + cacheStats.totalCount + ")"
                                        : "离线缓存到应用内（无网可播）")
                };
                ActionSheet.show(ui, "下载云端专辑 · " + resolvedAlbum, opts, which -> {
                    if (which == 0) {
                        CloudOfflineCache.downloadTracksToLocalAsync(ui, tracks, resolvedAlbum);
                    } else if (allCached) {
                        int n = CloudOfflineCache.removeTracks(ui, tracks);
                        ui.toast("已清除 " + n + " 首离线缓存");
                        ui.render();
                    } else {
                        CloudOfflineCache.cacheTracksAsync(ui, tracks, resolvedAlbum);
                    }
                });
            }), "download", GOLD);
            ui.content.addView(ui.toolbar(all, random, dlBtn));
        } else {
            ui.content.addView(ui.toolbar(all, random));
        }
        ui.aiScreens.albumInsight(AutoDj.albumArtist(sample), sample.album.isEmpty() ? albumName : sample.album, tracks);

        if (ui.classicalScreens.renderAlbumWithWorks(tracks)) return;

        int lastDisc = -1;
        for (int i = 0; i < tracks.size(); i++) {
            int index = i;
            TidalClient.Track track = tracks.get(i);
            int disc = track.payload.optInt("disc_number", 0);
            if (disc > 0 && disc != lastDisc) {
                lastDisc = disc;
                TextView discHeader = ui.text("Disc " + disc, 12, GOLD, true);
                discHeader.setPadding(ui.dp(4), ui.dp(10), ui.dp(4), ui.dp(3));
                ui.content.addView(discHeader);
            }
            ui.content.addView(ui.catalogueScreens.albumTrackEntry(track, i + 1, () -> ui.catalogueScreens.playTrackInList(tracks, index)));
        }
    }

    void openGroup(LocalGroup group) {
        ui.localGroup = group;
        if (ui.page != Page.LOCAL) ui.openLocalDetail();
        else ui.render();
    }

    /** With {@code slide}, the chosen album is shown in the slideshow instead of opened. */
    void chooseGroup(List<LocalGroup> groups, boolean slide) {
        QueryFilter[] pending = new QueryFilter[1];
        LinearLayout query = ui.searchField("输入名称快速定位", "", text -> {
            if (pending[0] != null) pending[0].apply(text);
        }, () -> {}, null);
        List<String> labels = new ArrayList<>();
        List<LocalGroup> matches = new ArrayList<>();
        android.widget.ArrayAdapter<String> results = new android.widget.ArrayAdapter<>(ui,
                android.R.layout.simple_list_item_1, labels);
        android.widget.ListView list = new android.widget.ListView(ui);
        list.setAdapter(results);
        LinearLayout body = ui.column();
        body.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), 0);
        body.addView(query, new LinearLayout.LayoutParams(-1, -2));
        body.addView(list, new LinearLayout.LayoutParams(-1, ui.dp(280)));
        AlertDialog dialog = new AlertDialog.Builder(ui).setTitle("快速定位")
                .setView(body).setNegativeButton("取消", null).create();
        QueryFilter filter = term -> {
            String needle = term.toLowerCase(Locale.ROOT).trim();
            matches.clear();
            results.setNotifyOnChange(false);
            results.clear();
            for (LocalGroup group : groups) {
                String full = group.label + " " + group.detail;
                if (full.toLowerCase(Locale.ROOT).contains(needle)) {
                    matches.add(group);
                    results.add(group.detail.isEmpty() ? group.label : group.label + " · " + group.detail);
                }
            }
            results.notifyDataSetChanged();
        };
        filter.apply("");
        pending[0] = filter;
        list.setOnItemClickListener((view, item, position, id) -> {
            dialog.dismiss();
            if (slide) {
                ui.albumViews.showAt(SLIDES_KEY, Math.max(0, groups.indexOf(matches.get(position))));
                ui.render();
            } else {
                openGroup(matches.get(position));
            }
        });
        dialog.show();
    }

    void chooseLocalSort() {
        ActionSheet.choose(ui, "歌曲排序", MainActivity.LIBRARY_SORTS, ui.localSort, index -> {
                    ui.localSort = index;
                    ui.getPreferences(android.content.Context.MODE_PRIVATE).edit().putInt("local_sort", index).apply();
                    ui.render();
                });
    }

    void sortLocal(List<TidalClient.Track> tracks) {
        sortLocal(tracks, ui.localSort);
    }

    private static void sortLocal(List<TidalClient.Track> tracks, int order) {
        if (order == 4) return;
        java.text.Collator collator = java.text.Collator.getInstance();
        java.util.Collections.sort(tracks, (a, b) -> {
            int key;
            switch (order) {
                case 1: key = collator.compare(a.artist, b.artist); break;
                case 2: key = collator.compare(a.album, b.album); break;
                case 3: key = Integer.compare(yearNumber(b.payload.optString("year")), yearNumber(a.payload.optString("year"))); break;
                default: key = 0; break;
            }
            return key != 0 ? key : collator.compare(a.title, b.title);
        });
    }

    static int yearNumber(String year) {
        try { return Integer.parseInt(year); }
        catch (NumberFormatException absent) { return 0; }
    }

    static int trackNumber(TidalClient.Track track, String field, int fallback) {
        String value = track.payload.optString(field).split("/", 2)[0].trim();
        try { return Integer.parseInt(value); }
        catch (NumberFormatException absent) { return fallback; }
    }

    static void sortAlbum(List<TidalClient.Track> tracks) {
        java.util.Collections.sort(tracks, (a, b) -> {
            int disc = Integer.compare(trackNumber(a, "disc_number", 1), trackNumber(b, "disc_number", 1));
            if (disc != 0) return disc;
            int track = Integer.compare(trackNumber(a, "track_number", Integer.MAX_VALUE),
                    trackNumber(b, "track_number", Integer.MAX_VALUE));
            return track != 0 ? track : a.title.compareToIgnoreCase(b.title);
        });
    }

    /** Query whose result kind was last chosen automatically; a pill tap after that is kept. */
    private String kindPickedFor = "";

    void localResults(String query) {
        if (ui.remoteScreens.remoteMode()) {
            ui.remoteLibTab = 0;
            ui.remoteLibQuery = query;
            ui.remoteLibPlaylist = "";
            ui.remoteLibGroup = "";
            ui.remoteLibGroupTitle = "";
            if (query.isEmpty()) {
                ui.empty("搜索 " + ui.devices.targetName() + " 的本地音乐", "可以按歌曲、艺人、专辑、流派或年份查找。");
                return;
            }
            ui.remoteScreens.remoteLibraryPage(false);
            return;
        }
        boolean cloudMode = !PureLocal.on(ui) && MediaServerClient.isActive(ui);
        if (query.isEmpty()) {
            ui.searchStart(cloudMode ? "搜索云端曲库" : "搜索本地音乐", "可以按歌曲、艺人、专辑、流派或年份查找。");
        } else if (ui.playback != null) {
            LocalLibrary activeLib = ui.activeLibrary();
            List<TidalClient.Track> result = activeLib.searchPopular(query);
            List<LocalGroup> albums = matchingGroups(groupsForLibrary(1), query);
            List<LocalGroup> artists = matchingGroups(groupsForLibrary(3), query);
            List<String> playlists = new ArrayList<>();
            String needle = query.toLowerCase(Locale.ROOT);
            for (String name : activeLib.playlists()) {
                if (name.toLowerCase(Locale.ROOT).contains(needle)) playlists.add(name);
            }
            int[] counts = {result.size(), albums.size(), playlists.size(), artists.size()};
            // Land on the first kind that has matches, as online search shows what it finds.
            if (!query.equals(kindPickedFor)) {
                kindPickedFor = query;
                if (counts[ui.filter] == 0) {
                    for (int i = 0; i < counts.length; i++) if (counts[i] > 0) { ui.filter = i; break; }
                }
            }
            ui.searchKinds(counts);
            if (ui.filter == 0 && ui.forYou.naturalSearch(query, result.isEmpty() && albums.isEmpty() && artists.isEmpty())) return;
            if (counts[ui.filter] == 0) {
                ui.empty("没有找到匹配的" + (cloudMode ? "云端" : "本地") + MainActivity.SEARCH_KINDS[ui.filter], "换个关键词，或切换到其他来源搜索。");
                return;
            }
            switch (ui.filter) {
                case 1:
                case 3:
                    List<LocalGroup> matches = ui.filter == 1 ? albums : artists;
                    ui.catalogueScreens.showGrowing(matches.size(), (from, to) -> {
                        for (int i = from; i < to; i++) {
                            LocalGroup group = matches.get(i);
                            String detail = group.members.size() + " 首歌曲";
                            if (!group.detail.isEmpty()) detail = group.detail + " · " + detail;
                            LinearLayout row = ui.entry(group.label, detail, "", () -> ui.remoteScreens.openLocalGroup(group));
                            ui.artwork.load((ImageView) row.getChildAt(0), group.members.get(0), 160);
                            ui.content.addView(row);
                        }
                    });
                    break;
                case 2:
                    ui.catalogueScreens.showGrowing(playlists.size(), (from, to) -> {
                        for (int i = from; i < to; i++) {
                            String name = playlists.get(i);
                            ui.content.addView(ui.entry(name, activeLib.search("", name).size() + " 首歌曲", "", () -> {
                                ui.localPlaylist = name;
                                ui.localGroup = null;
                                ui.localSmart = null;
                                ui.localTab = 2;
                                ui.openLocalDetail();
                            }));
                        }
                    });
                    break;
                default:
                    sortLocal(result);
                    ui.catalogueScreens.showTracks(result, false);
            }
        }
    }

    private interface TabContent {
        void render(LinearLayout meta);
    }

    private static final class PendingTab {
        final List<?> key;
        final LinearLayout destination;
        final LinearLayout meta;
        final TextView loading;

        PendingTab(List<?> key, LinearLayout destination, LinearLayout meta, TextView loading) {
            this.key = key;
            this.destination = destination;
            this.meta = meta;
            this.loading = loading;
        }
    }

    private final ExecutorService libraryWorker = Executors.newFixedThreadPool(2, task -> {
        Thread thread = new Thread(task, "library-browse");
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        return thread;
    });
    private final Map<List<?>, TabContent> preparedTabs = new LinkedHashMap<List<?>, TabContent>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<List<?>, TabContent> eldest) {
            return size() > 16;
        }
    };
    private final Map<List<?>, Future<?>> preparingTabs = new HashMap<>();
    private LocalLibrary indexedLibrary;
    private long indexedRevision;
    private PendingTab pendingTab;
    HorizontalScrollView localTabs;

    private void prepareTab(LocalLibrary library, List<?> key, LinearLayout meta, Supplier<TabContent> prepare) {
        long revision = library.revision();
        if (indexedLibrary != library || indexedRevision != revision) {
            for (Future<?> task : preparingTabs.values()) task.cancel(true);
            preparingTabs.clear();
            preparedTabs.clear();
            indexedLibrary = library;
            indexedRevision = revision;
        }
        TabContent cached = preparedTabs.get(key);
        if (cached != null) {
            cached.render(meta);
            return;
        }
        TextView loading = ui.text("正在整理音乐库…", 12, MUTED, false);
        ui.content.addView(loading);
        pendingTab = new PendingTab(key, ui.content, meta, loading);
        if (preparingTabs.containsKey(key)) return;
        preparingTabs.put(key, libraryWorker.submit(() -> {
            TabContent content;
            try {
                content = prepare.get();
            } catch (RuntimeException problem) {
                android.util.Log.w("LocalLibrary", "Could not prepare library view", problem);
                content = null;
            }
            TabContent result = content;
            ui.handler.post(() -> finishTab(library, revision, key, result));
        }));
    }

    private void finishTab(LocalLibrary library, long revision, List<?> key, TabContent result) {
        if (ui.isDestroyed() || indexedLibrary != library || indexedRevision != revision) return;
        preparingTabs.remove(key);
        boolean visible = waitingForContent() && key.equals(pendingTab.key);
        if (library.revision() != revision) {
            if (visible) ui.render();
            return;
        }
        if (result != null) preparedTabs.put(key, result);
        if (!visible) return;
        PendingTab tab = pendingTab;
        pendingTab = null;
        if (result == null) {
            tab.loading.setText("读取音乐库失败，点按重试");
            tab.loading.setOnClickListener(view -> ui.render());
            return;
        }
        tab.destination.removeView(tab.loading);
        result.render(tab.meta);
        ui.remoteScreens.revealPlayingRow();
    }

    boolean waitingForContent() {
        return pendingTab != null && ui.page == Page.LOCAL && ui.content == pendingTab.destination;
    }

    void clearContent() {
        pendingTab = null;
    }

    void close() {
        libraryWorker.shutdownNow();
    }

    private List<LocalGroup> groupsForLibrary(int category) {
        return ui.activeLibrary().cachedPopularGroups(category);
    }

    static List<LocalGroup> groupTracks(List<TidalClient.Track> tracks, int category) {
        java.util.Map<String, LocalGroup> grouped = new java.util.LinkedHashMap<>();
        for (TidalClient.Track track : tracks) {
            for (LocalGroup candidate : LocalLibrary.groupsFor(track, category)) {
                LocalGroup group = grouped.get(candidate.key);
                if (group == null) {
                    group = candidate;
                    grouped.put(group.key, group);
                }
                group.members.add(track);
            }
        }
        return new ArrayList<>(grouped.values());
    }

    static List<LocalGroup> matchingGroups(List<LocalGroup> groups, String query) {
        String needle = LocalLibrary.nameKey(query);
        List<LocalGroup> matches = new ArrayList<>();
        for (LocalGroup group : groups) {
            if (LocalLibrary.nameKey(group.label).contains(needle)) matches.add(group);
        }
        return matches;
    }

    void importMenu() {
        ActionSheet.show(ui, "添加本地音乐", new String[]{"扫描文件夹", "选择音频文件", "管理已授权目录"}, which -> {
                    if (which == 0) ui.importExport.pickFolder();
                    else if (which == 1) ui.importExport.pickAudio();
                    else ui.importExport.chooseFolders();
                });
    }

    void newLocalPlaylist(TidalClient.Track initial) {
        EditText name = new EditText(ui);
        name.setSingleLine(true);
        name.setHint("歌单名称");
        AlertDialog dialog = new AlertDialog.Builder(ui).setTitle("新建本地歌单").setView(name)
                .setNegativeButton("取消", null).setPositiveButton("创建", null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (ui.playback == null) return;
            LocalLibrary lib = ui.activeLibrary();
            String value = name.getText().toString().trim();
            if (!lib.create(value)) {
                name.setError("请输入新的名称（1–64 个字符）");
                return;
            }
            if (initial != null) lib.add(value, initial);
            dialog.dismiss();
            ui.playback.libraryChanged();
            ui.toast("已创建歌单");
        });
    }

    void deleteLocalPlaylist() {
        String name = ui.localPlaylist;
        new AlertDialog.Builder(ui).setTitle("删除歌单 " + name + "？")
                .setMessage("音频文件仍会保留。").setNegativeButton("取消", null)
                .setPositiveButton("删除歌单", (dialog, which) -> {
                    if (ui.playback == null) return;
                    ui.activeLibrary().deletePlaylist(name);
                    ui.localPlaylist = null;
                    ui.playback.libraryChanged();
                }).show();
    }
}
