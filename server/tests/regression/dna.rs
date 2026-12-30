use super::*;
use listening_room_server::util::{now_ms, sha256_hex};
fn profile() -> Value {
    json!({"op":"library","action":"personal-profile"})
}
fn measured(st: &AppState, id: i64, warmth: i64, texture: i64) {
    let store = &st.eng.store;
    let entry = store.mirror_entry().unwrap();
    let t = entry.track(id).unwrap();
    let key = sha256_hex(
        json!([
            t.title.to_lowercase(),
            t.artist.to_lowercase(),
            t.album.to_lowercase(),
            t.duration,
            t.disc_number,
            t.track_number,
            t.sample_rate,
            t.bit_depth,
            "",
            "",
            ""
        ])
        .to_string(),
    );
    let feature = json!({"v":1,"warmth":warmth,"clarity":51,"texture":texture,"attack":37,"variation":40,"vocals":0,"instrument":0,"mood":0});
    store
        .db()
        .execute(
            "INSERT INTO dna_features VALUES(?,?,?,1)",
            rusqlite::params![key, feature.to_string(), now_ms()],
        )
        .unwrap();
}
fn listen(id: i64, at: i64, rec: bool, skip: bool) -> Value {
    let mut e = event(id, &format!("p{}-{}", -id, at), at, if skip { 650 } else { 90000 });
    e["intent"] = json!("manual");
    if rec {
        e["recSection"] = json!("radio");
        e["recBucket"] = json!("explore");
        e["recBatch"] = json!("batch1");
    }
    if skip {
        e["endReason"] = json!("skip")
    }
    e
}
#[test]
fn groups_follow_account_history_and_all_five_shelves_require_evidence() {
    let (_tmp, st) = room();
    let call = |body: Value| st.eng.handle_control(&body, "alice:web", "alice", true, None).unwrap();
    let now = now_secs();
    st.eng
        .store
        .db()
        .execute(
            "UPDATE track_arrivals SET added_at=? WHERE track_id BETWEEN -24 AND -8",
            [now - 65 * DAY],
        )
        .unwrap();
    for i in 1..=25 {
        measured(&st, -i, if i < 20 { 77 } else { 15 }, 65);
    }
    assert!(shelf(&call(home()), "potential").is_empty());
    for day in [314, 240, 183] {
        call(listen(-1, now - day * DAY, false, false));
    }
    call(listen(-3, now - 20 * DAY, false, false));
    call(listen(-4, now - DAY, false, false));
    let h = call(home());
    assert_eq!(h["dnaSupported"], true);
    assert_eq!(shelf(&h, "potential").len(), 5);
    assert!(shelf(&h, "missed").iter().all(|&id| (-24..=-8).contains(&id)));
    assert!(contains(&h, "missed", -11));
    assert_eq!(shelf(&h, "years"), [-1]);
    assert_eq!(shelf(&h, "secondChance"), [-3]);
    assert!(contains(&h, "newVoices", -6));
    assert_eq!(h["potential"][0]["recSection"], "forYou");
    assert!(h["potential"][0]["enhanced"]["tags"].is_array());
    assert!(h.get("dnaGroup").is_none());
    let p = call(profile());
    let g = &p["dna"]["groups"][0];
    assert_eq!(g["days"], 5);
    let id = &g["key"];
    let section = json!({"op":"library","action":"personal-home","section":"dnaGroup","dnaKey":id});
    assert_eq!(shelf(&call(section.clone()), "tracks").len(), 19);
    assert!(st.eng.handle_control(&section, "bob:web", "bob", true, None).is_err());
    let station = call(json!({"op":"library","action":"personal-radio","mode":"smart","dnaKey":id,"excludeIds":[-5]}));
    let ids = shelf(&station, "tracks");
    assert!(!ids.is_empty() && ids.iter().all(|&id| id != -5 && (-19..=-1).contains(&id)));
    let mute = call(json!({"op":"library","action":"personal-profile","edit":"dna","dnaKey":id,"signal":"mute"}));
    assert!(mute["dna"]["groups"].as_array().unwrap().is_empty());
    let vote = &mute["dna"]["feedback"][0];
    assert!(vote["label"].as_str().unwrap().contains(g["label"].as_str().unwrap()));
    let undo = json!({"op":"library","action":"personal-profile","edit":"undoDna","key":vote["key"],"version":vote["version"]});
    assert_eq!(call(undo.clone())["dna"], p["dna"]);
    assert_eq!(
        st.eng
            .handle_control(&undo, "alice:web", "alice", true, None)
            .unwrap_err()
            .status,
        409
    );
    assert_eq!(
        call(json!({"op":"library","action":"personal-profile","edit":"reset"}))["dna"]["groups"],
        json!([])
    );
}
#[test]
fn feedback_adjusts_actual_ranking_and_conserves_ratios() {
    let (_tmp, st) = room();
    let call = |body: Value| st.eng.handle_control(&body, "alice:web", "alice", true, None).unwrap();
    let now = now_secs();
    // Prior choices establish a warm, dense timbre. New discoveries with
    // similar warmth do well, but those with texture alone are skipped.
    measured(&st, -1, 77, 70);
    call(listen(-1, now - 45 * DAY, false, false));
    for i in 2..=11 {
        let skip = i >= 7;
        measured(&st, -i, if skip { 12 } else { 77 }, if skip { 70 } else { 13 });
        let mut play = listen(-i, now - 10 * DAY + i * 180, true, skip);
        if !skip {
            play["intent"] = json!("auto")
        }
        call(play);
        if !skip {
            call(listen(-i, now - 9 * DAY + i * 200, false, false));
        }
    }
    let p = call(profile());
    let m = &p["dna"]["metrics"];
    assert_eq!(m["quickSkips"], 5);
    assert_eq!(m["fivePlays"], 1);
    assert_eq!(m["replays"], 5);
    let w = p["dna"]["weights"].as_array().unwrap();
    assert_eq!(w.iter().map(|r| r["percent"].as_i64().unwrap()).sum::<i64>(), 100);
    assert!(w[5]["percent"].as_i64() > w[5]["base"].as_i64(), "{w:?}");
    assert!(w[6]["percent"].as_i64() < w[6]["base"].as_i64());
    measured(&st, -12, 77, 13);
    measured(&st, -13, 12, 70);
    let ids = shelf(&call(home()), "explore");
    assert!(ids.iter().position(|&x| x == -12).unwrap() < ids.iter().position(|&x| x == -13).unwrap_or(usize::MAX));
    let off = call(json!({"op":"library","action":"personal-profile","edit":"dnaAdaptive","enabled":false}));
    assert!(off["dna"]["weights"]
        .as_array()
        .unwrap()
        .iter()
        .all(|v| v["base"] == v["percent"]));
    let set =
        |mode: &str| call(json!({"op":"library","action":"personal-profile","edit":"dnaExploration","mode":mode}));
    assert_eq!(set("auto")["effectiveMix"]["explore"], 14);
    assert_eq!(set("curious")["effectiveMix"]["explore"], 30);
    assert_eq!(set("steady")["effectiveMix"]["explore"], 10);
    assert_eq!(set("manual")["effectiveMix"]["explore"], 20);
    call(tune(0, [80, 20, 0], "balanced", "balanced"));
    for mode in ["steady", "curious", "auto"] {
        assert_eq!(set(mode)["effectiveMix"]["explore"], 0)
    }
}

#[test]
fn private_sessions_are_ignored_and_old_group_feedback_survives_new_measurements() {
    let (_tmp, st) = room();
    let call = |body: Value| st.eng.handle_control(&body, "alice:web", "alice", true, None).unwrap();
    let now = now_secs();
    let entry = st.eng.store.mirror_entry().unwrap();
    let t = entry.track(-1).unwrap();
    let key = sha256_hex(
        json!([
            t.title.to_lowercase(),
            t.artist.to_lowercase(),
            t.album.to_lowercase(),
            t.duration,
            0,
            0,
            t.sample_rate,
            t.bit_depth,
            "",
            "",
            ""
        ])
        .to_string(),
    );
    let base = json!({"v":1,"bpm":120,"energy":60,"brightness":52,"bass":12,"dynamics":44,"pulse":43,"shape":77});
    st.eng
        .store
        .db()
        .execute(
            "INSERT INTO sound_features VALUES(?,?,?,1)",
            rusqlite::params![key, base.to_string(), now_ms()],
        )
        .unwrap();
    call(listen(-1, now - 10 * DAY, true, false));
    let old = call(profile())["dna"]["groups"][0]["key"].clone();
    assert!(old.as_str().unwrap().starts_with('s'));
    call(json!({"op":"library","action":"personal-profile","edit":"dna","dnaKey":old,"signal":"less"}));
    measured(&st, -1, 35, 45);
    let a = call(profile());
    let groups = a["dna"]["groups"].as_array().unwrap();
    assert!(groups.iter().any(|x| x["key"] == old && x["signal"] == "less"));
    assert!(groups.iter().any(|x| x["key"].as_str().unwrap().starts_with('d')));
    call(learning(0, true));
    let snap = call(profile())["dna"].clone();
    call(listen(-1, now_secs(), true, true));
    call(listen(-1, now_secs() + 2, true, false));
    assert_eq!(call(profile())["dna"], snap);
}

#[test]
fn sustained_drop_in_recent_recommendation_outcomes_restores_defaults() {
    let (_tmp, st) = room();
    let call = |body: Value| st.eng.handle_control(&body, "alice:web", "alice", true, None).unwrap();
    for i in 1..=12 {
        let skip = i > 6;
        call(listen(
            -i,
            now_secs() - if skip { DAY } else { 28 * DAY } - i * 500,
            true,
            skip,
        ));
    }
    let p = call(profile());
    assert!(p["dna"]["status"].as_str().unwrap().contains("回落"));
    assert!(p["dna"]["weights"]
        .as_array()
        .unwrap()
        .iter()
        .all(|w| w["percent"] == w["base"]));
}
