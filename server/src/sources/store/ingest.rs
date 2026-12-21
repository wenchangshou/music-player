//! Commit completed files in one transaction, then publish one consistent library revision.
use super::*;

#[derive(Clone, Debug, serde::Serialize, serde::Deserialize)]
pub struct DownloadIngest {
    pub source_id: String,
    pub rel_path: String,
    pub file_size: i64,
    pub cover_rel: String,
    pub lrc_rel: String,
    pub meta: Map<String, Value>,
}

type MirrorRow = (i64, i64, String, String, String);

pub(super) fn read_mirror_row(r: &Row<'_>) -> rusqlite::Result<MirrorRow> {
    Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?))
}

pub(super) fn read_merges(db: &Connection) -> rusqlite::Result<HashMap<String, String>> {
    let mut stmt = db.prepare("SELECT alias_key, canonical_name FROM artist_merges")?;
    let rows = stmt.query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?;
    rows.collect()
}

pub(super) fn read_playlists(db: &Connection, favorites: Vec<i64>) -> rusqlite::Result<Value> {
    let mut playlists = Map::new();
    if !favorites.is_empty() {
        playlists.insert("♥ 我喜欢的音乐".into(), json!(favorites));
    }
    let mut stmt = db.prepare("SELECT name, ids_json FROM playlists ORDER BY updated_at DESC")?;
    let mut rows = stmt.query([])?;
    while let Some(row) = rows.next()? {
        playlists.insert(row.get(0)?, json!(parse_ids(&row.get::<_, String>(1)?)));
    }
    Ok(Value::Object(playlists))
}

// Full scans and download patches must project the same display fields.
pub(super) fn project_track(
    (tid, _, lrc, mj, library_type): MirrorRow,
    zh: &HashMap<i64, Vec<ZhOverlayEntry>>,
    merges: &HashMap<String, String>,
    display_mode: &str,
) -> Value {
    let mut meta = parse_meta(&mj);
    meta.insert("id".into(), json!(tid));
    meta.insert("classical".into(), json!((library_type == "classical") as i64));
    if let Some(entries) = zh.get(&tid) {
        apply_zh_display_mode(&mut meta, entries, display_mode);
    }
    if !merges.is_empty() {
        apply_artist_merges(&mut meta, merges);
    }
    if !lrc.is_empty() {
        meta.insert("lyrics".into(), json!("synced"));
    }
    Value::Object(meta)
}

struct Replacement {
    tid: i64,
    online: Option<i64>,
    title: String,
    artist: String,
}

fn folded(s: &str) -> String {
    crate::text::to_simplified(s).to_lowercase().trim().to_string()
}

impl Store {
    pub fn ingest_downloaded_track(
        &self,
        source_id: &str,
        rel_path: &str,
        file_size: i64,
        cover_rel: &str,
        lrc_rel: &str,
        meta: &Map<String, Value>,
    ) -> ApiResult<i64> {
        let item = DownloadIngest {
            source_id: source_id.into(),
            rel_path: rel_path.into(),
            file_size,
            cover_rel: cover_rel.into(),
            lrc_rel: lrc_rel.into(),
            meta: meta.clone(),
        };
        self.ingest_download_batch(&[item], || {}).pop().expect("one result for one track")
    }

    /// Results retain queue order. A bad path, missing source, or failed seed update
    /// rolls back that item only. Never call into the queue while holding the writer.
    pub fn ingest_download_batch(&self, items: &[DownloadIngest], on_indexing: impl FnOnce()) -> Vec<ApiResult<i64>> {
        if items.is_empty() {
            return Vec::new();
        }
        let _guard = self.mirror_sync_lock.lock();
        let mut results = match self.commit_downloads(items) {
            Ok(committed) => committed,
            Err(e) => return vec![Err(e); items.len()],
        };
        let ids: HashSet<_> = results.iter().filter_map(|r| r.as_ref().ok().copied()).collect();
        if !ids.is_empty() {
            on_indexing();
            let updated = self.patch_downloads(&ids);
            if !matches!(updated, Ok(true)) {
                // The mirror is disposable. Rebuild from committed SQLite rows if it is
                // missing, inconsistent, or changed concurrently by another producer.
                tracing::warn!("下载入库增量索引不可用，重新加载曲库: {updated:?}");
                if let Err(e) = self.sync_mirror_locked() {
                    for r in results.iter_mut().filter(|r| r.is_ok()) {
                        *r = Err(ApiError::internal(format!("曲目已保存，更新索引失败: {e}")));
                    }
                }
            }
        }
        results
    }

    fn commit_downloads(&self, items: &[DownloadIngest]) -> ApiResult<Vec<ApiResult<i64>>> {
        let rules = self.load_governance_rules_parsed();
        let mut writer = self.db();
        let mut tx = writer.transaction()?;
        let mut results = Vec::with_capacity(items.len());
        let mut touched = HashSet::new();
        let mut replacements = Vec::new();
        for item in items {
            let sp = tx.savepoint()?;
            let outcome = Self::write_download(&sp, item, &rules);
            match outcome {
                Ok(replacement) => {
                    sp.commit()?;
                    results.push(Ok(replacement.tid));
                    touched.insert(&item.source_id);
                    replacements.push(replacement);
                }
                Err(err) => {
                    sp.finish()?;
                    results.push(Err(err));
                }
            }
        }
        for source in touched {
            tx.execute(
                "UPDATE sources SET track_count = (SELECT COUNT(*) FROM source_tracks WHERE source_id = ?1) WHERE id = ?1",
                [source],
            )?;
        }
        Self::upgrade_download_playlists(&tx, &replacements)?;
        tx.commit()?;
        Ok(results)
    }

    fn write_download(db: &Connection, item: &DownloadIngest, rules: &ParsedGovernanceRules) -> ApiResult<Replacement> {
        let source = &item.source_id;
        let library: String = db
            .query_row("SELECT library_type FROM sources WHERE id = ?", [source], |r| r.get(0))
            .optional()?
            .ok_or_else(|| ApiError::bad(format!("目标音源不存在: {source}")))?;
        let clean = normalize_rel_path(&item.rel_path).map_err(|e| ApiError::bad(e.to_string()))?;
        if clean.is_empty() {
            return Err(ApiError::bad("入库路径不能为空"));
        }
        let filename = basename(&clean);
        let tid = stable_track_id(&format!("{source}:{clean}"));
        let mut meta = item.meta.clone();
        let online = meta.get("id").and_then(Value::as_i64).filter(|&i| i > 0);
        if rules.auto_apply {
            Self::apply_rules_with(rules, &mut meta);
        }
        meta.insert("id".into(), json!(tid));
        meta.insert("classical".into(), json!((library == "classical") as i64));
        let cover = normalize_rel_path(&item.cover_rel).unwrap_or_default();
        let lrc = normalize_rel_path(&item.lrc_rel).unwrap_or_default();
        if !lrc.is_empty() {
            meta.insert("lyrics".into(), json!("synced"));
        }
        meta.entry("lyrics").or_insert(json!("none"));
        let mj = mjson(&meta);
        let size = item.file_size;
        let fp = format!("{size}:{}", util::now_secs());
        db.execute(
            "INSERT INTO source_tracks (id, source_id, rel_path, file_name, file_size, fingerprint, cover_rel_path, lrc_rel_path,
             guide_rel_path, notes_rel_path, tags_enriched, favorite, ord, meta_json)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, '', '', 1, 0,
                     (SELECT COALESCE(MAX(ord), -1)+1 FROM source_tracks WHERE source_id=?2), ?9)
             ON CONFLICT(id) DO UPDATE SET file_size=excluded.file_size, fingerprint=excluded.fingerprint,
             cover_rel_path=excluded.cover_rel_path, lrc_rel_path=excluded.lrc_rel_path, tags_enriched=1, meta_json=excluded.meta_json",
            params![tid, source, clean, filename, size, fp, cover, lrc, mj],
        )?;
        if size > 0 {
            db.execute(UPSERT_SEED, params![filename.to_lowercase(), size, mj])?;
        }
        Ok(Replacement {
            tid,
            online,
            title: folded(meta.get("title").and_then(Value::as_str).unwrap_or("")),
            artist: folded(meta.get("artist").and_then(Value::as_str).unwrap_or("")),
        })
    }

    // Parse each hybrid playlist just once for the whole batch. Keep the position of
    // the first match, never duplicate a local item, and leave unrelated entries intact.
    fn upgrade_download_playlists(db: &Connection, replacements: &[Replacement]) -> ApiResult<()> {
        if replacements.is_empty() {
            return Ok(());
        }
        let mut stmt = db.prepare("SELECT name, description, cover_url, items_json FROM playlist_meta")?;
        let mut rows = stmt.query([])?;
        let mut updates = Vec::new();
        while let Some(row) = rows.next()? {
            let Ok(mut items) = serde_json::from_str::<Vec<Value>>(&row.get::<_, String>(3)?) else {
                continue;
            };
            let mut local: HashSet<_> = items.iter().map(|v| util::i(v, "id", 0)).filter(|&id| id < 0).collect();
            let mut changed = false;
            items.retain_mut(|value| {
                let id = util::i(value, "id", 0);
                if id <= 0 {
                    return true;
                }
                let found = replacements.iter().find(|r| r.online == Some(id)).or_else(|| {
                    let title = folded(&util::st(value, "title"));
                    if title.is_empty() {
                        return None;
                    }
                    let artist = folded(&util::st(value, "artist"));
                    replacements.iter().find(|r| r.title == title && artist.contains(&r.artist))
                });
                let Some(r) = found else { return true };
                changed = true;
                *value = json!({"id":r.tid, "kind":"local"});
                local.insert(r.tid)
            });
            if changed {
                updates.push((row.get::<_, String>(0)?, row.get::<_, String>(1)?, row.get::<_, String>(2)?, items));
            }
        }
        for (name, desc, cover, items) in &updates {
            Self::save_hybrid_playlist_locked(db, name, desc, cover, items)?;
        }
        Ok(())
    }

    fn patch_downloads(&self, ids: &HashSet<i64>) -> ApiResult<bool> {
        let display = self.zh_display_mode();
        let (order, tracks, playlists) = {
            let mut reader = self.read_db();
            let db = reader.transaction()?;
            // This covering index scan reads only integer IDs, in the exact order used
            // by a full sync. No old track metadata or search text is read.
            let mut sources = db.prepare("SELECT id FROM sources WHERE enabled=1 ORDER BY rowid")?;
            let mut ordered = db.prepare("SELECT id FROM source_tracks WHERE source_id=? ORDER BY ord")?;
            let mut order = Vec::new();
            for source in sources.query_map([], |r| r.get::<_, String>(0))? {
                for id in ordered.query_map([source?], |r| r.get::<_, i64>(0))? {
                    order.push(id?);
                }
            }
            let merges = read_merges(&db)?;
            let mut tracks = Vec::with_capacity(ids.len());
            let mut stmt = db.prepare(
                "SELECT st.id, st.favorite, st.lrc_rel_path, st.meta_json, s.library_type FROM source_tracks st
                 JOIN sources s ON s.id=st.source_id WHERE s.enabled=1 AND st.id=?",
            )?;
            for &id in ids {
                if let Some(row) = stmt.query_row([id], read_mirror_row).optional()? {
                    tracks.push(project_track(row, &zh_overlay(&db, Some(id)), &merges, &display));
                }
            }
            // A previously missing local ID can reappear in an existing playlist
            // even when this batch did not replace any online entries.
            let playlists = {
                let mut fav = db.prepare("SELECT id FROM source_tracks WHERE favorite != 0")?;
                let favorites = fav.query_map([], |r| r.get(0))?.collect::<rusqlite::Result<HashSet<i64>>>()?;
                read_playlists(&db, order.iter().copied().filter(|i| favorites.contains(i)).collect())?
            };
            (order, tracks, playlists)
        };
        let rev = self.next_mirror_revision();
        let ok = self
            .mirror
            .patch_local_tracks(DEVICE_ID, &format!("v3:{rev}"), &tracks, &order, Some(&playlists));
        if ok {
            self.files_revision.store(rev, Ordering::SeqCst);
        }
        Ok(ok)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    struct Fixture(PathBuf);
    impl Drop for Fixture {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }
    fn fixture() -> (Fixture, Arc<Store>) {
        let dir = Fixture(std::env::temp_dir().join(format!("lr-ingest-{}", util::token_hex(8))));
        let store = Store::open(&dir.0).unwrap();
        for (id, kind, enabled) in [("one", "standard", 1), ("two", "classical", 1), ("off", "standard", 0)] {
            let path = dir.0.join(id);
            std::fs::create_dir_all(&path).unwrap();
            store
                .db()
                .execute(
                    "INSERT INTO sources(id,name,kind,library_type,enabled,config_json) VALUES(?1,?1,'local',?2,?3,?4)",
                    params![id, kind, enabled, json!({"path":path}).to_string()],
                )
                .unwrap();
        }
        (dir, store)
    }
    fn item(sid: &str, name: &str, online: i64) -> DownloadIngest {
        DownloadIngest {
            source_id: sid.into(),
            rel_path: format!("{name}.flac"),
            file_size: 1024,
            cover_rel: "cover.jpg".into(),
            lrc_rel: format!("{name}.lrc"),
            meta: json!({"id":online,"title":name,"album":"One","artist":"Singer"})
                .as_object()
                .unwrap()
                .clone(),
        }
    }
    #[test]
    fn batch_matches_full_sync_and_never_publishes_partial_results() {
        let (_dir, s) = fixture();
        let first = item("two", "Original", 100);
        let id = s.ingest_download_batch(&[first], || {})[0].as_ref().copied().unwrap();
        s.toggle_favorite(id, Some(true)).unwrap();
        let online = [
            json!({"id":101, "kind":"tidal","title":"Alias"}),
            json!({"id":102,"kind":"tidal","title":"Sonata","artist":"Singer"}),
        ];
        s.playlist_modify_hybrid("Mix", &online, true, None, None).unwrap();
        let old = s.mirror.load(DEVICE_ID).unwrap();
        let a = item("one", "Replaced", 101);
        let mut b = a.clone();
        b.meta.insert("title".into(), json!("Latest"));
        let c = item("two", "Sonata", 999);
        let sid = stable_track_id("two:Sonata.flac");
        s.db()
            .execute_batch(
                "CREATE TABLE IF NOT EXISTS zh_name_changes (track_id INTEGER, field TEXT, original TEXT,
            value TEXT, rolled_back_at INTEGER DEFAULT 0, overlay_only INTEGER DEFAULT 1);",
            )
            .unwrap();
        s.db()
            .execute(
                "INSERT INTO zh_name_changes (track_id,field,original,value) VALUES (?,'title','Sonata','奏鸣曲')",
                [sid],
            )
            .unwrap();
        let r = s.ingest_download_batch(&[a, item("invalid", "Missing", 1), c, b, item("off", "Hidden", 3)], || {
            // The queue can persist progress here and all readers still see the previous index.
            assert!(s.conn.try_lock().is_some());
            assert_eq!(
                s.db()
                    .query_row("SELECT count(*) FROM source_tracks", [], |r| r.get::<_, i64>(0))
                    .unwrap(),
                4
            );
            assert!(Arc::ptr_eq(&old, &s.mirror.load(DEVICE_ID).unwrap()));
        });
        let aid = *r[0].as_ref().unwrap();
        assert!(r[1].is_err());
        assert_eq!(*r[2].as_ref().unwrap(), sid);
        assert_eq!(*r[3].as_ref().unwrap(), aid);
        assert!(r[4].is_ok());
        let after = s.mirror.load(DEVICE_ID).unwrap();
        assert!(Arc::ptr_eq(old.track(id).unwrap(), after.track(id).unwrap()));
        assert_eq!(after.tracks.iter().map(|t| t.id).collect::<Vec<_>>(), vec![aid, id, sid]);
        assert_eq!(after.track(sid).unwrap().classical, 1);
        assert_eq!(after.track(sid).unwrap().title, "奏鸣曲");
        assert_eq!(after.track(sid).unwrap().lyrics, "synced");
        assert_eq!(after.track(aid).unwrap().title, "Latest");
        assert!(after.playlists.iter().any(|(n, ids)| n == "Mix" && ids == &[aid, sid]));
        assert!(after.playlists.iter().any(|(n, ids)| n.starts_with('♥') && ids == &[id]));
        assert_eq!(after.rev, format!("v3:{}", s.files_revision.load(Ordering::SeqCst)));
        assert_ne!(after.rev, old.rev);
        assert_eq!(
            s.db()
                .query_row("SELECT track_count FROM sources WHERE id='one'", [], |r| r.get::<_, i64>(0))
                .unwrap(),
            1
        );
        s.sync_mirror_from_db();
        let full = s.mirror.load(DEVICE_ID).unwrap();
        assert_eq!(full.search, after.search);
        assert_eq!(full.playlists, after.playlists);
        assert_eq!(full.facets, after.facets);
        assert_eq!(full.by_id, after.by_id);
    }
    #[test]
    fn failed_seed_is_rolled_back_and_missing_snapshot_recovers() {
        let (_dir, s) = fixture();
        s.db()
            .execute_batch(
                "CREATE TRIGGER refuse BEFORE INSERT ON tag_seed_cache WHEN NEW.file_name_lower = 'bad.flac'
            BEGIN SELECT RAISE(ABORT, 'test'); END;",
            )
            .unwrap();
        let old_rev = s.files_revision.load(Ordering::SeqCst);
        let bad = item("one", "bad", 1);
        let r = s.ingest_download_batch(&[bad.clone(), item("one", "../outside", 2)], || panic!("nothing to index"));
        assert!(r.iter().all(Result::is_err));
        assert_eq!(s.files_revision.load(Ordering::SeqCst), old_rev);
        s.mirror.delete_device(DEVICE_ID);
        let results = s.ingest_download_batch(&[item("one", "Alpha", 3), bad, item("one", "Beta", 4)], || {});
        assert!(results[0].is_ok() && results[1].is_err() && results[2].is_ok());
        assert_eq!(s.mirror.load(DEVICE_ID).unwrap().tracks.len(), 2);
        assert_eq!(
            s.db()
                .query_row("SELECT COUNT(*) FROM source_tracks", [], |r| r.get::<_, i64>(0))
                .unwrap(),
            2
        );
    }
    #[test]
    fn parallel_downloads_and_refresh_preserve_all_entries() {
        let (_dir, s) = fixture();
        let gate = std::sync::Barrier::new(5);
        std::thread::scope(|scope| {
            for i in 0..5 {
                let (s, g) = (&s, &gate);
                scope.spawn(move || {
                    g.wait();
                    if i == 0 {
                        s.sync_mirror_from_db();
                    } else {
                        assert!(s.ingest_download_batch(&[item("one", &format!("Track{i}"), i)], || {})[0].is_ok());
                    }
                });
            }
        });
        let e = s.mirror.load(DEVICE_ID).unwrap();
        assert_eq!(e.tracks.len(), 4);
        assert_eq!(e.by_id.len(), 4);
        assert_eq!(e.rev, format!("v3:{}", s.files_revision.load(Ordering::SeqCst)));
    }
    #[test]
    fn playback_priority_expires_without_a_stop_event() {
        let (_dir, s) = fixture();
        assert!(!s.prefer_playback());
        s.note_playback();
        assert!(s.prefer_playback());
        s.playback_until_ms.store(util::now_ms() - 1, Ordering::Relaxed);
        assert!(!s.prefer_playback());
        s.active_streams.store(1, Ordering::Relaxed);
        assert!(s.prefer_playback());
    }
}
