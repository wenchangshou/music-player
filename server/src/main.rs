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
    let args = Args::parse();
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
        tidal: TidalBroker::new(cfg.get("tidal_device").unwrap_or(&null), cfg.get("tidal_hires").unwrap_or(&null), cfg.get("tidal_browser").unwrap_or(&null), &origin)?,
        eng,
        metrics: Default::default(),
    });
    let rt = tokio::runtime::Builder::new_multi_thread().enable_all().max_blocking_threads(1024).build()?;
    rt.block_on(async move {
        let app = axum::Router::new().fallback(handle).with_state(state);
        let addr: SocketAddr = format!("{}:{}", args.host, args.port).parse()?;
        let listener = tokio::net::TcpListener::bind(addr).await?;
        println!("[listening-room] Serving lossless web player on http://{addr}");
        axum::serve(listener, app.into_make_service_with_connect_info::<SocketAddr>()).await?;
        Ok::<_, anyhow::Error>(())
    })
}
