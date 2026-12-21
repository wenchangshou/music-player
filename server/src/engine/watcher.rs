//! One low priority worker per server. Remote storage does not reliably emit OS events.
use super::*;
use crate::sources::WatchState;
use std::time::{Duration, Instant};

impl Engine {
    pub(super) fn spawn_directory_watcher(self: &Arc<Self>) {
        let weak = Arc::downgrade(self);
        std::thread::Builder::new().name("directory-watch".into()).spawn(move||{
            let mut states=HashMap::<String,WatchState>::new();
            let mut last_local_check=HashMap::<String,i64>::new();
            let env_local_secs = std::env::var("LR_LOCAL_WATCH_SECS")
                .ok()
                .and_then(|v| v.parse::<i64>().ok())
                .unwrap_or(300)
                .max(60);
            std::thread::sleep(Duration::from_secs(15));
            loop {
                let Some(engine)=weak.upgrade() else {return};
                let start=Instant::now();
                let cfg=engine.auto_scan_config();
                if !util::b(&cfg,"watchEnabled"){
                    states.clear();
                    last_local_check.clear();
                } else if !engine.store.is_scanning() && !engine.downloads.has_active() {
                    let local_interval = util::i(&cfg, "watchLocalIntervalSecs", env_local_secs).max(60);
                    let wanted:HashSet<String>=util::as_arr(cfg.get("sourceIds")).iter().map(util::py_str).collect();
                    let mut seen=HashSet::new();
                    let mut checked=0;
                    let mut changes=0;
                    let mut pending=0;
                    let mut errors=0;
                    let mut paused=0;
                    for src in engine.store.list_sources(true){
                        let id=util::st(&src,"id");
                        if !util::b(&src,"enabled") || (!wanted.is_empty() && !wanted.contains(&id)){continue}
                        if !util::b(&engine.auto_scan_config(),"watchEnabled"){break}
                        seen.insert(id.clone());
                        let state=states.entry(id.clone()).or_default();
                        let now = util::now_secs();
                        let is_local = util::st(&src, "kind") == "local";
                        if is_local && !state.has_pending() {
                            let prev = last_local_check.get(&id).copied().unwrap_or(0);
                            if now - prev < local_interval {
                                continue;
                            }
                        }
                        if is_local {
                            last_local_check.insert(id.clone(), now);
                        }
                        match engine.store.watch_source(&id,state,now){
                            Ok(v)=>{
                                let dirs=util::i(&v,"changes",0);
                                checked+=util::i(&v,"checked",0);
                                changes+=dirs;
                                pending+=util::i(&v,"pending",0);
                                errors+=util::i(&v,"errors",0);
                                if util::b(&v,"paused"){paused+=1;}
                                if dirs>0 {
                                    engine.logs.add("INFO","sources",&format!("目录变化 · 「{}」更新了 {dirs} 个目录",util::st(&src,"name")),"watcher");
                                }
                            },
                            Err(e)=>{
                                errors+=1;
                                engine.logs.add("WARN","sources",&format!("目录监测 · 「{}」{}",util::st(&src,"name"),util::clip(&e.message,180)),"watcher");
                            }
                        }
                    }
                    states.retain(|id,_|seen.contains(id));
                    last_local_check.retain(|id,_|seen.contains(id));
                    let mut status=engine.watch_status.lock();
                    let last_change=if changes>0{util::now_secs()}else{util::i(&status,"lastChange",0)};
                    *status=json!({"at":util::now_secs(),"checked":checked,"changes":changes,"lastChange":last_change,"pending":pending,"errors":errors,"paused":paused});
                }
                drop(engine);
                std::thread::sleep(Duration::from_secs(60).saturating_sub(start.elapsed()).max(Duration::from_secs(15)));
            }
        }).ok();
    }
}
