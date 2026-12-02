//! HTTP front end (axum): routes every endpoint of the former `web_player_server.py` handler and
//! the retired relay (`server.py`) onto the engine. Handlers run on the blocking pool (the
//! engine is synchronous and uses long polls) and return transport-neutral `Reply`s that may
//! stream from worker threads.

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
use std::sync::{Arc, LazyLock};

static MIRROR_ART: LazyLock<Regex> = LazyLock::new(|| rx(r"^/artwork/m/([A-Za-z0-9_-]{16,40})\.jpg$"));
static RELAY_ART: LazyLock<Regex> = LazyLock::new(|| rx(r"^/artwork/r/([A-Za-z0-9_-]{24})\.jpg$"));
static TRACK_ART: LazyLock<Regex> = LazyLock::new(|| rx(r"^/api/artwork/(-?\d+)$"));
static STREAM: LazyLock<Regex> = LazyLock::new(|| rx(r"^/api/stream/(-?\d+)$"));
static LYRICS_RAW: LazyLock<Regex> = LazyLock::new(|| rx(r"^/api/lyrics/(-?\d+)\.lrc$"));

pub struct AppState {
    pub eng: Arc<Engine>,
    pub tidal: TidalBroker,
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
}

pub async fn handle(State(st): State<Arc<AppState>>, ConnectInfo(peer): ConnectInfo<SocketAddr>, req: Request) -> Response {
    let (parts, body) = req.into_parts();
    let bytes = match axum::body::to_bytes(body, 64 * 1024 * 1024).await {
        Ok(b) => b,
        Err(_) => return to_response(Reply::error(413, "请求体过大")),
    };
    let raw_query = parts.uri.query().unwrap_or("").to_string();
    let mut query = HashMap::new();
    for (k, v) in url::form_urlencoded::parse(raw_query.as_bytes()) {
        query.entry(k.into_owned()).or_insert_with(|| v.into_owned());
    }
    let r = Req {
        method: parts.method,
        path: parts.uri.path().to_string(),
        raw_query,
        query,
        headers: parts.headers,
        body: bytes,
        peer: peer.ip().to_string(),
    };
    let reply = tokio::task::spawn_blocking(move || route(&st, r)).await.unwrap_or_else(|_| Reply::error(500, "内部错误"));
    to_response(reply)
}

fn to_response(r: Reply) -> Response {
    let mut b = Response::builder().status(StatusCode::from_u16(r.status).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR));
    for (k, v) in &r.headers {
        if let (Ok(name), Ok(val)) = (HeaderName::from_bytes(k.as_bytes()), HeaderValue::from_str(v)) {
            b = b.header(name, val);
        }
    }
    let body = match r.body {
        RBody::Empty => Body::empty(),
        RBody::Bytes(v) => Body::from(v),
        RBody::Stream(rx) => Body::from_stream(futures_util::stream::unfold(rx, |mut rx| async move { rx.recv().await.map(|item| (item, rx)) })),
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

fn page_html(st: &AppState, r: &Req, marker: &[u8]) -> Reply {
    let Some(mut html) = read(&st.eng.assets_dir.join("index.html")) else { return r.json(404, &json!({"error": "Not found"})) };
    let attr_space = [b"<html ".as_ref(), marker, b" "].concat();
    html = replace_once(&html, b"<html ", &attr_space);
    if !contains(&html, marker) {
        html = replace_once(&html, b"<html>", &[b"<html ".as_ref(), marker, b">"].concat());
    }
    if r.session(&st.eng.auth).is_none() {
        html = replace_once(&html, b"<body>", b"<body class=\"cloud-locked\">");
        html = replace_once(&html, b"id=\"adminPanel\" hidden", b"id=\"adminPanel\"");
    }
    Reply::bytes(200, "text/html; charset=utf-8", html, "no-cache")
}

fn gz_bytes(r: &Req, ctype: &str, raw: Vec<u8>, cache: &str, head: bool) -> Reply {
    if r.gzip_ok() && !head {
        let gz = util::gzip_bytes(&raw);
        return Reply::new(200)
            .header("Content-Type", ctype)
            .header("Content-Encoding", "gzip")
            .header("Cache-Control", cache)
            .header("Content-Length", gz.len().to_string())
            .with_body(RBody::Bytes(gz));
    }
    Reply::bytes(200, ctype, raw, cache)
}

fn check_mcp(st: &AppState, r: &Req) -> bool {
    let a = r.h("authorization").trim();
    let mut tok = if a.len() > 7 && a[..7].eq_ignore_ascii_case("bearer ") { a[7..].trim().to_string() } else { String::new() };
    if tok.is_empty() {
        tok = r.q("token").trim().to_string();
    }
    !tok.is_empty() && (util::ct_eq(&tok, &st.eng.mcp_token.lock()) || util::ct_eq(&tok, &st.eng.pair_token))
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
                mcp_reply(200, Some(&json!({"ok": true})))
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

fn get(st: &AppState, r: &Req, head: bool) -> Reply {
    let eng = &st.eng;
    let path = r.path.as_str();
    if path == "/mcp" || path == "/mcp/" {
        if !check_mcp(st, r) {
            return mcp_reply(401, Some(&json!({"error": "Unauthorized: pass Authorization: Bearer <token> or ?token=<token>"})));
        }
        if r.h("accept").contains("text/event-stream") {
            return Reply::new(405).header("Allow", "POST, DELETE, OPTIONS").header("Access-Control-Allow-Origin", "*").header("Content-Length", "0");
        }
        let tools = crate::mcp::tools();
        return mcp_reply(200, Some(&json!({
            "name": "listening-room-web", "protocol": "MCP Streamable HTTP (JSON-RPC 2.0)", "toolsCount": tools.len(),
            "tools": tools.iter().map(|t| t["name"].clone()).collect::<Vec<_>>(),
        })));
    }
    match path {
        "/health" => return r.json(200, &json!({"ok": true})),
        "/updates/android/latest.json" | "/updates/android/apk" => return ota(st, r, head),
        "/device/android/latest" | "/device/android/apk" => {
            return match eng.relay.device_for_token(r.h("x-device-id"), r.h("authorization")) {
                Ok(d) if d.platform == "android" => ota(st, r, head),
                Ok(_) => r.json(403, &json!({"error": "仅限 Android 设备访问"})),
                Err(e) => r.err(&e),
            };
        }
        "/classic" | "/classic/" => return page_html(st, r, b"data-web-player=\"1\""),
        "/" | "/index.html" | "/remote" | "/remote/" => return page_html(st, r, b"data-unified=\"1\""),
        "/room.webp" => {
            let p = eng.assets_dir.join("room.webp");
            let p = if p.is_file() { p } else { eng.assets_dir.join("../../res/drawable-nodpi/listening_room.webp") };
            if let Some(b) = read(&p) {
                return Reply::bytes(200, "image/webp", b, "public, max-age=86400");
            }
        }
        "/app.js" => {
            return match read(&eng.assets_dir.join("app.js")) {
                Some(js) => gz_bytes(r, "application/javascript; charset=utf-8", js, "no-cache", head),
                None => r.json(404, &json!({"error": "Not found"})),
            }
        }
        "/app" | "/app/" => {
            if let Some(mut html) = read(&eng.admin_assets_dir.join("dist/index.html")) {
                html = replace_once(&html, b"<html ", b"<html data-web-player=\"1\" ");
                if r.session(&eng.auth).is_none() {
                    html = replace_once(&html, b"<body>", b"<body class=\"cloud-locked\">");
                }
                return Reply::bytes(200, "text/html; charset=utf-8", html, "no-cache");
            }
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
            return r.json(200, &json!({
                "needsSetup": !eng.auth.has_local_users(), "authenticated": s.is_some(),
                "username": s.as_ref().map(|s| s.username.clone()).unwrap_or_default(),
                "role": s.as_ref().map(|s| s.role.clone()).unwrap_or_default(),
                "isAdmin": s.as_ref().map(|s| s.is_admin).unwrap_or(false),
                "permissions": s.map(|s| Value::Object(s.permissions)).unwrap_or_else(|| Value::Object(Auth::default_permissions(false))),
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
        let session = r.headers.get("x-netease-session").and_then(|v| v.to_str().ok());
        let proof = r.headers.get("x-netease-qr-proof").and_then(|v| v.to_str().ok());
        return match st.eng.hub.netease.fetch(path, &r.raw_query, session, proof) {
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
    if path.starts_with("/api/") || path.starts_with("/artwork/") {
        return api_get(st, r, head);
    }
    let rel = path.trim_start_matches('/');
    if let Some(p) = under(&eng.assets_dir, rel) {
        return Reply::bytes(200, &mime_of(&p), read(&p).unwrap_or_default(), "public, max-age=3600");
    }
    r.json(404, &json!({"error": "Not found"}))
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
        "/api/devices" => return r.json(200, &eng.relay.list_devices(&s.username, &s.id)),
        "/api/receipt" => {
            return res(eng.relay.target_device_for_user(&s.username, r.q("device").trim()).and_then(|d| eng.relay.receipt(&d, r.q("command"), r.q("wait") == "1")))
        }
        "/api/state" => {
            let dev = r.q("device").trim();
            let slim = r.q("slim") == "1";
            if !dev.is_empty() {
                return res(eng.relay.target_device_for_user(&s.username, dev).and_then(|d| eng.relay.snapshot(&d, slim)));
            }
            return r.json(200, &eng.build_state(slim, &skey, &s.username));
        }
        "/api/ai/config" => {
            let mut c = eng.ai.handle_config(&json!({}));
            c["managed"] = json!(true);
            return r.json(200, &c);
        }
        "/api/mobile-library" => {
            return match eng.mobile_library(r.q("rev").trim()) {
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
            let f = dir.join(format!("{}.jpg", util::sha1_hex(&raw)));
            if let Some(b) = read(&f).filter(|b| !b.is_empty()) {
                return Reply::bytes(200, "image/jpeg", b, "public, max-age=604800, immutable");
            }
            if let Ok(resp) = eng.hub.overseas().get(&raw).timeout(std::time::Duration::from_secs(24)).send() {
                if resp.status().as_u16() == 200 {
                    let ct = resp.headers().get("content-type").and_then(|v| v.to_str().ok()).unwrap_or("image/jpeg").split(';').next().unwrap_or("image/jpeg").trim().to_string();
                    if let Ok(b) = resp.bytes() {
                        if !b.is_empty() {
                            let _ = std::fs::write(&f, &b);
                            return Reply::bytes(200, if ct.is_empty() { "image/jpeg" } else { &ct }, b.to_vec(), "public, max-age=604800, immutable");
                        }
                    }
                }
            }
            return Reply::bytes(404, "text/plain", b"no cover".to_vec(), "public, max-age=120");
        }
        _ => {}
    }
    if let Some(c) = LYRICS_RAW.captures(path) {
        let t = util::st(&eng.store.read_lyrics(c[1].parse().unwrap_or(0), false), "lyrics");
        return if t.is_empty() { Reply::bytes(404, "text/plain; charset=utf-8", vec![], "no-store") } else { Reply::bytes(200, "text/plain; charset=utf-8", t.into_bytes(), "private, no-cache") };
    }
    if let Some(c) = RELAY_ART.captures(path) {
        return match eng.relay.artwork_bytes(&c[1]) {
            Some(b) => Reply::bytes(200, "image/jpeg", b, "private, max-age=86400, immutable"),
            None => Reply::bytes(404, "text/plain", b"no cover".to_vec(), "no-store"),
        };
    }
    if let Some(c) = MIRROR_ART.captures(path) {
        let b = eng.store.fetch_artwork_by_token(&c[1]).or_else(|| eng.relay.fetch_mirror_artwork(&c[1]));
        return match b {
            Some(b) => Reply::bytes(200, "image/jpeg", b, "public, max-age=604800, immutable"),
            None => Reply::bytes(404, "text/plain", b"no cover".to_vec(), "public, max-age=300"),
        };
    }
    if let Some(c) = TRACK_ART.captures(path) {
        return match eng.store.fetch_artwork_by_track(c[1].parse().unwrap_or(0)) {
            Some(b) => Reply::bytes(200, "image/jpeg", b, "public, max-age=86400"),
            None => Reply::bytes(404, "text/plain", b"no cover".to_vec(), "public, max-age=300"),
        };
    }
    if let Some(c) = STREAM.captures(path) {
        let tid: i64 = c[1].parse().unwrap_or(0);
        if tid > 0 && !s.is_admin {
            let plat = classify_online_track_id(tid).0;
            let pk = Engine::platform_perm_key(plat);
            if !pk.is_empty() && !s.perm(pk) {
                return r.json(403, &json!({"error": format!("当前账号未获授权播放 {} 网络源", plat.to_uppercase())}));
            }
        }
        let ctx = StreamCtx {
            range: r.headers.get("range").and_then(|v| v.to_str().ok()).map(String::from),
            head,
            user_agent: r.h("user-agent").to_string(),
            https: r.h("x-forwarded-proto").eq_ignore_ascii_case("https"),
            query: r.query.clone(),
        };
        let q = eng.session_quality(&skey);
        return if tid > 0 {
            let e2 = eng.clone();
            audio::handle_online_stream(&eng.hub, &eng.cache, tid, q, &ctx, &move |bd, sr, l| e2.badge_track(tid, bd, sr, l))
        } else {
            audio::handle_local_stream(&eng.store, &eng.cache, tid, q, &ctx)
        };
    }
    r.json(404, &json!({"error": "Not found"}))
}

fn post(st: &AppState, r: &Req) -> Reply {
    let eng = &st.eng;
    let path = r.path.as_str();
    let max = if path == "/device/library-sync" { 16 * 1024 * 1024 } else { 4 * 1024 * 1024 };
    if r.body.len() > max {
        return r.json(413, &json!({"error": "请求体过大"}));
    }
    let raw = if !r.body.is_empty() && r.h("content-encoding").eq_ignore_ascii_case("gzip") {
        match util::gunzip_bytes(&r.body) {
            Ok(b) if b.len() <= 32 * 1024 * 1024 => b,
            _ => return r.json(400, &json!({"error": "无效 gzip 请求体"})),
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
            if !check_mcp(st, r) {
                return mcp_reply(401, Some(&json!({"jsonrpc": "2.0", "id": body.get("id").cloned().unwrap_or(Value::Null), "error": {"code": -32001, "message": "Unauthorized: invalid or missing MCP token"}})));
            }
            let (code, reply) = crate::mcp::handle_payload(eng, &body);
            return mcp_reply(code, reply.as_ref());
        }
        "/account/setup" | "/account/login" => {
            let uname = util::st(&body, "username");
            let pw = util::s(&body, "password");
            let cname = util::or(util::s(&body, "name"), "Web Browser").trim().to_string();
            let plat = util::or(util::s(&body, "platform"), "web").trim().to_lowercase();
            let duid = util::st(&body, "device_uid");
            let ip = { let x = r.h("x-real-ip"); if x.is_empty() { r.peer.clone() } else { x.to_string() } }.split(',').next().unwrap_or("").trim().to_string();
            let out = if path == "/account/setup" { eng.auth.setup_first_admin(&uname, &pw, &cname, &ip) } else { eng.auth.login(&uname, &pw, &cname, &ip, &plat, &duid) };
            return match out {
                Ok(mut v) => {
                    let mut cookie = format!("{COOKIE_NAME}={}; Path=/; Max-Age=7776000; HttpOnly; SameSite=Lax", util::s(&v, "key"));
                    if r.h("x-forwarded-proto").eq_ignore_ascii_case("https") {
                        cookie.push_str("; Secure");
                    }
                    v["webPlayer"] = json!(true);
                    eng.logs.add("INFO", "auth", &format!("账号登录成功 ({ip} · {cname})"), &util::or(util::s(&v, "username"), &uname));
                    r.json(200, &v).header("Set-Cookie", cookie)
                }
                Err(LoginError::Throttled(m)) => r.json(429, &json!({"error": m})),
                Err(LoginError::Denied(m)) => r.json(401, &json!({"error": m, "needsSetup": !eng.auth.has_local_users()})),
                Err(LoginError::Invalid(m)) => r.json(400, &json!({"error": m})),
            };
        }
        "/account/logout" => {
            eng.auth.logout(r.h("authorization"), r.h("cookie"));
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
                Ok(_) => res(eng.ai.complete(&body)),
                Err(rep) => rep,
            }
        }
        "/api/control" => {
            let s = match web_auth(st, r) {
                Ok(s) => s,
                Err(rep) => return rep,
            };
            let dev = r.q("device").trim();
            if !dev.is_empty() {
                return res(eng.relay.target_device_for_user(&s.username, dev).and_then(|d| eng.relay.control(&d, &body)));
            }
            let skey = session_key(r, &s);
            return res(eng.handle_control(&body, &skey, &s.username, s.is_admin, Some(&s.permissions)));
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
