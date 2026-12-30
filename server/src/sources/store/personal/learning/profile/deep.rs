//! Fold the same immutable play evidence on both peers. No model weights,
//! local file ids or queue snapshots need to travel between installations.
use super::*;
use corrections::{scene_name, slot, Correction};

#[derive(Default)]
pub(super) struct Deep {
    pub enabled: bool,
    ignored: HashSet<String>,
    feedback: Vec<Value>,
    adjustments: HashMap<u64, i64>,
    contextual: HashMap<u64, i64>,
    rest: HashMap<u64, i64>,
    recent: HashMap<u64, i64>,
    intentional: HashMap<u64, i64>,
    scene_days: HashSet<i64>,
    scene_habits: HashMap<u64, (String, HashSet<i64>)>,
    // Only dimension pairs can acquire a contextual penalty. A skip may
    // never lower the rank of an entire language, decade, genre or artist.
    misses: HashMap<(u64, u64), HashSet<i64>>,
    accepted: HashSet<(u64, u64)>,
    last: Option<Choice>,
    edges: HashMap<(u64, u64), HashSet<i64>>,
    artist_edges: HashMap<(u64, u64), HashSet<i64>>,
    titles: HashMap<u64, String>,
    trends: [Trend; 2],
}
struct Choice {
    track: u64,
    artist: u64,
    at: i64,
    played: i64,
}
#[derive(Default)]
struct Trend {
    by_track: HashMap<u64, Response>,
}
struct Response {
    at: i64,
    accepted: bool,
    skipped: bool,
    replayed: bool,
    fresh: bool,
    liked: bool,
}
impl Trend {
    fn render(&self, now: i64) -> Value {
        let mut eligible = 0;
        let mut replayed = 0;
        let mut accepted = 0;
        let mut skipped = 0;
        let mut fresh = 0;
        let mut liked = 0;
        for r in self.by_track.values() {
            if now - r.at >= 7 * DAY {
                eligible += 1;
                replayed += i64::from(r.replayed);
            }
            accepted += i64::from(r.accepted);
            skipped += i64::from(r.skipped);
            fresh += i64::from(r.fresh);
            liked += i64::from(r.fresh && r.liked);
        }
        json!({"total":self.by_track.len(),"accepted":accepted,"skipped":skipped,"eligible":eligible,"replayed":replayed,"fresh":fresh,"liked":liked})
    }
}
fn identity(key: &str) -> u64 {
    key.get(..16)
        .and_then(|v| u64::from_str_radix(v, 16).ok())
        .unwrap_or_default()
}
fn skip_pair(tags: &Keys) -> Option<(u64, u64)> {
    let a = tags[0];
    let b = [tags[5], tags[2], tags[1]].into_iter().find(|&k| k != 0)?;
    (a != 0).then_some((a, b))
}

impl Model {
    fn scene_slot(&self) -> usize {
        self.now_period + 5 * usize::from(self.weekend)
    }
    pub fn identity(t: &mirror::MTrack) -> u64 {
        identity(&key(&t.title, &t.artist, &t.album))
    }
    pub(super) fn apply_correction(&mut self, subject: String, value: &str, stamp: i64, now: i64, detail: bool) {
        if subject == corrections::SCENE {
            self.deep.enabled = value == "1";
            return;
        }
        if value == "0" {
            return;
        }
        let Ok(rule) = serde_json::from_str::<Correction>(value) else {
            return;
        };
        let age = (now - stamp / 1000).max(0);
        let tag = token(rule.facet, &rule.target);
        match rule.signal.as_str() {
            "ignorePlay" => {
                self.deep.ignored.insert(rule.target.clone());
            }
            "later" | "tired" => {
                let span = if rule.signal == "later" { DAY } else { 14 * DAY };
                if age >= span {
                    return;
                }
                self.deep.rest.insert(
                    identity(&rule.target),
                    if span == DAY { 420 } else { 320 * (span - age) / span },
                );
            }
            "sceneMore" | "sceneLess" => {
                if rule.scene == self.scene_slot() {
                    self.deep
                        .contextual
                        .insert(tag, if rule.signal == "sceneMore" { 85 } else { -115 });
                }
            }
            "more" => {
                self.deep.adjustments.insert(tag, 65);
            }
            _ => {
                self.deep.adjustments.insert(tag, -95);
            }
        }
        if detail {
            self.deep
                .feedback
                .push(json!({"key":subject,"version":stamp,"label":rule.description()}));
        }
    }
    pub(super) fn ignored_play(&self, id: &str) -> bool {
        !id.is_empty() && self.deep.ignored.contains(id)
    }
    pub(super) fn break_chain(&mut self) {
        self.deep.last = None;
    }
    #[allow(clippy::too_many_arguments)]
    pub(super) fn observe_deep(
        &mut self,
        e: &PendingPlay,
        data: &Snapshot,
        tags: Keys,
        effective: bool,
        skip: bool,
        active: bool,
        liked_at: i64,
        excluded: bool,
        detail: bool,
        now: i64,
    ) {
        let current = self.scene_slot();
        let age = now - e.at;
        let local = e.at + data.offset * 60;
        let day = local.div_euclid(DAY);
        let k = identity(&data.key);
        let deep = &mut self.deep;
        if detail && age < 60 * DAY {
            // Update both windows for returns crossing a 30-day boundary.
            for window in &mut deep.trends {
                if let Some(r) = window.by_track.get_mut(&k) {
                    if active && effective && e.at > r.at && e.at - r.at <= 7 * DAY {
                        r.replayed = true;
                    }
                }
            }
            if !e.rec_section.is_empty() && valid_rec(&e.rec_section, &e.rec_bucket, &e.rec_batch) {
                let index = usize::from(age >= 30 * DAY);
                deep.trends[index].by_track.entry(k).or_insert(Response {
                    at: e.at,
                    accepted: effective,
                    skipped: skip,
                    replayed: false,
                    fresh: e.rec_bucket == "explore" && (liked_at == 0 || liked_at > e.at),
                    liked: liked_at > e.at && liked_at <= now && liked_at - e.at <= 30 * DAY,
                });
            }
        }
        let prev = deep.last.take();
        if excluded || age >= 90 * DAY || k == 0 {
            return;
        }
        if slot(local) == current {
            if let Some(pair) = skip_pair(&tags) {
                if skip && age < 14 * DAY {
                    deep.misses.entry(pair).or_default().insert(day);
                }
                if effective && active && age < 14 * DAY {
                    deep.accepted.insert(pair);
                }
            }
            if effective && active {
                deep.scene_days.insert(day);
                for i in [0, 2, 6, 8] {
                    if tags[i] != 0 && !self.muted.contains(&tags[i]) {
                        deep.scene_habits
                            .entry(tags[i])
                            .or_insert_with(|| (data.labels[i].clone(), HashSet::new()))
                            .1
                            .insert(day);
                    }
                }
            }
        }
        if !effective {
            return;
        }
        if age < 2 * DAY {
            let cost = if age < 6 * 3600 {
                6
            } else if age < DAY {
                3
            } else {
                1
            };
            for i in [0, 1, 2] {
                if tags[i] != 0 {
                    *deep.recent.entry(tags[i]).or_default() += cost;
                }
            }
            if active {
                *deep.intentional.entry(k).or_default() += 1;
            }
        }
        // Never infer an edge through autoplay, an interruption or a skip.
        if !active || e.title.trim().is_empty() {
            return;
        }
        if detail {
            deep.titles.entry(k).or_insert_with(|| label(&e.title));
        }
        if let Some(p) = prev {
            let gap = e.at - p.at;
            if p.track != k && gap >= p.played.saturating_sub(15).max(1) && gap <= p.played + 12 * 60 && gap <= 2 * 3600
            {
                deep.edges.entry((p.track, k)).or_default().insert(day);
                if p.artist != 0 && tags[0] != 0 && p.artist != tags[0] {
                    deep.artist_edges.entry((p.artist, tags[0])).or_default().insert(day);
                }
            }
        }
        deep.last = Some(Choice {
            track: k,
            artist: tags[0],
            at: e.at,
            played: e.played_ms / 1000,
        });
    }

    pub fn linked(&self, from: u64, to: u64) -> i64 {
        self.deep.edges.get(&(from, to)).map_or(0, |days| {
            if days.len() < 2 {
                0
            } else {
                65 + days.len().min(6) as i64 * 12
            }
        })
    }
    pub fn linked_artist(&self, from: u64, to: u64) -> i64 {
        if self.muted(from) || self.muted(to) {
            return 0;
        }
        self.deep
            .artist_edges
            .get(&(from, to))
            .filter(|days| days.len() >= 2)
            .map_or(0, |days| days.len().min(6) as i64 * 8)
    }
    pub fn feedback_score(&self, keys: &Keys) -> i64 {
        let mut n = 0;
        for i in [0, 2, 6] {
            n += self.deep.adjustments.get(&keys[i]).copied().unwrap_or_default();
            if self.deep.enabled {
                n += self.deep.contextual.get(&keys[i]).copied().unwrap_or_default();
            }
        }
        n.clamp(-180, 120)
    }
    pub fn feedback_reason(&self, keys: &Keys) -> Option<&'static str> {
        if self.feedback_score(keys) <= 0 {
            return None;
        }
        if self.deep.enabled && keys.iter().any(|k| self.deep.contextual.get(k).is_some_and(|&n| n > 0)) {
            Some("你希望这个时段多听这类音乐")
        } else {
            Some("你想多听这类音乐")
        }
    }
    pub fn has_rest(&self) -> bool {
        !self.deep.rest.is_empty()
    }
    pub fn rest(&self, id: u64) -> i64 {
        self.deep.rest.get(&id).copied().unwrap_or_default()
    }
    pub fn fatigue(&self, keys: &Keys, track: u64, level: &str) -> i64 {
        if level == "off" {
            return 0;
        }
        let cost = |i: usize, free: i64| {
            if self.muted(keys[i]) {
                return 0;
            }
            (self.deep.recent.get(&keys[i]).copied().unwrap_or_default() - free * 6).clamp(0, 42)
        };
        let pressure = (cost(0, 2) + cost(1, 2) + cost(2, 5) / 2).min(80);
        let pressure = match level {
            "gentle" => pressure / 2,
            "strong" => pressure * 2,
            _ => pressure,
        };
        if self.intentional_repeat(track) {
            pressure / 3
        } else {
            pressure
        }
    }
    pub fn intentional_repeat(&self, track: u64) -> bool {
        self.deep.intentional.get(&track).is_some_and(|&n| n >= 2)
    }
    pub(super) fn scene_bonus(&self, keys: &Keys) -> i64 {
        let mut n = 0;
        if let Some(pair) = skip_pair(keys) {
            if !self.muted(pair.0)
                && !self.muted(pair.1)
                && !self.deep.accepted.contains(&pair)
                && self.deep.misses.get(&pair).is_some_and(|days| days.len() >= 2)
            {
                n -= 32;
            }
        }
        for k in keys {
            if let Some((_, days)) = self.deep.scene_habits.get(k) {
                if days.len() >= 2 {
                    n += days.len().min(6) as i64 * 4;
                }
            }
        }
        n.min(45)
    }
    pub fn scene_json(&self) -> Value {
        let s = &self.deep;
        let top = s
            .scene_habits
            .values()
            .filter(|(_, days)| days.len() >= 2)
            .max_by(|a, b| (a.1.len(), &a.0).cmp(&(b.1.len(), &b.0)));
        let hint = if !s.enabled {
            "已关闭场景推荐，仍会参考日常口味".into()
        } else if let Some((name, days)) = top {
            format!("近 90 天，有 {} 天在这个时段主动听过「{}」", days.len(), name)
        } else if !s.contextual.is_empty() {
            "已按你对这个时段的反馈调整选曲".into()
        } else {
            "先按日常口味推荐，积累更多收听记录后再按时段调整".into()
        };
        json!({"label":scene_name(self.scene_slot()),"hint":hint,"enabled":s.enabled,"days":s.scene_days.len()})
    }
    pub fn deep_json(&self) -> Value {
        let mut pairs: Vec<_> = self.deep.edges.iter().filter(|(_, days)| days.len() >= 2).collect();
        pairs.sort_unstable_by_key(|(pair, days)| (std::cmp::Reverse(days.len()), **pair));
        let titles = &self.deep.titles;
        let links: Vec<_> = pairs
            .into_iter()
            .take(10)
            .filter_map(|(&(a, b), days)| Some(json!({"from":titles.get(&a)?,"to":titles.get(&b)?,"days":days.len()})))
            .collect();
        let mut edits: Vec<_> = self.deep.feedback.iter().collect();
        edits.sort_by_key(|v| std::cmp::Reverse(v["version"].as_i64()));
        edits.truncate(50);
        json!({"scene":self.scene_json(),"links":links,"feedback":edits,
            "trends":{"current":self.deep.trends[0].render(self.now),"previous":self.deep.trends[1].render(self.now)}})
    }
}
