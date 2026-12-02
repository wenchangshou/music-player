//! Cloud SQLite mirror of each device's local music library metadata
//! (port of `library_mirror.py`).
//!
//! Edge devices push a compact metadata snapshot whenever their library revision changes. Web
//! clients then browse/search/filter albums, artists, playlists, tracks and the classical hall
//! directly from the server without waking the player. The same mirror also indexes the
//! server's own network library (WebDAV/SMB/local sources) in memory-only mode.

pub mod heur;

use crate::catalogue;
use crate::labels;
use crate::text::{name_key, to_simplified};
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
    };
    if t.country.is_empty() {
        t.country = infer_region(&t);
    }
    Some(t)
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
    pub search: Vec<String>,
    pub facets: Value,
    pub playlists: Vec<(String, Vec<i64>)>,
    classical_index: OnceLock<Arc<ClassicalIndex>>,
}

impl Entry {
    fn build(rev: &str, art_secret: &str, tracks: Vec<Arc<MTrack>>, playlists: Vec<(String, Vec<i64>)>, updated_at: Option<i64>) -> Self {
        let by_id = tracks.iter().enumerate().map(|(i, t)| (t.id, i)).collect();
        let search = tracks
            .iter()
            .map(|t| {
                format!(
                    "{} {} {} {} {} {} {} {} {} {} {}",
                    t.title,
                    t.artist,
                    t.album,
                    t.album_artist,
                    t.genre,
                    t.country,
                    t.year,
                    decade_of_year(&t.year),
                    t.composer,
                    t.work,
                    labels::search_aliases(&t.title, &t.artist, &t.album, &t.album_artist)
                )
                .to_lowercase()
            })
            .collect();
        let album_count = tracks.iter().map(|t| group_for(t, 1).0).collect::<HashSet<_>>().len();
        let facets = build_local_facets(&tracks);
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
    artwork_dir: Option<PathBuf>,
    build_lock: Mutex<()>,
}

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
        conn.pragma_update(None, "journal_mode", "WAL")?;
        conn.pragma_update(None, "synchronous", "NORMAL")?;
        let _ = conn.pragma_update(None, "cache_size", -4000);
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
             CREATE INDEX IF NOT EXISTS idx_mirror_artworks_device ON mirror_artworks(device_id);",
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
        Ok(Self {
            store: ReentrantMutex::new(RefCell::new(Store {
                conn,
                cache: HashMap::new(),
                known_art_tokens: HashMap::new(),
                mem_artworks: HashMap::new(),
            })),
            artwork_dir,
            build_lock: Mutex::new(()),
        })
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
                        .filter(|id| seen.contains(id))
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
        let now = util::now_secs();
        let (art_secret, dev_exists) = {
            let g = self.store.lock();
            let s = g.borrow();
            match s.cache.get(device_id).filter(|c| !c.art_secret.is_empty()) {
                Some(c) => (c.art_secret.clone(), true),
                None => {
                    let existing: Option<String> = s
                        .conn
                        .query_row("SELECT art_secret FROM mirror_devices WHERE device_id = ?", [device_id], |r| r.get(0))
                        .optional()
                        .ok()
                        .flatten();
                    let exists = existing.is_some();
                    (existing.filter(|s| !s.is_empty()).unwrap_or_else(|| util::token_urlsafe(18)), exists)
                }
            }
        };
        let mut album_samples: Vec<(String, i64)> = Vec::new();
        let mut sample_seen = HashSet::new();
        for t in &tracks {
            let tok = album_artwork_token(&art_secret, t);
            if sample_seen.insert(tok.clone()) {
                album_samples.push((tok, t.id));
            }
        }
        let count = tracks.len();
        let new_entry = Arc::new(Entry::build(&rev, &art_secret, tracks, playlists, Some(now)));
        let g = self.store.lock();
        let mut s = g.borrow_mut();
        if persist_tracks {
            let playlists_json = {
                let mut m = Map::new();
                for (k, v) in &new_entry.playlists {
                    m.insert(k.clone(), json!(v));
                }
                util::to_json(&Value::Object(m))
            };
            let tx = s.conn.transaction()?;
            tx.execute("DELETE FROM mirror_tracks WHERE device_id = ?", [device_id])?;
            {
                let mut ins = tx.prepare(
                    "INSERT INTO mirror_tracks (device_id, ord, id, title, artist, album, album_artist, genre, year,
                     duration, track_number, disc_number, lossless, lyrics, audio_format, audio_badge, audio_summary,
                     bit_depth, sample_rate, bitrate, classical, composer, work, part, conductor, ensemble, disc_subtitle, country)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                )?;
                for (ord, t) in new_entry.tracks.iter().enumerate() {
                    ins.execute(params![
                        device_id, ord as i64, t.id, t.title, t.artist, t.album, t.album_artist, t.genre, t.year,
                        t.duration, t.track_number, t.disc_number, t.lossless as i64, t.lyrics, t.audio_format,
                        t.audio_badge, t.audio_summary, t.bit_depth, t.sample_rate, t.bitrate, t.classical,
                        t.composer, t.work, t.part, t.conductor, t.ensemble, t.disc_subtitle, t.country_explicit
                    ])?;
                }
                let mut art = tx.prepare(
                    "INSERT INTO mirror_artworks (token, device_id, sample_track_id, status, updated_at) VALUES (?, ?, ?, 0, ?)
                     ON CONFLICT(token) DO UPDATE SET sample_track_id=excluded.sample_track_id,
                     status=CASE WHEN mirror_artworks.status = -1 THEN 0 ELSE mirror_artworks.status END",
                )?;
                for (tok, sid) in &album_samples {
                    art.execute(params![tok, device_id, sid, now])?;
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
            if !dev_exists || !new_art.is_empty() {
                let tx = s.conn.transaction()?;
                for (tok, sid) in &new_art {
                    tx.execute(
                        "INSERT INTO mirror_artworks (token, device_id, sample_track_id, status, updated_at) VALUES (?, ?, ?, 0, ?)
                         ON CONFLICT(token) DO UPDATE SET sample_track_id=excluded.sample_track_id,
                         status=CASE WHEN mirror_artworks.status = -1 THEN 0 ELSE mirror_artworks.status END",
                        params![tok, device_id, sid, now],
                    )?;
                }
                if !dev_exists {
                    tx.execute(
                        "INSERT OR IGNORE INTO mirror_devices (device_id, revision, updated_at, playlists_json, art_secret) VALUES (?, ?, ?, '{}', ?)",
                        params![device_id, rev, now, art_secret],
                    )?;
                }
                tx.commit()?;
                let known = s.known_art_tokens.get_mut(device_id).unwrap();
                for (t, _) in new_art {
                    known.insert(t);
                }
            }
        }
        let old = s.cache.insert(device_id.to_string(), new_entry);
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
                 composer, work, part, conductor, ensemble, disc_subtitle, country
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
        let entry = Arc::new(Entry::build(&rev, &art_secret, tracks, playlists, None));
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

    pub fn query_local(&self, device_id: &str, command: &Value) -> Option<Value> {
        let entry = self.load(device_id)?;
        Some(query_local_entry(&entry, command))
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

    pub fn query_classical(&self, device_id: &str, command: &Value) -> Option<Value> {
        let entry = self.load(device_id)?;
        let idx = self.classical_index(&entry);
        Some(query_classical_index(&entry, &idx, command))
    }
}

// ------------------------------------------------------------------------------------------
// query_local
// ------------------------------------------------------------------------------------------

fn standard_hay(t: &MTrack) -> String {
    format!(
        "{} {} {} {} {} {} {} {}",
        t.title, t.artist, t.album, t.album_artist, t.genre, t.country, t.year, decade_of_year(&t.year)
    )
    .to_lowercase()
}

pub fn query_local_entry(entry: &Entry, command: &Value) -> Value {
    let playlist = util::clip(&util::s(command, "playlist"), 64);
    let query = util::clip(&util::st(command, "query").to_lowercase(), 160);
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
    let include_facets = util::b(command, "includeFacets");
    let category = int_or(command.get("category"), 0);
    let group_key = util::s(command, "group");
    let sort = util::s(command, "sort");
    let offset = int_or(command.get("offset"), 0).clamp(0, 100_000) as usize;
    let limit = int_or(command.get("limit"), 50).clamp(1, 500) as usize;

    let tokens: Vec<&str> = query.split_whitespace().collect();
    let mut tracks: Vec<&Arc<MTrack>> = if !playlist.is_empty() {
        let base: Vec<&Arc<MTrack>> = match entry.playlists.iter().find(|p| p.0 == playlist) {
            None => vec![],
            Some((_, ids)) => ids.iter().filter_map(|id| entry.track(*id)).collect(),
        };
        if tokens.is_empty() {
            base
        } else {
            base.into_iter().filter(|t| {
                let hay = standard_hay(t);
                tokens.iter().all(|tok| hay.contains(tok))
            }).collect()
        }
    } else if !tokens.is_empty() {
        entry
            .tracks
            .iter()
            .zip(entry.search.iter())
            .filter(|(t, hay)| !is_classical(t) && tokens.iter().all(|tok| hay.contains(tok)))
            .map(|(t, _)| t)
            .collect()
    } else {
        entry.tracks.iter().filter(|t| !is_classical(t)).collect()
    };

    if !artist_filter.is_empty() {
        let target = name_key(&artist_filter);
        let af_low = artist_filter.to_lowercase();
        let mut exact = Vec::new();
        let mut partial = Vec::new();
        for t in tracks {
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
            if matched_exact {
                exact.push(t);
            } else if matched_partial {
                partial.push(t);
            }
        }
        tracks = if !exact.is_empty() { exact } else { partial };
    }
    if !genre_filter.is_empty() {
        if genre_filter == "__empty__" {
            tracks.retain(|t| t.genre.trim().is_empty());
        } else {
            let g = genre_filter.to_lowercase();
            let exact: Vec<_> = tracks.iter().filter(|t| t.genre.trim().to_lowercase() == g).cloned().collect();
            tracks = if !exact.is_empty() { exact } else { tracks.into_iter().filter(|t| t.genre.trim().to_lowercase().contains(&g)).collect() };
        }
    }
    if !country_filter.is_empty() {
        let c = country_filter.to_lowercase();
        let exact: Vec<_> = tracks.iter().filter(|t| t.country.trim().to_lowercase() == c).cloned().collect();
        tracks = if !exact.is_empty() { exact } else { tracks.into_iter().filter(|t| t.country.trim().to_lowercase().contains(&c)).collect() };
    }
    if !decade_filter.is_empty() {
        if decade_filter.ends_with('s') || decade_filter == "1960s及以前" {
            tracks.retain(|t| decade_of_year(&t.year) == decade_filter);
        } else {
            tracks.retain(|t| t.year.contains(&decade_filter));
        }
    }

    if category == 1 || (3..=6).contains(&category) {
        if group_key.is_empty() {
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
            let shelf_key = |label: &str, detail: &str, members: &[&Arc<MTrack>]| -> (String, String) {
                if category == 1 {
                    let m: Vec<&MTrack> = members.iter().map(|a| a.as_ref()).collect();
                    let raw_artist = to_simplified(&album_display_artist(&m, detail));
                    let shown = labels::display_album(&to_simplified(label), &raw_artist);
                    (shown.to_lowercase(), labels::display_credit(&raw_artist).to_lowercase())
                } else {
                    (labels::display_credit(&to_simplified(label)).to_lowercase(), detail.to_lowercase())
                }
            };
            let mut keyed: Vec<((String, String), &String)> = order
                .iter()
                .map(|k| {
                    let (l, d, m) = &grouped[k];
                    (shelf_key(l, d, m), k)
                })
                .collect();
            keyed.sort_by(|a, b| a.0.cmp(&b.0));
            let total = keyed.len();
            let start = offset.min(total);
            let page = limit.clamp(1, 120);
            let end = (start + page).min(total);
            let mut result_groups = Vec::new();
            for (_, key) in &keyed[start..end] {
                let (label, detail, members) = &grouped[*key];
                let (title, eff_detail) = if category == 1 {
                    let m: Vec<&MTrack> = members.iter().map(|a| a.as_ref()).collect();
                    let raw_artist = to_simplified(&album_display_artist(&m, detail));
                    (labels::display_album(&to_simplified(label), &raw_artist), labels::display_credit(&raw_artist))
                } else {
                    (labels::display_credit(&to_simplified(label)), detail.clone())
                };
                let mut item = Map::new();
                item.insert("id".into(), json!(key));
                item.insert("title".into(), json!(title));
                item.insert("detail".into(), json!(eff_detail));
                item.insert("count".into(), json!(members.len()));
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
            let mut resp = Map::new();
            resp.insert("groups".into(), Value::Array(result_groups));
            resp.insert("next".into(), if end < total { json!(end) } else { json!(-1) });
            resp.insert("total".into(), json!(total));
            resp.insert("playlists".into(), json!(entry.playlist_names()));
            if offset == 0 || include_facets {
                resp.insert("facets".into(), entry.facets.clone());
            }
            return Value::Object(resp);
        }
        tracks.retain(|t| in_group(t, &group_key, category));
    }

    if !sort.is_empty() && sort != "added" {
        match sort.as_str() {
            "artist" => tracks.sort_by_cached_key(|t| (t.artist.to_lowercase(), t.title.to_lowercase())),
            "album" => tracks.sort_by_cached_key(|t| (t.album.to_lowercase(), t.title.to_lowercase())),
            _ => tracks.sort_by_cached_key(|t| t.title.to_lowercase()),
        }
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
            let mut best: Option<(usize, (usize, i32))> = None;
            for (ci, cl) in clusters.iter().enumerate() {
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
                    clusters.push(Cluster { tracks: uniq, pos, sigs, yr: yr.clone() });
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

pub struct Perf {
    pub album: String,
    pub album_key: String,
    pub performer_line: String,
    pub edition_meta: String,
    pub cover: String,
    art_rank: i32,
    pub tracks: Vec<(Arc<MTrack>, String)>,
    pub duration: i64,
    credits: Vec<Credit>,
}

pub struct Work {
    pub key: String,
    pub title: String,
    source_titles: HashSet<String>,
    pub composer_key: String,
    pub composer: String,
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

pub struct ComposerItem {
    pub key: String,
    pub name: String,
    pub cover: String,
    pub work_count: usize,
    pub track_count: usize,
}

pub struct PerformerItem {
    pub key: String,
    pub name: String,
    pub source_name: String,
    pub role: String,
    pub work_count: usize,
    pub track_count: usize,
}

pub struct AlbumItem {
    pub key: String,
    pub title: String,
    pub composer: String,
    pub composer_key: String,
    pub composer_keys: HashSet<String>,
    pub performer_keys: HashSet<String>,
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
    let refs: Vec<&MTrack> = classical.iter().map(|t| t.as_ref()).collect();
    let mut hints = Hints::new();
    let identities = resolve_classical_identities(&refs, &mut hints);
    let edition_tokens = performance_tokens(&refs);

    struct ComposerB {
        name: String,
        cover: String,
        art_rank: i32,
        works: HashSet<String>,
        track_count: usize,
    }
    struct PerformerB {
        name: String,
        role: String,
        works: HashSet<String>,
        track_count: usize,
    }
    struct AlbumB {
        title: String,
        composers: Vec<String>,
        composer_keys: Vec<String>,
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
                Work {
                    key: wkey.clone(),
                    title: catalogue::display_work(&comp_key, &work_title),
                    source_titles: HashSet::new(),
                    composer_key: comp_key.clone(),
                    composer: comp_label.clone(),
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
                },
            );
        }
        let w = works_map.get_mut(&wkey).unwrap();
        w.source_titles.insert(work_title.clone());
        if art_rank > w.art_rank {
            w.cover = cover.clone();
            w.art_rank = art_rank;
        }
        if !w.performances.contains_key(&album_key) {
            w.perf_order.push(album_key.clone());
            let meta = [t.year.as_str(), t.album.as_str(), t.audio_badge.as_str()]
                .iter()
                .filter(|x| !x.is_empty())
                .cloned()
                .collect::<Vec<_>>()
                .join(" · ");
            w.performances.insert(
                album_key.clone(),
                Perf {
                    album: if t.album.is_empty() { "未知专辑".into() } else { t.album.clone() },
                    album_key: release_key.clone(),
                    performer_line: perf_line.clone(),
                    edition_meta: meta,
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
                performers_map.insert(pk.clone(), PerformerB { name: pname.clone(), role: prole.clone(), works: HashSet::new(), track_count: 0 });
            }
            let p = performers_map.get_mut(pk).unwrap();
            p.works.insert(wkey.clone());
            p.track_count += 1;
        }
        let w_title = w.title.clone();

        if !composers_map.contains_key(&comp_key) {
            composer_order.push(comp_key.clone());
            composers_map.insert(
                comp_key.clone(),
                ComposerB { name: comp_label.clone(), cover: cover.clone(), art_rank, works: HashSet::new(), track_count: 0 },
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
        cb.track_count += 1;

        if !albums_map.contains_key(&release_key) {
            album_order.push(release_key.clone());
            albums_map.insert(
                release_key.clone(),
                AlbumB {
                    title: if t.album.is_empty() { "未知专辑".into() } else { t.album.clone() },
                    composers: vec![],
                    composer_keys: vec![],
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
        if ab.audio_badge.is_empty() && !t.audio_badge.is_empty() {
            ab.audio_badge = t.audio_badge.clone();
        }
        if !comp_label.is_empty() && !ab.composers.contains(&comp_label) {
            ab.composers.push(comp_label.clone());
        }
        if !comp_key.is_empty() && !ab.composer_keys.contains(&comp_key) {
            ab.composer_keys.push(comp_key.clone());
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
            perf_list.push(p);
        }
        perf_list.sort_by(|a, b| b.tracks.len().cmp(&a.tracks.len()).then_with(|| a.album.to_lowercase().cmp(&b.album.to_lowercase())));
        w.movement_count = perf_list.first().map(|p| p.tracks.len()).unwrap_or(0);
        w.version_count = perf_list.len();
        w.performer_line = perf_list.first().map(|p| p.performer_line.clone()).unwrap_or_default();
        let mut sources: Vec<&String> = w.source_titles.iter().collect();
        sources.sort();
        let sources = sources.into_iter().cloned().collect::<Vec<_>>().join(" ");
        let originals = perf_list.iter().flat_map(|p| p.credits.iter().map(|c| c.1.clone())).collect::<Vec<_>>().join(" ");
        w.search_hay = format!("{} {} {} {} {}", w.composer, w.title, sources, w.performer_line, originals).to_lowercase();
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
            Arc::new(ComposerItem { key: k.clone(), name: c.name.clone(), cover: c.cover.clone(), work_count: c.works.len(), track_count: c.track_count })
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
        let hay = format!("{} {} {} {}", a.title, a.composers.join(" "), a.performer_line, a.year).to_lowercase();
        albums.push(Arc::new(AlbumItem {
            key: k.clone(),
            title: a.title,
            composer: comp_str,
            composer_key: a.composer_keys.first().cloned().unwrap_or_default(),
            composer_keys: a.composer_keys.into_iter().collect(),
            performer_keys: a.performer_keys,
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
    ClassicalIndex {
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

pub fn query_classical_index(_entry: &Entry, idx: &ClassicalIndex, command: &Value) -> Value {
    let art = &idx.art_secret;
    let work_key_q = util::s(command, "workKey");
    let album_key = util::s(command, "albumKey");
    let composer_key = util::s(command, "composerKey");
    let performer_key = util::s(command, "performerKey");
    let tab = util::s(command, "tab");
    let query = util::clip(&util::st(command, "query").to_lowercase(), 160);

    if !album_key.is_empty() {
        let a = idx.albums_by_key.get(&album_key).or_else(|| idx.albums_by_key.get(&name_key(&album_key)));
        let Some(a) = a else { return json!({"key": album_key, "title": "未找到专辑", "tracks": []}) };
        return json!({
            "key": a.key, "title": a.title, "composer": a.composer, "composerKey": a.composer_key,
            "performerLine": a.performer_line, "year": a.year, "audioBadge": a.audio_badge, "cover": a.cover,
            "workCount": a.work_count, "duration": a.duration,
            "tracks": a.raw_tracks.iter().map(|(t, ml, wt, wk)| fmt_track(t, ml, art, wt, wk)).collect::<Vec<_>>(),
        });
    }
    if !work_key_q.is_empty() {
        let Some(w) = idx.works_by_key.get(&work_key_q) else {
            return json!({"key": work_key_q, "title": "未找到作品", "composer": "", "performances": []});
        };
        return json!({
            "key": w.key, "title": w.title, "composer": w.composer,
            "performances": w.perf_list.iter().map(|p| json!({
                "album": p.album,
                "albumKey": if p.album_key.is_empty() { name_key(&p.album) } else { p.album_key.clone() },
                "performerLine": p.performer_line, "editionMeta": p.edition_meta, "duration": p.duration, "cover": p.cover,
                "tracks": p.tracks.iter().map(|(t, ml)| fmt_track(t, ml, art, "", "")).collect::<Vec<_>>(),
            })).collect::<Vec<_>>(),
        });
    }
    let mut works: Vec<&Arc<Work>> = idx.works.iter().collect();
    let mut composers: Vec<&Arc<ComposerItem>> = idx.composers.iter().collect();
    let mut performers: Vec<&Arc<PerformerItem>> = idx.performers.iter().collect();
    let mut albums: Vec<&Arc<AlbumItem>> = idx.albums.iter().collect();
    let mut filter_title = String::new();
    if !composer_key.is_empty() {
        works.retain(|w| w.composer_key == composer_key);
        albums.retain(|a| a.composer_keys.contains(&composer_key));
        filter_title = idx.composers_by_key.get(&composer_key).map(|c| c.name.clone()).unwrap_or_else(|| composer_key.clone());
    } else if !performer_key.is_empty() {
        works.retain(|w| w.performer_keys.contains(&performer_key));
        albums.retain(|a| a.performer_keys.contains(&performer_key));
        filter_title = idx.performers_by_key.get(&performer_key).map(|p| p.name.clone()).unwrap_or_else(|| performer_key.clone());
    }
    if !query.is_empty() {
        works.retain(|w| w.search_hay.contains(&query));
        composers.retain(|c| c.name.to_lowercase().contains(&query));
        performers.retain(|p| p.name.to_lowercase().contains(&query) || p.source_name.to_lowercase().contains(&query) || p.role.to_lowercase().contains(&query));
        albums.retain(|a| a.search_hay.contains(&query));
    }
    let filtered = !composer_key.is_empty() || !performer_key.is_empty() || !query.is_empty();
    let need_works = filtered || !["composers", "performers", "albums"].contains(&tab.as_str());
    let work_items: Vec<Value> = if need_works {
        works
            .iter()
            .take(120)
            .map(|w| {
                let primary: &[(Arc<MTrack>, String)] = w.perf_list.first().map(|p| p.tracks.as_slice()).unwrap_or(&[]);
                json!({
                    "key": w.key, "title": w.title, "composer": w.composer, "versionCount": w.version_count,
                    "movementCount": w.movement_count, "performerLine": w.performer_line, "cover": w.cover,
                    "primaryTracks": primary.iter().take(80).map(|(t, ml)| fmt_track(t, ml, art, "", "")).collect::<Vec<_>>(),
                })
            })
            .collect()
    } else {
        vec![]
    };
    let album_items: Vec<Value> = if tab == "albums" || filtered {
        albums
            .iter()
            .map(|a| json!({
                "key": a.key, "title": a.title, "composer": a.composer, "composerKey": a.composer_key,
                "performerLine": a.performer_line, "year": a.year, "audioBadge": a.audio_badge, "cover": a.cover,
                "workCount": a.work_count, "trackCount": a.track_count, "duration": a.duration,
            }))
            .collect()
    } else {
        vec![]
    };
    let mut shuffled = Vec::new();
    if !works.is_empty() {
        let mut pool: Vec<&&Arc<Work>> = works.iter().take(200).collect();
        pool.shuffle(&mut rand::thread_rng());
        'outer: for w in pool {
            let Some(p) = w.perf_list.first() else { continue };
            for (t, ml) in &p.tracks {
                shuffled.push(fmt_track(t, ml, art, "", ""));
                if shuffled.len() >= 40 {
                    break 'outer;
                }
            }
        }
    }
    let composer_json = |c: &&Arc<ComposerItem>| json!({"key": c.key, "name": c.name, "cover": c.cover, "workCount": c.work_count, "trackCount": c.track_count});
    let performer_json = |p: &&Arc<PerformerItem>| {
        json!({"key": p.key, "name": p.name, "sourceName": p.source_name, "role": p.role, "workCount": p.work_count, "trackCount": p.track_count})
    };
    json!({
        "filterTitle": filter_title,
        "stats": {"works": works.len(), "composers": composers.len(), "performers": performers.len(), "albums": albums.len(), "tracks": idx.track_count},
        "composers": if tab.is_empty() || tab == "composers" || !query.is_empty() { composers.iter().take(120).map(composer_json).collect::<Vec<_>>() } else { vec![] },
        "performers": if tab.is_empty() || tab == "performers" || !query.is_empty() { performers.iter().take(120).map(performer_json).collect::<Vec<_>>() } else { vec![] },
        "albums": album_items,
        "works": work_items,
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
            "discSubtitle": self.disc_subtitle,
        })
    }
}
