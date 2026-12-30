use super::*;
use listening_room_server::util::now_secs;
use std::collections::HashSet;

const DAY: i64 = 86400;
fn room() -> (TempDir, Arc<AppState>) {
    let tmp = TempDir::new("personal-listening");
    let st = make_state(&tmp);
    let music = tmp.0.join("music");
    std::fs::create_dir_all(&music).unwrap();
    let store = &st.eng.store;
    store
        .save_source(&json!({"id":"local-test","name":"Personal","kind":"local","config":{"path":music}}))
        .unwrap();
    {
        let db = store.db();
        for n in 1..=50 {
            let meta = json!({"title":format!("Title {n}"),"artist":format!("Artist {n}"),"album":"Demo","duration":if n==2 {12}else{200}});
            db.execute(
                "INSERT INTO source_tracks(id,source_id,rel_path,file_name,meta_json,tags_enriched)
                VALUES(?,'local-test',?,'test.flac',?,1)",
                rusqlite::params![-n, format!("{n}.flac"), meta.to_string()],
            )
            .unwrap();
        }
    }
    store.sync_mirror_from_db();
    (tmp, st)
}

fn event(id: i64, play: &str, at: i64, ms: i64) -> Value {
    json!({"op":"listening-stats","action":"record","trackId":id,"playId":play,"playedAt":at,"playedMs":ms,"device":"Android"})
}

fn home() -> Value {
    json!({"op":"library","action":"personal-home"})
}

#[test]
fn shared_login_has_one_private_library_across_web_desktop_and_android() {
    let (_tmp, st) = room();
    let web = st.eng.auth.setup_first_admin("alice", "listener2026", "Web", "127.0.0.1").unwrap();
    let login = |user: &str, platform: &str| {
        st.eng
            .auth
            .login(user, "listener2026", platform, "127.0.0.1", platform, "")
            .unwrap()
    };
    let pc = login("alice", "desktop");
    let phone = login("alice", "android");
    st.eng
        .auth
        .upsert_user("bob", "listener2026", Some("user"), Some(&json!({"allowCloudLibrary":true})))
        .unwrap();
    let bob = login("bob", "web");
    let post = |user: &Value, client: &str, body: Value, expected: u16| {
        let auth = format!("Bearer {}", user["key"].as_str().unwrap());
        let h = [("authorization", auth.as_str()), ("x-client-id", client)];
        let bytes = serde_json::to_vec(&body).unwrap();
        let (code, out) = reply_json(route(&st, req(Method::POST, "/api/control", &[], &h, &bytes, "127.0.0.1")));
        assert_eq!(code, expected, "{out}");
        out
    };
    let browser = |body| post(&web, "first-tab", body, 200);
    let desktop = |body| post(&pc, "desktop", body, 200);
    let mobile = |body| post(&phone, "android", body, 200);
    let other = |body| post(&bob, "second-tab", body, 200);
    let other_revision = other(home())["personalRevision"].clone();
    let playing = browser(json!({"op":"library","action":"play-list","ids":[-1]}));
    let seeked = browser(json!({"op":"client-sync","trackId":-1,"position":145000}));
    assert_eq!(playing["playRevision"], seeked["playRevision"]);
    assert_eq!(mobile(home())["recent"], json!([]), "a selection or seek is not a listen");
    assert_eq!(browser(event(-1, "short", 0, 2300))["recorded"], false);
    assert_eq!(
        browser(json!({"op":"library","action":"personal-preference","id":-1,"favorite":true}))["favorite"],
        true
    );
    let before = mobile(home());
    assert_eq!(before["mix"][0]["id"], -1);
    assert_eq!(before["mix"][0]["classical"], false);
    assert_eq!(
        desktop(json!({"op":"library","action":"personal-home","ifRevision":before["personalRevision"]}))["unchanged"],
        true
    );
    assert_eq!(desktop(json!({"op":"profile-sync"}))["favorites"], json!([-1]));
    let likes = json!({"op":"library","action":"playlist-detail","name":"♥ 我喜欢的音乐"});
    assert_eq!(desktop(likes.clone())["tracks"][0]["favorite"], true);
    assert_eq!(other(likes)["total"], 0);
    let history = json!({"op":"library","action":"history-insights"});
    let now = now_secs();
    for ms in [9_000, 50_000, 30_000] {
        assert_eq!(mobile(event(-1, "first", now, ms))["recorded"], true);
    }
    assert_eq!(desktop(history.clone())["history"]["items"][0]["playedMs"], 50000);
    assert_eq!(desktop(history.clone())["stats"]["totalPlays"], 1);
    assert_eq!(browser(home())["recent"][0]["id"], -1);
    assert_eq!(other(history.clone())["history"]["items"], json!([]));
    assert_eq!(other(home())["mix"], json!([]));
    assert_eq!(other(home())["personalRevision"], other_revision);
    assert_ne!(desktop(home())["personalRevision"], before["personalRevision"]);
    assert_eq!(other(json!({"op":"profile-sync"}))["recent"], json!([]));
    assert_eq!(
        other(json!({"op":"library","action":"quick-search","query":""}))["tracks"],
        json!([])
    );
    post(
        &bob,
        "second-tab",
        json!({"op":"library","action":"personal-preference","id":-1,"favorite":true,"expectedUsername":"alice"}),
        409,
    );
    post(&pc, "desktop", event(-2, "first", now, 40000), 409);
    other(event(-1, "first", now, 99000));
    assert_eq!(browser(json!({"op":"listening-stats"}))["totalSeconds"], 50);
    assert_eq!(other(history)["stats"]["totalSeconds"], 99);

    mobile(json!({"op":"library","action":"personal-preference","id":-1,"archiveOnly":true}));
    let after = desktop(home());
    assert_ne!(before["personalRevision"], after["personalRevision"]);
    assert_eq!(after["archiveIds"], json!([-1]));
    assert_eq!(after["favoriteIds"], json!([]));
    assert_eq!(after["recent"][0]["archiveOnly"], true);
    assert_eq!(after["mix"], json!([]));
    let all = browser(json!({"op":"library","action":"local","category":0,"query":"Title 1"}));
    assert!(all["tracks"]
        .as_array()
        .unwrap()
        .iter()
        .any(|t| t["id"] == -1 && t["archiveOnly"] == true));
    assert_eq!(other(home())["archiveIds"], json!([]));
    assert_eq!(mobile(json!({"op":"profile-sync","favoritesAdd":[-1]}))["archiveIds"], json!([]));
    let smart = json!({"op":"library","action":"smart-playlist-tracks","id":"favorites"});
    assert_eq!(desktop(smart.clone())["tracks"][0]["id"], -1);
    assert_eq!(other(smart)["tracks"], json!([]));
    assert_eq!(
        browser(json!({"op":"library","action":"local-favorite","id":-1,"favorite":false}))["favorite"],
        false
    );
    assert_eq!(mobile(home())["favorites"], json!([]));
}

#[test]
fn mixes_learn_by_day_not_playlist_size_or_repeat_counter() {
    let (_tmp, st) = room();
    let call = |body: Value| st.eng.handle_control(&body, "alice:test", "alice", true, None).unwrap();
    let now = now_secs();
    assert_eq!(call(home())["mix"], json!([]));
    // Older queue snapshots cannot create listens or completion credit.
    call(json!({"op":"profile-sync","history":[{"id":-49,"playedMs":190000,"playedAt":now}]}));
    assert_eq!(call(home())["recent"], json!([]));
    for n in 1..=12 {
        for d in [1, 3, 4] {
            call(event(-n, &format!("{n}-{d}"), now - d * DAY, if n == 2 { 6000 } else { 30000 }));
        }
    }
    for n in 13..=16 {
        for d in [67, 78] {
            call(event(-n, &format!("{n}-{d}"), now - d * DAY, 88000));
        }
    }
    for n in 17..=20 {
        call(json!({"op":"library","action":"personal-preference","id":-n,"favorite":true}));
    }
    for n in 1..=12 {
        call(event(-21, &format!("repeat-{n}"), now, 61000));
    }
    // The default mix now reserves a fifth for discovery. Ask for the
    // familiar + rediscovery mix explicitly to check all 20 known slots.
    let default_mix = call(home());
    assert_eq!(
        default_mix["mix"]
            .as_array()
            .unwrap()
            .iter()
            .filter(|t| t["id"].as_i64().unwrap() < -21)
            .count(),
        4
    );
    call(tune(0, [80, 20, 0], "balanced", "balanced"));
    let mixed = call(home());
    assert_eq!(mixed["counts"]["frequent"], 12);
    assert_eq!(mixed["counts"]["rediscover"], 4);
    assert_eq!(mixed["counts"]["favorites"], 4);
    assert_eq!(mixed["recent"][0]["listenDays"], 1);
    assert_eq!(mixed["frequent"][0]["listenDays"], 3);
    let ids: HashSet<_> = mixed["mix"].as_array().unwrap().iter().map(|t| t["id"].as_i64().unwrap()).collect();
    assert_eq!(ids, (-20i64..=-1).collect::<HashSet<_>>());
    assert_eq!(mixed["mix"], call(home())["mix"]);
    for d in [2, 5] {
        call(event(-1, &format!("interrupted-{d}"), now - d * DAY, 5000));
    }
    // A short session by itself could have ended because of a network interruption.
    assert_eq!(call(home())["counts"]["frequent"], 12);
    for d in [2,5] {
        let mut skip=event(-1,&format!("skip-{d}"),now-d*DAY, 5000);
        skip["endReason"]=json!("skip");
        call(skip);
    }
    assert_eq!(call(home())["counts"]["frequent"], 11);
    call(json!({"op":"profile-sync","favoritesAdd":(-50..=-1).collect::<Vec<_>>()}));
    let page = call(json!({"op":"library","action":"personal-home","section":"favorites","offset":30,"limit":30}));
    assert_eq!(page["total"], 50);
    assert_eq!(page["favorites"].as_array().unwrap().len(), 30);
    assert_eq!(page["tracks"].as_array().unwrap().len(), 20);
    let mut all: HashSet<_> = HashSet::new();
    for t in page["favorites"]
        .as_array()
        .unwrap()
        .iter()
        .chain(page["tracks"].as_array().unwrap())
    {
        assert!(all.insert(t["id"].as_i64().unwrap()));
    }
    assert_eq!(all.len(), 50);
}

#[test]
fn upgrade_imports_legacy_hearts_once_only_with_a_unique_owner() {
    for single in [true, false] {
        let (tmp, st) = room();
        st.eng.auth.setup_first_admin("alice", "listener2026", "Web", "127.0.0.1").unwrap();
        if !single {
            st.eng.auth.upsert_user("bob", "listener2026", Some("user"), None).unwrap();
        }
        st.eng
            .store
            .db()
            .execute_batch(
                "DELETE FROM kv_store WHERE key='personal_likes_migrated_v1';
             UPDATE source_tracks SET favorite=1 WHERE id=-1;",
            )
            .unwrap();
        drop(st);
        let st = make_state(&tmp);
        let alice = |body: Value| st.eng.handle_control(&body, "alice:test", "alice", true, None).unwrap();
        assert_eq!(alice(home())["favoriteIds"], if single { json!([-1]) } else { json!([]) });
        if !single {
            let bob = st.eng.handle_control(&home(), "bob:test", "bob", true, None).unwrap();
            assert_eq!(bob["favoriteIds"], json!([]));
        }
        alice(json!({"op":"library","action":"personal-preference","id":-1,"favorite":false}));
        alice(json!({"op":"library","action":"personal-preference","id":-2,"archiveOnly":true}));
        alice(json!({"op":"library","action":"personal-preference","id":-3,"favorite":true}));
        let backup = st.eng.store.export_user_backup();
        drop(st);
        let st = make_state(&tmp);
        let after = st.eng.handle_control(&home(), "alice:test", "alice", true, None).unwrap();
        assert_eq!(after["favoriteIds"], json!([-3]));
        assert_eq!(after["archiveIds"], json!([-2]));
        let (_fresh, restored) = room();
        restored.eng.store.import_user_backup(&backup);
        let restored_home = restored.eng.handle_control(&home(), "alice:test", "alice", true, None).unwrap();
        assert_eq!(restored_home["favoriteIds"], json!([-3]));
        assert_eq!(restored_home["archiveIds"], json!([-2]));
    }
}

#[test]
fn archived_music_stays_searchable_but_never_refills_the_queue() {
    let (_tmp, st) = room();
    let call = |body: Value| st.eng.handle_control(&body, "alice:test", "alice", true, None).unwrap();
    for id in -50..=-1 {
        call(json!({"op":"library","action":"personal-preference","id":id,"archiveOnly":true}));
    }
    let local = call(json!({"op":"library","action":"local","query":"Title 50"}));
    assert_eq!(local["tracks"][0]["id"], -50);
    assert_eq!(local["tracks"][0]["archiveOnly"], true);
    let discover = call(json!({"op":"library","action":"home-discover"}));
    assert_eq!(discover["libraryStats"]["tracks"], 50);
    assert_eq!(discover["unplayedAlbums"], json!([]));
    assert_eq!(discover["recentAlbums"], json!([]));
    call(json!({"op":"library","action":"play-list","ids":[-1]}));
    let ended = call(json!({"op":"client-sync","trackId":-1,"ended":true}));
    assert_eq!(ended["playing"], false);
    assert_eq!(ended["queueTotal"], 1);
    call(json!({"op":"library","action":"personal-preference","id":-50,"archiveOnly":false}));
    call(json!({"op":"library","action":"play-list","ids":[-1]}));
    let resumed = call(json!({"op":"client-sync","trackId":-1,"ended":true}));
    assert_eq!(resumed["nowPlaying"]["id"], -50);
    assert_eq!(resumed["queueTotal"], 2);
}

fn recommendations_room() -> (TempDir, Arc<AppState>) {
    let (tmp, st) = room();
    {
        let db = st.eng.store.db();
        // Repeated album names with different credits, plus a release whose
        // individual performers differ but whose album artist is identical.
        for (id, artist, credit, album, n) in [
            (-1, "North", "Duo", "Same name", 2),
            (-2, "South", "Duo", "Same name", 1),
            (-3, "North", "North", "Same name", 1),
            (-4, "South", "South", "Single", 1),
            (-5, "East", "East", "Earlier", 2),
            (-6, "East", "East", "Earlier", 1),
            (-7, "East", "East", "Other", 1),
            (-8, "", "", "", 1),
        ] {
            db.execute(
                "UPDATE source_tracks SET meta_json=?1 WHERE id=?2",
                rusqlite::params![
                    json!({"title":format!("Test {id}"),"artist":artist,"albumArtist":credit,"album":album,"duration":200,
                  "trackNumber":n,"genre":"Jazz","sampleRate":96000,"bitDepth":24})
                    .to_string(),
                    id
                ],
            )
            .unwrap();
        }
        db.execute("UPDATE track_arrivals SET added_at=1 WHERE track_id=-4", []).unwrap();
    }
    st.eng.store.sync_mirror_from_db();
    (tmp, st)
}

fn contains(data: &Value, name: &str, id: i64) -> bool {
    data[name].as_array().unwrap().iter().any(|t| t["id"] == id)
}

#[test]
fn learning_prioritizes_selections_over_passive_loops_and_explains_its_discoveries() {
    let (_tmp, st) = recommendations_room();
    let call = |body: Value| st.eng.handle_control(&body, "alice:here", "alice", true, None).unwrap();
    let cold = call(home());
    assert!(cold["mix"].as_array().unwrap().is_empty());
    assert!(cold["familiar"].as_array().unwrap().is_empty());
    assert_eq!(cold["explore"].as_array().unwrap().len(), 30);
    let now = now_secs();
    for day in [2, 4] {
        for (i, intent, ms) in [(-1, "search", 198000), (-3, "auto", 200000), (-9, "manual", 40000)] {
            let mut v = event(i, &format!("event-{i}-{day}"), now - day * DAY, ms);
            v["intent"] = json!(intent);
            call(v);
        }
    }
    for n in 1..=14 {
        let mut v = event(-3, &format!("loop-{n}"), now - 2 * DAY, 200000);
        v["intent"] = json!("auto");
        call(v);
    }
    // One old album, with its first track never played.
    for d in [80, 90] {
        call(event(-5, &format!("old-{d}"), now - d * DAY, 180000));
    }
    let data = call(home());
    assert_eq!(data["frequent"][0]["id"], -1);
    assert_eq!(data["frequent"][1]["id"], -9);
    assert!(contains(&data, "repeat", -1));
    assert!(!contains(&data, "repeat", -3));
    assert!(contains(&data, "gems", -2));
    assert!(contains(&data, "newPicks", -2));
    assert!(!contains(&data, "newPicks", -4));
    assert!(contains(&data, "hifi", -1));
    assert_eq!(data["oldAlbums"][0]["id"], -6);
    assert_eq!(data["oldAlbums"][1]["id"], -5);
    assert!(contains(&data, "rediscover", -5));
    assert!(!contains(&data, "explore", -1));
    assert!(!contains(&data, "familiar", -2));
    assert!(data["daily"]
        .as_array()
        .unwrap()
        .iter()
        .all(|t| !t["reason"].as_str().unwrap().is_empty()));
    assert_eq!(data["daily"], call(home())["daily"]);
    let page = call(json!({"op":"library","action":"personal-home","section":"daily","offset":1,"limit":2}));
    assert_eq!(page["tracks"][0], data["daily"][1]);
    let mut late = event(-10, "night", now - 2 * DAY, 40000);
    let at: i64 = st
        .eng
        .store
        .db()
        .query_row(
            "SELECT unixepoch(date('now','localtime','-3 days') || ' 23:15:00','utc')",
            [],
            |r| r.get(0),
        )
        .unwrap();
    late["playedAt"] = json!(at);
    late["intent"] = json!("manual");
    call(late);
    assert!(contains(&call(home()), "night", -10));
}

#[test]
fn cross_device_feedback_is_reversible_private_and_batch_changes_are_atomic() {
    let (_tmp, st) = recommendations_room();
    let post = |name: &str, body: Value| st.eng.handle_control(&body, &format!("{name}:one"), name, true, None);
    let alice = |body: Value| post("alice", body).unwrap();
    let edit = |id: i64, changes: Value| {
        let mut v = json!({"op":"library","action":"personal-preference","id":id});
        v.as_object_mut().unwrap().extend(changes.as_object().unwrap().clone());
        v
    };
    let web = || st.eng.handle_control(&home(), "alice:two", "alice", true, None).unwrap();
    let bob = post("bob", home()).unwrap();
    alice(edit(-1, json!({"favorite":true})));
    let before = web();
    let snoozed = alice(edit(-1, json!({"snoozeDays":30})));
    let expiry = snoozed["snoozedUntil"].as_i64().unwrap();
    assert!((expiry - now_secs() - 30 * DAY).abs() < 4);
    assert_eq!(alice(edit(-1, json!({"snoozeDays":30})))["snoozedUntil"], expiry);
    let paused = web();
    assert_ne!(before["personalRevision"], paused["personalRevision"]);
    assert!(!contains(&paused, "mix", -1));
    assert!(contains(&paused, "favorites", -1));
    assert!(contains(&paused, "excluded", -1));
    assert_eq!(alice(json!({"op":"profile-sync"}))["snoozedUntil"]["-1"], expiry);
    alice(edit(-1, json!({"snoozeDays":0})));
    assert!(contains(&web(), "mix", -1));
    alice(edit(-1, json!({"similar":true})));
    alice(edit(-1, json!({"artistMuted":true})));
    let muted = web();
    assert!(contains(&muted, "excluded", -3));
    assert!(contains(&muted, "excluded", -1));
    assert!(!contains(&muted, "excluded", -2));
    assert_eq!(post("bob", home()).unwrap()["personalRevision"], bob["personalRevision"]);
    assert_eq!(post("bob", home()).unwrap()["excluded"], json!([]));
    alice(edit(-3, json!({"artistMuted":false})));
    assert!(web()["excluded"].as_array().unwrap().is_empty());
    let dislike = alice(edit(-1, json!({"disliked":true})));
    assert_eq!(dislike["favorite"], false);
    assert_eq!(dislike["similar"], false);
    assert_eq!(alice(edit(-1, json!({"favorite":true})))["disliked"], false);
    let denied = json!({"allowCloudLibrary":false});
    assert!(st
        .eng
        .handle_control(
            &edit(-1, json!({"disliked":true})),
            "alice:denied",
            "alice",
            false,
            denied.as_object()
        )
        .is_err());
    for invalid in [
        json!({"archiveOnly":true,"ids":[-1,-999]}),
        json!({"archiveOnly":true,"ids":[-1,3]}),
        json!({"snoozeDays":29}),
        json!({"disliked":true,"scope":"album"}),
        json!({"archiveOnly":true,"favorite":false}),
    ] {
        assert!(post("alice", edit(-1, invalid)).is_err());
    }
    assert!(contains(&web(), "favorites", -1));
    assert!(post("alice", edit(-8, json!({"archiveOnly":true,"scope":"album"}))).is_err());
    let batch = alice(edit(-1, json!({"archiveOnly":true,"scope":"album"})));
    assert_eq!(batch["affected"], 2);
    let data = web();
    assert!(contains(&data, "excluded", -1) && contains(&data, "excluded", -2));
    assert!(!contains(&data, "excluded", -3));
    assert!(data["favorites"].as_array().unwrap().is_empty());
    assert_eq!(alice(edit(-1, json!({"archiveOnly":false,"ids":[-1,-2,-2]})))["affected"], 2);
    assert_eq!(web()["excluded"], json!([]));
    alice(edit(-1, json!({"snoozeDays":30})));
    alice(edit(-2, json!({"disliked":true})));
    alice(edit(-4, json!({"similar":true})));
    alice(edit(-5, json!({"artistMuted":true})));
    let backup = st.eng.store.export_user_backup();
    let (_tmp2, st2) = recommendations_room();
    st2.eng.store.import_user_backup(&backup);
    let restored = st2.eng.handle_control(&home(), "alice:next", "alice", true, None).unwrap();
    for id in [-1, -2, -5, -6, -7] {
        assert!(contains(&restored, "excluded", id));
        for name in [
            "mix",
            "familiar",
            "explore",
            "daily",
            "gems",
            "newPicks",
            "oldAlbums",
            "night",
            "repeat",
            "hifi",
        ] {
            assert!(!contains(&restored, name, id), "{name} contained excluded track {id}");
        }
    }
    assert_eq!(restored["similarIds"], json!([-4]));
    st2.eng
        .store
        .db()
        .execute("UPDATE user_music_feedback SET value=1 WHERE kind='snooze'", [])
        .unwrap();
    let expired = st2.eng.handle_control(&home(), "alice:next", "alice", true, None).unwrap();
    assert!(!contains(&expired, "excluded", -1));
}

#[test]
fn transport_reports_intent_and_late_completion_is_idempotent() {
    let (_tmp, st) = room();
    let call = |body: Value| st.eng.handle_control(&body, "alice:test", "alice", true, None).unwrap();
    let choose = |intent: &str| call(json!({"op":"library","action":"play-list","ids":[-1,-2],"intent":intent}));
    assert_eq!(choose("search")["playIntent"], "search");
    assert_eq!(choose("manual")["playIntent"], "replay");
    assert_eq!(call(json!({"op":"client-sync","trackId":-1,"ended":true}))["playIntent"], "auto");
    assert_eq!(choose("manual")["playIntent"], "manual");
    assert_eq!(choose("auto")["playIntent"], "auto");
    assert_eq!(call(home())["recent"], json!([]));
    let mut first = event(-1, "one", now_secs(), 165000);
    first["intent"] = json!("search");
    call(first.clone());
    first["ended"] = json!(true);
    call(first.clone());
    first["ended"] = json!(false);
    first["intent"] = json!("auto");
    first["playedMs"] = json!(3000);
    call(first);
    let r: (String, bool, i64, i64) = st
        .eng
        .store
        .db()
        .query_row(
            "SELECT intent,ended,played_ms,COUNT(*) FROM play_events WHERE username='alice'",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .unwrap();
    assert_eq!(r, ("search".into(), true, 165000, 1));
}

#[test]
fn restarting_a_station_avoids_just_played_music_and_never_rewrites_manual_lists() {
    let (_tmp, st) = recommendations_room();
    let call = |body: Value| st.eng.handle_control(&body, "alice:test", "alice", true, None).unwrap();
    call(json!({"op":"profile-sync","favoritesAdd":[-1,-3,-5,-6,-7,-9,-10,-11,-12,-13]}));
    let first = call(home());
    let id = first["mix"][0]["id"].as_i64().unwrap();
    let mut evt = event(id, "one-play", now_secs(), 65000);
    evt["intent"] = json!("manual");
    call(evt);
    let after = call(home());
    for section in ["familiar", "mix", "daily"] {
        assert_ne!(after[section][0]["id"], id);
    }
    assert_eq!(first["favoriteIds"], after["favoriteIds"]);
    assert_eq!(after["recent"][0]["id"], id);
    assert!(
        after["mix"]
            .as_array()
            .unwrap()
            .iter()
            .filter(|t| !t["favorite"].as_bool().unwrap())
            .count()
            <= 2
    );
    // A startup revision that observes an active snooze must become invalid
    // even when no device writes again after it expires.
    st.eng
        .store
        .db()
        .execute(
            "INSERT INTO user_music_feedback(username,kind,subject,value) VALUES ('alice','snooze','-1',?)",
            [now_secs() + 2],
        )
        .unwrap();
    let snoozed = call(home());
    assert!(contains(&snoozed, "excluded", -1));
    let check = json!({"op":"library","action":"personal-home","ifRevision":snoozed["personalRevision"]});
    assert_eq!(call(check.clone())["unchanged"], true);
    std::thread::sleep(std::time::Duration::from_millis(2100));
    let expired = call(check);
    assert_ne!(expired["personalRevision"], snoozed["personalRevision"]);
    assert!(expired["excluded"].as_array().unwrap().is_empty());
    assert!(contains(&expired, "familiar", -1));
}

fn versions_room() -> (TempDir, Arc<AppState>) {
    let (tmp, st) = room();
    {
        let db = st.eng.store.db();
        for (id, title, artist, album, duration, isrc) in [
            (-1, "Blue Horizon", "Mira", "Original", 200, "USAAA2400001"),
            (-2, "Blue Horizon", "Mira", "Studio Deluxe", 201, ""),
            (-3, "Blue Horizon (2024 Remaster)", "Mira", "Reissue", 199, "US-AAA-24-00001"),
            (-4, "Blue Horizon (Live)", "Mira", "Live", 200, ""),
            (-5, "Blue Horizon", "Mira", "Live at Leeds", 200, ""),
            (-6, "Blue Horizon", "Mira", "Rerelease", 243, ""),
            (-7, "Blue Horizon", "Another Singer", "Covers", 200, ""),
            (-8, "Blue Horizon (Acoustic)", "Mira", "Acoustic", 200, ""),
            (-9, "Blue Horizon (Radio Edit)", "Mira", "Remixes", 200, ""),
            (-10, "Blue Horizon", "Mira", "No duration", 0, ""),
            (-11, "Soft Shadow", "June", "First", 205, "USABC1100001"),
            (-12, "Soft Shadow", "June", "Second", 205, "USABC1100002"),
            (-13, "Soft Shadow", "June", "Third", 205, ""),
            (-14, "Four Dances", "Soloist", "One", 121, ""),
            (-15, "Four Dances", "Soloist", "Two", 121, ""),
            (-16, "流星", "小雨", "春天", 180, ""),
            (-17, "流星（重制版）", "小雨", "夏天", 180, ""),
            (-18, "流星（现场版）", "小雨", "现场", 180, ""),
            (-19, "Cloud", "Singer", "East", 200, ""),
            (-20, "Cloud", "Someone", "West", 201, ""),
            (-21, "Cloudy", "Artist", "West", 201, ""),
            (-22, "Distant", "Cloud", "South", 201, ""),
            (-23, "Wind", "", "Album", 201, ""),
            (-24, "Wind", "", "Single", 201, ""),
        ] {
            let mut meta = json!({"title":title,"artist":artist,"album":album,"duration":duration,"isrc":isrc,
                "bitDepth":if id == -2 {24}else{16},"sampleRate":if id== -2 {96000}else{44100},"lossless":true});
            if id == -14 || id == -15 {
                meta["work"] = json!("Dance");
                meta["conductor"] = json!("A");
            }
            db.execute(
                "UPDATE source_tracks SET meta_json=?1 WHERE id=?2",
                rusqlite::params![meta.to_string(), id],
            )
            .unwrap();
        }
    }
    st.eng.store.sync_mirror_from_db();
    (tmp, st)
}

fn version_list(id: i64) -> Value {
    json!({"op":"library","action":"track-versions","id":id})
}
fn choose_version(id: i64, preferred: bool) -> Value {
    json!({"op":"library","action":"preferred-version","id":id,"preferred":preferred})
}
fn search_version(query: &str) -> Value {
    json!({"op":"library","action":"local","query":query,"groupVersions":true,"category":0})
}

fn blue_horizon_representative(data: &Value) -> i64 {
    let versions = data["tracks"]
        .as_array()
        .unwrap()
        .iter()
        .filter_map(|track| track["id"].as_i64())
        .filter(|id| (-3..=-1).contains(id))
        .collect::<Vec<_>>();
    assert_eq!(versions.len(), 1);
    versions[0]
}

#[test]
fn distinct_takes_ambiguous_codes_and_explicit_release_queries_do_not_get_replaced() {
    let (_tmp, st) = versions_room();
    let call = |body: Value| st.eng.handle_control(&body, "alice:web", "alice", true, None).unwrap();
    let group = call(version_list(-1));
    assert_eq!(group["total"], 3);
    assert_eq!(group["tracks"][0]["id"], -2);
    assert_eq!(group["preferredId"], 0);
    assert!(group["tracks"].as_array().unwrap().iter().all(|t| t["versionCount"] == 3));
    for n in [4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 18, 23, 24] {
        assert_eq!(call(version_list(-n))["total"], 1, "track {n}");
    }
    assert_eq!(call(version_list(-16))["total"], 2);
    assert_eq!(blue_horizon_representative(&call(search_version("Blue Horizon"))), -2);
    assert_eq!(call(choose_version(-1, true))["preferredId"], -1);
    let all = call(search_version("Blue Horizon"));
    assert_eq!(all["total"], 8);
    assert_eq!(all["tracks"][0]["id"], -1);
    assert_eq!(all["tracks"][0]["isPreferredVersion"], true);
    for (q, id) in [("2024 Remaster", -3), ("Studio Deluxe", -2), ("Live at Leeds", -5)] {
        assert_eq!(call(search_version(q))["tracks"][0]["id"], id);
        assert_eq!(
            call(json!({"op":"library","action":"quick-search","query":q}))["tracks"][0]["id"],
            id
        );
    }
    let mut hires = search_version("Blue Horizon");
    hires["hiRes"] = json!(true);
    assert_eq!(call(hires)["tracks"][0]["id"], -2);
    let mut expanded = search_version("Blue Horizon");
    expanded["groupVersions"] = json!(false);
    assert_eq!(call(expanded)["total"], 10);
    let mut ids = vec![];
    for offset in (0..8).step_by(2) {
        let mut page = search_version("Blue Horizon");
        page["limit"] = json!(2);
        page["offset"] = json!(offset);
        let result = call(page);
        assert_eq!(result["total"], 8);
        for t in result["tracks"].as_array().unwrap() {
            ids.push(t["id"].clone());
        }
    }
    assert_eq!(
        ids,
        all["tracks"]
            .as_array()
            .unwrap()
            .iter()
            .map(|t| t["id"].clone())
            .collect::<Vec<_>>()
    );
    assert_eq!(
        call(json!({"op":"library","action":"play-list","ids":[-3,-2,-1]}))["nowPlaying"]["id"],
        -3
    );
    assert_eq!(call(json!({"op":"library","action":"song","id":-2}))["nowPlaying"]["id"], -2);
    assert_eq!(call(version_list(-3))["preferredId"], -1);
}

#[test]
fn version_choice_is_account_scoped_reversible_and_stable_across_rescans() {
    let (tmp, st) = versions_room();
    let post = |user: &str, device: &str, body: Value| st.eng.handle_control(&body, &format!("{user}:{device}"), user, true, None);
    let web = |body: Value| post("alice", "web", body).unwrap();
    let pc = |body: Value| post("alice", "desktop", body).unwrap();
    let phone = |body: Value| post("alice", "android", body).unwrap();
    let bob = |body: Value| post("bob", "tablet", body).unwrap();
    let bob_before = bob(home())["personalRevision"].clone();
    web(json!({"op":"library","action":"personal-preference","id":-1,"favorite":true}));
    let before = pc(home());
    assert!(!contains(&before, "explore", -3));
    assert_eq!(phone(choose_version(-3, true))["preferredId"], -3);
    let after = web(home());
    assert_ne!(after["personalRevision"], before["personalRevision"]);
    assert_eq!(pc(version_list(-1))["preferredId"], -3);
    assert!(contains(&after, "mix", -3));
    assert!(contains(&after, "favorites", -1));
    assert!(!contains(&after, "mix", -1));
    assert!(!contains(&after, "explore", -2));
    let profile = phone(json!({"op":"profile-sync"}));
    assert_eq!(profile["versionGroups"], after["versionGroups"]);
    assert_eq!(profile["searchWeights"], after["searchWeights"]);
    assert_eq!(bob(version_list(-1))["preferredId"], 0);
    assert_eq!(bob(home())["personalRevision"], bob_before);
    assert_eq!(blue_horizon_representative(&bob(search_version("Blue Horizon"))), -2);
    assert_eq!(blue_horizon_representative(&pc(search_version("Blue Horizon"))), -3);
    assert_eq!(
        phone(json!({"op":"library","action":"quick-search","query":"Blue Horizon"}))["tracks"][0]["id"],
        -3
    );
    pc(choose_version(-2, true));
    assert!(post("alice", "web", choose_version(-3, false)).is_err());
    assert_eq!(pc(version_list(-3))["preferredId"], -2);
    assert_eq!(phone(choose_version(-2, false))["preferredId"], 0);
    assert_eq!(blue_horizon_representative(&pc(search_version("Blue Horizon"))), -1);
    assert!(post("alice", "web", choose_version(-5, true)).is_err());
    assert!(post("alice", "web", choose_version(5, true)).is_err());
    assert!(post("alice", "web", choose_version(-12345, true)).is_err());
    let mut stale = choose_version(-1, true);
    stale["expectedUsername"] = json!("bob");
    assert!(post("alice", "web", stale).is_err());
    let denied = json!({"allowCloudLibrary":false});
    for body in [choose_version(-1, true), version_list(-1)] {
        assert!(st
            .eng
            .handle_control(&body, "guest:web", "guest", false, denied.as_object())
            .is_err());
    }
    web(choose_version(-3, true));
    pc(json!({"op":"library","action":"personal-preference","id":-3,"archiveOnly":true}));
    let filtered = phone(home());
    assert!(contains(&filtered, "mix", -1));
    assert!(!contains(&filtered, "mix", -3));
    assert_eq!(phone(version_list(-3))["preferredId"], -3);
    let backup = st.eng.store.export_user_backup();
    let (_tmp2, imported) = versions_room();
    imported.eng.store.import_user_backup(&backup);
    assert_eq!(
        imported
            .eng
            .handle_control(&version_list(-2), "alice:other", "alice", true, None)
            .unwrap()["preferredId"],
        -3
    );
    drop(st);
    let restored = make_state(&tmp);
    let call = |body: Value| restored.eng.handle_control(&body, "alice:next", "alice", true, None).unwrap();
    assert_eq!(call(version_list(-1))["preferredId"], -3);
    restored
        .eng
        .store
        .db()
        .execute("DELETE FROM source_tracks WHERE id=-3", [])
        .unwrap();
    restored.eng.store.sync_mirror_from_db();
    let updated = call(version_list(-1));
    assert_eq!(updated["preferredId"], 0);
    assert_eq!(updated["total"], 2);
    assert!(!contains(&call(search_version("Blue Horizon")), "tracks", -3));
}

#[test]
fn textual_relevance_is_stronger_than_account_search_weights() {
    let (_tmp, st) = versions_room();
    let call = |body: Value| st.eng.handle_control(&body, "alice:web", "alice", true, None).unwrap();
    call(json!({"op":"profile-sync","favoritesAdd":[-21,-22]}));
    call(event(-20, "cloud-selection", now_secs(), 66000));
    for action in ["local", "quick-search"] {
        let data = call(json!({"op":"library","action":action,"query":"Cloud","groupVersions":true}));
        let ids: Vec<_> = data["tracks"]
            .as_array()
            .unwrap()
            .iter()
            .map(|t| t["id"].as_i64().unwrap())
            .collect();
        assert_eq!(ids, vec![-20, -19, -21, -22]);
    }
    call(json!({"op":"profile-sync","favoritesAdd":[-19]}));
    assert_eq!(call(search_version("Cloud"))["tracks"][0]["id"], -19);
    call(json!({"op":"library","action":"personal-preference","id":-19,"archiveOnly":true}));
    assert_eq!(call(search_version("Cloud"))["tracks"][0]["id"], -20);
}

#[test]
fn rediscovery_and_generated_playlists_respect_the_recording_and_the_selected_release() {
    let (_tmp, st) = versions_room();
    let permissions = json!({"allowCloudLibrary":true, "allowAi":false});
    let call = |body: Value| {
        st.eng
            .handle_control(&body, "alice:web", "alice", false, permissions.as_object())
            .unwrap()
    };
    let smart = |name: &str| call(json!({"op":"library","action":"smart-playlist-tracks","id":name}));
    let now = now_secs();
    call(choose_version(-3, true));
    assert_eq!(blue_horizon_representative(&smart("unplayed")), -3);
    // Only -2 is Hi-Res. Preferences cannot override a quality filter.
    assert_eq!(blue_horizon_representative(&smart("hires_dsd")), -2);
    call(json!({"op":"library","action":"personal-preference","id":-1,"favorite":true}));
    call(event(-1, "first-release", now - 80 * DAY, 65_000));
    assert!(contains(&call(home()), "rediscover", -3));
    let unseen = smart("unplayed");
    for id in [-1, -2, -3] {
        assert!(!contains(&unseen, "tracks", id));
    }
    call(event(-2, "different-release", now - DAY, 50_000));
    let refreshed = call(home());
    for id in [-1, -2, -3] {
        assert!(!contains(&refreshed, "rediscover", id));
        assert!(!contains(&refreshed, "explore", id));
    }
    assert!(contains(&refreshed, "mix", -3));
    assert!(!contains(&refreshed, "mix", -1));
    assert!(!contains(&refreshed, "mix", -2));
    assert!(contains(&refreshed, "recent", -1));
    assert!(contains(&refreshed, "recent", -2));
    assert!(!contains(&refreshed, "recent", -3));
    assert_eq!(blue_horizon_representative(&smart("favorites")), -1);
    // Keep only one group eligible. Artist diversity and randomized mood
    // scores cannot mask the version that the algorithm actually picked.
    let other_tracks: Vec<_> = (-50..=-4).collect();
    call(json!({"op":"library","action":"personal-preference","ids":other_tracks,"archiveOnly":true}));
    let mood = call(json!({"op":"library","action":"mood-playlist","scope":"local","prompt":"Reissue","count":40}));
    assert_eq!(blue_horizon_representative(&mood), -3);
    assert_eq!(mood["tracks"].as_array().unwrap().len(), 1);
}

#[test]
fn auto_dj_appends_the_preferred_version_once_and_respects_a_manual_choice() {
    let (_tmp, st) = versions_room();
    let call = |body: Value| st.eng.handle_control(&body, "alice:web", "alice", true, None).unwrap();
    let other_tracks: Vec<_> = (-50..=-4).collect();
    call(json!({"op":"library","action":"personal-preference","ids":other_tracks,"archiveOnly":true}));
    call(choose_version(-3, true));
    call(json!({"op":"library","action":"play-list","ids":[-50]}));
    let next = call(json!({"op":"client-sync","trackId":-50,"ended":true}));
    assert_eq!(next["nowPlaying"]["id"], -3);
    assert_eq!(next["queueTotal"], 2);
    call(json!({"op":"library","action":"play-list","ids":[-1]}));
    let ended = call(json!({"op":"client-sync","trackId":-1,"ended":true}));
    assert_eq!(ended["queueTotal"], 1);
    assert_eq!(ended["playing"], false);
    assert_eq!(call(version_list(-1))["preferredId"], -3);
}

fn tune(version: i64, mix: [i64; 3], taste: &str, fatigue: &str) -> Value {
    json!({"op":"library","action":"personal-tuning","expectedVersion":version,"tuning":{
        "familiar":mix[0],"rediscover":mix[1],"explore":mix[2],"taste":taste,"fatigue":fatigue}})
}
fn learning(version: i64, pause: bool) -> Value {
    json!({"op":"library","action":"personal-tuning","expectedVersion":version,"pauseLearning":pause})
}
fn shelf(data: &Value, name: &str) -> Vec<i64> {
    data[name].as_array().unwrap().iter().map(|t| t["id"].as_i64().unwrap()).collect()
}

#[test]
fn weighted_mix_covers_sparse_buckets_zeros_and_account_boundaries() {
    let (_tmp, st) = room();
    let post = |user: &str, device: &str, body: Value| st.eng.handle_control(&body, &format!("{user}:{device}"), user, true, None);
    let web = |body: Value| post("alice", "web", body).unwrap();
    let desktop = |body: Value| post("alice", "desktop", body).unwrap();
    let android = |body: Value| post("alice", "android", body).unwrap();
    let bob = post("bob", "web", home()).unwrap();
    assert_eq!(bob["tuning"]["familiar"], 60);
    let before = web(home());
    let sparse = android(tune(0, [0, 20, 80], "recent", "gentle"));
    let mix = desktop(home());
    assert_eq!(shelf(&mix, "mix").len(), 20);
    assert_ne!(mix["personalRevision"], before["personalRevision"]);
    assert_eq!(mix["tuning"], sparse["tuning"]);
    assert_eq!(web(json!({"op":"profile-sync"}))["tuning"], mix["tuning"]);
    assert_eq!(post("bob", "web", home()).unwrap()["tuning"], bob["tuning"]);
    assert!(post("alice", "web", tune(0, [0, 0, 100], "balanced", "off")).is_err());
    let mut stale = learning(1, true);
    stale["expectedUsername"] = json!("bob");
    assert!(post("alice", "web", stale).is_err());
    let denied = json!({"allowCloudLibrary":false});
    assert!(st
        .eng
        .handle_control(&learning(1, true), "alice:web", "alice", false, denied.as_object())
        .is_err());
    assert_eq!(web(home())["tuning"], sparse["tuning"]);
    web(json!({"op":"profile-sync","favoritesAdd":(-20..=-1).collect::<Vec<_>>()}));
    for i in 21..=30 {
        for d in [80, 85] {
            android(event(-i, &format!("old-{i}-{d}"), now_secs() - d * DAY, 60000));
        }
    }
    let ratios = |data: &Value| {
        let ids = shelf(data, "mix");
        assert_eq!(ids.len(), ids.iter().collect::<HashSet<_>>().len());
        let mut count = [0; 3];
        for id in ids {
            count[if id >= -20 {
                0
            } else if id >= -30 {
                1
            } else {
                2
            }] += 1;
        }
        count
    };
    for (i, (target, expected)) in [
        ([30, 40, 30], [6, 8, 6]),
        ([80, 0, 20], [16, 0, 4]),
        ([0, 50, 50], [0, 10, 10]),
        ([0, 100, 0], [0, 10, 0]),
        ([100, 0, 0], [20, 0, 0]),
        ([0, 0, 100], [0, 0, 20]),
        ([60, 20, 20], [12, 4, 4]),
    ]
    .into_iter()
    .enumerate()
    {
        let saved = desktop(tune(1 + i as i64, target, "balanced", "balanced"));
        let data = android(home());
        assert_eq!(data["tuning"], saved["tuning"]);
        assert_eq!(ratios(&data), expected);
        assert_eq!(data["mix"], web(home())["mix"]);
        assert_eq!(shelf(&data, "favorites").len(), 20);
    }
}

#[test]
fn suspended_listens_survive_in_history_without_changing_any_recommendations() {
    let (_tmp, st) = recommendations_room();
    let web = |body: Value| st.eng.handle_control(&body, "alice:web", "alice", true, None).unwrap();
    let mobile = |body: Value| st.eng.handle_control(&body, "alice:android", "alice", true, None).unwrap();
    let now = now_secs();
    for id in [-1, -3, -5] {
        for d in [2, 4] {
            mobile(event(id, &format!("seed-{id}-{d}"), now - d * DAY, 64000));
        }
    }
    let initial = web(home());
    let state = mobile(learning(0, true));
    assert!(state["tuning"]["pauseUntil"].as_i64().unwrap() >= now + 7199);
    assert_eq!(web(home())["tuning"], state["tuning"]);
    mobile(event(-1, "guest-first", now_secs(), 190000));
    let mut test = event(-6, "guest-track", now_secs(), 40000);
    test["intent"] = json!("search");
    mobile(test.clone());
    let suspended = web(home());
    assert_eq!(suspended["recent"][0]["id"], -6);
    assert_eq!(suspended["recent"][0]["listenDays"], 0);
    assert_eq!(shelf(&suspended, "frequent"), shelf(&initial, "frequent"));
    // Simulate offline events from an earlier pause arriving after a restart or resume.
    let ended = now_secs();
    st.eng
        .store
        .db()
        .execute(
            "UPDATE user_learning_pauses SET started_at=?1,until=?2 WHERE username='alice'",
            rusqlite::params![ended - 3600, ended + 3600],
        )
        .unwrap();
    web(learning(1, false));
    test["playedMs"] = json!(190000);
    mobile(test);
    for n in 1..=8 {
        let mut late = event(-7, &format!("offline-{n}"), ended - 100, 193000);
        late["intent"] = json!("replay");
        mobile(late);
    }
    let after = web(home());
    assert_eq!(after["searchWeights"], initial["searchWeights"]);
    for name in [
        "mix",
        "daily",
        "frequent",
        "familiar",
        "hifi",
        "rediscover",
        "memories",
        "repeat",
        "explore",
        "gems",
        "night",
        "oldAlbums",
        "newPicks",
    ] {
        assert_eq!(shelf(&after, name), shelf(&initial, name), "{name}");
    }
    assert!(contains(&after, "recent", -7));
    assert!(contains(
        &web(json!({"op":"library","action":"smart-playlist-tracks","id":"unplayed"})),
        "tracks",
        -7
    ));
    assert!(!contains(
        &web(json!({"op":"library","action":"smart-playlist-tracks","id":"top_played"})),
        "tracks",
        -7
    ));
    assert_eq!(web(json!({"op":"library","action":"history-insights"}))["stats"]["totalPlays"], 16);
    mobile(event(-7, "after-resume", now_secs(), 90000));
    assert!(contains(&web(home()), "familiar", -7));
    web(learning(2, true));
    mobile(json!({"op":"library","action":"personal-preference","id":-6,"favorite":true}));
    assert!(contains(&web(home()), "favorites", -6));
    assert!(contains(&web(home()), "familiar", -6));
}

#[test]
fn memories_follow_active_days_across_releases_and_ignore_recent_or_excluded_music() {
    let (_tmp, st) = versions_room();
    let call = |body: Value| st.eng.handle_control(&body, "alice:web", "alice", true, None).unwrap();
    let now = now_secs();
    for (id, days) in [
        (-1, vec![179, 192]),
        (-11, vec![340, 380]),
        (-12, vec![360, 361, 34]),
        (-13, vec![180, 188]),
        (-19, vec![180, 184]),
        (-20, vec![180, 180]),
        (-21, vec![75, 79]),
    ] {
        for (i, d) in days.iter().enumerate() {
            let mut e = event(id, &format!("m-{id}-{i}"), now - d * DAY, 62000);
            e["intent"] = json!(if id == -13 { "auto" } else { "manual" });
            call(e);
        }
    }
    call(choose_version(-3, true));
    call(json!({"op":"library","action":"personal-preference","id":-19,"snoozeDays":30}));
    let first = call(home());
    assert_eq!(first["counts"]["memories"], 2);
    let memories = first["memories"].as_array().unwrap();
    for (id, period) in [(-3, "半年前"), (-11, "一年前")] {
        let t = memories.iter().find(|t| t["id"] == id).unwrap();
        assert!(t["reason"].as_str().unwrap().contains(period));
    }
    assert!(contains(&first, "rediscover", -21));
    call(event(-2, "other-take", now - DAY, 68000));
    let section = call(json!({"op":"library","action":"personal-home","section":"memories","limit":1}));
    assert_eq!(section["total"], 1);
    assert_eq!(section["tracks"][0]["id"], -11);
}

#[test]
fn taste_time_scale_changes_the_same_account_across_recommendations_and_search() {
    let (_tmp, st) = room();
    let call = |body: Value| st.eng.handle_control(&body, "alice:web", "alice", true, None).unwrap();
    let now = now_secs();
    for (id, days) in [(-1, vec![2, 5]), (-11, vec![31, 35, 38, 40, 45, 50, 55])] {
        for d in days {
            let mut e = event(id, &format!("t-{id}-{d}"), now - d * DAY, 65000);
            e["intent"] = json!("manual");
            call(e);
        }
    }
    for (v, taste, first, other) in [(0, "recent", -1, -11), (1, "longTerm", -11, -1)] {
        call(tune(v, [100, 0, 0], taste, "off"));
        let res = call(home());
        assert_eq!(res["familiar"][0]["id"], first);
        assert_eq!(res["mix"][0]["id"], first);
        let weights = &res["searchWeights"];
        assert!(weights[first.to_string()].as_i64().unwrap() > weights[other.to_string()].as_i64().unwrap());
        assert_eq!(call(json!({"op":"profile-sync"}))["searchWeights"], *weights);
        let search = call(search_version("Title"));
        assert_eq!(search["tracks"][0]["id"], first);
        assert_eq!(call(search_version("Title 1"))["tracks"][0]["id"], -1);
    }
}

#[test]
fn fatigue_is_recording_wide_temporary_and_does_not_erase_explicit_choices() {
    let (_tmp, st) = versions_room();
    let call = |body: Value| st.eng.handle_control(&body, "alice:web", "alice", true, None).unwrap();
    let now = now_secs();
    call(json!({"op":"profile-sync","favoritesAdd":[-1,-20]}));
    call(choose_version(-1, true));
    for i in 0..14 {
        let mut e = event(if i % 2 == 0 { -2 } else { -3 }, &format!("loop-{i}"), now - 2 * DAY, 130000);
        e["intent"] = json!("replay");
        call(e);
    }
    call(tune(0, [100, 0, 0], "balanced", "off"));
    let baseline = call(home());
    assert_eq!(shelf(&baseline, "mix"), [-1, -20]);
    call(tune(1, [100, 0, 0], "balanced", "strong"));
    let rested = call(home());
    assert_eq!(shelf(&rested, "mix"), [-20, -1]);
    assert_eq!(rested["favorites"], baseline["favorites"]);
    assert_eq!(call(version_list(-3))["preferredId"], -1);
    assert_eq!(shelf(&rested, "repeat"), [-1]);
    st.eng
        .store
        .db()
        .execute("UPDATE play_events SET played_at=played_at-8*86400 WHERE username='alice'", [])
        .unwrap();
    assert_eq!(shelf(&call(home()), "mix"), [-1, -20]);
}

#[path = "learning.rs"]
mod learning;

#[path = "radio.rs"]
mod radio;

#[path = "deep.rs"]
mod deep;

#[path = "sound.rs"]
mod sound;

#[path = "dna.rs"]
mod dna;
