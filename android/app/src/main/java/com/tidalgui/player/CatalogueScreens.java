package com.tidalgui.player;

import android.app.AlertDialog;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.media3.common.util.UnstableApi;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.BG;
import static com.tidalgui.player.ListeningRoomColors.GOLD;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.RAISED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/** Part of {@link MainActivity}: CatalogueScreens. */
@UnstableApi
final class CatalogueScreens {
    final MainActivity ui;

    CatalogueScreens(MainActivity ui) {
        this.ui = ui;
    }

    static final int PAGE_SIZE = 50;
    ArtistDetails artistDetails;
    boolean showAllArtistTracks;
    int growTotal;
    boolean hasMore;
    /** Pages already loaded this session, so going back or reopening them needs no request. */
    final PageCache pageCache = new PageCache(PageCache.CAPACITY);
    /** Cache key of the page being loaded; its result is stored when it arrives. */
    private String loadingKey;

    void catalogue() {
        if (ui.page == Page.SEARCH) {
            if (!ui.term.isEmpty()) ui.searchKinds(null);
        } else if (ui.page != Page.COLLECTION) {
            android.widget.HorizontalScrollView chips = ui.tabs(new String[]{"歌曲", "专辑", "歌单", "艺人", "自建"},
                    ui.libraryFilter, index -> {
                        ui.libraryFilter = index;
                        load(false);
                    });
            LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
            layout.bottomMargin = ui.dp(8);
            ui.content.addView(chips, layout);
        } else {
            artHeader(artistDetails == null ? ui.collection : artistDetails.artist);
        }

        if (ui.catalogueLoading && ui.tracks.isEmpty() && ui.collections.isEmpty()) {
            ui.empty("正在加载…", "");
        } else if (!ui.notice.isEmpty()) {
            ui.empty(ui.notice, "");
            if (ui.notice.startsWith("加载失败")) ui.content.addView(ui.action("重试", "重试", () -> load(false)));
        } else if (artistDetails != null) {
            if (!ui.tracks.isEmpty()) {
                ui.section("热门歌曲");
                showTracks(new ArrayList<>(ui.tracks), false, showAllArtistTracks ? Integer.MAX_VALUE : 8, false);
                if (ui.tracks.size() > 8) {
                    String label = showAllArtistTracks ? "收起热门歌曲" : "查看全部热门歌曲";
                    ui.content.addView(ui.action(label, label, () -> {
                        showAllArtistTracks = !showAllArtistTracks;
                        ui.render();
                    }));
                }
            }
            albumSection("专辑", artistDetails.albums);
            albumSection("单曲与 EP", artistDetails.singles);
            artistSection("相似艺人", artistDetails.similar);
            if (!artistDetails.biography.isEmpty()) {
                ui.section("艺人简介");
                TextView biography = ui.text(artistDetails.biography, 15, INK, false);
                biography.setMaxLines(5);
                biography.setEllipsize(android.text.TextUtils.TruncateAt.END);
                ui.content.addView(biography);
                ui.content.addView(ui.action("阅读简介", "阅读艺人简介", () -> new AlertDialog.Builder(ui)
                        .setTitle(artistDetails.artist.title).setMessage(artistDetails.biography)
                        .setPositiveButton("关闭", null).show()));
            }
            if (ui.tracks.isEmpty() && artistDetails.albums.isEmpty() && artistDetails.singles.isEmpty()
                    && artistDetails.similar.isEmpty() && artistDetails.biography.isEmpty()) {
                ui.empty("暂无艺人作品", "");
            }
        } else if (!ui.tracks.isEmpty() || !ui.collections.isEmpty()) {
            boolean artistAlbumsFollow = ui.page == Page.COLLECTION && ui.collection != null
                    && ui.collection.kind == TidalClient.Collection.Kind.ARTIST && !ui.collections.isEmpty();
            if (!ui.tracks.isEmpty()) {
                List<TidalClient.Track> list = new ArrayList<>(ui.tracks);
                if (ui.page != Page.COLLECTION || ui.collection == null
                        || ui.collection.kind != TidalClient.Collection.Kind.ALBUM
                        || !ui.classicalScreens.renderAlbumWithWorks(list)) {
                    showTracks(list, ui.page == Page.LIBRARY, Integer.MAX_VALUE, !artistAlbumsFollow);
                }
            }
            if (artistAlbumsFollow) {
                // 网易云 and Qobuz artists: their albums, recycled in the chosen album view.
                List<TidalClient.Collection> colSnapshot = new ArrayList<>(ui.collections);
                List<AlbumViews.Item> albums = new ArrayList<>(colSnapshot.size());
                for (TidalClient.Collection item : colSnapshot) albums.add(albumItem(item));
                albumHeading("专辑");
                RecyclerListKit.AlbumMarkLookup lookup = idx -> {
                            TidalClient.Collection item = colSnapshot.get(idx);
                            return item.kind == TidalClient.Collection.Kind.ALBUM && ui.downloaded != null
                                    ? ui.downloaded.displayCount(item) : 0;
                        };
                RecyclerListKit.StageAdapter stage = ui.albumViews.showRecycler("artist:" + ui.collection.id, albums, lookup);
                if (stage != null && lookup != null) {
                    ui.downloadScreens.mark(stage::notifyDataSetChanged);
                }
            } else if (!ui.collections.isEmpty()) {
                showCollections(new ArrayList<>(ui.collections));
            }
        } else if (ui.page == Page.SEARCH && ui.term.isEmpty()) {
            ui.searchStart("搜索 " + ui.searchSource.label, "输入歌曲名、艺人名，或按类型查找专辑和歌单");
        } else {
            ui.empty("暂无内容", "");
        }
        if (hasMore) ui.addListFooter(ui.action("加载更多", "加载更多", () -> load(true)));
    }

    void load(boolean append) {
        int request = ++ui.generation;
        if (ui.catalogue != null) ui.catalogue.cancel(true);
        SearchSource source = PageCache.source(ui.page, ui.searchSource, ui.collection);
        boolean useNetease = source == SearchSource.NETEASE;
        boolean useQobuz = source == SearchSource.QOBUZ;
        TidalClient api = source == SearchSource.TIDAL ? ui.remoteScreens.tidalApi() : null;
        NeteaseClient netease = useNetease && ui.playback != null ? ui.playback.netease() : null;
        QobuzClient qobuz = useQobuz && ui.playback != null ? ui.playback.qobuz() : null;
        String key = pageKey(source, api, netease, qobuz);
        // An account or endpoint may have changed since the first page was displayed.
        append = append && key.equals(loadingKey);
        loadingKey = key;
        if (!append) {
            ui.tracks.clear();
            ui.collections.clear();
            artistDetails = null;
            showAllArtistTracks = false;
        }
        ui.notice = "";
        hasMore = false;
        ui.catalogueLoading = false;
        if (ui.page == Page.SEARCH && ui.term.isEmpty()) {
            ui.render();
            return;
        }
        if (useQobuz && (qobuz == null || !qobuz.signedIn())) {
            ui.notice = qobuz == null ? "播放器正在连接，请稍后重试" : "请先在 Qobuz 首页登录";
            ui.render();
            return;
        }
        if (useNetease && netease == null) {
            ui.notice = "播放器正在连接，请稍后重试";
            ui.render();
            return;
        }
        if (!useNetease && !useQobuz && api == null) {
            ui.notice = "请先登录 TIDAL";
            ui.render();
            return;
        }
        if (!append) {
            PageCache.Entry cached = pageCache.get(key, System.currentTimeMillis(),
                    PageCache.ttl(ui.page, ui.page == Page.COLLECTION ? ui.collection.kind : null), pageVersion());
            if (cached != null) {
                ui.tracks.addAll(cached.tracks);
                ui.collections.addAll(cached.collections);
                artistDetails = cached.artist;
                hasMore = cached.more;
                ui.render();
                return;
            }
        }
        Page requestedPage = ui.page;
        int requestedFilter = requestedPage == Page.LIBRARY ? ui.libraryFilter : ui.filter;
        String query = ui.term;
        TidalClient.Collection selected = ui.collection;
        boolean collectionList = requestedPage != Page.COLLECTION && requestedFilter != 0;
        int offset = collectionList ? ui.collections.size() : ui.tracks.size();
        ui.catalogueLoading = true;
        ui.render();
        ui.catalogue = ui.worker.submit(() -> {
            try {
                if (requestedPage == Page.COLLECTION && selected.kind == TidalClient.Collection.Kind.ARTIST
                        && !useNetease && !useQobuz) {
                    ArtistDetails details = new ArtistDetails(api, selected);
                    ui.runOnUiThread(() -> {
                        if (!current(request, requestedPage)) return;
                        artistDetails = details;
                        ui.tracks.addAll(details.top);
                        finishLoad(false);
                    });
                } else if (collectionList) {
                    TidalClient.Collection.Kind kind;
                    switch (requestedFilter) {
                        case 1: kind = TidalClient.Collection.Kind.ALBUM; break;
                        case 3: kind = TidalClient.Collection.Kind.ARTIST; break;
                        default: kind = TidalClient.Collection.Kind.PLAYLIST;
                    }
                    List<TidalClient.Collection> found = useQobuz ? qobuz.collections(query, kind, offset)
                            : useNetease ? netease.collections(query, kind, offset) : api.collections(
                            requestedPage == Page.LIBRARY ? "" : query, kind, offset, requestedFilter == 4);
                    ui.runOnUiThread(() -> {
                        if (!current(request, requestedPage)) return;
                        ui.collections.addAll(found);
                        int rawEstimate = 0;
                        for (TidalClient.Collection item : found) rawEstimate += Math.max(1, item.editions.size());
                        finishLoad(rawEstimate >= 40);
                    });
                } else {
                    List<TidalClient.Track> found;
                    List<TidalClient.Collection> releases = new ArrayList<>();
                    boolean artist = requestedPage == Page.COLLECTION && selected.kind == TidalClient.Collection.Kind.ARTIST;
                    if (requestedPage == Page.COLLECTION) {
                        found = useQobuz ? qobuz.collectionTracks(selected, offset)
                                : useNetease ? netease.collectionTracks(selected, offset) : api.collectionTracks(selected, offset);
                        if (artist && offset == 0) {
                            try {
                                releases.addAll(useQobuz ? qobuz.artistAlbums(selected.id) : netease.artistAlbums(selected.id));
                            } catch (Exception ignored) {
                                // The playable top tracks remain available if releases cannot be loaded.
                            }
                        }
                    } else if (requestedPage == Page.LIBRARY) {
                        found = api.favorites(offset);
                    } else {
                        found = useQobuz ? qobuz.search(query, offset)
                                : useNetease ? netease.search(query, offset) : api.search(query, offset);
                    }
                    ui.runOnUiThread(() -> {
                        if (!current(request, requestedPage)) return;
                        ui.tracks.addAll(found);
                        ui.collections.addAll(releases);
                        if (requestedPage == Page.LIBRARY) {
                            for (TidalClient.Track track : found) {
                                ui.favoriteIds.add(track.id);
                            }
                        }
                        boolean paged = !artist && (!(useNetease || useQobuz) || requestedPage != Page.COLLECTION
                                || selected.kind == TidalClient.Collection.Kind.PLAYLIST);
                        finishLoad(paged && found.size() == PAGE_SIZE);
                    });
                }
            } catch (Exception e) {
                ui.runOnUiThread(() -> {
                    if (!current(request, requestedPage)) return;
                    ui.notice = "加载失败 · " + UiKit.readable(e);
                    finishLoad(false);
                });
            }
        });
    }

    boolean current(int request, Page requestedPage) {
        if (ui.isDestroyed() || ui.page != requestedPage || request != ui.generation) return false;
        SearchSource source = PageCache.source(ui.page, ui.searchSource, ui.collection);
        String key = pageKey(source, source == SearchSource.TIDAL ? ui.remoteScreens.tidalApi() : null,
                source == SearchSource.NETEASE && ui.playback != null ? ui.playback.netease() : null,
                source == SearchSource.QOBUZ && ui.playback != null ? ui.playback.qobuz() : null);
        if (key.equals(loadingKey)) return true;
        load(false);
        return false;
    }

    void finishLoad(boolean more) {
        ui.catalogueLoading = false;
        hasMore = more;
        if (loadingKey != null && ui.notice.isEmpty()) {
            pageCache.put(loadingKey, new PageCache.Entry(ui.tracks, ui.collections, artistDetails, more,
                    System.currentTimeMillis(), pageVersion()));
        }
        ui.render();
    }

    /** What identifies a loaded page: kind, source and login, item, search term and filter tab. */
    private String pageKey(SearchSource source, TidalClient tidal, NeteaseClient netease, QobuzClient qobuz) {
        String account = "";
        if (tidal != null) account = tidal.catalogueAccount(ui.remoteScreens.borrowedTidalDevice);
        if (netease != null) account = netease.catalogueAccount();
        if (qobuz != null) account = qobuz.catalogueAccount();
        return PageCache.key(ui.page, source, account, ui.page == Page.LIBRARY ? ui.libraryFilter : ui.filter,
                ui.term, ui.collection);
    }

    /** 我的收藏 depends on the favourites: adding or removing one makes the cached page stale. */
    private String pageVersion() {
        if (ui.page != Page.LIBRARY) return "";
        return ui.favoriteIds.size() + ":" + ui.favoriteIds.hashCode();
    }

    void artHeader(TidalClient.Collection item) {
        boolean artist = item.kind == TidalClient.Collection.Kind.ARTIST;
        LinearLayout header = ui.row();
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, ui.dp(4), 0, ui.dp(6));
        ImageView image = ui.art(140);
        if (artist) image.setBackground(ui.shape(RAISED, 70));
        ui.artwork.load(image, item.cover, 320, item.title);
        image.setContentDescription("放大封面");
        image.setOnClickListener(v -> ui.zoomCover(image,
                large -> ui.artwork.load(large, item.cover, 1280, item.title),
                item.title, null, item.cover));
        header.addView(image, new LinearLayout.LayoutParams(ui.dp(140), ui.dp(140)));
        LinearLayout info = ui.column();
        info.setPadding(ui.dp(16), 0, 0, 0);
        info.addView(ui.text(collectionKind(item), 12, ACCENT, true));
        TextView name = ui.lines(item.title, 20, INK, true, 4);
        name.setPadding(0, ui.dp(2), 0, ui.dp(4));
        ui.tapToExpand(name, 4);
        ui.longPressToCopy(name, artist ? "演奏家" : "专辑名", () -> item.title);
        info.addView(name);
        if (!item.displaySubtitle().isEmpty()) {
            TidalClient.Track albumArtistTrack = null;
            if (item.kind == TidalClient.Collection.Kind.ALBUM) {
                for (TidalClient.Track t : ui.tracks) {
                    if (t != null && t.artistId > 0) {
                        albumArtistTrack = t;
                        break;
                    }
                }
            }
            boolean clickableArtist = albumArtistTrack != null;
            TextView sub = ui.lines(clickableArtist ? (item.displaySubtitle() + " ›") : item.displaySubtitle(),
                    13, clickableArtist ? ACCENT : MUTED, clickableArtist, 2);
            if (clickableArtist) {
                final TidalClient.Track targetTrack = albumArtistTrack;
                sub.setPadding(0, ui.dp(2), ui.dp(8), ui.dp(4));
                sub.setContentDescription("查看歌手 " + targetTrack.artist + " 的作品");
                sub.setOnClickListener(v -> ui.remoteScreens.openTrackArtist(targetTrack));
            }
            ui.longPressToCopy(sub, "歌手", item::displaySubtitle);
            info.addView(sub);
        }
        Button download = null;
        if (MediaServerClient.canDownload(ui)) {
            if (item.kind == TidalClient.Collection.Kind.ALBUM) {
                Button album = ui.withIcon(ui.secondary("下载专辑", () -> ui.downloadScreens.downloadAlbum(item)), "download", ACCENT);
                ui.downloadScreens.mark(() -> {
                    int saved = ui.downloaded == null ? 0 : ui.downloaded.displayCount(item);
                    album.setText(saved > 0 ? ui.downloadScreens.markLocation() + " " + saved + " 首 · 继续下载" : "下载专辑");
                });
                download = album;
            } else if (item.kind == TidalClient.Collection.Kind.PLAYLIST && item.isNetease()) {
                download = ui.withIcon(ui.secondary("下载歌单", () -> ui.downloadScreens.downloadPlaylist(item)), "download", ACCENT);
            } else if (artist) {
                download = ui.withIcon(ui.secondary("多选下载专辑", () -> ui.downloadScreens.downloadArtistAlbums(item, artistAlbums(item))),
                        "download", ACCENT);
            }
        }
        if (download != null) {
            LinearLayout.LayoutParams chip = new LinearLayout.LayoutParams(-2, ui.dp(36));
            chip.topMargin = ui.dp(12);
            info.addView(download, chip);
        }
        if (item.kind == TidalClient.Collection.Kind.ALBUM && item.editions.size() > 1) {
            String curSpec = item.qualityLabel.isEmpty() ? "默认" : item.qualityLabel;
            Button specBtn = ui.secondary("规格：" + curSpec + " · 共 " + item.editions.size() + " 种", () -> {
                String[] choices = new String[item.editions.size()];
                int currentIdx = 0;
                for (int i = 0; i < item.editions.size(); i++) {
                    AlbumEditions.Edition ed = item.editions.get(i);
                    choices[i] = ed.displayLabel();
                    if (ed.id.equals(item.id)) currentIdx = i;
                }
                ActionSheet.choose(ui, "切换专辑规格", choices, currentIdx, idx -> {
                    if (idx < 0 || idx >= item.editions.size()) return;
                    TidalClient.Collection switched = item.selectEdition(item.editions.get(idx));
                    if (!switched.id.equals(item.id)) {
                        ui.collection = switched;
                        load(false);
                    }
                });
            });
            LinearLayout.LayoutParams specLp = new LinearLayout.LayoutParams(-2, ui.dp(34));
            specLp.topMargin = ui.dp(8);
            info.addView(specBtn, specLp);
        }
        header.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        ui.content.addView(header);
        if (item.kind == TidalClient.Collection.Kind.ALBUM) {
            String albumBy = item.albumArtist.isEmpty() ? item.subtitle : item.albumArtist;
            ui.aiScreens.albumInsight(albumBy, item.title, new ArrayList<>(ui.tracks));
        }
        if (item.kind != TidalClient.Collection.Kind.ARTIST || item.isNetease() || item.isQobuz()) {
            ui.section(item.kind == TidalClient.Collection.Kind.ARTIST ? "热门歌曲"
                    : item.kind == TidalClient.Collection.Kind.PLAYLIST ? "歌单曲目"
                    : item.kind == TidalClient.Collection.Kind.MIX ? "混音曲目" : "专辑曲目");
        }
    }

    /** The artist's albums shown on its page: 网易云 lists them with the songs, TIDAL in its details. */
    List<TidalClient.Collection> artistAlbums(TidalClient.Collection artist) {
        List<TidalClient.Collection> albums = new ArrayList<>();
        if (artist.isNetease() || artist.isQobuz()) {
            for (TidalClient.Collection item : ui.collections) {
                if (item.kind == TidalClient.Collection.Kind.ALBUM) albums.add(item);
            }
        } else if (artistDetails != null) {
            albums.addAll(artistDetails.albums);
            albums.addAll(artistDetails.singles);
        }
        return AlbumEditions.collapse(albums);
    }

    void artistSection(String title, List<TidalClient.Collection> items) {
        if (items.isEmpty()) return;
        ui.section(title);
        int preview = Math.min(6, items.size());
        for (int i = 0; i < preview; i++) collectionRow(items.get(i));
        if (items.size() > preview) {
            ui.content.addView(ui.action("查看全部 · " + title, "查看全部" + title, () -> {
                String[] names = new String[items.size()];
                for (int i = 0; i < names.length; i++) {
                    TidalClient.Collection item = items.get(i);
                    names[i] = item.subtitle.isEmpty() ? item.title : item.title + " · " + item.subtitle;
                }
                ActionSheet.list(ui, title, names, index -> openCollection(items.get(index)));
            }));
        }
    }

    /** A section heading with the album view switch beside it. */
    void albumHeading(String title) {
        LinearLayout heading = ui.row();
        heading.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = ui.text(title, 16, INK, true);
        name.setPadding(0, ui.dp(10), 0, ui.dp(6));
        heading.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
        heading.addView(ui.albumViews.switcher());
        ui.content.addView(heading);
    }

    /** An artist's albums or singles: three rows of the grid, six list rows, or a slideshow of all. */
    void albumSection(String title, List<TidalClient.Collection> items) {
        if (items.isEmpty()) return;
        albumHeading(title);
        int mode = ui.albumViews.mode();
        int preview = mode == AlbumViews.SLIDES ? items.size() : Math.min(mode == AlbumViews.GRID ? 9 : 6, items.size());
        List<AlbumViews.Item> shown = new ArrayList<>();
        for (int i = 0; i < preview; i++) shown.add(albumItem(items.get(i)));
        int first = ui.content.getChildCount();
        ui.albumViews.show("artist:" + ui.collection.id + ":" + title, shown);
        if (mode == AlbumViews.LIST) markRows(items.subList(0, preview), first);
        if (items.size() > preview) {
            ui.content.addView(ui.action("查看全部 · " + title, "查看全部" + title, () -> {
                String[] names = new String[items.size()];
                for (int i = 0; i < names.length; i++) {
                    TidalClient.Collection item = items.get(i);
                    names[i] = item.subtitle.isEmpty() ? item.title : item.title + " · " + item.subtitle;
                }
                new AlertDialog.Builder(ui).setTitle(title).setItems(names, (dialog, index) ->
                        openCollection(items.get(index))).setNegativeButton("关闭", null).show();
            }));
        }
    }

    AlbumViews.Item albumItem(TidalClient.Collection item) {
        String detail = item.displaySubtitle().isEmpty() ? collectionKind(item) : item.displaySubtitle();
        if (ui.downloaded != null && ui.albumViews.mode() != AlbumViews.LIST) {
            int saved = ui.downloaded.displayCount(item);
            if (saved > 0) detail = "本地 " + saved + " 首 · " + detail;
        }
        return new AlbumViews.Item(item.title, detail,
                image -> ui.artwork.load(image, item.cover, 320, item.title),
                image -> ui.artwork.load(image, item.cover, 1280, item.title),
                () -> openCollection(item));
    }

    private void markRows(List<TidalClient.Collection> items) {
        markRows(items, ui.content.getChildCount() - items.size());
    }

    /** In the list view, albums with downloaded songs say so under their name, as elsewhere. */
    private void markRows(List<TidalClient.Collection> items, int first) {
        for (int i = 0; i < items.size(); i++) {
            View row = ui.content.getChildAt(first + i);
            if (!(row instanceof LinearLayout) || ((LinearLayout) row).getChildCount() < 2) continue;
            View info = ((LinearLayout) row).getChildAt(1);
            if (!(info instanceof LinearLayout) || ((LinearLayout) info).getChildCount() < 2) continue;
            TextView subtitle = (TextView) ((LinearLayout) info).getChildAt(1);
            TidalClient.Collection item = items.get(i);
            String detail = item.displaySubtitle().isEmpty() ? collectionKind(item) : item.displaySubtitle();
            ui.downloadScreens.mark(() -> {
                int saved = item.kind == TidalClient.Collection.Kind.ALBUM && ui.downloaded != null ? ui.downloaded.displayCount(item) : 0;
                subtitle.setText(saved > 0 ? "本地 " + saved + " 首 · " + detail : detail);
                subtitle.setTextColor(saved > 0 ? ACCENT : MUTED);
            });
        }
    }

    static String collectionKind(TidalClient.Collection item) {
        switch (item.kind) {
            case ARTIST: return "艺人";
            case PLAYLIST: return "歌单";
            case MIX: return "混音";
            default: return "专辑";
        }
    }

    void collectionRow(TidalClient.Collection item) {
        String type = collectionKind(item);
        String detail = item.displaySubtitle().isEmpty() ? type : item.displaySubtitle();
        LinearLayout row = ui.entry(item.title, detail, item.cover, () -> openCollection(item));
        TextView subtitle = (TextView) ((LinearLayout) row.getChildAt(1)).getChildAt(1);
        ui.downloadScreens.mark(() -> {
            int saved = item.kind == TidalClient.Collection.Kind.ALBUM && ui.downloaded != null ? ui.downloaded.displayCount(item) : 0;
            subtitle.setText(saved > 0 ? "本地 " + saved + " 首 · " + detail : detail);
            subtitle.setTextColor(saved > 0 ? ACCENT : MUTED);
        });
        ui.content.addView(row);
    }

    void openCollection(TidalClient.Collection item) {
        if (item == null) return;
        if (ui.page == Page.COLLECTION && ui.collection != null
                && ui.collection.kind == item.kind && ui.collection.id.equals(item.id)) {
            return;
        }
        ui.pushCurrentForBack();
        ui.collection = item;
        if (ui.page == Page.COLLECTION) {
            load(false);
        } else {
            ui.navigation.visitDetail(ui.page, Page.COLLECTION);
            ui.page = Page.COLLECTION;
            ui.notice = "";
            load(false);
        }
    }

    void showCollections(List<TidalClient.Collection> items) {
        if (items.isEmpty()) return;
        RecyclerListKit.EntryAdapter adapter = new RecyclerListKit.EntryAdapter(ui, items.size(), (idx, out) -> {
            TidalClient.Collection item = items.get(idx);
            String type = collectionKind(item);
            String detail = item.displaySubtitle().isEmpty() ? type : item.displaySubtitle();
            int saved = item.kind == TidalClient.Collection.Kind.ALBUM && ui.downloaded != null
                    ? ui.downloaded.displayCount(item) : 0;
            out.title = item.title;
            out.detail = saved > 0 ? "本地 " + saved + " 首 · " + detail : detail;
            out.detailColor = saved > 0 ? ACCENT : MUTED;
            out.artLoader = img -> ui.artwork.load(img, item.cover, 160, item.title);
            out.onClick = () -> openCollection(item);
        });
        RecyclerListKit.StageAdapter stage = ui.mountRecycler(adapter);
        if (stage != null) {
            ui.downloadScreens.mark(stage::notifyDataSetChanged);
        }
    }

    void showTracks(List<TidalClient.Track> source, boolean favoriteList) {
        showTracks(source, favoriteList, Integer.MAX_VALUE, true);
    }

    void showTracks(List<TidalClient.Track> source, boolean favoriteList, int maximumVisible) {
        showTracks(source, favoriteList, maximumVisible, maximumVisible == Integer.MAX_VALUE);
    }

    void showTracks(List<TidalClient.Track> source, boolean favoriteList, int maximumVisible, boolean useRecycler) {
        List<TidalClient.Track> downloadable = new ArrayList<>();
        boolean cloudBatch = source.size() > 1 && !PureLocal.on(ui) && MediaServerClient.state().feedback.extended
                && ui.playback != null && ui.activeLibrary() == ui.playback.mediaServerLibrary && !ui.remoteScreens.remoteMode();
        for (TidalClient.Track track : source) {
            if (DownloadScreens.downloadable(track)) downloadable.add(track);
            if (cloudBatch && (!track.isWebdav() || track.id >= 0)) cloudBatch = false;
        }
        Button all = ui.withIcon(ui.primary("全部播放", () -> playList(source, 0, false)), "play", BG);
        Button random = ui.withIcon(ui.secondary("随机", () -> playList(source, 0, true)), "shuffle", ACCENT);
        View controls = cloudBatch ? ui.toolbar(all, random, PersonalFeedback.batchButton(ui, source))
                : downloadable.size() > 1 && MediaServerClient.canDownload(ui)
                ? ui.toolbar(all, random, ui.withIcon(ui.secondary("多选下载", () -> ui.downloadScreens.selectDownloads(downloadable)), "download", ACCENT))
                : ui.toolbar(all, random);
        ui.content.addView(controls);
        if (ui.page == Page.SEARCH && ui.searchSource == SearchSource.LOCAL && !ui.remoteScreens.browsingPeerLibrary()) {
            ui.searchPlaybackActions = controls;
            ui.updateSearchControls();
        }
        int limit = Math.min(source.size(), maximumVisible);
        if (ui.revealTrackId != Long.MIN_VALUE) {
            for (int i = limit; i < source.size(); i++) {
                if (source.get(i).id == ui.revealTrackId) {
                    limit = i + 1;
                    break;
                }
            }
        }
        if (useRecycler && limit > 0) {
            List<TidalClient.Track> visible = limit == source.size() ? source : source.subList(0, limit);
            RecyclerListKit.StageAdapter stage = ui.mountRecycler(new RecyclerListKit.TrackAdapter(ui, visible, favoriteList,
                    index -> playTrackInList(source, index)));
            if (stage != null) ui.markUpdates.add(stage::refreshTrackMarks);
            if (ui.revealTrackId != Long.MIN_VALUE) {
                for (int i = 0; i < limit; i++) {
                    if (source.get(i).id == ui.revealTrackId) {
                        ui.revealTrackId = Long.MIN_VALUE;
                        ui.scrollRecyclerToBodyIndex(i, 8);
                        break;
                    }
                }
            }
            return;
        }
        boolean local = !source.isEmpty()
                && (source.get(0).isLocal() || source.get(0).isWebdav() || source.get(0).isSmb());
        RangeDrawer draw = (from, to) -> {
            for (int i = from; i < to; i++) {
                int index = i;
                ui.content.addView(trackEntry(source.get(index), favoriteList, () -> playTrackInList(source, index)));
            }
        };
        if (local) {
            showGrowing(limit, draw);
            if (ui.revealTrackId != Long.MIN_VALUE) {
                for (int i = MainActivity.LOCAL_PAGE_SIZE; i < limit; i++) {
                    if (source.get(i).id == ui.revealTrackId) {
                        fillTo(i);
                        break;
                    }
                }
            }
        } else draw.draw(0, limit);
    }

    /** Draw the first page now, and the rest when the list scrolls near the bottom. */
    void showGrowing(int total, RangeDrawer drawer) {
        growTotal = total;
        ui.growDrawer = drawer;
        ui.grown = new int[] {Math.min(total, MainActivity.LOCAL_PAGE_SIZE)};
        if (ui.grown[0] > 0) drawer.draw(0, ui.grown[0]);
        armGrow();
    }

    void armGrow() {
        if (ui.grown == null || ui.grown[0] >= growTotal) {
            ui.loadMore = null;
            return;
        }
        ui.loadMore = () -> fillTo(ui.grown[0] + MainActivity.LOCAL_PAGE_SIZE - 1);
    }

    void fillTo(int index) {
        if (ui.loadingMore || ui.grown == null || ui.growDrawer == null) return;
        ui.loadingMore = true;
        int guard = 0;
        while (ui.grown[0] <= index && ui.grown[0] < growTotal && guard++ < 80) {
            int from = ui.grown[0];
            int to = Math.min(growTotal, Math.max(from + MainActivity.LOCAL_PAGE_SIZE, index + 1));
            ui.growDrawer.draw(from, to);
            ui.grown[0] = to;
        }
        ui.loadingMore = false;
        armGrow();
    }

    void playList(List<TidalClient.Track> list, int index, boolean random) {
        startList(list, index, random, false);
    }

    void playTrackInList(List<TidalClient.Track> list, int index) {
        startList(list, index, false, true);
    }

    private void startList(List<TidalClient.Track> list, int index, boolean random, boolean exactTrack) {
        if (ui.remoteScreens.remoteMode() && !list.isEmpty()) {
            ui.remoteScreens.remoteTracks(list, index, random, "play");
            return;
        }
        if (ui.playback == null || list.isEmpty()) return;
        ui.playback.playSelection(list, index, random, exactTrack, ui.page == Page.SEARCH);
        ui.nowPlaying.updatePlayer();
    }

    LinearLayout trackEntry(TidalClient.Track track, boolean favoriteList, Runnable playTrack) {
        LinearLayout row = ui.row();
        row.setTag(track.id);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ui.dp(56));
        row.setPadding(ui.dp(8), ui.dp(7), ui.dp(6), ui.dp(7));
        row.setBackground(ListeningRoomColors.isLight()
                ? ui.shapeWithStroke(SURFACE, ListeningRoomColors.BORDER, 1, 10)
                : ui.shape(SURFACE, 8));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = ui.dp(3);
        row.setLayoutParams(params);

        ImageView image = ui.art(36);
        image.setBackground(ui.shape(RAISED, 6));
        ui.artwork.load(image, track, 160);
        row.addView(image);

        LinearLayout info = ui.column();
        info.setPadding(ui.dp(10), 0, ui.dp(6), 0);

        TextView titleView = ui.lines(UiKit.displayTitle(track), 13, INK, true, 2);
        info.addView(titleView);

        LinearLayout metaRow = ui.row();
        metaRow.setGravity(Gravity.CENTER_VERTICAL);

        AudioBadge spec = ui.audioSpecBadge(track);
        if (spec != null) {
            TextView bView = ui.text(spec.text, 8, spec.textColor, true);
            bView.setPadding(ui.dp(3), ui.dp(1), ui.dp(3), ui.dp(1));
            bView.setBackground(ui.shapeWithStroke(spec.bgColor, spec.borderColor, 1, 3));
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-2, -2);
            bLp.rightMargin = ui.dp(4);
            metaRow.addView(bView, bLp);
        }

        String sourceName = track.isLocal() ? "本地"
                : track.isNetease() ? "网易云"
                : track.isQobuz() ? "Qobuz"
                : track.isWebdav() ? (track.webdavUrl.contains("/api/stream/") ? "云媒体" : "WebDAV")
                : track.isSmb() ? "SMB" : "TIDAL";
        boolean offline = track.isWebdav() && track.webdavUrl.contains("/api/stream/")
                && CloudOfflineCache.isCachedRecently(ui, track);
        if (offline) sourceName = "✓ 已下载";
        else if ("云媒体".equals(sourceName)) {
            CloudQueue.Job job = CloudOfflineCache.state().QUEUE.offline(track.id);
            if (job != null && job.state == CloudQueue.PENDING) sourceName = CloudOfflineCache.state().QUEUE.paused
                    ? "已暂停" : job == CloudOfflineCache.state().QUEUE.active ? "下载中" : "排队中";
            else if (CloudOfflineCache.index(ui).temporary.containsKey(Math.abs(track.id))) sourceName = "临时预取";
            else if (job != null && job.state == CloudQueue.FAILED) sourceName = "下载失败";
            else sourceName = "仅云端";
        }
        TextView sView = ui.text(sourceName, 8, offline ? ACCENT : MUTED, offline);
        sView.setPadding(ui.dp(3), ui.dp(1), ui.dp(3), ui.dp(1));
        sView.setBackground(ui.shape(ListeningRoomColors.CHIP_BG, 3));
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(-2, -2);
        sLp.rightMargin = ui.dp(5);
        metaRow.addView(sView, sLp);
        final String original = sourceName;
        if (!offline && !track.isLocal()) ui.downloadScreens.mark(() -> {
            String hint = ui.downloaded == null ? null : ui.downloaded.displayMark(track);
            sView.setText(hint == null ? original : "✓ " + hint);
            sView.setTextColor(hint == null ? MUTED : ACCENT);
        });

        String genreText = LocalLibrary.trackGenre(track);
        if (!genreText.isEmpty()) {
            TextView gView = ui.text(genreText, 8, GOLD, true);
            gView.setPadding(ui.dp(4), ui.dp(1), ui.dp(4), ui.dp(1));
            gView.setBackground(ui.shape(ListeningRoomColors.SELECTED_SURFACE, 3));
            LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(-2, -2);
            gLp.rightMargin = ui.dp(4);
            metaRow.addView(gView, gLp);
        }
        String countryText = (track.isLocal() || track.isWebdav()) ? LocalLibrary.trackCountry(track) : "";
        if (!countryText.isEmpty() && !"欧美/国际".equals(countryText)) {
            TextView cView = ui.text(countryText, 8, MUTED, false);
            cView.setPadding(ui.dp(3), ui.dp(1), ui.dp(3), ui.dp(1));
            cView.setBackground(ui.shape(ListeningRoomColors.CHIP_BG, 3));
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(-2, -2);
            cLp.rightMargin = ui.dp(4);
            metaRow.addView(cView, cLp);
        }

        String byline = track.artist;
        if (!track.album.isEmpty()) byline += (byline.isEmpty() ? "" : " · ") + track.album;
        if (byline.isEmpty()) byline = sourceName;
        final String inspectSub = byline;
        TextView artistView = ui.lines(byline, 11, MUTED, false, 2);
        metaRow.addView(artistView, new LinearLayout.LayoutParams(0, -2, 1));

        info.addView(metaRow);
        ui.versions.addBadge(info, track);
        row.setOnClickListener(v -> playTrack.run());
        ui.longPressToInspect(row, "曲目信息", () -> UiKit.displayTitle(track), () -> inspectSub);
        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));

        long dur = DownloadTasks.length(track);
        if (dur > 0) {
            TextView durView = ui.text(UiKit.formatTime(dur * 1000), 10, MUTED, false);
            durView.setPadding(0, 0, ui.dp(4), 0);
            row.addView(durView);
        }

        row.addView(ui.iconButton("more", "更多 " + track.title, () -> trackMenu(track, favoriteList)),
                new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        return row;
    }

    LinearLayout albumTrackEntry(TidalClient.Track track, int trackNum, Runnable playTrack) {
        LinearLayout row = ui.row();
        row.setTag(track.id);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ui.dp(54));
        row.setPadding(ui.dp(8), ui.dp(7), ui.dp(6), ui.dp(7));
        row.setBackground(ListeningRoomColors.isLight()
                ? ui.shapeWithStroke(SURFACE, ListeningRoomColors.BORDER, 1, 10)
                : ui.shape(SURFACE, 8));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = ui.dp(2);
        row.setLayoutParams(params);

        boolean isCurrent = ui.playback != null && ui.playback.current() != null && ui.playback.current().id == track.id;

        TextView numView = ui.text(isCurrent ? "▶" : String.format(Locale.ROOT, "%02d", trackNum), 11, isCurrent ? GOLD : MUTED, isCurrent);
        numView.setGravity(Gravity.CENTER);
        row.addView(numView, new LinearLayout.LayoutParams(ui.dp(28), -2));

        LinearLayout info = ui.column();
        info.setPadding(ui.dp(6), 0, ui.dp(6), 0);

        TextView titleView = ui.lines(UiKit.displayTitle(track), 13, isCurrent ? GOLD : INK, isCurrent, 3);
        info.addView(titleView);

        if (!track.artist.isEmpty()) {
            TextView artistView = ui.lines(track.artist, 10, MUTED, false, 2);
            artistView.setPadding(0, ui.dp(2), 0, 0);
            info.addView(artistView);
        }
        row.setOnClickListener(v -> playTrack.run());
        ui.longPressToInspect(row, "曲目信息", () -> UiKit.displayTitle(track),
                () -> track.album.isEmpty() ? track.artist : (track.artist.isEmpty() ? track.album : track.artist + "\n" + track.album));
        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        if (track.isWebdav() && track.webdavUrl.contains("/api/stream/") && CloudOfflineCache.isCachedRecently(ui, track)) {
            row.addView(ui.text("✓ 已下载  ", 10, ACCENT, true));
        } else if (!track.isLocal()) {
            TextView mark = ui.text("", 10, ACCENT, true);
            row.addView(mark);
            ui.downloadScreens.mark(() -> {
                String hint = ui.downloaded == null ? null : ui.downloaded.displayMark(track);
                mark.setVisibility(hint == null ? View.GONE : View.VISIBLE);
                mark.setText(hint == null ? "" : hint + "  ");
            });
        }

        AudioBadge spec = ui.audioSpecBadge(track);
        if (spec != null) {
            TextView bView = ui.text(spec.text, 8, spec.textColor, true);
            bView.setPadding(ui.dp(3), ui.dp(1), ui.dp(3), ui.dp(1));
            bView.setBackground(ui.shapeWithStroke(spec.bgColor, spec.borderColor, 1, 3));
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-2, -2);
            bLp.rightMargin = ui.dp(6);
            row.addView(bView, bLp);
        }

        long dur = DownloadTasks.length(track);
        if (dur > 0) {
            TextView durView = ui.text(UiKit.formatTime(dur * 1000), 10, MUTED, false);
            durView.setPadding(0, 0, ui.dp(4), 0);
            row.addView(durView);
        }

        row.addView(ui.iconButton("more", "更多 " + track.title, () -> trackMenu(track, false)),
                new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        return row;
    }

    void trackMenu(TidalClient.Track track, boolean favoriteList) {
        if (track.isLocal() || (track.isWebdav() && MediaServerClient.isMediaServerStreamUrl(ui, track.webdavUrl))) {
            ui.trackExtras.localTrackMenu(track);
            return;
        }
        if (track.isWebdav()) {
            ui.webdavScreens.webdavTrackMenu(track, null);
            return;
        }
        if (track.isSmb()) {
            ui.smbScreens.smbTrackMenu(track, null);
            return;
        }
        boolean liked = favoriteList || ui.favoriteIds.contains(track.id);
        List<String> choices = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        if (ui.remoteScreens.remoteMode() && ui.remoteScreens.canPlayRemotely(track)) {
            String name = ui.devices.targetName();
            choices.add("在 " + name + " 播放");
            actions.add(() -> ui.remoteScreens.remoteTracks(java.util.Collections.singletonList(track), 0, false, "play"));
            choices.add("下一首播放 · " + name);
            actions.add(() -> { if (ui.remoteScreens.remoteAdd(track, true)) ui.toast("已发送到 " + name + " 的下一首"); });
            choices.add("追加到队列 · " + name);
            actions.add(() -> { if (ui.remoteScreens.remoteAdd(track, false)) ui.toast("已发送到 " + name + " 的队列"); });
        } else {
            choices.add("下一首播放");
            actions.add(() -> { ui.playback.enqueue(track, true); ui.toast("已加入下一首"); });
            choices.add("追加到队列");
            actions.add(() -> { ui.playback.enqueue(track, false); ui.toast("已加入队列"); });
        }
        if (track.needsTidal()) {
            choices.add(liked ? "取消收藏" : "收藏歌曲");
            actions.add(() -> ui.changeFavorite(track, !liked));
        }
        choices.add(PureLocal.on(ui) ? "查看评论（纯本地模式下不可用）" : "查看评论");
        actions.add(() -> ui.downloadScreens.showNeteaseComments(track));
        choices.add("分享歌曲");
        actions.add(() -> ui.share(track));
        boolean allowDl = MediaServerClient.canDownload(ui);
        if (track.isQobuz()) {
            if (allowDl) {
                choices.add(ui.downloadScreens.downloadLabel(track));
                actions.add(() -> ui.downloadScreens.downloadTracks(java.util.Collections.singletonList(track)));
            }
            String album = track.payload.optString("qobuz_album");
            if (!album.isEmpty()) {
                choices.add("查看专辑");
                actions.add(() -> {
                    try {
                        openCollection(new TidalClient.Collection(new JSONObject().put("id", QobuzClient.PREFIX + album)
                                .put("title", track.album).put("cover", track.cover)
                                .put("artist", new JSONObject().put("name", track.payload.optString("album_artist", track.artist))),
                                TidalClient.Collection.Kind.ALBUM));
                    } catch (org.json.JSONException ignored) {}
                });
            }
        } else if (track.isNetease()) {
            if (allowDl) {
                choices.add(ui.downloadScreens.downloadLabel(track));
                actions.add(() -> ui.downloadScreens.downloadNetease(track));
            }
        } else {
            if (allowDl) {
                choices.add(ui.downloadScreens.downloadLabel(track));
                actions.add(() -> ui.downloadScreens.downloadTidal(track));
            }
            if (track.artistId > 0 && !track.artist.isEmpty()) {
                choices.add("查看艺人");
                actions.add(() -> {
                    try {
                        openCollection(new TidalClient.Collection(new JSONObject().put("id", track.artistId)
                                .put("name", track.artist).put("picture", track.artistPicture),
                                TidalClient.Collection.Kind.ARTIST));
                    } catch (org.json.JSONException ignored) {}
                });
            }
            choices.add("歌曲电台");
            actions.add(() -> ui.trackExtras.playRadio(track));
        }
        if (track.albumId > 0) {
            choices.add("查看专辑");
            actions.add(() -> {
                try {
                    openCollection(new TidalClient.Collection(new org.json.JSONObject()
                            .put("id", track.albumId).put("title", track.album).put("cover", track.cover),
                            TidalClient.Collection.Kind.ALBUM));
                } catch (org.json.JSONException ignored) {}
            });
        }
        ActionSheet.show(ui, track.title, choices.toArray(new String[0]), choice -> {
                    if (ui.playback != null) actions.get(choice).run();
                });
    }
}
