package com.tidalgui.player;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.audiofx.Equalizer;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 10-Band Parametric Equalizer (PEQ) backed by Android's native DSP {@link Equalizer}
 * attached to ExoPlayer's audio session, with bidirectional cloud profile sync.
 */
final class AudioPeq {

    private static final String PREFS = "audio_peq_v1";
    static final int[] FREQS = {31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000};

    static final class Preset {
        final String id;
        final String name;
        final String desc;
        final float preampDb;
        final float[] gains;

        Preset(String id, String name, String desc, float preampDb, float[] gains) {
            this.id = id;
            this.name = name;
            this.desc = desc;
            this.preampDb = preampDb;
            this.gains = gains;
        }
    }

    static final Preset[] BUILTIN_PRESETS = new Preset[]{
            new Preset("flat", "原音直通 (Flat)", "零染色直出，参考监听", 0f,
                    new float[]{0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f}),
            new Preset("harman_iem", "Harman 2019 入耳 (IEM)", "极低频下潜 + 3kHz 自然人声", -3.0f,
                    new float[]{2.8f, 2.2f, 0.8f, -0.5f, -0.4f, 0.5f, 1.8f, 2.2f, 0.5f, -0.8f}),
            new Preset("harman_oe", "Harman 头戴发烧 (Over-Ear)", "宽厚低频骨架 + 空气感延伸", -2.5f,
                    new float[]{2.5f, 2.0f, 0.5f, -0.6f, 0f, 0.6f, 1.4f, 1.2f, 0.8f, 0.5f}),
            new Preset("classical_hall", "古典音乐厅 (Symphony)", "大提琴厚度与弦乐高频泛音", -2.0f,
                    new float[]{1.5f, 1.2f, 0.4f, -0.3f, 0f, 0.4f, 0.8f, 1.4f, 2.0f, 1.8f}),
            new Preset("vocal_warm", "人声温润 (Vocal Warmth)", "中频密度增强，柔化齿音", -2.0f,
                    new float[]{0.5f, 1.0f, 1.4f, 1.2f, 0.8f, 1.5f, 1.8f, -1.0f, -1.2f, 0.4f}),
            new Preset("bass_punch", "低频氛围 (Deep Bass)", "31-125Hz 弹性低频增强", -4.0f,
                    new float[]{4.0f, 3.5f, 2.0f, 0.4f, -0.5f, 0f, 0.6f, 1.0f, 0.8f, 0.5f}),
            new Preset("shanling_m7", "山灵 M7 润泽微调", "润泽模拟味，柔和耐听", -1.5f,
                    new float[]{1.2f, 1.5f, 0.8f, 0.4f, 0.2f, 0.6f, 0.5f, -0.6f, 0.4f, 1.0f}),
    };

    private static final Object LOCK = new Object();
    private static Equalizer dsp;
    private static int activeSessionId = 0;

    private AudioPeq() {}

    static boolean isEnabled(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("enabled", false);
    }

    static String presetId(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("preset_id", "flat");
    }

    static float preampDb(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).getFloat("preamp_db", 0f);
    }

    static float[] gains(Context ctx) {
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        float[] out = new float[FREQS.length];
        for (int i = 0; i < FREQS.length; i++) {
            out[i] = sp.getFloat("g_" + i, 0f);
        }
        return out;
    }

    static void saveLocal(Context ctx, boolean enabled, String presetId, float preampDb, float[] gains) {
        SharedPreferences.Editor ed = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        ed.putBoolean("enabled", enabled);
        ed.putString("preset_id", presetId == null || presetId.isEmpty() ? "custom" : presetId);
        ed.putFloat("preamp_db", Math.max(-12f, Math.min(6f, preampDb)));
        for (int i = 0; i < FREQS.length; i++) {
            float g = (gains != null && i < gains.length) ? gains[i] : 0f;
            ed.putFloat("g_" + i, Math.max(-12f, Math.min(12f, g)));
        }
        ed.apply();
        applyCurrent(ctx);
    }

    static String shortLabel(Context ctx) {
        if (DirectOutput.shouldBypassDsp(ctx)) return "直通";
        if (!isEnabled(ctx)) return "EQ";
        String id = presetId(ctx);
        for (Preset p : BUILTIN_PRESETS) {
            if (p.id.equals(id)) {
                int paren = p.name.indexOf('(');
                String shortName = (paren > 0 ? p.name.substring(0, paren) : p.name).trim();
                return "EQ·" + (shortName.length() > 4 ? shortName.substring(0, 4) : shortName);
            }
        }
        return "EQ·开";
    }

    static void attachSession(Context ctx, int audioSessionId) {
        if (ctx == null || audioSessionId <= 0) return;
        boolean bypass = DirectOutput.shouldBypassDsp(ctx);
        synchronized (LOCK) {
            if (dsp != null && (activeSessionId != audioSessionId || bypass)) {
                try {
                    dsp.release();
                } catch (Throwable ignored) {}
                dsp = null;
            }
            activeSessionId = audioSessionId;
            if (!bypass && dsp == null && isEnabled(ctx)) {
                try {
                    dsp = new Equalizer(0, audioSessionId);
                } catch (Throwable ignored) {
                    dsp = null;
                }
            }
        }
        applyCurrent(ctx);
    }

    static void applyCurrent(Context ctx) {
        if (ctx == null) return;
        boolean bypass = DirectOutput.shouldBypassDsp(ctx);
        boolean enabled = !bypass && isEnabled(ctx);
        float preamp = preampDb(ctx);
        float[] g = gains(ctx);
        synchronized (LOCK) {
            if (!enabled) {
                if (dsp != null) {
                    try {
                        dsp.setEnabled(false);
                    } catch (Throwable ignored) {}
                    if (bypass) {
                        // Release session effect completely so AudioFlinger allows Bit-Perfect output.
                        try {
                            dsp.release();
                        } catch (Throwable ignored) {}
                        dsp = null;
                    }
                }
                return;
            }
            if (dsp == null && activeSessionId > 0) {
                try {
                    dsp = new Equalizer(0, activeSessionId);
                } catch (Throwable ignored) {
                    dsp = null;
                }
            }
            if (dsp == null) return;
            try {
                short bands = dsp.getNumberOfBands();
                short[] range = dsp.getBandLevelRange();
                short minMb = range != null && range.length >= 2 ? range[0] : -1200;
                short maxMb = range != null && range.length >= 2 ? range[1] : 1200;
                for (short b = 0; b < bands; b++) {
                    double hz = dsp.getCenterFreq(b) / 1000.0;
                    double interpDb = interpolateGainDb(hz, g) + preamp * 0.5;
                    int mb = (int) Math.round(interpDb * 100.0);
                    short clamped = (short) Math.max(minMb, Math.min(maxMb, mb));
                    dsp.setBandLevel(b, clamped);
                }
                dsp.setEnabled(true);
            } catch (Throwable ignored) {}
        }
    }

    private static double interpolateGainDb(double hz, float[] gains) {
        if (hz <= FREQS[0]) return gains[0];
        if (hz >= FREQS[FREQS.length - 1]) return gains[FREQS.length - 1];
        double logHz = Math.log(hz);
        for (int i = 0; i < FREQS.length - 1; i++) {
            if (hz >= FREQS[i] && hz <= FREQS[i + 1]) {
                double l0 = Math.log(FREQS[i]);
                double l1 = Math.log(FREQS[i + 1]);
                double t = (l1 > l0) ? (logHz - l0) / (l1 - l0) : 0.0;
                return gains[i] * (1.0 - t) + gains[i + 1] * t;
            }
        }
        return 0.0;
    }

    static void release() {
        synchronized (LOCK) {
            if (dsp != null) {
                try {
                    dsp.release();
                } catch (Throwable ignored) {}
                dsp = null;
            }
            activeSessionId = 0;
        }
    }

    static void showDialog(MainActivity ui) {
        Context appCtx = ui.getApplicationContext();
        final boolean[] enabled = {isEnabled(appCtx)};
        final String[] pid = {presetId(appCtx)};
        final float[] preamp = {preampDb(appCtx)};
        final float[] g = gains(appCtx);

        ScrollView scroll = new ScrollView(ui);
        LinearLayout root = new LinearLayout(ui);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = ui.dp(16);
        root.setPadding(pad, ui.dp(10), pad, ui.dp(8));
        scroll.addView(root);

        if (DirectOutput.shouldBypassDsp(appCtx)) {
            TextView bypassBanner = new TextView(ui);
            bypassBanner.setText("⚡ 当前已开启 USB DAC 源码直通，PEQ 自动旁路以确保零重采样；关闭直通后自动恢复。");
            bypassBanner.setTextSize(12);
            bypassBanner.setTextColor(ListeningRoomColors.GOLD);
            bypassBanner.setPadding(0, 0, 0, ui.dp(8));
            root.addView(bypassBanner);
        }

        CheckBox enableCb = new CheckBox(ui);
        enableCb.setText("启用 10 段参数均衡器 (DSP 硬件级)");
        enableCb.setChecked(enabled[0]);
        root.addView(enableCb);

        TextView presetInfo = new TextView(ui);
        presetInfo.setTextSize(12);
        presetInfo.setPadding(0, ui.dp(4), 0, ui.dp(8));
        root.addView(presetInfo);

        List<SeekBar> bandBars = new ArrayList<>();
        List<TextView> bandVals = new ArrayList<>();

        TextView preampLbl = new TextView(ui);
        preampLbl.setTextSize(12);
        SeekBar preampBar = new SeekBar(ui);
        preampBar.setMax(36); // -12.0 to +6.0 in 0.5 steps
        root.addView(preampLbl);
        root.addView(preampBar);

        Runnable refreshUi = () -> {
            enableCb.setChecked(enabled[0]);
            String pName = "自定义曲线";
            for (Preset p : BUILTIN_PRESETS) {
                if (p.id.equals(pid[0])) {
                    pName = p.name + " · " + p.desc;
                    break;
                }
            }
            presetInfo.setText("当前预设：" + pName);
            preampLbl.setText(String.format(Locale.US, "前置增益 Preamp：%+.1f dB", preamp[0]));
            preampBar.setProgress(Math.round((preamp[0] + 12f) * 2f));
            for (int i = 0; i < FREQS.length && i < bandBars.size(); i++) {
                bandBars.get(i).setProgress(Math.round((g[i] + 12f) * 2f));
                bandVals.get(i).setText(String.format(Locale.US, "%+.1f dB", g[i]));
            }
        };

        enableCb.setOnCheckedChangeListener((b, chk) -> {
            enabled[0] = chk;
            saveLocal(appCtx, enabled[0], pid[0], preamp[0], g);
        });
        preampBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (!fromUser) return;
                preamp[0] = (progress / 2f) - 12f;
                preampLbl.setText(String.format(Locale.US, "前置增益 Preamp：%+.1f dB", preamp[0]));
                saveLocal(appCtx, enabled[0], pid[0], preamp[0], g);
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });

        // Preset picker button
        android.widget.Button pickPresetBtn = new android.widget.Button(ui);
        pickPresetBtn.setText("切换发烧耳机/听音预设 ▾");
        pickPresetBtn.setOnClickListener(v -> {
            String[] names = new String[BUILTIN_PRESETS.length];
            for (int i = 0; i < BUILTIN_PRESETS.length; i++) {
                names[i] = BUILTIN_PRESETS[i].name + " — " + BUILTIN_PRESETS[i].desc;
            }
            new AlertDialog.Builder(ui)
                    .setTitle("选择 PEQ 耳机曲线预设")
                    .setItems(names, (d, idx) -> {
                        Preset p = BUILTIN_PRESETS[idx];
                        pid[0] = p.id;
                        preamp[0] = p.preampDb;
                        System.arraycopy(p.gains, 0, g, 0, FREQS.length);
                        enabled[0] = !p.id.equals("flat");
                        saveLocal(appCtx, enabled[0], pid[0], preamp[0], g);
                        refreshUi.run();
                    })
                    .show();
        });
        root.addView(pickPresetBtn);

        for (int i = 0; i < FREQS.length; i++) {
            final int bandIdx = i;
            LinearLayout row = new LinearLayout(ui);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(0, ui.dp(3), 0, ui.dp(3));

            TextView fLbl = new TextView(ui);
            fLbl.setText(FREQS[i] >= 1000 ? (FREQS[i] / 1000) + "kHz" : FREQS[i] + "Hz");
            fLbl.setTextSize(12);
            fLbl.setWidth(ui.dp(48));

            SeekBar bar = new SeekBar(ui);
            bar.setMax(48); // -12.0 to +12.0 in 0.5 steps
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);

            TextView vLbl = new TextView(ui);
            vLbl.setTextSize(12);
            vLbl.setWidth(ui.dp(60));
            vLbl.setGravity(android.view.Gravity.END);

            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                    if (!fromUser) return;
                    g[bandIdx] = (progress / 2f) - 12f;
                    pid[0] = "custom";
                    enabled[0] = true;
                    enableCb.setChecked(true);
                    vLbl.setText(String.format(Locale.US, "%+.1f dB", g[bandIdx]));
                    saveLocal(appCtx, enabled[0], pid[0], preamp[0], g);
                }
                @Override public void onStartTrackingTouch(SeekBar s) {}
                @Override public void onStopTrackingTouch(SeekBar s) {}
            });

            bandBars.add(bar);
            bandVals.add(vLbl);
            row.addView(fLbl);
            row.addView(bar, lp);
            row.addView(vLbl);
            root.addView(row);
        }
        refreshUi.run();

        new AlertDialog.Builder(ui)
                .setTitle("🎛️ 10 段参数均衡器 (PEQ)")
                .setView(scroll)
                .setPositiveButton("同步至云端", (d, w) -> {
                    saveLocal(appCtx, enabled[0], pid[0], preamp[0], g);
                    pushToCloudAsync(ui, enabled[0], pid[0], preamp[0], g);
                })
                .setNeutralButton("拉取云端配置", (d, w) -> pullFromCloudAsync(ui))
                .setNegativeButton("关闭", (d, w) -> ui.render())
                .show();
    }

    static void pushToCloudAsync(MainActivity ui, boolean enabled, String presetId, float preampDb, float[] gains) {
        if (!MediaServerClient.isLoggedIn(ui)) {
            ui.toast("本地 PEQ 已生效（登录云端后可跨端同步）");
            ui.render();
            return;
        }
        Context appCtx = ui.getApplicationContext();
        ui.worker.submit(() -> {
            try {
                JSONArray gArr = new JSONArray();
                for (float v : gains) gArr.put(Math.round(v * 10.0) / 10.0);
                JSONObject req = new JSONObject()
                        .put("op", "peq")
                        .put("action", "save")
                        .put("enabled", enabled)
                        .put("presetId", presetId)
                        .put("preampDb", Math.round(preampDb * 10.0) / 10.0)
                        .put("gains", gArr);
                MediaServerClient.postControl(appCtx, req);
                ui.runOnUiThread(() -> {
                    if (!ui.isDestroyed()) {
                        ui.toast("PEQ 配置已同步至云端（Web 端立即可见）");
                        ui.render();
                    }
                });
            } catch (Exception err) {
                ui.runOnUiThread(() -> {
                    if (!ui.isDestroyed()) ui.toast("云端同步 PEQ 失败：" + err.getMessage());
                });
            }
        });
    }

    static void pullFromCloudAsync(MainActivity ui) {
        if (!MediaServerClient.isLoggedIn(ui)) {
            ui.toast("请先登录云端曲库");
            return;
        }
        Context appCtx = ui.getApplicationContext();
        ui.worker.submit(() -> {
            try {
                JSONObject res = MediaServerClient.postControl(appCtx, new JSONObject().put("op", "peq").put("action", "get"));
                JSONObject prof = res.optJSONObject("profile");
                if (prof == null) return;
                boolean en = prof.optBoolean("enabled", false);
                String pid = prof.optString("presetId", "flat");
                float pre = (float) prof.optDouble("preampDb", 0.0);
                float[] g = new float[FREQS.length];
                JSONArray bands = prof.optJSONArray("bands");
                if (bands != null) {
                    for (int i = 0; i < Math.min(FREQS.length, bands.length()); i++) {
                        JSONObject b = bands.optJSONObject(i);
                        g[i] = b != null ? (float) b.optDouble("gainDb", 0.0) : 0f;
                    }
                }
                saveLocal(appCtx, en, pid, pre, g);
                ui.runOnUiThread(() -> {
                    if (!ui.isDestroyed()) {
                        ui.toast("已从云端应用 PEQ 配置：" + shortLabel(appCtx));
                        ui.render();
                    }
                });
            } catch (Exception err) {
                ui.runOnUiThread(() -> {
                    if (!ui.isDestroyed()) ui.toast("拉取云端 PEQ 失败：" + err.getMessage());
                });
            }
        });
    }
}
