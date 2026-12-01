//! Local cache → cloud drive archiving (port of `archive_manager.py`): rate-limited uploads,
//! size verification, zero-loss track migration (ids, favorites, plays kept) and an off-peak
//! scheduler.

use crate::probe;
use crate::services::AdminLog;
use crate::sources::Store;
use crate::util::{self, ApiResult};
use parking_lot::Mutex;
use serde_json::{json, Map, Value};
use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

pub struct Archive {
    store: Arc<Store>,
    logs: Arc<AdminLog>,
    state: Mutex<Value>,
    stop: AtomicBool,
}

fn idle_state() -> Value {
    json!({
        "running": false, "sourceId": "", "targetSourceId": "", "totalTracks": 0, "completedTracks": 0,
        "failedTracks": 0, "totalBytes": 0, "sentBytes": 0, "speedBps": 0, "currentFile": "", "deleteLocal": false,
        "maxMbps": 0.0, "startedAt": 0, "finishedAt": 0, "lastError": "", "errors": [],
    })
}

fn dirname(p: &str) -> &str {
    p.rfind('/').map(|i| &p[..i]).unwrap_or("")
}

fn basename(p: &str) -> &str {
    p.rsplit('/').next().unwrap_or(p)
}

impl Archive {
    pub fn new(store: Arc<Store>, logs: Arc<AdminLog>) -> Arc<Self> {
        Arc::new(Self { store, logs, state: Mutex::new(idle_state()), stop: AtomicBool::new(false) })
    }

    pub fn load_config(&self) -> Value {
        let mut cfg = json!({"enabled": false, "sourceId": "", "targetSourceId": "", "startHour": 1, "endHour": 7, "maxMbps": 0.0, "deleteLocal": false, "lastAutoRunAt": 0});
        if let Value::Object(loaded) = self.store.get_kv_json("archive_config_v1") {
            for (k, v) in loaded {
                cfg[k] = v;
            }
        }
        cfg
    }

    pub fn save_config(&self, body: &Value, actor: &str) -> Value {
        let mut cfg = self.load_config();
        if let Some(v) = body.get("enabled") {
            cfg["enabled"] = json!(util::truthy(v));
        }
        for k in ["sourceId", "targetSourceId"] {
            if body.get(k).is_some() {
                cfg[k] = json!(util::st(body, k));
            }
        }
        for k in ["startHour", "endHour"] {
            if body.get(k).is_some() {
                cfg[k] = json!(util::i(body, k, 0).clamp(0, 23));
            }
        }
        if body.get("maxMbps").is_some() {
            cfg["maxMbps"] = util::jf(util::py_round_n(util::f(body, "maxMbps", 0.0), 1).clamp(0.0, 200.0));
        }
        if let Some(v) = body.get("deleteLocal") {
            cfg["deleteLocal"] = json!(util::truthy(v));
        }
        self.store.set_kv("archive_config_v1", &util::to_json(&cfg));
        self.logs.add("INFO", "archive", &format!("更新本地缓存错峰归档配置 (enabled={})", if util::b(&cfg, "enabled") { "True" } else { "False" }), actor);
        json!({"ok": true, "config": cfg})
    }

    pub fn status(&self, source_id: &str) -> Value {
        let all = self.store.list_sources(true);
        let local: Vec<Value> = all.iter().filter(|s| util::s(s, "kind") == "local" && util::b(s, "enabled")).cloned().collect();
        let targets: Vec<Value> = all.iter().filter(|s| util::b(s, "enabled")).cloned().collect();
        let cfg = self.load_config();
        let active = {
            let a = if !source_id.is_empty() { source_id.to_string() } else { util::s(&cfg, "sourceId") };
            let a = if a.is_empty() { local.first().map(|s| util::s(s, "id")).unwrap_or_default() } else { a };
            a.trim().to_string()
        };
        let mut albums: Vec<Value> = Vec::new();
        if !active.is_empty() {
            let rows: Vec<(i64, String, i64, String)> = self
                .store
                .db()
                .prepare("SELECT id, rel_path, file_size, meta_json FROM source_tracks WHERE source_id = ? ORDER BY ord ASC")
                .and_then(|mut s| s.query_map([&active], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?))).map(|it| it.flatten().collect()))
                .unwrap_or_default();
            let mut order: Vec<String> = Vec::new();
            let mut grouped: HashMap<String, Map<String, Value>> = HashMap::new();
            for (id, rel, size, mj) in rows {
                let m = util::parse_json_or(&mj, json!({}));
                let folder = { let d = dirname(&rel); if d.is_empty() { "(根目录)".to_string() } else { d.to_string() } };
                let alb = util::or(util::or(util::s(&m, "album"), basename(&folder)), "未知专辑").trim().to_string();
                let art = util::or(util::s(&m, "artist"), &util::s(&m, "albumArtist")).trim().to_string();
                let g = grouped.entry(folder.clone()).or_insert_with(|| {
                    order.push(folder.clone());
                    json!({"key": folder, "folder": folder, "album": alb, "artist": art, "trackCount": 0, "totalBytes": 0, "trackIds": []})
                        .as_object()
                        .cloned()
                        .unwrap()
                });
                let tc = g["trackCount"].as_i64().unwrap_or(0) + 1;
                g.insert("trackCount".into(), json!(tc));
                let tb = g["totalBytes"].as_i64().unwrap_or(0) + size;
                g.insert("totalBytes".into(), json!(tb));
                if let Some(Value::Array(ids)) = g.get_mut("trackIds") {
                    ids.push(json!(id));
                }
            }
            albums = order.into_iter().map(|k| Value::Object(grouped.remove(&k).unwrap())).collect();
            albums.sort_by(|a, b| util::i(b, "totalBytes", 0).cmp(&util::i(a, "totalBytes", 0)).then_with(|| util::s(a, "album").cmp(&util::s(b, "album"))));
            albums.truncate(200);
        }
        json!({
            "ok": true, "localSources": local, "targetSources": targets, "selectedSourceId": active,
            "albums": albums, "job": self.state.lock().clone(), "config": cfg,
        })
    }

    fn upd(&self, f: impl FnOnce(&mut Value)) {
        f(&mut self.state.lock());
    }

    pub fn start(self: &Arc<Self>, body: &Value, actor: &str) -> ApiResult<Value> {
        let sid = util::st(body, "sourceId");
        let tid = util::st(body, "targetSourceId");
        if sid.is_empty() || tid.is_empty() {
            return util::fail(400, "请选择来源本地源和目标网盘源");
        }
        if sid == tid {
            return util::fail(400, "来源与目标存储源不能相同");
        }
        let src = self.store.get_source_raw(&sid);
        let dst = self.store.get_source_raw(&tid);
        if src.as_ref().map(|s| s.kind != "local").unwrap_or(true) {
            return util::fail(400, "归档来源必须是本地目录存储源");
        }
        let Some(dst) = dst.filter(|d| d.enabled) else { return util::fail(400, "目标存储源不存在或已禁用") };
        let folders: HashSet<String> = util::as_arr(body.get("folders")).iter().filter(|x| util::truthy(x)).map(util::py_str).collect();
        let explicit: HashSet<i64> = util::as_arr(body.get("trackIds"))
            .iter()
            .filter_map(|x| { let s = util::py_str(x); let d = s.trim_start_matches('-'); (!d.is_empty() && d.chars().all(|c| c.is_ascii_digit())).then(|| s.parse().ok()).flatten() })
            .collect();
        let delete_local = util::b(body, "deleteLocal");
        let max_mbps = util::f(body, "maxMbps", 0.0).clamp(0.0, 200.0);
        let max_bps = if max_mbps > 0.0 { (max_mbps * 1024.0 * 1024.0) as u64 } else { 0 };
        let rows: Vec<(i64, String, i64, String, String)> = self
            .store
            .db()
            .prepare("SELECT id, rel_path, file_size, cover_rel_path, lrc_rel_path FROM source_tracks WHERE source_id = ? ORDER BY ord ASC")
            .and_then(|mut s| s.query_map([&sid], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?))).map(|it| it.flatten().collect()))
            .unwrap_or_default();
        let selected: Vec<(i64, String, i64, String, String)> = rows
            .into_iter()
            .filter(|(id, rel, ..)| {
                let folder = { let d = dirname(rel); if d.is_empty() { "(根目录)" } else { d } };
                (folders.is_empty() && explicit.is_empty()) || folders.contains(folder) || explicit.contains(id)
            })
            .collect();
        if selected.is_empty() {
            return util::fail(400, "未找到可归档的本地音轨");
        }
        {
            let mut st = self.state.lock();
            if util::b(&st, "running") {
                return util::fail(409, "已有归档上传任务正在运行，请等待完成或先取消");
            }
            self.stop.store(false, Ordering::SeqCst);
            *st = json!({
                "running": true, "sourceId": sid, "targetSourceId": tid, "totalTracks": selected.len(), "completedTracks": 0,
                "failedTracks": 0, "totalBytes": selected.iter().map(|x| x.2).sum::<i64>(), "sentBytes": 0, "speedBps": 0,
                "currentFile": "", "deleteLocal": delete_local, "maxMbps": util::jf(max_mbps), "startedAt": util::now_secs(),
                "finishedAt": 0, "lastError": "", "errors": [],
            });
        }
        let me = self.clone();
        let actor = actor.to_string();
        std::thread::Builder::new()
            .name("local-cache-archive".into())
            .spawn(move || {
                let fail = |me: &Archive, msg: String, short: String| {
                    me.upd(|s| {
                        s["failedTracks"] = json!(util::i(s, "failedTracks", 0) + 1);
                        s["lastError"] = json!(msg);
                        let mut errs: Vec<Value> = util::as_arr(s.get("errors")).to_vec();
                        errs.push(json!(short));
                        let start = errs.len().saturating_sub(20);
                        s["errors"] = Value::Array(errs[start..].to_vec());
                    });
                };
                let (Ok(src_drv), Ok(dst_drv)) = (me.store.get_driver(&sid), me.store.get_driver(&tid)) else {
                    me.upd(|s| s["running"] = json!(false));
                    return;
                };
                let mut uploaded_covers: HashSet<String> = HashSet::new();
                let mut base_sent: i64 = 0;
                let prog_state = Mutex::new((Instant::now(), 0i64));
                for (track_id, rel, _size, cov, lrc) in selected {
                    if me.stop.load(Ordering::SeqCst) {
                        break;
                    }
                    me.upd(|s| s["currentFile"] = json!(basename(&rel)));
                    let Some(local) = src_drv.local_path(&rel).filter(|p| p.is_file()) else {
                        fail(&me, format!("本地文件缺失: {rel}"), format!("缺失: {rel}"));
                        continue;
                    };
                    let fsize = std::fs::metadata(&local).map(|m| m.len() as i64).unwrap_or(0);
                    let res = (|| -> anyhow::Result<()> {
                        let base = base_sent;
                        let on_prog = |sent: u64, _t: u64| {
                            let cur = base + sent as i64;
                            let mut ps = prog_state.lock();
                            let dt = ps.0.elapsed().as_secs_f64();
                            let spd = if dt >= 0.4 {
                                let s = ((cur - ps.1) as f64 / dt).max(0.0) as i64;
                                *ps = (Instant::now(), cur);
                                Some(s)
                            } else {
                                None
                            };
                            drop(ps);
                            me.upd(|s| {
                                s["sentBytes"] = json!(cur);
                                if let Some(v) = spd {
                                    s["speedBps"] = json!(v);
                                }
                            });
                        };
                        dst_drv.upload_file(&rel, &local, "application/octet-stream", Some(&on_prog), max_bps)?;
                        let remote = dst_drv.file_size(&rel);
                        if remote >= 0 && remote != fsize {
                            anyhow::bail!("上传校验失败: 本地 {fsize}B != 远端 {remote}B");
                        }
                        let mut new_lrc = String::new();
                        if !lrc.is_empty() {
                            if let Some(p) = src_drv.local_path(&lrc).filter(|p| p.is_file()) {
                                if dst_drv.upload_file(&lrc, &p, "text/plain; charset=utf-8", None, 0).is_ok() {
                                    new_lrc = lrc.clone();
                                }
                            }
                        }
                        let mut new_cov = String::new();
                        if !cov.is_empty() {
                            if uploaded_covers.contains(&cov) {
                                new_cov = cov.clone();
                            } else if let Some(p) = src_drv.local_path(&cov).filter(|p| p.is_file()) {
                                if dst_drv.upload_file(&cov, &p, "image/jpeg", None, 0).is_ok() {
                                    uploaded_covers.insert(cov.clone());
                                    new_cov = cov.clone();
                                }
                            }
                        }
                        me.store.migrate_track_source(track_id, &tid, &rel, Some(&new_cov), Some(&new_lrc)).map_err(|e| anyhow::anyhow!(e.message))?;
                        if delete_local {
                            let _ = std::fs::remove_file(&local);
                            if !lrc.is_empty() {
                                if let Some(p) = src_drv.local_path(&lrc) {
                                    let _ = std::fs::remove_file(p);
                                }
                            }
                            if let Some(parent) = local.parent() {
                                if let Ok(rd) = std::fs::read_dir(parent) {
                                    let rem: Vec<std::path::PathBuf> = rd.flatten().map(|e| e.path()).collect();
                                    let has_audio = rem.iter().any(|p| p.is_file() && probe::is_audio_filename(&p.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default()));
                                    if !has_audio {
                                        for p in rem.iter().filter(|p| p.is_file()) {
                                            let _ = std::fs::remove_file(p);
                                        }
                                        let _ = std::fs::remove_dir(parent);
                                    }
                                }
                            }
                        }
                        Ok(())
                    })();
                    match res {
                        Ok(()) => {
                            base_sent += fsize;
                            me.upd(|s| {
                                s["completedTracks"] = json!(util::i(s, "completedTracks", 0) + 1);
                                s["sentBytes"] = json!(base_sent);
                            });
                        }
                        Err(e) => fail(&me, e.to_string(), format!("{}: {e}", basename(&rel))),
                    }
                }
                let (done, total) = { let s = me.state.lock(); (util::i(&s, "completedTracks", 0), util::i(&s, "totalTracks", 0)) };
                me.logs.add("INFO", "archive", &format!("本地归档完成: 成功 {done}/{total} 首 -> {}", dst.name), &actor);
                me.upd(|s| {
                    s["running"] = json!(false);
                    s["speedBps"] = json!(0);
                    s["currentFile"] = json!("");
                    s["finishedAt"] = json!(util::now_secs());
                });
            })
            .ok();
        Ok(json!({"ok": true, "job": self.state.lock().clone()}))
    }

    pub fn cancel(&self) -> Value {
        self.stop.store(true, Ordering::SeqCst);
        json!({"ok": true, "job": self.state.lock().clone()})
    }

    pub fn spawn_scheduler(self: &Arc<Self>) {
        let me = self.clone();
        std::thread::Builder::new()
            .name("archive-sched".into())
            .spawn(move || {
                std::thread::sleep(Duration::from_secs(120));
                loop {
                    let mut cfg = me.load_config();
                    if util::b(&cfg, "enabled") && util::b(&cfg, "sourceId") && util::b(&cfg, "targetSourceId") {
                        use chrono::Timelike;
                        let h = chrono::Local::now().hour() as i64;
                        let (sh, eh) = (util::i(&cfg, "startHour", 1), util::i(&cfg, "endHour", 7));
                        let in_window = if sh < eh { sh <= h && h < eh } else { h >= sh || h < eh };
                        let running = util::b(&me.state.lock(), "running");
                        if in_window && !running && !util::as_arr(me.status(&util::s(&cfg, "sourceId")).get("albums")).is_empty() {
                            let body = json!({
                                "sourceId": cfg["sourceId"], "targetSourceId": cfg["targetSourceId"],
                                "maxMbps": cfg.get("maxMbps").cloned().unwrap_or(json!(0.0)), "deleteLocal": cfg.get("deleteLocal").cloned().unwrap_or(json!(false)),
                            });
                            if me.start(&body, "offpeak-scheduler").is_ok() {
                                cfg["lastAutoRunAt"] = json!(util::now_secs());
                                me.store.set_kv("archive_config_v1", &util::to_json(&cfg));
                            }
                        }
                    }
                    std::thread::sleep(Duration::from_secs(600));
                }
            })
            .ok();
    }
}
