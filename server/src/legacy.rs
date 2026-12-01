//! Services of the retired standalone relay (`server.py`, music.5ifly.art) merged into the
//! unified server: the TIDAL device-login / Hi-Res token broker (`tidal_auth.py`), the browser
//! PKCE login flow with Android claim tickets (`tidal_browser.py`) and the validating NetEase
//! catalogue gateway (`netease_gateway.py`) in front of the NetEase upstream sidecar.

use crate::text::rx;
use crate::util;
use base64::Engine;
use parking_lot::Mutex;
use regex::Regex;
use reqwest::blocking::Client;
use serde_json::{json, Map, Value};
use std::collections::{HashMap, VecDeque};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::LazyLock;
use std::time::{Duration, Instant};

// ==========================================================================================
// TIDAL broker
// ==========================================================================================

const TIDAL_ORIGIN: &str = "https://auth.tidal.com/v1/oauth2/";
const SCOPE: &str = "r_usr+w_usr+w_sub";
const HIRES_SCOPE: &str = "r_usr+w_usr";
const VERIFICATION_HOSTS: &[&str] = &["link.tidal.com", "login.tidal.com", "activate.tidal.com"];
static CLIENT_ID: LazyLock<Regex> = LazyLock::new(|| rx(r"^[A-Za-z0-9_-]{1,100}$"));
static HANDLE: LazyLock<Regex> = LazyLock::new(|| rx(r"^[A-Za-z0-9_-]{43}$"));
static DIGITS: LazyLock<Regex> = LazyLock::new(|| rx(r"^[0-9]+$"));
static COUNTRY: LazyLock<Regex> = LazyLock::new(|| rx(r"^[A-Za-z]{2}$"));
static BROWSER_SCOPE: LazyLock<Regex> = LazyLock::new(|| rx(r"^[A-Za-z0-9_. +\-]{1,512}$"));

/// `{"error": code, "message": msg}` with an HTTP status.
#[derive(Debug, Clone)]
pub struct TidalError {
    pub status: u16,
    pub code: String,
    pub message: String,
}

fn terr(status: u16, code: &str, message: &str) -> TidalError {
    TidalError { status, code: code.into(), message: message.into() }
}

pub type TResult<T> = Result<T, TidalError>;

struct DeviceGrant {
    code: String,
    deadline: Instant,
    next_poll: Instant,
    interval: u64,
    in_progress: bool,
}

struct BrowserGrant {
    ticket: String,
    verifier: String,
    deadline: Instant,
    result: Option<Value>,
    error: Option<TidalError>,
}

#[derive(Default)]
struct BrokerState {
    grants: HashMap<String, DeviceGrant>,
    starts: VecDeque<Instant>,
    refreshes: VecDeque<Instant>,
    tickets: HashMap<String, BrowserGrant>,
    states: HashMap<String, String>,
}

pub struct TidalBroker {
    client_id: String,
    secret: String,
    hires_id: String,
    hires_secret: String,
    browser_id: String,
    browser_scope: String,
    redirect: String,
    client: Client,
    state: Mutex<BrokerState>,
}

fn limit(bucket: &mut VecDeque<Instant>, max: usize) -> TResult<()> {
    let now = Instant::now();
    while bucket.front().map(|t| now.duration_since(*t).as_secs() >= 60).unwrap_or(false) {
        bucket.pop_front();
    }
    if bucket.len() >= max {
        return Err(terr(429, "rate_limited", "设备授权请求过多，请稍后重试"));
    }
    bucket.push_back(now);
    Ok(())
}

impl TidalBroker {
    pub fn new(device: &Value, hires: &Value, browser: &Value, origin: &str) -> anyhow::Result<Self> {
        let pick = |c: &Value, k: &str| util::s(c, k);
        let (cid, sec) = (pick(device, "client_id"), pick(device, "client_secret"));
        if device.is_object() && (!CLIENT_ID.is_match(&cid) || sec.len() > 512) {
            anyhow::bail!("TIDAL device client configuration is invalid");
        }
        let (hid, hsec) = (pick(hires, "client_id"), pick(hires, "client_secret"));
        if hires.is_object() && (!CLIENT_ID.is_match(&hid) || hsec.is_empty() || hsec.len() > 512) {
            anyhow::bail!("TIDAL Hi-Res client configuration is invalid");
        }
        let bid = pick(browser, "client_id");
        let scope = if browser.is_object() { util::or(pick(browser, "scope"), "user.read collection.read collection.write playlists.read search.read") } else { String::new() };
        if browser.is_object() && (!CLIENT_ID.is_match(&bid) || !BROWSER_SCOPE.is_match(&scope)) {
            anyhow::bail!("TIDAL browser authorization configuration is invalid");
        }
        Ok(Self {
            client_id: cid,
            secret: sec,
            hires_id: hid,
            hires_secret: hsec,
            browser_id: bid,
            browser_scope: scope,
            redirect: format!("{}/auth/tidal/browser/callback", origin.trim_end_matches('/')),
            client: Client::builder().redirect(reqwest::redirect::Policy::none()).timeout(Duration::from_secs(12)).build()?,
            state: Mutex::new(BrokerState::default()),
        })
    }

    fn configured(&self) -> TResult<()> {
        if self.client_id.is_empty() {
            return Err(terr(503, "client_unconfigured", "后台尚未配置获准的 TIDAL 设备客户端"));
        }
        Ok(())
    }

    fn post(&self, path: &str, fields: &[(&str, &str)], basic: Option<(&str, &str)>) -> TResult<Value> {
        let mut rb = self.client.post(format!("{TIDAL_ORIGIN}{path}")).header("Accept", "application/json").form(fields);
        if let Some((id, sec)) = basic.filter(|(_, s)| !s.is_empty()) {
            rb = rb.basic_auth(id, Some(sec));
        }
        let resp = rb.send().map_err(|_| terr(503, "upstream_timeout", "TIDAL 授权服务暂时不可用"))?;
        let status = resp.status().as_u16();
        let body: Option<Value> = resp.json().ok();
        if status >= 400 {
            let code = body.as_ref().map(|b| util::s(b, "error")).unwrap_or_default();
            if ["authorization_pending", "slow_down", "expired_token", "access_denied", "invalid_grant"].contains(&code.as_str()) {
                return Err(terr(400, &code, "TIDAL 授权未完成或已失效"));
            }
            if [400, 401, 403].contains(&status) {
                return Err(terr(502, "invalid_client", "TIDAL 未接受后台客户端授权，请检查客户端权限"));
            }
            return Err(terr(502, "upstream_error", "TIDAL 授权服务暂时不可用"));
        }
        match body {
            Some(v @ Value::Object(_)) => Ok(v),
            _ => Err(terr(503, "upstream_timeout", "TIDAL 授权服务暂时不可用")),
        }
    }

    fn link(v: Option<&Value>) -> TResult<String> {
        let s = match v {
            Some(Value::String(s)) if !s.is_empty() => s.clone(),
            _ => return Ok(String::new()),
        };
        let full = if s.contains("://") { s } else { format!("https://{s}") };
        match url::Url::parse(&full) {
            Ok(u) if u.scheme() == "https" && VERIFICATION_HOSTS.contains(&u.host_str().unwrap_or("").to_lowercase().as_str()) && u.port().is_none() => Ok(u.to_string()),
            _ => Err(terr(502, "invalid_response", "TIDAL 返回了无效的授权网址")),
        }
    }

    fn token(data: &Value, include_user: bool) -> TResult<Value> {
        let access = data.get("access_token").and_then(Value::as_str).filter(|s| !s.is_empty());
        let expires = match data.get("expires_in") {
            Some(Value::Number(n)) if n.is_i64() => n.as_i64().filter(|e| *e > 0),
            _ => None,
        };
        let (Some(access), Some(expires)) = (access, expires) else { return Err(terr(502, "invalid_response", "TIDAL 返回了无效的会话")) };
        let mut out = Map::new();
        out.insert("access_token".into(), json!(access));
        out.insert("expires_in".into(), json!(expires));
        if let Some(r) = data.get("refresh_token").and_then(Value::as_str).filter(|s| !s.is_empty()) {
            out.insert("refresh_token".into(), json!(r));
        }
        if include_user {
            let Some(user) = data.get("user").filter(|u| u.is_object()) else { return Err(terr(502, "invalid_response", "TIDAL 返回了无效的账号信息")) };
            let id = util::py_str(user.get("userId").unwrap_or(&json!("")));
            let country = user.get("countryCode").and_then(Value::as_str).unwrap_or("");
            if !DIGITS.is_match(&id) || !COUNTRY.is_match(country) {
                return Err(terr(502, "invalid_response", "TIDAL 返回了无效的账号信息"));
            }
            out.insert("user".into(), json!({"userId": id, "countryCode": country.to_uppercase()}));
        }
        Ok(Value::Object(out))
    }

    pub fn start(&self) -> TResult<Value> {
        self.configured()?;
        {
            let mut st = self.state.lock();
            limit(&mut st.starts, 20)?;
            let now = Instant::now();
            st.grants.retain(|_, g| g.deadline > now);
            if st.grants.len() >= 128 {
                return Err(terr(429, "rate_limited", "设备授权请求过多，请稍后重试"));
            }
        }
        let d = self.post("device_authorization", &[("client_id", &self.client_id), ("scope", SCOPE)], None)?;
        let pick = |a: &str, b: &str| d.get(a).or(d.get(b)).cloned();
        let device = pick("device_code", "deviceCode").and_then(|v| v.as_str().map(String::from)).unwrap_or_default();
        let user = pick("user_code", "userCode").and_then(|v| v.as_str().map(String::from)).unwrap_or_default();
        let page = Self::link(pick("verification_uri", "verificationUri").as_ref())?;
        let direct = Self::link(pick("verification_uri_complete", "verificationUriComplete").as_ref())?;
        let expires = match pick("expires_in", "expiresIn") {
            Some(Value::Number(n)) if n.is_i64() => n.as_i64().unwrap(),
            _ => 0,
        };
        let interval = match d.get("interval") {
            None => 5,
            Some(Value::Number(n)) if n.is_i64() => n.as_i64().unwrap(),
            _ => 0,
        };
        if device.is_empty() || device.len() > 4096 || user.is_empty() || user.len() > 64 || (page.is_empty() && direct.is_empty()) || !(1..=86400).contains(&expires) || !(1..=3600).contains(&interval) {
            return Err(terr(502, "invalid_response", "TIDAL 返回了无效的设备授权信息"));
        }
        let handle = util::token_urlsafe(32);
        let now = Instant::now();
        {
            let mut st = self.state.lock();
            if st.grants.len() >= 128 {
                return Err(terr(429, "rate_limited", "设备授权请求过多，请稍后重试"));
            }
            st.grants.insert(
                handle.clone(),
                DeviceGrant { code: device, deadline: now + Duration::from_secs(expires as u64), next_poll: now + Duration::from_secs(interval as u64), interval: interval as u64, in_progress: false },
            );
        }
        Ok(json!({
            "device_code": handle, "user_code": user, "verification_uri": if page.is_empty() { direct.clone() } else { page },
            "verification_uri_complete": direct, "expires_in": expires, "interval": interval,
        }))
    }

    pub fn poll(&self, handle: &Value) -> TResult<Value> {
        self.configured()?;
        let h = handle.as_str().filter(|h| HANDLE.is_match(h)).ok_or_else(|| terr(400, "expired_token", "设备授权已过期，请重新获取设备码"))?;
        let code = {
            let mut st = self.state.lock();
            let now = Instant::now();
            let expired = st.grants.get(h).map(|g| g.deadline <= now).unwrap_or(true);
            if expired {
                st.grants.remove(h);
                return Err(terr(400, "expired_token", "设备授权已过期，请重新获取设备码"));
            }
            let g = st.grants.get_mut(h).unwrap();
            if g.in_progress || g.next_poll > now {
                return Err(terr(400, "authorization_pending", "等待 TIDAL 网页授权"));
            }
            g.in_progress = true;
            g.next_poll = now + Duration::from_secs(g.interval);
            g.code.clone()
        };
        let res = self
            .post(
                "token",
                &[("client_id", &self.client_id), ("device_code", &code), ("grant_type", "urn:ietf:params:oauth:grant-type:device_code"), ("scope", SCOPE)],
                Some((&self.client_id, &self.secret)),
            )
            .and_then(|t| Self::token(&t, true));
        let mut st = self.state.lock();
        match res {
            Ok(v) => {
                st.grants.remove(h);
                Ok(v)
            }
            Err(e) => {
                if let Some(g) = st.grants.get_mut(h) {
                    if e.code == "slow_down" || e.code == "upstream_timeout" {
                        g.interval = if e.code == "slow_down" { g.interval + 5 } else { g.interval * 2 };
                        g.next_poll = Instant::now() + Duration::from_secs(g.interval);
                        g.in_progress = false;
                    } else if e.code != "authorization_pending" {
                        st.grants.remove(h);
                    } else {
                        g.in_progress = false;
                    }
                }
                Err(e)
            }
        }
    }

    fn check_refresh(token: &Value) -> TResult<String> {
        match token.as_str() {
            Some(t) if !t.is_empty() && t.len() <= 4096 => Ok(t.to_string()),
            _ => Err(terr(400, "invalid_grant", "续期凭据无效")),
        }
    }

    pub fn refresh(&self, token: &Value) -> TResult<Value> {
        self.configured()?;
        let t = Self::check_refresh(token)?;
        limit(&mut self.state.lock().refreshes, 60)?;
        let r = self.post("token", &[("client_id", &self.client_id), ("refresh_token", &t), ("grant_type", "refresh_token"), ("scope", SCOPE)], Some((&self.client_id, &self.secret)))?;
        Self::token(&r, false)
    }

    pub fn hires(&self, token: &Value) -> TResult<Value> {
        if self.hires_id.is_empty() {
            return Err(terr(503, "hires_unconfigured", "后台尚未配置 Hi-Res 播放客户端"));
        }
        let t = Self::check_refresh(token)?;
        limit(&mut self.state.lock().refreshes, 60)?;
        let r = self.post(
            "token",
            &[("client_id", &self.hires_id), ("client_secret", &self.hires_secret), ("refresh_token", &t), ("grant_type", "refresh_token"), ("scope", HIRES_SCOPE)],
            None,
        )?;
        Self::token(&r, false)
    }

    // ------------------------------------------------------------------ browser PKCE flow

    fn browser_configured(&self) -> TResult<()> {
        if self.browser_id.is_empty() {
            return Err(terr(503, "browser_unconfigured", "后台尚未配置获准的 TIDAL 浏览器登录客户端"));
        }
        Ok(())
    }

    fn expire(st: &mut BrokerState) {
        let now = Instant::now();
        st.tickets.retain(|_, g| g.deadline > now);
        let live: std::collections::HashSet<String> = st.tickets.keys().cloned().collect();
        st.states.retain(|_, t| live.contains(t));
    }

    pub fn browser_start(&self) -> TResult<Value> {
        self.browser_configured()?;
        let (ticket, state, verifier) = (util::token_urlsafe(32), util::token_urlsafe(32), util::token_urlsafe(48));
        {
            let mut st = self.state.lock();
            limit(&mut st.starts, 20)?;
            Self::expire(&mut st);
            if st.tickets.len() >= 128 {
                return Err(terr(429, "rate_limited", "登录请求过多，请稍后重试"));
            }
            st.tickets.insert(ticket.clone(), BrowserGrant { ticket: ticket.clone(), verifier: verifier.clone(), deadline: Instant::now() + Duration::from_secs(600), result: None, error: None });
            st.states.insert(state.clone(), ticket.clone());
        }
        use sha2::Digest;
        let challenge = base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(sha2::Sha256::digest(verifier.as_bytes()));
        let q = url::form_urlencoded::Serializer::new(String::new())
            .append_pair("response_type", "code")
            .append_pair("client_id", &self.browser_id)
            .append_pair("redirect_uri", &self.redirect)
            .append_pair("scope", &self.browser_scope)
            .append_pair("code_challenge_method", "S256")
            .append_pair("code_challenge", &challenge)
            .append_pair("state", &state)
            .finish();
        Ok(json!({"authorization_url": format!("https://login.tidal.com/authorize?{q}"), "ticket": ticket, "expires_in": 600}))
    }

    /// OAuth redirect target; returns whether the login completed.
    pub fn browser_callback(&self, state: Option<&str>, code: Option<&str>, denied: bool) -> bool {
        if self.browser_configured().is_err() {
            return false;
        }
        let Some(state) = state.filter(|s| HANDLE.is_match(s)) else { return false };
        let (ticket, verifier) = {
            let mut st = self.state.lock();
            let Some(ticket) = st.states.remove(state) else { return false };
            match st.tickets.get(&ticket) {
                Some(g) if g.deadline > Instant::now() => (g.ticket.clone(), g.verifier.clone()),
                _ => return false,
            }
        };
        let res = (|| -> TResult<Value> {
            let code = code.filter(|c| !denied && !c.is_empty() && c.len() <= 4096).ok_or_else(|| terr(400, "access_denied", "TIDAL 授权已取消"))?;
            let t = self.post(
                "token",
                &[("grant_type", "authorization_code"), ("client_id", &self.browser_id), ("code", code), ("redirect_uri", &self.redirect), ("code_verifier", &verifier)],
                None,
            )?;
            let mut result = Self::token(&t, false)?;
            let access = util::s(&result, "access_token");
            result["user"] = self.account(&access)?;
            Ok(result)
        })();
        let mut st = self.state.lock();
        let Some(g) = st.tickets.get_mut(&ticket) else { return false };
        match res {
            Ok(r) => {
                if g.deadline <= Instant::now() {
                    st.tickets.remove(&ticket);
                    return false;
                }
                g.result = Some(r);
                true
            }
            Err(e) => {
                g.error = Some(e);
                false
            }
        }
    }

    fn account(&self, token: &str) -> TResult<Value> {
        let resp = self
            .client
            .get("https://api.tidal.com/v1/sessions")
            .bearer_auth(token)
            .header("Accept", "application/json")
            .send()
            .map_err(|_| terr(502, "upstream_error", "无法读取 TIDAL 账号信息"))?;
        match resp.status().as_u16() {
            401 | 403 => Err(terr(403, "playback_access_required", "浏览器已授权，但该客户端没有播放器所需的 TIDAL 接口权限")),
            s if s >= 400 => Err(terr(502, "upstream_error", "无法读取 TIDAL 账号信息")),
            _ => {
                let profile: Value = resp.json().map_err(|_| terr(502, "upstream_error", "无法读取 TIDAL 账号信息"))?;
                Ok(Self::token(&json!({"access_token": token, "expires_in": 1, "user": profile}), true)?["user"].clone())
            }
        }
    }

    pub fn browser_claim(&self, ticket: &Value) -> TResult<Value> {
        self.browser_configured()?;
        let t = ticket.as_str().filter(|t| HANDLE.is_match(t)).ok_or_else(|| terr(400, "expired_token", "浏览器授权已过期，请重新登录"))?;
        let mut st = self.state.lock();
        let live = st.tickets.get(t).map(|g| g.deadline > Instant::now()).unwrap_or(false);
        if !live {
            st.tickets.remove(t);
            return Err(terr(400, "expired_token", "浏览器授权已过期，请重新登录"));
        }
        let g = st.tickets.get(t).unwrap();
        if let Some(e) = g.error.clone() {
            st.tickets.remove(t);
            return Err(e);
        }
        match g.result.clone() {
            None => Ok(json!({"pending": true})),
            Some(r) => {
                st.tickets.remove(t);
                Ok(r)
            }
        }
    }

    pub fn browser_refresh(&self, token: &Value) -> TResult<Value> {
        self.browser_configured()?;
        let t = Self::check_refresh(token)?;
        limit(&mut self.state.lock().refreshes, 60)?;
        let r = self.post(
            "token",
            &[("grant_type", "refresh_token"), ("client_id", &self.browser_id), ("refresh_token", &t)],
            None,
        )?;
        Self::token(&r, false)
    }
}

pub fn browser_complete_page(ok: bool) -> String {
    let (title, detail) = if ok { ("授权已完成", "请返回听音室继续。") } else { ("授权未完成", "请返回听音室查看原因或重新登录。") };
    format!(
        "<!doctype html><html lang=zh-CN><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'><title>听音室 · TIDAL</title><body style='background:#10161a;color:#eef6f3;font-family:system-ui;padding:2rem'><main><h1>{title}</h1><p>{detail}</p></main></body></html>"
    )
}

// ==========================================================================================
// NetEase gateway
// ==========================================================================================

pub const NETEASE_PREFIX: &str = "/netease/";
const LEVELS: &[&str] = &["standard", "higher", "exhigh", "lossless", "hires", "jyeffect", "sky", "jymaster"];
static SESSION: LazyLock<Regex> = LazyLock::new(|| rx(r"^[A-Za-z0-9._~%+-]{16,4096}$"));
static PROOF: LazyLock<Regex> = LazyLock::new(|| rx(r"^[A-Za-z0-9_-]{8,128}\.[0-9]{13}\.[A-Za-z0-9_-]{43}$"));
static ID: LazyLock<Regex> = LazyLock::new(|| rx(r"^[1-9][0-9]{0,15}$"));
static LIMIT_NUM: LazyLock<Regex> = LazyLock::new(|| rx(r"^[0-9]{1,5}$"));
static BEFORE: LazyLock<Regex> = LazyLock::new(|| rx(r"^[1-9][0-9]{0,12}$"));
static TIME: LazyLock<Regex> = LazyLock::new(|| rx(r"^(?:-1|[1-9][0-9]{0,15})$"));

fn endpoint_spec(ep: &str) -> Option<(&'static [&'static str], &'static [&'static str], &'static [&'static str])> {
    Some(match ep {
        "cloudsearch" => (&["keywords", "type"], &["offset", "limit"], &["result"]),
        "album" => (&["id"], &[], &["album", "songs"]),
        "artists" => (&["id"], &[], &["artist", "hotSongs"]),
        "artist/album" => (&["id"], &["offset", "limit"], &["hotAlbums"]),
        "artist/desc" => (&["id"], &[], &["briefDesc", "introduction"]),
        "playlist/track/all" => (&["id"], &["offset", "limit"], &["songs"]),
        "song/url/v1" => (&["id", "level"], &[], &["data"]),
        "lyric" => (&["id"], &[], &["lrc", "tlyric"]),
        "comment/music" => (&["id"], &["offset", "limit", "before"], &["comments", "hotComments", "more", "total"]),
        "comment/floor" => (&["id", "parentCommentId"], &["limit", "time"], &["comments", "more", "total", "time"]),
        "song/red/count" => (&["id"], &[], &["data"]),
        "recommend/songs" => (&[], &[], &["data"]),
        "recommend/resource" => (&[], &[], &["recommend"]),
        "personalized" => (&[], &["limit"], &["result"]),
        "top/playlist" => (&[], &["cat", "limit", "offset"], &["playlists", "more"]),
        "user/account" => (&[], &[], &["account"]),
        "user/playlist" => (&["uid"], &["offset", "limit"], &["playlist", "more"]),
        "login/qr/start" => (&[], &[], &["proof", "qr"]),
        "login/qr/poll" => (&[], &[], &["session"]),
        _ => return None,
    })
}

fn public_comment(c: &Value) -> Value {
    let user = c.get("user").filter(|u| u.is_object()).cloned().unwrap_or(json!({}));
    let quoted: Vec<Value> = util::as_arr(c.get("beReplied"))
        .iter()
        .filter(|r| r.is_object())
        .map(|r| {
            let ru = r.get("user").filter(|u| u.is_object()).cloned().unwrap_or(json!({}));
            json!({"content": r.get("content").cloned().unwrap_or(Value::Null), "user": {"nickname": ru.get("nickname").cloned().unwrap_or(Value::Null)}})
        })
        .collect();
    let g = |k: &str| c.get(k).cloned().unwrap_or(Value::Null);
    json!({
        "commentId": g("commentId"), "content": g("content"), "likedCount": g("likedCount"), "time": g("time"),
        "user": {"nickname": user.get("nickname").cloned().unwrap_or(Value::Null)},
        "parentCommentId": if util::truthy(&g("parentCommentId")) { g("parentCommentId") } else { json!(0) },
        "beReplied": quoted,
    })
}

pub struct NeteaseGateway {
    base: String,
    client: Client,
    slots: AtomicUsize,
}

impl NeteaseGateway {
    pub fn new(base: &str) -> anyhow::Result<Self> {
        let base = base.trim_end_matches('/').to_string();
        if !base.is_empty() {
            let u = url::Url::parse(&base)?;
            let host = u.host_str().unwrap_or("");
            let loopback = u.scheme() == "http" && ["127.0.0.1", "[::1]", "::1"].contains(&host);
            if host.is_empty() || !u.username().is_empty() || u.password().is_some() || u.query().is_some() || u.fragment().is_some() || (u.scheme() != "https" && !loopback) {
                anyhow::bail!("netease_api_url must be an HTTPS or loopback HTTP base URL");
            }
        }
        Ok(Self { base, client: Client::builder().redirect(reqwest::redirect::Policy::none()).timeout(Duration::from_secs(8)).build()?, slots: AtomicUsize::new(0) })
    }

    pub fn enabled(&self) -> bool {
        !self.base.is_empty()
    }

    fn parse(ep: &str, query: &str) -> Result<Vec<(String, String)>, (u16, String)> {
        let bad = || (400, "网易云请求参数无效".to_string());
        let (req, opt, _) = endpoint_spec(ep).ok_or((404, "网易云接口不存在".to_string()))?;
        let pairs: Vec<(String, String)> = if query.is_empty() { vec![] } else { url::form_urlencoded::parse(query.as_bytes()).into_owned().collect() };
        if pairs.len() > 4 {
            return Err(bad());
        }
        let mut seen = std::collections::HashSet::new();
        for (k, _) in &pairs {
            if !seen.insert(k.clone()) || !(req.contains(&k.as_str()) || opt.contains(&k.as_str())) {
                return Err(bad());
            }
        }
        if !req.iter().all(|r| seen.contains(*r)) {
            return Err(bad());
        }
        for (k, v) in &pairs {
            let ok = match k.as_str() {
                "id" | "uid" | "parentCommentId" => ID.is_match(v) && v.parse::<u64>().map(|n| n < (1u64 << 52)).unwrap_or(false),
                "cat" => ["全部", "华语", "欧美", "流行", "摇滚", "民谣", "电子", "轻音乐"].contains(&v.as_str()),
                "keywords" => (1..=160).contains(&v.trim().chars().count()),
                "type" => ["1", "10", "100", "1000"].contains(&v.as_str()),
                "level" => LEVELS.contains(&v.as_str()),
                "limit" => LIMIT_NUM.is_match(v) && (1..=50).contains(&v.parse::<i64>().unwrap_or(-1)),
                "offset" => LIMIT_NUM.is_match(v) && (0..=10000).contains(&v.parse::<i64>().unwrap_or(-1)),
                "before" => BEFORE.is_match(v),
                "time" => TIME.is_match(v),
                _ => true,
            };
            if !ok {
                return Err(bad());
            }
        }
        Ok(pairs)
    }

    /// Validate and forward a `/netease/<endpoint>` request. `Err((status, message))` on failure.
    pub fn fetch(&self, path: &str, query: &str, session: Option<&str>, proof: Option<&str>) -> Result<Value, (u16, String)> {
        let ep = path.strip_prefix(NETEASE_PREFIX).unwrap_or(path);
        let mut params = Self::parse(ep, query)?;
        let mut up: Vec<(&str, String)> = Vec::new();
        if (ep == "user/account" || ep == "user/playlist") && session.map(|s| s.is_empty()).unwrap_or(true) {
            return Err((401, "请先登录网易云".into()));
        }
        if ep == "login/qr/poll" {
            let p = proof.unwrap_or("");
            if !PROOF.is_match(p) {
                return Err((400, "网易云登录凭据无效".into()));
            }
            up.push(("X-Netease-QR-Proof", p.to_string()));
        }
        if ["song/url/v1", "recommend/songs", "recommend/resource", "user/account", "user/playlist", "playlist/track/all"].contains(&ep) {
            if let Some(s) = session.filter(|s| !s.is_empty()) {
                if !SESSION.is_match(s) {
                    return Err((400, "网易云会话格式无效".into()));
                }
                up.push(("X-Netease-Session", s.to_string()));
            }
        }
        if self.base.is_empty() {
            return Err((503, "网易云服务暂未启用".into()));
        }
        if self.slots.fetch_add(1, Ordering::SeqCst) >= 4 {
            self.slots.fetch_sub(1, Ordering::SeqCst);
            return Err((503, "网易云服务繁忙，请稍后重试".into()));
        }
        if ep == "comment/floor" {
            params.push(("type".into(), "0".into()));
        }
        let res = (|| -> Option<Value> {
            let mut rb = self.client.get(format!("{}/{ep}", self.base)).query(&params).header("Accept", "application/json");
            for (k, v) in &up {
                rb = rb.header(*k, v);
            }
            let resp = rb.send().ok()?;
            if resp.status().as_u16() >= 300 {
                return None;
            }
            let bytes = resp.bytes().ok()?;
            if bytes.len() > 8 * 1024 * 1024 {
                return None;
            }
            let mut data: Value = serde_json::from_slice(&bytes).ok()?;
            if !data.is_object() {
                return None;
            }
            if ep == "user/account" {
                data["account"] = match data.get("account") {
                    Some(a @ Value::Object(_)) => json!({"id": a.get("id").cloned().unwrap_or(Value::Null)}),
                    _ => Value::Null,
                };
            }
            if ep == "comment/music" {
                for k in ["comments", "hotComments"] {
                    if let Some(Value::Array(list)) = data.get(k).cloned() {
                        data[k] = Value::Array(list.iter().filter(|c| c.is_object()).map(public_comment).collect());
                    }
                }
            }
            if ep == "comment/floor" {
                let floor = data.get("data").filter(|d| d.is_object()).cloned().unwrap_or(json!({}));
                data = json!({
                    "code": data.get("code").cloned().unwrap_or(json!(200)),
                    "comments": util::as_arr(floor.get("comments")).iter().filter(|c| c.is_object()).map(public_comment).collect::<Vec<_>>(),
                    "more": util::b(&floor, "hasMore"), "total": if util::b(&floor, "totalCount") { floor["totalCount"].clone() } else { json!(0) },
                    "time": if util::b(&floor, "time") { floor["time"].clone() } else { json!(0) },
                });
            }
            let code = data.get("code").cloned().unwrap_or(json!(200));
            let ok = code == json!(200) || code == json!(803);
            let mut out = Map::new();
            out.insert("code".into(), code);
            if ok {
                for k in endpoint_spec(ep).map(|s| s.2).unwrap_or(&[]) {
                    if let Some(v) = data.get(*k) {
                        out.insert(k.to_string(), v.clone());
                    }
                }
            }
            Some(Value::Object(out))
        })();
        self.slots.fetch_sub(1, Ordering::SeqCst);
        res.ok_or((502, "网易云上游服务暂不可用".into()))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn netease_param_validation() {
        assert!(NeteaseGateway::parse("cloudsearch", "keywords=abc&type=1").is_ok());
        assert_eq!(NeteaseGateway::parse("cloudsearch", "keywords=abc").unwrap_err().0, 400);
        assert_eq!(NeteaseGateway::parse("cloudsearch", "keywords=abc&type=7").unwrap_err().0, 400);
        assert_eq!(NeteaseGateway::parse("nope", "").unwrap_err().0, 404);
        assert!(NeteaseGateway::parse("lyric", "id=123").is_ok());
        assert!(NeteaseGateway::parse("lyric", "id=0123").is_err());
        assert!(NeteaseGateway::parse("top/playlist", "cat=华语&limit=50").is_ok());
        let g = NeteaseGateway::new("").unwrap();
        assert_eq!(g.fetch("/netease/lyric", "id=1", None, None).unwrap_err().0, 503);
        assert!(NeteaseGateway::new("http://example.com").is_err());
    }
}
