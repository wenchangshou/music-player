//! Cross-server references never use a library ID, path, file timestamp or URL.
//! Match a single copy, or leave the change pending until the catalog improves.
use crate::{
    mirror::versions::valid_isrc,
    streaming::{classify_online_track_id, NETEASE_ID_BASE, QOBUZ_ID_BASE},
    text::name_key,
    util,
};
use rusqlite::Connection;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::HashMap;

fn zero(n: &i64) -> bool {
    *n == 0
}

#[derive(Serialize, Deserialize, Default, Clone, Debug, PartialEq, Eq, Hash)]
#[serde(default, rename_all = "camelCase", deny_unknown_fields)]
pub(super) struct TrackRef {
    pub(super) title: String,
    pub(super) artist: String,
    pub(super) album: String,
    pub(super) duration_ms: i64,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub(super) isrc: String,
    #[serde(skip_serializing_if = "zero")]
    pub(super) online_id: i64,
    #[serde(skip_serializing_if = "zero")]
    pub(super) year: i64,
    #[serde(skip_serializing_if = "zero")]
    pub(super) disc: i64,
    #[serde(skip_serializing_if = "zero")]
    pub(super) number: i64,
    #[serde(skip_serializing_if = "zero")]
    pub(super) bit_depth: i64,
    #[serde(skip_serializing_if = "zero")]
    pub(super) sample_rate: i64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(super) classical: Option<Box<Performance>>,
}

#[derive(Serialize, Deserialize, Default, Clone, Debug, PartialEq, Eq, Hash)]
#[serde(default, deny_unknown_fields)]
pub(super) struct Performance {
    composer: String,
    work: String,
    part: String,
    conductor: String,
    ensemble: String,
}

fn safe_text(s: &str) -> bool {
    s.len() <= 768
        && !s.chars().any(char::is_control)
        && !s.trim_start().starts_with(['/', '~'])
        && !s.contains('\\')
        && !s.contains("://")
}

fn valid_online(id: i64) -> bool {
    (1..(1_i64 << 53)).contains(&id) && classify_online_track_id(id).1 > 0
}

fn online_id(meta: &Value) -> i64 {
    // Ingest replaces meta.id with a local negative ID. The provider's original
    // numeric ID survives in the internal route. Never send the route itself.
    let kind = meta["kind"].as_str().unwrap_or_default();
    if let Some(id) = meta["streamUrl"]
        .as_str()
        .and_then(|s| s.strip_prefix("/api/stream/"))
        .and_then(|s| s.parse::<i64>().ok())
        .filter(|&id| valid_online(id) && classify_online_track_id(id).0 == kind)
    {
        return id;
    }
    for (key, base) in [
        ("tidalTrackId", 0),
        ("tidalId", 0),
        ("qobuzId", QOBUZ_ID_BASE),
        ("neteaseId", NETEASE_ID_BASE),
    ] {
        let raw = util::i(meta, key, 0);
        if (1..QOBUZ_ID_BASE).contains(&raw) {
            return base + raw;
        }
    }
    let id = util::i(meta, "id", 0);
    if valid_online(id) && classify_online_track_id(id).0 == kind {
        id
    } else {
        0
    }
}

impl TrackRef {
    fn from_meta(m: &Value, classical: bool) -> Self {
        let field = |k: &str| m[k].as_str().unwrap_or_default().trim().to_owned();
        let classical = classical
            || util::i(m, "classical", 0) == 1
            || matches!(m["genre"].as_str(), Some("Classical" | "古典" | "古典音乐"))
            || ["work", "part", "conductor", "ensemble"].iter().any(|k| util::b(m, k));
        let duration_ms = (util::f(m, "duration", 0.) * 1000.).round() as i64;
        Self {
            title: field("title"),
            artist: field("artist"),
            album: field("album"),
            duration_ms: if duration_ms > 0 {
                duration_ms
            } else {
                util::i(m, "durationMs", 0)
            },
            isrc: ["isrc", "ISRC"]
                .iter()
                .find_map(|k| valid_isrc(m[*k].as_str()?))
                .unwrap_or_default(),
            online_id: online_id(m),
            year: util::s(m, "year")
                .get(..4)
                .and_then(|y| y.parse().ok())
                .unwrap_or_default(),
            disc: util::i(m, "discNumber", 0),
            number: util::i(m, "trackNumber", 0),
            bit_depth: util::i(m, "bitDepth", 0),
            sample_rate: util::i(m, "sampleRate", 0),
            classical: classical.then(|| {
                Box::new(Performance {
                    composer: field("composer"),
                    work: field("work"),
                    part: field("part"),
                    conductor: field("conductor"),
                    ensemble: field("ensemble"),
                })
            }),
        }
    }

    pub(super) fn valid(&self) -> bool {
        (!self.title.trim().is_empty() || self.online_id != 0 || !self.isrc.is_empty())
            && (0..=86_400_000).contains(&self.duration_ms)
            && (0..=9999).contains(&self.year)
            && (0..=65535).contains(&self.number)
            && (0..=65535).contains(&self.disc)
            && (0..=64).contains(&self.bit_depth)
            && (0..=50_000_000).contains(&self.sample_rate)
            && (self.online_id == 0 || valid_online(self.online_id))
            && (self.isrc.is_empty() || (self.isrc.len() == 12 && valid_isrc(&self.isrc).as_ref() == Some(&self.isrc)))
            && safe_text(&self.title)
            && safe_text(&self.artist)
            && safe_text(&self.album)
            && self.classical.as_ref().is_none_or(|p| {
                [&p.composer, &p.work, &p.part, &p.conductor, &p.ensemble]
                    .iter()
                    .all(|s| safe_text(s))
            })
    }

    fn names(&self) -> (String, String) {
        // Preserve punctuation and all release markers, including Live, Mono,
        // Remix, language, remaster and year. Do not reuse fuzzy search keys.
        (name_key(&self.title), name_key(&self.artist))
    }

    fn compatible(&self, local: &Self, edition: bool) -> bool {
        let identified = (self.online_id > 0 && self.online_id == local.online_id)
            || (!self.isrc.is_empty() && self.isrc == local.isrc);
        if (!self.isrc.is_empty() && !local.isrc.is_empty() && self.isrc != local.isrc)
            || (self.online_id > 0
                && local.online_id > 0
                && self.online_id != local.online_id
                && classify_online_track_id(self.online_id).0 == classify_online_track_id(local.online_id).0)
        {
            return false;
        }
        let shortest = self.duration_ms.min(local.duration_ms);
        if shortest == 0 {
            if !identified {
                return false;
            }
        } else if self.duration_ms.abs_diff(local.duration_ms) > if shortest < 60_000 { 1000 } else { 2000 } {
            return false;
        }
        if self.classical.is_some() || local.classical.is_some() {
            // A work and movement, even with a nearly identical duration, are
            // insufficient to identify the actual performance.
            if !identified || self.classical != local.classical {
                return false;
            }
        }
        let conflicts = |a, b| a != 0 && b != 0 && a != b;
        if conflicts(self.year, local.year) || conflicts(self.disc, local.disc) || conflicts(self.number, local.number)
        {
            return false;
        }
        if edition && (conflicts(self.bit_depth, local.bit_depth) || conflicts(self.sample_rate, local.sample_rate)) {
            return false;
        }
        let album = name_key(&self.album);
        let other = name_key(&local.album);
        if (!album.is_empty() && !other.is_empty() && album != other) || (edition && album != other) {
            return false;
        }
        if identified {
            // Check contradictory tags even with a matching code. Several
            // releases can carry the same ISRC despite a different master.
            return (self.title.is_empty()
                || local.title.is_empty()
                || name_key(&self.title) == name_key(&local.title))
                && (self.artist.is_empty()
                    || local.artist.is_empty()
                    || name_key(&self.artist) == name_key(&local.artist));
        }
        // The artist/title pair already matched through the name index.
        !album.is_empty() && album == other && !matches!(album.as_str(), "unknown" | "unknown album" | "未知专辑")
    }
}

#[derive(Default)]
pub(super) struct Catalog {
    tracks: HashMap<i64, TrackRef>,
    online: HashMap<i64, Vec<i64>>,
    codes: HashMap<String, Vec<i64>>,
    names: HashMap<(String, String), Vec<i64>>,
}

impl Catalog {
    pub(super) fn load(db: &Connection) -> rusqlite::Result<Self> {
        let mut out = Self::default();
        let mut st = db.prepare(
            "SELECT t.id, t.meta_json, s.library_type = 'classical' FROM source_tracks t
             JOIN sources s ON s.id=t.source_id WHERE s.enabled=1 AND t.id<0",
        )?;
        let mut rows = st.query([])?;
        while let Some(row) = rows.next()? {
            let id = row.get(0)?;
            let Ok(meta) = serde_json::from_slice::<Value>(row.get_ref(1)?.as_bytes()?) else {
                continue;
            };
            let track = TrackRef::from_meta(&meta, row.get(2)?);
            if !track.valid() {
                continue;
            }
            if track.online_id > 0 {
                out.online.entry(track.online_id).or_default().push(id);
            }
            if !track.isrc.is_empty() {
                out.codes.entry(track.isrc.clone()).or_default().push(id);
            }
            let names = track.names();
            if !matches!(names.0.as_str(), "" | "unknown" | "未知" | "未知曲目" | "未命名曲目")
                && !matches!(
                    names.1.as_str(),
                    "" | "unknown"
                        | "unknown artist"
                        | "various artists"
                        | "群星"
                        | "未知"
                        | "未知艺术家"
                        | "未知歌手"
                        | "未知艺人"
                )
            {
                out.names.entry(names).or_default().push(id);
            }
            out.tracks.insert(id, track);
        }
        Ok(out)
    }

    pub(super) fn get(&self, id: i64) -> Option<&TrackRef> {
        self.tracks.get(&id)
    }

    pub(super) fn resolve(&self, track: &TrackRef) -> Option<i64> {
        self.find(track, false)
    }

    pub(super) fn resolve_edition(&self, track: &TrackRef) -> Option<i64> {
        self.find(track, true)
    }

    fn find(&self, track: &TrackRef, edition: bool) -> Option<i64> {
        if !track.valid() {
            return None;
        }
        let candidates = self
            .online
            .get(&track.online_id)
            .or_else(|| self.codes.get(&track.isrc))
            .or_else(|| self.names.get(&track.names()))?;
        let mut matches = candidates
            .iter()
            .copied()
            .filter(|id| track.compatible(&self.tracks[id], edition));
        let id = matches.next()?;
        matches.next().is_none().then_some(id)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn catalog(rows: &[Value]) -> Catalog {
        let db = Connection::open_in_memory().unwrap();
        db.execute_batch(
            "CREATE TABLE sources(id TEXT, enabled INTEGER, library_type TEXT);
             CREATE TABLE source_tracks(id INTEGER, source_id TEXT, meta_json TEXT);
             INSERT INTO sources VALUES('nas',1,'standard'),('off',0,'standard');
             INSERT INTO source_tracks VALUES(-99,'nas','invalid');",
        )
        .unwrap();
        for (i, m) in rows.iter().enumerate() {
            db.execute(
                "INSERT INTO source_tracks VALUES(?,?,?)",
                rusqlite::params![
                    -(i as i64) - 1,
                    if m["disabled"] == true { "off" } else { "nas" },
                    m.to_string()
                ],
            )
            .unwrap();
        }
        Catalog::load(&db).unwrap()
    }

    fn song() -> Value {
        json!({"title":"Blue Horizon","artist":"Mira","album":"Spring","duration":180})
    }

    #[test]
    fn portable_tags_remap_different_ids_and_ignore_disabled_sources() {
        let mut off = song();
        off["disabled"] = json!(true);
        let c = catalog(&[off, song()]);
        let r = TrackRef::from_meta(
            &json!({
                "id":-1, "title":"Blue   HORIZON", "artist":"MIRA", "album":"Spring",
                "durationMs":181500, "rel_path":"private", "streamUrl":"https://example.test/secret",
                "cover":"private","description":"private","config":{"password":"private"}
            }),
            false,
        );
        assert!(c.get(-1).is_none());
        assert_eq!(c.resolve(&r), Some(-2));
        let encoded = serde_json::to_string(&r).unwrap();
        assert!(!encoded.contains("private") && !encoded.contains("secret") && !encoded.contains("-1"));
        assert_eq!(serde_json::from_str::<TrackRef>(&encoded).unwrap(), r);
        let mut different = r;
        different.duration_ms = 183_000;
        assert_eq!(c.resolve(&different), None);
        different.duration_ms = 0;
        assert_eq!(c.resolve(&different), None);
    }

    #[test]
    fn provider_ids_are_scoped_and_do_not_override_conflicting_codes() {
        let mut a = song();
        a["id"] = json!(-150);
        a["kind"] = json!("tidal");
        a["streamUrl"] = json!("/api/stream/42");
        a["isrc"] = json!("us-aaA-24-00001");
        let mut b = song();
        b["qobuzId"] = json!(42);
        let c = catalog(&[a, b]);
        let mut r = c.get(-1).unwrap().clone();
        assert_eq!(r.isrc, "USAAA2400001");
        assert_eq!(r.online_id, 42);
        assert_eq!(c.resolve(&r), Some(-1));
        assert_eq!(c.get(-2).unwrap().online_id, QOBUZ_ID_BASE + 42);
        r.isrc = "USAAA2400002".into();
        assert_eq!(c.resolve(&r), None);
        r.isrc.clear();
        r.online_id = QOBUZ_ID_BASE + 42;
        assert_eq!(c.resolve(&r), Some(-2));
    }

    #[test]
    fn same_recording_code_does_not_select_a_different_edition() {
        let mut a = song();
        a["isrc"] = json!("USAAA2400001");
        a["bitDepth"] = json!(16);
        let c = catalog(&[a.clone()]);
        let mut r = c.get(-1).unwrap().clone();
        assert_eq!(c.resolve_edition(&r), Some(-1));
        for title in [
            "Blue Horizon (Live)",
            "Blue Horizon (2024 Remaster)",
            "Blue Horizon (Acoustic)",
        ] {
            r.title = title.to_string();
            assert_eq!(c.resolve(&r), None);
        }
        r.title = "Blue Horizon".into();
        r.album = "Live at Leeds".into();
        assert_eq!(c.resolve(&r), None);
        r.album = "Spring".into();
        r.bit_depth = 24;
        assert_eq!(c.resolve_edition(&r), None);
        let mut b = a.clone();
        b["bitDepth"] = json!(24);
        let two = catalog(&[a, b]);
        assert_eq!(two.resolve_edition(&r), Some(-2));
        r.bit_depth = 0;
        assert_eq!(two.resolve(&r), None);
        assert_eq!(two.resolve_edition(&r), None);
    }

    #[test]
    fn classical_recordings_need_an_identifier_and_matching_performers() {
        let mut a = song();
        a["work"] = json!("Dance");
        a["conductor"] = json!("Maestro A");
        let c = catalog(&[a.clone()]);
        assert_eq!(c.resolve(c.get(-1).unwrap()), None);
        a["isrc"] = json!("USAAA2400001");
        let coded = catalog(&[a.clone()]);
        assert_eq!(coded.resolve(coded.get(-1).unwrap()), Some(-1));
        a["conductor"] = json!("Maestro B");
        assert_eq!(coded.resolve(&TrackRef::from_meta(&a, false)), None);
    }

    #[test]
    fn malformed_or_private_track_fields_are_not_eligible_for_transfer() {
        let c = catalog(&[song()]);
        let mut r = c.get(-1).unwrap().clone();
        for title in ["/share/music/secret", "file:///data/song", "a\0b", &"a".repeat(769)] {
            r.title = title.into();
            assert!(!r.valid());
        }
        r.title = "Blue Horizon".into();
        r.duration_ms = -1;
        assert!(!r.valid());
        r.duration_ms = 0;
        r.online_id = -1;
        assert!(!r.valid());
        assert!(serde_json::from_value::<TrackRef>(json!({"title":"Track","path":"private"})).is_err());
    }
}
