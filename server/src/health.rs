//! Library health center (port of `library_health.py`): cross-source duplicate detection with
//! quality ranking, incomplete album detection, missing lyrics/covers/classical tags, and the
//! background batch enrichment worker (LRCLIB lyrics, classical tags, genre/country via rules + AI).

use crate::ai::Ai;
use crate::downloads::lrclib_search;
use crate::services::AdminLog;
use crate::sources::Store;
use crate::text::rx;
use crate::util::{self, ApiResult};
use parking_lot::Mutex;
use regex::Regex;
use serde::Deserialize;
use serde_json::{json, Map, Value};
use std::collections::{BTreeSet, HashMap, HashSet};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, LazyLock};
use std::time::Duration;

#[derive(Deserialize)]
struct Tables {
    composers: Vec<(String, String)>,
    artist_rules: Vec<(Vec<String>, (String, String))>,
}

static TABLES: LazyLock<Tables> = LazyLock::new(|| serde_json::from_str(include_str!("../data/health_tables.json")).expect("health tables"));
static BRACKETS: LazyLock<Regex> = LazyLock::new(|| rx(r"\([^)]*\)|\[[^\]]*\]|【[^】]*】"));
static NON_KEY: LazyLock<Regex> = LazyLock::new(|| rx(r"[^a-z0-9\x{4e00}-\x{9fff}]+"));
static ARTIST_SPLIT: LazyLock<Regex> = LazyLock::new(|| rx(r"(?i)\s*(?:~|;|；|、|/|\bfeat\.?|\bft\.)\s*"));
static JSON_BLOCK: LazyLock<Regex> = LazyLock::new(|| rx(r"\{[\s\S]*\}"));

pub fn norm_dedupe_text(s: &str) -> String {
    let t = BRACKETS.replace_all(&s.to_lowercase(), " ").into_owned();
    NON_KEY.replace_all(&t, "").into_owned()
}

fn quality_rank(meta: &Value, size: i64) -> (i64, i64, i64, i64, i64, i64) {
    let verdict = meta.get("losslessCheck").filter(|v| v.is_object()).map(|lc| util::s(lc, "verdict")).unwrap_or_default();
    let vs = match verdict.as_str() {
        "hires_verified" => 5,
        "cd_verified" => 4,
        "valid" => 3,
        "" => 2,
        "upsampled_hires" => 1,
        "suspect_lossy" => 0,
        _ => 2,
    };
    let fmt = util::s(meta, "format").to_uppercase();
    let lossless = ["FLAC", "WAV", "ALAC", "AIFF", "DSD", "DSF", "DFF", "APE", "WV"].contains(&fmt.as_str()) as i64;
    (vs, lossless, util::i(meta, "bitDepth", 0), util::i(meta, "sampleRate", 0), util::i(meta, "bitrate", 0), size)
}

pub fn lookup_artist_metadata(artist: &str, album_artist: &str) -> (String, String) {
    let mut cands: Vec<String> = Vec::new();
    for raw in [album_artist, artist] {
        let s = raw.trim().to_lowercase();
        if s.is_empty() {
            continue;
        }
        cands.push(s.clone());
        for part in ARTIST_SPLIT.split(&s) {
            let p = part.trim().to_string();
            if !p.is_empty() && !cands.contains(&p) {
                cands.push(p);
            }
        }
    }
    for c in &cands {
        for (aliases, (g, country)) in TABLES.artist_rules.iter() {
            if aliases.contains(c) {
                return (g.clone(), country.clone());
            }
        }
    }
    (String::new(), String::new())
}

fn mjson(m: &Value) -> String {
    serde_json::to_string(m).unwrap_or_default()
}

pub struct Health {
    store: Arc<Store>,
    logs: Arc<AdminLog>,
    ai: Arc<Ai>,
    state: Mutex<Map<String, Value>>,
    stop: AtomicBool,
}

/// An audit record is constructed entirely from the existing source_tracks index.
struct ClassicalAuditRow {
    id: i64,
    source_id: String,
    source_name: String,
    source_type: String,
    file_name: String,
    meta_json: String,
}

pub(crate) fn generic_composer(s: &str) -> bool {
    matches!(s.trim().to_lowercase().as_str(),
        "various" | "various artists" | "various composer" | "various composers" | "unknown" |
        "unknown composer" | "unknown composers" | "not applicable" | "n/a" | "none" | "null" | "-" |
        "群星" | "未知" | "未知作曲家" | "多位作曲家" | "佚名" | "匿名")
}

fn validate_classical_issue(body: &Value) -> ApiResult<()> {
    let issue = util::st(body, "issue");
    if !["", "all", "allTracks", "missingComposer", "genericComposer", "missingWork", "missingAlbum"].contains(&issue.as_str()) {
        return util::fail(400, "未知的古典馆问题筛选类型");
    }
    Ok(())
}

fn read_classical_audit_rows(db: &rusqlite::Connection) -> ApiResult<Vec<ClassicalAuditRow>> {
    let mut stmt = db.prepare("SELECT t.id, t.source_id, s.name, s.library_type, t.file_name, t.meta_json FROM source_tracks t JOIN sources s ON s.id = t.source_id WHERE s.enabled = 1 AND s.library_type = 'classical'")?;
    let mapped = stmt.query_map([], |r| Ok(ClassicalAuditRow {
        id: r.get(0)?, source_id: r.get(1)?, source_name: r.get(2)?, source_type: r.get(3)?,
        file_name: r.get(4)?, meta_json: r.get(5)?,
    }))?;
    Ok(mapped.collect::<Result<Vec<_>, _>>()?)
}

fn classical_audit_rows(rows: Vec<ClassicalAuditRow>, body: &Value) -> Value {
    let query = util::st(body, "query").to_lowercase();
    let issue_filter = util::st(body, "issue");
    let offset = util::i(body, "offset", 0).max(0) as usize;
    let limit = util::i(body, "limit", 50).clamp(1, 200) as usize;
    let mut albums = HashSet::new();
    let mut composers = HashSet::new();
    let (mut tracks, mut missing_composer, mut generic_count, mut missing_work, mut missing_album) = (0usize, 0usize, 0usize, 0usize, 0usize);
    let mut issues = Vec::new();
    for row in rows {
        let meta = util::parse_json_or(&row.meta_json, json!({}));
        if row.source_type != "classical" { continue; }
        tracks += 1;
        let title = util::or(util::st(&meta, "title"), &row.file_name);
        let artist = util::st(&meta, "artist");
        let album = util::st(&meta, "album");
        let album_artist = util::st(&meta, "albumArtist");
        let composer = util::st(&meta, "composer");
        let work = util::st(&meta, "work");
        let part = util::st(&meta, "part");
        let conductor = util::st(&meta, "conductor");
        let ensemble = util::st(&meta, "ensemble");
        let mut flags = Vec::new();
        if composer.is_empty() { missing_composer += 1; flags.push("missingComposer"); }
        else if generic_composer(&composer) { generic_count += 1; flags.push("genericComposer"); }
        else { composers.insert(composer.to_lowercase()); }
        if work.is_empty() { missing_work += 1; flags.push("missingWork"); }
        if album.is_empty() { missing_album += 1; flags.push("missingAlbum"); }
        else { albums.insert((row.source_id.clone(), album_artist.to_lowercase(), album.to_lowercase())); }
        if (flags.is_empty() && issue_filter != "allTracks") ||
            (!issue_filter.is_empty() && issue_filter != "all" && issue_filter != "allTracks" && !flags.contains(&issue_filter.as_str())) { continue; }
        let hay = [title.as_str(), artist.as_str(), album.as_str(), album_artist.as_str(), row.source_name.as_str(), composer.as_str(), work.as_str(), part.as_str(), conductor.as_str(), ensemble.as_str()].join(" ").to_lowercase();
        if !query.is_empty() && !hay.contains(&query) { continue; }
        issues.push(json!({"id":row.id,"sourceId":row.source_id,"title":title,"artist":artist,"album":album,"albumArtist":album_artist,"sourceName":row.source_name,
            "composer":composer,"work":work,"part":part,"conductor":conductor,"ensemble":ensemble,"issues":flags}));
    }
    issues.sort_by(|a,b| util::s(a,"sourceName").to_lowercase().cmp(&util::s(b,"sourceName").to_lowercase())
        .then_with(|| util::s(a,"album").to_lowercase().cmp(&util::s(b,"album").to_lowercase()))
        .then_with(|| util::s(a,"title").to_lowercase().cmp(&util::s(b,"title").to_lowercase()))
        .then_with(|| util::i(a,"id",0).cmp(&util::i(b,"id",0))));
    let total = issues.len();
    let page: Vec<Value> = issues.into_iter().skip(offset).take(limit).collect();
    json!({"summary":{"tracks":tracks,"albums":albums.len(),"composers":composers.len(),
        "missingComposer":missing_composer,"genericComposer":generic_count,"missingWork":missing_work,"missingAlbum":missing_album},
        "issues":page,"total":total,"offset":offset,"limit":limit,
        "scope":"enabled classical sources, raw indexed tracks; summary is unfiltered"})
}

fn fresh_state(running: bool, mode: &str, current: &str) -> Map<String, Value> {
    let v = json!({
        "running": running, "mode": mode, "done": 0, "total": 0, "fixed": 0, "failed": 0, "current": current,
        "startedAt": if running { util::now_secs() } else { 0 }, "finishedAt": 0, "error": "",
    });
    v.as_object().cloned().unwrap()
}

impl Health {
    pub fn new(store: Arc<Store>, logs: Arc<AdminLog>, ai: Arc<Ai>) -> Arc<Self> {
        Arc::new(Self { store, logs, ai, state: Mutex::new(fresh_state(false, "", "")), stop: AtomicBool::new(false) })
    }

    pub fn enrich_status(&self) -> Value {
        let mut m = Map::new();
        m.insert("ok".into(), json!(true));
        for (k, v) in self.state.lock().iter() {
            m.insert(k.clone(), v.clone());
        }
        Value::Object(m)
    }

    /// Read the existing SQLite index only; does not access or scan storage sources.
    pub fn classical_governance_audit(&self, body: &Value) -> ApiResult<Value> {
        validate_classical_issue(body)?;
        let rows = {
            let db = self.store.db();
            read_classical_audit_rows(&db)?
        }; // release the database lock before filtering, sorting and serializing
        Ok(classical_audit_rows(rows, body))
    }

    /// Deterministic, read-only suggestions for classical tracks with missing/generic composer
    /// or missing work metadata. Never guesses when multiple composers are present.
    pub fn classical_governance_suggest(&self, body: &Value) -> ApiResult<Value> {
        let issue_filter = util::st(body, "issue");
        if !["", "all", "missingComposer", "genericComposer", "missingWork"].contains(&issue_filter.as_str()) {
            return util::fail(400, "未知的古典修复建议筛选类型");
        }
        let query = util::st(body, "query").to_lowercase();
        let source_filter = util::st(body, "sourceId");
        let offset = util::i(body, "offset", 0).max(0) as usize;
        let limit = util::i(body, "limit", 50).clamp(1, 200) as usize;

        let rows: Vec<(i64, String, String, String, String, String)> = {
            let db = self.store.read_db();
            let mut stmt = db.prepare(
                "SELECT t.id, t.source_id, s.name, t.rel_path, t.file_name, t.meta_json
                 FROM source_tracks t JOIN sources s ON s.id = t.source_id
                 WHERE s.enabled = 1 AND s.library_type = 'classical'
                 ORDER BY s.name ASC, t.rel_path ASC, t.id ASC",
            )?;
            let mapped = stmt.query_map([], |r| {
                Ok((
                    r.get::<_, i64>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                    r.get::<_, String>(3)?,
                    r.get::<_, String>(4)?,
                    r.get::<_, String>(5)?,
                ))
            })?;
            mapped.collect::<Result<Vec<_>, _>>()?
        };

        let mut proposals: Vec<Value> = Vec::new();
        let mut ambiguous_count = 0usize;
        let mut scanned_issues = 0usize;

        for (id, source_id, source_name, rel_path, file_name, meta_json) in rows {
            if !source_filter.is_empty() && source_id != source_filter {
                continue;
            }
            let meta = util::parse_json_or(&meta_json, json!({}));
            let title = util::or(util::st(&meta, "title"), &file_name);
            let artist = util::st(&meta, "artist");
            let album = util::st(&meta, "album");
            let album_artist = util::st(&meta, "albumArtist");
            let composer = util::st(&meta, "composer");
            let work = util::st(&meta, "work");
            let part = util::st(&meta, "part");

            let mut flags: Vec<&str> = Vec::new();
            if composer.is_empty() {
                flags.push("missingComposer");
            } else if generic_composer(&composer) {
                flags.push("genericComposer");
            }
            if work.is_empty() {
                flags.push("missingWork");
            }
            if flags.is_empty() {
                continue;
            }
            if !issue_filter.is_empty() && issue_filter != "all" && !flags.contains(&issue_filter.as_str()) {
                continue;
            }
            if !query.is_empty() {
                let hay = format!("{title} {artist} {album} {album_artist} {composer} {work} {rel_path} {source_name}").to_lowercase();
                if !hay.contains(&query) {
                    continue;
                }
            }
            scanned_issues += 1;

            let mut suggested_fields = Map::new();
            let mut expected_fields = Map::new();
            let mut reasons: Vec<String> = Vec::new();
            let mut ambiguous_note = String::new();

            // 1. Deterministic composer resolution (priority: title -> artist/albumArtist -> album/path)
            if composer.is_empty() || generic_composer(&composer) {
                let tiers: [(&str, String); 3] = [
                    ("曲名", title.clone()),
                    ("艺人/专辑艺人", format!("{artist} {album_artist}")),
                    ("专辑/目录路径", format!("{album} {rel_path}")),
                ];
                let mut resolved_comp: Option<(String, &str)> = None;
                let mut multi_cands: Vec<String> = Vec::new();
                for (tier_name, text) in &tiers {
                    let named = crate::mirror::heur::composers_named(text);
                    if named.is_empty() {
                        continue;
                    }
                    if named.len() == 1 {
                        resolved_comp = Some((named[0].1.clone(), *tier_name));
                    } else {
                        multi_cands = named.into_iter().map(|(_, label)| label).collect();
                    }
                    break;
                }
                if let Some((comp_label, tier_name)) = resolved_comp {
                    suggested_fields.insert("composer".into(), json!(comp_label));
                    expected_fields.insert("composer".into(), json!(composer));
                    reasons.push(format!("从{tier_name}唯一识别作曲家"));
                } else if !multi_cands.is_empty() {
                    ambiguous_count += 1;
                    ambiguous_note = format!("检测到多位作曲家（{}），未自动猜测", multi_cands.join(" / "));
                }
            }

            // 2. Deterministic work/part resolution
            if work.is_empty() {
                let (parsed_work, parsed_part) = crate::mirror::heur::parse_work_movement(&title, &album, "", &part, "");
                let pw = parsed_work.trim();
                let pp = parsed_part.trim();
                let has_code = crate::catalogue::code(pw).is_some();
                let has_form = !crate::mirror::heur::classify_work_form(pw).is_empty();
                let has_split = !pp.is_empty() && pw != title.trim();
                if !pw.is_empty() && (has_code || has_form || has_split) {
                    suggested_fields.insert("work".into(), json!(pw));
                    expected_fields.insert("work".into(), json!(""));
                    reasons.push(if has_code {
                        "从曲目/专辑解析出标准作品编号与作品名".into()
                    } else if has_split {
                        "从乐章分隔结构提取规范作品名".into()
                    } else {
                        "从曲目/专辑提取规范古典体裁作品名".into()
                    });
                    if part.is_empty() && !pp.is_empty() && pp != pw {
                        suggested_fields.insert("part".into(), json!(pp));
                        expected_fields.insert("part".into(), json!(""));
                    }
                }
            }

            if !suggested_fields.is_empty() {
                proposals.push(json!({
                    "id": id,
                    "sourceId": source_id,
                    "sourceName": source_name,
                    "title": title,
                    "artist": artist,
                    "album": album,
                    "relPath": rel_path,
                    "issues": flags,
                    "current": {
                        "composer": composer,
                        "work": work,
                        "part": part,
                    },
                    "fields": suggested_fields,
                    "expected": expected_fields,
                    "reasons": reasons,
                    "ambiguousNote": ambiguous_note,
                    "confidence": "deterministic",
                }));
            }
        }

        let total = proposals.len();
        let page: Vec<Value> = proposals.into_iter().skip(offset).take(limit).collect();
        Ok(json!({
            "ok": true,
            "preview": true,
            "scannedIssues": scanned_issues,
            "total": total,
            "ambiguousCount": ambiguous_count,
            "offset": offset,
            "limit": limit,
            "hasMore": offset + page.len() < total,
            "proposals": page,
        }))
    }

    fn bump(&self, k: &str, by: i64) {
        let mut s = self.state.lock();
        let cur = s.get(k).and_then(Value::as_i64).unwrap_or(0);
        s.insert(k.into(), json!(cur + by));
    }

    fn set(&self, k: &str, v: Value) {
        self.state.lock().insert(k.into(), v);
    }

    fn get_i(&self, k: &str) -> i64 {
        self.state.lock().get(k).and_then(Value::as_i64).unwrap_or(0)
    }

    pub fn scan(&self) -> Value {
        let (src_map, rows) = {
            let db = self.store.db();
            let src: HashMap<String, (String, String, String)> = db
                .prepare("SELECT id, name, kind, library_type FROM sources")
                .and_then(|mut s| s.query_map([], |r| Ok((r.get::<_, String>(0)?, (r.get(1)?, r.get(2)?, r.get(3)?)))).map(|it| it.flatten().collect()))
                .unwrap_or_default();
            let rows: Vec<(i64, String, String, String, i64, String, String, i64, i64, String)> = db
                .prepare("SELECT id, source_id, rel_path, file_name, file_size, cover_rel_path, lrc_rel_path, tags_enriched, favorite, meta_json FROM source_tracks")
                .and_then(|mut s| {
                    s.query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?, r.get(6)?, r.get(7)?, r.get(8)?, r.get(9)?)))
                        .map(|it| it.flatten().collect())
                })
                .unwrap_or_default();
            (src, rows)
        };
        let total = rows.len();
        let (mut miss_lrc, mut miss_cov, mut miss_cls) = (0, 0, 0);
        let mut dedupe_order: Vec<(String, String)> = Vec::new();
        let mut dedupe: HashMap<(String, String), Vec<(Value, (i64, i64, i64, i64, i64, i64))>> = HashMap::new();
        struct AlbumB {
            album: String,
            artist: String,
            sid: String,
            sname: String,
            disc: i64,
            present: BTreeSet<i64>,
            total: i64,
        }
        let orig_map = self.store.zh_original_fields_map();
        let mut album_order: Vec<(String, String)> = Vec::new();
        let mut albums: HashMap<(String, String), AlbumB> = HashMap::new();
        for (tid, sid, rel, fname, fsize, cov, lrc, _te, fav, mj) in rows {
            let (sname, _kind, lt) = src_map.get(&sid).cloned().unwrap_or((sid.clone(), "local".into(), "standard".into()));
            let meta = util::parse_json_or(&mj, json!({}));
            let title = util::or(util::s(&meta, "title"), &fname).trim().to_string();
            let artist = util::st(&meta, "artist");
            let album = util::st(&meta, "album");
            let (orig_t, orig_a) = match orig_map.get(&tid) {
                Some((ot, oa, oaa, _)) => (
                    if ot.is_empty() { title.as_str() } else { ot.as_str() },
                    if !oa.is_empty() { oa.as_str() } else if !oaa.is_empty() { oaa.as_str() } else { artist.as_str() },
                ),
                None => (title.as_str(), artist.as_str()),
            };
            let dur = util::i(&meta, "duration", 0);
            let has_lrc = !lrc.is_empty() || util::b(&meta, "lyrics");
            let has_cov = !cov.is_empty() || util::b(&meta, "hasEmbeddedArt") || util::b(&meta, "cover");
            let is_cls = util::b(&meta, "classical") || lt == "classical";
            if !has_lrc && !is_cls {
                miss_lrc += 1;
            }
            if !has_cov {
                miss_cov += 1;
            }
            if is_cls && (util::st(&meta, "composer").is_empty() || util::st(&meta, "work").is_empty()) {
                miss_cls += 1;
            }
            let (nt, na) = (norm_dedupe_text(orig_t), norm_dedupe_text(orig_a));
            if !nt.is_empty() && !na.is_empty() {
                let k = (na, nt);
                if !dedupe.contains_key(&k) {
                    dedupe_order.push(k.clone());
                }
                dedupe.entry(k).or_default().push((
                    json!({
                        "id": tid, "sourceId": sid, "sourceName": sname, "relPath": rel, "title": title, "artist": artist,
                        "album": album, "duration": dur, "fileSize": fsize, "sampleRate": util::i(&meta, "sampleRate", 0),
                        "bitDepth": util::i(&meta, "bitDepth", 0), "bitrate": util::i(&meta, "bitrate", 0),
                        "format": util::s(&meta, "format").to_uppercase(), "favorite": fav != 0,
                        "losslessCheck": meta.get("losslessCheck").cloned().unwrap_or(Value::Null),
                    }),
                    quality_rank(&meta, fsize),
                ));
            }
            if !album.is_empty() {
                let tnum = { let t = util::i(&meta, "trackNumber", 0); if t != 0 { t } else { util::i(&meta, "track", 0) } };
                let ttot = { let t = util::i(&meta, "totalTracks", 0); if t != 0 { t } else { util::i(&meta, "trackTotal", 0) } };
                let disc = { let d = util::i(&meta, "discNumber", 0); if d != 0 { d } else { util::i(&meta, "disc", 1) } };
                if tnum > 0 {
                    let key = (sid.clone(), format!("{}::d{disc}", album.to_lowercase()));
                    if !albums.contains_key(&key) {
                        album_order.push(key.clone());
                        albums.insert(
                            key.clone(),
                            AlbumB {
                                album: album.clone(),
                                artist: if artist.is_empty() { util::s(&meta, "albumArtist") } else { artist.clone() },
                                sid: sid.clone(),
                                sname: sname.clone(),
                                disc,
                                present: BTreeSet::new(),
                                total: 0,
                            },
                        );
                    }
                    let ab = albums.get_mut(&key).unwrap();
                    ab.present.insert(tnum);
                    if ttot > ab.total {
                        ab.total = ttot;
                    }
                }
            }
        }
        let mut groups: Vec<Value> = Vec::new();
        let mut dup_tracks = 0;
        for k in &dedupe_order {
            let items = &dedupe[k];
            if items.len() < 2 {
                continue;
            }
            let mut clusters: Vec<Vec<&(Value, (i64, i64, i64, i64, i64, i64))>> = Vec::new();
            for it in items {
                let d = util::i(&it.0, "duration", 0);
                match clusters.iter_mut().find(|cl| {
                    let rd = util::i(&cl[0].0, "duration", 0);
                    rd == 0 || d == 0 || (rd - d).abs() <= 8
                }) {
                    Some(cl) => cl.push(it),
                    None => clusters.push(vec![it]),
                }
            }
            for mut cl in clusters {
                if cl.len() < 2 {
                    continue;
                }
                cl.sort_by(|a, b| b.1.cmp(&a.1));
                let copies: Vec<Value> = cl
                    .iter()
                    .enumerate()
                    .map(|(i, x)| {
                        let mut o = x.0.clone();
                        o["recommendedKeep"] = json!(i == 0);
                        o
                    })
                    .collect();
                dup_tracks += cl.len() - 1;
                let first = &cl[0].0;
                groups.push(json!({
                    "key": format!("{} - {}", util::s(first, "artist"), util::s(first, "title")),
                    "title": first["title"], "artist": first["artist"], "keepId": first["id"],
                    "dropIds": cl[1..].iter().map(|x| x.0["id"].clone()).collect::<Vec<_>>(), "copies": copies,
                }));
            }
        }
        groups.sort_by(|a, b| {
            util::as_arr(b.get("copies")).len().cmp(&util::as_arr(a.get("copies")).len()).then_with(|| util::s(a, "key").cmp(&util::s(b, "key")))
        });
        let mut incomplete: Vec<Value> = Vec::new();
        for k in &album_order {
            let ab = &albums[k];
            let Some(last) = ab.present.iter().next_back() else { continue };
            let expected = ab.total.max(*last);
            if expected <= 1 || expected > 80 {
                continue;
            }
            let missing: Vec<i64> = (1..=expected).filter(|n| !ab.present.contains(n)).collect();
            if !missing.is_empty() && ab.present.len() >= 2 {
                incomplete.push(json!({
                    "album": ab.album, "artist": ab.artist, "sourceId": ab.sid, "sourceName": ab.sname, "disc": ab.disc,
                    "presentCount": ab.present.len(), "expectedTotal": expected,
                    "missingNumbers": missing.iter().take(20).collect::<Vec<_>>(),
                }));
            }
        }
        incomplete.sort_by(|a, b| {
            util::as_arr(a.get("missingNumbers"))
                .len()
                .cmp(&util::as_arr(b.get("missingNumbers")).len())
                .then_with(|| util::i(b, "presentCount", 0).cmp(&util::i(a, "presentCount", 0)))
                .then_with(|| util::s(a, "album").cmp(&util::s(b, "album")))
        });
        let n_groups = groups.len();
        let n_incomplete = incomplete.len();
        groups.truncate(120);
        incomplete.truncate(100);
        json!({
            "ok": true,
            "summary": {
                "totalTracks": total, "duplicateGroups": n_groups, "redundantTracks": dup_tracks, "incompleteAlbums": n_incomplete,
                "missingLyrics": miss_lrc, "missingCovers": miss_cov, "missingClassicalTags": miss_cls,
            },
            "duplicateGroups": groups, "incompleteAlbums": incomplete, "enrichStatus": Value::Object(self.state.lock().clone()),
        })
    }

    /// Remove duplicates from the index (and optionally delete their files).
    pub fn dedupe_delete(&self, ids: &[Value], delete_files: bool, delete_fn: &dyn Fn(&[Value]) -> ApiResult<Value>, actor: &str) -> ApiResult<Value> {
        let clean: Vec<i64> = ids.iter().filter_map(|x| match x {
            Value::Number(n) => n.as_i64(),
            Value::String(s) => s.trim().parse().ok(),
            _ => None,
        }).collect();
        if clean.is_empty() {
            return util::fail(400, "未选择要清理的重复曲目");
        }
        let mut deleted = 0;
        if delete_files {
            for tid in &clean {
                if let Some(rec) = self.store.get_track_record(*tid) {
                    if let Ok(d) = self.store.get_driver(&rec.source_id) {
                        if d.delete_file(&rec.rel_path) {
                            deleted += 1;
                        }
                    }
                }
            }
        }
        let mut res = delete_fn(&clean.iter().map(|i| json!(i)).collect::<Vec<_>>())?;
        res["deletedFiles"] = json!(deleted);
        if delete_files {
            self.logs.add("WARN", "library", &format!("跨源去重已删除 {deleted} 个底层重复音频文件"), actor);
        }
        Ok(res)
    }

    pub fn stop_batch_enrich(&self) -> Value {
        self.stop.store(true, Ordering::SeqCst);
        self.enrich_status()
    }

    pub fn start_batch_enrich(self: &Arc<Self>, mode: &str, limit: i64, actor: &str) -> Value {
        let mut m = mode.trim().to_lowercase();
        if !["lyrics", "classical", "metadata", "replaygain", "all"].contains(&m.as_str()) {
            m = "lyrics".into();
        }
        let max_n = limit.clamp(1, if m == "metadata" || m == "replaygain" { 2000 } else { 300 }) as usize;
        {
            let mut st = self.state.lock();
            if st.get("running") == Some(&json!(true)) {
                let mut out = Map::new();
                out.insert("ok".into(), json!(true));
                out.insert("alreadyRunning".into(), json!(true));
                for (k, v) in st.iter() {
                    out.insert(k.clone(), v.clone());
                }
                return Value::Object(out);
            }
            self.stop.store(false, Ordering::SeqCst);
            *st = fresh_state(true, &m, "正在筛选待补全曲目…");
        }
        let me = self.clone();
        let actor = actor.to_string();
        std::thread::Builder::new()
            .name("library-batch-enrich".into())
            .spawn(move || {
                if m == "metadata" {
                    me.enrich_metadata(max_n);
                    if me.get_i("fixed") > 0 {
                        me.store.sync_mirror_from_db();
                    }
                    me.logs.add("INFO", "library", &format!("批量补全流派与国家结束: 处理 {} 首，成功补齐 {} 首", me.get_i("done"), me.get_i("fixed")), &actor);
                } else if m == "replaygain" {
                    me.enrich_replaygain(max_n);
                    if me.get_i("fixed") > 0 {
                        me.store.sync_mirror_from_db();
                    }
                    me.logs.add("INFO", "library", &format!("批量 ReplayGain/响度扫描结束: 处理 {} 首，成功计算 {} 首", me.get_i("done"), me.get_i("fixed")), &actor);
                } else {
                    me.enrich_lyrics_classical(&m, max_n);
                    if me.get_i("fixed") > 0 {
                        me.store.sync_mirror_from_db();
                    }
                    me.logs.add("INFO", "library", &format!("批量补全结束 ({m}): 处理 {} 首，成功补齐 {} 首", me.get_i("done"), me.get_i("fixed")), &actor);
                }
                me.set("running", json!(false));
                me.set("finishedAt", json!(util::now_secs()));
                me.set("current", json!(""));
            })
            .ok();
        self.enrich_status()
    }

    fn rows(&self, sql: &str) -> (HashMap<String, String>, Vec<(i64, String, String, String, String, String)>) {
        let db = self.store.db();
        let types: HashMap<String, String> = db
            .prepare("SELECT id, library_type FROM sources")
            .and_then(|mut s| s.query_map([], |r| Ok((r.get(0)?, r.get(1)?))).map(|it| it.flatten().collect()))
            .unwrap_or_default();
        let rows = db
            .prepare(sql)
            .and_then(|mut s| s.query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?))).map(|it| it.flatten().collect()))
            .unwrap_or_default();
        (types, rows)
    }

    fn write_meta(&self, tid: i64, meta: &Value) {
        let _ = self.store.db().execute("UPDATE source_tracks SET meta_json = ?, tags_enriched = 1 WHERE id = ?", rusqlite::params![mjson(meta), tid]);
    }

    /// Background full-track EBU R128 loudness + TruePeak + Album ReplayGain scanner.
    /// Computes accurate track LUFS/Peak/Gain and aggregates per-album `rgAlbumGain` & `rgAlbumPeak`.
    fn enrich_replaygain(&self, max_n: usize) {
        let (_types, rows) = self.rows(
            "SELECT st.id, st.source_id, st.rel_path, st.file_name, st.lrc_rel_path, st.meta_json
             FROM source_tracks st JOIN sources s ON s.id = st.source_id
             WHERE s.enabled = 1 AND s.kind = 'local' ORDER BY st.source_id, st.ord",
        );
        let mut by_album: HashMap<String, Vec<(i64, String, String, Value)>> = HashMap::new();
        let mut total_targets = 0usize;
        for (tid, sid, rel, _fname, _lrc, mj) in rows {
            let meta = util::parse_json_or(&mj, json!({}));
            if util::b(&meta, "cueSheet") {
                continue;
            }
            let has_tg = meta.get("rgTrackGain").and_then(Value::as_f64).is_some();
            let has_ag = meta.get("rgAlbumGain").and_then(Value::as_f64).is_some();
            if has_tg && has_ag {
                continue;
            }
            let alb_key = format!(
                "{}\0{}\0{}",
                sid,
                util::st(&meta, "album").to_lowercase(),
                util::or(util::st(&meta, "albumArtist"), &util::st(&meta, "artist")).to_lowercase()
            );
            by_album.entry(alb_key).or_default().push((tid, sid, rel, meta));
            total_targets += 1;
            if total_targets >= max_n {
                break;
            }
        }
        self.set("total", json!(total_targets));
        for (_alb_key, mut tracks) in by_album {
            if self.stop.load(Ordering::SeqCst) {
                break;
            }
            let mut linear_energies: Vec<f64> = Vec::new();
            let mut max_peak = 0.0f64;
            let mut updated_indices: Vec<usize> = Vec::new();
            for (idx, (tid, sid, rel, meta)) in tracks.iter_mut().enumerate() {
                if self.stop.load(Ordering::SeqCst) {
                    break;
                }
                let title = util::st(meta, "title");
                self.set("current", json!(if title.is_empty() { rel.clone() } else { title }));
                if let Some(l) = meta.get("lufs").and_then(Value::as_f64).filter(|v| *v > -60.0) {
                    linear_energies.push(10.0f64.powf(l / 10.0));
                    if let Some(pk) = meta.get("rgTrackPeak").and_then(Value::as_f64) {
                        max_peak = max_peak.max(pk);
                    }
                    updated_indices.push(idx);
                    self.set("done", json!(self.get_i("done") + 1));
                    continue;
                }
                let local_path = self.store.get_driver(sid).ok().and_then(|d| d.local_path(rel));
                if let Some(p) = local_path.filter(|p| p.is_file()) {
                    if let Some((lufs, true_peak, rg_gain, rg_peak, dr)) = crate::probe::measure_full_loudness(&p.to_string_lossy()) {
                        if let Some(obj) = meta.as_object_mut() {
                            obj.insert("lufs".into(), util::jf(lufs));
                            obj.insert("truePeakDb".into(), util::jf(true_peak));
                            obj.insert("rgTrackGain".into(), util::jf(rg_gain));
                            obj.insert("rgTrackPeak".into(), util::jf(rg_peak));
                            if let Some(d) = dr {
                                obj.insert("dr".into(), util::jf(d));
                            }
                        }
                        linear_energies.push(10.0f64.powf(lufs / 10.0));
                        max_peak = max_peak.max(rg_peak);
                        updated_indices.push(idx);
                        self.write_meta(*tid, meta);
                        self.set("fixed", json!(self.get_i("fixed") + 1));
                    }
                }
                self.set("done", json!(self.get_i("done") + 1));
            }
            if !linear_energies.is_empty() && !self.stop.load(Ordering::SeqCst) {
                let avg_energy = linear_energies.iter().sum::<f64>() / (linear_energies.len() as f64);
                let album_lufs = 10.0 * avg_energy.max(1e-7).log10();
                let album_gain = util::py_round_n((-18.0 - album_lufs).clamp(-18.0, 12.0), 2);
                let album_peak = util::py_round_n(max_peak.clamp(0.0001, 2.0), 4);
                for idx in updated_indices {
                    let (tid, _, _, ref mut meta) = tracks[idx];
                    if let Some(obj) = meta.as_object_mut() {
                        obj.insert("rgAlbumGain".into(), util::jf(album_gain));
                        obj.insert("rgAlbumPeak".into(), util::jf(album_peak));
                    }
                    self.write_meta(tid, meta);
                }
            }
        }
    }

    fn enrich_lyrics_classical(&self, mode: &str, max_n: usize) {
        let (types, rows) = self.rows("SELECT id, source_id, rel_path, file_name, lrc_rel_path, meta_json FROM source_tracks");
        let mut targets = Vec::new();
        for (tid, sid, rel, _fname, lrc, mj) in rows {
            let meta = util::parse_json_or(&mj, json!({}));
            let is_cls = util::b(&meta, "classical") || types.get(&sid).map(|t| t == "classical").unwrap_or(false);
            let need_lrc = (mode == "lyrics" || mode == "all") && !is_cls && lrc.is_empty() && !util::b(&meta, "lyrics");
            let need_cls = (mode == "classical" || mode == "all") && is_cls && (util::st(&meta, "composer").is_empty() || util::st(&meta, "work").is_empty());
            if need_lrc || need_cls {
                targets.push((tid, rel, meta, need_lrc, need_cls));
                if targets.len() >= max_n {
                    break;
                }
            }
        }
        self.set("total", json!(targets.len()));
        for (tid, rel, mut meta, need_lrc, need_cls) in targets {
            if self.stop.load(Ordering::SeqCst) {
                break;
            }
            let (title, artist, album) = (util::st(&meta, "title"), util::st(&meta, "artist"), util::st(&meta, "album"));
            let (orig_title, orig_artist, _) = self.store.original_track_names(tid, &meta);
            let lrc_title = if orig_title.is_empty() { &title } else { &orig_title };
            let lrc_artist = if orig_artist.is_empty() { &artist } else { &orig_artist };
            self.set("current", json!(if artist.is_empty() { title.clone() } else { format!("{artist} - {title}") }));
            let mut fixed = false;
            if need_lrc && !lrc_title.is_empty() {
                let client = reqwest::blocking::Client::new();
                let mut items = lrclib_search(&client, format!("{lrc_title} {lrc_artist}").trim(), 8);
                if items.is_empty() {
                    let cleaned = crate::engine::clean_lyrics_title(lrc_title);
                    if !cleaned.is_empty() && cleaned != *lrc_title {
                        items = lrclib_search(&client, format!("{cleaned} {lrc_artist}").trim(), 8);
                    }
                }
                if items.is_empty() && (lrc_title != &title || lrc_artist != &artist) && !title.is_empty() {
                    items = lrclib_search(&client, format!("{title} {artist}").trim(), 8);
                }
                let mut best = String::new();
                for it in items.iter().take(5) {
                    let synced = util::st(it, "syncedLyrics");
                    let plain = util::st(it, "plainLyrics");
                    if !synced.is_empty() {
                        best = synced;
                        break;
                    }
                    if !plain.is_empty() && best.is_empty() {
                        best = plain;
                    }
                }
                if !best.is_empty() && self.store.save_lyrics(tid, &best, false).is_ok() {
                    fixed = true;
                }
            }
            if need_cls {
                let hay = format!("{} {artist} {album} {title} {rel}", util::s(&meta, "composer")).to_lowercase();
                let mut comp = util::st(&meta, "composer");
                if comp.is_empty() {
                    if let Some((_, canon)) = TABLES.composers.iter().find(|(n, _)| hay.contains(&n.to_lowercase())) {
                        comp = canon.clone();
                    }
                }
                let mut work = util::st(&meta, "work");
                if work.is_empty() && !title.is_empty() {
                    work = if let Some((a, _)) = title.split_once(':') {
                        a.trim().to_string()
                    } else if let Some((a, _)) = title.split_once(" - ") {
                        a.trim().to_string()
                    } else {
                        String::new()
                    };
                }
                // AI fallback when rule-based regex could not identify composer or work
                if comp.is_empty() || work.is_empty() {
                    let resp = self.ai.complete(&json!({
                        "messages": [
                            {"role": "system", "content": "你是古典音乐编目专家。请从曲名、艺人、专辑和路径中提取规范的作曲家(composer)与作品名(work)。仅返回合法 JSON：{\"composer\":\"...\",\"work\":\"...\"}"},
                            {"role": "user", "content": format!("曲名={title} | 艺人={artist} | 专辑={album} | 路径={rel}")},
                        ],
                        "max_tokens": 160,
                        "temperature": 0.1,
                    }));
                    if let Ok(r) = resp {
                        let text = util::or(util::s(&r, "content"), &util::s(&r, "reply"));
                        if let Some(parsed) = crate::engine::mood::extract_json_object(&text) {
                            if comp.is_empty() {
                                comp = util::clip(&util::st(&parsed, "composer"), 64);
                            }
                            if work.is_empty() {
                                work = util::clip(&util::st(&parsed, "work"), 120);
                            }
                        }
                    }
                }
                if work.is_empty() && !album.is_empty() {
                    work = album.clone();
                }
                let comp_changed = !comp.is_empty() && meta.get("composer").and_then(Value::as_str) != Some(comp.as_str());
                let work_changed = !work.is_empty() && meta.get("work").and_then(Value::as_str) != Some(work.as_str());
                if comp_changed || work_changed {
                    if !comp.is_empty() {
                        meta["composer"] = json!(comp);
                    }
                    if !work.is_empty() {
                        meta["work"] = json!(work);
                    }
                    meta["classical"] = json!(true);
                    self.write_meta(tid, &meta);
                    fixed = true;
                }
            }
            self.bump("done", 1);
            if fixed {
                self.bump("fixed", 1);
            }
            std::thread::sleep(Duration::from_millis(250));
        }
    }

    fn enrich_metadata(&self, max_n: usize) {
        let (types, rows) = self.rows("SELECT id, source_id, rel_path, '', '', meta_json FROM source_tracks ORDER BY source_id ASC, ord ASC");
        let mut pending: Vec<(i64, Value, bool, bool)> = Vec::new();
        for (tid, sid, _, _, _, mj) in rows {
            let meta = util::parse_json_or(&mj, json!({}));
            if util::b(&meta, "classical") || types.get(&sid).map(|t| t == "classical").unwrap_or(false) {
                continue;
            }
            let (ng, nc) = (util::st(&meta, "genre").is_empty(), util::st(&meta, "country").is_empty());
            if ng || nc {
                pending.push((tid, meta, ng, nc));
                if pending.len() >= max_n {
                    break;
                }
            }
        }
        self.set("total", json!(pending.len()));
        if pending.is_empty() {
            return;
        }
        let orig_map = self.store.zh_original_fields_map();
        let mut order: Vec<(String, String)> = Vec::new();
        let mut groups: HashMap<(String, String), Vec<(i64, Value, bool, bool)>> = HashMap::new();
        for item in pending {
            let disp_art = util::or(util::s(&item.1, "albumArtist"), &util::s(&item.1, "artist")).trim().to_string();
            let disp_alb = util::st(&item.1, "album");
            let (eff_art, eff_alb) = match orig_map.get(&item.0) {
                Some((_, oa, oaa, oalb)) => (
                    if !oaa.is_empty() { oaa.clone() } else if !oa.is_empty() { oa.clone() } else { disp_art },
                    if !oalb.is_empty() { oalb.clone() } else { disp_alb },
                ),
                None => (disp_art, disp_alb),
            };
            let k = (eff_art, eff_alb);
            if !groups.contains_key(&k) {
                order.push(k.clone());
            }
            groups.entry(k).or_default().push(item);
        }
        let mut ai_queue: Vec<((String, String), Vec<(i64, Value, bool, bool)>)> = Vec::new();
        let mut updates: Vec<(i64, Value)> = Vec::new();
        for k in order {
            if self.stop.load(Ordering::SeqCst) {
                break;
            }
            let mut items = groups.remove(&k).unwrap_or_default();
            self.set("current", json!(format!("规则匹配：{}", if !k.0.is_empty() { &k.0 } else if !k.1.is_empty() { &k.1 } else { "未知" })));
            let (rg, rc) = lookup_artist_metadata(&k.0, "");
            let mut need_ai = false;
            for (tid, meta, ng, nc) in items.iter_mut() {
                let mut changed = false;
                if *ng && !rg.is_empty() {
                    meta["genre"] = json!(rg);
                    *ng = false;
                    changed = true;
                }
                if *nc && !rc.is_empty() {
                    meta["country"] = json!(rc);
                    *nc = false;
                    changed = true;
                }
                if changed {
                    updates.push((*tid, meta.clone()));
                }
                if *ng || *nc {
                    need_ai = true;
                }
            }
            if need_ai {
                ai_queue.push((k, items));
            } else {
                self.bump("done", items.len() as i64);
                if !rg.is_empty() || !rc.is_empty() {
                    self.bump("fixed", items.len() as i64);
                }
            }
        }
        for (tid, meta) in updates.drain(..) {
            self.write_meta(tid, &meta);
        }
        let total_groups = ai_queue.len();
        for (ci, chunk) in ai_queue.chunks(20).enumerate() {
            if self.stop.load(Ordering::SeqCst) {
                break;
            }
            let lines: Vec<String> = chunk
                .iter()
                .enumerate()
                .map(|(i, ((ak, alb), items))| {
                    let sample = util::st(&items[0].1, "title");
                    let g = util::st(&items[0].1, "genre");
                    format!("{i}. 艺人={} | 专辑={} | 现有流派={}", if ak.is_empty() { "未知" } else { ak }, if alb.is_empty() { &sample } else { alb }, if g.is_empty() { "空" } else { &g })
                })
                .collect();
            self.set("current", json!(format!("AI 批量识别流派与国家 ({}/{} 组)…", (ci * 20 + 20).min(total_groups), total_groups)));
            let mut res_map: HashMap<usize, (String, String)> = HashMap::new();
            let resp = self.ai.complete(&json!({
                "messages": [
                    {"role": "system", "content": "你是资深音乐资料编目专家。请为每条音乐记录补充准确的中文音乐流派(genre)和艺人所属具体国家/地区(country)。流派示例：后摇、摇滚、独立摇滚、华语流行、民谣、爵士、电子、新古典、电影原声、新世纪、金属、世界音乐、数摇、氛围音乐。国家/地区示例：中国内地、中国台湾、中国香港、新加坡、日本、韩国、美国、英国、加拿大、冰岛、瑞典、挪威、丹麦、芬兰、德国、法国、意大利、爱尔兰、澳大利亚、西班牙、俄罗斯。仅返回合法 JSON：{\"items\":[{\"idx\":0,\"genre\":\"...\",\"country\":\"...\"}]}"},
                    {"role": "user", "content": lines.join("\n")},
                ],
                "json": true, "temperature": 0.1,
            }));
            if let Ok(r) = resp {
                let text = util::or(util::s(&r, "text"), &util::s(&r, "content"));
                if let Some(m) = JSON_BLOCK.find(text.trim()) {
                    if let Ok(parsed) = serde_json::from_str::<Value>(m.as_str()) {
                        for row in util::as_arr(parsed.get("items")) {
                            if !row.is_object() {
                                continue;
                            }
                            let idx = util::py_int(row.get("idx").unwrap_or(&json!(-1)), -1);
                            let g = util::clip(&util::st(row, "genre"), 48);
                            let c = util::clip(&util::st(row, "country"), 48);
                            if idx >= 0 && (idx as usize) < chunk.len() && (!g.is_empty() || !c.is_empty()) {
                                res_map.insert(idx as usize, (g, c));
                            }
                        }
                    }
                }
            }
            for (i, (_, items)) in chunk.iter().enumerate() {
                let (ag, ac) = res_map.get(&i).cloned().unwrap_or_default();
                let mut fixed = 0;
                for (tid, meta, _, _) in items {
                    let mut meta = meta.clone();
                    let mut changed = false;
                    if util::st(&meta, "genre").is_empty() && !ag.is_empty() {
                        meta["genre"] = json!(ag);
                        changed = true;
                    }
                    if util::st(&meta, "country").is_empty() && !ac.is_empty() {
                        meta["country"] = json!(ac);
                        changed = true;
                    }
                    if changed {
                        self.write_meta(*tid, &meta);
                        fixed += 1;
                    }
                }
                self.bump("done", items.len() as i64);
                self.bump("fixed", fixed);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn audit_row(id: i64, source: &str, meta: Value) -> ClassicalAuditRow {
        ClassicalAuditRow { id, source_id: source.into(), source_name: source.into(),
            source_type: if source == "classical" { "classical" } else { "standard" }.into(),
            file_name: format!("{id}.flac"), meta_json: meta.to_string() }
    }

    #[test]
    fn classical_audit_keeps_performances_separate_and_filters_issues() {
        let rows = || vec![
            audit_row(1, "classical", json!({"title":"Symphony I", "album":"Symphony", "artist":"Orchestra A", "composer":"Various Composers", "work":""})),
            audit_row(2, "classical", json!({"title":"Symphony I", "album":"Symphony", "artist":"Orchestra B", "composer":"", "work":""})),
            audit_row(3, "classical", json!({"title":"Adagio", "composer":"Bach", "work":"Suite", "albumArtist":"Bach Estate", "conductor":"Gardiner", "ensemble":"English Baroque Soloists"})),
            audit_row(4, "classical", json!({"title":"Classical flag", "classical":true, "album":"Other", "composer":"Bach", "work":"Suite"})),
            audit_row(5, "standard", json!({"title":"Pop", "album":"Pop"})),
            audit_row(6, "standard", json!({"title":"Standard marked classical", "classical":true})),
        ];
        let all = classical_audit_rows(rows(), &json!({}));
        assert_eq!(all["summary"]["tracks"], 4);
        assert_eq!(all["summary"]["albums"], 2);
        assert_eq!(all["summary"]["composers"], 1);
        assert_eq!(all["summary"]["missingComposer"], 1);
        assert_eq!(all["summary"]["genericComposer"], 1);
        assert_eq!(all["summary"]["missingWork"], 2);
        assert_eq!(all["summary"]["missingAlbum"], 1);
        assert_eq!(all["total"], 3); // neither identical titles nor distinct performances are merged
        let every = classical_audit_rows(rows(), &json!({"issue":"allTracks"}));
        assert_eq!(every["total"], 4); // includes a clean classical track, never includes a non-classical track
        assert!(every["issues"].as_array().unwrap().iter().any(|r| r["id"] == 4 && r["issues"].as_array().unwrap().is_empty()));
        assert!(!every["issues"].as_array().unwrap().iter().any(|r| r["id"] == 5 || r["id"] == 6));
        let filtered_every = classical_audit_rows(rows(), &json!({"issue":"allTracks", "query":"classical flag", "limit":1}));
        assert_eq!(filtered_every["total"], 1);
        assert_eq!(filtered_every["issues"][0]["id"], 4);
        let page = classical_audit_rows(rows(), &json!({"issue":"missingWork", "limit":1, "offset":1}));
        assert_eq!(page["total"], 2);
        assert_eq!(page["issues"].as_array().unwrap().len(), 1);
        assert_eq!(page["summary"], all["summary"]); // filters do not silently change totals
        let search = classical_audit_rows(rows(), &json!({"query":"orchestra b", "issue":"missingComposer"}));
        assert_eq!(search["total"], 1);
        assert_eq!(search["issues"][0]["id"], 2);
        let credits = classical_audit_rows(rows(), &json!({"query":"gardiner"}));
        assert_eq!(credits["issues"][0]["albumArtist"], "Bach Estate");
        assert_eq!(credits["issues"][0]["conductor"], "Gardiner");
        assert_eq!(credits["issues"][0]["ensemble"], "English Baroque Soloists");
        assert_eq!(classical_audit_rows(rows(), &json!({"issue":"genericComposer"}))["issues"][0]["id"], 1);
    }

    #[test]
    fn classical_audit_reads_index_and_returns_errors() {
        let db = rusqlite::Connection::open_in_memory().unwrap();
        assert!(read_classical_audit_rows(&db).is_err()); // missing schema is not an empty catalogue
        db.execute_batch("CREATE TABLE sources (id TEXT, name TEXT, library_type TEXT, enabled INTEGER);\
            CREATE TABLE source_tracks (id INTEGER, source_id TEXT, file_name TEXT, meta_json TEXT);\
            INSERT INTO sources VALUES ('c','Ancient','classical',1);\
            INSERT INTO sources VALUES ('off','Disabled','classical',0);\
            INSERT INTO sources VALUES ('std','Standard','standard',1);\
            INSERT INTO source_tracks VALUES (7,'c','track.flac','{\"title\":\"Movement\",\"composer\":\"Various Composers\"}');\
            INSERT INTO source_tracks VALUES (8,'off','track.flac','{}');\
            INSERT INTO source_tracks VALUES (9,'std','track.flac','{\"classical\":true}');\
            INSERT INTO source_tracks VALUES (10,'orphan','track.flac','{}');").unwrap();
        let rows = read_classical_audit_rows(&db).unwrap();
        let result = classical_audit_rows(rows, &json!({"query":"movement", "issue":"genericComposer", "limit":500}));
        assert_eq!(result["summary"]["tracks"], 1);
        assert_eq!(result["limit"], 200);
        assert_eq!(result["total"], 1);
        assert_eq!(result["issues"][0]["sourceName"], "Ancient");
        assert!(validate_classical_issue(&json!({"issue":"missingWork"})).is_ok());
        assert!(validate_classical_issue(&json!({"issue":"allTracks"})).is_ok());
        assert!(validate_classical_issue(&json!({"issue":"nonsense"})).is_err());
    }

    #[test]
    fn helpers() {
        assert_eq!(norm_dedupe_text("Hello (Live) [2019] World!"), "helloworld");
        assert_eq!(lookup_artist_metadata("Mogwai", ""), ("后摇".to_string(), "英国".to_string()));
        assert_eq!(lookup_artist_metadata("Jay Chou feat. X", ""), ("华语流行".to_string(), "中国台湾".to_string()));
    }
}
