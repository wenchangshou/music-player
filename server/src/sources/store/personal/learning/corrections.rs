//! Explicit corrections are account decisions, not synthetic plays. Store portable
//! targets; a peer may have another local id, or no copy of this track yet.
use super::*;
pub(super) const SCENE: &str = "deep:scene";
pub(super) const IGNORE: &str = "deep:ignore:";
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Correction {
    pub signal: String,
    pub name: String,
    pub target: String,
    pub facet: usize,
    pub scene: usize,
}

fn play_id(id: &str) -> bool {
    (1..=128).contains(&id.len()) && id.bytes().all(|c| c.is_ascii_alphanumeric() || b"_.:-".contains(&c))
}
fn digest(s: &str) -> bool {
    s.len() == 64 && s.bytes().all(|b| b.is_ascii_hexdigit())
}
impl Correction {
    fn subject(&self) -> Option<String> {
        if !clean(&self.name) || !clean(&self.target) || self.scene >= 10 {
            return None;
        }
        let dimension = self.facet;
        let scene = self.scene;
        match self.signal.as_str() {
            "later" | "tired" if dimension == 0 && scene == 0 && digest(&self.target) => {
                Some(format!("deep:rest:{}", self.target))
            }
            "ignorePlay" if dimension == 0 && scene == 0 && play_id(&self.target) => {
                Some(format!("{IGNORE}{}", self.target))
            }
            "sceneLess" | "sceneMore" if matches!(dimension, 0 | 2 | 6) => Some(format!(
                "deep:context:{}",
                util::sha256_hex(format!("{scene}/{dimension}/{}", self.target.to_lowercase()))
            )),
            "lessStyle" | "lessArtist" | "more"
                if scene == 0
                    && match self.signal.as_str() {
                        "lessStyle" => dimension == 2,
                        "lessArtist" => dimension == 0,
                        _ => matches!(dimension, 0 | 2 | 6),
                    } =>
            {
                Some(format!(
                    "deep:trait:{}",
                    util::sha256_hex(format!("{dimension}/{}", self.target.to_lowercase()))
                ))
            }
            _ => None,
        }
    }
    pub fn description(&self) -> String {
        let action = match self.signal.as_str() {
            "later" => "暂时不想听",
            "tired" => "最近听腻了",
            "lessArtist" => "少推荐这位歌手",
            "lessStyle" => "少推荐这种曲风",
            "more" => "多推荐类似音乐",
            "sceneMore" => "此时多听",
            "sceneLess" => "此时少听",
            _ => "这次播放不参与学习",
        };
        if self.signal.starts_with("scene") {
            format!("{} · {action} · {}", scene_name(self.scene), self.name)
        } else {
            format!("{action} · {}", self.name)
        }
    }
}

pub(super) fn scene_name(index: usize) -> String {
    format!(
        "{} · {}",
        if index >= 5 { "周末" } else { "工作日" },
        PERIODS[index % 5]
    )
}
pub(super) fn slot(local: i64) -> usize {
    period(local) + usize::from(weekend(local)) * 5
}
pub(super) fn valid(subject: &str, value: &str) -> bool {
    if subject.len() > 240 || value.len() > 1024 {
        return false;
    }
    if subject == SCENE {
        return matches!(value, "0" | "1");
    }
    if value == "0" {
        return subject.strip_prefix(IGNORE).is_some_and(play_id)
            || ["deep:context:", "deep:rest:", "deep:trait:"]
                .iter()
                .any(|k| subject.strip_prefix(k).is_some_and(digest));
    }
    serde_json::from_str::<Correction>(value).is_ok_and(|x| x.subject().as_deref() == Some(subject))
}

pub(super) fn edit(store: &Store, tx: &Connection, user: &str, body: &Value, now: i64) -> ApiResult<()> {
    match body["edit"].as_str() {
        Some("scene") => {
            let enabled = body["enabled"]
                .as_bool()
                .ok_or_else(|| ApiError::bad("请指定是否开启场景推荐"))?;
            save(tx, user, SCENE, if enabled { "1" } else { "0" })?;
        }
        Some("undoDeep") => {
            let key = util::st(body, "key");
            if key == SCENE || !valid(&key, "0") {
                return util::fail(400, "反馈标识无效");
            }
            let version = body["version"]
                .as_i64()
                .filter(|v| *v > 0)
                .ok_or_else(|| ApiError::bad("缺少反馈版本"))?;
            if tx.execute(
                "UPDATE user_learning SET value='0',updated_at=MAX(updated_at+1,?)
                WHERE username=? AND subject=? AND updated_at=? AND value!='0'",
                params![util::now_ms(), user, key, version],
            )? == 0
            {
                return util::fail(409, "反馈已变化，请刷新后重试");
            }
        }
        Some("deep") => {
            let id = body["id"]
                .as_i64()
                .filter(|id| *id < 0)
                .ok_or_else(|| ApiError::bad("请先选择曲库中的歌曲"))?;
            let library = store
                .mirror_entry()
                .ok_or_else(|| ApiError::not_found("曲库暂不可用"))?;
            let t = library
                .track(id)
                .ok_or_else(|| ApiError::not_found("歌曲已不在曲库中"))?;
            let mut item = Correction {
                signal: util::st(body, "signal"),
                name: label(&t.title),
                target: String::new(),
                facet: 0,
                scene: 0,
            };
            match item.signal.as_str() {
                "later" | "tired" => {
                    item.target = key(&t.title, &t.artist, &t.album);
                }
                "ignorePlay" => {
                    // Never fall through to an older, meaningful listen when the most
                    // recent one was paused, cleared or came from a legacy client.
                    item.target = tx
                        .query_row(
                            "SELECT play_id FROM (
                           SELECT username,play_id,played_at,intent FROM play_events
                           WHERE username=? AND track_id=? ORDER BY played_at DESC,play_id DESC,id DESC LIMIT 1
                         ) p WHERE play_id<>'' AND intent!='paused'
                         AND NOT EXISTS(SELECT 1 FROM user_learning_pauses WHERE username=p.username
                             AND p.played_at>=started_at AND p.played_at<until)
                         AND NOT EXISTS(SELECT 1 FROM user_learning WHERE username=p.username AND subject LIKE 'clear:%'
                             AND p.played_at BETWEEN CAST(value AS INTEGER) AND CAST(substr(subject,7) AS INTEGER))",
                            params![user, id],
                            |r| r.get(0),
                        )
                        .optional()?
                        .ok_or_else(|| ApiError::bad("最近一次播放未上报或已不参与学习"))?;
                }
                "lessStyle" | "lessArtist" | "more" | "sceneMore" | "sceneLess" => {
                    let tags = labels(t, "", "");
                    if item.signal.starts_with("scene") {
                        item.scene = slot(now + offset(body, now) * 60);
                    }
                    item.facet = match item.signal.as_str() {
                        "lessArtist" => 0,
                        "lessStyle" => 2,
                        _ => [2, 6, 0].into_iter().find(|&i| !tags[i].is_empty()).unwrap_or(0),
                    };
                    item.target = tags[item.facet].clone();
                    item.name = item.target.clone();
                }
                _ => return util::fail(400, "未知推荐反馈"),
            }
            let k = item
                .subject()
                .ok_or_else(|| ApiError::bad("曲目缺少对应标签或有效播放标识"))?;
            let v = serde_json::to_string(&item).map_err(|_| ApiError::bad("反馈无效"))?;
            if !valid(&k, &v) {
                return util::fail(400, "反馈内容过长");
            }
            // Renewing a cooldown deliberately moves its start time. The
            // timestamp doubles as an optimistic version for cross-device undo.
            tx.execute("INSERT INTO user_learning(username,subject,value,updated_at) VALUES(?,?,?,?)
             ON CONFLICT(username,subject) DO UPDATE SET value=excluded.value,updated_at=MAX(updated_at+1,excluded.updated_at)",
             params![user,k,v,util::now_ms()])?;
        }
        _ => return util::fail(400, "未知推荐操作"),
    }
    Ok(())
}
