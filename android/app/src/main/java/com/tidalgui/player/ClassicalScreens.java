package com.tidalgui.player;

import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.media3.common.util.UnstableApi;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.BG;
import static com.tidalgui.player.ListeningRoomColors.GOLD;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.RAISED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/**
 * Dedicated Classical Music Zone (「古典」专区):
 * <ul>
 *   <li>4D Classical Browsing: 作曲家 (Composers) · 作品 (Works) · 指挥/乐团 (Performers) · 古典专辑 (Albums);</li>
 *   <li>Multi-Version Comparison (Roon Performances style) with side-by-side conductor/ensemble/year/label cards;</li>
 *   <li>Work-level playback & work-level shuffle (never breaks multi-movement symphonies/concertos);</li>
 *   <li>AI Chinese Work & Recording Edition Guide;</li>
 *   <li>Multi-disc & Work-grouped Album Detail renderer for Box Sets and classical releases.</li>
 * </ul>
 */
@UnstableApi
final class ClassicalScreens {
    static final int CLASSICAL_TAB = 8;
    private static final String[] SUB_TABS = {"作曲家", "作品", "指挥/乐团", "古典专辑"};

    final MainActivity ui;
    int subTab = 0;
    String composerKey;
    String performerKey;
    String workKey;

    private LocalLibrary cachedLibrary;
    private long cachedRevision = -1;
    private ClassicalMeta.Catalogue cachedCatalogue;
    private volatile boolean buildingCatalogue;
    private final Set<String> aiInFlight = new HashSet<>();
    String filterQuery = "";

    ClassicalScreens(MainActivity ui) {
        this.ui = ui;
    }

    /** Opens the standalone Classical Source (Page.CLASSICAL), completely separate from Local Popular Library. */
    void openClassicalSource() {
        resetDetail();
        filterQuery = "";
        if (ui.page == Page.CLASSICAL) ui.render();
        else ui.open(Page.CLASSICAL);
    }

    /** Main renderer for Page.CLASSICAL. */
    void page() {
        LocalLibrary library = ui.activeLibrary();
        if (library == null || !library.isReady()) {
            ui.empty("正在读取古典音乐馆…", "");
            return;
        }
        ClassicalMeta.Catalogue cat = catalogueIfCached(library);
        if (cat == null) {
            ui.localScreens.pinLibraryTabs(SUB_TABS, subTab, chosen -> {
                subTab = chosen;
                ui.render();
            });
            ui.panel("正在整理古典音乐馆…", "正在按作曲家、作品、乐章与多录音版本建立索引…");
            triggerBuildCatalogueAsync(library);
            return;
        }
        if (insideDetail()) {
            renderDetail(library);
            return;
        }

        ui.localScreens.pinLibraryTabs(SUB_TABS, subTab, chosen -> {
            subTab = chosen;
            ui.render();
        });

        boolean cloudMode = !PureLocal.on(ui) && MediaServerClient.isActive(ui);
        if (!cloudMode && ui.localBusy) ui.content.addView(ui.text(ui.localScanProgress.isEmpty() ? "正在扫描音乐…" : ui.localScanProgress, 12, ACCENT, false));
        if (cat.classicalTracks.isEmpty()) {
            if (cloudMode) {
                LinearLayout empty = ui.panel(MediaServerClient.isSyncing() ? "正在同步云端古典音乐馆…" : "云端古典音乐馆暂无曲目",
                        "连接 " + MediaServerClient.origin(ui) + " 无损古典曲库，按作曲家、作品、指挥与多录音版本畅听。");
                empty.addView(ui.toolbar(
                        ui.withIcon(ui.primary(MediaServerClient.isLoggedIn(ui) ? "立即同步" : "登录账号", () -> {
                            if (MediaServerClient.isLoggedIn(ui)) MediaServerClient.syncWithUi(ui, true);
                            else MediaServerClient.showSettingsDialog(ui);
                        }), MediaServerClient.isLoggedIn(ui) ? "refresh" : "user", BG),
                        ui.secondary("服务与账号", () -> MediaServerClient.showSettingsDialog(ui))));
            } else {
                LinearLayout empty = ui.panel("古典音乐馆暂无曲目",
                        "导入本机古典目录，或点击右上角「📱 本机」全局一键切到云端古典音乐馆。");
                empty.addView(ui.toolbar(
                        ui.withIcon(ui.primary("导入古典目录", () -> ui.importExport.pickFolder(true)), "folder", BG),
                        ui.secondary("一键切到云端", () -> MediaServerClient.switchMode(ui, true))));
            }
            return;
        }

        // Built-in Classical search filter (searches composers, works, Op./BWV, conductors, ensembles)
        LinearLayout searchBox = ui.searchField("搜作曲家（贝多芬/Bach）、作品或指挥…", filterQuery,
                text -> {},
                () -> {
                    android.widget.EditText field = (android.widget.EditText) ui.content.findViewWithTag("classical_search_field");
                    if (field != null) filterQuery = field.getText().toString().trim();
                    ui.render();
                },
                () -> {
                    filterQuery = "";
                    ui.render();
                });
        ((android.widget.EditText) searchBox.getTag()).setTag("classical_search_field");
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(-1, -2);
        sLp.bottomMargin = ui.dp(8);
        ui.content.addView(searchBox, sLp);

        String srcUnit = cloudMode
                ? (Math.max(1, MediaServerClient.classicalSourcesCount(ui)) + " 个网络源")
                : (library.classicalFolders().size() + " 个目录");
        TextView info = ui.text(cat.works.size() + " 部作品 · " + cat.composers.size() + " 位作曲家 · "
                + cat.classicalTracks.size() + " 首乐章 · " + srcUnit, 12, GOLD, false);
        info.setPadding(ui.dp(4), 0, ui.dp(4), ui.dp(6));
        ui.content.addView(info);

        Button playWorks = ui.withIcon(ui.primary("顺序连播", () -> playAllWorks(cat.classicalTracks, false)), "play", BG);
        Button shuffleWorks = ui.withIcon(ui.secondary("按作品随机", () -> playAllWorks(cat.classicalTracks, true)), "shuffle", ACCENT);
        if (cloudMode) {
            ui.content.addView(ui.toolbar(playWorks, shuffleWorks));
        } else {
            Button folderBtn = ui.withIcon(ui.secondary("古典目录", () -> ui.importExport.chooseFolders(true)), "folder", GOLD);
            ui.content.addView(ui.toolbar(playWorks, shuffleWorks, folderBtn));
        }

        String needle = filterQuery == null ? "" : filterQuery.trim().toLowerCase(Locale.ROOT);
        if (!needle.isEmpty()) {
            renderFilteredClassical(cat, needle);
            return;
        }

        switch (subTab) {
            case 0:
                renderComposers(cat);
                break;
            case 1:
                renderWorksList(cat.works, true);
                break;
            case 2:
                renderPerformers(cat);
                break;
            default:
                renderClassicalAlbums(cat);
                break;
        }
    }

    private void renderFilteredClassical(ClassicalMeta.Catalogue cat, String needle) {
        List<ClassicalMeta.WorkEntry> works = new ArrayList<>();
        for (ClassicalMeta.WorkEntry w : cat.works) {
            String hay = (w.title + " " + w.composer + " "
                    + (w.performances.isEmpty() ? "" : w.performances.get(0).performerLine)).toLowerCase(Locale.ROOT);
            if (hay.contains(needle)) works.add(w);
        }
        List<ClassicalMeta.ComposerEntry> composers = new ArrayList<>();
        for (ClassicalMeta.ComposerEntry c : cat.composers) {
            if (c.name.toLowerCase(Locale.ROOT).contains(needle) || c.key.contains(needle)) composers.add(c);
        }
        if (composers.isEmpty() && works.isEmpty()) {
            ui.empty("未找到匹配的古典曲目", "换个作曲家名、作品编号或指挥名试试。");
            return;
        }
        if (!composers.isEmpty()) {
            ui.section("作曲家（" + composers.size() + "）");
            for (ClassicalMeta.ComposerEntry comp : composers) {
                ui.content.addView(navCard(comp.sample(), comp.name,
                        comp.works.size() + " 部作品 · " + comp.trackCount + " 首曲目", null, () -> {
                            composerKey = comp.key;
                            ui.render();
                        }));
            }
        }
        if (!works.isEmpty()) {
            ui.section("作品（" + works.size() + "）");
            renderWorksList(works, true);
        }
    }

    boolean insideDetail() {
        return workKey != null || composerKey != null || performerKey != null;
    }

    /** Steps one level up inside the Classical zone; returns true if handled. */
    boolean stepBack() {
        if (workKey != null) {
            workKey = null;
            ui.render();
            return true;
        }
        if (composerKey != null) {
            composerKey = null;
            ui.render();
            return true;
        }
        if (performerKey != null) {
            performerKey = null;
            ui.render();
            return true;
        }
        return false;
    }

    void resetDetail() {
        workKey = null;
        composerKey = null;
        performerKey = null;
    }

    String detailTitle(LocalLibrary library) {
        if (library == null) return "古典";
        ClassicalMeta.Catalogue cat = catalogueIfCached(library);
        if (cat == null) {
            triggerBuildCatalogueAsync(library);
            return "古典音乐馆";
        }
        if (workKey != null) {
            ClassicalMeta.WorkEntry work = cat.workByKey.get(workKey);
            return work != null ? work.title : "作品详情";
        }
        if (composerKey != null) {
            ClassicalMeta.ComposerEntry comp = cat.composerByKey.get(composerKey);
            return comp != null ? comp.name : "作曲家";
        }
        if (performerKey != null) {
            ClassicalMeta.PerformerEntry perf = cat.performerByKey.get(performerKey);
            return perf != null ? perf.name : "指挥与乐团";
        }
        return "音乐库";
    }

    String stateKey() {
        return subTab + ":" + (composerKey == null ? "" : composerKey)
                + ":" + (performerKey == null ? "" : performerKey)
                + ":" + (workKey == null ? "" : workKey);
    }

    synchronized ClassicalMeta.Catalogue catalogueIfCached(LocalLibrary library) {
        if (library == null || !library.isReady()) return null;
        long rev = library.revision();
        if (cachedCatalogue != null && cachedLibrary == library && cachedRevision == rev) return cachedCatalogue;
        return null;
    }

    void triggerBuildCatalogueAsync(LocalLibrary library) {
        if (library == null || buildingCatalogue) return;
        buildingCatalogue = true;
        ui.worker.submit(() -> {
            try {
                catalogue(library);
            } finally {
                buildingCatalogue = false;
                ui.handler.post(() -> {
                    if (!ui.isDestroyed()) ui.render();
                });
            }
        });
    }

    synchronized ClassicalMeta.Catalogue catalogue(LocalLibrary library) {
        long rev = library.revision();
        if (cachedCatalogue != null && cachedLibrary == library && cachedRevision == rev) return cachedCatalogue;
        cachedCatalogue = ClassicalMeta.buildCatalogueFromClassicalTracks(library.classicalTracks());
        cachedLibrary = library;
        cachedRevision = rev;
        return cachedCatalogue;
    }

    /** Renders the top-level Classical Zone inside LocalLibraryScreens. */
    void renderTab(LocalLibrary library) {
        ClassicalMeta.Catalogue cat = catalogue(library);
        if (cat.classicalTracks.isEmpty()) {
            LinearLayout empty = ui.panel("暂未识别到古典音乐",
                    "扫描包含古典专辑的目录后，系统会自动按「作曲家 → 作品 → 乐章 → 不同演绎版本」为你规整曲库，无需手动改标签。");
            empty.addView(ui.toolbar(
                    ui.withIcon(ui.primary("导入古典目录", () -> ui.importExport.pickFolder(true)), "folder", BG),
                    ui.withIcon(ui.secondary("去 Qobuz 搜古典", () -> ui.openSearch(SearchSource.QOBUZ)), "search", ACCENT)));
            return;
        }

        // Summary & Work-level transport bar
        TextView stats = ui.text(cat.works.size() + " 部作品 · " + cat.composers.size() + " 位作曲家 · "
                + cat.classicalTracks.size() + " 个乐章/曲目", 12, MUTED, false);
        stats.setPadding(ui.dp(4), 0, ui.dp(4), ui.dp(6));
        ui.content.addView(stats);

        Button playWorks = ui.withIcon(ui.primary("顺序连播", () -> playAllWorks(cat.classicalTracks, false)), "play", BG);
        Button shuffleWorks = ui.withIcon(ui.secondary("按作品随机", () -> playAllWorks(cat.classicalTracks, true)), "shuffle", ACCENT);
        ui.content.addView(ui.toolbar(playWorks, shuffleWorks));

        HorizontalScrollView pills = ui.pills(SUB_TABS, subTab, chosen -> {
            subTab = chosen;
            ui.render();
        });
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(-1, -2);
        pillLp.topMargin = ui.dp(4);
        pillLp.bottomMargin = ui.dp(8);
        ui.content.addView(pills, pillLp);

        switch (subTab) {
            case 0:
                renderComposers(cat);
                break;
            case 1:
                renderWorksList(cat.works, true);
                break;
            case 2:
                renderPerformers(cat);
                break;
            default:
                renderClassicalAlbums(cat);
                break;
        }
    }

    /** Renders drill-down pages (Composer's Works, Performer's Works, or Work Multi-Version Comparison). */
    void renderDetail(LocalLibrary library) {
        ClassicalMeta.Catalogue cat = catalogueIfCached(library);
        if (cat == null) {
            ui.empty("正在整理古典作品…", "");
            triggerBuildCatalogueAsync(library);
            return;
        }
        if (workKey != null) {
            ClassicalMeta.WorkEntry work = cat.workByKey.get(workKey);
            if (work == null) {
                workKey = null;
                ui.render();
                return;
            }
            renderWorkDetail(work);
            return;
        }
        if (composerKey != null) {
            ClassicalMeta.ComposerEntry comp = cat.composerByKey.get(composerKey);
            if (comp == null) {
                composerKey = null;
                ui.render();
                return;
            }
            renderComposerDetail(comp);
            return;
        }
        if (performerKey != null) {
            ClassicalMeta.PerformerEntry perf = cat.performerByKey.get(performerKey);
            if (perf == null) {
                performerKey = null;
                ui.render();
                return;
            }
            renderPerformerDetail(perf);
        }
    }

    private void playAllWorks(List<TidalClient.Track> tracks, boolean byWorkShuffle) {
        if (tracks == null || tracks.isEmpty()) return;
        if (byWorkShuffle) {
            List<TidalClient.Track> ordered = ClassicalMeta.shuffleByWork(tracks);
            ui.catalogueScreens.playList(ordered, 0, false);
            ui.toast("已开启「按整部作品」随机连播，保持乐章顺序完整");
        } else {
            ui.catalogueScreens.playList(tracks, 0, false);
        }
    }

    // ───────────── Sub-Tab 0: Composers ─────────────

    private void renderComposers(ClassicalMeta.Catalogue cat) {
        ui.catalogueScreens.showGrowing(cat.composers.size(), (from, to) -> {
            for (int i = from; i < to; i++) {
                ClassicalMeta.ComposerEntry comp = cat.composers.get(i);
                String detail = comp.works.size() + " 部作品 · " + comp.trackCount + " 首曲目/乐章";
                LinearLayout row = navCard(comp.sample(), comp.name, detail, null, () -> {
                    composerKey = comp.key;
                    ui.render();
                });
                ui.content.addView(row);
            }
        });
    }

    private void renderComposerDetail(ClassicalMeta.ComposerEntry comp) {
        LinearLayout header = ui.row();
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        header.setBackground(ui.shape(SURFACE, 12));

        ImageView avatar = ui.art(68);
        avatar.setBackground(ui.shape(RAISED, 34));
        avatar.setClipToOutline(true);
        if (comp.sample() != null) ui.artwork.load(avatar, comp.sample(), 240);
        header.addView(avatar);

        LinearLayout info = ui.column();
        info.setPadding(ui.dp(12), 0, 0, 0);
        info.addView(ui.text("作曲家", 11, GOLD, true));
        TextView name = ui.text(comp.name, 17, INK, true);
        name.setPadding(0, ui.dp(2), 0, ui.dp(2));
        info.addView(name);
        info.addView(ui.text(comp.works.size() + " 部作品 · 共 " + comp.trackCount + " 个乐章/单曲", 12, MUTED, false));
        header.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        ui.content.addView(header);

        List<TidalClient.Track> allTracks = new ArrayList<>();
        for (ClassicalMeta.WorkEntry w : comp.works) {
            for (ClassicalMeta.PerformanceEntry p : w.performances) allTracks.addAll(p.tracks);
        }
        Button playAll = ui.withIcon(ui.primary("顺序播放作品", () -> playAllWorks(allTracks, false)), "play", BG);
        Button shuffleWorks = ui.withIcon(ui.secondary("按作品随机", () -> playAllWorks(allTracks, true)), "shuffle", ACCENT);
        ui.content.addView(ui.toolbar(playAll, shuffleWorks));

        ui.section("作品目录");
        renderWorksList(comp.works, false);
    }

    // ───────────── Sub-Tab 1: Works (Aggregated Multi-Movement & Multi-Version) ─────────────

    private void renderWorksList(List<ClassicalMeta.WorkEntry> works, boolean showComposer) {
        ui.catalogueScreens.showGrowing(works.size(), (from, to) -> {
            for (int i = from; i < to; i++) {
                ClassicalMeta.WorkEntry work = works.get(i);
                ui.content.addView(workRow(work, showComposer));
            }
        });
    }

    private LinearLayout workRow(ClassicalMeta.WorkEntry work, boolean showComposer) {
        LinearLayout row = ui.row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.dp(10), ui.dp(8), ui.dp(6), ui.dp(8));
        row.setBackground(ListeningRoomColors.isLight()
                ? ui.shapeWithStroke(SURFACE, ListeningRoomColors.BORDER, 1, 10)
                : ui.shape(SURFACE, 10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = ui.dp(4);
        row.setLayoutParams(lp);

        ImageView cover = ui.art(44);
        cover.setBackground(ui.shape(RAISED, 8));
        if (work.sample() != null) ui.artwork.load(cover, work.sample(), 160);
        row.addView(cover);

        LinearLayout info = ui.column();
        info.setPadding(ui.dp(10), 0, ui.dp(6), 0);

        if (showComposer && !work.composer.isEmpty() && !"其他古典作品".equals(work.composer)) {
            TextView comp = ui.single(work.composer, 10, GOLD, true);
            info.addView(comp);
        }

        TextView title = ui.text(work.title, 14, INK, true);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(title);

        LinearLayout subRow = ui.row();
        subRow.setGravity(Gravity.CENTER_VERTICAL);
        subRow.setPadding(0, ui.dp(2), 0, 0);

        if (work.performances.size() > 1) {
            TextView badge = ui.text(work.performances.size() + " 个录音版本", 9, GOLD, true);
            badge.setPadding(ui.dp(5), ui.dp(1), ui.dp(5), ui.dp(1));
            badge.setBackground(ui.shapeWithStroke(ListeningRoomColors.SELECTED_SURFACE, GOLD, 1, 4));
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-2, -2);
            bLp.rightMargin = ui.dp(6);
            subRow.addView(badge, bLp);
        }

        ClassicalMeta.PerformanceEntry primary = work.performances.get(0);
        int movCount = primary.tracks.size();
        String meta = (movCount > 1 ? movCount + " 个乐章" : "单乐章/曲目");
        if (primary.totalDurationSeconds >= 60) {
            meta += " · " + (primary.totalDurationSeconds / 60) + " 分钟";
        }
        if (work.performances.size() == 1 && !primary.performerLine.isEmpty()) {
            meta += " · " + primary.performerLine;
        }
        TextView detail = ui.single(meta, 11, MUTED, false);
        subRow.addView(detail, new LinearLayout.LayoutParams(0, -2, 1));
        info.addView(subRow);

        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        row.setOnClickListener(v -> {
            workKey = work.key;
            ui.render();
        });

        // Quick whole-work play button
        row.addView(ui.glyph("play", ACCENT, 18, "播放整部作品 " + work.title, () -> {
            List<TidalClient.Track> toPlay = work.primaryTracks();
            ui.catalogueScreens.playList(toPlay, 0, false);
            ui.toast("整曲连播 · " + work.title);
        }), new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        return row;
    }

    // ───────────── Work Detail & Multi-Recording Comparison (Roon Core Experience) ─────────────

    private void renderWorkDetail(ClassicalMeta.WorkEntry work) {
        LinearLayout banner = ui.column();
        banner.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        banner.setBackground(ui.shape(SURFACE, 12));

        if (!work.composer.isEmpty()) {
            TextView compView = ui.text(work.composer, 12, GOLD, true);
            if (!"other_classical".equals(work.composerKey)) {
                compView.setOnClickListener(v -> {
                    workKey = null;
                    composerKey = work.composerKey;
                    ui.render();
                });
            }
            banner.addView(compView);
        }

        TextView titleView = ui.text(work.title, 18, INK, true);
        titleView.setPadding(0, ui.dp(4), 0, ui.dp(4));
        ui.longPressToCopy(titleView, "作品名", () -> work.title);
        banner.addView(titleView);

        int versions = work.performances.size();
        int movs = work.performances.isEmpty() ? 0 : work.performances.get(0).tracks.size();
        String summary = "馆藏 " + versions + " 个演绎版本"
                + (movs > 1 ? " · 标准 " + movs + " 乐章结构" : "");
        banner.addView(ui.text(summary, 12, MUTED, false));
        ui.content.addView(banner);

        // AI Chinese Work & Multi-Edition Guide Card
        renderAiWorkGuideCard(work);

        ui.section(versions > 1 ? "演绎版本横向对比（" + versions + "）" : "录音演绎与乐章结构");
        for (int v = 0; v < work.performances.size(); v++) {
            ClassicalMeta.PerformanceEntry perf = work.performances.get(v);
            ui.content.addView(performanceCard(work, perf, v + 1, versions > 1));
        }
    }

    private void switchEditionAB(ClassicalMeta.WorkEntry work, ClassicalMeta.PerformanceEntry targetPerf, int editionIndex) {
        if (ui.playback == null || targetPerf == null || targetPerf.tracks.isEmpty()) return;
        TidalClient.Track cur = ui.playback.current();
        int movIdx = 0;
        long posMs = 0;
        if (cur != null) {
            for (ClassicalMeta.PerformanceEntry p : work.performances) {
                for (int i = 0; i < p.tracks.size(); i++) {
                    if (p.tracks.get(i).id == cur.id) {
                        movIdx = Math.min(i, targetPerf.tracks.size() - 1);
                        posMs = Math.max(0, ui.playback.playbackPosition());
                        break;
                    }
                }
            }
        }
        ui.playback.replaceQueue(targetPerf.tracks, movIdx, false, posMs);
        if (posMs > 1500) {
            ui.toast("A/B 切换至版本 " + editionIndex + " · 第 " + (movIdx + 1) + " 乐章 (" + UiKit.formatTime(posMs) + ")");
        } else {
            ui.toast("A/B 切换至版本 " + editionIndex + " · 第 " + (movIdx + 1) + " 乐章");
        }
    }

    private LinearLayout performanceCard(ClassicalMeta.WorkEntry work, ClassicalMeta.PerformanceEntry perf,
                                         int editionIndex, boolean multiEdition) {
        LinearLayout card = ui.column();
        card.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(10));
        card.setBackground(ListeningRoomColors.isLight()
                ? ui.shapeWithStroke(SURFACE, ListeningRoomColors.BORDER, 1, 12)
                : ui.shape(SURFACE, 12));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.bottomMargin = ui.dp(10);
        card.setLayoutParams(cardLp);

        // Top header of this recording edition
        LinearLayout head = ui.row();
        head.setGravity(Gravity.CENTER_VERTICAL);

        TidalClient.Track sample = perf.sample();
        ImageView art = ui.art(64);
        art.setBackground(ui.shape(RAISED, 8));
        if (sample != null) {
            ui.artwork.load(art, sample, 240);
            art.setOnClickListener(v -> ui.zoomCover(art, large -> ui.artwork.load(large, sample, 1280)));
        }
        head.addView(art);

        LinearLayout meta = ui.column();
        meta.setPadding(ui.dp(12), 0, ui.dp(4), 0);

        if (multiEdition) {
            meta.addView(ui.text("版本 " + editionIndex, 10, GOLD, true));
        }
        String headline = perf.performerLine.isEmpty() ? (perf.album.isEmpty() ? "未知演绎" : perf.album) : perf.performerLine;
        TextView perfTitle = ui.text(headline, 14, INK, true);
        perfTitle.setMaxLines(2);
        perfTitle.setEllipsize(TextUtils.TruncateAt.END);
        meta.addView(perfTitle);

        String editionInfo = perf.editionMeta();
        if (!editionInfo.isEmpty()) {
            TextView edView = ui.single(editionInfo, 11, MUTED, false);
            edView.setPadding(0, ui.dp(2), 0, ui.dp(3));
            meta.addView(edView);
        }

        LinearLayout badges = ui.row();
        badges.setGravity(Gravity.CENTER_VERTICAL);
        AudioSpec spec = LocalLibraryScreens.commonAlbumSpec(perf.tracks);
        AudioBadge badge = spec == null ? (sample == null ? null : ui.audioSpecBadge(sample)) : ui.audioBadge(spec);
        if (badge != null) {
            TextView bView = ui.text(badge.text, 8, badge.textColor, true);
            bView.setPadding(ui.dp(4), ui.dp(1), ui.dp(4), ui.dp(1));
            bView.setBackground(ui.shapeWithStroke(badge.bgColor, badge.borderColor, 1, 3));
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-2, -2);
            bLp.rightMargin = ui.dp(6);
            badges.addView(bView, bLp);
        }
        String durText = perf.tracks.size() + " 乐章"
                + (perf.totalDurationSeconds > 0 ? " · " + UiKit.formatTime(perf.totalDurationSeconds * 1000) : "");
        badges.addView(ui.text(durText, 10, MUTED, false));
        meta.addView(badges);

        head.addView(meta, new LinearLayout.LayoutParams(0, -2, 1));
        card.addView(head);

        // Action toolbar for this recording version
        Button playEdition = ui.withIcon(ui.primary("整曲连播", () -> {
            ui.catalogueScreens.playList(perf.tracks, 0, false);
            ui.toast("开始播放 · " + work.title);
        }), "play", BG);
        Button openAlbum = ui.withIcon(ui.secondary("查看原专辑", () -> {
            if (sample != null) {
                LocalLibrary.LocalGroup albumGroup = LocalLibrary.groupFor(sample, 1);
                resetDetail();
                ui.localTab = 1;
                ui.localPlaylist = null;
                ui.localSmart = null;
                ui.localGroup = albumGroup;
                ui.openLocalDetail();
            }
        }), "library", ACCENT);
        View actions;
        if (multiEdition) {
            Button abBtn = ui.withIcon(ui.secondary("A/B 对比", () -> switchEditionAB(work, perf, editionIndex)), "shuffle", GOLD);
            actions = ui.toolbar(playEdition, abBtn, openAlbum);
        } else {
            actions = ui.toolbar(playEdition, openAlbum);
        }
        actions.setPadding(0, ui.dp(8), 0, ui.dp(6));
        card.addView(actions);

        // Indented Movement Rows
        for (int i = 0; i < perf.tracks.size(); i++) {
            int idx = i;
            TidalClient.Track mt = perf.tracks.get(i);
            String movLabel = perf.movementLabels.get(i);
            card.addView(movementRow(mt, idx + 1, movLabel, "", () -> ui.catalogueScreens.playTrackInList(perf.tracks, idx)));
        }
        return card;
    }

    private void renderAiWorkGuideCard(ClassicalMeta.WorkEntry work) {
        String cacheKey = AiNotes.cacheKey("classical-work", work.composer, work.title + "|" + work.performances.size());
        String cached = AiNotes.read(ui, cacheKey);
        if (cached == null && !AiProxy.available(ui)) return;

        LinearLayout card = ui.column();
        card.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10));
        card.setBackground(ui.shapeWithStroke(ListeningRoomColors.ACCENT_TINT, ListeningRoomColors.ACCENT_BORDER, 1, 12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = ui.dp(8);
        card.setLayoutParams(lp);

        LinearLayout top = ui.row();
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(ui.text("AI 古典导聆 · 作品背景与版本看点", 12, GOLD, true), new LinearLayout.LayoutParams(0, -2, 1));

        TextView body = ui.text(cached != null ? cached : "点击解读这部作品的聆听亮点，以及你收藏版本的演绎风格差异。",
                13, cached != null ? INK : MUTED, false);
        body.setLineSpacing(ui.dp(3), 1f);
        body.setPadding(0, ui.dp(4), 0, 0);
        body.setTextIsSelectable(true);

        Button trigger = ui.action(cached == null ? "生成导读" : "刷新", "生成古典作品与版本导读", null);
        trigger.setTextSize(12);
        trigger.setTextColor(ACCENT);
        trigger.setOnClickListener(v -> generateWorkGuide(work, cacheKey, body, trigger));
        top.addView(trigger);

        card.addView(top);
        card.addView(body);
        ui.content.addView(card);
    }

    private void generateWorkGuide(ClassicalMeta.WorkEntry work, String cacheKey, TextView body, Button trigger) {
        if (!aiInFlight.add(cacheKey)) return;
        trigger.setEnabled(false);
        body.setTextColor(MUTED);
        body.setText("正在结合馆藏录音版本撰写导读…");

        StringBuilder editions = new StringBuilder();
        for (int i = 0; i < Math.min(5, work.performances.size()); i++) {
            ClassicalMeta.PerformanceEntry p = work.performances.get(i);
            editions.append(i + 1).append(". ").append(p.performerLine);
            if (!p.year.isEmpty()) editions.append(" (").append(p.year).append(")");
            if (!p.label.isEmpty()) editions.append(" [").append(p.label).append("]");
            editions.append("\n");
        }
        String prompt = "你是一位精通古典音乐与唱片版本的资深乐评人。请用简洁优美、通俗好懂的中文（不超过240字，不分Markdown标题），"
                + "为用户导读作品《" + work.title + "》（作曲：" + work.composer + "）：\n"
                + "1. 用两三句话点明这部作品最动人的听点或乐章精髓；\n"
                + "2. 结合用户当前收藏的以下录音版本，简要点评演绎风格或版本看点：\n" + editions;

        ui.worker.execute(() -> {
            String resultText;
            boolean ok;
            try {
                JSONObject req = new JSONObject()
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", prompt)))
                        .put("max_tokens", 450);
                resultText = AiProxy.chat(ui, req).optString("content").trim();
                if (!resultText.isEmpty()) AiNotes.write(ui, cacheKey, resultText);
                ok = !resultText.isEmpty();
                if (!ok) resultText = "未返回有效内容，请稍后重试。";
            } catch (Exception e) {
                resultText = "导读生成失败：" + e.getMessage();
                ok = false;
            }
            String shown = resultText;
            boolean success = ok;
            ui.handler.post(() -> {
                aiInFlight.remove(cacheKey);
                if (ui.isDestroyed() || !body.isAttachedToWindow()) return;
                body.setTextColor(success ? INK : ListeningRoomColors.DANGER);
                body.setText(shown);
                if (success) trigger.setText("刷新");
                trigger.setEnabled(true);
            });
        });
    }

    // ───────────── Sub-Tab 2: Conductors & Ensembles ─────────────

    private void renderPerformers(ClassicalMeta.Catalogue cat) {
        if (cat.performers.isEmpty()) {
            ui.empty("暂无拆分出的指挥或乐团信息", "可在作品或作曲家视图中直接浏览。");
            return;
        }
        ui.catalogueScreens.showGrowing(cat.performers.size(), (from, to) -> {
            for (int i = from; i < to; i++) {
                ClassicalMeta.PerformerEntry perf = cat.performers.get(i);
                String detail = perf.works.size() + " 部作品 · " + perf.tracks.size() + " 首乐章/曲目";
                ui.content.addView(navCard(perf.sample(), perf.name, detail, perf.role, () -> {
                    performerKey = perf.key;
                    ui.render();
                }));
            }
        });
    }

    private void renderPerformerDetail(ClassicalMeta.PerformerEntry perf) {
        LinearLayout header = ui.row();
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        header.setBackground(ui.shape(SURFACE, 12));

        ImageView avatar = ui.art(64);
        avatar.setBackground(ui.shape(RAISED, 32));
        avatar.setClipToOutline(true);
        if (perf.sample() != null) ui.artwork.load(avatar, perf.sample(), 240);
        header.addView(avatar);

        LinearLayout info = ui.column();
        info.setPadding(ui.dp(12), 0, 0, 0);
        info.addView(ui.text(perf.role, 11, GOLD, true));
        TextView name = ui.text(perf.name, 17, INK, true);
        name.setPadding(0, ui.dp(2), 0, ui.dp(2));
        info.addView(name);
        info.addView(ui.text("参演 " + perf.works.size() + " 部作品 · " + perf.tracks.size() + " 首曲目", 12, MUTED, false));
        header.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        ui.content.addView(header);

        Button playAll = ui.withIcon(ui.primary("播放全部演绎", () -> playAllWorks(perf.tracks, false)), "play", BG);
        Button shuffleWorks = ui.withIcon(ui.secondary("按作品随机", () -> playAllWorks(perf.tracks, true)), "shuffle", ACCENT);
        ui.content.addView(ui.toolbar(playAll, shuffleWorks));

        ui.section("参演作品");
        renderWorksList(perf.works, true);
    }

    // ───────────── Sub-Tab 3: Classical Albums ─────────────

    private void renderClassicalAlbums(ClassicalMeta.Catalogue cat) {
        List<AlbumViews.Item> items = new ArrayList<>(cat.albums.size());
        for (LocalLibrary.LocalGroup group : cat.albums) {
            items.add(ui.localScreens.albumItem(group));
        }
        LinearLayout top = ui.row();
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(ui.text("共 " + items.size() + " 张古典专辑", 12, MUTED, false), new LinearLayout.LayoutParams(0, -2, 1));
        top.addView(ui.albumViews.switcher());
        ui.content.addView(top);
        ui.albumViews.show("classical-albums", items);
    }

    // ───────────── Shared UI Components & Album Work-Grouped Renderer ─────────────

    private LinearLayout navCard(TidalClient.Track coverTrack, String title, String detail, String badgeText, Runnable open) {
        LinearLayout row = ui.row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        row.setBackground(ListeningRoomColors.isLight()
                ? ui.shapeWithStroke(SURFACE, ListeningRoomColors.BORDER, 1, 10)
                : ui.shape(SURFACE, 10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = ui.dp(4);
        row.setLayoutParams(lp);

        ImageView image = ui.art(44);
        image.setBackground(ui.shape(RAISED, 22));
        image.setClipToOutline(true);
        if (coverTrack != null) ui.artwork.load(image, coverTrack, 160);
        row.addView(image);

        LinearLayout info = ui.column();
        info.setPadding(ui.dp(10), 0, ui.dp(6), 0);

        LinearLayout titleRow = ui.row();
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        if (badgeText != null && !badgeText.isEmpty()) {
            TextView role = ui.text(badgeText, 9, GOLD, true);
            role.setPadding(ui.dp(5), ui.dp(1), ui.dp(5), ui.dp(1));
            role.setBackground(ui.shapeWithStroke(ListeningRoomColors.SELECTED_SURFACE, GOLD, 1, 4));
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(-2, -2);
            rLp.rightMargin = ui.dp(6);
            titleRow.addView(role, rLp);
        }
        TextView name = ui.single(title, 14, INK, true);
        titleRow.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
        info.addView(titleRow);

        TextView sub = ui.single(detail, 11, MUTED, false);
        sub.setPadding(0, ui.dp(2), 0, 0);
        info.addView(sub);

        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        ImageView arrow = new ImageView(ui);
        arrow.setImageDrawable(new PlayerIcon("forward", MUTED, ui.dp(16)));
        row.addView(arrow, new LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)));
        row.setOnClickListener(v -> open.run());
        return row;
    }

    LinearLayout movementRow(TidalClient.Track track, int num, String cleanTitle, String subArtist, Runnable play) {
        LinearLayout row = ui.row();
        row.setTag(track.id);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.dp(8), ui.dp(4), ui.dp(4), ui.dp(4));
        row.setBackground(ListeningRoomColors.isLight()
                ? ui.shapeWithStroke(RAISED, ListeningRoomColors.BORDER, 1, 8)
                : ui.shape(RAISED, 8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, ui.dp(50));
        lp.bottomMargin = ui.dp(2);
        row.setLayoutParams(lp);

        boolean isCurrent = ui.playback != null && ui.playback.current() != null && ui.playback.current().id == track.id;
        TextView numView = ui.text(isCurrent ? "▶" : String.format(Locale.ROOT, "%02d", num),
                11, isCurrent ? GOLD : MUTED, isCurrent);
        numView.setGravity(Gravity.CENTER);
        row.addView(numView, new LinearLayout.LayoutParams(ui.dp(26), -2));

        LinearLayout info = ui.column();
        info.setPadding(ui.dp(6), 0, ui.dp(6), 0);
        TextView titleView = ui.single(cleanTitle, 13, isCurrent ? GOLD : INK, isCurrent);
        info.addView(titleView);
        if (subArtist != null && !subArtist.isEmpty()) {
            info.addView(ui.single(subArtist, 10, MUTED, false));
        }
        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        row.setOnClickListener(v -> play.run());
        ui.longPressToCopy(row, "乐章名", () -> cleanTitle);

        long dur = DownloadTasks.length(track);
        if (dur > 0) {
            TextView durView = ui.text(UiKit.formatTime(dur * 1000), 10, MUTED, false);
            durView.setPadding(0, 0, ui.dp(4), 0);
            row.addView(durView);
        }
        row.addView(ui.iconButton("more", "更多 " + track.title, () -> ui.catalogueScreens.trackMenu(track, false)),
                new LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)));
        return row;
    }

    /**
     * Renders an album's tracks grouped by Disc (with Disc Subtitle) and Classical Work headers!
     * Returns true when classical work blocks were rendered; false to fall back to flat track list.
     */
    boolean renderAlbumWithWorks(List<TidalClient.Track> tracks) {
        List<ClassicalMeta.WorkBlock> blocks = ClassicalMeta.groupAlbumByWork(tracks);
        if (blocks.isEmpty()) return false;

        int lastDisc = -1;
        for (ClassicalMeta.WorkBlock block : blocks) {
            if (block.disc > 0 && block.disc != lastDisc) {
                lastDisc = block.disc;
                String discTitle = "Disc " + block.disc
                        + (block.discSubtitle.isEmpty() ? "" : " · " + block.discSubtitle);
                TextView discHeader = ui.text(discTitle, 13, GOLD, true);
                discHeader.setPadding(ui.dp(4), ui.dp(12), ui.dp(4), ui.dp(4));
                ui.content.addView(discHeader);
            }

            if (block.tracks.size() > 1 || block.groupedWork) {
                LinearLayout workHead = ui.row();
                workHead.setGravity(Gravity.CENTER_VERTICAL);
                workHead.setPadding(ui.dp(10), ui.dp(8), ui.dp(8), ui.dp(6));
                workHead.setBackground(ui.shape(SURFACE, 10));
                LinearLayout.LayoutParams whLp = new LinearLayout.LayoutParams(-1, -2);
                whLp.topMargin = ui.dp(6);
                whLp.bottomMargin = ui.dp(3);
                workHead.setLayoutParams(whLp);

                LinearLayout titleCol = ui.column();
                if (!block.composer.isEmpty()) {
                    titleCol.addView(ui.single(block.composer, 10, GOLD, true));
                }
                TextView wTitle = ui.text(block.workTitle, 13, INK, true);
                wTitle.setMaxLines(2);
                wTitle.setEllipsize(TextUtils.TruncateAt.END);
                titleCol.addView(wTitle);

                long workDur = 0;
                for (TidalClient.Track t : block.tracks) workDur += Math.max(0, DownloadTasks.length(t));
                String sub = block.tracks.size() + " 个乐章"
                        + (workDur > 0 ? " · " + UiKit.formatTime(workDur * 1000) : "");
                titleCol.addView(ui.single(sub, 10, MUTED, false));
                workHead.addView(titleCol, new LinearLayout.LayoutParams(0, -2, 1));

                Button playWork = ui.pillBtn("播本曲", "play", () -> {
                    ui.catalogueScreens.playList(new ArrayList<>(block.tracks), 0, false);
                    ui.toast("整曲连播 · " + block.workTitle);
                });
                workHead.addView(playWork);
                ui.content.addView(workHead);

                for (int i = 0; i < block.tracks.size(); i++) {
                    int albumIndex = block.albumIndices.get(i);
                    TidalClient.Track t = block.tracks.get(i);
                    String movTitle = block.displayTitles.get(i);
                    LinearLayout mRow = movementRow(t, i + 1, movTitle, "",
                            () -> ui.catalogueScreens.playTrackInList(tracks, albumIndex));
                    ((LinearLayout.LayoutParams) mRow.getLayoutParams()).leftMargin = ui.dp(10);
                    ui.content.addView(mRow);
                }
            } else {
                int albumIndex = block.albumIndices.get(0);
                TidalClient.Track t = block.tracks.get(0);
                ui.content.addView(ui.catalogueScreens.albumTrackEntry(t, albumIndex + 1,
                        () -> ui.catalogueScreens.playTrackInList(tracks, albumIndex)));
            }
        }
        return true;
    }
}
