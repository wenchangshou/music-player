use axum::http::{HeaderMap, HeaderName, HeaderValue, Method};
use bytes::Bytes;
use listening_room_server::audio::{
    handle_online_stream, is_lossy_ext, local_track_fits_lossy_tier, upstream_quality_for_tier, Cached, StreamCtx,
};
use listening_room_server::engine::{Engine, EngineConfig};
use listening_room_server::legacy::TidalBroker;
use listening_room_server::reply::{Body as RBody, Reply};
use listening_room_server::server::{route, AppState, Metrics, Req};
use listening_room_server::sources::TrackRecord;
use serde_json::{json, Map, Value};
use std::collections::HashMap;
use std::io::{Read, Write};
use std::net::TcpListener;
use std::path::PathBuf;
use std::sync::Arc;

#[path = "regression/players.rs"]
mod players;
#[path = "regression/personal.rs"]
mod personal;
#[path = "regression/qnap_update.rs"]
mod qnap_update;

struct TempDir(PathBuf);

impl TempDir {
    fn new(tag: &str) -> Self {
        let p = std::env::temp_dir().join(format!("lr-reg-{tag}-{}-{}", std::process::id(), listening_room_server::util::token_hex(4)));
        std::fs::create_dir_all(&p).unwrap();
        Self(p)
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

fn make_state(tmp: &TempDir) -> Arc<AppState> {
    let assets = tmp.0.join("assets");
    let admin_assets = tmp.0.join("admin");
    std::fs::create_dir_all(&assets).unwrap();
    std::fs::create_dir_all(admin_assets.join("dist")).unwrap();
    std::fs::write(assets.join("index.html"), "<html><body>ok</body></html>").unwrap();
    std::fs::write(admin_assets.join("dist/index.html"), "<html><body>admin</body></html>").unwrap();

    let eng = Engine::new(EngineConfig {
        data_dir: tmp.0.join("data"),
        assets_dir: assets,
        admin_assets_dir: admin_assets,
        releases_dir: tmp.0.join("releases").to_string_lossy().into_owned(),
        cache_max_bytes: 64 * 1024 * 1024,
        ai_managed: json!({}),
    })
    .unwrap();
    let null = Value::Null;
    let tidal = TidalBroker::new(&null, &null, &null, "http://127.0.0.1:8880").unwrap();
    Arc::new(AppState { restore_root: Some(tmp.0.join("data")), backup_config: serde_json::json!({}), eng, tidal, metrics: Metrics::default() })
}

fn req(method: Method, path: &str, query: &[(&str, &str)], headers: &[(&str, &str)], body: &[u8], peer: &str) -> Req {
    let mut hm = HeaderMap::new();
    for (k, v) in headers {
        hm.insert(HeaderName::from_bytes(k.as_bytes()).unwrap(), HeaderValue::from_str(v).unwrap());
    }
    let qmap: HashMap<String, String> = query.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect();
    let raw_query = query.iter().map(|(k, v)| format!("{k}={v}")).collect::<Vec<_>>().join("&");
    Req {
        method,
        path: path.to_string(),
        raw_query,
        query: qmap,
        headers: hm,
        body: Bytes::copy_from_slice(body),
        peer: peer.to_string(),
    }
}

fn reply_bytes(rep: Reply) -> Vec<u8> {
    match rep.body {
        RBody::Empty => vec![],
        RBody::Bytes(b) => b,
        RBody::Stream(mut rx) => {
            let mut out = Vec::new();
            while let Some(item) = rx.blocking_recv() {
                if let Ok(chunk) = item {
                    out.extend_from_slice(&chunk);
                }
            }
            out
        }
    }
}

fn reply_json(rep: Reply) -> (u16, Value) {
    let status = rep.status;
    let gz = rep.headers.iter().any(|(k, v)| k.eq_ignore_ascii_case("content-encoding") && v.eq_ignore_ascii_case("gzip"));
    let raw = reply_bytes(rep);
    let plain = if gz { listening_room_server::util::gunzip_bytes(&raw).unwrap() } else { raw };
    (status, serde_json::from_slice(&plain).unwrap_or(Value::Null))
}

fn hdr<'a>(rep: &'a Reply, key: &str) -> &'a str {
    rep.headers.iter().find(|(k, _)| k.eq_ignore_ascii_case(key)).map(|(_, v)| v.as_str()).unwrap_or("")
}

#[test]
fn health_auth_and_metrics_access_control() {
    let tmp = TempDir::new("metrics");
    let st = make_state(&tmp);

    // 1. /health exact contract
    let rep = route(&st, req(Method::GET, "/health", &[], &[], b"", "203.0.113.5"));
    assert_eq!(rep.status, 200);
    assert_eq!(reply_bytes(rep), br#"{"ok":true}"#);

    // 2. Unauthenticated external requests blocked on admin, metrics, and /api/artwork
    let rep = route(&st, req(Method::GET, "/admin/api/overview", &[], &[], b"", "203.0.113.5"));
    assert_eq!(rep.status, 401);

    let rep = route(&st, req(Method::GET, "/api/artwork/-1", &[], &[], b"", "203.0.113.5"));
    assert_eq!(rep.status, 401);

    // HMAC-tokenized mirror covers are capability URLs (must not 401 for notification/cover loaders)
    let rep = route(&st, req(Method::GET, "/artwork/m/tuLmb_UfAhfyVtV8jDKDDJve.jpg", &[], &[], b"", "203.0.113.5"));
    assert_eq!(rep.status, 404);

    let rep = route(&st, req(Method::GET, "/metrics", &[], &[("x-forwarded-for", "203.0.113.5")], b"", "127.0.0.1"));
    assert_eq!(rep.status, 401);

    // 3. Direct loopback allowed on /metrics (JSON + Prometheus)
    let rep = route(&st, req(Method::GET, "/metrics", &[], &[], b"", "127.0.0.1"));
    let (code, body) = reply_json(rep);
    assert_eq!(code, 200);
    assert_eq!(body["ok"], true);
    assert!(body["memory"]["rssBytes"].as_u64().unwrap_or(0) > 0);
    assert!(body["engine"]["audioCache"].is_object());

    let rep = route(&st, req(Method::GET, "/metrics", &[("format", "prom")], &[], b"", "127.0.0.1"));
    assert_eq!(rep.status, 200);
    let prom = String::from_utf8(reply_bytes(rep)).unwrap();
    assert!(prom.contains("listening_room_process_rss_bytes "));
    assert!(prom.contains("listening_room_http_requests_total "));

    // 4. First admin setup & authenticated /metrics via proxy
    let setup = serde_json::to_vec(&json!({"username": "admin", "password": "test-password-123", "name": "RegTest"})).unwrap();
    let rep = route(&st, req(Method::POST, "/account/setup", &[], &[], &setup, "203.0.113.5"));
    let (code, body) = reply_json(rep);
    assert_eq!(code, 200);
    let tok = body["key"].as_str().unwrap().to_string();
    let auth_hdr = format!("Bearer {tok}");

    let rep = route(&st, req(Method::GET, "/metrics", &[], &[("x-forwarded-for", "203.0.113.5"), ("authorization", &auth_hdr)], b"", "127.0.0.1"));
    assert_eq!(rep.status, 200);

    let rep = route(&st, req(Method::GET, "/admin/api/overview", &[], &[("authorization", &auth_hdr)], b"", "203.0.113.5"));
    assert_eq!(rep.status, 200);

    // 5. /api/mobile-library caches & honors gzip for admin
    let rep = route(&st, req(Method::GET, "/api/mobile-library", &[], &[("authorization", &auth_hdr), ("accept-encoding", "gzip")], b"", "127.0.0.1"));
    let (code, body) = reply_json(rep);
    assert_eq!(code, 200);
    assert!(body["tracks"].is_array());

    // 6. Non-admin user requires explicit cloud authorization (allowCloudLibrary)
    st.eng.auth.upsert_user("listener", "listener-pass-123", Some("user"), None).unwrap();
    let ulogin = serde_json::to_vec(&json!({"username": "listener", "password": "listener-pass-123", "name": "Phone"})).unwrap();
    let (ucode, ubody) = reply_json(route(&st, req(Method::POST, "/account/login", &[], &[], &ulogin, "127.0.0.1")));
    assert_eq!(ucode, 200);
    assert_eq!(ubody["permissions"]["allowCloudLibrary"], false);
    let utok = format!("Bearer {}", ubody["key"].as_str().unwrap());

    let rep = route(&st, req(Method::GET, "/api/mobile-library", &[], &[("authorization", &utok)], b"", "127.0.0.1"));
    assert_eq!(rep.status, 403);
    let rep = route(&st, req(Method::GET, "/api/stream/-1", &[], &[("authorization", &utok)], b"", "127.0.0.1"));
    assert_eq!(rep.status, 403);

    // Grant allowCloudLibrary in cloud -> user can browse/stream, but download=1 still needs allowDownload
    st.eng.auth.set_user_permissions("listener", &json!({"allowCloudLibrary": true})).unwrap();
    let rep = route(&st, req(Method::GET, "/api/mobile-library", &[], &[("authorization", &utok)], b"", "127.0.0.1"));
    assert_eq!(rep.status, 200);
    let rep = route(&st, req(Method::GET, "/api/stream/-1", &[("download", "1")], &[("authorization", &utok)], b"", "127.0.0.1"));
    assert_eq!(rep.status, 403);

    // Grant allowDownload in cloud -> download=1 passes auth (404 because track -1 doesn't exist in temp DB)
    st.eng.auth.set_user_permissions("listener", &json!({"allowDownload": true})).unwrap();
    let rep = route(&st, req(Method::GET, "/api/stream/-1", &[("download", "1")], &[("authorization", &utok)], b"", "127.0.0.1"));
    assert_eq!(rep.status, 404);

    // 7. OTA latest.json must always include APK `size` (required by Android AppUpdate.download)
    let rel_dir = &st.eng.relay.releases;
    std::fs::create_dir_all(rel_dir).unwrap();
    let fake_apk = b"PK-fake-apk-payload";
    let digest = listening_room_server::util::sha256_hex(fake_apk);
    std::fs::write(rel_dir.join(format!("tidal-153-{}.apk", &digest[..16])), fake_apk).unwrap();
    std::fs::write(
        rel_dir.join("latest.json"),
        serde_json::to_vec(&json!({"versionCode": 153, "versionName": "0.7.43", "sha256": digest})).unwrap(),
    )
    .unwrap();
    let (ocode, obody) = reply_json(route(&st, req(Method::GET, "/updates/android/latest.json", &[], &[], b"", "203.0.113.5")));
    assert_eq!(ocode, 200);
    assert_eq!(obody["size"].as_u64(), Some(fake_apk.len() as u64));
}

#[test]
fn audio_quality_mapping_prefers_native_streams() {
    assert_eq!(upstream_quality_for_tier("tidal", 3), "HI_RES_LOSSLESS");
    assert_eq!(upstream_quality_for_tier("tidal", 0), "LOSSLESS");
    assert_eq!(upstream_quality_for_tier("tidal", 1), "HIGH");
    assert_eq!(upstream_quality_for_tier("tidal", 2), "LOW");

    assert_eq!(upstream_quality_for_tier("qobuz", 3), "27");
    assert_eq!(upstream_quality_for_tier("qobuz", 0), "6");
    assert_eq!(upstream_quality_for_tier("qobuz", 1), "5");
    assert_eq!(upstream_quality_for_tier("qobuz", 2), "5");

    assert_eq!(upstream_quality_for_tier("netease", 3), "jymaster");
    assert_eq!(upstream_quality_for_tier("netease", 0), "lossless");
    assert_eq!(upstream_quality_for_tier("netease", 1), "exhigh");
    assert_eq!(upstream_quality_for_tier("netease", 2), "standard");

    assert!(is_lossy_ext(".m4a"));
    assert!(is_lossy_ext(".mp3"));
    assert!(is_lossy_ext(".aac"));
    assert!(!is_lossy_ext(".flac"));

    let mut meta = Map::new();
    meta.insert("bitrate".into(), json!(128));
    let rec = TrackRecord {
        id: -1,
        source_id: "src".into(),
        rel_path: "a.m4a".into(),
        file_name: "a.m4a".into(),
        file_size: 2_000_000,
        fingerprint: String::new(),
        cover_rel_path: String::new(),
        lrc_rel_path: String::new(),
        guide_rel_path: String::new(),
        notes_rel_path: String::new(),
        tags_enriched: 1,
        favorite: 0,
        ord: 0,
        meta,
        source_kind: "local".into(),
        source_name: "Local".into(),
        library_type: "standard".into(),
        rate_limited: false,
    };
    assert!(local_track_fits_lossy_tier(&rec, ".m4a", 1));
    assert!(local_track_fits_lossy_tier(&rec, ".m4a", 2));
    assert!(!local_track_fits_lossy_tier(&rec, ".flac", 1));
}

#[test]
fn online_tier_cache_serves_raw_ranges_without_transcoding() {
    let tmp = TempDir::new("stream-tiers");
    let st = make_state(&tmp);
    let cache = &st.eng.cache;
    let tid = 987654321i64;

    // Seed separate cached tiers: raw FLAC + native q1 M4A + native q2 M4A
    std::fs::write(cache.raw_cache_path(tid, ".flac"), b"FLAC-RAW-PAYLOAD-0123456789").unwrap();
    std::fs::write(cache.transcoded_cache_path(tid, "q1", ".m4a"), b"M4A-320K-NATIVE-PAYLOAD").unwrap();
    std::fs::write(cache.transcoded_cache_path(tid, "q2", ".m4a"), b"M4A-96K-NATIVE-PAYLOAD").unwrap();

    let mk_ctx = |q: &str, range: Option<&str>| StreamCtx {
        range: range.map(String::from),
        head: false,
        user_agent: "RegTest".into(),
        https: true,
        query: HashMap::from([("q".into(), q.into())]),
    };

    // q=1 serves native q1 .m4a with HTTP 206 range support, no transcoding
    let rep = handle_online_stream(&st.eng.hub, cache, tid, 3, &mk_ctx("1", Some("bytes=0-7")), &|_, _, _| {});
    assert_eq!(rep.status, 206);
    assert_eq!(hdr(&rep, "Content-Type"), "audio/mp4");
    assert_eq!(hdr(&rep, "X-Audio-Cache"), "HIT-ONLINE-Q1");
    assert!(hdr(&rep, "X-Audio-Transcode").is_empty());
    assert_eq!(reply_bytes(rep), b"M4A-320K");

    // q=2 serves native q2 .m4a
    let rep = handle_online_stream(&st.eng.hub, cache, tid, 3, &mk_ctx("2", None), &|_, _, _| {});
    assert_eq!(rep.status, 200);
    assert_eq!(hdr(&rep, "Content-Type"), "audio/mp4");
    assert_eq!(hdr(&rep, "X-Audio-Cache"), "HIT-ONLINE-Q2");
    assert_eq!(reply_bytes(rep), b"M4A-96K-NATIVE-PAYLOAD");

    // q=3 still serves full raw FLAC (tier caches do not pollute MAX Hi-Res)
    let rep = handle_online_stream(&st.eng.hub, cache, tid, 3, &mk_ctx("3", None), &|_, _, _| {});
    assert_eq!(rep.status, 200);
    assert_eq!(hdr(&rep, "Content-Type"), "audio/flac");
    assert_eq!(hdr(&rep, "X-Audio-Cache"), "HIT-ONLINE");
    assert_eq!(reply_bytes(rep), b"FLAC-RAW-PAYLOAD-0123456789");
}

#[test]
fn url_download_caches_per_tier_and_replays_instantly() {
    let tmp = TempDir::new("url-cache");
    let st = make_state(&tmp);
    let payload: Vec<u8> = (0..65536).map(|i| (i % 251) as u8).collect();
    let payload_srv = payload.clone();

    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    std::thread::spawn(move || {
        if let Ok((mut sock, _)) = listener.accept() {
            let mut req_buf = [0u8; 2048];
            let _ = sock.read(&mut req_buf);
            let total = payload_srv.len();
            let header = format!(
                "HTTP/1.1 206 Partial Content\r\nContent-Type: audio/mp4\r\nContent-Range: bytes 0-{}/{}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                total - 1,
                total,
                total
            );
            let _ = sock.write_all(header.as_bytes());
            let _ = sock.write_all(&payload_srv);
        }
    });

    let url = format!("http://{addr}/track.m4a");
    let dst = st.eng.cache.transcoded_cache_path(555, "q1", ".m4a");
    let client = reqwest::blocking::Client::builder().no_proxy().build().unwrap();
    match st.eng.cache.ensure_url_download_to("q1_555".into(), dst.clone(), &url, client.clone()) {
        Cached::Ready(_) => panic!("expected fresh download job"),
        Cached::Job(job) => {
            job.wait_for(10.0, |s| s.finished);
            assert!(job.state.lock().completed);
        }
    }
    assert_eq!(std::fs::read(&dst).unwrap(), payload);

    // Second request hits disk cache immediately with zero network traffic
    match st.eng.cache.ensure_url_download_to("q1_555".into(), dst.clone(), &url, client) {
        Cached::Ready(p) => assert_eq!(p, dst),
        Cached::Job(_) => panic!("expected instant cache hit"),
    }
}

#[test]
fn local_lossy_track_serves_original_at_q1_without_ffmpeg() {
    let tmp = TempDir::new("local-lossy");
    let music_dir = tmp.0.join("music");
    std::fs::create_dir_all(&music_dir).unwrap();
    let payload = b"FAKE-M4A-LOCAL-AUDIO-BYTES-0123456789";
    std::fs::write(music_dir.join("song.m4a"), payload).unwrap();

    let st = make_state(&tmp);
    let setup = serde_json::to_vec(&json!({"username": "admin", "password": "test-password-123", "name": "RegTest"})).unwrap();
    let (_, body) = reply_json(route(&st, req(Method::POST, "/account/setup", &[], &[], &setup, "127.0.0.1")));
    let auth_hdr = format!("Bearer {}", body["key"].as_str().unwrap());

    // Register local source and scan
    st.eng
        .store
        .save_source(&json!({
            "id": "src_local_test",
            "name": "Local Test",
            "kind": "local",
            "libraryType": "standard",
            "config": {"path": music_dir.to_string_lossy()}
        }))
        .unwrap();
    st.eng.store.scan_source_sync("src_local_test").unwrap();

    let tid: i64 = st
        .eng
        .store
        .db()
        .query_row("SELECT id FROM source_tracks WHERE file_name='song.m4a'", [], |r| r.get(0))
        .unwrap();
    assert!(tid < 0);

    for (method, args) in [(Method::HEAD, vec![]), (Method::GET, vec![("download", "1")])] {
        let rep = route(&st, req(method, &format!("/api/stream/{tid}"), &args,
            &[("authorization", &auth_hdr)], b"", "127.0.0.1"));
        assert_eq!(rep.status, 200);
        drop(rep);
        assert!(!st.eng.store.prefer_playback());
    }
    // Stream with q=1 (320k AAC) and Range header: must serve original bytes directly, no transcoding
    let rep = route(
        &st,
        req(
            Method::GET,
            &format!("/api/stream/{tid}"),
            &[("q", "1")],
            &[("authorization", &auth_hdr), ("range", "bytes=0-7")],
            b"",
            "127.0.0.1",
        ),
    );
    assert_eq!(rep.status, 206);
    assert_eq!(hdr(&rep, "Content-Type"), "audio/mp4");
    assert!(hdr(&rep, "X-Audio-Transcode").is_empty());
    assert_eq!(reply_bytes(rep), b"FAKE-M4A");
    assert!(st.eng.store.prefer_playback());
}

#[test]
fn cloud_ai_permission_gates_config_and_calls() {
    let tmp = TempDir::new("ai-perms");
    let st = make_state(&tmp);

    let setup = serde_json::to_vec(&json!({"username": "admin", "password": "test-password-123", "name": "Admin"})).unwrap();
    let (status, admin_login) = reply_json(route(&st, req(Method::POST, "/account/setup", &[], &[], &setup, "127.0.0.1")));
    assert_eq!(status, 200);
    let admin_hdr = format!("Bearer {}", admin_login["key"].as_str().unwrap());

    // Admin configures global cloud AI
    let cfg_body = serde_json::to_vec(&json!({
        "provider": "deepseek",
        "endpoint": "https://api.deepseek.com/v1",
        "model": "deepseek-chat",
        "apiKey": "sk-test-secret-key"
    })).unwrap();
    let (status, saved) = reply_json(route(
        &st,
        req(Method::POST, "/api/ai/config", &[], &[("authorization", &admin_hdr)], &cfg_body, "127.0.0.1"),
    ));
    assert_eq!(status, 200);
    assert_eq!(saved["configured"], json!(true));
    assert_eq!(saved["model"], json!("deepseek-chat"));

    // Create regular user (allowAi defaults to false)
    st.eng.auth.upsert_user("alice", "alice-pass-123", Some("user"), None).unwrap();
    let login_body = serde_json::to_vec(&json!({"username": "alice", "password": "alice-pass-123", "name": "Web"})).unwrap();
    let (status, alice_login) = reply_json(route(&st, req(Method::POST, "/account/login", &[], &[], &login_body, "127.0.0.1")));
    assert_eq!(status, 200);
    assert_eq!(alice_login["permissions"]["allowAi"], json!(false));
    let alice_hdr = format!("Bearer {}", alice_login["key"].as_str().unwrap());

    // Unauthorized user: /api/ai/config shows allowed=false, configured=false; /api/ai and /api/control op=ai return 403
    let (status, cfg) = reply_json(route(&st, req(Method::GET, "/api/ai/config", &[], &[("authorization", &alice_hdr)], b"", "127.0.0.1")));
    assert_eq!(status, 200);
    assert_eq!(cfg["allowed"], json!(false));
    assert_eq!(cfg["configured"], json!(false));
    assert!(cfg.get("endpoint").is_none());

    let chat_body = serde_json::to_vec(&json!({"messages": [{"role": "user", "content": "hi"}]})).unwrap();
    let (status, _) = reply_json(route(&st, req(Method::POST, "/api/ai", &[], &[("authorization", &alice_hdr)], &chat_body, "127.0.0.1")));
    assert_eq!(status, 403);

    let ctrl_ai = serde_json::to_vec(&json!({"op": "ai", "messages": [{"role": "user", "content": "hi"}]})).unwrap();
    let (status, _) = reply_json(route(&st, req(Method::POST, "/api/control", &[], &[("authorization", &alice_hdr)], &ctrl_ai, "127.0.0.1")));
    assert_eq!(status, 403);

    let (status, _) = reply_json(route(&st, req(Method::POST, "/api/ai/config", &[], &[("authorization", &alice_hdr)], &cfg_body, "127.0.0.1")));
    assert_eq!(status, 403);

    // Grant allowAi to alice
    st.eng.auth.set_user_permissions("alice", &json!({"allowAi": true})).unwrap();
    let (status, cfg) = reply_json(route(&st, req(Method::GET, "/api/ai/config", &[], &[("authorization", &alice_hdr)], b"", "127.0.0.1")));
    assert_eq!(status, 200);
    assert_eq!(cfg["allowed"], json!(true));
    assert_eq!(cfg["configured"], json!(true));
    assert_eq!(cfg["model"], json!("deepseek-chat"));
    assert!(cfg.get("endpoint").is_none(), "non-admin should not receive admin AI endpoint URL");

    // Passes auth check (empty messages yields 400 validation error rather than 403)
    let bad_chat = serde_json::to_vec(&json!({"messages": []})).unwrap();
    let (status, _) = reply_json(route(&st, req(Method::POST, "/api/ai", &[], &[("authorization", &alice_hdr)], &bad_chat, "127.0.0.1")));
    assert_eq!(status, 400);
}

#[test]
fn relay_devices_and_artwork_strictly_isolated_per_user() {
    let tmp = TempDir::new("relay-iso");
    let st = make_state(&tmp);

    let setup = serde_json::to_vec(&json!({"username": "admin", "password": "test-password-123", "name": "Admin"})).unwrap();
    let (status, _) = reply_json(route(&st, req(Method::POST, "/account/setup", &[], &[], &setup, "127.0.0.1")));
    assert_eq!(status, 200);

    st.eng.auth.upsert_user("alice", "alice-pass-123", Some("user"), None).unwrap();
    st.eng.auth.upsert_user("bob", "bob-pass-123", Some("user"), None).unwrap();

    // Alice signs in on an Android phone
    let dev_login = serde_json::to_vec(&json!({
        "username": "alice",
        "password": "alice-pass-123",
        "platform": "android",
        "name": "Alice Phone",
        "device_uid": "and-alice-device-001"
    })).unwrap();
    let (status, alice_dev) = reply_json(route(&st, req(Method::POST, "/account/login", &[], &[], &dev_login, "127.0.0.1")));
    assert_eq!(status, 200);
    let alice_dev_id = alice_dev["id"].as_str().unwrap().to_string();
    let alice_dev_hdr = format!("Bearer {}", alice_dev["key"].as_str().unwrap());

    // Alice's phone polls with state and a tiny valid JPEG cover
    // Minimal JPEG header bytes (FF D8 FF E0) base64 = "/9j/4A=="
    let poll_body = serde_json::to_vec(&json!({
        "state": {"playing": true, "nowPlaying": {"id": -10, "title": "Secret Song", "artist": "Alice Artist"}},
        "artwork_key": "-10:1:4",
        "artwork": {"key": "-10:1:4", "jpeg": "/9j/4A=="},
        "wait": false
    })).unwrap();
    let (status, _) = reply_json(route(
        &st,
        req(
            Method::POST,
            "/device/poll",
            &[],
            &[("authorization", &alice_dev_hdr), ("x-device-id", &alice_dev_id)],
            &poll_body,
            "127.0.0.1",
        ),
    ));
    assert_eq!(status, 200);

    // Alice & Bob sign in on Web
    let alice_web_login = serde_json::to_vec(&json!({"username": "alice", "password": "alice-pass-123", "name": "Alice Web"})).unwrap();
    let (_, alice_web) = reply_json(route(&st, req(Method::POST, "/account/login", &[], &[], &alice_web_login, "127.0.0.1")));
    let alice_web_hdr = format!("Bearer {}", alice_web["key"].as_str().unwrap());

    let bob_web_login = serde_json::to_vec(&json!({"username": "bob", "password": "bob-pass-123", "name": "Bob Web"})).unwrap();
    let (_, bob_web) = reply_json(route(&st, req(Method::POST, "/account/login", &[], &[], &bob_web_login, "127.0.0.1")));
    let bob_web_hdr = format!("Bearer {}", bob_web["key"].as_str().unwrap());

    // Alice sees her own device and can read its state + cover artwork
    let (status, devs) = reply_json(route(&st, req(Method::GET, "/api/devices", &[], &[("authorization", &alice_web_hdr)], b"", "127.0.0.1")));
    assert_eq!(status, 200);
    assert_eq!(devs["username"], json!("alice"));
    assert_eq!(devs["devices"].as_array().unwrap().len(), 1);
    assert_eq!(devs["devices"][0]["id"], json!(alice_dev_id));
    let cover_path = devs["devices"][0]["nowPlaying"]["cover"].as_str().unwrap().to_string();
    assert!(cover_path.starts_with("/artwork/r/"));

    let (status, state) = reply_json(route(
        &st,
        req(Method::GET, "/api/state", &[("device", &alice_dev_id)], &[("authorization", &alice_web_hdr)], b"", "127.0.0.1"),
    ));
    assert_eq!(status, 200);
    assert_eq!(state["playing"], json!(true));

    let rep = route(&st, req(Method::GET, &cover_path, &[], &[("authorization", &alice_web_hdr)], b"", "127.0.0.1"));
    assert_eq!(rep.status, 200);

    // Bob MUST NOT see Alice's device, state, control, receipt, or cover artwork
    let (status, bob_devs) = reply_json(route(&st, req(Method::GET, "/api/devices", &[], &[("authorization", &bob_web_hdr)], b"", "127.0.0.1")));
    assert_eq!(status, 200);
    assert_eq!(bob_devs["username"], json!("bob"));
    assert_eq!(bob_devs["devices"].as_array().unwrap().len(), 0);

    let (status, _) = reply_json(route(
        &st,
        req(Method::GET, "/api/state", &[("device", &alice_dev_id)], &[("authorization", &bob_web_hdr)], b"", "127.0.0.1"),
    ));
    assert_eq!(status, 404);

    let toggle = serde_json::to_vec(&json!({"op": "toggle"})).unwrap();
    let (status, _) = reply_json(route(
        &st,
        req(Method::POST, "/api/control", &[("device", &alice_dev_id)], &[("authorization", &bob_web_hdr)], &toggle, "127.0.0.1"),
    ));
    assert_eq!(status, 404);

    let (status, _) = reply_json(route(
        &st,
        req(Method::GET, "/api/receipt", &[("device", &alice_dev_id), ("command", "abc")], &[("authorization", &bob_web_hdr)], b"", "127.0.0.1"),
    ));
    assert_eq!(status, 404);

    let rep = route(&st, req(Method::GET, &cover_path, &[], &[("authorization", &bob_web_hdr)], b"", "127.0.0.1"));
    assert_eq!(rep.status, 404);

    // When Alice's phone logs out, device and artwork are immediately evicted
    let (status, _) = reply_json(route(&st, req(Method::POST, "/account/logout", &[], &[("authorization", &alice_dev_hdr)], b"{}", "127.0.0.1")));
    assert_eq!(status, 200);

    let (status, devs_after) = reply_json(route(&st, req(Method::GET, "/api/devices", &[], &[("authorization", &alice_web_hdr)], b"", "127.0.0.1")));
    assert_eq!(status, 200);
    assert_eq!(devs_after["devices"].as_array().unwrap().len(), 0);

    let rep = route(&st, req(Method::GET, &cover_path, &[], &[("authorization", &alice_web_hdr)], b"", "127.0.0.1"));
    assert_eq!(rep.status, 404);
}

#[test]
fn sqlite_read_pool_fts5_search_and_wal_checkpoint() {
    let tmp = TempDir::new("sqlite-opt");
    let st = make_state(&tmp);

    // 1. Verify retired write-only mirror_tracks_fts is absent while in-memory search handles CJK & English
    assert!(!st.eng.store.mirror.fts5_enabled(), "dead mirror_tracks_fts table should be retired");
    let tracks = json!([
        {"id": -1, "title": "北方女王", "artist": "尧十三", "album": "飞船，宇航员", "genre": "民谣", "year": "2015", "duration": 295},
        {"id": -2, "title": "Ok Computer", "artist": "Radiohead", "album": "OK Computer", "genre": "Rock", "year": "1997", "duration": 260},
        {"id": -3, "title": "小星星", "artist": "巴赫", "album": "测试", "genre": "Pop", "year": "2020", "duration": 180}
    ]);
    st.eng.store.mirror.sync("web-library", &json!("v3:100"), &tracks, None, false).unwrap();

    // Substring match via in-memory index
    let fts_hits = st.eng.store.mirror.fts_search("web-library", &["尧十三"]).expect("expected in-memory search hits");
    assert!(fts_hits.contains(&-1));
    assert!(!fts_hits.contains(&-2));

    let res = st.eng.store.mirror.query_local("web-library", &json!({"query": "尧十三"})).unwrap();
    assert_eq!(res["total"], json!(1));
    assert_eq!(res["tracks"][0]["title"], json!("北方女王"));

    let res_en = st.eng.store.mirror.query_local("web-library", &json!({"query": "radiohead"})).unwrap();
    assert_eq!(res_en["total"], json!(1));
    assert_eq!(res_en["tracks"][0]["id"], json!(-2));

    let res_short = st.eng.store.mirror.query_local("web-library", &json!({"query": "巴赫"})).unwrap();
    assert_eq!(res_short["total"], json!(1));
    assert_eq!(res_short["tracks"][0]["id"], json!(-3));

    // Verify new SQLite databases use auto_vacuum=INCREMENTAL (2) and key indexes exist
    let av: i64 = st.eng.store.db().query_row("PRAGMA auto_vacuum", [], |r| r.get(0)).unwrap();
    assert_eq!(av, 2, "web_player.sqlite3 should use incremental auto_vacuum");

    // 2. Verify Store read_db() does NOT block while a writer holds the write lock
    st.eng.store.set_kv("probe_key", "probe_val");
    {
        let _write_guard = st.eng.store.db();
        // Concurrent read via read_db() succeeds immediately while write lock is held!
        assert_eq!(st.eng.store.get_kv("probe_key", ""), "probe_val");
    }

    // 3. Verify WAL checkpoint truncates WAL cleanly across all databases
    st.eng.checkpoint_all_wals();
    for f in ["web_player.sqlite3-wal", "library_mirror.sqlite3-wal", "web_accounts.sqlite3-wal"] {
        let sz = std::fs::metadata(tmp.0.join(f)).map(|m| m.len()).unwrap_or(0);
        assert_eq!(sz, 0, "expected {f} to be truncated to 0 bytes after checkpoint, got {sz}");
    }
}

#[test]
fn classical_library_bookmarks_and_playback_keep_the_selected_recording() {
    let tmp = TempDir::new("classical");
    let st = make_state(&tmp);
    let control = |body: Value| st.eng.handle_control(&body, "hall", "listener", true, None).unwrap();
    let tracks = json!([
        {"id":-1, "title":"Aria", "part":"Aria", "work":"Goldberg Variations BWV 988", "album":"Goldberg Variations",
         "artist":"Glenn Gould", "composer":"J. S. Bach", "duration":98, "classical":true, "trackNumber":1},
        {"id":-2, "title":"Variation 2", "part":"Variation 2", "work":"Goldberg Variations BWV 988", "album":"Goldberg Variations",
         "artist":"Glenn Gould", "composer":"J. S. Bach", "duration":59, "classical":true, "trackNumber":2},
        {"id":-3, "title":"Aria", "part":"Aria", "work":"Goldberg Variations BWV 988", "album":"Goldberg Variations",
         "artist":"Glenn Gould", "composer":"J. S. Bach", "duration":173, "classical":true, "trackNumber":3}
    ]);
    st.eng.store.mirror.sync(listening_room_server::sources::DEVICE_ID, &json!("v1"), &tracks, None, false).unwrap();
    let save = control(json!({"op":"library", "action":"classical-bookmarks", "bookmarkOp":"save", "name":"多版本", "tab":"works", "multiOnly":true}));
    let query = json!({"op":"library", "action":"classical", "tab":"works", "compact":true});
    let list = control(query.clone());
    assert_eq!(list["bookmarks"][0]["multiOnly"], true);
    let removed = control(json!({"op":"library", "action":"classical-bookmarks", "bookmarkOp":"delete", "id":save["bookmarks"][0]["id"]}));
    assert_eq!(removed["bookmarks"], json!([]));

    let key = &list["works"][0]["key"];
    let detail = control(json!({"op":"library", "action":"classical", "workKey":key}));
    let second = &detail["performances"][1];
    assert!(second["recordingKey"].is_string());
    control(json!({"op":"library", "action":"classical-prefer", "workKey":key,
                   "recordingKey":second["recordingKey"], "albumKey":second["albumKey"]}));
    assert_eq!(control(query)["works"][0]["recordingKey"], second["recordingKey"]);
    let state = control(json!({"op":"library", "action":"play-list", "tracks":[{"id":-3}], "shuffle":false}));
    assert_eq!(state["nowPlaying"]["workKey"], *key);
    assert_eq!(state["nowPlaying"]["versionCount"], 2);
    assert_eq!(state["nowPlaying"]["movementCount"], 1);
    assert_eq!(state["queueTotal"], 1);
}

#[test]
fn ordered_cycle_requires_every_movement_before_changing_playback() {
    let tmp = TempDir::new("ordered-cycle");
    let st = make_state(&tmp);
    let control = |body: Value| st.eng.handle_control(&body, "hall", "listener", true, None);
    let tracks = json!([
        {"id":-1, "title":"I. Allegro", "work":"Spring RV 269", "artist":"Soloist", "duration":210},
        {"id":-2, "title":"II. Largo", "work":"Spring RV 269", "artist":"Soloist", "duration":140}
    ]);
    st.eng.store.mirror.sync(listening_room_server::sources::DEVICE_ID, &json!("v1"), &tracks, None, false).unwrap();
    let cycle = json!({"op":"library", "action":"play-list", "orderedCycle":true, "tracks":tracks});
    control(json!({"op":"repeat"})).unwrap();
    assert_eq!(control(cycle.clone()).unwrap()["repeat"], 1);
    control(json!({"op":"repeat"})).unwrap();
    let normal = control(json!({"op":"library", "action":"play-list", "ids":[-2], "shuffle":true})).unwrap();
    assert_eq!(normal["repeat"], 2);
    let mut stale = cycle.clone();
    stale["tracks"][1]["id"] = json!(-999);
    assert!(control(stale).is_err());
    assert!(control(json!({"op":"library","action":"play-list","orderedCycle":true,"ids":[-1,-1]})).is_err());
    let mut mismatch = cycle.clone();
    mismatch["ids"] = json!([-2,-1]);
    assert!(control(mismatch).is_err());
    let before = st.eng.build_state(false, "hall", "listener");
    assert_eq!(before["queueTotal"], 1);
    assert_eq!(before["repeat"], 2);
    assert_eq!(before["shuffle"], true);
    let state = control(cycle).unwrap();
    assert_eq!(state["repeat"], 0);
    assert_eq!(state["shuffle"], false);
    assert_eq!(state["queueTotal"], 2);
    assert_eq!(state["nowPlaying"]["id"], -1);
}

#[test]
fn composer_portraits_load_from_source_assets_and_deployed_bundle() {
    let tmp = TempDir::new("portraits");
    let st = make_state(&tmp);
    let fetch = |name: &str| {
        route(&st, req(Method::GET, &format!("/classical/portraits/{name}"), &[], &[], b"", "203.0.113.5"))
    };
    for (directory, body) in [("classical/portraits", "source image"), ("assets/portraits", "deployed image")] {
        let folder = tmp.0.join(directory);
        std::fs::create_dir_all(&folder).unwrap();
        std::fs::write(folder.join("bach.jpg"), body).unwrap();
        let portrait = fetch("bach.jpg");
        assert_eq!(portrait.status, 200);
        assert_eq!(hdr(&portrait, "content-type"), "image/jpeg");
        assert_eq!(reply_bytes(portrait), body.as_bytes());
        std::fs::write(folder.join("artist_seiji_ozawa.png"), body).unwrap();
        let png = fetch("artist_seiji_ozawa.png");
        assert_eq!(png.status, 200);
        assert_eq!(hdr(&png, "content-type"), "image/png");
        assert_eq!(reply_bytes(png), body.as_bytes());
    }
    for missing in ["unknown.jpg", "guide.json", "bach.png", "nested/bach.jpg", "nested/artist_seiji_ozawa.png"] {
        assert_eq!(fetch(missing).status, 404);
    }
}

#[test]
fn webdav_download_redirects_original_without_proxy_or_audio_probe() {
    let tmp = TempDir::new("direct-download");
    let st = make_state(&tmp);
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let url = format!("http://{}/dav", listener.local_addr().unwrap());
    for (id, enabled) in [("direct", true), ("disabled", false)] {
        st.eng.store.db().execute(
            "INSERT INTO sources (id,name,kind,config_json) VALUES (?1,?1,'webdav',?2)",
            [id.to_owned(), json!({"url": url, "direct302": enabled}).to_string()],
        ).unwrap();
    }
    st.eng.store.db().execute_batch(r#"
        INSERT INTO source_tracks (id,source_id,rel_path,file_name,meta_json) VALUES
        (-1,'direct','song.flac','song.flac','{}'),
        (-2,'disabled','other.flac','other.flac','{}'),
        (-3,'direct','disc.flac','disc.flac','{"cueTrack":1,"cueStart":10}');
    "#).unwrap();
    let peer = std::thread::spawn(move || {
        let (mut socket, _) = listener.accept().unwrap();
        socket.set_read_timeout(Some(std::time::Duration::from_secs(3))).unwrap();
        let mut request = Vec::new();
        while !request.ends_with(b"\r\n\r\n") {
            let mut b = [0u8; 1];
            socket.read_exact(&mut b).unwrap();
            request.push(b[0]);
        }
        let headers = String::from_utf8(request).unwrap().to_lowercase();
        assert!(headers.contains("range: bytes=0-1"));
        assert!(headers.contains("user-agent: test-phone"));
        socket.write_all(b"HTTP/1.1 302 Found\r\nLocation: https://cdn.invalid/song.flac?key=abc\r\nContent-Length: 0\r\n\r\n").unwrap();
    });
    let setup = serde_json::to_vec(&json!({"username":"admin", "password":"test-password-123", "name":"RegTest"})).unwrap();
    let (_, account) = reply_json(route(&st, req(Method::POST, "/account/setup", &[], &[], &setup, "127.0.0.1")));
    let auth = format!("Bearer {}", account["key"].as_str().unwrap());
    let fetch = |id: i64, method: Method, flag: &str, range: &str| {
        route(&st, req(method, &format!("/api/stream/{id}"), &[("raw", "1"), (flag, "1"), ("q", "1")],
            &[("authorization", &auth), ("user-agent", "test-phone"), ("range", range), ("x-forwarded-proto", "https")],
            b"", "127.0.0.1"))
    };
    let rep = fetch(-1, Method::GET, "download", "bytes=0-1");
    assert_eq!(rep.status, 302);
    assert_eq!(hdr(&rep, "Location"), "https://cdn.invalid/song.flac?key=abc");
    assert_eq!(hdr(&rep, "X-Stream-Mode"), "direct-302");
    assert!(matches!(rep.body, RBody::Empty));
    peer.join().unwrap();
    assert_eq!(fetch(-1, Method::GET, "dl", "bytes=4096-").status, 302);
    assert_eq!(fetch(-2, Method::GET, "download", "bytes=0-1").status, 502);
    assert_eq!(fetch(-3, Method::GET, "download", "bytes=0-1").status, 409);
    let head = fetch(-1, Method::HEAD, "download", "bytes=0-1");
    assert_eq!(head.status, 200);
    assert!(hdr(&head, "Content-Disposition").contains("song.flac"));
    assert!(matches!(head.body, RBody::Empty));
}

#[test]
fn mcp_library_zh_names_artist_scope_contract() {
    let tmp = TempDir::new("mcp-zh-artist");
    let st = make_state(&tmp);
    {
        let db = st.eng.store.db();
        db.execute("INSERT INTO sources (id, name, kind, config_json) VALUES ('s1', '测试源', 'local', '{}')", []).unwrap();
        for (id, meta) in [
            (-10i64, json!({"title": "Wei Yi", "artist": "Leehom Wang", "albumArtist": "Leehom Wang", "album": "The One and Only"})),
            (-11, json!({"title": "Beautiful", "artist": "Leehom Wang", "albumArtist": "Leehom Wang", "album": "18 Martial Arts"})),
            (-12, json!({"title": "唯一", "artist": "王力宏", "albumArtist": "王力宏", "album": "唯一"})),
            (-13, json!({"title": "Beautiful", "artist": "Secret Garden", "albumArtist": "Secret Garden", "album": "Storyteller"})),
            (-14, json!({"title": "One Shot [feat. 王力宏]", "artist": "林俊杰", "albumArtist": "林俊杰", "album": "因你而在"})),
        ] {
            db.execute(
                "INSERT INTO source_tracks (id, source_id, rel_path, file_name, meta_json) VALUES (?, 's1', ?, ?, ?)",
                rusqlite::params![id, format!("{id}.flac"), format!("{id}.flac"), meta.to_string()],
            )
            .unwrap();
        }
    }
    st.eng.store.merge_artists(&["Leehom Wang".into()], "王力宏").unwrap();

    let call = |name: &str, args: Value| -> Value {
        let payload = json!({"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": name, "arguments": args}});
        let (code, body) = listening_room_server::mcp::handle_payload(&st.eng, &payload);
        assert_eq!(code, 200);
        body.unwrap()["result"]["structuredContent"].clone()
    };

    // 1. tools/list advertises artist_id & cancel on library_zh_names
    let (code, list) = listening_room_server::mcp::handle_payload(&st.eng, &json!({"jsonrpc": "2.0", "id": 0, "method": "tools/list"}));
    assert_eq!(code, 200);
    let zh_tool = list.unwrap()["result"]["tools"].as_array().unwrap().iter().find(|t| t["name"] == "library_zh_names").unwrap().clone();
    assert!(zh_tool["inputSchema"]["properties"]["artist_id"].is_object());
    assert!(zh_tool["inputSchema"]["properties"]["action"]["enum"].as_array().unwrap().contains(&json!("cancel")));

    // 2. preview via alias "Leehom Wang" resolves to canonical "王力宏"
    let prev = call("library_zh_names", json!({"action": "preview", "artist_id": "Leehom Wang"}));
    assert_eq!(prev["ok"], true);
    assert_eq!(prev["artistId"], "王力宏");
    assert_eq!(prev["artistName"], "王力宏");
    assert_eq!(prev["totalTracks"], 3);
    assert_eq!(prev["alreadyChineseTracks"], 1);
    assert_eq!(prev["tracksNeedingTranslation"], 2);

    // 3. claim -> submit (rejects out-of-scope) -> apply -> verify search & isolation -> rollback
    let claimed = call("library_zh_names", json!({"action": "claim", "artist_id": "王力宏"}));
    let jid = claimed["jobId"].as_str().unwrap().to_string();
    assert_eq!(claimed["returned"], 2);

    let sub = call(
        "library_zh_names",
        json!({
            "action": "submit",
            "job_id": jid,
            "items": [
                {"kind": "title", "original": "Beautiful", "zh": "美丽", "sure": true},
                {"kind": "title", "original": "One Shot [feat. 王力宏]", "zh": "一击", "sure": true}
            ]
        }),
    );
    assert_eq!(sub["accepted"], 1);
    assert_eq!(sub["outOfScopeRejected"], 1);

    let applied = call("library_zh_names", json!({"action": "apply", "job_id": jid, "confirm": true}));
    assert_eq!(applied["ok"], true);
    for _ in 0..500 {
        let s = call("library_zh_names", json!({"action": "status", "job_id": jid}));
        if s["running"] == false && s["job"]["status"] == "completed" {
            break;
        }
        std::thread::sleep(std::time::Duration::from_millis(10));
    }

    // Wang Leehom's "Beautiful" shows "美丽", Secret Garden's "Beautiful" stays "Beautiful"
    let search_zh = call("music_search", json!({"source": "local", "kind": "TRACK", "query": "美丽"}));
    let zh_tracks = search_zh["tracks"].as_array().unwrap();
    assert!(zh_tracks.iter().any(|t| t["id"] == -11 && t["title"] == "美丽"));
    let search_orig = call("music_search", json!({"source": "local", "kind": "TRACK", "query": "Beautiful"}));
    let orig_tracks = search_orig["tracks"].as_array().unwrap();
    assert!(orig_tracks.iter().any(|t| t["id"] == -11 && t["title"] == "美丽"));
    assert!(orig_tracks.iter().any(|t| t["id"] == -13 && t["title"] == "Beautiful"));

    // Rollback restores original display
    let rb = call("library_zh_names", json!({"action": "rollback", "job_id": jid, "artist_id": "Leehom Wang", "confirm": true}));
    assert_eq!(rb["ok"], true);
    assert_eq!(rb["restored"], 1);
    assert_eq!(st.eng.store.get_remote_track(-11).unwrap()["title"], "Beautiful");
    assert_eq!(st.eng.store.get_remote_track(-13).unwrap()["title"], "Beautiful");
}

#[test]
fn zones_control_stays_on_central_server_even_when_device_param_is_set() {
    let tmp = TempDir::new("zones-central");
    let st = make_state(&tmp);

    // 1. Setup admin user & register two remote player devices (desktop + android)
    let admin = st.eng.auth.setup_first_admin("alice", "secret123", "Web", "127.0.0.1").unwrap();
    let web_key = admin["key"].as_str().unwrap().to_string();
    let home = st.eng.auth.login("alice", "secret123", "家庭无损音乐服务器", "127.0.0.1", "desktop", "web-srv-000000000001").unwrap();
    let home_id = home["id"].as_str().unwrap().to_string();
    let m7 = st.eng.auth.login("alice", "secret123", "Shanling M7", "127.0.0.1", "android", "and-000000000002").unwrap();
    let m7_id = m7["id"].as_str().unwrap().to_string();

    let auth_hdr = format!("Bearer {web_key}");
    let body = serde_json::to_vec(&json!({"op": "zones", "action": "list"})).unwrap();

    // 2. Direct call (new frontend via callCloud): returns browser + both devices
    let (status, direct) = reply_json(route(
        &st,
        req(Method::POST, "/api/control", &[], &[("authorization", &auth_hdr)], &body, "127.0.0.1"),
    ));
    assert_eq!(status, 200);
    let ids: Vec<&str> = direct["zones"].as_array().unwrap().iter().filter_map(|z| z["id"].as_str()).collect();
    assert!(ids.contains(&"browser"), "browser zone missing: {direct}");
    assert!(ids.contains(&home_id.as_str()), "home server missing: {direct}");
    assert!(ids.contains(&m7_id.as_str()), "M7 missing: {direct}");

    // 3. Legacy/cached call with `?device=<home_id>` MUST NOT relay to home server;
    //    it executes on the central server and wraps `{ok, result}` so callNetwork unwraps it.
    let (status2, wrapped) = reply_json(route(
        &st,
        req(
            Method::POST,
            "/api/control",
            &[("device", &home_id)],
            &[("authorization", &auth_hdr)],
            &body,
            "127.0.0.1",
        ),
    ));
    assert_eq!(status2, 200);
    assert_eq!(wrapped["ok"], true);
    let ids2: Vec<&str> = wrapped["result"]["zones"]
        .as_array()
        .unwrap()
        .iter()
        .filter_map(|z| z["id"].as_str())
        .collect();
    assert!(ids2.contains(&"browser"), "browser zone missing in wrapped reply: {wrapped}");
    assert!(ids2.contains(&home_id.as_str()), "home server missing in wrapped reply: {wrapped}");
    assert!(ids2.contains(&m7_id.as_str()), "M7 missing in wrapped reply: {wrapped}");
}

static BACKUP_TEST_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

#[test]
fn full_backup_export_is_private_and_converts_only_the_copy() {
    let _backup_guard = BACKUP_TEST_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let tmp = TempDir::new("full-backup");
    let st = make_state(&tmp);
    let url = "/admin/api/full-backup";
    let peer = "127.0.0.1";
    let send = |headers: &[(&str, &str)], body: &[u8]| route(&st, req(Method::POST, url, &[], headers, body, peer));
    let body = br#"{"password":"pass1234","qnap":true}"#;
    assert_eq!(send(&[], body).status, 401);
    let user = st.eng.auth.setup_first_admin("admin", "pass1234", "web", peer).unwrap();
    let token = format!("Bearer {}", user["key"].as_str().unwrap());
    let headers = [("authorization", token.as_str()), ("x-backup-request", "1")];
    assert_eq!(send(&headers[..1], body).status, 403);
    assert_eq!(send(&headers, br#"{"password":"bad"}"#).status, 403);
    let dir = tmp.0.join("data");
    let live = rusqlite::Connection::open(dir.join("web_player.sqlite3")).unwrap();
    live.execute("INSERT INTO sources(id,name,kind,config_json) VALUES('test','test','webdav',?1)",
        [r#"{"subpath":"/115/music/Standard 2"}"#]).unwrap();
    std::fs::create_dir_all(dir.join("mirror_artwork")).unwrap();
    std::fs::write(dir.join("mirror_artwork/test.jpg"), b"art").unwrap();
    let res = send(&headers, body);
    assert_eq!(res.status, 200);
    assert!(hdr(&res, "Cache-Control").contains("no-store"));
    let bytes = reply_bytes(res);
    let out = tmp.0.join("out");
    let mut archive = tar::Archive::new(flate2::read::GzDecoder::new(bytes.as_slice()));
    archive.unpack(&out).unwrap();
    for path in ["config/config.json", "data/mirror_artwork/test.jpg", "data/library_mirror.sqlite3", "data/relay_mirror.db"] {
        assert!(out.join(path).is_file(), "{path}");
    }
    let copy = rusqlite::Connection::open(out.join("data/web_player.sqlite3")).unwrap();
    assert_eq!(copy.query_row("SELECT json_extract(config_json,'$.path') FROM sources WHERE id='test'", [], |r|r.get::<_,String>(0)).unwrap(), "/music/music/Standard 2");
    assert_eq!(live.query_row("SELECT kind FROM sources WHERE id='test'", [], |r|r.get::<_,String>(0)).unwrap(), "webdav");
    let accounts = rusqlite::Connection::open(out.join("data/web_accounts.sqlite3")).unwrap();
    assert_eq!(accounts.query_row("SELECT count(*) FROM sessions", [], |r|r.get::<_,i64>(0)).unwrap(), 0);
    assert!(st.eng.auth.verify(&token, "").is_some());
}

#[test]
fn restore_checks_access_order_and_rejects_corrupt_archives() {
    let tmp = TempDir::new("restore");
    let st = make_state(&tmp);
    let peer = "127.0.0.1";
    let url = "/admin/api/restore";
    let send = |action: &str, headers: &[(&str, &str)], body: &[u8]| {
        route(&st, req(Method::POST, url, &[("action", action)], headers, body, peer))
    };
    let start = br#"{"password":"pass1234","size":3}"#;
    assert_eq!(send("start", &[], start).status, 401);
    let user = st.eng.auth.setup_first_admin("admin", "pass1234", "web", peer).unwrap();
    let token = format!("Bearer {}", user["key"].as_str().unwrap());
    let mut headers = vec![("authorization", token.as_str())];
    assert_eq!(send("start", &headers, start).status, 403);
    headers.push(("x-restore-request", "1"));
    assert_eq!(send("start", &headers, br#"{"password":"wrong","size":3}"#).status, 403);
    let (code, result) = reply_json(send("start", &headers, start));
    assert_eq!(code, 200);
    headers.push(("x-restore-id", result["id"].as_str().unwrap()));
    assert_eq!(send("apply", &headers, br#"{"confirm":true}"#).status, 400);
    headers.push(("x-offset", "1"));
    assert_eq!(send("chunk", &headers, b"bad").status, 400);
    headers.pop();
    headers.push(("x-offset", "0"));
    assert_eq!(send("chunk", &headers, b"bad").status, 200);
    assert_eq!(send("inspect", &headers, b"{}").status, 202);
    for _ in 0..100 {
        std::thread::sleep(std::time::Duration::from_millis(20));
        let status = send("status", &headers, b"{}").status;
        if status == 202 || status == 409 { continue; }
        assert_eq!(status, 400);
        assert!(st.eng.auth.verify(&token, "").is_some());
        assert!(!tmp.0.join("data/.lr-current").exists());
        return;
    }
    panic!("validation timed out")
}

#[test]
fn mobile_incremental_sync_round_trip() {
    let tmp = TempDir::new("mobile-delta");
    let st = make_state(&tmp);
    let setup = json!({"username":"mobileadmin","password":"test-password-123","name":"Test"});
    let (_, account) = reply_json(route(&st, req(Method::POST,"/account/setup",&[],&[],setup.to_string().as_bytes(),"127.0.0.1")));
    let auth = format!("Bearer {}",account["key"].as_str().unwrap());
    let read = |base: &str, delta: &str| {
        let rep = route(&st,req(Method::GET,"/api/mobile-library",&[("rev",base),("delta",delta)],&[("authorization",&auth)],b"","127.0.0.1"));
        let (code,body) = reply_json(rep);
        assert_eq!(code,200);
        body
    };
    let sync = |rev:&str, tracks:&[Value]| {
        st.eng.store.mirror.sync(listening_room_server::sources::DEVICE_ID,&json!(rev),&json!(tracks),Some(&json!({"Demo":[-1,-2]})),false).unwrap();
    };
    let mut items: Vec<_>=(1..=100).map(|i|json!({"id":-i,"title":format!("Song {i}"),"artist":"Artist","album":format!("Album {i}")})).collect();
    sync("one",&items);
    let full=read("","1");
    let base=full["revision"].as_str().unwrap();
    assert_eq!(read(base,"1")["upToDate"],true);
    items.remove(8);
    items[1]["title"]=json!("Updated");
    items.insert(4,json!({"id":-123,"title":"Inserted","artist":"Artist","album":"New"}));
    sync("two",&items);
    let patch=read(base,"1");
    assert_eq!(patch["delta"],true);
    assert_eq!(patch["playlistsUnchanged"],true);
    assert!(patch.get("playlists").is_none());
    assert_eq!(patch["positions"],json!([1,4]));
    assert_eq!(patch["removed"],json!([-9]));
    assert_eq!(patch["upserts"][0]["title"],"Updated");
    assert_eq!(patch["upserts"][1]["id"],-123);
    assert_eq!(patch["total"],100);
    assert!(patch.get("order").is_none());
    let legacy=read(base,"0");
    assert_eq!(legacy["tracks"].as_array().unwrap().len(),100);
    assert_eq!(legacy["idsHash"],patch["idsHash"]);
    assert_eq!(read("unknown","1"),legacy);
    let cover=legacy["tracks"][0]["cover"].as_str().unwrap();
    let token=cover.trim_start_matches("/artwork/m/").trim_end_matches(".jpg");
    st.eng.store.set_kv(&format!("mobile-cover:{token}"),"abcd");
    items.swap(5,7);
    sync("three",&items);
    let next=read(legacy["revision"].as_str().unwrap(),"1");
    assert_eq!(next["upserts"][0]["cover"],format!("{cover}?v=abcd"));
    assert_eq!(next["order"][5],items[5]["id"]);
    assert_eq!(read(base,"1")["upserts"].as_array().unwrap().len(),3);
    st.eng.store.mirror.sync(listening_room_server::sources::DEVICE_ID,&json!("only-lists"),&json!(items),None,false).unwrap();
    let lists=read(next["revision"].as_str().unwrap(),"1");
    assert_eq!(lists["playlists"],json!({}));
    assert_eq!(lists["upserts"],json!([]));
    let dir=tmp.0.join("data/mobile-history");
    std::fs::write(dir.join(format!("{base}.idx")),b"bad").unwrap();
    assert!(read(base,"1")["tracks"].is_array());
    for i in 0..35 {
        items[0]["title"]=json!(format!("new {i}"));
        sync(&format!("more{i}"),&items);
        read("","1");
    }
    assert_eq!(std::fs::read_dir(dir).unwrap().count(),32);
    assert!(read(base,"1")["tracks"].is_array());
}

#[test]
fn relay_cover_recovers_after_offline_miss_and_supports_large_view() {
    let tmp = TempDir::new("relay-cover");
    let st = make_state(&tmp);
    let mirror = &st.eng.relay.mirror;
    mirror.sync("player", &json!("v2:1"), &json!([{"id":-7,"title":"Song","artist":"Artist","album":"Album"}]), None, false).unwrap();
    let path = &mirror.album_cover_urls("player", &[-7].into_iter().collect())[&-7];
    let get = |q: &[(&str, &str)]| route(&st, req(Method::GET, path, q, &[], b"", "203.0.113.5"));
    let miss = get(&[]);
    assert_eq!(miss.status, 404);
    assert_eq!(hdr(&miss, "cache-control"), "no-store");
    mirror.store_artwork(path.trim_start_matches("/artwork/m/").trim_end_matches(".jpg"), Some(b"\xff\xd8\xff\xe0"));
    for rep in [get(&[]), get(&[("raw","1")])] {
        assert_eq!(rep.status, 200);
        assert_eq!(reply_bytes(rep), b"\xff\xd8\xff\xe0");
    }
}

#[test]
fn security_p0_zones_share_dlna_ai_and_gzip_hardening() {
    let tmp = TempDir::new("sec-p0");
    let st = make_state(&tmp);
    let admin = st.eng.auth.setup_first_admin("admin1", "adminpass123", "Web", "127.0.0.1").unwrap();
    let admin_auth = format!("Bearer {}", admin["key"].as_str().unwrap());
    // Create a restricted non-admin user with NO cloud library, NO streaming, only allowAi=true
    let perms = json!({
        "allowDownload": false, "allowTidal": false, "allowQobuz": false,
        "allowNetease": false, "allowCloudLibrary": false, "allowAi": true
    });
    st.eng.auth.upsert_user("guest1", "guestpass123", Some("user"), Some(&perms)).unwrap();
    let guest = st.eng.auth.login("guest1", "guestpass123", "Web", "127.0.0.1", "web", "web-guest-00001").unwrap();
    let guest_auth = format!("Bearer {}", guest["key"].as_str().unwrap());

    // 1. Non-admin cannot escalate via zones.control to mcp-config / web-users / sources
    for forbidden in ["mcp-config", "web-users", "sources", "library-scan"] {
        let body = serde_json::to_vec(&json!({"op": "zones", "action": "control", "target": "browser", "cmd": forbidden})).unwrap();
        let (code, _) = reply_json(route(&st, req(Method::POST, "/api/control", &[], &[("authorization", &guest_auth)], &body, "127.0.0.1")));
        assert_eq!(code, 403, "zones.control must block {forbidden}");
    }

    // 2. Non-admin without allowCloudLibrary cannot create share links or DLNA cast local tracks
    let share_body = serde_json::to_vec(&json!({"op": "share-link", "action": "create", "trackIds": [-10]})).unwrap();
    let (code, _) = reply_json(route(&st, req(Method::POST, "/api/control", &[], &[("authorization", &guest_auth)], &share_body, "127.0.0.1")));
    assert_eq!(code, 403);

    // 3. Admin share-link create -> list -> revoke actually persists & deletes from kv_store
    let (code, created) = reply_json(route(&st, req(Method::POST, "/api/control", &[], &[("authorization", &admin_auth)], &share_body, "127.0.0.1")));
    assert_eq!(code, 200);
    let tok = created["share"]["token"].as_str().unwrap().to_string();
    let list_body = serde_json::to_vec(&json!({"op": "share-link", "action": "list"})).unwrap();
    let (code, listed) = reply_json(route(&st, req(Method::POST, "/api/control", &[], &[("authorization", &admin_auth)], &list_body, "127.0.0.1")));
    assert_eq!(code, 200);
    assert!(listed["shares"].as_array().unwrap().iter().any(|s| s["token"] == tok));
    let rev_body = serde_json::to_vec(&json!({"op": "share-link", "action": "revoke", "token": tok})).unwrap();
    let (code, revoked) = reply_json(route(&st, req(Method::POST, "/api/control", &[], &[("authorization", &admin_auth)], &rev_body, "127.0.0.1")));
    assert_eq!(code, 200);
    assert_eq!(revoked["ok"], true);
    let (_, listed2) = reply_json(route(&st, req(Method::POST, "/api/control", &[], &[("authorization", &admin_auth)], &list_body, "127.0.0.1")));
    assert!(!listed2["shares"].as_array().unwrap().iter().any(|s| s["token"] == tok));

    // 4. DLNA rejects SSRF URLs (loopback / cloud metadata / public internet)
    for bad_url in ["http://127.0.0.1:8880/admin", "http://169.254.169.254/latest/meta-data/", "https://example.com/ctrl"] {
        let body = serde_json::to_vec(&json!({"op": "dlna", "action": "pause", "avTransportUrl": bad_url})).unwrap();
        let (code, _) = reply_json(route(&st, req(Method::POST, "/api/control", &[], &[("authorization", &admin_auth)], &body, "127.0.0.1")));
        assert!(code == 400 || code == 403, "DLNA must reject SSRF URL {bad_url}, got {code}");
    }

    // 5. Gzip bomb exceeds bounded decompression limit without OOM
    let big = vec![b'A'; 128 * 1024];
    let gz = listening_room_server::util::gzip_bytes(&big);
    assert!(listening_room_server::util::gunzip_bytes_limited(&gz, 64 * 1024).is_err());
    assert_eq!(listening_room_server::util::gunzip_bytes_limited(&gz, 128 * 1024).unwrap().len(), 128 * 1024);
}

#[test]
fn p1a_thumb_cache_dsd_precedence_staging_gc_and_cue_cjk() {
    // 1. Orphaned dl_staging entries are cleaned on startup
    let tmp = TempDir::new("p1a-nas");
    let data_dir = tmp.0.join("data");
    let orphan_dir = data_dir.join("dl_staging/job_stale_001");
    std::fs::create_dir_all(&orphan_dir).unwrap();
    std::fs::write(orphan_dir.join("leak.flac"), b"stale-bytes").unwrap();
    let st = make_state(&tmp);
    assert!(!orphan_dir.exists(), "orphaned dl_staging dir should be removed on startup");

    // 2. Thumbnail server persists to disk cache, honors Accept: image/webp without double encode, sets Vary: Accept
    let mut big_jpg = std::io::Cursor::new(Vec::new());
    image::DynamicImage::new_rgb8(800, 800)
        .write_to(&mut big_jpg, image::ImageFormat::Jpeg)
        .unwrap();
    let mirror = &st.eng.relay.mirror;
    mirror
        .sync("player", &json!("v2:1"), &json!([{"id":-9,"title":"A","artist":"B","album":"C"}]), None, false)
        .unwrap();
    let path = &mirror.album_cover_urls("player", &[-9].into_iter().collect())[&-9];
    let token = path.trim_start_matches("/artwork/m/").trim_end_matches(".jpg");
    mirror.store_artwork(token, Some(big_jpg.get_ref()));

    let rep_webp = route(
        &st,
        req(Method::GET, path, &[("w", "160")], &[("accept", "image/webp,*/*")], b"", "127.0.0.1"),
    );
    assert_eq!(rep_webp.status, 200);
    assert_eq!(hdr(&rep_webp, "content-type"), "image/webp");
    assert_eq!(hdr(&rep_webp, "vary"), "Accept");
    let etag_w = hdr(&rep_webp, "etag").to_string();
    let rep_304 = route(
        &st,
        req(
            Method::GET,
            path,
            &[("w", "160")],
            &[("accept", "image/webp"), ("if-none-match", &etag_w)],
            b"",
            "127.0.0.1",
        ),
    );
    assert_eq!(rep_304.status, 304);

    let rep_jpg = route(
        &st,
        req(Method::GET, path, &[("w", "160")], &[("accept", "image/jpeg")], b"", "127.0.0.1"),
    );
    assert_eq!(rep_jpg.status, 200);
    assert_eq!(hdr(&rep_jpg, "content-type"), "image/jpeg");
    assert!(data_dir.join("thumb_cache").is_dir());
    assert!(std::fs::read_dir(data_dir.join("thumb_cache")).unwrap().count() >= 2);

    // 3. ?dsd=1 takes precedence over q=0 (serves native DSF bytes directly without ffmpeg transcode)
    let music_dir = tmp.0.join("dsd_music");
    std::fs::create_dir_all(&music_dir).unwrap();
    let dsf_bytes = b"DSD-NATIVE-PAYLOAD-0123456789";
    std::fs::write(music_dir.join("test.dsf"), dsf_bytes).unwrap();
    let setup = serde_json::to_vec(&json!({"username": "admin", "password": "test-password-123", "name": "RegTest"})).unwrap();
    let (_, body) = reply_json(route(&st, req(Method::POST, "/account/setup", &[], &[], &setup, "127.0.0.1")));
    let auth_hdr = format!("Bearer {}", body["key"].as_str().unwrap());
    st.eng
        .store
        .save_source(&json!({
            "id": "src_dsd_test",
            "name": "DSD Local",
            "kind": "local",
            "libraryType": "standard",
            "config": {"path": music_dir.to_string_lossy()}
        }))
        .unwrap();
    st.eng.store.scan_source_sync("src_dsd_test").unwrap();
    let tid: i64 = st
        .eng
        .store
        .db()
        .query_row("SELECT id FROM source_tracks WHERE file_name='test.dsf'", [], |r| r.get(0))
        .unwrap();
    let rep_dsd = route(
        &st,
        req(
            Method::GET,
            &format!("/api/stream/{tid}"),
            &[("q", "0"), ("dsd", "1")],
            &[("authorization", &auth_hdr)],
            b"",
            "127.0.0.1",
        ),
    );
    assert_eq!(rep_dsd.status, 200);
    assert!(hdr(&rep_dsd, "X-Audio-Transcode").is_empty());
    assert_eq!(reply_bytes(rep_dsd), dsf_bytes);

    // 4. CUE decoder distinguishes Japanese Shift-JIS and Simplified Chinese GB18030
    let (sjis_bytes, _, _) = encoding_rs::SHIFT_JIS.encode("TITLE \"さくら・夜の歌\"\nPERFORMER \"久石譲\"\n");
    let decoded_sjis = listening_room_server::cue::decode_cue_bytes(&sjis_bytes);
    assert!(decoded_sjis.contains("さくら"), "expected Shift-JIS decode, got: {decoded_sjis}");
    let (gb_bytes, _, _) = encoding_rs::GB18030.encode("TITLE \"春风十里\"\nPERFORMER \"鹿先森乐队\"\n");
    let decoded_gb = listening_room_server::cue::decode_cue_bytes(&gb_bytes);
    assert!(decoded_gb.contains("春风十里"), "expected GB18030 decode, got: {decoded_gb}");
}

#[test]
fn html_gzip_etag_backup_ticket_and_build_metadata() {
    let _backup_guard = BACKUP_TEST_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let tmp = TempDir::new("batch5");
    let st = make_state(&tmp);

    // 1. /health keeps exact JSON body and exposes X-Server-Version header
    let rep_health = route(&st, req(Method::GET, "/health", &[], &[], b"", "203.0.113.5"));
    assert_eq!(rep_health.status, 200);
    assert!(!hdr(&rep_health, "X-Server-Version").is_empty());
    assert_eq!(reply_bytes(rep_health), br#"{"ok":true}"#);

    // 2. /metrics exposes build.version & build.gitSha
    let rep_metrics = route(&st, req(Method::GET, "/metrics", &[], &[], b"", "127.0.0.1"));
    let (code, metrics_json) = reply_json(rep_metrics);
    assert_eq!(code, 200);
    assert!(!metrics_json["build"]["version"].as_str().unwrap_or("").is_empty());
    assert!(!metrics_json["build"]["gitSha"].as_str().unwrap_or("").is_empty());

    // 3. index.html gzip + ETag + 304 + locked vs unlocked variant isolation
    let rep_locked = route(
        &st,
        req(Method::GET, "/", &[], &[("accept-encoding", "gzip")], b"", "203.0.113.5"),
    );
    assert_eq!(rep_locked.status, 200);
    assert_eq!(hdr(&rep_locked, "Content-Encoding"), "gzip");
    assert_eq!(hdr(&rep_locked, "Vary"), "Accept-Encoding");
    let etag_locked = hdr(&rep_locked, "ETag").to_string();
    assert!(!etag_locked.is_empty());
    let plain_locked = String::from_utf8(
        listening_room_server::util::gunzip_bytes(&reply_bytes(rep_locked)).unwrap(),
    )
    .unwrap();
    assert!(plain_locked.contains("data-unified=\"1\""));
    assert!(plain_locked.contains("cloud-locked"));

    let rep_304 = route(
        &st,
        req(
            Method::GET,
            "/",
            &[],
            &[("accept-encoding", "gzip"), ("if-none-match", &etag_locked)],
            b"",
            "203.0.113.5",
        ),
    );
    assert_eq!(rep_304.status, 304);
    assert!(reply_bytes(rep_304).is_empty());

    // 4. Setup admin, verify unlocked HTML has distinct ETag and overview exposes build metadata
    let setup = serde_json::to_vec(&json!({"username": "admin", "password": "backup-secret-password", "name": "B5"})).unwrap();
    let (_, login) = reply_json(route(&st, req(Method::POST, "/account/setup", &[], &[], &setup, "127.0.0.1")));
    let tok = login["key"].as_str().unwrap().to_string();
    let auth_hdr = format!("Bearer {tok}");

    let rep_unlocked = route(
        &st,
        req(
            Method::GET,
            "/",
            &[],
            &[("accept-encoding", "gzip"), ("authorization", &auth_hdr)],
            b"",
            "127.0.0.1",
        ),
    );
    assert_eq!(rep_unlocked.status, 200);
    let etag_unlocked = hdr(&rep_unlocked, "ETag").to_string();
    assert_ne!(etag_locked, etag_unlocked);
    let plain_unlocked = String::from_utf8(
        listening_room_server::util::gunzip_bytes(&reply_bytes(rep_unlocked)).unwrap(),
    )
    .unwrap();
    assert!(!plain_unlocked.contains("cloud-locked"));

    let (ov_code, ov) = reply_json(route(
        &st,
        req(Method::GET, "/admin/api/overview", &[], &[("authorization", &auth_hdr)], b"", "127.0.0.1"),
    ));
    assert_eq!(ov_code, 200);
    assert_eq!(ov["server"]["version"], listening_room_server::BUILD_VERSION);
    assert_eq!(ov["server"]["gitSha"], listening_room_server::BUILD_GIT_SHA);

    // 5. Full backup one-time streaming ticket: issue -> HEAD does not consume -> GET streams -> replay 403
    let ticket_body = serde_json::to_vec(&json!({
        "password": "backup-secret-password",
        "qnap": false,
        "mode": "ticket",
        "filename": "custom-snapshot.tar.gz"
    }))
    .unwrap();
    let (tk_code, tk_json) = reply_json(route(
        &st,
        req(
            Method::POST,
            "/admin/api/full-backup",
            &[],
            &[("authorization", &auth_hdr), ("x-backup-request", "1")],
            &ticket_body,
            "127.0.0.1",
        ),
    ));
    assert_eq!(tk_code, 200);
    let ticket = tk_json["ticket"].as_str().unwrap().to_string();
    assert!(ticket.len() >= 24);

    let rep_head = route(
        &st,
        req(Method::HEAD, "/admin/api/full-backup", &[("ticket", &ticket)], &[], b"", "127.0.0.1"),
    );
    assert_eq!(rep_head.status, 405);

    let rep_dl = route(
        &st,
        req(Method::GET, "/admin/api/full-backup", &[("ticket", &ticket)], &[], b"", "127.0.0.1"),
    );
    assert_eq!(rep_dl.status, 200);
    assert_eq!(hdr(&rep_dl, "Content-Type"), "application/gzip");
    assert_eq!(hdr(&rep_dl, "Content-Disposition"), "attachment; filename=\"custom-snapshot.tar.gz\"");
    let gz_bytes = reply_bytes(rep_dl);
    assert!(gz_bytes.len() > 20);
    assert_eq!(&gz_bytes[..2], &[0x1f, 0x8b]); // valid gzip magic

    // Replay must fail
    let rep_replay = route(
        &st,
        req(Method::GET, "/admin/api/full-backup", &[("ticket", &ticket)], &[], b"", "127.0.0.1"),
    );
    assert_eq!(rep_replay.status, 403);

    // 6. Verify Engine::with_session deferred SQLite persistence is still synchronous before return
    let vol_body = serde_json::to_vec(&json!({"op": "volume", "value": 63})).unwrap();
    let (v_code, _) = reply_json(route(
        &st,
        req(Method::POST, "/api/control", &[], &[("authorization", &auth_hdr)], &vol_body, "127.0.0.1"),
    ));
    assert_eq!(v_code, 200);
    let saved = st.eng.store.get_kv_json("saved_queue_v2:admin:main");
    assert_eq!(saved["volume"], 63);
}

#[test]
fn mcp_protocol_resources_and_schema_contract() {
    let tmp = TempDir::new("mcp-proto-schema");
    let st = make_state(&tmp);

    // 1. initialize returns version, capabilities.resources and instructions
    let (code, init) = listening_room_server::mcp::handle_payload(
        &st.eng,
        &json!({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-06-18"}}),
    );
    assert_eq!(code, 200);
    let res = &init.unwrap()["result"];
    assert_eq!(res["serverInfo"]["version"], listening_room_server::BUILD_VERSION);
    assert!(res["capabilities"]["resources"].is_object());
    assert!(res["instructions"].as_str().unwrap_or("").contains("先检查与预览"));

    // 2. tools/list schema integrity
    let (code, tlist) = listening_room_server::mcp::handle_payload(
        &st.eng,
        &json!({"jsonrpc": "2.0", "id": 2, "method": "tools/list"}),
    );
    assert_eq!(code, 200);
    let tools = tlist.unwrap()["result"]["tools"].as_array().unwrap().clone();
    assert!(tools.len() >= 25);
    let mut seen = std::collections::HashSet::new();
    for t in &tools {
        let name = t["name"].as_str().unwrap();
        assert!(seen.insert(name.to_string()), "duplicate tool {name}");
        assert_eq!(t["inputSchema"]["type"], "object", "tool {name} inputSchema type");
        assert!(t["annotations"].is_object(), "tool {name} missing annotations");
    }
    for required in ["playlist_manage", "playlist_links", "genre_manage", "backup_rollback", "server_admin", "library_tracks", "library_governance", "classical_manage", "files_manage", "users_manage", "archive_manage", "playback_devices"] {
        assert!(seen.contains(required), "missing tool {required}");
    }

    // 3. resources/list & resources/read
    let (code, rlist) = listening_room_server::mcp::handle_payload(
        &st.eng,
        &json!({"jsonrpc": "2.0", "id": 3, "method": "resources/list"}),
    );
    assert_eq!(code, 200);
    let resources = rlist.unwrap()["result"]["resources"].as_array().unwrap().clone();
    assert_eq!(resources.len(), 6);
    for r in &resources {
        let uri = r["uri"].as_str().unwrap();
        let (rc, rbody) = listening_room_server::mcp::handle_payload(
            &st.eng,
            &json!({"jsonrpc": "2.0", "id": 4, "method": "resources/read", "params": {"uri": uri}}),
        );
        assert_eq!(rc, 200, "resource {uri}");
        let text = rbody.unwrap()["result"]["contents"][0]["text"].as_str().unwrap().to_string();
        assert!(serde_json::from_str::<Value>(&text).is_ok(), "invalid json in resource {uri}");
    }

    // 4. GET /mcp endpoint reports version, toolsCount & resourcesCount
    let tok = st.eng.mcp_token.lock().clone();
    let (hc, hbody) = reply_json(route(
        &st,
        req(Method::GET, "/mcp", &[], &[("authorization", &format!("Bearer {tok}"))], b"", "127.0.0.1"),
    ));
    assert_eq!(hc, 200);
    assert_eq!(hbody["version"], listening_room_server::BUILD_VERSION);
    assert_eq!(hbody["toolsCount"].as_u64().unwrap() as usize, tools.len());
    assert_eq!(hbody["resourcesCount"], 6);
}

#[test]
fn mcp_playlist_health_scoped_repair_management_and_rollback() {
    let tmp = TempDir::new("mcp-playlist-ops");
    let st = make_state(&tmp);
    {
        let db = st.eng.store.db();
        db.execute("INSERT INTO sources (id, name, kind, config_json) VALUES ('s1', '测试源', 'local', '{}')", []).unwrap();
        for (id, meta) in [
            (-100i64, json!({"title": "Song A", "artist": "Artist 1", "album": "Album 1", "duration": 200})),
            (-101, json!({"title": "Song B", "artist": "Artist 1", "album": "Album 1", "duration": 180})),
            (-102, json!({"title": "Dup Song", "artist": "Artist 2", "album": "Album 2", "duration": 210})),
            (-103, json!({"title": "Dup Song", "artist": "Artist 2", "album": "Album 2", "duration": 211})),
            (-104, json!({"title": "Hist Song", "artist": "Artist 3", "album": "Album 3", "duration": 240})),
            (-105, json!({"title": "Dur Mismatch", "artist": "Artist 4", "album": "Album 4", "duration": 300})),
        ] {
            db.execute(
                "INSERT INTO source_tracks (id, source_id, rel_path, file_name, meta_json) VALUES (?, 's1', ?, ?, ?)",
                rusqlite::params![id, format!("{id}.flac"), format!("{id}.flac"), meta.to_string()],
            ).unwrap();
        }
        // Play history for a dead ID (-902) that has no saved snapshot
        db.execute(
            "INSERT INTO play_events (track_id, title, artist, album, duration_ms, played_at) VALUES (-902, 'Hist Song', 'Artist 3', 'Album 3', 240000, 1000)",
            [],
        ).unwrap();
    }
    st.eng.store.sync_mirror_from_db();

    // Seed two playlists directly with broken, ambiguous, unmatched, local & online items
    {
        let db = st.eng.store.db();
        let p1_items = json!([
            {"id": -100, "kind": "local", "title": "Song A", "artist": "Artist 1", "album": "Album 1", "duration": 200},
            {"id": -901, "kind": "local", "title": "Song B", "artist": "Artist 1", "album": "Album 1", "duration": 180},
            {"id": -902, "kind": "local"},
            {"id": -903, "kind": "local", "title": "Dup Song", "artist": "Artist 2", "album": "Album 2", "duration": 210},
            {"id": -904, "kind": "local"},
            {"id": -905, "kind": "local", "title": "Dur Mismatch", "artist": "Artist 4", "album": "Album 4", "duration": 120},
            {"id": 888001, "kind": "tidal", "source": "TIDAL", "title": "Online Track", "artist": "Online Artist", "album": "Online Album", "duration": 190}
        ]);
        db.execute("INSERT INTO playlists (name, ids_json, updated_at) VALUES ('P1', '[-100,-901,-902,-903,-904,-905]', 100)", []).unwrap();
        db.execute("INSERT INTO playlist_meta (name, description, cover_url, items_json, updated_at) VALUES ('P1', 'desc1', 'https://cov/1.jpg', ?, 100)", [p1_items.to_string()]).unwrap();

        let p2_items = json!([
            {"id": -999, "kind": "local", "title": "Song B", "artist": "Artist 1", "album": "Album 1", "duration": 180}
        ]);
        db.execute("INSERT INTO playlists (name, ids_json, updated_at) VALUES ('P2', '[-999]', 90)", []).unwrap();
        db.execute("INSERT INTO playlist_meta (name, description, cover_url, items_json, updated_at) VALUES ('P2', 'desc2', '', ?, 90)", [p2_items.to_string()]).unwrap();
    }
    st.eng.store.sync_mirror_from_db();

    let call = |name: &str, args: Value| -> Value {
        let payload = json!({"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": name, "arguments": args}});
        let (code, body) = listening_room_server::mcp::handle_payload(&st.eng, &payload);
        assert_eq!(code, 200);
        body.unwrap()
    };

    // 1. Playlist health audit distinguishes storedCount vs resolvableCount vs missingCount + pagination
    let health = call("playlist_manage", json!({"action": "health"}))["result"]["structuredContent"].clone();
    assert_eq!(health["totalPlaylists"], 2);
    assert_eq!(health["brokenPlaylists"], 2);
    let p1 = health["playlists"].as_array().unwrap().iter().find(|p| p["name"] == "P1").unwrap();
    assert_eq!(p1["storedCount"], 7);
    assert_eq!(p1["resolvableCount"], 2); // -100 + online 888001
    assert_eq!(p1["missingCount"], 5);
    assert_eq!(p1["status"], "degraded");
    let p2 = health["playlists"].as_array().unwrap().iter().find(|p| p["name"] == "P2").unwrap();
    assert_eq!(p2["storedCount"], 1);
    assert_eq!(p2["resolvableCount"], 0);
    assert_eq!(p2["missingCount"], 1);
    assert_eq!(p2["status"], "broken");

    // Paginated detail on P1
    let det = call("playlist_manage", json!({"action": "detail", "name": "P1", "offset": 0, "limit": 1, "include_missing": true}))["result"]["structuredContent"].clone();
    assert_eq!(det["storedCount"], 7);
    assert_eq!(det["resolvableCount"], 2);
    assert_eq!(det["missingCount"], 5);
    assert_eq!(det["tracks"].as_array().unwrap().len(), 1);
    assert_eq!(det["hasMore"], true);
    assert_eq!(det["missingItems"].as_array().unwrap().len(), 5);

    // 2. Scoped broken link repair preview & apply (only P1, leaving P2 untouched)
    let prev = call("playlist_links", json!({"action": "preview", "name": "P1"}))["result"]["structuredContent"].clone();
    assert_eq!(prev["applied"], false);
    assert_eq!(prev["playlists"].as_array().unwrap().len(), 1);
    assert_eq!(prev["missing"], 5);
    assert_eq!(prev["recoverable"], 2); // -901 via snapshot -> -101, -902 via play_history -> -104
    assert_eq!(prev["ambiguous"], 1);   // -903 -> multiple_candidates (-102, -103)
    assert_eq!(prev["unmatched"], 2);   // -904 no_snapshot_or_history, -905 duration_mismatch
    let p1_items = prev["playlists"][0]["items"].as_array().unwrap();
    assert!(p1_items.iter().any(|it| it["fromId"] == -903 && it["reason"] == "multiple_candidates"));
    assert!(p1_items.iter().any(|it| it["fromId"] == -904 && it["reason"] == "no_snapshot_or_history"));
    assert!(p1_items.iter().any(|it| it["fromId"] == -905 && it["reason"] == "duration_mismatch"));

    // Apply without confirm must fail with JSON-RPC -32602
    let no_confirm = call("playlist_links", json!({"action": "apply", "name": "P1"}));
    assert_eq!(no_confirm["error"]["code"], -32602);

    // Apply with confirm=true on P1 only
    let applied = call("playlist_links", json!({"action": "apply", "name": "P1", "confirm": true}))["result"]["structuredContent"].clone();
    assert_eq!(applied["applied"], true);
    assert_eq!(applied["relinked"], 2);
    let repair_batch = applied["batchId"].as_str().unwrap().to_string();
    assert!(!repair_batch.is_empty());

    // Verify P1 now has 4 resolvable (2 repaired + 1 local + 1 online), 3 remaining broken, while P2 still has 1 broken!
    let det_after = call("playlist_manage", json!({"action": "detail", "name": "P1"}))["result"]["structuredContent"].clone();
    assert_eq!(det_after["resolvableCount"], 4);
    assert_eq!(det_after["missingCount"], 3);
    assert_eq!(det_after["storedCount"], 7);
    let p2_after = call("playlist_manage", json!({"action": "detail", "name": "P2"}))["result"]["structuredContent"].clone();
    assert_eq!(p2_after["missingCount"], 1);

    // Rollback the repair batch -> P1 returns to 2 resolvable, 5 missing!
    let rb_prev = call("backup_rollback", json!({"action": "rollback_preview", "batch_id": repair_batch}))["result"]["structuredContent"].clone();
    assert_eq!(rb_prev["preview"], true);
    assert_eq!(rb_prev["restored"], 1);
    let rb = call("backup_rollback", json!({"action": "rollback", "batch_id": repair_batch, "confirm": true}))["result"]["structuredContent"].clone();
    assert_eq!(rb["restored"], 1);
    let det_rb = call("playlist_manage", json!({"action": "detail", "name": "P1"}))["result"]["structuredContent"].clone();
    assert_eq!(det_rb["resolvableCount"], 2);
    assert_eq!(det_rb["missingCount"], 5);

    // 3. Playlist CRUD & batch ops: dedupe, order & online preservation, per-item results, rollback
    let created = call("playlist_manage", json!({
        "action": "create",
        "name": "MyMix",
        "description": "Initial",
        "cover_url": "https://cov/mix.jpg",
        "items": [
            {"id": -100},
            {"id": -100},
            {"id": 999001, "kind": "qobuz", "source": "Qobuz", "title": "QTrack", "artist": "QA", "album": "QAlb", "duration": 220},
            {"id": -777777}
        ]
    }))["result"]["structuredContent"].clone();
    let cr0 = &created["results"][0];
    assert_eq!(cr0["added"], 2);
    assert_eq!(cr0["skipped"], 1); // duplicate -100
    assert_eq!(cr0["failed"], 1);  // non-existent local -777777
    assert_eq!(cr0["results"].as_array().unwrap().len(), 4);

    // Rename & update meta preserves order & online track
    let upd = call("playlist_manage", json!({
        "action": "update_meta",
        "name": "MyMix",
        "new_name": "MyMixRenamed",
        "description": "Updated Desc",
        "cover_url": "https://cov/mix2.jpg"
    }))["result"]["structuredContent"].clone();
    assert_eq!(upd["results"][0]["ok"], true);
    let det_mix = call("playlist_manage", json!({"action": "detail", "name": "MyMixRenamed"}))["result"]["structuredContent"].clone();
    assert_eq!(det_mix["description"], "Updated Desc");
    assert_eq!(det_mix["coverUrl"], "https://cov/mix2.jpg");
    let mix_ids: Vec<i64> = det_mix["tracks"].as_array().unwrap().iter().map(|t| t["id"].as_i64().unwrap()).collect();
    assert_eq!(mix_ids, vec![-100, 999001]);

    // Multi-op batch with 1 failing item still reports per-op status clearly and rolls back cleanly
    let batch_res = call("playlist_manage", json!({
        "action": "batch",
        "operations": [
            {"action": "add_tracks", "name": "MyMixRenamed", "track_ids": [-101, -100]},
            {"action": "remove_tracks", "name": "NonExistent", "track_ids": [-100]},
            {"action": "remove_tracks", "name": "MyMixRenamed", "track_ids": [-100, -555]}
        ]
    }))["result"]["structuredContent"].clone();
    assert_eq!(batch_res["total"], 3);
    assert_eq!(batch_res["succeeded"], 2);
    assert_eq!(batch_res["failed"], 1);
    assert_eq!(batch_res["results"][1]["ok"], false);
    let mix_after_batch = call("playlist_manage", json!({"action": "detail", "name": "MyMixRenamed"}))["result"]["structuredContent"].clone();
    let mix_ids_after: Vec<i64> = mix_after_batch["tracks"].as_array().unwrap().iter().map(|t| t["id"].as_i64().unwrap()).collect();
    // Online track 999001 preserved in original order before newly added -101!
    assert_eq!(mix_ids_after, vec![999001, -101]);

    // Roll back batch -> back to [-100, 999001]
    let batch_bid = batch_res["batchId"].as_str().unwrap().to_string();
    call("backup_rollback", json!({"action": "rollback", "batch_id": batch_bid, "confirm": true}));
    let mix_restored = call("playlist_manage", json!({"action": "detail", "name": "MyMixRenamed"}))["result"]["structuredContent"].clone();
    let mix_ids_rb: Vec<i64> = mix_restored["tracks"].as_array().unwrap().iter().map(|t| t["id"].as_i64().unwrap()).collect();
    assert_eq!(mix_ids_rb, vec![-100, 999001]);
}

#[test]
fn mcp_genre_organization_no_guessing_and_rollback() {
    let tmp = TempDir::new("mcp-genre-ops");
    let st = make_state(&tmp);
    {
        let db = st.eng.store.db();
        db.execute("INSERT INTO sources (id, name, kind, config_json) VALUES ('s1', '测试源', 'local', '{}')", []).unwrap();
        for (id, meta) in [
            (-200i64, json!({"title": "T1", "artist": "A1", "album": "PostAlb", "genre": "Post-rock"})),
            (-201, json!({"title": "T2", "artist": "A1", "album": "PostAlb", "genre": "后摇"})),
            (-202, json!({"title": "T3", "artist": "A2", "album": "IndieAlb", "genre": "Alternatif et Indé"})),
            (-203, json!({"title": "T4", "artist": "A3", "album": "UnknownAlb", "genre": ""})),
            (-204, json!({"title": "T5", "artist": "A4", "album": "JazzAlb", "genre": "Jazz"})),
        ] {
            db.execute(
                "INSERT INTO source_tracks (id, source_id, rel_path, file_name, meta_json) VALUES (?, 's1', ?, ?, ?)",
                rusqlite::params![id, format!("{id}.flac"), format!("{id}.flac"), meta.to_string()],
            ).unwrap();
        }
    }
    st.eng.store.sync_mirror_from_db();

    let call = |name: &str, args: Value| -> Value {
        let payload = json!({"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": name, "arguments": args}});
        let (code, body) = listening_room_server::mcp::handle_payload(&st.eng, &payload);
        assert_eq!(code, 200);
        body.unwrap()["result"]["structuredContent"].clone()
    };

    // 1. List genres reports unknown count & raw variants
    let list = call("genre_manage", json!({"action": "list"}));
    assert_eq!(list["totalTracks"], 5);
    assert_eq!(list["unknownCount"], 1);
    let genres = list["genres"].as_array().unwrap();
    assert!(genres.iter().any(|g| g["genre"] == "后摇" && g["trackCount"] == 2));
    assert!(genres.iter().any(|g| g["genre"] == "未知" && g["isUnknown"] == true && g["trackCount"] == 1));

    // 2. Preview synonyms merges deterministic synonyms only, never guesses unknown
    let prev = call("genre_manage", json!({"action": "preview_synonyms"}));
    assert_eq!(prev["totalAffectedTracks"], 2); // -200 (Post-rock -> 后摇) & -202 (Alternatif et Indé -> 另类与独立)
    assert_eq!(prev["unknownPreservedCount"], 1);

    // Attempting to map empty/unknown via synonym merge is rejected
    let bad_prev = call("genre_manage", json!({"action": "preview_synonyms", "mappings": [{"from": "", "to": "流行"}]}));
    assert_eq!(bad_prev["rejectedMappings"].as_array().unwrap().len(), 1);
    assert_eq!(bad_prev["totalAffectedTracks"], 0);

    // Apply synonyms with confirm=true
    let app = call("genre_manage", json!({"action": "apply_synonyms", "confirm": true}));
    assert_eq!(app["totalUpdated"], 2);
    let syn_bid = app["batchId"].as_str().unwrap().to_string();
    // Unknown track -203 MUST remain empty/unknown!
    let t203 = st.eng.store.get_remote_track(-203).unwrap();
    assert_eq!(t203["genre"].as_str().unwrap_or(""), "");

    // 3. Preview & batch set genre on specific tracks & albums (including setting to "未知")
    let set_prev = call("genre_manage", json!({
        "action": "preview_set",
        "albums": [{"album": "JazzAlb", "genre": "爵士"}],
        "tracks": [{"id": -201, "genre": "未知"}, {"id": -9999, "genre": "摇滚"}]
    }));
    assert_eq!(set_prev["preview"], true);
    assert_eq!(set_prev["totalUpdated"], 2);
    assert!(set_prev["results"].as_array().unwrap().iter().any(|r| r["target"] == -9999 && r["status"] == "not_found"));

    let set_app = call("genre_manage", json!({
        "action": "set",
        "albums": [{"album": "JazzAlb", "genre": "爵士"}],
        "tracks": [{"id": -201, "genre": "未知"}],
        "confirm": true
    }));
    assert_eq!(set_app["totalUpdated"], 2);
    let set_bid = set_app["batchId"].as_str().unwrap().to_string();
    assert_eq!(st.eng.store.get_remote_track(-204).unwrap()["genre"], "爵士");
    assert_eq!(st.eng.store.get_remote_track(-201).unwrap()["genre"].as_str().unwrap_or(""), "");

    // 4. Rollback set batch, then rollback synonym batch -> exact original genres restored
    let rb1 = call("backup_rollback", json!({"action": "rollback", "batch_id": set_bid, "confirm": true}));
    assert_eq!(rb1["restored"], 2);
    assert_eq!(st.eng.store.get_remote_track(-204).unwrap()["genre"], "Jazz");
    assert_eq!(st.eng.store.get_remote_track(-201).unwrap()["genre"], "后摇");

    let rb2 = call("backup_rollback", json!({"action": "rollback", "batch_id": syn_bid, "confirm": true}));
    assert_eq!(rb2["restored"], 2);
    assert_eq!(st.eng.store.get_remote_track(-200).unwrap()["genre"], "Post-rock");
    assert_eq!(st.eng.store.get_remote_track(-202).unwrap()["genre"], "Alternatif et Indé");
}

#[test]
fn mcp_backup_export_and_credential_redaction() {
    let tmp = TempDir::new("mcp-backup-redact");
    let st = make_state(&tmp);

    // Plant credentials into kv_store + one non-sensitive preference + one playlist with broken + online items
    let mcp_tok = st.eng.mcp_token.lock().clone();
    st.eng.store.set_kv("ai_config", r#"{"provider":"openai","endpoint":"https://api.example.com/v1","model":"gpt","apiKey":"sk-super-secret-12345"}"#);
    st.eng.store.set_kv("tidal_session", r#"{"access_token":"tidal-secret-tok","refresh_token":"tidal-refresh-tok"}"#);
    st.eng.store.set_kv("netease_session", r#"{"cookie":"MUSIC_U=secretcookie999"}"#);
    st.eng.store.set_kv("central_relay_config", r#"{"token":"relay-secret-xyz","origin":"https://music.5ifly.art"}"#);
    st.eng.store.set_kv("streaming_proxy", r#"{"enabled":true,"url":"http://proxyuser:proxypass@127.0.0.1:7890"}"#);
    st.eng.store.set_kv("zh_display_mode", "bilingual");
    {
        let db = st.eng.store.db();
        let items = json!([
            {"id": -801, "kind": "local", "title": "Broken Song", "artist": "Art", "album": "Alb", "duration": 200},
            {"id": 777001, "kind": "netease", "source": "网易云", "title": "Netease Song", "artist": "NArt", "album": "NAlb", "duration": 180}
        ]);
        db.execute("INSERT INTO playlists (name, ids_json, updated_at) VALUES ('ArchivePL', '[-801]', 100)", []).unwrap();
        db.execute("INSERT INTO playlist_meta (name, description, cover_url, items_json, updated_at) VALUES ('ArchivePL', 'full backup desc', 'https://cov/arch.jpg', ?, 100)", [items.to_string()]).unwrap();
    }
    st.eng.store.sync_mirror_from_db();

    let call = |name: &str, args: Value| -> Value {
        let payload = json!({"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": name, "arguments": args}});
        let (code, body) = listening_room_server::mcp::handle_payload(&st.eng, &payload);
        assert_eq!(code, 200);
        body.unwrap()["result"]["structuredContent"].clone()
    };

    let secrets = [
        mcp_tok.as_str(),
        "sk-super-secret-12345",
        "tidal-secret-tok",
        "tidal-refresh-tok",
        "secretcookie999",
        "relay-secret-xyz",
        "proxypass",
    ];

    // 1. Export complete playlist preserves broken ref, online track, order, description, coverUrl
    let pl_exp = call("backup_rollback", json!({"action": "export_playlists", "name": "ArchivePL"}));
    assert_eq!(pl_exp["containsCredentials"], false);
    let exp_pl = &pl_exp["playlists"][0];
    assert_eq!(exp_pl["name"], "ArchivePL");
    assert_eq!(exp_pl["description"], "full backup desc");
    assert_eq!(exp_pl["coverUrl"], "https://cov/arch.jpg");
    assert_eq!(exp_pl["items"].as_array().unwrap().len(), 2);
    assert_eq!(exp_pl["items"][0]["id"], -801);
    assert_eq!(exp_pl["items"][1]["id"], 777001);

    // 2. Sanitized backup export, overview, and logs MUST NOT leak any secrets
    let bkp = call("backup_rollback", json!({"action": "export_backup"}));
    assert_eq!(bkp["sanitized"], true);
    assert_eq!(bkp["containsCredentials"], false);
    assert!(bkp["redactedKvCount"].as_u64().unwrap() >= 6);
    assert!(bkp["kv"].as_array().unwrap().iter().any(|k| k["key"] == "zh_display_mode"));
    let ov = call("server_admin", json!({"action": "overview"}));
    let logs = call("server_admin", json!({"action": "logs"}));

    for (label, val) in [("backup", &bkp), ("overview", &ov), ("logs", &logs), ("playlists", &pl_exp)] {
        let raw = serde_json::to_string(val).unwrap();
        for s in secrets {
            assert!(!raw.contains(s), "SECRET LEAKED in {label}: found {s}");
        }
    }

    // 3. Delete playlist then restore from exported playlist backup -> exact contents restored
    call("playlist_manage", json!({"action": "delete", "name": "ArchivePL", "confirm": true}));
    let rprev = call("backup_rollback", json!({"action": "restore_playlists_preview", "backup_playlists": pl_exp["playlists"]}));
    assert_eq!(rprev["preview"], true);
    let rest = call("backup_rollback", json!({"action": "restore_playlists", "backup_playlists": pl_exp["playlists"], "confirm": true}));
    assert!(rest["batchId"].as_str().is_some());
    let pl_exp2 = call("backup_rollback", json!({"action": "export_playlists", "name": "ArchivePL"}));
    assert_eq!(pl_exp2["playlists"][0]["description"], "full backup desc");
    assert_eq!(pl_exp2["playlists"][0]["coverUrl"], "https://cov/arch.jpg");
    assert_eq!(pl_exp2["playlists"][0]["items"], exp_pl["items"]);
}

#[test]
fn mcp_p1_readonly_token_delete_auth_and_unified_metadata_rollback() {
    let tmp = TempDir::new("mcp-p1-rbac-rb");
    let st = make_state(&tmp);
    {
        let db = st.eng.store.db();
        db.execute("INSERT INTO sources (id, name, kind, library_type, config_json) VALUES ('s1', '标准源', 'local', 'standard', '{}')", []).unwrap();
        db.execute("INSERT INTO sources (id, name, kind, library_type, config_json) VALUES ('c1', '古典源', 'local', 'classical', '{\"path\":\"/music/music/Classical\"}')", []).unwrap();
        db.execute(
            "INSERT INTO source_tracks (id, source_id, rel_path, file_name, meta_json) VALUES (-300, 's1', 'a.flac', 'a.flac', ?)",
            [json!({"title": "OrigTitle", "artist": "Jay Chou", "album": "Fantasy", "genre": "Pop", "country": "TW"}).to_string()],
        ).unwrap();
        db.execute(
            "INSERT INTO source_tracks (id, source_id, rel_path, file_name, meta_json) VALUES (-301, 'c1', 'b.flac', 'b.flac', ?)",
            [json!({"title": "Mov 1", "artist": "Karajan", "album": "Beethoven 9", "composer": "Various Composers", "work": "Sym 9"}).to_string()],
        ).unwrap();
    }
    st.eng.store.sync_mirror_from_db();

    let admin_tok = st.eng.mcp_token.lock().clone();
    let ro_tok = st.eng.mcp_readonly_token.lock().clone();
    assert!(ro_tok.starts_with("ro_"));
    assert_ne!(admin_tok, ro_tok);

    // 1. DELETE /mcp requires valid MCP token
    let del_unauth = route(&st, req(Method::DELETE, "/mcp", &[], &[], b"", "127.0.0.1"));
    assert_eq!(del_unauth.status, 401);
    let del_auth = route(&st, req(Method::DELETE, "/mcp", &[], &[("authorization", &format!("Bearer {ro_tok}"))], b"", "127.0.0.1"));
    assert_eq!(del_auth.status, 200);

    // 2. GET /mcp reports access level and excludes pure-write tools for readonly token
    let (gc, gbody) = reply_json(route(&st, req(Method::GET, "/mcp", &[], &[("authorization", &format!("Bearer {ro_tok}"))], b"", "127.0.0.1")));
    assert_eq!(gc, 200);
    assert_eq!(gbody["access"], "readonly");
    let ro_names: Vec<&str> = gbody["tools"].as_array().unwrap().iter().filter_map(Value::as_str).collect();
    assert!(!ro_names.contains(&"player_control"));
    assert!(ro_names.contains(&"playlist_manage"));

    // 3. POST /mcp with readonly token allows read/preview/export, rejects writes with -32003
    let post_mcp = |tok: &str, payload: Value| -> Value {
        let raw = serde_json::to_vec(&payload).unwrap();
        let (c, v) = reply_json(route(&st, req(Method::POST, "/mcp", &[], &[("authorization", &format!("Bearer {tok}"))], &raw, "127.0.0.1")));
        assert_eq!(c, 200);
        v
    };
    let ro_ok = post_mcp(&ro_tok, json!({"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": "genre_manage", "arguments": {"action": "list"}}}));
    assert!(ro_ok["result"]["structuredContent"]["ok"].as_bool().unwrap());
    let ro_prev_ok = post_mcp(&ro_tok, json!({"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": "playlist_manage", "arguments": {"action": "create", "name": "TestPL", "preview": true}}}));
    assert!(ro_prev_ok["result"]["structuredContent"]["ok"].as_bool().unwrap());
    let ro_bkp = post_mcp(&ro_tok, json!({"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {"name": "backup_rollback", "arguments": {"action": "export_backup"}}}));
    // Ensure readonly token itself is never leaked in backup or overview
    let bkp_str = serde_json::to_string(&ro_bkp).unwrap();
    assert!(!bkp_str.contains(&ro_tok));
    assert!(!bkp_str.contains(&admin_tok));

    for forbidden in [
        json!({"name": "playlist_manage", "arguments": {"action": "create", "name": "BlockedPL"}}),
        json!({"name": "genre_manage", "arguments": {"action": "apply_synonyms", "confirm": true}}),
        json!({"name": "library_tracks", "arguments": {"action": "edit", "track_id": -300, "title": "Hacked"}}),
        json!({"name": "player_control", "arguments": {"action": "toggle"}}),
        json!({"name": "users_manage", "arguments": {"action": "create", "username": "x", "password": "y"}}),
    ] {
        let rep = post_mcp(&ro_tok, json!({"jsonrpc": "2.0", "id": 9, "method": "tools/call", "params": forbidden}));
        assert_eq!(rep["error"]["code"], -32003, "expected -32003 for {rep}");
    }

    // 4. Unified metadata rollback for library_tracks(edit), artist_merge, classical_manage(batch_edit)
    let edit_res = post_mcp(&admin_tok, json!({
        "jsonrpc": "2.0", "id": 10, "method": "tools/call",
        "params": {"name": "library_tracks", "arguments": {"action": "edit", "track_id": -300, "title": "NewTitle", "genre": "华语流行"}}
    }))["result"]["structuredContent"].clone();
    let edit_bid = edit_res["batchId"].as_str().unwrap().to_string();
    assert_eq!(st.eng.store.get_remote_track(-300).unwrap()["title"], "NewTitle");

    let merge_res = post_mcp(&admin_tok, json!({
        "jsonrpc": "2.0", "id": 11, "method": "tools/call",
        "params": {"name": "library_governance", "arguments": {"action": "artist_merge", "canonical_name": "周杰伦", "aliases": ["Jay Chou"]}}
    }))["result"]["structuredContent"].clone();
    let merge_bid = merge_res["batchId"].as_str().unwrap().to_string();
    assert_eq!(st.eng.store.artist_merge_map().get("jay chou").map(String::as_str), Some("周杰伦"));

    let cls_res = post_mcp(&admin_tok, json!({
        "jsonrpc": "2.0", "id": 12, "method": "tools/call",
        "params": {"name": "classical_manage", "arguments": {
            "action": "batch_edit",
            "items": [{"id": -301, "sourceId": "c1", "fields": {"composer": "Beethoven"}, "expected": {"composer": "Various Composers"}}]
        }}
    }))["result"]["structuredContent"].clone();
    let cls_bid = cls_res["batchId"].as_str().unwrap().to_string();
    assert_eq!(st.eng.store.get_remote_track(-301).unwrap()["composer"], "Beethoven");

    // 5. Admin API lists, inspects, previews & rolls back all 3 batches
    let batches = st.eng.handle_admin_action(&json!({"action": "mcp-batches-list", "status": "applied"}), "admin").unwrap();
    assert!(batches["total"].as_u64().unwrap() >= 3);
    let det = st.eng.handle_admin_action(&json!({"action": "mcp-batch-detail", "batchId": edit_bid}), "admin").unwrap();
    assert_eq!(det["rollbackType"], "track_fields");

    for bid in [&edit_bid, &merge_bid, &cls_bid] {
        let prev = st.eng.handle_admin_action(&json!({"action": "mcp-batch-rollback", "batchId": bid, "preview": true}), "admin").unwrap();
        assert_eq!(prev["restored"], 1);
        let done = st.eng.handle_admin_action(&json!({"action": "mcp-batch-rollback", "batchId": bid, "preview": false}), "admin").unwrap();
        assert_eq!(done["restored"], 1);
    }
    assert_eq!(st.eng.store.get_remote_track(-300).unwrap()["title"], "OrigTitle");
    assert_eq!(st.eng.store.get_remote_track(-300).unwrap()["genre"], "Pop");
    assert!(!st.eng.store.artist_merge_map().contains_key("jay chou"));
    assert_eq!(st.eng.store.get_remote_track(-301).unwrap()["composer"], "Various Composers");
}

#[test]
fn mcp_classical_hall_focus_suggest_apply_and_rollback() {
    let tmp = TempDir::new("mcp-classical-opt");
    let st = make_state(&tmp);
    {
        let db = st.eng.store.db();
        // Use a WebDAV classical source to verify universal classical-governance-apply works beyond the 3 hardcoded local paths
        db.execute(
            "INSERT INTO sources (id, name, kind, library_type, config_json) VALUES ('cls_webdav', '115 古典馆', 'webdav', 'classical', '{}')",
            [],
        ).unwrap();
        for (id, rel, meta) in [
            (
                -400i64,
                "Beethoven/Sym5_Karajan/01.flac",
                json!({"title": "Symphony No. 5 in C minor, Op. 67: I. Allegro con brio", "artist": "Herbert von Karajan", "album": "Beethoven: Symphonies 5 & 7", "composer": "Beethoven", "work": "Symphony No. 5 in C minor, Op. 67", "conductor": "Herbert von Karajan", "duration": 440, "sampleRate": 96000, "bitDepth": 24, "classical": 1}),
            ),
            (
                -401,
                "Beethoven/Sym5_Kleiber/01.flac",
                json!({"title": "Symphony No. 5 in C minor, Op. 67: I. Allegro con brio", "artist": "Carlos Kleiber", "album": "Beethoven: Symphony No. 5 (Kleiber)", "composer": "Beethoven", "work": "Symphony No. 5 in C minor, Op. 67", "conductor": "Carlos Kleiber", "duration": 430, "sampleRate": 44100, "bitDepth": 16, "classical": 1}),
            ),
            (
                -402,
                "Haydn/Sonatas/01.flac",
                json!({"title": "Piano Sonata in E-flat major, Hob. XVI:52: I. Allegro", "artist": "Alfred Brendel", "album": "Haydn Piano Sonatas", "composer": "", "work": "", "duration": 380, "classical": 1}),
            ),
            (
                -403,
                "Gala/01.flac",
                json!({"title": "Mozart & Beethoven Gala Overture", "artist": "Various Artists", "album": "Mozart & Beethoven Favorites", "composer": "Various Composers", "work": "Gala", "duration": 300, "classical": 1}),
            ),
        ] {
            db.execute(
                "INSERT INTO source_tracks (id, source_id, rel_path, file_name, meta_json) VALUES (?, 'cls_webdav', ?, ?, ?)",
                rusqlite::params![id, rel, format!("{id}.flac"), meta.to_string()],
            ).unwrap();
        }
    }
    st.eng.store.sync_mirror_from_db();

    let admin_tok = st.eng.mcp_token.lock().clone();
    let ro_tok = st.eng.mcp_readonly_token.lock().clone();
    let post_mcp = |tok: &str, name: &str, args: Value| -> Value {
        let raw = serde_json::to_vec(&json!({"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": name, "arguments": args}})).unwrap();
        let (c, v) = reply_json(route(&st, req(Method::POST, "/mcp", &[], &[("authorization", &format!("Bearer {tok}"))], &raw, "127.0.0.1")));
        assert_eq!(c, 200);
        v
    };

    // 1. Focus browse with multi_only + set_preferred (and ReadOnly restriction)
    let multi = post_mcp(&ro_tok, "classical_hall_browse", json!({"tab": "works", "multi_only": true}))["result"]["structuredContent"].clone();
    let works = multi["works"].as_array().unwrap();
    assert_eq!(works.len(), 1);
    assert_eq!(works[0]["versionCount"], 2);
    let wk = works[0]["key"].as_str().unwrap().to_string();

    let wdet = post_mcp(&ro_tok, "classical_hall_browse", json!({"work_key": wk}))["result"]["structuredContent"].clone();
    assert_eq!(wdet["performances"].as_array().unwrap().len(), 2);
    let second_rk = wdet["performances"][1]["recordingKey"].as_str().unwrap().to_string();

    // ReadOnly token cannot set_preferred
    let ro_pref = post_mcp(&ro_tok, "classical_hall_browse", json!({"action": "set_preferred", "work_key": wk, "recording_key": second_rk}));
    assert_eq!(ro_pref["error"]["code"], -32003);

    // Admin token sets preferred -> becomes first performance!
    let pref_ok = post_mcp(&admin_tok, "classical_hall_browse", json!({"action": "set_preferred", "work_key": wk, "recording_key": second_rk}))["result"]["structuredContent"].clone();
    assert_eq!(pref_ok["ok"], true);
    let wdet2 = post_mcp(&ro_tok, "classical_hall_browse", json!({"work_key": wk}))["result"]["structuredContent"].clone();
    assert_eq!(wdet2["performances"][0]["recordingKey"], second_rk);
    assert_eq!(wdet2["performances"][0]["preferred"], true);

    // 2. Deterministic classical suggestions: resolves Haydn (-402) with Hob. XVI:52, refuses to guess multi-composer (-403)
    let sug = post_mcp(&ro_tok, "classical_manage", json!({"action": "suggest_fixes"}))["result"]["structuredContent"].clone();
    assert_eq!(sug["ok"], true);
    assert!(sug["ambiguousCount"].as_u64().unwrap() >= 1);
    let props = sug["proposals"].as_array().unwrap();
    let haydn = props.iter().find(|p| p["id"] == -402).expect("Haydn proposal");
    assert!(haydn["fields"]["composer"].as_str().unwrap().contains("海顿") || haydn["fields"]["composer"].as_str().unwrap().to_lowercase().contains("haydn"));
    assert!(haydn["fields"]["work"].as_str().unwrap().contains("Hob. XVI:52"));
    assert!(!props.iter().any(|p| p["id"] == -403 && p["fields"]["composer"].is_string()));

    // 3. Apply edits on WebDAV classical source requires confirm=true, succeeds & records batchId -> rollback restores!
    let item = json!({
        "id": haydn["id"],
        "sourceId": haydn["sourceId"],
        "fields": haydn["fields"],
        "expected": haydn["expected"],
    });
    let no_conf = post_mcp(&admin_tok, "classical_manage", json!({"action": "apply_edits", "items": [item.clone()]}));
    assert_eq!(no_conf["error"]["code"], -32602);

    let applied = post_mcp(&admin_tok, "classical_manage", json!({"action": "apply_edits", "items": [item], "confirm": true}))["result"]["structuredContent"].clone();
    assert_eq!(applied["ok"], true);
    assert_eq!(applied["updated"], 1);
    let bid = applied["batchId"].as_str().unwrap().to_string();
    assert!(st.eng.store.get_remote_track(-402).unwrap()["work"].as_str().unwrap().contains("Hob. XVI:52"));

    // Rollback restores -402 composer & work to empty!
    let rb = post_mcp(&admin_tok, "backup_rollback", json!({"action": "rollback", "batch_id": bid, "confirm": true}))["result"]["structuredContent"].clone();
    assert_eq!(rb["restored"], 1);
    assert_eq!(st.eng.store.get_remote_track(-402).unwrap()["composer"].as_str().unwrap_or(""), "");
    assert_eq!(st.eng.store.get_remote_track(-402).unwrap()["work"].as_str().unwrap_or(""), "");
}

#[test]
fn classical_guide_manage_preview_apply_conflicts_and_rollback() {
    let tmp = TempDir::new("mcp-classical-guide");
    let st = make_state(&tmp);
    let admin_tok = st.eng.mcp_token.lock().clone();
    let ro_tok = st.eng.mcp_readonly_token.lock().clone();

    // Seed a classical track to prove guide edits NEVER touch library track metadata
    {
        let db = st.eng.store.db();
        db.execute(
            "INSERT INTO sources (id, name, kind, library_type, enabled, config_json) VALUES ('cls1', '古典库', 'local', 'classical', 1, '{}')",
            [],
        ).unwrap();
        let meta = json!({
            "title": "I. Allegro",
            "artist": "Vivaldi",
            "album": "The Four Seasons",
            "composer": "Vivaldi",
            "work": "RV 269",
            "part": "I. Allegro",
            "classical": true
        });
        db.execute(
            "INSERT INTO source_tracks (id, source_id, rel_path, file_name, meta_json) VALUES (-501, 'cls1', 'v/1.flac', '1.flac', ?)",
            [meta.to_string()],
        ).unwrap();
    }
    st.eng.store.sync_mirror_from_db();

    let post_mcp = |tok: &str, tool: &str, args: Value| -> Value {
        let payload = json!({"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": tool, "arguments": args}});
        let body = serde_json::to_vec(&payload).unwrap();
        let auth = format!("Bearer {tok}");
        let (code, v) = reply_json(route(&st, req(Method::POST, "/mcp", &[], &[("authorization", &auth), ("content-type", "application/json")], &body, "127.0.0.1")));
        assert_eq!(code, 200);
        v
    };

    // Load all 146 introductions from guide.json
    let guide_raw: Value = serde_json::from_str(include_str!("../../android/app/src/main/assets/classical/guide.json")).unwrap();
    let mut all_146: Vec<Value> = Vec::new();
    for c in guide_raw["composers"].as_array().unwrap() {
        let ck = c["key"].as_str().unwrap();
        for w in c["works"].as_array().unwrap() {
            all_146.push(json!({
                "composerKey": ck,
                "code": w["code"].as_str().unwrap(),
                "introduction": w["introduction"].as_str().unwrap(),
            }));
        }
    }
    assert_eq!(all_146.len(), 146);

    // 1. Read-only token can list, get, preview; denied on apply
    let list = post_mcp(&ro_tok, "classical_guide_manage", json!({"action": "list", "composer_key": "vivaldi", "limit": 20}))["result"]["structuredContent"].clone();
    assert_eq!(list["ok"], true);
    assert_eq!(list["catalogCount"], 146);
    assert_eq!(list["persistedCount"], 0);
    assert_eq!(list["guideRevision"], 0);

    let prev146 = post_mcp(&ro_tok, "classical_guide_manage", json!({"action": "preview", "items": all_146.clone()}))["result"]["structuredContent"].clone();
    assert_eq!(prev146["canApply"], true);
    assert_eq!(prev146["counts"]["added"], 146);
    assert_eq!(prev146["counts"]["updated"], 0);
    assert_eq!(prev146["counts"]["duplicate"], 0);
    assert_eq!(prev146["counts"]["unmatched"], 0);

    let ro_apply = post_mcp(&ro_tok, "classical_guide_manage", json!({"action": "apply", "items": all_146.clone(), "confirm": true}));
    assert_eq!(ro_apply["error"]["code"], -32003);

    // Apply requires confirm=true
    let no_conf = post_mcp(&admin_tok, "classical_guide_manage", json!({"action": "apply", "items": all_146.clone()}));
    assert_eq!(no_conf["error"]["code"], -32602);

    // 2. Batch apply all 146 introductions -> persisted & returns batchId
    let app146 = post_mcp(&admin_tok, "classical_guide_manage", json!({
        "action": "apply",
        "items": all_146.clone(),
        "expected_revision": 0,
        "operator": "editor-test",
        "confirm": true
    }))["result"]["structuredContent"].clone();
    assert_eq!(app146["ok"], true);
    assert_eq!(app146["applied"], true);
    assert_eq!(app146["added"], 146);
    assert_eq!(app146["updated"], 0);
    assert_eq!(app146["guideRevision"], 1);
    let batch1 = app146["batchId"].as_str().unwrap().to_string();

    // Re-previewing identical 146 items reports all unchanged
    let prev_same = post_mcp(&ro_tok, "classical_guide_manage", json!({"action": "preview", "items": all_146.clone()}))["result"]["structuredContent"].clone();
    assert_eq!(prev_same["counts"]["unchanged"], 146);
    assert_eq!(prev_same["canApply"], false);

    // 3. Single-item edit preserves original note & immediately reflects in HTTP GET + control API
    let orig_item = post_mcp(&ro_tok, "classical_guide_manage", json!({"action": "get", "composer_key": "vivaldi", "code": "RV 269"}))["result"]["structuredContent"]["item"].clone();
    let orig_note = orig_item["note"].as_str().unwrap().to_string();
    let orig_intro = orig_item["introduction"].as_str().unwrap().to_string();
    assert!(!orig_note.is_empty());

    let new_intro = "新版《四季·春》作品介绍：以独奏小提琴模拟鸟鸣、溪流与雷阵雨，展现巴洛克标题音乐的鲜明画面感。";
    let app_single = post_mcp(&admin_tok, "classical_guide_manage", json!({
        "action": "apply",
        "composer_key": "vivaldi",
        "code": "RV 269",
        "introduction": new_intro,
        "expected_revision": 1,
        "expected_item_revision": 1,
        "confirm": true
    }))["result"]["structuredContent"].clone();
    assert_eq!(app_single["ok"], true);
    assert_eq!(app_single["updated"], 1);
    assert_eq!(app_single["guideRevision"], 2);
    let batch2 = app_single["batchId"].as_str().unwrap().to_string();

    // Verify note preserved
    let after_item = post_mcp(&ro_tok, "classical_guide_manage", json!({"action": "get", "composer_key": "vivaldi", "code": "RV 269"}))["result"]["structuredContent"]["item"].clone();
    assert_eq!(after_item["introduction"], new_intro);
    assert_eq!(after_item["note"], orig_note);
    assert_eq!(after_item["revision"], 2);

    // Verify public client endpoint returns fresh introduction with Cache-Control: no-store
    let setup = serde_json::to_vec(&json!({"username": "admin", "password": "test-password-123", "name": "GuideTest"})).unwrap();
    let (_, setup_body) = reply_json(route(&st, req(Method::POST, "/account/setup", &[], &[], &setup, "127.0.0.1")));
    let auth_hdr = format!("Bearer {}", setup_body["key"].as_str().unwrap());

    let api_rep = route(&st, req(Method::GET, "/api/classical/guide-introductions", &[], &[("authorization", &auth_hdr)], &[], "127.0.0.1"));
    let cc = hdr(&api_rep, "cache-control").to_string();
    assert!(cc.contains("no-store"), "expected no-store cache-control, got {cc}");
    let (api_code, api_json) = reply_json(api_rep);
    assert_eq!(api_code, 200);
    assert_eq!(api_json["guideRevision"], 2);
    assert_eq!(api_json["introductions"]["vivaldi::RV 269"], new_intro);

    // Verify /api/control library action classical-guide-introductions also returns fresh data
    let ctl_body = serde_json::to_vec(&json!({"op": "library", "action": "classical-guide-introductions"})).unwrap();
    let (ctl_code, ctl_json) = reply_json(route(&st, req(Method::POST, "/api/control", &[], &[("authorization", &auth_hdr), ("content-type", "application/json")], &ctl_body, "127.0.0.1")));
    assert_eq!(ctl_code, 200);
    assert_eq!(ctl_json["guideRevision"], 2);
    assert_eq!(ctl_json["introductions"]["vivaldi::RV 269"], new_intro);

    // 4. Reject invalid key, duplicate key, stale global revision, stale item revision atomically (zero partial writes!)
    let bad_unknown = post_mcp(&admin_tok, "classical_guide_manage", json!({
        "action": "apply",
        "items": [
            {"composerKey": "vivaldi", "code": "RV 315", "introduction": "不应落盘的同批合法项"},
            {"composerKey": "nonexistent", "code": "XX 999", "introduction": "无效作品"}
        ],
        "confirm": true
    }));
    assert_eq!(bad_unknown["result"]["isError"], true);
    // RV 315 MUST remain unchanged (atomic rollback of whole batch)
    let rv315 = post_mcp(&ro_tok, "classical_guide_manage", json!({"action": "get", "composer_key": "vivaldi", "code": "RV 315"}))["result"]["structuredContent"]["item"].clone();
    assert_ne!(rv315["introduction"], "不应落盘的同批合法项");

    let bad_dup = post_mcp(&admin_tok, "classical_guide_manage", json!({
        "action": "apply",
        "items": [
            {"composerKey": "vivaldi", "code": "RV 269", "introduction": "重复1"},
            {"composerKey": "vivaldi", "code": "RV 269", "introduction": "重复2"}
        ],
        "confirm": true
    }));
    assert_eq!(bad_dup["result"]["isError"], true);

    let bad_stale_global = post_mcp(&admin_tok, "classical_guide_manage", json!({
        "action": "apply",
        "composer_key": "vivaldi",
        "code": "RV 269",
        "introduction": "过期全局版本",
        "expected_revision": 1,
        "confirm": true
    }));
    assert_eq!(bad_stale_global["result"]["isError"], true);

    let bad_stale_item = post_mcp(&admin_tok, "classical_guide_manage", json!({
        "action": "apply",
        "items": [{"composerKey": "vivaldi", "code": "RV 269", "introduction": "过期单条版本", "expectedRevision": 1}],
        "confirm": true
    }));
    assert_eq!(bad_stale_item["result"]["isError"], true);

    // Track metadata in source_tracks is 100% untouched!
    let track = st.eng.store.get_remote_track(-501).unwrap();
    assert_eq!(track["title"], "I. Allegro");
    assert_eq!(track["work"], "RV 269");
    assert_eq!(track["part"], "I. Allegro");
    assert_eq!(track["composer"], "Vivaldi");

    // 5. Audit batch detail & rollback (omitting batch_id rolls back latest batch2, then explicit batch1)
    let detail = post_mcp(&ro_tok, "backup_rollback", json!({"action": "batch_detail", "batch_id": batch2}))["result"]["structuredContent"].clone();
    assert_eq!(detail["kind"], "classical_guide_introductions");
    assert_eq!(detail["manifest"]["changes"][0]["before"], orig_intro);
    assert_eq!(detail["manifest"]["changes"][0]["after"], new_intro);

    let rb_latest = post_mcp(&admin_tok, "classical_guide_manage", json!({"action": "rollback", "confirm": true}))["result"]["structuredContent"].clone();
    assert_eq!(rb_latest["batchId"], batch2);
    assert_eq!(rb_latest["restored"], 1);

    let after_rb = post_mcp(&ro_tok, "classical_guide_manage", json!({"action": "get", "composer_key": "vivaldi", "code": "RV 269"}))["result"]["structuredContent"]["item"].clone();
    assert_eq!(after_rb["introduction"], orig_intro);
    assert_eq!(after_rb["note"], orig_note);

    // Rollback initial 146-item import batch by explicit batch_id -> persistedCount back to 0
    let rb_init = post_mcp(&admin_tok, "classical_guide_manage", json!({"action": "rollback", "batch_id": batch1, "confirm": true}))["result"]["structuredContent"].clone();
    assert_eq!(rb_init["restored"], 146);
    let list_after = post_mcp(&ro_tok, "classical_guide_manage", json!({"action": "list", "limit": 5}))["result"]["structuredContent"].clone();
    assert_eq!(list_after["persistedCount"], 0);
}

#[test]
fn sqlite_expression_indexes_used_by_planner_and_accelerate_queries() {
    let tmp = TempDir::new("sqlite-expr-idx");
    let st = make_state(&tmp);

    // Populate 600 tracks across 2 sources so SQLite query planner chooses indexes cleanly
    {
        let mut db = st.eng.store.db();
        let tx = db.transaction().unwrap();
        tx.execute("INSERT INTO sources (id, name, kind, library_type, enabled, config_json) VALUES ('std1', '标准库', 'local', 'standard', 1, '{}')", []).unwrap();
        tx.execute("INSERT INTO sources (id, name, kind, library_type, enabled, config_json) VALUES ('cls1', '古典库', 'local', 'classical', 1, '{}')", []).unwrap();
        for i in 1..=600i64 {
            let sid = if i <= 500 { "std1" } else { "cls1" };
            let genre = match i % 20 {
                0 => "Jazz",
                1 => "Post-rock",
                2 => "",
                _ => "Pop",
            };
            let album = format!("Album {}", i % 100);
            let lrc = if i % 15 == 0 { "" } else { "x.lrc" };
            let meta = json!({
                "title": format!("Track {i}"),
                "artist": format!("Artist {}", i % 50),
                "album": album,
                "genre": genre,
                "composer": if sid == "cls1" { "Bach" } else { "" },
                "audioFormat": "FLAC",
            });
            tx.execute(
                "INSERT INTO source_tracks (id, source_id, rel_path, file_name, lrc_rel_path, ord, meta_json) VALUES (?, ?, ?, ?, ?, ?, ?)",
                rusqlite::params![-i, sid, format!("{i}.flac"), format!("{i}.flac"), lrc, i, meta.to_string()],
            ).unwrap();
        }
        tx.commit().unwrap();
        let _ = db.execute_batch("ANALYZE;");
    }

    let plan = |sql: &str| -> String {
        let db = st.eng.store.read_db();
        let mut stmt = db.prepare(&format!("EXPLAIN QUERY PLAN {sql}")).unwrap();
        let lines: Vec<String> = stmt
            .query_map([], |r| r.get::<_, String>(3))
            .unwrap()
            .flatten()
            .collect();
        lines.join(" | ")
    };

    let p_genre = plan("SELECT id FROM source_tracks WHERE lower(trim(COALESCE(CAST(json_extract(meta_json, '$.genre') AS TEXT), ''))) = 'jazz'");
    assert!(p_genre.contains("idx_st_meta_genre"), "expected idx_st_meta_genre, got: {p_genre}");

    let p_album = plan("SELECT id FROM source_tracks WHERE lower(trim(COALESCE(CAST(json_extract(meta_json, '$.album') AS TEXT), ''))) = 'album 7'");
    assert!(p_album.contains("idx_st_meta_album"), "expected idx_st_meta_album, got: {p_album}");

    let p_lrc = plan("SELECT id FROM source_tracks WHERE lrc_rel_path = ''");
    assert!(p_lrc.contains("idx_st_missing_lrc"), "expected idx_st_missing_lrc, got: {p_lrc}");

    // Verify accelerated MCP genre_list + genre_batch_set + admin library-tracks results
    let gl = st.eng.store.genre_list("", "", "", 0, 50);
    assert_eq!(gl["totalTracks"], 600);
    assert_eq!(gl["unknownCount"], 30);

    let gl_cls = st.eng.store.genre_list("", "", "classical", 0, 50);
    assert_eq!(gl_cls["totalTracks"], 100);

    let set_prev = st.eng.store.genre_batch_set(&json!({"albums": [{"album": "Album 7", "genre": "爵士"}]}), true, "test").unwrap();
    assert_eq!(set_prev["totalUpdated"], 6);

    let setup = serde_json::to_vec(&json!({"username": "admin", "password": "test-password-123", "name": "IdxTest"})).unwrap();
    let (_, setup_body) = reply_json(route(&st, req(Method::POST, "/account/setup", &[], &[], &setup, "127.0.0.1")));
    let auth = format!("Bearer {}", setup_body["key"].as_str().unwrap());
    let body = serde_json::to_vec(&json!({"action": "library-tracks", "genre": "Jazz", "missingLyrics": true, "limit": 50})).unwrap();
    let (code, res) = reply_json(route(&st, req(Method::POST, "/admin/api/action", &[], &[("authorization", &auth), ("content-type", "application/json")], &body, "127.0.0.1")));
    assert_eq!(code, 200);
    // i in 1..=600 where i % 20 == 0 AND i % 15 == 0 -> i % 60 == 0 -> 10 tracks
    assert_eq!(res["total"], 10);
}

#[test]
fn classical_roon_extras_notes_booklets_and_related_roaming() {
    let tmp = TempDir::new("classical-roon-extras");
    let st = make_state(&tmp);

    // Build a real local classical source folder with a CD1 subfolder and PDF booklets + an outside-root secret PDF
    let cls_root = tmp.0.join("classical_root");
    let cd_dir = cls_root.join("Beethoven/Sym5_Karajan/CD1");
    std::fs::create_dir_all(&cd_dir).unwrap();
    std::fs::write(cd_dir.join("01.flac"), b"fLaC").unwrap();
    std::fs::write(cd_dir.join("Disc Booklet.pdf"), b"%PDF-1.4\n%disc-booklet\n").unwrap();
    std::fs::write(cls_root.join("Beethoven/Sym5_Karajan/Box Booklet.pdf"), b"%PDF-1.4\n%box-booklet\n").unwrap();
    std::fs::write(tmp.0.join("secret.pdf"), b"%PDF-1.4\n%outside\n").unwrap();

    let cfg = json!({"path": cls_root.to_string_lossy().to_string()}).to_string();
    {
        let db = st.eng.store.db();
        db.execute(
            "INSERT INTO sources (id, name, kind, library_type, enabled, config_json) VALUES ('cls_local', '本地古典', 'local', 'classical', 1, ?)",
            [&cfg],
        ).unwrap();
        for (id, rel, meta) in [
            (-701i64, "Beethoven/Sym5_Karajan/CD1/01.flac", json!({
                "title": "Symphony No. 5 in C minor, Op. 67: I. Allegro con brio",
                "artist": "Herbert von Karajan",
                "conductor": "Herbert von Karajan",
                "album": "Beethoven: Symphonies 5 & 7",
                "composer": "Beethoven",
                "work": "Symphony No. 5 in C minor, Op. 67",
                "duration": 440, "sampleRate": 96000, "bitDepth": 24, "classical": 1
            })),
            (-702, "Beethoven/Sym5_Karajan/CD1/02.flac", json!({
                "title": "Symphony No. 7 in A major, Op. 92: I. Poco sostenuto",
                "artist": "Herbert von Karajan",
                "conductor": "Herbert von Karajan",
                "album": "Beethoven: Symphonies 5 & 7",
                "composer": "Beethoven",
                "work": "Symphony No. 7 in A major, Op. 92",
                "duration": 720, "sampleRate": 96000, "bitDepth": 24, "classical": 1
            })),
            (-703, "Mozart/Sym41/01.flac", json!({
                "title": "Symphony No. 41 in C major, K. 551: I. Allegro vivace",
                "artist": "Herbert von Karajan",
                "conductor": "Herbert von Karajan",
                "album": "Mozart: Late Symphonies",
                "composer": "Mozart",
                "work": "Symphony No. 41 in C major, K. 551",
                "duration": 480, "sampleRate": 96000, "bitDepth": 24, "classical": 1
            })),
        ] {
            db.execute(
                "INSERT INTO source_tracks (id, source_id, rel_path, file_name, meta_json) VALUES (?, 'cls_local', ?, '01.flac', ?)",
                rusqlite::params![id, rel, meta.to_string()],
            ).unwrap();
        }
    }
    st.eng.store.sync_mirror_from_db();

    let admin_tok = st.eng.mcp_token.lock().clone();
    let ro_tok = st.eng.mcp_readonly_token.lock().clone();
    let post_mcp = |tok: &str, name: &str, args: Value| -> Value {
        let raw = serde_json::to_vec(&json!({"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": name, "arguments": args}})).unwrap();
        let auth = format!("Bearer {tok}");
        let (c, v) = reply_json(route(&st, req(Method::POST, "/mcp", &[], &[("authorization", &auth)], &raw, "127.0.0.1")));
        assert_eq!(c, 200);
        v
    };

    // 1. Browse work detail -> discovers BOTH CD1 booklet and parent Box Booklet + related works!
    let sym5 = post_mcp(&ro_tok, "classical_hall_browse", json!({"work_key": "beethoven::cat:op67"}))["result"]["structuredContent"].clone();
    let perf = &sym5["performances"][0];
    let rk = perf["recordingKey"].as_str().unwrap().to_string();
    let bks = perf["booklets"].as_array().unwrap();
    assert_eq!(bks.len(), 2);
    assert!(bks.iter().any(|b| b["name"] == "Disc Booklet.pdf" && b["scope"] == "dir"));
    assert!(bks.iter().any(|b| b["name"] == "Box Booklet.pdf" && b["scope"] == "parent"));

    // Related works roaming: sameComposer (Sym 7), samePerformer (Karajan -> Sym 7 + Mozart 41), samePeer (Mozart 41)
    assert!(sym5["related"]["sameComposer"].as_array().unwrap().iter().any(|w| w["key"] == "beethoven::cat:op92"));
    assert!(sym5["related"]["samePerformer"]["works"].as_array().unwrap().iter().any(|w| w["key"] == "mozart::cat:k551"));
    assert!(sym5["related"]["samePeer"].as_array().unwrap().iter().any(|w| w["key"] == "mozart::cat:k551"));

    // 2. Personal recording note: ReadOnly token blocked, Admin token saves & persists
    let ro_note = post_mcp(&ro_tok, "classical_hall_browse", json!({
        "action": "set_note", "work_key": "beethoven::cat:op67", "recording_key": rk, "note": "should fail", "rating": 5
    }));
    assert_eq!(ro_note["error"]["code"], -32003);

    let saved = post_mcp(&admin_tok, "classical_hall_browse", json!({
        "action": "set_note", "work_key": "beethoven::cat:op67", "recording_key": rk, "note": "慢板张力极佳，铜管辉煌", "rating": 5
    }))["result"]["structuredContent"].clone();
    assert_eq!(saved["ok"], true);
    let sym5_after = post_mcp(&ro_tok, "classical_hall_browse", json!({"work_key": "beethoven::cat:op67"}))["result"]["structuredContent"].clone();
    assert_eq!(sym5_after["performances"][0]["userNote"], "慢板张力极佳，铜管辉煌");
    assert_eq!(sym5_after["performances"][0]["userRating"], 5);

    // 3. HTTP GET /api/booklet/<track_id> streams PDF safely and blocks path traversal
    let setup = serde_json::to_vec(&json!({"username": "admin", "password": "test-password-123", "name": "BkTest"})).unwrap();
    let (_, setup_body) = reply_json(route(&st, req(Method::POST, "/account/setup", &[], &[], &setup, "127.0.0.1")));
    let auth_hdr = format!("Bearer {}", setup_body["key"].as_str().unwrap());

    let pdf_rep = route(&st, req(Method::GET, "/api/booklet/-701", &[("file", "Disc Booklet.pdf"), ("scope", "dir")], &[("authorization", &auth_hdr)], &[], "127.0.0.1"));
    assert_eq!(pdf_rep.status, 200);
    assert_eq!(hdr(&pdf_rep, "content-type"), "application/pdf");
    assert_eq!(hdr(&pdf_rep, "x-content-type-options"), "nosniff");
    assert!(reply_bytes(pdf_rep).starts_with(b"%PDF-1.4"));

    let box_rep = route(&st, req(Method::GET, "/api/booklet/-701", &[("file", "Box Booklet.pdf"), ("scope", "parent")], &[("authorization", &auth_hdr)], &[], "127.0.0.1"));
    assert_eq!(box_rep.status, 200);

    let trav_rep = route(&st, req(Method::GET, "/api/booklet/-701", &[("file", "../../../../secret.pdf"), ("scope", "dir")], &[("authorization", &auth_hdr)], &[], "127.0.0.1"));
    assert_eq!(trav_rep.status, 400);

    // 4. Personal Notes Hub list endpoint returns enriched work/recording metadata and supports minRating + query filters
    let notes_all_body = serde_json::to_vec(&json!({"op": "library", "action": "classical-notes-list"})).unwrap();
    let (nst, nres) = reply_json(route(&st, req(Method::POST, "/api/control", &[], &[("authorization", &auth_hdr)], &notes_all_body, "127.0.0.1")));
    assert_eq!(nst, 200);
    assert_eq!(nres["total"], 1);
    assert_eq!(nres["items"][0]["workKey"], "beethoven::cat:op67");
    assert_eq!(nres["items"][0]["rating"], 5);
    assert!(nres["items"][0]["note"].as_str().unwrap().contains("铜管辉煌"));

    let notes_miss_body = serde_json::to_vec(&json!({"op": "library", "action": "classical-notes-list", "query": "no-such-keyword"})).unwrap();
    let (_, nmiss) = reply_json(route(&st, req(Method::POST, "/api/control", &[], &[("authorization", &auth_hdr)], &notes_miss_body, "127.0.0.1")));
    assert_eq!(nmiss["total"], 0);

    // 5. Admin classical-guide-list & classical-guide-save work end-to-end with batch audit
    let gl_body = serde_json::to_vec(&json!({"action": "classical-guide-list", "query": "BWV 988"})).unwrap();
    let (gst, gres) = reply_json(route(&st, req(Method::POST, "/admin/api/action", &[], &[("authorization", &auth_hdr)], &gl_body, "127.0.0.1")));
    assert_eq!(gst, 200);
    let bwv = gres["items"].as_array().unwrap().iter().find(|x| x["code"] == "BWV 988").expect("BWV 988");
    let save_body = serde_json::to_vec(&json!({
        "action": "classical-guide-save",
        "composerKey": bwv["composerKey"],
        "code": "BWV 988",
        "introduction": "巴赫键盘变奏巅峰之作（后台测试修订）。",
        "expectedRevision": bwv["revision"]
    })).unwrap();
    let (sst, sres) = reply_json(route(&st, req(Method::POST, "/admin/api/action", &[], &[("authorization", &auth_hdr)], &save_body, "127.0.0.1")));
    assert_eq!(sst, 200);
    assert_eq!(sres["ok"], true);
    assert!(sres["batchId"].as_str().unwrap_or("").starts_with("cg_"));
}

#[test]
fn security_multiuser_true_peq_and_autodj_hardening() {
    let tmp = TempDir::new("sec-multiuser-peq-autodj");
    let st = make_state(&tmp);
    let music = tmp.0.join("music");
    std::fs::create_dir_all(&music).unwrap();
    st.eng.store.save_source(&json!({"id": "src_sec", "name": "SecLocal", "kind": "local", "config": {"path": music}})).unwrap();

    // Seed two distinct artists sharing identical album title "Greatest Hits" + extra Rock tracks for Auto-DJ
    let tracks = vec![
        (-901, "Queen/GH/01.flac", json!({"title": "Bohemian Rhapsody", "artist": "Queen", "albumArtist": "Queen", "album": "Greatest Hits", "genre": "Rock", "year": "1975", "duration": 354, "lossless": true})),
        (-902, "BonJovi/GH/01.flac", json!({"title": "Livin On A Prayer", "artist": "Bon Jovi", "albumArtist": "Bon Jovi", "album": "Greatest Hits", "genre": "Rock", "year": "1986", "duration": 249, "lossless": true})),
        (-903, "PinkFloyd/DSOTM/01.flac", json!({"title": "Time", "artist": "Pink Floyd", "albumArtist": "Pink Floyd", "album": "DSOTM", "genre": "Rock", "year": "1973", "duration": 413, "lossless": true})),
        (-904, "LedZep/IV/01.flac", json!({"title": "Stairway", "artist": "Led Zeppelin", "albumArtist": "Led Zeppelin", "album": "IV", "genre": "Rock", "year": "1971", "duration": 482, "lossless": true})),
    ];
    for (id, rel, meta) in tracks {
        st.eng.store.db().execute(
            "INSERT INTO source_tracks (id, source_id, rel_path, file_name, file_size, meta_json, tags_enriched) VALUES (?, 'src_sec', ?, 'a.flac', 1000, ?, 1)",
            rusqlite::params![id, rel, serde_json::to_string(&meta).unwrap()],
        ).unwrap();
    }
    st.eng.store.sync_mirror_from_db();

    // 1. Setup admin (alice) and non-admin user (bob) with >= 8 char passwords; short 4-char password rejected
    assert!(st.eng.auth.setup_first_admin("alice", "1234", "Web", "127.0.0.1").is_err());
    let alice = st.eng.auth.setup_first_admin("alice", "alice-secret-123", "Web", "127.0.0.1").unwrap();
    let alice_hdr = format!("Bearer {}", alice["key"].as_str().unwrap());
    let mut perms = serde_json::Map::new();
    perms.insert("allowCloudLibrary".into(), json!(true));
    st.eng.auth.upsert_user("bob", "bob-secret-123", Some("user"), Some(&Value::Object(perms))).unwrap();
    let bob = st.eng.auth.login("bob", "bob-secret-123", "Web", "127.0.0.1", "web", "").unwrap();
    let bob_hdr = format!("Bearer {}", bob["key"].as_str().unwrap());

    // 2. export_user_backup() strips ALL sensitive kv keys and import_user_backup() rejects injected secrets
    st.eng.store.set_kv("ai_config", r#"{"endpoint":"https://api.example.com","apiKey":"sk-super-secret-xyz"}"#);
    st.eng.store.set_kv("tidal_session", r#"{"accessToken":"tidal-secret-tok"}"#);
    st.eng.store.set_kv("zh_display_mode", "zh");
    let bkp = st.eng.store.export_user_backup();
    let bkp_str = serde_json::to_string(&bkp).unwrap();
    assert!(!bkp_str.contains("sk-super-secret-xyz"), "export_user_backup must never leak AI API key");
    assert!(!bkp_str.contains("tidal-secret-tok"), "export_user_backup must never leak TIDAL session");
    assert_eq!(bkp["sanitized"], json!(true));
    assert_eq!(bkp["containsCredentials"], json!(false));

    let malicious = json!({"kv": [{"key": "mcp_api_token", "value": "hijacked-token"}, {"key": "safe_pref", "value": "1"}]});
    st.eng.store.import_user_backup(&malicious);
    assert_ne!(st.eng.store.get_kv("mcp_api_token", ""), "hijacked-token");
    assert_eq!(st.eng.store.get_kv("safe_pref", ""), "1");

    // 3. Per-user PEQ isolation + True PEQ AutoEQ import
    let bob_peq_body = serde_json::to_vec(&json!({
        "op": "peq",
        "action": "import-autoeq",
        "name": "Bob HD650",
        "text": "Preamp: -4.0 dB\nFilter 1: ON LSC Fc 105 Hz Gain 5.5 dB Q 0.71\nFilter 2: ON PK Fc 60 Hz Gain 3.0 dB Q 1.41\n"
    })).unwrap();
    let (pst, pres) = reply_json(route(&st, req(Method::POST, "/api/control", &[], &[("authorization", &bob_hdr)], &bob_peq_body, "127.0.0.1")));
    assert_eq!(pst, 200);
    assert_eq!(pres["profile"]["bands"].as_array().unwrap().len(), 2);
    assert!(pres["recommendedPreampDb"].as_f64().unwrap() < -6.0);
    // Alice's PEQ and default PEQ MUST remain untouched by Bob
    assert!(st.eng.store.get_kv("peq_v1:default", "").is_empty());
    let alice_peq_get = serde_json::to_vec(&json!({"op": "peq", "action": "get"})).unwrap();
    let (_, a_peq) = reply_json(route(&st, req(Method::POST, "/api/control", &[], &[("authorization", &alice_hdr)], &alice_peq_get, "127.0.0.1")));
    assert_eq!(a_peq["profile"]["enabled"], json!(false));

    // 4. Non-admin RBAC on op=library, action=listening-stats (cannot query alice's plays)
    st.eng.store.record_play(-901, 200_000, "AliceDev", "alice", 0);
    let stats_req = serde_json::to_vec(&json!({"op": "library", "action": "listening-stats", "username": "alice"})).unwrap();
    let (_, bob_stats) = reply_json(route(&st, req(Method::POST, "/api/control", &[], &[("authorization", &bob_hdr)], &stats_req, "127.0.0.1")));
    assert_eq!(bob_stats["totalPlays"].as_i64().unwrap_or(0), 0, "bob must not see alice's listening stats");

    // 5. Per-user playlist ownership enforcement
    let create_pl = serde_json::to_vec(&json!({"op": "library", "action": "create", "name": "AliceShared"})).unwrap();
    let (cst, _) = reply_json(route(&st, req(Method::POST, "/api/control", &[], &[("authorization", &alice_hdr)], &create_pl, "127.0.0.1")));
    assert_eq!(cst, 200);
    let del_pl = serde_json::to_vec(&json!({"op": "library", "action": "delete", "name": "AliceShared"})).unwrap();
    let (dst, _) = reply_json(route(&st, req(Method::POST, "/api/control", &[], &[("authorization", &bob_hdr)], &del_pl, "127.0.0.1")));
    assert_eq!(dst, 403, "non-admin must not delete admin/shared playlists");

    // 6. Same-named albums by different album artists stay distinct
    let albums_q = serde_json::to_vec(&json!({"op": "library", "action": "local", "category": 1})).unwrap();
    let (_, albums_res) = reply_json(route(&st, req(Method::POST, "/api/control", &[], &[("authorization", &alice_hdr)], &albums_q, "127.0.0.1")));
    let gh_count = albums_res["groups"].as_array().unwrap().iter().filter(|g| g["title"] == "Greatest Hits").count();
    assert_eq!(gh_count, 2, "Queen and Bon Jovi 'Greatest Hits' albums must not merge");

    // 7. Non-classical Auto-DJ continues queue on track end
    let play_q = serde_json::to_vec(&json!({"op": "library", "action": "play-list", "ids": [-901]})).unwrap();
    let _ = route(&st, req(Method::POST, "/api/control", &[], &[("authorization", &alice_hdr)], &play_q, "127.0.0.1"));
    let autodj_on = serde_json::to_vec(&json!({"op": "library", "action": "auto-dj", "enabled": true})).unwrap();
    let _ = route(&st, req(Method::POST, "/api/control", &[], &[("authorization", &alice_hdr)], &autodj_on, "127.0.0.1"));
    let ended = serde_json::to_vec(&json!({"op": "client-sync", "trackId": -901, "ended": true})).unwrap();
    let (est, eres) = reply_json(route(&st, req(Method::POST, "/api/control", &[], &[("authorization", &alice_hdr)], &ended, "127.0.0.1")));
    assert_eq!(est, 200);
    assert!(eres["queueTotal"].as_i64().unwrap_or(0) > 1, "standard non-classical Auto-DJ must enqueue next tracks");
    assert_eq!(eres["playing"], json!(true));

    // 8. CSRF cross-site cookie POST rejection & /app -> / redirect
    let csrf_rep = route(&st, req(Method::POST, "/api/control", &[], &[("cookie", "lr_web_session=abc"), ("sec-fetch-site", "cross-site")], b"{}", "127.0.0.1"));
    assert_eq!(csrf_rep.status, 403);
    let app_rep = route(&st, req(Method::GET, "/app", &[], &[], &[], "127.0.0.1"));
    assert_eq!(app_rep.status, 302);
    assert_eq!(hdr(&app_rep, "location"), "/");
}
