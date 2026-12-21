package com.tidalgui.player;

import android.app.AlertDialog;
import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lyrics that follow playback, either as a dialog or inline in place of the cover on Now Playing.
 * Inline: tapping goes back to the cover, long-pressing a line seeks to it.
 */
final class LyricsDialog {
    interface Seek { void at(long millis); }

    private static final Pattern TIME = Pattern.compile("\\[(\\d{1,4}):(\\d{2})(?:[.:](\\d{1,3}))?]");
    private static final Pattern OFFSET = Pattern.compile("(?im)^\\s*\\[offset:([+-]?\\d{1,8})]");
    private final AlertDialog dialog;
    /** Inline only: tap (back to the cover) and the track changing. */
    private final Runnable tap;
    private final Runnable changed;
    private final ScrollView scroll;
    private final LinearLayout body;
    private final long trackId;
    private final Seek seek;
    private final List<Line> lines = new ArrayList<>();
    private int active = -1;
    private int lineOffset;

    private static final class Line {
        final long at;
        final String text;
        final String translation;

        Line(long at, String text) {
            this(at, text, "");
        }

        Line(long at, String text, String translation) {
            this.at = at;
            this.text = text;
            this.translation = translation == null ? "" : translation;
        }
    }

    LyricsDialog(Context context, TidalClient.Track track, Seek seek) {
        this(context, track, seek, false, null, null);
    }

    /** Lyrics shown in place of the cover; add {@link #view()} to the page. */
    static LyricsDialog inline(Context context, TidalClient.Track track, Seek seek, Runnable tap, Runnable changed) {
        return new LyricsDialog(context, track, seek, true, tap, changed);
    }

    private LyricsDialog(Context context, TidalClient.Track track, Seek seek, boolean inline,
            Runnable tap, Runnable changed) {
        trackId = track.id;
        this.seek = seek;
        this.tap = tap;
        this.changed = changed;
        scroll = new ScrollView(context);
        body = new LinearLayout(context);
        body.setOrientation(LinearLayout.VERTICAL);
        scroll.setMinimumHeight(dp(170));
        scroll.addView(body);
        if (inline) {
            body.setPadding(dp(24), dp(20), dp(24), dp(80));
            body.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
            scroll.setVerticalScrollBarEnabled(false);
            scroll.setFillViewport(true);
            scroll.setContentDescription("歌词，轻点跳转，点击空白返回封面");
            scroll.setOnClickListener(ignored -> tap.run());
            body.setOnClickListener(ignored -> tap.run());
            dialog = null;
        } else {
            body.setPadding(dp(24), dp(8), dp(24), dp(12));
            dialog = new AlertDialog.Builder(context).setTitle(track.title).setView(scroll)
                    .setPositiveButton("关闭", null).create();
        }
        body.addView(text("正在加载歌词…"));
    }

    View view() {
        return scroll;
    }

    void show(Runnable dismissed) {
        if (dialog == null) return;
        dialog.setOnDismissListener(ignored -> dismissed.run());
        dialog.show();
    }

    private static final String PREFS = "lyrics_prefs";

    static boolean showTranslation(Context context) {
        if (context == null) return true;
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean("show_translation", true);
    }

    static void setShowTranslation(Context context, boolean show) {
        if (context == null) return;
        context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean("show_translation", show).apply();
    }

    boolean hasTranslation() {
        for (Line l : lines) {
            if (!l.translation.isEmpty()) return true;
        }
        return false;
    }

    void refreshDisplay() {
        if (shown != null) display(shown);
    }

    /** The lyrics now on screen, or null while a message or something else shows. */
    JSONObject shown;

    void display(JSONObject data) {
        shown = data;
        lineOffset = 0;
        String subtitles = data.isNull("subtitles") ? "" : data.optString("subtitles");
        lines.clear();
        active = -1;
        Matcher shift = OFFSET.matcher(subtitles);
        long adjustment = shift.find() ? Long.parseLong(shift.group(1)) : 0;
        for (String raw : subtitles.split("\\r?\\n")) {
            String row = raw.trim();
            Matcher matcher = TIME.matcher(row);
            List<Long> timestamps = new ArrayList<>();
            int offset = 0;
            while (matcher.find() && matcher.start() == offset) {
                String fraction = matcher.group(3);
                long millis = Long.parseLong(matcher.group(1)) * 60000
                        + Long.parseLong(matcher.group(2)) * 1000;
                if (fraction != null) millis += Long.parseLong((fraction + "00").substring(0, 3));
                timestamps.add(Math.max(0, millis + adjustment));
                offset = matcher.end();
            }
            String value = row.substring(offset).trim();
            if (!value.isEmpty()) for (long stamp : timestamps) lines.add(new Line(stamp, value));
        }
        Collections.sort(lines, (a, b) -> Long.compare(a.at, b.at));
        List<Line> grouped = new ArrayList<>();
        for (Line line : lines) {
            if (!grouped.isEmpty()) {
                Line previous = grouped.get(grouped.size() - 1);
                // A second line on the same (or within 80ms) timestamp is the translation.
                if (Math.abs(line.at - previous.at) <= 80 && previous.translation.isEmpty() && !previous.text.equals(line.text)) {
                    grouped.set(grouped.size() - 1, new Line(previous.at, previous.text, line.text));
                    continue;
                }
            }
            grouped.add(line);
        }
        lines.clear();
        lines.addAll(grouped);
        body.removeAllViews();
        if (lines.isEmpty()) {
            String plain = data.isNull("lyrics") ? "" : data.optString("lyrics");
            body.addView(text(plain.isEmpty() ? "此歌曲暂无歌词" : plain));
        } else {
            for (Line line : lines) body.addView(row(line));
        }
    }

    /** Original line, with the translation underneath when this timestamp has one and translation display is on. */
    private View row(Line line) {
        if (line.translation.isEmpty() || !showTranslation(body.getContext())) {
            TextView view = text(line.text);
            view.setOnClickListener(ignored -> {
                seekSync(trackId, line.at);
                seek.at(line.at);
            });
            return view;
        }
        LinearLayout block = new LinearLayout(body.getContext());
        block.setOrientation(LinearLayout.VERTICAL);
        if (dialog == null) {
            block.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
            block.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        }
        TextView main = text(line.text);
        main.setPadding(0, dp(8), 0, 0);
        TextView translation = text(line.translation);
        translation.setTextSize(translationSize(false));
        translation.setTextColor(translationColor(false));
        translation.setPadding(0, dp(2), 0, dp(8));
        block.addView(main);
        block.addView(translation);
        block.setOnClickListener(ignored -> {
            seekSync(trackId, line.at);
            seek.at(line.at);
        });
        return block;
    }

    void dismiss() {
        if (dialog != null) dialog.dismiss();
    }

    void unavailable(String reason) {
        unavailable(reason, null);
    }

    void unavailable(String reason, Runnable action) {
        if (action == null) unavailable(reason, new String[0], new Runnable[0]);
        else unavailable(reason, new String[] {"在线搜索 / 下载歌词"}, new Runnable[] {action});
    }

    /** A message with one capsule button per label, stacked and centred. */
    void unavailable(String reason, String[] labels, Runnable[] actions) {
        shown = null;
        body.removeAllViews();
        body.addView(text(reason));
        lineOffset = 0;
        lines.clear();
        active = -1;
        for (int i = 0; i < labels.length; i++) body.addView(actionButton(labels[i], actions[i]));
    }

    void guideAction(Runnable regenerate) {
        body.addView(actionButton("重新生成", regenerate), 0);
        lineOffset = 1;
    }

    private View actionButton(String label, Runnable action) {
        android.widget.Button btn = new android.widget.Button(body.getContext(), null, android.R.attr.borderlessButtonStyle);
        btn.setText(label);
        btn.setTextColor(ListeningRoomColors.GOLD);
        btn.setTextSize(12);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(ListeningRoomColors.ACCENT_TINT);
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), ListeningRoomColors.GOLD);
        btn.setBackground(bg);
        btn.setPadding(dp(16), dp(4), dp(16), dp(4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(34));
        lp.topMargin = dp(14);
        lp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
        btn.setLayoutParams(lp);
        btn.setOnClickListener(v -> action.run());
        return btn;
    }

    /** Explicit user seek: bypass backward hysteresis so tapping/scrubbing lands immediately. */
    void seekSync(long currentTrack, long position) {
        syncInternal(currentTrack, position, true);
    }

    void sync(long currentTrack, long position) {
        syncInternal(currentTrack, position, false);
    }

    private void syncInternal(long currentTrack, long position, boolean explicitSeek) {
        if (currentTrack != trackId) {
            if (dialog != null) dialog.dismiss();
            else if (changed != null) changed.run();
            return;
        }
        int next = -1;
        while (next + 1 < lines.size() && lines.get(next + 1).at <= position) next++;
        // Hysteresis: prevent jittering back to previous line due to polling/AudioTrack/Bluetooth clock jitter.
        // Only step backward on normal playback if position rewound significantly (> 1500ms before active line).
        if (!explicitSeek && active >= 0 && next < active && active < lines.size()) {
            long activeLineAt = lines.get(active).at;
            if (position >= activeLineAt - 1500L) {
                return;
            }
        }
        if (next == active) return;
        boolean opening = active < 0 || explicitSeek;
        if (active >= 0 && active + lineOffset < body.getChildCount()) style(body.getChildAt(active + lineOffset), false);
        active = next;
        if (active >= 0 && active + lineOffset < body.getChildCount()) {
            View current = body.getChildAt(active + lineOffset);
            style(current, true);
            center(current, opening);
        }
    }

    private void style(View child, boolean active) {
        if (child instanceof TextView) styleLine((TextView) child, active, true);
        else if (child instanceof LinearLayout && ((LinearLayout) child).getChildCount() >= 2) {
            styleLine((TextView) ((LinearLayout) child).getChildAt(0), active, true);
            styleLine((TextView) ((LinearLayout) child).getChildAt(1), active, false);
        }
    }

    private void styleLine(TextView view, boolean active, boolean primary) {
        if (primary) {
            view.setTextColor(active ? ListeningRoomColors.LYRIC_ACTIVE : ListeningRoomColors.LYRIC_INACTIVE);
            view.setTextSize(active ? focusSize() : idleSize());
            view.setTypeface(null, active ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        } else {
            view.setTextColor(translationColor(active));
            view.setTextSize(translationSize(active));
            view.setTypeface(null, android.graphics.Typeface.NORMAL);
        }
    }

    private int translationSize(boolean active) {
        return active ? (dialog == null ? 16 : 13) : (dialog == null ? 13 : 12);
    }

    private int translationColor(boolean active) {
        return active ? ListeningRoomColors.LYRIC_TRANS_ACTIVE : ListeningRoomColors.LYRIC_TRANS_INACTIVE;
    }

    /** Put the current line in the middle AFTER font-size re-layout completes so the scroll never jumps. */
    private void center(View current, boolean jump) {
        final int targetIdx = active + lineOffset;
        Runnable place = () -> {
            if (!scroll.isAttachedToWindow() || body.indexOfChild(current) != targetIdx) return;
            if (current.getHeight() <= 0 || scroll.getHeight() <= 0) return;
            int y = Math.max(0, current.getTop() - scroll.getHeight() / 2 + current.getHeight() / 2);
            if (jump) scroll.scrollTo(0, y);
            else scroll.smoothScrollTo(0, y);
        };
        if (current.getHeight() > 0 && scroll.getHeight() > 0) {
            // Defer one frame so the new active line's enlarged font height is laid out before measuring getTop().
            scroll.post(place);
            return;
        }
        scroll.getViewTreeObserver().addOnGlobalLayoutListener(new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
            @Override public void onGlobalLayout() {
                android.view.ViewTreeObserver observer = scroll.getViewTreeObserver();
                if (!scroll.isAttachedToWindow()) {
                    if (observer.isAlive()) observer.removeOnGlobalLayoutListener(this);
                    return;
                }
                if (current.getHeight() == 0 || scroll.getHeight() == 0) return;
                if (observer.isAlive()) observer.removeOnGlobalLayoutListener(this);
                place.run();
            }
        });
    }

    private TextView text(String value) {
        TextView view = new TextView(body.getContext());
        view.setText(value);
        if (dialog == null) {
            view.setGravity(android.view.Gravity.CENTER);
        }
        view.setTextSize(idleSize());
        view.setTextColor(ListeningRoomColors.LYRIC_INACTIVE);
        view.setPadding(0, dp(8), 0, dp(8));
        if (dialog == null) view.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        return view;
    }

    /** Inline lyrics use a larger current line across the player stage. */
    private int idleSize() {
        return dialog == null ? 16 : 14;
    }

    private int focusSize() {
        return dialog == null ? 24 : 17;
    }

    private int dp(int size) {
        return Math.round(size * body.getResources().getDisplayMetrics().density);
    }
}
