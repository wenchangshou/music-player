package com.tidalgui.player;

import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.media3.common.util.UnstableApi;

import org.json.JSONException;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.tidalgui.player.ListeningRoomColors.ACCENT_BORDER;
import static com.tidalgui.player.ListeningRoomColors.BORDER;
import static com.tidalgui.player.ListeningRoomColors.GOLD;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.SELECTED_SURFACE;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/** Portraits, biographies and repertoire from the bundled catalogue. */
@UnstableApi
final class ClassicalGuideScreens {
    private final MainActivity ui;
    private final ClassicalScreens hall;
    private ClassicalGuide guide;
    ClassicalGuide.Index index;
    private final android.util.LruCache<String, Bitmap> portraits = new android.util.LruCache<String, Bitmap>(16 * 1024) {
        @Override protected int sizeOf(String key, Bitmap value) {
            return Math.max(1, value.getAllocationByteCount() / 1024);
        }
    };
    private final Set<String> missingPortraits = new HashSet<>();
    private final Set<String> expandedSources = new HashSet<>();
    private volatile long lastIntroSyncMs = 0L;
    private volatile boolean introSyncing = false;
    private final boolean[] collection = new boolean[2];
    private String era = "";
    private String form = "";
    private String composer = "";
    private int coverage;
    private static final String[] COVERAGE = {"全部作品", "已有录音", "未匹配馆藏"};

    ClassicalGuideScreens(ClassicalScreens hall) {
        this.hall = hall;
        ui = hall.ui;
    }

    /** Runs on the same worker as the classical library index. */
    void bind(ClassicalMeta.Catalogue library) {
        if (guide == null) {
            try (InputStream data = ui.getAssets().open("classical/guide.json")) {
                guide = ClassicalGuide.parse(TidalClient.readText(data, 2 * 1024 * 1024));
            } catch (IOException | JSONException error) {
                android.util.Log.w("ClassicalGuide", "Guide unavailable", error);
                guide = new ClassicalGuide();
            }
        }
        syncRemoteIntroductionsBlocking();
        index = new ClassicalGuide.Index(guide, library);
    }

    private boolean syncRemoteIntroductionsBlocking() {
        if (guide == null || PureLocal.on(ui) || !MediaServerClient.isLoggedIn(ui)) return false;
        try {
            Map<String, String> remote = MediaServerClient.fetchClassicalGuideIntroductions(ui);
            lastIntroSyncMs = System.currentTimeMillis();
            return guide.applyIntroductions(remote);
        } catch (IOException ignored) {
            return false;
        }
    }

    /** Refresh persisted introductions from the server without requiring a library rescan. */
    void refreshRemoteAsync(boolean force) {
        if (guide == null || introSyncing || PureLocal.on(ui) || !MediaServerClient.isLoggedIn(ui)) return;
        long now = System.currentTimeMillis();
        if (!force && now - lastIntroSyncMs < 5_000L) return;
        introSyncing = true;
        ui.worker.submit(() -> {
            try {
                boolean changed = syncRemoteIntroductionsBlocking();
                if (changed) {
                    ui.handler.post(() -> {
                        if (!ui.isDestroyed() && !ui.isFinishing() && ui.page == Page.CLASSICAL) ui.render();
                    });
                }
            } finally {
                introSyncing = false;
            }
        });
    }

    String stateKey() {
        if (hall.composerKey != null) return "profile:" + hall.profileTab;
        if (hall.subTab > 1 || collection[hall.subTab]) return "collection";
        return hall.subTab == 0 ? "portraits:" + era : "guide:" + composer + ":" + form + ":" + coverage;
    }

    String composerName(String key) {
        ClassicalGuide.Composer person = guide == null ? null : guide.composers.get(key);
        return person == null ? "" : person.name;
    }

    boolean inCollection(int tab) {
        return tab > 1 || collection[tab];
    }

    void collection(int tab, boolean enabled) {
        if (tab < 2) collection[tab] = enabled;
    }

    boolean showSelector(int tab) {
        if (tab > 1 || guide == null || guide.composers.isEmpty()) return false;
        String label = tab == 0 ? "人物馆" : "作品图鉴";
        ui.content.addView(ui.pills(new String[]{label, "我的馆藏"}, collection[tab] ? 1 : 0, chosen -> {
            collection[tab] = chosen == 1;
            hall.clearSearch();
            ui.render();
        }), below(8));
        return !collection[tab];
    }

    void show(ClassicalMeta.Catalogue library, String query) {
        if (hall.subTab == 0) showComposers(library, query.trim().split("\\s+"));
        else showWorks(query);
    }

    private void showComposers(ClassicalMeta.Catalogue library, String[] tokens) {
        Set<String> eras = new LinkedHashSet<>();
        List<ClassicalGuide.Composer> shown = new ArrayList<>();
        for (ClassicalGuide.Composer person : guide.composers.values()) {
            if (!person.era.isEmpty()) eras.add(person.era);
            if (!era.isEmpty() && !era.equals(person.era)) continue;
            if (ClassicalGuide.matches(person.searchText, tokens)) shown.add(person);
        }
        List<String> labels = new ArrayList<>();
        labels.add("全部时期");
        labels.addAll(eras);
        ui.content.addView(ui.pills(labels.toArray(new String[0]), era.isEmpty() ? 0 : labels.indexOf(era), i -> {
            era = i == 0 ? "" : labels.get(i);
            ui.render();
        }), below(10));
        if (shown.isEmpty()) {
            ui.empty("没有匹配的作曲家", "可切换时期，或在我的馆藏中查找其他作曲家。");
            return;
        }
        int columns = Math.max(2, ui.getResources().getConfiguration().screenWidthDp / 180);
        for (int i = 0; i < shown.size(); i += columns) {
            LinearLayout row = ui.row();
            for (int j = 0; j < columns; j++) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -1, 1);
                if (j > 0) lp.leftMargin = ui.dp(10);
                if (i + j >= shown.size()) {
                    row.addView(new View(ui), lp);
                    continue;
                }
                ClassicalGuide.Composer person = shown.get(i + j);
                ClassicalMeta.ComposerEntry local = library.composerByKey.get(person.key);
                LinearLayout card = card();
                card.setGravity(Gravity.CENTER_HORIZONTAL);
                card.addView(portrait(person, 84));
                TextView name = heading(person.name, 16);
                name.setPadding(0, ui.dp(8), 0, ui.dp(3));
                name.setGravity(Gravity.CENTER);
                card.addView(name);
                TextView dates = ui.single(person.years, 12, MUTED, false);
                dates.setGravity(Gravity.CENTER);
                card.addView(dates);
                String count = local == null ? "代表作 " + person.works.size() : "馆藏 " + local.works.size() + " 部";
                TextView caption = ui.single(count, 12, local == null ? MUTED : GOLD, true);
                caption.setGravity(Gravity.CENTER);
                caption.setPadding(0, ui.dp(4), 0, 0);
                card.addView(caption);
                card.setOnClickListener(v -> openProfile(person));
                row.addView(card, lp);
            }
            ui.content.addView(row, below(10));
        }
    }

    private void openProfile(ClassicalGuide.Composer person) {
        ui.pushCurrentForBack();
        hall.openComposer(person.key, false);
        ui.render();
    }

    /** Return false when the original library view should handle this composer. */
    boolean showProfile(String key, ClassicalMeta.ComposerEntry local) {
        ClassicalGuide.Composer person = guide.composers.get(key);
        if (person == null) return false;
        int selected = hall.profileTab;
        String count = local == null ? "" : " " + local.works.size();
        ui.content.addView(ui.tabs(new String[]{"人物小传", "代表作", "馆藏" + count}, selected, chosen -> {
            hall.profileTab = chosen;
            ui.render();
        }), below(8));
        if (selected == 2 && local != null) return false;

        LinearLayout hero = card();
        LinearLayout identity = ui.row();
        identity.addView(portrait(person, 86));
        LinearLayout text = ui.column();
        text.setPadding(ui.dp(14), 0, 0, 0);
        text.addView(ui.text(person.era + " · " + person.origin, 12, GOLD, true));
        TextView title = heading(person.fullName, 18);
        title.setPadding(0, ui.dp(4), 0, ui.dp(3));
        text.addView(title);
        text.addView(ui.text(person.latin, 12, MUTED, false));
        text.addView(ui.text(person.years, 12, MUTED, false));
        identity.addView(text, new LinearLayout.LayoutParams(0, -2, 1));
        hero.addView(identity);
        if (selected == 0) {
            TextView bio = paragraph(person.bio, 14);
            bio.setPadding(0, ui.dp(12), 0, 0);
            hero.addView(bio);
            appendSources(hero, person);
        }
        ui.content.addView(hero, below(8));
        appendCycles(ui.content, person, null);

        if (selected == 2) {
            ui.empty("尚未收藏该作曲家的录音", "在代表作中查找录音，或导入本机的古典音乐目录。");
            ui.content.addView(ui.secondary("浏览代表作", () -> {
                hall.profileTab = 1;
                ui.render();
            }));
        } else if (selected == 1) {
            for (ClassicalGuide.Work work : person.works) ui.content.addView(workCard(work, false), below(10));
        } else {
            if (!person.works.isEmpty()) {
                ui.section("入门推荐");
                ui.content.addView(workCard(person.works.get(0), false), below(8));
            }
            if (!person.timeline.isEmpty()) {
                ui.section("生平年表");
                LinearLayout timeline = card();
                for (String[] event : person.timeline) {
                    LinearLayout row = ui.row();
                    row.setGravity(Gravity.TOP);
                    row.setPadding(0, ui.dp(5), 0, ui.dp(5));
                    TextView date = ui.text(event[0], 13, GOLD, true);
                    date.setFontFeatureSettings("tnum");
                    row.addView(date, new LinearLayout.LayoutParams(ui.dp(68), -2));
                    row.addView(paragraph(event[1], 13), new LinearLayout.LayoutParams(0, -2, 1));
                    timeline.addView(row);
                }
                ui.content.addView(timeline, below(8));
            }
        }
        return true;
    }

    private void appendSources(LinearLayout parent, ClassicalGuide.Composer person) {
        boolean hasImage = !person.imageCredit.isEmpty() || !person.imageLicense.isEmpty()
                || !person.imageSource.isEmpty() || !person.licenseUrl.isEmpty();
        if (person.source.isEmpty() && !hasImage) return;
        String label = !hasImage ? "资料来源" : person.source.isEmpty() ? "图片授权" : "资料与图片授权";
        LinearLayout details = ui.column();
        String attribution = person.imageCredit;
        if (!person.imageLicense.isEmpty()) {
            attribution += (attribution.isEmpty() ? "" : " · ") + person.imageLicense;
        }
        if (!attribution.isEmpty()) {
            TextView credit = ui.text(attribution, 12, MUTED, false);
            credit.setLineSpacing(ui.dp(3), 1f);
            credit.setTextIsSelectable(true);
            details.addView(credit);
        }
        LinearLayout links = ui.row();
        ClassicalArtistScreens.addLink(ui, links, "资料来源", person.source);
        ClassicalArtistScreens.addLink(ui, links, "图片来源", person.imageSource);
        ClassicalArtistScreens.addLink(ui, links, "许可条款", person.licenseUrl);
        if (links.getChildCount() > 0) details.addView(links);
        Button toggle = ui.action(label, label, null);
        toggle.setTextColor(GOLD);
        toggle.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        toggle.setPadding(0, 0, 0, 0);
        Runnable update = () -> {
            boolean open = expandedSources.contains(person.key);
            details.setVisibility(open ? View.VISIBLE : View.GONE);
            toggle.setContentDescription((open ? "收起" : "展开") + label);
            toggle.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null,
                    new PlayerIcon(open ? "down" : "forward", GOLD, ui.dp(16)), null);
        };
        toggle.setOnClickListener(v -> {
            if (!expandedSources.add(person.key)) expandedSources.remove(person.key);
            update.run();
        });
        update.run();
        parent.addView(toggle, new LinearLayout.LayoutParams(-1, -2));
        parent.addView(details);
    }

    private void showWorks(String query) {
        List<String> names = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        names.add("全部作曲家");
        keys.add("");
        for (ClassicalGuide.Composer person : guide.composers.values()) {
            names.add(person.name);
            keys.add(person.key);
        }
        Set<String> forms = new LinkedHashSet<>();
        forms.add("全部体裁");
        List<ClassicalGuide.Work> shown = new ArrayList<>();
        for (ClassicalGuide.Work work : guide.works) {
            if (!work.form.isEmpty()) forms.add(work.form);
            if (!composer.isEmpty() && !work.composer.key.equals(composer)) continue;
            if (!form.isEmpty() && !form.equals(work.form)) continue;
            if ((coverage == 1 && index.count(work) == 0) || (coverage == 2 && index.count(work) > 0)) continue;
            if (work.matchesQuery(query)) shown.add(work);
        }
        List<String> genres = new ArrayList<>(forms);
        int selectedComposer = keys.indexOf(composer);
        int selectedGenre = form.isEmpty() ? 0 : genres.indexOf(form);
        ui.content.addView(ui.toolbar(
                selector("作曲家", names.toArray(new String[0]), selectedComposer, i -> composer = keys.get(i)),
                selector("体裁", genres.toArray(new String[0]), selectedGenre, i -> form = i == 0 ? "" : genres.get(i)),
                selector("馆藏", COVERAGE, coverage, i -> coverage = i)));
        if (shown.isEmpty()) {
            ui.empty("没有符合条件的作品", "可调整筛选条件，或在我的馆藏中查找更多作品。");
            ui.content.addView(ui.secondary("清除筛选", () -> {
                composer = form = hall.filterQuery = "";
                coverage = 0;
                ui.render();
            }));
            return;
        }
        ui.section("作品图鉴 · " + shown.size() + " 部");
        ui.mountRecycler(new RecyclerListKit.SlotAdapter(ui, shown.size(), 10,
                i -> workCard(shown.get(i), true)));
    }

    private Button selector(String title, String[] labels, int selected, UiKit.Choice choose) {
        Button button = ui.secondary(labels[selected], () -> new AlertDialog.Builder(ui)
                .setTitle(title).setSingleChoiceItems(labels, selected, (dialog, i) -> {
                    dialog.dismiss();
                    choose.at(i);
                    ui.render();
                }).setNegativeButton("取消", null).show());
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, new PlayerIcon("down", MUTED, ui.dp(14)), null);
        button.setCompoundDrawablePadding(ui.dp(5));
        button.setTextSize(12);
        button.setPadding(ui.dp(10), 0, ui.dp(10), 0);
        return button;
    }

    private LinearLayout workCard(ClassicalGuide.Work work, boolean withComposer) {
        LinearLayout card = card();
        LinearLayout top = ui.row();
        if (withComposer) {
            TextView name = ui.single(work.composer.name, 13, GOLD, true);
            name.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null,
                    new PlayerIcon("forward", GOLD, ui.dp(14)), null);
            name.setPadding(0, ui.dp(4), ui.dp(10), ui.dp(4));
            name.setContentDescription("查看作曲家 " + work.composer.name);
            name.setOnClickListener(v -> openProfile(work.composer));
            top.addView(name);
        }
        TextView code = ui.single(work.code, 12, MUTED, true);
        code.setFontFeatureSettings("tnum");
        top.addView(code, new LinearLayout.LayoutParams(0, -2, 1));
        top.addView(ui.single(work.form + (work.movements > 0 ? " · " + work.movements + " 个乐章" : ""),
                12, MUTED, false));
        card.addView(top);
        TextView title = heading(work.title, 17);
        title.setPadding(0, ui.dp(4), 0, 0);
        card.addView(title);
        if (!work.english.isEmpty()) card.addView(ui.text(work.english, 12, MUTED, false));
        if (!work.introduction.isEmpty()) {
            TextView label = ui.text("作品介绍", 11, GOLD, true);
            label.setPadding(0, ui.dp(9), 0, 0);
            card.addView(label);
            card.addView(paragraph(work.introduction, 13));
        }
        if (!work.note.isEmpty()) {
            TextView label = ui.text("聆听提示", 11, GOLD, true);
            label.setPadding(0, ui.dp(8), 0, 0);
            card.addView(label);
            TextView note = paragraph(work.note, 13);
            note.setPadding(0, ui.dp(3), 0, ui.dp(7));
            card.addView(note);
        }
        int count = index.count(work);
        List<SearchSource> sources = ui.allowedSearchSources();
        sources.remove(SearchSource.LOCAL);
        boolean online = !PureLocal.on(ui) && !sources.isEmpty();
        String label = count > 0 ? "查看 " + count + " 个录音" : online ? "在线搜索录音" : "复制搜索词";
        Runnable open = count > 0 ? () -> openRecordings(work)
                : online ? () -> search(work, sources) : () -> ui.copyText("作品", work.query());
        Button action = ui.withIcon(ui.secondary(label, open), count > 0 ? "library" : "search", GOLD);
        action.setTextSize(13);
        card.addView(action, new LinearLayout.LayoutParams(-1, -2));
        card.setOnClickListener(v -> open.run());
        return card;
    }

    private void search(ClassicalGuide.Work work, List<SearchSource> sources) {
        String[] choices = new String[sources.size()];
        for (int i = 0; i < sources.size(); i++) choices[i] = sources.get(i).label;
        new AlertDialog.Builder(ui).setTitle("在线搜索 · " + work.title)
                .setItems(choices, (dialog, i) -> ui.searchClassical(sources.get(i), work.query()))
                .setNegativeButton("取消", null).show();
    }

    private void openRecordings(ClassicalGuide.Work work) {
        List<ClassicalMeta.WorkEntry> entries = index.recordings(work);
        if (entries.isEmpty()) return;
        if (entries.size() == 1 || index.linked(entries.get(0))) {
            hall.openWork(entries.get(0), false);
            return;
        }
        String[] titles = new String[entries.size()];
        for (int i = 0; i < entries.size(); i++) {
            ClassicalMeta.WorkEntry entry = entries.get(i);
            titles[i] = entry.title + " · " + entry.performances.size() + " 个录音";
        }
        new AlertDialog.Builder(ui).setTitle(work.title).setItems(titles,
                (dialog, i) -> hall.openWork(entries.get(i), false)).setNegativeButton("取消", null).show();
    }

    void appendNote(LinearLayout hero, ClassicalMeta.WorkEntry entry) {
        ClassicalGuide.Work description = index.descriptions.get(entry.key);
        if (description == null) return;
        if (!description.introduction.isEmpty()) {
            TextView label = ui.text("作品介绍", 11, GOLD, true);
            label.setPadding(0, ui.dp(8), 0, 0);
            hero.addView(label);
            TextView introduction = paragraph(description.introduction, 13);
            introduction.setPadding(0, ui.dp(3), 0, 0);
            hero.addView(introduction);
        }
        if (!description.note.isEmpty()) {
            TextView label = ui.text("聆听提示", 11, GOLD, true);
            label.setPadding(0, ui.dp(8), 0, 0);
            hero.addView(label);
            TextView note = paragraph(description.note, 13);
            note.setPadding(0, ui.dp(3), 0, 0);
            hero.addView(note);
        }
        if (!description.movementSource.isEmpty()) {
            LinearLayout source = ui.row();
            ClassicalArtistScreens.addLink(ui, source, "查看乐章目录 · IMSLP ↗", description.movementSource);
            hero.addView(source);
        }
        appendCycles(hero, description.composer, description);
    }

    private void appendCycles(LinearLayout parent, ClassicalGuide.Composer composer, ClassicalGuide.Work work) {
        for (ClassicalCycle cycle : index.cycles.keySet()) {
            if (cycle.composer != composer || (work != null && !cycle.parts.contains(work))) continue;
            List<ClassicalCycle.Edition> versions = index.cycles.get(cycle);
            String text = "整套连播《" + cycle.title + "》 · " + versions.size() + " 个版本";
            Button button = ui.withIcon(ui.secondary(text, () -> {
                String[] options = new String[versions.size()];
                for (int i = 0; i < versions.size(); i++) {
                    ClassicalCycle.Edition edition = versions.get(i);
                    String time = edition.duration > 0 ? " · " + UiKit.formatTime(edition.duration * 1000) : "";
                    options[i] = edition.first.performerLine + "\n" + edition.first.editionMeta() + time;
                }
                String order = String.join(" · ", cycle.labels) + "  /  " + versions.get(0).tracks.size() + " 轨";
                new AlertDialog.Builder(ui).setTitle(order)
                        .setItems(options, (dialog, i) -> playOrdered(versions.get(i).tracks, "按乐章顺序播放？"))
                        .setNegativeButton("取消", null).show();
            }), "play", GOLD);
            LinearLayout.LayoutParams lp = below(parent == ui.content ? 8 : 0);
            if (parent != ui.content) lp.topMargin = ui.dp(10);
            parent.addView(button, lp);
        }
    }

    void playOrdered(List<TidalClient.Track> tracks, String question) {
        String target = ui.remoteScreens.remoteMode() ? ui.devices.target : null;
        boolean confirm;
        if (target != null) {
            for (TidalClient.Track track : tracks) {
                if (!ui.remoteScreens.canPlayRemotely(track)) {
                    ui.toast("此版本包含只能在本机播放的乐章");
                    return;
                }
            }
            RemoteDevices.State state = ui.devices.state;
            confirm = state == null || state.shuffle || state.repeat == 2;
        } else {
            if (ui.playback == null) return;
            confirm = ui.playback.shuffle || ui.playback.repeat == androidx.media3.common.Player.REPEAT_MODE_ONE;
        }
        Runnable play = () -> {
            String current = ui.remoteScreens.remoteMode() ? ui.devices.target : null;
            if (!java.util.Objects.equals(target, current)) {
                ui.toast("播放设备已切换，请重新选择版本");
                return;
            }
            if (target != null) ui.remoteScreens.remoteOrderedCycle(tracks);
            else if (ui.playback != null) {
                ui.playback.playOrderedCycle(tracks);
                ui.nowPlaying.updatePlayer();
            }
        };
        if (!confirm) {
            play.run();
            return;
        }
        String device = target == null ? "本机" : "「" + ui.devices.targetName() + "」";
        new AlertDialog.Builder(ui).setTitle(question)
                .setMessage(device + "将关闭随机播放和单曲循环，按顺序播放全部 " + tracks.size()
                        + " 轨。已开启的列表循环会保留。")
                .setNegativeButton("取消", null)
                .setPositiveButton("顺序播放", (dialog, which) -> play.run()).show();
    }

    FrameLayout portrait(String key, int size) {
        ClassicalGuide.Composer person = guide.composers.get(key);
        return person == null ? null : portrait(person, size);
    }

    private FrameLayout portrait(ClassicalGuide.Composer person, int size) {
        FrameLayout frame = new FrameLayout(ui);
        int pixels = ui.dp(size);
        frame.setLayoutParams(new LinearLayout.LayoutParams(pixels, pixels));
        frame.setBackground(ui.shapeWithStroke(SELECTED_SURFACE, ACCENT_BORDER, 1, size));
        frame.setClipToOutline(true);
        TextView initials = heading(person.name.substring(0, 1), 24);
        initials.setGravity(Gravity.CENTER);
        initials.setTextColor(GOLD);
        frame.addView(initials, new FrameLayout.LayoutParams(-1, -1));
        ImageView image = new ImageView(ui);
        image.setScaleType(ImageView.ScaleType.MATRIX);
        image.setTag(person.key);
        frame.addView(image, new FrameLayout.LayoutParams(-1, -1));
        Bitmap loaded = portraits.get(person.key);
        if (loaded != null && !loaded.isRecycled()) setPortrait(image, loaded, pixels, person.portraitY);
        else if (!missingPortraits.contains(person.key)) {
            ui.worker.submit(() -> {
                Bitmap bitmap = readPortrait(person.key);
                ui.handler.post(() -> {
                    if (ui.isDestroyed()) return;
                    if (bitmap == null) missingPortraits.add(person.key);
                    else {
                        portraits.put(person.key, bitmap);
                        if (person.key.equals(image.getTag())) {
                            setPortrait(image, bitmap, pixels, person.portraitY);
                        }
                    }
                });
            });
        }
        return frame;
    }

    // Match the guide's CSS object-position so the face stays inside the circle.
    private void setPortrait(ImageView view, Bitmap bitmap, int pixels, int positionY) {
        view.setImageBitmap(bitmap);
        int w = view.getDrawable().getIntrinsicWidth(), h = view.getDrawable().getIntrinsicHeight();
        float scale = pixels / (float) Math.min(w, h);
        android.graphics.Matrix transform = new android.graphics.Matrix();
        transform.setScale(scale, scale);
        transform.postTranslate((pixels - w * scale) / 2, (pixels - h * scale) * positionY / 100);
        view.setImageMatrix(transform);
    }

    private Bitmap readPortrait(String key) {
        String path = "classical/portraits/" + key + ".jpg";
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        try (InputStream bounds = ui.getAssets().open(path);
             InputStream data = ui.getAssets().open(path)) {
            BitmapFactory.decodeStream(bounds, null, options);
            options.inSampleSize = 1;
            while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > 512) {
                options.inSampleSize *= 2;
            }
            options.inJustDecodeBounds = false;
            return BitmapFactory.decodeStream(data, null, options);
        } catch (IOException ignored) {
            return null;
        }
    }

    private LinearLayout card() {
        LinearLayout card = ui.column();
        card.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14));
        card.setBackground(ui.shapeWithStroke(SURFACE, BORDER, 1, 14));
        return card;
    }

    private TextView heading(String title, int size) {
        TextView heading = ui.text(title, size, INK, true);
        heading.setTypeface(Typeface.SERIF, Typeface.BOLD);
        return heading;
    }

    private TextView paragraph(String text, int size) {
        TextView label = ui.text(text, size, INK, false);
        label.setLineSpacing(ui.dp(4), 1);
        return label;
    }

    private LinearLayout.LayoutParams below(int dp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = ui.dp(dp);
        return lp;
    }
}
