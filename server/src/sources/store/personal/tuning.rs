//! Per-account mix choices and historical intervals when playback did not train recommendations.
use super::*;
use serde::Serialize;

const PAUSE_SECONDS: i64 = 2 * 3600;

#[derive(Clone, Debug, Serialize, Eq, PartialEq)]
#[serde(rename_all = "camelCase")]
pub(crate) struct Tuning {
    pub familiar: i64,
    pub rediscover: i64,
    pub explore: i64,
    pub smart_mix: bool,
    pub taste: String,
    pub fatigue: String,
    pub pause_until: i64,
    pub version: i64,
}

impl Default for Tuning {
    fn default() -> Self {
        Self {
            familiar: 60,
            rediscover: 20,
            explore: 20,
            smart_mix: false,
            taste: "balanced".into(),
            fatigue: "balanced".into(),
            pause_until: 0,
            version: 0,
        }
    }
}

impl Tuning {
    pub(in crate::sources::store) fn settings(value: &Value) -> ApiResult<Self> {
        let ratio = |key: &str| {
            value[key]
                .as_i64()
                .filter(|n| (0..=100).contains(n))
                .ok_or_else(|| ApiError::bad("推荐比例必须为 0 到 100 的整数"))
        };
        let familiar = ratio("familiar")?;
        let rediscover = ratio("rediscover")?;
        let explore = ratio("explore")?;
        if familiar + rediscover + explore != 100 {
            return util::fail(400, "三项推荐比例之和必须为 100%");
        }
        let taste = value["taste"].as_str().unwrap_or_default();
        let fatigue = value["fatigue"].as_str().unwrap_or_default();
        if !matches!(taste, "balanced" | "recent" | "longTerm")
            || !matches!(fatigue, "balanced" | "gentle" | "strong" | "off")
        {
            return util::fail(400, "无效的口味或降频选项");
        }
        Ok(Self {
            familiar,
            rediscover,
            explore,
            smart_mix: match value.get("smartMix") {
                Some(Value::Bool(v)) => *v,
                None => false,
                _ => return util::fail(400, "智能比例开关无效"),
            },
            taste: taste.into(),
            fatigue: fatigue.into(),
            pause_until: 0,
            version: 0,
        })
    }

    pub(in crate::sources::store) fn load(db: &Connection, user: &str, now: i64) -> rusqlite::Result<Self> {
        let row = db
            .query_row(
                "SELECT familiar,rediscover,explore,taste,fatigue,version,smart_mix,
                    (SELECT until FROM user_learning_pauses WHERE username=?1 AND started_at<=?2 ORDER BY started_at DESC LIMIT 1)
             FROM user_tuning WHERE username=?1",
                params![user, now],
                |r| {
                    Ok(Self {
                        familiar: r.get(0)?,
                        rediscover: r.get(1)?,
                        explore: r.get(2)?,
                        taste: r.get(3)?,
                        fatigue: r.get(4)?,
                        version: r.get(5)?,
                        smart_mix: r.get(6)?,
                        pause_until: r.get::<_, Option<i64>>(7)?.filter(|&end| end > now).unwrap_or(0),
                    })
                },
            )
            .optional()?;
        Ok(row.unwrap_or_default())
    }

    pub(in crate::sources::store) fn save(&self, db: &Connection, user: &str) -> rusqlite::Result<()> {
        db.execute(
            "INSERT INTO user_tuning(username,version,familiar,rediscover,explore,taste,fatigue,smart_mix) VALUES(?,?,?,?,?,?,?,?)
             ON CONFLICT(username) DO UPDATE SET version=excluded.version,familiar=excluded.familiar,
                rediscover=excluded.rediscover,explore=excluded.explore,taste=excluded.taste,fatigue=excluded.fatigue,smart_mix=excluded.smart_mix",
            params![
                user,
                self.version,
                self.familiar,
                self.rediscover,
                self.explore,
                self.taste,
                self.fatigue,
                self.smart_mix
            ],
        )?;
        Ok(())
    }
}

// An offline device can submit a play well after the account has resumed learning.
// Use the indexed interval immediately preceding the play, not today's switch.
pub(crate) fn learning_paused(db: &Connection, user: &str, at: i64) -> ApiResult<bool> {
    Ok(db
        .query_row(
            "SELECT until>?2 FROM user_learning_pauses WHERE username=?1 AND started_at<=?2 ORDER BY started_at DESC LIMIT 1",
            params![user, at],
            |r| r.get(0),
        )
        .optional()?
        .unwrap_or(false))
}

impl Store {
    fn schedule_resume(&self, user: &str, until: i64) {
        if until > 0 {
            let mut revisions = self.personal_revisions.lock();
            let state = revisions.entry(user.to_owned()).or_default();
            if state.expires == 0 || until < state.expires {
                state.expires = until;
            }
        }
    }

    pub(crate) fn tuning(&self, username: &str) -> ApiResult<Tuning> {
        let user = username.trim().to_lowercase();
        let current = Tuning::load(&self.read_db(), &user, util::now_secs())?;
        self.schedule_resume(&user, current.pause_until);
        Ok(current)
    }

    pub(crate) fn personal_tuning(&self, username: &str, body: &Value) -> ApiResult<Value> {
        let user = username.trim().to_lowercase();
        if !crate::auth::NAME_RE.is_match(&user) {
            return util::fail(401, "请登录后再调整推荐");
        }
        let expected = body["expectedVersion"]
            .as_i64()
            .filter(|&n| n >= 0)
            .ok_or_else(|| ApiError::bad("缺少有效的推荐设置版本"))?;
        let mut db = self.db();
        let tx = db.transaction()?;
        let now = util::now_secs();
        let current = Tuning::load(&tx, &user, now)?;
        if current.version != expected {
            return util::fail(409, "其他设备已更改推荐设置，请刷新后再试");
        }
        let mut next = current.clone();
        match (body.get("tuning"), body.get("pauseLearning")) {
            (Some(value), None) => {
                next = Tuning::settings(value)?;
                if value.get("smartMix").is_none() {
                    next.smart_mix = current.smart_mix;
                }
                next.version = current.version;
                next.pause_until = current.pause_until;
            }
            (None, Some(Value::Bool(on))) => {
                if *on && current.pause_until == 0 {
                    next.pause_until = now + PAUSE_SECONDS;
                    tx.execute(
                        "INSERT INTO user_learning_pauses(username,started_at,until) VALUES(?,?,?)
                        ON CONFLICT(username,started_at) DO UPDATE SET until=excluded.until",
                        params![user, now, next.pause_until],
                    )?;
                } else if !*on && current.pause_until > 0 {
                    next.pause_until = 0;
                    tx.execute(
                        "UPDATE user_learning_pauses SET until=?2 WHERE username=?1 AND until>?2",
                        params![user, now],
                    )?;
                }
            }
            _ => return util::fail(400, "请单独修改推荐设置或暂停学习状态"),
        }
        let changed = next != current;
        if changed {
            next.version += 1;
            next.save(&tx, &user)?;
        }
        tx.commit()?;
        if changed {
            self.personal_changed(&user);
        }
        self.schedule_resume(&user, next.pause_until);
        Ok(json!({"ok":true,"tuning":next,"personalRevision":self.personal_revision(&user)}))
    }

    pub(crate) fn retire_personal_account(&self, username: &str) -> ApiResult<()> {
        let user = username.trim().to_lowercase();
        let mut db = self.db();
        let tx = db.transaction()?;
        super::super::cross_sync::detach(&tx, &user)?;
        // A later registration may reuse this login. Retain the former user's
        // data under a non-loginable ID, never seed it into a new binding.
        let retired = format!("retired:{}", util::token_hex(16));
        for table in [
            "play_events",
            "user_favorites",
            "user_music_feedback",
            "user_archive_only",
        ] {
            tx.execute(
                &format!("UPDATE {table} SET username=? WHERE username=?"),
                params![retired, user],
            )?;
        }
        tx.execute("DELETE FROM user_learning WHERE username=?", [&user])?;
        tx.execute("DELETE FROM user_learning_pauses WHERE username=?", [&user])?;
        tx.execute("DELETE FROM user_tuning WHERE username=?", [&user])?;
        tx.commit()?;
        self.personal_changed(&user);
        Ok(())
    }
}

// Read settings and intervals in a single snapshot. Preserve closed intervals as
// well as the active one because play reports can arrive after a restore.
pub(in crate::sources::store) fn export(db: &Connection) -> rusqlite::Result<Vec<Value>> {
    let mut st = db.prepare(
        "SELECT t.username,t.version,t.familiar,t.rediscover,t.explore,t.taste,t.fatigue,p.started_at,p.until,t.smart_mix
         FROM user_tuning t LEFT JOIN user_learning_pauses p ON t.username=p.username AND p.started_at<p.until
         ORDER BY t.username,p.started_at",
    )?;
    let mut rows = st.query([])?;
    let mut out: Vec<Value> = Vec::new();
    while let Some(row) = rows.next()? {
        let user = row.get::<_, String>(0)?;
        if !out.last().is_some_and(|item| item["username"] == user) {
            out.push(json!({
                "username":user,"version":row.get::<_,i64>(1)?,
                "familiar":row.get::<_,i64>(2)?,"rediscover":row.get::<_,i64>(3)?,"explore":row.get::<_,i64>(4)?,
                "taste":row.get::<_,String>(5)?,"fatigue":row.get::<_,String>(6)?,"smartMix":row.get::<_,bool>(9)?,"pauses":[]
            }));
        }
        if let Some(start) = row.get::<_, Option<i64>>(7)? {
            out.last_mut().unwrap()["pauses"]
                .as_array_mut()
                .unwrap()
                .push(json!([start, row.get::<_, i64>(8)?]));
        }
    }
    Ok(out)
}

// The user-data importer merges records. Never replace an existing listener's
// settings or resurrect a pause that they have already ended.
pub(in crate::sources::store) fn restore(db: &Connection, item: &Value, now: i64) -> ApiResult<bool> {
    let user = item["username"].as_str().unwrap_or_default().trim().to_lowercase();
    if !crate::auth::NAME_RE.is_match(&user) {
        return Ok(false);
    }
    let mut setting = Tuning::settings(item)?;
    let Some(version) = item["version"]
        .as_i64()
        .filter(|n| (1..=9_007_199_254_740_000).contains(n))
    else {
        return Ok(false);
    };
    setting.version = version;
    let Some(windows) = item["pauses"].as_array() else {
        return Ok(false);
    };
    let tx = db.unchecked_transaction()?;
    if tx.query_row(
        "SELECT EXISTS(SELECT 1 FROM user_tuning WHERE username=?)",
        [&user],
        |r| r.get::<_, bool>(0),
    )? {
        return Ok(false);
    }
    setting.save(&tx, &user)?;
    let mut previous_end = 0;
    for window in windows {
        let (Some(start), Some(end)) = (window[0].as_i64(), window[1].as_i64()) else {
            return Ok(false);
        };
        if start <= 0 || start < previous_end || start > now || end <= start || end - start > PAUSE_SECONDS {
            return Ok(false);
        }
        tx.execute(
            "INSERT INTO user_learning_pauses(username,started_at,until) VALUES(?,?,?)",
            params![user, start, end],
        )?;
        previous_end = end;
    }
    tx.commit()?;
    Ok(true)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn edit(version: i64) -> Value {
        json!({"expectedVersion":version, "tuning":{
            "familiar": 50, "rediscover": 5, "explore":45, "taste":"recent","fatigue":"strong"
        }})
    }

    #[test]
    fn validates_the_entire_edit_and_rejects_stale_writers() {
        let tmp = tempfile::tempdir().unwrap();
        let s = Store::open(tmp.path()).unwrap();
        let user = "alice";
        let revision = s.personal_revision(user);
        assert_eq!(s.tuning(user).unwrap(), Tuning::default());
        assert_eq!(s.personal_tuning("", &edit(0)).unwrap_err().status, 401);
        assert_eq!(
            s.personal_tuning(user, &json!({"pauseLearning":true}))
                .unwrap_err()
                .status,
            400
        );
        let mut both = edit(0);
        both["pauseLearning"] = json!(true);
        assert_eq!(s.personal_tuning(user, &both).unwrap_err().status, 400);
        for (key, bad) in [
            ("familiar", json!(49)),
            ("rediscover", json!(5.0)),
            ("explore", json!("45")),
            ("taste", json!("never")),
            ("fatigue", json!(null)),
        ] {
            let mut request = edit(0);
            request["tuning"][key] = bad;
            assert_eq!(s.personal_tuning(user, &request).unwrap_err().status, 400);
        }
        assert_eq!(s.personal_revision(user), revision);
        let saved = s.personal_tuning(" ALICE ", &edit(0)).unwrap();
        assert_eq!(saved["tuning"]["version"], 1);
        assert_eq!(saved["tuning"]["pauseUntil"], 0);
        assert_ne!(saved["personalRevision"], revision);
        assert_eq!(s.personal_tuning(user, &edit(1)).unwrap(), saved);
        let old = json!({"expectedVersion":0,"pauseLearning":true});
        assert_eq!(s.personal_tuning(user, &old).unwrap_err().status, 409);
        assert_eq!(s.tuning("bob").unwrap(), Tuning::default());
        drop(s);
        let s = Store::open(tmp.path()).unwrap();
        let profile = s.sync_profile(&[], &[], None, &[], &[], "Android", user).unwrap();
        assert_eq!(profile["tuning"], saved["tuning"]);
    }

    #[test]
    fn concurrent_clients_get_one_commit_and_one_conflict() {
        let tmp = tempfile::tempdir().unwrap();
        let s = Store::open(tmp.path()).unwrap();
        let first = s.clone();
        let start = std::sync::Arc::new(std::sync::Barrier::new(2));
        let ready = start.clone();
        let a = std::thread::spawn(move || {
            ready.wait();
            first.personal_tuning("alice", &edit(0))
        });
        start.wait();
        let b = s.personal_tuning("alice", &json!({"expectedVersion":0,"pauseLearning":true}));
        let results = [a.join().unwrap(), b];
        assert_eq!(results.iter().filter(|x| x.is_ok()).count(), 1);
        assert_eq!(results.iter().find_map(|x| x.as_ref().err()).unwrap().status, 409);
        assert_eq!(s.tuning("alice").unwrap().version, 1);
    }

    #[test]
    fn pause_uses_play_time_and_preserves_earlier_expiry_and_history() {
        let tmp = tempfile::tempdir().unwrap();
        let s = Store::open(tmp.path()).unwrap();
        let now = util::now_secs();
        let u = "alice";
        let revision = s.personal_revision(u);
        s.schedule_resume(u, now + 100);
        let start = s
            .personal_tuning(u, &json!({"expectedVersion":0,"pauseLearning":true}))
            .unwrap();
        let end = start["tuning"]["pauseUntil"].as_i64().unwrap();
        assert!((now + PAUSE_SECONDS..=util::now_secs() + PAUSE_SECONDS).contains(&end));
        assert_eq!(s.personal_revisions.lock()[u].expires, now + 100);
        assert_ne!(s.personal_revision(u), revision);
        let begin = end - PAUSE_SECONDS;
        {
            let db = s.db();
            for (at, paused) in [(begin - 1, false), (begin, true), (end - 1, true), (end, false)] {
                assert_eq!(learning_paused(&db, u, at).unwrap(), paused);
            }
            assert!(!learning_paused(&db, "bob", begin).unwrap());
            // Simulate an interval started a minute ago, then resume from another client.
            db.execute(
                "UPDATE user_learning_pauses SET started_at=started_at-60, until=until-60",
                [],
            )
            .unwrap();
        }
        let modified = s.personal_tuning(u, &edit(1)).unwrap();
        assert_eq!(modified["tuning"]["pauseUntil"], end - 60);
        let resumed = s
            .personal_tuning(u, &json!({"expectedVersion":2,"pauseLearning":false}))
            .unwrap();
        assert_eq!(resumed["tuning"]["pauseUntil"], 0);
        assert_eq!(resumed["tuning"]["explore"], 45);
        assert!(learning_paused(&s.read_db(), u, begin - 30).unwrap());
        assert!(!learning_paused(&s.read_db(), u, util::now_secs()).unwrap());
        let before = s.personal_revision(u);
        s.schedule_resume(u, now - 1);
        let after = s.personal_revision(u);
        assert_ne!(before, after);
        assert_eq!(s.personal_revision(u), after);
    }

    #[test]
    fn backup_round_trips_pause_history_and_never_overwrites_live_choices() {
        let tmp = tempfile::tempdir().unwrap();
        let s = Store::open(&tmp.path().join("source")).unwrap();
        let u = "alice";
        s.personal_tuning(u, &edit(0)).unwrap();
        s.personal_tuning(u, &json!({"expectedVersion":1,"pauseLearning":true}))
            .unwrap();
        s.personal_tuning("bob", &edit(0)).unwrap();
        let backup = s.export_user_backup();
        assert_eq!(backup["counts"]["userTuning"], 2);
        let copy = Store::open(&tmp.path().join("dest")).unwrap();
        let mut malformed = backup.clone();
        malformed["userTuning"][0]["pauses"]
            .as_array_mut()
            .unwrap()
            .push(json!([1, 9000]));
        malformed["userTuning"][1]["familiar"] = json!(-100);
        assert_eq!(copy.import_user_backup(&malformed)["restored"]["userTuning"], 0);
        assert_eq!(copy.tuning(u).unwrap(), Tuning::default());
        assert!(!learning_paused(&copy.read_db(), u, util::now_secs()).unwrap());
        assert_eq!(copy.import_user_backup(&backup)["restored"]["userTuning"], 2);
        assert_eq!(copy.tuning(u).unwrap(), s.tuning(u).unwrap());
        assert!(learning_paused(&copy.read_db(), u, util::now_secs()).unwrap());
        copy.personal_tuning(u, &json!({"expectedVersion":2,"pauseLearning":false}))
            .unwrap();
        assert_eq!(copy.import_user_backup(&backup)["restored"]["userTuning"], 0);
        assert_eq!(copy.tuning(u).unwrap().pause_until, 0);
        copy.retire_personal_account(u).unwrap();
        assert_eq!(copy.tuning(u).unwrap(), Tuning::default());
        assert_eq!(copy.tuning("bob").unwrap().version, 1);
    }
}
