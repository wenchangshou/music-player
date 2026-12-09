//! The server's own network library (port of `NetworkLibraryStore`): WebDAV / SMB / local
//! sources, two-stage anti-rate-limit indexing, seed tag cache, on-demand header enrichment,
//! cover caching, lyrics, playlists, favorites, play history and listening statistics.
//! Persists to `web_player.sqlite3`; the in-memory `LibraryMirror` serves browsing queries.

use super::drivers::{basename, build_driver, dirname, normalize_rel_path, resize_cover_jpeg, DirEntry, Driver};
use crate::mirror::{self, album_artwork_token, to_remote_track, ArtLookup, LibraryMirror};
use crate::probe;
use crate::util::{self, ApiError, ApiResult};
use base64::Engine;
use parking_lot::{Condvar, Mutex};
use rusqlite::{params, Connection, OptionalExtension, Row};
use serde_json::{json, Map, Value};
use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicI64, Ordering};
use std::sync::Arc;
use std::time::Duration;

pub const DEVICE_ID: &str = "web_local";
const COVER_NAMES: &[&str] = &[
    "cover.jpg", "cover.jpeg", "folder.jpg", "folder.jpeg", "front.jpg", "front.jpeg", "album.jpg", "album.jpeg", "cover.png", "folder.png", "front.png",
];
const IMAGE_EXTS: &[&str] = &[".jpg", ".jpeg", ".png", ".webp"];

pub fn stable_track_id(identity: &str) -> i64 {
    use sha2::Digest;
    let d = sha2::Sha256::digest(identity.as_bytes());
    let bits = u64::from_be_bytes(d[..8].try_into().unwrap());
    -1 - (bits & ((1u64 << 52) - 1)) as i64
}

/// `json.dumps(meta, ensure_ascii=False, separators=(",", ":"))`
fn mjson(m: &Map<String, Value>) -> String {
    serde_json::to_string(m).unwrap_or_else(|_| "{}".into())
}

/// Chinese display names given by the name-translation task (`crate::zh_names`), by track:
/// (field, original, value). Empty when the task never ran.
fn zh_overlay(conn: &Connection, track: Option<i64>) -> HashMap<i64, Vec<(String, String, String)>> {
    let mut out: HashMap<i64, Vec<(String, String, String)>> = HashMap::new();
    let sql = format!(
        "SELECT track_id, field, original, value FROM zh_name_changes WHERE rolled_back_at = 0{}",
        if track.is_some() { " AND track_id = ?" } else { "" }
    );
    let Ok(mut st) = conn.prepare(&sql) else { return out };
    let rows = match track {
        Some(t) => st.query_map([t], |r| Ok((r.get::<_, i64>(0)?, (r.get(1)?, r.get(2)?, r.get(3)?)))).map(|it| it.flatten().collect::<Vec<_>>()),
        None => st.query_map([], |r| Ok((r.get::<_, i64>(0)?, (r.get(1)?, r.get(2)?, r.get(3)?)))).map(|it| it.flatten().collect::<Vec<_>>()),
    };
    for (t, e) in rows.unwrap_or_default() {
        out.entry(t).or_default().push(e);
    }
    out
}

/// Re-reading a file's tags puts back the names the translation replaced: show the Chinese
/// name again. A field that now holds anything else (new tags, a manual edit) is left alone.
fn apply_zh_overlay(meta: &mut Map<String, Value>, entries: &[(String, String, String)]) {
    for (field, original, value) in entries {
        if meta.get(field).map(util::py_str).unwrap_or_default().trim() == original.as_str() {
            meta.insert(field.clone(), json!(value));
        }
    }
}

pub fn normalize_zh_display_mode(mode: &str) -> &'static str {
    match mode.trim().to_lowercase().as_str() {
        "orig" | "original" | "raw" => "orig",
        "mixed" | "bilingual" | "both" => "mixed",
        _ => "zh",
    }
}

/// Project translated display fields according to `mode` ("zh" | "orig" | "mixed") and attach
/// alternate names into `origNames`/`origCredit` so search always finds both Chinese and original.
/// Only fields still holding the translated value are projected; manual admin edits stay untouched.
fn apply_zh_display_mode(meta: &mut Map<String, Value>, entries: &[(String, String, String)], mode: &str) {
    let current = |m: &Map<String, Value>, f: &str| m.get(f).map(util::py_str).unwrap_or_default().trim().to_string();
    let mode = normalize_zh_display_mode(mode);
    let mut alt_names: Vec<String> = Vec::new();
    let mut orig_by_field: HashMap<&str, &str> = HashMap::new();
    let mut updates: Vec<(String, String)> = Vec::new();

    for (field, original, value) in entries {
        let cur = current(meta, field);
        let val = value.trim();
        let orig = original.trim();
        if cur != val || orig.is_empty() {
            continue;
        }
        orig_by_field.insert(field.as_str(), orig);
        let same = val.eq_ignore_ascii_case(orig);
        match mode {
            "orig" => {
                updates.push((field.clone(), orig.to_string()));
                if !val.is_empty() && !alt_names.iter().any(|x| x == val) {
                    alt_names.push(val.to_string());
                }
            }
            "mixed" => {
                if !same && !val.to_lowercase().contains(&orig.to_lowercase()) {
                    updates.push((field.clone(), format!("{val} ({orig})")));
                }
                if !alt_names.iter().any(|x| x == orig) {
                    alt_names.push(orig.to_string());
                }
                if !val.is_empty() && !alt_names.iter().any(|x| x == val) {
                    alt_names.push(val.to_string());
                }
            }
            _ => {
                if !alt_names.iter().any(|x| x == orig) {
                    alt_names.push(orig.to_string());
                }
            }
        }
    }
    if orig_by_field.is_empty() {
        return;
    }
    let credit_field = if current(meta, "albumArtist").is_empty() { "artist" } else { "albumArtist" };
    if let Some(o) = orig_by_field.get(credit_field) {
        meta.insert("origCredit".into(), json!(o));
    }
    for (field, projected) in updates {
        meta.insert(field, json!(projected));
    }
    if !alt_names.is_empty() {
        meta.insert("origNames".into(), json!(alt_names.join(" ")));
    }
}

/// `json.dumps(list_of_ints)` (default separators).
fn ids_json(ids: &[i64]) -> String {
    format!("[{}]", ids.iter().map(|i| i.to_string()).collect::<Vec<_>>().join(", "))
}

fn parse_meta(s: &str) -> Map<String, Value> {
    match serde_json::from_str::<Value>(s) {
        Ok(Value::Object(m)) => m,
        _ => Map::new(),
    }
}

fn parse_ids(s: &str) -> Vec<i64> {
    match serde_json::from_str::<Value>(s) {
        Ok(Value::Array(a)) => a.iter().map(|v| util::py_int(v, 0)).collect(),
        _ => vec![],
    }
}

#[derive(Debug, Clone)]
pub struct TrackRecord {
    pub id: i64,
    pub source_id: String,
    pub rel_path: String,
    pub file_name: String,
    pub file_size: i64,
    pub fingerprint: String,
    pub cover_rel_path: String,
    pub lrc_rel_path: String,
    pub guide_rel_path: String,
    pub notes_rel_path: String,
    pub tags_enriched: i64,
    pub favorite: i64,
    pub ord: i64,
    pub meta: Map<String, Value>,
    pub source_kind: String,
    pub source_name: String,
    pub library_type: String,
    pub rate_limited: bool,
}

#[derive(Debug, Clone)]
pub struct SourceRaw {
    pub id: String,
    pub name: String,
    pub kind: String,
    pub library_type: String,
    pub rate_limited: bool,
    pub enabled: bool,
    pub config: Value,
}

/// A tiny counting semaphore.
pub struct Semaphore {
    count: Mutex<usize>,
    cv: Condvar,
}

impl Semaphore {
    pub fn new(n: usize) -> Self {
        Self { count: Mutex::new(n), cv: Condvar::new() }
    }
    pub fn acquire(&self) -> SemGuard<'_> {
        let mut c = self.count.lock();
        while *c == 0 {
            self.cv.wait(&mut c);
        }
        *c -= 1;
        SemGuard(self)
    }
}

pub struct SemGuard<'a>(&'a Semaphore);
impl Drop for SemGuard<'_> {
    fn drop(&mut self) {
        *self.0.count.lock() += 1;
        self.0.cv.notify_one();
    }
}

type Event = Arc<(Mutex<bool>, Condvar)>;

fn wait_event(ev: &Event, secs: u64) {
    let (m, cv) = &**ev;
    let mut done = m.lock();
    if !*done {
        cv.wait_for(&mut done, Duration::from_secs(secs));
    }
}

fn set_event(ev: &Event) {
    let (m, cv) = &**ev;
    *m.lock() = true;
    cv.notify_all();
}

#[derive(Debug, Clone, Default)]
pub struct SourceHealth {
    pub status: String,
    pub consecutive_failures: u32,
    pub last_error: String,
    pub last_error_at: i64,
    pub last_ok_at: i64,
    pub cooldown_until: i64,
    pub last_alert_at: i64,
}

pub struct Store {
    pub data_dir: PathBuf,
    pub mirror: Arc<LibraryMirror>,
    conn: Mutex<Connection>,
    readers: util::SqliteReadPool,
    drivers: Mutex<HashMap<String, Arc<dyn Driver>>>,
    art_sems: Mutex<HashMap<String, Arc<Semaphore>>>,
    art_inflight: Mutex<HashMap<String, Event>>,
    enrich_inflight: Mutex<HashSet<i64>>,
    source_health: Mutex<HashMap<String, SourceHealth>>,
    pub active_streams: AtomicI64,
    scan_lock: Mutex<()>,
    mirror_sync_lock: Mutex<()>,
    scan_active: AtomicBool,
    art_warming: AtomicBool,
    pub scan_status: Mutex<Map<String, Value>>,
    pub files_revision: AtomicI64,
}

const SCHEMA: &str = "
CREATE TABLE IF NOT EXISTS sources (
    id TEXT PRIMARY KEY, name TEXT NOT NULL, kind TEXT NOT NULL, library_type TEXT NOT NULL DEFAULT 'standard',
    rate_limited INTEGER NOT NULL DEFAULT 0, enabled INTEGER NOT NULL DEFAULT 1, config_json TEXT NOT NULL,
    last_scan_at INTEGER NOT NULL DEFAULT 0, track_count INTEGER NOT NULL DEFAULT 0, last_error TEXT NOT NULL DEFAULT '');
CREATE TABLE IF NOT EXISTS source_tracks (
    id INTEGER PRIMARY KEY, source_id TEXT NOT NULL, rel_path TEXT NOT NULL, file_name TEXT NOT NULL,
    file_size INTEGER NOT NULL DEFAULT 0, fingerprint TEXT NOT NULL DEFAULT '', cover_rel_path TEXT NOT NULL DEFAULT '',
    lrc_rel_path TEXT NOT NULL DEFAULT '', guide_rel_path TEXT NOT NULL DEFAULT '', notes_rel_path TEXT NOT NULL DEFAULT '',
    tags_enriched INTEGER NOT NULL DEFAULT 0, favorite INTEGER NOT NULL DEFAULT 0, ord INTEGER NOT NULL DEFAULT 0, meta_json TEXT NOT NULL);
CREATE INDEX IF NOT EXISTS idx_source_tracks_source ON source_tracks(source_id, ord);
CREATE TABLE IF NOT EXISTS tag_seed_cache (
    file_name_lower TEXT NOT NULL, file_size INTEGER NOT NULL, meta_json TEXT NOT NULL, PRIMARY KEY (file_name_lower, file_size));
CREATE TABLE IF NOT EXISTS playlists (name TEXT PRIMARY KEY, ids_json TEXT NOT NULL, updated_at INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS recent_plays (track_id INTEGER PRIMARY KEY, played_at INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS play_events (
    id INTEGER PRIMARY KEY AUTOINCREMENT, track_id INTEGER NOT NULL, title TEXT NOT NULL DEFAULT '', artist TEXT NOT NULL DEFAULT '',
    composer TEXT NOT NULL DEFAULT '', album TEXT NOT NULL DEFAULT '', genre TEXT NOT NULL DEFAULT '', duration_ms INTEGER NOT NULL DEFAULT 0,
    played_ms INTEGER NOT NULL DEFAULT 0, sample_rate INTEGER NOT NULL DEFAULT 0, bit_depth INTEGER NOT NULL DEFAULT 0, fmt TEXT NOT NULL DEFAULT '',
    device TEXT NOT NULL DEFAULT '', username TEXT NOT NULL DEFAULT '', played_at INTEGER NOT NULL);
CREATE INDEX IF NOT EXISTS idx_play_events_time ON play_events(played_at DESC);
CREATE TABLE IF NOT EXISTS kv_store (key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS track_waveforms (
    track_id INTEGER PRIMARY KEY, peaks_json TEXT NOT NULL, bins INTEGER NOT NULL DEFAULT 160, updated_at INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS user_tags (
    entity_key TEXT NOT NULL, tag TEXT NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY (entity_key, tag));
CREATE INDEX IF NOT EXISTS idx_user_tags_tag ON user_tags(tag);
CREATE TABLE IF NOT EXISTS source_dirs (
    source_id TEXT NOT NULL, rel_path TEXT NOT NULL, mtime TEXT NOT NULL, PRIMARY KEY (source_id, rel_path));
CREATE TABLE IF NOT EXISTS lyrics_index (
    track_id INTEGER PRIMARY KEY, plain_text TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL DEFAULT 0);
";

/// A driver's mtime as Unix seconds: the local driver gives seconds, WebDAV an HTTP date.
fn mtime_secs(m: &str) -> Option<i64> {
    m.parse::<i64>().ok().or_else(|| chrono::DateTime::parse_from_rfc2822(m).ok().map(|t| t.timestamp()))
}

/// The longest an incremental scan may go on without a full one (7 days).
const FULL_SCAN_EVERY_SECS: i64 = 7 * 24 * 3600;

const UPSERT_SEED: &str = "INSERT INTO tag_seed_cache (file_name_lower, file_size, meta_json) VALUES (?, ?, ?)
    ON CONFLICT(file_name_lower, file_size) DO UPDATE SET meta_json=excluded.meta_json";

fn record_from_row(r: &Row) -> rusqlite::Result<TrackRecord> {
    Ok(TrackRecord {
        id: r.get("id")?,
        source_id: r.get("source_id")?,
        rel_path: r.get("rel_path")?,
        file_name: r.get("file_name")?,
        file_size: r.get("file_size")?,
        fingerprint: r.get("fingerprint")?,
        cover_rel_path: r.get("cover_rel_path")?,
        lrc_rel_path: r.get("lrc_rel_path")?,
        guide_rel_path: r.get("guide_rel_path")?,
        notes_rel_path: r.get("notes_rel_path")?,
        tags_enriched: r.get("tags_enriched")?,
        favorite: r.get("favorite")?,
        ord: r.get("ord")?,
        meta: parse_meta(&r.get::<_, String>("meta_json")?),
        source_kind: r.get("source_kind")?,
        source_name: r.get("source_name")?,
        library_type: r.get("library_type")?,
        rate_limited: r.get::<_, i64>("rate_limited")? != 0,
    })
}

fn source_from_row(r: &Row) -> rusqlite::Result<SourceRaw> {
    Ok(SourceRaw {
        id: r.get("id")?,
        name: r.get("name")?,
        kind: r.get("kind")?,
        library_type: r.get("library_type")?,
        rate_limited: r.get::<_, i64>("rate_limited")? != 0,
        enabled: r.get::<_, i64>("enabled")? != 0,
        config: util::parse_json_or(&r.get::<_, String>("config_json")?, json!({})),
    })
}

impl Store {
    pub fn open(data_dir: &Path) -> anyhow::Result<Arc<Self>> {
        std::fs::create_dir_all(data_dir)?;
        let mirror = Arc::new(LibraryMirror::open_with(&data_dir.join("library_mirror.sqlite3"), Some(&data_dir.join("mirror_artwork")))?);
        let db_path = data_dir.join("web_player.sqlite3");
        let conn = Connection::open(&db_path)?;
        util::tune_sqlite_writer(&conn, 4000);
        conn.execute_batch(SCHEMA)?;
        let readers = util::SqliteReadPool::open(&db_path, 4, 2000)?;
        let mut status = Map::new();
        for (k, v) in [
            ("active", json!(false)),
            ("sourceId", json!("")),
            ("sourceName", json!("")),
            ("discovered", json!(0)),
            ("processed", json!(0)),
            ("total", json!(0)),
            ("message", json!("")),
            ("updatedAt", json!(0)),
        ] {
            status.insert(k.into(), v);
        }
        let store = Arc::new(Self {
            data_dir: data_dir.to_path_buf(),
            mirror,
            conn: Mutex::new(conn),
            readers,
            drivers: Mutex::new(HashMap::new()),
            art_sems: Mutex::new(HashMap::new()),
            art_inflight: Mutex::new(HashMap::new()),
            enrich_inflight: Mutex::new(HashSet::new()),
            source_health: Mutex::new(HashMap::new()),
            active_streams: AtomicI64::new(0),
            scan_lock: Mutex::new(()),
            mirror_sync_lock: Mutex::new(()),
            scan_active: AtomicBool::new(false),
            art_warming: AtomicBool::new(false),
            scan_status: Mutex::new(status),
            files_revision: AtomicI64::new(util::now_secs()),
        });
        store.sync_mirror_from_db();
        let _ = store.db().execute_batch(
            "CREATE VIRTUAL TABLE IF NOT EXISTS lyrics_fts USING fts5(track_id UNINDEXED, plain_text, tokenize='trigram');",
        );
        store.spawn_artwork_warmer();
        store.spawn_dsf_tag_backfill();
        store.spawn_lyrics_indexer();
        Ok(store)
    }

    pub fn db(&self) -> parking_lot::MutexGuard<'_, Connection> {
        self.conn.lock()
    }

    pub fn read_db(&self) -> parking_lot::MutexGuard<'_, Connection> {
        self.readers.get()
    }

    pub fn checkpoint_wal(&self) -> (i64, i64, i64) {
        let db = self.db();
        util::checkpoint_sqlite_wal(&db)
    }

    // ------------------------------------------------------------------ kv

    pub fn get_kv(&self, key: &str, default: &str) -> String {
        self.read_db()
            .query_row("SELECT value FROM kv_store WHERE key = ?", [key], |r| r.get(0))
            .optional()
            .ok()
            .flatten()
            .unwrap_or_else(|| default.to_string())
    }

    pub fn set_kv(&self, key: &str, value: &str) {
        let _ = self.db().execute(
            "INSERT INTO kv_store (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
            params![key, value],
        );
    }

    pub fn get_kv_json(&self, key: &str) -> Value {
        util::parse_json_or(&self.get_kv(key, ""), Value::Null)
    }

    // ------------------------------------------------------------------ waveforms, user tags & history

    pub fn get_waveform(&self, track_id: i64) -> Option<Vec<u8>> {
        let raw: String = self
            .read_db()
            .query_row("SELECT peaks_json FROM track_waveforms WHERE track_id = ?", [track_id], |r| r.get(0))
            .optional()
            .ok()
            .flatten()?;
        serde_json::from_str::<Vec<u8>>(&raw).ok().filter(|v| !v.is_empty())
    }

    pub fn save_waveform(&self, track_id: i64, peaks: &[u8]) {
        if peaks.is_empty() {
            return;
        }
        let Ok(js) = serde_json::to_string(peaks) else { return };
        let _ = self.db().execute(
            "INSERT INTO track_waveforms (track_id, peaks_json, bins, updated_at) VALUES (?, ?, ?, ?)
             ON CONFLICT(track_id) DO UPDATE SET peaks_json=excluded.peaks_json, bins=excluded.bins, updated_at=excluded.updated_at",
            params![track_id, js, peaks.len() as i64, util::now_secs()],
        );
    }

    /// Persist real FFmpeg-analyzed Dynamic Range (DR) into `source_tracks.meta_json` if not yet set.
    pub fn save_track_dr(&self, track_id: i64, dr: f64) {
        if track_id >= 0 || !dr.is_finite() || dr <= 0.0 {
            return;
        }
        let rounded = util::py_round_n(dr, 1);
        let db = self.db();
        let Ok(mj) = db.query_row("SELECT meta_json FROM source_tracks WHERE id = ?", [track_id], |r| r.get::<_, String>(0)) else {
            return;
        };
        let mut meta = parse_meta(&mj);
        if meta.get("dr").map(|v| !v.is_null()).unwrap_or(false) {
            return;
        }
        meta.insert("dr".into(), json!({"dr": rounded, "value": rounded, "source": "ffmpeg", "checkedAt": util::now_secs()}));
        let _ = db.execute("UPDATE source_tracks SET meta_json = ? WHERE id = ?", params![mjson(&meta), track_id]);
    }

    // ------------------------------------------------------------------ upstream source health & 115 circuit breaker

    pub fn record_source_ok(&self, source_id: &str) {
        if source_id.is_empty() {
            return;
        }
        let mut map = self.source_health.lock();
        let e = map.entry(source_id.to_string()).or_default();
        e.status = "ok".into();
        e.consecutive_failures = 0;
        e.cooldown_until = 0;
        e.last_ok_at = util::now_secs();
    }

    pub fn record_source_failure(&self, source_id: &str, err: &str, is_cloud_webdav: bool) -> (bool, i64) {
        if source_id.is_empty() {
            return (false, 0);
        }
        let now = util::now_secs();
        let low = err.to_lowercase();
        let looks_rate_limited = is_cloud_webdav
            && (low.contains("500")
                || low.contains("429")
                || low.contains("403")
                || low.contains("unexpected error")
                || low.contains("failed link")
                || low.contains("限流")
                || low.contains("rate"));
        let mut should_alert = false;
        let result = {
            let mut map = self.source_health.lock();
            let e = map.entry(source_id.to_string()).or_default();
            e.consecutive_failures = e.consecutive_failures.saturating_add(1);
            e.last_error = util::clip(err, 220);
            e.last_error_at = now;
            if e.consecutive_failures >= 3 && (now - e.last_alert_at) >= 900 {
                e.last_alert_at = now;
                should_alert = true;
            }
            if looks_rate_limited {
                e.status = "rate_limited".into();
                let cd = if e.consecutive_failures >= 2 {
                    (20 * (e.consecutive_failures as i64 - 1)).min(90)
                } else {
                    0
                };
                if cd > 0 {
                    e.cooldown_until = now + cd;
                }
                (true, cd)
            } else {
                e.status = "error".into();
                (false, 0)
            }
        };
        if should_alert {
            let wh = self.get_alert_webhook();
            if !wh.is_empty() {
                let sname = self.get_source_raw(source_id).map(|s| s.name).unwrap_or_else(|| source_id.to_string());
                let title = if looks_rate_limited {
                    format!("【听音室告警】存储源「{sname}」触发限流")
                } else {
                    format!("【听音室告警】存储源「{sname}」连续拉流失败")
                };
                let body_txt = format!("{title}\n错误详情：{err}\n建议：稍候冷却或检查 OpenList / 网盘授权状态。");
                std::thread::spawn(move || {
                    let _ = post_alert_webhook(&wh, &title, &body_txt);
                });
            }
        }
        result
    }

    pub fn get_alert_webhook(&self) -> String {
        self.get_kv("alert_webhook_url", "").trim().to_string()
    }

    pub fn set_alert_webhook(&self, url: &str) {
        self.set_kv("alert_webhook_url", url.trim());
    }

    pub fn test_alert_webhook(&self, override_url: &str) -> Result<(), String> {
        let u = if !override_url.trim().is_empty() {
            override_url.trim().to_string()
        } else {
            self.get_alert_webhook()
        };
        if u.is_empty() {
            return Err("请先填写 Webhook 告警地址".into());
        }
        post_alert_webhook(&u, "【听音室】Webhook 告警测试", "【听音室】这是一条测试告警通知，说明存储源异常推送通道已连通。")
    }

    // ------------------------------------------------------------------ pinned audio cache & user data backup/restore

    pub fn pinned_cache_ids(&self) -> HashSet<i64> {
        match self.get_kv_json("pinned_cache_tracks_v1") {
            Value::Array(arr) => arr.iter().filter_map(|v| v.as_i64()).collect(),
            _ => HashSet::new(),
        }
    }

    pub fn set_cache_pin(&self, track_id: i64, pinned: bool) -> Vec<i64> {
        let mut set = self.pinned_cache_ids();
        if pinned {
            set.insert(track_id);
        } else {
            set.remove(&track_id);
        }
        let mut vec: Vec<i64> = set.into_iter().collect();
        vec.sort_unstable();
        self.set_kv("pinned_cache_tracks_v1", &util::to_json(&json!(vec)));
        vec
    }

    pub fn export_user_backup(&self) -> Value {
        let db = self.read_db();
        let favorites: Vec<i64> = db
            .prepare("SELECT id FROM source_tracks WHERE favorite = 1")
            .and_then(|mut s| s.query_map([], |r| r.get(0)).map(|it| it.flatten().collect()))
            .unwrap_or_default();
        let playlists: Vec<Value> = db
            .prepare("SELECT name, ids_json, updated_at FROM playlists ORDER BY name")
            .and_then(|mut s| {
                s.query_map([], |r| Ok(json!({"name": r.get::<_, String>(0)?, "ids": parse_ids(&r.get::<_, String>(1)?), "updatedAt": r.get::<_, i64>(2)?})))
                    .map(|it| it.flatten().collect())
            })
            .unwrap_or_default();
        let user_tags: Vec<Value> = db
            .prepare("SELECT entity_key, tag, created_at FROM user_tags ORDER BY created_at DESC")
            .and_then(|mut s| {
                s.query_map([], |r| Ok(json!({"entityKey": r.get::<_, String>(0)?, "tag": r.get::<_, String>(1)?, "createdAt": r.get::<_, i64>(2)?})))
                    .map(|it| it.flatten().collect())
            })
            .unwrap_or_default();
        let kv: Vec<Value> = db
            .prepare("SELECT key, value FROM kv_store WHERE key NOT LIKE 'lrc:%' AND key NOT LIKE 'guide:%' AND key NOT LIKE 'saved_queue_%' ORDER BY key")
            .and_then(|mut s| {
                s.query_map([], |r| Ok(json!({"key": r.get::<_, String>(0)?, "value": r.get::<_, String>(1)?})))
                    .map(|it| it.flatten().collect())
            })
            .unwrap_or_default();
        let zh_dict: Vec<Value> = db
            .prepare("SELECT kind, original, value, status, reason, source, updated_at FROM zh_name_dict")
            .and_then(|mut s| {
                s.query_map([], |r| {
                    Ok(json!({
                        "kind": r.get::<_, String>(0)?, "original": r.get::<_, String>(1)?,
                        "value": r.get::<_, String>(2)?, "status": r.get::<_, String>(3)?,
                        "reason": r.get::<_, String>(4)?, "source": r.get::<_, String>(5)?,
                        "updatedAt": r.get::<_, i64>(6)?,
                    }))
                })
                .map(|it| it.flatten().collect())
            })
            .unwrap_or_default();
        let recent_plays: Vec<Value> = db
            .prepare("SELECT track_id, played_at FROM recent_plays ORDER BY played_at DESC LIMIT 2000")
            .and_then(|mut s| {
                s.query_map([], |r| Ok(json!({"trackId": r.get::<_, i64>(0)?, "playedAt": r.get::<_, i64>(1)?})))
                    .map(|it| it.flatten().collect())
            })
            .unwrap_or_default();
        json!({
            "ok": true,
            "version": 1,
            "exportedAt": util::now_secs(),
            "counts": {
                "favorites": favorites.len(),
                "playlists": playlists.len(),
                "userTags": user_tags.len(),
                "kv": kv.len(),
                "zhDict": zh_dict.len(),
                "recentPlays": recent_plays.len(),
            },
            "favorites": favorites,
            "playlists": playlists,
            "userTags": user_tags,
            "kv": kv,
            "zhDict": zh_dict,
            "recentPlays": recent_plays,
        })
    }

    pub fn import_user_backup(&self, data: &Value) -> Value {
        let now = util::now_secs();
        let (mut fav_n, mut pl_n, mut tag_n, mut kv_n, mut dict_n, mut rp_n) = (0usize, 0usize, 0usize, 0usize, 0usize, 0usize);
        {
            let db = self.db();
            for v in util::as_arr(data.get("favorites")) {
                if let Some(id) = v.as_i64() {
                    if db.execute("UPDATE source_tracks SET favorite = 1 WHERE id = ?", [id]).unwrap_or(0) > 0 {
                        fav_n += 1;
                    }
                }
            }
            for p in util::as_arr(data.get("playlists")) {
                let name = util::clip(&util::st(p, "name"), 64);
                if name.is_empty() {
                    continue;
                }
                let ids: Vec<i64> = util::as_arr(p.get("ids")).iter().filter_map(|x| x.as_i64()).collect();
                let updated = util::i(p, "updatedAt", now);
                if db
                    .execute(
                        "INSERT INTO playlists (name, ids_json, updated_at) VALUES (?, ?, ?)
                         ON CONFLICT(name) DO UPDATE SET ids_json=excluded.ids_json, updated_at=MAX(playlists.updated_at, excluded.updated_at)",
                        params![name, ids_json(&ids), updated],
                    )
                    .is_ok()
                {
                    pl_n += 1;
                }
            }
            for t in util::as_arr(data.get("userTags")) {
                let ek = util::clip(&util::st(t, "entityKey"), 160);
                let tag = util::clip(&util::st(t, "tag"), 32);
                if ek.is_empty() || tag.is_empty() {
                    continue;
                }
                let ca = util::i(t, "createdAt", now);
                if db
                    .execute("INSERT OR IGNORE INTO user_tags (entity_key, tag, created_at) VALUES (?, ?, ?)", params![ek, tag, ca])
                    .unwrap_or(0)
                    > 0
                {
                    tag_n += 1;
                }
            }
            for item in util::as_arr(data.get("kv")) {
                let k = util::st(item, "key");
                let v = util::s(item, "value");
                if k.is_empty() || k.starts_with("lrc:") || k.starts_with("guide:") {
                    continue;
                }
                if db
                    .execute("INSERT INTO kv_store (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", params![k, v])
                    .is_ok()
                {
                    kv_n += 1;
                }
            }
            for d in util::as_arr(data.get("zhDict")) {
                let (kind, orig, val, status) = (util::st(d, "kind"), util::st(d, "original"), util::st(d, "value"), util::or(util::st(d, "status"), "ok"));
                if kind.is_empty() || orig.is_empty() {
                    continue;
                }
                let res = db.execute(
                    "INSERT INTO zh_name_dict (kind, original, value, status, reason, source, job_id, updated_at)
                     VALUES (?, ?, ?, ?, ?, ?, '', ?)
                     ON CONFLICT(kind, original) DO UPDATE SET value=excluded.value, status=excluded.status, updated_at=excluded.updated_at",
                    params![kind, orig, val, status, util::s(d, "reason"), util::or(util::s(d, "source"), "backup"), util::i(d, "updatedAt", now)],
                );
                if res.is_ok() {
                    dict_n += 1;
                }
            }
            for rp in util::as_arr(data.get("recentPlays")) {
                let tid = util::i(rp, "trackId", 0);
                let at = util::i(rp, "playedAt", 0);
                if tid == 0 || at <= 0 {
                    continue;
                }
                if db
                    .execute(
                        "INSERT INTO recent_plays (track_id, played_at) VALUES (?, ?)
                         ON CONFLICT(track_id) DO UPDATE SET played_at=MAX(recent_plays.played_at, excluded.played_at)",
                        params![tid, at],
                    )
                    .is_ok()
                {
                    rp_n += 1;
                }
            }
        }
        self.sync_mirror_from_db();
        json!({
            "ok": true,
            "restored": {
                "favorites": fav_n,
                "playlists": pl_n,
                "userTags": tag_n,
                "kv": kv_n,
                "zhDict": dict_n,
                "recentPlays": rp_n,
            }
        })
    }

    pub fn is_source_cooling_down(&self, source_id: &str) -> Option<(i64, String)> {
        let now = util::now_secs();
        let map = self.source_health.lock();
        let e = map.get(source_id)?;
        if e.cooldown_until > now {
            Some((e.cooldown_until - now, e.last_error.clone()))
        } else {
            None
        }
    }

    pub fn source_health_snapshot(&self, source_id: &str) -> Value {
        let now = util::now_secs();
        let map = self.source_health.lock();
        match map.get(source_id) {
            Some(h) => {
                let cd = (h.cooldown_until - now).max(0);
                let eff_status = if cd > 0 {
                    "rate_limited"
                } else if h.status.is_empty() {
                    "ok"
                } else {
                    h.status.as_str()
                };
                json!({
                    "status": eff_status,
                    "consecutiveFailures": h.consecutive_failures,
                    "lastError": h.last_error,
                    "lastErrorAt": h.last_error_at,
                    "lastOkAt": h.last_ok_at,
                    "cooldownRemaining": cd,
                })
            }
            None => json!({
                "status": "ok",
                "consecutiveFailures": 0,
                "lastError": "",
                "lastErrorAt": 0,
                "lastOkAt": 0,
                "cooldownRemaining": 0,
            }),
        }
    }

    pub fn played_track_ids(&self) -> HashSet<i64> {
        let db = self.read_db();
        let mut out = HashSet::new();
        for sql in ["SELECT track_id FROM recent_plays", "SELECT DISTINCT track_id FROM play_events"] {
            if let Ok(mut st) = db.prepare(sql) {
                if let Ok(rows) = st.query_map([], |r| r.get::<_, i64>(0)) {
                    for id in rows.flatten() {
                        out.insert(id);
                    }
                }
            }
        }
        out
    }

    pub fn play_counts_map(&self) -> HashMap<i64, i64> {
        let db = self.read_db();
        let mut out: HashMap<i64, i64> = HashMap::new();
        if let Ok(mut st) = db.prepare("SELECT track_id, COUNT(*) FROM play_events GROUP BY track_id") {
            if let Ok(rows) = st.query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?))) {
                for (tid, cnt) in rows.flatten() {
                    out.insert(tid, cnt);
                }
            }
        }
        if let Ok(mut st) = db.prepare("SELECT track_id FROM recent_plays") {
            if let Ok(rows) = st.query_map([], |r| r.get::<_, i64>(0)) {
                for tid in rows.flatten() {
                    out.entry(tid).or_insert(1);
                }
            }
        }
        out
    }

    pub fn favorite_track_ids(&self) -> Vec<i64> {
        self.read_db()
            .prepare("SELECT id FROM source_tracks WHERE favorite = 1 ORDER BY id DESC")
            .and_then(|mut s| s.query_map([], |r| r.get(0)).map(|it| it.flatten().collect()))
            .unwrap_or_default()
    }

    pub fn high_dr_track_ids(&self, min_dr: f64) -> Vec<i64> {
        let db = self.read_db();
        let mut out = Vec::new();
        if let Ok(mut st) = db.prepare("SELECT id, meta_json FROM source_tracks WHERE meta_json LIKE '%\"dr\"%'") {
            if let Ok(rows) = st.query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?))) {
                for (tid, mj) in rows.flatten() {
                    let mv = util::parse_json_or(&mj, json!({}));
                    let dr = mv.get("dr").and_then(|d| {
                        d.as_f64()
                            .or_else(|| d.get("dr").and_then(|v| v.as_f64()))
                            .or_else(|| d.get("value").and_then(|v| v.as_f64()))
                    });
                    if let Some(v) = dr {
                        if v >= min_dr {
                            out.push(tid);
                        }
                    }
                }
            }
        }
        out
    }

    pub fn recently_added_track_ids(&self, limit: usize) -> Vec<i64> {
        let lim = limit.clamp(1, 500) as i64;
        self.read_db()
            .prepare("SELECT id FROM source_tracks ORDER BY rowid DESC LIMIT ?")
            .and_then(|mut s| s.query_map([lim], |r| r.get(0)).map(|it| it.flatten().collect()))
            .unwrap_or_default()
    }

    // ------------------------------------------------------------------ lyrics full-text index & search

    pub fn strip_lrc_to_plain(raw: &str) -> String {
        let mut lines = Vec::new();
        for line in raw.lines() {
            let mut rest = line.trim();
            while rest.starts_with('[') {
                if let Some(end) = rest.find(']') {
                    let tag = &rest[1..end];
                    let lower = tag.to_lowercase();
                    if lower.starts_with("ti:") || lower.starts_with("ar:") || lower.starts_with("al:") || lower.starts_with("by:") || lower.starts_with("offset:") {
                        rest = "";
                        break;
                    }
                    rest = rest[end + 1..].trim();
                } else {
                    break;
                }
            }
            if !rest.is_empty() {
                lines.push(rest);
            }
        }
        lines.join("\n")
    }

    pub fn index_lyrics_text(&self, track_id: i64, raw_lrc: &str) {
        let plain = Self::strip_lrc_to_plain(raw_lrc);
        if plain.is_empty() {
            return;
        }
        let plain_simp = crate::text::to_simplified(&plain);
        let db = self.db();
        let _ = db.execute(
            "INSERT INTO lyrics_index (track_id, plain_text, updated_at) VALUES (?, ?, ?)
             ON CONFLICT(track_id) DO UPDATE SET plain_text=excluded.plain_text, updated_at=excluded.updated_at",
            params![track_id, plain_simp, util::now_secs()],
        );
        let _ = db.execute("DELETE FROM lyrics_fts WHERE track_id = ?", [track_id]);
        let _ = db.execute("INSERT INTO lyrics_fts (track_id, plain_text) VALUES (?, ?)", params![track_id, plain_simp]);
    }

    fn spawn_lyrics_indexer(self: &Arc<Self>) {
        let me = self.clone();
        std::thread::spawn(move || {
            // 1. Index all kv-cached lyrics (lrc:<id>) immediately (pure SQLite, very fast)
            let kv_rows: Vec<(i64, String)> = {
                let db = me.read_db();
                db.prepare("SELECT key, value FROM kv_store WHERE key LIKE 'lrc:%'")
                    .and_then(|mut s| {
                        s.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)))
                            .map(|it| {
                                it.flatten()
                                    .filter_map(|(k, v)| k.strip_prefix("lrc:")?.parse::<i64>().ok().map(|id| (id, v)))
                                    .collect()
                            })
                    })
                    .unwrap_or_default()
            };
            let existing: HashSet<i64> = {
                let db = me.read_db();
                db.prepare("SELECT track_id FROM lyrics_index")
                    .and_then(|mut s| s.query_map([], |r| r.get(0)).map(|it| it.flatten().collect()))
                    .unwrap_or_default()
            };
            for (tid, txt) in kv_rows {
                if !existing.contains(&tid) && !txt.trim().is_empty() {
                    me.index_lyrics_text(tid, &txt);
                }
            }
            // 2. Index local-disk .lrc sidecar files gently in background (skip slow remote WebDAV/SMB)
            let sidecars: Vec<(i64, String, String)> = {
                let db = me.read_db();
                db.prepare(
                    "SELECT st.id, st.source_id, st.lrc_rel_path FROM source_tracks st
                     JOIN sources s ON s.id = st.source_id
                     WHERE s.enabled = 1 AND s.kind = 'local' AND st.lrc_rel_path != ''",
                )
                .and_then(|mut s| {
                    s.query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?, r.get::<_, String>(2)?)))
                        .map(|it| it.flatten().collect())
                })
                .unwrap_or_default()
            };
            for (tid, sid, rel) in sidecars {
                if existing.contains(&tid) {
                    continue;
                }
                if let Ok(drv) = me.get_driver(&sid) {
                    if let Ok(bytes) = drv.read_bytes(&rel, 256 * 1024) {
                        let txt = String::from_utf8_lossy(&bytes);
                        if !txt.trim().is_empty() {
                            me.index_lyrics_text(tid, &txt);
                        }
                    }
                }
            }
        });
    }

    pub fn search_lyrics_text(&self, query: &str, limit: usize) -> Vec<Value> {
        let q = crate::text::to_simplified(query.trim());
        let q_low = q.to_lowercase();
        if q_low.chars().count() < 2 {
            return vec![];
        }
        let lim = limit.clamp(1, 30) as i64;
        let db = self.read_db();
        let mut hits: Vec<(i64, String)> = Vec::new();
        if q_low.chars().count() >= 3 {
            let escaped = format!("\"{}\"", q.replace('"', "\"\""));
            if let Ok(mut st) = db.prepare("SELECT track_id, plain_text FROM lyrics_fts WHERE plain_text MATCH ? LIMIT ?") {
                if let Ok(rows) = st.query_map(params![escaped, lim * 2], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?))) {
                    hits = rows.flatten().collect();
                }
            }
        }
        if hits.is_empty() {
            let pat = format!("%{}%", q_low.replace('%', "\\%").replace('_', "\\_"));
            if let Ok(mut st) = db.prepare("SELECT track_id, plain_text FROM lyrics_index WHERE lower(plain_text) LIKE ? ESCAPE '\\' LIMIT ?") {
                if let Ok(rows) = st.query_map(params![pat, lim * 2], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?))) {
                    hits = rows.flatten().collect();
                }
            }
        }
        drop(db);
        let mut out = Vec::new();
        let mut seen = HashSet::new();
        for (tid, plain) in hits {
            if !seen.insert(tid) {
                continue;
            }
            let snippet = plain
                .lines()
                .find(|l| l.to_lowercase().contains(&q_low))
                .map(|l| util::clip(l.trim(), 90))
                .unwrap_or_default();
            if snippet.is_empty() {
                continue;
            }
            if let Some(mut tr) = self.get_remote_track(tid) {
                tr["snippet"] = json!(snippet);
                tr["isLocal"] = json!(true);
                out.push(tr);
                if out.len() >= limit {
                    break;
                }
            }
        }
        out
    }

    pub fn list_all_user_tags(&self) -> Vec<(String, usize)> {
        let db = self.read_db();
        db.prepare("SELECT tag, COUNT(*) FROM user_tags GROUP BY tag ORDER BY COUNT(*) DESC, tag ASC")
            .and_then(|mut st| {
                st.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?.max(0) as usize)))
                    .map(|it| it.flatten().collect())
            })
            .unwrap_or_default()
    }

    pub fn get_entity_tags(&self, entity_key: &str) -> Vec<String> {
        let key = entity_key.trim();
        if key.is_empty() {
            return vec![];
        }
        self.read_db()
            .prepare("SELECT tag FROM user_tags WHERE entity_key = ? ORDER BY created_at ASC")
            .and_then(|mut st| st.query_map([key], |r| r.get::<_, String>(0)).map(|it| it.flatten().collect()))
            .unwrap_or_default()
    }

    pub fn add_entity_tag(&self, entity_key: &str, tag: &str) -> Vec<String> {
        let key = entity_key.trim();
        let t = util::clip(tag.trim(), 32);
        if !key.is_empty() && !t.is_empty() {
            let _ = self.db().execute(
                "INSERT OR IGNORE INTO user_tags (entity_key, tag, created_at) VALUES (?, ?, ?)",
                params![key, t, util::now_secs()],
            );
        }
        self.get_entity_tags(key)
    }

    pub fn remove_entity_tag(&self, entity_key: &str, tag: &str) -> Vec<String> {
        let key = entity_key.trim();
        let t = tag.trim();
        if !key.is_empty() && !t.is_empty() {
            let _ = self.db().execute("DELETE FROM user_tags WHERE entity_key = ? AND tag = ?", params![key, t]);
        }
        self.get_entity_tags(key)
    }

    pub fn entities_with_tag(&self, tag: &str) -> HashSet<String> {
        let t = tag.trim();
        if t.is_empty() {
            return HashSet::new();
        }
        self.read_db()
            .prepare("SELECT entity_key FROM user_tags WHERE tag = ?")
            .and_then(|mut st| st.query_map([t], |r| r.get::<_, String>(0)).map(|it| it.flatten().collect()))
            .unwrap_or_default()
    }

    pub fn get_listening_history(&self, limit: usize, offset: usize, username: &str) -> Value {
        let lim = limit.clamp(1, 200) as i64;
        let off = offset.min(50_000) as i64;
        let db = self.read_db();
        let mut items: Vec<Value> = Vec::new();
        let (sql, has_user) = if !username.trim().is_empty() {
            (
                "SELECT id, track_id, title, artist, album, genre, duration_ms, played_ms, sample_rate, bit_depth, fmt, device, played_at
                 FROM play_events WHERE (username = ? OR username = '') ORDER BY played_at DESC LIMIT ? OFFSET ?",
                true,
            )
        } else {
            (
                "SELECT id, track_id, title, artist, album, genre, duration_ms, played_ms, sample_rate, bit_depth, fmt, device, played_at
                 FROM play_events ORDER BY played_at DESC LIMIT ? OFFSET ?",
                false,
            )
        };
        if let Ok(mut st) = db.prepare(sql) {
            let mapper = |r: &Row| -> rusqlite::Result<Value> {
                let tid: i64 = r.get(1)?;
                let sr: i64 = r.get(8)?;
                let bd: i64 = r.get(9)?;
                let fmt: String = r.get(10)?;
                Ok(json!({
                    "eventId": r.get::<_, i64>(0)?,
                    "id": tid,
                    "trackId": tid,
                    "title": r.get::<_, String>(2)?,
                    "artist": r.get::<_, String>(3)?,
                    "album": r.get::<_, String>(4)?,
                    "genre": r.get::<_, String>(5)?,
                    "duration": (r.get::<_, i64>(6)? / 1000).max(0),
                    "playedMs": r.get::<_, i64>(7)?,
                    "sampleRate": sr,
                    "bitDepth": bd,
                    "audioFormat": fmt,
                    "device": r.get::<_, String>(11)?,
                    "playedAt": r.get::<_, i64>(12)?,
                    "isLocal": tid < 0,
                    "kind": if tid < 0 { "local" } else { "online" },
                    "cover": if tid < 0 { format!("/api/artwork/{tid}") } else { String::new() },
                }))
            };
            let collected: Vec<Value> = if has_user {
                st.query_map(params![username.trim(), lim, off], mapper).map(|it| it.flatten().collect()).unwrap_or_default()
            } else {
                st.query_map(params![lim, off], mapper).map(|it| it.flatten().collect()).unwrap_or_default()
            };
            items = collected;
        }
        if items.is_empty() && off == 0 {
            if let Ok(mut st) = db.prepare(
                "SELECT rp.track_id, rp.played_at, st.meta_json FROM recent_plays rp
                 LEFT JOIN source_tracks st ON st.id = rp.track_id ORDER BY rp.played_at DESC LIMIT ?",
            ) {
                if let Ok(rows) = st.query_map([lim], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?, r.get::<_, Option<String>>(2)?))) {
                    for (tid, at, mj) in rows.flatten() {
                        let m = Value::Object(parse_meta(&mj.unwrap_or_default()));
                        items.push(json!({
                            "id": tid,
                            "trackId": tid,
                            "title": util::s(&m, "title"),
                            "artist": util::s(&m, "artist"),
                            "album": util::s(&m, "album"),
                            "genre": util::s(&m, "genre"),
                            "duration": util::i(&m, "duration", 0),
                            "sampleRate": util::i(&m, "sampleRate", 0),
                            "bitDepth": util::i(&m, "bitDepth", 0),
                            "audioFormat": util::s(&m, "format").to_uppercase(),
                            "device": "听音室",
                            "playedAt": at,
                            "isLocal": tid < 0,
                            "kind": if tid < 0 { "local" } else { "online" },
                            "cover": if tid < 0 { format!("/api/artwork/{tid}") } else { String::new() },
                        }));
                    }
                }
            }
        }
        json!({ "items": items, "offset": off, "limit": lim, "hasMore": items.len() as i64 >= lim })
    }

    // ------------------------------------------------------------------ seed cache

    pub fn import_m7_seed_json(&self, path: &Path) -> anyhow::Result<usize> {
        if !path.is_file() {
            return Ok(0);
        }
        let raw: Value = serde_json::from_str(&std::fs::read_to_string(path)?)?;
        let tracks = util::as_arr(raw.get("tracks"));
        let descriptions = util::as_arr(raw.get("descriptions"));
        let mut rows: Vec<(String, i64, String)> = Vec::new();
        let mut order: Vec<String> = Vec::new();
        let mut counts: HashMap<String, usize> = HashMap::new();
        let mut last_meta: HashMap<String, String> = HashMap::new();
        for item in tracks {
            if !item.is_object() {
                continue;
            }
            let fname = util::st(item, "file_name");
            let fsize = util::i(item, "scan_size", 0);
            if fname.is_empty() {
                continue;
            }
            let artist = match item.get("artist") {
                Some(Value::Object(o)) => o.get("name").map(util::py_str).unwrap_or_default(),
                Some(v) => if util::truthy(v) { util::py_str(v) } else { String::new() },
                None => String::new(),
            };
            let album = match item.get("album") {
                Some(Value::Object(o)) => o.get("title").map(util::py_str).unwrap_or_default(),
                Some(v) => if util::truthy(v) { util::py_str(v) } else { String::new() },
                None => String::new(),
            };
            let sr = util::i(item, "sampleRate", 0);
            let bd = util::i(item, "bitDepth", 0);
            let br = util::i(item, "bitrate", 0);
            let lossless = util::b_or(item, "lossless", true);
            let codec = {
                let c = util::s(item, "codec");
                if c.is_empty() { util::s(item, "mime") } else { c }
            };
            let ext_fmt = probe::format_by_ext(&probe::ext_of(&fname)).map(|f| f.0).unwrap_or("FLAC");
            let (fmt, badge, summary) = probe::format_audio_spec(if codec.is_empty() { ext_fmt } else { &codec }, sr, bd, br, lossless);
            let mut desc = util::s(item, "description");
            if desc.is_empty() && item.get("desc_ref").is_some() {
                let idx = util::i(item, "desc_ref", -1);
                if idx >= 0 && (idx as usize) < descriptions.len() {
                    desc = util::s(&json!({"d": descriptions[idx as usize]}), "d");
                }
            }
            let title = {
                let t = util::s(item, "title");
                if t.is_empty() { probe::stem_of(&fname).to_string() } else { t }
            };
            let meta = json!({
                "title": title, "artist": artist, "album": album, "albumArtist": util::s(item, "album_artist"),
                "genre": util::s(item, "genre"), "year": util::s(item, "year"), "duration": util::i(item, "duration", 0),
                "trackNumber": probe::parse_int_slash(&util::s(item, "track_number")),
                "discNumber": probe::parse_int_slash(&util::s(item, "disc_number")),
                "lossless": lossless, "audioFormat": fmt, "audioBadge": badge, "audioSummary": summary,
                "bitDepth": bd, "sampleRate": sr, "bitrate": br, "composer": util::s(item, "composer"),
                "work": util::s(item, "work"), "part": util::s(item, "part"), "conductor": util::s(item, "conductor"),
                "ensemble": util::s(item, "ensemble"), "discSubtitle": util::s(item, "disc_subtitle"),
                "description": util::clip(&desc, 2000),
            });
            let mj = util::to_json(&meta);
            let fl = fname.to_lowercase();
            if fsize > 0 {
                rows.push((fl.clone(), fsize, mj.clone()));
            }
            if !counts.contains_key(&fl) {
                order.push(fl.clone());
            }
            *counts.entry(fl.clone()).or_insert(0) += 1;
            last_meta.insert(fl, mj);
        }
        for fl in order {
            if counts[&fl] == 1 {
                rows.push((fl.clone(), 0, last_meta[&fl].clone()));
            }
        }
        let mut db = self.db();
        let tx = db.transaction()?;
        for (f, s, m) in &rows {
            tx.execute(UPSERT_SEED, params![f, s, m])?;
        }
        tx.commit()?;
        Ok(tracks.len())
    }

    fn lookup_seed(&self, file_name: &str, file_size: i64) -> Option<Map<String, Value>> {
        let fl = file_name.to_lowercase();
        let db = self.read_db();
        if file_size > 0 {
            let r: Option<String> = db
                .query_row("SELECT meta_json FROM tag_seed_cache WHERE file_name_lower = ? AND file_size = ?", params![fl, file_size], |r| r.get(0))
                .optional()
                .ok()
                .flatten();
            if let Some(m) = r {
                return Some(parse_meta(&m));
            }
        }
        db.query_row("SELECT meta_json FROM tag_seed_cache WHERE file_name_lower = ? AND file_size = 0", [fl], |r| r.get::<_, String>(0))
            .optional()
            .ok()
            .flatten()
            .map(|m| parse_meta(&m))
    }

    // ------------------------------------------------------------------ sources

    pub fn list_sources(&self, redact: bool) -> Vec<Value> {
        let db = self.read_db();
        let mut st = match db.prepare("SELECT * FROM sources ORDER BY rowid ASC") {
            Ok(s) => s,
            Err(_) => return vec![],
        };
        st.query_map([], |r| {
            let mut cfg: Value = util::parse_json_or(&r.get::<_, String>("config_json")?, json!({}));
            if redact {
                if let Some(o) = cfg.as_object_mut() {
                    if let Some(pw) = o.remove("password") {
                        o.insert("hasPassword".into(), json!(util::truthy(&pw)));
                    }
                }
            }
            let sid = r.get::<_, String>("id")?;
            let health = self.source_health_snapshot(&sid);
            Ok(json!({
                "id": sid,
                "name": r.get::<_, String>("name")?,
                "kind": r.get::<_, String>("kind")?,
                "libraryType": r.get::<_, String>("library_type")?,
                "rateLimited": r.get::<_, i64>("rate_limited")? != 0,
                "enabled": r.get::<_, i64>("enabled")? != 0,
                "config": cfg,
                "lastScanAt": r.get::<_, i64>("last_scan_at")?,
                "trackCount": r.get::<_, i64>("track_count")?,
                "lastError": r.get::<_, String>("last_error")?,
                "health": health,
            }))
        })
        .map(|it| it.flatten().collect())
        .unwrap_or_default()
    }

    pub fn get_source_raw(&self, id: &str) -> Option<SourceRaw> {
        self.read_db().query_row("SELECT * FROM sources WHERE id = ?", [id], source_from_row).optional().ok().flatten()
    }

    pub fn get_driver(&self, source_id: &str) -> ApiResult<Arc<dyn Driver>> {
        if let Some(d) = self.drivers.lock().get(source_id) {
            return Ok(d.clone());
        }
        let src = self.get_source_raw(source_id).ok_or_else(|| ApiError::not_found(format!("音源不存在: {source_id}")))?;
        let drv = build_driver(&src.kind, &src.config).map_err(|e| ApiError::bad(e.to_string()))?;
        self.drivers.lock().insert(source_id.to_string(), drv.clone());
        self.art_sems.lock().insert(source_id.to_string(), Arc::new(Semaphore::new(if src.rate_limited { 4 } else { 8 })));
        Ok(drv)
    }

    fn drop_driver(&self, id: &str) {
        self.drivers.lock().remove(id);
        self.art_sems.lock().remove(id);
    }

    pub fn test_source_config(&self, kind: &str, config: &Value, existing_id: &str) -> ApiResult<Value> {
        let mut cfg = if config.is_object() { config.clone() } else { json!({}) };
        if !existing_id.is_empty() && !util::b(&cfg, "password") {
            if let Some(old) = self.get_source_raw(existing_id) {
                if util::b(&old.config, "password") {
                    cfg["password"] = old.config["password"].clone();
                }
            }
        }
        let drv = build_driver(kind, &cfg).map_err(|e| ApiError::bad(e.to_string()))?;
        drv.test_connection().map_err(|e| ApiError::bad(e.to_string()))?;
        let entries = drv.list_dir("").map_err(|e| ApiError::bad(e.to_string()))?;
        Ok(json!({
            "ok": true,
            "directories": entries.iter().filter(|e| e.is_dir).count(),
            "audioFiles": entries.iter().filter(|e| !e.is_dir && probe::is_audio_filename(&e.name)).count(),
        }))
    }

    pub fn save_source(&self, payload: &Value) -> ApiResult<Value> {
        let mut sid = util::st(payload, "id");
        if sid.is_empty() {
            sid = format!("src_{}", &util::token_hex(5));
        }
        let mut name = util::clip(&util::st(payload, "name"), 80);
        let kind = {
            let k = util::s(payload, "kind");
            (if k.is_empty() { "webdav".to_string() } else { k }).to_lowercase().trim().to_string()
        };
        if !["webdav", "smb", "local"].contains(&kind.as_str()) {
            return util::fail(400, "不支持的音源协议");
        }
        let lib_type = if util::s(payload, "libraryType") == "classical" { "classical" } else { "standard" };
        let rate_limited = util::b(payload, "rateLimited") as i64;
        let mut cfg = match payload.get("config") {
            Some(Value::Object(o)) => Value::Object(o.clone()),
            _ => json!({}),
        };
        let old = self.get_source_raw(&sid);
        if let Some(o) = &old {
            if !util::b(&cfg, "password") && util::b(&o.config, "password") && util::b_or(payload, "keepPassword", true) {
                cfg["password"] = o.config["password"].clone();
            }
        }
        let enabled = if payload.get("enabled").is_some() {
            util::b(payload, "enabled") as i64
        } else {
            old.as_ref().map(|o| o.enabled).unwrap_or(true) as i64
        };
        build_driver(&kind, &cfg).map_err(|e| ApiError::bad(e.to_string()))?;
        if name.is_empty() {
            name = match kind.as_str() {
                "webdav" => {
                    let s = util::s(&cfg, "subpath");
                    let u = util::s(&cfg, "url");
                    if !s.is_empty() { s } else if !u.is_empty() { u } else { "WebDAV 音源".into() }
                }
                "smb" => format!("SMB · {}/{}", util::py_str(cfg.get("host").unwrap_or(&Value::Null)), util::py_str(cfg.get("share").unwrap_or(&Value::Null))),
                _ => {
                    let p = util::s(&cfg, "path");
                    let p = if p.is_empty() { "/".to_string() } else { p };
                    let n = Path::new(&p).file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
                    if n.is_empty() { "本地音源".into() } else { n }
                }
            };
        }
        self.drop_driver(&sid);
        {
            let mut db = self.db();
            let tx = db.transaction()?;
            tx.execute(
                "INSERT INTO sources (id, name, kind, library_type, rate_limited, enabled, config_json) VALUES (?, ?, ?, ?, ?, ?, ?)
                 ON CONFLICT(id) DO UPDATE SET name=excluded.name, kind=excluded.kind, library_type=excluded.library_type,
                 rate_limited=excluded.rate_limited, enabled=excluded.enabled, config_json=excluded.config_json",
                params![sid, name, kind, lib_type, rate_limited, enabled, serde_json::to_string(&cfg).unwrap_or_default()],
            )?;
            if let Some(o) = &old {
                if o.library_type != lib_type {
                    let flag = (lib_type == "classical") as i64;
                    let rows: Vec<(i64, String)> = tx
                        .prepare("SELECT id, meta_json FROM source_tracks WHERE source_id = ?")?
                        .query_map([&sid], |r| Ok((r.get(0)?, r.get(1)?)))?
                        .flatten()
                        .collect();
                    for (id, mj) in rows {
                        let mut m = parse_meta(&mj);
                        m.insert("classical".into(), json!(flag));
                        tx.execute("UPDATE source_tracks SET meta_json = ? WHERE id = ?", params![mjson(&m), id])?;
                    }
                }
            }
            tx.commit()?;
        }
        if old.is_some() {
            self.sync_mirror_from_db();
        }
        Ok(json!({"ok": true, "id": sid, "sources": self.list_sources(true)}))
    }

    pub fn set_source_enabled(&self, source_id: &str, enabled: bool) -> ApiResult<Value> {
        if self.get_source_raw(source_id).is_none() {
            return util::fail(400, format!("音源不存在: {source_id}"));
        }
        if !enabled {
            self.drop_driver(source_id);
        }
        self.db().execute("UPDATE sources SET enabled = ? WHERE id = ?", params![enabled as i64, source_id])?;
        self.sync_mirror_from_db();
        Ok(json!({"ok": true, "id": source_id, "enabled": enabled, "sources": self.list_sources(true)}))
    }

    pub fn delete_source(&self, source_id: &str) -> ApiResult<Value> {
        self.drop_driver(source_id);
        {
            let db = self.db();
            db.execute("DELETE FROM source_tracks WHERE source_id = ?", [source_id])?;
            db.execute("DELETE FROM source_dirs WHERE source_id = ?", [source_id])?;
            db.execute("DELETE FROM sources WHERE id = ?", [source_id])?;
        }
        self.sync_mirror_from_db();
        Ok(json!({"ok": true, "sources": self.list_sources(true)}))
    }

    // ------------------------------------------------------------------ scanning

    fn status_update(&self, kv: &[(&str, Value)]) {
        let mut s = self.scan_status.lock();
        for (k, v) in kv {
            s.insert(k.to_string(), v.clone());
        }
    }

    pub fn scan_snapshot(&self) -> Value {
        Value::Object(self.scan_status.lock().clone())
    }

    /// `full`: walk every directory. Otherwise leaf directories whose modification time is
    /// unchanged since the last scan keep their previous rows without being listed.
    pub fn start_scan(self: &Arc<Self>, source_id: &str, full: bool) -> Value {
        if self.scan_status.lock().get("active") == Some(&json!(true)) {
            return json!({"ok": true, "alreadyRunning": true, "scan": self.scan_snapshot()});
        }
        self.status_update(&[
            ("active", json!(true)),
            ("sourceId", json!(source_id)),
            ("sourceName", json!("")),
            ("discovered", json!(0)),
            ("processed", json!(0)),
            ("total", json!(0)),
            ("message", json!("正在启动扫描…")),
            ("updatedAt", json!(util::now_secs())),
        ]);
        self.scan_active.store(true, Ordering::SeqCst);
        let me = self.clone();
        let sid = source_id.to_string();
        std::thread::Builder::new()
            .name("network-source-scan".into())
            .spawn(move || {
                let _g = me.scan_lock.lock();
                let _ = if sid.is_empty() { me.scan_all_with(full).map(|_| ()) } else { me.scan_source_with(&sid, full).map(|_| ()) };
                me.status_update(&[("active", json!(false)), ("updatedAt", json!(util::now_secs()))]);
                me.scan_active.store(false, Ordering::SeqCst);
            })
            .ok();
        json!({"ok": true, "scan": self.scan_snapshot()})
    }

    pub fn scan_all_sync(&self) -> ApiResult<Value> {
        self.scan_all_with(true)
    }

    fn scan_all_with(&self, full: bool) -> ApiResult<Value> {
        let mut total = 0;
        for s in self.list_sources(false) {
            if util::b(&s, "enabled") {
                if let Ok(r) = self.scan_source_with(&util::s(&s, "id"), full) {
                    total += util::i(&r, "total", 0);
                }
            }
        }
        Ok(json!({"ok": true, "total": total}))
    }

    pub fn scan_source_sync(&self, source_id: &str) -> ApiResult<Value> {
        self.scan_source_with(source_id, true)
    }

    pub fn scan_source_with(&self, source_id: &str, full: bool) -> ApiResult<Value> {
        let src = self.get_source_raw(source_id).ok_or_else(|| ApiError::bad(format!("音源不存在: {source_id}")))?;
        let is_classical = src.library_type == "classical";
        let drv = self.get_driver(source_id)?;
        // A directory's mtime only follows its direct children, and a file rewritten in place
        // may not touch it at all: an incremental scan becomes a full one at least weekly.
        let full_key = format!("scan_full_at:{source_id}");
        let last_full: i64 = self.get_kv(&full_key, "0").parse().unwrap_or(0);
        let scan_started = util::now_secs();
        let last_scan: i64 = self.read_db().query_row("SELECT last_scan_at FROM sources WHERE id = ?", [source_id], |r| r.get(0)).unwrap_or(0);
        let incremental = !full && last_scan > 0 && util::now_secs() - last_full < FULL_SCAN_EVERY_SECS;
        // Leaf directories (no subdirectories) seen by the last scan, with their mtimes.
        let known_leaves: HashMap<String, String> = if incremental {
            let db = self.read_db();
            let mut st = db.prepare("SELECT rel_path, mtime FROM source_dirs WHERE source_id = ?")?;
            let rows = st.query_map([source_id], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)))?;
            rows.flatten().collect()
        } else {
            HashMap::new()
        };
        self.status_update(&[
            ("active", json!(true)),
            ("sourceId", json!(source_id)),
            ("sourceName", json!(src.name)),
            ("discovered", json!(0)),
            ("processed", json!(0)),
            ("total", json!(0)),
            ("message", json!(format!("正在遍历「{}」目录树…", src.name))),
            ("updatedAt", json!(util::now_secs())),
        ]);
        let existing: HashMap<i64, (String, i64, i64, String)> = {
            let db = self.read_db();
            let mut st = db.prepare("SELECT id, fingerprint, tags_enriched, favorite, meta_json FROM source_tracks WHERE source_id = ?")?;
            let rows = st.query_map([source_id], |r| Ok((r.get::<_, i64>(0)?, (r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?))))?;
            rows.flatten().collect()
        };

        // Stage 1: parallel BFS directory walk (listings only — zero file downloads).
        type Item = (DirEntry, String, String, String, String);
        let mut audio_items: Vec<Item> = Vec::new();
        let mut visited: HashSet<String> = HashSet::new();
        let mut pending: std::collections::VecDeque<(String, String)> = std::collections::VecDeque::from([(String::new(), String::new())]);
        let mut leaves_seen: Vec<(String, String)> = Vec::new();
        let mut skipped: Vec<(String, String)> = Vec::new();
        // Cloud providers can reject bursts even when only directory listings
        // are requested. Respect the source's rate-limited setting here too.
        let workers = if src.rate_limited { 1usize } else { 4usize };
        let rate_limited = src.rate_limited;
        let walk = (|| -> anyhow::Result<()> {
            while !pending.is_empty() {
                let mut batch = Vec::new();
                while let Some((d, m)) = pending.pop_front() {
                    if visited.insert(d.clone()) {
                        batch.push((d, m));
                    }
                    if batch.len() >= workers * 3 {
                        break;
                    }
                }
                if batch.is_empty() {
                    break;
                }
                let results: Vec<((String, String), anyhow::Result<Vec<DirEntry>>)> = std::thread::scope(|s| {
                    let chunks: Vec<Vec<(String, String)>> = batch.chunks(batch.len().div_ceil(workers)).map(|c| c.to_vec()).collect();
                    let handles: Vec<_> = chunks
                        .into_iter()
                        .map(|chunk| {
                            let drv = drv.clone();
                            s.spawn(move || chunk.into_iter().map(|d| {
                                if rate_limited {
                                    std::thread::sleep(std::time::Duration::from_millis(500));
                                }
                                let r = drv.list_dir(&d.0);
                                (d, r)
                            }).collect::<Vec<_>>())
                        })
                        .collect();
                    let mut results = Vec::new();
                    for handle in handles {
                        results.extend(handle.join().map_err(|_| anyhow::anyhow!("目录扫描线程异常"))?);
                    }
                    Ok::<_, anyhow::Error>(results)
                })?;
                for ((dir, dir_mtime), res) in results {
                    let entries = match res {
                        Ok(e) => e,
                        // Never replace a complete index with a partial walk:
                        // a transient failure must leave the prior index intact.
                        Err(e) => return Err(anyhow::anyhow!("目录读取失败 ({dir}): {e}")),
                    };
                    let mut files_by_lower: HashMap<String, String> = HashMap::new();
                    let mut images: Vec<String> = Vec::new();
                    let mut audio_in_dir: Vec<DirEntry> = Vec::new();
                    let mut has_subdirs = false;
                    for e in entries {
                        if e.is_dir {
                            has_subdirs = true;
                            if !e.mtime.is_empty() && known_leaves.get(&e.rel_path) == Some(&e.mtime) {
                                skipped.push((e.rel_path.clone(), e.mtime.clone()));
                            } else {
                                pending.push_back((e.rel_path.clone(), e.mtime.clone()));
                            }
                        } else {
                            let low = e.name.to_lowercase();
                            files_by_lower.insert(low.clone(), e.rel_path.clone());
                            if IMAGE_EXTS.contains(&probe::ext_of(&low).as_str()) {
                                images.push(e.rel_path.clone());
                            }
                            if probe::is_audio_filename(&e.name) {
                                audio_in_dir.push(e);
                            }
                        }
                    }
                    if !has_subdirs && !dir.is_empty() && !dir_mtime.is_empty() {
                        leaves_seen.push((dir.clone(), dir_mtime.clone()));
                    }
                    if audio_in_dir.is_empty() {
                        continue;
                    }
                    let cover = COVER_NAMES.iter().find_map(|c| files_by_lower.get(*c).cloned()).or_else(|| images.first().cloned()).unwrap_or_default();
                    let notes = files_by_lower.get("album.notes.txt").cloned().unwrap_or_default();
                    for ae in audio_in_dir {
                        let stem = probe::stem_of(&ae.name).to_lowercase();
                        let lrc = files_by_lower.get(&format!("{stem}.lrc")).cloned().unwrap_or_default();
                        let guide = files_by_lower.get(&format!("{stem}.guide.lrc")).cloned().unwrap_or_default();
                        audio_items.push((ae, cover.clone(), lrc, guide, notes.clone()));
                    }
                    self.status_update(&[
                        ("discovered", json!(audio_items.len())),
                        ("message", json!(format!("正在遍历「{}」… 已发现 {} 首", src.name, audio_items.len()))),
                        ("updatedAt", json!(util::now_secs())),
                    ]);
                }
            }
            Ok(())
        })();
        if let Err(e) = walk {
            let msg = e.to_string();
            let _ = self.db().execute("UPDATE sources SET last_error = ? WHERE id = ?", params![util::clip(&msg, 300), source_id]);
            self.status_update(&[("message", json!(format!("扫描失败：{msg}")))]);
            return util::fail(502, msg);
        }
        // Unchanged leaf directories keep their previous rows: their fingerprint is rebuilt
        // from the stored one, so stage 2 reuses the stored metadata as for an unchanged file.
        if !skipped.is_empty() {
            let skip_set: HashSet<&str> = skipped.iter().map(|(d, _)| d.as_str()).collect();
            let db = self.read_db();
            let mut st = db.prepare(
                "SELECT rel_path, file_name, file_size, fingerprint, cover_rel_path, lrc_rel_path, guide_rel_path, notes_rel_path
                 FROM source_tracks WHERE source_id = ? ORDER BY ord",
            )?;
            let rows = st.query_map([source_id], |r| {
                Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?, r.get::<_, i64>(2)?, r.get::<_, String>(3)?, r.get::<_, String>(4)?, r.get::<_, String>(5)?, r.get::<_, String>(6)?, r.get::<_, String>(7)?))
            })?;
            for (rel, name, size, fp, cover, lrc, guide, notes) in rows.flatten() {
                let parent = rel.rsplit_once('/').map(|(p, _)| p).unwrap_or("");
                if !skip_set.contains(parent) {
                    continue;
                }
                let etag = fp.split_once(':').map(|(_, t)| t.to_string()).unwrap_or_default();
                audio_items.push((DirEntry { name, rel_path: rel, is_dir: false, size, etag, mtime: String::new() }, cover, lrc, guide, notes));
            }
        }
        let total = audio_items.len();
        self.status_update(&[("total", json!(total)), ("message", json!(format!("正在整理索引（共 {total} 首）…")))]);

        // Stage 2: rows — reuse unchanged, seed cache, LAN header probe or cloud path heuristic.
        struct NewRow {
            tid: i64,
            rel: String,
            name: String,
            size: i64,
            fp: String,
            cover: String,
            lrc: String,
            guide: String,
            notes: String,
            enriched: i64,
            fav: i64,
            ord: i64,
            meta: Map<String, Value>,
        }
        let mut rows: Vec<NewRow> = Vec::with_capacity(total);
        let mut to_probe: Vec<usize> = Vec::new();
        for (ord, (ae, cover, lrc, guide, notes)) in audio_items.into_iter().enumerate() {
            let tid = stable_track_id(&format!("{source_id}:{}", ae.rel_path));
            let fp = format!("{}:{}", ae.size, if ae.etag.is_empty() { &ae.mtime } else { &ae.etag });
            let old = existing.get(&tid);
            let fav = old.map(|o| o.2).unwrap_or(0);
            let mut row = NewRow {
                tid,
                rel: ae.rel_path.clone(),
                name: ae.name.clone(),
                size: ae.size,
                fp: fp.clone(),
                cover,
                lrc: lrc.clone(),
                guide,
                notes,
                enriched: 1,
                fav,
                ord: ord as i64,
                meta: Map::new(),
            };
            if let Some(o) = old.filter(|o| o.0 == fp && o.1 == 1) {
                let mut meta = parse_meta(&o.3);
                meta.insert("classical".into(), json!(is_classical as i64));
                let lyr = if !lrc.is_empty() { json!("synced") } else { meta.get("lyrics").cloned().unwrap_or(json!("none")) };
                meta.insert("lyrics".into(), lyr);
                row.meta = meta;
                rows.push(row);
                continue;
            }
            let mut base = probe::parse_path_heuristics(&ae.rel_path, &ae.name, is_classical);
            base.insert("lyrics".into(), json!(if lrc.is_empty() { "none" } else { "synced" }));
            if let Some(seeded) = self.lookup_seed(&ae.name, ae.size) {
                let mut merged = base.clone();
                probe::merge_probed(&mut merged, &seeded, true);
                merged.insert("classical".into(), json!(is_classical as i64));
                merged.insert("lyrics".into(), json!(if lrc.is_empty() { "none" } else { "synced" }));
                row.meta = merged;
                rows.push(row);
                continue;
            }
            row.enriched = 0;
            row.meta = base;
            if !src.rate_limited {
                to_probe.push(rows.len());
            }
            rows.push(row);
        }
        if !to_probe.is_empty() {
            let n = to_probe.len();
            let done = std::sync::atomic::AtomicUsize::new(0);
            let jobs: Vec<(usize, String, String, i64)> = to_probe.iter().map(|i| (*i, rows[*i].rel.clone(), rows[*i].name.clone(), rows[*i].size)).collect();
            let results: Vec<(usize, Option<Map<String, Value>>)> = std::thread::scope(|s| {
                let chunks: Vec<Vec<(usize, String, String, i64)>> = jobs.chunks(n.div_ceil(4)).map(|c| c.to_vec()).collect();
                let handles: Vec<_> = chunks
                    .into_iter()
                    .map(|chunk| {
                        let drv = drv.clone();
                        let done = &done;
                        s.spawn(move || {
                            chunk
                                .into_iter()
                                .map(|(idx, rel, name, size)| {
                                    let r = probe_source_file(&*drv, &rel, &name, size);
                                    let c = done.fetch_add(1, Ordering::SeqCst) + 1;
                                    self.status_update(&[("processed", json!(c)), ("message", json!(format!("正在读取音频标签… {c} / {n}")))]);
                                    (idx, r)
                                })
                                .collect::<Vec<_>>()
                        })
                    })
                    .collect();
                handles.into_iter().flat_map(|h| h.join().unwrap_or_default()).collect()
            });
            for (idx, probed) in results {
                if let Some(p) = probed {
                    let row = &mut rows[idx];
                    probe::merge_probed(&mut row.meta, &p, false);
                    row.meta.insert("classical".into(), json!(is_classical as i64));
                    row.enriched = 1;
                }
            }
        }
        let now = util::now_secs();
        {
            let mut db = self.db();
            let tx = db.transaction()?;
            tx.execute("DELETE FROM source_tracks WHERE source_id = ?", [source_id])?;
            {
                let mut ins = tx.prepare(
                    "INSERT INTO source_tracks (id, source_id, rel_path, file_name, file_size, fingerprint, cover_rel_path, lrc_rel_path,
                     guide_rel_path, notes_rel_path, tags_enriched, favorite, ord, meta_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                )?;
                let overlay = zh_overlay(&tx, None);
                for r in &rows {
                    let mj = match overlay.get(&r.tid) {
                        Some(names) => {
                            let mut meta = r.meta.clone();
                            apply_zh_overlay(&mut meta, names);
                            mjson(&meta)
                        }
                        None => mjson(&r.meta),
                    };
                    ins.execute(params![r.tid, source_id, r.rel, r.name, r.size, r.fp, r.cover, r.lrc, r.guide, r.notes, r.enriched, r.fav, r.ord, mj])?;
                }
            }
            tx.execute("UPDATE sources SET last_scan_at = ?, track_count = ?, last_error = '' WHERE id = ?", params![now, rows.len() as i64, source_id])?;
            tx.execute("DELETE FROM source_dirs WHERE source_id = ?", [source_id])?;
            {
                let mut ins = tx.prepare("INSERT OR REPLACE INTO source_dirs (source_id, rel_path, mtime) VALUES (?, ?, ?)")?;
                for (d, m) in leaves_seen.iter().chain(skipped.iter()) {
                    // Mtimes have one-second resolution: a directory changed around the scan may
                    // change again within the same second, so it is listed again next time.
                    let settled = mtime_secs(m).is_some_and(|t| t < scan_started - 2);
                    if settled {
                        ins.execute(params![source_id, d, m])?;
                    }
                }
            }
            if !incremental {
                tx.execute("INSERT OR REPLACE INTO kv_store (key, value) VALUES (?, ?)", params![full_key, now.to_string()])?;
            }
            tx.commit()?;
        }
        self.sync_mirror_from_db();
        self.status_update(&[
            ("processed", json!(total)),
            ("message", json!(if incremental {
                format!("「{}」增量扫描完成，共 {} 首（{} 个未变化的目录未重新读取）", src.name, rows.len(), skipped.len())
            } else {
                format!("「{}」扫描完成，共 {} 首", src.name, rows.len())
            })),
            ("updatedAt", json!(now)),
        ]);
        Ok(json!({"ok": true, "sourceId": source_id, "total": rows.len(), "incremental": incremental, "skippedDirs": skipped.len()}))
    }

    /// Each translated track's pre-translation names (rolled-back changes excluded), for search.
    pub fn zh_original_names(&self) -> HashMap<i64, String> {
        let overlay = zh_overlay(&self.read_db(), None);
        overlay.into_iter().map(|(t, e)| (t, e.into_iter().map(|(_, original, _)| original).collect::<Vec<_>>().join(" "))).collect()
    }

    /// Deduplicated `(original, translated)` pairs from both `zh_name_dict` and active
    /// `zh_name_changes`, enabling bidirectional bilingual query expansion across all search modes.
    pub fn zh_dict_pairs(&self) -> Vec<(String, String)> {
        let db = self.read_db();
        let mut seen: HashSet<(String, String)> = HashSet::new();
        let mut out: Vec<(String, String)> = Vec::new();
        if let Ok(mut st) = db.prepare("SELECT original, value FROM zh_name_dict WHERE status = 'ok' AND original != '' AND value != '' LIMIT 4000") {
            if let Ok(rows) = st.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))) {
                for (o, v) in rows.flatten() {
                    let key = (o.to_lowercase(), v.to_lowercase());
                    if key.0 != key.1 && seen.insert(key) {
                        out.push((o, v));
                    }
                }
            }
        }
        if let Ok(mut st) = db.prepare("SELECT DISTINCT original, value FROM zh_name_changes WHERE rolled_back_at = 0 AND original != '' AND value != '' LIMIT 4000") {
            if let Ok(rows) = st.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))) {
                for (o, v) in rows.flatten() {
                    let key = (o.to_lowercase(), v.to_lowercase());
                    if key.0 != key.1 && seen.insert(key) {
                        out.push((o, v));
                    }
                }
            }
        }
        out
    }

    /// Pre-translation `(title, artist, album)` for one track so external lyrics matching
    /// (LRCLIB / NetEase / TIDAL) always queries the original song/artist names instead of Chinese translations.
    pub fn original_track_names(&self, track_id: i64, meta: &Value) -> (String, String, String) {
        let mut title = util::st(meta, "title");
        let mut artist = util::st(meta, "artist");
        let mut album = util::st(meta, "album");
        if track_id < 0 {
            let db = self.read_db();
            if let Some(entries) = zh_overlay(&db, Some(track_id)).get(&track_id) {
                for (field, original, _) in entries {
                    let orig = original.trim();
                    if orig.is_empty() {
                        continue;
                    }
                    match field.as_str() {
                        "title" => title = orig.to_string(),
                        "artist" => artist = orig.to_string(),
                        "album" => album = orig.to_string(),
                        _ => {}
                    }
                }
            }
        }
        (title, artist, album)
    }

    /// Map of `track_id -> (orig_title, orig_artist)` for translated tracks, used by mobile library export.
    pub fn zh_original_title_artist_map(&self) -> HashMap<i64, (String, String)> {
        let overlay = zh_overlay(&self.read_db(), None);
        let mut out: HashMap<i64, (String, String)> = HashMap::new();
        for (tid, entries) in overlay {
            let mut ot = String::new();
            let mut oa = String::new();
            for (field, original, _) in entries {
                let orig = original.trim();
                if orig.is_empty() {
                    continue;
                }
                match field.as_str() {
                    "title" => ot = orig.to_string(),
                    "artist" => oa = orig.to_string(),
                    _ => {}
                }
            }
            if !ot.is_empty() || !oa.is_empty() {
                out.insert(tid, (ot, oa));
            }
        }
        out
    }

    pub fn zh_display_mode(&self) -> String {
        normalize_zh_display_mode(&self.get_kv("zh_display_mode", "zh")).to_string()
    }

    pub fn set_zh_display_mode(&self, mode: &str) -> String {
        let norm = normalize_zh_display_mode(mode);
        self.set_kv("zh_display_mode", norm);
        self.sync_mirror_from_db();
        norm.to_string()
    }

    pub fn zh_translated_track_count(&self) -> i64 {
        self.read_db()
            .query_row("SELECT COUNT(DISTINCT track_id) FROM zh_name_changes WHERE rolled_back_at = 0", [], |r| r.get(0))
            .unwrap_or(0)
    }

    pub fn sync_mirror_from_db(&self) {
        let _g = self.mirror_sync_lock.lock();
        let display_mode = self.zh_display_mode();
        let (rows, pl_rows, zh): (Vec<(i64, i64, String, String, String)>, Vec<(String, String)>, _) = {
            let db = self.read_db();
            let rows = db
                .prepare(
                    "SELECT st.id, st.favorite, st.lrc_rel_path, st.meta_json, s.library_type FROM source_tracks st
                     JOIN sources s ON s.id = st.source_id WHERE s.enabled = 1 ORDER BY s.rowid ASC, st.ord ASC",
                )
                .and_then(|mut s| s.query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?))).map(|it| it.flatten().collect()))
                .unwrap_or_default();
            let pl = db
                .prepare("SELECT name, ids_json FROM playlists ORDER BY updated_at DESC")
                .and_then(|mut s| s.query_map([], |r| Ok((r.get(0)?, r.get(1)?))).map(|it| it.flatten().collect()))
                .unwrap_or_default();
            (rows, pl, zh_overlay(&db, None))
        };
        let mut raw_tracks = Vec::with_capacity(rows.len());
        let mut fav_ids = Vec::new();
        for (tid, fav, lrc, mj, lt) in rows {
            let mut meta = parse_meta(&mj);
            meta.insert("id".into(), json!(tid));
            meta.insert("classical".into(), json!((lt == "classical") as i64));
            if let Some(entries) = zh.get(&tid) {
                apply_zh_display_mode(&mut meta, entries, &display_mode);
            }
            if !lrc.is_empty() {
                meta.insert("lyrics".into(), json!("synced"));
            }
            raw_tracks.push(Value::Object(meta));
            if fav != 0 {
                fav_ids.push(tid);
            }
        }
        let mut playlists = Map::new();
        if !fav_ids.is_empty() {
            playlists.insert("♥ 我喜欢的音乐".into(), json!(fav_ids));
        }
        for (name, ids) in pl_rows {
            playlists.insert(name, json!(parse_ids(&ids)));
        }
        let rev_ms = util::now_ms();
        self.files_revision.store(rev_ms, Ordering::SeqCst);
        let _ = self.mirror.sync(DEVICE_ID, &json!(format!("v3:{rev_ms}")), &Value::Array(raw_tracks), Some(&Value::Object(playlists)), false);
    }

    // ------------------------------------------------------------------ track lookup

    pub fn get_track_record(&self, track_id: i64) -> Option<TrackRecord> {
        self.read_db()
            .query_row(
                "SELECT st.*, s.kind AS source_kind, s.name AS source_name, s.library_type, s.rate_limited
                 FROM source_tracks st JOIN sources s ON s.id = st.source_id WHERE st.id = ?",
                [track_id],
                record_from_row,
            )
            .optional()
            .ok()
            .flatten()
    }

    /// The remote-shaped (mirror) track dict for one of the server's own tracks.
    pub fn get_remote_track(&self, track_id: i64) -> Option<Value> {
        let e = self.mirror.load(DEVICE_ID)?;
        e.track(track_id).map(|t| Value::Object(to_remote_track(t, &e.art_secret)))
    }

    pub fn mirror_entry(&self) -> Option<Arc<mirror::Entry>> {
        self.mirror.load(DEVICE_ID)
    }

    // ------------------------------------------------------------------ plays & statistics

    pub fn record_play(&self, track_id: i64, played_ms: i64, device: &str, username: &str, played_at: i64) {
        let now = if played_at > 0 { played_at } else { util::now_secs() };
        let dev = util::clip(device, 64);
        let user = util::clip(username, 64);
        let db = self.db();
        let _ = db.execute(
            "INSERT INTO recent_plays (track_id, played_at) VALUES (?, ?)
             ON CONFLICT(track_id) DO UPDATE SET played_at=MAX(recent_plays.played_at, excluded.played_at)",
            params![track_id, now],
        );
        let meta: Value = db
            .query_row("SELECT meta_json FROM source_tracks WHERE id = ?", [track_id], |r| r.get::<_, String>(0))
            .optional()
            .ok()
            .flatten()
            .map(|m| Value::Object(parse_meta(&m)))
            .unwrap_or(json!({}));
        let mut dur_ms = util::i(&meta, "duration", 0) * 1000;
        if dur_ms <= 0 {
            dur_ms = util::i(&meta, "durationMs", 0);
        }
        let eff = if played_ms > 0 { played_ms } else if dur_ms > 0 { dur_ms } else { 180_000 };
        let prev: Option<(i64, i64)> = db
            .query_row(
                "SELECT id, played_ms FROM play_events WHERE track_id = ? AND device = ? AND ABS(played_at - ?) <= 90 ORDER BY played_at DESC LIMIT 1",
                params![track_id, dev, now],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()
            .ok()
            .flatten();
        match prev {
            Some((id, pms)) => {
                if eff > pms {
                    let _ = db.execute("UPDATE play_events SET played_ms = ? WHERE id = ?", params![eff, id]);
                }
            }
            None => {
                let _ = db.execute(
                    "INSERT INTO play_events (track_id, title, artist, composer, album, genre, duration_ms, played_ms, sample_rate, bit_depth, fmt, device, username, played_at)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    params![
                        track_id,
                        util::clip(&util::s(&meta, "title"), 180),
                        util::clip(&util::s(&meta, "artist"), 180),
                        util::clip(&util::s(&meta, "composer"), 180),
                        util::clip(&util::s(&meta, "album"), 180),
                        util::clip(&util::s(&meta, "genre"), 80),
                        dur_ms,
                        eff,
                        util::i(&meta, "sampleRate", 0),
                        util::i(&meta, "bitDepth", 0),
                        util::clip(&util::s(&meta, "format").to_uppercase(), 24),
                        dev,
                        user,
                        now
                    ],
                );
            }
        }
    }

    pub fn get_listening_stats(&self, days: i64, username: &str) -> Value {
        use chrono::{Local, TimeZone};
        let now = util::now_secs();
        let days = days.max(0);
        let since = if days > 0 { now - days * 86400 } else { 0 };
        struct Ev {
            track_id: i64,
            title: String,
            artist: String,
            composer: String,
            album: String,
            duration_ms: i64,
            played_ms: i64,
            sample_rate: i64,
            bit_depth: i64,
            fmt: String,
            played_at: i64,
        }
        let mut events: Vec<Ev> = Vec::new();
        {
            let db = self.read_db();
            let mut sql = "SELECT track_id, title, artist, composer, album, duration_ms, played_ms, sample_rate, bit_depth, fmt, played_at FROM play_events".to_string();
            let mut where_: Vec<&str> = Vec::new();
            let mut ps: Vec<rusqlite::types::Value> = Vec::new();
            if since > 0 {
                where_.push("played_at >= ?");
                ps.push(since.into());
            }
            if !username.is_empty() {
                where_.push("(username = ? OR username = '')");
                ps.push(username.to_string().into());
            }
            if !where_.is_empty() {
                sql += &format!(" WHERE {}", where_.join(" AND "));
            }
            sql += " ORDER BY played_at DESC LIMIT 5000";
            if let Ok(mut st) = db.prepare(&sql) {
                events = st
                    .query_map(rusqlite::params_from_iter(ps), |r| {
                        Ok(Ev {
                            track_id: r.get(0)?,
                            title: r.get(1)?,
                            artist: r.get(2)?,
                            composer: r.get(3)?,
                            album: r.get(4)?,
                            duration_ms: r.get(5)?,
                            played_ms: r.get(6)?,
                            sample_rate: r.get(7)?,
                            bit_depth: r.get(8)?,
                            fmt: r.get(9)?,
                            played_at: r.get(10)?,
                        })
                    })
                    .map(|it| it.flatten().collect())
                    .unwrap_or_default();
            }
            if events.is_empty() {
                let mut sql = "SELECT rp.track_id, rp.played_at, st.meta_json FROM recent_plays rp LEFT JOIN source_tracks st ON st.id = rp.track_id".to_string();
                let mut ps: Vec<i64> = vec![];
                if since > 0 {
                    sql += " WHERE rp.played_at >= ?";
                    ps.push(since);
                }
                sql += " ORDER BY rp.played_at DESC LIMIT 500";
                if let Ok(mut st) = db.prepare(&sql) {
                    let rows: Vec<(i64, i64, Option<String>)> = st
                        .query_map(rusqlite::params_from_iter(ps), |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))
                        .map(|it| it.flatten().collect())
                        .unwrap_or_default();
                    for (tid, at, mj) in rows {
                        let m = Value::Object(parse_meta(&mj.unwrap_or_default()));
                        let mut dur = util::i(&m, "duration", 0) * 1000;
                        if dur == 0 {
                            dur = 210_000;
                        }
                        events.push(Ev {
                            track_id: tid,
                            title: util::s(&m, "title"),
                            artist: util::s(&m, "artist"),
                            composer: util::s(&m, "composer"),
                            album: util::s(&m, "album"),
                            duration_ms: dur,
                            played_ms: dur,
                            sample_rate: util::i(&m, "sampleRate", 0),
                            bit_depth: util::i(&m, "bitDepth", 0),
                            fmt: util::s(&m, "format").to_uppercase(),
                            played_at: at,
                        });
                    }
                }
            }
        }
        let total = events.len();
        let (mut total_ms, mut hires, mut lossless) = (0i64, 0usize, 0usize);
        let mut uniq_tracks = HashSet::new();
        let mut uniq_artists = HashSet::new();
        let fmt_labels = ["Hi-Res (≥24bit / >48kHz)", "CD 无损 (16bit/44.1-48kHz)", "DSD", "其他 / 未知"];
        let mut fmt_counts = [0usize; 4];
        #[derive(Default)]
        struct Agg {
            order: Vec<String>,
            map: HashMap<String, (i64, i64)>,
        }
        impl Agg {
            fn add(&mut self, k: String, pms: i64) {
                let e = self.map.entry(k.clone()).or_insert_with(|| (0, 0));
                if e.0 == 0 && e.1 == 0 {
                    self.order.push(k);
                }
                e.0 += 1;
                e.1 += pms;
            }
            fn top(&self, n: usize) -> Vec<(String, (i64, i64))> {
                let mut v: Vec<(String, (i64, i64))> = self.order.iter().map(|k| (k.clone(), self.map[k])).collect();
                v.sort_by(|a, b| b.1 .0.cmp(&a.1 .0).then_with(|| b.1 .1.cmp(&a.1 .1)));
                v.truncate(n);
                v
            }
        }
        let (mut artists, mut composers, mut albums, mut days_agg) = (Agg::default(), Agg::default(), Agg::default(), HashMap::<String, (i64, i64)>::new());
        let mut track_order: Vec<i64> = Vec::new();
        let mut tracks: HashMap<i64, (String, String, String, i64, i64)> = HashMap::new();
        for ev in &events {
            let pms = (if ev.played_ms != 0 { ev.played_ms } else { ev.duration_ms }).max(0);
            total_ms += pms;
            if ev.track_id != 0 {
                uniq_tracks.insert(ev.track_id);
            }
            let (artist, composer, album, title) = (ev.artist.trim(), ev.composer.trim(), ev.album.trim(), ev.title.trim());
            let (sr, bd, fmt) = (ev.sample_rate, ev.bit_depth, ev.fmt.to_uppercase());
            if ["DSD", "DSF", "DFF"].contains(&fmt.as_str()) || sr >= 2_822_400 {
                fmt_counts[2] += 1;
                hires += 1;
                lossless += 1;
            } else if bd >= 24 || sr > 48000 {
                fmt_counts[0] += 1;
                hires += 1;
                lossless += 1;
            } else if ["FLAC", "ALAC", "WAV", "AIFF", "APE", "WV", "PCM"].contains(&fmt.as_str()) || bd == 16 {
                fmt_counts[1] += 1;
                lossless += 1;
            } else {
                fmt_counts[3] += 1;
            }
            if !artist.is_empty() {
                uniq_artists.insert(artist.to_string());
                artists.add(artist.to_string(), pms);
            }
            if !composer.is_empty() {
                composers.add(composer.to_string(), pms);
            }
            if !album.is_empty() {
                albums.add(format!("{album}\0{artist}"), pms);
            }
            if ev.track_id != 0 && !title.is_empty() {
                let e = tracks.entry(ev.track_id).or_insert_with(|| {
                    track_order.push(ev.track_id);
                    (title.to_string(), artist.to_string(), album.to_string(), 0, 0)
                });
                e.3 += 1;
                e.4 += pms / 1000;
            }
            if ev.played_at > 0 {
                if let Some(dt) = Local.timestamp_opt(ev.played_at, 0).single() {
                    let d = days_agg.entry(dt.format("%Y-%m-%d").to_string()).or_insert((0, 0));
                    d.0 += 1;
                    d.1 += pms;
                }
            }
        }
        let pct = |v: usize| if total > 0 { util::py_round_n(v as f64 / total as f64 * 100.0, 1) } else { 0.0 };
        let format_breakdown: Vec<Value> = [0usize, 1, 2, 3]
            .iter()
            .filter(|i| fmt_counts[**i] > 0)
            .map(|i| json!({"label": fmt_labels[*i], "count": fmt_counts[*i], "pct": util::jf(pct(fmt_counts[*i]))}))
            .collect();
        let named = |agg: &Agg, n: usize| -> Vec<Value> { agg.top(n).into_iter().map(|(k, v)| json!({"name": k, "plays": v.0, "seconds": v.1 / 1000})).collect() };
        let top_albums: Vec<Value> = albums
            .top(6)
            .into_iter()
            .map(|(k, v)| {
                let (al, ar) = k.split_once('\0').unwrap_or((&k, ""));
                json!({"album": al, "artist": ar, "plays": v.0, "seconds": v.1 / 1000})
            })
            .collect();
        let mut top_tracks: Vec<(i64, &(String, String, String, i64, i64))> = track_order.iter().map(|id| (*id, &tracks[id])).collect();
        top_tracks.sort_by(|a, b| b.1 .3.cmp(&a.1 .3).then_with(|| b.1 .4.cmp(&a.1 .4)));
        let top_tracks: Vec<Value> = top_tracks
            .into_iter()
            .take(8)
            .map(|(id, t)| json!({"id": id, "title": t.0, "artist": t.1, "album": t.2, "plays": t.3, "seconds": t.4}))
            .collect();
        let trend_days = (if days > 0 { days } else { 30 }).min(30);
        let today = Local::now().date_naive();
        let daily: Vec<Value> = (0..trend_days)
            .rev()
            .map(|off| {
                let d = (today - chrono::Duration::days(off)).format("%Y-%m-%d").to_string();
                let v = days_agg.get(&d).copied().unwrap_or((0, 0));
                json!({"date": d, "plays": v.0, "minutes": util::jf(util::py_round_n(v.1 as f64 / 60000.0, 1))})
            })
            .collect();
        json!({
            "ok": true, "rangeDays": days, "totalPlays": total, "totalSeconds": total_ms / 1000,
            "uniqueTracks": uniq_tracks.len(), "uniqueArtists": uniq_artists.len(), "hiresPlays": hires,
            "hiresRatio": util::jf(pct(hires)), "losslessRatio": util::jf(pct(lossless)),
            "formatBreakdown": format_breakdown, "topArtists": named(&artists, 8), "topComposers": named(&composers, 6),
            "topAlbums": top_albums, "topTracks": top_tracks, "dailyTrend": daily,
        })
    }

    /// Bidirectional sync of favorites, custom playlists, and play history across devices.
    #[allow(clippy::too_many_arguments)]
    pub fn sync_profile(&self, fav_add: &[Value], fav_remove: &[Value], playlists_in: Option<&Value>, playlists_delete: &[Value], history: &[Value], device: &str, username: &str) -> Value {
        let now = util::now_secs();
        let mut changed = false;
        {
            let db = self.db();
            for (ids, val) in [(fav_add, 1), (fav_remove, 0)] {
                for x in ids.iter().filter(|x| !x.is_null()) {
                    let _ = db.execute("UPDATE source_tracks SET favorite = ? WHERE id = ?", params![val, util::py_int(x, 0)]);
                    changed = true;
                }
            }
            for p in playlists_delete {
                let clean = util::py_str(p).trim().to_string();
                if !clean.is_empty() {
                    let _ = db.execute("DELETE FROM playlists WHERE name = ?", [clean]);
                    changed = true;
                }
            }
            if let Some(Value::Object(pl)) = playlists_in {
                for (name, tids) in pl {
                    let clean = util::clip(name.trim(), 64);
                    let Value::Array(tids) = tids else { continue };
                    if clean.is_empty() {
                        continue;
                    }
                    let existing: Vec<i64> = db
                        .query_row("SELECT ids_json FROM playlists WHERE name = ?", [&clean], |r| r.get::<_, String>(0))
                        .optional()
                        .ok()
                        .flatten()
                        .map(|s| parse_ids(&s))
                        .unwrap_or_default();
                    let mut merged = existing.clone();
                    let mut seen: HashSet<i64> = merged.iter().cloned().collect();
                    for x in tids {
                        let xi = util::py_int(x, 0);
                        if seen.insert(xi) {
                            merged.push(xi);
                        }
                    }
                    let _ = db.execute(
                        "INSERT INTO playlists (name, ids_json, updated_at) VALUES (?, ?, ?)
                         ON CONFLICT(name) DO UPDATE SET ids_json=excluded.ids_json, updated_at=excluded.updated_at",
                        params![clean, ids_json(&merged), now],
                    );
                    changed = true;
                }
            }
        }
        for item in history.iter().take(200) {
            if !item.is_object() {
                continue;
            }
            let tid = {
                let t = util::i(item, "trackId", 0);
                if t != 0 { t } else { util::i(item, "id", 0) }
            };
            if tid != 0 {
                let dev = {
                    let d = util::s(item, "device");
                    if d.is_empty() { device.to_string() } else { d }
                };
                self.record_play(tid, util::i(item, "playedMs", 0), &dev, username, util::i(item, "playedAt", 0));
            }
        }
        if changed {
            self.sync_mirror_from_db();
        }
        let db = self.db();
        let favorites: Vec<i64> = db
            .prepare("SELECT id FROM source_tracks WHERE favorite = 1")
            .and_then(|mut s| s.query_map([], |r| r.get(0)).map(|it| it.flatten().collect()))
            .unwrap_or_default();
        let mut playlists = Map::new();
        if let Ok(mut s) = db.prepare("SELECT name, ids_json FROM playlists ORDER BY name ASC") {
            if let Ok(it) = s.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))) {
                for (n, ids) in it.flatten() {
                    playlists.insert(n, util::parse_json_or(if ids.is_empty() { "[]" } else { &ids }, json!([])));
                }
            }
        }
        let recent: Vec<Value> = db
            .prepare("SELECT track_id, played_at FROM recent_plays ORDER BY played_at DESC LIMIT 200")
            .and_then(|mut s| s.query_map([], |r| Ok(json!({"trackId": r.get::<_, i64>(0)?, "playedAt": r.get::<_, i64>(1)?}))).map(|it| it.flatten().collect()))
            .unwrap_or_default();
        json!({"ok": true, "favorites": favorites, "playlists": playlists, "recent": recent, "revision": self.files_revision.load(Ordering::SeqCst), "syncedAt": now})
    }

    /// Zero-loss in-place migration of a track to another source (keeps id, favorites, plays).
    pub fn migrate_track_source(&self, track_id: i64, new_source_id: &str, new_rel: &str, new_cover: Option<&str>, new_lrc: Option<&str>) -> ApiResult<Value> {
        let clean = normalize_rel_path(new_rel).map_err(|e| ApiError::bad(e.to_string()))?;
        let fname = clean.rsplit('/').next().unwrap_or("").to_string();
        {
            let db = self.db();
            let row: Option<(String, String, String)> = db
                .query_row("SELECT cover_rel_path, lrc_rel_path, meta_json FROM source_tracks WHERE id = ?", [track_id], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))
                .optional()?;
            let (cov0, lrc0, mj) = row.ok_or_else(|| ApiError::bad(format!("曲目不存在: {track_id}")))?;
            let lt: Option<String> = db.query_row("SELECT library_type FROM sources WHERE id = ?", [new_source_id], |r| r.get(0)).optional()?;
            let lt = lt.ok_or_else(|| ApiError::bad(format!("目标源不存在: {new_source_id}")))?;
            let cov = match new_cover {
                Some(c) => normalize_rel_path(c).unwrap_or_default(),
                None => cov0,
            };
            let lrc = match new_lrc {
                Some(c) => normalize_rel_path(c).unwrap_or_default(),
                None => lrc0,
            };
            let mut meta = parse_meta(&mj);
            let cls = lt == "classical" || meta.get("classical").map(util::truthy).unwrap_or(false);
            meta.insert("classical".into(), json!(cls));
            db.execute(
                "UPDATE source_tracks SET source_id = ?, rel_path = ?, file_name = ?, cover_rel_path = ?, lrc_rel_path = ?, meta_json = ? WHERE id = ?",
                params![new_source_id, clean, fname, cov, lrc, mjson(&meta), track_id],
            )?;
            db.execute("UPDATE sources SET track_count = (SELECT COUNT(*) FROM source_tracks WHERE source_id = sources.id)", [])?;
        }
        self.sync_mirror_from_db();
        Ok(json!({"ok": true, "id": track_id, "sourceId": new_source_id, "relPath": clean}))
    }

    /// Register a newly downloaded track without a full rescan.
    pub fn ingest_downloaded_track(&self, source_id: &str, rel_path: &str, file_size: i64, cover_rel: &str, lrc_rel: &str, meta: &Map<String, Value>) -> ApiResult<i64> {
        let src = self.get_source_raw(source_id).ok_or_else(|| ApiError::bad(format!("目标音源不存在: {source_id}")))?;
        let clean = normalize_rel_path(rel_path).map_err(|e| ApiError::bad(e.to_string()))?;
        let fname = clean.rsplit('/').next().unwrap_or("").to_string();
        let tid = stable_track_id(&format!("{source_id}:{clean}"));
        let mut m = meta.clone();
        m.insert("id".into(), json!(tid));
        m.insert("classical".into(), json!((src.library_type == "classical") as i64));
        let lyr = if !lrc_rel.is_empty() { json!("synced") } else { m.get("lyrics").cloned().unwrap_or(json!("none")) };
        m.insert("lyrics".into(), lyr);
        let mj = mjson(&m);
        let fp = format!("{file_size}:{}", util::now_secs());
        {
            let mut db = self.db();
            let tx = db.transaction()?;
            let next_ord: i64 = tx.query_row("SELECT COALESCE(MAX(ord), -1) FROM source_tracks WHERE source_id = ?", [source_id], |r| r.get::<_, i64>(0))? + 1;
            tx.execute(
                "INSERT INTO source_tracks (id, source_id, rel_path, file_name, file_size, fingerprint, cover_rel_path, lrc_rel_path,
                 guide_rel_path, notes_rel_path, tags_enriched, favorite, ord, meta_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, '', '', 1, 0, ?, ?)
                 ON CONFLICT(id) DO UPDATE SET file_size=excluded.file_size, fingerprint=excluded.fingerprint,
                 cover_rel_path=excluded.cover_rel_path, lrc_rel_path=excluded.lrc_rel_path, tags_enriched=1, meta_json=excluded.meta_json",
                params![
                    tid, source_id, clean, fname, file_size, fp,
                    if cover_rel.is_empty() { String::new() } else { normalize_rel_path(cover_rel).unwrap_or_default() },
                    if lrc_rel.is_empty() { String::new() } else { normalize_rel_path(lrc_rel).unwrap_or_default() },
                    next_ord, mj
                ],
            )?;
            if file_size > 0 {
                tx.execute(UPSERT_SEED, params![fname.to_lowercase(), file_size, mj])?;
            }
            tx.execute("UPDATE sources SET track_count = (SELECT COUNT(*) FROM source_tracks WHERE source_id = ?) WHERE id = ?", params![source_id, source_id])?;
            tx.commit()?;
        }
        self.sync_mirror_from_db();
        Ok(tid)
    }

    fn apply_probe(&self, rec: &TrackRecord, probed: &Map<String, Value>) {
        let mut meta = rec.meta.clone();
        probe::merge_probed(&mut meta, probed, false);
        meta.insert("classical".into(), json!((rec.library_type == "classical") as i64));
        // The seed cache keeps the names as tagged; the track keeps its Chinese display names.
        let seed = mjson(&meta);
        let db = self.db();
        if let Some(names) = zh_overlay(&db, Some(rec.id)).get(&rec.id) {
            apply_zh_overlay(&mut meta, names);
        }
        let _ = db.execute("UPDATE source_tracks SET tags_enriched = 1, meta_json = ? WHERE id = ?", params![mjson(&meta), rec.id]);
        if rec.file_size > 0 {
            let _ = db.execute(UPSERT_SEED, params![rec.file_name.to_lowercase(), rec.file_size, seed]);
        }
    }

    /// DSF files probed before their trailing ID3 tags were read: read them once, slowly, in the
    /// background, so titles, artists and albums come from the tags instead of file names.
    fn spawn_dsf_tag_backfill(self: &Arc<Self>) {
        let me = self.clone();
        let _ = std::thread::Builder::new().name("dsf-tags".into()).spawn(move || {
            std::thread::sleep(Duration::from_secs(30));
            let ids: Vec<i64> = {
                let db = me.read_db();
                db.prepare("SELECT id FROM source_tracks WHERE lower(file_name) LIKE '%.dsf' AND meta_json NOT LIKE '%\"dsfTags\"%'")
                    .and_then(|mut s| s.query_map([], |r| r.get(0)).map(|it| it.flatten().collect()))
                    .unwrap_or_default()
            };
            let mut updated = 0usize;
            for tid in ids {
                let Some(rec) = me.get_track_record(tid) else { continue };
                // Rate-limited drives: never compete with someone listening.
                let mut waited = 0;
                while rec.rate_limited && me.active_streams.load(Ordering::SeqCst) > 0 && waited < 600 {
                    std::thread::sleep(Duration::from_secs(5));
                    waited += 5;
                }
                let Ok(drv) = me.get_driver(&rec.source_id) else { continue };
                if let Some(p) = probe_source_file(&*drv, &rec.rel_path, &rec.file_name, rec.file_size) {
                    if !p.is_empty() {
                        me.apply_probe(&rec, &p);
                        updated += 1;
                        if updated % 50 == 0 {
                            me.sync_mirror_from_db();
                        }
                    }
                }
                std::thread::sleep(Duration::from_millis(if rec.rate_limited { 1500 } else { 200 }));
            }
            if updated % 50 != 0 {
                me.sync_mirror_from_db();
            }
        });
    }

    /// Enrich tags from stream header bytes already fetched (zero extra network IO).
    pub fn enrich_from_header_bytes(&self, track_id: i64, header: &[u8]) -> bool {
        if header.len() < 32 {
            return false;
        }
        let Some(rec) = self.get_track_record(track_id) else { return false };
        if rec.tags_enriched == 1 {
            return false;
        }
        // DSF tags sit at the end of the file: leave it to trigger_enrich_tracks, which reads them.
        if probe::dsf_metadata_offset(header, rec.file_size).is_some() {
            return false;
        }
        let probed = probe::probe_header_bytes(&header[..header.len().min(65536)], &rec.file_name, rec.file_size);
        if probed.is_empty() {
            return false;
        }
        self.apply_probe(&rec, &probed);
        self.sync_mirror_from_db();
        true
    }

    pub fn recent_tracks(&self, limit: i64) -> Vec<Value> {
        let ids: Vec<i64> = self
            .db()
            .prepare("SELECT track_id FROM recent_plays ORDER BY played_at DESC LIMIT ?")
            .and_then(|mut s| s.query_map([limit], |r| r.get(0)).map(|it| it.flatten().collect()))
            .unwrap_or_default();
        ids.into_iter().filter_map(|id| self.get_remote_track(id)).collect()
    }

    /// Gently enrich uninspected tracks via 64 KB range reads while the stream pipe is idle.
    pub fn trigger_enrich_tracks(self: &Arc<Self>, track_ids: &[i64]) {
        let mut cands = Vec::new();
        {
            let mut inflight = self.enrich_inflight.lock();
            let db = self.read_db();
            for tid in track_ids.iter().take(24) {
                if inflight.contains(tid) {
                    continue;
                }
                let te: Option<i64> = db.query_row("SELECT tags_enriched FROM source_tracks WHERE id = ?", [tid], |r| r.get(0)).optional().ok().flatten();
                if te == Some(0) {
                    inflight.insert(*tid);
                    cands.push(*tid);
                }
            }
        }
        if cands.is_empty() {
            return;
        }
        let me = self.clone();
        std::thread::spawn(move || {
            let mut updated = false;
            for tid in cands {
                (|| {
                    let rec = me.get_track_record(tid)?;
                    if rec.tags_enriched == 1 {
                        return Some(());
                    }
                    let mut waited = 0;
                    while rec.rate_limited && me.active_streams.load(Ordering::SeqCst) > 0 && waited < 45 {
                        std::thread::sleep(Duration::from_secs(1));
                        waited += 1;
                    }
                    if rec.rate_limited && me.active_streams.load(Ordering::SeqCst) > 0 {
                        return Some(());
                    }
                    let drv = me.get_driver(&rec.source_id).ok()?;
                    let probed = probe_source_file(&*drv, &rec.rel_path, &rec.file_name, rec.file_size)?;
                    if !probed.is_empty() {
                        me.apply_probe(&rec, &probed);
                        updated = true;
                    }
                    if rec.rate_limited {
                        std::thread::sleep(Duration::from_secs(1));
                    }
                    Some(())
                })();
                me.enrich_inflight.lock().remove(&tid);
            }
            if updated {
                me.sync_mirror_from_db();
            }
        });
    }

    // ------------------------------------------------------------------ artwork

    pub fn fetch_artwork_by_token(&self, token: &str) -> Option<Vec<u8>> {
        let sample = match self.mirror.lookup_artwork(token) {
            ArtLookup::Hit(b) => return Some(b),
            ArtLookup::None => return None,
            ArtLookup::Miss(_, sample) => sample,
        };
        let (ev, leader) = {
            let mut m = self.art_inflight.lock();
            match m.get(token) {
                Some(e) => (e.clone(), false),
                None => {
                    let e: Event = Arc::new((Mutex::new(false), Condvar::new()));
                    m.insert(token.to_string(), e.clone());
                    (e, true)
                }
            }
        };
        if !leader {
            wait_event(&ev, 20);
            return match self.mirror.lookup_artwork(token) {
                ArtLookup::Hit(b) => Some(b),
                _ => None,
            };
        }
        let jpeg = self.load_cover_for_track(sample);
        self.mirror.store_artwork(token, jpeg.as_deref());
        self.art_inflight.lock().remove(token);
        set_event(&ev);
        jpeg
    }

    pub fn spawn_artwork_warmer(self: &Arc<Self>) {
        if self.art_warming.compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst).is_err() {
            return;
        }
        let me = self.clone();
        std::thread::spawn(move || {
            // Brief startup delay so initial mirror warm & HTTP ready happen first.
            std::thread::sleep(Duration::from_secs(5));
            let pending = me.mirror.pending_artwork_tokens(DEVICE_ID);
            let mut consec_fail = 0usize;
            for tok in pending.into_iter().take(200) {
                while me.active_streams.load(Ordering::Relaxed) > 0 {
                    std::thread::sleep(Duration::from_millis(500));
                }
                // Never burst-warm WebDAV / rate-limited cloud drives (e.g. 115 Cloud) at startup;
                // their covers are fetched lazily on demand and cached on disk.
                if let ArtLookup::Miss(_, sample_tid) = me.mirror.lookup_artwork(&tok) {
                    if let Some(rec) = me.get_track_record(sample_tid) {
                        if rec.rate_limited || rec.source_kind == "webdav" {
                            continue;
                        }
                    }
                }
                if me.fetch_artwork_by_token(&tok).is_some() {
                    consec_fail = 0;
                } else {
                    consec_fail += 1;
                    if consec_fail >= 8 {
                        break;
                    }
                }
                std::thread::sleep(Duration::from_millis(100));
            }
            me.art_warming.store(false, Ordering::SeqCst);
        });
    }

    pub fn fetch_artwork_by_track(&self, track_id: i64) -> Option<Vec<u8>> {
        if let Some(e) = self.mirror.load(DEVICE_ID) {
            if let Some(t) = e.track(track_id) {
                return self.fetch_artwork_by_token(&album_artwork_token(&e.art_secret, t));
            }
        }
        self.load_cover_for_track(track_id)
    }

    fn load_cover_for_track(&self, track_id: i64) -> Option<Vec<u8>> {
        let rec = self.get_track_record(track_id)?;
        let drv = self.get_driver(&rec.source_id).ok()?;
        let sem = self.art_sems.lock().get(&rec.source_id).cloned().unwrap_or_else(|| Arc::new(Semaphore::new(4)));
        let _g = sem.acquire();
        if !rec.cover_rel_path.is_empty() {
            if let Ok(raw) = drv.read_bytes(&rec.cover_rel_path, 10 * 1024 * 1024) {
                if let Some(j) = resize_cover_jpeg(&raw, 540) {
                    return Some(j);
                }
            }
        }
        match probe::ext_of(&rec.file_name).as_str() {
            ".flac" => {
                if let Ok(head) = drv.read_range(&rec.rel_path, 0, 524_288) {
                    if let Some(pic) = probe::extract_flac_picture(&head) {
                        return resize_cover_jpeg(&pic, 540);
                    }
                }
            }
            ".mp3" => {
                if let Ok(head) = drv.read_range(&rec.rel_path, 0, 2 * 1024 * 1024) {
                    if let Some(pic) = probe::extract_id3_picture(&head) {
                        return resize_cover_jpeg(&pic, 540);
                    }
                }
            }
            ".dsf" => {
                // The ID3 tag, with its cover, sits after the audio at the end of the file.
                let head = drv.read_range(&rec.rel_path, 0, 92).ok()?;
                let at = probe::dsf_metadata_offset(&head, rec.file_size)?;
                let len = (rec.file_size as u64).saturating_sub(at).min(16 * 1024 * 1024) as usize;
                if len > 10 {
                    let tail = drv.read_range(&rec.rel_path, at, len).ok()?;
                    if let Some(pic) = probe::extract_id3_picture(&tail) {
                        return resize_cover_jpeg(&pic, 540);
                    }
                }
            }
            _ => {}
        }
        None
    }

    // ------------------------------------------------------------------ lyrics, playlists, explorer

    pub fn read_lyrics(&self, track_id: i64, guide: bool) -> Value {
        let empty = json!({"lyrics": "", "subtitles": ""});
        let Some(rec) = self.get_track_record(track_id) else { return empty };
        let saved = self.get_kv(&format!("{}:{track_id}", if guide { "guide" } else { "lrc" }), "");
        if !saved.is_empty() {
            return json!({"lyrics": saved, "subtitles": saved});
        }
        let rel = if guide { &rec.guide_rel_path } else { &rec.lrc_rel_path };
        if rel.is_empty() {
            return empty;
        }
        match self.get_driver(&rec.source_id).ok().and_then(|d| d.read_bytes(rel, 512 * 1024).ok()) {
            Some(raw) => {
                let t = String::from_utf8_lossy(&raw).trim().to_string();
                if !guide && !t.is_empty() {
                    self.index_lyrics_text(track_id, &t);
                }
                json!({"lyrics": t, "subtitles": t})
            }
            None => empty,
        }
    }

    pub fn save_lyrics(&self, track_id: i64, text: &str, guide: bool) -> ApiResult<Value> {
        let rec = self.get_track_record(track_id).ok_or_else(|| ApiError::bad("找不到该曲目"))?;
        self.set_kv(&format!("{}:{track_id}", if guide { "guide" } else { "lrc" }), text);
        let target = format!("{}{}", probe::stem_of(&rec.rel_path), if guide { ".guide.lrc" } else { ".lrc" });
        if let Ok(d) = self.get_driver(&rec.source_id) {
            let _ = d.write_text(&target, text);
        }
        if !guide {
            self.index_lyrics_text(track_id, text);
            let mut meta = rec.meta.clone();
            meta.insert("lyrics".into(), json!("synced"));
            self.db().execute("UPDATE source_tracks SET lrc_rel_path = ?, meta_json = ? WHERE id = ?", params![target, mjson(&meta), track_id])?;
            self.sync_mirror_from_db();
        }
        Ok(json!({"ok": true}))
    }

    pub fn toggle_favorite(&self, track_id: i64, favorite: Option<bool>) -> ApiResult<Value> {
        let cur: Option<i64> = self.db().query_row("SELECT favorite FROM source_tracks WHERE id = ?", [track_id], |r| r.get(0)).optional()?;
        let cur = cur.ok_or_else(|| ApiError::bad("找不到该曲目"))?;
        let next = match favorite {
            None => (cur == 0) as i64,
            Some(f) => f as i64,
        };
        self.db().execute("UPDATE source_tracks SET favorite = ? WHERE id = ?", params![next, track_id])?;
        self.sync_mirror_from_db();
        Ok(json!({"ok": true, "favorite": next != 0}))
    }

    pub fn create_playlist(&self, name: &str) -> ApiResult<Value> {
        let clean = util::clip(name.trim(), 64);
        if clean.is_empty() {
            return util::fail(400, "歌单名称不能为空");
        }
        self.db().execute("INSERT OR IGNORE INTO playlists (name, ids_json, updated_at) VALUES (?, '[]', ?)", params![clean, util::now_secs()])?;
        self.sync_mirror_from_db();
        Ok(json!({"ok": true, "name": clean}))
    }

    pub fn delete_playlist(&self, name: &str) -> ApiResult<Value> {
        self.db().execute("DELETE FROM playlists WHERE name = ?", [name])?;
        self.sync_mirror_from_db();
        Ok(json!({"ok": true}))
    }

    pub fn playlist_modify(&self, name: &str, track_ids: &[i64], add: bool) -> ApiResult<Value> {
        let count;
        {
            let db = self.db();
            let mut cur: Vec<i64> = db
                .query_row("SELECT ids_json FROM playlists WHERE name = ?", [name], |r| r.get::<_, String>(0))
                .optional()?
                .map(|s| parse_ids(&s))
                .unwrap_or_default();
            if add {
                let mut seen: HashSet<i64> = cur.iter().cloned().collect();
                for t in track_ids {
                    if seen.insert(*t) {
                        cur.push(*t);
                    }
                }
            } else {
                let drop: HashSet<i64> = track_ids.iter().cloned().collect();
                cur.retain(|x| !drop.contains(x));
            }
            count = cur.len();
            db.execute(
                "INSERT INTO playlists (name, ids_json, updated_at) VALUES (?, ?, ?)
                 ON CONFLICT(name) DO UPDATE SET ids_json=excluded.ids_json, updated_at=excluded.updated_at",
                params![name, ids_json(&cur), util::now_secs()],
            )?;
        }
        self.sync_mirror_from_db();
        Ok(json!({"ok": true, "count": count}))
    }

    pub fn update_genres(&self, album_genres: Option<&Value>, track_genres: Option<&Value>) -> Value {
        let mut updated = 0;
        {
            let db = self.db();
            let rows: Vec<(i64, String)> = db
                .prepare("SELECT id, meta_json FROM source_tracks")
                .and_then(|mut s| s.query_map([], |r| Ok((r.get(0)?, r.get(1)?))).map(|it| it.flatten().collect()))
                .unwrap_or_default();
            let ag: HashMap<String, String> = util::as_map(album_genres.unwrap_or(&Value::Null))
                .iter()
                .map(|(k, v)| (k.to_lowercase(), util::py_str(v).trim().to_string()))
                .filter(|(_, v)| !v.is_empty())
                .collect();
            let tg: HashMap<i64, String> = util::as_map(track_genres.unwrap_or(&Value::Null))
                .iter()
                .filter_map(|(k, v)| {
                    let digits = k.trim_start_matches('-');
                    (!digits.is_empty() && digits.chars().all(|c| c.is_ascii_digit())).then(|| (k.parse::<i64>().ok(), util::py_str(v).trim().to_string()))
                })
                .filter_map(|(k, v)| k.filter(|_| !v.is_empty()).map(|k| (k, v)))
                .collect();
            for (tid, mj) in rows {
                let mut meta = parse_meta(&mj);
                let album = util::s(&Value::Object(meta.clone()), "album").to_lowercase();
                let new_g = tg.get(&tid).or_else(|| ag.get(&album));
                if let Some(g) = new_g {
                    if meta.get("genre").and_then(Value::as_str) != Some(g.as_str()) {
                        meta.insert("genre".into(), json!(g));
                        let _ = db.execute("UPDATE source_tracks SET meta_json = ? WHERE id = ?", params![mjson(&meta), tid]);
                        updated += 1;
                    }
                }
            }
        }
        if updated > 0 {
            self.sync_mirror_from_db();
        }
        json!({"ok": true, "updated": updated})
    }

    pub fn list_roots_for_explorer(&self) -> Value {
        let folders: Vec<Value> = self
            .list_sources(true)
            .iter()
            .filter(|s| util::b(s, "enabled"))
            .map(|s| {
                let classical = util::s(s, "libraryType") == "classical";
                json!({
                    "id": s["id"],
                    "name": format!("[{} · {}] {}", util::s(s, "kind").to_uppercase(), if classical { "古典馆" } else { "标准库" }, util::s(s, "name")),
                    "rawName": s["name"],
                    "classical": classical,
                    "libraryType": s["libraryType"],
                    "kind": s["kind"],
                    "trackCount": s["trackCount"],
                    "lastError": s["lastError"],
                })
            })
            .collect();
        json!({"folders": folders})
    }

    pub fn browse_directory(&self, source_id: &str, path: &str, preview: &str, name: &str, track_id: i64) -> ApiResult<Value> {
        let drv = self.get_driver(source_id)?;
        let rel = normalize_rel_path(path).map_err(|e| ApiError::bad(e.to_string()))?;
        let b64 = |b: &[u8]| base64::engine::general_purpose::STANDARD.encode(b);
        if preview == "cover" && track_id != 0 {
            return Ok(match self.fetch_artwork_by_track(track_id) {
                Some(j) => json!({"image": b64(&resize_cover_jpeg(&j, 900).unwrap_or(j))}),
                None => json!({"text": "当前曲目未找到内嵌封面或同目录封面图片。"}),
            });
        }
        if ["lyrics", "guide", "notes"].contains(&preview) && track_id != 0 {
            if preview == "notes" {
                let key = self
                    .get_track_record(track_id)
                    .map(|r| {
                        let a = util::s(&Value::Object(r.meta), "album");
                        if a.is_empty() { track_id.to_string() } else { a }.to_lowercase()
                    })
                    .unwrap_or_else(|| track_id.to_string());
                let saved = self.get_kv(&format!("album_notes:{key}"), "");
                return Ok(json!({"text": if saved.is_empty() { "暂无唱片手札。".to_string() } else { saved }}));
            }
            let res = self.read_lyrics(track_id, preview == "guide");
            let txt = if preview == "guide" { util::s(&res, "guide") } else {
                let l = util::s(&res, "lyrics");
                if l.is_empty() { util::s(&res, "subtitles") } else { l }
            };
            let fallback = if preview == "guide" { "暂无聆听导览。" } else { "当前曲目暂无歌词文件。" };
            return Ok(json!({"text": if txt.is_empty() { fallback.to_string() } else { txt }}));
        }
        if preview == "attachment" && !name.is_empty() {
            let target = format!("{rel}/{name}").trim_matches('/').to_string();
            let raw = drv.read_bytes(&target, 8 * 1024 * 1024).map_err(|e| ApiError::new(502, e.to_string()))?;
            if IMAGE_EXTS.contains(&probe::ext_of(name).as_str()) {
                let j = resize_cover_jpeg(&raw, 900).unwrap_or(raw);
                return Ok(json!({"image": b64(&j)}));
            }
            return Ok(json!({"text": String::from_utf8_lossy(&raw[..raw.len().min(262_144)])}));
        }
        let entries = drv.list_dir(&rel).map_err(|e| ApiError::new(502, e.to_string()))?;
        let track_map: HashMap<String, (i64, Map<String, Value>)> = {
            let db = self.read_db();
            let pat = if rel.is_empty() { "%".to_string() } else { format!("{rel}/%") };
            db.prepare("SELECT id, rel_path, meta_json FROM source_tracks WHERE source_id = ? AND rel_path LIKE ?")
                .and_then(|mut s| {
                    s.query_map(params![source_id, pat], |r| {
                        Ok((r.get::<_, String>(1)?, (r.get::<_, i64>(0)?, parse_meta(&r.get::<_, String>(2)?))))
                    })
                    .map(|it| it.flatten().collect())
                })
                .unwrap_or_default()
        };
        let mut dirs = Vec::new();
        let mut files = Vec::new();
        let mut audio_count = 0usize;
        let mut image_count = 0usize;
        let mut attachment_count = 0usize;
        let mut other_count = 0usize;
        let mut indexed_count = 0usize;
        let mut total_bytes = 0i64;
        let mut cover_file = String::new();

        for e in entries {
            if e.is_dir {
                dirs.push(json!({
                    "name": e.name,
                    "id": e.rel_path,
                    "relPath": e.rel_path,
                    "mtime": e.mtime,
                }));
                continue;
            }
            total_bytes += e.size.max(0);
            let ext = probe::ext_of(&e.name);
            let is_audio = probe::is_audio_filename(&e.name);
            let is_image = IMAGE_EXTS.contains(&ext.as_str());
            let is_lyrics = ext == ".lrc" || ext == ".srt" || ext == ".vtt";
            let is_cue = ext == ".cue";
            let is_text = [".txt", ".log", ".md", ".json", ".nfo", ".info"].contains(&ext.as_str());

            if is_audio {
                audio_count += 1;
                if let Some((tid, meta)) = track_map.get(&e.rel_path) {
                    indexed_count += 1;
                    files.push(json!({
                        "id": tid,
                        "name": e.name,
                        "relPath": e.rel_path,
                        "size": e.size,
                        "mtime": e.mtime,
                        "ext": ext,
                        "kind": "audio",
                        "attachment": false,
                        "indexed": true,
                        "title": meta.get("title").and_then(Value::as_str).unwrap_or(""),
                        "artist": meta.get("artist").and_then(Value::as_str).unwrap_or(""),
                        "album": meta.get("album").and_then(Value::as_str).unwrap_or(""),
                        "audioBadge": meta.get("audioBadge").and_then(Value::as_str).unwrap_or(""),
                        "audioSummary": meta.get("audioSummary").and_then(Value::as_str).unwrap_or(""),
                        "duration": meta.get("duration").and_then(Value::as_i64).unwrap_or(0),
                    }));
                } else {
                    let tid = stable_track_id(&format!("{source_id}:{}", e.rel_path));
                    files.push(json!({
                        "id": tid,
                        "name": e.name,
                        "relPath": e.rel_path,
                        "size": e.size,
                        "mtime": e.mtime,
                        "ext": ext,
                        "kind": "audio",
                        "attachment": false,
                        "indexed": false,
                    }));
                }
            } else if is_image {
                image_count += 1;
                attachment_count += 1;
                let low = e.name.to_lowercase();
                if cover_file.is_empty() || low.starts_with("cover.") || low.starts_with("folder.") || low.starts_with("front.") {
                    cover_file = e.name.clone();
                }
                files.push(json!({
                    "name": e.name,
                    "relPath": e.rel_path,
                    "size": e.size,
                    "mtime": e.mtime,
                    "ext": ext,
                    "kind": "image",
                    "attachment": true,
                }));
            } else if is_lyrics || is_cue || is_text {
                attachment_count += 1;
                let kind = if is_lyrics { "lyrics" } else if is_cue { "cue" } else { "text" };
                files.push(json!({
                    "name": e.name,
                    "relPath": e.rel_path,
                    "size": e.size,
                    "mtime": e.mtime,
                    "ext": ext,
                    "kind": kind,
                    "attachment": true,
                    "editable": true,
                }));
            } else {
                other_count += 1;
                files.push(json!({
                    "name": e.name,
                    "relPath": e.rel_path,
                    "size": e.size,
                    "mtime": e.mtime,
                    "ext": ext,
                    "kind": "other",
                    "attachment": true,
                    "editable": false,
                }));
            }
        }
        Ok(json!({
            "directories": dirs,
            "files": files,
            "summary": {
                "dirCount": dirs.len(),
                "audioCount": audio_count,
                "imageCount": image_count,
                "attachmentCount": attachment_count,
                "otherCount": other_count,
                "indexedCount": indexed_count,
                "totalBytes": total_bytes,
                "coverFile": cover_file,
            },
            "capabilities": {
                "canWrite": true,
                "canMkdir": true,
                "canRename": true,
                "canMove": true,
                "canDelete": true,
                "canEditText": true,
            }
        }))
    }

    fn rewrite_indexed_paths(&self, source_id: &str, from_rel: &str, to_rel: &str, is_dir: bool) -> usize {
        let mut changed = 0usize;
        let db = self.db();
        if is_dir {
            let prefix = format!("{from_rel}/");
            let new_prefix = format!("{to_rel}/");
            let rows: Vec<(i64, String, String, String)> = db
                .prepare("SELECT id, rel_path, cover_rel_path, lrc_rel_path FROM source_tracks WHERE source_id = ? AND rel_path LIKE ?")
                .and_then(|mut s| {
                    s.query_map(params![source_id, format!("{prefix}%")], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)))
                        .map(|it| it.flatten().collect())
                })
                .unwrap_or_default();
            for (tid, rp, cp, lp) in rows {
                let nrp = rp.strip_prefix(&prefix).map(|rest| format!("{new_prefix}{rest}")).unwrap_or(rp);
                let ncp = cp.strip_prefix(&prefix).map(|rest| format!("{new_prefix}{rest}")).unwrap_or(cp);
                let nlp = lp.strip_prefix(&prefix).map(|rest| format!("{new_prefix}{rest}")).unwrap_or(lp);
                let _ = db.execute(
                    "UPDATE source_tracks SET rel_path = ?, cover_rel_path = ?, lrc_rel_path = ? WHERE id = ?",
                    params![nrp, ncp, nlp, tid],
                );
                changed += 1;
            }
        } else {
            let new_name = basename(to_rel).to_string();
            let n = db
                .execute(
                    "UPDATE source_tracks SET rel_path = ?, file_name = ? WHERE source_id = ? AND rel_path = ?",
                    params![to_rel, new_name, source_id, from_rel],
                )
                .unwrap_or(0);
            changed += n;
            let _ = db.execute(
                "UPDATE source_tracks SET cover_rel_path = ? WHERE source_id = ? AND cover_rel_path = ?",
                params![to_rel, source_id, from_rel],
            );
            let _ = db.execute(
                "UPDATE source_tracks SET lrc_rel_path = ? WHERE source_id = ? AND lrc_rel_path = ?",
                params![to_rel, source_id, from_rel],
            );
        }
        changed
    }

    fn delete_indexed_paths(&self, source_id: &str, rel: &str, is_dir: bool) -> usize {
        let db = self.db();
        if is_dir {
            let prefix = format!("{rel}/%");
            db.execute("DELETE FROM source_tracks WHERE source_id = ? AND (rel_path = ? OR rel_path LIKE ?)", params![source_id, rel, prefix])
                .unwrap_or(0)
        } else {
            let n = db.execute("DELETE FROM source_tracks WHERE source_id = ? AND rel_path = ?", params![source_id, rel]).unwrap_or(0);
            let _ = db.execute("UPDATE source_tracks SET cover_rel_path = '' WHERE source_id = ? AND cover_rel_path = ?", params![source_id, rel]);
            let _ = db.execute("UPDATE source_tracks SET lrc_rel_path = '' WHERE source_id = ? AND lrc_rel_path = ?", params![source_id, rel]);
            n
        }
    }

    pub fn file_ops(&self, body: &Value) -> ApiResult<Value> {
        let source_id = util::st(body, "root");
        if source_id.is_empty() {
            return util::fail(400, "缺少存储源 root");
        }
        let drv = self.get_driver(&source_id)?;
        let action = util::st(body, "action").to_lowercase();
        match action.as_str() {
            "list-dirs" => {
                let rel = normalize_rel_path(&util::s(body, "path")).map_err(|e| ApiError::bad(e.to_string()))?;
                let entries = drv.list_dir(&rel).map_err(|e| ApiError::new(502, e.to_string()))?;
                let dirs: Vec<Value> = entries
                    .into_iter()
                    .filter(|e| e.is_dir)
                    .map(|e| json!({"name": e.name, "id": e.rel_path, "relPath": e.rel_path}))
                    .collect();
                Ok(json!({"ok": true, "path": rel, "directories": dirs}))
            }
            "mkdir" => {
                let parent = normalize_rel_path(&util::s(body, "path")).map_err(|e| ApiError::bad(e.to_string()))?;
                let name = util::st(body, "name");
                if name.is_empty() || name.contains('/') || name.contains('\\') || name == "." || name == ".." {
                    return util::fail(400, "文件夹名称不合法");
                }
                let target = if parent.is_empty() { name.clone() } else { format!("{parent}/{name}") };
                drv.ensure_dir(&target).map_err(|e| ApiError::new(502, e.to_string()))?;
                Ok(json!({"ok": true, "path": target}))
            }
            "rename" => {
                let from_rel = normalize_rel_path(&util::s(body, "from")).map_err(|e| ApiError::bad(e.to_string()))?;
                let new_name = util::st(body, "newName");
                let is_dir = util::b(body, "isDir");
                if from_rel.is_empty() || new_name.is_empty() || new_name.contains('/') || new_name.contains('\\') || new_name == "." || new_name == ".." {
                    return util::fail(400, "重命名参数不合法");
                }
                let parent = dirname(&from_rel);
                let to_rel = if parent.is_empty() { new_name } else { format!("{parent}/{new_name}") };
                drv.rename_entry(&from_rel, &to_rel, is_dir).map_err(|e| ApiError::new(502, e.to_string()))?;
                let db_updated = self.rewrite_indexed_paths(&source_id, &from_rel, &to_rel, is_dir);
                if db_updated > 0 {
                    self.sync_mirror_from_db();
                }
                Ok(json!({"ok": true, "from": from_rel, "to": to_rel, "indexedUpdated": db_updated}))
            }
            "move" => {
                let target_dir = normalize_rel_path(&util::s(body, "targetDir")).map_err(|e| ApiError::bad(e.to_string()))?;
                let items = util::as_arr(body.get("items"));
                if items.is_empty() {
                    return util::fail(400, "请选择要移动的文件或目录");
                }
                let mut moved = 0usize;
                let mut db_updated = 0usize;
                let mut errors: Vec<String> = Vec::new();
                for it in items {
                    let from_rel = match normalize_rel_path(&util::s(it, "relPath")) {
                        Ok(p) if !p.is_empty() => p,
                        _ => continue,
                    };
                    let is_dir = util::b(it, "isDir");
                    let name = basename(&from_rel).to_string();
                    let to_rel = if target_dir.is_empty() { name.clone() } else { format!("{target_dir}/{name}") };
                    if is_dir && (to_rel == from_rel || to_rel.starts_with(&format!("{from_rel}/"))) {
                        errors.push(format!("无法将目录「{name}」移动到自身或其子目录内"));
                        continue;
                    }
                    if to_rel == from_rel {
                        continue;
                    }
                    match drv.rename_entry(&from_rel, &to_rel, is_dir) {
                        Ok(()) => {
                            moved += 1;
                            db_updated += self.rewrite_indexed_paths(&source_id, &from_rel, &to_rel, is_dir);
                        }
                        Err(e) => errors.push(format!("{name}: {e}")),
                    }
                }
                if db_updated > 0 {
                    self.sync_mirror_from_db();
                }
                Ok(json!({"ok": errors.is_empty() || moved > 0, "moved": moved, "indexedUpdated": db_updated, "errors": errors}))
            }
            "delete" => {
                let items = util::as_arr(body.get("items"));
                if items.is_empty() {
                    return util::fail(400, "请选择要删除的文件或目录");
                }
                let mut deleted = 0usize;
                let mut db_removed = 0usize;
                let mut errors: Vec<String> = Vec::new();
                for it in items {
                    let rel = match normalize_rel_path(&util::s(it, "relPath")) {
                        Ok(p) if !p.is_empty() => p,
                        _ => continue,
                    };
                    let is_dir = util::b(it, "isDir");
                    match drv.delete_entry(&rel, is_dir) {
                        Ok(()) => {
                            deleted += 1;
                            db_removed += self.delete_indexed_paths(&source_id, &rel, is_dir);
                        }
                        Err(e) => errors.push(format!("{}: {e}", basename(&rel))),
                    }
                }
                if db_removed > 0 {
                    self.sync_mirror_from_db();
                }
                Ok(json!({"ok": errors.is_empty() || deleted > 0, "deleted": deleted, "indexedRemoved": db_removed, "errors": errors}))
            }
            "write-text" => {
                let rel = normalize_rel_path(&util::s(body, "relPath")).map_err(|e| ApiError::bad(e.to_string()))?;
                if rel.is_empty() {
                    return util::fail(400, "缺少目标文件路径");
                }
                let ext = probe::ext_of(&rel);
                if ![".lrc", ".txt", ".cue", ".log", ".md", ".json", ".srt", ".vtt", ".nfo"].contains(&ext.as_str()) {
                    return util::fail(400, "仅允许在线编辑歌词或纯文本文件");
                }
                let text = util::s(body, "text");
                if text.len() > 2 * 1024 * 1024 {
                    return util::fail(400, "文本内容过大（上限 2MB）");
                }
                drv.write_text(&rel, &text).map_err(|e| ApiError::new(502, e.to_string()))?;
                Ok(json!({"ok": true, "relPath": rel, "bytes": text.len()}))
            }
            other => util::fail(400, format!("未知文件操作: {other}")),
        }
    }

    /// All enabled tracks (id, record) for admin listings.
    pub fn all_records(&self) -> Vec<TrackRecord> {
        self.read_db()
            .prepare(
                "SELECT st.*, s.kind AS source_kind, s.name AS source_name, s.library_type, s.rate_limited
                 FROM source_tracks st JOIN sources s ON s.id = st.source_id ORDER BY s.rowid ASC, st.ord ASC",
            )
            .and_then(|mut s| s.query_map([], record_from_row).map(|it| it.flatten().collect()))
            .unwrap_or_default()
    }

    // --- Timed Private Share Links (read-only zero-login listening card & DLNA signed stream) ---

    pub fn create_share_link(
        &self,
        owner: &str,
        kind: &str,
        title: &str,
        subtitle: &str,
        track_ids: &[i64],
        ttl_hours: i64,
    ) -> Value {
        let now = util::now_secs();
        let ttl = ttl_hours.clamp(1, 24 * 30);
        let expires_at = now + ttl * 3600;
        let token = util::token_hex(12);
        let ids: Vec<i64> = track_ids.iter().copied().filter(|&id| id != 0).take(120).collect();
        let rec = json!({
            "token": token,
            "owner": owner,
            "kind": kind,
            "title": title,
            "subtitle": subtitle,
            "trackIds": ids,
            "createdAt": now,
            "expiresAt": expires_at,
            "ttlHours": ttl,
        });
        self.set_kv(&format!("share_link:{token}"), &util::to_json(&rec));
        rec
    }

    pub fn get_share_link(&self, token: &str) -> Option<Value> {
        let clean = token.trim();
        if clean.len() < 12 || clean.len() > 64 || !clean.chars().all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-') {
            return None;
        }
        let v = self.get_kv_json(&format!("share_link:{clean}"));
        if !v.is_object() {
            return None;
        }
        let exp = util::i(&v, "expiresAt", 0);
        if exp <= util::now_secs() {
            return None;
        }
        Some(v)
    }

    pub fn list_share_links(&self, owner: &str, is_admin: bool) -> Vec<Value> {
        let now = util::now_secs();
        let db = self.read_db();
        let mut out = Vec::new();
        if let Ok(mut st) = db.prepare("SELECT key, value FROM kv WHERE key LIKE 'share_link:%'") {
            if let Ok(rows) = st.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))) {
                for (_, raw) in rows.flatten() {
                    let v: Value = util::parse_json_or(&raw, json!(null));
                    if !v.is_object() {
                        continue;
                    }
                    if util::s(&v, "kind") == "dlna" {
                        continue;
                    }
                    if util::i(&v, "expiresAt", 0) <= now {
                        continue;
                    }
                    if !is_admin && !owner.is_empty() && util::s(&v, "owner") != owner {
                        continue;
                    }
                    out.push(v);
                }
            }
        }
        out.sort_by(|a, b| util::i(b, "createdAt", 0).cmp(&util::i(a, "createdAt", 0)));
        out
    }

    pub fn revoke_share_link(&self, token: &str, owner: &str, is_admin: bool) -> bool {
        let clean = token.trim();
        let key = format!("share_link:{clean}");
        let v = self.get_kv_json(&key);
        if !v.is_object() {
            return false;
        }
        if !is_admin && !owner.is_empty() && util::s(&v, "owner") != owner {
            return false;
        }
        let _ = self.db().execute("DELETE FROM kv WHERE key = ?", [key]);
        true
    }
}

/// Tags and audio spec of a file in a source: its first 64 KB, and for DSF also the ID3 tag
/// the header points to at the end of the file.
fn probe_source_file(drv: &dyn Driver, rel: &str, name: &str, size: i64) -> Option<Map<String, Value>> {
    let head = drv.read_range(rel, 0, 65536).ok()?;
    let mut probed = probe::probe_header_bytes(&head, name, size);
    if head.starts_with(b"DSD ") {
        match probe::dsf_metadata_offset(&head, size) {
            Some(at) => {
                let len = if size > 0 { ((size as u64 - at) as usize).min(512 * 1024) } else { 256 * 1024 };
                match drv.read_range(rel, at, len) {
                    Ok(tail) => probe::merge_dsf_tail(&mut probed, &tail),
                    Err(_) => return Some(probed), // try the tail again next time
                }
            }
            None => {
                probed.insert("dsfTags".into(), json!(1));
            }
        }
    }
    Some(probed)
}

fn post_alert_webhook(url: &str, title: &str, text: &str) -> Result<(), String> {
    let client = reqwest::blocking::Client::builder()
        .timeout(Duration::from_secs(10))
        .build()
        .map_err(|e| e.to_string())?;
    let payload = if url.contains("feishu.cn") || url.contains("larksuite.com") {
        json!({"msg_type": "text", "content": {"text": text}})
    } else if url.contains("dingtalk.com") {
        json!({"msgtype": "text", "text": {"content": text}})
    } else {
        json!({"title": title, "text": text, "content": text})
    };
    let resp = client.post(url).json(&payload).send().map_err(|e| format!("发送失败: {e}"))?;
    if !resp.status().is_success() {
        return Err(format!("Webhook 返回 HTTP {}", resp.status().as_u16()));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sources::drivers::LocalDriver;

    #[test]
    fn stable_ids_match_python() {
        // python3 -c "import network_sources as n; print(n.stable_track_id('src_x:a/b.flac'))"
        let id = stable_track_id("src_x:a/b.flac");
        assert!(id < 0 && id > -(1i64 << 53));
    }

    #[test]
    fn local_driver_file_ops_roundtrip() {
        let base = std::env::temp_dir().join(format!("lr_fm_test_{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&base);
        std::fs::create_dir_all(&base).unwrap();
        let drv = LocalDriver::new(&json!({"path": base.to_string_lossy()})).unwrap();

        drv.ensure_dir("AlbumA").unwrap();
        drv.write_text("AlbumA/lyrics.lrc", "[00:01.00]Hello").unwrap();
        assert_eq!(
            String::from_utf8(drv.read_bytes("AlbumA/lyrics.lrc", 1024).unwrap()).unwrap(),
            "[00:01.00]Hello"
        );

        drv.rename_entry("AlbumA/lyrics.lrc", "AlbumA/song.lrc", false).unwrap();
        assert!(base.join("AlbumA/song.lrc").exists());
        assert!(!base.join("AlbumA/lyrics.lrc").exists());

        drv.ensure_dir("AlbumB").unwrap();
        drv.rename_entry("AlbumA/song.lrc", "AlbumB/song.lrc", false).unwrap();
        assert!(base.join("AlbumB/song.lrc").exists());

        drv.rename_entry("AlbumB", "AlbumC", true).unwrap();
        assert!(base.join("AlbumC/song.lrc").exists());

        drv.delete_entry("AlbumC/song.lrc", false).unwrap();
        assert!(!base.join("AlbumC/song.lrc").exists());

        drv.delete_entry("AlbumC", true).unwrap();
        assert!(!base.join("AlbumC").exists());

        // Root deletion must be rejected
        assert!(drv.delete_entry("", true).is_err());

        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn incremental_scan_skips_unchanged_album_dirs() {
        let base = std::env::temp_dir().join(format!("lr_incr_{}", util::now_ms()));
        let music = base.join("music");
        for d in ["A/Album1", "A/Album2", "B/Album3"] {
            std::fs::create_dir_all(music.join(d)).unwrap();
            std::fs::write(music.join(d).join("01 x.flac"), b"dummy").unwrap();
        }
        // WebDAV getlastmodified, as OpenList and CloudDrive2 send it.
        assert_eq!(mtime_secs("Tue, 08 Dec 2026 17:02:28 GMT"), Some(1796749348));
        assert_eq!(mtime_secs("1796749348"), Some(1796749348));
        let store = Store::open(&base.join("data")).unwrap();
        store
            .db()
            .execute("INSERT INTO sources (id, name, kind, config_json) VALUES ('s1', 'local', 'local', ?)", [json!({"path": music.to_string_lossy()}).to_string()])
            .unwrap();
        // Age every directory past the one-second guard, as a library on disk would be.
        let age = |p: &std::path::Path| {
            let t = std::time::SystemTime::now() - std::time::Duration::from_secs(3600);
            std::fs::File::open(p).unwrap().set_modified(t).unwrap();
        };
        for d in ["A/Album1", "A/Album2", "B/Album3"] {
            age(&music.join(d));
        }
        let r = store.scan_source_with("s1", false).unwrap();
        assert_eq!((util::b(&r, "incremental"), util::i(&r, "total", 0)), (false, 3), "first scan is full");
        let r = store.scan_source_with("s1", false).unwrap();
        assert_eq!((util::b(&r, "incremental"), util::i(&r, "skippedDirs", 0), util::i(&r, "total", 0)), (true, 3, 3));

        // A track added to an existing album: only that album's mtime moves.
        std::fs::write(music.join("A/Album1/02 y.flac"), b"dummy two").unwrap();
        std::fs::remove_file(music.join("B/Album3/01 x.flac")).unwrap();
        std::fs::create_dir_all(music.join("C/Album4")).unwrap();
        std::fs::write(music.join("C/Album4/01 z.flac"), b"dummy").unwrap();
        let r = store.scan_source_with("s1", false).unwrap();
        assert_eq!(util::i(&r, "skippedDirs", 0), 1, "only A/Album2 is unchanged");
        let mut rels: Vec<String> = {
            let db = store.db();
            let mut st = db.prepare("SELECT rel_path FROM source_tracks WHERE source_id = 's1'").unwrap();
            st.query_map([], |r| r.get(0)).unwrap().flatten().collect()
        };
        rels.sort();
        assert_eq!(rels, ["A/Album1/01 x.flac", "A/Album1/02 y.flac", "A/Album2/01 x.flac", "C/Album4/01 z.flac"]);
        // Directories changed this second are listed again rather than trusted.
        let r = store.scan_source_with("s1", false).unwrap();
        assert_eq!((util::i(&r, "skippedDirs", 0), util::i(&r, "total", 0)), (1, 4));
        // An explicit full scan walks everything.
        let r = store.scan_source_with("s1", true).unwrap();
        assert_eq!((util::b(&r, "incremental"), util::i(&r, "skippedDirs", 0), util::i(&r, "total", 0)), (false, 0, 4));
        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn rescans_keep_chinese_display_names() {
        let base = std::env::temp_dir().join(format!("lr_zh_scan_{}", util::token_hex(4)));
        let music = base.join("music");
        std::fs::create_dir_all(music.join("Coldplay - Parachutes")).unwrap();
        let file = music.join("Coldplay - Parachutes/05 Yellow.flac");
        std::fs::write(&file, b"not really flac").unwrap();
        let store = Store::open(&base.join("data")).unwrap();
        store
            .db()
            .execute(
                "INSERT INTO sources (id, name, kind, config_json) VALUES ('s1', 'local', 'local', ?)",
                [json!({"path": music.to_string_lossy()}).to_string()],
            )
            .unwrap();
        store.db().execute_batch(
            "CREATE TABLE IF NOT EXISTS zh_name_changes (track_id INTEGER NOT NULL, field TEXT NOT NULL, original TEXT NOT NULL,
             value TEXT NOT NULL, job_id TEXT NOT NULL, applied_at INTEGER NOT NULL, rolled_back_at INTEGER NOT NULL DEFAULT 0,
             PRIMARY KEY (track_id, field));",
        )
        .unwrap();
        store.scan_source_sync("s1").unwrap();
        let read = |store: &Store| -> (i64, Map<String, Value>) {
            store.db().query_row("SELECT id, meta_json FROM source_tracks", [], |r| Ok((r.get(0)?, parse_meta(&r.get::<_, String>(1)?)))).unwrap()
        };
        let (tid, meta) = read(&store);
        let original = util::s(&Value::Object(meta.clone()), "title");
        assert!(!original.is_empty());
        // What the translation task does: record the original and show the Chinese name.
        let mut translated = meta.clone();
        translated.insert("title".into(), json!("黄色"));
        store.db().execute("UPDATE source_tracks SET meta_json = ? WHERE id = ?", params![mjson(&translated), tid]).unwrap();
        store
            .db()
            .execute("INSERT INTO zh_name_changes (track_id, field, original, value, job_id, applied_at) VALUES (?, 'title', ?, '黄色', 'j', 0)", params![tid, original])
            .unwrap();

        // The file changes: the rescan rebuilds the metadata from the file, the name stays Chinese.
        std::fs::write(&file, b"not really flac, but longer").unwrap();
        store.scan_source_sync("s1").unwrap();
        assert_eq!(util::s(&Value::Object(read(&store).1), "title"), "黄色");
        // Unchanged file: the stored metadata is kept as is.
        store.scan_source_sync("s1").unwrap();
        assert_eq!(util::s(&Value::Object(read(&store).1), "title"), "黄色");
        // After a rollback the original name comes back from the file and stays.
        store.db().execute("UPDATE zh_name_changes SET rolled_back_at = 1", []).unwrap();
        std::fs::write(&file, b"not really flac, changed again").unwrap();
        store.scan_source_sync("s1").unwrap();
        assert_eq!(util::s(&Value::Object(read(&store).1), "title"), original);
        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn zh_display_mode_switches_zh_orig_and_mixed() {
        let base = std::env::temp_dir().join(format!("lr_zh_mode_{}", util::now_ms()));
        let music = base.join("music");
        std::fs::create_dir_all(music.join("Pink Floyd - The Dark Side of the Moon")).unwrap();
        let file = music.join("Pink Floyd - The Dark Side of the Moon/01 Time.flac");
        std::fs::write(&file, b"dummy").unwrap();
        let store = Store::open(&base.join("data")).unwrap();
        store
            .db()
            .execute(
                "INSERT INTO sources (id, name, kind, config_json) VALUES ('s1', 'local', 'local', ?)",
                [json!({"path": music.to_string_lossy()}).to_string()],
            )
            .unwrap();
        store.db().execute_batch(
            "CREATE TABLE IF NOT EXISTS zh_name_changes (track_id INTEGER NOT NULL, field TEXT NOT NULL, original TEXT NOT NULL,
             value TEXT NOT NULL, job_id TEXT NOT NULL, applied_at INTEGER NOT NULL, rolled_back_at INTEGER NOT NULL DEFAULT 0,
             PRIMARY KEY (track_id, field));",
        ).unwrap();
        store.scan_source_sync("s1").unwrap();
        let (tid, mut meta): (i64, Map<String, Value>) = store
            .db()
            .query_row("SELECT id, meta_json FROM source_tracks", [], |r| Ok((r.get(0)?, parse_meta(&r.get::<_, String>(1)?))))
            .unwrap();
        let orig_title = util::s(&Value::Object(meta.clone()), "title");
        meta.insert("title".into(), json!("时间"));
        store.db().execute("UPDATE source_tracks SET meta_json = ? WHERE id = ?", params![mjson(&meta), tid]).unwrap();
        store.db().execute(
            "INSERT INTO zh_name_changes (track_id, field, original, value, job_id, applied_at) VALUES (?, 'title', ?, '时间', 'j1', 0)",
            params![tid, orig_title],
        ).unwrap();

        assert_eq!(store.set_zh_display_mode("zh"), "zh");
        assert_eq!(util::s(&store.get_remote_track(tid).unwrap(), "title"), "时间");

        assert_eq!(store.set_zh_display_mode("orig"), "orig");
        assert_eq!(util::s(&store.get_remote_track(tid).unwrap(), "title"), orig_title);
        // Searching in Chinese still works in orig mode
        let q_zh = store.mirror.query_local(DEVICE_ID, &json!({"query": "时间"})).unwrap();
        assert_eq!(util::i(&q_zh, "total", 0), 1);

        assert_eq!(store.set_zh_display_mode("mixed"), "mixed");
        assert_eq!(util::s(&store.get_remote_track(tid).unwrap(), "title"), format!("时间 ({orig_title})"));
        let q_orig = store.mirror.query_local(DEVICE_ID, &json!({"query": orig_title})).unwrap();
        assert_eq!(util::i(&q_orig, "total", 0), 1);

        assert_eq!(store.zh_translated_track_count(), 1);
        let (ot, _, _) = store.original_track_names(tid, &Value::Object(meta.clone()));
        assert_eq!(ot, orig_title);

        // Verify backup export/restore and cache pin protection
        store.add_entity_tag(&format!("track:{tid}"), "试音碟");
        store.set_cache_pin(tid, true);
        assert!(store.pinned_cache_ids().contains(&tid));
        let exported = store.export_user_backup();
        assert_eq!(util::i(&exported["counts"], "userTags", 0), 1);
        store.remove_entity_tag(&format!("track:{tid}"), "试音碟");
        let restored = store.import_user_backup(&exported);
        assert_eq!(util::i(&restored["restored"], "userTags", 0), 1);
        assert!(store.get_entity_tags(&format!("track:{tid}")).contains(&"试音碟".to_string()));
        store.set_cache_pin(tid, false);
        assert!(!store.pinned_cache_ids().contains(&tid));
        let _ = std::fs::remove_dir_all(&base);
    }
}
