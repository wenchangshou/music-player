//! Only the chosen default is durable. Listening evidence follows the regular
//! playback path. The mood of a particular queue never leaves this request.
use super::*;

pub(super) struct Session {
    pub mode: String,
    pub steer: String,
    pub seed: i64,
    pub omit: Vec<i64>,
    pub recent: Vec<i64>,
    pub skips: Vec<i64>,
    pub boosts: Vec<i64>,
}

fn ids(body: &Value, field: &str, limit: usize) -> ApiResult<Vec<i64>> {
    let Some(v) = body.get(field) else {
        return Ok(Vec::new());
    };
    let list = v
        .as_array()
        .filter(|list| list.len() <= limit)
        .ok_or_else(|| ApiError::bad("电台曲目列表无效或过长"))?;
    list.iter()
        .map(|v| {
            v.as_i64()
                .filter(|id| *id < 0)
                .ok_or_else(|| ApiError::bad("电台需要曲库中的歌曲"))
        })
        .collect()
}

fn settings(db: &Connection, user: &str) -> rusqlite::Result<Value> {
    let (mode, version) = db
        .query_row(
            "SELECT value,updated_at FROM user_learning WHERE username=? AND subject='radio:mode'",
            [user],
            |r| Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?)),
        )
        .optional()?
        .unwrap_or_else(|| ("smart".into(), 0));
    Ok(json!({"mode":mode,"version":version}))
}

impl Store {
    pub(crate) fn valid_radio_mode(mode: &str) -> bool {
        matches!(
            mode,
            "smart" | "favorites" | "gems" | "nostalgia" | "night" | "classical" | "hifi"
        )
    }

    pub(super) fn radio_settings(&self, username: &str) -> ApiResult<Value> {
        Ok(settings(&self.read_db(), &username.trim().to_lowercase())?)
    }

    pub(crate) fn personal_radio(&self, username: &str, body: &Value) -> ApiResult<Value> {
        let user = username.trim().to_lowercase();
        if !crate::auth::NAME_RE.is_match(&user) {
            return util::fail(401, "请登录后再使用私人电台");
        }
        let edit = util::st(body, "edit");
        let mode = util::st(body, "mode");
        if (body.get("mode").is_some() || !edit.is_empty()) && !Self::valid_radio_mode(&mode) {
            return util::fail(400, "未知的私人电台");
        }
        if edit == "default" {
            let expected = body["expectedVersion"]
                .as_i64()
                .filter(|v| *v >= 0)
                .ok_or_else(|| ApiError::bad("缺少电台设置版本"))?;
            let mut db = self.db();
            let tx = db.transaction()?;
            if settings(&tx, &user)?["version"] != expected {
                return util::fail(409, "默认电台已在其他设备更新，请刷新后重试");
            }
            let changed = learning::save(&tx, &user, "radio:mode", &mode)?;
            let radio = settings(&tx, &user)?;
            tx.commit()?;
            drop(db);
            if changed != 0 {
                self.personal_changed(&user);
            }
            return Ok(json!({"ok":true,"radio":radio,"personalRevision":self.personal_revision(&user)}));
        }
        let steer = util::st(body, "steer");
        if !edit.is_empty() || !matches!(steer.as_str(), "" | "switch" | "more" | "explore") {
            return util::fail(400, "未知电台操作");
        }
        let radio = self.radio_settings(&user)?;
        let mut session = Session {
            mode: if mode.is_empty() {
                util::st(&radio, "mode")
            } else {
                mode
            },
            steer,
            seed: util::i(body, "seedId", 0).min(0),
            omit: ids(body, "excludeIds", 512)?,
            recent: ids(body, "recentIds", 12)?,
            skips: ids(body, "skipIds", 12)?,
            boosts: ids(body, "boostIds", 12)?,
        };
        let batch = util::token_hex(12);
        let now = util::now_secs();
        let tuning = self.tuning(&user)?;
        if tuning.pause_until > now {
            session.recent.clear();
            session.skips.clear();
            session.boosts.clear();
        }
        let tracks = match self.mirror_entry() {
            Some(entry) => self.radio_batch(&user, body, &session, &entry, &batch, now, &tuning)?,
            None => Vec::new(),
        };
        Ok(json!({"ok":true,"radio":radio,"mode":session.mode,"tracks":tracks,"batchId":batch}))
    }
}
