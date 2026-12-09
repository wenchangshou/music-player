//! Admin console back end: overview, storage breakdown, library statistics and track table,
//! metadata editing, lossless verification, release radar and the `/admin/api/action` router.

use super::{Engine, DEFAULT_SESSION_KEY};
use crate::mirror::{heur::infer_region, MTrack};
use crate::probe;
use crate::sources::DEVICE_ID;
use crate::text::rx;
use crate::util::{self, ApiError, ApiResult};
use regex::Regex;
use serde_json::{json, Map, Value};
use std::collections::{HashMap, HashSet};
use std::io::{Read, Write};
use std::path::Path;
use std::sync::{Arc, LazyLock};
use std::time::Duration;

static ARTIST_SPLIT: LazyLock<Regex> = LazyLock::new(|| rx(r"(?i)\s*(?:~|;|；|、|/|\bfeat\.?|\bft\.)\s*"));
static ALBUM_KEY: LazyLock<Regex> = LazyLock::new(|| rx(r"[^a-z0-9\x{4e00}-\x{9fff}]+"));
static YEAR: LazyLock<Regex> = LazyLock::new(|| rx(r"(19|20)\d{2}"));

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
        let (sql, param) = if sid_f.is_empty() {
            ("SELECT id, source_id, rel_path, file_name, file_size, lrc_rel_path, tags_enriched, favorite, meta_json FROM source_tracks ORDER BY source_id ASC, ord ASC", None)
        } else {
            ("SELECT id, source_id, rel_path, file_name, file_size, lrc_rel_path, tags_enriched, favorite, meta_json FROM source_tracks WHERE source_id=? ORDER BY ord ASC", Some(sid_f.as_str()))
        };
        let (gl, cl) = (genre_f.to_lowercase(), country_f.to_lowercase());
        let originals = if q.is_empty() { HashMap::new() } else { self.store.zh_original_names() };
        // Count every match but build JSON only for the requested page.
        let mut total = 0usize;
        let mut page: Vec<Value> = Vec::with_capacity(limit);
        self.each_row(sql, param, |(id, sid, rel, fname, size, lrc, te, fav, mj)| {
            let (sname, slt) = src_map.get(&sid).cloned().unwrap_or((sid.clone(), "standard".into()));
            if (lt_f == "standard" || lt_f == "classical") && slt != lt_f {
                return;
            }
            let meta = util::parse_json_or(&mj, json!({}));
            let lyr = util::s(&meta, "lyrics");
            let has_lrc = !lrc.is_empty() || (!lyr.is_empty() && lyr != "none");
            if missing_only && has_lrc {
                return;
            }
            let fmt = util::or(util::s(&meta, "audioFormat"), probe::ext_of(&fname).trim_start_matches('.')).to_uppercase();
            if !fmt_f.is_empty() && fmt != fmt_f {
                return;
            }
            let title = util::or(util::s(&meta, "title"), &fname);
            let (artist, album, genre) = (util::s(&meta, "artist"), util::s(&meta, "album"), util::s(&meta, "genre"));
            let explicit = util::st(&meta, "country");
            let region = if explicit.is_empty() { region_of_meta(&meta) } else { explicit.clone() };
            let (composer, work) = (util::s(&meta, "composer"), util::s(&meta, "work"));
            if !genre_f.is_empty() {
                if genre_f == "__empty__" {
                    if !genre.trim().is_empty() {
                        return;
                    }
                } else if genre.trim().to_lowercase() != gl {
                    return;
                }
            }
            if !country_f.is_empty() && region.trim().to_lowercase() != cl {
                return;
            }
            let before = originals.get(&id).map(String::as_str).unwrap_or("");
            if !q.is_empty() && !format!("{title} {artist} {album} {genre} {region} {composer} {work} {rel} {before}").to_lowercase().contains(&q) {
                return;
            }
            total += 1;
            if total <= offset || page.len() >= limit {
                return;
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
        });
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
        let mut meta = self.meta_of(tid)?;
        for f in ["title", "artist", "album", "albumArtist", "genre", "country", "year", "composer", "work", "part", "conductor", "ensemble"] {
            if let Some(v) = body.get(f).filter(|v| !v.is_null()) {
                meta.insert(f.into(), json!(util::py_str(v).trim()));
            }
        }
        self.write_meta(tid, &meta);
        self.store.sync_mirror_from_db();
        self.logs.add("INFO", "library", &format!("编辑曲目元数据 #{tid}: {}", util::s(&Value::Object(meta.clone()), "title")), actor);
        Ok(json!({"ok": true, "id": tid, "meta": meta}))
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
        let rows: Vec<(i64, String, Option<i64>)> = self
            .store
            .db()
            .prepare("SELECT st.favorite, st.meta_json, rp.played_at FROM source_tracks st JOIN sources s ON s.id = st.source_id LEFT JOIN recent_plays rp ON rp.track_id = st.id WHERE s.enabled = 1")
            .and_then(|mut s| s.query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?))).map(|it| it.flatten().collect()))
            .unwrap_or_default();
        let mut order: Vec<String> = Vec::new();
        let mut counts: HashMap<String, i64> = HashMap::new();
        for (fav, mj, played) in rows {
            let Ok(meta) = serde_json::from_str::<Value>(&mj) else { continue };
            let cand = util::or(util::s(&meta, "albumArtist"), &util::s(&meta, "artist")).trim().to_string();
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
            let existing: HashSet<String> = self
                .store
                .db()
                .prepare("SELECT meta_json FROM source_tracks")
                .and_then(|mut s| s.query_map([], |r| r.get::<_, String>(0)).map(|it| it.flatten().collect::<Vec<_>>()))
                .unwrap_or_default()
                .into_iter()
                .filter_map(|mj| serde_json::from_str::<Value>(&mj).ok())
                .map(|m| ALBUM_KEY.replace_all(&util::s(&m, "album").to_lowercase(), "").into_owned())
                .filter(|a| a.chars().count() >= 3)
                .collect();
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
        let users_list = self.auth.list_users_detailed();
        let pending_count = users_list.iter().filter(|u| util::b(u, "pending")).count();
        json!({
            "currentUser": current_user,
            "server": {
                "version": "web-2.0-rs", "startedAt": self.started_at as i64, "uptimeSec": (util::now_f64() - self.started_at).max(0.0) as i64,
                "dataDir": self.store.data_dir.to_string_lossy(), "hostName": hostname(),
            },
            "library": {"tracks": util::i(&summary, "tracks", 0), "albums": util::i(&summary, "albums", 0), "classical": cls_stats, "scan": self.store.scan_snapshot()},
            "sources": self.store.list_sources(true), "streaming": self.hub.status_summary(), "downloads": self.downloads.list_jobs(120),
            "users": users_list, "pendingUsersCount": pending_count,
            "invites": self.auth.list_invites(), "registration": self.auth.get_registration_config(),
            "sessions": self.auth.list_sessions(), "activePlayers": players,
            "cache": storage["audioCache"], "storage": storage,
            "centralRelay": self.central.get().map(|c| c.status()).unwrap_or(Value::Null),
            "relayHub": self.relay.summary(), "aiConfig": self.ai.handle_config(&json!({})),
            "mcp": {
                "token": *self.mcp_token.lock(), "toolsCount": tools.len(),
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
            "library-edit-track" => self.admin_edit_track(body, current_user),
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
            "peq" => crate::services::peq_handle(&self.store, body, current_user),
            "library-health-scan" => Ok(self.health.scan()),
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
            "zh-names-status" => Ok(self.zh_names.status(body)),
            "zh-names-jobs" => Ok(self.zh_names.jobs()),
            "zh-names-issues" => Ok(self.zh_names.issues(body)),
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
