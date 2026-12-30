//! HTTP front end (axum): routes every endpoint of the former `web_player_server.py` handler and
//! the retired relay (`server.py`) onto the engine. Handlers run on the blocking pool (the
//! engine is synchronous and uses long polls) and return transport-neutral `Reply`s that may
//! stream from worker threads.

mod perf;
use crate::audio::{self, StreamCtx};
use crate::auth::{Auth, LoginError, Session, COOKIE_NAME};
use crate::engine::Engine;
use crate::legacy::{self, TidalBroker, TidalError};
use crate::reply::{Body as RBody, Reply};
use crate::streaming::classify_online_track_id;
use crate::text::rx;
use crate::util::{self, ApiError};
use axum::body::Body;
use axum::extract::{ConnectInfo, Request, State};
use axum::http::{HeaderMap, HeaderName, HeaderValue, Method, StatusCode};
use axum::response::Response;
use bytes::Bytes;
use regex::Regex;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, LazyLock};
use std::time::Instant;

static MIRROR_ART: LazyLock<Regex> = LazyLock::new(|| rx(r"^/artwork/m/([A-Za-z0-9_-]{16,40})\.jpg$"));
static RELAY_ART: LazyLock<Regex> = LazyLock::new(|| rx(r"^/artwork/r/([A-Za-z0-9_-]{24})\.jpg$"));
static TRACK_ART: LazyLock<Regex> = LazyLock::new(|| rx(r"^/api/artwork/(-?\d+)$"));
static STREAM: LazyLock<Regex> = LazyLock::new(|| rx(r"^/api/stream/(-?\d+)$"));
static LYRICS_RAW: LazyLock<Regex> = LazyLock::new(|| rx(r"^/api/lyrics/(-?\d+)\.lrc$"));
static WAVEFORM: LazyLock<Regex> = LazyLock::new(|| rx(r"^/api/waveform/(-?\d+)$"));
static SHARE_PAGE: LazyLock<Regex> = LazyLock::new(|| rx(r"^/share/([A-Za-z0-9_-]{12,64})$"));
static SHARE_STREAM: LazyLock<Regex> = LazyLock::new(|| rx(r"^/api/share-stream/([A-Za-z0-9_-]{12,64})/(-?\d+)$"));
static SHARE_ART: LazyLock<Regex> = LazyLock::new(|| rx(r"^/api/share-art/([A-Za-z0-9_-]{12,64})/(-?\d+)$"));

#[derive(Default)]
pub struct Metrics {
    perf: perf::Perf,
    pub requests_total: AtomicU64,
    pub requests_4xx: AtomicU64,
    pub requests_5xx: AtomicU64,
    pub requests_inflight: AtomicU64,
    pub stream_requests: AtomicU64,
    pub stream_cache_hits: AtomicU64,
    pub stream_transcodes: AtomicU64,
    pub stream_direct_302: AtomicU64,
    pub total_latency_ms: AtomicU64,
    pub latency_samples: AtomicU64,
}

impl Metrics {
    fn snapshot(&self) -> Value {
        let total = self.requests_total.load(Ordering::Relaxed);
        let samples = self.latency_samples.load(Ordering::Relaxed);
        let lat = self.total_latency_ms.load(Ordering::Relaxed);
        json!({
            "requestsTotal": total,
            "requests4xx": self.requests_4xx.load(Ordering::Relaxed),
            "requests5xx": self.requests_5xx.load(Ordering::Relaxed),
            "requestsInflight": self.requests_inflight.load(Ordering::Relaxed),
            "avgLatencyMs": if samples > 0 { lat / samples } else { 0 },
            "streamRequests": self.stream_requests.load(Ordering::Relaxed),
            "streamCacheHits": self.stream_cache_hits.load(Ordering::Relaxed),
            "streamTranscodes": self.stream_transcodes.load(Ordering::Relaxed),
            "streamDirect302": self.stream_direct_302.load(Ordering::Relaxed),
        })
    }
}

mod backup;
mod qnap_update;
mod restore;

pub struct AppState {
    pub backup_config: Value,
    pub restore_root: Option<PathBuf>,
    pub eng: Arc<Engine>,
    pub tidal: TidalBroker,
    pub metrics: Metrics,
}

/// One parsed HTTP request.
pub struct Req {
    pub method: Method,
    pub path: String,
    pub raw_query: String,
    pub query: HashMap<String, String>,
    pub headers: HeaderMap,
    pub body: Bytes,
    pub peer: String,
}

impl Req {
    fn h(&self, k: &str) -> &str {
        self.headers.get(k).and_then(|v| v.to_str().ok()).unwrap_or("")
    }
    fn q(&self, k: &str) -> &str {
        self.query.get(k).map(String::as_str).unwrap_or("")
    }
    fn gzip_ok(&self) -> bool {
        self.h("accept-encoding").contains("gzip")
    }
    fn json(&self, status: u16, v: &Value) -> Reply {
        Reply::json(status, v, self.gzip_ok())
    }
    fn err(&self, e: &ApiError) -> Reply {
        let st = if e.status == 0 { 500 } else { e.status };
        self.json(st, &json!({"error": e.message}))
    }
    fn session(&self, auth: &Auth) -> Option<Session> {
        auth.verify(self.h("authorization"), self.h("cookie"))
    }
    pub(crate) fn client_ip(&self) -> String {
        let peer_loopback = self.peer.parse::<std::net::IpAddr>().map(|ip| ip.is_loopback()).unwrap_or(false);
        if peer_loopback {
            let real_ip = self.h("x-real-ip").trim();
            if !real_ip.is_empty() {
                return real_ip.to_string();
            }
            let xff = self.h("x-forwarded-for");
            // Take the rightmost entry appended by the trusted local reverse proxy,
            // preventing clients from spoofing the leftmost X-Forwarded-For value.
            if let Some(last) = xff.rsplit(',').map(str::trim).find(|s| !s.is_empty()) {
                return last.to_string();
            }
        }
        self.peer.clone()
    }
}

fn header_val<'a>(reply: &'a Reply, name: &str) -> &'a str {
    reply.headers.iter().find(|(k, _)| k.eq_ignore_ascii_case(name)).map(|(_, v)| v.as_str()).unwrap_or("")
}

pub async fn handle(State(st): State<Arc<AppState>>, ConnectInfo(peer): ConnectInfo<SocketAddr>, req: Request) -> Response {
    let started = Instant::now();
    let (parts, body) = req.into_parts();
    let method = parts.method.clone();
    let path = parts.uri.path().to_string();
    let peer_ip = if peer.ip().is_loopback() {
        parts
            .headers
            .get("x-real-ip")
            .and_then(|v| v.to_str().ok())
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .or_else(|| {
                parts
                    .headers
                    .get("x-forwarded-for")
                    .and_then(|v| v.to_str().ok())
                    .and_then(|s| s.rsplit(',').map(str::trim).find(|p| !p.is_empty()))
                    .map(str::to_string)
            })
            .unwrap_or_else(|| peer.ip().to_string())
    } else {
        peer.ip().to_string()
    };
    st.metrics.requests_inflight.fetch_add(1, Ordering::Relaxed);
    let download = parts.uri.query().unwrap_or("").split('&').any(|v|matches!(v,"download=1"|"dl=1"));
    let body_cap = match path.as_str() {
        "/device/library-sync" => 16 * 1024 * 1024,
        "/admin/api/restore" | "/admin/api/action" => 8 * 1024 * 1024,
        _ => 4 * 1024 * 1024,
    };
    let reply = match axum::body::to_bytes(body, body_cap).await {
        Ok(bytes) => {
            let raw_query = parts.uri.query().unwrap_or("").to_string();
            let mut query = HashMap::new();
            for (k, v) in url::form_urlencoded::parse(raw_query.as_bytes()) {
                query.entry(k.into_owned()).or_insert_with(|| v.into_owned());
            }
            let r = Req {
                method: parts.method,
                path: path.clone(),
                raw_query,
                query,
                headers: parts.headers,
                body: bytes,
                peer: peer.ip().to_string(),
            };
            let st2 = st.clone();
            tokio::task::spawn_blocking(move || route(&st2, r)).await.unwrap_or_else(|_| Reply::error(500, "内部错误"))
        }
        Err(_) => Reply::error(413, "请求体过大"),
    };
    let status = reply.status;
    let ms = started.elapsed().as_millis() as u64;
    st.metrics.requests_inflight.fetch_sub(1, Ordering::Relaxed);
    st.metrics.requests_total.fetch_add(1, Ordering::Relaxed);
    if path != "/device/poll" {
        st.metrics.total_latency_ms.fetch_add(ms, Ordering::Relaxed);
        st.metrics.latency_samples.fetch_add(1, Ordering::Relaxed);
    }
    if status >= 500 {
        st.metrics.requests_5xx.fetch_add(1, Ordering::Relaxed);
    } else if status >= 400 {
        st.metrics.requests_4xx.fetch_add(1, Ordering::Relaxed);
    }
    let is_stream = path.starts_with("/api/stream/");
    let group = match path.as_str() {
        "/api/mobile-library" => "library",
        "/api/control" => "control",
        "/api/warm-link" => "warm",
        _ if path.starts_with("/artwork/m/") => "artwork",
        _ if is_stream && download => "download",
        _ if is_stream => "play",
        _ => "",
    };
    if !group.is_empty() {st.metrics.perf.record(group,ms);}
    if is_stream {
        st.metrics.stream_requests.fetch_add(1, Ordering::Relaxed);
        let cache_hdr = header_val(&reply, "X-Audio-Cache");
        let transcode_hdr = header_val(&reply, "X-Audio-Transcode");
        let mode_hdr = header_val(&reply, "X-Stream-Mode");
        if cache_hdr.starts_with("HIT") {
            st.metrics.stream_cache_hits.fetch_add(1, Ordering::Relaxed);
        }
        if !transcode_hdr.is_empty() {
            st.metrics.stream_transcodes.fetch_add(1, Ordering::Relaxed);
        }
        if mode_hdr == "direct-302" {
            st.metrics.stream_direct_302.fetch_add(1, Ordering::Relaxed);
        }
        if status >= 500 {
            tracing::error!(method = %method, path = %path, status, ms, ip = %peer_ip, cache = cache_hdr, transcode = transcode_hdr, mode = mode_hdr, "stream");
        } else if status >= 400 {
            tracing::warn!(method = %method, path = %path, status, ms, ip = %peer_ip, cache = cache_hdr, transcode = transcode_hdr, mode = mode_hdr, "stream");
        } else {
            tracing::info!(method = %method, path = %path, status, ms, ip = %peer_ip, cache = cache_hdr, transcode = transcode_hdr, mode = mode_hdr, "stream");
        }
    } else if status >= 500 {
        tracing::error!(method = %method, path = %path, status, ms, ip = %peer_ip, "http");
    } else if status >= 400 {
        tracing::warn!(method = %method, path = %path, status, ms, ip = %peer_ip, "http");
    } else if path == "/health" || path == "/metrics" || path == "/admin/api/metrics" || path == "/device/poll" {
        tracing::debug!(method = %method, path = %path, status, ms, ip = %peer_ip, "http");
    } else {
        tracing::info!(method = %method, path = %path, status, ms, ip = %peer_ip, "http");
    }
    let timing = (is_stream && download && (200..300).contains(&status)).then_some((st,started));
    to_response(reply,timing)
}

fn to_response(r: Reply, timing:Option<(Arc<AppState>,Instant)>) -> Response {
    let mut b = Response::builder().status(StatusCode::from_u16(r.status).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR));
    for (k, v) in &r.headers {
        if let (Ok(name), Ok(val)) = (HeaderName::from_bytes(k.as_bytes()), HeaderValue::from_str(v)) {
            b = b.header(name, val);
        }
    }
    if !r.has_header("x-content-type-options") {
        b = b.header("X-Content-Type-Options", "nosniff");
    }
    if !r.has_header("x-frame-options") {
        b = b.header("X-Frame-Options", "SAMEORIGIN");
    }
    if !r.has_header("referrer-policy") {
        b = b.header("Referrer-Policy", "strict-origin-when-cross-origin");
    }
    let body = match r.body {
        RBody::Empty => Body::empty(),
        RBody::Bytes(v) => Body::from(v),
        RBody::Stream(rx) => Body::from_stream(futures_util::stream::unfold((rx,timing), |(mut rx,mut timing)| async move {
            let item=rx.recv().await?;
            if matches!(&item,Ok(data) if !data.is_empty()) {
                if let Some((state,start))=timing.take() {
                    state.metrics.perf.record("firstByte",start.elapsed().as_millis() as u64);
                }
            }
            Some((item,(rx,timing)))
        })),
    };
    b.body(body).unwrap_or_else(|_| Response::new(Body::empty()))
}

fn mcp_reply(status: u16, data: Option<&Value>) -> Reply {
    let mut r = Reply::new(status)
        .header("Access-Control-Allow-Origin", "*")
        .header("Access-Control-Allow-Headers", "Content-Type, Authorization, Mcp-Session-Id, MCP-Protocol-Version")
        .header("Access-Control-Allow-Methods", "POST, GET, DELETE, OPTIONS")
        .header("Cache-Control", "no-store");
    match data {
        None => r.header("Content-Length", "0"),
        Some(v) => {
            let raw = serde_json::to_vec(v).unwrap_or_default();
            r = r.header("Content-Type", "application/json; charset=utf-8").header("Content-Length", raw.len().to_string());
            r.with_body(RBody::Bytes(raw))
        }
    }
}

fn tidal_err(e: TidalError) -> Reply {
    Reply::json(e.status, &json!({"error": e.code, "message": e.message}), false)
}

fn read(p: &Path) -> Option<Vec<u8>> {
    std::fs::read(p).ok()
}

/// Keep `ext_art_cache` bounded (max 1,500 files / 128 MiB), pruned asynchronously on every 64th write.
fn prune_ext_art_cache(dir: &Path) {
    static WRITES: AtomicU64 = AtomicU64::new(0);
    if WRITES.fetch_add(1, Ordering::Relaxed) % 64 != 0 {
        return;
    }
    let dir = dir.to_path_buf();
    std::thread::spawn(move || {
        const MAX_FILES: usize = 1500;
        const MAX_BYTES: u64 = 128 * 1024 * 1024;
        let Ok(rd) = std::fs::read_dir(&dir) else { return };
        let mut entries: Vec<(PathBuf, u64, std::time::SystemTime)> = rd
            .flatten()
            .filter_map(|e| {
                let md = e.metadata().ok()?;
                md.is_file().then(|| {
                    (
                        e.path(),
                        md.len(),
                        md.modified().unwrap_or(std::time::SystemTime::UNIX_EPOCH),
                    )
                })
            })
            .collect();
        let mut total: u64 = entries.iter().map(|e| e.1).sum();
        if entries.len() <= MAX_FILES && total <= MAX_BYTES {
            return;
        }
        entries.sort_by_key(|e| e.2);
        let mut count = entries.len();
        for (p, sz, _) in entries {
            if count <= MAX_FILES && total <= MAX_BYTES {
                break;
            }
            if std::fs::remove_file(&p).is_ok() {
                count = count.saturating_sub(1);
                total = total.saturating_sub(sz);
            }
        }
    });
}

fn replace_once(hay: &[u8], from: &[u8], to: &[u8]) -> Vec<u8> {
    match hay.windows(from.len()).position(|w| w == from) {
        Some(i) => [&hay[..i], to, &hay[i + from.len()..]].concat(),
        None => hay.to_vec(),
    }
}

fn contains(hay: &[u8], needle: &[u8]) -> bool {
    hay.windows(needle.len()).any(|w| w == needle)
}

fn mime_of(p: &Path) -> String {
    mime_guess::from_path(p).first().map(|m| m.essence_str().to_string()).unwrap_or_else(|| "application/octet-stream".into())
}

fn under(root: &Path, rel: &str) -> Option<PathBuf> {
    if rel.is_empty() || rel.contains("..") || rel.starts_with('/') {
        return None;
    }
    let root = root.canonicalize().ok()?;
    let cand = root.join(rel).canonicalize().ok()?;
    (cand.starts_with(&root) && cand.is_file()).then_some(cand)
}

fn ota(st: &AppState, r: &Req, head: bool) -> Reply {
    let relay = &st.eng.relay;
    if r.path.ends_with(".json") || r.path.ends_with("/latest") {
        return match relay.latest_release_manifest() {
            Some(m) => r.json(200, &m),
            None => r.json(404, &json!({"error": "暂无已发布的 Android 安装包"})),
        };
    }
    let Some(apk) = relay.resolve_apk_file(r.q("version"), r.q("sha256")) else { return r.json(404, &json!({"error": "安装包不存在"})) };
    let size = std::fs::metadata(&apk).map(|m| m.len()).unwrap_or(0);
    let name = apk.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
    let base = Reply::new(200)
        .header("Content-Type", "application/vnd.android.package-archive")
        .header("Content-Length", size.to_string())
        .header("Content-Disposition", format!("attachment; filename=\"{name}\""))
        .header("Cache-Control", "public, max-age=3600");
    if head {
        return base;
    }
    let (s, tx) = Reply::stream(200);
    std::thread::spawn(move || {
        use std::io::Read;
        if let Ok(mut f) = std::fs::File::open(&apk) {
            let mut buf = vec![0u8; 262_144];
            while let Ok(n) = f.read(&mut buf) {
                if n == 0 || !tx.send(&buf[..n]) {
                    break;
                }
            }
        }
    });
    base.with_body(s.body)
}

struct CachedHtml {
    etag: String,
    raw: Vec<u8>,
    gz: Vec<u8>,
}

type HtmlCacheKey = (PathBuf, u64, Option<std::time::SystemTime>, Vec<u8>, bool);

static PAGE_HTML_CACHE: LazyLock<parking_lot::Mutex<HashMap<HtmlCacheKey, CachedHtml>>> =
    LazyLock::new(|| parking_lot::Mutex::new(HashMap::new()));

fn etag_matches(header_val: &str, etag: &str) -> bool {
    header_val.split(',').any(|t| {
        let t = t.trim();
        t == "*" || t == etag
    })
}

fn page_html(st: &AppState, r: &Req, marker: &[u8], head: bool) -> Reply {
    let path = st.eng.assets_dir.join("index.html");
    let Ok(meta) = std::fs::metadata(&path) else {
        return r.json(404, &json!({"error": "Not found"}));
    };
    let len = meta.len();
    let mtime = meta.modified().ok();
    let locked = r.session(&st.eng.auth).is_none();
    let key: HtmlCacheKey = (path.clone(), len, mtime, marker.to_vec(), locked);
    let (etag, raw_len, use_gz, body) = {
        let mut cache = PAGE_HTML_CACHE.lock();
        if !cache.contains_key(&key) {
            let Ok(mut html) = std::fs::read(&path) else {
                return r.json(404, &json!({"error": "Not found"}));
            };
            let attr_space = [b"<html ".as_ref(), marker, b" "].concat();
            html = replace_once(&html, b"<html ", &attr_space);
            if !contains(&html, marker) {
                html = replace_once(&html, b"<html>", &[b"<html ".as_ref(), marker, b">"].concat());
            }
            if locked {
                html = replace_once(&html, b"<body>", b"<body class=\"cloud-locked\">");
                html = replace_once(&html, b"id=\"adminPanel\" hidden", b"id=\"adminPanel\"");
            }
            let etag = format!("W/\"{}\"", &util::sha256_hex(&html)[..16]);
            let gz = util::gzip_bytes(&html);
            if cache.len() >= 16 {
                cache.clear();
            }
            cache.insert(key.clone(), CachedHtml { etag, raw: html, gz });
        }
        let c = cache.get(&key).unwrap();
        if etag_matches(r.h("if-none-match"), &c.etag) {
            return Reply::new(304)
                .header("ETag", c.etag.clone())
                .header("Vary", "Accept-Encoding")
                .header("Cache-Control", "private, no-cache");
        }
        let use_gz = r.gzip_ok() && !head;
        let body = if head {
            Vec::new()
        } else if use_gz {
            c.gz.clone()
        } else {
            c.raw.clone()
        };
        (c.etag.clone(), c.raw.len(), use_gz, body)
    };
    if head {
        return Reply::new(200)
            .header("Content-Type", "text/html; charset=utf-8")
            .header("ETag", etag)
            .header("Vary", "Accept-Encoding")
            .header("Cache-Control", "private, no-cache")
            .header("Content-Length", raw_len.to_string());
    }
    if use_gz {
        return Reply::new(200)
            .header("Content-Type", "text/html; charset=utf-8")
            .header("Content-Encoding", "gzip")
            .header("ETag", etag)
            .header("Vary", "Accept-Encoding")
            .header("Cache-Control", "private, no-cache")
            .header("Content-Length", body.len().to_string())
            .with_body(RBody::Bytes(body));
    }
    Reply::bytes(200, "text/html; charset=utf-8", body, "private, no-cache")
        .header("ETag", etag)
        .header("Vary", "Accept-Encoding")
}

fn gz_bytes(r: &Req, ctype: &str, raw: Vec<u8>, cache: &str, head: bool) -> Reply {
    if r.gzip_ok() && !head {
        let gz = util::gzip_bytes(&raw);
        return Reply::new(200)
            .header("Content-Type", ctype)
            .header("Content-Encoding", "gzip")
            .header("Vary", "Accept-Encoding")
            .header("Cache-Control", cache)
            .header("Content-Length", gz.len().to_string())
            .with_body(RBody::Bytes(gz));
    }
    Reply::bytes(200, ctype, raw, cache).header("Vary", "Accept-Encoding")
}

struct CachedAsset {
    path: PathBuf,
    len: u64,
    mtime: Option<std::time::SystemTime>,
    etag: String,
    raw: Vec<u8>,
    gz: Vec<u8>,
}

static APP_JS_CACHE: LazyLock<parking_lot::Mutex<Option<CachedAsset>>> =
    LazyLock::new(|| parking_lot::Mutex::new(None));

fn serve_cached_js(r: &Req, path: &Path, head: bool) -> Reply {
    let Ok(meta) = std::fs::metadata(path) else {
        return r.json(404, &json!({"error": "Not found"}));
    };
    let len = meta.len();
    let mtime = meta.modified().ok();
    let (etag, use_gz, body) = {
        let mut slot = APP_JS_CACHE.lock();
        let hit = slot
            .as_ref()
            .is_some_and(|c| c.path == path && c.len == len && c.mtime == mtime);
        if !hit {
            let Ok(raw) = std::fs::read(path) else {
                return r.json(404, &json!({"error": "Not found"}));
            };
            let etag = format!("W/\"{}\"", &util::sha256_hex(&raw)[..16]);
            let gz = util::gzip_bytes(&raw);
            *slot = Some(CachedAsset {
                path: path.to_path_buf(),
                len,
                mtime,
                etag,
                raw,
                gz,
            });
        }
        let c = slot.as_ref().unwrap();
        if r.h("if-none-match") == c.etag {
            return Reply::new(304)
                .header("ETag", c.etag.clone())
                .header("Vary", "Accept-Encoding")
                .header("Cache-Control", "no-cache");
        }
        let use_gz = r.gzip_ok() && !head;
        let bytes = if head {
            Vec::new()
        } else if use_gz {
            c.gz.clone()
        } else {
            c.raw.clone()
        };
        (c.etag.clone(), use_gz, bytes)
    };
    if head {
        return Reply::new(200)
            .header("Content-Type", "application/javascript; charset=utf-8")
            .header("ETag", etag)
            .header("Vary", "Accept-Encoding")
            .header("Cache-Control", "no-cache")
            .header("Content-Length", len.to_string());
    }
    if use_gz {
        return Reply::new(200)
            .header("Content-Type", "application/javascript; charset=utf-8")
            .header("Content-Encoding", "gzip")
            .header("ETag", etag)
            .header("Vary", "Accept-Encoding")
            .header("Cache-Control", "no-cache")
            .header("Content-Length", body.len().to_string())
            .with_body(RBody::Bytes(body));
    }
    Reply::bytes(200, "application/javascript; charset=utf-8", body, "no-cache")
        .header("ETag", etag)
        .header("Vary", "Accept-Encoding")
}

fn check_mcp(st: &AppState, r: &Req) -> Option<crate::mcp::McpAccess> {
    let a = r.h("authorization").trim();
    let mut tok = if a.len() > 7 && a[..7].eq_ignore_ascii_case("bearer ") { a[7..].trim().to_string() } else { String::new() };
    if tok.is_empty() {
        tok = r.q("token").trim().to_string();
    }
    if tok.is_empty() {
        return None;
    }
    if util::ct_eq(&tok, &st.eng.mcp_token.lock()) || util::ct_eq(&tok, &st.eng.pair_token) {
        return Some(crate::mcp::McpAccess::Admin);
    }
    if util::ct_eq(&tok, &st.eng.mcp_readonly_token.lock()) {
        return Some(crate::mcp::McpAccess::ReadOnly);
    }
    None
}

pub fn route(st: &AppState, r: Req) -> Reply {
    let head = r.method == Method::HEAD;
    let reply = match r.method {
        Method::OPTIONS => {
            if r.path == "/mcp" || r.path == "/mcp/" {
                mcp_reply(204, None)
            } else {
                Reply::new(204).header("Content-Length", "0")
            }
        }
        Method::DELETE => {
            if r.path == "/mcp" || r.path == "/mcp/" {
                if check_mcp(st, &r).is_none() {
                    mcp_reply(401, Some(&json!({"error": "Unauthorized: invalid or missing MCP token"})))
                } else {
                    mcp_reply(200, Some(&json!({"ok": true})))
                }
            } else {
                r.json(404, &json!({"error": "Not found"}))
            }
        }
        Method::POST => post(st, &r),
        Method::GET | Method::HEAD => get(st, &r, head),
        _ => r.json(405, &json!({"error": "Method not allowed"})),
    };
    if head {
        reply.head_only()
    } else {
        reply
    }
}

fn process_memory_stats() -> Value {
    let mut vm_peak_kb = 0u64;
    let mut vm_rss_kb = 0u64;
    let mut rss_anon_kb = 0u64;
    let mut rss_file_kb = 0u64;
    let mut vm_swap_kb = 0u64;
    let mut threads = 0u64;
    if let Ok(text) = std::fs::read_to_string("/proc/self/status") {
        for line in text.lines() {
            let Some((k, rest)) = line.split_once(':') else { continue };
            let val: u64 = rest.split_whitespace().next().and_then(|s| s.parse().ok()).unwrap_or(0);
            match k {
                "VmPeak" => vm_peak_kb = val,
                "VmRSS" => vm_rss_kb = val,
                "RssAnon" => rss_anon_kb = val,
                "RssFile" => rss_file_kb = val,
                "VmSwap" => vm_swap_kb = val,
                "Threads" => threads = val,
                _ => {}
            }
        }
    }
    let open_fds = std::fs::read_dir("/proc/self/fd").map(|rd| rd.count() as u64).unwrap_or(0);
    json!({
        "rssBytes": vm_rss_kb * 1024,
        "rssAnonBytes": rss_anon_kb * 1024,
        "rssFileBytes": rss_file_kb * 1024,
        "vmPeakBytes": vm_peak_kb * 1024,
        "swapBytes": vm_swap_kb * 1024,
        "threads": threads,
        "openFds": open_fds,
    })
}

fn is_direct_loopback(r: &Req) -> bool {
    (r.peer == "127.0.0.1" || r.peer == "::1") && r.h("x-forwarded-for").is_empty() && r.h("x-real-ip").is_empty()
}

fn metrics_reply(st: &AppState, r: &Req) -> Reply {
    if !is_direct_loopback(r) {
        if let Err(rep) = admin(st, r) {
            return rep;
        }
    }
    let uptime = (util::now_f64() - st.eng.started_at).max(0.0) as u64;
    let mem = process_memory_stats();
    let http = st.metrics.snapshot();
    let engine = st.eng.runtime_stats();
    if r.q("format") == "prom" || (r.h("accept").contains("text/plain") && !r.h("accept").contains("application/json")) {
        let out = format!(
            concat!(
                "# TYPE listening_room_build_info gauge\nlistening_room_build_info{{version=\"{}\",git_sha=\"{}\"}} 1\n",
                "# TYPE listening_room_uptime_seconds gauge\nlistening_room_uptime_seconds {}\n",
                "# TYPE listening_room_process_rss_bytes gauge\nlistening_room_process_rss_bytes {}\n",
                "# TYPE listening_room_process_rss_anon_bytes gauge\nlistening_room_process_rss_anon_bytes {}\n",
                "# TYPE listening_room_process_threads gauge\nlistening_room_process_threads {}\n",
                "# TYPE listening_room_process_open_fds gauge\nlistening_room_process_open_fds {}\n",
                "# TYPE listening_room_http_requests_total counter\nlistening_room_http_requests_total {}\n",
                "# TYPE listening_room_http_requests_4xx_total counter\nlistening_room_http_requests_4xx_total {}\n",
                "# TYPE listening_room_http_requests_5xx_total counter\nlistening_room_http_requests_5xx_total {}\n",
                "# TYPE listening_room_http_requests_inflight gauge\nlistening_room_http_requests_inflight {}\n",
                "# TYPE listening_room_stream_requests_total counter\nlistening_room_stream_requests_total {}\n",
                "# TYPE listening_room_stream_cache_hits_total counter\nlistening_room_stream_cache_hits_total {}\n",
                "# TYPE listening_room_stream_transcodes_total counter\nlistening_room_stream_transcodes_total {}\n",
                "# TYPE listening_room_active_streams gauge\nlistening_room_active_streams {}\n",
                "# TYPE listening_room_audio_cache_jobs gauge\nlistening_room_audio_cache_jobs {}\n",
                "# TYPE listening_room_sessions gauge\nlistening_room_sessions {}\n",
                "# TYPE listening_room_relay_devices_online gauge\nlistening_room_relay_devices_online {}\n"
            ),
            crate::BUILD_VERSION,
            crate::BUILD_GIT_SHA,
            uptime,
            util::i(&mem, "rssBytes", 0),
            util::i(&mem, "rssAnonBytes", 0),
            util::i(&mem, "threads", 0),
            util::i(&mem, "openFds", 0),
            util::i(&http, "requestsTotal", 0),
            util::i(&http, "requests4xx", 0),
            util::i(&http, "requests5xx", 0),
            util::i(&http, "requestsInflight", 0),
            util::i(&http, "streamRequests", 0),
            util::i(&http, "streamCacheHits", 0),
            util::i(&http, "streamTranscodes", 0),
            util::i(&engine, "activeStreams", 0),
            util::i(&engine, "audioCacheJobs", 0),
            util::i(&engine, "sessions", 0),
            util::i(&engine, "relayOnline", 0),
        );
        return Reply::bytes(200, "text/plain; version=0.0.4; charset=utf-8", out.into_bytes(), "no-store");
    }
    r.json(200, &json!({
        "ok": true,
        "build": {
            "version": crate::BUILD_VERSION,
            "gitSha": crate::BUILD_GIT_SHA,
        },
        "uptimeSecs": uptime,
        "performance": st.metrics.perf.snapshot(),
        "disk": audio::cache_disk(&st.eng.cache.cache_dir).map(|(total,free,reserve)| json!({"total":total,"free":free,"reserve":reserve})),
        "memory": mem,
        "http": http,
        "engine": engine,
    }))
}

fn get(st: &AppState, r: &Req, head: bool) -> Reply {
    let eng = &st.eng;
    let path = r.path.as_str();
    if path == "/mcp" || path == "/mcp/" {
        let Some(access) = check_mcp(st, r) else {
            return mcp_reply(401, Some(&json!({"error": "Unauthorized: pass Authorization: Bearer <token> or ?token=<token>"})));
        };
        if r.h("accept").contains("text/event-stream") {
            return Reply::new(405).header("Allow", "POST, DELETE, OPTIONS").header("Access-Control-Allow-Origin", "*").header("Content-Length", "0");
        }
        let tools = crate::mcp::tools_for_access(access);
        let resources = crate::mcp::resources();
        return mcp_reply(200, Some(&json!({
            "name": "listening-room-web",
            "version": crate::BUILD_VERSION,
            "access": access.as_str(),
            "protocol": "MCP Streamable HTTP (JSON-RPC 2.0)",
            "toolsCount": tools.len(),
            "resourcesCount": resources.len(),
            "tools": tools.iter().map(|t| t["name"].clone()).collect::<Vec<_>>(),
            "resources": resources.iter().map(|res| res["uri"].clone()).collect::<Vec<_>>(),
        })));
    }
    match path {
        "/health" => {
            let reply = r
                .json(200, &json!({"ok": true}))
                .header("X-Server-Version", format!("{}-{}", crate::BUILD_VERSION, crate::BUILD_GIT_SHA));
            let id = r.h("x-restore-id");
            if id.len()==32 && eng.store.data_dir.file_name().and_then(|p|p.to_str())==Some(&format!(".lr-version-{id}")) {
                return reply.header("X-Restore-Active", "1");
            }
            return reply;
        }
        "/metrics" | "/admin/api/metrics" => return metrics_reply(st, r),
        "/admin/api/full-backup" => {
            if head {
                return Reply::error(405, "Method not allowed");
            }
            let Some((qnap, filename, username)) = backup::take_ticket(r.q("ticket")) else {
                return Reply::error(403, "备份下载票据无效或已过期，请重新输入管理员密码发起备份");
            };
            eng.logs.add("INFO", "backup", "通过一次性票据开始流式下载完整备份", &username);
            return backup::download_named(st, qnap, Some(&filename));
        }
        "/updates/android/latest.json" | "/updates/android/apk" => return ota(st, r, head),
        _ if path.starts_with("/updates/qnap/") => return qnap_update::release(&eng.relay.releases, path, head),
        "/device/android/latest" | "/device/android/apk" => {
            return match eng.relay.device_for_token(r.h("x-device-id"), r.h("authorization")) {
                Ok(d) if d.platform == "android" => ota(st, r, head),
                Ok(_) => r.json(403, &json!({"error": "仅限 Android 设备访问"})),
                Err(e) => r.err(&e),
            };
        }
        "/classic" | "/classic/" => return page_html(st, r, b"data-web-player=\"1\"", head),
        "/" | "/index.html" | "/remote" | "/remote/" => return page_html(st, r, b"data-unified=\"1\"", head),
        "/room.webp" => {
            let p = eng.assets_dir.join("room.webp");
            let p = if p.is_file() { p } else { eng.assets_dir.join("../../res/drawable-nodpi/listening_room.webp") };
            if let Some(b) = read(&p) {
                return Reply::bytes(200, "image/webp", b, "public, max-age=86400");
            }
        }
        path if path.starts_with("/classical/portraits/") => {
            let file = &path["/classical/portraits/".len()..];
            let portrait = file.strip_suffix(".jpg").map(|key| (key, "image/jpeg"))
                .or_else(|| file.strip_suffix(".png").map(|key| (key, "image/png")));
            if let Some((key, mime)) = portrait {
                if (1..=40).contains(&key.len()) && key.bytes().all(|b| b.is_ascii_lowercase() || b == b'_') {
                    let deployed = eng.assets_dir.join("portraits").join(file);
                    let source = eng.assets_dir.join("../classical/portraits").join(file);
                    if let Some(image) = read(&deployed).or_else(|| read(&source)) {
                        return Reply::bytes(200, mime, image, "public, max-age=86400");
                    }
                }
            }
            return r.json(404, &json!({"error": "Not found"}));
        }
        "/app.js" => return serve_cached_js(r, &eng.assets_dir.join("app.js"), head),
        "/manifest.webmanifest" => {
            let manifest = json!({
                "name": "听音室 · Listening Room",
                "short_name": "听音室",
                "description": "Hi-Fi 无损音乐听音室 · 跨端控制与曲库策展",
                "start_url": "/",
                "scope": "/",
                "display": "standalone",
                "background_color": "#0d0f14",
                "theme_color": "#0d0f14",
                "orientation": "any",
                "icons": [
                    { "src": "/icon-192.svg", "sizes": "192x192", "type": "image/svg+xml", "purpose": "any maskable" },
                    { "src": "/icon-512.svg", "sizes": "512x512", "type": "image/svg+xml", "purpose": "any maskable" }
                ]
            });
            return Reply::bytes(200, "application/manifest+json; charset=utf-8", manifest.to_string().into_bytes(), "public, max-age=3600");
        }
        "/icon-192.svg" | "/icon-512.svg" => {
            let svg = r##"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512">
  <defs>
    <radialGradient id="bg" cx="35%" cy="28%" r="75%">
      <stop offset="0%" stop-color="#1d222d"/>
      <stop offset="100%" stop-color="#0b0d12"/>
    </radialGradient>
    <linearGradient id="gold" x1="0%" y1="0%" x2="100%" y2="100%">
      <stop offset="0%" stop-color="#f0ca86"/>
      <stop offset="55%" stop-color="#d4a359"/>
      <stop offset="100%" stop-color="#9e6d24"/>
    </linearGradient>
  </defs>
  <rect width="512" height="512" rx="112" fill="url(#bg)"/>
  <circle cx="256" cy="256" r="176" fill="none" stroke="url(#gold)" stroke-width="10" opacity="0.28"/>
  <circle cx="256" cy="256" r="136" fill="none" stroke="url(#gold)" stroke-width="4" opacity="0.22"/>
  <g fill="url(#gold)">
    <rect x="136" y="216" width="22" height="80" rx="11"/>
    <rect x="176" y="168" width="22" height="176" rx="11"/>
    <rect x="216" y="128" width="22" height="256" rx="11"/>
    <rect x="256" y="182" width="22" height="148" rx="11"/>
    <rect x="296" y="144" width="22" height="224" rx="11"/>
    <rect x="336" y="196" width="22" height="120" rx="11"/>
  </g>
</svg>"##;
            return Reply::bytes(200, "image/svg+xml; charset=utf-8", svg.as_bytes().to_vec(), "public, max-age=86400");
        }
        "/sw.js" => {
            let sw = r#"const CACHE = 'lr-shell-v1';
self.addEventListener('install', e => { self.skipWaiting(); });
self.addEventListener('activate', e => {
  e.waitUntil(caches.keys().then(ks => Promise.all(ks.filter(k => k !== CACHE).map(k => caches.delete(k)))).then(() => self.clients.claim()));
});
self.addEventListener('fetch', e => {
  const req = e.request;
  if (req.method !== 'GET') return;
  const u = new URL(req.url);
  if (u.pathname.startsWith('/api/') || u.pathname.startsWith('/admin') || u.pathname.startsWith('/artwork/') || req.headers.has('range')) return;
  if (u.pathname === '/icon-192.svg' || u.pathname === '/icon-512.svg' || u.pathname === '/room.webp') {
    e.respondWith(caches.open(CACHE).then(c => c.match(req).then(m => m || fetch(req).then(res => { if (res.ok) c.put(req, res.clone()); return res; }))));
  }
});
"#;
            return Reply::bytes(200, "application/javascript; charset=utf-8", sw.as_bytes().to_vec(), "no-cache");
        }
        "/app" | "/app/" => {
            return Reply::new(302)
                .header("Location", "/")
                .header("Cache-Control", "no-store");
        }
        "/admin" | "/admin/" => {
            let dist = eng.admin_assets_dir.join("dist/index.html");
            let p = if dist.is_file() { dist } else { eng.admin_assets_dir.join("index.html") };
            return match read(&p) {
                Some(b) => Reply::bytes(200, "text/html; charset=utf-8", b, "no-cache"),
                None => r.json(404, &json!({"error": "管理后台静态资源未找到"})),
            };
        }
        "/admin/admin.css" | "/admin/admin.js" => {
            let f = path.rsplit('/').next().unwrap_or("");
            let ct = if f.ends_with(".css") { "text/css; charset=utf-8" } else { "application/javascript; charset=utf-8" };
            return match read(&eng.admin_assets_dir.join(f)) {
                Some(b) => Reply::bytes(200, ct, b, "no-cache"),
                None => r.json(404, &json!({"error": "Not found"})),
            };
        }
        "/admin/sound" => return Reply::bytes(200, "text/html; charset=utf-8", include_bytes!("server/sound.html").to_vec(), "no-store")
            .header("X-Frame-Options","DENY"),
        "/admin/api/sound" => {
            if let Err(rep)=admin(st,r) {return rep}
            return match eng.store.sound_admin(None,eng) {
                Ok(v)=>r.json(200,&v), Err(e)=>r.err(&e)
            };
        }
        "/admin/api/qnap-update" => return qnap_update::handle(st, r, None),
        "/admin/api/overview" => {
            return match admin(st, r) {
                Ok(s) => r.json(200, &eng.build_admin_overview(&s.username)),
                Err(rep) => rep,
            }
        }
        "/account/me" => {
            return match web_auth(st, r) {
                Ok(s) => r.json(200, &json!({"username": s.username, "id": s.id, "role": s.role, "isAdmin": s.is_admin, "permissions": s.permissions})),
                Err(rep) => rep,
            }
        }
        "/account/bootstrap" => {
            let s = r.session(&eng.auth);
            let streaming = match &s {
                Some(sess) => eng.hub.shared_status_for(sess.is_admin, &sess.permissions),
                None => json!({"tidal": false, "qobuz": false, "netease": false}),
            };
            return r.json(200, &json!({
                "needsSetup": !eng.auth.has_local_users(), "authenticated": s.is_some(),
                "username": s.as_ref().map(|s| s.username.clone()).unwrap_or_default(),
                "role": s.as_ref().map(|s| s.role.clone()).unwrap_or_default(),
                "isAdmin": s.as_ref().map(|s| s.is_admin).unwrap_or(false),
                "permissions": s.map(|s| Value::Object(s.permissions)).unwrap_or_else(|| Value::Object(Auth::default_permissions(false))),
                "streaming": streaming,
                "registration": eng.auth.public_registration_info(),
            }));
        }
        "/auth/tidal/browser/callback" => {
            let ok = st.tidal.browser_callback(r.query.get("state").map(String::as_str), r.query.get("code").map(String::as_str), r.query.get("error").map(|e| !e.is_empty()).unwrap_or(false));
            return Reply::new(303)
                .header("Location", format!("/auth/tidal/browser/complete?result={}", if ok { "ok" } else { "error" }))
                .header("Cache-Control", "no-store")
                .header("Referrer-Policy", "no-referrer")
                .header("Content-Length", "0");
        }
        "/auth/tidal/browser/complete" => {
            return Reply::bytes(200, "text/html; charset=utf-8", legacy::browser_complete_page(r.q("result") == "ok").into_bytes(), "no-store");
        }
        _ => {}
    }
    if path.starts_with(legacy::NETEASE_PREFIX) {
        let mut session_owned: Option<String> = r
            .headers
            .get("x-netease-session")
            .and_then(|v| v.to_str().ok())
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty());
        let proof = r.headers.get("x-netease-qr-proof").and_then(|v| v.to_str().ok());
        // Cloud-shared NetEase fallback: if caller did not pass its own X-Netease-Session
        // and authenticates with a player account allowed to use NetEase, use the server's shared session.
        if session_owned.is_none() && !path.contains("/login/") {
            if let Some(s) = r.session(&eng.auth) {
                if s.is_admin || s.perm("allowNetease") {
                    let shared = eng.hub.netease_shared_session();
                    if !shared.is_empty() {
                        session_owned = Some(shared);
                    }
                }
            }
        }
        return match st.eng.hub.netease.fetch(path, &r.raw_query, session_owned.as_deref(), proof) {
            Ok(v) => r.json(200, &v),
            Err((s, m)) => r.json(s, &json!({"error": m})),
        };
    }
    if path.starts_with("/admin/assets/") {
        let rel = &path["/admin/assets/".len()..];
        let Some(p) = under(&eng.admin_assets_dir.join("dist/assets"), rel) else { return r.json(404, &json!({"error": "Not found"})) };
        let mut ct = mime_of(&p);
        if ct.starts_with("text/") || ct.contains("javascript") || ct.contains("json") {
            ct.push_str("; charset=utf-8");
        }
        let raw = read(&p).unwrap_or_default();
        let compressible = ["javascript", "css", "svg", "json"].iter().any(|k| ct.contains(k));
        if raw.len() > 1024 && compressible {
            return gz_bytes(r, &ct, raw, "public, max-age=31536000, immutable", head);
        }
        return Reply::bytes(200, &ct, raw, "public, max-age=31536000, immutable");
    }
    // Mirror album covers use an unguessable HMAC token (`art_secret`), so image/MediaSession loaders
    // without Cookie/Bearer headers can fetch them directly.
    if let Some(c) = MIRROR_ART.captures(path) {
        if r.q("raw") == "1" {
            if let Some((b, mime)) = eng.store.fetch_raw_artwork_by_token(&c[1]) {
                return Reply::bytes(200, mime, b, "public, max-age=86400");
            }
            // Remote devices provide only the relay JPEG, even in the enlarged viewer.
        }
        let b = eng.store.fetch_artwork_by_token(&c[1]).or_else(|| eng.relay.fetch_mirror_artwork(&c[1]));
        return match b {
            Some(b) => st.metrics.perf.cover(r, &c[1], b, &eng.store.data_dir),
            None => Reply::bytes(404, "text/plain", b"no cover".to_vec(), "no-store"),
        };
    }
    if let Some(c) = SHARE_PAGE.captures(path) {
        return render_share_page(eng, &c[1]);
    }
    if let Some(c) = SHARE_ART.captures(path) {
        let tok = &c[1];
        let tid: i64 = c[2].parse().unwrap_or(0);
        let allowed = eng.store.get_share_link(tok).map(|s| {
            util::as_arr(s.get("trackIds")).iter().any(|v| v.as_i64() == Some(tid))
        }).unwrap_or(false);
        if !allowed {
            return Reply::bytes(404, "text/plain", b"not found".to_vec(), "no-store");
        }
        return match eng.store.fetch_artwork_by_track(tid) {
            Some(b) => st.metrics.perf.cover(r, &format!("sa-{tid}"), b, &eng.store.data_dir),
            None => Reply::bytes(404, "text/plain", b"no cover".to_vec(), "public, max-age=120"),
        };
    }
    if let Some(c) = SHARE_STREAM.captures(path) {
        let tok = &c[1];
        let tid: i64 = c[2].parse().unwrap_or(0);
        let allowed = eng.store.get_share_link(tok).map(|s| {
            util::as_arr(s.get("trackIds")).iter().any(|v| v.as_i64() == Some(tid))
        }).unwrap_or(false);
        if !allowed {
            return Reply::bytes(403, "text/plain", b"share expired or forbidden".to_vec(), "no-store");
        }
        let ctx = StreamCtx {
            range: r.headers.get("range").and_then(|v| v.to_str().ok()).map(String::from),
            head,
            user_agent: r.h("user-agent").to_string(),
            https: r.h("x-forwarded-proto").eq_ignore_ascii_case("https"),
            query: r.query.clone(),
        };
        if ctx.is_playback() {
            eng.store.note_playback();
        }
        return if tid > 0 {
            let e2 = eng.clone();
            audio::handle_online_stream(&eng.hub, &eng.cache, tid, 3, &ctx, &move |bd, sr, l| e2.badge_track(tid, bd, sr, l))
        } else {
            audio::handle_local_stream(&eng.store, &eng.cache, tid, 3, &ctx, false)
        };
    }
    if path.starts_with("/api/") || path.starts_with("/artwork/") {
        return api_get(st, r, head);
    }
    let rel = path.trim_start_matches('/');
    if let Some(p) = under(&eng.assets_dir, rel) {
        return Reply::bytes(200, &mime_of(&p), read(&p).unwrap_or_default(), "public, max-age=3600");
    }
    r.json(404, &json!({"error": "Not found"}))
}

fn render_share_page(eng: &Arc<Engine>, token: &str) -> Reply {
    let Some(share) = eng.store.get_share_link(token) else {
        let html = r#"<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>试听链接已失效 · 听音室</title><style>body{margin:0;min-height:100vh;display:grid;place-items:center;background:#090c10;color:#e6edf3;font-family:system-ui,-apple-system,sans-serif}.box{padding:32px;border-radius:18px;border:1px solid rgba(212,163,89,.26);background:#12171f;max-width:420px;text-align:center}h2{margin:0 0 10px;color:#d4a359}p{margin:0;color:#8b949e;font-size:14px;line-height:1.6}</style></head><body><div class="box"><h2>试听链接已过期或已撤销</h2><p>该私密试听分享链接已超过有效时长或被主人关闭。</p></div></body></html>"#;
        return Reply::bytes(404, "text/html; charset=utf-8", html.as_bytes().to_vec(), "no-store");
    };
    let ids: Vec<i64> = util::as_arr(share.get("trackIds")).iter().filter_map(|v| v.as_i64()).collect();
    let tracks: Vec<Value> = ids
        .iter()
        .map(|&tid| {
            let tr = eng.store.get_remote_track(tid);
            json!({
                "id": tid,
                "title": tr.as_ref().map(|t| util::s(t, "title")).unwrap_or_else(|| format!("曲目 #{tid}")),
                "artist": tr.as_ref().map(|t| util::s(t, "artist")).unwrap_or_default(),
                "album": tr.as_ref().map(|t| util::s(t, "album")).unwrap_or_default(),
                "duration": tr.as_ref().map(|t| util::i(t, "duration", 0)).unwrap_or(0),
                "audioBadge": tr.as_ref().map(|t| util::s(t, "audioBadge")).unwrap_or_default(),
                "streamUrl": format!("/api/share-stream/{token}/{tid}"),
                "coverUrl": format!("/api/share-art/{token}/{tid}"),
            })
        })
        .collect();
    let payload = json!({
        "title": util::s(&share, "title"),
        "subtitle": util::s(&share, "subtitle"),
        "owner": util::s(&share, "owner"),
        "expiresAt": util::i(&share, "expiresAt", 0),
        "tracks": tracks,
    });
    let safe_json = util::to_json(&payload).replace("</", "<\\/");
    let title_esc = util::s(&share, "title").replace('<', "&lt;").replace('>', "&gt;");
    let html = format!(
        r#"<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>{title_esc} · 听音室私密试听</title>
<style>
*{{box-sizing:border-box}}body{{margin:0;min-height:100vh;background:radial-gradient(circle at 50% -10%,rgba(212,163,89,.16),transparent 58%),#090c10;color:#f0f4f8;font-family:-apple-system,BlinkMacSystemFont,"SF Pro Text","PingFang SC",sans-serif;padding:24px 16px 40px;display:flex;justify-content:center}}
.card{{width:100%;max-width:560px;background:#12171f;border:1px solid rgba(212,163,89,.26);border-radius:20px;padding:24px;box-shadow:0 24px 64px rgba(0,0,0,.55)}}
.kicker{{font-size:11px;letter-spacing:.14em;text-transform:uppercase;color:#d4a359;font-weight:700;margin-bottom:14px;display:flex;justify-content:space-between;align-items:center}}
.hero{{display:flex;gap:18px;align-items:center;margin-bottom:18px}}
.cover{{width:116px;height:116px;border-radius:14px;background:#181f2a;border:1px solid rgba(255,255,255,.1);overflow:hidden;flex-shrink:0;display:grid;place-items:center;font-size:32px;color:#d4a359}}
.cover img{{width:100%;height:100%;object-fit:cover;display:block}}
.meta{{min-width:0;flex:1}}.meta h1{{margin:0 0 6px;font-size:20px;line-height:1.25}}.meta .sub{{color:#8b949e;font-size:13px;margin-bottom:8px}}
.badge{{display:inline-block;padding:2px 8px;border-radius:999px;background:rgba(212,163,89,.15);color:#d4a359;font-size:11px;font-weight:700}}
.player{{background:#0d1117;border:1px solid rgba(255,255,255,.08);border-radius:14px;padding:14px;margin-bottom:16px}}
.ctrls{{display:flex;align-items:center;gap:10px;margin-bottom:10px}}
.btn{{border:1px solid rgba(255,255,255,.12);background:#181f2a;color:#f0f4f8;border-radius:999px;height:36px;min-width:36px;padding:0 12px;cursor:pointer;font-size:13px}}
.btn.primary{{background:#d4a359;color:#1a1206;border-color:#d4a359;font-weight:700;padding:0 18px}}
.prog{{display:flex;align-items:center;gap:8px;font-size:11.5px;color:#8b949e;font-variant-numeric:tabular-nums}}
.prog input{{flex:1;accent-color:#d4a359}}
.list{{list-style:none;margin:0;padding:0;display:flex;flex-direction:column;gap:4px;max-height:360px;overflow-y:auto}}
.row{{display:flex;align-items:center;gap:10px;padding:9px 10px;border-radius:10px;cursor:pointer;border:1px solid transparent}}
.row:hover{{background:rgba(255,255,255,.04)}}.row.active{{background:rgba(212,163,89,.13);border-color:rgba(212,163,89,.35)}}
.idx{{width:22px;text-align:center;font-size:12px;color:#8b949e}}.tinfo{{flex:1;min-width:0}}.tt{{font-size:13.5px;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}}.ts{{font-size:11.5px;color:#8b949e;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}}
.dur{{font-size:11.5px;color:#8b949e;font-variant-numeric:tabular-nums}}
@media(max-width:500px){{.hero{{flex-direction:column;text-align:center}}}}
</style></head><body>
<div class="card">
  <div class="kicker"><span>LISTENING ROOM · 私密无损试听</span><span id="expTxt"></span></div>
  <div class="hero">
    <div class="cover" id="covBox">♪<img id="covImg" hidden alt=""></div>
    <div class="meta">
      <h1 id="sTitle"></h1>
      <div class="sub" id="sSub"></div>
      <span class="badge" id="sBadge">Hi-Fi Lossless</span>
    </div>
  </div>
  <div class="player">
    <div class="ctrls">
      <button class="btn" id="bPrev">⏮</button>
      <button class="btn primary" id="bPlay">▶ 播放</button>
      <button class="btn" id="bNext">⏭</button>
      <span id="nowName" style="font-size:12.5px;color:#d4a359;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;flex:1"></span>
    </div>
    <div class="prog"><span id="tCur">0:00</span><input id="seek" type="range" min="0" max="100" value="0"><span id="tDur">0:00</span></div>
  </div>
  <ul class="list" id="tList"></ul>
</div>
<audio id="au" preload="metadata"></audio>
<script>
const D={safe_json};
const au=document.getElementById("au"),seek=document.getElementById("seek"),bPlay=document.getElementById("bPlay");
const fmt=s=>{{s=Math.max(0,Math.floor(s||0));return Math.floor(s/60)+":"+String(s%60).padStart(2,"0");}};
document.getElementById("sTitle").textContent=D.title||"听音室试听分享";
document.getElementById("sSub").textContent=[D.subtitle,D.owner?"来自 "+D.owner:""].filter(Boolean).join(" · ");
const leftH=Math.max(1,Math.ceil((D.expiresAt-Date.now()/1000)/3600));
document.getElementById("expTxt").textContent="剩余有效约 "+leftH+" 小时";
let idx=0;
function load(i,play){{
  if(!D.tracks.length)return;
  idx=(i+D.tracks.length)%D.tracks.length;
  const t=D.tracks[idx];
  au.src=t.streamUrl;
  document.getElementById("nowName").textContent=t.title;
  document.getElementById("sBadge").textContent=t.audioBadge||"Hi-Fi Lossless";
  const img=document.getElementById("covImg");
  img.onload=()=>{{img.hidden=false;document.getElementById("covBox").childNodes[0].nodeValue="";}};
  img.onerror=()=>{{img.hidden=true;}};
  img.src=t.coverUrl;
  document.querySelectorAll(".row").forEach((r,k)=>r.classList.toggle("active",k===idx));
  if(play)au.play().catch(()=>{{}});
}}
const ul=document.getElementById("tList");
D.tracks.forEach((t,i)=>{{
  const li=document.createElement("li");li.className="row";
  li.innerHTML='<span class="idx">'+(i+1)+'</span><div class="tinfo"><div class="tt"></div><div class="ts"></div></div><span class="dur"></span>';
  li.querySelector(".tt").textContent=t.title;
  li.querySelector(".ts").textContent=[t.artist,t.album].filter(Boolean).join(" · ");
  li.querySelector(".dur").textContent=t.duration?fmt(t.duration):"";
  li.onclick=()=>load(i,true);
  ul.appendChild(li);
}});
bPlay.onclick=()=>{{if(!au.src)load(0,true);else if(au.paused)au.play().catch(()=>{{}});else au.pause();}};
document.getElementById("bPrev").onclick=()=>load(idx-1,true);
document.getElementById("bNext").onclick=()=>load(idx+1,true);
au.onplay=()=>bPlay.textContent="⏸ 暂停";
au.onpause=()=>bPlay.textContent="▶ 播放";
au.onended=()=>{{if(idx+1<D.tracks.length)load(idx+1,true);}};
au.ontimeupdate=()=>{{
  document.getElementById("tCur").textContent=fmt(au.currentTime);
  document.getElementById("tDur").textContent=fmt(au.duration||D.tracks[idx]?.duration||0);
  if(au.duration>0)seek.value=String((au.currentTime/au.duration)*100);
}};
seek.oninput=()=>{{if(au.duration>0)au.currentTime=(Number(seek.value)/100)*au.duration;}};
if(D.tracks.length)load(0,false);
</script></body></html>"#
    );
    Reply::bytes(200, "text/html; charset=utf-8", html.into_bytes(), "no-store")
}

fn web_auth(st: &AppState, r: &Req) -> Result<Session, Reply> {
    r.session(&st.eng.auth).ok_or_else(|| r.json(401, &json!({"error": "请先登录流媒体账号", "needsSetup": !st.eng.auth.has_local_users()})))
}

fn admin(st: &AppState, r: &Req) -> Result<Session, Reply> {
    let s = web_auth(st, r)?;
    if !s.is_admin {
        return Err(r.json(403, &json!({"error": "权限不足：仅管理员可访问管理后台"})));
    }
    Ok(s)
}

fn session_key(r: &Req, s: &Session) -> String {
    let mut cid = r.h("x-client-id").trim().to_string();
    if cid.is_empty() {
        cid = r.q("cid").trim().to_string();
    }
    Engine::make_session_key(&s.username, &cid)
}

fn api_get(st: &AppState, r: &Req, head: bool) -> Reply {
    let eng = &st.eng;
    let s = match web_auth(st, r) {
        Ok(s) => s,
        Err(rep) => return rep,
    };
    let skey = session_key(r, &s);
    let path = r.path.as_str();
    let res = |x: Result<Value, ApiError>| match x {
        Ok(v) => r.json(200, &v),
        Err(e) => r.err(&e),
    };
    match path {
        "/api/devices" => return r.json(200, &eng.player_devices(&s.username, &s.id, &skey)),
        "/api/classical/guide-introductions" => {
            return r
                .json(200, &eng.store.classical_guide_introductions_payload())
                .header("Cache-Control", "no-store, no-cache, must-revalidate");
        }
        "/api/receipt" => {
            return res(eng.relay.target_device_for_user(&s.username, r.q("device").trim()).and_then(|d| eng.relay.receipt(&d, r.q("command"), r.q("wait") == "1")))
        }
        "/api/state" => {
            let dev = r.q("device").trim();
            let slim = r.q("slim") == "1";
            let client = r.h("x-client-id").trim();
            if !dev.is_empty() {
                let _ = eng.update_receiver(&s, client, "controller", "", false, None);
                if dev.starts_with("web-") {
                    return res(eng.receiver_state(&s.username, dev, slim));
                }
                return res(eng.relay.target_device_for_user(&s.username, dev).and_then(|d| {
                    let mut state = eng.relay.snapshot(&d, slim)?;
                    state["personalRevision"] = json!(eng.store.personal_revision(&s.username));
                    Ok(state)
                }));
            }
            let warning = eng.update_receiver(&s, client, r.h("x-player-platform"), r.h("user-agent"),
                r.h("x-player-volume") != "local", r.h("x-player-playing").parse().ok());
            let mut state = eng.build_state(slim, &skey, &s.username);
            if let Some(message) = warning {
                state["transferWarning"] = json!(message);
            }
            return r.json(200, &state);
        }
        "/api/ai/config" => {
            let allowed = s.is_admin || s.perm("allowAi");
            if !allowed {
                return r.json(200, &json!({
                    "configured": false,
                    "allowed": false,
                    "managed": true,
                    "provider": "",
                    "model": "",
                    "hasKey": false,
                }));
            }
            let mut c = eng.ai.handle_config(&json!({}));
            c["managed"] = json!(true);
            c["allowed"] = json!(true);
            if !s.is_admin {
                if let Some(m) = c.as_object_mut() {
                    m.remove("endpoint");
                }
            }
            return r.json(200, &c);
        }
        "/api/mobile-library" => {
            if !s.is_admin && !s.perm("allowCloudLibrary") {
                return r.json(403, &json!({"error": "当前账号未获云端媒体授权，请联系管理员在云端开启"}));
            }
            return match eng.mobile_library(r.q("rev").trim(), r.q("delta") == "1") {
                crate::engine::MobileLibrary::Small(v) => r.json(200, &v),
                crate::engine::MobileLibrary::Body(b) => {
                    let (bytes, gz) = if r.gzip_ok() { (b.gz.clone(), true) } else { (b.raw.clone(), false) };
                    let mut rep = Reply::new(200).header("Content-Type", "application/json; charset=utf-8").header("Cache-Control", "no-store");
                    if gz {
                        rep = rep.header("Content-Encoding", "gzip");
                    }
                    rep.header("Content-Length", bytes.len().to_string()).with_body(RBody::Bytes(bytes))
                }
            };
        }
        "/api/qr" => {
            let data = util::clip(r.q("data").trim(), 512);
            if data.is_empty() {
                return r.json(400, &json!({"error": "缺少二维码内容"}));
            }
            return match qrcode::QrCode::new(data.as_bytes()) {
                Ok(code) => {
                    let svg = code.render::<qrcode::render::svg::Color>().module_dimensions(8, 8).quiet_zone(true).build();
                    Reply::bytes(200, "image/svg+xml; charset=utf-8", svg.into_bytes(), "no-store")
                }
                Err(_) => r.json(400, &json!({"error": "二维码内容过长"})),
            };
        }
        "/api/artwork/ext" => {
            let raw = { let u = r.q("u"); if u.is_empty() { r.q("url") } else { u } }.trim().to_string();
            let ok = url::Url::parse(&raw).ok().filter(|u| ["http", "https"].contains(&u.scheme()) && ["resources.tidal.com", "static.qobuz.com"].contains(&u.host_str().unwrap_or("")));
            if ok.is_none() {
                return Reply::bytes(403, "text/plain", b"forbidden host".to_vec(), "no-store");
            }
            let dir = eng.store.data_dir.join("ext_art_cache");
            let _ = std::fs::create_dir_all(&dir);
            let hash = util::sha1_hex(&raw);
            let f = dir.join(format!("{hash}.jpg"));
            if let Some(b) = read(&f).filter(|b| !b.is_empty()) {
                return st.metrics.perf.cover(r, &format!("ext-{hash}"), b, &eng.store.data_dir);
            }
            let art_client = if raw.contains("tidal.com") { eng.hub.tidal_client() } else { eng.hub.qobuz_client() };
            if let Ok(resp) = art_client.get(&raw).timeout(std::time::Duration::from_secs(24)).send() {
                if resp.status().as_u16() == 200 {
                    if let Ok(b) = resp.bytes() {
                        if !b.is_empty() {
                            let _ = std::fs::write(&f, &b);
                            prune_ext_art_cache(&dir);
                            return st.metrics.perf.cover(r, &format!("ext-{hash}"), b.to_vec(), &eng.store.data_dir);
                        }
                    }
                }
            }
            return Reply::bytes(404, "text/plain", b"no cover".to_vec(), "public, max-age=120");
        }
        _ => {}
    }
    if let Some(rest) = path.strip_prefix("/api/booklet/") {
        let tid: i64 = rest.trim_matches('/').parse().unwrap_or(0);
        if tid >= 0 {
            return r.json(400, &json!({"error": "无效的本地曲目 ID"}));
        }
        if !s.is_admin && !s.perm("allowCloudLibrary") {
            return r.json(403, &json!({"error": "当前账号未获云端媒体授权"}));
        }
        let fname = r.q("file");
        let scope = r.q("scope");
        return match eng.store.read_booklet_bytes(tid, fname, scope) {
            Ok((bytes, clean_name)) => {
                let safe_ascii: String = clean_name
                    .chars()
                    .map(|c| if c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_' | ' ') { c } else { '_' })
                    .collect();
                Reply::bytes(200, "application/pdf", bytes, "private, max-age=3600")
                    .header("Content-Disposition", format!("inline; filename=\"{safe_ascii}\""))
                    .header("X-Content-Type-Options", "nosniff")
            }
            Err(e) => r.err(&e),
        };
    }
    if let Some(c) = LYRICS_RAW.captures(path) {
        let t = util::st(&eng.store.read_lyrics(c[1].parse().unwrap_or(0), false), "lyrics");
        return if t.is_empty() { Reply::bytes(404, "text/plain; charset=utf-8", vec![], "no-store") } else { Reply::bytes(200, "text/plain; charset=utf-8", t.into_bytes(), "private, no-cache") };
    }
    if let Some(c) = WAVEFORM.captures(path) {
        let tid: i64 = c[1].parse().unwrap_or(0);
        let wf = eng.get_or_compute_waveform(tid);
        let cache_hdr = if util::b(&wf, "pending") { "no-store" } else { "private, max-age=86400" };
        return Reply::json(200, &wf, r.gzip_ok()).header("Cache-Control", cache_hdr);
    }
    if let Some(c) = RELAY_ART.captures(path) {
        return match eng.relay.artwork_bytes_for_user(&s.username, &c[1]) {
            Some(b) => st.metrics.perf.cover(r, &format!("r-{}", &c[1]), b, &eng.store.data_dir),
            None => Reply::bytes(404, "text/plain", b"no cover".to_vec(), "no-store"),
        };
    }
    if let Some(c) = TRACK_ART.captures(path) {
        let tid = c[1].parse().unwrap_or(0);
        if r.q("raw") == "1" {
            return match eng.store.fetch_raw_artwork_by_track(tid) {
                Some((b, mime)) => Reply::bytes(200, mime, b, "public, max-age=86400"),
                None => Reply::bytes(404, "text/plain", b"no cover".to_vec(), "public, max-age=300"),
            };
        }
        return match eng.store.fetch_artwork_by_track(tid) {
            Some(b) => st.metrics.perf.cover(r, &format!("t-{tid}"), b, &eng.store.data_dir),
            None => Reply::bytes(404, "text/plain", b"no cover".to_vec(), "public, max-age=300"),
        };
    }
    if let Some(c) = STREAM.captures(path) {
        let tid: i64 = c[1].parse().unwrap_or(0);
        if tid < 0 && !s.is_admin && !s.perm("allowCloudLibrary") {
            return r.json(403, &json!({"error": "当前账号未获云端媒体授权，请联系管理员在云端开启"}));
        }
        let is_download = r.q("download") == "1" || r.q("dl") == "1";
        if is_download && !s.is_admin && !s.perm("allowDownload") {
            return r.json(403, &json!({"error": "当前账号未获下载授权，请联系管理员在云端开启"}));
        }
        if tid > 0 && !s.is_admin {
            let plat = classify_online_track_id(tid).0;
            let pk = Engine::platform_perm_key(plat);
            if !pk.is_empty() && !s.perm(pk) {
                return r.json(403, &json!({"error": format!("当前账号未获授权播放 {} 网络源", plat.to_uppercase())}));
            }
        }
        let mut query = r.query.clone();
        if is_download {
            query.insert("raw".into(), "1".into());
        }
        let ctx = StreamCtx {
            range: r.headers.get("range").and_then(|v| v.to_str().ok()).map(String::from),
            head,
            user_agent: r.h("user-agent").to_string(),
            https: r.h("x-forwarded-proto").eq_ignore_ascii_case("https"),
            query,
        };
        let q = eng.session_quality(&skey);
        if ctx.is_playback() {
            eng.store.note_playback();
        }
        return if tid > 0 {
            let e2 = eng.clone();
            audio::handle_online_stream(&eng.hub, &eng.cache, tid, q, &ctx, &move |bd, sr, l| e2.badge_track(tid, bd, sr, l))
        } else {
            let start = Instant::now();
            let Some(rec)=eng.store.get_track_record(tid) else {return Reply::error(404,"曲目不存在")};
            let source=format!("source:{}",rec.source_name);
            let reply=audio::stream_record(&eng.store,&eng.cache,tid,q,&ctx,is_download,rec);
            st.metrics.perf.record(&source,start.elapsed().as_millis() as u64);
            reply
        };
    }
    r.json(404, &json!({"error": "Not found"}))
}

fn post(st: &AppState, r: &Req) -> Reply {
    let eng = &st.eng;
    let path = r.path.as_str();
    // CSRF defense-in-depth: reject browser cross-site cookie-authenticated POST mutations.
    if path != "/mcp"
        && path != "/mcp/"
        && r.h("authorization").is_empty()
        && r.h("sec-fetch-site").eq_ignore_ascii_case("cross-site")
    {
        return r.json(403, &json!({"error": "拒绝跨站请求"}));
    }
    let max = match path {
        "/device/library-sync" => 16 * 1024 * 1024,
        "/admin/api/restore" | "/admin/api/action" => 8 * 1024 * 1024,
        _ => 4 * 1024 * 1024,
    };
    if r.body.len() > max {
        return r.json(413, &json!({"error": "请求体过大"}));
    }
    if path == "/admin/api/restore" {
        return match admin(st, r) {
            Ok(s) => restore::request(st, r, &s),
            Err(rep) => rep,
        };
    }
    let raw = if !r.body.is_empty() && r.h("content-encoding").eq_ignore_ascii_case("gzip") {
        let gz_cap = if path == "/device/library-sync" { 32 * 1024 * 1024 } else { 8 * 1024 * 1024 };
        match util::gunzip_bytes_limited(&r.body, gz_cap) {
            Ok(b) => b,
            Err(_) => return r.json(400, &json!({"error": "无效 gzip 请求体或解压体积超限"})),
        }
    } else {
        r.body.to_vec()
    };
    let body: Value = if raw.is_empty() {
        json!({})
    } else {
        match serde_json::from_slice(&raw) {
            Ok(v) => v,
            Err(_) => return r.json(400, &json!({"error": "无效 JSON"})),
        }
    };
    let res = |x: Result<Value, ApiError>| match x {
        Ok(v) => r.json(200, &v),
        Err(e) => r.err(&e),
    };
    match path {
        "/mcp" | "/mcp/" => {
            let Some(access) = check_mcp(st, r) else {
                return mcp_reply(401, Some(&json!({"jsonrpc": "2.0", "id": body.get("id").cloned().unwrap_or(Value::Null), "error": {"code": -32001, "message": "Unauthorized: invalid or missing MCP token"}})));
            };
            let (code, reply) = crate::mcp::handle_payload_with_access(eng, &body, access);
            return mcp_reply(code, reply.as_ref());
        }
        "/account/setup" | "/account/login" => {
            let uname = util::st(&body, "username");
            let pw = util::s(&body, "password");
            let cname = util::or(util::s(&body, "name"), "Web Browser").trim().to_string();
            let plat = util::or(util::s(&body, "platform"), "web").trim().to_lowercase();
            let duid = util::st(&body, "device_uid");
            let ip = r.client_ip();
            let out = if path == "/account/setup" { eng.auth.setup_first_admin(&uname, &pw, &cname, &ip) } else { eng.auth.login(&uname, &pw, &cname, &ip, &plat, &duid) };
            return match out {
                Ok(mut v) => {
                    let mut cookie = format!("{COOKIE_NAME}={}; Path=/; Max-Age=7776000; HttpOnly; SameSite=Lax", util::s(&v, "key"));
                    if r.h("x-forwarded-proto").eq_ignore_ascii_case("https") {
                        cookie.push_str("; Secure");
                    }
                    v["webPlayer"] = json!(true);
                    let login_admin = util::b(&v, "isAdmin");
                    let login_perms = v.get("permissions").and_then(Value::as_object).cloned()
                        .unwrap_or_else(|| Auth::default_permissions(login_admin));
                    v["streaming"] = eng.hub.shared_status_for(login_admin, &login_perms);
                    eng.logs.add("INFO", "auth", &format!("账号登录成功 ({ip} · {cname})"), &util::or(util::s(&v, "username"), &uname));
                    r.json(200, &v).header("Set-Cookie", cookie)
                }
                Err(LoginError::Throttled(m)) => r.json(429, &json!({"error": m})),
                Err(LoginError::Denied(m)) => r.json(401, &json!({"error": m, "needsSetup": !eng.auth.has_local_users()})),
                Err(LoginError::Invalid(m)) => r.json(400, &json!({"error": m})),
            };
        }
        "/account/register" => {
            let uname = util::st(&body, "username");
            let pw = util::s(&body, "password");
            let invite_code = util::or(util::st(&body, "inviteCode"), &util::st(&body, "invite_code"));
            let note = util::st(&body, "note");
            let cname = util::or(util::s(&body, "name"), "Web Browser").trim().to_string();
            let plat = util::or(util::s(&body, "platform"), "web").trim().to_lowercase();
            let duid = util::st(&body, "device_uid");
            let ip = r.client_ip();
            return match eng.auth.register(&uname, &pw, &invite_code, &note, &cname, &ip, &plat, &duid) {
                Ok(mut v) => {
                    let eff_user = util::or(util::s(&v, "username"), &uname);
                    if util::b(&v, "pending") || util::s(&v, "key").is_empty() {
                        eng.logs.add("INFO", "auth", &format!("新用户注册申请待审核 ({ip} · {cname})"), &eff_user);
                        r.json(200, &v)
                    } else {
                        let mut cookie = format!("{COOKIE_NAME}={}; Path=/; Max-Age=7776000; HttpOnly; SameSite=Lax", util::s(&v, "key"));
                        if r.h("x-forwarded-proto").eq_ignore_ascii_case("https") {
                            cookie.push_str("; Secure");
                        }
                        v["webPlayer"] = json!(true);
                        eng.logs.add("INFO", "auth", &format!("新用户通过邀请码注册并登录 ({ip} · {cname})"), &eff_user);
                        r.json(200, &v).header("Set-Cookie", cookie)
                    }
                }
                Err(LoginError::Throttled(m)) => r.json(429, &json!({"error": m})),
                Err(LoginError::Denied(m)) => r.json(403, &json!({"error": m, "needsSetup": !eng.auth.has_local_users()})),
                Err(LoginError::Invalid(m)) => r.json(400, &json!({"error": m})),
            };
        }
        "/account/personal-sync" => {
            let session = match web_auth(st, r) {
                Ok(s) => s,
                Err(rep) => return rep,
            };
            if !r.h("content-type").split(';').next().unwrap_or("").trim().eq_ignore_ascii_case("application/json")
                || r.h("sec-fetch-site").eq_ignore_ascii_case("cross-site")
            {
                return Reply::error(403, "请从当前服务器发起同步");
            }
            return res(eng.store.personal_sync_account(&eng.auth, &session.username, &body));
        }
        "/device/personal-sync" => {
            return res(eng.store.personal_sync_peer(&eng.auth, r.h("authorization"), &body));
        }
        "/account/logout" => {
            if let Some(sess) = eng.auth.logout(r.h("authorization"), r.h("cookie")) {
                eng.relay.evict_device(&sess.id);
            }
            return r.json(200, &json!({"ok": true})).header("Set-Cookie", format!("{COOKIE_NAME}=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax"));
        }
        "/account/logout-others" => {
            return match web_auth(st, r) {
                Ok(s) => r.json(200, &eng.relay.revoke_other_devices(&s.username, &s.id)),
                Err(rep) => rep,
            }
        }
        "/account/remove-device" => {
            return match web_auth(st, r) {
                Ok(s) => res(eng.relay.revoke_device(&s.username, &util::s(&body, "id"), true)),
                Err(rep) => rep,
            }
        }
        "/device/poll" | "/device/receipt" | "/device/library-sync" => {
            let dev = match eng.relay.device_for_token(r.h("x-device-id"), r.h("authorization")) {
                Ok(d) => d,
                Err(e) => return r.err(&e),
            };
            return res(match path {
                "/device/poll" => eng.relay.poll(&dev, &body),
                "/device/receipt" => eng.relay.report_receipt(&dev, &body),
                _ => eng.relay.library_sync(&dev, &body),
            });
        }
        "/api/pair" => return r.json(401, &json!({"error": "流媒体服务器已启用独立账号认证，请先登录", "needsSetup": !eng.auth.has_local_users()})),
        "/admin/api/full-backup" => {
            let session = match admin(st, r) {
                Ok(s) => s,
                Err(rep) => return rep,
            };
            if r.h("x-backup-request") != "1" || r.h("sec-fetch-site") == "cross-site" {
                return Reply::error(403, "请从管理后台发起备份");
            }
            let password = body["password"].as_str().unwrap_or_default();
            let ip = r.client_ip();
            if password.is_empty() || password.len() > 1024 ||
                eng.auth.confirm_password(session.username.clone(), password, &ip).is_err() {
                return Reply::error(403, "管理员密码错误或尝试过于频繁");
            }
            let qnap = body["qnap"].as_bool().unwrap_or(false);
            if util::st(&body, "mode") == "ticket" || r.q("mode") == "ticket" {
                let filename = body["filename"].as_str().unwrap_or("");
                let ticket = backup::issue_ticket(qnap, filename, &session.username);
                eng.logs.add("INFO", "backup", "签发一次性完整备份流式下载票据", &session.username);
                return r
                    .json(200, &json!({"ticket": ticket, "expiresIn": 90}))
                    .header("Cache-Control", "private, no-store");
            }
            eng.logs.add("INFO", "backup", "请求完整数据库、配置及封面备份", &session.username);
            return backup::download(st, qnap);
        }
        "/admin/api/sound" => {
            if let Err(rep)=admin(st,r) {return rep}
            if r.h("x-sound-analysis")!="1" || !matches!(r.h("sec-fetch-site"),""|"none"|"same-origin")
                || !r.h("content-type").split(';').next().unwrap_or("").trim().eq_ignore_ascii_case("application/json") {
                return Reply::error(403,"请从本机管理后台调整分析设置");
            }
            let Some(on)=body["enabled"].as_bool() else {return Reply::error(400,"请选择是否启用分析")};
            return res(eng.store.sound_admin(Some(on),eng));
        }
        "/admin/api/qnap-update" => return qnap_update::handle(st, r, Some(&body)),
        "/admin/api/action" => {
            return match admin(st, r) {
                Ok(s) => res(eng.handle_admin_action(&body, &s.username)),
                Err(rep) => rep,
            }
        }
        "/api/ai/config" => {
            return match admin(st, r) {
                Ok(_) => {
                    let mut c = eng.ai.handle_config(&json!({"save": body}));
                    c["managed"] = json!(true);
                    r.json(200, &c)
                }
                Err(rep) => rep,
            }
        }
        "/api/ai" => {
            return match web_auth(st, r) {
                Ok(s) => {
                    if !s.is_admin && !s.perm("allowAi") {
                        return r.json(403, &json!({"error": "当前账号未获云端 AI 授权，请联系管理员开启或在本地自定义配置"}));
                    }
                    let mut safe_body = body.clone();
                    if !s.is_admin {
                        if let Some(m) = safe_body.as_object_mut() {
                            m.remove("testConfig");
                        }
                    }
                    res(eng.ai.complete(&safe_body))
                }
                Err(rep) => rep,
            }
        }
        "/api/cloud/tidal" => {
            return match web_auth(st, r) {
                Ok(s) => {
                    if !s.is_admin && !s.perm("allowTidal") {
                        return r.json(403, &json!({"error": "当前账号未获云端 TIDAL 授权，请联系管理员开启"}));
                    }
                    let method = util::or(util::st(&body, "method"), "GET");
                    let req_path = util::s(&body, "path");
                    let form_str = body.get("form").and_then(Value::as_str);
                    match eng.hub.tidal_cloud_proxy(&method, &req_path, form_str) {
                        Ok((code, text)) => r.json(200, &json!({"status": code, "body": text})),
                        Err(e) => r.err(&e),
                    }
                }
                Err(rep) => rep,
            }
        }
        "/api/cloud/qobuz" => {
            return match web_auth(st, r) {
                Ok(s) => {
                    if !s.is_admin && !s.perm("allowQobuz") {
                        return r.json(403, &json!({"error": "当前账号未获云端 Qobuz 授权，请联系管理员开启"}));
                    }
                    let req_path = util::s(&body, "path");
                    let mut params: Vec<(String, String)> = Vec::new();
                    if let Some(obj) = body.get("params").and_then(Value::as_object) {
                        for (k, v) in obj {
                            params.push((k.clone(), util::py_str(v)));
                        }
                    }
                    res(eng.hub.qobuz_cloud_proxy(&req_path, &params))
                }
                Err(rep) => rep,
            }
        }
        "/api/warm-link" => {
            let s = match web_auth(st,r) {Ok(s)=>s, Err(rep)=>return rep};
            if !s.is_admin && (!s.perm("allowCloudLibrary") || (util::b(&body,"download") && !s.perm("allowDownload"))) {
                return r.json(403,&json!({"error":"无权限"}));
            }
            let id=util::i(&body,"id",0);
            let ready=id<0 && st.metrics.perf.warm(eng,id,r.h("user-agent"),r.h("x-forwarded-proto").eq_ignore_ascii_case("https"));
            return r.json(200,&json!({"ready":ready}));
        }
        "/api/control" => {
            let s = match web_auth(st, r) {
                Ok(s) => s,
                Err(rep) => return rep,
            };
            let dev = r.q("device").trim();
            let op_name = util::st(&body, "op");
            let lib_act = util::st(&body, "action");
            let server_only_route = matches!(op_name.as_str(), "dlna" | "share-link" | "handoff" | "zones" | "listening-stats" | "profile-sync")
                || (op_name == "library"
                    && matches!(
                        lib_act.as_str(),
                        "home-discover"
                            | "personal-home"
                            | "personal-radio"
                            | "personal-profile"
                            | "personal-seen"
                            | "personal-preference"
                            | "personal-tuning"
                            | "track-versions"
                            | "preferred-version"
                            | "smart-playlists"
                            | "smart-playlist-tracks"
                            | "quick-search"
                            | "history-insights"
                            | "local-tags"
                            | "album-credits"
                            | "credit-works"
                            | "album-versions"
                            | "local-bookmarks"
                            | "classical-insights"
                            | "classical-bookmarks"
                            | "classical-prefer"
                            | "classical-compare-ai"
                            | "classical-radio"
                    ));
            if !dev.is_empty() && op_name == "library" && lib_act == "personal-radio" && body["edit"] == "queue" {
                return r.json(400, &json!({"error":"请在当前播放端操作私人电台"}));
            }
            if !dev.is_empty() && !server_only_route {
                if dev.starts_with("web-") {
                    return res(eng.receiver_control(dev, &body, &s.username, s.is_admin, Some(&s.permissions))
                        .map(|result| json!({"ok":true, "result":result})));
                }
                return res(eng.relay.target_device_for_user(&s.username, dev).and_then(|d| eng.relay.control(&d, &body)));
            }
            let skey = session_key(r, &s);
            let out = if util::st(&body, "op") == "warm-next" {
                // The stream request that follows carries this browser's UA; resolve the
                // direct-302 link under the same cache key so it is a hit.
                let mut warm = body.clone();
                if let Some(m) = warm.as_object_mut() {
                    m.insert("_ua".into(), json!(r.h("user-agent")));
                    m.insert("_https".into(), json!(r.h("x-forwarded-proto").eq_ignore_ascii_case("https")));
                }
                eng.handle_control(&warm, &skey, &s.username, s.is_admin, Some(&s.permissions))
            } else {
                eng.handle_control(&body, &skey, &s.username, s.is_admin, Some(&s.permissions))
            };
            // Older/cached central-mode clients send `?device=...` and expect `{ok, result}` so
            // `callNetwork()` unwraps immediately instead of polling `/api/receipt`.
            if !dev.is_empty() && server_only_route {
                return res(out.map(|v| json!({"ok": true, "result": v})));
            }
            return res(out);
        }
        "/auth/tidal/start" => return st.tidal.start().map(|v| r.json(200, &v)).unwrap_or_else(tidal_err),
        "/auth/tidal/poll" => return st.tidal.poll(body.get("device_code").unwrap_or(&Value::Null)).map(|v| r.json(200, &v)).unwrap_or_else(tidal_err),
        "/auth/tidal/refresh" => return st.tidal.refresh(body.get("refresh_token").unwrap_or(&Value::Null)).map(|v| r.json(200, &v)).unwrap_or_else(tidal_err),
        "/auth/tidal/hires" => return st.tidal.hires(body.get("refresh_token").unwrap_or(&Value::Null)).map(|v| r.json(200, &v)).unwrap_or_else(tidal_err),
        "/auth/tidal/browser/start" => return st.tidal.browser_start().map(|v| r.json(200, &v)).unwrap_or_else(tidal_err),
        "/auth/tidal/browser/claim" => return st.tidal.browser_claim(body.get("ticket").unwrap_or(&Value::Null)).map(|v| r.json(200, &v)).unwrap_or_else(tidal_err),
        "/auth/tidal/browser/refresh" => return st.tidal.browser_refresh(body.get("refresh_token").unwrap_or(&Value::Null)).map(|v| r.json(200, &v)).unwrap_or_else(tidal_err),
        _ => {}
    }
    r.json(404, &json!({"error": "Not found"}))
}
