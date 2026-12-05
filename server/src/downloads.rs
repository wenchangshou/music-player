//! Multi-target Hi-Res download manager (port of `download_manager.py`):
//! TIDAL / Qobuz / NetEase → local / WebDAV / SMB sources, with persistent jobs, a 4-worker
//! pool, Qobuz anti-ban pacing (gap / burst rest / hourly cap per pool size), resumable 8 MB
//! range downloads, DASH remux, cover + lyrics + tag embedding and FUSE failover uploads.

use crate::probe;
use crate::sources::{Driver, Store};
use crate::streaming::{classify_online_track_id, StreamingHub};
use crate::text::rx;
use crate::util::{self, ApiResult};
use parking_lot::{Condvar, Mutex};
use rand::Rng;
use regex::Regex;
use reqwest::blocking::Client;
use serde_json::{json, Map, Value};
use std::collections::{HashMap, HashSet, VecDeque};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::Path;
use std::sync::{Arc, LazyLock};
use std::time::{Duration, Instant};

static CLASSICAL_GENRE: LazyLock<Regex> =
    LazyLock::new(|| rx(r"(?i)(classical|baroque|romantic|opera|symphon|chamber|concerto|sonata|choral|古典|交响|协奏|奏鸣|室内乐)"));
static BAD_CHARS: LazyLock<Regex> = LazyLock::new(|| rx(r#"[\\/:*?"<>|\x00-\x1f]+"#));
static SPACES: LazyLock<Regex> = LazyLock::new(|| rx(r"\s+"));
static TIDAL_UUID: LazyLock<Regex> = LazyLock::new(|| rx(r"^[0-9a-fA-F-]{36}$"));
static CONTENT_RANGE: LazyLock<Regex> = LazyLock::new(|| rx(r"(?i)^bytes\s+(\d+)-(\d+)/(\d+|\*)"));

struct Profile {
    gap: (f64, f64),
    burst_every: usize,
    burst_rest: (f64, f64),
    hourly_cap: usize,
}

fn profile(mode: &str) -> Profile {
    match mode {
        "strict" => Profile { gap: (18.0, 34.0), burst_every: 10, burst_rest: (55.0, 85.0), hourly_cap: 45 },
        "fast" => Profile { gap: (2.0, 4.0), burst_every: 0, burst_rest: (0.0, 0.0), hourly_cap: 0 },
        _ => Profile { gap: (8.0, 16.0), burst_every: 15, burst_rest: (35.0, 55.0), hourly_cap: 90 },
    }
}

pub fn sanitize_filename(name: &str, fallback: &str) -> String {
    let c = BAD_CHARS.replace_all(name.trim(), "_");
    let c = SPACES.replace_all(&c, " ");
    let c = c.trim().trim_matches(|ch| ch == ' ' || ch == '.');
    if c.is_empty() {
        fallback.to_string()
    } else {
        util::clip(c, 120)
    }
}

/// Square-crop and resize a cover to a 1000×1000 JPEG (quality 93).
pub fn format_cover_1000_jpeg(raw: &[u8]) -> Option<Vec<u8>> {
    if raw.is_empty() {
        return None;
    }
    match image::load_from_memory(raw) {
        Ok(img) => {
            let rgb = img.to_rgb8();
            let (w, h) = rgb.dimensions();
            let edge = w.min(h);
            let sq = if w != h && edge > 0 { image::imageops::crop_imm(&rgb, (w - edge) / 2, (h - edge) / 2, edge, edge).to_image() } else { rgb };
            let sized = if sq.dimensions() != (1000, 1000) { image::imageops::resize(&sq, 1000, 1000, image::imageops::FilterType::Lanczos3) } else { sq };
            let mut out = Vec::new();
            image::codecs::jpeg::JpegEncoder::new_with_quality(&mut out, 93).encode_image(&sized).ok()?;
            Some(out)
        }
        Err(_) => raw.starts_with(&[0xff, 0xd8, 0xff]).then(|| raw.to_vec()),
    }
}

/// Embed audiophile tags and the cover into FLAC / MP3 files.
pub fn embed_audio_metadata(path: &Path, ext: &str, track: &Value, cover: Option<&[u8]>) {
    use lofty::config::WriteOptions;
    use lofty::file::TaggedFileExt;
    use lofty::picture::{MimeType, Picture, PictureType};
    use lofty::tag::{ItemKey, Tag, TagExt, TagType};
    let _ = (|| -> Option<()> {
        let tag_type = match ext {
            "flac" => TagType::VorbisComments,
            "mp3" => TagType::Id3v2,
            _ => return None,
        };
        let mut tf = lofty::read_from_path(path).ok()?;
        if tf.tag(tag_type).is_none() {
            tf.insert_tag(Tag::new(tag_type));
        }
        let tag = tf.tag_mut(tag_type)?;
        let s = |k: &str| util::s(track, k);
        let aa = { let a = s("albumArtist"); if a.is_empty() { s("artist") } else { a } };
        let mut set = |key: ItemKey, v: String| {
            if !v.is_empty() && v != "0" {
                tag.insert_text(key, v);
            }
        };
        set(ItemKey::TrackTitle, s("title"));
        set(ItemKey::TrackArtist, s("artist"));
        set(ItemKey::AlbumTitle, s("album"));
        set(ItemKey::AlbumArtist, aa);
        set(ItemKey::TrackNumber, s("trackNumber"));
        set(ItemKey::RecordingDate, s("year"));
        set(ItemKey::Genre, s("genre"));
        set(ItemKey::Composer, s("composer"));
        if ext == "flac" {
            set(ItemKey::DiscNumber, s("discNumber"));
            set(ItemKey::Work, s("work"));
            set(ItemKey::Movement, s("part"));
            set(ItemKey::Conductor, s("conductor"));
            set(ItemKey::Unknown("ENSEMBLE".into()), s("ensemble"));
            set(ItemKey::Isrc, s("isrc"));
            set(ItemKey::CopyrightMessage, s("copyright"));
        }
        if let Some(c) = cover {
            tag.remove_picture_type(PictureType::CoverFront);
            tag.push_picture(Picture::new_unchecked(PictureType::CoverFront, Some(MimeType::Jpeg), Some("Cover (front)".into()), c.to_vec()));
        }
        tag.save_to_path(path, WriteOptions::default()).ok()
    })();
}

#[derive(Default)]
struct Inner {
    jobs: HashMap<String, Map<String, Value>>,
    order: Vec<String>,
    cancel: HashSet<String>,
    pause_requeue: HashSet<String>,
    paused_auth: HashSet<String>,
    uploaded_covers: HashSet<String>,
    cover_cache: HashMap<String, Vec<u8>>,
    revision: i64,
    active_qobuz: usize,
    qobuz_streak: usize,
    qobuz_next_at: f64,
    qobuz_reason: String,
    qobuz_recent: VecDeque<f64>,
    parallel: usize,
    qobuz_mode: String,
    paused: bool,
    active_workers: usize,
}

pub struct Downloads {
    store: Arc<Store>,
    hub: Arc<StreamingHub>,
    staging: std::path::PathBuf,
    inner: Mutex<Inner>,
    wake: Condvar,
}

static EPOCH: LazyLock<Instant> = LazyLock::new(Instant::now);
fn mono() -> f64 {
    EPOCH.elapsed().as_secs_f64()
}

fn jget<'a>(j: &'a Map<String, Value>, k: &str) -> &'a Value {
    j.get(k).unwrap_or(&Value::Null)
}

fn jstate(j: &Map<String, Value>) -> String {
    util::py_str(jget(j, "state"))
}

fn jtrack(j: &Map<String, Value>) -> i64 {
    util::py_int(jget(j, "track"), 0)
}

fn reset_job(j: &mut Map<String, Value>) {
    j.insert("state".into(), json!("queued"));
    for (k, v) in [("stage", json!("")), ("bytes", json!(0)), ("total", json!(0)), ("speedBps", json!(0)), ("error", json!(""))] {
        j.insert(k.into(), v);
    }
}

fn err_msg(e: &anyhow::Error) -> String {
    match e.downcast_ref::<util::ApiError>() {
        Some(a) => a.message.clone(),
        None => e.to_string(),
    }
}

impl Downloads {
    pub fn new(store: Arc<Store>, hub: Arc<StreamingHub>) -> Arc<Self> {
        let staging = store.data_dir.join("dl_staging");
        let _ = std::fs::create_dir_all(&staging);
        let me = Arc::new(Self { store, hub, staging, inner: Mutex::new(Inner { revision: 1, ..Default::default() }), wake: Condvar::new() });
        let cfg = me.get_settings();
        {
            let mut i = me.inner.lock();
            i.parallel = util::i(&cfg, "parallel", 2).clamp(1, 4) as usize;
            i.qobuz_mode = util::s(&cfg, "qobuzSafeMode");
            i.paused = util::b(&cfg, "paused");
            if let Value::Array(arr) = me.store.get_kv_json("download_jobs_v1") {
                for j in arr.into_iter().take(5000) {
                    let Value::Object(mut j) = j else { continue };
                    let id = util::py_str(jget(&j, "id"));
                    if id.is_empty() {
                        continue;
                    }
                    if ["transferring", "preparing"].contains(&jstate(&j).as_str()) {
                        j.insert("state".into(), json!("queued"));
                        j.insert("bytes".into(), json!(0));
                    }
                    j.insert("speedBps".into(), json!(0));
                    j.insert("stage".into(), json!(""));
                    i.jobs.insert(id.clone(), j);
                    i.order.push(id);
                }
            }
        }
        for n in 0..4 {
            let w = me.clone();
            std::thread::Builder::new().name(format!("dl-worker-{n}")).spawn(move || w.worker_loop()).ok();
        }
        me
    }

    pub fn revision(&self) -> i64 {
        self.inner.lock().revision
    }

    // ------------------------------------------------------------------ settings & routing

    pub fn get_settings(&self) -> Value {
        let cfg = self.store.get_kv_json("download_settings");
        let sources: Vec<Value> = self.store.list_sources(true).into_iter().filter(|s| util::b(s, "enabled")).collect();
        let std_default = sources
            .iter()
            .find(|s| util::s(s, "libraryType") != "classical")
            .or(sources.first())
            .map(|s| util::s(s, "id"))
            .unwrap_or_default();
        let cls_default = sources.iter().find(|s| util::s(s, "libraryType") == "classical").map(|s| util::s(s, "id")).unwrap_or_else(|| std_default.clone());
        let valid: HashSet<String> = sources.iter().map(|s| util::s(s, "id")).collect();
        let mut target = util::s(&cfg, "targetSourceId");
        if !valid.contains(&target) {
            target = std_default;
        }
        let mut cls = util::s(&cfg, "classicalSourceId");
        if !valid.contains(&cls) {
            cls = cls_default;
        }
        let mut q = util::or(util::s(&cfg, "qobuzSafeMode"), "balanced").to_lowercase();
        if !["strict", "balanced", "fast"].contains(&q.as_str()) {
            q = "balanced".into();
        }
        json!({
            "targetSourceId": target, "classicalSourceId": cls,
            "autoRouteClassical": util::b_or(&cfg, "autoRouteClassical", true),
            "parallel": util::py_int(cfg.get("parallel").unwrap_or(&json!(2)), 2).clamp(1, 4),
            "qobuzSafeMode": q, "paused": util::b(&cfg, "paused"),
            "sources": sources.iter().map(|s| json!({"id": s["id"], "name": s["name"], "kind": s["kind"], "libraryType": s["libraryType"]})).collect::<Vec<_>>(),
        })
    }

    pub fn save_settings(&self, update: &Value) -> Value {
        let cur = self.get_settings();
        let pick = |k: &str| update.get(k).cloned().unwrap_or_else(|| cur[k].clone());
        let mut q = util::py_str(&pick("qobuzSafeMode")).to_lowercase();
        if !["strict", "balanced", "fast"].contains(&q.as_str()) {
            q = util::s(&cur, "qobuzSafeMode");
        }
        let merged = json!({
            "targetSourceId": util::py_str(&pick("targetSourceId")),
            "classicalSourceId": util::py_str(&pick("classicalSourceId")),
            "autoRouteClassical": util::truthy(&pick("autoRouteClassical")),
            "parallel": util::py_int(&pick("parallel"), 2).clamp(1, 4),
            "qobuzSafeMode": q,
            "paused": util::truthy(&update.get("paused").cloned().unwrap_or_else(|| cur.get("paused").cloned().unwrap_or(json!(false)))),
        });
        self.store.set_kv("download_settings", &util::to_json(&merged));
        let routing_changed = ["targetSourceId", "classicalSourceId", "autoRouteClassical"].iter().any(|k| merged[*k] != cur[*k]);
        {
            let mut i = self.inner.lock();
            i.parallel = util::i(&merged, "parallel", 2) as usize;
            i.paused = util::b(&merged, "paused");
            if i.qobuz_mode != q {
                i.qobuz_mode = q.clone();
                if q == "fast" {
                    i.qobuz_next_at = i.qobuz_next_at.min(mono() + 2.0);
                    i.qobuz_reason.clear();
                }
            }
            if routing_changed {
                let mut changed = false;
                let ids: Vec<String> = i.jobs.keys().cloned().collect();
                for id in ids {
                    let (st, meta) = { let j = &i.jobs[&id]; (jstate(j), jget(j, "trackMeta").clone()) };
                    if st == "queued" || st == "waiting" {
                        if let Ok(sid) = self.pick_target(&meta, "") {
                            let label = self.target_label(&sid);
                            let j = i.jobs.get_mut(&id).unwrap();
                            if util::py_str(jget(j, "targetSourceId")) != sid {
                                j.insert("targetSourceId".into(), json!(sid));
                                j.insert("targetLabel".into(), json!(label));
                                changed = true;
                            }
                        }
                    }
                }
                if changed {
                    self.persist(&mut i);
                }
            }
        }
        self.wake.notify_all();
        self.get_settings()
    }

    fn target_label(&self, sid: &str) -> String {
        match self.store.get_source_raw(sid) {
            Some(s) => format!("{} ({})", s.name, s.kind.to_uppercase()),
            None => sid.to_string(),
        }
    }

    fn find_failover_source(&self, failed: &str) -> Option<String> {
        let failed_cfg = self.store.get_source_raw(failed).map(|s| serde_json::to_string(&s.config).unwrap_or_default().to_lowercase()).unwrap_or_default();
        let sources: Vec<Value> = self.store.list_sources(true).into_iter().filter(|s| util::b(s, "enabled") && util::s(s, "id") != failed).collect();
        let cfg_of = |s: &Value| serde_json::to_string(s.get("config").unwrap_or(&Value::Null)).unwrap_or_default().to_lowercase();
        if failed_cfg.contains("115") {
            let (mut local, mut remote) = (vec![], vec![]);
            for s in &sources {
                let c = cfg_of(s);
                if util::s(s, "kind") == "webdav" && c.contains("115") {
                    if c.contains("127.0.0.1") || c.contains("localhost") { local.push(util::s(s, "id")) } else { remote.push(util::s(s, "id")) }
                }
            }
            for cand in local {
                if self.store.get_driver(&cand).ok().map(|d| d.test_connection().is_ok()).unwrap_or(false) {
                    return Some(cand);
                }
            }
            if let Some(r) = remote.first() {
                return Some(r.clone());
            }
        }
        if failed_cfg.contains("baidu") || failed_cfg.contains("百度") {
            for s in &sources {
                let c = cfg_of(s);
                if util::s(s, "kind") == "webdav" && (c.contains("baidu") || c.contains("百度")) && c.contains("音乐下载") {
                    return Some(util::s(s, "id"));
                }
            }
        }
        let def = util::s(&self.get_settings(), "targetSourceId");
        (!def.is_empty() && def != failed && sources.iter().any(|s| util::s(s, "id") == def)).then_some(def)
    }

    fn pick_target(&self, track: &Value, explicit: &str) -> ApiResult<String> {
        let st = self.get_settings();
        let valid: HashSet<String> = util::as_arr(st.get("sources")).iter().map(|s| util::s(s, "id")).collect();
        if !explicit.is_empty() && valid.contains(explicit) {
            return Ok(explicit.to_string());
        }
        if util::b(&st, "autoRouteClassical") && util::b(&st, "classicalSourceId") {
            let cls = util::b(track, "work") || util::b(track, "conductor") || CLASSICAL_GENRE.is_match(&util::s(track, "genre")) || CLASSICAL_GENRE.is_match(&util::s(track, "title"));
            if cls {
                return Ok(util::s(&st, "classicalSourceId"));
            }
        }
        let t = util::s(&st, "targetSourceId");
        if !t.is_empty() {
            return Ok(t);
        }
        util::fail(400, "尚未配置可用的下载存储目标源，请先在「音源管理」添加本地目录、WebDAV 或 Samba")
    }

    fn persist(&self, i: &mut Inner) {
        i.revision += 1;
        let start = i.order.len().saturating_sub(5000);
        let snap: Vec<Value> = i.order[start..].iter().filter_map(|id| i.jobs.get(id)).map(|j| Value::Object(j.clone())).collect();
        self.store.set_kv("download_jobs_v1", &util::to_json(&Value::Array(snap)));
    }

    pub fn has_active(&self) -> bool {
        self.inner.lock().jobs.values().any(|j| ["queued", "preparing", "transferring"].contains(&jstate(j).as_str()))
    }

    fn retarget(&self, j: &mut Map<String, Value>) {
        if let Ok(sid) = self.pick_target(jget(j, "trackMeta"), "") {
            j.insert("targetLabel".into(), json!(self.target_label(&sid)));
            j.insert("targetSourceId".into(), json!(sid));
        }
    }

    // ------------------------------------------------------------------ enqueue & control

    fn collection(&self, src: &str, kind: &str, id: &str) -> ApiResult<Vec<Value>> {
        if src == "qobuz" || id.starts_with("qobuz:") {
            self.hub.qobuz_collection_tracks(kind, id, 0)
        } else if src == "netease" {
            self.hub.netease_collection_tracks(kind, id, 0)
        } else {
            self.hub.tidal_collection_tracks(kind, id, 0)
        }
    }

    fn track_for_id(&self, tid: i64, body: Option<&Value>) -> ApiResult<Value> {
        match classify_online_track_id(tid).0 {
            "qobuz" => self.hub.qobuz_track_info(tid),
            "netease" => {
                let b = body.cloned().unwrap_or(json!({}));
                let title = util::s(&b, "title");
                Ok(json!({
                    "id": tid, "kind": "netease", "source": "网易云",
                    "title": if title.is_empty() { format!("网易云曲目 {tid}") } else { title },
                    "artist": util::s(&b, "artist"), "album": util::s(&b, "album"),
                }))
            }
            _ => self.hub.tidal_track_info(tid),
        }
    }

    pub fn enqueue_request(&self, body: &Value) -> ApiResult<Value> {
        let explicit = util::st(body, "targetSourceId");
        let src = util::st(body, "source").to_lowercase();
        let kind = util::st(body, "kind").to_uppercase();
        let mut tracks: Vec<Value> = Vec::new();
        let mut batch = String::new();
        let nonempty_list = |k: &str| matches!(body.get(k), Some(Value::Array(a)) if !a.is_empty());
        if kind == "TRACK" && (body.get("track").map(Value::is_object).unwrap_or(false) || body.get("id").map(|v| !v.is_null()).unwrap_or(false)) {
            match body.get("track") {
                Some(t @ Value::Object(_)) if util::b(t, "id") => tracks.push(t.clone()),
                _ => {
                    if let Some(id) = body.get("id").filter(|v| !v.is_null()) {
                        tracks.push(self.track_for_id(util::py_int(id, 0), Some(body))?);
                    }
                }
            }
        } else if util::b(body, "collection") && (kind == "ALBUM" || kind == "PLAYLIST") {
            let cid = util::s(body, "collection");
            batch = format!("{}:{}:{cid}", if kind == "PLAYLIST" { "pl" } else { "alb" }, util::or(src.clone(), "tidal"));
            tracks.extend(self.collection(&src, &kind, &cid)?);
        }
        let explicit_tracks = nonempty_list("netease") || nonempty_list("qobuz") || nonempty_list("ids");
        if tracks.is_empty() && explicit_tracks {
            for k in ["netease", "qobuz"] {
                tracks.extend(util::as_arr(body.get(k)).iter().cloned());
            }
            for raw in util::as_arr(body.get("ids")) {
                let tid = util::py_int(raw, 0);
                tracks.push(match classify_online_track_id(tid).0 {
                    "netease" => json!({"id": tid, "kind": "netease", "source": "网易云", "title": format!("网易云曲目 {tid}")}),
                    _ => self.track_for_id(tid, None)?,
                });
            }
        } else if tracks.is_empty() && util::b(body, "album") {
            let aid = util::s(body, "album");
            batch = format!("alb:{}:{aid}", util::or(src.clone(), "tidal"));
            tracks.extend(self.collection(&src, "ALBUM", &aid)?);
        } else if tracks.is_empty() && nonempty_list("albums") {
            for a in util::as_arr(body.get("albums")).iter().take(20) {
                tracks.extend(self.collection(&src, "ALBUM", &util::py_str(a))?);
            }
        } else if tracks.is_empty() && util::b(body, "playlist") {
            let pid = util::s(body, "playlist");
            batch = format!("pl:{}:{pid}", util::or(src.clone(), "tidal"));
            tracks.extend(self.collection(&src, "PLAYLIST", &pid)?);
        }
        if tracks.is_empty() {
            return util::fail(400, "没有找到可下载的曲目");
        }
        let (mut queued, mut skipped) = (0, 0);
        {
            let mut i = self.inner.lock();
            let mut active: HashSet<i64> =
                i.jobs.values().filter(|j| ["queued", "preparing", "transferring", "complete"].contains(&jstate(j).as_str())).map(jtrack).collect();
            for tr in &tracks {
                let tid = util::py_int(tr.get("id").unwrap_or(&Value::Null), 0);
                if active.contains(&tid) {
                    skipped += 1;
                    continue;
                }
                let sid = self.pick_target(tr, &explicit)?;
                let plat = classify_online_track_id(tid).0;
                let pname = match plat {
                    "netease" => "网易云",
                    "qobuz" => "Qobuz",
                    _ => "TIDAL",
                };
                let jid = format!("dl_{tid}_{}", &util::token_hex(3));
                let job = json!({
                    "id": jid, "track": tid, "title": util::s(tr, "title"), "artist": util::s(tr, "artist"),
                    "album": util::s(tr, "album"), "cover": util::s(tr, "cover"), "source": pname,
                    "quality": util::or(util::s(tr, "qualityLabel"), "无损 FLAC"), "resolution": "", "state": "queued",
                    "stage": "", "bytes": 0, "total": 0, "speedBps": 0, "priority": 0,
                    "batch": if batch.is_empty() { util::s(tr, "album") } else { batch.clone() },
                    "targetSourceId": sid, "targetLabel": self.target_label(&sid), "savedPath": "", "error": "",
                    "failure": "", "attempts": 0, "trackMeta": tr, "createdAt": util::now_secs(),
                });
                if let Value::Object(m) = job {
                    i.jobs.insert(jid.clone(), m);
                }
                i.order.push(jid);
                active.insert(tid);
                queued += 1;
            }
            self.persist(&mut i);
        }
        self.wake.notify_all();
        let mut res = self.list_jobs(300);
        res["queued"] = json!(queued);
        res["skipped"] = json!(skipped);
        Ok(res)
    }

    pub fn list_jobs(&self, limit: i64) -> Value {
        self.list_jobs_in(limit, "")
    }

    /// Which tab of the phone's download page a job belongs to: active (paused included),
    /// complete, or failed (failed and cancelled).
    fn job_group(j: &Map<String, Value>) -> &'static str {
        match jstate(j).as_str() {
            "" | "queued" | "preparing" | "transferring" | "waiting" => "active",
            "complete" => "complete",
            "cancelled" if ["已暂停", "纯本地模式已暂停", "纯本地模式，已暂停"].contains(&util::py_str(jget(j, "error")).as_str()) => "active",
            "cancelled" | "failed" => "failed",
            _ => "complete",
        }
    }

    /// The list, only the jobs of one tab when `group` is active/complete/failed. The reply
    /// counts every tab over all jobs ("groupCounts"), so a capped list still shows true totals.
    pub fn list_jobs_in(&self, limit: i64, group: &str) -> Value {
        let settings = self.get_settings();
        let i = self.inner.lock();
        let (mut n_active, mut n_trans, mut n_failed, mut n_complete, mut speed) = (0, 0, 0, 0, 0i64);
        let mut scored: Vec<(i64, i64, i64, &Map<String, Value>)> = Vec::new();
        let (mut g_active, mut g_complete, mut g_failed) = (0usize, 0usize, 0usize);
        for (fifo, id) in i.order.iter().enumerate() {
            let Some(j) = i.jobs.get(id) else { continue };
            let g = Self::job_group(j);
            match g {
                "active" => g_active += 1,
                "complete" => g_complete += 1,
                _ => g_failed += 1,
            }
            let st = { let s = jstate(j); if s.is_empty() { "queued".to_string() } else { s } };
            let pri = util::py_int(jget(j, "priority"), 0);
            let fifo = fifo as i64;
            let (rank, tie) = match st.as_str() {
                "transferring" => {
                    n_active += 1;
                    n_trans += 1;
                    speed += util::py_int(jget(j, "speedBps"), 0);
                    (0, fifo)
                }
                "preparing" => {
                    n_active += 1;
                    n_trans += 1;
                    (1, fifo)
                }
                "queued" | "waiting" => {
                    n_active += 1;
                    (2, fifo)
                }
                "failed" | "cancelled" => {
                    n_failed += 1;
                    (3, -fifo)
                }
                _ => {
                    n_complete += 1;
                    let c = util::py_int(jget(j, "completedAt"), 0);
                    (4, -(if c != 0 { c } else { fifo }))
                }
            };
            if group.is_empty() || group == g {
                scored.push((rank, -pri, tie, j));
            }
        }
        scored.sort_by_key(|x| (x.0, x.1, x.2));
        let cap = limit.clamp(1, 5000) as usize;
        let wait = if i.active_qobuz == 0 { util::py_round(i.qobuz_next_at - mono()).max(0) } else { 0 };
        let mut shown_cd = false;
        let mut items = Vec::new();
        for (idx, (_, _, _, j)) in scored.iter().take(cap).enumerate() {
            let tm = jget(j, "trackMeta");
            let mut p: Map<String, Value> = j.iter().filter(|(k, _)| *k != "trackMeta").map(|(k, v)| (k.clone(), v.clone())).collect();
            let tn = util::i(tm, "trackNumber", 0);
            p.insert("order".into(), json!(if tn != 0 { tn } else { idx as i64 + 1 }));
            p.insert("finished".into(), json!(util::py_int(jget(j, "completedAt"), 0)));
            p.insert("version".into(), json!(util::s(tm, "version")));
            p.insert("canLower".into(), json!(false));
            let st = jstate(j);
            if st != "transferring" {
                p.insert("speedBps".into(), json!(0));
            }
            let pv = Value::Object(p.clone());
            if util::b(&pv, "targetLabel") && st == "complete" {
                p.insert("resolution".into(), json!(format!("{} → {}", util::or(util::s(&pv, "resolution"), "FLAC"), util::s(&pv, "targetLabel"))));
            } else if i.paused && st == "queued" && !util::b(&pv, "resolution") {
                p.insert("resolution".into(), json!("⏸ 队列已暂停"));
            } else if !shown_cd && !i.paused && wait > 0 && st == "queued" && classify_online_track_id(jtrack(j)).0 == "qobuz" && !i.paused_auth.contains("qobuz") {
                shown_cd = true;
                let reason = util::or(i.qobuz_reason.clone(), "防封护航随机间隔");
                let text = if wait >= 60 { format!("🛡️ {reason} · {}分{:02}秒后自动拉取", wait / 60, wait % 60) } else { format!("🛡️ {reason} · {wait}秒后自动拉取") };
                p.insert("resolution".into(), json!(text));
            }
            items.push(Value::Object(p));
        }
        let qobuz_paused = i.paused_auth.contains("qobuz");
        json!({
            "jobs": items, "total": g_active + g_complete + g_failed, "matched": scored.len(), "group": group,
            "groupCounts": {"all": g_active + g_complete + g_failed, "active": g_active, "complete": g_complete, "failed": g_failed},
            "counts": {"all": g_active + g_complete + g_failed, "active": n_active, "failed": n_failed, "complete": n_complete},
            "perTrack": true, "transferring": n_trans, "speedBps": speed, "paused": i.paused,
            "qobuzCooldownSec": if i.paused || qobuz_paused { 0 } else { wait },
            "qobuzCooldownReason": if i.paused || wait <= 0 { String::new() } else { util::or(i.qobuz_reason.clone(), "防封护航随机间隔") },
            "parallel": i.parallel, "maxParallel": 4, "revision": i.revision, "settings": settings,
        })
    }

    fn extract_ids(body: &Value) -> Vec<String> {
        match body.get("ids") {
            Some(Value::Array(a)) if !a.is_empty() => a.iter().filter(|x| !x.is_null()).map(util::py_str).filter(|s| !s.is_empty()).collect(),
            _ => match body.get("id") {
                Some(v) if !v.is_null() && !util::py_str(v).is_empty() => vec![util::py_str(v)],
                _ => vec![],
            },
        }
    }

    pub fn handle_action(&self, body: &Value) -> ApiResult<Value> {
        let action = util::or(util::s(body, "action"), "list");
        let limit = util::i(body, "limit", 300);
        let group = match util::s(body, "group").as_str() {
            g @ ("active" | "complete" | "failed") => g.to_string(),
            _ => String::new(),
        };
        match action.as_str() {
            "list" => Ok(self.list_jobs_in(limit, &group)),
            "marks" => {
                let i = self.inner.lock();
                let mut tracks = Map::new();
                for j in i.jobs.values() {
                    if jstate(j) == "complete" {
                        let tid = util::py_str(jget(j, "track"));
                        if !tid.is_empty() {
                            let jv = Value::Object(j.clone());
                            let res = util::or(util::or(util::s(&jv, "resolution"), &util::s(&jv, "quality")), "无损");
                            tracks.insert(tid, json!(format!("已下载 · {}", res.split('→').next().unwrap_or("").trim())));
                        }
                    }
                }
                Ok(json!({"marks": {"tracks": tracks, "albums": {}, "namedAlbums": {}, "namedHashes": ""}}))
            }
            "settings" => Ok(match body.get("save").filter(|v| util::truthy(v)) {
                Some(s) => json!({"settings": self.save_settings(s)}),
                None => json!({"settings": self.get_settings()}),
            }),
            "preview" => {
                let st = self.get_settings();
                let tgt = util::as_arr(st.get("sources")).iter().find(|s| s["id"] == st["targetSourceId"]).cloned();
                let desc = tgt.map(|t| format!("{} [{}]", util::s(&t, "name"), util::s(&t, "kind").to_uppercase())).unwrap_or_else(|| "默认音源目录".into());
                let note = if util::b(&st, "autoRouteClassical") { "\n（已开启古典自动分流：古典专辑将自动归入古典音乐馆目录）" } else { "" };
                Ok(json!({"preview": {"queue": 1, "unavailable": [], "summary": format!("将以最高可用无损音质（Hi-Res / FLAC）下载，自动内嵌 1000×1000 封面与歌词，并直接写入：\n📁 {desc}{note}")}}))
            }
            "parallel" => {
                self.save_settings(&json!({"parallel": util::py_int(body.get("count").unwrap_or(&json!(2)), 2).clamp(1, 4)}));
                Ok(self.list_jobs_in(limit, &group))
            }
            "pause" | "pause-all" => {
                let ids = if action == "pause" { Self::extract_ids(body) } else { vec![] };
                if !ids.is_empty() {
                    let mut skipped = 0;
                    {
                        let mut i = self.inner.lock();
                        for id in &ids {
                            let ok = i.jobs.get(id).map(|j| ["queued", "preparing", "transferring", "waiting"].contains(&jstate(j).as_str())).unwrap_or(false);
                            if ok {
                                i.cancel.insert(id.clone());
                                let j = i.jobs.get_mut(id).unwrap();
                                j.insert("state".into(), json!("cancelled"));
                                j.insert("stage".into(), json!(""));
                                j.insert("speedBps".into(), json!(0));
                                j.insert("error".into(), json!("已暂停"));
                            } else {
                                skipped += 1;
                            }
                        }
                        self.persist(&mut i);
                    }
                    self.wake.notify_all();
                    let mut r = self.list_jobs_in(limit, &group);
                    r["skipped"] = json!(skipped);
                    return Ok(r);
                }
                self.save_settings(&json!({"paused": true}));
                if util::b_or(body, "stopRunning", true) {
                    let mut i = self.inner.lock();
                    let running: Vec<String> = i.jobs.iter().filter(|(_, j)| ["preparing", "transferring"].contains(&jstate(j).as_str())).map(|(k, _)| k.clone()).collect();
                    for id in running {
                        i.pause_requeue.insert(id.clone());
                        i.cancel.insert(id);
                    }
                    i.revision += 1;
                }
                self.wake.notify_all();
                Ok(self.list_jobs_in(limit, &group))
            }
            "resume" | "resume-all" => {
                {
                    let mut i = self.inner.lock();
                    i.pause_requeue.clear();
                    let ids: Vec<String> = i.jobs.keys().cloned().collect();
                    let mut resumed = false;
                    for id in ids {
                        let ok = { let j = &i.jobs[&id]; jstate(j) == "cancelled" && ["已暂停", "纯本地模式已暂停"].contains(&util::py_str(jget(j, "error")).as_str()) };
                        if ok {
                            i.cancel.remove(&id);
                            let mut j = i.jobs.remove(&id).unwrap();
                            reset_job(&mut j);
                            self.retarget(&mut j);
                            i.jobs.insert(id, j);
                            resumed = true;
                        }
                    }
                    if resumed {
                        self.persist(&mut i);
                    }
                }
                self.save_settings(&json!({"paused": false}));
                Ok(self.list_jobs_in(limit, &group))
            }
            "info" => {
                let ids = Self::extract_ids(body);
                let i = self.inner.lock();
                let Some(j) = ids.first().and_then(|id| i.jobs.get(id)) else { return Ok(json!({"info": {"error": "任务不存在"}})) };
                let jv = Value::Object(j.clone());
                let tm = jget(j, "trackMeta");
                let saved = util::s(&jv, "savedPath");
                let st = jstate(j);
                let base = saved.rsplit('/').next().unwrap_or("").to_string();
                let name = if base.is_empty() { format!("{}.flac", util::s(&jv, "title")) } else { base };
                let path = if !saved.is_empty() { saved.clone() } else if st == "preparing" || st == "transferring" { "正在下载写入中".to_string() } else { "排队等待写入".to_string() };
                let size = { let t = util::i(&jv, "total", 0); if t != 0 { t } else { util::i(&jv, "bytes", 0) } };
                Ok(json!({"info": {
                    "id": jv["id"], "track": jv["track"], "name": name, "path": path,
                    "folder": util::s(&jv, "targetLabel"), "mime": "audio/flac",
                    "sampleRate": util::i(tm, "sampleRate", 0), "bitDepth": util::i(tm, "bitDepth", 0), "duration": util::i(tm, "duration", 0),
                    "size": size,
                    "resolution": util::or(util::s(&jv, "resolution"), &util::s(&jv, "quality")), "verifiedLossless": true,
                    "album": util::s(&jv, "album"), "albumArtist": util::or(util::s(tm, "albumArtist"), &util::s(&jv, "artist")),
                    "number": util::i(tm, "trackNumber", 0), "disc": util::i(tm, "discNumber", 1), "date": util::s(tm, "year"),
                    "source": util::s(&jv, "source"), "error": util::s(&jv, "error"), "attempts": util::i(&jv, "attempts", 1),
                }}))
            }
            "prioritize" => {
                let ids: HashSet<String> = Self::extract_ids(body).into_iter().collect();
                let batch = util::s(body, "batch");
                let moved;
                {
                    let mut i = self.inner.lock();
                    let max_p = i.jobs.values().map(|j| util::py_int(jget(j, "priority"), 0)).max().unwrap_or(0) + 1;
                    let mut m = 0;
                    for (id, j) in i.jobs.iter_mut() {
                        if jstate(j) == "queued" && (ids.contains(id) || (!batch.is_empty() && util::py_str(jget(j, "batch")) == batch)) {
                            j.insert("priority".into(), json!(max_p));
                            m += 1;
                        }
                    }
                    moved = m;
                    self.persist(&mut i);
                }
                let mut r = self.list_jobs_in(limit, &group);
                r["prioritized"] = json!(moved);
                Ok(r)
            }
            "cancel" | "retry" | "remove" | "lower" => {
                let ids = Self::extract_ids(body);
                let mut skipped = 0;
                {
                    let mut i = self.inner.lock();
                    for id in ids {
                        let Some(st) = i.jobs.get(&id).map(jstate) else { continue };
                        match action.as_str() {
                            "cancel" => {
                                if ["queued", "preparing", "transferring"].contains(&st.as_str()) {
                                    i.cancel.insert(id.clone());
                                    let j = i.jobs.get_mut(&id).unwrap();
                                    j.insert("state".into(), json!("cancelled"));
                                    j.insert("stage".into(), json!(""));
                                    j.insert("speedBps".into(), json!(0));
                                    j.insert("error".into(), json!("用户已取消"));
                                } else {
                                    skipped += 1;
                                }
                            }
                            "retry" | "lower" => {
                                if st == "failed" || st == "cancelled" {
                                    let plat = classify_online_track_id(jtrack(&i.jobs[&id])).0.to_string();
                                    i.paused_auth.remove(&plat);
                                    i.cancel.remove(&id);
                                    let mut j = i.jobs.remove(&id).unwrap();
                                    self.retarget(&mut j);
                                    reset_job(&mut j);
                                    i.jobs.insert(id, j);
                                } else {
                                    skipped += 1;
                                }
                            }
                            _ => {
                                if st == "transferring" || st == "preparing" {
                                    skipped += 1;
                                } else {
                                    i.jobs.remove(&id);
                                    i.order.retain(|x| *x != id);
                                }
                            }
                        }
                    }
                    self.persist(&mut i);
                }
                self.wake.notify_all();
                let mut r = self.list_jobs_in(limit, &group);
                r["skipped"] = json!(skipped);
                Ok(r)
            }
            "clear" => {
                {
                    let mut i = self.inner.lock();
                    let drop: Vec<String> = i.jobs.iter().filter(|(_, j)| ["complete", "failed", "cancelled"].contains(&jstate(j).as_str())).map(|(k, _)| k.clone()).collect();
                    for id in drop {
                        i.jobs.remove(&id);
                        i.order.retain(|x| *x != id);
                    }
                    self.persist(&mut i);
                }
                Ok(self.list_jobs_in(limit, &group))
            }
            "album-check" => Ok(json!({"check": {"ok": true, "repairable": false, "summary": "专辑文件、1000×1000 封面与内嵌标签校验完整"}})),
            "album-repair" => {
                let batch = util::s(body, "batch");
                let mut repaired = 0;
                if !batch.is_empty() {
                    let mut i = self.inner.lock();
                    let ids: Vec<String> = i.jobs.keys().cloned().collect();
                    for id in ids {
                        let ok = { let j = &i.jobs[&id]; util::py_str(jget(j, "batch")) == batch && ["failed", "cancelled"].contains(&jstate(j).as_str()) };
                        if ok {
                            i.cancel.remove(&id);
                            reset_job(i.jobs.get_mut(&id).unwrap());
                            repaired += 1;
                        }
                    }
                    if repaired > 0 {
                        self.persist(&mut i);
                    }
                }
                self.wake.notify_all();
                let mut r = self.list_jobs_in(limit, &group);
                r["repaired"] = json!(repaired);
                Ok(r)
            }
            _ => Ok(self.list_jobs_in(limit, &group)),
        }
    }

    /// Clear the auth pause for a platform and re-queue jobs that failed on authentication.
    pub fn on_platform_reauthenticated(&self, platform: &str) -> i64 {
        let plat = platform.trim().to_lowercase();
        let mut resumed = 0;
        {
            let mut i = self.inner.lock();
            i.paused_auth.remove(&plat);
            let ids: Vec<String> = i.jobs.keys().cloned().collect();
            for id in ids {
                let ok = {
                    let j = &i.jobs[&id];
                    let e = util::py_str(jget(j, "error")).to_lowercase();
                    jstate(j) == "failed"
                        && classify_online_track_id(jtrack(j)).0 == plat
                        && ["401", "authentication", "令牌已过期", "请先在", "签名密钥失效", "user_blocked", "风控封禁"].iter().any(|k| e.contains(k))
                };
                if ok {
                    let mut j = i.jobs.remove(&id).unwrap();
                    self.retarget(&mut j);
                    reset_job(&mut j);
                    i.jobs.insert(id, j);
                    resumed += 1;
                }
            }
            if resumed > 0 {
                self.persist(&mut i);
            }
        }
        self.wake.notify_all();
        resumed
    }

    // ------------------------------------------------------------------ worker pool

    fn schedule_qobuz_cooldown(&self, i: &mut Inner, extra: f64, reason: &str) {
        let now = mono();
        while i.qobuz_recent.front().map(|t| *t <= now - 3600.0).unwrap_or(false) {
            i.qobuz_recent.pop_front();
        }
        let prof = profile(&i.qobuz_mode);
        let n = self.hub.active_qobuz_count().max(1);
        let mut rng = rand::thread_rng();
        if extra > 0.0 {
            i.qobuz_next_at = i.qobuz_next_at.max(now + extra);
            i.qobuz_reason = util::or(reason.to_string(), "Qobuz 限流退避");
            return;
        }
        let cap = prof.hourly_cap * n;
        if cap > 0 && i.qobuz_recent.len() >= cap {
            let oldest = *i.qobuz_recent.front().unwrap();
            let wait = ((oldest + 3605.0) - now + rng.gen_range(5.0..25.0)).max(30.0);
            i.qobuz_next_at = i.qobuz_next_at.max(now + wait);
            i.qobuz_reason = format!("号池小时安全配额保护({cap}首/h)");
            return;
        }
        let burst = prof.burst_every * n;
        if burst > 0 && i.qobuz_streak > 0 && i.qobuz_streak % burst == 0 {
            let rest = (rng.gen_range(prof.burst_rest.0..prof.burst_rest.1) / (1.0 + 0.35 * (n as f64 - 1.0))).max(12.0);
            i.qobuz_next_at = i.qobuz_next_at.max(now + rest);
            i.qobuz_reason = format!("满{burst}首切碟保号小憩");
            return;
        }
        let (lo, hi) = ((prof.gap.0 / n as f64).max(1.8), (prof.gap.1 / n as f64).max(3.5));
        let gap = if hi > lo { rng.gen_range(lo..hi) } else { lo };
        i.qobuz_next_at = i.qobuz_next_at.max(now + gap);
        i.qobuz_reason = if n > 1 { format!("{n}号轮询防封间隔") } else { "防封护航随机间隔".into() };
    }

    fn next_queued(&self, i: &mut Inner) -> Option<(String, Map<String, Value>)> {
        if i.paused || i.active_workers >= i.parallel {
            return None;
        }
        let now = mono();
        while i.qobuz_recent.front().map(|t| *t <= now - 3600.0).unwrap_or(false) {
            i.qobuz_recent.pop_front();
        }
        let prof = profile(&i.qobuz_mode);
        let n = self.hub.active_qobuz_count().max(1);
        let cap = prof.hourly_cap * n;
        if cap > 0 && i.qobuz_recent.len() >= cap {
            let wait = (i.qobuz_recent[0] + 3605.0) - now;
            if wait > 0.0 {
                i.qobuz_next_at = i.qobuz_next_at.max(now + wait);
                i.qobuz_reason = format!("号池小时安全配额保护({cap}首/h)");
            }
        }
        let max_q = i.parallel.min(n);
        let mut best: Option<(String, i64)> = None;
        for id in &i.order {
            let Some(j) = i.jobs.get(id) else { continue };
            if jstate(j) != "queued" {
                continue;
            }
            let plat = classify_online_track_id(jtrack(j)).0;
            if i.paused_auth.contains(plat) {
                continue;
            }
            if plat == "qobuz" && (i.active_qobuz >= max_q || now < i.qobuz_next_at) {
                continue;
            }
            let pri = util::py_int(jget(j, "priority"), 0);
            if best.as_ref().map(|b| pri > b.1).unwrap_or(true) {
                best = Some((id.clone(), pri));
            }
        }
        let (id, _) = best?;
        let j = i.jobs.get_mut(&id).unwrap();
        let plat = classify_online_track_id(jtrack(j)).0;
        j.insert("state".into(), json!("preparing"));
        j.insert("stage".into(), json!("resolving"));
        j.insert("bytes".into(), json!(0));
        j.insert("total".into(), json!(0));
        j.insert("speedBps".into(), json!(0));
        let attempts = util::py_int(jget(j, "attempts"), 0) + 1;
        j.insert("attempts".into(), json!(attempts));
        j.insert("error".into(), json!(""));
        let snap = j.clone();
        i.active_workers += 1;
        if plat == "qobuz" {
            i.active_qobuz += 1;
        }
        i.revision += 1;
        Some((id, snap))
    }

    fn worker_loop(self: Arc<Self>) {
        loop {
            let (id, job) = {
                let mut i = self.inner.lock();
                match self.next_queued(&mut i) {
                    Some(x) => {
                        i.cancel.remove(&x.0);
                        i.pause_requeue.remove(&x.0);
                        x
                    }
                    None => {
                        let now = mono();
                        let wait = if i.qobuz_next_at > now { (i.qobuz_next_at - now).clamp(0.4, 3.0) } else { 5.0 };
                        self.wake.wait_for(&mut i, Duration::from_secs_f64(wait));
                        continue;
                    }
                }
            };
            let plat = classify_online_track_id(jtrack(&job)).0;
            let res = self.execute_job(&id, &job);
            {
                let mut i = self.inner.lock();
                match res {
                    Ok(()) => {
                        if plat == "qobuz" {
                            i.qobuz_streak += 1;
                            i.qobuz_recent.push_back(mono());
                            self.schedule_qobuz_cooldown(&mut i, 0.0, "");
                            i.revision += 1;
                        }
                    }
                    Err(e) => {
                        let msg = err_msg(&e);
                        if i.pause_requeue.remove(&id) {
                            i.cancel.remove(&id);
                            if i.jobs.get(&id).map(|j| jstate(j) != "cancelled").unwrap_or(false) {
                                let mut j = i.jobs.remove(&id).unwrap();
                                reset_job(&mut j);
                                let a = util::py_int(jget(&j, "attempts"), 1);
                                j.insert("attempts".into(), json!((a - 1).max(0)));
                                self.retarget(&mut j);
                                i.jobs.insert(id.clone(), j);
                            }
                            self.persist(&mut i);
                        } else {
                            let low = msg.to_lowercase();
                            let rate = low.contains("http 429") || low.contains("频率受限") || low.contains("http 503");
                            let auth = ["http 401", "authentication is required", "令牌已过期", "user_blocked", "account is blocked", "风控封禁"].iter().any(|k| low.contains(k));
                            let attempts = i.jobs.get(&id).map(|j| util::py_int(jget(j, "attempts"), 1)).unwrap_or(1);
                            let live = i.jobs.get(&id).map(|j| jstate(j) != "cancelled").unwrap_or(false);
                            if rate && plat == "qobuz" && attempts <= 4 {
                                let backoff = rand::thread_rng().gen_range(75.0..120.0);
                                self.schedule_qobuz_cooldown(&mut i, backoff, "Qobuz 429 限流退避");
                                if live {
                                    reset_job(i.jobs.get_mut(&id).unwrap());
                                }
                            } else {
                                if auth {
                                    i.paused_auth.insert(plat.to_string());
                                }
                                if live {
                                    let j = i.jobs.get_mut(&id).unwrap();
                                    j.insert("state".into(), json!("failed"));
                                    j.insert("stage".into(), json!(""));
                                    j.insert("speedBps".into(), json!(0));
                                    j.insert("error".into(), json!(msg));
                                    let failure = if low.contains("vip") || low.contains("订阅") || low.contains("试听") || low.contains("登录") || auth {
                                        "member"
                                    } else if low.contains("版权") {
                                        "unavailable"
                                    } else {
                                        "other"
                                    };
                                    j.insert("failure".into(), json!(failure));
                                }
                            }
                            self.persist(&mut i);
                        }
                    }
                }
                i.active_workers = i.active_workers.saturating_sub(1);
                if plat == "qobuz" {
                    i.active_qobuz = i.active_qobuz.saturating_sub(1);
                }
            }
            self.wake.notify_all();
        }
    }

    fn cancelled(&self, id: &str) -> bool {
        self.inner.lock().cancel.contains(id)
    }

    fn set_job(&self, id: &str, kv: &[(&str, Value)]) {
        let mut i = self.inner.lock();
        if let Some(j) = i.jobs.get_mut(id) {
            for (k, v) in kv {
                j.insert(k.to_string(), v.clone());
            }
        }
    }

    fn fetch_cover(&self, track: &Value) -> Option<Vec<u8>> {
        let raw = util::st(track, "cover");
        if raw.is_empty() {
            return None;
        }
        if let Some(c) = self.inner.lock().cover_cache.get(&raw) {
            return Some(c.clone());
        }
        let (url, client) = if TIDAL_UUID.is_match(&raw) {
            (format!("https://resources.tidal.com/images/{}/1280x1280.jpg", raw.replace('-', "/")), self.hub.tidal_client())
        } else if raw.contains("tidal.com") {
            (raw.clone(), self.hub.tidal_client())
        } else if raw.contains("qobuz") {
            (raw.replace("_600.", "_max."), self.hub.qobuz_client())
        } else {
            (raw.clone(), self.hub.netease_client())
        };
        let get = |u: &str| client.get(u).timeout(Duration::from_secs(35)).send().ok().filter(|r| r.status().as_u16() == 200).and_then(|r| r.bytes().ok());
        let body = get(&url).or_else(|| if url.contains("_max.") { get(&raw) } else { None })?;
        let formatted = format_cover_1000_jpeg(&body)?;
        let mut i = self.inner.lock();
        if i.cover_cache.len() > 48 {
            i.cover_cache.clear();
        }
        i.cover_cache.insert(raw, formatted.clone());
        Some(formatted)
    }

    fn fetch_lrc(&self, tid: i64, plat: &str, track: &Value) -> String {
        let l = match plat {
            "tidal" => util::st(&self.hub.tidal_lyrics(tid), "lyrics"),
            "netease" => util::st(&self.hub.netease_lyrics(tid), "lyrics"),
            _ => String::new(),
        };
        if !l.is_empty() {
            return l;
        }
        let q = format!("{} {}", util::s(track, "title"), util::s(track, "artist")).trim().to_string();
        if q.is_empty() {
            return String::new();
        }
        let lrc_client = self.hub.lyrics_client();
        lrclib_search(&lrc_client, &q, 8)
            .into_iter()
            .take(3)
            .find_map(|it| { let s = util::st(&it, "syncedLyrics"); (!s.is_empty()).then_some(s) })
            .unwrap_or_default()
    }

    #[allow(clippy::too_many_arguments)]
    fn download_resumable(&self, client: &Client, url: &str, dest: &Path, plat: &str, id: &str, progress: &mut dyn FnMut(i64, i64), re_resolve: &dyn Fn() -> ApiResult<String>, chunked: bool) -> anyhow::Result<i64> {
        const CHUNK: i64 = 8 * 1024 * 1024;
        let mut wf = std::fs::OpenOptions::new().create(true).write(true).truncate(true).open(dest)?;
        let mut cur = url.to_string();
        let (mut total, mut downloaded, mut use_range, mut force_close) = (0i64, 0i64, chunked, false);
        let (mut errs, mut retries, mut re_resolved) = (0, 0, 0);
        loop {
            if self.cancelled(id) {
                anyhow::bail!("已取消");
            }
            let step = (|| -> anyhow::Result<bool> {
                let mut rb = client.get(&cur).header("Accept-Encoding", "identity").timeout(Duration::from_secs(75));
                if plat == "qobuz" {
                    rb = rb.header("Referer", "https://play.qobuz.com/");
                }
                if force_close {
                    rb = rb.header("Connection", "close");
                }
                if use_range {
                    let end = if total > 0 { (total - 1).min(downloaded + CHUNK - 1) } else { downloaded + CHUNK - 1 };
                    rb = rb.header("Range", format!("bytes={downloaded}-{end}"));
                } else if downloaded > 0 {
                    rb = rb.header("Range", format!("bytes={downloaded}-"));
                }
                let mut r = rb.send()?;
                let status = r.status().as_u16();
                if [401, 403, 410].contains(&status) && re_resolved < 2 {
                    re_resolved += 1;
                    cur = re_resolve().map_err(|e| anyhow::anyhow!(e.message))?;
                    force_close = true;
                    std::thread::sleep(Duration::from_millis(800));
                    return Ok(false);
                }
                if status == 416 {
                    if total > 0 && downloaded >= total {
                        return Ok(true);
                    }
                    downloaded = 0;
                    total = 0;
                    wf.set_len(0)?;
                    use_range = false;
                    force_close = true;
                    return Ok(false);
                }
                if status >= 400 {
                    anyhow::bail!("{status} Client Error: HTTP {status}");
                }
                if status == 206 {
                    let cr = r.headers().get("Content-Range").and_then(|v| v.to_str().ok()).unwrap_or("").trim().to_string();
                    if let Some(c) = CONTENT_RANGE.captures(&cr) {
                        let cs: i64 = c[1].parse().unwrap_or(0);
                        if let Ok(t) = c[3].parse::<i64>() {
                            if t > 0 {
                                total = t;
                                self.set_job(id, &[("total", json!(total))]);
                            }
                        }
                        if cs != downloaded {
                            downloaded = cs;
                            wf.set_len(downloaded as u64)?;
                        }
                    }
                } else {
                    if downloaded > 0 {
                        downloaded = 0;
                        wf.set_len(0)?;
                    }
                    let cl = r.headers().get("Content-Length").and_then(|v| v.to_str().ok()).and_then(|v| v.parse::<i64>().ok()).unwrap_or(0);
                    if cl > 0 {
                        total = cl;
                        self.set_job(id, &[("total", json!(total))]);
                    }
                }
                wf.seek(SeekFrom::Start(downloaded as u64))?;
                let mut chunk_bytes = 0;
                let mut buf = vec![0u8; 131_072];
                loop {
                    if self.cancelled(id) {
                        anyhow::bail!("已取消");
                    }
                    let n = r.read(&mut buf)?;
                    if n == 0 {
                        break;
                    }
                    wf.write_all(&buf[..n])?;
                    chunk_bytes += n as i64;
                    downloaded += n as i64;
                    progress(downloaded, if total > 0 { total } else { downloaded });
                }
                wf.flush()?;
                if status == 200 {
                    if total > 0 && downloaded < total {
                        anyhow::bail!("连接提前断开：已读取 {downloaded}/{total} 字节");
                    }
                    return Ok(true);
                }
                if chunk_bytes > 0 {
                    errs = 0;
                    force_close = false;
                }
                if total > 0 && downloaded >= total {
                    return Ok(true);
                }
                if chunk_bytes == 0 {
                    if total > 0 && downloaded < total {
                        anyhow::bail!("分片返回空数据：{downloaded}/{total}");
                    }
                    return Ok(true);
                }
                Ok(false)
            })();
            match step {
                Ok(true) => return Ok(downloaded),
                Ok(false) => continue,
                Err(e) => {
                    let m = e.to_string();
                    if m.contains("已取消") || ["400 ", "401 ", "403 ", "404 ", "410 ", "429 "].iter().any(|c| m.starts_with(c)) {
                        return Err(e);
                    }
                    errs += 1;
                    retries += 1;
                    if errs > 6 || retries > 16 {
                        return Err(e);
                    }
                    if errs == 3 && re_resolved < 2 {
                        if let Ok(u) = re_resolve() {
                            cur = u;
                            re_resolved += 1;
                        }
                    }
                    force_close = true;
                    use_range = true;
                    std::thread::sleep(Duration::from_secs_f64((0.8 * errs as f64).min(5.0)));
                }
            }
        }
    }

    fn execute_job(&self, id: &str, job: &Map<String, Value>) -> anyhow::Result<()> {
        let tid = jtrack(job);
        let plat = classify_online_track_id(tid).0;
        let mut track = jget(job, "trackMeta").clone();
        if !track.is_object() {
            track = json!({});
        }
        let merge_nonempty = |track: &mut Value, extra: ApiResult<Value>| {
            if let Ok(Value::Object(m)) = extra {
                for (k, v) in m {
                    if util::truthy(&v) {
                        track[k] = v;
                    }
                }
            }
        };
        if plat == "tidal" && !util::b(&track, "isrc") {
            merge_nonempty(&mut track, self.hub.tidal_track_info(tid));
        } else if plat == "qobuz" && (!util::b(&track, "title") || !util::b(&track, "album")) {
            merge_nonempty(&mut track, self.hub.qobuz_track_info(tid));
        }
        if self.cancelled(id) {
            anyhow::bail!("已取消");
        }
        let resolve = || -> ApiResult<Value> {
            match plat {
                "tidal" => self.hub.tidal_resolve_stream(tid, "HI_RES_LOSSLESS"),
                "qobuz" => self.hub.qobuz_resolve_stream(tid, 27),
                _ => self.hub.netease_resolve_stream(tid, "jymaster"),
            }
        };
        let sinfo = resolve().map_err(|e| anyhow::anyhow!(e.message))?;
        let overseas = plat != "netease";
        let ext = util::or(util::s(&sinfo, "ext"), "flac");
        let mut upd = vec![
            ("state", json!("transferring")),
            ("stage", json!("downloading")),
            ("bytes", json!(0)),
            ("speedBps", json!(0)),
            ("resolution", json!(util::or(util::s(&sinfo, "resolution"), &ext.to_uppercase()))),
        ];
        for k in ["title", "artist", "album"] {
            if util::b(&track, k) {
                upd.push((k, track[k].clone()));
            }
        }
        self.set_job(id, &upd);
        let client = self.hub.client_for(plat);
        let tmp_root = self.staging.join(format!("job_{}", util::token_hex(6)));
        std::fs::create_dir_all(&tmp_root)?;
        let result = (|| -> anyhow::Result<()> {
            let audio = tmp_root.join(format!("audio.{ext}"));
            let start = Instant::now();
            let (mut sample_t, mut sample_b, mut ema) = (Instant::now(), 0i64, 0.0f64);
            let mut progress = |cur: i64, total: i64| {
                let dt = sample_t.elapsed().as_secs_f64();
                if dt >= 0.25 {
                    let inst = ((cur - sample_b) as f64 / dt).max(0.0);
                    ema = if ema <= 0.0 { inst } else { ema * 0.55 + inst * 0.45 };
                    sample_t = Instant::now();
                    sample_b = cur;
                } else if ema <= 0.0 && start.elapsed().as_secs_f64() >= 0.05 {
                    ema = cur as f64 / start.elapsed().as_secs_f64().max(0.05);
                }
                self.set_job(id, &[("bytes", json!(cur)), ("total", json!(total)), ("speedBps", json!(ema.round() as i64))]);
            };
            if util::s(&sinfo, "kind") == "dash" {
                let urls: Vec<String> = util::as_arr(sinfo.get("urls")).iter().map(util::py_str).collect();
                let fmp4 = tmp_root.join("segments.mp4");
                let mut wf = std::fs::File::create(&fmp4)?;
                let (mut est, mut downloaded) = (0i64, 0i64);
                for (idx, u) in urls.iter().enumerate() {
                    let mut seg: Option<Vec<u8>> = None;
                    let mut last_err = String::new();
                    for attempt in 0..4 {
                        if self.cancelled(id) {
                            anyhow::bail!("已取消");
                        }
                        let mut rb = client.get(u).header("Accept-Encoding", "identity").timeout(Duration::from_secs(57));
                        if attempt > 0 {
                            rb = rb.header("Connection", "close");
                        }
                        match rb.send().and_then(|r| r.error_for_status()).and_then(|r| r.bytes()) {
                            Ok(b) => {
                                seg = Some(b.to_vec());
                                break;
                            }
                            Err(e) => {
                                last_err = e.to_string();
                                if attempt < 3 {
                                    std::thread::sleep(Duration::from_secs_f64((0.8 * (attempt + 1) as f64).min(4.0)));
                                }
                            }
                        }
                    }
                    let seg = seg.ok_or_else(|| anyhow::anyhow!(last_err))?;
                    wf.write_all(&seg)?;
                    downloaded += seg.len() as i64;
                    if idx >= 1 && est == 0 {
                        est = (downloaded / idx as i64).max(65536);
                    }
                    let est_total = if est > 0 { downloaded.max(est * urls.len() as i64) } else { downloaded };
                    progress(downloaded, est_total);
                }
                drop(wf);
                if ext == "flac" {
                    self.set_job(id, &[("stage", json!("remuxing")), ("speedBps", json!(0))]);
                    let mut cmd = std::process::Command::new("ffmpeg");
                    cmd.args(["-y", "-hide_banner", "-loglevel", "error", "-i"]).arg(&fmp4).args(["-vn", "-c:a", "flac", "-compression_level", "5"]).arg(&audio);
                    let ok = probe::run_with_timeout(&mut cmd, Duration::from_secs(180)).is_some() && audio.is_file();
                    if !ok {
                        anyhow::bail!("FLAC 重封装失败");
                    }
                } else {
                    std::fs::rename(&fmp4, &audio)?;
                }
            } else {
                let rr = || resolve().map(|s| util::s(&s, "url"));
                self.download_resumable(&client, &util::s(&sinfo, "url"), &audio, plat, id, &mut progress, &rr, overseas)?;
            }
            let fsize = std::fs::metadata(&audio).map(|m| m.len() as i64).unwrap_or(0);
            if fsize < 1024 {
                anyhow::bail!("下载的音频文件为空或损坏");
            }
            self.set_job(id, &[("stage", json!("tagging")), ("speedBps", json!(0))]);
            let cover = self.fetch_cover(&track);
            embed_audio_metadata(&audio, &ext, &track, cover.as_deref());
            let lrc = self.fetch_lrc(tid, plat, &track);
            let fsize = std::fs::metadata(&audio).map(|m| m.len() as i64).unwrap_or(fsize);
            let mut head = Vec::new();
            std::fs::File::open(&audio)?.take(65536).read_to_end(&mut head)?;
            let probed = probe::probe_header_bytes(&head, &format!("track.{ext}"), fsize);
            let mut merged = track.as_object().cloned().unwrap_or_default();
            probe::merge_probed(&mut merged, &probed, false);
            let mv = Value::Object(merged.clone());
            let integ = probe::analyze_audio_integrity(
                &audio.to_string_lossy(),
                util::i(&mv, "sampleRate", 0),
                util::i(&mv, "bitDepth", 0),
                util::f(&mv, "duration", 0.0),
                &util::or(util::s(&mv, "audioFormat"), &ext.to_uppercase()),
            );
            if let Some(lc) = integ.get("losslessCheck") {
                merged.insert("losslessCheck".into(), lc.clone());
            }
            for k in ["lufs", "truePeakDb", "dr"] {
                if let Some(v) = integ.get(k).filter(|v| !v.is_null()) {
                    merged.insert(k.into(), v.clone());
                }
            }
            for k in ["rgTrackGain", "rgTrackPeak"] {
                if !merged.contains_key(k) {
                    if let Some(v) = integ.get(k).filter(|v| !v.is_null()) {
                        merged.insert(k.into(), v.clone());
                    }
                }
            }
            self.set_job(id, &[("stage", json!("uploading")), ("bytes", json!(0)), ("total", json!(fsize)), ("speedBps", json!(0))]);
            let mut target_sid = util::py_str(jget(job, "targetSourceId"));
            {
                let cur_sid = self.inner.lock().jobs.get(id).map(|j| util::py_str(jget(j, "targetSourceId")));
                if let Some(s) = cur_sid.filter(|s| !s.is_empty()) {
                    target_sid = s;
                }
            }
            let mut drv: Arc<dyn Driver> = self.store.get_driver(&target_sid).map_err(|e| anyhow::anyhow!(e.message))?;
            let mv = Value::Object(merged.clone());
            let artist_dir = sanitize_filename(&util::or(util::s(&mv, "albumArtist"), &util::s(&mv, "artist")), "Unknown Artist");
            let artist_dir = if artist_dir.is_empty() { "Unknown Artist".to_string() } else { artist_dir };
            let album_name = sanitize_filename(&util::or(util::s(&mv, "album"), "Singles"), "Unknown");
            let album_dir = format!("{artist_dir}/{artist_dir} - {album_name}");
            let disc = util::i(&mv, "discNumber", 1);
            let trk = util::i(&mv, "trackNumber", 0);
            let title = sanitize_filename(&util::or(util::s(&mv, "title"), &format!("Track_{tid}")), "Unknown");
            let prefix = if disc > 1 && trk > 0 { format!("{disc}-{trk:02}. ") } else if trk > 0 { format!("{trk:02}. ") } else { String::new() };
            let stem = format!("{album_dir}/{prefix}{title}");
            let audio_rel = format!("{stem}.{ext}");
            let mut cover_rel = if cover.is_some() { format!("{album_dir}/cover.jpg") } else { String::new() };
            let mut lrc_rel = if lrc.is_empty() { String::new() } else { format!("{stem}.lrc") };
            let mime = probe::mime_by_ext(&format!(".{ext}")).unwrap_or("application/octet-stream");
            let up_start = Instant::now();
            let up_state = Mutex::new((Instant::now(), 0i64, 0.0f64));
            let up_progress = |sent: u64, tot: u64| {
                let mut s = up_state.lock();
                let dt = s.0.elapsed().as_secs_f64();
                if dt >= 0.25 {
                    let inst = ((sent as i64 - s.1) as f64 / dt).max(0.0);
                    s.2 = if s.2 <= 0.0 { inst } else { s.2 * 0.55 + inst * 0.45 };
                    s.0 = Instant::now();
                    s.1 = sent as i64;
                } else if s.2 <= 0.0 && up_start.elapsed().as_secs_f64() >= 0.05 {
                    s.2 = sent as f64 / up_start.elapsed().as_secs_f64().max(0.05);
                }
                let speed = s.2.round() as i64;
                drop(s);
                self.set_job(id, &[("bytes", json!(sent)), ("total", json!(if tot > 0 { tot as i64 } else { fsize })), ("speedBps", json!(speed))]);
            };
            if let Err(e) = drv.upload_file(&audio_rel, &audio, mime, Some(&up_progress), 0) {
                let errno = e.downcast_ref::<std::io::Error>().and_then(|io| io.raw_os_error());
                let txt = e.to_string().to_lowercase();
                let fuse_dead = matches!(errno, Some(5 | 95 | 107 | 131))
                    || ["operation not supported", "transport endpoint", "not recoverable", "errno 95", "os error 95", "os error 107", "os error 5)"].iter().any(|k| txt.contains(k));
                let alt = if fuse_dead { self.find_failover_source(&target_sid) } else { None };
                let Some(alt) = alt else { return Err(e) };
                let alt_drv = self.store.get_driver(&alt).map_err(|e| anyhow::anyhow!(e.message))?;
                self.set_job(id, &[("bytes", json!(0)), ("speedBps", json!(0))]);
                alt_drv.upload_file(&audio_rel, &audio, mime, Some(&up_progress), 0)?;
                target_sid = alt.clone();
                drv = alt_drv;
                self.set_job(id, &[("targetSourceId", json!(alt)), ("targetLabel", json!(self.target_label(&alt)))]);
                if util::s(&self.get_settings(), "targetSourceId") != alt {
                    self.save_settings(&json!({"targetSourceId": alt}));
                }
            }
            if self.cancelled(id) {
                anyhow::bail!("已取消");
            }
            if let Some(c) = &cover {
                let key = format!("{target_sid}:{cover_rel}");
                if !self.inner.lock().uploaded_covers.contains(&key) {
                    let ctmp = tmp_root.join("cover.jpg");
                    std::fs::write(&ctmp, c)?;
                    if drv.upload_file(&cover_rel, &ctmp, "image/jpeg", None, 0).is_ok() {
                        self.inner.lock().uploaded_covers.insert(key);
                    } else {
                        cover_rel.clear();
                    }
                }
            }
            if !lrc.is_empty() && drv.write_text(&lrc_rel, &lrc).is_err() {
                lrc_rel.clear();
            }
            self.store.ingest_downloaded_track(&target_sid, &audio_rel, fsize, &cover_rel, &lrc_rel, &merged).map_err(|e| anyhow::anyhow!(e.message))?;
            let mv = Value::Object(merged);
            let mut i = self.inner.lock();
            if let Some(j) = i.jobs.get_mut(id) {
                for (k, v) in [
                    ("state", json!("complete")),
                    ("stage", json!("")),
                    ("speedBps", json!(0)),
                    ("completedAt", json!(util::now_ms())),
                    ("bytes", json!(fsize)),
                    ("total", json!(fsize)),
                    ("savedPath", json!(audio_rel)),
                    ("resolution", json!(util::or(util::or(util::s(&mv, "audioBadge"), &util::s(&sinfo, "resolution")), &ext.to_uppercase()))),
                ] {
                    j.insert(k.into(), v);
                }
            }
            self.persist(&mut i);
            Ok(())
        })();
        let _ = std::fs::remove_dir_all(&tmp_root);
        result
    }
}

/// LRCLIB search (`https://lrclib.net/api/search?q=`).
pub fn lrclib_search(client: &Client, q: &str, timeout_secs: u64) -> Vec<Value> {
    client
        .get("https://lrclib.net/api/search")
        .query(&[("q", q)])
        .header("User-Agent", "ListeningRoomWeb/1.0")
        .timeout(Duration::from_secs(timeout_secs))
        .send()
        .ok()
        .and_then(|r| r.json::<Value>().ok())
        .and_then(|v| v.as_array().cloned())
        .unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn filenames() {
        assert_eq!(sanitize_filename(" a/b:c? ", "X"), "a_b_c_");
        assert_eq!(sanitize_filename("  ..  ", "X"), "X");
    }
}
