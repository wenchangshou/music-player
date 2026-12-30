//! Multi-device relay hub: device long-poll mailbox, control receipts, cover thumbnails,
//! mirrored-library queries and Android OTA distribution.
//!
//! This replaces both the retired standalone relay (`server.py`, music.5ifly.art) and the
//! `relay_hub.py` module embedded in the web player: one process, one account database.

use crate::auth::Auth;
use crate::mirror::LibraryMirror;
use crate::util::{self, ApiError, ApiResult};
use base64::Engine;
use parking_lot::{Condvar, Mutex};
use regex::Regex;
use serde_json::{json, Map, Value};
use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::{Arc, LazyLock};
use std::time::{Duration, Instant};

/// The Android relay client uses a 15 s read timeout, so a held poll must return well before
/// that, and a device counts as online for longer than one hold plus the client's 1.5 s pause.
pub const ONLINE_TIMEOUT: f64 = 25.0;
pub const POLL_HOLD: f64 = 2.5;
pub const COMMAND_TTL: f64 = 15.0;
pub const RECEIPT_TTL: f64 = 60.0;
pub const MAX_ARTWORK: usize = 96 * 1024;

static ID_RE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^[a-zA-Z0-9_-]{1,64}$").unwrap());
static ARTWORK_KEY_RE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^[A-Za-z0-9:._-]{1,128}$").unwrap());
static ARTWORK_TOKEN_RE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^[A-Za-z0-9_-]{24}$").unwrap());
static DEVICE_ART_RE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^/api/artwork/(-?\d+)$").unwrap());
static SHA256_RE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^[0-9a-f]{64}$").unwrap());
static REV_PREFIX: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^v\d+:").unwrap());

static EPOCH: LazyLock<Instant> = LazyLock::new(Instant::now);

/// Monotonic seconds (`time.monotonic()`).
pub fn mono() -> f64 {
    EPOCH.elapsed().as_secs_f64()
}

/// A lightweight handle to a registered device (looked up by id under the hub lock).
#[derive(Debug, Clone)]
pub struct DeviceRef {
    pub id: String,
    pub name: String,
    pub platform: String,
    pub username: String,
}

#[derive(Debug, Default)]
struct RelayDevice {
    name: String,
    platform: String,
    username: String,
    last_seen: Option<f64>,
    state_seen: f64,
    state: Map<String, Value>,
    pending: Vec<(f64, String, Value)>,
    inflight: HashMap<String, f64>,
    receipts: HashMap<String, (f64, Value)>,
    revoked: bool,
    /// (artwork_key, token) for the cover of the device's current local track.
    artwork: Option<(String, Option<String>)>,
}

impl RelayDevice {
    fn online(&self) -> bool {
        self.last_seen.map(|t| mono() - t < ONLINE_TIMEOUT).unwrap_or(false)
    }

    fn feature(&self, name: &str) -> bool {
        util::as_arr(self.state.get("features")).iter().any(|v| v == name)
    }

    // A hold, receipt or artwork upload renews the lease, but only a state
    // sample resets the playback clock. Never rely on the phone's wall clock.
    fn position(&self) -> i64 {
        let ms = |k| self.state.get(k).and_then(Value::as_i64).unwrap_or(0).max(0);
        let mut pos = ms("position");
        if self.state.get("playing") == Some(&Value::Bool(true)) && self.state.get("loading") != Some(&Value::Bool(true)) {
            let speed = self.state.get("speed").and_then(Value::as_f64).unwrap_or(1.0);
            pos = pos.saturating_add(((mono() - self.state_seen) * 1000.0 * speed.max(0.0)) as i64);
        }
        let duration = ms("duration");
        if duration > 0 { pos.min(duration) } else { pos }
    }

    fn raw_index(&self) -> i64 {
        if let Some(i) = self.state.get("rawIndex").and_then(Value::as_i64) {
            return i;
        }
        let idx = self.state.get("index").and_then(Value::as_i64).unwrap_or(-1);
        if idx < 0 { -1 } else { idx.saturating_add(self.state.get("queueOffset").and_then(Value::as_i64).unwrap_or(0)) }
    }

    fn cleanup(&mut self, now: f64) {
        self.pending.retain(|(exp, _, _)| *exp > now);
        self.inflight.retain(|_, exp| *exp > now);
        self.receipts.retain(|_, (exp, _)| *exp > now);
    }
}

#[derive(Default)]
struct Inner {
    devices: HashMap<String, RelayDevice>,
    artworks: HashMap<String, (String, Vec<u8>)>,
    mirror_art_inflight: HashMap<String, Arc<(Mutex<bool>, Condvar)>>,
}

pub struct RelayHub {
    auth: Arc<Auth>,
    inner: Mutex<Inner>,
    signal: Condvar,
    state_changed: Condvar,
    pub mirror: Arc<LibraryMirror>,
    pub releases: PathBuf,
}

fn is_web_url(v: Option<&Value>) -> bool {
    matches!(v, Some(Value::String(s)) if s.starts_with("https://") || s.starts_with("http://"))
}

/// The app polls with "v2:<rev>" but uploads its mirror as "v3:<rev>"; compare the counter only.
pub fn library_rev_differs(stored: Option<&str>, reported: &Value) -> bool {
    let reported = util::py_str(reported);
    let reported = reported.trim();
    if reported.is_empty() || matches!(reported, "False") {
        return false;
    }
    match stored {
        None => true,
        Some(s) => REV_PREFIX.replace(s, "") != REV_PREFIX.replace(reported, ""),
    }
}

fn decode_jpeg(v: Option<&Value>) -> Option<Vec<u8>> {
    let jpeg = v?.as_str()?;
    if jpeg.len() > MAX_ARTWORK * 4 / 3 + 4 {
        return None;
    }
    let data = base64::engine::general_purpose::STANDARD.decode(jpeg).ok()?;
    if data.len() <= MAX_ARTWORK && data.starts_with(&[0xff, 0xd8, 0xff]) {
        Some(data)
    } else {
        None
    }
}

impl RelayHub {
    pub fn new(auth: Arc<Auth>, data_dir: &Path, releases_dir: &str) -> anyhow::Result<Self> {
        let mirror = Arc::new(LibraryMirror::open(&data_dir.join("relay_mirror.db"))?);
        Ok(Self {
            auth,
            inner: Mutex::new(Inner::default()),
            signal: Condvar::new(),
            state_changed: Condvar::new(),
            mirror,
            releases: resolve_releases_dir(data_dir, releases_dir),
        })
    }

    fn get_or_create<'a>(inner: &'a mut Inner, id: &str, name: &str, platform: &str, username: &str) -> &'a mut RelayDevice {
        let dev = inner.devices.entry(id.to_string()).or_insert_with(|| RelayDevice {
            name: if name.is_empty() { id.to_string() } else { name.to_string() },
            platform: if platform.is_empty() { "desktop".into() } else { platform.to_string() },
            username: username.to_lowercase(),
            ..Default::default()
        });
        if !name.is_empty() {
            dev.name = name.to_string();
        }
        if !platform.is_empty() {
            dev.platform = platform.to_string();
        }
        if !username.is_empty() {
            dev.username = username.to_lowercase();
        }
        dev.revoked = false;
        dev
    }

    fn dev_ref(id: &str, dev: &RelayDevice) -> DeviceRef {
        DeviceRef { id: id.to_string(), name: dev.name.clone(), platform: dev.platform.clone(), username: dev.username.clone() }
    }

    // ------------------------------------------------------------------ authentication

    pub fn device_for_token(&self, identifier: &str, auth_header: &str) -> ApiResult<DeviceRef> {
        let row = self.auth.session_row(auth_header);
        match row {
            Some((id, username, platform, name)) if id == identifier && platform != "web" && !self.auth.is_user_disabled(&username) => {
                let mut inner = self.inner.lock();
                // A revoked device object is dropped from the map; re-registering is fine since
                // its session (checked above) is still valid.
                let dev = Self::get_or_create(&mut inner, &id, &name, &platform, &username);
                Ok(Self::dev_ref(&id, dev))
            }
            _ => util::fail(401, "设备会话无效"),
        }
    }

    pub fn target_device_for_user(&self, username: &str, device_id: &str) -> ApiResult<DeviceRef> {
        let uname = username.trim().to_lowercase();
        let sel = self.auth.devices(&uname).into_iter().find(|d| d.0 == device_id);
        let (id, owner, platform, name) = sel.ok_or_else(|| ApiError::not_found("设备不存在"))?;
        if owner.to_lowercase() != uname {
            return util::fail(403, "无权访问其他用户的设备");
        }
        let mut inner = self.inner.lock();
        let dev = Self::get_or_create(&mut inner, &id, &name, &platform, &owner);
        Ok(Self::dev_ref(&id, dev))
    }

    /// Immediately evict a single device session from memory (e.g. on logout or admin revoke).
    pub fn evict_device(&self, device_id: &str) {
        let id = device_id.trim();
        if id.is_empty() {
            return;
        }
        let mut inner = self.inner.lock();
        if inner.devices.contains_key(id) {
            Self::drop_artwork(&mut inner, id);
            inner.devices.remove(id);
            self.signal.notify_all();
            self.state_changed.notify_all();
        }
    }

    /// Immediately evict all devices belonging to a user (e.g. when disabled or deleted).
    pub fn evict_user_devices(&self, username: &str) {
        let uname = username.trim().to_lowercase();
        if uname.is_empty() {
            return;
        }
        let mut inner = self.inner.lock();
        let ids: Vec<String> = inner
            .devices
            .iter()
            .filter(|(_, d)| d.username.eq_ignore_ascii_case(&uname))
            .map(|(k, _)| k.clone())
            .collect();
        if !ids.is_empty() {
            for id in ids {
                Self::drop_artwork(&mut inner, &id);
                inner.devices.remove(&id);
            }
            self.signal.notify_all();
            self.state_changed.notify_all();
        }
    }

    fn drop_artwork(inner: &mut Inner, id: &str) {
        let token = inner.devices.get_mut(id).and_then(|d| d.artwork.take()).and_then(|a| a.1);
        if let Some(t) = token {
            inner.artworks.remove(&t);
        }
    }

    pub fn stats_summary(&self) -> (usize, usize, usize) {
        let inner = self.inner.lock();
        let total = inner.devices.len();
        let online = inner.devices.values().filter(|d| d.online()).count();
        let artworks = inner.artworks.len();
        (total, online, artworks)
    }

    pub fn revoke_device(&self, username: &str, device_id: &str, drop_mirror: bool) -> ApiResult<Value> {
        if !ID_RE.is_match(device_id) {
            return util::fail(400, "设备标识无效");
        }
        let mut inner = self.inner.lock();
        if !self.auth.revoke(username, device_id) {
            return util::fail(404, "设备不存在");
        }
        if inner.devices.contains_key(device_id) {
            Self::drop_artwork(&mut inner, device_id);
            inner.devices.remove(device_id);
            self.signal.notify_all();
            self.state_changed.notify_all();
        }
        if drop_mirror {
            self.mirror.delete_device(device_id);
        }
        Ok(json!({"ok": true}))
    }

    pub fn revoke_other_devices(&self, username: &str, keep_id: &str) -> Value {
        let mut inner = self.inner.lock();
        for ident in self.auth.revoke_others(username, keep_id) {
            if inner.devices.contains_key(&ident) {
                Self::drop_artwork(&mut inner, &ident);
                inner.devices.remove(&ident);
            }
            self.mirror.delete_device(&ident);
        }
        self.signal.notify_all();
        self.state_changed.notify_all();
        json!({"ok": true})
    }

    // ------------------------------------------------------------------ device endpoints

    pub fn poll(&self, dref: &DeviceRef, payload: &Value) -> ApiResult<Value> {
        let state = payload.get("state").cloned();
        let result = payload.get("result").cloned();
        let long_poll = payload.get("wait") == Some(&Value::Bool(true));
        let state = state.map(|s| self.viewer_covers(&dref.id, s));
        let result = result.map(|r| self.viewer_covers(&dref.id, r));
        let mut now = mono();
        let mut inner = self.inner.lock();
        let revoked = |inner: &Inner| inner.devices.get(&dref.id).map(|d| d.revoked).unwrap_or(true);
        if revoked(&inner) {
            return util::fail(401, "设备已移除，请重新登录");
        }
        let mut reply = Map::new();
        if let Some(lib_rev) = payload.get("library_rev") {
            if !lib_rev.is_null() && library_rev_differs(self.mirror.revision(&dref.id).as_deref(), lib_rev) {
                reply.insert("library_sync_needed".into(), json!(true));
            }
        }
        {
            let inner_ref = &mut *inner;
            let dev = inner_ref.devices.get_mut(&dref.id).unwrap();
            dev.cleanup(now);
            dev.last_seen = Some(now);
            if let Some(Value::Object(st)) = state {
                let merged = merge_unchanged_queue(dev, st, &mut reply);
                let synced = sync_artwork(dev, &mut inner_ref.artworks, payload, merged, &mut reply);
                dev.state = synced;
                dev.state_seen = now;
                self.state_changed.notify_all();
            }
            let dev = inner_ref.devices.get_mut(&dref.id).unwrap();
            if let Some(Value::Object(res)) = &result {
                let cid = util::s(&Value::Object(res.clone()), "id");
                if !cid.is_empty() {
                    dev.inflight.remove(&cid);
                    let stamped = stamp_receipt_cover(dev, Value::Object(res.clone()));
                    dev.receipts.insert(cid, (now + RECEIPT_TTL, stamped));
                    self.signal.notify_all();
                }
            }
        }
        if long_poll {
            reply.insert("wait".into(), json!(true));
        }
        let pending_empty = |inner: &Inner| inner.devices.get(&dref.id).map(|d| d.pending.is_empty()).unwrap_or(true);
        if result.is_some() && !result.as_ref().unwrap().is_null() && pending_empty(&inner) {
            return Ok(Value::Object(reply));
        }
        let needs_upload = reply.get("artwork_needed").map(util::truthy).unwrap_or(false)
            || reply.get("queue_needed").map(util::truthy).unwrap_or(false);
        if long_poll && pending_empty(&inner) && !needs_upload {
            let deadline = Instant::now() + Duration::from_secs_f64(POLL_HOLD);
            loop {
                if !pending_empty(&inner) || revoked(&inner) {
                    break;
                }
                if self.signal.wait_until(&mut inner, deadline).timed_out() {
                    break;
                }
            }
            if revoked(&inner) {
                return util::fail(401, "设备已移除，请重新登录");
            }
            now = mono();
            let dev = inner.devices.get_mut(&dref.id).unwrap();
            dev.cleanup(now);
            dev.last_seen = Some(now);
        }
        let dev = inner.devices.get_mut(&dref.id).unwrap();
        if dev.pending.is_empty() {
            return Ok(Value::Object(reply));
        }
        let (expires_at, cid, cmd) = dev.pending.remove(0);
        if util::b(&cmd, "transfer") {
            // The receiver can spend part of the receipt window preparing a long queue.
            // Use elapsed time on the server, so device clocks need not agree.
            reply.insert("remainingMs".into(), json!(((expires_at - now).max(0.0) * 1000.0) as u64));
        }
        dev.inflight.insert(cid.clone(), now + 60.0);
        reply.insert("id".into(), json!(cid));
        reply.insert("command".into(), cmd);
        Ok(Value::Object(reply))
    }

    pub fn report_receipt(&self, dref: &DeviceRef, payload: &Value) -> ApiResult<Value> {
        let cid = util::s(payload, "id");
        if cid.is_empty() {
            return util::fail(400, "回执缺少命令 ID");
        }
        let payload = self.viewer_covers(&dref.id, payload.clone());
        let now = mono();
        let mut inner = self.inner.lock();
        if let Some(dev) = inner.devices.get_mut(&dref.id) {
            dev.cleanup(now);
            dev.last_seen = Some(now);
            dev.inflight.remove(&cid);
            let stamped = stamp_receipt_cover(dev, payload);
            dev.receipts.insert(cid, (now + RECEIPT_TTL, stamped));
            self.signal.notify_all();
        }
        Ok(json!({"ok": true}))
    }

    /// Device results name local covers /api/artwork/<track id>, which only the phone serves.
    /// Point them at the album cover of the device's mirrored library instead.
    fn viewer_covers(&self, device_id: &str, value: Value) -> Value {
        fn collect(node: &Value, found: &mut HashSet<i64>) {
            match node {
                Value::Object(m) => m.values().for_each(|v| collect(v, found)),
                Value::Array(a) => a.iter().for_each(|v| collect(v, found)),
                Value::String(s) => {
                    if let Some(c) = DEVICE_ART_RE.captures(s) {
                        if let Ok(n) = c[1].parse() {
                            found.insert(n);
                        }
                    }
                }
                _ => {}
            }
        }
        fn swap(node: Value, urls: &HashMap<i64, String>) -> Value {
            match node {
                Value::Object(m) => Value::Object(m.into_iter().map(|(k, v)| (k, swap(v, urls))).collect()),
                Value::Array(a) => Value::Array(a.into_iter().map(|v| swap(v, urls)).collect()),
                Value::String(s) => {
                    if let Some(c) = DEVICE_ART_RE.captures(&s) {
                        if let Some(u) = c[1].parse::<i64>().ok().and_then(|n| urls.get(&n)) {
                            return Value::String(u.clone());
                        }
                    }
                    Value::String(s)
                }
                other => other,
            }
        }
        let mut found = HashSet::new();
        collect(&value, &mut found);
        if found.is_empty() {
            return value;
        }
        let urls = self.mirror.album_cover_urls(device_id, &found);
        if urls.is_empty() {
            return value;
        }
        swap(value, &urls)
    }

    /// Album cover of a mirrored library: cached on disk, or asked once from its online device.
    pub fn fetch_mirror_artwork(&self, token: &str) -> Option<Vec<u8>> {
        use crate::mirror::ArtLookup;
        let (device_id, track_id) = match self.mirror.lookup_artwork(token) {
            ArtLookup::Hit(b) => return Some(b),
            ArtLookup::Miss(dev, tid) => (dev, tid),
            ArtLookup::None => return None,
        };
        let (event, leader) = {
            let mut inner = self.inner.lock();
            match inner.mirror_art_inflight.get(token) {
                Some(ev) => (ev.clone(), false),
                None => {
                    let ev = Arc::new((Mutex::new(false), Condvar::new()));
                    inner.mirror_art_inflight.insert(token.to_string(), ev.clone());
                    (ev, true)
                }
            }
        };
        if !leader {
            let (lock, cv) = &*event;
            let mut done = lock.lock();
            if !*done {
                cv.wait_for(&mut done, Duration::from_secs(7));
            }
            drop(done);
            return match self.mirror.lookup_artwork(token) {
                ArtLookup::Hit(b) => Some(b),
                _ => None,
            };
        }
        let outcome = (|| {
            let payload = self.ask_device_for_artwork(&device_id, track_id)?;
            if !payload.is_object() || payload.get("error").map(util::truthy).unwrap_or(false) {
                return None;
            }
            if let Some(data) = decode_jpeg(payload.get("jpeg")) {
                self.mirror.store_artwork(token, Some(&data));
                return Some(data);
            }
            if payload.get("none") == Some(&Value::Bool(true)) {
                self.mirror.store_artwork(token, None);
            }
            None
        })();
        {
            let mut inner = self.inner.lock();
            inner.mirror_art_inflight.remove(token);
        }
        let (lock, cv) = &*event;
        *lock.lock() = true;
        cv.notify_all();
        outcome
    }

    fn ask_device_for_artwork(&self, device_id: &str, track_id: i64) -> Option<Value> {
        let cid = util::token_urlsafe(12);
        let mut inner = self.inner.lock();
        let now = mono();
        {
            let dev = inner.devices.get_mut(device_id)?;
            if !dev.online() {
                return None;
            }
            dev.cleanup(now);
            if dev.pending.len() + dev.inflight.len() >= 48 {
                return None;
            }
            dev.pending.push((now + 10.0, cid.clone(), json!({"op": "artwork", "id": track_id})));
        }
        self.signal.notify_all();
        let deadline = Instant::now() + Duration::from_secs_f64(6.5);
        loop {
            if let Some(dev) = inner.devices.get_mut(device_id) {
                if let Some(hit) = dev.receipts.remove(&cid) {
                    return hit.1.get("payload").cloned();
                }
            }
            if self.signal.wait_until(&mut inner, deadline).timed_out() {
                if let Some(dev) = inner.devices.get_mut(device_id) {
                    if let Some(hit) = dev.receipts.remove(&cid) {
                        return hit.1.get("payload").cloned();
                    }
                }
                return None;
            }
        }
    }

    pub fn artwork_bytes_for_user(&self, username: &str, token: &str) -> Option<Vec<u8>> {
        if !ARTWORK_TOKEN_RE.is_match(token) {
            return None;
        }
        let uname = username.trim().to_lowercase();
        self.inner.lock().artworks.get(token).and_then(|(owner, bytes)| {
            if owner.eq_ignore_ascii_case(&uname) {
                Some(bytes.clone())
            } else {
                None
            }
        })
    }

    pub fn library_sync(&self, dref: &DeviceRef, payload: &Value) -> ApiResult<Value> {
        {
            let mut inner = self.inner.lock();
            if let Some(dev) = inner.devices.get_mut(&dref.id) {
                dev.last_seen = Some(mono());
            }
        }
        self.mirror.sync(
            &dref.id,
            payload.get("revision").unwrap_or(&Value::Null),
            payload.get("tracks").unwrap_or(&Value::Null),
            payload.get("playlists"),
            true,
        )
    }

    // ------------------------------------------------------------------ controller endpoints

    pub fn list_devices(&self, username: &str, current_session_id: &str) -> Value {
        let uname = username.trim().to_lowercase();
        let rows = self.auth.devices(&uname);
        let mut listing = Vec::new();
        let mut inner = self.inner.lock();
        for (id, user, platform, name) in rows {
            let dev = Self::get_or_create(&mut inner, &id, &name, &platform, &user);
            let online = dev.online();
            let volume = if online { dev.state.get("volume").cloned().unwrap_or(Value::Null) } else { Value::Null };
            let flag = |k| online && dev.state.get(k).and_then(Value::as_bool).unwrap_or(false);
            let playing = flag("playing");
            let loading = flag("loading");
            let queue_total = if online {
                dev.state
                    .get("queueTotal")
                    .cloned()
                    .unwrap_or_else(|| json!(util::as_arr(dev.state.get("queue")).len()))
            } else {
                json!(0)
            };
            listing.push(json!({
                "id": id,
                "name": dev.name,
                "platform": dev.platform,
                "online": online,
                "version": dev.state.get("version").and_then(Value::as_str).unwrap_or(""),
                "self": id == current_session_id,
                "lastSeenAgo": dev.last_seen.map(|t| (mono() - t) as i64),
                "volume": volume,
                "volumeControllable": online && dev.state.get("volumeControllable").and_then(Value::as_bool)
                    .unwrap_or_else(|| volume.as_f64().is_some_and(|v| v >= 0.0)),
                "supportsPause": flag("supportsPause"),
                "seekable": flag("seekable"),
                "playing": playing,
                "loading": loading,
                "actualPlaying": online && dev.state.get("actualPlaying").and_then(Value::as_bool).unwrap_or(playing && !loading),
                "positionMs": if online { dev.position() } else { 0 },
                "durationMs": if online { dev.state.get("duration").and_then(Value::as_i64).unwrap_or(0) } else { 0 },
                "rawIndex": if online { dev.raw_index() } else { -1 },
                "revision": if online { dev.state.get("revision").or_else(|| dev.state.get("queueRevision")) } else { None },
                "queueTotal": queue_total,
                "nowPlaying": if online { now_playing_summary(&dev.state) } else { Value::Null },
                "mirror": self.mirror.summary(&id),
            }));
        }
        json!({"username": uname, "devices": listing})
    }

    pub fn snapshot(&self, dref: &DeviceRef, slim: bool) -> ApiResult<Value> {
        let inner = self.inner.lock();
        let dev = inner.devices.get(&dref.id).ok_or_else(|| ApiError::new(409, "设备离线"))?;
        if !dev.online() {
            return util::fail(409, "设备离线");
        }
        let mut st = dev.state.clone();
        let index = dev.raw_index();
        st.insert("rawIndex".into(), json!(index));
        st.insert("position".into(), json!(dev.position()));
        if let Some(revision) = dev.state.get("revision").or_else(|| dev.state.get("queueRevision")) {
            st.insert("revision".into(), revision.clone());
            st.insert("queueRevision".into(), revision.clone());
        }
        if slim {
            st.remove("queue");
            st.remove("queueOffset");
            st.insert("index".into(), json!(index));
            st.insert("slim".into(), json!(true));
        }
        Ok(Value::Object(st))
    }

    pub fn control(&self, dref: &DeviceRef, command: &Value) -> ApiResult<Value> {
        self.enqueue_control(dref, command, mono() + COMMAND_TTL)
    }

    fn enqueue_control(&self, dref: &DeviceRef, command: &Value, deadline: f64) -> ApiResult<Value> {
        let op = util::s(command, "op");
        if op == "library" && command.get("action").and_then(Value::as_str) == Some("local") {
            let mirrored = self.mirror.summary(&dref.id);
            if mirrored.get("tracks").and_then(Value::as_i64).unwrap_or(0) > 0 {
                if let Some(res) = self.mirror.query_local(&dref.id, command) {
                    let cid = format!("m_{}", util::token_urlsafe(10));
                    let now = mono();
                    let receipt_body = json!({
                        "ok": true,
                        "pending": false,
                        "id": cid,
                        "result": res,
                        "mirrored": true
                    });
                    {
                        let mut inner = self.inner.lock();
                        let dev = inner.devices.entry(dref.id.clone()).or_insert_with(|| RelayDevice {
                            name: dref.name.clone(),
                            platform: dref.platform.clone(),
                            username: dref.username.clone(),
                            ..Default::default()
                        });
                        dev.cleanup(now);
                        dev.receipts.insert(cid.clone(), (now + RECEIPT_TTL, receipt_body));
                    }
                    return Ok(json!({
                        "ok": true,
                        "id": cid,
                        "command": cid,
                        "queued": false,
                        "result": res,
                        "mirrored": true
                    }));
                }
            }
        }
        let cid = util::token_urlsafe(12);
        let now = mono();
        let mut inner = self.inner.lock();
        let dev = inner.devices.get_mut(&dref.id).ok_or_else(|| ApiError::new(409, "设备离线"))?;
        if !dev.online() {
            return util::fail(409, "设备离线");
        }
        dev.cleanup(now);
        let mut command = command.clone();
        if op == "volume" {
            if dev.state.get("volumeControllable") == Some(&Value::Bool(false)) {
                return util::fail(409, "请在播放设备上调节硬件音量");
            }
            let volume = util::py_float(&command["value"], -1.0);
            if !(0.0..=100.0).contains(&volume) {
                return util::fail(400, "音量无效");
            }
            // Old Android receivers interpret the inclusive range (0,1] as a
            // fraction. A controller asking for 1% must never produce 100%.
            if dev.platform == "android" && !dev.feature("volumePercent") && volume > 0.0 && volume <= 1.0 {
                command["value"] = json!(volume / 100.0);
            }
        }
        if op == "seek" && dev.state.get("seekable") == Some(&Value::Bool(false)) {
            return util::fail(409, "当前曲目暂不支持跳转");
        }
        let wants_ordered_play = (op == "library"
            && command.get("action").and_then(Value::as_str) == Some("play-list")
            && !util::b(&command, "shuffle")
            && !util::b(&command, "orderedCycle"))
            || (op == "tracks"
                && util::or(util::s(&command, "mode"), "play") == "play"
                && !util::b(&command, "shuffle"));
        if wants_ordered_play
            && !dev.feature("orderedPlayList")
            && dev.state.get("shuffle").and_then(Value::as_bool) == Some(true)
            && !dev.pending.iter().any(|(_, _, c)| util::s(c, "op") == "shuffle")
            && !dev.inflight.keys().any(|k| k.starts_with("sh_"))
        {
            // Older Android builds keep their persistent `shuffle` toggle on during `play-list`
            // with `shuffle: false`, scrambling every track after index 0. Queue a synchronous
            // `shuffle` toggle first (non-async on Android, so it runs before the next poll
            // fetches `play-list`).
            let scid = format!("sh_{}", util::token_urlsafe(8));
            dev.pending.push((deadline, scid, json!({"op": "shuffle"})));
            dev.state.insert("shuffle".into(), json!(false));
        }
        dev.pending.push((deadline, cid.clone(), command));
        self.signal.notify_all();
        // "command" is the field name the classic phone remote (/remote) reads.
        Ok(json!({"id": cid, "command": cid, "queued": true}))
    }

    pub fn receipt(&self, dref: &DeviceRef, command_id: &str, wait: bool) -> ApiResult<Value> {
        self.receipt_until(dref, command_id, wait, mono() + 12.0)
    }

    fn receipt_until(&self, dref: &DeviceRef, command_id: &str, wait: bool, deadline: f64) -> ApiResult<Value> {
        let cid = command_id.trim();
        if cid.is_empty() {
            return util::fail(400, "缺少 command 参数");
        }
        let mut inner = self.inner.lock();
        loop {
            let now = mono();
            let (hit, online) = match inner.devices.get_mut(&dref.id) {
                Some(dev) => {
                    dev.cleanup(now);
                    (dev.receipts.get(cid).map(|h| h.1.clone()), dev.online())
                }
                None => (None, false),
            };
            if let Some(mut done) = hit {
                if let Value::Object(m) = &mut done {
                    if !m.contains_key("result") {
                        let r = match m.get("payload") {
                            Some(p @ Value::Object(_)) => p.clone(),
                            _ => json!({}),
                        };
                        m.insert("result".into(), r);
                    }
                }
                return Ok(done);
            }
            if !wait || now >= deadline || !online {
                return Ok(json!({"pending": true, "held": wait, "id": cid}));
            }
            let t = (deadline - now).clamp(0.05, 1.0);
            self.signal.wait_for(&mut inner, Duration::from_secs_f64(t));
        }
    }

    /// A transfer must wait for the addressed device, not just its mailbox.
    /// Shorter deadlines on snapshot and pause keep the entire operation bounded.
    pub(crate) fn confirmed_control(&self, device: &DeviceRef, command: &Value, seconds: f64) -> ApiResult<Value> {
        let deadline = mono() + seconds;
        let queued = self.enqueue_control(device, command, deadline)?;
        let id = util::s(&queued, "command");
        let mut receipt = self.receipt_until(device, &id, true, deadline)?;
        if util::b(&receipt, "pending") {
            // Don't deliver an expired transfer or pause on the next reconnect.
            if let Some(dev) = self.inner.lock().devices.get_mut(&device.id) {
                dev.pending.retain(|(_, cid, _)| *cid != id);
            }
            return util::fail(409, format!("「{}」未及时确认操作", device.name));
        }
        let result = receipt["result"].take();
        if util::b(&result, "error") {
            return util::fail(409, util::s(&result, "error"));
        }
        Ok(result)
    }

    /// Android accepts a queue before Media3 opens its stream. During loading,
    /// older builds expose the playback *intent* as playing. A later heartbeat
    /// must refer to this same queue and occurrence before we silence the source.
    pub(crate) fn confirm_playback(&self, device: &DeviceRef, receipt: &Value, expected: i64) -> ApiResult<()> {
        let confirmed = |s: &Map<String, Value>| {
            s.get("actualPlaying").and_then(Value::as_bool).unwrap_or_else(||
                s.get("playing") == Some(&Value::Bool(true)) && s.get("loading") != Some(&Value::Bool(true))
            )
        };
        if util::i(&receipt["nowPlaying"], "id", 0) != expected || expected == 0 {
            return util::fail(409, "目标设备未接收当前曲目，原设备未暂停");
        }
        if confirmed(util::as_map(receipt)) {
            return Ok(());
        }
        let revision = receipt.get("revision").or_else(|| receipt.get("queueRevision"));
        let index = receipt.get("rawIndex").and_then(Value::as_i64);
        let deadline = mono() + 12.0;
        let mut inner = self.inner.lock();
        loop {
            let dev = inner.devices.get(&device.id).filter(|d| d.online())
                .ok_or_else(|| ApiError::new(409, "目标设备已离线，原设备未暂停"))?;
            let state = &dev.state;
            let latest = state.get("revision").or_else(|| state.get("queueRevision"));
            if revision.is_some() && latest == revision {
                if index.is_some_and(|i| i != dev.raw_index()) || state.get("nowPlaying").map(|t| util::i(t, "id", 0)) != Some(expected) {
                    return util::fail(409, "目标设备已切换曲目，原设备未暂停");
                }
                if let Some(error) = state.get("error").and_then(Value::as_str).filter(|e| !e.is_empty()) {
                    return util::fail(409, format!("{error}，原设备未暂停"));
                }
                if confirmed(state) {
                    return Ok(());
                }
            }
            let remaining = deadline - mono();
            if remaining <= 0.0 {
                return util::fail(409, "目标设备未确认开始播放，原设备未暂停");
            }
            self.state_changed.wait_for(&mut inner, Duration::from_secs_f64(remaining));
        }
    }

    // ------------------------------------------------------------------ Android OTA

    pub fn latest_release_manifest(&self) -> Option<Value> {
        let text = std::fs::read_to_string(self.releases.join("latest.json")).ok()?;
        let mut data: Value = serde_json::from_str(&text).ok()?;
        if data.is_object() && util::b(&data, "versionCode") && util::b(&data, "sha256") {
            if util::i(&data, "size", 0) <= 0 {
                let ver = util::s(&data, "versionCode");
                let digest = util::s(&data, "sha256").trim().to_lowercase();
                if ver.chars().all(|c| c.is_ascii_digit()) && SHA256_RE.is_match(&digest) {
                    let cand = self.releases.join(format!("tidal-{ver}-{}.apk", &digest[..16]));
                    if let Ok(m) = std::fs::metadata(&cand) {
                        data["size"] = json!(m.len());
                    }
                }
            }
            Some(data)
        } else {
            None
        }
    }

    pub fn resolve_apk_file(&self, version: &str, sha256: &str) -> Option<PathBuf> {
        let meta = self.latest_release_manifest()?;
        let ver = if version.is_empty() { util::s(&meta, "versionCode") } else { version.to_string() };
        let ver = ver.trim().to_string();
        let digest = if sha256.is_empty() { util::s(&meta, "sha256") } else { sha256.to_string() };
        let digest = digest.trim().to_lowercase();
        if ver.is_empty() || !ver.chars().all(|c| c.is_ascii_digit()) || !SHA256_RE.is_match(&digest) {
            return None;
        }
        let cand = self.releases.join(format!("tidal-{}-{}.apk", ver, &digest[..16]));
        cand.is_file().then_some(cand)
    }

    pub fn summary(&self) -> Value {
        let (online, total) = {
            let inner = self.inner.lock();
            (inner.devices.values().filter(|d| d.online()).count(), inner.devices.len())
        };
        let ota = self.latest_release_manifest();
        json!({
            "enabled": true,
            "onlineDevices": online,
            "trackedDevices": total,
            "releasesDir": self.releases.to_string_lossy(),
            "androidOta": ota.map(|o| json!({
                "versionCode": o.get("versionCode"),
                "versionName": o.get("versionName"),
                "size": o.get("size"),
                "notes": o.get("notes").cloned().unwrap_or(json!("")),
            })),
        })
    }

    /// Ids of devices currently online (used by the admin overview).
    pub fn online_device_count(&self) -> usize {
        self.inner.lock().devices.values().filter(|d| d.online()).count()
    }
}

fn resolve_releases_dir(data_dir: &Path, explicit: &str) -> PathBuf {
    let env = std::env::var("LISTENING_ROOM_RELEASES_DIR").unwrap_or_default();
    let candidates = [
        explicit.to_string(),
        env,
        data_dir.join("releases").to_string_lossy().into_owned(),
        "/var/lib/tidal-relay/releases".to_string(),
    ];
    let mut first_readable = None;
    for c in candidates.iter().map(|c| c.trim()).filter(|c| !c.is_empty()) {
        let p = PathBuf::from(c);
        if p.is_dir() && std::fs::read_dir(&p).is_ok() {
            if p.join("latest.json").is_file() {
                return p;
            }
            if first_readable.is_none() {
                first_readable = Some(p);
            }
        }
    }
    if let Some(p) = first_readable {
        return p;
    }
    let fallback = data_dir.join("releases");
    let _ = std::fs::create_dir_all(&fallback);
    fallback
}

fn now_playing_summary(st: &Map<String, Value>) -> Value {
    let pick = |m: &Map<String, Value>| {
        let mut out = Map::new();
        for k in ["title", "artist", "album", "cover", "kind"] {
            if let Some(Value::String(s)) = m.get(k) {
                out.insert(k.into(), json!(util::clip(s, 300)));
            }
        }
        for k in ["id", "cloudId"] {
            if let Some(v) = m.get(k).filter(|v| v.is_i64() || v.is_string()) {
                out.insert(k.into(), v.clone());
            }
        }
        out.insert("playing".into(), json!(st.get("playing") == Some(&Value::Bool(true))));
        Value::Object(out)
    };
    if let Some(Value::Object(np)) = st.get("nowPlaying") {
        if np.get("title").map(util::truthy).unwrap_or(false) {
            return pick(np);
        }
    }
    if let (Some(Value::Array(q)), Some(Value::Number(idx))) = (st.get("queue"), st.get("index")) {
        if let Some(idx) = idx.as_i64() {
            if idx >= 0 && (idx as usize) < q.len() {
                if let Value::Object(tr) = &q[idx as usize] {
                    return pick(tr);
                }
            }
        }
    }
    Value::Null
}

/// The device leaves the queue out while it is unchanged; keep the last one it sent,
/// or ask for it again when there is none.
fn merge_unchanged_queue(dev: &RelayDevice, mut state: Map<String, Value>, reply: &mut Map<String, Value>) -> Map<String, Value> {
    if !state.get("queueUnchanged").map(util::truthy).unwrap_or(false) {
        return state;
    }
    // Never relabel an older window with a new queue revision after a lost
    // response, reconnect or server-side eviction.
    let compatible = ["revision", "queueRevision", "queueOffset", "queueTotal", "rawIndex"].iter().all(|&k| {
        !matches!((state.get(k), dev.state.get(k)), (Some(a), Some(b)) if a != b)
    });
    let queue = match dev.state.get("queue").filter(|_| compatible) {
        Some(Value::Array(q)) => q.clone(),
        _ => {
            reply.insert("queue_needed".into(), json!(true));
            return state;
        }
    };
    let qlen = queue.len();
    state.insert("queue".into(), Value::Array(queue));
    state.insert("queueOffset".into(), dev.state.get("queueOffset").cloned().unwrap_or(json!(0)));
    if !state.contains_key("queueTotal") {
        state.insert("queueTotal".into(), dev.state.get("queueTotal").cloned().unwrap_or(json!(qlen)));
    }
    state.remove("queueUnchanged");
    state
}

/// Store a cover the device uploaded and link it from its current local track. Asks for the
/// cover with `artwork_needed` whenever the current track changes.
fn sync_artwork(
    dev: &mut RelayDevice,
    artworks: &mut HashMap<String, (String, Vec<u8>)>,
    message: &Value,
    mut state: Map<String, Value>,
    reply: &mut Map<String, Value>,
) -> Map<String, Value> {
    let key = match message.get("artwork_key").and_then(Value::as_str) {
        Some(k) if ARTWORK_KEY_RE.is_match(k) => k.to_string(),
        _ => return state,
    };
    if let Some(upload @ Value::Object(_)) = message.get("artwork") {
        if upload.get("key").and_then(Value::as_str) == Some(key.as_str()) {
            let data = decode_jpeg(upload.get("jpeg"));
            if let Some((_, Some(old))) = dev.artwork.take() {
                artworks.remove(&old);
            }
            match data {
                Some(d) => {
                    let token = util::token_urlsafe(18);
                    artworks.insert(token.clone(), (dev.username.clone(), d));
                    dev.artwork = Some((key.clone(), Some(token)));
                }
                None => dev.artwork = Some((key.clone(), None)),
            }
        }
    }
    match &dev.artwork {
        Some((k, _)) if *k == key => {}
        _ => {
            reply.insert("artwork_needed".into(), json!(key));
            return state;
        }
    }
    let token = match &dev.artwork {
        Some((_, Some(t))) => t.clone(),
        _ => return state,
    };
    let cover_url = format!("/artwork/r/{token}.jpg");
    if let (Some(Value::Array(queue)), Some(Value::Number(n))) = (state.get("queue"), state.get("index")) {
        if let Some(index) = n.as_i64().filter(|_| n.is_i64() || n.is_u64()) {
            if index >= 0 && (index as usize) < queue.len() {
                if let Value::Object(item) = &queue[index as usize] {
                    if !is_web_url(item.get("cover")) {
                        let mut queue = queue.clone();
                        let mut item = item.clone();
                        item.insert("cover".into(), json!(cover_url));
                        queue[index as usize] = Value::Object(item);
                        state.insert("queue".into(), Value::Array(queue));
                    }
                }
            }
        }
    }
    if let Some(Value::Object(np)) = state.get("nowPlaying") {
        if !is_web_url(np.get("cover")) {
            let mut np = np.clone();
            np.insert("cover".into(), json!(cover_url));
            state.insert("nowPlaying".into(), Value::Object(np));
        }
    }
    state
}

/// Control receipts carry the device's own /api/artwork/<id> for local covers, which only the
/// phone can serve; point them at the relay thumbnail instead.
fn stamp_receipt_cover(dev: &RelayDevice, mut result: Value) -> Value {
    let (key, token) = match &dev.artwork {
        Some((k, Some(t))) => (k.clone(), t.clone()),
        _ => return result,
    };
    let Some(Value::Object(payload)) = result.get("payload") else { return result };
    let Some(Value::Object(np)) = payload.get("nowPlaying") else { return result };
    if is_web_url(np.get("cover")) {
        return result;
    }
    let np_id = np.get("id").map(util::py_str).unwrap_or_default();
    if np_id != key.split(':').next().unwrap_or("") {
        return result;
    }
    let mut np = np.clone();
    np.insert("cover".into(), json!(format!("/artwork/r/{token}.jpg")));
    let mut payload = payload.clone();
    payload.insert("nowPlaying".into(), Value::Object(np));
    result["payload"] = Value::Object(payload);
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rev_comparison_ignores_prefix() {
        assert!(!library_rev_differs(Some("v3:42"), &json!("v2:42")));
        assert!(library_rev_differs(Some("v3:41"), &json!("v2:42")));
        assert!(library_rev_differs(None, &json!("v2:1")));
        assert!(!library_rev_differs(None, &json!("")));
    }

    #[test]
    fn ordered_playlist_clears_active_device_shuffle_once() {
        let dir = std::env::temp_dir().join(format!("lr-relay-{}", util::token_hex(4)));
        std::fs::create_dir_all(&dir).unwrap();
        let auth = Arc::new(Auth::open(&dir.join("accounts.db")).unwrap());
        let hub = RelayHub::new(auth, &dir, "").unwrap();
        let dref = DeviceRef {
            id: "dev_m7".into(),
            name: "Shanling M7".into(),
            platform: "android".into(),
            username: "wcs".into(),
        };
        {
            let mut inner = hub.inner.lock();
            let dev = RelayHub::get_or_create(&mut inner, &dref.id, &dref.name, &dref.platform, &dref.username);
            dev.last_seen = Some(mono());
            dev.state.insert("shuffle".into(), json!(true));
        }

        // First ordered play-list prepends a single synchronous `shuffle` toggle before `play-list`.
        let cmd = json!({"op": "library", "action": "play-list", "tracks": [{"id": -1}, {"id": -2}], "shuffle": false, "index": 0});
        hub.control(&dref, &cmd).unwrap();
        // A rapid second ordered play-list must NOT queue another toggle.
        hub.control(&dref, &cmd).unwrap();

        let p1 = hub.poll(&dref, &json!({"wait": false})).unwrap();
        assert_eq!(p1["command"]["op"], json!("shuffle"));
        let sh_id = p1["id"].as_str().unwrap().to_string();
        assert!(sh_id.starts_with("sh_"));

        // Even while `sh_*` is inflight and a stale heartbeat reports shuffle=true, do not toggle again.
        let _ = hub.poll(&dref, &json!({"wait": false, "state": {"shuffle": true}})).unwrap();
        {
            let inner = hub.inner.lock();
            let dev = &inner.devices["dev_m7"];
            assert!(dev.inflight.contains_key(&sh_id));
        }
        hub.control(&dref, &cmd).unwrap();
        {
            let inner = hub.inner.lock();
            let dev = &inner.devices["dev_m7"];
            assert!(!dev.pending.iter().any(|(_, _, c)| util::s(c, "op") == "shuffle"));
        }

        // Explicit shuffle: true should never prepend a shuffle-off toggle.
        {
            let mut inner = hub.inner.lock();
            let dev = inner.devices.get_mut("dev_m7").unwrap();
            dev.pending.clear();
            dev.inflight.clear();
            dev.state.insert("shuffle".into(), json!(true));
        }
        let shuf_cmd = json!({"op": "library", "action": "play-list", "tracks": [{"id": -1}, {"id": -2}], "shuffle": true, "index": 0});
        hub.control(&dref, &shuf_cmd).unwrap();
        let p_shuf = hub.poll(&dref, &json!({"wait": false})).unwrap();
        assert_eq!(p_shuf["command"]["action"], json!("play-list"));
        let _ = std::fs::remove_dir_all(&dir);
    }
}
