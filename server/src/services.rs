//! Small domain services: the admin operations log, the 10-band PEQ profile store and the AI
//! line-by-line lyrics translator (ports of `AdminLogBuffer`, `peq_service.py`, `lyrics_ai.py`).

use crate::ai::Ai;
use crate::sources::Store;
use crate::streaming::{classify_online_track_id, StreamingHub};
use crate::text::{re_match, rx};
use crate::util::{self, ApiError, ApiResult};
use parking_lot::Mutex;
use regex::Regex;
use serde_json::{json, Map, Value};
use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::{Arc, LazyLock};

// ==========================================================================================
// Admin log
// ==========================================================================================

pub struct AdminLog {
    entries: Mutex<VecDeque<Value>>,
    max: usize,
}

impl AdminLog {
    pub fn new(max: usize) -> Self {
        Self { entries: Mutex::new(VecDeque::new()), max }
    }

    pub fn add(&self, level: &str, category: &str, message: &str, actor: &str) {
        let mut e = self.entries.lock();
        e.push_back(json!({
            "ts": util::now_secs(), "level": level.to_uppercase(), "category": category,
            "message": util::clip(message, 500), "actor": actor,
        }));
        while e.len() > self.max {
            e.pop_front();
        }
    }

    pub fn list(&self, limit: i64, level: &str) -> Vec<Value> {
        let lvl = level.trim().to_uppercase();
        let items: Vec<Value> = self.entries.lock().iter().filter(|x| lvl.is_empty() || util::s(x, "level") == lvl).cloned().collect();
        let n = limit.clamp(1, 400) as usize;
        let start = items.len().saturating_sub(n);
        items[start..].iter().rev().cloned().collect()
    }
}

// ==========================================================================================
// PEQ
// ==========================================================================================

pub const PEQ_FREQS: [i64; 10] = [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000];

pub fn peq_presets() -> Value {
    json!([
        // Featured Headphone / IEM AutoEQ Curves (HD 490 Pro, NiceHCK Rockies & Flagships)
        {"id": "autoeq_hd490_producer", "category": "over-ear", "name": "Sennheiser HD 490 Pro (制作人耳罩)", "desc": "HD 490 Pro 绒布耳罩校准：补齐 31Hz 极低频延伸，清理 250Hz 暖糊，打开 2k-8kHz 空气感与细节", "preampDb": -3.2, "gains": [3.2, 1.8, -0.6, -1.6, -0.4, 0.4, 1.4, 1.0, 1.8, 1.4]},
        {"id": "autoeq_hd490_mixing", "category": "over-ear", "name": "Sennheiser HD 490 Pro (混音耳罩)", "desc": "HD 490 Pro 织物耳罩校准：补足 31-62Hz 低频厚度与下潜，柔化 4-8kHz 监听锋芒，久听不累", "preampDb": -4.8, "gains": [4.8, 3.2, 0.8, -0.4, 0.0, 0.3, 0.6, -1.2, -0.8, 0.6]},
        {"id": "autoeq_hd600", "category": "over-ear", "name": "Sennheiser HD 600", "desc": "AutoEQ Harman：补齐 31-62Hz 极低频滚降，收敛 3.5kHz 微亮，保留经典中频质感", "preampDb": -5.5, "gains": [5.5, 3.8, 0.6, -1.2, -0.4, -0.2, 0.4, -1.6, 0.8, 1.4]},
        {"id": "autoeq_hd650", "category": "over-ear", "name": "Sennheiser HD 650 / 6XX", "desc": "AutoEQ Harman：提升极低频下潜，清理 200Hz 暖糊并轻提极高频通透度", "preampDb": -5.8, "gains": [5.8, 3.6, 0.2, -1.8, -0.6, 0.0, 0.8, 0.2, 1.6, 2.4]},
        {"id": "autoeq_hd800s", "category": "over-ear", "name": "Sennheiser HD 800S", "desc": "AutoEQ Harman：补强次低频与中频肉感，精准驯服 6kHz 高频峰，声场依旧宏大", "preampDb": -5.2, "gains": [5.2, 3.4, 0.8, -0.6, 0.2, 0.6, 2.2, -1.4, -2.6, 0.6]},
        {"id": "autoeq_sundara", "category": "over-ear", "name": "HiFiMAN Sundara", "desc": "AutoEQ Harman：平板低频下潜延伸 + 填平 2kHz 凹陷，平滑 8kHz 齿音", "preampDb": -4.6, "gains": [4.5, 2.6, 0.5, -0.4, -0.2, 0.3, 2.4, 0.2, -1.8, 0.4]},
        {"id": "autoeq_arya", "category": "over-ear", "name": "HiFiMAN Arya Organic / Stealth", "desc": "AutoEQ Harman：加强极低频气势，略微柔化 4-8kHz 明亮度，古典编制极佳", "preampDb": -3.8, "gains": [3.8, 2.2, 0.4, -0.5, 0.2, 0.8, 1.6, -1.2, -1.6, 0.5]},
        {"id": "autoeq_dt1990", "category": "over-ear", "name": "Beyerdynamic DT 1990 Pro", "desc": "AutoEQ Harman：大幅抚平 8kHz 拜亚高频刺峰，增强低频厚度与耐听度", "preampDb": -4.2, "gains": [4.0, 2.0, -0.4, -1.4, 0.0, 0.8, 1.6, -1.2, -4.8, -1.0]},
        {"id": "autoeq_utopia", "category": "over-ear", "name": "Focal Utopia", "desc": "AutoEQ Harman：补齐 31-62Hz 极低频延伸并微调中高频顺滑度", "preampDb": -4.5, "gains": [4.5, 2.5, 0.2, -0.6, -0.2, 0.4, 1.2, -0.8, -1.0, 0.6]},
        {"id": "autoeq_xm5", "category": "over-ear", "name": "Sony WH-1000XM5", "desc": "AutoEQ Harman：大幅削减 125-250Hz 肥厚低频，拉回清晰通透人声与高频细节", "preampDb": -3.2, "gains": [0.4, -1.8, -4.2, -4.6, -1.4, 0.8, 2.4, 3.0, 1.8, 1.2]},
        // AutoEQ Flagship IEMs (NiceHCK Rockies & Harman 2019 IE)
        {"id": "autoeq_rockies", "category": "iem", "name": "NiceHCK Rockies (原道圈铁静)", "desc": "Rockies 5单元调校：增厚 125-500Hz 人声肉感，柔化静电 8-16kHz 微亮齿音，保留铍振膜下潜", "preampDb": -2.0, "gains": [0.6, 0.2, 0.8, 1.2, 0.8, 0.4, -0.4, -0.8, -1.8, -1.2]},
        {"id": "autoeq_rockies_vocal", "category": "iem", "name": "NiceHCK Rockies (流行人声增强)", "desc": "Rockies 乐感微调：更饱满的中频人声密度与弹性低频，长听顺滑不刺激", "preampDb": -2.6, "gains": [1.6, 1.0, 1.2, 1.4, 1.0, 1.2, 0.6, -1.2, -2.0, -0.6]},
        {"id": "autoeq_ie600", "category": "iem", "name": "Sennheiser IE 600", "desc": "AutoEQ Harman IE：柔化 4-8kHz 金属微刺感，保留凌厉动态与深沉低频", "preampDb": -2.2, "gains": [0.8, 0.4, -0.6, -0.8, 0.4, 1.2, 1.4, -1.8, -2.4, 0.4]},
        {"id": "autoeq_ier_m9", "category": "iem", "name": "Sony IER-M9", "desc": "AutoEQ Harman IE：轻提 2-4kHz 人声明亮度与极高频空气感，保留温润监听底色", "preampDb": -3.0, "gains": [1.8, 0.6, -0.8, -1.2, -0.4, 0.6, 2.4, 2.6, 1.2, 1.8]},
        {"id": "autoeq_blessing3", "category": "iem", "name": "水月雨 Blessing 3", "desc": "AutoEQ Harman IE：补厚低频下潜与 125-250Hz 温暖感，平衡中高频能量", "preampDb": -3.5, "gains": [3.4, 2.2, 1.2, 0.4, -0.2, 0.0, -0.6, -0.8, 0.6, 0.4]},
        {"id": "autoeq_airpods_pro2", "category": "iem", "name": "Apple AirPods Pro 2", "desc": "AutoEQ Harman IE：收紧中低频并适度增强 4-8kHz 细节解析力", "preampDb": -2.5, "gains": [0.8, -0.4, -1.4, -1.2, -0.2, 0.8, 1.4, 2.2, 1.8, 1.0]},
        // Common Genre & Listening Presets
        {"id": "flat", "category": "basic", "name": "原音直通 (Flat)", "desc": "零染色直出，适合参考级监听与母带试听", "preampDb": 0.0, "gains": [0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]},
        {"id": "pop", "category": "basic", "name": "流行均衡 (Pop)", "desc": "清脆人声与弹性低频节奏，抓耳耐听", "preampDb": -2.5, "gains": [1.8, 2.2, 1.0, -0.4, -0.2, 0.8, 1.8, 1.6, 1.2, 0.8]},
        {"id": "rock", "category": "basic", "name": "摇滚现场 (Rock)", "desc": "鼓点冲击力 + 吉他临场感，适当清理中低频浑浊", "preampDb": -3.5, "gains": [3.2, 2.6, 0.8, -1.2, -0.8, 0.6, 1.8, 2.6, 2.2, 1.4]},
        {"id": "jazz", "category": "basic", "name": "爵士酒廊 (Jazz)", "desc": "温润贝斯线条、醇厚萨克斯与细腻镲片空气感", "preampDb": -2.2, "gains": [1.4, 1.8, 1.2, 0.6, 0.2, 0.8, 1.2, 0.6, 1.4, 1.6]},
        {"id": "classical_hall", "category": "basic", "name": "古典音乐厅 (Classical)", "desc": "大提琴/低音提琴厚度与小提琴高频空气泛音", "preampDb": -2.0, "gains": [1.5, 1.2, 0.4, -0.3, 0.0, 0.4, 0.8, 1.4, 2.0, 1.8]},
        {"id": "vocal_warm", "category": "basic", "name": "人声温润 (Vocal)", "desc": "中频密度增强，适度柔化 4-8kHz 齿音", "preampDb": -2.0, "gains": [0.5, 1.0, 1.4, 1.2, 0.8, 1.5, 1.8, -1.0, -1.2, 0.4]},
        {"id": "electronic", "category": "basic", "name": "电子舞曲 (Electronic)", "desc": "强力极低频下潜与通透高频瞬态能量", "preampDb": -4.2, "gains": [4.2, 3.6, 1.4, -0.8, -0.6, 0.2, 1.2, 2.0, 2.4, 1.8]},
        {"id": "acoustic", "category": "basic", "name": "民谣原声 (Acoustic)", "desc": "突出木吉他拨弦质感与自然人声呼吸感", "preampDb": -2.0, "gains": [0.8, 1.0, 0.8, 0.4, 0.6, 1.0, 1.4, 1.2, 1.8, 1.2]},
        {"id": "bass_punch", "category": "basic", "name": "低频氛围 (Deep Bass)", "desc": "31-125Hz 弹性低频增强，氛围浓郁", "preampDb": -4.0, "gains": [4.0, 3.5, 2.0, 0.4, -0.5, 0.0, 0.6, 1.0, 0.8, 0.5]},
        {"id": "late_night", "category": "basic", "name": "深夜柔听 (Late Night)", "desc": "小音量等响度补偿，柔化高频不累耳", "preampDb": -2.2, "gains": [2.2, 1.8, 0.8, 0.2, 0.0, 0.4, 0.2, -1.2, -1.6, -1.0]},
        {"id": "harman_iem", "category": "basic", "name": "Harman 2019 入耳 (IEM)", "desc": "适度极低频下潜与 3kHz 人声自然聚焦", "preampDb": -3.0, "gains": [2.8, 2.2, 0.8, -0.5, -0.4, 0.5, 1.8, 2.2, 0.5, -0.8]},
        {"id": "harman_oe", "category": "basic", "name": "Harman 头戴发烧 (Over-Ear)", "desc": "宽厚低频骨架 + 清澈空气感延伸", "preampDb": -2.5, "gains": [2.5, 2.0, 0.5, -0.6, 0.0, 0.6, 1.4, 1.2, 0.8, 0.5]},
        {"id": "shanling_m7", "category": "basic", "name": "山灵 M7 润泽微调", "desc": "模拟 AKM/ESS 润泽模拟味，柔和耐听不刺耳", "preampDb": -1.5, "gains": [1.2, 1.5, 0.8, 0.4, 0.2, 0.6, 0.5, -0.6, 0.4, 1.0]},
    ])
}

fn find_peq_preset(id: &str) -> Option<(String, f64, [f64; 10])> {
    let presets = peq_presets();
    for item in util::as_arr(Some(&presets)) {
        if util::s(item, "id") == id {
            let mut g = [0.0f64; 10];
            for (i, v) in util::as_arr(item.get("gains")).iter().take(10).enumerate() {
                g[i] = num(Some(v)).unwrap_or(0.0);
            }
            return Some((util::s(item, "name"), util::f(item, "preampDb", 0.0), g));
        }
    }
    None
}

fn acoustic_blend_eq(base_id: &str, genre: &str, classical: bool, pref: &str) -> (String, String, f64, [f64; 10]) {
    let (base_name, _base_pre, mut gains) = find_peq_preset(base_id)
        .unwrap_or_else(|| ("原音直通".into(), 0.0, [0.0; 10]));
    let g_low = genre.to_lowercase();
    let p_low = pref.to_lowercase();
    let (style, mut delta): (&str, [f64; 10]) = if classical || g_low.contains("classical") || g_low.contains("古典") || g_low.contains("交响") || g_low.contains("室内乐") {
        ("AI 古典厅堂平衡", [0.8, 0.6, 0.2, -0.2, 0.0, 0.2, 0.4, 0.6, 1.0, 1.0])
    } else if g_low.contains("rock") || g_low.contains("metal") || g_low.contains("punk") || g_low.contains("摇滚") || g_low.contains("金属") {
        ("AI 摇滚动态冲击", [1.4, 1.2, 0.2, -0.8, -0.4, 0.4, 1.0, 1.2, 0.8, 0.4])
    } else if g_low.contains("jazz") || g_low.contains("blues") || g_low.contains("爵士") || g_low.contains("蓝调") {
        ("AI 爵士醇厚氛围", [0.8, 1.0, 0.6, 0.3, 0.1, 0.5, 0.6, 0.2, 0.8, 0.8])
    } else if g_low.contains("electronic") || g_low.contains("edm") || g_low.contains("techno") || g_low.contains("house") || g_low.contains("电音") || g_low.contains("电子") {
        ("AI 电子深潜能量", [2.0, 1.6, 0.5, -0.5, -0.4, 0.0, 0.6, 1.0, 1.2, 0.8])
    } else if g_low.contains("folk") || g_low.contains("acoustic") || g_low.contains("民谣") || g_low.contains("原声") || g_low.contains("吉他") {
        ("AI 原声自然泛音", [0.4, 0.6, 0.4, 0.2, 0.4, 0.8, 1.0, 0.6, 1.0, 0.6])
    } else {
        ("AI 均衡人声乐感", [0.8, 0.8, 0.4, 0.0, 0.2, 0.6, 0.8, 0.2, 0.4, 0.4])
    };
    if p_low.contains("人声") || p_low.contains("女声") || p_low.contains("vocal") {
        delta[4] += 0.6; delta[5] += 1.2; delta[6] += 1.0; delta[7] -= 0.6;
    }
    if p_low.contains("低频") || p_low.contains("低音") || p_low.contains("bass") {
        if p_low.contains("收紧") || p_low.contains("少") || p_low.contains("减") {
            delta[0] -= 1.0; delta[1] -= 1.2; delta[2] -= 1.0;
        } else {
            delta[0] += 1.8; delta[1] += 1.4; delta[2] += 0.6;
        }
    }
    if p_low.contains("柔") || p_low.contains("不刺") || p_low.contains("暖") || p_low.contains("齿音") {
        delta[7] -= 1.4; delta[8] -= 1.6; delta[2] += 0.5; delta[3] += 0.5;
    }
    if p_low.contains("亮") || p_low.contains("通透") || p_low.contains("空气") || p_low.contains("解析") {
        delta[7] += 0.8; delta[8] += 1.4; delta[9] += 1.2;
    }
    let mut max_g = 0.0f64;
    for i in 0..10 {
        gains[i] = util::py_round_n((gains[i] + delta[i]).clamp(-10.0, 10.0), 1);
        if gains[i] > max_g { max_g = gains[i]; }
    }
    let preamp = util::py_round_n((-max_g).clamp(-10.0, 0.0), 1);
    let reason = if pref.is_empty() {
        format!("基于「{}」结合当前曲风智能叠合微调，保证动态不削波。", base_name)
    } else {
        format!("基于「{}」按「{}」偏好完成 10 段声学微调。", base_name, util::clip(pref, 24))
    };
    (style.to_string(), reason, preamp, gains)
}

fn parse_ai_eq_json(text: &str) -> Option<(String, String, f64, [f64; 10])> {
    let start = text.find('{')?;
    let end = text.rfind('}')?;
    if end <= start { return None; }
    let v: Value = serde_json::from_str(&text[start..=end]).ok()?;
    let arr = v.get("gains")?.as_array()?;
    if arr.len() != 10 { return None; }
    let mut gains = [0.0f64; 10];
    let mut max_g = 0.0f64;
    for (i, x) in arr.iter().enumerate() {
        let g = util::py_round_n(num(Some(x))?.clamp(-10.0, 10.0), 1);
        gains[i] = g;
        if g > max_g { max_g = g; }
    }
    let raw_pre = num(v.get("preampDb")).unwrap_or(-max_g);
    let preamp = util::py_round_n(raw_pre.min(-max_g + 0.5).clamp(-12.0, 0.0), 1);
    let style = util::or(util::clip(&util::st(&v, "style"), 28), "AI 智能调音");
    let reason = util::or(util::clip(&util::st(&v, "reason"), 120), "已根据当前曲目与耳机声学特征完成 10 段均衡微调。");
    Some((style, reason, preamp, gains))
}

fn default_band_type(idx: usize, total: usize) -> &'static str {
    if idx == 0 {
        "lowshelf"
    } else if idx + 1 == total {
        "highshelf"
    } else {
        "peaking"
    }
}

fn normalize_band_type(raw: &str, idx: usize, total: usize) -> &'static str {
    match raw.trim().to_lowercase().as_str() {
        "lowshelf" | "ls" | "lsc" | "lsq" => "lowshelf",
        "highshelf" | "hs" | "hsc" | "hsq" => "highshelf",
        "lowpass" | "lp" | "lpq" => "lowpass",
        "highpass" | "hp" | "hpq" => "highpass",
        "peaking" | "pk" | "peak" => "peaking",
        _ => default_band_type(idx, total),
    }
}

fn biquad_mag_db(filter_type: &str, fc: f64, gain_db: f64, q: f64, freq: f64, fs: f64) -> f64 {
    if gain_db.abs() < 1e-4 && matches!(filter_type, "peaking" | "lowshelf" | "highshelf") {
        return 0.0;
    }
    let fc = fc.clamp(10.0, fs * 0.48);
    let q = q.clamp(0.1, 20.0);
    let w0 = 2.0 * std::f64::consts::PI * fc / fs;
    let cw0 = w0.cos();
    let sw0 = w0.sin();
    let a = 10.0f64.powf(gain_db / 40.0);
    let alpha = sw0 / (2.0 * q);
    let (b0, b1, b2, a0, a1, a2) = match filter_type {
        "lowshelf" => {
            let s = 2.0 * a.sqrt() * alpha;
            (
                a * ((a + 1.0) - (a - 1.0) * cw0 + s),
                2.0 * a * ((a - 1.0) - (a + 1.0) * cw0),
                a * ((a + 1.0) - (a - 1.0) * cw0 - s),
                (a + 1.0) + (a - 1.0) * cw0 + s,
                -2.0 * ((a - 1.0) + (a + 1.0) * cw0),
                (a + 1.0) + (a - 1.0) * cw0 - s,
            )
        }
        "highshelf" => {
            let s = 2.0 * a.sqrt() * alpha;
            (
                a * ((a + 1.0) + (a - 1.0) * cw0 + s),
                -2.0 * a * ((a - 1.0) + (a + 1.0) * cw0),
                a * ((a + 1.0) + (a - 1.0) * cw0 - s),
                (a + 1.0) - (a - 1.0) * cw0 + s,
                2.0 * ((a - 1.0) - (a + 1.0) * cw0),
                (a + 1.0) - (a - 1.0) * cw0 - s,
            )
        }
        "lowpass" => {
            let c = (1.0 - cw0) * 0.5;
            (c, 1.0 - cw0, c, 1.0 + alpha, -2.0 * cw0, 1.0 - alpha)
        }
        "highpass" => {
            let c = (1.0 + cw0) * 0.5;
            (c, -(1.0 + cw0), c, 1.0 + alpha, -2.0 * cw0, 1.0 - alpha)
        }
        _ => (
            1.0 + alpha * a,
            -2.0 * cw0,
            1.0 - alpha * a,
            1.0 + alpha / a,
            -2.0 * cw0,
            1.0 - alpha / a,
        ),
    };
    let w = 2.0 * std::f64::consts::PI * freq / fs;
    let cw = w.cos();
    let sw = w.sin();
    let c2w = (2.0 * w).cos();
    let s2w = (2.0 * w).sin();
    let num_re = b0 + b1 * cw + b2 * c2w;
    let num_im = -(b1 * sw + b2 * s2w);
    let den_re = a0 + a1 * cw + a2 * c2w;
    let den_im = -(a1 * sw + a2 * s2w);
    let mag2 = (num_re * num_re + num_im * num_im) / (den_re * den_re + den_im * den_im).max(1e-18);
    10.0 * mag2.max(1e-18).log10()
}

/// Evaluate exact worst-case cascaded biquad peak gain (in dB) across 20 Hz–20 kHz,
/// preventing inter-band summation clipping (e.g. adjacent 31Hz + 62Hz boosts).
pub fn compute_peq_peak_db(bands: &[Value]) -> f64 {
    if bands.is_empty() {
        return 0.0;
    }
    let total = bands.len();
    let mut parsed: Vec<(&str, f64, f64, f64)> = Vec::with_capacity(total);
    for (i, b) in bands.iter().enumerate() {
        let f = num(b.get("freq")).unwrap_or_else(|| PEQ_FREQS.get(i).copied().unwrap_or(1000) as f64);
        let g = num(b.get("gainDb").or(b.get("gain"))).unwrap_or(0.0);
        let q = num(b.get("q")).unwrap_or(1.41);
        let ft = normalize_band_type(&util::s(b, "type"), i, total);
        parsed.push((ft, f, g, q));
    }
    let mut max_db = 0.0f64;
    let steps = 200usize;
    let log_min = 20.0f64.ln();
    let log_max = 20000.0f64.ln();
    for s in 0..=steps {
        let freq = (log_min + (log_max - log_min) * (s as f64 / steps as f64)).exp();
        let mut sum = 0.0f64;
        for &(ft, fc, g, q) in &parsed {
            sum += biquad_mag_db(ft, fc, g, q, freq, 48000.0);
        }
        if sum > max_db {
            max_db = sum;
        }
    }
    util::py_round_n(max_db, 1)
}

/// Parse standard EqualizerAPO / AutoEQ `.txt` format into parametric bands + preamp.
pub fn parse_autoeq_txt(text: &str) -> Result<(f64, Vec<Value>), String> {
    static PREAMP_RE: LazyLock<Regex> = LazyLock::new(|| rx(r"(?i)preamp\s*:\s*([+-]?\d+(?:\.\d+)?)\s*db"));
    static FILTER_RE: LazyLock<Regex> = LazyLock::new(|| {
        rx(r"(?i)filter\s+\d+\s*:\s*(on|off)\s+(pk|lsc|hsc|lsq|hsq|ls|hs|lpq|hpq|lp|hp)\s+fc\s+(\d+(?:\.\d+)?)\s*hz(?:\s+gain\s+([+-]?\d+(?:\.\d+)?)\s*db)?(?:\s+q\s+(\d+(?:\.\d+)?))?")
    });
    let mut preamp: Option<f64> = None;
    let mut bands: Vec<Value> = Vec::new();
    for line in text.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        if let Some(c) = PREAMP_RE.captures(trimmed) {
            if let Ok(v) = c[1].parse::<f64>() {
                preamp = Some(util::py_round_n(v, 1).clamp(-18.0, 6.0));
            }
            continue;
        }
        if let Some(c) = FILTER_RE.captures(trimmed) {
            if !c[1].eq_ignore_ascii_case("on") {
                continue;
            }
            let ftype = normalize_band_type(&c[2], bands.len(), 10);
            let fc = c[3].parse::<f64>().unwrap_or(1000.0).clamp(20.0, 20000.0);
            let gain = c.get(4).and_then(|m| m.as_str().parse::<f64>().ok()).unwrap_or(0.0).clamp(-18.0, 18.0);
            let q = c.get(5).and_then(|m| m.as_str().parse::<f64>().ok()).unwrap_or(0.71).clamp(0.1, 20.0);
            bands.push(json!({
                "type": ftype,
                "freq": util::jf(util::py_round_n(fc, 1)),
                "gainDb": util::jf(util::py_round_n(gain, 1)),
                "q": util::jf(util::py_round_n(q, 2)),
            }));
            if bands.len() >= 20 {
                break;
            }
        }
    }
    if bands.is_empty() {
        return Err("未解析到有效的 EqualizerAPO / AutoEQ 滤波器行（示例：Filter 1: ON PK Fc 105 Hz Gain 3.4 dB Q 0.71）".into());
    }
    let peak = compute_peq_peak_db(&bands);
    let safe_pre = util::py_round_n((-peak - 0.2).clamp(-18.0, 0.0), 1);
    let final_pre = preamp.map(|p| p.min(safe_pre)).unwrap_or(safe_pre);
    Ok((final_pre, bands))
}

fn flat_bands() -> Value {
    Value::Array(
        PEQ_FREQS
            .iter()
            .enumerate()
            .map(|(i, f)| json!({"type": default_band_type(i, PEQ_FREQS.len()), "freq": f, "gainDb": 0.0, "q": 1.41}))
            .collect(),
    )
}

fn normalize_bands_array(raw: &[Value]) -> Value {
    let total = raw.len().clamp(1, 20);
    Value::Array(
        raw.iter()
            .take(20)
            .enumerate()
            .map(|(i, item)| {
                let bi = if item.is_object() { item.clone() } else { json!({}) };
                let default_f = PEQ_FREQS.get(i).copied().unwrap_or(1000) as f64;
                let freq = num(bi.get("freq")).unwrap_or(default_f).clamp(20.0, 20000.0);
                let g = num(bi.get("gainDb").or(bi.get("gain"))).unwrap_or(0.0).clamp(-18.0, 18.0);
                let q = num(bi.get("q")).unwrap_or(1.41).clamp(0.1, 20.0);
                let ft = normalize_band_type(&util::s(&bi, "type"), i, total);
                json!({
                    "type": ft,
                    "freq": util::jf(util::py_round_n(freq, 1)),
                    "gainDb": util::jf(util::py_round_n(g, 1)),
                    "q": util::jf(util::py_round_n(q, 2)),
                })
            })
            .collect(),
    )
}

fn num(v: Option<&Value>) -> Option<f64> {
    match v {
        Some(Value::Number(n)) => n.as_f64(),
        Some(Value::String(s)) => s.trim().parse().ok(),
        Some(Value::Bool(b)) => Some(*b as i64 as f64),
        _ => None,
    }
}

pub fn peq_handle(store: &Store, ai: Option<&crate::ai::Ai>, body: &Value, username: &str) -> ApiResult<Value> {
    let uname = { let u = username.trim().to_lowercase(); if u.is_empty() { "default".to_string() } else { u } };
    let key = format!("peq_v1:{uname}");
    let action = { let a = util::st(body, "action").to_lowercase(); if a.is_empty() { "get".to_string() } else { a } };
    let raw = { let r = store.get_kv(&key, ""); if r.is_empty() { store.get_kv("peq_v1:default", "") } else { r } };
    let mut cur = json!({"enabled": false, "presetId": "flat", "preampDb": 0.0, "bands": flat_bands(), "customPresets": [], "updatedAt": 0});
    if let Ok(Value::Object(loaded)) = serde_json::from_str::<Value>(&raw) {
        for (k, v) in loaded {
            cur[k] = v;
        }
    }
    if !matches!(cur.get("bands"), Some(Value::Array(b)) if !b.is_empty() && b.len() <= 20) {
        cur["bands"] = flat_bands();
    }
    if !cur.get("customPresets").map(Value::is_array).unwrap_or(false) {
        cur["customPresets"] = json!([]);
    }
    let save = |cur: &Value| store.set_kv(&key, &util::to_json(cur));
    match action.as_str() {
        "save" => {
            let enabled = util::truthy(body.get("enabled").unwrap_or(cur.get("enabled").unwrap_or(&Value::Bool(false))));
            let preset = {
                let p = util::s(body, "presetId");
                let p = if p.is_empty() { util::s(&cur, "presetId") } else { p };
                util::clip(if p.is_empty() { "custom" } else { &p }, 48)
            };
            let bands: Value = match (body.get("bands"), body.get("gains")) {
                (Some(Value::Array(b)), _) if !b.is_empty() && b.len() <= 20 => normalize_bands_array(b),
                (_, Some(Value::Array(g))) if g.len() == PEQ_FREQS.len() => Value::Array(
                    PEQ_FREQS
                        .iter()
                        .enumerate()
                        .map(|(i, f)| {
                            json!({
                                "type": default_band_type(i, PEQ_FREQS.len()),
                                "freq": f,
                                "gainDb": util::jf(num(Some(&g[i])).map(|v| util::py_round_n(v, 1).clamp(-18.0, 18.0)).unwrap_or(0.0)),
                                "q": 1.41,
                            })
                        })
                        .collect(),
                ),
                _ => cur["bands"].clone(),
            };
            let auto_preamp = util::b(body, "autoPreamp");
            let peak_db = compute_peq_peak_db(util::as_arr(Some(&bands)));
            let preamp = if auto_preamp {
                util::py_round_n((-peak_db - 0.2).clamp(-18.0, 0.0), 1)
            } else {
                num(body.get("preampDb").or(cur.get("preampDb")))
                    .map(|v| util::py_round_n(v, 1).clamp(-18.0, 6.0))
                    .unwrap_or(0.0)
            };
            cur["enabled"] = json!(enabled);
            cur["presetId"] = json!(preset);
            cur["preampDb"] = util::jf(preamp);
            cur["bands"] = bands;
            cur["updatedAt"] = json!(util::now_secs());
            save(&cur);
        }
        "import-autoeq" => {
            let txt = util::s(body, "text");
            let (preamp, bands) = parse_autoeq_txt(&txt).map_err(ApiError::bad)?;
            let pname = util::clip(&util::or(util::st(body, "name"), "AutoEQ 导入曲线"), 40);
            let pid = format!("autoeq_imp_{}", util::now_secs());
            let gains: Vec<Value> = bands.iter().map(|b| util::jf(util::f(b, "gainDb", 0.0))).collect();
            let mut customs: Vec<Value> = util::as_arr(cur.get("customPresets")).iter().filter(|p| util::s(p, "name") != pname).cloned().collect();
            customs.push(json!({
                "id": pid,
                "name": pname,
                "desc": format!("AutoEQ 导入 · {} 段参数均衡", bands.len()),
                "preampDb": util::jf(preamp),
                "gains": gains,
                "bands": bands,
            }));
            let start = customs.len().saturating_sub(24);
            cur["customPresets"] = Value::Array(customs[start..].to_vec());
            cur["enabled"] = json!(true);
            cur["presetId"] = json!(pid);
            cur["preampDb"] = util::jf(preamp);
            cur["bands"] = Value::Array(bands);
            cur["updatedAt"] = json!(util::now_secs());
            save(&cur);
        }
        "save-preset" => {
            let pname = util::clip(&util::st(body, "name"), 40);
            if pname.is_empty() {
                return util::fail(400, "预设名称不能为空");
            }
            let pid = format!("custom_{}", util::now_secs());
            let saved_bands: Value = match body.get("bands") {
                Some(Value::Array(b)) if !b.is_empty() && b.len() <= 20 => normalize_bands_array(b),
                _ => cur["bands"].clone(),
            };
            let mut gains: Vec<Value> = util::as_arr(Some(&saved_bands)).iter().map(|b| util::jf(util::f(b, "gainDb", 0.0))).collect();
            if let Some(Value::Array(g)) = body.get("gains") {
                if g.len() == PEQ_FREQS.len() {
                    gains = g.iter().map(|x| util::jf(util::py_round_n(num(Some(x)).unwrap_or(0.0), 1).clamp(-18.0, 18.0))).collect();
                }
            }
            let peak_db = compute_peq_peak_db(util::as_arr(Some(&saved_bands)));
            let preamp = num(body.get("preampDb").or(cur.get("preampDb")))
                .map(|v| util::py_round_n(v, 1).clamp(-18.0, 6.0))
                .unwrap_or_else(|| util::py_round_n((-peak_db - 0.2).clamp(-18.0, 0.0), 1));
            let mut customs: Vec<Value> = util::as_arr(cur.get("customPresets")).iter().filter(|p| util::s(p, "name") != pname).cloned().collect();
            customs.push(json!({"id": pid, "name": pname, "desc": "用户自定义参数均衡", "preampDb": util::jf(preamp), "gains": gains, "bands": saved_bands}));
            let start = customs.len().saturating_sub(24);
            cur["customPresets"] = Value::Array(customs[start..].to_vec());
            cur["presetId"] = json!(pid);
            cur["updatedAt"] = json!(util::now_secs());
            save(&cur);
        }
        "delete-preset" => {
            let pid = util::st(body, "presetId");
            let kept: Vec<Value> = util::as_arr(cur.get("customPresets")).iter().filter(|p| util::s(p, "id") != pid).cloned().collect();
            cur["customPresets"] = Value::Array(kept);
            cur["updatedAt"] = json!(util::now_secs());
            save(&cur);
        }
        "ai-tune" => {
            let title = util::st(body, "title");
            let artist = util::st(body, "artist");
            let album = util::st(body, "album");
            let genre = util::st(body, "genre");
            let classical = util::truthy(body.get("classical").unwrap_or(&Value::Bool(false)));
            let preference = util::st(body, "preference");
            let base_id = {
                let b = util::st(body, "headphoneId");
                if !b.is_empty() && b != "ai_smart" {
                    b
                } else {
                    let cur_pid = util::s(&cur, "presetId");
                    if cur_pid == "ai_smart" {
                        util::s(&cur, "aiBaseHeadphoneId")
                    } else {
                        cur_pid
                    }
                }
            };
            let base_info = find_peq_preset(&base_id);
            let mut ai_result: Option<(String, String, f64, [f64; 10])> = None;
            let mut source = "acoustic";
            if let Some(ai_client) = ai {
                let hp_desc = match &base_info {
                    Some((n, pre, g)) => format!("{}（基准 Preamp {:.1} dB，10段基准 {:?}）", n, pre, g),
                    None => "通用直出耳机（基准平直 0 dB）".to_string(),
                };
                let prompt = format!(
                    "你是资深母带与耳机声学工程师。请为当前播放曲目与耳机生成一套高保真、克制自然不失真的 10 段 EQ 曲线（频点固定为 31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000 Hz）。\n\
                     当前耳机：{hp_desc}\n\
                     当前曲目：{title} | 艺人：{artist} | 专辑：{album} | 流派：{genre} | 古典：{classical}\n\
                     听众偏好：{pref}\n\
                     要求：\n\
                     1. 在当前耳机基准曲线上做克制合理的声学叠合（每个频段最终增益范围 -8.0 到 +8.0 dB，保留 1 位小数）；\n\
                     2. preampDb 必须设为负值以防数字削波（不高于 -max(gains)）；\n\
                     3. 仅输出 JSON：{{\"style\":\"8字内调音风格名\",\"reason\":\"35字内专业中文说明\",\"preampDb\":-3.0,\"gains\":[10个数字]}}",
                    pref = if preference.is_empty() { "自然平衡、耐听高解析" } else { &preference },
                );
                let req = json!({
                    "messages": [{"role": "user", "content": prompt}],
                    "temperature": 0.25,
                    "max_tokens": 450
                });
                if let Ok(resp) = ai_client.complete(&req) {
                    let reply = crate::ai::reply_text(&resp);
                    if let Some(parsed) = parse_ai_eq_json(&reply) {
                        ai_result = Some(parsed);
                        source = "ai";
                    }
                }
            }
            let (style, reason, preamp, gains) = ai_result
                .unwrap_or_else(|| acoustic_blend_eq(&base_id, &genre, classical, &preference));
            let bands_vec: Vec<Value> = PEQ_FREQS
                .iter()
                .enumerate()
                .map(|(i, f)| json!({"type": default_band_type(i, PEQ_FREQS.len()), "freq": f, "gainDb": util::jf(gains[i]), "q": 1.41}))
                .collect();
            let cascaded_peak = compute_peq_peak_db(&bands_vec);
            let safe_preamp = preamp.min(util::py_round_n((-cascaded_peak - 0.2).clamp(-18.0, 0.0), 1));
            cur["enabled"] = json!(true);
            cur["presetId"] = json!("ai_smart");
            cur["preampDb"] = util::jf(safe_preamp);
            cur["bands"] = Value::Array(bands_vec);
            cur["aiStyle"] = json!(style);
            cur["aiReason"] = json!(reason);
            cur["aiBaseHeadphoneId"] = json!(base_id);
            cur["updatedAt"] = json!(util::now_secs());
            save(&cur);
            return Ok(json!({
                "ok": true,
                "profile": cur,
                "recommendedPreampDb": util::jf(util::py_round_n((-cascaded_peak - 0.2).clamp(-18.0, 0.0), 1)),
                "presets": peq_presets(),
                "ai": {"style": style, "reason": reason, "source": source}
            }));
        }
        _ => {}
    }
    let rec_peak = compute_peq_peak_db(util::as_arr(cur.get("bands")));
    let rec_pre = util::py_round_n((-rec_peak - 0.2).clamp(-18.0, 0.0), 1);
    Ok(json!({"ok": true, "profile": cur, "recommendedPreampDb": util::jf(rec_pre), "presets": peq_presets()}))
}

// ==========================================================================================
// AI lyrics translation
// ==========================================================================================

static LRC_TIME: LazyLock<Regex> = LazyLock::new(|| rx(r"\[(\d{1,4}):(\d{2})(?:[.:](\d{1,3}))?[^\]]{0,6}\]"));
static LRC_CREDIT: LazyLock<Regex> = LazyLock::new(|| rx(r"^[^:：]{1,14}[:：]"));
static NUMBERED_LINE: LazyLock<Regex> = LazyLock::new(|| rx(r"^\s*(\d+)\s*[|｜:：\.\-、]\s*(.+?)\s*$"));
static WS: LazyLock<Regex> = LazyLock::new(|| rx(r"\s+"));

fn time_tags(s: &str) -> Vec<regex::Captures<'_>> {
    LRC_TIME.captures_iter(s).collect()
}

/// Leading timestamp run: (prefix end, content after last tag) when the line starts with a tag.
fn split_tags(s: &str) -> Option<(Vec<regex::Captures<'_>>, usize)> {
    let caps = time_tags(s);
    let first = caps.first()?.get(0)?;
    if first.start() != 0 {
        return None;
    }
    let end = caps.last().unwrap().get(0).unwrap().end();
    Some((caps, end))
}

pub fn strip_existing_translations(lrc: &str) -> String {
    let mut out: Vec<String> = Vec::new();
    let mut last_ts: Option<String> = None;
    let mut last_kept = false;
    for raw in lrc.lines() {
        let s = raw.trim();
        match split_tags(s) {
            Some((caps, end)) => {
                let prefix = &s[..end];
                let content = s[end..].trim();
                if content.is_empty() {
                    continue;
                }
                if caps.len() == 1 && last_ts.as_deref() == Some(prefix) && last_kept {
                    last_kept = false;
                    continue;
                }
                last_ts = Some(prefix.to_string());
                last_kept = true;
                out.push(s.to_string());
            }
            None => {
                last_ts = None;
                last_kept = false;
                out.push(raw.to_string());
            }
        }
    }
    out.join("\n").trim().to_string()
}

pub fn has_bilingual(lrc: &str) -> bool {
    let mut seen: HashMap<String, String> = HashMap::new();
    let mut pairs = 0;
    for raw in lrc.lines() {
        let s = raw.trim();
        let Some((caps, end)) = split_tags(s) else { continue };
        let content = s[end..].trim();
        if content.is_empty() {
            continue;
        }
        for c in caps {
            let mm: i64 = c[1].parse().unwrap_or(0);
            let ss: i64 = c[2].parse().unwrap_or(0);
            let frac = c.get(3).map(|m| m.as_str()).unwrap_or("00");
            let key = format!("{mm:02}:{ss:02}.{}", &frac[..frac.len().min(2)]);
            match seen.get(&key) {
                Some(prev) if prev != content => {
                    pairs += 1;
                    if pairs >= 2 {
                        return true;
                    }
                }
                Some(_) => {}
                None => {
                    seen.insert(key, content.to_string());
                }
            }
        }
    }
    false
}

pub fn norm_key(t: &str) -> String {
    WS.replace_all(t.trim(), " ").to_lowercase()
}

pub fn merge_translations(lrc: &str, map: &Map<String, Value>) -> String {
    if lrc.is_empty() || map.is_empty() {
        return lrc.to_string();
    }
    let tr = |content: &str| map.get(&norm_key(content)).map(util::py_str).unwrap_or_default().trim().to_string();
    let any_ts = LRC_TIME.is_match(lrc);
    let mut out: Vec<String> = Vec::new();
    for raw in lrc.lines() {
        let s = raw.trim();
        if s.is_empty() {
            continue;
        }
        match split_tags(s) {
            Some((caps, end)) => {
                let content = s[end..].trim();
                if content.is_empty() {
                    continue;
                }
                let t = tr(content);
                if caps.len() == 1 {
                    out.push(s.to_string());
                    if !t.is_empty() && t != content {
                        out.push(format!("{}{t}", &s[..caps[0].get(0).unwrap().end()]));
                    }
                } else {
                    for c in &caps {
                        let tag = &c[0];
                        out.push(format!("{tag}{content}"));
                        if !t.is_empty() && t != content {
                            out.push(format!("{tag}{t}"));
                        }
                    }
                }
            }
            None => {
                out.push(s.to_string());
                if !any_ts && !s.starts_with('[') {
                    let t = tr(s);
                    if !t.is_empty() && t != s {
                        out.push(t);
                    }
                }
            }
        }
    }
    out.join("\n")
}

fn lrc_hash(lrc: &str) -> String {
    util::sha256_hex(lrc.trim())[..16].to_string()
}

pub fn attach_cached_translation(store: &Store, tid: i64, res: Value) -> Value {
    let Value::Object(mut out) = res else { return res };
    let o = Value::Object(out.clone());
    let base = { let s = util::s(&o, "subtitles"); if s.is_empty() { util::s(&o, "lyrics") } else { s } }.trim().to_string();
    if base.is_empty() {
        out.insert("hasTranslation".into(), json!(false));
        out.insert("translationSource".into(), json!(""));
        return Value::Object(out);
    }
    if has_bilingual(&base) {
        out.insert("hasTranslation".into(), json!(true));
        out.insert("translationSource".into(), json!("lrc"));
        return Value::Object(out);
    }
    let cached = store.get_kv_json(&format!("lrc_tr_v1:{tid}:{}", lrc_hash(&base)));
    if let Some(Value::Object(map)) = cached.get("map") {
        if !map.is_empty() {
            let merged = merge_translations(&base, map);
            let had_subs = util::b(&o, "subtitles");
            out.insert("lyrics".into(), json!(merged));
            if had_subs || LRC_TIME.is_match(&merged) {
                out.insert("subtitles".into(), json!(merged));
            }
            out.insert("hasTranslation".into(), json!(true));
            out.insert("translationSource".into(), json!("ai"));
            return Value::Object(out);
        }
    }
    out.insert("hasTranslation".into(), json!(false));
    out.insert("translationSource".into(), json!(""));
    Value::Object(out)
}

pub fn translate_lyrics(store: &Store, hub: &StreamingHub, ai: &Ai, tid: i64, raw_lrc: &str, force: bool) -> ApiResult<Value> {
    let mut base = raw_lrc.trim().to_string();
    if base.is_empty() && tid < 0 {
        let r = store.read_lyrics(tid, false);
        base = { let s = util::s(&r, "subtitles"); if s.is_empty() { util::s(&r, "lyrics") } else { s } }.trim().to_string();
    } else if base.is_empty() && tid > 0 {
        let r = match classify_online_track_id(tid).0 {
            "tidal" => hub.tidal_lyrics(tid),
            "netease" => hub.netease_lyrics(tid),
            _ => json!({}),
        };
        base = { let s = util::s(&r, "subtitles"); if s.is_empty() { util::s(&r, "lyrics") } else { s } }.trim().to_string();
    }
    if base.is_empty() {
        return util::fail(404, "当前曲目暂无可翻译的歌词");
    }
    let clean = if has_bilingual(&base) { strip_existing_translations(&base) } else { base };
    let kv_key = format!("lrc_tr_v1:{tid}:{}", lrc_hash(&clean));
    let done = |map: &Map<String, Value>, cached: bool| {
        let merged = merge_translations(&clean, map);
        json!({
            "ok": true, "lyrics": merged, "subtitles": if LRC_TIME.is_match(&merged) { merged.clone() } else { String::new() },
            "hasTranslation": true, "translationSource": "ai", "translatedCount": map.len(), "cached": cached,
        })
    };
    if !force {
        if let Some(Value::Object(map)) = store.get_kv_json(&kv_key).get("map") {
            if !map.is_empty() {
                return Ok(done(map, true));
            }
        }
    }
    let mut lines: Vec<String> = Vec::new();
    let mut seen = HashSet::new();
    for raw in clean.lines() {
        let s = raw.trim();
        if s.is_empty() {
            continue;
        }
        let content = match split_tags(s) {
            Some((_, end)) => s[end..].trim().to_string(),
            None if s.starts_with('[') && s.ends_with(']') => continue,
            None => s.to_string(),
        };
        if content.chars().count() < 2 {
            continue;
        }
        if re_match(&LRC_CREDIT, &content).is_some() && content.chars().count() < 36 {
            continue;
        }
        if seen.insert(norm_key(&content)) {
            lines.push(content);
            if lines.len() >= 160 {
                break;
            }
        }
    }
    if lines.is_empty() {
        return util::fail(400, "未找到可翻译的歌词正文");
    }
    let mut map = Map::new();
    for batch in lines.chunks(75) {
        let numbered = batch.iter().enumerate().map(|(i, l)| format!("{}|{l}", i + 1)).collect::<Vec<_>>().join("\n");
        let prompt = format!(
            "把下面这首歌的歌词逐行翻译成自然、贴合歌意的简体中文（像中文歌词一样简洁优雅）。\n严格要求：\n1. 每一行必须严格按照「编号|中文译文」格式输出，编号与输入一一对应，不要合并或遗漏任何一行。\n2. 如果某一行本来就是中文，或者只是人名/纯语气词，直接保留或微调润色即可。\n3. 不要输出任何解释、标题或 Markdown 代码块，只输出编号与译文。\n\n{numbered}"
        );
        let res = ai.complete(&json!({
            "messages": [
                {"role": "system", "content": "你是专业音乐歌词翻译官，擅长将外文歌词译为自然优美的简体中文。"},
                {"role": "user", "content": prompt},
            ],
            "temperature": 0.3, "max_tokens": 3500,
        }))?;
        let reply = { let c = util::s(&res, "content"); if c.is_empty() { util::s(&res, "reply") } else { c } };
        for line in reply.trim().lines() {
            let Some(m) = re_match(&NUMBERED_LINE, line) else { continue };
            let idx: usize = match m[1].parse::<usize>() {
                Ok(v) if v >= 1 => v - 1,
                _ => continue,
            };
            let zh = m[2].trim();
            if idx < batch.len() && !zh.is_empty() && norm_key(zh) != norm_key(&batch[idx]) {
                map.insert(norm_key(&batch[idx]), json!(zh));
            }
        }
    }
    if map.is_empty() {
        return util::fail(502, "AI 未返回有效译文，请确认歌词为外文或稍后重试");
    }
    store.set_kv(&kv_key, &util::to_json(&json!({"map": map, "updatedAt": util::now_secs()})));
    Ok(done(&map, false))
}

/// Allow `ApiError` construction helpers to be referenced from this module's callers.
pub fn not_found(msg: &str) -> ApiError {
    ApiError::not_found(msg)
}

/// Keep a stable handle type for shared services.
pub type Shared<T> = Arc<T>;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lrc_translation_merge() {
        let lrc = "[00:01.00]Hello world\n[00:02.00]Bye";
        let mut m = Map::new();
        m.insert("hello world".into(), json!("你好世界"));
        assert_eq!(merge_translations(lrc, &m), "[00:01.00]Hello world\n[00:01.00]你好世界\n[00:02.00]Bye");
        let bi = "[00:01.00]A\n[00:01.00]甲\n[00:02.00]B\n[00:02.00]乙";
        assert!(has_bilingual(bi));
        assert_eq!(strip_existing_translations(bi), "[00:01.00]A\n[00:02.00]B");
    }

    #[test]
    fn admin_log_order() {
        let l = AdminLog::new(3);
        for i in 0..5 {
            l.add("info", "c", &format!("m{i}"), "");
        }
        let items = l.list(150, "");
        assert_eq!(items.len(), 3);
        assert_eq!(items[0]["message"], "m4");
    }

    #[test]
    fn peq_presets_and_ai_tune_fallback() {
        let presets = peq_presets();
        let arr = presets.as_array().unwrap();
        assert!(arr.iter().any(|p| p["id"] == "autoeq_hd490_producer"));
        assert!(arr.iter().any(|p| p["id"] == "autoeq_hd490_mixing"));
        assert!(arr.iter().any(|p| p["id"] == "autoeq_rockies"));
        assert!(arr.iter().any(|p| p["id"] == "rock"));
        assert!(arr.iter().any(|p| p["id"] == "jazz"));
        let (style, reason, preamp, gains) = acoustic_blend_eq("autoeq_rockies", "Rock", false, "人声更靠前");
        assert!(!style.is_empty());
        assert!(reason.contains("NiceHCK Rockies"));
        assert!(preamp <= 0.0);
        assert!(gains.iter().all(|g| *g >= -10.0 && *g <= 10.0));
    }

    #[test]
    fn autoeq_txt_import_and_cascaded_peak_preamp() {
        let sample = "Preamp: -4.0 dB\nFilter 1: ON LSC Fc 105 Hz Gain 5.5 dB Q 0.71\nFilter 2: ON PK Fc 60 Hz Gain 3.2 dB Q 1.41\nFilter 3: OFF PK Fc 500 Hz Gain 9.0 dB Q 1.00\nFilter 4: ON HSC Fc 8000 Hz Gain -2.0 dB Q 0.71\n";
        let (pre, bands) = parse_autoeq_txt(sample).expect("parse autoeq");
        assert_eq!(bands.len(), 3);
        assert_eq!(bands[0]["type"], "lowshelf");
        assert_eq!(bands[1]["freq"].as_f64(), Some(60.0));
        assert_eq!(bands[2]["type"], "highshelf");
        let peak = compute_peq_peak_db(&bands);
        assert!(peak > 7.0, "overlapping 105Hz lowshelf + 60Hz peaking boost must sum well above 5.5dB: {peak}");
        assert!(pre <= -peak, "preamp {pre} must guard against cascaded peak {peak}");
    }
}
