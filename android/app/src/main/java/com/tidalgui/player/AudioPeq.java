package com.tidalgui.player;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.audiofx.Equalizer;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 10-Band Parametric Equalizer (PEQ) backed by Android's native DSP {@link Equalizer}
 * attached to ExoPlayer's audio session, with headphone/genre presets, AI Smart EQ mode,
 * and bidirectional cloud profile sync.
 */
final class AudioPeq {

    private static final String PREFS = "audio_peq_v1";
    private static final String KEY_PARAMETRIC_BANDS = "parametric_bands_json";
    private static final String KEY_REPLAYGAIN_MODE = "replaygain_mode";
    static final int[] FREQS = {31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000};

    static final int RG_OFF = 0;
    static final int RG_TRACK = 1;
    static final int RG_ALBUM = 2;

    static final class AutoEqImport {
        final float preampDb;
        final List<PeqAudioProcessor.Band> bands;

        AutoEqImport(float preampDb, List<PeqAudioProcessor.Band> bands) {
            this.preampDb = preampDb;
            this.bands = bands;
        }
    }

    private static final java.util.regex.Pattern AUTOEQ_PREAMP_RE =
            java.util.regex.Pattern.compile("(?i)preamp\\s*:\\s*([+-]?\\d+(?:\\.\\d+)?)\\s*db");
    private static final java.util.regex.Pattern AUTOEQ_FILTER_RE =
            java.util.regex.Pattern.compile(
                    "(?i)filter\\s+\\d+\\s*:\\s*(on|off)\\s+(pk|lsc|hsc|lsq|hsq|ls|hs|lpq|hpq|lp|hp)\\s+fc\\s+(\\d+(?:\\.\\d+)?)\\s*hz(?:\\s+gain\\s+([+-]?\\d+(?:\\.\\d+)?)\\s*db)?(?:\\s+q\\s+(\\d+(?:\\.\\d+)?))?");

    static final String CAT_OVER_EAR = "over-ear";
    static final String CAT_IEM = "iem";
    static final String CAT_BASIC = "basic";

    static final class Preset {
        final String id;
        final String category;
        final String name;
        final String shortChip;
        final String desc;
        final float preampDb;
        final float[] gains;

        Preset(String id, String category, String name, String shortChip, String desc, float preampDb, float[] gains) {
            this.id = id;
            this.category = category;
            this.name = name;
            this.shortChip = shortChip;
            this.desc = desc;
            this.preampDb = preampDb;
            this.gains = gains;
        }
    }

    static final class AiTuneResult {
        final String style;
        final String reason;
        final float preampDb;
        final float[] gains;
        final boolean fromAi;

        AiTuneResult(String style, String reason, float preampDb, float[] gains, boolean fromAi) {
            this.style = style;
            this.reason = reason;
            this.preampDb = preampDb;
            this.gains = gains;
            this.fromAi = fromAi;
        }
    }

    static final Preset[] BUILTIN_PRESETS = new Preset[]{
            // Featured Over-Ear Headphones (HD 490 Pro & Flagships)
            new Preset("autoeq_hd490_producer", CAT_OVER_EAR, "Sennheiser HD 490 Pro (制作人耳罩)", "HD490 制作人",
                    "绒布耳罩校准：补齐 31Hz 极低频，清理 250Hz 暖糊，打开 2k-8kHz 空气感与细节", -3.2f,
                    new float[]{3.2f, 1.8f, -0.6f, -1.6f, -0.4f, 0.4f, 1.4f, 1.0f, 1.8f, 1.4f}),
            new Preset("autoeq_hd490_mixing", CAT_OVER_EAR, "Sennheiser HD 490 Pro (混音耳罩)", "HD490 混音",
                    "织物耳罩校准：补足 31-62Hz 低频厚度与下潜，柔化 4-8kHz 监听锋芒，久听不累", -4.8f,
                    new float[]{4.8f, 3.2f, 0.8f, -0.4f, 0.0f, 0.3f, 0.6f, -1.2f, -0.8f, 0.6f}),
            new Preset("autoeq_hd600", CAT_OVER_EAR, "Sennheiser HD 600", "HD600",
                    "AutoEQ Harman：补齐 31-62Hz 极低频滚降，收敛 3.5kHz 微亮，保留经典中频质感", -5.5f,
                    new float[]{5.5f, 3.8f, 0.6f, -1.2f, -0.4f, -0.2f, 0.4f, -1.6f, 0.8f, 1.4f}),
            new Preset("autoeq_hd650", CAT_OVER_EAR, "Sennheiser HD 650 / 6XX", "HD650",
                    "AutoEQ Harman：提升极低频下潜，清理 200Hz 暖糊并轻提极高频通透度", -5.8f,
                    new float[]{5.8f, 3.6f, 0.2f, -1.8f, -0.6f, 0.0f, 0.8f, 0.2f, 1.6f, 2.4f}),
            new Preset("autoeq_hd800s", CAT_OVER_EAR, "Sennheiser HD 800S", "HD800S",
                    "AutoEQ Harman：补强次低频与中频肉感，精准驯服 6kHz 高频峰，声场依旧宏大", -5.2f,
                    new float[]{5.2f, 3.4f, 0.8f, -0.6f, 0.2f, 0.6f, 2.2f, -1.4f, -2.6f, 0.6f}),
            new Preset("autoeq_sundara", CAT_OVER_EAR, "HiFiMAN Sundara", "Sundara",
                    "AutoEQ Harman：平板低频下潜延伸 + 填平 2kHz 凹陷，平滑 8kHz 齿音", -4.6f,
                    new float[]{4.5f, 2.6f, 0.5f, -0.4f, -0.2f, 0.3f, 2.4f, 0.2f, -1.8f, 0.4f}),
            new Preset("autoeq_arya", CAT_OVER_EAR, "HiFiMAN Arya Organic / Stealth", "Arya",
                    "AutoEQ Harman：加强极低频气势，略微柔化 4-8kHz 明亮度，古典编制极佳", -3.8f,
                    new float[]{3.8f, 2.2f, 0.4f, -0.5f, 0.2f, 0.8f, 1.6f, -1.2f, -1.6f, 0.5f}),
            new Preset("autoeq_dt1990", CAT_OVER_EAR, "Beyerdynamic DT 1990 Pro", "DT1990",
                    "AutoEQ Harman：大幅抚平 8kHz 拜亚高频刺峰，增强低频厚度与耐听度", -4.2f,
                    new float[]{4.0f, 2.0f, -0.4f, -1.4f, 0.0f, 0.8f, 1.6f, -1.2f, -4.8f, -1.0f}),
            new Preset("autoeq_utopia", CAT_OVER_EAR, "Focal Utopia", "Utopia",
                    "AutoEQ Harman：补齐 31-62Hz 极低频延伸并微调中高频顺滑度", -4.5f,
                    new float[]{4.5f, 2.5f, 0.2f, -0.6f, -0.2f, 0.4f, 1.2f, -0.8f, -1.0f, 0.6f}),
            new Preset("autoeq_xm5", CAT_OVER_EAR, "Sony WH-1000XM5", "XM5",
                    "AutoEQ Harman：大幅削减 125-250Hz 肥厚低频，拉回清晰通透人声与高频细节", -3.2f,
                    new float[]{0.4f, -1.8f, -4.2f, -4.6f, -1.4f, 0.8f, 2.4f, 3.0f, 1.8f, 1.2f}),

            // Featured IEMs (NiceHCK Rockies & Flagships)
            new Preset("autoeq_rockies", CAT_IEM, "NiceHCK Rockies (原道圈铁静)", "Rockies",
                    "Rockies 5单元调校：增厚 125-500Hz 人声肉感，柔化静电 8-16kHz 微亮齿音，保留铍振膜下潜", -2.0f,
                    new float[]{0.6f, 0.2f, 0.8f, 1.2f, 0.8f, 0.4f, -0.4f, -0.8f, -1.8f, -1.2f}),
            new Preset("autoeq_rockies_vocal", CAT_IEM, "NiceHCK Rockies (流行人声增强)", "Rockies 人声",
                    "Rockies 乐感微调：更饱满的中频人声密度与弹性低频，长听顺滑不刺激", -2.6f,
                    new float[]{1.6f, 1.0f, 1.2f, 1.4f, 1.0f, 1.2f, 0.6f, -1.2f, -2.0f, -0.6f}),
            new Preset("autoeq_ie600", CAT_IEM, "Sennheiser IE 600", "IE600",
                    "AutoEQ Harman IE：柔化 4-8kHz 金属微刺感，保留凌厉动态与深沉低频", -2.2f,
                    new float[]{0.8f, 0.4f, -0.6f, -0.8f, 0.4f, 1.2f, 1.4f, -1.8f, -2.4f, 0.4f}),
            new Preset("autoeq_ier_m9", CAT_IEM, "Sony IER-M9", "IER-M9",
                    "AutoEQ Harman IE：轻提 2-4kHz 人声明亮度与极高频空气感，保留温润监听底色", -3.0f,
                    new float[]{1.8f, 0.6f, -0.8f, -1.2f, -0.4f, 0.6f, 2.4f, 2.6f, 1.2f, 1.8f}),
            new Preset("autoeq_blessing3", CAT_IEM, "水月雨 Blessing 3", "Blessing3",
                    "AutoEQ Harman IE：补厚低频下潜与 125-250Hz 温暖感，平衡中高频能量", -3.5f,
                    new float[]{3.4f, 2.2f, 1.2f, 0.4f, -0.2f, 0.0f, -0.6f, -0.8f, 0.6f, 0.4f}),
            new Preset("autoeq_airpods_pro2", CAT_IEM, "Apple AirPods Pro 2", "AirPods2",
                    "AutoEQ Harman IE：收紧中低频并适度增强 4-8kHz 细节解析力", -2.5f,
                    new float[]{0.8f, -0.4f, -1.4f, -1.2f, -0.2f, 0.8f, 1.4f, 2.2f, 1.8f, 1.0f}),

            // Common Genre & Listening Presets
            new Preset("flat", CAT_BASIC, "原音直通 (Flat)", "直通",
                    "零染色直出，适合参考级监听与母带试听", 0f,
                    new float[]{0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f}),
            new Preset("pop", CAT_BASIC, "流行均衡 (Pop)", "流行",
                    "清脆人声与弹性低频节奏，抓耳耐听", -2.5f,
                    new float[]{1.8f, 2.2f, 1.0f, -0.4f, -0.2f, 0.8f, 1.8f, 1.6f, 1.2f, 0.8f}),
            new Preset("rock", CAT_BASIC, "摇滚现场 (Rock)", "摇滚",
                    "鼓点冲击力 + 吉他临场感，适当清理中低频浑浊", -3.5f,
                    new float[]{3.2f, 2.6f, 0.8f, -1.2f, -0.8f, 0.6f, 1.8f, 2.6f, 2.2f, 1.4f}),
            new Preset("jazz", CAT_BASIC, "爵士酒廊 (Jazz)", "爵士",
                    "温润贝斯线条、醇厚萨克斯与细腻镲片空气感", -2.2f,
                    new float[]{1.4f, 1.8f, 1.2f, 0.6f, 0.2f, 0.8f, 1.2f, 0.6f, 1.4f, 1.6f}),
            new Preset("classical_hall", CAT_BASIC, "古典音乐厅 (Classical)", "古典",
                    "大提琴/低音提琴厚度与小提琴高频空气泛音", -2.0f,
                    new float[]{1.5f, 1.2f, 0.4f, -0.3f, 0f, 0.4f, 0.8f, 1.4f, 2.0f, 1.8f}),
            new Preset("vocal_warm", CAT_BASIC, "人声温润 (Vocal)", "人声",
                    "中频密度增强，适度柔化 4-8kHz 齿音", -2.0f,
                    new float[]{0.5f, 1.0f, 1.4f, 1.2f, 0.8f, 1.5f, 1.8f, -1.0f, -1.2f, 0.4f}),
            new Preset("electronic", CAT_BASIC, "电子舞曲 (Electronic)", "电子",
                    "强力极低频下潜与通透高频瞬态能量", -4.2f,
                    new float[]{4.2f, 3.6f, 1.4f, -0.8f, -0.6f, 0.2f, 1.2f, 2.0f, 2.4f, 1.8f}),
            new Preset("acoustic", CAT_BASIC, "民谣原声 (Acoustic)", "民谣",
                    "突出木吉他拨弦质感与自然人声呼吸感", -2.0f,
                    new float[]{0.8f, 1.0f, 0.8f, 0.4f, 0.6f, 1.0f, 1.4f, 1.2f, 1.8f, 1.2f}),
            new Preset("bass_punch", CAT_BASIC, "低频氛围 (Deep Bass)", "低频",
                    "31-125Hz 弹性低频增强，氛围浓郁", -4.0f,
                    new float[]{4.0f, 3.5f, 2.0f, 0.4f, -0.5f, 0f, 0.6f, 1.0f, 0.8f, 0.5f}),
            new Preset("late_night", CAT_BASIC, "深夜柔听 (Late Night)", "深夜",
                    "小音量等响度补偿，柔化高频不累耳", -2.2f,
                    new float[]{2.2f, 1.8f, 0.8f, 0.2f, 0.0f, 0.4f, 0.2f, -1.2f, -1.6f, -1.0f}),
            new Preset("harman_iem", CAT_BASIC, "Harman 2019 入耳 (IEM)", "Harman IE",
                    "适度极低频下潜与 3kHz 人声自然聚焦", -3.0f,
                    new float[]{2.8f, 2.2f, 0.8f, -0.5f, -0.4f, 0.5f, 1.8f, 2.2f, 0.5f, -0.8f}),
            new Preset("harman_oe", CAT_BASIC, "Harman 头戴发烧 (Over-Ear)", "Harman OE",
                    "宽厚低频骨架 + 清澈空气感延伸", -2.5f,
                    new float[]{2.5f, 2.0f, 0.5f, -0.6f, 0f, 0.6f, 1.4f, 1.2f, 0.8f, 0.5f}),
            new Preset("shanling_m7", CAT_BASIC, "山灵 M7 润泽微调", "山灵M7",
                    "模拟 AKM/ESS 润泽模拟味，柔和耐听不刺耳", -1.5f,
                    new float[]{1.2f, 1.5f, 0.8f, 0.4f, 0.2f, 0.6f, 0.5f, -0.6f, 0.4f, 1.0f}),
    };

    private static final String[] QUICK_CHIP_IDS = {
            "autoeq_hd490_producer",
            "autoeq_hd490_mixing",
            "autoeq_rockies",
            "autoeq_rockies_vocal",
    };

    private static final Object LOCK = new Object();
    private static volatile PeqAudioProcessor peqProcessor;
    private static volatile double activeRgDb = 0.0;
    private static volatile double activeRgPeak = 0.0;
    private static Equalizer dsp;
    private static int activeSessionId = 0;

    static void registerProcessor(PeqAudioProcessor processor, Context ctx) {
        peqProcessor = processor;
        if (ctx != null) applyCurrent(ctx);
    }

    static int replayGainMode(Context ctx) {
        if (ctx == null) return RG_OFF;
        int m = prefs(ctx).getInt(KEY_REPLAYGAIN_MODE, RG_OFF);
        return (m == RG_TRACK || m == RG_ALBUM) ? m : RG_OFF;
    }

    static void setReplayGainMode(Context ctx, int mode) {
        if (ctx == null) return;
        int clamped = (mode == RG_TRACK || mode == RG_ALBUM) ? mode : RG_OFF;
        prefs(ctx).edit().putInt(KEY_REPLAYGAIN_MODE, clamped).apply();
        PlaybackService svc = PlaybackService.activeInstance;
        applyReplayGainForTrack(ctx, svc != null ? svc.current() : null);
    }

    static String replayGainLabel(Context ctx) {
        int mode = replayGainMode(ctx);
        if (mode == RG_TRACK) return "单曲 (Track)";
        if (mode == RG_ALBUM) return "专辑 (Album)";
        return "关闭";
    }

    static String replayGainShortLabel(Context ctx) {
        int mode = replayGainMode(ctx);
        if (mode == RG_TRACK) return "RG单曲";
        if (mode == RG_ALBUM) return "RG专辑";
        return "关闭";
    }

    /** Extracts (gainDb, peak) for a track under the chosen ReplayGain mode. Pure helper for JVM tests. */
    static double[] resolveTrackReplayGain(TidalClient.Track track, int mode) {
        if (track == null || track.payload == null || mode == RG_OFF) return new double[]{0.0, 0.0};
        JSONObject p = track.payload;
        double trackGain = p.optDouble("rgTrackGain", Double.NaN);
        double trackPeak = p.optDouble("rgTrackPeak", Double.NaN);
        double albumGain = p.optDouble("rgAlbumGain", Double.NaN);
        double albumPeak = p.optDouble("rgAlbumPeak", Double.NaN);
        double gain;
        double peak;
        if (mode == RG_ALBUM) {
            if (Double.isFinite(albumGain)) {
                gain = albumGain;
                peak = Double.isFinite(albumPeak) ? albumPeak : (Double.isFinite(trackPeak) ? trackPeak : 0.0);
            } else if (Double.isFinite(trackGain)) {
                gain = trackGain;
                peak = Double.isFinite(trackPeak) ? trackPeak : 0.0;
            } else {
                return new double[]{0.0, 0.0};
            }
        } else {
            if (Double.isFinite(trackGain)) {
                gain = trackGain;
                peak = Double.isFinite(trackPeak) ? trackPeak : (Double.isFinite(albumPeak) ? albumPeak : 0.0);
            } else if (Double.isFinite(albumGain)) {
                gain = albumGain;
                peak = Double.isFinite(albumPeak) ? albumPeak : 0.0;
            } else {
                return new double[]{0.0, 0.0};
            }
        }
        return new double[]{gain, peak > 0.0 ? peak : 0.0};
    }

    /** Updates the 64-bit ReplayGain stage for the current track (auto-bypassed in Bit-Perfect mode). */
    static void applyReplayGainForTrack(Context ctx, TidalClient.Track track) {
        if (ctx == null) return;
        double[] rg = resolveTrackReplayGain(track, replayGainMode(ctx));
        activeRgDb = rg[0];
        activeRgPeak = rg[1];
        PeqAudioProcessor proc = peqProcessor;
        if (proc != null) {
            proc.updateReplayGain(activeRgDb, activeRgPeak, DirectOutput.shouldBypassDsp(ctx));
        }
    }

    /** Parses EqualizerAPO / AutoEQ .txt format into 1–20 parametric bands + anti-clipping preamp. */
    static AutoEqImport parseAutoEqTxt(String text) {
        if (text == null || text.trim().isEmpty()) return null;
        Double parsedPreamp = null;
        List<PeqAudioProcessor.Band> bands = new ArrayList<>();
        for (String line : text.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            java.util.regex.Matcher pm = AUTOEQ_PREAMP_RE.matcher(trimmed);
            if (pm.find()) {
                try {
                    double v = Double.parseDouble(pm.group(1));
                    if (Double.isFinite(v)) {
                        parsedPreamp = Math.round(Math.max(-18.0, Math.min(6.0, v)) * 10.0) / 10.0;
                    }
                } catch (NumberFormatException ignored) {}
                continue;
            }
            java.util.regex.Matcher fm = AUTOEQ_FILTER_RE.matcher(trimmed);
            if (fm.find()) {
                if (!"on".equalsIgnoreCase(fm.group(1))) continue;
                int ftype = PeqAudioProcessor.Band.parseType(fm.group(2), bands.size(), 10);
                double fc = 1000.0;
                double gain = 0.0;
                double q = 0.71;
                try { fc = Double.parseDouble(fm.group(3)); } catch (NumberFormatException ignored) {}
                if (fm.group(4) != null) {
                    try { gain = Double.parseDouble(fm.group(4)); } catch (NumberFormatException ignored) {}
                }
                if (fm.group(5) != null) {
                    try { q = Double.parseDouble(fm.group(5)); } catch (NumberFormatException ignored) {}
                }
                bands.add(new PeqAudioProcessor.Band(
                        ftype,
                        Math.round(fc * 10.0) / 10.0,
                        Math.round(q * 100.0) / 100.0,
                        Math.round(gain * 10.0) / 10.0));
                if (bands.size() >= PeqAudioProcessor.MAX_BANDS) break;
            }
        }
        if (bands.isEmpty()) return null;
        float safePreamp = PeqAudioProcessor.recommendedAutoPreampDb(bands);
        float finalPreamp = parsedPreamp != null ? Math.min(parsedPreamp.floatValue(), safePreamp) : safePreamp;
        return new AutoEqImport(finalPreamp, bands);
    }

    static JSONArray encodeBandsJson(List<PeqAudioProcessor.Band> bands) {
        JSONArray arr = new JSONArray();
        if (bands == null) return arr;
        for (PeqAudioProcessor.Band b : bands) {
            if (b == null) continue;
            try {
                arr.put(new JSONObject()
                        .put("type", PeqAudioProcessor.Band.typeName(b.type))
                        .put("freq", Math.round(b.freq * 10.0) / 10.0)
                        .put("gainDb", Math.round(b.gainDb * 10.0) / 10.0)
                        .put("q", Math.round(b.q * 100.0) / 100.0));
            } catch (Exception ignored) {}
        }
        return arr;
    }

    static List<PeqAudioProcessor.Band> decodeBandsJson(JSONArray arr) {
        if (arr == null || arr.length() == 0) return null;
        int count = Math.min(PeqAudioProcessor.MAX_BANDS, arr.length());
        List<PeqAudioProcessor.Band> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            JSONObject b = arr.optJSONObject(i);
            if (b == null) continue;
            double defaultFreq = i < FREQS.length ? FREQS[i] : 1000.0;
            double freq = b.optDouble("freq", defaultFreq);
            double gainDb = b.has("gainDb") ? b.optDouble("gainDb", 0.0) : b.optDouble("gain", 0.0);
            double q = b.optDouble("q", PeqAudioProcessor.DEFAULT_Q);
            int type = PeqAudioProcessor.Band.parseType(b.optString("type", ""), i, count);
            out.add(new PeqAudioProcessor.Band(type, freq, q, gainDb));
        }
        return out.isEmpty() ? null : out;
    }

    static boolean hasCustomParametricBands(Context ctx) {
        String raw = prefs(ctx).getString(KEY_PARAMETRIC_BANDS, "");
        return raw != null && !raw.isEmpty();
    }

    static List<PeqAudioProcessor.Band> parametricBands(Context ctx) {
        String raw = prefs(ctx).getString(KEY_PARAMETRIC_BANDS, "");
        if (raw != null && !raw.isEmpty()) {
            try {
                List<PeqAudioProcessor.Band> parsed = decodeBandsJson(new JSONArray(raw));
                if (parsed != null && !parsed.isEmpty()) return parsed;
            } catch (Exception ignored) {}
        }
        return PeqAudioProcessor.bandsFromFixedGains(gains(ctx));
    }

    private static final ExecutorService AI_WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "audio-peq-ai");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicLong AI_GEN = new AtomicLong(0);
    private static final Map<String, AiTuneResult> AI_CACHE = new LinkedHashMap<String, AiTuneResult>(48, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, AiTuneResult> eldest) {
            return size() > 40;
        }
    };

    private AudioPeq() {}

    static Preset findPreset(String id) {
        if (id == null || id.isEmpty()) return null;
        for (Preset p : BUILTIN_PRESETS) {
            if (p.id.equals(id)) return p;
        }
        return null;
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(ServerProfiles.key(PREFS), Context.MODE_PRIVATE);
    }

    static boolean isEnabled(Context ctx) {
        return prefs(ctx).getBoolean("enabled", false);
    }

    static boolean isAiMode(Context ctx) {
        return prefs(ctx).getBoolean("ai_mode", false);
    }

    static void setAiMode(Context ctx, boolean on) {
        prefs(ctx).edit().putBoolean("ai_mode", on).apply();
    }

    static String baseHeadphoneId(Context ctx) {
        String id = prefs(ctx).getString("ai_base_hp", "");
        if (!id.isEmpty()) return id;
        String cur = presetId(ctx);
        Preset p = findPreset(cur);
        if (p != null && (CAT_OVER_EAR.equals(p.category) || CAT_IEM.equals(p.category))) return cur;
        return "flat";
    }

    static void setBaseHeadphoneId(Context ctx, String id) {
        prefs(ctx).edit().putString("ai_base_hp", id == null ? "flat" : id).apply();
    }

    static String aiStyle(Context ctx) {
        return prefs(ctx).getString("ai_style", "");
    }

    static String aiReason(Context ctx) {
        return prefs(ctx).getString("ai_reason", "");
    }

    static String presetId(Context ctx) {
        return prefs(ctx).getString("preset_id", "flat");
    }

    static float preampDb(Context ctx) {
        return prefs(ctx).getFloat("preamp_db", 0f);
    }

    static float[] gains(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        float[] out = new float[FREQS.length];
        for (int i = 0; i < FREQS.length; i++) {
            out[i] = sp.getFloat("g_" + i, 0f);
        }
        return out;
    }

    static void saveLocal(Context ctx, boolean enabled, String presetId, float preampDb, float[] gains) {
        saveLocal(ctx, enabled, presetId, preampDb, gains, null, null, null);
    }

    static void saveLocal(Context ctx, boolean enabled, String presetId, float preampDb, float[] gains,
                          String aiStyle, String aiReason, String aiBaseHp) {
        SharedPreferences.Editor ed = prefs(ctx).edit();
        String cleanId = (presetId == null || presetId.isEmpty()) ? "custom" : presetId;
        ed.putBoolean("enabled", enabled);
        ed.putString("preset_id", cleanId);
        ed.putFloat("preamp_db", Math.max(-18f, Math.min(6f, preampDb)));
        ed.remove(KEY_PARAMETRIC_BANDS);
        for (int i = 0; i < FREQS.length; i++) {
            float g = (gains != null && i < gains.length) ? gains[i] : 0f;
            ed.putFloat("g_" + i, Math.max(-18f, Math.min(18f, g)));
        }
        Preset p = findPreset(cleanId);
        if (aiBaseHp != null && !aiBaseHp.isEmpty() && !"ai_smart".equals(aiBaseHp)) {
            ed.putString("ai_base_hp", aiBaseHp);
        } else if (p != null && (CAT_OVER_EAR.equals(p.category) || CAT_IEM.equals(p.category) || "flat".equals(p.id))) {
            ed.putString("ai_base_hp", p.id);
        }
        if (aiStyle != null) ed.putString("ai_style", aiStyle);
        if (aiReason != null) ed.putString("ai_reason", aiReason);
        ed.apply();
        applyCurrent(ctx);
    }

    static void saveParametricLocal(Context ctx, boolean enabled, String presetId, float preampDb,
                                    List<PeqAudioProcessor.Band> bands, String aiStyle, String aiReason, String aiBaseHp) {
        if (bands == null || bands.isEmpty()) {
            saveLocal(ctx, enabled, presetId, preampDb, new float[FREQS.length], aiStyle, aiReason, aiBaseHp);
            return;
        }
        SharedPreferences.Editor ed = prefs(ctx).edit();
        String cleanId = (presetId == null || presetId.isEmpty()) ? "custom_peq" : presetId;
        ed.putBoolean("enabled", enabled);
        ed.putString("preset_id", cleanId);
        ed.putFloat("preamp_db", Math.max(-18f, Math.min(6f, preampDb)));
        ed.putString(KEY_PARAMETRIC_BANDS, encodeBandsJson(bands).toString());
        for (int i = 0; i < FREQS.length; i++) {
            float g = i < bands.size() ? (float) bands.get(i).gainDb : 0f;
            ed.putFloat("g_" + i, Math.max(-18f, Math.min(18f, g)));
        }
        if (aiBaseHp != null && !aiBaseHp.isEmpty() && !"ai_smart".equals(aiBaseHp)) {
            ed.putString("ai_base_hp", aiBaseHp);
        }
        if (aiStyle != null) ed.putString("ai_style", aiStyle);
        if (aiReason != null) ed.putString("ai_reason", aiReason);
        ed.apply();
        applyCurrent(ctx);
    }

    static String shortLabel(Context ctx) {
        if (DirectOutput.shouldBypassDsp(ctx)) return "直通";
        if (!isEnabled(ctx)) {
            if (isAiMode(ctx)) return "AI待机";
            if (replayGainMode(ctx) != RG_OFF) return replayGainShortLabel(ctx);
            return "EQ";
        }
        String id = presetId(ctx);
        if ("ai_smart".equals(id) || isAiMode(ctx)) {
            String style = aiStyle(ctx).replaceFirst("(?i)^AI\\s*", "").trim();
            if (!style.isEmpty()) {
                return "AI·" + (style.length() > 3 ? style.substring(0, 3) : style);
            }
            return "AI智能";
        }
        if (hasCustomParametricBands(ctx)) {
            return "PEQ·" + parametricBands(ctx).size() + "段";
        }
        Preset p = findPreset(id);
        if (p != null) {
            return p.shortChip;
        }
        return "EQ·自定";
    }

    static void attachSession(Context ctx, int audioSessionId) {
        if (ctx == null || audioSessionId <= 0) return;
        synchronized (LOCK) {
            activeSessionId = audioSessionId;
            // Release any legacy AudioFlinger Equalizer effect so only our 64-bit PCM PeqAudioProcessor runs.
            if (dsp != null) {
                try { dsp.release(); } catch (Throwable ignored) {}
                dsp = null;
            }
        }
        applyCurrent(ctx);
    }

    static void applyCurrent(Context ctx) {
        if (ctx == null) return;
        boolean bypass = DirectOutput.shouldBypassDsp(ctx);
        boolean enabled = isEnabled(ctx);
        float preamp = preampDb(ctx);
        List<PeqAudioProcessor.Band> bands = parametricBands(ctx);
        PeqAudioProcessor proc = peqProcessor;
        if (proc != null) {
            proc.updateAll(bypass, enabled, preamp, bands, activeRgDb, activeRgPeak);
        }
        synchronized (LOCK) {
            if (dsp != null) {
                try { dsp.setEnabled(false); dsp.release(); } catch (Throwable ignored) {}
                dsp = null;
            }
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
        peqProcessor = null;
        synchronized (LOCK) {
            if (dsp != null) {
                try { dsp.release(); } catch (Throwable ignored) {}
                dsp = null;
            }
            activeSessionId = 0;
        }
    }

    // -------------------------------------------------------------------------
    // AI Smart EQ Engine (Instant Acoustic Blend + Async LLM Refinement)
    // -------------------------------------------------------------------------

    static AiTuneResult computeAcousticBlend(String baseHpId, String title, String artist, String album,
                                             String genre, boolean classical, String pref) {
        Preset base = findPreset(baseHpId);
        float[] gains = new float[FREQS.length];
        String baseName = "原音直通";
        if (base != null && !"flat".equals(base.id)) {
            System.arraycopy(base.gains, 0, gains, 0, FREQS.length);
            baseName = base.shortChip;
        }
        String text = ((genre == null ? "" : genre) + " " + (title == null ? "" : title) + " "
                + (artist == null ? "" : artist) + " " + (album == null ? "" : album)).toLowerCase(Locale.ROOT);
        String pLow = pref == null ? "" : pref.toLowerCase(Locale.ROOT);

        String style;
        float[] delta;
        if (classical || containsAny(text, "classical", "symphony", "concerto", "sonata", "quartet",
                "orchestra", "philharmonic", "chopin", "beethoven", "mozart", "bach", "mahler", "debussy",
                "古典", "交响", "协奏", "奏鸣曲", "室内乐")) {
            style = "AI 古典厅堂";
            delta = new float[]{0.8f, 0.6f, 0.2f, -0.2f, 0.0f, 0.2f, 0.4f, 0.6f, 1.0f, 1.0f};
        } else if (containsAny(text, "rock", "metal", "punk", "grunge", "post-rock", "post rock",
                "shoegaze", "toundra", "mono", "摇滚", "金属", "朋克")) {
            style = "AI 摇滚动态";
            delta = new float[]{1.4f, 1.2f, 0.2f, -0.8f, -0.4f, 0.4f, 1.0f, 1.2f, 0.8f, 0.4f};
        } else if (containsAny(text, "jazz", "blues", "swing", "bossa", "saxophone", "trio", "miles davis",
                "bill evans", "爵士", "蓝调")) {
            style = "AI 爵士醇厚";
            delta = new float[]{0.8f, 1.0f, 0.6f, 0.3f, 0.1f, 0.5f, 0.6f, 0.2f, 0.8f, 0.8f};
        } else if (containsAny(text, "electronic", "edm", "techno", "house", "synth", "ambient", "dubstep",
                "trance", "电音", "电子")) {
            style = "AI 电子深潜";
            delta = new float[]{2.0f, 1.6f, 0.5f, -0.5f, -0.4f, 0.0f, 0.6f, 1.0f, 1.2f, 0.8f};
        } else if (containsAny(text, "folk", "acoustic", "unplugged", "guitar", "singer-songwriter",
                "民谣", "原声", "木吉他")) {
            style = "AI 原声泛音";
            delta = new float[]{0.4f, 0.6f, 0.4f, 0.2f, 0.4f, 0.8f, 1.0f, 0.6f, 1.0f, 0.6f};
        } else {
            style = "AI 均衡乐感";
            delta = new float[]{0.8f, 0.8f, 0.4f, 0.0f, 0.2f, 0.6f, 0.8f, 0.2f, 0.4f, 0.4f};
        }

        if (containsAny(pLow, "人声", "女声", "男声", "vocal", "靠前")) {
            delta[4] += 0.6f; delta[5] += 1.2f; delta[6] += 1.0f; delta[7] -= 0.6f;
        }
        if (containsAny(pLow, "低频", "低音", "bass", "鼓")) {
            if (containsAny(pLow, "收紧", "紧", "少", "减", "清")) {
                delta[0] -= 1.0f; delta[1] -= 1.2f; delta[2] -= 1.0f;
            } else {
                delta[0] += 1.8f; delta[1] += 1.4f; delta[2] += 0.6f;
            }
        }
        if (containsAny(pLow, "柔", "不刺", "暖", "齿音", "耐听", "深夜")) {
            delta[7] -= 1.4f; delta[8] -= 1.6f; delta[2] += 0.5f; delta[3] += 0.5f;
        }
        if (containsAny(pLow, "亮", "通透", "空气", "解析", "声场")) {
            delta[7] += 0.8f; delta[8] += 1.4f; delta[9] += 1.2f;
        }

        float maxG = 0f;
        for (int i = 0; i < FREQS.length; i++) {
            float v = Math.round((gains[i] + delta[i]) * 10f) / 10f;
            gains[i] = Math.max(-10f, Math.min(10f, v));
            if (gains[i] > maxG) maxG = gains[i];
        }
        float preamp = Math.max(-10f, Math.min(0f, -Math.round(maxG * 10f) / 10f));
        String cleanPref = pref == null ? "" : pref.trim();
        String reason = cleanPref.isEmpty()
                ? "基于「" + baseName + "」声学特征与当前曲风叠合微调，防削波动态平衡。"
                : "基于「" + baseName + "」结合「" + (cleanPref.length() > 18 ? cleanPref.substring(0, 18) : cleanPref) + "」完成 10 段调音。";
        return new AiTuneResult(style, reason, preamp, gains, false);
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) return true;
        }
        return false;
    }

    static AiTuneResult parseAiEqJson(String text) {
        if (text == null) return null;
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) return null;
        try {
            JSONObject obj = new JSONObject(text.substring(start, end + 1));
            JSONArray arr = obj.optJSONArray("gains");
            if (arr == null || arr.length() != FREQS.length) return null;
            float[] gains = new float[FREQS.length];
            float maxG = 0f;
            for (int i = 0; i < FREQS.length; i++) {
                double raw = arr.optDouble(i, Double.NaN);
                if (Double.isNaN(raw)) return null;
                float g = (float) (Math.round(Math.max(-10.0, Math.min(10.0, raw)) * 10.0) / 10.0);
                gains[i] = g;
                if (g > maxG) maxG = g;
            }
            double rawPre = obj.optDouble("preampDb", -maxG);
            if (Double.isNaN(rawPre)) rawPre = -maxG;
            float preamp = (float) (Math.round(Math.max(-12.0, Math.min(0.0, Math.min(rawPre, -maxG + 0.5))) * 10.0) / 10.0);
            String style = obj.optString("style", "").trim();
            if (style.isEmpty()) style = "AI 智能调音";
            if (style.length() > 16) style = style.substring(0, 16);
            String reason = obj.optString("reason", "").trim();
            if (reason.isEmpty()) reason = "已根据当前曲目编配与耳机声学曲线完成 AI 智能校准。";
            if (reason.length() > 90) reason = reason.substring(0, 90);
            return new AiTuneResult(style, reason, preamp, gains, true);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static AiTuneResult callAiModel(Context ctx, String baseHpId, TidalClient.Track track, String pref) {
        if (!AiProxy.available(ctx)) return null;
        try {
            Preset base = findPreset(baseHpId);
            String hpDesc;
            if (base != null && !"flat".equals(base.id)) {
                StringBuilder gb = new StringBuilder("[");
                for (int i = 0; i < base.gains.length; i++) {
                    if (i > 0) gb.append(", ");
                    gb.append(String.format(Locale.US, "%.1f", base.gains[i]));
                }
                gb.append("]");
                hpDesc = base.name + "（基准 Preamp " + String.format(Locale.US, "%.1f", base.preampDb) + " dB，10段基准 " + gb + "）";
            } else {
                hpDesc = "通用直出耳机（基准平直 0 dB）";
            }
            String title = track == null ? "" : track.origTitle();
            String artist = track == null ? "" : track.origArtist();
            String album = track == null ? "" : track.origAlbum();
            String genre = track == null || track.payload == null ? "" : track.payload.optString("genre", "");
            boolean classical = track != null && track.payload != null && track.payload.optBoolean("classical", false);
            String prefText = (pref == null || pref.trim().isEmpty()) ? "自然平衡、耐听高解析" : pref.trim();

            String prompt = "你是资深母带与耳机声学工程师。请为当前播放曲目与耳机生成高保真、克制自然不失真的 10 段 EQ 曲线（频点固定：31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000 Hz）。\n"
                    + "当前耳机：" + hpDesc + "\n"
                    + "当前曲目：" + title + " | 艺人：" + artist + " | 专辑：" + album + " | 流派：" + genre + " | 古典：" + classical + "\n"
                    + "听众偏好：" + prefText + "\n"
                    + "要求：\n"
                    + "1. 在当前耳机基准曲线上做克制合理的声学叠合（每段范围 -8.0 到 +8.0 dB，保留 1 位小数）；\n"
                    + "2. preampDb 必须设为负值以防削波（不高于 -max(gains)）；\n"
                    + "3. 仅输出 JSON：{\"style\":\"8字内调音风格名\",\"reason\":\"35字内专业中文说明\",\"preampDb\":-3.0,\"gains\":[10个数字]}";
            JSONObject input = new JSONObject()
                    .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", prompt)))
                    .put("temperature", 0.25)
                    .put("max_tokens", 420);
            JSONObject resp = AiProxy.chat(ctx, input);
            String content = resp == null ? "" : resp.optString("content", "");
            return parseAiEqJson(content);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Called by {@link PlaybackService} on track changes. When AI Smart Mode is enabled,
     * immediately applies cached/acoustic blend and asynchronously refines via LLM.
     */
    static void onTrackChanged(Context ctx, TidalClient.Track track) {
        if (ctx == null || track == null || !isAiMode(ctx) || DirectOutput.shouldBypassDsp(ctx)) return;
        Context appCtx = ctx.getApplicationContext();
        String baseHp = baseHeadphoneId(appCtx);
        String cacheKey = ServerProfiles.origin() + "|" + track.id + "|" + baseHp;
        long gen = AI_GEN.incrementAndGet();

        AiTuneResult cached;
        synchronized (AI_CACHE) {
            cached = AI_CACHE.get(cacheKey);
        }
        if (cached != null) {
            saveLocal(appCtx, true, "ai_smart", cached.preampDb, cached.gains, cached.style, cached.reason, baseHp);
            return;
        }

        String genre = track.payload == null ? "" : track.payload.optString("genre", "");
        boolean classical = track.payload != null && track.payload.optBoolean("classical", false);
        AiTuneResult instant = computeAcousticBlend(baseHp, track.origTitle(), track.origArtist(),
                track.origAlbum(), genre, classical, "");
        saveLocal(appCtx, true, "ai_smart", instant.preampDb, instant.gains, instant.style, instant.reason, baseHp);

        if (!AiProxy.available(appCtx)) return;
        AI_WORKER.submit(ServerProfiles.scoped(() -> {
            if (AI_GEN.get() != gen || !isAiMode(appCtx)) return;
            AiTuneResult refined = callAiModel(appCtx, baseHp, track, "");
            if (refined == null || AI_GEN.get() != gen || !isAiMode(appCtx)) return;
            synchronized (AI_CACHE) {
                AI_CACHE.put(cacheKey, refined);
            }
            saveLocal(appCtx, true, "ai_smart", refined.preampDb, refined.gains, refined.style, refined.reason, baseHp);
        }));
    }

    // -------------------------------------------------------------------------
    // Modern Audiophile EQ Dialog
    // -------------------------------------------------------------------------

    static void showDialog(MainActivity ui) {
        Context appCtx = ui.getApplicationContext();
        final boolean[] enabled = {isEnabled(appCtx)};
        final boolean[] aiMode = {isAiMode(appCtx)};
        final String[] pid = {presetId(appCtx)};
        final String[] baseHp = {baseHeadphoneId(appCtx)};
        final String[] curAiStyle = {aiStyle(appCtx)};
        final String[] curAiReason = {aiReason(appCtx)};
        final float[] preamp = {preampDb(appCtx)};
        final float[] g = gains(appCtx);

        ScrollView scroll = new ScrollView(ui);
        scroll.setBackgroundColor(ListeningRoomColors.SURFACE);
        LinearLayout root = new LinearLayout(ui);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = ui.dp(16);
        root.setPadding(pad, ui.dp(12), pad, ui.dp(10));
        scroll.addView(root);

        if (DirectOutput.shouldBypassDsp(appCtx)) {
            LinearLayout bypassCard = new LinearLayout(ui);
            bypassCard.setOrientation(LinearLayout.VERTICAL);
            bypassCard.setBackground(pillBg(ui, ListeningRoomColors.RAISED, ListeningRoomColors.GOLD, 10));
            bypassCard.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
            TextView bypassBanner = new TextView(ui);
            bypassBanner.setText("⚡ 当前已开启 USB DAC 源码直通，EQ 已自动旁路（因此调节无声效）。如需使用 EQ，可点下方临时关闭直通。");
            bypassBanner.setTextSize(12);
            bypassBanner.setTextColor(ListeningRoomColors.GOLD);
            bypassCard.addView(bypassBanner);
            TextView offDirectBtn = actionPill(ui, "关闭源码直通并启用 EQ", true);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, -2);
            dlp.topMargin = ui.dp(6);
            offDirectBtn.setOnClickListener(v -> {
                if (ui.playback != null) {
                    ui.playback.setDirectOutput(false);
                    bypassCard.setVisibility(View.GONE);
                    ui.nowPlaying.updateOutputButton();
                    ui.toast("已关闭 USB 源码直通，64 位 EQ 引擎已实时生效");
                }
            });
            bypassCard.addView(offDirectBtn, dlp);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-1, -2);
            blp.bottomMargin = ui.dp(10);
            root.addView(bypassCard, blp);
        }

        // Top Card: Enable EQ + AI Smart Mode switches
        LinearLayout topCard = new LinearLayout(ui);
        topCard.setOrientation(LinearLayout.VERTICAL);
        topCard.setBackground(pillBg(ui, ListeningRoomColors.RAISED, ListeningRoomColors.BORDER, 12));
        topCard.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
        LinearLayout.LayoutParams topLp = new LinearLayout.LayoutParams(-1, -2);
        topLp.bottomMargin = ui.dp(10);
        root.addView(topCard, topLp);

        Switch enableSw = styledSwitch(ui, "启用 10 段均衡器 (DSP)", enabled[0]);
        Switch aiModeSw = styledSwitch(ui, "✨ AI 智能调节模式（切歌自动适配）", aiMode[0]);
        topCard.addView(enableSw);
        View sep = new View(ui);
        sep.setBackgroundColor(ListeningRoomColors.BORDER);
        LinearLayout.LayoutParams sepLp = new LinearLayout.LayoutParams(-1, Math.max(1, ui.dp(1) / 2));
        sepLp.topMargin = ui.dp(4);
        sepLp.bottomMargin = ui.dp(4);
        topCard.addView(sep, sepLp);
        topCard.addView(aiModeSw);

        // Quick Headphone Shortcuts (HD 490 Pro + NiceHCK Rockies)
        TextView quickHdr = new TextView(ui);
        quickHdr.setText("🎧 专属耳机直达（HD 490 Pro / NiceHCK Rockies）");
        quickHdr.setTextSize(11.5f);
        quickHdr.setTextColor(ListeningRoomColors.MUTED);
        quickHdr.setPadding(ui.dp(2), 0, 0, ui.dp(5));
        root.addView(quickHdr);

        HorizontalScrollView chipScroll = new HorizontalScrollView(ui);
        chipScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chipRow = new LinearLayout(ui);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        chipScroll.addView(chipRow);
        LinearLayout.LayoutParams chipScrollLp = new LinearLayout.LayoutParams(-1, -2);
        chipScrollLp.bottomMargin = ui.dp(8);
        root.addView(chipScroll, chipScrollLp);

        List<TextView> quickChips = new ArrayList<>();

        // Category Pickers Row: All Headphones | Common Genre Presets | Import AutoEQ | Reset Flat
        LinearLayout pickerRow = new LinearLayout(ui);
        pickerRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(-1, -2);
        prLp.bottomMargin = ui.dp(10);
        root.addView(pickerRow, prLp);

        TextView hpPickBtn = actionPill(ui, "🎧 耳机", false);
        TextView genrePickBtn = actionPill(ui, "🎵 曲风", false);
        TextView importBtn = actionPill(ui, "📥 AutoEQ", false);
        TextView resetBtn = actionPill(ui, "↺ 归零", false);
        LinearLayout.LayoutParams p1 = new LinearLayout.LayoutParams(0, -2, 1f);
        p1.rightMargin = ui.dp(5);
        LinearLayout.LayoutParams p2 = new LinearLayout.LayoutParams(0, -2, 1f);
        p2.rightMargin = ui.dp(5);
        LinearLayout.LayoutParams p3 = new LinearLayout.LayoutParams(0, -2, 1f);
        p3.rightMargin = ui.dp(5);
        LinearLayout.LayoutParams p4 = new LinearLayout.LayoutParams(-2, -2);
        pickerRow.addView(hpPickBtn, p1);
        pickerRow.addView(genrePickBtn, p2);
        pickerRow.addView(importBtn, p3);
        pickerRow.addView(resetBtn, p4);

        // ReplayGain quick row (64-bit loudness normalization, auto-bypassed on Bit-Perfect)
        LinearLayout rgRow = new LinearLayout(ui);
        rgRow.setOrientation(LinearLayout.HORIZONTAL);
        rgRow.setGravity(Gravity.CENTER_VERTICAL);
        rgRow.setBackground(pillBg(ui, ListeningRoomColors.RAISED, ListeningRoomColors.BORDER, 10));
        rgRow.setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6));
        LinearLayout.LayoutParams rgLp = new LinearLayout.LayoutParams(-1, -2);
        rgLp.bottomMargin = ui.dp(10);
        TextView rgTitle = new TextView(ui);
        rgTitle.setText("🎚 响度均衡 (ReplayGain)");
        rgTitle.setTextSize(12);
        rgTitle.setTextColor(ListeningRoomColors.INK);
        rgRow.addView(rgTitle, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView rgValBtn = actionPill(ui, replayGainLabel(appCtx) + " ▾", replayGainMode(appCtx) != RG_OFF);
        rgValBtn.setOnClickListener(v -> {
            String[] rgOpts = new String[]{"关闭（原电平直出）", "单曲模式 (Track Gain)", "专辑模式 (Album Gain)"};
            new AlertDialog.Builder(ui)
                    .setTitle("选择 ReplayGain 响度均衡模式")
                    .setSingleChoiceItems(rgOpts, replayGainMode(appCtx), (d, which) -> {
                        setReplayGainMode(appCtx, which);
                        rgValBtn.setText(replayGainLabel(appCtx) + " ▾");
                        boolean on = which != RG_OFF;
                        rgValBtn.setBackground(pillBg(ui,
                                on ? ListeningRoomColors.GOLD : ListeningRoomColors.RAISED,
                                on ? ListeningRoomColors.GOLD : ListeningRoomColors.BORDER, 10));
                        rgValBtn.setTextColor(on
                                ? (ListeningRoomColors.isLight() ? ListeningRoomColors.ON_ACCENT : ListeningRoomColors.BG)
                                : ListeningRoomColors.INK);
                        ui.nowPlaying.updateOutputButton();
                        ui.toast("ReplayGain：" + replayGainLabel(appCtx));
                        d.dismiss();
                    })
                    .setNegativeButton("取消", null)
                    .show();
        });
        rgRow.addView(rgValBtn);
        root.addView(rgRow, rgLp);

        // AI Smart Tuning Card
        LinearLayout aiCard = new LinearLayout(ui);
        aiCard.setOrientation(LinearLayout.VERTICAL);
        aiCard.setBackground(pillBg(ui, ListeningRoomColors.RAISED, ListeningRoomColors.GOLD, 12));
        aiCard.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        LinearLayout.LayoutParams aiCardLp = new LinearLayout.LayoutParams(-1, -2);
        aiCardLp.bottomMargin = ui.dp(10);
        root.addView(aiCard, aiCardLp);

        TextView presetInfo = new TextView(ui);
        presetInfo.setTextSize(12.5f);
        presetInfo.setTypeface(Typeface.DEFAULT_BOLD);
        presetInfo.setTextColor(ListeningRoomColors.INK);
        aiCard.addView(presetInfo);

        TextView aiReasonView = new TextView(ui);
        aiReasonView.setTextSize(11.5f);
        aiReasonView.setTextColor(ListeningRoomColors.MUTED);
        aiReasonView.setPadding(0, ui.dp(3), 0, ui.dp(8));
        aiCard.addView(aiReasonView);

        LinearLayout aiBtnRow = new LinearLayout(ui);
        aiBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView aiTuneNowBtn = actionPill(ui, "✨ AI 调当前曲", true);
        TextView aiCustomPrefBtn = actionPill(ui, "💬 AI 听感定制", false);
        LinearLayout.LayoutParams ab1 = new LinearLayout.LayoutParams(0, -2, 1f);
        ab1.rightMargin = ui.dp(6);
        LinearLayout.LayoutParams ab2 = new LinearLayout.LayoutParams(0, -2, 1f);
        aiBtnRow.addView(aiTuneNowBtn, ab1);
        aiBtnRow.addView(aiCustomPrefBtn, ab2);
        aiCard.addView(aiBtnRow);

        // Preamp + 10-Band EQ Sliders Card
        LinearLayout bandsCard = new LinearLayout(ui);
        bandsCard.setOrientation(LinearLayout.VERTICAL);
        bandsCard.setBackground(pillBg(ui, ListeningRoomColors.RAISED, ListeningRoomColors.BORDER, 12));
        bandsCard.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        root.addView(bandsCard);

        LinearLayout preRow = new LinearLayout(ui);
        preRow.setOrientation(LinearLayout.HORIZONTAL);
        preRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView preampLbl = new TextView(ui);
        preampLbl.setText("前置防削波 Preamp");
        preampLbl.setTextSize(12);
        preampLbl.setTextColor(ListeningRoomColors.MUTED);
        TextView preampVal = new TextView(ui);
        preampVal.setTextSize(12);
        preampVal.setTypeface(Typeface.MONOSPACE);
        preampVal.setTextColor(ListeningRoomColors.GOLD);
        preampVal.setGravity(Gravity.END);
        preRow.addView(preampLbl, new LinearLayout.LayoutParams(0, -2, 1f));
        preRow.addView(preampVal);
        bandsCard.addView(preRow);

        SeekBar preampBar = styledSeekBar(ui, 36); // -12.0 to +6.0 in 0.5 steps
        bandsCard.addView(preampBar);

        List<SeekBar> bandBars = new ArrayList<>();
        List<TextView> bandVals = new ArrayList<>();

        final boolean[] programmatic = {false};

        Runnable refreshUi = () -> {
            programmatic[0] = true;
            enableSw.setChecked(enabled[0]);
            aiModeSw.setChecked(aiMode[0]);
            Preset active = findPreset(pid[0]);
            Preset baseObj = findPreset(baseHp[0]);
            String baseName = (baseObj != null && !"flat".equals(baseObj.id)) ? baseObj.shortChip : "通用直出";

            if ("ai_smart".equals(pid[0])) {
                String st = curAiStyle[0].isEmpty() ? "AI 智能调音" : curAiStyle[0];
                presetInfo.setText("✨ " + st + " · 耳机基准：" + baseName);
                aiReasonView.setText(curAiReason[0].isEmpty()
                        ? "已按当前播放曲目与耳机声学曲线智能校准。" : curAiReason[0]);
            } else if (hasCustomParametricBands(appCtx)) {
                List<PeqAudioProcessor.Band> pb = parametricBands(appCtx);
                presetInfo.setText("🎛 真参数 PEQ 曲线 · " + pb.size() + " 段（含任意频点与 Q 值）");
                StringBuilder summary = new StringBuilder();
                for (int i = 0; i < Math.min(4, pb.size()); i++) {
                    PeqAudioProcessor.Band b = pb.get(i);
                    if (i > 0) summary.append(" · ");
                    summary.append(Math.round(b.freq)).append("Hz ")
                            .append(String.format(Locale.US, "%+.1fdB Q%.2f", b.gainDb, b.q));
                }
                if (pb.size() > 4) summary.append(" …");
                aiReasonView.setText(summary.toString());
            } else if (active != null) {
                presetInfo.setText("当前预设：" + active.name);
                aiReasonView.setText(active.desc);
            } else {
                presetInfo.setText("当前预设：自定义 10 段曲线（基准：" + baseName + "）");
                aiReasonView.setText("手动调节频段后实时生效，可点击「同步云端」跨设备共享。");
            }

            for (int i = 0; i < QUICK_CHIP_IDS.length && i < quickChips.size(); i++) {
                String qid = QUICK_CHIP_IDS[i];
                boolean selected = qid.equals(pid[0]) || ("ai_smart".equals(pid[0]) && qid.equals(baseHp[0]));
                TextView chip = quickChips.get(i);
                chip.setBackground(pillBg(ui,
                        selected ? ListeningRoomColors.GOLD : ListeningRoomColors.RAISED,
                        selected ? ListeningRoomColors.GOLD : ListeningRoomColors.BORDER, 16));
                chip.setTextColor(selected
                        ? (ListeningRoomColors.isLight() ? ListeningRoomColors.ON_ACCENT : ListeningRoomColors.BG)
                        : ListeningRoomColors.INK);
            }

            preampVal.setText(String.format(Locale.US, "%+.1f dB", preamp[0]));
            preampBar.setProgress(Math.round((preamp[0] + 12f) * 2f));
            for (int i = 0; i < FREQS.length && i < bandBars.size(); i++) {
                bandBars.get(i).setProgress(Math.round((g[i] + 12f) * 2f));
                bandVals.get(i).setText(String.format(Locale.US, "%+.1f", g[i]));
            }
            programmatic[0] = false;
        };

        // Helper to apply a preset cleanly
        final java.util.function.Consumer<Preset> applyPreset = p -> {
            pid[0] = p.id;
            preamp[0] = p.preampDb;
            System.arraycopy(p.gains, 0, g, 0, FREQS.length);
            enabled[0] = !p.id.equals("flat");
            if (CAT_OVER_EAR.equals(p.category) || CAT_IEM.equals(p.category) || "flat".equals(p.id)) {
                baseHp[0] = p.id;
            }
            if (aiMode[0] && (CAT_OVER_EAR.equals(p.category) || CAT_IEM.equals(p.category))) {
                // Keep AI mode active if user just switched their headphone base!
                setBaseHeadphoneId(appCtx, p.id);
                saveLocal(appCtx, true, p.id, preamp[0], g, curAiStyle[0], curAiReason[0], p.id);
            } else {
                saveLocal(appCtx, enabled[0], pid[0], preamp[0], g);
            }
            refreshUi.run();
            ui.nowPlaying.updateOutputButton();
        };

        for (String qid : QUICK_CHIP_IDS) {
            Preset qp = findPreset(qid);
            if (qp == null) continue;
            TextView chip = new TextView(ui);
            chip.setText(qp.shortChip);
            chip.setTextSize(12);
            chip.setTypeface(Typeface.DEFAULT_BOLD);
            chip.setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(6));
            chip.setOnClickListener(v -> applyPreset.accept(qp));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, -2);
            clp.rightMargin = ui.dp(6);
            chipRow.addView(chip, clp);
            quickChips.add(chip);
        }

        // Helper to run AI tune with optional user preference
        final java.util.function.Consumer<String> runAiTune = pref -> {
            TidalClient.Track currentTrack = ui.playback != null ? ui.playback.current() : null;
            aiTuneNowBtn.setText("⏳ AI 调音中…");
            aiTuneNowBtn.setEnabled(false);
            String hp = baseHp[0];
            String genre = currentTrack != null && currentTrack.payload != null
                    ? currentTrack.payload.optString("genre", "") : "";
            boolean classical = currentTrack != null && currentTrack.payload != null
                    && currentTrack.payload.optBoolean("classical", false);
            AI_WORKER.submit(ServerProfiles.scoped(() -> {
                AiTuneResult res = callAiModel(appCtx, hp, currentTrack, pref);
                if (res == null) {
                    res = computeAcousticBlend(hp,
                            currentTrack == null ? "" : currentTrack.origTitle(),
                            currentTrack == null ? "" : currentTrack.origArtist(),
                            currentTrack == null ? "" : currentTrack.origAlbum(),
                            genre, classical, pref);
                }
                if ((pref == null || pref.trim().isEmpty()) && currentTrack != null && res.fromAi) {
                    synchronized (AI_CACHE) {
                        AI_CACHE.put(ServerProfiles.origin() + "|" + currentTrack.id + "|" + hp, res);
                    }
                }
                final AiTuneResult finalRes = res;
                saveLocal(appCtx, true, "ai_smart", finalRes.preampDb, finalRes.gains,
                        finalRes.style, finalRes.reason, hp);
                ui.runOnUiThread(() -> {
                    if (ui.isDestroyed()) return;
                    enabled[0] = true;
                    pid[0] = "ai_smart";
                    preamp[0] = finalRes.preampDb;
                    System.arraycopy(finalRes.gains, 0, g, 0, FREQS.length);
                    curAiStyle[0] = finalRes.style;
                    curAiReason[0] = finalRes.reason;
                    aiTuneNowBtn.setText("✨ AI 调当前曲");
                    aiTuneNowBtn.setEnabled(true);
                    refreshUi.run();
                    ui.nowPlaying.updateOutputButton();
                    ui.toast("✨ 已应用「" + finalRes.style + "」" + (finalRes.fromAi ? "（大模型调音）" : "（声学智能引擎）"));
                });
            }));
        };

        enableSw.setOnCheckedChangeListener((b, chk) -> {
            if (programmatic[0]) return;
            enabled[0] = chk;
            saveLocal(appCtx, enabled[0], pid[0], preamp[0], g);
            ui.nowPlaying.updateOutputButton();
        });

        aiModeSw.setOnCheckedChangeListener((b, chk) -> {
            if (programmatic[0]) return;
            aiMode[0] = chk;
            setAiMode(appCtx, chk);
            if (chk) {
                runAiTune.accept("");
            } else {
                ui.nowPlaying.updateOutputButton();
                ui.toast("已关闭 AI 切歌自动适配");
            }
        });

        hpPickBtn.setOnClickListener(v -> {
            List<Preset> list = new ArrayList<>();
            List<String> labels = new ArrayList<>();
            for (Preset p : BUILTIN_PRESETS) {
                if (CAT_OVER_EAR.equals(p.category) || CAT_IEM.equals(p.category)) {
                    list.add(p);
                    String tag = CAT_OVER_EAR.equals(p.category) ? "【头戴】" : "【入耳】";
                    labels.add(tag + p.name + "\n" + p.desc);
                }
            }
            new AlertDialog.Builder(ui)
                    .setTitle("选择耳机 / 耳塞 AutoEQ 曲线")
                    .setItems(labels.toArray(new String[0]), (d, idx) -> applyPreset.accept(list.get(idx)))
                    .show();
        });

        genrePickBtn.setOnClickListener(v -> {
            List<Preset> list = new ArrayList<>();
            List<String> labels = new ArrayList<>();
            for (Preset p : BUILTIN_PRESETS) {
                if (CAT_BASIC.equals(p.category)) {
                    list.add(p);
                    labels.add(p.name + "\n" + p.desc);
                }
            }
            new AlertDialog.Builder(ui)
                    .setTitle("选择常见曲风 / 听音预设")
                    .setItems(labels.toArray(new String[0]), (d, idx) -> applyPreset.accept(list.get(idx)))
                    .show();
        });

        importBtn.setOnClickListener(v -> {
            EditText input = new EditText(ui);
            input.setHint("粘贴 EqualizerAPO / AutoEQ .txt 内容：\nPreamp: -6.2 dB\nFilter 1: ON PK Fc 105 Hz Gain 3.4 dB Q 0.71");
            input.setMinLines(6);
            input.setMaxLines(12);
            input.setTextSize(12);
            input.setTypeface(Typeface.MONOSPACE);
            input.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10));
            new AlertDialog.Builder(ui)
                    .setTitle("📥 导入 AutoEQ / EqualizerAPO 曲线")
                    .setView(input)
                    .setNegativeButton("取消", null)
                    .setPositiveButton("解析并应用", (d, w) -> {
                        String rawTxt = input.getText() == null ? "" : input.getText().toString();
                        AutoEqImport parsed = parseAutoEqTxt(rawTxt);
                        if (parsed == null) {
                            ui.toast("未解析到有效的 Filter 滤波器行，请检查 AutoEQ 格式");
                            return;
                        }
                        enabled[0] = true;
                        aiMode[0] = false;
                        setAiMode(appCtx, false);
                        pid[0] = "autoeq_imported";
                        preamp[0] = parsed.preampDb;
                        for (int i = 0; i < FREQS.length; i++) {
                            g[i] = i < parsed.bands.size() ? (float) parsed.bands.get(i).gainDb : 0f;
                        }
                        saveParametricLocal(appCtx, true, pid[0], preamp[0], parsed.bands, "", "", baseHp[0]);
                        refreshUi.run();
                        ui.nowPlaying.updateOutputButton();
                        ui.toast("已导入 " + parsed.bands.size() + " 段真参数 PEQ（Preamp " + String.format(Locale.US, "%+.1f", preamp[0]) + " dB）");
                    })
                    .show();
        });

        resetBtn.setOnClickListener(v -> {
            Preset flat = findPreset("flat");
            if (flat != null) {
                aiMode[0] = false;
                setAiMode(appCtx, false);
                applyPreset.accept(flat);
            }
        });

        aiTuneNowBtn.setOnClickListener(v -> runAiTune.accept(""));
        aiCustomPrefBtn.setOnClickListener(v -> {
            EditText input = new EditText(ui);
            input.setHint("如：人声更靠前、收紧低频、柔化齿音、更有厅堂感");
            input.setSingleLine(false);
            input.setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12));
            new AlertDialog.Builder(ui)
                    .setTitle("✨ AI 听感定制调音")
                    .setMessage("输入你想要的听感方向，AI 将基于当前耳机基准（" + (findPreset(baseHp[0]) != null ? findPreset(baseHp[0]).shortChip : "通用") + "）与曲目生成专属 10 段 EQ：")
                    .setView(input)
                    .setPositiveButton("开始 AI 调音", (d, w) -> {
                        String pref = input.getText() == null ? "" : input.getText().toString().trim();
                        runAiTune.accept(pref);
                    })
                    .setNegativeButton("取消", null)
                    .show();
        });

        preampBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (!fromUser) return;
                preamp[0] = (progress / 2f) - 12f;
                preampVal.setText(String.format(Locale.US, "%+.1f dB", preamp[0]));
                saveLocal(appCtx, enabled[0], pid[0], preamp[0], g);
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });

        for (int i = 0; i < FREQS.length; i++) {
            final int bandIdx = i;
            LinearLayout row = new LinearLayout(ui);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, ui.dp(2), 0, ui.dp(2));

            TextView fLbl = new TextView(ui);
            fLbl.setText(FREQS[i] >= 1000 ? (FREQS[i] / 1000) + "k" : FREQS[i] + "Hz");
            fLbl.setTextSize(11.5f);
            fLbl.setTypeface(Typeface.MONOSPACE);
            fLbl.setTextColor(ListeningRoomColors.MUTED);
            fLbl.setWidth(ui.dp(42));

            SeekBar bar = styledSeekBar(ui, 48); // -12.0 to +12.0 in 0.5 steps
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);

            TextView vLbl = new TextView(ui);
            vLbl.setTextSize(11.5f);
            vLbl.setTypeface(Typeface.MONOSPACE);
            vLbl.setTextColor(ListeningRoomColors.INK);
            vLbl.setWidth(ui.dp(44));
            vLbl.setGravity(Gravity.END);

            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                    if (!fromUser) return;
                    g[bandIdx] = (progress / 2f) - 12f;
                    pid[0] = "custom";
                    enabled[0] = true;
                    programmatic[0] = true;
                    enableSw.setChecked(true);
                    programmatic[0] = false;
                    vLbl.setText(String.format(Locale.US, "%+.1f", g[bandIdx]));
                    saveLocal(appCtx, enabled[0], pid[0], preamp[0], g);
                    ui.nowPlaying.updateOutputButton();
                }
                @Override public void onStartTrackingTouch(SeekBar s) {}
                @Override public void onStopTrackingTouch(SeekBar s) {}
            });

            bandBars.add(bar);
            bandVals.add(vLbl);
            row.addView(fLbl);
            row.addView(bar, lp);
            row.addView(vLbl);
            bandsCard.addView(row);
        }
        refreshUi.run();

        AlertDialog dialog = new AlertDialog.Builder(ui)
                .setTitle("🎛️ 参数均衡器 (True PEQ · AI)")
                .setView(scroll)
                .setPositiveButton("同步云端", (d, w) -> {
                    if (hasCustomParametricBands(appCtx)) {
                        List<PeqAudioProcessor.Band> pb = parametricBands(appCtx);
                        saveParametricLocal(appCtx, enabled[0], pid[0], preamp[0], pb, curAiStyle[0], curAiReason[0], baseHp[0]);
                        pushToCloudAsync(ui, enabled[0], pid[0], preamp[0], g, pb);
                    } else {
                        saveLocal(appCtx, enabled[0], pid[0], preamp[0], g, curAiStyle[0], curAiReason[0], baseHp[0]);
                        pushToCloudAsync(ui, enabled[0], pid[0], preamp[0], g, PeqAudioProcessor.bandsFromFixedGains(g));
                    }
                })
                .setNeutralButton("拉取云端", (d, w) -> pullFromCloudAsync(ui))
                .setNegativeButton("关闭", (d, w) -> {
                    ui.nowPlaying.updateOutputButton();
                    ui.render();
                })
                .create();
        dialog.show();
    }

    private static GradientDrawable pillBg(MainActivity ui, int fill, int stroke, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(ui.dp(radiusDp));
        d.setStroke(Math.max(1, ui.dp(1)), stroke);
        return d;
    }

    private static Switch styledSwitch(MainActivity ui, String label, boolean checked) {
        Switch sw = new Switch(ui);
        sw.setText(label);
        sw.setTextSize(13.5f);
        sw.setTextColor(ListeningRoomColors.INK);
        sw.setChecked(checked);
        sw.setPadding(0, ui.dp(6), 0, ui.dp(6));
        sw.setThumbTintList(ColorStateList.valueOf(ListeningRoomColors.GOLD));
        return sw;
    }

    private static TextView actionPill(MainActivity ui, String label, boolean accent) {
        TextView tv = new TextView(ui);
        tv.setText(label);
        tv.setTextSize(12);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine();
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        tv.setBackground(pillBg(ui,
                accent ? ListeningRoomColors.GOLD : ListeningRoomColors.RAISED,
                accent ? ListeningRoomColors.GOLD : ListeningRoomColors.BORDER, 10));
        tv.setTextColor(accent
                ? (ListeningRoomColors.isLight() ? ListeningRoomColors.ON_ACCENT : ListeningRoomColors.BG)
                : ListeningRoomColors.INK);
        return tv;
    }

    private static SeekBar styledSeekBar(MainActivity ui, int max) {
        SeekBar bar = new SeekBar(ui);
        bar.setMax(max);
        bar.setProgressTintList(ColorStateList.valueOf(ListeningRoomColors.GOLD));
        bar.setThumbTintList(ColorStateList.valueOf(ListeningRoomColors.GOLD));
        return bar;
    }

    static void pushToCloudAsync(MainActivity ui, boolean enabled, String presetId, float preampDb, float[] gains) {
        pushToCloudAsync(ui, enabled, presetId, preampDb, gains, PeqAudioProcessor.bandsFromFixedGains(gains));
    }

    static void pushToCloudAsync(MainActivity ui, boolean enabled, String presetId, float preampDb,
                                 float[] gains, List<PeqAudioProcessor.Band> bands) {
        if (!MediaServerClient.isLoggedIn(ui)) {
            ui.toast("本地 EQ 已生效（登录云端后可跨端同步）");
            ui.nowPlaying.updateOutputButton();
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
                if (bands != null && !bands.isEmpty()) {
                    req.put("bands", encodeBandsJson(bands));
                }
                MediaServerClient.postControl(appCtx, req);
                ui.runOnUiThread(() -> {
                    if (!ui.isDestroyed()) {
                        ui.toast("EQ 配置已同步至云端（Web 端立即可见）");
                        ui.nowPlaying.updateOutputButton();
                        ui.render();
                    }
                });
            } catch (Exception err) {
                ui.runOnUiThread(() -> {
                    if (!ui.isDestroyed()) ui.toast("云端同步 EQ 失败：" + err.getMessage());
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
                String aiSt = prof.optString("aiStyle", "");
                String aiRs = prof.optString("aiReason", "");
                String aiHp = prof.optString("aiBaseHeadphoneId", "");
                JSONArray bandsArr = prof.optJSONArray("bands");
                List<PeqAudioProcessor.Band> decoded = decodeBandsJson(bandsArr);
                boolean isStandardFixed = decoded != null && decoded.size() == FREQS.length;
                if (isStandardFixed) {
                    for (int i = 0; i < FREQS.length; i++) {
                        PeqAudioProcessor.Band b = decoded.get(i);
                        if (Math.abs(b.freq - FREQS[i]) > 0.5
                                || b.type != PeqAudioProcessor.Band.defaultType(i, FREQS.length)
                                || Math.abs(b.q - PeqAudioProcessor.DEFAULT_Q) > 0.15) {
                            isStandardFixed = false;
                            break;
                        }
                    }
                }
                if (decoded != null && !isStandardFixed) {
                    saveParametricLocal(appCtx, en, pid, pre, decoded, aiSt, aiRs, aiHp);
                } else {
                    float[] g = new float[FREQS.length];
                    if (decoded != null) {
                        for (int i = 0; i < Math.min(FREQS.length, decoded.size()); i++) {
                            g[i] = (float) decoded.get(i).gainDb;
                        }
                    }
                    saveLocal(appCtx, en, pid, pre, g, aiSt, aiRs, aiHp);
                }
                ui.runOnUiThread(() -> {
                    if (!ui.isDestroyed()) {
                        ui.toast("已从云端应用 EQ 配置：" + shortLabel(appCtx));
                        ui.nowPlaying.updateOutputButton();
                        ui.render();
                    }
                });
            } catch (Exception err) {
                ui.runOnUiThread(() -> {
                    if (!ui.isDestroyed()) ui.toast("拉取云端 EQ 失败：" + err.getMessage());
                });
            }
        });
    }
}
