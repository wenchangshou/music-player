package com.tidalgui.player;

import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.activity.ComponentActivity;
import androidx.media3.common.util.UnstableApi;
import java.io.IOException;
import java.util.Locale;
import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.BG;
import static com.tidalgui.player.ListeningRoomColors.GOLD;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.RAISED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/** View-building helpers shared by every screen of {@link MainActivity}. */
@UnstableApi
abstract class UiKit extends ComponentActivity {
    ArtworkLoader artwork;
    LinearLayout content;

    static String formatBytes(long bytes) {
        if (bytes <= 0) return "";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    static String formatTime(long millis) {
        long seconds = Math.max(0, millis / 1000);
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }

    static String readable(Exception problem) {
        if (problem instanceof java.net.UnknownHostException || problem instanceof java.net.ConnectException
                || problem instanceof java.net.NoRouteToHostException) {
            return "无法连接服务器，请检查网络后重试";
        }
        if (problem instanceof java.net.SocketTimeoutException) return "连接超时，请稍后重试";
        if (problem instanceof javax.net.ssl.SSLException) return "安全连接失败，请检查网络或系统时间";
        return problem instanceof IOException && problem.getMessage() != null ? problem.getMessage()
                : "数据格式无效或网络不可用";
    }

    static final java.util.regex.Pattern AUDIO_EXTENSION = java.util.regex.Pattern.compile(
            "(?i)\\.(flac|wav|mp3|m4a|aac|ogg|oga|opus|ape|wv|aiff?|alac|dsf|dff|wma)$");

    /** Title for display; untagged local files show their name without the extension. */
    static String displayTitle(TidalClient.Track track) {
        if (!track.isLocal()) return track.title;
        String stripped = AUDIO_EXTENSION.matcher(track.title).replaceFirst("");
        return stripped.isEmpty() ? track.title : stripped;
    }

    /** Borderless icon-only button. */
    android.widget.ImageButton glyph(String icon, int color, int size, String description, Runnable choose) {
        android.widget.ImageButton button = new android.widget.ImageButton(this, null, android.R.attr.borderlessButtonStyle);
        button.setImageDrawable(new PlayerIcon(icon, color, dp(size)));
        button.setScaleType(ImageView.ScaleType.CENTER);
        button.setContentDescription(description);
        button.setPadding(0, 0, 0, 0);
        button.setMinimumWidth(0);
        button.setMinimumHeight(0);
        button.setOnClickListener(v -> choose.run());
        return button;
    }

    /** Tonal button: the standard style for secondary actions. */
    Button secondary(String label, Runnable choose) {
        Button button = action(label, label, choose);
        button.setBackground(shapeWithStroke(RAISED, 0x1affffff, 1, 12));
        button.setPadding(dp(12), 0, dp(12), 0);
        button.setTextSize(12);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        return button;
    }

    Button withIcon(Button button, String icon, int color) {
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(new PlayerIcon(icon, color, dp(14)), null, null, null);
        button.setCompoundDrawablePadding(dp(4));
        return button;
    }

    /** A row of buttons with consistent height and spacing. */
    android.widget.HorizontalScrollView toolbar(Button... buttons) {
        android.widget.HorizontalScrollView scroll = new android.widget.HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout bar = row();
        for (Button button : buttons) {
            button.setMinHeight(0);
            button.setMinimumHeight(0);
            LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(-2, dp(40));
            cell.setMarginEnd(dp(6));
            bar.addView(button, cell);
        }
        scroll.addView(bar);
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.topMargin = dp(2);
        layout.bottomMargin = dp(8);
        scroll.setLayoutParams(layout);
        return scroll;
    }

    /** Sleek compact pill button for player bottom bar. */
    /** Puts a larger copy of an artwork into the viewer. */
    interface ArtLoad {
        void into(ImageView image);
    }

    /**
     * Full-screen cover: starts with what {@code shown} already displays, then loads a larger copy.
     * Pinch or double-tap to zoom, drag while zoomed, tap to close.
     */
    void zoomCover(ImageView shown, ArtLoad large) {
        android.app.Dialog dialog = new android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        android.widget.FrameLayout frame = new android.widget.FrameLayout(this);
        frame.setBackgroundColor(0xff000000);
        ImageView image = new ImageView(this);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setContentDescription("封面大图，点按关闭");
        if (shown != null && shown.getDrawable() != null) {
            android.graphics.drawable.Drawable.ConstantState state = shown.getDrawable().getConstantState();
            image.setImageDrawable(state != null ? state.newDrawable(getResources()) : shown.getDrawable());
        }
        frame.addView(image, new android.widget.FrameLayout.LayoutParams(-1, -1));
        if (large != null) large.into(image);
        float[] zoom = {1f};
        android.view.ScaleGestureDetector pinch = new android.view.ScaleGestureDetector(this,
                new android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override public boolean onScale(android.view.ScaleGestureDetector detector) {
                        zoom[0] = Math.max(1f, Math.min(5f, zoom[0] * detector.getScaleFactor()));
                        image.setScaleX(zoom[0]);
                        image.setScaleY(zoom[0]);
                        if (zoom[0] == 1f) {
                            image.setTranslationX(0);
                            image.setTranslationY(0);
                        }
                        return true;
                    }
                });
        android.view.GestureDetector taps = new android.view.GestureDetector(this,
                new android.view.GestureDetector.SimpleOnGestureListener() {
                    @Override public boolean onSingleTapConfirmed(android.view.MotionEvent event) {
                        dialog.dismiss();
                        return true;
                    }

                    @Override public boolean onDoubleTap(android.view.MotionEvent event) {
                        zoom[0] = zoom[0] > 1f ? 1f : 2.5f;
                        image.animate().scaleX(zoom[0]).scaleY(zoom[0]).translationX(0).translationY(0)
                                .setDuration(180).start();
                        return true;
                    }

                    @Override public boolean onScroll(android.view.MotionEvent start, android.view.MotionEvent now,
                            float distanceX, float distanceY) {
                        if (zoom[0] <= 1f || pinch.isInProgress()) return false;
                        float limitX = image.getWidth() * (zoom[0] - 1) / 2;
                        float limitY = image.getHeight() * (zoom[0] - 1) / 2;
                        image.setTranslationX(Math.max(-limitX, Math.min(limitX, image.getTranslationX() - distanceX)));
                        image.setTranslationY(Math.max(-limitY, Math.min(limitY, image.getTranslationY() - distanceY)));
                        return true;
                    }
                });
        frame.setOnTouchListener((view, event) -> {
            pinch.onTouchEvent(event);
            taps.onTouchEvent(event);
            return true;
        });
        dialog.setContentView(frame);
        dialog.show();
    }

    Button pillBtn(String label, String icon, Runnable choose) {
        Button button = action(label, label, choose);
        button.setTextColor(0xccffffff);
        button.setTextSize(11);
        button.setBackground(shape(0x18ffffff, 8));
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(new PlayerIcon(icon, 0x99ffffff, dp(14)), null, null, null);
        button.setCompoundDrawablePadding(dp(4));
        button.setPadding(dp(8), 0, dp(8), 0);
        button.setMinHeight(dp(44));
        button.setMinimumHeight(dp(44));
        return button;
    }

    AudioBadge audioSpecBadge(TidalClient.Track track) {
        if (track == null) return null;
        if (track.isLocal() || track.isWebdav() || track.isSmb()) {
            String filename = track.payload.optString("file_name", "").toLowerCase(Locale.ROOT);
            if (filename.endsWith(".dsf") || filename.endsWith(".dff")) {
                int rate = track.payload.optInt("sample_rate", 0);
                String label = rate >= 11289600 ? "DSD256" : rate >= 5644800 ? "DSD128" : rate >= 2822400 ? "DSD64" : "DSD";
                return new AudioBadge(label, GOLD, 0x22d4a359, GOLD);
            }
            if (filename.endsWith(".flac") || filename.endsWith(".ape") || filename.endsWith(".wav")
                    || track.payload.optBoolean("lossless", false)) {
                int rate = track.payload.optInt("sample_rate", 0);
                int depth = track.payload.optInt("bit_depth", 0);
                if (rate >= 96000 || depth >= 24) {
                    String rStr = rate > 0 ? (rate / 1000) + "k" : "24b";
                    return new AudioBadge("Hi-Res " + rStr, GOLD, 0x22d4a359, GOLD);
                }
                return new AudioBadge("FLAC", INK, 0x18ffffff, 0x33ffffff);
            }
            if (filename.endsWith(".mp3")) return new AudioBadge("MP3", MUTED, 0x10ffffff, 0x20ffffff);
            if (filename.endsWith(".m4a") || filename.endsWith(".aac")) return new AudioBadge("AAC", MUTED, 0x10ffffff, 0x20ffffff);
            return new AudioBadge("无损", INK, 0x18ffffff, 0x33ffffff);
        }
        if (track.isNetease()) {
            String level = track.payload.optString("level", "");
            if ("hires".equalsIgnoreCase(level) || "jymaster".equalsIgnoreCase(level)) {
                return new AudioBadge("超清母带", GOLD, 0x22d4a359, GOLD);
            }
            if ("sky".equalsIgnoreCase(level) || "jyeffect".equalsIgnoreCase(level)) {
                return new AudioBadge("沉浸声", GOLD, 0x22d4a359, GOLD);
            }
            if ("lossless".equalsIgnoreCase(level) || track.payload.optBoolean("lossless", true)) {
                return new AudioBadge("无损", INK, 0x18ffffff, 0x33ffffff);
            }
            return new AudioBadge("极高", MUTED, 0x10ffffff, 0x20ffffff);
        }
        if (track.isQobuz()) {
            int depth = track.payload.optInt("bitDepth");
            int rate = track.payload.optInt("sampleRate");
            if (depth > 16) return new AudioBadge(String.format(Locale.ROOT, "Hi-Res %d/%s", depth,
                    rate % 1000 == 0 ? String.valueOf(rate / 1000) : String.format(Locale.ROOT, "%.1f", rate / 1000.0)), GOLD, 0x22d4a359, GOLD);
            return new AudioBadge("CD 无损", INK, 0x18ffffff, 0x33ffffff);
        }
        // TIDAL
        String q = track.payload.optString("audioQuality", "");
        if ("HI_RES_LOSSLESS".equalsIgnoreCase(q) || "HI_RES".equalsIgnoreCase(q)) {
            return new AudioBadge("Hi-Res MAX", GOLD, 0x22d4a359, GOLD);
        }
        if ("MQA".equalsIgnoreCase(q)) {
            return new AudioBadge("MQA", GOLD, 0x22d4a359, GOLD);
        }
        if ("LOSSLESS".equalsIgnoreCase(q)) {
            return new AudioBadge("LOSSLESS", INK, 0x18ffffff, 0x33ffffff);
        }
        return new AudioBadge("HIGH", MUTED, 0x10ffffff, 0x20ffffff);
    }

    static String trackTag(TidalClient.Track track) {
        if (track == null) return "";
        if (track.isLocal()) {
            String filename = track.payload.optString("file_name", "").toLowerCase(Locale.ROOT);
            if (filename.endsWith(".flac")) return "FLAC";
            if (filename.endsWith(".dsf") || filename.endsWith(".dff")) return "DSD";
            if (filename.endsWith(".wav")) return "WAV";
            if (filename.endsWith(".ape")) return "APE";
            if (filename.endsWith(".mp3")) return "MP3";
            if (filename.endsWith(".m4a")) return "AAC";
            return track.payload.optBoolean("lossless", false) ? "FLAC" : "本地";
        }
        if (track.isNetease()) return "网易云";
        if (track.isQobuz()) return "Qobuz";
        if (track.isWebdav()) return "WebDAV";
        if (track.isSmb()) return "SMB";
        return "TIDAL";
    }

    /** Icon above a short label, for secondary player actions. */
    Button labeledIcon(String icon, String label, Runnable choose) {
        Button button = action(label, label, choose);
        button.setTextColor(MUTED);
        button.setTextSize(11);
        button.setCompoundDrawablesWithIntrinsicBounds(null, new PlayerIcon(icon, MUTED, dp(18)), null, null);
        button.setCompoundDrawablePadding(dp(3));
        button.setPadding(0, dp(6), 0, dp(4));
        return button;
    }

    /** Full-width list row with a chevron, for settings-style navigation and commands. */
    Button menuRow(String label, String description, Runnable choose) {
        Button button = action(label, description, choose);
        boolean destructive = label.startsWith("退出") || label.startsWith("关闭") || ActionSheet.isDestructive(label);
        button.setTextColor(destructive ? ActionSheet.DANGER : INK);
        button.setTextSize(15);
        button.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        button.setBackground(shapeWithStroke(SURFACE, 0x0fffffff, 1, 12));
        button.setPadding(dp(16), 0, dp(12), 0);
        button.setSingleLine();
        button.setEllipsize(TextUtils.TruncateAt.END);
        if (!destructive) {
            button.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null,
                    new PlayerIcon("forward", 0x80ffffff, dp(14)), null);
        }
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, dp(52));
        layout.bottomMargin = dp(6);
        button.setLayoutParams(layout);
        return button;
    }

    /** Square-ish shortcut tile with an icon over its label. */
    Button tile(String icon, String label, Runnable choose) {
        Button button = action(label, label, choose);
        button.setTextColor(INK);
        button.setTextSize(12);
        button.setBackground(shape(SURFACE, 12));
        button.setCompoundDrawablesWithIntrinsicBounds(null, new PlayerIcon(icon, ACCENT, dp(18)), null, null);
        button.setCompoundDrawablePadding(dp(4));
        button.setPadding(0, dp(8), 0, dp(6));
        return button;
    }

    void empty(String heading, String detail) {
        section(heading);
        if (!detail.isEmpty()) content.addView(text(detail, 13, MUTED, false));
    }

    void section(String value) {
        TextView heading = text(value, 16, INK, true);
        heading.setPadding(0, dp(10), 0, dp(6));
        content.addView(heading);
    }

    LinearLayout entry(String title, String detail, String art, Runnable choose) {
        LinearLayout entry = row();
        entry.setGravity(Gravity.CENTER_VERTICAL);
        entry.setPadding(dp(6), dp(4), dp(4), dp(4));
        entry.setBackground(shape(SURFACE, 10));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = dp(4);
        entry.setLayoutParams(params);
        ImageView image = art(38);
        artwork.load(image, art, 160, title);
        entry.addView(image);
        LinearLayout info = column();
        info.setPadding(dp(10), 0, dp(4), 0);
        info.addView(single(title, 14, INK, true));
        info.addView(single(detail, 11, MUTED, false));
        entry.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        // The whole row is the target, so the gaps respond and the press shows on the row.
        entry.setOnClickListener(v -> choose.run());
        return entry;
    }

    ImageView art(int size) {
        ImageView image = new ImageView(this);
        image.setBackground(shape(RAISED, 8));
        image.setClipToOutline(true);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        if (size > 0) image.setLayoutParams(new LinearLayout.LayoutParams(dp(size), dp(size)));
        return image;
    }

    TextView single(String value, int size, int color, boolean strong) {
        TextView label = text(value, size, color, strong);
        label.setSingleLine();
        label.setEllipsize(TextUtils.TruncateAt.END);
        return label;
    }

    TextView text(String value, int size, int color, boolean strong) {
        TextView label = new TextView(this);
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(color);
        if (strong) label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return label;
    }

    Button action(String value, String description, Runnable choose) {
        Button button = new Button(this, null, android.R.attr.borderlessButtonStyle);
        button.setText(value);
        button.setTextColor(ACCENT);
        button.setTextSize(13);
        button.setAllCaps(false);
        button.setContentDescription(description);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setPadding(dp(6), 0, dp(6), 0);
        button.setOnClickListener(v -> choose.run());
        return button;
    }

    Button iconButton(String icon, String description, Runnable choose) {
        Button button = action("", description, choose);
        PlayerIcon image = new PlayerIcon(icon, ACCENT, dp(18));
        button.setCompoundDrawablesWithIntrinsicBounds(null, image, null, null);
        button.setPadding(dp(10), dp(10), dp(10), dp(10));
        button.setMinHeight(dp(44));
        button.setMinimumHeight(dp(44));
        button.setMinWidth(dp(44));
        button.setMinimumWidth(dp(44));
        return button;
    }

    Button primary(String label, Runnable choose) {
        Button button = action(label, label, choose);
        button.setTextColor(BG);
        button.setPadding(dp(16), 0, dp(16), 0);
        button.setBackground(shape(GOLD, 14));
        return button;
    }

    Button pill(String label, boolean active, Runnable choose) {
        Button button = action(label, label, choose);
        button.setTextColor(active ? GOLD : MUTED);
        button.setTextSize(11);
        if (active) button.setBackground(shapeWithStroke(0x22d4a359, GOLD, 1, 14));
        else button.setBackground(shape(SURFACE, 14));
        button.setPadding(dp(11), 0, dp(11), 0);
        return button;
    }

    LinearLayout panel(String heading, String description) {
        return panel(content, heading, description);
    }

    LinearLayout panel(LinearLayout parent, String heading, String description) {
        LinearLayout box = column();
        box.setPadding(dp(16), dp(16), dp(16), dp(10));
        box.setBackground(shape(SURFACE, 16));
        box.addView(text(heading, 20, INK, true));
        TextView detail = text(description, 14, MUTED, false);
        detail.setPadding(0, dp(5), 0, dp(12));
        box.addView(detail);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = dp(12);
        parent.addView(box, params);
        return box;
    }

    GradientDrawable shape(int color, int corner) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(corner));
        return background;
    }

    GradientDrawable shapeWithStroke(int color, int strokeColor, int strokeWidthDp, int corner) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(corner));
        if (strokeWidthDp > 0) background.setStroke(dp(strokeWidthDp), strokeColor);
        return background;
    }

    LinearLayout column() {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    LinearLayout row() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    void toast(String message) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show();
    }

    interface Change { void to(String text); }

    /**
     * The one search box used everywhere: a magnifier, the text, and a clear button that shows
     * while there is text. {@code submit} runs on the keyboard's search key.
     */
    LinearLayout searchField(String hint, String value, Change change, Runnable submit, Runnable cleared) {
        LinearLayout box = row();
        box.setBackground(shapeWithStroke(SURFACE, 0x1affffff, 1, 14));
        box.setPadding(dp(12), 0, dp(4), 0);
        ImageView magnifier = new ImageView(this);
        magnifier.setImageDrawable(new PlayerIcon("search", MUTED, dp(16)));
        box.addView(magnifier, new LinearLayout.LayoutParams(dp(18), dp(18)));
        android.widget.EditText field = new android.widget.EditText(this);
        field.setSingleLine(true);
        field.setTextColor(INK);
        field.setTextSize(15);
        field.setHintTextColor(MUTED);
        field.setHint(hint);
        field.setBackground(null);
        field.setPadding(dp(8), 0, dp(4), 0);
        field.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        field.setText(value);
        box.addView(field, new LinearLayout.LayoutParams(0, -1, 1));
        android.widget.ImageButton clear = glyph("close", MUTED, 14, "清除搜索", () -> {
            field.setText("");
            field.requestFocus();
            android.view.inputmethod.InputMethodManager keyboard = getSystemService(android.view.inputmethod.InputMethodManager.class);
            if (keyboard != null) keyboard.showSoftInput(field, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
            if (cleared != null) cleared.run();
        });
        clear.setVisibility(value.isEmpty() ? android.view.View.GONE : android.view.View.VISIBLE);
        box.addView(clear, new LinearLayout.LayoutParams(dp(40), dp(40)));
        field.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                clear.setVisibility(s.length() == 0 ? android.view.View.GONE : android.view.View.VISIBLE);
                change.to(s.toString());
            }
            @Override public void afterTextChanged(android.text.Editable editable) {}
        });
        field.setOnEditorActionListener((v, action, event) -> {
            boolean enter = event != null && event.getKeyCode() == android.view.KeyEvent.KEYCODE_ENTER
                    && event.getAction() == android.view.KeyEvent.ACTION_DOWN;
            if (action != android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH && !enter) return false;
            android.view.inputmethod.InputMethodManager keyboard = getSystemService(android.view.inputmethod.InputMethodManager.class);
            if (keyboard != null) keyboard.hideSoftInputFromWindow(field.getWindowToken(), 0);
            submit.run();
            return true;
        });
        box.setTag(field);
        return box;
    }

    interface Choice { void at(int index); }

    /** A scrolling row of pills, one selected: the single style for every filter and scope. */
    android.widget.HorizontalScrollView pills(String[] labels, int selected, Choice choose) {
        android.widget.HorizontalScrollView scroll = new android.widget.HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setOverScrollMode(android.view.View.OVER_SCROLL_NEVER);
        LinearLayout bar = row();
        for (int i = 0; i < labels.length; i++) {
            int index = i;
            Button chip = pill(labels[i], i == selected, () -> {
                if (index != selected) choose.at(index);
            });
            chip.setTextSize(12);
            chip.setMinHeight(0);
            chip.setMinimumHeight(0);
            chip.setPadding(dp(14), 0, dp(14), 0);
            LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(-2, dp(32));
            cell.setMarginEnd(dp(6));
            bar.addView(chip, cell);
        }
        scroll.addView(bar);
        return scroll;
    }

    /** Press colour laid over any tappable surface. */
    static final int PRESS_TINT = 0x2effffff;

    /**
     * Gives every tappable view under {@code view} a visible press: a ripple drawn as a foreground
     * clipped to the view's own rounded shape, and a slight shrink for buttons. Custom backgrounds
     * set with {@link #shape} replace the theme's ripple, which left most of the app with no
     * feedback at all. Views that already have a ripple, or draw their own state, are left alone.
     */
    void addTouchFeedback(android.view.View view) {
        if (view.getVisibility() == android.view.View.GONE) return;
        if (view.isClickable() && needsFeedback(view)) {
            android.graphics.drawable.Drawable background = view.getBackground();
            android.graphics.drawable.Drawable mask = null;
            if (background instanceof GradientDrawable && background.getConstantState() != null) {
                // Copy keeps the corner radius; the mask only needs to be opaque.
                mask = background.getConstantState().newDrawable().mutate();
                ((GradientDrawable) mask).setColor(0xffffffff);
            } else if (!(view instanceof android.widget.ImageButton) || background != null) {
                mask = shape(0xffffffff, 10);
            }
            view.setForeground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(PRESS_TINT), null, mask));
            if (view instanceof Button || view instanceof android.widget.ImageButton) {
                view.setStateListAnimator(pressShrink());
            }
        }
        if (view instanceof android.view.ViewGroup && !(view instanceof android.widget.AdapterView)) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) addTouchFeedback(group.getChildAt(i));
        }
    }

    private static boolean needsFeedback(android.view.View view) {
        if (view.getForeground() != null) return false;
        if (view.getBackground() instanceof android.graphics.drawable.RippleDrawable) return false;
        return !(view instanceof android.widget.EditText || view instanceof android.widget.CompoundButton
                || view instanceof android.widget.AbsSeekBar || view instanceof android.widget.AdapterView
                || view instanceof android.widget.ScrollView || view instanceof android.widget.HorizontalScrollView);
    }

    private android.animation.StateListAnimator pressShrink() {
        android.animation.StateListAnimator animator = new android.animation.StateListAnimator();
        animator.addState(new int[] {android.R.attr.state_pressed}, scaleTo(0.96f, 70));
        animator.addState(new int[0], scaleTo(1f, 120));
        return animator;
    }

    private static android.animation.Animator scaleTo(float scale, long millis) {
        android.animation.AnimatorSet set = new android.animation.AnimatorSet();
        set.playTogether(android.animation.ObjectAnimator.ofFloat(null, "scaleX", scale),
                android.animation.ObjectAnimator.ofFloat(null, "scaleY", scale));
        set.setDuration(millis);
        return set;
    }

    int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
