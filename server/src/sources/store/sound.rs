//! Only measurements are shared between catalogs. Never put a user's
//! score, feedback or listening history into this module's shared index.
use super::*;
use serde::{Deserialize, Serialize};
use std::sync::Weak;

mod dsp;
mod worker;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Feature {
    pub v: u8,
    pub bpm: u8,
    pub energy: u8,
    pub brightness: u8,
    pub bass: u8,
    pub dynamics: u8,
    pub pulse: u8,
    pub shape: u8,
}
impl Feature {
    pub fn valid(self) -> bool {
        self.v == 1
            && (self.bpm == 0 || (40..=210).contains(&self.bpm))
            && [
                self.energy,
                self.brightness,
                self.bass,
                self.dynamics,
                self.pulse,
                self.shape,
            ]
            .iter()
            .all(|&v| v <= 100)
    }
    pub fn tags(self) -> Vec<&'static str> {
        let mut tags = vec![match self.energy {
            0..=34 => "平缓轻柔",
            65.. => "能量充沛",
            _ => "能量适中",
        }];
        if self.bpm > 0 {
            tags.push(match self.bpm {
                0..=85 => "节奏舒缓",
                125.. => "节奏明快",
                _ => "中速律动",
            })
        }
        if self.pulse >= 60 {
            tags.push("节拍鲜明")
        }
        if self.bass >= 58 {
            tags.push("低频饱满")
        }
        if self.brightness >= 58 {
            tags.push("音色明亮")
        } else if self.brightness <= 30 {
            tags.push("音色柔和")
        }
        if self.dynamics >= 60 {
            tags.push("动态宽广")
        }
        if self.shape >= 60 {
            tags.push("段落起伏明显")
        }
        tags
    }
    pub fn render(self) -> Value {
        let mut v = json!(self);
        v["tags"] = json!(self.tags());
        v
    }
    /// Normalized distance. Never interpret an uncertain beat as silence.
    pub fn distance(self, b: Self) -> i64 {
        let diff = |x: u8, y: u8| i64::from(x.abs_diff(y));
        let mut d = 4 * diff(self.energy, b.energy)
            + 3 * diff(self.brightness, b.brightness)
            + 3 * diff(self.bass, b.bass)
            + 2 * diff(self.dynamics, b.dynamics)
            + 2 * diff(self.pulse, b.pulse)
            + diff(self.shape, b.shape);
        if self.bpm == 0 || b.bpm == 0 {
            d / 15
        } else {
            d += 3 * diff(self.bpm, b.bpm).min(100);
            d / 18
        }
    }
}

pub(super) fn valid_hash(key: &str) -> bool {
    key.len() == 64 && key.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}
pub(super) fn valid_feature(recording: &str, value: &str) -> bool {
    valid_hash(recording) && value.len() <= 192 && serde_json::from_str::<Feature>(value).is_ok_and(|v| v.valid())
}

// A conservative, version-specific join, independent of server IDs, paths
// and account names. Keep movement, release and technical tags intact.
pub(super) fn recording(t: &mirror::MTrack) -> Option<String> {
    let text = |s: &str| s.trim().to_lowercase();
    let title = text(&t.title);
    let artist = text(&t.artist);
    let album = text(&t.album);
    if title.is_empty() || (artist.is_empty() && album.is_empty()) || t.duration < 6 {
        return None;
    }
    Some(util::sha256_hex(
        serde_json::to_vec(&(
            title,
            artist,
            album,
            t.duration,
            t.disc_number,
            t.track_number,
            t.sample_rate,
            t.bit_depth,
            text(&t.conductor),
            text(&t.work),
            text(&t.part),
        ))
        .ok()?,
    ))
}
pub(super) fn install(db: &Connection) -> rusqlite::Result<()> {
    db.execute_batch("CREATE TABLE IF NOT EXISTS sound_features(
        recording TEXT PRIMARY KEY, value TEXT NOT NULL, updated_at INTEGER NOT NULL, local INTEGER NOT NULL);
        CREATE TABLE IF NOT EXISTS sound_jobs(
        track_id INTEGER PRIMARY KEY, stamp TEXT NOT NULL, retry INTEGER NOT NULL, recording TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS sound_control(id INTEGER PRIMARY KEY,enabled INTEGER NOT NULL,revision INTEGER NOT NULL);
        INSERT OR IGNORE INTO sound_control VALUES(1,0,0);
        CREATE TABLE IF NOT EXISTS sound_changes(recording TEXT PRIMARY KEY, revision INTEGER NOT NULL);
        CREATE INDEX IF NOT EXISTS sound_revision ON sound_changes(revision);")?;
    for (action, field) in [("INSERT", "NEW"), ("UPDATE", "NEW"), ("DELETE", "OLD")] {
        db.execute_batch(&format!(
            "CREATE TRIGGER IF NOT EXISTS sound_{action} AFTER {action} ON sound_features BEGIN
            UPDATE sound_control SET revision=revision+1 WHERE id=1;
            INSERT INTO sound_changes SELECT {field}.recording, revision FROM sound_control WHERE id=1
            ON CONFLICT(recording) DO UPDATE SET revision=excluded.revision; END;"
        ))?;
    }
    Ok(())
}

#[derive(Default)]
pub(super) struct State {
    index: Mutex<Index>,
    active: AtomicBool,
    interrupt: AtomicBool,
}
#[derive(Default)]
struct Index {
    entry: Weak<mirror::Entry>,
    revision: i64,
    ids: HashMap<String, Vec<i64>>,
    data: Arc<HashMap<i64, Feature>>,
    enhanced: Arc<HashMap<i64, dna::Feature>>,
    dna_revision: i64,
}
// Both channels have the same change-log format. Only internal constant
// table prefixes are accepted here. Deletions remove stale measurements.
fn refresh<T: Copy + serde::de::DeserializeOwned>(
    db: &Connection,
    prefix: &'static str,
    ids: &HashMap<String, Vec<i64>>,
    data: &mut Arc<HashMap<i64, T>>,
    from: i64,
    to: i64,
    valid: fn(T) -> bool,
) -> rusqlite::Result<()> {
    let mut stmt = db.prepare(&format!(
        "SELECT c.recording,s.value FROM {prefix}_changes c
       LEFT JOIN {prefix}_features s USING(recording) WHERE c.revision>? AND c.revision<=?"
    ))?;
    let mut rows = stmt.query(params![from, to])?;
    while let Some(row) = rows.next()? {
        let Some(tracks) = ids.get(row.get_ref(0)?.as_str().unwrap_or_default()) else {
            continue;
        };
        let value = row
            .get::<_, Option<String>>(1)?
            .and_then(|s| serde_json::from_str::<T>(&s).ok())
            .filter(|v| valid(*v));
        let map = Arc::make_mut(data);
        for &id in tracks {
            if let Some(v) = value {
                map.insert(id, v);
            } else {
                map.remove(&id);
            }
        }
    }
    Ok(())
}
impl Store {
    pub(super) fn sound_revision(&self) -> i64 {
        self.read_db()
            .query_row("SELECT revision FROM sound_control WHERE id=1", [], |r| r.get(0))
            .unwrap_or_default()
    }
    // Hash once per immutable mirror and only decode the changed rows.
    // An empty feature DB adds no per-track work on legacy installations.
    pub(super) fn sound_index(&self) -> ApiResult<Arc<HashMap<i64, Feature>>> {
        let Some(entry) = self.mirror_entry() else {
            return Ok(Default::default());
        };
        let mut cached = self.sound.index.lock();
        let index = &mut *cached;
        let rev = self.sound_revision();
        let enhanced_rev = self.dna_revision();
        if rev == 0 && enhanced_rev == 0 {
            return Ok(Default::default());
        }
        if !index.entry.ptr_eq(&Arc::downgrade(&entry)) || rev < index.revision || enhanced_rev < index.dna_revision {
            *index = Index {
                entry: Arc::downgrade(&entry),
                ..Default::default()
            };
            for t in &entry.tracks {
                if let Some(key) = recording(t) {
                    index.ids.entry(key).or_default().push(t.id)
                }
            }
        }
        if rev > index.revision {
            refresh(
                &self.read_db(),
                "sound",
                &index.ids,
                &mut index.data,
                index.revision,
                rev,
                Feature::valid,
            )?;
            index.revision = rev;
        }
        if enhanced_rev > index.dna_revision {
            refresh(
                &self.read_db(),
                "dna",
                &index.ids,
                &mut index.enhanced,
                index.dna_revision,
                enhanced_rev,
                dna::Feature::valid,
            )?;
            index.dna_revision = enhanced_rev;
        }
        Ok(index.data.clone())
    }
    pub(super) fn dna_index(&self) -> ApiResult<Arc<HashMap<i64, dna::Feature>>> {
        self.sound_index()?;
        Ok(self.sound.index.lock().enhanced.clone())
    }
}
