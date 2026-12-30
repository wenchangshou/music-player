package com.tidalgui.player;

import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.media3.common.util.UnstableApi;
import java.util.ArrayList;
import java.util.List;
import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.BG;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/** Part of {@link MainActivity}: HomeScreens. */
@UnstableApi
final class HomeScreens {
    final MainActivity ui;

    HomeScreens(MainActivity ui) {
        this.ui = ui;
    }

    // Keep only this Activity's current profile and a bounded number of cover references.
    private final ServerProfiles.Profile owner = ServerProfiles.current();
    private LocalLibrary rowLibrary;
    private String rowAccount;
    private final java.util.Map<String, Integer> rowOffsets = new java.util.HashMap<>();
    private HomeCards readyRows, pendingRows;
    private CloudPersonal.Home personal;
    private final RecommendationExposure exposure = new RecommendationExposure();
    private java.lang.ref.WeakReference<RadioControls> radioControls;

    void refreshRadio() {
        RadioControls controls = radioControls == null ? null : radioControls.get();
        if (controls != null && controls.isAttachedToWindow()) controls.refresh();
    }

    private long personalSeed;
    private int personalRequest;
    private long nextPersonalCheck;
    private boolean personalFailed;
    private int personalMode = 1, smartIndex, excludedOffset;
    private boolean manageExcluded;
    private static final int EXCLUDED_PAGE = 30;
    private static final String[] MODE_NAMES = {"听我喜欢的", "随心听", "探索我的曲库"};
    private java.lang.ref.WeakReference<LinearLayout> personalTarget;
    private java.lang.ref.WeakReference<LinearLayout> rowsTarget;

    private static final class HomeCards {
        final LocalLibrary library;
        final long revision;
        final List<TidalClient.Track> recent;
        List<LocalLibrary.LocalGroup> albums;
        final List<LocalLibrary.LocalGroup> playlists = new ArrayList<>();

        HomeCards(LocalLibrary library, List<TidalClient.Track> recent) {
            this.library = library;
            this.revision = library.revision();
            this.recent = recent;
        }

        boolean matches(LocalLibrary source, List<TidalClient.Track> history) {
            return library == source && revision == source.revision() && recent.equals(history);
        }
    }

    void home() {
        if (ui.remoteScreens.remoteMode()) {
            ui.remoteScreens.remoteHome();
            return;
        }
        LocalLibrary library = ui.activeLibrary();
        String account = library != null && library == ui.playback.mediaServerLibrary ? MediaServerClient.username(ui) : "";
        if (library != rowLibrary || !account.equals(rowAccount)) {
            rowLibrary = library;
            rowAccount = account;
            readyRows = pendingRows = null;
            personal = null;
            personalTarget = null;
            personalMode = 1;
            smartIndex = excludedOffset = 0;
            manageExcluded = false;
            rowOffsets.clear();
            exposure.reset("", "");
            personalSeed = 0;
        }
        List<TidalClient.Track> recent = new ArrayList<>();
        if (ui.playback != null && account.isEmpty()) {
            for (TidalClient.Track t : ui.playback.history) {
                if (SearchSource.LOCAL.includes(t)) recent.add(t);
            }
        }
        searchLink(SearchSource.LOCAL);
        boolean cloudMode = !PureLocal.on(ui) && MediaServerClient.isActive(ui);
        if (cloudMode && !account.isEmpty()) {
            LinearLayout target = ui.column();
            ui.content.addView(target);
            personalTarget = new java.lang.ref.WeakReference<>(target);
            if (personal != null) drawPersonal(target, personal);
            else target.addView(ui.text("正在同步你的收听记录…", 13, MUTED, false));
            refreshPersonal();
        }
        if (library == null || !library.isReady()) {
            // History is already restored from this profile and can play while
            // SQLite is loading the full catalogue in the background.
            if (!recent.isEmpty()) trackShelf("最近播放", "播放全部",
                    () -> ui.catalogueScreens.playList(recent, 0, false), recent);
            homeNote("正在读取音乐库…");
            if (library != null && library == ui.playback.mediaServerLibrary) {
                previewAlbums(library, ui.content, 0);
            }
            return;
        }
        int songs = library.popularSize();
        if (songs == 0) {
            if (cloudMode) {
                sourceIntro("云端曲库", "已获 " + MediaServerClient.hostLabel(ui) + " 云端授权，点击同步加载全库无损专辑。",
                        ui.withIcon(ui.primary("立即同步", () -> MediaServerClient.syncWithUi(ui, true)), "refresh", BG));
            } else if (MediaServerClient.isCloudAuthorized(ui)) {
                sourceIntro("添加音乐或切到云端", "可扫描本机目录，或在设置中一键切换云端无损串流。",
                        ui.withIcon(ui.primary("一键切到云端", () -> MediaServerClient.switchMode(ui, true)), "cloud", BG),
                        ui.withIcon(ui.secondary("扫描本机目录", ui.importExport::pickFolder), "folder", ACCENT));
            } else {
                sourceIntro("添加本机音乐", "扫描本机音乐目录；登录已获云端授权的播放器账号后，将自动开启云端媒体。",
                        ui.withIcon(ui.primary("扫描本机目录", ui.importExport::pickFolder), "folder", BG));
            }
        }

        if (!cloudMode || account.isEmpty()) {
            trackShelf("最近播放", recent.isEmpty() ? null : "播放全部",
                    recent.isEmpty() ? null : () -> ui.catalogueScreens.playList(recent, 0, false), recent);
        }
        if (songs > 0) showHomeCards(library, recent);
        if (!cloudMode) ui.forYou.homeShelves(library, account);
        if (songs > 0 && !PureLocal.on(ui) && MediaServerClient.isCloudAuthorized(ui)) {
            LinearLayout moodCard = ui.panel("✨ 心情 / 场景生成歌单", "输入此刻心情或生活场景，结合曲库与 AI 即刻编排专属可播歌单。");
            moodCard.addView(ui.toolbar(
                    ui.withIcon(ui.primary("输入心情生成歌单", () -> MoodPlaylistDialog.open(ui)), "sparkles", BG)));
        }
        if (!ui.neteaseScreens.hasPlayerAccount() && !PureLocal.on(ui)) {
            LinearLayout sync = ui.panel("跨设备播放", "登录播放器账号，可在电脑和手机之间同步登录、遥控播放。");
            if (songs > 0 || !recent.isEmpty()) {
                ((LinearLayout.LayoutParams) sync.getLayoutParams()).topMargin = ui.dp(12);
            }
            sync.addView(ui.toolbar(ui.withIcon(ui.secondary("登录播放器账号", ui.settingsScreens::playerAccountLogin),
                    "devices", ACCENT)));
        }
    }

    /** Called by the Activity's foreground-only tick. Only an unchanged version
     * token crosses the wire on quiet homes, no periodic cover or view rebinding. */
    void checkPersonal(long now) {
        if (personalTarget == null || !ui.started || !ui.hasWindowFocus()
                || ui.screensaver.isShowing() || ui.homeSource != SearchSource.LOCAL || !owner.active()) return;
        if (personal != null && personal.learning && personal.tuning != null
                && !personal.tuning.paused(System.currentTimeMillis() / 1000L)) exposure.sample(ui, now);
        if (now < nextPersonalCheck) return;
        nextPersonalCheck = now + 25_000;
        refreshPersonal(true);
    }

    boolean learningSupported() {
        return personal != null && personal.learning && owner.active() && ui.playback != null
                && rowLibrary == ui.playback.mediaServerLibrary && rowAccount != null
                && !rowAccount.isEmpty() && rowAccount.equals(CloudPersonal.account(ui));
    }

    DeepProfile.Scene scene() {
        return learningSupported() ? personal.scene : null;
    }

    SoundProfile sound() {
        return learningSupported() ? personal.sound : null;
    }

    SoundProfile.Recording recording(TidalClient.Track track) {
        if (sound() == null || !CloudPersonal.cloudTrack(track)) return null;
        RadioSession.Song current = ui.playback.radio.song();
        return current != null && current.track.id == track.id && current.recording != null
                ? current.recording : personal.recordings.get(track.id);
    }

    void startSoundRadio(long id) {
        if (sound() == null || personal.radio == null || id >= 0 || ui.remoteScreens.remoteMode()) return;
        if (ui.playback.radio.loading()) { ui.toast("正在加载电台，请稍后再试"); return; }
        ui.playback.radio.start(rowAccount, 0, personal.tuning == null ? 0 : personal.tuning.pauseUntil, id);
    }

    boolean dnaSupported() {
        return learningSupported() && personal.dnaSupported;
    }

    String enhancedTags(TidalClient.Track track) {
        if (!dnaSupported() || !CloudPersonal.cloudTrack(track)) return "";
        RadioSession.Song current = ui.playback.radio.song();
        return current != null && current.track.id == track.id && !current.enhanced.isEmpty()
                ? current.enhanced : personal.enhancedTags.getOrDefault(track.id, "");
    }

    boolean startDnaRadio(MusicDna.Group group) {
        if (!dnaSupported() || personal.radio == null || ui.remoteScreens.remoteMode()) return false;
        if (ui.playback.radio.loading()) { ui.toast("正在加载电台，请稍后再试"); return false; }
        ui.playback.radio.start(rowAccount, 0, personal.tuning == null ? 0 : personal.tuning.pauseUntil, 0, group.key);
        return true;
    }

    void updateScene(DeepProfile.Scene value) {
        // A settings dialog can return a newer preference while Home is off screen.
        if (learningSupported()) personal.scene = value;
    }

    void refreshPersonal() { refreshPersonal(false); }

    void invalidatePersonal() {
        personalRequest++;
        personalFailed = true;
    }

    /** A slow response may update only the signed-in account and page that initiated it. */
    private void refreshPersonal(boolean poll) {
        LinearLayout target = personalTarget == null ? null : personalTarget.get();
        LocalLibrary library = rowLibrary;
        String user = rowAccount;
        if (target == null || target.getParent() != ui.content || !currentHome(library, ui.content)
                || user == null || user.isEmpty() || !user.equals(CloudPersonal.account(ui))) return;
        int request = ++personalRequest;
        nextPersonalCheck = android.os.SystemClock.uptimeMillis() + 25_000;
        String section = manageExcluded ? "excluded" : "";
        int offset = excludedOffset;
        long seed = ui.playback == null ? 0 : ui.playback.recommendationSeed(user);
        String revision = section.isEmpty() && poll && !personalFailed && personal != null && personalSeed == seed
                && owner.media.pendingLikes.isEmpty() ? personal.revision : "";
        android.content.Context app = ui.getApplicationContext();
        ui.worker.execute(() -> {
            CloudPersonal.Home loaded = null;
            try {
                org.json.JSONObject query = new org.json.JSONObject().put("op", "library").put("action", "personal-home");
                if (!revision.isEmpty()) query.put("ifRevision", revision);
                if (seed < 0) query.put("seedId", seed);
                if (!section.isEmpty()) query.put("section", section).put("limit", EXCLUDED_PAGE).put("offset", offset);
                org.json.JSONObject data = CloudPersonal.request(app, user, query);
                if (!revision.isEmpty() && data.optBoolean("unchanged")) return;
                loaded = new CloudPersonal.Home(data, library, section);
            } catch (Exception ignored) { /* The local mirror remains usable while offline. */ }
            CloudPersonal.Home result = loaded;
            ui.handler.post(() -> {
                if (request != personalRequest || target.getParent() != ui.content || !currentHome(library, ui.content)
                        || !user.equals(CloudPersonal.account(ui))) return;
                if (result == null && poll && personal != null) return;
                personalFailed = result == null;
                target.removeAllViews();
                if (result == null) {
                    sectionLink(target, "暂时无法同步听歌记录", "重试", this::refreshPersonal);
                    if (personal != null) drawPersonal(target, personal);
                    return;
                }
                // Full IDs power the existing virtualized playlist, including songs outside
                // the short home preview. Keep in-flight likes until the server confirms them.
                for (java.util.Map.Entry<Long, Boolean> edit : owner.media.pendingLikes.entrySet()) {
                    if (edit.getValue()) {
                        result.favorites.add(edit.getKey());
                        result.feedback.archived.remove(edit.getKey());
                        result.feedback.disliked.remove(edit.getKey());
                    } else result.favorites.remove(edit.getKey());
                }
                if (manageExcluded && excludedOffset > 0 && excludedOffset >= result.excludedCount) {
                    excludedOffset = Math.max(0, excludedOffset - EXCLUDED_PAGE);
                    refreshPersonal();
                    return;
                }
                owner.media.acceptFeedback(result.feedback);
                ui.versions.accept(library, result.versions, result.revision);
                if (library.isReady()) library.mergeSyncedProfile(new ArrayList<>(result.favorites), null);
                smartIndex = result.selectionFrom(personal, smartIndex);
                personal = result;
                if (ui.playback != null) ui.playback.radio.acceptHome(user, result);
                personalSeed = seed;
                drawPersonal(target, result);
            });
        });
    }

    private void drawPersonal(LinearLayout target, CloudPersonal.Home home) {
        exposure.reset(rowAccount, home.batch);
        if (home.scene != null && !manageExcluded) {
            LinearLayout scene = ui.row();
            scene.setGravity(Gravity.CENTER_VERTICAL);
            scene.setMinimumHeight(ui.dp(44));
            scene.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(6));
            scene.addView(ui.text(home.scene.label, 12, ACCENT, true));
            String hint = home.scene.hint.isEmpty() ? "查看场景与反馈" : home.scene.hint;
            TextView explanation = ui.lines(hint, 12, MUTED, false, 2);
            explanation.setPadding(ui.dp(10), 0, ui.dp(6), 0);
            scene.addView(explanation, new LinearLayout.LayoutParams(0, -2, 1));
            scene.addView(ui.text("›", 18, ACCENT, false));
            scene.setContentDescription(home.scene.label + "，" + hint + "，查看场景与反馈");
            scene.setOnClickListener(v -> {
                if (personal == home && scene() != null) MusicProfileDialog.showDeep(ui);
            });
            target.addView(scene);
        }
        if (home.radio != null && ui.playback != null) {
            RadioControls controls = new RadioControls(ui, home);
            radioControls = new java.lang.ref.WeakReference<>(controls);
            target.addView(controls);
        }
        if (home.extended) {
            if (smartIndex >= home.smartTitles.length) smartIndex = 0;
            LinearLayout modes = ui.row();
            for (int i = 0; i < MODE_NAMES.length; i++) {
                final int choice = i;
                Runnable play = () -> {
                    personalMode = choice;
                    if (manageExcluded) {
                        manageExcluded = false;
                        excludedOffset = 0;
                        personalRequest++;
                    }
                    CloudPersonal.Shelf selected = modeShelf(home);
                    target.removeAllViews();
                    drawPersonal(target, home);
                    if (!selected.tracks.isEmpty()) playShelf(home, selected, selected.tracks, 0, false);
                };
                Button mode = i == personalMode && !manageExcluded && home.radio == null ? ui.primary(MODE_NAMES[i], play) : ui.secondary(MODE_NAMES[i], play);
                mode.setContentDescription("播放 · " + MODE_NAMES[i]);
                mode.setPadding(ui.dp(2), 0, ui.dp(2), 0);
                mode.setTextSize(13);
                LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(0, -2, i == 1 ? 0.8f : 1.1f);
                if (i > 0) cell.setMarginStart(ui.dp(5));
                modes.addView(mode, cell);
            }
            target.addView(modes);
            Button smart = ui.action("智能歌单 ▾", "选择智能歌单", () ->
                    ActionSheet.choose(ui, "智能歌单", home.smartTitles, smartIndex, i -> {
                        if (target.getParent() != ui.content || personal != home) return;
                        smartIndex = i;
                        manageExcluded = false;
                        excludedOffset = 0;
                        personalRequest++;
                        target.removeAllViews();
                        drawPersonal(target, home);
                        if ("fromTrack".equals(home.smartKeys[i]) && seedChanged()) refreshPersonal();
                    }));
            Button manage = ui.action(manageExcluded ? "返回推荐" : "排除管理", "查看仅收录、暂停和不喜欢的歌曲", () -> {
                manageExcluded = !manageExcluded;
                excludedOffset = 0;
                if (manageExcluded) loadExcluded(target);
                else {
                    personalRequest++;
                    target.removeAllViews();
                    drawPersonal(target, home);
                }
            });
            Button refresh = ui.action("刷新", "更新个人推荐", this::refreshPersonal);
            if (home.tuning == null) target.addView(ui.toolbar(smart, manage, refresh));
            else {
                RecommendationControls controls = new RecommendationControls(ui, owner, rowAccount, rowLibrary,
                        home.tuning, home.effective, home.learning, null);
                Button update = ui.iconButton("refresh", "更新个人推荐", this::refreshPersonal);
                if (home.learning) {
                    Button profile = ui.action("音乐画像", "我的音乐画像", () -> MusicProfileDialog.show(ui));
                    if (home.radio != null && !manageExcluded) {
                        Button more = ui.iconButton("more", "更多推荐设置", () ->
                                ActionSheet.show(ui, "推荐设置",
                                        home.personalSyncSupported ? new String[]{"排除管理", "跨服同步"} : new String[]{"排除管理"},
                                        selected -> {
                                            if (personal != home || target.getParent() != ui.content) return;
                                            if (selected == 0) manage.performClick();
                                            else PersonalSyncDialog.show(ui);
                                        }));
                        target.addView(ui.toolbar(smart, profile, controls.adjustButton(), update, more));
                    } else {
                        target.addView(ui.toolbar(smart, profile, controls.adjustButton(), update));
                        if (home.personalSyncSupported) {
                            Button sync = ui.action("跨服同步", "跨服同步", () -> PersonalSyncDialog.show(ui));
                            target.addView(ui.toolbar(sync, manage));
                        } else target.addView(ui.toolbar(manage));
                    }
                } else if (home.personalSyncSupported) {
                    Button sync = ui.action("跨服同步", "跨服同步", () -> PersonalSyncDialog.show(ui));
                    target.addView(ui.toolbar(smart, controls.adjustButton(), sync, manage, update));
                } else target.addView(ui.toolbar(smart, controls.adjustButton(), manage, update));
                target.addView(controls.summary());
            }
            if (manageExcluded) {
                drawExcluded(target, home);
                return;
            }
        } else {
            Button mix = ui.withIcon(ui.primary("随心听", () -> ui.catalogueScreens.playList(home.mix.tracks, 0, false)), "play", BG);
            mix.setEnabled(!home.mix.tracks.isEmpty());
            target.addView(ui.toolbar(mix, ui.withIcon(ui.secondary("刷新", this::refreshPersonal), "refresh", ACCENT)));
        }
        if (home.dnaSupported) {
            LinearLayout dna = ui.row();
            dna.setGravity(Gravity.CENTER_VERTICAL);
            dna.setPadding(ui.dp(5), 0, ui.dp(6), 0);
            dna.setMinimumHeight(ui.dp(48));
            dna.addView(ui.text("私人音乐 DNA", 15, ACCENT, true));
            TextView link = ui.lines("查看偏好组合与学习效果  ›", 12, MUTED, false, 2);
            link.setGravity(Gravity.END);
            dna.addView(link, new LinearLayout.LayoutParams(0, -2, 1));
            dna.setOnClickListener(v -> {
                if (personal == home && dnaSupported()) MusicProfileDialog.showDna(ui);
            });
            target.addView(dna);
        }
        CloudPersonal.Shelf mode = modeShelf(home);
        if (mode.tracks.isEmpty()) {
            String hint = home.extended && personalMode == 2 ? "暂无符合偏好的新发现，可以先给喜欢的歌点红心。"
                    : "给熟悉的歌点个红心，或先听几首，推荐会根据你的喜好更新。";
            target.addView(ui.text(hint, 13, MUTED, false));
        } else {
            personalShelf(target, home, MODE_NAMES[home.extended ? personalMode : 1], mode, false);
        }
        if (home.extended) {
            String label = home.smartTitles[smartIndex];
            String kind = home.smartKeys[smartIndex];
            CloudPersonal.Shelf list = home.lists.get(kind);
            if (home.dnaSupported && !"potential".equals(kind))
                personalShelf(target, home, "你的潜在最爱", home.lists.get("potential"), false);
            if ("fromTrack".equals(kind) && seedChanged()) {
                sectionLink(target, label, "刷新", this::refreshPersonal);
                target.addView(ui.text("当前歌曲已更换，刷新后查看相似曲目。", 13, MUTED, false));
            } else if (list.tracks.isEmpty()) {
                sectionLink(target, label, null, null);
                String empty;
                switch (kind) {
                    case "memories": empty = "约半年前或一年前常听、近 60 天没听的歌曲会出现在这里。"; break;
                    case "now": empty = "主动听几首歌，逐步了解你在这个时段的偏好。"; break;
                    case "rising": empty = "最近一周比过去更常听的歌曲会出现在这里。"; break;
                    case "forYou": empty = "给喜欢的歌点红心，再来发现曲库里的新歌。"; break;
                    case "potential": empty = "继续听歌或标记喜欢，有合适的发现时会在这里推荐。"; break;
                    case "years": empty = "过去常听、最近很少播放的歌曲会出现在这里。"; break;
                    case "secondChance": empty = "等有值得重听的歌时再来看看。"; break;
                    case "fromTrack": empty = "播放一首曲库里的歌，再刷新寻找相似曲目。"; break;
                    default: empty = "暂时没有匹配歌曲，可切换其他智能歌单。";
                }
                target.addView(ui.text(empty, 13, MUTED, false));
            } else if ("oldAlbums".equals(kind)) {
                showOldAlbums(target, home, label, list);
            } else personalShelf(target, home, label, list, false);
        }
        personalShelf(target, home, "藏在曲库里的好歌", home.soundGems, false);
        personalShelf(target, home, "最近常听", home.frequent, false);
        personalShelf(target, home, "我喜欢", home.liked, true);
        personalShelf(target, home, "好久没听", home.rediscover, false);
        personalShelf(target, home, "最近播放", home.recent, false);
    }

    private CloudPersonal.Shelf modeShelf(CloudPersonal.Home home) {
        if (!home.extended) return home.mix;
        return personalMode == 0 ? home.familiar : personalMode == 2 ? home.explore : home.mix;
    }

    private void loadExcluded(LinearLayout target) {
        target.removeAllViews();
        target.addView(ui.text("正在整理排除项…", 13, MUTED, false));
        refreshPersonal();
    }

    private void drawExcluded(LinearLayout target, CloudPersonal.Home home) {
        CloudPersonal.Shelf list = home.lists.get("excluded");
        sectionLink(target, "排除管理 · " + home.excludedCount + " 首", null, null);
        if (list.tracks.isEmpty()) {
            target.addView(ui.text("暂无仅收录、暂停推荐、不喜欢或已屏蔽歌手的歌曲。", 13, MUTED, false));
            return;
        }
        target.addView(ui.text("点「更多」可逐项恢复推荐，点歌曲可单独播放。", 13, MUTED, false));
        if (home.excludedCount > EXCLUDED_PAGE) {
            Button previous = ui.secondary("上一页", () -> {
                excludedOffset = Math.max(0, excludedOffset - EXCLUDED_PAGE);
                loadExcluded(target);
            });
            Button next = ui.secondary("下一页", () -> {
                excludedOffset += EXCLUDED_PAGE;
                loadExcluded(target);
            });
            previous.setEnabled(excludedOffset > 0);
            next.setEnabled(excludedOffset + EXCLUDED_PAGE < home.excludedCount);
            target.addView(ui.toolbar(previous, next));
        }
        personalShelf(target, home, "排除项 " + excludedOffset, list, false);
    }

    private boolean seedChanged() {
        return ui.playback != null && personalSeed != ui.playback.recommendationSeed(rowAccount);
    }

    private void playShelf(CloudPersonal.Home home, CloudPersonal.Shelf shelf, List<TidalClient.Track> tracks,
                           int index, boolean exact) {
        if (ui.playback == null || personal != home || !owner.active() || !rowAccount.equals(CloudPersonal.account(ui))) return;
        if (shelf == home.lists.get("fromTrack") && seedChanged()) {
            ui.toast("当前歌曲已更换，正在刷新相似曲目");
            refreshPersonal();
            return;
        }
        if (shelf.origins.isEmpty() || ui.remoteScreens.remoteMode()) {
            if (exact) ui.catalogueScreens.playTrackInList(tracks, index);
            else ui.catalogueScreens.playList(tracks, index, false);
            return;
        }
        ui.playback.playShelf(rowAccount, shelf, tracks, index, exact);
        ui.nowPlaying.updatePlayer();
    }

    private void showOldAlbums(LinearLayout target, CloudPersonal.Home home, String heading, CloudPersonal.Shelf shelf) {
        List<List<TidalClient.Track>> albums = CloudPersonal.albumGroups(shelf);
        sectionLink(target, heading, "播放全部", () -> playShelf(home, shelf, shelf.tracks, 0, false));
        shelfRow(target, albums.size(), "personal-old-albums", (card, index) -> {
            List<TidalClient.Track> tracks = albums.get(index);
            TidalClient.Track first = tracks.get(0);
            ImageView cover = shelfCover();
            ui.artwork.load(cover, first, 320);
            addShelfCard(card, cover, first.album, AutoDj.albumArtist(first) + " · " + tracks.size() + " 首",
                    () -> playShelf(home, shelf, tracks, 0, false));
            exposure.watch(card, shelf, first);
            card.addView(ui.action("专辑推荐设置", "专辑推荐设置 · " + first.album,
                    () -> PersonalFeedback.album(ui, first)));
        });
    }

    private void personalShelf(LinearLayout target, CloudPersonal.Home home, String heading,
                               CloudPersonal.Shelf shelf, boolean likes) {
        List<TidalClient.Track> tracks = shelf.tracks;
        if (tracks.isEmpty()) return;
        if (likes) {
            sectionLink(target, heading, "全部 " + home.favorites.size() + " 首", () -> {
                ui.pushCurrentForBack();
                ui.localPlaylist = CloudPlaylists.LIKES;
                ui.localGroup = null;
                ui.localFolder = null;
                ui.localSmart = null;
                ui.localTab = 2;
                ui.openLocalDetail();
            });
        } else if (shelf != modeShelf(home) && !manageExcluded) {
            sectionLink(target, heading, "播放全部", () -> playShelf(home, shelf, tracks, 0, false));
        }
        shelfRow(target, tracks.size(), "personal-" + heading, (card, index) -> {
            TidalClient.Track track = tracks.get(index);
            ImageView cover = shelfCover();
            ui.artwork.load(cover, track, 320);
            String reason = shelf.reasons.get(index);
            boolean excluded = shelf == home.lists.get("excluded");
            TextView artist = addShelfCard(card, cover, UiKit.displayTitle(track), track.artist, () -> {
                if (excluded) ui.catalogueScreens.playTrackInList(java.util.Collections.singletonList(track), 0);
                else playShelf(home, shelf, tracks, index, true);
            });
            exposure.watch(card, shelf, track);
            artist.setMaxLines(1);
            ui.versions.addBadge(card, track);
            if (!reason.isEmpty()) card.addView(ui.lines(reason, 11, MUTED, false,
                    home.learning || shelf == home.lists.get("memories") ? 2 : 1));
            boolean liked = home.favorites.contains(track.id);
            boolean archived = home.feedback.archived.contains(track.id);
            LinearLayout controls = ui.row();
            controls.addView(ui.glyph(liked ? "heart-filled" : "heart", liked ? 0xffff7a90 : MUTED, 18,
                    (liked ? "取消喜欢 " : "喜欢 ") + track.title,
                    () -> MediaServerClient.editPersonal(ui, track, false, !liked)),
                    new LinearLayout.LayoutParams(ui.dp(home.extended ? 34 : 44), ui.dp(48)));
            Button archive = ui.action(archived ? (home.extended ? "恢复" : "恢复推荐") : "仅收录",
                    (archived ? "恢复推荐 " : "仅收录，不再推荐 ") + track.title,
                    () -> MediaServerClient.editPersonal(ui, track, true, !archived));
            archive.setTextSize(home.extended ? 11 : 12);
            archive.setTextColor(archived ? ACCENT : MUTED);
            archive.setPadding(0, 0, 0, 0);
            controls.addView(archive, new LinearLayout.LayoutParams(0, ui.dp(48), 1));
            if (home.extended) controls.addView(ui.glyph("more", MUTED, 17, "更多 · " + track.title,
                    () -> {
                        if (personal == home && rowAccount.equals(CloudPersonal.account(ui)))
                            ui.trackExtras.localTrackMenu(track, reason);
                    }), new LinearLayout.LayoutParams(ui.dp(34), ui.dp(48)));
            card.addView(controls);
        });
    }

    void searchLink(SearchSource source) {
        boolean cloudLocal = source == SearchSource.LOCAL && !PureLocal.on(ui)
                && !ui.remoteScreens.remoteMode() && MediaServerClient.isActive(ui);
        String label = cloudLocal ? "搜索云端曲库"
                : (source == SearchSource.QOBUZ || source == SearchSource.TIDAL
                ? "搜索 " + source.label : "搜索" + source.label);
        Button search = ui.withIcon(ui.secondary(label, () -> ui.openSearch(source)), "search", MUTED);
        search.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        search.setTextColor(MUTED);
        search.setTextSize(14);
        search.setMinimumHeight(ui.dp(42));
        search.setCompoundDrawablePadding(ui.dp(10));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = ui.dp(8);
        ui.content.addView(search, params);
    }

    /** Signed-out sources and an empty local library share a compact introduction and their available actions. */
    void sourceIntro(String title, String detail, Button... actions) {
        FrameLayout card = new FrameLayout(ui);
        card.setBackground(ui.shape(SURFACE, 16));
        card.setClipToOutline(true);
        ImageView photo = new ImageView(ui);
        photo.setScaleType(ImageView.ScaleType.CENTER_CROP);
        photo.setImageResource(R.drawable.listening_room);
        photo.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        photo.setForeground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{ListeningRoomColors.HERO_SCRIM_TOP, ListeningRoomColors.HERO_SCRIM_MID, SURFACE}));
        card.addView(photo, new FrameLayout.LayoutParams(-1, ui.dp(144)));
        LinearLayout body = ui.column();
        body.setPadding(ui.dp(16), ui.dp(44), ui.dp(16), ui.dp(6));
        body.addView(ui.text(title, 22, INK, true));
        TextView about = ui.text(detail, 14, INK, false);
        about.setPadding(0, ui.dp(4), 0, ui.dp(8));
        body.addView(about);
        body.addView(ui.toolbar(actions));
        card.addView(body, new FrameLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = ui.dp(12);
        ui.content.addView(card, params);
    }

    private boolean currentHome(LocalLibrary library, LinearLayout page) {
        return !ui.isDestroyed() && !ui.isFinishing() && ui.page == Page.HOME && ui.content == page
                && owner.active() && !owner.media.leaving && ui.activeLibrary() == library;
    }

    // SQLite has checked these individual records but has not validated the complete
    // catalogue. Display a small, non-interactive row until the usual ready event.
    private void previewAlbums(LocalLibrary library, LinearLayout page, int attempt) {
        if (!currentHome(library, page) || library.isReady()) return;
        List<TidalClient.Track> preview = library.popularPreview();
        if (preview.isEmpty()) {
            if (attempt < 25) ui.handler.postDelayed(() -> previewAlbums(library, page, attempt + 1), 80);
            return;
        }
        List<LocalLibrary.LocalGroup> albums = albums(java.util.Collections.emptyList(), preview, 4);
        if (!library.isReady()) groupShelf(page, "专辑", null, albums, "home-album-preview", false);
    }

    private void showHomeCards(LocalLibrary library, List<TidalClient.Track> recent) {
        LinearLayout target = ui.column();
        ui.content.addView(target);
        rowsTarget = new java.lang.ref.WeakReference<>(target);
        if (readyRows != null && readyRows.matches(library, recent)) {
            pendingRows = null;
            drawHomeCards(target, readyRows);
            return;
        }
        if (pendingRows != null && pendingRows.matches(library, recent)) return;
        HomeCards rows = pendingRows = new HomeCards(library, recent);
        ui.worker.execute(() -> {
            if (!owner.active() || Thread.currentThread().isInterrupted()) return;
            rows.albums = albums(recent, library.popularView(), 12);
            for (String name : library.playlists()) {
                if (rows.playlists.size() >= 12 || Thread.currentThread().isInterrupted()) break;
                rows.playlists.add(library.playlistPreview(name));
            }
            ui.handler.post(() -> {
                if (ui.isDestroyed() || pendingRows != rows) return;
                pendingRows = null;
                if (rows.revision != library.revision()) return;
                readyRows = rows;
                LinearLayout current = rowsTarget.get();
                if (current != null && currentHome(library, ui.content) && current.getParent() == ui.content)
                    drawHomeCards(current, rows);
            });
        });
    }

    private void drawHomeCards(LinearLayout target, HomeCards rows) {
        groupShelf(target, "专辑", () -> openLocalLibrary(1), rows.albums, "home-albums", true);
        groupShelf(target, "歌单", () -> openLocalLibrary(2), rows.playlists, "home-playlists", true);
    }

    static List<LocalLibrary.LocalGroup> albums(List<TidalClient.Track> recent, List<TidalClient.Track> popular,
                                                int limit) {
        if (limit <= 0) return java.util.Collections.emptyList();
        java.util.Map<String, LocalLibrary.LocalGroup> grouped = new java.util.LinkedHashMap<>();
        for (TidalClient.Track track : recent) {
            rememberAlbum(grouped, track);
            if (grouped.size() >= limit) return new ArrayList<>(grouped.values());
        }
        for (TidalClient.Track track : popular) {
            rememberAlbum(grouped, track);
            if (grouped.size() >= limit) break;
        }
        return new ArrayList<>(grouped.values());
    }

    private static void rememberAlbum(java.util.Map<String, LocalLibrary.LocalGroup> grouped, TidalClient.Track track) {
        if (track == null || !(track.isLocal() || track.isWebdav() || track.isSmb())) return;
        LocalLibrary.LocalGroup candidate = LocalLibrary.groupFor(track, 1);
        if (grouped.containsKey(candidate.key)) return;
        // Only the representative artwork is needed here. The detail page loads all members by key.
        candidate.members.add(track);
        grouped.put(candidate.key, candidate);
    }

    TextView groupShelf(LinearLayout parent, String heading, Runnable openMore, List<LocalLibrary.LocalGroup> groups,
                        String tag, boolean interactive) {
        if (groups.isEmpty()) return null;
        TextView label = sectionLink(parent, heading, openMore == null ? null : "全部", openMore);
        shelfRow(parent, groups.size(), tag, (card, index) -> {
            LocalLibrary.LocalGroup group = groups.get(index);
            ImageView cover = shelfCover();
            if (group.members.isEmpty()) ui.artwork.load(cover, "", 320, group.label);
            else ui.artwork.load(cover, group.members.get(0), 320);
            // Only playlistPreview provides a verified count. Never infer it from sampled members.
            TextView caption = addShelfCard(card, cover, group.label, group.detail, !interactive ? null : () -> {
                if (group.category == 2) {
                    ui.pushCurrentForBack();
                    ui.localPlaylist = group.label;
                    ui.localGroup = null;
                    ui.localSmart = null;
                    ui.openLocalDetail();
                } else {
                    ui.remoteScreens.openLocalGroup(group);
                }
            });
            if (group.category == 1 && !group.members.isEmpty()) {
                TidalClient.Track first = group.members.get(0);
                if (first.isWebdav() && first.webdavUrl.contains("/api/stream/")) {
                    ui.downloadScreens.mark(() -> {
                        int offline = CloudOfflineCache.albumCacheStats(ui, group.members).cachedCount;
                        int n = Math.max(offline, ui.downloaded == null ? 0 : ui.downloaded.localCount(first));
                        caption.setText(n > 0 ? "本地 " + n + " 首 · " + group.detail : group.detail);
                        caption.setTextColor(n > 0 ? ACCENT : MUTED);
                        caption.setVisibility(n > 0 || !group.detail.isEmpty() ? View.VISIBLE : View.GONE);
                    });
                }
            }
        });
        return label;
    }

    void openLocalLibrary(int tab) {
        ui.localTab = tab;
        ui.localPlaylist = null;
        ui.localGroup = null;
        ui.localSmart = null;
        ui.localFolder = null;
        if (ui.page == Page.LOCAL) ui.render();
        else ui.open(Page.LOCAL);
    }

    List<?> personalKey;
    List<TidalClient.Track> personalTracks = java.util.Collections.emptyList();
    List<TidalClient.Track> personalLiked = java.util.Collections.emptyList();
    List<TidalClient.Collection> personalPlaylists = java.util.Collections.emptyList();
    List<TidalClient.Collection> personalSquare = java.util.Collections.emptyList();
    List<TidalClient.Collection> personalAlbums = java.util.Collections.emptyList();
    List<TidalClient.HomeShelf> personalDiscover = java.util.Collections.emptyList();
    boolean personalPlaylistsForAccount;
    boolean personalLoading;
    /** When the current home rows were requested; they are fetched again after {@link #HOME_FRESH_MS}. */
    long personalLoadedAt;
    static final long HOME_FRESH_MS = 30 * 60_000L;

    /** A finished TIDAL or NetEase home, kept so switching between the two needs no new requests. */
    private static final class HomeSnapshot {
        final List<TidalClient.Track> tracks, liked;
        final List<TidalClient.Collection> playlists, square, albums;
        final List<TidalClient.HomeShelf> discover;
        final boolean playlistsForAccount;
        final long at;

        HomeSnapshot(HomeScreens home) {
            tracks = home.personalTracks;
            liked = home.personalLiked;
            playlists = home.personalPlaylists;
            square = home.personalSquare;
            albums = home.personalAlbums;
            discover = home.personalDiscover;
            playlistsForAccount = home.personalPlaylistsForAccount;
            at = home.personalLoadedAt;
        }

        void restore(HomeScreens home) {
            home.personalTracks = tracks;
            home.personalLiked = liked;
            home.personalPlaylists = playlists;
            home.personalSquare = square;
            home.personalAlbums = albums;
            home.personalDiscover = discover;
            home.personalPlaylistsForAccount = playlistsForAccount;
            home.personalLoadedAt = at;
            home.personalLoading = false;
        }
    }

    private final java.util.Map<List<?>, HomeSnapshot> homeSnapshots = new java.util.HashMap<>();

    void loadPersonalHome(SearchSource source, NeteaseClient netease,
                                  android.content.SharedPreferences prefs) {
        TidalClient tidal = ui.remoteScreens.tidalApi();
        List<?> key = source == SearchSource.TIDAL
                ? java.util.Arrays.asList(source, tidal == null ? "" : tidal.catalogueAccount(ui.devices == null ? "" : ui.devices.target))
                : java.util.Arrays.asList(source, netease.catalogueAccount(), netease.lender());
        long now = System.currentTimeMillis();
        boolean fresh = now - personalLoadedAt < HOME_FRESH_MS;
        if (key.equals(personalKey) && (fresh || personalLoading)) return;
        // Keep the finished home of the source we are leaving; reuse a fresh one for the source we open.
        if (personalKey != null && !personalLoading && !key.equals(personalKey)) {
            homeSnapshots.put(personalKey, new HomeSnapshot(this));
        }
        HomeSnapshot saved = key.equals(personalKey) ? null : homeSnapshots.get(key);
        if (saved != null && now - saved.at < HOME_FRESH_MS) {
            personalKey = key;
            saved.restore(this);
            return;
        }
        boolean refresh = key.equals(personalKey);
        personalKey = key;
        personalLoadedAt = now;
        // A refresh of the same home keeps showing the old rows until the new ones arrive.
        if (!refresh) {
            personalTracks = java.util.Collections.emptyList();
            personalLiked = java.util.Collections.emptyList();
            personalPlaylists = java.util.Collections.emptyList();
            personalSquare = java.util.Collections.emptyList();
            personalAlbums = java.util.Collections.emptyList();
            personalDiscover = java.util.Collections.emptyList();
            personalPlaylistsForAccount = false;
        }
        personalLoading = source == SearchSource.NETEASE || tidal != null;
        if (!personalLoading) return;

        ui.worker.submit(() -> {
            if (source == SearchSource.TIDAL) {
                List<TidalClient.Track> picks = new ArrayList<>();
                List<TidalClient.Collection> playlists = new ArrayList<>();
                List<TidalClient.Collection> albums = new ArrayList<>();
                List<TidalClient.HomeShelf> discover = new ArrayList<>();
                addPersonalItems(picks, () -> tidal.favorites(0));
                addPersonalItems(albums, () -> tidal.collections("", TidalClient.Collection.Kind.ALBUM, 0, false));
                addPersonalItems(playlists, () -> tidal.collections("", TidalClient.Collection.Kind.PLAYLIST, 0, true));
                boolean ownPlaylists = !playlists.isEmpty();
                if (playlists.isEmpty()) {
                    addPersonalItems(playlists, () -> tidal.collections("", TidalClient.Collection.Kind.PLAYLIST, 0, false));
                }
                try {
                    discover.addAll(tidal.home());
                } catch (Exception ignored) {
                    // Favourite rows still render when the editorial home is unavailable.
                }
                ui.runOnUiThread(() -> {
                    if (ui.isDestroyed() || personalKey != key) return;
                    personalTracks = picks;
                    personalPlaylists = playlists;
                    personalAlbums = albums;
                    personalDiscover = discover;
                    personalPlaylistsForAccount = ownPlaylists;
                    personalLoading = false;
                    if (ui.page == Page.HOME && ui.homeSource == source) ui.render();
                });
                return;
            }
            boolean signedIn = netease.signedIn();
        java.util.concurrent.atomic.AtomicInteger pending = new java.util.concurrent.atomic.AtomicInteger(signedIn ? 4 : 2);
        if (signedIn) {
            ui.worker.submit(() -> {
                List<TidalClient.Track> rows = new ArrayList<>();
                addPersonalItems(rows, netease::dailyTracks);
                deliverHomeSection(key, source, pending, () -> personalTracks = rows);
            });
            ui.worker.submit(() -> {
                List<TidalClient.Track> rows = new ArrayList<>();
                addPersonalItems(rows, netease::likedTracks);
                deliverHomeSection(key, source, pending, () -> personalLiked = rows);
            });
        }
        ui.worker.submit(() -> {
            List<TidalClient.Collection> rows = new ArrayList<>();
            boolean own = false;
            if (signedIn) {
                addPersonalItems(rows, () -> netease.recommendedPlaylists(true));
                own = !rows.isEmpty();
            }
            if (rows.isEmpty()) addPersonalItems(rows, () -> netease.recommendedPlaylists(false));
            boolean account = own;
            deliverHomeSection(key, source, pending, () -> {
                personalPlaylists = rows;
                personalPlaylistsForAccount = account;
            });
        });
        ui.worker.submit(() -> {
            List<TidalClient.Collection> rows = new ArrayList<>();
            addPersonalItems(rows, () -> {
                List<TidalClient.Collection> page = netease.playlistSquare("全部", 0).created;
                return page.size() > 12 ? new ArrayList<>(page.subList(0, 12)) : page;
            });
            deliverHomeSection(key, source, pending, () -> personalSquare = rows);
        });
        });
    }

    /** Show one NetEase home section as soon as it arrives, without waiting for the others. */
    void deliverHomeSection(List<?> key, SearchSource source,
                                    java.util.concurrent.atomic.AtomicInteger pending, Runnable apply) {
        ui.runOnUiThread(() -> {
            if (ui.isDestroyed() || personalKey != key) return;
            apply.run();
            if (pending.decrementAndGet() == 0) personalLoading = false;
            if (ui.page == Page.HOME && ui.homeSource == source) {
                ui.homeScrollRestore = ui.listScroll == null ? 0 : ui.listScroll.getScrollY();
                ui.render();
            }
        });
    }

    static <T> void addPersonalItems(List<T> destination, PersonalItems<T> source) {
        try {
            destination.addAll(source.load());
        } catch (Exception ignored) {
            // Other sections and local listening history remain available.
        }
    }

    void neteaseHome() {
        android.content.SharedPreferences prefs = ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE);
        NeteaseClient netease = ui.remoteScreens.neteaseApi();
        boolean signedIn = netease.signedIn();
        loadPersonalHome(SearchSource.NETEASE, netease, prefs);

        List<TidalClient.Track> recent = new ArrayList<>();
        if (ui.playback != null) {
            for (TidalClient.Track track : ui.playback.history) {
                if (SearchSource.NETEASE.includes(track)) recent.add(track);
            }
        }
        searchLink(SearchSource.NETEASE);
        if (!signedIn && netease.usesDefaultBackend()) {
            sourceIntro("查看每日推荐", "登录网易云音乐，收听红心歌曲和专属歌单。",
                    ui.primary("登录网易云", () -> ui.neteaseScreens.showNeteaseLogin(netease)));
        }
        if (personalLoading && personalTracks.isEmpty() && personalLiked.isEmpty()
                && personalPlaylists.isEmpty() && personalSquare.isEmpty()) {
            homeNote(signedIn ? "正在读取每日推荐和歌单…" : "正在读取歌单…");
        }

        List<TidalClient.Track> daily = personalTracks;
        trackShelf("每日推荐", daily.isEmpty() ? null : "播放全部",
                daily.isEmpty() ? null : () -> ui.catalogueScreens.playList(daily, 0, false), daily);
        if (!personalLoading && signedIn && daily.isEmpty()) homeNote("今天的每日推荐还没有返回");

        List<TidalClient.Track> liked = personalLiked;
        trackShelf("喜欢的歌", liked.isEmpty() ? null : "播放全部",
                liked.isEmpty() ? null : () -> ui.catalogueScreens.playList(liked, 0, false), liked);
        if (!personalLoading && signedIn && liked.isEmpty()) homeNote("还没有红心歌曲，或喜欢列表暂时读不到");

        linkedShelf(personalPlaylistsForAccount ? "专属歌单" : "推荐歌单",
                () -> ui.neteaseScreens.openNeteasePlaylists(Page.NETEASE_PLAYLISTS), personalPlaylists);
        linkedShelf("歌单广场", () -> ui.neteaseScreens.openNeteasePlaylists(Page.NETEASE_SQUARE), personalSquare);

        if (!recent.isEmpty()) {
            ui.section("最近聆听");
            for (int i = 0; i < Math.min(6, recent.size()); i++) {
                int at = i;
                ui.content.addView(ui.catalogueScreens.trackEntry(recent.get(at), false, () -> ui.catalogueScreens.playTrackInList(recent, at)));
            }
        }
    }

    void linkedShelf(String heading, Runnable openMore, List<TidalClient.Collection> items) {
        if (items.isEmpty()) {
            if (!personalLoading) sectionLink(heading, "全部", openMore);
            return;
        }
        shelf(heading, "全部", openMore, items);
    }

    void homeNote(String value) {
        TextView line = ui.text(value, 13, MUTED, false);
        line.setPadding(ui.dp(2), 0, 0, ui.dp(8));
        ui.content.addView(line);
    }

    void tidalHome() {
        boolean signedIn = ui.remoteScreens.tidalApi() != null;
        android.content.SharedPreferences prefs = ui.getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE);
        loadPersonalHome(SearchSource.TIDAL, new NeteaseClient(ui), prefs);

        List<TidalClient.Track> recent = new ArrayList<>();
        if (ui.playback != null) {
            for (TidalClient.Track track : ui.playback.history) {
                if (SearchSource.TIDAL.includes(track)) recent.add(track);
            }
        }
        searchLink(SearchSource.TIDAL);
        if (!signedIn) {
            sourceIntro("收听 TIDAL", "登录后可播放音乐，并同步收藏的歌曲、专辑与歌单。",
                    ui.primary("登录 TIDAL", ui.loginFlow::login));
        }
        boolean nothing = personalDiscover.isEmpty() && personalTracks.isEmpty()
                && personalAlbums.isEmpty() && personalPlaylists.isEmpty();
        if (personalLoading && nothing) {
            homeNote("正在读取推荐、混音和收藏…");
        }
        for (TidalClient.HomeShelf shelf : personalDiscover) {
            String title = tidalShelfTitle(shelf.title);
            if (!shelf.tracks.isEmpty()) {
                List<TidalClient.Track> tracks = shelf.tracks;
                trackShelf(title, "播放全部", () -> ui.catalogueScreens.playList(tracks, 0, false), tracks);
            } else if (!shelf.collections.isEmpty()) {
                shelf(title, shelf.collections);
            }
        }
        if (signedIn) {
            List<TidalClient.Track> liked = personalTracks;
            trackShelf("收藏的歌", liked.isEmpty() ? null : "播放全部",
                    liked.isEmpty() ? null : () -> ui.catalogueScreens.playList(liked, 0, false), liked);
            linkedShelf("收藏专辑", () -> ui.openLibrary(1), personalAlbums);
            linkedShelf(personalPlaylistsForAccount ? "自建歌单" : "收藏歌单",
                    () -> ui.openLibrary(personalPlaylistsForAccount ? 4 : 2), personalPlaylists);
        }
        if (!personalLoading && signedIn && nothing) homeNote("首页推荐和收藏暂时都没有返回");
        if (!recent.isEmpty()) {
            ui.section("最近聆听");
            for (int i = 0; i < Math.min(6, recent.size()); i++) {
                int at = i;
                ui.content.addView(ui.catalogueScreens.trackEntry(recent.get(at), false, () -> ui.catalogueScreens.playTrackInList(recent, at)));
            }
        }
    }

    /** Common TIDAL home headings. Anything else stays in the language TIDAL returned. */
    static String tidalShelfTitle(String title) {
        String key = title == null ? "" : title.trim().toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+", " ");
        if (key.equals("recently played")) return "最近播放";
        if (key.equals("custom mixes")) return "专属混音";
        if (key.startsWith("radio stations")) return "为你推荐的电台";
        if (key.startsWith("suggested new albums")) return "新专辑推荐";
        return title == null ? "" : title;
    }

    void sourceHome(SearchSource source) {
        switch (source) {
            case LOCAL: home(); break;
            case TIDAL: tidalHome(); break;
            case QOBUZ: ui.qobuzScreens.home(); break;
            case NETEASE: neteaseHome(); break;
        }
    }

    /** Horizontally scrolling row of album / playlist covers. */
    void shelf(String heading, List<TidalClient.Collection> items) {
        shelf(heading, null, null, items);
    }

    void shelf(String heading, String more, Runnable openMore, List<TidalClient.Collection> items) {
        if (items.isEmpty()) return;
        sectionLink(heading, more, openMore);
        shelfRow(ui.content, Math.min(12, items.size()), null, (card, i) -> {
            TidalClient.Collection item = items.get(i);
            ImageView cover = shelfCover();
            ui.artwork.load(cover, item.cover, 320, item.title);
            TextView caption = addShelfCard(card, cover, item.title, item.subtitle,
                    () -> ui.catalogueScreens.openCollection(item));
            ui.downloadScreens.mark(() -> {
                int saved = item.kind == TidalClient.Collection.Kind.ALBUM && ui.downloaded != null ? ui.downloaded.displayCount(item) : 0;
                caption.setText(saved > 0 ? "本地 " + saved + " 首 · " + item.subtitle : item.subtitle);
                caption.setTextColor(saved > 0 ? ACCENT : MUTED);
                caption.setVisibility(saved > 0 || !item.subtitle.isEmpty() ? View.VISIBLE : View.GONE);
            });
        });
    }

    /** Horizontally scrolling row of songs. */
    void trackShelf(String heading, String more, Runnable openMore, List<TidalClient.Track> tracks) {
        if (tracks.isEmpty()) return;
        sectionLink(heading, more, openMore);
        String tag = "最近播放".equals(heading) && ui.homeSource == SearchSource.LOCAL ? "home-recent" : null;
        shelfRow(ui.content, Math.min(20, tracks.size()), tag, (card, index) -> {
            TidalClient.Track track = tracks.get(index);
            ImageView cover = shelfCover();
            ui.artwork.load(cover, track, 320);
            TextView caption = addShelfCard(card, cover, UiKit.displayTitle(track), track.artist,
                    () -> ui.catalogueScreens.playTrackInList(tracks, index));
            if (!track.isLocal()) ui.downloadScreens.mark(() -> {
                String hint = ui.downloaded == null ? null : ui.downloaded.displayMark(track);
                caption.setText(hint == null ? track.artist : hint + " · " + track.artist);
                caption.setTextColor(hint == null ? MUTED : ACCENT);
                caption.setVisibility(hint != null || !track.artist.isEmpty() ? View.VISIBLE : View.GONE);
            });
        });
    }

    private interface CardBinder { void bind(LinearLayout card, int index); }

    /** Reserve the entire fling range, but inflate covers and text only near the horizontal viewport. */
    private void shelfRow(LinearLayout parent, int count, String tag, CardBinder binder) {
        HorizontalScrollView scroll = new HorizontalScrollView(ui);
        scroll.setTag(tag);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = ui.row();
        row.setBaselineAligned(false);
        row.setGravity(Gravity.TOP);
        int width = ui.dp(coverDp());
        int gap = ui.dp(12);
        int stride = width + gap;
        for (int i = 0; i < count; i++) {
            LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(width, -2);
            if (i != 0) cell.setMarginStart(gap);
            row.addView(ui.column(), cell);
        }
        scroll.addView(row);
        parent.addView(scroll);
        LinearLayout page = ui.content;
        int screen = ui.dp(ui.getResources().getConfiguration().screenWidthDp);
        Integer saved = tag == null ? null : rowOffsets.get(tag);
        // The final viewport depends on window insets. Let HorizontalScrollView clamp on layout.
        int start = saved == null ? 0 : Math.max(0, Math.min(saved, (count - 1) * stride));
        int initial = HomeShelfWindow.initial(start, screen, stride, count, gap);
        bindCards(row, binder, initial, screen, stride);
        if (start > 0) scroll.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View view, int l, int t, int r, int b,
                                                  int oldL, int oldT, int oldR, int oldB) {
                view.removeOnLayoutChangeListener(this);
                if (page == ui.content) {
                    view.scrollTo(start, 0);
                    rowOffsets.put(tag, view.getScrollX());
                }
            }
        });
        if (tag == null && count == HomeShelfWindow.end(0, screen, stride, count)) return;
        boolean[] scheduled = { false };
        scroll.setOnScrollChangeListener((view, x, y, oldX, oldY) -> {
            if (page != ui.content || !view.isAttachedToWindow()) return;
            if (tag != null) rowOffsets.put(tag, Math.max(0, x));
            if (scheduled[0]) return;
            scheduled[0] = true;
            // HorizontalScrollView also scrolls during draw. Do not attach children in that callback.
            view.postOnAnimation(() -> {
                scheduled[0] = false;
                if (page == ui.content && view.isAttachedToWindow())
                    bindCards(row, binder, view.getScrollX(), view.getWidth(), stride);
            });
        });
    }

    private static void bindCards(LinearLayout row, CardBinder binder, int x, int viewport, int stride) {
        int end = HomeShelfWindow.end(x, viewport, stride, row.getChildCount());
        for (int i = HomeShelfWindow.start(x, stride); i < end; i++) {
            LinearLayout card = (LinearLayout) row.getChildAt(i);
            if (card.getChildCount() == 0) binder.bind(card, i);
        }
    }

    private int coverDp() {
        int width = ui.getResources().getConfiguration().screenWidthDp;
        return Math.max(104, Math.min(160, width / 3));
    }

    private ImageView shelfCover() {
        return ui.art(coverDp());
    }

    private TextView addShelfCard(LinearLayout card, ImageView cover, String title, String detail, Runnable open) {
        if (open != null) {
            card.setOnClickListener(v -> open.run());
            ui.longPressToInspect(card, "完整名称", () -> title, () -> detail);
            card.setFocusable(true);
        }
        card.addView(cover);
        TextView name = ui.lines(title, 13, INK, true, 2);
        name.setPadding(0, ui.dp(6), 0, 0);
        card.addView(name);
        TextView caption = ui.lines(detail, 11, MUTED, false, 2);
        caption.setPadding(0, ui.dp(2), 0, 0);
        caption.setVisibility(detail.isEmpty() ? View.GONE : View.VISIBLE);
        card.addView(caption);
        card.setContentDescription(detail.isEmpty() ? title : title + "，" + detail);
        return caption;
    }

    void sectionLink(String heading, String more, Runnable openMore) {
        sectionLink(ui.content, heading, more, openMore);
    }

    private TextView sectionLink(LinearLayout parent, String heading, String more, Runnable openMore) {
        TextView title = ui.sectionHeading(heading);
        if (more == null || openMore == null) {
            title.setPadding(0, ui.dp(10), 0, ui.dp(6));
            parent.addView(title);
            return title;
        }
        LinearLayout line = ui.row();
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setPadding(0, ui.dp(10), 0, ui.dp(6));
        line.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Button open = ui.action(more, heading + "，" + more, openMore);
        open.setTextSize(13);
        open.setPadding(ui.dp(8), 0, 0, 0);
        line.addView(open);
        parent.addView(line);
        return title;
    }
}
