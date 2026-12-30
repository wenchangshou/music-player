package com.tidalgui.player;

import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.content.FileProvider;
import androidx.media3.common.util.UnstableApi;

import java.io.File;
import java.util.List;
import java.util.Locale;

import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.BG;
import static com.tidalgui.player.ListeningRoomColors.GOLD;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/**
 * Built-in PDF booklet reader backed by Android's native {@link PdfRenderer} (API 21+).
 *
 * <p>Fetches booklets securely over OkHttp with {@code Authorization: Bearer} into
 * {@code cacheDir/booklets/}, renders pages directly in-app with pinch &amp; button zoom,
 * page-jump navigation, and optional token-free external opening via {@link FileProvider}
 * {@code content://} URI.
 */
@UnstableApi
final class BookletPdfViewer {

    private static final float[] ZOOM_LEVELS = {1.0f, 1.5f, 2.0f, 2.5f};

    private BookletPdfViewer() {}

    static void chooseAndOpen(MainActivity ui, List<ClassicalRoonHelper.BookletInfo> booklets) {
        if (ui == null || booklets == null || booklets.isEmpty()) return;
        if (booklets.size() == 1) {
            open(ui, booklets.get(0));
            return;
        }
        String[] names = new String[booklets.size()];
        for (int i = 0; i < booklets.size(); i++) {
            names[i] = booklets.get(i).name;
        }
        new AlertDialog.Builder(ui)
                .setTitle("📖 选择唱片小册子 (PDF)")
                .setItems(names, (d, which) -> open(ui, booklets.get(which)))
                .setNegativeButton("取消", null)
                .show();
    }

    static void open(MainActivity ui, ClassicalRoonHelper.BookletInfo booklet) {
        if (ui == null || booklet == null || booklet.url == null || booklet.url.isEmpty()) return;
        ui.toast("正在加载小册子：" + booklet.name + "…");
        android.content.Context appCtx = ui.getApplicationContext();
        ui.worker.submit(() -> {
            try {
                File pdfFile = MediaServerClient.downloadBookletPdf(appCtx, booklet.url, booklet.name);
                ui.runOnUiThread(() -> {
                    if (!ui.isDestroyed() && !ui.isFinishing()) {
                        showModal(ui, booklet.name, pdfFile);
                    }
                });
            } catch (Exception err) {
                ui.runOnUiThread(() -> {
                    if (!ui.isDestroyed()) {
                        ui.toast("加载 PDF 小册子失败：" + (err.getMessage() == null ? "请稍后重试" : err.getMessage()));
                    }
                });
            }
        });
    }

    private static void showModal(MainActivity ui, String title, File pdfFile) {
        ParcelFileDescriptor pfd;
        PdfRenderer renderer;
        try {
            pfd = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY);
            renderer = new PdfRenderer(pfd);
        } catch (Exception err) {
            ui.toast("无法解析 PDF 文档：" + err.getMessage());
            openExternally(ui, pdfFile);
            return;
        }
        final int pageCount = renderer.getPageCount();
        if (pageCount <= 0) {
            closeQuietly(renderer, pfd);
            ui.toast("PDF 文档为空");
            return;
        }

        Dialog dialog = new Dialog(ui, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout root = ui.column();
        root.setBackgroundColor(BG);

        // Top Header Bar
        LinearLayout topBar = ui.row();
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(SURFACE);
        topBar.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));

        Button closeBtn = ui.secondary("关闭", dialog::dismiss);
        TextView titleView = ui.single(title == null || title.isEmpty() ? "唱片小册子" : title, 14, INK, true);
        titleView.setPadding(ui.dp(10), 0, ui.dp(10), 0);
        Button extBtn = ui.secondary("外部打开", () -> openExternally(ui, pdfFile));
        topBar.addView(closeBtn);
        topBar.addView(titleView, new LinearLayout.LayoutParams(0, -2, 1));
        topBar.addView(extBtn);
        root.addView(topBar);

        // Scrollable + Zoomable PDF Page Stage
        final int[] currentPage = {0};
        final float[] zoomFactor = {1.0f};
        final Bitmap[] currentBitmap = {null};

        ImageView pageImage = new ImageView(ui);
        pageImage.setAdjustViewBounds(true);
        pageImage.setScaleType(ImageView.ScaleType.FIT_CENTER);

        HorizontalScrollView hScroll = new HorizontalScrollView(ui);
        hScroll.setFillViewport(true);
        hScroll.addView(pageImage, new HorizontalScrollView.LayoutParams(-2, -2, Gravity.CENTER));

        ScrollView vScroll = new ScrollView(ui);
        vScroll.setFillViewport(true);
        vScroll.setBackgroundColor(0xFF14181F);
        vScroll.addView(hScroll, new ScrollView.LayoutParams(-1, -2));
        root.addView(vScroll, new LinearLayout.LayoutParams(-1, 0, 1));

        // Bottom Navigation & Zoom Bar
        LinearLayout bottomBar = ui.row();
        bottomBar.setGravity(Gravity.CENTER_VERTICAL);
        bottomBar.setBackgroundColor(SURFACE);
        bottomBar.setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(8));

        Button prevBtn = ui.secondary("上一页", null);
        TextView pageIndicator = ui.single("1 / " + pageCount, 13, GOLD, true);
        pageIndicator.setGravity(Gravity.CENTER);
        pageIndicator.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        Button nextBtn = ui.secondary("下一页", null);

        Button zoomOutBtn = ui.secondary("－", null);
        TextView zoomLabel = ui.single("100%", 12, MUTED, true);
        zoomLabel.setPadding(ui.dp(6), 0, ui.dp(6), 0);
        Button zoomInBtn = ui.secondary("＋", null);

        bottomBar.addView(prevBtn);
        bottomBar.addView(pageIndicator, new LinearLayout.LayoutParams(0, -2, 1));
        bottomBar.addView(nextBtn);
        bottomBar.addView(zoomOutBtn);
        bottomBar.addView(zoomLabel);
        bottomBar.addView(zoomInBtn);
        root.addView(bottomBar);

        Runnable renderPage = () -> {
            int idx = Math.max(0, Math.min(pageCount - 1, currentPage[0]));
            currentPage[0] = idx;
            int screenW = ui.getResources().getDisplayMetrics().widthPixels;
            float z = zoomFactor[0];
            PdfRenderer.Page page = null;
            try {
                page = renderer.openPage(idx);
                int targetW = Math.max(320, Math.min(3200, Math.round(screenW * z)));
                int targetH = Math.max(320, Math.min(4600, Math.round(targetW * (page.getHeight() / (float) Math.max(1, page.getWidth())))));
                Bitmap bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(bmp);
                canvas.drawColor(Color.WHITE);
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                Bitmap old = currentBitmap[0];
                currentBitmap[0] = bmp;
                pageImage.setImageBitmap(bmp);
                pageImage.setLayoutParams(new HorizontalScrollView.LayoutParams(targetW, targetH, Gravity.CENTER_HORIZONTAL));
                if (old != null && !old.isRecycled()) old.recycle();
                vScroll.scrollTo(0, 0);
                hScroll.scrollTo(0, 0);
            } catch (Throwable err) {
                ui.toast("渲染第 " + (idx + 1) + " 页失败：" + err.getMessage());
            } finally {
                if (page != null) {
                    try { page.close(); } catch (Throwable ignored) {}
                }
            }
            pageIndicator.setText(String.format(Locale.ROOT, "第 %d / %d 页 ▾", idx + 1, pageCount));
            zoomLabel.setText(Math.round(zoomFactor[0] * 100f) + "%");
            prevBtn.setEnabled(idx > 0);
            nextBtn.setEnabled(idx + 1 < pageCount);
            prevBtn.setAlpha(idx > 0 ? 1f : 0.45f);
            nextBtn.setAlpha(idx + 1 < pageCount ? 1f : 0.45f);
        };

        prevBtn.setOnClickListener(v -> {
            if (currentPage[0] > 0) {
                currentPage[0]--;
                renderPage.run();
            }
        });
        nextBtn.setOnClickListener(v -> {
            if (currentPage[0] + 1 < pageCount) {
                currentPage[0]++;
                renderPage.run();
            }
        });
        pageIndicator.setOnClickListener(v -> {
            if (pageCount <= 1) return;
            String[] pages = new String[pageCount];
            for (int i = 0; i < pageCount; i++) pages[i] = "第 " + (i + 1) + " 页";
            new AlertDialog.Builder(ui)
                    .setTitle("跳转到指定页")
                    .setItems(pages, (d, which) -> {
                        currentPage[0] = which;
                        renderPage.run();
                    })
                    .setNegativeButton("取消", null)
                    .show();
        });
        zoomInBtn.setOnClickListener(v -> {
            for (float level : ZOOM_LEVELS) {
                if (level > zoomFactor[0] + 0.05f) {
                    zoomFactor[0] = level;
                    renderPage.run();
                    return;
                }
            }
        });
        zoomOutBtn.setOnClickListener(v -> {
            for (int i = ZOOM_LEVELS.length - 1; i >= 0; i--) {
                if (ZOOM_LEVELS[i] < zoomFactor[0] - 0.05f) {
                    zoomFactor[0] = ZOOM_LEVELS[i];
                    renderPage.run();
                    return;
                }
            }
        });
        zoomLabel.setOnClickListener(v -> {
            zoomFactor[0] = 1.0f;
            renderPage.run();
        });

        // Pinch-to-zoom support
        ScaleGestureDetector pinch = new ScaleGestureDetector(ui, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private float accum = 1.0f;

            @Override public boolean onScaleBegin(ScaleGestureDetector detector) {
                accum = zoomFactor[0];
                return true;
            }

            @Override public boolean onScale(ScaleGestureDetector detector) {
                accum = Math.max(1.0f, Math.min(2.5f, accum * detector.getScaleFactor()));
                return true;
            }

            @Override public void onScaleEnd(ScaleGestureDetector detector) {
                float rounded = Math.round(accum * 4f) / 4f;
                if (Math.abs(rounded - zoomFactor[0]) >= 0.1f) {
                    zoomFactor[0] = Math.max(1.0f, Math.min(2.5f, rounded));
                    renderPage.run();
                }
            }
        });
        vScroll.setOnTouchListener((v, ev) -> {
            pinch.onTouchEvent(ev);
            return ev.getPointerCount() > 1 && ev.getActionMasked() == MotionEvent.ACTION_MOVE;
        });

        dialog.setOnDismissListener(d -> {
            Bitmap old = currentBitmap[0];
            currentBitmap[0] = null;
            pageImage.setImageDrawable(null);
            if (old != null && !old.isRecycled()) old.recycle();
            closeQuietly(renderer, pfd);
        });

        dialog.setContentView(root);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(BG));
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        }
        dialog.show();
        renderPage.run();
    }

    /** Shares the locally cached PDF via FileProvider content:// URI (zero bearer token in URL). */
    private static void openExternally(MainActivity ui, File pdfFile) {
        try {
            Uri contentUri = FileProvider.getUriForFile(ui, BuildConfig.APPLICATION_ID + ".updates", pdfFile);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(contentUri, "application/pdf");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            ui.startActivity(intent);
        } catch (Exception err) {
            ui.toast("未找到外部 PDF 阅读器：" + err.getMessage());
        }
    }

    private static void closeQuietly(PdfRenderer renderer, ParcelFileDescriptor pfd) {
        if (renderer != null) {
            try { renderer.close(); } catch (Throwable ignored) {}
        }
        if (pfd != null) {
            try { pfd.close(); } catch (Throwable ignored) {}
        }
    }
}
