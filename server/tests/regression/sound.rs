use super::*;
use listening_room_server::util::{now_ms, sha256_hex};

fn profile() -> Value {
    json!({"op":"library","action":"personal-profile"})
}
fn edit(id: i64, signal: &str) -> Value {
    json!({"op":"library","action":"personal-profile","edit":"sound","id":id,"signal":signal})
}
fn similar(id: i64, filter: &str) -> Value {
    json!({"op":"library","action":"personal-home","section":"fromTrack","seedId":id,"soundFilter":filter})
}
fn fixture(st: &AppState, id: i64, energy: u8, bpm: u8) {
    let store = &st.eng.store;
    let e = store.mirror_entry().unwrap();
    let t = e.track(id).unwrap();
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
    let value = json!({"v":1,"bpm":bpm,"energy":energy,"brightness":48,"bass":45,"dynamics":40,"pulse":63,"shape":30});
    store
        .db()
        .execute(
            "INSERT INTO sound_features VALUES(?,?,?,1)",
            rusqlite::params![key, value.to_string(), now_ms()],
        )
        .unwrap();
}

#[test]
fn genuinely_similar_song_filters_and_separate_account_corrections() {
    let (_tmp, st) = room();
    let call = |body: Value| st.eng.handle_control(&body, "alice:web", "alice", true, None).unwrap();
    let other = |body: Value| st.eng.handle_control(&body, "bob:mobile", "bob", true, None).unwrap();
    let fail = |body: Value| {
        st.eng
            .handle_control(&body, "alice:web", "alice", true, None)
            .unwrap_err()
            .status
    };
    let before = call(home());
    assert_eq!(fail(edit(-1, "tempo")), 409);
    assert!(call(similar(-1, "all"))["soundFallback"] == true);
    st.eng
        .store
        .db()
        .execute(
            "UPDATE source_tracks SET meta_json=json_set(meta_json,'$.lossless',json('true')) WHERE id=-3",
            [],
        )
        .unwrap();
    st.eng.store.sync_mirror_from_db();
    for (id, energy, bpm) in [(-1, 56, 94), (-2, 57, 94), (-3, 50, 99), (-4, 72, 144)] {
        fixture(&st, id, energy, bpm)
    }
    let list = call(similar(-1, "artist"));
    assert_ne!(before["personalRevision"], list["personalRevision"]);
    assert_eq!(list["seedSound"]["bpm"], 94);
    assert_eq!(list["sound"]["analyzed"], 4);
    assert_eq!(list["tracks"][0]["id"], -2);
    assert_eq!(shelf(&call(similar(-1, "hifi")), "fromTrack"), vec![-3]);
    let mut play = event(-1, "alpha", now_secs() - 200, 90000);
    play["intent"] = json!("manual");
    call(play);
    assert!(contains(&call(home()), "soundGems", -2));
    assert_eq!(other(profile())["sound"]["profiles"], json!([]));
    let mut play = event(-2, "beta", now_secs() - 90, 10000);
    play["intent"] = json!("auto");
    call(play);
    assert!(!contains(&call(similar(-1, "fresh")), "fromTrack", -2));
    assert_eq!(call(profile())["sound"]["profiles"][0]["days"], 1);
    assert_eq!(fail(edit(-1, "not_a_signal")), 400);
    let old = call(edit(-1, "tempo"))["sound"]["feedback"][0].clone();
    call(edit(-1, "fast"));
    assert_eq!(
        fail(
            json!({"op":"library","action":"personal-profile","edit":"undoSound","key":old["key"],"version":old["version"]})
        ),
        409
    );
    assert_eq!(other(profile())["sound"]["feedback"], json!([]));
    assert!(call(edit(-1, "today"))["sound"]["feedback"].as_array().unwrap().len() == 2);
    assert!(!contains(&call(home()), "soundGems", -3));
    st.eng
        .store
        .db()
        .execute(
            "UPDATE user_learning SET updated_at=updated_at-86401000 WHERE subject LIKE 'sound:fb:today:%'",
            [],
        )
        .unwrap();
    assert_eq!(call(profile())["sound"]["feedback"].as_array().unwrap().len(), 1);
    let reset = call(json!({"op":"library","action":"personal-profile","edit":"reset"}));
    assert_eq!(reset["sound"]["feedback"], json!([]));
    assert_eq!(reset["sound"]["profiles"], json!([]));
    assert_eq!(reset["sound"]["analyzed"], 4);
}

#[test]
fn station_moves_from_the_queue_tail_and_preserves_manual_exclusions() {
    let (_tmp, st) = room();
    let call = |body: Value| st.eng.handle_control(&body, "alice:web", "alice", true, None).unwrap();
    for (id, energy) in [(-1, 50), (-2, 40), (-3, 51), (-4, 60), (-5, 70)] {
        fixture(&st, id, energy, 105)
    }
    let station = |mode: &str, tail: i64| {
        call(json!({"op":"library","action":"personal-profile","edit":"transition","mode":mode}));
        let list = call(
            json!({"op":"library","action":"personal-radio","mode":"smart","soundSeedId":-1,"transitionId":tail,"excludeIds":[-3]}),
        );
        let ids = shelf(&list, "tracks");
        assert!(!ids.contains(&tail) && !ids.contains(&-1) && !ids.contains(&-3));
        assert!(list["tracks"][0]["sound"].is_object());
        ids[0]
    };
    for _ in 0..4 {
        assert_eq!(station("rise", -1), -4);
        assert_eq!(station("relax", -1), -2);
        assert_eq!(station("rise", -4), -5);
    }
    assert_eq!(call(profile())["sound"]["transition"], "rise");
}

#[test]
fn analyzer_settings_are_admin_only_and_require_same_origin() {
    let (_tmp, st) = room();
    let admin = st
        .eng
        .auth
        .setup_first_admin("alice", "listener2026", "Web", "127.0.0.1")
        .unwrap();
    st.eng
        .auth
        .upsert_user(
            "bob",
            "listener2026",
            Some("user"),
            Some(&json!({"allowCloudLibrary":true})),
        )
        .unwrap();
    let user = st
        .eng
        .auth
        .login("bob", "listener2026", "Web", "127.0.0.1", "browser", "")
        .unwrap();
    let send = |account: &Value, site: &str, on: bool| {
        let authorization = format!("Bearer {}", account["key"].as_str().unwrap());
        let headers = [
            ("authorization", authorization.as_str()),
            ("content-type", "application/json"),
            ("x-sound-analysis", "1"),
            ("sec-fetch-site", site),
        ];
        reply_json(route(
            &st,
            req(
                Method::POST,
                "/admin/api/sound",
                &[],
                &headers,
                &serde_json::to_vec(&json!({"enabled":on})).unwrap(),
                "127.0.0.1",
            ),
        ))
    };
    assert_eq!(send(&user, "same-origin", true).0, 403);
    assert_eq!(send(&admin, "cross-site", true).0, 403);
    assert_eq!(send(&admin, "same-origin", true).1["enabled"], true);
    assert_eq!(send(&admin, "same-origin", false).1["enabled"], false);
}
