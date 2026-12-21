package com.tidalgui.player;

import android.content.res.ColorStateList;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.activity.ComponentActivity;
import androidx.core.view.ViewCompat;
import androidx.media3.common.util.UnstableApi;
import java.io.IOException;
import java.util.Locale;
import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.BG;
import static com.tidalgui.player.ListeningRoomColors.BORDER;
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

    private ColorStateList actionText() {
        return new ColorStateList(
                new int[][] {new int[] {-android.R.attr.state_enabled}, new int[0]},
                new int[] {MUTED, ACCENT});
    }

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
        button.setMinimumWidth(dp(48));
        button.setMinimumHeight(dp(48));
        button.setOnClickListener(v -> choose.run());
        return button;
    }

    /** Tonal button: the standard style for secondary actions. */
    Button secondary(String label, Runnable choose) {
        Button button = action(label, label, choose);
        if (ListeningRoomColors.isLight()) {
            button.setTextColor(INK);
            button.setElevation(dp(1));
        }
        button.setBackground(shapeWithStroke(ListeningRoomColors.CONTROL_SURFACE, BORDER, 1, 12));
        button.setPadding(dp(14), dp(4), dp(14), dp(4));
        return button;
    }

    Button withIcon(Button button, String icon, int color) {
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(new PlayerIcon(icon, color, dp(14)), null, null, null);
        button.setCompoundDrawablePadding(dp(4));
        return button;
    }

    /** A row of buttons with consistent height and spacing. */
    HorizontalScrollView toolbar(Button... buttons) {
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout bar = row();
        for (Button button : buttons) {
            LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(-2, -2);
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

    /** Puts a larger copy of an artwork into the viewer. */
    interface ArtLoad {
        void into(ImageView image);
    }

    /**
     * Full-screen cover viewer: starts with what {@code shown} already displays, upgrades to a
     * larger copy without flicker, supports pinch/double-tap zoom, pan, tap to close, and saving
     * the high-resolution cover image to the device gallery.
     */
    void zoomCover(ImageView shown, ArtLoad large) {
        zoomCover(shown, large, "", null, null);
    }

    void zoomCover(ImageView shown, ArtLoad large, String title, TidalClient.Track track, String coverUrl) {
        android.app.Dialog dialog = new android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackgroundColor(0xf2000000);

        android.widget.FrameLayout imageLayer = new android.widget.FrameLayout(this);
        ImageView image = new ImageView(this);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setContentDescription("封面大图，点按关闭，双指缩放");
        if (shown != null && shown.getDrawable() != null) {
            android.graphics.drawable.Drawable.ConstantState state = shown.getDrawable().getConstantState();
            image.setImageDrawable(state != null ? state.newDrawable(getResources()) : shown.getDrawable());
        }
        imageLayer.addView(image, new android.widget.FrameLayout.LayoutParams(-1, -1));
        root.addView(imageLayer, new android.widget.FrameLayout.LayoutParams(-1, -1));

        // Top translucent bar: title + live resolution badge + close button
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable topShade = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[] {0xcc000000, 0x00000000});
        topBar.setBackground(topShade);
        topBar.setPadding(dp(16), dp(14), dp(12), dp(18));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        String cleanTitle = title == null ? "" : title.trim();
        if (cleanTitle.isEmpty() && track != null) {
            cleanTitle = !track.album.isEmpty() ? track.album : track.title;
        }
        TextView titleView = new TextView(this);
        titleView.setText(cleanTitle.isEmpty() ? "专辑封面" : cleanTitle);
        titleView.setTextColor(0xffffffff);
        titleView.setTextSize(15);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setMaxLines(1);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(titleView);

        TextView dimView = new TextView(this);
        dimView.setTextColor(0xb3ffffff);
        dimView.setTextSize(12);
        dimView.setPadding(0, dp(2), 0, 0);
        titleCol.addView(dimView);
        topBar.addView(titleCol, new LinearLayout.LayoutParams(0, -2, 1));

        android.widget.ImageButton closeBtn = new android.widget.ImageButton(this);
        closeBtn.setImageDrawable(new PlayerIcon("close", 0xffffffff, dp(20)));
        closeBtn.setBackground(pillSurface(0x66000000, 0x33ffffff, 20));
        closeBtn.setContentDescription("关闭封面大图");
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        topBar.addView(closeBtn, new LinearLayout.LayoutParams(dp(40), dp(40)));
        root.addView(topBar, new android.widget.FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        // Bottom floating pill: Download original cover + hint
        LinearLayout bottomWrap = new LinearLayout(this);
        bottomWrap.setOrientation(LinearLayout.VERTICAL);
        bottomWrap.setGravity(Gravity.CENTER_HORIZONTAL);
        GradientDrawable bottomShade = new GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP, new int[] {0xcc000000, 0x00000000});
        bottomWrap.setBackground(bottomShade);
        bottomWrap.setPadding(dp(16), dp(22), dp(16), dp(22));

        Button saveBtn = new Button(this);
        saveBtn.setAllCaps(false);
        saveBtn.setText("下载原图封面");
        saveBtn.setTextColor(0xffffffff);
        saveBtn.setTextSize(13.5f);
        saveBtn.setTypeface(Typeface.DEFAULT_BOLD);
        saveBtn.setBackground(pillSurface(0xcc1f1f24, 0x44ffffff, 24));
        saveBtn.setCompoundDrawablesRelativeWithIntrinsicBounds(
                new PlayerIcon("download", 0xffffffff, dp(16)), null, null, null);
        saveBtn.setCompoundDrawablePadding(dp(7));
        saveBtn.setPadding(dp(20), 0, dp(22), 0);
        saveBtn.setMinHeight(dp(44));
        saveBtn.setMinimumHeight(dp(44));

        boolean[] saving = {false};
        final String saveLabel = cleanTitle;
        Runnable triggerSave = () -> {
            if (saving[0]) return;
            saving[0] = true;
            saveBtn.setEnabled(false);
            saveBtn.setText("正在保存…");
            android.graphics.Bitmap displayedSnap = extractBitmap(image.getDrawable());
            new Thread(() -> {
                byte[] raw = artwork == null ? null : artwork.fetchOriginalCoverBytes(track, coverUrl);
                String savedInfo = saveCoverToGallery(raw, displayedSnap, saveLabel);
                runOnUiThread(() -> {
                    saving[0] = false;
                    saveBtn.setEnabled(true);
                    if (savedInfo != null) {
                        saveBtn.setText("✓ 已保存到相册");
                        toast("封面已保存：" + savedInfo);
                    } else {
                        saveBtn.setText("下载原图封面");
                        toast("保存封面失败，暂无可保存的图像");
                    }
                });
            }, "cover-save").start();
        };
        saveBtn.setOnClickListener(v -> triggerSave.run());
        bottomWrap.addView(saveBtn, new LinearLayout.LayoutParams(-2, -2));

        TextView hintView = new TextView(this);
        hintView.setText("双指缩放 · 双击放大 · 长按保存 · 点按空白关闭");
        hintView.setTextColor(0x88ffffff);
        hintView.setTextSize(11);
        hintView.setPadding(0, dp(8), 0, 0);
        bottomWrap.addView(hintView);
        root.addView(bottomWrap, new android.widget.FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        // Respect status bar / cutout & navigation bar insets so bars never collide with system UI
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            androidx.core.graphics.Insets bars = insets.getInsets(
                    androidx.core.view.WindowInsetsCompat.Type.systemBars()
                            | androidx.core.view.WindowInsetsCompat.Type.displayCutout());
            topBar.setPadding(dp(16) + bars.left, dp(12) + bars.top, dp(12) + bars.right, dp(18));
            bottomWrap.setPadding(dp(16) + bars.left, dp(22), dp(16) + bars.right, dp(18) + bars.bottom);
            return insets;
        });

        Runnable refreshDim = () -> {
            android.graphics.Bitmap bmp = extractBitmap(image.getDrawable());
            if (bmp != null && bmp.getWidth() > 0 && bmp.getHeight() > 0) {
                dimView.setText(bmp.getWidth() + " × " + bmp.getHeight());
            } else {
                dimView.setText("高清预览");
            }
        };
        refreshDim.run();
        image.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or2, ob) -> refreshDim.run());
        if (large != null) {
            large.into(image);
        } else if (artwork != null && coverUrl != null && !coverUrl.trim().isEmpty()) {
            artwork.load(image, coverUrl, 1280, cleanTitle);
        }
        // Poll once briefly after async HD cover lands to update resolution badge
        image.postDelayed(refreshDim, 350);
        image.postDelayed(refreshDim, 1200);

        float[] zoom = {1f};
        boolean[] hudVisible = {true};
        Runnable toggleHud = () -> {
            hudVisible[0] = !hudVisible[0];
            float alpha = hudVisible[0] ? 1f : 0f;
            topBar.animate().alpha(alpha).setDuration(150).start();
            bottomWrap.animate().alpha(alpha).setDuration(150).start();
            topBar.setVisibility(hudVisible[0] ? View.VISIBLE : View.INVISIBLE);
            bottomWrap.setVisibility(hudVisible[0] ? View.VISIBLE : View.INVISIBLE);
        };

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
                        if (zoom[0] > 1.05f) {
                            toggleHud.run();
                        } else {
                            dialog.dismiss();
                        }
                        return true;
                    }

                    @Override public boolean onDoubleTap(android.view.MotionEvent event) {
                        zoom[0] = zoom[0] > 1f ? 1f : 2.5f;
                        image.animate().scaleX(zoom[0]).scaleY(zoom[0]).translationX(0).translationY(0)
                                .setDuration(180).start();
                        return true;
                    }

                    @Override public void onLongPress(android.view.MotionEvent event) {
                        triggerSave.run();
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
        imageLayer.setOnTouchListener((view, event) -> {
            pinch.onTouchEvent(event);
            taps.onTouchEvent(event);
            return true;
        });
        dialog.setContentView(root);
        dialog.show();
    }

    private GradientDrawable pillSurface(int fill, int stroke, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        d.setStroke(dp(1), stroke);
        return d;
    }

    private static android.graphics.Bitmap extractBitmap(android.graphics.drawable.Drawable drawable) {
        if (drawable instanceof android.graphics.drawable.BitmapDrawable) {
            android.graphics.Bitmap b = ((android.graphics.drawable.BitmapDrawable) drawable).getBitmap();
            if (b != null && !b.isRecycled()) return b;
        }
        return null;
    }

    static String sanitizeCoverFileName(String title) {
        String base = title == null ? "" : title.trim()
                .replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]+", "_")
                .replaceAll("\\s+", " ");
        if (base.length() > 48) base = base.substring(0, 48).trim();
        if (base.isEmpty()) base = "ListeningRoom_Cover";
        return base;
    }

    private String saveCoverToGallery(byte[] rawBytes, android.graphics.Bitmap fallbackBitmap, String title) {
        byte[] data = rawBytes;
        String mime = "image/jpeg";
        String ext = ".jpg";
        if (data != null && data.length >= 12) {
            if (data[0] == (byte) 0x89 && data[1] == 0x50 && data[2] == 0x4E && data[3] == 0x47) {
                mime = "image/png";
                ext = ".png";
            } else if (data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
                    && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P') {
                mime = "image/webp";
                ext = ".webp";
            }
        } else if (fallbackBitmap != null && !fallbackBitmap.isRecycled()) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            boolean alpha = fallbackBitmap.hasAlpha();
            if (!fallbackBitmap.compress(alpha ? android.graphics.Bitmap.CompressFormat.PNG
                    : android.graphics.Bitmap.CompressFormat.JPEG, 95, out)) {
                return null;
            }
            data = out.toByteArray();
            if (alpha) {
                mime = "image/png";
                ext = ".png";
            }
        }
        if (data == null || data.length < 128) return null;

        android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
        String dimSuffix = bounds.outWidth > 0 && bounds.outHeight > 0
                ? " (" + bounds.outWidth + "×" + bounds.outHeight + ")" : "";

        String stamp = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new java.util.Date());
        String fileName = sanitizeCoverFileName(title) + "_" + stamp + ext;

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            android.content.ContentValues values = new android.content.ContentValues();
            values.put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, fileName);
            values.put(android.provider.MediaStore.Images.Media.MIME_TYPE, mime);
            values.put(android.provider.MediaStore.Images.Media.RELATIVE_PATH,
                    android.os.Environment.DIRECTORY_PICTURES + "/ListeningRoom");
            values.put(android.provider.MediaStore.Images.Media.IS_PENDING, 1);
            android.net.Uri uri = getContentResolver().insert(
                    android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) return null;
            try (java.io.OutputStream os = getContentResolver().openOutputStream(uri)) {
                if (os == null) {
                    getContentResolver().delete(uri, null, null);
                    return null;
                }
                os.write(data);
                os.flush();
            } catch (Exception e) {
                getContentResolver().delete(uri, null, null);
                return null;
            }
            values.clear();
            values.put(android.provider.MediaStore.Images.Media.IS_PENDING, 0);
            getContentResolver().update(uri, values, null, null);
            return "相册/ListeningRoom" + dimSuffix;
        }

        java.io.File baseDir = android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_PICTURES);
        java.io.File dir = new java.io.File(baseDir, "ListeningRoom");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            java.io.File appPics = getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES);
            if (appPics == null) return null;
            dir = new java.io.File(appPics, "ListeningRoom");
            if (!dir.isDirectory() && !dir.mkdirs()) return null;
        }
        java.io.File target = new java.io.File(dir, fileName);
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(target)) {
            fos.write(data);
            fos.flush();
        } catch (Exception e) {
            return null;
        }
        android.media.MediaScannerConnection.scanFile(
                this, new String[] {target.getAbsolutePath()}, new String[] {mime}, null);
        return target.getName() + dimSuffix;
    }

    Button pillBtn(String label, String icon, Runnable choose) {
        Button button = action(label, label, choose);
        button.setTextColor(ListeningRoomColors.CHIP_TEXT);
        button.setTextSize(11);
        button.setBackground(shape(ListeningRoomColors.CHIP_BG, 8));
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(
                new PlayerIcon(icon, ListeningRoomColors.CHIP_ICON, dp(14)), null, null, null);
        button.setCompoundDrawablePadding(dp(4));
        button.setPadding(dp(8), 0, dp(8), 0);
        button.setMinHeight(dp(44));
        button.setMinimumHeight(dp(44));
        return button;
    }

    AudioBadge audioSpecBadge(TidalClient.Track track) {
        return audioBadge(AudioSpec.catalogue(track));
    }

    AudioBadge audioBadge(AudioSpec spec) {
        if (spec == null || spec.badge.isEmpty()) return null;
        return spec.highlighted
                ? new AudioBadge(spec.badge, GOLD, ListeningRoomColors.SELECTED_SURFACE,
                        ListeningRoomColors.isLight() ? ListeningRoomColors.ACCENT_BORDER : GOLD)
                : new AudioBadge(spec.badge, INK, RAISED, BORDER);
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
        button.setTextColor(destructive ? ListeningRoomColors.DANGER : INK);
        button.setTextSize(15);
        button.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        button.setBackground(shapeWithStroke(RAISED, BORDER, 1, 12));
        button.setPadding(dp(14), dp(10), dp(12), dp(10));
        button.setMaxLines(2);
        button.setEllipsize(TextUtils.TruncateAt.END);
        if (!destructive) {
            button.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null,
                    new PlayerIcon("forward", MUTED, dp(16)), null);
            button.setCompoundDrawablePadding(dp(8));
        }
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.bottomMargin = dp(6);
        button.setLayoutParams(layout);
        return button;
    }

    /** Square-ish shortcut tile with an icon over its label. */
    Button tile(String icon, String label, Runnable choose) {
        Button button = action(label, label, choose);
        button.setTextColor(INK);
        button.setTextSize(12);
        button.setBackground(ListeningRoomColors.isLight() ? shapeWithStroke(SURFACE, BORDER, 1, 12) : shape(SURFACE, 12));
        button.setCompoundDrawablesWithIntrinsicBounds(null, new PlayerIcon(icon, ACCENT, dp(18)), null, null);
        button.setCompoundDrawablePadding(dp(4));
        button.setPadding(0, dp(8), 0, dp(6));
        return button;
    }

    void empty(String heading, String detail) {
        panel(heading, detail);
    }

    TextView sectionHeading(String value) {
        TextView heading = text(value, 17, INK, true);
        ViewCompat.setAccessibilityHeading(heading, true);
        return heading;
    }

    void section(String value) {
        TextView heading = sectionHeading(value);
        heading.setPadding(0, dp(10), 0, dp(6));
        content.addView(heading);
    }

    LinearLayout entry(String title, String detail, String art, Runnable choose) {
        LinearLayout entry = row();
        entry.setGravity(Gravity.CENTER_VERTICAL);
        entry.setMinimumHeight(dp(56));
        entry.setPadding(dp(8), dp(7), dp(4), dp(7));
        entry.setBackground(ListeningRoomColors.isLight() ? shapeWithStroke(SURFACE, BORDER, 1, 10) : shape(SURFACE, 10));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = dp(4);
        entry.setLayoutParams(params);
        ImageView image = art(40);
        artwork.load(image, art, 160, title);
        entry.addView(image);
        LinearLayout info = column();
        info.setPadding(dp(10), 0, dp(4), 0);
        info.addView(lines(title, 14, INK, true, 2));
        if (detail != null && !detail.isEmpty()) info.addView(lines(detail, 12, MUTED, false, 2));
        entry.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        // The whole row is the target, so the gaps respond and the press shows on the row.
        entry.setFocusable(true);
        entry.setOnClickListener(v -> choose.run());
        longPressToInspect(entry, "完整名称", () -> title, () -> detail);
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

    TextView lines(String value, int size, int color, boolean strong, int maxLines) {
        TextView label = text(value, size, color, strong);
        label.setMaxLines(Math.max(1, maxLines));
        label.setEllipsize(TextUtils.TruncateAt.END);
        if (maxLines > 1) label.setLineSpacing(dp(1), 1.05f);
        return label;
    }

    TextView marquee(String value, int size, int color, boolean strong) {
        TextView label = text(value, size, color, strong);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        label.setMarqueeRepeatLimit(-1);
        label.setHorizontallyScrolling(true);
        label.setSelected(true);
        return label;
    }

    static boolean isTextTruncated(TextView view) {
        if (view == null) return false;
        android.text.Layout layout = view.getLayout();
        if (layout == null) return false;
        int count = layout.getLineCount();
        return count > 0 && layout.getEllipsisCount(count - 1) > 0;
    }

    void tapToExpand(TextView view, int collapsedLines) {
        view.setOnClickListener(v -> {
            boolean expanded = view.getMaxLines() == Integer.MAX_VALUE;
            if (!expanded && !isTextTruncated(view)) return;
            boolean next = !expanded;
            view.setMaxLines(next ? Integer.MAX_VALUE : collapsedLines);
            view.setEllipsize(next ? null : TextUtils.TruncateAt.END);
        });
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
        button.setTextColor(actionText());
        button.setTextSize(13);
        button.setAllCaps(false);
        button.setContentDescription(description);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setPadding(dp(6), 0, dp(6), 0);
        button.setOnClickListener(v -> choose.run());
        return button;
    }

    Button iconButton(String icon, String description, Runnable choose) {
        Button button = action("", description, choose);
        button.setForeground(new PlayerIcon(icon, ACCENT, dp(20)));
        button.setForegroundGravity(Gravity.CENTER);
        button.setPadding(0, 0, 0, 0);
        button.setMinWidth(dp(48));
        button.setMinimumWidth(dp(48));
        return button;
    }

    Button primary(String label, Runnable choose) {
        Button button = action(label, label, choose);
        button.setTextColor(ListeningRoomColors.isLight() ? ListeningRoomColors.ON_ACCENT : BG);
        button.setPadding(dp(16), dp(4), dp(16), dp(4));
        button.setBackground(shape(GOLD, 12));
        if (ListeningRoomColors.isLight()) button.setElevation(dp(2));
        return button;
    }

    /** A choice chip: the one style for picking a source or a mode anywhere in the app. */
    Button pill(String label, boolean active, Runnable choose) {
        Button button = action(label, label, choose);
        button.setSelected(active);
        button.setTextColor(active ? GOLD : MUTED);
        button.setTextSize(13);
        button.setBackground(shapeWithStroke(active ? ListeningRoomColors.SELECTED_SURFACE : SURFACE,
                active ? (ListeningRoomColors.isLight() ? ListeningRoomColors.ACCENT_BORDER : GOLD) : BORDER, 1, 24));
        button.setPadding(dp(14), 0, dp(14), 0);
        return button;
    }

    /**
     * Underlined tabs: the one style for switching what a page lists (songs, albums, artists…).
     * Sources and modes use {@link #pills} instead.
     */
    HorizontalScrollView tabs(String[] labels, int selected, Choice choose) {
        LinearLayout bar = row();
        bar.setBaselineAligned(false);
        for (int i = 0; i < labels.length; i++) {
            int index = i;
            boolean on = i == selected;
            TextView label = text(labels[i], 15, on ? GOLD : MUTED, true);
            label.setGravity(Gravity.CENTER);
            label.setPadding(dp(12), dp(8), dp(12), dp(6));
            label.setMinWidth(dp(48));
            label.setMinHeight(dp(48));
            label.setSelected(on);
            label.setFocusable(true);
            GradientDrawable mark = new GradientDrawable();
            mark.setColor(on ? GOLD : 0x00000000);
            mark.setCornerRadius(dp(1));
            mark.setSize(dp(18), dp(2));
            label.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, null, mark);
            label.setCompoundDrawablePadding(dp(4));
            label.setContentDescription(labels[i]);
            label.setOnClickListener(v -> {
                if (!label.isSelected()) choose.at(index);
            });
            bar.addView(label, new LinearLayout.LayoutParams(-2, -2));
        }
        return choiceStrip(bar, selected);
    }

    /** Changes the selection without moving or recreating the scrollable tab strip. */
    void selectTab(HorizontalScrollView strip, int selected) {
        LinearLayout bar = (LinearLayout) strip.getChildAt(0);
        for (int i = 0; i < bar.getChildCount(); i++) {
            TextView label = (TextView) bar.getChildAt(i);
            boolean on = i == selected;
            if (label.isSelected() == on) continue;
            label.setSelected(on);
            label.setTextColor(on ? GOLD : MUTED);
            GradientDrawable mark = (GradientDrawable) label.getCompoundDrawablesRelative()[3];
            mark.setColor(on ? GOLD : 0x00000000);
        }
    }

    LinearLayout panel(String heading, String description) {
        return panel(content, heading, description);
    }

    LinearLayout panel(LinearLayout parent, String heading, String description) {
        LinearLayout box = column();
        box.setPadding(dp(16), dp(14), dp(16), dp(14));
        box.setBackground(shapeWithStroke(SURFACE, BORDER, 1, 16));
        box.addView(sectionHeading(heading));
        if (!TextUtils.isEmpty(description)) {
            TextView detail = text(description, 14, MUTED, false);
            detail.setPadding(0, dp(4), 0, dp(6));
            box.addView(detail);
        }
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

    void copyText(String label, String value) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty()) return;
        android.content.ClipboardManager clipboard = getSystemService(android.content.ClipboardManager.class);
        if (clipboard == null) return;
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText(label, text));
        toast("已复制" + label + "：" + text);
    }

    void showFullTextDialog(String label, String primary, String secondary) {
        String titleText = primary == null ? "" : primary.trim();
        if (titleText.isEmpty()) return;
        String subText = secondary == null ? "" : secondary.trim();
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        LinearLayout body = column();
        body.setPadding(dp(22), dp(14), dp(22), dp(8));
        TextView main = text(titleText, 16, INK, true);
        main.setLineSpacing(dp(2), 1.15f);
        main.setTextIsSelectable(true);
        body.addView(main);
        if (!subText.isEmpty() && !subText.equals(titleText)) {
            TextView sub = text(subText, 13, MUTED, false);
            sub.setPadding(0, dp(10), 0, 0);
            sub.setLineSpacing(dp(2), 1.12f);
            sub.setTextIsSelectable(true);
            body.addView(sub);
        }
        scroll.addView(body);
        String heading = (label == null || label.trim().isEmpty()) ? "完整名称" : label.trim();
        new android.app.AlertDialog.Builder(this)
                .setTitle(heading)
                .setView(scroll)
                .setPositiveButton("复制", (d, w) -> copyText(heading, titleText))
                .setNegativeButton("关闭", null)
                .show();
    }

    void longPressToInspect(View view, String label, java.util.function.Supplier<String> primary,
            java.util.function.Supplier<String> secondary) {
        view.setLongClickable(true);
        view.setOnLongClickListener(v -> {
            String main = primary == null ? "" : primary.get();
            if (main == null || main.trim().isEmpty()) return false;
            String sub = secondary == null ? "" : secondary.get();
            v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            showFullTextDialog(label, main, sub);
            return true;
        });
    }

    void longPressToCopy(View view, String label, java.util.function.Supplier<String> value) {
        view.setLongClickable(true);
        view.setOnLongClickListener(v -> {
            String text = value.get();
            if (text == null || text.trim().isEmpty()) return false;
            v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            boolean truncated = view instanceof TextView && isTextTruncated((TextView) view);
            if (truncated || text.trim().length() > 16) {
                showFullTextDialog(label, text, null);
            } else {
                copyText(label, text);
            }
            return true;
        });
    }

    interface Change { void to(String text); }

    /**
     * The one search box used everywhere: a magnifier, the text, and a clear button that shows
     * while there is text. {@code submit} runs on the keyboard's search key.
     */
    LinearLayout searchField(String hint, String value, Change change, Runnable submit, Runnable cleared) {
        LinearLayout box = row();
        box.setMinimumHeight(dp(48));
        box.setBackground(shapeWithStroke(SURFACE, BORDER, 1, 14));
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
        field.setPadding(dp(8), dp(4), dp(4), dp(4));
        field.setMinHeight(dp(48));
        field.setOnFocusChangeListener((v, focused) ->
                box.setBackground(shapeWithStroke(SURFACE, focused ? ACCENT : BORDER, 1, 14)));
        field.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        field.setText(value);
        box.addView(field, new LinearLayout.LayoutParams(0, -2, 1));
        android.widget.ImageButton clear = glyph("close", MUTED, 14, "清除搜索", () -> {
            field.setText("");
            field.requestFocus();
            android.view.inputmethod.InputMethodManager keyboard = getSystemService(android.view.inputmethod.InputMethodManager.class);
            if (keyboard != null) keyboard.showSoftInput(field, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
            if (cleared != null) cleared.run();
        });
        clear.setVisibility(value.isEmpty() ? android.view.View.GONE : android.view.View.VISIBLE);
        box.addView(clear, new LinearLayout.LayoutParams(dp(48), -1));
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
    HorizontalScrollView pills(String[] labels, int selected, Choice choose) {
        LinearLayout bar = row();
        for (int i = 0; i < labels.length; i++) {
            int index = i;
            Button chip = pill(labels[i], i == selected, () -> {
                if (index != selected) choose.at(index);
            });
            LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(-2, -2);
            cell.setMarginEnd(dp(6));
            bar.addView(chip, cell);
        }
        return choiceStrip(bar, selected);
    }

    private HorizontalScrollView choiceStrip(LinearLayout bar, int selected) {
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.addView(bar);
        View chosen = bar.getChildAt(selected);
        if (chosen != null) {
            scroll.post(() -> {
                Rect bounds = new Rect();
                chosen.getHitRect(bounds);
                scroll.requestChildRectangleOnScreen(bar, bounds, true);
            });
        }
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
                    android.content.res.ColorStateList.valueOf(ListeningRoomColors.PRESS_TINT), null, mask));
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
