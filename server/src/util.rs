//! Shared helpers: errors, time, randomness and Python-compatible JSON coercions.
//!
//! The Python backend leaned heavily on `str(x or "")`, `int(x or 0)` and truthiness checks on
//! loosely-typed JSON. These helpers reproduce those semantics so request handling stays
//! wire-compatible with existing clients (Android app, web remote, Vue admin).

use base64::Engine;
use rand::RngCore;
use serde_json::{Map, Value};
use std::time::{SystemTime, UNIX_EPOCH};

/// An error that maps directly onto an HTTP status + `{"error": msg}` body.
#[derive(Debug, Clone)]
pub struct ApiError {
    pub status: u16,
    pub message: String,
}

impl ApiError {
    pub fn new(status: u16, message: impl Into<String>) -> Self {
        Self { status, message: message.into() }
    }
    pub fn bad(message: impl Into<String>) -> Self {
        Self::new(400, message)
    }
    pub fn not_found(message: impl Into<String>) -> Self {
        Self::new(404, message)
    }
    pub fn internal(message: impl Into<String>) -> Self {
        Self::new(500, message)
    }
}

impl std::fmt::Display for ApiError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for ApiError {}

impl From<rusqlite::Error> for ApiError {
    fn from(e: rusqlite::Error) -> Self {
        ApiError::internal(e.to_string())
    }
}

impl From<std::io::Error> for ApiError {
    fn from(e: std::io::Error) -> Self {
        ApiError::internal(e.to_string())
    }
}

impl From<anyhow::Error> for ApiError {
    fn from(e: anyhow::Error) -> Self {
        match e.downcast::<ApiError>() {
            Ok(api) => api,
            Err(other) => ApiError::internal(other.to_string()),
        }
    }
}

impl From<reqwest::Error> for ApiError {
    fn from(e: reqwest::Error) -> Self {
        ApiError::new(502, e.to_string())
    }
}

pub type ApiResult<T> = Result<T, ApiError>;

/// Shorthand for `Err(ApiError::new(status, msg))`.
pub fn fail<T>(status: u16, msg: impl Into<String>) -> ApiResult<T> {
    Err(ApiError::new(status, msg))
}

pub fn now_f64() -> f64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs_f64()).unwrap_or(0.0)
}

pub fn now_secs() -> i64 {
    now_f64() as i64
}

pub fn now_ms() -> i64 {
    (now_f64() * 1000.0) as i64
}

/// Ask glibc on Linux to return freed heap arena pages to the OS after large transient allocations
/// (e.g. rebuilding the 10k-track library mirror or mobile library export).
pub fn trim_heap() {
    #[cfg(all(target_os = "linux", target_env = "gnu"))]
    unsafe {
        extern "C" {
            fn malloc_trim(pad: usize) -> std::ffi::c_int;
        }
        malloc_trim(0);
    }
}

/// `secrets.token_bytes(n)`
pub fn random_bytes(n: usize) -> Vec<u8> {
    let mut buf = vec![0u8; n];
    rand::thread_rng().fill_bytes(&mut buf);
    buf
}

/// `secrets.token_urlsafe(n)` — URL-safe base64 without padding of `n` random bytes.
pub fn token_urlsafe(n: usize) -> String {
    base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(random_bytes(n))
}

/// `secrets.token_hex(n)`
pub fn token_hex(n: usize) -> String {
    hex::encode(random_bytes(n))
}

pub fn sha256_hex(data: impl AsRef<[u8]>) -> String {
    use sha2::Digest;
    hex::encode(sha2::Sha256::digest(data.as_ref()))
}

pub fn sha1_hex(data: impl AsRef<[u8]>) -> String {
    use sha1::Digest;
    hex::encode(sha1::Sha1::digest(data.as_ref()))
}

pub fn md5_hex(data: impl AsRef<[u8]>) -> String {
    use md5::Digest;
    hex::encode(md5::Md5::digest(data.as_ref()))
}

/// Constant-time string comparison (`secrets.compare_digest`).
pub fn ct_eq(a: &str, b: &str) -> bool {
    use subtle::ConstantTimeEq;
    a.len() == b.len() && bool::from(a.as_bytes().ct_eq(b.as_bytes()))
}

// ---------------------------------------------------------------------------------------------
// Python-like JSON coercions
// ---------------------------------------------------------------------------------------------

/// Python truthiness of a JSON value.
pub fn truthy(v: &Value) -> bool {
    match v {
        Value::Null => false,
        Value::Bool(b) => *b,
        Value::Number(n) => n.as_f64().map(|f| f != 0.0).unwrap_or(false),
        Value::String(s) => !s.is_empty(),
        Value::Array(a) => !a.is_empty(),
        Value::Object(o) => !o.is_empty(),
    }
}

/// Python `str(value)` for JSON scalars (with `None` → "" since callers use `or ""`).
pub fn py_str(v: &Value) -> String {
    match v {
        Value::Null => String::new(),
        Value::Bool(true) => "True".into(),
        Value::Bool(false) => "False".into(),
        Value::Number(n) => {
            if let Some(i) = n.as_i64() {
                i.to_string()
            } else if let Some(u) = n.as_u64() {
                u.to_string()
            } else {
                let f = n.as_f64().unwrap_or(0.0);
                if f.fract() == 0.0 && f.abs() < 1e16 {
                    format!("{:.1}", f)
                } else {
                    f.to_string()
                }
            }
        }
        Value::String(s) => s.clone(),
        other => other.to_string(),
    }
}

/// `str(obj.get(key) or "")`
pub fn s(obj: &Value, key: &str) -> String {
    match obj.get(key) {
        Some(v) if truthy(v) => py_str(v),
        _ => String::new(),
    }
}

/// `str(obj.get(key) or "").strip()`
pub fn st(obj: &Value, key: &str) -> String {
    s(obj, key).trim().to_string()
}

/// Python `int(value)` with a default when conversion is impossible.
pub fn py_int(v: &Value, default: i64) -> i64 {
    match v {
        Value::Null => default,
        Value::Bool(b) => *b as i64,
        Value::Number(n) => n.as_i64().or_else(|| n.as_f64().map(|f| f.trunc() as i64)).unwrap_or(default),
        Value::String(s) => {
            let t = s.trim();
            t.parse::<i64>().ok().unwrap_or(default)
        }
        _ => default,
    }
}

/// Python `float(value)` with a default.
pub fn py_float(v: &Value, default: f64) -> f64 {
    match v {
        Value::Null => default,
        Value::Bool(b) => *b as i64 as f64,
        Value::Number(n) => n.as_f64().unwrap_or(default),
        Value::String(s) => s.trim().parse::<f64>().unwrap_or(default),
        _ => default,
    }
}

/// `int(obj.get(key) or default)` falling back to `default` on bad values.
pub fn i(obj: &Value, key: &str, default: i64) -> i64 {
    match obj.get(key) {
        Some(v) if truthy(v) => py_int(v, default),
        _ => default,
    }
}

pub fn f(obj: &Value, key: &str, default: f64) -> f64 {
    match obj.get(key) {
        Some(v) if truthy(v) => py_float(v, default),
        _ => default,
    }
}

/// `bool(obj.get(key))`
pub fn b(obj: &Value, key: &str) -> bool {
    obj.get(key).map(truthy).unwrap_or(false)
}

/// `obj.get(key, default_bool)` treated as bool (key absent → default).
pub fn b_or(obj: &Value, key: &str, default: bool) -> bool {
    match obj.get(key) {
        None => default,
        Some(v) => truthy(v),
    }
}

pub fn clamp_i(v: i64, lo: i64, hi: i64) -> i64 {
    v.max(lo).min(hi)
}

/// An empty JSON object.
pub fn obj() -> Value {
    Value::Object(Map::new())
}

/// Borrow `v` as an object map, or an empty static map.
pub fn as_map(v: &Value) -> &Map<String, Value> {
    static EMPTY: std::sync::OnceLock<Map<String, Value>> = std::sync::OnceLock::new();
    v.as_object().unwrap_or_else(|| EMPTY.get_or_init(Map::new))
}

pub fn as_arr(v: Option<&Value>) -> &[Value] {
    match v {
        Some(Value::Array(a)) => a.as_slice(),
        _ => &[],
    }
}

/// Truncate to at most `n` chars (Python slicing semantics on code points).
pub fn clip(s: &str, n: usize) -> String {
    s.chars().take(n).collect()
}

pub fn char_len(s: &str) -> usize {
    s.chars().count()
}

/// Atomically write a file: write to a sibling temp file then rename.
pub fn atomic_write(path: &std::path::Path, data: &[u8]) -> std::io::Result<()> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)?;
    }
    static ATOMIC_SEQ: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
    let seq = ATOMIC_SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    let tmp = path.with_extension(format!(
        "{}tmp{}.{}",
        path.extension().and_then(|e| e.to_str()).map(|e| format!("{e}.")).unwrap_or_default(),
        std::process::id(),
        seq
    ));
    std::fs::write(&tmp, data)?;
    std::fs::rename(&tmp, path)
}

/// Gzip-compress bytes at level 5 (matches the Python servers).
pub fn gzip_bytes(data: &[u8]) -> Vec<u8> {
    use std::io::Write;
    let mut enc = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::new(5));
    let _ = enc.write_all(data);
    enc.finish().unwrap_or_default()
}

pub fn gunzip_bytes_limited(data: &[u8], max_bytes: usize) -> std::io::Result<Vec<u8>> {
    use std::io::Read;
    let mut out = Vec::new();
    flate2::read::GzDecoder::new(data)
        .take((max_bytes as u64).saturating_add(1))
        .read_to_end(&mut out)?;
    if out.len() > max_bytes {
        return Err(std::io::Error::new(std::io::ErrorKind::InvalidData, "gzip payload exceeds limit"));
    }
    Ok(out)
}

pub fn gunzip_bytes(data: &[u8]) -> std::io::Result<Vec<u8>> {
    gunzip_bytes_limited(data, 32 * 1024 * 1024)
}

/// Serialize compactly with non-ASCII preserved (`json.dumps(..., ensure_ascii=False, separators=(",", ":"))`).
pub fn to_json(v: &Value) -> String {
    serde_json::to_string(v).unwrap_or_else(|_| "{}".into())
}

/// Parse JSON text, falling back to `default` on error.
pub fn parse_json_or(text: &str, default: Value) -> Value {
    serde_json::from_str(text).unwrap_or(default)
}

/// Enable incremental auto-vacuum on newly created SQLite databases (must run before creating tables).
pub fn enable_sqlite_incremental_vacuum(conn: &rusqlite::Connection) {
    let _ = conn.pragma_update(None, "auto_vacuum", "INCREMENTAL");
}

/// Apply balanced WAL + memory-bounded SQLite PRAGMAs to a writer connection.
pub fn tune_sqlite_writer(conn: &rusqlite::Connection, cache_kb: i64) {
    let _ = conn.pragma_update(None, "journal_mode", "WAL");
    let _ = conn.pragma_update(None, "synchronous", "NORMAL");
    let _ = conn.pragma_update(None, "busy_timeout", 5000);
    let _ = conn.pragma_update(None, "cache_size", -cache_kb.abs());
    let _ = conn.pragma_update(None, "temp_store", "MEMORY");
    let _ = conn.pragma_update(None, "mmap_size", 67_108_864i64);
    let _ = conn.pragma_update(None, "wal_autocheckpoint", 1000i64);
    let _ = conn.pragma_update(None, "journal_size_limit", 8_388_608i64);
}

/// Reclaim bloated freelist pages on startup (before read pools open) and enable INCREMENTAL auto-vacuum.
pub fn compact_sqlite_if_bloated(conn: &rusqlite::Connection, db_path: &std::path::Path) {
    let auto_vac: i64 = conn.query_row("PRAGMA auto_vacuum", [], |r| r.get(0)).unwrap_or(0);
    let page_count: i64 = conn.query_row("PRAGMA page_count", [], |r| r.get(0)).unwrap_or(0);
    let freelist: i64 = conn.query_row("PRAGMA freelist_count", [], |r| r.get(0)).unwrap_or(0);
    let page_size: i64 = conn.query_row("PRAGMA page_size", [], |r| r.get(0)).unwrap_or(4096);
    if freelist <= 0 {
        return;
    }
    if auto_vac == 2 {
        let _ = conn.execute_batch("PRAGMA incremental_vacuum(4096);");
        return;
    }
    let free_bytes = (freelist as u64).saturating_mul(page_size.max(512) as u64);
    let bloated = free_bytes >= 16 * 1024 * 1024 || (freelist >= 1024 && freelist.saturating_mul(2) >= page_count);
    if !bloated {
        return;
    }
    let db_size = std::fs::metadata(db_path).map(|m| m.len()).unwrap_or(0);
    if let Some(parent) = db_path.parent() {
        if let Some((_, avail, _)) = crate::audio::cache_disk(parent) {
            if avail < db_size.saturating_mul(2).saturating_add(64 * 1024 * 1024) {
                tracing::warn!(path = %db_path.display(), avail, db_size, "Skipping SQLite VACUUM due to low free disk space");
                return;
            }
        }
    }
    if let Err(err) = conn.execute_batch("PRAGMA auto_vacuum = INCREMENTAL; VACUUM;") {
        tracing::warn!(path = %db_path.display(), err = %err, "SQLite startup compaction failed");
    } else {
        tracing::info!(
            path = %db_path.display(),
            reclaimed_mb = free_bytes / (1024 * 1024),
            "Compacted SQLite database and enabled incremental auto-vacuum"
        );
    }
}

/// Run an incremental vacuum pass plus truncating WAL checkpoint, returning `(busy, log_pages, checkpointed_pages)`.
pub fn checkpoint_sqlite_wal(conn: &rusqlite::Connection) -> (i64, i64, i64) {
    let _ = conn.execute_batch("PRAGMA incremental_vacuum(2000);");
    conn.query_row("PRAGMA wal_checkpoint(TRUNCATE)", [], |r| {
        Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?, r.get::<_, i64>(2)?))
    })
    .unwrap_or((0, 0, 0))
}

/// Build a safe FTS5 trigram MATCH expression from tokens of length >= 3 Unicode scalar chars.
/// Returns `None` if no token is at least 3 chars long.
pub fn fts5_trigram_query(tokens: &[&str]) -> Option<String> {
    let parts: Vec<String> = tokens
        .iter()
        .map(|t| t.trim())
        .filter(|t| t.chars().count() >= 3)
        .map(|t| format!("\"{}\"", t.replace('"', "\"\"")))
        .collect();
    if parts.is_empty() {
        None
    } else {
        Some(parts.join(" AND "))
    }
}

/// Lightweight lock-striped pool of read-only SQLite connections for WAL concurrent reads.
pub struct SqliteReadPool {
    conns: Vec<parking_lot::Mutex<rusqlite::Connection>>,
    next: std::sync::atomic::AtomicUsize,
}

impl SqliteReadPool {
    pub fn open(path: &std::path::Path, size: usize, cache_kb: i64) -> anyhow::Result<Self> {
        use rusqlite::OpenFlags;
        let count = size.max(1);
        let flags = OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NO_MUTEX;
        let mut conns = Vec::with_capacity(count);
        for _ in 0..count {
            let conn = rusqlite::Connection::open_with_flags(path, flags)?;
            let _ = conn.pragma_update(None, "busy_timeout", 5000);
            let _ = conn.pragma_update(None, "query_only", "ON");
            let _ = conn.pragma_update(None, "cache_size", -cache_kb.abs());
            let _ = conn.pragma_update(None, "temp_store", "MEMORY");
            let _ = conn.pragma_update(None, "mmap_size", 67_108_864i64);
            conns.push(parking_lot::Mutex::new(conn));
        }
        Ok(Self {
            conns,
            next: std::sync::atomic::AtomicUsize::new(0),
        })
    }

    /// Borrow an uncontended read-only connection when possible, otherwise block on the next slot.
    pub fn get(&self) -> parking_lot::MutexGuard<'_, rusqlite::Connection> {
        let len = self.conns.len();
        let start = self.next.fetch_add(1, std::sync::atomic::Ordering::Relaxed) % len;
        for offset in 0..len {
            if let Some(g) = self.conns[(start + offset) % len].try_lock() {
                return g;
            }
        }
        self.conns[start].lock()
    }
}

fn is_link_local_or_metadata_ip(ip: std::net::IpAddr) -> bool {
    match ip {
        std::net::IpAddr::V4(v4) => v4.is_link_local() || v4.is_unspecified() || v4.is_broadcast() || v4.is_multicast(),
        std::net::IpAddr::V6(v6) => {
            v6.is_unspecified()
                || v6.is_multicast()
                || (v6.segments()[0] & 0xffc0) == 0xfe80
                || v6.to_ipv4_mapped().map(|v4| is_link_local_or_metadata_ip(std::net::IpAddr::V4(v4))).unwrap_or(false)
        }
    }
}

fn is_private_or_loopback_ip(ip: std::net::IpAddr) -> bool {
    match ip {
        std::net::IpAddr::V4(v4) => {
            v4.is_loopback()
                || v4.is_private()
                || (v4.octets()[0] == 100 && (v4.octets()[1] & 0xc0) == 64) // CGNAT 100.64.0.0/10
        }
        std::net::IpAddr::V6(v6) => {
            v6.is_loopback()
                || (v6.segments()[0] & 0xfe00) == 0xfc00 // ULA fc00::/7
                || v6.to_ipv4_mapped().map(|v4| is_private_or_loopback_ip(std::net::IpAddr::V4(v4))).unwrap_or(false)
        }
    }
}

/// Validate outbound HTTP(S) URLs against SSRF targets.
/// Always blocks link-local / cloud metadata addresses (169.254.0.0/16, fe80::/10, 0.0.0.0, ::, metadata.google.internal).
/// When `block_private` is true (e.g., webhooks), also blocks loopback and RFC1918/ULA ranges unless `LR_ALLOW_LOCAL_WEBHOOK=1`.
pub fn validate_outbound_url(raw: &str, block_private: bool) -> Result<url::Url, String> {
    let parsed = url::Url::parse(raw.trim()).map_err(|_| "URL 格式无效".to_string())?;
    if !matches!(parsed.scheme(), "http" | "https") {
        return Err("仅支持 HTTP / HTTPS 协议".into());
    }
    let host = parsed.host_str().ok_or_else(|| "URL 缺少有效主机名".to_string())?.trim().to_lowercase();
    if host.is_empty()
        || host == "metadata.google.internal"
        || host == "metadata"
        || host.ends_with(".metadata.google.internal")
    {
        return Err("拒绝访问云元数据或保留地址".into());
    }
    let allow_local = std::env::var("LR_ALLOW_LOCAL_WEBHOOK").map(|v| v == "1" || v.eq_ignore_ascii_case("true")).unwrap_or(false);
    let check_private = block_private && !allow_local;
    if check_private && (host == "localhost" || host.ends_with(".localhost")) {
        return Err("拒绝访问本机回环地址（如需本地 Webhook 请设置 LR_ALLOW_LOCAL_WEBHOOK=1）".into());
    }
    let host_unbracketed = host.trim_start_matches('[').trim_end_matches(']');
    if let Ok(ip) = host_unbracketed.parse::<std::net::IpAddr>() {
        if is_link_local_or_metadata_ip(ip) {
            return Err("拒绝访问链路本地或云元数据 IP".into());
        }
        if check_private && is_private_or_loopback_ip(ip) {
            return Err("拒绝访问内网或回环 IP（如需本地 Webhook 请设置 LR_ALLOW_LOCAL_WEBHOOK=1）".into());
        }
    } else if check_private {
        // Resolve hostnames for strict webhook destinations to prevent DNS rebinding to loopback/metadata IPs.
        let port = parsed.port_or_known_default().unwrap_or(80);
        if let Ok(addrs) = std::net::ToSocketAddrs::to_socket_addrs(&(host_unbracketed, port)) {
            for addr in addrs {
                let ip = addr.ip();
                if is_link_local_or_metadata_ip(ip) || is_private_or_loopback_ip(ip) {
                    return Err("目标域名解析到内网、回环或保留地址，已拒绝".into());
                }
            }
        }
    }
    Ok(parsed)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn coercions_follow_python() {
        let o = json!({"a": 0, "b": "x", "c": null, "d": 3.0, "e": "12", "f": true});
        assert_eq!(s(&o, "a"), "");
        assert_eq!(s(&o, "b"), "x");
        assert_eq!(s(&o, "c"), "");
        assert_eq!(s(&o, "d"), "3.0");
        assert_eq!(i(&o, "e", 0), 12);
        assert_eq!(i(&o, "missing", 7), 7);
        assert!(b(&o, "f"));
        assert!(!b(&o, "a"));
    }

    #[test]
    fn token_shapes() {
        assert_eq!(token_urlsafe(32).len(), 43);
        assert_eq!(token_hex(16).len(), 32);
    }

    #[test]
    fn outbound_url_ssrf_guard() {
        assert!(validate_outbound_url("http://169.254.169.254/latest/meta-data/", false).is_err());
        assert!(validate_outbound_url("http://metadata.google.internal/computeMetadata/v1/", false).is_err());
        assert!(validate_outbound_url("file:///etc/passwd", false).is_err());
        assert!(validate_outbound_url("http://127.0.0.1:8880/hook", true).is_err());
        assert!(validate_outbound_url("http://192.168.1.5/hook", true).is_err());
        // Local Ollama allowed when block_private == false
        assert!(validate_outbound_url("http://127.0.0.1:11434/v1", false).is_ok());
        assert!(validate_outbound_url("https://open.feishu.cn/open-apis/bot/v2/hook/abc", true).is_ok());
    }
}

/// Python `round(x)` (round half to even) as an integer.
pub fn py_round(x: f64) -> i64 {
    if !x.is_finite() {
        return 0;
    }
    let t = x.trunc();
    if (x - t).abs() == 0.5 {
        (2.0 * (x / 2.0).round()) as i64
    } else {
        x.round() as i64
    }
}

/// Python `round(x, n)` for n >= 0 (correctly rounded, half to even on the exact value).
pub fn py_round_n(x: f64, n: usize) -> f64 {
    if !x.is_finite() {
        return x;
    }
    format!("{:.*}", n, x).parse().unwrap_or(x)
}

/// A JSON number that prints like Python's float repr for rounded values.
pub fn jf(x: f64) -> serde_json::Value {
    serde_json::Number::from_f64(x).map(serde_json::Value::Number).unwrap_or(serde_json::Value::Null)
}

/// Python `s or default` for strings.
pub fn or(s: String, default: &str) -> String {
    if s.is_empty() {
        default.to_string()
    } else {
        s
    }
}
