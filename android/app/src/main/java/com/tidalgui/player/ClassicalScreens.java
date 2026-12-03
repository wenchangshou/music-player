package com.tidalgui.player;

import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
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
import static com.tidalgui.player.ListeningRoomColors.ACCENT_BORDER;
import static com.tidalgui.player.ListeningRoomColors.ACCENT_TINT;
import static com.tidalgui.player.ListeningRoomColors.BG;
import static com.tidalgui.player.ListeningRoomColors.BORDER;
import static com.tidalgui.player.ListeningRoomColors.GOLD;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.ON_ACCENT;
import static com.tidalgui.player.ListeningRoomColors.RAISED;
import static com.tidalgui.player.ListeningRoomColors.SELECTED_SURFACE;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/**
 * Dedicated Classical Music Zone (「古典音乐馆」):
 * <ul>
 *   <li>Concert Hall editorial masthead with tabular collection metrics and one-tap work playback;</li>
 *   <li>4D Classical Browsing: 作曲家 (2-column portrait gallery with Era filter) · 作品 (Catalogue badges & multi-edition filter) · 指挥/乐团 (Role filter) · 古典专辑;</li>
 *   <li>Multi-Version Comparison Studio (Roon Performances style) with quick A/B strip, duration range comparison, and foldable movement trees;</li>
 *   <li>Work-level playback & work-level shuffle (never breaks multi-movement symphonies/concertos);</li>
 *   <li>AI Chinese Work & Recording Edition Guide;</li>
 *   <li>Unified Work Booklet renderer for Classical Albums and Multi-Disc Box Sets.</li>
 * </ul>
 */
@UnstableApi
final class ClassicalScreens {
    static final int CLASSICAL_TAB = 8;
    private static final String[] SUB_TABS = {"作曲家", "作品", "指挥/乐团", "古典专辑"};
    private static final int WORK_FILTER_ALL = 0;
    private static final int WORK_FILTER_MULTI_EDITION = 1;
    private static final int WORK_FILTER_MULTI_MOVEMENT = 2;
    private static final int FOLD_MOVEMENT_THRESHOLD = 6;
    private static final int FOLD_MOVEMENT_PREVIEW = 4;

    private static final Typeface SERIF_BOLD = Typeface.create(Typeface.SERIF, Typeface.BOLD);

    final MainActivity ui;
    int subTab = 0;
    String composerKey;
    String performerKey;
    String workKey;

    private String eraFilter = "";
    private int workFilter = WORK_FILTER_ALL;
    private String workFormFilter = "";
    private boolean workHiResOnly = false;
    private String composerFormFilter = "";
    private String performerRoleFilter = "";
    private boolean composerMultiOnly = false;
    private final Set<String> expandedEditions = new HashSet<>();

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
        if (!cloudMode && ui.localBusy) {
            ui.content.addView(ui.text(ui.localScanProgress.isEmpty() ? "正在扫描音乐…" : ui.localScanProgress, 12, ACCENT, false));
        }
        if (cat.classicalTracks.isEmpty()) {
            if (cloudMode) {
                LinearLayout empty = ui.panel(MediaServerClient.isSyncing() ? "正在同步云端古典音乐馆…" : "云端古典音乐馆暂无曲目",
                        "正在后台自动同步云端古典曲库。");
                if (!MediaServerClient.isSyncing()) {
                    empty.addView(ui.toolbar(
                            ui.withIcon(ui.primary("刷新", () -> MediaServerClient.syncWithUi(ui, true)), "refresh", BG)));
                }
            } else if (MediaServerClient.isCloudAuthorized(ui)) {
                LinearLayout empty = ui.panel("古典音乐馆暂无曲目",
                        "导入本机古典目录，或点击右上角「📱 本机」一键切到云端古典音乐馆。");
                empty.addView(ui.toolbar(
                        ui.withIcon(ui.primary("导入古典目录", () -> ui.importExport.pickFolder(true)), "folder", BG),
                        ui.secondary("一键切到云端", () -> MediaServerClient.switchMode(ui, true))));
            } else {
                LinearLayout empty = ui.panel("古典音乐馆暂无曲目",
                        "导入本机古典目录；登录已获云端授权的播放器账号后，将自动开启云端古典音乐馆。");
                empty.addView(ui.toolbar(
                        ui.withIcon(ui.primary("导入古典目录", () -> ui.importExport.pickFolder(true)), "folder", BG)));
            }
            return;
        }

        // Compact Concert Hall Editorial Masthead
        ui.content.addView(buildMasthead(cat, library, cloudMode));

        // Built-in Classical search filter
        LinearLayout searchBox = ui.searchField("搜作曲家、作品编号或指挥…", filterQuery,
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
                renderWorksTab(cat);
                break;
            case 2:
                renderPerformers(cat);
                break;
            default:
                renderClassicalAlbums(cat);
                break;
        }
    }

    private LinearLayout buildMasthead(ClassicalMeta.Catalogue cat, LocalLibrary library, boolean cloudMode) {
        LinearLayout card = ui.column();
        card.setPadding(ui.dp(14), ui.dp(11), ui.dp(12), ui.dp(11));
        card.setBackground(editorialHeroBg(16));
        if (ListeningRoomColors.isLight()) card.setElevation(ui.dp(1));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.bottomMargin = ui.dp(8);
        card.setLayoutParams(cardLp);

        // Top eyebrow + compact transport pills
        LinearLayout top = ui.row();
        top.setGravity(Gravity.CENTER_VERTICAL);

        String srcHint = cloudMode
                ? (Math.max(1, MediaServerClient.classicalSourcesCount(ui)) + " 网络源")
                : (library.classicalFolders().size() + " 目录");
        TextView eyebrow = ui.single("CONCERT HALL · " + srcHint, 10, GOLD, true);
        eyebrow.setLetterSpacing(0.08f);
        top.addView(eyebrow, new LinearLayout.LayoutParams(0, -2, 1));

        LinearLayout actions = ui.row();
        actions.setGravity(Gravity.CENTER_VERTICAL);
        actions.addView(compactActionPill("连播", "play", true, () -> playAllWorks(cat.classicalTracks, false)));
        View gap = new View(ui);
        actions.addView(gap, new LinearLayout.LayoutParams(ui.dp(6), 1));
        actions.addView(compactActionPill("按曲随机", "shuffle", false, () -> playAllWorks(cat.classicalTracks, true)));
        if (!cloudMode) {
            View gap2 = new View(ui);
            actions.addView(gap2, new LinearLayout.LayoutParams(ui.dp(6), 1));
            actions.addView(compactActionPill("目录", "folder", false, () -> ui.importExport.chooseFolders(true)));
        }
        top.addView(actions);
        card.addView(top);

        // 4-column typographic metric strip
        LinearLayout stats = ui.row();
        stats.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(-1, -2);
        stLp.topMargin = ui.dp(9);
        stats.setLayoutParams(stLp);

        stats.addView(metricCell(String.valueOf(cat.composers.size()), "作曲家", subTab == 0, () -> {
            if (subTab != 0) { subTab = 0; ui.render(); }
        }), new LinearLayout.LayoutParams(0, -2, 1));
        stats.addView(verticalHairline(22));
        stats.addView(metricCell(String.valueOf(cat.works.size()), "作品", subTab == 1, () -> {
            if (subTab != 1) { subTab = 1; ui.render(); }
        }), new LinearLayout.LayoutParams(0, -2, 1));
        stats.addView(verticalHairline(22));
        stats.addView(metricCell(String.valueOf(cat.classicalTracks.size()), "乐章", false, null),
                new LinearLayout.LayoutParams(0, -2, 1));
        stats.addView(verticalHairline(22));
        stats.addView(metricCell(String.valueOf(cat.albums.size()), "专辑", subTab == 3, () -> {
            if (subTab != 3) { subTab = 3; ui.render(); }
        }), new LinearLayout.LayoutParams(0, -2, 1));
        card.addView(stats);

        return card;
    }

    private LinearLayout metricCell(String value, String label, boolean highlighted, Runnable onClick) {
        LinearLayout cell = ui.column();
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView num = ui.single(value, 16, highlighted ? GOLD : INK, true);
        num.setFontFeatureSettings("tnum");
        num.setGravity(Gravity.CENTER);
        TextView lbl = ui.single(label, 10, MUTED, false);
        lbl.setGravity(Gravity.CENTER);
        lbl.setPadding(0, ui.dp(1), 0, 0);
        cell.addView(num);
        cell.addView(lbl);
        if (onClick != null) cell.setOnClickListener(v -> onClick.run());
        return cell;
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
        List<ClassicalMeta.PerformerEntry> performers = new ArrayList<>();
        for (ClassicalMeta.PerformerEntry p : cat.performers) {
            if (p.name.toLowerCase(Locale.ROOT).contains(needle)) performers.add(p);
        }
        if (composers.isEmpty() && works.isEmpty() && performers.isEmpty()) {
            ui.empty("未找到匹配的古典曲目", "换个作曲家名、作品编号（如 BWV / Op.）或指挥名试试。");
            return;
        }
        if (!composers.isEmpty()) {
            ui.section("作曲家（" + composers.size() + "）");
            renderComposerGrid(composers);
        }
        if (!performers.isEmpty()) {
            ui.section("指挥与乐团（" + performers.size() + "）");
            int cap = Math.min(performers.size(), 8);
            for (int i = 0; i < cap; i++) {
                ClassicalMeta.PerformerEntry p = performers.get(i);
                ui.content.addView(performerCard(p));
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
            composerMultiOnly = false;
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
        composerMultiOnly = false;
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
            if (comp != null) {
                ClassicalMeta.ComposerProfile prof = ClassicalMeta.composerProfile(comp.key, comp.name);
                return prof.primaryName.isEmpty() ? comp.name : prof.primaryName;
            }
            return "作曲家";
        }
        if (performerKey != null) {
            ClassicalMeta.PerformerEntry perf = cat.performerByKey.get(performerKey);
            return perf != null ? perf.name : "指挥与乐团";
        }
        return "音乐库";
    }

    String stateKey() {
        return subTab + ":" + eraFilter + ":" + workFilter + ":" + workFormFilter + ":" + workHiResOnly
                + ":" + composerFormFilter + ":" + performerRoleFilter
                + ":" + composerMultiOnly
                + ":" + (composerKey == null ? "" : composerKey)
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

        ui.content.addView(buildMasthead(cat, library, !PureLocal.on(ui) && MediaServerClient.isActive(ui)));

        HorizontalScrollView pills = ui.pills(SUB_TABS, subTab, chosen -> {
            subTab = chosen;
            ui.render();
        });
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(-1, -2);
        pillLp.bottomMargin = ui.dp(8);
        ui.content.addView(pills, pillLp);

        switch (subTab) {
            case 0:
                renderComposers(cat);
                break;
            case 1:
                renderWorksTab(cat);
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

    // ───────────── Sub-Tab 0: Composers (2-Column Editorial Portrait Gallery) ─────────────

    private void renderComposers(ClassicalMeta.Catalogue cat) {
        // Count composers by historical era
        int[] eraCounts = new int[ClassicalMeta.ERA_ORDER.length];
        for (ClassicalMeta.ComposerEntry c : cat.composers) {
            ClassicalMeta.ComposerProfile prof = ClassicalMeta.composerProfile(c.key, c.name);
            for (int e = 0; e < ClassicalMeta.ERA_ORDER.length; e++) {
                if (ClassicalMeta.ERA_ORDER[e].equals(prof.era)) {
                    eraCounts[e]++;
                    break;
                }
            }
        }

        List<String> chipLabels = new ArrayList<>();
        List<String> chipValues = new ArrayList<>();
        chipLabels.add("全部 " + cat.composers.size());
        chipValues.add("");
        for (int e = 0; e < ClassicalMeta.ERA_ORDER.length; e++) {
            if (eraCounts[e] > 0) {
                chipLabels.add(ClassicalMeta.ERA_ORDER[e] + " " + eraCounts[e]);
                chipValues.add(ClassicalMeta.ERA_ORDER[e]);
            }
        }
        if (!eraFilter.isEmpty() && !chipValues.contains(eraFilter)) eraFilter = "";

        if (chipLabels.size() > 1) {
            ui.content.addView(filterChipBar(chipLabels, chipValues, eraFilter, chosen -> {
                eraFilter = chosen;
                ui.render();
            }));
        }

        List<ClassicalMeta.ComposerEntry> shown = new ArrayList<>();
        for (ClassicalMeta.ComposerEntry c : cat.composers) {
            if (eraFilter.isEmpty()) {
                shown.add(c);
            } else {
                ClassicalMeta.ComposerProfile prof = ClassicalMeta.composerProfile(c.key, c.name);
                if (eraFilter.equals(prof.era)) shown.add(c);
            }
        }
        if (shown.isEmpty()) {
            ui.empty("该时期暂无馆藏作曲家", "");
            return;
        }
        renderComposerGrid(shown);
    }

    private void renderComposerGrid(List<ClassicalMeta.ComposerEntry> composers) {
        int rowCount = (composers.size() + 1) / 2;
        ui.catalogueScreens.showGrowing(rowCount, (fromRow, toRow) -> {
            for (int r = fromRow; r < toRow; r++) {
                LinearLayout pair = ui.row();
                LinearLayout.LayoutParams pairLp = new LinearLayout.LayoutParams(-1, -2);
                pairLp.bottomMargin = ui.dp(8);
                pair.setLayoutParams(pairLp);

                int leftIdx = r * 2;
                int rightIdx = leftIdx + 1;
                LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, -1, 1);
                leftLp.rightMargin = ui.dp(4);
                pair.addView(composerPortraitCard(composers.get(leftIdx)), leftLp);

                LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(0, -1, 1);
                rightLp.leftMargin = ui.dp(4);
                if (rightIdx < composers.size()) {
                    pair.addView(composerPortraitCard(composers.get(rightIdx)), rightLp);
                } else {
                    pair.addView(new View(ui), rightLp);
                }
                ui.content.addView(pair);
            }
        });
    }

    private LinearLayout composerPortraitCard(ClassicalMeta.ComposerEntry comp) {
        ClassicalMeta.ComposerProfile prof = ClassicalMeta.composerProfile(comp.key, comp.name);

        LinearLayout card = ui.column();
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(ui.dp(10), ui.dp(12), ui.dp(10), ui.dp(11));
        card.setBackground(surfaceCardBg(14));
        if (ListeningRoomColors.isLight()) card.setElevation(ui.dp(1));

        // Framed circular portrait medallion
        FrameLayout medallion = framedPortrait(comp.sample(), 64, 240);
        card.addView(medallion);

        // Primary master name (Serif bold)
        TextView primary = ui.single(prof.primaryName, 14, INK, true);
        primary.setTypeface(SERIF_BOLD);
        primary.setGravity(Gravity.CENTER);
        primary.setPadding(0, ui.dp(8), 0, 0);
        card.addView(primary);

        // Secondary Western name / lifespan
        String subLine = !prof.secondaryName.isEmpty()
                ? prof.secondaryName
                : (!prof.years.isEmpty() ? prof.years : "经典馆藏");
        TextView secondary = ui.single(subLine, 11, MUTED, false);
        secondary.setGravity(Gravity.CENTER);
        secondary.setPadding(0, ui.dp(1), 0, 0);
        card.addView(secondary);

        // Era + years micro-pill (when known)
        if (!prof.era.isEmpty()) {
            String tag = prof.years.isEmpty() ? prof.era : (prof.era + " · " + prof.years);
            TextView eraTag = microBadge(tag, GOLD, SELECTED_SURFACE, ACCENT_BORDER);
            LinearLayout.LayoutParams eLp = new LinearLayout.LayoutParams(-2, -2);
            eLp.topMargin = ui.dp(5);
            card.addView(eraTag, eLp);
        }

        // Works & movements count
        TextView stats = ui.single(comp.works.size() + " 作品 · " + comp.trackCount + " 乐章", 10, MUTED, false);
        stats.setFontFeatureSettings("tnum");
        stats.setGravity(Gravity.CENTER);
        stats.setPadding(0, ui.dp(5), 0, 0);
        card.addView(stats);

        card.setOnClickListener(v -> {
            composerKey = comp.key;
            composerMultiOnly = false;
            composerFormFilter = "";
            ui.render();
        });
        return card;
    }

    private void renderComposerDetail(ClassicalMeta.ComposerEntry comp) {
        ClassicalMeta.ComposerProfile prof = ClassicalMeta.composerProfile(comp.key, comp.name);

        int multiCount = 0;
        List<TidalClient.Track> allTracks = new ArrayList<>();
        for (ClassicalMeta.WorkEntry w : comp.works) {
            if (w.performances.size() > 1) multiCount++;
            for (ClassicalMeta.PerformanceEntry p : w.performances) allTracks.addAll(p.tracks);
        }

        // Concert Hall Composer Hero Banner
        LinearLayout hero = ui.column();
        hero.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14));
        hero.setBackground(editorialHeroBg(16));
        if (ListeningRoomColors.isLight()) hero.setElevation(ui.dp(1));
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(-1, -2);
        hLp.bottomMargin = ui.dp(10);
        hero.setLayoutParams(hLp);

        LinearLayout top = ui.row();
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(framedPortrait(comp.sample(), 74, 300));

        LinearLayout info = ui.column();
        info.setPadding(ui.dp(14), 0, 0, 0);
        String eyebrowText = prof.eraAndYears().isEmpty() ? "COMPOSER · 作曲家" : prof.eraAndYears();
        TextView eyebrow = microBadge(eyebrowText, GOLD, SELECTED_SURFACE, ACCENT_BORDER);
        info.addView(eyebrow, new LinearLayout.LayoutParams(-2, -2));

        TextView name = ui.text(prof.primaryName, 20, INK, true);
        name.setTypeface(SERIF_BOLD);
        name.setPadding(0, ui.dp(4), 0, ui.dp(1));
        info.addView(name);

        if (!prof.secondaryName.isEmpty()) {
            info.addView(ui.single(prof.secondaryName, 12, MUTED, false));
        }
        top.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        hero.addView(top);

        // 3-pillar stats strip
        LinearLayout statBar = ui.row();
        statBar.setGravity(Gravity.CENTER_VERTICAL);
        statBar.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
        statBar.setBackground(ui.shapeWithStroke(ListeningRoomColors.isLight() ? BG : RAISED, BORDER, 1, 10));
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(-1, -2);
        sbLp.topMargin = ui.dp(12);
        statBar.setLayoutParams(sbLp);

        statBar.addView(metricCell(String.valueOf(comp.works.size()), "馆藏作品", false, null),
                new LinearLayout.LayoutParams(0, -2, 1));
        statBar.addView(verticalHairline(20));
        statBar.addView(metricCell(String.valueOf(multiCount), "多版本可比", multiCount > 0, null),
                new LinearLayout.LayoutParams(0, -2, 1));
        statBar.addView(verticalHairline(20));
        statBar.addView(metricCell(String.valueOf(comp.trackCount), "乐章 / 曲目", false, null),
                new LinearLayout.LayoutParams(0, -2, 1));
        hero.addView(statBar);

        // Integrated transport actions
        LinearLayout btns = ui.row();
        btns.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(-1, -2);
        btnLp.topMargin = ui.dp(10);
        btns.setLayoutParams(btnLp);

        LinearLayout playBtn = heroActionButton("顺序播放作品", "play", true, () -> playAllWorks(allTracks, false));
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(0, ui.dp(40), 1);
        pLp.rightMargin = ui.dp(6);
        btns.addView(playBtn, pLp);

        LinearLayout shufBtn = heroActionButton("按作品随机", "shuffle", false, () -> playAllWorks(allTracks, true));
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, ui.dp(40), 1);
        sLp.leftMargin = ui.dp(6);
        btns.addView(shufBtn, sLp);
        hero.addView(btns);

        ui.content.addView(hero);

        if (multiCount > 0) {
            List<String> labels = new ArrayList<>();
            List<String> vals = new ArrayList<>();
            labels.add("全部作品 " + comp.works.size());
            vals.add("all");
            labels.add("多版本对比 " + multiCount);
            vals.add("multi");
            ui.content.addView(filterChipBar(labels, vals, composerMultiOnly ? "multi" : "all", chosen -> {
                composerMultiOnly = "multi".equals(chosen);
                ui.render();
            }));
        } else {
            ui.section("作品目录");
        }

        // Composer Form Focus bar (when composer has >= 2 classical forms)
        int[] compFormCounts = new int[ClassicalMeta.FORM_ORDER.length];
        int nonZeroForms = 0;
        for (ClassicalMeta.WorkEntry w : comp.works) {
            String f = ClassicalMeta.classifyWorkForm(w.title);
            for (int fi = 0; fi < ClassicalMeta.FORM_ORDER.length; fi++) {
                if (ClassicalMeta.FORM_ORDER[fi].equals(f)) {
                    if (compFormCounts[fi] == 0) nonZeroForms++;
                    compFormCounts[fi]++;
                    break;
                }
            }
        }
        if (nonZeroForms >= 2) {
            List<String> fLabels = new ArrayList<>();
            List<String> fVals = new ArrayList<>();
            fLabels.add("全部体裁");
            fVals.add("");
            for (int fi = 0; fi < ClassicalMeta.FORM_ORDER.length; fi++) {
                if (compFormCounts[fi] > 0) {
                    fLabels.add(ClassicalMeta.FORM_ORDER[fi] + " " + compFormCounts[fi]);
                    fVals.add(ClassicalMeta.FORM_ORDER[fi]);
                }
            }
            if (!composerFormFilter.isEmpty() && !fVals.contains(composerFormFilter)) composerFormFilter = "";
            ui.content.addView(filterChipBar(fLabels, fVals, composerFormFilter, chosen -> {
                composerFormFilter = chosen;
                ui.render();
            }));
        } else {
            composerFormFilter = "";
        }

        List<ClassicalMeta.WorkEntry> shown = new ArrayList<>();
        for (ClassicalMeta.WorkEntry w : comp.works) {
            if (composerMultiOnly && w.performances.size() <= 1) continue;
            if (!composerFormFilter.isEmpty() && !composerFormFilter.equals(ClassicalMeta.classifyWorkForm(w.title))) continue;
            shown.add(w);
        }
        renderWorksList(shown, false);
    }

    // ───────────── Sub-Tab 1: Works (Catalogue Badges & Roon Focus Filters) ─────────────

    private void renderWorksTab(ClassicalMeta.Catalogue cat) {
        int multiEditionCount = 0;
        int multiMovementCount = 0;
        int hiResCount = 0;
        int[] formCounts = new int[ClassicalMeta.FORM_ORDER.length];
        for (ClassicalMeta.WorkEntry w : cat.works) {
            boolean matchesForm = workFormFilter.isEmpty() || workFormFilter.equals(ClassicalMeta.classifyWorkForm(w.title));
            boolean isHr = ClassicalMeta.isHiResWork(w);
            if (matchesForm) {
                if (w.performances.size() > 1) multiEditionCount++;
                if (!w.performances.isEmpty() && w.performances.get(0).tracks.size() > 1) multiMovementCount++;
                if (isHr) hiResCount++;
            }
            if (!workHiResOnly || isHr) {
                String f = ClassicalMeta.classifyWorkForm(w.title);
                for (int fi = 0; fi < ClassicalMeta.FORM_ORDER.length; fi++) {
                    if (ClassicalMeta.FORM_ORDER[fi].equals(f)) {
                        formCounts[fi]++;
                        break;
                    }
                }
            }
        }

        // Row 1: Work Form Focus bar
        List<String> fLabels = new ArrayList<>();
        List<String> fVals = new ArrayList<>();
        fLabels.add("全部体裁 " + cat.works.size());
        fVals.add("");
        for (int fi = 0; fi < ClassicalMeta.FORM_ORDER.length; fi++) {
            if (formCounts[fi] > 0) {
                fLabels.add(ClassicalMeta.FORM_ORDER[fi] + " " + formCounts[fi]);
                fVals.add(ClassicalMeta.FORM_ORDER[fi]);
            }
        }
        if (!workFormFilter.isEmpty() && !fVals.contains(workFormFilter)) workFormFilter = "";
        if (fLabels.size() > 1) {
            ui.content.addView(filterChipBar(fLabels, fVals, workFormFilter, chosen -> {
                workFormFilter = chosen;
                ui.render();
            }));
        }

        // Row 2: Edition / Movement / Hi-Res filter bar
        List<String> labels = new ArrayList<>();
        List<String> vals = new ArrayList<>();
        labels.add("全部");
        vals.add("all");
        if (multiEditionCount > 0) {
            labels.add("多版本对比 " + multiEditionCount);
            vals.add("multi");
        }
        if (multiMovementCount > 0) {
            labels.add("多乐章 " + multiMovementCount);
            vals.add("mov");
        }
        if (hiResCount > 0) {
            labels.add("Hi-Res " + hiResCount);
            vals.add("hires");
        }
        if (workFilter == WORK_FILTER_MULTI_EDITION && multiEditionCount == 0) workFilter = WORK_FILTER_ALL;
        if (workFilter == WORK_FILTER_MULTI_MOVEMENT && multiMovementCount == 0) workFilter = WORK_FILTER_ALL;
        if (workHiResOnly && hiResCount == 0) workHiResOnly = false;
        String activeKey = workHiResOnly ? "hires"
                : (workFilter == WORK_FILTER_MULTI_EDITION ? "multi"
                : (workFilter == WORK_FILTER_MULTI_MOVEMENT ? "mov" : "all"));

        if (labels.size() > 1) {
            ui.content.addView(filterChipBar(labels, vals, activeKey, chosen -> {
                workHiResOnly = "hires".equals(chosen);
                workFilter = "multi".equals(chosen) ? WORK_FILTER_MULTI_EDITION
                        : ("mov".equals(chosen) ? WORK_FILTER_MULTI_MOVEMENT : WORK_FILTER_ALL);
                ui.render();
            }));
        }

        List<ClassicalMeta.WorkEntry> filtered = new ArrayList<>();
        for (ClassicalMeta.WorkEntry w : cat.works) {
            if (!workFormFilter.isEmpty() && !workFormFilter.equals(ClassicalMeta.classifyWorkForm(w.title))) continue;
            if (workHiResOnly && !ClassicalMeta.isHiResWork(w)) continue;
            if (workFilter == WORK_FILTER_MULTI_EDITION && w.performances.size() <= 1) continue;
            if (workFilter == WORK_FILTER_MULTI_MOVEMENT
                    && (w.performances.isEmpty() || w.performances.get(0).tracks.size() <= 1)) continue;
            filtered.add(w);
        }
        if (filtered.isEmpty()) {
            ui.empty("当前筛选条件下暂无古典作品", "");
            return;
        }
        renderWorksList(filtered, true);
    }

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
        row.setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10));
        row.setBackground(surfaceCardBg(14));
        if (ListeningRoomColors.isLight()) row.setElevation(ui.dp(1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = ui.dp(6);
        row.setLayoutParams(lp);

        // Crisp 54dp framed cover
        ImageView cover = ui.art(54);
        cover.setBackground(ui.shapeWithStroke(RAISED, BORDER, 1, 10));
        cover.setClipToOutline(true);
        if (work.sample() != null) ui.artwork.load(cover, work.sample(), 200);
        row.addView(cover);

        LinearLayout info = ui.column();
        info.setPadding(ui.dp(11), 0, ui.dp(8), 0);

        String catCode = ClassicalMeta.extractCatalogueCode(work.title);
        String formBadge = ClassicalMeta.classifyWorkForm(work.title);
        boolean hasComposer = showComposer && !work.composer.isEmpty() && !"其他古典作品".equals(work.composer);
        if (hasComposer || !catCode.isEmpty() || !formBadge.isEmpty()) {
            LinearLayout eyebrowRow = ui.row();
            eyebrowRow.setGravity(Gravity.CENTER_VERTICAL);
            if (hasComposer) {
                ClassicalMeta.ComposerProfile prof = ClassicalMeta.composerProfile(work.composerKey, work.composer);
                String compLabel = prof.secondaryName.isEmpty() ? prof.primaryName
                        : (prof.primaryName + " · " + prof.secondaryName);
                TextView comp = ui.single(compLabel, 11, GOLD, true);
                eyebrowRow.addView(comp, new LinearLayout.LayoutParams(0, -2, 1));
            }
            if (!formBadge.isEmpty()) {
                TextView fPill = microBadge(formBadge, MUTED, RAISED, BORDER);
                LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(-2, -2);
                if (hasComposer) fLp.leftMargin = ui.dp(5);
                eyebrowRow.addView(fPill, fLp);
            }
            if (!catCode.isEmpty()) {
                TextView codePill = microBadge(catCode, GOLD, ACCENT_TINT, ACCENT_BORDER);
                codePill.setFontFeatureSettings("tnum");
                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(-2, -2);
                if (hasComposer || !formBadge.isEmpty()) cLp.leftMargin = ui.dp(5);
                eyebrowRow.addView(codePill, cLp);
            }
            info.addView(eyebrowRow);
        }

        TextView title = ui.text(work.title, 14, INK, true);
        title.setTextSize(14.5f);
        title.setTypeface(SERIF_BOLD);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setLineSpacing(ui.dp(1), 1.05f);
        if (hasComposer || !catCode.isEmpty()) title.setPadding(0, ui.dp(2), 0, 0);
        info.addView(title);

        LinearLayout subRow = ui.row();
        subRow.setGravity(Gravity.CENTER_VERTICAL);
        subRow.setPadding(0, ui.dp(4), 0, 0);

        if (work.performances.size() > 1) {
            TextView badge = microBadge(work.performances.size() + " 版对比", GOLD, SELECTED_SURFACE, GOLD);
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-2, -2);
            bLp.rightMargin = ui.dp(6);
            subRow.addView(badge, bLp);
        }

        ClassicalMeta.PerformanceEntry primary = work.performances.get(0);
        int movCount = primary.tracks.size();
        StringBuilder meta = new StringBuilder();
        meta.append(movCount > 1 ? (movCount + " 乐章") : "单乐章");
        String durLabel = ClassicalMeta.durationRangeLabel(work.performances);
        if (!durLabel.isEmpty()) meta.append(" · ").append(durLabel);
        if (work.performances.size() == 1 && !primary.performerLine.isEmpty()) {
            meta.append(" · ").append(primary.performerLine);
        }
        TextView detail = ui.single(meta.toString(), 11, MUTED, false);
        detail.setFontFeatureSettings("tnum");
        subRow.addView(detail, new LinearLayout.LayoutParams(0, -2, 1));
        info.addView(subRow);

        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        row.setOnClickListener(v -> {
            workKey = work.key;
            ui.render();
        });

        // Sleek circular tonal quick-play button
        FrameLayout playBtn = new FrameLayout(ui);
        playBtn.setBackground(ui.shapeWithStroke(
                ListeningRoomColors.isLight() ? SELECTED_SURFACE : RAISED, ACCENT_BORDER, 1, 18));
        ImageView playIcon = new ImageView(ui);
        playIcon.setImageDrawable(new PlayerIcon("play", GOLD, ui.dp(14)));
        FrameLayout.LayoutParams piLp = new FrameLayout.LayoutParams(ui.dp(14), ui.dp(14), Gravity.CENTER);
        piLp.leftMargin = ui.dp(1);
        playBtn.addView(playIcon, piLp);
        playBtn.setContentDescription("播放整部作品 " + work.title);
        playBtn.setOnClickListener(v -> {
            List<TidalClient.Track> toPlay = work.primaryTracks();
            ui.catalogueScreens.playList(toPlay, 0, false);
            ui.toast("整曲连播 · " + work.title);
        });
        row.addView(playBtn, new LinearLayout.LayoutParams(ui.dp(36), ui.dp(36)));
        return row;
    }

    // ───────────── Work Detail & Multi-Recording Comparison Studio (Roon Core Experience) ─────────────

    private void renderWorkDetail(ClassicalMeta.WorkEntry work) {
        ClassicalMeta.ComposerProfile compProf = ClassicalMeta.composerProfile(work.composerKey, work.composer);
        String catCode = ClassicalMeta.extractCatalogueCode(work.title);
        int versions = work.performances.size();
        int movs = work.performances.isEmpty() ? 0 : work.performances.get(0).tracks.size();
        String durRange = ClassicalMeta.durationRangeLabel(work.performances);

        // Concert Program Work Hero Card
        LinearLayout banner = ui.column();
        banner.setPadding(ui.dp(15), ui.dp(14), ui.dp(15), ui.dp(14));
        banner.setBackground(editorialHeroBg(16));
        if (ListeningRoomColors.isLight()) banner.setElevation(ui.dp(1));

        LinearLayout eyebrowRow = ui.row();
        eyebrowRow.setGravity(Gravity.CENTER_VERTICAL);
        if (!work.composer.isEmpty()) {
            boolean clickableComposer = !"other_classical".equals(work.composerKey);
            String compText = (clickableComposer ? "← " : "") + compProf.primaryName
                    + (compProf.era.isEmpty() ? "" : " · " + compProf.era);
            TextView compPill = microBadge(compText, GOLD, SELECTED_SURFACE, ACCENT_BORDER);
            compPill.setTextSize(10.5f);
            compPill.setPadding(ui.dp(8), ui.dp(3), ui.dp(8), ui.dp(3));
            if (clickableComposer) {
                compPill.setOnClickListener(v -> {
                    workKey = null;
                    composerKey = work.composerKey;
                    ui.render();
                });
            }
            eyebrowRow.addView(compPill, new LinearLayout.LayoutParams(-2, -2));
        }
        eyebrowRow.addView(new View(ui), new LinearLayout.LayoutParams(0, 1, 1));
        if (!catCode.isEmpty()) {
            TextView codePill = microBadge(catCode, GOLD, ACCENT_TINT, ACCENT_BORDER);
            codePill.setTextSize(10.5f);
            codePill.setFontFeatureSettings("tnum");
            codePill.setPadding(ui.dp(8), ui.dp(3), ui.dp(8), ui.dp(3));
            eyebrowRow.addView(codePill, new LinearLayout.LayoutParams(-2, -2));
        }
        banner.addView(eyebrowRow);

        TextView titleView = ui.text(work.title, 19, INK, true);
        titleView.setTypeface(SERIF_BOLD);
        titleView.setLineSpacing(ui.dp(2), 1.08f);
        titleView.setPadding(0, ui.dp(10), 0, ui.dp(8));
        ui.longPressToCopy(titleView, "作品名", () -> work.title);
        banner.addView(titleView);

        StringBuilder summary = new StringBuilder();
        summary.append("馆藏 ").append(versions).append(" 个演绎版本");
        if (movs > 1) summary.append(" · ").append(movs).append(" 乐章");
        if (!durRange.isEmpty()) summary.append(" · ").append(durRange);
        TextView sumView = ui.text(summary.toString(), 12, MUTED, false);
        sumView.setFontFeatureSettings("tnum");
        banner.addView(sumView);
        ui.content.addView(banner);

        // AI Chinese Work & Multi-Edition Guide Card
        renderAiWorkGuideCard(work);

        // Quick horizontal A/B comparison strip when multiple editions exist
        if (versions > 1) {
            ui.section("演绎版本横向对比（" + versions + "）");
            HorizontalScrollView abScroll = new HorizontalScrollView(ui);
            abScroll.setHorizontalScrollBarEnabled(false);
            LinearLayout abRow = ui.row();
            abRow.setGravity(Gravity.CENTER_VERTICAL);
            for (int v = 0; v < work.performances.size(); v++) {
                int edIdx = v + 1;
                ClassicalMeta.PerformanceEntry perf = work.performances.get(v);
                boolean active = isEditionPlaying(perf);
                String chipLabel = (active ? "● " : "") + edIdx + " · " + ClassicalMeta.shortPerformerLabel(perf, edIdx);
                TextView chip = filterChip(chipLabel, active, () -> switchEditionAB(work, perf, edIdx));
                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(-2, -2);
                cLp.rightMargin = ui.dp(6);
                abRow.addView(chip, cLp);
            }
            abScroll.addView(abRow);
            LinearLayout.LayoutParams abLp = new LinearLayout.LayoutParams(-1, -2);
            abLp.bottomMargin = ui.dp(10);
            ui.content.addView(abScroll, abLp);
        } else {
            ui.section("录音演绎与乐章结构");
        }

        for (int v = 0; v < work.performances.size(); v++) {
            ClassicalMeta.PerformanceEntry perf = work.performances.get(v);
            ui.content.addView(performanceCard(work, perf, v + 1, versions > 1));
        }
    }

    private boolean isEditionPlaying(ClassicalMeta.PerformanceEntry perf) {
        if (ui.playback == null || perf == null) return false;
        TidalClient.Track cur = ui.playback.current();
        if (cur == null) return false;
        for (TidalClient.Track t : perf.tracks) {
            if (t.id == cur.id) return true;
        }
        return false;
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
        ui.render();
    }

    private LinearLayout performanceCard(ClassicalMeta.WorkEntry work, ClassicalMeta.PerformanceEntry perf,
                                         int editionIndex, boolean multiEdition) {
        boolean playingThis = isEditionPlaying(perf);

        LinearLayout card = ui.column();
        card.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(10));
        card.setBackground(playingThis
                ? ui.shapeWithStroke(SURFACE, GOLD, ui.dp(1) + 1, 14)
                : surfaceCardBg(14));
        if (ListeningRoomColors.isLight()) card.setElevation(ui.dp(playingThis ? 2 : 1));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.bottomMargin = ui.dp(10);
        card.setLayoutParams(cardLp);

        // Top header of this recording edition
        LinearLayout head = ui.row();
        head.setGravity(Gravity.CENTER_VERTICAL);

        TidalClient.Track sample = perf.sample();
        ImageView art = ui.art(68);
        art.setBackground(ui.shapeWithStroke(RAISED, BORDER, 1, 10));
        art.setClipToOutline(true);
        if (sample != null) {
            ui.artwork.load(art, sample, 260);
            art.setOnClickListener(v -> ui.zoomCover(art, large -> ui.artwork.load(large, sample, 1280)));
        }
        head.addView(art);

        LinearLayout meta = ui.column();
        meta.setPadding(ui.dp(12), 0, ui.dp(2), 0);

        // Edition number + live playing indicator
        if (multiEdition || playingThis) {
            LinearLayout topTags = ui.row();
            topTags.setGravity(Gravity.CENTER_VERTICAL);
            if (multiEdition) {
                TextView edTag = microBadge(String.format(Locale.ROOT, "版本 %02d", editionIndex),
                        GOLD, SELECTED_SURFACE, ACCENT_BORDER);
                edTag.setFontFeatureSettings("tnum");
                LinearLayout.LayoutParams etLp = new LinearLayout.LayoutParams(-2, -2);
                etLp.rightMargin = ui.dp(6);
                topTags.addView(edTag, etLp);
            }
            if (playingThis) {
                TextView liveTag = microBadge("● 正在演绎", ON_ACCENT, GOLD, GOLD);
                topTags.addView(liveTag, new LinearLayout.LayoutParams(-2, -2));
            }
            LinearLayout.LayoutParams ttLp = new LinearLayout.LayoutParams(-1, -2);
            ttLp.bottomMargin = ui.dp(3);
            meta.addView(topTags, ttLp);
        }

        String headline = perf.performerLine.isEmpty() ? (perf.album.isEmpty() ? "未知演绎" : perf.album) : perf.performerLine;
        TextView perfTitle = ui.text(headline, 14, INK, true);
        perfTitle.setTextSize(14.5f);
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
            bView.setPadding(ui.dp(5), ui.dp(1), ui.dp(5), ui.dp(1));
            bView.setBackground(ui.shapeWithStroke(badge.bgColor, badge.borderColor, 1, 4));
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-2, -2);
            bLp.rightMargin = ui.dp(6);
            badges.addView(bView, bLp);
        }
        String durText = perf.tracks.size() + " 乐章"
                + (perf.totalDurationSeconds > 0 ? " · " + UiKit.formatTime(perf.totalDurationSeconds * 1000) : "");
        TextView durView = ui.single(durText, 11, MUTED, false);
        durView.setFontFeatureSettings("tnum");
        badges.addView(durView);
        meta.addView(badges);

        head.addView(meta, new LinearLayout.LayoutParams(0, -2, 1));
        card.addView(head);

        // Compact sleek action bar
        LinearLayout actionRow = ui.row();
        actionRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(-1, -2);
        arLp.topMargin = ui.dp(10);
        arLp.bottomMargin = ui.dp(8);
        actionRow.setLayoutParams(arLp);

        actionRow.addView(compactActionPill("整曲连播", "play", true, () -> {
            ui.catalogueScreens.playList(perf.tracks, 0, false);
            ui.toast("开始播放 · " + work.title);
        }));
        if (multiEdition) {
            View g1 = new View(ui);
            actionRow.addView(g1, new LinearLayout.LayoutParams(ui.dp(6), 1));
            actionRow.addView(compactActionPill("A/B 瞬切", "shuffle", false, () -> switchEditionAB(work, perf, editionIndex)));
        }
        View g2 = new View(ui);
        actionRow.addView(g2, new LinearLayout.LayoutParams(ui.dp(6), 1));
        actionRow.addView(compactActionPill("原专辑", "library", false, () -> {
            if (sample != null) {
                LocalLibrary.LocalGroup albumGroup = LocalLibrary.groupFor(sample, 1);
                resetDetail();
                ui.localTab = 1;
                ui.localPlaylist = null;
                ui.localSmart = null;
                ui.localGroup = albumGroup;
                ui.openLocalDetail();
            }
        }));
        card.addView(actionRow);

        // Subtle divider before movements
        View sep = new View(ui);
        sep.setBackgroundColor(BORDER);
        LinearLayout.LayoutParams sepLp = new LinearLayout.LayoutParams(-1, 1);
        sepLp.bottomMargin = ui.dp(4);
        card.addView(sep, sepLp);

        // Smart foldable movement list for long multi-edition works
        String edKey = work.key + "|" + perf.key;
        boolean canFold = multiEdition && perf.tracks.size() > FOLD_MOVEMENT_THRESHOLD;
        boolean initiallyExpanded = !canFold || playingThis || expandedEditions.contains(edKey);
        int visibleLimit = initiallyExpanded ? perf.tracks.size() : FOLD_MOVEMENT_PREVIEW;

        for (int i = 0; i < visibleLimit; i++) {
            int idx = i;
            TidalClient.Track mt = perf.tracks.get(i);
            String movLabel = perf.movementLabels.get(i);
            card.addView(movementRow(mt, idx + 1, movLabel, "", () -> ui.catalogueScreens.playTrackInList(perf.tracks, idx)));
        }

        if (canFold) {
            LinearLayout overflow = ui.column();
            overflow.setVisibility(initiallyExpanded ? View.VISIBLE : View.GONE);
            for (int i = FOLD_MOVEMENT_PREVIEW; i < perf.tracks.size(); i++) {
                int idx = i;
                TidalClient.Track mt = perf.tracks.get(i);
                String movLabel = perf.movementLabels.get(i);
                overflow.addView(movementRow(mt, idx + 1, movLabel, "", () -> ui.catalogueScreens.playTrackInList(perf.tracks, idx)));
            }
            if (!initiallyExpanded) card.addView(overflow);

            int remaining = perf.tracks.size() - FOLD_MOVEMENT_PREVIEW;
            TextView toggle = ui.single(
                    initiallyExpanded ? "收起部分乐章 ▴" : ("展开其余 " + remaining + " 个乐章（共 " + perf.tracks.size() + "） ▾"),
                    11, GOLD, true);
            toggle.setGravity(Gravity.CENTER);
            toggle.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(6));
            toggle.setBackground(ui.shape(ListeningRoomColors.isLight() ? SELECTED_SURFACE : RAISED, 8));
            LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(-1, -2);
            tLp.topMargin = ui.dp(4);
            toggle.setLayoutParams(tLp);
            toggle.setOnClickListener(v -> {
                if (expandedEditions.contains(edKey)) {
                    expandedEditions.remove(edKey);
                    ui.render();
                } else {
                    expandedEditions.add(edKey);
                    if (overflow.getParent() == card) {
                        overflow.setVisibility(View.VISIBLE);
                        toggle.setText("收起部分乐章 ▴");
                    } else {
                        ui.render();
                    }
                }
            });
            card.addView(toggle);
        }
        return card;
    }

    private void renderAiWorkGuideCard(ClassicalMeta.WorkEntry work) {
        String cacheKey = AiNotes.cacheKey("classical-work", work.composer, work.title + "|" + work.performances.size());
        String cached = AiNotes.read(ui, cacheKey);
        if (cached == null && !AiProxy.available(ui)) return;

        LinearLayout outer = ui.row();
        outer.setBackground(ui.shapeWithStroke(ACCENT_TINT, ACCENT_BORDER, 1, 14));
        outer.setClipToOutline(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = ui.dp(8);
        outer.setLayoutParams(lp);

        // Left champagne-gold editorial accent stripe
        View bar = new View(ui);
        bar.setBackgroundColor(GOLD);
        outer.addView(bar, new LinearLayout.LayoutParams(ui.dp(3), -1));

        LinearLayout card = ui.column();
        card.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(11));

        LinearLayout top = ui.row();
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading = ui.single("✨ AI 古典导聆 · 作品与版本看点", 12, GOLD, true);
        top.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));

        TextView body = ui.text(cached != null ? cached : "点击解读这部作品的聆听亮点，以及你馆藏版本的演绎风格差异。",
                13, cached != null ? INK : MUTED, false);
        body.setLineSpacing(ui.dp(4), 1f);
        body.setPadding(0, ui.dp(6), 0, 0);
        body.setTextIsSelectable(true);

        Button trigger = ui.action(cached == null ? "生成导读" : "重新解读", "生成古典作品与版本导读", null);
        trigger.setTextSize(11);
        trigger.setTextColor(GOLD);
        trigger.setBackground(ui.shapeWithStroke(SURFACE, ACCENT_BORDER, 1, 12));
        trigger.setMinHeight(ui.dp(30));
        trigger.setMinimumHeight(ui.dp(30));
        trigger.setPadding(ui.dp(10), 0, ui.dp(10), 0);
        trigger.setOnClickListener(v -> generateWorkGuide(work, cacheKey, body, trigger));
        top.addView(trigger);

        card.addView(top);
        card.addView(body);
        outer.addView(card, new LinearLayout.LayoutParams(0, -2, 1));
        ui.content.addView(outer);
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
                if (success) trigger.setText("重新解读");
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
        int condCount = 0, ensCount = 0, soloCount = 0;
        for (ClassicalMeta.PerformerEntry p : cat.performers) {
            if ("指挥".equals(p.role)) condCount++;
            else if ("乐团".equals(p.role)) ensCount++;
            else soloCount++;
        }

        List<String> labels = new ArrayList<>();
        List<String> vals = new ArrayList<>();
        labels.add("全部 " + cat.performers.size());
        vals.add("");
        if (condCount > 0) { labels.add("指挥 " + condCount); vals.add("指挥"); }
        if (ensCount > 0) { labels.add("乐团 " + ensCount); vals.add("乐团"); }
        if (soloCount > 0) { labels.add("独奏/演绎 " + soloCount); vals.add("演绎"); }
        if (!performerRoleFilter.isEmpty() && !vals.contains(performerRoleFilter)) performerRoleFilter = "";

        if (labels.size() > 1) {
            ui.content.addView(filterChipBar(labels, vals, performerRoleFilter, chosen -> {
                performerRoleFilter = chosen;
                ui.render();
            }));
        }

        List<ClassicalMeta.PerformerEntry> shown = new ArrayList<>();
        for (ClassicalMeta.PerformerEntry p : cat.performers) {
            if (performerRoleFilter.isEmpty() || performerRoleFilter.equals(p.role)) shown.add(p);
        }
        ui.catalogueScreens.showGrowing(shown.size(), (from, to) -> {
            for (int i = from; i < to; i++) {
                ui.content.addView(performerCard(shown.get(i)));
            }
        });
    }

    private LinearLayout performerCard(ClassicalMeta.PerformerEntry perf) {
        LinearLayout row = ui.row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.dp(10), ui.dp(9), ui.dp(10), ui.dp(9));
        row.setBackground(surfaceCardBg(14));
        if (ListeningRoomColors.isLight()) row.setElevation(ui.dp(1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = ui.dp(6);
        row.setLayoutParams(lp);

        row.addView(framedPortrait(perf.sample(), 48, 180));

        LinearLayout info = ui.column();
        info.setPadding(ui.dp(11), 0, ui.dp(6), 0);

        LinearLayout titleRow = ui.row();
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        if (perf.role != null && !perf.role.isEmpty()) {
            boolean isConductor = "指挥".equals(perf.role);
            TextView role = microBadge(perf.role,
                    isConductor ? GOLD : INK,
                    isConductor ? SELECTED_SURFACE : RAISED,
                    isConductor ? ACCENT_BORDER : BORDER);
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(-2, -2);
            rLp.rightMargin = ui.dp(6);
            titleRow.addView(role, rLp);
        }
        TextView name = ui.single(perf.name, 14, INK, true);
        name.setTextSize(14.5f);
        titleRow.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
        info.addView(titleRow);

        TextView sub = ui.single(perf.works.size() + " 部作品 · " + perf.tracks.size() + " 首乐章/曲目", 11, MUTED, false);
        sub.setFontFeatureSettings("tnum");
        sub.setPadding(0, ui.dp(3), 0, 0);
        info.addView(sub);

        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        ImageView arrow = new ImageView(ui);
        arrow.setImageDrawable(new PlayerIcon("forward", MUTED, ui.dp(15)));
        row.addView(arrow, new LinearLayout.LayoutParams(ui.dp(22), ui.dp(22)));
        row.setOnClickListener(v -> {
            performerKey = perf.key;
            ui.render();
        });
        return row;
    }

    private void renderPerformerDetail(ClassicalMeta.PerformerEntry perf) {
        LinearLayout hero = ui.column();
        hero.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14));
        hero.setBackground(editorialHeroBg(16));
        if (ListeningRoomColors.isLight()) hero.setElevation(ui.dp(1));
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(-1, -2);
        hLp.bottomMargin = ui.dp(10);
        hero.setLayoutParams(hLp);

        LinearLayout top = ui.row();
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(framedPortrait(perf.sample(), 68, 260));

        LinearLayout info = ui.column();
        info.setPadding(ui.dp(14), 0, 0, 0);
        info.addView(microBadge(perf.role, GOLD, SELECTED_SURFACE, ACCENT_BORDER), new LinearLayout.LayoutParams(-2, -2));
        TextView name = ui.text(perf.name, 18, INK, true);
        name.setTypeface(SERIF_BOLD);
        name.setPadding(0, ui.dp(5), 0, ui.dp(2));
        info.addView(name);
        TextView stats = ui.single("参演 " + perf.works.size() + " 部作品 · " + perf.tracks.size() + " 首乐章", 12, MUTED, false);
        stats.setFontFeatureSettings("tnum");
        info.addView(stats);
        top.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        hero.addView(top);

        LinearLayout btns = ui.row();
        btns.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(-1, -2);
        btnLp.topMargin = ui.dp(12);
        btns.setLayoutParams(btnLp);

        LinearLayout playBtn = heroActionButton("播放全部演绎", "play", true, () -> playAllWorks(perf.tracks, false));
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(0, ui.dp(40), 1);
        pLp.rightMargin = ui.dp(6);
        btns.addView(playBtn, pLp);

        LinearLayout shufBtn = heroActionButton("按作品随机", "shuffle", false, () -> playAllWorks(perf.tracks, true));
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, ui.dp(40), 1);
        sLp.leftMargin = ui.dp(6);
        btns.addView(shufBtn, sLp);
        hero.addView(btns);

        ui.content.addView(hero);

        ui.section("参演作品");
        renderWorksList(perf.works, true);
    }

    // ───────────── Sub-Tab 3: Classical Albums ─────────────

    private void renderClassicalAlbums(ClassicalMeta.Catalogue cat) {
        List<AlbumViews.Item> items = new ArrayList<>(cat.albums.size());
        for (LocalLibrary.LocalGroup group : cat.albums) {
            items.add(ui.localScreens.albumItem(group));
        }
        // Keep the view-mode switcher neatly left-grouped next to the count so the floating AI button never overlaps it
        LinearLayout top = ui.row();
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(ui.dp(2), 0, ui.dp(2), ui.dp(8));

        TextView count = ui.single("共 " + items.size() + " 张古典专辑", 12, MUTED, false);
        count.setFontFeatureSettings("tnum");
        top.addView(count);

        Button switcher = ui.albumViews.switcher();
        switcher.setTextColor(GOLD);
        switcher.setTextSize(11);
        switcher.setBackground(ui.shapeWithStroke(SURFACE, ACCENT_BORDER, 1, 14));
        switcher.setPadding(ui.dp(10), 0, ui.dp(10), 0);
        switcher.setMinHeight(ui.dp(30));
        switcher.setMinimumHeight(ui.dp(30));
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(-2, ui.dp(30));
        swLp.leftMargin = ui.dp(10);
        top.addView(switcher, swLp);

        ui.content.addView(top);
        ui.albumViews.show("classical-albums", items);
    }

    // ───────────── Unified Album Work-Booklet Renderer & Shared Movement Row ─────────────

    LinearLayout movementRow(TidalClient.Track track, int num, String cleanTitle, String subArtist, Runnable play) {
        return movementRow(track, num, cleanTitle, subArtist, false, play);
    }

    private LinearLayout movementRow(TidalClient.Track track, int num, String cleanTitle, String subArtist,
                                     boolean insideCard, Runnable play) {
        boolean isCurrent = ui.playback != null && ui.playback.current() != null && ui.playback.current().id == track.id;

        LinearLayout row = ui.row();
        row.setTag(track.id);
        row.setGravity(Gravity.CENTER_VERTICAL);
        if (insideCard) {
            row.setPadding(ui.dp(10), ui.dp(6), ui.dp(4), ui.dp(6));
            if (isCurrent) row.setBackgroundColor(SELECTED_SURFACE);
        } else {
            row.setPadding(ui.dp(8), ui.dp(5), ui.dp(4), ui.dp(5));
            row.setBackground(isCurrent
                    ? ui.shapeWithStroke(SELECTED_SURFACE, ACCENT_BORDER, 1, 10)
                    : ui.shape(ListeningRoomColors.isLight() ? BG : RAISED, 10));
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        row.setMinimumHeight(ui.dp(46));
        if (!insideCard) lp.bottomMargin = ui.dp(3);
        row.setLayoutParams(lp);

        boolean startsWithRoman = cleanTitle != null
                && cleanTitle.trim().matches("(?i)^[IVXLCDM]{1,6}(?:[.、:：\\s].*|[.、]?)$");
        String indexText = isCurrent ? "▶"
                : (startsWithRoman ? String.format(Locale.ROOT, "%02d", num) : ClassicalMeta.romanMovement(num));
        TextView numView = ui.single(indexText, 11, isCurrent ? GOLD : MUTED, isCurrent || (!startsWithRoman && num <= 20));
        if (!isCurrent && !startsWithRoman) numView.setTypeface(Typeface.SERIF, Typeface.NORMAL);
        else numView.setFontFeatureSettings("tnum");
        numView.setGravity(Gravity.CENTER);
        row.addView(numView, new LinearLayout.LayoutParams(ui.dp(30), -2));

        LinearLayout info = ui.column();
        info.setPadding(ui.dp(4), 0, ui.dp(6), 0);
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
            TextView durView = ui.single(UiKit.formatTime(dur * 1000), 11, isCurrent ? GOLD : MUTED, false);
            durView.setFontFeatureSettings("tnum");
            durView.setPadding(0, 0, ui.dp(4), 0);
            row.addView(durView);
        }
        row.addView(ui.iconButton("more", "更多 " + track.title, () -> ui.catalogueScreens.trackMenu(track, false)),
                new LinearLayout.LayoutParams(ui.dp(38), ui.dp(38)));
        return row;
    }

    /**
     * Renders an album's tracks grouped by Disc (with Disc Subtitle) and unified Classical Work Booklet cards!
     * Returns true when classical work blocks were rendered; false to fall back to flat track list.
     */
    boolean renderAlbumWithWorks(List<TidalClient.Track> tracks) {
        List<ClassicalMeta.WorkBlock> blocks = ClassicalMeta.groupAlbumByWork(tracks);
        if (blocks.isEmpty()) return false;

        int lastDisc = -1;
        for (ClassicalMeta.WorkBlock block : blocks) {
            if (block.disc > 0 && block.disc != lastDisc) {
                lastDisc = block.disc;
                ui.content.addView(discDivider(block.disc, block.discSubtitle));
            }

            if (block.tracks.size() > 1 || block.groupedWork) {
                // Unified Work Booklet Card
                LinearLayout booklet = ui.column();
                booklet.setBackground(surfaceCardBg(14));
                booklet.setClipToOutline(true);
                if (ListeningRoomColors.isLight()) booklet.setElevation(ui.dp(1));
                LinearLayout.LayoutParams bkLp = new LinearLayout.LayoutParams(-1, -2);
                bkLp.topMargin = ui.dp(6);
                bkLp.bottomMargin = ui.dp(8);
                booklet.setLayoutParams(bkLp);

                // Tinted Work Header Band with gold left accent bar
                LinearLayout headWrap = ui.row();
                headWrap.setBackgroundColor(ListeningRoomColors.isLight() ? BG : RAISED);

                View accentBar = new View(ui);
                accentBar.setBackgroundColor(GOLD);
                headWrap.addView(accentBar, new LinearLayout.LayoutParams(ui.dp(3), -1));

                LinearLayout workHead = ui.row();
                workHead.setGravity(Gravity.CENTER_VERTICAL);
                workHead.setPadding(ui.dp(11), ui.dp(10), ui.dp(10), ui.dp(10));

                LinearLayout titleCol = ui.column();
                String catCode = ClassicalMeta.extractCatalogueCode(block.workTitle);
                if (!block.composer.isEmpty() || !catCode.isEmpty()) {
                    LinearLayout ey = ui.row();
                    ey.setGravity(Gravity.CENTER_VERTICAL);
                    if (!block.composer.isEmpty()) {
                        ey.addView(ui.single(block.composer, 10, GOLD, true));
                    }
                    if (!catCode.isEmpty()) {
                        TextView cp = microBadge(catCode, GOLD, ACCENT_TINT, ACCENT_BORDER);
                        cp.setFontFeatureSettings("tnum");
                        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(-2, -2);
                        if (!block.composer.isEmpty()) cLp.leftMargin = ui.dp(6);
                        ey.addView(cp, cLp);
                    }
                    titleCol.addView(ey);
                }

                TextView wTitle = ui.text(block.workTitle, 14, INK, true);
                wTitle.setTextSize(14.5f);
                wTitle.setTypeface(SERIF_BOLD);
                wTitle.setMaxLines(2);
                wTitle.setEllipsize(TextUtils.TruncateAt.END);
                if (!block.composer.isEmpty() || !catCode.isEmpty()) wTitle.setPadding(0, ui.dp(2), 0, 0);
                titleCol.addView(wTitle);

                long workDur = 0;
                for (TidalClient.Track t : block.tracks) workDur += Math.max(0, DownloadTasks.length(t));
                String sub = block.tracks.size() + " 个乐章"
                        + (workDur > 0 ? " · " + UiKit.formatTime(workDur * 1000) : "");
                TextView subView = ui.single(sub, 11, MUTED, false);
                subView.setFontFeatureSettings("tnum");
                subView.setPadding(0, ui.dp(2), 0, 0);
                titleCol.addView(subView);
                workHead.addView(titleCol, new LinearLayout.LayoutParams(0, -2, 1));

                LinearLayout playWork = compactActionPill("播本曲", "play", true, () -> {
                    ui.catalogueScreens.playList(new ArrayList<>(block.tracks), 0, false);
                    ui.toast("整曲连播 · " + block.workTitle);
                });
                LinearLayout.LayoutParams pwLp = new LinearLayout.LayoutParams(-2, ui.dp(32));
                pwLp.leftMargin = ui.dp(8);
                workHead.addView(playWork, pwLp);

                headWrap.addView(workHead, new LinearLayout.LayoutParams(0, -2, 1));
                booklet.addView(headWrap);

                // Hairline-separated movements inside the unified card
                for (int i = 0; i < block.tracks.size(); i++) {
                    View line = new View(ui);
                    line.setBackgroundColor(BORDER);
                    booklet.addView(line, new LinearLayout.LayoutParams(-1, 1));

                    int albumIndex = block.albumIndices.get(i);
                    TidalClient.Track t = block.tracks.get(i);
                    String movTitle = block.displayTitles.get(i);
                    booklet.addView(movementRow(t, i + 1, movTitle, "", true,
                            () -> ui.catalogueScreens.playTrackInList(tracks, albumIndex)));
                }
                ui.content.addView(booklet);
            } else {
                int albumIndex = block.albumIndices.get(0);
                TidalClient.Track t = block.tracks.get(0);
                ui.content.addView(ui.catalogueScreens.albumTrackEntry(t, albumIndex + 1,
                        () -> ui.catalogueScreens.playTrackInList(tracks, albumIndex)));
            }
        }
        return true;
    }

    private LinearLayout discDivider(int disc, String subtitle) {
        LinearLayout row = ui.row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.dp(2), ui.dp(12), ui.dp(2), ui.dp(4));

        TextView discPill = microBadge("DISC " + disc, GOLD, SELECTED_SURFACE, ACCENT_BORDER);
        discPill.setLetterSpacing(0.08f);
        discPill.setTextSize(10f);
        discPill.setPadding(ui.dp(8), ui.dp(2), ui.dp(8), ui.dp(2));
        row.addView(discPill);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = ui.single(subtitle, 12, MUTED, false);
            sub.setPadding(ui.dp(8), 0, ui.dp(8), 0);
            row.addView(sub);
        }

        View line = new View(ui);
        line.setBackgroundColor(BORDER);
        LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(0, 1, 1);
        lLp.leftMargin = ui.dp(8);
        row.addView(line, lLp);
        return row;
    }

    // ───────────── Concert Hall Reusable Visual Primitives ─────────────

    private GradientDrawable editorialHeroBg(int radiusDp) {
        int topColor = ListeningRoomColors.isLight() ? 0xfffdf8ee : 0xff1a1815;
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{topColor, SURFACE});
        bg.setCornerRadius(ui.dp(radiusDp));
        bg.setStroke(1, ListeningRoomColors.isLight() ? ACCENT_BORDER : BORDER);
        return bg;
    }

    private GradientDrawable surfaceCardBg(int radiusDp) {
        return ui.shapeWithStroke(SURFACE, BORDER, 1, radiusDp);
    }

    private FrameLayout framedPortrait(TidalClient.Track coverTrack, int sizeDp, int loadPx) {
        int outerPx = ui.dp(sizeDp + 6);
        int innerPx = ui.dp(sizeDp);
        FrameLayout ring = new FrameLayout(ui);
        ring.setLayoutParams(new LinearLayout.LayoutParams(outerPx, outerPx));
        ring.setBackground(ui.shapeWithStroke(
                ListeningRoomColors.isLight() ? SELECTED_SURFACE : RAISED,
                ACCENT_BORDER, ui.dp(1), (sizeDp + 6) / 2));

        ImageView image = ui.art(sizeDp);
        image.setBackground(ui.shape(RAISED, sizeDp / 2));
        image.setClipToOutline(true);
        if (coverTrack != null) ui.artwork.load(image, coverTrack, loadPx);
        ring.addView(image, new FrameLayout.LayoutParams(innerPx, innerPx, Gravity.CENTER));
        return ring;
    }

    private TextView microBadge(String label, int textColor, int bgColor, int strokeColor) {
        TextView badge = ui.single(label, 9, textColor, true);
        badge.setTextSize(9.5f);
        badge.setPadding(ui.dp(6), ui.dp(2), ui.dp(6), ui.dp(2));
        badge.setBackground(ui.shapeWithStroke(bgColor, strokeColor, 1, 5));
        return badge;
    }

    private View verticalHairline(int heightDp) {
        View line = new View(ui);
        line.setBackgroundColor(BORDER);
        line.setLayoutParams(new LinearLayout.LayoutParams(1, ui.dp(heightDp)));
        return line;
    }

    private LinearLayout compactActionPill(String label, String icon, boolean primary, Runnable onClick) {
        LinearLayout pill = ui.row();
        pill.setGravity(Gravity.CENTER);
        pill.setPadding(ui.dp(10), 0, ui.dp(11), 0);
        pill.setBackground(primary
                ? ui.shape(GOLD, 16)
                : ui.shapeWithStroke(SURFACE, BORDER, 1, 16));
        pill.setLayoutParams(new LinearLayout.LayoutParams(-2, ui.dp(30)));

        ImageView ic = new ImageView(ui);
        ic.setImageDrawable(new PlayerIcon(icon, primary ? ON_ACCENT : GOLD, ui.dp(12)));
        LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(ui.dp(12), ui.dp(12));
        iLp.rightMargin = ui.dp(4);
        pill.addView(ic, iLp);

        TextView tv = ui.single(label, 11, primary ? ON_ACCENT : INK, true);
        pill.addView(tv);
        pill.setOnClickListener(v -> onClick.run());
        return pill;
    }

    private LinearLayout heroActionButton(String label, String icon, boolean primary, Runnable onClick) {
        LinearLayout btn = ui.row();
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(ui.dp(12), 0, ui.dp(12), 0);
        btn.setBackground(primary
                ? ui.shape(GOLD, 12)
                : ui.shapeWithStroke(SURFACE, BORDER, 1, 12));

        ImageView ic = new ImageView(ui);
        ic.setImageDrawable(new PlayerIcon(icon, primary ? ON_ACCENT : GOLD, ui.dp(14)));
        LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(ui.dp(14), ui.dp(14));
        iLp.rightMargin = ui.dp(6);
        btn.addView(ic, iLp);

        btn.addView(ui.single(label, 13, primary ? ON_ACCENT : INK, true));
        btn.setOnClickListener(v -> onClick.run());
        return btn;
    }

    private interface StringChoice {
        void choose(String value);
    }

    private HorizontalScrollView filterChipBar(List<String> labels, List<String> values,
                                               String activeValue, StringChoice onChoose) {
        HorizontalScrollView scroll = new HorizontalScrollView(ui);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = ui.row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 0; i < labels.size(); i++) {
            String val = values.get(i);
            boolean active = val.equals(activeValue);
            TextView chip = filterChip(labels.get(i), active, () -> {
                if (!val.equals(activeValue)) onChoose.choose(val);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.rightMargin = ui.dp(6);
            row.addView(chip, lp);
        }
        scroll.addView(row);
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(-1, -2);
        sLp.bottomMargin = ui.dp(8);
        scroll.setLayoutParams(sLp);
        return scroll;
    }

    private TextView filterChip(String label, boolean active, Runnable onClick) {
        TextView chip = ui.single(label, 11, active ? ON_ACCENT : INK, active);
        chip.setTextSize(11.5f);
        chip.setFontFeatureSettings("tnum");
        chip.setPadding(ui.dp(11), ui.dp(6), ui.dp(11), ui.dp(6));
        chip.setBackground(active
                ? ui.shape(GOLD, 16)
                : ui.shapeWithStroke(SURFACE, BORDER, 1, 16));
        chip.setOnClickListener(v -> onClick.run());
        return chip;
    }
}
