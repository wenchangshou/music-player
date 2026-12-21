//! Incremental upserts for the server's own music sources. Their tracks and
//! playlists live in the sources database, never in mirror_tracks.
use super::*;

#[derive(Clone)]
pub(super) struct LocalRow {
    facets: Arc<TrackFacets>,
    token: Arc<str>,
}

impl LocalRow {
    pub(super) fn new(track: &MTrack, token: &str) -> Self {
        Self { facets: Arc::new(TrackFacets::new(track)), token: token.into() }
    }
}

pub(super) fn local_facets(tracks: &[Arc<MTrack>], rows: &[LocalRow]) -> (usize, Value) {
    aggregate_facets(tracks.iter().zip(rows).map(|(t, r)| (t.as_ref(), r.facets.as_ref())))
}

#[derive(Default)]
struct Cover {
    sample: Option<i64>,
    previous: Vec<Arc<str>>,
}

struct Patch {
    next: Entry,
    covers: HashMap<Arc<str>, Cover>,
}

impl Patch {
    fn prepare(old: &Entry, rev: &str, raw: &[Value], order: &[i64], playlists: Option<&Value>) -> Option<Self> {
        let old_rows = old.local_rows.as_ref()?;
        let len = order.len();
        if rev.is_empty() || rev == old.rev || util::char_len(rev) > 128 || old.art_secret.is_empty()
            || len > MAX_TRACKS || len < old.tracks.len() || raw.len() > len
            || playlists.is_some_and(|p| !p.is_object())
        {
            return None;
        }
        let mut updates = HashMap::with_capacity(raw.len());
        let mut added = 0;
        for item in raw {
            let t = normalize_track(item)?;
            added += usize::from(!old.by_id.contains_key(&t.id));
            if updates.insert(t.id, t).is_some() {
                return None;
            }
        }
        // Deletions, missing uploads and repeated ids require a fresh source snapshot.
        if old.tracks.len() + added != len {
            return None;
        }
        let mut tracks = Vec::with_capacity(len);
        let mut rows = Vec::with_capacity(len);
        let mut search = Vec::with_capacity(len);
        let mut by_id = HashMap::with_capacity(len);
        let mut covers = HashMap::<Arc<str>, Cover>::new();
        for (i, &id) in order.iter().enumerate() {
            if by_id.insert(id, i).is_some() {
                return None;
            }
            let before = old.by_id.get(&id).copied();
            if let Some(t) = updates.remove(&id) {
                let token = album_artwork_token(&old.art_secret, &t);
                let row = LocalRow::new(&t, &token);
                covers.entry(row.token.clone()).or_default();
                if let Some(j) = before {
                    let prior = &old_rows[j];
                    if prior.token != row.token {
                        covers.entry(prior.token.clone()).or_default();
                        covers.get_mut(&row.token)?.previous.push(prior.token.clone());
                    }
                }
                search.push(Arc::from(standard_hay(&t)));
                rows.push(row);
                tracks.push(Arc::new(t));
            } else {
                let j = before?;
                tracks.push(old.tracks[j].clone());
                rows.push(old_rows[j].clone());
                search.push(old.search[j].clone());
            }
        }
        if !updates.is_empty() {
            return None;
        }
        // A replaced sample may have moved albums. Pick the first surviving track
        // for both affected albums, without recomputing any unchanged cover token.
        for (row, t) in rows.iter().zip(&tracks) {
            if let Some(cover) = covers.get_mut(&row.token) {
                cover.sample.get_or_insert(t.id);
            }
        }
        let playlists = match playlists {
            Some(p) => normalize_playlists(Some(p), |id| by_id.contains_key(&id)),
            None => old.playlists.clone(),
        };
        let (album_count, facets) = local_facets(&tracks, &rows);
        // Work positions depend only on the ordered classical subset.
        let classical_index = OnceLock::new();
        if let Some(idx) = old.classical_index.get() {
            let classical = |(t, row): (&Arc<MTrack>, &LocalRow)| (!row.facets.standard).then(|| Arc::as_ptr(t));
            if old.tracks.iter().zip(old_rows).filter_map(classical).eq(tracks.iter().zip(&rows).filter_map(classical)) {
                let _ = classical_index.set(idx.clone());
            }
        }
        let next = Entry {
            rev: rev.into(),
            updated_at: util::now_secs(),
            art_secret: old.art_secret.clone(),
            tracks,
            by_id,
            search,
            album_count,
            facets,
            playlists,
            local_rows: Some(rows),
            classical_index,
        };
        Some(Self { next, covers })
    }
}

impl LibraryMirror {
    pub(super) fn reuse_cover<'a>(
        &self, token: &str, previous: impl Iterator<Item = &'a str>, memory: &mut HashMap<String, Vec<u8>>,
    ) -> i64 {
        if let Some(dir) = &self.artwork_dir {
            let dst = dir.join(format!("{token}.jpg"));
            if dst.exists() {
                return 1;
            }
            for old in previous.filter(|t| *t != token) {
                if let Ok(bytes) = std::fs::read(dir.join(format!("{old}.jpg"))) {
                    if !bytes.is_empty() && util::atomic_write(&dst, &bytes).is_ok() {
                        return 1;
                    }
                }
            }
        } else {
            if memory.contains_key(token) {
                return 1;
            }
            for old in previous {
                if let Some(bytes) = memory.get(old).cloned() {
                    memory.insert(token.into(), bytes);
                    return 1;
                }
            }
        }
        0
    }

    /// Publish an immutable snapshot after a local import. The source writer
    /// serializes patches with full syncs, and falls back to a full sync on false.
    pub fn patch_local_tracks(
        &self, device_id: &str, revision: &str, raw_tracks: &[Value], order: &[i64], playlists: Option<&Value>,
    ) -> bool {
        let old = {
            let g = self.store.lock();
            let s = g.borrow();
            let Some(entry) = s.cache.get(device_id) else { return false };
            entry.clone()
        };
        // Normalization, search and grouping must not block readers of the old snapshot.
        let Some(patch) = Patch::prepare(&old, revision.trim(), raw_tracks, order, playlists) else { return false };
        let g = self.store.lock();
        let mut s = g.borrow_mut();
        if !s.cache.get(device_id).is_some_and(|entry| Arc::ptr_eq(entry, &old)) {
            return false;
        }
        let Store { conn, cache, known_art_tokens, mem_artworks } = &mut *s;
        let Some(known) = known_art_tokens.get_mut(device_id) else { return false };
        let Ok(tx) = conn.transaction() else { return false };
        let now = patch.next.updated_at;
        if !matches!(tx.execute(
            "UPDATE mirror_devices SET revision = ?, updated_at = ? WHERE device_id = ? AND revision = ? AND art_secret = ?",
            params![patch.next.rev, now, device_id, old.rev, old.art_secret],
        ), Ok(1)) {
            return false;
        }
        for (token, cover) in &patch.covers {
            let Some(id) = cover.sample else { continue };
            let status = if known.contains(token.as_ref()) {
                0
            } else {
                self.reuse_cover(token, cover.previous.iter().map(AsRef::as_ref), mem_artworks)
            };
            if tx.execute(UPSERT_ART, params![token.as_ref(), device_id, id, status, now]).is_err() {
                return false;
            }
        }
        if tx.commit().is_err() {
            return false;
        }
        for (token, cover) in patch.covers {
            if cover.sample.is_some() {
                known.insert(token.to_string());
            }
        }
        cache.insert(device_id.into(), Arc::new(patch.next));
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pop(id: i64, title: &str) -> Value {
        json!({"id": id, "title": title, "artist":"歌手", "origCredit":"Original", "album":"Amber",
               "genre":"Jazz", "country":"中国", "year":"1997", "classical":0})
    }

    #[test]
    fn patch_matches_full_sync_and_preserves_readers() {
        let tmp = tempfile::tempdir().unwrap();
        let db = tmp.path().join("mirror.db");
        let mirror = LibraryMirror::open(&db).unwrap();
        let kept = pop(-2, "unchanged");
        let work = json!({"id": -3, "title":"Aria", "artist":"Glenn Gould",
                           "album":"Goldberg Variations", "composer":"J. S. Bach", "classical":1});
        let initial = json!([pop(-1, "obsolete"), kept, work]);
        let pl = json!({"♥ 我喜欢的音乐":[-1,-2]});
        mirror.sync("local", &json!("1"), &initial, Some(&pl), false).unwrap();
        mirror.sync("other", &json!("1"), &json!([pop(-1, "obsolete")]), None, true).unwrap();
        let old = mirror.load("local").unwrap();
        let index = mirror.classical_index(&old);
        let token = album_artwork_token(&old.art_secret, old.track(-1).unwrap());
        let jpeg = [0xff, 0xd8, 0xff, 0xab];
        mirror.store_artwork(&token, Some(&jpeg));

        let mut renamed = pop(-1, "replaced");
        renamed["album"] = json!("Diamond");
        renamed["genre"] = json!("Rock");
        renamed["bitDepth"] = json!(24);
        let extra = json!({"id":-4, "title":"inserted", "artist":"Alice & Bob", "album":"Evening", "classical":0});
        let updated_pl = json!({"♥ 我喜欢的音乐":[-4,-3], "听过":[-1,-2,987]});
        let updates = [renamed.clone(), extra.clone()];
        assert!(mirror.patch_local_tracks("local", "2", &updates, &[-4,-2,-1,-3], Some(&updated_pl)));
        let next = mirror.load("local").unwrap();
        assert_eq!(old.rev, "1");
        assert_eq!(old.track(-1).unwrap().title, "obsolete");
        assert!(old.track(-4).is_none());
        assert_eq!(old.playlists[0].1, [-1,-2]);
        assert_eq!(next.rev, "2");
        assert_eq!(next.art_secret, old.art_secret);
        assert!(Arc::ptr_eq(next.track(-2).unwrap(), old.track(-2).unwrap()));
        assert!(Arc::ptr_eq(&next.search[1], &old.search[1]));
        assert!(Arc::ptr_eq(&mirror.classical_index(&next), &index));
        let new_token = album_artwork_token(&next.art_secret, next.track(-1).unwrap());
        assert!(matches!(mirror.lookup_artwork(&new_token), ArtLookup::Hit(data) if data == jpeg));
        assert!(matches!(mirror.lookup_artwork(&token), ArtLookup::Hit(data) if data == jpeg));
        let extra_token = album_artwork_token(&next.art_secret, next.track(-4).unwrap());
        assert!(matches!(mirror.lookup_artwork(&extra_token), ArtLookup::Miss(device, -4) if device == "local"));
        assert_eq!(next.playlists[1].1, [-1,-2]);
        assert_eq!(next.facets["hiResCount"], 1);
        assert_eq!(next.album_count, 4);
        let expected = json!([extra, kept, renamed, work]);
        mirror.sync("ref", &json!("2"), &expected, Some(&updated_pl), true).unwrap();
        let full = mirror.load("ref").unwrap();
        assert_eq!(next.search, full.search);
        assert_eq!(next.by_id, full.by_id);
        assert_eq!(next.playlists, full.playlists);
        assert_eq!(next.facets, full.facets);
        assert_eq!(next.album_count, full.album_count);
        assert!(mirror.patch_local_tracks("local", "3", &updates, &[-4,-2,-1,-3], None));
        let again = mirror.load("local").unwrap();
        assert_eq!(next.playlists, again.playlists);
        assert_eq!(again.tracks.len(), 4);
        assert_eq!(mirror.fts_search("local", &["obsolete"]), Some(HashSet::new()));
        assert_eq!(mirror.fts_search("other", &["obsolete"]), Some(HashSet::from([-1])));
        assert_eq!(mirror.fts_search("local", &["replaced"]), Some(HashSet::from([-1])));
        assert_eq!(mirror.fts_search("local", &["inserted"]), Some(HashSet::from([-4])));
        assert!(mirror.patch_local_tracks("local", "4", &[pop(-3, "new style")], &[-1,-2,-3,-4], Some(&json!({}))));
        let last = mirror.load("local").unwrap();
        assert_eq!(mirror.classical_index(&last).track_count, 0);
        assert_eq!(index.track_count, 1);
        assert!(last.playlists.is_empty());
        drop(mirror);
        // A disk-only local stub has no tracks. The source store must sync it first.
        let reopened = LibraryMirror::open(&db).unwrap();
        assert!(reopened.load("local").unwrap().tracks.is_empty());
        assert!(!reopened.patch_local_tracks("local", "5", &[pop(-5, "new")], &[-5], None));
    }

    #[test]
    fn invalid_patch_and_failed_writes_never_publish_a_partial_snapshot() {
        let mirror = LibraryMirror::open(Path::new(":memory:")).unwrap();
        let initial = json!([pop(1, "before"), pop(2, "same")]);
        assert!(!mirror.patch_local_tracks("local", "2", &[], &[], None));
        mirror.sync("local", &json!("1"), &initial, None, true).unwrap();
        assert!(!mirror.patch_local_tracks("local", "2", &[], &[1,2], None));
        mirror.sync("local", &json!("1"), &initial, None, false).unwrap();
        let old = mirror.load("local").unwrap();
        let update = [json!({"id":1, "title":"after", "album":"After", "artist":"Artist"})];
        assert!(!mirror.patch_local_tracks("local", "1", &update, &[1,2], None));
        assert!(!mirror.patch_local_tracks("local", "2", &update, &[1], None));
        assert!(!mirror.patch_local_tracks("local", "2", &update, &[1,1], None));
        assert!(!mirror.patch_local_tracks("local", "2", &update, &[1,3], None));
        assert!(!mirror.patch_local_tracks("local", "2", &update, &[1,2,3], None));
        assert!(!mirror.patch_local_tracks("local", "2", &[json!({})], &[1,2], None));
        assert!(!mirror.patch_local_tracks("local", "2", &[pop(1, "a"), pop(1, "b")], &[1,2], None));
        assert!(!mirror.patch_local_tracks("local", "2", &update, &[1,2], Some(&json!([]))));
        mirror.store.lock().borrow().conn.execute_batch(
            "CREATE TRIGGER fail_art BEFORE INSERT ON mirror_artworks BEGIN SELECT RAISE(ABORT, 'write failed'); END;"
        ).unwrap();
        assert!(!mirror.patch_local_tracks("local", "2", &update, &[1,2], None));
        assert!(Arc::ptr_eq(&old, &mirror.load("local").unwrap()));
        assert_eq!(mirror.fts_search("local", &["before"]), Some(HashSet::from([1])));
        assert_eq!(mirror.fts_search("local", &["after"]), Some(HashSet::new()));
        mirror.store.lock().borrow().conn.execute_batch("DROP TRIGGER fail_art").unwrap();
        assert!(mirror.patch_local_tracks("local", "2", &update, &[1,2], None));
        assert_eq!(mirror.load("local").unwrap().track(1).unwrap().title, "after");
    }

    #[test]
    fn first_upload_and_playlist_only_patch_work_without_fts() {
        let mirror = LibraryMirror::open(Path::new(":memory:")).unwrap();
        mirror.sync("local", &json!("1"), &json!([]), None, false).unwrap();
        assert!(mirror.patch_local_tracks("local", "2", &[pop(1, "first")], &[1], None));
        assert!(mirror.patch_local_tracks("local", "3", &[], &[1], Some(&json!({"list":[1]}))));
        let entry = mirror.load("local").unwrap();
        assert_eq!(entry.playlists[0].1, [1]);
        assert_eq!(entry.facets["artists"][0]["count"], 1);
        assert_eq!(entry.facets["decades"][0]["value"], "1990s");
        assert_eq!(entry.facets["genres"][0]["albums"], 1);
        assert_eq!(entry.facets["countries"][0]["value"], "中国");
        assert_eq!(entry.facets["hiResCount"], 0);
        assert!(entry.search[0].contains("first"));
    }
}
