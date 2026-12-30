//! `listening-room`: the unified 听音室 backend (web player + relay hub + downloads + AI).
//! Flags match the former `web_player_server.py`; the optional relay config file (the former
//! `/etc/tidal-relay/config.json`) enables the TIDAL login broker, NetEase gateway and managed AI.

use clap::Parser;
use listening_room_server::engine::{Engine, EngineConfig};
use listening_room_server::legacy::TidalBroker;
use listening_room_server::server::{handle, AppState};
use listening_room_server::util;
use serde_json::{json, Value};
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::sync::Arc;

#[derive(Parser, Debug)]
#[command(name = "listening-room", about = "听音室 unified lossless music server")]
struct Args {
    #[arg(long, default_value = "0.0.0.0", env = "WEB_PLAYER_HOST")]
    host: String,
    #[arg(long, default_value_t = 8880, env = "WEB_PLAYER_PORT")]
    port: u16,
    #[arg(long, default_value = "/hdd-data/tidal-downloads/work/web-player-data", env = "WEB_PLAYER_DATA_DIR")]
    data_dir: PathBuf,
    /// Web remote assets (index.html, app.js).
    #[arg(long, env = "TIDAL_REMOTE_ASSETS", default_value = "../android/app/src/main/assets/remote")]
    assets: PathBuf,
    /// Vue admin console directory (contains dist/).
    #[arg(long, env = "LISTENING_ROOM_ADMIN_ASSETS", default_value = "../backend/admin_ui")]
    admin_assets: PathBuf,
    #[arg(long, env = "WEB_PLAYER_SEED_JSON", default_value = "/hdd-data/tidal-downloads/work/m7_seed_local_music.json")]
    seed_json: PathBuf,
    /// Relay configuration JSON (origin, netease_api_url, ai, tidal_device, tidal_hires, tidal_browser, releases).
    #[arg(long, env = "TIDAL_RELAY_CONFIG")]
    config: Option<PathBuf>,
    /// Public origin (TIDAL browser-login callbacks). Overrides `origin` in the config file.
    #[arg(long, env = "WEB_PLAYER_ORIGIN")]
    origin: Option<String>,
    /// Android release directory (latest.json + APKs). Overrides `releases` in the config file;
    /// defaults to <data-dir>/releases.
    #[arg(long, env = "WEB_PLAYER_RELEASES_DIR")]
    releases_dir: Option<String>,
    /// Audio read-ahead cache size limit in bytes.
    #[arg(long, default_value_t = 2_684_354_560, env = "WEB_PLAYER_CACHE_BYTES")]
    cache_bytes: u64,
    /// One-shot admin CLI: scan the given storage source ID synchronously and exit.
    #[arg(long)]
    scan_source: Option<String>,
}

fn load_config(path: Option<&Path>) -> anyhow::Result<Value> {
    let p = match path {
        Some(p) => p.to_path_buf(),
        None => match std::env::var("CREDENTIALS_DIRECTORY") {
            Ok(d) => Path::new(&d).join("relay.json"),
            Err(_) => return Ok(json!({})),
        },
    };
    if !p.is_file() {
        return Ok(json!({}));
    }
    Ok(serde_json::from_str(&std::fs::read_to_string(&p)?)?)
}

fn bootstrap_default_sources(eng: &Arc<Engine>, seed_json: &Path) {
    let store = &eng.store;
    if seed_json.is_file() {
        let n: i64 = store.db().query_row("SELECT COUNT(*) FROM tag_seed_cache", [], |r| r.get(0)).unwrap_or(0);
        if n == 0 {
            if let Ok(c) = store.import_m7_seed_json(seed_json) {
                println!("[bootstrap] Imported {c} track metadata entries into seed cache.");
            }
        }
    }
    if !store.list_sources(false).is_empty() {
        return;
    }
    let url = std::env::var("DEFAULT_WEBDAV_URL").unwrap_or_default().trim().to_string();
    if url.is_empty() {
        return;
    }
    let user = std::env::var("DEFAULT_WEBDAV_USER").unwrap_or_default().trim().to_string();
    let pass = std::env::var("DEFAULT_WEBDAV_PASS").unwrap_or_default();
    let prefix = std::env::var("DEFAULT_WEBDAV_PREFIX").unwrap_or_else(|_| if url.contains(":5244") { "/baidu".into() } else { "/百度网盘".into() });
    let prefix = prefix.trim_end_matches('/');
    for (id, name, lt, sub) in [
        ("src_baidu_m7_classical", "百度网盘 · M7 古典音乐馆", "classical", format!("{prefix}/来自：Shanling M7/Classical")),
        ("src_baidu_m7_music", "百度网盘 · M7 标准音乐库", "standard", format!("{prefix}/来自：Shanling M7/music")),
        ("src_baidu_music_extra", "百度网盘 · 音乐目录", "standard", format!("{prefix}/音乐")),
    ] {
        let d = json!({"id": id, "name": name, "kind": "webdav", "libraryType": lt, "rateLimited": true, "config": {"url": url, "subpath": sub, "username": user, "password": pass}});
        if let Err(e) = store.save_source(&d) {
            println!("[bootstrap] Skipped {name}: {}", e.message);
        }
    }
    store.start_scan("", true);
}

fn main() -> anyhow::Result<()> {
    tracing_subscriber::fmt().with_env_filter(tracing_subscriber::EnvFilter::from_default_env()).init();
    let mut args = Args::parse();
    let root = args.data_dir.clone();
    let pointer = root.join(".lr-current");
    let candidate = std::env::var("LR_RESTORE_CANDIDATE").ok();
    let active = match std::fs::read_to_string(&pointer) {
        Ok(s) => {
            let trimmed = s.trim().to_string();
            (!trimmed.is_empty()).then_some(trimmed)
        }
        Err(e) if e.kind()==std::io::ErrorKind::NotFound => None,
        Err(e) => return Err(e.into()),
    };
    if let Some(id) = candidate.as_ref().or(active.as_ref()) {
        anyhow::ensure!(id.len()==32 && id.bytes().all(|b| b.is_ascii_hexdigit()), "invalid restore ID");
        args.data_dir = root.join(format!(".lr-version-{id}"));
        anyhow::ensure!(args.data_dir.join("web_player.sqlite3").is_file(), "missing restored library");
        args.config = Some(args.data_dir.join("config.json"));
    }
    let restore_root = (cfg!(unix) && std::env::var("LR_ALLOW_RESTORE").as_deref()==Ok("1")).then_some(root.clone());
    if candidate.is_none() {
        cleanup_stale_restore_dirs(&root, active.as_deref());
    }
    if let Some(sid) = args.scan_source.as_deref() {
        let store = listening_room_server::sources::store::Store::open(&args.data_dir)?;
        let res = store.scan_source_sync(sid).map_err(|e| anyhow::anyhow!("{}", e.message))?;
        println!("{}", serde_json::to_string(&res)?);
        return Ok(());
    }
    let cfg = load_config(args.config.as_deref())?;
    if !util::s(&cfg, "netease_api_url").is_empty() {
        println!("[listening-room] netease_api_url is ignored: NetEase now runs in-process (the Node sidecar can be stopped).");
    }
    let origin = args.origin.clone().unwrap_or_else(|| util::or(util::s(&cfg, "origin"), &format!("http://127.0.0.1:{}", args.port)));
    let releases_dir = args.releases_dir.clone().unwrap_or_else(|| util::s(&cfg, "releases"));
    let eng = Engine::new(EngineConfig {
        data_dir: args.data_dir.clone(),
        assets_dir: args.assets.clone(),
        admin_assets_dir: args.admin_assets.clone(),
        releases_dir,
        cache_max_bytes: args.cache_bytes,
        ai_managed: cfg.get("ai").cloned().unwrap_or(json!({})),
    })?;
    bootstrap_default_sources(&eng, &args.seed_json);
    let null = Value::Null;
    let state = Arc::new(AppState {
        restore_root,
        backup_config: cfg.clone(),
        tidal: TidalBroker::new(cfg.get("tidal_device").unwrap_or(&null), cfg.get("tidal_hires").unwrap_or(&null), cfg.get("tidal_browser").unwrap_or(&null), &origin)?,
        eng,
        metrics: Default::default(),
    });
    let shutdown_eng = state.eng.clone();
    let rt = tokio::runtime::Builder::new_multi_thread().enable_all().max_blocking_threads(1024).build()?;
    rt.block_on(async move {
        let app = axum::Router::new().fallback(handle).with_state(state);
        let addr: SocketAddr = format!("{}:{}", args.host, args.port).parse()?;
        let listener = tokio::net::TcpListener::bind(addr).await?;
        if let Some(id) = candidate {
            let mut temp = tempfile::NamedTempFile::new_in(&root)?;
            std::io::Write::write_all(&mut temp, id.as_bytes())?;
            temp.as_file().sync_all()?;
            temp.persist(&pointer)?;
        }
        listening_room_server::sources::store::Store::start_sound_analysis(&shutdown_eng);
        shutdown_eng.store.start_personal_sync(&shutdown_eng.auth);
        println!("[listening-room] Serving lossless web player on http://{addr}");
        axum::serve(listener, app.into_make_service_with_connect_info::<SocketAddr>())
            .with_graceful_shutdown(shutdown_signal())
            .await?;
        println!("[listening-room] Shutting down cleanly, checkpointing SQLite WALs...");
        let _ = tokio::task::spawn_blocking(move || shutdown_eng.checkpoint_all_wals()).await;
        Ok::<_, anyhow::Error>(())
    })
}

fn cleanup_stale_restore_dirs(root: &Path, active_id: Option<&str>) {
    let Ok(rd) = std::fs::read_dir(root) else { return };
    let now = std::time::SystemTime::now();
    let mut old_versions: Vec<(std::time::SystemTime, PathBuf)> = Vec::new();
    for entry in rd.flatten() {
        let name = entry.file_name();
        let Some(name) = name.to_str() else { continue };
        let path = entry.path();
        if name.starts_with(".lr-upload-") {
            let stale = entry
                .metadata()
                .ok()
                .and_then(|m| m.modified().ok())
                .and_then(|t| now.duration_since(t).ok())
                .map(|age| age.as_secs() >= 7200)
                .unwrap_or(false);
            if stale {
                let _ = std::fs::remove_dir_all(&path);
            }
        } else if let Some(vid) = name.strip_prefix(".lr-version-") {
            if active_id == Some(vid) {
                continue;
            }
            if let Ok(mtime) = entry.metadata().and_then(|m| m.modified()) {
                old_versions.push((mtime, path));
            }
        }
    }
    // Keep the most recent previous restore version as rollback safety, prune older ones.
    if old_versions.len() > 1 {
        old_versions.sort_unstable_by(|a, b| b.0.cmp(&a.0));
        for (_, p) in old_versions.into_iter().skip(1) {
            let _ = std::fs::remove_dir_all(&p);
        }
    }
}

async fn shutdown_signal() {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };
    #[cfg(unix)]
    let terminate = async {
        if let Ok(mut sig) = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate()) {
            sig.recv().await;
        } else {
            std::future::pending::<()>().await;
        }
    };
    #[cfg(not(unix))]
    let terminate = std::future::pending::<()>();
    tokio::select! {
        _ = ctrl_c => {}
        _ = terminate => {}
    }
}
