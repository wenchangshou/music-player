use super::*;
use parking_lot::Mutex;
use std::collections::{HashMap, VecDeque};
use std::sync::atomic::AtomicBool;

const COVER_MEM_MAX_ENTRIES: usize = 512;
const COVER_MEM_MAX_BYTES: usize = 16 * 1024 * 1024;
const COVER_DISK_MAX_FILES: usize = 4096;
const COVER_DISK_MAX_BYTES: u64 = 128 * 1024 * 1024;

#[derive(Default)]
struct CoverCache {
    entries: HashMap<String, (u64, &'static str, Vec<u8>)>,
    total_bytes: usize,
    tick: u64,
}

impl CoverCache {
    fn get(&mut self, key: &str) -> Option<(&'static str, Vec<u8>)> {
        self.tick = self.tick.wrapping_add(1);
        let tick = self.tick;
        let entry = self.entries.get_mut(key)?;
        entry.0 = tick;
        Some((entry.1, entry.2.clone()))
    }

    fn put(&mut self, key: String, mime: &'static str, data: Vec<u8>) {
        if data.len() > 512 * 1024 {
            return;
        }
        if let Some((_, _, prev)) = self.entries.remove(&key) {
            self.total_bytes = self.total_bytes.saturating_sub(prev.len());
        }
        while self.entries.len() >= COVER_MEM_MAX_ENTRIES
            || self.total_bytes.saturating_add(data.len()) > COVER_MEM_MAX_BYTES
        {
            let Some(victim) = self
                .entries
                .iter()
                .min_by_key(|(_, (t, _, _))| *t)
                .map(|(k, _)| k.clone())
            else {
                break;
            };
            if let Some((_, _, old)) = self.entries.remove(&victim) {
                self.total_bytes = self.total_bytes.saturating_sub(old.len());
            }
        }
        self.tick = self.tick.wrapping_add(1);
        self.total_bytes = self.total_bytes.saturating_add(data.len());
        self.entries.insert(key, (self.tick, mime, data));
    }
}

#[derive(Default)]
pub(super) struct Perf {
    samples: Mutex<HashMap<String, VecDeque<u64>>>,
    covers: Mutex<CoverCache>,
    encoders: AtomicU64,
    disk_pruning: Arc<AtomicBool>,
    disk_writes: AtomicU64,
    pub hits: AtomicU64,
    pub misses: AtomicU64,
    pub warming: AtomicU64,
    cpu: Mutex<Option<(u64, u64)>>,
}

struct Slot<'a>(&'a AtomicU64);
impl Drop for Slot<'_> {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::Relaxed);
    }
}
fn acquire(n: &AtomicU64, limit: u64) -> Option<Slot<'_>> {
    n.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |v| {
        (v < limit).then_some(v + 1)
    })
    .ok()
    .map(|_| Slot(n))
}

/// Fast deterministic content fingerprint: avoids hashing entire multi-MB JPEGs on every
/// request while still invalidating thumbnails if a cover is replaced with different bytes.
fn cover_fingerprint(token: &str, original: &[u8]) -> String {
    use sha2::Digest;
    let mut h = sha2::Sha256::new();
    h.update(token.as_bytes());
    h.update(b":");
    h.update((original.len() as u64).to_le_bytes());
    let n = original.len();
    if n <= 3072 {
        h.update(original);
    } else {
        h.update(&original[..1024]);
        let mid = (n / 2).saturating_sub(512);
        h.update(&original[mid..mid + 1024]);
        h.update(&original[n - 1024..]);
    }
    let hex_full = hex::encode(h.finalize());
    hex_full[..24].to_string()
}

fn prune_thumb_cache_dir(dir: &Path) {
    let Ok(rd) = std::fs::read_dir(dir) else { return };
    let mut files: Vec<(std::time::SystemTime, u64, PathBuf)> = Vec::new();
    let mut total = 0u64;
    for entry in rd.flatten() {
        let Ok(meta) = entry.metadata() else { continue };
        if !meta.is_file() {
            continue;
        }
        let sz = meta.len();
        total = total.saturating_add(sz);
        let mtime = meta.modified().unwrap_or(std::time::UNIX_EPOCH);
        files.push((mtime, sz, entry.path()));
    }
    if files.len() <= COVER_DISK_MAX_FILES && total <= COVER_DISK_MAX_BYTES {
        return;
    }
    files.sort_unstable_by(|a, b| a.0.cmp(&b.0));
    let target_files = (COVER_DISK_MAX_FILES * 3) / 4;
    let target_bytes = (COVER_DISK_MAX_BYTES * 3) / 4;
    let mut count = files.len();
    for (_, sz, p) in files {
        if count <= target_files && total <= target_bytes {
            break;
        }
        if std::fs::remove_file(&p).is_ok() {
            count = count.saturating_sub(1);
            total = total.saturating_sub(sz);
        }
    }
}

impl Perf {
    pub fn record(&self, name: &str, ms: u64) {
        let mut all = self.samples.lock();
        if all.len() >= 128 && !all.contains_key(name) && name.starts_with("source:") {
            return;
        }
        let row = all.entry(name.to_owned()).or_default();
        if row.len() >= 256 {
            row.pop_front();
        }
        row.push_back(ms);
    }
    pub fn snapshot(&self) -> Value {
        let mut rows = serde_json::Map::new();
        for (name, data) in self.samples.lock().iter() {
            if data.is_empty() {
                continue;
            }
            let mut v: Vec<_> = data.iter().copied().collect();
            v.sort_unstable();
            let idx = (v.len() * 95).saturating_sub(1) / 100;
            rows.insert(name.to_string(), json!({"n":v.len(),"p95":v[idx]}));
        }
        json!({"routes":rows,"coverHits":self.hits.load(Ordering::Relaxed),"coverMisses":self.misses.load(Ordering::Relaxed),"cpu":self.cpu_usage()})
    }
    fn cpu_usage(&self) -> Option<u64> {
        let line = std::fs::read_to_string("/proc/stat").ok()?;
        let v: Vec<u64> = line
            .lines()
            .next()?
            .split_whitespace()
            .skip(1)
            .take(8)
            .map(str::parse)
            .collect::<Result<_, _>>()
            .ok()?;
        let idle = v.get(3)? + v.get(4)?;
        let total = v.iter().sum::<u64>();
        let (t, i) = self.cpu.lock().replace((total, idle))?;
        let dt = total.checked_sub(t)?;
        (100 * dt.saturating_sub(idle.saturating_sub(i))).checked_div(dt)
    }
    pub fn warm(&self, eng: &Engine, id: i64, ua: &str, https: bool) -> bool {
        let Some(_slot) = acquire(&self.warming, 2) else {
            return false;
        };
        let Some(rec) = eng.store.get_track_record(id) else {
            return false;
        };
        if rec.source_kind != "webdav" {
            return false;
        }
        let Ok(drv) = eng.store.get_driver(&rec.source_id) else {
            return false;
        };
        drv.resolve_direct_redirect(&rec.rel_path, ua, https)
            .is_some()
    }
    pub fn cover(&self, r: &Req, token: &str, original: Vec<u8>, data_dir: &Path) -> Reply {
        let w = match r.q("w") {
            "160" => 160,
            "320" => 320,
            "640" => 640,
            "1200" => 1200,
            _ => {
                let etag = format!("W/\"{}\"", cover_fingerprint(token, &original));
                if r.h("if-none-match") == etag {
                    return Reply::new(304)
                        .header("ETag", etag)
                        .header("Cache-Control", "public, max-age=604800, immutable");
                }
                return Reply::bytes(
                    200,
                    "image/jpeg",
                    original,
                    "public, max-age=604800, immutable",
                )
                .header("ETag", etag);
            }
        };
        let want_webp = w <= 1200 && r.h("accept").contains("image/webp");
        let fmt_tag = if want_webp { "w" } else { "j" };
        let key = format!("{}-{w}-{fmt_tag}", cover_fingerprint(token, &original));
        let etag = format!("W/\"{key}\"");
        if r.h("if-none-match") == etag {
            return Reply::new(304)
                .header("ETag", etag)
                .header("Vary", "Accept")
                .header("Cache-Control", "public, max-age=86400");
        }
        let mem_hit = self.covers.lock().get(&key);
        let (mime, data) = if let Some((m, b)) = mem_hit {
            self.hits.fetch_add(1, Ordering::Relaxed);
            (m, b)
        } else {
            let thumb_dir = data_dir.join("thumb_cache");
            let ext = if want_webp { "webp" } else { "jpg" };
            let disk_path = thumb_dir.join(format!("{key}.{ext}"));
            if let Ok(b) = std::fs::read(&disk_path) {
                if !b.is_empty() {
                    let m = if b.starts_with(b"RIFF") && b.len() >= 12 && &b[8..12] == b"WEBP" {
                        "image/webp"
                    } else {
                        "image/jpeg"
                    };
                    self.hits.fetch_add(1, Ordering::Relaxed);
                    self.covers.lock().put(key, m, b.clone());
                    return Reply::bytes(200, m, b, "public, max-age=86400")
                        .header("ETag", etag)
                        .header("Vary", "Accept");
                }
            }
            self.misses.fetch_add(1, Ordering::Relaxed);
            let Some(_slot) = acquire(&self.encoders, 2) else {
                return Reply::bytes(200, "image/jpeg", original, "private, max-age=60");
            };
            let (m, b) = resize(&original, w, want_webp)
                .filter(|(_, b)| b.len() < original.len())
                .unwrap_or(("image/jpeg", original));
            if b.len() <= 512 * 1024 {
                let _ = util::atomic_write(&disk_path, &b);
                if self.disk_writes.fetch_add(1, Ordering::Relaxed) % 128 == 0
                    && self
                        .disk_pruning
                        .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
                        .is_ok()
                {
                    let prune_dir = thumb_dir.clone();
                    let flag = self.disk_pruning.clone();
                    let spawned = std::thread::Builder::new()
                        .name("thumb-prune".into())
                        .spawn(move || {
                            struct Reset(Arc<AtomicBool>);
                            impl Drop for Reset {
                                fn drop(&mut self) {
                                    self.0.store(false, Ordering::SeqCst);
                                }
                            }
                            let _reset = Reset(flag);
                            prune_thumb_cache_dir(&prune_dir);
                        });
                    if spawned.is_err() {
                        self.disk_pruning.store(false, Ordering::SeqCst);
                    }
                }
                self.covers.lock().put(key, m, b.clone());
            }
            (m, b)
        };
        Reply::bytes(200, mime, data, "public, max-age=86400")
            .header("ETag", etag)
            .header("Vary", "Accept")
    }
}

fn resize(src: &[u8], w: u32, prefer_webp: bool) -> Option<(&'static str, Vec<u8>)> {
    let mut reader = image::ImageReader::new(std::io::Cursor::new(src))
        .with_guessed_format()
        .ok()?;
    let mut limits = image::Limits::default();
    limits.max_alloc = Some(32 * 1024 * 1024);
    limits.max_image_width = Some(4096);
    limits.max_image_height = Some(4096);
    reader.limits(limits);
    let img = reader.decode().ok()?;
    if img.width().max(img.height()) <= w {
        return None;
    }
    let scaled = img.thumbnail(w, w);
    if prefer_webp {
        let mut web = std::io::Cursor::new(Vec::new());
        if scaled.write_to(&mut web, image::ImageFormat::WebP).is_ok() {
            return Some(("image/webp", web.into_inner()));
        }
    }
    let mut out = Vec::new();
    image::codecs::jpeg::JpegEncoder::new_with_quality(&mut out, 85)
        .encode_image(&scaled)
        .ok()?;
    Some(("image/jpeg", out))
}

#[test]
fn bounded_metrics_and_images() {
    let p = Perf::default();
    for i in 0..300 {
        p.record("test", i)
    }
    assert_eq!(p.snapshot()["routes"]["test"]["p95"], 287);
    let mut buf = std::io::Cursor::new(Vec::new());
    image::DynamicImage::new_rgb8(640, 320)
        .write_to(&mut buf, image::ImageFormat::Jpeg)
        .unwrap();
    let (mime_j, v) = resize(buf.get_ref(), 160, false).unwrap();
    assert_eq!(mime_j, "image/jpeg");
    let img = image::load_from_memory(&v).unwrap();
    assert_eq!((img.width(), img.height()), (160, 80));
    let (mime_w, vw) = resize(buf.get_ref(), 160, true).unwrap();
    assert_eq!(mime_w, "image/webp");
    let img_w = image::load_from_memory(&vw).unwrap();
    assert_eq!((img_w.width(), img_w.height()), (160, 80));
    assert!(resize(buf.get_ref(), 1200, false).is_none());
}
