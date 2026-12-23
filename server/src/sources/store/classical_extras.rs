//! Roon-inspired Classical Hall extras:
//! 1) Per-recording personal listening notes & optional 1–5 star rating persisted in SQLite.
//! 2) Safe, symlink-checked discovery and inline serving of local album PDF booklets.

use super::Store;
use crate::util::{self, ApiResult};
use rusqlite::{params, OptionalExtension};
use serde_json::{json, Map, Value};
use std::collections::HashSet;
use std::path::{Path, PathBuf};

const MAX_NOTE_CHARS: usize = 1000;
const MAX_BOOKLET_BYTES: u64 = 32 * 1024 * 1024;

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

    fn local_track_dir_and_root(&self, track_id: i64) -> Option<(PathBuf, PathBuf)> {
        if track_id >= 0 {
            return None;
        }
        let db = self.read_db();
        let row: Option<(String, String)> = db
            .query_row(
                "SELECT st.rel_path, s.config_json
                 FROM source_tracks st
                 JOIN sources s ON s.id = st.source_id
                 WHERE st.id = ? AND s.enabled = 1 AND s.kind = 'local'",
                [track_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()
            .ok()
            .flatten();
        let (rel_path, cfg_s) = row?;
        let cfg = util::parse_json_or(&cfg_s, json!({}));
        let root_str = util::st(&cfg, "path");
        if root_str.is_empty() {
            return None;
        }
        let canon_root = std::fs::canonicalize(Path::new(&root_str)).ok()?;
        let rel_clean = rel_path.trim_start_matches(['/', '\\']);
        let full = canon_root.join(rel_clean);
        let dir = full.parent()?.to_path_buf();
        let canon_dir = std::fs::canonicalize(&dir).ok()?;
        if !canon_dir.starts_with(&canon_root) {
            return None;
        }
        Some((canon_dir, canon_root))
    }

    /// Discover local PDF booklets residing alongside the given track IDs (and parent folder for CD1/CD2 box sets).
    pub fn discover_local_booklets(&self, track_ids: &[i64]) -> Vec<Value> {
        let mut out = Vec::new();
        let mut seen_paths: HashSet<PathBuf> = HashSet::new();
        let mut seen_dirs: HashSet<PathBuf> = HashSet::new();

        for &tid in track_ids.iter().take(12) {
            let Some((dir, root)) = self.local_track_dir_and_root(tid) else {
                continue;
            };
            let mut candidates: Vec<(PathBuf, &'static str)> = Vec::new();
            if seen_dirs.insert(dir.clone()) {
                candidates.push((dir.clone(), "dir"));
            }
            if let Some(dir_name) = dir.file_name().and_then(|s| s.to_str()) {
                if looks_like_disc_folder(dir_name) {
                    if let Some(parent) = dir.parent() {
                        if let Ok(canon_parent) = std::fs::canonicalize(parent) {
                            if canon_parent.starts_with(&root) && canon_parent != root && seen_dirs.insert(canon_parent.clone()) {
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
                    if seen_paths.insert(canon_file.clone()) {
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
                        "url": format!("/api/booklet/{tid}?file={encoded}&scope={scope}"),
                    }));
                    if out.len() >= 12 {
                        return out;
                    }
                }
            }
        }
        out
    }

    /// Resolve a requested PDF booklet safely inside the track's local storage source root.
    pub fn resolve_local_booklet(&self, track_id: i64, filename: &str, scope: &str) -> ApiResult<(PathBuf, String)> {
        let fname = filename.trim();
        if fname.is_empty()
            || fname.contains('/')
            || fname.contains('\\')
            || fname.contains("..")
            || !fname.to_lowercase().ends_with(".pdf")
        {
            return util::fail(400, "非法的 PDF 小册子文件名");
        }
        let Some((dir, root)) = self.local_track_dir_and_root(track_id) else {
            return util::fail(404, "未找到对应的本地曲目或存储源");
        };
        let folder = if scope == "parent" {
            let Some(p) = dir.parent() else {
                return util::fail(404, "上级目录不可用");
            };
            let canon_p = std::fs::canonicalize(p).map_err(|_| util::ApiError::new(404, "上级目录不存在"))?;
            if !canon_p.starts_with(&root) || canon_p == root {
                return util::fail(403, "越权目录访问被拒绝");
            }
            canon_p
        } else {
            dir
        };
        let target = folder.join(fname);
        let canon_target = std::fs::canonicalize(&target).map_err(|_| util::ApiError::new(404, "未找到 PDF 小册子文件"))?;
        if !canon_target.starts_with(&root) {
            return util::fail(403, "禁止访问存储源目录之外的文件");
        }
        let meta = std::fs::metadata(&canon_target).map_err(|_| util::ApiError::new(404, "无法读取 PDF 文件"))?;
        if !meta.is_file() || meta.len() == 0 || meta.len() > MAX_BOOKLET_BYTES {
            return util::fail(400, "PDF 文件无效或超过 32 MB 上限");
        }
        Ok((canon_target, fname.to_string()))
    }
}
