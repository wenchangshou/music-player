use super::*;

const API: &str = "/admin/api/qnap-update";
const IP: &str = "127.0.0.1";

fn admin_token(st: &AppState) -> String {
    let session = st
        .eng
        .auth
        .setup_first_admin("admin", "admin-pass-123", "web", IP)
        .unwrap();
    format!("Bearer {}", session["key"].as_str().unwrap())
}

#[test]
fn qnap_update_requires_admin_and_restricts_commands() {
    let tmp = TempDir::new("qnap-auth");
    let st = make_state(&tmp);
    let admin = admin_token(&st);
    st.eng
        .auth
        .upsert_user("listener", "listen-pass-123", Some("user"), None)
        .unwrap();
    let user = st
        .eng
        .auth
        .login("listener", "listen-pass-123", "web", IP, "web", "")
        .unwrap();
    let listener = format!("Bearer {}", user["key"].as_str().unwrap());
    for method in [Method::GET, Method::POST] {
        assert_eq!(route(&st, req(method.clone(), API, &[], &[], b"{}", IP)).status, 401);
        assert_eq!(
            route(&st, req(method, API, &[], &[("authorization", &listener)], b"{}", IP)).status,
            403
        );
    }
    let auth = ("authorization", admin.as_str());
    let kind = ("content-type", "application/json; charset=utf-8");
    let csrf = ("x-qnap-update", "1");
    let post = |headers: &[(&str, &str)], data: Value| {
        route(
            &st,
            req(Method::POST, API, &[], headers, &serde_json::to_vec(&data).unwrap(), IP),
        )
    };
    let check = json!({"action":"check"});
    assert_eq!(post(&[auth, kind], check.clone()).status, 403);
    assert_eq!(post(&[auth, csrf], check.clone()).status, 403);
    assert_eq!(
        post(&[auth, kind, csrf, ("sec-fetch-site", "cross-site")], check.clone()).status,
        403
    );
    for invalid in [
        json!({"action":"status"}),
        json!({"action":"check", "url":"https://example.invalid"}),
        json!({"action":"upgrade", "version":"1.2.3", "sha256":"A".repeat(64)}),
        json!({"action":"upgrade", "version":"../1.2.3", "sha256":"a".repeat(64)}),
        json!({"action":"upgrade", "version":"1.2.3", "sha256":"a".repeat(64), "path":"/tmp"}),
    ] {
        assert_eq!(post(&[auth, kind, csrf], invalid).status, 400);
    }
    if std::env::var_os("LR_QNAP_UPDATE_SOCKET").is_none() {
        let rep = route(&st, req(Method::GET, API, &[], &[auth], b"", IP));
        assert_eq!(reply_json(rep), (200, json!({"enabled":false})));
        assert_eq!(post(&[auth, kind, csrf], check).status, 404);
    }
}

#[test]
fn qnap_update_serves_only_bounded_release_files() {
    let tmp = TempDir::new("qnap-files");
    let releases = tmp.0.join("releases");
    std::fs::create_dir(&releases).unwrap();
    std::fs::write(releases.join("latest.json"), b"{}").unwrap();
    let st = make_state(&tmp);
    let get = |method, path: &str| route(&st, req(method, path, &[], &[], b"", IP));
    let file = format!("{}.tar.gz", "ab".repeat(32));
    for arch in ["amd64", "arm64"] {
        let dir = releases.join("qnap").join(arch);
        std::fs::create_dir_all(&dir).unwrap();
        let base = format!("/updates/qnap/{arch}");
        for (name, limit, cache) in [
            ("latest.json", 32 * 1024, "no-store"),
            (file.as_str(), 128 * 1024 * 1024, "public, max-age=31536000, immutable"),
        ] {
            let path = format!("{base}/{name}");
            let local = dir.join(name);
            std::fs::write(&local, b"data").unwrap();
            let head = get(Method::HEAD, &path);
            assert_eq!(head.status, 200);
            assert_eq!(hdr(&head, "content-length"), "4");
            assert_eq!(hdr(&head, "cache-control"), cache);
            assert!(reply_bytes(head).is_empty());
            assert_eq!(reply_bytes(get(Method::GET, &path)), b"data");
            std::fs::File::create(&local).unwrap().set_len(limit + 1).unwrap();
            assert_eq!(get(Method::HEAD, &path).status, 404);
            std::fs::remove_file(&local).unwrap();
        }
    }
    for rel in [
        "../latest.json",
        "amd64/../../latest.json",
        "amd64/abc.tar.gz",
        "x86/latest.json",
    ] {
        let path = format!("/updates/qnap/{rel}");
        assert_eq!(get(Method::GET, &path).status, 404);
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::symlink;
        let arch = releases.join("qnap/amd64");
        let path = "/updates/qnap/amd64/latest.json";
        symlink(releases.join("latest.json"), arch.join("latest.json")).unwrap();
        assert_eq!(get(Method::GET, path).status, 404);
        std::fs::remove_dir_all(&arch).unwrap();
        symlink(&releases, &arch).unwrap();
        assert_eq!(get(Method::GET, path).status, 404);
    }
}

#[cfg(unix)]
#[test]
fn qnap_update_local_controller() {
    use std::io::{BufRead, BufReader};
    use std::os::unix::net::UnixListener;
    use std::sync::atomic::Ordering;

    // Isolate the controller setting from every other test and from any real
    // socket in the caller's environment. Never mutate the runner's environment.
    let tmp = TempDir::new("qnap-ipc");
    let Ok(socket) = std::env::var("LR_QNAP_TEST_SOCKET") else {
        let path = tmp.0.join("update.sock");
        let result = std::process::Command::new(std::env::current_exe().unwrap())
            .args(["--exact", "qnap_update::qnap_update_local_controller"])
            .env("LR_QNAP_TEST_SOCKET", &path)
            .env("LR_QNAP_UPDATE_SOCKET", &path)
            .status()
            .unwrap();
        assert!(result.success());
        return;
    };
    assert_eq!(std::env::var("LR_QNAP_UPDATE_SOCKET").unwrap(), socket);
    let listener = UnixListener::bind(&socket).unwrap();
    let st = make_state(&tmp);
    let token = admin_token(&st);
    let headers = [
        ("authorization", token.as_str()),
        ("content-type", "application/json"),
        ("x-qnap-update", "1"),
    ];
    let check = json!({"action":"check"});
    let upgrade = json!({"action":"upgrade", "version":"0.8.7", "sha256":"b".repeat(64)});
    let expected = [
        json!({"action":"status"}),
        check.clone(),
        upgrade.clone(),
        json!({"action":"status"}),
    ];
    let controller = std::thread::spawn(move || {
        for (expected, response) in expected.into_iter().zip([
            "{\"state\":\"ready\"}\n",
            "{\"state\":\"checking\"}\n",
            "{\"error\":\"stale\",\"status\":409}\n",
            "{\"state\":\"incomplete\"}",
        ]) {
            let (mut client, _) = listener.accept().unwrap();
            let mut line = String::new();
            BufReader::new(&client).read_line(&mut line).unwrap();
            assert_eq!(serde_json::from_str::<Value>(&line).unwrap(), expected);
            client.write_all(response.as_bytes()).unwrap();
        }
    });
    let get = || route(&st, req(Method::GET, API, &[], &headers, b"", IP));
    let post = |body: &Value| {
        route(
            &st,
            req(Method::POST, API, &[], &headers, &serde_json::to_vec(body).unwrap(), IP),
        )
    };
    st.eng.store.active_streams.store(1, Ordering::Relaxed);
    let (code, status) = reply_json(get());
    assert_eq!(code, 200);
    assert_eq!(status["enabled"], true);
    assert_eq!(status["busy"], true);
    assert!(status["busyReason"].as_str().unwrap().contains("播放"));
    assert_eq!(post(&upgrade).status, 409);
    assert_eq!(reply_json(post(&check)).1["state"], "checking");
    st.eng.store.active_streams.store(0, Ordering::Relaxed);
    assert_eq!(reply_json(post(&upgrade)), (409, json!({"error":"stale"})));
    assert_eq!(get().status, 503);
    controller.join().unwrap();
}
