//! Roon-inspired Classical Hall extras:
//! 1) Per-recording personal listening notes & optional 1–5 star rating persisted in SQLite.
//! 2) Safe, symlink-checked discovery and inline serving of album PDF booklets across
//!    enabled `local`, `webdav`, and `smb` storage sources.

use super::super::drivers::{build_driver, dirname, normalize_rel_path};
use super::Store;
use crate::util::{self, ApiError, ApiResult};
use parking_lot::Mutex;
use rusqlite::{params, OptionalExtension};
use serde_json::{json, Map, Value};
use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::LazyLock;

const MAX_NOTE_CHARS: usize = 1000;
const MAX_BOOKLET_BYTES: u64 = 32 * 1024 * 1024;
const REMOTE_BOOKLET_CACHE_TTL_SECS: i64 = 300;
const REMOTE_BOOKLET_CACHE_MAX_DIRS: usize = 512;

/// Short-lived cache of remote (`webdav`/`smb`) directory PDF listings keyed by `(source_id, rel_dir)`.
static REMOTE_PDF_CACHE: LazyLock<Mutex<HashMap<(String, String), (i64, Vec<(String, u64)>)>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

fn looks_like_disc_folder(name: &str) -> bool {
    let low = name.trim().to_lowercase();
    if low.is_empty() {
        return false;
    }
    let prefixes = ["cd", "disc", "disk", "vol", "volume", "part", "碟", "第"];
    prefixes.iter().any(|p| low.starts_with(p)) && low.chars().any(|c| c.is_ascii_digit())
}

fn url_encode_component(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.as_bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => out.push(*b as char),
            _ => out.push_str(&format!("%{:02X}", b)),
        }
    }
    out
}

fn validate_booklet_filename(filename: &str) -> ApiResult<String> {
    let fname = filename.trim();
    if fname.is_empty()
        || fname.contains('/')
        || fname.contains('\\')
        || fname.contains("..")
        || fname.starts_with('.')
        || !fname.to_lowercase().ends_with(".pdf")
    {
        return util::fail(400, "非法的 PDF 小册子文件名");
    }
    Ok(fname.to_string())
}

struct TrackSourceLoc {
    source_id: String,
    kind: String,
    rel_path: String,
    config: Value,
}

impl Store {
    /// Load personal listening notes for one or more work keys:
    /// returns `{ "<workKey>\0<recordingKey>": { note, rating, updatedAt, updatedBy } }`.
    pub fn classical_recording_notes_map(&self, work_keys: &[&str]) -> Map<String, Value> {
        let mut out = Map::new();
        let db = self.read_db();
        if work_keys.is_empty() {
            return out;
        }
        let ph = vec!["?"; work_keys.len()].join(",");
        let sql = format!(
            "SELECT work_key, recording_key, note, rating, updated_at, updated_by
             FROM classical_recording_notes WHERE work_key IN ({ph})"
        );
        if let Ok(mut st) = db.prepare(&sql) {
            let p: Vec<&dyn rusqlite::ToSql> = work_keys.iter().map(|s| s as &dyn rusqlite::ToSql).collect();
            if let Ok(rows) = st.query_map(p.as_slice(), |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                    r.get::<_, i64>(3)?,
                    r.get::<_, i64>(4)?,
                    r.get::<_, String>(5)?,
                ))
            }) {
                for (wk, rk, note, rating, updated_at, updated_by) in rows.flatten() {
                    out.insert(
                        format!("{wk}\0{rk}"),
                        json!({
                            "note": note,
                            "rating": rating,
                            "updatedAt": updated_at,
                            "updatedBy": updated_by,
                        }),
                    );
                }
            }
        }
        out
    }

    /// List all saved classical recording notes ordered by most recently updated.
    pub fn list_classical_recording_notes(&self) -> Vec<Value> {
        let db = self.read_db();
        let mut out = Vec::new();
        if let Ok(mut st) = db.prepare(
            "SELECT work_key, recording_key, note, rating, updated_at, updated_by
             FROM classical_recording_notes
             ORDER BY updated_at DESC, rating DESC
             LIMIT 500",
        ) {
            if let Ok(rows) = st.query_map([], |r| {
                Ok(json!({
                    "workKey": r.get::<_, String>(0)?,
                    "recordingKey": r.get::<_, String>(1)?,
                    "note": r.get::<_, String>(2)?,
                    "rating": r.get::<_, i64>(3)?,
                    "updatedAt": r.get::<_, i64>(4)?,
                    "updatedBy": r.get::<_, String>(5)?,
                }))
            }) {
                for row in rows.flatten() {
                    out.push(row);
                }
            }
        }
        out
    }

    /// Upsert (or clear when both note is empty and rating is 0) a recording's personal note.
    pub fn set_classical_recording_note(
        &self,
        work_key: &str,
        recording_key: &str,
        note: &str,
        rating: i64,
        actor: &str,
    ) -> ApiResult<Value> {
        let wk = work_key.trim();
        let rk = recording_key.trim();
        if wk.is_empty() || rk.is_empty() {
            return util::fail(400, "缺少 workKey 或 recordingKey");
        }
        let clean_note = util::clip(note.trim(), MAX_NOTE_CHARS);
        let clean_rating = rating.clamp(0, 5);
        let actor_s = if actor.trim().is_empty() { "user" } else { actor.trim() };
        let now = util::now_secs();
        let db = self.db();
        if clean_note.is_empty() && clean_rating == 0 {
            db.execute(
                "DELETE FROM classical_recording_notes WHERE work_key = ? AND recording_key = ?",
                params![wk, rk],
            )?;
        } else {
            db.execute(
                "INSERT INTO classical_recording_notes (work_key, recording_key, note, rating, updated_at, updated_by)
                 VALUES (?, ?, ?, ?, ?, ?)
                 ON CONFLICT(work_key, recording_key) DO UPDATE SET
                   note=excluded.note, rating=excluded.rating, updated_at=excluded.updated_at, updated_by=excluded.updated_by",
                params![wk, rk, clean_note, clean_rating, now, actor_s],
            )?;
        }
        Ok(json!({
            "ok": true,
            "workKey": wk,
            "recordingKey": rk,
            "note": clean_note,
            "rating": clean_rating,
            "updatedAt": now,
            "updatedBy": actor_s,
        }))
    }

    /// Per-user classical recording notes map with backward-compatible fallback to legacy notes
    /// owned by the same user (or unattributed legacy notes for admins).
    pub fn classical_recording_notes_map_for_user(
        &self,
        work_keys: &[&str],
        username: &str,
        is_admin: bool,
    ) -> Map<String, Value> {
        let u = username.trim().to_lowercase();
        if u.is_empty() {
            return self.classical_recording_notes_map(work_keys);
        }
        let mut out = Map::new();
        if work_keys.is_empty() {
            return out;
        }
        let db = self.read_db();
        let ph = vec!["?"; work_keys.len()].join(",");
        // 1. Legacy fallback (only rows attributed to this user, or legacy rows for admin)
        let legacy_sql = format!(
            "SELECT work_key, recording_key, note, rating, updated_at, updated_by
             FROM classical_recording_notes WHERE work_key IN ({ph})"
        );
        if let Ok(mut st) = db.prepare(&legacy_sql) {
            let p: Vec<&dyn rusqlite::ToSql> = work_keys.iter().map(|s| s as &dyn rusqlite::ToSql).collect();
            if let Ok(rows) = st.query_map(p.as_slice(), |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                    r.get::<_, i64>(3)?,
                    r.get::<_, i64>(4)?,
                    r.get::<_, String>(5)?,
                ))
            }) {
                for (wk, rk, note, rating, updated_at, updated_by) in rows.flatten() {
                    let ub = updated_by.trim().to_lowercase();
                    if ub == u || (is_admin && matches!(ub.as_str(), "" | "user" | "mcp" | "backup")) {
                        out.insert(
                            format!("{wk}\0{rk}"),
                            json!({"note": note, "rating": rating, "updatedAt": updated_at, "updatedBy": updated_by}),
                        );
                    }
                }
            }
        }
        // 2. Per-user notes override legacy rows
        let user_sql = format!(
            "SELECT work_key, recording_key, note, rating, updated_at
             FROM user_classical_notes WHERE username = ? AND work_key IN ({ph})"
        );
        if let Ok(mut st) = db.prepare(&user_sql) {
            let mut p: Vec<&dyn rusqlite::ToSql> = Vec::with_capacity(work_keys.len() + 1);
            p.push(&u);
            for wk in work_keys {
                p.push(wk);
            }
            if let Ok(rows) = st.query_map(p.as_slice(), |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                    r.get::<_, i64>(3)?,
                    r.get::<_, i64>(4)?,
                ))
            }) {
                for (wk, rk, note, rating, updated_at) in rows.flatten() {
                    out.insert(
                        format!("{wk}\0{rk}"),
                        json!({"note": note, "rating": rating, "updatedAt": updated_at, "updatedBy": u}),
                    );
                }
            }
        }
        out
    }

    pub fn list_classical_recording_notes_for_user(&self, username: &str, is_admin: bool) -> Vec<Value> {
        let u = username.trim().to_lowercase();
        if u.is_empty() {
            return self.list_classical_recording_notes();
        }
        let db = self.read_db();
        let mut by_key: std::collections::HashMap<(String, String), Value> = std::collections::HashMap::new();
        if let Ok(mut st) = db.prepare(
            "SELECT work_key, recording_key, note, rating, updated_at, updated_by
             FROM classical_recording_notes ORDER BY updated_at DESC, rating DESC LIMIT 500",
        ) {
            if let Ok(rows) = st.query_map([], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                    r.get::<_, i64>(3)?,
                    r.get::<_, i64>(4)?,
                    r.get::<_, String>(5)?,
                ))
            }) {
                for (wk, rk, note, rating, updated_at, updated_by) in rows.flatten() {
                    let ub = updated_by.trim().to_lowercase();
                    if ub == u || (is_admin && matches!(ub.as_str(), "" | "user" | "mcp" | "backup")) {
                        by_key.insert(
                            (wk.clone(), rk.clone()),
                            json!({"workKey": wk, "recordingKey": rk, "note": note, "rating": rating, "updatedAt": updated_at, "updatedBy": updated_by}),
                        );
                    }
                }
            }
        }
        if let Ok(mut st) = db.prepare(
            "SELECT work_key, recording_key, note, rating, updated_at
             FROM user_classical_notes WHERE username = ? ORDER BY updated_at DESC, rating DESC LIMIT 500",
        ) {
            if let Ok(rows) = st.query_map([&u], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                    r.get::<_, i64>(3)?,
                    r.get::<_, i64>(4)?,
                ))
            }) {
                for (wk, rk, note, rating, updated_at) in rows.flatten() {
                    by_key.insert(
                        (wk.clone(), rk.clone()),
                        json!({"workKey": wk, "recordingKey": rk, "note": note, "rating": rating, "updatedAt": updated_at, "updatedBy": u}),
                    );
                }
            }
        }
        let mut out: Vec<Value> = by_key.into_values().collect();
        out.sort_by(|a, b| util::i(b, "updatedAt", 0).cmp(&util::i(a, "updatedAt", 0)).then_with(|| util::i(b, "rating", 0).cmp(&util::i(a, "rating", 0))));
        out.truncate(500);
        out
    }

    pub fn set_classical_recording_note_for_user(
        &self,
        work_key: &str,
        recording_key: &str,
        note: &str,
        rating: i64,
        username: &str,
        is_admin: bool,
    ) -> ApiResult<Value> {
        let u = username.trim().to_lowercase();
        if u.is_empty() {
            return self.set_classical_recording_note(work_key, recording_key, note, rating, "user");
        }
        let wk = work_key.trim();
        let rk = recording_key.trim();
        if wk.is_empty() || rk.is_empty() {
            return util::fail(400, "缺少 workKey 或 recordingKey");
        }
        let clean_note = util::clip(note.trim(), MAX_NOTE_CHARS);
        let clean_rating = rating.clamp(0, 5);
        let now = util::now_secs();
        let db = self.db();
        if clean_note.is_empty() && clean_rating == 0 {
            db.execute(
                "DELETE FROM user_classical_notes WHERE username = ? AND work_key = ? AND recording_key = ?",
                params![&u, wk, rk],
            )?;
            if is_admin {
                db.execute(
                    "DELETE FROM classical_recording_notes WHERE work_key = ? AND recording_key = ? AND (lower(updated_by) = ? OR updated_by = '' OR lower(updated_by) = 'user')",
                    params![wk, rk, &u],
                )?;
            }
        } else {
            db.execute(
                "INSERT INTO user_classical_notes (username, work_key, recording_key, note, rating, updated_at)
                 VALUES (?, ?, ?, ?, ?, ?)
                 ON CONFLICT(username, work_key, recording_key) DO UPDATE SET
                   note=excluded.note, rating=excluded.rating, updated_at=excluded.updated_at",
                params![&u, wk, rk, clean_note, clean_rating, now],
            )?;
            if is_admin {
                db.execute(
                    "INSERT INTO classical_recording_notes (work_key, recording_key, note, rating, updated_at, updated_by)
                     VALUES (?, ?, ?, ?, ?, ?)
                     ON CONFLICT(work_key, recording_key) DO UPDATE SET
                       note=excluded.note, rating=excluded.rating, updated_at=excluded.updated_at, updated_by=excluded.updated_by",
                    params![wk, rk, clean_note, clean_rating, now, &u],
                )?;
            }
        }
        Ok(json!({
            "ok": true,
            "workKey": wk,
            "recordingKey": rk,
            "note": clean_note,
            "rating": clean_rating,
            "updatedAt": now,
            "updatedBy": u,
        }))
    }

    fn track_source_location(&self, track_id: i64) -> Option<TrackSourceLoc> {
        if track_id >= 0 {
            return None;
        }
        let db = self.read_db();
        let row: Option<(String, String, String, String)> = db
            .query_row(
                "SELECT s.id, s.kind, st.rel_path, s.config_json
                 FROM source_tracks st
                 JOIN sources s ON s.id = st.source_id
                 WHERE st.id = ? AND s.enabled = 1",
                [track_id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )
            .optional()
            .ok()
            .flatten();
        let (source_id, kind, rel_path, cfg_s) = row?;
        let config = util::parse_json_or(&cfg_s, json!({}));
        Some(TrackSourceLoc { source_id, kind, rel_path, config })
    }

    fn local_dir_and_root_from_loc(loc: &TrackSourceLoc) -> Option<(PathBuf, PathBuf)> {
        if loc.kind != "local" {
            return None;
        }
        let root_str = util::st(&loc.config, "path");
        if root_str.is_empty() {
            return None;
        }
        let canon_root = std::fs::canonicalize(Path::new(&root_str)).ok()?;
        let rel_clean = loc.rel_path.trim_start_matches(['/', '\\']);
        let full = canon_root.join(rel_clean);
        let dir = full.parent()?.to_path_buf();
        let canon_dir = std::fs::canonicalize(&dir).ok()?;
        if !canon_dir.starts_with(&canon_root) {
            return None;
        }
        Some((canon_dir, canon_root))
    }

    fn list_remote_pdfs_cached(&self, loc: &TrackSourceLoc, rel_dir: &str) -> Vec<(String, u64)> {
        let now = util::now_secs();
        let key = (loc.source_id.clone(), rel_dir.to_string());
        {
            let cache = REMOTE_PDF_CACHE.lock();
            if let Some((ts, cached)) = cache.get(&key) {
                if now - *ts < REMOTE_BOOKLET_CACHE_TTL_SECS {
                    return cached.clone();
                }
            }
        }
        let mut found: Vec<(String, u64)> = Vec::new();
        if let Ok(drv) = build_driver(&loc.kind, &loc.config) {
            if let Ok(entries) = drv.list_dir(rel_dir) {
                for e in entries {
                    if e.is_dir || e.name.starts_with('.') || !e.name.to_lowercase().ends_with(".pdf") {
                        continue;
                    }
                    let sz = e.size.max(0) as u64;
                    if sz > MAX_BOOKLET_BYTES {
                        continue;
                    }
                    found.push((e.name, sz));
                }
                found.sort_by(|a, b| a.0.to_lowercase().cmp(&b.0.to_lowercase()));
            }
        }
        let mut cache = REMOTE_PDF_CACHE.lock();
        if cache.len() >= REMOTE_BOOKLET_CACHE_MAX_DIRS {
            cache.retain(|_, (ts, _)| now - *ts < REMOTE_BOOKLET_CACHE_TTL_SECS);
            if cache.len() >= REMOTE_BOOKLET_CACHE_MAX_DIRS {
                cache.clear();
            }
        }
        cache.insert(key, (now, found.clone()));
        found
    }

    /// Discover PDF booklets residing alongside the given track IDs (and parent folder for CD1/CD2 box sets)
    /// across enabled `local`, `webdav`, and `smb` storage sources.
    pub fn discover_local_booklets(&self, track_ids: &[i64]) -> Vec<Value> {
        let mut out = Vec::new();
        let mut seen_local_paths: HashSet<PathBuf> = HashSet::new();
        let mut seen_local_dirs: HashSet<PathBuf> = HashSet::new();
        let mut seen_remote_dirs: HashSet<(String, String)> = HashSet::new();
        let mut seen_remote_files: HashSet<(String, String)> = HashSet::new();
        let mut remote_dir_probes = 0usize;

        for &tid in track_ids.iter().take(12) {
            let Some(loc) = self.track_source_location(tid) else {
                continue;
            };
            if loc.kind == "local" {
                let Some((dir, root)) = Self::local_dir_and_root_from_loc(&loc) else {
                    continue;
                };
                let mut candidates: Vec<(PathBuf, &'static str)> = Vec::new();
                if seen_local_dirs.insert(dir.clone()) {
                    candidates.push((dir.clone(), "dir"));
                }
                if let Some(dir_name) = dir.file_name().and_then(|s| s.to_str()) {
                    if looks_like_disc_folder(dir_name) {
                        if let Some(parent) = dir.parent() {
                            if let Ok(canon_parent) = std::fs::canonicalize(parent) {
                                if canon_parent.starts_with(&root)
                                    && canon_parent != root
                                    && seen_local_dirs.insert(canon_parent.clone())
                                {
                                    candidates.push((canon_parent, "parent"));
                                }
                            }
                        }
                    }
                }
                for (folder, scope) in candidates {
                    let Ok(rd) = std::fs::read_dir(&folder) else {
                        continue;
                    };
                    let mut entries: Vec<(String, PathBuf, u64)> = Vec::new();
                    for entry in rd.flatten() {
                        let fname = entry.file_name().to_string_lossy().to_string();
                        if !fname.to_lowercase().ends_with(".pdf") || fname.starts_with('.') {
                            continue;
                        }
                        let Ok(canon_file) = std::fs::canonicalize(entry.path()) else {
                            continue;
                        };
                        if !canon_file.starts_with(&root) {
                            continue;
                        }
                        let Ok(meta) = std::fs::metadata(&canon_file) else {
                            continue;
                        };
                        if !meta.is_file() || meta.len() == 0 || meta.len() > MAX_BOOKLET_BYTES {
                            continue;
                        }
                        if seen_local_paths.insert(canon_file.clone()) {
                            entries.push((fname, canon_file, meta.len()));
                        }
                    }
                    entries.sort_by(|a, b| a.0.to_lowercase().cmp(&b.0.to_lowercase()));
                    for (fname, _, size) in entries {
                        let encoded = url_encode_component(&fname);
                        out.push(json!({
                            "trackId": tid,
                            "name": fname,
                            "scope": scope,
                            "size": size,
                            "sourceKind": "local",
                            "url": format!("/api/booklet/{tid}?file={encoded}&scope={scope}"),
                        }));
                        if out.len() >= 12 {
                            return out;
                        }
                    }
                }
            } else if loc.kind == "webdav" || loc.kind == "smb" {
                // Cap remote PROPFIND/SMB directory probes per request to keep Work Detail snappy
                if remote_dir_probes >= 4 {
                    continue;
                }
                let Ok(norm_rel) = normalize_rel_path(&loc.rel_path) else {
                    continue;
                };
                let rel_dir = dirname(&norm_rel).to_string();
                let mut candidates: Vec<(String, &'static str)> = Vec::new();
                if seen_remote_dirs.insert((loc.source_id.clone(), rel_dir.clone())) {
                    candidates.push((rel_dir.clone(), "dir"));
                }
                let dir_leaf = rel_dir.rsplit('/').next().unwrap_or("");
                if !rel_dir.is_empty() && looks_like_disc_folder(dir_leaf) {
                    let parent_dir = dirname(&rel_dir).to_string();
                    if !parent_dir.is_empty() && seen_remote_dirs.insert((loc.source_id.clone(), parent_dir.clone())) {
                        candidates.push((parent_dir, "parent"));
                    }
                }
                for (folder, scope) in candidates {
                    if remote_dir_probes >= 4 {
                        break;
                    }
                    remote_dir_probes += 1;
                    for (fname, size) in self.list_remote_pdfs_cached(&loc, &folder) {
                        let rel_file = if folder.is_empty() {
                            fname.clone()
                        } else {
                            format!("{folder}/{fname}")
                        };
                        if !seen_remote_files.insert((loc.source_id.clone(), rel_file)) {
                            continue;
                        }
                        let encoded = url_encode_component(&fname);
                        out.push(json!({
                            "trackId": tid,
                            "name": fname,
                            "scope": scope,
                            "size": size,
                            "sourceKind": loc.kind,
                            "url": format!("/api/booklet/{tid}?file={encoded}&scope={scope}"),
                        }));
                        if out.len() >= 12 {
                            return out;
                        }
                    }
                }
            }
        }
        out
    }

    /// Resolve a requested local PDF booklet safely inside the track's local storage source root.
    pub fn resolve_local_booklet(&self, track_id: i64, filename: &str, scope: &str) -> ApiResult<(PathBuf, String)> {
        let fname = validate_booklet_filename(filename)?;
        let Some(loc) = self.track_source_location(track_id) else {
            return util::fail(404, "未找到对应的曲目或存储源");
        };
        let Some((dir, root)) = Self::local_dir_and_root_from_loc(&loc) else {
            return util::fail(404, "未找到对应的本地曲目或存储源");
        };
        let folder = if scope == "parent" {
            let Some(p) = dir.parent() else {
                return util::fail(404, "上级目录不可用");
            };
            let canon_p = std::fs::canonicalize(p).map_err(|_| ApiError::new(404, "上级目录不存在"))?;
            if !canon_p.starts_with(&root) || canon_p == root {
                return util::fail(403, "越权目录访问被拒绝");
            }
            canon_p
        } else {
            dir
        };
        let target = folder.join(&fname);
        let canon_target = std::fs::canonicalize(&target).map_err(|_| ApiError::new(404, "未找到 PDF 小册子文件"))?;
        if !canon_target.starts_with(&root) {
            return util::fail(403, "禁止访问存储源目录之外的文件");
        }
        let meta = std::fs::metadata(&canon_target).map_err(|_| ApiError::new(404, "无法读取 PDF 文件"))?;
        if !meta.is_file() || meta.len() == 0 || meta.len() > MAX_BOOKLET_BYTES {
            return util::fail(400, "PDF 文件无效或超过 32 MB 上限");
        }
        Ok((canon_target, fname))
    }

    /// Read PDF booklet bytes safely across `local`, `webdav`, and `smb` enabled storage sources.
    pub fn read_booklet_bytes(&self, track_id: i64, filename: &str, scope: &str) -> ApiResult<(Vec<u8>, String)> {
        let fname = validate_booklet_filename(filename)?;
        let Some(loc) = self.track_source_location(track_id) else {
            return util::fail(404, "未找到对应的曲目或存储源");
        };
        if loc.kind == "local" {
            let (pdf_path, clean) = self.resolve_local_booklet(track_id, &fname, scope)?;
            let bytes = std::fs::read(&pdf_path).map_err(|_| ApiError::new(404, "无法读取 PDF 文件"))?;
            return Ok((bytes, clean));
        }
        if loc.kind == "webdav" || loc.kind == "smb" {
            let norm_rel = normalize_rel_path(&loc.rel_path).map_err(|_| ApiError::new(400, "曲目路径非法"))?;
            let rel_dir = dirname(&norm_rel).to_string();
            let target_dir = if scope == "parent" {
                let p = dirname(&rel_dir).to_string();
                if rel_dir.is_empty() || p.is_empty() {
                    return util::fail(403, "越权目录访问被拒绝");
                }
                p
            } else {
                rel_dir
            };
            let rel_file = if target_dir.is_empty() {
                fname.clone()
            } else {
                format!("{target_dir}/{fname}")
            };
            let norm_target = normalize_rel_path(&rel_file).map_err(|_| ApiError::new(400, "非法的 PDF 路径"))?;
            let drv = build_driver(&loc.kind, &loc.config).map_err(|e| ApiError::new(502, e.to_string()))?;
            let bytes = drv
                .read_bytes(&norm_target, MAX_BOOKLET_BYTES as usize)
                .map_err(|e| ApiError::new(404, format!("无法读取远程 PDF 小册子: {e}")))?;
            if bytes.is_empty() {
                return util::fail(404, "PDF 文件为空");
            }
            return Ok((bytes, fname));
        }
        util::fail(400, "该存储源类型不支持小册子读取")
    }
}
