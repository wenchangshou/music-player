//! Audio delivery: read-ahead disk cache with LRU pruning, HTTP 206 range serving, tailing an
//! in-progress cache download, WebDAV 302 direct-CDN redirects, live FFmpeg transcodes
//! (48 kHz FLAC "q0", AAC 320k/128k, DSD/APE → FLAC remux) and online TIDAL/Qobuz/NetEase
//! streams (direct URL or DASH segments). Port of `AudioStreamCache` and the stream handlers.

use crate::probe;
use crate::reply::{Body, BodyTx, Reply};
use crate::sources::{Driver, Store, TrackRecord};
use crate::streaming::{classify_online_track_id, StreamingHub};
use crate::text::rx;
use crate::util;
use parking_lot::{Condvar, Mutex};
use regex::Regex;
use reqwest::blocking::Client;
use serde_json::Value;
use std::collections::{HashMap, HashSet};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, LazyLock};
use std::time::{Duration, Instant};

/// `_parse_http_byte_range` → (status, start, end).
pub fn parse_byte_range(range: Option<&str>, total: i64) -> (u16, i64, i64) {
    if total <= 0 {
        return (200, 0, -1);
    }
    let Some(r) = range.filter(|r| r.starts_with("bytes=")) else { return (200, 0, total - 1) };
    let spec = r[6..].split(',').next().unwrap_or("").trim();
    let Some((left, right)) = spec.split_once('-') else { return (416, 0, -1) };
    let parsed = (|| -> Option<(i64, i64)> {
        if left.is_empty() {
            let suffix: i64 = right.trim().parse().ok()?;
            if suffix <= 0 {
                return None;
            }
            Some(((total - suffix).max(0), total - 1))
        } else {
            let s: i64 = left.trim().parse().ok()?;
            let e: i64 = if right.trim().is_empty() { total - 1 } else { right.trim().parse().ok()? };
            Some((s, e.min(total - 1)))
        }
    })();
    match parsed {
        Some((s, e)) if s >= 0 && s < total && s <= e => (206, s, e),
        _ => (416, 0, -1),
    }
}

#[derive(Default)]
pub struct JobState {
    pub total_size: i64,
    pub written: i64,
    pub headers_ready: bool,
    pub completed: bool,
    pub finished: bool,
    pub error: String,
}

pub struct RawJob {
    pub part_path: PathBuf,
    pub final_path: PathBuf,
    pub state: Mutex<JobState>,
    pub cv: Condvar,
}

impl RawJob {
    fn update(&self, f: impl FnOnce(&mut JobState)) {
        let mut s = self.state.lock();
        f(&mut s);
        self.cv.notify_all();
    }

    /// Wait until `pred` holds or `secs` elapse.
    pub fn wait_for(&self, secs: f64, pred: impl Fn(&JobState) -> bool) {
        let deadline = Instant::now() + Duration::from_secs_f64(secs);
        let mut s = self.state.lock();
        while !pred(&s) {
            if self.cv.wait_until(&mut s, deadline).timed_out() {
                break;
            }
        }
    }
}

pub struct AudioCache {
    store: Arc<Store>,
    pub max_bytes: u64,
    pub cache_dir: PathBuf,
    jobs: Mutex<HashMap<String, Arc<RawJob>>>,
    warm_inflight: Mutex<HashSet<i64>>,
    analyze_inflight: Mutex<HashSet<i64>>,
    pruning: AtomicBool,
}

pub enum Cached {
    Ready(PathBuf),
    Job(Arc<RawJob>),
}

struct StreamGuard<'a>(&'a Store);
impl<'a> StreamGuard<'a> {
    fn new(s: &'a Store) -> Self {
        s.active_streams.fetch_add(1, Ordering::SeqCst);
        Self(s)
    }
}
impl Drop for StreamGuard<'_> {
    fn drop(&mut self) {
        let v = self.0.active_streams.fetch_sub(1, Ordering::SeqCst);
        if v <= 0 {
            self.0.active_streams.store(0, Ordering::SeqCst);
        }
    }
}

static CONTENT_RANGE: LazyLock<Regex> = LazyLock::new(|| rx(r"(?i)bytes\s+(\d+)-(\d+)/(\d+|\*)"));

fn nonempty_file(p: &Path) -> bool {
    std::fs::metadata(p).map(|m| m.is_file() && m.len() > 0).unwrap_or(false)
}

impl AudioCache {
    pub fn new(store: Arc<Store>, max_bytes: u64) -> Arc<Self> {
        let dir = store.data_dir.join("audio_cache");
        let _ = std::fs::create_dir_all(&dir);
        if let Ok(rd) = std::fs::read_dir(&dir) {
            for e in rd.flatten() {
                let n = e.file_name().to_string_lossy().into_owned();
                if n.ends_with(".part") || n.ends_with(".tmp") {
                    let _ = std::fs::remove_file(e.path());
                }
            }
        }
        Arc::new(Self {
            store,
            max_bytes,
            cache_dir: dir,
            jobs: Mutex::new(HashMap::new()),
            warm_inflight: Mutex::new(HashSet::new()),
            analyze_inflight: Mutex::new(HashSet::new()),
            pruning: AtomicBool::new(false),
        })
    }

    /// Trigger a single-pass background FFmpeg analysis (real waveform + DR dynamic range)
    /// once a track has been cached to local disk.
    pub fn spawn_post_cache_analysis(self: &Arc<Self>, tid: i64, path: PathBuf) {
        if tid == 0 || !nonempty_file(&path) {
            return;
        }
        let need_wf = self.store.get_waveform(tid).is_none();
        let need_dr = if tid < 0 {
            self.store
                .get_track_record(tid)
                .map(|r| r.meta.get("dr").map(|v| v.is_null()).unwrap_or(true))
                .unwrap_or(false)
        } else {
            false
        };
        if !need_wf && !need_dr {
            return;
        }
        {
            let mut inf = self.analyze_inflight.lock();
            if inf.len() >= 2 || !inf.insert(tid) {
                return;
            }
        }
        let me = self.clone();
        std::thread::Builder::new()
            .name(format!("analyze-{tid}"))
            .spawn(move || {
                if let Some((peaks, dr)) = probe::analyze_waveform_and_dr(&path.to_string_lossy(), 160) {
                    if !peaks.is_empty() {
                        me.store.save_waveform(tid, &peaks);
                    }
                    if let Some(d) = dr {
                        me.store.save_track_dr(tid, d);
                    }
                }
                me.analyze_inflight.lock().remove(&tid);
            })
            .ok();
    }

    /// Gently pre-buffer the next track in queue into `audio_cache` when the source is healthy
    /// and NOT rate-limited / cooling down, enabling instant gapless transitions on WebDAV/115.
    pub fn prefetch_track_gentle(self: &Arc<Self>, tid: i64) {
        if tid >= 0 {
            return;
        }
        let Some(rec) = self.store.get_track_record(tid) else { return };
        if rec.source_kind == "local" {
            if let Ok(drv) = self.store.get_driver(&rec.source_id) {
                if let Some(p) = drv.local_path(&rec.rel_path) {
                    self.spawn_post_cache_analysis(tid, p);
                }
            }
            return;
        }
        if self.store.is_source_cooling_down(&rec.source_id).is_some() {
            return;
        }
        let ext = probe::ext_of(&rec.file_name);
        if nonempty_file(&self.raw_cache_path(tid, &ext)) {
            self.spawn_post_cache_analysis(tid, self.raw_cache_path(tid, &ext));
            return;
        }
        {
            let mut inf = self.warm_inflight.lock();
            if !inf.is_empty() || !inf.insert(tid) {
                return;
            }
        }
        let me = self.clone();
        std::thread::Builder::new()
            .name(format!("prefetch-{tid}"))
            .spawn(move || {
                // Wait briefly so the currently playing track finishes its initial burst first.
                std::thread::sleep(Duration::from_secs(4));
                if me.store.is_source_cooling_down(&rec.source_id).is_none() {
                    let _ = me.ensure_raw_download(tid, &rec);
                }
                me.warm_inflight.lock().remove(&tid);
            })
            .ok();
    }

    pub fn raw_cache_path(&self, tid: i64, ext: &str) -> PathBuf {
        self.cache_dir.join(format!("raw_{tid}{ext}"))
    }

    pub fn transcoded_cache_path(&self, tid: i64, tier: &str, ext: &str) -> PathBuf {
        self.cache_dir.join(format!("{tier}_{tid}{ext}"))
    }

    pub fn is_hi_res_or_heavy(rec: &TrackRecord, ext: &str) -> bool {
        if probe::TRANSCODE_FLAC_EXTENSIONS.contains(&ext) {
            return true;
        }
        let m = Value::Object(rec.meta.clone());
        let (sr, bd, dur, size) = (util::i(&m, "sampleRate", 0), util::i(&m, "bitDepth", 0), util::i(&m, "duration", 0), rec.file_size);
        sr > 48000 || (sr == 0 && bd > 16) || (dur > 0 && size > 0 && (size as f64 * 8.0 / dur as f64) > 1_650_000.0) || (dur == 0 && size > 52 * 1024 * 1024)
    }

    pub fn active_jobs(&self) -> usize {
        self.jobs.lock().len()
    }

    fn begin_job_at(&self, key: String, final_path: PathBuf, known: i64) -> Result<PathBuf, (Arc<RawJob>, bool)> {
        let mut jobs = self.jobs.lock();
        if nonempty_file(&final_path) {
            return Ok(final_path);
        }
        if let Some(j) = jobs.get(&key) {
            return Err((j.clone(), false));
        }
        let mut part_name = final_path.as_os_str().to_os_string();
        part_name.push(".part");
        let job = Arc::new(RawJob {
            part_path: PathBuf::from(part_name),
            final_path,
            state: Mutex::new(JobState { total_size: known.max(0), ..Default::default() }),
            cv: Condvar::new(),
        });
        jobs.insert(key, job.clone());
        Err((job, true))
    }

    fn begin_job(&self, tid: i64, ext: &str, known: i64) -> Result<PathBuf, (Arc<RawJob>, bool)> {
        self.begin_job_at(format!("raw_{tid}"), self.raw_cache_path(tid, ext), known)
    }

    fn end_job_key(&self, key: &str, job: &RawJob) {
        self.jobs.lock().remove(key);
        job.update(|s| s.finished = true);
    }

    fn end_job(&self, tid: i64, job: &RawJob) {
        self.end_job_key(&format!("raw_{tid}"), job);
    }

    /// Download a library track into the read-ahead cache in the background.
    pub fn ensure_raw_download(self: &Arc<Self>, tid: i64, rec: &TrackRecord) -> Cached {
        let ext = probe::ext_of(&rec.file_name);
        let job = match self.begin_job(tid, &ext, rec.file_size) {
            Ok(p) => return Cached::Ready(p),
            Err((j, false)) => return Cached::Job(j),
            Err((j, true)) => j,
        };
        let me = self.clone();
        let rec = rec.clone();
        let j2 = job.clone();
        std::thread::Builder::new()
            .name(format!("audio-cache-{tid}"))
            .spawn(move || {
                let job = j2;
                let res = (|| -> anyhow::Result<()> {
                    let drv = me.store.get_driver(&rec.source_id).map_err(|e| anyhow::anyhow!(e.message))?;
                    let _g = StreamGuard::new(&me.store);
                    let sr = drv.open_stream(&rec.rel_path, None, rec.file_size)?;
                    if sr.status != 200 && sr.status != 206 {
                        let msg = format!("上游返回 HTTP {}", sr.status);
                        me.store.record_source_failure(&rec.source_id, &msg, rec.source_kind == "webdav" || rec.rate_limited);
                        anyhow::bail!(msg);
                    }
                    me.store.record_source_ok(&rec.source_id);
                    let clen = header_of(&sr.headers, "Content-Length").and_then(|v| v.parse::<i64>().ok()).unwrap_or(rec.file_size);
                    job.update(|s| {
                        if clen > 0 {
                            s.total_size = clen;
                        }
                        s.headers_ready = true;
                    });
                    let mut wf = std::fs::File::create(&job.part_path)?;
                    let mut body = sr.body;
                    let mut head: Vec<u8> = Vec::new();
                    let mut enriched = rec.tags_enriched != 0;
                    let mut buf = vec![0u8; 262_144];
                    loop {
                        let n = body.read(&mut buf)?;
                        if n == 0 {
                            break;
                        }
                        wf.write_all(&buf[..n])?;
                        wf.flush()?;
                        if !enriched && head.len() < 65536 {
                            let need = 65536 - head.len();
                            head.extend_from_slice(&buf[..n.min(need)]);
                            if head.len() >= 65536 {
                                enriched = true;
                                let (st, snap) = (me.store.clone(), head.clone());
                                std::thread::spawn(move || st.enrich_from_header_bytes(tid, &snap));
                            }
                        }
                        job.update(|s| s.written += n as i64);
                    }
                    if !enriched && head.len() >= 64 {
                        let (st, snap) = (me.store.clone(), head.clone());
                        std::thread::spawn(move || st.enrich_from_header_bytes(tid, &snap));
                    }
                    let (written, total) = {
                        let s = job.state.lock();
                        (s.written, s.total_size)
                    };
                    if written > 0 && (total == 0 || written >= total) {
                        std::fs::rename(&job.part_path, &job.final_path)?;
                        job.update(|s| {
                            s.total_size = s.written;
                            s.completed = true;
                        });
                        me.spawn_post_cache_analysis(tid, job.final_path.clone());
                        me.prune_lru_async();
                    } else {
                        let _ = std::fs::remove_file(&job.part_path);
                    }
                    Ok(())
                })();
                if let Err(e) = res {
                    let emsg = e.to_string();
                    me.store.record_source_failure(&rec.source_id, &emsg, rec.source_kind == "webdav" || rec.rate_limited);
                    job.update(|s| {
                        s.error = emsg;
                        s.headers_ready = true;
                    });
                    let _ = std::fs::remove_file(&job.part_path);
                }
                me.end_job(tid, &job);
            })
            .ok();
        Cached::Job(job)
    }

    /// Download an online stream URL into the cache with resumable 8 MB range chunks.
    pub fn ensure_url_download(self: &Arc<Self>, tid: i64, url: &str, ext: &str, client: Client) -> Cached {
        self.ensure_url_download_to(format!("raw_{tid}"), self.raw_cache_path(tid, ext), url, client)
    }

    /// Download an online stream URL to a specific cache path/key with resumable 8 MB range chunks.
    pub fn ensure_url_download_to(self: &Arc<Self>, job_key: String, final_path: PathBuf, url: &str, client: Client) -> Cached {
        let job = match self.begin_job_at(job_key.clone(), final_path, 0) {
            Ok(p) => return Cached::Ready(p),
            Err((j, false)) => return Cached::Job(j),
            Err((j, true)) => j,
        };
        let me = self.clone();
        let url = url.to_string();
        let j2 = job.clone();
        let tname = format!("online-cache-{job_key}");
        std::thread::Builder::new()
            .name(tname)
            .spawn(move || {
                let job = j2;
                let res = download_url_resumable(&client, &url, &job);
                match res {
                    Ok(downloaded) => {
                        let total = job.state.lock().total_size;
                        if downloaded > 0 && (total == 0 || downloaded >= total) && std::fs::rename(&job.part_path, &job.final_path).is_ok() {
                            job.update(|s| {
                                s.written = downloaded;
                                s.total_size = downloaded;
                                s.completed = true;
                            });
                            me.prune_lru_async();
                        } else {
                            let _ = std::fs::remove_file(&job.part_path);
                        }
                    }
                    Err(e) => {
                        job.update(|s| {
                            s.error = e.to_string();
                            s.headers_ready = true;
                        });
                        let _ = std::fs::remove_file(&job.part_path);
                    }
                }
                me.end_job_key(&job_key, &job);
            })
            .ok();
        Cached::Job(job)
    }

    /// Pre-fetch (and for q0, pre-transcode) the next queued track while the pipe is idle.
    /// WebDAV tracks served by direct 302 only need their CDN link resolved; that is done at
    /// once (not after the pipe goes idle) with the player's own User-Agent / scheme, because
    /// the redirect cache is keyed by both and some drives bind the signed link to the UA.
    pub fn warm_track_async(self: &Arc<Self>, tid: i64, quality: i64, client_ua: String, https: bool) -> bool {
        if !self.warm_inflight.lock().insert(tid) {
            return false;
        }
        let me = self.clone();
        std::thread::Builder::new()
            .name(format!("warm-next-{tid}"))
            .spawn(move || {
                let _ = (|| -> Option<()> {
                    if let Some(rec) = me.store.get_track_record(tid) {
                        let ext = probe::ext_of(&rec.file_name);
                        if rec.source_kind == "webdav"
                            && !probe::TRANSCODE_FLAC_EXTENSIONS.contains(&ext.as_str())
                            && (quality == 3 || (quality == 0 && !Self::is_hi_res_or_heavy(&rec, &ext)))
                        {
                            let drv = me.store.get_driver(&rec.source_id).ok()?;
                            if drv.resolve_direct_redirect(&rec.rel_path, &client_ua, https).is_some() {
                                if rec.tags_enriched == 0 {
                                    me.store.trigger_enrich_tracks(&[tid]);
                                }
                                return Some(());
                            }
                        }
                    }
                    for _ in 0..90 {
                        if me.store.active_streams.load(Ordering::SeqCst) == 0 {
                            break;
                        }
                        std::thread::sleep(Duration::from_millis(800));
                    }
                    if me.store.active_streams.load(Ordering::SeqCst) > 0 {
                        return None;
                    }
                    let rec = me.store.get_track_record(tid)?;
                    let ext = probe::ext_of(&rec.file_name);
                    let drv = me.store.get_driver(&rec.source_id).ok()?;
                    let raw_file: Option<PathBuf> = if rec.source_kind == "local" {
                        drv.local_path(&rec.rel_path)
                    } else {
                        match me.ensure_raw_download(tid, &rec) {
                            Cached::Ready(p) => Some(p),
                            Cached::Job(j) => {
                                j.wait_for(180.0, |s| s.finished);
                                (j.state.lock().completed && j.final_path.is_file()).then(|| j.final_path.clone())
                            }
                        }
                    };
                    let raw = raw_file.filter(|p| p.is_file())?;
                    if quality == 0 && Self::is_hi_res_or_heavy(&rec, &ext) {
                        let out = me.transcoded_cache_path(tid, "q0", ".flac");
                        if !out.is_file() {
                            let tmp = me.cache_dir.join(format!("q0_{tid}.flac.tmp"));
                            let mut cmd = Command::new("ffmpeg");
                            cmd.args(["-y", "-hide_banner", "-loglevel", "error", "-i"]).arg(&raw).args([
                                "-vn", "-af", Q0_FILTER, "-sample_fmt", "s16", "-c:a", "flac", "-compression_level", "4", "-f", "flac",
                            ]);
                            cmd.arg(&tmp);
                            let ok = probe::run_with_timeout(&mut cmd, Duration::from_secs(120)).is_some();
                            if ok && nonempty_file(&tmp) {
                                let _ = std::fs::rename(&tmp, &out);
                                me.prune_lru_async();
                            } else {
                                let _ = std::fs::remove_file(&tmp);
                            }
                        }
                    }
                    Some(())
                })();
                me.warm_inflight.lock().remove(&tid);
            })
            .ok();
        true
    }

    fn cache_files(&self) -> Vec<(std::time::SystemTime, u64, PathBuf)> {
        let mut out = Vec::new();
        if let Ok(rd) = std::fs::read_dir(&self.cache_dir) {
            for e in rd.flatten() {
                let n = e.file_name().to_string_lossy().into_owned();
                if n.ends_with(".part") || n.ends_with(".tmp") {
                    continue;
                }
                if let Ok(m) = e.metadata() {
                    if m.is_file() {
                        out.push((m.modified().unwrap_or(std::time::UNIX_EPOCH), m.len(), e.path()));
                    }
                }
            }
        }
        out
    }

    fn cache_file_track_id(path: &Path) -> Option<i64> {
        let stem = path.file_stem()?.to_str()?;
        let (_, id_str) = stem.rsplit_once('_')?;
        id_str.parse::<i64>().ok()
    }

    pub fn prune_lru_async(self: &Arc<Self>) {
        if self.pruning.swap(true, Ordering::SeqCst) {
            return;
        }
        let me = self.clone();
        std::thread::spawn(move || {
            let pinned = me.store.pinned_cache_ids();
            let mut files = me.cache_files();
            let mut total: u64 = files.iter().map(|f| f.1).sum();
            if total > me.max_bytes {
                files.sort_by_key(|f| f.0);
                let target = (me.max_bytes as f64 * 0.82) as u64;
                for (_, sz, p) in files {
                    if total <= target {
                        break;
                    }
                    if Self::cache_file_track_id(&p).map(|id| pinned.contains(&id)).unwrap_or(false) {
                        continue;
                    }
                    if std::fs::remove_file(&p).is_ok() {
                        total -= sz;
                    }
                }
            }
            me.pruning.store(false, Ordering::SeqCst);
        });
    }

    pub fn stats(&self) -> Value {
        let pinned = self.store.pinned_cache_ids();
        let files = self.cache_files();
        let mut pinned_bytes = 0u64;
        let mut pinned_files = 0usize;
        for (_, sz, p) in &files {
            if Self::cache_file_track_id(p).map(|id| pinned.contains(&id)).unwrap_or(false) {
                pinned_files += 1;
                pinned_bytes += *sz;
            }
        }
        serde_json::json!({
            "files": files.len(), "bytes": files.iter().map(|f| f.1).sum::<u64>(),
            "maxBytes": self.max_bytes, "dir": self.cache_dir.to_string_lossy(),
            "pinnedTracks": pinned.len(), "pinnedFiles": pinned_files, "pinnedBytes": pinned_bytes,
        })
    }

    pub fn clear(&self) -> Value {
        let pinned = self.store.pinned_cache_ids();
        let (mut removed, mut freed) = (0, 0u64);
        for (_, sz, p) in self.cache_files() {
            if Self::cache_file_track_id(&p).map(|id| pinned.contains(&id)).unwrap_or(false) {
                continue;
            }
            if std::fs::remove_file(&p).is_ok() {
                removed += 1;
                freed += sz;
            }
        }
        serde_json::json!({"removed": removed, "freedBytes": freed})
    }
}

fn download_url_resumable(client: &Client, url: &str, job: &RawJob) -> anyhow::Result<i64> {
    const CHUNK: i64 = 8 * 1024 * 1024;
    let mut wf = std::fs::OpenOptions::new().create(true).write(true).truncate(true).read(true).open(&job.part_path)?;
    let (mut use_range, mut force_close, mut errs, mut retries, mut downloaded, mut total) = (true, false, 0, 0, 0i64, 0i64);
    loop {
        let attempt = (|| -> anyhow::Result<bool> {
            let mut rb = client.get(url).header("Accept-Encoding", "identity").timeout(Duration::from_secs(60));
            if url.to_lowercase().contains("qobuz") {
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
            let mut resp = rb.send()?;
            let status = resp.status().as_u16();
            if status == 416 {
                if total > 0 && downloaded >= total {
                    return Ok(true);
                }
                downloaded = 0;
                total = 0;
                wf.set_len(0)?;
                wf.seek(SeekFrom::Start(0))?;
                use_range = false;
                force_close = true;
                return Ok(false);
            }
            if status != 200 && status != 206 {
                anyhow::bail!("流媒体上游返回 HTTP {status}");
            }
            if status == 206 {
                let cr = resp.headers().get("Content-Range").and_then(|v| v.to_str().ok()).unwrap_or("").trim().to_string();
                if let Some(c) = CONTENT_RANGE.captures(&cr) {
                    let cs: i64 = c[1].parse().unwrap_or(0);
                    if let Ok(t) = c[3].parse::<i64>() {
                        if t > 0 {
                            total = t;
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
                let clen = resp.headers().get("Content-Length").and_then(|v| v.to_str().ok()).and_then(|v| v.parse::<i64>().ok()).unwrap_or(0);
                if clen > 0 {
                    total = clen;
                }
            }
            wf.seek(SeekFrom::Start(downloaded as u64))?;
            job.update(|s| {
                if total > 0 {
                    s.total_size = total;
                }
                s.headers_ready = true;
            });
            let mut chunk_bytes = 0i64;
            let mut buf = vec![0u8; 131_072];
            loop {
                let n = resp.read(&mut buf)?;
                if n == 0 {
                    break;
                }
                wf.write_all(&buf[..n])?;
                chunk_bytes += n as i64;
                downloaded += n as i64;
                let d = downloaded;
                job.update(|s| s.written = d);
            }
            wf.flush()?;
            if status == 200 {
                if total > 0 && downloaded < total {
                    anyhow::bail!("流媒体连接提前断开：{downloaded}/{total}");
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
                    anyhow::bail!("流媒体分片为空：{downloaded}/{total}");
                }
                return Ok(true);
            }
            Ok(false)
        })();
        match attempt {
            Ok(true) => return Ok(downloaded),
            Ok(false) => continue,
            Err(e) => {
                let low = e.to_string().to_lowercase();
                if ["http 401", "http 403", "http 404", "http 429"].iter().any(|k| low.contains(k)) {
                    return Err(e);
                }
                errs += 1;
                retries += 1;
                if errs > 5 || retries > 12 {
                    return Err(e);
                }
                force_close = true;
                use_range = true;
                std::thread::sleep(Duration::from_secs_f64((0.6 * errs as f64).min(3.0)));
            }
        }
    }
}

fn header_of<'a>(h: &'a [(String, String)], k: &str) -> Option<&'a str> {
    h.iter().find(|(a, _)| a.eq_ignore_ascii_case(k)).map(|(_, v)| v.as_str())
}

pub const Q0_FILTER: &str = "volume=-0.6dB,aresample=resampler=soxr:precision=28:osr=48000:dither_method=triangular";
const AAC_FILTER: &str = "volume=-0.6dB,aresample=resampler=soxr:precision=24:osr=48000";

// ==========================================================================================
// Reply builders
// ==========================================================================================

/// Request context for streaming endpoints.
pub struct StreamCtx {
    pub range: Option<String>,
    pub head: bool,
    pub user_agent: String,
    pub https: bool,
    pub query: HashMap<String, String>,
}

impl StreamCtx {
    pub fn q(&self, k: &str) -> &str {
        self.query.get(k).map(|s| s.as_str()).unwrap_or("")
    }
}

pub fn serve_local_file_range(path: &Path, ctype: &str, ctx: &StreamCtx, tag: &str) -> Reply {
    let total = match std::fs::metadata(path) {
        Ok(m) => m.len() as i64,
        Err(_) => return Reply::error(404, "文件不存在"),
    };
    if let Ok(f) = std::fs::File::options().write(true).open(path) {
        let _ = f.set_modified(std::time::SystemTime::now());
    }
    if ctx.head {
        return Reply::new(200)
            .header("Content-Type", ctype)
            .header("Accept-Ranges", "bytes")
            .header("Content-Length", total.to_string())
            .header("X-Audio-Cache", tag);
    }
    let (status, start, end) = parse_byte_range(ctx.range.as_deref(), total);
    if status == 416 {
        return Reply::new(416).header("Content-Range", format!("bytes */{total}")).header("Content-Length", "0");
    }
    let len = end - start + 1;
    let mut r = Reply::new(status)
        .header("Content-Type", ctype)
        .header("Accept-Ranges", "bytes")
        .header("Cache-Control", "private, max-age=3600")
        .header("X-Audio-Cache", tag);
    if status == 206 {
        r = r.header("Content-Range", format!("bytes {start}-{end}/{total}"));
    }
    r = r.header("Content-Length", len.max(0).to_string());
    let (sr, tx) = Reply::stream(status);
    let path = path.to_path_buf();
    std::thread::spawn(move || {
        let Ok(mut f) = std::fs::File::open(&path) else { return };
        if f.seek(SeekFrom::Start(start.max(0) as u64)).is_err() {
            return;
        }
        let mut rem = len.max(0) as usize;
        let mut buf = vec![0u8; 262_144];
        while rem > 0 {
            let n = match f.read(&mut buf[..rem.min(262_144)]) {
                Ok(0) | Err(_) => break,
                Ok(n) => n,
            };
            if !tx.send(&buf[..n]) {
                break;
            }
            rem -= n;
        }
    });
    r.with_body(sr.body)
}

pub fn serve_upstream_direct(store: &Arc<Store>, drv: Arc<dyn Driver>, rec: &TrackRecord, ctype: &str, ctx: &StreamCtx) -> Reply {
    if ctx.head {
        let mut r = Reply::new(200).header("Content-Type", ctype).header("Accept-Ranges", "bytes");
        if rec.file_size > 0 {
            r = r.header("Content-Length", rec.file_size.to_string());
        }
        return r;
    }
    store.active_streams.fetch_add(1, Ordering::SeqCst);
    let sr = match drv.open_stream(&rec.rel_path, ctx.range.as_deref(), rec.file_size) {
        Ok(s) => {
            store.record_source_ok(&rec.source_id);
            s
        }
        Err(e) => {
            store.active_streams.fetch_sub(1, Ordering::SeqCst);
            let emsg = e.to_string();
            let (is_rl, cd) = store.record_source_failure(&rec.source_id, &emsg, rec.source_kind == "webdav" || rec.rate_limited);
            return upstream_stream_error_reply(&rec, &emsg, is_rl, cd);
        }
    };
    let mut r = Reply::new(sr.status).header("Content-Type", ctype).header("Cache-Control", "private, max-age=3600");
    for (k, v) in &sr.headers {
        r = r.header(k, v.clone());
    }
    let (s2, tx) = Reply::stream(sr.status);
    let store = store.clone();
    let mut body = sr.body;
    std::thread::spawn(move || {
        let _g = StreamGuardOwned(store);
        pump(&mut body, &tx);
    });
    r.with_body(s2.body)
}

/// Owned variant of the active-stream counter guard for worker threads.
struct StreamGuardOwned(Arc<Store>);
impl StreamGuardOwned {}
impl Drop for StreamGuardOwned {
    fn drop(&mut self) {
        let v = self.0.active_streams.fetch_sub(1, Ordering::SeqCst);
        if v <= 0 {
            self.0.active_streams.store(0, Ordering::SeqCst);
        }
    }
}

fn pump(src: &mut dyn Read, tx: &BodyTx) {
    let mut buf = vec![0u8; 262_144];
    loop {
        match src.read(&mut buf) {
            Ok(0) | Err(_) => break,
            Ok(n) => {
                if !tx.send(&buf[..n]) {
                    break;
                }
            }
        }
    }
}

/// Stream bytes of a still-downloading cache job, following its write frontier.
fn tail_job(job: Arc<RawJob>, ctype: &str, ctx: &StreamCtx, tag: &str) -> Reply {
    let total = job.state.lock().total_size;
    let (status, start, end) = parse_byte_range(ctx.range.as_deref(), total);
    if status == 416 {
        return Reply::new(416).header("Content-Range", format!("bytes */{total}")).header("Content-Length", "0");
    }
    job.wait_for(20.0, |s| s.written > start || s.completed || s.finished);
    if job.state.lock().completed && job.final_path.is_file() {
        return serve_local_file_range(&job.final_path, ctype, ctx, "HIT-ONLINE");
    }
    let len = end - start + 1;
    let mut r = Reply::new(status)
        .header("Content-Type", ctype)
        .header("Accept-Ranges", "bytes")
        .header("Cache-Control", "private, max-age=3600");
    if !tag.is_empty() {
        r = r.header("X-Audio-Cache", tag);
    }
    if status == 206 {
        r = r.header("Content-Range", format!("bytes {start}-{end}/{total}"));
    }
    r = r.header("Content-Length", len.to_string());
    let (s2, tx) = Reply::stream(status);
    std::thread::spawn(move || {
        let open = |p: &Path, pos: i64| -> Option<std::fs::File> {
            let mut f = std::fs::File::open(p).ok()?;
            f.seek(SeekFrom::Start(pos as u64)).ok()?;
            Some(f)
        };
        let mut on_final = false;
        let Some(mut rf) = open(&job.part_path, start).or_else(|| {
            on_final = true;
            open(&job.final_path, start)
        }) else {
            return;
        };
        let mut pos = start;
        let mut buf = vec![0u8; 262_144];
        while pos <= end {
            let avail = {
                let mut s = job.state.lock();
                let mut avail = s.written.min(end + 1) - pos;
                if avail <= 0 {
                    if s.completed || s.finished {
                        if job.final_path.is_file() && !on_final {
                            if let Some(f) = open(&job.final_path, pos) {
                                rf = f;
                                on_final = true;
                            }
                        }
                        if job.final_path.is_file() {
                            avail = (end + 1) - pos;
                        }
                        if avail <= 0 || (s.finished && !s.completed && pos >= s.written) {
                            break;
                        }
                    } else {
                        job.cv.wait_for(&mut s, Duration::from_secs(15));
                        continue;
                    }
                }
                avail
            };
            let want = (avail as usize).min(262_144);
            let n = rf.read(&mut buf[..want]).unwrap_or(0);
            if n == 0 {
                if job.final_path.is_file() && !on_final {
                    if let Some(f) = open(&job.final_path, pos) {
                        rf = f;
                        on_final = true;
                        continue;
                    }
                }
                if job.state.lock().finished {
                    break;
                }
                std::thread::sleep(Duration::from_millis(20));
                continue;
            }
            if !tx.send(&buf[..n]) {
                break;
            }
            pos += n as i64;
        }
    });
    r.with_body(s2.body)
}

fn serve_cached_or_tail_raw(store: &Arc<Store>, cache: &Arc<AudioCache>, drv: Arc<dyn Driver>, tid: i64, rec: &TrackRecord, ctype: &str, ctx: &StreamCtx) -> Reply {
    let ext = probe::ext_of(&rec.file_name);
    let final_path = cache.raw_cache_path(tid, &ext);
    if nonempty_file(&final_path) {
        return serve_local_file_range(&final_path, ctype, ctx, "HIT");
    }
    if ctx.head {
        let mut r = Reply::new(200).header("Content-Type", ctype).header("Accept-Ranges", "bytes");
        if rec.file_size > 0 {
            r = r.header("Content-Length", rec.file_size.to_string());
        }
        return r;
    }
    let job = match cache.ensure_raw_download(tid, rec) {
        Cached::Ready(p) => return serve_local_file_range(&p, ctype, ctx, "HIT"),
        Cached::Job(j) => j,
    };
    job.wait_for(15.0, |s| s.headers_ready || s.completed || s.finished);
    let (total, err, completed, written) = {
        let s = job.state.lock();
        (s.total_size, s.error.clone(), s.completed, s.written)
    };
    if completed && job.final_path.is_file() {
        return serve_local_file_range(&job.final_path, ctype, ctx, "HIT");
    }
    if !err.is_empty() || total <= 0 {
        return serve_upstream_direct(store, drv, rec, ctype, ctx);
    }
    let (status, start, _) = parse_byte_range(ctx.range.as_deref(), total);
    if status == 416 {
        return Reply::new(416).header("Content-Range", format!("bytes */{total}")).header("Content-Length", "0");
    }
    if start > written + 1024 * 1024 {
        return serve_upstream_direct(store, drv, rec, ctype, ctx);
    }
    job.wait_for(20.0, |s| s.written > start || s.completed || s.finished);
    let (completed, err, written) = {
        let s = job.state.lock();
        (s.completed, s.error.clone(), s.written)
    };
    if completed && job.final_path.is_file() {
        return serve_local_file_range(&job.final_path, ctype, ctx, "HIT");
    }
    if !err.is_empty() && written <= start {
        return serve_upstream_direct(store, drv, rec, ctype, ctx);
    }
    tail_job(job, ctype, ctx, "MISS-STREAM")
}

/// Live FFmpeg transcode of a library track, cached on completion for instant replay.
fn stream_transcoded(store: &Arc<Store>, cache: &Arc<AudioCache>, drv: Arc<dyn Driver>, rec: &TrackRecord, ctx: &StreamCtx, mode: &str, out_mime: &str, out_ext: &str) -> Reply {
    if ctx.head {
        return Reply::new(200).header("Content-Type", out_mime);
    }
    let tid = rec.id;
    let ext = probe::ext_of(&rec.file_name);
    let start_sec = ctx.q("start").parse::<f64>().unwrap_or(0.0).max(0.0);
    let local_src = if rec.source_kind == "local" {
        drv.local_path(&rec.rel_path)
    } else {
        let p = cache.raw_cache_path(tid, &ext);
        nonempty_file(&p).then_some(p)
    };
    let mut cmd = Command::new("ffmpeg");
    cmd.args(["-hide_banner", "-loglevel", "error"]);
    if start_sec > 0.0 {
        cmd.args(["-ss", &format!("{start_sec:.3}")]);
    }
    cmd.arg("-i");
    match &local_src {
        Some(p) => cmd.arg(p),
        None => cmd.arg("pipe:0"),
    };
    cmd.arg("-vn");
    match mode {
        "q0" => cmd.args(["-af", Q0_FILTER, "-sample_fmt", "s16", "-c:a", "flac", "-compression_level", "4", "-f", "flac", "pipe:1"]),
        "q1" | "q2" => cmd.args(["-af", AAC_FILTER, "-c:a", "aac", "-b:a", if mode == "q1" { "320k" } else { "128k" }, "-f", "adts", "pipe:1"]),
        _ => cmd.args(["-c:a", "flac", "-compression_level", "3", "-f", "flac", "pipe:1"]),
    };
    let feeder: Option<Box<dyn Read + Send>> = if local_src.is_none() {
        store.active_streams.fetch_add(1, Ordering::SeqCst);
        match drv.open_stream(&rec.rel_path, None, rec.file_size) {
            Ok(s) => {
                store.record_source_ok(&rec.source_id);
                Some(s.body)
            }
            Err(e) => {
                store.active_streams.fetch_sub(1, Ordering::SeqCst);
                let emsg = e.to_string();
                let (is_rl, cd) = store.record_source_failure(&rec.source_id, &emsg, rec.source_kind == "webdav" || rec.rate_limited);
                return upstream_stream_error_reply(&rec, &emsg, is_rl, cd);
            }
        }
    } else {
        None
    };
    let enrich = if rec.tags_enriched == 0 { Some((store.clone(), tid)) } else { None };
    let final_cache = cache.transcoded_cache_path(tid, mode, out_ext);
    let tmp = (start_sec == 0.0 && !final_cache.is_file()).then(|| cache.cache_dir.join(format!("{mode}_{tid}_{}{out_ext}.tmp", util::token_hex(4))));
    let store2 = store.clone();
    let release = move || {
        store2.active_streams.fetch_sub(1, Ordering::SeqCst);
    };
    let reply = run_ffmpeg_stream(cmd, feeder.map(|f| FeedSource::Reader(f, enrich, Box::new(release))), cache.clone(), tmp, final_cache, out_mime);
    reply.header("X-Audio-Transcode", mode)
}

pub enum FeedSource {
    /// A reader to pipe into ffmpeg stdin, an optional header-enrichment target, and a callback when done.
    Reader(Box<dyn Read + Send>, Option<(Arc<Store>, i64)>, Box<dyn FnOnce() + Send>),
    /// URLs fetched sequentially (DASH segments or one direct URL).
    Urls(Vec<String>, Client),
}

/// Spawn ffmpeg, optionally feed stdin, stream stdout to the client and keep a full-length copy.
fn run_ffmpeg_stream(mut cmd: Command, feed: Option<FeedSource>, cache: Arc<AudioCache>, tmp: Option<PathBuf>, final_cache: PathBuf, out_mime: &str) -> Reply {
    cmd.stdout(Stdio::piped()).stderr(Stdio::null());
    cmd.stdin(if feed.is_some() { Stdio::piped() } else { Stdio::null() });
    let mut child = match cmd.spawn() {
        Ok(c) => c,
        Err(e) => return Reply::error(502, &format!("音频流读取失败: {e}")),
    };
    let feed_ok = Arc::new(AtomicBool::new(feed.is_none()));
    if let Some(src) = feed {
        let mut stdin = child.stdin.take();
        let ok = feed_ok.clone();
        std::thread::spawn(move || {
            let mut good = true;
            match src {
                FeedSource::Reader(mut r, enrich, done) => {
                    let mut head: Vec<u8> = Vec::new();
                    let mut enrich = enrich;
                    let mut buf = vec![0u8; 131_072];
                    loop {
                        match r.read(&mut buf) {
                            Ok(0) => break,
                            Ok(n) => {
                                let Some(si) = stdin.as_mut() else { good = false; break };
                                if si.write_all(&buf[..n]).is_err() {
                                    good = false;
                                    break;
                                }
                                if enrich.is_some() && head.len() < 65536 {
                                    head.extend_from_slice(&buf[..n.min(65536 - head.len())]);
                                    if head.len() >= 65536 {
                                        let (st, tid) = enrich.take().unwrap();
                                        let snap = head.clone();
                                        std::thread::spawn(move || st.enrich_from_header_bytes(tid, &snap));
                                    }
                                }
                            }
                            Err(_) => {
                                good = false;
                                break;
                            }
                        }
                    }
                    done();
                }
                FeedSource::Urls(urls, client) => {
                    let multi = urls.len() > 1;
                    'outer: for u in urls {
                        let mut rb = client.get(&u);
                        if multi {
                            rb = rb.timeout(Duration::from_secs(60));
                        }
                        let resp = rb.send();
                        let mut resp = match resp {
                            Ok(r) if r.status().is_success() => r,
                            _ => {
                                good = false;
                                break;
                            }
                        };
                        let mut buf = vec![0u8; 131_072];
                        loop {
                            match resp.read(&mut buf) {
                                Ok(0) => break,
                                Ok(n) => {
                                    let Some(si) = stdin.as_mut() else { good = false; break 'outer };
                                    if si.write_all(&buf[..n]).is_err() {
                                        good = false;
                                        break 'outer;
                                    }
                                }
                                Err(_) => {
                                    good = false;
                                    break 'outer;
                                }
                            }
                        }
                    }
                }
            }
            if good {
                ok.store(true, Ordering::SeqCst);
            }
            drop(stdin);
        });
    }
    let mut stdout = child.stdout.take().expect("piped stdout");
    let (sr, tx) = Reply::stream(200);
    std::thread::spawn(move || {
        let mut cache_wf = tmp.as_ref().and_then(|p| std::fs::File::create(p).ok());
        let mut sent = 0usize;
        let mut disconnected = false;
        let mut buf = vec![0u8; 65536];
        loop {
            let n = match stdout.read(&mut buf) {
                Ok(0) | Err(_) => break,
                Ok(n) => n,
            };
            if let Some(w) = cache_wf.as_mut() {
                let _ = w.write_all(&buf[..n]);
            }
            if !tx.send(&buf[..n]) {
                disconnected = true;
                break;
            }
            sent += n;
        }
        if disconnected {
            let _ = child.kill();
        }
        let deadline = Instant::now() + Duration::from_secs(4);
        let rc = loop {
            match child.try_wait() {
                Ok(Some(st)) => break st.code().unwrap_or(-1),
                Ok(None) if Instant::now() < deadline => std::thread::sleep(Duration::from_millis(50)),
                _ => {
                    let _ = child.kill();
                    let _ = child.wait();
                    break -1;
                }
            }
        };
        drop(cache_wf);
        if let Some(t) = tmp {
            if !disconnected && rc == 0 && feed_ok.load(Ordering::SeqCst) && sent > 4096 && t.is_file() && std::fs::rename(&t, &final_cache).is_ok() {
                // Extract track_id from final_cache filename (<tier>_<tid>.<ext>) for auto waveform+DR analysis
                if let Some(stem) = final_cache.file_stem().and_then(|s| s.to_str()) {
                    if let Some((_, id_str)) = stem.rsplit_once('_') {
                        if let Ok(parsed_tid) = id_str.parse::<i64>() {
                            cache.spawn_post_cache_analysis(parsed_tid, final_cache.clone());
                        }
                    }
                }
                cache.prune_lru_async();
            } else {
                let _ = std::fs::remove_file(&t);
            }
        }
    });
    Reply::new(200)
        .header("Content-Type", out_mime)
        .header("Cache-Control", "no-store")
        .header("Connection", "close")
        .with_body(sr.body)
}

/// Returns true when the file extension is already a compact lossy audio format.
pub fn is_lossy_ext(ext: &str) -> bool {
    matches!(ext.to_ascii_lowercase().as_str(), ".m4a" | ".mp3" | ".aac" | ".ogg" | ".opus")
}

/// Returns true when a local/WebDAV track is already compact enough for the requested AAC tier,
/// so we serve the original stream directly instead of double-lossy transcoding.
pub fn local_track_fits_lossy_tier(rec: &TrackRecord, ext: &str, q_tier: i64) -> bool {
    if !is_lossy_ext(ext) {
        return false;
    }
    if q_tier == 1 {
        return true;
    }
    if q_tier == 2 {
        let m = Value::Object(rec.meta.clone());
        let br = util::i(&m, "bitrate", 0);
        let dur = util::i(&m, "duration", 0);
        let est_kbps = if br > 0 {
            if br > 2000 { br / 1000 } else { br }
        } else if dur > 0 && rec.file_size > 0 {
            (rec.file_size * 8) / (dur * 1000)
        } else {
            0
        };
        return est_kbps > 0 && est_kbps <= 160;
    }
    false
}

/// Choose the upstream native quality parameter for each platform and UI tier.
/// Prefers native compressed streams (TIDAL HIGH/LOW, Qobuz 5, NetEase exhigh/standard) and
/// native CD lossless (TIDAL LOSSLESS, Qobuz 6) to avoid unnecessary FFmpeg transcoding.
pub fn upstream_quality_for_tier(plat: &str, q_tier: i64) -> &'static str {
    match plat {
        "tidal" => match q_tier {
            3 => "HI_RES_LOSSLESS",
            0 => "LOSSLESS",
            1 => "HIGH",
            _ => "LOW",
        },
        "qobuz" => match q_tier {
            3 => "27",
            0 => "6",
            _ => "5",
        },
        _ => match q_tier {
            3 => "jymaster",
            0 => "lossless",
            1 => "exhigh",
            _ => "standard",
        },
    }
}

/// `/api/stream/<id>` for the server's own (negative id) library tracks.
fn with_download_disposition(rep: Reply, file_name: &str, ctx: &StreamCtx) -> Reply {
    if ctx.q("download") != "1" && ctx.q("dl") != "1" {
        return rep;
    }
    if rep.status >= 400 {
        return rep;
    }
    let clean = file_name.trim().replace(['\r', '\n', '"', '\\', '/'], "_");
    let fname = if clean.is_empty() { "track.flac".to_string() } else { clean };
    let ascii: String = fname.chars().map(|c| if c.is_ascii() && !c.is_ascii_control() { c } else { '_' }).collect();
    let encoded: String = url::form_urlencoded::byte_serialize(fname.as_bytes()).collect::<String>().replace('+', "%20");
    rep.header("Content-Disposition", format!("attachment; filename=\"{ascii}\"; filename*=UTF-8''{encoded}"))
}

fn upstream_stream_error_reply(rec: &TrackRecord, raw_err: &str, is_rate_limited: bool, cooldown_secs: i64) -> Reply {
    let src_label = if rec.source_name.is_empty() { "云盘存储源" } else { rec.source_name.as_str() };
    if is_rate_limited {
        let msg = if cooldown_secs > 0 {
            format!("「{src_label}」触发网盘临时限流，正在自动冷却（约 {cooldown_secs} 秒后重试，或检查 OpenList 授权）")
        } else {
            format!("「{src_label}」拉流受限（上游返回异常，可能触发网盘临时风控，请稍候重试）")
        };
        let mut r = Reply::json(
            502,
            &serde_json::json!({
                "error": msg,
                "code": "UPSTREAM_RATE_LIMITED",
                "sourceId": rec.source_id,
                "sourceName": src_label,
                "retryAfter": cooldown_secs.max(15),
                "detail": raw_err,
            }),
            false,
        )
        .header("X-Upstream-Status", "rate_limited");
        if cooldown_secs > 0 {
            r = r.header("Retry-After", cooldown_secs.to_string());
        }
        r
    } else {
        Reply::json(
            502,
            &serde_json::json!({
                "error": format!("「{src_label}」音频流读取失败: {raw_err}"),
                "code": "UPSTREAM_ERROR",
                "sourceId": rec.source_id,
                "sourceName": src_label,
            }),
            false,
        )
        .header("X-Upstream-Status", "error")
    }
}

pub fn handle_local_stream(store: &Arc<Store>, cache: &Arc<AudioCache>, tid: i64, default_q: i64, ctx: &StreamCtx) -> Reply {
    let Some(rec) = store.get_track_record(tid) else { return Reply::error(404, "曲目不存在") };
    let ext = probe::ext_of(&rec.file_name);
    let drv = match store.get_driver(&rec.source_id) {
        Ok(d) => d,
        Err(e) => return Reply::error(502, &format!("音频流读取失败: {}", e.message)),
    };
    let raw_override = ctx.q("raw") == "1";
    let proxy_forced = ctx.q("proxy") == "1";
    let q_tier = quality_param(ctx, default_q);
    if !raw_override && (q_tier == 1 || q_tier == 2) && !local_track_fits_lossy_tier(&rec, &ext, q_tier) {
        let p = cache.transcoded_cache_path(tid, &format!("q{q_tier}"), ".aac");
        if nonempty_file(&p) {
            return serve_local_file_range(&p, "audio/aac", ctx, "HIT-AAC");
        }
        return stream_transcoded(store, cache, drv, &rec, ctx, &format!("q{q_tier}"), "audio/aac", ".aac");
    }
    if !raw_override && q_tier == 0 && AudioCache::is_hi_res_or_heavy(&rec, &ext) {
        let p = cache.transcoded_cache_path(tid, "q0", ".flac");
        if nonempty_file(&p) {
            return serve_local_file_range(&p, "audio/flac", ctx, "HIT-Q0");
        }
        return stream_transcoded(store, cache, drv, &rec, ctx, "q0", "audio/flac", ".flac");
    }
    // The Android app decodes DSF/DFF itself ("dsd=1"): send the original, by 302 when possible.
    let client_dsd = ctx.q("dsd") == "1" && (ext == ".dsf" || ext == ".dff");
    if !raw_override && !client_dsd && probe::TRANSCODE_FLAC_EXTENSIONS.contains(&ext.as_str()) {
        let p = cache.transcoded_cache_path(tid, "remux", ".flac");
        if nonempty_file(&p) {
            return serve_local_file_range(&p, "audio/flac", ctx, "HIT-REMUX");
        }
        return stream_transcoded(store, cache, drv, &rec, ctx, "remux", "audio/flac", ".flac");
    }
    if rec.source_kind == "webdav" && !raw_override && !proxy_forced {
        if let Some(url) = drv.resolve_direct_redirect(&rec.rel_path, &ctx.user_agent, ctx.https) {
            store.record_source_ok(&rec.source_id);
            if rec.tags_enriched == 0 {
                store.trigger_enrich_tracks(&[tid]);
            }
            return Reply::new(302)
                .header("Location", url)
                .header("Referrer-Policy", "no-referrer")
                .header("Cache-Control", "private, no-store")
                .header("X-Stream-Mode", "direct-302")
                .header("Content-Length", "0");
        }
    }
    let ctype = probe::mime_by_ext(&ext).unwrap_or("application/octet-stream");
    let rep = if rec.source_kind == "local" {
        serve_upstream_direct(store, drv, &rec, ctype, ctx)
    } else {
        serve_cached_or_tail_raw(store, cache, drv, tid, &rec, ctype, ctx)
    };
    with_download_disposition(rep, &rec.file_name, ctx)
}

pub fn quality_param(ctx: &StreamCtx, default_q: i64) -> i64 {
    match ctx.query.get("q") {
        None => default_q,
        Some(v) => match v.parse::<i64>() {
            Ok(q) if (0..=3).contains(&q) => q,
            _ => 3,
        },
    }
}

/// `/api/stream/<id>` for online TIDAL / Qobuz / NetEase tracks. `badge` is called with
/// (bitDepth, sampleRate, label) so the caller can annotate queued copies of the track.
pub fn handle_online_stream(hub: &Arc<StreamingHub>, cache: &Arc<AudioCache>, tid: i64, default_q: i64, ctx: &StreamCtx, badge: &dyn Fn(i64, i64, &str)) -> Reply {
    let start_sec = ctx.q("start").parse::<f64>().unwrap_or(0.0).max(0.0);
    let q_tier = quality_param(ctx, default_q);
    if q_tier == 1 || q_tier == 2 {
        let tier = format!("q{q_tier}");
        let tag = if q_tier == 1 { "HIT-ONLINE-Q1" } else { "HIT-ONLINE-Q2" };
        for e in [".m4a", ".mp3", ".aac", ".ogg", ".opus"] {
            let p = cache.transcoded_cache_path(tid, &tier, e);
            if nonempty_file(&p) {
                let mime = probe::mime_by_ext(e).unwrap_or("audio/aac");
                return serve_local_file_range(&p, mime, ctx, tag);
            }
        }
    } else if q_tier == 0 {
        for e in [".flac", ".m4a", ".mp3", ".aac"] {
            let p = cache.transcoded_cache_path(tid, "q0", e);
            if nonempty_file(&p) {
                let mime = probe::mime_by_ext(e).unwrap_or("audio/flac");
                return serve_local_file_range(&p, mime, ctx, "HIT-ONLINE-Q0");
            }
        }
    }
    let mut existing: Option<(PathBuf, &str)> = None;
    for e in [".flac", ".m4a", ".mp3", ".aac"] {
        let p = cache.raw_cache_path(tid, e);
        if nonempty_file(&p) {
            existing = Some((p, e));
            break;
        }
    }
    if let Some((p, e)) = &existing {
        let mime = probe::mime_by_ext(e).unwrap_or("audio/flac");
        if q_tier == 3 || (q_tier == 0 && *e != ".flac") {
            return serve_local_file_range(p, mime, ctx, "HIT-ONLINE");
        }
        if q_tier == 0 {
            let mut head = Vec::new();
            if let Ok(f) = std::fs::File::open(p) {
                let _ = f.take(65536).read_to_end(&mut head);
            }
            let size = std::fs::metadata(p).map(|m| m.len() as i64).unwrap_or(0);
            let info = probe::probe_header_bytes(&head, &format!("x{e}"), size);
            if info.get("sampleRate").and_then(Value::as_i64).unwrap_or(0) <= 48000 {
                return serve_local_file_range(p, mime, ctx, "HIT-ONLINE");
            }
        }
    }
    let (plat, _) = classify_online_track_id(tid);
    let uq = upstream_quality_for_tier(plat, q_tier);
    let res = match plat {
        "tidal" => hub.tidal_resolve_stream(tid, uq).map(|s| (s, hub.tidal_client())),
        "qobuz" => hub.qobuz_resolve_stream(tid, uq.parse().unwrap_or(27)).map(|s| (s, hub.qobuz_client())),
        _ => hub.netease_resolve_stream(tid, uq).map(|s| (s, hub.netease_client())),
    };
    let (sinfo, client) = match res {
        Ok(r) => r,
        Err(e) => return Reply::error(502, &format!("在线音频流解析失败: {}", e.message)),
    };
    let bd = util::i(&sinfo, "bitDepth", 0);
    let sr = util::i(&sinfo, "sampleRate", 0);
    let label = if bd > 0 && sr > 0 {
        let k = sr as f64 / 1000.0;
        format!("{bd} bit / {} kHz", if k == k.trunc() { (k as i64).to_string() } else { k.to_string() })
    } else {
        util::s(&sinfo, "resolution")
    };
    if !label.is_empty() {
        badge(bd, sr, &label);
    }
    let ext = format!(".{}", { let e = util::s(&sinfo, "ext"); if e.is_empty() { "flac".to_string() } else { e } }.trim_start_matches('.'));
    let ctype = { let m = util::s(&sinfo, "mime"); if m.is_empty() { probe::mime_by_ext(&ext).unwrap_or("audio/flac").to_string() } else { m } };
    if ctx.head {
        return Reply::new(200).header("Content-Type", ctype);
    }
    let need_q0 = q_tier == 0 && sr > 48000 && ext == ".flac";
    // Prefer the upstream's native lossy stream (TIDAL HIGH/LOW M4A, Qobuz/NetEase MP3) without FFmpeg re-encoding.
    let need_aac = (q_tier == 1 || q_tier == 2) && !is_lossy_ext(&ext);
    let kind = util::s(&sinfo, "kind");
    let cache_tag = match q_tier {
        0 => "HIT-ONLINE-Q0",
        1 => "HIT-ONLINE-Q1",
        2 => "HIT-ONLINE-Q2",
        _ => "HIT-ONLINE",
    };
    let (job_key, direct_cache_path) = match q_tier {
        0 | 1 | 2 => (format!("q{q_tier}_{tid}"), cache.transcoded_cache_path(tid, &format!("q{q_tier}"), &ext)),
        _ => (format!("raw_{tid}"), cache.raw_cache_path(tid, &ext)),
    };
    if kind == "direct" && !need_q0 && !need_aac && start_sec == 0.0 {
        match cache.ensure_url_download_to(job_key, direct_cache_path, &util::s(&sinfo, "url"), client.clone()) {
            Cached::Ready(p) => return serve_local_file_range(&p, &ctype, ctx, cache_tag),
            Cached::Job(job) => {
                job.wait_for(15.0, |s| s.headers_ready || s.completed || s.finished);
                let (completed, err, total) = {
                    let s = job.state.lock();
                    (s.completed, s.error.clone(), s.total_size)
                };
                if completed && job.final_path.is_file() {
                    return serve_local_file_range(&job.final_path, &ctype, ctx, cache_tag);
                }
                if err.is_empty() && total > 0 {
                    return tail_job(job, &ctype, ctx, "MISS-ONLINE-STREAM");
                }
            }
        }
    }
    let dash_aac_copy = !need_aac && !need_q0 && ext != ".flac" && is_lossy_ext(&ext);
    let out_mime = if need_aac || dash_aac_copy { "audio/aac".to_string() } else if ext == ".flac" { "audio/flac".to_string() } else { ctype.clone() };
    let out_ext = if need_aac || dash_aac_copy { ".aac".to_string() } else { ext.clone() };
    let mode = match q_tier {
        0 | 1 | 2 => format!("q{q_tier}"),
        _ => "raw".into(),
    };
    let use_existing = existing.as_ref().filter(|(_, e)| *e == ".flac" && (need_aac || need_q0));
    let mut cmd = Command::new("ffmpeg");
    cmd.args(["-hide_banner", "-loglevel", "error"]);
    if start_sec > 0.0 {
        cmd.args(["-ss", &format!("{start_sec:.3}")]);
    }
    cmd.arg("-i");
    match use_existing {
        Some((p, _)) => cmd.arg(p),
        None => cmd.arg("pipe:0"),
    };
    cmd.arg("-vn");
    if need_aac {
        cmd.args(["-af", AAC_FILTER, "-c:a", "aac", "-b:a", if q_tier == 1 { "320k" } else { "128k" }, "-f", "adts", "pipe:1"]);
    } else if need_q0 {
        cmd.args(["-af", Q0_FILTER, "-sample_fmt", "s16", "-c:a", "flac", "-compression_level", "4", "-f", "flac", "pipe:1"]);
    } else if ext == ".flac" {
        cmd.args(["-c:a", "flac", "-compression_level", "3", "-f", "flac", "pipe:1"]);
    } else if dash_aac_copy {
        cmd.args(["-c:a", "copy", "-f", "adts", "pipe:1"]);
    } else {
        cmd.args(["-c:a", "copy", "-movflags", "frag_keyframe+empty_moov", "-f", "mp4", "pipe:1"]);
    }
    let feed = if use_existing.is_some() {
        None
    } else {
        let urls = if kind == "dash" { util::as_arr(sinfo.get("urls")).iter().map(util::py_str).collect() } else { vec![util::s(&sinfo, "url")] };
        Some(FeedSource::Urls(urls, client))
    };
    let final_cache = if mode == "raw" { cache.raw_cache_path(tid, &out_ext) } else { cache.transcoded_cache_path(tid, &mode, &out_ext) };
    let tmp = (start_sec == 0.0 && !final_cache.is_file()).then(|| cache.cache_dir.join(format!("onl_{mode}_{tid}_{}{out_ext}.tmp", &util::token_hex(3))));
    run_ffmpeg_stream(cmd, feed, cache.clone(), tmp, final_cache, &out_mime)
}

/// Keep the unused-import lint quiet for Body when only re-exported.
#[allow(dead_code)]
fn _body_marker(_: Body) {}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn byte_ranges_match_python() {
        assert_eq!(parse_byte_range(None, 100), (200, 0, 99));
        assert_eq!(parse_byte_range(Some("bytes=10-"), 100), (206, 10, 99));
        assert_eq!(parse_byte_range(Some("bytes=-10"), 100), (206, 90, 99));
        assert_eq!(parse_byte_range(Some("bytes=10-500"), 100), (206, 10, 99));
        assert_eq!(parse_byte_range(Some("bytes=100-"), 100), (416, 0, -1));
        assert_eq!(parse_byte_range(Some("bytes=x"), 100), (416, 0, -1));
        assert_eq!(parse_byte_range(Some("bytes=1-1"), 0), (200, 0, -1));
    }
}
