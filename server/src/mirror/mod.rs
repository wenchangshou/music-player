//! Cloud SQLite mirror of each device's local music library metadata
//! (port of `library_mirror.py`).
//!
//! Edge devices push a compact metadata snapshot whenever their library revision changes. Web
//! clients then browse/search/filter albums, artists, playlists, tracks and the classical hall
//! directly from the server without waking the player. The same mirror also indexes the
//! server's own network library (WebDAV/SMB/local sources) in memory-only mode.

pub mod heur;
mod ingest;
mod releases;
pub mod versions;

use crate::catalogue;
use crate::labels;
use crate::text::{alpha_bucket, has_han, name_key, pinyin_terms, sort_key_pinyin, to_simplified};
use crate::util::{self, ApiResult};
use base64::Engine;
use hmac::{Hmac, Mac};
use heur::*;
use parking_lot::{Mutex, ReentrantMutex};
use rand::seq::SliceRandom;
use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{json, Map, Value};
use std::cell::RefCell;
use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::{Arc, OnceLock};

pub const MAX_TRACKS: usize = 200_000;
pub const MAX_PLAYLISTS: usize = 500;
pub const MAX_MIRROR_ARTWORK: usize = 96 * 1024;

/// A normalized mirrored track.
#[derive(Debug, Clone, Default)]
pub struct MTrack {
    pub id: i64,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub album_artist: String,
    pub genre: String,
    pub country_explicit: String,
    pub country: String,
    pub year: String,
    pub duration: i64,
    pub track_number: i64,
    pub disc_number: i64,
    pub lossless: bool,
    pub lyrics: String,
    pub audio_format: String,
    pub audio_badge: String,
    pub audio_summary: String,
    pub bit_depth: i64,
    pub sample_rate: i64,
    pub bitrate: i64,
    pub classical: i64,
    pub composer: String,
    pub work: String,
    pub part: String,
    pub conductor: String,
    pub ensemble: String,
    pub disc_subtitle: String,
    pub label: String,
    /// Names the track had before translation (`zh_name_changes`). Search only, never shown.
    pub orig_names: String,
    /// The original album-artist credit (or artist when there is none), when it was translated.
    pub orig_credit: String,
    pub is_cue: bool,
}

/// `_int_or`: ints pass, "3/12" strings parse their head, everything else is the default.
pub fn int_or(v: Option<&Value>, default: i64) -> i64 {
    match v {
        Some(Value::Number(n)) if n.is_i64() || n.is_u64() => n.as_i64().unwrap_or(default),
        Some(Value::String(s)) => s.split('/').next().unwrap_or("").trim().parse().unwrap_or(default),
        _ => default,
    }
}

fn clip_field(raw: &Value, key: &str, limit: usize) -> String {
    util::clip(&util::s(raw, key), limit)
}

/// Validate and clip one uploaded track (`_normalize_track`).
pub fn normalize_track(raw: &Value) -> Option<MTrack> {
    let obj = raw.as_object()?;
    let id = match obj.get("id") {
        Some(Value::Number(n)) if n.is_i64() || n.is_u64() => n.as_i64()?,
        _ => return None,
    };
    let either = |a: &str, b: &str| -> Option<&Value> { if obj.contains_key(a) { obj.get(a) } else { obj.get(b) } };
    let classical = match obj.get("classical") {
        Some(Value::Bool(b)) => *b as i64,
        Some(Value::Number(n)) if n.as_f64() == Some(0.0) => 0,
        Some(Value::Number(n)) if n.as_f64() == Some(1.0) => 1,
        _ => -1,
    };
    let album_artist = {
        let a = clip_field(raw, "albumArtist", 300);
        if a.is_empty() {
            clip_field(raw, "album_artist", 300)
        } else {
            a
        }
    };
    let explicit = {
        let c = clip_field(raw, "country", 64);
        let c = if c.is_empty() { clip_field(raw, "region", 64) } else { c };
        c.trim().to_string()
    };
    let lyrics = {
        let l = util::s(raw, "lyrics");
        util::clip(if l.is_empty() { "none" } else { &l }, 32)
    };
    let disc_subtitle = {
        let d = clip_field(raw, "discSubtitle", 300);
        if d.is_empty() {
            clip_field(raw, "disc_subtitle", 300)
        } else {
            d
        }
    };
    let mut t = MTrack {
        id,
        title: clip_field(raw, "title", 300),
        artist: clip_field(raw, "artist", 300),
        album: clip_field(raw, "album", 300),
        album_artist,
        genre: clip_field(raw, "genre", 120),
        country_explicit: explicit.clone(),
        country: explicit,
        year: clip_field(raw, "year", 32),
        duration: int_or(obj.get("duration"), 0).max(0),
        track_number: int_or(either("trackNumber", "track_number"), 0).max(0),
        disc_number: int_or(either("discNumber", "disc_number"), 0).max(0),
        lossless: util::b(raw, "lossless"),
        lyrics,
        audio_format: clip_field(raw, "audioFormat", 32),
        audio_badge: clip_field(raw, "audioBadge", 64),
        audio_summary: clip_field(raw, "audioSummary", 160),
        bit_depth: int_or(obj.get("bitDepth"), 0).max(0),
        sample_rate: int_or(obj.get("sampleRate"), 0).max(0),
        bitrate: int_or(obj.get("bitrate"), 0).max(0),
        classical,
        composer: clip_field(raw, "composer", 300),
        work: clip_field(raw, "work", 300),
        part: clip_field(raw, "part", 300),
        conductor: clip_field(raw, "conductor", 300),
        ensemble: clip_field(raw, "ensemble", 300),
        disc_subtitle,
        label: clip_field(raw, "label", 160),
        orig_names: clip_field(raw, "origNames", 1200),
        orig_credit: clip_field(raw, "origCredit", 300),
        is_cue: !util::s(raw, "cueSheet").is_empty() || util::b(raw, "isCue"),
    };
    if t.country.is_empty() {
        t.country = infer_region(&t);
    }
    Some(t)
}

fn normalize_playlists(raw_playlists: Option<&Value>, contains: impl Fn(i64) -> bool) -> Vec<(String, Vec<i64>)> {
    let mut playlists: Vec<(String, Vec<i64>)> = Vec::new();
    if let Some(Value::Object(pl)) = raw_playlists {
        for (name, ids) in pl.iter().take(MAX_PLAYLISTS) {
            if name.trim().is_empty() {
                continue;
            }
            if let Value::Array(ids) = ids {
                let ids: Vec<i64> = ids
                    .iter()
                    .filter_map(|v| match v {
                        Value::Number(n) if n.is_i64() || n.is_u64() => n.as_i64(),
                        _ => None,
                    })
                    .filter(|id| contains(*id))
                    .collect();
                let key = util::clip(name, 64);
                if let Some(existing) = playlists.iter_mut().find(|p| p.0 == key) {
                    existing.1 = ids;
                } else {
                    playlists.push((key, ids));
                }
            }
        }
    }
    playlists
}

pub fn album_artwork_token(art_secret: &str, t: &MTrack) -> String {
    let album = if t.album.is_empty() { "未知专辑" } else { &t.album };
    let credit = if t.album_artist.is_empty() { &t.artist } else { &t.album_artist };
    let key = format!("{album}\0{credit}").to_lowercase();
    let mut mac = <Hmac<sha2::Sha256> as Mac>::new_from_slice(art_secret.as_bytes()).expect("hmac");
    mac.update(key.as_bytes());
    let digest = mac.finalize().into_bytes();
    base64::engine::general_purpose::URL_SAFE.encode(&digest[..18])
}

pub fn to_remote_track(t: &MTrack, art_secret: &str) -> Map<String, Value> {
    let cover = if art_secret.is_empty() {
        format!("/api/artwork/{}", t.id)
    } else {
        format!("/artwork/m/{}.jpg", album_artwork_token(art_secret, t))
    };
    let aa_or_artist = if t.album_artist.is_empty() { &t.artist } else { &t.album_artist };
    let mut out = Map::new();
    out.insert("id".into(), json!(t.id));
    out.insert("title".into(), json!(t.title));
    out.insert("artist".into(), json!(labels::display_credit(&to_simplified(&t.artist))));
    out.insert("album".into(), json!(labels::display_album(&to_simplified(&t.album), &to_simplified(aa_or_artist))));
    out.insert("source".into(), json!("本地音乐"));
    out.insert("kind".into(), json!("local"));
    out.insert("cover".into(), json!(cover));
    out.insert("duration".into(), json!(t.duration));
    out.insert("lyrics".into(), json!(t.lyrics));
    out.insert("lossless".into(), json!(t.lossless));
    if t.is_cue {
        out.insert("isCue".into(), json!(true));
    }
    if t.track_number > 0 {
        out.insert("trackNumber".into(), json!(t.track_number));
    }
    if t.disc_number > 0 {
        out.insert("discNumber".into(), json!(t.disc_number));
    }
    if !t.year.is_empty() {
        out.insert("year".into(), json!(t.year));
    }
    if !t.genre.is_empty() {
        out.insert("genre".into(), json!(t.genre));
    }
    if !t.country.is_empty() {
        out.insert("country".into(), json!(t.country));
    }
    if !t.album_artist.is_empty() {
        out.insert("albumArtist".into(), json!(labels::display_credit(&to_simplified(&t.album_artist))));
    }
    if !t.audio_format.is_empty() {
        out.insert("audioFormat".into(), json!(t.audio_format));
    }
    if !t.audio_badge.is_empty() {
        out.insert("audioBadge".into(), json!(t.audio_badge));
    }
    if !t.audio_summary.is_empty() {
        out.insert("audioSummary".into(), json!(t.audio_summary));
    }
    if t.bit_depth > 0 {
        out.insert("bitDepth".into(), json!(t.bit_depth));
    }
    if t.sample_rate > 0 {
        out.insert("sampleRate".into(), json!(t.sample_rate));
    }
    if t.bitrate > 0 {
        out.insert("bitrate".into(), json!(t.bitrate));
    }
    if !t.label.is_empty() {
        out.insert("label".into(), json!(t.label));
    }
    if t.classical == 1 {
        out.insert("classical".into(), json!(true));
    }
    if !t.composer.is_empty() {
        out.insert("composer".into(), json!(t.composer));
    }
    if !t.work.is_empty() {
        out.insert("work".into(), json!(t.work));
    }
    if !t.part.is_empty() {
        out.insert("part".into(), json!(t.part));
    }
    out
}

// ------------------------------------------------------------------------------------------
// Cache entries
// ------------------------------------------------------------------------------------------

pub struct Entry {
    pub rev: String,
    pub art_secret: String,
    pub updated_at: i64,
    pub tracks: Vec<Arc<MTrack>>,
    pub by_id: HashMap<i64, usize>,
    pub album_count: usize,
    pub search: Vec<Arc<str>>,
    pub facets: Value,
    pub playlists: Vec<(String, Vec<i64>)>,
    // Only populated by a live server-side sync. A device reloaded from mirror_devices
    // alone has no local tracks on disk and cannot serve as a patch baseline.
    local_rows: Option<Vec<ingest::LocalRow>>,
    classical_index: OnceLock<Arc<ClassicalIndex>>,
}

impl Entry {
    fn build(
        rev: &str, art_secret: &str, tracks: Vec<Arc<MTrack>>, playlists: Vec<(String, Vec<i64>)>,
        updated_at: Option<i64>, local_rows: Option<Vec<ingest::LocalRow>>,
    ) -> Self {
        let by_id = tracks.iter().enumerate().map(|(i, t)| (t.id, i)).collect();
        let search = tracks.iter().map(|t| Arc::from(standard_hay(t))).collect();
        let (album_count, facets) = if let Some(rows) = &local_rows {
            ingest::local_facets(&tracks, rows)
        } else {
            let rows: Vec<_> = tracks.iter().map(|t| TrackFacets::new(t)).collect();
            aggregate_facets(tracks.iter().map(|t| t.as_ref()).zip(rows.iter()))
        };
        Entry {
            rev: rev.to_string(),
            art_secret: art_secret.to_string(),
            updated_at: updated_at.unwrap_or_else(util::now_secs),
            by_id,
            album_count,
            search,
            facets,
            playlists,
            tracks,
            local_rows,
            classical_index: OnceLock::new(),
        }
    }

    pub fn playlist_names(&self) -> Vec<String> {
        self.playlists.iter().map(|p| p.0.clone()).collect()
    }

    pub fn track(&self, id: i64) -> Option<&Arc<MTrack>> {
        self.by_id.get(&id).map(|i| &self.tracks[*i])
    }
}

pub enum ArtLookup {
    Hit(Vec<u8>),
    Miss(String, i64),
    None,
}

struct Store {
    conn: Connection,
    cache: HashMap<String, Arc<Entry>>,
    known_art_tokens: HashMap<String, HashSet<String>>,
    mem_artworks: HashMap<String, Vec<u8>>,
}

pub struct LibraryMirror {
    store: ReentrantMutex<RefCell<Store>>,
    #[allow(dead_code)]
    readers: Option<util::SqliteReadPool>,
    artwork_dir: Option<PathBuf>,
    build_lock: Mutex<()>,
}

const UPSERT_ART: &str =
    "INSERT INTO mirror_artworks (token, device_id, sample_track_id, status, updated_at) VALUES (?, ?, ?, ?, ?)
     ON CONFLICT(token) DO UPDATE SET sample_track_id=excluded.sample_track_id,
     status=CASE WHEN excluded.status = 1 THEN 1 WHEN mirror_artworks.status = -1 THEN 0 ELSE mirror_artworks.status END";

const TRACK_COLUMNS: &[(&str, &str)] = &[
    ("audio_format", "TEXT NOT NULL DEFAULT ''"),
    ("audio_badge", "TEXT NOT NULL DEFAULT ''"),
    ("audio_summary", "TEXT NOT NULL DEFAULT ''"),
    ("bit_depth", "INTEGER NOT NULL DEFAULT 0"),
    ("sample_rate", "INTEGER NOT NULL DEFAULT 0"),
    ("bitrate", "INTEGER NOT NULL DEFAULT 0"),
    ("classical", "INTEGER NOT NULL DEFAULT -1"),
    ("composer", "TEXT NOT NULL DEFAULT ''"),
    ("work", "TEXT NOT NULL DEFAULT ''"),
    ("part", "TEXT NOT NULL DEFAULT ''"),
    ("conductor", "TEXT NOT NULL DEFAULT ''"),
    ("ensemble", "TEXT NOT NULL DEFAULT ''"),
    ("disc_subtitle", "TEXT NOT NULL DEFAULT ''"),
    ("country", "TEXT NOT NULL DEFAULT ''"),
    ("label", "TEXT NOT NULL DEFAULT ''"),
];

impl LibraryMirror {
    pub fn open(db_path: &Path) -> anyhow::Result<Self> {
        Self::open_with(db_path, None)
    }

    pub fn open_with(db_path: &Path, artwork_dir: Option<&Path>) -> anyhow::Result<Self> {
        let memory = db_path.as_os_str() == ":memory:";
        let artwork_dir = if !memory {
            if let Some(p) = db_path.parent() {
                std::fs::create_dir_all(p)?;
            }
            let d = artwork_dir.map(Path::to_path_buf).unwrap_or_else(|| db_path.with_file_name("mirror_artwork"));
            std::fs::create_dir_all(&d)?;
            Some(d)
        } else {
            artwork_dir.map(|d| {
                let _ = std::fs::create_dir_all(d);
                d.to_path_buf()
            })
        };
        let conn = if memory { Connection::open_in_memory()? } else { Connection::open(db_path)? };
        if !memory {
            util::enable_sqlite_incremental_vacuum(&conn);
            util::tune_sqlite_writer(&conn, 4000);
        } else {
            let _ = conn.pragma_update(None, "cache_size", -4000);
        }
        conn.execute_batch(
            "CREATE TABLE IF NOT EXISTS mirror_devices (
                device_id TEXT PRIMARY KEY, revision TEXT NOT NULL, updated_at INTEGER NOT NULL,
                playlists_json TEXT NOT NULL, art_secret TEXT NOT NULL DEFAULT '');
             CREATE TABLE IF NOT EXISTS mirror_tracks (
                device_id TEXT NOT NULL, ord INTEGER NOT NULL, id INTEGER NOT NULL, title TEXT NOT NULL,
                artist TEXT NOT NULL, album TEXT NOT NULL, album_artist TEXT NOT NULL, genre TEXT NOT NULL,
                year TEXT NOT NULL, duration INTEGER NOT NULL, track_number INTEGER NOT NULL,
                disc_number INTEGER NOT NULL, lossless INTEGER NOT NULL, lyrics TEXT NOT NULL,
                audio_format TEXT NOT NULL DEFAULT '', audio_badge TEXT NOT NULL DEFAULT '',
                audio_summary TEXT NOT NULL DEFAULT '', bit_depth INTEGER NOT NULL DEFAULT 0,
                sample_rate INTEGER NOT NULL DEFAULT 0, bitrate INTEGER NOT NULL DEFAULT 0,
                classical INTEGER NOT NULL DEFAULT -1, PRIMARY KEY (device_id, id));
             CREATE INDEX IF NOT EXISTS idx_mirror_tracks_ord ON mirror_tracks(device_id, ord);
             CREATE TABLE IF NOT EXISTS mirror_artworks (
                token TEXT PRIMARY KEY, device_id TEXT NOT NULL, sample_track_id INTEGER NOT NULL,
                status INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL);
             CREATE INDEX IF NOT EXISTS idx_mirror_artworks_device ON mirror_artworks(device_id);
             CREATE INDEX IF NOT EXISTS idx_mirror_artworks_dev_status ON mirror_artworks(device_id, status);",
        )?;
        let dev_cols = crate::auth::table_columns(&conn, "mirror_devices")?;
        if !dev_cols.iter().any(|c| c == "art_secret") {
            conn.execute("ALTER TABLE mirror_devices ADD COLUMN art_secret TEXT NOT NULL DEFAULT ''", [])?;
        }
        let track_cols = crate::auth::table_columns(&conn, "mirror_tracks")?;
        for (col, ddl) in TRACK_COLUMNS {
            if !track_cols.iter().any(|c| c == col) {
                conn.execute(&format!("ALTER TABLE mirror_tracks ADD COLUMN {col} {ddl}"), [])?;
            }
        }
        // Retire the unused write-only trigram FTS5 table (all queries use the richer in-memory
        // Entry.search index with pinyin, diacritic & bilingual support) and reclaim bloated freelists.
        let _ = conn.execute_batch("DROP TABLE IF EXISTS mirror_tracks_fts;");
        if !memory {
            util::compact_sqlite_if_bloated(&conn, db_path);
        }
        let readers = if memory { None } else { util::SqliteReadPool::open(db_path, 4, 2000).ok() };
        Ok(Self {
            store: ReentrantMutex::new(RefCell::new(Store {
                conn,
                cache: HashMap::new(),
                known_art_tokens: HashMap::new(),
                mem_artworks: HashMap::new(),
            })),
            readers,
            artwork_dir,
            build_lock: Mutex::new(()),
        })
    }

    pub fn fts5_enabled(&self) -> bool {
        false
    }

    pub fn checkpoint_wal(&self) -> (i64, i64, i64) {
        let g = self.store.lock();
        let s = g.borrow();
        util::checkpoint_sqlite_wal(&s.conn)
    }

    pub fn revision(&self, device_id: &str) -> Option<String> {
        let g = self.store.lock();
        let s = g.borrow();
        if let Some(c) = s.cache.get(device_id) {
            return Some(c.rev.clone());
        }
        s.conn
            .query_row("SELECT revision FROM mirror_devices WHERE device_id = ?", [device_id], |r| r.get(0))
            .optional()
            .ok()
            .flatten()
    }

    pub fn has_device(&self, device_id: &str) -> bool {
        self.revision(device_id).is_some()
    }

    /// `{"tracks", "albums", "revision", "updatedAt"}` or `null`.
    pub fn summary(&self, device_id: &str) -> Value {
        let cached = {
            let g = self.store.lock();
            let s = g.borrow();
            s.cache.get(device_id).cloned()
        };
        if let Some(c) = cached {
            return json!({"tracks": c.tracks.len(), "albums": c.album_count, "revision": c.rev, "updatedAt": c.updated_at});
        }
        let row: Option<(String, i64)> = {
            let g = self.store.lock();
            let s = g.borrow();
            s.conn
                .query_row("SELECT revision, updated_at FROM mirror_devices WHERE device_id = ?", [device_id], |r| {
                    Ok((r.get(0)?, r.get(1)?))
                })
                .optional()
                .ok()
                .flatten()
        };
        let Some((rev, updated)) = row else { return Value::Null };
        match self.load(device_id) {
            Some(e) => json!({"tracks": e.tracks.len(), "albums": e.album_count, "revision": rev, "updatedAt": updated}),
            None => Value::Null,
        }
    }

    pub fn needs_sync(&self, device_id: &str, device_rev: &str) -> bool {
        if device_rev.is_empty() {
            return false;
        }
        self.revision(device_id).as_deref() != Some(device_rev)
    }

    pub fn delete_device(&self, device_id: &str) {
        let g = self.store.lock();
        let mut s = g.borrow_mut();
        s.cache.remove(device_id);
        s.known_art_tokens.remove(device_id);
        let tokens: Vec<String> = s
            .conn
            .prepare("SELECT token FROM mirror_artworks WHERE device_id = ?")
            .and_then(|mut st| st.query_map([device_id], |r| r.get(0)).map(|it| it.flatten().collect()))
            .unwrap_or_default();
        for t in &tokens {
            s.mem_artworks.remove(t);
            if let Some(d) = &self.artwork_dir {
                let _ = std::fs::remove_file(d.join(format!("{t}.jpg")));
            }
        }
        let _ = s.conn.execute("DELETE FROM mirror_artworks WHERE device_id = ?", [device_id]);
        let _ = s.conn.execute("DELETE FROM mirror_tracks WHERE device_id = ?", [device_id]);
        let _ = s.conn.execute("DELETE FROM mirror_devices WHERE device_id = ?", [device_id]);
    }

    pub fn lookup_artwork(&self, token: &str) -> ArtLookup {
        let g = self.store.lock();
        let s = g.borrow();
        let row: Option<(String, i64, i64, Option<i64>)> = s
            .conn
            .query_row(
                "SELECT device_id, sample_track_id, status, updated_at FROM mirror_artworks WHERE token = ?",
                [token],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )
            .optional()
            .ok()
            .flatten();
        let Some((device_id, track_id, status, updated_at)) = row else { return ArtLookup::None };
        if status == -1 {
            // Retry negative-cached covers after 5 minutes so moved folders self-heal.
            if util::now_secs() - updated_at.unwrap_or(0) < 300 {
                return ArtLookup::None;
            }
            let _ = s.conn.execute("UPDATE mirror_artworks SET status = 0 WHERE token = ?", [token]);
        }
        if status == 1 {
            if let Some(d) = &self.artwork_dir {
                if let Ok(b) = std::fs::read(d.join(format!("{token}.jpg"))) {
                    return ArtLookup::Hit(b);
                }
            } else if let Some(b) = s.mem_artworks.get(token) {
                return ArtLookup::Hit(b.clone());
            }
            let _ = s.conn.execute("UPDATE mirror_artworks SET status = 0 WHERE token = ?", [token]);
        }
        ArtLookup::Miss(device_id, track_id)
    }

    /// Persist a fetched album cover (or negative-cache `None` when the track has no cover).
    pub fn store_artwork(&self, token: &str, jpeg: Option<&[u8]>) {
        let valid = jpeg.filter(|d| !d.is_empty() && d.len() <= MAX_MIRROR_ARTWORK && d.starts_with(&[0xff, 0xd8, 0xff]));
        let now = util::now_secs();
        let g = self.store.lock();
        let mut s = g.borrow_mut();
        if let Some(data) = valid {
            if let Some(d) = &self.artwork_dir {
                let _ = util::atomic_write(&d.join(format!("{token}.jpg")), data);
            } else {
                s.mem_artworks.insert(token.to_string(), data.to_vec());
            }
            let _ = s.conn.execute("UPDATE mirror_artworks SET status = 1, updated_at = ? WHERE token = ?", params![now, token]);
        } else {
            let _ = s.conn.execute("UPDATE mirror_artworks SET status = -1, updated_at = ? WHERE token = ?", params![now, token]);
        }
    }

    pub fn pending_artwork_tokens(&self, device_id: &str) -> Vec<String> {
        let g = self.store.lock();
        let s = g.borrow();
        s.conn
            .prepare("SELECT token FROM mirror_artworks WHERE device_id = ? AND status = 0 ORDER BY updated_at DESC")
            .and_then(|mut st| st.query_map([device_id], |r| r.get(0)).map(|it| it.flatten().collect()))
            .unwrap_or_default()
    }

    pub fn sync(&self, device_id: &str, revision: &Value, raw_tracks: &Value, raw_playlists: Option<&Value>, persist_tracks: bool) -> ApiResult<Value> {
        let rev = util::py_str(revision);
        let rev = if util::truthy(revision) { rev.trim().to_string() } else { String::new() };
        if rev.is_empty() || util::char_len(&rev) > 128 {
            return util::fail(400, "无效曲库版本号");
        }
        let items = match raw_tracks {
            Value::Array(a) if a.len() <= MAX_TRACKS => a,
            _ => return util::fail(400, "曲库数据无效"),
        };
        let mut tracks: Vec<Arc<MTrack>> = Vec::with_capacity(items.len());
        let mut seen = HashSet::new();
        for item in items {
            if let Some(n) = normalize_track(item) {
                if seen.insert(n.id) {
                    tracks.push(Arc::new(n));
                }
            }
        }
        let playlists = normalize_playlists(raw_playlists, |id| seen.contains(&id));
        let now = util::now_secs();
        let art_secret = {
            let g = self.store.lock();
            let s = g.borrow();
            match s.cache.get(device_id).filter(|c| !c.art_secret.is_empty()) {
                Some(c) => c.art_secret.clone(),
                None => {
                    let existing: Option<String> = s
                        .conn
                        .query_row("SELECT art_secret FROM mirror_devices WHERE device_id = ?", [device_id], |r| r.get(0))
                        .optional()
                        .ok()
                        .flatten();
                    existing.filter(|s| !s.is_empty()).unwrap_or_else(|| util::token_urlsafe(18))
                }
            }
        };
        let mut album_samples: Vec<(String, i64)> = Vec::new();
        let mut album_track_ids: HashMap<String, Vec<i64>> = HashMap::new();
        let mut sample_seen = HashSet::new();
        let mut local_rows = (!persist_tracks).then(|| Vec::with_capacity(tracks.len()));
        for t in &tracks {
            let tok = album_artwork_token(&art_secret, t);
            if let Some(rows) = &mut local_rows {
                rows.push(ingest::LocalRow::new(t, &tok));
            }
            album_track_ids.entry(tok.clone()).or_default().push(t.id);
            if sample_seen.insert(tok.clone()) {
                album_samples.push((tok, t.id));
            }
        }
        let count = tracks.len();
        let new_entry = Entry::build(&rev, &art_secret, tracks, playlists, Some(now), local_rows);
        let g = self.store.lock();
        let mut s = g.borrow_mut();
        // Reuse cached artwork across album renames when any track in the album already has a cached cover.
        let cached_by_track: HashMap<i64, String> = s
            .conn
            .prepare("SELECT token, sample_track_id FROM mirror_artworks WHERE device_id = ? AND status = 1")
            .and_then(|mut st| {
                st.query_map([device_id], |r| Ok((r.get::<_, i64>(1)?, r.get::<_, String>(0)?)))
                    .map(|it| it.flatten().collect())
            })
            .unwrap_or_default();
        let reuse_cover = |tok: &str, mem_artworks: &mut HashMap<String, Vec<u8>>| {
            let previous = album_track_ids[tok].iter().filter_map(|id| cached_by_track.get(id).map(String::as_str));
            self.reuse_cover(tok, previous, mem_artworks)
        };
        if persist_tracks {
            let playlists_json = {
                let mut m = Map::new();
                for (k, v) in &new_entry.playlists {
                    m.insert(k.clone(), json!(v));
                }
                util::to_json(&Value::Object(m))
            };
            let reused_statuses: Vec<i64> = album_samples.iter().map(|(tok, _)| reuse_cover(tok, &mut s.mem_artworks)).collect();
            let tx = s.conn.transaction()?;
            tx.execute("DELETE FROM mirror_tracks WHERE device_id = ?", [device_id])?;
            {
                let mut ins = tx.prepare(
                    "INSERT INTO mirror_tracks (device_id, ord, id, title, artist, album, album_artist, genre, year,
                     duration, track_number, disc_number, lossless, lyrics, audio_format, audio_badge, audio_summary,
                     bit_depth, sample_rate, bitrate, classical, composer, work, part, conductor, ensemble, disc_subtitle, country, label)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                )?;
                for (ord, t) in new_entry.tracks.iter().enumerate() {
                    ins.execute(params![
                        device_id, ord as i64, t.id, t.title, t.artist, t.album, t.album_artist, t.genre, t.year,
                        t.duration, t.track_number, t.disc_number, t.lossless as i64, t.lyrics, t.audio_format,
                        t.audio_badge, t.audio_summary, t.bit_depth, t.sample_rate, t.bitrate, t.classical,
                        t.composer, t.work, t.part, t.conductor, t.ensemble, t.disc_subtitle, t.country_explicit, t.label
                    ])?;
                }
                let mut art = tx.prepare(UPSERT_ART)?;
                for ((tok, sid), st) in album_samples.iter().zip(reused_statuses.iter()) {
                    art.execute(params![tok, device_id, sid, st, now])?;
                }
            }
            tx.execute(
                "INSERT INTO mirror_devices (device_id, revision, updated_at, playlists_json, art_secret) VALUES (?, ?, ?, ?, ?)
                 ON CONFLICT(device_id) DO UPDATE SET revision=excluded.revision, updated_at=excluded.updated_at,
                 playlists_json=excluded.playlists_json, art_secret=excluded.art_secret",
                params![device_id, rev, now, playlists_json, art_secret],
            )?;
            tx.commit()?;
            s.known_art_tokens.insert(device_id.to_string(), album_samples.iter().map(|a| a.0.clone()).collect());
        } else {
            if !s.known_art_tokens.contains_key(device_id) {
                let known: HashSet<String> = s
                    .conn
                    .prepare("SELECT token FROM mirror_artworks WHERE device_id = ?")
                    .and_then(|mut st| st.query_map([device_id], |r| r.get(0)).map(|it| it.flatten().collect()))
                    .unwrap_or_default();
                s.known_art_tokens.insert(device_id.to_string(), known);
            }
            let new_art: Vec<(String, i64)> = {
                let known = &s.known_art_tokens[device_id];
                album_samples.iter().filter(|(t, _)| !known.contains(t)).cloned().collect()
            };
            let reused_statuses: Vec<i64> = new_art.iter().map(|(tok, _)| reuse_cover(tok, &mut s.mem_artworks)).collect();
            let tx = s.conn.transaction()?;
            for ((tok, sid), st) in new_art.iter().zip(reused_statuses.iter()) {
                tx.execute(UPSERT_ART, params![tok, device_id, sid, st, now])?;
            }
            tx.execute(
                "INSERT INTO mirror_devices (device_id, revision, updated_at, playlists_json, art_secret) VALUES (?, ?, ?, '{}', ?)
                 ON CONFLICT(device_id) DO UPDATE SET revision=excluded.revision, updated_at=excluded.updated_at, art_secret=excluded.art_secret",
                params![device_id, rev, now, art_secret],
            )?;
            tx.commit()?;
            let known = s.known_art_tokens.get_mut(device_id).unwrap();
            known.extend(new_art.into_iter().map(|(token, _)| token));
        }
        let old = s.cache.insert(device_id.to_string(), Arc::new(new_entry));
        drop(s);
        drop(g);
        drop(old);
        util::trim_heap();
        Ok(json!({"ok": true, "revision": rev, "count": count}))
    }

    /// Map the device's own track ids to their album's mirror cover (/artwork/m/<token>.jpg).
    pub fn album_cover_urls(&self, device_id: &str, track_ids: &HashSet<i64>) -> HashMap<i64, String> {
        let Some(e) = self.load(device_id) else { return HashMap::new() };
        if e.art_secret.is_empty() {
            return HashMap::new();
        }
        track_ids
            .iter()
            .filter_map(|tid| e.track(*tid).map(|t| (*tid, format!("/artwork/m/{}.jpg", album_artwork_token(&e.art_secret, t)))))
            .collect()
    }

    pub fn load(&self, device_id: &str) -> Option<Arc<Entry>> {
        let g = self.store.lock();
        {
            let s = g.borrow();
            if let Some(c) = s.cache.get(device_id) {
                return Some(c.clone());
            }
        }
        let s = g.borrow();
        let meta: Option<(String, String, Option<String>)> = s
            .conn
            .query_row("SELECT revision, playlists_json, art_secret FROM mirror_devices WHERE device_id = ?", [device_id], |r| {
                Ok((r.get(0)?, r.get(1)?, r.get(2)?))
            })
            .optional()
            .ok()
            .flatten();
        let (rev, playlists_json, art_secret) = meta?;
        let art_secret = match art_secret.filter(|a| !a.is_empty()) {
            Some(a) => a,
            None => {
                let a = util::token_urlsafe(18);
                let _ = s.conn.execute("UPDATE mirror_devices SET art_secret = ? WHERE device_id = ?", params![a, device_id]);
                a
            }
        };
        let tracks: Vec<Arc<MTrack>> = s
            .conn
            .prepare(
                "SELECT id, title, artist, album, album_artist, genre, year, duration, track_number, disc_number, lossless,
                 lyrics, audio_format, audio_badge, audio_summary, bit_depth, sample_rate, bitrate, classical,
                 composer, work, part, conductor, ensemble, disc_subtitle, country, label
                 FROM mirror_tracks WHERE device_id = ? ORDER BY ord ASC",
            )
            .and_then(|mut st| {
                st.query_map([device_id], |r| {
                    let explicit: String = r.get::<_, Option<String>>(25)?.unwrap_or_default().trim().to_string();
                    let mut t = MTrack {
                        id: r.get(0)?,
                        title: r.get(1)?,
                        artist: r.get(2)?,
                        album: r.get(3)?,
                        album_artist: r.get(4)?,
                        genre: r.get(5)?,
                        year: r.get(6)?,
                        duration: r.get(7)?,
                        track_number: r.get(8)?,
                        disc_number: r.get(9)?,
                        lossless: r.get::<_, i64>(10)? != 0,
                        lyrics: r.get(11)?,
                        audio_format: r.get(12)?,
                        audio_badge: r.get(13)?,
                        audio_summary: r.get(14)?,
                        bit_depth: r.get(15)?,
                        sample_rate: r.get(16)?,
                        bitrate: r.get(17)?,
                        classical: r.get(18)?,
                        composer: r.get::<_, Option<String>>(19)?.unwrap_or_default(),
                        work: r.get::<_, Option<String>>(20)?.unwrap_or_default(),
                        part: r.get::<_, Option<String>>(21)?.unwrap_or_default(),
                        conductor: r.get::<_, Option<String>>(22)?.unwrap_or_default(),
                        ensemble: r.get::<_, Option<String>>(23)?.unwrap_or_default(),
                        disc_subtitle: r.get::<_, Option<String>>(24)?.unwrap_or_default(),
                        country_explicit: explicit.clone(),
                        country: explicit,
                        label: r.get::<_, Option<String>>(26)?.unwrap_or_default(),
                        ..Default::default()
                    };
                    if t.country.is_empty() {
                        t.country = infer_region(&t);
                    }
                    Ok(Arc::new(t))
                })
                .map(|it| it.flatten().collect())
            })
            .unwrap_or_default();
        let playlists: Vec<(String, Vec<i64>)> = match serde_json::from_str::<Value>(&playlists_json) {
            Ok(Value::Object(m)) => m
                .into_iter()
                .map(|(k, v)| (k, util::as_arr(Some(&v)).iter().filter_map(Value::as_i64).collect()))
                .collect(),
            _ => vec![],
        };
        drop(s);
        let entry = Arc::new(Entry::build(&rev, &art_secret, tracks, playlists, None, None));
        g.borrow_mut().cache.insert(device_id.to_string(), entry.clone());
        Some(entry)
    }

    /// Build the classical catalogue before the first work is opened.
    pub fn warm(&self) {
        let devices: Vec<String> = {
            let g = self.store.lock();
            let s = g.borrow();
            s.conn
                .prepare("SELECT device_id FROM mirror_devices")
                .and_then(|mut st| st.query_map([], |r| r.get(0)).map(|it| it.flatten().collect()))
                .unwrap_or_default()
        };
        for d in devices {
            if let Some(e) = self.load(&d) {
                self.classical_index(&e);
            }
        }
    }

    // --------------------------------------------------------------------------- queries

    /// In-memory substring match against the normalized search index (replaces the retired
    /// SQLite FTS5 trigram table, avoiding ~68 MB index bloat and 150 MB freelist fragmentation).
    pub fn fts_search(&self, device_id: &str, tokens: &[&str]) -> Option<HashSet<i64>> {
        let needles: Vec<String> = tokens
            .iter()
            .map(|t| t.trim().to_lowercase())
            .filter(|t| !t.is_empty())
            .collect();
        if needles.is_empty() {
            return None;
        }
        let entry = self.load(device_id)?;
        let ids: HashSet<i64> = entry
            .tracks
            .iter()
            .zip(entry.search.iter())
            .filter(|(_, hay)| needles.iter().all(|n| hay.contains(n.as_str())))
            .map(|(t, _)| t.id)
            .collect();
        Some(ids)
    }

    pub fn query_local(&self, device_id: &str, command: &Value) -> Option<Value> {
        self.query_local_with_extra(device_id, command, &LocalFocusExtra::default())
    }

    pub fn query_local_with_extra(&self, device_id: &str, command: &Value, extra: &LocalFocusExtra) -> Option<Value> {
        let entry = self.load(device_id)?;
        // Always scan the rich in-memory normalized + pinyin + bilingual index directly so
        // diacritics (Dvořák), punctuation (AC/DC), pinyin initials (zjl), translated names,
        // and fuzzy fallback are never dropped by SQLite FTS5 prefix-only filtering.
        Some(query_local_entry_with_fts(&entry, command, None, extra))
    }

    pub fn query_lyrics_missing(&self, device_id: &str, command: &Value) -> Option<Value> {
        let entry = self.load(device_id)?;
        let query = util::clip(&util::st(command, "query").to_lowercase(), 160);
        let offset = int_or(command.get("offset"), 0).clamp(0, 100_000) as usize;
        let without: Vec<&Arc<MTrack>> = entry
            .tracks
            .iter()
            .filter(|t| t.lyrics == "none" && (query.is_empty() || format!("{} {} {}", t.title, t.artist, t.album).to_lowercase().contains(&query)))
            .collect();
        let start = offset.min(without.len());
        let end = (start + 50).min(without.len());
        Some(json!({
            "tracks": without[start..end].iter().map(|t| Value::Object(to_remote_track(t, &entry.art_secret))).collect::<Vec<_>>(),
            "next": if end < without.len() { json!(end) } else { json!(-1) },
            "total": without.len(),
        }))
    }

    fn art_status(&self) -> HashMap<String, i64> {
        let g = self.store.lock();
        let s = g.borrow();
        s.conn
            .prepare("SELECT token, status FROM mirror_artworks")
            .and_then(|mut st| st.query_map([], |r| Ok((r.get(0)?, r.get(1)?))).map(|it| it.flatten().collect()))
            .unwrap_or_default()
    }

    pub fn classical_index(&self, entry: &Arc<Entry>) -> Arc<ClassicalIndex> {
        if let Some(i) = entry.classical_index.get() {
            return i.clone();
        }
        let _g = self.build_lock.lock();
        if let Some(i) = entry.classical_index.get() {
            return i.clone();
        }
        let idx = Arc::new(build_classical_index(entry, &self.art_status()));
        let _ = entry.classical_index.set(idx.clone());
        idx
    }

    /// Resolve work identity from the catalogue rather than trusting player input.
    pub fn playback_track(&self, device_id: &str, id: i64) -> Option<Value> {
        let entry = self.load(device_id)?;
        let track = entry.track(id)?;
        if is_classical(track) {
            let idx = self.classical_index(&entry);
            if let Some(&(wi, pi, mi)) = idx.positions.get(&id) {
                let work = &idx.works[wi];
                let perf = &work.perf_list[pi];
                let mut out = fmt_track(track, &perf.tracks[mi].1, &entry.art_secret, &work.title, &work.key);
                out["classical"] = json!(true);
                out["composer"] = json!(work.composer);
                out["composerKey"] = json!(work.composer_key);
                out["movementIndex"] = json!(mi + 1);
                out["movementCount"] = json!(perf.tracks.len());
                out["versionCount"] = json!(work.version_count);
                return Some(out);
            }
        }
        Some(Value::Object(to_remote_track(track, &entry.art_secret)))
    }

    pub fn query_classical(&self, device_id: &str, command: &Value) -> Option<Value> {
        self.query_classical_with_dict(device_id, command, &[])
    }

    pub fn query_classical_with_dict(
        &self,
        device_id: &str,
        command: &Value,
        zh_dict_pairs: &[(String, String)],
    ) -> Option<Value> {
        let entry = self.load(device_id)?;
        let idx = self.classical_index(&entry);
        Some(query_classical_index(&entry, &idx, command, zh_dict_pairs))
    }

    /// Pick the next complete classical work for Roon-style Classical Radio continuation.
    /// When `seed_track_id != 0` and not found in the classical index, returns `None` unless `force` is true.
    pub fn next_classical_radio_work(
        &self,
        device_id: &str,
        seed_track_id: i64,
        exclude_ids: &HashSet<i64>,
        archived_ids: &HashSet<i64>,
        preferred: &HashMap<String, String>,
        force: bool,
    ) -> Option<Value> {
        let entry = self.load(device_id)?;
        let idx = self.classical_index(&entry);
        if idx.works.is_empty() {
            return None;
        }
        let seed_work: Option<&Arc<Work>> = if seed_track_id != 0 {
            idx.positions.get(&seed_track_id).map(|&(wi, _, _)| &idx.works[wi])
        } else {
            None
        };
        if seed_track_id != 0 && seed_work.is_none() && !force {
            return None;
        }
        let seed_key = seed_work.map(|w| w.key.as_str()).unwrap_or("");
        let seed_era = seed_work.map(|w| w.era.as_str()).unwrap_or("");
        let seed_form = seed_work.map(|w| w.form.as_str()).unwrap_or("");
        let seed_comp = seed_work.map(|w| w.composer_key.as_str()).unwrap_or("");

        fn choose_perf<'a>(w: &'a Work, preferred: &HashMap<String, String>) -> Option<&'a Perf> {
            w.preferred(preferred).or_else(|| w.perf_list.first())
        }

        let mut scored: Vec<(i32, &Arc<Work>, &Perf)> = Vec::new();
        for w in &idx.works {
            if !seed_key.is_empty() && w.key == seed_key {
                continue;
            }
            let Some(perf) = choose_perf(w, preferred) else { continue };
            if perf.tracks.is_empty() || perf.tracks.len() > 24 {
                continue;
            }
            if perf.tracks.iter().any(|(t, _)| exclude_ids.contains(&t.id) || archived_ids.contains(&t.id)) {
                continue;
            }
            let mut score = 0i32;
            if !seed_era.is_empty() && w.era == seed_era {
                score += 4;
            }
            if !seed_form.is_empty() && w.form == seed_form {
                score += 4;
            }
            if !seed_comp.is_empty() && w.composer_key == seed_comp {
                score += 2;
            }
            if w.version_count > 1 || preferred.contains_key(&w.key) {
                score += 1;
            }
            scored.push((score, w, perf));
        }
        if scored.is_empty() {
            // Fallback: allow any non-seed work even if previously seen in queue.
            for w in &idx.works {
                if !seed_key.is_empty() && w.key == seed_key {
                    continue;
                }
                if let Some(perf) = choose_perf(w, preferred) {
                    if !perf.tracks.is_empty() && perf.tracks.len() <= 24 && !perf.tracks.iter().any(|(t, _)| archived_ids.contains(&t.id)) {
                        scored.push((0, w, perf));
                    }
                }
            }
        }
        if scored.is_empty() {
            return None;
        }
        scored.sort_by(|a, b| b.0.cmp(&a.0));
        let top_n = scored.len().min(16);
        let mut pool: Vec<(i32, &Arc<Work>, &Perf)> = scored.into_iter().take(top_n).collect();
        pool.shuffle(&mut rand::thread_rng());
        let (_, w, perf) = pool.into_iter().next()?;
        let tracks: Vec<Value> = perf
            .tracks
            .iter()
            .map(|(t, ml)| fmt_track(t, ml, &idx.art_secret, &w.title, &w.key))
            .collect();
        Some(json!({
            "ok": true,
            "workKey": w.key,
            "workTitle": w.title,
            "composer": w.composer,
            "era": w.era,
            "form": w.form,
            "tracks": tracks,
        }))
    }

    /// Build Roon-style classical listening insights from play_events + collection overview.
    pub fn classical_insights(&self, device_id: &str, events: &[(i64, String, String, i64, i64)]) -> Value {
        let Some(entry) = self.load(device_id) else {
            return json!({"totalPlays": 0, "totalMinutes": 0, "eras": [], "forms": [], "topComposers": [], "recentWorks": []});
        };
        let idx = self.classical_index(&entry);
        let mut total_plays = 0usize;
        let mut total_ms = 0i64;
        let mut comp_stats: HashMap<String, (String, String, usize, i64)> = HashMap::new();
        let mut era_stats: HashMap<String, (usize, i64)> = HashMap::new();
        let mut form_stats: HashMap<String, (usize, i64)> = HashMap::new();
        let mut seen_works = HashSet::new();
        let mut recent_works: Vec<Value> = Vec::new();
        let mut recent_seen = HashSet::new();

        for (tid, ev_comp, ev_title, played_ms, played_at) in events {
            let ms = (*played_ms).max(0);
            if let Some(&(wi, _, _)) = idx.positions.get(tid) {
                let w = &idx.works[wi];
                total_plays += 1;
                total_ms += ms;
                seen_works.insert(w.key.clone());
                let ce = comp_stats
                    .entry(w.composer_key.clone())
                    .or_insert_with(|| (w.composer.clone(), w.era.clone(), 0, 0));
                ce.2 += 1;
                ce.3 += ms;
                if !w.era.is_empty() {
                    let ee = era_stats.entry(w.era.clone()).or_default();
                    ee.0 += 1;
                    ee.1 += ms;
                }
                if !w.form.is_empty() {
                    let fe = form_stats.entry(w.form.clone()).or_default();
                    fe.0 += 1;
                    fe.1 += ms;
                }
                if recent_works.len() < 8 && recent_seen.insert(w.key.clone()) {
                    recent_works.push(json!({
                        "workKey": w.key, "title": w.title, "composer": w.composer,
                        "composerKey": w.composer_key, "era": w.era, "cover": w.cover, "playedAt": played_at,
                    }));
                }
            } else if !ev_comp.trim().is_empty() {
                let (era, _) = composer_era_years("", ev_comp);
                if !era.is_empty() {
                    total_plays += 1;
                    total_ms += ms;
                    let ee = era_stats.entry(era.clone()).or_default();
                    ee.0 += 1;
                    ee.1 += ms;
                    let form = classify_work_form(ev_title);
                    if !form.is_empty() {
                        let fe = form_stats.entry(form.to_string()).or_default();
                        fe.0 += 1;
                        fe.1 += ms;
                    }
                }
            }
        }

        let mut top_comps: Vec<(String, String, String, usize, i64)> = comp_stats
            .into_iter()
            .map(|(k, (n, e, p, m))| (k, n, e, p, m))
            .collect();
        top_comps.sort_by(|a, b| b.4.cmp(&a.4).then_with(|| b.3.cmp(&a.3)));
        let top_comps_json: Vec<Value> = top_comps
            .into_iter()
            .take(8)
            .map(|(k, n, e, p, m)| json!({"key": k, "name": n, "era": e, "plays": p, "minutes": (m / 60_000).max(1)}))
            .collect();

        let eras_json: Vec<Value> = era_order()
            .iter()
            .filter_map(|e| {
                era_stats.get(e).filter(|v| v.0 > 0).map(|(p, m)| {
                    json!({"name": e, "plays": p, "minutes": (m / 60_000).max(1)})
                })
            })
            .collect();

        let forms_json: Vec<Value> = form_order()
            .iter()
            .filter_map(|f| {
                form_stats.get(*f).filter(|v| v.0 > 0).map(|(p, m)| {
                    json!({"name": *f, "plays": p, "minutes": (m / 60_000).max(1)})
                })
            })
            .collect();

        // Always include collection distribution so even before play history builds up, insights are informative.
        let lib_eras: Vec<Value> = era_order()
            .iter()
            .map(|e| {
                let works_n = idx.works.iter().filter(|w| &w.era == e).count();
                let comps_n = idx.composers.iter().filter(|c| &c.era == e).count();
                json!({"name": e, "works": works_n, "composers": comps_n})
            })
            .filter(|v| v["works"].as_u64().unwrap_or(0) > 0)
            .collect();
        let lib_forms: Vec<Value> = form_order()
            .iter()
            .map(|f| json!({"name": *f, "works": idx.works.iter().filter(|w| w.form == *f).count()}))
            .filter(|v| v["works"].as_u64().unwrap_or(0) > 0)
            .collect();
        let lib_top_comps: Vec<Value> = idx
            .composers
            .iter()
            .take(8)
            .map(|c| json!({"key": c.key, "name": c.name, "era": c.era, "workCount": c.work_count, "trackCount": c.track_count}))
            .collect();

        json!({
            "totalPlays": total_plays,
            "totalMinutes": total_ms / 60_000,
            "distinctWorks": seen_works.len(),
            "topComposers": top_comps_json,
            "eras": eras_json,
            "forms": forms_json,
            "recentWorks": recent_works,
            "collection": {
                "works": idx.works.len(),
                "albums": idx.albums.len(),
                "composers": idx.composers.len(),
                "tracks": idx.track_count,
                "eras": lib_eras,
                "forms": lib_forms,
                "topComposers": lib_top_comps,
            }
        })
    }
}

// ------------------------------------------------------------------------------------------
// query_local
// ------------------------------------------------------------------------------------------

fn standard_hay(t: &MTrack) -> String {
    let raw = format!(
        "{} {} {} {} {} {} {} {} {} {} {} {} {} {} {} {} {} {} {}",
        t.title,
        t.artist,
        t.album,
        t.album_artist,
        t.genre,
        canonical_genre(&t.genre),
        t.country,
        t.year,
        decade_of_year(&t.year),
        t.composer,
        t.work,
        t.part,
        t.conductor,
        t.ensemble,
        t.disc_subtitle,
        t.label,
        labels::search_aliases(&t.title, &t.artist, &t.album, &t.album_artist),
        t.orig_names,
        t.orig_credit,
    );
    let norm = crate::text::search_norm(&raw);
    let compact: String = norm.chars().filter(|c| !c.is_whitespace()).collect();
    // Single-pass pinyin extraction across unique Han fields for fast startup & full recall
    let mut han_buf = String::new();
    for field in [&t.title, &t.artist, &t.album, &t.album_artist, &t.composer, &t.work, &t.orig_names] {
        if !field.is_empty() && has_han(field) {
            if !han_buf.is_empty() {
                han_buf.push(' ');
            }
            han_buf.push_str(field);
        }
    }
    if han_buf.is_empty() {
        format!("{norm} {compact}")
    } else {
        let py = pinyin_terms(&han_buf);
        if py.is_empty() {
            format!("{norm} {compact}")
        } else {
            format!("{norm} {compact} {py}")
        }
    }
}

#[derive(Default)]
pub struct LocalFocusExtra {
    pub versions: Option<Arc<versions::VersionView>>,
    pub favorite_ids: Option<Vec<i64>>,
    pub played_ids: Option<HashSet<i64>>,
    pub include_tag_entities: Option<HashSet<String>>,
    pub exclude_tag_entities: Option<HashSet<String>>,
    pub play_counts: Option<HashMap<i64, i64>>,
    pub zh_dict_pairs: Vec<(String, String)>,
    pub include_classical: bool,
}

pub fn query_local_entry(entry: &Entry, command: &Value) -> Value {
    query_local_entry_with_fts(entry, command, None, &LocalFocusExtra::default())
}

/// Normalize a caller-supplied `group` key when exact `in_group` finds 0 matches
/// (e.g. missing trailing `\0`, uppercase/Traditional characters, or legacy `album\0artist` keys).
fn normalize_group_key(group_key: &str, category: i64) -> Option<String> {
    if group_key.trim().is_empty() {
        return None;
    }
    let norm = if category == 5 {
        let stem = group_key.strip_suffix('\0').unwrap_or(group_key);
        format!("{}\0", canonical_genre(stem).to_lowercase())
    } else if category == 6 {
        if !group_key.contains('\0') {
            format!("{}\0", group_key.trim().to_lowercase())
        } else {
            group_key.to_lowercase()
        }
    } else if !group_key.contains('\0') {
        format!("{}\0", name_key(group_key))
    } else if let Some(stem) = group_key.strip_suffix('\0').filter(|s| !s.contains('\0')) {
        format!("{}\0", name_key(stem))
    } else if category == 1 {
        if let Some((head, _)) = group_key.split_once('\0') {
            if name_key(head) != "未知专辑" {
                format!("{}\0", name_key(head))
            } else {
                group_key.to_lowercase()
            }
        } else {
            group_key.to_lowercase()
        }
    } else {
        group_key.to_lowercase()
    };
    (norm != group_key).then_some(norm)
}

pub fn query_local_entry_with_fts<'a>(
    entry: &'a Entry,
    command: &Value,
    fts_candidates: Option<&HashSet<i64>>,
    extra: &LocalFocusExtra,
) -> Value {
    let playlist = util::clip(&util::s(command, "playlist"), 64);
    let query = util::clip(&to_simplified(&util::st(command, "query")).to_lowercase(), 160);
    let artist_filter = util::clip(&util::st(command, "artist"), 160);
    let genre_filter = util::clip(&util::st(command, "genre"), 120);
    let country_filter = {
        let c = util::s(command, "country");
        let c = if c.is_empty() { util::s(command, "region") } else { c };
        util::clip(c.trim(), 64)
    };
    let decade_filter = {
        let d = util::s(command, "decade");
        let d = if d.is_empty() { util::s(command, "year") } else { d };
        util::clip(d.trim(), 32)
    };
    let hi_res_filter = util::b(command, "hiRes");
    let include_facets = util::b(command, "includeFacets");
    let category = int_or(command.get("category"), 0);
    let group_key = util::s(command, "group");
    let sort = util::s(command, "sort");
    let offset = int_or(command.get("offset"), 0).clamp(0, 100_000) as usize;
    let limit = int_or(command.get("limit"), 50).clamp(1, 500) as usize;

    let ex_genre = util::clip(&util::st(command, "excludeGenre"), 120);
    let ex_country = util::clip(&util::st(command, "excludeCountry"), 64);
    let ex_artist = util::clip(&util::st(command, "excludeArtist"), 160);
    let ex_decade = util::clip(&util::st(command, "excludeDecade"), 32);
    let ex_hi_res = util::b(command, "excludeHiRes");
    let played_filter = util::st(command, "playedFilter").to_lowercase();

    let matches_entities = |t: &MTrack, set: &HashSet<String>| -> bool {
        if set.contains(&format!("track:{}", t.id)) {
            return true;
        }
        let alb_key = group_for(t, 1).0;
        set.contains(&format!("album:{alb_key}")) || set.contains(&alb_key)
    };

    let apply_filters = |mut list: Vec<&'a Arc<MTrack>>| -> Vec<&'a Arc<MTrack>> {
        if !artist_filter.is_empty() {
            let target = name_key(&artist_filter);
            let af_low = artist_filter.to_lowercase();
            let af_bq = crate::text::BroadQuery::parse(&artist_filter, &extra.zh_dict_pairs);
            let mut exact = Vec::new();
            let mut partial = Vec::new();
            for t in list {
                let mut matched_exact = false;
                let mut matched_partial = false;
                'cats: for cat in [3, 4] {
                    for (_, label, _) in groups_for(t, cat) {
                        let disp = labels::display_credit(&label);
                        if name_key(&label) == target || name_key(&disp) == target {
                            matched_exact = true;
                            break 'cats;
                        }
                        if label.to_lowercase().contains(&af_low) || disp.to_lowercase().contains(&af_low) {
                            matched_partial = true;
                        }
                    }
                }
                if !matched_exact && !matched_partial {
                    let credit_raw = format!("{} {} {} {} {}", t.artist, t.album_artist, t.orig_credit, t.composer, t.orig_names);
                    let credit_norm = crate::text::search_norm(&credit_raw);
                    let credit_cmp: String = credit_norm.chars().filter(|c| !c.is_whitespace()).collect();
                    if af_bq.matches_strict(&credit_norm, &credit_cmp) {
                        matched_partial = true;
                    }
                }
                if matched_exact {
                    exact.push(t);
                } else if matched_partial {
                    partial.push(t);
                }
            }
            list = if !exact.is_empty() { exact } else { partial };
        }
        if !genre_filter.is_empty() {
            if genre_filter == "__empty__" {
                list.retain(|t| t.genre.trim().is_empty());
            } else {
                let g = canonical_genre(&genre_filter).to_lowercase();
                let exact: Vec<_> = list.iter().filter(|t| canonical_genre(&t.genre).to_lowercase() == g).cloned().collect();
                list = if !exact.is_empty() { exact } else { list.into_iter().filter(|t| canonical_genre(&t.genre).to_lowercase().contains(&g)).collect() };
            }
        }
        if !country_filter.is_empty() {
            let c = country_filter.to_lowercase();
            let exact: Vec<_> = list.iter().filter(|t| t.country.trim().to_lowercase() == c).cloned().collect();
            list = if !exact.is_empty() { exact } else { list.into_iter().filter(|t| t.country.trim().to_lowercase().contains(&c)).collect() };
        }
        if !decade_filter.is_empty() {
            if decade_filter.ends_with('s') || decade_filter == "1960s及以前" {
                list.retain(|t| decade_of_year(&t.year) == decade_filter);
            } else {
                list.retain(|t| t.year.contains(&decade_filter));
            }
        }
        if hi_res_filter {
            list.retain(|t| is_hi_res(t));
        }
        // Roon Focus NOT (exclusion) filters
        if !ex_genre.is_empty() {
            if ex_genre == "__empty__" {
                list.retain(|t| !t.genre.trim().is_empty());
            } else {
                let g = canonical_genre(&ex_genre).to_lowercase();
                list.retain(|t| !canonical_genre(&t.genre).to_lowercase().contains(&g));
            }
        }
        if !ex_country.is_empty() {
            let c = ex_country.to_lowercase();
            list.retain(|t| !t.country.trim().to_lowercase().contains(&c));
        }
        if !ex_artist.is_empty() {
            let target = name_key(&ex_artist);
            let low = ex_artist.to_lowercase();
            list.retain(|t| {
                for cat in [3, 4] {
                    for (_, label, _) in groups_for(t, cat) {
                        let disp = labels::display_credit(&label);
                        if name_key(&label) == target || name_key(&disp) == target || label.to_lowercase().contains(&low) {
                            return false;
                        }
                    }
                }
                true
            });
        }
        if !ex_decade.is_empty() {
            if ex_decade.ends_with('s') || ex_decade == "1960s及以前" {
                list.retain(|t| decade_of_year(&t.year) != ex_decade);
            } else {
                list.retain(|t| !t.year.contains(&ex_decade));
            }
        }
        if ex_hi_res {
            list.retain(|t| !is_hi_res(t));
        }
        // Played / Unplayed Focus filter
        if let Some(played) = extra.played_ids.as_ref() {
            if played_filter == "unplayed" {
                list.retain(|t| !played.contains(&t.id));
            } else if played_filter == "played" {
                list.retain(|t| played.contains(&t.id));
            }
        }
        // User Tags include / exclude filter
        if let Some(inc) = extra.include_tag_entities.as_ref() {
            list.retain(|t| matches_entities(t, inc));
        }
        if let Some(exc) = extra.exclude_tag_entities.as_ref() {
            list.retain(|t| !matches_entities(t, exc));
        }
        list
    };

    let bq = crate::text::BroadQuery::parse(&query, &extra.zh_dict_pairs);
    let include_cls = extra.include_classical || util::b(command, "includeClassical");
    let is_grouped_cat = category == 1 || (3..=6).contains(&category);
    let has_group = is_grouped_cat && !group_key.is_empty();
    let norm_group = if has_group { normalize_group_key(&group_key, category) } else { None };
    let filter_group = |list: &[&'a Arc<MTrack>]| -> Vec<&'a Arc<MTrack>> {
        let exact: Vec<&'a Arc<MTrack>> = list.iter().copied().filter(|t| in_group(t, &group_key, category)).collect();
        if !exact.is_empty() {
            return exact;
        }
        if let Some(ref nk) = norm_group {
            return list.iter().copied().filter(|t| in_group(t, nk, category)).collect();
        }
        exact
    };

    let mut tracks: Vec<&'a Arc<MTrack>> = if !playlist.is_empty() {
        let personal = extra.favorite_ids.as_deref().filter(|_| playlist == crate::sources::LIKES);
        let ids = personal.or_else(|| entry.playlists.iter().find(|p| p.0 == playlist).map(|p| p.1.as_slice())).unwrap_or_default();
        let base: Vec<&'a Arc<MTrack>> = ids.iter().filter_map(|id| entry.track(*id)).collect();
        let matched = if bq.is_empty() {
            base
        } else {
            let strict: Vec<&'a Arc<MTrack>> = base
                .iter()
                .copied()
                .filter(|t| {
                    let hay = standard_hay(t);
                    bq.matches_strict(&hay, "")
                })
                .collect();
            if !strict.is_empty() {
                strict
            } else {
                let mut scored: Vec<(u32, &'a Arc<MTrack>)> = base
                    .into_iter()
                    .filter_map(|t| {
                        let hay = standard_hay(t);
                        let sc = bq.broad_score(&hay, "");
                        (sc > 0).then_some((sc, t))
                    })
                    .collect();
                scored.sort_by(|a, b| b.0.cmp(&a.0));
                scored.into_iter().take(80).map(|(_, t)| t).collect()
            }
        };
        let filtered = apply_filters(matched);
        if has_group { filter_group(&filtered) } else { filtered }
    } else if !bq.is_empty() {
        let _ = fts_candidates;
        // Tier 1: All-token + bilingual synonym + diacritic + pinyin strict match
        let mut matched: Vec<&'a Arc<MTrack>> = entry
            .tracks
            .iter()
            .zip(entry.search.iter())
            .filter(|(t, hay)| (include_cls || !is_classical(t)) && bq.matches_strict(hay, ""))
            .map(|(t, _)| t)
            .collect();
        // If searching yielded 0 hits in standard tracks, automatically also check classical tracks!
        if matched.is_empty() && !include_cls {
            matched = entry
                .tracks
                .iter()
                .zip(entry.search.iter())
                .filter(|(t, hay)| is_classical(t) && bq.matches_strict(hay, ""))
                .map(|(t, _)| t)
                .collect();
        }
        // Tier 2: Broadened partial-token & Chinese bigram scored fallback (never miss slightly different translations)
        if matched.is_empty() {
            let mut scored: Vec<(u32, &'a Arc<MTrack>)> = entry
                .tracks
                .iter()
                .zip(entry.search.iter())
                .filter_map(|(t, hay)| {
                    let sc = bq.broad_score(hay, "");
                    (sc > 0).then_some((sc, t))
                })
                .collect();
            scored.sort_by(|a, b| b.0.cmp(&a.0));
            matched = scored.into_iter().take(120).map(|(_, t)| t).collect();
        }
        let filtered = apply_filters(matched);
        let mut out = if has_group { filter_group(&filtered) } else { filtered };
        if out.is_empty() && !include_cls && (has_group || !artist_filter.is_empty()) {
            let mut cls_matched: Vec<&'a Arc<MTrack>> = entry
                .tracks
                .iter()
                .zip(entry.search.iter())
                .filter(|(t, hay)| is_classical(t) && bq.matches_strict(hay, ""))
                .map(|(t, _)| t)
                .collect();
            if cls_matched.is_empty() {
                let mut scored: Vec<(u32, &'a Arc<MTrack>)> = entry
                    .tracks
                    .iter()
                    .zip(entry.search.iter())
                    .filter(|(t, _)| is_classical(t))
                    .filter_map(|(t, hay)| {
                        let sc = bq.broad_score(hay, "");
                        (sc > 0).then_some((sc, t))
                    })
                    .collect();
                scored.sort_by(|a, b| b.0.cmp(&a.0));
                cls_matched = scored.into_iter().take(120).map(|(_, t)| t).collect();
            }
            let cls_filtered = apply_filters(cls_matched);
            out = if has_group { filter_group(&cls_filtered) } else { cls_filtered };
        }
        out
    } else if include_cls {
        let filtered = apply_filters(entry.tracks.iter().collect());
        if has_group { filter_group(&filtered) } else { filtered }
    } else {
        let std_filtered = apply_filters(entry.tracks.iter().filter(|t| !is_classical(t)).collect());
        if has_group {
            let exact_std: Vec<&'a Arc<MTrack>> = std_filtered.iter().copied().filter(|t| in_group(t, &group_key, category)).collect();
            if !exact_std.is_empty() {
                exact_std
            } else {
                // Opening a specific album/group that only lives in the classical library
                // (e.g. surfaced from search, quick-search, artist detail or home-discover)
                // falls back to classical tracks, matching Android's cachedPopularGroupMembers.
                let cls_filtered = apply_filters(entry.tracks.iter().filter(|t| is_classical(t)).collect());
                let exact_cls: Vec<&'a Arc<MTrack>> = cls_filtered.iter().copied().filter(|t| in_group(t, &group_key, category)).collect();
                if !exact_cls.is_empty() {
                    exact_cls
                } else if let Some(ref nk) = norm_group {
                    let norm_std: Vec<&'a Arc<MTrack>> = std_filtered.iter().copied().filter(|t| in_group(t, nk, category)).collect();
                    if !norm_std.is_empty() {
                        norm_std
                    } else {
                        cls_filtered.into_iter().filter(|t| in_group(t, nk, category)).collect()
                    }
                } else {
                    vec![]
                }
            }
        } else if std_filtered.is_empty() && (!artist_filter.is_empty() || extra.include_tag_entities.is_some()) {
            apply_filters(entry.tracks.iter().filter(|t| is_classical(t)).collect())
        } else {
            std_filtered
        }
    };

    if is_grouped_cat && group_key.is_empty() {
            let mut order: Vec<String> = Vec::new();
            let mut grouped: HashMap<String, (String, String, Vec<&Arc<MTrack>>)> = HashMap::new();
            for t in &tracks {
                for (key, label, detail) in groups_for(t, category) {
                    match grouped.get_mut(&key) {
                        Some(b) => b.2.push(t),
                        None => {
                            order.push(key.clone());
                            grouped.insert(key, (label, detail, vec![*t]));
                        }
                    }
                }
            }
            let display_of = |label: &str, detail: &str, members: &[&Arc<MTrack>]| -> (String, String) {
                if category == 1 {
                    let m: Vec<&MTrack> = members.iter().map(|a| a.as_ref()).collect();
                    let raw_artist = to_simplified(&album_display_artist(&m, detail));
                    (labels::display_album(&to_simplified(label), &raw_artist), labels::display_credit(&raw_artist))
                } else {
                    (labels::display_credit(&to_simplified(label)), detail.to_string())
                }
            };

            let alpha_filter = util::st(command, "alpha").to_uppercase();
            let mut alpha_set: HashSet<char> = HashSet::new();
            struct GroupMeta<'a> {
                key: &'a String,
                title: String,
                eff_detail: String,
                alpha: char,
                added_pos: usize,
                year_num: i64,
                plays: i64,
                hires_score: i64,
                track_count: usize,
                rel_score: u32,
            }
            let mut metas: Vec<GroupMeta<'_>> = Vec::with_capacity(order.len());
            for (idx, key) in order.iter().enumerate() {
                let (l, d, members) = &grouped[key];
                let (title, eff_detail) = display_of(l, d, members);
                let alpha = alpha_bucket(&title);
                alpha_set.insert(alpha);
                if !alpha_filter.is_empty() {
                    let want = alpha_filter.chars().next().unwrap_or('#');
                    if alpha != want {
                        continue;
                    }
                }
                let rel_score = if bq.is_empty() {
                    0
                } else {
                    let mut own_raw = format!("{title} {l}");
                    for m in members.iter().take(6) {
                        if !m.orig_names.is_empty() {
                            own_raw.push(' ');
                            own_raw.push_str(&m.orig_names);
                        }
                        if (category == 3 || category == 4) && !m.orig_credit.is_empty() {
                            own_raw.push(' ');
                            own_raw.push_str(&m.orig_credit);
                        }
                    }
                    let py = pinyin_terms(&title);
                    if !py.is_empty() {
                        own_raw.push(' ');
                        own_raw.push_str(&py);
                    }
                    let own_n = crate::text::search_norm(&own_raw);
                    let own_c: String = own_n.chars().filter(|ch| !ch.is_whitespace()).collect();
                    let mut sc = if bq.matches_strict(&own_n, &own_c) {
                        300 + bq.broad_score(&own_n, &own_c)
                    } else {
                        bq.broad_score(&own_n, &own_c) * 2
                    };
                    if category == 1 && !eff_detail.is_empty() {
                        let dn = crate::text::search_norm(&format!("{eff_detail} {}", pinyin_terms(&eff_detail)));
                        let dc: String = dn.chars().filter(|ch| !ch.is_whitespace()).collect();
                        if bq.matches_strict(&dn, &dc) {
                            sc += 120;
                        } else {
                            sc += bq.broad_score(&dn, &dc);
                        }
                    }
                    sc
                };
                let year_num = members
                    .iter()
                    .filter_map(|m| m.year.trim().get(0..4).and_then(|y| y.parse::<i64>().ok()))
                    .max()
                    .unwrap_or(0);
                let plays = extra
                    .play_counts
                    .as_ref()
                    .map(|pc| members.iter().map(|m| pc.get(&m.id).copied().unwrap_or(0)).sum())
                    .unwrap_or(0);
                let hires_score = members
                    .iter()
                    .map(|m| {
                        let dsd = m.audio_format.to_uppercase().contains("DSD") || m.sample_rate >= 2_822_400;
                        (if dsd { 10_000_000 } else { 0 }) + m.sample_rate + m.bit_depth * 1000
                    })
                    .max()
                    .unwrap_or(0);
                metas.push(GroupMeta {
                    key,
                    title,
                    eff_detail,
                    alpha,
                    added_pos: idx,
                    year_num,
                    plays,
                    hires_score,
                    track_count: members.len(),
                    rel_score,
                });
            }

            // In Artist views with a search query, drop incidental co-artists on duet/compilation tracks
            // whenever at least one artist directly matches the query.
            if !bq.is_empty() && (category == 3 || category == 4) && metas.iter().any(|m| m.rel_score > 0) {
                metas.retain(|m| m.rel_score > 0);
            }

            match sort.as_str() {
                "added" => metas.sort_by(|a, b| b.added_pos.cmp(&a.added_pos)),
                "year_desc" => metas.sort_by(|a, b| b.year_num.cmp(&a.year_num).then_with(|| sort_key_pinyin(&a.title).cmp(&sort_key_pinyin(&b.title)))),
                "year_asc" => metas.sort_by(|a, b| {
                    let ay = if a.year_num == 0 { 9999 } else { a.year_num };
                    let by = if b.year_num == 0 { 9999 } else { b.year_num };
                    ay.cmp(&by).then_with(|| sort_key_pinyin(&a.title).cmp(&sort_key_pinyin(&b.title)))
                }),
                "most_played" => metas.sort_by(|a, b| b.plays.cmp(&a.plays).then_with(|| sort_key_pinyin(&a.title).cmp(&sort_key_pinyin(&b.title)))),
                "hires" => metas.sort_by(|a, b| b.hires_score.cmp(&a.hires_score).then_with(|| sort_key_pinyin(&a.title).cmp(&sort_key_pinyin(&b.title)))),
                "tracks_desc" => metas.sort_by(|a, b| b.track_count.cmp(&a.track_count).then_with(|| sort_key_pinyin(&a.title).cmp(&sort_key_pinyin(&b.title)))),
                _ if !bq.is_empty() => metas.sort_by(|a, b| {
                    b.rel_score
                        .cmp(&a.rel_score)
                        .then_with(|| b.track_count.cmp(&a.track_count))
                        .then_with(|| sort_key_pinyin(&a.title).cmp(&sort_key_pinyin(&b.title)))
                }),
                _ => metas.sort_by_cached_key(|g| (sort_key_pinyin(&g.title), sort_key_pinyin(&g.eff_detail))),
            }

            let total = metas.len();
            let start = offset.min(total);
            let page = limit.clamp(1, 120);
            let end = (start + page).min(total);
            let mut result_groups = Vec::new();
            for gm in &metas[start..end] {
                let (_, _, members) = &grouped[gm.key];
                let mut item = Map::new();
                item.insert("id".into(), json!(gm.key));
                item.insert("title".into(), json!(gm.title));
                item.insert("detail".into(), json!(gm.eff_detail));
                item.insert("alpha".into(), json!(gm.alpha.to_string()));
                item.insert("count".into(), json!(members.len()));
                if members.iter().any(|m| is_classical(m)) {
                    item.insert("includeClassical".into(), json!(true));
                }
                if let Some(first) = members.first() {
                    item.insert("artwork_id".into(), json!(first.id));
                    item.insert("cover".into(), json!(format!("/artwork/m/{}.jpg", album_artwork_token(&entry.art_secret, first))));
                    let year = members.iter().map(|m| m.year.as_str()).find(|y| !y.is_empty()).unwrap_or("");
                    item.insert("year".into(), json!(year));
                    if let Some(badge) = members.iter().map(|m| m.audio_badge.as_str()).find(|b| !b.is_empty()) {
                        item.insert("audioBadge".into(), json!(badge));
                    }
                    if category == 1 {
                        let m: Vec<&MTrack> = members.iter().map(|a| a.as_ref()).collect();
                        let g = album_dominant_field(&m, |t| &t.genre);
                        if !g.is_empty() {
                            item.insert("genre".into(), json!(g));
                        }
                        let c = album_dominant_field(&m, |t| &t.country);
                        if !c.is_empty() {
                            item.insert("country".into(), json!(c));
                        }
                    }
                }
                result_groups.push(Value::Object(item));
            }
            let mut available_alphas: Vec<String> = alpha_set.into_iter().map(|c| c.to_string()).collect();
            available_alphas.sort_by(|a, b| {
                let ra = if a == "#" { "~" } else { a.as_str() };
                let rb = if b == "#" { "~" } else { b.as_str() };
                ra.cmp(rb)
            });
            let mut resp = Map::new();
            resp.insert("groups".into(), Value::Array(result_groups));
            resp.insert("next".into(), if end < total { json!(end) } else { json!(-1) });
            resp.insert("total".into(), json!(total));
            resp.insert("availableAlphas".into(), json!(available_alphas));
            resp.insert("playlists".into(), json!(entry.playlist_names()));
            if offset == 0 || include_facets {
                resp.insert("facets".into(), entry.facets.clone());
            }
            return Value::Object(resp);
    }

    let version_search = if category == 0 && !bq.is_empty() && group_key.is_empty() && playlist.is_empty() {
        extra.versions.as_ref()
    } else { None };
    if let Some(view) = version_search {
        view.rank(&mut tracks, &query, &bq, util::b(command, "groupVersions"), sort.is_empty() || sort == "added");
    }
    if !sort.is_empty() && sort != "added" {
        match sort.as_str() {
            "artist" => tracks.sort_by_cached_key(|t| (sort_key_pinyin(&t.artist), sort_key_pinyin(&t.title))),
            "album" => tracks.sort_by_cached_key(|t| (sort_key_pinyin(&t.album), sort_key_pinyin(&t.title))),
            "most_played" => {
                let pc = extra.play_counts.as_ref();
                tracks.sort_by(|a, b| {
                    let ca = pc.and_then(|m| m.get(&a.id)).copied().unwrap_or(0);
                    let cb = pc.and_then(|m| m.get(&b.id)).copied().unwrap_or(0);
                    cb.cmp(&ca).then_with(|| sort_key_pinyin(&a.title).cmp(&sort_key_pinyin(&b.title)))
                });
            }
            "hires" => tracks.sort_by(|a, b| {
                let sa = (if a.audio_format.to_uppercase().contains("DSD") || a.sample_rate >= 2_822_400 { 10_000_000 } else { 0 }) + a.sample_rate + a.bit_depth * 1000;
                let sb = (if b.audio_format.to_uppercase().contains("DSD") || b.sample_rate >= 2_822_400 { 10_000_000 } else { 0 }) + b.sample_rate + b.bit_depth * 1000;
                sb.cmp(&sa)
            }),
            _ => tracks.sort_by_cached_key(|t| sort_key_pinyin(&t.title)),
        }
    } else if version_search.is_none() && !bq.is_empty() && group_key.is_empty() && tracks.len() > 1 {
        // Rank direct song-title matches first, then artist/album matches, preserving relative order on ties.
        tracks.sort_by_cached_key(|t| {
            let tn = crate::text::search_norm(&t.title);
            let tc: String = tn.chars().filter(|c| !c.is_whitespace()).collect();
            let an = crate::text::search_norm(&format!("{} {} {} {}", t.artist, t.album_artist, t.orig_credit, t.composer));
            let ac: String = an.chars().filter(|c| !c.is_whitespace()).collect();
            let bn = crate::text::search_norm(&format!("{} {}", t.album, t.orig_names));
            let bc: String = bn.chars().filter(|c| !c.is_whitespace()).collect();
            let mut rank = 0u32;
            if bq.matches_strict(&tn, &tc) {
                rank += 400;
            } else {
                rank += bq.broad_score(&tn, &tc) * 2;
            }
            if bq.matches_strict(&an, &ac) {
                rank += 200;
            } else {
                rank += bq.broad_score(&an, &ac);
            }
            if bq.matches_strict(&bn, &bc) {
                rank += 120;
            } else {
                rank += bq.broad_score(&bn, &bc);
            }
            std::cmp::Reverse(rank)
        });
    } else if category == 1 && !group_key.is_empty() {
        tracks.sort_by_cached_key(|t| {
            (
                if t.disc_number > 0 { t.disc_number } else { 1 },
                if t.track_number > 0 { t.track_number } else { 1_000_000_000 },
                t.title.to_lowercase(),
            )
        });
    }

    let start = offset.min(tracks.len());
    let end = (start + limit).min(tracks.len());
    let mut resp = Map::new();
    resp.insert(
        "tracks".into(),
        Value::Array(tracks[start..end].iter().map(|t| Value::Object(to_remote_track(t, &entry.art_secret))).collect()),
    );
    resp.insert("next".into(), if end < tracks.len() { json!(end) } else { json!(-1) });
    resp.insert("total".into(), json!(tracks.len()));
    resp.insert("playlists".into(), json!(entry.playlist_names()));
    if (offset == 0 && group_key.is_empty()) || include_facets {
        resp.insert("facets".into(), entry.facets.clone());
    }
    Value::Object(resp)
}

// ------------------------------------------------------------------------------------------
// Classical index
// ------------------------------------------------------------------------------------------

/// The distinct pre-translation names of some tracks, for search text.
fn orig_names<'a>(tracks: impl Iterator<Item = &'a MTrack>) -> String {
    let mut seen = HashSet::new();
    tracks.filter(|t| !t.orig_names.is_empty() && seen.insert(t.orig_names.as_str())).map(|t| t.orig_names.as_str()).collect::<Vec<_>>().join(" ")
}

/// Deduplicate ghost copies and separate distinct recordings sharing an album title.
fn cluster_classical_releases(raw: &[Arc<MTrack>]) -> (Vec<Arc<MTrack>>, HashMap<i64, String>) {
    let mut base_order: Vec<String> = Vec::new();
    let mut by_base: HashMap<String, Vec<&Arc<MTrack>>> = HashMap::new();
    for t in raw {
        let mut bk = name_key(&t.album);
        if bk.is_empty() {
            bk = name_key(if !t.album_artist.is_empty() { &t.album_artist } else { &t.artist });
        }
        if !by_base.contains_key(&bk) {
            base_order.push(bk.clone());
        }
        by_base.entry(bk).or_default().push(t);
    }
    type Sig = (i64, i64, String);
    struct Cluster<'a> {
        tracks: Vec<&'a Arc<MTrack>>,
        pos: HashSet<(i64, i64)>,
        sigs: HashSet<Sig>,
        disc: Option<&'static str>,
        yr: String,
    }
    let d1 = |t: &MTrack| if t.disc_number != 0 { t.disc_number } else { 1 };
    let mut clean: Vec<Arc<MTrack>> = Vec::new();
    let mut release_key_by_id = HashMap::new();
    for bk in base_order {
        let tlist = &by_base[&bk];
        let mut sub_order: Vec<(String, String)> = Vec::new();
        let mut subs: HashMap<(String, String), Vec<&Arc<MTrack>>> = HashMap::new();
        for t in tlist {
            let sk = (name_key(&t.album_artist), t.year.trim().to_string());
            if !subs.contains_key(&sk) {
                sub_order.push(sk.clone());
            }
            subs.entry(sk).or_default().push(t);
        }
        let mut ordered: Vec<&(String, String)> = sub_order.iter().collect();
        ordered.sort_by(|a, b| subs[*b].len().cmp(&subs[*a].len()).then_with(|| a.0.cmp(&b.0)).then_with(|| a.1.cmp(&b.1)));
        let mut clusters: Vec<Cluster> = Vec::new();
        for sk in ordered {
            let yr = &sk.1;
            let mut uniq: Vec<&Arc<MTrack>> = Vec::new();
            let mut seen_dt: HashSet<Sig> = HashSet::new();
            for st in &subs[sk] {
                let sig = (d1(st), st.track_number, name_key(&st.title));
                if st.track_number > 0 && seen_dt.contains(&sig) {
                    continue;
                }
                seen_dt.insert(sig);
                uniq.push(st);
            }
            let pos: HashSet<(i64, i64)> = uniq.iter().filter(|s| s.track_number > 0).map(|s| (d1(s), s.track_number)).collect();
            // Guest soloists may change the album credit on just one movement.
            // Keep it with its identified recording even when another set has an open slot.
            let disc = uniq.first().and_then(|t| releases::known_id(t))
                .filter(|id| uniq.iter().all(|t| releases::known_id(t) == Some(*id)));
            let mut best: Option<(usize, (usize, i32))> = None;
            for (ci, cl) in clusters.iter().enumerate() {
                if disc.is_some() && cl.disc.is_some() && disc != cl.disc {
                    continue;
                }
                let overlap = pos.intersection(&cl.pos).count();
                if overlap >= 2 {
                    continue;
                }
                if overlap == 1 && !yr.is_empty() && !cl.yr.is_empty() && *yr != cl.yr {
                    continue;
                }
                let penalty = if yr.is_empty() || cl.yr.is_empty() || *yr == cl.yr { 0 } else { 1 };
                let score = (overlap, penalty);
                if best.map(|b| score < b.1).unwrap_or(true) {
                    best = Some((ci, score));
                }
            }
            match best {
                Some((ci, _)) => {
                    let cl = &mut clusters[ci];
                    cl.disc = cl.disc.or(disc);
                    for st in uniq {
                        let sig = (d1(st), st.track_number, name_key(&st.title));
                        if st.track_number > 0 && cl.sigs.contains(&sig) {
                            continue;
                        }
                        cl.sigs.insert(sig);
                        cl.tracks.push(st);
                        if st.track_number > 0 {
                            cl.pos.insert((d1(st), st.track_number));
                        }
                    }
                }
                None => {
                    let sigs = uniq.iter().map(|s| (d1(s), s.track_number, name_key(&s.title))).collect();
                    clusters.push(Cluster { tracks: uniq, pos, sigs, disc, yr: yr.clone() });
                }
            }
        }
        for (ci, cl) in clusters.iter().enumerate() {
            let rkey = if ci == 0 { bk.clone() } else { format!("{bk}::{}", ci + 1) };
            for st in &cl.tracks {
                release_key_by_id.insert(st.id, rkey.clone());
                clean.push((*st).clone());
            }
        }
    }
    let order_index: HashMap<i64, usize> = raw.iter().enumerate().map(|(i, t)| (t.id, i)).collect();
    clean.sort_by_key(|t| order_index.get(&t.id).copied().unwrap_or(0));
    (clean, release_key_by_id)
}

fn concise_album_performers(credits: &[Credit], fallback: &str) -> String {
    if credits.is_empty() {
        return fallback.to_string();
    }
    let rank = |r: &str| match r {
        "指挥" => 0,
        "乐团" => 1,
        "合唱团" => 2,
        "演奏家" => 3,
        _ => 9,
    };
    let mut ordered: Vec<&Credit> = credits.iter().collect();
    ordered.sort_by_key(|c| rank(&c.2));
    let mut names: Vec<String> = Vec::new();
    for (_, raw, _) in ordered {
        let disp = display_performer(raw).split(" · ").next().unwrap_or("").trim().to_string();
        if !disp.is_empty() && !names.contains(&disp) {
            names.push(disp);
        }
        if names.len() >= 3 {
            break;
        }
    }
    if names.is_empty() {
        return fallback.to_string();
    }
    let mut out = names.iter().take(2).cloned().collect::<Vec<_>>().join(" · ");
    if credits.len() > 2 {
        out.push_str(" 等");
    }
    out
}

pub fn is_hi_res(t: &MTrack) -> bool {
    if t.bit_depth >= 24 || t.sample_rate >= 88_200 {
        return true;
    }
    let fmt = t.audio_format.to_lowercase();
    if fmt == "dsf" || fmt == "dff" || fmt.contains("dsd") {
        return true;
    }
    let badge = t.audio_badge.to_lowercase();
    badge.contains("hi-res") || badge.contains("dsd") || badge.contains("24bit") || badge.contains("24-bit")
}

pub struct Perf {
    release_id: &'static str,
    pub recording_key: String,
    pub album: String,
    pub album_key: String,
    pub performer_line: String,
    pub edition_meta: String,
    pub label: String,
    pub year: String,
    pub audio_badge: String,
    pub hi_res: bool,
    pub cover: String,
    art_rank: i32,
    pub tracks: Vec<(Arc<MTrack>, String)>,
    pub duration: i64,
    pub credits: Vec<Credit>,
}

impl Perf {
    fn rehearsal(&self) -> bool {
        self.recording_key.ends_with("\0rehearsal")
    }

    fn detail_album_key(&self) -> String {
        if self.album_key.is_empty() { name_key(&self.album) } else { self.album_key.clone() }
    }
}

pub struct Work {
    pub key: String,
    pub title: String,
    source_titles: HashSet<String>,
    pub composer_key: String,
    pub composer: String,
    pub era: String,
    pub form: String,
    pub labels: HashSet<String>,
    pub hi_res: bool,
    pub cover: String,
    art_rank: i32,
    perf_order: Vec<String>,
    performances: HashMap<String, Perf>,
    pub performer_keys: HashSet<String>,
    pub perf_list: Vec<Perf>,
    pub movement_count: usize,
    pub version_count: usize,
    pub performer_line: String,
    pub search_hay: String,
}

impl Work {
    // Legacy preferences contain a release key. Use it only as a fallback:
    // boxed sets can include multiple recordings of one work on one release.
    pub(crate) fn preferred(&self, preferences: &HashMap<String, String>) -> Option<&Perf> {
        let key = preferences.get(&self.key)?;
        self.perf_list.iter().find(|p| p.recording_key == *key)
            .or_else(|| self.perf_list.iter().find(|p| p.album_key == *key))
    }
}

pub struct ComposerItem {
    pub key: String,
    pub name: String,
    pub era: String,
    pub years: String,
    pub forms: HashSet<String>,
    pub labels: HashSet<String>,
    pub hi_res: bool,
    pub cover: String,
    pub work_count: usize,
    pub track_count: usize,
}

pub struct PerformerItem {
    pub key: String,
    pub name: String,
    pub source_name: String,
    pub role: String,
    pub cover: String,
    pub work_count: usize,
    pub track_count: usize,
}

pub struct AlbumItem {
    release_id: &'static str,
    pub key: String,
    pub title: String,
    pub composer: String,
    pub composer_key: String,
    pub composer_keys: HashSet<String>,
    pub composer_pairs: Vec<(String, String)>,
    pub era: String,
    pub eras: HashSet<String>,
    pub forms: HashSet<String>,
    pub label: String,
    pub hi_res: bool,
    pub performer_keys: HashSet<String>,
    pub credits: Vec<Credit>,
    pub performer_line: String,
    pub year: String,
    pub audio_badge: String,
    pub cover: String,
    pub work_count: usize,
    pub track_count: usize,
    pub duration: i64,
    pub raw_tracks: Vec<(Arc<MTrack>, String, String, String)>,
    pub search_hay: String,
}

pub struct ClassicalIndex {
    pub art_secret: String,
    pub track_count: usize,
    pub works: Vec<Arc<Work>>,
    pub works_by_key: HashMap<String, Arc<Work>>,
    // Track id -> work, performance and movement positions in this immutable index.
    positions: HashMap<i64, (usize, usize, usize)>,
    pub composers: Vec<Arc<ComposerItem>>,
    pub composers_by_key: HashMap<String, Arc<ComposerItem>>,
    pub performers: Vec<Arc<PerformerItem>>,
    pub performers_by_key: HashMap<String, Arc<PerformerItem>>,
    pub albums: Vec<Arc<AlbumItem>>,
    pub albums_by_key: HashMap<String, Arc<AlbumItem>>,
}

fn track_order_key(t: &MTrack) -> (i64, i64, String) {
    (
        if t.disc_number > 0 { t.disc_number } else { 1 },
        if t.track_number > 0 { t.track_number } else { 1_000_000_000 },
        t.title.to_lowercase(),
    )
}

fn build_classical_index(entry: &Entry, art_status: &HashMap<String, i64>) -> ClassicalIndex {
    let art_secret = entry.art_secret.clone();
    let raw: Vec<Arc<MTrack>> = entry.tracks.iter().filter(|t| is_classical(t)).cloned().collect();
    let (classical, release_keys) = cluster_classical_releases(&raw);
    let discography = releases::index(&classical, &release_keys);
    let refs: Vec<&MTrack> = classical.iter().map(|t| t.as_ref()).collect();
    let mut hints = Hints::new();
    let identities = resolve_classical_identities(&refs, &mut hints);
    let edition_tokens = performance_tokens(&refs);

    struct ComposerB {
        name: String,
        cover: String,
        art_rank: i32,
        works: HashSet<String>,
        forms: HashSet<String>,
        labels: HashSet<String>,
        hi_res: bool,
        track_count: usize,
    }
    struct PerformerB {
        name: String,
        role: String,
        cover: String,
        art_rank: i32,
        works: HashSet<String>,
        track_count: usize,
    }
    struct AlbumB {
        title: String,
        composers: Vec<String>,
        composer_keys: Vec<String>,
        composer_pairs: Vec<(String, String)>,
        forms: HashSet<String>,
        label: String,
        hi_res: bool,
        performer_keys: HashSet<String>,
        performer_line: String,
        year: String,
        audio_badge: String,
        cover: String,
        art_rank: i32,
        works: HashSet<String>,
        tracks: Vec<(Arc<MTrack>, String, String, String)>,
        duration: i64,
    }
    let mut work_order: Vec<String> = Vec::new();
    let mut works_map: HashMap<String, Work> = HashMap::new();
    let mut composer_order: Vec<String> = Vec::new();
    let mut composers_map: HashMap<String, ComposerB> = HashMap::new();
    let mut performer_order: Vec<String> = Vec::new();
    let mut performers_map: HashMap<String, PerformerB> = HashMap::new();
    let mut album_order: Vec<String> = Vec::new();
    let mut albums_map: HashMap<String, AlbumB> = HashMap::new();

    for t in &classical {
        let ident = identities.get(&t.id);
        let (comp_key, comp_label) = match ident.and_then(|i| i.composer.clone()) {
            Some(c) => c,
            None => extract_composer(t, &hints),
        };
        let work_title = ident.map(|i| i.work.clone()).filter(|w| !w.is_empty()).unwrap_or_else(|| t.title.clone());
        let mov_label = ident.map(|i| i.movement.clone()).filter(|w| !w.is_empty()).unwrap_or_else(|| t.title.clone());
        let wkey = ident
            .map(|i| i.key.clone())
            .filter(|k| !k.is_empty())
            .unwrap_or_else(|| work_key(&comp_key, &work_title, "", 0, false));
        let release_key = release_keys.get(&t.id).cloned().filter(|k| !k.is_empty()).unwrap_or_else(|| {
            let k = name_key(&t.album);
            if k.is_empty() {
                name_key(if !t.album_artist.is_empty() { &t.album_artist } else { &t.artist })
            } else {
                k
            }
        });
        let disc = discography.get(release_key.as_str());
        let label = if t.label.trim().is_empty() {
            disc.map_or(&t.label, |r| &r.label)
        } else {
            &t.label
        };
        let mut album_key = release_key.clone();
        if let Some(ed) = edition_tokens.get(&t.id) {
            album_key = format!("{album_key}\0{ed}");
        }
        let tok = album_artwork_token(&art_secret, t);
        let st_code = art_status.get(&tok).copied().unwrap_or(0);
        let art_rank = if st_code == 1 { 2 } else if st_code == 0 { 1 } else { 0 };
        let cover = format!("/artwork/m/{tok}.jpg");
        let perfs = merge_performers(extract_performers(t, &comp_key), ident.and_then(|i| i.performers.as_ref()));
        let mut perf_line = performer_line(&perfs);
        if perf_line.is_empty() {
            perf_line = [&t.artist, &t.album_artist, &t.album].iter().find(|s| !s.is_empty()).map(|s| s.to_string()).unwrap_or_default();
        }

        if !works_map.contains_key(&wkey) {
            work_order.push(wkey.clone());
            works_map.insert(
                wkey.clone(),
                {
                    let display_title = catalogue::display_work(&comp_key, &work_title);
                    let w_form = {
                        let f = classify_work_form(&display_title);
                        if !f.is_empty() { f.to_string() } else { classify_work_form(&work_title).to_string() }
                    };
                    Work {
                        key: wkey.clone(),
                        title: display_title,
                        source_titles: HashSet::new(),
                        composer_key: comp_key.clone(),
                        composer: comp_label.clone(),
                        era: composer_era_years(&comp_key, &comp_label).0,
                        form: w_form,
                        labels: HashSet::new(),
                        hi_res: false,
                        cover: cover.clone(),
                        art_rank,
                        perf_order: vec![],
                        performances: HashMap::new(),
                        performer_keys: HashSet::new(),
                        perf_list: vec![],
                        movement_count: 0,
                        version_count: 0,
                        performer_line: String::new(),
                        search_hay: String::new(),
                    }
                },
            );
        }
        let w = works_map.get_mut(&wkey).unwrap();
        let trk_hi_res = is_hi_res(t);
        if trk_hi_res {
            w.hi_res = true;
        }
        if !label.is_empty() {
            w.labels.insert(label.clone());
        }
        w.source_titles.insert(work_title.clone());
        if art_rank > w.art_rank {
            w.cover = cover.clone();
            w.art_rank = art_rank;
        }
        if !w.performances.contains_key(&album_key) {
            w.perf_order.push(album_key.clone());
            let meta = [t.year.as_str(), label.as_str(), t.album.as_str(), t.audio_badge.as_str()]
                .iter()
                .filter(|x| !x.is_empty())
                .cloned()
                .collect::<Vec<_>>()
                .join(" · ");
            w.performances.insert(
                album_key.clone(),
                Perf {
                    release_id: disc.map_or("", |r| r.id.as_str()),
                    recording_key: album_key.clone(),
                    album: if t.album.is_empty() { "未知专辑".into() } else { t.album.clone() },
                    album_key: release_key.clone(),
                    performer_line: perf_line.clone(),
                    edition_meta: meta,
                    label: label.clone(),
                    year: t.year.clone(),
                    audio_badge: t.audio_badge.clone(),
                    hi_res: trk_hi_res,
                    cover: cover.clone(),
                    art_rank,
                    tracks: vec![],
                    duration: 0,
                    credits: vec![],
                },
            );
        } else {
            let pb = w.performances.get_mut(&album_key).unwrap();
            if art_rank > pb.art_rank {
                pb.cover = cover.clone();
                pb.art_rank = art_rank;
            }
            if pb.label.is_empty() && !label.is_empty() {
                pb.label = label.clone();
            }
            if pb.year.is_empty() && !t.year.is_empty() {
                pb.year = t.year.clone();
            }
            if pb.audio_badge.is_empty() && !t.audio_badge.is_empty() {
                pb.audio_badge = t.audio_badge.clone();
            }
            if trk_hi_res {
                pb.hi_res = true;
            }
        }
        let pb = w.performances.get_mut(&album_key).unwrap();
        let mut known: HashSet<String> = pb.credits.iter().map(|c| c.0.clone()).collect();
        for item in &perfs {
            if known.insert(item.0.clone()) {
                pb.credits.push(item.clone());
            }
        }
        pb.tracks.push((t.clone(), mov_label.clone()));
        pb.duration += t.duration;
        let pb_line = pb.performer_line.clone();
        for (pk, pname, prole) in &perfs {
            w.performer_keys.insert(pk.clone());
            if !performers_map.contains_key(pk) {
                performer_order.push(pk.clone());
                performers_map.insert(pk.clone(), PerformerB {
                    name: pname.clone(), role: prole.clone(), cover: cover.clone(), art_rank,
                    works: HashSet::new(), track_count: 0,
                });
            }
            let p = performers_map.get_mut(pk).unwrap();
            if art_rank > p.art_rank {
                p.cover = cover.clone();
                p.art_rank = art_rank;
            }
            p.works.insert(wkey.clone());
            p.track_count += 1;
        }
        let w_title = w.title.clone();
        let w_form = w.form.clone();

        if !composers_map.contains_key(&comp_key) {
            composer_order.push(comp_key.clone());
            composers_map.insert(
                comp_key.clone(),
                ComposerB {
                    name: comp_label.clone(),
                    cover: cover.clone(),
                    art_rank,
                    works: HashSet::new(),
                    forms: HashSet::new(),
                    labels: HashSet::new(),
                    hi_res: false,
                    track_count: 0,
                },
            );
        } else {
            let cb = composers_map.get_mut(&comp_key).unwrap();
            if art_rank > cb.art_rank {
                cb.cover = cover.clone();
                cb.art_rank = art_rank;
            }
        }
        let cb = composers_map.get_mut(&comp_key).unwrap();
        cb.works.insert(wkey.clone());
        if !w_form.is_empty() {
            cb.forms.insert(w_form.clone());
        }
        if !label.is_empty() {
            cb.labels.insert(label.clone());
        }
        if trk_hi_res {
            cb.hi_res = true;
        }
        cb.track_count += 1;

        if !albums_map.contains_key(&release_key) {
            album_order.push(release_key.clone());
            albums_map.insert(
                release_key.clone(),
                AlbumB {
                    title: if t.album.is_empty() { "未知专辑".into() } else { t.album.clone() },
                    composers: vec![],
                    composer_keys: vec![],
                    composer_pairs: vec![],
                    forms: HashSet::new(),
                    label: label.clone(),
                    hi_res: trk_hi_res,
                    performer_keys: HashSet::new(),
                    performer_line: perf_line.clone(),
                    year: t.year.clone(),
                    audio_badge: t.audio_badge.clone(),
                    cover: cover.clone(),
                    art_rank,
                    works: HashSet::new(),
                    tracks: vec![],
                    duration: 0,
                },
            );
        } else {
            let ab = albums_map.get_mut(&release_key).unwrap();
            if art_rank > ab.art_rank {
                ab.cover = cover.clone();
                ab.art_rank = art_rank;
            }
        }
        let ab = albums_map.get_mut(&release_key).unwrap();
        if ab.year.is_empty() && !t.year.is_empty() {
            ab.year = t.year.clone();
        }
        if ab.label.is_empty() && !label.is_empty() {
            ab.label = label.clone();
        }
        if !w_form.is_empty() {
            ab.forms.insert(w_form);
        }
        if trk_hi_res {
            ab.hi_res = true;
        }
        if ab.audio_badge.is_empty() && !t.audio_badge.is_empty() {
            ab.audio_badge = t.audio_badge.clone();
        }
        if !comp_label.is_empty() && !ab.composers.contains(&comp_label) {
            ab.composers.push(comp_label.clone());
        }
        if !comp_key.is_empty() && !ab.composer_keys.contains(&comp_key) {
            ab.composer_keys.push(comp_key.clone());
            ab.composer_pairs.push((comp_key.clone(), comp_label.clone()));
        }
        for (pk, _, _) in &perfs {
            ab.performer_keys.insert(pk.clone());
        }
        if !pb_line.is_empty() {
            ab.performer_line = pb_line;
        }
        ab.works.insert(wkey.clone());
        ab.tracks.push((t.clone(), mov_label, w_title, wkey.clone()));
        ab.duration += t.duration;
    }

    let mut credit_order: Vec<String> = Vec::new();
    let mut album_credits: HashMap<String, Vec<Credit>> = HashMap::new();
    for wk in &work_order {
        let w = works_map.get_mut(wk).unwrap();
        for pk in w.perf_order.clone() {
            let p = w.performances.get_mut(&pk).unwrap();
            let line = performer_line(&p.credits);
            if !line.is_empty() {
                p.performer_line = line;
            }
            let rel = if !p.album_key.is_empty() { p.album_key.clone() } else { pk.split('\0').next().unwrap_or("").to_string() };
            if !album_credits.contains_key(&rel) {
                credit_order.push(rel.clone());
            }
            let bucket = album_credits.entry(rel).or_default();
            let mut seen: HashSet<String> = bucket.iter().map(|c| c.0.clone()).collect();
            for item in &p.credits {
                if seen.insert(item.0.clone()) {
                    bucket.push(item.clone());
                }
            }
        }
    }
    for k in credit_order {
        if let Some(a) = albums_map.get_mut(&k) {
            let concise = concise_album_performers(&album_credits[&k], &a.performer_line);
            if !concise.is_empty() {
                a.performer_line = concise;
            }
        }
    }

    let mut works_list: Vec<Arc<Work>> = Vec::new();
    for wk in &work_order {
        let mut w = works_map.remove(wk).unwrap();
        let mut perf_list: Vec<Perf> = Vec::new();
        for pk in std::mem::take(&mut w.perf_order) {
            let mut p = w.performances.remove(&pk).unwrap();
            p.tracks.sort_by_cached_key(|(t, _)| track_order_key(t));
            if p.tracks.iter().any(|(t, _)| t.duration <= 0) {
                p.duration = 0; // A partial sum is not a comparable recording duration.
            }
            perf_list.push(p);
        }
        perf_list.sort_by(|a, b| {
            a.rehearsal().cmp(&b.rehearsal())
                .then_with(|| b.tracks.len().cmp(&a.tracks.len()))
                .then_with(|| b.art_rank.cmp(&a.art_rank))
                .then_with(|| a.album.to_lowercase().cmp(&b.album.to_lowercase()))
        });
        w.movement_count = perf_list.first().map(|p| p.tracks.len()).unwrap_or(0);
        w.version_count = perf_list.len();
        w.performer_line = perf_list.first().map(|p| p.performer_line.clone()).unwrap_or_default();
        let mut sources: Vec<&String> = w.source_titles.iter().collect();
        sources.sort();
        let sources = sources.into_iter().cloned().collect::<Vec<_>>().join(" ");
        let originals = perf_list.iter().flat_map(|p| p.credits.iter().map(|c| c.1.clone())).collect::<Vec<_>>().join(" ");
        let before = orig_names(perf_list.iter().flat_map(|p| p.tracks.iter().map(|(t, _)| t.as_ref())));
        w.search_hay = format!("{} {} {} {} {} {}", w.composer, w.title, sources, w.performer_line, originals, before).to_lowercase();
        w.perf_list = perf_list;
        works_list.push(Arc::new(w));
    }
    works_list.sort_by(|a, b| {
        b.version_count
            .cmp(&a.version_count)
            .then_with(|| b.movement_count.cmp(&a.movement_count))
            .then_with(|| a.title.to_lowercase().cmp(&b.title.to_lowercase()))
    });
    let works_by_key = works_list.iter().map(|w| (w.key.clone(), w.clone())).collect();

    let mut composers: Vec<Arc<ComposerItem>> = composer_order
        .iter()
        .map(|k| {
            let c = &composers_map[k];
            let (era, years) = composer_era_years(k, &c.name);
            Arc::new(ComposerItem {
                key: k.clone(),
                name: c.name.clone(),
                era,
                years,
                forms: c.forms.clone(),
                labels: c.labels.clone(),
                hi_res: c.hi_res,
                cover: c.cover.clone(),
                work_count: c.works.len(),
                track_count: c.track_count,
            })
        })
        .collect();
    composers.sort_by(|a, b| {
        b.track_count.cmp(&a.track_count).then_with(|| b.work_count.cmp(&a.work_count)).then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
    });
    let mut performers: Vec<Arc<PerformerItem>> = performer_order
        .iter()
        .map(|k| {
            let p = &performers_map[k];
            Arc::new(PerformerItem {
                key: k.clone(),
                name: display_performer(&p.name),
                source_name: p.name.clone(),
                role: p.role.clone(),
                cover: p.cover.clone(),
                work_count: p.works.len(),
                track_count: p.track_count,
            })
        })
        .collect();
    performers.sort_by(|a, b| {
        b.work_count.cmp(&a.work_count).then_with(|| b.track_count.cmp(&a.track_count)).then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
    });
    let mut albums: Vec<Arc<AlbumItem>> = Vec::new();
    for k in &album_order {
        let mut a = albums_map.remove(k).unwrap();
        a.tracks.sort_by_cached_key(|(t, _, _, _)| track_order_key(t));
        let mut comp_str = a.composers.iter().take(2).map(|c| c.split(" · ").next().unwrap_or("").to_string()).collect::<Vec<_>>().join(" / ");
        if a.composers.len() > 2 {
            comp_str.push_str(" 等");
        }
        let mut album_eras_ordered: Vec<String> = Vec::new();
        for (idx_c, ck) in a.composer_keys.iter().enumerate() {
            let cname = a.composers.get(idx_c).map(|s| s.as_str()).unwrap_or("");
            let (ce, _) = composer_era_years(ck, cname);
            if !ce.is_empty() && !album_eras_ordered.contains(&ce) {
                album_eras_ordered.push(ce);
            }
        }
        for cname in &a.composers {
            let (ce, _) = composer_era_years("", cname);
            if !ce.is_empty() && !album_eras_ordered.contains(&ce) {
                album_eras_ordered.push(ce);
            }
        }
        let primary_era = album_eras_ordered.first().cloned().unwrap_or_default();
        let album_eras_set: HashSet<String> = album_eras_ordered.into_iter().collect();
        let before = orig_names(a.tracks.iter().map(|(t, _, _, _)| t.as_ref()));
        let hay = format!("{} {} {} {} {} {}", a.title, a.composers.join(" "), a.performer_line, a.year, a.label, before).to_lowercase();
        let alb_creds = album_credits.remove(k).unwrap_or_default();
        albums.push(Arc::new(AlbumItem {
            release_id: discography.get(k.as_str()).map_or("", |r| r.id.as_str()),
            key: k.clone(),
            title: a.title,
            composer: comp_str,
            composer_key: a.composer_keys.first().cloned().unwrap_or_default(),
            composer_keys: a.composer_keys.into_iter().collect(),
            composer_pairs: a.composer_pairs,
            era: primary_era,
            eras: album_eras_set,
            forms: a.forms,
            label: a.label,
            hi_res: a.hi_res,
            performer_keys: a.performer_keys,
            credits: alb_creds,
            performer_line: a.performer_line,
            year: a.year,
            audio_badge: a.audio_badge,
            cover: a.cover,
            work_count: a.works.len(),
            track_count: a.tracks.len(),
            duration: a.duration,
            raw_tracks: a.tracks,
            search_hay: hay,
        }));
    }
    albums.sort_by(|a, b| {
        a.title.to_lowercase().cmp(&b.title.to_lowercase()).then_with(|| a.year.cmp(&b.year)).then_with(|| b.track_count.cmp(&a.track_count))
    });
    let mut positions = HashMap::with_capacity(classical.len());
    for (wi, work) in works_list.iter().enumerate() {
        for (pi, perf) in work.perf_list.iter().enumerate() {
            for (mi, (track, _)) in perf.tracks.iter().enumerate() {
                positions.insert(track.id, (wi, pi, mi));
            }
        }
    }
    ClassicalIndex {
        positions,
        art_secret,
        track_count: classical.len(),
        works_by_key,
        works: works_list,
        composers_by_key: composers.iter().map(|c| (c.key.clone(), c.clone())).collect(),
        composers,
        performers_by_key: performers.iter().map(|p| (p.key.clone(), p.clone())).collect(),
        performers,
        albums_by_key: albums.iter().map(|a| (a.key.clone(), a.clone())).collect(),
        albums,
    }
}

fn fmt_track(t: &MTrack, mov: &str, art_secret: &str, work_title: &str, w_key: &str) -> Value {
    let mut rt = to_remote_track(t, art_secret);
    rt.insert("movementLabel".into(), json!(catalogue::display_movement(mov)));
    if !work_title.is_empty() {
        rt.insert("workTitle".into(), json!(work_title));
    }
    if !w_key.is_empty() {
        rt.insert("workKey".into(), json!(w_key));
    }
    Value::Object(rt)
}

fn fmt_credit((key, name, role): &Credit) -> Value {
    json!({"key": key, "name": display_performer(name), "role": role})
}

fn performer_recording(w: &Work, p: &Perf) -> Option<Value> {
    let (first, _) = p.tracks.first()?;
    Some(json!({
        "workKey": w.key, "title": w.title, "composer": w.composer, "composerKey": w.composer_key,
        "versionCount": w.version_count, "recordingKey": p.recording_key,
        "albumKey": p.detail_album_key(), "album": p.album, "cover": p.cover,
        "year": p.year, "label": p.label, "releaseId": p.release_id, "duration": p.duration, "movementCount": p.tracks.len(),
        "performerLine": p.performer_line, "rehearsal": p.rehearsal(), "firstTrackId": first.id.to_string(),
        "credits": p.credits.iter().map(fmt_credit).collect::<Vec<_>>(),
    }))
}

pub fn query_classical_index(
    _entry: &Entry,
    idx: &ClassicalIndex,
    command: &Value,
    zh_dict_pairs: &[(String, String)],
) -> Value {
    let art = &idx.art_secret;
    let work_key_q = util::s(command, "workKey");
    let album_key = util::s(command, "albumKey");
    // The shared portrait and guide use the Android key. Keep existing library keys intact.
    let composer_key = match util::s(command, "composerKey").as_str() {
        "saint_saens" => "saint-saens".to_owned(),
        key => key.to_owned(),
    };
    let performer_key = util::s(command, "performerKey");
    let era_q = util::st(command, "era");
    let form_q = util::st(command, "form");
    let label_q = util::st(command, "label");
    let hi_res_q = util::b(command, "hiRes");
    let multi_only_q = util::b(command, "multiOnly");
    let tab = util::s(command, "tab");
    let query = util::clip(&util::st(command, "query").to_lowercase(), 160);
    let preferred_map: HashMap<String, String> = command
        .get("_preferred")
        .and_then(Value::as_object)
        .map(|m| m.iter().filter_map(|(k, v)| v.as_str().map(|s| (k.clone(), s.to_string()))).collect())
        .unwrap_or_default();
    let notes_map: &Map<String, Value> = command
        .get("_notes")
        .and_then(Value::as_object)
        .unwrap_or_else(|| {
            static EMPTY: std::sync::LazyLock<Map<String, Value>> = std::sync::LazyLock::new(Map::new);
            &EMPTY
        });

    let fmt_credits = |creds: &[Credit]| -> Vec<Value> {
        creds
            .iter()
            .take(12)
            .map(fmt_credit)
            .collect()
    };

    if !album_key.is_empty() {
        let a = idx.albums_by_key.get(&album_key).or_else(|| idx.albums_by_key.get(&name_key(&album_key)));
        let Some(a) = a else { return json!({"key": album_key, "title": "未找到专辑", "tracks": []}) };
        return json!({
            "key": a.key, "title": a.title, "composer": a.composer, "composerKey": a.composer_key,
            "composers": a.composer_pairs.iter().map(|(ck, cn)| json!({"key": ck, "name": cn.split(" · ").next().unwrap_or(cn)})).collect::<Vec<_>>(),
            "credits": fmt_credits(&a.credits),
            "era": a.era, "label": a.label, "releaseId": a.release_id, "hiRes": a.hi_res,
            "performerLine": a.performer_line, "year": a.year, "audioBadge": a.audio_badge, "cover": a.cover,
            "workCount": a.work_count, "duration": a.duration,
            "tracks": a.raw_tracks.iter().map(|(t, ml, wt, wk)| fmt_track(t, ml, art, wt, wk)).collect::<Vec<_>>(),
        });
    }
    let fmt_related_work = |rw: &Work| -> Value {
        json!({
            "key": rw.key,
            "title": rw.title,
            "composer": rw.composer,
            "composerKey": rw.composer_key,
            "era": rw.era,
            "form": rw.form,
            "versionCount": rw.version_count,
            "hiRes": rw.hi_res,
            "audioBadge": rw.perf_list.first().map(|p| p.audio_badge.as_str()).unwrap_or(""),
            "cover": rw.cover,
            "performerLine": rw.perf_list.first().map(|p| p.performer_line.as_str()).unwrap_or(""),
        })
    };
    let build_related = |w: &Work, ordered: &[&Perf]| -> Value {
        // 1. Other works by the same composer
        let mut same_comp: Vec<&Arc<Work>> = idx
            .works
            .iter()
            .filter(|ow| ow.key != w.key && !w.composer_key.is_empty() && ow.composer_key == w.composer_key)
            .collect();
        same_comp.sort_by(|a, b| {
            (b.version_count > 1)
                .cmp(&(a.version_count > 1))
                .then_with(|| b.hi_res.cmp(&a.hi_res))
                .then_with(|| b.version_count.cmp(&a.version_count))
                .then_with(|| b.movement_count.cmp(&a.movement_count))
        });
        let same_comp_out: Vec<Value> = same_comp.into_iter().take(6).map(|ow| fmt_related_work(ow)).collect();

        // 2. Other works by the lead conductor or soloist of the primary/preferred recording
        // Credit is (key, name, role)
        let lead_credit = ordered
            .first()
            .and_then(|p| {
                p.credits
                    .iter()
                    .find(|(_, _, role)| role == "指挥")
                    .or_else(|| p.credits.iter().find(|(_, _, role)| role == "演奏家" || role == "独奏"))
                    .or_else(|| p.credits.first())
            });
        let same_perf_out = if let Some((cr_key, cr_name, cr_role)) = lead_credit {
            let mut sp: Vec<&Arc<Work>> = idx
                .works
                .iter()
                .filter(|ow| ow.key != w.key && ow.performer_keys.contains(cr_key))
                .collect();
            sp.sort_by(|a, b| {
                (b.composer_key == w.composer_key)
                    .cmp(&(a.composer_key == w.composer_key))
                    .then_with(|| b.hi_res.cmp(&a.hi_res))
                    .then_with(|| b.version_count.cmp(&a.version_count))
            });
            let list: Vec<Value> = sp.into_iter().take(6).map(|ow| fmt_related_work(ow)).collect();
            if list.is_empty() {
                Value::Null
            } else {
                json!({
                    "performerKey": cr_key,
                    "performerName": display_performer(cr_name),
                    "performerRole": cr_role,
                    "works": list,
                })
            }
        } else {
            Value::Null
        };

        // 3. Same label or same era+form by a different composer
        let lead_label = ordered
            .first()
            .map(|p| p.label.as_str())
            .filter(|l| !l.is_empty())
            .unwrap_or("");
        let mut peer: Vec<&Arc<Work>> = idx
            .works
            .iter()
            .filter(|ow| {
                if ow.key == w.key || ow.composer_key == w.composer_key {
                    return false;
                }
                if !lead_label.is_empty() && ow.labels.iter().any(|l| l == lead_label) {
                    return true;
                }
                !w.era.is_empty() && ow.era == w.era && (!w.form.is_empty() && ow.form == w.form)
            })
            .collect();
        peer.sort_by(|a, b| {
            let a_lbl = !lead_label.is_empty() && a.labels.iter().any(|l| l == lead_label);
            let b_lbl = !lead_label.is_empty() && b.labels.iter().any(|l| l == lead_label);
            b_lbl
                .cmp(&a_lbl)
                .then_with(|| b.hi_res.cmp(&a.hi_res))
                .then_with(|| b.version_count.cmp(&a.version_count))
        });
        let peer_out: Vec<Value> = peer.into_iter().take(6).map(|ow| fmt_related_work(ow)).collect();
        let peer_title = if !lead_label.is_empty() {
            format!("{lead_label} 厂牌与同期推荐")
        } else if !w.era.is_empty() && !w.form.is_empty() {
            format!("同为{} · {}", w.era, w.form)
        } else {
            "馆藏同期延伸".to_string()
        };

        json!({
            "sameComposer": same_comp_out,
            "samePerformer": same_perf_out,
            "samePeerTitle": peer_title,
            "samePeer": peer_out,
        })
    };

    // Render each requested work from the same immutable catalogue and preference snapshot.
    let work_detail = |w: &Work| {
        let preferred = w.preferred(&preferred_map);
        let pref_alb = preferred.map(|p| p.album_key.as_str()).unwrap_or("");
        let is_preferred = |p: &Perf| preferred.is_some_and(|pref| p.recording_key == pref.recording_key);
        let mut ordered: Vec<&Perf> = w.perf_list.iter().collect();
        ordered.sort_by_key(|p| !is_preferred(p));
        json!({
            "key": w.key, "title": w.title, "composer": w.composer, "composerKey": w.composer_key,
            "era": w.era, "form": w.form, "preferredAlbumKey": pref_alb,
            "streamingQuery": classical_streaming_query(&w.composer_key, &w.composer, &w.title),
            "performances": ordered.iter().map(|p| {
                let note_obj = notes_map.get(&format!("{}\0{}", w.key, p.recording_key));
                let user_note = note_obj.and_then(|v| v.get("note")).and_then(Value::as_str).unwrap_or("");
                let user_rating = note_obj.and_then(|v| v.get("rating")).and_then(Value::as_i64).unwrap_or(0);
                json!({
                    "album": p.album,
                    "albumKey": p.detail_album_key(),
                    "preferred": is_preferred(p), "recordingKey": p.recording_key, "rehearsal": p.rehearsal(),
                    "performerLine": p.performer_line, "editionMeta": p.edition_meta, "label": p.label, "releaseId": p.release_id,
                    "year": p.year, "audioBadge": p.audio_badge, "hiRes": p.hi_res,
                    "credits": fmt_credits(&p.credits),
                    "duration": p.duration, "cover": p.cover,
                    "userNote": user_note, "userRating": user_rating,
                    "tracks": p.tracks.iter().map(|(t, ml)| fmt_track(t, ml, art, &w.title, &w.key)).collect::<Vec<_>>(),
                })
            }).collect::<Vec<_>>(),
            "related": build_related(w, &ordered),
        })
    };
    if !work_key_q.is_empty() {
        let Some(w) = idx.works_by_key.get(&work_key_q) else {
            return json!({"key": work_key_q, "title": "未找到作品", "composer": "", "performances": []});
        };
        return work_detail(w);
    }
    if let Some(request) = command.get("workKeys") {
        let mut out = json!({"workDetails": []});
        let Some(keys) = request.as_array().filter(|v| (1..=16).contains(&v.len())) else { return out };
        let mut ordered = Vec::with_capacity(keys.len());
        for raw in keys {
            let Some(key) = raw.as_str() else { return out };
            let key = key.trim();
            // Match the Android remote's single-work key limit (UTF-16 units).
            if key.is_empty() || key.encode_utf16().count() > 1024 {
                return out;
            }
            if !ordered.contains(&key) {
                ordered.push(key);
            }
        }
        out["workDetails"] = Value::Array(
            ordered.into_iter().filter_map(|key| idx.works_by_key.get(key)).map(|w| work_detail(w)).collect()
        );
        return out;
    }
    let mut works: Vec<&Arc<Work>> = idx.works.iter().collect();
    let mut composers: Vec<&Arc<ComposerItem>> = idx.composers.iter().collect();
    let mut performers: Vec<&Arc<PerformerItem>> = idx.performers.iter().collect();
    let mut albums: Vec<&Arc<AlbumItem>> = idx.albums.iter().collect();
    let mut filter_title = String::new();
    let mut composer_profile = Value::Null;
    let mut performer_profile = Value::Null;
    if !composer_key.is_empty() {
        works.retain(|w| w.composer_key == composer_key);
        albums.retain(|a| a.composer_keys.contains(&composer_key));
        if let Some(c) = idx.composers_by_key.get(&composer_key) {
            filter_title = c.name.clone();
            let mut perf_counts: HashMap<String, usize> = HashMap::new();
            let mut form_counts_c: HashMap<String, usize> = HashMap::new();
            let mut label_counts_c: HashMap<String, usize> = HashMap::new();
            let mut multi_cnt = 0usize;
            let mut hires_cnt = 0usize;
            for w in &works {
                if w.version_count > 1 { multi_cnt += 1; }
                if w.hi_res { hires_cnt += 1; }
                if !w.form.is_empty() { *form_counts_c.entry(w.form.clone()).or_default() += 1; }
                for pk in &w.performer_keys { *perf_counts.entry(pk.clone()).or_default() += 1; }
                for lb in &w.labels { *label_counts_c.entry(lb.clone()).or_default() += 1; }
            }
            let mut top_perfs: Vec<(String, usize)> = perf_counts.into_iter().collect();
            top_perfs.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
            let top_perfs_json: Vec<Value> = top_perfs
                .into_iter()
                .filter_map(|(pk, cnt)| {
                    idx.performers_by_key.get(&pk).map(|p| json!({
                        "key": p.key, "name": p.name, "role": p.role, "workCount": cnt
                    }))
                })
                .take(10)
                .collect();
            let forms_json: Vec<Value> = form_order()
                .iter()
                .filter_map(|f| form_counts_c.get(*f).filter(|n| **n > 0).map(|n| json!({"name": *f, "count": *n})))
                .collect();
            let mut top_lbs: Vec<(String, usize)> = label_counts_c.into_iter().filter(|(k, v)| !k.is_empty() && *v > 0).collect();
            top_lbs.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
            let labels_json: Vec<Value> = top_lbs.into_iter().take(8).map(|(name, count)| json!({"name": name, "count": count})).collect();
            composer_profile = json!({
                "key": c.key, "name": c.name, "era": c.era, "years": c.years, "cover": c.cover,
                "streamingQuery": classical_streaming_query(&c.key, &c.name, ""),
                "workCount": works.len(), "trackCount": c.track_count, "albumCount": albums.len(),
                "multiVersionCount": multi_cnt, "hiResCount": hires_cnt,
                "topPerformers": top_perfs_json, "forms": forms_json, "labels": labels_json,
            });
        } else {
            filter_title = composer_key.clone();
        }
    } else if !performer_key.is_empty() {
        works.retain(|w| w.performer_keys.contains(&performer_key));
        albums.retain(|a| a.performer_keys.contains(&performer_key));
        if let Some(p) = idx.performers_by_key.get(&performer_key) {
            filter_title = p.name.clone();
            let mut comp_counts: HashMap<String, usize> = HashMap::new();
            let mut label_counts_p: HashMap<String, usize> = HashMap::new();
            let mut recordings = (command["includeRecordings"] == true).then(Vec::new);
            for w in &works {
                if !w.composer_key.is_empty() { *comp_counts.entry(w.composer_key.clone()).or_default() += 1; }
                // Other recordings of this work may have entirely different artists and labels.
                let mut labels = HashSet::new();
                for perf in &w.perf_list {
                    if !perf.credits.iter().any(|c| c.0 == performer_key) { continue; }
                    if !perf.label.is_empty() && labels.insert(&perf.label) {
                        *label_counts_p.entry(perf.label.clone()).or_default() += 1;
                    }
                    if let Some(list) = &mut recordings {
                        list.extend(performer_recording(w, perf));
                    }
                }
            }
            let mut top_comps: Vec<(String, usize)> = comp_counts.into_iter().collect();
            top_comps.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
            let top_comps_json: Vec<Value> = top_comps
                .into_iter()
                .filter_map(|(ck, cnt)| {
                    idx.composers_by_key.get(&ck).map(|c| json!({
                        "key": c.key, "name": c.name, "era": c.era, "workCount": cnt
                    }))
                })
                .take(10)
                .collect();
            let mut top_lbs: Vec<(String, usize)> = label_counts_p.into_iter().filter(|(k, v)| !k.is_empty() && *v > 0).collect();
            top_lbs.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
            let labels_json: Vec<Value> = top_lbs.into_iter().take(8).map(|(name, count)| json!({"name": name, "count": count})).collect();
            performer_profile = json!({
                "key": p.key, "name": p.name, "role": p.role, "cover": p.cover,
                "workCount": works.len(), "albumCount": albums.len(), "trackCount": p.track_count,
                "topComposers": top_comps_json, "labels": labels_json,
            });
            if let Some(recordings) = recordings {
                performer_profile["recordings"] = Value::Array(recordings);
            }
        } else {
            filter_title = performer_key.clone();
        }
    }
    if !query.is_empty() {
        let cbq = crate::text::BroadQuery::parse(&query, zh_dict_pairs);
        let hay_match = |raw: &str| -> bool {
            let n = crate::text::search_norm(raw);
            let c: String = n.chars().filter(|ch| !ch.is_whitespace()).collect();
            cbq.matches_strict(&n, &c)
        };
        let hay_broad = |raw: &str| -> u32 {
            let n = crate::text::search_norm(raw);
            let c: String = n.chars().filter(|ch| !ch.is_whitespace()).collect();
            cbq.broad_score(&n, &c)
        };

        let w_strict: Vec<_> = works.iter().filter(|w| hay_match(&w.search_hay)).cloned().collect();
        works = if !w_strict.is_empty() {
            w_strict
        } else {
            let mut s: Vec<_> = works.into_iter().filter_map(|w| { let sc = hay_broad(&w.search_hay); (sc > 0).then_some((sc, w)) }).collect();
            s.sort_by(|a, b| b.0.cmp(&a.0));
            s.into_iter().take(60).map(|(_, w)| w).collect()
        };

        let c_strict: Vec<_> = composers.iter().filter(|c| hay_match(&format!("{} {}", c.name, c.key))).cloned().collect();
        composers = if !c_strict.is_empty() {
            c_strict
        } else {
            let mut s: Vec<_> = composers.into_iter().filter_map(|c| { let sc = hay_broad(&format!("{} {}", c.name, c.key)); (sc > 0).then_some((sc, c)) }).collect();
            s.sort_by(|a, b| b.0.cmp(&a.0));
            s.into_iter().take(40).map(|(_, c)| c).collect()
        };

        let p_strict: Vec<_> = performers.iter().filter(|p| hay_match(&format!("{} {} {}", p.name, p.source_name, p.role))).cloned().collect();
        performers = if !p_strict.is_empty() {
            p_strict
        } else {
            let mut s: Vec<_> = performers.into_iter().filter_map(|p| { let sc = hay_broad(&format!("{} {} {}", p.name, p.source_name, p.role)); (sc > 0).then_some((sc, p)) }).collect();
            s.sort_by(|a, b| b.0.cmp(&a.0));
            s.into_iter().take(40).map(|(_, p)| p).collect()
        };

        let a_strict: Vec<_> = albums.iter().filter(|a| hay_match(&a.search_hay)).cloned().collect();
        albums = if !a_strict.is_empty() {
            a_strict
        } else {
            let mut s: Vec<_> = albums.into_iter().filter_map(|a| { let sc = hay_broad(&a.search_hay); (sc > 0).then_some((sc, a)) }).collect();
            s.sort_by(|a, b| b.0.cmp(&a.0));
            s.into_iter().take(60).map(|(_, a)| a).collect()
        };
    }
    // Cross-filtered Roon Focus facets: each dimension's counts reflect all OTHER active Focus filters.
    let match_comp = |c: &&Arc<ComposerItem>, skip: &str| -> bool {
        (skip == "era" || era_q.is_empty() || c.era == era_q)
            && (skip == "form" || form_q.is_empty() || c.forms.contains(&form_q))
            && (skip == "label" || label_q.is_empty() || c.labels.contains(&label_q))
            && (skip == "hiRes" || !hi_res_q || c.hi_res)
    };
    let match_alb = |a: &&Arc<AlbumItem>, skip: &str| -> bool {
        (skip == "era" || era_q.is_empty() || a.eras.contains(&era_q))
            && (skip == "form" || form_q.is_empty() || a.forms.contains(&form_q))
            && (skip == "label" || label_q.is_empty() || a.label == label_q)
            && (skip == "hiRes" || !hi_res_q || a.hi_res)
    };
    // All recording-specific filters must match the same performance. Otherwise
    // a label from one release and the resolution of another can produce false hits.
    let recording_matches = |p: &Perf, skip: &str| {
        (skip == "label" || label_q.is_empty() || p.label == label_q)
            && (skip == "hiRes" || !hi_res_q || p.hi_res)
            && (performer_key.is_empty() || p.credits.iter().any(|c| c.0 == performer_key))
    };
    let match_work = |w: &&Arc<Work>, skip: &str| -> bool {
        (skip == "era" || era_q.is_empty() || w.era == era_q)
            && (skip == "form" || form_q.is_empty() || w.form == form_q)
            && (skip == "multiOnly" || !multi_only_q || w.version_count > 1)
            && w.perf_list.iter().any(|p| recording_matches(p, skip))
    };

    let era_totals = json!({
        "composers": composers.iter().filter(|c| match_comp(c, "era")).count(),
        "albums": albums.iter().filter(|a| match_alb(a, "era")).count(),
        "works": works.iter().filter(|w| match_work(w, "era")).count(),
    });
    let mut era_comp_counts = Map::new();
    let mut era_alb_counts = Map::new();
    let mut era_work_counts = Map::new();
    for e in era_order() {
        era_comp_counts.insert(e.clone(), json!(composers.iter().filter(|c| match_comp(c, "era") && &c.era == e).count()));
        era_alb_counts.insert(e.clone(), json!(albums.iter().filter(|a| match_alb(a, "era") && a.eras.contains(e)).count()));
        era_work_counts.insert(e.clone(), json!(works.iter().filter(|w| match_work(w, "era") && &w.era == e).count()));
    }

    let mut form_comp_counts = Map::new();
    let mut form_alb_counts = Map::new();
    let mut form_work_counts = Map::new();
    for f in form_order() {
        form_comp_counts.insert((*f).into(), json!(composers.iter().filter(|c| match_comp(c, "form") && c.forms.contains(*f)).count()));
        form_alb_counts.insert((*f).into(), json!(albums.iter().filter(|a| match_alb(a, "form") && a.forms.contains(*f)).count()));
        form_work_counts.insert((*f).into(), json!(works.iter().filter(|w| match_work(w, "form") && w.form == *f).count()));
    }

    let build_label_list = |map: HashMap<String, usize>| -> Vec<Value> {
        let mut pairs: Vec<(String, usize)> = map.into_iter().filter(|(k, v)| !k.is_empty() && *v > 0).collect();
        pairs.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
        pairs.into_iter().take(20).map(|(name, count)| json!({"name": name, "count": count})).collect()
    };
    let mut lb_comp: HashMap<String, usize> = HashMap::new();
    for c in composers.iter().filter(|c| match_comp(c, "label")) {
        for lb in &c.labels {
            *lb_comp.entry(lb.clone()).or_default() += 1;
        }
    }
    let mut lb_alb: HashMap<String, usize> = HashMap::new();
    for a in albums.iter().filter(|a| match_alb(a, "label")) {
        if !a.label.is_empty() {
            *lb_alb.entry(a.label.clone()).or_default() += 1;
        }
    }
    let mut lb_work: HashMap<String, usize> = HashMap::new();
    for w in works.iter().filter(|w| match_work(w, "label")) {
        let labels: HashSet<_> = w.perf_list.iter().filter(|p| recording_matches(p, "label")).map(|p| &p.label).collect();
        for lb in labels {
            *lb_work.entry(lb.clone()).or_default() += 1;
        }
    }

    let focus_counts = json!({
        "hiRes": {
            "composers": composers.iter().filter(|c| match_comp(c, "hiRes") && c.hi_res).count(),
            "albums": albums.iter().filter(|a| match_alb(a, "hiRes") && a.hi_res).count(),
            "works": works.iter().filter(|w| match_work(w, "hiRes") && w.perf_list.iter().any(|p| p.hi_res && recording_matches(p, "hiRes"))).count(),
        },
        "multiOnly": {
            "works": works.iter().filter(|w| match_work(w, "multiOnly") && w.version_count > 1).count(),
        }
    });

    composers.retain(|c| match_comp(c, ""));
    albums.retain(|a| match_alb(a, ""));
    works.retain(|w| match_work(w, ""));

    let filtered = !composer_key.is_empty() || !performer_key.is_empty() || !query.is_empty();
    // The compact catalogue sends summaries, never partial movement lists.
    // Legacy clients still consume primaryTracks directly.
    let compact = util::b(command, "compact");
    let primary = |w: &Work| {
        let pref = w.preferred(&preferred_map).map(|p| &p.recording_key);
        w.perf_list.iter().enumerate()
            .filter(|(_, p)| recording_matches(p, ""))
            .min_by_key(|(_, p)| pref != Some(&p.recording_key))
            .map(|(index, _)| index)
            .unwrap_or(0)
    };
    let summary = |w: &Work| {
        let Some(p) = w.perf_list.get(primary(w)) else { return Value::Null };
        let preferred = w.preferred(&preferred_map).filter(|v| v.recording_key == p.recording_key);
        let mut item = json!({
            "key": w.key, "title": w.title, "composer": w.composer, "composerKey": w.composer_key,
            "era": w.era, "form": w.form, "label": p.label, "releaseId": p.release_id, "hiRes": p.hi_res,
            "preferredAlbumKey": preferred.map(|v| v.album_key.as_str()).unwrap_or(""),
            "primaryAlbumKey": p.album_key, "recordingKey": p.recording_key, "duration": p.duration, "year": p.year, "rehearsal": p.rehearsal(),
            "versionCount": w.version_count, "movementCount": p.tracks.len(),
            "performerLine": p.performer_line, "cover": p.cover,
        });
        if !compact {
            item["primaryTracks"] = Value::Array(p.tracks.iter().map(|(t, ml)| fmt_track(t, ml, art, &w.title, &w.key)).collect());
        }
        item
    };
    let need_works = (!compact && filtered) || !["composers", "performers", "albums"].contains(&tab.as_str());
    let work_items: Vec<Value> = if need_works {
        works.iter().take(if compact { works.len() } else { 120 }).map(|w| summary(w)).collect()
    } else {
        vec![]
    };
    // A small, diverse selection from the existing version-ranked index.
    let mut spotlight = Vec::new();
    if compact && tab == "composers" && !filtered && era_q.is_empty() && form_q.is_empty() && label_q.is_empty() && !hi_res_q {
        let mut seen = HashSet::new();
        for w in &works {
            if w.title.is_empty() || w.perf_list.is_empty() || !seen.insert(&w.composer_key) { continue; }
            let mut item = summary(w);
            item["otherCover"] = json!(w.perf_list.iter().filter(|p| p.cover != item["cover"] && p.art_rank > 0).max_by_key(|p| p.art_rank).map(|p| &p.cover));
            spotlight.push(item);
            if spotlight.len() == 8 { break; }
        }
    }
    let album_items: Vec<Value> = if tab == "albums" || (!compact && filtered) {
        albums
            .iter()
            .map(|a| {
                let mut eras_vec: Vec<&String> = a.eras.iter().collect();
                eras_vec.sort();
                json!({
                    "key": a.key, "title": a.title, "composer": a.composer, "composerKey": a.composer_key,
                    "era": a.era, "eras": eras_vec, "label": a.label, "releaseId": a.release_id, "hiRes": a.hi_res,
                    "performerLine": a.performer_line, "year": a.year, "audioBadge": a.audio_badge, "cover": a.cover,
                    "workCount": a.work_count, "trackCount": a.track_count, "duration": a.duration,
                })
            })
            .collect()
    } else {
        vec![]
    };
    let mut shuffled = Vec::new();
    if !compact {
        if let Some(w) = works.choose(&mut rand::thread_rng()) {
            if let Some(p) = w.perf_list.get(primary(w)) {
                shuffled.extend(p.tracks.iter().map(|(t, ml)| fmt_track(t, ml, art, &w.title, &w.key)));
            }
        }
    }
    let composer_json = |c: &&Arc<ComposerItem>| json!({
        "key": c.key, "name": c.name, "era": c.era, "years": c.years,
        "cover": c.cover, "workCount": c.work_count, "trackCount": c.track_count
    });
    let performer_json = |p: &&Arc<PerformerItem>| {
        json!({"key": p.key, "name": p.name, "sourceName": p.source_name, "role": p.role,
            "cover": p.cover, "workCount": p.work_count, "trackCount": p.track_count})
    };
    json!({
        "filterTitle": filter_title,
        "composerProfile": composer_profile,
        "performerProfile": performer_profile,
        "stats": {"works": works.len(), "composers": composers.len(), "performers": performers.len(), "albums": albums.len(), "tracks": idx.track_count},
        "eraOrder": era_order(),
        "eraTotals": era_totals,
        "eraCounts": {"composers": era_comp_counts, "albums": era_alb_counts, "works": era_work_counts},
        "formOrder": form_order(),
        "formCounts": {"composers": form_comp_counts, "albums": form_alb_counts, "works": form_work_counts},
        "labelCounts": {
            "composers": build_label_list(lb_comp),
            "albums": build_label_list(lb_alb),
            "works": build_label_list(lb_work),
        },
        "focusCounts": focus_counts,
        "composers": if tab.is_empty() || tab == "composers" || !query.is_empty() { composers.iter().take(if compact { composers.len() } else { 400 }).map(composer_json).collect::<Vec<_>>() } else { vec![] },
        "performers": if tab.is_empty() || tab == "performers" || !query.is_empty() { performers.iter().take(if compact { performers.len() } else { 120 }).map(performer_json).collect::<Vec<_>>() } else { vec![] },
        "albums": album_items,
        "works": work_items,
        "spotlight": spotlight,
        "shuffledTracks": shuffled,
    })
}


impl MTrack {
    /// The normalized track dict as uploaded to another relay's `/device/library-sync`.
    pub fn to_norm_json(&self) -> Value {
        json!({
            "id": self.id, "title": self.title, "artist": self.artist, "album": self.album, "albumArtist": self.album_artist,
            "genre": self.genre, "countryExplicit": self.country_explicit, "country": self.country, "year": self.year,
            "duration": self.duration, "trackNumber": self.track_number, "discNumber": self.disc_number, "lossless": self.lossless,
            "lyrics": self.lyrics, "audioFormat": self.audio_format, "audioBadge": self.audio_badge, "audioSummary": self.audio_summary,
            "bitDepth": self.bit_depth, "sampleRate": self.sample_rate, "bitrate": self.bitrate, "classical": self.classical,
            "composer": self.composer, "work": self.work, "part": self.part, "conductor": self.conductor, "ensemble": self.ensemble,
            "discSubtitle": self.disc_subtitle, "label": self.label,
        })
    }
}

#[cfg(test)]
mod roon_classical_tests {
    use super::*;

    #[test]
    fn local_search_matches_simplified_and_traditional_without_changing_tags() {
        let mirror = LibraryMirror::open(Path::new(":memory:")).unwrap();
        let tracks = json!([
            {"id": 1, "title": "吻別", "artist": "張學友", "album": "吻別", "classical": 0},
            {"id": 2, "title": "简单爱", "artist": "周杰伦", "album": "范特西", "classical": 0}
        ]);
        mirror.sync("test", &json!("r1"), &tracks, None, true).unwrap();
        for q in ["张学友", "張學友", "吻别", "吻別"] {
            let result = mirror.query_local("test", &json!({"query": q})).unwrap();
            assert_eq!(result["total"], json!(1), "query: {q}");
            assert_eq!(result["tracks"][0]["id"], json!(1));
        }
        let entry = Entry::build("r", "", vec![Arc::new(normalize_track(&tracks[0]).unwrap())], vec![("精选".into(), vec![1])], None, None);
        assert_eq!(query_local_entry(&entry, &json!({"playlist": "精选", "query": "张学友"}))["total"], json!(1));
        assert_eq!(entry.tracks[0].artist, "張學友");
    }

    fn sample_tracks() -> Value {
        json!([
            {
                "id": -101, "title": "降E大调第5号钢琴协奏曲“皇帝”，Op. 73：I. 快板",
                "artist": "埃莱娜·格里莫 / 弗拉基米尔·尤洛夫斯基 / 德累斯顿国家管弦乐团",
                "album": "贝多芬：皇帝协奏曲（格里莫 2007）", "albumArtist": "埃莱娜·格里莫",
                "composer": "路德维希·范·贝多芬", "work": "降E大调第5号钢琴协奏曲“皇帝”，Op. 73",
                "part": "I. 快板", "conductor": "弗拉基米尔·尤洛夫斯基", "ensemble": "德累斯顿国家管弦乐团",
                "year": "2007", "label": "DG 德意志留声机", "classical": 1, "lossless": true,
                "bitDepth": 24, "sampleRate": 96000, "audioFormat": "flac", "audioBadge": "Hi-Res",
                "discNumber": 1, "trackNumber": 1, "duration": 1200
            },
            {
                "id": -102, "title": "降E大调第5号钢琴协奏曲“皇帝”，Op. 73：I. 快板",
                "artist": "克里斯蒂安·齐默尔曼 / 伦纳德·伯恩斯坦 / 维也纳爱乐乐团",
                "album": "贝多芬：皇帝协奏曲（齐默尔曼 1989）", "albumArtist": "克里斯蒂安·齐默尔曼",
                "composer": "路德维希·范·贝多芬", "work": "降E大调第5号钢琴协奏曲“皇帝”，Op. 73",
                "part": "I. 快板", "conductor": "伦纳德·伯恩斯坦", "ensemble": "维也纳爱乐乐团",
                "year": "1989", "label": "DG 德意志留声机", "classical": 1, "lossless": true,
                "bitDepth": 16, "sampleRate": 44100, "audioFormat": "flac", "audioBadge": "CD",
                "discNumber": 1, "trackNumber": 1, "duration": 1260
            },
            {
                "id": -103, "title": "b小调弥撒，BWV 232：第1曲 慈悲经",
                "artist": "拉斐尔·皮雄 / 皮格马利翁古乐团",
                "album": "巴赫：b小调弥撒（皮雄 2025）", "albumArtist": "拉斐尔·皮雄",
                "composer": "约翰·塞巴斯蒂安·巴赫", "work": "b小调弥撒，BWV 232",
                "part": "第1曲 慈悲经", "conductor": "拉斐尔·皮雄", "ensemble": "皮格马利翁古乐团",
                "year": "2025", "label": "Harmonia Mundi", "classical": 1, "lossless": true,
                "bitDepth": 24, "sampleRate": 96000, "audioFormat": "flac", "audioBadge": "Hi-Res",
                "discNumber": 1, "trackNumber": 1, "duration": 640
            }
        ])
    }

    #[test]
    fn era_form_and_streaming_query_helpers() {
        assert_eq!(composer_era_years("bach", "约翰·塞巴斯蒂安·巴赫").0, "巴洛克");
        assert_eq!(composer_era_years("beethoven", "路德维希·范·贝多芬").0, "古典主义");
        assert_eq!(composer_era_years("gorecki", "亨里克·戈雷茨基").0, "印象与现代");
        assert_eq!(classify_work_form("降E大调第5号钢琴协奏曲“皇帝”，Op. 73"), "协奏曲");
        assert_eq!(classify_work_form("b小调弥撒，BWV 232"), "宗教与合唱");
        assert_eq!(classify_work_form("哥德堡变奏曲，BWV 988"), "独奏与组曲");
        assert!(classical_streaming_query("beethoven", "贝多芬 · L. v. Beethoven", "降E大调第5号钢琴协奏曲，Op. 73").contains("Op. 73"));
        assert!(classical_streaming_query("bach", "巴赫 · J. S. Bach", "b小调弥撒，BWV 232").contains("BWV 232"));
    }

    #[test]
    fn rehearsals_are_not_appended_to_the_main_performance() {
        let mirror = LibraryMirror::open(Path::new(":memory:")).unwrap();
        let mut bonus = sample_tracks()[0].clone();
        bonus["id"] = json!(-201);
        bonus["title"] = json!("Piano Concerto No. 5, Op. 73: I. Allegro (in Rehearsal)");
        bonus["trackNumber"] = json!(7);
        let tracks = json!([sample_tracks()[0], bonus]);
        mirror.sync("dev", &json!("r1"), &tracks, None, true).unwrap();
        let result = mirror.query_classical("dev", &json!({"tab":"works"})).unwrap();
        assert_eq!(result["works"][0]["versionCount"], 2);
        assert_eq!(result["works"][0]["movementCount"], 1);
        assert_eq!(result["shuffledTracks"][0]["id"], -101);
    }

    #[test]
    fn compact_catalogue_and_recording_filters() {
        let mirror = LibraryMirror::open(Path::new(":memory:")).unwrap();
        let mut tracks = sample_tracks();
        tracks[1]["label"] = json!("Sony");
        mirror.sync("dev", &json!("r1"), &tracks, None, true).unwrap();
        let query = |q: Value| mirror.query_classical("dev", &q).unwrap();
        let root = query(json!({"tab":"composers", "compact":true}));
        assert_eq!(root["spotlight"].as_array().unwrap().len(), 2);
        assert!(root["works"].as_array().unwrap().is_empty());
        let filtered = query(json!({"tab":"works", "compact":true, "label":"Sony"}));
        let row = &filtered["works"][0];
        assert_eq!(row["duration"], 1260);
        assert!(row.get("primaryTracks").is_none());
        let detail = query(json!({"workKey":row["key"]}));
        let matched = detail["performances"].as_array().unwrap().iter().find(|p| p["recordingKey"] == row["recordingKey"]).unwrap();
        assert_eq!(matched["tracks"][0]["id"], -102);
        let now = mirror.playback_track("dev", -102).unwrap();
        assert_eq!(now["workKey"], row["key"]);
        assert_eq!(now["movementIndex"], 1);
        assert_eq!(now["versionCount"], 2);
        assert_eq!(now["composerKey"], "beethoven");
        let combo = query(json!({"tab":"works", "label":"Sony", "hiRes":true}));
        assert_eq!(combo["stats"]["works"], 0);
        assert_eq!(filtered["focusCounts"]["hiRes"]["works"], 0);
        let legacy = query(json!({"tab":"works", "label":"Sony"}));
        assert_eq!(legacy["shuffledTracks"].as_array().unwrap().len(), 1);
        assert_eq!(legacy["shuffledTracks"][0]["id"], -102);
    }

    #[test]
    fn karajan_same_title_cycles_keep_release_ids_without_rewriting_tags() {
        let mirror = LibraryMirror::open(Path::new(":memory:")).unwrap();
        let album = "Beethoven: 9 Symphonies";
        let label = "Deutsche Grammophon";
        // Two overlapping disc positions distinguish the two releases during clustering.
        let track = |id: i64, number: i32, year: &str, marker: &str| {
            let movement = if number == 1 { "I. Adagio molto – Allegro con brio" } else { "II. Andante cantabile con moto" };
            json!({
                "id": id, "album": album, "year": year, "classical": 1,
                "artist": "Berliner Philharmoniker", "albumArtist": "Berliner Philharmoniker",
                "discNumber": 1, "trackNumber": number,
                "title": format!("Beethoven: Symphony No. 1 in C Major, Op. 21: {movement}{marker}"),
            })
        };
        let tracks = json!([
            track(-1, 1, "", " (Recorded 1977)"), track(-2, 2, "", " (Recorded 1977)"),
            track(-3, 1, "2014", ""), track(-4, 2, "2014", ""),
        ]);
        mirror.sync("dev", &json!("r1"), &tracks, None, true).unwrap();
        let entry = mirror.load("dev").unwrap();
        let index = mirror.classical_index(&entry);
        let query = |q: Value| query_classical_index(&entry, &index, &q, &[]);
        let albums = query(json!({"tab":"albums", "compact":true, "label":label}));
        let discs = albums["albums"].as_array().unwrap();
        assert_eq!(discs.len(), 2);
        assert_ne!(discs[0]["key"], discs[1]["key"]);
        assert_eq!(albums["labelCounts"]["albums"], json!([{"name":label, "count":2}]));
        assert_eq!(albums["labelCounts"]["works"], json!([{"name":label, "count":1}]));
        let works = query(json!({"tab":"works", "compact":true, "label":label}));
        assert_eq!(works["stats"]["works"], 1);
        assert_eq!(query(json!({"label":"Sony Classical"}))["stats"]["works"], 0);
        let work = &works["works"][0];
        assert_eq!(work["versionCount"], 2);
        let detail = query(json!({"workKey":work["key"]}));
        let versions = detail["performances"].as_array().unwrap();
        assert_eq!(versions.len(), 2);
        assert_ne!(versions[0]["recordingKey"], versions[1]["recordingKey"]);

        // These are the production releases.json identifiers, not generated album keys.
        for (year, release, start) in [("", "d8b710cbe7df9", 0usize), ("2014", "da85efa62117a", 2)] {
            let disc = discs.iter().find(|d| d["year"] == year).unwrap();
            let page = query(json!({"albumKey":disc["key"]}));
            let version = versions.iter().find(|v| v["albumKey"] == disc["key"]).unwrap();
            for item in [disc, &page, version] {
                assert_eq!(item["releaseId"], release);
                assert_eq!(item["label"], label);
                assert_eq!(item["year"], year);
            }
            assert_eq!(page["title"], album);
            assert_eq!(page["tracks"], version["tracks"]);
            assert_eq!(version["tracks"].as_array().unwrap().len(), 2);
            for i in 0..2 {
                let src = &tracks[start + i];
                let row = &version["tracks"][i];
                assert_eq!(row["id"], src["id"]);
                assert_eq!(row["title"], src["title"]);
                assert_eq!(row["year"].as_str().unwrap_or_default(), year);
                assert!(row.get("label").is_none());
                let raw = entry.track(src["id"].as_i64().unwrap()).unwrap();
                assert!(raw.label.is_empty());
                assert_eq!(raw.year, year);
                assert_eq!(raw.title, src["title"]);
            }
            let pref = json!({(work["key"].as_str().unwrap()):version["recordingKey"]});
            let selected = query(json!({"tab":"works", "compact":true, "label":label, "_preferred":pref}));
            assert_eq!(selected["works"][0]["releaseId"], release);
        }

        // The missing year alone does not identify the later cycle.
        mirror.sync("dev", &json!("r2"), &json!([track(-5, 1, "", "")]), None, true).unwrap();
        let unknown = mirror.query_classical("dev", &json!({"tab":"albums"})).unwrap();
        assert_eq!(unknown["albums"][0]["releaseId"], "");
        assert_eq!(unknown["albums"][0]["label"], "");
    }

    #[test]
    fn performer_recordings_require_opt_in_and_match_the_credited_version() {
        let mirror = LibraryMirror::open(Path::new(":memory:")).unwrap();
        let mut tracks = sample_tracks();
        tracks[0]["id"] = json!(-9007199254740993_i64);
        tracks[1]["label"] = json!("Sony");
        mirror.sync("dev", &json!("r1"), &tracks, None, true).unwrap();
        let query = |q: Value| mirror.query_classical("dev", &q).unwrap();
        let list = query(json!({"tab":"performers", "compact":true, "includeRecordings":true}));
        assert!(list["performerProfile"].is_null());
        let person = list["performers"].as_array().unwrap().iter()
            .find(|p| p["sourceName"] == tracks[0]["conductor"]).unwrap();
        let pk = &person["key"];
        let original = query(json!({"performerKey":pk, "compact":true}));
        let profile = &original["performerProfile"];
        assert!(profile.get("recordings").is_none());
        assert_eq!(profile["cover"], person["cover"]);
        assert!(!person["cover"].as_str().unwrap().is_empty());
        assert_eq!(profile["albumCount"], 1);
        assert_eq!(profile["workCount"], 1);
        assert_eq!(profile["trackCount"], 1);
        assert_eq!(profile["labels"], json!([{"name":tracks[0]["label"], "count":1}]));
        for flag in [json!(false), json!("true"), json!(1)] {
            assert_eq!(query(json!({"performerKey":pk, "compact":true, "includeRecordings":flag})), original);
        }

        let result = query(json!({"performerKey":pk, "compact":true, "includeRecordings":true}));
        let recordings = result["performerProfile"]["recordings"].as_array().unwrap();
        assert_eq!(recordings.len(), 1);
        let r = &recordings[0];
        assert_eq!(r["versionCount"], 2);
        assert_eq!(r["movementCount"], 1);
        assert_eq!(r["firstTrackId"], "-9007199254740993");
        assert!(r.get("tracks").is_none());
        assert_eq!(r["workKey"], original["works"][0]["key"]);
        let detail = query(json!({"workKey":r["workKey"]}));
        for field in ["title", "composer", "composerKey"] {
            assert_eq!(r[field], detail[field]);
        }
        let perf = detail["performances"].as_array().unwrap().iter()
            .find(|p| p["tracks"][0]["id"] == tracks[0]["id"]).unwrap();
        for field in ["recordingKey", "albumKey", "album", "cover", "year", "label", "duration",
                      "performerLine", "rehearsal", "credits"] {
            assert_eq!(r[field], perf[field], "{field}");
        }
        assert!(r["credits"].as_array().unwrap().iter().any(|c| c["key"] == *pk));
        assert_eq!(query(json!({"albumKey":r["albumKey"]}))["tracks"][0]["id"], tracks[0]["id"]);
        let unknown = query(json!({"performerKey":"unknown", "includeRecordings":true}));
        assert!(unknown["performerProfile"].is_null());
        assert_eq!(unknown["works"], json!([]));
        assert_eq!(unknown["albums"], json!([]));
        assert_eq!(unknown["shuffledTracks"], json!([]));
    }

    #[test]
    fn performer_recordings_keep_rehearsals_separate_on_one_album() {
        let mirror = LibraryMirror::open(Path::new(":memory:")).unwrap();
        let mut bonus = sample_tracks()[0].clone();
        bonus["id"] = json!(-201);
        bonus["title"] = json!("Piano Concerto No. 5, Op. 73: I. Allegro (in Rehearsal)");
        bonus["trackNumber"] = json!(7);
        mirror.sync("dev", &json!("r1"), &json!([sample_tracks()[0], bonus]), None, true).unwrap();
        let query = |q: Value| mirror.query_classical("dev", &q).unwrap();
        let person = &query(json!({"tab":"performers"}))["performers"][0];
        let result = query(json!({"performerKey":person["key"], "includeRecordings":true}));
        let profile = &result["performerProfile"];
        assert_eq!(profile["workCount"], 1);
        assert_eq!(profile["albumCount"], 1);
        assert_eq!(profile["trackCount"], 2);
        let rows = profile["recordings"].as_array().unwrap();
        assert_eq!(rows.len(), 2);
        assert_eq!(rows[0]["albumKey"], rows[1]["albumKey"]);
        assert_ne!(rows[0]["recordingKey"], rows[1]["recordingKey"]);
        assert!(rows.iter().any(|r| r["rehearsal"] == true && r["firstTrackId"] == "-201"));
        assert!(rows.iter().any(|r| r["rehearsal"] == false && r["firstTrackId"] == "-101"));
    }

    #[test]
    fn batch_work_details_keep_order_preferences_and_single_lookup_semantics() {
        let mirror = LibraryMirror::open(Path::new(":memory:")).unwrap();
        mirror.sync("dev", &json!("r1"), &sample_tracks(), None, true).unwrap();
        let query = |q: Value| mirror.query_classical("dev", &q).unwrap();
        let list = query(json!({"tab":"works", "compact":true}));
        let works = list["works"].as_array().unwrap();
        let key = |n| works.iter().find(|w| w["versionCount"] == n).unwrap()["key"].as_str().unwrap();
        let (a, b) = (key(1), key(2));
        let original = query(json!({"workKey":b}));
        let pref = json!({(b):original["performances"][1]["recordingKey"]});
        let first = query(json!({"workKey":a, "_preferred":pref}));
        let second = query(json!({"workKey":b, "_preferred":pref}));
        assert_eq!(second["performances"][0]["preferred"], true);
        let batch = query(json!({"workKeys":[a, "missing", b, a], "compact":true, "_preferred":pref}));
        assert_eq!(batch, json!({"workDetails":[first, second]}));

        // Existing detail calls take precedence even with malformed batch input.
        assert_eq!(query(json!({"workKey":b, "workKeys":false})), original);
        let album = &original["performances"][0]["albumKey"];
        assert_eq!(query(json!({"albumKey":album, "workKeys":[a]})), query(json!({"albumKey":album})));
    }

    #[test]
    fn batch_work_details_reject_invalid_input_without_returning_the_catalogue() {
        let mirror = LibraryMirror::open(Path::new(":memory:")).unwrap();
        mirror.sync("dev", &json!("r1"), &sample_tracks(), None, true).unwrap();
        let query = |q: Value| mirror.query_classical("dev", &q).unwrap();
        let list = query(json!({"tab":"works", "compact":true}));
        let key = &list["works"][0]["key"];
        let mut keys = vec![key.clone()];
        keys.extend((1..16).map(|n| json!(format!("missing-{n}"))));
        assert_eq!(query(json!({"workKeys":keys}))["workDetails"].as_array().unwrap().len(), 1);
        keys.push(json!("missing-16"));
        for invalid in [
            json!(null), json!("key"), json!([]), json!([key, 1]), json!([key, "   "]),
            json!([key, "x".repeat(1025)]), json!(keys),
        ] {
            assert_eq!(query(json!({"workKeys":invalid})), json!({"workDetails":[]}));
        }
    }

    #[test]
    fn preferences_distinguish_two_cycles_in_one_release() {
        let mirror = LibraryMirror::open(Path::new(":memory:")).unwrap();
        let tracks: Vec<_> = ["Aria", "Variation 2", "Aria", "Variation 2"].iter().enumerate().map(|(i, part)| {
            json!({"id":i+1, "title":part, "part":part, "trackNumber":i+1, "classical":1,
                "album":"Goldberg Variations", "composer":"J. S. Bach", "artist":"Glenn Gould",
                "work":"Goldberg Variations BWV 988", "duration":180})
        }).collect();
        mirror.sync("dev", &json!("r1"), &json!(tracks), None, true).unwrap();
        let query = |q: Value| mirror.query_classical("dev", &q).unwrap();
        let list = query(json!({"tab":"works", "compact":true}));
        let wk = list["works"][0]["key"].as_str().unwrap();
        let detail = query(json!({"workKey":wk}));
        let versions = detail["performances"].as_array().unwrap();
        assert_eq!(versions.len(), 2);
        assert_eq!(versions[0]["albumKey"], versions[1]["albumKey"]);
        let key = &versions[1]["recordingKey"];
        assert_ne!(versions[0]["recordingKey"], *key);
        let pref = json!({(wk):key});
        let selected = query(json!({"workKey":wk, "_preferred":pref}));
        assert_eq!(selected["performances"][0]["recordingKey"], *key);
        assert_eq!(selected["performances"][0]["preferred"], true);
        assert_eq!(selected["performances"][1]["preferred"], false);
        assert_eq!(query(json!({"workKeys":[wk], "_preferred":pref}))["workDetails"][0], selected);
        let summary = query(json!({"tab":"works", "compact":true, "_preferred":pref}));
        assert_eq!(summary["works"][0]["recordingKey"], *key);
    }

    #[test]
    fn roon_focus_preferred_radio_and_artwork_reuse() {
        let mirror = LibraryMirror::open(Path::new(":memory:")).expect("open memory mirror");
        mirror.sync("dev1", &json!("r1"), &sample_tracks(), None, true).expect("sync r1");

        // 1. Era + Form + Label + Hi-Res + MultiOnly Focus filtering
        let res = mirror.query_classical("dev1", &json!({"tab": "works"})).unwrap();
        assert_eq!(res["eraCounts"]["works"]["古典主义"], json!(1));
        assert_eq!(res["eraCounts"]["works"]["巴洛克"], json!(1));
        assert_eq!(res["formCounts"]["works"]["协奏曲"], json!(1));
        assert_eq!(res["focusCounts"]["multiOnly"]["works"], json!(1));

        let baroque = mirror.query_classical("dev1", &json!({"tab": "works", "era": "巴洛克"})).unwrap();
        assert_eq!(baroque["works"].as_array().unwrap().len(), 1);
        assert_eq!(baroque["works"][0]["label"], json!("Harmonia Mundi"));

        let multi = mirror.query_classical("dev1", &json!({"tab": "works", "multiOnly": true})).unwrap();
        assert_eq!(multi["works"].as_array().unwrap().len(), 1);
        let work_key = multi["works"][0]["key"].as_str().unwrap().to_string();

        // 2. Composer Editorial Profile
        let comp = mirror.query_classical("dev1", &json!({"tab": "works", "composerKey": "beethoven"})).unwrap();
        assert_eq!(comp["composerProfile"]["era"], json!("古典主义"));
        assert_eq!(comp["composerProfile"]["multiVersionCount"], json!(1));

        // 3. Preferred Recording ordering
        let w_detail = mirror.query_classical("dev1", &json!({"workKey": work_key})).unwrap();
        let perfs = w_detail["performances"].as_array().unwrap();
        assert_eq!(perfs.len(), 2);
        let second_alb = perfs[1]["albumKey"].as_str().unwrap().to_string();
        let mut pref = Map::new();
        pref.insert(work_key.clone(), json!(second_alb));
        let w_pref = mirror
            .query_classical("dev1", &json!({"workKey": work_key, "_preferred": Value::Object(pref)}))
            .unwrap();
        assert_eq!(w_pref["performances"][0]["albumKey"], json!(second_alb));
        assert_eq!(w_pref["performances"][0]["preferred"], json!(true));

        // 4. Classical Radio picks another complete work
        let radio = mirror
            .next_classical_radio_work("dev1", -101, &HashSet::new(), &HashSet::new(), &HashMap::new(), false)
            .expect("radio next work");
        assert!(radio["workTitle"].as_str().unwrap().contains("弥撒"));

        // A queue cycle can play the work again, but must never revive an
        // archived work even when that is the only available alternative.
        let last_work: HashSet<_> = radio["tracks"].as_array().unwrap().iter().map(|t| t["id"].as_i64().unwrap()).collect();
        assert!(mirror.next_classical_radio_work("dev1", -101, &last_work, &HashSet::new(), &HashMap::new(), false).is_some());
        assert!(mirror.next_classical_radio_work("dev1", -101, &HashSet::new(), &last_work, &HashMap::new(), false).is_none());

        // 5. Artwork reuse across album rename
        let entry = mirror.load("dev1").unwrap();
        let old_tok = album_artwork_token(&entry.art_secret, entry.track(-103).unwrap());
        mirror.store_artwork(&old_tok, Some(&[0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10]));
        let mut renamed = sample_tracks();
        renamed[2]["album"] = json!("巴赫：b小调弥撒（皮雄 2025 新命名）");
        mirror.sync("dev1", &json!("r2"), &renamed, None, true).expect("sync r2");
        let entry2 = mirror.load("dev1").unwrap();
        let new_tok = album_artwork_token(&entry2.art_secret, entry2.track(-103).unwrap());
        assert_ne!(old_tok, new_tok);
        assert!(matches!(mirror.lookup_artwork(&new_tok), ArtLookup::Hit(_)));
    }

    #[test]
    fn genre_aliases_group_filter_and_open_consistently() {
        let mirror = LibraryMirror::open(Path::new(":memory:")).unwrap();
        let tracks = json!([
            {"id": 10, "title":"A", "artist":"Artist", "album":"One", "genre":"Post-rock", "classical":0},
            {"id": 11, "title":"B", "artist":"Artist", "album":"One", "genre":"后摇", "classical":0},
            {"id": 12, "title":"C", "artist":"Artist", "album":"Two", "genre":"Alternatif et Indé", "classical":0},
            {"id": 13, "title":"D", "artist":"Artist", "album":"Two", "genre":"Alternative & Indie", "classical":0},
            {"id": 14, "title":"E", "artist":"Artist", "album":"Three", "genre":"", "classical":0}
        ]);
        mirror.sync("genres", &json!("r1"), &tracks, None, true).unwrap();
        let groups = mirror.query_local("genres", &json!({"category":5})).unwrap();
        let groups = util::as_arr(groups.get("groups"));
        assert_eq!(groups.iter().find(|g| g["title"] == "后摇").unwrap()["count"], 2);
        assert_eq!(groups.iter().find(|g| g["title"] == "另类与独立").unwrap()["count"], 2);
        let opened = mirror.query_local("genres", &json!({"category":5, "group":"post-rock\0"})).unwrap();
        assert_eq!(opened["total"], 2);
        let filtered = mirror.query_local("genres", &json!({"genre":"Post-rock"})).unwrap();
        assert_eq!(filtered["total"], 2);
        let searched = mirror.query_local("genres", &json!({"query":"后摇"})).unwrap();
        assert_eq!(searched["total"], 2);
        let facets = mirror.query_local("genres", &json!({})).unwrap();
        let genres = util::as_arr(facets["facets"].get("genres"));
        assert_eq!(genres.iter().find(|g| g["value"] == "后摇").unwrap()["count"], 2);
    }

    #[test]
    fn broad_bilingual_search_covers_tracks_artists_and_albums() {
        let mirror = LibraryMirror::open(Path::new(":memory:")).unwrap();
        let tracks = json!([
            {
                "id": 10, "title": "Yellow", "artist": "酷玩乐队", "album": "降落伞",
                "albumArtist": "酷玩乐队", "classical": 0
            },
            {
                "id": 11, "title": "月之暗面", "artist": "平克·弗洛伊德 / 未知客串嘉宾", "album": "月之暗面",
                "albumArtist": "平克·弗洛伊德", "classical": 0
            },
            {
                "id": 12, "title": "Back in Black", "artist": "AC/DC", "album": "Back in Black",
                "albumArtist": "AC/DC", "classical": 0
            },
            {
                "id": 13, "title": "第9号交响曲“自新大陆”", "artist": "赫伯特·冯·卡拉扬",
                "album": "德沃夏克：自新大陆", "composer": "安东宁·德沃夏克",
                "work": "e小调第9号交响曲“自新大陆”，Op. 95", "classical": 1
            },
            {
                "id": 14, "title": "简单爱", "artist": "周杰伦", "album": "范特西",
                "albumArtist": "周杰伦", "classical": 0
            }
        ]);
        mirror.sync("dev_broad", &json!("r1"), &tracks, None, true).unwrap();

        let extra = LocalFocusExtra {
            zh_dict_pairs: vec![
                ("Parachutes".into(), "降落伞".into()),
                ("The Dark Side of the Moon".into(), "月之暗面".into()),
                ("Fantasy".into(), "范特西".into()),
            ],
            include_classical: false,
            ..Default::default()
        };

        // 1. Tracks: English query matches translated Chinese artist/album; punctuation & pinyin & classical fallback
        let t_coldplay = mirror.query_local_with_extra("dev_broad", &json!({"query": "Coldplay"}), &extra).unwrap();
        assert_eq!(t_coldplay["total"], json!(1));
        assert_eq!(t_coldplay["tracks"][0]["id"], json!(10));

        let t_acdc = mirror.query_local_with_extra("dev_broad", &json!({"query": "acdc"}), &extra).unwrap();
        assert_eq!(t_acdc["tracks"][0]["id"], json!(12));

        let t_zjl = mirror.query_local_with_extra("dev_broad", &json!({"query": "zjl"}), &extra).unwrap();
        assert_eq!(t_zjl["tracks"][0]["id"], json!(14));

        // Classical track automatically surfaced when standard tracks have 0 hits
        let t_dvorak = mirror.query_local_with_extra("dev_broad", &json!({"query": "Dvorak"}), &extra).unwrap();
        assert_eq!(t_dvorak["tracks"][0]["id"], json!(13));

        // 2. Artists (category 3): English query finds translated Chinese artist AND filters out unrelated co-artist
        let a_pf = mirror.query_local_with_extra("dev_broad", &json!({"category": 3, "query": "Pink Floyd"}), &extra).unwrap();
        let pf_groups = a_pf["groups"].as_array().unwrap();
        assert_eq!(pf_groups.len(), 1);
        assert!(pf_groups[0]["title"].as_str().unwrap().contains("平克"));

        // Artist filter also matches bilingual alias
        let af_cp = mirror.query_local_with_extra("dev_broad", &json!({"artist": "Coldplay"}), &extra).unwrap();
        assert_eq!(af_cp["total"], json!(1));
        assert_eq!(af_cp["tracks"][0]["id"], json!(10));

        // 3. Albums (category 1): English original album name in zh_name_dict finds translated Chinese album
        let alb_para = mirror.query_local_with_extra("dev_broad", &json!({"category": 1, "query": "Parachutes"}), &extra).unwrap();
        assert_eq!(alb_para["total"], json!(1));
        assert_eq!(alb_para["groups"][0]["title"], json!("降落伞"));

        let alb_dsotm = mirror.query_local_with_extra("dev_broad", &json!({"category": 1, "query": "Dark Side Moon"}), &extra).unwrap();
        assert_eq!(alb_dsotm["total"], json!(1));
        assert_eq!(alb_dsotm["groups"][0]["title"], json!("月之暗面"));

        let alb_fan = mirror.query_local_with_extra("dev_broad", &json!({"category": 1, "query": "Fantasy"}), &extra).unwrap();
        assert_eq!(alb_fan["total"], json!(1));
        assert_eq!(alb_fan["groups"][0]["title"], json!("范特西"));

        // 4. Classical Hall: bilingual composer / work / performer / album search
        let cls = mirror.query_classical_with_dict("dev_broad", &json!({"query": "Dvorak Karajan"}), &extra.zh_dict_pairs).unwrap();
        assert_eq!(cls["works"].as_array().unwrap().len(), 1);
        assert_eq!(cls["albums"].as_array().unwrap().len(), 1);
    }

    #[test]
    fn opening_classical_album_or_artist_from_local_query_returns_tracks() {
        let mirror = LibraryMirror::open(Path::new(":memory:")).unwrap();
        let tracks = json!([
            {
                "id": 100, "title": "Yellow", "artist": "Coldplay", "album": "Parachutes",
                "albumArtist": "Coldplay", "year": "2000", "classical": 0
            },
            {
                "id": 201, "title": "Carnival of the Animals, R. 125: Introduction and Royal March of the Lion",
                "artist": "Philippe Entremont", "album": "Saint-Saens: Carnival of the Animals (Remastered)",
                "albumArtist": "Yo-Yo Ma", "composer": "Camille Saint-Saëns", "genre": "Classique",
                "year": "2015", "discNumber": 1, "trackNumber": 1, "classical": 1
            },
            {
                "id": 202, "title": "Carnival of the Animals, R. 125: Pianists",
                "artist": "Gaby Casadesus", "album": "Saint-Saens: Carnival of the Animals (Remastered)",
                "albumArtist": "Yo-Yo Ma", "composer": "Camille Saint-Saëns", "genre": "Classique",
                "year": "2015", "discNumber": 1, "trackNumber": 11, "classical": 1
            },
            {
                "id": 203, "title": "Polonaise, Op. 77",
                "artist": "Philippe Entremont", "album": "Saint-Saens: Carnival of the Animals (Remastered)",
                "albumArtist": "Yo-Yo Ma", "composer": "Camille Saint-Saëns", "genre": "Classique",
                "year": "2015", "discNumber": 1, "trackNumber": 16, "classical": 1
            }
        ]);
        mirror.sync("dev_cls_open", &json!("r1"), &tracks, None, true).unwrap();

        // Standard album browsing (no query/group/artist) still excludes classical tracks.
        let std_browse = mirror.query_local("dev_cls_open", &json!({"category": 1})).unwrap();
        assert_eq!(std_browse["total"], json!(1));
        assert_eq!(std_browse["groups"][0]["title"], json!("Parachutes"));
        assert!(std_browse["groups"][0].get("includeClassical").is_none());

        // Searching local albums surfaces the classical album and tags it with includeClassical: true.
        let searched = mirror.query_local("dev_cls_open", &json!({"category": 1, "query": "Carnival of the Animals"})).unwrap();
        assert_eq!(searched["total"], json!(1));
        let group_id = searched["groups"][0]["id"].as_str().unwrap().to_string();
        assert_eq!(searched["groups"][0]["count"], json!(3));
        assert_eq!(searched["groups"][0]["includeClassical"], json!(true));

        // Opening that classical album WITHOUT includeClassical: true still returns all 3 tracks in order.
        let opened = mirror.query_local("dev_cls_open", &json!({"category": 1, "group": group_id, "limit": 500})).unwrap();
        assert_eq!(opened["total"], json!(3));
        let ids: Vec<i64> = opened["tracks"].as_array().unwrap().iter().map(|t| t["id"].as_i64().unwrap()).collect();
        assert_eq!(ids, vec![201, 202, 203]);

        // Opening with a normalized group key (missing trailing \0 or mixed case) also resolves the album.
        let opened_no_nul = mirror
            .query_local("dev_cls_open", &json!({"category": 1, "group": "Saint-Saens: Carnival of the Animals (Remastered)"}))
            .unwrap();
        assert_eq!(opened_no_nul["total"], json!(3));

        // Opening a classical-only artist without includeClassical: true returns their albums and tracks.
        let art_albums = mirror.query_local("dev_cls_open", &json!({"category": 1, "artist": "Philippe Entremont"})).unwrap();
        assert_eq!(art_albums["total"], json!(1));
        assert_eq!(art_albums["groups"][0]["includeClassical"], json!(true));
        let art_tracks = mirror.query_local("dev_cls_open", &json!({"artist": "Philippe Entremont"})).unwrap();
        assert_eq!(art_tracks["total"], json!(2));
    }
}
