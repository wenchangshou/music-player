//! Bridge that makes this server appear as an online device on another relay (port of
//! `central_bridge.py`): long-poll for commands, report receipts, push the library mirror and
//! upload now-playing covers.

use crate::engine::{Engine, DEFAULT_SESSION_KEY};
use crate::sources::resize_cover_jpeg;
use crate::util::{self, ApiError, ApiResult};
use base64::Engine as _;
use parking_lot::Mutex;
use reqwest::blocking::Client;
use serde_json::{json, Value};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Weak};
use std::time::{Duration, Instant};

pub const DEFAULT_RELAY_ORIGIN: &str = "https://music.5ifly.art";

pub struct Central {
    engine: Weak<Engine>,
    client: Client,
    device_uid: String,
    stop: Mutex<Arc<AtomicBool>>,
    status_text: Mutex<String>,
    connected: AtomicBool,
    syncing: AtomicBool,
    next_sync_at: Mutex<Option<Instant>>,
}

enum PostErr {
    Auth(String),
    Other(String),
}

impl Central {
    pub fn new(engine: Weak<Engine>) -> Arc<Self> {
        let eng = engine.upgrade().expect("engine alive");
        let uid = { let u = eng.store.get_kv("central_device_uid", ""); if u.is_empty() { format!("web-srv-{}", util::token_hex(8)) } else { u } };
        eng.store.set_kv("central_device_uid", &uid);
        let me = Arc::new(Self {
            engine,
            client: Client::builder().no_proxy().user_agent("ListeningRoomWebBridge/2.0").connect_timeout(Duration::from_secs(10)).build().expect("client"),
            device_uid: uid,
            stop: Mutex::new(Arc::new(AtomicBool::new(false))),
            status_text: Mutex::new("未连接".into()),
            connected: AtomicBool::new(false),
            syncing: AtomicBool::new(false),
            next_sync_at: Mutex::new(None),
        });
        let cfg = me.config();
        if util::b(&cfg, "enabled") && util::b(&cfg, "id") && util::b(&cfg, "key") {
            me.start_worker();
        }
        me
    }

    fn config(&self) -> Value {
        self.engine.upgrade().map(|e| e.store.get_kv_json("central_relay_config")).filter(|v| v.is_object()).unwrap_or(json!({}))
    }

    fn save_config(&self, cfg: &Value) {
        if let Some(e) = self.engine.upgrade() {
            e.store.set_kv("central_relay_config", &util::to_json(cfg));
        }
    }

    pub fn status(&self) -> Value {
        let cfg = self.config();
        json!({
            "enabled": util::b(&cfg, "enabled"), "connected": self.connected.load(Ordering::SeqCst),
            "statusText": *self.status_text.lock(), "origin": util::or(util::s(&cfg, "origin"), DEFAULT_RELAY_ORIGIN),
            "username": util::s(&cfg, "username"), "deviceName": util::or(util::s(&cfg, "name"), "流媒体无损服务器"), "deviceId": util::s(&cfg, "id"),
        })
    }

    pub fn login(self: &Arc<Self>, username: &str, password: &str, device_name: &str, origin: &str) -> ApiResult<Value> {
        let mut o = util::or(origin.trim().trim_end_matches('/').to_string(), DEFAULT_RELAY_ORIGIN);
        if !(o.starts_with("https://") || o.starts_with("http://127.0.0.1") || o.starts_with("http://localhost")) {
            o = format!("https://{}", o.strip_prefix("http://").unwrap_or(&o));
        }
        let uname = username.trim();
        let dname = util::clip(util::or(device_name.trim().to_string(), "家庭无损音乐服务器").as_str(), 64);
        if uname.is_empty() || password.is_empty() {
            return util::fail(400, "请输入 music.5ifly.art 的账号用户名与密码");
        }
        let resp = self
            .client
            .post(format!("{o}/account/login"))
            .json(&json!({"username": uname, "password": password, "platform": "desktop", "name": dname, "device_uid": self.device_uid}))
            .timeout(Duration::from_secs(30))
            .send()?;
        let status = resp.status().as_u16();
        let data: Value = resp.json().unwrap_or(json!({}));
        if status != 200 || !util::b(&data, "key") || !util::b(&data, "id") {
            let m = util::or(util::or(util::s(&data, "error"), &util::s(&data, "message")), &format!("HTTP {status}"));
            return Err(ApiError::new(502, format!("登录 {o} 失败：{m}")));
        }
        self.stop_worker();
        self.save_config(&json!({
            "enabled": true, "origin": o, "username": util::or(util::s(&data, "username"), uname), "name": dname, "id": data["id"], "key": data["key"],
        }));
        self.start_worker();
        Ok(self.status())
    }

    pub fn disconnect(&self) -> Value {
        let cfg = self.config();
        self.stop_worker();
        if util::b(&cfg, "origin") && util::b(&cfg, "key") {
            let _ = self
                .client
                .post(format!("{}/account/logout", util::s(&cfg, "origin")))
                .bearer_auth(util::s(&cfg, "key"))
                .json(&json!({}))
                .timeout(Duration::from_secs(15))
                .send();
        }
        self.save_config(&json!({
            "enabled": false, "origin": util::or(util::s(&cfg, "origin"), DEFAULT_RELAY_ORIGIN), "username": util::s(&cfg, "username"),
            "name": util::or(util::s(&cfg, "name"), "家庭无损音乐服务器"),
        }));
        self.connected.store(false, Ordering::SeqCst);
        *self.status_text.lock() = "已断开".into();
        self.status()
    }

    fn stop_worker(&self) {
        self.stop.lock().store(true, Ordering::SeqCst);
    }

    fn start_worker(self: &Arc<Self>) {
        self.stop_worker();
        let flag = Arc::new(AtomicBool::new(false));
        *self.stop.lock() = flag.clone();
        *self.status_text.lock() = "正在连接…".into();
        let me = self.clone();
        std::thread::Builder::new().name("central-relay-bridge".into()).spawn(move || me.poll_loop(flag)).ok();
    }

    fn post(&self, cfg: &Value, path: &str, payload: &Value, gzip: bool, timeout: u64) -> Result<Value, PostErr> {
        let raw = serde_json::to_vec(payload).unwrap_or_default();
        let mut rb = self
            .client
            .post(format!("{}{path}", util::s(cfg, "origin")))
            .bearer_auth(util::s(cfg, "key"))
            .header("X-Device-ID", util::s(cfg, "id"))
            .header("Content-Type", "application/json")
            .timeout(Duration::from_secs(timeout));
        rb = if gzip { rb.header("Content-Encoding", "gzip").body(util::gzip_bytes(&raw)) } else { rb.body(raw) };
        let resp = rb.send().map_err(|e| PostErr::Other(e.to_string()))?;
        match resp.status().as_u16() {
            401 => Err(PostErr::Auth("账号会话已失效，请重新登录 music.5ifly.art".into())),
            200 => Ok(resp.json().unwrap_or(json!({}))),
            s => {
                let j: Value = resp.json().unwrap_or(json!({}));
                Err(PostErr::Other(util::or(util::s(&j, "error"), &format!("HTTP {s}"))))
            }
        }
    }

    pub(crate) fn relay_jpeg(eng: &Engine, tid: i64) -> Option<Vec<u8>> {
        if tid >= 0 {
            return None;
        }
        let mut j = eng.store.fetch_artwork_by_track(tid)?;
        if j.len() > 96 * 1024 {
            j = resize_cover_jpeg(&j, 480).unwrap_or(j);
        }
        (j.len() <= 96 * 1024 && j.starts_with(&[0xff, 0xd8, 0xff])).then_some(j)
    }

    fn trigger_library_sync(self: &Arc<Self>, cfg: &Value) {
        if let Some(t) = *self.next_sync_at.lock() {
            if Instant::now() < t {
                return;
            }
        }
        if self.syncing.swap(true, Ordering::SeqCst) {
            return;
        }
        let me = self.clone();
        let cfg = cfg.clone();
        std::thread::Builder::new()
            .name("central-lib-sync".into())
            .spawn(move || {
                if let Some(eng) = me.engine.upgrade() {
                    if let Some(entry) = eng.store.mirror_entry() {
                        let mut pl = serde_json::Map::new();
                        for (k, v) in &entry.playlists {
                            pl.insert(k.clone(), json!(v));
                        }
                        let body = json!({
                            "revision": format!("v2:{}", entry.rev),
                            "tracks": entry.tracks.iter().map(|t| t.to_norm_json()).collect::<Vec<_>>(),
                            "playlists": pl,
                        });
                        if me.post(&cfg, "/device/library-sync", &body, true, 75).is_err() {
                            *me.next_sync_at.lock() = Some(Instant::now() + Duration::from_secs(20));
                        }
                    }
                }
                me.syncing.store(false, Ordering::SeqCst);
            })
            .ok();
    }

    fn build_relay_state(&self, eng: &Engine) -> Value {
        let mut st = eng.build_state(false, DEFAULT_SESSION_KEY, "");
        st["webPlayer"] = json!(false);
        st["deviceName"] = json!(util::or(util::s(&self.config(), "name"), "家庭无损音乐服务器"));
        st["version"] = json!("web-2.0");
        st["fullMode"] = json!(true);
        st["features"] = json!(["downloads", "library"]);
        st["filesRevision"] = json!(format!("{}.{}", eng.store.files_revision.load(Ordering::SeqCst), eng.downloads.revision()));
        st["downloadsActive"] = json!(eng.downloads.has_active());
        st["downloadsRevision"] = json!(eng.downloads.revision().to_string());
        st
    }

    fn execute(&self, eng: &Arc<Engine>, cmd: &Value) -> Value {
        let op = util::s(cmd, "op");
        let r: ApiResult<Value> = match op.as_str() {
            "artwork" => Ok(match Self::relay_jpeg(eng, util::i(cmd, "id", 0)) {
                Some(j) => json!({"jpeg": base64::engine::general_purpose::STANDARD.encode(j)}),
                None => json!({"none": true}),
            }),
            "status" => Ok(self.build_relay_state(eng)),
            "tracks" => eng.handle_control(
                &json!({"op": "library", "action": "play-list", "tracks": cmd.get("tracks").cloned().unwrap_or(json!([])), "index": cmd.get("index").cloned().unwrap_or(json!(0)), "shuffle": cmd.get("shuffle").cloned().unwrap_or(json!(false))}),
                DEFAULT_SESSION_KEY,
                "",
                true,
                None,
            ),
            "search" => eng.handle_control(&json!({"op": "library", "action": "tidal-search", "query": util::st(cmd, "query")}), DEFAULT_SESSION_KEY, "", true, None),
            _ => eng.handle_control(cmd, DEFAULT_SESSION_KEY, "", true, None).map(|mut p| {
                if p.get("webPlayer") == Some(&json!(true)) {
                    p["webPlayer"] = json!(false);
                }
                p
            }),
        };
        r.unwrap_or_else(|e| json!({"error": e.message}))
    }

    fn poll_loop(self: Arc<Self>, stop: Arc<AtomicBool>) {
        let mut failures = 0u32;
        let mut pending_art: Option<Value> = None;
        while !stop.load(Ordering::SeqCst) {
            let Some(eng) = self.engine.upgrade() else { return };
            let mut cfg = self.config();
            if !util::b(&cfg, "enabled") || !util::b(&cfg, "id") || !util::b(&cfg, "key") {
                self.connected.store(false, Ordering::SeqCst);
                *self.status_text.lock() = "未连接".into();
                return;
            }
            let mut held = false;
            let state = self.build_relay_state(&eng);
            let mut body = json!({"state": state, "wait": true});
            if let Some(e) = eng.store.mirror_entry() {
                body["library_rev"] = json!(format!("v2:{}", e.rev));
            }
            let now_id = state.get("nowPlaying").map(|n| util::i(n, "id", 0)).unwrap_or(0);
            let art_key = if now_id < 0 { format!("{now_id}:1") } else { String::new() };
            if !art_key.is_empty() {
                body["artwork_key"] = json!(art_key);
                if let Some(p) = pending_art.as_ref().filter(|p| util::s(p, "key") == art_key) {
                    body["artwork"] = p.clone();
                }
            }
            match self.post(&cfg, "/device/poll", &body, false, 22) {
                Ok(reply) => {
                    held = util::b(&reply, "wait");
                    pending_art = None;
                    failures = 0;
                    self.connected.store(true, Ordering::SeqCst);
                    *self.status_text.lock() = format!("已上线 ({})", util::s(&cfg, "origin"));
                    if util::b(&reply, "library_sync_needed") {
                        self.trigger_library_sync(&cfg);
                    }
                    if !art_key.is_empty() && util::s(&reply, "artwork_needed") == art_key {
                        pending_art = Some(match Self::relay_jpeg(&eng, now_id) {
                            Some(j) => json!({"key": art_key, "jpeg": base64::engine::general_purpose::STANDARD.encode(j)}),
                            None => json!({"key": art_key, "none": true}),
                        });
                    }
                    if let (Some(cmd @ Value::Object(_)), Some(Value::String(cid))) = (reply.get("command"), reply.get("id")) {
                        let (me, eng2, cmd, cid, c2) = (self.clone(), eng.clone(), cmd.clone(), cid.clone(), cfg.clone());
                        std::thread::spawn(move || {
                            let payload = me.execute(&eng2, &cmd);
                            let _ = me.post(&c2, "/device/receipt", &json!({"id": cid, "payload": payload}), false, 23);
                        });
                        continue;
                    }
                }
                Err(PostErr::Auth(m)) => {
                    self.connected.store(false, Ordering::SeqCst);
                    *self.status_text.lock() = m;
                    cfg["enabled"] = json!(false);
                    self.save_config(&cfg);
                    return;
                }
                Err(PostErr::Other(m)) => {
                    failures += 1;
                    self.connected.store(false, Ordering::SeqCst);
                    *self.status_text.lock() = format!("重连中 · {}", util::clip(&m, 60));
                }
            }
            drop(eng);
            let connected = self.connected.load(Ordering::SeqCst);
            if held && connected {
                continue;
            }
            let delay = if connected { 1.5 } else { (2.0 * 1.5f64.powi(failures.min(6) as i32)).min(30.0) };
            let until = Instant::now() + Duration::from_secs_f64(delay);
            while Instant::now() < until && !stop.load(Ordering::SeqCst) {
                std::thread::sleep(Duration::from_millis(200));
            }
        }
    }
}
