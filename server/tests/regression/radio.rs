use super::*;

fn radio(mode: &str) -> Value {
    json!({"op":"library","action":"personal-radio","mode":mode})
}
fn setting(mode: &str, version: i64) -> Value {
    json!({"op":"library","action":"personal-radio","mode":mode,"edit":"default","expectedVersion":version})
}
fn queue(op: &str, state: &Value, tracks: Value) -> Value {
    json!({"op":"library","action":"personal-radio","mode":"smart","edit":"queue","operation":op,"tracks":tracks,
    "radioSession":"station_123","revision":state["queueRevision"],"expectedIndex":state["rawIndex"],"expectedTrackId":state["nowPlaying"]["id"].as_i64().unwrap_or(0)})
}
fn batch(ids: &[i64]) -> Value {
    json!(ids
        .iter()
        .map(|&id| json!({"id":id,"recSection":"radio","recBucket":"explore","recBatch":"test-218","reason":"试听"}))
        .collect::<Vec<_>>())
}

#[test]
fn station_choice_has_an_independent_account_clock() {
    let (_tmp, st) = room();
    let call = |u: &str, body: Value| st.eng.handle_control(&body, &format!("{u}:web"), u, true, None);
    let old = call("alice", home()).unwrap();
    assert_eq!(old["radioSupported"], true);
    assert_eq!(old["radio"], json!({"mode":"smart","version":0}));
    let next = call("alice", setting("night", 0)).unwrap();
    let version = next["radio"]["version"].as_i64().unwrap();
    assert!(version > 0);
    assert_ne!(old["personalRevision"], next["personalRevision"]);
    assert_eq!(call("alice", setting("hifi", 0)).unwrap_err().status, 409);
    assert_eq!(call("alice", setting("missing", version)).unwrap_err().status, 400);
    assert_eq!(call("bob", home()).unwrap()["radio"], old["radio"]);
    call(
        "alice",
        json!({"op":"library","action":"personal-profile","edit":"reset"}),
    )
    .unwrap();
    let request = json!({"op":"library","action":"personal-radio"});
    let desktop = st
        .eng
        .handle_control(&request, "alice:desktop", "alice", true, None)
        .unwrap();
    assert!(call("alice", home()).unwrap()["learningResetVersion"].as_i64().unwrap() > 0);
    assert_eq!(desktop["mode"], "night");
    assert_eq!(desktop["radio"], next["radio"]);
    assert_eq!(call("alice", home()).unwrap()["tuning"], old["tuning"]);
    assert_eq!(
        st.eng
            .handle_control(&request, "alice:web", "alice", false, Some(&serde_json::Map::new()))
            .unwrap_err()
            .status,
        403
    );
    assert_eq!(
        call("alice", setting("hifi", version)).unwrap()["radio"]["mode"],
        "hifi"
    );
}

#[test]
fn radio_followup_retains_manual_items_and_rejects_inflight_mutations() {
    let (_tmp, st) = room();
    let call = |b: Value| st.eng.handle_control(&b, "alice:web", "alice", true, None);
    let normal = call(json!({"op":"tracks","ids":[-1,-2]})).unwrap();
    let start = queue("start", &normal, batch(&[-3, -4, -5]));
    let a = call(start.clone()).unwrap();
    assert_eq!(shelf(&a, "queue"), [-3, -2, -4, -5]);
    assert_eq!(a["radioSession"], "station_123");
    assert_eq!(a["playIntent"], "auto");
    assert_eq!(a["nowPlaying"]["recSection"], "radio");
    assert_eq!(a["nowPlaying"]["reason"], "试听");
    assert_eq!(call(start).unwrap_err().status, 409);
    let fill = queue("fill", &a, batch(&[-6, -7]));
    let b = call(json!({"op":"add","id":-8,"next":true})).unwrap();
    assert_eq!(call(fill).unwrap_err().status, 409);
    let c = call(queue("replace", &b, batch(&[-9]))).unwrap();
    assert_eq!(shelf(&c, "queue"), [-3, -8, -2, -9]);
    assert_eq!(c["playRevision"], a["playRevision"]);
    let d = call(queue("fill", &c, batch(&[-10, -11]))).unwrap();
    assert_eq!(shelf(&d, "queue"), [-3, -8, -2, -9, -10, -11]);
    assert_eq!(d["playRevision"], c["playRevision"]);
    let pending = queue("replace", &d, batch(&[-12]));
    let next = call(json!({"op":"next"})).unwrap();
    assert_eq!(call(pending).unwrap_err().status, 409);
    let stop = call(queue("stop", &next, json!([]))).unwrap();
    assert_eq!(shelf(&stop, "queue"), [-3, -8, -2]);
    assert_eq!(stop["radioSession"], "");
    assert_eq!(stop["playRevision"], next["playRevision"]);
    assert_eq!(call(queue("fill", &stop, batch(&[-14]))).unwrap_err().status, 409);
    let desk = st.eng.build_state(false, "alice:desktop", "alice");
    assert_eq!(desk["radioSession"], "");
    assert_eq!(desk["queueTotal"], 0);
    assert_eq!(
        st.eng
            .handle_control(&queue("start", &desk, batch(&[-12])), "bob:web", "alice", true, None)
            .unwrap_err()
            .status,
        403
    );
    let song = call(queue("start", &stop, batch(&[-12]))).unwrap();
    assert_eq!(song["radioMode"], "smart");
    assert_eq!(
        call(json!({"op":"library","action":"play-list","ids":[-14,-15]})).unwrap()["radioSession"],
        ""
    );
}

#[test]
fn radio_respects_recording_choice_archive_and_feedback() {
    let (_tmp, st) = versions_room();
    let call = |b: Value| st.eng.handle_control(&b, "alice:web", "alice", true, None).unwrap();
    call(choose_version(-3, true));
    call(json!({"op":"library","action":"personal-preference","id":-1,"favorite":true}));
    call(json!({"op":"library","action":"personal-preference","id":-5,"archiveOnly":true}));
    let mut played = event(-1, "old-love", now_secs() - 120 * DAY, 65000);
    played["intent"] = json!("manual");
    call(played);
    for m in ["favorites", "nostalgia"] {
        let res = call(radio(m));
        assert_eq!(shelf(&res, "tracks"), [-3]);
        assert_eq!(res["tracks"][0]["recBucket"], "rediscover");
        assert_eq!(res["tracks"][0]["recSection"], "radio");
        assert_eq!(res["tracks"][0]["recBatch"], res["batchId"]);
        assert!(res["tracks"][0]["reason"].as_str().unwrap().contains("120"));
    }
    let mut req = radio("favorites");
    req["excludeIds"] = json!([-2]);
    assert_eq!(call(req)["tracks"], json!([]));
    let mut req = radio("gems");
    let mut used = vec![];
    for _ in 0..12 {
        req["excludeIds"] = json!(used);
        let got = call(req.clone());
        for id in shelf(&got, "tracks") {
            assert!(![-1, -2, -3, -5].contains(&id));
            assert!(!used.contains(&id));
            used.push(id);
        }
    }
    assert!(used.len() > 30);
    assert_eq!(call(req)["tracks"], json!([]));
    let mut hid = radio("hifi");
    hid["excludeIds"] = json!((-50..=-1).filter(|i| *i < -3 && *i != -5).collect::<Vec<_>>());
    assert_eq!(shelf(&call(hid), "tracks"), [-3]);
}

#[test]
fn session_adapts_without_persisting_an_implicit_preference() {
    let (_tmp, st) = recommendations_room();
    let call = |b: Value| st.eng.handle_control(&b, "alice:web", "alice", true, None).unwrap();
    let old = call(home());
    let mut req = radio("smart");
    req["seedId"] = json!(-1);
    req["steer"] = json!("more");
    let similar = call(req.clone());
    assert!(shelf(&similar, "tracks")[0] >= -8);
    req["steer"] = json!("switch");
    assert!(shelf(&call(req.clone()), "tracks").iter().all(|&id| id < -8));
    req["steer"] = json!("");
    req["skipIds"] = json!([-1, -4]);
    assert!(shelf(&call(req.clone()), "tracks").iter().all(|&id| id < -8));
    req["skipIds"] = json!([]);
    req["boostIds"] = json!([-5]);
    assert!(shelf(&call(req.clone()), "tracks")[0] >= -8);
    assert_eq!(call(home())["personalRevision"], old["personalRevision"]);
    assert_eq!(
        call(json!({"op":"library","action":"personal-profile"}))["profile"]["stats"]["recommended"],
        0
    );
    let batch = call(radio("smart"));
    let first = &batch["tracks"][0];
    let mut e = event(first["id"].as_i64().unwrap(), "radio-play", now_secs() - 60, 45000);
    e["intent"] = json!("auto");
    for k in ["recBatch", "recBucket", "recSection"] {
        e[k] = first[k].clone();
    }
    call(e.clone());
    call(e);
    assert_eq!(
        call(json!({"op":"library","action":"personal-profile"}))["profile"]["stats"]["recommended"],
        1
    );
}

#[test]
fn works_stay_ordered_even_on_station_change_or_stop() {
    let (_tmp, st) = room();
    {
        let db = st.eng.store.db();
        db.execute("UPDATE sources SET library_type='classical' WHERE id='local-test'", [])
            .unwrap();
        db.execute("DELETE FROM source_tracks WHERE id < -8", []).unwrap();
        for i in 1..=8 {
            let meta = json!({"title":format!("Variations in C, Op. 19: Variation {i}"),"album":"Winter Concert",
        "work":"Variations in C, Op. 19","part":format!("Variation {i}"),"duration":180,"artist":"Example Quartet",
        "composer":"Ludwig van Beethoven","genre":"Classical","trackNumber":i,"discNumber":1});
            db.execute(
                "UPDATE source_tracks SET meta_json=? WHERE id=?",
                rusqlite::params![meta.to_string(), -i],
            )
            .unwrap();
        }
    }
    st.eng.store.sync_mirror_from_db();
    let call = |b: Value| st.eng.handle_control(&b, "alice:web", "alice", true, None).unwrap();
    let mut request = radio("classical");
    let work = call(request.clone());
    assert_eq!(shelf(&work, "tracks"), [-1, -2, -3, -4, -5, -6, -7, -8]);
    let tracks = work["tracks"].as_array().unwrap();
    assert!(tracks[0]["radioWork"].is_string());
    assert!(tracks
        .iter()
        .all(|t| t["radioWork"] == tracks[0]["radioWork"] && t["classical"] == true));
    call(tune(0, [100, 0, 0], "balanced", "off"));
    call(json!({"op":"library","action":"personal-preference","id":-1,"favorite":true}));
    assert_eq!(
        call(radio("smart"))["tracks"],
        json!([]),
        "a disabled bucket cannot be added through other movements"
    );
    request["excludeIds"] = json!([-6]);
    assert_eq!(call(request)["tracks"], json!([]));
    let initial = st.eng.build_state(false, "alice:web", "alice");
    let playing = call(queue("start", &initial, work["tracks"].clone()));
    let stopped = call(queue("stop", &playing, json!([])));
    assert_eq!(shelf(&stopped, "queue"), shelf(&work, "tracks"));
    call(json!({"op":"library","action":"personal-preference","id":-4,"disliked":true}));
    assert_eq!(call(radio("classical"))["tracks"], json!([]));
}

#[test]
fn radio_uses_mix_caps_and_fails_closed_for_malformed_hints() {
    let (_tmp, st) = room();
    let call = |b: Value| st.eng.handle_control(&b, "alice:web", "alice", true, None);
    call(tune(0, [100, 0, 0], "balanced", "off")).unwrap();
    call(json!({"op":"library","action":"personal-preference","id":-4,"favorite":true})).unwrap();
    let mut request = radio("smart");
    request["steer"] = json!("explore");
    assert_eq!(shelf(&call(request.clone()).unwrap(), "tracks"), [-4]);
    request["skipIds"] = json!(vec![-1; 13]);
    assert_eq!(call(request.clone()).unwrap_err().status, 400);
    request["skipIds"] = json!([42]);
    assert_eq!(call(request.clone()).unwrap_err().status, 400);
    request["skipIds"] = json!([]);
    request["excludeIds"] = json!(vec![-1; 513]);
    assert_eq!(call(request).unwrap_err().status, 400);
    assert_eq!(call(radio("unknown")).unwrap_err().status, 400);
}

#[test]
fn stopped_radio_does_not_wake_legacy_auto_dj() {
    let (_tmp, st) = room();
    let call = |b: Value| st.eng.handle_control(&b, "alice:web", "alice", true, None).unwrap();
    let initial = st.eng.build_state(false, "alice:web", "alice");
    let started = call(queue("start", &initial, batch(&[-1, -2, -3])));
    let empty = call(queue("replace", &started, json!([])));
    assert_eq!(shelf(&empty, "queue"), [-1]);
    assert_eq!(empty["radioSession"], started["radioSession"]);
    call(queue("stop", &empty, json!([])));
    let ended = call(json!({"op":"client-sync","trackId":-1,"playing":false,"ended":true}));
    assert_eq!(ended["playing"], false);
    assert_eq!(ended["queueTotal"], 1);
}

#[test]
fn night_station_uses_the_listening_timezone() {
    let (_tmp, st) = room();
    let call = |b: Value| st.eng.handle_control(&b, "alice:web", "alice", true, None).unwrap();
    let base = (now_secs() / DAY - 4) * DAY + 15 * 3600;
    for i in 0..3 {
        for (id, offset) in [(-1, 480), (-3, 0)] {
            let mut e = event(id, &format!("night-{id}-{i}"), base + i * DAY, 80000);
            e["intent"] = json!("manual");
            e["utcOffset"] = json!(offset);
            call(e);
        }
    }
    let night = call(radio("night"));
    assert_eq!(night["tracks"][0]["id"], -1);
    assert!(night["tracks"][0]["reason"].as_str().unwrap().contains("3 个夜晚"));
    assert!(contains(&call(home()), "night", -1));
    assert!(!contains(&call(home()), "night", -3));
}
