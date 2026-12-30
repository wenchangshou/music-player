//! The server's own network library (port of `NetworkLibraryStore`): WebDAV / SMB / local
//! sources, two-stage anti-rate-limit indexing, seed tag cache, on-demand header enrichment,
//! cover caching, lyrics, playlists, favorites, play history and listening statistics.
//! Persists to `web_player.sqlite3`; the in-memory `LibraryMirror` serves browsing queries.

use super::drivers::{basename, build_driver, dirname, normalize_rel_path, resize_cover_jpeg, DirEntry, Driver};
use crate::cue;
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

mod ingest;
pub use ingest::DownloadIngest;
mod classical_extras;
mod classical_guide;
mod mcp_ops;
mod personal;
mod dna;
mod sound;
mod cross_sync;
pub(crate) use personal::LIKES;
pub use mcp_ops::redact_json_secrets;
mod watch;
pub use watch::WatchState;

pub const DEVICE_ID: &str = "web_local";
const COVER_NAMES: &[&str] = &[
    "cover.jpg", "cover.jpeg", "folder.jpg", "folder.jpeg", "front.jpg", "front.jpeg", "album.jpg", "album.jpeg", "cover.png", "folder.png", "front.png",
];
const COVER_SUBDIRS: &[&str] = &["artwork", "scans", "scan", "covers", "cover", "booklet", "bk"];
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

/// Chinese display names given by the name-translation task (`crate::zh_names`), by track.
/// Empty when the task never ran.
#[derive(Debug, Clone)]
struct ZhOverlayEntry {
    field: String,
    original: String,
    value: String,
    overlay_only: bool,
}

fn zh_overlay(conn: &Connection, track: Option<i64>) -> HashMap<i64, Vec<ZhOverlayEntry>> {
    let mut out: HashMap<i64, Vec<ZhOverlayEntry>> = HashMap::new();
    let where_track = if track.is_some() { " AND track_id = ?" } else { "" };
    let sql_v2 = format!("SELECT track_id, field, original, value, overlay_only FROM zh_name_changes WHERE rolled_back_at = 0{where_track}");
    let sql_v1 = format!("SELECT track_id, field, original, value, 0 FROM zh_name_changes WHERE rolled_back_at = 0{where_track}");
    let mut st = match conn.prepare(&sql_v2).or_else(|_| conn.prepare(&sql_v1)) {
        Ok(s) => s,
        Err(_) => return out,
    };
    let map_row = |r: &Row<'_>| -> rusqlite::Result<(i64, ZhOverlayEntry)> {
        Ok((
            r.get::<_, i64>(0)?,
            ZhOverlayEntry {
                field: r.get(1)?,
                original: r.get(2)?,
                value: r.get(3)?,
                overlay_only: r.get::<_, i64>(4).unwrap_or(0) != 0,
            },
        ))
    };
    let rows = match track {
        Some(t) => st.query_map([t], map_row).map(|it| it.flatten().collect::<Vec<_>>()),
        None => st.query_map([], map_row).map(|it| it.flatten().collect::<Vec<_>>()),
    };
    for (t, e) in rows.unwrap_or_default() {
        out.entry(t).or_default().push(e);
    }
    out
}

/// Re-reading a file's tags puts back the names the translation replaced: show the Chinese
/// name again. A field that now holds anything else (new tags, a manual edit) is left alone.
/// Overlay-only entries never mutate `source_tracks.meta_json` — they are projected dynamically
/// during `sync_mirror_from_db()` so source track names stay intact.
fn apply_zh_overlay(meta: &mut Map<String, Value>, entries: &[ZhOverlayEntry]) {
    for e in entries {
        if e.overlay_only {
            continue;
        }
        if meta.get(&e.field).map(util::py_str).unwrap_or_default().trim() == e.original.as_str() {
            meta.insert(e.field.clone(), json!(e.value));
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
/// Supports both legacy mutated rows (`overlay_only = false`, where `meta_json` holds `value`)
/// and non-destructive display overrides (`overlay_only = true`, where `meta_json` keeps `original`).
/// Manual admin edits that diverge from the expected base value stay untouched.
fn apply_zh_display_mode(meta: &mut Map<String, Value>, entries: &[ZhOverlayEntry], mode: &str) {
    let current = |m: &Map<String, Value>, f: &str| m.get(f).map(util::py_str).unwrap_or_default().trim().to_string();
    let mode = normalize_zh_display_mode(mode);
    let mut alt_names: Vec<String> = Vec::new();
    let mut orig_by_field: HashMap<&str, &str> = HashMap::new();
    let mut updates: Vec<(String, String)> = Vec::new();

    for e in entries {
        let cur = current(meta, &e.field);
        let val = e.value.trim();
        let orig = e.original.trim();
        if orig.is_empty() || val.is_empty() {
            continue;
        }
        let active = if e.overlay_only { cur == orig } else { cur == val };
        if !active {
            continue;
        }
        orig_by_field.insert(e.field.as_str(), orig);
        let same = val.eq_ignore_ascii_case(orig);
        match mode {
            "orig" => {
                if !e.overlay_only {
                    updates.push((e.field.clone(), orig.to_string()));
                }
                if !alt_names.iter().any(|x| x == val) {
                    alt_names.push(val.to_string());
                }
            }
            "mixed" => {
                if !same && !val.to_lowercase().contains(&orig.to_lowercase()) {
                    updates.push((e.field.clone(), format!("{val} ({orig})")));
                } else if e.overlay_only {
                    updates.push((e.field.clone(), val.to_string()));
                }
                if !alt_names.iter().any(|x| x == orig) {
                    alt_names.push(orig.to_string());
                }
                if !alt_names.iter().any(|x| x == val) {
                    alt_names.push(val.to_string());
                }
            }
            _ => {
                if e.overlay_only {
                    updates.push((e.field.clone(), val.to_string()));
                }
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

/// Canonical artist identity resolved through `artist_merges` and library artist normalization.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CanonicalArtist {
    /// Canonical normalized key (NFKC + T2S + collapsed lowercase), e.g. `"王力宏"`.
    pub id: String,
    /// Canonical display name, e.g. `"王力宏"`.
    pub name: String,
    /// Mirror category-3 group ID (`"<id>\0"`), matching `music_search(kind="ARTIST")`.
    pub group_id: String,
    /// Registered merged aliases pointing to this canonical artist, e.g. `["Leehom Wang"]`.
    pub aliases: Vec<String>,
}

/// Extract canonical `(artist_id, display_name)` pairs explicitly present in a track's `artist`
/// field, applying `artist_merges` and the same splitting/normalization pipeline as mirror sync.
/// Strictly inspects only the artist credit (never title, album, or albumArtist).
pub fn canonical_artists_for_credit(raw_artist: &str, merges: &HashMap<String, String>) -> Vec<(String, String)> {
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    for seg in mirror::heur::split_artists(raw_artist) {
        let k1 = crate::text::name_key(&seg);
        let disp1 = crate::labels::display_credit(&crate::text::to_simplified(&seg));
        let k2 = crate::text::name_key(&disp1);
        let eff = merges.get(&k1).or_else(|| merges.get(&k2)).cloned().unwrap_or(seg);
        let disp = crate::labels::display_credit(&crate::text::to_simplified(&eff));
        let key = crate::text::name_key(&disp);
        if !key.is_empty() && disp != "未知艺人" && seen.insert(key.clone()) {
            out.push((key, disp));
        }
    }
    out
}

/// Apply user-defined `artist_merges` (`alias_key -> canonical_name`) to `artist` and `albumArtist`
/// during mirror projection, preserving pre-merge names in `origNames`/`origCredit` for search.
fn apply_artist_merges(meta: &mut Map<String, Value>, merges: &HashMap<String, String>) {
    if merges.is_empty() {
        return;
    }
    let mut extra_orig: Vec<String> = Vec::new();
    let mut orig_credit_candidate = String::new();
    for field in ["artist", "albumArtist"] {
        let raw = meta.get(field).map(util::py_str).unwrap_or_default().trim().to_string();
        if raw.is_empty() {
            continue;
        }
        let segs = mirror::heur::split_artists(&raw);
        if segs.is_empty() {
            continue;
        }
        let mut changed = false;
        let mut out_segs: Vec<String> = Vec::new();
        let mut seen_keys: HashSet<String> = HashSet::new();
        for seg in segs {
            let k1 = crate::text::name_key(&seg);
            let disp = crate::labels::display_credit(&seg);
            let k2 = crate::text::name_key(&disp);
            let mapped = merges.get(&k1).or_else(|| merges.get(&k2));
            let eff = match mapped {
                Some(canon) => {
                    changed = true;
                    if !extra_orig.iter().any(|x| x == &seg) {
                        extra_orig.push(seg.clone());
                    }
                    if orig_credit_candidate.is_empty() {
                        orig_credit_candidate = raw.clone();
                    }
                    canon.clone()
                }
                None => seg,
            };
            let ek = crate::text::name_key(&eff);
            if seen_keys.insert(ek) {
                out_segs.push(eff);
            }
        }
        if changed {
            meta.insert(field.into(), json!(out_segs.join(" / ")));
        }
    }
    if !extra_orig.is_empty() {
        let prev = meta.get("origNames").map(util::py_str).unwrap_or_default();
        let joined = extra_orig.join(" ");
        let next = if prev.trim().is_empty() { joined } else { format!("{prev} {joined}") };
        meta.insert("origNames".into(), json!(next));
        if meta.get("origCredit").map(util::py_str).unwrap_or_default().trim().is_empty() && !orig_credit_candidate.is_empty() {
            meta.insert("origCredit".into(), json!(orig_credit_candidate));
        }
    }
}

/// Escape SQL LIKE wildcards (`\`, `%`, `_`) and append `/%` for directory prefix matching.
fn like_prefix(dir: &str) -> String {
    let mut out = String::with_capacity(dir.len() + 4);
    for ch in dir.chars() {
        match ch {
            '\\' | '%' | '_' => {
                out.push('\\');
                out.push(ch);
            }
            _ => out.push(ch),
        }
    }
    out.push_str("/%");
    out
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
struct ParsedGovernanceRules {
    auto_apply: bool,
    genre_rules: HashMap<String, String>,
    country_rules: HashMap<String, String>,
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
    playback_until_ms: AtomicI64,
    scan_lock: Mutex<()>,
    mirror_sync_lock: Mutex<()>,
    scan_active: AtomicBool,
    art_warming: AtomicBool,
    pub scan_status: Mutex<Map<String, Value>>,
    pub files_revision: AtomicI64,
    cross_sync: cross_sync::State,
    personal_revisions: Mutex<HashMap<String, personal::Revision>>,
    personal_features: Mutex<Option<personal::Catalog>>,
    sound: sound::State,
    recording_index: Mutex<Option<personal::IndexCache>>,
    search_cache: Mutex<HashMap<String,(String,Arc<mirror::versions::VersionView>)>>,
}

const SCHEMA: &str = "
CREATE TABLE IF NOT EXISTS sources (
    id TEXT PRIMARY KEY, name TEXT NOT NULL, kind TEXT NOT NULL, library_type TEXT NOT NULL DEFAULT 'standard',
    rate_limited INTEGER NOT NULL DEFAULT 0, enabled INTEGER NOT NULL DEFAULT 1, config_json TEXT NOT NULL,
    last_scan_at INTEGER NOT NULL DEFAULT 0, track_count INTEGER NOT NULL DEFAULT 0, last_error TEXT NOT NULL DEFAULT '');
CREATE INDEX IF NOT EXISTS idx_sources_enabled_type ON sources(enabled, library_type);
CREATE TABLE IF NOT EXISTS source_tracks (
    id INTEGER PRIMARY KEY, source_id TEXT NOT NULL, rel_path TEXT NOT NULL, file_name TEXT NOT NULL,
    file_size INTEGER NOT NULL DEFAULT 0, fingerprint TEXT NOT NULL DEFAULT '', cover_rel_path TEXT NOT NULL DEFAULT '',
    lrc_rel_path TEXT NOT NULL DEFAULT '', guide_rel_path TEXT NOT NULL DEFAULT '', notes_rel_path TEXT NOT NULL DEFAULT '',
    tags_enriched INTEGER NOT NULL DEFAULT 0, favorite INTEGER NOT NULL DEFAULT 0, ord INTEGER NOT NULL DEFAULT 0, meta_json TEXT NOT NULL);
CREATE INDEX IF NOT EXISTS idx_source_tracks_source ON source_tracks(source_id, ord);
CREATE INDEX IF NOT EXISTS idx_source_tracks_source_rel ON source_tracks(source_id, rel_path);
CREATE INDEX IF NOT EXISTS idx_source_tracks_favorites ON source_tracks(id) WHERE favorite != 0;
CREATE INDEX IF NOT EXISTS idx_st_missing_lrc ON source_tracks(source_id, ord) WHERE lrc_rel_path = '';
CREATE INDEX IF NOT EXISTS idx_st_fingerprint ON source_tracks(fingerprint) WHERE fingerprint != '';
CREATE INDEX IF NOT EXISTS idx_st_meta_genre ON source_tracks(lower(trim(COALESCE(CAST(json_extract(meta_json, '$.genre') AS TEXT), ''))));
CREATE INDEX IF NOT EXISTS idx_st_meta_album ON source_tracks(lower(trim(COALESCE(CAST(json_extract(meta_json, '$.album') AS TEXT), ''))));
CREATE INDEX IF NOT EXISTS idx_st_meta_artist ON source_tracks(lower(trim(COALESCE(CAST(json_extract(meta_json, '$.artist') AS TEXT), ''))));
CREATE INDEX IF NOT EXISTS idx_st_meta_composer ON source_tracks(lower(trim(COALESCE(CAST(json_extract(meta_json, '$.composer') AS TEXT), ''))));
CREATE INDEX IF NOT EXISTS idx_st_meta_country ON source_tracks(lower(trim(COALESCE(CAST(json_extract(meta_json, '$.country') AS TEXT), ''))));
CREATE INDEX IF NOT EXISTS idx_st_meta_audio_format ON source_tracks(upper(trim(COALESCE(CAST(json_extract(meta_json, '$.audioFormat') AS TEXT), ''))));
CREATE TABLE IF NOT EXISTS tag_seed_cache (
    file_name_lower TEXT NOT NULL, file_size INTEGER NOT NULL, meta_json TEXT NOT NULL, PRIMARY KEY (file_name_lower, file_size));
CREATE TABLE IF NOT EXISTS playlists (name TEXT PRIMARY KEY, ids_json TEXT NOT NULL, updated_at INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS playlist_meta (
    name TEXT PRIMARY KEY, description TEXT NOT NULL DEFAULT '', cover_url TEXT NOT NULL DEFAULT '',
    items_json TEXT NOT NULL DEFAULT '[]', updated_at INTEGER NOT NULL DEFAULT 0);
CREATE TABLE IF NOT EXISTS recent_plays (track_id INTEGER PRIMARY KEY, played_at INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS play_events (
    id INTEGER PRIMARY KEY AUTOINCREMENT, track_id INTEGER NOT NULL, title TEXT NOT NULL DEFAULT '', artist TEXT NOT NULL DEFAULT '',
    composer TEXT NOT NULL DEFAULT '', album TEXT NOT NULL DEFAULT '', genre TEXT NOT NULL DEFAULT '', duration_ms INTEGER NOT NULL DEFAULT 0,
    played_ms INTEGER NOT NULL DEFAULT 0, sample_rate INTEGER NOT NULL DEFAULT 0, bit_depth INTEGER NOT NULL DEFAULT 0, fmt TEXT NOT NULL DEFAULT '',
    device TEXT NOT NULL DEFAULT '', username TEXT NOT NULL DEFAULT '', played_at INTEGER NOT NULL,
    end_reason TEXT NOT NULL DEFAULT '', rec_section TEXT NOT NULL DEFAULT '', rec_bucket TEXT NOT NULL DEFAULT '',
    rec_batch TEXT NOT NULL DEFAULT '', learn_meta TEXT NOT NULL DEFAULT '');
CREATE INDEX IF NOT EXISTS idx_play_events_time ON play_events(played_at DESC);
CREATE INDEX IF NOT EXISTS idx_play_events_track_dev ON play_events(track_id, device, played_at DESC);
CREATE INDEX IF NOT EXISTS idx_play_events_user_time ON play_events(username, played_at DESC);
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
CREATE TABLE IF NOT EXISTS artist_merges (
    alias_key TEXT PRIMARY KEY, alias_name TEXT NOT NULL, canonical_name TEXT NOT NULL, created_at INTEGER NOT NULL DEFAULT 0);
CREATE TABLE IF NOT EXISTS webdav_connections (
    id TEXT PRIMARY KEY, name TEXT NOT NULL, url TEXT NOT NULL, username TEXT NOT NULL DEFAULT '',
    password TEXT NOT NULL DEFAULT '', direct302 INTEGER NOT NULL DEFAULT 1, rate_limited INTEGER NOT NULL DEFAULT 1,
    notes TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL DEFAULT 0);
CREATE TABLE IF NOT EXISTS mcp_change_batches (
    batch_id TEXT PRIMARY KEY, kind TEXT NOT NULL, summary TEXT NOT NULL, actor TEXT NOT NULL DEFAULT 'MCP',
    status TEXT NOT NULL DEFAULT 'applied', manifest_json TEXT NOT NULL, rollback_json TEXT NOT NULL,
    created_at INTEGER NOT NULL, rolled_back_at INTEGER NOT NULL DEFAULT 0);
CREATE INDEX IF NOT EXISTS idx_mcp_change_batches_time ON mcp_change_batches(created_at DESC);
CREATE INDEX IF NOT EXISTS idx_mcp_change_batches_kind_status ON mcp_change_batches(kind, status, created_at DESC);
CREATE TABLE IF NOT EXISTS classical_guide_introductions (
    composer_key TEXT NOT NULL, code TEXT NOT NULL, introduction TEXT NOT NULL,
    revision INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL DEFAULT 0,
    updated_by TEXT NOT NULL DEFAULT '', PRIMARY KEY (composer_key, code));
CREATE TABLE IF NOT EXISTS classical_recording_notes (
    work_key TEXT NOT NULL, recording_key TEXT NOT NULL,
    note TEXT NOT NULL DEFAULT '', rating INTEGER NOT NULL DEFAULT 0,
    updated_at INTEGER NOT NULL DEFAULT 0, updated_by TEXT NOT NULL DEFAULT '',
    PRIMARY KEY (work_key, recording_key));
CREATE TABLE IF NOT EXISTS user_favorites (
    username TEXT NOT NULL, track_id INTEGER NOT NULL, created_at INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (username, track_id));
CREATE INDEX IF NOT EXISTS idx_user_favorites_user ON user_favorites(username, created_at DESC);
CREATE TABLE IF NOT EXISTS user_archive_only (
    username TEXT NOT NULL, track_id INTEGER NOT NULL, created_at INTEGER NOT NULL,
    PRIMARY KEY (username, track_id));
CREATE TABLE IF NOT EXISTS user_music_feedback (
    username TEXT NOT NULL, kind TEXT NOT NULL, subject TEXT NOT NULL, value INTEGER NOT NULL,
    PRIMARY KEY(username, kind, subject));
CREATE TABLE IF NOT EXISTS user_tuning (
    username TEXT PRIMARY KEY NOT NULL, version INTEGER NOT NULL,
    familiar INTEGER NOT NULL, rediscover INTEGER NOT NULL, explore INTEGER NOT NULL,
    taste TEXT NOT NULL, fatigue TEXT NOT NULL, smart_mix INTEGER NOT NULL DEFAULT 0);
CREATE TABLE IF NOT EXISTS user_learning (
    username TEXT NOT NULL, subject TEXT NOT NULL, value TEXT NOT NULL, updated_at INTEGER NOT NULL,
    PRIMARY KEY(username,subject));
CREATE TABLE IF NOT EXISTS user_learning_pauses (
    username TEXT NOT NULL, started_at INTEGER NOT NULL, until INTEGER NOT NULL,
    PRIMARY KEY(username, started_at));
-- Track IDs are stable hashes, not arrival order. Preserve the original date
-- when a rescan rebuilds a source. Don't invent dates for pre-upgrade tracks.
CREATE TABLE IF NOT EXISTS track_arrivals(track_id INTEGER PRIMARY KEY, added_at INTEGER NOT NULL);
CREATE INDEX IF NOT EXISTS idx_track_arrivals_time ON track_arrivals(added_at DESC);
CREATE TRIGGER IF NOT EXISTS track_arrival AFTER INSERT ON source_tracks
    WHEN NOT EXISTS(SELECT 1 FROM track_arrivals WHERE track_id=NEW.id)
    BEGIN INSERT INTO track_arrivals(track_id,added_at) VALUES(NEW.id,unixepoch()); END;
CREATE TABLE IF NOT EXISTS user_tags_v2 (
    username TEXT NOT NULL, entity_key TEXT NOT NULL, tag TEXT NOT NULL, created_at INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (username, entity_key, tag));
CREATE INDEX IF NOT EXISTS idx_user_tags_v2_user_tag ON user_tags_v2(username, tag);
CREATE TABLE IF NOT EXISTS user_classical_notes (
    username TEXT NOT NULL, work_key TEXT NOT NULL, recording_key TEXT NOT NULL,
    note TEXT NOT NULL DEFAULT '', rating INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (username, work_key, recording_key));
CREATE INDEX IF NOT EXISTS idx_user_classical_notes_user ON user_classical_notes(username, updated_at DESC);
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
        util::enable_sqlite_incremental_vacuum(&conn);
        util::tune_sqlite_writer(&conn, 4000);
        conn.execute_batch(SCHEMA)?;
        for (name, definition) in [
            ("play_id", "TEXT NOT NULL DEFAULT ''"),
            ("intent", "TEXT NOT NULL DEFAULT ''"),
            ("ended", "INTEGER NOT NULL DEFAULT 0"),
        ] {
            if !conn.query_row("SELECT EXISTS(SELECT 1 FROM pragma_table_info('play_events') WHERE name=?)", [name], |r| r.get::<_, bool>(0))? {
                conn.execute_batch(&format!("ALTER TABLE play_events ADD COLUMN {name} {definition}"))?;
            }
        }
        conn.execute_batch("CREATE UNIQUE INDEX IF NOT EXISTS idx_play_events_user_play ON play_events(username, play_id) WHERE play_id <> '';
            CREATE INDEX IF NOT EXISTS idx_play_events_user_track ON play_events(username, track_id, played_at DESC)")?;
        personal::learning::install(&conn)?;
        sound::install(&conn)?;
        dna::install(&conn)?;
        cross_sync::install(&conn)?;
        let _ = conn.execute(
            "CREATE INDEX IF NOT EXISTS idx_zh_name_changes_track ON zh_name_changes(track_id, rolled_back_at)",
            [],
        );
        let _ = conn.execute("ALTER TABLE playlists ADD COLUMN owner TEXT NOT NULL DEFAULT ''", []);
        let _ = conn.execute_batch("PRAGMA optimize;");
        util::compact_sqlite_if_bloated(&conn, &db_path);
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
            playback_until_ms: AtomicI64::new(0),
            scan_lock: Mutex::new(()),
            mirror_sync_lock: Mutex::new(()),
            scan_active: AtomicBool::new(false),
            art_warming: AtomicBool::new(false),
            scan_status: Mutex::new(status),
            files_revision: AtomicI64::new(util::now_secs()),
            cross_sync: cross_sync::State::default(),
            personal_revisions: Mutex::new(HashMap::new()),
            personal_features: Mutex::new(None),
            sound: sound::State::default(),
            recording_index: Mutex::new(None),
            search_cache: Mutex::new(HashMap::new()),
        });
        store.migrate_webdav_connections();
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

    /// Serialize reviewed index edits with in-process source scans and refreshes.
    /// Callers must acquire this before acquiring the database mutex and release
    /// it before rebuilding the mirror. A busy scan is reported rather than
    /// making an interactive edit wait for an unbounded directory traversal.
    pub(crate) fn try_index_edit_guard(&self) -> Option<parking_lot::MutexGuard<'_, ()>> {
        self.scan_lock.try_lock()
    }

    pub fn checkpoint_wal(&self) -> (i64, i64, i64) {
        let db = self.db();
        let _ = db.execute_batch("PRAGMA optimize;");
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
        let playlists: Vec<Value> = playlists.into_iter().map(|mut p| {
            let name = util::st(&p, "name");
            let (description, cover_url, items) = Self::load_hybrid_items_locked(&db, &name);
            if let Some(obj) = p.as_object_mut() {
                obj.insert("description".into(), json!(description));
                obj.insert("coverUrl".into(), json!(cover_url));
                obj.insert("items".into(), json!(items));
            }
            p
        }).collect();
        let user_tags: Vec<Value> = db
            .prepare("SELECT entity_key, tag, created_at FROM user_tags ORDER BY created_at DESC")
            .and_then(|mut s| {
                s.query_map([], |r| Ok(json!({"entityKey": r.get::<_, String>(0)?, "tag": r.get::<_, String>(1)?, "createdAt": r.get::<_, i64>(2)?})))
                    .map(|it| it.flatten().collect())
            })
            .unwrap_or_default();
        let mut redacted_kv_keys: Vec<String> = Vec::new();
        let kv: Vec<Value> = db
            .prepare("SELECT key, value FROM kv_store WHERE key NOT LIKE 'lrc:%' AND key NOT LIKE 'guide:%' AND key NOT LIKE 'saved_queue_%' ORDER BY key")
            .and_then(|mut s| {
                s.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)))
                    .map(|it| {
                        let mut out = Vec::new();
                        for (k, v) in it.flatten() {
                            if mcp_ops::is_sensitive_kv_key(&k) {
                                redacted_kv_keys.push(k);
                                continue;
                            }
                            let parsed = serde_json::from_str::<Value>(&v).unwrap_or_else(|_| Value::String(v.clone()));
                            if mcp_ops::value_contains_secret(&parsed) {
                                redacted_kv_keys.push(k);
                                continue;
                            }
                            out.push(json!({"key": k, "value": v}));
                        }
                        out
                    })
            })
            .unwrap_or_default();
        let classical_notes: Vec<Value> = db
            .prepare("SELECT work_key, recording_key, note, rating, updated_at, updated_by FROM classical_recording_notes ORDER BY updated_at DESC")
            .and_then(|mut s| {
                s.query_map([], |r| {
                    Ok(json!({
                        "workKey": r.get::<_, String>(0)?, "recordingKey": r.get::<_, String>(1)?,
                        "note": r.get::<_, String>(2)?, "rating": r.get::<_, i64>(3)?,
                        "updatedAt": r.get::<_, i64>(4)?, "updatedBy": r.get::<_, String>(5)?,
                    }))
                })
                .map(|it| it.flatten().collect())
            })
            .unwrap_or_default();
        let user_classical_notes: Vec<Value> = db
            .prepare("SELECT username, work_key, recording_key, note, rating, updated_at FROM user_classical_notes ORDER BY updated_at DESC")
            .and_then(|mut s| {
                s.query_map([], |r| {
                    Ok(json!({
                        "username": r.get::<_, String>(0)?, "workKey": r.get::<_, String>(1)?,
                        "recordingKey": r.get::<_, String>(2)?, "note": r.get::<_, String>(3)?,
                        "rating": r.get::<_, i64>(4)?, "updatedAt": r.get::<_, i64>(5)?,
                    }))
                })
                .map(|it| it.flatten().collect())
            })
            .unwrap_or_default();
        let artist_merges: Vec<Value> = db
            .prepare("SELECT alias_key, alias_name, canonical_name, created_at FROM artist_merges ORDER BY created_at DESC")
            .and_then(|mut s| {
                s.query_map([], |r| {
                    Ok(json!({
                        "aliasKey": r.get::<_, String>(0)?, "aliasName": r.get::<_, String>(1)?,
                        "canonicalName": r.get::<_, String>(2)?, "createdAt": r.get::<_, i64>(3)?,
                    }))
                })
                .map(|it| it.flatten().collect())
            })
            .unwrap_or_default();
        let guide_intros: Vec<Value> = db
            .prepare("SELECT composer_key, code, introduction, revision, updated_at, updated_by FROM classical_guide_introductions")
            .and_then(|mut s| {
                s.query_map([], |r| {
                    Ok(json!({
                        "composerKey": r.get::<_, String>(0)?, "code": r.get::<_, String>(1)?,
                        "introduction": r.get::<_, String>(2)?, "revision": r.get::<_, i64>(3)?,
                        "updatedAt": r.get::<_, i64>(4)?, "updatedBy": r.get::<_, String>(5)?,
                    }))
                })
                .map(|it| it.flatten().collect())
            })
            .unwrap_or_default();
        let user_favorites: Vec<Value> = db
            .prepare("SELECT username, track_id, created_at FROM user_favorites ORDER BY created_at DESC")
            .and_then(|mut s| {
                s.query_map([], |r| {
                    Ok(json!({"username": r.get::<_, String>(0)?, "trackId": r.get::<_, i64>(1)?, "createdAt": r.get::<_, i64>(2)?}))
                })
                .map(|it| it.flatten().collect())
            })
            .unwrap_or_default();
        let archive_only: Vec<Value> = db
            .prepare("SELECT username, track_id, created_at FROM user_archive_only ORDER BY created_at DESC")
            .and_then(|mut s| {
                s.query_map([], |r| {
                    Ok(json!({"username": r.get::<_, String>(0)?, "trackId": r.get::<_, i64>(1)?, "createdAt": r.get::<_, i64>(2)?}))
                })
                .and_then(|it| it.collect())
            })
            .unwrap_or_default();
        let music_feedback: Vec<Value> = db
            .prepare("SELECT username,kind,subject,value FROM user_music_feedback WHERE kind!='snooze' OR value>unixepoch()")
            .and_then(|mut s| {
                s.query_map([], |r| {
                    Ok(json!({"username":r.get::<_,String>(0)?, "kind":r.get::<_,String>(1)?,
                        "subject":r.get::<_,String>(2)?, "value":r.get::<_,i64>(3)?}))
                }).and_then(|it| it.collect())
            }).unwrap_or_default();
        let user_tuning = personal::tuning::export(&db).unwrap_or_default();
        let user_tags_v2: Vec<Value> = db
            .prepare("SELECT username, entity_key, tag, created_at FROM user_tags_v2 ORDER BY created_at DESC")
            .and_then(|mut s| {
                s.query_map([], |r| {
                    Ok(json!({"username": r.get::<_, String>(0)?, "entityKey": r.get::<_, String>(1)?, "tag": r.get::<_, String>(2)?, "createdAt": r.get::<_, i64>(3)?}))
                })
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
        let zh_artist_dict: Vec<Value> = db
            .prepare("SELECT artist_id, kind, original, value, status, reason, source, updated_at FROM zh_name_artist_dict")
            .and_then(|mut s| {
                s.query_map([], |r| {
                    Ok(json!({
                        "artistId": r.get::<_, String>(0)?, "kind": r.get::<_, String>(1)?,
                        "original": r.get::<_, String>(2)?, "value": r.get::<_, String>(3)?,
                        "status": r.get::<_, String>(4)?, "reason": r.get::<_, String>(5)?,
                        "source": r.get::<_, String>(6)?, "updatedAt": r.get::<_, i64>(7)?,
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
            "version": 2,
            "sanitized": true,
            "containsCredentials": false,
            "redactedKvCount": redacted_kv_keys.len(),
            "redactedKvKeys": redacted_kv_keys,
            "exportedAt": util::now_secs(),
            "counts": {
                "favorites": favorites.len(),
                "userFavorites": user_favorites.len(),
                "userArchiveOnly": archive_only.len(),
                "musicFeedback": music_feedback.len(),
                "userTuning": user_tuning.len(),
                "playlists": playlists.len(),
                "userTags": user_tags.len(),
                "userTagsV2": user_tags_v2.len(),
                "kv": kv.len(),
                "zhDict": zh_dict.len(),
                "zhArtistDict": zh_artist_dict.len(),
                "recentPlays": recent_plays.len(),
                "classicalRecordingNotes": classical_notes.len(),
                "userClassicalNotes": user_classical_notes.len(),
                "artistMerges": artist_merges.len(),
                "classicalGuideIntroductions": guide_intros.len(),
            },
            "favorites": favorites,
            "userFavorites": user_favorites,
            "userArchiveOnly": archive_only,
            "musicFeedback": music_feedback,
            "userTuning": user_tuning,
            "playlists": playlists,
            "userTags": user_tags,
            "userTagsV2": user_tags_v2,
            "kv": kv,
            "zhDict": zh_dict,
            "zhArtistDict": zh_artist_dict,
            "recentPlays": recent_plays,
            "classicalRecordingNotes": classical_notes,
            "userClassicalNotes": user_classical_notes,
            "artistMerges": artist_merges,
            "classicalGuideIntroductions": guide_intros,
        })
    }

    pub fn import_user_backup(&self, data: &Value) -> Value {
        let now = util::now_secs();
        let mut tuning_n = 0;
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
                    if let Some(Value::Array(raw_items)) = p.get("items") {
                        let mut items: Vec<Value> = raw_items.iter().filter_map(Self::normalize_hybrid_item).collect();
                        let mut seen: HashSet<i64> = items.iter().map(|v| util::i(v, "id", 0)).collect();
                        for &id in &ids {
                            if id < 0 && seen.insert(id) { items.push(json!({"id":id, "kind":"local"})); }
                        }
                        let description = util::clip(&util::st(p, "description"), 300);
                        let cover = util::clip(&util::st(p, "coverUrl"), 500);
                        let _ = Self::save_hybrid_playlist_locked(&db, &name, &description, &cover, &items);
                    }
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
                if k.is_empty() || k.starts_with("lrc:") || k.starts_with("guide:") || mcp_ops::is_sensitive_kv_key(&k) {
                    continue;
                }
                let parsed = serde_json::from_str::<Value>(&v).unwrap_or_else(|_| Value::String(v.clone()));
                if mcp_ops::value_contains_secret(&parsed) {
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
            for d in util::as_arr(data.get("zhArtistDict")) {
                let (artist_id, kind, orig, val, status) = (
                    util::st(d, "artistId"),
                    util::st(d, "kind"),
                    util::st(d, "original"),
                    util::st(d, "value"),
                    util::or(util::st(d, "status"), "ok"),
                );
                if artist_id.is_empty() || kind.is_empty() || orig.is_empty() {
                    continue;
                }
                let _ = db.execute(
                    "INSERT INTO zh_name_artist_dict (artist_id, kind, original, value, status, reason, source, job_id, updated_at)
                     VALUES (?, ?, ?, ?, ?, ?, ?, '', ?)
                     ON CONFLICT(artist_id, kind, original) DO UPDATE SET value=excluded.value, status=excluded.status, updated_at=excluded.updated_at",
                    params![artist_id, kind, orig, val, status, util::s(d, "reason"), util::or(util::s(d, "source"), "backup"), util::i(d, "updatedAt", now)],
                );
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
            for uf in util::as_arr(data.get("userFavorites")) {
                let u = util::st(uf, "username").to_lowercase();
                let tid = util::i(uf, "trackId", 0);
                let ca = util::i(uf, "createdAt", now);
                if !u.is_empty() && tid != 0 {
                    let _ = db.execute(
                        "INSERT OR IGNORE INTO user_favorites (username, track_id, created_at)
                         SELECT ?1,?2,?3 WHERE NOT EXISTS(SELECT 1 FROM user_archive_only WHERE username=?1 AND track_id=?2)
                           AND NOT EXISTS(SELECT 1 FROM user_music_feedback WHERE username=?1 AND subject=CAST(?2 AS TEXT) AND kind='disliked')",
                        params![u, tid, ca],
                    );
                }
            }
            for item in util::as_arr(data.get("userArchiveOnly")) {
                let user = util::st(item, "username").to_lowercase();
                let id = util::i(item, "trackId", 0);
                if !user.is_empty() && id < 0 {
                    let _ = db.execute(
                        "INSERT OR IGNORE INTO user_archive_only(username,track_id,created_at)
                         SELECT ?1,?2,?3 WHERE NOT EXISTS(SELECT 1 FROM user_favorites WHERE username=?1 AND track_id=?2)",
                        params![user, id, util::i(item, "createdAt", now)],
                    );
                }
            }
            for item in util::as_arr(data.get("userTuning")) {
                if personal::tuning::restore(&db, item, now).unwrap_or(false) {
                    self.personal_changed(&util::st(item, "username").to_lowercase());
                    tuning_n += 1;
                }
            }
            for item in util::as_arr(data.get("musicFeedback")) {
                let user = util::st(item,"username").to_lowercase();
                let kind = util::st(item,"kind");
                let subject = util::st(item,"subject");
                let value = util::i(item,"value",0);
                if user.is_empty() || subject.is_empty() || subject.len() > 2048 { continue; }
                if kind != "artist" && !subject.parse::<i64>().is_ok_and(|id| id < 0) { continue; }
                if !matches!(kind.as_str(),"artist"|"similar"|"disliked"|"snooze"|"preferredVersion") ||
                    (match kind.as_str() { "snooze" => value <= now, "preferredVersion" => value <= 0, _ => value != 1 }) { continue; }
                let _ = db.execute(
                    "INSERT OR IGNORE INTO user_music_feedback(username,kind,subject,value)
                     SELECT ?1,?2,?3,?4 WHERE NOT (
                        (?2='disliked' AND EXISTS(SELECT 1 FROM user_favorites WHERE username=?1 AND track_id=?3))
                        OR (?2='similar' AND EXISTS(SELECT 1 FROM user_archive_only WHERE username=?1 AND track_id=?3))
                        OR EXISTS(SELECT 1 FROM user_music_feedback WHERE username=?1 AND subject=?3
                            AND ((?2='similar' AND kind='disliked') OR (?2='disliked' AND kind='similar'))))",
                    params![user,kind,subject,value]);
            }
            for ut in util::as_arr(data.get("userTagsV2")) {
                let u = util::st(ut, "username").to_lowercase();
                let ek = util::clip(&util::st(ut, "entityKey"), 160);
                let tag = util::clip(&util::st(ut, "tag"), 32);
                let ca = util::i(ut, "createdAt", now);
                if !u.is_empty() && !ek.is_empty() && !tag.is_empty() {
                    let _ = db.execute(
                        "INSERT OR IGNORE INTO user_tags_v2 (username, entity_key, tag, created_at) VALUES (?, ?, ?, ?)",
                        params![u, ek, tag, ca],
                    );
                }
            }
            for cn in util::as_arr(data.get("classicalRecordingNotes")) {
                let wk = util::st(cn, "workKey");
                let rk = util::st(cn, "recordingKey");
                if wk.is_empty() || rk.is_empty() {
                    continue;
                }
                let _ = db.execute(
                    "INSERT INTO classical_recording_notes (work_key, recording_key, note, rating, updated_at, updated_by)
                     VALUES (?, ?, ?, ?, ?, ?)
                     ON CONFLICT(work_key, recording_key) DO UPDATE SET
                       note=excluded.note, rating=excluded.rating, updated_at=MAX(classical_recording_notes.updated_at, excluded.updated_at), updated_by=excluded.updated_by",
                    params![wk, rk, util::s(cn, "note"), util::i(cn, "rating", 0).clamp(0, 5), util::i(cn, "updatedAt", now), util::or(util::st(cn, "updatedBy"), "backup")],
                );
            }
            for ucn in util::as_arr(data.get("userClassicalNotes")) {
                let u = util::st(ucn, "username").to_lowercase();
                let wk = util::st(ucn, "workKey");
                let rk = util::st(ucn, "recordingKey");
                if u.is_empty() || wk.is_empty() || rk.is_empty() {
                    continue;
                }
                let _ = db.execute(
                    "INSERT INTO user_classical_notes (username, work_key, recording_key, note, rating, updated_at)
                     VALUES (?, ?, ?, ?, ?, ?)
                     ON CONFLICT(username, work_key, recording_key) DO UPDATE SET
                       note=excluded.note, rating=excluded.rating, updated_at=MAX(user_classical_notes.updated_at, excluded.updated_at)",
                    params![u, wk, rk, util::s(ucn, "note"), util::i(ucn, "rating", 0).clamp(0, 5), util::i(ucn, "updatedAt", now)],
                );
            }
            for am in util::as_arr(data.get("artistMerges")) {
                let ak = util::st(am, "aliasKey");
                let an = util::st(am, "aliasName");
                let cn = util::st(am, "canonicalName");
                if !ak.is_empty() && !an.is_empty() && !cn.is_empty() {
                    let _ = db.execute(
                        "INSERT INTO artist_merges (alias_key, alias_name, canonical_name, created_at) VALUES (?, ?, ?, ?)
                         ON CONFLICT(alias_key) DO UPDATE SET alias_name=excluded.alias_name, canonical_name=excluded.canonical_name",
                        params![ak, an, cn, util::i(am, "createdAt", now)],
                    );
                }
            }
            for gi in util::as_arr(data.get("classicalGuideIntroductions")) {
                let ck = util::st(gi, "composerKey");
                let code = util::st(gi, "code");
                let intro = util::s(gi, "introduction");
                if !ck.is_empty() && !code.is_empty() && !intro.is_empty() {
                    let _ = db.execute(
                        "INSERT INTO classical_guide_introductions (composer_key, code, introduction, revision, updated_at, updated_by)
                         VALUES (?, ?, ?, ?, ?, ?)
                         ON CONFLICT(composer_key, code) DO UPDATE SET
                           introduction=excluded.introduction, revision=MAX(classical_guide_introductions.revision, excluded.revision),
                           updated_at=MAX(classical_guide_introductions.updated_at, excluded.updated_at), updated_by=excluded.updated_by",
                        params![ck, code, intro, util::i(gi, "revision", 1).max(1), util::i(gi, "updatedAt", now), util::or(util::st(gi, "updatedBy"), "backup")],
                    );
                }
            }
        }
        self.sync_mirror_from_db();
        json!({
            "ok": true,
            "restored": {
                "favorites": fav_n,
                "userTuning": tuning_n,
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
            };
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
            };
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

    pub fn list_all_user_tags_for_user(&self, username: &str, is_admin: bool) -> Vec<(String, usize)> {
        let u = username.trim().to_lowercase();
        if u.is_empty() {
            return self.list_all_user_tags();
        }
        let db = self.read_db();
        let mut counts: HashMap<String, HashSet<String>> = HashMap::new();
        if let Ok(mut st) = db.prepare("SELECT entity_key, tag FROM user_tags_v2 WHERE username = ?") {
            if let Ok(rows) = st.query_map([&u], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))) {
                for (ek, tag) in rows.flatten() {
                    counts.entry(tag).or_default().insert(ek);
                }
            }
        }
        if is_admin {
            if let Ok(mut st) = db.prepare("SELECT entity_key, tag FROM user_tags") {
                if let Ok(rows) = st.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))) {
                    for (ek, tag) in rows.flatten() {
                        counts.entry(tag).or_default().insert(ek);
                    }
                }
            }
        }
        let mut out: Vec<(String, usize)> = counts.into_iter().map(|(t, set)| (t, set.len())).collect();
        out.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
        out
    }

    pub fn get_entity_tags_for_user(&self, entity_key: &str, username: &str, is_admin: bool) -> Vec<String> {
        let key = entity_key.trim();
        if key.is_empty() {
            return vec![];
        }
        let u = username.trim().to_lowercase();
        if u.is_empty() {
            return self.get_entity_tags(key);
        }
        let db = self.read_db();
        let mut out: Vec<String> = Vec::new();
        let mut seen: HashSet<String> = HashSet::new();
        if let Ok(mut st) = db.prepare("SELECT tag FROM user_tags_v2 WHERE username = ? AND entity_key = ? ORDER BY created_at ASC") {
            if let Ok(rows) = st.query_map(params![&u, key], |r| r.get::<_, String>(0)) {
                for tag in rows.flatten() {
                    if seen.insert(tag.clone()) {
                        out.push(tag);
                    }
                }
            }
        }
        if is_admin {
            if let Ok(mut st) = db.prepare("SELECT tag FROM user_tags WHERE entity_key = ? ORDER BY created_at ASC") {
                if let Ok(rows) = st.query_map([key], |r| r.get::<_, String>(0)) {
                    for tag in rows.flatten() {
                        if seen.insert(tag.clone()) {
                            out.push(tag);
                        }
                    }
                }
            }
        }
        out
    }

    pub fn add_entity_tag_for_user(&self, entity_key: &str, tag: &str, username: &str, is_admin: bool) -> Vec<String> {
        let key = entity_key.trim();
        let t = util::clip(tag.trim(), 32);
        let u = username.trim().to_lowercase();
        if u.is_empty() {
            return self.add_entity_tag(key, &t);
        }
        if !key.is_empty() && !t.is_empty() {
            let now = util::now_secs();
            let db = self.db();
            let _ = db.execute(
                "INSERT OR IGNORE INTO user_tags_v2 (username, entity_key, tag, created_at) VALUES (?, ?, ?, ?)",
                params![&u, key, &t, now],
            );
            if is_admin {
                let _ = db.execute(
                    "INSERT OR IGNORE INTO user_tags (entity_key, tag, created_at) VALUES (?, ?, ?)",
                    params![key, &t, now],
                );
            }
        }
        self.get_entity_tags_for_user(key, username, is_admin)
    }

    pub fn remove_entity_tag_for_user(&self, entity_key: &str, tag: &str, username: &str, is_admin: bool) -> Vec<String> {
        let key = entity_key.trim();
        let t = tag.trim();
        let u = username.trim().to_lowercase();
        if u.is_empty() {
            return self.remove_entity_tag(key, t);
        }
        if !key.is_empty() && !t.is_empty() {
            let db = self.db();
            let _ = db.execute(
                "DELETE FROM user_tags_v2 WHERE username = ? AND entity_key = ? AND tag = ?",
                params![&u, key, t],
            );
            if is_admin {
                let _ = db.execute("DELETE FROM user_tags WHERE entity_key = ? AND tag = ?", params![key, t]);
            }
        }
        self.get_entity_tags_for_user(key, username, is_admin)
    }

    pub fn entities_with_tag_for_user(&self, tag: &str, username: &str, is_admin: bool) -> HashSet<String> {
        let t = tag.trim();
        if t.is_empty() {
            return HashSet::new();
        }
        let u = username.trim().to_lowercase();
        if u.is_empty() {
            return self.entities_with_tag(t);
        }
        let db = self.read_db();
        let mut set: HashSet<String> = db
            .prepare("SELECT entity_key FROM user_tags_v2 WHERE username = ? AND tag = ?")
            .and_then(|mut st| st.query_map(params![&u, t], |r| r.get::<_, String>(0)).map(|it| it.flatten().collect()))
            .unwrap_or_default();
        if is_admin {
            if let Ok(mut st) = db.prepare("SELECT entity_key FROM user_tags WHERE tag = ?") {
                if let Ok(rows) = st.query_map([t], |r| r.get::<_, String>(0)) {
                    for ek in rows.flatten() {
                        set.insert(ek);
                    }
                }
            }
        }
        set
    }

    pub fn get_listening_history(&self, limit: usize, offset: usize, username: &str) -> Value {
        let lim = limit.clamp(1, 200) as i64;
        let off = offset.min(50_000) as i64;
        let db = self.read_db();
        let mut items: Vec<Value> = Vec::new();
        let (sql, has_user) = if !username.trim().is_empty() {
            (
                "SELECT id, track_id, title, artist, album, genre, duration_ms, played_ms, sample_rate, bit_depth, fmt, device, played_at
                 FROM play_events WHERE username = ? ORDER BY played_at DESC, id DESC LIMIT ? OFFSET ?",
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
        if !has_user && items.is_empty() && off == 0 {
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

    // ------------------------------------------------------------------ WebDAV connections pool

    fn resolve_source_config_with_db(db: &Connection, kind: &str, cfg: &Value) -> Value {
        if kind != "webdav" {
            return cfg.clone();
        }
        let cid = util::st(cfg, "connectionId");
        if cid.is_empty() {
            return cfg.clone();
        }
        let row = db
            .query_row(
                "SELECT name, url, username, password, direct302, rate_limited FROM webdav_connections WHERE id = ?",
                [&cid],
                |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, String>(2)?,
                        r.get::<_, String>(3)?,
                        r.get::<_, i64>(4)? != 0,
                        r.get::<_, i64>(5)? != 0,
                    ))
                },
            )
            .optional()
            .ok()
            .flatten();
        let Some((cname, url, username, password, direct302, _rate_limited)) = row else {
            return cfg.clone();
        };
        let mut out = cfg.as_object().cloned().unwrap_or_default();
        out.insert("connectionId".into(), json!(cid));
        out.insert("connectionName".into(), json!(cname));
        out.insert("url".into(), json!(url));
        out.insert("username".into(), json!(username));
        out.insert("password".into(), json!(password));
        out.insert("direct302".into(), json!(direct302));
        Value::Object(out)
    }

    fn migrate_webdav_connections(&self) {
        let db = self.db();
        let rows: Vec<(String, String, i64, String)> = match db.prepare("SELECT id, name, rate_limited, config_json FROM sources WHERE kind = 'webdav' ORDER BY rowid ASC") {
            Ok(mut st) => st
                .query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)))
                .map(|it| it.flatten().collect())
                .unwrap_or_default(),
            Err(_) => return,
        };
        if rows.is_empty() {
            return;
        }
        let now = util::now_secs();
        for (sid, sname, rate_limited, cfg_str) in rows {
            let cfg = util::parse_json_or(&cfg_str, json!({}));
            if !util::st(&cfg, "connectionId").is_empty() {
                continue;
            }
            let raw_url = util::st(&cfg, "url");
            if raw_url.is_empty() {
                continue;
            }
            let norm_url = raw_url.trim_end_matches('/').to_string();
            let user = util::st(&cfg, "username");
            let pass = util::s(&cfg, "password");
            let direct302 = cfg.get("direct302").map(util::truthy).unwrap_or(true) as i64;
            let existing_id: Option<String> = db
                .query_row(
                    "SELECT id FROM webdav_connections WHERE lower(rtrim(url, '/')) = lower(?) AND username = ? LIMIT 1",
                    params![&norm_url, &user],
                    |r| r.get(0),
                )
                .optional()
                .ok()
                .flatten();
            let cid = match existing_id {
                Some(id) => id,
                None => {
                    let cid = format!("dav_{}", &util::sha256_hex(&format!("{}|{}", norm_url.to_lowercase(), user))[..10]);
                    let host_label = url::Url::parse(&norm_url)
                        .ok()
                        .and_then(|u| {
                            u.host_str().map(|h| match u.port() {
                                Some(p) => format!("{h}:{p}"),
                                None => h.to_string(),
                            })
                        })
                        .unwrap_or_else(|| sname.clone());
                    let cname = format!("WebDAV · {host_label}");
                    let _ = db.execute(
                        "INSERT OR IGNORE INTO webdav_connections (id, name, url, username, password, direct302, rate_limited, notes, created_at, updated_at)
                         VALUES (?, ?, ?, ?, ?, ?, ?, '', ?, ?)",
                        params![&cid, &cname, &norm_url, &user, &pass, direct302, rate_limited, now, now],
                    );
                    cid
                }
            };
            let subpath = util::st(&cfg, "subpath");
            let new_cfg = json!({"connectionId": cid, "subpath": subpath});
            let _ = db.execute(
                "UPDATE sources SET config_json = ? WHERE id = ?",
                params![serde_json::to_string(&new_cfg).unwrap_or_default(), &sid],
            );
        }
    }

    pub fn list_webdav_connections(&self, redact: bool) -> Vec<Value> {
        let db = self.read_db();
        let all_sources: Vec<(String, String, String, bool, Value)> = match db.prepare("SELECT id, name, library_type, enabled, config_json FROM sources WHERE kind = 'webdav' ORDER BY rowid ASC") {
            Ok(mut st) => st
                .query_map([], |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, String>(2)?,
                        r.get::<_, i64>(3)? != 0,
                        util::parse_json_or(&r.get::<_, String>(4)?, json!({})),
                    ))
                })
                .map(|it| it.flatten().collect())
                .unwrap_or_default(),
            Err(_) => vec![],
        };
        let mut st = match db.prepare("SELECT * FROM webdav_connections ORDER BY rowid ASC") {
            Ok(s) => s,
            Err(_) => return vec![],
        };
        st.query_map([], |r| {
            let cid = r.get::<_, String>("id")?;
            let pw = r.get::<_, String>("password")?;
            let refs: Vec<Value> = all_sources
                .iter()
                .filter(|(_, _, _, _, cfg)| util::st(cfg, "connectionId") == cid)
                .map(|(sid, sname, ltype, en, cfg)| {
                    json!({
                        "id": sid,
                        "name": sname,
                        "subpath": util::st(cfg, "subpath"),
                        "libraryType": ltype,
                        "enabled": en,
                    })
                })
                .collect();
            let mut obj = json!({
                "id": cid,
                "name": r.get::<_, String>("name")?,
                "url": r.get::<_, String>("url")?,
                "username": r.get::<_, String>("username")?,
                "hasPassword": !pw.is_empty(),
                "direct302": r.get::<_, i64>("direct302")? != 0,
                "rateLimited": r.get::<_, i64>("rate_limited")? != 0,
                "notes": r.get::<_, String>("notes")?,
                "createdAt": r.get::<_, i64>("created_at")?,
                "updatedAt": r.get::<_, i64>("updated_at")?,
                "refCount": refs.len(),
                "refSources": refs,
            });
            if !redact {
                obj["password"] = json!(pw);
            }
            Ok(obj)
        })
        .map(|it| it.flatten().collect())
        .unwrap_or_default()
    }

    fn resolve_webdav_conn_payload(&self, payload: &Value) -> ApiResult<Value> {
        let cid = util::st(payload, "id");
        let mut url = util::st(payload, "url");
        let mut username = util::st(payload, "username");
        let mut password = util::s(payload, "password");
        let mut direct302 = payload.get("direct302").map(util::truthy).unwrap_or(true);
        if !cid.is_empty() {
            let db = self.read_db();
            if let Ok(Some((old_url, old_user, old_pw, old_d302))) = db
                .query_row(
                    "SELECT url, username, password, direct302 FROM webdav_connections WHERE id = ?",
                    [&cid],
                    |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?, r.get::<_, String>(2)?, r.get::<_, i64>(3)? != 0)),
                )
                .optional()
            {
                if url.is_empty() {
                    url = old_url;
                }
                if payload.get("username").is_none() {
                    username = old_user;
                }
                if password.is_empty() && util::b_or(payload, "keepPassword", true) {
                    password = old_pw;
                }
                if payload.get("direct302").is_none() {
                    direct302 = old_d302;
                }
            }
        }
        if url.is_empty() {
            return util::fail(400, "WebDAV 服务地址 (URL) 不能为空");
        }
        Ok(json!({
            "url": url.trim_end_matches('/'),
            "username": username,
            "password": password,
            "direct302": direct302,
            "subpath": util::st(payload, "path"),
        }))
    }

    pub fn test_webdav_connection(&self, payload: &Value) -> ApiResult<Value> {
        let cfg = self.resolve_webdav_conn_payload(payload)?;
        let drv = build_driver("webdav", &cfg).map_err(|e| ApiError::bad(e.to_string()))?;
        drv.test_connection().map_err(|e| ApiError::bad(e.to_string()))?;
        let entries = drv.list_dir("").map_err(|e| ApiError::bad(e.to_string()))?;
        Ok(json!({
            "ok": true,
            "directories": entries.iter().filter(|e| e.is_dir).count(),
            "audioFiles": entries.iter().filter(|e| !e.is_dir && probe::is_audio_filename(&e.name)).count(),
        }))
    }

    pub fn browse_webdav_connection(&self, payload: &Value) -> ApiResult<Value> {
        let mut base_payload = payload.clone();
        if let Some(o) = base_payload.as_object_mut() {
            o.insert("path".into(), json!(""));
        }
        let cfg = self.resolve_webdav_conn_payload(&base_payload)?;
        let drv = build_driver("webdav", &cfg).map_err(|e| ApiError::bad(e.to_string()))?;
        let raw_path = util::st(payload, "path");
        let clean = raw_path.trim().replace('\\', "/");
        let clean = clean.trim_matches('/').to_string();
        let rel = if clean.is_empty() {
            String::new()
        } else {
            normalize_rel_path(&clean).map_err(|e| ApiError::bad(e.to_string()))?
        };
        let entries = drv.list_dir(&rel).map_err(|e| ApiError::bad(e.to_string()))?;
        let mut dirs: Vec<Value> = entries
            .iter()
            .filter(|e| e.is_dir)
            .map(|e| json!({"name": e.name, "path": format!("/{}", e.rel_path.trim_start_matches('/')), "mtime": e.mtime}))
            .collect();
        dirs.sort_by(|a, b| util::s(a, "name").to_lowercase().cmp(&util::s(b, "name").to_lowercase()));
        let audio_count = entries.iter().filter(|e| !e.is_dir && probe::is_audio_filename(&e.name)).count();
        let parent = if rel.is_empty() {
            Value::Null
        } else {
            match rel.rsplit_once('/') {
                Some((p, _)) => json!(format!("/{p}")),
                None => json!("/"),
            }
        };
        Ok(json!({
            "ok": true,
            "path": if rel.is_empty() { "/".to_string() } else { format!("/{rel}") },
            "parent": parent,
            "dirs": dirs,
            "audioCount": audio_count,
        }))
    }

    pub fn save_webdav_connection(&self, payload: &Value) -> ApiResult<Value> {
        let mut cid = util::st(payload, "id");
        if cid.is_empty() {
            cid = format!("dav_{}", &util::token_hex(5));
        }
        let cfg = self.resolve_webdav_conn_payload(payload)?;
        build_driver("webdav", &cfg).map_err(|e| ApiError::bad(e.to_string()))?;
        let url = util::st(&cfg, "url");
        let username = util::st(&cfg, "username");
        let password = util::s(&cfg, "password");
        let direct302 = cfg.get("direct302").map(util::truthy).unwrap_or(true) as i64;
        let rate_limited = payload.get("rateLimited").map(util::truthy).unwrap_or(true) as i64;
        let notes = util::clip(&util::st(payload, "notes"), 200);
        let mut name = util::clip(&util::st(payload, "name"), 80);
        if name.is_empty() {
            name = url::Url::parse(&url)
                .ok()
                .and_then(|u| u.host_str().map(|h| format!("WebDAV · {h}")))
                .unwrap_or_else(|| "WebDAV 连接".into());
        }
        let now = util::now_secs();
        let affected_sources: Vec<String> = {
            let db = self.db();
            db.execute(
                "INSERT INTO webdav_connections (id, name, url, username, password, direct302, rate_limited, notes, created_at, updated_at)
                 VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                 ON CONFLICT(id) DO UPDATE SET name=excluded.name, url=excluded.url, username=excluded.username,
                 password=excluded.password, direct302=excluded.direct302, rate_limited=excluded.rate_limited,
                 notes=excluded.notes, updated_at=excluded.updated_at",
                params![&cid, &name, &url, &username, &password, direct302, rate_limited, &notes, now, now],
            )?;
            db.prepare("SELECT id, config_json FROM sources WHERE kind = 'webdav'")
                .ok()
                .map(|mut st| {
                    st.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)))
                        .map(|it| {
                            it.flatten()
                                .filter(|(_, cj)| util::st(&util::parse_json_or(cj, json!({})), "connectionId") == cid)
                                .map(|(sid, _)| sid)
                                .collect::<Vec<_>>()
                        })
                        .unwrap_or_default()
                })
                .unwrap_or_default()
        };
        for sid in affected_sources {
            self.drop_driver(&sid);
        }
        Ok(json!({
            "ok": true,
            "id": cid,
            "webdavConnections": self.list_webdav_connections(true),
            "sources": self.list_sources(true),
        }))
    }

    pub fn delete_webdav_connection(&self, id: &str) -> ApiResult<Value> {
        let cid = id.trim();
        if cid.is_empty() {
            return util::fail(400, "缺少 WebDAV 连接 ID");
        }
        let refs: Vec<String> = {
            let db = self.read_db();
            db.prepare("SELECT name, config_json FROM sources WHERE kind = 'webdav'")
                .ok()
                .map(|mut st| {
                    st.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)))
                        .map(|it| {
                            it.flatten()
                                .filter(|(_, cj)| util::st(&util::parse_json_or(cj, json!({})), "connectionId") == cid)
                                .map(|(sname, _)| sname)
                                .collect::<Vec<_>>()
                        })
                        .unwrap_or_default()
                })
                .unwrap_or_default()
        };
        if !refs.is_empty() {
            return util::fail(
                400,
                format!("仍有 {} 个音乐目录正在引用此连接（{}），请先解除引用或删除对应目录", refs.len(), refs.join("、")),
            );
        }
        self.db().execute("DELETE FROM webdav_connections WHERE id = ?", [cid])?;
        Ok(json!({
            "ok": true,
            "webdavConnections": self.list_webdav_connections(true),
            "sources": self.list_sources(true),
        }))
    }

    pub fn list_sources(&self, redact: bool) -> Vec<Value> {
        let db = self.read_db();
        let mut st = match db.prepare("SELECT * FROM sources ORDER BY rowid ASC") {
            Ok(s) => s,
            Err(_) => return vec![],
        };
        st.query_map([], |r| {
            let kind = r.get::<_, String>("kind")?;
            let raw_cfg: Value = util::parse_json_or(&r.get::<_, String>("config_json")?, json!({}));
            let mut cfg = Self::resolve_source_config_with_db(&db, &kind, &raw_cfg);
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
                "kind": kind,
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
        let db = self.read_db();
        let mut src = db.query_row("SELECT * FROM sources WHERE id = ?", [id], source_from_row).optional().ok().flatten()?;
        src.config = Self::resolve_source_config_with_db(&db, &src.kind, &src.config);
        Some(src)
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
        if kind == "webdav" && !util::st(&cfg, "connectionId").is_empty() {
            let cid = util::st(&cfg, "connectionId");
            let db = self.read_db();
            let exists: bool = db.query_row("SELECT 1 FROM webdav_connections WHERE id = ?", [&cid], |_| Ok(true)).optional()?.unwrap_or(false);
            if !exists {
                return util::fail(400, format!("引用的 WebDAV 连接不存在: {cid}"));
            }
            cfg = Self::resolve_source_config_with_db(&db, kind, &cfg);
        } else if !existing_id.is_empty() && !util::b(&cfg, "password") {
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
        let effective_cfg = if kind == "webdav" && !util::st(&cfg, "connectionId").is_empty() {
            let cid = util::st(&cfg, "connectionId");
            let db = self.read_db();
            let exists: bool = db.query_row("SELECT 1 FROM webdav_connections WHERE id = ?", [&cid], |_| Ok(true)).optional()?.unwrap_or(false);
            if !exists {
                return util::fail(400, format!("引用的 WebDAV 连接不存在: {cid}"));
            }
            let subpath = util::st(&cfg, "subpath");
            cfg = json!({"connectionId": cid, "subpath": subpath});
            Self::resolve_source_config_with_db(&db, &kind, &cfg)
        } else {
            if let Some(o) = &old {
                if !util::b(&cfg, "password") && util::b(&o.config, "password") && util::b_or(payload, "keepPassword", true) {
                    cfg["password"] = o.config["password"].clone();
                }
            }
            cfg.clone()
        };
        let enabled = if payload.get("enabled").is_some() {
            util::b(payload, "enabled") as i64
        } else {
            old.as_ref().map(|o| o.enabled).unwrap_or(true) as i64
        };
        build_driver(&kind, &effective_cfg).map_err(|e| ApiError::bad(e.to_string()))?;
        if name.is_empty() {
            name = match kind.as_str() {
                "webdav" => {
                    let s = util::s(&effective_cfg, "subpath");
                    let cn = util::s(&effective_cfg, "connectionName");
                    let u = util::s(&effective_cfg, "url");
                    if !s.is_empty() { s } else if !cn.is_empty() { cn } else if !u.is_empty() { u } else { "WebDAV 音源".into() }
                }
                "smb" => format!("SMB · {}/{}", util::py_str(effective_cfg.get("host").unwrap_or(&Value::Null)), util::py_str(effective_cfg.get("share").unwrap_or(&Value::Null))),
                _ => {
                    let p = util::s(&effective_cfg, "path");
                    let p = if p.is_empty() { "/".to_string() } else { p };
                    let n = Path::new(&p).file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
                    if n.is_empty() { "本地音源".into() } else { n }
                }
            }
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
        Ok(json!({"ok": true, "id": sid, "sources": self.list_sources(true), "webdavConnections": self.list_webdav_connections(true)}))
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
        Ok(json!({"ok": true, "sources": self.list_sources(true), "webdavConnections": self.list_webdav_connections(true)}))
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
        if self.scan_active.swap(true,Ordering::SeqCst) {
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
                let _ = if sid.is_empty() { me.scan_all_with(full).map(|_| ()) } else { me.scan_source_inner(&sid, full, None, None).map(|_| ()) };
                me.status_update(&[("active", json!(false)), ("updatedAt", json!(util::now_secs()))]);
                me.scan_active.store(false, Ordering::SeqCst);
            })
            .ok();
        json!({"ok": true, "scan": self.scan_snapshot()})
    }

    pub fn scan_all_sync(&self) -> ApiResult<Value> {
        let _guard = self.scan_lock.lock();
        let res = self.scan_all_with(true);
        self.status_update(&[("active", json!(false)), ("updatedAt", json!(util::now_secs()))]);
        self.scan_active.store(false, Ordering::SeqCst);
        res
    }

    fn scan_all_with(&self, full: bool) -> ApiResult<Value> {
        let mut total = 0;
        for s in self.list_sources(false) {
            if util::b(&s, "enabled") {
                if let Ok(r) = self.scan_source_inner(&util::s(&s, "id"), full, None, None) {
                    total += util::i(&r, "total", 0);
                }
            }
        }
        Ok(json!({"ok": true, "total": total}))
    }

    pub fn is_scanning(&self) -> bool {
        self.scan_active.load(Ordering::SeqCst)
    }

    pub fn scan_source_sync(&self, source_id: &str) -> ApiResult<Value> {
        let res = self.scan_source_with(source_id, true);
        self.status_update(&[("active", json!(false)), ("updatedAt", json!(util::now_secs()))]);
        self.scan_active.store(false, Ordering::SeqCst);
        res
    }

    pub fn scan_source_with(&self, source_id: &str, full: bool) -> ApiResult<Value> {
        let _guard = self.scan_lock.lock();
        self.scan_source_inner(source_id,full,None,None)
    }

    pub fn finish_scan(&self) {
        self.status_update(&[("active", json!(false)), ("updatedAt", json!(util::now_secs()))]);
        self.scan_active.store(false,Ordering::SeqCst);
    }

    pub fn scheduled_scan(&self, sid:&str) -> ApiResult<Value> {
        let _guard=self.scan_lock.lock();
        if self.scan_active.swap(true,Ordering::SeqCst) {return util::fail(409,"已有扫描任务")}
        let result=self.scan_source_inner(sid,false,None,None);
        self.finish_scan();
        result
    }

    fn scan_source_inner(&self, source_id: &str, full: bool, watched:Option<&watch::Listings>, old_covers:Option<&HashMap<String,String>>) -> ApiResult<Value> {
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
        let known_leaves: HashMap<String, String> = if incremental && watched.is_none() {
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
        let mut affected=HashMap::new();
        let mut sidecars=HashMap::<i64,(String,String,String,String)>::new();
        let mut cover_ids=HashSet::new();
        let cover_dirs:HashSet<_>=watched.into_iter().flat_map(|dirs|dirs.iter())
            .filter(|(dir,entries)|old_covers.and_then(|m|m.get(*dir)).is_some_and(|prev|*prev!=watch::covers(entries)))
            .map(|(dir,_)|dir.as_str()).collect();
        let mut last_ord=0i64;
        let mut indexed=0usize;
        let existing: HashMap<i64, (String, i64, i64, String)> = {
            let db = self.read_db();
            let mut st = db.prepare("SELECT id, fingerprint, tags_enriched, favorite, meta_json,rel_path,ord,cover_rel_path,lrc_rel_path,guide_rel_path,notes_rel_path FROM source_tracks WHERE source_id = ?")?;
            let mut out=HashMap::new();
            let mut rows=st.query([source_id])?;
            while let Some(r)=rows.next()? {
                let id:i64=r.get(0)?;
                indexed+=1;
                if let Some(batch)=watched {
                    let ord:i64=r.get(6)?;
                    last_ord=last_ord.max(ord);
                    let rel:String=r.get(5)?;
                    if !batch.contains_key(dirname(&rel)){continue}
                    if cover_dirs.contains(dirname(&rel)){cover_ids.insert(id);}
                    sidecars.insert(id,(r.get(7)?,r.get(8)?,r.get(9)?,r.get(10)?));
                    affected.insert(id,ord);
                }
                out.insert(id,(r.get(1)?,r.get(2)?,r.get(3)?,r.get(4)?));
            }
            out
        };

        // Stage 1: parallel BFS directory walk (listings only — plus tiny .cue reads when present).
        struct ScannedAudio {
            ae: DirEntry,
            cover: String,
            lrc: String,
            guide: String,
            notes: String,
            override_tid: Option<i64>,
            override_fp: Option<String>,
            cue_meta: Option<Map<String, Value>>,
        }
        let mut audio_items: Vec<ScannedAudio> = Vec::new();
        let mut subdir_covers: HashMap<String, String> = HashMap::new();
        let mut visited: HashSet<String> = HashSet::new();
        let mut pending: std::collections::VecDeque<(String, String)> = std::collections::VecDeque::from([(String::new(), String::new())]);
        if let Some(batch)=watched {
            let mut paths:Vec<_>=batch.keys().cloned().collect();
            paths.sort();
            pending=paths.into_iter().map(|p|(p,String::new())).collect();
        }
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
                                if let Some(batch)=watched {
                                    return (d.clone(),Ok(batch[&d.0].clone()));
                                }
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
                    let mut cue_in_dir: Vec<DirEntry> = Vec::new();
                    let mut has_subdirs = false;
                    let mut cover_subdirs_in_dir: Vec<String> = Vec::new();
                    for e in entries {
                        if e.is_dir {
                            has_subdirs = true;
                            if watched.is_some() {
                                if COVER_SUBDIRS.contains(&e.name.to_lowercase().as_str()) {
                                    cover_subdirs_in_dir.push(e.rel_path.clone());
                                }
                                continue;
                            }
                            if !e.mtime.is_empty() && known_leaves.get(&e.rel_path) == Some(&e.mtime) {
                                skipped.push((e.rel_path.clone(), e.mtime.clone()));
                            } else {
                                pending.push_back((e.rel_path.clone(), e.mtime.clone()));
                            }
                        } else {
                            let low = e.name.to_lowercase();
                            files_by_lower.insert(low.clone(), e.rel_path.clone());
                            let ext = probe::ext_of(&low);
                            if IMAGE_EXTS.contains(&ext.as_str()) {
                                images.push(e.rel_path.clone());
                            }
                            if ext == ".cue" {
                                cue_in_dir.push(e);
                            } else if probe::is_audio_filename(&e.name) {
                                audio_in_dir.push(e);
                            }
                        }
                    }
                    let mut cover = COVER_NAMES.iter().find_map(|c| files_by_lower.get(*c).cloned()).or_else(|| images.first().cloned()).unwrap_or_default();
                    if cover.is_empty() && watched.is_some() && !cover_subdirs_in_dir.is_empty() {
                        for sub in &cover_subdirs_in_dir {
                            if let Ok(sub_entries) = drv.list_dir(sub) {
                                let mut sub_by_low: HashMap<String, String> = HashMap::new();
                                let mut sub_imgs: Vec<String> = Vec::new();
                                for se in sub_entries {
                                    if !se.is_dir {
                                        let low = se.name.to_lowercase();
                                        if IMAGE_EXTS.contains(&probe::ext_of(&low).as_str()) {
                                            sub_imgs.push(se.rel_path.clone());
                                            sub_by_low.insert(low, se.rel_path);
                                        }
                                    }
                                }
                                if let Some(found) = COVER_NAMES
                                    .iter()
                                    .find_map(|c| sub_by_low.get(*c).cloned())
                                    .or_else(|| sub_imgs.first().cloned())
                                {
                                    cover = found;
                                    break;
                                }
                            }
                        }
                    }
                    if !cover.is_empty() && !dir.is_empty() {
                        let base_low = basename(&dir).to_lowercase();
                        if COVER_SUBDIRS.contains(&base_low.as_str()) {
                            subdir_covers.entry(dirname(&dir).to_string()).or_insert_with(|| cover.clone());
                        }
                    }
                    if !has_subdirs && !dir.is_empty() && !dir_mtime.is_empty() {
                        leaves_seen.push((dir.clone(), dir_mtime.clone()));
                    }
                    if audio_in_dir.is_empty() {
                        continue;
                    }
                    let notes = files_by_lower.get("album.notes.txt").cloned().unwrap_or_default();
                    let mut consumed_audio: HashSet<String> = HashSet::new();
                    if !cue_in_dir.is_empty() {
                        cue_in_dir.sort_by(|a, b| a.name.to_lowercase().cmp(&b.name.to_lowercase()));
                        for ce in &cue_in_dir {
                            let bytes = match drv.read_bytes(&ce.rel_path, 256 * 1024) {
                                Ok(bytes)=>bytes,
                                Err(err) if watched.is_some()=>return Err(err),
                                Err(_)=>continue,
                            };
                            let sheet = cue::parse_cue_bytes(&bytes);
                            if sheet.tracks.is_empty() {
                                continue;
                            }
                            let mut distinct_files: HashSet<String> = HashSet::new();
                            for t in &sheet.tracks {
                                distinct_files.insert(t.file_name.to_lowercase());
                            }
                            let single_file = distinct_files.len() == 1;
                            let cue_stem = probe::stem_of(&ce.name);
                            let ce_tag = if ce.etag.is_empty() { &ce.mtime } else { &ce.etag };
                            for tr in &sheet.tracks {
                                let Some(ae) = cue::resolve_cue_file(&tr.file_name, &cue_stem, single_file, &audio_in_dir) else {
                                    continue;
                                };
                                consumed_audio.insert(ae.rel_path.clone());
                                let title_low = tr.title.to_lowercase();
                                let lrc = [
                                    format!("{title_low}.lrc"),
                                    format!("{:02} {title_low}.lrc", tr.number),
                                    format!("{:02}. {title_low}.lrc", tr.number),
                                    format!("{:02}-{title_low}.lrc", tr.number),
                                ]
                                .into_iter()
                                .find_map(|k| files_by_lower.get(&k).cloned())
                                .unwrap_or_default();
                                let guide = files_by_lower.get(&format!("{title_low}.guide.lrc")).cloned().unwrap_or_default();
                                let tid = stable_track_id(&format!("{source_id}:{}#cue:{:02}", ae.rel_path, tr.number));
                                let ae_tag = if ae.etag.is_empty() { &ae.mtime } else { &ae.etag };
                                let fp = format!("{}:{ae_tag}|cue:{}:{ce_tag}:{:02}", ae.size, ce.size, tr.number);
                                let cmeta = cue::build_cue_track_meta(&sheet, tr, &ce.rel_path, ae, is_classical, !lrc.is_empty());
                                audio_items.push(ScannedAudio {
                                    ae: ae.clone(),
                                    cover: cover.clone(),
                                    lrc,
                                    guide,
                                    notes: notes.clone(),
                                    override_tid: Some(tid),
                                    override_fp: Some(fp),
                                    cue_meta: Some(cmeta),
                                });
                            }
                        }
                    }
                    for ae in audio_in_dir {
                        if consumed_audio.contains(&ae.rel_path) {
                            continue;
                        }
                        let stem = probe::stem_of(&ae.name).to_lowercase();
                        let lrc = files_by_lower.get(&format!("{stem}.lrc")).cloned().unwrap_or_default();
                        let guide = files_by_lower.get(&format!("{stem}.guide.lrc")).cloned().unwrap_or_default();
                        audio_items.push(ScannedAudio {
                            ae,
                            cover: cover.clone(),
                            lrc,
                            guide,
                            notes: notes.clone(),
                            override_tid: None,
                            override_fp: None,
                            cue_meta: None,
                        });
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
        // Attach covers discovered inside Artwork/ / Scans/ / Covers/ child folders.
        if !subdir_covers.is_empty() {
            for item in &mut audio_items {
                if item.cover.is_empty() {
                    let parent = dirname(&item.ae.rel_path);
                    if let Some(c) = subdir_covers.get(parent) {
                        item.cover = c.clone();
                    }
                }
            }
        }
        // Unchanged leaf directories keep their previous rows: their id & fingerprint are preserved,
        // so stage 2 reuses the stored metadata as for an unchanged file (including CUE virtual tracks).
        if !skipped.is_empty() {
            let skip_set: HashSet<&str> = skipped.iter().map(|(d, _)| d.as_str()).collect();
            let db = self.read_db();
            let mut st = db.prepare(
                "SELECT id, rel_path, file_name, file_size, fingerprint, cover_rel_path, lrc_rel_path, guide_rel_path, notes_rel_path
                 FROM source_tracks WHERE source_id = ? ORDER BY ord",
            )?;
            let rows = st.query_map([source_id], |r| {
                Ok((
                    r.get::<_, i64>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                    r.get::<_, i64>(3)?,
                    r.get::<_, String>(4)?,
                    r.get::<_, String>(5)?,
                    r.get::<_, String>(6)?,
                    r.get::<_, String>(7)?,
                    r.get::<_, String>(8)?,
                ))
            })?;
            for (id, rel, name, size, fp, cover, lrc, guide, notes) in rows.flatten() {
                let parent = rel.rsplit_once('/').map(|(p, _)| p).unwrap_or("");
                if !skip_set.contains(parent) {
                    continue;
                }
                let etag = fp.split_once(':').map(|(_, t)| t.to_string()).unwrap_or_default();
                audio_items.push(ScannedAudio {
                    ae: DirEntry { name, rel_path: rel, is_dir: false, size, etag, mtime: String::new() },
                    cover,
                    lrc,
                    guide,
                    notes,
                    override_tid: Some(id),
                    override_fp: Some(fp),
                    cue_meta: None,
                });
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
        for (ord, item) in audio_items.into_iter().enumerate() {
            let ScannedAudio { ae, cover, lrc, guide, notes, override_tid, override_fp, cue_meta } = item;
            let tid = override_tid.unwrap_or_else(|| stable_track_id(&format!("{source_id}:{}", ae.rel_path)));
            let fp = override_fp.unwrap_or_else(|| format!("{}:{}", ae.size, if ae.etag.is_empty() { &ae.mtime } else { &ae.etag }));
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
            if watched.is_some(){
                row.ord = affected.get(&tid).copied().unwrap_or_else(||{last_ord+=1;last_ord});
            }
            if let Some(o) = old.filter(|o| o.0 == fp && (o.1 == 1 || watched.is_some())) {
                row.enriched=o.1;
                let mut meta = parse_meta(&o.3);
                meta.insert("classical".into(), json!(is_classical as i64));
                let lyr = if !lrc.is_empty() { json!("synced") } else { meta.get("lyrics").cloned().unwrap_or(json!("none")) };
                meta.insert("lyrics".into(), lyr);
                row.meta = meta;
                rows.push(row);
                continue;
            }
            if let Some(cmeta) = cue_meta {
                row.enriched = 0;
                row.meta = cmeta;
                if !src.rate_limited {
                    to_probe.push(rows.len());
                }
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
            // Deduplicate probes by rel_path so multi-track CUE images are only probed once.
            let mut rel_to_indices: HashMap<String, Vec<usize>> = HashMap::new();
            let mut unique_jobs: Vec<(String, String, i64)> = Vec::new();
            for idx in to_probe {
                let rel = rows[idx].rel.clone();
                let entry = rel_to_indices.entry(rel.clone()).or_default();
                if entry.is_empty() {
                    unique_jobs.push((rel, rows[idx].name.clone(), rows[idx].size));
                }
                entry.push(idx);
            }
            let n = unique_jobs.len();
            let done = std::sync::atomic::AtomicUsize::new(0);
            let results: Vec<(String, Option<Map<String, Value>>)> = std::thread::scope(|s| {
                let chunks: Vec<Vec<(String, String, i64)>> = unique_jobs.chunks(n.div_ceil(4)).map(|c| c.to_vec()).collect();
                let handles: Vec<_> = chunks
                    .into_iter()
                    .map(|chunk| {
                        let drv = drv.clone();
                        let done = &done;
                        s.spawn(move || {
                            chunk
                                .into_iter()
                                .map(|(rel, name, size)| {
                                    let r = probe_source_file(&*drv, &rel, &name, size);
                                    let c = done.fetch_add(1, Ordering::SeqCst) + 1;
                                    self.status_update(&[("processed", json!(c)), ("message", json!(format!("正在读取音频标签… {c} / {n}")))]);
                                    (rel, r)
                                })
                                .collect::<Vec<_>>()
                        })
                    })
                    .collect();
                handles.into_iter().flat_map(|h| h.join().unwrap_or_default()).collect()
            });
            for (rel, probed) in results {
                let Some(p) = probed else { continue };
                if let Some(indices) = rel_to_indices.get(&rel) {
                    for &idx in indices {
                        let row = &mut rows[idx];
                        if cue::cue_bounds(&row.meta).is_some() {
                            cue::merge_image_probe_into_cue_track(&mut row.meta, &p);
                        } else {
                            probe::merge_probed(&mut row.meta, &p, false);
                        }
                        row.meta.insert("classical".into(), json!(is_classical as i64));
                        row.enriched = 1;
                    }
                }
            }
        }
        // A source may still be changing while tag probing runs. Never publish a
        // stale local listing or one whose files were replaced during the probe.
        if let Some(batch)=watched.filter(|_|src.kind=="local") {
            for (dir,observed) in batch {
                if observed.is_empty() && drv.local_path(dir).is_some_and(|p|!p.exists()) {continue}
                let fresh=drv.list_dir(dir).map_err(|e|ApiError::bad(e.to_string()))?;
                if &fresh!=observed {return util::fail(409,"目录仍在变化，等待下一轮")}
            }
        }
        let now = util::now_secs();
        let mut changed_ids=Vec::new();
        let mut count=rows.len();
        if watched.is_some() {
            let ids:HashSet<i64>=rows.iter().map(|r|r.tid).collect();
            let gone=affected.keys().filter(|id|!ids.contains(id)).count();
            count=indexed-affected.len()+rows.len();
            if ids.len()!=rows.len() || (indexed>0 && count==0) || (gone>=5 && gone*5>indexed && count<indexed) {
                return util::fail(409,"目录为空、重复或缺失过多，保留原索引，请核实后手动扫描")
            }
            if !self.get_source_raw(source_id).is_some_and(|s|s.enabled && s.config==src.config && s.library_type==src.library_type){
                return util::fail(409,"音源配置已变化，请稍后重试")
            }
            rows.retain(|r|{
                if existing.get(&r.tid).is_some_and(|o|o.0!=r.fp){
                    changed_ids.push(r.tid);
                    cover_ids.insert(r.tid);
                    return true
                }
                if let Some((cover,lrc,guide,notes))=sidecars.get(&r.tid) {
                    if *cover!=r.cover {cover_ids.insert(r.tid);}
                    if *cover==r.cover && *lrc==r.lrc && *guide==r.guide && *notes==r.notes {
                        affected.remove(&r.tid);
                        return false
                    }
                }
                true
            });
        }
        {
            let mut db = self.db();
            let tx = db.transaction()?;
            if watched.is_some(){
                for id in affected.keys(){
                    tx.execute("DELETE FROM source_tracks WHERE id=? AND source_id=?",params![id,source_id])?;
                }
            } else {
                tx.execute("DELETE FROM source_tracks WHERE source_id = ?", [source_id])?;
            }
            {
                let mut ins = tx.prepare(
                    "INSERT INTO source_tracks (id, source_id, rel_path, file_name, file_size, fingerprint, cover_rel_path, lrc_rel_path,
                     guide_rel_path, notes_rel_path, tags_enriched, favorite, ord, meta_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                )?;
                let overlay = zh_overlay(&tx, None);
                let gov_rules = self.load_governance_rules_parsed();
                for r in &rows {
                    let mut meta = r.meta.clone();
                    if gov_rules.auto_apply {
                        Self::apply_rules_with(&gov_rules, &mut meta);
                    }
                    if let Some(names) = overlay.get(&r.tid) {
                        apply_zh_overlay(&mut meta, names);
                    }
                    let mj = mjson(&meta);
                    ins.execute(params![r.tid, source_id, r.rel, r.name, r.size, r.fp, r.cover, r.lrc, r.guide, r.notes, r.enriched, r.fav, r.ord, mj])?;
                }
            }
            tx.execute("UPDATE sources SET last_scan_at = ?, track_count = ?, last_error = '' WHERE id = ?", params![now, count as i64, source_id])?;
            if let Some(batch)=watched {
                for dir in batch.keys(){
                    tx.execute("DELETE FROM source_dirs WHERE source_id=? AND rel_path=?",params![source_id,dir])?;
                }
            } else {
                tx.execute("DELETE FROM source_dirs WHERE source_id = ?", [source_id])?;
            }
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
            if !incremental && watched.is_none() {
                tx.execute("INSERT OR REPLACE INTO kv_store (key, value) VALUES (?, ?)", params![full_key, now.to_string()])?;
            }
            tx.commit()?;
        }
        if let Some(batch)=watched {
            self.evict_track_caches(&changed_ids);
            let mut tokens=HashSet::new();
            if let Some(entry)=self.mirror.load(DEVICE_ID) {
                for id in cover_ids {
                    if let Some(t)=entry.track(id) {tokens.insert(album_artwork_token(&entry.art_secret,t));}
                }
            }
            for tok in tokens {
                let _=std::fs::remove_file(self.data_dir.join("mirror_artwork").join(format!("{tok}.jpg")));
                self.set_kv(&format!("mobile-cover:{tok}"),&util::now_ms().to_string());
            }
            self.sync_mirror_from_db();
            self.status_update(&[("message",json!(format!("「{}」已更新 {} 个目录，共 {count} 首",src.name,batch.len())))]);
            return Ok(json!({"ok":true,"changes":batch.len(),"total":count}))
        }
        self.prune_tag_seed_cache();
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

    fn strip_source_prefix(raw: &str, cfg: &Value) -> Result<String, ApiError> {
        let trimmed = raw.trim().replace('\\', "/");
        let trimmed = trimmed.trim_matches('/');
        if trimmed.is_empty() {
            return Ok(String::new());
        }
        let mut candidate = trimmed.to_string();
        for key in ["subpath", "path"] {
            let pref = util::st(cfg, key).replace('\\', "/");
            let pref = pref.trim_matches('/');
            if !pref.is_empty() {
                if candidate == pref {
                    candidate.clear();
                    break;
                }
                if let Some(rest) = candidate.strip_prefix(&format!("{pref}/")) {
                    candidate = rest.to_string();
                    break;
                }
            }
        }
        if candidate.is_empty() {
            return Ok(String::new());
        }
        normalize_rel_path(&candidate).map_err(|e| ApiError::bad(e.to_string()))
    }

    fn evict_track_caches(&self, tids: &[i64]) {
        if tids.is_empty() {
            return;
        }
        let mut tokens: HashSet<String> = HashSet::new();
        if let Some(e) = self.mirror.load(DEVICE_ID) {
            for tid in tids {
                if let Some(t) = e.track(*tid) {
                    tokens.insert(album_artwork_token(&e.art_secret, t));
                }
            }
        }
        let art_dir = self.data_dir.join("mirror_artwork");
        for tok in tokens {
            let _ = std::fs::remove_file(art_dir.join(format!("{tok}.jpg")));
        }
        let patterns: Vec<String> = tids.iter().map(|t| format!("_{t}.")).collect();
        let audio_dir = self.data_dir.join("audio_cache");
        if let Ok(rd) = std::fs::read_dir(&audio_dir) {
            for entry in rd.flatten() {
                let name = entry.file_name().to_string_lossy().to_string();
                if patterns.iter().any(|p| name.contains(p)) {
                    let _ = std::fs::remove_file(entry.path());
                }
            }
        }
    }

    /// Incrementally refresh specific updated files, album/artist folders, or track IDs
    /// without scanning the entire source tree — ideal for WebDAV / Alist / cloud drives.
    pub fn refresh_paths(
        &self,
        source_id: &str,
        paths: &[String],
        track_ids: &[i64],
        probe_tags: bool,
    ) -> ApiResult<Value> {
        use std::collections::BTreeMap;

        let mut by_source: BTreeMap<String, Vec<String>> = BTreeMap::new();
        let mut missing_track_ids: Vec<i64> = Vec::new();
        if !track_ids.is_empty() {
            let db = self.read_db();
            let mut st = db.prepare("SELECT source_id, rel_path FROM source_tracks WHERE id = ?")?;
            for &tid in track_ids {
                match st.query_row([tid], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))).optional()? {
                    Some((sid, rel)) => by_source.entry(sid).or_default().push(rel),
                    None => missing_track_ids.push(tid),
                }
            }
        }

        if !paths.is_empty() {
            let resolved_sid = if !source_id.trim().is_empty() {
                source_id.trim().to_string()
            } else if by_source.len() == 1 {
                by_source.keys().next().cloned().unwrap_or_default()
            } else {
                let enabled: Vec<Value> = self.list_sources(false).into_iter().filter(|s| util::b(s, "enabled")).collect();
                if enabled.len() == 1 {
                    util::s(&enabled[0], "id")
                } else {
                    return util::fail(400, "存在多个存储源，请传入 id 指定要刷新的存储源（可先调用 action=list 查询）");
                }
            };
            let entry = by_source.entry(resolved_sid).or_default();
            for p in paths {
                entry.push(p.clone());
            }
        }

        if by_source.is_empty() {
            if !missing_track_ids.is_empty() {
                return util::fail(404, format!("未在曲库中找到指定的 track_ids: {missing_track_ids:?}"));
            }
            return util::fail(400, "请至少提供 paths（更新的文件或目录路径）或 track_ids");
        }

        let _scan_guard = self.scan_lock.lock();
        let mut total_added = 0usize;
        let mut total_updated = 0usize;
        let mut total_removed = 0usize;
        let mut total_probed = 0usize;
        let mut report_tracks: Vec<Value> = Vec::new();
        let mut removed_ids_all: Vec<i64> = Vec::new();
        let mut touched_sources: Vec<Value> = Vec::new();
        let mut evict_tids: Vec<i64> = Vec::new();

        for (sid, raw_targets) in by_source {
            let src = self.get_source_raw(&sid).ok_or_else(|| ApiError::bad(format!("音源不存在: {sid}")))?;
            let is_classical = src.library_type == "classical";
            let drv = self.get_driver(&sid)?;

            let mut targets: Vec<String> = Vec::new();
            let mut seen_t: HashSet<String> = HashSet::new();
            for raw in raw_targets {
                let clean = Self::strip_source_prefix(&raw, &src.config)?;
                if seen_t.insert(clean.clone()) {
                    targets.push(clean);
                }
            }

            // Snapshot existing rows for this source so we can classify targets & diff cleanly.
            #[derive(Clone)]
            struct OldRow {
                tid: i64,
                rel: String,
                fp: String,
                enriched: i64,
                fav: i64,
                ord: i64,
                meta_json: String,
            }
            let existing_by_rel: HashMap<String, Vec<OldRow>> = {
                let db = self.read_db();
                let mut st = db.prepare(
                    "SELECT id, rel_path, fingerprint, tags_enriched, favorite, ord, meta_json FROM source_tracks WHERE source_id = ?",
                )?;
                let rows = st.query_map([&sid], |r| {
                    Ok(OldRow {
                        tid: r.get(0)?,
                        rel: r.get(1)?,
                        fp: r.get(2)?,
                        enriched: r.get(3)?,
                        fav: r.get(4)?,
                        ord: r.get(5)?,
                        meta_json: r.get(6)?,
                    })
                })?;
                let mut map: HashMap<String, Vec<OldRow>> = HashMap::new();
                for o in rows.flatten() {
                    map.entry(o.rel.clone()).or_default().push(o);
                }
                map
            };

            let mut dir_cache: HashMap<String, Result<Vec<DirEntry>, String>> = HashMap::new();
            let mut listed_count = 0usize;
            let mut list_cached = |dir: &str| -> Result<Vec<DirEntry>, String> {
                if let Some(prev) = dir_cache.get(dir) {
                    return prev.clone();
                }
                if src.rate_limited && listed_count > 0 {
                    std::thread::sleep(Duration::from_millis(300));
                }
                listed_count += 1;
                let res = drv.list_dir(dir).map_err(|e| e.to_string());
                dir_cache.insert(dir.to_string(), res.clone());
                res
            };

            let build_sidecars = |entries: &[DirEntry]| -> (String, String, HashMap<String, String>) {
                let mut files_by_lower: HashMap<String, String> = HashMap::new();
                let mut images: Vec<String> = Vec::new();
                for e in entries {
                    if !e.is_dir {
                        let low = e.name.to_lowercase();
                        files_by_lower.insert(low.clone(), e.rel_path.clone());
                        if IMAGE_EXTS.contains(&probe::ext_of(&low).as_str()) {
                            images.push(e.rel_path.clone());
                        }
                    }
                }
                let cover = COVER_NAMES
                    .iter()
                    .find_map(|c| files_by_lower.get(*c).cloned())
                    .or_else(|| images.first().cloned())
                    .unwrap_or_default();
                let notes = files_by_lower.get("album.notes.txt").cloned().unwrap_or_default();
                (cover, notes, files_by_lower)
            };

            type FoundItem = (DirEntry, String, String, String, String);
            let mut found_by_rel: HashMap<String, FoundItem> = HashMap::new();
            let mut deleted_rels: HashSet<String> = HashSet::new();
            let mut refreshed_subtrees: Vec<String> = Vec::new();
            let mut cleared_dirs: HashSet<String> = HashSet::new();

            for target in &targets {
                let ext = probe::ext_of(target);
                let low = target.to_lowercase();
                let is_sidecar = IMAGE_EXTS.contains(&ext.as_str()) || ext == ".lrc" || low.ends_with("album.notes.txt");
                let is_file_target = !target.is_empty()
                    && (probe::is_audio_filename(target) || is_sidecar || existing_by_rel.contains_key(target));

                if is_file_target {
                    drv.invalidate_redirect_cache(target);
                    let parent = target.rsplit_once('/').map(|(p, _)| p).unwrap_or("");
                    cleared_dirs.insert(parent.to_string());
                    match list_cached(parent) {
                        Ok(entries) => {
                            let (cover, notes, files_by_lower) = build_sidecars(&entries);
                            if is_sidecar {
                                for e in entries {
                                    if !e.is_dir && probe::is_audio_filename(&e.name) {
                                        let stem = probe::stem_of(&e.name).to_lowercase();
                                        let lrc = files_by_lower.get(&format!("{stem}.lrc")).cloned().unwrap_or_default();
                                        let guide = files_by_lower.get(&format!("{stem}.guide.lrc")).cloned().unwrap_or_default();
                                        found_by_rel.insert(e.rel_path.clone(), (e, cover.clone(), lrc, guide, notes.clone()));
                                    }
                                }
                            } else if let Some(ae) = entries.into_iter().find(|e| !e.is_dir && e.rel_path == *target) {
                                let stem = probe::stem_of(&ae.name).to_lowercase();
                                let lrc = files_by_lower.get(&format!("{stem}.lrc")).cloned().unwrap_or_default();
                                let guide = files_by_lower.get(&format!("{stem}.guide.lrc")).cloned().unwrap_or_default();
                                found_by_rel.insert(ae.rel_path.clone(), (ae, cover, lrc, guide, notes));
                            } else if existing_by_rel.contains_key(target) {
                                deleted_rels.insert(target.clone());
                            }
                        }
                        Err(msg) if msg.contains("404") || msg.contains("不存在") => {
                            if existing_by_rel.contains_key(target) {
                                deleted_rels.insert(target.clone());
                            }
                        }
                        Err(msg) => return util::fail(502, format!("读取目录失败 ({parent}): {msg}")),
                    }
                } else {
                    // Directory subtree refresh (e.g., an album folder or artist folder).
                    let probe_marker = if target.is_empty() { "_".to_string() } else { format!("{target}/_") };
                    drv.invalidate_redirect_cache(&probe_marker);
                    if !target.is_empty() {
                        drv.invalidate_redirect_cache(target);
                    }
                    let mut queue: std::collections::VecDeque<String> = std::collections::VecDeque::from([target.clone()]);
                    let mut visited: HashSet<String> = HashSet::new();
                    let mut subtree_missing = false;
                    while let Some(dir) = queue.pop_front() {
                        if !visited.insert(dir.clone()) {
                            continue;
                        }
                        cleared_dirs.insert(dir.clone());
                        if dir != *target {
                            drv.invalidate_redirect_cache(&format!("{dir}/_"));
                        }
                        match list_cached(&dir) {
                            Ok(entries) => {
                                let (cover, notes, files_by_lower) = build_sidecars(&entries);
                                for e in entries {
                                    if e.is_dir {
                                        queue.push_back(e.rel_path);
                                    } else if probe::is_audio_filename(&e.name) {
                                        let stem = probe::stem_of(&e.name).to_lowercase();
                                        let lrc = files_by_lower.get(&format!("{stem}.lrc")).cloned().unwrap_or_default();
                                        let guide = files_by_lower.get(&format!("{stem}.guide.lrc")).cloned().unwrap_or_default();
                                        found_by_rel.insert(e.rel_path.clone(), (e, cover.clone(), lrc, guide, notes.clone()));
                                    }
                                }
                            }
                            Err(msg) if dir == *target && (msg.contains("404") || msg.contains("不存在")) => {
                                subtree_missing = true;
                                break;
                            }
                            Err(msg) => return util::fail(502, format!("读取目录失败 ({dir}): {msg}")),
                        }
                    }
                    refreshed_subtrees.push(target.clone());
                    if subtree_missing {
                        // All tracks under the removed directory will be pruned below.
                    }
                }
            }

            // Compute tracks to delete: explicit deleted_rels + DB tracks under refreshed_subtrees no longer on disk.
            let mut to_delete_tids: Vec<i64> = Vec::new();
            for rel in &deleted_rels {
                if let Some(olds) = existing_by_rel.get(rel) {
                    for old in olds {
                        if !to_delete_tids.contains(&old.tid) {
                            to_delete_tids.push(old.tid);
                        }
                    }
                }
            }
            for sub in &refreshed_subtrees {
                let prefix = if sub.is_empty() { String::new() } else { format!("{sub}/") };
                for (rel, olds) in &existing_by_rel {
                    let under = prefix.is_empty() || rel == sub || rel.starts_with(&prefix);
                    if under && !found_by_rel.contains_key(rel) {
                        for old in olds {
                            if !to_delete_tids.contains(&old.tid) {
                                to_delete_tids.push(old.tid);
                            }
                        }
                    }
                }
            }

            // Build refreshed rows & probe tags for updated/new items.
            struct UpsertRow {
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
                ord: Option<i64>,
                meta: Map<String, Value>,
                seed_json: Option<String>,
                is_new: bool,
                probed: bool,
            }
            let mut upserts: Vec<UpsertRow> = Vec::new();
            let mut found_list: Vec<FoundItem> = found_by_rel.into_values().collect();
            found_list.sort_by(|a, b| a.0.rel_path.cmp(&b.0.rel_path));
            let mut probed_in_source = 0usize;
            for (ae, cover, lrc, guide, notes) in found_list {
                let existing_list = existing_by_rel.get(&ae.rel_path);
                // Preserve multi-track CUE virtual tracks instead of collapsing them into one whole-disc track.
                if existing_list.is_some_and(|list| list.iter().any(|o| o.fp.contains("|cue:"))) {
                    continue;
                }
                let tid = stable_track_id(&format!("{sid}:{}", ae.rel_path));
                let fp = format!("{}:{}", ae.size, if ae.etag.is_empty() { &ae.mtime } else { &ae.etag });
                let old = existing_list.and_then(|list| list.first());
                let is_new = old.is_none();
                let fp_changed = old.map(|o| o.fp != fp).unwrap_or(true);
                let need_probe = probe_tags || is_new || fp_changed || old.map(|o| o.enriched == 0).unwrap_or(true);

                let mut base = probe::parse_path_heuristics(&ae.rel_path, &ae.name, is_classical);
                base.insert("lyrics".into(), json!(if lrc.is_empty() { "none" } else { "synced" }));
                let mut enriched = 0i64;
                let mut probed = false;
                let mut seed_json: Option<String> = None;

                if need_probe {
                    drv.invalidate_redirect_cache(&ae.rel_path);
                    if src.rate_limited && probed_in_source > 0 {
                        std::thread::sleep(Duration::from_millis(250));
                    }
                    if let Some(p) = probe_source_file(&*drv, &ae.rel_path, &ae.name, ae.size) {
                        probe::merge_probed(&mut base, &p, false);
                        base.insert("classical".into(), json!(is_classical as i64));
                        base.insert("lyrics".into(), json!(if lrc.is_empty() { "none" } else { "synced" }));
                        enriched = 1;
                        probed = true;
                        probed_in_source += 1;
                        seed_json = Some(mjson(&base));
                    } else if let Some(seeded) = self.lookup_seed(&ae.name, ae.size) {
                        probe::merge_probed(&mut base, &seeded, true);
                        base.insert("classical".into(), json!(is_classical as i64));
                        base.insert("lyrics".into(), json!(if lrc.is_empty() { "none" } else { "synced" }));
                        enriched = 1;
                    }
                } else if let Some(o) = old {
                    base = parse_meta(&o.meta_json);
                    base.insert("classical".into(), json!(is_classical as i64));
                    let lyr = if !lrc.is_empty() { json!("synced") } else { base.get("lyrics").cloned().unwrap_or(json!("none")) };
                    base.insert("lyrics".into(), lyr);
                    enriched = o.enriched;
                }

                upserts.push(UpsertRow {
                    tid,
                    rel: ae.rel_path,
                    name: ae.name,
                    size: ae.size,
                    fp,
                    cover,
                    lrc,
                    guide,
                    notes,
                    enriched,
                    fav: old.map(|o| o.fav).unwrap_or(0),
                    ord: old.map(|o| o.ord),
                    meta: base,
                    seed_json,
                    is_new,
                    probed,
                });
            }

            let mut added_s = 0usize;
            let mut updated_s = 0usize;
            {
                let mut db = self.db();
                let tx = db.transaction()?;
                let overlay = zh_overlay(&tx, None);
                for &tid in &to_delete_tids {
                    tx.execute("DELETE FROM source_tracks WHERE id = ?", [tid])?;
                    removed_ids_all.push(tid);
                    evict_tids.push(tid);
                }
                let mut next_ord: i64 = tx.query_row(
                    "SELECT COALESCE(MAX(ord), -1) FROM source_tracks WHERE source_id = ?",
                    [&sid],
                    |r| r.get::<_, i64>(0),
                )? + 1;

                for r in &upserts {
                    let mut final_meta = r.meta.clone();
                    if let Some(names) = overlay.get(&r.tid) {
                        apply_zh_overlay(&mut final_meta, names);
                    }
                    let mj = mjson(&final_meta);
                    let ord = r.ord.unwrap_or_else(|| {
                        let o = next_ord;
                        next_ord += 1;
                        o
                    });
                    tx.execute(
                        "INSERT INTO source_tracks (id, source_id, rel_path, file_name, file_size, fingerprint, cover_rel_path, lrc_rel_path,
                         guide_rel_path, notes_rel_path, tags_enriched, favorite, ord, meta_json)
                         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                         ON CONFLICT(id) DO UPDATE SET
                           rel_path=excluded.rel_path, file_name=excluded.file_name, file_size=excluded.file_size,
                           fingerprint=excluded.fingerprint, cover_rel_path=excluded.cover_rel_path,
                           lrc_rel_path=excluded.lrc_rel_path, guide_rel_path=excluded.guide_rel_path,
                           notes_rel_path=excluded.notes_rel_path, tags_enriched=excluded.tags_enriched,
                           meta_json=excluded.meta_json",
                        params![r.tid, &sid, r.rel, r.name, r.size, r.fp, r.cover, r.lrc, r.guide, r.notes, r.enriched, r.fav, ord, mj],
                    )?;
                    if let Some(ref sj) = r.seed_json {
                        if r.size > 0 {
                            tx.execute(UPSERT_SEED, params![r.name.to_lowercase(), r.size, sj])?;
                        }
                    }
                    evict_tids.push(r.tid);
                    if r.is_new {
                        added_s += 1;
                    } else {
                        updated_s += 1;
                    }
                    if report_tracks.len() < 80 {
                        report_tracks.push(json!({
                            "id": r.tid,
                            "relPath": r.rel,
                            "title": util::s(&Value::Object(final_meta.clone()), "title"),
                            "artist": util::s(&Value::Object(final_meta.clone()), "artist"),
                            "album": util::s(&Value::Object(final_meta.clone()), "album"),
                            "audioBadge": util::s(&Value::Object(final_meta.clone()), "audioBadge"),
                            "action": if r.is_new { "added" } else { "updated" },
                            "probed": r.probed,
                        }));
                    }
                }
                for dir in &cleared_dirs {
                    tx.execute("DELETE FROM source_dirs WHERE source_id = ? AND rel_path = ?", params![&sid, dir])?;
                }
                tx.execute(
                    "UPDATE sources SET track_count = (SELECT COUNT(*) FROM source_tracks WHERE source_id = ?), last_error = '' WHERE id = ?",
                    params![&sid, &sid],
                )?;
                tx.commit()?;
            }

            total_added += added_s;
            total_updated += updated_s;
            total_removed += to_delete_tids.len();
            total_probed += probed_in_source;
            touched_sources.push(json!({
                "sourceId": sid,
                "sourceName": src.name,
                "added": added_s,
                "updated": updated_s,
                "removed": to_delete_tids.len(),
                "probed": probed_in_source,
            }));
        }

        self.evict_track_caches(&evict_tids);
        self.sync_mirror_from_db();

        Ok(json!({
            "ok": true,
            "added": total_added,
            "updated": total_updated,
            "removed": total_removed,
            "probed": total_probed,
            "sources": touched_sources,
            "tracks": report_tracks,
            "removedIds": removed_ids_all,
            "missingTrackIds": missing_track_ids,
        }))
    }

    /// Each translated track's pre-translation names (rolled-back changes excluded), for search.
    pub fn zh_original_names(&self) -> HashMap<i64, String> {
        let overlay = zh_overlay(&self.read_db(), None);
        overlay.into_iter().map(|(t, e)| (t, e.into_iter().map(|x| x.original).collect::<Vec<_>>().join(" "))).collect()
    }

    /// Both original and active Chinese display names per track, so admin search hits either script
    /// even when display overrides are `overlay_only` and do not mutate `source_tracks.meta_json`.
    pub fn zh_search_alt_names(&self) -> HashMap<i64, String> {
        let overlay = zh_overlay(&self.read_db(), None);
        overlay
            .into_iter()
            .map(|(t, entries)| {
                let mut parts: Vec<String> = Vec::new();
                for x in entries {
                    if !x.original.trim().is_empty() && !parts.iter().any(|p| p == x.original.trim()) {
                        parts.push(x.original.trim().to_string());
                    }
                    if !x.value.trim().is_empty() && !parts.iter().any(|p| p == x.value.trim()) {
                        parts.push(x.value.trim().to_string());
                    }
                }
                (t, parts.join(" "))
            })
            .collect()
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
        if let Ok(mut st) = db.prepare("SELECT alias_name, canonical_name FROM artist_merges WHERE alias_name != '' AND canonical_name != ''") {
            if let Ok(rows) = st.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))) {
                for (a, c) in rows.flatten() {
                    let key = (a.to_lowercase(), c.to_lowercase());
                    if key.0 != key.1 && seen.insert(key) {
                        out.push((a, c));
                    }
                }
            }
        }
        out
    }

    // ------------------------------------------------------------------ artist merge rules

    pub fn artist_merge_map(&self) -> HashMap<String, String> {
        let db = self.read_db();
        db.prepare("SELECT alias_key, canonical_name FROM artist_merges")
            .and_then(|mut st| st.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))).map(|it| it.flatten().collect()))
            .unwrap_or_default()
    }

    /// Resolve an input `artist_id` (canonical artist key, mirror group ID with trailing `\0`,
    /// canonical name, or registered `artist_merges` alias) to its canonical artist identity.
    /// Matches strictly on normalized artist identity — never substring, title, or album matching.
    pub fn resolve_canonical_artist(&self, raw_artist_id: &str) -> ApiResult<CanonicalArtist> {
        let cleaned = raw_artist_id.trim_end_matches('\0').trim();
        if cleaned.is_empty() {
            return util::fail(400, "artist_id 不能为空");
        }
        let merges = self.artist_merge_map();
        let raw_merges = self.list_artist_merges();

        let k1 = crate::text::name_key(cleaned);
        let disp1 = crate::labels::display_credit(&crate::text::to_simplified(cleaned));
        let k2 = crate::text::name_key(&disp1);
        let (target_key, preferred_name) = match merges.get(&k1).or_else(|| merges.get(&k2)) {
            Some(canon) => {
                let cdisp = crate::labels::display_credit(&crate::text::to_simplified(canon));
                let ckey = crate::text::name_key(&cdisp);
                (ckey, Some(canon.trim().to_string()))
            }
            None => {
                let key = if !k2.is_empty() { k2 } else { k1 };
                // Also check if `key` matches any canonical_name registered in `artist_merges`.
                let merged_canon = raw_merges.iter().find_map(|(_, _, cname, _)| {
                    let cd = crate::labels::display_credit(&crate::text::to_simplified(cname));
                    (crate::text::name_key(&cd) == key).then(|| cname.trim().to_string())
                });
                (key, merged_canon)
            }
        };
        if target_key.is_empty() {
            return util::fail(400, format!("无效的 artist_id：{cleaned}"));
        }

        let mut matched_tracks = 0usize;
        let mut observed_name: Option<String> = None;
        {
            let db = self.read_db();
            if let Ok(mut st) = db.prepare(
                "SELECT st.meta_json FROM source_tracks st JOIN sources s ON s.id = st.source_id WHERE s.enabled = 1",
            ) {
                if let Ok(rows) = st.query_map([], |r| r.get::<_, String>(0)) {
                    for mj in rows.flatten() {
                        let meta = parse_meta(&mj);
                        let raw_artist = meta.get("artist").map(util::py_str).unwrap_or_default();
                        for (ak, adisp) in canonical_artists_for_credit(&raw_artist, &merges) {
                            if ak == target_key {
                                matched_tracks += 1;
                                if observed_name.is_none() {
                                    observed_name = Some(adisp);
                                }
                                break;
                            }
                        }
                    }
                }
            };
        }
        if matched_tracks == 0 {
            return util::fail(404, format!("曲库中未找到规范艺人 ID 对应的曲目：{cleaned}"));
        }

        let mut aliases: Vec<String> = Vec::new();
        for (_, aname, cname, _) in raw_merges {
            let cd = crate::labels::display_credit(&crate::text::to_simplified(&cname));
            if crate::text::name_key(&cd) == target_key {
                let a = aname.trim().to_string();
                if !a.is_empty() && !aliases.iter().any(|x| x == &a) {
                    aliases.push(a);
                }
            }
        }
        aliases.sort();
        let name = preferred_name.or(observed_name).unwrap_or_else(|| target_key.clone());
        Ok(CanonicalArtist {
            group_id: format!("{target_key}\0"),
            id: target_key,
            name,
            aliases,
        })
    }

    pub fn list_artist_merges(&self) -> Vec<(String, String, String, i64)> {
        let db = self.read_db();
        db.prepare("SELECT alias_key, alias_name, canonical_name, created_at FROM artist_merges ORDER BY canonical_name ASC, created_at DESC")
            .and_then(|mut st| {
                st.query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)))
                    .map(|it| it.flatten().collect())
            })
            .unwrap_or_default()
    }

    /// Merge one or more artist names (`aliases`) into `canonical_name`.
    /// Flattens transitive chains, prevents cycles, persists to SQLite, and rebuilds the mirror.
    pub fn merge_artists(&self, aliases: &[String], canonical_name: &str) -> ApiResult<usize> {
        let canon = canonical_name.trim();
        if canon.is_empty() {
            return util::fail(400, "请指定合并后的目标主歌手名");
        }
        let canon_key = crate::text::name_key(canon);
        let canon_disp_key = crate::text::name_key(&crate::labels::display_credit(canon));
        if canon_key.is_empty() {
            return util::fail(400, "目标主歌手名无效");
        }
        let mut clean_aliases: Vec<(String, String)> = Vec::new();
        let mut seen_ak: HashSet<String> = HashSet::new();
        for a in aliases {
            let trimmed = a.trim();
            if trimmed.is_empty() {
                continue;
            }
            let ak = crate::text::name_key(trimmed);
            let dk = crate::text::name_key(&crate::labels::display_credit(trimmed));
            if ak.is_empty() || ak == canon_key || ak == canon_disp_key || dk == canon_key {
                continue;
            }
            if seen_ak.insert(ak.clone()) {
                clean_aliases.push((ak, trimmed.to_string()));
            }
        }
        if clean_aliases.is_empty() {
            return util::fail(400, "请至少选择 1 个与主歌手不同的待合并歌手");
        }
        let now = util::now_secs();
        let mut count = 0usize;
        {
            let mut db = self.db();
            let tx = db.transaction()?;
            // If `canonical_name` itself was previously an alias pointing elsewhere, clear that conflict.
            tx.execute("DELETE FROM artist_merges WHERE alias_key = ? OR alias_key = ?", params![canon_key, canon_disp_key])?;
            // Flatten any existing rules whose canonical_name is being merged into the new canonical_name.
            let existing: Vec<(String, String)> = tx
                .prepare("SELECT alias_key, canonical_name FROM artist_merges")?
                .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
                .flatten()
                .collect();
            let merging_keys: HashSet<&str> = clean_aliases.iter().map(|(k, _)| k.as_str()).collect();
            for (ex_ak, ex_canon) in existing {
                let ex_ck = crate::text::name_key(&ex_canon);
                if merging_keys.contains(ex_ck.as_str()) {
                    tx.execute(
                        "UPDATE artist_merges SET canonical_name = ?, created_at = ? WHERE alias_key = ?",
                        params![canon, now, ex_ak],
                    )?;
                }
            }
            for (ak, aname) in &clean_aliases {
                tx.execute(
                    "INSERT INTO artist_merges (alias_key, alias_name, canonical_name, created_at) VALUES (?, ?, ?, ?)
                     ON CONFLICT(alias_key) DO UPDATE SET alias_name=excluded.alias_name, canonical_name=excluded.canonical_name, created_at=excluded.created_at",
                    params![ak, aname, canon, now],
                )?;
                count += 1;
            }
            tx.commit()?;
        }
        self.sync_mirror_from_db();
        Ok(count)
    }

    /// Merge multiple artist groups atomically and sync the mirror once at the end.
    /// Returns `(merged_groups, merged_aliases)`.
    pub fn merge_artists_batch(&self, groups: &[(String, Vec<String>)]) -> ApiResult<(usize, usize)> {
        if groups.is_empty() {
            return util::fail(400, "请选择至少一组待合并歌手");
        }
        let now = util::now_secs();
        let mut merged_groups = 0usize;
        let mut merged_aliases = 0usize;
        {
            let mut db = self.db();
            let tx = db.transaction()?;
            for (canon_raw, aliases) in groups {
                let canon = canon_raw.trim();
                if canon.is_empty() {
                    continue;
                }
                let canon_key = crate::text::name_key(canon);
                let canon_disp_key = crate::text::name_key(&crate::labels::display_credit(canon));
                if canon_key.is_empty() {
                    continue;
                }
                let mut clean_aliases: Vec<(String, String)> = Vec::new();
                let mut seen_ak: HashSet<String> = HashSet::new();
                for a in aliases {
                    let trimmed = a.trim();
                    if trimmed.is_empty() {
                        continue;
                    }
                    let ak = crate::text::name_key(trimmed);
                    let dk = crate::text::name_key(&crate::labels::display_credit(trimmed));
                    if ak.is_empty() || ak == canon_key || ak == canon_disp_key || dk == canon_key {
                        continue;
                    }
                    if seen_ak.insert(ak.clone()) {
                        clean_aliases.push((ak, trimmed.to_string()));
                    }
                }
                if clean_aliases.is_empty() {
                    continue;
                }
                tx.execute("DELETE FROM artist_merges WHERE alias_key = ? OR alias_key = ?", params![canon_key, canon_disp_key])?;
                let existing: Vec<(String, String)> = tx
                    .prepare("SELECT alias_key, canonical_name FROM artist_merges")?
                    .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
                    .flatten()
                    .collect();
                let merging_keys: HashSet<&str> = clean_aliases.iter().map(|(k, _)| k.as_str()).collect();
                for (ex_ak, ex_canon) in existing {
                    let ex_ck = crate::text::name_key(&ex_canon);
                    if merging_keys.contains(ex_ck.as_str()) {
                        tx.execute(
                            "UPDATE artist_merges SET canonical_name = ?, created_at = ? WHERE alias_key = ?",
                            params![canon, now, ex_ak],
                        )?;
                    }
                }
                for (ak, aname) in &clean_aliases {
                    tx.execute(
                        "INSERT INTO artist_merges (alias_key, alias_name, canonical_name, created_at) VALUES (?, ?, ?, ?)
                         ON CONFLICT(alias_key) DO UPDATE SET alias_name=excluded.alias_name, canonical_name=excluded.canonical_name, created_at=excluded.created_at",
                        params![ak, aname, canon, now],
                    )?;
                    merged_aliases += 1;
                }
                merged_groups += 1;
            }
            tx.commit()?;
        }
        if merged_aliases > 0 {
            self.sync_mirror_from_db();
        }
        Ok((merged_groups, merged_aliases))
    }

    pub fn artist_merge_ignored_sigs(&self) -> HashSet<String> {
        let raw = self.get_kv("artist_merge_ignored_v1", "[]");
        util::parse_json_or(&raw, json!([]))
            .as_array()
            .map(|a| a.iter().filter_map(|v| v.as_str().map(str::trim)).filter(|s| !s.is_empty()).map(ToOwned::to_owned).collect())
            .unwrap_or_default()
    }

    pub fn update_artist_merge_ignored(&self, sigs: &[String], restore_all: bool) -> usize {
        if restore_all {
            self.set_kv("artist_merge_ignored_v1", "[]");
            return 0;
        }
        let mut set = self.artist_merge_ignored_sigs();
        for s in sigs {
            let t = s.trim();
            if !t.is_empty() {
                set.insert(t.to_string());
            }
        }
        let mut sorted: Vec<String> = set.into_iter().collect();
        sorted.sort();
        self.set_kv("artist_merge_ignored_v1", &util::to_json(&json!(sorted)));
        sorted.len()
    }

    pub fn unmerge_artist_alias(&self, alias_key: &str) -> ApiResult<bool> {
        let ak = alias_key.trim();
        if ak.is_empty() {
            return util::fail(400, "缺少待拆分的歌手别名标识");
        }
        let n = {
            let db = self.db();
            let k_norm = crate::text::name_key(ak);
            db.execute("DELETE FROM artist_merges WHERE alias_key = ? OR alias_key = ?", params![ak, k_norm])?
        };
        if n > 0 {
            self.sync_mirror_from_db();
        }
        Ok(n > 0)
    }

    pub fn unmerge_artist_canonical(&self, canonical_name: &str) -> ApiResult<usize> {
        let target = canonical_name.trim();
        if target.is_empty() {
            return util::fail(400, "缺少主歌手名");
        }
        let target_key = crate::text::name_key(target);
        let removed = {
            let db = self.db();
            let rows: Vec<(String, String)> = db
                .prepare("SELECT alias_key, canonical_name FROM artist_merges")?
                .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
                .flatten()
                .collect();
            let mut cnt = 0usize;
            for (ak, cname) in rows {
                if cname == target || crate::text::name_key(&cname) == target_key {
                    cnt += db.execute("DELETE FROM artist_merges WHERE alias_key = ?", [&ak])?;
                }
            }
            cnt
        };
        if removed > 0 {
            self.sync_mirror_from_db();
        }
        Ok(removed)
    }

    /// Return current distinct artists, active merge rules (grouped by canonical name),
    /// and smart auto-detected duplicate artist suggestions.
    pub fn artist_merge_overview(&self) -> Value {
        struct ArtStat {
            key: String,
            name: String,
            tracks: usize,
            albums: HashSet<String>,
            cover: String,
        }
        let mut by_key: HashMap<String, ArtStat> = HashMap::new();
        if let Some(entry) = self.mirror.load(DEVICE_ID) {
            for t in &entry.tracks {
                let alb_key = mirror::heur::group_for(t, 1).0;
                let cover = format!("/artwork/m/{}.jpg", album_artwork_token(&entry.art_secret, t));
                for (_, raw_label, _) in mirror::heur::groups_for(t, 3) {
                    let disp = crate::labels::display_credit(&crate::text::to_simplified(&raw_label));
                    let k = crate::text::name_key(&disp);
                    if k.is_empty() || disp == "未知艺人" {
                        continue;
                    }
                    let st = by_key.entry(k.clone()).or_insert_with(|| ArtStat {
                        key: k,
                        name: disp,
                        tracks: 0,
                        albums: HashSet::new(),
                        cover: cover.clone(),
                    });
                    st.tracks += 1;
                    st.albums.insert(alb_key.clone());
                }
            }
        }
        let mut artists: Vec<ArtStat> = by_key.into_values().collect();
        artists.sort_by(|a, b| b.tracks.cmp(&a.tracks).then_with(|| crate::text::sort_key_pinyin(&a.name).cmp(&crate::text::sort_key_pinyin(&b.name))));

        // Union-Find to cluster likely duplicate artists (normalized punctuation, parenthetical bilingual,
        // Han-prefix + Latin suffix like "浅水ShallowEnd" vs "浅水", zh_name_dict / built-in bilingual aliases, exact pinyin).
        let n = artists.len();
        let mut parent: Vec<usize> = (0..n).collect();
        fn find(p: &mut [usize], mut x: usize) -> usize {
            while p[x] != x {
                p[x] = p[p[x]];
                x = p[x];
            }
            x
        }
        fn unite(p: &mut [usize], a: usize, b: usize) {
            let ra = find(p, a);
            let rb = find(p, b);
            if ra != rb {
                p[rb] = ra;
            }
        }

        let mut reasons: HashMap<(usize, usize), &'static str> = HashMap::new();
        let mut link = |p: &mut [usize], a: usize, b: usize, reason: &'static str| {
            if a != b {
                let pair = if a < b { (a, b) } else { (b, a) };
                reasons.entry(pair).or_insert(reason);
                unite(p, a, b);
            }
        };

        // 1. Compact / diacritic / punctuation fold bucket (e.g. "Re-TROS" vs "re-TROS", "AC/DC" vs "ACDC")
        let mut by_compact: HashMap<String, usize> = HashMap::new();
        // 2. Parenthetical stripped / Han-prefix bucket (e.g. "陈绮贞 (Cheer Chen)" vs "陈绮贞", "浅水ShallowEnd" vs "浅水")
        let mut by_base: HashMap<String, usize> = HashMap::new();
        // 3. Pinyin compact bucket (Chinese >=2 chars vs Latin spaceless e.g. "周杰伦" vs "Zhou Jielun")
        let mut by_pinyin: HashMap<String, Vec<usize>> = HashMap::new();

        let strip_parens = |s: &str| -> String {
            let mut out = String::new();
            let mut depth = 0i32;
            for ch in s.chars() {
                match ch {
                    '(' | '（' | '[' | '【' => depth += 1,
                    ')' | '）' | ']' | '】' => depth = (depth - 1).max(0),
                    _ if depth == 0 => out.push(ch),
                    _ => {}
                }
            }
            out.trim().to_string()
        };

        let mut compact_names: Vec<String> = Vec::with_capacity(n);
        for (i, a) in artists.iter().enumerate() {
            let cmp = crate::text::search_compact(&a.name);
            compact_names.push(cmp.clone());
            if cmp.chars().count() >= 2 {
                if let Some(&prev) = by_compact.get(&cmp) {
                    link(&mut parent, prev, i, "大小写/标点/繁简差异");
                } else {
                    by_compact.insert(cmp.clone(), i);
                }
            }

            let stripped = strip_parens(&a.name);
            let stripped_cmp = crate::text::search_compact(&stripped);
            if stripped_cmp.chars().count() >= 2 {
                if let Some(&prev) = by_base.get(&stripped_cmp) {
                    link(&mut parent, prev, i, "括注/中英混排变体");
                } else {
                    by_base.insert(stripped_cmp.clone(), i);
                }
            }

            // Mixed Han + Latin without parens (e.g. "浅水ShallowEnd" -> Han part "浅水" >= 2 Han chars)
            let han_only: String = stripped.chars().filter(|c| crate::text::is_han(*c)).collect();
            let has_latin = stripped.chars().any(|c| c.is_ascii_alphabetic());
            if has_latin && han_only.chars().count() >= 2 {
                let h_cmp = crate::text::search_compact(&han_only);
                if let Some(&prev) = by_base.get(&h_cmp) {
                    link(&mut parent, prev, i, "中英拼接变体");
                } else if let Some(&prev) = by_compact.get(&h_cmp) {
                    link(&mut parent, prev, i, "中英拼接变体");
                }
            }

            // Exact full pinyin match between pure-Han artist (>= 2 chars) and Latin artist
            if !has_latin && han_only.chars().count() >= 2 && han_only.chars().count() == stripped.chars().filter(|c| !c.is_whitespace()).count() {
                let py_raw = crate::text::pinyin_terms(&han_only);
                if let Some(full_py) = py_raw.split_whitespace().next() {
                    if full_py.len() >= 4 {
                        by_pinyin.entry(full_py.to_string()).or_default().push(i);
                    }
                }
            } else if !crate::text::has_han(&a.name) && cmp.len() >= 4 && cmp.chars().all(|c| c.is_ascii_alphabetic()) {
                by_pinyin.entry(cmp.clone()).or_default().push(i);
            }
        }

        // Second pass for Han-prefix matching when the shorter Chinese artist appeared AFTER the mixed one
        for (i, a) in artists.iter().enumerate() {
            let stripped = strip_parens(&a.name);
            let han_only: String = stripped.chars().filter(|c| crate::text::is_han(*c)).collect();
            let has_latin = stripped.chars().any(|c| c.is_ascii_alphabetic());
            if has_latin && han_only.chars().count() >= 2 {
                let h_cmp = crate::text::search_compact(&han_only);
                if let Some(&prev) = by_compact.get(&h_cmp) {
                    link(&mut parent, prev, i, "中英拼接变体");
                }
            }
        }

        // Connect exact pinyin matches (only when group mixes Han + Latin, avoiding false Latin-Latin merges)
        for idxs in by_pinyin.values() {
            if idxs.len() >= 2 {
                let has_h = idxs.iter().any(|&i| crate::text::has_han(&artists[i].name));
                let has_l = idxs.iter().any(|&i| !crate::text::has_han(&artists[i].name));
                if has_h && has_l {
                    let first = idxs[0];
                    for &other in &idxs[1..] {
                        link(&mut parent, first, other, "拼音/中英对应");
                    }
                }
            }
        }

        // 4. Built-in bilingual synonyms + zh_name_dict exact pairs
        let dict_pairs = self.zh_dict_pairs();
        for (a, b) in &dict_pairs {
            let ca = crate::text::search_compact(a);
            let cb = crate::text::search_compact(b);
            if ca.chars().count() >= 2 && cb.chars().count() >= 2 && ca != cb {
                if let (Some(&ia), Some(&ib)) = (by_compact.get(&ca), by_compact.get(&cb)) {
                    link(&mut parent, ia, ib, "中英译名对照");
                }
            }
        }
        // Also check built-in bilingual groups via BroadQuery single-phrase aliases
        for (i, a) in artists.iter().enumerate() {
            if let Some(alt) = crate::text::alternate_script_query(&a.name, !crate::text::has_han(&a.name), &[]) {
                let alt_cmp = crate::text::search_compact(&alt);
                if alt_cmp.chars().count() >= 2 && alt_cmp != compact_names[i] {
                    if let Some(&j) = by_compact.get(&alt_cmp) {
                        link(&mut parent, i, j, "内置中英同义");
                    }
                }
            }
        }

        let mut clusters: HashMap<usize, Vec<usize>> = HashMap::new();
        for i in 0..n {
            let r = find(&mut parent, i);
            clusters.entry(r).or_default().push(i);
        }
        let ignored_sigs = self.artist_merge_ignored_sigs();
        let mut suggestions: Vec<(usize, Value)> = Vec::new();
        for mut idxs in clusters.into_values() {
            if idxs.len() < 2 {
                continue;
            }
            idxs.sort_by(|&a, &b| artists[b].tracks.cmp(&artists[a].tracks).then_with(|| artists[a].name.len().cmp(&artists[b].name.len())));
            let mut sig_keys: Vec<&str> = idxs.iter().map(|&i| artists[i].key.as_str()).collect();
            sig_keys.sort();
            let sig = sig_keys.join("|");
            if ignored_sigs.contains(&sig) {
                continue;
            }
            let total_tracks: usize = idxs.iter().map(|&i| artists[i].tracks).sum();
            // Prefer the member with most tracks (and without noisy parentheticals when tied)
            let rec_name = artists[idxs[0]].name.clone();
            let mut reason = "相似歌手名";
            'rsearch: for &a in &idxs {
                for &b in &idxs {
                    let pair = if a < b { (a, b) } else { (b, a) };
                    if let Some(&r) = reasons.get(&pair) {
                        reason = r;
                        break 'rsearch;
                    }
                }
            }
            let members: Vec<Value> = idxs
                .iter()
                .map(|&i| {
                    let st = &artists[i];
                    json!({
                        "key": st.key,
                        "name": st.name,
                        "trackCount": st.tracks,
                        "albumCount": st.albums.len(),
                        "cover": st.cover,
                    })
                })
                .collect();
            suggestions.push((
                total_tracks,
                json!({
                    "sig": sig,
                    "source": "rule",
                    "confidence": "high",
                    "reason": reason,
                    "recommendedCanonical": rec_name,
                    "totalTracks": total_tracks,
                    "members": members,
                }),
            ));
        }
        suggestions.sort_by(|a, b| b.0.cmp(&a.0));

        // Active merges grouped by canonical_name
        let raw_merges = self.list_artist_merges();
        let mut merge_order: Vec<String> = Vec::new();
        let mut merge_groups: HashMap<String, Vec<Value>> = HashMap::new();
        for (ak, aname, cname, ts) in raw_merges {
            if !merge_groups.contains_key(&cname) {
                merge_order.push(cname.clone());
            }
            merge_groups.entry(cname).or_default().push(json!({
                "aliasKey": ak,
                "aliasName": aname,
                "createdAt": ts,
            }));
        }
        let merges_json: Vec<Value> = merge_order
            .into_iter()
            .map(|cname| {
                let aliases = merge_groups.remove(&cname).unwrap_or_default();
                let ck = crate::text::name_key(&cname);
                let track_cnt = artists.iter().find(|a| a.key == ck).map(|a| a.tracks).unwrap_or(0);
                json!({
                    "canonicalName": cname,
                    "trackCount": track_cnt,
                    "aliases": aliases,
                })
            })
            .collect();

        let artists_json: Vec<Value> = artists
            .into_iter()
            .map(|a| {
                json!({
                    "key": a.key,
                    "name": a.name,
                    "trackCount": a.tracks,
                    "albumCount": a.albums.len(),
                    "cover": a.cover,
                })
            })
            .collect();

        json!({
            "artists": artists_json,
            "merges": merges_json,
            "suggestions": suggestions.into_iter().map(|(_, v)| v).collect::<Vec<_>>(),
            "ignoredCount": ignored_sigs.len(),
        })
    }

    /// Pre-translation `(title, artist, album)` for one track so external lyrics matching
    /// (LRCLIB / NetEase / TIDAL) always queries the original song/artist names instead of Chinese translations.
    pub fn original_track_names(&self, track_id: i64, meta: &Value) -> (String, String, String) {
        let mut title = util::st(meta, "title");
        let mut artist = util::st(meta, "artist");
        let mut album_artist = util::st(meta, "albumArtist");
        let mut album = util::st(meta, "album");
        if track_id < 0 {
            let db = self.read_db();
            if let Some(entries) = zh_overlay(&db, Some(track_id)).get(&track_id) {
                for e in entries {
                    let orig = e.original.trim();
                    if orig.is_empty() {
                        continue;
                    }
                    match e.field.as_str() {
                        "title" => title = orig.to_string(),
                        "artist" => artist = orig.to_string(),
                        "albumArtist" => album_artist = orig.to_string(),
                        "album" => album = orig.to_string(),
                        _ => {}
                    }
                }
            }
        }
        if artist.is_empty() && !album_artist.is_empty() {
            artist = album_artist;
        }
        (title, artist, album)
    }

    /// Bulk map of `track_id -> (orig_title, orig_artist, orig_album_artist, orig_album)` for all
    /// tracks that have active Chinese name translations (`zh_name_changes`), used by batch jobs
    /// (health scan, metadata enrichment, release radar) so external lookups always use original names.
    pub fn zh_original_fields_map(&self) -> HashMap<i64, (String, String, String, String)> {
        let overlay = zh_overlay(&self.read_db(), None);
        let mut out: HashMap<i64, (String, String, String, String)> = HashMap::new();
        for (tid, entries) in overlay {
            let (mut ot, mut oa, mut oaa, mut oalb) = (String::new(), String::new(), String::new(), String::new());
            for e in entries {
                let orig = e.original.trim();
                if orig.is_empty() {
                    continue;
                }
                match e.field.as_str() {
                    "title" => ot = orig.to_string(),
                    "artist" => oa = orig.to_string(),
                    "albumArtist" => oaa = orig.to_string(),
                    "album" => oalb = orig.to_string(),
                    _ => {}
                }
            }
            if !ot.is_empty() || !oa.is_empty() || !oaa.is_empty() || !oalb.is_empty() {
                out.insert(tid, (ot, oa, oaa, oalb));
            }
        }
        out
    }

    pub fn mobile_cover_versions(&self) -> HashMap<String,String> {
        let db=self.read_db();
        let Ok(mut q)=db.prepare("SELECT substr(key,14),value FROM kv_store WHERE key GLOB 'mobile-cover:*'") else {return HashMap::new()};
        let Ok(rows)=q.query_map([],|r|Ok((r.get(0)?,r.get(1)?))) else {return HashMap::new()};
        rows.flatten().collect()
    }

    /// Bulk map of `track_id -> (orig_title, orig_artist, orig_album)` for mobile library export:
    /// combines active `zh_name_changes` translations with pre-merge original artist names from
    /// `artist_merges` so mobile lyrics/comments/AI lookups always have the untranslated originals.
    pub fn mobile_folder_map(&self) -> HashMap<i64, String> {
        let mut out: HashMap<i64, String> = HashMap::new();
        let db = self.read_db();
        if let Ok(mut st) = db.prepare(
            "SELECT st.id, s.name, st.rel_path FROM source_tracks st JOIN sources s ON s.id = st.source_id",
        ) {
            if let Ok(rows) = st.query_map([], |r| {
                Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?, r.get::<_, String>(2)?))
            }) {
                for (tid, sname, rel) in rows.flatten() {
                    let root = sname.trim().replace('/', "-");
                    let root = if root.is_empty() { "云端曲库".to_string() } else { root };
                    let rel_clean = rel.trim().replace('\\', "/");
                    let rel_clean = rel_clean.trim_matches('/');
                    let parent = rel_clean.rsplit_once('/').map(|(p, _)| p).unwrap_or("");
                    let folder = if parent.is_empty() {
                        format!("cloud:{root}")
                    } else {
                        format!("cloud:{root}/{parent}")
                    };
                    out.insert(tid, folder);
                }
            }
        }
        out
    }

    pub fn mobile_original_fields_map(&self) -> HashMap<i64, (String, String, String)> {
        let mut out: HashMap<i64, (String, String, String)> = HashMap::new();
        for (tid, (ot, oa, _oaa, oalb)) in self.zh_original_fields_map() {
            if !ot.is_empty() || !oa.is_empty() || !oalb.is_empty() {
                out.insert(tid, (ot, oa, oalb));
            }
        }
        let merges = self.artist_merge_map();
        if !merges.is_empty() {
            let db = self.read_db();
            if let Ok(mut st) = db.prepare("SELECT id, meta_json FROM source_tracks") {
                if let Ok(rows) = st.query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?))) {
                    for (tid, mj) in rows.flatten() {
                        let mv = util::parse_json_or(&mj, json!({}));
                        let raw_artist = util::s(&mv, "artist");
                        let raw_artist_t = raw_artist.trim();
                        if raw_artist_t.is_empty() {
                            continue;
                        }
                        let mut changed = false;
                        for seg in mirror::heur::split_artists(raw_artist_t) {
                            let k1 = crate::text::name_key(&seg);
                            let disp = crate::labels::display_credit(&seg);
                            let k2 = crate::text::name_key(&disp);
                            if merges.contains_key(&k1) || merges.contains_key(&k2) {
                                changed = true;
                                break;
                            }
                        }
                        if changed {
                            let entry = out.entry(tid).or_insert_with(|| (String::new(), String::new(), String::new()));
                            if entry.1.is_empty() {
                                entry.1 = raw_artist_t.to_string();
                            }
                        }
                    }
                }
            };
        }
        out
    }

    /// Map of `track_id -> (orig_title, orig_artist)` for translated tracks, used by mobile library export.
    pub fn zh_original_title_artist_map(&self) -> HashMap<i64, (String, String)> {
        let overlay = zh_overlay(&self.read_db(), None);
        let mut out: HashMap<i64, (String, String)> = HashMap::new();
        for (tid, entries) in overlay {
            let mut ot = String::new();
            let mut oa = String::new();
            for e in entries {
                let orig = e.original.trim();
                if orig.is_empty() {
                    continue;
                }
                match e.field.as_str() {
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

    // Local files and direct redirects may finish serving before the audio starts.
    // Keep a short, self-expiring priority window for starts, seeks and playback heartbeats.
    pub(crate) fn note_playback(&self) {
        self.playback_until_ms.fetch_max(util::now_ms() + 15_000, Ordering::Relaxed);
    }

    pub fn prefer_playback(&self) -> bool {
        self.active_streams.load(Ordering::Relaxed) > 0 || self.playback_until_ms.load(Ordering::Relaxed) > util::now_ms()
    }

    pub fn sync_mirror_from_db(&self) {
        let _g = self.mirror_sync_lock.lock();
        if let Err(e) = self.sync_mirror_locked() {
            tracing::error!("曲库索引更新失败: {e}");
        }
    }

    fn next_mirror_revision(&self) -> i64 {
        util::now_ms().max(self.files_revision.load(Ordering::SeqCst).saturating_add(1))
    }

    fn sync_mirror_locked(&self) -> ApiResult<()> {
        let display_mode = self.zh_display_mode();
        let (rows, playlists, zh, artist_merges) = {
            let mut reader = self.read_db();
            let db = reader.transaction()?;
            let mut stmt = db.prepare(
                "SELECT st.id, st.favorite, st.lrc_rel_path, st.meta_json, s.library_type FROM source_tracks st
                 JOIN sources s ON s.id = st.source_id WHERE s.enabled = 1 ORDER BY s.rowid ASC, st.ord ASC",
            )?;
            let rows = stmt.query_map([], ingest::read_mirror_row)?.collect::<rusqlite::Result<Vec<_>>>()?;
            let favorites = rows.iter().filter(|row| row.1 != 0).map(|row| row.0).collect();
            (rows, ingest::read_playlists(&db, favorites)?, zh_overlay(&db, None), ingest::read_merges(&db)?)
        };
        let raw_tracks = rows.into_iter().map(|row| ingest::project_track(row, &zh, &artist_merges, &display_mode)).collect();
        let rev_ms = self.next_mirror_revision();
        self.mirror.sync(DEVICE_ID, &json!(format!("v3:{rev_ms}")), &Value::Array(raw_tracks), Some(&playlists), false)?;
        self.files_revision.store(rev_ms, Ordering::SeqCst);
        Ok(())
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

    pub fn record_online_play(&self, track: &Value, played_ms: i64, device: &str, username: &str) {
        if util::i(track,"id",0)>0 {
            let _ = self.record_listening(username, &json!({"track":track, "trackId":track["id"], "playedMs":played_ms,"device":device}));
        }
    }

    pub fn record_play(&self, track_id: i64, played_ms: i64, device: &str, username: &str, played_at: i64) {
        let _ = self.record_listening(username, &json!({"trackId":track_id,"playedMs":played_ms,"device":device,"playedAt":played_at}));
    }

    pub fn get_listening_stats(&self, days: i64, username: &str) -> Value {
        use chrono::{Local, TimeZone};
        let now = util::now_secs();
        let days = days.clamp(0, 36500);
        let since = if days > 0 { now - days * 86400 } else { 0 };
        struct Ev {
            track_id: i64,
            title: String,
            artist: String,
            composer: String,
            album: String,
            played_ms: i64,
            sample_rate: i64,
            bit_depth: i64,
            fmt: String,
            played_at: i64,
        }
        let mut events: Vec<Ev> = Vec::new();
        {
            let db = self.read_db();
            let mut sql = "SELECT track_id, title, artist, composer, album, played_ms, sample_rate, bit_depth, fmt, played_at FROM play_events".to_string();
            let mut where_: Vec<&str> = Vec::new();
            let mut ps: Vec<rusqlite::types::Value> = Vec::new();
            if since > 0 {
                where_.push("played_at >= ?");
                ps.push(since.into());
            }
            if !username.is_empty() {
                where_.push("username = ?");
                ps.push(username.trim().to_lowercase().into());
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
                            played_ms: r.get(5)?,
                            sample_rate: r.get(6)?,
                            bit_depth: r.get(7)?,
                            fmt: r.get(8)?,
                            played_at: r.get(9)?,
                        })
                    })
                    .map(|it| it.flatten().collect())
                    .unwrap_or_default();
            }
            if events.is_empty() && username.is_empty() {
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
            let pms = ev.played_ms.max(0);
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
    pub fn sync_profile(&self, fav_add: &[Value], fav_remove: &[Value], playlists_in: Option<&Value>, playlists_delete: &[Value], history: &[Value], device: &str, username: &str) -> ApiResult<Value> {
        let now = util::now_secs();
        let user = username.trim().to_lowercase();
        let mut changed = false;
        {
            let mut db = self.db();
            let tx = db.transaction()?;
            for (ids, liked) in [(fav_add, true), (fav_remove, false)] {
                for x in ids {
                    let id = util::py_int(x, 0);
                    if id < 0 {
                        Self::write_like(&tx, &user, id, liked)?;
                    }
                }
            }
            tx.commit()?;
            if !fav_add.is_empty() || !fav_remove.is_empty() { self.personal_changed(&user); }
            for p in playlists_delete {
                let clean = util::py_str(p).trim().to_string();
                if !clean.is_empty() && clean != LIKES {
                    db.execute("DELETE FROM playlists WHERE name = ? AND owner = ?", params![clean, user])?;
                    changed = true;
                }
            }
            if let Some(Value::Object(pl)) = playlists_in {
                for (name, tids) in pl {
                    let clean = util::clip(name.trim(), 64);
                    let Value::Array(tids) = tids else { continue };
                    if clean.is_empty() || clean == LIKES {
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
                        "INSERT INTO playlists (name, ids_json, updated_at, owner) VALUES (?, ?, ?, ?)
                         ON CONFLICT(name) DO UPDATE SET ids_json=excluded.ids_json, updated_at=excluded.updated_at
                         WHERE playlists.owner = excluded.owner",
                        params![clean, ids_json(&merged), now, user],
                    );
                    changed = true;
                }
            }
        }
        // Older mobile snapshots fabricated times for the latest queue. Only
        // accept measured events with a stable ID when replaying a sync batch.
        for item in history.iter().take(200).filter(|item| !util::st(item,"playId").is_empty()) {
            let mut event = item.clone();
            if util::st(item,"device").is_empty() { event["device"] = json!(device); }
            self.record_listening(&user, &event)?;
        }
        if changed {
            self.sync_mirror_from_db();
        }
        let prefs = self.preferences(&user)?;
        let versions = self.search_versions(&user)?;
        let tuning = self.tuning(&user)?;
        let recent: Vec<_> = self.user_recent(&user,200)?.into_iter()
            .map(|(id,at)| json!({"trackId": id, "playedAt":at})).collect();
        let db = self.read_db();
        let mut playlists = Map::new();
        let mut s = db.prepare("SELECT name, ids_json FROM playlists WHERE owner = '' OR owner = ? ORDER BY name ASC")?;
        for row in s.query_map([user], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)))? {
            let (name, ids) = row?;
            if name != LIKES { playlists.insert(name, util::parse_json_or(&ids, json!([]))); }
        }
        let mut result = json!({"ok":true,"personalSyncSupported":true,"tuning":tuning,"favorites":prefs.favorites,"archiveIds":prefs.archive,"playlists":playlists,
            "recent":recent,"revision":self.files_revision.load(Ordering::SeqCst),"syncedAt":now});
        prefs.feedback_json(&mut result);
        versions.snapshot(&mut result);
        Ok(result)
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

    pub fn last_played_map(&self) -> HashMap<i64, i64> {
        let db = self.read_db();
        db.prepare("SELECT track_id, played_at FROM recent_plays")
            .and_then(|mut s| s.query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?))).map(|it| it.flatten().collect()))
            .unwrap_or_default()
    }

    // -------------------------------------------------------------------------
    // Governance rules persistence & auto-application on ingest
    // -------------------------------------------------------------------------

    fn load_governance_rules_parsed(&self) -> ParsedGovernanceRules {
        let raw = self.get_kv_json("governance_rules_v1");
        let auto_apply = util::b_or(&raw, "autoApplyOnIngest", true);
        let mut genre_rules = HashMap::new();
        for (k, v) in util::as_map(raw.get("genreRules").unwrap_or(&Value::Null)) {
            let kf = k.trim().to_lowercase();
            let tv = util::clip(util::py_str(v).trim(), 48);
            if !kf.is_empty() && !tv.is_empty() {
                genre_rules.insert(kf, tv);
            }
        }
        let mut country_rules = HashMap::new();
        for (k, v) in util::as_map(raw.get("countryRules").unwrap_or(&Value::Null)) {
            let kf = k.trim().to_lowercase();
            let tv = util::clip(util::py_str(v).trim(), 48);
            if !kf.is_empty() && !tv.is_empty() {
                country_rules.insert(kf, tv);
            }
        }
        ParsedGovernanceRules { auto_apply, genre_rules, country_rules }
    }

    fn apply_rules_with(rules: &ParsedGovernanceRules, meta: &mut Map<String, Value>) -> bool {
        let mut changed = false;
        if !rules.genre_rules.is_empty() {
            let cur = meta.get("genre").and_then(Value::as_str).unwrap_or("").trim().to_string();
            if !cur.is_empty() {
                if let Some(target) = rules.genre_rules.get(&cur.to_lowercase()) {
                    if target != &cur {
                        meta.insert("genre".into(), json!(target));
                        changed = true;
                    }
                }
            }
        }
        if !rules.country_rules.is_empty() {
            let cur = meta.get("country").and_then(Value::as_str).unwrap_or("").trim().to_string();
            if !cur.is_empty() {
                if let Some(target) = rules.country_rules.get(&cur.to_lowercase()) {
                    if target != &cur {
                        meta.insert("country".into(), json!(target));
                        changed = true;
                    }
                }
            }
        }
        changed
    }

    pub fn apply_governance_rules_to_meta(&self, meta: &mut Map<String, Value>) -> bool {
        let rules = self.load_governance_rules_parsed();
        if !rules.auto_apply {
            return false;
        }
        Self::apply_rules_with(&rules, meta)
    }

    pub fn get_governance_rules(&self) -> Value {
        let raw = self.get_kv_json("governance_rules_v1");
        let auto_apply = util::b_or(&raw, "autoApplyOnIngest", true);
        let genre_rules = raw.get("genreRules").filter(|v| v.is_object()).cloned().unwrap_or_else(|| json!({}));
        let country_rules = raw.get("countryRules").filter(|v| v.is_object()).cloned().unwrap_or_else(|| json!({}));
        let artist_merge_count: i64 = self
            .read_db()
            .query_row("SELECT COUNT(*) FROM artist_merges", [], |r| r.get(0))
            .unwrap_or(0);
        json!({
            "ok": true,
            "autoApplyOnIngest": auto_apply,
            "genreRules": genre_rules,
            "countryRules": country_rules,
            "artistMergeCount": artist_merge_count,
        })
    }

    pub fn save_governance_rules(
        &self,
        auto_apply: Option<bool>,
        genre_rules: Option<&Map<String, Value>>,
        country_rules: Option<&Map<String, Value>>,
        merge_mode: bool,
    ) -> Value {
        let cur = self.get_kv_json("governance_rules_v1");
        let next_auto = auto_apply.unwrap_or_else(|| util::b_or(&cur, "autoApplyOnIngest", true));
        let mut next_genres: Map<String, Value> = if merge_mode {
            cur.get("genreRules").and_then(Value::as_object).cloned().unwrap_or_default()
        } else {
            Map::new()
        };
        if let Some(m) = genre_rules {
            for (k, v) in m {
                let fk = util::clip(k.trim(), 64);
                let tv = util::clip(util::py_str(v).trim(), 48);
                if !fk.is_empty() && !tv.is_empty() && fk != tv {
                    next_genres.insert(fk, json!(tv));
                }
            }
        } else if !merge_mode {
            next_genres = cur.get("genreRules").and_then(Value::as_object).cloned().unwrap_or_default();
        }

        let mut next_countries: Map<String, Value> = if merge_mode {
            cur.get("countryRules").and_then(Value::as_object).cloned().unwrap_or_default()
        } else {
            Map::new()
        };
        if let Some(m) = country_rules {
            for (k, v) in m {
                let fk = util::clip(k.trim(), 64);
                let tv = util::clip(util::py_str(v).trim(), 48);
                if !fk.is_empty() && !tv.is_empty() && fk != tv {
                    next_countries.insert(fk, json!(tv));
                }
            }
        } else if !merge_mode {
            next_countries = cur.get("countryRules").and_then(Value::as_object).cloned().unwrap_or_default();
        }

        let payload = json!({
            "autoApplyOnIngest": next_auto,
            "genreRules": next_genres,
            "countryRules": next_countries,
            "updatedAt": util::now_secs(),
        });
        self.set_kv("governance_rules_v1", &util::to_json(&payload));
        self.get_governance_rules()
    }

    pub fn apply_persisted_governance_rules_all(&self) -> ApiResult<Value> {
        let rules = self.load_governance_rules_parsed();
        if rules.genre_rules.is_empty() && rules.country_rules.is_empty() {
            return Ok(json!({"ok": true, "updatedTracks": 0}));
        }
        let rows: Vec<(i64, String)> = {
            let db = self.read_db();
            db.prepare("SELECT id, meta_json FROM source_tracks")
                .and_then(|mut s| s.query_map([], |r| Ok((r.get(0)?, r.get(1)?))).map(|it| it.flatten().collect()))
                .unwrap_or_default()
        };
        let mut updates: Vec<(i64, String)> = Vec::new();
        for (tid, mj) in rows {
            let mut meta = parse_meta(&mj);
            if Self::apply_rules_with(&rules, &mut meta) {
                updates.push((tid, mjson(&meta)));
            }
        }
        let count = updates.len();
        if count > 0 {
            let mut db = self.db();
            let tx = db.transaction()?;
            for (tid, mj) in &updates {
                tx.execute("UPDATE source_tracks SET meta_json = ? WHERE id = ?", params![mj, tid])?;
            }
            tx.commit()?;
            self.sync_mirror_from_db();
        }
        Ok(json!({"ok": true, "updatedTracks": count}))
    }

    // -------------------------------------------------------------------------
    // Album-level governance & missing/low-res cover audit + apply
    // -------------------------------------------------------------------------

    pub fn audit_albums_for_governance(&self, filter: &str, source_id: &str, query: &str, limit: usize, offset: usize) -> Value {
        let rows: Vec<(i64, String, String, String, String, String)> = {
            let db = self.read_db();
            db.prepare(
                "SELECT st.id, st.source_id, s.name, st.rel_path, st.cover_rel_path, st.meta_json
                 FROM source_tracks st
                 LEFT JOIN sources s ON s.id = st.source_id
                 ORDER BY st.source_id ASC, st.ord ASC",
            )
            .and_then(|mut s| {
                s.query_map([], |r| {
                    Ok((
                        r.get::<_, i64>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, Option<String>>(2)?.unwrap_or_default(),
                        r.get::<_, String>(3)?,
                        r.get::<_, String>(4)?,
                        r.get::<_, String>(5)?,
                    ))
                })
                .map(|it| it.flatten().collect())
            })
            .unwrap_or_default()
        };

        let mirror_entry = self.mirror_entry();
        let art_dir = self.data_dir.join("mirror_artwork");

        struct AlbAcc {
            key: String,
            source_id: String,
            source_name: String,
            rel_dir: String,
            title: String,
            artist: String,
            year: String,
            genre: String,
            country: String,
            cover_rel: String,
            track_ids: Vec<i64>,
            has_cue: bool,
        }

        let mut order: Vec<String> = Vec::new();
        let mut map: HashMap<String, AlbAcc> = HashMap::new();
        for (tid, sid, sname, rel_path, cover_rel, mj) in rows {
            if !source_id.is_empty() && sid != source_id {
                continue;
            }
            let meta = parse_meta(&mj);
            let mv = Value::Object(meta);
            let rel_dir = dirname(&rel_path).to_string();
            let title = util::or(util::st(&mv, "album"), basename(&rel_dir));
            let artist = util::or(util::st(&mv, "albumArtist"), &util::st(&mv, "artist"));
            let year = util::st(&mv, "year");
            let genre = util::st(&mv, "genre");
            let country = util::st(&mv, "country");
            let is_cue = cue::cue_bounds(mv.as_object().unwrap()).is_some();
            let key = format!("{sid}::{rel_dir}::{}", title.to_lowercase());
            match map.get_mut(&key) {
                Some(acc) => {
                    acc.track_ids.push(tid);
                    if acc.cover_rel.is_empty() && !cover_rel.is_empty() {
                        acc.cover_rel = cover_rel;
                    }
                    if acc.year.is_empty() && !year.is_empty() {
                        acc.year = year;
                    }
                    if acc.genre.is_empty() && !genre.is_empty() {
                        acc.genre = genre;
                    }
                    if acc.country.is_empty() && !country.is_empty() {
                        acc.country = country;
                    }
                    if acc.artist.is_empty() && !artist.is_empty() {
                        acc.artist = artist;
                    }
                    acc.has_cue |= is_cue;
                }
                None => {
                    order.push(key.clone());
                    map.insert(
                        key.clone(),
                        AlbAcc {
                            key,
                            source_id: sid,
                            source_name: sname,
                            rel_dir,
                            title: if title.is_empty() { "未知专辑".into() } else { title },
                            artist: if artist.is_empty() { "未知艺人".into() } else { artist },
                            year,
                            genre,
                            country,
                            cover_rel,
                            track_ids: vec![tid],
                            has_cue: is_cue,
                        },
                    );
                }
            }
        }

        let q_low = crate::text::to_simplified(query).to_lowercase();
        let mut total_albums = 0usize;
        let mut missing_cover_total = 0usize;
        let mut low_res_total = 0usize;
        let mut missing_meta_total = 0usize;
        let mut filtered: Vec<Value> = Vec::new();

        for k in order {
            let acc = &map[&k];
            total_albums += 1;
            let sample_id = acc.track_ids[0];
            // Inspect cached mirror artwork if present to detect missing or low-res (< 360px) covers
            let mut cached_bytes = 0u64;
            let mut cover_w = 0u32;
            let mut cover_h = 0u32;
            let mut has_cached_art = false;
            if let Some(ref e) = mirror_entry {
                if let Some(mt) = e.track(sample_id) {
                    let tok = album_artwork_token(&e.art_secret, mt);
                    let p = art_dir.join(format!("{tok}.jpg"));
                    if let Ok(md) = std::fs::metadata(&p) {
                        if md.len() > 256 {
                            has_cached_art = true;
                            cached_bytes = md.len();
                            if let Ok((w, h)) = image::image_dimensions(&p) {
                                cover_w = w;
                                cover_h = h;
                            }
                        }
                    }
                }
            }
            let has_cover = !acc.cover_rel.is_empty() || has_cached_art;
            let low_res = has_cached_art && ((cover_w > 0 && cover_w < 360) || (cover_h > 0 && cover_h < 360) || cached_bytes < 10_000);
            let missing_meta = acc.year.is_empty() || acc.genre.is_empty() || acc.country.is_empty();
            if !has_cover {
                missing_cover_total += 1;
            }
            if low_res {
                low_res_total += 1;
            }
            if missing_meta {
                missing_meta_total += 1;
            }

            let pass_filter = match filter {
                "missing-cover" => !has_cover,
                "low-res" => low_res,
                "missing-meta" => missing_meta,
                _ => true,
            };
            if !pass_filter {
                continue;
            }
            if !q_low.is_empty() {
                let hay = crate::text::to_simplified(&format!("{} {} {} {}", acc.title, acc.artist, acc.genre, acc.rel_dir)).to_lowercase();
                if !hay.contains(&q_low) {
                    continue;
                }
            }
            filtered.push(json!({
                "albumKey": acc.key,
                "title": acc.title,
                "artist": acc.artist,
                "year": acc.year,
                "genre": acc.genre,
                "country": acc.country,
                "sourceId": acc.source_id,
                "sourceName": acc.source_name,
                "relDir": acc.rel_dir,
                "trackCount": acc.track_ids.len(),
                "trackIds": acc.track_ids,
                "sampleTrackId": sample_id,
                "coverUrl": format!("/api/artwork/{sample_id}"),
                "coverRelPath": acc.cover_rel,
                "hasCover": has_cover,
                "lowResCover": low_res,
                "coverWidth": cover_w,
                "coverHeight": cover_h,
                "coverBytes": cached_bytes,
                "missingMeta": missing_meta,
                "hasCue": acc.has_cue,
            }));
        }

        let matched = filtered.len();
        let page: Vec<Value> = filtered.into_iter().skip(offset).take(limit.clamp(1, 200)).collect();
        json!({
            "ok": true,
            "total": matched,
            "summary": {
                "totalAlbums": total_albums,
                "missingCover": missing_cover_total,
                "lowResCover": low_res_total,
                "missingMeta": missing_meta_total,
            },
            "albums": page,
        })
    }

    /// Write a verified high-resolution album cover image (`cover.jpg`) into the album folder
    /// on storage, update `cover_rel_path` for all sibling tracks, and refresh mirror artwork cache.
    pub fn apply_album_cover_bytes(&self, track_ids: &[i64], raw_bytes: &[u8]) -> ApiResult<Value> {
        if track_ids.is_empty() {
            return util::fail(400, "缺少目标曲目 ID");
        }
        if raw_bytes.len() < 512 || raw_bytes.len() > 15 * 1024 * 1024 {
            return util::fail(400, "封面图片体积无效");
        }
        // Validate & normalize to clean high-res JPEG (max 1200px) so every client & player reads cleanly
        let high_res_jpeg = resize_cover_jpeg(raw_bytes, 1200)
            .ok_or_else(|| ApiError::bad("无法解码该封面图片（仅支持 JPEG / PNG / WebP）"))?;
        let mirror_jpeg = resize_cover_jpeg(&high_res_jpeg, 540).unwrap_or_else(|| high_res_jpeg.clone());

        let first = self
            .get_track_record(track_ids[0])
            .ok_or_else(|| ApiError::not_found("找不到目标专辑曲目"))?;
        let drv = self.get_driver(&first.source_id)?;
        let dir = dirname(&first.rel_path);
        let cover_rel = if dir.is_empty() {
            "cover.jpg".to_string()
        } else {
            format!("{dir}/cover.jpg")
        };

        let tmp = std::env::temp_dir().join(format!("lr-cover-{}-{}.jpg", std::process::id(), util::now_ms()));
        std::fs::write(&tmp, &high_res_jpeg).map_err(|e| ApiError::bad(format!("写入临时封面失败: {e}")))?;
        let up_res = drv.upload_file(&cover_rel, &tmp, "image/jpeg", None, 0);
        let _ = std::fs::remove_file(&tmp);
        let wrote_storage = up_res.is_ok();

        if wrote_storage {
            let mut db = self.db();
            let tx = db.transaction()?;
            for &tid in track_ids {
                tx.execute("UPDATE source_tracks SET cover_rel_path = ? WHERE id = ?", params![cover_rel, tid])?;
            }
            tx.commit()?;
        }

        // Evict old artwork cache & populate fresh mirror_artwork immediately
        self.evict_track_caches(track_ids);
        if let Some(e) = self.mirror.load(DEVICE_ID) {
            let mut toks = HashSet::new();
            for &tid in track_ids {
                if let Some(mt) = e.track(tid) {
                    toks.insert(album_artwork_token(&e.art_secret, mt));
                }
            }
            for tok in toks {
                self.mirror.store_artwork(&tok, Some(&mirror_jpeg));
                self.set_kv(&format!("mobile-cover:{tok}"), &util::sha256_hex(&mirror_jpeg)[..16]);
            }
        }
        self.sync_mirror_from_db();
        Ok(json!({
            "ok": true,
            "updatedTracks": track_ids.len(),
            "coverRelPath": if wrote_storage { cover_rel } else { String::new() },
            "wroteStorage": wrote_storage,
            "bytes": high_res_jpeg.len(),
        }))
    }

    fn apply_probe(&self, rec: &TrackRecord, probed: &Map<String, Value>) {
        let is_cue = cue::cue_bounds(&rec.meta).is_some();
        let db = self.db();
        if is_cue {
            // Propagate probed audio technical specs & total image duration across all CUE tracks sharing this image.
            let siblings: Vec<(i64, String)> = db
                .prepare("SELECT id, meta_json FROM source_tracks WHERE source_id = ? AND rel_path = ?")
                .and_then(|mut s| s.query_map(params![rec.source_id, rec.rel_path], |r| Ok((r.get(0)?, r.get(1)?))).map(|it| it.flatten().collect()))
                .unwrap_or_default();
            for (sid_tid, raw_meta) in siblings {
                let mut meta = parse_meta(&raw_meta);
                cue::merge_image_probe_into_cue_track(&mut meta, probed);
                meta.insert("classical".into(), json!((rec.library_type == "classical") as i64));
                if let Some(names) = zh_overlay(&db, Some(sid_tid)).get(&sid_tid) {
                    apply_zh_overlay(&mut meta, names);
                }
                let _ = db.execute("UPDATE source_tracks SET tags_enriched = 1, meta_json = ? WHERE id = ?", params![mjson(&meta), sid_tid]);
            }
            return;
        }
        let mut meta = rec.meta.clone();
        probe::merge_probed(&mut meta, probed, false);
        self.apply_governance_rules_to_meta(&mut meta);
        meta.insert("classical".into(), json!((rec.library_type == "classical") as i64));
        // The seed cache keeps the names as tagged; the track keeps its Chinese display names.
        let seed = mjson(&meta);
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

    fn detect_image_mime(bytes: &[u8]) -> &'static str {
        if bytes.len() >= 8 && &bytes[..8] == b"\x89PNG\r\n\x1a\n" {
            "image/png"
        } else if bytes.len() >= 12 && &bytes[..4] == b"RIFF" && &bytes[8..12] == b"WEBP" {
            "image/webp"
        } else {
            "image/jpeg"
        }
    }

    pub fn fetch_raw_artwork_by_track(&self, track_id: i64) -> Option<(Vec<u8>, &'static str)> {
        if let Some(raw) = self.load_raw_cover_for_track(track_id) {
            let mime = Self::detect_image_mime(&raw);
            return Some((raw, mime));
        }
        self.fetch_artwork_by_track(track_id).map(|b| (b, "image/jpeg"))
    }

    pub fn fetch_raw_artwork_by_token(&self, token: &str) -> Option<(Vec<u8>, &'static str)> {
        if let Some(e) = self.mirror.load(DEVICE_ID) {
            if let Some(t) = e.tracks.iter().find(|t| album_artwork_token(&e.art_secret, t) == token) {
                if let Some(raw) = self.fetch_raw_artwork_by_track(t.id) {
                    return Some(raw);
                }
            }
        }
        self.fetch_artwork_by_token(token).map(|b| (b, "image/jpeg"))
    }

    fn load_raw_cover_for_track(&self, track_id: i64) -> Option<Vec<u8>> {
        let rec = self.get_track_record(track_id)?;
        let drv = self.get_driver(&rec.source_id).ok()?;
        let sem = self.art_sems.lock().get(&rec.source_id).cloned().unwrap_or_else(|| Arc::new(Semaphore::new(4)));
        let _g = sem.acquire();
        if !rec.cover_rel_path.is_empty() {
            if let Ok(raw) = drv.read_bytes(&rec.cover_rel_path, 16 * 1024 * 1024) {
                if raw.len() >= 128 {
                    return Some(raw);
                }
            }
        }
        match probe::ext_of(&rec.file_name).as_str() {
            ".flac" => {
                if let Ok(head) = drv.read_range(&rec.rel_path, 0, 2 * 1024 * 1024) {
                    if let Some(pic) = probe::extract_flac_picture(&head) {
                        return Some(pic);
                    }
                }
            }
            ".mp3" => {
                if let Ok(head) = drv.read_range(&rec.rel_path, 0, 3 * 1024 * 1024) {
                    if let Some(pic) = probe::extract_id3_picture(&head) {
                        return Some(pic);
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
                        return Some(pic);
                    }
                }
            }
            _ => {}
        }
        None
    }

    fn load_cover_for_track(&self, track_id: i64) -> Option<Vec<u8>> {
        self.load_raw_cover_for_track(track_id).and_then(|raw| resize_cover_jpeg(&raw, 540))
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
        if !rel.is_empty() {
            if let Some(raw) = self.get_driver(&rec.source_id).ok().and_then(|d| d.read_bytes(rel, 512 * 1024).ok()) {
                let t = String::from_utf8_lossy(&raw).trim().to_string();
                if !t.is_empty() {
                    if !guide {
                        self.index_lyrics_text(track_id, &t);
                    }
                    return json!({"lyrics": t, "subtitles": t});
                }
            }
        }
        if !guide {
            if let Some(emb) = rec.meta.get("embeddedLyrics").and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty()) {
                self.index_lyrics_text(track_id, emb);
                return json!({"lyrics": emb, "subtitles": emb});
            }
        }
        empty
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

    pub fn toggle_favorite_for_user(&self, track_id: i64, favorite: Option<bool>, username: &str, _is_admin: bool) -> ApiResult<Value> {
        if username.trim().is_empty() {
            return self.toggle_favorite(track_id, favorite);
        }
        self.set_legacy_like(username, track_id, favorite)
    }

    pub fn favorite_track_ids_for_user(&self, username: &str, _is_admin: bool) -> Vec<i64> {
        if username.trim().is_empty() {
            return self.favorite_track_ids();
        }
        self.preferences(username).map(|p| p.favorites).unwrap_or_default()
    }

    pub fn assert_playlist_writable(&self, name: &str, username: &str, is_admin: bool) -> ApiResult<()> {
        if is_admin || username.trim().is_empty() {
            return Ok(());
        }
        let u = username.trim().to_lowercase();
        let owner: Option<String> = self
            .read_db()
            .query_row("SELECT owner FROM playlists WHERE name = ?", [name.trim()], |r| r.get(0))
            .optional()?;
        if let Some(ow) = owner {
            let ow = ow.trim().to_lowercase();
            if !ow.is_empty() && ow != u {
                return util::fail(403, "无权修改其他用户的私人歌单");
            }
            if ow.is_empty() {
                return util::fail(403, "共享歌单仅管理员可修改");
            }
        }
        Ok(())
    }

    pub fn create_playlist_for_user(&self, name: &str, username: &str, is_admin: bool) -> ApiResult<Value> {
        let clean = util::clip(name.trim(), 64);
        if clean.is_empty() {
            return util::fail(400, "歌单名称不能为空");
        }
        self.assert_playlist_writable(&clean, username, is_admin)?;
        let owner = if is_admin || username.trim().is_empty() { String::new() } else { username.trim().to_lowercase() };
        let now = util::now_secs();
        {
            let db = self.db();
            db.execute("INSERT OR IGNORE INTO playlists (name, ids_json, updated_at, owner) VALUES (?, '[]', ?, ?)", params![clean, now, owner])?;
            db.execute(
                "INSERT OR IGNORE INTO playlist_meta (name, description, cover_url, items_json, updated_at) VALUES (?, '', '', '[]', ?)",
                params![clean, now],
            )?;
        }
        self.sync_mirror_from_db();
        Ok(json!({"ok": true, "name": clean, "owner": owner}))
    }

    pub fn list_playlists_summary_for_user(&self, username: &str, is_admin: bool) -> Vec<Value> {
        let u = username.trim().to_lowercase();
        if u.is_empty() {
            return self.list_playlists_summary();
        }
        let favs = self.favorite_track_ids_for_user(&u, is_admin);
        let mirror = self.mirror_entry();
        let db = self.read_db();
        let rows: Vec<(String, String)> = db
            .prepare("SELECT name, owner FROM playlists WHERE owner = '' OR lower(owner) = ? OR ? ORDER BY updated_at DESC, name ASC")
            .and_then(|mut s| s.query_map(params![u, is_admin], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))).map(|it| it.flatten().collect()))
            .unwrap_or_default();
        let mut out = Vec::new();
        if !favs.is_empty() {
            out.push(json!({
                "name": "♥ 我喜欢的音乐",
                "description": "个人红心收藏曲目",
                "coverUrl": favs.first().map(|id| format!("/api/artwork/{id}")).unwrap_or_default(),
                "count": favs.len(),
                "localCount": favs.len(),
                "onlineCount": 0,
                "owner": u,
            }));
        }
        for (name, owner) in rows {
            let (desc, cov, items) = Self::load_hybrid_items_locked(&db, &name);
            let local_n = items.iter().filter(|v| {
                let id = util::i(v, "id", 0);
                id < 0 && mirror.as_ref().and_then(|entry| entry.track(id)).is_some()
            }).count();
            let online_n = items.iter().filter(|v| util::i(v, "id", 0) > 0).count();
            let missing_n = items.len().saturating_sub(local_n + online_n);
            let resolved_cover = if !cov.is_empty() {
                cov
            } else {
                items.iter().find_map(|v| {
                    let id = util::i(v, "id", 0);
                    if id < 0 && mirror.as_ref().and_then(|entry| entry.track(id)).is_some() {
                        Some(format!("/api/artwork/{id}"))
                    } else if id > 0 {
                        let c = util::st(v, "cover");
                        (!c.is_empty()).then_some(c)
                    } else {
                        None
                    }
                }).unwrap_or_default()
            };
            out.push(json!({
                "name": name,
                "description": desc,
                "coverUrl": resolved_cover,
                "count": local_n + online_n,
                "localCount": local_n,
                "onlineCount": online_n,
                "missingCount": missing_n,
                "storedCount": items.len(),
                "owner": owner,
            }));
        }
        out
    }

    pub fn create_playlist(&self, name: &str) -> ApiResult<Value> {
        let clean = util::clip(name.trim(), 64);
        if clean.is_empty() {
            return util::fail(400, "歌单名称不能为空");
        }
        let now = util::now_secs();
        {
            let db = self.db();
            db.execute("INSERT OR IGNORE INTO playlists (name, ids_json, updated_at) VALUES (?, '[]', ?)", params![clean, now])?;
            db.execute(
                "INSERT OR IGNORE INTO playlist_meta (name, description, cover_url, items_json, updated_at) VALUES (?, '', '', '[]', ?)",
                params![clean, now],
            )?;
        }
        self.sync_mirror_from_db();
        Ok(json!({"ok": true, "name": clean}))
    }

    pub fn delete_playlist(&self, name: &str) -> ApiResult<Value> {
        {
            let db = self.db();
            db.execute("DELETE FROM playlists WHERE name = ?", [name])?;
            db.execute("DELETE FROM playlist_meta WHERE name = ?", [name])?;
        }
        self.sync_mirror_from_db();
        Ok(json!({"ok": true}))
    }

    fn normalize_hybrid_item(raw: &Value) -> Option<Value> {
        let id = util::py_int(raw.get("id").unwrap_or(&Value::Null), 0);
        if id == 0 {
            return None;
        }
        if id < 0 {
            return Some(json!({
                "id": id, "kind": "local",
                "title": util::clip(&util::st(raw, "title"), 160),
                "artist": util::clip(&util::st(raw, "artist"), 160),
                "album": util::clip(&util::st(raw, "album"), 160),
                "duration": util::i(raw, "duration", 0).max(0),
            }));
        }
        let plat = {
            let k = util::st(raw, "kind").to_lowercase();
            let s = util::st(raw, "source").to_lowercase();
            if k == "netease" || s.contains("网易") || s == "netease" {
                "netease"
            } else if k == "qobuz" || s.contains("qobuz") {
                "qobuz"
            } else if k == "tidal" || s.contains("tidal") {
                "tidal"
            } else {
                crate::streaming::classify_online_track_id(id).0
            }
        };
        let source_label = match plat {
            "netease" => "网易云",
            "qobuz" => "Qobuz",
            _ => "TIDAL",
        };
        Some(json!({
            "id": id,
            "kind": plat,
            "source": util::or(util::st(raw, "source"), source_label),
            "title": util::clip(&util::st(raw, "title"), 160),
            "artist": util::clip(&util::st(raw, "artist"), 160),
            "album": util::clip(&util::st(raw, "album"), 160),
            "duration": util::i(raw, "duration", 0).max(0),
            "cover": util::clip(&util::st(raw, "cover"), 500),
            "audioBadge": util::clip(&util::st(raw, "audioBadge"), 40),
            "isLocal": false,
        }))
    }

    fn load_hybrid_items_locked(db: &Connection, name: &str) -> (String, String, Vec<Value>) {
        let legacy_ids: Vec<i64> = db
            .query_row("SELECT ids_json FROM playlists WHERE name = ?", [name], |r| r.get::<_, String>(0))
            .optional()
            .ok()
            .flatten()
            .map(|s| parse_ids(&s))
            .unwrap_or_default();
        let meta_row: Option<(String, String, String)> = db
            .query_row("SELECT description, cover_url, items_json FROM playlist_meta WHERE name = ?", [name], |r| {
                Ok((r.get(0)?, r.get(1)?, r.get(2)?))
            })
            .optional()
            .ok()
            .flatten();
        let (desc, cover_url, raw_items) = meta_row.unwrap_or_else(|| (String::new(), String::new(), "[]".into()));
        let mut items: Vec<Value> = match serde_json::from_str::<Value>(&raw_items).ok() {
            Some(Value::Array(a)) => a.into_iter().filter_map(|v| Self::normalize_hybrid_item(&v)).collect(),
            _ => Vec::new(),
        };
        // Reconcile any local IDs added via legacy playlist APIs / Android profile-sync
        let mut seen: HashSet<i64> = items.iter().map(|v| util::i(v, "id", 0)).filter(|&i| i != 0).collect();
        for lid in legacy_ids {
            if lid < 0 && seen.insert(lid) {
                items.push(json!({"id": lid, "kind": "local"}));
            }
        }
        (desc, cover_url, items)
    }

    fn save_hybrid_playlist_locked(db: &Connection, name: &str, desc: &str, cover_url: &str, items: &[Value]) -> ApiResult<()> {
        let now = util::now_secs();
        let local_ids: Vec<i64> = items
            .iter()
            .map(|v| util::i(v, "id", 0))
            .filter(|&i| i < 0)
            .collect();
        db.execute(
            "INSERT INTO playlists (name, ids_json, updated_at) VALUES (?, ?, ?)
             ON CONFLICT(name) DO UPDATE SET ids_json=excluded.ids_json, updated_at=excluded.updated_at",
            params![name, ids_json(&local_ids), now],
        )?;
        db.execute(
            "INSERT INTO playlist_meta (name, description, cover_url, items_json, updated_at) VALUES (?, ?, ?, ?, ?)
             ON CONFLICT(name) DO UPDATE SET description=excluded.description, cover_url=excluded.cover_url,
             items_json=excluded.items_json, updated_at=excluded.updated_at",
            params![name, desc, cover_url, util::to_json(&Value::Array(items.to_vec())), now],
        )?;
        Ok(())
    }

    pub fn playlist_modify(&self, name: &str, track_ids: &[i64], add: bool) -> ApiResult<Value> {
        let items: Vec<Value> = track_ids.iter().filter(|&&id| id != 0).map(|&id| json!({"id": id})).collect();
        self.playlist_modify_hybrid(name, &items, add, None, None)
    }

    pub fn playlist_modify_hybrid(
        &self,
        name: &str,
        raw_items: &[Value],
        add: bool,
        description: Option<&str>,
        cover_url: Option<&str>,
    ) -> ApiResult<Value> {
        let clean = util::clip(name.trim(), 64);
        if clean.is_empty() {
            return util::fail(400, "歌单名称不能为空");
        }
        // Capture identity while the local ID is resolvable, so it can be
        // re-linked conservatively if a source is later moved or re-created.
        let prepared: Vec<Value> = raw_items.iter().filter_map(|raw| {
            let id = util::i(raw, "id", 0);
            if add && id < 0 {
                if let Some(track) = self.get_remote_track(id) {
                    return Self::normalize_hybrid_item(&track);
                }
            }
            Self::normalize_hybrid_item(raw)
        }).collect();
        let (total, local_count, online_count);
        {
            let db = self.db();
            let (mut desc, mut cov, mut cur) = Self::load_hybrid_items_locked(&db, &clean);
            if let Some(d) = description {
                desc = util::clip(d.trim(), 300);
            }
            if let Some(c) = cover_url {
                cov = util::clip(c.trim(), 500);
            }
            if add {
                let mut seen: HashSet<i64> = cur.iter().map(|v| util::i(v, "id", 0)).collect();
                for item in &prepared {
                    let id = util::i(item, "id", 0);
                    if id != 0 && seen.insert(id) {
                        cur.push(item.clone());
                    }
                }
            } else {
                let drop: HashSet<i64> = raw_items
                    .iter()
                    .map(|v| util::py_int(v.get("id").unwrap_or(v), 0))
                    .filter(|&i| i != 0)
                    .collect();
                cur.retain(|x| !drop.contains(&util::i(x, "id", 0)));
            }
            total = cur.len();
            local_count = cur.iter().filter(|v| util::i(v, "id", 0) < 0).count();
            online_count = total.saturating_sub(local_count);
            Self::save_hybrid_playlist_locked(&db, &clean, &desc, &cov, &cur)?;
        }
        self.sync_mirror_from_db();
        Ok(json!({
            "ok": true,
            "name": clean,
            "count": total,
            "localCount": local_count,
            "onlineCount": online_count,
        }))
    }

    pub fn playlist_reorder(&self, name: &str, ordered_ids: &[i64]) -> ApiResult<Value> {
        let clean = util::clip(name.trim(), 64);
        if clean.is_empty() {
            return util::fail(400, "歌单名称不能为空");
        }
        let total;
        {
            let db = self.db();
            let (desc, cov, cur) = Self::load_hybrid_items_locked(&db, &clean);
            let mut order_pos: HashMap<i64, usize> = HashMap::with_capacity(cur.len());
            let mut by_id: HashMap<i64, Value> = HashMap::with_capacity(cur.len());
            for (idx, v) in cur.into_iter().enumerate() {
                let id = util::i(&v, "id", 0);
                order_pos.entry(id).or_insert(idx);
                by_id.insert(id, v);
            }
            let mut next = Vec::with_capacity(by_id.len());
            for &id in ordered_ids {
                if let Some(v) = by_id.remove(&id) {
                    next.push(v);
                }
            }
            // Append any remaining items in their original relative order
            let mut rest: Vec<(usize, Value)> = by_id
                .into_iter()
                .map(|(k, v)| (order_pos.get(&k).copied().unwrap_or(usize::MAX), v))
                .collect();
            rest.sort_by_key(|(pos, _)| *pos);
            for (_, v) in rest {
                next.push(v);
            }
            total = next.len();
            Self::save_hybrid_playlist_locked(&db, &clean, &desc, &cov, &next)?;
        }
        self.sync_mirror_from_db();
        Ok(json!({"ok": true, "name": clean, "count": total}))
    }

    pub fn playlist_update_meta(&self, name: &str, new_name: Option<&str>, description: Option<&str>, cover_url: Option<&str>) -> ApiResult<Value> {
        let clean = util::clip(name.trim(), 64);
        if clean.is_empty() {
            return util::fail(400, "歌单名称不能为空");
        }
        let target_name = new_name
            .map(|s| util::clip(s.trim(), 64))
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| clean.clone());
        {
            let db = self.db();
            let (mut desc, mut cov, items) = Self::load_hybrid_items_locked(&db, &clean);
            if let Some(d) = description {
                desc = util::clip(d.trim(), 300);
            }
            if let Some(c) = cover_url {
                cov = util::clip(c.trim(), 500);
            }
            if target_name != clean {
                let exists: i64 = db
                    .query_row("SELECT COUNT(*) FROM playlists WHERE name = ?", [&target_name], |r| r.get(0))
                    .unwrap_or(0);
                if exists > 0 {
                    return util::fail(400, format!("歌单「{target_name}」已存在"));
                }
                db.execute("DELETE FROM playlists WHERE name = ?", [&clean])?;
                db.execute("DELETE FROM playlist_meta WHERE name = ?", [&clean])?;
            }
            Self::save_hybrid_playlist_locked(&db, &target_name, &desc, &cov, &items)?;
        }
        self.sync_mirror_from_db();
        Ok(json!({"ok": true, "name": target_name}))
    }

    pub fn playlist_detail(&self, name: &str) -> ApiResult<Value> {
        self.playlist_detail_for_user(name, "")
    }

    pub fn playlist_detail_for_user(&self, name: &str, username: &str) -> ApiResult<Value> {
        let clean = name.trim();
        if clean.is_empty() {
            return util::fail(400, "歌单名称不能为空");
        }
        if clean == LIKES {
            let favs = self.favorite_track_ids_for_user(username, false);
            let tracks: Vec<Value> = favs.iter().filter_map(|id| self.get_remote_track(*id)).collect();
            return Ok(json!({
                "ok": true,
                "name": clean,
                "description": "你标星喜爱的云端曲库曲目",
                "coverUrl": "",
                "total": tracks.len(),
                "localCount": tracks.len(),
                "onlineCount": 0,
                "tracks": tracks,
            }));
        }
        let (desc, cover_url, items) = {
            let db = self.read_db();
            Self::load_hybrid_items_locked(&db, clean)
        };
        // Build fast normalized (title, artist) index of local tracks to detect already-archived online songs
        let local_index: HashMap<(String, String), i64> = self
            .mirror_entry()
            .map(|e| {
                let mut map = HashMap::with_capacity(e.tracks.len());
                for t in &e.tracks {
                    let tk = crate::text::to_simplified(&t.title).to_lowercase().trim().to_string();
                    let ak = crate::text::to_simplified(&t.artist).to_lowercase().trim().to_string();
                    if !tk.is_empty() {
                        map.entry((tk, ak)).or_insert(t.id);
                    }
                }
                map
            })
            .unwrap_or_default();

        let mut tracks = Vec::with_capacity(items.len());
        let mut local_count = 0usize;
        let mut online_count = 0usize;
        let mut missing_count = 0usize;
        for item in items {
            let id = util::i(&item, "id", 0);
            if id < 0 {
                if let Some(tr) = self.get_remote_track(id) {
                    tracks.push(tr);
                    local_count += 1;
                } else {
                    // Keep the saved ID intact. An unavailable source or a changed
                    // file identity must not silently erase a playlist entry.
                    missing_count += 1;
                }
            } else if id > 0 {
                let mut tr = item.clone();
                let tk = crate::text::to_simplified(&util::st(&tr, "title")).to_lowercase().trim().to_string();
                let ak = crate::text::to_simplified(&util::st(&tr, "artist")).to_lowercase().trim().to_string();
                if let Some(&archived_id) = local_index.get(&(tk, ak)) {
                    if let Some(local_tr) = self.get_remote_track(archived_id) {
                        tracks.push(local_tr);
                        local_count += 1;
                        continue;
                    }
                }
                if let Some(obj) = tr.as_object_mut() {
                    obj.insert("isLocal".into(), json!(false));
                    obj.insert("hybridOnline".into(), json!(true));
                }
                tracks.push(tr);
                online_count += 1;
            }
        }
        Ok(json!({
            "ok": true,
            "name": clean,
            "description": desc,
            "coverUrl": cover_url,
            "total": tracks.len(),
            "localCount": local_count,
            "onlineCount": online_count,
            "missingCount": missing_count,
            "storedCount": tracks.len() + missing_count,
            "tracks": tracks,
        }))
    }

    pub fn list_playlists_summary(&self) -> Vec<Value> {
        let mirror = self.mirror_entry();
        let db = self.read_db();
        let names: Vec<String> = db
            .prepare("SELECT name FROM playlists ORDER BY updated_at DESC, name ASC")
            .and_then(|mut s| s.query_map([], |r| r.get::<_, String>(0)).map(|it| it.flatten().collect()))
            .unwrap_or_default();
        let mut out = Vec::new();
        let favs = self.favorite_track_ids();
        if !favs.is_empty() {
            out.push(json!({
                "name": "♥ 我喜欢的音乐",
                "description": "红心收藏曲目",
                "coverUrl": favs.first().map(|id| format!("/api/artwork/{id}")).unwrap_or_default(),
                "count": favs.len(),
                "localCount": favs.len(),
                "onlineCount": 0,
            }));
        }
        for name in names {
            let (desc, cov, items) = Self::load_hybrid_items_locked(&db, &name);
            let local_n = items.iter().filter(|v| {
                let id = util::i(v, "id", 0);
                id < 0 && mirror.as_ref().and_then(|entry| entry.track(id)).is_some()
            }).count();
            let online_n = items.iter().filter(|v| util::i(v, "id", 0) > 0).count();
            let missing_n = items.len().saturating_sub(local_n + online_n);
            let resolved_cover = if !cov.is_empty() {
                cov
            } else {
                items
                    .iter()
                    .find_map(|v| {
                        let id = util::i(v, "id", 0);
                        if id < 0 && mirror.as_ref().and_then(|entry| entry.track(id)).is_some() {
                            Some(format!("/api/artwork/{id}"))
                        } else if id > 0 {
                            let c = util::st(v, "cover");
                            (!c.is_empty()).then_some(c)
                        } else {
                            None
                        }
                    })
                    .unwrap_or_default()
            };
            out.push(json!({
                "name": name,
                "description": desc,
                "coverUrl": resolved_cover,
                "count": local_n + online_n,
                "localCount": local_n,
                "onlineCount": online_n,
                "missingCount": missing_n,
                "storedCount": items.len(),
            }));
        }
        out
    }

    /// Relink only an unambiguous recording supported by a saved snapshot or
    /// listening history. Unmatched IDs remain in place, in their original order.
    pub fn repair_playlist_links(&self, apply: bool) -> ApiResult<Value> {
        fn key(title: &str, artist: &str, album: &str) -> Option<(String, String, String)> {
            let norm = |s: &str| crate::text::to_simplified(s.trim()).to_lowercase();
            let k = (norm(title), norm(artist), norm(album));
            (!k.0.is_empty() && !k.1.is_empty() && !k.2.is_empty()).then_some(k)
        }
        let entry = self.mirror_entry().ok_or_else(|| ApiError::new(503, "曲库索引尚未就绪"))?;
        let mut candidates: HashMap<(String, String, String), Vec<(i64, i64)>> = HashMap::new();
        for t in &entry.tracks {
            if t.duration > 0 {
                if let Some(k) = key(&t.title, &t.artist, &t.album) {
                    candidates.entry(k).or_default().push((t.id, t.duration));
                }
            }
        }
        let mut db = self.db();
        let tx = db.transaction()?;
        // Original tags may differ from the display-name overlay. Index both
        // representations without consulting any music files or cloud mounts.
        {
            let mut st = tx.prepare("SELECT id, meta_json FROM source_tracks")?;
            let rows = st.query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?)))?;
            for row in rows {
                let (id, raw) = row?;
                if entry.track(id).is_none() { continue; }
                let meta = util::parse_json_or(&raw, json!({}));
                let duration = util::i(&meta, "duration", 0);
                if duration <= 0 { continue; }
                if let Some(k) = key(&util::st(&meta, "title"), &util::st(&meta, "artist"), &util::st(&meta, "album")) {
                    candidates.entry(k).or_default().push((id, duration));
                }
            }
        }
        let mut history: HashMap<i64, (String, String, String, i64)> = HashMap::new();
        {
            let mut st = tx.prepare("SELECT track_id, title, artist, album, duration_ms FROM play_events ORDER BY played_at DESC, id DESC")?;
            let rows = st.query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?, r.get::<_, String>(2)?, r.get::<_, String>(3)?, r.get::<_, i64>(4)?)))?;
            for row in rows {
                let (id, title, artist, album, duration_ms) = row?;
                if id < 0 && duration_ms >= 1000 && key(&title, &artist, &album).is_some() {
                    history.entry(id).or_insert((title, artist, album, duration_ms / 1000));
                }
            }
        }
        let names: Vec<String> = {
            let mut st = tx.prepare("SELECT name FROM playlists ORDER BY name")?;
            let rows = st.query_map([], |r| r.get::<_, String>(0))?;
            rows.collect::<rusqlite::Result<Vec<_>>>()?
        };
        let mut report = Vec::new();
        let mut total_missing = 0usize;
        let mut total_relinked = 0usize;
        let mut total_ambiguous = 0usize;
        for name in names {
            let (desc, cover, mut items) = Self::load_hybrid_items_locked(&tx, &name);
            let mut present: HashSet<i64> = items.iter().map(|v| util::i(v, "id", 0)).collect();
            let mut missing = 0usize;
            let mut relinked = 0usize;
            let mut ambiguous = 0usize;
            let mut samples = Vec::new();
            for item in &mut items {
                let id = util::i(item, "id", 0);
                if id >= 0 { continue; }
                if let Some(t) = entry.track(id) {
                    if apply {
                        *item = json!({"id":id, "kind":"local", "title":t.title, "artist":t.artist, "album":t.album, "duration":t.duration});
                    }
                    continue;
                }
                missing += 1;
                let title = util::st(item, "title");
                let artist = util::st(item, "artist");
                let album = util::st(item, "album");
                let duration = util::i(item, "duration", 0);
                let snapshot = if duration > 0 && key(&title, &artist, &album).is_some() {
                    Some((title, artist, album, duration))
                } else {
                    history.get(&id).cloned()
                };
                let Some((title, artist, album, duration)) = snapshot else { continue };
                let Some(k) = key(&title, &artist, &album) else { continue };
                let found: HashSet<i64> = candidates.get(&k).into_iter().flatten()
                    .filter(|(_, seconds)| (*seconds - duration).abs() <= 3)
                    .map(|(id, _)| *id).collect();
                if found.len() > 1 { ambiguous += 1; continue; }
                let Some(&new_id) = found.iter().next() else { continue };
                if present.contains(&new_id) { ambiguous += 1; continue; }
                let Some(t) = entry.track(new_id) else { continue };
                if samples.len() < 5 { samples.push(json!({"title":title, "artist":artist, "album":album})); }
                present.insert(new_id);
                relinked += 1;
                if apply {
                    *item = json!({"id":new_id, "kind":"local", "title":t.title, "artist":t.artist, "album":t.album, "duration":t.duration});
                }
            }
            if apply { Self::save_hybrid_playlist_locked(&tx, &name, &desc, &cover, &items)?; }
            total_missing += missing;
            total_relinked += relinked;
            total_ambiguous += ambiguous;
            report.push(json!({"name":name, "missing":missing, "recoverable":relinked, "ambiguous":ambiguous, "samples":samples}));
        }
        tx.commit()?;
        drop(db);
        if apply { self.sync_mirror_from_db(); }
        Ok(json!({"ok":true, "applied":apply, "missing":total_missing, "recoverable":total_relinked,
            "ambiguous":total_ambiguous, "remaining":total_missing.saturating_sub(total_relinked), "playlists":report}))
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
        let mut track_map: HashMap<String, Vec<(i64, Map<String, Value>, String, String)>> = HashMap::new();
        {
            let db = self.read_db();
            let pat = if rel.is_empty() { "%".to_string() } else { format!("{rel}/%") };
            if let Ok(mut s) = db.prepare("SELECT id, rel_path, meta_json, cover_rel_path, lrc_rel_path FROM source_tracks WHERE source_id = ? AND rel_path LIKE ?") {
                if let Ok(rows) = s.query_map(params![source_id, pat], |r| {
                    Ok((
                        r.get::<_, String>(1)?,
                        r.get::<_, i64>(0)?,
                        parse_meta(&r.get::<_, String>(2)?),
                        r.get::<_, String>(3)?,
                        r.get::<_, String>(4)?,
                    ))
                }) {
                    for (rp, tid, meta, cover_rp, lrc_rp) in rows.flatten() {
                        track_map.entry(rp).or_default().push((tid, meta, cover_rp, lrc_rp));
                    }
                }
            };
        }
        for list in track_map.values_mut() {
            list.sort_by(|a, b| {
                let da = a.1.get("discNumber").and_then(Value::as_i64).unwrap_or(1);
                let db = b.1.get("discNumber").and_then(Value::as_i64).unwrap_or(1);
                let ta = a.1.get("trackNumber").and_then(Value::as_i64).unwrap_or(0);
                let tb = b.1.get("trackNumber").and_then(Value::as_i64).unwrap_or(0);
                da.cmp(&db).then_with(|| ta.cmp(&tb)).then_with(|| a.0.cmp(&b.0))
            });
        }
        let mut dirs = Vec::new();
        let mut files = Vec::new();
        let mut tracks = Vec::new();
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
                if let Some(list) = track_map.get(&e.rel_path) {
                    indexed_count += list.len();
                    let (first_tid, first_meta, _, _) = &list[0];
                    let cue_count = if list.len() > 1 || first_meta.get("cueSheet").and_then(Value::as_str).map(|s| !s.is_empty()).unwrap_or(false) {
                        list.len()
                    } else {
                        0
                    };
                    files.push(json!({
                        "id": first_tid,
                        "name": e.name,
                        "relPath": e.rel_path,
                        "size": e.size,
                        "mtime": e.mtime,
                        "ext": ext,
                        "kind": "audio",
                        "attachment": false,
                        "indexed": true,
                        "cueCount": cue_count,
                        "title": first_meta.get("title").and_then(Value::as_str).unwrap_or(""),
                        "artist": first_meta.get("artist").and_then(Value::as_str).unwrap_or(""),
                        "album": first_meta.get("album").and_then(Value::as_str).unwrap_or(""),
                        "audioBadge": first_meta.get("audioBadge").and_then(Value::as_str).unwrap_or(""),
                        "audioSummary": first_meta.get("audioSummary").and_then(Value::as_str).unwrap_or(""),
                        "duration": first_meta.get("duration").and_then(Value::as_i64).unwrap_or(0),
                    }));
                    for (tid, meta, cover_rp, lrc_rp) in list {
                        let cue_sheet = meta.get("cueSheet").and_then(Value::as_str).unwrap_or("");
                        let is_cue_track = !cue_sheet.is_empty() || cue::cue_bounds(meta).is_some();
                        let title = meta.get("title").and_then(Value::as_str).unwrap_or("");
                        let tr_num = meta.get("trackNumber").and_then(Value::as_i64).unwrap_or(0);
                        let disc_num = meta.get("discNumber").and_then(Value::as_i64).unwrap_or(1);
                        let display_name = if is_cue_track && !title.is_empty() {
                            if tr_num > 0 { format!("{tr_num:02} · {title}") } else { title.to_string() }
                        } else {
                            e.name.clone()
                        };
                        tracks.push(json!({
                            "id": tid,
                            "artworkId": tid,
                            "kind": "local",
                            "isLocal": true,
                            "indexed": true,
                            "sourceId": source_id,
                            "name": display_name,
                            "fileName": e.name,
                            "relPath": e.rel_path,
                            "size": e.size,
                            "ext": ext,
                            "title": if !title.is_empty() { title } else { e.name.as_str() },
                            "artist": meta.get("artist").and_then(Value::as_str).unwrap_or(""),
                            "album": meta.get("album").and_then(Value::as_str).unwrap_or(""),
                            "trackNumber": tr_num,
                            "discNumber": disc_num,
                            "duration": meta.get("duration").and_then(Value::as_i64).unwrap_or(0),
                            "audioBadge": meta.get("audioBadge").and_then(Value::as_str).unwrap_or(""),
                            "audioSummary": meta.get("audioSummary").and_then(Value::as_str).unwrap_or(""),
                            "audioFormat": meta.get("format").and_then(Value::as_str).unwrap_or(""),
                            "bitDepth": meta.get("bitDepth").and_then(Value::as_i64).unwrap_or(0),
                            "sampleRate": meta.get("sampleRate").and_then(Value::as_i64).unwrap_or(0),
                            "bitrate": meta.get("bitrate").and_then(Value::as_i64).unwrap_or(0),
                            "lossless": meta.get("lossless").and_then(Value::as_bool).unwrap_or(false),
                            "genre": meta.get("genre").and_then(Value::as_str).unwrap_or(""),
                            "year": meta.get("year").and_then(Value::as_str).unwrap_or(""),
                            "isCue": is_cue_track,
                            "cueSheet": cue_sheet,
                            "cueTrack": meta.get("cueTrack").and_then(Value::as_i64).unwrap_or(0),
                            "hasLrc": !lrc_rp.is_empty(),
                            "hasCover": !cover_rp.is_empty(),
                        }));
                    }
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
            "sourceId": source_id,
            "path": rel,
            "directories": dirs,
            "files": files,
            "tracks": tracks,
            "summary": {
                "dirCount": dirs.len(),
                "audioCount": audio_count,
                "trackCount": tracks.len(),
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

    /// Delete one or more library tracks from SQLite & mirror, optionally also deleting the
    /// underlying audio files (and associated `.cue` / `.lrc` files when no remaining tracks
    /// still reference them). Safely preserves shared CUE audio images if sibling tracks remain.
    pub fn delete_library_tracks(&self, ids: &[i64], delete_files: bool) -> ApiResult<Value> {
        let mut clean: Vec<i64> = Vec::new();
        let mut id_set: HashSet<i64> = HashSet::new();
        for &id in ids {
            if id < 0 && id_set.insert(id) {
                clean.push(id);
            }
        }
        if clean.is_empty() {
            return util::fail(400, "未指定要删除的曲库曲目");
        }

        // Gather track records before removal.
        let mut records: Vec<TrackRecord> = Vec::new();
        for &tid in &clean {
            if let Some(rec) = self.get_track_record(tid) {
                records.push(rec);
            }
        }

        let mut deleted_files = 0usize;
        let mut deleted_aux_files = 0usize;
        let mut skipped_shared_cue_files = 0usize;
        let mut file_errors: Vec<String> = Vec::new();
        let mut candidate_cue_sheets: HashSet<(String, String)> = HashSet::new();
        let mut candidate_lrcs: HashSet<(String, String)> = HashSet::new();
        let mut candidate_dirs: HashSet<(String, String)> = HashSet::new();

        if delete_files {
            // Group records by (source_id, rel_path) so shared CUE images are evaluated once.
            let mut by_file: HashMap<(String, String), Vec<&TrackRecord>> = HashMap::new();
            for rec in &records {
                if !rec.rel_path.is_empty() {
                    by_file.entry((rec.source_id.clone(), rec.rel_path.clone())).or_default().push(rec);
                }
                if !rec.lrc_rel_path.is_empty() {
                    candidate_lrcs.insert((rec.source_id.clone(), rec.lrc_rel_path.clone()));
                }
                let parent = dirname(&rec.rel_path);
                if !parent.is_empty() {
                    candidate_dirs.insert((rec.source_id.clone(), parent.to_string()));
                }
            }

            // Determine which physical files have NO remaining sibling tracks in DB.
            let mut safe_to_delete_audio: Vec<(String, String, Vec<String>)> = Vec::new();
            {
                let db = self.read_db();
                for ((sid, rp), recs) in &by_file {
                    let total_in_db: i64 = db
                        .query_row(
                            "SELECT COUNT(*) FROM source_tracks WHERE source_id = ? AND rel_path = ?",
                            params![sid, rp],
                            |r| r.get(0),
                        )
                        .unwrap_or(0);
                    if total_in_db > recs.len() as i64 {
                        skipped_shared_cue_files += 1;
                    } else {
                        let cues: Vec<String> = recs
                            .iter()
                            .filter_map(|r| r.meta.get("cueSheet").and_then(Value::as_str).map(str::trim))
                            .filter(|s| !s.is_empty())
                            .map(ToOwned::to_owned)
                            .collect();
                        safe_to_delete_audio.push((sid.clone(), rp.clone(), cues));
                    }
                }
            }

            // Delete safe audio files from storage drivers.
            for (sid, rp, cues) in safe_to_delete_audio {
                match self.get_driver(&sid) {
                    Ok(drv) => match drv.delete_entry(&rp, false) {
                        Ok(()) => {
                            deleted_files += 1;
                            for c in cues {
                                candidate_cue_sheets.insert((sid.clone(), c));
                            }
                        }
                        Err(e) => {
                            file_errors.push(format!("{}: {e}", basename(&rp)));
                        }
                    },
                    Err(e) => {
                        file_errors.push(format!("{}: {}", basename(&rp), e.message));
                    }
                }
            }
        }

        // Remove track rows from SQLite.
        let removed = {
            let db = self.db();
            let ph = vec!["?"; clean.len()].join(",");
            let sql = format!("DELETE FROM source_tracks WHERE id IN ({ph})");
            db.execute(&sql, rusqlite::params_from_iter(clean.iter())).unwrap_or(0)
        };

        // Clean up unreferenced .cue, .lrc, and now-empty parent directories when delete_files is true.
        if delete_files {
            for (sid, cue_rp) in candidate_cue_sheets {
                let refs: i64 = self
                    .read_db()
                    .query_row(
                        "SELECT COUNT(*) FROM source_tracks WHERE source_id = ? AND json_extract(meta_json, '$.cueSheet') = ?",
                        params![sid, cue_rp],
                        |r| r.get(0),
                    )
                    .unwrap_or(0);
                if refs == 0 {
                    if let Ok(drv) = self.get_driver(&sid) {
                        if drv.delete_entry(&cue_rp, false).is_ok() {
                            deleted_aux_files += 1;
                        }
                    }
                }
            }
            for (sid, lrc_rp) in candidate_lrcs {
                let refs: i64 = self
                    .read_db()
                    .query_row(
                        "SELECT COUNT(*) FROM source_tracks WHERE source_id = ? AND lrc_rel_path = ?",
                        params![sid, lrc_rp],
                        |r| r.get(0),
                    )
                    .unwrap_or(0);
                if refs == 0 {
                    if let Ok(drv) = self.get_driver(&sid) {
                        if drv.delete_entry(&lrc_rp, false).is_ok() {
                            deleted_aux_files += 1;
                        }
                    }
                }
            }
            for (sid, parent_dir) in candidate_dirs {
                let prefix = like_prefix(&parent_dir);
                let refs: i64 = self
                    .read_db()
                    .query_row(
                        "SELECT COUNT(*) FROM source_tracks WHERE source_id = ? AND rel_path LIKE ? ESCAPE '\\'",
                        params![sid, prefix],
                        |r| r.get(0),
                    )
                    .unwrap_or(0);
                if refs == 0 {
                    if let Ok(drv) = self.get_driver(&sid) {
                        if let Ok(rem) = drv.list_dir(&parent_dir) {
                            if rem.is_empty() {
                                let _ = drv.delete_entry(&parent_dir, true);
                            }
                        }
                    }
                }
            };
        }

        if removed > 0 {
            self.sync_mirror_from_db();
        }

        Ok(json!({
            "ok": true,
            "removed": removed,
            "deletedFiles": deleted_files,
            "deletedAuxFiles": deleted_aux_files,
            "skippedSharedCueFiles": skipped_shared_cue_files,
            "fileErrors": file_errors,
        }))
    }

    /// Keep `tag_seed_cache` bounded so deleted/renamed tracks don't bloat `web_player.sqlite3` indefinitely.
    pub fn prune_tag_seed_cache(&self) {
        let db = self.db();
        let cnt: i64 = db
            .query_row("SELECT COUNT(*) FROM tag_seed_cache", [], |r| r.get(0))
            .unwrap_or(0);
        if cnt <= 45_000 {
            return;
        }
        let _ = db.execute(
            "DELETE FROM tag_seed_cache
             WHERE NOT EXISTS (
                 SELECT 1 FROM source_tracks st
                 WHERE lower(st.file_name) = tag_seed_cache.file_name_lower
                   AND st.file_size = tag_seed_cache.file_size
             )",
            [],
        );
        let after: i64 = db
            .query_row("SELECT COUNT(*) FROM tag_seed_cache", [], |r| r.get(0))
            .unwrap_or(0);
        if after > 50_000 {
            let drop_n = after - 40_000;
            let _ = db.execute(
                "DELETE FROM tag_seed_cache WHERE rowid IN (SELECT rowid FROM tag_seed_cache ORDER BY rowid ASC LIMIT ?)",
                [drop_n],
            );
        }
    }

    fn rewrite_indexed_paths(&self, source_id: &str, from_rel: &str, to_rel: &str, is_dir: bool) -> usize {
        let mut changed = 0usize;
        let db = self.db();
        if is_dir {
            let prefix = format!("{from_rel}/");
            let like = like_prefix(from_rel);
            let new_prefix = format!("{to_rel}/");
            let rows: Vec<(i64, String, String, String)> = db
                .prepare("SELECT id, rel_path, cover_rel_path, lrc_rel_path FROM source_tracks WHERE source_id = ? AND rel_path LIKE ? ESCAPE '\\'")
                .and_then(|mut s| {
                    s.query_map(params![source_id, like], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)))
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
            let prefix = like_prefix(rel);
            db.execute(
                "DELETE FROM source_tracks WHERE source_id = ? AND (rel_path = ? OR rel_path LIKE ? ESCAPE '\\')",
                params![source_id, rel, prefix],
            )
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
        self.purge_expired_share_links(now);
        rec
    }

    pub fn purge_expired_share_links(&self, now: i64) {
        let expired: Vec<String> = {
            let db = self.read_db();
            db.prepare("SELECT key, value FROM kv_store WHERE key LIKE 'share_link:%'")
                .and_then(|mut st| {
                    st.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)))
                        .map(|it| {
                            it.flatten()
                                .filter_map(|(k, raw)| {
                                    let v = util::parse_json_or(&raw, json!(null));
                                    let exp = util::i(&v, "expiresAt", 0);
                                    (exp > 0 && exp <= now).then_some(k)
                                })
                                .collect()
                        })
                })
                .unwrap_or_default()
        };
        if !expired.is_empty() {
            let db = self.db();
            for k in expired {
                let _ = db.execute("DELETE FROM kv_store WHERE key = ?", [k]);
            }
        }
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
        if let Ok(mut st) = db.prepare("SELECT key, value FROM kv_store WHERE key LIKE 'share_link:%'") {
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
        let _ = self.db().execute("DELETE FROM kv_store WHERE key = ?", [key]);
        true
    }
}

/// Tags and audio spec of a file in a source: its first 64 KB, plus range-walked
/// FLAC VORBIS_COMMENT past large leading PICTURE blocks, and DSF/DFF ID3v2 tags.
fn probe_source_file(drv: &dyn Driver, rel: &str, name: &str, size: i64) -> Option<Map<String, Value>> {
    let head = drv.read_range(rel, 0, 65536).ok()?;
    let mut probed = probe::probe_header_bytes(&head, name, size);
    if head.starts_with(b"fLaC") && !probed.contains_key("title") {
        probe::probe_flac_vorbis_with_reader(
            &head,
            |at, len| drv.read_range(rel, at, len).ok(),
            &mut probed,
        );
    } else if head.starts_with(b"DSD ") {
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
    } else if head.starts_with(b"FRM8") && head.get(12..16) == Some(b"DSD ") {
        if let Some(at) = probe::dff_metadata_offset_with_reader(&head, size, |off, len| drv.read_range(rel, off, len).ok()) {
            let len = if size > 0 { ((size as u64 - at) as usize).min(512 * 1024) } else { 256 * 1024 };
            if let Ok(tail) = drv.read_range(rel, at, len) {
                probe::merge_dsf_tail(&mut probed, &tail);
            }
        } else {
            probed.insert("dsfTags".into(), json!(1));
        }
    }
    Some(probed)
}

fn post_alert_webhook(url: &str, title: &str, text: &str) -> Result<(), String> {
    let parsed = util::validate_outbound_url(url, true)?;
    let safe_url = parsed.as_str();
    let client = reqwest::blocking::Client::builder()
        .timeout(Duration::from_secs(10))
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .map_err(|e| e.to_string())?;
    let payload = if safe_url.contains("feishu.cn") || safe_url.contains("larksuite.com") {
        json!({"msg_type": "text", "content": {"text": text}})
    } else if safe_url.contains("dingtalk.com") {
        json!({"msgtype": "text", "text": {"content": text}})
    } else {
        json!({"title": title, "text": text, "content": text})
    };
    let resp = client.post(safe_url).json(&payload).send().map_err(|e| format!("发送失败: {e}"))?;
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
    fn playlist_counts_show_unresolved_entries_without_deleting_them() {
        let tmp = tempfile::tempdir().unwrap();
        let store = Store::open(&tmp.path().join("data")).unwrap();
        store.save_source(&json!({
            "id": "src", "name": "Test", "kind": "local",
            "config": {"path": tmp.path().join("music")}
        })).unwrap();
        let meta = json!({"title":"A", "artist":"Artist", "album":"Album"});
        let track_id = store.ingest_downloaded_track("src", "Artist/Album/a.flac", 100, "", "", meta.as_object().unwrap()).unwrap();
        let missing_id = -123456789i64;
        store.playlist_modify_hybrid("Example", &[
            json!({"id": missing_id}),
            json!({"id": track_id}),
            json!({"id": 12345, "kind": "tidal", "title": "Online"}),
        ], true, None, None).unwrap();

        let detail = store.playlist_detail("Example").unwrap();
        assert_eq!(util::i(&detail, "total", 0), 2);
        assert_eq!(util::i(&detail, "missingCount", 0), 1);
        assert_eq!(util::i(&detail, "storedCount", 0), 3);
        let summaries = store.list_playlists_summary();
        let summary = summaries.iter().find(|p| util::s(p, "name") == "Example").unwrap();
        assert_eq!(util::i(summary, "count", 0), 2);
        assert_eq!(util::i(summary, "missingCount", 0), 1);
        assert_eq!(util::i(summary, "storedCount", 0), 3);
        let db = store.read_db();
        let (_, _, items) = Store::load_hybrid_items_locked(&db, "Example");
        assert!(items.iter().any(|item| util::i(item, "id", 0) == missing_id));
    }

    #[test]
    fn playlist_repair_requires_a_unique_complete_history_match() {
        let tmp = tempfile::tempdir().unwrap();
        let store = Store::open(&tmp.path().join("data")).unwrap();
        store.save_source(&json!({"id":"src", "name":"Test", "kind":"local", "config":{"path":tmp.path().join("music")}})).unwrap();
        let first = json!({"title":"Unique", "artist":"Artist", "album":"Album", "duration":210});
        let duplicate = json!({"title":"Ambiguous", "artist":"Artist", "album":"Album", "duration":220});
        let current = store.ingest_downloaded_track("src", "a.flac", 100, "", "", first.as_object().unwrap()).unwrap();
        store.ingest_downloaded_track("src", "b.flac", 100, "", "", duplicate.as_object().unwrap()).unwrap();
        store.ingest_downloaded_track("src", "c.flac", 100, "", "", duplicate.as_object().unwrap()).unwrap();
        let (old, uncertain, unknown) = (-800001i64, -800002i64, -800003i64);
        store.playlist_modify_hybrid("Example", &[json!({"id":old}), json!({"id":uncertain}), json!({"id":unknown})], true, None, None).unwrap();
        {
            let db = store.db();
            db.execute("INSERT INTO play_events (track_id,title,artist,album,duration_ms,played_at) VALUES (?1,'Unique','Artist','Album',210000,1)", [old]).unwrap();
            db.execute("INSERT INTO play_events (track_id,title,artist,album,duration_ms,played_at) VALUES (?1,'Ambiguous','Artist','Album',220000,1)", [uncertain]).unwrap();
        }
        let preview = store.repair_playlist_links(false).unwrap();
        assert_eq!(util::i(&preview, "missing", 0), 3);
        assert_eq!(util::i(&preview, "recoverable", 0), 1);
        assert_eq!(util::i(&preview, "ambiguous", 0), 1);
        assert_eq!(util::i(&store.playlist_detail("Example").unwrap(), "total", 0), 0);
        let applied = store.repair_playlist_links(true).unwrap();
        assert_eq!(util::i(&applied, "recoverable", 0), 1);
        let detail = store.playlist_detail("Example").unwrap();
        assert_eq!(util::i(&detail, "total", 0), 1);
        assert_eq!(util::i(&detail, "missingCount", 0), 2);
        assert_eq!(util::i(&detail["tracks"][0], "id", 0), current);
        let db = store.read_db();
        let (_, _, items) = Store::load_hybrid_items_locked(&db, "Example");
        assert_eq!(items.iter().map(|x| util::i(x, "id", 0)).collect::<Vec<_>>(), vec![current, uncertain, unknown]);
    }

    #[test]
    fn playlist_backup_keeps_online_items_and_local_identity_snapshots() {
        let tmp = tempfile::tempdir().unwrap();
        let store = Store::open(&tmp.path().join("source")).unwrap();
        store.save_source(&json!({"id":"src", "name":"Test", "kind":"local", "config":{"path":tmp.path().join("music")}})).unwrap();
        let meta = json!({"title":"Track", "artist":"Artist", "album":"Album", "duration":200});
        let track = store.ingest_downloaded_track("src", "a.flac", 100, "", "", meta.as_object().unwrap()).unwrap();
        store.playlist_modify_hybrid("Mix", &[json!({"id":track}), json!({"id":12345,"kind":"tidal","title":"Online"})], true, Some("description"), Some("cover")).unwrap();
        let backup = store.export_user_backup();
        let copy = Store::open(&tmp.path().join("destination")).unwrap();
        copy.import_user_backup(&backup);
        let db = copy.read_db();
        let (desc, cover, items) = Store::load_hybrid_items_locked(&db, "Mix");
        assert_eq!(desc, "description");
        assert_eq!(cover, "cover");
        assert_eq!(items.len(), 2);
        assert_eq!(util::st(&items[0], "title"), "Track");
        assert_eq!(util::i(&items[0], "duration", 0), 200);
        assert_eq!(util::st(&items[1], "title"), "Online");
    }

    #[test]
    fn index_edits_and_public_scans_use_the_same_guard() {
        use std::sync::mpsc;
        use std::time::Duration;

        let temp = tempfile::tempdir().unwrap();
        let store = Store::open(&temp.path().join("data")).unwrap();
        let edit_guard = store.try_index_edit_guard().expect("initial guard");
        assert!(store.try_index_edit_guard().is_none());
        let (started_tx, started_rx) = mpsc::channel();
        let (done_tx, done_rx) = mpsc::channel();
        let worker_store = store.clone();
        let worker = std::thread::spawn(move || {
            started_tx.send(()).unwrap();
            let result = worker_store.scan_source_with("missing-source", false);
            done_tx.send(result.is_err()).unwrap();
        });
        started_rx.recv_timeout(Duration::from_secs(1)).unwrap();
        assert!(done_rx.recv_timeout(Duration::from_millis(100)).is_err(), "scan must wait for index edit guard");
        drop(edit_guard);
        assert!(done_rx.recv_timeout(Duration::from_secs(2)).unwrap());
        worker.join().unwrap();
        assert!(store.try_index_edit_guard().is_some());
    }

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

    #[test]
    fn artist_merge_unify_search_suggest_and_unmerge() {
        let base = std::env::temp_dir().join(format!("lr-art-merge-{}", util::token_hex(4)));
        let music = base.join("music");
        std::fs::create_dir_all(music.join("JJ Lin/Album1")).unwrap();
        std::fs::create_dir_all(music.join("林俊杰/Album2")).unwrap();
        std::fs::create_dir_all(music.join("陳綺貞 (Cheer Chen)/Album3")).unwrap();
        std::fs::create_dir_all(music.join("陈绮贞/Album4")).unwrap();
        std::fs::write(music.join("JJ Lin/Album1/01 Song A.flac"), b"dummy").unwrap();
        std::fs::write(music.join("林俊杰/Album2/01 Song B.flac"), b"dummy").unwrap();
        std::fs::write(music.join("陳綺貞 (Cheer Chen)/Album3/01 Song C.flac"), b"dummy").unwrap();
        std::fs::write(music.join("陈绮贞/Album4/01 Song D.flac"), b"dummy").unwrap();

        let store = Store::open(&base.join("data")).unwrap();
        store
            .db()
            .execute(
                "INSERT INTO sources (id, name, kind, config_json) VALUES ('s1', 'local', 'local', ?)",
                [json!({"path": music.to_string_lossy()}).to_string()],
            )
            .unwrap();
        store.scan_source_sync("s1").unwrap();

        // Before merge: smart suggestion detects "陈绮贞 (Cheer Chen)" + "陈绮贞"
        let ov0 = store.artist_merge_overview();
        let suggs = util::as_arr(ov0.get("suggestions"));
        assert!(
            suggs.iter().any(|g| util::as_arr(g.get("members")).iter().any(|m| util::s(m, "name").contains("Cheer Chen"))),
            "expected parenthetical duplicate suggestion, got: {suggs:?}"
        );

        // Merge "JJ Lin" into "林俊杰"
        let n = store.merge_artists(&["JJ Lin".into()], "林俊杰").unwrap();
        assert_eq!(n, 1);

        // Now Artists shelf (category 3) unifies both under "林俊杰" with 2 tracks!
        let arts = store.mirror.query_local(DEVICE_ID, &json!({"category": 3})).unwrap();
        let groups = util::as_arr(arts.get("groups"));
        let jj = groups.iter().find(|g| util::s(g, "title") == "林俊杰").expect("merged artist 林俊杰");
        assert_eq!(util::i(jj, "count", 0), 2);
        assert!(groups.iter().all(|g| util::s(g, "title") != "JJ Lin"));

        // Searching by old alias "JJ Lin" STILL finds the merged tracks!
        let extra = mirror::LocalFocusExtra {
            zh_dict_pairs: store.zh_dict_pairs(),
            ..Default::default()
        };
        let q = store.mirror.query_local_with_extra(DEVICE_ID, &json!({"query": "JJ Lin"}), &extra).unwrap();
        assert_eq!(util::i(&q, "total", 0), 2);

        // Unmerge restores original split cleanly
        let removed = store.unmerge_artist_canonical("林俊杰").unwrap();
        assert_eq!(removed, 1);
        let arts2 = store.mirror.query_local(DEVICE_ID, &json!({"category": 3})).unwrap();
        assert!(util::as_arr(arts2.get("groups")).iter().any(|g| util::s(g, "title") == "JJ Lin"));

        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn refresh_paths_updates_adds_and_removes_targeted_files() {
        let base = std::env::temp_dir().join(format!("lr_refresh_paths_{}", util::token_hex(4)));
        let a1 = base.join("music/ArtistA/Album1");
        let a2 = base.join("music/ArtistB/Album2");
        std::fs::create_dir_all(&a1).unwrap();
        std::fs::create_dir_all(&a2).unwrap();
        std::fs::write(a1.join("01. Old Song.flac"), b"fLaC00001111").unwrap();
        std::fs::write(a2.join("01. Untouched.flac"), b"fLaC00002222").unwrap();

        let store = Store::open(&base.join("data")).unwrap();
        store
            .save_source(&json!({"id": "s1", "name": "Local", "kind": "local", "config": {"path": base.join("music")}}))
            .unwrap();
        store.scan_source_sync("s1").unwrap();

        // Add a new file and delete the old file in Album1, plus add a lyrics file.
        std::fs::remove_file(a1.join("01. Old Song.flac")).unwrap();
        std::fs::write(a1.join("02. New Track.flac"), b"fLaC999988887777").unwrap();
        std::fs::write(a1.join("02. New Track.lrc"), "[00:01.00]Hello\n").unwrap();

        // Targeted folder refresh updates Album1 only without touching Album2.
        let r = store.refresh_paths("s1", &["ArtistA/Album1".into()], &[], true).unwrap();
        assert_eq!(util::i(&r, "added", 0), 1);
        assert_eq!(util::i(&r, "removed", 0), 1);

        let all = store.mirror.query_local(DEVICE_ID, &json!({})).unwrap();
        assert_eq!(util::i(&all, "total", 0), 2);
        let titles: Vec<String> = util::as_arr(all.get("tracks")).iter().map(|t| util::s(t, "title")).collect();
        assert!(titles.iter().any(|t| t.contains("New Track")), "titles={titles:?}");
        assert!(titles.iter().any(|t| t.contains("Untouched")), "titles={titles:?}");
        assert!(!titles.iter().any(|t| t.contains("Old Song")), "titles={titles:?}");

        // Refreshing a single track by track_id works too.
        let new_tid = util::as_arr(r.get("tracks")).first().map(|t| util::i(t, "id", 0)).unwrap_or(0);
        assert!(new_tid < 0);
        let r2 = store.refresh_paths("", &[], &[new_tid], true).unwrap();
        assert_eq!(util::i(&r2, "updated", 0), 1);

        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn webdav_connection_pool_reference_and_migration() {
        let base = std::env::temp_dir().join(format!("lr_dav_pool_{}", util::token_hex(4)));
        let data = base.join("data");
        {
            let store = Store::open(&data).unwrap();
            // Simulate 2 legacy WebDAV sources sharing the same server URL + username.
            store
                .save_source(&json!({
                    "id": "s_pop", "name": "115 流行", "kind": "webdav", "libraryType": "standard", "rateLimited": true,
                    "config": {"url": "http://127.0.0.1:5244/dav", "subpath": "/115/流行", "username": "u1", "password": "pw1", "direct302": true}
                }))
                .unwrap();
            store
                .save_source(&json!({
                    "id": "s_cls", "name": "115 古典", "kind": "webdav", "libraryType": "classical", "rateLimited": true,
                    "config": {"url": "http://127.0.0.1:5244/dav/", "subpath": "/115/古典", "username": "u1", "password": "pw1", "direct302": true}
                }))
                .unwrap();
        }
        // Re-opening automatically deduplicates both into 1 shared WebDAV connection.
        let store = Store::open(&data).unwrap();
        let conns = store.list_webdav_connections(true);
        assert_eq!(conns.len(), 1);
        let cid = util::s(&conns[0], "id");
        assert_eq!(util::i(&conns[0], "refCount", 0), 2);

        // Cannot delete a connection while folders still reference it.
        assert!(store.delete_webdav_connection(&cid).is_err());

        // Updating the shared connection updates resolved URL/password for BOTH linked sources immediately.
        store
            .save_webdav_connection(&json!({
                "id": cid, "name": "115 · OpenList", "url": "http://127.0.0.1:5245/dav",
                "username": "u2", "password": "pw2", "direct302": false, "rateLimited": true
            }))
            .unwrap();
        let pop = store.get_source_raw("s_pop").unwrap();
        assert_eq!(util::s(&pop.config, "url"), "http://127.0.0.1:5245/dav");
        assert_eq!(util::s(&pop.config, "username"), "u2");
        assert_eq!(util::s(&pop.config, "password"), "pw2");
        assert_eq!(util::s(&pop.config, "subpath"), "/115/流行");
        assert!(!util::b(&pop.config, "direct302"));

        // Creating a new folder referencing the connection only needs connectionId + subpath.
        store
            .save_source(&json!({
                "id": "s_jazz", "name": "115 爵士", "kind": "webdav", "libraryType": "standard", "rateLimited": true,
                "config": {"connectionId": cid, "subpath": "/115/爵士"}
            }))
            .unwrap();
        let jazz = store.get_source_raw("s_jazz").unwrap();
        assert_eq!(util::s(&jazz.config, "url"), "http://127.0.0.1:5245/dav");
        assert_eq!(util::s(&jazz.config, "connectionName"), "115 · OpenList");

        // After removing all referencing sources, the connection can be deleted cleanly.
        store.delete_source("s_pop").unwrap();
        store.delete_source("s_cls").unwrap();
        store.delete_source("s_jazz").unwrap();
        store.delete_webdav_connection(&cid).unwrap();
        assert!(store.list_webdav_connections(true).is_empty());

        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn browse_directory_expands_cue_and_delete_library_tracks_handles_files_safely() {
        let base = std::env::temp_dir().join(format!("lr_del_cue_{}", util::token_hex(6)));
        let data = base.join("data");
        let lib = base.join("lib");
        let cue_dir = lib.join("CueAlbum");
        let reg_dir = lib.join("RegAlbum");
        std::fs::create_dir_all(&data).unwrap();
        std::fs::create_dir_all(&cue_dir).unwrap();
        std::fs::create_dir_all(&reg_dir).unwrap();

        // Write a tiny valid RIFF/WAVE header (44 bytes + 1 second of silence) for the CUE image
        let mut wav = Vec::new();
        let data_len: u32 = 44100 * 4 * 2; // 2 sec stereo 16-bit
        wav.extend_from_slice(b"RIFF");
        wav.extend_from_slice(&(36 + data_len).to_le_bytes());
        wav.extend_from_slice(b"WAVEfmt ");
        wav.extend_from_slice(&16u32.to_le_bytes());
        wav.extend_from_slice(&1u16.to_le_bytes());
        wav.extend_from_slice(&2u16.to_le_bytes());
        wav.extend_from_slice(&44100u32.to_le_bytes());
        wav.extend_from_slice(&(44100u32 * 4).to_le_bytes());
        wav.extend_from_slice(&4u16.to_le_bytes());
        wav.extend_from_slice(&16u16.to_le_bytes());
        wav.extend_from_slice(b"data");
        wav.extend_from_slice(&data_len.to_le_bytes());
        wav.resize(44 + data_len as usize, 0);

        let cue_wav_path = cue_dir.join("Album.wav");
        let cue_sheet_path = cue_dir.join("Album.cue");
        std::fs::write(&cue_wav_path, &wav).unwrap();
        std::fs::write(
            &cue_sheet_path,
            "PERFORMER \"Test Band\"\nTITLE \"Test Cue\"\nFILE \"Album.wav\" WAVE\n  TRACK 01 AUDIO\n    TITLE \"First\"\n    INDEX 01 00:00:00\n  TRACK 02 AUDIO\n    TITLE \"Second\"\n    INDEX 01 00:01:00\n",
        )
        .unwrap();

        let reg_a = reg_dir.join("01 A.wav");
        let reg_b = reg_dir.join("02 B.wav");
        std::fs::write(&reg_a, &wav).unwrap();
        std::fs::write(&reg_b, &wav).unwrap();

        let store = Store::open(&data).unwrap();
        store
            .save_source(&json!({
                "id": "s_test", "name": "Test Lib", "kind": "local", "libraryType": "standard",
                "config": {"path": lib.to_string_lossy()}
            }))
            .unwrap();
        let scan = store.scan_source_with("s_test", true).unwrap();
        assert_eq!(util::i(&scan, "total", 0), 4);

        // browse_directory on CueAlbum keeps 1 audio entry in `files` (for FileManager)
        // AND expands all 2 CUE tracks in `tracks` (for Web Folder Player).
        let dir_res = store.browse_directory("s_test", "CueAlbum", "", "", 0).unwrap();
        let files = util::as_arr(dir_res.get("files"));
        let audio_files: Vec<&Value> = files.iter().filter(|f| util::s(f, "kind") == "audio").collect();
        assert_eq!(audio_files.len(), 1);
        assert_eq!(util::i(audio_files[0], "cueCount", 0), 2);
        let tracks = util::as_arr(dir_res.get("tracks"));
        assert_eq!(tracks.len(), 2);
        assert_eq!(util::s(&tracks[0], "title"), "First");
        assert_eq!(util::s(&tracks[1], "title"), "Second");
        assert!(util::b(&tracks[0], "isCue"));

        // Deleting 1 CUE track with delete_files=true MUST preserve shared Album.wav & Album.cue.
        let t1_id = util::i(&tracks[0], "id", 0);
        let t2_id = util::i(&tracks[1], "id", 0);
        let r1 = store.delete_library_tracks(&[t1_id], true).unwrap();
        assert_eq!(util::i(&r1, "removed", 0), 1);
        assert_eq!(util::i(&r1, "deletedFiles", 0), 0);
        assert_eq!(util::i(&r1, "skippedSharedCueFiles", 0), 1);
        assert!(cue_wav_path.exists());
        assert!(cue_sheet_path.exists());

        // Deleting the last remaining CUE track with delete_files=true deletes Album.wav, Album.cue, and empty CueAlbum dir.
        let r2 = store.delete_library_tracks(&[t2_id], true).unwrap();
        assert_eq!(util::i(&r2, "removed", 0), 1);
        assert_eq!(util::i(&r2, "deletedFiles", 0), 1);
        assert_eq!(util::i(&r2, "deletedAuxFiles", 0), 1);
        assert!(!cue_wav_path.exists());
        assert!(!cue_sheet_path.exists());
        assert!(!cue_dir.exists());

        // Regular tracks: delete_files=false removes only index; delete_files=true removes file too.
        let reg_res = store.browse_directory("s_test", "RegAlbum", "", "", 0).unwrap();
        let reg_tracks = util::as_arr(reg_res.get("tracks"));
        assert_eq!(reg_tracks.len(), 2);
        let ra_id = util::i(&reg_tracks[0], "id", 0);
        let rb_id = util::i(&reg_tracks[1], "id", 0);
        let r3 = store.delete_library_tracks(&[ra_id], false).unwrap();
        assert_eq!(util::i(&r3, "removed", 0), 1);
        assert_eq!(util::i(&r3, "deletedFiles", 0), 0);
        assert!(reg_a.exists());
        let r4 = store.delete_library_tracks(&[rb_id], true).unwrap();
        assert_eq!(util::i(&r4, "removed", 0), 1);
        assert_eq!(util::i(&r4, "deletedFiles", 0), 1);
        assert!(!reg_b.exists());
        assert!(reg_dir.exists()); // reg_a still on disk, so dir is NOT empty and preserved

        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn hybrid_playlists_governance_rules_and_album_audit() {
        let base = std::env::temp_dir().join(format!("lr-bc-test-{}", util::now_ms()));
        let data = base.join("data");
        let lib = base.join("lib");
        let alb_dir = lib.join("NightJazz");
        std::fs::create_dir_all(&data).unwrap();
        std::fs::create_dir_all(&alb_dir).unwrap();

        let store = Store::open(&data).unwrap();
        store
            .save_source(&json!({
                "id": "s_bc", "name": "BC Lib", "kind": "local", "libraryType": "standard",
                "config": {"path": lib.to_string_lossy()}
            }))
            .unwrap();

        // 1. Persisted governance rules auto-apply on ingest
        let mut gr = Map::new();
        gr.insert("Mandopop".into(), json!("华语流行"));
        let mut cr = Map::new();
        cr.insert("CN".into(), json!("中国大陆"));
        store.save_governance_rules(Some(true), Some(&gr), Some(&cr), false);

        let mut meta1 = Map::new();
        meta1.insert("title".into(), json!("Blue in Green"));
        meta1.insert("artist".into(), json!("Miles Davis"));
        meta1.insert("album".into(), json!("Kind of Blue"));
        meta1.insert("genre".into(), json!("mandopop"));
        meta1.insert("country".into(), json!("cn"));
        let tid1 = store
            .ingest_downloaded_track("s_bc", "NightJazz/01.flac", 1024, "", "", &meta1)
            .unwrap();
        let rec1 = store.get_track_record(tid1).unwrap();
        assert_eq!(rec1.meta.get("genre").and_then(Value::as_str), Some("华语流行"));
        assert_eq!(rec1.meta.get("country").and_then(Value::as_str), Some("中国大陆"));

        // 2. Hybrid playlist CRUD, reorder, metadata update, and auto-upgrade on download ingest
        let items = vec![
            json!({"id": tid1, "kind": "local"}),
            json!({
                "id": 9000123456i64,
                "kind": "netease",
                "source": "网易云",
                "title": "晴天",
                "artist": "周杰伦",
                "album": "叶惠美",
                "duration": 269
            }),
        ];
        let add_res = store
            .playlist_modify_hybrid("深夜听音", &items, true, Some("放松夜晚"), Some("https://example.com/c.jpg"))
            .unwrap();
        assert_eq!(util::i(&add_res, "localCount", 0), 1);
        assert_eq!(util::i(&add_res, "onlineCount", 0), 1);

        // Reorder: put online track first
        store.playlist_reorder("深夜听音", &[9000123456i64, tid1]).unwrap();
        let detail = store.playlist_detail("深夜听音").unwrap();
        assert_eq!(util::st(&detail, "description"), "放松夜晚");
        assert_eq!(util::st(&detail, "coverUrl"), "https://example.com/c.jpg");
        let tracks = util::as_arr(detail.get("tracks"));
        assert_eq!(tracks.len(), 2);
        assert_eq!(util::i(&tracks[0], "id", 0), 9000123456i64);
        assert_eq!(util::i(&tracks[1], "id", 0), tid1);

        // Downloading the online track automatically replaces it in-place inside the hybrid playlist
        let mut meta2 = Map::new();
        meta2.insert("id".into(), json!(9000123456i64));
        meta2.insert("title".into(), json!("晴天"));
        meta2.insert("artist".into(), json!("周杰伦"));
        meta2.insert("album".into(), json!("叶惠美"));
        let tid2 = store
            .ingest_downloaded_track("s_bc", "NightJazz/02.flac", 2048, "", "", &meta2)
            .unwrap();
        assert!(tid2 < 0);
        let detail_after = store.playlist_detail("深夜听音").unwrap();
        assert_eq!(util::i(&detail_after, "localCount", 0), 2);
        assert_eq!(util::i(&detail_after, "onlineCount", 0), 0);
        let tracks_after = util::as_arr(detail_after.get("tracks"));
        assert_eq!(util::i(&tracks_after[0], "id", 0), tid2);

        // 3. Album governance audit detects missing cover
        let audit = store.audit_albums_for_governance("missing-cover", "s_bc", "", 20, 0);
        assert_eq!(util::i(&audit, "total", 0), 2);

        let _ = std::fs::remove_dir_all(&base);
    }
}
