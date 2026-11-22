package com.tidalgui.player;

import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.media3.common.util.UnstableApi;
import static com.tidalgui.player.ListeningRoomColors.GOLD;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.RAISED;

/**
 * Bottom action sheet that replaces the stock list dialogs: icons beside each choice, large rows,
 * destructive choices in red, the current choice marked, and a swipe down or tap outside to close.
 */
@UnstableApi
final class ActionSheet {
    interface Pick { void at(int index); }

    static final int DANGER = 0xffff8f8f;

    private final UiKit ui;
    private final Dialog dialog;
    private final LinearLayout sheet;
    private boolean closing;

    private ActionSheet(UiKit ui) {
        this.ui = ui;
        dialog = new Dialog(ui);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        sheet = ui.column();
        GradientDrawable background = new GradientDrawable();
        background.setColor(RAISED);
        float r = ui.dp(18);
        background.setCornerRadii(new float[] {r, r, r, r, 0, 0, 0, 0});
        sheet.setBackground(background);
        sheet.setPadding(0, ui.dp(6), 0, ui.dp(8));
    }

    /** A list of actions; picking one closes the sheet and runs it. */
    static void show(UiKit ui, CharSequence title, String[] labels, Pick pick) {
        new ActionSheet(ui).build(title, labels, -1, pick);
    }

    /** A list of names (playlists, albums, candidates): no icons guessed from the wording. */
    static void list(UiKit ui, CharSequence title, String[] labels, Pick pick) {
        new ActionSheet(ui).plain().build(title, labels, -1, pick);
    }

    private boolean plain;

    private ActionSheet plain() {
        plain = true;
        return this;
    }

    /** One choice out of several, with the current one marked. */
    static void choose(UiKit ui, CharSequence title, String[] labels, int selected, Pick pick) {
        new ActionSheet(ui).plain().build(title, labels, selected, pick);
    }

    private void build(CharSequence title, String[] labels, int selected, Pick pick) {
        View handle = new View(ui);
        handle.setBackground(ui.shape(0x33ffffff, 2));
        LinearLayout.LayoutParams handleLayout = new LinearLayout.LayoutParams(ui.dp(36), ui.dp(4));
        handleLayout.gravity = Gravity.CENTER_HORIZONTAL;
        handleLayout.bottomMargin = ui.dp(6);
        sheet.addView(handle, handleLayout);

        if (title != null && title.length() > 0) {
            TextView heading = ui.text(title.toString(), 13, MUTED, true);
            heading.setMaxLines(2);
            heading.setEllipsize(TextUtils.TruncateAt.END);
            heading.setPadding(ui.dp(20), ui.dp(4), ui.dp(20), ui.dp(8));
            sheet.addView(heading);
            View rule = new View(ui);
            rule.setBackgroundColor(0x14ffffff);
            sheet.addView(rule, new LinearLayout.LayoutParams(-1, 1));
        }

        boolean anyIcon = false;
        String[] icons = new String[labels.length];
        for (int i = 0; i < labels.length; i++) {
            icons[i] = selected >= 0 || plain ? null : iconFor(labels[i]);
            anyIcon |= icons[i] != null;
        }
        LinearLayout list = ui.column();
        list.setPadding(ui.dp(8), ui.dp(4), ui.dp(8), ui.dp(4));
        for (int i = 0; i < labels.length; i++) {
            int index = i;
            list.addView(row(labels[i], icons[i], anyIcon, i == selected, () -> close(() -> pick.at(index))));
        }
        ScrollView scroll = new ScrollView(ui);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.addView(list);
        int maxHeight = (int) (ui.getResources().getDisplayMetrics().heightPixels * 0.62f);
        sheet.addView(scroll, new LinearLayout.LayoutParams(-1, -2));
        scroll.post(() -> {
            if (scroll.getHeight() > maxHeight) {
                scroll.getLayoutParams().height = maxHeight;
                scroll.requestLayout();
            }
            // Bring the current choice into view in long lists.
            if (selected >= 0 && selected < list.getChildCount()) {
                View chosen = list.getChildAt(selected);
                scroll.scrollTo(0, Math.max(0, chosen.getTop() - ui.dp(48)));
            }
        });

        View rule = new View(ui);
        rule.setBackgroundColor(0x14ffffff);
        LinearLayout.LayoutParams ruleLayout = new LinearLayout.LayoutParams(-1, 1);
        ruleLayout.topMargin = ui.dp(2);
        sheet.addView(rule, ruleLayout);
        TextView cancel = ui.text("取消", 15, MUTED, false);
        cancel.setGravity(Gravity.CENTER);
        cancel.setOnClickListener(v -> close(null));
        LinearLayout.LayoutParams cancelLayout = new LinearLayout.LayoutParams(-1, ui.dp(50));
        cancelLayout.setMargins(ui.dp(8), ui.dp(4), ui.dp(8), 0);
        cancel.setBackground(ui.shape(0x00000000, 12));
        sheet.addView(cancel, cancelLayout);

        dragToDismiss();
        ui.addTouchFeedback(sheet);
        dialog.setContentView(sheet);
        dialog.setCanceledOnTouchOutside(true);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setGravity(Gravity.BOTTOM);
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0.55f);
            window.setWindowAnimations(0);
        }
        sheet.setVisibility(View.INVISIBLE);
        dialog.setOnShowListener(d -> sheet.post(() -> {
            sheet.setTranslationY(sheet.getHeight());
            sheet.setVisibility(View.VISIBLE);
            sheet.animate().translationY(0).setDuration(220).setInterpolator(new DecelerateInterpolator(2f)).start();
        }));
        dialog.show();
    }

    private View row(String label, String icon, boolean iconColumn, boolean selected, Runnable choose) {
        boolean danger = !plain && isDestructive(label);
        int color = danger ? DANGER : selected ? GOLD : INK;
        LinearLayout row = ui.row();
        row.setPadding(ui.dp(12), 0, ui.dp(12), 0);
        row.setBackground(ui.shape(selected ? 0x1ad4a359 : 0x00000000, 12));
        row.setContentDescription(label);
        if (iconColumn) {
            ImageView image = new ImageView(ui);
            if (icon != null) image.setImageDrawable(new PlayerIcon(icon, danger ? DANGER : MUTED, ui.dp(18)));
            image.setScaleType(ImageView.ScaleType.CENTER);
            LinearLayout.LayoutParams imageLayout = new LinearLayout.LayoutParams(ui.dp(24), ui.dp(24));
            imageLayout.setMarginEnd(ui.dp(14));
            row.addView(image, imageLayout);
        }
        TextView text = ui.text(label, 15, color, selected);
        text.setMaxLines(2);
        text.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(text, new LinearLayout.LayoutParams(0, -2, 1));
        if (selected) {
            ImageView check = new ImageView(ui);
            check.setImageDrawable(new PlayerIcon("check", GOLD, ui.dp(18)));
            row.addView(check, new LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)));
        }
        row.setOnClickListener(v -> choose.run());
        row.setMinimumHeight(ui.dp(50));
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.bottomMargin = ui.dp(2);
        row.setLayoutParams(layout);
        return row;
    }

    /** Lets the sheet follow a downward drag from its top and close when pulled far enough. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private void dragToDismiss() {
        float[] start = {0};
        boolean[] dragging = {false};
        sheet.setOnTouchListener((view, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    start[0] = event.getRawY();
                    dragging[0] = event.getY() < ui.dp(56);
                    return dragging[0];
                case MotionEvent.ACTION_MOVE:
                    if (!dragging[0]) return false;
                    sheet.setTranslationY(Math.max(0, event.getRawY() - start[0]));
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (!dragging[0]) return false;
                    dragging[0] = false;
                    if (sheet.getTranslationY() > ui.dp(72)) close(null);
                    else sheet.animate().translationY(0).setDuration(150).start();
                    return true;
                default:
                    return false;
            }
        });
    }

    private void close(Runnable then) {
        if (closing) return;
        closing = true;
        sheet.animate().translationY(sheet.getHeight()).setDuration(160)
                .setInterpolator(new android.view.animation.AccelerateInterpolator(1.5f))
                .withEndAction(() -> {
                    if (dialog.isShowing()) dialog.dismiss();
                    if (then != null && !ui.isDestroyed()) then.run();
                }).start();
    }

    static boolean isDestructive(String label) {
        return label.startsWith("删除") || label.startsWith("移除") || label.startsWith("从")
                && label.endsWith("移除") || label.startsWith("退出") || label.startsWith("取消授权")
                || label.startsWith("取消目录授权") || label.startsWith("清除") || label.startsWith("取消下载")
                || label.startsWith("取消收藏") || label.startsWith("清空");
    }

    /** Picks an icon from the wording, so every existing menu gets one without changes. */
    static String iconFor(String label) {
        if (isDestructive(label)) return label.startsWith("取消收藏") ? "heart-filled" : "trash";
        String[][] rules = {
                {"下一首", "next"}, {"上一位", "up"}, {"下一位", "down"}, {"队列", "queue"},
                {"随机", "shuffle"}, {"歌词", "lyrics"}, {"评论", "comment"}, {"收藏", "heart"},
                {"喜欢", "heart"}, {"歌单", "plus"}, {"新建", "plus"}, {"添加", "plus"}, {"导入", "plus"},
                {"下载", "download"}, {"重试", "refresh"}, {"重新", "refresh"}, {"更新", "refresh"},
                {"扫描", "folder"}, {"文件夹", "folder"}, {"目录", "folder"}, {"文件", "note"},
                {"排序", "sort"}, {"设备", "devices"}, {"艺人", "user"}, {"专辑", "library"},
                {"搜索", "search"}, {"匹配", "search"}, {"详情", "info"}, {"信息", "info"}, {"属性", "info"},
                {"打开", "forward"}, {"查看", "forward"}, {"前往", "forward"}, {"播放", "play"},
                {"设置", "settings"}, {"服务器", "sources"}, {"连接", "sources"},
        };
        for (String[] rule : rules) if (label.contains(rule[0])) return rule[1];
        return null;
    }
}
