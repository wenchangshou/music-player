//! Single low-priority, resumable local worker. No remote driver reads.
//! The queue is disposable, only completed work and failure backoff persist.
use super::*;
use crate::engine::Engine;
use std::collections::VecDeque;

fn busy(eng: &Engine) -> bool {
    eng.store.is_scanning() || eng.store.prefer_playback() || eng.cache.active_jobs() > 0 || eng.downloads.has_active()
}

#[derive(Default)]
struct Queue {
    pending: VecDeque<i64>,
    revision: i64,
    refresh: i64,
    backfill: VecDeque<i64>,
    checked: (i64, i64, i64, i64),
}
impl Queue {
    fn fill(&mut self, store: &Store, cache: &Path) -> ApiResult<()> {
        let rev = store.files_revision.load(Ordering::SeqCst);
        if rev == self.revision && (!self.pending.is_empty() || self.refresh > util::now_secs()) {
            return Ok(());
        }
        // Use completed raw files already cached by playback. Never request
        // remote data or enumerate a network source to improve coverage.
        let cached: HashSet<i64> = std::fs::read_dir(cache)
            .into_iter()
            .flatten()
            .flatten()
            .filter_map(|e| {
                let name = e.file_name();
                let id = name
                    .to_str()?
                    .strip_prefix("raw_")?
                    .split_once('.')?
                    .0
                    .parse::<i64>()
                    .ok()?;
                (id < 0 && e.file_type().ok()?.is_file()).then_some(id)
            })
            .collect();
        let db = store.read_db();
        let mut query = db.prepare(
            "WITH liked AS (SELECT DISTINCT track_id FROM user_favorites),
        heard AS (SELECT track_id,MAX(played_at) AS recent FROM play_events WHERE played_ms>=3000
            AND intent!='paused' GROUP BY track_id)
        SELECT t.id,s.kind FROM source_tracks t JOIN sources s ON s.id=t.source_id
        LEFT JOIN liked l ON l.track_id=t.id LEFT JOIN heard h ON h.track_id=t.id
        LEFT JOIN dna_jobs j ON j.track_id=t.id
        WHERE s.enabled=1 AND ((s.kind='local' AND s.rate_limited=0) OR (? AND s.kind!='local'))
        AND (j.track_id IS NULL OR j.stamp<>t.fingerprint OR j.retry<=?)
        ORDER BY l.track_id IS NOT NULL DESC,h.recent DESC,t.ord,t.id",
        )?;
        let mut rows = query.query(params![!cached.is_empty(), util::now_secs()])?;
        self.pending.clear();
        while let Some(r) = rows.next()? {
            let id = r.get(0)?;
            if r.get_ref(1)?.as_str().ok() == Some("local") || cached.contains(&id) {
                self.pending.push_back(id);
            }
        }
        self.revision = rev;
        self.refresh = util::now_secs() + 600;
        Ok(())
    }
    // Backfill evidence when a measurement is received *after* a play.
    // No filesystem reads, even on a receive-only server. Process at most
    // 64 recordings per tick and never restart a partially finished pass.
    fn repair(&mut self, store: &Store) -> ApiResult<()> {
        let revision = store.sound_revision();
        let enhanced = store.dna_revision();
        if revision == 0 && enhanced == 0 {
            return Ok(());
        }
        if self.backfill.is_empty() {
            let db = store.read_db();
            let last: i64 = db.query_row("SELECT COALESCE(MAX(id),0) FROM play_events", [], |r| r.get(0))?;
            let files = store.files_revision.load(Ordering::SeqCst);
            if self.checked == (files, revision, last, enhanced) {
                return Ok(());
            }
            let start = if self.checked.0 == files { self.checked.2 } else { 0 };
            if self.checked.0 == files && (self.checked.1 != revision || self.checked.3 != enhanced) {
                drop(db);
                store.sound_index()?;
                let keys = store.sound.index.lock();
                let db = store.read_db();
                let mut q = db.prepare(
                    "SELECT recording FROM sound_changes WHERE revision>? AND revision<=?
                    UNION SELECT recording FROM dna_changes WHERE revision>? AND revision<=?",
                )?;
                let mut rows = q.query(params![self.checked.1, revision, self.checked.3, enhanced])?;
                while let Some(r) = rows.next()? {
                    if let Some(ids) = keys.ids.get(r.get_ref(0)?.as_str().unwrap_or("")) {
                        self.backfill.extend(ids)
                    }
                }
            } else {
                drop(db)
            }
            if last > start {
                let db = store.read_db();
                let mut q=db.prepare("SELECT DISTINCT track_id FROM play_events WHERE id>? AND id<=? AND track_id<0 AND play_id<>'' AND intent!='paused' AND (intent!='auto' OR rec_section!='')")?;
                let rows = q.query_map(params![start, last], |r| r.get::<_, i64>(0))?;
                self.backfill.extend(rows.collect::<rusqlite::Result<Vec<_>>>()?);
            }
            self.checked = (files, revision, last, enhanced);
        }
        if self.backfill.is_empty() {
            return Ok(());
        }
        let Some(entry) = store.mirror_entry() else {
            return Ok(());
        };
        let data = store.sound_index()?;
        let extra = store.dna_index()?;
        for _ in 0..64 {
            let Some(&id) = self.backfill.front() else { break };
            if let Some(t) = entry
                .track(id)
                .filter(|_| data.contains_key(&id) || extra.contains_key(&id))
            {
                let mut db = store.db();
                let tx = db.transaction()?;
                super::super::personal::learning::sound_history(
                    &tx,
                    t,
                    data.get(&id).map(|v| serde_json::to_string(v).unwrap()),
                    extra.get(&id).map(|v| serde_json::to_string(v).unwrap()),
                )?;
                tx.commit()?;
            }
            self.backfill.pop_front();
        }
        Ok(())
    }
    fn step(&mut self, eng: &Engine) -> ApiResult<()> {
        let store = &eng.store;
        if busy(eng) {
            return Ok(());
        }
        self.repair(store)?;
        if !store.sound_enabled()? {
            return Ok(());
        }
        store.sound.interrupt.store(false, Ordering::SeqCst);
        let stop = || store.sound.interrupt.load(Ordering::SeqCst) || busy(eng);
        self.fill(store, &eng.cache.cache_dir)?;
        let Some(entry) = store.mirror_entry() else {
            return Ok(());
        };
        for _ in 0..96 {
            if stop() {
                break;
            }
            let Some(id) = self.pending.pop_front() else { break };
            let Some(track) = entry.track(id) else { continue };
            let Some(key) = recording(track) else { continue };
            let Some(rec) = store.get_track_record(id) else {
                continue;
            };
            if rec.source_kind == "local" && rec.rate_limited {
                continue;
            }
            let (present,ready,changed): (bool,bool,bool) = store.read_db().query_row(
                "SELECT EXISTS(SELECT 1 FROM sound_features WHERE recording=?1),
                 EXISTS(SELECT 1 FROM dna_features WHERE recording=?1),
                 (EXISTS(SELECT 1 FROM sound_jobs WHERE track_id=?2 AND recording=?1 AND stamp<>?3) OR EXISTS(SELECT 1 FROM dna_jobs WHERE track_id=?2 AND recording=?1 AND stamp<>?3 AND retry=9223372036854775807))",
                params![key, id, rec.fingerprint],
                |r| Ok((r.get(0)?, r.get(1)?,r.get(2)?)),
            )?;
            if present && ready && !changed {
                store.db().execute(
                    "INSERT OR REPLACE INTO dna_jobs VALUES(?,?,?,?)",
                    params![id, rec.fingerprint, i64::MAX, key],
                )?;
                continue;
            }
            if !store.sound_enabled()? {
                self.pending.push_front(id);
                break;
            }
            store.sound.active.store(true, Ordering::SeqCst);
            let feature = (|| {
                let path = if rec.source_kind == "local" {
                    store
                        .get_driver(&rec.source_id)
                        .ok()?
                        .local_path(&rec.rel_path)?
                        .canonicalize()
                        .ok()?
                } else {
                    let path = eng.cache.raw_cache_path(id, &probe::ext_of(&rec.file_name));
                    let metadata = path.symlink_metadata().ok()?;
                    if !metadata.is_file() || rec.file_size <= 0 || metadata.len() != rec.file_size as u64 {
                        return None;
                    }
                    path
                };
                if !path.is_file() {
                    return None;
                }
                let bounds = cue::cue_bounds(&rec.meta);
                let (start, duration) = match bounds {
                    Some((start, Some(end))) => (start, end - start),
                    Some((start, None)) if rec.meta.get("cueEnd").is_none() => (start, track.duration as f64),
                    Some(_) => return None,
                    None => (0., track.duration as f64),
                };
                dsp::decode(&path, start, duration, &stop)
            })();
            store.sound.active.store(false, Ordering::SeqCst);
            if stop() || !store.sound_enabled()? || store.files_revision.load(Ordering::SeqCst) != self.revision {
                self.pending.push_front(id);
                break;
            }
            let mut db = store.db();
            let tx = db.transaction()?;
            let exists: bool = tx.query_row(
                "SELECT EXISTS(SELECT 1 FROM source_tracks t JOIN sources s ON s.id=t.source_id
                WHERE t.id=? AND t.fingerprint=? AND s.enabled=1 AND (s.kind<>'local' OR s.rate_limited=0))",
                params![id, rec.fingerprint],
                |r| r.get(0),
            )?;
            if !exists {
                continue;
            }
            if let Some((v, extra)) = feature {
                for (prefix, exists, value) in [
                    ("sound", present, serde_json::to_string(&v).unwrap()),
                    ("dna", ready, serde_json::to_string(&extra).unwrap()),
                ] {
                    if !exists || changed {
                        // A measurement may have arrived during decoding.
                        // Preserve it unless this file was actually replaced.
                        tx.execute(
                            &format!(
                                "INSERT INTO {prefix}_features VALUES(?,?,?,1) ON CONFLICT(recording) DO UPDATE SET
                                value=excluded.value,updated_at=MAX(updated_at+1,excluded.updated_at),local=1 WHERE ?"
                            ),
                            params![key, value, util::now_ms(), changed],
                        )?;
                    }
                }
                let (basic,enhanced)=tx.query_row("SELECT s.value,d.value FROM sound_features s JOIN dna_features d USING(recording) WHERE recording=?", [&key],|r|Ok((r.get(0)?,r.get(1)?)))?;
                super::super::personal::learning::sound_history(&tx, track, basic, enhanced)?;
                tx.execute(
                    "INSERT OR REPLACE INTO sound_jobs VALUES(?,?,?,?)",
                    params![id, rec.fingerprint, i64::MAX, key],
                )?;
            }
            tx.execute(
                "INSERT OR REPLACE INTO dna_jobs VALUES(?,?,?,?)",
                params![
                    id,
                    rec.fingerprint,
                    if feature.is_some() {
                        i64::MAX
                    } else {
                        util::now_secs() + 86400
                    },
                    key
                ],
            )?;
            tx.commit()?;
            break;
        }
        Ok(())
    }
}
impl Store {
    fn sound_enabled(&self) -> rusqlite::Result<bool> {
        self.read_db()
            .query_row("SELECT enabled FROM sound_control WHERE id=1", [], |r| r.get(0))
    }
    pub(crate) fn sound_admin(&self, enabled: Option<bool>, eng: &Engine) -> ApiResult<Value> {
        if let Some(on) = enabled {
            self.db()
                .execute("UPDATE sound_control SET enabled=? WHERE id=1", [on])?;
            self.sound.interrupt.store(!on, Ordering::SeqCst);
        }
        let ready = self.sound_index()?.len();
        let total = self.mirror_entry().map_or(0, |e| e.tracks.len());
        let failures: i64 = self.read_db().query_row(
            "SELECT COUNT(*) FROM dna_jobs WHERE retry<>? AND retry>?",
            params![i64::MAX, util::now_secs()],
            |r| r.get(0),
        )?;
        let received: i64 = self
            .read_db()
            .query_row("SELECT COUNT(*) FROM sound_features WHERE local=0", [], |r| r.get(0))?;
        Ok(
            json!({"ok":true,"enabled":self.sound_enabled()?,"active":self.sound.active.load(Ordering::SeqCst),
            "busy":busy(eng),"total":total,"analyzed":ready,"enhanced":self.dna_index()?.len(),"failed":failures,"received":received}),
        )
    }
    pub fn start_sound_analysis(eng: &Arc<Engine>) {
        let weak = Arc::downgrade(eng);
        let _ = std::thread::Builder::new()
            .name("sound-analysis".into())
            .spawn(move || {
                let mut queue = Queue::default();
                loop {
                    std::thread::sleep(Duration::from_secs(3));
                    let Some(eng) = weak.upgrade() else { break };
                    if let Err(e) = queue.step(&eng) {
                        tracing::warn!("听感分析暂缓: {e}");
                        drop(eng);
                        std::thread::sleep(Duration::from_secs(60));
                    }
                }
            });
    }
}
