package com.tidalgui.player;

import android.app.AlertDialog;
import android.text.TextUtils;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.media3.common.util.UnstableApi;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.TimeZone;

import static com.tidalgui.player.ListeningRoomColors.GOLD;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/** Part of {@link MainActivity}: 播放页「接下来听」与首页「为你推荐」。离线按本地数据推荐，有网时 AI 润色。 */
@UnstableApi
final class ForYouScreens {
    private static final int SUGGESTIONS = 3;
    private static final int AI_CANDIDATES = 15;
    private static final int SHELF_ALBUMS = 10;

    final MainActivity ui;
    private final Random random = new Random();
    /** Songs already offered for the current track, so 「换一批」 shows new ones. */
    private final Set<Long> offered = new HashSet<>();
    private long offeredFor = Long.MIN_VALUE;
    private String offeredUser;

    private String shelvesKey = "";
    private List<Recommender.Shelf> shelves = new ArrayList<>();
    private String pendingShelves;
    private LocalLibrary shelvesLibrary;
    private String shelvesAccount;
    private java.lang.ref.WeakReference<LinearLayout> shelvesTarget;
    private final java.util.Map<String, java.lang.ref.WeakReference<TextView>> titleRequests = new java.util.HashMap<>();
    private final java.util.Map<String, String> titles = new java.util.HashMap<>();

    ForYouScreens(MainActivity ui) {
        this.ui = ui;
    }

    // --- 播放页「接下来听」 ---

    /** The small 「✨ 换一首」 link beside 「下一首」 on Now Playing. */
    TextView suggestButton() {
        TextView link = ui.text("✨ 换一首", 10, GOLD, false);
        link.setPadding(ui.dp(8), ui.dp(4), ui.dp(4), ui.dp(4));
        link.setContentDescription("换一首：推荐接下来听的歌");
        link.setOnClickListener(view -> suggestNext());
        return link;
    }

    void suggestNext() {
        if (ui.remoteScreens.remoteMode()) {
            ui.toast("遥控其他设备时，推荐只用于本机播放");
            return;
        }
        TidalClient.Track current = ui.playback == null ? null : ui.playback.current();
        if (current == null) {
            ui.toast("先播放一首歌，再换下一首");
            return;
        }
        CloudPersonal.Selection source = new CloudPersonal.Selection(ui.playback);
        if (current.id != offeredFor || !java.util.Objects.equals(source.user, offeredUser)) {
            offeredUser = source.user;
            offered.clear();
            offeredFor = current.id;
        }
        LinearLayout rows = ui.column();
        rows.setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(4));
        TextView status = ui.text("正在从你的曲库里挑选…", 13, MUTED, false);
        rows.addView(status);
        AlertDialog dialog = new AlertDialog.Builder(ui).setTitle("接下来听什么")
                .setView(rows).setNegativeButton("关闭", null).setNeutralButton("换一批", null).show();
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> fill(dialog, rows, current, source));
        fill(dialog, rows, current, source);
    }

    private void fill(AlertDialog dialog, LinearLayout rows, TidalClient.Track current, CloudPersonal.Selection source) {
        if (!source.current(ui.playback)) { dialog.dismiss(); return; }
        List<TidalClient.Track> queue = new ArrayList<>(ui.playback.queue);
        int index = Math.max(0, ui.playback.index);
        List<TidalClient.Track> seeds = new ArrayList<>(queue.subList(Math.max(0, index - 2), Math.min(queue.size(), index + 1)));
        Set<Long> exclude = new HashSet<>(offered);
        for (TidalClient.Track t : queue) exclude.add(t.id);
        LocalLibrary library = source.library;
        Button more = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        more.setEnabled(false);
        ui.worker.execute(() -> {
            List<TidalClient.Track> eligible = source.recommendations(library.search("", null), exclude);
            AutoDj.Signals signals = source.signals(ui);
            List<AutoDj.Candidate> pool = Recommender.nextPool(seeds, exclude, eligible, signals, random);
            List<Recommender.Suggestion> picks = Recommender.pickNext(pool, current, SUGGESTIONS);
            ui.handler.post(() -> {
                if (ui.isDestroyed() || !dialog.isShowing()) return;
                show(dialog, rows, source, picks, AiProxy.available(ui) && !pool.isEmpty() ? "AI 正在挑选…" : null);
                more.setEnabled(!picks.isEmpty());
            });
            if (picks.isEmpty() || !AiProxy.available(ui)) return;
            List<AutoDj.Candidate> top = new ArrayList<>(pool.subList(0, Math.min(AI_CANDIDATES, pool.size())));
            List<Recommender.Suggestion> chosen;
            try {
                JSONObject request = new JSONObject()
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user")
                                .put("content", Recommender.nextPrompt(current, top, SUGGESTIONS))))
                        .put("temperature", 0.6).put("max_tokens", 400);
                chosen = Recommender.parseNext(AiProxy.chat(ui, request).optString("content"), top, current, SUGGESTIONS);
            } catch (Exception problem) {
                chosen = new ArrayList<>();
            }
            // Fill up from the library picks when the AI returns fewer.
            for (Recommender.Suggestion s : picks) {
                if (chosen.size() >= SUGGESTIONS) break;
                boolean dup = false;
                for (Recommender.Suggestion c : chosen) dup |= c.track.id == s.track.id;
                if (!dup) chosen.add(s);
            }
            List<Recommender.Suggestion> result = chosen;
            ui.handler.post(() -> {
                if (ui.isDestroyed() || !dialog.isShowing()) return;
                show(dialog, rows, source, result, null);
            });
        });
    }

    private void show(AlertDialog dialog, LinearLayout rows, CloudPersonal.Selection source,
                      List<Recommender.Suggestion> candidates, String note) {
        if (!source.current(ui.playback)) { dialog.dismiss(); return; }
        List<Recommender.Suggestion> picks = new ArrayList<>();
        for (Recommender.Suggestion pick : candidates) if (source.allows(pick.track)) picks.add(pick);
        rows.removeAllViews();
        if (picks.isEmpty()) {
            rows.addView(ui.text("曲库里暂时没有合适的下一首了。", 13, MUTED, false));
            return;
        }
        for (Recommender.Suggestion s : picks) {
            offered.add(s.track.id);
            LinearLayout row = ui.column();
            row.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
            row.setBackground(ui.shape(SURFACE, 10));
            TextView title = ui.text(s.track.title, 14, INK, true);
            title.setSingleLine();
            title.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(title);
            TextView by = ui.text(s.track.artist + (s.track.album.isEmpty() ? "" : " · " + s.track.album), 12, MUTED, false);
            by.setSingleLine();
            by.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(by);
            if (!s.reason.isEmpty()) row.addView(ui.text(s.reason, 12, GOLD, false));
            row.setContentDescription("设为下一首：" + s.track.title);
            row.setOnClickListener(view -> {
                if (!source.current(ui.playback) || !source.allows(s.track)) {
                    dialog.dismiss();
                    return;
                }
                ui.playback.enqueue(s.track, true);
                ui.toast("已设为下一首：" + s.track.title);
                dialog.dismiss();
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
            params.topMargin = ui.dp(8);
            rows.addView(row, params);
        }
        if (note != null) {
            TextView hint = ui.text(note, 11, MUTED, false);
            hint.setPadding(0, ui.dp(8), 0, 0);
            rows.addView(hint);
        }
    }

    // --- 首页「为你推荐」 ---

    /** Refresh just this block. A late recommendation must never rebuild an unrelated page. */
    void homeShelves(LocalLibrary library, String account) {
        if (library == null || library.size() == 0 || ui.playback == null
                || library == ui.playback.mediaServerLibrary) return;
        if (library != shelvesLibrary || !account.equals(shelvesAccount)) {
            shelvesLibrary = library;
            shelvesAccount = account;
            shelvesKey = "";
            pendingShelves = null;
            shelves = new ArrayList<>();
        }
        long now = System.currentTimeMillis();
        TimeZone zone = TimeZone.getDefault();
        Recommender.Bucket bucket = Recommender.bucket(ListeningStats.hourOf(now, zone));
        long revision = library.revision();
        String key = shelfKey(bucket, now, revision);
        LinearLayout target = ui.column();
        ui.content.addView(target);
        shelvesTarget = new java.lang.ref.WeakReference<>(target);
        if (key.equals(shelvesKey)) {
            pendingShelves = null;
            drawShelves(target, bucket, now);
            return;
        }
        if (key.equals(pendingShelves)) return;
        pendingShelves = key;
        ServerProfiles.Profile owner = ServerProfiles.current();
        ui.worker.execute(() -> {
            List<TidalClient.Track> tracks = library.search("", null);
            List<ListeningLog.Entry> entries = ListeningLog.get(ui).entries();
            List<Recommender.Shelf> computed = new ArrayList<>();
            Recommender.Shelf now2 = Recommender.forNow(tracks, entries, now, zone, SHELF_ALBUMS);
            if (now2.albums.size() >= 3) computed.add(now2);
            if (Thread.currentThread().isInterrupted() || !owner.active()) return;
            if (entries.size() >= 4) { // At least two plays per album and two distinct albums.
                Recommender.Shelf old = Recommender.longUnplayed(tracks, entries, now, 30, SHELF_ALBUMS);
                if (old.albums.size() >= 2) computed.add(old);
            }
            ui.handler.post(() -> {
                if (ui.isDestroyed() || ui.isFinishing() || pendingShelves != key || !owner.active()) return;
                pendingShelves = null;
                if (shelvesLibrary != library || library.revision() != revision) return;
                shelves = computed;
                shelvesKey = shelfKey(bucket, now, revision);
                LinearLayout current = shelvesTarget.get();
                if (ui.page == Page.HOME && ui.activeLibrary() == library && current != null
                        && current.getParent() == ui.content) drawShelves(current, bucket, now);
            });
        });
    }

    private String shelfKey(Recommender.Bucket bucket, long now, long revision) {
        return String.format(Locale.ROOT, "%s|%tF|%d|%d", bucket.name, now, revision, ListeningLog.get(ui).sizeIfLoaded());
    }

    private void drawShelves(LinearLayout target, Recommender.Bucket bucket, long now) {
        for (Recommender.Shelf shelf : shelves) {
            List<LocalLibrary.LocalGroup> groups = new ArrayList<>();
            for (List<TidalClient.Track> album : shelf.albums) {
                LocalLibrary.LocalGroup group = LocalLibrary.groupFor(album.get(0), 1);
                group.members.addAll(album);
                groups.add(group);
            }
            TextView heading = ui.homeScreens.groupShelf(target, shelf.title, null, groups,
                    "home-recommend-" + shelf.title, true);
            if (heading != null && !shelf.title.equals("好久没听")) shelfTitle(heading, shelf, bucket, now);
        }
    }

    /** Title disk reads and optional generation stay off the first-paint path. */
    private void shelfTitle(TextView heading, Recommender.Shelf shelf, Recommender.Bucket bucket, long now) {
        String source = ServerProfiles.origin() + (shelvesLibrary == ui.playback.mediaServerLibrary
                ? "|cloud|" + shelvesAccount : "|local");
        String key = AiNotes.cacheKey("shelf", String.format(Locale.ROOT, "%tF", now),
                source + "|" + bucket.name + "|" + shelf.personal);
        String known = titles.get(key);
        if (known != null) {
            heading.setText(known);
            return;
        }
        if (titleRequests.put(key, new java.lang.ref.WeakReference<>(heading)) != null) return;
        ui.worker.execute(() -> {
            String title = AiNotes.read(ui, key);
            boolean generate = title == null && ServerProfiles.current().active() && !PureLocal.on(ui) && AiProxy.available(ui);
            if (generate) {
                try {
                    JSONObject request = new JSONObject()
                            .put("messages", new JSONArray().put(new JSONObject().put("role", "user")
                                    .put("content", Recommender.shelfTitlePrompt(shelf, bucket))))
                            .put("temperature", 0.8).put("max_tokens", 60);
                    title = Recommender.parseShelfTitle(AiProxy.chat(ui, request).optString("content"));
                    if (title != null) AiNotes.write(ui, key, title);
                } catch (Exception ignored) {
                    // Keep the plain title.
                }
            }
            String result = title == null ? null : bucket.name + " · " + title;
            ui.handler.post(() -> {
                if (ui.isDestroyed() || ui.isFinishing()) return;
                TextView current = titleRequests.remove(key).get();
                if (result == null) {
                    // A failed online attempt should not send another prompt on every visit.
                    if (generate) titles.put(key, shelf.title);
                    return;
                }
                titles.put(key, result);
                if (current != null && current.isAttachedToWindow()) current.setText(result);
            });
        });
    }

    // --- 曲库自然语言搜索 ---

    /** Searches being answered by AI now, and ones that failed this session. */
    private final Set<String> searching = new HashSet<>();
    private final Set<String> searchFailed = new HashSet<>();

    private String searchKey(String query, LocalLibrary library) {
        String scope = String.valueOf(library.size());
        if (library == ui.playback.mediaServerLibrary)
            scope += "|" + ServerProfiles.origin() + "|" + CloudPersonal.account(ui);
        return AiNotes.cacheKey("nlsearch", query.trim().toLowerCase(Locale.ROOT), scope);
    }

    /**
     * Local search for a description ("适合深夜的钢琴"): shows the AI's picks when known (cached results work
     * offline); with no literal match it asks AI right away, otherwise it offers a 「用 AI 理解」 link above
     * the literal results. Returns true when the page is complete without the literal results.
     */
    boolean naturalSearch(String query, boolean literalEmpty) {
        if (ui.playback == null || !LibrarySearch.looksNatural(query)) return false;
        LocalLibrary library = ui.activeLibrary();
        String key = searchKey(query, library);
        String cached = AiNotes.read(ui, key);
        LibrarySearch.Result result = cached == null ? null : LibrarySearch.Result.parse(cached);
        if (result != null) {
            showSearchResult(result, library);
            return literalEmpty;
        }
        if (searchFailed.contains(key) || !AiProxy.available(ui)) return false;
        if (literalEmpty) {
            startSearch(query, key, library);
            ui.empty("✨ 正在用 AI 理解「" + query + "」", "在你的曲库里按意思挑选，稍等片刻…");
            return true;
        }
        LinearLayout offer = ui.row();
        offer.setPadding(ui.dp(12), ui.dp(8), ui.dp(8), ui.dp(8));
        offer.setBackground(ui.shape(SURFACE, 12));
        TextView hint = ui.text("「" + query + "」像是一句描述", 13, MUTED, false);
        offer.addView(hint, new LinearLayout.LayoutParams(0, -2, 1));
        offer.addView(ui.action("✨ 用 AI 理解", "用 AI 按意思搜索曲库", () -> {
            startSearch(query, key, library);
            ui.render();
        }));
        ui.content.addView(offer);
        return false;
    }

    private void startSearch(String query, String key, LocalLibrary library) {
        if (!searching.add(key)) return;
        CloudPersonal.Selection source = new CloudPersonal.Selection(ui.playback);
        ui.worker.execute(() -> {
            LibrarySearch.Result result = null;
            try {
                List<TidalClient.Track> candidates = source.recommendations(library.search("", null), java.util.Collections.emptySet());
                List<List<TidalClient.Track>> albums = LibrarySearch.albums(candidates);
                JSONObject request = new JSONObject()
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user")
                                .put("content", LibrarySearch.prompt(query, albums))))
                        .put("temperature", 0.3).put("max_tokens", 900);
                result = LibrarySearch.parse(AiProxy.chat(ui, request).optString("content"), albums);
                if (result != null) AiNotes.write(ui, key, result.json());
            } catch (Exception problem) {
                android.util.Log.i("ForYou", "natural search unavailable: " + problem.getMessage());
            }
            boolean ok = result != null;
            ui.handler.post(() -> {
                searching.remove(key);
                if (!source.current(ui.playback)) return;
                // A network problem may pass; anything else is not retried this session.
                if (!ok && AiProxy.reachable(ui)) searchFailed.add(key);
                if (!ok) ui.toast("AI 没能理解这次搜索，已显示普通搜索结果");
                if (!ui.isDestroyed() && ui.page == Page.SEARCH && query.equals(ui.term)) ui.render();
            });
        });
    }

    private void showSearchResult(LibrarySearch.Result result, LocalLibrary library) {
        CloudPersonal.Selection source = new CloudPersonal.Selection(ui.playback);
        List<TidalClient.Track> matches = new ArrayList<>();
        for (long id : result.ids) {
            TidalClient.Track t = library.trackOrNull(id);
            if (t != null) matches.add(t);
        }
        List<TidalClient.Track> tracks = source.recommendations(matches, java.util.Collections.emptySet());
        if (tracks.isEmpty()) return;
        ui.section("✨ AI 理解为：" + (result.intent.isEmpty() ? "按意思挑选" : result.intent) + " · " + tracks.size() + " 首");
        ui.content.addView(ui.toolbar(
                ui.withIcon(ui.primary("播放全部", () -> ui.catalogueScreens.playList(tracks, 0, false)), "play", ListeningRoomColors.BG),
                ui.withIcon(ui.secondary("随机播放", () -> ui.catalogueScreens.playList(tracks, 0, true)), "shuffle", ListeningRoomColors.ACCENT)));
        ui.catalogueScreens.showTracks(tracks, false);
    }

    // --- 下载完成推荐 ---

    private static final String DL_HANDLED = "dl_rec_handled";

    private static final class AlbumRec {
        final TidalClient.Collection album;
        final String reason;

        AlbumRec(TidalClient.Collection album, String reason) {
            this.album = album;
            this.reason = reason;
        }
    }

    /** Recommendations per finished album id; an empty list means none could be found. */
    private final java.util.Map<String, List<AlbumRec>> dlRecs = new java.util.HashMap<>();
    private final Set<String> dlLoading = new HashSet<>();

    private Set<String> dlHandled() {
        return new HashSet<>(ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE)
                .getStringSet(DL_HANDLED, new HashSet<>()));
    }

    private void dlMarkHandled(String albumId) {
        Set<String> handled = dlHandled();
        handled.add(albumId);
        ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE).edit().putStringSet(DL_HANDLED, handled).apply();
    }

    /**
     * Top of the download manager: after an album finishes, two similar TIDAL albums to open or
     * download. Shown once per album, online and signed in to TIDAL only.
     */
    void downloadRecommendations() {
        TidalClient api = ui.playback == null ? null : ui.playback.tidal();
        if (ui.remoteScreens.remoteMode() || api == null || !AiProxy.available(ui)) return;
        List<DownloadTasks.Job> jobs = ui.downloadTasks.snapshot();
        Recommender.FinishedAlbum done = Recommender.latestFinished(jobs, dlHandled());
        if (done == null) return;
        List<AlbumRec> recs = dlRecs.get(done.id);
        if (recs == null) {
            if (dlLoading.add(done.id)) loadDownloadRecs(done, jobs, api);
            return;
        }
        if (recs.isEmpty()) return;

        LinearLayout card = ui.column();
        card.setPadding(ui.dp(14), ui.dp(10), ui.dp(10), ui.dp(12));
        card.setBackground(ui.shape(SURFACE, 12));
        LinearLayout head = ui.row();
        head.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView title = ui.text("✨ 《" + done.title + "》下载完成 · 同类推荐", 13, GOLD, true);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        head.addView(ui.action("✕", "不再推荐这张专辑的同类", () -> {
            dlMarkHandled(done.id);
            ui.render();
        }));
        card.addView(head);
        for (AlbumRec rec : recs) {
            LinearLayout row = ui.row();
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(0, ui.dp(8), 0, 0);
            android.widget.ImageView cover = ui.art(56);
            ui.artwork.load(cover, rec.album.cover, 160, rec.album.title);
            row.addView(cover, new LinearLayout.LayoutParams(ui.dp(56), ui.dp(56)));
            LinearLayout text = ui.column();
            text.setPadding(ui.dp(10), 0, ui.dp(6), 0);
            TextView name = ui.text(rec.album.title, 14, INK, true);
            name.setSingleLine();
            name.setEllipsize(TextUtils.TruncateAt.END);
            text.addView(name);
            TextView by = ui.text(rec.album.subtitle, 12, MUTED, false);
            by.setSingleLine();
            text.addView(by);
            ui.downloadScreens.mark(() -> {
                int n = ui.downloaded == null ? 0 : ui.downloaded.displayCount(rec.album);
                by.setText(n > 0 ? "本地 " + n + " 首 · " + rec.album.subtitle : rec.album.subtitle);
                by.setTextColor(n > 0 ? ListeningRoomColors.ACCENT : MUTED);
            });
            if (!rec.reason.isEmpty()) text.addView(ui.text(rec.reason, 12, GOLD, false));
            row.addView(text, new LinearLayout.LayoutParams(0, -2, 1));
            row.addView(ui.action("下载", "下载专辑 " + rec.album.title, () -> {
                dlMarkHandled(done.id);
                ui.downloadScreens.chooseTidalDownload(rec.album, java.util.Collections.emptyList());
            }));
            row.setContentDescription("打开专辑 " + rec.album.title);
            row.setOnClickListener(view -> ui.catalogueScreens.openCollection(rec.album));
            card.addView(row);
        }
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = ui.dp(10);
        ui.content.addView(card, params);
    }

    private void loadDownloadRecs(Recommender.FinishedAlbum done, List<DownloadTasks.Job> jobs, TidalClient api) {
        LocalLibrary library = ui.activeLibrary();
        ui.worker.execute(() -> {
            List<AlbumRec> found = new ArrayList<>();
            try {
                Set<String> owned = new java.util.LinkedHashSet<>();
                Set<String> ownedLoose = new HashSet<>();
                Set<String> downloadedIds = new HashSet<>();
                for (DownloadTasks.Job job : jobs) {
                    if (!job.albumId.isEmpty()) downloadedIds.add(job.albumId);
                    if (!job.albumTitle.isEmpty() && owned.add(job.albumTitle)) ownedLoose.add(Recommender.loose(job.albumTitle));
                }
                for (List<TidalClient.Track> album : Recommender.albumsOf(library.search("", null)).values()) {
                    String title = album.get(0).album;
                    if (owned.add(title)) ownedLoose.add(Recommender.loose(title));
                }
                JSONObject request = new JSONObject()
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user")
                                .put("content", Recommender.downloadPrompt(done, owned))))
                        .put("temperature", 0.6).put("max_tokens", 600);
                for (Recommender.AlbumPick pick : Recommender.parseAlbumPicks(AiProxy.chat(ui, request).optString("content"))) {
                    if (found.size() >= 2) break;
                    TidalClient.Collection match = Recommender.matchAlbum(pick,
                            api.collections(pick.artist + " " + pick.album, TidalClient.Collection.Kind.ALBUM, 0, false));
                    if (match == null || downloadedIds.contains(match.id) || ownedLoose.contains(Recommender.loose(match.title))) continue;
                    found.add(new AlbumRec(match, pick.reason));
                }
            } catch (Exception problem) {
                android.util.Log.i("ForYou", "download recommendations unavailable: " + problem.getMessage());
            }
            ui.handler.post(() -> {
                dlLoading.remove(done.id);
                // Keep a network failure retryable; otherwise remember the (possibly empty) answer.
                if (found.isEmpty() && !AiProxy.reachable(ui)) return;
                dlRecs.put(done.id, found);
                if (!found.isEmpty() && !ui.isDestroyed() && ui.page == Page.DOWNLOADS) ui.render();
            });
        });
    }
}
