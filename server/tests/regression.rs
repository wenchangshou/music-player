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
    Arc::new(AppState { eng, tidal, metrics: Metrics::default() })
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

    // 1. Verify FTS5 trigram index is enabled on mirror and serves CJK & English substring searches
    assert!(st.eng.store.mirror.fts5_enabled(), "bundled SQLite should have FTS5 enabled");
    let tracks = json!([
        {"id": -1, "title": "北方女王", "artist": "尧十三", "album": "飞船，宇航员", "genre": "民谣", "year": "2015", "duration": 295},
        {"id": -2, "title": "Ok Computer", "artist": "Radiohead", "album": "OK Computer", "genre": "Rock", "year": "1997", "duration": 260},
        {"id": -3, "title": "小星星", "artist": "巴赫", "album": "测试", "genre": "Pop", "year": "2020", "duration": 180}
    ]);
    st.eng.store.mirror.sync("web-library", &json!("v3:100"), &tracks, None, false).unwrap();

    // >=3 char CJK token hits FTS5 trigram index directly
    let fts_hits = st.eng.store.mirror.fts_search("web-library", &["尧十三"]).expect("expected FTS5 hits");
    assert!(fts_hits.contains(&-1));
    assert!(!fts_hits.contains(&-2));

    let res = st.eng.store.mirror.query_local("web-library", &json!({"query": "尧十三"})).unwrap();
    assert_eq!(res["total"], json!(1));
    assert_eq!(res["tracks"][0]["title"], json!("北方女王"));

    // >=3 char English substring hits FTS5 trigram index
    let res_en = st.eng.store.mirror.query_local("web-library", &json!({"query": "radiohead"})).unwrap();
    assert_eq!(res_en["total"], json!(1));
    assert_eq!(res_en["tracks"][0]["id"], json!(-2));

    // Short 2-char CJK token smoothly falls back without missing matches
    let res_short = st.eng.store.mirror.query_local("web-library", &json!({"query": "巴赫"})).unwrap();
    assert_eq!(res_short["total"], json!(1));
    assert_eq!(res_short["tracks"][0]["id"], json!(-3));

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
