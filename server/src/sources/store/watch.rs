//! Observe directory listings without opening audio. Only stable, changed directories
//! are handed to the existing scanner, including its virtual CUE track handling.
use super::*;
use std::collections::{BTreeMap, VecDeque};
use std::time::Instant;

#[derive(Default)]
pub struct WatchState {
    config: String,
    waiting: BTreeMap<String, (String, i64, bool)>,
    stamps: HashMap<String, String>,
    child_times: HashMap<String, String>,
    cover_stamps: HashMap<String, String>,
    empty_cursor: usize,
    queue: VecDeque<String>,
    cursor: usize,
    leaf: usize,
    retry_at: i64,
}
type Files = BTreeMap<String, String>;
pub(super) type Listings = HashMap<String, Vec<DirEntry>>;

fn file_stamp(e: &DirEntry) -> String {
    format!(
        "{}:{}",
        e.size,
        if e.etag.is_empty() { &e.mtime } else { &e.etag }
    )
}

pub(super) fn covers(entries: &[DirEntry]) -> String {
    let mut images: Vec<_> = entries
        .iter()
        .filter(|e| !e.is_dir && IMAGE_EXTS.contains(&probe::ext_of(&e.name).as_str()))
        .map(|e| (&e.name, e.size, &e.mtime, &e.etag))
        .collect();
    images.sort_unstable();
    util::sha256_hex(serde_json::to_vec(&images).unwrap())
}

impl WatchState {
    pub fn has_pending(&self) -> bool {
        !self.waiting.is_empty()
    }

    fn stable(&mut self, dir: &str, stamp: String, now: i64, removed: bool) -> bool {
        let entry = self
            .waiting
            .entry(dir.to_string())
            .or_insert_with(|| (stamp.clone(), now, removed));
        if entry.0 != stamp || entry.2 != removed {
            *entry = (stamp, now, removed)
        }
        now - entry.1 >= if removed { 180 } else { 45 }
    }
    fn observe(
        &mut self,
        dir: &str,
        entries: Vec<DirEntry>,
        old: Option<&Files>,
        now: i64,
        ready: &mut Listings,
    ) {
        self.cover_stamps
            .entry(dir.to_owned())
            .or_insert_with(|| covers(&entries));
        let mut found = Files::new();
        let mut tags = Vec::new();
        for e in &entries {
            if e.is_dir {
                continue;
            }
            let low = e.name.to_lowercase();
            if [".part", ".tmp", ".crdownload", ".download", ".!qb"]
                .iter()
                .any(|ext| low.ends_with(*ext))
                || (probe::is_audio_filename(&low) && e.size <= 0)
            {
                self.waiting.remove(dir);
                return;
            }
            if probe::is_audio_filename(&low) {
                found.insert(e.rel_path.clone(), file_stamp(e));
            }
            if probe::is_audio_filename(&low)
                || low.ends_with(".cue")
                || low.ends_with(".lrc")
                || IMAGE_EXTS.contains(&probe::ext_of(&low).as_str())
            {
                tags.push((&e.name, e.size, &e.mtime, &e.etag));
            }
        }
        let empty = Files::new();
        let previous = old.unwrap_or(&empty);
        tags.sort_unstable();
        let stamp = util::sha256_hex(serde_json::to_vec(&tags).unwrap());
        let previous_stamp = self
            .stamps
            .entry(dir.to_owned())
            .or_insert_with(|| stamp.clone());
        if previous == &found && *previous_stamp == stamp {
            self.waiting.remove(dir);
            return;
        }
        let removed = previous.keys().any(|k| !found.contains_key(k));
        if self.stable(dir, stamp, now, removed) {
            ready.insert(dir.to_string(), entries);
        }
    }
}

impl Store {
    pub fn watch_source(&self, sid: &str, state: &mut WatchState, now: i64) -> ApiResult<Value> {
        let src = self
            .get_source_raw(sid)
            .filter(|s| s.enabled)
            .ok_or_else(|| ApiError::bad("音源已停用"))?;
        let key = util::sha256_hex(src.config.to_string());
        if state.config != key {
            *state = WatchState {
                config: key,
                ..Default::default()
            }
        }
        let remote = src.kind != "local";
        if now < state.retry_at
            || self.is_source_cooling_down(sid).is_some()
            || self.is_scanning()
            || (remote && self.active_streams.load(Ordering::Relaxed) > 0)
        {
            return Ok(json!({"paused":true}));
        }
        let drv = self.get_driver(sid)?;
        let mut by_dir: BTreeMap<String, Files> = BTreeMap::new();
        let mut parents = std::collections::BTreeSet::new();
        let mut leaf_stamp = HashMap::new();
        {
            let db = self.read_db();
            let mut q =
                db.prepare("SELECT rel_path,fingerprint FROM source_tracks WHERE source_id=?")?;
            let mut rows = q.query([sid])?;
            while let Some(row) = rows.next()? {
                let rel: String = row.get(0)?;
                let fp: String = row.get(1)?;
                by_dir
                    .entry(dirname(&rel).to_string())
                    .or_default()
                    .insert(rel, fp.split("|cue:").next().unwrap_or("").to_string());
            }
            if remote {
                let mut q =
                    db.prepare("SELECT rel_path,mtime FROM source_dirs WHERE source_id=?")?;
                let mut rows = q.query([sid])?;
                while let Some(row) = rows.next()? {
                    leaf_stamp.insert(row.get::<_, String>(0)?, row.get::<_, String>(1)?);
                }
            }
        }
        for path in by_dir.keys() {
            let mut parent = dirname(path);
            while !parent.is_empty() && parents.insert(parent.to_string()) {
                parent = dirname(parent)
            }
        }
        let mut pending = VecDeque::from([String::new()]);
        let mut visited = HashSet::new();
        let mut ready = Listings::new();
        let mut missing = Vec::new();
        if remote {
            // Recheck unsettled files, then rotate through parents and a leaf even when
            // the provider preserves directory mtimes during uploads.
            pending.extend(
                state
                    .waiting
                    .keys()
                    .filter(|p| !p.is_empty())
                    .map(|p| {
                        if state.waiting[p].0 == "missing" {
                            dirname(p).to_owned()
                        } else {
                            p.clone()
                        }
                    })
                    .take(4),
            );
            let dirs: Vec<_> = parents.iter().collect();
            for _ in 0..dirs.len().min(2) {
                pending.push_back(dirs[state.cursor % dirs.len()].clone());
                state.cursor += 1;
            }
            if !by_dir.is_empty() {
                pending.push_back(
                    by_dir
                        .keys()
                        .nth(state.leaf % by_dir.len())
                        .unwrap()
                        .clone(),
                );
                state.leaf += 1;
            }
            // A sync client can create an empty folder before uploading its first file.
            let mut empty: Vec<_> = state
                .stamps
                .keys()
                .filter(|p| !p.is_empty() && !by_dir.contains_key(*p) && !parents.contains(*p))
                .collect();
            if !empty.is_empty() {
                empty.sort_unstable();
                pending.push_back(empty[state.empty_cursor % empty.len()].clone());
                state.empty_cursor += 1;
            }
            pending.append(&mut state.queue);
        }
        let start = Instant::now();
        let mut problems = 0;
        while let Some(dir) = pending.pop_front() {
            if self.is_scanning() || (remote && self.active_streams.load(Ordering::Relaxed) > 0) {
                if remote {
                    pending.push_front(dir);
                    let mut seen = HashSet::new();
                    pending.retain(|p| !visited.contains(p) && seen.insert(p.clone()));
                    state.queue = pending;
                }
                return Ok(json!({"paused":true}));
            }
            if remote && (visited.len() >= 10 || start.elapsed().as_secs() >= 18) {
                pending.push_front(dir);
                let mut seen = HashSet::new();
                pending.retain(|p| !visited.contains(p) && seen.insert(p.clone()));
                state.queue = pending;
                break;
            }
            if missing
                .iter()
                .any(|p: &String| dir == *p || dir.starts_with(&format!("{p}/")))
            {
                continue;
            }
            if !visited.insert(dir.clone()) {
                continue;
            }
            if remote && src.rate_limited && visited.len() > 1 {
                std::thread::sleep(Duration::from_millis(500))
            }
            let entries = match drv.list_dir(&dir) {
                Ok(entries) => entries,
                Err(err) => {
                    state.waiting.remove(&dir);
                    if dir.is_empty() || !remote || err.to_string().contains("429") {
                        state.retry_at = now + 180;
                        state.waiting.clear();
                        return util::fail(502, format!("目录暂不可用，保留索引：{err}"));
                    }
                    problems += 1;
                    continue;
                }
            };
            if dir.is_empty() && entries.is_empty() && !by_dir.is_empty() {
                state.waiting.clear();
                return util::fail(409, "音源根目录为空，保留原索引");
            }
            let mut children = HashSet::new();
            for e in entries.iter().filter(|e| e.is_dir) {
                if dirname(&e.rel_path) != dir || e.name.starts_with('.') {
                    continue;
                }
                children.insert(e.rel_path.as_str());
                let new = !by_dir.contains_key(&e.rel_path)
                    && !parents.contains(&e.rel_path)
                    && !state.stamps.contains_key(&e.rel_path);
                let changed = if remote {
                    let old = state
                        .child_times
                        .insert(e.rel_path.clone(), e.mtime.clone());
                    old.as_ref()
                        .or_else(|| leaf_stamp.get(&e.rel_path))
                        .is_some_and(|m| *m != e.mtime)
                } else {
                    false
                };
                if state
                    .waiting
                    .get(&e.rel_path)
                    .is_some_and(|(s, _, _)| s == "missing")
                {
                    state.waiting.remove(&e.rel_path);
                }
                if !remote || new || changed {
                    pending.push_back(e.rel_path.clone());
                }
            }
            if remote {
                for path in by_dir
                    .keys()
                    .chain(parents.iter())
                    .filter(|p| !p.is_empty() && dirname(p) == dir)
                {
                    if !children.contains(path.as_str()) {
                        missing.push(path.clone())
                    }
                }
            }
            state.observe(&dir, entries, by_dir.get(&dir), now, &mut ready);
        }
        if !remote {
            missing.extend(by_dir.keys().filter(|p| !visited.contains(*p)).cloned());
        }
        for absent in missing {
            if !visited.contains(&absent) && state.stable(&absent, "missing".into(), now, true) {
                for p in by_dir
                    .keys()
                    .filter(|p| **p == absent || p.starts_with(&format!("{absent}/")))
                {
                    ready.insert(p.clone(), Vec::new());
                }
            }
        }
        let mut changes = 0;
        if !ready.is_empty() {
            if problems != 0 {
                return util::fail(502, "部分目录读取失败，保留原索引");
            }
            let Some(_guard) = self.scan_lock.try_lock() else {
                return Ok(json!({"paused":true}));
            };
            if self.scan_active.swap(true, Ordering::SeqCst) {
                return Ok(json!({"paused":true}));
            }
            let result = if self
                .get_source_raw(sid)
                .is_some_and(|s| s.config == src.config && s.enabled)
            {
                self.scan_source_inner(sid, false, Some(&ready), Some(&state.cover_stamps))
            } else {
                util::fail(409, "音源配置已变化")
            };
            self.finish_scan();
            if result.is_err() {
                state.retry_at = now + 180;
            }
            changes = util::i(&result?, "changes", 0);
            for dir in ready.keys() {
                if let Some((stamp, _, _)) = state.waiting.remove(dir) {
                    if stamp == "missing" {
                        let sub_prefix = format!("{dir}/");
                        state.stamps.retain(|k, _| k != dir && !k.starts_with(&sub_prefix));
                        state.cover_stamps.retain(|k, _| k != dir && !k.starts_with(&sub_prefix));
                        state.child_times.retain(|k, _| k != dir && !k.starts_with(&sub_prefix));
                    } else {
                        state.stamps.insert(dir.clone(), stamp);
                        state.cover_stamps.insert(dir.clone(), covers(&ready[dir]));
                    }
                }
            }
            state.waiting.retain(|path, (mark, _, _)| {
                mark != "missing" || !ready.keys().any(|p| p.starts_with(&format!("{path}/")))
            });
        }
        Ok(
            json!({"checked":visited.len(),"pending":state.waiting.len(),"changes":changes,"errors":problems}),
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn settle_growth_replacement_removal_and_offline_root() {
        let tmp = tempfile::tempdir().unwrap();
        let music = tmp.path().join("music");
        std::fs::create_dir_all(music.join("A")).unwrap();
        std::fs::write(music.join("A/a.flac"), b"abc").unwrap();
        std::fs::write(music.join("root.flac"), b"xyz").unwrap();
        let store = Store::open(&tmp.path().join("data")).unwrap();
        store
            .save_source(
                &json!({"id":"watch","name":"watch","kind":"local","config":{"path":music}}),
            )
            .unwrap();
        store.scan_source_sync("watch").unwrap();
        let mut state = WatchState::default();
        let check = |s: &mut WatchState, t| {
            store.watch_source("watch", s, t).unwrap()["changes"]
                .as_i64()
                .unwrap()
        };
        let count = || store.mirror_entry().unwrap().tracks.len();
        let baseline = store.mirror_entry().unwrap().rev.clone();
        assert_eq!(check(&mut state, 0), 0);
        assert_eq!(store.mirror_entry().unwrap().rev, baseline);
        std::fs::create_dir_all(music.join("B/new")).unwrap();
        let path = music.join("B/new/b.flac");
        std::fs::write(&path, b"partial").unwrap();
        assert_eq!(check(&mut state, 60), 0);
        std::fs::write(&path, b"finished now").unwrap();
        assert_eq!(check(&mut state, 120), 0);
        assert_eq!(check(&mut state, 149), 0);
        assert_eq!(count(), 2);
        assert_eq!(check(&mut state, 180), 1);
        assert_eq!(count(), 3);
        assert_eq!(check(&mut state, 250), 0);
        std::fs::write(&path, b"modified after import").unwrap();
        assert_eq!(check(&mut state, 300), 0);
        assert_eq!(check(&mut state, 360), 1);
        assert_eq!(count(), 3);
        std::fs::remove_dir_all(music.join("A")).unwrap();
        assert_eq!(check(&mut state, 420), 0);
        assert_eq!(check(&mut state, 540), 0);
        assert_eq!(check(&mut state, 600), 1);
        assert_eq!(count(), 2);
        std::fs::rename(&music, tmp.path().join("offline")).unwrap();
        std::fs::create_dir(&music).unwrap();
        assert!(store.watch_source("watch", &mut state, 660).is_err());
        std::fs::remove_dir(&music).unwrap();
        assert!(store.watch_source("watch", &mut state, 900).is_err());
        assert_eq!(count(), 2);
        assert!(!store.is_scanning());
    }
}
