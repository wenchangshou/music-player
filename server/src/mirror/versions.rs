//! Shared catalog metadata is independent of the user's choice. Each query
//! supplies its own preferences, and always filters candidates before folding.
use super::{heur, Entry, MTrack};
use crate::text::{search_norm, to_simplified, BroadQuery};
use crate::util;
use regex::Regex;
use serde_json::{json, Value};
use std::cmp::Reverse;
use std::collections::{HashMap, HashSet};
use std::sync::{Arc, LazyLock};

// Strip only *release* suffixes. "Live", "Acoustic", "Instrumental", a
// different language, remixes and re-recordings must retain their identities.
static RELEASE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(
 r"(?ix)(?:\s*[(（\[【]|\s+[-–—:]\s*|\s+)(?:(?:19|20)\d{2}\s*)?(?:(?:digitally\s+|digital\s+)?re-?master(?:ed)?(?:\s+(?:version|edition))?|(?:数码|数字|高清|母带)?重(?:制|製|置)(?:版)?|hi-?res|sacd|shm-cd|hdcd|u?hqcd|(?:16|24|32)\s*bit)(?:\s+(?:19|20)\d{2})?\s*[)）\]】]?\s*$").unwrap()
});
static DISTINCT: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(
 r"(?i)\b(?:live|concert|tour|remix|demo|unplugged|acoustic|karaoke|instrumental|re-?recorded|alternate|radio edit|mono|stereo mix)\b|演唱会|音乐会|现场|不插电|伴奏|纯音乐|混音|重录|重新录制|翻唱|国语版|粤语版|日语版").unwrap()
});

fn fold(s: &str) -> String {
    to_simplified(s).to_lowercase().split_whitespace().collect::<Vec<_>>().join(" ")
}
fn needs_recording_code(t: &MTrack) -> bool {
    heur::is_classical(t) || !t.work.is_empty() || !t.part.is_empty() || !t.conductor.is_empty() || !t.ensemble.is_empty()
}
fn recording_key(t: &MTrack) -> Option<(String, String, String)> {
    if t.id >= 0 {
        return None;
    }
    let credit = fold(&t.artist);
    let title = fold(&t.title);
    let bare = RELEASE.replace(&title, "");
    let bare = bare.trim();
    if matches!(
        credit.as_str(),
        "" | "unknown" | "unknown artist" | "various artists" | "群星" | "未知" | "未知艺人" | "未知艺术家" | "未知歌手"
    ) || matches!(bare, "" | "unknown" | "未知" | "未知曲目" | "未命名曲目")
    {
        return None;
    }
    let album = fold(&t.album);
    let mut performance = String::new();
    if DISTINCT.is_match(&title) || DISTINCT.is_match(&album) {
        // A same-title live performance may have been recorded on a different date.
        performance = album;
    }
    if needs_recording_code(t) {
        // Work titles alone do not identify a recording. The caller also
        // requires an identical recording code for classical movements.
        for field in [&t.composer, &t.work, &t.part, &t.conductor, &t.ensemble] {
            performance.push('\0');
            performance.push_str(&fold(field));
        }
    }
    Some((credit, bare.into(), performance))
}

pub(crate) fn valid_isrc(raw: &str) -> Option<String> {
    let code = raw.trim().replace(['-', ' '], "").to_ascii_uppercase();
    let b = code.as_bytes();
    (b.len() == 12
        && b[..2].iter().all(u8::is_ascii_alphabetic)
        && b[2..5].iter().all(u8::is_ascii_alphanumeric)
        && b[5..].iter().all(u8::is_ascii_digit))
    .then_some(code)
}

#[derive(Default)]
pub(crate) struct RecordingIndex {
    groups: Vec<Vec<i64>>,
    members: HashMap<i64, (usize, usize)>,
    labels: HashMap<i64, String>,
}

impl RecordingIndex {
    pub fn build(e: &Entry, codes: &HashMap<i64, String>) -> Self {
        let mut raw = HashMap::new();
        for t in &e.tracks {
            let Some(key) = recording_key(t) else { continue };
            if !codes.contains_key(&t.id) && (t.duration <= 0 || needs_recording_code(t)) {
                continue;
            }
            raw.entry(key).or_insert_with(Vec::new).push(t.as_ref());
        }
        let mut result = Self::default();
        let mut add = |batch: &mut Vec<&MTrack>| {
            if batch.len() < 2 {
                batch.clear();
                return;
            }
            batch.sort_by_key(|t| Reverse((t.lossless || super::is_hi_res(t), t.bit_depth, t.sample_rate, t.bitrate, t.id)));
            let mut ids = Vec::new();
            for t in batch.drain(..) {
                ids.push(t.id);
                let title = fold(&t.title);
                let edition = if RELEASE.is_match(&title) {
                    RELEASE
                        .find(&title)
                        .unwrap()
                        .as_str()
                        .trim_matches(|ch: char| ch.is_whitespace() || "()[]【】（）-–—:".contains(ch))
                        .to_string()
                } else {
                    String::new()
                };
                let quality = if !t.audio_badge.trim().is_empty() {
                    t.audio_badge.clone()
                } else if t.bit_depth > 0 && t.sample_rate > 0 {
                    format!("{}bit / {}kHz", t.bit_depth, t.sample_rate as f64 / 1000.)
                } else {
                    t.audio_format.to_uppercase()
                };
                let label = [edition, t.year.clone(), quality]
                    .into_iter()
                    .filter(|s| !s.trim().is_empty())
                    .collect::<Vec<_>>()
                    .join(" · ");
                result.labels.insert(t.id, if label.is_empty() { t.album.clone() } else { label });
            }
            result.groups.push(ids);
        };
        for (_, mut tracks) in raw {
            if tracks.len() < 2 {
                continue;
            }
            // Missing codes may join an unambiguous release, but never act
            // as a bridge between two *different* known recordings.
            let different = tracks.iter().filter_map(|t| codes.get(&t.id)).collect::<HashSet<_>>().len() > 1;
            let code = |t: &MTrack| {
                if different || needs_recording_code(t) || t.duration <= 0 {
                    codes.get(&t.id)
                } else {
                    None
                }
            };
            tracks.sort_by_key(|t| (code(t), t.duration, t.id));
            let mut batch: Vec<&MTrack> = Vec::new();
            for t in tracks {
                if let Some(&first) = batch.first() {
                    let tolerance = if first.duration < 60 { 1 } else { 2 };
                    if code(first) != code(t) || t.duration - first.duration > tolerance {
                        add(&mut batch);
                    }
                }
                batch.push(t);
            }
            add(&mut batch);
        }
        // Stable output across restarts, independent of hash map iteration.
        result.groups.sort_unstable_by_key(|ids| ids[0]);
        for (n, ids) in result.groups.iter().enumerate() {
            for (position, &id) in ids.iter().enumerate() {
                result.members.insert(id, (n, position));
            }
        }
        result
    }

    pub fn group(&self, id: i64) -> Option<&[i64]> {
        self.members.get(&id).map(|&(n, _)| self.groups[n].as_slice())
    }
}

#[derive(Default)]
pub struct VersionView {
    pub(crate) index: Arc<RecordingIndex>,
    preferred: HashMap<usize, i64>,
    weights: HashMap<i64, i64>,
}

impl VersionView {
    pub(crate) fn new(index: Arc<RecordingIndex>, choices: &[i64], mut weights: HashMap<i64, i64>) -> Self {
        let mut preferred = HashMap::new();
        for &id in choices {
            if let Some(&(n, _)) = index.members.get(&id) {
                preferred.entry(n).or_insert(id);
            }
        }
        for &id in preferred.values() {
            *weights.entry(id).or_default() += 100;
        }
        Self { index, preferred, weights }
    }
    pub fn preferred(&self, id: i64) -> i64 {
        self.index
            .members
            .get(&id)
            .and_then(|(n, _)| self.preferred.get(n))
            .copied()
            .unwrap_or_default()
    }
    pub fn key(&self, id: i64) -> i64 {
        self.index.group(id).map(|ids| ids[0]).unwrap_or(id)
    }
    pub fn weight(&self, id: i64) -> i64 {
        self.weights.get(&id).copied().unwrap_or_default()
    }
    pub fn decorate(&self, t: &mut Value) {
        let id = util::i(t, "id", 0);
        if let Some(ids) = self.index.group(id) {
            let preferred = self.preferred(id);
            t["versionCount"] = json!(ids.len());
            t["preferredId"] = json!(preferred);
            t["isPreferredVersion"] = json!(preferred == id);
            t["versionLabel"] = json!(self.index.labels.get(&id));
        }
    }
    pub fn snapshot(&self, out: &mut Value) {
        out["versionGroups"] = Value::Array(
            self.index
                .groups
                .iter()
                .map(|ids| json!({"ids":ids,"preferredId":self.preferred(ids[0])}))
                .collect(),
        );
        out["searchWeights"] = json!(self.weights);
    }
    pub fn recommend(&self, id: i64, allowed: impl Fn(i64) -> bool) -> i64 {
        let choice = self.preferred(id);
        if choice != 0 && allowed(choice) {
            choice
        } else {
            id
        }
    }

    // All filters have run at this point. An explicit release/album query
    // cannot pull in a preferred version that didn't match the query.
    pub fn rank(&self, tracks: &mut Vec<&Arc<MTrack>>, query: &str, bq: &BroadQuery, collapse: bool, personal: bool) {
        if tracks.len() < 2 {
            return;
        }
        if personal {
            let q = search_norm(query);
            tracks.sort_by_cached_key(|t| {
                let title = search_norm(&t.title);
                let tier = if title == q {
                    4
                } else if title.starts_with(&q) {
                    3
                } else if title.contains(&q) {
                    2
                } else {
                    1
                };
                let field = |s: &str, weight: u32| {
                    let compact: String = s.chars().filter(|c| !c.is_whitespace()).collect();
                    if bq.matches_strict(s, &compact) {
                        weight
                    } else {
                        bq.broad_score(s, &compact) * weight / 200
                    }
                };
                let artist = search_norm(&format!("{} {} {} {}", t.artist, t.album_artist, t.orig_credit, t.composer));
                let album = search_norm(&format!("{} {}", t.album, t.orig_names));
                let relevance = field(&title, 400) + field(&artist, 200) + field(&album, 120);
                Reverse((tier, relevance, self.weight(t.id)))
            });
        }
        if !collapse {
            return;
        }
        let mut slots = HashMap::new();
        let mut grouped: Vec<&Arc<MTrack>> = Vec::with_capacity(tracks.len());
        for &t in tracks.iter() {
            let Some(&(n, _)) = self.index.members.get(&t.id) else {
                grouped.push(t);
                continue;
            };
            let choice = self.preferred.get(&n);
            let priority = |id: i64| (Some(&id) == choice, self.weight(id), Reverse(self.index.members[&id].1));
            let slot = *slots.entry(n).or_insert(grouped.len());
            if slot == grouped.len() {
                grouped.push(t);
            } else if priority(t.id) > priority(grouped[slot].id) {
                grouped[slot] = t;
            }
        }
        *tracks = grouped;
    }
}
