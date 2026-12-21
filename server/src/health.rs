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
use std::collections::{BTreeSet, HashMap};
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
        if !["lyrics", "classical", "metadata", "all"].contains(&m.as_str()) {
            m = "lyrics".into();
        }
        let max_n = limit.clamp(1, if m == "metadata" { 2000 } else { 300 }) as usize;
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

    #[test]
    fn helpers() {
        assert_eq!(norm_dedupe_text("Hello (Live) [2019] World!"), "helloworld");
        assert_eq!(lookup_artist_metadata("Mogwai", ""), ("后摇".to_string(), "英国".to_string()));
        assert_eq!(lookup_artist_metadata("Jay Chou feat. X", ""), ("华语流行".to_string(), "中国台湾".to_string()));
    }
}
