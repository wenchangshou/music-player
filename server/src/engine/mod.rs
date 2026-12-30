//! The web player engine (port of `WebPlayerEngine`): per-browser player sessions with
//! persisted queues, state snapshots, the `/api/control` dispatcher with RBAC, cross-device
//! handoff, library/lyrics/streaming actions, and wiring of every domain service.

pub mod admin;
pub mod mood;
mod mobile_delta;
mod players;
mod radio;
mod watcher;

use crate::ai::Ai;
use crate::archive::Archive;
use crate::audio::AudioCache;
use crate::auth::Auth;
use crate::downloads::{lrclib_search, Downloads};
use crate::health::Health;
use crate::relay::RelayHub;
use crate::services::{self, AdminLog};
use crate::sources::{Store, DEVICE_ID};
use crate::streaming::{classify_online_track_id, StreamingHub};
use crate::text::rx;
use crate::util::{self, ApiError, ApiResult};
use parking_lot::Mutex;
use rand::seq::SliceRandom;
use regex::Regex;
use serde_json::{json, Map, Value};
use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::{Arc, LazyLock, OnceLock};

pub const DEFAULT_SESSION_KEY: &str = "__default__";
static CLIENT_ID_RE: LazyLock<Regex> = LazyLock::new(|| rx(r"^[A-Za-z0-9_.:-]{4,80}$"));
const ADMIN_ONLY_OPS: &[&str] = &["web-users", "sources", "library-scan", "central-relay", "mcp-config", "file-ops"];
const ADMIN_ONLY_LIBRARY: &[&str] = &["genre-update", "lyrics-fill", "lyrics-stop", "lyrics-save", "delete-tracks", "delete-album"];

#[derive(Debug, Default, Clone)]
struct PendingSessionIo {
    persist_queue: bool,
    kv_writes: Vec<(String, String)>,
}

#[derive(Debug, Clone)]
pub struct PlayerSession {
    pub session_key: String,
    pub username: String,
    pub queue: Vec<Value>,
    pub unshuffled: Vec<Value>,
    pub index: i64,
    pub playing: bool,
    pub shuffle: bool,
    pub repeat: i64,
    pub volume: i64,
    pub quality: i64,
    pub position_ms: i64,
    pub duration_ms: i64,
    pub state_time: f64,
    pub queue_revision: i64,
    pub auto_dj: bool,
    radio: Option<radio::Station>,
    // Stopping a station should not immediately start the generic Auto-DJ.
    station_stopped: bool,
    pub last_active: f64,
    receiver: Option<players::Receiver>,
    transport_revision: u64,
    play_revision: u64,
    play_intent: &'static str,
    pending_transfer: Option<players::PendingTransfer>,
    persist_seq: u64,
    pending_io: PendingSessionIo,
}

impl PlayerSession {
    fn new(key: &str, quality: i64, username: &str) -> Self {
        Self {
            session_key: key.to_string(),
            username: username.to_string(),
            queue: vec![],
            unshuffled: vec![],
            index: -1,
            playing: false,
            shuffle: false,
            repeat: 0,
            volume: 85,
            quality: if (0..=3).contains(&quality) { quality } else { 3 },
            position_ms: 0,
            duration_ms: 0,
            state_time: util::now_f64(),
            queue_revision: 1,
            auto_dj: true,
            radio: None,
            station_stopped: false,
            last_active: util::now_f64(),
            receiver: None,
            transport_revision: 1,
            play_revision: 1,
            play_intent: "",
            pending_transfer: None,
            persist_seq: 0,
            pending_io: PendingSessionIo::default(),
        }
    }

    fn note_selection(&mut self, previous: Option<i64>, body: &Value) {
        self.play_intent = match body["intent"].as_str() {
            Some("auto") => "auto",
            Some("search") => "search",
            _ if previous.is_some() && previous == self.current().map(tid_of) => "replay",
            _ => "manual",
        };
    }

    pub fn current(&self) -> Option<&Value> {
        if self.index >= 0 { self.queue.get(self.index as usize) } else { None }
    }

    pub fn position(&self) -> i64 {
        if !self.playing {
            return self.position_ms;
        }
        let pos = self.position_ms + ((util::now_f64() - self.state_time) * 1000.0).max(0.0) as i64;
        if self.duration_ms > 0 && pos > self.duration_ms { self.duration_ms } else { pos }
    }

    fn peek_next(&self) -> Option<&Value> {
        if self.queue.is_empty() || self.index < 0 {
            return None;
        }
        if self.repeat == 2 {
            return self.current();
        }
        let nxt = self.index as usize + 1;
        if nxt < self.queue.len() {
            return self.queue.get(nxt);
        }
        if self.repeat == 1 { self.queue.first() } else { None }
    }
}

fn tid_of(v: &Value) -> i64 {
    util::py_int(v.get("id").unwrap_or(&Value::Null), 0)
}

/// Serialized `/api/mobile-library` body: plain and gzip-compressed JSON.
pub struct MobileBody {
    pub raw: Vec<u8>,
    pub gz: Vec<u8>,
}

pub enum MobileLibrary {
    Small(Value),
    Body(Arc<MobileBody>),
}

pub struct Engine {
    pub started_at: f64,
    pub store: Arc<Store>,
    pub assets_dir: PathBuf,
    pub admin_assets_dir: PathBuf,
    pub logs: Arc<AdminLog>,
    pub cache: Arc<AudioCache>,
    pub hub: Arc<StreamingHub>,
    pub downloads: Arc<Downloads>,
    pub auth: Arc<Auth>,
    pub ai: Arc<Ai>,
    pub health: Arc<Health>,
    pub zh_names: Arc<crate::zh_names::ZhNames>,
    pub archive: Arc<Archive>,
    pub relay: Arc<RelayHub>,
    pub pair_token: String,
    pub mcp_token: Mutex<String>,
    pub mcp_readonly_token: Mutex<String>,
    pub central: OnceLock<Arc<crate::central::Central>>,
    sessions: Mutex<HashMap<String, PlayerSession>>,
    receiver_changed: parking_lot::Condvar,
    queue_persist_seq: Mutex<HashMap<String, u64>>,
    default_quality: i64,
    lrc_cache: Mutex<HashMap<String, Value>>,
    watch_status: Mutex<Value>,
    mobile_cache: Mutex<Option<(String, Arc<mobile_delta::Snapshot>)>>,
    waveform_inflight: Mutex<HashSet<i64>>,
    pub(crate) radar: Mutex<(bool, String)>,
}

pub struct EngineConfig {
    pub data_dir: PathBuf,
    pub assets_dir: PathBuf,
    pub admin_assets_dir: PathBuf,
    pub releases_dir: String,
    pub cache_max_bytes: u64,
    pub ai_managed: Value,
}

impl Engine {
    pub fn new(cfg: EngineConfig) -> anyhow::Result<Arc<Self>> {
        let store = Store::open(&cfg.data_dir)?;
        let logs = Arc::new(AdminLog::new(400));
        logs.add("INFO", "server", &format!("流媒体服务器已启动 (dataDir={})", cfg.data_dir.display()), "");
        let cache = AudioCache::new(store.clone(), cfg.cache_max_bytes);
        let netease = Arc::new(crate::legacy::NeteaseGateway::new(Some(&cfg.data_dir))?);
        netease.warm();
        let hub = StreamingHub::new(store.clone(), netease);
        let downloads = Downloads::new(store.clone(), hub.clone());
        let auth = Arc::new(Auth::open(&cfg.data_dir.join("web_accounts.sqlite3"))?);
        store.import_legacy_likes(&auth.list_users())?;
        let pair_token = { let t = store.get_kv("lan_pair_token", ""); if t.is_empty() { util::token_urlsafe(24) } else { t } };
        store.set_kv("lan_pair_token", &pair_token);
        let mcp_token = { let t = store.get_kv("mcp_api_token", ""); if t.is_empty() { pair_token.clone() } else { t } };
        store.set_kv("mcp_api_token", &mcp_token);
        let mcp_readonly_token = {
            let t = store.get_kv("mcp_readonly_api_token", "");
            if t.is_empty() || t == mcp_token {
                format!("ro_{}", util::token_urlsafe(24))
            } else {
                t
            }
        };
        store.set_kv("mcp_readonly_api_token", &mcp_readonly_token);
        let ai = Ai::new(store.clone(), &cfg.ai_managed)?;
        let health = Health::new(store.clone(), logs.clone(), ai.clone());
        let zh_names = crate::zh_names::ZhNames::new(store.clone(), logs.clone(), ai.clone());
        let archive = Archive::new(store.clone(), logs.clone());
        let relay = Arc::new(RelayHub::new(auth.clone(), &cfg.data_dir, &cfg.releases_dir)?);
        let default_quality = match store.get_kv("stream_quality", "3").trim().parse::<i64>() {
            Ok(q) if (0..=3).contains(&q) => q,
            _ => 3,
        };
        let eng = Arc::new(Self {
            started_at: util::now_f64(),
            store,
            assets_dir: cfg.assets_dir,
            admin_assets_dir: cfg.admin_assets_dir,
            logs,
            cache,
            hub,
            downloads,
            auth,
            ai,
            health,
            zh_names,
            archive,
            relay,
            pair_token,
            mcp_token: Mutex::new(mcp_token),
            mcp_readonly_token: Mutex::new(mcp_readonly_token),
            central: OnceLock::new(),
            sessions: Mutex::new(HashMap::new()),
            receiver_changed: parking_lot::Condvar::new(),
            queue_persist_seq: Mutex::new(HashMap::new()),
            default_quality,
            lrc_cache: Mutex::new(HashMap::new()),
            watch_status: Mutex::new(json!({})),
            mobile_cache: Mutex::new(None),
            waveform_inflight: Mutex::new(HashSet::new()),
            radar: Mutex::new((false, String::new())),
        });
        eng.with_session(DEFAULT_SESSION_KEY, |_| ());
        let central = crate::central::Central::new(Arc::downgrade(&eng));
        let _ = eng.central.set(central);
        eng.spawn_radar_scheduler();
        eng.spawn_auto_scan_scheduler();
        eng.spawn_directory_watcher();
        eng.archive.spawn_scheduler();
        // Build the mirrored classical catalogues before the first visitor opens the hall.
        let relay = eng.relay.clone();
        let store = eng.store.clone();
        let eng_warm = eng.clone();
        std::thread::spawn(move || {
            relay.mirror.warm();
            if let Some(e) = store.mirror_entry() {
                store.mirror.classical_index(&e);
            }
            eng_warm.checkpoint_all_wals();
            util::trim_heap();
        });
        let eng_janitor = Arc::downgrade(&eng);
        std::thread::Builder::new()
            .name("heap-trim".into())
            .spawn(move || loop {
                std::thread::sleep(std::time::Duration::from_secs(180));
                if let Some(e) = eng_janitor.upgrade() {
                    e.checkpoint_all_wals();
                } else {
                    break;
                }
                util::trim_heap();
            })
            .ok();
        Ok(eng)
    }

    /// Truncate WAL logs across all SQLite databases to keep disk usage and read latency tight.
    pub fn checkpoint_all_wals(&self) {
        let _ = self.store.checkpoint_wal();
        let _ = self.store.mirror.checkpoint_wal();
        let _ = self.relay.mirror.checkpoint_wal();
        let _ = self.auth.checkpoint_wal();
    }

    pub fn make_session_key(username: &str, client_id: &str) -> String {
        let cid = client_id.trim();
        let uname = username.trim().to_lowercase();
        if !cid.is_empty() && CLIENT_ID_RE.is_match(cid) {
            return format!("{}:{cid}", if uname.is_empty() { "anon" } else { &uname });
        }
        if !uname.is_empty() {
            return format!("{uname}:main");
        }
        DEFAULT_SESSION_KEY.to_string()
    }

    fn restore_session(&self, key: &str) -> PlayerSession {
        let uname = key.split_once(':').map(|(u, _)| u.to_string()).unwrap_or_default();
        let mut ps = PlayerSession::new(key, self.default_quality, &uname);
        let saved = self.store.get_kv_json(&format!("saved_queue_v2:{key}"));
        if saved.is_object() {
            let items = match saved.get("tracks").filter(|v| util::truthy(v)) {
                Some(t) => util::as_arr(Some(t)).to_vec(),
                None => util::as_arr(saved.get("ids")).to_vec(),
            };
            let mut restored = Vec::new();
            for item in items.iter().take(500) {
                let tid = if item.is_object() { util::py_int(item.get("id").unwrap_or(&Value::Null), 0) } else { util::py_int(item, 0) };
                if tid < 0 {
                    if let Some(rt) = self.store.get_remote_track(tid) {
                        restored.push(rt);
                    }
                } else if item.is_object() && util::b(item, "title") {
                    let mut tr = item.clone();
                    tr["id"] = json!(tid);
                    if !util::b(&tr, "kind") {
                        tr["kind"] = json!(classify_online_track_id(tid).0);
                    }
                    tr["isLocal"] = json!(false);
                    tr["streamUrl"] = json!(format!("/api/stream/{tid}"));
                    restored.push(tr);
                }
            }
            if !restored.is_empty() {
                let n = restored.len() as i64;
                ps.queue = restored;
                ps.index = util::i(&saved, "index", 0).clamp(0, n - 1);
                ps.volume = util::py_int(saved.get("volume").unwrap_or(&json!(85)), 85).clamp(0, 100);
                ps.repeat = util::py_int(saved.get("repeat").unwrap_or(&json!(0)), 0).rem_euclid(3);
                ps.shuffle = util::b(&saved, "shuffle");
                let q = util::py_int(saved.get("quality").unwrap_or(&json!(self.default_quality)), self.default_quality);
                if (0..=3).contains(&q) {
                    ps.quality = q;
                }
                ps.duration_ms = ps.current().map(|c| util::i(c, "duration", 0) * 1000).unwrap_or(0);
            }
        }
        ps
    }

    /// Run `f` with the (created or restored) session for `key`, holding the session lock.
    /// Cold session hydration and deferred SQLite writes (queue snapshot and handoff)
    /// execute outside `self.sessions.lock()`, synchronously before returning.
    pub fn with_session<R>(&self, key: &str, f: impl FnOnce(&mut PlayerSession) -> R) -> R {
        let key = if key.is_empty() { DEFAULT_SESSION_KEY } else { key };
        let missing = !self.sessions.lock().contains_key(key);
        let restored = if missing { Some(self.restore_session(key)) } else { None };
        let (out, queue_write, kv_writes) = {
            let mut sessions = self.sessions.lock();
            if !sessions.contains_key(key) {
                let ps = restored.unwrap_or_else(|| self.restore_session(key));
                if sessions.len() >= 64 {
                    let oldest = sessions
                        .iter()
                        .filter(|(k, _)| *k != DEFAULT_SESSION_KEY)
                        .min_by(|a, b| a.1.last_active.total_cmp(&b.1.last_active))
                        .map(|(k, _)| k.clone());
                    if let Some(k) = oldest {
                        sessions.remove(&k);
                    }
                }
                sessions.insert(key.to_string(), ps);
            }
            let ps = sessions.get_mut(key).unwrap();
            ps.last_active = util::now_f64();
            let out = f(ps);
            let pending = std::mem::take(&mut ps.pending_io);
            let queue_write = if pending.persist_queue {
                ps.persist_seq += 1;
                Some((ps.session_key.clone(), ps.persist_seq, Self::build_queue_payload(ps)))
            } else {
                None
            };
            (out, queue_write, pending.kv_writes)
        };
        for (k, v) in kv_writes {
            self.store.set_kv(&k, &v);
        }
        if let Some((skey, seq, payload)) = queue_write {
            let serialized = util::to_json(&payload);
            let mut guard = self.queue_persist_seq.lock();
            let entry = guard.entry(skey.clone()).or_insert(0);
            if seq > *entry {
                self.store.set_kv(&format!("saved_queue_v2:{skey}"), &serialized);
                *entry = seq;
            }
        }
        out
    }

    pub fn session_quality(&self, key: &str) -> i64 {
        self.with_session(key, |ps| ps.quality)
    }

    pub fn sessions_snapshot(&self) -> Vec<PlayerSession> {
        self.sessions.lock().values().cloned().collect()
    }

    /// Lightweight live runtime telemetry (O(1) memory/cache gauges, no full DB scans).
    pub fn runtime_stats(&self) -> Value {
        let sessions = self.sessions.lock().len();
        let lrc_cache = self.lrc_cache.lock().len();
        let mobile_cache_bytes = self.mobile_cache.lock().as_ref().map(|(_, b)| b.body.raw.len() + b.body.gz.len()).unwrap_or(0);
        let active_streams = self.store.active_streams.load(std::sync::atomic::Ordering::Relaxed);
        let (relay_devices, relay_online, relay_artworks) = self.relay.stats_summary();
        let mirror = self.store.mirror.summary(crate::sources::DEVICE_ID);
        let wal_bytes: u64 = [
            "web_player.sqlite3-wal",
            "library_mirror.sqlite3-wal",
            "relay_mirror.db-wal",
            "web_accounts.sqlite3-wal",
        ]
        .iter()
        .filter_map(|f| std::fs::metadata(self.store.data_dir.join(f)).ok().map(|m| m.len()))
        .sum();
        json!({
            "sessions": sessions,
            "lrcCache": lrc_cache,
            "mobileCacheBytes": mobile_cache_bytes,
            "activeStreams": active_streams,
            "audioCacheJobs": self.cache.active_jobs(),
            "audioCache": self.cache.stats(),
            "relayDevices": relay_devices,
            "relayOnline": relay_online,
            "relayArtworks": relay_artworks,
            "downloadsActive": self.downloads.has_active(),
            "mirror": mirror,
            "sqlite": {
                "fts5": self.store.mirror.fts5_enabled(),
                "walBytes": wal_bytes,
            },
        })
    }

    /// Annotate every queued copy of an online track with its resolved stream spec.
    pub fn badge_track(&self, tid: i64, bd: i64, sr: i64, label: &str) {
        for ps in self.sessions.lock().values_mut() {
            for qt in ps.queue.iter_mut() {
                if tid_of(qt) == tid {
                    if bd != 0 {
                        qt["bitDepth"] = json!(bd);
                    }
                    if sr != 0 {
                        qt["sampleRate"] = json!(sr);
                    }
                    qt["audioBadge"] = json!(label);
                }
            }
        }
    }

    fn build_queue_payload(ps: &PlayerSession) -> Value {
        let keep = ["id", "kind", "source", "title", "artist", "album", "cover", "duration", "lossless", "qualityLabel"];
        json!({
            "ids": ps.queue.iter().take(500).filter(|t| t.get("id").is_some()).map(|t| t["id"].clone()).collect::<Vec<_>>(),
            "tracks": ps.queue.iter().take(300).filter(|t| t.get("id").is_some()).map(|t| {
                let mut m = Map::new();
                for k in keep {
                    if let Some(v) = t.get(k) {
                        m.insert(k.into(), v.clone());
                    }
                }
                Value::Object(m)
            }).collect::<Vec<_>>(),
            "index": ps.index, "volume": ps.volume, "repeat": ps.repeat, "shuffle": ps.shuffle, "quality": ps.quality,
        })
    }

    fn persist_queue(&self, ps: &mut PlayerSession) {
        ps.pending_io.persist_queue = true;
    }

    fn select_index(&self, ps: &mut PlayerSession, idx: i64, play: bool) {
        ps.transport_revision += 1;
        if ps.queue.is_empty() {
            ps.index = -1;
            ps.playing = false;
            ps.position_ms = 0;
            ps.duration_ms = 0;
            return;
        }
        ps.index = idx.clamp(0, ps.queue.len() as i64 - 1);
        let cur = ps.queue[ps.index as usize].clone();
        ps.position_ms = 0;
        ps.duration_ms = util::i(&cur, "duration", 0) * 1000;
        ps.state_time = util::now_f64();
        ps.playing = play;
        ps.play_revision += 1;
        ps.play_intent = "";
        self.persist_queue(ps);
        if play {
            let next_i = (ps.index + 1) as usize;
            if let Some(next_tr) = ps.queue.get(next_i) {
                let next_tid = tid_of(next_tr);
                if next_tid < 0 {
                    self.cache.prefetch_track_gentle(next_tid);
                }
            }
        }
    }

    fn attach_audiophile_meta(&self, track: Option<&Value>) -> Value {
        let Some(t) = track else { return Value::Null };
        let tid = tid_of(t);
        if tid >= 0 {
            return t.clone();
        }
        let Some(rec) = self.store.get_track_record(tid) else { return t.clone() };
        let mut out = t.clone();
        for k in ["rgTrackGain", "rgAlbumGain", "rgTrackPeak", "rgAlbumPeak", "lufs", "truePeakDb", "dr", "losslessCheck"] {
            if let Some(v) = rec.meta.get(k).filter(|v| !v.is_null()) {
                out[k] = v.clone();
            }
        }
        out
    }

    pub fn build_state(&self, slim: bool, session_key: &str, username: &str) -> Value {
        let ps = self.with_session(session_key, |ps| ps.clone());
        let now = self.attach_audiophile_meta(ps.current());
        let next = self.attach_audiophile_meta(ps.peek_next());
        let pos = ps.position();
        let dur = if ps.duration_ms != 0 { ps.duration_ms } else if now.is_object() { util::i(&now, "duration", 0) * 1000 } else { 0 };
        let summary = match self.store.mirror.summary(DEVICE_ID) {
            Value::Null => json!({"tracks": 0, "albums": 0}),
            s => s,
        };
        let eff = if !username.is_empty() { username.to_string() } else { ps.username.clone() };
        let role = if eff.is_empty() { "user".to_string() } else { self.auth.get_user_role(&eff) };
        let perms = if eff.is_empty() { Auth::default_permissions(false) } else { self.auth.get_user_permissions(&eff, Some(&role)) };
        let has_now = now.is_object();
        let mut out = json!({
            "personalRevision": self.store.personal_revision(&eff),
            "webPlayer": true, "username": eff, "role": role, "isAdmin": role == "admin", "permissions": perms,
            "clientSession": ps.session_key, "remoteSeekRevision": ps.transport_revision, "playRevision": ps.play_revision, "playIntent": ps.play_intent,
            "deviceName": if eff.is_empty() { "本机无损直放".to_string() } else { format!("👤 {eff} · 独立播放端") },
            "playing": ps.playing, "loading": false, "shuffle": ps.shuffle, "repeat": ps.repeat, "volume": ps.volume,
            "position": pos, "duration": dur, "speed": 1, "autoDj": ps.auto_dj, "quality": ps.quality,
            "requestedQuality": match ps.quality { 3 => "HI_RES_LOSSLESS", 0 => "LOSSLESS", _ => "HIGH" },
            "actualLevel": if has_now { util::or(util::or(util::s(&now, "audioBadge"), &util::s(&now, "audioFormat")), "无损直通") } else { "无损直通".into() },
            "audioSummary": if has_now { util::s(&now, "audioSummary") } else { String::new() },
            "revision": ps.queue_revision, "queueRevision": ps.queue_revision,
            "radioSession": ps.radio.as_ref().map_or("", |r| r.id.as_str()),
            "radioMode": ps.radio.as_ref().map_or("", |r| r.mode.as_str()),
            "filesRevision": self.store.files_revision.load(std::sync::atomic::Ordering::SeqCst).to_string(),
            "rawIndex": ps.index, "queueTotal": ps.queue.len(), "nowPlaying": now.clone(), "nextTrack": next,
            "scanStatus": self.store.scan_snapshot(), "librarySummary": summary,
            "sourcesCount": self.store.list_sources(true).iter().filter(|s| util::b(s, "enabled")).count(),
            "downloadsActive": self.downloads.has_active(), "downloadsRevision": self.downloads.revision().to_string(),
            "streamingStatus": self.hub.status_summary(),
            "centralRelay": if role == "admin" { self.central.get().map(|c| c.status()).unwrap_or(Value::Null) } else { Value::Null },
        });
        if slim {
            out["slim"] = json!(true);
            out["index"] = json!(if has_now { 0 } else { -1 });
            out["queue"] = if has_now { json!([now]) } else { json!([]) };
            out["queueOffset"] = json!(ps.index.max(0));
        } else {
            let n = ps.queue.len() as i64;
            let offset = if ps.index >= 0 { (ps.index - 20).min((n - 100).max(0)).max(0) } else { 0 };
            let slice: Vec<Value> = ps.queue.iter().skip(offset as usize).take(100).cloned().collect();
            let len = slice.len() as i64;
            out["slim"] = json!(false);
            out["queueOffset"] = json!(offset);
            out["queue"] = Value::Array(slice);
            out["index"] = json!(if offset <= ps.index && ps.index < offset + len { ps.index - offset } else { -1 });
        }
        out
    }

    pub fn hydrate_track(&self, item: &Value) -> Option<Value> {
        let raw = if item.is_object() { item.get("id").cloned().unwrap_or(Value::Null) } else { item.clone() };
        let tid = match &raw {
            Value::Number(n) => n.as_i64().or_else(|| n.as_f64().map(|f| f as i64))?,
            Value::String(s) => s.trim().parse().ok()?,
            Value::Bool(b) => *b as i64,
            _ => return None,
        };
        if tid < 0 {
            if let Some(mut rt) = self.store.mirror.playback_track(DEVICE_ID, tid) {
                rt["isLocal"] = json!(true);
                rt["streamUrl"] = json!(format!("/api/stream/{tid}"));
                return Some(rt);
            }
            if item.is_object() && util::b(item, "title") {
                let mut f = item.clone();
                f["id"] = json!(tid);
                f["isLocal"] = json!(true);
                f["streamUrl"] = json!(format!("/api/stream/{tid}"));
                return Some(f);
            }
            return None;
        }
        if tid > 0 {
            let plat = classify_online_track_id(tid).0;
            let src = match plat {
                "netease" => "网易云",
                "qobuz" => "Qobuz",
                _ => "TIDAL",
            };
            if item.is_object() && util::b(item, "title") {
                let mut o = item.clone();
                o["id"] = json!(tid);
                if !util::b(&o, "kind") {
                    o["kind"] = json!(plat);
                }
                if !util::b(&o, "source") {
                    o["source"] = json!(src);
                }
                o["isLocal"] = json!(false);
                o["streamUrl"] = json!(format!("/api/stream/{tid}"));
                return Some(o);
            }
            let info = match plat {
                "tidal" => self.hub.tidal_track_info(tid).ok(),
                "qobuz" => self.hub.qobuz_track_info(tid).ok(),
                _ => None,
            };
            return Some(info.unwrap_or_else(|| json!({
                "id": tid, "kind": plat, "source": src, "isLocal": false, "title": format!("{src} 曲目 {tid}"), "streamUrl": format!("/api/stream/{tid}"),
            })));
        }
        None
    }

    pub fn mobile_library(&self, known_rev: &str, delta: bool) -> MobileLibrary {
        let sources = self.store.list_sources(true);
        let std_n = sources.iter().filter(|s| util::b(s, "enabled") && util::s(s, "libraryType") != "classical").count();
        let cls_n = sources.iter().filter(|s| util::b(s, "enabled") && util::s(s, "libraryType") == "classical").count();
        let Some(entry) = self.store.mirror_entry() else {
            return MobileLibrary::Small(json!({"revision": "empty", "standardSources": std_n, "classicalSources": cls_n, "tracks": [], "playlists": {}}));
        };
        let dir = self.store.data_dir.join("mobile-history");
        let key = format!("{}|{std_n}|{cls_n}", entry.rev);
        let snapshot = {
            let mut cache = self.mobile_cache.lock();
            if cache.as_ref().is_none_or(|(k,_)| k != &key) {
                *cache = None;
                let built = mobile_delta::Snapshot::build(self,&entry,std_n,cls_n,&dir);
                *cache = Some((key, Arc::new(built)));
                util::trim_heap();
            }
            cache.as_ref().unwrap().1.clone()
        };
        snapshot.reply(&dir,known_rev,delta,std_n,cls_n)
    }

    fn mobile_track(entry: &crate::mirror::Entry, t: &crate::mirror::MTrack, orig_fields: Option<&(String, String, String)>, folder: Option<&String>, covers: &HashMap<String,String>) -> Value {
        let mut m = Map::new();
        m.insert("id".into(), json!(t.id));
        m.insert("title".into(), json!(t.title));
        m.insert("artist".into(), json!(t.artist));
        m.insert("album".into(), json!(t.album));
        let token = crate::mirror::album_artwork_token(&entry.art_secret,t);
        let version = covers.get(&token).map(|v|format!("?v={v}")).unwrap_or_default();
        m.insert("cover".into(), json!(format!("/artwork/m/{token}.jpg{version}")));
        m.insert("duration".into(), json!(t.duration));
        m.insert("lossless".into(), json!(t.lossless));
        m.insert("classical".into(), json!(t.classical == 1));
        let mut put = |k: &str, v: &str| {
            if !v.is_empty() {
                m.insert(k.into(), json!(v));
            }
        };
        put("album_artist", &t.album_artist);
        put("genre", &t.genre);
        put("country", &t.country);
        put("year", &t.year);
        if t.track_number > 0 {
            m.insert("track_number".into(), json!(t.track_number.to_string()));
        }
        if t.disc_number > 0 {
            m.insert("disc_number".into(), json!(t.disc_number.to_string()));
        }
        if !t.audio_format.is_empty() {
            m.insert("codec".into(), json!(t.audio_format));
        }
        for (k, v) in [("sampleRate", t.sample_rate), ("bitDepth", t.bit_depth), ("bitrate", t.bitrate)] {
            if v > 0 {
                m.insert(k.into(), json!(v));
            }
        }
        if !t.lyrics.is_empty() && t.lyrics != "none" {
            m.insert("hasLyrics".into(), json!(true));
        }
        for (src, dst) in [(&t.composer, "composer"), (&t.work, "work"), (&t.part, "part"), (&t.conductor, "conductor"), (&t.ensemble, "ensemble"), (&t.disc_subtitle, "disc_subtitle")] {
            if !src.is_empty() {
                m.insert(dst.into(), json!(src));
            }
        }
        if !t.orig_names.is_empty() {
            m.insert("origNames".into(), json!(t.orig_names));
        }
        if let Some((ot, oa, oalb)) = orig_fields {
            if !ot.is_empty() {
                m.insert("origTitle".into(), json!(ot));
            }
            if !oa.is_empty() {
                m.insert("origArtist".into(), json!(oa));
            }
            if !oalb.is_empty() {
                m.insert("origAlbum".into(), json!(oalb));
            }
        }
        if let Some(f) = folder.filter(|s| !s.is_empty()) {
            m.insert("folder".into(), json!(f));
        }
        if t.is_cue {
            m.insert("isCue".into(), json!(true));
        }
        let mut py_parts: Vec<String> = Vec::new();
        for f in [&t.title, &t.artist, &t.album, &t.album_artist] {
            if crate::text::has_han(f) {
                let p = crate::text::pinyin_terms(f);
                if !p.is_empty() {
                    py_parts.push(p);
                }
            }
        }
        if !py_parts.is_empty() {
            m.insert("pinyin".into(), json!(py_parts.join(" ")));
        }
        Value::Object(m)
    }

    pub fn platform_perm_key(plat: &str) -> &'static str {
        match plat.trim().to_lowercase().as_str() {
            "tidal" => "allowTidal",
            "qobuz" => "allowQobuz",
            "netease" => "allowNetease",
            _ => "",
        }
    }

    // ------------------------------------------------------------------ control dispatch

    pub fn handle_control(self: &Arc<Self>, body: &Value, session_key: &str, username: &str, is_admin: bool, permissions: Option<&Map<String, Value>>) -> ApiResult<Value> {
        let op = util::st(body, "op");
        let expected = util::st(body, "expectedUsername");
        if !expected.is_empty() && expected.to_lowercase() != username.trim().to_lowercase() {
            return util::fail(409, "登录账号已切换，请刷新");
        }
        let slim = util::b(body, "slim");
        let skey = if session_key.is_empty() { DEFAULT_SESSION_KEY } else { session_key };
        let perms: Map<String, Value> = match permissions {
            Some(p) => p.clone(),
            None if is_admin => Auth::default_permissions(true),
            None => self.auth.get_user_permissions(username, Some("user")),
        };
        let perm = |k: &str| perms.get(k).map(util::truthy).unwrap_or(false);
        if !is_admin {
            if ADMIN_ONLY_OPS.contains(&op.as_str()) {
                return util::fail(403, "仅管理员可执行此后台管理操作");
            }
            if op == "streaming-auth" && util::or(util::st(body, "action"), "status") != "status" {
                return util::fail(403, "仅管理员可修改流媒体账号与代理设置");
            }
            if op == "ai-config" && util::b(body, "save") {
                return util::fail(403, "仅管理员可修改 AI 大模型配置");
            }
            if op == "ai" && !perm("allowAi") {
                return util::fail(403, "当前账号未获云端 AI 授权，请联系管理员开启或在本地自定义配置");
            }
            if (op == "files" || op == "file-directory") && !perm("allowCloudLibrary") {
                return util::fail(403, "当前账号未获授权浏览存储目录");
            }
            if op == "download" {
                if !perm("allowDownload") {
                    return util::fail(403, "当前账号未获授权执行下载操作");
                }
                let src = util::st(body, "source").to_lowercase();
                let pk = Self::platform_perm_key(&src);
                if !pk.is_empty() && !perm(pk) {
                    return util::fail(403, format!("当前账号未获授权下载 {} 音源", src.to_uppercase()));
                }
            }
            if op == "downloads" {
                let act = util::or(util::st(body, "action"), "list");
                if !perm("allowDownload") {
                    return util::fail(403, "当前账号未获授权访问下载管理");
                }
                if act == "settings" || act == "parallel" {
                    return util::fail(403, "仅管理员可修改服务器下载落盘与并发配置");
                }
            }
            if !perm("allowCloudLibrary") && (op=="profile-sync"
                || (op=="listening-stats" && util::i(body, "trackId", util::i(body,"id",0)) < 0)
                || (op=="library" && matches!(util::st(body,"action").as_str(),
                    "personal-home" | "personal-radio" | "personal-profile" | "personal-seen" | "personal-preference" | "personal-tuning" | "track-versions" | "preferred-version" | "local-favorite" | "smart-playlists" | "smart-playlist-tracks"))) {
                return util::fail(403, "当前账号未获授权使用云端曲库");
            }
            if op == "library" {
                let act = util::s(body, "action");
                if ADMIN_ONLY_LIBRARY.contains(&act.as_str()) {
                    return util::fail(403, "仅管理员可执行曲库整理操作");
                }
                if act.starts_with("tidal-") && !perm("allowTidal") {
                    return util::fail(403, "当前账号未获授权访问 TIDAL 网络源");
                }
                if act.starts_with("qobuz-") && !perm("allowQobuz") {
                    return util::fail(403, "当前账号未获授权访问 Qobuz 网络源");
                }
                if act.starts_with("netease-") && !perm("allowNetease") {
                    return util::fail(403, "当前账号未获授权访问网易云音乐网络源");
                }
                if (act == "lyrics-translate" || (act == "listening-guide" && util::b(body, "generate"))) && !perm("allowAi") {
                    return util::fail(403, "当前账号未获云端 AI 授权，请联系管理员开启");
                }
            }
        }
        let bad = |e: ApiError| ApiError::bad(e.message);
        match op.as_str() {
            "web-users" => return self.web_users(body, username),
            "sources" => return self.handle_sources(body),
            "library-scan" => return Ok(self.store.start_scan(&util::s(body, "sourceId"), util::b(body, "full"))),
            "library" => {
                let act = util::s(body, "action");
                if act == "mood-playlist" {
                    return self.generate_mood_playlist(
                        body, username,
                        is_admin || perm("allowAi"),
                        is_admin || perm("allowCloudLibrary"),
                        is_admin || perm("allowNetease"),
                        is_admin || perm("allowTidal"),
                        is_admin || perm("allowQobuz"),
                    );
                }
                if act == "listening-guide" && !util::b(body, "generate") && !util::b(body, "job") {
                    // Tell the page whether it may offer "generate" (players report the same field).
                    let mut res = self.handle_library(body, skey, username, is_admin)?;
                    if let Some(m) = res.as_object_mut() {
                        m.insert("canGenerate".into(), json!(is_admin || perm("allowAi")));
                    }
                    return Ok(res);
                }
                return self.handle_library(body, skey, username, is_admin);
            }
            "queue" => return Ok(self.queue_page(body, skey)),
            "files" => return Ok(self.store.list_roots_for_explorer()),
            "file-ops" => {
                let res = self.store.file_ops(body)?;
                let act = util::st(body, "action");
                if ["mkdir", "rename", "move", "delete", "write-text"].contains(&act.as_str()) {
                    self.logs.add("INFO", "files", &format!("文件管理操作 ({act}) root={}", util::s(body, "root")), username);
                }
                return Ok(res);
            }
            "file-directory" => {
                return self.store.browse_directory(&util::s(body, "root"), &util::s(body, "path"), &util::s(body, "preview"), &util::s(body, "name"), util::i(body, "id", 0))
            }
            "central-relay" => {
                let c = self.central.get().ok_or_else(|| ApiError::internal("云中枢桥接器未初始化"))?;
                return match util::or(util::s(body, "action"), "status").as_str() {
                    "status" => Ok(c.status()),
                    "login" => c
                        .login(
                            &util::s(body, "username"),
                            &util::s(body, "password"),
                            &util::or(util::s(body, "deviceName"), "家庭无损音乐服务器"),
                            &util::or(util::s(body, "origin"), "https://music.5ifly.art"),
                        )
                        .map_err(bad),
                    "disconnect" => Ok(c.disconnect()),
                    a => util::fail(400, format!("未知 central-relay 操作: {a}")),
                };
            }
            "mcp-config" => {
                if util::b(body, "rotate") {
                    let t = util::token_urlsafe(24);
                    self.store.set_kv("mcp_api_token", &t);
                    *self.mcp_token.lock() = t;
                }
                if util::b(body, "rotateReadonly") {
                    let rt = format!("ro_{}", util::token_urlsafe(24));
                    self.store.set_kv("mcp_readonly_api_token", &rt);
                    *self.mcp_readonly_token.lock() = rt;
                }
                let tools = crate::mcp::tools();
                let resources = crate::mcp::resources();
                return Ok(json!({
                    "token": *self.mcp_token.lock(),
                    "readonlyToken": *self.mcp_readonly_token.lock(),
                    "toolsCount": tools.len(),
                    "resourcesCount": resources.len(),
                    "tools": tools.iter().map(|t| t["name"].clone()).collect::<Vec<_>>(),
                }));
            }
            "streaming-auth" => return self.streaming_auth(body),
            "download" => return self.downloads.enqueue_request(body).map_err(bad),
            "downloads" => return self.downloads.handle_action(body).map_err(bad),
            "ai-config" => {
                let allowed = is_admin || perm("allowAi");
                if !allowed {
                    return Ok(json!({
                        "configured": false,
                        "allowed": false,
                        "managed": true,
                        "provider": "",
                        "model": "",
                        "hasKey": false,
                    }));
                }
                let mut c = self.ai.handle_config(body);
                c["allowed"] = json!(true);
                if !is_admin {
                    if let Some(m) = c.as_object_mut() {
                        m.remove("endpoint");
                    }
                }
                return Ok(c);
            }
            "ai" => {
                if !is_admin && body.get("testConfig").is_some() {
                    let mut safe = body.clone();
                    if let Some(m) = safe.as_object_mut() {
                        m.remove("testConfig");
                    }
                    return self.ai.call(&safe);
                }
                return self.ai.call(body);
            }
            "client-sync" => return Ok(self.client_sync(body, skey, username)),
            "handoff" => return self.handoff(body, skey, username),
            "dlna" => return self.handle_dlna(body, username, is_admin, permissions),
            "share-link" => return self.handle_share_link(body, username, is_admin, permissions),
            "zones" => return self.handle_zones(body, skey, username, is_admin, permissions),
            "peq" => return services::peq_handle(&self.store, Some(&self.ai), body, username),
            "listening-stats" => {
                if util::or(util::st(body, "action"), "get").to_lowercase() == "record" {
                    return self.store.record_listening(username, body);
                }
                let target_user = if is_admin { util::or(util::st(body, "username"), username) } else { username.to_string() };
                return Ok(self.store.get_listening_stats(util::i(body, "days", 30), &target_user));
            }
            "profile-sync" => {
                return self.store.sync_profile(
                    util::as_arr(body.get("favoritesAdd")),
                    util::as_arr(body.get("favoritesRemove")),
                    body.get("playlists"),
                    util::as_arr(body.get("playlistsDelete")),
                    util::as_arr(body.get("history")),
                    &util::s(body, "device"),
                    username,
                )
            }
            _ => {}
        }
        // Transport & queue mutations (isolated per browser session).
        let early = self.with_session(skey, |ps| -> ApiResult<Option<Value>> {
            let transport = matches!(op.as_str(), "pause" | "resume" | "toggle" | "seek" | "next" | "previous");
            if (transport || matches!(op.as_str(), "play" | "remove" | "move" | "clear" | "clear-upcoming"))
                && body.get("revision").or_else(|| body.get("queueRevision")).is_some_and(|v| !v.is_null() && util::py_int(v, -1) != ps.queue_revision)
            {
                return util::fail(409, "队列已在其他设备更新，请刷新后重试");
            }
            if transport
                && (body.get("expectedTrackId").is_some_and(|tid| ps.current().map(tid_of) != Some(util::py_int(tid, 0)))
                    || body.get("expectedIndex").is_some_and(|i| util::py_int(i, -1) != ps.index))
            {
                return util::fail(409, "播放曲目已切换，请刷新后重试");
            }
            match op.as_str() {
                "pause" | "resume" | "toggle" => {
                    let play = match op.as_str() {
                        "pause" => false,
                        "resume" => true,
                        _ => !ps.playing,
                    };
                    if ps.index < 0 && !ps.queue.is_empty() && play {
                        self.select_index(ps, 0, true);
                    } else if ps.index >= 0 && play != ps.playing {
                        ps.position_ms = ps.position();
                        ps.state_time = util::now_f64();
                        ps.playing = play;
                        ps.transport_revision += 1;
                    }
                }
                "play" => {
                    let idx = util::py_int(body.get("index").unwrap_or(&json!(0)), 0);
                    let target = idx.saturating_add(util::py_int(&body["offset"], 0));
                    if target < 0 || target >= ps.queue.len() as i64 {
                        return util::fail(409, "队列项不存在，请刷新后重试");
                    }
                    let previous = ps.current().map(tid_of);
                    self.select_index(ps, target, true);
                    ps.note_selection(previous, body);
                }
                "next" => {
                    if !ps.queue.is_empty() {
                        if ps.index + 1 < ps.queue.len() as i64 {
                            self.select_index(ps, ps.index + 1, true);
                        } else if ps.repeat == 1 {
                            self.select_index(ps, 0, true);
                        } else {
                            ps.position_ms = ps.duration_ms;
                            ps.playing = false;
                            ps.transport_revision += 1;
                        }
                    }
                }
                "previous" => {
                    if !ps.queue.is_empty() {
                        if ps.position() > 4000 {
                            ps.transport_revision += 1;
                            ps.play_revision += 1;
                            ps.play_intent = "replay";
                            ps.position_ms = 0;
                            ps.state_time = util::now_f64();
                        } else if ps.index > 0 {
                            self.select_index(ps, ps.index - 1, true);
                        } else {
                            let t = if ps.repeat == 1 { ps.queue.len() as i64 - 1 } else { 0 };
                            self.select_index(ps, t, true);
                        }
                    }
                }
                "seek" => {
                    ps.transport_revision += 1;
                    let mut ms = util::py_int(body.get("ms").unwrap_or(&json!(0)), 0).max(0);
                    if ps.duration_ms > 0 {
                        ms = ms.min(ps.duration_ms);
                    }
                    ps.position_ms = ms;
                    ps.state_time = util::now_f64();
                }
                "volume" => {
                    ps.volume = util::py_int(body.get("value").unwrap_or(&json!(ps.volume)), ps.volume).clamp(0, 100);
                    self.persist_queue(ps);
                }
                "shuffle" => {
                    ps.radio = None;
                    ps.station_stopped = false;
                    ps.shuffle = !ps.shuffle;
                    if !ps.queue.is_empty() {
                        let cur = ps.current().cloned();
                        if ps.shuffle {
                            ps.unshuffled = ps.queue.clone();
                            let idx = ps.index;
                            let mut rest: Vec<Value> = ps.queue.iter().enumerate().filter(|(i, _)| *i as i64 != idx).map(|(_, t)| t.clone()).collect();
                            rest.shuffle(&mut rand::thread_rng());
                            match cur {
                                Some(c) => {
                                    ps.queue = std::iter::once(c).chain(rest).collect();
                                    ps.index = 0;
                                }
                                None => {
                                    ps.queue = rest;
                                    ps.index = -1;
                                }
                            }
                        } else if !ps.unshuffled.is_empty() {
                            ps.queue = ps.unshuffled.clone();
                            if let Some(c) = cur {
                                if let Some(i) = ps.queue.iter().position(|t| t["id"] == c["id"]) {
                                    ps.index = i as i64;
                                }
                            }
                        }
                        ps.queue_revision += 1;
                    }
                    self.persist_queue(ps);
                }
                "repeat" => {
                    ps.radio = None;
                    ps.station_stopped = false;
                    ps.repeat = (ps.repeat + 1) % 3;
                    self.persist_queue(ps);
                }
                "auto-dj" => {
                    ps.station_stopped = false;
                    ps.auto_dj = match body.get("enabled").and_then(Value::as_bool) {
                        Some(v) => v,
                        None => !ps.auto_dj,
                    };
                    self.persist_queue(ps);
                }
                "clear-upcoming" => {
                    ps.station_stopped |= ps.radio.take().is_some();
                    let keep = (ps.index + 1).max(0) as usize;
                    if ps.queue.len() > keep {
                        ps.queue.truncate(keep);
                        ps.unshuffled = ps.queue.clone();
                        ps.queue_revision += 1;
                        self.persist_queue(ps);
                    }
                }
                "clear" => {
                    ps.transport_revision += 1;
                    ps.radio = None;
                    ps.station_stopped = false;
                    ps.queue.clear();
                    ps.unshuffled.clear();
                    ps.index = -1;
                    ps.playing = false;
                    ps.position_ms = 0;
                    ps.duration_ms = 0;
                    ps.queue_revision += 1;
                    self.persist_queue(ps);
                }
                "remove" => {
                    let idx = util::py_int(body.get("index").unwrap_or(&json!(-1)), -1);
                    if idx < 0 || idx >= ps.queue.len() as i64 {
                        return util::fail(409, "队列项不存在，请刷新后重试");
                    }
                    let removed = ps.queue.remove(idx as usize);
                    if let Some(i) = ps.unshuffled.iter().position(|t| t["id"] == removed["id"]) {
                        ps.unshuffled.remove(i);
                    }
                    if ps.queue.is_empty() {
                        ps.radio = None;
                        ps.station_stopped = false;
                        ps.transport_revision += 1;
                        ps.position_ms = 0;
                        ps.duration_ms = 0;
                        ps.index = -1;
                        ps.playing = false;
                    } else if idx < ps.index {
                        ps.index -= 1;
                    } else if idx == ps.index {
                        let play = ps.playing;
                        self.select_index(ps, idx.min(ps.queue.len() as i64 - 1), play);
                        ps.play_intent = "auto";
                    }
                    ps.queue_revision += 1;
                    self.persist_queue(ps);
                }
                "move" => {
                    let (s, d) = (util::py_int(body.get("from").or_else(|| body.get("index")).unwrap_or(&json!(-1)), -1), util::py_int(body.get("to").unwrap_or(&json!(-1)), -1));
                    let n = ps.queue.len() as i64;
                    if s < 0 || s >= n || d < 0 || d >= n {
                        return util::fail(409, "队列项不存在，请刷新后重试");
                    }
                    if s != d {
                        let item = ps.queue.remove(s as usize);
                        ps.queue.insert(d as usize, item);
                        // An id may occur more than once. Follow the playing occurrence.
                        ps.index = match ps.index {
                            i if i == s => d,
                            i if s < i && i <= d => i - 1,
                            i if d <= i && i < s => i + 1,
                            i => i,
                        };
                        ps.queue_revision += 1;
                        self.persist_queue(ps);
                    }
                }
                "add" => {
                    let raw: Vec<Value> = match body.get("tracks").filter(|v| util::truthy(v)) {
                        Some(Value::Array(a)) => a.clone(),
                        Some(other) => vec![other.clone()],
                        None => match body.get("ids") {
                            Some(Value::Array(a)) => a.clone(),
                            _ => vec![body.get("track").filter(|v| util::truthy(v)).or(body.get("id")).cloned().unwrap_or(Value::Null)],
                        },
                    };
                    let play_next = util::b(body, "next");
                    let added: Vec<Value> = raw.iter().filter(|x| !x.is_null()).filter_map(|x| self.hydrate_track(x)).collect();
                    if !added.is_empty() {
                        let was_empty = ps.queue.is_empty();
                        if play_next && ps.index >= 0 && (ps.index as usize) < ps.queue.len() {
                            for (o, tr) in added.into_iter().enumerate() {
                                ps.queue.insert(ps.index as usize + 1 + o, tr);
                            }
                        } else {
                            ps.queue.extend(added);
                        }
                        ps.queue_revision += 1;
                        if was_empty {
                            self.select_index(ps, 0, true);
                        } else {
                            self.persist_queue(ps);
                        }
                    }
                }
                "tracks" => {
                    let raw: Vec<Value> = match body.get("tracks").filter(|v| util::truthy(v)) {
                        Some(Value::Array(a)) => a.clone(),
                        _ => util::as_arr(body.get("ids")).to_vec(),
                    };
                    let hydrated: Vec<Value> = raw.iter().filter(|x| !x.is_null()).filter_map(|x| self.hydrate_track(x)).collect();
                    if hydrated.is_empty() {
                        return util::fail(400, "没有可播放的曲目");
                    }
                    let mode = util::or(util::s(body, "mode"), "play").to_lowercase();
                    if mode == "play" {
                        ps.radio = None;
                        ps.station_stopped = false;
                        let start = util::py_int(body.get("index").unwrap_or(&json!(0)), 0).clamp(0, hydrated.len() as i64 - 1);
                        let shuffle = util::b(body, "shuffle");
                        let previous = ps.current().map(tid_of);
                        ps.unshuffled = hydrated.clone();
                        if shuffle {
                            ps.shuffle = true;
                            let picked = hydrated[start as usize].clone();
                            let mut rest: Vec<Value> = hydrated.iter().filter(|t| t["id"] != picked["id"]).cloned().collect();
                            rest.shuffle(&mut rand::thread_rng());
                            ps.queue = std::iter::once(picked).chain(rest).collect();
                            ps.queue_revision += 1;
                            self.select_index(ps, 0, true);
                        } else {
                            ps.shuffle = false;
                            ps.queue = hydrated;
                            ps.queue_revision += 1;
                            self.select_index(ps, start, true);
                        }
                        ps.note_selection(previous, body);
                        let pos = util::py_int(body.get("position").unwrap_or(&json!(0)), 0);
                        if pos > 0 {
                            ps.position_ms = pos;
                            ps.state_time = util::now_f64();
                        }
                    } else {
                        let play_next = mode == "next";
                        let was_empty = ps.queue.is_empty();
                        if play_next && ps.index >= 0 && (ps.index as usize) < ps.queue.len() {
                            for (o, tr) in hydrated.into_iter().enumerate() {
                                ps.queue.insert(ps.index as usize + 1 + o, tr);
                            }
                        } else {
                            ps.queue.extend(hydrated);
                        }
                        ps.queue_revision += 1;
                        if was_empty {
                            self.select_index(ps, 0, true);
                        } else {
                            self.persist_queue(ps);
                        }
                    }
                }
                "quality" => {
                    if let Some(q) = body.get("value").map(|v| util::py_int(v, -1)).or(Some(ps.quality)) {
                        if (0..=3).contains(&q) {
                            ps.quality = q;
                            self.persist_queue(ps);
                        }
                    }
                }
                "warm-next" => {
                    let tid = util::i(body, "id", 0);
                    let q = util::py_int(body.get("quality").unwrap_or(&json!(ps.quality)), 0);
                    if tid < 0 {
                        let ua = util::st(body, "_ua");
                        let https = body.get("_https").and_then(Value::as_bool).unwrap_or(false);
                        self.cache.warm_track_async(tid, q, ua, https);
                    }
                    return Ok(Some(json!({"ok": true})));
                }
                _ => return util::fail(400, format!("不支持的控制指令: {op}")),
            }
            Ok(None)
        })?;
        if let Some(v) = early {
            return Ok(v);
        }
        Ok(self.build_state(slim, skey, username))
    }

    fn web_users(&self, body: &Value, username: &str) -> ApiResult<Value> {
        let me = username.trim().to_lowercase();
        let lists = |extra: Value| {
            let mut v = extra;
            v["users"] = json!(self.auth.list_users());
            v["usersDetailed"] = json!(self.auth.list_users_detailed());
            v
        };
        match util::or(util::s(body, "action"), "list").as_str() {
            "list" => Ok(json!({"users": self.auth.list_users(), "usersDetailed": self.auth.list_users_detailed(), "sessions": self.auth.list_sessions(), "currentUser": username})),
            "create" => {
                let role = body.get("role").filter(|r| !r.is_null()).map(util::py_str).filter(|r| !r.trim().is_empty());
                let perms = body.get("permissions").filter(|p| p.is_object());
                let created = self.auth.upsert_user(&util::s(body, "username"), &util::s(body, "password"), role.as_deref(), perms)?;
                Ok(lists(json!({"ok": true, "username": created})))
            }
            "set-role" => {
                let target = util::st(body, "username").to_lowercase();
                let role = util::st(body, "role").to_lowercase();
                if target == me && role != "admin" {
                    return util::fail(400, "不能取消当前登录账号的管理员权限");
                }
                let r = self.auth.set_user_role(&target, &role)?;
                Ok(lists(json!({"ok": true, "username": target, "role": r})))
            }
            "delete" => {
                let target = util::st(body, "username").to_lowercase();
                if !target.is_empty() && target == me {
                    return util::fail(400, "不能删除当前正在登录的账号");
                }
                if self.auth.delete_user(&target)? {
                    self.store.retire_personal_account(&target)?;
                }
                self.relay.evict_user_devices(&target);
                Ok(lists(json!({"ok": true})))
            }
            a => util::fail(400, format!("未知 web-users 操作: {a}")),
        }
    }

    fn queue_page(&self, body: &Value, skey: &str) -> Value {
        self.with_session(skey, |ps| {
            let total = ps.queue.len() as i64;
            let limit = util::py_int(body.get("limit").unwrap_or(&json!(100)), 100).clamp(1, 300);
            let offset = if util::b(body, "aroundCurrent") && ps.index >= 0 {
                (ps.index - limit / 3).min((total - limit).max(0)).max(0)
            } else {
                util::py_int(body.get("offset").unwrap_or(&json!(0)), 0).min(total.max(0)).max(0)
            };
            let items: Vec<Value> = ps.queue.iter().skip(offset as usize).take(limit as usize).cloned().collect();
            let n = items.len() as i64;
            json!({"revision": ps.queue_revision, "offset": offset, "total": total, "index": ps.index, "hasPrev": offset > 0, "hasMore": offset + n < total, "items": items})
        })
    }

    fn handle_sources(&self, body: &Value) -> ApiResult<Value> {
        let bad = |e: ApiError| ApiError::bad(e.message);
        match util::or(util::s(body, "action"), "list").as_str() {
            "list" => Ok(json!({
                "sources": self.store.list_sources(true),
                "webdavConnections": self.store.list_webdav_connections(true),
                "scan": self.store.scan_snapshot(),
            })),
            "webdav-list" | "webdav_list" => Ok(json!({
                "ok": true,
                "webdavConnections": self.store.list_webdav_connections(true),
            })),
            "webdav-test" | "webdav_test" => self.store.test_webdav_connection(body).map_err(bad),
            "webdav-browse" | "webdav_browse" => self.store.browse_webdav_connection(body).map_err(bad),
            "webdav-save" | "webdav_save" => self.store.save_webdav_connection(body).map_err(bad),
            "webdav-delete" | "webdav_delete" => self.store.delete_webdav_connection(&util::s(body, "id")).map_err(bad),
            "test" => self.store.test_source_config(&util::or(util::s(body, "kind"), "webdav"), body.get("config").unwrap_or(&json!({})), &util::s(body, "id")).map_err(bad),
            "save" => {
                let mut res = self.store.save_source(body).map_err(bad)?;
                let id = util::s(&res, "id");
                let enabled = self.store.get_source_raw(&id).map(|s| s.enabled).unwrap_or(true);
                if util::b_or(body, "scanNow", true) && enabled {
                    // The source's settings may have moved its root: walk everything.
                    self.store.start_scan(&id, true);
                }
                res["scan"] = self.store.scan_snapshot();
                Ok(res)
            }
            a @ ("toggle" | "set-enabled" | "enable" | "disable") => {
                let sid = util::s(body, "id");
                if sid.is_empty() {
                    return util::fail(400, "缺少音源 ID");
                }
                let state = match a {
                    "enable" => true,
                    "disable" => false,
                    _ if body.get("enabled").is_some() => util::b(body, "enabled"),
                    _ => !self.store.get_source_raw(&sid).ok_or_else(|| ApiError::bad(format!("音源不存在: {sid}")))?.enabled,
                };
                self.store.set_source_enabled(&sid, state).map_err(bad)
            }
            "delete" => {
                let sid = util::s(body, "id");
                if sid.is_empty() {
                    return util::fail(400, "缺少音源 ID");
                }
                self.store.delete_source(&sid)
            }
            "scan" => Ok(self.store.start_scan(&util::s(body, "id"), util::b(body, "full"))),
            "refresh-paths" | "refresh_paths" => {
                let paths: Vec<String> = util::as_arr(body.get("paths"))
                    .iter()
                    .map(util::py_str)
                    .filter(|s| !s.trim().is_empty())
                    .collect();
                let track_ids: Vec<i64> = util::as_arr(body.get("trackIds").or_else(|| body.get("track_ids")))
                    .iter()
                    .map(|v| util::py_int(v, 0))
                    .filter(|&id| id != 0)
                    .collect();
                let probe_tags = body.get("probeTags").or_else(|| body.get("probe_tags")).map(util::truthy).unwrap_or(true);
                self.store.refresh_paths(&util::s(body, "id"), &paths, &track_ids, probe_tags)
            }
            a => util::fail(400, format!("未知 sources 操作: {a}")),
        }
    }

    fn streaming_auth(&self, body: &Value) -> ApiResult<Value> {
        let hub = &self.hub;
        let act = util::or(util::st(body, "action"), "status");
        let r: ApiResult<Value> = (|| match act.as_str() {
            "status" => Ok(hub.status_summary()),
            "save-proxy" => {
                let cfg = hub.save_proxy_config(util::b(body, "enabled"), &util::s(body, "url"), body.get("scopes"))?;
                Ok(json!({"proxy": cfg, "status": hub.status_summary()}))
            }
            "test-proxy" => hub.test_proxy(&util::s(body, "url"), util::b_or(body, "enabled", true), body.get("scopes")),
            "tidal-device-start" => hub.tidal_device_start(),
            "tidal-device-poll" => {
                let mut r = hub.tidal_device_poll()?;
                if !util::b(&r, "pending") {
                    r["resumedDownloads"] = json!(self.downloads.on_platform_reauthenticated("tidal"));
                }
                Ok(r)
            }
            "tidal-token" => {
                let st = hub.tidal_login_token(&util::s(body, "accessToken"), &util::s(body, "refreshToken"))?;
                Ok(json!({"status": st, "resumedDownloads": self.downloads.on_platform_reauthenticated("tidal")}))
            }
            "tidal-logout" => Ok(json!({"status": hub.tidal_logout()})),
            "qobuz-oauth-url" => hub.qobuz_oauth_url(),
            "qobuz-login" => {
                let st = hub.qobuz_login(&util::s(body, "email"), &util::s(body, "password"), &util::s(body, "token"), &util::s(body, "userId"))?;
                Ok(json!({
                    "status": st,
                    "addedCount": st.get("addedCount").cloned().unwrap_or(json!(0)),
                    "updatedCount": st.get("updatedCount").cloned().unwrap_or(json!(0)),
                    "importedNames": st.get("importedNames").cloned().unwrap_or(json!([])),
                    "partialErrors": st.get("partialErrors").cloned().unwrap_or(json!([])),
                    "resumedDownloads": self.downloads.on_platform_reauthenticated("qobuz"),
                }))
            }
            "qobuz-set-disabled" => hub.qobuz_set_disabled(&util::st(body, "accountId"),
                body["disabled"].as_bool().ok_or_else(|| ApiError::bad("缺少停用状态"))?),
            "qobuz-account-status" => hub.qobuz_account_status(&util::st(body, "accountId")),
            "qobuz-remove" => Ok(json!({"status": hub.qobuz_remove_account(&util::s(body, "accountId"))})),
            "qobuz-logout" => Ok(json!({"status": hub.qobuz_logout()})),
            "netease-qr-start" => hub.netease_qr_start(),
            "netease-qr-poll" => {
                let mut r = hub.netease_qr_poll()?;
                if !util::b(&r, "pending") {
                    r["resumedDownloads"] = json!(self.downloads.on_platform_reauthenticated("netease"));
                }
                Ok(r)
            }
            "netease-cookie" => {
                let mut r = hub.netease_login_cookie(&util::s(body, "cookie"))?;
                r["resumedDownloads"] = json!(self.downloads.on_platform_reauthenticated("netease"));
                Ok(r)
            }
            "netease-logout" => Ok(json!({"status": hub.netease_logout()})),
            _ => Err(ApiError::new(0, "")),
        })();
        match r {
            Err(e) if e.status == 0 => util::fail(400, format!("未知流媒体认证操作: {act}")),
            Err(e) => util::fail(400, e.message),
            ok => ok,
        }
    }

    fn client_sync(&self, body: &Value, skey: &str, username: &str) -> Value {
        self.with_session(skey, |ps| {
            // A delayed progress/ended event for the *same* song must not undo a
            // newer seek, pause, repeat or cross-device transfer.
            if body.get("remoteSeekRevision").and_then(Value::as_u64).is_some_and(|r| r != ps.transport_revision) {
                return;
            }
            let cur_id = ps.current().map(tid_of);
            if cur_id.is_none() && body.get("trackId").is_some() {
                return;
            }
            if let (Some(cid), Some(t)) = (cur_id, body.get("trackId").filter(|v| !v.is_null())) {
                if util::py_int(t, 0) != cid {
                    return;
                }
            }
            if body.get("duration").is_some() && util::i(body, "duration", 0) > 0 {
                ps.duration_ms = util::i(body, "duration", 0);
                let dur = ps.duration_ms;
                let idx = ps.index;
                if idx >= 0 {
                    if let Some(c) = ps.queue.get_mut(idx as usize) {
                        if !util::b(c, "duration") {
                            c["duration"] = json!(util::py_round(dur as f64 / 1000.0));
                        }
                    }
                }
            }
            if body.get("position").is_some() {
                ps.position_ms = util::i(body, "position", 0).max(0);
                ps.state_time = util::now_f64();
            }
            if let Some(Value::Bool(p)) = body.get("playing") {
                ps.playing = *p;
                if *p && cur_id.is_some() {
                    self.store.note_playback();
                }
                ps.state_time = util::now_f64();
            }
            if util::b(body, "ended") && !ps.queue.is_empty() && ps.index >= 0 {
                if ps.repeat == 2 {
                    ps.play_revision += 1;
                    ps.transport_revision += 1;
                    ps.position_ms = 0;
                    ps.state_time = util::now_f64();
                    ps.playing = true;
                } else if ps.index + 1 < ps.queue.len() as i64 {
                    self.select_index(ps, ps.index + 1, true);
                } else if ps.repeat == 1 {
                    self.select_index(ps, 0, true);
                } else if ps.auto_dj && ps.radio.is_none() && !ps.station_stopped
                    && (self.append_classical_radio(ps, false).is_some()
                        || self.append_standard_radio(ps).is_some())
                {
                    // Auto-DJ seamlessly enqueued either the next complete classical work
                    // or a curated batch of related non-classical tracks.
                } else {
                    ps.playing = false;
                    ps.position_ms = 0;
                }
                if ps.playing { ps.play_intent = "auto"; }
            }
            // Position includes seeks and cached progress. Only the output device
            // reports actual listening time via listening-stats/record.
            if !username.is_empty() && ps.current().is_some() {
                self.queue_handoff(username, ps, "Web 无损播放端");
            }
        });
        if body.get("playing").is_some() || util::b(body, "ended") {
            self.receiver_changed.notify_all();
        }
        self.build_state(true, skey, username)
    }

    fn preferred_recordings_map(&self, username: &str) -> HashMap<String, String> {
        let uname = username.trim().to_lowercase();
        let raw = if !uname.is_empty() {
            let user_raw = self.store.get_kv(&format!("classical_preferred_v1:{uname}"), "");
            if !user_raw.is_empty() { user_raw } else { self.store.get_kv("classical_preferred_v1", "{}") }
        } else {
            self.store.get_kv("classical_preferred_v1", "{}")
        };
        match util::parse_json_or(&raw, json!({})) {
            Value::Object(m) => m.into_iter().filter_map(|(k, v)| v.as_str().map(|s| (k, s.to_string()))).collect(),
            _ => HashMap::new(),
        }
    }

    fn append_classical_radio(&self, ps: &mut PlayerSession, force: bool) -> Option<Value> {
        let seed_id = ps.current().map(tid_of).unwrap_or(0);
        let archived = self.store.preferences(&ps.username).ok()?.excluded;
        let exclude = ps.queue.iter().map(tid_of).collect();
        let pref = self.preferred_recordings_map(&ps.username);
        let res = self.store.mirror.next_classical_radio_work(DEVICE_ID, seed_id, &exclude, &archived, &pref, force)?;
        let tracks = util::as_arr(res.get("tracks"));
        if tracks.is_empty() {
            return None;
        }
        let start_idx = ps.queue.len() as i64;
        for t in tracks {
            ps.queue.push(t.clone());
            ps.unshuffled.push(t.clone());
        }
        ps.queue_revision += 1;
        self.select_index(ps, start_idx, true);
        self.persist_queue(ps);
        Some(res)
    }

    /// Server-side non-classical Auto-DJ: picks 6 artist-diverse local tracks matching
    /// genre / decade / country / artist affinity of the current track.
    fn append_standard_radio(&self, ps: &mut PlayerSession) -> Option<usize> {
        let cur = ps.current()?.clone();
        if util::b(&cur, "classical") {
            return None;
        }
        let entry = self.store.mirror_entry()?;
        let prefs = self.store.preferences(&ps.username).ok()?;
        let versions = self.store.version_view(&prefs).ok()?;
        let exclude = prefs.excluded;
        let mut queued: HashSet<_> = ps.queue.iter().map(|t|versions.key(tid_of(t))).collect();
        let seed_genre = crate::mirror::heur::canonical_genre(&util::st(&cur, "genre")).to_lowercase();
        let seed_artist = util::st(&cur, "artist").to_lowercase();
        let seed_country = util::st(&cur, "country").to_lowercase();
        let seed_year = util::st(&cur, "year").chars().take(4).collect::<String>().parse::<i32>().unwrap_or(0);
        let seed_decade = if seed_year >= 1920 { (seed_year / 10) * 10 } else { 0 };
        let seed_salt = (util::now_secs() as u64).wrapping_mul(6364136223846793005);

        let mut scored: Vec<(i32, u64, usize)> = Vec::new();
        for (idx, t) in entry.tracks.iter().enumerate() {
            if t.id == 0 || exclude.contains(&t.id) || t.classical != 0 || t.duration < 45 {
                continue;
            }
            let mut score = 0i32;
            let tg = crate::mirror::heur::canonical_genre(&t.genre).to_lowercase();
            let ta = t.artist.trim().to_lowercase();
            let tc = t.country.trim().to_lowercase();
            if !seed_genre.is_empty() && !tg.is_empty() && tg == seed_genre {
                score += 6;
            }
            if !seed_country.is_empty() && !tc.is_empty() && tc == seed_country {
                score += 3;
            }
            if seed_decade > 0 {
                let ty = t.year.chars().take(4).collect::<String>().parse::<i32>().unwrap_or(0);
                if ty >= 1920 && (ty / 10) * 10 == seed_decade {
                    score += 2;
                }
            }
            if !seed_artist.is_empty() && ta == seed_artist {
                score += 2;
            }
            if t.lossless {
                score += 1;
            }
            let jitter = ((t.id as u64).wrapping_mul(2862933555777941757) ^ seed_salt) % 97;
            scored.push((score, jitter, idx));
        }
        if scored.is_empty() {
            return None;
        }
        scored.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.cmp(&b.1)));

        let mut picked: Vec<Value> = Vec::new();
        let mut artist_counts: HashMap<String, usize> = HashMap::new();
        for (_, _, idx) in scored {
            let id = versions.recommend(entry.tracks[idx].id, |id| {
                !exclude.contains(&id) && entry.track(id).is_some_and(|t| t.classical == 0 && t.duration >= 45)
            });
            if !queued.insert(versions.key(id)) { continue; }
            let t = entry.track(id)?;
            let ak = t.artist.trim().to_lowercase();
            let cnt = artist_counts.entry(ak).or_insert(0);
            if *cnt >= 2 {
                continue;
            }
            *cnt += 1;
            if let Some(rt) = self.store.get_remote_track(t.id) {
                picked.push(rt);
            }
            if picked.len() >= 6 {
                break;
            }
        }
        if picked.is_empty() {
            return None;
        }
        let start_idx = ps.queue.len() as i64;
        let added = picked.len();
        for t in picked {
            ps.queue.push(t.clone());
            ps.unshuffled.push(t);
        }
        ps.queue_revision += 1;
        self.select_index(ps, start_idx, true);
        self.persist_queue(ps);
        Some(added)
    }

    fn build_handoff_snap(ps: &PlayerSession, device: &str) -> Option<Value> {
        let cur = ps.current()?;
        let start = (ps.index - 15).max(0) as usize;
        let slice: Vec<&Value> = ps.queue.iter().skip(start).take(60).collect();
        let rel = (ps.index - start as i64).clamp(0, (slice.len() as i64 - 1).max(0));
        Some(json!({
            "trackId": tid_of(cur), "title": util::s(cur, "title"), "artist": util::s(cur, "artist"), "album": util::s(cur, "album"),
            "queueIds": slice.iter().map(|t| tid_of(t)).filter(|i| *i != 0).collect::<Vec<_>>(), "index": rel,
            "positionMs": ps.position(), "playing": ps.playing, "deviceName": util::clip(&util::or(device.to_string(), "Web 无损播放端"), 64),
            "updatedAt": util::now_secs(),
        }))
    }

    fn queue_handoff(&self, username: &str, ps: &mut PlayerSession, device: &str) -> Value {
        let Some(snap) = Self::build_handoff_snap(ps, device) else { return json!({}) };
        ps.pending_io.kv_writes.push((format!("handoff_v1:{}", username.to_lowercase()), util::to_json(&snap)));
        snap
    }

    fn save_handoff(&self, username: &str, ps: &PlayerSession, device: &str) -> Value {
        let Some(snap) = Self::build_handoff_snap(ps, device) else { return json!({}) };
        self.store.set_kv(&format!("handoff_v1:{}", username.to_lowercase()), &util::to_json(&snap));
        snap
    }

    fn handoff(&self, body: &Value, skey: &str, username: &str) -> ApiResult<Value> {
        let uname = util::or(username.trim().to_lowercase(), "default");
        let action = util::or(util::st(body, "action"), "get").to_lowercase();
        let kv = format!("handoff_v1:{uname}");
        if action == "push" || action == "save" {
            let tid = util::i(body, "trackId", 0);
            if tid != 0 {
                let raw = match body.get("queueIds").filter(|v| util::truthy(v)) {
                    Some(Value::Array(a)) => a.clone(),
                    _ => vec![json!(tid)],
                };
                let mut ids: Vec<i64> = raw.iter().take(80).filter_map(|x| match x {
                    Value::Number(n) => n.as_i64(),
                    Value::String(s) => s.trim().parse().ok(),
                    _ => None,
                }).collect();
                if ids.is_empty() {
                    ids = vec![tid];
                }
                let idx = util::i(body, "index", 0).clamp(0, ids.len() as i64 - 1);
                let meta = if tid < 0 { self.store.get_track_record(tid).map(|r| Value::Object(r.meta)).unwrap_or(json!({})) } else { json!({}) };
                let pick = |k: &str| util::or(util::s(body, k), &util::s(&meta, k));
                let snap = json!({
                    "trackId": tid, "title": pick("title"), "artist": pick("artist"), "album": pick("album"), "queueIds": ids, "index": idx,
                    "positionMs": util::i(body, "positionMs", 0).max(0), "playing": util::b_or(body, "playing", true),
                    "deviceName": util::clip(&util::or(util::s(body, "deviceName"), "移动端 APK"), 64), "updatedAt": util::now_secs(),
                });
                if tid < 0 && util::b(body, "playing") {
                    self.store.note_playback();
                }
                self.store.set_kv(&kv, &util::to_json(&snap));
                return Ok(json!({"ok": true, "handoff": snap}));
            }
            let dev = util::or(util::s(body, "deviceName"), "Web 无损播放端");
            let pos_override = body.get("positionMs").and_then(|v| v.as_i64()).filter(|&v| v >= 0);
            let playing_override = body.get("playing").and_then(Value::as_bool);
            let snap = self.with_session(skey, |ps| {
                if let Some(p) = pos_override {
                    ps.position_ms = p;
                    ps.state_time = util::now_f64();
                }
                if let Some(pl) = playing_override {
                    ps.playing = pl;
                }
                self.queue_handoff(&uname, ps, &dev)
            });
            if !util::truthy(&snap) {
                return util::fail(400, "当前没有正在播放的曲目可推送");
            }
            return Ok(json!({"ok": true, "handoff": snap}));
        }
        let mut snap = match self.store.get_kv_json(&kv) {
            v @ Value::Object(_) if util::truthy(&v) => Some(v),
            _ => None,
        };
        if snap.is_none() {
            let best = {
                let sessions = self.sessions.lock();
                sessions
                    .iter()
                    .filter(|(k, ps)| ps.current().is_some() && (ps.username.to_lowercase() == uname || k.as_str() == skey))
                    .max_by(|a, b| a.1.last_active.total_cmp(&b.1.last_active))
                    .map(|(_, ps)| ps.clone())
            };
            if let Some(ps) = best {
                snap = Some(self.save_handoff(&uname, &ps, "Web 无损播放端"));
            }
        }
        match action.as_str() {
            "get" => Ok(json!({"ok": true, "handoff": snap})),
            "resume" => {
                let snap = snap.filter(|s| util::b(s, "queueIds")).ok_or_else(|| ApiError::not_found("暂无可接力的跨端播放记录"))?;
                let hydrated: Vec<Value> = util::as_arr(snap.get("queueIds")).iter().take(80).filter_map(|q| self.hydrate_track(q)).collect();
                if hydrated.is_empty() {
                    return util::fail(404, "接力记录中的曲目已不在当前曲库中");
                }
                let target_tid = util::i(&snap, "trackId", 0);
                let mut idx = util::i(&snap, "index", 0);
                if let Some(i) = hydrated.iter().position(|t| tid_of(t) == target_tid) {
                    idx = i as i64;
                }
                let idx = idx.clamp(0, hydrated.len() as i64 - 1);
                let pos = util::i(&snap, "positionMs", 0).max(0);
                let key = self.with_session(skey, |ps| {
                    ps.radio = None;
                    ps.station_stopped = false;
                    ps.queue = hydrated.clone();
                    ps.unshuffled = hydrated;
                    ps.shuffle = false;
                    ps.queue_revision += 1;
                    self.select_index(ps, idx, true);
                    ps.position_ms = pos;
                    ps.state_time = util::now_f64();
                    self.persist_queue(ps);
                    ps.session_key.clone()
                });
                Ok(self.build_state(false, &key, username))
            }
            a => util::fail(400, format!("未知 handoff 操作: {a}")),
        }
    }

    fn check_track_rbac(tid: i64, is_admin: bool, permissions: Option<&Map<String, Value>>) -> ApiResult<()> {
        if is_admin {
            return Ok(());
        }
        let has = |k: &str| permissions.and_then(|p| p.get(k)).map(util::truthy).unwrap_or(false);
        if tid < 0 {
            if !has("allowCloudLibrary") {
                return util::fail(403, "当前账号未获云曲库访问授权");
            }
            return Ok(());
        }
        let key = match crate::streaming::classify_online_track_id(tid).0 {
            "qobuz" => "allowQobuz",
            "netease" => "allowNetease",
            _ => "allowTidal",
        };
        if !has(key) {
            return util::fail(403, "当前账号未获对应在线音源访问授权");
        }
        Ok(())
    }

    fn validate_dlna_lan_url(raw: &str) -> ApiResult<()> {
        let parsed = url::Url::parse(raw.trim()).map_err(|_| ApiError::bad("无效的 DLNA 控制地址"))?;
        if parsed.scheme() != "http" {
            return util::fail(400, "DLNA 控制地址仅支持局域网 HTTP");
        }
        match parsed.host() {
            Some(url::Host::Ipv4(ip)) if ip.is_private() => Ok(()),
            _ => util::fail(403, "DLNA 控制地址仅允许局域网私有 IPv4 设备"),
        }
    }

    fn handle_dlna(&self, body: &Value, username: &str, is_admin: bool, permissions: Option<&Map<String, Value>>) -> ApiResult<Value> {
        let action = util::or(util::st(body, "action"), "discover").to_lowercase();
        match action.as_str() {
            "discover" => {
                let devices = crate::dlna::discover(1800);
                Ok(json!({
                    "ok": true,
                    "devices": devices,
                    "lanIp": crate::dlna::detect_lan_ipv4().unwrap_or_default(),
                }))
            }
            "cast" | "set-next" => {
                let av_url = util::st(body, "avTransportUrl");
                if av_url.is_empty() {
                    return util::fail(400, "缺少 DLNA 设备控制地址");
                }
                Self::validate_dlna_lan_url(&av_url)?;
                let cm_url = util::st(body, "connectionManagerUrl");
                if !cm_url.is_empty() {
                    Self::validate_dlna_lan_url(&cm_url)?;
                }
                let tid = util::py_int(body.get("trackId").or(body.get("id")).unwrap_or(&json!(0)), 0);
                if tid == 0 {
                    return util::fail(400, "缺少要投射的曲目 ID");
                }
                Self::check_track_rbac(tid, is_admin, permissions)?;
                let tr = self.store.get_remote_track(tid).unwrap_or_else(|| json!({
                    "id": tid,
                    "title": util::or(util::st(body, "title"), &format!("曲目 {tid}")),
                    "artist": util::st(body, "artist"),
                    "album": util::st(body, "album"),
                    "duration": util::i(body, "duration", 0),
                    "audioFormat": util::st(body, "audioFormat"),
                }));
                let title = util::or(util::st(&tr, "title"), &format!("曲目 {tid}"));
                let artist = util::st(&tr, "artist");
                let album = util::st(&tr, "album");
                let dur = util::i(&tr, "duration", 0).max(0) as u64;
                let fmt = util::st(&tr, "audioFormat").to_lowercase();
                let is_dsd = fmt.contains("dsf") || fmt.contains("dff") || fmt.contains("dsd");
                let renderer_dsd = if is_dsd {
                    util::b(body, "supportsDsd")
                        || util::b(body, "dsd")
                        || (!cm_url.is_empty() && crate::dlna::sink_supports_dsd(&cm_url))
                } else {
                    false
                };
                let (mime, stream_qs, seekable) = if fmt.contains("mp3") {
                    ("audio/mpeg", "proxy=1", true)
                } else if fmt.contains("wav") {
                    ("audio/wav", "proxy=1", true)
                } else if fmt.contains("aac") || fmt.contains("m4a") {
                    ("audio/mp4", "proxy=1", true)
                } else if is_dsd && renderer_dsd {
                    let m = if fmt.contains("dff") { "audio/x-dff" } else { "audio/x-dsf" };
                    (m, "proxy=1&dsd=1", true)
                } else if is_dsd {
                    // Transcode DSD safely to 24-bit/176.4k (or 88.2/96k when requested) FLAC for PCM-only UPnP renderers.
                    ("audio/flac", "proxy=1&maxSr=176400", false)
                } else {
                    ("audio/flac", "proxy=1", true)
                };

                let mut origin = util::st(body, "origin");
                if origin.is_empty() || origin.contains("localhost") || origin.contains("127.0.0.1") {
                    let port = url::Url::parse(&origin).ok().and_then(|u| u.port()).unwrap_or(8880);
                    if let Some(ip) = crate::dlna::detect_lan_ipv4() {
                        origin = format!("http://{ip}:{port}");
                    }
                }
                let origin = origin.trim_end_matches('/');
                let share = self.store.create_share_link(username, "dlna", &title, &artist, &[tid], 12);
                let tok = util::s(&share, "token");
                let media_url = format!("{origin}/api/share-stream/{tok}/{tid}?{stream_qs}");
                let art_url = format!("{origin}/api/share-art/{tok}/{tid}?w=640");
                if action == "set-next" {
                    crate::dlna::set_next_track(&av_url, &media_url, &title, &artist, &album, &art_url, mime, dur, seekable)
                        .map_err(|e| ApiError::new(502, e))?;
                } else {
                    crate::dlna::cast_track(&av_url, &media_url, &title, &artist, &album, &art_url, mime, dur, seekable)
                        .map_err(|e| ApiError::new(502, e))?;
                }
                Ok(json!({ "ok": true, "trackId": tid, "title": title, "mediaUrl": media_url, "mime": mime, "nativeDsd": is_dsd && renderer_dsd }))
            }
            "pause" => {
                let av_url = util::st(body, "avTransportUrl");
                Self::validate_dlna_lan_url(&av_url)?;
                crate::dlna::transport_action(&av_url, "Pause").map_err(|e| ApiError::new(502, e))?;
                Ok(json!({ "ok": true }))
            }
            "resume" | "play" => {
                let av_url = util::st(body, "avTransportUrl");
                Self::validate_dlna_lan_url(&av_url)?;
                crate::dlna::transport_action(&av_url, "Play").map_err(|e| ApiError::new(502, e))?;
                Ok(json!({ "ok": true }))
            }
            "stop" => {
                let av_url = util::st(body, "avTransportUrl");
                Self::validate_dlna_lan_url(&av_url)?;
                crate::dlna::transport_action(&av_url, "Stop").map_err(|e| ApiError::new(502, e))?;
                Ok(json!({ "ok": true }))
            }
            "seek" => {
                let av_url = util::st(body, "avTransportUrl");
                Self::validate_dlna_lan_url(&av_url)?;
                let sec = util::i(body, "sec", 0).max(0) as u64;
                crate::dlna::seek(&av_url, sec).map_err(|e| ApiError::new(502, e))?;
                Ok(json!({ "ok": true }))
            }
            "volume" => {
                let rc_url = util::st(body, "renderingControlUrl");
                if rc_url.is_empty() {
                    return util::fail(400, "该设备不支持远程音量调节");
                }
                Self::validate_dlna_lan_url(&rc_url)?;
                let vol = util::i(body, "volume", 50).clamp(0, 100) as u8;
                crate::dlna::set_volume(&rc_url, vol).map_err(|e| ApiError::new(502, e))?;
                Ok(json!({ "ok": true, "volume": vol }))
            }
            "status" => {
                let av_url = util::st(body, "avTransportUrl");
                Self::validate_dlna_lan_url(&av_url)?;
                let st = crate::dlna::get_status(&av_url).map_err(|e| ApiError::new(502, e))?;
                Ok(json!({ "ok": true, "status": st }))
            }
            other => util::fail(400, format!("未知 DLNA 操作: {other}")),
        }
    }

    fn handle_share_link(&self, body: &Value, username: &str, is_admin: bool, permissions: Option<&Map<String, Value>>) -> ApiResult<Value> {
        let action = util::or(util::st(body, "action"), "list").to_lowercase();
        match action.as_str() {
            "create" => {
                let kind = util::or(util::st(body, "kind"), "track");
                let ids: Vec<i64> = util::as_arr(body.get("trackIds"))
                    .iter()
                    .filter_map(|v| v.as_i64().or_else(|| v.as_str().and_then(|s| s.parse().ok())))
                    .filter(|&id| id != 0)
                    .take(120)
                    .collect();
                if ids.is_empty() {
                    return util::fail(400, "缺少要分享的曲目 ID");
                }
                for &tid in &ids {
                    Self::check_track_rbac(tid, is_admin, permissions)?;
                }
                let first = self.store.get_remote_track(ids[0]);
                let title = util::or(
                    util::st(body, "title"),
                    &first.as_ref().map(|t| util::s(t, "title")).unwrap_or_else(|| "无损音乐分享".into()),
                );
                let subtitle = util::or(
                    util::st(body, "subtitle"),
                    &first.as_ref().map(|t| util::s(t, "artist")).unwrap_or_default(),
                );
                let ttl_hours = util::i(body, "ttlHours", 24);
                let rec = self.store.create_share_link(username, &kind, &title, &subtitle, &ids, ttl_hours);
                let tok = util::s(&rec, "token");
                self.logs.add("INFO", "share", &format!("创建私密试听分享链「{title}」({} 首, {ttl_hours}h)", ids.len()), username);
                Ok(json!({ "ok": true, "share": rec, "path": format!("/share/{tok}") }))
            }
            "list" => {
                let list = self.store.list_share_links(username, is_admin);
                Ok(json!({ "ok": true, "shares": list }))
            }
            "revoke" => {
                let tok = util::st(body, "token");
                let ok = self.store.revoke_share_link(&tok, username, is_admin);
                Ok(json!({ "ok": ok }))
            }
            other => util::fail(400, format!("未知分享操作: {other}")),
        }
    }

    // ------------------------------------------------------------------ Roon-style Waveform, Multi-Zone & Transfer

    pub fn get_or_compute_waveform(self: &Arc<Self>, tid: i64) -> Value {
        if tid == 0 {
            return json!({"trackId": tid, "peaks": [], "bins": 0, "real": false});
        }
        if let Some(peaks) = self.store.get_waveform(tid) {
            return json!({"trackId": tid, "peaks": peaks, "bins": peaks.len(), "real": true, "cached": true});
        }
        // Check local source file or existing audio cache (raw or transcoded)
        let mut path: Option<PathBuf> = None;
        if let Some(rec) = self.store.get_track_record(tid) {
            let ext = { let e = crate::probe::ext_of(&rec.file_name); if e.is_empty() { ".flac".to_string() } else { e } };
            if let Ok(drv) = self.store.get_driver(&rec.source_id) {
                path = drv.local_path(&rec.rel_path).filter(|p| p.is_file());
            }
            if path.is_none() {
                for cand in [
                    self.cache.raw_cache_path(tid, &ext),
                    self.cache.transcoded_cache_path(tid, "q0", ".flac"),
                    self.cache.transcoded_cache_path(tid, "q1", ".aac"),
                    self.cache.transcoded_cache_path(tid, "q2", ".aac"),
                ] {
                    if std::fs::metadata(&cand).map(|m| m.len() > 4096).unwrap_or(false) {
                        path = Some(cand);
                        break;
                    }
                }
            }
        } else if tid > 0 {
            for (tier, ext) in [("raw", ".flac"), ("q0", ".flac"), ("q1", ".aac")] {
                let cand = if tier == "raw" {
                    self.cache.raw_cache_path(tid, ext)
                } else {
                    self.cache.transcoded_cache_path(tid, tier, ext)
                };
                if std::fs::metadata(&cand).map(|m| m.len() > 4096).unwrap_or(false) {
                    path = Some(cand);
                    break;
                }
            }
        }
        let Some(p) = path else {
            return json!({"trackId": tid, "peaks": [], "bins": 0, "real": false, "pending": true});
        };
        {
            let mut inflight = self.waveform_inflight.lock();
            if !inflight.insert(tid) {
                return json!({"trackId": tid, "peaks": [], "bins": 0, "real": false, "pending": true});
            }
        }
        let analysis = crate::probe::analyze_waveform_and_dr(&p.to_string_lossy(), 160);
        self.waveform_inflight.lock().remove(&tid);
        match analysis {
            Some((v, dr)) if !v.is_empty() => {
                self.store.save_waveform(tid, &v);
                if let Some(d) = dr {
                    self.store.save_track_dr(tid, d);
                }
                json!({"trackId": tid, "peaks": v, "bins": v.len(), "dr": dr, "real": true, "cached": false})
            }
            _ => json!({"trackId": tid, "peaks": [], "bins": 0, "real": false}),
        }
    }

    // ------------------------------------------------------------------ library actions

    fn handle_library(self: &Arc<Self>, body: &Value, skey: &str, username: &str, is_admin: bool) -> ApiResult<Value> {
        let action = util::or(util::s(body, "action"), "local");
        let store = &self.store;
        match action.as_str() {
            "personal-home" => return store.personal_home(username, body),
            "personal-radio" if body["edit"] == "queue" => return self.radio_queue(body, skey, username),
            "personal-radio" => return store.personal_radio(username, body),
            "personal-profile" => return store.personal_profile(username, body),
            "personal-seen" => return store.personal_seen(username, body),
            "personal-tuning" => return store.personal_tuning(username, body),
            "personal-preference" => return store.personal_preference(username, body),
            "track-versions" | "preferred-version" => return store.track_versions(username, body, action == "preferred-version"),
            "local" => {
                let prefs = store.preferences(username)?;
                let played_filter = util::st(body, "playedFilter");
                let tag_inc = util::st(body, "tag");
                let tag_exc = util::st(body, "excludeTag");
                let sort_str = util::st(body, "sort");
                let has_q = !util::st(body, "query").is_empty() || !util::st(body, "artist").is_empty();
                let extra = crate::mirror::LocalFocusExtra {
                    versions: if has_q { Some(store.search_versions(username)?) } else { Some(Arc::new(store.version_view(&prefs)?)) },
                    favorite_ids: Some(prefs.favorites.clone()),
                    played_ids: if !played_filter.is_empty() { Some(store.user_play_counts(username)?.into_keys().collect()) } else { None },
                    include_tag_entities: if !tag_inc.is_empty() { Some(store.entities_with_tag_for_user(&tag_inc, username, is_admin)) } else { None },
                    exclude_tag_entities: if !tag_exc.is_empty() { Some(store.entities_with_tag_for_user(&tag_exc, username, is_admin)) } else { None },
                    play_counts: if sort_str == "most_played" { Some(store.user_play_counts(username)?) } else { None },
                    zh_dict_pairs: if has_q { store.zh_dict_pairs() } else { vec![] },
                    include_classical: util::b(body, "includeClassical"),
                };
                let mut res = store
                    .mirror
                    .query_local_with_extra(DEVICE_ID, body, &extra)
                    .unwrap_or_else(|| json!({"tracks": [], "groups": [], "total": 0, "next": -1, "playlists": []}));
                prefs.decorate_tracks(&mut res);
                if let (Some(versions),Some(tracks)) = (&extra.versions, res.get_mut("tracks").and_then(Value::as_array_mut)) {
                    for t in tracks { versions.decorate(t); }
                }
                if let Some(names) = res.get_mut("playlists").and_then(Value::as_array_mut) {
                    names.retain(|n| n != crate::sources::LIKES);
                    if !prefs.favorites.is_empty() { names.insert(0, json!(crate::sources::LIKES)); }
                }
                if util::b(body, "group") {
                    let ids: Vec<i64> = util::as_arr(res.get("tracks")).iter().take(20).map(tid_of).collect();
                    if !ids.is_empty() {
                        store.trigger_enrich_tracks(&ids);
                    }
                    let gk = util::s(body, "group");
                    if !gk.is_empty() {
                        res["tags"] = json!(store.get_entity_tags_for_user(&format!("album:{gk}"), username, is_admin));
                    }
                } else if util::i(body, "offset", 0) == 0 {
                    let uname = util::or(username.trim().to_lowercase(), "default");
                    let bm_raw = store.get_kv(&format!("local_bookmarks_v1:{uname}"), "[]");
                    res["localBookmarks"] = util::parse_json_or(&bm_raw, json!([]));
                    let all_tags: Vec<Value> = store
                        .list_all_user_tags_for_user(username, is_admin)
                        .into_iter()
                        .map(|(t, c)| json!({"tag": t, "count": c}))
                        .collect();
                    res["userTags"] = Value::Array(all_tags);
                }
                return Ok(res);
            }
            "local-tags" => {
                let raw_sub = util::st(body, "subOp");
                let raw_op = util::st(body, "op");
                let sub = if !raw_sub.is_empty() {
                    raw_sub.to_lowercase()
                } else if !raw_op.is_empty() && raw_op != "library" {
                    raw_op.to_lowercase()
                } else {
                    "all".to_string()
                };
                let entity_key = util::st(body, "entityKey");
                let tag = util::st(body, "tag");
                let tags = match sub.as_str() {
                    "add" => store.add_entity_tag_for_user(&entity_key, &tag, username, is_admin),
                    "remove" => store.remove_entity_tag_for_user(&entity_key, &tag, username, is_admin),
                    "get" => store.get_entity_tags_for_user(&entity_key, username, is_admin),
                    _ => vec![],
                };
                let all_tags: Vec<Value> = store
                    .list_all_user_tags_for_user(username, is_admin)
                    .into_iter()
                    .map(|(t, c)| json!({"tag": t, "count": c}))
                    .collect();
                return Ok(json!({ "ok": true, "entityKey": entity_key, "tags": tags, "userTags": all_tags }));
            }
            "album-versions" => {
                let raw_sub = util::st(body, "subOp");
                let raw_op = util::st(body, "op");
                let op = if !raw_sub.is_empty() {
                    raw_sub.to_lowercase()
                } else if !raw_op.is_empty() && raw_op != "library" {
                    raw_op.to_lowercase()
                } else {
                    "list".to_string()
                };
                let uname = util::or(username.trim().to_lowercase(), "default");
                let pref_kv = format!("album_primary_v1:{uname}");
                if op == "set-primary" {
                    let norm_key = util::st(body, "normKey");
                    let group_id = util::s(body, "groupId");
                    if norm_key.is_empty() || group_id.is_empty() {
                        return util::fail(400, "缺少 normKey 或 groupId");
                    }
                    let mut map = match store.get_kv_json(&pref_kv) {
                        Value::Object(m) => m,
                        _ => Map::new(),
                    };
                    map.insert(norm_key, json!(group_id));
                    store.set_kv(&pref_kv, &util::to_json(&Value::Object(map)));
                    return Ok(json!({ "ok": true }));
                }
                let album_title = util::st(body, "album");
                let artist = util::st(body, "artist");
                let current_group = util::s(body, "group");
                if album_title.is_empty() {
                    return Ok(json!({ "ok": true, "versions": [] }));
                }
                let norm_album = normalize_album_edition_key(&album_title);
                if norm_album.is_empty() {
                    return Ok(json!({ "ok": true, "versions": [] }));
                }
                let norm_artist = artist.to_lowercase();
                let Some(entry) = store.mirror_entry() else {
                    return Ok(json!({ "ok": true, "versions": [] }));
                };
                let mut by_group: HashMap<String, Vec<&Arc<crate::mirror::MTrack>>> = HashMap::new();
                for t in &entry.tracks {
                    if normalize_album_edition_key(&t.album) == norm_album {
                        if !norm_artist.is_empty() {
                            let ta = t.artist.to_lowercase();
                            let taa = t.album_artist.to_lowercase();
                            let first_tok = norm_artist.split(|c: char| c == '·' || c == '/' || c == ',' || c == '&').next().unwrap_or("").trim();
                            if !first_tok.is_empty() && !ta.contains(first_tok) && !taa.contains(first_tok) && !norm_artist.contains(&ta) {
                                continue;
                            }
                        }
                        let gk = crate::mirror::heur::group_for(t, 1).0;
                        by_group.entry(gk).or_default().push(t);
                    }
                }
                let pref_map = store.get_kv_json(&pref_kv);
                let primary_gid = util::s(&pref_map, &norm_album);
                let mut versions: Vec<Value> = Vec::new();
                for (gk, members) in by_group {
                    let Some(first) = members.first() else { continue };
                    let rec = store.get_track_record(first.id);
                    let meta = rec.as_ref().map(|r| Value::Object(r.meta.clone())).unwrap_or(json!({}));
                    let sr = first.sample_rate.max(util::i(&meta, "sampleRate", 0));
                    let bd = first.bit_depth.max(util::i(&meta, "bitDepth", 0));
                    let fmt = util::or(first.audio_format.to_uppercase(), &util::s(&meta, "format").to_uppercase());
                    let dr = meta.get("dr").cloned().unwrap_or(Value::Null);
                    let lc = meta.get("losslessCheck").cloned().unwrap_or(Value::Null);
                    let src_name = rec.as_ref().map(|r| r.source_name.clone()).unwrap_or_default();
                    let label = util::s(&meta, "label");
                    let score = (if fmt.contains("DSD") { 400_000 } else { sr }) + bd * 1000 + members.len() as i64;
                    let has_classical = members.iter().any(|m| crate::mirror::heur::is_classical(m));
                    versions.push(json!({
                        "groupId": gk,
                        "title": first.album,
                        "artist": if !first.album_artist.is_empty() { &first.album_artist } else { &first.artist },
                        "format": fmt,
                        "bitDepth": bd,
                        "sampleRate": sr,
                        "audioBadge": first.audio_badge,
                        "dr": dr,
                        "losslessCheck": lc,
                        "sourceName": src_name,
                        "label": label,
                        "year": first.year,
                        "trackCount": members.len(),
                        "artworkId": first.id,
                        "cover": format!("/api/artwork/{}", first.id),
                        "includeClassical": has_classical,
                        "isCurrent": gk == current_group,
                        "isPrimary": !primary_gid.is_empty() && gk == primary_gid,
                        "_score": score,
                    }));
                }
                versions.sort_by(|a, b| {
                    util::b(b, "isPrimary")
                        .cmp(&util::b(a, "isPrimary"))
                        .then_with(|| util::i(b, "_score", 0).cmp(&util::i(a, "_score", 0)))
                });
                return Ok(json!({ "ok": true, "normKey": norm_album, "versions": versions }));
            }
            "album-credits" => {
                let ids: Vec<i64> = util::as_arr(body.get("trackIds"))
                    .iter()
                    .filter_map(|v| v.as_i64().or_else(|| v.as_str().and_then(|s| s.parse().ok())))
                    .take(80)
                    .collect();
                let mut seen: HashSet<(String, String)> = HashSet::new();
                let mut credits: Vec<Value> = Vec::new();
                let roles: &[(&str, &str)] = &[
                    ("label", "厂牌"),
                    ("producer", "制作人"),
                    ("engineer", "录音 / 母带"),
                    ("conductor", "指挥"),
                    ("ensemble", "乐团"),
                    ("composer", "作曲"),
                    ("genre", "流派"),
                    ("country", "地区"),
                    ("year", "年份"),
                ];
                for tid in ids {
                    let Some(rec) = store.get_track_record(tid) else { continue };
                    let mv = Value::Object(rec.meta);
                    for &(field, role) in roles {
                        let raw = util::st(&mv, field);
                        if raw.is_empty() || raw == "0" {
                            continue;
                        }
                        for part in raw.split(|c| c == ';' || c == '；').map(str::trim).filter(|s| !s.is_empty()) {
                            let key = (field.to_string(), part.to_lowercase());
                            if seen.insert(key) {
                                credits.push(json!({ "field": field, "role": role, "value": part }));
                            }
                        }
                    }
                }
                return Ok(json!({ "ok": true, "credits": credits }));
            }
            "credit-works" => {
                let field = util::st(body, "field");
                let value = util::st(body, "value");
                if field.is_empty() || value.is_empty() {
                    return util::fail(400, "缺少 field 或 value");
                }
                let allowed = ["label", "producer", "engineer", "conductor", "ensemble", "composer", "artist", "genre", "country", "year"];
                if !allowed.contains(&field.as_str()) {
                    return util::fail(400, "不支持的演职员字段");
                }
                let target_low = value.to_lowercase();
                let db = store.read_db();
                let mut albums: HashMap<String, Value> = HashMap::new();
                let mut matched_tracks: Vec<Value> = Vec::new();
                if let Ok(mut st) = db.prepare("SELECT id, meta_json FROM source_tracks ORDER BY id ASC") {
                    if let Ok(rows) = st.query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?))) {
                        for (tid, mj) in rows.flatten() {
                            if !mj.to_lowercase().contains(&target_low) {
                                continue;
                            }
                            let meta: Value = util::parse_json_or(&mj, json!({}));
                            let fv = util::st(&meta, &field).to_lowercase();
                            if !fv.contains(&target_low) {
                                continue;
                            }
                            let alb = util::or(util::st(&meta, "album"), "未知专辑");
                            let art = util::or(util::st(&meta, "albumArtist"), &util::st(&meta, "artist"));
                            let key = format!("{}\0{}", alb.to_lowercase(), art.to_lowercase());
                            albums.entry(key).or_insert_with(|| json!({
                                "title": alb,
                                "artist": art,
                                "year": util::s(&meta, "year"),
                                "artworkId": tid,
                                "cover": format!("/api/artwork/{tid}"),
                                "count": 0,
                            }));
                            if let Some(a) = albums.get_mut(&format!("{}\0{}", alb.to_lowercase(), art.to_lowercase())) {
                                a["count"] = json!(util::i(a, "count", 0) + 1);
                            }
                            if matched_tracks.len() < 150 {
                                matched_tracks.push(json!({
                                    "id": tid,
                                    "kind": "local",
                                    "isLocal": true,
                                    "title": util::s(&meta, "title"),
                                    "artist": util::s(&meta, "artist"),
                                    "album": alb,
                                    "duration": util::i(&meta, "duration", 0),
                                    "audioFormat": util::s(&meta, "format").to_uppercase(),
                                    "bitDepth": util::i(&meta, "bitDepth", 0),
                                    "sampleRate": util::i(&meta, "sampleRate", 0),
                                    "cover": format!("/api/artwork/{tid}"),
                                }));
                            }
                        }
                    }
                }
                let mut alb_list: Vec<Value> = albums.into_values().collect();
                alb_list.sort_by(|a, b| util::s(a, "title").cmp(&util::s(b, "title")));
                return Ok(json!({
                    "ok": true,
                    "field": field,
                    "value": value,
                    "albums": alb_list,
                    "tracks": matched_tracks,
                }));
            }
            "history-insights" => {
                let days = util::i(body, "days", 30);
                let limit = util::i(body, "limit", 80).clamp(1, 200) as usize;
                let offset = util::i(body, "offset", 0).max(0) as usize;
                let stats = store.get_listening_stats(days, username);
                let history = store.get_listening_history(limit, offset, username);
                return Ok(json!({ "ok": true, "stats": stats, "history": history }));
            }
            "home-discover" => {
                let seed = util::i(body, "seed", util::now_secs() / 3600) as u64;
                let Some(entry) = store.mirror_entry() else {
                    return Ok(json!({
                        "ok": true, "continueListening": null, "unplayedAlbums": [], "recentAlbums": [],
                        "topArtists": [], "libraryStats": {"albums": 0, "tracks": 0, "hiresCount": 0, "unplayedCount": 0}
                    }));
                };
                let last_played = store.user_last_plays(username)?;
                let played: HashSet<_> = last_played.keys().copied().collect();
                let mut album_order: Vec<String> = Vec::new();
                let mut albums_map: HashMap<String, (String, String, Vec<&Arc<crate::mirror::MTrack>>)> = HashMap::new();
                let mut hires_tracks = 0usize;
                let mut unplayed_tracks = 0usize;
                for t in &entry.tracks {
                    if crate::mirror::is_hi_res(t) {
                        hires_tracks += 1;
                    }
                    if !played.contains(&t.id) {
                        unplayed_tracks += 1;
                    }
                    let (gk, gl, gd) = crate::mirror::heur::group_for(t, 1);
                    match albums_map.get_mut(&gk) {
                        Some(v) => v.2.push(t),
                        None => {
                            album_order.push(gk.clone());
                            albums_map.insert(gk, (gl, gd, vec![t]));
                        }
                    }
                }
                // Keep the full collection totals and album details. A release
                // consisting entirely of archive-only tracks is not a suggestion.
                let album_count = album_order.len();
                let archived = store.preferences(username)?.excluded;
                if !archived.is_empty() {
                    album_order.retain(|k| albums_map[k].2.iter().any(|t| !archived.contains(&t.id)));
                }
                let make_album = |gk: &str, l: &str, d: &str, members: &[&Arc<crate::mirror::MTrack>]| -> Value {
                    let first = members.iter().copied().find(|m| !archived.contains(&m.id)).unwrap_or(members[0]);
                    let yr = members.iter().map(|m| m.year.as_str()).find(|y| !y.is_empty()).unwrap_or("");
                    let badge = members.iter().map(|m| m.audio_badge.as_str()).find(|b| !b.is_empty()).unwrap_or("");
                    let has_classical = members.iter().any(|m| crate::mirror::heur::is_classical(m));
                    json!({
                        "id": gk,
                        "title": crate::labels::display_album(l, d),
                        "artist": crate::labels::display_credit(d),
                        "year": yr,
                        "audioBadge": badge,
                        "count": members.len(),
                        "artworkId": first.id,
                        "cover": format!("/artwork/m/{}.jpg", crate::mirror::album_artwork_token(&entry.art_secret, first)),
                        "isLocal": true,
                        "source": "local",
                        "includeClassical": has_classical,
                    })
                };
                // 1. Unplayed blind-box albums (deterministic shuffle by seed)
                let mut unplayed_keys: Vec<&String> = album_order
                    .iter()
                    .filter(|k| {
                        let members = &albums_map[*k].2;
                        !members.is_empty() && members.iter().all(|m| !played.contains(&m.id))
                    })
                    .collect();
                // Deterministic LCG shuffle using `seed`
                let mut rng = seed.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
                for i in (1..unplayed_keys.len()).rev() {
                    rng = rng.wrapping_mul(6364136223846793005).wrapping_add(1);
                    let j = ((rng >> 33) as usize) % (i + 1);
                    unplayed_keys.swap(i, j);
                }
                let unplayed_albums: Vec<Value> = unplayed_keys
                    .into_iter()
                    .take(8)
                    .map(|k| {
                        let (l, d, m) = &albums_map[k];
                        make_album(k, l, d, m)
                    })
                    .collect();
                // 2. Recently added albums
                let recent_albums: Vec<Value> = album_order
                    .iter()
                    .rev()
                    .take(8)
                    .map(|k| {
                        let (l, d, m) = &albums_map[k];
                        make_album(k, l, d, m)
                    })
                    .collect();
                // 3. Continue listening (active queue track or most recent play)
                let cur_q = self.with_session(skey, |ps| {
                    ps.current().cloned().map(|t| json!({
                        "track": t,
                        "playing": ps.playing,
                        "positionMs": ps.position(),
                        "durationMs": ps.duration_ms,
                        "queueTotal": ps.queue.len(),
                    }))
                });
                let continue_listening = cur_q.or_else(|| {
                    store.recent_for_user(username,1).ok()?.into_iter().next().map(|t| json!({
                        "track": t,
                        "playing": false,
                        "positionMs": 0,
                        "durationMs": util::i(&t, "duration", 0) * 1000,
                        "queueTotal": 0,
                    }))
                });
                // 4. Top artists from 30-day listening stats
                let stats30 = store.get_listening_stats(30, username);
                let top_artists = stats30.get("topArtists").cloned().unwrap_or_else(|| json!([]));
                // 5. Dusty Gems (尘封好碟: played > 14 days ago OR complete Hi-Res/CUE albums waiting to be revisited)
                let now_ts = util::now_secs();
                let mut dusty_candidates: Vec<(String, i64, bool, bool)> = Vec::new();
                for k in &album_order {
                    let members = &albums_map[k].2;
                    if members.len() < 3 {
                        continue;
                    }
                    let latest_play = members.iter().filter_map(|m| last_played.get(&m.id).copied()).max();
                    let is_hires = members.iter().any(|m| crate::mirror::is_hi_res(m));
                    let is_cue = members.iter().any(|m| m.is_cue);
                    if let Some(ts) = latest_play {
                        let age_days = (now_ts - ts) / 86400;
                        if age_days >= 14 {
                            dusty_candidates.push((k.clone(), age_days, is_hires, is_cue));
                        }
                    } else if is_hires || is_cue {
                        dusty_candidates.push((k.clone(), -1, is_hires, is_cue));
                    }
                }
                // Deterministic shuffle biased toward played-long-ago gems first, then Hi-Res/CUE full discs
                let mut dusty_played: Vec<(String, i64, bool, bool)> = dusty_candidates.iter().filter(|x| x.1 >= 14).cloned().collect();
                let mut dusty_fresh: Vec<(String, i64, bool, bool)> = dusty_candidates.into_iter().filter(|x| x.1 < 0).collect();
                let shuffle_vec = |v: &mut Vec<(String, i64, bool, bool)>, mut s: u64| {
                    for i in (1..v.len()).rev() {
                        s = s.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
                        let j = ((s >> 33) as usize) % (i + 1);
                        v.swap(i, j);
                    }
                };
                shuffle_vec(&mut dusty_played, seed ^ 0xA5A5_1337);
                shuffle_vec(&mut dusty_fresh, seed ^ 0x5A5A_7331);
                dusty_played.extend(dusty_fresh);
                let dusty_gems: Vec<Value> = dusty_played
                    .into_iter()
                    .take(8)
                    .map(|(k, age_days, is_hires, is_cue)| {
                        let (l, d, m) = &albums_map[&k];
                        let mut card = make_album(&k, l, d, m);
                        if let Some(obj) = card.as_object_mut() {
                            if age_days >= 14 {
                                obj.insert("gemTag".into(), json!(format!("{age_days} 天未重温")));
                            } else if is_cue {
                                obj.insert("gemTag".into(), json!("整轨 CUE 好碟"));
                            } else if is_hires {
                                obj.insert("gemTag".into(), json!("高解析母带"));
                            }
                        }
                        card
                    })
                    .collect();
                // 6. Era & Label Spotlights (同厂牌 / 同年代漫游)
                let mut decade_albums: HashMap<i64, Vec<String>> = HashMap::new();
                let mut label_albums: HashMap<String, Vec<String>> = HashMap::new();
                for k in &album_order {
                    let members = &albums_map[k].2;
                    if let Some(yr_num) = members
                        .iter()
                        .filter_map(|m| m.year.get(..4).and_then(|s| s.parse::<i64>().ok()))
                        .find(|&y| (1950..=2029).contains(&y))
                    {
                        let dec = (yr_num / 10) * 10;
                        decade_albums.entry(dec).or_default().push(k.clone());
                    }
                    if let Some(lbl) = members.iter().map(|m| m.label.trim()).find(|s| !s.is_empty() && s.len() >= 2) {
                        label_albums.entry(lbl.to_string()).or_default().push(k.clone());
                    }
                }
                let mut spotlights: Vec<Value> = Vec::new();
                let mut rich_labels: Vec<(String, Vec<String>)> = label_albums.into_iter().filter(|(_, v)| v.len() >= 3).collect();
                rich_labels.sort_by(|a, b| b.1.len().cmp(&a.1.len()).then_with(|| a.0.cmp(&b.0)));
                if !rich_labels.is_empty() {
                    let idx = (seed as usize) % rich_labels.len().min(12);
                    let (lbl, mut keys) = rich_labels.swap_remove(idx);
                    for i in (1..keys.len()).rev() {
                        rng = rng.wrapping_mul(6364136223846793005).wrapping_add(1);
                        let j = ((rng >> 33) as usize) % (i + 1);
                        keys.swap(i, j);
                    }
                    let albs: Vec<Value> = keys.into_iter().take(6).map(|k| {
                        let (l, d, m) = &albums_map[&k];
                        make_album(&k, l, d, m)
                    }).collect();
                    spotlights.push(json!({
                        "kind": "label",
                        "title": format!("厂牌巡礼 · {lbl}"),
                        "subtitle": format!("馆藏同厂牌代表唱片"),
                        "query": lbl,
                        "albums": albs,
                    }));
                }
                let mut rich_decades: Vec<(i64, Vec<String>)> = decade_albums.into_iter().filter(|(_, v)| v.len() >= 3).collect();
                rich_decades.sort_by(|a, b| b.1.len().cmp(&a.1.len()).then_with(|| b.0.cmp(&a.0)));
                if !rich_decades.is_empty() {
                    let idx = ((seed.wrapping_add(3)) as usize) % rich_decades.len().min(8);
                    let (dec, mut keys) = rich_decades.swap_remove(idx);
                    for i in (1..keys.len()).rev() {
                        rng = rng.wrapping_mul(6364136223846793005).wrapping_add(1);
                        let j = ((rng >> 33) as usize) % (i + 1);
                        keys.swap(i, j);
                    }
                    let albs: Vec<Value> = keys.into_iter().take(6).map(|k| {
                        let (l, d, m) = &albums_map[&k];
                        make_album(&k, l, d, m)
                    }).collect();
                    spotlights.push(json!({
                        "kind": "decade",
                        "title": format!("{dec}s 年代唱片"),
                        "subtitle": format!("{dec}–{} 年间的珍藏录音", dec + 9),
                        "decade": dec,
                        "albums": albs,
                    }));
                }
                return Ok(json!({
                    "ok": true,
                    "seed": seed,
                    "continueListening": continue_listening,
                    "unplayedAlbums": unplayed_albums,
                    "recentAlbums": recent_albums,
                    "dustyGems": dusty_gems,
                    "spotlights": spotlights,
                    "topArtists": top_artists,
                    "libraryStats": {
                        "albums": album_count,
                        "tracks": entry.tracks.len(),
                        "hiresCount": hires_tracks,
                        "unplayedCount": unplayed_tracks,
                    },
                }));
            }
            "smart-playlists" | "smart-playlist-tracks" => {
                let details = action=="smart-playlist-tracks" || util::st(body,"subOp")=="tracks";
                let sp_id = util::st(body, "id");
                let Some(entry) = store.mirror_entry() else {
                    return Ok(json!({ "ok": true, "playlists": [], "tracks": [] }));
                };
                let play_counts = store.user_play_counts(username)?;
                let prefs = store.preferences(username)?;
                let fav_ids = &prefs.favorites;
                let high_dr_ids = store.high_dr_track_ids(12.0);
                let recent_ids = store.recently_added_track_ids(120);

                let versions = store.version_view(&prefs)?;
                let heard: HashSet<_> = play_counts.keys().map(|id| versions.key(*id)).collect();
                let eligible_ids = |kind: &str| -> Vec<i64> {
                    match kind {
                        "recent_added" => recent_ids.iter().copied().filter(|id| !prefs.excluded.contains(id) && entry.track(*id).is_some()).take(80).collect(),
                        "unplayed" => entry.tracks.iter().filter(|t| !heard.contains(&versions.key(t.id)) && !prefs.excluded.contains(&t.id)).map(|t| t.id).take(120).collect(),
                        "top_played" => {
                            let mut v: Vec<(i64, i64)> = play_counts
                                .iter()
                                .filter(|(id, c)| **c > 0 && !prefs.excluded.contains(*id) && entry.track(**id).is_some())
                                .map(|(id, c)| (*id, *c))
                                .collect();
                            v.sort_by(|a, b| b.1.cmp(&a.1).then(a.0.cmp(&b.0)));
                            v.into_iter().take(50).map(|(id, _)| id).collect()
                        }
                        "hires_dsd" => {
                            let mut v: Vec<(i64, i64)> = entry
                                .tracks
                                .iter()
                                .filter(|t| !prefs.excluded.contains(&t.id) && crate::mirror::is_hi_res(t))
                                .map(|t| {
                                    let dsd = t.audio_format.to_uppercase().contains("DSD") || t.sample_rate >= 2_822_400;
                                    (t.id, (if dsd { 10_000_000 } else { 0 }) + t.sample_rate + t.bit_depth * 1000)
                                })
                                .collect();
                            v.sort_by(|a, b| b.1.cmp(&a.1));
                            v.into_iter().take(120).map(|(id, _)| id).collect()
                        }
                        "high_dr" => high_dr_ids.iter().copied().filter(|id| !prefs.excluded.contains(id) && entry.track(*id).is_some()).take(100).collect(),
                        "favorites" => fav_ids.iter().copied().filter(|id| entry.track(*id).is_some()).take(120).collect(),
                        _ => vec![],
                    }
                };

                let compute_ids = |kind: &str| {
                    let ids = eligible_ids(kind);
                    if kind == "favorites" {
                        return ids;
                    }
                    // Preserve the smart playlist's eligibility rules, e.g.
                    // never pull a lossy copy into the Hi-Res selection.
                    let available: HashSet<_> = ids.iter().copied().collect();
                    let mut seen = HashSet::new();
                    ids.into_iter()
                        .filter(|&id| seen.insert(versions.key(id)))
                        .map(|id| versions.recommend(id, |choice| available.contains(&choice)))
                        .collect()
                };

                let defs: &[(&str, &str, &str, &str)] = &[
                    ("recent_added", "最新入库精选", "最近新加入本地曲库的音频", "new"),
                    ("unplayed", "尚未探索 · 未听过", "曲库里还没播放过的宝藏曲目", "unplayed"),
                    ("top_played", "最常循环 Top 50", "按实际播放次数自动排序", "top"),
                    ("hires_dsd", "Hi-Res / DSD 高解析", "24-bit / 88.2kHz+ 与 DSD 母带", "hires"),
                    ("high_dr", "高动态 DR≥12 试音", "大动态未压缩发烧录音精选", "dr"),
                    ("favorites", "红心收藏精选", "所有已标红心喜爱的本地曲目", "fav"),
                ];

                if details {
                    let ids = compute_ids(&sp_id);
                    let meta = defs.iter().find(|d| d.0 == sp_id);
                    let tracks: Vec<Value> = ids.iter().filter_map(|id| store.get_remote_track(*id)).map(|mut t| {
                        prefs.decorate(&mut t);
                        versions.decorate(&mut t);
                        t
                    }).collect();
                    return Ok(json!({
                        "ok": true,
                        "id": sp_id,
                        "title": meta.map(|m| m.1).unwrap_or("智能歌单"),
                        "subtitle": meta.map(|m| m.2).unwrap_or(""),
                        "total": tracks.len(),
                        "tracks": tracks,
                    }));
                }

                let mut out = Vec::new();
                for &(id, title, subtitle, kind) in defs {
                    let ids = compute_ids(id);
                    if ids.is_empty() && (id == "high_dr" || id == "top_played" || id == "favorites") {
                        continue;
                    }
                    let cover = ids.first().map(|tid| format!("/api/artwork/{tid}")).unwrap_or_default();
                    let sample_id = ids.first().copied().unwrap_or(0);
                    out.push(json!({
                        "id": id,
                        "title": title,
                        "subtitle": subtitle,
                        "kind": kind,
                        "count": ids.len(),
                        "artworkId": sample_id,
                        "cover": cover,
                    }));
                }
                return Ok(json!({ "ok": true, "playlists": out }));
            }
            "quick-search" => {
                let raw_q = util::st(body, "query");
                let versions = store.search_versions(username)?;
                let q_simp = crate::text::to_simplified(&raw_q).to_lowercase();
                let tokens: Vec<&str> = q_simp.split_whitespace().collect();
                let uname = util::or(username.trim().to_lowercase(), "default");
                let bm_raw = store.get_kv(&format!("local_bookmarks_v1:{uname}"), "[]");
                let all_bookmarks = match util::parse_json_or(&bm_raw, json!([])) {
                    Value::Array(a) => a,
                    _ => vec![],
                };
                let all_tags = store.list_all_user_tags_for_user(username, is_admin);

                if tokens.is_empty() {
                    let mut recent = store.recent_for_user(username,6)?;
                    for t in &mut recent { versions.decorate(t); }
                    return Ok(json!({
                        "ok": true,
                        "query": "",
                        "artists": [],
                        "albums": [],
                        "tracks": recent,
                        "lyrics": [],
                        "tags": all_tags.into_iter().take(8).map(|(t, c)| json!({"tag": t, "count": c})).collect::<Vec<_>>(),
                        "bookmarks": all_bookmarks.into_iter().take(6).collect::<Vec<_>>(),
                    }));
                }

                let Some(entry) = store.mirror_entry() else {
                    return Ok(json!({ "ok": true, "query": raw_q, "artists": [], "albums": [], "tracks": [], "lyrics": [], "tags": [], "bookmarks": [] }));
                };

                // Broad bilingual + diacritic + pinyin + zh_name_dict query matcher (with Tier-2 fuzzy fallback)
                let dict_pairs = store.zh_dict_pairs();
                let bq = crate::text::BroadQuery::parse(&raw_q, &dict_pairs);
                // Match artists & albums directly (covering translated + original + bilingual aliases + pinyin)
                let mut track_hits: Vec<Value> = Vec::new();
                let mut artist_map: HashMap<String, (String, i64, usize, u32, bool)> = HashMap::new();
                let mut album_map: HashMap<String, (String, String, String, i64, String, usize, u32, bool)> = HashMap::new();

                let mut matched_pairs: Vec<(u32, &Arc<crate::mirror::MTrack>)> = entry
                    .tracks
                    .iter()
                    .zip(entry.search.iter())
                    .filter(|(_, hay)| bq.matches_strict(hay, ""))
                    .map(|(t, _)| (100u32, t))
                    .collect();

                if matched_pairs.is_empty() {
                    let mut scored: Vec<(u32, &Arc<crate::mirror::MTrack>)> = entry
                        .tracks
                        .iter()
                        .zip(entry.search.iter())
                        .filter_map(|(t, hay)| {
                            let sc = bq.broad_score(hay, "");
                            (sc > 0).then_some((sc, t))
                        })
                        .collect();
                    scored.sort_by(|a, b| b.0.cmp(&a.0));
                    matched_pairs = scored.into_iter().take(80).collect();
                }

                let prefs = store.preferences(username)?;
                let mut songs: Vec<_> = matched_pairs.iter().map(|(_, t)| *t).collect();
                versions.rank(&mut songs, &raw_q, &bq, true, true);
                for t in songs.into_iter().take(12) {
                    let mut obj = Value::Object(crate::mirror::to_remote_track(t, &entry.art_secret));
                    obj["isLocal"] = json!(true);
                    versions.decorate(&mut obj);
                    prefs.decorate(&mut obj);
                    track_hits.push(obj);
                }
                for (base_sc, t) in matched_pairs {
                    // Aggregate matching artists (checked across display name, pinyin, orig_credit, orig_names, composer)
                    let (ak, al, _) = crate::mirror::heur::group_for(t, 3);
                    let artist_raw = format!("{} {} {} {} {}", al, crate::text::pinyin_terms(&al), t.orig_credit, t.composer, t.orig_names);
                    let artist_norm = crate::text::search_norm(&artist_raw);
                    let artist_cmp: String = artist_norm.chars().filter(|c| !c.is_whitespace()).collect();
                    let a_boost = if bq.matches_strict(&artist_norm, &artist_cmp) {
                        100u32
                    } else {
                        bq.broad_score(&artist_norm, &artist_cmp)
                    };
                    let t_is_cls = crate::mirror::heur::is_classical(t);
                    if a_boost >= 20 {
                        let e = artist_map.entry(ak).or_insert_with(|| (crate::labels::display_credit(&al), t.id, 0, a_boost, t_is_cls));
                        e.2 += 1;
                        if a_boost > e.3 { e.3 = a_boost; }
                        if t_is_cls { e.4 = true; }
                    }
                    // Aggregate matching albums (boosting albums whose title or original album title matches directly!)
                    let (gk, gl, gd) = crate::mirror::heur::group_for(t, 1);
                    let alb_raw = format!("{} {} {} {}", gl, gd, crate::text::pinyin_terms(&gl), t.orig_names);
                    let alb_norm = crate::text::search_norm(&alb_raw);
                    let alb_cmp: String = alb_norm.chars().filter(|c| !c.is_whitespace()).collect();
                    let alb_boost = if bq.matches_strict(&alb_norm, &alb_cmp) { 100 } else { base_sc };
                    let e = album_map.entry(gk).or_insert_with(|| {
                        (
                            crate::labels::display_album(&gl, &gd),
                            crate::labels::display_credit(&gd),
                            t.year.clone(),
                            t.id,
                            t.audio_badge.clone(),
                            0,
                            alb_boost,
                            t_is_cls,
                        )
                    });
                    e.5 += 1;
                    if alb_boost > e.6 { e.6 = alb_boost; }
                    if t_is_cls { e.7 = true; }
                }

                let mut artists: Vec<(u32, usize, Value)> = artist_map
                    .into_iter()
                    .map(|(k, (name, aid, cnt, sc, has_cls))| (sc, cnt, json!({"id": k, "title": name, "artworkId": aid, "cover": format!("/api/artwork/{aid}"), "count": cnt, "includeClassical": has_cls})))
                    .collect();
                artists.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| b.1.cmp(&a.1)));
                let artists: Vec<Value> = artists.into_iter().take(6).map(|(_, _, v)| v).collect();

                let mut albums: Vec<(u32, usize, Value)> = album_map
                    .into_iter()
                    .map(|(k, (title, artist, year, aid, badge, cnt, sc, has_cls))| {
                        (sc, cnt, json!({"id": k, "title": title, "artist": artist, "year": year, "artworkId": aid, "cover": format!("/api/artwork/{aid}"), "audioBadge": badge, "count": cnt, "includeClassical": has_cls}))
                    })
                    .collect();
                albums.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| b.1.cmp(&a.1)));
                let albums: Vec<Value> = albums.into_iter().take(8).map(|(_, _, v)| v).collect();

                let lyrics_hits = if q_simp.chars().count() >= 2 {
                    store.search_lyrics_text(&raw_q, 6)
                } else {
                    vec![]
                };

                let tags_hits: Vec<Value> = all_tags
                    .into_iter()
                    .filter(|(t, _)| {
                        let th = format!("{} {}", t.to_lowercase(), crate::text::pinyin_terms(t));
                        tokens.iter().all(|tok| th.contains(tok))
                    })
                    .take(5)
                    .map(|(t, c)| json!({"tag": t, "count": c}))
                    .collect();

                let bm_hits: Vec<Value> = all_bookmarks
                    .into_iter()
                    .filter(|bm| {
                        let name = util::s(bm, "name");
                        let bh = format!("{} {}", name.to_lowercase(), crate::text::pinyin_terms(&name));
                        tokens.iter().all(|tok| bh.contains(tok))
                    })
                    .take(5)
                    .collect();

                return Ok(json!({
                    "ok": true,
                    "query": raw_q,
                    "artists": artists,
                    "albums": albums,
                    "tracks": track_hits,
                    "lyrics": lyrics_hits,
                    "tags": tags_hits,
                    "bookmarks": bm_hits,
                }));
            }
            "local-bookmarks" => {
                let uname = util::or(username.trim().to_lowercase(), "default");
                let kv_key = format!("local_bookmarks_v1:{uname}");
                let raw = store.get_kv(&kv_key, "[]");
                let mut list: Vec<Value> = match util::parse_json_or(&raw, json!([])) {
                    Value::Array(a) => a,
                    _ => vec![],
                };
                match util::or(util::st(body, "bookmarkOp"), &util::st(body, "op")).as_str() {
                    "save" => {
                        let name = util::clip(&util::st(body, "name"), 64);
                        if name.is_empty() {
                            return util::fail(400, "请输入书签名称");
                        }
                        let id = format!("lbm_{}", util::now_ms());
                        let entry = json!({
                            "id": id,
                            "name": name,
                            "sub": util::or(util::st(body, "sub"), "albums"),
                            "genre": util::st(body, "genre"),
                            "country": util::st(body, "country"),
                            "artist": util::st(body, "artist"),
                            "decade": util::st(body, "decade"),
                            "hiRes": util::b(body, "hiRes"),
                            "excludeGenre": util::st(body, "excludeGenre"),
                            "excludeCountry": util::st(body, "excludeCountry"),
                            "excludeArtist": util::st(body, "excludeArtist"),
                            "excludeDecade": util::st(body, "excludeDecade"),
                            "excludeHiRes": util::b(body, "excludeHiRes"),
                            "playedFilter": util::st(body, "playedFilter"),
                            "tag": util::st(body, "tag"),
                            "excludeTag": util::st(body, "excludeTag"),
                            "createdAt": util::now_secs(),
                        });
                        list.retain(|x| util::st(x, "name") != name);
                        list.insert(0, entry);
                        list.truncate(24);
                        store.set_kv(&kv_key, &util::to_json(&Value::Array(list.clone())));
                        return Ok(json!({"ok": true, "bookmarks": list}));
                    }
                    "delete" => {
                        let id = util::st(body, "id");
                        list.retain(|x| util::st(x, "id") != id);
                        store.set_kv(&kv_key, &util::to_json(&Value::Array(list.clone())));
                        return Ok(json!({"ok": true, "bookmarks": list}));
                    }
                    _ => return Ok(json!({"ok": true, "bookmarks": list})),
                }
            }
            "classical-compare-ai" => {
                if let Some(job) = body.get("job").filter(|v| !v.is_null()) {
                    let jid = util::py_str(job);
                    if !jid.is_empty() {
                        return self.ai.job(&jid).ok_or_else(|| ApiError::not_found("AI 对比任务不存在"));
                    }
                }
                let wk = util::st(body, "workKey");
                if wk.is_empty() {
                    return util::fail(400, "缺少 workKey");
                }
                let force = util::b(body, "force");
                let work = store.mirror.query_classical(DEVICE_ID, &json!({"workKey": wk})).unwrap_or_else(|| json!({}));
                let perfs = util::as_arr(work.get("performances"));
                if perfs.is_empty() {
                    return util::fail(404, "未找到该作品的录音版本");
                }
                let cache_key = format!("classical_compare_ai_v1:{}:{}", wk, perfs.len());
                if !force {
                    let cached = store.get_kv(&cache_key, "");
                    if !cached.trim().is_empty() {
                        return Ok(json!({"ok": true, "cached": true, "content": cached}));
                    }
                }
                let work_title = util::s(&work, "title");
                let comp = util::s(&work, "composer");
                let era = util::s(&work, "era");
                let mut lines = Vec::new();
                for (i, p) in perfs.iter().take(10).enumerate() {
                    let dur = util::i(p, "duration", 0);
                    let dur_str = if dur > 0 { format!("{}:{:02}", dur / 60, dur % 60) } else { "未知时长".into() };
                    lines.push(format!(
                        "版本 {}：演绎者={} | 专辑={} | 年份={} | 厂牌={} | 音质={} | 总时长={}",
                        i + 1,
                        util::or(util::s(p, "performerLine"), "未知"),
                        util::or(util::s(p, "album"), "未知"),
                        util::or(util::s(p, "year"), "未知"),
                        util::or(util::s(p, "label"), "未知"),
                        util::or(util::s(p, "audioBadge"), "无损"),
                        dur_str,
                    ));
                }
                let prompt = format!(
                    "你是一位资深古典音乐唱片评论家（类似《留声机》杂志与企鹅唱片指南风格）。请基于以下听众个人馆藏中的真实录音版本，撰写一份精炼、专业、富有洞察力的横向对比导赏（使用简体中文，约 350–550 字，分段落小标题呈现）：\n\n\
                    作曲家：{comp}（{era}）\n作品：{work_title}\n馆藏录音列表：\n{}\n\n\
                    请包含三个部分：\n1. **各版本风格与速度对比**（结合指挥/独奏/乐团特色、总时长差异分析演绎张力）\n2. **录音年代与厂牌声场特点**（如老版模拟温暖感 vs 现代高解析空间感）\n3. **首听与对比聆听建议**（明确给出「推荐先听哪一版」以及对比时最值得留意的乐段细节）\n\
                    不要编造列表中不存在的录音版本。",
                    lines.join("\n")
                );
                let ai_body = json!({
                    "messages": [
                        {"role": "system", "content": "你是权威古典音乐唱片评论家，擅长用凝练优美的中文对不同历史与现代录音版本进行横向导赏。"},
                        {"role": "user", "content": prompt}
                    ],
                    "max_tokens": 1100,
                    "temperature": 0.65,
                });
                let st_clone = store.clone();
                let ck_clone = cache_key.clone();
                let jid = self.ai.spawn_job(
                    ai_body,
                    Some(Box::new(move |res: &mut Value| {
                        let txt = util::s(res, "content");
                        if !txt.trim().is_empty() {
                            st_clone.set_kv(&ck_clone, txt.trim());
                        }
                    })),
                );
                return Ok(json!({"ok": true, "job": jid}));
            }
            "autodj" => {
                let enabled = util::b_or(body, "enabled", true);
                self.with_session(skey, |ps| {
                    ps.station_stopped = false;
                    ps.auto_dj = enabled;
                    self.persist_queue(ps);
                });
                return Ok(self.build_state(false, skey, username));
            }
            "classical-radio" => {
                let seed_id = util::py_int(body.get("seedTrackId").unwrap_or(&json!(0)), 0);
                let play_now = util::b_or(body, "play", true);
                let picked = self.with_session(skey, |ps| {
                    let eff_seed = if seed_id != 0 {
                        seed_id
                    } else {
                        ps.current().map(tid_of).unwrap_or(0)
                    };
                    let archived = self.store.preferences(username).ok()?.excluded;
                    let exclude = ps.queue.iter().map(tid_of).collect();
                    let pref = self.preferred_recordings_map(username);
                    let res = self.store.mirror.next_classical_radio_work(DEVICE_ID, eff_seed, &exclude, &archived, &pref, true)?;
                    let tracks = util::as_arr(res.get("tracks"));
                    if tracks.is_empty() {
                        return None;
                    }
                    let start_idx = ps.queue.len() as i64;
                    for t in tracks {
                        ps.queue.push(t.clone());
                        ps.unshuffled.push(t.clone());
                    }
                    ps.queue_revision += 1;
                    if play_now || ps.index < 0 {
                        self.select_index(ps, start_idx, true);
                        ps.play_intent = "auto";
                    }
                    self.persist_queue(ps);
                    Some(res)
                });
                let Some(mut res) = picked else {
                    return util::fail(404, "暂无可续播的古典作品");
                };
                res["state"] = self.build_state(false, skey, username);
                return Ok(res);
            }
            "classical-bookmarks" => {
                let uname = util::or(username.trim().to_lowercase(), "default");
                let kv_key = format!("classical_bookmarks_v1:{uname}");
                let raw = store.get_kv(&kv_key, "[]");
                let mut list: Vec<Value> = match util::parse_json_or(&raw, json!([])) {
                    Value::Array(a) => a,
                    _ => vec![],
                };
                match util::or(util::st(body, "bookmarkOp"), &util::st(body, "op")).as_str() {
                    "save" => {
                        let name = util::clip(&util::st(body, "name"), 64);
                        if name.is_empty() {
                            return util::fail(400, "请输入书签名称");
                        }
                        let id = format!("bm_{}", util::now_ms());
                        let entry = json!({
                            "id": id,
                            "name": name,
                            "tab": util::or(util::st(body, "tab"), "composers"),
                            "era": util::st(body, "era"),
                            "form": util::st(body, "form"),
                            "label": util::st(body, "label"),
                            "hiRes": util::b(body, "hiRes"),
                            "multiOnly": util::b(body, "multiOnly"),
                            "createdAt": util::now_secs(),
                        });
                        list.retain(|x| util::st(x, "name") != name);
                        list.insert(0, entry);
                        list.truncate(24);
                        store.set_kv(&kv_key, &util::to_json(&Value::Array(list.clone())));
                        return Ok(json!({"ok": true, "bookmarks": list}));
                    }
                    "delete" => {
                        let id = util::st(body, "id");
                        list.retain(|x| util::st(x, "id") != id);
                        store.set_kv(&kv_key, &util::to_json(&Value::Array(list.clone())));
                        return Ok(json!({"ok": true, "bookmarks": list}));
                    }
                    _ => return Ok(json!({"ok": true, "bookmarks": list})),
                }
            }
            "classical-insights" => {
                let target_u = if is_admin { util::st(body, "username") } else { username.trim().to_string() };
                let rows: Vec<(i64, String, String, i64, i64)> = {
                    let db = store.read_db();
                    if !target_u.is_empty() {
                        db.prepare("SELECT track_id, composer, title, played_ms, played_at FROM play_events WHERE username = ? ORDER BY played_at DESC LIMIT 3000")
                            .and_then(|mut s| s.query_map([&target_u], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?))).map(|it| it.flatten().collect()))
                            .unwrap_or_default()
                    } else {
                        db.prepare("SELECT track_id, composer, title, played_ms, played_at FROM play_events ORDER BY played_at DESC LIMIT 3000")
                            .and_then(|mut s| s.query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?))).map(|it| it.flatten().collect()))
                            .unwrap_or_default()
                    }
                };
                return Ok(store.mirror.classical_insights(DEVICE_ID, &rows));
            }
            "classical-guide-introductions" => {
                return Ok(store.classical_guide_introductions_payload());
            }
            "classical-recording-note" => {
                let wk = util::st(body, "workKey");
                let rk = util::or(util::st(body, "recordingKey"), &util::st(body, "albumKey"));
                let note = util::s(body, "note");
                let rating = util::i(body, "rating", 0);
                return store.set_classical_recording_note_for_user(&wk, &rk, &note, rating, username, is_admin);
            }
            "classical-notes-list" => {
                let min_rating = util::i(body, "minRating", 0).clamp(0, 5);
                let q = util::st(body, "query").to_lowercase();
                let raw = store.list_classical_recording_notes_for_user(username, is_admin);
                let mut enriched = Vec::new();
                for row in raw {
                    let rating = util::i(&row, "rating", 0);
                    if min_rating > 0 && rating < min_rating {
                        continue;
                    }
                    let wk = util::s(&row, "workKey");
                    let rk = util::s(&row, "recordingKey");
                    let note = util::s(&row, "note");
                    let mut item = row.clone();
                    if let Some(detail) = store.mirror.query_classical(DEVICE_ID, &json!({"workKey": wk})) {
                        item["workTitle"] = detail.get("title").cloned().unwrap_or_else(|| json!(""));
                        item["composer"] = detail.get("composer").cloned().unwrap_or_else(|| json!(""));
                        item["composerKey"] = detail.get("composerKey").cloned().unwrap_or_else(|| json!(""));
                        item["era"] = detail.get("era").cloned().unwrap_or_else(|| json!(""));
                        item["form"] = detail.get("form").cloned().unwrap_or_else(|| json!(""));
                        if let Some(perf) = util::as_arr(detail.get("performances")).iter().find(|p| {
                            util::s(p, "recordingKey") == rk || util::s(p, "albumKey") == rk
                        }) {
                            item["album"] = perf.get("album").cloned().unwrap_or_else(|| json!(""));
                            item["albumKey"] = perf.get("albumKey").cloned().unwrap_or_else(|| json!(""));
                            item["performerLine"] = perf.get("performerLine").cloned().unwrap_or_else(|| json!(""));
                            item["label"] = perf.get("label").cloned().unwrap_or_else(|| json!(""));
                            item["year"] = perf.get("year").cloned().unwrap_or_else(|| json!(""));
                            item["audioBadge"] = perf.get("audioBadge").cloned().unwrap_or_else(|| json!(""));
                            item["hiRes"] = perf.get("hiRes").cloned().unwrap_or_else(|| json!(false));
                            item["duration"] = perf.get("duration").cloned().unwrap_or_else(|| json!(0));
                            item["cover"] = perf.get("cover").cloned().unwrap_or_else(|| json!(""));
                        }
                    }
                    if !q.is_empty() {
                        let hay = format!(
                            "{} {} {} {} {} {}",
                            util::s(&item, "workTitle"),
                            util::s(&item, "composer"),
                            util::s(&item, "performerLine"),
                            util::s(&item, "album"),
                            note,
                            wk
                        )
                        .to_lowercase();
                        if !hay.contains(&q) {
                            continue;
                        }
                    }
                    enriched.push(item);
                }
                return Ok(json!({"ok": true, "total": enriched.len(), "items": enriched}));
            }
            "album-booklets" => {
                let tids: Vec<i64> = util::as_arr(body.get("trackIds")).iter().map(tid_of).filter(|&id| id < 0).collect();
                return Ok(json!({"ok": true, "booklets": store.discover_local_booklets(&tids)}));
            }
            "classical-prefer" => {
                let wk = util::st(body, "workKey");
                let ak = util::or(util::st(body, "recordingKey"), &util::st(body, "albumKey"));
                if wk.is_empty() {
                    return util::fail(400, "缺少 workKey");
                }
                let uname = username.trim().to_lowercase();
                let kv_key = if uname.is_empty() { "classical_preferred_v1".to_string() } else { format!("classical_preferred_v1:{uname}") };
                let raw = {
                    let r = store.get_kv(&kv_key, "");
                    if !r.is_empty() { r } else if is_admin { store.get_kv("classical_preferred_v1", "{}") } else { "{}".to_string() }
                };
                let mut map = match util::parse_json_or(&raw, json!({})) {
                    Value::Object(m) => m,
                    _ => Map::new(),
                };
                if ak.is_empty() {
                    map.remove(&wk);
                } else {
                    map.insert(wk.clone(), json!(ak));
                }
                let encoded = util::to_json(&Value::Object(map));
                store.set_kv(&kv_key, &encoded);
                if is_admin && !uname.is_empty() {
                    store.set_kv("classical_preferred_v1", &encoded);
                }
                return Ok(json!({"ok": true, "workKey": wk, "albumKey": ak}));
            }
            "classical" => {
                let uname = username.trim().to_lowercase();
                let pref_raw = if !uname.is_empty() {
                    let r = store.get_kv(&format!("classical_preferred_v1:{uname}"), "");
                    if !r.is_empty() { r } else if is_admin { store.get_kv("classical_preferred_v1", "{}") } else { "{}".to_string() }
                } else {
                    store.get_kv("classical_preferred_v1", "{}")
                };
                let pref_val = util::parse_json_or(&pref_raw, json!({}));
                let mut cmd = body.clone();
                let wk_single = util::s(body, "workKey");
                let ak_single = util::s(body, "albumKey");
                let mut note_keys: Vec<String> = Vec::new();
                if !wk_single.is_empty() {
                    note_keys.push(wk_single.clone());
                } else if let Some(arr) = body.get("workKeys").and_then(Value::as_array) {
                    for v in arr {
                        if let Some(s) = v.as_str() {
                            if !s.trim().is_empty() {
                                note_keys.push(s.trim().to_string());
                            }
                        }
                    }
                }
                let notes_val = if note_keys.is_empty() {
                    Value::Object(Map::new())
                } else {
                    let refs: Vec<&str> = note_keys.iter().map(String::as_str).collect();
                    Value::Object(store.classical_recording_notes_map_for_user(&refs, username, is_admin))
                };
                if let Value::Object(ref mut m) = cmd {
                    m.insert("_preferred".into(), pref_val);
                    m.insert("_notes".into(), notes_val);
                }
                let catalogue = ak_single.is_empty() && wk_single.is_empty();
                if catalogue && body.get("workKeys").is_some() {
                    return Ok(store.mirror.query_classical(DEVICE_ID, &cmd).unwrap_or_else(|| json!({"workDetails": []})));
                }
                let zh_pairs = if util::st(body, "query").is_empty() {
                    Vec::new()
                } else {
                    store.zh_dict_pairs()
                };
                let mut res = store.mirror.query_classical_with_dict(DEVICE_ID, &cmd, &zh_pairs).unwrap_or_else(|| json!({
                    "stats": {"works": 0, "composers": 0, "performers": 0, "albums": 0, "tracks": 0},
                    "composers": [], "performers": [], "albums": [], "works": [], "shuffledTracks": [],
                }));
                if !ak_single.is_empty() {
                    let tids: Vec<i64> = util::as_arr(res.get("tracks")).iter().map(tid_of).filter(|&id| id < 0).take(12).collect();
                    res["booklets"] = json!(store.discover_local_booklets(&tids));
                } else if !wk_single.is_empty() {
                    if let Some(perfs) = res.get_mut("performances").and_then(Value::as_array_mut) {
                        for p in perfs.iter_mut() {
                            let tids: Vec<i64> = util::as_arr(p.get("tracks")).iter().map(tid_of).filter(|&id| id < 0).take(2).collect();
                            p["booklets"] = json!(store.discover_local_booklets(&tids));
                        }
                    }
                }
                if catalogue {
                    let uname = util::or(username.trim().to_lowercase(), "default");
                    let bm_raw = store.get_kv(&format!("classical_bookmarks_v1:{uname}"), "[]");
                    res["bookmarks"] = util::parse_json_or(&bm_raw, json!([]));
                }
                if util::b(body, "album") {
                    let ids: Vec<i64> = util::as_arr(res.get("tracks")).iter().take(20).map(tid_of).collect();
                    if !ids.is_empty() {
                        store.trigger_enrich_tracks(&ids);
                    }
                }
                return Ok(res);
            }
            "recent" => {
                let tracks = store.recent_for_user(username,util::i(body, "limit",100))?;
                return Ok(json!({"tracks": tracks, "total": tracks.len(), "next": -1}));
            }
            "play-list" => {
                let raw_list: Vec<Value> = match body.get("tracks").filter(|v| util::truthy(v)) {
                    Some(Value::Array(a)) => a.clone(),
                    _ => util::as_arr(body.get("ids")).to_vec(),
                };
                let cycle = util::b(body, "orderedCycle");
                let hydrated: Vec<Value> = raw_list.iter().filter_map(|t| {
                    // A stale title from the client cannot replace a missing local movement.
                    let item = if cycle && util::i(t, "id", 0) < 0 { &t["id"] } else { t };
                    let mut track = self.hydrate_track(item)?;
                    crate::sources::store::Store::carry_recommendation(t, &mut track);
                    Some(track)
                }).collect();
                if cycle {
                    if hydrated.len() != raw_list.len() {
                        return util::fail(400, "部分乐章已不在曲库中，请刷新后重试");
                    }
                    let mut seen = HashSet::new();
                    let mismatch = body.get("ids").and_then(Value::as_array).is_some_and(|ids| {
                        !ids.iter().map(|v| util::py_int(v, 0)).eq(hydrated.iter().map(tid_of))
                    });
                    if mismatch || hydrated.iter().any(|t| !seen.insert(tid_of(t))) {
                        return util::fail(400, "整套曲目重复或顺序不一致");
                    }
                }
                if hydrated.is_empty() {
                    return util::fail(400, "没有可播放的曲目");
                }
                let start = if cycle { 0 } else { util::i(body, "index", 0).clamp(0, hydrated.len() as i64 - 1) };
                let shuffle = !cycle && util::b(body, "shuffle");
                let has_index = body.get("index").is_some();
                let pos = if cycle { 0 } else { util::i(body, "position", 0) };
                self.with_session(skey, |ps| {
                    ps.radio = None;
                    ps.station_stopped = false;
                    if cycle && ps.repeat == 2 {
                        ps.repeat = 0;
                    }
                    let previous = ps.current().map(tid_of);
                    ps.unshuffled = hydrated.clone();
                    if shuffle {
                        ps.shuffle = true;
                        let picked = if has_index { hydrated[start as usize].clone() } else { hydrated.choose(&mut rand::thread_rng()).cloned().unwrap() };
                        let mut rest: Vec<Value> = hydrated.iter().filter(|t| t["id"] != picked["id"]).cloned().collect();
                        rest.shuffle(&mut rand::thread_rng());
                        ps.queue = std::iter::once(picked).chain(rest).collect();
                        ps.queue_revision += 1;
                        self.select_index(ps, 0, true);
                    } else {
                        ps.shuffle = false;
                        ps.queue = hydrated;
                        ps.queue_revision += 1;
                        self.select_index(ps, start, true);
                    }
                    ps.note_selection(previous, body);
                    if pos > 0 {
                        ps.position_ms = pos;
                        ps.state_time = util::now_f64();
                    }
                });
                return Ok(self.build_state(false, skey, username));
            }
            "song" => {
                let item = body.get("track").filter(|v| util::truthy(v)).or(body.get("id")).cloned().unwrap_or(Value::Null);
                let tr = self.hydrate_track(&item).ok_or_else(|| ApiError::not_found("找不到该曲目"))?;
                let mode = util::or(util::s(body, "mode"), "play").to_lowercase();
                self.with_session(skey, |ps| {
                    let insert_at = if ps.index >= 0 && (ps.index as usize) < ps.queue.len() { ps.index as usize + 1 } else { ps.queue.len() };
                    if mode == "next" {
                        let was_empty = ps.queue.is_empty();
                        ps.queue.insert(insert_at, tr);
                        ps.queue_revision += 1;
                        if was_empty {
                            self.select_index(ps, 0, true);
                        } else {
                            self.persist_queue(ps);
                        }
                        return;
                    }
                    let previous = ps.current().map(tid_of);
                    if let Some(i) = ps.queue.iter().position(|e| e["id"] == tr["id"]) {
                        self.select_index(ps, i as i64, true);
                        ps.note_selection(previous, body);
                        return;
                    }
                    ps.queue.insert(insert_at, tr);
                    ps.queue_revision += 1;
                    self.select_index(ps, insert_at as i64, true);
                    ps.note_selection(previous, body);
                });
                return Ok(self.build_state(false, skey, username));
            }
            "lyrics" => {
                let tid = util::py_int(body.get("id").unwrap_or(&json!(0)), 0);
                if tid > 0 {
                    let mut res = match classify_online_track_id(tid).0 {
                        "tidal" => self.hub.tidal_lyrics(tid),
                        "netease" => self.hub.netease_lyrics(tid),
                        _ => json!({"lyrics": "", "subtitles": ""}),
                    };
                    if !util::b(&res, "lyrics") {
                        let q_tr = self.with_session(skey, |ps| ps.queue.iter().find(|t| tid_of(t) == tid).cloned());
                        if let Some(q) = q_tr.filter(|q| util::b(q, "title")) {
                            let qs = format!("{} {}", util::s(&q, "title"), util::s(&q, "artist")).trim().to_string();
                            let lrc_client = self.hub.lyrics_client();
                            for it in lrclib_search(&lrc_client, &qs, 6).iter().take(3) {
                                let txt = util::or(util::s(it, "syncedLyrics"), &util::s(it, "plainLyrics"));
                                if !txt.is_empty() {
                                    res = json!({"lyrics": txt, "subtitles": util::s(it, "syncedLyrics")});
                                    break;
                                }
                            }
                        }
                    }
                    return Ok(services::attach_cached_translation(store, tid, res));
                }
                return Ok(services::attach_cached_translation(store, tid, store.read_lyrics(tid, false)));
            }
            "lyrics-translate" => {
                return services::translate_lyrics(store, &self.hub, &self.ai, util::py_int(body.get("id").unwrap_or(&json!(0)), 0), &util::st(body, "lyrics"), util::b(body, "force"))
            }
            "listening-guide" => {
                let tid = util::py_int(body.get("id").unwrap_or(&json!(0)), 0);
                if util::b(body, "generate") {
                    return self.start_listening_guide(tid);
                }
                if util::b(body, "job") {
                    return self.ai.job(&util::s(body, "job")).ok_or_else(|| ApiError::not_found("导聆任务不存在"));
                }
                return Ok(store.read_lyrics(tid, true));
            }
            "lyrics-missing" => return Ok(store.mirror.query_lyrics_missing(DEVICE_ID, body).unwrap_or_else(|| json!({"tracks": [], "total": 0, "next": -1}))),
            "lyrics-candidates" => {
                let auto = util::b(body, "auto");
                let ct = if auto { None } else { body.get("title").filter(|v| !v.is_null()).map(|v| util::py_str(v).trim().to_string()) };
                let ca = if auto { None } else { body.get("artist").filter(|v| !v.is_null()).map(|v| util::py_str(v).trim().to_string()) };
                let cq = if auto { String::new() } else { util::st(body, "query") };
                return self.search_lyrics_candidates(util::py_int(body.get("id").unwrap_or(&json!(0)), 0), ct, ca, &cq);
            }
            "lyrics-preview" => return Ok(self.fetch_candidate_lyrics(&util::s(body, "source"), &util::s(body, "track"))),
            "verify-lossless" => {
                let ids = match body.get("ids").filter(|v| util::truthy(v)) {
                    Some(Value::Array(a)) => a.clone(),
                    _ => if util::b(body, "id") { vec![body["id"].clone()] } else { vec![] },
                };
                return self.verify_tracks_lossless(&ids, username);
            }
            "release-radar" => return Ok(self.get_release_radar()),
            "release-radar-scan" => return Ok(self.trigger_release_radar_scan(body.get("artists"), util::b(body, "sync"), username)),
            "release-radar-watchlist" => return Ok(self.save_release_radar_config(body.get("watchlist"), body.get("autoScanHours"), username)),
            "lyrics-save" => {
                let tid = util::py_int(body.get("id").unwrap_or(&json!(0)), 0);
                let cand = util::s(body, "track");
                let mut text = util::st(body, "lyrics");
                if text.is_empty() && !cand.is_empty() {
                    let f = self.fetch_candidate_lyrics(&util::s(body, "source"), &cand);
                    text = util::st(&f, "synced");
                    if text.is_empty() && (util::b(body, "plain") || !util::b(&f, "synced")) {
                        text = util::or(util::s(&f, "plain"), &util::s(&f, "lyrics")).trim().to_string();
                    }
                }
                if text.is_empty() {
                    return util::fail(400, "歌词内容为空");
                }
                let res = store.save_lyrics(tid, &text, false)?;
                for ps in self.sessions.lock().values_mut() {
                    let mut changed = false;
                    for qt in ps.queue.iter_mut().chain(ps.unshuffled.iter_mut()) {
                        if tid_of(qt) == tid {
                            qt["lyrics"] = json!("synced");
                            changed = true;
                        }
                    }
                    if changed {
                        ps.queue_revision += 1;
                    }
                }
                return Ok(res);
            }
            "listening-stats" => {
                let target_user = if is_admin { util::or(util::st(body, "username"), username) } else { username.to_string() };
                return Ok(store.get_listening_stats(util::i(body, "days", 30), &target_user));
            }
            "lyrics-status" => {
                let st = self.health.enrich_status();
                return Ok(json!({"running": st["running"], "done": st["done"], "total": st["total"], "matched": st["fixed"], "current": st["current"]}));
            }
            "lyrics-stop" => {
                let st = self.health.stop_batch_enrich();
                return Ok(json!({"running": st["running"], "done": st["done"], "total": st["total"], "matched": st["fixed"]}));
            }
            "lyrics-fill" => {
                let st = self.health.start_batch_enrich("lyrics", util::i(body, "limit", 100), username);
                return Ok(json!({"running": st["running"], "done": st["done"], "total": st["total"], "matched": st["fixed"]}));
            }
            "album-notes" => {
                let tid = util::py_int(body.get("id").unwrap_or(&json!(0)), 0);
                let key = store
                    .get_track_record(tid)
                    .map(|r| util::or(util::s(&Value::Object(r.meta), "album"), &tid.to_string()).to_lowercase())
                    .unwrap_or_else(|| tid.to_string());
                let uname = username.trim().to_lowercase();
                let kv_key = if uname.is_empty() { format!("album_notes:{key}") } else { format!("album_notes_v2:{uname}:{key}") };
                if util::b(body, "notes") {
                    let serialized = util::to_json(&body["notes"]);
                    store.set_kv(&kv_key, &serialized);
                    if is_admin && !uname.is_empty() {
                        store.set_kv(&format!("album_notes:{key}"), &serialized);
                    }
                    return Ok(json!({"ok": true}));
                }
                let saved = {
                    let r = store.get_kv(&kv_key, "");
                    if !r.is_empty() { r } else if is_admin { store.get_kv(&format!("album_notes:{key}"), "") } else { String::new() }
                };
                if saved.is_empty() {
                    return Ok(json!({"notes": null}));
                }
                return Ok(json!({"notes": serde_json::from_str::<Value>(&saved).unwrap_or(json!(saved))}));
            }
            "create" => return store.create_playlist_for_user(&util::or(util::s(body, "name"), &util::s(body, "playlist")), username, is_admin),
            "delete" => {
                let pname = util::or(util::s(body, "name"), &util::s(body, "playlist"));
                store.assert_playlist_writable(&pname, username, is_admin)?;
                return store.delete_playlist(&pname);
            }
            "playlist-add" | "playlist-remove" => {
                let pname = util::or(util::s(body, "playlist"), &util::s(body, "name"));
                store.assert_playlist_writable(&pname, username, is_admin)?;
                let desc = body.get("description").and_then(Value::as_str);
                let cover = body.get("coverUrl").and_then(Value::as_str);
                if let Some(Value::Array(items)) = body.get("items") {
                    return store.playlist_modify_hybrid(&pname, items, action == "playlist-add", desc, cover);
                }
                if let Some(tr @ Value::Object(_)) = body.get("track") {
                    return store.playlist_modify_hybrid(&pname, std::slice::from_ref(tr), action == "playlist-add", desc, cover);
                }
                let ids: Vec<i64> = match body.get("ids") {
                    Some(Value::Array(a)) => a.iter().filter(|x| !x.is_null()).map(|x| util::py_int(x, 0)).collect(),
                    _ => body.get("id").filter(|v| !v.is_null()).map(|v| vec![util::py_int(v, 0)]).unwrap_or_default(),
                };
                let items: Vec<Value> = ids.into_iter().filter(|&i| i != 0).map(|i| json!({"id": i})).collect();
                return store.playlist_modify_hybrid(&pname, &items, action == "playlist-add", desc, cover);
            }
            "playlist-detail" => {
                let pname = util::or(util::s(body, "playlist"), &util::s(body, "name"));
                let mut detail = store.playlist_detail_for_user(&pname, username)?;
                store.preferences(username)?.decorate_tracks(&mut detail);
                return Ok(detail);
            }
            "playlist-summaries" => {
                return Ok(json!({"ok": true, "playlists": store.list_playlists_summary_for_user(username, is_admin)}));
            }
            "playlist-reorder" => {
                let pname = util::or(util::s(body, "playlist"), &util::s(body, "name"));
                store.assert_playlist_writable(&pname, username, is_admin)?;
                let ids: Vec<i64> = util::as_arr(body.get("ids"))
                    .iter()
                    .map(|x| util::py_int(x, 0))
                    .filter(|&i| i != 0)
                    .collect();
                return store.playlist_reorder(&pname, &ids);
            }
            "playlist-update-meta" => {
                let pname = util::or(util::s(body, "playlist"), &util::s(body, "name"));
                store.assert_playlist_writable(&pname, username, is_admin)?;
                let new_name = body.get("newName").and_then(Value::as_str);
                let desc = body.get("description").and_then(Value::as_str);
                let cover = body.get("coverUrl").and_then(Value::as_str);
                return store.playlist_update_meta(&pname, new_name, desc, cover);
            }
            "local-favorite" => {
                let fav = body.get("favorite").filter(|v| !v.is_null()).map(util::truthy);
                return store.toggle_favorite_for_user(util::py_int(body.get("id").unwrap_or(&json!(0)), 0), fav, username, is_admin);
            }
            "genre-update" => return Ok(store.update_genres(body.get("albumGenres"), body.get("trackGenres"))),
            "delete-tracks" | "delete-album" => {
                let delete_files = util::b(body, "deleteFiles");
                let mut ids: Vec<i64> = match body.get("ids") {
                    Some(Value::Array(a)) => a
                        .iter()
                        .filter_map(|v| v.as_i64().or_else(|| v.as_str().and_then(|s| s.trim().parse().ok())))
                        .collect(),
                    _ => body
                        .get("id")
                        .and_then(|v| v.as_i64().or_else(|| v.as_str().and_then(|s| s.trim().parse().ok())))
                        .map(|i| vec![i])
                        .unwrap_or_default(),
                };
                if ids.is_empty() && action == "delete-album" {
                    let group = util::st(body, "group");
                    if !group.is_empty() {
                        let extra = crate::mirror::LocalFocusExtra {
                            include_classical: true,
                            ..Default::default()
                        };
                        let q = json!({"category": 1, "group": group, "limit": 5000, "includeClassical": true});
                        if let Some(res) = store.mirror.query_local_with_extra(DEVICE_ID, &q, &extra) {
                            ids = util::as_arr(res.get("tracks")).iter().map(tid_of).filter(|&i| i < 0).collect();
                        }
                    }
                }
                if ids.is_empty() {
                    return util::fail(400, "未找到可删除的曲库曲目");
                }
                let res = store.delete_library_tracks(&ids, delete_files)?;
                let removed = util::i(&res, "removed", 0);
                let del_files = util::i(&res, "deletedFiles", 0);
                let label = if action == "delete-album" { "专辑" } else { "歌曲" };
                let title = util::st(body, "title");
                let suffix = if title.is_empty() { String::new() } else { format!("「{title}」") };
                self.logs.add(
                    "WARN",
                    "library",
                    &format!("删除{label}{suffix}: 移除 {removed} 首索引记录{}", if delete_files { format!("，删除 {del_files} 个源文件") } else { "（保留源文件）".into() }),
                    username,
                );
                return Ok(res);
            }
            _ => {}
        }
        let q = util::st(body, "query");
        let offset = util::i(body, "offset", 0).max(0);
        let kind = util::or(util::s(body, "kind"), "ALBUM").to_uppercase();
        let col = util::or(util::s(body, "collection"), &util::s(body, "id"));
        let hub = &self.hub;
        let r: ApiResult<Value> = match action.as_str() {
            "tidal-search" => hub.tidal_search_tracks(&q, offset).map(|t| json!({"tracks": t})),
            "tidal-collections" => hub.tidal_collections(&kind, &q, offset).map(|c| json!({"collections": c})),
            "tidal-collection" => hub.tidal_collection_tracks(&kind, &col, offset).map(|t| json!({"tracks": t})),
            "tidal-artist-albums" => hub.tidal_artist_albums(&col).map(|c| json!({"collections": c})),
            "tidal-favorites" => hub.tidal_favorites(offset),
            "tidal-favorite" => hub.tidal_toggle_favorite(util::py_int(body.get("id").unwrap_or(&json!(0)), 0), util::b_or(body, "enabled", true)),
            "tidal-audio-spec" => hub
                .tidal_resolve_stream(util::py_int(body.get("id").unwrap_or(&json!(0)), 0), "HI_RES_LOSSLESS")
                .map(|s| json!({"bitDepth": s.get("bitDepth").cloned().unwrap_or(json!(0)), "sampleRate": s.get("sampleRate").cloned().unwrap_or(json!(0))})),
            "qobuz-discovery" => hub.qobuz_discovery(&util::s(body, "feed"), offset)
                .map(|items| json!({"collections": items, "feed": util::s(body, "feed")})),
            "qobuz-search" => hub.qobuz_search_tracks(&q, offset).map(|t| json!({"tracks": t})),
            "qobuz-collections" => hub.qobuz_collections(&kind, &q, offset).map(|c| json!({"collections": c})),
            "qobuz-collection" => hub.qobuz_collection_tracks(&kind, &col, offset).map(|t| json!({"tracks": t})),
            "qobuz-artist-albums" => hub.qobuz_artist_albums(&col).map(|c| json!({"collections": c})),
            "netease-recommended" => hub.netease_recommended(),
            "netease-search" => hub.netease_search_tracks(&q, offset).map(|t| json!({"tracks": t})),
            "netease-collections" => hub.netease_collections(&kind, &q, offset).map(|c| json!({"collections": c})),
            "netease-collection" => hub.netease_collection_tracks(&kind, &col, offset).map(|t| json!({"tracks": t})),
            "netease-artist-albums" => hub.netease_artist_albums(&col).map(|c| json!({"collections": c})),
            _ => return Ok(json!({"ok": true})),
        };
        r.map_err(|e| ApiError::bad(e.message))
    }

    fn start_listening_guide(self: &Arc<Self>, tid: i64) -> ApiResult<Value> {
        let rec = self.store.get_track_record(tid).ok_or_else(|| ApiError::not_found("找不到该曲目"))?;
        let m = Value::Object(rec.meta);
        let (orig_t, orig_a, orig_alb) = self.store.original_track_names(tid, &m);
        let disp_t = util::st(&m, "title");
        let disp_a = util::st(&m, "artist");
        let disp_alb = util::st(&m, "album");
        let fmt_pair = |orig: &str, disp: &str| -> String {
            if !orig.is_empty() && !disp.is_empty() && !orig.eq_ignore_ascii_case(disp) {
                format!("{orig}（中文译名：{disp}）")
            } else if !orig.is_empty() {
                orig.to_string()
            } else if !disp.is_empty() {
                disp.to_string()
            } else {
                "None".to_string()
            }
        };
        let prompt = format!(
            "请为无损曲目《{}》（艺人：{}，专辑：{}，作曲：{}，时长：{}秒）撰写带 LRC 时间轴（[mm:ss.00] 导聆文字）的中文分段聆听指南，8到14行，只输出 LRC 行。",
            fmt_pair(&orig_t, &disp_t),
            fmt_pair(&orig_a, &disp_a),
            fmt_pair(&orig_alb, &disp_alb),
            util::or(util::s(&m, "composer"), "未知"),
            if util::b(&m, "duration") { util::py_str(&m["duration"]) } else { "180".into() }
        );
        let (endpoint_ok, _) = (true, ());
        let _ = endpoint_ok;
        let store = self.store.clone();
        let job = self.ai.spawn_job(
            json!({"messages": [{"role": "user", "content": prompt}]}),
            Some(Box::new(move |rec: &mut Value| {
                let content = util::s(rec, "content");
                if !content.is_empty() {
                    let _ = store.save_lyrics(tid, &content, true);
                    rec["lyrics"] = json!(content);
                    rec["subtitles"] = json!(content);
                }
            })),
        );
        Ok(json!({"job": job, "pending": true}))
    }

    // ------------------------------------------------------------------ lyrics candidates

    pub fn fetch_candidate_lyrics(&self, source: &str, cand: &str) -> Value {
        if let Some(c) = self.lrc_cache.lock().get(cand).cloned() {
            let mut synced = util::st(&c, "synced");
            let mut plain = util::st(&c, "plain");
            if synced.is_empty() && plain.is_empty() {
                let raw = util::st(&c, "lyrics");
                if is_synced_lrc(&raw) {
                    synced = raw;
                } else {
                    plain = raw;
                }
            }
            let lyr = util::or(synced.clone(), &plain);
            return json!({"synced": synced, "plain": plain, "lyrics": lyr, "subtitles": synced});
        }
        let src = source.trim().to_lowercase();
        let parse_id = |c: &str| c.split_once(':').map(|(_, b)| b).unwrap_or(c).parse::<i64>().ok();
        let raw = if cand.starts_with("netease:") || src == "网易云" || src == "netease" {
            parse_id(cand).map(|t| { let r = self.hub.netease_lyrics(t); util::or(util::s(&r, "subtitles"), &util::s(&r, "lyrics")) }).unwrap_or_default()
        } else if cand.starts_with("tidal:") || src == "tidal" {
            parse_id(cand).map(|t| { let r = self.hub.tidal_lyrics(t); util::or(util::s(&r, "subtitles"), &util::s(&r, "lyrics")) }).unwrap_or_default()
        } else {
            String::new()
        };
        let raw = raw.trim().to_string();
        let synced = if is_synced_lrc(&raw) { raw.clone() } else { String::new() };
        let plain = if synced.is_empty() { raw.clone() } else { String::new() };
        if !raw.is_empty() && !cand.is_empty() {
            let mut cache = self.lrc_cache.lock();
            if cache.len() >= 500 {
                cache.clear();
            }
            cache.insert(cand.to_string(), json!({"synced": synced, "plain": plain, "lyrics": raw}));
        }
        json!({"synced": synced, "plain": plain, "lyrics": raw, "subtitles": synced})
    }

    fn search_lyrics_candidates(&self, tid: i64, custom_title: Option<String>, custom_artist: Option<String>, custom_query: &str) -> ApiResult<Value> {
        let rec = self.store.get_track_record(tid).ok_or_else(|| ApiError::not_found("找不到该曲目"))?;
        let meta = Value::Object(rec.meta);
        let (disp_t, disp_a) = (util::st(&meta, "title"), util::st(&meta, "artist"));
        let (orig_t, orig_a, _) = self.store.original_track_names(tid, &meta);
        let (dt, da) = (
            if orig_t.is_empty() { disp_t.clone() } else { orig_t.clone() },
            if orig_a.is_empty() { disp_a.clone() } else { orig_a.clone() },
        );
        let dur = util::i(&meta, "duration", 0);
        // If caller passed the translated or merged display name unchanged, still prefer original names!
        let mixed_t = if !orig_t.is_empty() && !disp_t.is_empty() { format!("{disp_t} ({orig_t})") } else { String::new() };
        let mixed_a = if !orig_a.is_empty() && !disp_a.is_empty() { format!("{disp_a} ({orig_a})") } else { String::new() };
        let merged_a = self.store.get_remote_track(tid).map(|rt| util::st(&rt, "artist")).unwrap_or_default();
        let custom_title = custom_title.map(|v| {
            if !orig_t.is_empty() && (v == disp_t || (!mixed_t.is_empty() && v == mixed_t)) { orig_t.clone() } else { v }
        });
        let custom_artist = custom_artist.map(|v| {
            if !orig_a.is_empty() && (v == disp_a || (!mixed_a.is_empty() && v == mixed_a) || (!merged_a.is_empty() && v == merged_a)) {
                orig_a.clone()
            } else {
                v
            }
        });
        let custom = custom_title.is_some() || custom_artist.is_some();
        let st = custom_title.unwrap_or(dt.clone());
        let sa = custom_artist.unwrap_or(da.clone());
        let q = if custom { format!("{st} {sa}").trim().to_string() } else if !custom_query.is_empty() { custom_query.to_string() } else { format!("{dt} {da}").trim().to_string() };
        if q.is_empty() {
            return Ok(json!({"candidates": [], "searchTitle": st, "searchArtist": sa}));
        }
        {
            let mut c = self.lrc_cache.lock();
            if c.len() > 500 {
                c.clear();
            }
        }
        let want_t = norm_lyrics_key(&clean_lyrics_title(if st.is_empty() { &q } else { &st }));
        let want_a = norm_lyrics_key(&sa);
        let alt_t = norm_lyrics_key(&clean_lyrics_title(&disp_t));
        let alt_a = norm_lyrics_key(&disp_a);
        let is_match = |t: &str, a: &str, d: i64| -> bool {
            let tk = norm_lyrics_key(&clean_lyrics_title(t));
            if tk.is_empty() {
                return false;
            }
            let title_hit = (!want_t.is_empty() && (tk == want_t || tk.contains(&want_t) || want_t.contains(&tk)))
                || (!alt_t.is_empty() && (tk == alt_t || tk.contains(&alt_t) || alt_t.contains(&tk)));
            if !title_hit {
                return false;
            }
            if !want_a.is_empty() || !alt_a.is_empty() {
                let ak = norm_lyrics_key(a);
                if !ak.is_empty() {
                    let art_hit = (!want_a.is_empty() && (ak.contains(&want_a) || want_a.contains(&ak)))
                        || (!alt_a.is_empty() && (ak.contains(&alt_a) || alt_a.contains(&ak)));
                    if !art_hit {
                        return false;
                    }
                }
            }
            !(dur > 0 && d > 0 && (dur - d).abs() > 18)
        };
        let mut cands: Vec<Value> = Vec::new();
        let mut seen = std::collections::HashSet::new();
        let mut run = |qt: &str, cands: &mut Vec<Value>| {
            if let Ok(tracks) = self.hub.netease_search_tracks(qt, 0) {
                for t in tracks.iter().take(10) {
                    let cid = format!("netease:{}", tid_of(t));
                    if !seen.insert(cid.clone()) {
                        continue;
                    }
                    let (ct, ca, cd) = (util::s(t, "title"), util::s(t, "artist"), util::i(t, "duration", 0));
                    cands.push(json!({"id": cid, "source": "网易云", "title": ct, "artist": ca, "album": util::s(t, "album"), "duration": cd, "synced": true, "match": is_match(&ct, &ca, cd)}));
                }
            }
            let lrc_client = self.hub.lyrics_client();
            for it in lrclib_search(&lrc_client, qt, 5).iter().take(10) {
                let synced = util::st(it, "syncedLyrics");
                let plain = util::st(it, "plainLyrics");
                let lrc = util::or(synced.clone(), &plain);
                if lrc.is_empty() {
                    continue;
                }
                let cid = format!("lrclib:{}", util::py_str(it.get("id").unwrap_or(&Value::Null)));
                if !seen.insert(cid.clone()) {
                    continue;
                }
                self.lrc_cache.lock().insert(cid.clone(), json!({"synced": synced, "plain": plain, "lyrics": lrc}));
                let (ct, ca) = (util::s(it, "trackName"), util::s(it, "artistName"));
                let cd = util::py_round(util::f(it, "duration", 0.0));
                cands.push(json!({"id": cid, "source": "LRCLIB", "title": ct, "artist": ca, "album": util::s(it, "albumName"), "duration": cd, "synced": !synced.is_empty(), "match": is_match(&ct, &ca, cd)}));
            }
            if util::b(self.hub.status_summary().get("tidal").unwrap_or(&Value::Null), "loggedIn") {
                if let Ok(tracks) = self.hub.tidal_search_tracks(qt, 0) {
                    for t in tracks.iter().take(6) {
                        let cid = format!("tidal:{}", tid_of(t));
                        if !seen.insert(cid.clone()) {
                            continue;
                        }
                        let (ct, ca, cd) = (util::s(t, "title"), util::s(t, "artist"), util::i(t, "duration", 0));
                        cands.push(json!({"id": cid, "source": "TIDAL", "title": ct, "artist": ca, "album": util::s(t, "album"), "duration": cd, "synced": true, "match": is_match(&ct, &ca, cd)}));
                    }
                }
            }
        };
        run(&q, &mut cands);
        if cands.is_empty() {
            let cleaned = clean_lyrics_title(&st);
            let fb = if cleaned.is_empty() { String::new() } else { format!("{cleaned} {sa}").trim().to_string() };
            if !fb.is_empty() && fb != q {
                run(&fb, &mut cands);
            }
            if cands.is_empty() && !cleaned.is_empty() && cleaned != q && cleaned != fb {
                run(&cleaned, &mut cands);
            }
        }
        cands.sort_by_key(|c| (!util::b(c, "match"), util::s(c, "source") != "网易云"));
        Ok(json!({"candidates": cands, "searchTitle": st, "searchArtist": sa}))
    }
}

static CLEAN_TITLE: LazyLock<Regex> =
    LazyLock::new(|| rx(r"(?i)\s*[\(\[（【][^)\]）】]*(?:live|remaster|deluxe|version|ver\.|edit|mix|现场|伴奏)[^)\]）】]*[\)\]）】]"));
static NORM_LYR: LazyLock<Regex> = LazyLock::new(|| rx(r#"[\s\-_.,'"!?()（）【】\[\]/·•]+"#));
static SYNCED_LRC: LazyLock<Regex> = LazyLock::new(|| rx(r"(?m)^\s*\[\d{1,4}:\d{2}"));
static WS: LazyLock<Regex> = LazyLock::new(|| rx(r"\s+"));

pub fn clean_lyrics_title(t: &str) -> String {
    WS.replace_all(&CLEAN_TITLE.replace_all(t, ""), " ").trim().to_string()
}

pub fn norm_lyrics_key(t: &str) -> String {
    NORM_LYR.replace_all(&t.to_lowercase(), "").into_owned()
}

static CLEAN_EDITION: LazyLock<Regex> = LazyLock::new(|| {
    rx(r"(?i)\s*[\(\[（【][^)\]）】]*(?:remaster|deluxe|edition|special|expanded|bonus|anniversary|sacd|dsd|hi-?res|flac|24\s*-?bit|16\s*-?bit|96\s*khz|192\s*khz|48\s*khz|44\.1\s*khz|mqa|mqs|xr?cd|shm|lp|vinyl|母带|典藏|再版|黑胶|珍藏|无损|复刻|版本)[^)\]）】]*[\)\]）】]")
});

pub fn normalize_album_edition_key(title: &str) -> String {
    let stripped = CLEAN_EDITION.replace_all(title, " ");
    let collapsed = WS.replace_all(stripped.trim(), " ").to_lowercase();
    NORM_LYR.replace_all(&collapsed, "").into_owned()
}

pub fn is_synced_lrc(t: &str) -> bool {
    SYNCED_LRC.is_match(t)
}
