package com.tidalgui.player;

import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.EditText;
import com.tidalgui.player.ClassicalFacets.Field;
import com.tidalgui.player.ClassicalPerformerProfile.Recording;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.media3.common.util.UnstableApi;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
 *   <li>Multi-Version Comparison Studio (Roon Performances style) with paired movement playback, duration comparison and foldable movement lists;</li>
 *   <li>Work-level playback & work-level shuffle (never breaks multi-movement symphonies/concertos);</li>
 *   <li>AI Chinese Work & Recording Edition Guide;</li>
 *   <li>Unified Work Booklet renderer for Classical Albums and Multi-Disc Box Sets.</li>
 * </ul>
 */
@UnstableApi
final class ClassicalScreens {
    static final int CLASSICAL_TAB = 8;
    private static final String[] SUB_TABS = {"作曲家", "作品", "演出者", "专辑"};
    private static final int WORK_FILTER_ALL = 0;
    private static final int WORK_FILTER_MULTI_EDITION = 1;
    private static final int WORK_FILTER_MULTI_MOVEMENT = 2;
    private static final int FOLD_MOVEMENT_THRESHOLD = 6;
    private static final int FOLD_MOVEMENT_PREVIEW = 4;

    private static final Typeface SERIF_BOLD = Typeface.create(Typeface.SERIF, Typeface.BOLD);

    final MainActivity ui;
    private final ClassicalGuideScreens guide;
    private final ClassicalArtistScreens artists;
    private ClassicalRelease.Index releases;
    private Map<Field, Set<String>> filters = Collections.emptyMap();
    private volatile FacetSource facetSource;
    private Future<?> searchTask;
    private int searchGeneration;
    private String selectedEdition;
    int subTab = 0;
    int profileTab;
    String composerKey;
    String performerKey;
    String workKey;

    private String eraFilter = "";
    private int workFilter = WORK_FILTER_ALL;
    private String workFormFilter = "";
    private boolean workHiResOnly = false;
    private String composerFormFilter = "";
    private String performerRoleFilter = "";
    private final Map<String, String> performerGroups = new HashMap<>();
    private final Map<String, Long> performerEditions = new HashMap<>();
    private boolean composerMultiOnly = false;
    private String comparingWorkKey;
    private String completeOnlyKey;
    private ClassicalRoonHelper.EditionSort editionSort = ClassicalRoonHelper.EditionSort.DEFAULT;
    private final String[] comparisonKeys = new String[2];
    private final Map<String, Boolean> expandedEditions = new HashMap<>();
    static final String LOCAL_NOTES_PREFS = "classical_local_notes_v1";
    private static final String LOCAL_NOTES_KEY = "notes_json";
    private final Map<String, ClassicalRoonHelper.RecordingNote> recordingNotes = new ConcurrentHashMap<>();
    private volatile boolean notesLoaded;
    private volatile boolean notesLoading;
    /** -1 = unloaded, 0 = local mode notes loaded, 1 = cloud mode notes loaded. */
    private volatile int notesMode = -1;
    private final Map<String, List<ClassicalRoonHelper.BookletInfo>> bookletCache = new ConcurrentHashMap<>();
    private final Set<String> bookletInFlight = Collections.newSetFromMap(new ConcurrentHashMap<>());

    private volatile ClassicalPerformerProfile cachedPerformer;
    private volatile boolean buildingCatalogue;
    private final Set<String> aiInFlight = new HashSet<>();
    String filterQuery = "";

    ClassicalScreens(MainActivity ui) {
        this.ui = ui;
        guide = new ClassicalGuideScreens(this);
        artists = new ClassicalArtistScreens(ui);
    }

    void openComposer(String key, boolean fromCollection) {
        composerKey = key;
        performerKey = workKey = null;
        composerMultiOnly = false;
        composerFormFilter = "";
        profileTab = fromCollection ? 2 : 0;
    }

    /** Opens the standalone Classical Source (Page.CLASSICAL), completely separate from Local Popular Library. */
    void openClassicalSource() {
        resetDetail();
        clearSearch();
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
            if (!filters.isEmpty()) guide.collection(subTab, true);
            ui.render();
        });

        boolean cloudMode = !PureLocal.on(ui) && MediaServerClient.isActive(ui);
        if (cloudMode) {
            guide.refreshRemoteAsync(false);
            if (notesMode != 1) {
                notesMode = 1;
                notesLoaded = false;
                recordingNotes.clear();
            }
            refreshNotesAsync(false);
        } else {
            ensureLocalNotesLoaded();
        }
        if (cloudMode && !hasSearch()) {
            ui.content.addView(ui.toolbar(
                    ui.secondary("云端歌单", () -> CloudPlaylists.open(ui)),
                    ui.secondary("听感笔记", () -> showNotesHubDialog(cat)),
                    ui.secondary("已下载", () -> new DownloadCenter(ui).savedLibrary(CloudMusicKind.CLASSICAL)),
                    ui.secondary("下载管理", () -> MediaServerClient.showOfflineCacheManager(ui))));
        } else if (!cloudMode && !hasSearch()) {
            ui.content.addView(ui.toolbar(
                    ui.secondary("听感笔记", () -> showNotesHubDialog(cat))));
        }
        if (!cloudMode && ui.localBusy) {
            ui.content.addView(ui.text(ui.localScanProgress.isEmpty() ? "正在扫描音乐…" : ui.localScanProgress, 12, ACCENT, false));
        }
        boolean discover = guide.showSelector(subTab);
        if (!discover && cat.classicalTracks.isEmpty()) {
            if (cloudMode) {
                LinearLayout empty = ui.panel(MediaServerClient.isSyncing() ? "正在同步云端古典音乐馆…" : "云端古典音乐馆暂无曲目",
                        "正在后台自动同步云端古典曲库。");
                if (!MediaServerClient.isSyncing()) {
                    empty.addView(ui.toolbar(
                            ui.withIcon(ui.primary("刷新", () -> MediaServerClient.syncWithUi(ui, true)), "refresh", BG)));
                }
            } else if (MediaServerClient.isCloudAuthorized(ui)) {
                LinearLayout empty = ui.panel("古典音乐馆暂无曲目",
                        "可导入本机目录，或切换到云端古典音乐馆。");
                empty.addView(ui.toolbar(
                        ui.withIcon(ui.primary("导入古典目录", () -> ui.importExport.pickFolder(true)), "folder", BG),
                        ui.secondary("切到云端", () -> MediaServerClient.switchMode(ui, true))));
            } else {
                LinearLayout empty = ui.panel("古典音乐馆暂无曲目",
                        "导入本机古典目录，或登录已获云端授权的播放器账号。");
                empty.addView(ui.toolbar(
                        ui.withIcon(ui.primary("导入古典目录", () -> ui.importExport.pickFolder(true)), "folder", BG)));
            }
            return;
        }

        if (!discover && !hasSearch()) {
            addTransport(cat, null, cat.composers.size() + " 作曲家 · " + cat.works.size() + " 作品 · "
                    + cat.albums.size() + " 专辑");
        }

        String hint = !discover ? "作曲家、作品编号、演出者" : subTab == 0 ? "作曲家、别名或国家" : "作品名、编号或作曲家";
        LinearLayout searchBox = ui.searchField(hint, filterQuery, text -> {}, () -> {
            EditText field = ui.content.findViewWithTag("classical_search_field");
            if (field != null) filterQuery = field.getText().toString().trim();
            ui.render();
        }, () -> {
            filterQuery = "";
            ui.render();
        });
        EditText field = (EditText) searchBox.getTag();
        field.setTag("classical_search_field");
        LinearLayout bar = ui.row();
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(searchBox, new LinearLayout.LayoutParams(0, -2, 1));
        if (!cat.classicalTracks.isEmpty()) {
            Button picker = ui.pill(filters.isEmpty() ? "多维筛选" : "筛选 · " + filters.size(), !filters.isEmpty(),
                    () -> openFilters(library, cat, field));
            picker.setContentDescription("多维筛选");
            LinearLayout.LayoutParams button = new LinearLayout.LayoutParams(-2, ui.dp(44));
            button.leftMargin = ui.dp(6);
            bar.addView(picker, button);
        }
        bar.setPadding(0, 0, 0, ui.dp(6));
        ui.content.addView(bar);

        if (pendingPicker != null && pickerLibrary == library) {
            field.setText(pendingPicker);
            bar.post(() -> {
                if (bar.isAttachedToWindow() && pendingPicker != null) openFilters(library, cat, field);
            });
        }
        if (discover) {
            guide.show(cat, LocalLibrary.normalizeSearchText(filterQuery.trim()));
            return;
        }
        if (hasSearch()) {
            renderFilteredClassical(library, cat);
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

    // Keep immutable selections in the history. A new set is published only on Apply or chip removal.
    static final class BrowseState {
        final Map<Field, Set<String>> filters;
        final String query, edition;
        final int tab;
        final boolean collection;

        BrowseState(ClassicalScreens hall) {
            query = hall.filterQuery;
            filters = hall.filters;
            edition = hall.selectedEdition;
            tab = hall.subTab;
            collection = hall.guide.inCollection(tab);
        }
    }

    BrowseState snapshot() { return new BrowseState(this); }

    void restore(BrowseState state) {
        subTab = state.tab;
        guide.collection(subTab, state.collection);
        filterQuery = state.query;
        filters = state.filters;
        selectedEdition = state.edition;
    }

    void clearSearch() {
        pendingPicker = null;
        pickerLibrary = null;
        filterQuery = "";
        filters = Collections.emptyMap();
    }

    boolean hasSearch() { return !filterQuery.isEmpty() || !filters.isEmpty(); }

    void searchCollection(String query) {
        clearSearch();
        filterQuery = query;
        guide.collection(subTab, true);
    }

    // Index only on the first search or filter request for a particular library revision.
    private static final class FacetSource {
        final LocalLibrary library;
        final long revision;
        final ClassicalMeta.Catalogue catalogue;
        final ClassicalRelease.Index releases;
        final ClassicalGuide.Index guide;
        final ClassicalFacets.ArtistLookup artists;
        private volatile ClassicalFacets ready;

        FacetSource(LocalLibrary library, long revision, ClassicalMeta.Catalogue catalogue,
                    ClassicalRelease.Index releases, ClassicalGuide.Index guide, ClassicalFacets.ArtistLookup artists) {
            this.library = library;
            this.revision = revision;
            this.catalogue = catalogue;
            this.releases = releases;
            this.guide = guide;
            this.artists = artists;
        }

        synchronized ClassicalFacets index() {
            if (ready == null) ready = new ClassicalFacets(catalogue, releases, guide, artists);
            return ready;
        }
    }

    // An incremental sync can redraw the page while the first index is being prepared.
    // Retain the request on that page only, without retaining the previous EditText.
    private String pendingPicker;
    private LocalLibrary pickerLibrary;
    private int pickerTab;
    private java.lang.ref.WeakReference<android.app.Dialog> filterDialog = new java.lang.ref.WeakReference<>(null);

    boolean waitingForContent() { return buildingCatalogue || searchTask != null; }

    void cancelSearchTask() {
        ++searchGeneration;
        if (searchTask != null) searchTask.cancel(true);
        searchTask = null;
        if (ui.page != Page.CLASSICAL || insideDetail() || pickerTab != subTab || pickerLibrary != ui.activeLibrary()) {
            pendingPicker = null;
            pickerLibrary = null;
        }
    }

    void close() {
        cancelSearchTask();
        android.app.Dialog open = filterDialog.get();
        if (open != null) open.dismiss();
    }

    private void openFilters(LocalLibrary library, ClassicalMeta.Catalogue cat, EditText field) {
        FacetSource source = facetSource;
        if (source == null || source.catalogue != cat || source.ready == null) {
            pendingPicker = field.getText().toString().trim();
            pickerLibrary = library;
            pickerTab = subTab;
            if (source == null || source.catalogue != cat) {
                ui.render();
                return;
            }
            if (searchTask == null) loadMatches(library, cat, false);
            return;
        }
        pendingPicker = null;
        pickerLibrary = null;
        android.app.Dialog open = filterDialog.get();
        if (open != null && open.isShowing()) return;
        String query = field.getText().toString().trim();
        android.app.Dialog dialog = ClassicalFilterDialog.show(ui, source.ready, query, filters, choices -> {
            if (ui.page != Page.CLASSICAL || ui.activeLibrary() != library || insideDetail()) return;
            if (source.revision != library.revision()) ui.toast("曲库已更新，正在按最新馆藏重新筛选");
            searchCollection(query);
            filters = choices;
            ui.render();
        });
        filterDialog = new java.lang.ref.WeakReference<>(dialog);
    }

    private void loadMatches(LocalLibrary library, ClassicalMeta.Catalogue cat, boolean renderResults) {
        FacetSource source = facetSource;
        if (source == null || source.catalogue != cat) {
            ui.handler.post(() -> {
                if (!ui.isDestroyed() && ui.page == Page.CLASSICAL) ui.render();
            });
            return;
        }
        LinearLayout destination = ui.content;
        TextView loading = ui.text(source.ready == null ? "正在整理录音与演出信息…" : "正在筛选录音…", 13, MUTED, false);
        loading.setPadding(0, ui.dp(10), 0, ui.dp(10));
        destination.addView(loading, renderResults ? destination.getChildCount() : 0);
        int generation = ++searchGeneration;
        Map<Field, Set<String>> selected = filters;
        String query = filterQuery;
        searchTask = ui.worker.submit(() -> {
            List<Recording> result;
            try {
                ClassicalFacets index = source.index();
                result = renderResults ? index.find(query, selected) : Collections.emptyList();
            } catch (java.util.concurrent.CancellationException ignored) {
                return;
            } catch (RuntimeException failure) {
                android.util.Log.w("Classical", "Failed to prepare recording filters", failure);
                result = null;
            }
            List<Recording> matches = result;
            ui.handler.post(() -> {
                if (generation != searchGeneration || ui.isDestroyed() || ui.isFinishing()) return;
                searchTask = null;
                if (ui.page != Page.CLASSICAL || ui.content != destination || ui.activeLibrary() != library
                        || MediaServerClient.state().leaving) return;
                destination.removeView(loading);
                if (facetSource != source || catalogueIfCached(library) != cat) {
                    ui.render();
                    return;
                }
                if (matches == null) {
                    pendingPicker = null;
                    pickerLibrary = null;
                    ui.toast("录音索引暂不可用，请重试");
                    if (renderResults) destination.addView(ui.secondary("重新筛选", () -> ui.render()));
                    return;
                }
                if (renderResults) showMatches(cat, matches);
                if (pendingPicker != null) {
                    EditText field = destination.findViewWithTag("classical_search_field");
                    if (field != null) openFilters(library, cat, field);
                }
            });
        });
    }

    private void renderFilteredClassical(LocalLibrary library, ClassicalMeta.Catalogue cat) {
        LinearLayout line = ui.row();
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.addView(ui.action("清空", "清除筛选", () -> {
            clearSearch();
            ui.render();
        }));
        HorizontalScrollView scroll = new HorizontalScrollView(ui);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = ui.row();
        for (Map.Entry<Field, Set<String>> entry : filters.entrySet()) {
            Field field = entry.getKey();
            Set<String> values = entry.getValue();
            String label = field.title + " · " + (values.size() == 1 ? values.iterator().next() : values.size() + " 项");
            Button chip = ui.pill(label + "  ×", true, () -> {
                Map<Field, Set<String>> reduced = new EnumMap<>(Field.class);
                reduced.putAll(filters);
                reduced.remove(field);
                filters = reduced;
                ui.render();
            });
            chip.setContentDescription("移除" + field.title + "筛选");
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, ui.dp(38));
            params.rightMargin = ui.dp(6);
            chips.addView(chip, params);
        }
        scroll.addView(chips);
        line.addView(scroll, new LinearLayout.LayoutParams(0, -2, 1));
        if (!filters.isEmpty()) ui.content.addView(line);
        loadMatches(library, cat, true);
    }

    private void addTransport(ClassicalMeta.Catalogue cat, List<Recording> matches, String counts) {
        LinearLayout meta = ui.row();
        meta.setGravity(Gravity.CENTER_VERTICAL);
        meta.setPadding(0, 0, 0, ui.dp(4));
        meta.addView(ui.single(counts, 12, MUTED, false), new LinearLayout.LayoutParams(0, -2, 1));
        String scope = matches == null ? "馆藏作品" : "筛选录音";
        meta.addView(ui.iconButton("play", "顺序播放" + scope, () -> playSelection(cat, matches, false)));
        meta.addView(ui.iconButton("shuffle", "按作品随机播放" + scope, () -> playSelection(cat, matches, true)));
        ui.content.addView(meta);
    }

    private void showMatches(ClassicalMeta.Catalogue cat, List<Recording> matches) {
        if (matches.isEmpty()) {
            ui.empty("未找到匹配的录音", "可移除部分条件，或尝试作曲家、演出者、作品编号（如 Op. 67）。");
            return;
        }
        addTransport(cat, matches, matches.size() + " 个匹配录音");
        Recording first = matches.get(0);
        LinearLayout people = ui.row();
        if (cat.composerByKey.containsKey(first.work.composerKey)) {
            String name = ClassicalMeta.composerProfile(first.work.composerKey, first.work.composer).primaryName;
            people.addView(ui.action(name + "  ›", "查看作曲家 " + name, () -> {
                ui.pushCurrentForBack();
                openComposer(first.work.composerKey, true);
                ui.render();
            }));
        }
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < Math.min(8, matches.size()) && seen.size() < 6; i++) {
            for (ClassicalMeta.PerformerEntry credit : matches.get(i).performance.contributors) {
                if (!seen.add(credit.key)) continue;
                String name = artists.name(credit);
                people.addView(ui.action(name + "  ›", "查看演出者 " + name, () -> openPerformer(credit)));
                if (seen.size() == 6) break;
            }
        }
        if (people.getChildCount() > 0) {
            HorizontalScrollView strip = new HorizontalScrollView(ui);
            strip.setHorizontalScrollBarEnabled(false);
            strip.addView(people);
            ui.content.addView(strip);
        }
        ui.mountRecycler(new RecyclerListKit.EntryAdapter(ui, matches.size(), (idx, out) -> {
            Recording match = matches.get(idx);
            ClassicalMeta.WorkEntry work = match.work;
            ClassicalMeta.PerformanceEntry take = match.performance;
            String release = releases.summary(take);
            String name = ClassicalMeta.composerProfile(work.composerKey, work.composer).primaryName;
            List<String> info = new ArrayList<>();
            if (!take.performerLine.isEmpty()) info.add(take.performerLine);
            if (!release.isEmpty()) info.add(release);
            if (take.rehearsal()) info.add("排练");
            info.add(take.tracks.size() + " 轨");
            if (!take.album.isEmpty() && !info.contains(take.album)) info.add(take.album);
            out.title = name + " · " + work.title;
            out.detail = TextUtils.join(" · ", info);
            out.rowTag = "recording:" + take.sample().id;
            out.artLoader = img -> ui.artwork.load(img, take.sample(), 160);
            out.onClick = () -> openWork(guide.index.display(work), false, guide.index.selectionKey(take));
            out.trailingIcon = "play";
            out.trailingClickable = true;
            out.trailingDesc = "播放 " + work.title + " " + take.album;
            out.onTrailingClick = () -> ui.catalogueScreens.playList(take.tracks, 0, false);
        }));
    }

    private View recordingRow(Recording match) {
        ClassicalMeta.WorkEntry work = match.work;
        ClassicalMeta.PerformanceEntry take = match.performance;
        String release = releases.summary(take);
        String name = ClassicalMeta.composerProfile(work.composerKey, work.composer).primaryName;
        List<String> info = new ArrayList<>();
        if (!take.performerLine.isEmpty()) info.add(take.performerLine);
        if (!release.isEmpty()) info.add(release);
        if (take.rehearsal()) info.add("排练");
        info.add(take.tracks.size() + " 轨");
        if (!take.album.isEmpty() && !info.contains(take.album)) info.add(take.album);
        String details = TextUtils.join(" · ", info);
        LinearLayout row = ui.entry(name + " · " + work.title, details, "",
                () -> openWork(guide.index.display(work), false, guide.index.selectionKey(take)));
        row.setTag("recording:" + take.sample().id);
        ui.artwork.load((ImageView) row.getChildAt(0), take.sample(), 160);
        row.addView(ui.iconButton("play", "播放 " + work.title + " " + take.album,
                () -> ui.catalogueScreens.playList(take.tracks, 0, false)));
        return row;
    }

    private boolean matchesCredits(String text, String[] tokens, String[] normalized,
                                   List<ClassicalMeta.PerformerEntry> credits) {
        for (int i = 0; i < tokens.length; i++) {
            if (text.contains(tokens[i])) continue;
            boolean matched = false;
            for (ClassicalMeta.PerformerEntry credit : credits) {
                ClassicalArtist artist = artists.get(credit);
                if (artist != null && artist.matchesToken(normalized[i])) {
                    matched = true;
                    break;
                }
            }
            if (!matched) return false;
        }
        return true;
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
        profileTab = 0;
        comparingWorkKey = null;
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
            String name = guide.composerName(composerKey);
            return name.isEmpty() ? "作曲家" : name;
        }
        if (performerKey != null) {
            ClassicalMeta.PerformerEntry perf = cat.performerByKey.get(performerKey);
            return perf != null ? artists.name(perf) : "演出者";
        }
        return "音乐库";
    }

    String stateKey() {
        return subTab + ":" + guide.stateKey() + ":" + filterQuery + ":" + eraFilter + ":" + workFilter + ":" + workFormFilter + ":" + workHiResOnly
                + ":" + composerFormFilter + ":" + performerRoleFilter
                + ":" + composerMultiOnly + ":" + filters
                + (workKey == null || selectedEdition == null ? "" : ":" + selectedEdition)
                + ":" + (composerKey == null ? "" : composerKey)
                + ":" + (performerKey == null ? "" : performerKey)
                + (performerKey == null ? "" : workKey == null
                        ? ":" + profileTab + ":" + performerGroups.get(performerKey + "\0" + profileTab)
                        : ":" + performerEditions.get(performerKey + "\0" + workKey))
                + ":" + (workKey == null ? "" : workKey)
                + (workKey != null && workKey.equals(comparingWorkKey) ? ":compare" : "");
    }

    ClassicalMeta.Catalogue catalogueIfCached(LocalLibrary library) {
        // A tab change must not join an in-progress background catalogue build.
        FacetSource source = facetSource;
        return source != null && source.library == library && library.isReady() && source.revision == library.revision()
                ? source.catalogue : null;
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
                    if (!ui.isDestroyed() && !ui.isFinishing() && ui.page == Page.CLASSICAL) ui.render();
                });
            }
        });
    }

    synchronized ClassicalMeta.Catalogue catalogue(LocalLibrary library) {
        ClassicalMeta.Catalogue cached = catalogueIfCached(library);
        if (cached != null) return cached;
        long rev = library.revision();
        ClassicalRelease.Directory directory = ClassicalRelease.directory(ui);
        ClassicalMeta.Catalogue cat = ClassicalMeta.buildCatalogueFromClassicalTracks(library.classicalTracks(), directory);
        cachedPerformer = null;
        guide.bind(cat);
        artists.bind(cat);
        releases = new ClassicalRelease.Index(cat, directory);
        facetSource = new FacetSource(library, rev, cat, releases, guide.index, artists.snapshot());
        return cat;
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
            renderWorkDetail(cat, guide.index.display(work));
            return;
        }
        if (composerKey != null) {
            ClassicalMeta.ComposerEntry comp = cat.composerByKey.get(composerKey);
            if (guide.showProfile(composerKey, comp)) return;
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

    private void playSelection(ClassicalMeta.Catalogue catalogue,
                               List<ClassicalPerformerProfile.Recording> recordings, boolean shuffle) {
        if (recordings == null) {
            playAllWorks(catalogue.classicalTracks, shuffle);
            return;
        }
        List<ClassicalPerformerProfile.Recording> ordered = new ArrayList<>(recordings);
        if (shuffle) Collections.shuffle(ordered);
        List<TidalClient.Track> tracks = new ArrayList<>();
        for (ClassicalPerformerProfile.Recording recording : ordered) tracks.addAll(recording.performance.tracks);
        ui.catalogueScreens.playList(tracks, 0, false);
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
        ui.mountRecycler(new RecyclerListKit.SlotAdapter(ui, composers.size(), 0,
                i -> composerPortraitCard(composers.get(i))), 2, 8, 8);
    }

    private LinearLayout composerPortraitCard(ClassicalMeta.ComposerEntry comp) {
        ClassicalMeta.ComposerProfile prof = ClassicalMeta.composerProfile(comp.key, comp.name);

        LinearLayout card = ui.column();
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(ui.dp(10), ui.dp(12), ui.dp(10), ui.dp(11));
        card.setBackground(surfaceCardBg(14));
        if (ListeningRoomColors.isLight()) card.setElevation(ui.dp(1));

        // Framed circular portrait medallion
        FrameLayout medallion = guide.portrait(comp.key, 64);
        if (medallion == null) medallion = framedPortrait(comp.sample(), 64, 240);
        card.addView(medallion);

        // Primary master name (Serif bold)
        TextView primary = ui.single(prof.primaryName, 14, INK, true);
        primary.setTypeface(SERIF_BOLD);
        primary.setGravity(Gravity.CENTER);
        primary.setPadding(0, ui.dp(8), 0, 0);
        card.addView(primary);

        // Secondary Western name / lifespan
        if (!prof.secondaryName.isEmpty()) {
            TextView secondary = ui.single(prof.secondaryName, 11, MUTED, false);
            secondary.setGravity(Gravity.CENTER);
            secondary.setPadding(0, ui.dp(1), 0, 0);
            card.addView(secondary);
        }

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
            ui.pushCurrentForBack();
            openComposer(comp.key, true);
            ui.render();
        });
        return card;
    }

    private void renderComposerDetail(ClassicalMeta.ComposerEntry comp) {
        ClassicalMeta.ComposerProfile prof = ClassicalMeta.composerProfile(comp.key, comp.name);

        int multiCount = 0;
        List<TidalClient.Track> allTracks = new ArrayList<>();
        for (ClassicalMeta.WorkEntry w : comp.works) {
            if (guide.index.display(w).performances.size() > 1) multiCount++;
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
        FrameLayout portrait = guide.portrait(comp.key, 74);
        top.addView(portrait == null ? framedPortrait(comp.sample(), 74, 300) : portrait);

        LinearLayout info = ui.column();
        info.setPadding(ui.dp(14), 0, 0, 0);
        String eyebrowText = prof.eraAndYears().isEmpty() ? "作曲家" : prof.eraAndYears();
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

        TextView stats = ui.single(comp.works.size() + " 部作品 · " + comp.trackCount + " 轨", 12, MUTED, false);
        stats.setFontFeatureSettings("tnum");
        stats.setPadding(0, ui.dp(3), 0, 0);
        info.addView(stats);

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

        if (multiCount == 0) composerMultiOnly = false;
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
            if (composerMultiOnly && guide.index.display(w).performances.size() <= 1) continue;
            if (!composerFormFilter.isEmpty() && !composerFormFilter.equals(ClassicalMeta.classifyWorkForm(w.title))) continue;
            shown.add(w);
        }
        if (shown.isEmpty()) ui.empty("没有符合条件的作品", "试试其他体裁或切回全部作品。");
        else renderWorksList(shown, false);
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
                if (guide.index.display(w).performances.size() > 1) multiEditionCount++;
                if (w.hasMultipleMovements()) multiMovementCount++;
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
            if (workFilter == WORK_FILTER_MULTI_EDITION && guide.index.display(w).performances.size() <= 1) continue;
            if (workFilter == WORK_FILTER_MULTI_MOVEMENT && !w.hasMultipleMovements()) continue;
            filtered.add(w);
        }
        if (filtered.isEmpty()) {
            ui.empty("当前筛选条件下暂无古典作品", "");
            return;
        }
        renderWorksList(filtered, true);
    }

    private void renderWorksList(List<ClassicalMeta.WorkEntry> works, boolean showComposer) {
        ui.mountRecycler(new RecyclerListKit.SlotAdapter(ui, works.size(), 6,
                i -> workRow(guide.index.display(works.get(i)), showComposer)));
    }

    private LinearLayout workRow(ClassicalMeta.WorkEntry work, boolean showComposer) {
        ClassicalMeta.PerformanceEntry selected = selectedRecording(work);
        ClassicalMeta.PerformanceEntry primary = selected == null ? work.performances.get(0) : selected;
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
        if (primary.sample() != null) ui.artwork.load(cover, primary.sample(), 200);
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
        title.setMaxLines(3);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setLineSpacing(ui.dp(1), 1.05f);
        if (hasComposer || !catCode.isEmpty()) title.setPadding(0, ui.dp(2), 0, 0);
        info.addView(title);

        LinearLayout subRow = ui.row();
        subRow.setGravity(Gravity.CENTER_VERTICAL);
        subRow.setPadding(0, ui.dp(4), 0, 0);

        if (work.performances.size() > 1) {
            TextView badge = microBadge(work.performances.size() + " 版对比", GOLD, SELECTED_SURFACE, ACCENT_BORDER);
            badge.setContentDescription("对比录音 " + work.title);
            badge.setOnClickListener(v -> openWork(work, true));
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-2, -2);
            bLp.rightMargin = ui.dp(6);
            subRow.addView(badge, bLp);
        }

        ClassicalCoverage check = guide.index.coverage.get(primary);
        StringBuilder meta = new StringBuilder(check == null ? work.movementCountLabel() : check.label);
        String durLabel = ClassicalMeta.durationRangeLabel(check == null ? work.performances : Collections.singletonList(primary));
        if (!durLabel.isEmpty()) meta.append(" · ").append(durLabel);
        if (work.performances.size() == 1 && !primary.performerLine.isEmpty()) {
            meta.append(" · ").append(primary.performerLine);
        }
        TextView detail = ui.single(meta.toString(), 11, MUTED, false);
        detail.setFontFeatureSettings("tnum");
        subRow.addView(detail, new LinearLayout.LayoutParams(0, -2, 1));
        info.addView(subRow);

        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        row.setOnClickListener(v -> openWork(work, false));

        // Sleek circular tonal quick-play button
        FrameLayout playBtn = new FrameLayout(ui);
        playBtn.setBackground(ui.shapeWithStroke(
                ListeningRoomColors.isLight() ? SELECTED_SURFACE : RAISED, ACCENT_BORDER, 1, 18));
        ImageView playIcon = new ImageView(ui);
        playIcon.setImageDrawable(new PlayerIcon("play", GOLD, ui.dp(14)));
        FrameLayout.LayoutParams piLp = new FrameLayout.LayoutParams(ui.dp(14), ui.dp(14), Gravity.CENTER);
        piLp.leftMargin = ui.dp(1);
        playBtn.addView(playIcon, piLp);
        playBtn.setContentDescription(ClassicalCoverage.action(check) + " " + work.title);
        playBtn.setOnClickListener(v -> {
            ui.catalogueScreens.playList(primary.tracks, 0, false);
            ui.toast(ClassicalCoverage.action(check) + " · " + work.title);
        });
        row.addView(playBtn, new LinearLayout.LayoutParams(ui.dp(36), ui.dp(36)));
        return row;
    }

    // ───────────── Work Detail & Multi-Recording Comparison Studio (Roon Core Experience) ─────────────

    private ClassicalMeta.PerformanceEntry selectedRecording(ClassicalMeta.WorkEntry work) {
        if (performerKey == null) {
            if (selectedEdition != null && work.key.equals(workKey)) {
                for (ClassicalMeta.PerformanceEntry take : work.performances) {
                    if (selectedEdition.equals(guide.index.selectionKey(take))) return take;
                }
            }
            return null;
        }
        return ClassicalPerformerProfile.selected(work, performerKey, performerEditions.get(performerKey + "\0" + work.key));
    }

    void openWork(ClassicalMeta.WorkEntry work, boolean compare) {
        openWork(work, compare, null);
    }

    private void openWork(ClassicalMeta.WorkEntry work, boolean compare, String edition) {
        ui.pushCurrentForBack();
        workKey = work.key;
        selectedEdition = edition;
        completeOnlyKey = null;
        comparingWorkKey = compare ? work.key : null;
        ClassicalMeta.PerformanceEntry selected = selectedRecording(work);
        comparisonKeys[0] = selected == null ? null : guide.index.selectionKey(selected);
        comparisonKeys[1] = null;
        ui.render();
    }

    private void renderWorkDetail(ClassicalMeta.Catalogue cat, ClassicalMeta.WorkEntry work) {
        if (!PureLocal.on(ui) && MediaServerClient.isActive(ui)) refreshNotesAsync(false);
        ClassicalMeta.ComposerProfile compProf = ClassicalMeta.composerProfile(work.composerKey, work.composer);
        String catCode = ClassicalMeta.extractCatalogueCode(work.title);
        int versions = work.performances.size();
        ClassicalGuide.Work article = guide.index.descriptions.get(work.key);
        boolean checked = article != null && article.movements > 0;
        List<ClassicalMeta.PerformanceEntry> full = guide.index.complete(work);
        boolean canFilter = !full.isEmpty() && full.size() < versions;
        boolean filtered = canFilter && work.key.equals(completeOnlyKey);
        String durRange = ClassicalMeta.durationRangeLabel(checked ? full : work.performances);

        // Concert Program Work Hero Card
        LinearLayout banner = ui.column();
        banner.setPadding(ui.dp(15), ui.dp(14), ui.dp(15), ui.dp(14));
        banner.setBackground(editorialHeroBg(16));
        if (ListeningRoomColors.isLight()) banner.setElevation(ui.dp(1));

        LinearLayout eyebrowRow = ui.row();
        eyebrowRow.setGravity(Gravity.CENTER_VERTICAL);
        if (!work.composer.isEmpty()) {
            boolean clickableComposer = !"other_classical".equals(work.composerKey);
            String compText = compProf.primaryName
                    + (compProf.era.isEmpty() ? "" : " · " + compProf.era);
            TextView compPill = microBadge(compText, GOLD, SELECTED_SURFACE, ACCENT_BORDER);
            compPill.setTextSize(10.5f);
            compPill.setPadding(ui.dp(8), ui.dp(3), ui.dp(8), ui.dp(3));
            if (clickableComposer) {
                compPill.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null,
                        new PlayerIcon("forward", GOLD, ui.dp(12)), null);
                compPill.setContentDescription("查看作曲家 " + compProf.primaryName);
                compPill.setOnClickListener(v -> {
                    ui.pushCurrentForBack();
                    openComposer(work.composerKey, false);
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
        summary.append(versions).append(" 个录音 · ");
        if (checked) {
            summary.append("全曲 ").append(article.movements).append(" 个乐章");
            if (!full.isEmpty()) summary.append(" · ").append(full.size()).append(" 版乐章齐全");
        } else summary.append(work.movementCountLabel());
        if (!durRange.isEmpty()) summary.append(" · ").append(durRange);
        TextView sumView = ui.text(summary.toString(), 12, MUTED, false);
        sumView.setFontFeatureSettings("tnum");
        banner.addView(sumView);
        if (!work.key.equals(comparingWorkKey)) guide.appendNote(banner, work);
        if (canFilter) {
            Button filter = ui.secondary(filtered ? "查看全部 " + versions + " 版" : "只看乐章齐全的 " + full.size() + " 版", () -> {
                completeOnlyKey = filtered ? null : work.key;
                if (!filtered && full.size() < 2) comparingWorkKey = null;
                ui.render();
            });
            banner.addView(filter, new LinearLayout.LayoutParams(-1, -2));
        }
        ui.content.addView(banner);

        if ((filtered ? full.size() : versions) > 1) {
            boolean compare = work.key.equals(comparingWorkKey);
            ui.content.addView(ui.tabs(new String[]{"录音版本", "乐章对照"}, compare ? 1 : 0, chosen -> {
                comparingWorkKey = chosen == 1 ? work.key : null;
                ui.render();
            }));
            if (compare) {
                if (!filtered) renderMovementComparison(work, work);
                else {
                    ClassicalMeta.WorkEntry visible = new ClassicalMeta.WorkEntry(work.key, work.title, work.composerKey, work.composer);
                    visible.performances.addAll(full);
                    renderMovementComparison(visible, work);
                }
                return;
            }
        }
        ClassicalMeta.PerformanceEntry selected = selectedRecording(work);
        List<ClassicalMeta.PerformanceEntry> visibleList = new ArrayList<>();
        for (ClassicalMeta.PerformanceEntry p : work.performances) {
            if (!filtered || full.contains(p)) visibleList.add(p);
        }
        if (visibleList.size() > 1) {
            ui.content.addView(editionSortBar());
        }
        List<ClassicalMeta.PerformanceEntry> sorted = ClassicalRoonHelper.sortEditions(visibleList, editionSort);
        if (editionSort == ClassicalRoonHelper.EditionSort.DEFAULT && selected != null && sorted.contains(selected)) {
            ui.content.addView(performanceCard(work, selected, work.performances.indexOf(selected) + 1, versions > 1));
            renderAiWorkGuideCard(work);
            for (ClassicalMeta.PerformanceEntry perf : sorted) {
                if (perf != selected) {
                    ui.content.addView(performanceCard(work, perf, work.performances.indexOf(perf) + 1, versions > 1));
                }
            }
        } else {
            renderAiWorkGuideCard(work);
            for (ClassicalMeta.PerformanceEntry perf : sorted) {
                ui.content.addView(performanceCard(work, perf, work.performances.indexOf(perf) + 1, versions > 1));
            }
        }
        renderRelatedWorksSection(cat, work);
    }

    private void renderMovementComparison(ClassicalMeta.WorkEntry work, ClassicalMeta.WorkEntry all) {
        List<ClassicalMeta.PerformanceEntry> versions = work.performances;
        int a = -1, b = -1, active = -1;
        for (int i = 0; i < versions.size(); i++) {
            ClassicalMeta.PerformanceEntry p = versions.get(i);
            String key = guide.index.selectionKey(p);
            if (key.equals(comparisonKeys[0])) a = i;
            if (key.equals(comparisonKeys[1])) b = i;
            if (isEditionPlaying(p)) active = i;
        }
        int[] pair = guide.index.initialPair(work, a, b, active);
        a = pair[0];
        b = pair[1];
        ClassicalMeta.PerformanceEntry left = versions.get(a), right = versions.get(b);
        comparisonKeys[0] = guide.index.selectionKey(left);
        comparisonKeys[1] = guide.index.selectionKey(right);
        ClassicalMeta.MovementAlignment alignment = new ClassicalMeta.MovementAlignment(left, right);

        LinearLayout selectors = ui.row();
        selectors.setPadding(0, ui.dp(8), 0, ui.dp(8));
        selectors.addView(editionSelector(work, all, 0, a), comparisonColumn(0));
        selectors.addView(editionSelector(work, all, 1, b), comparisonColumn(1));
        ui.content.addView(selectors);

        boolean allPaired = alignment.matched == left.tracks.size() && alignment.matched == right.tracks.size();
        String status;
        if (allPaired) {
            status = "共 " + alignment.matched + " 组 · " + durationDifference(left.totalDurationSeconds, right.totalDurationSeconds);
        } else {
            status = "已配对 " + alignment.matched + " 组，未配对的曲目可单独试听";
        }
        TextView summary = ui.text(status, 12, MUTED, false);
        summary.setPadding(ui.dp(2), 0, ui.dp(2), ui.dp(8));
        ui.content.addView(summary);

        LinearLayout list = ui.column();
        list.setBackground(surfaceCardBg(14));
        for (int i = 0; i < alignment.rightForLeft.length; i++) {
            addComparisonRow(list, left, i, right, alignment.rightForLeft[i]);
        }
        for (int j = 0; j < alignment.leftForRight.length; j++) {
            if (alignment.leftForRight[j] < 0) addComparisonRow(list, left, -1, right, j);
        }
        ui.content.addView(list);
    }

    private LinearLayout.LayoutParams comparisonColumn(int side) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -1, 1);
        if (side == 0) lp.rightMargin = ui.dp(4);
        else lp.leftMargin = ui.dp(4);
        return lp;
    }

    private LinearLayout editionSelector(ClassicalMeta.WorkEntry work, ClassicalMeta.WorkEntry all, int side, int index) {
        ClassicalMeta.PerformanceEntry perf = work.performances.get(index);
        String letter = side == 0 ? "A" : "B";
        LinearLayout card = ui.column();
        card.setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10));
        card.setBackground(surfaceCardBg(14));
        LinearLayout top = ui.row();
        top.setGravity(Gravity.CENTER_VERTICAL);
        ImageView art = ui.art(32);
        art.setBackground(ui.shape(RAISED, 6));
        art.setClipToOutline(true);
        ui.artwork.load(art, perf.sample(), 128);
        top.addView(art);
        TextView label = ui.single(letter + " · 版本 " + (all.performances.indexOf(perf) + 1), 12, GOLD, true);
        label.setPadding(ui.dp(8), 0, 0, 0);
        label.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null,
                new PlayerIcon("down", GOLD, ui.dp(14)), null);
        top.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
        card.addView(top);

        String name = perf.performerLine.isEmpty() ? (perf.album.isEmpty() ? "未知演出者" : perf.album) : perf.performerLine;
        TextView title = ui.text(name, 13, INK, true);
        title.setMaxLines(3);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPadding(0, ui.dp(6), 0, ui.dp(4));
        card.addView(title);
        String details = (perf.rehearsal() ? "排练 · " : "") + durationText(perf.totalDurationSeconds);
        card.addView(ui.single(details, 12, MUTED, false));
        String source = recordingSource(work, perf);
        if (!source.isEmpty()) card.addView(ui.text(source, 11, GOLD, false));
        addReleaseLine(card, perf);

        card.setContentDescription("选择录音 " + letter + "，当前为 " + name + " " + details + " " + source);
        card.setOnClickListener(v -> {
            String[] choices = new String[work.performances.size()];
            for (int i = 0; i < choices.length; i++) {
                ClassicalMeta.PerformanceEntry p = work.performances.get(i);
                String origin = recordingSource(work, p);
                String credit = releases.summary(p);
                choices[i] = (all.performances.indexOf(p) + 1) + " · " + (origin.isEmpty() ? "" : origin + " · ")
                        + (p.performerLine.isEmpty() ? p.album : p.performerLine)
                        + (p.album.isEmpty() || p.performerLine.isEmpty() ? "" : "\n" + p.album)
                        + (credit.isEmpty() ? "" : "\n" + credit);
            }
            new AlertDialog.Builder(ui).setTitle("选择录音 " + letter)
                    .setSingleChoiceItems(choices, index, (dialog, selected) -> {
                        dialog.dismiss();
                        if (index == selected) return;
                        String chosen = guide.index.selectionKey(work.performances.get(selected));
                        if (chosen.equals(comparisonKeys[1 - side])) comparisonKeys[1 - side] = guide.index.selectionKey(perf);
                        comparisonKeys[side] = chosen;
                        ui.render();
                    })
                    .setNegativeButton("取消", null).show();
        });
        return card;
    }

    private String recordingSource(ClassicalMeta.WorkEntry work, ClassicalMeta.PerformanceEntry perf) {
        String code = guide.index.sourceCode(perf);
        ClassicalCoverage check = guide.index.coverage.get(perf);
        if (check != null) return (code.isEmpty() ? "" : code + " · ") + check.label;
        if (code.isEmpty()) return "";
        return code + " · " + (perf.tracks.size() == 1 && work.hasMultipleMovements()
                ? "单轨选段" : perf.tracks.size() + " 轨");
    }

    private static String durationText(long seconds) {
        return seconds > 0 ? UiKit.formatTime(seconds * 1000) : "时长未知";
    }

    private static String durationDifference(long a, long b) {
        if (a <= 0 || b <= 0) return "时长未知";
        if (a == b) return "时长相同";
        return (a > b ? "A 长 " : "B 长 ") + durationText(Math.abs(a - b));
    }

    private void addComparisonRow(LinearLayout list, ClassicalMeta.PerformanceEntry a, int i,
                                  ClassicalMeta.PerformanceEntry b, int j) {
        if (list.getChildCount() > 0) {
            View divider = new View(ui);
            divider.setBackgroundColor(BORDER);
            list.addView(divider, new LinearLayout.LayoutParams(-1, 1));
        }
        String left = i < 0 ? "" : a.movementLabels.get(i);
        String right = j < 0 ? "" : b.movementLabels.get(j);
        boolean paired = i >= 0 && j >= 0;
        String title = !paired ? (i < 0 ? right : left) : left.equals(right) ? left : "A  " + left + "\nB  " + right;
        LinearLayout header = ui.row();
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(6));
        header.addView(ui.text(title, 13, INK, true), new LinearLayout.LayoutParams(0, -2, 1));
        String delta = paired ? durationDifference(DownloadTasks.length(a.tracks.get(i)),
                DownloadTasks.length(b.tracks.get(j))) : "未配对";
        TextView diff = ui.single(delta, 11, MUTED, false);
        diff.setFontFeatureSettings("tnum");
        diff.setPadding(ui.dp(8), 0, 0, 0);
        header.addView(diff);
        list.addView(header);

        LinearLayout controls = ui.row();
        controls.setPadding(ui.dp(10), 0, ui.dp(10), ui.dp(10));
        controls.addView(listenButton(a, i, "A"), comparisonColumn(0));
        controls.addView(listenButton(b, j, "B"), comparisonColumn(1));
        if (paired && a.tracks.get(i).id != 0 && b.tracks.get(j).id != 0 && a.tracks.get(i).id != b.tracks.get(j).id) {
            Button playBoth = ui.secondary("A → B", () -> guide.playOrdered(
                    java.util.Arrays.asList(a.tracks.get(i), b.tracks.get(j)), "按 A、B 顺序连听？"));
            playBoth.setContentDescription("依次播放 A 和 B · " + title);
            playBoth.setTextColor(GOLD);
            playBoth.setPadding(0, 0, 0, 0);
            controls.addView(playBoth, comparisonColumn(1));
        }
        list.addView(controls);
    }

    private View listenButton(ClassicalMeta.PerformanceEntry recording, int index, String side) {
        if (index < 0) return new View(ui);
        TidalClient.Track track = recording.tracks.get(index);
        long seconds = DownloadTasks.length(track);
        String duration = seconds > 0 ? durationText(seconds) : "试听";
        Button button = ui.secondary(side + "   " + duration,
                () -> ui.catalogueScreens.playTrackInList(Collections.singletonList(track), 0));
        button.setTextSize(13);
        button.setSingleLine();
        button.setPadding(0, 0, 0, 0);
        button.setContentDescription("试听 " + side + " " + recording.movementLabels.get(index) + " " + duration);
        button.setFontFeatureSettings("tnum");
        return button;
    }

    private long currentTrackId() {
        if (ui.remoteScreens.remoteMode()) {
            RemoteDevices.State state = ui.devices.state;
            RemoteDevices.Track track = state == null ? null : state.current();
            return track == null ? Long.MIN_VALUE : track.id;
        }
        TidalClient.Track track = ui.playback == null ? null : ui.playback.current();
        return track == null ? Long.MIN_VALUE : track.id;
    }

    private boolean isEditionPlaying(ClassicalMeta.PerformanceEntry perf) {
        long current = currentTrackId();
        for (TidalClient.Track t : perf.tracks) if (t.id == current) return true;
        return false;
    }

    private void switchEditionAB(ClassicalMeta.WorkEntry work, ClassicalMeta.PerformanceEntry target, int editionIndex) {
        if (target.tracks.isEmpty()) return;
        boolean remote = ui.remoteScreens.remoteMode();
        long current = currentTrackId();
        for (ClassicalMeta.PerformanceEntry source : work.performances) {
            for (int i = 0; i < source.tracks.size(); i++) {
                if (source.tracks.get(i).id != current) continue;
                if (source == target) {
                    ui.toast("已在播放此录音");
                    return;
                }
                int next = new ClassicalMeta.MovementAlignment(source, target)
                        .rightForLeft[i];
                if (next < 0) {
                    ui.toast("未找到对应乐章，请在乐章对照中手动选择");
                    return;
                }
                long position = remote ? ui.devices.state.position() : ui.playback.playbackPosition();
                long duration = DownloadTasks.length(target.tracks.get(next)) * 1000;
                if (duration > 0 && position >= duration) position = 0;
                if (remote) {
                    if (!ui.remoteScreens.canPlayRemotely(target.tracks.get(next))) {
                        ui.toast("此录音仅支持本机播放");
                        return;
                    }
                    ui.remoteScreens.remoteTracks(target.tracks, next, false, "play", position);
                } else {
                    ui.playback.replaceQueue(target.tracks, next, false, position);
                    ui.toast("版本 " + editionIndex + " · " + target.movementLabels.get(next));
                    ui.render();
                }
                return;
            }
        }
        ui.toast("请先播放这部作品，或前往乐章对照选择录音");
    }

    private void addReleaseLine(LinearLayout parent, ClassicalMeta.PerformanceEntry version) {
        ClassicalReleaseScreens.add(ui, parent, releases.matches.get(version), releases.summary(version));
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
        cardLp.topMargin = ui.dp(8);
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
            String title = !sample.album.isEmpty() ? sample.album : sample.title;
            art.setContentDescription("放大封面");
            art.setOnClickListener(v -> ui.zoomCover(art,
                    large -> ui.artwork.load(large, sample, 1280),
                    title, sample, sample.cover));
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
                TextView liveTag = microBadge("当前录音", ON_ACCENT, GOLD, GOLD);
                topTags.addView(liveTag, new LinearLayout.LayoutParams(-2, -2));
            }
            LinearLayout.LayoutParams ttLp = new LinearLayout.LayoutParams(-1, -2);
            ttLp.bottomMargin = ui.dp(3);
            meta.addView(topTags, ttLp);
        }

        String headline = perf.performerLine.isEmpty() ? (perf.album.isEmpty() ? "未知演绎" : perf.album) : perf.performerLine;
        TextView perfTitle = ui.text(headline, 14, INK, true);
        perfTitle.setTextSize(14.5f);
        perfTitle.setMaxLines(3);
        perfTitle.setEllipsize(TextUtils.TruncateAt.END);
        if (!perf.contributors.isEmpty()) {
            perfTitle.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null,
                    new PlayerIcon("forward", GOLD, ui.dp(16)), null);
            perfTitle.setCompoundDrawablePadding(ui.dp(6));
            meta.setContentDescription("查看演出者 " + headline);
            meta.setOnClickListener(v -> showContributors(perf));
        }
        meta.addView(perfTitle);

        String editionInfo = perf.performerLine.isEmpty() ? "" : perf.album;
        if (perf.rehearsal()) editionInfo = "排练录音" + (editionInfo.isEmpty() ? "" : " · " + editionInfo);
        if (!editionInfo.isEmpty()) {
            TextView edView = ui.lines(editionInfo, 11, MUTED, false, 2);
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
        String source = recordingSource(work, perf);
        if (!source.isEmpty()) meta.addView(ui.text(source, 11, GOLD, false));
        String durText = source.isEmpty() ? perf.tracks.size() + " 乐章" : "";
        if (perf.totalDurationSeconds > 0) durText += (durText.isEmpty() ? "" : " · ") + durationText(perf.totalDurationSeconds);
        TextView durView = ui.single(durText, 11, MUTED, false);
        durView.setFontFeatureSettings("tnum");
        badges.addView(durView);
        meta.addView(badges);

        head.addView(meta, new LinearLayout.LayoutParams(0, -2, 1));
        card.addView(head);
        addReleaseLine(card, perf);

        // Saved personal listening note & 1-5 star rating banner
        ClassicalRoonHelper.RecordingNote savedNote = lookupNote(work.key, perf);
        if (savedNote != null && !savedNote.isEmpty()) {
            LinearLayout noteBox = ui.column();
            noteBox.setPadding(ui.dp(10), ui.dp(7), ui.dp(10), ui.dp(7));
            noteBox.setBackground(ui.shapeWithStroke(ACCENT_TINT, ACCENT_BORDER, 1, 8));
            LinearLayout.LayoutParams nbLp = new LinearLayout.LayoutParams(-1, -2);
            nbLp.topMargin = ui.dp(7);
            noteBox.setLayoutParams(nbLp);
            StringBuilder nt = new StringBuilder();
            if (savedNote.rating > 0) nt.append(ClassicalRoonHelper.starsText(savedNote.rating));
            if (!savedNote.note.isEmpty()) {
                if (nt.length() > 0) nt.append("  ");
                nt.append(savedNote.note);
            }
            TextView noteTv = ui.text(nt.toString(), 12, INK, false);
            noteTv.setLineSpacing(ui.dp(2), 1.05f);
            noteBox.addView(noteTv);
            noteBox.setOnClickListener(v -> showRecordingNoteDialog(work, perf));
            card.addView(noteBox);
        }

        // Compact sleek action bar
        HorizontalScrollView actScroll = new HorizontalScrollView(ui);
        actScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout actionRow = ui.row();
        actionRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(-1, -2);
        arLp.topMargin = ui.dp(10);
        arLp.bottomMargin = ui.dp(8);
        actScroll.setLayoutParams(arLp);

        ClassicalCoverage check = guide.index.coverage.get(perf);
        actionRow.addView(compactActionPill(ClassicalCoverage.action(check), "play", true, () -> {
            ui.catalogueScreens.playList(perf.tracks, 0, false);
            ui.toast("开始播放 · " + work.title);
        }));
        if (multiEdition) {
            actionRow.addView(new View(ui), new LinearLayout.LayoutParams(ui.dp(6), 1));
            actionRow.addView(compactActionPill("同乐章", "repeat", false, () -> switchEditionAB(work, perf, editionIndex)));
        }
        actionRow.addView(new View(ui), new LinearLayout.LayoutParams(ui.dp(6), 1));
        actionRow.addView(compactActionPill(
                savedNote != null && !savedNote.isEmpty() ? "笔记 ★" : "笔记",
                "edit", false, () -> showRecordingNoteDialog(work, perf)));

        // PDF Booklet auto-discovery in cloud mode
        boolean cloudTrack = !PureLocal.on(ui) && MediaServerClient.isActive(ui) && sample != null && sample.id < 0;
        if (cloudTrack) {
            String bkKey = "perf:" + perf.key;
            List<ClassicalRoonHelper.BookletInfo> bks = bookletCache.get(bkKey);
            if (bks == null) {
                fetchBookletsAsync(bkKey, perf.tracks);
            } else if (!bks.isEmpty()) {
                actionRow.addView(new View(ui), new LinearLayout.LayoutParams(ui.dp(6), 1));
                String bkLbl = bks.size() > 1 ? "小册子(" + bks.size() + ")" : "小册子";
                actionRow.addView(compactActionPill(bkLbl, "book", false, () -> openBookletChooser(bks)));
            }
        }

        View g2 = new View(ui);
        actionRow.addView(g2, new LinearLayout.LayoutParams(ui.dp(6), 1));
        actionRow.addView(compactActionPill("原专辑", "library", false, () -> {
            if (sample != null) {
                ui.remoteScreens.openLocalGroup(LocalLibrary.groupFor(sample, 1));
            }
        }));
        actScroll.addView(actionRow);
        card.addView(actScroll);
        addWorkDownload(card, perf.tracks, work.title);

        // Subtle divider before movements
        View sep = new View(ui);
        sep.setBackgroundColor(BORDER);
        LinearLayout.LayoutParams sepLp = new LinearLayout.LayoutParams(-1, 1);
        sepLp.bottomMargin = ui.dp(4);
        card.addView(sep, sepLp);

        // Smart foldable movement list with Opera Act / Book / Disc section headers
        String edKey = work.key + "|" + guide.index.selectionKey(perf);
        boolean canFold = multiEdition && perf.tracks.size() > FOLD_MOVEMENT_THRESHOLD;
        boolean expanded = expandedEditions.getOrDefault(edKey, playingThis);
        int visible = canFold && !expanded ? FOLD_MOVEMENT_PREVIEW : perf.tracks.size();
        boolean showSections = ClassicalRoonHelper.hasDistinctSections(perf.tracks, perf.movementLabels);
        String lastSection = "";
        for (int i = 0; i < visible; i++) {
            int idx = i;
            TidalClient.Track mt = perf.tracks.get(i);
            String movLabel = perf.movementLabels.get(i);
            if (showSections) {
                String sec = ClassicalRoonHelper.extractSectionGroup(mt, movLabel);
                if (!sec.isEmpty() && !sec.equals(lastSection)) {
                    lastSection = sec;
                    TextView secHead = microBadge(sec, GOLD, ACCENT_TINT, ACCENT_BORDER);
                    secHead.setTextSize(10.5f);
                    secHead.setPadding(ui.dp(8), ui.dp(3), ui.dp(8), ui.dp(3));
                    LinearLayout.LayoutParams shLp = new LinearLayout.LayoutParams(-2, -2);
                    shLp.topMargin = ui.dp(i == 0 ? 4 : 8);
                    shLp.bottomMargin = ui.dp(2);
                    card.addView(secHead, shLp);
                }
            }
            card.addView(movementRow(mt, check == null ? idx + 1 : check.numberAt(idx), movLabel, "", true,
                    () -> ui.catalogueScreens.playTrackInList(perf.tracks, idx)));
        }

        if (canFold) {
            String caption = expanded ? "收起乐章" : "展开其余 " + (perf.tracks.size() - visible) + " 个乐章";
            Button toggle = ui.action(caption, caption, () -> {
                expandedEditions.put(edKey, !expanded);
                ui.render();
            });
            card.addView(toggle, new LinearLayout.LayoutParams(-1, -2));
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
        TextView heading = ui.single("AI 作品导赏", 12, GOLD, true);
        top.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));

        TextView body = ui.text(cached != null ? cached : "", 13, INK, false);
        body.setVisibility(cached == null ? View.GONE : View.VISIBLE);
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
        body.setVisibility(View.VISIBLE);
        body.setTextColor(MUTED);
        body.setText("正在生成作品导赏…");

        StringBuilder editions = new StringBuilder();
        for (int i = 0; i < Math.min(5, work.performances.size()); i++) {
            ClassicalMeta.PerformanceEntry p = work.performances.get(i);
            editions.append(i + 1).append(". ").append(p.performerLine);
            String facts = releases.summary(p);
            if (!facts.isEmpty()) editions.append(" [").append(facts).append("]");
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
            ui.empty("暂无演出者信息", "可在作品或作曲家视图中直接浏览。");
            return;
        }
        int condCount = 0, ensCount = 0, soloCount = 0, profiled = 0;
        for (ClassicalMeta.PerformerEntry p : cat.performers) {
            if (artists.get(p) != null) profiled++;
            String category = artists.category(p);
            if ("指挥".equals(category)) condCount++;
            else if ("乐团".equals(category)) ensCount++;
            else soloCount++;
        }

        List<String> labels = new ArrayList<>();
        List<String> vals = new ArrayList<>();
        labels.add("全部 " + cat.performers.size());
        vals.add("");
        if (profiled > 0 && profiled < cat.performers.size()) {
            labels.add("有小传 " + profiled);
            vals.add("profiled");
        }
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
            if (performerRoleFilter.isEmpty() || performerRoleFilter.equals(artists.category(p))
                    || "profiled".equals(performerRoleFilter) && artists.get(p) != null) shown.add(p);
        }
        ui.mountRecycler(new RecyclerListKit.SlotAdapter(ui, shown.size(), 6,
                i -> performerCard(shown.get(i))));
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

        ClassicalArtist artist = artists.get(perf);
        FrameLayout portrait = artists.portrait(perf, 54, false);
        row.addView(portrait != null ? portrait : framedPortrait(perf.sample(), 48, 180));

        LinearLayout info = ui.column();
        info.setPadding(ui.dp(11), 0, ui.dp(6), 0);

        LinearLayout titleRow = ui.row();
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        String roleLabel = artists.role(perf);
        if (roleLabel != null && !roleLabel.isEmpty()) {
            boolean isConductor = "指挥".equals(roleLabel);
            TextView role = microBadge(roleLabel,
                    isConductor ? GOLD : INK,
                    isConductor ? SELECTED_SURFACE : RAISED,
                    isConductor ? ACCENT_BORDER : BORDER);
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(-2, -2);
            rLp.rightMargin = ui.dp(6);
            titleRow.addView(role, rLp);
        }
        TextView name = ui.single(artists.name(perf), 14, INK, true);
        name.setTextSize(14.5f);
        titleRow.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
        info.addView(titleRow);
        if (artist != null && !artist.latin.isEmpty()) info.addView(ui.single(artist.latin, 12, MUTED, false));

        TextView sub = ui.single(perf.works.size() + " 部作品 · " + perf.tracks.size() + " 轨", 11, MUTED, false);
        sub.setFontFeatureSettings("tnum");
        sub.setPadding(0, ui.dp(3), 0, 0);
        info.addView(sub);

        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        ImageView arrow = new ImageView(ui);
        arrow.setImageDrawable(new PlayerIcon("forward", MUTED, ui.dp(15)));
        row.addView(arrow, new LinearLayout.LayoutParams(ui.dp(22), ui.dp(22)));
        row.setOnClickListener(v -> openPerformer(perf));
        return row;
    }

    private void showContributors(ClassicalMeta.PerformanceEntry recording) {
        List<ClassicalMeta.PerformerEntry> credits = recording.contributors;
        if (credits.size() == 1) {
            openPerformer(credits.get(0));
            return;
        }
        String[] choices = new String[credits.size()];
        for (int i = 0; i < credits.size(); i++) {
            ClassicalMeta.PerformerEntry credit = credits.get(i);
            choices[i] = artists.role(credit) + " · " + artists.name(credit);
        }
        new AlertDialog.Builder(ui).setTitle("演出者")
                .setItems(choices, (dialog, index) -> openPerformer(credits.get(index)))
                .setNegativeButton("取消", null).show();
    }

    private void openPerformer(ClassicalMeta.PerformerEntry perf) {
        ui.pushCurrentForBack();
        workKey = null;
        composerKey = null;
        performerKey = perf.key;
        profileTab = 0;
        ui.render();
    }

    private void renderPerformerDetail(ClassicalMeta.PerformerEntry perf) {
        ClassicalPerformerProfile profile = cachedPerformer;
        if (profile == null || profile.artist != perf) {
            profile = new ClassicalPerformerProfile(perf);
            cachedPerformer = profile;
        }
        LinearLayout hero = ui.column();
        hero.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14));
        hero.setBackground(editorialHeroBg(16));
        if (ListeningRoomColors.isLight()) hero.setElevation(ui.dp(1));
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(-1, -2);
        hLp.bottomMargin = ui.dp(10);
        hero.setLayoutParams(hLp);

        LinearLayout top = ui.row();
        top.setGravity(Gravity.CENTER_VERTICAL);
        ClassicalArtist artist = artists.get(perf);
        FrameLayout portrait = artists.portrait(perf, 84, true);
        top.addView(portrait != null ? portrait : framedPortrait(perf.sample(), 68, 260));

        LinearLayout info = ui.column();
        info.setPadding(ui.dp(14), 0, 0, 0);
        if (artist == null) {
            info.addView(microBadge(perf.role, GOLD, SELECTED_SURFACE, ACCENT_BORDER), new LinearLayout.LayoutParams(-2, -2));
        } else {
            String line = artists.role(perf) + (artist.origin.isEmpty() ? "" : " · " + artist.origin)
                    + (artist.years.isEmpty() ? "" : " · " + artist.years);
            info.addView(ui.text(line, 12, GOLD, true));
        }
        TextView name = ui.text(artists.name(perf), 18, INK, true);
        name.setTypeface(SERIF_BOLD);
        name.setPadding(0, ui.dp(5), 0, ui.dp(2));
        info.addView(name);
        if (artist != null && !artist.latin.isEmpty()) {
            TextView latin = ui.text(artist.latin, 12, MUTED, false);
            latin.setPadding(0, 0, 0, ui.dp(4));
            info.addView(latin);
        }
        TextView stats = ui.text(perf.works.size() + " 部作品 · " + profile.recordingCount
                + " 个录音 · " + perf.tracks.size() + " 轨", 12, MUTED, false);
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

        List<String> tabs = new ArrayList<>();
        if (artist != null) tabs.add(artist.orchestra() ? "乐团简介" : "人物小传");
        int partnerTab = tabs.size();
        if (!profile.partners.isEmpty()) tabs.add("合作录音");
        if (!profile.composers.isEmpty()) tabs.add("常演作曲家");
        tabs.add("参演作品");
        if (profileTab < 0 || profileTab >= tabs.size()) profileTab = 0;
        if (tabs.size() > 1) {
            ui.content.addView(ui.tabs(tabs.toArray(new String[0]), profileTab, chosen -> {
                profileTab = chosen;
                ui.render();
            }));
        } else {
            ui.section("参演作品");
        }
        if (artist != null && profileTab == 0) {
            ClassicalPerformerProfile.Recording pick = artistPick(perf, profile.recordings);
            artists.biography(artist, pick == null ? null : performerRecording(perf, pick, artist.pick));
        } else if (profileTab == tabs.size() - 1) renderWorksList(perf.works, true);
        else renderPerformerGroup(perf, profileTab == partnerTab && !profile.partners.isEmpty()
                ? profile.partners : profile.composers);
    }

    private ClassicalPerformerProfile.Recording artistPick(ClassicalMeta.PerformerEntry performer,
                                                            List<ClassicalPerformerProfile.Recording> visible) {
        ClassicalArtist bio = artists.get(performer);
        if (bio == null || bio.pick == null) return null;
        String query = LocalLibrary.normalizeSearchText(filterQuery).trim();
        String[] tokens = query.split("\\s+");
        String[] normalized = new String[tokens.length];
        for (int i = 0; i < tokens.length; i++) normalized[i] = ClassicalGuide.normalized(tokens[i]);
        List<ClassicalPerformerProfile.Recording> candidates = new ArrayList<>();
        for (ClassicalPerformerProfile.Recording recording : visible) {
            ClassicalMeta.WorkEntry work = recording.work;
            ClassicalMeta.PerformanceEntry take = recording.performance;
            if (!work.key.equals(bio.pick.workKey)) continue;
            if (!query.isEmpty()) {
                String terms = LocalLibrary.normalizeSearchText(work.title + " " + work.composer + " "
                        + work.composerKey + " " + bio.pick.title + " " + take.performerLine + " " + take.editionMeta()
                        + " " + releases.summary(take));
                if (!matchesCredits(terms, tokens, normalized, take.contributors)) continue;
            }
            if (ui.remoteScreens.remoteMode()) {
                // Remote transfer drops unsupported files and caps a queue at 50. Never suggest a partial take.
                if (take.tracks.size() > 50) continue;
                boolean playable = true;
                for (TidalClient.Track track : take.tracks) {
                    if (!ui.remoteScreens.canPlayRemotely(track)) { playable = false; break; }
                }
                if (!playable) continue;
            }
            candidates.add(recording);
        }
        return bio.pick.select(performer, candidates);
    }

    private String groupName(ClassicalPerformerProfile.Group group) {
        return group.partner == null ? group.name : artists.name(group.partner);
    }

    private String groupSummary(ClassicalPerformerProfile.Group group) {
        return group.partner == null ? group.summary()
                : artists.role(group.partner) + " · " + group.recordings.size() + " 个共同录音";
    }

    private void renderPerformerGroup(ClassicalMeta.PerformerEntry artist,
                                      List<ClassicalPerformerProfile.Group> groups) {
        String scope = artist.key + "\0" + profileTab;
        String requested = performerGroups.get(scope);
        int at = 0;
        for (int i = 0; i < groups.size(); i++) if (groups.get(i).key.equals(requested)) at = i;
        ClassicalPerformerProfile.Group selected = groups.get(at);
        boolean partner = selected.partner != null;

        LinearLayout bar = ui.row();
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(ui.dp(4), ui.dp(4), 0, ui.dp(10));
        LinearLayout picker = ui.column();
        picker.setMinimumHeight(ui.dp(48));
        picker.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = ui.text(groupName(selected), 15, INK, true);
        picker.addView(name);
        TextView summary = ui.text(groupSummary(selected), 12, MUTED, false);
        summary.setPadding(0, ui.dp(2), 0, 0);
        picker.addView(summary);
        if (groups.size() > 1) {
            name.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null,
                    new PlayerIcon("down", GOLD, ui.dp(16)), null);
            name.setCompoundDrawablePadding(ui.dp(6));
            String title = partner ? "选择合作演出者" : "选择作曲家";
            picker.setContentDescription(title + "，当前为 " + groupName(selected) + "，" + groupSummary(selected));
            int checked = at;
            picker.setOnClickListener(v -> {
                String[] options = new String[groups.size()];
                for (int i = 0; i < groups.size(); i++) {
                    ClassicalPerformerProfile.Group group = groups.get(i);
                    options[i] = groupName(group) + "\n" + groupSummary(group);
                }
                new AlertDialog.Builder(ui).setTitle(title + " · " + groups.size())
                        .setSingleChoiceItems(options, checked, (dialog, chosen) -> {
                            dialog.dismiss();
                            performerGroups.put(scope, groups.get(chosen).key);
                            ui.render();
                        }).setNegativeButton("取消", null).show();
            });
        }
        bar.addView(picker, new LinearLayout.LayoutParams(0, -2, 1));
        Button link = ui.action("查看档案", "查看" + groupName(selected) + "的档案", () -> {
            if (partner) openPerformer(selected.partner);
            else {
                ui.pushCurrentForBack();
                openComposer(selected.key, false);
                ui.render();
            }
        });
        link.setTextColor(GOLD);
        link.setTextSize(13);
        link.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, new PlayerIcon("forward", GOLD, ui.dp(14)), null);
        bar.addView(link);
        ui.content.addView(bar);

        ClassicalPerformerProfile.Recording pick = artistPick(artist, selected.recordings);
        ClassicalArtistPick cue = pick == null ? null : artists.get(artist).pick;
        ui.mountRecycler(new RecyclerListKit.SlotAdapter(ui, selected.recordings.size(), 6, i -> {
            ClassicalPerformerProfile.Recording recording = selected.recordings.get(i);
            return performerRecording(artist, recording, recording == pick ? cue : null);
        }));
    }

    private LinearLayout performerRecording(ClassicalMeta.PerformerEntry artist,
                                            ClassicalPerformerProfile.Recording recording, ClassicalArtistPick pick) {
        ClassicalMeta.WorkEntry work = recording.work;
        ClassicalMeta.PerformanceEntry version = recording.performance;
        LinearLayout row = ui.row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(pick == null ? surfaceCardBg(14)
                : ui.shapeWithStroke(SELECTED_SURFACE, ACCENT_BORDER, 1, 14));
        row.setPadding(ui.dp(10), ui.dp(9), ui.dp(3), ui.dp(9));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = ui.dp(6);
        row.setLayoutParams(lp);
        ImageView cover = ui.art(52);
        cover.setBackground(ui.shape(RAISED, 8));
        cover.setClipToOutline(true);
        ui.artwork.load(cover, version.sample(), 180);
        row.addView(cover);

        LinearLayout info = ui.column();
        info.setPadding(ui.dp(10), 0, 0, 0);
        String composer = "other_classical".equals(work.composerKey) ? ""
                : ClassicalMeta.composerProfile(work.composerKey, work.composer).primaryName;
        String meta = version.tracks.size() + " 轨";
        if (version.totalDurationSeconds > 0) meta += " · " + durationText(version.totalDurationSeconds);
        boolean current = isEditionPlaying(version);
        String heading;
        if (pick != null) {
            heading = (current ? "当前录音" : "推荐录音") + (composer.isEmpty() ? "" : " · " + composer);
        } else {
            heading = (current ? "当前录音 · " : "") + (composer.isEmpty() ? "" : composer + " · ") + meta;
        }
        info.addView(ui.single(heading, 11, GOLD, true));
        String workTitle = pick == null ? work.title : pick.title;
        TextView title = ui.text(workTitle, 14, INK, true);
        title.setTypeface(SERIF_BOLD);
        title.setMaxLines(3);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPadding(0, ui.dp(2), 0, ui.dp(2));
        info.addView(title);
        String album = version.album.isEmpty() ? version.performerLine : version.album;
        if (version.rehearsal()) album = "排练 · " + album;
        if (pick != null) info.addView(ui.single(meta, 11, MUTED, false));
        if (artist == null && !version.performerLine.isEmpty() && !version.performerLine.equals(album)) {
            info.addView(ui.lines(version.performerLine, 12, INK, false, 2));
        }
        info.addView(ui.lines(album, 12, MUTED, false, 2));
        addReleaseLine(info, version);
        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        row.setOnClickListener(v -> {
            if (artist != null) performerEditions.put(artist.key + "\0" + work.key, version.sample().id);
            openWork(guide.index.display(work), false, artist == null ? guide.index.selectionKey(version) : null);
        });
        String performer = artist == null ? version.performerLine : artists.name(artist);
        Button play = ui.iconButton("play", "播放 " + workTitle + "，" + performer + "，" + album,
                () -> {
                    if (pick == null) ui.catalogueScreens.playList(version.tracks, 0, false);
                    else ui.catalogueScreens.playTrackInList(version.tracks, 0);
                });
        if (pick != null) {
            play.setBackground(ui.shape(GOLD, 24));
            play.setForeground(new PlayerIcon("play", ON_ACCENT, ui.dp(20)));
        }
        row.addView(play, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        return row;
    }

    // ───────────── Sub-Tab 3: Classical Albums ─────────────

    private void selectReleaseLabel() {
        ClassicalRelease.Index index = releases;
        String[] choices = new String[index.labels.size() + 1];
        choices[0] = "全部专辑";
        for (int i = 0; i < index.labels.size(); i++) {
            String name = index.labels.get(i);
            choices[i + 1] = name + " · " + index.byLabel.get(name).size() + " 个录音";
        }
        new AlertDialog.Builder(ui).setTitle("按厂牌浏览")
                .setSingleChoiceItems(choices, 0, (dialog, position) -> {
                    dialog.dismiss();
                    clearSearch();
                    if (position > 0) filters = Collections.singletonMap(Field.LABEL,
                            Collections.singleton(index.labels.get(position - 1)));
                    ui.render();
                }).setNegativeButton("取消", null).show();
    }

    private void renderClassicalAlbums(ClassicalMeta.Catalogue cat) {
        // Keep the view-mode switcher neatly left-grouped next to the count so the floating AI button never overlaps it
        LinearLayout top = ui.row();
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(ui.dp(2), 0, ui.dp(2), ui.dp(8));

        if (!releases.labels.isEmpty()) {
            Button picker = ui.pill("厂牌 · " + releases.labels.size(), false, this::selectReleaseLabel);
            picker.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null,
                    new PlayerIcon("down", GOLD, ui.dp(14)), null);
            picker.setCompoundDrawablePadding(ui.dp(5));
            picker.setSingleLine(true);
            picker.setEllipsize(TextUtils.TruncateAt.END);
            picker.setContentDescription("按厂牌浏览");
            top.addView(picker, new LinearLayout.LayoutParams(0, ui.dp(40), 1));
        }
        List<AlbumViews.Item> items = new ArrayList<>(cat.albums.size());
        for (LocalLibrary.LocalGroup group : cat.albums) items.add(ui.localScreens.albumItem(group));
        if (releases.labels.isEmpty()) top.addView(ui.single("共 " + items.size() + " 张古典专辑", 12, MUTED, false));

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
        boolean isCurrent = currentTrackId() == track.id;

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
        info.setPadding(ui.dp(4), ui.dp(4), ui.dp(6), ui.dp(4));
        TextView titleView = ui.lines(cleanTitle, 13, isCurrent ? GOLD : INK, isCurrent, 3);
        info.addView(titleView);
        if (subArtist != null && !subArtist.isEmpty()) {
            info.addView(ui.lines(subArtist, 10, MUTED, false, 2));
        }
        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        row.setOnClickListener(v -> play.run());
        ui.longPressToInspect(row, "乐章信息", () -> cleanTitle, () -> subArtist);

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
    private void addWorkDownload(LinearLayout parent, List<TidalClient.Track> tracks, String title) {
        if (tracks.isEmpty() || PureLocal.on(ui)) return;
        TidalClient.Track first = tracks.get(0);
        if (!first.isWebdav() || !MediaServerClient.isMediaServerStreamUrl(ui, first.webdavUrl)) return;
        parent.addView(ui.action("加入云端歌单", "按顺序加入全部乐章", () -> CloudPlaylists.choose(ui, tracks)));
        if (!MediaServerClient.canDownload(ui)) return;
        Set<Long> ids = CloudOfflineCache.cachedIds(ui);
        List<TidalClient.Track> missing = new ArrayList<>();
        for (TidalClient.Track t : tracks) if (!CloudOfflineCache.isCachedId(ids, t)) missing.add(t);
        String label = missing.isEmpty() ? "✓ 此版本已下载" : missing.size() == tracks.size()
                ? "下载此版本 · " + tracks.size() + " 个乐章" : "补全此版本 · 缺 " + missing.size() + " 个乐章";
        parent.addView(ui.action(label, label, () -> {
            if (missing.isEmpty()) new DownloadCenter(ui).savedLibrary(CloudMusicKind.CLASSICAL);
            else CloudOfflineCache.cacheTracksAsync(ui, missing, title);
        }));
    }

    boolean renderAlbumWithWorks(List<TidalClient.Track> tracks) {
        List<ClassicalMeta.WorkBlock> blocks = ClassicalMeta.groupAlbumByWork(tracks);
        if (blocks.isEmpty()) return false;

        // Album-level PDF Booklet strip in cloud mode
        if (!PureLocal.on(ui) && MediaServerClient.isActive(ui) && !tracks.isEmpty() && tracks.get(0).id < 0) {
            String albBkKey = "alb:" + tracks.get(0).id;
            List<ClassicalRoonHelper.BookletInfo> bks = bookletCache.get(albBkKey);
            if (bks == null) {
                fetchBookletsAsync(albBkKey, tracks);
            } else if (!bks.isEmpty()) {
                Button bkBtn = ui.secondary(
                        bks.size() > 1 ? "📖 唱片小册子 (" + bks.size() + " 份 PDF)" : "📖 唱片小册子 · " + bks.get(0).name,
                        () -> openBookletChooser(bks));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                lp.bottomMargin = ui.dp(8);
                ui.content.addView(bkBtn, lp);
            }
        }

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
                addWorkDownload(booklet, block.tracks, block.workTitle);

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
        int topColor = SELECTED_SURFACE;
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
        HorizontalScrollView scroll = ui.pills(labels.toArray(new String[0]), values.indexOf(activeValue),
                index -> onChoose.choose(values.get(index)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = ui.dp(8);
        scroll.setLayoutParams(lp);
        return scroll;
    }

    private HorizontalScrollView editionSortBar() {
        ClassicalRoonHelper.EditionSort[] values = ClassicalRoonHelper.EditionSort.values();
        String[] labels = new String[values.length];
        int activeIdx = 0;
        for (int i = 0; i < values.length; i++) {
            labels[i] = values[i].label;
            if (values[i] == editionSort) activeIdx = i;
        }
        HorizontalScrollView scroll = ui.pills(labels, activeIdx, idx -> {
            editionSort = values[idx];
            ui.render();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = ui.dp(8);
        lp.bottomMargin = ui.dp(2);
        scroll.setLayoutParams(lp);
        return scroll;
    }

    private String recordingKeyForNote(ClassicalMeta.PerformanceEntry perf) {
        if (perf == null) return "";
        if (perf.key != null && !perf.key.isEmpty()) return perf.key;
        return perf.album == null ? "" : perf.album.toLowerCase(Locale.ROOT).trim();
    }

    private ClassicalRoonHelper.RecordingNote lookupNote(String workKey, ClassicalMeta.PerformanceEntry perf) {
        if (workKey == null || perf == null) return null;
        String rk = recordingKeyForNote(perf);
        ClassicalRoonHelper.RecordingNote direct = recordingNotes.get(ClassicalRoonHelper.noteStorageKey(workKey, rk));
        if (direct != null) return direct;
        String albKey = perf.album == null ? "" : perf.album.toLowerCase(Locale.ROOT).trim();
        if (!albKey.isEmpty() && !albKey.equals(rk)) {
            return recordingNotes.get(ClassicalRoonHelper.noteStorageKey(workKey, albKey));
        }
        return null;
    }

    private void ensureLocalNotesLoaded() {
        if (notesMode == 0 && notesLoaded) return;
        notesMode = 0;
        recordingNotes.clear();
        String raw = ui.getApplicationContext()
                .getSharedPreferences(LOCAL_NOTES_PREFS, android.content.Context.MODE_PRIVATE)
                .getString(LOCAL_NOTES_KEY, "{}");
        recordingNotes.putAll(decodeLocalNotesJson(raw));
        notesLoaded = true;
    }

    private void saveLocalNotesToPrefs() {
        String encoded = encodeLocalNotesJson(recordingNotes);
        ui.getApplicationContext()
                .getSharedPreferences(LOCAL_NOTES_PREFS, android.content.Context.MODE_PRIVATE)
                .edit()
                .putString(LOCAL_NOTES_KEY, encoded)
                .apply();
    }

    static String encodeLocalNotesJson(Map<String, ClassicalRoonHelper.RecordingNote> map) {
        org.json.JSONObject root = new org.json.JSONObject();
        if (map != null) {
            for (Map.Entry<String, ClassicalRoonHelper.RecordingNote> e : map.entrySet()) {
                ClassicalRoonHelper.RecordingNote n = e.getValue();
                if (n == null || n.isEmpty()) continue;
                try {
                    root.put(e.getKey(), new org.json.JSONObject()
                            .put("workKey", n.workKey)
                            .put("recordingKey", n.recordingKey)
                            .put("note", n.note)
                            .put("rating", n.rating)
                            .put("updatedAt", n.updatedAt)
                            .put("workTitle", n.workTitle)
                            .put("composer", n.composer)
                            .put("performerLine", n.performerLine)
                            .put("album", n.album));
                } catch (org.json.JSONException ignored) {}
            }
        }
        return root.toString();
    }

    static Map<String, ClassicalRoonHelper.RecordingNote> decodeLocalNotesJson(String raw) {
        Map<String, ClassicalRoonHelper.RecordingNote> out = new LinkedHashMap<>();
        if (raw == null || raw.trim().isEmpty()) return out;
        try {
            org.json.JSONObject root = new org.json.JSONObject(raw);
            java.util.Iterator<String> keys = root.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                org.json.JSONObject o = root.optJSONObject(k);
                if (o == null) continue;
                String wk = o.optString("workKey", "");
                String rk = o.optString("recordingKey", "");
                if (wk.isEmpty() || rk.isEmpty()) continue;
                ClassicalRoonHelper.RecordingNote rn = new ClassicalRoonHelper.RecordingNote(
                        wk, rk,
                        o.optString("note", ""),
                        o.optInt("rating", 0),
                        o.optLong("updatedAt", 0L),
                        o.optString("workTitle", ""),
                        o.optString("composer", ""),
                        o.optString("performerLine", ""),
                        o.optString("album", ""));
                if (!rn.isEmpty()) out.put(ClassicalRoonHelper.noteStorageKey(wk, rk), rn);
            }
        } catch (org.json.JSONException ignored) {}
        return out;
    }

    private void refreshNotesAsync(boolean force) {
        if (PureLocal.on(ui) || !MediaServerClient.isActive(ui)) {
            ensureLocalNotesLoaded();
            return;
        }
        if ((!force && notesLoaded && notesMode == 1) || notesLoading) return;
        notesMode = 1;
        notesLoading = true;
        ui.worker.execute(() -> {
            try {
                Map<String, ClassicalRoonHelper.RecordingNote> fetched = MediaServerClient.fetchClassicalNotes(ui);
                if (notesMode == 1) {
                    recordingNotes.clear();
                    recordingNotes.putAll(fetched);
                    notesLoaded = true;
                }
                ui.runOnUiThread(() -> {
                    if (ui.page == Page.CLASSICAL) ui.render();
                });
            } catch (Exception ignored) {
            } finally {
                notesLoading = false;
            }
        });
    }

    private void showRecordingNoteDialog(ClassicalMeta.WorkEntry work, ClassicalMeta.PerformanceEntry perf) {
        String rk = recordingKeyForNote(perf);
        ClassicalRoonHelper.RecordingNote existing = lookupNote(work.key, perf);
        final int[] chosenRating = {existing == null ? 0 : existing.rating};

        LinearLayout box = ui.column();
        box.setPadding(ui.dp(18), ui.dp(10), ui.dp(18), ui.dp(6));

        String subText = (perf.performerLine.isEmpty() ? perf.album : perf.performerLine + " · " + perf.album);
        TextView sub = ui.lines(subText, 12, MUTED, false, 2);
        sub.setPadding(0, 0, 0, ui.dp(10));
        box.addView(sub);

        LinearLayout starRow = ui.row();
        starRow.setGravity(Gravity.CENTER_VERTICAL);
        starRow.addView(ui.single("评分：", 12, MUTED, false));
        TextView[] starViews = new TextView[5];
        Runnable paintStars = () -> {
            for (int i = 0; i < 5; i++) {
                boolean active = (i + 1) <= chosenRating[0];
                starViews[i].setText(active ? "★" : "☆");
                starViews[i].setTextColor(active ? GOLD : MUTED);
            }
        };
        for (int i = 0; i < 5; i++) {
            final int score = i + 1;
            TextView sv = ui.single("☆", 22, MUTED, true);
            sv.setPadding(ui.dp(5), ui.dp(2), ui.dp(5), ui.dp(2));
            sv.setOnClickListener(v -> {
                chosenRating[0] = (chosenRating[0] == score) ? 0 : score;
                paintStars.run();
            });
            starViews[i] = sv;
            starRow.addView(sv);
        }
        paintStars.run();
        LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(-1, -2);
        srLp.bottomMargin = ui.dp(10);
        box.addView(starRow, srLp);

        EditText input = new EditText(ui);
        input.setHint("写下你对这一版录音的听感（如：慢板张力极佳、弦乐通透…）");
        input.setMinLines(3);
        input.setMaxLines(6);
        input.setTextColor(INK);
        input.setHintTextColor(MUTED);
        input.setText(existing == null ? "" : existing.note);
        box.addView(input, new LinearLayout.LayoutParams(-1, -2));

        AlertDialog.Builder dlg = new AlertDialog.Builder(ui)
                .setTitle("📝 私人听感笔记")
                .setView(box)
                .setNegativeButton("取消", null)
                .setNeutralButton("清除", (d, w) -> persistRecordingNote(work, perf, rk, "", 0))
                .setPositiveButton("保存", (d, w) -> persistRecordingNote(work, perf, rk, input.getText().toString().trim(), chosenRating[0]));
        dlg.show();
    }

    private void persistRecordingNote(ClassicalMeta.WorkEntry work, ClassicalMeta.PerformanceEntry perf,
                                      String rk, String noteText, int rating) {
        String storageKey = ClassicalRoonHelper.noteStorageKey(work.key, rk);
        boolean cloud = !PureLocal.on(ui) && MediaServerClient.isActive(ui);
        if (!cloud) {
            ensureLocalNotesLoaded();
            if (noteText.isEmpty() && rating == 0) recordingNotes.remove(storageKey);
            else recordingNotes.put(storageKey, new ClassicalRoonHelper.RecordingNote(
                    work.key, rk, noteText, rating, System.currentTimeMillis() / 1000L,
                    work.title, work.composer, perf.performerLine, perf.album));
            saveLocalNotesToPrefs();
            ui.toast(noteText.isEmpty() && rating == 0 ? "已清除本机听感笔记" : "已保存本机听感笔记");
            ui.render();
            return;
        }
        ui.worker.execute(() -> {
            try {
                ClassicalRoonHelper.RecordingNote saved = MediaServerClient.saveClassicalRecordingNote(ui, work.key, rk, noteText, rating);
                ClassicalRoonHelper.RecordingNote enriched = new ClassicalRoonHelper.RecordingNote(
                        saved.workKey, saved.recordingKey, saved.note, saved.rating, saved.updatedAt,
                        work.title, work.composer, perf.performerLine, perf.album);
                if (enriched.isEmpty()) recordingNotes.remove(storageKey);
                else recordingNotes.put(storageKey, enriched);
                ui.runOnUiThread(() -> {
                    ui.toast(enriched.isEmpty() ? "已清除听感笔记" : "已保存听感笔记");
                    ui.render();
                });
            } catch (Exception e) {
                ui.runOnUiThread(() -> ui.toast("保存失败：" + e.getMessage()));
            }
        });
    }

    private void showNotesHubDialog(ClassicalMeta.Catalogue cat) {
        boolean cloud = !PureLocal.on(ui) && MediaServerClient.isActive(ui);
        if (!cloud) ensureLocalNotesLoaded();
        List<ClassicalRoonHelper.RecordingNote> list = new ArrayList<>(recordingNotes.values());
        list.sort((a, b) -> Long.compare(b.updatedAt, a.updatedAt));
        if (list.isEmpty()) {
            ui.toast("暂无听感笔记，可在任意作品录音卡片点击「笔记」记录");
            if (cloud) refreshNotesAsync(true);
            return;
        }
        String[] labels = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            ClassicalRoonHelper.RecordingNote n = list.get(i);
            String title = n.workTitle.isEmpty() ? n.workKey : n.workTitle;
            String stars = n.rating > 0 ? ClassicalRoonHelper.starsText(n.rating) + " " : "";
            String sub = n.note.isEmpty() ? n.performerLine : n.note;
            labels[i] = stars + title + (sub.isEmpty() ? "" : "\n" + sub);
        }
        new AlertDialog.Builder(ui)
                .setTitle("📝 我的古典听感笔记 (" + list.size() + ")")
                .setItems(labels, (d, which) -> {
                    ClassicalRoonHelper.RecordingNote picked = list.get(which);
                    if (cat != null && cat.workByKey.containsKey(picked.workKey)) {
                        ui.pushCurrentForBack();
                        workKey = picked.workKey;
                        composerKey = performerKey = null;
                        comparingWorkKey = null;
                        ui.render();
                    } else {
                        ui.toast("当前曲库中未找到对应作品：" + picked.workTitle);
                    }
                })
                .setPositiveButton("关闭", null)
                .show();
    }

    private void fetchBookletsAsync(String cacheKey, List<TidalClient.Track> tracks) {
        if (tracks == null || tracks.isEmpty() || !bookletInFlight.add(cacheKey)) return;
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < Math.min(tracks.size(), 6); i++) {
            long id = tracks.get(i).id;
            if (id < 0) ids.add(id);
        }
        if (ids.isEmpty()) {
            bookletInFlight.remove(cacheKey);
            return;
        }
        ui.worker.execute(() -> {
            try {
                List<ClassicalRoonHelper.BookletInfo> found = MediaServerClient.fetchAlbumBooklets(ui, ids);
                bookletCache.put(cacheKey, found);
                if (!found.isEmpty()) {
                    ui.runOnUiThread(() -> {
                        if (ui.page == Page.CLASSICAL || ui.page == Page.LOCAL) ui.render();
                    });
                }
            } catch (Exception ignored) {
                // Never cache empty list on network failure so the next visit retries cleanly.
            } finally {
                bookletInFlight.remove(cacheKey);
            }
        });
    }

    private void openBookletChooser(List<ClassicalRoonHelper.BookletInfo> booklets) {
        BookletPdfViewer.chooseAndOpen(ui, booklets);
    }

    private void launchBookletPdf(ClassicalRoonHelper.BookletInfo booklet) {
        BookletPdfViewer.open(ui, booklet);
    }

    private void renderRelatedWorksSection(ClassicalMeta.Catalogue cat, ClassicalMeta.WorkEntry work) {
        ClassicalRoonHelper.RelatedWorks rel = ClassicalRoonHelper.buildRelated(cat, work);
        if (rel.isEmpty()) return;

        LinearLayout wrap = ui.column();
        wrap.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        wrap.setBackground(surfaceCardBg(14));
        LinearLayout.LayoutParams wLp = new LinearLayout.LayoutParams(-1, -2);
        wLp.topMargin = ui.dp(12);
        wrap.setLayoutParams(wLp);

        TextView head = ui.single("🧭 馆藏延伸漫游", 14, GOLD, true);
        head.setPadding(0, 0, 0, ui.dp(8));
        wrap.addView(head);

        if (!rel.sameComposer.isEmpty()) {
            addRelatedGroup(wrap, "同作曲家馆藏代表作", rel.sameComposer);
        }
        if (!rel.samePerformer.isEmpty()) {
            String role = rel.performerRole.isEmpty() ? "" : " (" + rel.performerRole + ")";
            addRelatedGroup(wrap, rel.performerName + role + " 的其他录音", rel.samePerformer);
        }
        if (!rel.samePeer.isEmpty()) {
            addRelatedGroup(wrap, rel.samePeerTitle, rel.samePeer);
        }
        ui.content.addView(wrap);
    }

    private void addRelatedGroup(LinearLayout parent, String heading, List<ClassicalMeta.WorkEntry> works) {
        TextView sub = ui.single(heading, 12, MUTED, true);
        sub.setPadding(0, ui.dp(6), 0, ui.dp(4));
        parent.addView(sub);

        HorizontalScrollView scroll = new HorizontalScrollView(ui);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = ui.row();
        for (int i = 0; i < works.size(); i++) {
            ClassicalMeta.WorkEntry rw = works.get(i);
            LinearLayout card = ui.column();
            card.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
            card.setBackground(ui.shapeWithStroke(RAISED, BORDER, 1, 10));
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(ui.dp(196), -2);
            if (i > 0) cLp.leftMargin = ui.dp(8);
            card.setLayoutParams(cLp);

            TextView wt = ui.lines(rw.title, 13, INK, true, 2);
            card.addView(wt);
            String meta = rw.composer + (rw.performances.size() > 1 ? " · " + rw.performances.size() + " 版" : "");
            TextView wm = ui.single(meta, 11, MUTED, false);
            wm.setPadding(0, ui.dp(3), 0, 0);
            card.addView(wm);
            card.setOnClickListener(v -> {
                ui.pushCurrentForBack();
                workKey = rw.key;
                composerKey = performerKey = null;
                comparingWorkKey = null;
                editionSort = ClassicalRoonHelper.EditionSort.DEFAULT;
                ui.render();
            });
            row.addView(card);
        }
        scroll.addView(row);
        parent.addView(scroll, new LinearLayout.LayoutParams(-1, -2));
    }
}
