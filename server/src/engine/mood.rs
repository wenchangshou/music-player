//! Mood & Scene Playlist Generator (`library` action `"mood-playlist"`).
//! Combines fast in-memory semantic scoring across the entire library, optional LLM curation
//! for poetic sequencing & per-track reasons, and optional online discovery fill (NetEase /
//! TIDAL / Qobuz) with graceful zero-AI fallback.

use super::Engine;
use crate::mirror::{self, MTrack};
use crate::util::{self, ApiError, ApiResult};
use rand::seq::SliceRandom;
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};
use std::sync::Arc;

struct MoodRule {
    tag: &'static str,
    atmosphere: &'static str,
    online_hint: &'static str,
    triggers: &'static [&'static str],
    boost: &'static [&'static str],
    penalize: &'static [&'static str],
}

const MOOD_RULES: &[MoodRule] = &[
    MoodRule {
        tag: "深夜助眠",
        atmosphere: "夜色渐沉，舒缓柔和的旋律与静谧声场轻轻包裹耳畔，伴你放松思绪安然入眠。",
        online_hint: "深夜助眠 轻音乐 钢琴 舒缓",
        triggers: &["助眠", "失眠", "睡觉", "入睡", "睡眠", "晚安", "催眠", "sleep", "lullaby", "bedtime"],
        boost: &["piano", "nocturne", "ambient", "minimal", "lullaby", "calm", "soft", "acoustic", "cello", "solo", "chopin", "debussy", "satie", "坂本龙一", "夜曲", "钢琴", "纯音乐", "轻音乐", "治愈", "舒缓", "冥想", "大提琴", "氛围", "摇篮曲", "new age"],
        penalize: &["metal", "punk", "hard rock", "edm", "club", "party", "dj", "remix", "重金属", "摇滚", "蹦迪", "燃脂", "电音", "march", "进行曲"],
    },
    MoodRule {
        tag: "专注沉浸",
        atmosphere: "克制而富有流动感的器乐与极简声景，不喧宾夺主，帮你迅速进入高效心流状态。",
        online_hint: "专注工作 学习 纯音乐 钢琴 古典",
        triggers: &["专注", "工作", "写代码", "编程", "加班", "学习", "自习", "看书", "阅读", "读书", "办公", "心流", "focus", "study", "work", "coding", "reading"],
        boost: &["piano", "instrumental", "ambient", "classical", "bach", "baroque", "chamber", "string", "lo-fi", "lofi", "minimal", "post-rock", "soundtrack", "ost", "jazz", "trio", "钢琴", "纯音乐", "器乐", "古典", "室内乐", "巴赫", "后摇", "原声", "爵士", "新古典", "轻音乐", "独奏"],
        penalize: &["party", "club", "metal", "punk", "rap", "hip-hop", "喊麦", "蹦迪", "舞曲", "重金属"],
    },
    MoodRule {
        tag: "雨夜独处",
        atmosphere: "窗外雨声淅沥，温润的琴音、弦乐与低吟人声交织出微凉又治愈的独处时刻。",
        online_hint: "雨天 独处 温柔 民谣 爵士 钢琴",
        triggers: &["雨", "下雨", "雨夜", "雨天", "阴天", "独处", "发呆", "夜晚", "深夜", "凌晨", "rain", "rainy", "midnight", "late night"],
        boost: &["rain", "night", "nocturne", "ballad", "jazz", "piano", "cello", "folk", "acoustic", "indie", "soundtrack", "ecm", "vocal", "雨", "夜", "夜曲", "爵士", "民谣", "钢琴", "大提琴", "抒情", "温柔", "原声", "独处", "陈奕迅", "王菲", "林忆莲", "蔡琴", "坂本龙一", "bill evans", "chet baker"],
        penalize: &["party", "workout", "fitness", "metal", "燃脂", "蹦迪", "广场"],
    },
    MoodRule {
        tag: "公路车载",
        atmosphere: "引擎轻鸣、霓虹掠过车窗，律动舒展而不燥的节拍与宽阔声场陪你一路畅行。",
        online_hint: "开车 车载 公路 兜风 流行 摇滚",
        triggers: &["开车", "驾车", "车载", "公路", "自驾", "夜路", "兜风", "高速", "通勤", "路上", "地铁", "driving", "road trip", "commute", "car"],
        boost: &["pop", "rock", "r&b", "soul", "city pop", "synth", "funk", "groove", "cantopop", "mandopop", "indie", "jazz", "blues", "流行", "摇滚", "粤语", "港乐", "华语", "节奏", "布鲁斯", "电子", "欧美", "经典", "周杰伦", "陈奕迅", "林俊杰", "张学友", "beyond", "pink floyd", "dire straits", "eagles"],
        penalize: &["lullaby", "meditation", "睡眠", "催眠", "冥想"],
    },
    MoodRule {
        tag: "午后咖啡",
        atmosphere: "阳光洒在桌面，轻盈的爵士三重奏、巴萨诺瓦与慵懒人声刚好配上一杯手冲咖啡。",
        online_hint: "咖啡厅 午后 慵懒 爵士 bossa nova 轻音乐",
        triggers: &["咖啡", "午后", "下午茶", "慵懒", "周末", "阳光", "惬意", "悠闲", "cafe", "coffee", "afternoon", "chill", "lounge", "bossa"],
        boost: &["jazz", "bossa", "acoustic", "cafe", "chill", "lounge", "soul", "r&b", "folk", "indie", "piano", "guitar", "trio", "sax", "norah jones", "diana krall", "lisa ono", "小野丽莎", "爵士", "巴萨诺瓦", "慵懒", "民谣", "吉他", "钢琴", "咖啡", "轻音乐", "法语", "香颂"],
        penalize: &["metal", "hardcore", "punk", "heavy", "重金属", "死亡", "极端"],
    },
    MoodRule {
        tag: "清晨元气",
        atmosphere: "晨光微透，清澈明快的旋律与通透自然的器乐质感为你唤醒一整天的好心情。",
        online_hint: "清晨 早安 轻快 治愈 民谣 流行",
        triggers: &["清晨", "早上", "早安", "早晨", "起床", "醒脑", "元气", "阳光", "morning", "sunrise", "fresh"],
        boost: &["morning", "spring", "sun", "acoustic", "folk", "pop", "indie", "mozart", "vivaldi", "guitar", "piano", "bossa", "清晨", "阳光", "早安", "轻快", "民谣", "莫扎特", "维瓦尔第", "吉他", "治愈", "明亮", "流行"],
        penalize: &["doom", "dark", "metal", "requiem", "安魂曲", "重金属"],
    },
    MoodRule {
        tag: "运动燃脂",
        atmosphere: "强劲鼓点与高能律动层层推进，瞬间拉满节奏感与多巴胺，助你突破每一次配速。",
        online_hint: "运动 跑步 健身 高燃 摇滚 电子",
        triggers: &["运动", "跑步", "健身", "燃脂", "锻炼", "力量", "骑行", "高燃", "嗨", "热血", "打气", "提神", "workout", "running", "gym", "energy", "pump"],
        boost: &["rock", "electronic", "edm", "dance", "hip-hop", "rap", "funk", "pop", "punk", "metal", "synth", "beat", "power", "live", "摇滚", "电子", "舞曲", "说唱", "嘻哈", "流行", "节奏", "热血", "高燃", "beyond", "queen", "linkin park", "daft punk", "michael jackson"],
        penalize: &["nocturne", "lullaby", "ambient", "meditation", "睡眠", "助眠", "夜曲", "冥想", "悲伤"],
    },
    MoodRule {
        tag: "微醺派对",
        atmosphere: "低频饱满富有弹性，迷人律动与微醺氛围交织，适合朋友小聚或夜晚独酌一杯。",
        online_hint: "微醺 爵士 r&b soul 夜晚 派对",
        triggers: &["微醺", "小酌", "喝酒", "红酒", "威士忌", "酒吧", "派对", "聚会", "蹦迪", "party", "bar", "wine", "whisky", "groove"],
        boost: &["jazz", "soul", "r&b", "funk", "blues", "disco", "city pop", "electronic", "sax", "lounge", "vocal", "爵士", "灵魂", "布鲁斯", "蓝调", "萨克斯", "微醺", "电子", "舞曲", "节奏", "陈粒", "方大同", "陶喆"],
        penalize: &["lullaby", "study", "催眠", "儿童"],
    },
    MoodRule {
        tag: "伤感治愈",
        atmosphere: "不必强装洒脱，让细腻深情的旋律与诚挚人声陪你慢慢消化情绪、找回温柔力量。",
        online_hint: "伤感 治愈 温柔 抒情 华语 民谣",
        triggers: &["伤感", "悲伤", "难过", "emo", "失恋", "哭", "思念", "想念", "孤独", "寂寞", "委屈", "压力", "累", "疲惫", "治愈", "温柔", "温暖", "安慰", "sad", "healing", "warm", "comfort", "melancholy"],
        boost: &["ballad", "folk", "acoustic", "piano", "cello", "indie", "mandopop", "cantopop", "vocal", "ost", "soundtrack", "抒情", "民谣", "治愈", "温柔", "伤感", "情歌", "华语", "粤语", "钢琴", "大提琴", "陈奕迅", "周杰伦", "毛不易", "赵雷", "梁静茹", "孙燕姿", "张国荣", "王菲", "邓丽君", "蔡琴"],
        penalize: &["metal", "club", "edm", "party", "重金属", "蹦迪"],
    },
    MoodRule {
        tag: "怀旧金曲",
        atmosphere: "时光滤镜缓缓展开，一首首经得起岁月反复咀嚼的经典旋律带你重回黄金年代。",
        online_hint: "怀旧 经典老歌 粤语 港乐 80年代 90年代",
        triggers: &["怀旧", "经典", "老歌", "复古", "青春", "回忆", "80", "90", "港乐", "粤语", "nostalgia", "classic", "retro", "oldies", "cantopop"],
        boost: &["cantopop", "classic", "retro", "oldies", "hong kong", "taiwan", "粤语", "港乐", "香港", "台湾", "经典", "怀旧", "老歌", "张学友", "张国荣", "谭咏麟", "梅艳芳", "陈慧娴", "林忆莲", "王菲", "邓丽君", "蔡琴", "陈百强", "beyond", "李宗盛", "罗大佑", "周华健", "齐秦", "198", "199"],
        penalize: &[],
    },
    MoodRule {
        tag: "浪漫约会",
        atmosphere: "灯光柔和微暖，丝滑缠绵的声线与优雅弦乐轻轻流淌，点亮两个人的心动时刻。",
        online_hint: "浪漫 约会 情歌 爵士 抒情",
        triggers: &["浪漫", "约会", "恋爱", "心动", "甜蜜", "烛光", "表白", "情歌", "情侣", "romantic", "love", "date"],
        boost: &["romance", "love", "jazz", "bossa", "r&b", "soul", "ballad", "violin", "piano", "chanson", "浪漫", "情歌", "爵士", "抒情", "小提琴", "钢琴", "甜", "温柔", "法语", "香颂", "方大同", "林俊杰", "周杰伦", "邓丽君"],
        penalize: &["metal", "punk", "angry", "重金属"],
    },
    MoodRule {
        tag: "东方国风",
        atmosphere: "古韵弦音与东方写意意境悠远铺陈，竹笛、古筝、二胡与管弦共鸣出独属东方的留白之美。",
        online_hint: "国风 古风 民乐 东方 纯音乐 禅意",
        triggers: &["国风", "古风", "东方", "中国风", "民乐", "古筝", "二胡", "琵琶", "禅", "茶", "喝茶", "品茶", "oriental", "chinese", "zen", "tea"],
        boost: &["oriental", "chinese", "guzheng", "erhu", "pipa", "zen", "folk", "butterfly lovers", "国风", "古风", "民乐", "古筝", "二胡", "琵琶", "笛", "箫", "鼓", "东方", "中国", "梁祝", "禅", "茶", "雨果", "须弥", "周杰伦", "许嵩", "河图"],
        penalize: &["metal", "edm", "punk", "重金属"],
    },
    MoodRule {
        tag: "古典殿堂",
        atmosphere: "甄选层次分明、动态宏阔的古典名演录音，在纯净声场中细品大师笔下的结构与张力。",
        online_hint: "古典 交响 协奏曲 室内乐 钢琴 小提琴",
        triggers: &["古典", "交响", "协奏曲", "室内乐", "奏鸣曲", "巴洛克", "浪漫派", "歌剧", "贝多芬", "莫扎特", "肖邦", "巴赫", "马勒", "柴可夫斯基", "classical", "symphony", "concerto", "chamber", "baroque"],
        boost: &["classical", "symphony", "concerto", "sonata", "quartet", "chamber", "baroque", "orchestra", "philharmonic", "violin", "cello", "piano", "bach", "mozart", "beethoven", "chopin", "brahms", "mahler", "tchaikovsky", "debussy", "rachmaninoff", "古典", "交响", "协奏曲", "室内乐", "奏鸣曲", "四重奏", "管弦", "爱乐", "小提琴", "大提琴", "钢琴"],
        penalize: &["edm", "rap", "hip-hop", "说唱"],
    },
    MoodRule {
        tag: "爵士声场",
        atmosphere: "木质低音大提琴的温润拨弦与铜钹细碎余韵交错，呈现如临爵士酒廊般的发烧质感。",
        online_hint: "爵士 jazz 萨克斯 钢琴三重奏",
        triggers: &["爵士", "蓝调", "布鲁斯", "萨克斯", "jazz", "blues", "sax", "swing", "bebop", "ecm"],
        boost: &["jazz", "blues", "sax", "trio", "quartet", "ecm", "blue note", "bossa", "swing", "miles davis", "coltrane", "bill evans", "chet baker", "keith jarrett", "diana krall", "norah jones", "爵士", "蓝调", "布鲁斯", "萨克斯", "三重奏"],
        penalize: &[],
    },
    MoodRule {
        tag: "发烧试音",
        atmosphere: "高密度无损母带与考究录音编排，兼顾人声结像、器乐空气感与大动态瞬态爆发力。",
        online_hint: "发烧 试音 人声 器乐 Hi-Fi 现场",
        triggers: &["发烧", "试音", "hifi", "hi-fi", "耳机", "音响", "音箱", "人声", "女声", "女毒", "动态", "声场", "高解析", "无损", "audiophile", "vocal", "live"],
        boost: &["live", "acoustic", "vocal", "unplugged", "audiophile", "sacd", "dsd", "jazz", "classical", "cello", "violin", "guitar", "蔡琴", "陈佳", "邓丽君", "赵鹏", "王菲", "林忆莲", "须弥", "鼓", "发烧", "现场", "原声", "人声", "民谣", "弦乐"],
        penalize: &[],
    },
    MoodRule {
        tag: "电影原声",
        atmosphere: "如一帧帧胶片在眼前徐徐展开，极具画面感与叙事张力的配乐带你沉浸入戏。",
        online_hint: "电影原声 配乐 OST 久石让 坂本龙一 汉斯季默",
        triggers: &["电影", "原声", "配乐", "影视", "动漫", "二次元", "游戏", "ost", "soundtrack", "score", "anime", "cinema"],
        boost: &["soundtrack", "ost", "score", "film", "cinema", "anime", "orchestra", "piano", "hisaishi", "sakamoto", "zimmer", "morricone", "久石让", "坂本龙一", "泽野弘之", "原声", "电影", "配乐", "影视", "动漫"],
        penalize: &[],
    },
    MoodRule {
        tag: "放松解压",
        atmosphere: "卸下一整天的紧绷与喧嚣，轻柔透气的旋律让呼吸慢下来，重拾松弛自在。",
        online_hint: "放松 解压 治愈 轻音乐 民谣 爵士",
        triggers: &["放松", "解压", "松弛", "安静", "平静", "舒缓", "散步", "吹风", "海边", "旅行", "relax", "calm", "peace", "chill", "walk", "travel"],
        boost: &["ambient", "acoustic", "folk", "jazz", "bossa", "piano", "guitar", "indie", "chill", "soft", "new age", "放松", "舒缓", "治愈", "民谣", "轻音乐", "吉他", "钢琴", "爵士", "纯音乐", "海", "风"],
        penalize: &["metal", "hardcore", "punk", "重金属", "极端"],
    },
];

fn extract_prompt_tokens(prompt: &str) -> Vec<String> {
    let low = prompt.to_lowercase();
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    // ASCII / alphanumeric words (>= 2 chars)
    let mut buf = String::new();
    for ch in low.chars() {
        if ch.is_ascii_alphanumeric() || ch == '-' || ch == '&' {
            buf.push(ch);
        } else {
            if buf.len() >= 2 && seen.insert(buf.clone()) {
                out.push(buf.clone());
            }
            buf.clear();
        }
    }
    if buf.len() >= 2 && seen.insert(buf.clone()) {
        out.push(buf);
    }
    // CJK 2-grams & 3-grams (skip generic filler words)
    const STOP: &[&str] = &[
        "我想", "想听", "给我", "帮我", "生成", "一份", "一个", "歌单", "音乐", "歌曲",
        "适合", "符合", "现在", "今天", "比较", "有点", "一些", "一点", "来听", "听点",
        "的歌", "心情", "场景", "风格", "感觉", "推荐", "播放", "列表",
    ];
    let stop_set: HashSet<&str> = STOP.iter().copied().collect();
    let mut cjk_run: Vec<char> = Vec::new();
    let flush_cjk = |run: &mut Vec<char>, out: &mut Vec<String>, seen: &mut HashSet<String>| {
        if run.len() >= 2 {
            for w in run.windows(2) {
                let s: String = w.iter().collect();
                if !stop_set.contains(s.as_str()) && seen.insert(s.clone()) {
                    out.push(s);
                }
            }
        }
        if run.len() >= 3 {
            for w in run.windows(3) {
                let s: String = w.iter().collect();
                if seen.insert(s.clone()) {
                    out.push(s);
                }
            }
        }
        run.clear();
    };
    for ch in low.chars() {
        if ('\u{4e00}'..='\u{9fff}').contains(&ch) {
            cjk_run.push(ch);
        } else {
            flush_cjk(&mut cjk_run, &mut out, &mut seen);
        }
    }
    flush_cjk(&mut cjk_run, &mut out, &mut seen);
    out
}

fn matched_rules(prompt: &str) -> Vec<&'static MoodRule> {
    let low = prompt.to_lowercase();
    MOOD_RULES
        .iter()
        .filter(|r| r.triggers.iter().any(|t| low.contains(&t.to_lowercase())))
        .collect()
}

fn track_haystack(t: &MTrack) -> String {
    format!(
        "{} {} {} {} {} {} {} {} {} {}",
        t.title, t.artist, t.album, t.album_artist, t.genre, t.country, t.composer, t.work, t.year, t.orig_names
    )
    .to_lowercase()
}

fn score_track_for_mood(
    t: &MTrack,
    rules: &[&MoodRule],
    tokens: &[String],
    fav_ids: &HashSet<i64>,
    exclude_ids: &HashSet<i64>,
) -> (i32, String) {
    let hay = track_haystack(t);
    let mut score: i32 = 0;
    let mut hits: Vec<String> = Vec::new();

    for r in rules {
        let mut rule_hits = 0;
        for kw in r.boost {
            if hay.contains(&kw.to_lowercase()) {
                score += if rule_hits == 0 { 24 } else { 10 };
                rule_hits += 1;
                if hits.len() < 2 {
                    hits.push(r.tag.to_string());
                }
                if rule_hits >= 4 {
                    break;
                }
            }
        }
        for bad in r.penalize {
            if hay.contains(&bad.to_lowercase()) {
                score -= 28;
                break;
            }
        }
    }

    // Classical flag affinity
    if rules.iter().any(|r| r.tag == "古典殿堂" || r.tag == "专注沉浸" || r.tag == "深夜助眠") && t.classical == 1 {
        score += 14;
    }

    // Direct literal token matches (artist name, genre, country, mood word, etc.)
    let mut tok_hits = 0;
    for tok in tokens {
        if hay.contains(tok.as_str()) {
            score += if tok.chars().count() >= 3 { 22 } else { 14 };
            tok_hits += 1;
            if hits.len() < 2 {
                hits.push(tok.clone());
            }
            if tok_hits >= 5 {
                break;
            }
        }
    }

    if t.lossless {
        score += 2;
    }
    if t.bit_depth >= 24 || t.sample_rate >= 88200 {
        score += 2;
    }
    if fav_ids.contains(&t.id) {
        score += 4;
    }
    if exclude_ids.contains(&t.id) {
        score -= 90;
    }

    let reason = if !hits.is_empty() {
        let mut uniq = Vec::new();
        for h in hits {
            if !uniq.contains(&h) {
                uniq.push(h);
            }
        }
        let g = if !t.genre.is_empty() { format!(" · {}", t.genre) } else { String::new() };
        format!("契合「{}」氛围{}", uniq.join(" / "), g)
    } else if !t.genre.is_empty() {
        format!("{} · 延展同频听感", t.genre)
    } else {
        "曲库精选 · 氛围自然衔接".to_string()
    };

    (score, reason)
}

pub fn extract_json_object(raw: &str) -> Option<Value> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    if let Ok(v) = serde_json::from_str::<Value>(trimmed) {
        if v.is_object() {
            return Some(v);
        }
    }
    // Strip ```json ... ``` fence if present
    if let Some(start_fence) = trimmed.find("```") {
        let rest = &trimmed[start_fence + 3..];
        let after_lang = rest.find('\n').map(|i| &rest[i + 1..]).unwrap_or(rest);
        if let Some(end_fence) = after_lang.rfind("```") {
            if let Ok(v) = serde_json::from_str::<Value>(after_lang[..end_fence].trim()) {
                if v.is_object() {
                    return Some(v);
                }
            }
        }
    }
    // Fall back to outermost { ... }
    let s = trimmed.find('{')?;
    let e = trimmed.rfind('}')?;
    if e > s {
        if let Ok(v) = serde_json::from_str::<Value>(&trimmed[s..=e]) {
            if v.is_object() {
                return Some(v);
            }
        }
    }
    None
}

fn norm_dedupe_key(title: &str, artist: &str) -> String {
    let clean = |s: &str| {
        s.to_lowercase()
            .chars()
            .filter(|c| c.is_alphanumeric() || ('\u{4e00}'..='\u{9fff}').contains(c))
            .collect::<String>()
    };
    format!("{}|{}", clean(title), clean(artist.split(['/', ',', '、', '&']).next().unwrap_or(artist)))
}

fn default_playlist_name(prompt: &str, rules: &[&MoodRule]) -> String {
    let clean = prompt.trim();
    if let Some(r0) = rules.first() {
        if rules.len() >= 2 {
            return format!("{} · {}", r0.tag, rules[1].tag);
        }
        let short: String = clean.chars().take(12).collect();
        if clean.chars().count() <= 12 && !short.is_empty() {
            return format!("{} · {}", r0.tag, short);
        }
        return format!("{} · 专属歌单", r0.tag);
    }
    let short: String = clean.chars().take(16).collect();
    if short.is_empty() {
        "心境专属歌单".to_string()
    } else {
        format!("{short} · 专属歌单")
    }
}

fn default_atmosphere(prompt: &str, rules: &[&MoodRule]) -> String {
    if let Some(r0) = rules.first() {
        return r0.atmosphere.to_string();
    }
    format!("围绕「{}」精选曲目并兼顾艺人多样性与聆听流畅度，随时一键沉浸聆听。", util::clip(prompt.trim(), 40))
}

impl Engine {
    /// Generate a curated, immediately playable mood/scene playlist from the user's library
    /// (and optionally fill with authorized online sources) using AI when configured or our
    /// built-in bilingual semantic mood engine as instant fallback.
    pub fn generate_mood_playlist(
        self: &Arc<Self>,
        body: &Value,
        username: &str,
        allow_ai: bool,
        allow_cloud: bool,
        allow_netease: bool,
        allow_tidal: bool,
        allow_qobuz: bool,
    ) -> ApiResult<Value> {
        let prompt = util::st(body, "prompt");
        if prompt.is_empty() {
            return util::fail(400, "请输入你想听的心情、场景或风格描述");
        }
        let count = util::i(body, "count", 18).clamp(6, 40) as usize;
        let mut scope = util::or(util::st(body, "scope"), "hybrid").to_lowercase();
        if !["local", "hybrid", "online"].contains(&scope.as_str()) {
            scope = "hybrid".into();
        }
        if !allow_cloud && scope == "local" {
            scope = "online".into();
        }
        let has_online_perm = allow_netease || allow_tidal || allow_qobuz;
        if !has_online_perm && scope != "local" {
            scope = "local".into();
        }

        let exclude_ids: HashSet<i64> = util::as_arr(body.get("excludeIds"))
            .iter()
            .filter_map(|v| v.as_i64().or_else(|| v.as_str().and_then(|s| s.parse().ok())))
            .collect();

        let rules = matched_rules(&prompt);
        let tokens = extract_prompt_tokens(&prompt);

        // 1. Gather & score local library candidates (if allowed & scope != "online")
        let entry_opt = if allow_cloud && scope != "online" {
            self.store.mirror_entry()
        } else {
            None
        };
        let art_secret = entry_opt.as_ref().map(|e| e.art_secret.as_str()).unwrap_or("");
        let mut local_by_id: HashMap<i64, Arc<MTrack>> = HashMap::new();
        let mut scored_local: Vec<(i32, Arc<MTrack>, String)> = Vec::new();
        if let Some(entry) = &entry_opt {
            let prefs = self.store.preferences(username)?;
            let versions = self.store.version_view(&prefs)?;
            let mut seen = HashSet::new();
            let previous: HashSet<_> = exclude_ids.iter().map(|&id| versions.key(id)).collect();
            let mut downrank = HashSet::new();
            let fav_ids = prefs.favorites.into_iter().collect();
            let mut rng = rand::thread_rng();
            for t in &entry.tracks {
                if prefs.excluded.contains(&t.id) || !seen.insert(versions.key(t.id)) { continue; }
                let choice = versions.recommend(t.id, |id| !prefs.excluded.contains(&id));
                let t = entry.track(choice).unwrap_or(t);
                if previous.contains(&versions.key(t.id)) { downrank.insert(t.id); }
                local_by_id.insert(t.id, t.clone());
                let (base_score, reason) = score_track_for_mood(t, &rules, &tokens, &fav_ids, &downrank);
                // Small jitter for variety across "换一批" regenerations
                let jitter: i32 = (rand::Rng::gen_range(&mut rng, 0..=5)) as i32;
                scored_local.push((base_score + jitter, t.clone(), reason));
            }
            scored_local.sort_by(|a, b| b.0.cmp(&a.0));
        }

        // Build diverse candidate pool (up to 110 tracks, max 3 per artist) for LLM curation.
        let mut llm_pool: Vec<(i32, Arc<MTrack>, String)> = Vec::new();
        if !scored_local.is_empty() {
            let mut artist_cnt: HashMap<String, usize> = HashMap::new();
            for (sc, tr, reason) in &scored_local {
                let ak = tr.artist.to_lowercase();
                let c = artist_cnt.entry(ak).or_insert(0);
                if *c >= 3 {
                    continue;
                }
                *c += 1;
                llm_pool.push((*sc, tr.clone(), reason.clone()));
                if llm_pool.len() >= 110 {
                    break;
                }
            }
        }

        let mut playlist_name = default_playlist_name(&prompt, &rules);
        let mut atmosphere = default_atmosphere(&prompt, &rules);
        let mut ai_powered = false;
        let mut final_tracks: Vec<Value> = Vec::new();
        let mut seen_keys: HashSet<String> = HashSet::new();
        let mut seen_ids: HashSet<i64> = HashSet::new();
        let mut ai_online_suggestions: Vec<(String, String, String)> = Vec::new();

        // 2. Try AI curation when permitted and configured
        if allow_ai {
            let ai_cfg = self.ai.handle_config(&json!({}));
            if util::b(&ai_cfg, "configured") {
                let mut catalog_lines = Vec::with_capacity(llm_pool.len());
                for (_, t, _) in &llm_pool {
                    let g = if t.genre.is_empty() { "-" } else { t.genre.as_str() };
                    let y = if t.year.is_empty() { "-" } else { t.year.as_str() };
                    let c = if t.country.is_empty() { "-" } else { t.country.as_str() };
                    catalog_lines.push(format!(
                        "{}|{}|{}|{}|{}|{}|{}",
                        t.id,
                        util::clip(&t.title, 44),
                        util::clip(&t.artist, 30),
                        util::clip(&t.album, 32),
                        util::clip(g, 16),
                        util::clip(c, 12),
                        util::clip(y, 8),
                    ));
                }

                let scope_instruction = match scope.as_str() {
                    "local" => format!(
                        "仅从下方用户的【个人曲库候选】中精选最多 {count} 首最契合的曲目填入 picks，不要输出 onlineSuggestions。"
                    ),
                    "online" => format!(
                        "无需选择个人曲库，请直接推荐 {count} 首真实存在的经典/高水准曲目填入 onlineSuggestions（兼顾氛围递进与艺人多样性，严禁虚构不存在的歌曲）。"
                    ),
                    _ => format!(
                        "优先从下方用户的【个人曲库候选】中挑选真正契合该心情/场景的曲目填入 picks（若候选里真正贴合的曲目不足 {count} 首，请用真实存在的曲目在 onlineSuggestions 中补齐差额，总计约 {count} 首；不要为了凑数把风格完全不搭的曲目硬塞进 picks）。"
                    ),
                };

                let user_prompt = format!(
                    "听众需求：「{prompt}」\n目标曲目数：{count} 首\n{scope_instruction}\n\n\
                    编排要求：\n\
                    1. 歌单起承转合自然，尽量不要连续两首同一艺人。\n\
                    2. playlistName 用简练有画面感的简体中文（6-16字）；atmosphere 用 1-2 句优雅中文描述聆听氛围。\n\
                    3. 每首曲目给出 12-26 字的具体中文推荐理由（reason）。\n\
                    4. picks 中的 id 必须严格逐字取自候选列表第一列数字。\n\n\
                    {}\n\n\
                    请严格只输出合法 JSON（不要 Markdown 代码块，不要多余解释）：\n\
                    {{\"playlistName\":\"...\",\"atmosphere\":\"...\",\"picks\":[{{\"id\":-123,\"reason\":\"...\"}}],\"onlineSuggestions\":[{{\"title\":\"原曲名\",\"artist\":\"艺人名\",\"reason\":\"...\"}}]}}",
                    if catalog_lines.is_empty() {
                        "【个人曲库候选】：无".to_string()
                    } else {
                        format!("【个人曲库候选】（格式：id|歌名|艺人|专辑|流派|地区|年份）：\n{}", catalog_lines.join("\n"))
                    }
                );

                let ai_body = json!({
                    "messages": [
                        {"role": "system", "content": "你是资深音乐策展人与 Hi-Fi 听音室 DJ，擅长根据用户的心情与生活场景编排有温度、有节奏感的高水准歌单。只输出严格 JSON。"},
                        {"role": "user", "content": user_prompt}
                    ],
                    "max_tokens": 1600,
                    "temperature": 0.72,
                });

                if let Ok(res) = self.ai.complete(&ai_body) {
                    let content = util::s(&res, "content");
                    if let Some(parsed) = extract_json_object(&content) {
                        ai_powered = true;
                        let pn = util::st(&parsed, "playlistName");
                        if !pn.is_empty() {
                            playlist_name = util::clip(&pn, 40);
                        }
                        let atm = util::st(&parsed, "atmosphere");
                        if !atm.is_empty() {
                            atmosphere = util::clip(&atm, 180);
                        }
                        if scope != "online" {
                            for pick in util::as_arr(parsed.get("picks")) {
                                let pid = pick.get("id").and_then(|v| v.as_i64().or_else(|| v.as_str().and_then(|s| s.trim().parse().ok()))).unwrap_or(0);
                                if pid == 0 || !seen_ids.insert(pid) {
                                    continue;
                                }
                                if let Some(tr) = local_by_id.get(&pid) {
                                    let dk = norm_dedupe_key(&tr.title, &tr.artist);
                                    if !seen_keys.insert(dk) {
                                        continue;
                                    }
                                    let mut obj = mirror::to_remote_track(tr, art_secret);
                                    let rsn = util::st(pick, "reason");
                                    if !rsn.is_empty() {
                                        obj.insert("aiReason".into(), json!(util::clip(&rsn, 80)));
                                    }
                                    obj.insert("origin".into(), json!("local"));
                                    final_tracks.push(Value::Object(obj));
                                    if final_tracks.len() >= count {
                                        break;
                                    }
                                }
                            }
                        }
                        if scope != "local" {
                            for sug in util::as_arr(parsed.get("onlineSuggestions")) {
                                let t = util::st(sug, "title");
                                let a = util::st(sug, "artist");
                                let r = util::st(sug, "reason");
                                if !t.is_empty() {
                                    ai_online_suggestions.push((t, a, r));
                                }
                            }
                        }
                    }
                }
            }
        }

        // 3. Heuristic local fill (when AI was unavailable or didn't pick enough for "local" scope)
        let local_target = match scope.as_str() {
            "online" => 0,
            "local" => count,
            _ => if ai_powered { final_tracks.len() } else { count },
        };
        if final_tracks.len() < local_target && !scored_local.is_empty() {
            // Interleave by artist so we don't cluster the same artist back-to-back
            let mut per_artist: HashMap<String, usize> = HashMap::new();
            let mut pool = scored_local.clone();
            // Shuffle slightly within close score bands so regenerations feel fresh
            if pool.len() > count {
                let top_n = (count * 3).min(pool.len());
                let mut rng = rand::thread_rng();
                for chunk in pool[..top_n].chunks_mut(4) {
                    chunk.shuffle(&mut rng);
                }
            }
            // In hybrid fallback, only take tracks with positive semantic score (> 12) so irrelevant
            // tracks don't crowd out online discovery.
            let min_score = if scope == "hybrid" && has_online_perm { 12 } else { i32::MIN };
            let max_per_artist = if pool.len() < count * 2 { 3 } else { 2 };
            for (sc, tr, reason) in &pool {
                if final_tracks.len() >= local_target {
                    break;
                }
                if *sc < min_score {
                    continue;
                }
                if !seen_ids.insert(tr.id) {
                    continue;
                }
                let ak = tr.artist.to_lowercase();
                let ac = per_artist.entry(ak).or_insert(0);
                if *ac >= max_per_artist {
                    continue;
                }
                let dk = norm_dedupe_key(&tr.title, &tr.artist);
                if !seen_keys.insert(dk) {
                    continue;
                }
                *ac += 1;
                let mut obj = mirror::to_remote_track(tr, art_secret);
                obj.insert("aiReason".into(), json!(reason));
                obj.insert("origin".into(), json!("local"));
                final_tracks.push(Value::Object(obj));
            }
            // If strict local scope still needs tracks (small library), relax artist cap
            if scope == "local" && final_tracks.len() < count {
                for (_, tr, reason) in &pool {
                    if final_tracks.len() >= count {
                        break;
                    }
                    if !seen_ids.insert(tr.id) {
                        continue;
                    }
                    let dk = norm_dedupe_key(&tr.title, &tr.artist);
                    if !seen_keys.insert(dk) {
                        continue;
                    }
                    let mut obj = mirror::to_remote_track(tr, art_secret);
                    obj.insert("aiReason".into(), json!(reason));
                    obj.insert("origin".into(), json!("local"));
                    final_tracks.push(Value::Object(obj));
                }
            }
        }

        // 4. Online resolution / discovery fill when scope allows & more tracks are needed
        if scope != "local" && has_online_perm && final_tracks.len() < count {
            let status = self.hub.status_summary();
            let tidal_ready = allow_tidal && util::b(status.get("tidal").unwrap_or(&Value::Null), "loggedIn");
            let qobuz_ready = allow_qobuz && util::b(status.get("qobuz").unwrap_or(&Value::Null), "loggedIn");
            let netease_ready = allow_netease;

            let search_online = |q: &str| -> Vec<Value> {
                if netease_ready {
                    if let Ok(list) = self.hub.netease_search_tracks(q, 0) {
                        if !list.is_empty() {
                            return list;
                        }
                    }
                }
                if tidal_ready {
                    if let Ok(list) = self.hub.tidal_search_tracks(q, 0) {
                        if !list.is_empty() {
                            return list;
                        }
                    }
                }
                if qobuz_ready {
                    if let Ok(list) = self.hub.qobuz_search_tracks(q, 0) {
                        if !list.is_empty() {
                            return list;
                        }
                    }
                }
                Vec::new()
            };

            // Resolve AI-suggested songs first (capped at 14 lookups to keep response brisk)
            for (title, artist, reason) in ai_online_suggestions.into_iter().take(14) {
                if final_tracks.len() >= count {
                    break;
                }
                let q = format!("{title} {artist}").trim().to_string();
                let list = search_online(&q);
                let picked = list.into_iter().find(|t| {
                    let tid = super::tid_of(t);
                    tid > 0 && !exclude_ids.contains(&tid) && !seen_ids.contains(&tid)
                        && !seen_keys.contains(&norm_dedupe_key(&util::s(t, "title"), &util::s(t, "artist")))
                });
                if let Some(mut tr) = picked {
                    let tid = super::tid_of(&tr);
                    seen_ids.insert(tid);
                    seen_keys.insert(norm_dedupe_key(&util::s(&tr, "title"), &util::s(&tr, "artist")));
                    if let Some(m) = tr.as_object_mut() {
                        if !reason.is_empty() {
                            m.insert("aiReason".into(), json!(util::clip(&reason, 80)));
                        }
                        m.insert("origin".into(), json!("online"));
                    }
                    final_tracks.push(tr);
                }
            }

            // If still short (e.g. no AI or few AI suggestions), do 1-2 targeted keyword searches
            if final_tracks.len() < count {
                let mut queries: Vec<String> = Vec::new();
                if let Some(r0) = rules.first() {
                    queries.push(r0.online_hint.to_string());
                }
                if queries.is_empty() || prompt.chars().count() <= 24 {
                    queries.push(prompt.clone());
                }
                for q in queries.into_iter().take(2) {
                    if final_tracks.len() >= count {
                        break;
                    }
                    let list = search_online(&q);
                    let mut artist_cnt: HashMap<String, usize> = HashMap::new();
                    for mut tr in list {
                        if final_tracks.len() >= count {
                            break;
                        }
                        let tid = super::tid_of(&tr);
                        if tid == 0 || exclude_ids.contains(&tid) || seen_ids.contains(&tid) {
                            continue;
                        }
                        let t_title = util::s(&tr, "title");
                        let t_artist = util::s(&tr, "artist");
                        let ak = t_artist.to_lowercase();
                        let ac = artist_cnt.entry(ak).or_insert(0);
                        if *ac >= 2 {
                            continue;
                        }
                        let dk = norm_dedupe_key(&t_title, &t_artist);
                        if !seen_keys.insert(dk) {
                            continue;
                        }
                        seen_ids.insert(tid);
                        *ac += 1;
                        if let Some(m) = tr.as_object_mut() {
                            let rsn = if let Some(r0) = rules.first() {
                                format!("在线精选 · 契合「{}」氛围", r0.tag)
                            } else {
                                "在线匹配 · 贴合当前心情与场景".to_string()
                            };
                            m.insert("aiReason".into(), json!(rsn));
                            m.insert("origin".into(), json!("online"));
                        }
                        final_tracks.push(tr);
                    }
                }
            }
        }

        if final_tracks.is_empty() {
            return Err(ApiError::bad("当前曲库与已授权在线音源中未能匹配到合适曲目，请尝试换个描述或切换「曲库 + 在线补齐」"));
        }

        let local_count = final_tracks.iter().filter(|t| util::s(t, "origin") == "local").count();
        let online_count = final_tracks.len().saturating_sub(local_count);

        Ok(json!({
            "ok": true,
            "aiPowered": ai_powered,
            "playlistName": playlist_name,
            "atmosphere": atmosphere,
            "prompt": prompt,
            "scope": scope,
            "localCount": local_count,
            "onlineCount": online_count,
            "tracks": final_tracks,
        }))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mood_rules_match_and_score_tracks_accurately() {
        let rules = matched_rules("深夜下雨独处，想听安静的肖邦钢琴夜曲");
        assert!(rules.iter().any(|r| r.tag == "雨夜独处"));
        let tokens = extract_prompt_tokens("深夜下雨独处，想听安静的肖邦钢琴夜曲");
        assert!(tokens.iter().any(|t| t == "肖邦" || t == "钢琴" || t == "夜曲"));

        let piano = MTrack {
            id: -1,
            title: "Nocturne Op.9 No.2 肖邦夜曲".into(),
            artist: "Arthur Rubinstein".into(),
            album: "Chopin Nocturnes".into(),
            genre: "Classical Piano".into(),
            classical: 1,
            lossless: true,
            ..Default::default()
        };
        let metal = MTrack {
            id: -2,
            title: "Heavy Metal Party Anthem".into(),
            artist: "Loud Band".into(),
            genre: "Metal".into(),
            ..Default::default()
        };
        let empty = HashSet::new();
        let (s_piano, r_piano) = score_track_for_mood(&piano, &rules, &tokens, &empty, &empty);
        let (s_metal, _) = score_track_for_mood(&metal, &rules, &tokens, &empty, &empty);
        assert!(s_piano > s_metal + 30, "piano={s_piano} should easily outrank metal={s_metal}");
        assert!(!r_piano.is_empty());
    }

    #[test]
    fn extract_json_object_handles_fences_and_noise() {
        let fenced = "好的，为你生成：\n```json\n{\"playlistName\":\"雨夜爵士\",\"picks\":[{\"id\":-1,\"reason\":\"温柔\"}]}\n```";
        let v = extract_json_object(fenced).expect("parsed");
        assert_eq!(util::s(&v, "playlistName"), "雨夜爵士");
        assert_eq!(util::as_arr(v.get("picks")).len(), 1);
    }
}
