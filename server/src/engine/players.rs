//! A web or Electron receiver is the *playing tab*, not the account cookie.
//! Its lease is renewed only by local audio polls. Browsing another player's
//! state, polling a relay and changing a queue must never keep it online.
use super::*;
use crate::auth::Session;
use crate::relay::{mono, DeviceRef, ONLINE_TIMEOUT};
use base64::Engine as _;
use std::time::Duration;

#[derive(Clone, Debug)]
pub(super) struct Receiver {
    id: String,
    login: String,
    platform: String,
    name: String,
    volume: bool,
    seen: f64,
    playing_revision: Option<u64>,
}

impl Receiver {
    fn online(&self) -> bool {
        mono() - self.seen < ONLINE_TIMEOUT
    }

    fn decorate(&self, state: &mut Value) {
        if state["webPlayer"] == true {
            let obj = state.as_object_mut().unwrap();
            obj.remove("clientSession");
            obj.remove("centralRelay");
            state["webPlayer"] = json!(false);
            state["remotePlayer"] = json!(true);
            state["deviceName"] = json!(self.name);
            let playing = util::b(state, "playing");
            let confirmed = playing && self.playing_revision.is_some() && self.playing_revision == state["remoteSeekRevision"].as_u64();
            state["actualPlaying"] = json!(confirmed);
            state["loading"] = json!(playing && !confirmed);
            state["volumeControllable"] = json!(self.volume);
            state["seekable"] = json!(util::i(state, "duration", 0) > 0);
            state["features"] = json!(["library", "pause"]);
            state["supportsPause"] = json!(true);
        }
    }
}

impl PlayerSession {
    fn zone(&self, receiver: Option<&Receiver>) -> Value {
        let actual = self.playing && self.receiver.as_ref().is_some_and(|r| r.playing_revision == Some(self.transport_revision));
        let mut zone = json!({
            "id": "browser", "name": "本浏览器", "platform": "web", "online": true,
            "self": receiver.is_none(), "playing": self.playing, "volume": self.volume,
            "supportsPause": true, "seekable": self.duration_ms > 0, "volumeControllable": true,
            "revision": self.queue_revision, "rawIndex": self.index, "actualPlaying": actual, "loading": self.playing && !actual,
            "positionMs": self.position(), "durationMs": self.duration_ms, "queueTotal": self.queue.len(),
            "nowPlaying": self.current().map(|t| json!({
                "id": tid_of(t), "title": util::s(t, "title"), "artist": util::s(t, "artist"),
                "album": util::s(t, "album"), "cover": util::s(t, "cover"), "playing": self.playing,
                "isLocal": tid_of(t) < 0,
            })),
        });
        if let Some(r) = receiver {
            zone["id"] = json!(r.id);
            zone["platform"] = json!(r.platform);
            zone["name"] = json!(r.name);
            zone["lastSeenAgo"] = json!((mono() - r.seen) as i64);
            zone["remotePlayer"] = json!(true);
        }
        if let Some(r) = &self.receiver {
            zone["volumeControllable"] = json!(r.volume);
            zone["receiverName"] = json!(r.name);
            zone["platform"] = json!(r.platform);
        }
        zone
    }
}

impl Engine {
    pub(crate) fn update_receiver(
        &self,
        login: &Session,
        client: &str,
        platform: &str,
        ua: &str,
        volume: bool,
        playing: Option<u64>,
    ) -> Option<String> {
        if client == "main" || !CLIENT_ID_RE.is_match(client) {
            return None;
        }
        let key = Self::make_session_key(&login.username, client);
        if platform == "controller" {
            if let Some(ps) = self.sessions.lock().get_mut(&key) {
                if ps.receiver.as_ref().is_some_and(|r| r.login == login.id) {
                    ps.receiver = None;
                    self.receiver_changed.notify_all();
                }
            }
            return None;
        }
        if !matches!(platform, "web" | "desktop") {
            return None;
        }
        let mut warning = None;
        let pending = self.with_session(&key, |ps| {
            if ps.receiver.as_ref().is_none_or(|r| r.login != login.id || r.platform != platform) {
                let os = if ua.contains("Android") {
                    "Android"
                } else if ua.contains("iPhone") || ua.contains("iPad") {
                    "iOS"
                } else if ua.contains("Windows") {
                    "Windows"
                } else if ua.contains("Macintosh") {
                    "Mac"
                } else if ua.contains("Linux") {
                    "Linux"
                } else {
                    ""
                };
                let kind = if platform == "desktop" { "桌面端" } else { "浏览器" };
                let token = util::token_hex(12);
                ps.receiver = Some(Receiver {
                    name: format!("{os}{kind} · {}", &token[..4]),
                    id: format!("web-{token}"),
                    login: login.id.clone(),
                    platform: platform.into(),
                    seen: mono(),
                    volume,
                    playing_revision: None,
                });
            }
            let r = ps.receiver.as_mut().unwrap();
            r.seen = mono();
            r.volume = volume;
            r.playing_revision = playing.filter(|&v| ps.playing && v == ps.transport_revision);
            if let Some(x) = &ps.pending_transfer {
                if x.revision != ps.transport_revision || !ps.playing {
                    ps.pending_transfer = None;
                } else if mono() > x.expires {
                    ps.pending_transfer = None;
                    ps.playing = false;
                    ps.transport_revision += 1;
                    warning = Some("等待本机播放超时，原设备未暂停".into());
                } else if r.playing_revision == Some(x.revision) {
                    return ps.pending_transfer.take();
                }
            }
            None
        });
        self.receiver_changed.notify_all();
        // A controller becoming "this browser" has to reload before it can play.
        // Never pause the source merely because its queue arrived in the tab.
        if let Some(pending) = pending {
            if let Err(err) = self.pause_origin(&pending.origin) {
                self.logs.add("WARN", "player", "接力播放已开始，原设备未暂停", &err.message);
                warning = Some(format!("{}，请检查原设备是否仍在播放", err.message));
            }
        }
        warning
    }

    pub(crate) fn player_devices(&self, username: &str, login_id: &str, skey: &str) -> Value {
        let mut out = self.relay.list_devices(username, login_id);
        out["zoneTransfer"] = json!(true);
        let mut tabs: Vec<_> = self
            .sessions
            .lock()
            .values()
            .filter_map(|ps| {
                let r = ps.receiver.as_ref()?;
                (ps.username == username && ps.session_key != skey && r.online()).then(|| (r.login.clone(), ps.zone(Some(r))))
            })
            .collect();
        tabs.sort_by(|a, b| a.1["name"].as_str().cmp(&b.1["name"].as_str()));
        if let Some(devices) = out["devices"].as_array_mut() {
            devices.extend(tabs.into_iter().filter(|(id, _)| self.auth.active_login(username, id)).map(|(_, z)| z));
        }
        out
    }

    fn receiver_for(&self, username: &str, id: &str) -> ApiResult<(String, Receiver)> {
        let (key, r) = self
            .sessions
            .lock()
            .values()
            .find_map(|ps| {
                let r = ps.receiver.as_ref()?;
                (ps.username == username && r.id == id && r.online()).then(|| (ps.session_key.clone(), r.clone()))
            })
            .ok_or_else(|| ApiError::not_found("播放页面已关闭或不在线，请重新选择设备"))?;
        if !self.auth.active_login(username, &r.login) {
            return util::fail(404, "播放页面已退出登录");
        }
        Ok((key, r))
    }

    pub(crate) fn receiver_state(&self, username: &str, target: &str, slim: bool) -> ApiResult<Value> {
        let (key, r) = self.receiver_for(username, target)?;
        let mut out = self.build_state(slim, &key, username);
        r.decorate(&mut out);
        Ok(out)
    }

    pub(crate) fn receiver_control(
        self: &Arc<Self>,
        target: &str,
        body: &Value,
        username: &str,
        admin: bool,
        permissions: Option<&Map<String, Value>>,
    ) -> ApiResult<Value> {
        let (key, r) = self.receiver_for(username, target)?;
        let op = util::st(body, "op");
        match op.as_str() {
            "volume" if !r.volume => return util::fail(409, "请在播放设备上调节硬件音量"),
            "artwork" => {
                return Ok(match crate::central::Central::relay_jpeg(self, util::i(body, "id", 0)) {
                    Some(bytes) => json!({"jpeg": base64::engine::general_purpose::STANDARD.encode(bytes)}),
                    None => json!({"none": true}),
                });
            }
            "toggle" | "resume" | "pause" | "play" | "previous" | "next" | "seek" | "volume" | "shuffle" | "repeat" | "queue" | "add"
            | "tracks" | "move" | "remove" | "clear" | "clear-upcoming" | "auto-dj" | "files" | "file-directory" | "downloads"
            | "download" | "ai" => {}
            "library" if !ADMIN_ONLY_LIBRARY.contains(&util::st(body, "action").as_str()) => {}
            _ => return util::fail(403, "此操作不能通过远程播放器执行"),
        }
        // Preserve the caller's RBAC. In particular a controller cannot impersonate
        // the receiver's progress reporting, issue admin commands or nest zones.
        let mut out = self.handle_control(body, &key, username, admin, permissions)?;
        r.decorate(&mut out);
        if let Some(state) = out.get_mut("state") {
            r.decorate(state);
        }
        Ok(out)
    }

    pub(super) fn handle_zones(
        self: &Arc<Self>,
        body: &Value,
        skey: &str,
        username: &str,
        is_admin: bool,
        permissions: Option<&Map<String, Value>>,
    ) -> ApiResult<Value> {
        match util::or(util::st(body, "action"), "list").to_lowercase().as_str() {
            "list" => {
                let local = self.with_session(skey, |ps| ps.zone(None));
                let mut listing = self.player_devices(username, "", skey);
                let mut zones = listing["devices"].take();
                zones.as_array_mut().unwrap().insert(0, local);
                Ok(json!({"ok":true, "username":username, "zoneTransfer":true, "zones":zones}))
            }
            "control" => {
                let target = util::or(util::st(body, "target"), "browser");
                let cmd = util::st(body, "cmd");
                let op = match cmd.as_str() {
                    "" => return util::fail(400, "缺少 cmd 参数"),
                    "play" | "resume" => "resume",
                    "stop" | "pause" => "pause",
                    "prev" | "previous" => "previous",
                    "jump" => "play",
                    "toggle" | "next" | "volume" | "seek" | "shuffle" | "repeat" | "quality" => &cmd,
                    _ => return util::fail(403, "不允许通过播放区控制执行此操作"),
                };
                let mut payload = json!({"op":op});
                for field in ["expectedTrackId", "expectedIndex", "revision"] {
                    if let Some(value) = body.get(field).filter(|v| !v.is_null()) {
                        payload[field] = value.clone();
                    }
                }
                if let Some(v) = body.get("value") {
                    payload[match op {
                        "seek" => "ms",
                        "play" => "index",
                        _ => "value",
                    }] = v.clone();
                }
                if target == "browser" {
                    let state = self.handle_control(&payload, skey, username, is_admin, permissions)?;
                    return Ok(json!({"ok":true, "target":target, "state":state}));
                }
                if target.starts_with("web-") {
                    let state = self.receiver_control(&target, &payload, username, is_admin, permissions)?;
                    return Ok(json!({"ok":true, "target":target, "state":state}));
                }
                let d = self.relay.target_device_for_user(username, &target)?;
                let receipt = self.relay.control(&d, &payload)?;
                Ok(json!({"ok":true, "target":target, "receipt":receipt}))
            }
            "transfer" => self.transfer_zone(body, skey, username),
            _ => util::fail(400, "未知的播放区操作"),
        }
    }
}

#[derive(Clone, Debug)]
enum Origin {
    Tab { key: String, revision: u64, queue_revision: i64 },
    Device { device: DeviceRef, track: i64, revision: Value, index: i64 },
}

#[derive(Clone, Debug)]
pub(super) struct PendingTransfer {
    origin: Origin,
    revision: u64,
    expires: f64,
}

struct TransferQueue {
    tracks: Vec<Value>,
    index: usize,
    position: i64,
    origin: Option<Origin>,
    total: usize,
}

fn check_transfer_source(request: &Value, track: i64, index: i64, revision: &Value) -> ApiResult<()> {
    let expected = |key: &str| request.get(key).filter(|v| !v.is_null());
    if expected("expectedTrackId").is_some_and(|v| util::py_int(v, 0) != track)
        || expected("expectedIndex").is_some_and(|v| util::py_int(v, -1) != index)
        || expected("revision").is_some_and(|v| v != revision)
    {
        return util::fail(409, "原设备曲目或队列已变化，请刷新后重试");
    }
    Ok(())
}

impl Engine {
    fn transfer_source(&self, from: &str, skey: &str, username: &str, body: &Value) -> ApiResult<TransferQueue> {
        if from == "browser" || from.starts_with("web-") {
            let key = if from == "browser" { skey.to_string() } else { self.receiver_for(username, from)?.0 };
            return self.with_session(&key, |ps| {
                let track = ps.current().map(tid_of).ok_or_else(|| ApiError::bad("请先选择要转移的曲目"))?;
                check_transfer_source(body, track, ps.index, &json!(ps.queue_revision))?;
                Ok(TransferQueue {
                    tracks: ps.queue.clone(),
                    index: ps.index as usize,
                    position: ps.position(),
                    total: ps.queue.len(),
                    origin: ps.playing.then(|| Origin::Tab {
                        key: key.clone(),
                        revision: ps.transport_revision,
                        queue_revision: ps.queue_revision,
                    }),
                })
            });
        }
        let device = self.relay.target_device_for_user(username, from)?;
        let mut snap = self.relay.snapshot(&device, false)?;
        if util::as_arr(snap.get("features")).iter().any(|v| v == "state") {
            // A local Android action can precede its next long-poll heartbeat.
            snap = self.relay.confirmed_control(&device, &json!({"op":"state"}), 5.0)?;
        }
        let queue = util::as_arr(snap.get("queue"));
        let current = snap["index"].as_u64().ok_or_else(|| ApiError::bad("原设备没有选中的曲目"))? as usize;
        let track = queue.get(current).map(tid_of).ok_or_else(|| ApiError::bad("原设备没有选中的曲目"))?;
        let raw_index = snap["rawIndex"].as_i64().unwrap_or_else(|| util::i(&snap, "queueOffset", 0).saturating_add(current as i64));
        let revision = snap.get("revision").unwrap_or(&snap["queueRevision"]);
        check_transfer_source(body, track, raw_index, revision)?;
        if snap["nowPlaying"].is_object() && tid_of(&snap["nowPlaying"]) != track {
            return util::fail(409, "原设备队列正在更新，请刷新后重试");
        }
        let mut tracks = Vec::new();
        let mut index = 0;
        for (i, t) in queue.iter().enumerate() {
            let tid = tid_of(t);
            // Device-local negative ids are not ids in this server's library.
            // Never play a different file with a colliding id on the new output.
            let item = if tid < 0 && (util::i(t, "cloudId", 0) == tid || util::s(t, "kind") == "cloud") {
                self.hydrate_track(&json!(tid))
            } else if tid > 0 && util::b(t, "title") && !matches!(t["kind"].as_str(), Some("local" | "webdav" | "smb")) {
                self.hydrate_track(t)
            } else {
                None
            };
            if i == current {
                if item.is_none() {
                    return util::fail(409, "当前曲目仅原设备可用或已不在云端曲库，无法转移");
                }
                index = tracks.len();
            }
            if let Some(t) = item {
                tracks.push(t);
            }
        }
        Ok(TransferQueue {
            tracks,
            index,
            position: util::i(&snap, "position", 0).max(0),
            total: util::i(&snap, "queueTotal", 0).max(queue.len() as i64) as usize,
            origin: util::b(&snap, "playing").then(|| Origin::Device { device, track, revision: revision.clone(), index: raw_index }),
        })
    }

    fn pause_origin(&self, origin: &Origin) -> ApiResult<()> {
        match origin {
            Origin::Tab { key, revision, queue_revision } => self.with_session(key, |ps| {
                if !ps.playing {
                    return Ok(());
                }
                if *revision != ps.transport_revision || *queue_revision != ps.queue_revision {
                    return util::fail(409, "原设备播放已变化");
                }
                ps.position_ms = ps.position();
                ps.transport_revision += 1;
                ps.state_time = util::now_f64();
                ps.playing = false;
                Ok(())
            }),
            Origin::Device { device, track, revision, index } => {
                let state = self.relay.snapshot(device, false)?;
                if !util::b(&state, "playing") {
                    return Ok(());
                }
                let i = state["index"].as_i64().unwrap_or(-1);
                if &state["revision"] != revision
                    || state["rawIndex"].as_i64().unwrap_or(i) != *index
                    || util::as_arr(state.get("queue")).get(i as usize).map(tid_of) != Some(*track)
                {
                    return util::fail(409, "原设备播放已变化");
                }
                // Old receivers cannot pause idempotently. A stale toggle could
                // start a paused player again, so leave it for the user instead.
                if !util::b(&state, "supportsPause") {
                    return util::fail(409, "旧版设备需要手动暂停");
                }
                let stopped = self.relay.confirmed_control(
                    device,
                    &json!({"op":"pause","expectedTrackId":track,"expectedIndex":index,"revision":revision}),
                    5.0,
                )?;
                if stopped["playing"] != false || util::b(&stopped, "actualPlaying") || tid_of(&stopped["nowPlaying"]) != *track {
                    return util::fail(409, "原设备未确认暂停");
                }
                Ok(())
            }
        }
    }

    fn wait_for_playback(&self, key: &str, id: &str, rev: u64) -> ApiResult<()> {
        let deadline = mono() + 15.0;
        let mut sessions = self.sessions.lock();
        loop {
            let ps = sessions.get_mut(key).ok_or_else(|| ApiError::not_found("目标播放页已关闭"))?;
            if ps.transport_revision != rev || !ps.playing {
                return util::fail(409, "目标端未开始播放或已切换曲目，原设备未暂停");
            }
            let receiver = ps.receiver.as_ref().filter(|r| r.id == id && r.online());
            if receiver.is_some_and(|r| r.playing_revision == Some(rev)) {
                return Ok(());
            }
            let remaining = deadline - mono();
            if receiver.is_none() || remaining <= 0.0 {
                // Cancel only our own pending play, never a newer user command.
                ps.playing = false;
                ps.transport_revision += 1;
                return util::fail(409, "目标端未确认播放，请在该设备上允许播放后重试，原设备未暂停");
            }
            self.receiver_changed.wait_for(&mut sessions, Duration::from_secs_f64(remaining));
        }
    }

    fn transfer_zone(&self, body: &Value, skey: &str, username: &str) -> ApiResult<Value> {
        let from = util::or(util::st(body, "from"), "browser");
        let to = util::st(body, "to");
        if to.is_empty() || from == to {
            return util::fail(400, "请选择不同的目标播放端");
        }
        let mut q = self.transfer_source(&from, skey, username, body)?;
        let mut response = json!({"ok":true,"from":from,"to":to,"positionMs":q.position});
        let mut moved = q.tracks.len();
        let mut warnings = vec![];
        if to == "browser" || to.starts_with("web-") {
            let key = if to == "browser" {
                skey.to_string()
            } else {
                let (key, r) = self.receiver_for(username, &to)?;
                response["toName"] = json!(r.name);
                key
            };
            if matches!(&q.origin, Some(Origin::Tab{key:src,..}) if *src == key) {
                return util::fail(400, "请选择不同的目标播放端");
            }
            let rev = self.with_session(&key, |ps| {
                ps.radio = None;
                ps.station_stopped = false;
                ps.queue = q.tracks;
                ps.unshuffled = ps.queue.clone();
                ps.shuffle = false;
                ps.queue_revision += 1;
                self.select_index(ps, q.index as i64, true);
                ps.position_ms = if ps.duration_ms > 0 { q.position.min(ps.duration_ms) } else { q.position };
                ps.pending_transfer = if to == "browser" {
                    q.origin.take().map(|origin| PendingTransfer { origin, revision: ps.transport_revision, expires: mono() + 30.0 })
                } else {
                    None
                };
                ps.transport_revision
            });
            if to == "browser" {
                response["state"] = self.build_state(false, &key, username);
                response["pending"] = json!(true);
            } else {
                self.wait_for_playback(&key, &to, rev)?;
            }
        } else {
            let device = self.relay.target_device_for_user(username, &to)?;
            // Keep the selected track inside Android's bounded queue window.
            let start = q.index.saturating_sub(100).min(q.tracks.len().saturating_sub(500));
            let mut tracks: Vec<_> = q.tracks.into_iter().skip(start).take(500).collect();
            let index = q.index - start;
            let expected = tid_of(&tracks[index]);
            for track in &mut tracks {
                if tid_of(track) < 0 {
                    track["kind"] = json!("cloud");
                }
            }
            moved = tracks.len();
            let result = self.relay.confirmed_control(
                &device,
                &json!({
                    "op":"library", "action":"play-list", "transfer":true, "tracks":tracks, "index":index, "shuffle":false, "position":q.position,
                }),
                12.0,
            )?;
            self.relay.confirm_playback(&device, &result, expected)?;
            if let Some(n) = result["queueTotal"].as_u64() {
                moved = moved.min(n as usize);
            }
            response["toName"] = json!(device.name);
        }
        if moved < q.total {
            warnings.push(format!("已转移可用的 {moved}/{} 首曲目", q.total));
        }
        if let Some(origin) = q.origin {
            if let Err(err) = self.pause_origin(&origin) {
                response["originPaused"] = json!(false);
                warnings.push(format!("{}，请检查原设备是否仍在播放", err.message));
            } else {
                response["originPaused"] = json!(true);
            }
        }
        if !warnings.is_empty() {
            response["warning"] = json!(warnings.join("。"));
        }
        Ok(response)
    }
}
