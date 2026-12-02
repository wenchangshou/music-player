package com.tidalgui.player;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.text.format.DateFormat;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.media3.common.util.UnstableApi;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.BORDER;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.RAISED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

@UnstableApi
final class NeteaseCommentsDialog {
    private final Activity activity;
    private final UiKit uiKit;
    private final NeteaseClient api;
    private final NeteaseCommentMatcher.Target target;
    private final ExecutorService worker;
    private final ExecutorService floors = Executors.newSingleThreadExecutor();
    private final Dialog dialog;
    private final TextView matchLine;
    private final Button switchMatchBtn;
    private final TextView summary;
    private final View popularIndicator;
    private final View latestIndicator;
    private final TextView status;
    private final LinearLayout latest;
    private final LinearLayout popular;
    private final ScrollView latestScroll;
    private final ScrollView popularScroll;
    private final Button latestTab;
    private final Button popularTab;
    private final Button more;
    private final Set<Long> displayed = new HashSet<>();
    private final java.text.DateFormat dateFormat;

    private long trackId;
    private List<NeteaseCommentMatcher.ScoredCandidate> lastCandidates = Collections.emptyList();
    private Future<?> resolveRequest;
    private Future<?> pageRequest;
    private Future<?> likesRequest;
    private int offset;
    private long before;
    private boolean resolving;
    private boolean unresolved;
    private boolean showingPopular = true;
    private boolean loaded;
    private boolean loading;
    private boolean failed;
    private boolean hasMore;
    private long total = -1;
    private long likes = -1;

    /** Opens NetEase comments for any track (NetEase, Local, Classical, TIDAL, Qobuz, SMB, WebDAV, Remote). */
    static void open(MainActivity ui, TidalClient.Track track) {
        if (ui == null || track == null) return;
        open(ui, NeteaseCommentMatcher.Target.fromTrack(track));
    }

    static void open(MainActivity ui, NeteaseCommentMatcher.Target target) {
        if (ui == null || target == null) return;
        if (PureLocal.on(ui)) {
            ui.toast("纯本地模式下不联网查看评论");
            return;
        }
        if (target.directNeteaseId <= 0 && target.title.isEmpty()) {
            ui.toast("当前歌曲缺少标题信息，无法匹配评论");
            return;
        }
        NeteaseClient client = ui.playback != null
                ? ui.playback.netease()
                : new NeteaseClient(ui.getSharedPreferences("tidal", Context.MODE_PRIVATE));
        new NeteaseCommentsDialog(ui, ui, client, target, ui.worker).show();
    }

    NeteaseCommentsDialog(Activity activity, NeteaseClient api, TidalClient.Track track,
                          ExecutorService worker) {
        this(activity, activity instanceof UiKit ? (UiKit) activity : null, api,
                NeteaseCommentMatcher.Target.fromTrack(track), worker);
    }

    private NeteaseCommentsDialog(Activity activity, UiKit uiKit, NeteaseClient api,
                                  NeteaseCommentMatcher.Target target, ExecutorService worker) {
        this.activity = activity;
        this.uiKit = uiKit;
        this.api = api;
        this.target = target;
        this.trackId = target.directNeteaseId;
        this.worker = worker;
        dateFormat = DateFormat.getMediumDateFormat(activity);

        dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout sheet = column();
        GradientDrawable surface = rounded(SURFACE, 0);
        float corner = dp(20);
        surface.setCornerRadii(new float[]{corner, corner, corner, corner, 0, 0, 0, 0});
        sheet.setBackground(surface);
        sheet.setClipToOutline(true);

        View grabber = new View(activity);
        grabber.setBackground(rounded(BORDER, 2));
        LinearLayout.LayoutParams grabberLp = new LinearLayout.LayoutParams(dp(36), dp(4));
        grabberLp.gravity = Gravity.CENTER_HORIZONTAL;
        grabberLp.topMargin = dp(8);
        sheet.addView(grabber, grabberLp);

        LinearLayout header = row();
        header.setPadding(dp(16), dp(12), dp(8), 0);
        LinearLayout titleCol = column();
        titleCol.addView(text("网易云评论", 18, INK, true));
        String song = target.artist.isEmpty() ? target.title : target.title + " · " + target.artist;
        titleCol.addView(singleLine(song, 12, MUTED, false));
        matchLine = singleLine("", 11, ACCENT, false);
        matchLine.setPadding(0, dp(2), 0, 0);
        matchLine.setVisibility(target.directNeteaseId > 0 ? View.GONE : View.VISIBLE);
        titleCol.addView(matchLine);
        header.addView(titleCol, new LinearLayout.LayoutParams(0, -2, 1));

        if (target.directNeteaseId <= 0) {
            switchMatchBtn = button("切换匹配", RAISED);
            switchMatchBtn.setTextSize(12);
            switchMatchBtn.setTextColor(ACCENT);
            switchMatchBtn.setPadding(dp(10), dp(5), dp(10), dp(5));
            GradientDrawable pill = rounded(RAISED, 14);
            pill.setStroke(dp(1), BORDER);
            switchMatchBtn.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(ListeningRoomColors.PRESS_TINT), pill, rounded(Color.WHITE, 14)));
            LinearLayout.LayoutParams switchLp = new LinearLayout.LayoutParams(-2, dp(32));
            switchLp.setMarginEnd(dp(4));
            switchMatchBtn.setOnClickListener(v -> openCandidatePicker());
            header.addView(switchMatchBtn, switchLp);
        } else {
            switchMatchBtn = null;
        }

        Button close = button("×", Color.TRANSPARENT);
        close.setTextSize(24);
        close.setContentDescription("关闭评论");
        close.setOnClickListener(view -> dialog.dismiss());
        header.addView(close, new LinearLayout.LayoutParams(dp(44), dp(44)));
        sheet.addView(header);

        summary = text("", 12, MUTED, false);
        summary.setPadding(dp(16), dp(5), dp(16), 0);
        sheet.addView(summary);

        LinearLayout tabs = row();
        tabs.setPadding(dp(12), dp(1), dp(12), 0);
        popularTab = button("热门", Color.TRANSPARENT);
        latestTab = button("最新", Color.TRANSPARENT);
        popularTab.setOnClickListener(view -> selectTab(true));
        latestTab.setOnClickListener(view -> selectTab(false));
        popularIndicator = new View(activity);
        latestIndicator = new View(activity);
        tabs.addView(tab(popularTab, popularIndicator), new LinearLayout.LayoutParams(0, -2, 1));
        tabs.addView(tab(latestTab, latestIndicator), new LinearLayout.LayoutParams(0, -2, 1));
        sheet.addView(tabs);
        sheet.addView(divider());

        popular = column();
        latest = column();
        popularScroll = scroll(popular);
        latestScroll = scroll(latest);
        status = text("", 13, MUTED, false);
        status.setGravity(Gravity.CENTER);
        status.setPadding(dp(20), dp(12), dp(20), dp(8));
        more = button("加载更多", RAISED);
        more.setOnClickListener(view -> {
            if (unresolved) {
                if (!lastCandidates.isEmpty()) showCandidateSheet(lastCandidates);
                else promptCustomSearch();
            } else if (trackId <= 0) {
                resolveAndLoad(null, false);
            } else {
                load();
            }
        });
        sheet.addView(popularScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        sheet.addView(latestScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        sheet.addView(status);
        LinearLayout.LayoutParams moreParams = new LinearLayout.LayoutParams(-1, dp(46));
        moreParams.setMargins(dp(20), 0, dp(20), dp(12));
        sheet.addView(more, moreParams);
        selectTab(true);
        dialog.setContentView(sheet);
        dialog.setOnDismissListener(ignored -> {
            if (resolveRequest != null) resolveRequest.cancel(true);
            if (pageRequest != null) pageRequest.cancel(true);
            if (likesRequest != null) likesRequest.cancel(true);
            floors.shutdownNow();
        });
    }

    private void selectTab(boolean hot) {
        showingPopular = hot;
        popularTab.setSelected(hot);
        latestTab.setSelected(!hot);
        popularIndicator.setVisibility(hot ? View.VISIBLE : View.INVISIBLE);
        latestIndicator.setVisibility(hot ? View.INVISIBLE : View.VISIBLE);
        popularTab.setTextColor(hot ? ACCENT : MUTED);
        latestTab.setTextColor(hot ? MUTED : ACCENT);
        popularScroll.setVisibility(hot ? View.VISIBLE : View.GONE);
        latestScroll.setVisibility(hot ? View.GONE : View.VISIBLE);
        updateFooter();
    }

    void show() {
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawableResource(android.R.color.transparent);
            window.setGravity(Gravity.BOTTOM);
            int available = dp(activity.getResources().getConfiguration().screenHeightDp);
            window.setLayout(-1, Math.round(available * 0.84f));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0.43f);
        }
        updateCounts();
        if (trackId > 0) {
            startTrackLoad(trackId);
            return;
        }
        TidalClient.Track cached = NeteaseCommentMatcher.loadCached(activity, target);
        if (cached != null && cached.id > 0) {
            applyMatchedTrack(cached, false);
        } else {
            resolveAndLoad(null, false);
        }
    }

    private void applyMatchedTrack(TidalClient.Track matched, boolean persist) {
        if (persist) {
            NeteaseCommentMatcher.saveCached(activity, target, matched);
        }
        unresolved = false;
        resolving = false;
        String desc = matched.artist.isEmpty() ? matched.title : matched.title + " - " + matched.artist;
        if (!matched.album.isEmpty()) desc += " · 《" + matched.album + "》";
        matchLine.setText("网易云匹配：" + desc);
        matchLine.setVisibility(View.VISIBLE);
        resetCommentsState();
        startTrackLoad(matched.id);
    }

    private void resetCommentsState() {
        if (pageRequest != null) pageRequest.cancel(true);
        if (likesRequest != null) likesRequest.cancel(true);
        popular.removeAllViews();
        latest.removeAllViews();
        displayed.clear();
        offset = 0;
        before = 0;
        loaded = false;
        loading = false;
        failed = false;
        hasMore = false;
        total = -1;
        likes = -1;
        updateCounts();
    }

    private void startTrackLoad(long id) {
        this.trackId = id;
        load();
        likesRequest = worker.submit(() -> {
            long result;
            try {
                result = api.likes(id);
            } catch (Exception unavailable) {
                result = -1;
            }
            long count = result;
            activity.runOnUiThread(() -> {
                if (!active() || trackId != id) return;
                likes = count;
                updateCounts();
            });
        });
    }

    private void resolveAndLoad(String customQuery, boolean forcePicker) {
        if (resolveRequest != null) resolveRequest.cancel(true);
        resolving = true;
        unresolved = false;
        failed = false;
        matchLine.setText(customQuery == null ? "正在网易云匹配同名歌曲…" : "正在搜索：" + customQuery + "…");
        matchLine.setVisibility(View.VISIBLE);
        updateFooter();
        resolveRequest = worker.submit(() -> {
            try {
                NeteaseCommentMatcher.MatchResult res = NeteaseCommentMatcher.resolve(api, target, customQuery);
                activity.runOnUiThread(() -> {
                    if (!active()) return;
                    resolving = false;
                    lastCandidates = res.candidates;
                    if (forcePicker) {
                        updateFooter();
                        if (res.candidates.isEmpty()) {
                            if (uiKit != null) uiKit.toast("未搜到相关歌曲，请换个关键词试试");
                            promptCustomSearch();
                        } else {
                            showCandidateSheet(res.candidates);
                        }
                        return;
                    }
                    if (res.matched != null) {
                        applyMatchedTrack(res.matched, true);
                    } else {
                        unresolved = true;
                        matchLine.setText(res.candidates.isEmpty()
                                ? "未在网易云搜到同名歌曲"
                                : "找到相似歌曲，请手动确认版本");
                        updateFooter();
                    }
                });
            } catch (Exception error) {
                activity.runOnUiThread(() -> {
                    if (!active()) return;
                    resolving = false;
                    failed = true;
                    matchLine.setText("匹配失败：" + UiKit.readable(error));
                    updateFooter();
                });
            }
        });
    }

    private void openCandidatePicker() {
        if (resolving) return;
        if (!lastCandidates.isEmpty()) {
            showCandidateSheet(lastCandidates);
            return;
        }
        resolveAndLoad(null, true);
    }

    private void showCandidateSheet(List<NeteaseCommentMatcher.ScoredCandidate> candidates) {
        if (uiKit == null) {
            promptCustomSearch();
            return;
        }
        int limit = Math.min(15, candidates.size());
        List<String> labels = new ArrayList<>(limit + 1);
        for (int i = 0; i < limit; i++) {
            NeteaseCommentMatcher.ScoredCandidate c = candidates.get(i);
            TidalClient.Track t = c.track;
            long dur = DownloadTasks.length(t);
            String durText = dur > 0 ? " · " + UiKit.formatTime(dur * 1000L) : "";
            String albumText = t.album.isEmpty() ? "" : " · 《" + t.album + "》";
            String mark = t.id == trackId ? " ★当前" : c.confident ? " ★推荐" : "";
            labels.add(t.title + " - " + t.artist + albumText + durText + mark);
        }
        labels.add("🔍 自定义关键词搜索…");
        ActionSheet.list(uiKit, "选择要查看评论的网易云歌曲", labels.toArray(new String[0]), which -> {
            if (!active()) return;
            if (which == limit) {
                promptCustomSearch();
            } else if (which >= 0 && which < limit) {
                applyMatchedTrack(candidates.get(which).track, true);
            }
        });
    }

    private void promptCustomSearch() {
        EditText input = new EditText(activity);
        input.setSingleLine(true);
        String initial = target.defaultQuery();
        input.setText(initial);
        input.setSelection(initial.length());
        input.setHint("输入歌名 艺人（如中文译名）");
        LinearLayout box = column();
        box.setPadding(dp(20), dp(12), dp(20), dp(4));
        box.addView(input);
        new AlertDialog.Builder(activity)
                .setTitle("搜索网易云歌曲评论")
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("搜索", (d, w) -> {
                    String q = input.getText() == null ? "" : input.getText().toString().trim();
                    if (!q.isEmpty() && active()) {
                        resolveAndLoad(q, true);
                    }
                })
                .show();
    }

    private boolean active() {
        return dialog.isShowing() && !activity.isDestroyed();
    }

    private void load() {
        if (trackId <= 0) return;
        loading = true;
        failed = false;
        updateFooter();
        long currentId = trackId;
        int start = offset;
        long cursor = offset >= 5000 ? before : 0;
        pageRequest = worker.submit(() -> {
            try {
                JSONObject page = api.comments(currentId, Math.min(start, 5000), cursor);
                activity.runOnUiThread(() -> {
                    if (active() && trackId == currentId) display(page);
                });
            } catch (Exception error) {
                activity.runOnUiThread(() -> {
                    if (!active() || trackId != currentId) return;
                    loading = false;
                    failed = true;
                    updateFooter();
                });
            }
        });
    }

    private void display(JSONObject page) {
        total = page.optLong("total", total);
        updateCounts();
        if (!loaded) {
            loaded = true;
            JSONArray hot = page.optJSONArray("hotComments");
            if (hot != null) addComments(popular, hot, new HashSet<>());
        }
        JSONArray entries = page.optJSONArray("comments");
        int count = entries == null ? 0 : entries.length();
        long last = entries == null ? 0 : addComments(latest, entries, displayed);
        boolean advanced = count > 0 && (offset < 5000 || (last > 0 && last < before));
        offset += count;
        if (last > 0) before = last;
        hasMore = page.optBoolean("more") && advanced && (offset < 5000 || before > 0);
        loading = false;
        updateFooter();
    }

    private void updateFooter() {
        String notice = "";
        if (resolving) notice = "正在匹配网易云歌曲…";
        else if (unresolved) {
            notice = lastCandidates.isEmpty()
                    ? "未在网易云找到同名歌曲，可输入中文译名或其他关键词搜索"
                    : "为避免错配翻唱版本，请从搜索结果中确认歌曲";
        } else if (loading) notice = "正在加载评论…";
        else if (failed) notice = trackId <= 0 ? "匹配歌曲失败，请检查网络后重试" : "评论加载失败";
        else if (loaded && (showingPopular ? popular : latest).getChildCount() == 0) {
            notice = showingPopular ? "暂无热门评论，可切到「最新」查看" : "暂无评论";
        }
        status.setText(notice);
        status.setVisibility(notice.isEmpty() ? View.GONE : View.VISIBLE);

        if (resolving || loading) {
            more.setVisibility(View.GONE);
        } else if (unresolved) {
            more.setText(lastCandidates.isEmpty() ? "自定义关键词搜索" : "选择匹配歌曲 (" + lastCandidates.size() + ")");
            more.setVisibility(View.VISIBLE);
        } else if (failed) {
            more.setText("重试");
            more.setVisibility(View.VISIBLE);
        } else if (!showingPopular && hasMore) {
            more.setText("加载更多");
            more.setVisibility(View.VISIBLE);
        } else {
            more.setVisibility(View.GONE);
        }
    }

    private long addComments(LinearLayout list, JSONArray entries, Set<Long> seen) {
        long last = 0;
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            if (entry == null) continue;
            long id = entry.optLong("commentId");
            long time = entry.optLong("time");
            if (time > 0) last = time;
            if (id > 0 && !seen.add(id)) continue;
            if (entry.optLong("parentCommentId") != 0) continue;
            JSONObject user = entry.optJSONObject("user");
            String nickname = user == null || user.isNull("nickname") ? "网易云用户" : user.optString("nickname");
            LinearLayout card = column();
            GradientDrawable cardBg = rounded(RAISED, 14);
            card.setBackground(cardBg);
            card.setPadding(dp(12), dp(12), dp(12), dp(10));

            LinearLayout meta = row();
            TextView avatar = text(nickname.isEmpty() ? "云" : nickname.substring(0, 1), 14, ACCENT, true);
            avatar.setGravity(Gravity.CENTER);
            avatar.setBackground(rounded(ListeningRoomColors.ACCENT_TINT_STRONG, 16));
            meta.addView(avatar, new LinearLayout.LayoutParams(dp(32), dp(32)));

            LinearLayout author = column();
            author.setPadding(dp(10), 0, 0, 0);
            author.addView(singleLine(nickname, 14, INK, true));
            if (time > 0) author.addView(text(when(time), 11, MUTED, false));
            meta.addView(author, new LinearLayout.LayoutParams(0, -2, 1));
            long stars = entry.optLong("likedCount", -1);
            if (stars > 0) {
                TextView votes = text("♥ " + compact(stars), 12, ACCENT, true);
                votes.setPadding(dp(8), dp(4), dp(8), dp(4));
                votes.setBackground(rounded(ListeningRoomColors.ACCENT_TINT, 10));
                meta.addView(votes);
            }
            card.addView(meta);
            if (!entry.isNull("content")) {
                TextView content = text(entry.optString("content"), 15, INK, false);
                content.setPadding(0, dp(8), 0, 0);
                content.setLineSpacing(dp(3), 1f);
                card.addView(content);
                Button toggle = button("展开全文", Color.TRANSPARENT);
                toggle.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                toggle.setTextColor(ACCENT);
                toggle.setVisibility(View.GONE);
                toggle.setOnClickListener(view -> {
                    boolean expand = content.getMaxLines() == 5;
                    content.setMaxLines(expand ? Integer.MAX_VALUE : 5);
                    toggle.setText(expand ? "收起" : "展开全文");
                });
                card.addView(toggle, new LinearLayout.LayoutParams(dp(88), dp(40)));
                content.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                    @Override public void onLayoutChange(View view, int left, int top, int right, int bottom,
                                                         int oldLeft, int oldTop, int oldRight, int oldBottom) {
                        if (right <= left || content.getLayout() == null) return;
                        content.removeOnLayoutChangeListener(this);
                        content.post(() -> {
                            if (!active() || content.getLineCount() <= 5) return;
                            content.setMaxLines(5);
                            content.setEllipsize(TextUtils.TruncateAt.END);
                            toggle.setVisibility(View.VISIBLE);
                        });
                    }
                });
            }
            if (entry.optLong("parentCommentId") == 0 && id > 0) {
                LinearLayout replies = column();
                card.addView(replies);
                loadReplies(replies, trackId, id, 0, 2, nickname);
            }
            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
            cardLp.setMargins(dp(12), dp(8), dp(12), 0);
            list.addView(card, cardLp);
        }
        return last;
    }

    private void loadReplies(LinearLayout replies, long songId, long parentId, long cursor, int limit, String owner) {
        floors.submit(() -> {
            try {
                JSONObject page = api.commentFloor(songId, parentId, cursor, limit);
                activity.runOnUiThread(() -> {
                    if (active() && trackId == songId) showReplies(replies, songId, parentId, page, owner);
                });
            } catch (Exception ignored) {
                // A missing thread leaves the comment as it is.
            }
        });
    }

    private void showReplies(LinearLayout replies, long songId, long parentId, JSONObject page, String owner) {
        int last = replies.getChildCount() - 1;
        if (last >= 0 && replies.getChildAt(last) instanceof Button) replies.removeViewAt(last);
        JSONArray entries = page.optJSONArray("comments");
        int count = entries == null ? 0 : entries.length();
        if (count > 0 && replies.getChildCount() == 0) {
            replies.setBackground(rounded(SURFACE, 10));
            replies.setPadding(dp(10), dp(6), dp(10), dp(4));
            LinearLayout.LayoutParams well = new LinearLayout.LayoutParams(-1, -2);
            well.topMargin = dp(10);
            replies.setLayoutParams(well);
        }
        for (int i = 0; i < count; i++) {
            JSONObject entry = entries.optJSONObject(i);
            if (entry == null || entry.isNull("content")) continue;
            TextView line = text("", 13, INK, false);
            line.setText(replyLine(entry, owner));
            line.setMaxLines(2);
            line.setEllipsize(TextUtils.TruncateAt.END);
            line.setPadding(0, dp(4), 0, dp(4));
            replies.addView(line);
        }
        long next = page.optLong("time");
        long rest = page.optLong("total") - replies.getChildCount();
        if (page.optBoolean("more") && next > 0 && rest > 0) {
            Button moreReplies = button("还有 " + compact(rest) + " 条回复", Color.TRANSPARENT);
            moreReplies.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            moreReplies.setTextColor(MUTED);
            moreReplies.setTextSize(12);
            moreReplies.setOnClickListener(view -> {
                moreReplies.setEnabled(false);
                loadReplies(replies, songId, parentId, next, 20, owner);
            });
            replies.addView(moreReplies, new LinearLayout.LayoutParams(-1, dp(28)));
        }
    }

    private CharSequence replyLine(JSONObject entry, String owner) {
        JSONObject user = entry.optJSONObject("user");
        String nickname = user == null || user.isNull("nickname") ? "网易云用户" : user.optString("nickname");
        String replyTo = "";
        JSONArray quoted = entry.optJSONArray("beReplied");
        if (quoted != null && quoted.length() > 0) {
            JSONObject quote = quoted.optJSONObject(0);
            JSONObject quoteUser = quote == null ? null : quote.optJSONObject("user");
            replyTo = quoteUser == null ? "" : quoteUser.optString("nickname");
        }
        SpannableStringBuilder line = new SpannableStringBuilder(nickname);
        line.setSpan(new StyleSpan(Typeface.BOLD), 0, line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        line.setSpan(new ForegroundColorSpan(MUTED), 0, line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (!replyTo.isEmpty() && !replyTo.equals(nickname) && !replyTo.equals(owner)) {
            int at = line.length();
            line.append(" 回复 ").append(replyTo);
            line.setSpan(new ForegroundColorSpan(MUTED), at, line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        line.append("  ").append(entry.optString("content"));
        return line;
    }

    private String when(long time) {
        long delta = System.currentTimeMillis() - time;
        if (delta < 60_000L) return "刚刚";
        if (delta < 3_600_000L) return (delta / 60_000L) + " 分钟前";
        if (delta < 86_400_000L) return (delta / 3_600_000L) + " 小时前";
        if (delta < 7L * 86_400_000L) return (delta / 86_400_000L) + " 天前";
        return dateFormat.format(new Date(time));
    }

    private static String compact(long value) {
        if (value < 10_000) return NumberFormat.getIntegerInstance().format(value);
        if (value < 100_000_000) {
            return String.format(java.util.Locale.CHINA, "%.1f万", value / 10_000d).replace(".0万", "万");
        }
        return String.format(java.util.Locale.CHINA, "%.1f亿", value / 100_000_000d).replace(".0亿", "亿");
    }

    private void updateCounts() {
        summary.setText("评论 " + count(total) + "  ·  红心 " + count(likes));
    }

    private LinearLayout tab(Button label, View indicator) {
        LinearLayout tab = column();
        tab.addView(label, new LinearLayout.LayoutParams(-1, dp(44)));
        indicator.setBackground(rounded(ACCENT, 1));
        LinearLayout.LayoutParams line = new LinearLayout.LayoutParams(dp(22), dp(2));
        line.gravity = Gravity.CENTER_HORIZONTAL;
        tab.addView(indicator, line);
        return tab;
    }

    private ScrollView scroll(LinearLayout content) {
        ScrollView scroll = new ScrollView(activity);
        scroll.setFillViewport(true);
        scroll.addView(content);
        return scroll;
    }

    private View divider() {
        View line = new View(activity);
        line.setBackgroundColor(RAISED);
        line.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(1)));
        return line;
    }

    private Button button(String label, int color) {
        Button button = new Button(activity);
        button.setText(label);
        button.setAllCaps(false);
        button.setStateListAnimator(null);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setPadding(0, 0, 0, 0);
        button.setTextColor(INK);
        styleButton(button, color);
        return button;
    }

    private void styleButton(Button button, int color) {
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(ListeningRoomColors.PRESS_TINT),
                rounded(color, 12), rounded(Color.WHITE, 12)));
    }

    private GradientDrawable rounded(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private LinearLayout row() {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    private TextView singleLine(String value, int size, int color, boolean bold) {
        TextView view = text(value, size, color, bold);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        return view;
    }

    private static String count(long count) {
        return count < 0 ? "—" : NumberFormat.getIntegerInstance().format(count);
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(activity);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(null, Typeface.BOLD);
        return view;
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
