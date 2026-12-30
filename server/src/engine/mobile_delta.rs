//! Persist only ordered IDs and row digests. No playback URLs, credentials or user profile data.
use super::*;
use serde::{Deserialize, Serialize};
use std::path::Path;

#[derive(Serialize, Deserialize)]
struct Index {
    rows: Vec<(i64, String)>,
    lists: String,
}
pub(super) struct Snapshot {
    pub body: Arc<MobileBody>,
    index: Index,
    ranges: Vec<std::ops::Range<usize>>,
    lists_start: usize,
    lists_end: usize,
    revision: String,
    ids_hash: String,
}
fn path(dir: &Path, rev: &str) -> Option<PathBuf> {
    let hash = rev.strip_prefix("d1-")?;
    (hash.len() == 64 && hash.bytes().all(|b| b.is_ascii_hexdigit()))
        .then(|| dir.join(format!("{rev}.idx")))
}
fn save(dir: &Path, rev: &str, index: &[u8]) {
    let Some(file) = path(dir, rev) else { return };
    if util::atomic_write(&file, index).is_err() {
        return;
    }
    let Ok(entries) = std::fs::read_dir(dir) else {
        return;
    };
    let mut old: Vec<_> = entries
        .flatten()
        .filter_map(|e| {
            let p = e.path();
            if p == file || path(dir, p.file_stem()?.to_str()?)? != p {
                return None;
            }
            Some((e.metadata().ok()?.modified().ok()?, p))
        })
        .collect();
    old.sort_unstable_by(|a, b| b.cmp(a));
    for (_, p) in old.into_iter().skip(31) {
        let _ = std::fs::remove_file(p);
    }
}
fn push_json(buf: &mut Vec<u8>, v: &impl Serialize) {
    serde_json::to_writer(buf, v).expect("serializable mobile library fields");
}
impl Snapshot {
    pub fn build(
        engine: &Engine,
        entry: &crate::mirror::Entry,
        standard: usize,
        classical: usize,
        dir: &Path,
    ) -> Self {
        let originals = engine.store.mobile_original_fields_map();
        let folders = engine.store.mobile_folder_map();
        let covers = engine.store.mobile_cover_versions();
        let mut raw = Vec::with_capacity(entry.tracks.len() * 440);
        raw.extend_from_slice(br#"{"tracks":["#);
        let mut rows = Vec::with_capacity(entry.tracks.len());
        let mut ranges = Vec::with_capacity(entry.tracks.len());
        let mut ids = Vec::with_capacity(entry.tracks.len() * 8);
        for t in &entry.tracks {
            if !rows.is_empty() {
                raw.push(b',')
            }
            let start = raw.len();
            let row =
                Engine::mobile_track(entry, t, originals.get(&t.id), folders.get(&t.id), &covers);
            push_json(&mut raw, &row);
            rows.push((t.id, util::sha256_hex(&raw[start..])));
            ids.extend_from_slice(&t.id.to_be_bytes());
            ranges.push(start..raw.len());
        }
        raw.extend_from_slice(br#"],"playlists":"#);
        let lists_start = raw.len();
        raw.push(b'{');
        // The snapshot is shared across accounts. Personal likes arrive through profile-sync.
        for (i, (name, items)) in entry.playlists.iter().filter(|(name,_)|name!=crate::sources::LIKES).enumerate() {
            if i > 0 {
                raw.push(b',')
            }
            push_json(&mut raw, name);
            raw.push(b':');
            push_json(&mut raw, items);
        }
        raw.push(b'}');
        let lists_end = raw.len();
        let index = Index {
            rows,
            lists: util::sha256_hex(&raw[lists_start..]),
        };
        let encoded = serde_json::to_vec(&index).unwrap();
        let revision = format!("d1-{}", util::sha256_hex(&encoded));
        let ids_hash = util::sha256_hex(ids);
        save(dir, &revision, &encoded);
        raw.extend_from_slice(format!(r#","revision":"{revision}","total":{},"idsHash":"{ids_hash}","standardSources":{standard},"classicalSources":{classical}}}"#,index.rows.len()).as_bytes());
        let gz = util::gzip_bytes(&raw);
        Self {
            body: Arc::new(MobileBody { raw, gz }),
            index,
            ranges,
            lists_start,
            lists_end,
            revision,
            ids_hash,
        }
    }

    pub fn reply(
        &self,
        dir: &Path,
        base: &str,
        delta: bool,
        standard: usize,
        classical: usize,
    ) -> MobileLibrary {
        if base == self.revision {
            return MobileLibrary::Small(
                json!({"upToDate":true,"revision":base,"standardSources":standard,"classicalSources":classical,"total":self.index.rows.len(),"idsHash":self.ids_hash}),
            );
        }
        if delta {
            if let Some(body) = self.patch(dir, base, standard, classical) {
                return MobileLibrary::Body(Arc::new(body));
            }
        }
        MobileLibrary::Body(self.body.clone())
    }

    fn patch(
        &self,
        dir: &Path,
        base: &str,
        standard: usize,
        classical: usize,
    ) -> Option<MobileBody> {
        let file = path(dir, base)?;
        if file.metadata().ok()?.len() > 64 * 1024 * 1024 {
            return None;
        }
        let data = std::fs::read(file).ok()?;
        if format!("d1-{}", util::sha256_hex(&data)) != base {
            return None;
        }
        let old: Index = serde_json::from_slice(&data).ok()?;
        let mut leftover: HashMap<_, _> = old
            .rows
            .iter()
            .enumerate()
            .map(|(i, (id, h))| (*id, (i, h)))
            .collect();
        if leftover.len() != old.rows.len() {
            return None;
        }
        let mut moved = false;
        let mut last = None;
        let mut positions = Vec::new();
        let mut raw = Vec::new();
        raw.extend_from_slice(br#"{"delta":true,"upserts":["#);
        for (i, (id, h)) in self.index.rows.iter().enumerate() {
            if let Some((j, hash)) = leftover.remove(id) {
                if hash == h {
                    moved |= last.is_some_and(|v| j < v);
                    last = Some(j);
                    continue;
                }
            }
            if !positions.is_empty() {
                raw.push(b',')
            }
            positions.push(i);
            raw.extend_from_slice(&self.body.raw[self.ranges[i].clone()]);
        }
        let mut meta = json!({"baseRevision":base,"revision":self.revision,"total":self.index.rows.len(),
            "idsHash":self.ids_hash,"standardSources":standard,"classicalSources":classical,
            "positions":positions,"removed":leftover.into_keys().collect::<Vec<_>>()});
        if moved {
            meta["order"] = json!(self.index.rows.iter().map(|r| r.0).collect::<Vec<_>>());
        }
        raw.extend_from_slice(b"],");
        raw.extend_from_slice(&serde_json::to_vec(&meta).ok()?[1..]);
        raw.pop();
        if old.lists == self.index.lists {
            raw.extend_from_slice(br#","playlistsUnchanged":true}"#);
        } else {
            raw.extend_from_slice(br#","playlists":"#);
            raw.extend_from_slice(&self.body.raw[self.lists_start..self.lists_end]);
            raw.push(b'}');
        }
        if raw.len() >= self.body.raw.len() {
            return None;
        }
        let gz = util::gzip_bytes(&raw);
        (gz.len() < self.body.gz.len()).then_some(MobileBody { raw, gz })
    }
}
