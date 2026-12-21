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
