use super::*;
use listening_room_server::relay::DeviceRef;
use std::time::{Duration, Instant};

struct Room {
    st: Arc<AppState>,
    web: String,
    android: String,
    phone: DeviceRef,
    _tmp: TempDir,
}

impl Room {
    fn new() -> Self {
        let tmp = TempDir::new("players");
        let st = make_state(&tmp);
        let admin = st.eng.auth.setup_first_admin("alice", "secret123", "Web", "127.0.0.1").unwrap();
        let web = format!("Bearer {}", admin["key"].as_str().unwrap());
        let login = st.eng.auth.login("alice", "secret123", "M7", "127.0.0.1", "android", "and-000000000002").unwrap();
        let android = format!("Bearer {}", login["key"].as_str().unwrap());
        let phone = st.eng.relay.target_device_for_user("alice", login["id"].as_str().unwrap()).unwrap();
        Self { st, web, android, phone, _tmp: tmp }
    }

    fn get(&self, login: &str, client: &str, path: &str, headers: &[(&str, &str)]) -> Value {
        let mut h = vec![("authorization", login), ("x-client-id", client)];
        h.extend_from_slice(headers);
        let (status, out) = reply_json(route(&self.st, req(Method::GET, path, &[], &h, b"", "127.0.0.1")));
        assert_eq!(status, 200, "{out}");
        out
    }

    fn post(&self, login: &str, client: &str, device: &str, body: Value) -> (u16, Value) {
        let h = [("authorization", login), ("x-client-id", client)];
        let bytes = serde_json::to_vec(&body).unwrap();
        reply_json(route(&self.st, req(Method::POST, "/api/control", &[("device", device)], &h, &bytes, "127.0.0.1")))
    }

    fn poll(&self, body: Value) -> Value {
        self.st.eng.relay.poll(&self.phone, &body).unwrap()
    }

    fn devices(&self) -> Value {
        self.get(&self.android, "", "/api/devices", &[])
    }
}

#[test]
fn phone_and_tabs_see_the_same_players_and_use_guarded_absolute_indices() {
    let room = Room::new();
    let pc = [("x-player-platform", "desktop"), ("x-player-volume", "local"), ("user-agent", "Linux")];
    room.get(&room.web, "pc-main", "/api/state", &pc);
    room.get(&room.web, "web-main", "/api/state", &[("x-player-platform", "web")]);
    let devices = room.devices();
    assert_eq!(devices["zoneTransfer"], true);
    let players = devices["devices"].as_array().unwrap();
    assert_eq!(players.len(), 3);
    assert!(players.iter().any(|z| z["self"] == true && z["id"] == room.phone.id));
    let target = players.iter().find(|z| z["platform"] == "desktop").unwrap();
    assert_eq!(target["volumeControllable"], false);
    let id = target["id"].as_str().unwrap();
    let (_, own) = room.post(&room.web, "pc-main", "", json!({"op":"zones","action":"list"}));
    assert_eq!(own["zones"][0]["receiverName"], target["name"]);
    assert!(!own["zones"].as_array().unwrap().iter().any(|z| z["id"] == id));
    let remote = |body| room.post(&room.android, "", id, body);
    assert_eq!(remote(json!({"op":"volume","value":10})).0, 409);
    assert_eq!(remote(json!({"op":"client-sync","playing":true})).0, 403);

    let tracks: Vec<_> = (1..=150).map(|i| json!({"id":i, "title":"test", "duration":120})).collect();
    let (status, result) = remote(json!({"op":"tracks","tracks":tracks,"index":120}));
    assert_eq!(status, 200, "{result}");
    let state = &result["result"];
    assert_eq!(state["webPlayer"], false);
    assert_eq!(state["remotePlayer"], true);
    assert_eq!(state["rawIndex"], 120);
    assert_eq!(state["queueOffset"], 50);
    assert_eq!(state["index"], 70);
    assert!(state.get("clientSession").is_none());
    let rev = &state["revision"];
    let (_, seek) = room.post(
        &room.web,
        "web-main",
        "",
        json!({"op":"zones","action":"control","target":id,
        "cmd":"seek","value":31000,"expectedTrackId":121,"expectedIndex":120,"revision":rev}),
    );
    assert!(seek["state"]["position"].as_i64().unwrap() >= 31000);
    // Progress from before a seek must not overwrite it.
    let (_, late) = room.post(
        &room.web,
        "pc-main",
        "",
        json!({"op":"client-sync", "position":10,
        "trackId":121, "remoteSeekRevision":state["remoteSeekRevision"]}),
    );
    assert!(late["position"].as_i64().unwrap() >= 31000);
    assert_eq!(remote(json!({"op":"seek","ms":0,"expectedTrackId":120})).0, 409);
    assert_eq!(remote(json!({"op":"pause","expectedIndex":0})).0, 409);
    assert_eq!(remote(json!({"op":"play","index":150})).0, 409);
    let (_, moved) = remote(json!({"op":"move","from":120,"to":0,"queueRevision":rev}));
    assert_eq!(moved["result"]["rawIndex"], 0);
    assert_eq!(remote(json!({"op":"remove","index":0,"revision":rev})).0, 409);
    assert_eq!(remote(json!({"op":"clear-upcoming","revision":rev})).0, 409);
    assert_eq!(remote(json!({"op":"clear-upcoming","revision":moved["result"]["revision"]})).1["result"]["queueTotal"], 1);

    // Switching that tab to controller mode withdraws its lease immediately.
    let h = [("authorization", room.web.as_str()), ("x-client-id", "pc-main")];
    let browser = players.iter().find(|z| z["platform"] == "web").unwrap()["id"].as_str().unwrap();
    assert_eq!(route(&room.st, req(Method::GET, "/api/state", &[("device", browser)], &h, b"", "127.0.0.1")).status, 200);
    assert_eq!(remote(json!({"op":"pause"})).0, 404);
    room.st.eng.auth.logout(&room.web, "");
    assert_eq!(room.devices()["devices"].as_array().unwrap().len(), 1);
    assert_eq!(room.post(&room.android, "", browser, json!({"op":"resume"})).0, 404);
}

#[test]
fn android_source_first_track_requires_actual_desktop_playback_and_pause_receipt() {
    let room = Arc::new(Room::new());
    let pc = [("x-player-platform", "desktop")];
    room.get(&room.web, "pc-main", "/api/state", &pc);
    let target = room.devices()["devices"].as_array().unwrap().iter().find(|z| z["platform"] == "desktop").unwrap()["id"].clone();
    // Local Android actions can be newer than the heartbeat, so ask for state.
    room.poll(json!({"state":{"features":["state"], "revision":4,"queue":[]}}));
    let worker = room.clone();
    let command = json!({"op":"zones","action":"transfer","from":room.phone.id,"to":target,
        "expectedIndex":0, "expectedTrackId":202, "revision":5});
    let transfer = std::thread::spawn(move || worker.post(&worker.android, "", "", command));
    let snapshot = room.poll(json!({"wait":true}));
    assert_eq!(snapshot["command"]["op"], "state");
    let track = json!({"id":202,"title":"First","duration":140});
    let mut state = json!({"index":0,"rawIndex":0,"queue":[track,{"id":-1,"kind":"local"}], "nowPlaying":track,
        "position":18000, "playing":true,"revision":5,"supportsPause":true});
    room.poll(json!({"state":state,"result":{"id":snapshot["id"],"payload":state}}));
    let deadline = Instant::now() + Duration::from_secs(3);
    let received = loop {
        let s = room.get(&room.web, "pc-main", "/api/state", &pc);
        if s["nowPlaying"]["id"] == 202 {
            break s;
        }
        assert!(Instant::now() < deadline);
        std::thread::sleep(Duration::from_millis(10));
    };
    assert_eq!(received["index"], 0);
    assert_eq!(received["queueTotal"], 1);
    assert!(received["position"].as_i64().unwrap() >= 18000);
    assert!(room.poll(json!({})).get("command").is_none());
    let rev = received["remoteSeekRevision"].to_string();
    room.get(&room.web, "pc-main", "/api/state", &[pc[0], ("x-player-playing", &rev)]);
    let pause = room.poll(json!({"wait":true}));
    assert_eq!(pause["command"], json!({"op":"pause","expectedTrackId":202,"expectedIndex":0,"revision":5}));
    assert!(!transfer.is_finished());
    state["playing"] = json!(false);
    room.poll(json!({"state":state,"result":{"id":pause["id"],"payload":state}}));
    let (status, result) = transfer.join().unwrap();
    assert_eq!(status, 200, "{result}");
    assert_eq!(result["originPaused"], true);
    assert!(result["warning"].as_str().unwrap().contains("1/2"));
}

#[test]
fn android_loading_and_failed_playback_never_pause_the_browser() {
    let room = Arc::new(Room::new());
    let headers = [("x-player-platform", "web")];
    let local = || room.get(&room.web, "web-main", "/api/state", &headers);
    local();
    let track = json!({"id":99,"title":"Song","duration":180});
    let (_, state) = room.post(&room.web, "web-main", "", json!({"op":"tracks","tracks":[track],"position":20000}));
    room.poll(json!({"state":{"queue":[]}}));
    let mut command =
        json!({"op":"zones","action":"transfer","from":"browser","to":room.phone.id,"revision":state["revision"],"expectedTrackId":98});
    assert_eq!(room.post(&room.web, "web-main", "", command.clone()).0, 409);
    assert!(room.poll(json!({})).get("command").is_none());
    command["expectedTrackId"] = json!(99);
    for (rev, failure) in [(5, true), (6, false)] {
        let worker = room.clone();
        let body = command.clone();
        let transfer = std::thread::spawn(move || worker.post(&worker.web, "web-main", "", body));
        let sent = room.poll(json!({"wait":true}));
        assert_eq!(sent["command"]["transfer"], true);
        assert!((1..=12000).contains(&sent["remainingMs"].as_u64().unwrap()));
        assert_eq!(sent["command"]["action"], "play-list");
        assert!(sent["command"]["position"].as_i64().unwrap() >= 20000);
        let mut playback = json!({"nowPlaying":track,"rawIndex":0,"revision":rev, "playing":true,"loading":true,"actualPlaying":false});
        room.poll(json!({"state":playback, "result":{"id":sent["id"],"payload":playback}}));
        std::thread::sleep(Duration::from_millis(50));
        assert!(!transfer.is_finished());
        assert_eq!(local()["playing"], true);
        playback["loading"] = json!(false);
        playback["actualPlaying"] = json!(!failure);
        if failure {
            playback["error"] = json!("无法打开音频");
        }
        room.poll(json!({"state":playback}));
        let (status, result) = transfer.join().unwrap();
        assert_eq!(status, if failure { 409 } else { 200 }, "{result}");
        assert_eq!(local()["playing"], failure);
    }
}

#[test]
fn relay_queue_window_and_volume_compatibility() {
    let room = Room::new();
    let track = json!({"id":19, "title":"Piece"});
    let mut state = json!({"index":0,"queueOffset":20,"queueTotal":42,"queue":[track],"playing":false,"nowPlaying":track,
        "queueRevision":123,"position":4000,"duration":120000,"supportsPause":true,"seekable":true,"volume":20});
    room.poll(json!({"state":state}));
    let phone = &room.devices()["devices"][0];
    assert_eq!(phone["nowPlaying"]["id"], 19);
    assert_eq!(phone["rawIndex"], 20);
    assert_eq!(phone["revision"], 123);
    assert_eq!(phone["positionMs"], 4000);
    assert_eq!(phone["supportsPause"], true);
    assert_eq!(phone["seekable"], true);
    let hub = &room.st.eng.relay;
    let slim = hub.snapshot(&room.phone, true).unwrap();
    assert_eq!(slim["index"], 20);
    assert_eq!(slim["rawIndex"], 20);
    for (value, expected) in [(1, json!(0.01)), (0, json!(0))] {
        hub.control(&room.phone, &json!({"op":"volume","value":value})).unwrap();
        assert_eq!(room.poll(json!({}))["command"]["value"], expected);
    }
    state["features"] = json!(["volumePercent"]);
    room.poll(json!({"state":state}));
    hub.control(&room.phone, &json!({"op":"volume","value":1})).unwrap();
    assert_eq!(room.poll(json!({}))["command"]["value"], 1);
    state["volumeControllable"] = json!(false);
    room.poll(json!({"state":state}));
    assert_eq!(hub.control(&room.phone, &json!({"op":"volume","value":1})).unwrap_err().status, 409);
    let sync = room.poll(json!({"state":{"queueUnchanged":true,"queueRevision":124,"index":0,"queueOffset":40}}));
    assert_eq!(sync["queue_needed"], true);
    assert!(hub.snapshot(&room.phone, false).unwrap().get("queue").is_none());
}

#[test]
fn local_pull_waits_for_this_revision_and_warns_once_if_source_changed() {
    let room = Room::new();
    let source = || room.get(&room.web, "pc-main", "/api/state", &[("x-player-platform", "desktop")]);
    source();
    let id = room.devices()["devices"].as_array().unwrap().iter().find(|z| z["platform"] == "desktop").unwrap()["id"].clone();
    let tracks = json!([{"id":1,"title":"First"},{"id":2,"title":"Second"}]);
    let (_, original) = room.post(&room.web, "pc-main", "", json!({"op":"tracks","tracks":tracks}));
    let pull = || room.post(&room.web, "web-main", "", json!({"op":"zones","action":"transfer","from":id,"to":"browser"}));
    let (status, pending) = pull();
    assert_eq!(status, 200);
    assert_eq!(pending["pending"], true);
    let receive =
        |revision: &str| room.get(&room.web, "web-main", "/api/state", &[("x-player-platform", "web"), ("x-player-playing", revision)]);
    receive("0");
    assert_eq!(source()["playing"], true);
    let (_, next) = room.post(&room.web, "pc-main", "", json!({"op":"next"}));
    assert_eq!(next["revision"], original["revision"]);
    let rev = pending["state"]["remoteSeekRevision"].to_string();
    let warning = receive(&rev);
    assert!(warning["transferWarning"].is_string());
    assert!(receive(&rev).get("transferWarning").is_none());
    assert_eq!(source()["playing"], true);
    let (_, second) = pull();
    receive(&rev);
    assert_eq!(source()["playing"], true);
    receive(&second["state"]["remoteSeekRevision"].to_string());
    assert_eq!(source()["playing"], false);
}
