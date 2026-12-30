//! User-specific recording choices are stored by library track ID. Group
//! membership is always rediscovered from the current enabled library.
use super::*;
use crate::mirror::versions::{RecordingIndex, VersionView};
use std::sync::Weak;

pub(in crate::sources::store) struct IndexCache {
    entry: Weak<mirror::Entry>,
    index: Arc<RecordingIndex>,
}

impl Store {
    pub(in crate::sources::store) fn recording_index(&self, entry: &Arc<mirror::Entry>) -> ApiResult<Arc<RecordingIndex>> {
        let mut cache = self.recording_index.lock();
        let weak = Arc::downgrade(entry);
        if let Some(snapshot) = cache.as_ref().filter(|s| s.entry.ptr_eq(&weak)) {
            return Ok(snapshot.index.clone());
        }
        // ISRC is optional source metadata, not present on the device mirror.
        // Only read it once per immutable library snapshot.
        let mut codes = HashMap::new();
        {
            let db = self.read_db();
            let mut st = db.prepare(
                "SELECT id,COALESCE(json_extract(meta_json,'$.isrc'),json_extract(meta_json,'$.ISRC'))
                FROM source_tracks WHERE instr(lower(meta_json),'isrc')>0 AND json_valid(meta_json)",
            )?;
            let mut rows = st.query([])?;
            while let Some(row) = rows.next()? {
                if let Ok(raw) = row.get::<_, String>(1) {
                    if let Some(code) = mirror::versions::valid_isrc(&raw) {
                        codes.insert(row.get(0)?, code);
                    }
                }
            }
        }
        let index = Arc::new(RecordingIndex::build(entry, &codes));
        *cache = Some(IndexCache {
            entry: weak,
            index: index.clone(),
        });
        Ok(index)
    }

    pub(crate) fn version_view(&self, prefs: &Preferences) -> ApiResult<VersionView> {
        let Some(entry) = self.mirror_entry() else {
            return Ok(VersionView::default());
        };
        Ok(VersionView::new(self.recording_index(&entry)?, &prefs.versions, HashMap::new()))
    }

    pub(super) fn weighted_versions(
        &self,
        entry: &Arc<mirror::Entry>,
        prefs: &Preferences,
        history: &HashMap<i64, Listening>,
        tuning: &Tuning,
    ) -> ApiResult<VersionView> {
        let mut weights: HashMap<i64, i64> = HashMap::new();
        let recent = util::now_secs() - 7 * DAY;
        for (&id, h) in history {
            if !entry.by_id.contains_key(&id) {
                continue;
            }
            let weight = h.affinity(tuning).min(116) + if h.last_effective > recent { 12 } else { 0 } - h.skips.min(3) * 5;
            if weight != 0 {
                weights.insert(id, weight);
            }
        }
        for (flag, ids) in [(200, &prefs.liked), (40, &prefs.similar), (-400, &prefs.excluded)] {
            for &id in ids {
                if entry.by_id.contains_key(&id) {
                    *weights.entry(id).or_default() += flag;
                }
            }
        }
        Ok(VersionView::new(self.recording_index(entry)?, &prefs.versions, weights))
    }

    // Keystrokes in a search box must not each rescan the listening journal.
    // Cache only bounded, private results, keyed by BOTH username and revision.
    pub(crate) fn search_versions(&self, username: &str) -> ApiResult<Arc<VersionView>> {
        let user = username.trim().to_lowercase();
        let revision = self.personal_revision(&user);
        if let Some((_, view)) = self.search_cache.lock().get(&user).filter(|(r, _)| *r == revision) {
            return Ok(view.clone());
        }
        let Some(entry) = self.mirror_entry() else {
            return Ok(Arc::new(VersionView::default()));
        };
        let prefs = self.preferences(&user)?;
        let history = self.listening_days(&user, util::now_secs())?;
        let tuning = self.tuning(&user)?;
        let view = Arc::new(self.weighted_versions(&entry, &prefs, &history, &tuning)?);
        self.cache_search_versions(&user, &revision, &view);
        Ok(view)
    }

    pub(super) fn cache_search_versions(&self, user: &str, revision: &str, view: &Arc<VersionView>) {
        if self.personal_revision(user) != revision {
            return;
        }
        let mut cache = self.search_cache.lock();
        if cache.len() >= 8 && !cache.contains_key(user) {
            cache.clear();
        }
        cache.insert(user.to_owned(), (revision.to_owned(), view.clone()));
    }

    pub(crate) fn track_versions(&self, username: &str, body: &Value, write: bool) -> ApiResult<Value> {
        let user = username.trim().to_lowercase();
        let id = body["id"].as_i64().unwrap_or_default();
        if user.is_empty() || id >= 0 {
            return util::fail(400, "请选择一首云端曲目");
        }
        let e = self.mirror_entry().ok_or_else(|| ApiError::not_found("媒体库暂不可用"))?;
        if e.track(id).is_none() {
            return util::fail(404, "曲目已不在媒体库");
        }
        let index = self.recording_index(&e)?;
        let ids = index.group(id).unwrap_or(std::slice::from_ref(&id));
        if write {
            let enable = body["preferred"]
                .as_bool()
                .ok_or_else(|| ApiError::bad("请明确设置或取消偏爱版本"))?;
            if ids.len() < 2 {
                return util::fail(409, "此曲目没有可切换的版本，请刷新");
            }
            let mut db = self.db();
            let tx = db.transaction()?;
            if !tx.query_row(
                "SELECT EXISTS(SELECT 1 FROM source_tracks t JOIN sources s ON t.source_id=s.id WHERE t.id=? AND s.enabled=1)",
                [id],
                |r| r.get::<_, bool>(0),
            )? {
                return util::fail(404, "该版本已不可用");
            }
            let previous: Vec<i64> = {
                let mut st=tx.prepare("SELECT CAST(subject AS INTEGER) FROM user_music_feedback WHERE username=? AND kind='preferredVersion' ORDER BY value DESC,rowid DESC")?;
                let rows = st.query_map([&user], |r| r.get::<_, i64>(0))?;
                rows.collect::<rusqlite::Result<Vec<_>>>()?
                    .into_iter()
                    .filter(|i| ids.contains(i))
                    .collect()
            };
            if !enable && previous.first().is_some_and(|cur| *cur != id) {
                return util::fail(409, "偏爱版本已在其他设备修改，请刷新后再试");
            }
            let changed = if enable {
                previous.as_slice() != [id]
            } else {
                !previous.is_empty()
            };
            if changed {
                for old in previous {
                    tx.execute(
                        "DELETE FROM user_music_feedback WHERE username=? AND kind='preferredVersion' AND subject=?",
                        params![user, old.to_string()],
                    )?;
                }
                if enable {
                    tx.execute(
                        "INSERT INTO user_music_feedback(username,kind,subject,value) VALUES(?,'preferredVersion',?,?)",
                        params![user, id.to_string(), util::now_ms()],
                    )?;
                }
            }
            tx.commit()?;
            drop(db);
            if changed {
                self.personal_changed(&user);
            }
        }
        let prefs = self.preferences(&user)?;
        let view = VersionView::new(index.clone(), &prefs.versions, HashMap::new());
        let tracks: Vec<Value> = ids
            .iter()
            .filter_map(|&i| {
                let t = e.track(i)?;
                let mut v = Value::Object(to_remote_track(t, &e.art_secret));
                v["isLocal"] = json!(true);
                v["classical"] = json!(t.classical == 1);
                prefs.decorate(&mut v);
                view.decorate(&mut v);
                Some(v)
            })
            .collect();
        Ok(
            json!({"ok":true,"id":id,"preferredId":view.preferred(id),"total":tracks.len(),"tracks":tracks,
            "personalRevision":self.personal_revision(&user)}),
        )
    }
}
