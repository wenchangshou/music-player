use std::sync::{
    atomic::{AtomicBool, Ordering},
    mpsc, Arc, Mutex,
};
use std::thread;
use std::time::{Duration, Instant};

use eframe::egui;
use reqwest::blocking::Client;
use serde_json::{json, Value};

use crate::api::TidalApi;
use crate::playback::{Playback, Repeat};
use crate::types::TrackItem;

pub struct Command {
    pub body: Value,
    pub reply: mpsc::SyncSender<Value>,
    pub deadline: Instant,
}

fn prepare_deadline(response: &Value) -> Instant {
    let budget = response["remainingMs"].as_u64().unwrap_or(12_000).min(12_000);
    // Leave room for UI dispatch and the receipt's return trip.
    Instant::now() + Duration::from_millis(budget.saturating_sub(750))
}

pub fn account_origin() -> Option<String> {
    let value = std::env::var("TIDAL_ACCOUNT_ORIGIN").ok()?;
    let url = reqwest::Url::parse(&value).ok()?;
    (url.scheme() == "https" && url.host().is_some()
        && url.username().is_empty() && url.password().is_none()
        && url.path() == "/" && url.query().is_none() && url.fragment().is_none())
        .then(|| url.origin().ascii_serialization())
}

pub struct Relay {
    stop: Arc<AtomicBool>,
    state: Arc<Mutex<Value>>,
    commands: mpsc::Receiver<Command>,
}

impl Relay {
    pub fn configured(api: TidalApi, ctx: egui::Context, initial: Value) -> Option<Self> {
        let (origin, id, key) = connection_settings()?;
        Self::start(api, ctx, initial, origin, id, key)
    }

    pub fn account(
        api: TidalApi,
        ctx: egui::Context,
        initial: Value,
        account: &PlayerAccount,
    ) -> Option<Self> {
        Self::start(
            api,
            ctx,
            initial,
            account.origin()?,
            account.id.clone(),
            account.key.clone(),
        )
    }

    fn start(
        api: TidalApi,
        ctx: egui::Context,
        initial: Value,
        origin: String,
        id: String,
        key: String,
    ) -> Option<Self> {
        let origin = reqwest::Url::parse(&origin).ok()?;
        if origin.scheme() != "https"
            || origin.host().is_none()
            || !origin.username().is_empty()
            || origin.password().is_some()
            || origin.path() != "/"
            || origin.query().is_some()
            || origin.fragment().is_some()
            || !url_safe(&id, 1, 64)
            || !url_safe(&key, 32, 128)
        {
            eprintln!("TIDAL relay: invalid HTTPS URL or device configuration");
            return None;
        }

        let endpoint = origin.join("/device/poll").ok()?;
        let client = Client::builder()
            .timeout(Duration::from_secs(15))
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .ok()?;
        let state = Arc::new(Mutex::new(initial));
        let latest = Arc::clone(&state);
        let (send, commands) = mpsc::sync_channel(1);
        let stop = Arc::new(AtomicBool::new(false));
        let running = Arc::clone(&stop);
        thread::spawn(move || {
            let mut receipt: Option<Value> = None;
            let mut last_refresh: Option<Instant> = None;
            let mut last_hires_refresh: Option<Instant> = None;
            while !running.load(Ordering::Relaxed) {
                let state = latest.lock().expect("relay state lock").clone();
                let auth = api.auth();
                let session = match (auth.token, auth.user_id, auth.country_code, auth.expires_at) {
                    (Some(token), Some(user), Some(country), Some(expires)) => {
                        let hires = api.cached_hires_session(&user);
                        if hires.as_ref().is_none_or(|(_, expiry)| *expiry - chrono::Utc::now().timestamp() <= 120)
                            && last_hires_refresh.is_none_or(|last| last.elapsed() >= Duration::from_secs(60))
                        {
                            last_hires_refresh = Some(Instant::now());
                            let refresh_api = api.clone();
                            thread::spawn(move || { let _ = refresh_api.hires_token(false); });
                        }
                        let mut session = json!({
                            "token": token, "user_id": user, "country_code": country, "expires_at": expires,
                        });
                        if let Some((token, expiry)) = hires {
                            session["hires_token"] = json!(token);
                            session["hires_expires_at"] = json!(expiry);
                        }
                        session
                    }
                    _ => Value::Null,
                };
                // `wait` asks the relay to hold the poll until a command arrives (long polling).
                let mut message = json!({"state": state, "desktop_session": session, "wait": true});
                if let Some(value) = &receipt {
                    message["result"] = value.clone();
                }
                let result = client
                    .post(endpoint.clone())
                    .bearer_auth(&key)
                    .header("X-Device-ID", &id)
                    .json(&message)
                    .send()
                    .and_then(reqwest::blocking::Response::error_for_status)
                    .and_then(|response| response.json::<Value>());
                let mut pause = Duration::from_millis(1500);
                match result {
                    Ok(response) => {
                        receipt = None;
                        // A relay that held the request can be polled again right away.
                        if response["wait"] == true {
                            pause = Duration::ZERO;
                        }
                        if api.is_authenticated()
                            && api
                                .token_remaining()
                                .is_some_and(|remaining| remaining <= 120)
                            && last_refresh
                                .is_none_or(|last| last.elapsed() >= Duration::from_secs(60))
                        {
                            last_refresh = Some(Instant::now());
                            let refresh_api = api.clone();
                            thread::spawn(move || {
                                let _ = refresh_api.refresh_token();
                            });
                        }
                        if let (Some(id), Some(body)) =
                            (response["id"].as_str(), response.get("command"))
                        {
                            let payload = if body["op"] == "search" {
                                search(&api, body)
                            } else if body["op"] == "tidal" {
                                forward(&api, body)
                            } else {
                                let preparation_limit = (body["transfer"] == true).then(|| prepare_deadline(&response));
                                let body = match prepare(&api, body.clone()) {
                                    Ok(body) => body,
                                    Err(error) => {
                                        receipt =
                                            Some(json!({"id": id, "payload": {"error": error}}));
                                        continue;
                                    }
                                };
                                let (reply, outcome) = mpsc::sync_channel(1);
                                let ui_limit = Instant::now() + Duration::from_secs(5);
                                let deadline = preparation_limit.map_or(ui_limit, |limit| limit.min(ui_limit));
                                if Instant::now() >= deadline {
                                    receipt = Some(json!({"id":id,"payload":{"error":"转移请求已超时，请重试"}}));
                                    continue;
                                }
                                if send.send(Command { body, reply, deadline }).is_err() {
                                    break;
                                }
                                ctx.request_repaint();
                                outcome
                                    .recv_timeout(deadline.saturating_duration_since(Instant::now()))
                                    .unwrap_or_else(|_| json!({"error": "桌面播放器未响应"}))
                            };
                            receipt = Some(json!({"id": id, "payload": payload}));
                            continue;
                        }
                    }
                    Err(_) => thread::sleep(Duration::from_secs(3)),
                }
                thread::sleep(pause);
            }
        });
        Some(Self {
            stop,
            state,
            commands,
        })
    }

    pub fn publish(&self, state: Value) {
        *self.state.lock().expect("relay state lock") = state;
    }

    pub fn recv(&self) -> Option<Command> {
        self.commands.try_recv().ok()
    }
}

impl Drop for Relay {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
    }
}

#[derive(serde::Serialize, serde::Deserialize)]
pub struct PlayerAccount {
    pub username: String,
    #[serde(default)]
    origin: Option<String>,
    id: String,
    key: String,
}

impl PlayerAccount {
    /// Account session for remote control of this account's other devices.
    pub fn remote(&self) -> Option<crate::remote::Remote> {
        crate::remote::Remote::new(self.origin()?, self.key.clone())
    }

    pub fn origin(&self) -> Option<String> {
        let configured = account_origin()?;
        if self.origin.as_ref().is_some_and(|saved| saved != &configured) {
            return None;
        }
        Some(configured)
    }

    fn path() -> Result<std::path::PathBuf, String> {
        Ok(
            std::path::PathBuf::from(std::env::var_os("HOME").ok_or("找不到用户目录")?)
                .join(".config/tidal-relay/player-account.json"),
        )
    }

    pub fn load() -> Option<Self> {
        serde_json::from_slice(&std::fs::read(Self::path().ok()?).ok()?).ok()
    }

    fn client() -> Result<Client, String> {
        Client::builder()
            .timeout(Duration::from_secs(10))
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .map_err(|e| e.to_string())
    }

    pub fn login(username: String, password: String) -> Result<Self, String> {
        use std::io::Write;
        use std::os::unix::fs::OpenOptionsExt;
        let path = Self::path()?;
        let origin = account_origin().ok_or("请先配置 TIDAL_ACCOUNT_ORIGIN")?;
        let response = Self::client()?.post(format!("{origin}/account/login"))
            .json(&json!({"username":username,"password":password,"platform":"desktop","name":"Linux 桌面播放器"}))
            .send().map_err(|e| e.to_string())?;
        let success = response.status().is_success();
        let body: Value = response.json().map_err(|e| e.to_string())?;
        if !success {
            return Err(body["error"]
                .as_str()
                .unwrap_or("播放器账号登录失败")
                .to_owned());
        }
        let mut account: Self = serde_json::from_value(body).map_err(|e| e.to_string())?;
        account.origin = Some(origin);
        let save = || -> Result<(), String> {
            std::fs::create_dir_all(path.parent().ok_or("找不到配置目录")?)
                .map_err(|e| e.to_string())?;
            let temporary = path.with_extension(format!("{}.tmp", std::process::id()));
            let result = (|| -> Result<(), String> {
                let mut file = std::fs::OpenOptions::new()
                    .write(true)
                    .create_new(true)
                    .mode(0o600)
                    .open(&temporary)
                    .map_err(|e| e.to_string())?;
                file.write_all(&serde_json::to_vec(&account).map_err(|e| e.to_string())?)
                    .map_err(|e| e.to_string())?;
                std::fs::rename(&temporary, &path).map_err(|e| e.to_string())
            })();
            if result.is_err() {
                let _ = std::fs::remove_file(temporary);
            }
            result
        };
        if let Err(error) = save() {
            let _ = account.revoke();
            return Err(error);
        }
        Ok(account)
    }

    fn revoke(&self) -> Result<(), String> {
        let origin = self.origin().ok_or("请先配置该账号的 TIDAL_ACCOUNT_ORIGIN")?;
        let status = Self::client()?
            .post(format!("{origin}/account/logout"))
            .bearer_auth(&self.key)
            .send()
            .map_err(|e| e.to_string())?
            .status();
        if status.is_success() || status == reqwest::StatusCode::UNAUTHORIZED {
            return Ok(());
        }
        Err(format!("退出登录失败（HTTP {status}）"))
    }

    pub fn logout() -> Result<(), String> {
        if let Some(account) = Self::load() {
            account.revoke()?;
        }
        match std::fs::remove_file(Self::path()?) {
            Ok(()) => Ok(()),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(()),
            Err(error) => Err(error.to_string()),
        }
    }
}

fn connection_settings() -> Option<(String, String, String)> {
    Some((
        std::env::var("TIDAL_RELAY_URL").ok()?,
        std::env::var("TIDAL_RELAY_DEVICE").ok()?,
        std::env::var("TIDAL_RELAY_KEY").ok()?,
    ))
}

fn url_safe(value: &str, min: usize, max: usize) -> bool {
    (min..=max).contains(&value.len())
        && value
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'_')
}

/// Look tracks up a few at a time, so a whole album arrives within the receipt window.
pub fn fetch_tracks(api: &TidalApi, ids: &[u64]) -> Vec<Result<TrackItem, String>> {
    let mut tracks = Vec::with_capacity(ids.len());
    for chunk in ids.chunks(8) {
        std::thread::scope(|scope| {
            let jobs: Vec<_> = chunk.iter().map(|id| scope.spawn(move || api.get_track(*id))).collect();
            tracks.extend(jobs.into_iter().map(|job| job.join().unwrap_or_else(|_| Err("读取曲目失败".into()))));
        });
    }
    tracks
}

pub fn is_tidal_id(id: u64) -> bool {
    (1..(1 << 51)).contains(&id)
}

/// A server transfer can contain several catalogues. Keep the requested occurrence,
/// even if another copy of this song exists earlier in the queue.
fn normalize_tracks(command: &mut Value) -> Result<Vec<u64>, String> {
    let library = command["op"] == "library";
    let transfer = library && command["action"] == "play-list" && command["transfer"] == true;
    if library && command["action"] == "song" {
        command["ids"] = json!([command["id"]]);
    }
    let mode = match command["mode"].as_str().unwrap_or("play") {
        "play" => "play",
        "next" => "next",
        "add" | "end" => "end",
        _ => return Err("无效播放操作".into()),
    };
    let entries = command["ids"].as_array().or_else(|| command["tracks"].as_array()).ok_or("曲目列表无效")?;
    if entries.is_empty() || entries.len() > if transfer { 500 } else { 50 } {
        return Err("此播放器每次最多接收 50 首歌曲".into());
    }
    let requested = command["index"].as_u64().unwrap_or_default() as usize;
    if requested >= entries.len() { return Err("队列项不存在".into()); }
    let mut index = 0;
    let mut ids = Vec::new();
    for (i, entry) in entries.iter().enumerate() {
        let id = entry.as_u64().or_else(|| entry["id"].as_u64())
            .filter(|id| is_tidal_id(*id) && matches!(entry["kind"].as_str(), None | Some("tidal")));
        if i == requested { index = ids.len(); }
        match id {
            Some(id) => ids.push(id),
            None if transfer && i != requested => continue,
            None => return Err("此播放器只能接收 TIDAL 曲目".into()),
        }
    }
    let start = index.saturating_sub(10).min(ids.len().saturating_sub(50));
    let ids = ids.into_iter().skip(start).take(50).collect();
    command["op"] = json!("tracks");
    command["index"] = json!(index - start);
    command["mode"] = json!(mode);
    Ok(ids)
}

fn prepare(api: &TidalApi, mut command: Value) -> Result<Value, String> {
    if command["op"] == "add" {
        let id = command["id"].as_u64().filter(|id| is_tidal_id(*id)).ok_or("曲目编号无效")?;
        command["track"] = serde_json::to_value(api.get_track(id)?).map_err(|e| e.to_string())?;
    }
    if command["op"] == "tracks" || (command["op"] == "library" && matches!(command["action"].as_str(), Some("play-list" | "song"))) {
        let ids = normalize_tracks(&mut command)?;
        let tracks = fetch_tracks(api, &ids).into_iter().collect::<Result<Vec<_>, _>>()?;
        command["tracks"] = serde_json::to_value(tracks).map_err(|e| e.to_string())?;
    }
    Ok(command)
}

/// A TIDAL request from another device of the account, answered with this device's login.
fn forward(api: &TidalApi, command: &Value) -> Value {
    if !lends_tidal() {
        return json!({"error": NOT_LENT});
    }
    if !api.is_authenticated() {
        return json!({"error": "此设备尚未登录 TIDAL"});
    }
    let method = command["method"].as_str().unwrap_or("GET");
    let Some(path) = command["path"].as_str() else { return json!({"error": "请求无效"}) };
    match api.forward(method, path, command["form"].as_str()) {
        Ok(body) => tidal_reply(body, command["accept"] == "gzip"),
        Err(error) => json!({"error": error}),
    }
}

/// A forwarded TIDAL reply. Replies travel through the relay, which accepts device requests of up
/// to 1 MB, so large ones go gzip-compressed and base64-encoded ("gz") to devices that accept it.
pub fn tidal_reply(body: String, gzip: bool) -> Value {
    const LIMIT: usize = 900 * 1024;
    if gzip && body.len() > 64 * 1024 {
        use std::io::Write;
        let mut encoder = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::default());
        if encoder.write_all(body.as_bytes()).is_ok() {
            if let Ok(packed) = encoder.finish() {
                use base64::Engine;
                let text = base64::engine::general_purpose::STANDARD.encode(packed);
                if text.len() <= LIMIT {
                    return json!({"gz": text});
                }
            }
        }
    }
    if body.len() > LIMIT {
        return json!({"error": "TIDAL 返回的内容过多，无法通过远程连接传送"});
    }
    json!({"body": body})
}

/// The body of a reply from [`tidal_reply`].
pub fn tidal_body(reply: &Value) -> Result<String, String> {
    let Some(packed) = reply["gz"].as_str() else {
        return Ok(reply["body"].as_str().unwrap_or_default().to_owned());
    };
    use base64::Engine;
    use std::io::Read;
    let bytes = base64::engine::general_purpose::STANDARD.decode(packed).map_err(|_| "远程回复无法解码".to_owned())?;
    let mut body = String::new();
    flate2::read::GzDecoder::new(bytes.as_slice()).read_to_string(&mut body).map_err(|_| "远程回复无法解压".to_owned())?;
    Ok(body)
}

#[cfg(test)]
mod reply_tests {
    #[test]
    fn large_replies_are_compressed_and_restored() {
        let body = format!("{{\"items\":[{}]}}", vec!["{\"title\":\"Yellow\",\"artist\":\"Coldplay\"}"; 40000].join(","));
        assert!(body.len() > 900 * 1024);
        let packed = super::tidal_reply(body.clone(), true);
        assert!(packed.get("gz").is_some());
        assert_eq!(super::tidal_body(&packed).unwrap(), body);
        assert!(super::tidal_reply(body, false).get("error").is_some());
        let small = super::tidal_reply("{}".into(), true);
        assert_eq!(super::tidal_body(&small).unwrap(), "{}");
    }
}

fn search(api: &TidalApi, command: &Value) -> Value {
    let query = command["query"].as_str().unwrap_or("").trim();
    if query.is_empty() || query.chars().count() > 160 {
        return json!({"error": "请输入 1–160 个字符"});
    }
    match api.search(query, 50) {
        Ok(results) => {
            json!({"tracks": results.tracks.into_iter().flat_map(|list| list.items).map(|item| track(&item)).collect::<Vec<_>>()})
        }
        Err(error) => json!({"error": error}),
    }
}

/// Other devices load only HTTPS covers; NetEase image hosts also serve their covers over HTTPS.
fn shareable_cover(url: String) -> String {
    match url.strip_prefix("http://") {
        Some(rest) if rest.split('/').next().is_some_and(|host| host.ends_with(".music.126.net")) => format!("https://{rest}"),
        _ => url,
    }
}

fn track(item: &TrackItem) -> Value {
    json!({"id": item.id, "title": item.full_title(), "artist": item.artist_names(), "duration": item.duration,
        "album": item.album.as_ref().map(|album| &album.title),
        "cover": item.cover().map(|cover| shareable_cover(crate::types::image_url(cover, 640))),
        "kind": if crate::netease::native_id(item.id).is_some() { "netease" } else { "tidal" },
        "source": if crate::netease::native_id(item.id).is_some() { "网易云" } else { "TIDAL" }})
}

fn stream_resolution(stream: &crate::types::StreamInfo) -> String {
    match (stream.bit_depth, stream.sample_rate) {
        (Some(bits), Some(rate)) => format!("{bits}bit/{}kHz", rate as f32 / 1000.0),
        _ => String::new(),
    }
}

pub fn revision(playback: &Playback) -> String {
    use std::hash::{Hash, Hasher};
    let mut hasher = std::collections::hash_map::DefaultHasher::new();
    for item in &playback.queue {
        item.id.hash(&mut hasher);
    }
    format!("{:016x}", hasher.finish())
}

/// Whether devices of the player account may use this device's TIDAL login and downloads (set
/// in 设置 › 播放器账号; off until the owner allows it).
pub static LEND_TIDAL: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(true);

pub fn lends_tidal() -> bool {
    LEND_TIDAL.load(Ordering::Relaxed)
}

pub const NOT_LENT: &str = "对方未允许其他设备借用它的 TIDAL 登录（在对方的设置 › 播放器账号中开启）";

pub fn check_playback_target(pb: &Playback, command: &Value) -> Result<(), String> {
    let expected = |key: &str| command.get(key).filter(|v| !v.is_null());
    if expected("revision").is_some_and(|v| v != &revision(pb))
        || expected("expectedIndex").is_some_and(|v| v.as_u64() != Some(pb.index as u64))
        || expected("expectedTrackId").is_some_and(|v| !pb.current().is_some_and(|t| Some(t.id) == v.as_u64()))
    {
        return Err("曲目或队列已更新，请重试".into());
    }
    Ok(())
}

pub fn queue_page(pb: &Playback, body: &Value) -> Value {
    let total = pb.queue.len();
    let limit = body["limit"].as_u64().unwrap_or(100).clamp(1, 300) as usize;
    let offset = if body["aroundCurrent"] == true {
        pb.index.saturating_sub(limit / 3).min(total.saturating_sub(limit))
    } else {
        (body["offset"].as_u64().unwrap_or_default() as usize).min(total)
    };
    let items: Vec<_> = pb.queue.iter().skip(offset).take(limit).map(track).collect();
    json!({"revision": revision(pb), "total":total, "index":pb.current().map(|_| pb.index),
        "offset":offset, "hasPrev":offset > 0, "hasMore":offset + items.len() < total, "items":items})
}

pub fn snapshot(playback: &Playback, logged_in: bool) -> Value {
    let player = playback.player.snapshot();
    let pending = playback.is_loading();
    let index = playback.current().map(|_| playback.index);
    let position = if player.active { player.position } else { playback.pending_start };
    let mut features = vec!["downloads", "pause", "state", "orderedPlayList", "volumePercent"];
    if lends_tidal() { features.push("tidal"); }
    json!({"queue": playback.queue.iter().map(track).collect::<Vec<_>>(),
        "queueTotal":playback.queue.len(), "queueOffset":0, "nowPlaying":playback.current().map(track),
        "revision": revision(playback), "index": index, "rawIndex":index,
        "supportsPause":true, "volumeControllable":true,
        "playing": pending || (player.active && !player.paused),
        "actualPlaying": player.active && player.started && !player.paused,
        "loading": pending || (player.active && !player.started),
        "position": (position.max(0.0) * 1000.0) as u64,
        "duration": (player.duration.max(0.0) * 1000.0) as u64, "seekable": player.active && player.duration > 0.0,
        "loggedIn": logged_in, "features": features, "version": env!("CARGO_PKG_VERSION"), "volume": playback.player.volume.round(), "requestedQuality": playback.quality.api_name(), "requestedNetease": playback.netease_level, "shuffle": playback.shuffle,
        "error": player.error.as_ref().or(playback.start_error.as_ref()),
        "actualQuality": playback.stream.as_ref().map(|stream| stream.quality.as_str()).unwrap_or(""),
        "resolution": playback.stream.as_ref().map(stream_resolution).unwrap_or_default(),
        "repeat": match playback.repeat { Repeat::Off => 0, Repeat::All => 1, Repeat::One => 2 }})
}

#[cfg(test)]
mod control_tests {
    use super::*;

    #[test]
    fn expired_transfer_cannot_start_after_preparation() {
        assert!(prepare_deadline(&json!({"remainingMs":100})) <= Instant::now());
        let mut pb = Playback::new();
        pb.req = 3;
        pb.transfer_deadline = Some(Instant::now());
        assert!(pb.expire_transfer());
        assert!(!pb.is_loading());
        assert!(snapshot(&pb, true)["error"].is_string());
    }

    #[test]
    fn transfer_keeps_exact_occurrence_and_rejects_an_unplayable_selection() {
        let mut body = json!({"op":"library","action":"play-list","transfer":true,"index":4,"position":555,
            "tracks":[{"id":-3},{"id":5},{"id":7},{"id":3,"kind":"local"},{"id":5},{"id":1u64<<51}]});
        assert_eq!(normalize_tracks(&mut body).unwrap(), vec![5, 7, 5]);
        assert_eq!((body["index"].as_u64(), body["position"].as_u64()), (Some(2), Some(555)));
        body["op"] = json!("library");
        body["index"] = json!(3);
        assert!(normalize_tracks(&mut body).is_err());
        let mut single = json!({"op":"library","action":"song","id":5,"mode":"add"});
        assert_eq!(normalize_tracks(&mut single).unwrap(), vec![5]);
        assert_eq!(single["mode"], "end");
    }

    #[test]
    fn long_transfers_keep_the_selected_song_in_the_window() {
        let mut body = json!({"op":"library","action":"play-list","transfer":true,"index":456,
            "tracks":(1..=500).collect::<Vec<_>>()});
        let ids = normalize_tracks(&mut body).unwrap();
        assert_eq!(ids.len(), 50);
        assert_eq!(ids[body["index"].as_u64().unwrap() as usize], 457);
    }

    #[test]
    fn queue_pages_and_guard_use_absolute_indices_and_start_requires_mpv() {
        let mut pb = Playback::new();
        pb.set_queue((1..=200).map(|id| TrackItem { id, ..Default::default() }).collect(), 140, false);
        let page = queue_page(&pb, &json!({"aroundCurrent":true,"limit":30}));
        assert_eq!(page["offset"], 130);
        assert_eq!(page["items"][10]["id"], 141);
        let guard = json!({"revision":page["revision"],"expectedIndex":140,"expectedTrackId":141});
        assert!(check_playback_target(&pb, &guard).is_ok());
        pb.req = 1;
        pb.pending_start = 7.25;
        let pending = snapshot(&pb, true);
        assert_eq!(pending["nowPlaying"]["id"], 141);
        assert_eq!(pending["position"], 7250);
        assert_eq!(pending["actualPlaying"], false);
        pb.req = 0;
        pb.player.state.lock().unwrap().active = true;
        assert_eq!(snapshot(&pb, true)["actualPlaying"], false);
        pb.player.state.lock().unwrap().started = true;
        assert_eq!(snapshot(&pb, true)["actualPlaying"], true);
        pb.index += 1;
        assert!(check_playback_target(&pb, &guard).is_err());
        pb.index -= 1;
        pb.queue.pop();
        assert!(check_playback_target(&pb, &guard).is_err());
    }
}
