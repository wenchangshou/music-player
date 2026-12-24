package com.tidalgui.player;

import android.app.AlertDialog;
import android.text.TextUtils;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.media3.common.util.UnstableApi;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.RAISED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/**
 * How album lists look, in the local library and on artist pages alike: a grid of three square
 * covers per row (about three rows a screen), a list with the cover beside two lines of text, or a
 * slideshow of one large album at a time. The choice is remembered.
 */
@UnstableApi
final class AlbumViews {
    static final String[] NAMES = {"网格", "列表", "幻灯片"};
    static final int GRID = 0, LIST = 1, SLIDES = 2;
    private static final String PREF = "album_view";

    /** One album, whatever it comes from. */
    static final class Item {
        final String title;
        final String detail;
        final UiKit.ArtLoad art;
        final UiKit.ArtLoad large;
        final Runnable open;

        Item(String title, String detail, UiKit.ArtLoad art, UiKit.ArtLoad large, Runnable open) {
            this.title = title == null ? "" : title;
            this.detail = detail == null ? "" : detail;
            this.art = art;
            this.large = large;
            this.open = open;
        }
    }

    private final MainActivity ui;
    /** Which album each slideshow shows, by list, so re-rendering a page keeps the place. */
    private final Map<String, Integer> slides = new HashMap<>();

    AlbumViews(MainActivity ui) {
        this.ui = ui;
    }

    int mode() {
        int view = ui.getPreferences(android.content.Context.MODE_PRIVATE).getInt(PREF, GRID);
        return view >= 0 && view < NAMES.length ? view : GRID;
    }

    Button switcher() {
        Button view = ui.action("视图 · " + NAMES[mode()], "专辑显示方式", this::choose);
        view.setTextSize(12);
        return view;
    }

    void choose() {
        new AlertDialog.Builder(ui).setTitle("专辑显示方式")
                .setSingleChoiceItems(NAMES, mode(), (dialog, index) -> {
                    ui.getPreferences(android.content.Context.MODE_PRIVATE).edit().putInt(PREF, index).apply();
                    dialog.dismiss();
                    ui.render();
                }).setNegativeButton("取消", null).show();
    }

    void showAt(String list, int index) {
        slides.put(list, index);
    }

    /** Full-page album list rendered inside the stage RecyclerView (or slideshow when selected). */
    RecyclerListKit.StageAdapter showRecycler(String list, List<Item> items, RecyclerListKit.AlbumMarkLookup markLookup) {
        if (items.isEmpty()) return null;
        int mode = mode();
        if (mode == SLIDES) {
            slideshow(list, items);
            return null;
        }
        if (mode == LIST) {
            return ui.mountRecycler(new RecyclerListKit.AlbumAdapter(ui, items.size(), false, false, items::get, markLookup));
        }
        return ui.mountRecycler(new RecyclerListKit.AlbumAdapter(ui, items.size(), true, true, items::get, markLookup), 3, 6, 6);
    }

    /** All of {@code items} in the current mode, added to the page. */
    void show(String list, List<Item> items) {
        if (items.isEmpty()) return;
        int mode = mode();
        if (mode == SLIDES) {
            slideshow(list, items);
        } else if (mode == LIST) {
            if (items.size() > MainActivity.LOCAL_PAGE_SIZE) {
                ui.catalogueScreens.showGrowing(items.size(), (from, to) -> {
                    for (int i = from; i < to; i++) ui.content.addView(row(items.get(i)));
                });
            } else {
                for (Item item : items) ui.content.addView(row(item));
            }
        } else {
            int rows = (items.size() + 2) / 3;
            if (rows > 10) {
                ui.catalogueScreens.showGrowing(rows, (fromRow, toRow) -> {
                    for (int r = fromRow; r < toRow; r++) {
                        int at = r * 3;
                        ui.content.addView(gridRow(items, at, Math.min(items.size(), at + 3)));
                    }
                });
            } else {
                for (int at = 0; at < items.size(); at += 3) ui.content.addView(gridRow(items, at, Math.min(items.size(), at + 3)));
            }
        }
    }

    /** Up to three cards from {@code from} to {@code to}, padded so the columns line up. */
    LinearLayout gridRow(List<Item> items, int from, int to) {
        LinearLayout gridRow = ui.row();
        gridRow.setBaselineAligned(false);
        gridRow.setPadding(0, 0, 0, ui.dp(6));
        for (int column = 0; column < 3; column++) {
            LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(0, -1, 1);
            if (column > 0) cell.leftMargin = ui.dp(6);
            int at = from + column;
            gridRow.addView(at < to ? card(items.get(at)) : new View(ui), cell);
        }
        return gridRow;
    }

    /** A cover as tall as it is wide. */
    static final class SquareImage extends ImageView {
        SquareImage(android.content.Context context) {
            super(context);
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            super.onMeasure(widthSpec, widthSpec);
            setMeasuredDimension(getMeasuredWidth(), getMeasuredWidth());
        }
    }

    ImageView cover(Item item) {
        ImageView cover = new SquareImage(ui);
        cover.setBackground(ui.shape(RAISED, 6));
        cover.setClipToOutline(true);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        if (item.art != null) item.art.into(cover);
        return cover;
    }

    LinearLayout card(Item item) {
        return card(item, false);
    }

    LinearLayout card(Item item, boolean compact) {
        LinearLayout card = ui.column();
        card.setBackground(ui.shape(SURFACE, 8));
        card.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(6));
        card.setOnClickListener(v -> item.open.run());
        ui.longPressToInspect(card, "专辑信息", () -> item.title, () -> item.detail);
        card.addView(cover(item), new LinearLayout.LayoutParams(-1, -2));
        TextView title = ui.lines(item.title, 12, INK, true, compact ? 2 : 3);
        title.setPadding(0, ui.dp(5), 0, 0);
        card.addView(title);
        if (!item.detail.isEmpty()) {
            TextView detail = ui.lines(item.detail, 10, MUTED, false, compact ? 1 : 2);
            detail.setPadding(0, ui.dp(2), 0, 0);
            card.addView(detail);
        }
        return card;
    }

    /** List mode: the cover on the left, the album name and the artist on two lines beside it. */
    LinearLayout row(Item item) {
        LinearLayout row = ui.row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.dp(6), ui.dp(7), ui.dp(6), ui.dp(7));
        row.setBackground(ui.shape(SURFACE, 10));
        row.setOnClickListener(v -> item.open.run());
        ui.longPressToInspect(row, "专辑信息", () -> item.title, () -> item.detail);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = ui.dp(4);
        row.setLayoutParams(params);
        row.addView(cover(item), new LinearLayout.LayoutParams(ui.dp(56), ui.dp(56)));
        LinearLayout info = ui.column();
        info.setPadding(ui.dp(12), 0, ui.dp(4), 0);
        info.addView(ui.lines(item.title, 14, INK, true, 3));
        if (!item.detail.isEmpty()) {
            TextView detail = ui.lines(item.detail, 12, MUTED, false, 2);
            detail.setPadding(0, ui.dp(3), 0, 0);
            info.addView(detail);
        }
        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        return row;
    }

    /** One large album at a time: swipe sideways or use the arrows; tap the cover to open it. */
    void slideshow(String list, List<Item> items) {
        LinearLayout stage = ui.column();
        stage.setGravity(Gravity.CENTER_HORIZONTAL);
        ui.content.addView(stage, new LinearLayout.LayoutParams(-1, -2));
        Integer saved = slides.get(list);
        slides.put(list, Math.floorMod(saved == null ? 0 : saved, items.size()));
        drawSlide(stage, list, items);
    }

    private void drawSlide(LinearLayout stage, String list, List<Item> items) {
        stage.removeAllViews();
        int at = slides.get(list);
        Item item = items.get(at);
        android.util.DisplayMetrics screen = ui.getResources().getDisplayMetrics();
        // Leave room for the title, the arrows and the tabs below the cover.
        int side = Math.min(screen.widthPixels - ui.dp(40), (int) (screen.heightPixels * 0.55f));
        ImageView cover = cover(item);
        cover.setContentDescription("打开专辑 " + item.title);
        LinearLayout.LayoutParams coverLp = new LinearLayout.LayoutParams(side, side);
        coverLp.topMargin = ui.dp(8);
        stage.addView(cover, coverLp);
        GestureDetector gestures = new GestureDetector(ui, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent event) {
                return true;
            }

            @Override public boolean onScroll(MotionEvent start, MotionEvent now, float distanceX, float distanceY) {
                // Sideways drags belong to the slideshow, vertical ones to the page.
                if (Math.abs(distanceX) > Math.abs(distanceY)) cover.getParent().requestDisallowInterceptTouchEvent(true);
                return false;
            }

            @Override public boolean onSingleTapUp(MotionEvent event) {
                item.open.run();
                return true;
            }

            @Override public void onLongPress(MotionEvent event) {
                ui.zoomCover(cover, item.large, item.title, null, null);
            }

            @Override public boolean onFling(MotionEvent start, MotionEvent end, float velocityX, float velocityY) {
                if (start == null || Math.abs(end.getX() - start.getX()) < ui.dp(48)
                        || Math.abs(velocityX) < Math.abs(velocityY)) return false;
                step(stage, list, items, velocityX < 0 ? 1 : -1);
                return true;
            }
        });
        cover.setOnTouchListener((view, event) -> gestures.onTouchEvent(event));

        TextView title = ui.lines(item.title, 18, INK, true, 4);
        title.setGravity(Gravity.CENTER);
        title.setPadding(ui.dp(8), ui.dp(12), ui.dp(8), 0);
        ui.tapToExpand(title, 4);
        ui.longPressToInspect(title, "专辑信息", () -> item.title, () -> item.detail);
        stage.addView(title, new LinearLayout.LayoutParams(-1, -2));
        TextView detail = ui.lines(item.detail, 13, MUTED, false, 2);
        detail.setGravity(Gravity.CENTER);
        detail.setPadding(ui.dp(8), ui.dp(4), ui.dp(8), 0);
        stage.addView(detail, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout nav = ui.row();
        nav.setGravity(Gravity.CENTER_VERTICAL);
        nav.setPadding(0, ui.dp(8), 0, ui.dp(8));
        Button previous = ui.action("‹ 上一张", "上一张专辑", () -> step(stage, list, items, -1));
        previous.setTextSize(15);
        Button next = ui.action("下一张 ›", "下一张专辑", () -> step(stage, list, items, 1));
        next.setTextSize(15);
        TextView position = ui.text((at + 1) + " / " + items.size(), 13, MUTED, false);
        position.setGravity(Gravity.CENTER);
        nav.addView(previous, new LinearLayout.LayoutParams(0, ui.dp(44), 1));
        nav.addView(position, new LinearLayout.LayoutParams(-2, -2));
        nav.addView(next, new LinearLayout.LayoutParams(0, ui.dp(44), 1));
        stage.addView(nav, new LinearLayout.LayoutParams(-1, -2));
    }

    private void step(LinearLayout stage, String list, List<Item> items, int step) {
        slides.put(list, Math.floorMod(slides.get(list) + step, items.size()));
        drawSlide(stage, list, items);
    }
}
