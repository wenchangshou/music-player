use super::*;

fn profile() -> Value {
    json!({"op":"library","action":"personal-profile","utcOffset":480})
}

fn record(id: i64, timestamp: i64, token: &str, ms: i64, source: &str) -> Value {
    let mut e = event(id, token, timestamp, ms);
    e["intent"] = json!("manual");
    e["utcOffset"] = json!(480);
    if !source.is_empty() {
        e["recSection"] = json!("mix");
        e["recBucket"] = json!(source);
        e["recBatch"] = json!("test-home-217");
    }
    e
}

#[test]
fn feedback_tracks_real_skips_returns_and_visible_tracks_per_account() {
    let (_tmp, st) = room();
    let call = |b: Value| st.eng.handle_control(&b, "alice:web", "alice", true, None).unwrap();
    let now = now_secs();
    let seen =
        json!({"op":"library","action":"personal-seen","ids":[-1,-1,-2,-999],"section":"now","batchId":"today_42"});
    assert_eq!(call(seen.clone())["recorded"], 2);
    assert_eq!(call(seen)["recorded"], 0);
    let mut first = record(-1, now - 12 * DAY, "first", 40000, "explore");
    first["intent"] = json!("auto");
    call(first.clone());
    first["playedMs"] = json!(150000);
    call(first);
    let mut skip = record(-2, now - 10 * DAY, "skip", 900, "explore");
    skip["endReason"] = json!("skip");
    assert_eq!(call(skip)["recorded"], true);
    call(record(-1, now - 9 * DAY, "second", 50000, ""));
    call(record(-3, now - DAY, "third", 80000, "familiar"));
    let mut auto = record(-3, now - 100, "fourth", 60000, "");
    auto["intent"] = json!("auto");
    call(auto);
    call(json!({"op":"library","action":"personal-preference","id":-1,"favorite":true}));
    let data = call(profile());
    let stats = &data["profile"]["stats"];
    assert_eq!(stats["seen"], 2);
    assert_eq!(stats["recommended"], 3);
    assert_eq!(stats["eligible"], 2);
    assert_eq!(stats["replayed"], 1);
    assert_eq!(stats["replayRate"], 50);
    assert_eq!(stats["liked"], 1);
    assert_eq!(data["profile"]["discoveries"][0]["id"], -1);
    assert_eq!(data["profile"]["windows"]["week"]["plays"], 2);
    assert_eq!(data["profile"]["windows"]["lifetime"]["plays"], 4);
    let bob = st.eng.handle_control(&profile(), "bob:app", "bob", true, None).unwrap();
    assert_eq!(bob["profile"]["stats"]["seen"], 0);
    assert_eq!(bob["profile"]["windows"]["lifetime"]["plays"], 0);
    let switched = json!({"op":"library","action":"personal-profile","edit":"reset","expectedUsername":"bob"});
    assert_eq!(
        st.eng
            .handle_control(&switched, "alice:web", "alice", true, None)
            .unwrap_err()
            .status,
        409
    );
    assert_eq!(call(profile()), data);
}

#[test]
fn profile_tags_can_be_corrected_and_cleared_without_erasing_history() {
    let (_tmp, st) = room();
    let call = |b: Value| st.eng.handle_control(&b, "alice:desktop", "alice", true, None).unwrap();
    let now = now_secs();
    let raw = json!({"artist":"Aria","title":"声部（粤语版）","album":"Live","year":1998,"genre":"Jazz",
            "composer":"A","conductor":"B","ensemble":"C","performer":"D","duration":180});
    st.eng
        .store
        .db()
        .execute("UPDATE source_tracks SET meta_json=? WHERE id=-1", [raw.to_string()])
        .unwrap();
    st.eng.store.sync_mirror_from_db();
    call(record(-1, now - 100 * DAY, "long", 70000, ""));
    call(record(-1, now - 30 * DAY, "month", 70000, ""));
    call(record(-1, now - DAY, "week", 70000, ""));
    call(json!({"op":"library","action":"personal-preference","id":-1,"favorite":true}));
    let mut edit = profile();
    let initial = call(profile());
    let w = &initial["profile"]["windows"];
    assert_eq!(w["week"]["plays"], 1);
    assert_eq!(w["quarter"]["plays"], 2);
    assert_eq!(w["lifetime"]["plays"], 3);
    for (key, label) in [
        ("artists", "Aria"),
        ("decades", "1990 年代"),
        ("languages", "粤语"),
        ("versions", "现场版"),
        ("composers", "A"),
        ("conductors", "B"),
        ("orchestras", "C"),
        ("performers", "D"),
    ] {
        assert_eq!(w["week"][key][0]["name"], label);
    }
    edit["edit"] = json!("mute");
    edit["dimension"] = json!("artists");
    edit["name"] = json!("Aria");
    let muted = call(edit.clone());
    assert_eq!(muted["profile"]["windows"]["week"]["artists"], json!([]));
    assert_eq!(muted["profile"]["muted"][0]["name"], "Aria");
    edit["edit"] = json!("unmute");
    assert_eq!(call(edit.clone())["profile"], initial["profile"]);
    edit["edit"] = json!("mute");
    call(edit.clone());
    edit["edit"] = json!("clearWeek");
    assert_eq!(call(edit.clone())["profile"]["windows"]["lifetime"]["plays"], 2);
    call(record(-2, now - DAY, "late", 40000, ""));
    assert_eq!(call(profile())["profile"]["windows"]["lifetime"]["plays"], 2);
    edit["edit"] = json!("reset");
    let reset = call(edit);
    assert_eq!(reset["profile"]["windows"]["lifetime"]["plays"], 0);
    assert_eq!(reset["profile"]["muted"], json!([]));
    assert_eq!(call(home())["favoriteIds"], json!([-1]));
    assert_eq!(
        st.eng
            .store
            .db()
            .query_row("SELECT count(*) FROM play_events WHERE username='alice'", [], |r| r
                .get::<_, i64>(0))
            .unwrap(),
        4
    );
}

#[test]
fn smart_mix_never_overwrites_manual_ratios_or_enables_a_disabled_bucket() {
    let (_tmp, st) = room();
    let call = |b: Value| st.eng.handle_control(&b, "alice:web", "alice", true, None).unwrap();
    let now = now_secs();
    let mut edit = tune(0, [60, 0, 40], "balanced", "balanced");
    edit["tuning"]["smartMix"] = json!(true);
    call(edit);
    assert_eq!(call(home())["effectiveMix"]["adaptive"], false);
    for i in 1..=12 {
        let mut evt = record(
            -i,
            now - 9 * DAY,
            &format!("discovery-{i}"),
            if i < 7 { 1000 } else { 75000 },
            if i < 7 { "familiar" } else { "explore" },
        );
        if i < 7 {
            evt["endReason"] = json!("skip");
        }
        call(evt);
        if i >= 7 {
            call(record(-i, now - 8 * DAY, &format!("returned-{i}"), 75000, ""));
        }
    }
    let result = call(home());
    assert_eq!(result["learningSupported"], true);
    assert_eq!(result["tuning"]["explore"], 40);
    let ratio = &result["effectiveMix"];
    assert_eq!(ratio["adaptive"], true);
    assert_eq!(ratio["rediscover"], 0);
    assert!((41..=50).contains(&ratio["explore"].as_i64().unwrap()));
    assert_eq!(
        ratio["familiar"].as_i64().unwrap() + ratio["explore"].as_i64().unwrap(),
        100
    );
    assert_eq!(
        call(tune(1, [45, 15, 40], "balanced", "strong"))["tuning"]["smartMix"],
        true
    );
    let mut off = tune(2, [60, 20, 20], "balanced", "gentle");
    off["tuning"]["smartMix"] = json!(false);
    call(off);
    assert_eq!(call(home())["effectiveMix"]["explore"], 20);
}

#[test]
fn personalized_context_and_pause_are_propagated_safely() {
    let (_tmp, st) = recommendations_room();
    let call = |b: Value| st.eng.handle_control(&b, "alice:mobile", "alice", true, None).unwrap();
    let now = now_secs();
    for i in 1..=2 {
        call(record(-1, now - i * DAY, &format!("heard-{i}"), 80000, ""));
    }
    let out = call(home());
    assert!(contains(&out, "rising", -1));
    assert!(contains(&out, "forYou", -2));
    assert!(contains(&out, "fromTrack", -2));
    assert!(!contains(&out, "fromTrack", -1));
    let first = &out["now"][0];
    assert_eq!(first["recSection"], "now");
    assert_eq!(first["recBatch"], out["batchId"]);
    let result = call(json!({"op":"library","action":"play-list","tracks":[first],"index":0}));
    assert!(
        result.to_string().contains("recBatch"),
        "queue lost recommendation provenance"
    );
    let before = call(profile());
    call(json!({"op":"library","action":"personal-tuning","expectedVersion":0,"pauseLearning":true}));
    call(record(-3, now_secs(), "private", 130000, "explore"));
    let seen = call(json!({"op":"library","action":"personal-seen","ids":[-1],"section":"mix","batchId":"test"}));
    assert_eq!(seen["recorded"], 0);
    assert_eq!(call(profile())["profile"], before["profile"]);
}
