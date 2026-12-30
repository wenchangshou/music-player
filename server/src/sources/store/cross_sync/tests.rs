use super::*;

#[test]
fn portable_backup_does_not_clone_a_link_or_pairing_code() {
    let db = Connection::open_in_memory().unwrap();
    db.execute_batch(super::super::SCHEMA).unwrap();
    sound::install(&db).unwrap();
    dna::install(&db).unwrap();
    install(&db).unwrap();
    let token = util::token_urlsafe(32);
    Link::create(&db, "home", true, &token, DEFAULT_CLOUD).unwrap();
    db.execute("INSERT INTO ps_learning_ack VALUES('home',23)", []).unwrap();
    db.execute("INSERT INTO ps_radio_ack VALUES('home',19)", []).unwrap();
    db.execute("INSERT INTO ps_deep_ack VALUES('home',17)", []).unwrap();
    db.execute("INSERT INTO ps_sound_ack VALUES('home',11)", []).unwrap();
    db.execute("INSERT INTO ps_dna_ack VALUES('home',15)", []).unwrap();
    db.execute("INSERT INTO ps_dna_cursor VALUES('home',11,8)", []).unwrap();
    db.execute("INSERT INTO ps_feature_cursor VALUES('home',10,7)", [])
        .unwrap();
    db.execute("INSERT INTO user_favorites VALUES('home',-1,100)", [])
        .unwrap();
    db.execute(
        "INSERT INTO ps_revoke VALUES(?,?,?)",
        params![util::token_urlsafe(32), "old", DEFAULT_CLOUD],
    )
    .unwrap();
    issue(&db, "another").unwrap();
    let mut copy = Connection::open_in_memory().unwrap();
    rusqlite::backup::Backup::new(&db, &mut copy)
        .unwrap()
        .run_to_completion(32, Duration::from_millis(5), None)
        .unwrap();
    Store::strip_personal_sync(&copy).unwrap();
    install(&copy).unwrap();
    assert_eq!(status(&copy, "home").unwrap()["linked"], false);
    assert_eq!(status(&db, "home").unwrap()["linked"], true);
    for table in [
        "ps_log",
        "ps_invites",
        "ps_links",
        "ps_revoke",
        "ps_learning_ack",
        "ps_radio_ack",
        "ps_deep_ack",
        "ps_sound_ack",
        "ps_feature_cursor",
        "ps_dna_ack",
        "ps_dna_cursor",
    ] {
        assert_eq!(
            copy.query_row(&format!("SELECT count(*) FROM {table}"), [], |r| r.get::<_, i64>(0))
                .unwrap(),
            0
        );
    }
    assert_eq!(
        copy.query_row("SELECT track_id FROM user_favorites WHERE username='home'", [], |r| r
            .get::<_, i64>(
            0
        ))
        .unwrap(),
        -1
    );
}

#[test]
fn changing_only_pause_does_not_write_the_mix_even_on_first_insert() {
    let tmp = tempfile::tempdir().unwrap();
    let s = Store::open(tmp.path()).unwrap();
    Link::create(&s.db(), "alice", true, "fixture", DEFAULT_CLOUD).unwrap();
    for (i, on) in [true, false].iter().enumerate() {
        s.personal_tuning("alice", &json!({"pauseLearning":on,"expectedVersion":i}))
            .unwrap();
    }
    let db = s.db();
    assert_eq!(
        db.query_row("SELECT count(*) FROM ps_log WHERE kind='tuning'", [], |r| r
            .get::<_, i64>(0))
            .unwrap(),
        0
    );
    assert_eq!(
        db.query_row("SELECT count(*) FROM ps_log WHERE kind='pause'", [], |r| {
            r.get::<_, i64>(0)
        })
        .unwrap(),
        1
    );
}

#[test]
fn link_grants_are_scoped_expiring_and_revocable() {
    let tmp = tempfile::tempdir().unwrap();
    let s = Store::open(tmp.path()).unwrap();
    let path = tmp.path().join("test-accounts.sqlite3");
    let auth = Auth::open(&path).unwrap();
    let accounts = Connection::open(&path).unwrap();
    accounts
        .execute_batch(
            "INSERT INTO users(username,salt,digest,role) VALUES ('alice',x'01',x'02','admin'),('bob',x'01',x'02','admin')",
        )
        .unwrap();
    let req =
        |code: &str| json!({"username":"alice","action":"claim","code":code,"instance":"b".repeat(32),"protocol":1});
    let h = format!("Bearer {}", util::token_urlsafe(32));
    let send = |body: &Value| s.personal_sync_peer(&auth, &h, body);
    let code = || issue(&s.db(), "alice").unwrap()["code"].as_str().unwrap().to_string();
    let old = code();
    s.db().execute("UPDATE ps_invites SET expires=0", []).unwrap();
    assert_eq!(send(&req(&old)).unwrap_err().status, 400);
    let expired = code();
    for _ in 0..8 {
        assert!(send(&req("000000000000")).is_err());
    }
    assert!(send(&req(&expired)).is_err());
    let current = code();
    let mut same = req(&current);
    same["instance"] = json!(s.cross_sync.instance);
    assert!(send(&same).is_err());
    assert_eq!(send(&req(&current)).unwrap()["linked"], true);
    assert!(send(&req(&current)).is_err());
    assert!(!s
        .personal_sync_account(&auth, "alice", &json!({"action":"status"}))
        .unwrap()
        .to_string()
        .contains(&h[7..]));
    let mut exchange =
        json!({"action":"exchange","protocol":1,"username":"alice","after":0,"data":Exchange::default()});
    assert!(send(&exchange).is_ok());
    exchange["username"] = json!("bob");
    assert_eq!(send(&exchange).unwrap_err().status, 401);
    exchange["username"] = json!("alice");
    accounts
        .execute("UPDATE users SET disabled=1 WHERE username='alice'", [])
        .unwrap();
    assert_eq!(send(&exchange).unwrap_err().status, 403);
    // A malicious or stale Home can still advertise sharing after Cloud
    // removed the administrative role. Private edits continue normally.
    accounts
        .execute(
            "UPDATE users SET disabled=0,role='user',permissions_json=? WHERE username='alice'",
            [r#"{"allowCloudLibrary":true}"#],
        )
        .unwrap();
    s.db()
        .execute(
            "INSERT INTO sound_features VALUES(?,?,1,1)",
            params!["a".repeat(64), SOUND],
        )
        .unwrap();
    s.db()
        .execute("INSERT INTO dna_features VALUES(?,?,1,1)", params!["a".repeat(64), DNA])
        .unwrap();
    exchange["data"] = json!({"pending":0,
        "page":{"cursor":1,"more":false,"changes":[],"learning":[],"radio":[],"deep":[],
            "sound":[{"subject":"sound:transition","value":"steady","stamp":5}],
            "dna":[{"subject":"dna:exploration","value":"curious","stamp":7}]},
        "features":{"cursor":1,"after":0,"rows":[{"recording":"b".repeat(64),"value":SOUND}]},
        "dnaFeatures":{"cursor":1,"after":0,"rows":[{"recording":"b".repeat(64),"value":DNA}]}
    });
    let reply = send(&exchange).unwrap();
    assert!(reply["data"].get("features").is_none());
    assert!(reply["data"].get("dnaFeatures").is_none());
    assert_eq!(
        s.db()
            .query_row("SELECT count(*) FROM dna_features", [], |r| r.get::<_, usize>(0))
            .unwrap(),
        1
    );
    assert_eq!(
        s.db()
            .query_row(
                "SELECT value FROM user_learning WHERE username='alice' AND subject='dna:exploration'",
                [],
                |r| r.get::<_, String>(0)
            )
            .unwrap(),
        "curious"
    );
    assert_eq!(
        s.db()
            .query_row("SELECT count(*) FROM sound_features", [], |r| r.get::<_, usize>(0))
            .unwrap(),
        1
    );
    assert_eq!(
        s.db()
            .query_row(
                "SELECT value FROM user_learning WHERE username='alice' AND subject='sound:transition'",
                [],
                |r| r.get::<_, String>(0)
            )
            .unwrap(),
        "steady"
    );
    accounts
        .execute(
            "UPDATE users SET disabled=0,role='user',permissions_json='{}' WHERE username='alice'",
            [],
        )
        .unwrap();
    assert_eq!(send(&exchange).unwrap_err().status, 403);
    s.personal_sync_account(&auth, "alice", &json!({"action":"unlink"}))
        .unwrap();
    assert_eq!(send(&exchange).unwrap_err().status, 401);
}

#[test]
fn reenabled_source_retries_missing_outbound_reference_and_account_reuse_is_private() {
    let tmp = tempfile::tempdir().unwrap();
    let s = Store::open(tmp.path()).unwrap();
    {
        let db = s.db();
        db.execute_batch("INSERT INTO sources(id,name,kind,enabled,config_json) VALUES('s','fixture','local',0,'{}');
           INSERT INTO source_tracks(id,source_id,rel_path,file_name,meta_json) VALUES(-42,'s','demo','demo','{\"title\":\"Test\",\"artist\":\"Demo\",\"album\":\"Set\",\"duration\":220}');
           INSERT INTO user_favorites VALUES('alice',-42,5);
           INSERT INTO user_music_feedback VALUES('alice','preferredVersion','-42',1000);
           INSERT INTO play_events(username,track_id,title,played_at) VALUES('alice',-42,'Test',20);").unwrap();
        Link::create(&db, "alice", true, "fixture", DEFAULT_CLOUD).unwrap();
        let page = Page::read(&db, "alice", 0, &Catalog::load(&db).unwrap(), "first").unwrap();
        assert_eq!(pending(&db, "alice").unwrap(), 2);
        db.execute("UPDATE sources SET enabled=1", []).unwrap();
        let page = Page::read(&db, "alice", page.cursor, &Catalog::load(&db).unwrap(), "second").unwrap();
        assert_eq!(page.changes.len(), 2);
        assert_eq!(pending(&db, "alice").unwrap(), 0);
    }
    s.retire_personal_account("alice").unwrap();
    let db = s.db();
    assert!(Link::get(&db, "alice").unwrap().is_none());
    Link::create(&db, "alice", true, "different", DEFAULT_CLOUD).unwrap();
    assert!(Page::read(&db, "alice", 0, &Catalog::load(&db).unwrap(), "third")
        .unwrap()
        .changes
        .is_empty());
    assert_eq!(
        db.query_row("SELECT count(*) FROM play_events", [], |r| r.get::<_, i64>(0))
            .unwrap(),
        1
    );
}

fn receive_page(s: &Store, user: &str, body: Value, ack: i64) -> ApiResult<Exchange> {
    let link = Link::get(&s.db(), user)?.unwrap();
    let exchange = Exchange {
        page: serde_json::from_value(body).unwrap(),
        pending: 0,
        features: None,
        dna_features: None,
    };
    s.exchange(user, &link, exchange, ack)
}

#[test]
fn legacy_acknowledgements_do_not_consume_learning_changes() {
    for home in [true, false] {
        let tmp = tempfile::tempdir().unwrap();
        let s = Store::open(tmp.path()).unwrap();
        {
            let db = s.db();
            Link::create(&db, "alice", home, "fixture", DEFAULT_CLOUD).unwrap();
            db.execute_batch("INSERT INTO user_tuning VALUES('alice',1,60,20,20,'balanced','balanced',1);
             INSERT INTO user_learning VALUES('alice','mute:artists:Demo','1',10);
             INSERT INTO user_learning VALUES('bob','mute:artists:Private','1',11);
             INSERT INTO play_events(username,track_id,title,album,artist,played_at,played_ms,device,play_id,end_reason,rec_section,rec_bucket,rec_batch)
                VALUES('alice',-1,'Test','Set','Demo',20,500,'desktop','q','skip','mix','explore','batch');").unwrap();
        }
        let outgoing = || {
            let l = Link::get(&s.db(), "alice").unwrap().unwrap();
            s.outgoing("alice", &l, false).unwrap().page
        };
        let before = outgoing();
        assert_eq!(before.len(), 3);
        let ack = before.cursor;
        let first = serde_json::to_value(before).unwrap();
        assert_eq!(first["smartMix"]["enabled"], true);
        assert_eq!(first["learning"][0]["subject"], "mute:artists:Demo");
        assert_eq!(first["changes"][0]["edit"]["evidence"]["endReason"], "skip");
        // A 0.8.6 peer acks the base stream. It has no learning extension.
        let old = json!({"cursor":0,"changes":[],"more":false});
        receive_page(&s, "alice", old, ack).unwrap();
        assert_eq!(outgoing().len(), 0);
        let current = json!({"cursor":0,"changes":[],"learning":[],"more":false});
        receive_page(&s, "alice", current.clone(), ack).unwrap();
        let replay = outgoing();
        assert!(replay.cursor > ack);
        let next = replay.cursor;
        let more = serde_json::to_value(replay).unwrap();
        for key in ["changes", "learning", "smartMix"] {
            assert_eq!(first[key], more[key])
        }
        receive_page(&s, "alice", current, next).unwrap();
        assert_eq!(outgoing().len(), 0);
        s.retire_personal_account("alice").unwrap();
        Link::create(&s.db(), "alice", home, "fresh", DEFAULT_CLOUD).unwrap();
        assert_eq!(outgoing().len(), 0);
    }
}

#[test]
fn learning_merge_is_atomic_and_uses_an_independent_clock_for_smart_mix() {
    let tmp = tempfile::tempdir().unwrap();
    let s = Store::open(tmp.path()).unwrap();
    Link::create(&s.db(), "alice", true, "fixture", DEFAULT_CLOUD).unwrap();
    let mut message = json!({"cursor":5,"changes":[],"more":false,"smartMix":{"enabled":true,"stamp":100},
        "learning":[{"subject":"mute:genres:Jazz","value":"1","stamp":101},{"subject":"wrong","value":"0","stamp":102}]});
    assert!(receive_page(&s, "alice", message.clone(), 0).is_err());
    assert!(!s.tuning("alice").unwrap().smart_mix);
    assert_eq!(Link::get(&s.db(), "alice").unwrap().unwrap().received, 0);
    let muted = || {
        s.db()
            .query_row(
                "SELECT value FROM user_learning WHERE username='alice' AND subject='mute:genres:Jazz'",
                [],
                |r| r.get::<_, String>(0),
            )
            .optional()
            .unwrap()
    };
    assert!(muted().is_none());
    message["learning"][1]["subject"] = json!("clear:100");
    receive_page(&s, "alice", message.clone(), 0).unwrap();
    assert_eq!(muted().unwrap(), "1");
    let version = s.tuning("alice").unwrap().version;
    receive_page(&s, "alice", message, 0).unwrap();
    assert_eq!(s.tuning("alice").unwrap().version, version);
    // Old manual edit omits the adaptive switch.
    let old = json!({"cursor":6,"changes":[{"key":"0".repeat(64),"stamp":105,"edit":{"type":"tuning",
        "settings":{"familiar":45,"rediscover":30,"explore":25,"taste":"balanced","fatigue":"gentle"}}}],"more":false});
    receive_page(&s, "alice", old, 0).unwrap();
    let t = s.tuning("alice").unwrap();
    assert_eq!(t.familiar, 45);
    assert!(t.smart_mix);
}

#[test]
fn a_full_reset_survives_a_concurrent_partial_reset() {
    let tmp = tempfile::tempdir().unwrap();
    let s = Store::open(tmp.path()).unwrap();
    Link::create(&s.db(), "alice", true, "fixture", DEFAULT_CLOUD).unwrap();
    for (start, stamp) in [("100", 1500), ("0", 1200), ("100", 1600)] {
        let msg = json!({"cursor":1,"changes":[],"more":false,
            "learning":[{"subject":"clear:200","value":start,"stamp":stamp}]});
        receive_page(&s, "alice", msg, 0).unwrap();
    }
    assert_eq!(
        s.db()
            .query_row(
                "SELECT value FROM user_learning WHERE username='alice' AND subject='clear:200'",
                [],
                |r| r.get::<_, String>(0)
            )
            .unwrap(),
        "0"
    );
}

#[test]
fn pending_evidence_is_validated_and_pause_aware() {
    let tmp = tempfile::tempdir().unwrap();
    let s = Store::open(tmp.path()).unwrap();
    Link::create(&s.db(), "alice", true, "fixture", DEFAULT_CLOUD).unwrap();
    let mut incoming = json!({"cursor":1,"more":false,"learning":[],"changes":[{
        "key":"a".repeat(64),"stamp":1000,"track":{"title":"Example","artist":"Singer","album":"Demo","durationMs":180000},
        "edit":{"type":"play","id":"test-1","at":999,"played":6000,"ended":false,"device":"mobile","intent":"manual",
            "legacy":false,"online":false,"evidence":{"section":"mix","bucket":"explore","batch":"one","meta":"untrusted"}}
    }]});
    assert!(receive_page(&s, "alice", incoming.clone(), 0).is_err());
    assert_eq!(pending(&s.db(), "alice").unwrap(), 0);
    incoming["changes"][0]["edit"]["evidence"]["meta"] = json!("");
    receive_page(&s, "alice", incoming.clone(), 0).unwrap();
    receive_page(&s, "alice", incoming, 0).unwrap();
    assert_eq!(pending_learning(&s.db(), "alice").unwrap().len(), 1);
    assert!(pending_learning(&s.db(), "bob").unwrap().is_empty());
    let mut heart = json!({"cursor":2,"more":false,"changes":[{
        "key":"b".repeat(64),"stamp":2000000,"track":{"title":"Example","artist":"Singer","album":"Demo","durationMs":180000},
        "edit":{"type":"affinity","liked":123,"archived":0,"disliked":true,"similar":false}
    }]});
    assert!(receive_page(&s, "alice", heart.clone(), 0).is_err());
    assert_eq!(pending(&s.db(), "alice").unwrap(), 1);
    heart["changes"][0]["edit"]["disliked"] = json!(false);
    receive_page(&s, "alice", heart.clone(), 0).unwrap();
    assert_eq!(pending_learning(&s.db(), "alice").unwrap()[0].peer_liked_at, 123);
    let mut cancel = heart.clone();
    cancel["changes"][0]["edit"]["liked"] = json!(0);
    cancel["changes"][0]["stamp"] = json!(2000001);
    receive_page(&s, "alice", cancel, 0).unwrap();
    receive_page(&s, "alice", heart.clone(), 0).unwrap();
    assert_eq!(pending_learning(&s.db(), "alice").unwrap()[0].peer_liked_at, 0);
    let excluded = || pending_learning(&s.db(), "alice").unwrap()[0].peer_excluded;
    assert!(!excluded());
    let mut stamp = 2000002;
    for (field, yes, no) in [
        ("archived", json!(500), json!(0)),
        ("disliked", json!(true), json!(false)),
    ] {
        heart["changes"][0]["edit"]["liked"] = json!(0);
        for (value, expected) in [(yes, true), (no, false)] {
            heart["changes"][0]["edit"][field] = value;
            heart["changes"][0]["stamp"] = json!(stamp);
            stamp += 1;
            receive_page(&s, "alice", heart.clone(), 0).unwrap();
            assert_eq!(excluded(), expected);
        }
    }
    heart["changes"][0]["key"] = json!("c".repeat(64));
    for (until, expected) in [(util::now_secs() + 500, true), (0, false)] {
        heart["changes"][0]["edit"] = json!({"type":"snooze","until":until});
        heart["changes"][0]["stamp"] = json!(stamp);
        stamp += 1;
        receive_page(&s, "alice", heart.clone(), 0).unwrap();
        assert_eq!(excluded(), expected);
    }
    s.db()
        .execute(
            "INSERT INTO user_music_feedback VALUES('alice','artist','singer',1)",
            [],
        )
        .unwrap();
    assert!(excluded());
    s.db()
        .execute("INSERT INTO user_learning_pauses VALUES('alice',900,1100)", [])
        .unwrap();
    // Preserve a boundary for consecutive-song learning, with no vote.
    let paused = pending_learning(&s.db(), "alice").unwrap();
    assert_eq!(paused.len(), 1);
    assert_eq!(paused[0].intent, "paused");
    let profile = s.personal_profile("alice", &json!({})).unwrap();
    assert_eq!(profile["profile"]["stats"]["recommended"], 0);
    assert_eq!(profile["profile"]["windows"]["lifetime"]["plays"], 0);
    assert_eq!(profile["deep"]["trends"]["current"]["total"], 0);
}

#[test]
fn upgrading_a_learning_peer_only_replays_radio_rows_once() {
    for home in [true, false] {
        let tmp = tempfile::tempdir().unwrap();
        let s = Store::open(tmp.path()).unwrap();
        {
            let db = s.db();
            db.execute_batch(
                "INSERT INTO user_learning VALUES('alice','radio:mode','classical',11),
                      ('bob','radio:mode','hifi',13),('alice','mute:genres:Blues','1',12);
                 INSERT INTO play_events(username,track_id,title,album,artist,played_at,played_ms,device,play_id,end_reason,rec_section,rec_bucket,rec_batch)
                    VALUES('alice',-1,'Test','Set','Demo',20,410,'desktop','radio-skip','skip','radio','explore','batch'),
                          ('alice',-2,'Song','Set','Demo',30,40000,'phone','normal','','mix','explore','batch');",
            ).unwrap();
            Link::create(&db, "alice", home, "fixture", DEFAULT_CLOUD).unwrap();
        }
        let outgoing = || {
            let link = Link::get(&s.db(), "alice").unwrap().unwrap();
            s.outgoing("alice", &link, false).unwrap().page
        };
        // The first cloud reply is itself initiated by a 0.8.7 exchange.
        let old = json!({"cursor":0,"changes":[],"learning":[],"more":false});
        receive_page(&s, "alice", old.clone(), 0).unwrap();
        let first = outgoing();
        assert_eq!(first.len(), 4);
        let ack = first.cursor;
        let sent = serde_json::to_value(first).unwrap();
        assert_eq!(
            sent["radio"],
            json!([{"subject":"radio:mode","value":"classical","stamp":11}])
        );
        assert_eq!(sent["learning"].as_array().unwrap().len(), 1);
        assert_eq!(sent["learning"][0]["subject"], "mute:genres:Blues");
        let marker = sent["changes"]
            .as_array()
            .unwrap()
            .iter()
            .find(|c| c["edit"]["radio"] == true)
            .unwrap();
        assert_eq!(marker["edit"]["evidence"]["section"], "mix");
        assert_eq!(marker["edit"]["evidence"]["endReason"], "skip");
        receive_page(&s, "alice", old, ack).unwrap();
        assert_eq!(outgoing().len(), 0);
        let upgraded = json!({"cursor":0,"changes":[],"learning":[],"radio":[],"more":false});
        receive_page(&s, "alice", upgraded.clone(), ack).unwrap();
        let replay = outgoing();
        assert_eq!(replay.len(), 2);
        let next = replay.cursor;
        assert!(next > ack);
        let resent = serde_json::to_value(replay).unwrap();
        assert_eq!(resent["radio"], sent["radio"]);
        assert_eq!(resent["changes"], json!([marker]));
        assert_eq!(resent["learning"], json!([]));
        receive_page(&s, "alice", upgraded, next).unwrap();
        assert_eq!(outgoing().len(), 0);
        s.retire_personal_account("alice").unwrap();
        Link::create(&s.db(), "alice", home, "fresh", DEFAULT_CLOUD).unwrap();
        assert_eq!(outgoing().len(), 0);
    }
}

#[test]
fn radio_default_obeys_independent_account_clocks_and_rejects_invalid_edits() {
    for home in [true, false] {
        let tmp = tempfile::tempdir().unwrap();
        let s = Store::open(tmp.path()).unwrap();
        Link::create(&s.db(), "alice", home, "fixture", DEFAULT_CLOUD).unwrap();
        s.db()
            .execute_batch(
                "INSERT INTO user_learning VALUES('alice','radio:mode','smart',101),('bob','radio:mode','night',201);",
            )
            .unwrap();
        let mode = |user: &str| {
            s.db()
                .query_row(
                    "SELECT value FROM user_learning WHERE username=? AND subject='radio:mode'",
                    [user],
                    |r| r.get::<_, String>(0),
                )
                .unwrap()
        };
        let send = |subject: &str, value: &str, stamp: i64| {
            let msg = json!({"cursor":1,"changes":[],"more":false,"learning":[],
                "radio":[{"subject":subject,"value":value,"stamp":stamp}]});
            receive_page(&s, "alice", msg, 0)
        };
        for (subject, value) in [
            ("radio:mode", "unsupported"),
            ("radio:session", "night"),
            ("mute:genres:Blues", "1"),
        ] {
            assert!(send(subject, value, 102).is_err());
        }
        assert_eq!(Link::get(&s.db(), "alice").unwrap().unwrap().received, 0);
        send("radio:mode", "hifi", 100).unwrap();
        assert_eq!(mode("alice"), "smart");
        send("radio:mode", "classical", 101).unwrap();
        assert_eq!(mode("alice"), if home { "classical" } else { "smart" });
        send("radio:mode", "favorites", 102).unwrap();
        assert_eq!(mode("alice"), "favorites");
        assert_eq!(mode("bob"), "night");
        assert_eq!(s.tuning("alice").unwrap().version, 0);
    }
}

#[test]
fn deep_edits_replay_once_after_a_radio_only_peer_upgrades() {
    for home in [true, false] {
        let tmp = tempfile::tempdir().unwrap();
        let s = Store::open(tmp.path()).unwrap();
        {
            let db = s.db();
            db.execute_batch(
                "INSERT INTO user_learning VALUES('alice','radio:mode','hifi',9),
                  ('alice','deep:scene','1',10),('alice','mute:genres:Blues','1',11),('bob','deep:scene','0',12);",
            )
            .unwrap();
            Link::create(&db, "alice", home, "fixture", DEFAULT_CLOUD).unwrap();
        }
        let outgoing = || {
            let link = Link::get(&s.db(), "alice").unwrap().unwrap();
            s.outgoing("alice", &link, false).unwrap().page
        };
        let old = json!({"cursor":0,"changes":[],"more":false,"learning":[],"radio":[]});
        receive_page(&s, "alice", old.clone(), 0).unwrap();
        let first = outgoing();
        let mut ack = first.cursor;
        assert_eq!(first.len(), 3);
        let sent = serde_json::to_value(first).unwrap();
        assert_eq!(sent["deep"], json!([{"subject":"deep:scene","value":"1","stamp":10}]));
        assert_eq!(sent["learning"][0]["subject"], "mute:genres:Blues");
        assert_eq!(sent["radio"][0]["subject"], "radio:mode");
        // An older peer acknowledges the base stream, twice. An offline
        // cancellation supersedes the first edit before the peer upgrades.
        receive_page(&s, "alice", old.clone(), ack).unwrap();
        s.db()
            .execute(
                "UPDATE user_learning SET value='0',updated_at=20 WHERE username='alice' AND subject='deep:scene'",
                [],
            )
            .unwrap();
        ack = outgoing().cursor;
        receive_page(&s, "alice", old.clone(), ack).unwrap();
        assert_eq!(outgoing().len(), 0);
        let mut current = old;
        current["deep"] = json!([]);
        receive_page(&s, "alice", current.clone(), ack).unwrap();
        let replay = outgoing();
        assert_eq!(replay.len(), 1);
        assert!(replay.cursor > ack);
        let next = replay.cursor;
        assert_eq!(
            serde_json::to_value(replay).unwrap()["deep"],
            json!([{"subject":"deep:scene","value":"0","stamp":20}])
        );
        receive_page(&s, "alice", current, next).unwrap();
        assert_eq!(outgoing().len(), 0);
        s.retire_personal_account("alice").unwrap();
        Link::create(&s.db(), "alice", home, "new", DEFAULT_CLOUD).unwrap();
        assert_eq!(outgoing().len(), 0);
        assert_eq!(
            s.db()
                .query_row("SELECT count(*) FROM ps_deep_ack", [], |r| r.get::<_, i64>(0))
                .unwrap(),
            0
        );
    }
}

#[test]
fn deep_changes_require_their_own_extension_and_commit_atomically() {
    for home in [true, false] {
        let tmp = tempfile::tempdir().unwrap();
        let s = Store::open(tmp.path()).unwrap();
        Link::create(&s.db(), "alice", home, "fixture", DEFAULT_CLOUD).unwrap();
        s.db()
            .execute_batch("INSERT INTO user_learning VALUES('alice','deep:scene','1',50),('bob','deep:scene','1',60);")
            .unwrap();
        let scene = |user: &str| {
            s.db()
                .query_row(
                    "SELECT value FROM user_learning WHERE username=? AND subject='deep:scene'",
                    [user],
                    |r| r.get::<_, String>(0),
                )
                .unwrap()
        };
        let change = json!({"subject":"deep:scene","value":"0","stamp":50});
        let page = json!({"cursor":1,"more":false,"changes":[],"radio":[],"learning":[],
            "deep":[change],"smartMix":{"stamp":12,"enabled":true}});
        for (k, v) in [
            ("deep", json!([{"subject":"deep:scene","value":"wrong","stamp":51}])),
            ("deep", json!([{"subject":"radio:mode","value":"gems","stamp":51}])),
            ("deep", json!([{"subject":"deep:scene","value":"1","stamp":0}])),
            ("deep", json!([change, change])),
            ("learning", json!([change])),
            ("radio", Value::Null),
        ] {
            let mut bad = page.clone();
            bad[k] = v;
            assert_eq!(receive_page(&s, "alice", bad, 0).err().unwrap().status, 400);
        }
        let mut oversized = page.clone();
        oversized["deep"] = json!(vec![change; PAGE]);
        let big: Page = serde_json::from_value(oversized.clone()).unwrap();
        assert_eq!(big.len(), PAGE + 1);
        assert!(receive_page(&s, "alice", oversized, 0).is_err());
        assert_eq!(Link::get(&s.db(), "alice").unwrap().unwrap().received, 0);
        assert!(!s.tuning("alice").unwrap().smart_mix);
        assert_eq!(scene("alice"), "1");
        receive_page(&s, "alice", page.clone(), 0).unwrap();
        assert_eq!(scene("alice"), if home { "0" } else { "1" });
        assert!(s.tuning("alice").unwrap().smart_mix);
        let mut latest = page.clone();
        latest["deep"][0]["stamp"] = json!(51);
        receive_page(&s, "alice", latest, 0).unwrap();
        let mut stale = page;
        stale["deep"][0]["value"] = json!("1");
        receive_page(&s, "alice", stale, 0).unwrap();
        assert_eq!(scene("alice"), "0");
        assert_eq!(scene("bob"), "1");
    }
}

#[test]
fn paged_feedback_and_undo_across_retries_never_echo_or_drop_an_edit() {
    let h = tempfile::tempdir().unwrap();
    let c = tempfile::tempdir().unwrap();
    let home = Store::open(h.path()).unwrap();
    let cloud = Store::open(c.path()).unwrap();
    let user = "alice";
    {
        let db = home.db();
        let tx = db.unchecked_transaction().unwrap();
        for i in 0..=PAGE * 2 {
            let play = format!("listen-{i}");
            let key = format!("deep:ignore:{play}");
            let value = json!({"signal":"ignorePlay","target":play,"name":"Fixture","facet":0,"scene":0});
            tx.execute(
                "INSERT INTO user_learning VALUES(?,?,?,?)",
                params![user, key, value.to_string(), i as i64 + 1],
            )
            .unwrap();
        }
        Link::create(&tx, user, true, "fixture", DEFAULT_CLOUD).unwrap();
        tx.commit().unwrap();
    }
    Link::create(&cloud.db(), user, false, "fixture", DEFAULT_CLOUD).unwrap();
    for (i, expected) in [PAGE, PAGE, 2].into_iter().enumerate() {
        let hlink = Link::get(&home.db(), user).unwrap().unwrap();
        let request = home.outgoing(user, &hlink, false).unwrap();
        assert_eq!(request.page.len(), expected);
        assert_eq!(request.page.more, i < 2);
        let cursor = request.page.cursor;
        let cloud_receive = || {
            let clink = Link::get(&cloud.db(), user).unwrap().unwrap();
            let retry = serde_json::from_value(json!(request)).unwrap();
            let reply = cloud.exchange(user, &clink, retry, hlink.received).unwrap();
            assert_eq!(reply.page.len(), 0);
            reply
        };
        // Simulate dropping the first HTTP response after the receiver committed.
        cloud_receive();
        if i == 0 {
            let repeated = json!(request)["page"]["deep"][0]["subject"]
                .as_str()
                .unwrap()
                .to_owned();
            home.db()
                .execute(
                    "UPDATE user_learning SET value='0',updated_at=500 WHERE username=? AND subject=?",
                    params![user, repeated],
                )
                .unwrap();
        }
        home.exchange(user, &hlink, cloud_receive(), cursor).unwrap();
    }
    let count = |s: &Store| {
        s.db()
            .query_row(
                "SELECT count(*),sum(value='0') FROM user_learning WHERE username=?",
                [user],
                |r| Ok((r.get::<_, usize>(0)?, r.get::<_, usize>(1)?)),
            )
            .unwrap()
    };
    assert_eq!(count(&home), (2 * PAGE + 1, 1));
    assert_eq!(count(&cloud), count(&home));
    let hlink = Link::get(&home.db(), user).unwrap().unwrap();
    assert_eq!(home.outgoing(user, &hlink, false).unwrap().page.len(), 0);
}

const DNA: &str =
    r#"{"v":1,"warmth":65,"clarity":42,"texture":56,"attack":55,"variation":63,"vocals":0,"instrument":0,"mood":0}"#;
const SOUND: &str = r#"{"v":1,"bpm":120,"energy":65,"brightness":42,"bass":56,"dynamics":55,"pulse":63,"shape":45}"#;

#[test]
fn sound_edits_require_negotiation_stay_private_and_merge_per_key() {
    for home in [true, false] {
        let tmp = tempfile::tempdir().unwrap();
        let store = Store::open(tmp.path()).unwrap();
        let play = format!("sound:play:{}", util::sha256_hex("local-play"));
        let user = "alice";
        let transition = "sound:transition";
        {
            let db = store.db();
            db.execute(
                "INSERT INTO user_learning VALUES('alice',?1,'relax',100),('bob',?1,'rise',101),
                    ('bob',?2,?3,105),('alice','deep:scene','1',88)",
                params![transition, play, SOUND],
            )
            .unwrap();
            Link::create(&db, user, home, "fixture", DEFAULT_CLOUD).unwrap();
        }
        let read = || {
            let link = Link::get(&store.db(), user).unwrap().unwrap();
            store.outgoing(user, &link, false).unwrap().page
        };
        let get = |name: &str, key: &str| {
            store
                .db()
                .query_row(
                    "SELECT value FROM user_learning WHERE username=? AND subject=?",
                    params![name, key],
                    |r| r.get::<_, String>(0),
                )
                .unwrap()
        };
        let mut page = json!({"cursor":0,"more":false,"changes":[],"learning":[],"radio":[],"deep":[]});
        // The 0.8.9 endpoint already confirmed the previous extensions.
        receive_page(&store, user, page.clone(), 0).unwrap();
        let first = read();
        let ack = first.cursor;
        let initial = json!({"subject":transition,"value":"relax","stamp":100});
        assert_eq!(json!(first)["sound"], json!([initial]));
        receive_page(&store, user, page.clone(), ack).unwrap();
        assert_eq!(read().len(), 0);
        page["sound"] = json!([]);
        receive_page(&store, user, page.clone(), ack).unwrap();
        let replay = read();
        assert_eq!(replay.len(), 1);
        assert_eq!(json!(replay)["sound"], json!([initial]));
        assert!(replay.cursor > ack);
        receive_page(&store, user, page.clone(), replay.cursor).unwrap();
        assert_eq!(read().len(), 0);

        page["cursor"] = json!(1);
        page["sound"] = json!([
            {"subject":transition,"value":"steady","stamp":100},
            {"subject":play,"value":SOUND,"stamp":103}
        ]);
        for (field, wrong) in [
            ("sound", json!([initial, initial])),
            ("sound", json!([{"subject":"deep:scene","value":"0","stamp":140}])),
            ("sound", json!([{"subject":transition,"value":"wrong","stamp":140}])),
            ("deep", Value::Null),
            ("deep", json!([initial])),
            ("learning", json!([initial])),
        ] {
            let mut bad = page.clone();
            bad[field] = wrong;
            assert_eq!(
                receive_page(&store, user, bad, replay.cursor).err().unwrap().status,
                400
            );
        }
        assert_eq!(get(user, transition), "relax");
        assert_eq!(Link::get(&store.db(), user).unwrap().unwrap().received, 0);
        receive_page(&store, user, page.clone(), replay.cursor).unwrap();
        assert_eq!(get(user, transition), if home { "steady" } else { "relax" });
        assert_eq!(get(user, &play), SOUND);
        page["sound"][0]["stamp"] = json!(102);
        receive_page(&store, user, page, replay.cursor).unwrap();
        assert_eq!(get(user, transition), "steady");
        assert_eq!(get("bob", transition), "rise");
        assert_eq!(read().len(), 0);
    }
}

#[test]
fn measured_features_have_a_separate_outbox_and_idempotent_bidirectional_cursors() {
    let h = tempfile::tempdir().unwrap();
    let c = tempfile::tempdir().unwrap();
    let home = Store::open(h.path()).unwrap();
    let cloud = Store::open(c.path()).unwrap();
    let user = "alice";
    let read = |s: &Store, i: usize| {
        s.db()
            .query_row(
                "SELECT value,local,updated_at FROM sound_features WHERE recording=?",
                [format!("{i:064x}")],
                |r| Ok((r.get::<_, String>(0)?, r.get::<_, bool>(1)?, r.get::<_, i64>(2)?)),
            )
            .optional()
            .unwrap()
    };
    let second = SOUND.replace("120", "144");
    // Each host measured the same first recording independently. Rows from
    // other, previously linked hosts must never escape on this new link.
    for (s, start, value) in [(&home, 0, SOUND), (&cloud, 2 * PAGE, &second[..])] {
        let db = s.db();
        let tx = db.unchecked_transaction().unwrap();
        for i in (start..=start + 2 * PAGE).chain([0]) {
            tx.execute(
                "INSERT OR IGNORE INTO sound_features VALUES(?,?,90,1)",
                params![format!("{i:064x}"), value],
            )
            .unwrap();
        }
        tx.execute(
            "INSERT INTO sound_features VALUES(?,?,70,0)",
            params![format!("{:064x}", start + 1000), SOUND],
        )
        .unwrap();
        // The same recording has two independent generations of features.
        // Their page sizes intentionally differ so a shared cursor loses data.
        for i in start..start + PAGE + 7 {
            tx.execute(
                "INSERT INTO dna_features VALUES(?,?,91,1)",
                params![format!("{i:064x}"), DNA],
            )
            .unwrap();
        }
        tx.execute(
            "INSERT INTO dna_features VALUES(?,?,72,0)",
            params![format!("{:064x}", start + 1000), DNA],
        )
        .unwrap();
        Link::create(&tx, user, start == 0, "fixture", DEFAULT_CLOUD).unwrap();
        tx.commit().unwrap();
    }
    for i in 0..=4 {
        if i == 1 {
            home.db()
                .execute(
                    "INSERT INTO user_learning VALUES('alice','sound:transition','rise',101)",
                    [],
                )
                .unwrap();
        }
        let hlink = Link::get(&home.db(), user).unwrap().unwrap();
        let req = home.outgoing(user, &hlink, true).unwrap();
        let sent = json!(req);
        assert_eq!(
            sent["features"]["rows"].as_array().unwrap().len(),
            [0, PAGE, PAGE, 1, 0][i]
        );
        assert_eq!(
            sent["dnaFeatures"]["rows"].as_array().unwrap().len(),
            [0, PAGE, 7, 0, 0][i]
        );
        if i == 1 {
            assert_eq!(sent["page"]["sound"][0]["value"], "rise");
            assert_eq!(
                sent["dnaFeatures"]["rows"][0],
                json!({"recording":"0".repeat(64),"value":DNA})
            );
            let row = &sent["features"]["rows"][0];
            assert_eq!(row, &json!({"recording":"0".repeat(64),"value":SOUND}));
        }
        let receive = || {
            let clink = Link::get(&cloud.db(), user).unwrap().unwrap();
            cloud
                .exchange(
                    user,
                    &clink,
                    serde_json::from_value(sent.clone()).unwrap(),
                    hlink.received,
                )
                .unwrap()
        };
        let reply = receive();
        assert_eq!(
            json!(reply)["features"]["rows"].as_array().unwrap().len(),
            [PAGE, PAGE, 2, 0, 0][i]
        );
        assert_eq!(
            json!(reply)["dnaFeatures"]["rows"].as_array().unwrap().len(),
            [PAGE, 7, 0, 0, 0][i]
        );
        assert!(reply.valid_feature_ack(&req));
        if i == 2 {
            let mut mismatch = json!(reply);
            mismatch["dnaFeatures"]["after"] = sent["features"]["cursor"].clone();
            let swapped: Exchange = serde_json::from_value(mismatch).unwrap();
            assert!(!swapped.valid_feature_ack(&req));
        }
        let prior = read(&cloud, 1);
        let retry = receive();
        assert_eq!(json!(reply), json!(retry));
        assert_eq!(read(&cloud, 1), prior);
        home.exchange(user, &hlink, retry, req.page.cursor).unwrap();
    }
    assert_eq!(read(&home, 0), Some((SOUND.to_owned(), true, 90)));
    assert_eq!(read(&cloud, 0), Some((second.clone(), true, 90)));
    for i in 1..2 * PAGE {
        assert!(!read(&cloud, i).unwrap().1);
        assert!(!read(&home, i + 2 * PAGE).unwrap().1);
    }
    assert!(read(&cloud, 1000).is_none());
    assert!(read(&home, 1000 + 2 * PAGE).is_none());
    for store in [&home, &cloud] {
        assert_eq!(
            store
                .db()
                .query_row("SELECT count(*),sum(local) FROM dna_features", [], |r| Ok((
                    r.get::<_, usize>(0)?,
                    r.get::<_, usize>(1)?
                )))
                .unwrap(),
            (2 * (PAGE + 7) + 1, PAGE + 7)
        );
    }
    let next = || {
        let hlink = Link::get(&home.db(), user).unwrap().unwrap();
        json!(home.outgoing(user, &hlink, true).unwrap())["features"]["rows"].clone()
    };
    // A later local measurement supersedes an imported row exactly once.
    home.db()
        .execute(
            "UPDATE sound_features SET local=1,value=? WHERE recording=?",
            params![SOUND, format!("{:064x}", 4 * PAGE)],
        )
        .unwrap();
    assert_eq!(next(), json!([{"recording":format!("{:064x}",4*PAGE),"value":SOUND}]));
    detach(&home.db(), user).unwrap();
    assert_eq!(
        home.db()
            .query_row(
                "SELECT (SELECT count(*) FROM ps_dna_cursor)+(SELECT count(*) FROM ps_dna_ack)",
                [],
                |r| r.get::<_, usize>(0)
            )
            .unwrap(),
        0
    );
    Link::create(&home.db(), user, true, "new", DEFAULT_CLOUD).unwrap();
    assert_eq!(next(), json!([]));
}

#[test]
fn invalid_feature_pages_cannot_poison_an_empty_cache_or_acknowledge_edits() {
    let tmp = tempfile::tempdir().unwrap();
    let s = Store::open(tmp.path()).unwrap();
    let user = "alice";
    Link::create(&s.db(), user, false, "fixture", DEFAULT_CLOUD).unwrap();
    let link = Link::get(&s.db(), user).unwrap().unwrap();
    let page = json!({"cursor":1,"more":false,"changes":[],"learning":[],"deep":[],"radio":[],
                    "sound":[{"subject":"sound:transition","value":"steady","stamp":52}]});
    let m = json!({"recording":"a".repeat(64),"value":SOUND});
    for rows in [
        json!([m, m]),
        json!(vec![&m; PAGE + 1]),
        json!([{"recording":"A".repeat(64),"value":SOUND}]),
        json!([{"recording":"abc","value":SOUND}]),
        json!([{"recording":"a".repeat(64),"value":SOUND.replace("120","300")}]),
        json!([{"recording":"a".repeat(64),"value":SOUND.replace("45}",r#"45,"source":"/private"}"#)}]),
    ] {
        let data = json!({"pending":0,"page":page,"features":{"cursor":900,"after":0,"rows":rows}});
        let input = serde_json::from_value(data).unwrap();
        assert_eq!(s.exchange(user, &link, input, 0).err().unwrap().status, 400);
    }
    // An invalid enhancement must also roll back a valid basic page and
    // valid private preferences in the same exchange.
    let mut combined = json!({"pending":0,"page":page,"features":{"cursor":100,"after":0,"rows":[m]}});
    combined["page"]["dna"] = json!([{"subject":"dna:adaptive","value":"0","stamp":53}]);
    let enhanced = json!({"recording":"a".repeat(64),"value":DNA});
    for rows in [
        json!([enhanced, enhanced]),
        json!(vec![&enhanced; PAGE + 1]),
        json!([m]),
        json!([{"recording":"A".repeat(64),"value":DNA}]),
        json!([{"recording":"/private","value":DNA}]),
        json!([{"recording":"a".repeat(64),"value":DNA.replace("65","101")}]),
        json!([{"recording":"a".repeat(64),"value":DNA.replace("65",r#"65,"path":"private""#)}]),
    ] {
        combined["dnaFeatures"] = json!({"cursor":900,"after":0,"rows":rows});
        let input = serde_json::from_value(combined.clone()).unwrap();
        assert_eq!(s.exchange(user, &link, input, 0).err().unwrap().status, 400);
    }
    let mut illegal = json!({"pending":0,"page":page,"features":{"cursor":100,"after":0,"rows":[m]}});
    illegal["features"]["rows"][0]["path"] = json!("/private");
    assert!(serde_json::from_value::<Exchange>(illegal).is_err());
    assert_eq!(Link::get(&s.db(), user).unwrap().unwrap().received, 0);
    for table in [
        "ps_feature_cursor",
        "sound_features",
        "ps_dna_cursor",
        "dna_features",
        "user_learning",
    ] {
        assert_eq!(
            s.db()
                .query_row(&format!("SELECT count(*) FROM {table}"), [], |r| r.get::<_, i64>(0))
                .unwrap(),
            0
        );
    }
}

#[test]
fn dna_changes_are_private_bounded_and_replayed_once_after_a_sound_only_peer_upgrades() {
    for home in [true, false] {
        let tmp = tempfile::tempdir().unwrap();
        let store = Store::open(tmp.path()).unwrap();
        let play = format!("dna:play:{}", util::sha256_hex("song"));
        let evidence = format!("dna:evidence:{}", util::sha256_hex("song"));
        let user = "alice";
        {
            let db = store.db();
            db.execute(
                "INSERT INTO user_learning VALUES('alice','dna:exploration','steady',100),
                  ('alice','sound:transition','rise',90),('bob','dna:exploration','manual',110),
                  ('bob',?1,?2,120),('bob',?3,?4,125)",
                params![play, DNA, evidence, SOUND],
            )
            .unwrap();
            Link::create(&db, user, home, "fixture", DEFAULT_CLOUD).unwrap();
        }
        let read = || {
            let link = Link::get(&store.db(), user).unwrap().unwrap();
            store.outgoing(user, &link, false).unwrap().page
        };
        let mode = |name: &str| {
            store
                .db()
                .query_row(
                    "SELECT value FROM user_learning WHERE username=? AND subject='dna:exploration'",
                    [name],
                    |r| r.get::<_, String>(0),
                )
                .unwrap()
        };
        let mut page = json!({"cursor":0,"more":false,"changes":[],"learning":[],"radio":[],"deep":[],"sound":[]});
        receive_page(&store, user, page.clone(), 0).unwrap();
        let first = read();
        let initial = json!({"subject":"dna:exploration","value":"steady","stamp":100});
        assert_eq!(json!(first)["dna"], json!([initial]));
        assert_eq!(json!(first)["sound"].as_array().unwrap().len(), 1);
        receive_page(&store, user, page.clone(), first.cursor).unwrap();
        assert_eq!(read().len(), 0);
        page["dna"] = json!([]);
        receive_page(&store, user, page.clone(), first.cursor).unwrap();
        let replay = read();
        assert_eq!(replay.len(), 1);
        assert_eq!(json!(replay)["dna"], json!([initial]));
        let ack = replay.cursor;
        receive_page(&store, user, page.clone(), ack).unwrap();
        assert_eq!(read().len(), 0);

        page["cursor"] = json!(1);
        page["dna"] = json!([
            {"subject":"dna:exploration","value":"curious","stamp":100},
            {"subject":play,"value":DNA,"stamp":103},
            {"subject":evidence,"value":SOUND,"stamp":104}
        ]);
        for (field, wrong) in [
            ("dna", json!([initial, initial])),
            (
                "dna",
                json!([{"subject":"dna:exploration","value":"invalid","stamp":140}]),
            ),
            (
                "dna",
                json!([{"subject":"sound:transition","value":"rise","stamp":140}]),
            ),
            ("dna", json!([{"subject":play,"value":SOUND,"stamp":140}])),
            ("dna", json!([{"subject":evidence,"value":DNA,"stamp":140}])),
            (
                "dna",
                json!([{"subject":"dna:group:/private","value":"mute","stamp":140}]),
            ),
            ("dna", json!(vec![&initial; PAGE + 1])),
            ("sound", Value::Null),
            ("sound", json!([initial])),
            ("learning", json!([initial])),
        ] {
            let mut bad = page.clone();
            bad[field] = wrong;
            assert_eq!(receive_page(&store, user, bad, ack).err().unwrap().status, 400);
        }
        assert_eq!(Link::get(&store.db(), user).unwrap().unwrap().received, 0);
        assert_eq!(mode(user), "steady");
        receive_page(&store, user, page.clone(), ack).unwrap();
        assert_eq!(mode(user), if home { "curious" } else { "steady" });
        page["dna"][0]["stamp"] = json!(102);
        receive_page(&store, user, page, ack).unwrap();
        assert_eq!(mode(user), "curious");
        assert_eq!(mode("bob"), "manual");
        assert_eq!(read().len(), 0);
    }
}
