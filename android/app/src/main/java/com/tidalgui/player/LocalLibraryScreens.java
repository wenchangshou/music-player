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


    static final class Filters {
        final String genre, country, artist, decade, detailKey;
        final Boolean cached;
        final int detailTab;

        Filters(LocalLibraryScreens screen) {
            genre = screen.filterGenre;
            country = screen.filterCountry;
            artist = screen.filterArtist;
            decade = screen.filterDecade;
            cached = screen.filterCachedChoice;
            detailKey = screen.artistDetailKey;
            detailTab = screen.artistDetailTab;
        }

        boolean matches(TidalClient.Track t, java.util.Set<Long> cachedIdsForFilter) {
            if (cachedIdsForFilter != null && !CloudOfflineCache.isCachedId(cachedIdsForFilter, t)) return false;
            if (!genre.isEmpty()) {
                String g = LocalLibrary.trackGenre(t);
                if ("__empty__".equals(genre)) {
                    if (!g.isEmpty()) return false;
                } else if (!g.equalsIgnoreCase(genre)) {
                    return false;
                }
            }
            if (!country.isEmpty()) {
                if (!LocalLibrary.trackCountry(t).equalsIgnoreCase(country)) return false;
            }
            if (!artist.isEmpty()) {
                String target = artist.toLowerCase(Locale.ROOT);
                String a1 = t.artist == null ? "" : t.artist.toLowerCase(Locale.ROOT);
                String a2 = t.payload == null ? "" : t.payload.optString("album_artist", "").toLowerCase(Locale.ROOT);
                if (!a1.contains(target) && !a2.contains(target)) return false;
            }
            if (!decade.isEmpty()) {
                if (!LocalLibrary.trackDecade(t).equals(decade)) return false;
            }
            return true;
        }

        void restore(LocalLibraryScreens screen) {
            screen.filterGenre = genre;
            screen.filterCountry = country;
            screen.filterArtist = artist;
            screen.filterDecade = decade;
            screen.filterCachedChoice = cached;
            screen.artistDetailKey = detailKey;
            screen.artistDetailTab = detailTab;
        }
    }

    String filterKey() {
        return filterGenre + "|" + filterCountry + "|" + filterArtist + "|" + filterDecade + "|" + filterCachedChoice;
    }

    /** Whether the cloud library shows only the songs that play without a network. */
    boolean cachedOnly() {
        if (PureLocal.on(ui) || !MediaServerClient.isActive(ui)) return false;
        return filterCachedChoice != null ? filterCachedChoice : !CloudOfflineCache.isOnline(ui);
    }

    boolean hasFacetFilters() {
        return !filterGenre.isEmpty() || !filterCountry.isEmpty()
                || !filterArtist.isEmpty() || !filterDecade.isEmpty() || cachedOnly();
    }

    /** Part of the list cache key: the filter, and the download revision while it is on. */
    private String cachedFilterKey() {
        return cachedOnly() ? "cached:" + CloudOfflineCache.state().revision : "";
    }

    private int activeFacetCount() {
        int n = 0;
        if (!filterGenre.isEmpty()) n++;
        if (!filterCountry.isEmpty()) n++;
        if (!filterArtist.isEmpty()) n++;
        if (!filterDecade.isEmpty()) n++;
        if (cachedOnly()) n++;
        return n;
    }

    private void openFacetMenu(LocalLibrary library) {
        boolean cloudMode = !PureLocal.on(ui) && MediaServerClient.isActive(ui);
        List<String> opts = new ArrayList<>();
        List<Runnable> acts = new ArrayList<>();
        opts.add("流派 · " + (filterGenre.isEmpty() ? "全部" : ("__empty__".equals(filterGenre) ? "未分类" : filterGenre)));
        acts.add(() -> openFacetPicker(library, "genre", "筛选流派", filterGenre));
        opts.add("地区 · " + (filterCountry.isEmpty() ? "全部" : filterCountry));
        acts.add(() -> openFacetPicker(library, "country", "筛选国家/地区", filterCountry));
        opts.add("歌手 · " + (filterArtist.isEmpty() ? "全部" : filterArtist));
        acts.add(() -> openFacetPicker(library, "artist", "搜索或选择歌手", filterArtist));
        opts.add("年代 · " + (filterDecade.isEmpty() ? "全部" : filterDecade));
        acts.add(() -> openFacetPicker(library, "decade", "筛选年代", filterDecade));
        if (cloudMode) {
            boolean cachedOnly = cachedOnly();
            opts.add("离线 · " + (cachedOnly ? "仅已下载（点击切回全部）" : "全部（点击仅看已下载）"));
            acts.add(() -> {
                filterCachedChoice = !cachedOnly;
                ui.render();
            });
        }
        if (hasFacetFilters()) {
            opts.add("清除全部筛选");
            acts.add(() -> {
                filterGenre = "";
                filterCountry = "";
                filterArtist = "";
                filterDecade = "";
                filterCachedChoice = CloudOfflineCache.isOnline(ui) ? null : Boolean.FALSE;
                ui.render();
            });
        }
        ActionSheet.show(ui, "筛选曲库", opts.toArray(new String[0]), which -> {
            if (which >= 0 && which < acts.size()) acts.get(which).run();
        });
    }

    private void openFacetPicker(LocalLibrary library, String field, String title, String currentVal) {
        LinearLayout box = ui.column();
        box.setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(4));
        EditText search = new EditText(ui);
        search.setHint("输入关键词搜索" + title.replace("筛选", "") + "…");
        search.setSingleLine(true);
        search.setTextColor(INK);
        search.setHintTextColor(MUTED);
        box.addView(search);

        android.widget.ListView listView = new android.widget.ListView(ui);
        List<String[]> options = new ArrayList<>();
        List<String[]> visible = new ArrayList<>();
        List<String> visibleLabels = new ArrayList<>();
        visibleLabels.add("正在整理筛选选项…");
        android.widget.ArrayAdapter<String> adapter = new android.widget.ArrayAdapter<>(
                ui, android.R.layout.simple_list_item_1, visibleLabels);
        listView.setAdapter(adapter);
        box.addView(listView, new LinearLayout.LayoutParams(-1, ui.dp(340)));

        AlertDialog dialog = new AlertDialog.Builder(ui)
                .setTitle(title)
                .setView(box)
                .setNegativeButton("取消", null)
                .create();

        Runnable applyFilter = () -> {
            String raw = search.getText() == null ? "" : search.getText().toString().trim();
            String q = LocalLibrary.normalizeSearchText(raw);
            visible.clear();
            visibleLabels.clear();
            for (String[] o : options) {
                if (q.isEmpty() || o[2].contains(q)) {
                    visible.add(o);
                    visibleLabels.add(o[1]);
                }
            }
            if (!q.isEmpty() && visible.isEmpty()) {
                visible.add(new String[]{raw, "按「" + raw + "」筛选", q});
                visibleLabels.add("按「" + raw + "」筛选");
            }
            adapter.notifyDataSetChanged();
        };

        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                if (!options.isEmpty()) applyFilter.run();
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

        libraryWorker.submit(() -> {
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
            List<String[]> built = new ArrayList<>(ranked.size() + 2);
            built.add(new String[]{"", "全部", "全部"});
            for (Map.Entry<String, Integer> e : ranked) {
                String val = labels.get(e.getKey());
                String lbl = val + " (" + e.getValue() + ")";
                built.add(new String[]{val, lbl, LocalLibrary.normalizeSearchText(val)});
            }
            if ("genre".equals(field) && emptyCount > 0) {
                built.add(new String[]{"__empty__", "未分类流派 (" + emptyCount + ")", "未分类流派"});
            }
            ui.handler.post(() -> {
                if (ui.isDestroyed() || !dialog.isShowing()) return;
                options.clear();
                options.addAll(built);
                applyFilter.run();
            });
        });
    }

    static int displayIndexForTab(int tab) {
        return Math.max(0, Math.min(MainActivity.LIBRARY_TABS.length - 1, tab));
    }

    void localMusic() {
        if (ui.remoteScreens.browsingPeerLibrary()) {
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
        meta.setPadding(0, 0, 0, ui.dp(2));
        boolean mixedMode = cloudMode && !ui.remoteScreens.remoteMode() && ui.getPreferences(0).getInt("library_start", -1) == 2;
        boolean mixed = mixedMode && ui.localTab == 0 && !cachedOnly();
        LocalLibrary phone = mixed ? ui.playback.localLibrary : null;
        int totalTracks = library.popularSize() + (phone == null ? 0 : phone.popularSize());
        if (cloudMode) {
            Button manage = ui.secondary(CloudOfflineCache.isBusy() ? "队列 " + CloudOfflineCache.state().QUEUE.count() : "下载管理",
                    () -> MediaServerClient.showOfflineCacheManager(ui));
            if (ui.localTab == 0 || ui.localTab == 1) {
                boolean only = cachedOnly();
                Button all = ui.secondary(mixedMode && ui.localTab == 0 ? "混合歌曲" : "全部", () -> { filterCachedChoice = false; ui.render(); });
                Button saved = ui.secondary("已下载", () -> { filterCachedChoice = true; ui.render(); });
                (only ? saved : all).setTextColor(GOLD);
                (only ? saved : all).setEnabled(false);
                ui.content.addView(ui.toolbar(all, saved, manage));
            } else ui.content.addView(ui.toolbar(manage));
        }
        TextView info = ui.text(cloudMode && (ui.localTab == 0 || ui.localTab == 1) && cachedOnly()
                ? "已下载" : totalTracks + " 首", 12, MUTED, false);
        if (cloudMode && ui.localTab == 2) info.setText("标准音乐和古典音乐可加入同一歌单");
        meta.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        if (ui.localTab == 0 && totalTracks > 0) {
            Button sort = ui.action("排序", "歌曲排序：" + MainActivity.LIBRARY_SORTS[ui.localSort], this::chooseLocalSort);
            sort.setTextSize(12);
            meta.addView(sort);
        }
        if ((ui.localTab == 0 || ui.localTab == 1) && totalTracks > 0) {
            int activeN = activeFacetCount();
            Button filterBtn = ui.action(activeN > 0 ? "筛选(" + activeN + ")" : "筛选", "筛选曲库",
                    () -> openFacetMenu(library));
            filterBtn.setTextSize(12);
            if (activeN > 0) filterBtn.setTextColor(GOLD);
            meta.addView(filterBtn);
        }
        ui.content.addView(meta);
        if (!cloudMode && ui.localBusy) ui.content.addView(ui.text(ui.localScanProgress.isEmpty() ? "正在扫描音乐…" : ui.localScanProgress, 12, ACCENT, false));
        // The scan summary is shown once as a toast, not kept on the page.

        if (ui.localTab == 2) {
            if (cloudMode) {
                ui.content.addView(ui.toolbar(
                        ui.secondary("新建云端歌单", () -> CloudPlaylists.create(ui, Collections.emptyList())),
                        ui.secondary("刷新", () -> MediaServerClient.editPlaylist(ui, null, Collections.emptyList(), false))));
            } else {
                ui.content.addView(ui.toolbar(
                        ui.withIcon(ui.secondary("新建歌单", () -> newLocalPlaylist(null)), "plus", ACCENT),
                        ui.secondary("导入 M3U", ui.importExport::pickPlaylistSource)));
                ui.libraryScreens.smartSection();
            }
            prepareTab(library, Collections.singletonList("playlists"), meta, () -> {
                Map<String, Integer> playlists = library.playlistSizes();
                Map<String, String> summaries = new java.util.HashMap<>();
                if (cloudMode) for (String name : playlists.keySet())
                    summaries.put(name, CloudPlaylists.summary(library.search("", name)));
                return ignored -> {
                    List<String> names = new ArrayList<>(playlists.keySet());
                    if (names.isEmpty()) return;
                    ui.mountRecycler(new RecyclerListKit.EntryAdapter(ui, names.size(), (idx, out) -> {
                        String name = names.get(idx);
                        out.title = name;
                        out.detail = cloudMode ? summaries.get(name) : playlists.get(name) + " 首歌曲";
                        out.onClick = () -> {
                            ui.pushCurrentForBack();
                            ui.localGroup = null;
                            ui.localSmart = null;
                            ui.localPlaylist = name;
                            ui.render();
                        };
                    }));
                };
            });
        } else if (ui.localTab == LibraryScreens.FOLDER_TAB) {
            String path = ui.localFolder;
            prepareTab(library, Arrays.asList("folder", cloudMode, path), meta, () -> {
                LibraryScreens.FolderPage folder = LibraryScreens.prepareFolder(library, path, cloudMode);
                return ignored -> ui.libraryScreens.folderTab(path, folder, cloudMode);
            });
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
            int order = ui.localSort;
            String fKey = filterGenre + "|" + filterCountry + "|" + filterArtist + "|" + filterDecade + "|" + cachedFilterKey();
            boolean savedOnly = cachedOnly();
            Filters selected = new Filters(this);
            boolean filteredView = hasFacetFilters();
            prepareTab(library, Arrays.asList("popular-songs", order, fKey, phone, phone == null ? 0L : phone.revision()), meta, () -> {
                List<TidalClient.Track> tracks = library.searchPopular("");
                if (phone != null) tracks.addAll(phone.searchPopular(""));
                if (filteredView) {
                    java.util.Set<Long> cachedIdsForFilter = savedOnly ? CloudOfflineCache.cachedIds(ui) : null;
                    tracks.removeIf(t -> !selected.matches(t, cachedIdsForFilter));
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
            String fKey = category == 1 ? (filterGenre + "|" + filterCountry + "|" + filterArtist + "|" + filterDecade + "|" + cachedFilterKey()) : "";
            boolean savedOnly = cachedOnly();
            Filters selected = new Filters(this);
            boolean filteredView = hasFacetFilters();
            prepareTab(library, Arrays.asList("popular-groups", category, fKey), meta, () -> {
                List<LocalGroup> rawGroups;
                if (category == 1 && filteredView) {
                    List<TidalClient.Track> filtered = library.searchPopular("");
                    java.util.Set<Long> cachedIdsForFilter = savedOnly ? CloudOfflineCache.cachedIds(ui) : null;
                    filtered.removeIf(t -> !selected.matches(t, cachedIdsForFilter));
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
            if (library == ui.playback.mediaServerLibrary) {
                if (!CloudPlaylists.LIKES.equals(playlist))
                    ui.content.addView(ui.toolbar(ui.secondary("删除云端歌单", this::deleteLocalPlaylist)));
            } else ui.content.addView(ui.toolbar(ui.secondary("导出 M3U", ui.importExport::pickPlaylistDestination),
                    ui.secondary("删除歌单", this::deleteLocalPlaylist)));
        }
        int category = selected == null ? -1 : selected.category;
        String group = selected == null ? null : selected.key;
        int order = ui.localSort;
        String scope = selected == null ? "" : selected.searchScope;
        LocalGroup artist = selected == null ? null : selected.searchArtist;
        boolean onlySaved = scope.isEmpty() && playlist == null && category == 1 && ui.localTab == 1 && cachedOnly();
        prepareTab(library, Arrays.asList("detail", playlist, category, group, scope, artist, order, onlySaved,
                onlySaved ? CloudOfflineCache.state().revision : 0L), null, () -> {
            List<TidalClient.Track> tracks;
            if (playlist == null && category == 1 && ClassicalRelease.splitAlbum(group)) {
                // The general library groups by title. Resolve this edition against the current classical snapshot.
                tracks = new ArrayList<>();
                for (LocalGroup edition : ui.classicalScreens.catalogue(library).albums) {
                    if (group.equals(edition.key)) {
                        tracks.addAll(edition.members);
                        break;
                    }
                }
            } else {
                tracks = playlist == null ? library.cachedPopularGroupMembers(category, group) : library.search("", playlist);
            }
            if (!scope.isEmpty()) SmartSearch.filter(tracks, scope);
            if (artist != null) tracks.removeIf(track -> !LocalLibrary.inGroup(track, artist.key, artist.category));
            if (playlist != null && selected != null) {
                tracks.removeIf(track -> !LocalLibrary.inGroup(track, group, category));
            }
            if (onlySaved) {
                java.util.Set<Long> ids = CloudOfflineCache.cachedIds(ui);
                tracks.removeIf(t -> !CloudOfflineCache.isCachedId(ids, t));
            }
            if (category == 1) sortAlbum(tracks);
            else if (selected != null) sortLocal(tracks, order);
            List<LocalGroup> artistAlbums = (playlist == null && (category == 3 || category == 4))
                    ? buildArtistAlbums(tracks) : null;
            return ignored -> {
                if (!scope.isEmpty()) ui.content.addView(ui.single("搜索范围 · " + scope, 12, MUTED, false));
                if (tracks.isEmpty()) {
                    ui.empty("暂无歌曲", playlist == null ? "" : library == ui.playback.mediaServerLibrary ? "可从标准歌曲或古典作品加入曲目。" : "从本地歌曲的更多菜单加入曲目。");
                } else if (category == 1) {
                    renderAlbumDetailView(tracks, selected.label);
                } else if (playlist == null && (category == 3 || category == 4)) {
                    renderArtistDetailView(tracks, artistAlbums, selected);
                } else {
                    if (playlist != null && library == ui.playback.mediaServerLibrary && MediaServerClient.canDownload(ui)) {
                        CloudOfflineCache.Stats stats = CloudOfflineCache.albumCacheStats(ui, tracks);
                        ui.content.addView(ui.toolbar(ui.secondary("下载歌单 · " + stats.cachedCount + "/" + tracks.size(),
                                () -> CloudOfflineCache.cacheTracksAsync(ui, tracks, playlist)),
                                ui.secondary("下载管理", () -> MediaServerClient.showOfflineCacheManager(ui))));
                    }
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
        String zoomArtistTitle = selected != null && !selected.label.isEmpty() ? selected.label : sample.artist;
        avatar.setContentDescription("放大封面");
        avatar.setOnClickListener(v -> ui.zoomCover(avatar,
                large -> ui.artwork.load(large, sample, 1280),
                zoomArtistTitle, sample, sample.cover));
        banner.addView(avatar, new LinearLayout.LayoutParams(ui.dp(64), ui.dp(64)));

        LinearLayout meta = ui.column();
        meta.setPadding(ui.dp(12), 0, 0, 0);
        String artistName = selected != null && !selected.label.isEmpty() ? selected.label : sample.artist;
        TextView nameView = ui.lines(artistName, 17, INK, true, 3);
        ui.tapToExpand(nameView, 3);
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
                                () -> openGroup(selected.searchScope.isEmpty() ? alb
                                        : new LocalGroup(alb.key, alb.label, alb.detail, alb.category, selected.searchScope, selected)));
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
        String[] display = labels;
        if (labels == MainActivity.LIBRARY_TABS && !PureLocal.on(ui) && MediaServerClient.isActive(ui)) {
            display = labels.clone();
            display[2] = "云端歌单";
        }
        HorizontalScrollView categories = ui.tabs(display, selected, choose);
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
    private boolean recyclerIndexed;
    private RecyclerListKit.SectionMath.SectionPlan activeSectionPlan;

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
        // rail on the side still jumps to each letter in O(1).
        if (albums) {
            RecyclerListKit.StageAdapter stage;
            if (columns == 1) {
                stage = ui.mountRecycler(new RecyclerListKit.AlbumAdapter(ui, groups.size(), false, false,
                        i -> albumItem(groups.get(i)), null));
            } else {
                stage = ui.mountRecycler(new RecyclerListKit.AlbumAdapter(ui, groups.size(), true, true,
                        i -> albumItem(groups.get(i)), null), 3, 6, 6);
            }
            if (stage != null) ui.markUpdates.add(stage::notifyDataSetChanged);
            recyclerIndexed = true;
            activeSectionPlan = null;
        } else if (columns == 3) {
            ui.mountRecycler(new RecyclerListKit.ArtistGridAdapter(ui, groups, i -> openGroup(groups.get(i))), 3, 8, 8);
            recyclerIndexed = true;
            activeSectionPlan = null;
        } else {
            RecyclerListKit.SectionMath.SectionPlan plan = RecyclerListKit.SectionMath.buildSectionPlan(keys);
            ui.mountRecycler(new RecyclerListKit.EntryAdapter(ui, plan, (idx, out) -> {
                LocalGroup group = groups.get(idx);
                String detail = group.members.size() + " 首歌曲";
                if (!group.detail.isEmpty()) detail = group.detail + " · " + detail;
                out.title = group.label;
                out.detail = detail;
                out.onClick = () -> openGroup(group);
            }));
            recyclerIndexed = true;
            activeSectionPlan = plan;
        }
        if (data.index.size() > 1) attachIndex(data.index);
    }

    void attachIndex(java.util.LinkedHashMap<String, Integer> index) {
        if (ui.listStage == null) return;
        boolean wide = false;
        for (String key : index.keySet()) if (key.length() > 1) wide = true;
        ui.setListRightInset(wide ? 44 : 28);
        LinearLayout rail = ui.column();
        rail.setTag("index-rail");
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
        if (recyclerIndexed && ui.listRecycler != null) {
            int bodyPos = activeSectionPlan != null ? activeSectionPlan.jumpPosition(index) : index;
            ui.scrollRecyclerToBodyIndex(bodyPos, 0);
            return;
        }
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

    private static final java.util.concurrent.ConcurrentHashMap<Character, String> INDEX_LETTER_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** First letter for the library index. Cached per first character so 2k Chinese albums avoid repeated ICU work. */
    static String indexLetter(String label) {
        if (label == null) return "#";
        String trimmed = label.trim();
        if (trimmed.isEmpty()) return "#";
        char first = trimmed.charAt(0);
        if (first >= 'a' && first <= 'z') return String.valueOf((char) (first - 32));
        if (first >= 'A' && first <= 'Z') return String.valueOf(first);
        if (first < 128) return "#";
        String cached = INDEX_LETTER_CACHE.get(first);
        if (cached != null) return cached;
        String resolved = "#";
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            try {
                android.icu.text.Transliterator latin = (android.icu.text.Transliterator) NAME_LATIN.get();
                if (latin == null) {
                    latin = android.icu.text.Transliterator.getInstance("Any-Latin; Latin-ASCII; Upper");
                    NAME_LATIN.set(latin);
                }
                int firstCpEnd = Character.offsetByCodePoints(trimmed, 0, 1);
                String converted = latin.transliterate(trimmed.substring(0, firstCpEnd));
                if (!converted.isEmpty()) {
                    int point = converted.codePointAt(0);
                    if (point >= 'a' && point <= 'z') resolved = String.valueOf((char) (point - 32));
                    else if (point >= 'A' && point <= 'Z') resolved = String.valueOf((char) point);
                }
            } catch (Exception ignored) {}
        }
        if (INDEX_LETTER_CACHE.size() < 4096) INDEX_LETTER_CACHE.put(first, resolved);
        return resolved;
    }

    static final String SLIDES_KEY = "local-albums";

    AlbumViews.Item albumItem(LocalGroup group) {
        TidalClient.Track sample = group.members.isEmpty() ? null : group.members.get(0);
        String detail = albumArtist(group);
        String genre = LocalLibrary.dominantField(group.members, "genre");
        String country = LocalLibrary.dominantField(group.members, "country");
        if (ClassicalRelease.splitAlbum(group.key)) {
            ClassicalRelease disc = ClassicalRelease.directory(ui).match(group.members);
            ClassicalRelease.Tags tags = new ClassicalRelease.Tags();
            for (TidalClient.Track track : group.members) tags.add(track);
            String credit = ClassicalRelease.summary(disc, tags.label(), tags.year());
            if (!credit.isEmpty()) detail = credit + (detail.isEmpty() ? "" : " · " + detail);
        } else {
            String year = albumYear(group);
            if (!genre.isEmpty()) detail += (detail.isEmpty() ? "" : " · ") + genre;
            if (!country.isEmpty() && !"欧美/国际".equals(country)) detail += (detail.isEmpty() ? "" : " · ") + country;
            if (!year.isEmpty()) detail += (detail.isEmpty() ? "" : " · ") + year;
        }
        if (sample != null && sample.isWebdav() && sample.webdavUrl.contains("/api/stream/")) {
            CloudOfflineCache.Stats stats = CloudOfflineCache.albumCacheStats(ui, group.members);
            if (stats.cachedCount > 0) {
                String state = stats.cachedCount == stats.totalCount && !cachedOnly()
                        ? "✓ 已下载" : "已下载 " + stats.cachedCount + (cachedOnly() ? " 首" : "/" + stats.totalCount);
                detail = state + " · " + detail;
            } else if (ui.downloaded != null) {
                int saved = ui.downloaded.localCount(sample);
                if (saved > 0) detail = "本地 " + saved + " 首 · " + detail;
            }
        }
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

    private void releaseNotes(List<TidalClient.Track> tracks, String label) {
        String description = "";
        String copyright = "";
        String upc = "";
        for (TidalClient.Track track : tracks) {
            if (description.isEmpty()) description = track.payload.optString("description").trim();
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
        String resolvedAlbum = sample.album.isEmpty() ? albumName : sample.album;
        coverView.setContentDescription("放大封面");
        coverView.setOnClickListener(v -> ui.zoomCover(coverView,
                large -> ui.artwork.load(large, sample, 1280),
                resolvedAlbum, sample, sample.cover));
        banner.addView(coverView);

        LinearLayout meta = ui.column();
        meta.setPadding(ui.dp(12), 0, 0, 0);

        TextView aTitle = ui.lines(resolvedAlbum, 16, INK, true, 5);
        ui.tapToExpand(aTitle, 5);
        ui.longPressToCopy(aTitle, "专辑名", () -> resolvedAlbum);
        meta.addView(aTitle);

        String rawArtistCredit = sample.payload.optString("album_artist", "").trim();
        if (rawArtistCredit.isEmpty()) rawArtistCredit = sample.artist == null ? "" : sample.artist.trim();
        String dispArtist = rawArtistCredit.isEmpty() ? "未知艺人" : rawArtistCredit;
        List<String> creditedArtists = new ArrayList<>();
        java.util.Set<String> seenArtistKeys = new java.util.HashSet<>();
        boolean various = "various artists".equalsIgnoreCase(dispArtist) || "群星".equals(dispArtist);
        if (!various) {
            for (String a : LocalLibrary.splitArtists(dispArtist)) {
                if (!a.isEmpty() && seenArtistKeys.add(LocalLibrary.nameKey(a))) creditedArtists.add(a);
            }
        }
        if (creditedArtists.isEmpty()) {
            for (TidalClient.Track t : tracks) {
                for (String a : LocalLibrary.splitArtists(t.artist)) {
                    if (!a.isEmpty() && seenArtistKeys.add(LocalLibrary.nameKey(a))) creditedArtists.add(a);
                }
            }
        }
        boolean canOpenArtist = !creditedArtists.isEmpty() && !"未知艺人".equals(creditedArtists.get(0));
        TextView aArtist = ui.text(canOpenArtist ? (dispArtist + " ›") : dispArtist, 13, ACCENT, canOpenArtist);
        aArtist.setPadding(0, ui.dp(4), ui.dp(8), ui.dp(6));
        aArtist.setMaxLines(3);
        aArtist.setEllipsize(TextUtils.TruncateAt.END);
        if (canOpenArtist) {
            aArtist.setContentDescription("查看歌手 " + dispArtist + " 的作品");
            aArtist.setOnClickListener(v -> {
                if (creditedArtists.size() == 1) {
                    openArtistByName(creditedArtists.get(0));
                } else {
                    ActionSheet.show(ui, "选择歌手", creditedArtists.toArray(new String[0]), which -> {
                        if (which >= 0 && which < creditedArtists.size()) {
                            openArtistByName(creditedArtists.get(which));
                        }
                    });
                }
            });
        }
        ui.longPressToCopy(aArtist, "歌手", () -> dispArtist);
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
        ClassicalRelease.Tags tags = new ClassicalRelease.Tags();
        for (TidalClient.Track track : tracks) tags.add(track);
        ClassicalRelease release = ClassicalRelease.directory(ui).match(tracks);
        String infoText = (tags.year().isEmpty() || release != null ? "" : "标签年份 " + tags.year() + " · ")
                + tracks.size() + " 首歌曲";
        TextView iView = ui.text(infoText, 10, MUTED, false);
        iView.setPadding(ui.dp(6), 0, 0, 0);
        badges.addView(iView);
        meta.addView(badges);

        banner.addView(meta, new LinearLayout.LayoutParams(0, -2, 1));
        ui.content.addView(banner);
        if (release != null) {
            ClassicalReleaseScreens.add(ui, ui.content, release, ClassicalRelease.summary(release, tags.label(), tags.year()));
        }
        releaseNotes(tracks, release == null ? tags.label() : "");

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
        boolean scoped = ui.localGroup != null && !ui.localGroup.searchScope.isEmpty();
        boolean isCloudAlbum = sample.isWebdav() && MediaServerClient.isMediaServerStreamUrl(ui, sample.webdavUrl);
        if (isCloudAlbum && !PureLocal.on(ui)) {
            Button addCloudPl = ui.secondary(scoped ? "匹配歌曲加入云端歌单" : "整张专辑加入云端歌单",
                    () -> CloudPlaylists.choose(ui, tracks));
            if (MediaServerClient.state().feedback.extended) {
                List<Button> actions = new ArrayList<>();
                if (!scoped && PersonalFeedback.knownAlbum(sample.album))
                    actions.add(ui.secondary("专辑推荐设置", () -> PersonalFeedback.album(ui, sample)));
                if (tracks.size() > 1) actions.add(PersonalFeedback.batchButton(ui, tracks));
                if (!actions.isEmpty()) ui.content.addView(ui.toolbar(actions.toArray(new Button[0])));
            }
            if (!scoped && MediaServerClient.isAdmin(ui)) {
                Button delAlbumBtn = ui.secondary("删除专辑", () -> MediaServerClient.confirmDeleteCloudItems(
                        ui, tracks, true, resolvedAlbum, () -> {
                            ui.localGroup = null;
                            ui.render();
                        }));
                ui.content.addView(ui.toolbar(addCloudPl, delAlbumBtn));
            } else {
                ui.content.addView(addCloudPl);
            }
        } else if (!scoped && !isCloudAlbum && sample.isLocal()) {
            LocalLibrary libOwner = ui.playback != null ? ui.playback.localLibrary : null;
            if (libOwner != null) {
                Button delLocalAlbum = ui.secondary("删除本机专辑", () -> MediaServerClient.confirmDeleteLocalItems(
                        ui, libOwner, tracks, true, resolvedAlbum, () -> {
                            ui.localGroup = null;
                            ui.render();
                        }));
                ui.content.addView(delLocalAlbum);
            }
        }
        if (isCloudAlbum && MediaServerClient.canDownload(ui)) {
            CloudOfflineCache.Stats cacheStats = CloudOfflineCache.albumCacheStats(ui, tracks);
            boolean allCached = cacheStats.cachedCount >= cacheStats.totalCount && cacheStats.totalCount > 0;
            String cacheLabel = allCached
                    ? "✓ 已下载"
                    : (cacheStats.cachedCount > 0
                            ? "离线下载 (" + cacheStats.cachedCount + "/" + cacheStats.totalCount + ")"
                            : "离线下载");
            Button cacheBtn = ui.withIcon(ui.secondary(cacheLabel, () -> {
                if (allCached) {
                    String[] opts = new String[]{
                            scoped ? "下载匹配歌曲到本机" : "原盘下载到本机下载目录",
                            (scoped ? "清除匹配歌曲的离线下载 (" : "清除本专辑离线下载 (") + android.text.format.Formatter.formatShortFileSize(ui, cacheStats.bytes) + ")"
                    };
                    ActionSheet.show(ui, "已离线 · " + resolvedAlbum, opts, which -> {
                        if (which == 0) {
                            CloudOfflineCache.downloadTracksToLocalAsync(ui, tracks, resolvedAlbum);
                        } else {
                            DownloadCenter.confirmRemove(ui, tracks);
                        }
                    });
                } else {
                    CloudOfflineCache.cacheTracksAsync(ui, tracks, resolvedAlbum);
                }
            }), "download", GOLD);
            cacheBtn.setOnLongClickListener(v -> {
                CloudOfflineCache.downloadTracksToLocalAsync(ui, tracks, resolvedAlbum);
                return true;
            });
            ui.content.addView(ui.toolbar(all, random, cacheBtn));
        } else {
            ui.content.addView(ui.toolbar(all, random));
        }

        if (isCloudAlbum && MediaServerClient.isLoggedIn(ui)) {
            attachCloudAlbumRoonSection(tracks, sample, resolvedAlbum);
        }
        ui.aiScreens.albumInsight(AutoDj.albumArtist(sample), sample.album.isEmpty() ? albumName : sample.album, tracks);

        if (ui.classicalScreens.renderAlbumWithWorks(tracks)) return;

        if (!tracks.isEmpty()) {
            RecyclerListKit.StageAdapter stage = ui.mountRecycler(new RecyclerListKit.AlbumTrackAdapter(ui, tracks,
                    index -> ui.catalogueScreens.playTrackInList(tracks, index)));
            if (stage != null && isCloudAlbum) ui.markUpdates.add(stage::notifyDataSetChanged);
            if (ui.revealTrackId != Long.MIN_VALUE) {
                for (int i = 0; i < tracks.size(); i++) {
                    if (tracks.get(i).id == ui.revealTrackId) {
                        ui.revealTrackId = Long.MIN_VALUE;
                        ui.scrollRecyclerToBodyIndex(i, 8);
                        break;
                    }
                }
            }
        }
    }

    /**
     * Asynchronously hydrates Roon-aligned cloud album metadata (custom tags, clickable album
     * credits drilldown, and multi-version edition switcher) without blocking local album render.
     */
    private void attachCloudAlbumRoonSection(List<TidalClient.Track> tracks, TidalClient.Track sample, String resolvedAlbum) {
        LinearLayout host = ui.column();
        host.setPadding(0, ui.dp(2), 0, ui.dp(4));
        ui.content.addView(host);

        String groupKey = LocalLibrary.groupFor(sample, 1).key;
        String entityKey = "album:" + groupKey;
        String artistName = AutoDj.albumArtist(sample);
        android.content.Context appCtx = ui.getApplicationContext();

        ui.worker.submit(() -> {
            List<String> tags = Collections.emptyList();
            org.json.JSONArray credits = new org.json.JSONArray();
            org.json.JSONArray versions = new org.json.JSONArray();
            List<ClassicalRoonHelper.BookletInfo> booklets = Collections.emptyList();
            try { tags = MediaServerClient.fetchAlbumTags(appCtx, entityKey); } catch (Exception ignored) {}
            try { credits = MediaServerClient.fetchAlbumCredits(appCtx, tracks); } catch (Exception ignored) {}
            try { versions = MediaServerClient.fetchAlbumVersions(appCtx, resolvedAlbum, artistName, groupKey); } catch (Exception ignored) {}
            try {
                List<Long> sampleIds = new ArrayList<>();
                for (int i = 0; i < Math.min(tracks.size(), 6); i++) {
                    long tid = tracks.get(i).id;
                    if (tid < 0) sampleIds.add(tid);
                }
                if (!sampleIds.isEmpty()) {
                    booklets = MediaServerClient.fetchAlbumBooklets(appCtx, sampleIds);
                }
            } catch (Exception ignored) {}
            final List<String> finalTags = tags;
            final org.json.JSONArray finalCredits = credits;
            final org.json.JSONArray finalVersions = versions;
            final List<ClassicalRoonHelper.BookletInfo> finalBooklets = booklets;
            ui.runOnUiThread(() -> {
                if (ui.isDestroyed() || host.getParent() == null) return;
                renderCloudAlbumRoonChips(host, entityKey, resolvedAlbum, finalTags, finalCredits, finalVersions, finalBooklets);
            });
        });
    }

    private void renderCloudAlbumRoonChips(
            LinearLayout host,
            String entityKey,
            String resolvedAlbum,
            List<String> tags,
            org.json.JSONArray credits,
            org.json.JSONArray versions,
            List<ClassicalRoonHelper.BookletInfo> booklets) {
        host.removeAllViews();

        // 1. Multi-version edition switcher & PDF booklet banner
        boolean hasVersions = versions != null && versions.length() > 1;
        boolean hasBooklets = booklets != null && !booklets.isEmpty();
        if (hasVersions || hasBooklets) {
            LinearLayout verRow = ui.row();
            verRow.setPadding(0, ui.dp(2), 0, ui.dp(6));
            if (hasVersions) {
                TextView verBtn = ui.text("💿 切换专辑版本 (" + versions.length() + " 个版本) ▾", 12, GOLD, true);
                verBtn.setPadding(ui.dp(11), ui.dp(6), ui.dp(11), ui.dp(6));
                verBtn.setBackground(ui.shapeWithStroke(SURFACE, GOLD, 1, 16));
                verBtn.setOnClickListener(v -> showAlbumVersionsDialog(resolvedAlbum, versions));
                LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(-2, -2);
                vlp.rightMargin = ui.dp(8);
                verRow.addView(verBtn, vlp);
            }
            if (hasBooklets) {
                String bkLabel = booklets.size() == 1 ? "📖 唱片小册子 (PDF)" : ("📖 唱片小册子 (" + booklets.size() + " PDF)");
                TextView bkBtn = ui.text(bkLabel, 12, ACCENT, true);
                bkBtn.setPadding(ui.dp(11), ui.dp(6), ui.dp(11), ui.dp(6));
                bkBtn.setBackground(ui.shapeWithStroke(SURFACE, ACCENT, 1, 16));
                bkBtn.setOnClickListener(v -> BookletPdfViewer.chooseAndOpen(ui, booklets));
                verRow.addView(bkBtn);
            }
            host.addView(verRow);
        }

        // 2. Custom user tags row (synced with Web / server)
        HorizontalScrollView tagScroll = new HorizontalScrollView(ui);
        tagScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout tagRow = ui.row();
        tagRow.setGravity(Gravity.CENTER_VERTICAL);
        tagRow.setPadding(0, ui.dp(2), 0, ui.dp(4));
        TextView tagLabel = ui.text("标签", 11, MUTED, true);
        tagLabel.setPadding(0, 0, ui.dp(6), 0);
        tagRow.addView(tagLabel);
        for (String tag : tags) {
            TextView chip = ui.text("# " + tag + " ×", 11, INK, false);
            chip.setPadding(ui.dp(9), ui.dp(4), ui.dp(9), ui.dp(4));
            chip.setBackground(ui.shape(SURFACE, 14));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.rightMargin = ui.dp(6);
            chip.setOnClickListener(v -> {
                android.content.Context appCtx = ui.getApplicationContext();
                ui.worker.submit(() -> {
                    try {
                        List<String> updated = MediaServerClient.mutateAlbumTag(appCtx, entityKey, tag, false);
                        ui.runOnUiThread(() -> {
                            if (ui.isDestroyed() || host.getParent() == null) return;
                            ui.toast("已移除标签 #" + tag);
                            renderCloudAlbumRoonChips(host, entityKey, resolvedAlbum, updated, credits, versions, booklets);
                        });
                    } catch (Exception err) {
                        ui.runOnUiThread(() -> ui.toast("移除标签失败"));
                    }
                });
            });
            tagRow.addView(chip, lp);
        }
        TextView addTagBtn = ui.text("+ 标签", 11, ACCENT, true);
        addTagBtn.setPadding(ui.dp(9), ui.dp(4), ui.dp(9), ui.dp(4));
        addTagBtn.setBackground(ui.shapeWithStroke(SURFACE, ACCENT, 1, 14));
        addTagBtn.setOnClickListener(v -> {
            EditText input = new EditText(ui);
            input.setHint("如：试音、深夜、古典名盘");
            input.setSingleLine(true);
            LinearLayout wrap = ui.column();
            wrap.setPadding(ui.dp(20), ui.dp(10), ui.dp(20), 0);
            wrap.addView(input);
            new AlertDialog.Builder(ui)
                    .setTitle("添加专辑标签")
                    .setView(wrap)
                    .setNegativeButton("取消", null)
                    .setPositiveButton("添加", (d, w) -> {
                        String raw = input.getText().toString().trim();
                        if (raw.isEmpty()) return;
                        android.content.Context appCtx = ui.getApplicationContext();
                        ui.worker.submit(() -> {
                            try {
                                List<String> updated = MediaServerClient.mutateAlbumTag(appCtx, entityKey, raw, true);
                                ui.runOnUiThread(() -> {
                                    if (ui.isDestroyed() || host.getParent() == null) return;
                                    ui.toast("已添加标签 #" + raw);
                                    renderCloudAlbumRoonChips(host, entityKey, resolvedAlbum, updated, credits, versions, booklets);
                                });
                            } catch (Exception err) {
                                ui.runOnUiThread(() -> ui.toast("添加标签失败"));
                            }
                        });
                    })
                    .show();
        });
        tagRow.addView(addTagBtn);
        tagScroll.addView(tagRow);
        host.addView(tagScroll);

        // 3. Clickable album credits row (label / conductor / ensemble / producer / composer)
        if (credits != null && credits.length() > 0) {
            HorizontalScrollView credScroll = new HorizontalScrollView(ui);
            credScroll.setHorizontalScrollBarEnabled(false);
            LinearLayout credRow = ui.row();
            credRow.setGravity(Gravity.CENTER_VERTICAL);
            credRow.setPadding(0, ui.dp(2), 0, ui.dp(4));
            TextView credLabel = ui.text("演职", 11, MUTED, true);
            credLabel.setPadding(0, 0, ui.dp(6), 0);
            credRow.addView(credLabel);
            int maxChips = Math.min(credits.length(), 14);
            for (int i = 0; i < maxChips; i++) {
                org.json.JSONObject c = credits.optJSONObject(i);
                if (c == null) continue;
                String field = c.optString("field", "").trim();
                String role = c.optString("role", "").trim();
                String value = c.optString("value", "").trim();
                if (field.isEmpty() || value.isEmpty()) continue;
                TextView chip = ui.text((role.isEmpty() ? "" : role + " · ") + value, 11, MUTED, false);
                chip.setPadding(ui.dp(9), ui.dp(4), ui.dp(9), ui.dp(4));
                chip.setBackground(ui.shape(RAISED, 14));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
                lp.rightMargin = ui.dp(6);
                chip.setOnClickListener(v -> openCreditWorksDialog(field, role, value));
                credRow.addView(chip, lp);
            }
            credScroll.addView(credRow);
            host.addView(credScroll);
        }
    }

    private void openCreditWorksDialog(String field, String role, String value) {
        ui.toast("正在检索「" + value + "」关联作品…");
        android.content.Context appCtx = ui.getApplicationContext();
        ui.worker.submit(() -> {
            try {
                org.json.JSONObject res = MediaServerClient.fetchCreditWorks(appCtx, field, value);
                org.json.JSONArray arr = res.optJSONArray("tracks");
                List<TidalClient.Track> matched = new ArrayList<>();
                Map<Long, TidalClient.Track> cloudIndex = new HashMap<>();
                if (ui.playback != null && ui.playback.mediaServerLibrary != null) {
                    for (TidalClient.Track t : ui.playback.mediaServerLibrary.search("", null)) {
                        cloudIndex.put(t.id, t);
                    }
                }
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        org.json.JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        long tid = o.optLong("id", 0L);
                        TidalClient.Track resolved = cloudIndex.get(tid);
                        if (resolved != null) matched.add(resolved);
                    }
                }
                ui.runOnUiThread(() -> {
                    if (ui.isDestroyed()) return;
                    if (matched.isEmpty()) {
                        ui.toast("未在当前云端曲库找到匹配曲目");
                        return;
                    }
                    String[] labels = new String[matched.size()];
                    for (int i = 0; i < matched.size(); i++) {
                        TidalClient.Track t = matched.get(i);
                        labels[i] = t.title + " — " + t.artist + (t.album.isEmpty() ? "" : " 《" + t.album + "》");
                    }
                    new AlertDialog.Builder(ui)
                            .setTitle((role.isEmpty() ? "" : role + " · ") + value + "（" + matched.size() + " 首）")
                            .setItems(labels, (d, which) -> ui.catalogueScreens.playList(matched, which, false))
                            .setPositiveButton("播放全部", (d, w) -> ui.catalogueScreens.playList(matched, 0, false))
                            .setNegativeButton("关闭", null)
                            .show();
                });
            } catch (Exception err) {
                ui.runOnUiThread(() -> ui.toast("检索关联作品失败"));
            }
        });
    }

    private void showAlbumVersionsDialog(String albumTitle, org.json.JSONArray versions) {
        int n = versions.length();
        String[] labels = new String[n];
        String[] groupIds = new String[n];
        for (int i = 0; i < n; i++) {
            org.json.JSONObject v = versions.optJSONObject(i);
            if (v == null) continue;
            groupIds[i] = v.optString("groupId", "");
            String title = v.optString("title", albumTitle);
            String fmt = v.optString("format", "");
            int bd = v.optInt("bitDepth", 0);
            int sr = v.optInt("sampleRate", 0);
            String spec = fmt;
            if (bd > 0 && sr > 0) {
                spec = (spec.isEmpty() ? "" : spec + " ") + bd + "bit/" + (sr / 1000) + "kHz";
            } else if (!v.optString("audioBadge", "").isEmpty()) {
                spec = v.optString("audioBadge", "");
            }
            int cnt = v.optInt("trackCount", 0);
            String src = v.optString("sourceName", "");
            String curMark = v.optBoolean("isCurrent", false) ? " [当前]" : "";
            labels[i] = title + curMark + "\n" + spec + " · " + cnt + "首" + (src.isEmpty() ? "" : " · " + src);
        }
        new AlertDialog.Builder(ui)
                .setTitle("专辑多版本对比 · " + albumTitle)
                .setItems(labels, (d, which) -> {
                    String targetGid = groupIds[which];
                    if (targetGid == null || targetGid.isEmpty() || ui.playback == null || ui.playback.mediaServerLibrary == null) return;
                    List<TidalClient.Track> members = ui.playback.mediaServerLibrary.cachedPopularGroupMembers(1, targetGid);
                    if (!members.isEmpty()) {
                        openGroup(LocalLibrary.groupFor(members.get(0), 1));
                    } else {
                        ui.toast("请先同步云端曲库以切换该版本");
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /**
     * Roon-style "今日听音室" Home Discover sheet aligned with Web:
     * greeting, KPIs, Continue Listening card, 8 Unplayed Blind-Box albums (with shuffle),
     * and Smart Dynamic Playlists.
     */
    void openCloudHomeDiscoverDialog(LocalLibrary library) {
        android.widget.ScrollView scroll = new android.widget.ScrollView(ui);
        LinearLayout root = ui.column();
        root.setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(14));
        root.addView(ui.text("正在为你整理今日唱片架…", 13, MUTED, false));
        scroll.addView(root);

        AlertDialog dlg = new AlertDialog.Builder(ui)
                .setTitle("✦ 今日听音室 · 盲盒与智能歌单")
                .setView(scroll)
                .setNegativeButton("关闭", null)
                .create();
        dlg.show();

        final long[] seedHolder = {System.currentTimeMillis() / 3600000L};
        Runnable[] loader = new Runnable[1];
        loader[0] = () -> {
            android.content.Context appCtx = ui.getApplicationContext();
            long seed = seedHolder[0];
            ui.worker.submit(() -> {
                try {
                    org.json.JSONObject home = MediaServerClient.fetchHomeDiscover(appCtx, seed);
                    org.json.JSONArray smarts = MediaServerClient.fetchSmartPlaylists(appCtx);
                    Map<Long, TidalClient.Track> idx = new HashMap<>();
                    for (TidalClient.Track t : library.search("", null)) idx.put(t.id, t);

                    ui.runOnUiThread(() -> {
                        if (ui.isDestroyed() || !dlg.isShowing()) return;
                        root.removeAllViews();

                        // 1. Greeting + KPIs
                        int hr = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY);
                        String greet = hr < 6 ? "夜深了 · 独享静谧好声" : hr < 12 ? "早安 · 开启今日听音室"
                                : hr < 18 ? "午后 · 挑一张唱片慢慢听" : "晚安 · 沉浸无损聆听";
                        root.addView(ui.text(greet, 16, INK, true));
                        org.json.JSONObject st = home.optJSONObject("libraryStats");
                        if (st != null) {
                            String kpi = st.optInt("albums", 0) + " 张专辑 · "
                                    + st.optInt("tracks", 0) + " 首曲目 · "
                                    + st.optInt("hiresCount", 0) + " Hi-Res · "
                                    + st.optInt("unplayedCount", 0) + " 首未探索";
                            TextView kv = ui.text(kpi, 12, GOLD, false);
                            kv.setPadding(0, ui.dp(4), 0, ui.dp(10));
                            root.addView(kv);
                        }

                        // 2. Continue Listening card
                        org.json.JSONObject cont = home.optJSONObject("continueListening");
                        org.json.JSONObject contTr = cont != null ? cont.optJSONObject("track") : null;
                        if (contTr != null) {
                            long cid = contTr.optLong("id", 0L);
                            TidalClient.Track localTr = idx.get(cid);
                            if (localTr != null) {
                                LinearLayout card = ui.column();
                                card.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
                                card.setBackground(ui.shapeWithStroke(SURFACE, GOLD, 1, 12));
                                card.addView(ui.text("继续上次聆听", 11, GOLD, true));
                                card.addView(ui.text(localTr.title + " — " + localTr.artist, 14, INK, true));
                                card.setOnClickListener(v -> {
                                    dlg.dismiss();
                                    ui.catalogueScreens.playList(Collections.singletonList(localTr), 0, false);
                                });
                                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                                lp.bottomMargin = ui.dp(12);
                                root.addView(card, lp);
                            }
                        }

                        // 3. Unplayed Blind-Box Albums
                        LinearLayout boxHead = ui.row();
                        boxHead.setGravity(Gravity.CENTER_VERTICAL);
                        TextView bhTitle = ui.text("✦ 尘封黑胶盲盒（从未听过）", 14, GOLD, true);
                        boxHead.addView(bhTitle, new LinearLayout.LayoutParams(0, -2, 1));
                        TextView shuffleBtn = ui.text("换一批 ↻", 12, ACCENT, true);
                        shuffleBtn.setPadding(ui.dp(8), ui.dp(4), ui.dp(8), ui.dp(4));
                        shuffleBtn.setOnClickListener(v -> {
                            seedHolder[0] = System.nanoTime();
                            ui.toast("正在重新抽取盲盒…");
                            loader[0].run();
                        });
                        boxHead.addView(shuffleBtn);
                        root.addView(boxHead);

                        org.json.JSONArray unplayed = home.optJSONArray("unplayedAlbums");
                        if (unplayed != null && unplayed.length() > 0) {
                            for (int i = 0; i < Math.min(8, unplayed.length()); i++) {
                                org.json.JSONObject al = unplayed.optJSONObject(i);
                                if (al == null) continue;
                                String gid = al.optString("id", "");
                                String title = al.optString("title", "未知专辑");
                                String artist = al.optString("artist", "");
                                String year = al.optString("year", "");
                                TextView row = ui.text("💿 " + localAlbumPrefix(library.cachedPopularGroupMembers(1, gid)) + title + (artist.isEmpty() ? "" : " · " + artist)
                                        + (year.isEmpty() ? "" : " (" + year + ")"), 13, INK, false);
                                row.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
                                row.setBackground(ui.shape(SURFACE, 8));
                                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
                                rlp.topMargin = ui.dp(5);
                                row.setOnClickListener(v -> {
                                    List<TidalClient.Track> ms = library.cachedPopularGroupMembers(1, gid);
                                    if (!ms.isEmpty()) {
                                        dlg.dismiss();
                                        openGroup(LocalLibrary.groupFor(ms.get(0), 1));
                                    } else {
                                        ui.toast("请先同步云端曲库以打开该专辑");
                                    }
                                });
                                root.addView(row, rlp);
                            }
                        } else {
                            root.addView(ui.text("你已经把每张唱片都听过一遍了！", 12, MUTED, false));
                        }

                        // 4. Smart Dynamic Playlists
                        if (smarts != null && smarts.length() > 0) {
                            TextView spHead = ui.text("✦ 智能动态歌单", 14, GOLD, true);
                            spHead.setPadding(0, ui.dp(14), 0, ui.dp(4));
                            root.addView(spHead);
                            for (int i = 0; i < smarts.length(); i++) {
                                org.json.JSONObject sp = smarts.optJSONObject(i);
                                if (sp == null) continue;
                                String spId = sp.optString("id", "");
                                String spTitle = sp.optString("title", "动态歌单");
                                int cnt = sp.optInt("count", 0);
                                String spSub = sp.optString("subtitle", "");
                                TextView row = ui.text("♫ " + spTitle + " (" + cnt + " 首)" + (spSub.isEmpty() ? "" : " — " + spSub), 13, INK, false);
                                row.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
                                row.setBackground(ui.shape(RAISED, 8));
                                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
                                rlp.topMargin = ui.dp(5);
                                row.setOnClickListener(v -> {
                                    ui.toast("正在加载「" + spTitle + "」…");
                                    ui.worker.submit(() -> {
                                        try {
                                            org.json.JSONArray trs = MediaServerClient.fetchSmartPlaylistTracks(appCtx, spId);
                                            List<TidalClient.Track> list = new ArrayList<>();
                                            for (int k = 0; k < trs.length(); k++) {
                                                org.json.JSONObject o = trs.optJSONObject(k);
                                                if (o == null) continue;
                                                TidalClient.Track resolved = idx.get(o.optLong("id", 0L));
                                                if (resolved != null) list.add(resolved);
                                            }
                                            ui.runOnUiThread(() -> {
                                                if (ui.isDestroyed()) return;
                                                if (list.isEmpty()) {
                                                    ui.toast("该动态歌单暂无匹配曲目");
                                                } else {
                                                    dlg.dismiss();
                                                    ui.catalogueScreens.playList(list, 0, false);
                                                    ui.toast("开始播放「" + spTitle + "」(" + list.size() + " 首)");
                                                }
                                            });
                                        } catch (Exception err) {
                                            ui.runOnUiThread(() -> ui.toast("加载智能歌单失败"));
                                        }
                                    });
                                });
                                root.addView(row, rlp);
                            }
                        }
                    });
                } catch (Exception err) {
                    ui.runOnUiThread(() -> {
                        if (!ui.isDestroyed() && dlg.isShowing()) {
                            root.removeAllViews();
                            root.addView(ui.text("加载今日听音室失败（请检查网络连接）", 13, MUTED, false));
                        }
                    });
                }
            });
        };
        loader[0].run();
    }

    /**
     * Instant Pinyin Initials & Full-Text Lyrics Search dialog powered by server `quick-search`.
     */
    void openCloudQuickSearchDialog(LocalLibrary library) {
        String user = CloudPersonal.account(ui);
        if (user.isEmpty()) return;
        LinearLayout root = ui.column();
        root.setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(6));

        EditText inp = new EditText(ui);
        inp.setHint("输入歌名、艺人、拼音首字母(如 zjl) 或任意一句歌词…");
        inp.setSingleLine(true);
        root.addView(inp);

        TextView status = ui.text("支持中英文、拼音首字母与歌词全文毫秒级检索", 12, MUTED, false);
        status.setPadding(0, ui.dp(4), 0, ui.dp(8));
        root.addView(status);

        android.widget.ScrollView scroll = new android.widget.ScrollView(ui);
        LinearLayout resultsBox = ui.column();
        scroll.addView(resultsBox);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, ui.dp(340)));

        AlertDialog dlg = new AlertDialog.Builder(ui)
                .setTitle("🔍 极速瞬搜 · 拼音 / 歌词全文")
                .setView(root)
                .setNegativeButton("关闭", null)
                .create();
        dlg.show();

        final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
        final Runnable[] pending = new Runnable[1];
        final int[] seq = {0};

        inp.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                if (pending[0] != null) handler.removeCallbacks(pending[0]);
                String q = s == null ? "" : s.toString().trim();
                int mySeq = ++seq[0];
                pending[0] = () -> {
                    if (!dlg.isShowing() || !user.equals(CloudPersonal.account(ui))) return;
                    status.setText(q.isEmpty() ? "正在读取最近播放…" : "正在检索「" + q + "」…");
                    android.content.Context appCtx = ui.getApplicationContext();
                    ui.worker.submit(() -> {
                        try {
                            org.json.JSONObject res = MediaServerClient.quickSearch(appCtx, user, q);
                            ui.runOnUiThread(() -> {
                                if (ui.isDestroyed() || !dlg.isShowing() || mySeq != seq[0]
                                        || library != ui.activeLibrary() || !user.equals(CloudPersonal.account(ui))) return;
                                resultsBox.removeAllViews();
                                int totalHits = 0;

                                org.json.JSONArray trs = res.optJSONArray("tracks");
                                if (trs != null && trs.length() > 0) {
                                    resultsBox.addView(ui.text((q.isEmpty() ? "最近播放 (" : "匹配歌曲 (") + trs.length() + ")", 12, GOLD, true));
                                    for (int i = 0; i < Math.min(12, trs.length()); i++) {
                                        org.json.JSONObject o = trs.optJSONObject(i);
                                        if (o == null) continue;
                                        TidalClient.Track t = library.trackOrNull(o.optLong("id", 0L));
                                        if (t == null) continue;
                                        totalHits++;
                                        TextView row = ui.text("♪ " + localTrackPrefix(t) + t.title + " — " + t.artist, 13, INK, false);
                                        row.setPadding(ui.dp(8), ui.dp(7), ui.dp(8), ui.dp(7));
                                        row.setBackground(ui.shape(SURFACE, 8));
                                        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                                        lp.topMargin = ui.dp(4);
                                        row.setOnClickListener(v -> {
                                            if (library != ui.activeLibrary() || !user.equals(CloudPersonal.account(ui))) return;
                                            dlg.dismiss();
                                            ui.catalogueScreens.playTrackInList(Collections.singletonList(t), 0);
                                        });
                                        resultsBox.addView(row, lp);
                                        ui.versions.addBadge(resultsBox, t, o, () -> {
                                            if (dlg.isShowing() && q.equals(inp.getText().toString().trim())) {
                                                inp.setText(q);
                                                inp.setSelection(q.length());
                                            }
                                        }, dlg::dismiss);
                                    }
                                }

                                org.json.JSONArray lyr = res.optJSONArray("lyrics");
                                if (lyr != null && lyr.length() > 0) {
                                    TextView lh = ui.text("歌词全文命中 (" + lyr.length() + ")", 12, GOLD, true);
                                    lh.setPadding(0, ui.dp(10), 0, ui.dp(2));
                                    resultsBox.addView(lh);
                                    for (int i = 0; i < Math.min(12, lyr.length()); i++) {
                                        org.json.JSONObject o = lyr.optJSONObject(i);
                                        if (o == null) continue;
                                        TidalClient.Track t = library.trackOrNull(o.optLong("id", 0L));
                                        if (t == null) continue;
                                        totalHits++;
                                        String snip = o.optString("snippet", "").replaceAll("<[^>]+>", "");
                                        TextView row = ui.text("📝 " + localTrackPrefix(t) + t.title + " · " + t.artist + "\n“" + snip + "”", 12, INK, false);
                                        row.setPadding(ui.dp(8), ui.dp(7), ui.dp(8), ui.dp(7));
                                        row.setBackground(ui.shape(RAISED, 8));
                                        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                                        lp.topMargin = ui.dp(4);
                                        row.setOnClickListener(v -> {
                                            if (library != ui.activeLibrary() || !user.equals(CloudPersonal.account(ui))) return;
                                            dlg.dismiss();
                                            ui.catalogueScreens.playTrackInList(Collections.singletonList(t), 0);
                                        });
                                        resultsBox.addView(row, lp);
                                    }
                                }

                                org.json.JSONArray albs = res.optJSONArray("albums");
                                if (albs != null && albs.length() > 0) {
                                    TextView ah = ui.text("匹配专辑 (" + albs.length() + ")", 12, GOLD, true);
                                    ah.setPadding(0, ui.dp(10), 0, ui.dp(2));
                                    resultsBox.addView(ah);
                                    for (int i = 0; i < Math.min(8, albs.length()); i++) {
                                        org.json.JSONObject a = albs.optJSONObject(i);
                                        if (a == null) continue;
                                        String gid = a.optString("id", "");
                                        String title = a.optString("title", "");
                                        String artist = a.optString("artist", "");
                                        totalHits++;
                                        TextView row = ui.text("💿 " + localAlbumPrefix(library.cachedPopularGroupMembers(1, gid)) + title + (artist.isEmpty() ? "" : " · " + artist), 13, INK, false);
                                        row.setPadding(ui.dp(8), ui.dp(7), ui.dp(8), ui.dp(7));
                                        row.setBackground(ui.shape(SURFACE, 8));
                                        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                                        lp.topMargin = ui.dp(4);
                                        row.setOnClickListener(v -> {
                                            List<TidalClient.Track> ms = library.cachedPopularGroupMembers(1, gid);
                                            if (!ms.isEmpty()) {
                                                dlg.dismiss();
                                                openGroup(LocalLibrary.groupFor(ms.get(0), 1));
                                            }
                                        });
                                        resultsBox.addView(row, lp);
                                    }
                                }

                                status.setText(q.isEmpty() ? "可搜索拼音首字母或歌词" : totalHits > 0 ? "共找到 " + totalHits + " 条结果（点击直接播放/打开）" : "未找到匹配结果，可尝试拼音首字母或换个关键词");
                            });
                        } catch (Exception err) {
                            ui.runOnUiThread(() -> {
                                if (!ui.isDestroyed() && dlg.isShowing()) status.setText("检索失败，请检查网络连接");
                            });
                        }
                    });
                };
                handler.postDelayed(pending[0], 220);
            }
        });
        inp.setText("");
    }

    void openArtistByName(String artistName) {
        if (artistName == null || artistName.trim().isEmpty()) return;
        String clean = artistName.trim();
        String key = LocalLibrary.nameKey(clean) + "\u0000";
        LocalLibrary lib = ui.activeLibrary();
        int cat = 3;
        if (lib != null && lib.cachedPopularGroupMembers(3, key).isEmpty()
                && !lib.cachedPopularGroupMembers(4, key).isEmpty()) {
            cat = 4;
        }
        openGroup(new LocalGroup(key, clean, "", cat));
    }

    void openGroup(LocalGroup group) {
        if (group == null) return;
        if (ui.page == Page.LOCAL && ui.localGroup != null
                && ui.localGroup.key.equals(group.key) && ui.localGroup.category == group.category) {
            return;
        }
        ui.pushCurrentForBack();
        ui.localPlaylist = null;
        ui.localSmart = null;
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
        if (order == 4 || tracks.size() <= 1) return;
        java.text.Collator collator = java.text.Collator.getInstance();
        Map<TidalClient.Track, java.text.CollationKey> primary = new java.util.IdentityHashMap<>(tracks.size());
        Map<TidalClient.Track, java.text.CollationKey> secondary = new java.util.IdentityHashMap<>(tracks.size());
        Map<TidalClient.Track, Integer> years = order == 3 ? new java.util.IdentityHashMap<>(tracks.size()) : null;
        for (TidalClient.Track t : tracks) {
            if (Thread.currentThread().isInterrupted()) return;
            if (order == 1) primary.put(t, collator.getCollationKey(t.artist == null ? "" : t.artist));
            else if (order == 2) primary.put(t, collator.getCollationKey(t.album == null ? "" : t.album));
            else if (order == 3) years.put(t, yearNumber(t.payload.optString("year")));
            secondary.put(t, collator.getCollationKey(t.title == null ? "" : t.title));
        }
        java.util.Collections.sort(tracks, (a, b) -> {
            int key;
            if (order == 1 || order == 2) key = primary.get(a).compareTo(primary.get(b));
            else if (order == 3) key = Integer.compare(years.get(b), years.get(a));
            else key = 0;
            return key != 0 ? key : secondary.get(a).compareTo(secondary.get(b));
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

    private static final class LocalSearchBundle {
        final LocalLibrary library;
        final long revision;
        final String query;
        final int sortOrder;
        final SmartSearch.Result result;
        final CloudVersionSearch versions;
        final int[] counts;

        LocalSearchBundle(LocalLibrary library, long revision, String query, int sortOrder, SmartSearch.Result result,
                          CloudVersionSearch versions) {
            this.versions = versions;
            this.sortOrder = sortOrder;
            this.library = library;
            this.revision = revision;
            this.query = query;
            this.result = result;
            counts = new int[]{result.tracks.size(), result.albums.size(), result.playlists.size(), result.artists.size()};
        }
    }

    private LocalSearchBundle cachedSearch;
    private int searchSeq;
    private Future<?> activeSearchFuture;
    private boolean searching;

    void cancelSearch() {
        searchSeq++;
        if (activeSearchFuture != null) activeSearchFuture.cancel(true);
        activeSearchFuture = null;
        searching = false;
    }

    void localResults(String query) {
        if (ui.remoteScreens.browsingPeerLibrary()) {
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
            ui.content.addView(ui.lines("可组合条件，例如 艺人:周杰伦 年份:2000-2009。用双引号查找完整短语。", 12, MUTED, false, 3));
            if (cloudMode && MediaServerClient.isLoggedIn(ui) && ui.activeLibrary() != null) {
                Button qs = ui.withIcon(ui.secondary("拼音 / 歌词全文极速瞬搜",
                        () -> openCloudQuickSearchDialog(ui.activeLibrary())), "search", GOLD);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                lp.bottomMargin = ui.dp(10);
                ui.content.addView(qs, lp);
            }
            ui.searchStart(cloudMode ? "搜索云端曲库" : "搜索本地音乐", "可以按歌曲、艺人、专辑、流派或年份查找。");
            return;
        }
        if (ui.playback == null) return;
        LocalLibrary activeLib = ui.activeLibrary();
        if (activeLib == null || !activeLib.isReady()) {
            ui.empty("正在加载曲库索引…", "");
            return;
        }
        long rev = activeLib.revision();
        int sortOrder = ui.localSort;
        CloudVersionSearch versions = activeLib.versionSearch();
        LocalSearchBundle cached = cachedSearch;
        if (cached != null && cached.library == activeLib && cached.revision == rev && cached.versions == versions
                && cached.query.equals(query) && cached.sortOrder == sortOrder) {
            renderLocalSearchBundle(activeLib, cloudMode, query, cached);
            return;
        }
        cancelSearch();
        int seq = searchSeq;
        searching = true;
        LinearLayout destination = ui.content;
        TextView loading = ui.text("正在搜索「" + query + "」…", 13, MUTED, false);
        loading.setPadding(0, ui.dp(16), 0, ui.dp(16));
        destination.addView(loading);
        // Don't block the song list on the first construction of the artist and album indexes.
        boolean showSongsFirst = ui.filter == 0 && (query.equals(ui.liveQuery)
                || SmartSearch.structured(query) || !LibrarySearch.looksNatural(query));
        activeSearchFuture = libraryWorker.submit(() -> {
            SmartSearch.Prepared prepared = SmartSearch.prepare(activeLib, query, ties -> sortLocal(ties, sortOrder));
            List<TidalClient.Track> result = prepared.tracks;
            if (Thread.currentThread().isInterrupted()) return;
            boolean early = showSongsFirst && !result.isEmpty();
            if (early) ui.handler.post(() -> {
                if (ui.isDestroyed() || seq != searchSeq || ui.page != Page.SEARCH || ui.content != destination
                        || activeLib.revision() != rev || activeLib != ui.activeLibrary()
                        || activeLib.versionSearch() != versions) return;
                ui.resetListStageForReplace();
                ui.searchKinds(new int[]{result.size(), 0, 0, 0});
                ui.catalogueScreens.showTracks(result, false);
                kindPickedFor = query;
            });
            SmartSearch.Result complete = SmartSearch.finish(activeLib, query, prepared);
            if (Thread.currentThread().isInterrupted()) return;
            LocalSearchBundle bundle = new LocalSearchBundle(activeLib, rev, query, sortOrder, complete, versions);
            ui.handler.post(() -> {
                if (ui.isDestroyed() || seq != searchSeq || ui.page != Page.SEARCH || ui.content != destination) return;
                searching = false;
                activeSearchFuture = null;
                if (activeLib != ui.activeLibrary() || activeLib.revision() != rev || activeLib.versionSearch() != versions) {
                    ui.refreshLocalResults();
                    return;
                }
                cachedSearch = bundle;
                if (early && ui.filter == 0 && destination.getChildCount() > 1) {
                    ui.searchKinds(bundle.counts, true);
                    return;
                }
                ui.resetListStageForReplace();
                renderLocalSearchBundle(activeLib, cloudMode, query, bundle);
                ui.renderedKey = ui.pageKey();
            });
        });
    }

    private String localTrackPrefix(TidalClient.Track track) {
        if (track.isWebdav() && CloudOfflineCache.isCachedRecently(ui, track)) return "✓ 已下载 · ";
        String hint = ui.downloaded == null ? null : ui.downloaded.displayMark(track);
        return hint == null ? "" : hint + " · ";
    }

    private String localAlbumPrefix(List<TidalClient.Track> tracks) {
        if (tracks.isEmpty()) return "";
        TidalClient.Track first = tracks.get(0);
        if (!first.isWebdav() || !first.webdavUrl.contains("/api/stream/")) return "";
        int cached = CloudOfflineCache.albumCacheStats(ui, tracks).cachedCount;
        int saved = ui.downloaded == null ? 0 : ui.downloaded.localCount(first);
        int count = Math.max(cached, saved);
        return count > 0 ? "本地 " + count + " 首 · " : "";
    }

    private void renderLocalSearchBundle(LocalLibrary activeLib, boolean cloudMode, String query, LocalSearchBundle bundle) {
        int[] counts = bundle.counts;
        if (!query.equals(kindPickedFor)) {
            kindPickedFor = query;
            if (counts[ui.filter] == 0) {
                for (int i = 0; i < counts.length; i++) if (counts[i] > 0) { ui.filter = i; break; }
            }
        }
        ui.searchKinds(counts);
        SmartSearch.Result result = bundle.result;
        String scope = result.structured ? query : "";
        if (!result.structured && ui.filter == 0 && !query.equals(ui.liveQuery) && ui.forYou.naturalSearch(query,
                result.tracks.isEmpty() && result.albums.isEmpty() && result.artists.isEmpty())) return;
        if (counts[ui.filter] == 0) {
            ui.empty("没有找到匹配的" + (cloudMode ? "云端" : "本地") + MainActivity.SEARCH_KINDS[ui.filter], "换个关键词，或切换到其他来源搜索。");
            return;
        }
        switch (ui.filter) {
            case 1:
            case 3:
                List<LocalGroup> matches = ui.filter == 1 ? result.albums : result.artists;
                RecyclerListKit.StageAdapter results = ui.mountRecycler(new RecyclerListKit.EntryAdapter(ui, matches.size(), (idx, out) -> {
                    LocalGroup group = matches.get(idx);
                    String detail = group.members.size() + " 首歌曲";
                    if (!group.detail.isEmpty()) detail = group.detail + " · " + detail;
                    out.title = group.label;
                    String prefix = cloudMode && group.category == 1 ? localAlbumPrefix(group.members) : "";
                    out.detail = prefix + detail;
                    if (!prefix.isEmpty()) out.detailColor = ACCENT;
                    if (!group.members.isEmpty()) {
                        TidalClient.Track first = group.members.get(0);
                        out.artLoader = img -> ui.artwork.load(img, first, 160);
                    }
                    out.onClick = () -> ui.remoteScreens.openLocalGroup(scopedGroup(group, scope));
                }));
                if (cloudMode && results != null) ui.markUpdates.add(results::notifyDataSetChanged);
                break;
            case 2:
                List<String> plNames = result.playlists;
                ui.mountRecycler(new RecyclerListKit.EntryAdapter(ui, plNames.size(), (idx, out) -> {
                    String name = plNames.get(idx);
                    out.title = name;
                    out.detail = activeLib.search("", name).size() + " 首歌曲";
                    out.onClick = () -> {
                        ui.pushCurrentForBack();
                        ui.localPlaylist = name;
                        ui.localGroup = null;
                        ui.localSmart = null;
                        ui.openLocalDetail();
                    };
                }));
                break;
            default:
                ui.catalogueScreens.showTracks(result.tracks, false);
        }
    }

    void chooseSearchField() {
        String[] fields = {"艺人", "歌名", "专辑", "年份", "流派", "格式", "音质", "地区", "作曲"};
        String[] samples = {"周杰伦", "夜曲", "\"Kind of Blue\"", "2000-2009", "爵士", "FLAC", "Hi-Res", "日本", "久石让"};
        String[] choices = new String[fields.length];
        for (int i = 0; i < choices.length; i++) choices[i] = fields[i] + "    例如 " + fields[i] + ":" + samples[i];
        ActionSheet.list(ui, "添加搜索条件", choices, index -> {
            if (index < 0 || index >= fields.length) return;
            EditText editor = ui.root.findViewWithTag("local-search");
            if (editor == null) return;
            String previous = editor.getText().toString().trim();
            editor.setText((previous.isEmpty() ? "" : previous + " ") + fields[index] + ":");
            editor.setSelection(editor.length());
            editor.requestFocus();
            editor.post(() -> ui.getSystemService(android.view.inputmethod.InputMethodManager.class)
                    .showSoftInput(editor, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT));
        });
    }

    private static LocalGroup scopedGroup(LocalGroup group, String query) {
        return query.isEmpty() ? group : new LocalGroup(group.key, group.label, group.detail, group.category, query, null);
    }

    private View searchGroupRow(LocalGroup group, String scope) {
        String detail = group.members.size() + " 首歌曲";
        if (!group.detail.isEmpty()) detail = group.detail + " · " + detail;
        LinearLayout row = ui.entry(group.label, detail, "", () -> ui.remoteScreens.openLocalGroup(scopedGroup(group, scope)));
        ui.artwork.load((ImageView) row.getChildAt(0), group.members.get(0), 160);
        return row;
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
        Thread thread = new Thread(ServerProfiles.scoped(task), "library-browse");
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

    private void prepareTab(LocalLibrary library, List<?> pageKey, LinearLayout meta, Supplier<TabContent> prepare) {
        long revision = library.revision();
        if (indexedLibrary != library || indexedRevision != revision) {
            for (Future<?> task : preparingTabs.values()) task.cancel(true);
            preparingTabs.clear();
            // Retain the other library's pages in the same bounded LRU.
            preparedTabs.keySet().removeIf(k -> k.get(0) == library && !k.get(1).equals(revision));
            indexedLibrary = library;
            indexedRevision = revision;
        }
        List<?> key = Arrays.asList(library, revision, pageKey);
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
        boolean visible = pendingTab != null && waitingForContent() && key.equals(pendingTab.key);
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
        return (searching && ui.page == Page.SEARCH)
                || (pendingTab != null && ui.page == Page.LOCAL && ui.content == pendingTab.destination);
    }

    void clearContent() {
        recyclerIndexed = false;
        activeSectionPlan = null;
        cancelSearch();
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
            if (Thread.currentThread().isInterrupted()) return Collections.emptyList();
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
        return LocalLibrary.matchingGroups(groups, query);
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
                    if (ui.activeLibrary() == ui.playback.mediaServerLibrary) {
                        MediaServerClient.editPlaylist(ui, name, Collections.emptyList(), true);
                        return;
                    }
                    ui.activeLibrary().deletePlaylist(name);
                    ui.localPlaylist = null;
                    ui.playback.libraryChanged();
                }).show();
    }
}
