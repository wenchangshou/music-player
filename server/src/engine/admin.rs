//! Admin console back end: overview, storage breakdown, library statistics and track table,
//! metadata editing, lossless verification, release radar and the `/admin/api/action` router.

use super::{Engine, DEFAULT_SESSION_KEY};
use crate::mirror::{heur::infer_region, MTrack};
use crate::probe;
use crate::sources::DEVICE_ID;
use crate::text::rx;
use crate::util::{self, ApiError, ApiResult};
use regex::Regex;
use rusqlite::OptionalExtension;
use serde_json::{json, Map, Value};
use std::collections::{HashMap, HashSet};
use std::io::{Read, Write};
use std::path::Path;
use std::sync::{Arc, LazyLock};
use std::time::Duration;

static ARTIST_SPLIT: LazyLock<Regex> = LazyLock::new(|| rx(r"(?i)\s*(?:~|;|；|、|/|\bfeat\.?|\bft\.)\s*"));
static ALBUM_KEY: LazyLock<Regex> = LazyLock::new(|| rx(r"[^a-z0-9\x{4e00}-\x{9fff}]+"));
static YEAR: LazyLock<Regex> = LazyLock::new(|| rx(r"(19|20)\d{2}"));

// Keep the read/merge/write within a single write transaction so another
// editor or ingestion connection cannot lose fields between the two steps.
fn patch_track_metadata(db: &mut rusqlite::Connection, tid: i64, body: &Value) -> ApiResult<Map<String, Value>> {
    let tx = db.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
    let raw: Option<String> = tx.query_row("SELECT meta_json FROM source_tracks WHERE id=?", [tid], |r| r.get(0)).optional()?;
    let raw = raw.ok_or_else(|| ApiError::not_found("找不到该曲目"))?;
    let value: Value = serde_json::from_str(&raw).map_err(|_| ApiError::internal("曲目元数据损坏，未保存更改"))?;
    let mut meta = value.as_object().cloned().ok_or_else(|| ApiError::internal("曲目元数据格式无效，未保存更改"))?;
    let fields = ["title", "artist", "album", "albumArtist", "genre", "country", "year", "composer", "work", "part", "conductor", "ensemble"];
    if let Some(expected) = body.get("expected") {
        let expected = expected.as_object().ok_or_else(|| ApiError::bad("expected 必须是对象"))?;
        for f in fields {
            if body.get(f).is_some_and(|v| !v.is_null()) {
                let original = expected.get(f).ok_or_else(|| ApiError::bad(format!("expected 缺少字段 {f} 的原值")))?;
                let original = if original.is_null() { "" } else {
                    original.as_str().ok_or_else(|| ApiError::bad(format!("expected.{f} 必须是字符串或 null")))?
                };
                if util::st(&value, f) != original {
                    return Err(ApiError::new(409, format!("字段 {f} 已被修改，请刷新后重试")));
                }
            }
        }
    }
    for f in fields {
        if let Some(v) = body.get(f).filter(|v| !v.is_null()) {
            meta.insert(f.into(), json!(util::py_str(v).trim()));
        }
    }
    let encoded = serde_json::to_string(&meta).map_err(|e| ApiError::internal(e.to_string()))?;
    let changed = tx.execute("UPDATE source_tracks SET meta_json=?, tags_enriched=1 WHERE id=?", rusqlite::params![encoded, tid])?;
    if changed != 1 { return util::fail(404, "找不到该曲目"); }
    tx.commit()?;
    Ok(meta)
}

// Apply only explicitly reviewed fields in enabled classical sources. A single
// immediate transaction makes stale snapshots and write errors all-or-nothing.
fn patch_classical_batch(db: &mut rusqlite::Connection, body: &Value) -> ApiResult<Vec<i64>> {
    const FIELDS: &[&str] = &["composer", "work", "part", "album", "albumArtist", "conductor", "ensemble"];
    const APPROVED_ROOTS: &[&str] = &["/music/music/Classical", "/music/music/索尼精选/古典", "/music/music/Classical3"];
    let items = body.get("items").and_then(Value::as_array).ok_or_else(|| ApiError::bad("items 必须是数组"))?;
    if items.is_empty() || items.len() > 200 { return util::fail(400, "请选择 1 到 200 条曲目"); }
    let tx = db.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
    let mut ids = Vec::with_capacity(items.len());
    let mut seen = HashSet::new();
    for item in items {
        let obj = item.as_object().ok_or_else(|| ApiError::bad("每个项目必须是对象"))?;
        if obj.keys().any(|k| !["id", "sourceId", "fields", "expected"].contains(&k.as_str())) {
            return util::fail(400, "项目包含不支持的参数");
        }
        // Stable source track IDs can be negative; zero is reserved as missing.
        let id = item.get("id").and_then(Value::as_i64).filter(|id| *id != 0).ok_or_else(|| ApiError::bad("曲目 ID 必须是非零整数"))?;
        let source = item.get("sourceId").and_then(Value::as_str).filter(|s| !s.is_empty() && s.trim() == *s).ok_or_else(|| ApiError::bad("必须指定 sourceId"))?;
        if !seen.insert(id) { return util::fail(400, "批次包含重复曲目 ID"); }
        let fields = item.get("fields").and_then(Value::as_object).filter(|m| !m.is_empty()).ok_or_else(|| ApiError::bad("fields 必须是非空对象"))?;
        let expected = item.get("expected").and_then(Value::as_object).ok_or_else(|| ApiError::bad("expected 必须是对象"))?;
        if fields.keys().any(|k| !FIELDS.contains(&k.as_str())) || expected.len() != fields.len() || expected.keys().any(|k| !fields.contains_key(k)) {
            return util::fail(400, "字段或对应原值无效");
        }
        let found: Option<(String, String)> = tx.query_row(
            "SELECT t.meta_json, s.config_json FROM source_tracks t JOIN sources s ON s.id=t.source_id WHERE t.id=?1 AND t.source_id=?2 AND s.enabled=1 AND s.library_type='classical' AND s.kind='local'",
            rusqlite::params![id, source], |r| Ok((r.get(0)?, r.get(1)?))).optional()?;
        let (raw, config) = found.ok_or_else(|| ApiError::not_found("找不到指定古典来源中的曲目"))?;
        let source_config: Value = serde_json::from_str(&config).map_err(|_| ApiError::bad("来源配置无效，批次未保存"))?;
        let path = source_config.get("path").and_then(Value::as_str).ok_or_else(|| ApiError::bad("来源路径无效，批次未保存"))?;
        if !APPROVED_ROOTS.contains(&path) { return util::fail(403, "来源不在授权的古典目录内，批次未保存"); }
        let value: Value = serde_json::from_str(&raw).map_err(|_| ApiError::internal("曲目元数据损坏，批次未保存"))?;
        let mut meta = value.as_object().cloned().ok_or_else(|| ApiError::internal("曲目元数据格式无效，批次未保存"))?;
        for (field, new_value) in fields {
            let new_value = new_value.as_str().ok_or_else(|| ApiError::bad("字段新值必须是字符串"))?;
            let old = expected.get(field).ok_or_else(|| ApiError::bad("缺少字段原值"))?;
            let old = if old.is_null() { "" } else { old.as_str().ok_or_else(|| ApiError::bad("字段原值必须是字符串或 null"))? };
            if util::st(&value, field) != old { return Err(ApiError::new(409, format!("曲目 {id} 字段 {field} 已被修改，批次未保存"))); }
            meta.insert(field.clone(), json!(new_value.trim()));
        }
        let encoded = serde_json::to_string(&meta).map_err(|e| ApiError::internal(e.to_string()))?;
        if tx.execute("UPDATE source_tracks SET meta_json=?1, tags_enriched=1 WHERE id=?2 AND source_id=?3", rusqlite::params![encoded,id,source])? != 1 {
            return util::fail(404, "找不到指定曲目，批次未保存");
        }
        ids.push(id);
    }
    tx.commit()?;
    Ok(ids)
}

/// Reviewed atomic batch index editor for ANY enabled classical source (local / WebDAV / SMB).
/// Enforces optimistic locking (`expected`) on every edited field and never touches source audio files.
fn patch_classical_reviewed_batch(db: &mut rusqlite::Connection, body: &Value) -> ApiResult<Vec<i64>> {
    const FIELDS: &[&str] = &["composer", "work", "part", "album", "albumArtist", "conductor", "ensemble"];
    let items = body.get("items").and_then(Value::as_array).ok_or_else(|| ApiError::bad("items 必须是数组"))?;
    if items.is_empty() || items.len() > 200 {
        return util::fail(400, "请选择 1 到 200 条曲目");
    }
    let tx = db.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
    let mut ids = Vec::with_capacity(items.len());
    let mut seen = HashSet::new();
    for item in items {
        let obj = item.as_object().ok_or_else(|| ApiError::bad("每个项目必须是对象"))?;
        if obj.keys().any(|k| !["id", "sourceId", "fields", "expected"].contains(&k.as_str())) {
            return util::fail(400, "项目包含不支持的参数");
        }
        let id = item.get("id").and_then(Value::as_i64).filter(|id| *id != 0).ok_or_else(|| ApiError::bad("曲目 ID 必须是非零整数"))?;
        let source = item.get("sourceId").and_then(Value::as_str).filter(|s| !s.is_empty() && s.trim() == *s).ok_or_else(|| ApiError::bad("必须指定 sourceId"))?;
        if !seen.insert(id) {
            return util::fail(400, "批次包含重复曲目 ID");
        }
        let fields = item.get("fields").and_then(Value::as_object).filter(|m| !m.is_empty()).ok_or_else(|| ApiError::bad("fields 必须是非空对象"))?;
        let expected = item.get("expected").and_then(Value::as_object).ok_or_else(|| ApiError::bad("expected 必须是对象"))?;
        if fields.keys().any(|k| !FIELDS.contains(&k.as_str())) || expected.len() != fields.len() || expected.keys().any(|k| !fields.contains_key(k)) {
            return util::fail(400, "字段或对应原值无效");
        }
        let found: Option<String> = tx.query_row(
            "SELECT t.meta_json FROM source_tracks t JOIN sources s ON s.id=t.source_id WHERE t.id=?1 AND t.source_id=?2 AND s.enabled=1 AND s.library_type='classical'",
            rusqlite::params![id, source],
            |r| r.get(0),
        ).optional()?;
        let raw = found.ok_or_else(|| ApiError::not_found("找不到指定启用古典来源中的曲目"))?;
        let value: Value = serde_json::from_str(&raw).map_err(|_| ApiError::internal("曲目元数据损坏，批次未保存"))?;
        let mut meta = value.as_object().cloned().ok_or_else(|| ApiError::internal("曲目元数据格式无效，批次未保存"))?;
        for (field, new_value) in fields {
            let new_value = new_value.as_str().ok_or_else(|| ApiError::bad("字段新值必须是字符串"))?;
            let old = expected.get(field).ok_or_else(|| ApiError::bad("缺少字段原值"))?;
            let old = if old.is_null() { "" } else { old.as_str().ok_or_else(|| ApiError::bad("字段原值必须是字符串或 null"))? };
            if util::st(&value, field) != old {
                return Err(ApiError::new(409, format!("曲目 {id} 字段 {field} 已被修改，批次未保存")));
            }
            meta.insert(field.clone(), json!(new_value.trim()));
        }
        let encoded = serde_json::to_string(&meta).map_err(|e| ApiError::internal(e.to_string()))?;
        if tx.execute("UPDATE source_tracks SET meta_json=?1, tags_enriched=1 WHERE id=?2 AND source_id=?3", rusqlite::params![encoded, id, source])? != 1 {
            return util::fail(404, "找不到指定曲目，批次未保存");
        }
        ids.push(id);
    }
    tx.commit()?;
    Ok(ids)
}

/// `_infer_region(meta)` for a raw `meta_json` dict.
pub fn region_of_meta(meta: &Value) -> String {
    let explicit = util::or(util::s(meta, "country"), &util::s(meta, "region"));
    let t = MTrack {
        title: util::s(meta, "title"),
        artist: util::s(meta, "artist"),
        album: util::s(meta, "album"),
        album_artist: util::s(meta, "albumArtist"),
        genre: util::s(meta, "genre"),
        country_explicit: explicit,
        ..Default::default()
    };
    infer_region(&t)
}

fn dir_stats(dir: &Path) -> Value {
    fn walk(p: &Path, files: &mut u64, bytes: &mut u64) {
        if let Ok(rd) = std::fs::read_dir(p) {
            for e in rd.flatten() {
                let path = e.path();
                if let Ok(m) = e.metadata() {
                    if m.is_dir() {
                        walk(&path, files, bytes);
                    } else if m.is_file() {
                        let n = e.file_name().to_string_lossy().into_owned();
                        if !n.ends_with(".part") && !n.ends_with(".tmp") {
                            *files += 1;
                            *bytes += m.len();
                        }
                    }
                }
            }
        }
    }
    let (mut f, mut b) = (0, 0);
    walk(dir, &mut f, &mut b);
    json!({"files": f, "bytes": b, "dir": dir.to_string_lossy()})
}

fn clean_ids(ids: &[Value]) -> Vec<i64> {
    ids.iter()
        .filter_map(|x| match x {
            Value::Number(n) => n.as_i64().or_else(|| n.as_f64().map(|f| f as i64)),
            Value::String(s) => s.trim().parse().ok(),
            Value::Bool(b) => Some(*b as i64),
            _ => None,
        })
        .collect()
}

impl Engine {
    pub fn storage_breakdown(&self) -> Value {
        let d = &self.store.data_dir;
        let audio = self.cache.stats();
        let ext = dir_stats(&d.join("ext_art_cache"));
        let mirror = dir_stats(&d.join("mirror_artwork"));
        let staging = dir_stats(&d.join("dl_staging"));
        let (mut db_files, mut db_bytes) = (0u64, 0u64);
        if let Ok(rd) = std::fs::read_dir(d) {
            for e in rd.flatten() {
                let n = e.file_name().to_string_lossy().into_owned();
                if n.contains(".sqlite3") {
                    if let Some(m) = e.metadata().ok().filter(|m| m.is_file()) {
                        db_files += 1;
                        db_bytes += m.len();
                    }
                }
            }
        }
        let total = util::i(&audio, "bytes", 0) + util::i(&ext, "bytes", 0) + util::i(&mirror, "bytes", 0) + util::i(&staging, "bytes", 0) + db_bytes as i64;
        json!({"audioCache": audio, "extArtCache": ext, "mirrorArt": mirror, "dlStaging": staging, "databases": {"files": db_files, "bytes": db_bytes}, "totalBytes": total})
    }

    /// Visit `source_tracks` rows one at a time, so a scan of the whole library (each row
    /// carries its full `meta_json`, lyrics included) never holds every row in memory at once.
    fn each_row(&self, sql: &str, param: Option<&str>, mut f: impl FnMut((i64, String, String, String, i64, String, i64, i64, String))) {
        let db = self.store.db();
        let Ok(mut st) = db.prepare(sql) else { return };
        let map = |r: &rusqlite::Row| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?, r.get(6)?, r.get(7)?, r.get(8)?));
        let rows = match param {
            Some(p) => st.query_map([p], map),
            None => st.query_map([], map),
        };
        if let Ok(rows) = rows {
            for row in rows.flatten() {
                f(row);
            }
        }
    }

    pub fn admin_library_stats(&self) -> Value {
        let mut formats: Vec<(String, i64)> = Vec::new();
        let mut genres: Vec<(String, i64)> = Vec::new();
        let mut countries: Vec<(String, i64)> = Vec::new();
        let bump = |v: &mut Vec<(String, i64)>, k: String| match v.iter_mut().find(|x| x.0 == k) {
            Some(x) => x.1 += 1,
            None => v.push((k, 1)),
        };
        let (mut hires, mut cd, mut other, mut missing, mut enriched, mut total_bytes) = (0, 0, 0, 0, 0, 0i64);
        let mut total = 0usize;
        self.each_row("SELECT id, source_id, rel_path, file_name, file_size, lrc_rel_path, tags_enriched, favorite, meta_json FROM source_tracks", None, |(_, _, _, fname, size, lrc, te, _, mj)| {
            total += 1;
            total_bytes += size;
            if te != 0 {
                enriched += 1;
            }
            let meta = util::parse_json_or(&mj, json!({}));
            let fmt = util::or(util::or(util::s(&meta, "audioFormat"), probe::ext_of(&fname).trim_start_matches('.')), "UNKNOWN").to_uppercase();
            bump(&mut formats, fmt.clone());
            let g = util::st(&meta, "genre");
            if !g.is_empty() {
                bump(&mut genres, g);
            }
            let reg = { let c = util::st(&meta, "country"); if c.is_empty() { region_of_meta(&meta) } else { c } };
            if !reg.is_empty() {
                bump(&mut countries, reg);
            }
            let (sr, bd) = (util::i(&meta, "sampleRate", 0), util::i(&meta, "bitDepth", 0));
            if sr > 48000 || bd > 16 || ["DSD", "DSF", "DFF"].contains(&fmt.as_str()) {
                hires += 1;
            } else if sr >= 44100 || ["FLAC", "ALAC", "WAV", "APE", "WV"].contains(&fmt.as_str()) {
                cd += 1;
            } else {
                other += 1;
            }
            let lyr = util::s(&meta, "lyrics");
            if lrc.is_empty() && (lyr.is_empty() || lyr == "none") {
                missing += 1;
            }
        });
        formats.sort_by(|a, b| b.1.cmp(&a.1));
        genres.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.to_lowercase().cmp(&b.0.to_lowercase())));
        countries.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.to_lowercase().cmp(&b.0.to_lowercase())));
        json!({
            "totalTracks": total, "totalBytes": total_bytes, "enrichedCount": enriched, "missingLyrics": missing,
            "tiers": {"hiRes": hires, "cd": cd, "other": other},
            "formats": formats.iter().map(|(k, v)| json!({"format": k, "count": v})).collect::<Vec<_>>(),
            "genres": genres.iter().take(80).map(|(k, v)| json!({"genre": k, "count": v})).collect::<Vec<_>>(),
            "countries": countries.iter().take(40).map(|(k, v)| json!({"country": k, "count": v})).collect::<Vec<_>>(),
        })
    }

    pub fn admin_library_tracks(&self, body: &Value) -> Value {
        let q = util::st(body, "query").to_lowercase();
        let sid_f = util::st(body, "sourceId");
        let lt_f = util::st(body, "libraryType").to_lowercase();
        let fmt_f = util::st(body, "format").to_uppercase();
        let genre_f = util::st(body, "genre");
        let country_f = util::st(body, "country");
        let missing_only = util::b(body, "missingLyrics");
        let offset = util::i(body, "offset", 0).max(0) as usize;
        let limit = util::i(body, "limit", 50).clamp(1, 200) as usize;
        let src_map: HashMap<String, (String, String)> = self
            .store
            .db()
            .prepare("SELECT id, name, library_type FROM sources")
            .and_then(|mut s| s.query_map([], |r| Ok((r.get::<_, String>(0)?, (r.get(1)?, r.get(2)?)))).map(|it| it.flatten().collect()))
            .unwrap_or_default();
        let (gl, cl) = (genre_f.to_lowercase(), country_f.to_lowercase());
        let originals = if q.is_empty() { HashMap::new() } else { self.store.zh_search_alt_names() };
        // Push selective filters down to SQLite expression/partial indexes to avoid
        // full-table meta_json deserialization on filtered queries.
        let mut conds: Vec<String> = Vec::new();
        let mut sql_params: Vec<String> = Vec::new();
        if !sid_f.is_empty() {
            sql_params.push(sid_f.clone());
            conds.push(format!("st.source_id = ?{}", sql_params.len()));
        }
        if lt_f == "standard" || lt_f == "classical" {
            sql_params.push(lt_f.clone());
            conds.push(format!("COALESCE(s.library_type, 'standard') = ?{}", sql_params.len()));
        }
        if missing_only {
            conds.push("st.lrc_rel_path = ''".into());
        }
        if !genre_f.is_empty() {
            if genre_f == "__empty__" {
                conds.push("lower(trim(COALESCE(CAST(json_extract(st.meta_json, '$.genre') AS TEXT), ''))) = ''".into());
            } else {
                sql_params.push(gl.clone());
                conds.push(format!(
                    "lower(trim(COALESCE(CAST(json_extract(st.meta_json, '$.genre') AS TEXT), ''))) = ?{}",
                    sql_params.len()
                ));
            }
        }
        let where_clause = if conds.is_empty() {
            String::new()
        } else {
            format!(" WHERE {}", conds.join(" AND "))
        };
        let order_clause = if sid_f.is_empty() {
            " ORDER BY st.source_id ASC, st.ord ASC"
        } else {
            " ORDER BY st.ord ASC"
        };
        let sql = format!(
            "SELECT st.id, st.source_id, st.rel_path, st.file_name, st.file_size, st.lrc_rel_path, st.tags_enriched, st.favorite, st.meta_json
             FROM source_tracks st LEFT JOIN sources s ON s.id = st.source_id{where_clause}{order_clause}"
        );
        // Count every match but build JSON only for the requested page.
        let mut total = 0usize;
        let mut page: Vec<Value> = Vec::with_capacity(limit);
        let db = self.store.read_db();
        if let Ok(mut stmt) = db.prepare(&sql) {
            let p_refs: Vec<&dyn rusqlite::ToSql> = sql_params.iter().map(|s| s as &dyn rusqlite::ToSql).collect();
            if let Ok(mut rows) = stmt.query(p_refs.as_slice()) {
                while let Ok(Some(r)) = rows.next() {
                    let id: i64 = r.get(0).unwrap_or(0);
                    let sid: String = r.get(1).unwrap_or_default();
                    let rel: String = r.get(2).unwrap_or_default();
                    let fname: String = r.get(3).unwrap_or_default();
                    let size: i64 = r.get(4).unwrap_or(0);
                    let lrc: String = r.get(5).unwrap_or_default();
                    let te: i64 = r.get(6).unwrap_or(0);
                    let fav: i64 = r.get(7).unwrap_or(0);
                    let mj: String = r.get(8).unwrap_or_default();
                    let (sname, slt) = src_map.get(&sid).cloned().unwrap_or((sid.clone(), "standard".into()));
                    if (lt_f == "standard" || lt_f == "classical") && slt != lt_f {
                        continue;
                    }
                    let meta = util::parse_json_or(&mj, json!({}));
                    let lyr = util::s(&meta, "lyrics");
                    let has_lrc = !lrc.is_empty() || (!lyr.is_empty() && lyr != "none");
                    if missing_only && has_lrc {
                        continue;
                    }
                    let fmt = util::or(util::s(&meta, "audioFormat"), probe::ext_of(&fname).trim_start_matches('.')).to_uppercase();
                    if !fmt_f.is_empty() && fmt != fmt_f {
                        continue;
                    }
                    let title = util::or(util::s(&meta, "title"), &fname);
                    let (artist, album, genre) = (util::s(&meta, "artist"), util::s(&meta, "album"), util::s(&meta, "genre"));
                    let explicit = util::st(&meta, "country");
                    let region = if explicit.is_empty() { region_of_meta(&meta) } else { explicit.clone() };
                    let (composer, work) = (util::s(&meta, "composer"), util::s(&meta, "work"));
                    if !genre_f.is_empty() {
                        if genre_f == "__empty__" {
                            if !genre.trim().is_empty() {
                                continue;
                            }
                        } else if genre.trim().to_lowercase() != gl {
                            continue;
                        }
                    }
                    if !country_f.is_empty() && region.trim().to_lowercase() != cl {
                        continue;
                    }
                    let before = originals.get(&id).map(String::as_str).unwrap_or("");
                    if !q.is_empty() && !format!("{title} {artist} {album} {genre} {region} {composer} {work} {rel} {before}").to_lowercase().contains(&q) {
                        continue;
                    }
                    total += 1;
                    if total <= offset || page.len() >= limit {
                        continue;
                    }
                    let g = |k: &str| meta.get(k).cloned().unwrap_or(Value::Null);
                    page.push(json!({
                        "id": id, "sourceId": sid, "sourceName": sname, "libraryType": slt, "relPath": rel, "fileName": fname,
                        "fileSize": size, "hasLyrics": has_lrc, "tagsEnriched": te != 0, "favorite": fav != 0, "title": title,
                        "artist": artist, "album": album, "albumArtist": util::s(&meta, "albumArtist"), "genre": genre,
                        "country": explicit, "region": region, "year": util::s(&meta, "year"), "duration": util::i(&meta, "duration", 0),
                        "audioFormat": fmt, "sampleRate": util::i(&meta, "sampleRate", 0), "bitDepth": util::i(&meta, "bitDepth", 0),
                        "composer": composer, "work": work, "part": util::s(&meta, "part"), "conductor": util::s(&meta, "conductor"),
                        "ensemble": util::s(&meta, "ensemble"), "lufs": g("lufs"), "dr": g("dr"), "rgTrackGain": g("rgTrackGain"),
                        "losslessCheck": g("losslessCheck"),
                    }));
                }
            }
        }
        json!({"tracks": page, "total": total, "offset": offset, "limit": limit})
    }

    fn meta_of(&self, tid: i64) -> ApiResult<Map<String, Value>> {
        let mj: Option<String> = self.store.db().query_row("SELECT meta_json FROM source_tracks WHERE id=?", [tid], |r| r.get(0)).ok();
        match mj {
            Some(m) => Ok(util::parse_json_or(&m, json!({})).as_object().cloned().unwrap_or_default()),
            None => util::fail(404, "找不到该曲目"),
        }
    }

    fn write_meta(&self, tid: i64, meta: &Map<String, Value>) {
        let _ = self.store.db().execute("UPDATE source_tracks SET meta_json=?, tags_enriched=1 WHERE id=?", rusqlite::params![serde_json::to_string(meta).unwrap_or_default(), tid]);
    }

    pub fn admin_edit_track(&self, body: &Value, actor: &str) -> ApiResult<Value> {
        let tid = util::i(body, "id", 0);
        if tid == 0 {
            return util::fail(400, "缺少曲目 ID");
        }
        let meta = {
            let _scan = self.store.try_index_edit_guard()
                .ok_or_else(|| ApiError::new(409, "音源正在扫描或刷新，请稍后重试"))?;
            let mut db = self.store.db();
            patch_track_metadata(&mut db, tid, body)?
        };
        self.store.sync_mirror_from_db();
        self.logs.add("INFO", "library", &format!("编辑曲目元数据 #{tid}: {}", util::s(&Value::Object(meta.clone()), "title")), actor);
        Ok(json!({"ok": true, "id": tid, "meta": meta}))
    }

    /// Reviewed index edits only: no file access or automatic inference.
    pub fn admin_classical_batch_edit(&self, body: &Value, actor: &str) -> ApiResult<Value> {
        let ids = {
            let _scan = self.store.try_index_edit_guard()
                .ok_or_else(|| ApiError::new(409, "音源正在扫描或刷新，请稍后重试"))?;
            let mut db = self.store.db();
            patch_classical_batch(&mut db, body)?
        };
        self.store.sync_mirror_from_db();
        self.logs.add("INFO", "library", &format!("批量编辑古典曲目索引 {} 条", ids.len()), actor);
        // sync_mirror_from_db currently does not return errors; consumers must
        // separately verify the mirror rather than treating this as proof.
        Ok(json!({"ok": true, "ids": ids, "indexCommitted": true, "mirrorVerified": false}))
    }

    /// Reviewed atomic batch index edits for any enabled classical source, with automatic
    /// rollback batch recording (`batchId`).
    pub fn admin_classical_governance_apply(&self, body: &Value, actor: &str) -> ApiResult<Value> {
        const CLS_FIELDS: &[&str] = &["composer", "work", "part", "album", "albumArtist", "conductor", "ensemble"];
        let item_ids: Vec<i64> = util::as_arr(body.get("items"))
            .iter()
            .filter_map(|it| it.get("id").and_then(Value::as_i64))
            .filter(|&i| i != 0)
            .collect();
        let before = self.store.snapshot_track_fields(&item_ids, CLS_FIELDS);
        let ids = {
            let _scan = self.store.try_index_edit_guard()
                .ok_or_else(|| ApiError::new(409, "音源正在扫描或刷新，请稍后重试"))?;
            let mut db = self.store.db();
            patch_classical_reviewed_batch(&mut db, body)?
        };
        self.store.sync_mirror_from_db();
        let batch_id = self
            .store
            .record_track_fields_batch("cls", "classical_batch_edit", "古典馆索引审核修订", actor, &before, CLS_FIELDS)
            .ok()
            .flatten();
        self.logs.add(
            "INFO",
            "library",
            &format!("古典馆审核修订索引 {} 条{}", ids.len(), batch_id.as_deref().map(|b| format!(" (batch={b})")).unwrap_or_default()),
            actor,
        );
        Ok(json!({
            "ok": true,
            "ids": ids,
            "updated": ids.len(),
            "batchId": batch_id,
            "indexCommitted": true,
        }))
    }

    pub fn admin_batch_meta(&self, body: &Value, actor: &str) -> ApiResult<Value> {
        let ids = clean_ids(util::as_arr(body.get("ids")));
        if ids.is_empty() {
            return util::fail(400, "未选择要修改的曲目");
        }
        let mut updates = Map::new();
        for f in ["genre", "country"] {
            if let Some(v) = body.get(f).filter(|v| !v.is_null()) {
                updates.insert(f.into(), json!(util::clip(util::py_str(v).trim(), 64)));
            }
        }
        if updates.is_empty() {
            return util::fail(400, "请指定要批量更新的流派或国家/地区");
        }
        let mut updated = 0;
        for tid in &ids {
            if let Ok(mut meta) = self.meta_of(*tid) {
                for (k, v) in &updates {
                    meta.insert(k.clone(), v.clone());
                }
                self.write_meta(*tid, &meta);
                updated += 1;
            }
        }
        if updated > 0 {
            self.store.sync_mirror_from_db();
            self.logs.add("INFO", "library", &format!("批量更新 {updated} 首曲目元数据: {}", util::to_json(&Value::Object(updates.clone()))), actor);
        }
        Ok(json!({"ok": true, "updated": updated, "updates": updates}))
    }

    /// AI-assisted duplicate / bilingual-alias artist detection (cross-language, orchestra
    /// abbreviations, spelling variants that pure string rules cannot catch).
    pub fn admin_artist_ai_suggest(&self, actor: &str) -> ApiResult<Value> {
        let overview = self.store.artist_merge_overview();
        let artists_arr = util::as_arr(overview.get("artists"));
        if artists_arr.len() < 2 {
            return Ok(json!({"ok": true, "aiSuggestions": [], "scannedArtists": artists_arr.len()}));
        }

        // Build lookup by key + name, plus 1-2 sample albums per artist for disambiguation.
        let mut by_key: HashMap<String, Value> = HashMap::new();
        let mut by_name_low: HashMap<String, String> = HashMap::new();
        for a in artists_arr {
            let k = util::s(a, "key");
            let n = util::s(a, "name");
            if !k.is_empty() && !n.is_empty() {
                by_name_low.insert(n.to_lowercase(), k.clone());
                by_key.insert(k, a.clone());
            }
        }

        let mut sample_albums: HashMap<String, Vec<String>> = HashMap::new();
        if let Some(entry) = self.store.mirror_entry() {
            for t in &entry.tracks {
                if t.album.is_empty() {
                    continue;
                }
                for (_, raw_label, _) in crate::mirror::heur::groups_for(t, 3) {
                    let disp = crate::labels::display_credit(&crate::text::to_simplified(&raw_label));
                    let k = crate::text::name_key(&disp);
                    let list = sample_albums.entry(k).or_default();
                    if list.len() < 2 && !list.iter().any(|x| x == &t.album) {
                        list.push(util::clip(&t.album, 28));
                    }
                }
            }
        }

        let existing_rule_sigs: HashSet<String> = util::as_arr(overview.get("suggestions"))
            .iter()
            .map(|g| util::s(g, "sig"))
            .filter(|s| !s.is_empty())
            .collect();
        let ignored_sigs = self.store.artist_merge_ignored_sigs();

        // Send top 260 artists (by track count) to AI in 1-2 crisp batches.
        let scan_slice = &artists_arr[..artists_arr.len().min(260)];
        let mut lines = Vec::with_capacity(scan_slice.len());
        for a in scan_slice {
            let name = util::s(a, "name");
            let key = util::s(a, "key");
            let tc = util::i(a, "trackCount", 0);
            let albs = sample_albums
                .get(&key)
                .map(|v| v.join(" / "))
                .unwrap_or_default();
            if albs.is_empty() {
                lines.push(format!("{name} ({tc}首)"));
            } else {
                lines.push(format!("{name} ({tc}首 | 专辑: {albs})"));
            }
        }

        let prompt = format!(
            "以下是用户音乐库中的歌手/演奏家/乐团列表（共 {} 位）。请仔细识别出**确定为同一艺人/同一乐团**、但因中英文译名、繁简、全称/简称、外文拼写或罗马音差异而被拆分成多个条目的分组。\n\n\
            【严格红线（宁缺毋滥）】：\n\
            1. 只能从下方列表中原样选取名称（逐字匹配，不可编造列表中不存在的名字）。\n\
            2. 严禁合并不同的人：绝对不要把翻唱/致敬歌手与原唱合并，不要把个人歌手与合唱/合作条目合并，不要把指挥与乐团合并，不要把父子/同姓不同名作曲家合并。\n\
            3. 重点找出规则引擎容易漏掉的跨语种同人（如 周杰伦/Jay Chou、陈奕迅/Eason Chan、久石让/Joe Hisaishi、坂本龙一/Ryuichi Sakamoto、卡拉扬/Herbert von Karajan、柏林爱乐乐团/Berliner Philharmoniker 等）。\n\
            4. canonicalName 优先选中文常用名或曲目数更多的规范名称。\n\n\
            歌手列表：\n{}\n\n\
            严格只输出合法 JSON（不要 Markdown 代码块）：\n\
            {{\"groups\":[{{\"canonicalName\":\"规范主名\",\"members\":[\"原名1\",\"原名2\"],\"reason\":\"简短原因(如 中英文同一艺人 / 乐团简称与全称)\",\"confidence\":\"high或medium\"}}]}}",
            scan_slice.len(),
            lines.join("\n")
        );

        let resp = self.ai.complete(&json!({
            "messages": [
                {"role": "system", "content": "你是资深音乐资料编目与 Discogs/MusicBrainz 实体消歧专家。只合并确定属于同一艺人/乐团的条目，严格只返回 JSON。"},
                {"role": "user", "content": prompt}
            ],
            "max_tokens": 2200,
            "temperature": 0.15,
        }))?;
        let text = util::or(util::s(&resp, "content"), &util::s(&resp, "reply"));
        let parsed = super::mood::extract_json_object(&text)
            .ok_or_else(|| ApiError::new(502, "AI 未返回可解析的 JSON 分组结果"))?;

        let mut ai_suggestions: Vec<Value> = Vec::new();
        let mut seen_sigs: HashSet<String> = HashSet::new();
        for grp in util::as_arr(parsed.get("groups")) {
            let mut resolved_keys: Vec<String> = Vec::new();
            let mut key_dedup: HashSet<String> = HashSet::new();
            for mv in util::as_arr(grp.get("members")) {
                let raw = util::py_str(mv).trim().to_string();
                if raw.is_empty() {
                    continue;
                }
                let matched_key = by_name_low
                    .get(&raw.to_lowercase())
                    .cloned()
                    .or_else(|| {
                        let k = crate::text::name_key(&raw);
                        by_key.contains_key(&k).then_some(k)
                    });
                if let Some(k) = matched_key {
                    if key_dedup.insert(k.clone()) {
                        resolved_keys.push(k);
                    }
                }
            }
            if resolved_keys.len() < 2 {
                continue;
            }
            let mut sorted_keys = resolved_keys.clone();
            sorted_keys.sort();
            let sig = sorted_keys.join("|");
            if existing_rule_sigs.contains(&sig) || ignored_sigs.contains(&sig) || !seen_sigs.insert(sig.clone()) {
                continue;
            }
            let mut members: Vec<Value> = resolved_keys.iter().filter_map(|k| by_key.get(k).cloned()).collect();
            members.sort_by(|a, b| util::i(b, "trackCount", 0).cmp(&util::i(a, "trackCount", 0)));
            let total_tracks: i64 = members.iter().map(|m| util::i(m, "trackCount", 0)).sum();
            let rec_raw = util::st(grp, "canonicalName");
            let rec_name = if !rec_raw.is_empty() { rec_raw } else { util::s(&members[0], "name") };
            let reason = util::or(util::st(grp, "reason"), "AI 识别为同一艺人");
            let conf = match util::st(grp, "confidence").to_lowercase().as_str() {
                "medium" => "medium",
                _ => "high",
            };
            ai_suggestions.push(json!({
                "sig": sig,
                "source": "ai",
                "confidence": conf,
                "reason": util::clip(&reason, 48),
                "recommendedCanonical": rec_name,
                "totalTracks": total_tracks,
                "members": members,
            }));
        }
        ai_suggestions.sort_by(|a, b| {
            (util::s(a, "confidence") != "high")
                .cmp(&(util::s(b, "confidence") != "high"))
                .then_with(|| util::i(b, "totalTracks", 0).cmp(&util::i(a, "totalTracks", 0)))
        });

        self.logs.add(
            "INFO",
            "library",
            &format!("AI 深度扫描 {} 位歌手，发现 {} 组跨语种/别名疑似重复", scan_slice.len(), ai_suggestions.len()),
            actor,
        );
        Ok(json!({
            "ok": true,
            "scannedArtists": scan_slice.len(),
            "aiSuggestions": ai_suggestions,
        }))
    }

    /// AI Library Governance Diagnosis: analyzes metadata completeness and unnormalized
    /// genre / country distributions and returns actionable one-click normalization mappings.
    pub fn admin_library_ai_diagnose(&self, actor: &str) -> ApiResult<Value> {
        let mut total_tracks = 0usize;
        let mut missing_genre = 0usize;
        let mut missing_country = 0usize;
        let mut missing_year = 0usize;
        let mut missing_lyrics = 0usize;
        let mut classical_tracks = 0usize;
        let mut missing_classical = 0usize;
        let mut genre_counts: HashMap<String, usize> = HashMap::new();
        let mut country_counts: HashMap<String, usize> = HashMap::new();
        {
            let db = self.store.read_db();
            let types: HashMap<String, String> = db
                .prepare("SELECT id, library_type FROM sources")
                .and_then(|mut s| s.query_map([], |r| Ok((r.get(0)?, r.get(1)?))).map(|it| it.flatten().collect()))
                .unwrap_or_default();
            if let Ok(mut st) = db.prepare("SELECT source_id, lrc_rel_path, meta_json FROM source_tracks") {
                if let Ok(rows) = st.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?, r.get::<_, String>(2)?))) {
                    for (sid, lrc, mj) in rows.flatten() {
                        total_tracks += 1;
                        let meta = util::parse_json_or(&mj, json!({}));
                        let is_cls = util::b(&meta, "classical") || types.get(&sid).map(|t| t == "classical").unwrap_or(false);
                        let g = util::st(&meta, "genre");
                        let c = util::st(&meta, "country");
                        let y = util::st(&meta, "year");
                        if g.is_empty() {
                            missing_genre += 1;
                        } else {
                            *genre_counts.entry(g).or_insert(0) += 1;
                        }
                        if c.is_empty() {
                            missing_country += 1;
                        } else {
                            *country_counts.entry(c).or_insert(0) += 1;
                        }
                        if y.is_empty() {
                            missing_year += 1;
                        }
                        if lrc.is_empty() && util::st(&meta, "lyrics") != "saved" {
                            missing_lyrics += 1;
                        }
                        if is_cls {
                            classical_tracks += 1;
                            if util::st(&meta, "composer").is_empty() || util::st(&meta, "work").is_empty() {
                                missing_classical += 1;
                            }
                        }
                    }
                }
            };
        }

        let mut genres_sorted: Vec<(String, usize)> = genre_counts.iter().map(|(k, v)| (k.clone(), *v)).collect();
        genres_sorted.sort_by(|a, b| b.1.cmp(&a.1));
        let mut countries_sorted: Vec<(String, usize)> = country_counts.iter().map(|(k, v)| (k.clone(), *v)).collect();
        countries_sorted.sort_by(|a, b| b.1.cmp(&a.1));

        let ov = self.store.artist_merge_overview();
        let dup_artist_groups = util::as_arr(ov.get("suggestions")).len();
        let artist_count = util::as_arr(ov.get("artists")).len();

        let genre_lines: Vec<String> = genres_sorted.iter().take(70).map(|(g, n)| format!("{g} ({n})")).collect();
        let country_lines: Vec<String> = countries_sorted.iter().take(50).map(|(c, n)| format!("{c} ({n})")).collect();

        let prompt = format!(
            "请分析以下个人无损音乐库的元数据治理健康状况，给出简洁诊断与可直接批量执行的流派/地区规范化映射。\n\n\
            【曲库概览】：\n\
            - 总曲目：{total_tracks} 首（其中古典馆 {classical_tracks} 首，歌手 {artist_count} 位）\n\
            - 缺流派：{missing_genre} 首 | 缺国家/地区：{missing_country} 首 | 缺年份：{missing_year} 首 | 缺歌词：{missing_lyrics} 首\n\
            - 缺古典作曲家/作品：{missing_classical} 首 | 规则检测疑似重复歌手：{dup_artist_groups} 组\n\n\
            【现有流派标签（名称 (曲目数)）】：\n{}\n\n\
            【现有国家/地区标签（名称 (曲目数)）】：\n{}\n\n\
            要求：\n\
            1. score: 0-100 整数健康分；summary: 1-2句中文诊断总结。\n\
            2. priorities: 3-5 条最值得立即执行的治理建议，每条包含 title、detail 和 actionKey（仅限：artist-merge / batch-metadata / batch-lyrics / batch-classical / health-scan / zh-names）。\n\
            3. genreMappings: 找出分散的同义/中英混杂/大小写不规范流派（如 Mandopop->华语流行、Pop->流行、Rock->摇滚、Jazz->爵士、Classical->古典、Soundtrack/OST->电影原声），from 必须严格逐字取自上方现有流派列表，to 为规范简体中文流派名，且 from != to。\n\
            4. countryMappings: 找出不规范的国家/地区（如 USA/US->美国、UK/England->英国、Hong Kong/HK->中国香港、Taiwan->中国台湾、Japan/JP->日本、China->中国内地），from 必须严格逐字取自上方现有地区列表，to 为规范简体中文名，且 from != to。\n\n\
            严格只输出合法 JSON（不要 Markdown 代码块）：\n\
            {{\"score\":82,\"summary\":\"...\",\"priorities\":[{{\"title\":\"...\",\"detail\":\"...\",\"actionKey\":\"batch-metadata\"}}],\"genreMappings\":[{{\"from\":\"...\",\"to\":\"...\",\"reason\":\"...\"}}],\"countryMappings\":[{{\"from\":\"...\",\"to\":\"...\",\"reason\":\"...\"}}]}}",
            if genre_lines.is_empty() { "无".into() } else { genre_lines.join(", ") },
            if country_lines.is_empty() { "无".into() } else { country_lines.join(", ") },
        );

        let resp = self.ai.complete(&json!({
            "messages": [
                {"role": "system", "content": "你是资深无损音乐库架构师与元数据编目专家。输出精炼可执行的曲库治理方案，严格只返回 JSON。"},
                {"role": "user", "content": prompt}
            ],
            "max_tokens": 1800,
            "temperature": 0.15,
        }))?;
        let text = util::or(util::s(&resp, "content"), &util::s(&resp, "reply"));
        let parsed = super::mood::extract_json_object(&text)
            .ok_or_else(|| ApiError::new(502, "AI 未返回可解析的曲库诊断 JSON"))?;

        let mut genre_mappings = Vec::new();
        let mut seen_gm = HashSet::new();
        for m in util::as_arr(parsed.get("genreMappings")) {
            let from = util::st(m, "from");
            let to = util::clip(&util::st(m, "to"), 48);
            if from.is_empty() || to.is_empty() || from == to {
                continue;
            }
            if let Some(&cnt) = genre_counts.get(&from) {
                if seen_gm.insert(from.clone()) {
                    genre_mappings.push(json!({
                        "from": from,
                        "to": to,
                        "count": cnt,
                        "reason": util::or(util::st(m, "reason"), "同义流派规范化"),
                    }));
                }
            }
        }
        genre_mappings.sort_by(|a, b| util::i(b, "count", 0).cmp(&util::i(a, "count", 0)));

        let mut country_mappings = Vec::new();
        let mut seen_cm = HashSet::new();
        for m in util::as_arr(parsed.get("countryMappings")) {
            let from = util::st(m, "from");
            let to = util::clip(&util::st(m, "to"), 48);
            if from.is_empty() || to.is_empty() || from == to {
                continue;
            }
            if let Some(&cnt) = country_counts.get(&from) {
                if seen_cm.insert(from.clone()) {
                    country_mappings.push(json!({
                        "from": from,
                        "to": to,
                        "count": cnt,
                        "reason": util::or(util::st(m, "reason"), "国家/地区名称规范化"),
                    }));
                }
            }
        }
        country_mappings.sort_by(|a, b| util::i(b, "count", 0).cmp(&util::i(a, "count", 0)));

        let priorities: Vec<Value> = util::as_arr(parsed.get("priorities"))
            .iter()
            .take(6)
            .filter_map(|p| {
                let title = util::st(p, "title");
                if title.is_empty() {
                    return None;
                }
                Some(json!({
                    "title": util::clip(&title, 60),
                    "detail": util::clip(&util::st(p, "detail"), 160),
                    "actionKey": util::st(p, "actionKey"),
                }))
            })
            .collect();

        let score = util::i(&parsed, "score", 75).clamp(0, 100);
        let summary = util::or(util::st(&parsed, "summary"), "已完成曲库元数据健康扫描与规范化分析。");

        self.logs.add(
            "INFO",
            "library",
            &format!("AI 曲库诊断完成：健康分 {score}，发现 {} 项流派规范建议、{} 项地区规范建议", genre_mappings.len(), country_mappings.len()),
            actor,
        );

        Ok(json!({
            "ok": true,
            "score": score,
            "summary": summary,
            "priorities": priorities,
            "genreMappings": genre_mappings,
            "countryMappings": country_mappings,
            "snapshot": {
                "totalTracks": total_tracks,
                "missingGenre": missing_genre,
                "missingCountry": missing_country,
                "missingYear": missing_year,
                "missingLyrics": missing_lyrics,
                "missingClassical": missing_classical,
                "dupArtistGroups": dup_artist_groups,
                "distinctGenres": genre_counts.len(),
                "distinctCountries": country_counts.len(),
            }
        }))
    }

    /// Apply batch genre and/or country normalization mappings cleanly across SQLite.
    pub fn admin_library_apply_tag_mappings(&self, body: &Value, actor: &str) -> ApiResult<Value> {
        let mut genre_map: HashMap<String, String> = HashMap::new();
        for m in util::as_arr(body.get("genreMappings")) {
            let f = util::st(m, "from");
            let t = util::clip(&util::st(m, "to"), 48);
            if !f.is_empty() && !t.is_empty() && f != t {
                genre_map.insert(f, t);
            }
        }
        let mut country_map: HashMap<String, String> = HashMap::new();
        for m in util::as_arr(body.get("countryMappings")) {
            let f = util::st(m, "from");
            let t = util::clip(&util::st(m, "to"), 48);
            if !f.is_empty() && !t.is_empty() && f != t {
                country_map.insert(f, t);
            }
        }
        if genre_map.is_empty() && country_map.is_empty() {
            return util::fail(400, "未选择任何流派或地区规范化规则");
        }

        let rows: Vec<(i64, String)> = {
            let db = self.store.read_db();
            db.prepare("SELECT id, meta_json FROM source_tracks")
                .and_then(|mut s| s.query_map([], |r| Ok((r.get(0)?, r.get(1)?))).map(|it| it.flatten().collect()))
                .unwrap_or_default()
        };

        let mut to_write: Vec<(i64, String)> = Vec::new();
        let mut genre_hits = 0usize;
        let mut country_hits = 0usize;
        for (tid, mj) in rows {
            let mut meta = match serde_json::from_str::<Map<String, Value>>(&mj) {
                Ok(m) => m,
                Err(_) => continue,
            };
            let mut changed = false;
            if !genre_map.is_empty() {
                let g = meta.get("genre").and_then(Value::as_str).unwrap_or("").trim().to_string();
                if let Some(target) = genre_map.get(&g) {
                    meta.insert("genre".into(), json!(target));
                    changed = true;
                    genre_hits += 1;
                }
            }
            if !country_map.is_empty() {
                let c = meta.get("country").and_then(Value::as_str).unwrap_or("").trim().to_string();
                if let Some(target) = country_map.get(&c) {
                    meta.insert("country".into(), json!(target));
                    changed = true;
                    country_hits += 1;
                }
            }
            if changed {
                to_write.push((tid, util::to_json(&Value::Object(meta))));
            }
        }

        let updated = to_write.len();
        if updated > 0 {
            let mut db = self.store.db();
            let tx = db.transaction()?;
            for (tid, mj) in &to_write {
                tx.execute("UPDATE source_tracks SET meta_json = ? WHERE id = ?", rusqlite::params![mj, tid])?;
            }
            tx.commit()?;
            self.store.sync_mirror_from_db();
            self.logs.add(
                "INFO",
                "library",
                &format!("AI 批量规范化标签：更新 {updated} 首曲目（流派 {genre_hits} 处、地区 {country_hits} 处）"),
                actor,
            );
        }

        let persist_rules = util::b_or(body, "persistRules", true);
        let mut persisted_rules = 0usize;
        if persist_rules && (!genre_map.is_empty() || !country_map.is_empty()) {
            let g_obj: Map<String, Value> = genre_map.iter().map(|(k, v)| (k.clone(), json!(v))).collect();
            let c_obj: Map<String, Value> = country_map.iter().map(|(k, v)| (k.clone(), json!(v))).collect();
            persisted_rules = g_obj.len() + c_obj.len();
            self.store.save_governance_rules(None, Some(&g_obj), Some(&c_obj), true);
        }

        Ok(json!({
            "ok": true,
            "updatedTracks": updated,
            "appliedGenres": genre_hits,
            "appliedCountries": country_hits,
            "persistedRules": persisted_rules,
        }))
    }

    /// Search high-res album covers from iTunes (1200x1200) and NetEase Music.
    pub fn admin_library_cover_search(&self, body: &Value) -> ApiResult<Value> {
        let album = util::st(body, "album");
        let artist = util::st(body, "artist");
        let explicit_q = util::st(body, "query");
        let q = if !explicit_q.is_empty() {
            explicit_q
        } else {
            format!("{album} {artist}").trim().to_string()
        };
        if q.is_empty() {
            return util::fail(400, "请输入专辑名或艺人关键词");
        }
        let mut candidates: Vec<Value> = Vec::new();
        let mut seen_urls: HashSet<String> = HashSet::new();

        // 1. iTunes Search API (reliable global HD 1200x1200 covers)
        let term: String = url::form_urlencoded::byte_serialize(q.as_bytes()).collect();
        let itunes_url = format!("https://itunes.apple.com/search?media=music&entity=album&limit=8&term={term}");
        if let Ok(resp) = self.hub.lyrics_client().get(&itunes_url).timeout(Duration::from_secs(10)).send() {
            if resp.status().is_success() {
                if let Ok(data) = resp.json::<Value>() {
                    for r in util::as_arr(data.get("results")) {
                        let art100 = util::st(r, "artworkUrl100");
                        if art100.is_empty() {
                            continue;
                        }
                        let hd = art100.replace("100x100bb", "1200x1200bb").replace("100x100-75", "1200x1200bb");
                        let thumb = art100.replace("100x100bb", "300x300bb");
                        if seen_urls.insert(hd.clone()) {
                            let release = util::st(r, "releaseDate");
                            candidates.push(json!({
                                "source": "iTunes",
                                "title": util::st(r, "collectionName"),
                                "artist": util::st(r, "artistName"),
                                "year": release.get(..4).unwrap_or(""),
                                "coverUrl": hd,
                                "thumbUrl": thumb,
                                "resolution": "1200×1200",
                            }));
                        }
                    }
                }
            }
        }

        // 2. NetEase album search (especially strong for Chinese / Asian releases)
        if let Ok(cols) = self.hub.netease_collections("ALBUM", &q, 0) {
            for col in cols.into_iter().take(8) {
                let raw_cov = util::st(&col, "cover");
                if raw_cov.is_empty() {
                    continue;
                }
                let base_cov = raw_cov.split('?').next().unwrap_or(&raw_cov).to_string();
                let thumb = format!("{base_cov}?param=300y300");
                if seen_urls.insert(base_cov.clone()) {
                    candidates.push(json!({
                        "source": "网易云",
                        "title": util::st(&col, "title"),
                        "artist": util::st(&col, "artist"),
                        "year": util::st(&col, "year"),
                        "coverUrl": base_cov,
                        "thumbUrl": thumb,
                        "resolution": "高清原图",
                    }));
                }
            }
        }

        Ok(json!({
            "ok": true,
            "query": q,
            "candidates": candidates,
        }))
    }

    fn fetch_cover_bytes(&self, cover_url: &str) -> ApiResult<Vec<u8>> {
        let u = cover_url.trim();
        if !u.starts_with("http://") && !u.starts_with("https://") {
            return util::fail(400, "封面链接必须为 HTTP/HTTPS 地址");
        }
        let client = if u.contains("126.net") || u.contains("music.163.com") {
            self.hub.netease_client()
        } else {
            self.hub.lyrics_client()
        };
        let resp = client
            .get(u)
            .timeout(Duration::from_secs(18))
            .send()
            .map_err(|e| ApiError::bad(format!("下载封面失败: {e}")))?;
        if !resp.status().is_success() {
            return util::fail(502, format!("下载封面失败 (HTTP {})", resp.status().as_u16()));
        }
        let bytes = resp.bytes().map_err(|e| ApiError::bad(format!("读取封面数据失败: {e}")))?;
        if bytes.len() < 512 || bytes.len() > 15 * 1024 * 1024 {
            return util::fail(400, "封面图片尺寸异常");
        }
        Ok(bytes.to_vec())
    }

    pub fn admin_library_cover_apply(&self, body: &Value, actor: &str) -> ApiResult<Value> {
        let ids = clean_ids(util::as_arr(body.get("trackIds")));
        let cover_url = util::st(body, "coverUrl");
        let title = util::st(body, "title");
        if ids.is_empty() || cover_url.is_empty() {
            return util::fail(400, "缺少 trackIds 或 coverUrl");
        }
        let bytes = self.fetch_cover_bytes(&cover_url)?;
        let res = self.store.apply_album_cover_bytes(&ids, &bytes)?;
        self.logs.add(
            "INFO",
            "library",
            &format!("补齐专辑封面「{}」（{} 首曲目）", if title.is_empty() { "未命名专辑" } else { &title }, ids.len()),
            actor,
        );
        Ok(res)
    }

    pub fn admin_library_cover_batch_fill(&self, body: &Value, actor: &str) -> ApiResult<Value> {
        let albums = util::as_arr(body.get("albums"));
        if albums.is_empty() {
            return util::fail(400, "请选择需要批量补齐封面的专辑");
        }
        let mut results = Vec::new();
        let mut ok_count = 0usize;
        let mut fail_count = 0usize;
        for alb in albums.iter().take(25) {
            let title = util::st(alb, "title");
            let artist = util::st(alb, "artist");
            let ids = clean_ids(util::as_arr(alb.get("trackIds")));
            if ids.is_empty() || title.is_empty() {
                continue;
            }
            let search_res = self.admin_library_cover_search(&json!({"album": title, "artist": artist}));
            let candidates = search_res
                .ok()
                .and_then(|v| v.get("candidates").and_then(Value::as_array).cloned())
                .unwrap_or_default();
            let norm_t = crate::text::to_simplified(&title).to_lowercase();
            let norm_a = crate::text::to_simplified(&artist).to_lowercase();
            let best = candidates.into_iter().max_by_key(|c| {
                let ct = crate::text::to_simplified(&util::st(c, "title")).to_lowercase();
                let ca = crate::text::to_simplified(&util::st(c, "artist")).to_lowercase();
                let mut sc = 0i32;
                if ct == norm_t {
                    sc += 60;
                } else if ct.contains(&norm_t) || norm_t.contains(&ct) {
                    sc += 35;
                }
                if !norm_a.is_empty() && !ca.is_empty() {
                    if ca == norm_a {
                        sc += 40;
                    } else if ca.contains(&norm_a) || norm_a.contains(&ca) {
                        sc += 25;
                    }
                }
                if util::st(c, "source") == "iTunes" {
                    sc += 5;
                }
                sc
            });
            let Some(pick) = best else {
                fail_count += 1;
                results.push(json!({"title": title, "ok": false, "error": "未搜索到匹配封面"}));
                continue;
            };
            let url = util::st(&pick, "coverUrl");
            let src_name = util::st(&pick, "source");
            match self.fetch_cover_bytes(&url).and_then(|b| self.store.apply_album_cover_bytes(&ids, &b)) {
                Ok(_) => {
                    ok_count += 1;
                    results.push(json!({"title": title, "ok": true, "source": src_name, "trackCount": ids.len()}));
                }
                Err(e) => {
                    fail_count += 1;
                    results.push(json!({"title": title, "ok": false, "error": e.message}));
                }
            }
        }
        self.logs.add(
            "INFO",
            "library",
            &format!("批量补齐专辑高清封面完成：成功 {ok_count} 张，未匹配/失败 {fail_count} 张"),
            actor,
        );
        Ok(json!({
            "ok": true,
            "succeeded": ok_count,
            "failed": fail_count,
            "results": results,
        }))
    }

    /// Preview AI metadata enrichment for 1..=40 selected tracks (supports both table batch
    /// selection and single-track Edit Drawer auto-fill).
    pub fn admin_library_ai_enrich_selected(&self, body: &Value) -> ApiResult<Value> {
        let ids: Vec<i64> = clean_ids(util::as_arr(body.get("ids"))).into_iter().take(40).collect();
        if ids.is_empty() {
            return util::fail(400, "请选择要 AI 补全的曲目");
        }
        let mut records = Vec::new();
        for tid in &ids {
            if let Some(rec) = self.store.get_track_record(*tid) {
                records.push(rec);
            }
        }
        if records.is_empty() {
            return util::fail(404, "未找到所选曲目");
        }

        let mut lines = Vec::with_capacity(records.len());
        for (i, rec) in records.iter().enumerate() {
            let mv = Value::Object(rec.meta.clone());
            let is_cls = util::b(&mv, "classical") || rec.library_type == "classical";
            lines.push(format!(
                "{i}. [{}] 曲名={} | 艺人={} | 专辑={} | 路径={} | 现有: 流派={}, 地区={}, 年份={}, 作曲家={}, 作品={}, 指挥={}, 乐团={}",
                if is_cls { "古典" } else { "标准" },
                util::st(&mv, "title"),
                util::or(util::st(&mv, "artist"), &util::st(&mv, "albumArtist")),
                util::st(&mv, "album"),
                util::clip(&rec.rel_path, 70),
                util::or(util::st(&mv, "genre"), "空"),
                util::or(util::st(&mv, "country"), "空"),
                util::or(util::st(&mv, "year"), "空"),
                util::or(util::st(&mv, "composer"), "空"),
                util::or(util::st(&mv, "work"), "空"),
                util::or(util::st(&mv, "conductor"), "空"),
                util::or(util::st(&mv, "ensemble"), "空"),
            ));
        }

        let prompt = format!(
            "请为以下 {} 首曲目精准补全或纠偏元数据：\n\n{}\n\n\
            规则：\n\
            1. genre 用简洁规范简体中文流派（如 华语流行、粤语流行、民谣、摇滚、后摇、爵士、古典、室内乐、交响乐、电影原声、新古典、电子、民乐、发烧人声）。\n\
            2. country 用规范中文国家/地区（如 中国内地、中国香港、中国台湾、日本、韩国、美国、英国、德国、奥地利、法国、意大利、俄国/俄罗斯、冰岛、瑞典等）。\n\
            3. year 仅在你确定原专辑发行年份时填写 4 位数字（如 1998），不确定留空字符串。\n\
            4. 古典曲目重点补全 composer（作曲家）、work（规范作品名）、conductor（指挥）、ensemble（乐团），非古典曲目这几项留空。\n\
            5. 仅输出你确信的字段，不要臆造。\n\n\
            严格只输出合法 JSON（不要 Markdown 代码块）：\n\
            {{\"items\":[{{\"idx\":0,\"genre\":\"...\",\"country\":\"...\",\"year\":\"...\",\"composer\":\"\",\"work\":\"\",\"conductor\":\"\",\"ensemble\":\"\",\"reason\":\"简短说明\"}}]}}",
            records.len(),
            lines.join("\n")
        );

        let resp = self.ai.complete(&json!({
            "messages": [
                {"role": "system", "content": "你是权威音乐资料编目员与唱片元数据专家。严格只输出合法 JSON。"},
                {"role": "user", "content": prompt}
            ],
            "max_tokens": 2400,
            "temperature": 0.12,
        }))?;
        let text = util::or(util::s(&resp, "content"), &util::s(&resp, "reply"));
        let parsed = super::mood::extract_json_object(&text)
            .ok_or_else(|| ApiError::new(502, "AI 未返回可解析的元数据补全 JSON"))?;

        let mut by_idx: HashMap<usize, Value> = HashMap::new();
        for item in util::as_arr(parsed.get("items")) {
            let idx = util::py_int(item.get("idx").unwrap_or(&json!(-1)), -1);
            if idx >= 0 && (idx as usize) < records.len() {
                by_idx.insert(idx as usize, item.clone());
            }
        }

        let mut proposals = Vec::new();
        let fields = ["genre", "country", "year", "composer", "work", "conductor", "ensemble"];
        for (i, rec) in records.iter().enumerate() {
            let mv = Value::Object(rec.meta.clone());
            let is_cls = util::b(&mv, "classical") || rec.library_type == "classical";
            let mut current_obj = Map::new();
            let mut suggested_obj = Map::new();
            let mut changed_fields: Vec<String> = Vec::new();
            let ai_item = by_idx.get(&i);
            for f in fields {
                let cur = util::st(&mv, f);
                current_obj.insert(f.into(), json!(cur));
                if let Some(ai) = ai_item {
                    let val = util::clip(&util::st(ai, f), 80);
                    if !val.is_empty() && val != cur {
                        suggested_obj.insert(f.into(), json!(val));
                        changed_fields.push(f.to_string());
                    }
                }
            }
            let reason = ai_item.map(|a| util::clip(&util::st(a, "reason"), 60)).unwrap_or_default();
            proposals.push(json!({
                "id": rec.id,
                "title": util::st(&mv, "title"),
                "artist": util::or(util::st(&mv, "artist"), &util::st(&mv, "albumArtist")),
                "album": util::st(&mv, "album"),
                "isClassical": is_cls,
                "current": current_obj,
                "suggested": suggested_obj,
                "changedFields": changed_fields,
                "reason": reason,
            }));
        }

        Ok(json!({
            "ok": true,
            "proposals": proposals,
        }))
    }

    /// Apply user-confirmed per-track AI metadata enrichment items.
    pub fn admin_library_apply_ai_enrich(&self, body: &Value, actor: &str) -> ApiResult<Value> {
        let items = util::as_arr(body.get("items"));
        if items.is_empty() {
            return util::fail(400, "未选择要应用的元数据修订");
        }
        let allowed = ["genre", "country", "year", "composer", "work", "part", "conductor", "ensemble"];
        let mut updated = 0usize;
        for it in items {
            let tid = util::py_int(it.get("id").unwrap_or(&json!(0)), 0);
            let Some(fields) = it.get("fields").and_then(Value::as_object) else { continue };
            if tid == 0 || fields.is_empty() {
                continue;
            }
            if let Ok(mut meta) = self.meta_of(tid) {
                let mut changed = false;
                for f in allowed {
                    if let Some(v) = fields.get(f) {
                        let clean = util::clip(util::py_str(v).trim(), 96);
                        if !clean.is_empty() {
                            meta.insert(f.into(), json!(clean));
                            changed = true;
                        }
                    }
                }
                if changed {
                    self.write_meta(tid, &meta);
                    updated += 1;
                }
            }
        }
        if updated > 0 {
            self.store.sync_mirror_from_db();
            self.logs.add("INFO", "library", &format!("应用 AI 元数据补全：更新 {updated} 首曲目"), actor);
        }
        Ok(json!({"ok": true, "updated": updated}))
    }

    pub fn admin_delete_tracks(&self, ids: &[Value], actor: &str) -> ApiResult<Value> {
        let ids = clean_ids(ids);
        if ids.is_empty() {
            return util::fail(400, "未选择要移除的曲目");
        }
        let sql = format!("DELETE FROM source_tracks WHERE id IN ({})", vec!["?"; ids.len()].join(","));
        let removed = self.store.db().execute(&sql, rusqlite::params_from_iter(ids.iter()))?;
        self.store.sync_mirror_from_db();
        self.logs.add("WARN", "library", &format!("从索引库移除了 {removed} 首曲目记录"), actor);
        Ok(json!({"ok": true, "removed": removed}))
    }

    pub fn verify_tracks_lossless(&self, ids: &[Value], actor: &str) -> ApiResult<Value> {
        let ids: Vec<i64> = clean_ids(&ids.iter().take(10).cloned().collect::<Vec<_>>());
        if ids.is_empty() {
            return util::fail(400, "请选择要校验的曲目");
        }
        let mut results = Vec::new();
        for tid in ids {
            let Some(rec) = self.store.get_track_record(tid) else {
                results.push(json!({"id": tid, "ok": false, "error": "曲目不存在"}));
                continue;
            };
            let mut meta = rec.meta.clone();
            let ext = { let e = probe::ext_of(&rec.file_name); if e.is_empty() { ".flac".to_string() } else { e } };
            let mut tmp: Option<std::path::PathBuf> = None;
            let r = (|| -> anyhow::Result<Value> {
                let drv = self.store.get_driver(&rec.source_id).map_err(|e| anyhow::anyhow!(e.message))?;
                let mut path = drv.local_path(&rec.rel_path).filter(|p| p.is_file());
                if path.is_none() {
                    let cached = self.cache.raw_cache_path(tid, &ext);
                    if std::fs::metadata(&cached).map(|m| m.len() > 8192).unwrap_or(false) {
                        path = Some(cached);
                    }
                }
                if path.is_none() {
                    let sr = drv.open_stream(&rec.rel_path, None, rec.file_size)?;
                    if sr.status != 200 && sr.status != 206 {
                        anyhow::bail!("读取音频流失败 (HTTP {})", sr.status);
                    }
                    let p = std::env::temp_dir().join(format!("lr_verify_{}{ext}", util::token_hex(6)));
                    let mut wf = std::fs::File::create(&p)?;
                    std::io::copy(&mut sr.body.take(64 * 1024 * 1024), &mut wf)?;
                    wf.flush()?;
                    tmp = Some(p.clone());
                    path = Some(p);
                }
                let mv = Value::Object(meta.clone());
                let integ = probe::analyze_audio_integrity(
                    &path.unwrap().to_string_lossy(),
                    util::i(&mv, "sampleRate", 0),
                    util::i(&mv, "bitDepth", 0),
                    util::f(&mv, "duration", 0.0),
                    &util::or(util::s(&mv, "audioFormat"), &ext.trim_start_matches('.').to_uppercase()),
                );
                let lc = integ.get("losslessCheck").cloned().ok_or_else(|| anyhow::anyhow!("无法解析音频频谱信息"))?;
                meta.insert("losslessCheck".into(), lc.clone());
                for k in ["lufs", "truePeakDb", "dr"] {
                    if let Some(v) = integ.get(k).filter(|v| !v.is_null()) {
                        meta.insert(k.into(), v.clone());
                    }
                }
                for k in ["rgTrackGain", "rgTrackPeak"] {
                    if !meta.contains_key(k) {
                        if let Some(v) = integ.get(k).filter(|v| !v.is_null()) {
                            meta.insert(k.into(), v.clone());
                        }
                    }
                }
                let _ = self.store.db().execute("UPDATE source_tracks SET meta_json = ? WHERE id = ?", rusqlite::params![serde_json::to_string(&meta).unwrap_or_default(), tid]);
                let mv = Value::Object(meta.clone());
                Ok(json!({
                    "id": tid, "ok": true, "title": util::or(util::s(&mv, "title"), &rec.file_name), "losslessCheck": lc,
                    "lufs": mv.get("lufs").cloned().unwrap_or(Value::Null), "dr": mv.get("dr").cloned().unwrap_or(Value::Null),
                    "rgTrackGain": mv.get("rgTrackGain").cloned().unwrap_or(Value::Null),
                }))
            })();
            if let Some(t) = tmp {
                let _ = std::fs::remove_file(t);
            }
            results.push(r.unwrap_or_else(|e| json!({"id": tid, "ok": false, "error": e.to_string()})));
        }
        let ok = results.iter().filter(|r| util::b(r, "ok")).count();
        if ok > 0 {
            self.logs.add("INFO", "library", &format!("无损频谱验真完成：{ok}/{} 首", results.len()), actor);
        }
        Ok(json!({"ok": true, "results": results, "verified": ok}))
    }

    // ------------------------------------------------------------------ release radar

    fn radar_config(&self) -> Value {
        let cfg = self.store.get_kv_json("release_radar_config_v1");
        let wl: Vec<String> = util::as_arr(cfg.get("watchlist")).iter().map(|x| util::py_str(x).trim().to_string()).filter(|x| !x.is_empty()).take(40).collect();
        let hours = util::py_int(cfg.get("autoScanHours").unwrap_or(&json!(24)), 24);
        json!({"watchlist": wl, "autoScanHours": hours.clamp(0, 168)})
    }

    fn radar_top_artists(&self, limit: usize) -> Vec<String> {
        let skip = ["various artists", "various", "unknown artist", "未知艺人", "群星", "合辑", ""];
        let orig_map = self.store.zh_original_fields_map();
        let rows: Vec<(i64, i64, String, Option<i64>)> = self
            .store
            .db()
            .prepare("SELECT st.id, st.favorite, st.meta_json, rp.played_at FROM source_tracks st JOIN sources s ON s.id = st.source_id LEFT JOIN recent_plays rp ON rp.track_id = st.id WHERE s.enabled = 1")
            .and_then(|mut s| s.query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?))).map(|it| it.flatten().collect()))
            .unwrap_or_default();
        let mut order: Vec<String> = Vec::new();
        let mut counts: HashMap<String, i64> = HashMap::new();
        for (tid, fav, mj, played) in rows {
            let Ok(meta) = serde_json::from_str::<Value>(&mj) else { continue };
            let disp_cand = util::or(util::s(&meta, "albumArtist"), &util::s(&meta, "artist")).trim().to_string();
            let cand = match orig_map.get(&tid) {
                Some((_, oa, oaa, _)) if !oaa.is_empty() => oaa.clone(),
                Some((_, oa, _, _)) if !oa.is_empty() => oa.clone(),
                _ => disp_cand,
            };
            if cand.is_empty() {
                continue;
            }
            let first = ARTIST_SPLIT.splitn(&cand, 2).next().unwrap_or("").trim().to_string();
            if first.is_empty() || skip.contains(&first.to_lowercase().as_str()) || first.chars().count() < 2 {
                continue;
            }
            let w = 1 + if fav != 0 { 4 } else { 0 } + if played.unwrap_or(0) != 0 { 3 } else { 0 };
            if !counts.contains_key(&first) {
                order.push(first.clone());
            }
            *counts.entry(first).or_insert(0) += w;
        }
        order.sort_by(|a, b| counts[b].cmp(&counts[a]).then_with(|| a.to_lowercase().cmp(&b.to_lowercase())));
        order.into_iter().take(limit).collect()
    }

    pub fn get_release_radar(&self) -> Value {
        let cfg = self.radar_config();
        let data = self.store.get_kv_json("release_radar_v1");
        let (scanning, err) = self.radar.lock().clone();
        json!({
            "items": data.get("items").cloned().unwrap_or(json!([])), "artists": data.get("artists").cloned().unwrap_or(json!([])),
            "scannedAt": util::i(&data, "scannedAt", 0), "watchlist": cfg["watchlist"], "autoArtists": self.radar_top_artists(8),
            "autoScanHours": cfg["autoScanHours"], "scanning": scanning, "error": err,
        })
    }

    pub fn save_release_radar_config(&self, watchlist: Option<&Value>, hours: Option<&Value>, actor: &str) -> Value {
        let mut cur = self.radar_config();
        if let Some(Value::Array(w)) = watchlist {
            cur["watchlist"] = json!(w.iter().map(|x| util::py_str(x).trim().to_string()).filter(|x| !x.is_empty()).take(40).collect::<Vec<_>>());
        }
        if let Some(h) = hours.filter(|h| !h.is_null()) {
            if let Some(v) = match h {
                Value::Number(n) => n.as_i64(),
                Value::String(s) => s.trim().parse().ok(),
                _ => None,
            } {
                cur["autoScanHours"] = json!(v.clamp(0, 168));
            }
        }
        self.store.set_kv("release_radar_config_v1", &util::to_json(&cur));
        self.logs.add("INFO", "radar", &format!("更新新碟雷达关注列表（{} 项，周期 {}h）", util::as_arr(cur.get("watchlist")).len(), util::i(&cur, "autoScanHours", 0)), actor);
        self.get_release_radar()
    }

    fn run_release_radar_scan(&self, custom: Option<&Value>, actor: &str) -> Value {
        {
            let mut r = self.radar.lock();
            if r.0 {
                drop(r);
                return self.get_release_radar();
            }
            *r = (true, String::new());
        }
        let res = (|| -> anyhow::Result<()> {
            let cfg = self.radar_config();
            let source: Vec<String> = match custom {
                Some(Value::Array(a)) if !a.is_empty() => a.iter().map(|x| util::py_str(x).trim().to_string()).filter(|x| !x.is_empty()).collect(),
                _ => util::as_arr(cfg.get("watchlist")).iter().map(util::py_str).chain(self.radar_top_artists(8)).collect(),
            };
            let mut seeds: Vec<String> = Vec::new();
            let mut seen = HashSet::new();
            for n in source {
                if seen.insert(n.to_lowercase()) {
                    seeds.push(n);
                }
                if seeds.len() >= 10 {
                    break;
                }
            }
            let orig_map = self.store.zh_original_fields_map();
            let mut existing: HashSet<String> = HashSet::new();
            let rows_alb: Vec<(i64, String)> = self
                .store
                .db()
                .prepare("SELECT id, meta_json FROM source_tracks")
                .and_then(|mut s| s.query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?))).map(|it| it.flatten().collect()))
                .unwrap_or_default();
            for (tid, mj) in rows_alb {
                if let Ok(m) = serde_json::from_str::<Value>(&mj) {
                    let a = ALBUM_KEY.replace_all(&util::s(&m, "album").to_lowercase(), "").into_owned();
                    if a.chars().count() >= 3 {
                        existing.insert(a);
                    }
                }
                if let Some((_, _, _, oalb)) = orig_map.get(&tid) {
                    let oa = ALBUM_KEY.replace_all(&oalb.to_lowercase(), "").into_owned();
                    if oa.chars().count() >= 3 {
                        existing.insert(oa);
                    }
                }
            }
            let stm = self.hub.status_summary();
            let use_q = util::b(&stm["qobuz"], "loggedIn") || util::i(&stm["qobuz"], "activeCount", 0) > 0;
            let use_t = util::b(&stm["tidal"], "loggedIn");
            use chrono::Datelike;
            let min_year = chrono::Utc::now().year() as i64 - 2;
            let mut found: Vec<Value> = Vec::new();
            let mut keys = HashSet::new();
            for aq in &seeds {
                let mut cands: Vec<(&str, Value)> = Vec::new();
                if use_q {
                    if let Ok(c) = self.hub.qobuz_collections("ALBUM", aq, 0) {
                        cands.extend(c.into_iter().take(8).map(|x| ("qobuz", x)));
                    }
                }
                if use_t {
                    if let Ok(c) = self.hub.tidal_collections("ALBUM", aq, 0) {
                        cands.extend(c.into_iter().take(8).map(|x| ("tidal", x)));
                    }
                }
                for (plat, col) in cands {
                    let title = util::or(util::s(&col, "title"), &util::s(&col, "name")).trim().to_string();
                    let artist = util::or(util::s(&col, "artist"), aq).trim().to_string();
                    let cid = util::st(&col, "id");
                    if title.is_empty() || cid.is_empty() {
                        continue;
                    }
                    let nq = aq.to_lowercase();
                    if !artist.to_lowercase().contains(&nq) && !title.to_lowercase().contains(&nq) {
                        continue;
                    }
                    let na = ALBUM_KEY.replace_all(&title.to_lowercase(), "").into_owned();
                    if !na.is_empty() && existing.contains(&na) {
                        continue;
                    }
                    let yr_raw = util::or(util::s(&col, "year"), &util::s(&col, "releaseDate"));
                    let yr: i64 = YEAR.find(&yr_raw).and_then(|m| m.as_str().parse().ok()).unwrap_or(0);
                    if yr != 0 && yr < min_year {
                        continue;
                    }
                    let dk = format!("{plat}:{cid}");
                    let tk = format!("t:{na}:{}", util::clip(&artist.to_lowercase(), 24));
                    if keys.contains(&dk) || keys.contains(&tk) {
                        continue;
                    }
                    keys.insert(dk);
                    keys.insert(tk);
                    found.push(json!({
                        "id": cid, "source": plat, "title": title, "artist": artist,
                        "year": if yr != 0 { yr.to_string() } else { util::clip(&yr_raw, 10) }, "yearNum": yr,
                        "tracks": util::i(&col, "tracks", 0), "cover": util::s(&col, "cover"), "matchedArtist": aq,
                    }));
                }
            }
            found.sort_by(|a, b| {
                util::i(b, "yearNum", 0)
                    .cmp(&util::i(a, "yearNum", 0))
                    .then_with(|| util::s(a, "artist").to_lowercase().cmp(&util::s(b, "artist").to_lowercase()))
                    .then_with(|| util::s(a, "title").to_lowercase().cmp(&util::s(b, "title").to_lowercase()))
            });
            found.truncate(60);
            let n = found.len();
            self.store.set_kv("release_radar_v1", &util::to_json(&json!({"items": found, "artists": seeds, "scannedAt": util::now_secs()})));
            self.logs.add("INFO", "radar", &format!("新碟雷达扫描完成：检索 {} 位艺人/厂牌，发现 {n} 张库外新碟", seeds.len()), actor);
            Ok(())
        })();
        {
            let mut r = self.radar.lock();
            r.0 = false;
            if let Err(e) = res {
                r.1 = e.to_string();
            }
        }
        self.get_release_radar()
    }

    pub fn trigger_release_radar_scan(self: &Arc<Self>, custom: Option<&Value>, sync: bool, actor: &str) -> Value {
        if sync {
            return self.run_release_radar_scan(custom, actor);
        }
        if !self.radar.lock().0 {
            let me = self.clone();
            let custom = custom.cloned();
            let actor = actor.to_string();
            std::thread::Builder::new().name("release-radar-scan".into()).spawn(move || me.run_release_radar_scan(custom.as_ref(), &actor)).ok();
        }
        let mut r = self.get_release_radar();
        r["scanning"] = json!(true);
        r
    }

    pub(super) fn spawn_radar_scheduler(self: &Arc<Self>) {
        let weak = Arc::downgrade(self);
        std::thread::Builder::new()
            .name("release-radar-sched".into())
            .spawn(move || {
                std::thread::sleep(Duration::from_secs(90));
                loop {
                    let Some(me) = weak.upgrade() else { return };
                    let cfg = me.radar_config();
                    let hours = util::i(&cfg, "autoScanHours", 0);
                    if hours > 0 {
                        let age = util::now_secs() - util::i(&me.get_release_radar(), "scannedAt", 0);
                        if age >= hours * 3600 {
                            let stm = me.hub.status_summary();
                            if util::b(&stm["qobuz"], "loggedIn") || util::b(&stm["tidal"], "loggedIn") {
                                me.run_release_radar_scan(None, "scheduler");
                            }
                        }
                    }
                    drop(me);
                    std::thread::sleep(Duration::from_secs(3600));
                }
            })
            .ok();
    }

    // ------------------------------------------------------------------ auto-scan & OpenList refresh

    pub fn auto_scan_config(&self) -> Value {
        let raw = self.store.get_kv_json("auto_scan_config_v1");
        let watch = self.store.get_kv("directory_watch_enabled", &std::env::var("LR_WATCH_SOURCES").unwrap_or_default())=="1";
        let enabled = util::b_or(&raw, "enabled", false);
        let interval = util::i(&raw, "intervalMinutes", 60).clamp(10, 1440 * 7);
        let refresh_openlist = util::b_or(&raw, "refreshOpenlist", true);
        let source_ids: Vec<String> = util::as_arr(raw.get("sourceIds"))
            .iter()
            .map(util::py_str)
            .filter(|s| !s.trim().is_empty())
            .collect();
        let last_run_at = util::i(&raw, "lastRunAt", 0);
        let last_summary = util::st(&raw, "lastSummary");
        let next_run_at = if enabled {
            if last_run_at > 0 { last_run_at + interval * 60 } else { util::now_secs() + 60 }
        } else {
            0
        };
        json!({
            "ok": true,
            "enabled": enabled,
            "intervalMinutes": interval,
            "refreshOpenlist": refresh_openlist,
            "sourceIds": source_ids,
            "lastRunAt": last_run_at,
            "nextRunAt": next_run_at,
            "watchEnabled": watch,
            "watchStatus": self.watch_status.lock().clone(),
            "lastSummary": last_summary,
            "scanning": self.store.is_scanning(),
        })
    }

    pub fn save_auto_scan_config(&self, body: &Value, actor: &str) -> Value {
        if let Some(enabled)=body.get("watchEnabled").and_then(Value::as_bool) {
            self.store.set_kv("directory_watch_enabled",if enabled {"1"} else {"0"});
        }
        let cur = self.store.get_kv_json("auto_scan_config_v1");
        let enabled = body.get("enabled").map(util::truthy).unwrap_or_else(|| util::b_or(&cur, "enabled", false));
        let interval = body
            .get("intervalMinutes")
            .map(|v| util::py_int(v, 60))
            .unwrap_or_else(|| util::i(&cur, "intervalMinutes", 60))
            .clamp(10, 1440 * 7);
        let refresh_openlist = body
            .get("refreshOpenlist")
            .map(util::truthy)
            .unwrap_or_else(|| util::b_or(&cur, "refreshOpenlist", true));
        let source_ids: Vec<String> = match body.get("sourceIds") {
            Some(Value::Array(a)) => a.iter().map(util::py_str).filter(|s| !s.trim().is_empty()).collect(),
            _ => util::as_arr(cur.get("sourceIds")).iter().map(util::py_str).filter(|s| !s.trim().is_empty()).collect(),
        };
        let next = json!({
            "enabled": enabled,
            "intervalMinutes": interval,
            "refreshOpenlist": refresh_openlist,
            "sourceIds": source_ids,
            "lastRunAt": util::i(&cur, "lastRunAt", 0),
            "lastSummary": util::st(&cur, "lastSummary"),
        });
        self.store.set_kv("auto_scan_config_v1", &util::to_json(&next));
        self.logs.add(
            "INFO",
            "sources",
            &format!(
                "更新定时增量扫描配置：{}，每 {} 分钟，OpenList 缓存刷新={}",
                if enabled { "已启用" } else { "已停用" },
                interval,
                if refresh_openlist { "开" } else { "关" }
            ),
            actor,
        );
        self.auto_scan_config()
    }

    pub fn run_auto_scan_cycle(self: &Arc<Self>, source_ids_override: Option<Vec<String>>, refresh_openlist: bool, actor: &str) -> ApiResult<Value> {
        if self.store.is_scanning() {
            return util::fail(409, "已有音源扫描任务正在运行中，请稍候");
        }
        let cfg = self.auto_scan_config();
        let wanted: HashSet<String> = source_ids_override
            .unwrap_or_else(|| util::as_arr(cfg.get("sourceIds")).iter().map(util::py_str).filter(|s| !s.is_empty()).collect())
            .into_iter()
            .collect();
        let enabled_sources: Vec<(String, String, String)> = self
            .store
            .list_sources(false)
            .into_iter()
            .filter(|s| util::b(s, "enabled"))
            .map(|s| (util::st(&s, "id"), util::st(&s, "name"), util::st(&s, "kind")))
            .filter(|(id, _, _)| wanted.is_empty() || wanted.contains(id))
            .collect();
        if enabled_sources.is_empty() {
            return util::fail(400, "没有可扫描的已启用音源");
        }
        let target_count = enabled_sources.len();
        let me = self.clone();
        let actor_owned = actor.to_string();
        std::thread::Builder::new()
            .name("auto-scan-cycle".into())
            .spawn(move || {
                let mut refreshed = 0usize;
                let mut scanned = 0usize;
                let mut failed = 0usize;
                let mut total_tracks = 0i64;
                for (sid, sname, kind) in &enabled_sources {
                    if refresh_openlist && kind == "webdav" {
                        if let Ok(drv) = me.store.get_driver(sid) {
                            if drv.refresh_upstream_cache("").unwrap_or(false) {
                                refreshed += 1;
                            }
                        }
                    }
                    match me.store.scheduled_scan(sid) {
                        Ok(res) => {
                            scanned += 1;
                            total_tracks += util::i(&res, "total", 0);
                        }
                        Err(e) => {
                            failed += 1;
                            me.logs.add("WARN", "sources", &format!("定时扫描「{sname}」失败: {}", e.message), &actor_owned);
                        }
                    }
                }
                let summary = format!(
                    "已增量扫描 {scanned} 个音源（刷新 OpenList 缓存 {refreshed} 次，索引 {total_tracks} 首{}）",
                    if failed > 0 { format!("，失败 {failed}") } else { String::new() }
                );
                let cur = me.store.get_kv_json("auto_scan_config_v1");
                let updated = json!({
                    "enabled": util::b_or(&cur, "enabled", false),
                    "intervalMinutes": util::i(&cur, "intervalMinutes", 60),
                    "refreshOpenlist": util::b_or(&cur, "refreshOpenlist", true),
                    "sourceIds": cur.get("sourceIds").cloned().unwrap_or_else(|| json!([])),
                    "lastRunAt": util::now_secs(),
                    "lastSummary": summary,
                });
                me.store.set_kv("auto_scan_config_v1", &util::to_json(&updated));
                me.logs.add("INFO", "sources", &format!("自动巡检完成：{summary}"), &actor_owned);
            })
            .ok();
        Ok(json!({
            "ok": true,
            "started": true,
            "targetCount": target_count,
            "message": format!("已启动后台巡检（{} 个音源，{}刷新 OpenList 缓存）", target_count, if refresh_openlist { "先" } else { "不" }),
        }))
    }

    pub(super) fn spawn_auto_scan_scheduler(self: &Arc<Self>) {
        let weak = Arc::downgrade(self);
        std::thread::Builder::new()
            .name("auto-scan-sched".into())
            .spawn(move || {
                std::thread::sleep(Duration::from_secs(75));
                loop {
                    let Some(me) = weak.upgrade() else { return };
                    let cfg = me.auto_scan_config();
                    if util::b(&cfg, "enabled") && !me.store.is_scanning() {
                        let interval = util::i(&cfg, "intervalMinutes", 60).max(10) * 60;
                        let last = util::i(&cfg, "lastRunAt", 0);
                        let now = util::now_secs();
                        // Avoid triggering while someone is actively streaming from a rate-limited cloud drive
                        if now - last >= interval && me.store.active_streams.load(std::sync::atomic::Ordering::Relaxed) == 0 {
                            let refresh = util::b_or(&cfg, "refreshOpenlist", true);
                            let _ = me.run_auto_scan_cycle(None, refresh, "scheduler");
                        }
                    }
                    drop(me);
                    std::thread::sleep(Duration::from_secs(60));
                }
            })
            .ok();
    }

    // ------------------------------------------------------------------ overview & actions

    fn read_service_logs(&self, limit: i64) -> Vec<String> {
        let mut cmd = std::process::Command::new("journalctl");
        cmd.args(["-u", "listening-room-web", "-n", &limit.clamp(10, 300).to_string(), "--no-pager", "-o", "short-iso"]);
        match probe::run_with_timeout(&mut cmd, Duration::from_secs(3)) {
            Some((out, _)) if !out.trim().is_empty() => out.trim().lines().map(String::from).collect(),
            _ => vec![],
        }
    }

    pub fn build_admin_overview(&self, current_user: &str) -> Value {
        let summary = match self.store.mirror.summary(DEVICE_ID) {
            Value::Null => json!({"tracks": 0, "albums": 0}),
            s => s,
        };
        let cls = self.store.mirror.query_classical(DEVICE_ID, &json!({"action": "classical"})).unwrap_or(json!({}));
        let cls_stats = cls.get("stats").cloned().unwrap_or(json!({"works": 0, "composers": 0, "performers": 0, "albums": 0, "tracks": 0}));
        let storage = self.storage_breakdown();
        let mut players: Vec<Value> = self
            .sessions_snapshot()
            .into_iter()
            .filter(|ps| !(ps.session_key == DEFAULT_SESSION_KEY && ps.queue.is_empty()))
            .map(|ps| {
                let cur = ps.current().cloned();
                json!({
                    "sessionKey": ps.session_key,
                    "username": if !ps.username.is_empty() { ps.username.clone() } else if ps.session_key == DEFAULT_SESSION_KEY { "MCP/系统".into() } else { String::new() },
                    "playing": ps.playing, "quality": ps.quality, "volume": ps.volume, "queueTotal": ps.queue.len(),
                    "lastActive": ps.last_active as i64,
                    "nowPlaying": cur.map(|c| json!({
                        "id": c.get("id").cloned().unwrap_or(Value::Null), "title": util::s(&c, "title"), "artist": util::s(&c, "artist"),
                        "album": util::s(&c, "album"), "audioBadge": util::or(util::s(&c, "audioBadge"), &util::s(&c, "audioFormat")),
                    })),
                })
            })
            .collect();
        players.sort_by(|a, b| util::b(b, "playing").cmp(&util::b(a, "playing")).then_with(|| util::i(b, "lastActive", 0).cmp(&util::i(a, "lastActive", 0))));
        let tools = crate::mcp::tools();
        let resources = crate::mcp::resources();
        let recent_batches = util::i(&self.store.mcp_batches_list("", "applied", 0, 1), "total", 0);
        let users_list = self.auth.list_users_detailed();
        let pending_count = users_list.iter().filter(|u| util::b(u, "pending")).count();
        json!({
            "currentUser": current_user,
            "server": {
                "version": crate::BUILD_VERSION,
                "gitSha": crate::BUILD_GIT_SHA,
                "engineVersion": "web-2.0-rs",
                "startedAt": self.started_at as i64, "uptimeSec": (util::now_f64() - self.started_at).max(0.0) as i64,
                "dataDir": self.store.data_dir.to_string_lossy(), "hostName": hostname(),
            },
            "library": {"tracks": util::i(&summary, "tracks", 0), "albums": util::i(&summary, "albums", 0), "classical": cls_stats, "scan": self.store.scan_snapshot()},
            "sources": self.store.list_sources(true),
            "webdavConnections": self.store.list_webdav_connections(true),
            "streaming": self.hub.status_summary(), "downloads": self.downloads.list_jobs(120),
            "users": users_list, "pendingUsersCount": pending_count,
            "invites": self.auth.list_invites(), "registration": self.auth.get_registration_config(),
            "sessions": self.auth.list_sessions(), "activePlayers": players,
            "cache": storage["audioCache"], "storage": storage,
            "centralRelay": self.central.get().map(|c| c.status()).unwrap_or(Value::Null),
            "relayHub": self.relay.summary(), "aiConfig": self.ai.handle_config(&json!({})),
            "mcp": {
                "token": *self.mcp_token.lock(),
                "readonlyToken": *self.mcp_readonly_token.lock(),
                "toolsCount": tools.len(),
                "resourcesCount": resources.len(),
                "appliedBatchesCount": recent_batches,
                "tools": tools.iter().map(|t| json!({"name": t["name"], "description": t.get("description").cloned().unwrap_or(json!(""))})).collect::<Vec<_>>(),
            },
        })
    }

    pub fn handle_admin_action(self: &Arc<Self>, body: &Value, current_user: &str) -> ApiResult<Value> {
        let action = util::st(body, "action");
        let me = current_user.trim().to_lowercase();
        match action.as_str() {
            "cache-clear" => {
                let target = util::or(util::st(body, "target"), "audio").to_lowercase();
                let (mut removed, mut freed) = (0i64, 0i64);
                if target == "audio" || target == "all" {
                    let r = self.cache.clear();
                    removed += util::i(&r, "removed", 0);
                    freed += util::i(&r, "freedBytes", 0);
                }
                if target == "ext_art" || target == "all" {
                    if let Ok(rd) = std::fs::read_dir(self.store.data_dir.join("ext_art_cache")) {
                        for e in rd.flatten() {
                            if let Some(m) = e.metadata().ok().filter(|m| m.is_file()) {
                                if std::fs::remove_file(e.path()).is_ok() {
                                    removed += 1;
                                    freed += m.len() as i64;
                                }
                            }
                        }
                    }
                }
                self.logs.add("INFO", "cache", &format!("清理缓存 ({target}): 移除 {removed} 个文件，释放 {freed} 字节"), current_user);
                let storage = self.storage_breakdown();
                Ok(json!({"removed": removed, "freedBytes": freed, "cache": storage["audioCache"], "storage": storage}))
            }
            "session-revoke" => {
                let sid = util::st(body, "sessionId");
                if sid.is_empty() {
                    return util::fail(400, "缺少会话 ID");
                }
                let ok = self.auth.revoke_session(&sid);
                self.relay.evict_device(&sid);
                self.logs.add("INFO", "auth", &format!("撤销会话 {}…", util::clip(&sid, 8)), current_user);
                Ok(json!({"ok": ok, "sessions": self.auth.list_sessions(), "users": self.auth.list_users_detailed()}))
            }
            "user-role" => {
                let target = util::st(body, "username").to_lowercase();
                let role = util::st(body, "role").to_lowercase();
                if target == me && role != "admin" {
                    return util::fail(400, "不能取消当前登录账号的管理员权限");
                }
                let r = self.auth.set_user_role(&target, &role)?;
                self.logs.add("INFO", "auth", &format!("修改用户 {target} 角色为 {r}"), current_user);
                Ok(json!({"ok": true, "username": target, "role": r, "users": self.auth.list_users_detailed()}))
            }
            "user-disable" => {
                let target = util::st(body, "username").to_lowercase();
                let disabled = util::b(body, "disabled");
                if target == me && disabled {
                    return util::fail(400, "不能停用当前正在登录的管理员账号");
                }
                let eff = self.auth.set_user_disabled(&target, disabled)?;
                if eff {
                    self.relay.evict_user_devices(&target);
                }
                self.logs.add(if eff { "WARN" } else { "INFO" }, "auth", &format!("{}用户 {target}", if eff { "停用" } else { "启用" }), current_user);
                Ok(json!({"ok": true, "username": target, "disabled": eff, "users": self.auth.list_users_detailed(), "sessions": self.auth.list_sessions()}))
            }
            "user-permissions" => {
                let target = util::st(body, "username").to_lowercase();
                let Some(p) = body.get("permissions").filter(|p| p.is_object()) else { return util::fail(400, "缺少用户名或权限配置") };
                if target.is_empty() {
                    return util::fail(400, "缺少用户名或权限配置");
                }
                let up = self.auth.set_user_permissions(&target, p)?;
                self.logs.add("INFO", "auth", &format!("更新用户 {target} 权限: {}", util::to_json(&Value::Object(up.clone()))), current_user);
                Ok(json!({"ok": true, "username": target, "permissions": up, "users": self.auth.list_users_detailed()}))
            }
            "users-list" => Ok(json!({
                "users": self.auth.list_users_detailed(),
                "sessions": self.auth.list_sessions(),
                "invites": self.auth.list_invites(),
                "registration": self.auth.get_registration_config(),
                "currentUser": current_user,
            })),
            "user-approve" => {
                let target = util::st(body, "username").to_lowercase();
                let perms = body.get("permissions").filter(|v| v.is_object());
                self.auth.approve_user(&target, perms)?;
                self.logs.add("INFO", "auth", &format!("审核通过新用户 {target}"), current_user);
                Ok(json!({"ok": true, "username": target, "users": self.auth.list_users_detailed()}))
            }
            "user-reject" => {
                let target = util::st(body, "username").to_lowercase();
                self.auth.reject_user(&target)?;
                self.logs.add("WARN", "auth", &format!("拒绝并删除待审核申请 {target}"), current_user);
                Ok(json!({"ok": true, "username": target, "users": self.auth.list_users_detailed()}))
            }
            "registration-config" => {
                let cfg = self.auth.save_registration_config(body)?;
                self.logs.add("INFO", "auth", &format!("更新自助注册策略: {}", util::to_json(&cfg)), current_user);
                Ok(json!({"ok": true, "registration": cfg}))
            }
            "invite-create" => {
                let note = util::st(body, "note");
                let max_uses = util::i(body, "maxUses", 1);
                let expires_days = util::i(body, "expiresDays", 7);
                let auto_approve = body.get("autoApprove").map(util::truthy).unwrap_or(true);
                let perms = body.get("permissions").filter(|v| v.is_object());
                let inv = self.auth.create_invite(current_user, &note, max_uses, expires_days, auto_approve, perms)?;
                self.logs.add("INFO", "auth", &format!("生成邀请码 {}", util::s(&inv, "code")), current_user);
                Ok(json!({"ok": true, "invite": inv, "invites": self.auth.list_invites()}))
            }
            "invite-revoke" => {
                let code = util::st(body, "code");
                let ok = self.auth.revoke_invite(&code)?;
                self.logs.add("WARN", "auth", &format!("作废邀请码 {code}"), current_user);
                Ok(json!({"ok": ok, "invites": self.auth.list_invites()}))
            }
            "invite-delete" => {
                let code = util::st(body, "code");
                let ok = self.auth.delete_invite(&code)?;
                self.logs.add("INFO", "auth", &format!("删除邀请码 {code}"), current_user);
                Ok(json!({"ok": ok, "invites": self.auth.list_invites()}))
            }
            "library-stats" => Ok(self.admin_library_stats()),
            "library-tracks" => Ok(self.admin_library_tracks(body)),
            "artist-merges-overview" => Ok(self.store.artist_merge_overview()),
            "artist-merge-batch" => {
                let raw_groups = util::as_arr(body.get("groups"));
                let mut groups: Vec<(String, Vec<String>)> = Vec::new();
                for g in raw_groups {
                    let canon = util::st(g, "canonicalName");
                    let aliases: Vec<String> = util::as_arr(g.get("aliases"))
                        .iter()
                        .map(util::py_str)
                        .filter(|s| !s.trim().is_empty())
                        .collect();
                    if !canon.is_empty() && !aliases.is_empty() {
                        groups.push((canon, aliases));
                    }
                }
                let (merged_groups, merged_aliases) = self.store.merge_artists_batch(&groups)?;
                self.logs.add(
                    "INFO",
                    "library",
                    &format!("批量合并 {merged_groups} 组歌手（共 {merged_aliases} 个别名）"),
                    current_user,
                );
                let mut ov = self.store.artist_merge_overview();
                if let Value::Object(ref mut m) = ov {
                    m.insert("ok".into(), json!(true));
                    m.insert("mergedGroups".into(), json!(merged_groups));
                    m.insert("mergedAliases".into(), json!(merged_aliases));
                }
                Ok(ov)
            }
            "artist-merge-ignore" => {
                let restore_all = util::b(body, "restoreAll");
                let sigs: Vec<String> = util::as_arr(body.get("sigs"))
                    .iter()
                    .map(util::py_str)
                    .filter(|s| !s.trim().is_empty())
                    .collect();
                let ignored_count = self.store.update_artist_merge_ignored(&sigs, restore_all);
                let mut ov = self.store.artist_merge_overview();
                if let Value::Object(ref mut m) = ov {
                    m.insert("ok".into(), json!(true));
                    m.insert("ignoredCount".into(), json!(ignored_count));
                }
                Ok(ov)
            }
            "artist-ai-suggest" => self.admin_artist_ai_suggest(current_user),
            "library-ai-diagnose" => self.admin_library_ai_diagnose(current_user),
            "library-apply-tag-mappings" => self.admin_library_apply_tag_mappings(body, current_user),
            "library-ai-enrich-selected" => self.admin_library_ai_enrich_selected(body),
            "library-apply-ai-enrich" => self.admin_library_apply_ai_enrich(body, current_user),
            "library-governance-rules-get" => Ok(self.store.get_governance_rules()),
            "library-governance-rules-save" => {
                let auto_apply = body.get("autoApplyOnIngest").map(util::truthy);
                let g_rules = body.get("genreRules").and_then(Value::as_object);
                let c_rules = body.get("countryRules").and_then(Value::as_object);
                let merge_mode = util::b(body, "merge");
                let mut res = self.store.save_governance_rules(auto_apply, g_rules, c_rules, merge_mode);
                if util::b(body, "applyNow") {
                    if let Ok(applied) = self.store.apply_persisted_governance_rules_all() {
                        if let Value::Object(ref mut m) = res {
                            m.insert("updatedTracks".into(), applied.get("updatedTracks").cloned().unwrap_or(json!(0)));
                        }
                    }
                }
                self.logs.add("INFO", "library", "更新曲库自动入库治理规则", current_user);
                Ok(res)
            }
            "library-governance-rules-apply" => {
                let res = self.store.apply_persisted_governance_rules_all()?;
                let n = util::i(&res, "updatedTracks", 0);
                self.logs.add("INFO", "library", &format!("全库重跑持久化治理规则：更新 {n} 首曲目"), current_user);
                Ok(res)
            }
            "library-albums-audit" => {
                let filter = util::st(body, "filter");
                let sid = util::st(body, "sourceId");
                let q = util::st(body, "q");
                let limit = util::i(body, "limit", 60).clamp(1, 200) as usize;
                let offset = util::i(body, "offset", 0).max(0) as usize;
                Ok(self.store.audit_albums_for_governance(&filter, &sid, &q, limit, offset))
            }
            "library-cover-search" => self.admin_library_cover_search(body),
            "library-cover-apply" => self.admin_library_cover_apply(body, current_user),
            "library-cover-batch-fill" => self.admin_library_cover_batch_fill(body, current_user),
            "auto-scan-get" => Ok(self.auto_scan_config()),
            "auto-scan-save" => Ok(self.save_auto_scan_config(body, current_user)),
            "auto-scan-run-now" => {
                let refresh = util::b_or(body, "refreshOpenlist", true);
                let sids = body
                    .get("sourceIds")
                    .and_then(Value::as_array)
                    .map(|a| a.iter().map(util::py_str).filter(|s| !s.is_empty()).collect::<Vec<_>>())
                    .filter(|v| !v.is_empty());
                self.run_auto_scan_cycle(sids, refresh, current_user)
            }
            "source-refresh-openlist" => {
                let sid = util::st(body, "sourceId");
                if sid.is_empty() {
                    return util::fail(400, "缺少 sourceId");
                }
                self.run_auto_scan_cycle(Some(vec![sid]), true, current_user)
            }
            "artist-merge" => {
                let canon = util::st(body, "canonicalName");
                let aliases: Vec<String> = util::as_arr(body.get("aliases"))
                    .iter()
                    .map(util::py_str)
                    .filter(|s| !s.trim().is_empty())
                    .collect();
                let count = self.store.merge_artists(&aliases, &canon)?;
                self.logs.add(
                    "INFO",
                    "library",
                    &format!("合并 {count} 个歌手别名至「{canon}」: {}", aliases.join(", ")),
                    current_user,
                );
                let mut ov = self.store.artist_merge_overview();
                if let Value::Object(ref mut m) = ov {
                    m.insert("ok".into(), json!(true));
                    m.insert("mergedCount".into(), json!(count));
                }
                Ok(ov)
            }
            "artist-unmerge" => {
                let ak = util::st(body, "aliasKey");
                let canon = util::st(body, "canonicalName");
                let removed = if !ak.is_empty() {
                    self.store.unmerge_artist_alias(&ak)? as usize
                } else {
                    self.store.unmerge_artist_canonical(&canon)?
                };
                self.logs.add(
                    "INFO",
                    "library",
                    &format!("撤销歌手合并规则 ({removed} 条): {}", if !ak.is_empty() { ak } else { canon }),
                    current_user,
                );
                let mut ov = self.store.artist_merge_overview();
                if let Value::Object(ref mut m) = ov {
                    m.insert("ok".into(), json!(true));
                    m.insert("removedCount".into(), json!(removed));
                }
                Ok(ov)
            }
            "library-edit-track" => self.admin_edit_track(body, current_user),
            "classical-batch-edit-index" => self.admin_classical_batch_edit(body, current_user),
            "library-batch-meta" => self.admin_batch_meta(body, current_user),
            "library-delete-tracks" => self.admin_delete_tracks(util::as_arr(body.get("ids")), current_user),
            "library-verify-lossless" => {
                let ids = match body.get("ids").filter(|v| util::truthy(v)) {
                    Some(Value::Array(a)) => a.clone(),
                    _ => if util::b(body, "id") { vec![body["id"].clone()] } else { vec![] },
                };
                self.verify_tracks_lossless(&ids, current_user)
            }
            "release-radar" => Ok(self.get_release_radar()),
            "release-radar-scan" => Ok(self.trigger_release_radar_scan(body.get("artists"), util::b(body, "sync"), current_user)),
            "release-radar-watchlist" => Ok(self.save_release_radar_config(body.get("watchlist"), body.get("autoScanHours"), current_user)),
            "listening-stats" => Ok(self.store.get_listening_stats(util::i(body, "days", 30), &util::s(body, "username"))),
            "peq" => crate::services::peq_handle(&self.store, Some(&self.ai), body, current_user),
            "library-health-scan" => Ok(self.health.scan()),
            "classical-governance-audit" => self.health.classical_governance_audit(body),
            "classical-governance-suggest" => self.health.classical_governance_suggest(body),
            "classical-governance-apply" => self.admin_classical_governance_apply(body, current_user),
            "classical-directory-preview" => crate::classical_directory_preview::directory_preview(&self.store, body),
            #[cfg(target_os = "linux")]
            "classical-physical-manifest-sources" => Ok(crate::classical_physical_jobs::sources(&self.store)),
            #[cfg(target_os = "linux")]
            "classical-physical-manifest-start" => crate::classical_physical_jobs::start(&self.store, body),
            #[cfg(target_os = "linux")]
            "classical-physical-manifest-status" => crate::classical_physical_jobs::status(body),
            #[cfg(not(target_os = "linux"))]
            "classical-physical-manifest-sources" | "classical-physical-manifest-start" | "classical-physical-manifest-status" | "classical-physical-manifest-cancel" => util::fail(501, "该系统不支持安全物理清单"),
            #[cfg(target_os = "linux")]
            "classical-physical-manifest-cancel" => crate::classical_physical_jobs::cancel(body),
            "library-dedupe-delete" => {
                let me2 = self.clone();
                let actor = current_user.to_string();
                self.health.dedupe_delete(util::as_arr(body.get("ids")), util::b(body, "deleteFiles"), &move |ids| me2.admin_delete_tracks(ids, &actor), current_user)
            }
            "library-batch-enrich" => Ok(self.health.start_batch_enrich(&util::or(util::s(body, "mode"), "lyrics"), util::i(body, "limit", 80), current_user)),
            "library-batch-enrich-status" => Ok(self.health.enrich_status()),
            "library-batch-enrich-stop" => Ok(self.health.stop_batch_enrich()),
            "zh-names-preview" => self.zh_names.preview(body),
            "zh-names-start" => self.zh_names.start(body, current_user),
            "zh-names-pause" => Ok(self.zh_names.pause()),
            "zh-names-cancel" => self.zh_names.cancel(body),
            "zh-names-status" => self.zh_names.status_checked(body),
            "zh-names-jobs" => Ok(self.zh_names.jobs()),
            "zh-names-issues" => self.zh_names.issues_checked(body),
            "zh-names-resolve" => self.zh_names.resolve(body, current_user),
            "zh-names-rollback" => self.zh_names.rollback(body, current_user),
            "zh-names-display-mode" => {
                let req_mode = util::st(body, "mode");
                let mode = if req_mode.is_empty() {
                    self.store.zh_display_mode()
                } else {
                    let norm = crate::sources::store::normalize_zh_display_mode(&req_mode);
                    let saved = self.store.set_zh_display_mode(norm);
                    // Refresh live playback session queues so now-playing & queue names reflect immediately
                    for ps in self.sessions.lock().values_mut() {
                        let mut changed = false;
                        for qt in ps.queue.iter_mut().chain(ps.unshuffled.iter_mut()) {
                            let tid = util::py_int(qt.get("id").unwrap_or(&json!(0)), 0);
                            if tid < 0 {
                                if let Some(mut rt) = self.store.get_remote_track(tid) {
                                    rt["isLocal"] = json!(true);
                                    rt["streamUrl"] = json!(format!("/api/stream/{tid}"));
                                    *qt = rt;
                                    changed = true;
                                }
                            }
                        }
                        if changed {
                            ps.queue_revision += 1;
                        }
                    }
                    self.logs.add("INFO", "zh_names", &format!("切换曲库名称展示模式为: {saved}"), current_user);
                    saved
                };
                Ok(json!({
                    "ok": true,
                    "mode": mode,
                    "translatedTracks": self.store.zh_translated_track_count(),
                }))
            }
            "archive-status" => Ok(self.archive.status(&util::s(body, "sourceId"))),
            "archive-start" => self.archive.start(body, current_user),
            "archive-cancel" => Ok(self.archive.cancel()),
            "archive-config" => Ok(self.archive.save_config(body, current_user)),
            "backup-export" => {
                self.logs.add("INFO", "backup", "导出全库用户资产备份（收藏/歌单/标签/书签/词典）", current_user);
                Ok(self.store.export_user_backup())
            }
            "backup-restore" => {
                let data = body.get("data").unwrap_or(body);
                let res = self.store.import_user_backup(data);
                self.logs.add("INFO", "backup", &format!("导入恢复用户资产备份: {}", util::to_json(&res["restored"])), current_user);
                Ok(res)
            }
            "cache-pins" => {
                let op = util::or(util::st(body, "op"), "list").to_lowercase();
                if op == "pin" || op == "unpin" {
                    let tid = util::py_int(body.get("trackId").or(body.get("id")).unwrap_or(&json!(0)), 0);
                    if tid == 0 {
                        return Err(ApiError::bad("缺少 trackId"));
                    }
                    let pinned = op == "pin";
                    self.store.set_cache_pin(tid, pinned);
                    self.logs.add("INFO", "cache", &format!("{}缓存曲目 #{tid}", if pinned { "锁定保护" } else { "取消锁定" }), current_user);
                }
                let ids: Vec<i64> = self.store.pinned_cache_ids().into_iter().collect();
                let items: Vec<Value> = ids
                    .iter()
                    .map(|&tid| {
                        let tr = self.store.get_remote_track(tid);
                        json!({
                            "id": tid,
                            "title": tr.as_ref().map(|t| util::s(t, "title")).unwrap_or_else(|| format!("曲目 #{tid}")),
                            "artist": tr.as_ref().map(|t| util::s(t, "artist")).unwrap_or_default(),
                            "album": tr.as_ref().map(|t| util::s(t, "album")).unwrap_or_default(),
                            "audioBadge": tr.as_ref().map(|t| util::s(t, "audioBadge")).unwrap_or_default(),
                        })
                    })
                    .collect();
                Ok(json!({"ok": true, "pins": items, "cacheStats": self.cache.stats()}))
            }
            "alert-webhook" => {
                let op = util::or(util::st(body, "op"), "get").to_lowercase();
                match op.as_str() {
                    "save" => {
                        let url = util::st(body, "url");
                        self.store.set_alert_webhook(&url);
                        self.logs.add("INFO", "alert", if url.is_empty() { "清除存储源异常 Webhook 告警地址" } else { "更新存储源异常 Webhook 告警地址" }, current_user);
                        Ok(json!({"ok": true, "url": url}))
                    }
                    "test" => {
                        let url = util::st(body, "url");
                        self.store.test_alert_webhook(&url).map_err(ApiError::bad)?;
                        Ok(json!({"ok": true, "sent": true}))
                    }
                    _ => Ok(json!({"ok": true, "url": self.store.get_alert_webhook()})),
                }
            }
            "mcp-batches-list" => Ok(self.store.mcp_batches_list(
                &util::s(body, "kind"),
                &util::s(body, "status"),
                util::i(body, "offset", 0).max(0) as usize,
                util::i(body, "limit", 50).clamp(1, 200) as usize,
            )),
            "classical-guide-list" => Ok(self.store.classical_guide_list(
                &util::s(body, "composerKey"),
                &util::s(body, "code"),
                &util::s(body, "query"),
                util::b(body, "onlyPersisted"),
                util::b(body, "onlyMissing"),
                util::i(body, "offset", 0).max(0) as usize,
                util::i(body, "limit", 150).clamp(1, 200) as usize,
            )),
            "classical-guide-save" => {
                let items: Vec<Value> = if let Some(arr) = body.get("items").and_then(Value::as_array) {
                    arr.clone()
                } else {
                    vec![json!({
                        "composerKey": util::st(body, "composerKey"),
                        "code": util::st(body, "code"),
                        "introduction": util::s(body, "introduction"),
                        "expectedRevision": body.get("expectedRevision").cloned().unwrap_or(Value::Null),
                    })]
                };
                let exp_global = body.get("expectedGlobalRevision").and_then(Value::as_i64);
                let actor = util::or(current_user.trim().to_string(), "admin");
                let res = self.store.classical_guide_apply(&items, exp_global, &actor)?;
                self.logs.add(
                    "INFO",
                    "classical_guide",
                    &format!("管理后台更新古典作品介绍，批次 {}", util::s(&res, "batchId")),
                    current_user,
                );
                Ok(res)
            }
            "mcp-batch-detail" => self.store.mcp_batch_detail(&util::s(body, "batchId")),
            "mcp-batch-rollback" => {
                let bid = util::st(body, "batchId");
                let preview = util::b(body, "preview");
                let force = util::b(body, "force");
                let res = self.store.mcp_batch_rollback(&bid, preview, force)?;
                if !preview {
                    self.logs.add(
                        "WARN",
                        "rollback",
                        &format!("管理后台回滚 MCP 变更批次 {bid}: 恢复 {} 项", util::i(&res, "restored", 0)),
                        current_user,
                    );
                }
                Ok(res)
            }
            "logs" => {
                let limit = util::i(body, "limit", 150);
                Ok(json!({"events": self.logs.list(limit, &util::s(body, "level")), "serviceLogs": self.read_service_logs(limit)}))
            }
            a => Err(ApiError::bad(format!("未知后台操作: {a}"))),
        }
    }
}

fn hostname() -> String {
    std::fs::read_to_string("/proc/sys/kernel/hostname").map(|s| s.trim().to_string()).unwrap_or_default()
}

#[cfg(test)]
mod classical_metadata_write_tests {
    use super::*;

    fn schema(db: &rusqlite::Connection) {
        db.execute_batch("CREATE TABLE source_tracks (id INTEGER PRIMARY KEY, meta_json TEXT NOT NULL, tags_enriched INTEGER NOT NULL DEFAULT 0); INSERT INTO source_tracks VALUES (1,'{\"composer\":\"Bach\",\"work\":\"Suite\",\"extra\":\"preserve\"}',0);").unwrap();
    }

    #[test]
    fn concurrent_patches_preserve_unrelated_fields() {
        let tmp = tempfile::NamedTempFile::new().unwrap();
        let db = rusqlite::Connection::open(tmp.path()).unwrap();
        schema(&db);
        let barrier = Arc::new(std::sync::Barrier::new(3));
        let mut handles = Vec::new();
        for patch in [json!({"composer":"Mozart", "expected":{"composer":"Bach"}}), json!({"work":"Sonata", "expected":{"work":"Suite"}})] {
            let path = tmp.path().to_owned();
            let barrier = barrier.clone();
            handles.push(std::thread::spawn(move || {
                let mut db = rusqlite::Connection::open(path).unwrap();
                db.busy_timeout(Duration::from_secs(5)).unwrap();
                barrier.wait();
                patch_track_metadata(&mut db, 1, &patch).unwrap();
            }));
        }
        barrier.wait();
        for h in handles { h.join().unwrap(); }
        let raw: String = db.query_row("SELECT meta_json FROM source_tracks WHERE id=1", [], |r| r.get(0)).unwrap();
        let value: Value = serde_json::from_str(&raw).unwrap();
        assert_eq!(value["composer"], "Mozart");
        assert_eq!(value["work"], "Sonata");
        assert_eq!(value["extra"], "preserve");
    }

    #[test]
    fn concurrent_same_field_rejects_stale_snapshot_atomically() {
        let tmp = tempfile::NamedTempFile::new().unwrap();
        let db = rusqlite::Connection::open(tmp.path()).unwrap();
        schema(&db);
        let barrier = Arc::new(std::sync::Barrier::new(3));
        let mut handles = Vec::new();
        for composer in ["Mozart", "Chopin"] {
            let path = tmp.path().to_owned();
            let barrier = barrier.clone();
            handles.push(std::thread::spawn(move || {
                let mut db = rusqlite::Connection::open(path).unwrap();
                db.busy_timeout(Duration::from_secs(5)).unwrap();
                barrier.wait();
                patch_track_metadata(&mut db, 1, &json!({"composer":composer,"work":composer,"expected":{"composer":"Bach","work":"Suite"}}))
            }));
        }
        barrier.wait();
        let results: Vec<_> = handles.into_iter().map(|h| h.join().unwrap()).collect();
        assert_eq!(results.iter().filter(|r| r.is_ok()).count(), 1);
        assert_eq!(results.iter().filter(|r| matches!(r, Err(e) if e.status == 409)).count(), 1);
        let raw: String = db.query_row("SELECT meta_json FROM source_tracks WHERE id=1", [], |r| r.get(0)).unwrap();
        let value: Value = serde_json::from_str(&raw).unwrap();
        assert_eq!(value["composer"], value["work"]);
        assert_eq!(value["extra"], "preserve");
    }

    #[test]
    fn expected_validation_and_empty_values() {
        let mut db = rusqlite::Connection::open_in_memory().unwrap();
        schema(&db);
        for body in [json!({"composer":"Mozart", "expected":null}), json!({"composer":"Mozart", "expected":{}}), json!({"composer":"Mozart", "expected":{"composer":42}})] {
            assert_eq!(patch_track_metadata(&mut db, 1, &body).unwrap_err().status, 400);
        }
        assert_eq!(patch_track_metadata(&mut db, 1, &json!({"composer":"Mozart", "work":"Sonata", "expected":{"composer":"Bach","work":"stale"}})).unwrap_err().status, 409);
        let raw: String = db.query_row("SELECT meta_json FROM source_tracks WHERE id=1", [], |r| r.get(0)).unwrap();
        assert_eq!(serde_json::from_str::<Value>(&raw).unwrap()["composer"], "Bach");
        patch_track_metadata(&mut db, 1, &json!({"part":"I", "expected":{"part":null}})).unwrap();
        patch_track_metadata(&mut db, 1, &json!({"conductor":"Name", "expected":{"conductor":""}})).unwrap();
        // The original unguarded API remains compatible.
        patch_track_metadata(&mut db, 1, &json!({"composer":"Mozart"})).unwrap();
    }

    #[test]
    fn errors_do_not_report_success_or_discard_metadata() {
        let mut db = rusqlite::Connection::open_in_memory().unwrap();
        schema(&db);
        assert_eq!(patch_track_metadata(&mut db, 99, &json!({"composer":"Bach"})).unwrap_err().status, 404);
        db.execute("UPDATE source_tracks SET meta_json='not-json' WHERE id=1", []).unwrap();
        assert!(patch_track_metadata(&mut db, 1, &json!({"composer":"Bach"})).is_err());
        let before: String = db.query_row("SELECT meta_json FROM source_tracks WHERE id=1", [], |r| r.get(0)).unwrap();
        assert_eq!(before, "not-json");
        db.execute("UPDATE source_tracks SET meta_json='{}' WHERE id=1", []).unwrap();
        db.execute_batch("PRAGMA query_only=ON;").unwrap();
        assert!(patch_track_metadata(&mut db, 1, &json!({"composer":"Bach"})).is_err());
        let after: String = db.query_row("SELECT meta_json FROM source_tracks WHERE id=1", [], |r| r.get(0)).unwrap();
        assert_eq!(after, "{}");
    }
}

#[cfg(test)]
mod classical_batch_index_tests {
    use super::*;
    fn database() -> rusqlite::Connection {
        let db = rusqlite::Connection::open_in_memory().unwrap();
        db.execute_batch("CREATE TABLE sources(id TEXT PRIMARY KEY, enabled INTEGER, library_type TEXT, kind TEXT, config_json TEXT);
            CREATE TABLE source_tracks(id INTEGER PRIMARY KEY, source_id TEXT, meta_json TEXT NOT NULL, tags_enriched INTEGER NOT NULL DEFAULT 0);
            INSERT INTO sources VALUES('classical',1,'classical','local','{\"path\":\"/music/music/Classical\"}'),('disabled',0,'classical','local','{\"path\":\"/music/music/Classical\"}'),('standard',1,'standard','local','{\"path\":\"/music/music/Classical\"}'),('outside',1,'classical','local','{\"path\":\"/music/music/Other\"}'),('remote',1,'classical','webdav','{\"path\":\"/music/music/Classical\"}');
            INSERT INTO source_tracks VALUES(1,'classical','{\"composer\":\"Various Composers\",\"extra\":\"keep\"}',0),
            (2,'classical','{\"composer\":\"Bach\",\"work\":\"Suite\"}',0),
            (3,'standard','{}',0),(4,'disabled','{}',0),(5,'outside','{}',0),(6,'remote','{}',0);").unwrap();
        db
    }
    fn read(db: &rusqlite::Connection, id: i64) -> String {
        db.query_row("SELECT meta_json FROM source_tracks WHERE id=?", [id], |r| r.get(0)).unwrap()
    }
    #[test]
    fn applies_multiple_reviewed_edits_and_preserves_other_fields() {
        let mut db = database();
        let body = json!({"items":[
            {"id":1,"sourceId":"classical","fields":{"composer":"Bach"},"expected":{"composer":"Various Composers"}},
            {"id":2,"sourceId":"classical","fields":{"work":"Sonata","part":"I"},"expected":{"work":"Suite","part":null}}
        ]});
        assert_eq!(patch_classical_batch(&mut db, &body).unwrap(), vec![1,2]);
        let a: Value=serde_json::from_str(&read(&db,1)).unwrap();
        let b: Value=serde_json::from_str(&read(&db,2)).unwrap();
        assert_eq!(a["extra"],"keep"); assert_eq!(a["composer"],"Bach");
        assert_eq!(b["work"],"Sonata"); assert_eq!(b["part"],"I");
    }
    #[test]
    fn accepts_negative_stable_track_ids_and_rejects_zero() {
        let mut db = database();
        db.execute("INSERT INTO source_tracks VALUES(-21,'classical','{}',0)", []).unwrap();
        let item = json!({"id":-21,"sourceId":"classical","fields":{"composer":"Bach"},"expected":{"composer":null}});
        assert_eq!(patch_classical_batch(&mut db, &json!({"items":[item]})).unwrap(), vec![-21]);
        assert!(read(&db, -21).contains("Bach"));
        let zero = json!({"items":[{"id":0,"sourceId":"classical","fields":{"composer":"Bach"},"expected":{"composer":null}}]});
        assert_eq!(patch_classical_batch(&mut db, &zero).unwrap_err().status, 400);
    }
    #[test]
    fn stale_or_wrong_source_rolls_back_all() {
        let mut db=database(); let original=read(&db,1);
        for second in [
            json!({"id":2,"sourceId":"classical","fields":{"work":"Sonata"},"expected":{"work":"stale"}}),
            json!({"id":3,"sourceId":"standard","fields":{"work":"Sonata"},"expected":{"work":null}}),
            json!({"id":4,"sourceId":"disabled","fields":{"work":"Sonata"},"expected":{"work":null}}),
            json!({"id":5,"sourceId":"outside","fields":{"work":"Sonata"},"expected":{"work":null}}),
            json!({"id":6,"sourceId":"remote","fields":{"work":"Sonata"},"expected":{"work":null}}),
            json!({"id":2,"sourceId":"wrong","fields":{"work":"Sonata"},"expected":{"work":"Suite"}})
        ] {
            let first=json!({"id":1,"sourceId":"classical","fields":{"composer":"Bach"},"expected":{"composer":"Various Composers"}});
            assert!(patch_classical_batch(&mut db,&json!({"items":[first,second]})).is_err());
            assert_eq!(read(&db,1),original);
        }
    }
    #[test]
    fn rejects_duplicates_invalid_fields_and_missing_expected() {
        let mut db=database(); let first=json!({"id":1,"sourceId":"classical","fields":{"composer":"Bach"},"expected":{"composer":"Various Composers"}});
        for body in [json!({"items":[first.clone(),first.clone()]}),json!({"items":[{"id":1,"sourceId":"classical","fields":{"composer":"Bach"},"expected":{}}]}),json!({"items":[{"id":1,"sourceId":"classical","fields":{"favorite":"0"},"expected":{"favorite":"1"}}]}),json!({"items":[{"id":1,"sourceId":"classical","fields":{"composer":3},"expected":{"composer":"Various Composers"}}]})] {
            assert_eq!(patch_classical_batch(&mut db,&body).unwrap_err().status,400);
        }
        assert!(read(&db,1).contains("Various Composers"));
    }
    #[test]
    fn only_three_exact_local_roots_are_accepted() {
        let mut db=database();
        for (idx, path, allowed) in [
            (10, "/music/music/Classical", true),
            (11, "/music/music/索尼精选/古典", true),
            (12, "/music/music/Classical3", true),
            (13, "/music/music/Classical/", false),
            (14, "/music/music/Classical/../Classical3", false),
            (15, "/music/music/Other", false),
        ] {
            let source=format!("src{idx}");
            db.execute("INSERT INTO sources VALUES(?1,1,'classical','local',?2)", rusqlite::params![source, json!({"path":path}).to_string()]).unwrap();
            db.execute("INSERT INTO source_tracks VALUES(?1,?2,'{}',0)", rusqlite::params![idx, source]).unwrap();
            let result=patch_classical_batch(&mut db,&json!({"items":[{"id":idx,"sourceId":source,"fields":{"work":"Suite"},"expected":{"work":null}}]}));
            assert_eq!(result.is_ok(),allowed, "path {path}");
            if !allowed { assert_eq!(read(&db,idx),"{}"); }
        }
    }
    #[test]
    fn sqlite_write_failure_rolls_back() {
        let mut db=database();
        db.execute_batch("CREATE TRIGGER reject_second BEFORE UPDATE ON source_tracks WHEN OLD.id=2 BEGIN SELECT RAISE(ABORT,'blocked'); END;").unwrap();
        let first=read(&db,1);
        let body=json!({"items":[{"id":1,"sourceId":"classical","fields":{"composer":"Bach"},"expected":{"composer":"Various Composers"}},{"id":2,"sourceId":"classical","fields":{"work":"Sonata"},"expected":{"work":"Suite"}}]});
        assert!(patch_classical_batch(&mut db,&body).is_err());
        assert_eq!(read(&db,1),first);
    }
}
