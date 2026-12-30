//! Only an explicit edit changes preferences. Consumption is a ranking signal,
//! never permission to remove a heart or to reveal another user's feedback.
use super::*;

#[derive(Default)]
pub(crate) struct Preferences {
    pub favorites: Vec<i64>,
    pub(super) versions: Vec<i64>,
    pub(super) liked: HashSet<i64>,
    pub(super) liked_at: HashMap<i64, i64>,
    pub archive: HashSet<i64>,
    pub excluded: HashSet<i64>,
    pub(super) similar: HashSet<i64>,
    pub(super) disliked: HashSet<i64>,
    pub(super) muted: HashSet<i64>,
    pub(super) snoozed: HashMap<i64, i64>,
}

pub(super) fn artist(t: &mirror::MTrack) -> String {
    let name = if t.artist.trim().is_empty() {
        &t.album_artist
    } else {
        &t.artist
    };
    match name.trim().to_lowercase().as_str() {
        "" | "未知" | "未知艺术家" | "未知歌手" | "unknown" | "unknown artist" | "various artists" | "群星" => {
            String::new()
        }
        s => s.into(),
    }
}

pub(super) fn album(t: &mirror::MTrack) -> Option<(String, String)> {
    let name = t.album.trim().to_lowercase();
    let credit = if t.album_artist.trim().is_empty() {
        artist(t)
    } else {
        t.album_artist.trim().to_lowercase()
    };
    if credit.is_empty() || matches!(name.as_str(), "" | "未知" | "未知专辑" | "unknown" | "unknown album") {
        return None;
    }
    Some((name, credit))
}

impl Preferences {
    pub fn decorate(&self, t: &mut Value) {
        let id = util::i(t, "id", 0);
        if id < 0 {
            t["favorite"] = json!(self.liked.contains(&id));
            t["archiveOnly"] = json!(self.archive.contains(&id));
            t["snoozedUntil"] = json!(self.snoozed.get(&id).copied().unwrap_or_default());
            t["disliked"] = json!(self.disliked.contains(&id));
            t["similar"] = json!(self.similar.contains(&id));
            t["artistMuted"] = json!(self.muted.contains(&id));
        }
    }

    pub fn decorate_tracks(&self, res: &mut Value) {
        if let Some(tracks) = res.get_mut("tracks").and_then(Value::as_array_mut) {
            for t in tracks {
                self.decorate(t);
            }
        }
    }

    pub fn feedback_json(&self, result: &mut Value) {
        result["snoozedUntil"] = json!(self.snoozed);
        result["dislikedIds"] = json!(self.disliked);
        result["similarIds"] = json!(self.similar);
        result["mutedArtistIds"] = json!(self.muted);
    }
}

#[derive(Clone, Copy)]
enum Edit {
    Like(Option<bool>),
    Archive(bool),
    Snooze(bool),
    Similar(bool),
    Dislike(bool),
    Mute(bool),
}

impl Store {
    pub(crate) fn preferences(&self, username: &str) -> ApiResult<Preferences> {
        let user = username.trim().to_lowercase();
        let db = self.read_db();
        let mut prefs = Preferences::default();
        let mut artists = HashSet::<String>::new();
        // One SQLite snapshot keeps mutually exclusive flags consistent.
        let mut st = db.prepare(
            "SELECT CAST(track_id AS TEXT), 'like', created_at, rowid FROM user_favorites WHERE username=?1
             UNION ALL SELECT CAST(track_id AS TEXT), 'archive', created_at, rowid FROM user_archive_only WHERE username=?1
             UNION ALL SELECT subject,kind,value,rowid FROM user_music_feedback
                WHERE username=?1 AND (kind!='snooze' OR value>?2) ORDER BY 3 DESC,4 DESC",
        )?;
        let mut rows = st.query(params![user, util::now_secs()])?;
        while let Some(row) = rows.next()? {
            let subject = row.get::<_, String>(0)?;
            let kind = row.get::<_, String>(1)?;
            if kind == "artist" {
                artists.insert(subject);
                continue;
            }
            let Ok(id) = subject.parse::<i64>() else { continue };
            match kind.as_str() {
                "preferredVersion" => prefs.versions.push(id),
                "like" => {
                    prefs.liked.insert(id);
                    prefs.liked_at.insert(id, row.get(2)?);
                    prefs.favorites.push(id);
                }
                "archive" => {
                    prefs.archive.insert(id);
                }
                "snooze" => {
                    prefs.snoozed.insert(id, row.get(2)?);
                }
                "similar" => {
                    prefs.similar.insert(id);
                }
                "disliked" => {
                    prefs.disliked.insert(id);
                }
                _ => continue,
            }
        }
        drop(rows);
        drop(st);
        drop(db);
        if !artists.is_empty() {
            if let Some(entry) = self.mirror_entry() {
                prefs.muted.extend(
                    entry
                        .tracks
                        .iter()
                        .filter(|t| artists.contains(&artist(t)))
                        .map(|t| t.id),
                );
            }
        }
        prefs
            .favorites
            .retain(|id| !prefs.archive.contains(id) && !prefs.disliked.contains(id));
        prefs
            .liked
            .retain(|id| !prefs.archive.contains(id) && !prefs.disliked.contains(id));
        prefs.excluded.extend(
            prefs
                .archive
                .iter()
                .chain(&prefs.muted)
                .chain(&prefs.disliked)
                .chain(prefs.snoozed.keys())
                .copied(),
        );
        if let Some(&earliest) = prefs.snoozed.values().min() {
            let mut revisions = self.personal_revisions.lock();
            let state = revisions.entry(user).or_default();
            if state.expires == 0 || earliest < state.expires {
                state.expires = earliest;
            }
        }
        Ok(prefs)
    }

    pub(crate) fn personal_preference(&self, username: &str, body: &Value) -> ApiResult<Value> {
        let choices = [
            "favorite",
            "archiveOnly",
            "snoozeDays",
            "similar",
            "disliked",
            "artistMuted",
        ];
        let mut chosen = choices.iter().filter(|&&k| body.get(k).is_some());
        let key = *chosen.next().ok_or_else(|| ApiError::bad("请指定一项偏好"))?;
        if chosen.next().is_some() {
            return util::fail(400, "每次只可修改一项偏好");
        }
        let flag = || body[key].as_bool().ok_or_else(|| ApiError::bad("无效的偏好值"));
        let edit = match key {
            "favorite" => Edit::Like(Some(flag()?)),
            "archiveOnly" => Edit::Archive(flag()?),
            "snoozeDays" => match body[key].as_i64() {
                Some(30) => Edit::Snooze(true),
                Some(0) => Edit::Snooze(false),
                _ => return util::fail(400, "仅支持暂停 30 天或立即恢复"),
            },
            "similar" => Edit::Similar(flag()?),
            "disliked" => Edit::Dislike(flag()?),
            "artistMuted" => Edit::Mute(flag()?),
            _ => unreachable!(),
        };
        let scope = util::st(body, "scope");
        let batch = body.get("ids");
        if (!scope.is_empty() && scope != "album")
            || (batch.is_some() && !scope.is_empty())
            || ((batch.is_some() || !scope.is_empty()) && !matches!(edit, Edit::Archive(_)))
        {
            return util::fail(400, "只有仅收录支持整张专辑或多选操作");
        }
        let mut id = body["id"].as_i64().unwrap_or_default();
        let mut ids = Vec::new();
        if let Some(batch) = batch {
            let items = batch.as_array().ok_or_else(|| ApiError::bad("请选择曲目"))?;
            if items.is_empty() || items.len() > 1000 {
                return util::fail(400, "每次请选择 1 至 1000 首歌");
            }
            let mut seen = HashSet::new();
            for item in items {
                let item = item
                    .as_i64()
                    .filter(|i| *i < 0)
                    .ok_or_else(|| ApiError::bad("只支持云端曲目"))?;
                if seen.insert(item) {
                    ids.push(item);
                }
            }
            if body.get("id").is_none() {
                id = ids[0];
            }
            if !seen.contains(&id) {
                return util::fail(400, "代表曲目必须包含在所选曲目中");
            }
        } else if scope == "album" {
            let library = self
                .mirror_entry()
                .ok_or_else(|| ApiError::not_found("媒体库暂不可用"))?;
            let key = library
                .track(id)
                .and_then(|t| album(t))
                .ok_or_else(|| ApiError::bad("专辑名或演唱者不明确，请使用多选"))?;
            ids.extend(
                library
                    .tracks
                    .iter()
                    .filter(|t| album(t).as_ref() == Some(&key))
                    .map(|t| t.id),
            );
        } else {
            ids.push(id);
        }
        self.apply_edit(username, id, &ids, edit)
    }

    pub(in crate::sources::store) fn set_legacy_like(
        &self,
        user: &str,
        id: i64,
        value: Option<bool>,
    ) -> ApiResult<Value> {
        self.apply_edit(user, id, &[id], Edit::Like(value))
    }

    fn apply_edit(&self, username: &str, id: i64, ids: &[i64], edit: Edit) -> ApiResult<Value> {
        let user = username.trim().to_lowercase();
        if user.is_empty() || id >= 0 {
            return util::fail(400, "请选择一首云端曲目");
        }
        let credit = if matches!(edit, Edit::Mute(_)) {
            let credit = self
                .mirror_entry()
                .and_then(|e| e.track(id).map(|t| artist(t)))
                .unwrap_or_default();
            if credit.is_empty() {
                return util::fail(400, "无法确定歌手，请单独设置歌曲");
            }
            credit
        } else {
            String::new()
        };
        let now = util::now_secs();
        let mut db = self.db();
        let tx = db.transaction()?;
        let before = tx.total_changes();
        for &track in ids {
            if !tx.query_row("SELECT EXISTS(SELECT 1 FROM source_tracks WHERE id=?)", [track], |r| {
                r.get::<_, bool>(0)
            })? {
                return util::fail(404, "部分曲目已不在媒体库，本次未修改");
            }
            let key = track.to_string();
            let set = |kind: &str, subject: &str, value: i64| -> rusqlite::Result<()> {
                if value == 0 {
                    tx.execute(
                        "DELETE FROM user_music_feedback WHERE username=? AND kind=? AND subject=?",
                        params![user, kind, subject],
                    )?;
                } else {
                    tx.execute(
                        "INSERT INTO user_music_feedback(username,kind,subject,value) VALUES(?,?,?,?)
                        ON CONFLICT(username,kind,subject) DO UPDATE SET value=excluded.value
                        WHERE kind='snooze' AND value<=?",
                        params![user, kind, subject, value, now],
                    )?;
                }
                Ok(())
            };
            match edit {
                Edit::Like(flag) => {
                    let like = match flag {
                        Some(v) => v,
                        None => !tx.query_row(
                            "SELECT EXISTS(SELECT 1 FROM user_favorites WHERE username=? AND track_id=?)",
                            params![user, track],
                            |r| r.get::<_, bool>(0),
                        )?,
                    };
                    Self::write_like(&tx, &user, track, like)?;
                }
                Edit::Archive(true) => {
                    Self::write_like(&tx, &user, track, false)?;
                    set("similar", &key, 0)?;
                    tx.execute(
                        "INSERT OR IGNORE INTO user_archive_only(username,track_id,created_at) VALUES(?,?,?)",
                        params![user, track, now],
                    )?;
                }
                Edit::Archive(false) => {
                    tx.execute(
                        "DELETE FROM user_archive_only WHERE username=? AND track_id=?",
                        params![user, track],
                    )?;
                }
                Edit::Snooze(value) => set("snooze", &key, if value { now + 30 * DAY } else { 0 })?,
                Edit::Mute(value) => set("artist", &credit, value as i64)?,
                Edit::Similar(value) => {
                    if value {
                        if tx.query_row(
                            "SELECT EXISTS(SELECT 1 FROM user_archive_only WHERE username=? AND track_id=?)",
                            params![user, track],
                            |r| r.get::<_, bool>(0),
                        )? {
                            return util::fail(409, "请先解除仅收录");
                        }
                        set("disliked", &key, 0)?;
                    }
                    set("similar", &key, value as i64)?;
                }
                Edit::Dislike(value) => {
                    if value {
                        Self::write_like(&tx, &user, track, false)?;
                        set("similar", &key, 0)?;
                    }
                    set("disliked", &key, value as i64)?;
                }
            }
        }
        let changed = tx.total_changes() != before;
        tx.commit()?;
        drop(db);
        if changed {
            self.personal_changed(&user);
        }
        let prefs = self.preferences(&user)?;
        let mut out = json!({"ok":true,"id":id,"affected":ids.len(),"affectedIds":ids});
        prefs.decorate(&mut out);
        Ok(out)
    }

    pub(in crate::sources::store) fn write_like(
        db: &Connection,
        user: &str,
        id: i64,
        liked: bool,
    ) -> rusqlite::Result<()> {
        if liked {
            db.execute(
                "INSERT OR IGNORE INTO user_favorites(username,track_id,created_at)
                SELECT ?,id,? FROM source_tracks WHERE id=?",
                params![user, util::now_secs(), id],
            )?;
            db.execute(
                "DELETE FROM user_archive_only WHERE username=? AND track_id=?",
                params![user, id],
            )?;
            db.execute(
                "DELETE FROM user_music_feedback WHERE username=? AND subject=? AND kind='disliked'",
                params![user, id.to_string()],
            )?;
        } else {
            db.execute(
                "DELETE FROM user_favorites WHERE username=? AND track_id=?",
                params![user, id],
            )?;
        }
        Ok(())
    }
}
