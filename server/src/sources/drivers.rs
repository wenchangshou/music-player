//! Storage drivers: WebDAV (with OpenList/AList API fallback and direct-CDN 302 resolution),
//! SMB2/3 (via the system libsmbclient, loaded at runtime) and local / FUSE directories.

use crate::util;
use anyhow::{anyhow, bail, Result};
use parking_lot::Mutex;
use percent_encoding::{percent_decode_str, utf8_percent_encode, AsciiSet, NON_ALPHANUMERIC};
use reqwest::blocking::{Client, Response};
use reqwest::Method;
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};
use std::io::{Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant};

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct DirEntry {
    pub name: String,
    pub rel_path: String,
    pub is_dir: bool,
    pub size: i64,
    pub etag: String,
    pub mtime: String,
}

/// An opened (possibly ranged) byte stream.
pub struct StreamResp {
    pub status: u16,
    pub headers: Vec<(String, String)>,
    pub body: Box<dyn Read + Send>,
}

pub type Progress<'a> = Option<&'a (dyn Fn(u64, u64) + Sync)>;

pub trait Driver: Send + Sync {
    fn test_connection(&self) -> Result<()>;
    fn list_dir(&self, rel_path: &str) -> Result<Vec<DirEntry>>;
    fn read_range(&self, rel_path: &str, start: u64, length: usize) -> Result<Vec<u8>>;
    fn read_bytes(&self, rel_path: &str, max_bytes: usize) -> Result<Vec<u8>>;
    fn write_text(&self, rel_path: &str, text: &str) -> Result<()>;
    fn ensure_dir(&self, rel_dir: &str) -> Result<()>;
    fn upload_file(&self, rel_path: &str, local: &Path, content_type: &str, progress: Progress, max_bps: u64) -> Result<()>;
    fn file_size(&self, rel_path: &str) -> i64;
    fn delete_file(&self, rel_path: &str) -> bool;
    fn rename_entry(&self, _from_rel: &str, _to_rel: &str, _is_dir: bool) -> Result<()> {
        bail!("当前存储源暂不支持重命名或移动操作")
    }
    fn delete_entry(&self, rel_path: &str, is_dir: bool) -> Result<()> {
        if is_dir {
            bail!("当前存储源暂不支持删除目录")
        }
        if self.delete_file(rel_path) {
            Ok(())
        } else {
            bail!("删除文件失败")
        }
    }
    fn open_stream(&self, rel_path: &str, range: Option<&str>, known_size: i64) -> Result<StreamResp>;
    /// A browser-reachable cloud CDN URL for this file, when the source can hand one out.
    fn resolve_direct_redirect(&self, _rel_path: &str, _client_ua: &str, _require_https: bool) -> Option<String> {
        None
    }
    /// Drop any cached direct-CDN URL and refresh upstream directory cache after overwriting a file.
    fn invalidate_redirect_cache(&self, _rel_path: &str) {}
    /// Proactively ask upstream storage (e.g. OpenList / AList) to refresh its directory cache.
    fn refresh_upstream_cache(&self, _rel_path: &str) -> Result<bool> {
        Ok(false)
    }
    /// Absolute local filesystem path, for drivers backed by local storage.
    fn local_path(&self, _rel_path: &str) -> Option<PathBuf> {
        None
    }
}

/// Parse 'bytes=start-end' into inclusive (start, end). `Some((total, -1))` means unsatisfiable.
pub fn parse_http_range(range: Option<&str>, total: i64) -> Option<(i64, i64)> {
    let r = range?;
    if !r.starts_with("bytes=") || total <= 0 {
        return None;
    }
    let spec = r[6..].split(',').next().unwrap_or("").trim();
    let (left, right) = spec.split_once('-')?;
    let (left, right) = (left.trim(), right.trim());
    let (start, end) = if left.is_empty() {
        let suffix: i64 = right.parse().ok()?;
        if suffix <= 0 {
            return None;
        }
        ((total - suffix).max(0), total - 1)
    } else {
        let s: i64 = left.parse().ok()?;
        let e: i64 = if right.is_empty() { total - 1 } else { right.parse().ok()? };
        (s, e)
    };
    if start < 0 || start >= total {
        return Some((total, -1));
    }
    let end = end.min(total - 1);
    if end < start {
        return None;
    }
    Some((start, end))
}

pub fn normalize_rel_path(path: &str) -> Result<String> {
    if path.is_empty() {
        return Ok(String::new());
    }
    let cleaned = path.replace('\\', "/");
    let cleaned = cleaned.trim_matches('/');
    if cleaned.is_empty() || cleaned == "." {
        return Ok(String::new());
    }
    let parts: Vec<&str> = cleaned.split('/').filter(|p| !p.is_empty() && *p != ".").collect();
    if parts.iter().any(|p| *p == "..") {
        bail!("非法相对路径");
    }
    Ok(parts.join("/"))
}

pub fn dirname(p: &str) -> &str {
    p.rfind('/').map(|i| &p[..i]).unwrap_or("")
}

pub fn basename(p: &str) -> &str {
    p.rsplit('/').next().unwrap_or(p)
}

/// Read in chunks, throttle to `max_bps` and report progress.
struct ProgressReader<R: Read> {
    inner: R,
    total: u64,
    sent: u64,
    progress: Option<std::sync::mpsc::SyncSender<u64>>,
    max_bps: u64,
    start: Instant,
}

impl<R: Read> Read for ProgressReader<R> {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        let mut cap = buf.len().min(262_144);
        if self.max_bps > 0 {
            cap = cap.min((self.max_bps / 4).max(16_384) as usize);
        }
        let n = self.inner.read(&mut buf[..cap])?;
        if n > 0 {
            self.sent += n as u64;
            if self.max_bps > 0 {
                let expected = self.sent as f64 / self.max_bps as f64;
                let elapsed = self.start.elapsed().as_secs_f64();
                if expected > elapsed + 0.005 {
                    std::thread::sleep(Duration::from_secs_f64((expected - elapsed).min(1.0)));
                }
            }
            if let Some(p) = &self.progress {
                if self.sent >= self.total || self.sent % 262_144 < n as u64 {
                    let _ = p.send(self.sent);
                }
            }
        }
        Ok(n)
    }
}

fn copy_with_progress(src: &Path, dst: &mut dyn std::io::Write, progress: Progress, max_bps: u64) -> Result<()> {
    let f = std::fs::File::open(src)?;
    let total = f.metadata()?.len();
    let mut r = ProgressReader { inner: f, total, sent: 0, progress: None, max_bps, start: Instant::now() };
    // Larger sequential writes are particularly helpful on SMB and FUSE. Report
    // a chunk only once the destination has accepted it, never on source read.
    let mut buf = vec![0; 262_144];
    loop {
        let n = match r.read(&mut buf) {
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            n => n?,
        };
        if n == 0 {
            break;
        }
        dst.write_all(&buf[..n])?;
        if let Some(p) = progress {
            p(r.sent, total);
        }
    }
    if r.sent != total {
        bail!("写入文件大小不符: {}/{} B", r.sent, total);
    }
    Ok(())
}

// reqwest owns its body reader ('static), while the caller lends us a callback.
// A bounded counter channel bridges their lifetimes without buffering the music
// in memory or reporting a completed upload before the PUT even starts.
fn send_file(
    request: reqwest::blocking::RequestBuilder,
    path: &Path,
    total: u64,
    progress: Progress,
    max_bps: u64,
) -> Result<Response> {
    use reqwest::blocking::Body;
    let file = std::fs::File::open(path)?;
    if progress.is_none() && max_bps == 0 {
        return Ok(request.body(Body::sized(file, total)).send()?);
    }
    std::thread::scope(|scope| {
        let progress = progress.map(|report| {
            let (tx, rx) = std::sync::mpsc::sync_channel(1);
            scope.spawn(move || {
                for sent in rx {
                    report(sent, total);
                }
            });
            tx
        });
        let reader = ProgressReader { inner: file, total, sent: 0, progress, max_bps, start: Instant::now() };
        Ok(request.body(Body::sized(reader, total)).send()?)
    })
}

// ==========================================================================================
// WebDAV
// ==========================================================================================

const PATH_SET: &AsciiSet = &NON_ALPHANUMERIC.remove(b'_').remove(b'.').remove(b'-').remove(b'~').remove(b'/');
const PROPFIND_BODY: &str = r#"<?xml version="1.0" encoding="utf-8"?><D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/><D:getcontentlength/><D:getlastmodified/><D:getetag/><D:displayname/></D:prop></D:propfind>"#;

pub fn quote_path(p: &str) -> String {
    utf8_percent_encode(p, PATH_SET).to_string()
}

pub fn unquote(p: &str) -> String {
    percent_decode_str(p).decode_utf8_lossy().into_owned()
}

pub struct WebDavDriver {
    scheme: String,
    netloc: String,
    root_path: String,
    username: String,
    password: String,
    client: Client,
    no_redirect: Client,
    alist: Client,
    user_agent: String,
    use_alist_api: Mutex<bool>,
    alist_token: Mutex<(String, f64)>,
    is_baidu_path: bool,
    direct_302: bool,
    redirect_cache: Mutex<HashMap<(String, String), (f64, String)>>,
    known_dirs: Mutex<HashSet<String>>,
}

impl WebDavDriver {
    pub fn new(config: &Value) -> Result<Self> {
        let mut raw_url = util::st(config, "url");
        if raw_url.is_empty() {
            bail!("WebDAV 地址不能为空");
        }
        if !raw_url.starts_with("http://") && !raw_url.starts_with("https://") {
            raw_url = format!("http://{raw_url}");
        }
        let parsed = url::Url::parse(&raw_url).map_err(|e| anyhow!("WebDAV 地址无效: {e}"))?;
        let scheme = parsed.scheme().to_string();
        let netloc = match parsed.port() {
            Some(p) => format!("{}:{p}", parsed.host_str().unwrap_or("")),
            None => parsed.host_str().unwrap_or("").to_string(),
        };
        let base_path = unquote(parsed.path());
        let base_path = base_path.trim_end_matches('/').to_string();
        let subpath = normalize_rel_path(&util::s(config, "subpath"))?;
        let mut root = if subpath.is_empty() { base_path.clone() } else { format!("{base_path}/{subpath}") };
        if root.is_empty() {
            root = "/".into();
        }
        if !root.starts_with('/') {
            root = format!("/{root}");
        }
        let hint = format!("{raw_url}/{subpath}").to_lowercase();
        let ua = if ["baidu", "百度", ":5244", ":19798"].iter().any(|k| hint.contains(k)) { "pan.baidu.com" } else { "ListeningRoomWeb/1.0" };
        let build = |redirect: bool| -> Result<Client> {
            let mut b = Client::builder().no_proxy().connect_timeout(Duration::from_secs(10)).timeout(None::<Duration>).pool_max_idle_per_host(24);
            if !redirect {
                b = b.redirect(reqwest::redirect::Policy::none());
            }
            Ok(b.build()?)
        };
        Ok(Self {
            scheme,
            netloc,
            root_path: root,
            username: util::st(config, "username"),
            password: util::s(config, "password"),
            client: build(true)?,
            no_redirect: build(false)?,
            alist: build(true)?,
            user_agent: ua.to_string(),
            use_alist_api: Mutex::new(false),
            alist_token: Mutex::new((String::new(), 0.0)),
            is_baidu_path: hint.contains("/baidu") || hint.contains("百度"),
            direct_302: util::b_or(config, "direct302", true),
            redirect_cache: Mutex::new(HashMap::new()),
            known_dirs: Mutex::new(HashSet::new()),
        })
    }

    fn full_path(&self, rel: &str, is_dir: bool) -> Result<String> {
        let rel = normalize_rel_path(rel)?;
        let mut full = if rel.is_empty() { self.root_path.clone() } else { format!("{}/{rel}", self.root_path.trim_end_matches('/')) };
        if !full.starts_with('/') {
            full = format!("/{full}");
        }
        if is_dir && !full.ends_with('/') {
            full.push('/');
        }
        Ok(full)
    }

    fn origin_url(&self, path: &str) -> String {
        format!("{}://{}{}", self.scheme, self.netloc, path)
    }

    fn build_url(&self, rel: &str, is_dir: bool) -> Result<String> {
        Ok(self.origin_url(&quote_path(&self.full_path(rel, is_dir)?)))
    }

    fn req(&self, client: &Client, method: Method, url: &str) -> reqwest::blocking::RequestBuilder {
        let mut r = client.request(method, url).header("User-Agent", &self.user_agent);
        if !self.username.is_empty() {
            r = r.basic_auth(&self.username, Some(&self.password));
        }
        r
    }

    fn propfind(&self, url: &str, depth: &str, timeout: u64) -> Result<Response> {
        Ok(self
            .req(&self.client, Method::from_bytes(b"PROPFIND").unwrap(), url)
            .header("Depth", depth)
            .header("Content-Type", "application/xml; charset=utf-8")
            .body(PROPFIND_BODY)
            .timeout(Duration::from_secs(timeout))
            .send()?)
    }

    fn parse_multistatus(&self, xml: &str, req_unquoted: &str) -> Result<Vec<DirEntry>> {
        let doc = roxmltree::Document::parse(xml).map_err(|e| anyhow!("WebDAV 响应解析失败: {e}"))?;
        let req_clean = {
            let r = req_unquoted.trim_end_matches('/');
            if r.is_empty() { "/".to_string() } else { r.to_string() }
        };
        let root_clean = self.root_path.trim_end_matches('/').to_string();
        let tag = |n: &roxmltree::Node| n.tag_name().name().to_lowercase();
        let mut out = Vec::new();
        for resp in doc.descendants().filter(|n| n.is_element() && tag(n) == "response") {
            let (mut href, mut is_dir, mut size, mut etag, mut mtime, mut ok_prop) = (String::new(), false, 0i64, String::new(), String::new(), false);
            for child in resp.children().filter(|n| n.is_element()) {
                match tag(&child).as_str() {
                    "href" => href = child.text().unwrap_or("").trim().to_string(),
                    "propstat" => {
                        let mut status_ok = true;
                        for sub in child.children().filter(|n| n.is_element() && tag(n) == "status") {
                            if let Some(t) = sub.text() {
                                status_ok = t.contains(" 200 ") || t.ends_with(" 200");
                            }
                        }
                        if !status_ok {
                            continue;
                        }
                        ok_prop = true;
                        for prop in child.children().filter(|n| n.is_element() && tag(n) == "prop") {
                            for p in prop.children().filter(|n| n.is_element()) {
                                let text = p.text().unwrap_or("").trim();
                                match tag(&p).as_str() {
                                    "resourcetype" => {
                                        if p.children().any(|rt| rt.is_element() && tag(&rt) == "collection") {
                                            is_dir = true;
                                        }
                                    }
                                    "getcontentlength" if !text.is_empty() => {
                                        if let Ok(v) = text.parse::<i64>() {
                                            size = v.max(0);
                                        }
                                    }
                                    "getetag" if !text.is_empty() => etag = text.trim_matches('"').to_string(),
                                    "getlastmodified" if !text.is_empty() => mtime = text.to_string(),
                                    _ => {}
                                }
                            }
                        }
                    }
                    _ => {}
                }
            }
            if href.is_empty() || !ok_prop {
                continue;
            }
            let href_path = match url::Url::parse(&href) {
                Ok(u) => unquote(u.path()),
                Err(_) => unquote(href.split(['?', '#']).next().unwrap_or("")),
            };
            if href_path.ends_with('/') {
                is_dir = true;
            }
            let href_clean = {
                let h = href_path.trim_end_matches('/');
                if h.is_empty() { "/".to_string() } else { h.to_string() }
            };
            if href_clean == req_clean {
                continue;
            }
            let name = basename(&href_clean).to_string();
            if name.is_empty() || name.starts_with('.') {
                continue;
            }
            let child_rel = if !root_clean.is_empty() && href_clean.starts_with(&format!("{root_clean}/")) {
                href_clean[root_clean.len() + 1..].to_string()
            } else {
                let parent_rel = if href_clean.starts_with(&root_clean) && req_clean.len() >= root_clean.len() {
                    normalize_rel_path(&req_clean[root_clean.len()..]).unwrap_or_default()
                } else {
                    String::new()
                };
                format!("{parent_rel}/{name}").trim_matches('/').to_string()
            };
            out.push(DirEntry { name, rel_path: child_rel, is_dir, size, etag, mtime });
        }
        out.sort_by_cached_key(|e| (!e.is_dir, e.name.to_lowercase()));
        Ok(out)
    }

    fn can_use_alist(&self) -> bool {
        !self.username.is_empty() && (self.root_path == "/dav" || self.root_path.starts_with("/dav/"))
    }

    fn alist_fs_path(&self, rel: &str) -> String {
        let sub = self.root_path.strip_prefix("/dav").unwrap_or(&self.root_path).trim_end_matches('/');
        let rel = normalize_rel_path(rel).unwrap_or_default();
        let joined = format!("{sub}/{rel}").trim_matches('/').to_string();
        format!("/{joined}")
    }

    fn alist_token(&self, force: bool) -> Result<String> {
        let mut tok = self.alist_token.lock();
        let now = util::now_f64();
        if !force && !tok.0.is_empty() && now < tok.1 {
            return Ok(tok.0.clone());
        }
        let resp = self
            .alist
            .post(self.origin_url("/api/auth/login"))
            .json(&json!({"username": self.username, "password": self.password}))
            .timeout(Duration::from_secs(20))
            .send()?;
        let status = resp.status().as_u16();
        let data: Value = resp.json().unwrap_or(json!({}));
        let t = util::s(data.get("data").unwrap_or(&Value::Null), "token");
        if status != 200 || data.get("code").and_then(Value::as_i64) != Some(200) || t.is_empty() {
            let msg = util::s(&data, "message");
            bail!("OpenList/AList 登录失败: {}", if msg.is_empty() { status.to_string() } else { msg });
        }
        *tok = (t.clone(), now + 3600.0 * 12.0);
        Ok(t)
    }

    fn alist_refresh_ancestors(&self, fs_dir: &str, token: &str) {
        let mut cur = String::new();
        for part in fs_dir.split('/').filter(|p| !p.is_empty()) {
            cur = format!("{cur}/{part}");
            let _ = self
                .alist
                .post(self.origin_url("/api/fs/list"))
                .header("Authorization", token)
                .json(&json!({"path": cur, "page": 1, "per_page": 1, "refresh": true}))
                .timeout(Duration::from_secs(20))
                .send();
        }
    }

    fn alist_put(&self, rel: &str, payload: AlistPayload, content_type: &str, progress: Progress, max_bps: u64) -> Result<()> {
        let fs_path = self.alist_fs_path(rel);
        let size = match &payload {
            AlistPayload::File(p) => std::fs::metadata(p)?.len(),
            AlistPayload::Bytes(b) => b.len() as u64,
        };
        for attempt in 0..2 {
            let tok = self.alist_token(attempt > 0)?;
            let rb = self
                .alist
                .put(self.origin_url("/api/fs/put"))
                .header("Authorization", &tok)
                .header("File-Path", quote_path(&fs_path))
                .header("Content-Type", content_type)
                .header("Content-Length", size.to_string());
            let resp = match &payload {
                AlistPayload::File(p) => send_file(rb.timeout(Duration::from_secs(600)), p, size, progress, max_bps)?,
                AlistPayload::Bytes(b) => rb.body(b.clone()).timeout(Duration::from_secs(60)).send()?,
            };
            let status = resp.status().as_u16();
            let j: Value = resp.json().unwrap_or(json!({}));
            let code = j.get("code").and_then(Value::as_i64).unwrap_or(status as i64);
            let msg = util::s(&j, "message");
            if status == 200 && code == 200 {
                return Ok(());
            }
            if attempt == 0 && (msg.contains("already exists") || msg.contains("已存在") || msg.contains("20004")) {
                self.alist_refresh_ancestors(dirname(&fs_path), &tok);
                continue;
            }
            if attempt == 0 && code == 401 {
                continue;
            }
            bail!("WebDAV/OpenList 上传失败 ({code}): {}", if msg.is_empty() { status.to_string() } else { msg });
        }
        Ok(())
    }

    fn is_browser_direct_cdn_url(target: &str, require_https: bool) -> bool {
        let Ok(u) = url::Url::parse(target) else { return false };
        if !["http", "https"].contains(&u.scheme()) || (require_https && u.scheme() != "https") {
            return false;
        }
        let host = u.host_str().unwrap_or("").to_lowercase();
        if host.is_empty() || ["127.0.0.1", "localhost", "::1", "[::1]"].contains(&host.as_str()) {
            return false;
        }
        // Baidu PCS CDN enforces User-Agent: pan.baidu.com and returns 403 to standard browsers.
        !(host.ends_with("baidupcs.com") || host.ends_with("baidu.com"))
    }
}

enum AlistPayload {
    File(PathBuf),
    Bytes(Vec<u8>),
}

impl Driver for WebDavDriver {
    fn test_connection(&self) -> Result<()> {
        let resp = self.propfind(&self.build_url("", true)?, "0", 15)?;
        match resp.status().as_u16() {
            200 | 207 => Ok(()),
            401 => bail!("WebDAV 认证失败，请检查用户名和密码"),
            404 => bail!("WebDAV 路径不存在: {}", self.root_path),
            s => bail!("WebDAV 连接失败 (HTTP {s})"),
        }
    }

    fn list_dir(&self, rel: &str) -> Result<Vec<DirEntry>> {
        let req_unquoted = self.full_path(rel, true)?;
        let resp = self.propfind(&self.build_url(rel, true)?, "1", 30)?;
        match resp.status().as_u16() {
            401 => bail!("WebDAV 认证失败"),
            404 => bail!("目录不存在: {}", if rel.is_empty() { "/" } else { rel }),
            200 | 207 => {}
            s => bail!("WebDAV 读取目录失败 (HTTP {s})"),
        }
        let text = resp.text()?;
        self.parse_multistatus(&text, &req_unquoted)
    }

    fn read_range(&self, rel: &str, start: u64, length: usize) -> Result<Vec<u8>> {
        let end = start + length.max(1) as u64 - 1;
        let resp = self
            .req(&self.client, Method::GET, &self.build_url(rel, false)?)
            .header("Range", format!("bytes={start}-{end}"))
            .timeout(Duration::from_secs(35))
            .send()?;
        let s = resp.status().as_u16();
        if s != 200 && s != 206 {
            bail!("WebDAV 读取失败 (HTTP {s})");
        }
        let mut buf = Vec::with_capacity(length);
        resp.take(length as u64).read_to_end(&mut buf)?;
        Ok(buf)
    }

    fn read_bytes(&self, rel: &str, max_bytes: usize) -> Result<Vec<u8>> {
        let resp = self.req(&self.client, Method::GET, &self.build_url(rel, false)?).timeout(Duration::from_secs(40)).send()?;
        match resp.status().as_u16() {
            404 => bail!("文件不存在: {rel}"),
            200 | 206 => {}
            s => bail!("WebDAV 读取失败 (HTTP {s})"),
        }
        let mut buf = Vec::new();
        resp.take(max_bytes as u64 + 1).read_to_end(&mut buf)?;
        if buf.len() > max_bytes {
            bail!("文件超出大小限制");
        }
        Ok(buf)
    }

    fn write_text(&self, rel: &str, text: &str) -> Result<()> {
        let bytes = text.as_bytes().to_vec();
        if *self.use_alist_api.lock() && self.can_use_alist() {
            return self.alist_put(rel, AlistPayload::Bytes(bytes), "text/plain; charset=utf-8", None, 0);
        }
        let parent = dirname(&normalize_rel_path(rel)?).to_string();
        if !parent.is_empty() {
            self.ensure_dir(&parent)?;
        }
        let resp = self
            .req(&self.client, Method::PUT, &self.build_url(rel, false)?)
            .header("Content-Type", "text/plain; charset=utf-8")
            .body(bytes.clone())
            .timeout(Duration::from_secs(35))
            .send()?;
        match resp.status().as_u16() {
            200 | 201 | 204 => Ok(()),
            403 if self.can_use_alist() => {
                *self.use_alist_api.lock() = true;
                self.alist_put(rel, AlistPayload::Bytes(bytes), "text/plain; charset=utf-8", None, 0)
            }
            s => bail!("WebDAV 写入失败 (HTTP {s})"),
        }
    }

    fn ensure_dir(&self, rel_dir: &str) -> Result<()> {
        if *self.use_alist_api.lock() {
            return Ok(());
        }
        let clean = normalize_rel_path(rel_dir)?;
        if clean.is_empty() || self.known_dirs.lock().contains(&clean) {
            return Ok(());
        }
        let mut cur = String::new();
        for part in clean.split('/') {
            cur = format!("{cur}/{part}").trim_matches('/').to_string();
            if self.known_dirs.lock().contains(&cur) {
                continue;
            }
            let resp = self.req(&self.client, Method::from_bytes(b"MKCOL").unwrap(), &self.build_url(&cur, true)?).timeout(Duration::from_secs(35)).send()?;
            match resp.status().as_u16() {
                200 | 201 | 204 | 301 | 405 => {
                    let mut kd = self.known_dirs.lock();
                    if kd.len() >= 4096 {
                        kd.clear();
                    }
                    kd.insert(cur.clone());
                }
                403 if self.can_use_alist() => {
                    *self.use_alist_api.lock() = true;
                    return Ok(());
                }
                409 => bail!("WebDAV 创建父目录失败: {cur}"),
                _ => {}
            }
        }
        Ok(())
    }

    fn upload_file(&self, rel: &str, local: &Path, content_type: &str, progress: Progress, max_bps: u64) -> Result<()> {
        let clean = normalize_rel_path(rel)?;
        if *self.use_alist_api.lock() && self.can_use_alist() {
            return self.alist_put(&clean, AlistPayload::File(local.to_path_buf()), content_type, progress, max_bps);
        }
        let parent = dirname(&clean).to_string();
        if !parent.is_empty() {
            self.ensure_dir(&parent)?;
        }
        if *self.use_alist_api.lock() && self.can_use_alist() {
            return self.alist_put(&clean, AlistPayload::File(local.to_path_buf()), content_type, progress, max_bps);
        }
        let size = std::fs::metadata(local)?.len();
        let req_builder = self
            .req(&self.client, Method::PUT, &self.build_url(&clean, false)?)
            .header("Content-Type", content_type)
            .header("Content-Length", size.to_string())
            .timeout(Duration::from_secs(615));
        let resp = send_file(req_builder, local, size, progress, max_bps)?;
        match resp.status().as_u16() {
            200 | 201 | 204 => Ok(()),
            403 if self.can_use_alist() => {
                *self.use_alist_api.lock() = true;
                self.alist_put(&clean, AlistPayload::File(local.to_path_buf()), content_type, progress, max_bps)
            }
            s => bail!("WebDAV 上传文件失败 (HTTP {s})"),
        }
    }

    fn file_size(&self, rel: &str) -> i64 {
        let Ok(clean) = normalize_rel_path(rel) else { return -1 };
        if let Ok(url) = self.build_url(&clean, false) {
            if let Ok(resp) = self.req(&self.client, Method::HEAD, &url).timeout(Duration::from_secs(30)).send() {
                if matches!(resp.status().as_u16(), 200 | 206) {
                    if let Some(cl) = resp.headers().get("Content-Length").and_then(|v| v.to_str().ok()) {
                        if let Ok(n) = cl.parse::<i64>() {
                            return n;
                        }
                    }
                }
            }
        }
        if let Ok(entries) = self.list_dir(dirname(&clean)) {
            let base = basename(&clean);
            if let Some(e) = entries.iter().find(|e| !e.is_dir && e.name == base) {
                return e.size;
            }
        }
        -1
    }

    fn delete_file(&self, rel: &str) -> bool {
        let Ok(url) = normalize_rel_path(rel).and_then(|c| self.build_url(&c, false)) else { return false };
        self.req(&self.client, Method::DELETE, &url)
            .timeout(Duration::from_secs(40))
            .send()
            .map(|r| matches!(r.status().as_u16(), 200 | 202 | 204 | 404))
            .unwrap_or(false)
    }

    fn rename_entry(&self, from_rel: &str, to_rel: &str, is_dir: bool) -> Result<()> {
        let from_clean = normalize_rel_path(from_rel)?;
        let to_clean = normalize_rel_path(to_rel)?;
        if from_clean.is_empty() || to_clean.is_empty() {
            bail!("源路径与目标路径不能为空");
        }
        if from_clean == to_clean {
            return Ok(());
        }
        let parent = dirname(&to_clean).to_string();
        if !parent.is_empty() {
            let _ = self.ensure_dir(&parent);
        }
        let src_url = self.build_url(&from_clean, is_dir)?;
        let dst_url = self.build_url(&to_clean, is_dir)?;
        let move_method = Method::from_bytes(b"MOVE")?;
        let resp = self
            .req(&self.client, move_method, &src_url)
            .header("Destination", dst_url)
            .header("Overwrite", "F")
            .timeout(Duration::from_secs(45))
            .send()?;
        match resp.status().as_u16() {
            200 | 201 | 204 => Ok(()),
            412 => bail!("目标位置已存在同名文件或目录"),
            s => bail!("WebDAV 移动/重命名失败 (HTTP {s})"),
        }
    }

    fn delete_entry(&self, rel: &str, is_dir: bool) -> Result<()> {
        let clean = normalize_rel_path(rel)?;
        if clean.is_empty() {
            bail!("禁止删除存储根目录");
        }
        let url = self.build_url(&clean, is_dir)?;
        let resp = self
            .req(&self.client, Method::DELETE, &url)
            .timeout(Duration::from_secs(45))
            .send()?;
        match resp.status().as_u16() {
            200 | 202 | 204 | 404 => Ok(()),
            s => bail!("WebDAV 删除失败 (HTTP {s})"),
        }
    }

    fn resolve_direct_redirect(&self, rel: &str, client_ua: &str, require_https: bool) -> Option<String> {
        if !self.direct_302 || self.is_baidu_path {
            return None;
        }
        let ua = if client_ua.trim().is_empty() {
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 Chrome/131.0 Safari/537.36".to_string()
        } else {
            client_ua.trim().to_string()
        };
        let key = (normalize_rel_path(rel).ok()?, format!("{}:{}", util::clip(&ua, 64), require_https as i32));
        let now = util::now_f64();
        if let Some((exp, loc)) = self.redirect_cache.lock().get(&key) {
            if *exp > now {
                return if loc.is_empty() { None } else { Some(loc.clone()) };
            }
        }
        let mut loc = String::new();
        let mut blocked = false;
        if let Ok(url) = self.build_url(rel, false) {
            let mut r = self.no_redirect.get(&url).header("User-Agent", &ua).header("Range", "bytes=0-1").timeout(Duration::from_secs(13));
            if !self.username.is_empty() {
                r = r.basic_auth(&self.username, Some(&self.password));
            }
            if let Ok(resp) = r.send() {
                if matches!(resp.status().as_u16(), 301 | 302 | 303 | 307 | 308) {
                    let mut cand = resp.headers().get("Location").and_then(|v| v.to_str().ok()).unwrap_or("").trim().to_string();
                    if cand.starts_with('/') {
                        cand = self.origin_url(&cand);
                    }
                    if Self::is_browser_direct_cdn_url(&cand, require_https) {
                        loc = cand;
                    } else if !cand.is_empty() {
                        blocked = true;
                    }
                }
            }
        }
        if loc.is_empty() && !blocked && self.can_use_alist() {
            if let Ok(tok) = self.alist_token(false) {
                if let Ok(r) = self
                    .alist
                    .post(self.origin_url("/api/fs/get"))
                    .header("Authorization", tok)
                    .header("User-Agent", &ua)
                    .json(&json!({"path": self.alist_fs_path(rel)}))
                    .timeout(Duration::from_secs(13))
                    .send()
                {
                    if r.status().as_u16() == 200 {
                        let j: Value = r.json().unwrap_or(json!({}));
                        let raw = util::st(j.get("data").unwrap_or(&Value::Null), "raw_url");
                        if Self::is_browser_direct_cdn_url(&raw, require_https) {
                            loc = raw;
                        }
                    }
                }
            }
        }
        let mut cache = self.redirect_cache.lock();
        if cache.len() > 512 {
            cache.clear();
        }
        if !loc.is_empty() {
            cache.insert(key, (now + 180.0, loc.clone()));
            Some(loc)
        } else {
            cache.insert(key, (now + 300.0, String::new()));
            None
        }
    }

    fn invalidate_redirect_cache(&self, rel: &str) {
        let Ok(clean) = normalize_rel_path(rel) else { return };
        self.redirect_cache.lock().retain(|(k_rel, _), _| k_rel != &clean);
        if self.can_use_alist() {
            if let Ok(tok) = self.alist_token(false) {
                let fs_path = self.alist_fs_path(&clean);
                let parent = dirname(&fs_path);
                let _ = self
                    .alist
                    .post(self.origin_url("/api/fs/list"))
                    .header("Authorization", &tok)
                    .json(&json!({"path": if parent.is_empty() { "/" } else { parent }, "refresh": true, "page": 1, "per_page": 1}))
                    .timeout(Duration::from_secs(12))
                    .send();
            }
        }
    }

    fn refresh_upstream_cache(&self, rel: &str) -> Result<bool> {
        self.redirect_cache.lock().clear();
        if !self.can_use_alist() {
            return Ok(false);
        }
        let clean = if rel.trim().is_empty() { String::new() } else { normalize_rel_path(rel)? };
        let fs_path = self.alist_fs_path(&clean);
        let path_arg = if fs_path.is_empty() { "/".to_string() } else { fs_path };
        for attempt in 0..2 {
            let tok = self.alist_token(attempt > 0)?;
            let resp = self
                .alist
                .post(self.origin_url("/api/fs/list"))
                .header("Authorization", &tok)
                .json(&json!({"path": path_arg, "refresh": true, "page": 1, "per_page": 1}))
                .timeout(Duration::from_secs(20))
                .send()?;
            let status = resp.status().as_u16();
            if (status == 401 || status == 403) && attempt == 0 {
                continue;
            }
            if status == 200 {
                let body: Value = resp.json().unwrap_or_else(|_| json!({}));
                let code = body.get("code").and_then(Value::as_i64).unwrap_or(200);
                if code == 401 && attempt == 0 {
                    continue;
                }
                return Ok(code == 200);
            }
            return Ok(false);
        }
        Ok(false)
    }

    fn open_stream(&self, rel: &str, range: Option<&str>, known_size: i64) -> Result<StreamResp> {
        let mut r = self.req(&self.client, Method::GET, &self.build_url(rel, false)?);
        if let Some(rg) = range.filter(|r| !r.is_empty()) {
            r = r.header("Range", rg);
        }
        let resp = r.send()?;
        let status = resp.status().as_u16();
        if status == 416 {
            return Ok(StreamResp {
                status: 416,
                headers: vec![("Content-Range".into(), format!("bytes */{known_size}"))],
                body: Box::new(std::io::empty()),
            });
        }
        if status != 200 && status != 206 {
            bail!("上游音频流打开失败 (HTTP {status})");
        }
        let mut headers = vec![("Accept-Ranges".to_string(), "bytes".to_string())];
        for h in ["Content-Length", "Content-Range", "ETag", "Last-Modified"] {
            if let Some(v) = resp.headers().get(h).and_then(|v| v.to_str().ok()).filter(|v| !v.is_empty()) {
                headers.push((h.to_string(), v.to_string()));
            }
        }
        Ok(StreamResp { status, headers, body: Box::new(resp) })
    }
}

// ==========================================================================================
// Local / FUSE
// ==========================================================================================

pub struct LocalDriver {
    root: PathBuf,
}

impl LocalDriver {
    pub fn new(config: &Value) -> Result<Self> {
        let p = util::st(config, "path");
        if p.is_empty() {
            bail!("本地目录路径不能为空");
        }
        Ok(Self { root: PathBuf::from(p) })
    }

    fn target(&self, rel: &str) -> Result<PathBuf> {
        let rel = normalize_rel_path(rel)?;
        let candidate = if rel.is_empty() { self.root.clone() } else { self.root.join(&rel) };
        if let Ok(canon_root) = self.root.canonicalize() {
            // Walk up to the deepest existing ancestor (or candidate itself) and ensure it stays
            // within the canonical source root, preventing pre-existing symlink escapes.
            let mut probe = candidate.as_path();
            loop {
                if probe.exists() {
                    let canon = probe.canonicalize()?;
                    if !canon.starts_with(&canon_root) {
                        bail!("路径越界（符号链接指向源目录之外）");
                    }
                    break;
                }
                match probe.parent() {
                    Some(p) if !p.as_os_str().is_empty() => probe = p,
                    _ => break,
                }
            }
        }
        Ok(candidate)
    }
}

/// Serve a seekable reader with HTTP range semantics.
pub fn ranged_stream<R: Read + Seek + Send + 'static>(mut f: R, total: i64, range: Option<&str>) -> Result<StreamResp> {
    match parse_http_range(range, total) {
        Some((_, end)) if end < 0 => Ok(StreamResp {
            status: 416,
            headers: vec![("Content-Range".into(), format!("bytes */{total}"))],
            body: Box::new(std::io::empty()),
        }),
        Some((start, end)) => {
            f.seek(SeekFrom::Start(start as u64))?;
            let rem = end - start + 1;
            Ok(StreamResp {
                status: 206,
                headers: vec![
                    ("Accept-Ranges".into(), "bytes".into()),
                    ("Content-Range".into(), format!("bytes {start}-{end}/{total}")),
                    ("Content-Length".into(), rem.to_string()),
                ],
                body: Box::new(f.take(rem as u64)),
            })
        }
        None => Ok(StreamResp {
            status: 200,
            headers: vec![("Accept-Ranges".into(), "bytes".into()), ("Content-Length".into(), total.to_string())],
            body: Box::new(f),
        }),
    }
}

impl Driver for LocalDriver {
    fn test_connection(&self) -> Result<()> {
        if !self.root.is_dir() {
            bail!("目录不存在或不可访问: {}", self.root.display());
        }
        std::fs::read_dir(&self.root)?.next();
        Ok(())
    }

    fn list_dir(&self, rel: &str) -> Result<Vec<DirEntry>> {
        let target = self.target(rel)?;
        let parent = normalize_rel_path(rel)?;
        let mut out = Vec::new();
        for item in std::fs::read_dir(&target)? {
            let item = item?;
            let name = item.file_name().to_string_lossy().into_owned();
            if name.is_empty() || name.starts_with('.') {
                continue;
            }
            let ft = item.file_type()?;
            if ft.is_symlink() {continue}
            let is_dir = ft.is_dir();
            let (size, mtime) = match item.metadata() {
                Ok(m) => {
                    let mt = m.modified().ok().and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok()).map(|d| d.as_secs().to_string()).unwrap_or_default();
                    (if is_dir { 0 } else { m.len() as i64 }, mt)
                }
                Err(e) => return Err(e.into()),
            };
            let rel_path = format!("{parent}/{name}").trim_matches('/').to_string();
            out.push(DirEntry { name, rel_path, is_dir, size, etag: String::new(), mtime });
        }
        out.sort_by_cached_key(|e| (!e.is_dir, e.name.to_lowercase()));
        Ok(out)
    }

    fn read_range(&self, rel: &str, start: u64, length: usize) -> Result<Vec<u8>> {
        let mut f = std::fs::File::open(self.target(rel)?)?;
        if start > 0 {
            f.seek(SeekFrom::Start(start))?;
        }
        let mut buf = Vec::with_capacity(length);
        f.take(length as u64).read_to_end(&mut buf)?;
        Ok(buf)
    }

    fn read_bytes(&self, rel: &str, max_bytes: usize) -> Result<Vec<u8>> {
        let mut buf = Vec::new();
        std::fs::File::open(self.target(rel)?)?.take(max_bytes as u64 + 1).read_to_end(&mut buf)?;
        if buf.len() > max_bytes {
            bail!("文件超出大小限制");
        }
        Ok(buf)
    }

    fn write_text(&self, rel: &str, text: &str) -> Result<()> {
        let t = self.target(rel)?;
        if let Some(p) = t.parent() {
            std::fs::create_dir_all(p)?;
        }
        std::fs::write(t, text)?;
        Ok(())
    }

    fn ensure_dir(&self, rel_dir: &str) -> Result<()> {
        let clean = normalize_rel_path(rel_dir)?;
        if !clean.is_empty() {
            std::fs::create_dir_all(self.target(&clean)?)?;
        }
        Ok(())
    }

    fn upload_file(&self, rel: &str, local: &Path, _ct: &str, progress: Progress, max_bps: u64) -> Result<()> {
        let target = self.target(rel)?;
        let parent = target.parent().map(Path::to_path_buf).unwrap_or_else(|| self.root.clone());
        std::fs::create_dir_all(&parent)?;
        let low = target.to_string_lossy().to_lowercase();
        let copy = |dst: &Path| -> Result<()> {
            if progress.is_none() && max_bps == 0 {
                std::fs::copy(local, dst)?;
                return Ok(());
            }
            let mut out = std::fs::File::create(dst)?;
            copy_with_progress(local, &mut out, progress, max_bps)
        };
        // FUSE cloud mounts can fail on hidden .tmp atomic renames.
        if ["clouddrive", "rclone", "115", "alist", "openlist", "fuse"].iter().any(|k| low.contains(k)) {
            return copy(&target);
        }
        let name = target.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
        let tmp = parent.join(format!(".{name}.{}.tmp", &util::token_hex(4)));
        let res = copy(&tmp).and_then(|_| std::fs::rename(&tmp, &target).map_err(Into::into));
        let _ = std::fs::remove_file(&tmp);
        if res.is_err() {
            copy(&target)?;
        }
        Ok(())
    }

    fn file_size(&self, rel: &str) -> i64 {
        self.target(rel).ok().and_then(|t| std::fs::metadata(t).ok()).filter(|m| m.is_file()).map(|m| m.len() as i64).unwrap_or(-1)
    }

    fn delete_file(&self, rel: &str) -> bool {
        match self.target(rel) {
            Ok(t) => !t.exists() || std::fs::remove_file(t).is_ok(),
            Err(_) => false,
        }
    }

    fn rename_entry(&self, from_rel: &str, to_rel: &str, _is_dir: bool) -> Result<()> {
        let from_clean = normalize_rel_path(from_rel)?;
        let to_clean = normalize_rel_path(to_rel)?;
        if from_clean.is_empty() || to_clean.is_empty() {
            bail!("源路径与目标路径不能为空");
        }
        if from_clean == to_clean {
            return Ok(());
        }
        let src = self.target(&from_clean)?;
        let dst = self.target(&to_clean)?;
        if !src.exists() {
            bail!("源文件或目录不存在");
        }
        if dst.exists() {
            bail!("目标位置已存在同名文件或目录");
        }
        if let Some(p) = dst.parent() {
            std::fs::create_dir_all(p)?;
        }
        std::fs::rename(&src, &dst)?;
        Ok(())
    }

    fn delete_entry(&self, rel: &str, is_dir: bool) -> Result<()> {
        let clean = normalize_rel_path(rel)?;
        if clean.is_empty() {
            bail!("禁止删除存储根目录");
        }
        let target = self.target(&clean)?;
        if !target.exists() {
            return Ok(());
        }
        if is_dir || target.is_dir() {
            std::fs::remove_dir_all(&target)?;
        } else {
            std::fs::remove_file(&target)?;
        }
        Ok(())
    }

    fn open_stream(&self, rel: &str, range: Option<&str>, _known: i64) -> Result<StreamResp> {
        let f = std::fs::File::open(self.target(rel)?)?;
        let total = f.metadata()?.len() as i64;
        ranged_stream(f, total, range)
    }

    fn local_path(&self, rel: &str) -> Option<PathBuf> {
        self.target(rel).ok()
    }
}

// ==========================================================================================
// SMB (libsmbclient, loaded at runtime so the server runs without it)
// ==========================================================================================

mod smbc {
    use libloading::{Library, Symbol};
    use parking_lot::Mutex;
    use std::ffi::{c_char, c_int, c_uint, c_void, CStr, CString};
    use std::sync::OnceLock;

    pub const SMBC_DIR: c_uint = 7;
    pub const SMBC_FILE: c_uint = 8;

    #[repr(C)]
    pub struct Dirent {
        pub smbc_type: c_uint,
        pub dirlen: c_uint,
        pub commentlen: c_uint,
        pub comment: *mut c_char,
        pub namelen: c_uint,
        pub name: [c_char; 1],
    }

    type AuthFn = extern "C" fn(*const c_char, *const c_char, *mut c_char, c_int, *mut c_char, c_int, *mut c_char, c_int);

    pub struct Lib {
        lib: Library,
        /// libsmbclient's compat API is process-global and not thread-safe.
        pub lock: Mutex<()>,
    }

    pub static CREDS: OnceLock<Mutex<std::collections::HashMap<String, (String, String, String)>>> = OnceLock::new();

    fn copy_into(dst: *mut c_char, len: c_int, src: &str) {
        if dst.is_null() || len <= 0 {
            return;
        }
        let bytes = src.as_bytes();
        let n = bytes.len().min(len as usize - 1);
        unsafe {
            std::ptr::copy_nonoverlapping(bytes.as_ptr() as *const c_char, dst, n);
            *dst.add(n) = 0;
        }
    }

    extern "C" fn auth(server: *const c_char, _share: *const c_char, wg: *mut c_char, wglen: c_int, user: *mut c_char, ulen: c_int, pw: *mut c_char, pwlen: c_int) {
        let host = unsafe { CStr::from_ptr(server) }.to_string_lossy().to_lowercase();
        if let Some(m) = CREDS.get() {
            if let Some((d, u, p)) = m.lock().get(&host) {
                if !d.is_empty() {
                    copy_into(wg, wglen, d);
                }
                copy_into(user, ulen, u);
                copy_into(pw, pwlen, p);
            }
        }
    }

    pub fn lib() -> Option<&'static Lib> {
        static LIB: OnceLock<Option<Lib>> = OnceLock::new();
        LIB.get_or_init(|| unsafe {
            let lib = Library::new("libsmbclient.so.0").or_else(|_| Library::new("libsmbclient.so")).ok()?;
            {
                let init: Symbol<unsafe extern "C" fn(AuthFn, c_int) -> c_int> = lib.get(b"smbc_init\0").ok()?;
                if init(auth, 0) < 0 {
                    return None;
                }
            }
            CREDS.get_or_init(|| Mutex::new(Default::default()));
            Some(Lib { lib, lock: Mutex::new(()) })
        })
        .as_ref()
    }

    impl Lib {
        unsafe fn sym<T>(&self, name: &[u8]) -> Symbol<'_, T> {
            self.lib.get(name).expect("libsmbclient symbol")
        }
        pub fn open(&self, url: &str, flags: c_int, mode: c_int) -> c_int {
            let c = CString::new(url).unwrap_or_default();
            unsafe { self.sym::<unsafe extern "C" fn(*const c_char, c_int, c_int) -> c_int>(b"smbc_open\0")(c.as_ptr(), flags, mode) }
        }
        pub fn read(&self, fd: c_int, buf: &mut [u8]) -> isize {
            unsafe { self.sym::<unsafe extern "C" fn(c_int, *mut c_void, usize) -> isize>(b"smbc_read\0")(fd, buf.as_mut_ptr() as *mut c_void, buf.len()) }
        }
        pub fn write(&self, fd: c_int, buf: &[u8]) -> isize {
            unsafe { self.sym::<unsafe extern "C" fn(c_int, *const c_void, usize) -> isize>(b"smbc_write\0")(fd, buf.as_ptr() as *const c_void, buf.len()) }
        }
        pub fn lseek(&self, fd: c_int, off: i64, whence: c_int) -> i64 {
            unsafe { self.sym::<unsafe extern "C" fn(c_int, i64, c_int) -> i64>(b"smbc_lseek\0")(fd, off, whence) }
        }
        pub fn close(&self, fd: c_int) {
            unsafe { self.sym::<unsafe extern "C" fn(c_int) -> c_int>(b"smbc_close\0")(fd) };
        }
        pub fn opendir(&self, url: &str) -> c_int {
            let c = CString::new(url).unwrap_or_default();
            unsafe { self.sym::<unsafe extern "C" fn(*const c_char) -> c_int>(b"smbc_opendir\0")(c.as_ptr()) }
        }
        pub fn readdir(&self, dh: c_int) -> *mut Dirent {
            unsafe { self.sym::<unsafe extern "C" fn(c_uint) -> *mut Dirent>(b"smbc_readdir\0")(dh as c_uint) }
        }
        pub fn closedir(&self, dh: c_int) {
            unsafe { self.sym::<unsafe extern "C" fn(c_int) -> c_int>(b"smbc_closedir\0")(dh) };
        }
        pub fn stat(&self, url: &str) -> Option<libc_stat::Stat> {
            let c = CString::new(url).unwrap_or_default();
            let mut st: libc_stat::Stat = unsafe { std::mem::zeroed() };
            let rc = unsafe { self.sym::<unsafe extern "C" fn(*const c_char, *mut libc_stat::Stat) -> c_int>(b"smbc_stat\0")(c.as_ptr(), &mut st) };
            (rc == 0).then_some(st)
        }
        pub fn mkdir(&self, url: &str) -> c_int {
            let c = CString::new(url).unwrap_or_default();
            unsafe { self.sym::<unsafe extern "C" fn(*const c_char, c_uint) -> c_int>(b"smbc_mkdir\0")(c.as_ptr(), 0o755) }
        }
        pub fn unlink(&self, url: &str) -> c_int {
            let c = CString::new(url).unwrap_or_default();
            unsafe { self.sym::<unsafe extern "C" fn(*const c_char) -> c_int>(b"smbc_unlink\0")(c.as_ptr()) }
        }
        pub fn rmdir(&self, url: &str) -> c_int {
            let c = CString::new(url).unwrap_or_default();
            unsafe { self.sym::<unsafe extern "C" fn(*const c_char) -> c_int>(b"smbc_rmdir\0")(c.as_ptr()) }
        }
        pub fn rename(&self, old_url: &str, new_url: &str) -> c_int {
            let c1 = CString::new(old_url).unwrap_or_default();
            let c2 = CString::new(new_url).unwrap_or_default();
            unsafe { self.sym::<unsafe extern "C" fn(*const c_char, *const c_char) -> c_int>(b"smbc_rename\0")(c1.as_ptr(), c2.as_ptr()) }
        }
    }

    pub mod libc_stat {
        /// Linux x86_64 / aarch64 `struct stat` is at most 144 bytes; only size and mtime are read.
        #[repr(C)]
        pub struct Stat {
            pub raw: [u64; 18],
        }
        impl Stat {
            #[cfg(target_arch = "x86_64")]
            pub fn size(&self) -> i64 {
                self.raw[6] as i64
            }
            #[cfg(target_arch = "x86_64")]
            pub fn mtime(&self) -> i64 {
                self.raw[11] as i64
            }
            #[cfg(not(target_arch = "x86_64"))]
            pub fn size(&self) -> i64 {
                self.raw[6] as i64
            }
            #[cfg(not(target_arch = "x86_64"))]
            pub fn mtime(&self) -> i64 {
                self.raw[11] as i64
            }
            #[cfg(target_arch = "x86_64")]
            #[allow(dead_code)]
            pub fn is_dir(&self) -> bool {
                (self.raw[3] as u32 & 0o170000) == 0o040000
            }
            #[cfg(not(target_arch = "x86_64"))]
            #[allow(dead_code)]
            pub fn is_dir(&self) -> bool {
                (self.raw[2] as u32 & 0o170000) == 0o040000
            }
        }
    }
}

pub struct SmbDriver {
    host: String,
    port: u16,
    share: String,
    subpath: String,
}

const O_RDONLY: i32 = 0;
const O_WRONLY_CREAT_TRUNC: i32 = 0o1 | 0o100 | 0o1000;

struct SmbFile {
    lib: &'static smbc::Lib,
    fd: i32,
}

impl Read for SmbFile {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        let _g = self.lib.lock.lock();
        let cap = buf.len().min(65536);
        let n = self.lib.read(self.fd, &mut buf[..cap]);
        if n < 0 {
            return Err(std::io::Error::last_os_error());
        }
        Ok(n as usize)
    }
}

impl Seek for SmbFile {
    fn seek(&mut self, pos: SeekFrom) -> std::io::Result<u64> {
        let (off, whence) = match pos {
            SeekFrom::Start(o) => (o as i64, 0),
            SeekFrom::Current(o) => (o, 1),
            SeekFrom::End(o) => (o, 2),
        };
        let _g = self.lib.lock.lock();
        let r = self.lib.lseek(self.fd, off, whence);
        if r < 0 {
            return Err(std::io::Error::last_os_error());
        }
        Ok(r as u64)
    }
}

impl Drop for SmbFile {
    fn drop(&mut self) {
        let _g = self.lib.lock.lock();
        self.lib.close(self.fd);
    }
}

impl SmbDriver {
    pub fn new(config: &Value) -> Result<Self> {
        let mut host = util::st(config, "host");
        if host.to_lowercase().starts_with("smb://") {
            host = host[6..].split('/').next().unwrap_or("").to_string();
        }
        let mut port = util::i(config, "port", 445) as u16;
        if let Some((h, p)) = host.clone().rsplit_once(':') {
            host = h.to_string();
            port = p.parse().map_err(|_| anyhow!("SMB 端口无效"))?;
        }
        let share = util::st(config, "share").trim_matches(|c| c == '/' || c == '\\').to_string();
        if host.is_empty() || share.is_empty() {
            bail!("SMB 主机地址和共享名称不能为空");
        }
        let mut username = util::st(config, "username");
        let domain = util::st(config, "domain");
        if let Some((d, u)) = username.clone().split_once('\\') {
            if domain.is_empty() {
                username = u.to_string();
                let _ = d;
            }
        }
        if let Some(lib) = smbc::lib() {
            let _ = lib;
            smbc::CREDS.get().unwrap().lock().insert(host.to_lowercase(), (domain, username, util::s(config, "password")));
        }
        Ok(Self { host, port, share, subpath: normalize_rel_path(&util::s(config, "subpath"))? })
    }

    fn lib(&self) -> Result<&'static smbc::Lib> {
        smbc::lib().ok_or_else(|| anyhow!("服务器缺少 libsmbclient，无法访问 SMB 共享"))
    }

    fn url(&self, rel: &str) -> Result<String> {
        let rel = normalize_rel_path(rel)?;
        let combined = [self.subpath.as_str(), rel.as_str()].iter().filter(|p| !p.is_empty()).cloned().collect::<Vec<_>>().join("/");
        let port = if self.port == 445 { String::new() } else { format!(":{}", self.port) };
        let mut u = format!("smb://{}{port}/{}", self.host, quote_path(&self.share));
        if !combined.is_empty() {
            u.push('/');
            u.push_str(&quote_path(&combined));
        }
        Ok(u)
    }

    fn open(&self, rel: &str, flags: i32) -> Result<SmbFile> {
        let lib = self.lib()?;
        let url = self.url(rel)?;
        let fd = {
            let _g = lib.lock.lock();
            lib.open(&url, flags, 0o644)
        };
        if fd < 0 {
            bail!("SMB 打开文件失败: {rel} ({})", std::io::Error::last_os_error());
        }
        Ok(SmbFile { lib, fd })
    }
}

impl Driver for SmbDriver {
    fn test_connection(&self) -> Result<()> {
        self.list_dir("").map(|_| ())
    }

    fn list_dir(&self, rel: &str) -> Result<Vec<DirEntry>> {
        let lib = self.lib()?;
        let parent = normalize_rel_path(rel)?;
        let url = self.url(rel)?;
        let mut names = Vec::new();
        {
            let _g = lib.lock.lock();
            let dh = lib.opendir(&url);
            if dh < 0 {
                bail!("SMB 读取目录失败: {} ({})", if rel.is_empty() { "/" } else { rel }, std::io::Error::last_os_error());
            }
            loop {
                let d = lib.readdir(dh);
                if d.is_null() {
                    break;
                }
                let (ty, name) = unsafe { ((*d).smbc_type, std::ffi::CStr::from_ptr((*d).name.as_ptr()).to_string_lossy().into_owned()) };
                if ty == smbc::SMBC_DIR || ty == smbc::SMBC_FILE {
                    names.push((name, ty == smbc::SMBC_DIR));
                }
            }
            lib.closedir(dh);
        }
        let mut out = Vec::new();
        for (name, is_dir) in names {
            if name.is_empty() || name == "." || name == ".." || name.starts_with('.') {
                continue;
            }
            let child = format!("{parent}/{name}").trim_matches('/').to_string();
            let (size, mtime) = if is_dir {
                (0, String::new())
            } else {
                let _g = lib.lock.lock();
                lib.stat(&self.url(&child)?).map(|s| (s.size(), s.mtime().to_string())).unwrap_or((0, String::new()))
            };
            out.push(DirEntry { name, rel_path: child, is_dir, size, etag: String::new(), mtime });
        }
        out.sort_by_cached_key(|e| (!e.is_dir, e.name.to_lowercase()));
        Ok(out)
    }

    fn read_range(&self, rel: &str, start: u64, length: usize) -> Result<Vec<u8>> {
        let mut f = self.open(rel, O_RDONLY)?;
        if start > 0 {
            f.seek(SeekFrom::Start(start))?;
        }
        let mut buf = Vec::with_capacity(length);
        f.take(length as u64).read_to_end(&mut buf)?;
        Ok(buf)
    }

    fn read_bytes(&self, rel: &str, max_bytes: usize) -> Result<Vec<u8>> {
        let f = self.open(rel, O_RDONLY)?;
        let mut buf = Vec::new();
        f.take(max_bytes as u64 + 1).read_to_end(&mut buf)?;
        if buf.len() > max_bytes {
            bail!("文件超出大小限制");
        }
        Ok(buf)
    }

    fn write_text(&self, rel: &str, text: &str) -> Result<()> {
        let f = self.open(rel, O_WRONLY_CREAT_TRUNC)?;
        let _g = f.lib.lock.lock();
        if f.lib.write(f.fd, text.as_bytes()) < 0 {
            bail!("SMB 写入失败");
        }
        Ok(())
    }

    fn ensure_dir(&self, rel_dir: &str) -> Result<()> {
        let clean = normalize_rel_path(rel_dir)?;
        if clean.is_empty() {
            return Ok(());
        }
        let lib = self.lib()?;
        let mut cur = String::new();
        for part in clean.split('/') {
            cur = format!("{cur}/{part}").trim_matches('/').to_string();
            let _g = lib.lock.lock();
            lib.mkdir(&self.url(&cur)?);
        }
        Ok(())
    }

    fn upload_file(&self, rel: &str, local: &Path, _ct: &str, progress: Progress, max_bps: u64) -> Result<()> {
        let clean = normalize_rel_path(rel)?;
        let parent = dirname(&clean).to_string();
        if !parent.is_empty() {
            self.ensure_dir(&parent)?;
        }
        let dst = self.open(&clean, O_WRONLY_CREAT_TRUNC)?;
        struct W<'a>(&'a SmbFile);
        impl std::io::Write for W<'_> {
            fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
                let _g = self.0.lib.lock.lock();
                let n = self.0.lib.write(self.0.fd, buf);
                if n < 0 {
                    return Err(std::io::Error::last_os_error());
                }
                Ok(n as usize)
            }
            fn flush(&mut self) -> std::io::Result<()> {
                Ok(())
            }
        }
        copy_with_progress(local, &mut W(&dst), progress, max_bps)
    }

    fn file_size(&self, rel: &str) -> i64 {
        let Ok(lib) = self.lib() else { return -1 };
        let Ok(url) = self.url(rel) else { return -1 };
        let _g = lib.lock.lock();
        lib.stat(&url).map(|s| s.size()).unwrap_or(-1)
    }

    fn delete_file(&self, rel: &str) -> bool {
        let (Ok(lib), Ok(url)) = (self.lib(), self.url(rel)) else { return false };
        let _g = lib.lock.lock();
        lib.unlink(&url) == 0
    }

    fn rename_entry(&self, from_rel: &str, to_rel: &str, _is_dir: bool) -> Result<()> {
        let from_clean = normalize_rel_path(from_rel)?;
        let to_clean = normalize_rel_path(to_rel)?;
        if from_clean.is_empty() || to_clean.is_empty() {
            bail!("源路径与目标路径不能为空");
        }
        if from_clean == to_clean {
            return Ok(());
        }
        let parent = dirname(&to_clean).to_string();
        if !parent.is_empty() {
            let _ = self.ensure_dir(&parent);
        }
        let lib = self.lib()?;
        let u1 = self.url(&from_clean)?;
        let u2 = self.url(&to_clean)?;
        let _g = lib.lock.lock();
        if lib.rename(&u1, &u2) != 0 {
            bail!("SMB 移动/重命名失败");
        }
        Ok(())
    }

    fn delete_entry(&self, rel: &str, is_dir: bool) -> Result<()> {
        let clean = normalize_rel_path(rel)?;
        if clean.is_empty() {
            bail!("禁止删除存储根目录");
        }
        let lib = self.lib()?;
        let url = self.url(&clean)?;
        let _g = lib.lock.lock();
        let rc = if is_dir { lib.rmdir(&url) } else { lib.unlink(&url) };
        if rc != 0 {
            bail!(if is_dir { "SMB 删除目录失败（目录需为空）" } else { "SMB 删除文件失败" });
        }
        Ok(())
    }

    fn open_stream(&self, rel: &str, range: Option<&str>, known_size: i64) -> Result<StreamResp> {
        let mut f = self.open(rel, O_RDONLY)?;
        let total = if known_size > 0 {
            known_size
        } else {
            let t = f.seek(SeekFrom::End(0))? as i64;
            f.seek(SeekFrom::Start(0))?;
            t
        };
        ranged_stream(f, total, range)
    }
}

pub fn build_driver(kind: &str, config: &Value) -> Result<Arc<dyn Driver>> {
    match kind.trim().to_lowercase().as_str() {
        "webdav" => Ok(Arc::new(WebDavDriver::new(config)?)),
        "smb" => Ok(Arc::new(SmbDriver::new(config)?)),
        "local" => Ok(Arc::new(LocalDriver::new(config)?)),
        other => bail!("不支持的音源类型: {other}"),
    }
}

/// Convert raw image bytes into a compact RGB JPEG ≤ 96 KB.
pub fn resize_cover_jpeg(raw: &[u8], max_dim: u32) -> Option<Vec<u8>> {
    use image::codecs::jpeg::JpegEncoder;
    use image::imageops::FilterType;
    const MAX: usize = crate::mirror::MAX_MIRROR_ARTWORK;
    if raw.is_empty() {
        return None;
    }
    let decoded = image::load_from_memory(raw);
    let Ok(img) = decoded else {
        return (raw.starts_with(&[0xff, 0xd8, 0xff]) && raw.len() <= MAX).then(|| raw.to_vec());
    };
    let mut rgb = img.to_rgb8();
    let fit = |im: &image::RgbImage, d: u32| -> image::RgbImage {
        if im.width() > d || im.height() > d {
            let scale = d as f64 / im.width().max(im.height()) as f64;
            let (w, h) = (((im.width() as f64 * scale).round() as u32).max(1), ((im.height() as f64 * scale).round() as u32).max(1));
            image::imageops::resize(im, w, h, FilterType::Lanczos3)
        } else {
            im.clone()
        }
    };
    rgb = fit(&rgb, max_dim);
    let encode = |im: &image::RgbImage, q: u8| -> Vec<u8> {
        let mut out = Vec::new();
        let _ = JpegEncoder::new_with_quality(&mut out, q).encode_image(im);
        out
    };
    for q in [84u8, 74, 64, 52] {
        let data = encode(&rgb, q);
        if !data.is_empty() && data.len() <= MAX {
            return Some(data);
        }
    }
    let small = fit(&rgb, 380);
    let data = encode(&small, 68);
    (data.len() <= MAX).then_some(data)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sequential_copy_reports_only_committed_bytes_and_honors_rate_limit() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("track.flac");
        let body = vec![7u8; 65_536];
        std::fs::write(&file, &body).unwrap();
        let counter = Mutex::new(0);
        let report = |sent, total| {
            assert_eq!(total, body.len() as u64);
            *counter.lock() = sent;
        };
        let mut too_small = [0u8; 64];
        assert!(copy_with_progress(&file, &mut too_small.as_mut_slice(), Some(&report), 0).is_err());
        assert_eq!(*counter.lock(), 0);
        let mut out = vec![];
        let start = Instant::now();
        copy_with_progress(&file, &mut out, Some(&report), 524_288).unwrap();
        assert!(start.elapsed() >= Duration::from_millis(110));
        assert_eq!(out, body);
        assert_eq!(*counter.lock(), body.len() as u64);
    }

    #[test]
    fn put_streams_sized_body_with_monotonic_progress() {
        use std::io::{BufRead, BufReader, Write};
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("track.flac");
        let body = vec![0x25u8; 1_048_577];
        std::fs::write(&file, &body).unwrap();
        let total = body.len() as u64;
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}/track.flac", listener.local_addr().unwrap());
        let server = std::thread::spawn(move || {
            let (mut socket, _) = listener.accept().unwrap();
            socket.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
            let mut request = BufReader::new(&socket);
            let mut header = String::new();
            while !header.ends_with("\r\n\r\n") {
                assert!(request.read_line(&mut header).unwrap() > 0);
            }
            assert!(header.starts_with("PUT /track.flac "));
            assert!(header.to_ascii_lowercase().contains(&format!("content-length: {total}")));
            let mut received = vec![0; total as usize];
            request.read_exact(&mut received).unwrap();
            assert_eq!(received, body);
            socket.write_all(b"HTTP/1.1 201 Created\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").unwrap();
        });
        let seen = Mutex::new(Vec::new());
        let report = |sent, size| {
            assert_eq!(size, total);
            seen.lock().push(sent);
        };
        let request = Client::builder().no_proxy().timeout(Duration::from_secs(5)).build().unwrap().put(url);
        let response = send_file(request, &file, total, Some(&report), 0).unwrap();
        assert_eq!(response.status(), 201);
        server.join().unwrap();
        let seen = seen.lock();
        assert!(seen.len() >= 4);
        assert!(seen.windows(2).all(|w| w[0] < w[1]));
        assert_eq!(seen.last(), Some(&total));
    }

    #[test]
    fn ranges_and_paths() {
        assert_eq!(parse_http_range(Some("bytes=0-99"), 1000), Some((0, 99)));
        assert_eq!(parse_http_range(Some("bytes=-100"), 1000), Some((900, 999)));
        assert_eq!(parse_http_range(Some("bytes=2000-"), 1000), Some((1000, -1)));
        assert_eq!(parse_http_range(None, 1000), None);
        assert_eq!(normalize_rel_path("/a//b/./c/").unwrap(), "a/b/c");
        assert!(normalize_rel_path("a/../b").is_err());
        assert_eq!(quote_path("/dav/来自：M7/a b"), "/dav/%E6%9D%A5%E8%87%AA%EF%BC%9AM7/a%20b");
    }

    #[test]
    fn multistatus_parsing() {
        let d = WebDavDriver::new(&json!({"url": "http://h:1/dav", "subpath": "music"})).unwrap();
        let xml = r#"<?xml version="1.0"?><D:multistatus xmlns:D="DAV:">
<D:response><D:href>/dav/music/</D:href><D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>
<D:response><D:href>/dav/music/Al%20b/</D:href><D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>
<D:response><D:href>/dav/music/x.flac</D:href><D:propstat><D:prop><D:resourcetype/><D:getcontentlength>12</D:getcontentlength><D:getetag>"e1"</D:getetag></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>
</D:multistatus>"#;
        let e = d.parse_multistatus(xml, "/dav/music/").unwrap();
        assert_eq!(e.len(), 2);
        assert_eq!(e[0].rel_path, "Al b");
        assert!(e[0].is_dir);
        assert_eq!(e[1].size, 12);
        assert_eq!(e[1].etag, "e1");
    }
}
