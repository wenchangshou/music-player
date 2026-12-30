// Real API requests exercise the same ranking and correction paths as the three clients.
use super::*;

fn profile() -> Value {
    json!({"op":"library","action":"personal-profile","utcOffset":0})
}
fn feedback(id: i64, signal: &str) -> Value {
    json!({"op":"library","action":"personal-profile","edit":"deep","id":id,"signal":signal,"utcOffset":0})
}
fn play(id: i64, token: &str, at: i64, ms: i64, intent: &str) -> Value {
    let mut v = event(id, token, at, ms);
    v["intent"] = json!(intent);
    v["utcOffset"] = json!(0);
    v
}
fn recommended(id: i64, token: &str, at: i64, ms: i64) -> Value {
    let mut v = play(id, token, at, ms, "auto");
    v["recSection"] = json!("radio");
    v["recBucket"] = json!("explore");
    v["recBatch"] = json!("first");
    v
}
fn undo(v: &Value) -> Value {
    json!({"op":"library","action":"personal-profile","edit":"undoDeep","key":v["key"],"version":v["version"],"utcOffset":0})
}
#[test]
fn thresholds_for_short_standard_and_long_works_agree_in_profile_and_ranking() {
    let (_tmp, st) = room();
    let call = |b: Value| st.eng.handle_control(&b, "alice:web", "alice", true, None).unwrap();
    let now = now_secs();
    st.eng
        .store
        .db()
        .execute(
            "UPDATE source_tracks SET meta_json=json_set(meta_json,'$.duration',1600) WHERE id=-1",
            [],
        )
        .unwrap();
    st.eng.store.sync_mirror_from_db();
    for (id, ms) in [(-1, 119999), (-2, 5999), (-3, 29999)] {
        call(play(id, &format!("start{id}"), now - 200, ms, "search"));
    }
    assert_eq!(call(profile())["profile"]["windows"]["week"]["plays"], 0);
    assert!(shelf(&call(home()), "familiar").is_empty());
    for (id, ms) in [(-1, 120000), (-2, 6000), (-3, 30000)] {
        call(play(id, &format!("start{id}"), now - 200, ms, "search"));
    }
    assert_eq!(call(profile())["profile"]["windows"]["week"]["plays"], 3);
    assert_eq!(shelf(&call(home()), "familiar").len(), 3);
    let mut partial = recommended(-1, "sample", now - 100, 60_000);
    partial["endReason"] = json!("skip");
    call(partial);
    assert_eq!(call(profile())["deep"]["trends"]["current"]["skipped"], 0);
}
#[test]
fn association_requires_distinct_days_and_deliberate_choices_and_changes_from_track() {
    let (_tmp, st) = room();
    let call = |b: Value| st.eng.handle_control(&b, "alice:web", "alice", true, None).unwrap();
    let now = now_secs();
    let mut seed = home();
    seed["seedId"] = json!(-1);
    let baseline = call(seed.clone());
    for (n, d) in [5, 5, 3].iter().enumerate() {
        let at = now - d * DAY + (n as i64) * 500;
        call(play(-1, &format!("from{n}"), at, 90000, "manual"));
        call(play(-3, &format!("to{n}"), at + 100, 90000, "search"));
        if n < 2 {
            assert_eq!(call(profile())["deep"]["links"], json!([]));
        }
    }
    assert_eq!(call(profile())["deep"]["links"][0]["days"], 2);
    let data = call(seed.clone());
    assert!(!contains(&baseline, "fromTrack", -3));
    assert_eq!(data["fromTrack"][0]["id"], -3);
    assert!(data["fromTrack"][0]["reason"].as_str().unwrap().contains("主动"));
    let item = call(feedback(-3, "ignorePlay"));
    assert_eq!(item["deep"]["links"], json!([]));
    assert!(!contains(&call(seed.clone()), "fromTrack", -3));
    let restored = call(undo(&item["deep"]["feedback"][0]));
    assert_eq!(restored["deep"]["links"][0]["days"], 2);
    for d in [2, 1] {
        let at = now - d * DAY;
        call(play(-8, &format!("auto{d}"), at, 90000, "manual"));
        call(play(-7, &format!("middle{d}"), at + 100, 90000, "auto"));
        call(play(-9, &format!("after{d}"), at + 200, 90000, "manual"));
    }
    assert_eq!(call(profile())["deep"]["links"].as_array().unwrap().len(), 1);
}
#[test]
fn trends_dont_claim_existing_hearts_or_double_count_checkpoints_and_cross_period_returns() {
    let (_tmp, st) = room();
    let call = |b: Value| st.eng.handle_control(&b, "alice:web", "alice", true, None).unwrap();
    let now = now_secs();
    call(json!({"op":"profile-sync","favoritesAdd":[-1]}));
    st.eng
        .store
        .db()
        .execute(
            "UPDATE user_favorites SET created_at=? WHERE username='alice'",
            [now - 70 * DAY],
        )
        .unwrap();
    call(recommended(-1, "old", now - 12 * DAY, 50_000));
    call(recommended(-3, "a", now - 8 * DAY, 45_000));
    call(recommended(-3, "a", now - 8 * DAY, 60_000));
    call(recommended(-4, "prev", now - 31 * DAY, 42_000));
    call(play(-4, "returned", now - 29 * DAY, 81_000, "replay"));
    call(json!({"op":"profile-sync","favoritesAdd":[-3]}));
    let mut skip = recommended(-5, "s", now - 2 * DAY, 2000);
    skip["endReason"] = json!("skip");
    call(skip);
    let data = call(profile());
    assert_eq!(data["profile"]["stats"]["liked"], 1);
    let t = &data["deep"]["trends"];
    assert_eq!(
        t["current"],
        json!({"total":3,"accepted":2,"skipped":1,"eligible":2,"replayed":0,"fresh":2,"liked":1})
    );
    assert_eq!(t["previous"]["eligible"], 1);
    assert_eq!(t["previous"]["replayed"], 1);
}
#[test]
fn explicit_rest_groups_editions_without_reordering_hearts_and_stale_undo_is_safe() {
    let (_tmp, st) = versions_room();
    let call = |b: Value| st.eng.handle_control(&b, "alice:web", "alice", true, None).unwrap();
    call(json!({"op":"profile-sync","favoritesAdd":[-1,-20]}));
    call(choose_version(-1, true));
    call(tune(0, [100, 0, 0], "balanced", "off"));
    let data = call(feedback(-2, "later"));
    let old = undo(&data["deep"]["feedback"][0]);
    let current = call(feedback(-2, "tired"));
    let refreshed = call(home());
    assert_eq!(shelf(&refreshed, "mix"), [-20, -1]);
    assert_eq!(refreshed["favoriteIds"].as_array().unwrap().len(), 2);
    assert_eq!(
        st.eng
            .handle_control(&old, "alice:web", "alice", true, None)
            .unwrap_err()
            .status,
        409
    );
    assert_eq!(
        st.eng
            .handle_control(&old, "bob:web", "bob", true, None)
            .unwrap_err()
            .status,
        409
    );
    let rewind = undo(&current["deep"]["feedback"][0]);
    assert_eq!(call(rewind)["deep"]["feedback"], json!([]));
    assert_eq!(call(version_list(-3))["preferredId"], -1);
    call(feedback(-2, "later"));
    st.eng
        .store
        .db()
        .execute(
            "UPDATE user_learning SET updated_at=updated_at-86401000 WHERE subject LIKE 'deep:rest:%'",
            [],
        )
        .unwrap();
    assert_eq!(call(profile())["deep"]["feedback"], json!([]));
}

#[test]
fn one_context_can_change_without_rewriting_the_other_or_the_manual_mix() {
    let (_tmp, st) = room();
    let call = |b: Value| st.eng.handle_control(&b, "alice:web", "alice", true, None).unwrap();
    call(json!({"op":"profile-sync","favoritesAdd":[-1,-3]}));
    call(tune(0, [100, 0, 0], "balanced", "off"));
    let initial = call(home());
    let first = shelf(&initial, "mix")[0];
    let second = shelf(&initial, "mix")[1];
    let mut off_slot = home();
    off_slot["utcOffset"] = json!(720);
    let mut here = home();
    here["utcOffset"] = json!(0);
    let scene = call(feedback(first, "sceneLess"));
    assert!(scene["deep"]["scene"]["enabled"].as_bool().unwrap());
    assert_eq!(shelf(&call(here.clone()), "mix")[0], second);
    assert_eq!(shelf(&call(off_slot), "mix")[0], first);
    let mut settings = profile();
    settings["edit"] = json!("scene");
    settings["enabled"] = json!(false);
    call(settings);
    let disabled = call(here);
    assert_eq!(disabled["scene"]["enabled"], false);
    assert_eq!(disabled["tuning"], initial["tuning"]);
    assert_eq!(shelf(&disabled, "mix")[0], first);
    call(feedback(first, "lessArtist"));
    let result = call(home());
    assert_eq!(shelf(&result, "mix")[0], second);
    assert_eq!(result["favoriteIds"], initial["favoriteIds"]);
    assert_eq!(
        st.eng
            .handle_control(&feedback(first, "unknown"), "alice:web", "alice", true, None)
            .unwrap_err()
            .status,
        400
    );
    let mut reset = profile();
    reset["edit"] = json!("reset");
    let reset = call(reset);
    assert_eq!(reset["deep"]["feedback"], json!([]));
    assert_eq!(reset["deep"]["scene"]["enabled"], false);
    assert_eq!(shelf(&call(home()), "mix")[0], first);
}

#[test]
fn feedback_affects_the_actual_station_and_undo_cannot_cross_accounts() {
    let (_tmp, st) = room();
    let call = |b: Value| st.eng.handle_control(&b, "alice:web", "alice", true, None).unwrap();
    call(json!({"op":"profile-sync","favoritesAdd":[-1,-3]}));
    let station = json!({"op":"library","action":"personal-radio","mode":"favorites","utcOffset":0});
    let item = call(feedback(-1, "more"));
    let first = call(station.clone());
    assert_eq!(first["tracks"][0]["id"], -1);
    assert!(first["tracks"][0]["reason"].as_str().unwrap().contains("多听"));
    call(feedback(-1, "lessArtist"));
    let less = call(station.clone());
    assert_eq!(less["tracks"][0]["id"], -3);
    let undo_request = undo(&item["deep"]["feedback"][0]);
    assert_eq!(
        st.eng
            .handle_control(&undo_request, "alice:web", "alice", true, None)
            .unwrap_err()
            .status,
        409
    );
    let current = call(profile());
    assert_eq!(current["deep"]["feedback"].as_array().unwrap().len(), 1);
    let bob = st.eng.handle_control(&profile(), "bob:web", "bob", true, None).unwrap();
    assert_eq!(bob["deep"]["feedback"], json!([]));
    call(feedback(-3, "tired"));
    assert_eq!(call(station)["tracks"][0]["id"], -1);
    assert_eq!(
        st.eng
            .handle_control(&feedback(-1, "ignorePlay"), "alice:web", "alice", true, None)
            .unwrap_err()
            .status,
        400
    );
}

#[test]
fn ignoring_a_paused_or_cleared_play_never_falls_back_to_earlier_music() {
    let (_tmp, st) = room();
    let call = |b: Value| st.eng.handle_control(&b, "alice:web", "alice", true, None).unwrap();
    let now = now_secs();
    for id in [-1, -3, -4] {
        call(play(id, &format!("kept{id}"), now - 10 * DAY, 85000, "manual"));
        call(play(id, &format!("new{id}"), now - 200, 85000, "manual"));
    }
    st.eng
        .store
        .db()
        .execute("UPDATE play_events SET intent='paused' WHERE play_id='new-1'", [])
        .unwrap();
    st.eng
        .store
        .db()
        .execute("UPDATE play_events SET play_id='' WHERE play_id='new-3'", [])
        .unwrap();
    let reject = |id| {
        assert_eq!(
            st.eng
                .handle_control(&feedback(id, "ignorePlay"), "alice:web", "alice", true, None)
                .unwrap_err()
                .status,
            400
        )
    };
    reject(-1);
    reject(-3);
    let mut clear = profile();
    clear["edit"] = json!("clearWeek");
    call(clear);
    reject(-4);
    let data = call(profile());
    assert_eq!(data["deep"]["feedback"], json!([]));
    assert_eq!(data["profile"]["windows"]["lifetime"]["plays"], 3);
}
