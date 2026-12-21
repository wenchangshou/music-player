package com.tidalgui.player;

import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.LinearLayout.LayoutParams;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.media3.common.util.UnstableApi;
import com.tidalgui.player.ClassicalFacets.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import static com.tidalgui.player.ListeningRoomColors.GOLD;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.RAISED;
import static com.tidalgui.player.ListeningRoomColors.SELECTED_SURFACE;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/** The draft belongs to this dialog. Only the apply button publishes a snapshot. */
@UnstableApi
final class ClassicalFilterDialog {
    private final MainActivity ui;
    private final Dialog dialog;
    private final ServerProfiles.Profile profile = ServerProfiles.current();
    private final ClassicalFacets index;
    private final String query;
    private final Map<Field, Set<String>> draft;
    private final Map<Field, Button> tabs = new EnumMap<>(Field.class);
    private final Options adapter = new Options();
    private final Runnable searchOptions = this::loadOptions;
    private Field field = Field.values()[0];
    private EditText search;
    private Button reset, clear, confirm;
    private ListView list;
    private TextView empty;
    private Map<String, Integer> counts;
    private int countRequest, optionsRequest;
    private Future<?> countJob, optionsJob;

    static Dialog show(MainActivity ui, ClassicalFacets index, String query,
                     Map<Field, Set<String>> selected, Consumer<Map<Field, Set<String>>> apply) {
        if (ui.isFinishing() || ui.isDestroyed()) return null;
        ClassicalFilterDialog picker = new ClassicalFilterDialog(ui, index, query, selected);
        picker.open(apply);
        return picker.dialog;
    }

    private ClassicalFilterDialog(MainActivity ui, ClassicalFacets index, String query,
                                  Map<Field, Set<String>> selected) {
        this.ui = ui;
        this.dialog = new Dialog(ui);
        this.index = index;
        this.query = query == null ? "" : query.trim();
        this.draft = copy(selected);
    }

    private static Map<Field, Set<String>> copy(Map<Field, Set<String>> source) {
        Map<Field, Set<String>> result = new EnumMap<>(Field.class);
        if (source == null) return result;
        for (Map.Entry<Field, Set<String>> e : source.entrySet()) {
            Set<String> values = e.getValue();
            if (values != null && !values.isEmpty()) result.put(e.getKey(), new LinkedHashSet<>(values));
        }
        return result;
    }

    private void open(Consumer<Map<Field, Set<String>>> apply) {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout sheet = new LinearLayout(ui) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int available = ui.getWindow().getDecorView().getHeight();
                if (available <= 0) available = getResources().getDisplayMetrics().heightPixels;
                int height = Math.round(available * 0.90f);
                if (MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED) {
                    height = Math.min(height, MeasureSpec.getSize(heightSpec));
                }
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
            }
        };
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(ui.dp(12), 0, ui.dp(12), ui.dp(10));
        sheet.setBackground(ui.shape(RAISED, 18));
        LinearLayout header = ui.row();
        LinearLayout heading = ui.column();
        heading.addView(ui.single("多维筛选", 17, INK, true));
        heading.addView(ui.single(query.isEmpty() ? "同类任选，不同类别同时满足" : "在“" + query + "”中筛选",
                12, MUTED, false));
        header.addView(heading, new LayoutParams(0, -2, 1));
        reset = ui.action("全部清空", "全部清空", () -> {
            draft.clear();
            switchField(field);
            updateCount();
        });
        header.addView(reset);
        sheet.addView(header);

        LinearLayout toolbar = ui.row();
        LinearLayout box = ui.searchField("", "", value -> scheduleOptions(120),
                () -> scheduleOptions(0), null);
        search = (EditText) box.getTag();
        search.setContentDescription("搜索筛选选项");
        toolbar.addView(box, new LayoutParams(0, -2, 1));
        clear = ui.action("清空本项", "清空本项", () -> {
            draft.remove(field);
            updateCount();
        });
        toolbar.addView(clear);
        sheet.addView(toolbar);

        LinearLayout body = ui.row();
        LinearLayout rail = ui.column();
        for (Field f : Field.values()) {
            Button tab = ui.action(f.title, "筛选" + f.title, () -> switchField(f));
            rail.addView(tab, new LayoutParams(-1, -2));
            tabs.put(f, tab);
        }
        ScrollView scroll = new ScrollView(ui);
        scroll.addView(rail);
        body.addView(scroll, new LayoutParams(ui.dp(86), -1));
        FrameLayout pane = new FrameLayout(ui);
        pane.setBackground(ui.shape(SURFACE, 12));
        empty = ui.text("", 14, MUTED, false);
        empty.setGravity(Gravity.CENTER);
        pane.addView(empty);
        list = new ListView(ui);
        list.setDivider(null);
        list.setEmptyView(empty);
        list.setAdapter(adapter);
        pane.addView(list);
        body.addView(pane, new LayoutParams(0, -1, 1));
        LayoutParams middle = new LayoutParams(-1, 0, 1);
        middle.setMargins(0, ui.dp(8), 0, ui.dp(8));
        sheet.addView(body, middle);

        LinearLayout footer = ui.row();
        footer.addView(ui.action("取消", "取消", dialog::cancel), new LayoutParams(ui.dp(86), -2));
        confirm = ui.primary("应用筛选", () -> {
            if (!active()) return;
            dialog.dismiss();
            apply.accept(copy(draft));
        });
        footer.addView(confirm, new LayoutParams(0, -2, 1));
        sheet.addView(footer);
        ui.addTouchFeedback(sheet);
        dialog.setContentView(sheet);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setOnDismissListener(ignored -> {
            ui.handler.removeCallbacks(searchOptions);
            if (optionsJob != null) optionsJob.cancel(true);
            if (countJob != null) countJob.cancel(true);
        });
        Window window = dialog.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        int width = ui.getWindow().getDecorView().getWidth();
        window.setLayout(width > ui.dp(560) ? ui.dp(560) : -1, -2);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        dialog.show();
        switchField(field);
        updateCount();
    }

    private boolean active() {
        return dialog.isShowing() && profile.active() && !ui.isDestroyed() && !ui.isFinishing();
    }

    private void switchField(Field target) {
        field = target;
        for (Map.Entry<Field, Button> entry : tabs.entrySet()) {
            boolean current = entry.getKey() == field;
            Button tab = entry.getValue();
            tab.setSelected(current);
            tab.setTextColor(current ? GOLD : INK);
            tab.setBackground(ui.shape(current ? SELECTED_SURFACE : Color.TRANSPARENT, 10));
        }
        counts = null;
        search.setHint("搜索" + field.title);
        if (search.length() != 0) search.setText("");
        scheduleOptions(0);
        updateButtons();
    }

    private void updateButtons() {
        for (Map.Entry<Field, Button> entry : tabs.entrySet()) {
            Field f = entry.getKey();
            Set<String> values = draft.get(f);
            entry.getValue().setText(values == null ? f.title : f.title + " " + values.size());
        }
        reset.setEnabled(!draft.isEmpty());
        reset.setAlpha(reset.isEnabled() ? 1f : 0.45f);
        clear.setEnabled(draft.containsKey(field));
        clear.setAlpha(clear.isEnabled() ? 1f : 0.45f);
        adapter.notifyDataSetChanged();
    }

    private void toggle(String value) {
        Set<String> values = draft.computeIfAbsent(field, ignored -> new LinkedHashSet<>());
        if (!values.add(value)) values.remove(value);
        if (values.isEmpty()) draft.remove(field);
        // Counts in this pane ignore its own field, so toggling never reorders the list.
        updateCount();
    }

    private void updateCount() {
        updateButtons();
        confirm.setText("正在统计…");
        confirm.setEnabled(false);
        int request = ++countRequest;
        if (countJob != null) countJob.cancel(true);
        Map<Field, Set<String>> filters = copy(draft);
        countJob = ui.worker.submit(() -> {
            int total = index.find(query, filters).size();
            ui.handler.post(() -> {
                if (request != countRequest || !active()) return;
                confirm.setText("应用筛选 · " + total + " 个录音");
                if (android.os.Build.VERSION.SDK_INT >= 30) confirm.setStateDescription(total + " 个录音");
                confirm.setEnabled(true);
            });
        });
    }

    private void scheduleOptions(int delay) {
        ++optionsRequest;
        ui.handler.removeCallbacks(searchOptions);
        if (optionsJob != null) optionsJob.cancel(true);
        empty.setText("正在查找…");
        adapter.rows = Collections.emptyList();
        adapter.notifyDataSetChanged();
        ui.handler.postDelayed(searchOptions, delay);
    }

    private void loadOptions() {
        if (!active()) return;
        int request = optionsRequest;
        Field target = field;
        String needle = search.getText().toString().trim();
        Map<Field, Set<String>> filters = copy(draft);
        Map<String, Integer> cached = counts;
        optionsJob = ui.worker.submit(() -> {
            Map<String, Integer> options = cached != null ? cached : index.options(target, query, filters);
            String[] terms = LocalLibrary.normalizeSearchText(needle).split("\\s+");
            List<Map.Entry<String, Integer>> visible = new ArrayList<>();
            Set<String> selected = filters.get(target);
            List<Map.Entry<String, Integer>> pinned = new ArrayList<>();
            for (Map.Entry<String, Integer> option : options.entrySet()) {
                if (Thread.currentThread().isInterrupted()) return;
                if (!needle.isEmpty()) {
                    String name = ClassicalGuide.normalized(LocalLibrary.searchLabel(option.getKey()));
                    if (!ClassicalGuide.matches(name, terms)) continue;
                }
                if (selected != null && selected.contains(option.getKey())) pinned.add(option);
                else visible.add(option);
            }
            if (!pinned.isEmpty()) visible.addAll(0, pinned);
            ui.handler.post(() -> {
                if (request != optionsRequest || !active()) return;
                counts = options;
                empty.setText(needle.isEmpty() ? "没有可选项，请调整其他条件" : "未找到匹配的选项");
                adapter.rows = visible;
                adapter.notifyDataSetChanged();
                list.setSelection(0);
            });
        });
    }

    private final class Options extends BaseAdapter {
        List<Map.Entry<String, Integer>> rows = Collections.emptyList();
        @Override public int getCount() { return rows.size(); }
        @Override public Map.Entry<String, Integer> getItem(int position) { return rows.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            LinearLayout row = (LinearLayout) recycled;
            if (row == null) {
                row = ui.row();
                CheckBox option = new CheckBox(ui);
                option.setTextSize(14);
                option.setMaxLines(3);
                option.setEllipsize(TextUtils.TruncateAt.END);
                option.setMinHeight(ui.dp(48));
                option.setPadding(ui.dp(4), ui.dp(5), ui.dp(4), ui.dp(5));
                row.addView(option, new LayoutParams(0, -2, 1));
                TextView number = ui.single("", 12, MUTED, false);
                number.setPadding(0, 0, ui.dp(10), 0);
                row.addView(number);
                row.setOnClickListener(v -> option.performClick());
                row.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            }
            Map.Entry<String, Integer> item = getItem(position);
            String value = item.getKey();
            boolean selected = draft.containsKey(field) && draft.get(field).contains(value);
            CheckBox option = (CheckBox) row.getChildAt(0);
            option.setText(value);
            option.setContentDescription("选择" + value);
            option.setChecked(selected);
            option.setButtonTintList(ColorStateList.valueOf(selected ? GOLD : MUTED));
            option.setTextColor(selected ? GOLD : INK);
            option.setOnClickListener(v -> toggle(value));
            ((TextView) row.getChildAt(1)).setText(item.getValue().toString());
            return row;
        }
    }
}
