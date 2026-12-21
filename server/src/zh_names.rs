//! 线上曲库名称中文化：把曲库展示元数据（`source_tracks.meta_json` 里的 title / artist /
//! albumArtist / album）中的外文名称批量换成简体中文。
//!
//! - 只改索引库的展示元数据并同步曲库镜像；从不打开、写入音频文件或其标签。
//! - 译名先进词典 `zh_name_dict`（按「类别 + 原文」唯一），同一原文在全库只有一个译名，
//!   重复启动不会产生不同译名。
//! - 每个被改动的字段在 `zh_name_changes` 里留有原值，用于回滚；重新读取文件标签把字段
//!   恢复成原值时，[`crate::sources::Store`] 会重新套用译名（见 `zh_overlay`）。
//! - 任务分「快照 → 翻译 → 写回」三段，进度落库，可暂停、断点续跑；单条失败只记录不中断。
//! - 已是中文的字段跳过；疑似乱码、AI 不确定或校验不通过的名称进待复核清单，不覆盖。

use crate::ai::Ai;
use crate::services::AdminLog;
use crate::sources::{canonical_artists_for_credit, CanonicalArtist, Store};
use crate::text::rx;
use crate::util::{self, ApiResult};
use parking_lot::Mutex;
use regex::Regex;
use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{json, Map, Value};
use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, LazyLock};
use std::time::Duration;

/// The display fields this task may change, in the order they are shown.
pub const FIELDS: [&str; 4] = ["title", "artist", "albumArtist", "album"];

/// Names sent to the AI per request.
const BATCH: usize = 30;
/// Tracks written per transaction, and how often the library mirror is rebuilt meanwhile.
const APPLY_CHUNK: usize = 200;
const MIRROR_EVERY: usize = 1000;
/// AI attempts per name before it is listed as failed for this job.
const MAX_ATTEMPTS: i64 = 3;
/// Consecutive failed AI requests before the job pauses itself (service down, quota used up).
const MAX_CONSECUTIVE_ERRORS: usize = 5;

const SCHEMA: &str = "
CREATE TABLE IF NOT EXISTS zh_name_jobs (
    id TEXT PRIMARY KEY, status TEXT NOT NULL, phase TEXT NOT NULL DEFAULT '', actor TEXT NOT NULL DEFAULT '',
    created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, finished_at INTEGER NOT NULL DEFAULT 0,
    stats_json TEXT NOT NULL DEFAULT '{}', error TEXT NOT NULL DEFAULT '',
    scope_artist_id TEXT NOT NULL DEFAULT '', scope_artist_name TEXT NOT NULL DEFAULT '', scope_fields TEXT NOT NULL DEFAULT '');
CREATE TABLE IF NOT EXISTS zh_name_job_tracks (
    job_id TEXT NOT NULL, track_id INTEGER NOT NULL, outcome TEXT NOT NULL DEFAULT '', detail TEXT NOT NULL DEFAULT '',
    PRIMARY KEY (job_id, track_id));
CREATE TABLE IF NOT EXISTS zh_name_dict (
    kind TEXT NOT NULL, original TEXT NOT NULL, value TEXT NOT NULL DEFAULT '', status TEXT NOT NULL,
    reason TEXT NOT NULL DEFAULT '', attempts INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL DEFAULT 'ai',
    job_id TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL, PRIMARY KEY (kind, original));
CREATE TABLE IF NOT EXISTS zh_name_artist_dict (
    artist_id TEXT NOT NULL, kind TEXT NOT NULL, original TEXT NOT NULL, value TEXT NOT NULL DEFAULT '', status TEXT NOT NULL,
    reason TEXT NOT NULL DEFAULT '', attempts INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL DEFAULT 'mcp',
    job_id TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL, PRIMARY KEY (artist_id, kind, original));
CREATE INDEX IF NOT EXISTS idx_zh_name_artist_dict_artist ON zh_name_artist_dict(artist_id, status);
CREATE TABLE IF NOT EXISTS zh_name_changes (
    track_id INTEGER NOT NULL, field TEXT NOT NULL, original TEXT NOT NULL, value TEXT NOT NULL, job_id TEXT NOT NULL,
    applied_at INTEGER NOT NULL, rolled_back_at INTEGER NOT NULL DEFAULT 0, overlay_only INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (track_id, field));
CREATE INDEX IF NOT EXISTS idx_zh_name_changes_job ON zh_name_changes(job_id);
CREATE INDEX IF NOT EXISTS idx_zh_name_changes_track ON zh_name_changes(track_id, rolled_back_at);
";

fn ensure_column(conn: &Connection, table: &str, col: &str, decl: &str) {
    let has = conn
        .prepare(&format!("PRAGMA table_info({table})"))
        .and_then(|mut st| {
            st.query_map([], |r| r.get::<_, String>(1))
                .map(|it| it.flatten().any(|c| c == col))
        })
        .unwrap_or(false);
    if !has {
        let _ = conn.execute(&format!("ALTER TABLE {table} ADD COLUMN {col} {decl}"), []);
    }
}

fn ensure_schema(conn: &Connection) {
    let _ = conn.execute_batch(SCHEMA);
    ensure_column(conn, "zh_name_jobs", "scope_artist_id", "TEXT NOT NULL DEFAULT ''");
    ensure_column(conn, "zh_name_jobs", "scope_artist_name", "TEXT NOT NULL DEFAULT ''");
    ensure_column(conn, "zh_name_jobs", "scope_fields", "TEXT NOT NULL DEFAULT ''");
    ensure_column(conn, "zh_name_changes", "overlay_only", "INTEGER NOT NULL DEFAULT 0");
}

// ─── Classification ─────────────────────────────────────────────────────────────────────────

/// What a display value is, as far as this task is concerned.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Class {
    Empty,
    /// Digits and punctuation only ("1999", "#1"): nothing to translate.
    NoLetters,
    /// Chinese characters and no other letters.
    Chinese,
    /// Latin, Japanese, Korean, Cyrillic… letters and no Chinese-only text.
    Foreign,
    /// Chinese characters mixed with Latin or other letters, e.g. "夜曲 (Live)".
    Mixed,
    /// Mojibake or placeholder text: listed for review, never sent or changed.
    Garbled,
}

impl Class {
    pub fn label(self) -> &'static str {
        match self {
            Class::Empty => "empty",
            Class::NoLetters => "noLetters",
            Class::Chinese => "chinese",
            Class::Foreign => "foreign",
            Class::Mixed => "mixed",
            Class::Garbled => "garbled",
        }
    }

    pub fn needs_work(self) -> bool {
        matches!(self, Class::Foreign | Class::Mixed | Class::Garbled)
    }
}

fn is_han(c: char) -> bool {
    matches!(c, '\u{4e00}'..='\u{9fff}' | '\u{3400}'..='\u{4dbf}' | '\u{f900}'..='\u{faff}' | '\u{20000}'..='\u{2ebef}')
}

fn is_kana_or_hangul(c: char) -> bool {
    matches!(c, '\u{3040}'..='\u{30ff}' | '\u{31f0}'..='\u{31ff}' | '\u{ff66}'..='\u{ff9f}'
        | '\u{ac00}'..='\u{d7af}' | '\u{1100}'..='\u{11ff}' | '\u{3130}'..='\u{318f}')
}

/// UTF-8 read as Latin-1/Windows-1252 ("Ã©", "â€™"), C1 controls, replacement characters.
static MOJIBAKE: LazyLock<Regex> = LazyLock::new(|| rx(r"[ÃÂâÐÑ][\x{0080}-\x{00BF}\x{2018}-\x{203A}\x{20AC}\x{0152}-\x{0178}]|[\x{0080}-\x{009F}\x{FFFD}]"));

pub fn looks_garbled(s: &str) -> bool {
    if MOJIBAKE.is_match(s) {
        return true;
    }
    let letters = s.chars().filter(|c| c.is_alphabetic()).count();
    if letters == 0 && s.matches('?').count() >= 3 {
        return true; // "???" left by a tagger that could not encode the name
    }
    // GBK / Shift-JIS bytes shown as Latin-1: mostly accented letters, e.g. "ÄãºÃ".
    let high = s.chars().filter(|c| ('\u{00c0}'..='\u{00ff}').contains(c)).count();
    high >= 4 && high * 2 >= letters
}

pub fn classify(value: &str) -> Class {
    let s = value.trim();
    if s.is_empty() {
        return Class::Empty;
    }
    if looks_garbled(s) {
        return Class::Garbled;
    }
    let (mut han, mut kana, mut other) = (0, 0, 0);
    for c in s.chars() {
        if is_han(c) {
            han += 1;
        } else if is_kana_or_hangul(c) {
            kana += 1;
        } else if c.is_alphabetic() {
            other += 1;
        }
    }
    if han + kana + other == 0 {
        Class::NoLetters
    } else if kana > 0 {
        Class::Foreign
    } else if other == 0 {
        Class::Chinese
    } else if han > 0 {
        Class::Mixed
    } else {
        Class::Foreign
    }
}

/// The dictionary a field's names belong to: album artists share the artist dictionary.
pub fn kind_of(field: &str) -> &'static str {
    match field {
        "title" => "title",
        "album" => "album",
        _ => "artist",
    }
}

fn kind_label(kind: &str) -> &'static str {
    match kind {
        "title" => "曲名",
        "album" => "专辑",
        _ => "艺人",
    }
}

// ─── Validation of a proposed name ──────────────────────────────────────────────────────────

/// Version words that must survive translation, in brackets or after a dash (so a song called
/// "Live Forever" is not mistaken for a live version). Remaster and Deluxe are always versions.
static VERSION_RULES: LazyLock<Vec<(Regex, &'static [&'static str], &'static str)>> = LazyLock::new(|| {
    let ctx = r"(?i)(?:[\(\[（【]|\s[-–—]\s)[^\)\]）】]*";
    vec![
        (rx(&format!(r"{ctx}\blive\b")), &["现场"][..], "现场版"),
        (rx(r"(?i)\bremaster(?:ed)?\b|\bremastering\b"), &["重制"][..], "重制版"),
        (rx(r"(?i)\bdeluxe\b"), &["豪华"][..], "豪华版"),
        (rx(&format!(r"{ctx}\bacoustic\b")), &["不插电", "原声"][..], "不插电/原声版"),
        (rx(&format!(r"{ctx}\binstrumental\b")), &["伴奏", "纯音乐", "器乐"][..], "伴奏/纯音乐版"),
        (rx(&format!(r"{ctx}\bdemo\b")), &["小样", "demo", "Demo", "样带"][..], "小样"),
        (rx(&format!(r"{ctx}\bremix(?:es)?\b")), &["混音", "remix", "Remix"][..], "混音版"),
        (rx(&format!(r"{ctx}\bexpanded\b")), &["扩充", "扩展", "加长"][..], "扩充版"),
        (rx(&format!(r"{ctx}\banniversary\b")), &["周年"][..], "周年版"),
        (rx(&format!(r"{ctx}\bbonus\b")), &["附赠", "额外", "bonus", "Bonus"][..], "附赠曲"),
    ]
});
static DIGITS: LazyLock<Regex> = LazyLock::new(|| rx(r"\d+"));

/// Why a proposed Chinese name cannot be used as is, or None when it can.
pub fn reject_reason(original: &str, class: Class, proposed: &str) -> Option<String> {
    let p = proposed.trim();
    if p.is_empty() {
        return Some("译名为空".into());
    }
    if p.contains('\n') || p.chars().count() > original.chars().count() * 2 + 30 {
        return Some("译名格式异常（换行或过长）".into());
    }
    if !p.chars().any(is_han) {
        return Some("译名不含中文".into());
    }
    if p.chars().any(is_kana_or_hangul) {
        return Some("译名仍含日文假名或韩文".into());
    }
    if looks_garbled(p) {
        return Some("译名疑似乱码".into());
    }
    for d in DIGITS.find_iter(original) {
        if !p.contains(d.as_str()) {
            return Some(format!("译名缺少原文中的数字 {}", d.as_str()));
        }
    }
    for (re, any, label) in VERSION_RULES.iter() {
        if re.is_match(original) && !any.iter().any(|w| p.contains(w)) {
            return Some(format!("版本信息丢失（应保留「{label}」）"));
        }
    }
    if class == Class::Mixed {
        let mut run = String::new();
        for c in original.chars().chain(std::iter::once(' ')) {
            if is_han(c) {
                run.push(c);
            } else if !run.is_empty() {
                if !p.contains(&run) {
                    return Some(format!("混排值中的中文「{run}」被改动"));
                }
                run.clear();
            }
        }
    }
    None
}

// ─── Dictionary ─────────────────────────────────────────────────────────────────────────────

#[derive(Debug, Clone, PartialEq)]
pub struct Entry {
    pub value: String,
    /// ok: use `value`; keep: leave the original; review: a person decides; failed: retry.
    pub status: String,
    pub reason: String,
    pub attempts: i64,
}

type Dict = HashMap<(String, String), Entry>;

fn load_dict(conn: &Connection) -> Dict {
    conn.prepare("SELECT kind, original, value, status, reason, attempts FROM zh_name_dict")
        .and_then(|mut st| {
            st.query_map([], |r| {
                Ok(((r.get(0)?, r.get(1)?), Entry { value: r.get(2)?, status: r.get(3)?, reason: r.get(4)?, attempts: r.get(5)? }))
            })
            .map(|it| it.flatten().collect())
        })
        .unwrap_or_default()
}

fn load_artist_dict(conn: &Connection, artist_id: &str) -> Dict {
    conn.prepare("SELECT kind, original, value, status, reason, attempts FROM zh_name_artist_dict WHERE artist_id = ?")
        .and_then(|mut st| {
            st.query_map([artist_id], |r| {
                Ok(((r.get(0)?, r.get(1)?), Entry { value: r.get(2)?, status: r.get(3)?, reason: r.get(4)?, attempts: r.get(5)? }))
            })
            .map(|it| it.flatten().collect())
        })
        .unwrap_or_default()
}

fn save_entry(conn: &Connection, kind: &str, original: &str, e: &Entry, source: &str, job: &str) {
    let _ = conn.execute(
        "INSERT INTO zh_name_dict (kind, original, value, status, reason, attempts, source, job_id, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
         ON CONFLICT(kind, original) DO UPDATE SET value=excluded.value, status=excluded.status, reason=excluded.reason,
         attempts=excluded.attempts, source=excluded.source, job_id=excluded.job_id, updated_at=excluded.updated_at",
        params![kind, original, e.value, e.status, e.reason, e.attempts, source, job, util::now_secs()],
    );
}

fn save_artist_entry(conn: &Connection, artist_id: &str, kind: &str, original: &str, e: &Entry, source: &str, job: &str) {
    let _ = conn.execute(
        "INSERT INTO zh_name_artist_dict (artist_id, kind, original, value, status, reason, attempts, source, job_id, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
         ON CONFLICT(artist_id, kind, original) DO UPDATE SET value=excluded.value, status=excluded.status, reason=excluded.reason,
         attempts=excluded.attempts, source=excluded.source, job_id=excluded.job_id, updated_at=excluded.updated_at",
        params![artist_id, kind, original, e.value, e.status, e.reason, e.attempts, source, job, util::now_secs()],
    );
}

fn active_title_overrides(conn: &Connection) -> HashMap<i64, (String, String, bool)> {
    conn.prepare("SELECT track_id, original, value, overlay_only FROM zh_name_changes WHERE rolled_back_at = 0 AND field = 'title'")
        .and_then(|mut st| {
            st.query_map([], |r| {
                Ok((r.get::<_, i64>(0)?, (r.get::<_, String>(1)?, r.get::<_, String>(2)?, r.get::<_, i64>(3).unwrap_or(0) != 0)))
            })
            .map(|it| it.flatten().collect())
        })
        .unwrap_or_default()
}

/// Whether a name still has to go to the AI in this job.
fn pending(entry: Option<&Entry>) -> bool {
    match entry {
        None => true,
        Some(e) => e.status == "failed" && e.attempts < MAX_ATTEMPTS,
    }
}

// ─── Per-track plan ─────────────────────────────────────────────────────────────────────────

#[derive(Debug, Default, Clone, PartialEq)]
pub struct Plan {
    /// (field, original, new value)
    pub changes: Vec<(String, String, String)>,
    pub review: Vec<(String, String)>,
    pub failed: Vec<(String, String)>,
}

impl Plan {
    pub fn outcome(&self) -> &'static str {
        if !self.failed.is_empty() {
            "failed"
        } else if !self.review.is_empty() {
            "review"
        } else if !self.changes.is_empty() {
            "succeeded"
        } else {
            "skipped"
        }
    }
}

pub fn plan_track(meta: &Map<String, Value>, dict: &Dict) -> Plan {
    plan_track_fields(meta, dict, &FIELDS)
}

pub fn plan_track_fields(meta: &Map<String, Value>, dict: &Dict, fields: &[&str]) -> Plan {
    let mut plan = Plan::default();
    for &f in fields {
        let v = meta.get(f).map(util::py_str).unwrap_or_default();
        let v = v.trim();
        let class = classify(v);
        if !class.needs_work() {
            continue;
        }
        if class == Class::Garbled {
            plan.review.push((f.into(), "疑似乱码".into()));
            continue;
        }
        match dict.get(&(kind_of(f).to_string(), v.to_string())) {
            Some(e) if e.status == "ok" && e.value != v => plan.changes.push((f.into(), v.into(), e.value.clone())),
            Some(e) if e.status == "ok" || e.status == "keep" => {}
            Some(e) if e.status == "review" => plan.review.push((f.into(), e.reason.clone())),
            Some(e) => plan.failed.push((f.into(), util::or(e.reason.clone(), "翻译失败"))),
            None => plan.failed.push((f.into(), "未取得译名".into())),
        }
    }
    plan
}

// ─── Prompt ─────────────────────────────────────────────────────────────────────────────────

const ARTIST_TITLE_PROMPT: &str = "你是资深音乐资料编目编辑，正在为指定艺人的曲目定简体中文显示曲名（仅处理曲名 title，不翻译专辑名或艺人名）。\n\
规则：\n\
1. 已经是中文的曲名无需处理；仅翻译本次领取到的外文或中英混排曲名。\n\
2. 中文拼音转写曲名必须按该艺人的正式中文曲名还原（例如 Wei Yi→唯一、Ai De Jiu Shi Ni→爱的就是你）；无法可靠确认正式中文曲名时必须写 sure=false 进入待复核，严禁猜译。\n\
3. 保留现场版、伴奏版、重制版、专辑版、抒情版、浪漫版、不插电版、混音版、小样、豪华版、附赠曲等版本信息（如 Live→现场版，Remastered→重制版，Instrumental→伴奏版，Acoustic→不插电版，Album Version→专辑版），不得把不同版本合并成同一曲名。\n\
4. 阿拉伯数字、作品编号与混排原文里的已有汉字必须原样保留。\n\
5. 正式发行曲名本来就是英文或字母缩写且无通行中文名时，可原样返回原文表示保留。\n\
6. 同一艺人下完全相同的曲名可共用译名；不同曲名变体须分别提交。";

const SYSTEM_PROMPT: &str = "你是资深音乐资料编目编辑，负责把曲库里的曲名、艺人名、专辑名定为简体中文显示名称。\n\
规则：\n\
1. 有正式中文发行名或公认中文译名时，必须使用它（例如 Coldplay→酷玩乐队，Sigur Rós→Sigur Rós 若无通行译名则音译为「西格·罗斯」，久石譲→久石让，Moonlight Sonata→月光奏鸣曲）。\n\
2. 没有正式译名时：曲名、专辑名做自然、准确的简体中文翻译；艺人名用稳定、通行的中文音译。日文、韩文名称同样转成简体中文（日文汉字名转为简体字写法）。\n\
3. 专有名词、作品编号与型号（Op.、BWV、K.、Hob.、D.、No. 等）、阿拉伯数字一律原样保留，不要改写成汉字数字；必要的原文缩写可保留。\n\
4. 版本信息要保留并中文化：Live→现场版，Remastered/Remaster→重制版，Deluxe Edition→豪华版，Acoustic→不插电版，Instrumental→伴奏版，Demo→小样，Remix→混音版，Bonus Track→附赠曲；括号等结构保持，不得把不同版本合并成同一个名字。\n\
5. 原文里已有的中文部分一字不改，只翻译外文部分。乐队、厂牌、项目名的标点等识别特征尽量保留。\n\
6. 纯缩写、字母组合或公认不翻译的名称（如 U2、AC/DC、ABBA、M83）可原样返回原文。\n\
7. 拿不准译名、疑似乱码或无法辨认时，sure 写 false，不要猜测。\n\
输入是 JSON 数组，每项有 i（序号）、type（曲名/艺人/专辑）、text（原文），可能附带 artist、album、composer、classical、glossary（已定译名，必须沿用）作为参考。\n\
只输出一个 JSON 对象，不要任何解释：{\"items\":[{\"i\":0,\"zh\":\"中文名\",\"sure\":true}]}，每个输入项对应一项。";

#[derive(Debug, Clone)]
pub struct Item {
    pub kind: String,
    pub text: String,
    pub class: Class,
    pub context: Map<String, Value>,
}

fn user_prompt(items: &[Item]) -> String {
    let rows: Vec<Value> = items
        .iter()
        .enumerate()
        .map(|(i, it)| {
            let mut o = Map::new();
            o.insert("i".into(), json!(i));
            o.insert("type".into(), json!(kind_label(&it.kind)));
            o.insert("text".into(), json!(it.text));
            for (k, v) in &it.context {
                o.insert(k.clone(), v.clone());
            }
            Value::Object(o)
        })
        .collect();
    serde_json::to_string(&rows).unwrap_or_default()
}

static JSON_BLOCK: LazyLock<Regex> = LazyLock::new(|| rx(r"\{[\s\S]*\}"));

/// The dictionary entries for one AI reply; items the reply misses come back as failed.
pub fn read_reply(items: &[Item], reply: &str) -> Vec<Entry> {
    let mut got: HashMap<usize, (String, bool)> = HashMap::new();
    if let Some(m) = JSON_BLOCK.find(reply.trim()) {
        if let Ok(parsed) = serde_json::from_str::<Value>(m.as_str()) {
            for row in util::as_arr(parsed.get("items")) {
                let i = util::py_int(row.get("i").unwrap_or(&json!(-1)), -1);
                if i >= 0 && (i as usize) < items.len() {
                    let sure = row.get("sure").map(util::truthy).unwrap_or(true);
                    got.insert(i as usize, (util::st(row, "zh"), sure));
                }
            }
        }
    }
    items
        .iter()
        .enumerate()
        .map(|(i, it)| match got.get(&i) {
            None => Entry { value: String::new(), status: "failed".into(), reason: "AI 回复缺少此项".into(), attempts: 1 },
            Some((zh, sure)) => judge(it, zh, *sure),
        })
        .collect()
}

/// The dictionary entry for a proposed name: used, kept as the original, or held for review.
pub fn judge(it: &Item, zh: &str, sure: bool) -> Entry {
    if !sure {
        return Entry { value: zh.trim().to_string(), status: "review".into(), reason: "翻译方不确定译名".into(), attempts: 1 };
    }
    if zh.trim() == it.text {
        return Entry { value: it.text.clone(), status: "keep".into(), reason: "保留原文".into(), attempts: 1 };
    }
    match reject_reason(&it.text, it.class, zh) {
        Some(r) => Entry { value: zh.trim().to_string(), status: "review".into(), reason: r, attempts: 1 },
        None => Entry { value: zh.trim().to_string(), status: "ok".into(), reason: String::new(), attempts: 1 },
    }
}

// ─── Job runner ─────────────────────────────────────────────────────────────────────────────

/// Sends (system, user) to a chat model and returns its text.
pub type Translate = Arc<dyn Fn(&str, &str) -> ApiResult<String> + Send + Sync>;

pub struct ZhNames {
    store: Arc<Store>,
    logs: Arc<AdminLog>,
    ai: Option<Arc<Ai>>,
    translate: Translate,
    pace: Duration,
    running: AtomicBool,
    stop: AtomicBool,
    live: Mutex<Value>,
}

static ARTIST_SPLIT: LazyLock<Regex> = LazyLock::new(|| rx(r"(?i)\s*(?:,|，|&|＆|~|;|；|、|/|\bfeat\.?|\bft\.|\bwith\b|\band\b|\bx\b)\s*"));
static VERSION_HINT: LazyLock<Regex> = LazyLock::new(|| rx(r"(?i)\b(?:live|remaster(?:ed)?|deluxe|acoustic|demo|instrumental|anniversary|expanded)\b"));
static ROCK: LazyLock<Regex> = LazyLock::new(|| rx(r"(?i)rock|摇滚|post|后摇"));

impl ZhNames {
    pub fn new(store: Arc<Store>, logs: Arc<AdminLog>, ai: Arc<Ai>) -> Arc<Self> {
        let caller = ai.clone();
        let translate: Translate = Arc::new(move |system: &str, user: &str| {
            let r = caller.complete(&json!({
                "messages": [{"role": "system", "content": system}, {"role": "user", "content": user}],
                "temperature": 0.1, "max_tokens": 4096, "keepLanguage": true,
            }))?;
            Ok(util::s(&r, "content"))
        });
        Self::with_translator(store, logs, Some(ai), translate, Duration::from_millis(1200))
    }

    pub fn with_translator(store: Arc<Store>, logs: Arc<AdminLog>, ai: Option<Arc<Ai>>, translate: Translate, pace: Duration) -> Arc<Self> {
        {
            let db = store.db();
            ensure_schema(&db);
            // A job cut off by a restart continues only when an admin resumes it.
            let _ = db.execute(
                "UPDATE zh_name_jobs SET status = 'paused', error = '服务重启中断，可继续执行', updated_at = ? WHERE status = 'running'",
                [util::now_secs()],
            );
        }
        Arc::new(Self { store, logs, ai, translate, pace, running: AtomicBool::new(false), stop: AtomicBool::new(false), live: Mutex::new(json!({})) })
    }

    fn arg_artist_id(body: &Value) -> String {
        let a = util::st(body, "artistId");
        if !a.is_empty() { a } else { util::st(body, "artist_id") }
    }

    fn arg_job_id(body: &Value) -> String {
        let j = util::st(body, "jobId");
        if !j.is_empty() { j } else { util::st(body, "job_id") }
    }

    fn scope_json(artist: &CanonicalArtist) -> Value {
        json!({
            "type": "artist",
            "artistId": artist.id,
            "artistName": artist.name,
            "artistGroupId": artist.group_id,
            "aliases": artist.aliases,
            "fields": ["title"],
            "overlayOnly": true,
        })
    }

    fn rows(&self) -> Vec<(i64, Map<String, Value>)> {
        let db = self.store.read_db();
        db.prepare("SELECT id, meta_json FROM source_tracks ORDER BY id")
            .and_then(|mut st| {
                st.query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?)))
                    .map(|it| it.flatten().map(|(id, mj)| (id, util::parse_json_or(&mj, json!({})).as_object().cloned().unwrap_or_default())).collect())
            })
            .unwrap_or_default()
    }

    /// Tracks in enabled sources whose `artist` credit explicitly includes `canonical_artist_id`
    /// after applying `artist_merges` (never matches title, album, or albumArtist).
    fn rows_for_artist(&self, canonical_artist_id: &str) -> Vec<(i64, Map<String, Value>)> {
        let merges = self.store.artist_merge_map();
        let db = self.store.read_db();
        db.prepare(
            "SELECT st.id, st.meta_json FROM source_tracks st
             JOIN sources s ON s.id = st.source_id
             WHERE s.enabled = 1
             ORDER BY st.id",
        )
        .and_then(|mut st| {
            st.query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?)))
                .map(|it| {
                    it.flatten()
                        .filter_map(|(id, mj)| {
                            let meta = util::parse_json_or(&mj, json!({})).as_object().cloned().unwrap_or_default();
                            let raw_artist = meta.get("artist").map(util::py_str).unwrap_or_default();
                            let hits = canonical_artists_for_credit(&raw_artist, &merges)
                                .iter()
                                .any(|(k, _)| k == canonical_artist_id);
                            hits.then_some((id, meta))
                        })
                        .collect()
                })
        })
        .unwrap_or_default()
    }

    fn job_scope(&self, id: &str) -> Option<(String, String, String, String)> {
        let db = self.store.read_db();
        db.query_row(
            "SELECT scope_artist_id, scope_artist_name, scope_fields, status FROM zh_name_jobs WHERE id = ?",
            [id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .optional()
        .ok()
        .flatten()
    }

    fn latest_job_id_for_artist(&self, artist_id: &str, statuses: Option<&[&str]>) -> Option<String> {
        let db = self.store.read_db();
        match statuses {
            Some(list) if !list.is_empty() => {
                let placeholders: Vec<&str> = list.iter().map(|_| "?").collect();
                let sql = format!(
                    "SELECT id FROM zh_name_jobs WHERE scope_artist_id = ? AND status IN ({}) ORDER BY created_at DESC, rowid DESC LIMIT 1",
                    placeholders.join(",")
                );
                let mut vals: Vec<&dyn rusqlite::ToSql> = Vec::with_capacity(1 + list.len());
                vals.push(&artist_id);
                for s in list {
                    vals.push(s);
                }
                db.query_row(&sql, vals.as_slice(), |r| r.get(0)).optional().ok().flatten()
            }
            _ => db
                .query_row(
                    "SELECT id FROM zh_name_jobs WHERE scope_artist_id = ? ORDER BY created_at DESC, rowid DESC LIMIT 1",
                    [artist_id],
                    |r| r.get(0),
                )
                .optional()
                .ok()
                .flatten(),
        }
    }

    fn scoped_translated_track_count(&self, canonical_artist_id: &str) -> usize {
        let rows = self.rows_for_artist(canonical_artist_id);
        let overrides = {
            let db = self.store.read_db();
            active_title_overrides(&db)
        };
        rows.iter()
            .filter(|(id, meta)| {
                let title = meta.get("title").map(util::py_str).unwrap_or_default().trim().to_string();
                overrides.get(id).is_some_and(|(orig, val, overlay_only)| {
                    if *overlay_only { title == orig.trim() } else { title == val.trim() }
                })
            })
            .count()
    }

    fn collect_pending_artist_titles(rows: &[(i64, Map<String, Value>)], dict: &Dict, artist: &CanonicalArtist) -> Vec<Item> {
        let mut order: Vec<String> = Vec::new();
        let mut meta_by_title: HashMap<String, (Class, usize, Vec<String>)> = HashMap::new();
        for (_, meta) in rows {
            let v = meta.get("title").map(util::py_str).unwrap_or_default().trim().to_string();
            let class = classify(&v);
            if !matches!(class, Class::Foreign | Class::Mixed) {
                continue;
            }
            let key = ("title".to_string(), v.clone());
            if !pending(dict.get(&key)) {
                continue;
            }
            let album = meta.get("album").map(util::py_str).unwrap_or_default().trim().to_string();
            let entry = meta_by_title.entry(v.clone()).or_insert_with(|| {
                order.push(v.clone());
                (class, 0, Vec::new())
            });
            entry.1 += 1;
            if !album.is_empty() && !entry.2.iter().any(|a| a == &album) && entry.2.len() < 3 {
                entry.2.push(album);
            }
        }
        order.sort();
        order
            .into_iter()
            .filter_map(|text| {
                let (class, count, albums) = meta_by_title.remove(&text)?;
                let mut context = Map::new();
                context.insert("artist".into(), json!(artist.name));
                context.insert("artistId".into(), json!(artist.id));
                context.insert("trackCount".into(), json!(count));
                if let Some(first) = albums.first() {
                    context.insert("album".into(), json!(first));
                }
                if !albums.is_empty() {
                    context.insert("albums".into(), json!(albums));
                }
                Some(Item { kind: "title".into(), text, class, context })
            })
            .collect()
    }

    /// Resolve an optional `(artist_id, job_id)` scope pair.
    /// Returns `Ok(None)` when neither is provided (or `job_id` refers to a full-library job with no `artist_id`).
    /// Rejects any mismatch between `job_id`'s locked artist and `artist_id`.
    fn resolve_artist_scope(&self, body: &Value, require_artist_if_job_given: bool) -> ApiResult<Option<(CanonicalArtist, Option<String>)>> {
        let raw_aid = Self::arg_artist_id(body);
        let raw_jid = Self::arg_job_id(body);
        if raw_aid.is_empty() && raw_jid.is_empty() {
            return Ok(None);
        }
        if !raw_jid.is_empty() {
            let Some((scope_aid, scope_aname, _, _)) = self.job_scope(&raw_jid) else {
                return util::fail(404, format!("找不到任务：{raw_jid}"));
            };
            if scope_aid.is_empty() {
                if !raw_aid.is_empty() {
                    return util::fail(400, format!("任务 {raw_jid} 为全库任务，不能与 artist_id 混用"));
                }
                if require_artist_if_job_given {
                    return util::fail(400, format!("任务 {raw_jid} 不是艺人范围任务"));
                }
                return Ok(None);
            }
            let artist = match self.store.resolve_canonical_artist(&scope_aid) {
                Ok(a) => a,
                Err(_) => CanonicalArtist {
                    group_id: format!("{scope_aid}\0"),
                    id: scope_aid.clone(),
                    name: if scope_aname.is_empty() { scope_aid.clone() } else { scope_aname },
                    aliases: vec![],
                },
            };
            if !raw_aid.is_empty() {
                let req = self.store.resolve_canonical_artist(&raw_aid)?;
                if req.id != artist.id {
                    return util::fail(
                        400,
                        format!("任务 {raw_jid} 已锁定艺人「{}」（{}），与请求的「{}」（{}）不一致", artist.name, artist.id, req.name, req.id),
                    );
                }
            }
            return Ok(Some((artist, Some(raw_jid))));
        }
        let artist = self.store.resolve_canonical_artist(&raw_aid)?;
        Ok(Some((artist, None)))
    }

    fn service(&self) -> Value {
        let cfg = self.ai.as_ref().map(|a| a.handle_config(&json!({}))).unwrap_or_else(|| json!({"configured": true, "provider": "test", "model": "test"}));
        let endpoint = util::s(&cfg, "endpoint");
        let host = endpoint.split("://").nth(1).unwrap_or(&endpoint).split('/').next().unwrap_or("").to_string();
        let model = util::s(&cfg, "model");
        json!({
            "configured": util::b(&cfg, "configured"),
            "provider": util::s(&cfg, "provider"),
            "host": if host.is_empty() && util::s(&cfg, "provider") == "managed" { "托管网关（服务器环境变量配置）".to_string() } else { host },
            "model": model,
        })
    }

    /// Names (by dictionary) the tracks need and that have no decision yet, with context for the prompt.
    fn collect_pending(&self, rows: &[(i64, Map<String, Value>)], dict: &Dict) -> Vec<Item> {
        let mut seen: HashSet<(String, String)> = HashSet::new();
        let mut items = Vec::new();
        for (_, meta) in rows {
            for f in FIELDS {
                let v = meta.get(f).map(util::py_str).unwrap_or_default().trim().to_string();
                let class = classify(&v);
                if !matches!(class, Class::Foreign | Class::Mixed) {
                    continue;
                }
                let key = (kind_of(f).to_string(), v.clone());
                if !pending(dict.get(&key)) || !seen.insert(key.clone()) {
                    continue;
                }
                let mut context = Map::new();
                let g = |k: &str| meta.get(k).map(util::py_str).unwrap_or_default().trim().to_string();
                match key.0.as_str() {
                    "title" => {
                        context.insert("artist".into(), json!(g("artist")));
                        context.insert("album".into(), json!(g("album")));
                    }
                    "album" => {
                        context.insert("artist".into(), json!(util::or(g("albumArtist"), &g("artist"))));
                    }
                    _ => {
                        context.insert("album".into(), json!(g("album")));
                    }
                }
                if !g("composer").is_empty() {
                    context.insert("composer".into(), json!(g("composer")));
                }
                if meta.get("classical").map(util::truthy).unwrap_or(false) {
                    context.insert("classical".into(), json!(true));
                }
                context.retain(|_, v| v.as_str().map(|s| !s.is_empty()).unwrap_or(true));
                items.push(Item { kind: key.0, text: v, class, context });
            }
        }
        // Single artists first, then combined artist credits, albums and titles, so the later
        // requests can be given the names already decided.
        let rank = |it: &Item| match it.kind.as_str() {
            "artist" if ARTIST_SPLIT.split(&it.text).count() <= 1 => 0,
            "artist" => 1,
            "album" => 2,
            _ => 3,
        };
        items.sort_by_key(rank);
        items
    }

    /// Decided artist names that appear in an item, so translations stay consistent.
    fn glossary(item: &Item, dict: &Dict) -> Map<String, Value> {
        let mut out = Map::new();
        let mut names: Vec<String> = Vec::new();
        if item.kind == "artist" {
            names.extend(ARTIST_SPLIT.split(&item.text).map(|s| s.trim().to_string()));
        }
        if let Some(a) = item.context.get("artist").and_then(Value::as_str) {
            names.push(a.trim().to_string());
            names.extend(ARTIST_SPLIT.split(a).map(|s| s.trim().to_string()));
        }
        for n in names {
            if n.is_empty() || n == item.text {
                continue;
            }
            if let Some(e) = dict.get(&("artist".to_string(), n.clone())).filter(|e| e.status == "ok") {
                out.insert(n, json!(e.value));
            }
        }
        out
    }

    fn translate_batch(&self, items: &[Item], dict: &Dict) -> Result<Vec<Entry>, String> {
        let with_glossary: Vec<Item> = items
            .iter()
            .map(|it| {
                let mut it = it.clone();
                let g = Self::glossary(&it, dict);
                if !g.is_empty() {
                    it.context.insert("glossary".into(), Value::Object(g));
                }
                it
            })
            .collect();
        let reply = (self.translate)(SYSTEM_PROMPT, &user_prompt(&with_glossary)).map_err(|e| e.message)?;
        if !JSON_BLOCK.is_match(&reply) {
            return Err("AI 回复不是 JSON".into());
        }
        Ok(read_reply(items, &reply))
    }

    // ── Preview ──

    pub fn preview(&self, body: &Value) -> ApiResult<Value> {
        let raw_aid = Self::arg_artist_id(body);
        if !raw_aid.is_empty() {
            let artist = self.store.resolve_canonical_artist(&raw_aid)?;
            return self.preview_artist(&artist, body);
        }
        let rows = self.rows();
        let dict = { let db = self.store.read_db(); load_dict(&db) };
        let mut field_counts: Map<String, Value> = Map::new();
        let mut tracks_needing = 0usize;
        let mut garbled_tracks = 0usize;
        for f in FIELDS {
            let mut m = Map::new();
            for c in [Class::Empty, Class::NoLetters, Class::Chinese, Class::Foreign, Class::Mixed, Class::Garbled] {
                m.insert(c.label().into(), json!(0));
            }
            field_counts.insert(f.into(), Value::Object(m));
        }
        let mut samples: HashMap<&'static str, Vec<Value>> = HashMap::new();
        for (id, meta) in &rows {
            let mut classes = Vec::new();
            for f in FIELDS {
                let v = meta.get(f).map(util::py_str).unwrap_or_default();
                let c = classify(&v);
                if let Some(n) = field_counts.get_mut(f).and_then(|m| m.get_mut(c.label())) {
                    *n = json!(n.as_i64().unwrap_or(0) + 1);
                }
                classes.push((f, v.trim().to_string(), c));
            }
            let needs = classes.iter().any(|(_, _, c)| c.needs_work());
            if needs {
                tracks_needing += 1;
            }
            if classes.iter().any(|(_, _, c)| *c == Class::Garbled) {
                garbled_tracks += 1;
            }
            let genre = meta.get("genre").map(util::py_str).unwrap_or_default();
            let classical = meta.get("classical").map(util::truthy).unwrap_or(false) || !meta.get("composer").map(util::py_str).unwrap_or_default().is_empty();
            let mut cats: Vec<&'static str> = Vec::new();
            if !needs && classes.iter().any(|(_, _, c)| *c == Class::Chinese) {
                cats.push("chinese");
            }
            if needs && ROCK.is_match(&genre) {
                cats.push("rock");
            }
            if classes.iter().any(|(_, v, _)| v.chars().any(is_kana_or_hangul)) {
                cats.push("japaneseKorean");
            }
            if needs && classical {
                cats.push("classical");
            }
            if classes.iter().any(|(_, v, c)| c.needs_work() && VERSION_HINT.is_match(v)) {
                cats.push("version");
            }
            if classes.iter().any(|(_, _, c)| *c == Class::Mixed) {
                cats.push("mixed");
            }
            if classes.iter().any(|(_, _, c)| *c == Class::Garbled) {
                cats.push("garbled");
            }
            for cat in cats {
                let list = samples.entry(cat).or_default();
                if list.len() < 3 {
                    let mut fields = Map::new();
                    for (f, v, c) in &classes {
                        let current = dict.get(&(kind_of(f).to_string(), v.clone()));
                        fields.insert((*f).into(), json!({
                            "value": v, "class": c.label(),
                            "decided": current.map(|e| json!({"value": e.value, "status": e.status, "reason": e.reason})).unwrap_or(Value::Null),
                        }));
                    }
                    list.push(json!({"id": id, "genre": genre, "classical": classical, "fields": fields}));
                }
            }
        }
        let pending_items = self.collect_pending(&rows, &dict);
        let mut unique: Map<String, Value> = Map::new();
        for k in ["artist", "album", "title"] {
            unique.insert(k.into(), json!(pending_items.iter().filter(|i| i.kind == k).count()));
        }
        let estimate = estimate(&pending_items, &util::s(&self.service(), "model"), self.pace);

        // Optional: ask the AI about the sample names only, without saving anything.
        let mut proposals: Vec<Value> = Vec::new();
        if util::b(body, "translate") {
            let wanted: HashSet<(String, String)> = samples
                .values()
                .flatten()
                .flat_map(|s| FIELDS.iter().map(move |f| (kind_of(f).to_string(), util::s(&s["fields"][*f], "value"))))
                .collect();
            let items: Vec<Item> = pending_items.iter().filter(|i| wanted.contains(&(i.kind.clone(), i.text.clone()))).take(60).cloned().collect();
            for chunk in items.chunks(BATCH) {
                match self.translate_batch(chunk, &dict) {
                    Ok(entries) => {
                        for (it, e) in chunk.iter().zip(entries) {
                            proposals.push(json!({"kind": it.kind, "original": it.text, "value": e.value, "status": e.status, "reason": e.reason}));
                        }
                    }
                    Err(e) => return util::fail(502, format!("样例翻译失败：{e}")),
                }
            }
        }
        Ok(json!({
            "ok": true,
            "totalTracks": rows.len(),
            "tracksNeedingWork": tracks_needing,
            "tracksWithGarbled": garbled_tracks,
            "fields": field_counts,
            "pendingNames": unique,
            "pendingNamesTotal": pending_items.len(),
            "dictionarySize": dict.len(),
            "service": self.service(),
            "outbound": "仅发送待翻译的曲名、艺人名、专辑名原文，以及同曲的艺人/专辑/作曲家名称和是否古典的标记作为参考；不发送文件路径、文件名、用户、令牌或音频内容。",
            "estimate": estimate,
            "samples": samples,
            "proposals": proposals,
            "job": self.status(&json!({}))["job"].clone(),
        }))
    }

    fn preview_artist(&self, artist: &CanonicalArtist, body: &Value) -> ApiResult<Value> {
        let rows = self.rows_for_artist(&artist.id);
        let (dict, overrides) = {
            let db = self.store.read_db();
            (load_artist_dict(&db, &artist.id), active_title_overrides(&db))
        };
        let mut title_counts: Map<String, Value> = Map::new();
        for c in [Class::Empty, Class::NoLetters, Class::Chinese, Class::Foreign, Class::Mixed, Class::Garbled] {
            title_counts.insert(c.label().into(), json!(0));
        }
        let mut already_chinese = 0usize;
        let mut non_letter_tracks = 0usize;
        let mut tracks_needing = 0usize;
        let mut tracks_pending_apply = 0usize;
        let mut tracks_with_override = 0usize;
        let mut garbled_tracks = 0usize;
        let mut distinct_all: HashSet<String> = HashSet::new();
        let mut distinct_chinese: HashSet<String> = HashSet::new();
        let mut distinct_needing: HashSet<String> = HashSet::new();
        let mut samples: HashMap<&'static str, Vec<Value>> = HashMap::new();

        for (id, meta) in &rows {
            let v = meta.get("title").map(util::py_str).unwrap_or_default().trim().to_string();
            let c = classify(&v);
            if let Some(n) = title_counts.get_mut(c.label()) {
                *n = json!(n.as_i64().unwrap_or(0) + 1);
            }
            if !v.is_empty() {
                distinct_all.insert(v.clone());
            }
            let active_ov = overrides.get(id).and_then(|(orig, val, overlay_only)| {
                let matched = if *overlay_only { v == orig.trim() } else { v == val.trim() };
                matched.then(|| val.clone())
            });
            if active_ov.is_some() {
                tracks_with_override += 1;
            }
            match c {
                Class::Chinese => {
                    already_chinese += 1;
                    distinct_chinese.insert(v.clone());
                }
                Class::Empty | Class::NoLetters => {
                    non_letter_tracks += 1;
                }
                Class::Foreign | Class::Mixed | Class::Garbled => {
                    tracks_needing += 1;
                    if active_ov.is_none() {
                        tracks_pending_apply += 1;
                    }
                    distinct_needing.insert(v.clone());
                    if c == Class::Garbled {
                        garbled_tracks += 1;
                    }
                }
            }
            let mut cats: Vec<&'static str> = Vec::new();
            if c == Class::Chinese {
                cats.push("chinese");
            }
            if c == Class::Foreign {
                cats.push("foreign");
            }
            if c == Class::Mixed {
                cats.push("mixed");
            }
            if c.needs_work() && VERSION_HINT.is_match(&v) {
                cats.push("version");
            }
            if c == Class::Garbled {
                cats.push("garbled");
            }
            let artist_raw = meta.get("artist").map(util::py_str).unwrap_or_default();
            let album_raw = meta.get("album").map(util::py_str).unwrap_or_default();
            for cat in cats {
                let list = samples.entry(cat).or_default();
                if list.len() < 5 {
                    let decided = dict.get(&("title".to_string(), v.clone()));
                    list.push(json!({
                        "id": id,
                        "title": v,
                        "artist": artist_raw,
                        "album": album_raw,
                        "class": c.label(),
                        "decided": decided.map(|e| json!({"value": e.value, "status": e.status, "reason": e.reason})).unwrap_or(Value::Null),
                        "activeOverride": active_ov,
                    }));
                }
            }
        }

        let pending_items = Self::collect_pending_artist_titles(&rows, &dict, artist);
        let mut proposals: Vec<Value> = Vec::new();
        if util::b(body, "translate") {
            let wanted: HashSet<String> = samples.values().flatten().map(|s| util::s(s, "title")).collect();
            let items: Vec<Item> = pending_items.iter().filter(|i| wanted.contains(&i.text)).take(60).cloned().collect();
            for chunk in items.chunks(BATCH) {
                match self.translate_batch(chunk, &dict) {
                    Ok(entries) => {
                        for (it, e) in chunk.iter().zip(entries) {
                            proposals.push(json!({"kind": it.kind, "original": it.text, "value": e.value, "status": e.status, "reason": e.reason}));
                        }
                    }
                    Err(e) => return util::fail(502, format!("样例翻译失败：{e}")),
                }
            }
        }
        let job = self.latest_job_id_for_artist(&artist.id, None).and_then(|id| self.job_row(&id)).unwrap_or(Value::Null);
        let mut fields = Map::new();
        fields.insert("title".into(), Value::Object(title_counts));
        Ok(json!({
            "ok": true,
            "artistId": artist.id,
            "artistName": artist.name,
            "artistGroupId": artist.group_id,
            "aliases": artist.aliases,
            "scope": Self::scope_json(artist),
            "totalTracks": rows.len(),
            "alreadyChineseTracks": already_chinese,
            "nonLetterTracks": non_letter_tracks,
            "tracksNeedingTranslation": tracks_needing,
            "tracksPendingApply": tracks_pending_apply,
            "tracksWithActiveOverride": tracks_with_override,
            "tracksNeedingWork": tracks_needing,
            "tracksWithGarbled": garbled_tracks,
            "distinctTitles": distinct_all.len(),
            "distinctChineseTitles": distinct_chinese.len(),
            "distinctNeedingTranslationTitles": distinct_needing.len(),
            "fields": fields,
            "pendingNames": {"artist": 0, "album": 0, "title": pending_items.len()},
            "pendingNamesTotal": pending_items.len(),
            "dictionarySize": dict.len(),
            "samples": samples,
            "proposals": proposals,
            "job": job,
        }))
    }

    // ── Job control ──

    fn job_row(&self, id: &str) -> Option<Value> {
        let db = self.store.read_db();
        db.query_row(
            "SELECT id, status, phase, actor, created_at, updated_at, finished_at, stats_json, error, scope_artist_id, scope_artist_name, scope_fields FROM zh_name_jobs WHERE id = ?",
            [id],
            |r| {
                let scope_aid: String = r.get(9)?;
                let scope_aname: String = r.get(10)?;
                let scope_fields_raw: String = r.get(11)?;
                let scope = if scope_aid.is_empty() {
                    json!({"type": "library", "fields": FIELDS, "overlayOnly": false})
                } else {
                    let fields: Vec<String> = if scope_fields_raw.trim().is_empty() {
                        vec!["title".into()]
                    } else {
                        scope_fields_raw.split(',').map(|s| s.trim().to_string()).filter(|s| !s.is_empty()).collect()
                    };
                    json!({
                        "type": "artist",
                        "artistId": scope_aid,
                        "artistName": if scope_aname.is_empty() { scope_aid.clone() } else { scope_aname.clone() },
                        "fields": fields,
                        "overlayOnly": true,
                    })
                };
                let mut obj = json!({
                    "id": r.get::<_, String>(0)?, "status": r.get::<_, String>(1)?, "phase": r.get::<_, String>(2)?,
                    "actor": r.get::<_, String>(3)?, "createdAt": r.get::<_, i64>(4)?, "updatedAt": r.get::<_, i64>(5)?,
                    "finishedAt": r.get::<_, i64>(6)?, "stats": util::parse_json_or(&r.get::<_, String>(7)?, json!({})),
                    "error": r.get::<_, String>(8)?,
                    "scope": scope,
                });
                if !scope_aid.is_empty() {
                    obj["artistId"] = json!(scope_aid);
                    obj["artistName"] = json!(if scope_aname.is_empty() { scope_aid } else { scope_aname });
                }
                Ok(obj)
            },
        )
        .optional()
        .ok()
        .flatten()
    }

    fn latest_job_id(&self) -> Option<String> {
        let db = self.store.read_db();
        db.query_row("SELECT id FROM zh_name_jobs ORDER BY created_at DESC, rowid DESC LIMIT 1", [], |r| r.get(0)).optional().ok().flatten()
    }

    fn latest_library_job_id(&self) -> Option<String> {
        let db = self.store.read_db();
        db.query_row(
            "SELECT id FROM zh_name_jobs WHERE scope_artist_id = '' ORDER BY created_at DESC, rowid DESC LIMIT 1",
            [],
            |r| r.get(0),
        )
        .optional()
        .ok()
        .flatten()
    }

    pub fn status(&self, body: &Value) -> Value {
        self.status_checked(body).unwrap_or_else(|e| json!({"ok": false, "error": e.message}))
    }

    pub fn status_checked(&self, body: &Value) -> ApiResult<Value> {
        let scope = self.resolve_artist_scope(body, false)?;
        let id = match &scope {
            Some((_, Some(jid))) => jid.clone(),
            Some((artist, None)) => self.latest_job_id_for_artist(&artist.id, None).unwrap_or_default(),
            None => util::or(Self::arg_job_id(body), &self.latest_job_id().unwrap_or_default()),
        };
        let mut job = if id.is_empty() { Value::Null } else { self.job_row(&id).unwrap_or(Value::Null) };
        if let Some(o) = job.as_object_mut() {
            if util::s(&self.live.lock(), "id") == id {
                if let Some(live) = self.live.lock().get("stats") {
                    o.insert("stats".into(), live.clone());
                }
            }
        }
        let mut out = json!({
            "ok": true,
            "running": self.running.load(Ordering::SeqCst),
            "job": job,
            "displayMode": self.store.zh_display_mode(),
            "translatedTracks": self.store.zh_translated_track_count(),
        });
        if let Some((artist, _)) = scope {
            out["artistId"] = json!(artist.id);
            out["artistName"] = json!(artist.name);
            out["scope"] = Self::scope_json(&artist);
            out["scopedTranslatedTracks"] = json!(self.scoped_translated_track_count(&artist.id));
        }
        Ok(out)
    }

    pub fn jobs(&self) -> Value {
        let db = self.store.read_db();
        let ids: Vec<String> = db
            .prepare("SELECT id FROM zh_name_jobs ORDER BY created_at DESC, rowid DESC LIMIT 20")
            .and_then(|mut st| st.query_map([], |r| r.get(0)).map(|it| it.flatten().collect()))
            .unwrap_or_default();
        drop(db);
        json!({"ok": true, "jobs": ids.iter().filter_map(|i| self.job_row(i)).collect::<Vec<_>>()})
    }

    fn save_job(&self, id: &str, status: &str, phase: &str, stats: &Value, error: &str) {
        let now = util::now_secs();
        let finished = if ["completed", "cancelled"].contains(&status) { now } else { 0 };
        let _ = self.store.db().execute(
            "UPDATE zh_name_jobs SET status = ?, phase = ?, stats_json = ?, error = ?, updated_at = ?, finished_at = ? WHERE id = ?",
            params![status, phase, util::to_json(stats), error, now, finished, id],
        );
        *self.live.lock() = json!({"id": id, "stats": stats});
    }

    /// Starts a new job, or resumes the latest unfinished one. `confirm` must be true: the
    /// admin has seen the preview (service, outbound data, cost) first.
    pub fn start(self: &Arc<Self>, body: &Value, actor: &str) -> ApiResult<Value> {
        if !util::b(body, "confirm") {
            return util::fail(400, "请先查看预览（服务、出站数据与预计费用），再确认启动");
        }
        // external: the names come from an outside translator (claim/submit); the job only writes them back.
        let external = util::b(body, "external");
        let scope = self.resolve_artist_scope(body, false)?;
        if !external && !self.service()["configured"].as_bool().unwrap_or(false) {
            return util::fail(503, "AI 大模型尚未配置，无法启动名称中文化任务");
        }
        // Validate explicit job_id state before taking the running lock.
        if let Some((_, Some(jid))) = &scope {
            if let Some((_, _, _, st)) = self.job_scope(jid) {
                if st == "completed" || st == "cancelled" {
                    return util::fail(409, format!("任务 {jid} 状态为 {st}，请不传 job_id 或传 fresh=true 启动新的写回任务"));
                }
            }
        }
        if self.running.swap(true, Ordering::SeqCst) {
            let cur = match &scope {
                Some((artist, _)) => self.status(&json!({"artistId": artist.id}))["job"].clone(),
                None => self.status(&json!({}))["job"].clone(),
            };
            return Ok(json!({"ok": true, "alreadyRunning": true, "job": cur}));
        }
        self.stop.store(false, Ordering::SeqCst);

        let fresh = util::b(body, "fresh");
        let (id, resumed) = match &scope {
            Some((artist, explicit_jid)) => {
                let adopt_id = if let Some(jid) = explicit_jid {
                    Some(jid.clone())
                } else if !fresh {
                    self.latest_job_id_for_artist(&artist.id, Some(&["claiming", "paused"]))
                        .filter(|id| {
                            self.job_row(id)
                                .map(|j| (util::s(&j["stats"], "mode") == "external") == external)
                                .unwrap_or(false)
                        })
                } else {
                    None
                };
                match adopt_id {
                    Some(jid) => {
                        let now = util::now_secs();
                        let db = self.store.db();
                        let _ = db.execute(
                            "UPDATE zh_name_artist_dict SET attempts = 0 WHERE artist_id = ? AND status = 'failed'",
                            [&artist.id],
                        );
                        let _ = db.execute(
                            "UPDATE zh_name_jobs SET status = 'running', phase = 'apply', error = '', updated_at = ? WHERE id = ?",
                            params![now, jid],
                        );
                        (jid, true)
                    }
                    None => {
                        let id = format!("zh-artist-{}-{}", util::now_secs(), util::token_hex(3));
                        let rows = self.rows_for_artist(&artist.id);
                        let res: ApiResult<()> = (|| {
                            let mut db = self.store.db();
                            let tx = db.transaction()?;
                            tx.execute(
                                "UPDATE zh_name_artist_dict SET attempts = 0 WHERE artist_id = ? AND status = 'failed'",
                                [&artist.id],
                            )?;
                            tx.execute(
                                "UPDATE zh_name_jobs SET status = 'cancelled', error = '已被新任务取代', finished_at = ? WHERE scope_artist_id = ? AND status IN ('paused', 'claiming')",
                                params![util::now_secs(), artist.id],
                            )?;
                            let now = util::now_secs();
                            let stats_init = json!({
                                "mode": if external { "external" } else { "ai" },
                                "scopeType": "artist",
                                "artistId": artist.id,
                                "artistName": artist.name,
                                "fields": ["title"],
                                "overlayOnly": true,
                            });
                            tx.execute(
                                "INSERT INTO zh_name_jobs (id, status, phase, actor, created_at, updated_at, stats_json, scope_artist_id, scope_artist_name, scope_fields)
                                 VALUES (?, 'running', 'snapshot', ?, ?, ?, ?, ?, ?, 'title')",
                                params![id, actor, now, now, stats_init.to_string(), artist.id, artist.name],
                            )?;
                            {
                                let mut ins = tx.prepare("INSERT OR IGNORE INTO zh_name_job_tracks (job_id, track_id) VALUES (?, ?)")?;
                                for (tid, meta) in &rows {
                                    let title = meta.get("title").map(util::py_str).unwrap_or_default();
                                    if classify(&title).needs_work() {
                                        ins.execute(params![id, tid])?;
                                    }
                                }
                            }
                            tx.commit()?;
                            Ok(())
                        })();
                        if let Err(e) = res {
                            self.running.store(false, Ordering::SeqCst);
                            return Err(e);
                        }
                        (id, false)
                    }
                }
            }
            None => {
                let resume = self.latest_library_job_id().and_then(|id| self.job_row(&id)).filter(|j| {
                    util::s(j, "status") == "paused" && !fresh && (util::s(&j["stats"], "mode") == "external") == external
                });
                match &resume {
                    Some(j) => {
                        let id = util::s(j, "id");
                        let _ = self.store.db().execute(
                            "UPDATE zh_name_jobs SET status = 'running', error = '', updated_at = ? WHERE id = ?",
                            params![util::now_secs(), id],
                        );
                        (id, true)
                    }
                    None => {
                        let id = format!("zh-{}-{}", util::now_secs(), util::token_hex(3));
                        let rows = self.rows();
                        let res: ApiResult<()> = (|| {
                            let mut db = self.store.db();
                            let tx = db.transaction()?;
                            // Names that failed in an earlier job get fresh attempts.
                            tx.execute("UPDATE zh_name_dict SET attempts = 0 WHERE status = 'failed'", [])?;
                            tx.execute(
                                "UPDATE zh_name_jobs SET status = 'cancelled', error = '已被新任务取代', finished_at = ? WHERE status = 'paused' AND scope_artist_id = ''",
                                [util::now_secs()],
                            )?;
                            let now = util::now_secs();
                            tx.execute(
                                "INSERT INTO zh_name_jobs (id, status, phase, actor, created_at, updated_at, stats_json, scope_artist_id, scope_artist_name, scope_fields)
                                 VALUES (?, 'running', 'snapshot', ?, ?, ?, ?, '', '', '')",
                                params![id, actor, now, now, json!({"mode": if external { "external" } else { "ai" }}).to_string()],
                            )?;
                            {
                                let mut ins = tx.prepare("INSERT OR IGNORE INTO zh_name_job_tracks (job_id, track_id) VALUES (?, ?)")?;
                                for (tid, meta) in &rows {
                                    if FIELDS.iter().any(|f| classify(&meta.get(*f).map(util::py_str).unwrap_or_default()).needs_work()) {
                                        ins.execute(params![id, tid])?;
                                    }
                                }
                            }
                            tx.commit()?;
                            Ok(())
                        })();
                        if let Err(e) = res {
                            self.running.store(false, Ordering::SeqCst);
                            return Err(e);
                        }
                        (id, false)
                    }
                }
            }
        };

        let log_scope = match &scope {
            Some((artist, _)) => format!("（艺人：{} / {}，仅曲名覆盖）", artist.name, artist.id),
            None => String::new(),
        };
        self.logs.add("INFO", "library", &format!("{}名称中文化任务 {id}{log_scope}", if resumed { "继续" } else { "启动" }), actor);
        let me = self.clone();
        let job = id.clone();
        let actor = actor.to_string();
        let spawned = std::thread::Builder::new().name("zh-names".into()).spawn(move || {
            me.run(&job, &actor);
            me.running.store(false, Ordering::SeqCst);
        });
        if spawned.is_err() {
            self.running.store(false, Ordering::SeqCst);
            return util::fail(500, "无法启动后台任务");
        }
        let mut resp = json!({"ok": true, "resumed": resumed, "job": self.job_row(&id)});
        if let Some((artist, _)) = scope {
            resp["artistId"] = json!(artist.id);
            resp["artistName"] = json!(artist.name);
            resp["scope"] = Self::scope_json(&artist);
        }
        Ok(resp)
    }

    pub fn pause(&self) -> Value {
        self.stop.store(true, Ordering::SeqCst);
        json!({"ok": true, "stopping": self.running.load(Ordering::SeqCst)})
    }

    /// Ends a paused or claiming job for good; applied changes stay (use rollback to undo them).
    pub fn cancel(&self, body: &Value) -> ApiResult<Value> {
        if self.running.load(Ordering::SeqCst) {
            return util::fail(409, "任务运行中，请先暂停");
        }
        let scope = self.resolve_artist_scope(body, false)?;
        let id = match &scope {
            Some((_, Some(jid))) => jid.clone(),
            Some((artist, None)) => self.latest_job_id_for_artist(&artist.id, Some(&["claiming", "paused"])).unwrap_or_default(),
            None => util::or(Self::arg_job_id(body), &self.latest_job_id().unwrap_or_default()),
        };
        if id.is_empty() {
            return Ok(json!({"ok": false, "jobId": ""}));
        }
        let n = self.store.db().execute(
            "UPDATE zh_name_jobs SET status = 'cancelled', finished_at = ?, updated_at = ? WHERE id = ? AND status IN ('paused', 'claiming')",
            params![util::now_secs(), util::now_secs(), id],
        )?;
        let mut resp = json!({"ok": n > 0, "jobId": id, "job": self.job_row(&id)});
        if let Some((artist, _)) = scope {
            resp["artistId"] = json!(artist.id);
            resp["artistName"] = json!(artist.name);
            resp["scope"] = Self::scope_json(&artist);
        }
        Ok(resp)
    }

    fn snapshot_rows(&self, job: &str, only_open: bool) -> Vec<(i64, Map<String, Value>)> {
        let db = self.store.read_db();
        let sql = format!(
            "SELECT t.id, t.meta_json FROM zh_name_job_tracks j JOIN source_tracks t ON t.id = j.track_id WHERE j.job_id = ?{} ORDER BY t.id",
            if only_open { " AND j.outcome = ''" } else { "" }
        );
        db.prepare(&sql)
            .and_then(|mut st| {
                st.query_map([job], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?)))
                    .map(|it| it.flatten().map(|(id, mj)| (id, util::parse_json_or(&mj, json!({})).as_object().cloned().unwrap_or_default())).collect())
            })
            .unwrap_or_default()
    }

    fn run(&self, job: &str, actor: &str) {
        let mut stats = self.job_row(job).map(|j| j["stats"].clone()).filter(Value::is_object).unwrap_or_else(|| json!({}));
        let (scope_artist_id, scope_artist_name, _, _) = self.job_scope(job).unwrap_or_default();
        let artist_scoped = !scope_artist_id.is_empty();
        let total: i64 = self.store.read_db().query_row("SELECT COUNT(*) FROM zh_name_job_tracks WHERE job_id = ?", [job], |r| r.get(0)).unwrap_or(0);
        stats["total"] = json!(total);
        for k in ["aiRequests", "aiErrors", "namesTranslated", "namesKept", "namesReview", "namesFailed"] {
            if stats.get(k).is_none() {
                stats[k] = json!(0);
            }
        }
        self.count_outcomes(job, &mut stats);
        let bump = |stats: &mut Value, k: &str, n: i64| stats[k] = json!(stats[k].as_i64().unwrap_or(0) + n);

        // Phase 2: translate the names the snapshot needs (unless an outside translator did).
        let external = util::s(&stats, "mode") == "external";
        self.save_job(job, "running", "translate", &stats, "");
        let mut consecutive = 0usize;
        for _round in 0..if external { 0 } else { MAX_ATTEMPTS } {
            let rows = self.snapshot_rows(job, true);
            let mut dict = {
                let db = self.store.read_db();
                if artist_scoped { load_artist_dict(&db, &scope_artist_id) } else { load_dict(&db) }
            };
            let items = if artist_scoped {
                let ca = CanonicalArtist {
                    group_id: format!("{scope_artist_id}\0"),
                    id: scope_artist_id.clone(),
                    name: if scope_artist_name.is_empty() { scope_artist_id.clone() } else { scope_artist_name.clone() },
                    aliases: vec![],
                };
                Self::collect_pending_artist_titles(&rows, &dict, &ca)
            } else {
                self.collect_pending(&rows, &dict)
            };
            stats["namesPending"] = json!(items.len());
            if items.is_empty() {
                break;
            }
            for chunk in items.chunks(BATCH) {
                if self.stop.load(Ordering::SeqCst) {
                    self.save_job(job, "paused", "translate", &stats, "已暂停");
                    self.logs.add("INFO", "library", &format!("名称中文化任务 {job} 已暂停（翻译阶段）"), actor);
                    return;
                }
                bump(&mut stats, "aiRequests", 1);
                let result = self.translate_batch(chunk, &dict);
                let db = self.store.db();
                match result {
                    Ok(entries) => {
                        consecutive = 0;
                        for (it, mut e) in chunk.iter().zip(entries) {
                            let before = dict.get(&(it.kind.clone(), it.text.clone())).map(|e| e.attempts).unwrap_or(0);
                            e.attempts += before;
                            let k = match e.status.as_str() {
                                "ok" => "namesTranslated",
                                "keep" => "namesKept",
                                "review" => "namesReview",
                                _ => "namesFailed",
                            };
                            bump(&mut stats, k, 1);
                            if artist_scoped {
                                save_artist_entry(&db, &scope_artist_id, &it.kind, &it.text, &e, "ai", job);
                            } else {
                                save_entry(&db, &it.kind, &it.text, &e, "ai", job);
                            }
                            dict.insert((it.kind.clone(), it.text.clone()), e);
                        }
                    }
                    Err(err) => {
                        consecutive += 1;
                        bump(&mut stats, "aiErrors", 1);
                        stats["lastError"] = json!(util::clip(&err, 200));
                        for it in chunk {
                            let before = dict.get(&(it.kind.clone(), it.text.clone())).map(|e| e.attempts).unwrap_or(0);
                            let e = Entry { value: String::new(), status: "failed".into(), reason: util::clip(&err, 200), attempts: before + 1 };
                            if artist_scoped {
                                save_artist_entry(&db, &scope_artist_id, &it.kind, &it.text, &e, "ai", job);
                            } else {
                                save_entry(&db, &it.kind, &it.text, &e, "ai", job);
                            }
                            dict.insert((it.kind.clone(), it.text.clone()), e);
                        }
                    }
                }
                drop(db);
                stats["namesPending"] = json!(stats["namesPending"].as_i64().unwrap_or(0) - chunk.len() as i64);
                self.save_job(job, "running", "translate", &stats, "");
                if consecutive >= MAX_CONSECUTIVE_ERRORS {
                    let msg = format!("AI 服务连续 {consecutive} 次请求失败，任务已自动暂停：{}", util::s(&stats, "lastError"));
                    self.save_job(job, "paused", "translate", &stats, &msg);
                    self.logs.add("WARN", "library", &format!("名称中文化任务 {job}：{msg}"), actor);
                    return;
                }
                std::thread::sleep(self.pace);
            }
        }

        // Phase 3: write the names back, track by track.
        self.save_job(job, "running", "apply", &stats, "");
        let dict = {
            let db = self.store.read_db();
            if artist_scoped { load_artist_dict(&db, &scope_artist_id) } else { load_dict(&db) }
        };
        let open = self.snapshot_rows(job, true);
        let mut since_sync = 0usize;
        for chunk in open.chunks(APPLY_CHUNK) {
            if self.stop.load(Ordering::SeqCst) {
                self.store.sync_mirror_from_db();
                self.count_outcomes(job, &mut stats);
                self.save_job(job, "paused", "apply", &stats, "已暂停");
                return;
            }
            // A storage scan rewrites whole sources: let it finish first.
            while self.store.scan_snapshot().get("active") == Some(&json!(true)) && !self.stop.load(Ordering::SeqCst) {
                std::thread::sleep(Duration::from_secs(3));
            }
            let ids: Vec<i64> = chunk.iter().map(|(id, _)| *id).collect();
            let res = if artist_scoped {
                self.apply_tracks_artist_overlay(job, &ids, &dict, &scope_artist_id)
            } else {
                self.apply_tracks(job, &ids, &dict)
            };
            if let Err(e) = res {
                stats["lastError"] = json!(format!("写回失败：{}", e.message));
            }
            since_sync += chunk.len();
            if since_sync >= MIRROR_EVERY {
                self.store.sync_mirror_from_db();
                since_sync = 0;
            }
            self.count_outcomes(job, &mut stats);
            self.save_job(job, "running", "apply", &stats, "");
        }
        self.store.sync_mirror_from_db();
        self.count_outcomes(job, &mut stats);
        self.save_job(job, "completed", "done", &stats, "");
        self.logs.add(
            "INFO",
            "library",
            &format!(
                "名称中文化任务 {job} 完成：共 {} 首，成功 {}，跳过 {}，待复核 {}，失败 {}，改动字段 {}",
                stats["total"], stats["succeeded"], stats["skipped"], stats["review"], stats["failed"], stats["fieldsChanged"]
            ),
            actor,
        );
    }

    /// Writes display-only Chinese title overrides for an artist-scoped job.
    /// Never modifies `source_tracks.meta_json`, files, filenames, embedded tags, or other artists.
    fn apply_tracks_artist_overlay(&self, job: &str, ids: &[i64], dict: &Dict, canonical_artist_id: &str) -> ApiResult<()> {
        let merges = self.store.artist_merge_map();
        let mut db = self.store.db();
        let tx = db.transaction()?;
        let now = util::now_secs();
        for tid in ids {
            let mj: Option<String> = tx.query_row("SELECT meta_json FROM source_tracks WHERE id = ?", [tid], |r| r.get(0)).optional()?;
            let Some(mj) = mj else {
                tx.execute("UPDATE zh_name_job_tracks SET outcome = 'skipped', detail = '0|曲目已不在曲库' WHERE job_id = ? AND track_id = ?", params![job, tid])?;
                continue;
            };
            let meta = util::parse_json_or(&mj, json!({})).as_object().cloned().unwrap_or_default();
            let raw_artist = meta.get("artist").map(util::py_str).unwrap_or_default();
            let in_scope = canonical_artists_for_credit(&raw_artist, &merges)
                .iter()
                .any(|(k, _)| k == canonical_artist_id);
            if !in_scope {
                tx.execute("UPDATE zh_name_job_tracks SET outcome = 'skipped', detail = '0|曲目不在任务艺人范围内' WHERE job_id = ? AND track_id = ?", params![job, tid])?;
                continue;
            }
            let plan = plan_track_fields(&meta, dict, &["title"]);
            let mut applied = 0usize;
            for (field, original, value) in &plan.changes {
                let existing: Option<(String, String, i64)> = tx
                    .query_row(
                        "SELECT original, value, overlay_only FROM zh_name_changes WHERE track_id = ? AND field = ? AND rolled_back_at = 0",
                        params![tid, field],
                        |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
                    )
                    .optional()?;
                if existing.as_ref().is_some_and(|(eo, ev, eo_only)| eo == original && ev == value && *eo_only == 1) {
                    continue;
                }
                tx.execute(
                    "INSERT INTO zh_name_changes (track_id, field, original, value, job_id, applied_at, rolled_back_at, overlay_only) VALUES (?, ?, ?, ?, ?, ?, 0, 1)
                     ON CONFLICT(track_id, field) DO UPDATE SET original = excluded.original, value = excluded.value,
                     job_id = excluded.job_id, applied_at = excluded.applied_at, rolled_back_at = 0, overlay_only = 1",
                    params![tid, field, original, value, job, now],
                )?;
                applied += 1;
            }
            let outcome = if !plan.failed.is_empty() {
                "failed"
            } else if !plan.review.is_empty() {
                "review"
            } else if applied > 0 {
                "succeeded"
            } else {
                "skipped"
            };
            let detail: Vec<String> = plan
                .failed
                .iter()
                .map(|(f, r)| format!("{f}: 失败 {r}"))
                .chain(plan.review.iter().map(|(f, r)| format!("{f}: 待复核 {r}")))
                .collect();
            tx.execute(
                "UPDATE zh_name_job_tracks SET outcome = ?, detail = ? WHERE job_id = ? AND track_id = ?",
                params![outcome, format!("{applied}|{}", detail.join("；")), job, tid],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    /// Writes the planned names of these tracks (reading each track's current values again).
    fn apply_tracks(&self, job: &str, ids: &[i64], dict: &Dict) -> ApiResult<()> {
        let mut db = self.store.db();
        let tx = db.transaction()?;
        let now = util::now_secs();
        for tid in ids {
            let mj: Option<String> = tx.query_row("SELECT meta_json FROM source_tracks WHERE id = ?", [tid], |r| r.get(0)).optional()?;
            let Some(mj) = mj else {
                tx.execute("UPDATE zh_name_job_tracks SET outcome = 'skipped', detail = '曲目已不在曲库' WHERE job_id = ? AND track_id = ?", params![job, tid])?;
                continue;
            };
            let mut meta = util::parse_json_or(&mj, json!({})).as_object().cloned().unwrap_or_default();
            let plan = plan_track(&meta, dict);
            for (field, original, value) in &plan.changes {
                meta.insert(field.clone(), json!(value));
                tx.execute(
                    "INSERT INTO zh_name_changes (track_id, field, original, value, job_id, applied_at, rolled_back_at, overlay_only) VALUES (?, ?, ?, ?, ?, ?, 0, 0)
                     ON CONFLICT(track_id, field) DO UPDATE SET original = excluded.original, value = excluded.value,
                     job_id = excluded.job_id, applied_at = excluded.applied_at, rolled_back_at = 0, overlay_only = 0",
                    params![tid, field, original, value, job, now],
                )?;
            }
            if !plan.changes.is_empty() {
                tx.execute("UPDATE source_tracks SET meta_json = ? WHERE id = ?", params![util::to_json(&Value::Object(meta)), tid])?;
            }
            let detail: Vec<String> = plan
                .failed
                .iter()
                .map(|(f, r)| format!("{f}: 失败 {r}"))
                .chain(plan.review.iter().map(|(f, r)| format!("{f}: 待复核 {r}")))
                .collect();
            tx.execute(
                "UPDATE zh_name_job_tracks SET outcome = ?, detail = ? WHERE job_id = ? AND track_id = ?",
                params![plan.outcome(), format!("{}|{}", plan.changes.len(), detail.join("；")), job, tid],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    fn count_outcomes(&self, job: &str, stats: &mut Value) {
        let db = self.store.read_db();
        let mut counts: HashMap<String, i64> = HashMap::new();
        let mut fields = 0i64;
        if let Ok(mut st) = db.prepare("SELECT outcome, detail FROM zh_name_job_tracks WHERE job_id = ?") {
            if let Ok(it) = st.query_map([job], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))) {
                for (o, d) in it.flatten() {
                    *counts.entry(o).or_default() += 1;
                    fields += d.split('|').next().and_then(|n| n.parse::<i64>().ok()).unwrap_or(0);
                }
            }
        }
        let done: i64 = counts.iter().filter(|(k, _)| !k.is_empty()).map(|(_, v)| *v).sum();
        stats["processed"] = json!(done);
        for k in ["succeeded", "skipped", "review", "failed"] {
            stats[k] = json!(counts.get(k).copied().unwrap_or(0));
        }
        stats["fieldsChanged"] = json!(fields);
    }

    // ── Outside translator (e.g. a local Codex session over MCP) ──

    /// Names that still need a translation, with context and the naming rules.
    /// When `artist_id` (or a scoped `job_id`) is supplied, creates/reuses a persisted artist-scoped
    /// claiming task locked to that canonical artist (title field only) and never touches other artists.
    pub fn claim(&self, body: &Value) -> ApiResult<Value> {
        let limit = util::i(body, "limit", 60).clamp(1, 200) as usize;
        let kind = util::s(body, "kind");
        if let Some((artist, explicit_jid)) = self.resolve_artist_scope(body, true)? {
            if !kind.is_empty() && kind != "title" {
                return util::fail(400, "按艺人范围中文化仅处理曲名（title），不翻译艺人名或专辑名");
            }
            let fresh = util::b(body, "fresh");
            let job_id = match explicit_jid {
                Some(jid) => {
                    let status = self.job_scope(&jid).map(|(_, _, _, s)| s).unwrap_or_default();
                    if status == "cancelled" {
                        return util::fail(409, format!("任务 {jid} 已取消，请不传 job_id 重新领取"));
                    }
                    if status == "running" {
                        return util::fail(409, format!("任务 {jid} 正在写回中"));
                    }
                    if status == "completed" {
                        return util::fail(409, format!("任务 {jid} 已完成，请不传 job_id 或传 fresh=true 创建新批次"));
                    }
                    jid
                }
                None => {
                    let existing = if !fresh {
                        self.latest_job_id_for_artist(&artist.id, Some(&["claiming"]))
                    } else {
                        None
                    };
                    match existing {
                        Some(jid) => jid,
                        None => {
                            let id = format!("zh-artist-{}-{}", util::now_secs(), util::token_hex(3));
                            let rows = self.rows_for_artist(&artist.id);
                            let mut db = self.store.db();
                            let tx = db.transaction()?;
                            if fresh {
                                tx.execute(
                                    "UPDATE zh_name_jobs SET status = 'cancelled', error = '已被新领取任务取代', finished_at = ? WHERE scope_artist_id = ? AND status = 'claiming'",
                                    params![util::now_secs(), artist.id],
                                )?;
                            }
                            let now = util::now_secs();
                            let needing_ids: Vec<i64> = rows
                                .iter()
                                .filter(|(_, meta)| classify(&meta.get("title").map(util::py_str).unwrap_or_default()).needs_work())
                                .map(|(tid, _)| *tid)
                                .collect();
                            let snapshot_count = needing_ids.len() as i64;
                            let stats_init = json!({
                                "mode": "external",
                                "scopeType": "artist",
                                "artistId": artist.id,
                                "artistName": artist.name,
                                "fields": ["title"],
                                "overlayOnly": true,
                                "total": snapshot_count,
                            });
                            tx.execute(
                                "INSERT INTO zh_name_jobs (id, status, phase, actor, created_at, updated_at, stats_json, scope_artist_id, scope_artist_name, scope_fields)
                                 VALUES (?, 'claiming', 'claim', 'MCP', ?, ?, ?, ?, ?, 'title')",
                                params![id, now, now, stats_init.to_string(), artist.id, artist.name],
                            )?;
                            {
                                let mut ins = tx.prepare("INSERT OR IGNORE INTO zh_name_job_tracks (job_id, track_id) VALUES (?, ?)")?;
                                for tid in needing_ids {
                                    ins.execute(params![id, tid])?;
                                }
                            }
                            tx.commit()?;
                            id
                        }
                    }
                }
            };
            let rows = self.snapshot_rows(&job_id, false);
            let dict = { let db = self.store.read_db(); load_artist_dict(&db, &artist.id) };
            let pending = Self::collect_pending_artist_titles(&rows, &dict, &artist);
            let items: Vec<Value> = pending
                .iter()
                .take(limit)
                .map(|it| {
                    json!({
                        "kind": "title",
                        "original": it.text,
                        "class": it.class.label(),
                        "artistId": artist.id,
                        "artistName": artist.name,
                        "context": it.context,
                    })
                })
                .collect();
            return Ok(json!({
                "ok": true,
                "jobId": job_id,
                "artistId": artist.id,
                "artistName": artist.name,
                "artistGroupId": artist.group_id,
                "aliases": artist.aliases,
                "scope": Self::scope_json(&artist),
                "remaining": pending.len(),
                "returned": items.len(),
                "rules": ARTIST_TITLE_PROMPT,
                "submit": "用 action=submit 并携带 job_id 或 artist_id 交回，每项 {kind:\"title\", original, zh, sure}：original 原样照抄；zh 为简体中文曲名；与原文相同表示保留原文；拼音转写无法可靠确认正式中文曲名时写 sure=false 进入待复核。服务器将严格校验条目属于该任务锁定的艺人范围。",
                "items": items,
            }));
        }

        let rows = self.rows();
        let dict = { let db = self.store.read_db(); load_dict(&db) };
        let pending: Vec<Item> = self.collect_pending(&rows, &dict).into_iter().filter(|i| kind.is_empty() || i.kind == kind).collect();
        let items: Vec<Value> = pending
            .iter()
            .take(limit)
            .map(|it| {
                let mut ctx = it.context.clone();
                let g = Self::glossary(it, &dict);
                if !g.is_empty() {
                    ctx.insert("glossary".into(), Value::Object(g));
                }
                json!({"kind": it.kind, "original": it.text, "class": it.class.label(), "context": ctx})
            })
            .collect();
        Ok(json!({
            "ok": true,
            "remaining": pending.len(),
            "returned": items.len(),
            "rules": SYSTEM_PROMPT,
            "submit": "用 action=submit 交回，每项 {kind, original, zh, sure}：kind 与 original 原样照抄；zh 为简体中文名；与原文相同表示保留原文；拿不准写 sure=false。每个领取到的名称都要交回，否则会一直留在清单里。",
            "items": items,
        }))
    }

    /// Translations from an outside translator, checked exactly like the AI's answers.
    /// When scoped by `artist_id` / `job_id`, strictly validates every submitted item belongs to
    /// that artist's locked title scope, rejects out-of-scope entries, and writes only to `zh_name_artist_dict`.
    pub fn submit(&self, body: &Value, actor: &str) -> ApiResult<Value> {
        let rows = util::as_arr(body.get("items"));
        if rows.is_empty() {
            return util::fail(400, "items 为空");
        }
        if rows.len() > 500 {
            return util::fail(400, "每次最多提交 500 项");
        }
        let source = util::clip(&util::or(util::s(body, "source"), "external"), 32);

        if let Some((artist, explicit_jid)) = self.resolve_artist_scope(body, true)? {
            let locked_jid = match explicit_jid {
                Some(jid) => {
                    let st = self.job_scope(&jid).map(|(_, _, _, s)| s).unwrap_or_default();
                    if st == "cancelled" {
                        return util::fail(409, format!("任务 {jid} 已取消，无法提交译名"));
                    }
                    Some(jid)
                }
                None => self.latest_job_id_for_artist(&artist.id, Some(&["claiming", "paused"])),
            };
            let scoped_rows = match &locked_jid {
                Some(jid) => self.snapshot_rows(jid, false),
                None => self.rows_for_artist(&artist.id),
            };
            let allowed_titles: HashSet<String> = scoped_rows
                .iter()
                .filter_map(|(_, meta)| {
                    let t = meta.get("title").map(util::py_str).unwrap_or_default().trim().to_string();
                    matches!(classify(&t), Class::Foreign | Class::Mixed).then_some(t)
                })
                .collect();

            let (mut counts, mut rejected) = (HashMap::<String, i64>::new(), Vec::new());
            let mut out_of_scope_rejected = 0i64;
            let mut decided = Vec::new();
            for r in rows {
                let kind = util::st(r, "kind");
                let original = util::py_str(r.get("original").unwrap_or(&Value::Null)).trim().to_string();
                if kind != "title" {
                    out_of_scope_rejected += 1;
                    rejected.push(json!({
                        "kind": kind,
                        "original": original,
                        "code": "out_of_scope_kind",
                        "reason": "艺人范围任务仅允许提交曲名（title），已拒绝非曲名条目",
                    }));
                    continue;
                }
                let class = classify(&original);
                if !matches!(class, Class::Foreign | Class::Mixed) {
                    rejected.push(json!({
                        "kind": kind,
                        "original": original,
                        "reason": format!("该原文不需要翻译（{}）", class.label()),
                    }));
                    continue;
                }
                if !allowed_titles.contains(&original) {
                    out_of_scope_rejected += 1;
                    rejected.push(json!({
                        "kind": kind,
                        "original": original,
                        "code": "out_of_scope",
                        "reason": format!("该曲名不属于当前任务的艺人范围（{} / {}），已拒绝", artist.name, artist.id),
                    }));
                    continue;
                }
                let item = Item { kind: kind.clone(), text: original.clone(), class, context: Map::new() };
                let sure = r.get("sure").map(util::truthy).unwrap_or(true);
                let mut e = judge(&item, &util::st(r, "zh"), sure);
                e.attempts = 0;
                *counts.entry(e.status.clone()).or_default() += 1;
                if e.status == "review" {
                    rejected.push(json!({"kind": kind, "original": original, "zh": e.value, "reason": e.reason, "status": "review"}));
                }
                decided.push((kind, original, e));
            }
            {
                let db = self.store.db();
                let jid_str = locked_jid.as_deref().unwrap_or("");
                for (kind, original, e) in &decided {
                    save_artist_entry(&db, &artist.id, kind, original, e, &source, jid_str);
                }
            }
            let c = |k: &str| counts.get(k).copied().unwrap_or(0);
            self.logs.add(
                "INFO",
                "library",
                &format!(
                    "名称中文化（艺人：{} / {}）：外部翻译（{source}）提交 {} 项：采用 {}，保留原文 {}，待复核 {}，越界拒收 {}",
                    artist.name, artist.id, decided.len(), c("ok"), c("keep"), c("review"), out_of_scope_rejected
                ),
                actor,
            );
            let dict = { let db = self.store.read_db(); load_artist_dict(&db, &artist.id) };
            let remaining = Self::collect_pending_artist_titles(&scoped_rows, &dict, &artist).len();
            return Ok(json!({
                "ok": true,
                "jobId": locked_jid,
                "artistId": artist.id,
                "artistName": artist.name,
                "scope": Self::scope_json(&artist),
                "accepted": c("ok"),
                "kept": c("keep"),
                "review": c("review"),
                "outOfScopeRejected": out_of_scope_rejected,
                "rejected": rejected,
                "remaining": remaining,
            }));
        }

        let (mut counts, mut rejected) = (HashMap::<String, i64>::new(), Vec::new());
        let mut decided = Vec::new();
        for r in rows {
            let kind = util::st(r, "kind");
            let original = util::py_str(r.get("original").unwrap_or(&Value::Null)).trim().to_string();
            if !["title", "artist", "album"].contains(&kind.as_str()) {
                rejected.push(json!({"kind": kind, "original": original, "reason": "kind 只能是 title、artist 或 album"}));
                continue;
            }
            let class = classify(&original);
            if !matches!(class, Class::Foreign | Class::Mixed) {
                rejected.push(json!({"kind": kind, "original": original, "reason": format!("该原文不需要翻译（{}）", class.label())}));
                continue;
            }
            let item = Item { kind: kind.clone(), text: original.clone(), class, context: Map::new() };
            let sure = r.get("sure").map(util::truthy).unwrap_or(true);
            let mut e = judge(&item, &util::st(r, "zh"), sure);
            e.attempts = 0;
            *counts.entry(e.status.clone()).or_default() += 1;
            if e.status == "review" {
                rejected.push(json!({"kind": kind, "original": original, "zh": e.value, "reason": e.reason, "status": "review"}));
            }
            decided.push((kind, original, e));
        }
        {
            let db = self.store.db();
            for (kind, original, e) in &decided {
                save_entry(&db, kind, original, e, &source, "");
            }
        }
        let c = |k: &str| counts.get(k).copied().unwrap_or(0);
        self.logs.add("INFO", "library", &format!("名称中文化：外部翻译（{source}）提交 {} 项：采用 {}，保留原文 {}，待复核 {}", decided.len(), c("ok"), c("keep"), c("review")), actor);
        let rows_all = self.rows();
        let dict = { let db = self.store.read_db(); load_dict(&db) };
        let remaining = self.collect_pending(&rows_all, &dict).len();
        Ok(json!({"ok": true, "accepted": c("ok"), "kept": c("keep"), "review": c("review"), "rejected": rejected, "remaining": remaining}))
    }

    // ── Review list, manual decisions, rollback ──

    /// Names awaiting review or that failed, with how many tracks use them.
    pub fn issues(&self, body: &Value) -> Value {
        self.issues_checked(body).unwrap_or_else(|e| json!({"ok": false, "error": e.message}))
    }

    pub fn issues_checked(&self, body: &Value) -> ApiResult<Value> {
        let status = util::or(util::s(body, "status"), "review");
        let statuses: Vec<&str> = if status == "all" { vec!["review", "failed"] } else { vec![status.as_str()] };
        let limit = util::i(body, "limit", 200).clamp(1, 2000) as usize;
        let scope = self.resolve_artist_scope(body, false)?;

        if let Some((artist, explicit_jid)) = scope {
            let rows = match &explicit_jid {
                Some(jid) => self.snapshot_rows(jid, false),
                None => self.rows_for_artist(&artist.id),
            };
            let mut uses: HashMap<(String, String), Vec<i64>> = HashMap::new();
            let mut garbled: Vec<Value> = Vec::new();
            for (id, meta) in &rows {
                let v = meta.get("title").map(util::py_str).unwrap_or_default().trim().to_string();
                let c = classify(&v);
                if c == Class::Garbled && statuses.contains(&"review") && garbled.len() < limit {
                    garbled.push(json!({"kind": "title", "field": "title", "original": v, "status": "review", "reason": "疑似乱码", "value": "", "tracks": 1, "trackIds": [id]}));
                }
                if matches!(c, Class::Foreign | Class::Mixed) {
                    uses.entry(("title".to_string(), v)).or_default().push(*id);
                }
            }
            let dict = { let db = self.store.read_db(); load_artist_dict(&db, &artist.id) };
            let mut items: Vec<Value> = dict
                .iter()
                .filter(|((k, _), e)| k == "title" && statuses.contains(&e.status.as_str()))
                .filter_map(|((kind, original), e)| {
                    let ids = uses.get(&(kind.clone(), original.clone()))?;
                    Some(json!({
                        "kind": kind, "original": original, "status": e.status, "reason": e.reason, "value": e.value,
                        "attempts": e.attempts, "tracks": ids.len(), "trackIds": ids.iter().take(20).collect::<Vec<_>>(),
                        "artistId": artist.id, "artistName": artist.name,
                    }))
                })
                .collect();
            items.sort_by(|a, b| util::i(b, "tracks", 0).cmp(&util::i(a, "tracks", 0)).then_with(|| util::s(a, "original").cmp(&util::s(b, "original"))));
            let total = items.len() + garbled.len();
            items.truncate(limit);
            return Ok(json!({
                "ok": true,
                "artistId": artist.id,
                "artistName": artist.name,
                "scope": Self::scope_json(&artist),
                "jobId": explicit_jid,
                "status": status,
                "total": total,
                "items": items,
                "garbled": garbled,
            }));
        }

        let rows = self.rows();
        let mut uses: HashMap<(String, String), Vec<i64>> = HashMap::new();
        let mut garbled: Vec<Value> = Vec::new();
        for (id, meta) in &rows {
            for f in FIELDS {
                let v = meta.get(f).map(util::py_str).unwrap_or_default().trim().to_string();
                let c = classify(&v);
                if c == Class::Garbled && statuses.contains(&"review") && garbled.len() < limit {
                    garbled.push(json!({"kind": kind_of(f), "field": f, "original": v, "status": "review", "reason": "疑似乱码", "value": "", "tracks": 1, "trackIds": [id]}));
                }
                if matches!(c, Class::Foreign | Class::Mixed) {
                    uses.entry((kind_of(f).to_string(), v)).or_default().push(*id);
                }
            }
        }
        let dict = { let db = self.store.read_db(); load_dict(&db) };
        let mut items: Vec<Value> = dict
            .iter()
            .filter(|(_, e)| statuses.contains(&e.status.as_str()))
            .filter_map(|((kind, original), e)| {
                let ids = uses.get(&(kind.clone(), original.clone()))?;
                Some(json!({
                    "kind": kind, "original": original, "status": e.status, "reason": e.reason, "value": e.value,
                    "attempts": e.attempts, "tracks": ids.len(), "trackIds": ids.iter().take(20).collect::<Vec<_>>(),
                }))
            })
            .collect();
        items.sort_by(|a, b| util::i(b, "tracks", 0).cmp(&util::i(a, "tracks", 0)).then_with(|| util::s(a, "original").cmp(&util::s(b, "original"))));
        let total = items.len() + garbled.len();
        items.truncate(limit);
        Ok(json!({"ok": true, "status": status, "total": total, "items": items, "garbled": garbled}))
    }

    /// An admin's decision for a name: use `value` (or keep the original when `keep`). Applied
    /// to the tracks by the next run.
    pub fn resolve(&self, body: &Value, actor: &str) -> ApiResult<Value> {
        let kind = util::st(body, "kind");
        let original = util::st(body, "original");
        if !["title", "artist", "album"].contains(&kind.as_str()) || original.is_empty() {
            return util::fail(400, "请指定名称类别与原文");
        }
        let raw_aid = Self::arg_artist_id(body);
        let artist = if !raw_aid.is_empty() {
            if kind != "title" {
                return util::fail(400, "按艺人范围人工确认仅支持曲名（title）");
            }
            Some(self.store.resolve_canonical_artist(&raw_aid)?)
        } else {
            None
        };
        let (status, value) = if util::b(body, "keep") {
            ("keep", original.clone())
        } else {
            let v = util::clip(util::st(body, "value").trim(), 300);
            if v.is_empty() {
                return util::fail(400, "请填写中文名称");
            }
            ("ok", v)
        };
        let e = Entry { value: value.clone(), status: status.into(), reason: format!("人工确认（{actor}）"), attempts: 0 };
        if let Some(a) = &artist {
            save_artist_entry(&self.store.db(), &a.id, &kind, &original, &e, "manual", "");
            self.logs.add("INFO", "library", &format!("名称中文化（艺人：{}）：人工确认曲名 「{original}」→「{value}」", a.name), actor);
            return Ok(json!({
                "ok": true,
                "artistId": a.id,
                "artistName": a.name,
                "scope": Self::scope_json(a),
                "kind": kind,
                "original": original,
                "value": value,
                "status": status,
            }));
        }
        save_entry(&self.store.db(), &kind, &original, &e, "manual", "");
        self.logs.add("INFO", "library", &format!("名称中文化：人工确认{} 「{original}」→「{value}」", kind_label(&kind)), actor);
        Ok(json!({"ok": true, "kind": kind, "original": original, "value": value, "status": status}))
    }

    /// Restores the original value of every field a job changed (or disables its display overrides
    /// for `overlay_only` jobs), unless the field was edited since (then it is left alone and counted
    /// as a conflict). Respects and enforces the job's artist scope when `artist_id` is supplied.
    pub fn rollback(&self, body: &Value, actor: &str) -> ApiResult<Value> {
        if !util::b(body, "confirm") {
            return util::fail(400, "请确认回滚");
        }
        if self.running.load(Ordering::SeqCst) {
            return util::fail(409, "任务运行中，请先暂停再回滚");
        }
        let job = Self::arg_job_id(body);
        if job.is_empty() || self.job_row(&job).is_none() {
            return util::fail(404, "找不到该任务");
        }
        let (scope_aid, scope_aname, _, _) = self.job_scope(&job).unwrap_or_default();
        let raw_aid = Self::arg_artist_id(body);
        if !raw_aid.is_empty() {
            let req = self.store.resolve_canonical_artist(&raw_aid)?;
            if scope_aid != req.id {
                return util::fail(
                    400,
                    format!("任务 {job} 不属于艺人「{}」（{}），拒绝回滚", req.name, req.id),
                );
            }
        }
        let (restored, conflicts, tracks) = {
            let mut db = self.store.db();
            let tx = db.transaction()?;
            let changes: Vec<(i64, String, String, String, bool)> = tx
                .prepare("SELECT track_id, field, original, value, overlay_only FROM zh_name_changes WHERE job_id = ? AND rolled_back_at = 0 ORDER BY track_id")?
                .query_map([&job], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get::<_, i64>(4).unwrap_or(0) != 0)))?
                .flatten()
                .collect();
            let mut by_track: HashMap<i64, Vec<(String, String, String, bool)>> = HashMap::new();
            for (t, f, o, v, ov) in changes {
                by_track.entry(t).or_default().push((f, o, v, ov));
            }
            let (mut restored, mut conflicts) = (0i64, 0i64);
            let now = util::now_secs();
            for (tid, fields) in &by_track {
                let mj: Option<String> = tx.query_row("SELECT meta_json FROM source_tracks WHERE id = ?", [tid], |r| r.get(0)).optional()?;
                let mut meta = mj.map(|m| util::parse_json_or(&m, json!({})).as_object().cloned().unwrap_or_default());
                let mut changed = false;
                for (f, original, value, overlay_only) in fields {
                    if let Some(m) = meta.as_mut() {
                        let cur = m.get(f).map(util::py_str).unwrap_or_default();
                        let cur = cur.trim();
                        if *overlay_only {
                            if cur == original.trim() {
                                restored += 1;
                            } else {
                                conflicts += 1;
                            }
                        } else if cur == value.trim() {
                            m.insert(f.clone(), json!(original));
                            changed = true;
                            restored += 1;
                        } else {
                            conflicts += 1;
                        }
                    }
                    tx.execute(
                        "UPDATE zh_name_changes SET rolled_back_at = ? WHERE track_id = ? AND field = ? AND job_id = ?",
                        params![now, tid, f, job],
                    )?;
                }
                if changed {
                    tx.execute("UPDATE source_tracks SET meta_json = ? WHERE id = ?", params![util::to_json(&Value::Object(meta.unwrap())), tid])?;
                }
            }
            tx.commit()?;
            (restored, conflicts, by_track.len())
        };
        self.store.sync_mirror_from_db();
        self.logs.add("WARN", "library", &format!("回滚名称中文化任务 {job}：恢复 {restored} 个字段（{tracks} 首），{conflicts} 个字段已被修改而保留"), actor);
        let mut resp = json!({"ok": true, "jobId": job, "tracks": tracks, "restored": restored, "conflicts": conflicts});
        if !scope_aid.is_empty() {
            let cname = if scope_aname.is_empty() { scope_aid.clone() } else { scope_aname };
            resp["artistId"] = json!(scope_aid);
            resp["artistName"] = json!(cname);
            resp["scope"] = json!({
                "type": "artist",
                "artistId": scope_aid,
                "artistName": cname,
                "fields": ["title"],
                "overlayOnly": true,
            });
        }
        Ok(resp)
    }
}

/// Requests, tokens, time and (for DeepSeek) money for translating these names.
fn estimate(items: &[Item], model: &str, pace: Duration) -> Value {
    let requests = items.len().div_ceil(BATCH);
    let tokens = |s: &str| s.chars().map(|c| if c.is_ascii() { 0.3 } else { 1.0 }).sum::<f64>();
    let system = tokens(SYSTEM_PROMPT);
    let mut input = system * requests as f64;
    let mut output = 0.0;
    for it in items {
        let ctx: f64 = it.context.values().map(|v| tokens(&util::py_str(v))).sum();
        input += 18.0 + tokens(&it.text) + ctx;
        output += 14.0 + tokens(&it.text) * 0.9;
    }
    let (input, output) = (input.ceil() as i64, output.ceil() as i64);
    // Seconds: about 20 s per request for the model to answer, plus the pause between requests.
    let seconds = requests as f64 * (20.0 + pace.as_secs_f64());
    let lower = model.to_lowercase();
    let cost = if lower.contains("deepseek") {
        let yuan = input as f64 / 1e6 * 2.0 + output as f64 / 1e6 * 8.0;
        json!({"currency": "CNY", "amount": (yuan * 100.0).ceil() / 100.0, "basis": "按 DeepSeek 标准价（输入 ¥2 / 输出 ¥8 每百万 tokens）估算，实际以服务商账单为准"})
    } else {
        json!({"currency": "", "amount": Value::Null, "basis": "未知该模型单价，请按服务商价格与上面的 tokens 估算"})
    };
    json!({
        "requests": requests, "namesPerRequest": BATCH, "inputTokens": input, "outputTokens": output,
        "minutes": (seconds / 60.0).ceil() as i64, "rate": format!("串行，单并发，每次请求后间隔 {:.1} 秒", pace.as_secs_f64()),
        "cost": cost,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn classifies_values() {
        assert_eq!(classify(""), Class::Empty);
        assert_eq!(classify("1999"), Class::NoLetters);
        assert_eq!(classify("夜曲"), Class::Chinese);
        assert_eq!(classify("七里香（Live）"), Class::Mixed);
        assert_eq!(classify("Explosions in the Sky"), Class::Foreign);
        assert_eq!(classify("久石譲"), Class::Chinese); // kanji only: cannot tell from Chinese
        assert_eq!(classify("あいみょん"), Class::Foreign);
        assert_eq!(classify("坂本龍一 の 音楽"), Class::Foreign);
        assert_eq!(classify("Sigur Rós"), Class::Foreign);
        assert_eq!(classify("Ágætis byrjun"), Class::Foreign);
        assert_eq!(classify("Où est passée l'été"), Class::Foreign);
        assert_eq!(classify("ÄãºÃ£¬ÊÀ½ç"), Class::Garbled);
        assert_eq!(classify("BjÃ¶rk"), Class::Garbled);
        assert_eq!(classify("???"), Class::Garbled);
        assert_eq!(classify("Don\u{fffd}t"), Class::Garbled);
    }

    #[test]
    fn rejects_unsafe_names() {
        assert_eq!(reject_reason("Hey Jude", Class::Foreign, "嘿 朱迪"), None);
        assert!(reject_reason("Hey Jude", Class::Foreign, "Hey Jude").is_some());
        assert!(reject_reason("Yellow (Live)", Class::Foreign, "黄色").unwrap().contains("现场版"));
        assert_eq!(reject_reason("Yellow (Live)", Class::Foreign, "黄色（现场版）"), None);
        assert_eq!(reject_reason("Live Forever", Class::Foreign, "永生"), None);
        assert!(reject_reason("Abbey Road (Remastered 2009)", Class::Foreign, "艾比路（重制版）").unwrap().contains("2009"));
        assert_eq!(reject_reason("Abbey Road (Remastered 2009)", Class::Foreign, "艾比路（2009 重制版）"), None);
        assert!(reject_reason("Rumours (Deluxe Edition)", Class::Foreign, "谣言").is_some());
        assert!(reject_reason("Piano Sonata No. 14, Op. 27", Class::Foreign, "第十四钢琴奏鸣曲").is_some());
        assert_eq!(reject_reason("Piano Sonata No. 14, Op. 27", Class::Foreign, "第14号钢琴奏鸣曲，Op. 27"), None);
        assert!(reject_reason("七里香 (Live)", Class::Mixed, "七里香（现场版）").is_none());
        assert!(reject_reason("七里香 (Live)", Class::Mixed, "七里香味（现场版）").is_none());
        assert!(reject_reason("七里香 (Live)", Class::Mixed, "七里（现场版）").unwrap().contains("七里香"));
        assert!(reject_reason("あいみょん", Class::Foreign, "爱缪あ").unwrap().contains("假名"));
    }

    fn item(kind: &str, text: &str) -> Item {
        Item { kind: kind.into(), text: text.into(), class: classify(text), context: Map::new() }
    }

    #[test]
    fn reads_ai_reply() {
        let items = vec![item("artist", "Coldplay"), item("artist", "U2"), item("title", "Yellow (Live)"), item("title", "Xyzzy"), item("album", "Lost")];
        let reply = "好的：{\"items\":[{\"i\":0,\"zh\":\"酷玩乐队\",\"sure\":true},{\"i\":1,\"zh\":\"U2\",\"sure\":true},\
            {\"i\":2,\"zh\":\"黄色\",\"sure\":true},{\"i\":3,\"zh\":\"某某\",\"sure\":false}]}";
        let e = read_reply(&items, reply);
        assert_eq!((e[0].status.as_str(), e[0].value.as_str()), ("ok", "酷玩乐队"));
        assert_eq!(e[1].status, "keep");
        assert_eq!(e[2].status, "review");
        assert_eq!(e[3].status, "review");
        assert_eq!(e[4].status, "failed");
    }

    #[test]
    fn plans_tracks() {
        let mut dict = Dict::new();
        let ok = |v: &str| Entry { value: v.into(), status: "ok".into(), reason: String::new(), attempts: 1 };
        dict.insert(("title".into(), "Yellow".into()), ok("黄色"));
        dict.insert(("artist".into(), "Coldplay".into()), ok("酷玩乐队"));
        dict.insert(("album".into(), "Parachutes".into()), Entry { value: "降落伞".into(), status: "review".into(), reason: "AI 不确定译名".into(), attempts: 1 });
        let meta: Map<String, Value> = serde_json::from_value(json!({"title": "Yellow", "artist": "Coldplay", "albumArtist": "Coldplay", "album": "Parachutes", "genre": "Rock"})).unwrap();
        let p = plan_track(&meta, &dict);
        assert_eq!(p.changes.len(), 3);
        assert_eq!(p.review.len(), 1);
        assert_eq!(p.outcome(), "review");
        let chinese: Map<String, Value> = serde_json::from_value(json!({"title": "夜曲", "artist": "周杰伦", "album": "十一月的萧邦"})).unwrap();
        assert_eq!(plan_track(&chinese, &dict).outcome(), "skipped");
        let unknown: Map<String, Value> = serde_json::from_value(json!({"title": "Clocks"})).unwrap();
        assert_eq!(plan_track(&unknown, &dict).outcome(), "failed");
    }

    struct Fixture {
        dir: std::path::PathBuf,
        store: Arc<Store>,
        calls: Arc<std::sync::atomic::AtomicUsize>,
        names: Arc<ZhNames>,
    }

    impl Drop for Fixture {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.dir);
        }
    }

    fn fixture() -> Fixture {
        let dir = std::env::temp_dir().join(format!("zh_names_test_{}", util::token_hex(6)));
        let store = Store::open(&dir).unwrap();
        {
            let db = store.db();
            db.execute("INSERT INTO sources (id, name, kind, config_json) VALUES ('s1', '测试源', 'local', '{}')", []).unwrap();
            let tracks = [
                (1, json!({"title": "Yellow", "artist": "Coldplay", "albumArtist": "Coldplay", "album": "Parachutes", "genre": "Rock"})),
                (2, json!({"title": "Yellow (Live)", "artist": "Coldplay", "album": "Live 2003"})),
                (3, json!({"title": "夜曲", "artist": "周杰伦", "album": "十一月的萧邦"})),
                (4, json!({"title": "Your Hand in Mine", "artist": "Explosions in the Sky", "album": "The Earth Is Not a Cold Dead Place", "genre": "Post-Rock"})),
                (5, json!({"title": "マリーゴールド", "artist": "あいみょん", "album": "瞬間的シックスセンス"})),
                (6, json!({"title": "BjÃ¶rk", "artist": "Mystery", "album": "Parachutes"})),
            ];
            for (id, meta) in tracks {
                db.execute(
                    "INSERT INTO source_tracks (id, source_id, rel_path, file_name, meta_json) VALUES (?, 's1', ?, ?, ?)",
                    params![id, format!("a/{id}.flac"), format!("{id}.flac"), meta.to_string()],
                )
                .unwrap();
            }
        }
        let table: HashMap<&str, (&str, bool)> = HashMap::from([
            ("Yellow", ("黄色", true)),
            ("Coldplay", ("酷玩乐队", true)),
            ("Parachutes", ("降落伞", true)),
            ("Yellow (Live)", ("黄色（现场版）", true)),
            ("Live 2003", ("2003 现场", true)),
            ("Your Hand in Mine", ("你的手在我手中", true)),
            ("Explosions in the Sky", ("天空爆炸", true)),
            ("The Earth Is Not a Cold Dead Place", ("地球不是冰冷的死地", true)),
            ("マリーゴールド", ("万寿菊", true)),
            ("あいみょん", ("爱缪", true)),
            ("瞬間的シックスセンス", ("瞬间的第六感", true)),
            ("Mystery", ("神秘", false)),
        ]);
        let calls = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let counter = calls.clone();
        let translate: Translate = Arc::new(move |system: &str, user: &str| {
            assert!(system.contains("简体中文"));
            assert!(!user.contains(".flac"), "file names must not leave the server");
            counter.fetch_add(1, Ordering::SeqCst);
            let rows: Vec<Value> = serde_json::from_str(user).unwrap();
            let items: Vec<Value> = rows
                .iter()
                .map(|r| {
                    let (zh, sure) = table.get(util::s(r, "text").as_str()).copied().unwrap_or(("", false));
                    json!({"i": r["i"], "zh": zh, "sure": sure})
                })
                .collect();
            Ok(json!({"items": items}).to_string())
        });
        let names = ZhNames::with_translator(store.clone(), Arc::new(AdminLog::new(50)), None, translate, Duration::ZERO);
        Fixture { dir, store, calls, names }
    }

    fn meta(store: &Store, id: i64) -> Value {
        let mj: String = store.db().query_row("SELECT meta_json FROM source_tracks WHERE id = ?", [id], |r| r.get(0)).unwrap();
        serde_json::from_str(&mj).unwrap()
    }

    fn run(f: &Fixture, body: Value) -> Value {
        f.names.start(&body, "admin").unwrap();
        for _ in 0..500 {
            if !f.names.running.load(Ordering::SeqCst) {
                break;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        f.names.status(&json!({}))["job"].clone()
    }

    #[test]
    fn translates_library_once_and_rolls_back() {
        let f = fixture();
        let preview = f.names.preview(&json!({})).unwrap();
        assert_eq!(preview["totalTracks"], 6);
        assert_eq!(preview["tracksNeedingWork"], 5);
        assert_eq!(f.calls.load(Ordering::SeqCst), 0, "preview without translate makes no AI calls");
        assert!(f.names.start(&json!({}), "admin").is_err(), "start needs confirmation");

        let job = run(&f, json!({"confirm": true}));
        assert_eq!(job["status"], "completed");
        let stats = &job["stats"];
        assert_eq!(stats["total"], 5);
        assert_eq!(stats["processed"], 5);
        assert_eq!(stats["review"], 1); // track 6: garbled title, unsure artist
        assert_eq!(stats["succeeded"], 4);
        let m1 = meta(&f.store, 1);
        assert_eq!((m1["title"].as_str(), m1["artist"].as_str(), m1["albumArtist"].as_str(), m1["album"].as_str()), (Some("黄色"), Some("酷玩乐队"), Some("酷玩乐队"), Some("降落伞")));
        assert_eq!(m1["genre"], "Rock", "other fields untouched");
        assert_eq!(meta(&f.store, 2)["title"], "黄色（现场版）");
        assert_eq!(meta(&f.store, 3)["title"], "夜曲");
        assert_eq!(meta(&f.store, 5)["artist"], "爱缪");
        let m6 = meta(&f.store, 6);
        assert_eq!((m6["title"].as_str(), m6["artist"].as_str(), m6["album"].as_str()), (Some("BjÃ¶rk"), Some("Mystery"), Some("降落伞")));
        let (rel, name): (String, String) = f.store.db().query_row("SELECT rel_path, file_name FROM source_tracks WHERE id = 1", [], |r| Ok((r.get(0)?, r.get(1)?))).unwrap();
        assert_eq!((rel.as_str(), name.as_str()), ("a/1.flac", "1.flac"));

        // Search finds a translated track by its Chinese name and by the original one.
        let found = |q: &str| -> Vec<i64> {
            let r = f.store.mirror.query_local(crate::sources::store::DEVICE_ID, &json!({"query": q})).unwrap();
            util::as_arr(r.get("tracks")).iter().map(|t| t["id"].as_i64().unwrap()).collect()
        };
        for q in ["酷玩乐队", "Coldplay", "降落伞", "parachutes", "黄色", "yellow"] {
            assert!(found(q).contains(&1), "query {q}");
        }
        let artists = f.store.mirror.query_local(crate::sources::store::DEVICE_ID, &json!({})).unwrap()["facets"]["artists"].clone();
        let coldplay = util::as_arr(Some(&artists)).iter().find(|a| a["value"] == "酷玩乐队").cloned().unwrap();
        assert!(util::s(&coldplay, "search").contains("coldplay"), "artist picker finds the original name");
        assert_eq!(meta(&f.store, 1).get("origNames"), None, "original names never reach the stored metadata");

        // Again: nothing left to translate or change.
        let calls = f.calls.load(Ordering::SeqCst);
        let again = run(&f, json!({"confirm": true, "fresh": true}));
        assert_eq!(f.calls.load(Ordering::SeqCst), calls);
        assert_eq!(again["stats"]["total"], 1, "only the track awaiting review is left");
        assert_eq!(again["stats"]["fieldsChanged"], 0);

        // Review list, then an admin decision applied by the next run.
        let issues = f.names.issues(&json!({}));
        assert_eq!(issues["items"][0]["original"], "Mystery");
        assert_eq!(issues["garbled"][0]["original"], "BjÃ¶rk");
        f.names.resolve(&json!({"kind": "artist", "original": "Mystery", "value": "谜"}), "admin").unwrap();
        let third = run(&f, json!({"confirm": true, "fresh": true}));
        assert_eq!(meta(&f.store, 6)["artist"], "谜");
        assert_eq!(third["stats"]["review"], 1, "the garbled title still waits");

        // A manual edit after the job survives the rollback.
        {
            let mut m = meta(&f.store, 4);
            m["title"] = json!("你的手（人工）");
            f.store.db().execute("UPDATE source_tracks SET meta_json = ? WHERE id = 4", [m.to_string()]).unwrap();
        }
        let first = util::s(&job, "id");
        let rb = f.names.rollback(&json!({"jobId": first, "confirm": true}), "admin").unwrap();
        assert_eq!(rb["conflicts"], 1);
        let m1 = meta(&f.store, 1);
        assert_eq!((m1["title"].as_str(), m1["artist"].as_str(), m1["album"].as_str()), (Some("Yellow"), Some("Coldplay"), Some("Parachutes")));
        assert_eq!(meta(&f.store, 4)["title"], "你的手（人工）");
        assert_eq!(meta(&f.store, 4)["artist"], "Explosions in the Sky");
        assert_eq!(meta(&f.store, 6)["artist"], "谜", "the third job's change is not part of this rollback");
        assert!(!found("降落伞").contains(&1), "rolled-back names are no longer searchable");
        assert!(found("Parachutes").contains(&1));
        assert!(zh_overlay_count(&f.store) >= 1);
    }

    #[test]
    fn outside_translator_claims_submits_and_applies() {
        let f = fixture();
        let claimed = f.names.claim(&json!({"limit": 200})).unwrap();
        let names: Vec<(String, String)> = util::as_arr(claimed.get("items")).iter().map(|i| (util::s(i, "kind"), util::s(i, "original"))).collect();
        assert_eq!(claimed["remaining"], names.len());
        assert!(names.contains(&("artist".into(), "Coldplay".into())));
        assert!(!names.iter().any(|(_, o)| o == "夜曲" || o.contains("Ã")), "Chinese and garbled names are not handed out");
        assert!(util::s(&claimed, "rules").contains("简体中文"));
        // Single artists come first.
        assert_eq!(names[0].0, "artist");

        let submitted = f
            .names
            .submit(
                &json!({"items": [
                    {"kind": "artist", "original": "Coldplay", "zh": "酷玩乐队", "sure": true},
                    {"kind": "title", "original": "Yellow", "zh": "黄色"},
                    {"kind": "title", "original": "Yellow (Live)", "zh": "黄色"},
                    {"kind": "album", "original": "Parachutes", "zh": "降落伞"},
                    {"kind": "artist", "original": "Mystery", "zh": "神秘", "sure": false},
                    {"kind": "title", "original": "夜曲", "zh": "夜曲"},
                    {"kind": "song", "original": "x", "zh": "y"},
                ]}),
                "MCP",
            )
            .unwrap();
        assert_eq!(submitted["accepted"], 3);
        assert_eq!(submitted["review"], 2); // lost "现场版"; unsure
        assert_eq!(util::as_arr(submitted.get("rejected")).len(), 4);
        assert_eq!(submitted["remaining"], names.len() - 5);
        assert_eq!(f.names.claim(&json!({"kind": "artist"})).unwrap()["items"][0]["kind"], "artist");

        // Write back without calling the AI; names not translated yet are listed as failed.
        let before = f.calls.load(Ordering::SeqCst);
        let job = run(&f, json!({"confirm": true, "external": true}));
        assert_eq!(f.calls.load(Ordering::SeqCst), before, "external mode never calls the AI");
        assert_eq!(job["stats"]["mode"], "external");
        assert_eq!(meta(&f.store, 1)["title"], "黄色");
        assert_eq!(meta(&f.store, 1)["album"], "降落伞");
        assert_eq!(meta(&f.store, 2)["title"], "Yellow (Live)");
        assert!(job["stats"]["failed"].as_i64().unwrap() >= 1);
    }

    fn zh_overlay_count(store: &Store) -> i64 {
        store.db().query_row("SELECT COUNT(*) FROM zh_name_changes WHERE rolled_back_at = 0", [], |r| r.get(0)).unwrap()
    }

    #[test]
    fn failed_names_are_listed_and_retried_by_a_new_job() {
        let f = fixture();
        let fail = Arc::new(AtomicBool::new(true));
        let flag = fail.clone();
        let inner = f.names.translate.clone();
        let translate: Translate = Arc::new(move |s: &str, u: &str| {
            if flag.load(Ordering::SeqCst) {
                Err(crate::util::ApiError::new(502, "AI 服务返回 HTTP 429"))
            } else {
                inner(s, u)
            }
        });
        let names = ZhNames::with_translator(f.store.clone(), Arc::new(AdminLog::new(50)), None, translate, Duration::ZERO);
        let tiny = |n: &Arc<ZhNames>| {
            n.start(&json!({"confirm": true}), "admin").unwrap();
            for _ in 0..500 {
                if !n.running.load(Ordering::SeqCst) {
                    break;
                }
                std::thread::sleep(Duration::from_millis(10));
            }
            n.status(&json!({}))["job"].clone()
        };
        // All names fit in one request per round: 3 failed rounds, below the auto-pause limit.
        let job = tiny(&names);
        assert_eq!(job["status"], "completed");
        assert_eq!(job["stats"]["failed"], 5);
        assert_eq!(meta(&f.store, 1)["title"], "Yellow");
        fail.store(false, Ordering::SeqCst);
        let next = names.start(&json!({"confirm": true, "fresh": true}), "admin").unwrap();
        assert_eq!(next["resumed"], false);
        for _ in 0..500 {
            if !names.running.load(Ordering::SeqCst) {
                break;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        assert_eq!(meta(&f.store, 1)["title"], "黄色");
    }

    #[test]
    fn artist_scoped_wang_leehom_end_to_end_isolation_rescan_and_rollback() {
        let base = std::env::temp_dir().join(format!("zh_artist_scope_{}", util::token_hex(6)));
        let music = base.join("music");
        std::fs::create_dir_all(music.join("Leehom Wang - The One and Only")).unwrap();
        let real_file = music.join("Leehom Wang - The One and Only/01 Wei Yi.flac");
        std::fs::write(&real_file, b"dummy flac v1").unwrap();

        let store = Store::open(&base.join("data")).unwrap();
        store
            .db()
            .execute(
                "INSERT INTO sources (id, name, kind, config_json) VALUES ('s_local', '本地源', 'local', ?)",
                [json!({"path": music.to_string_lossy()}).to_string()],
            )
            .unwrap();
        store.scan_source_sync("s_local").unwrap();
        let scanned_tid: i64 = store
            .db()
            .query_row("SELECT id FROM source_tracks WHERE source_id = 's_local'", [], |r| r.get(0))
            .unwrap();
        // Normalize scanned track's metadata to Leehom Wang / Wei Yi (as if probed from tags).
        {
            let mut m = meta(&store, scanned_tid);
            m["title"] = json!("Wei Yi");
            m["artist"] = json!("Leehom Wang");
            m["albumArtist"] = json!("Leehom Wang");
            m["album"] = json!("The One and Only");
            store
                .db()
                .execute("UPDATE source_tracks SET meta_json = ? WHERE id = ?", params![m.to_string(), scanned_tid])
                .unwrap();
        }
        // Add synthetic source tracks covering solo, collab, already-Chinese, excluded feat-in-title,
        // excluded albumArtist-only, and colliding titles on other artists.
        {
            let db = store.db();
            db.execute("INSERT INTO sources (id, name, kind, config_json) VALUES ('s2', '云盘源', 'local', '{}')", []).unwrap();
            let extra = [
                (-101i64, json!({"title": "Wei Yi", "artist": "Leehom Wang", "albumArtist": "Leehom Wang", "album": "Best Selection"})),
                (-102, json!({"title": "Wei Yi (Live)", "artist": "Leehom Wang", "albumArtist": "Leehom Wang", "album": "2006 Live"})),
                (-103, json!({"title": "Beautiful", "artist": "Leehom Wang", "albumArtist": "Leehom Wang", "album": "18 Martial Arts"})),
                (-104, json!({"title": "Shangri-La", "artist": "Leehom Wang", "albumArtist": "Leehom Wang", "album": "Shangri-la"})),
                (-105, json!({"title": "火力全开 + 爱错 (Live)", "artist": "王力宏", "albumArtist": "天赐的声音", "album": "天赐的声音"})),
                (-106, json!({"title": "唯一", "artist": "王力宏", "albumArtist": "王力宏", "album": "唯一"})),
                (-107, json!({"title": "缘分一道桥", "artist": "王力宏, 李芷婷", "albumArtist": "王力宏, 李芷婷", "album": "巅峰之夜"})),
                (-108, json!({"title": "Another Heaven", "artist": "Leehom Wang / Jane Zhang", "albumArtist": "Various Artists", "album": "Our Love Songs"})),
                (-109, json!({"title": "Mystery Pinyin", "artist": "Leehom Wang", "albumArtist": "Leehom Wang", "album": "Unknown"})),
                // Excluded: feat. 王力宏 only in title, artist is 林俊杰
                (-201, json!({"title": "One Shot (小提琴特别演奏) [feat. 王力宏]", "artist": "林俊杰", "albumArtist": "林俊杰", "album": "因你而在"})),
                // Excluded: albumArtist is Leehom Wang only, artist is Tony Bennett
                (-202, json!({"title": "If I Ruled the World", "artist": "Tony Bennett", "albumArtist": "Leehom Wang", "album": "Leehom XX"})),
                // Colliding titles owned by OTHER artists (must NEVER change!)
                (-301, json!({"title": "Beautiful", "artist": "Secret Garden", "albumArtist": "Secret Garden", "album": "Storyteller"})),
                (-302, json!({"title": "Shangri-La", "artist": "Aretha Franklin", "albumArtist": "Aretha Franklin", "album": "Soft and Beautiful"})),
            ];
            for (id, m) in extra {
                db.execute(
                    "INSERT INTO source_tracks (id, source_id, rel_path, file_name, meta_json) VALUES (?, 's2', ?, ?, ?)",
                    params![id, format!("b/{id}.flac"), format!("{id}.flac"), m.to_string()],
                )
                .unwrap();
            }
        }
        // Merge Leehom Wang -> 王力宏 (canonical artist identity).
        store.merge_artists(&["Leehom Wang".into()], "王力宏").unwrap();

        let calls = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let counter = calls.clone();
        let noop: Translate = Arc::new(move |_, _| {
            counter.fetch_add(1, Ordering::SeqCst);
            Ok(json!({"items": []}).to_string())
        });
        let names = ZhNames::with_translator(store.clone(), Arc::new(AdminLog::new(100)), None, noop, Duration::ZERO);

        // 1. Canonical resolution: "Leehom Wang", "王力宏", and mirror group ID "王力宏\0" resolve identically.
        let p_alias = names.preview(&json!({"artist_id": "Leehom Wang"})).unwrap();
        let p_canon = names.preview(&json!({"artist_id": "王力宏"})).unwrap();
        let p_group = names.preview(&json!({"artist_id": "王力宏\0"})).unwrap();
        for p in [&p_alias, &p_canon, &p_group] {
            assert_eq!(p["artistId"], "王力宏");
            assert_eq!(p["artistName"], "王力宏");
            assert_eq!(p["scope"]["type"], "artist");
            assert_eq!(p["scope"]["fields"], json!(["title"]));
            assert_eq!(p["scope"]["overlayOnly"], true);
            assert_eq!(p["totalTracks"], 10); // scanned_tid + -101..-109 (excludes -201, -202, -301, -302)
            assert_eq!(p["alreadyChineseTracks"], 2); // -106, -107
            assert_eq!(p["tracksNeedingTranslation"], 8); // scanned_tid, -101..-105, -108, -109
            assert_eq!(p["distinctTitles"], 9); // 7 needing distinct + 2 Chinese distinct (Wei Yi shared by 2 tracks)
            assert_eq!(p["distinctNeedingTranslationTitles"], 7);
            assert_eq!(p["pendingNames"]["artist"], 0);
            assert_eq!(p["pendingNames"]["album"], 0);
            assert_eq!(p["pendingNames"]["title"], 7);
        }
        // Substring / unknown artist must be rejected (never matches or falls back to full library).
        assert!(names.preview(&json!({"artist_id": "Wang"})).is_err());
        assert!(names.preview(&json!({"artist_id": "力宏"})).is_err());

        // 2. Claim locks artist scope on returned job_id and only hands out Wang Leehom titles.
        assert!(names.claim(&json!({"artist_id": "王力宏", "kind": "album"})).is_err());
        let claimed = names.claim(&json!({"artist_id": "Leehom Wang", "limit": 200})).unwrap();
        let job_id = util::s(&claimed, "jobId");
        assert!(job_id.starts_with("zh-artist-"));
        assert_eq!(claimed["artistId"], "王力宏");
        assert_eq!(claimed["artistName"], "王力宏");
        let claimed_originals: Vec<String> = util::as_arr(claimed.get("items"))
            .iter()
            .map(|i| {
                assert_eq!(i["kind"], "title");
                util::s(i, "original")
            })
            .collect();
        assert_eq!(claimed_originals.len(), 7);
        assert!(claimed_originals.contains(&"Wei Yi".to_string()));
        assert!(claimed_originals.contains(&"Wei Yi (Live)".to_string()));
        assert!(claimed_originals.contains(&"Beautiful".to_string()));
        assert!(claimed_originals.contains(&"Shangri-La".to_string()));
        assert!(claimed_originals.contains(&"火力全开 + 爱错 (Live)".to_string()));
        assert!(claimed_originals.contains(&"Another Heaven".to_string()));
        assert!(!claimed_originals.iter().any(|s| s.contains("One Shot") || s.contains("If I Ruled") || s == "唯一" || s == "缘分一道桥"));

        // 3. Submit validates artist scope, rejects out-of-scope titles and non-title kinds, isolates dict.
        assert!(names.submit(&json!({"job_id": job_id, "artist_id": "Secret Garden", "items": [{"kind": "title", "original": "Beautiful", "zh": "美"}]}), "MCP").is_err());
        let sub = names
            .submit(
                &json!({
                    "job_id": job_id,
                    "items": [
                        {"kind": "title", "original": "Wei Yi", "zh": "唯一", "sure": true},
                        {"kind": "title", "original": "Wei Yi (Live)", "zh": "唯一（现场版）", "sure": true},
                        {"kind": "title", "original": "Beautiful", "zh": "美丽", "sure": true},
                        {"kind": "title", "original": "Shangri-La", "zh": "香格里拉", "sure": true},
                        {"kind": "title", "original": "火力全开 + 爱错 (Live)", "zh": "火力全开 + 爱错（现场版）", "sure": true},
                        {"kind": "title", "original": "Another Heaven", "zh": "另一个天堂", "sure": true},
                        {"kind": "title", "original": "Mystery Pinyin", "zh": "", "sure": false},
                        // Out-of-scope entries: MUST BE REJECTED
                        {"kind": "title", "original": "One Shot (小提琴特别演奏) [feat. 王力宏]", "zh": "一击", "sure": true},
                        {"kind": "title", "original": "If I Ruled the World", "zh": "如果我统治世界", "sure": true},
                        {"kind": "album", "original": "18 Martial Arts", "zh": "十八般武艺", "sure": true},
                        {"kind": "artist", "original": "Leehom Wang", "zh": "王力宏", "sure": true},
                    ]
                }),
                "MCP",
            )
            .unwrap();
        assert_eq!(sub["artistId"], "王力宏");
        assert_eq!(sub["accepted"], 6);
        assert_eq!(sub["review"], 1); // Mystery Pinyin sure=false
        assert_eq!(sub["outOfScopeRejected"], 4);
        assert_eq!(sub["remaining"], 0);
        // Global zh_name_dict MUST remain completely empty!
        let global_dict_cnt: i64 = store.db().query_row("SELECT COUNT(*) FROM zh_name_dict", [], |r| r.get(0)).unwrap();
        assert_eq!(global_dict_cnt, 0);

        // Issues strictly reflects Wang Leehom's review item only.
        let iss = names.issues_checked(&json!({"artist_id": "Leehom Wang", "status": "review"})).unwrap();
        assert_eq!(iss["artistId"], "王力宏");
        assert_eq!(iss["total"], 1);
        assert_eq!(iss["items"][0]["original"], "Mystery Pinyin");

        // 4. Apply writes ONLY overlay overrides for Wang Leehom (no AI calls, no full-library job).
        names.start(&json!({"confirm": true, "external": true, "job_id": job_id}), "MCP").unwrap();
        for _ in 0..500 {
            if !names.running.load(Ordering::SeqCst) {
                break;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        assert_eq!(calls.load(Ordering::SeqCst), 0, "external apply never calls AI");
        let st = names.status_checked(&json!({"artist_id": "Leehom Wang"})).unwrap();
        assert_eq!(st["artistId"], "王力宏");
        assert_eq!(st["job"]["id"], job_id);
        assert_eq!(st["job"]["status"], "completed");
        assert_eq!(st["job"]["stats"]["succeeded"], 7); // scanned_tid + -101..-105 + -108
        assert_eq!(st["job"]["stats"]["review"], 1); // -109
        assert_eq!(st["scopedTranslatedTracks"], 7);

        // Source metadata in source_tracks.meta_json MUST stay untouched!
        assert_eq!(meta(&store, scanned_tid)["title"], "Wei Yi");
        assert_eq!(meta(&store, -101)["title"], "Wei Yi");
        assert_eq!(meta(&store, -103)["title"], "Beautiful");
        assert_eq!(meta(&store, -103)["album"], "18 Martial Arts");
        assert_eq!(meta(&store, -103)["artist"], "Leehom Wang");

        // Display in "zh" mode shows Chinese for Wang Leehom, while colliding other artists stay UNCHANGED!
        assert_eq!(store.zh_display_mode(), "zh");
        assert_eq!(util::s(&store.get_remote_track(scanned_tid).unwrap(), "title"), "唯一");
        assert_eq!(util::s(&store.get_remote_track(-101).unwrap(), "title"), "唯一");
        assert_eq!(util::s(&store.get_remote_track(-102).unwrap(), "title"), "唯一（现场版）");
        assert_eq!(util::s(&store.get_remote_track(-103).unwrap(), "title"), "美丽");
        assert_eq!(util::s(&store.get_remote_track(-103).unwrap(), "album"), "18 Martial Arts"); // album NOT translated
        assert_eq!(util::s(&store.get_remote_track(-104).unwrap(), "title"), "香格里拉");
        assert_eq!(util::s(&store.get_remote_track(-105).unwrap(), "title"), "火力全开 + 爱错（现场版）");
        assert_eq!(util::s(&store.get_remote_track(-108).unwrap(), "title"), "另一个天堂");
        assert_eq!(util::s(&store.get_remote_track(-109).unwrap(), "title"), "Mystery Pinyin"); // unsure -> unchanged
        // Excluded & colliding other artists MUST remain unchanged!
        assert_eq!(util::s(&store.get_remote_track(-201).unwrap(), "title"), "One Shot (小提琴特别演奏) [feat. 王力宏]");
        assert_eq!(util::s(&store.get_remote_track(-202).unwrap(), "title"), "If I Ruled the World");
        assert_eq!(util::s(&store.get_remote_track(-301).unwrap(), "title"), "Beautiful");
        assert_eq!(util::s(&store.get_remote_track(-302).unwrap(), "title"), "Shangri-La");

        // Bilingual search finds Wang Leehom's track by both Chinese display name and original title!
        let found = |q: &str| -> Vec<i64> {
            let extra = crate::mirror::LocalFocusExtra {
                zh_dict_pairs: store.zh_dict_pairs(),
                ..Default::default()
            };
            let r = store.mirror.query_local_with_extra(crate::sources::store::DEVICE_ID, &json!({"query": q}), &extra).unwrap();
            util::as_arr(r.get("tracks")).iter().map(|t| t["id"].as_i64().unwrap()).collect()
        };
        assert!(found("唯一").contains(&scanned_tid));
        assert!(found("Wei Yi").contains(&scanned_tid));
        assert!(found("香格里拉").contains(&-104));
        assert!(found("Shangri-La").contains(&-104));

        // Original mode shows original names while Chinese search still works.
        store.set_zh_display_mode("orig");
        assert_eq!(util::s(&store.get_remote_track(scanned_tid).unwrap(), "title"), "Wei Yi");
        assert_eq!(util::s(&store.get_remote_track(-103).unwrap(), "title"), "Beautiful");
        assert!(found("唯一").contains(&scanned_tid));
        assert!(found("Wei Yi").contains(&scanned_tid));
        store.set_zh_display_mode("zh");
        assert_eq!(util::s(&store.get_remote_track(scanned_tid).unwrap(), "title"), "唯一");

        // 5. Rescan & mirror sync preserve the Chinese display overlay and keep source meta_json original.
        std::fs::write(&real_file, b"dummy flac v2 modified").unwrap();
        store.scan_source_sync("s_local").unwrap();
        // Because dummy file has no embedded ID3 tags, probe derives title "Wei Yi" from filename "01 Wei Yi.flac".
        assert_eq!(meta(&store, scanned_tid)["title"], "Wei Yi");
        assert_eq!(util::s(&store.get_remote_track(scanned_tid).unwrap(), "title"), "唯一");
        store.sync_mirror_from_db();
        assert_eq!(util::s(&store.get_remote_track(scanned_tid).unwrap(), "title"), "唯一");

        // 6. Rollback enforces artist_id scope and restores Wang Leehom titles back to original.
        assert!(names.rollback(&json!({"job_id": job_id, "artist_id": "Secret Garden", "confirm": true}), "MCP").is_err());
        let rb = names.rollback(&json!({"job_id": job_id, "artist_id": "Leehom Wang", "confirm": true}), "MCP").unwrap();
        assert_eq!(rb["artistId"], "王力宏");
        assert_eq!(rb["restored"], 7);
        assert_eq!(rb["conflicts"], 0);
        assert_eq!(util::s(&store.get_remote_track(scanned_tid).unwrap(), "title"), "Wei Yi");
        assert_eq!(util::s(&store.get_remote_track(-103).unwrap(), "title"), "Beautiful");
        assert_eq!(util::s(&store.get_remote_track(-104).unwrap(), "title"), "Shangri-La");
        assert_eq!(util::s(&store.get_remote_track(-301).unwrap(), "title"), "Beautiful");
        assert!(!found("香格里拉").contains(&-104), "rolled-back Chinese title no longer matches");
        assert!(found("Shangri-La").contains(&-104));

        // 7. Cancel test on a fresh claiming task.
        let c2 = names.claim(&json!({"artist_id": "王力宏", "fresh": true})).unwrap();
        let j2 = util::s(&c2, "jobId");
        let cancelled = names.cancel(&json!({"job_id": j2, "artist_id": "Leehom Wang"})).unwrap();
        assert_eq!(cancelled["ok"], true);
        assert_eq!(cancelled["job"]["status"], "cancelled");

        // Ensure NO full-library job was ever created throughout the entire flow.
        let full_jobs: i64 = store.db().query_row("SELECT COUNT(*) FROM zh_name_jobs WHERE scope_artist_id = ''", [], |r| r.get(0)).unwrap();
        assert_eq!(full_jobs, 0);

        let _ = std::fs::remove_dir_all(&base);
    }
}
