//! Replay portable per-play evidence in event order. Only evidence and explicit
//! edits cross a link. Aggregates are never merged as counters.
use super::*;
const MODE: &str = "dna:exploration";
const SWITCH: &str = "dna:adaptive";
const GROUP: &str = "dna:group:";
const PLAY: &str = "dna:play:";
const EVIDENCE: &str = "dna:evidence:";
fn group_key(s: &str) -> bool {
    s.len() == 17
        && matches!(s.as_bytes()[0], b'd' | b's' | b'g' | b'a')
        && s[1..].bytes().all(|x| x.is_ascii_digit() || (b'a'..=b'f').contains(&x))
}
pub(super) fn valid(k: &str, v: &str) -> bool {
    match k {
        MODE => matches!(v, "auto" | "manual" | "curious" | "steady"),
        SWITCH => matches!(v, "0" | "1"),
        _ if k.starts_with(PLAY) => dna::valid_feature(&k[PLAY.len()..], v),
        _ if k.starts_with(EVIDENCE) => sound::valid_feature(&k[EVIDENCE.len()..], v),
        _ => k.strip_prefix(GROUP).is_some_and(group_key) && matches!(v, "0" | "more" | "less" | "mute"),
    }
}
pub(super) fn edit(db: &Connection, user: &str, body: &Value) -> ApiResult<()> {
    let (key, value) = match body["edit"].as_str() {
        Some("dnaExploration") => (MODE.to_owned(), util::st(body, "mode")),
        Some("dnaAdaptive") => (
            SWITCH.to_owned(),
            if body["enabled"]
                .as_bool()
                .ok_or_else(|| ApiError::bad("请选择是否启用学习权重"))?
            {
                "1"
            } else {
                "0"
            }
            .to_owned(),
        ),
        Some("undoDna") => {
            let key = util::st(body, "key");
            if !key.strip_prefix(GROUP).is_some_and(group_key) {
                return util::fail(400, "无效组合");
            }
            let stamp = body["version"]
                .as_i64()
                .filter(|&v| v > 0)
                .ok_or_else(|| ApiError::bad("反馈版本无效"))?;
            if db.execute("UPDATE user_learning SET value='0',updated_at=MAX(updated_at+1,?) WHERE username=? AND subject=? AND updated_at=? AND value!='0'",params![util::now_ms(),user,key,stamp])?==0{
                return util::fail(409,"反馈已变化，请刷新后再试")
            }
            return Ok(());
        }
        _ => (format!("{GROUP}{}", util::st(body, "dnaKey")), util::st(body, "signal")),
    };
    if !valid(&key, &value) || (key.starts_with(GROUP) && value == "0") {
        return util::fail(400, "音乐 DNA 设置无效");
    }
    if key.starts_with(GROUP) {
        db.execute("INSERT INTO user_learning VALUES(?,?,?,?) ON CONFLICT(username,subject) DO UPDATE SET value=excluded.value,updated_at=MAX(updated_at+1,excluded.updated_at)",params![user,key,value,util::now_ms()])?;
    } else {
        save(db, user, &key, &value)?;
    }
    Ok(())
}

use std::collections::BTreeMap;
type Traits = [u64; 10];
const AXES: [(&str, &str); 7] = [
    ("artist", "歌手 / 演奏者"),
    ("style", "曲风"),
    ("era", "年代"),
    ("version", "版本"),
    ("tempo", "节奏"),
    ("tone", "音色"),
    ("texture", "质感 / 乐器"),
];
const BASE: [i64; 7] = [22, 19, 8, 6, 15, 17, 13];
type Vector = [u64; 7];
fn axes(tags: &Traits, base: Option<sound::Feature>, extra: Option<dna::Feature>) -> Vector {
    let tempo = base.map_or(0, |b| {
        if b.bpm > 0 {
            1 + u64::from(b.bpm / 20)
        } else {
            20 + u64::from(b.pulse / 25)
        }
    });
    let tone = extra.map_or_else(
        || base.map_or(0, |b| 50 + u64::from(b.brightness / 25)),
        |d| 1 + u64::from(d.warmth / 25) * 5 + u64::from(d.clarity / 34),
    );
    let quality = extra.map_or(0, |d| {
        1 + u64::from(d.instrument) * 100
            + u64::from(d.vocals) * 25
            + u64::from(d.texture / 25) * 5
            + u64::from(d.attack / 34)
    });
    [
        if tags[0] > 0 { tags[0] } else { tags[8] },
        tags[2],
        tags[3],
        tags[5],
        tempo,
        tone,
        quality,
    ]
}
// Compact keys for use in the catalog loop. The serialized form is a typed,
// opaque identifier, never a local track id.
#[derive(Default, Clone, Copy, Eq, PartialEq, Hash, Ord, PartialOrd)]
struct Key(u8, u64);
impl Key {
    fn parse(s: &str) -> Option<Self> {
        if !group_key(s) {
            return None;
        }
        Some(Self(s.as_bytes()[0], u64::from_str_radix(&s[1..], 16).ok()?))
    }
    fn name(self) -> String {
        format!("{}{:016x}", self.0 as char, self.1)
    }
}
fn group(tags: &Traits, s: Option<sound::Feature>, d: Option<dna::Feature>) -> Key {
    if let Some(d) = d {
        let tone = match d.warmth {
            0..=34 => 1,
            65.. => 3,
            _ => 2,
        };
        let texture = match d.instrument {
            1..=3 => d.instrument,
            _ if d.texture >= 55 => 4,
            _ if d.attack >= 50 => 5,
            _ if d.clarity >= 60 => 6,
            _ => 7,
        };
        Key(b'd', tone * 10 + u64::from(texture))
    } else if let Some(b) = s {
        Key(b's', 1 + u64::from(b.energy / 34) * 3 + u64::from(b.brightness / 34))
    } else if tags[2] != 0 {
        Key(b'g', tags[2])
    } else if tags[0] != 0 {
        Key(b'a', tags[0])
    } else {
        Key::default()
    }
}
// Retain the original sound group when a richer analysis arrives. This
// keeps feedback and an already open group station meaningful after upgrade.
fn groups(tags: &Traits, base: Option<sound::Feature>, extra: Option<dna::Feature>) -> [Key; 4] {
    [
        if extra.is_some() {
            group(tags, base, extra)
        } else {
            Key::default()
        },
        if base.is_some() {
            group(tags, base, None)
        } else {
            Key::default()
        },
        Key(b'g', tags[2]),
        Key(b'a', tags[0]),
    ]
}
fn title(k: Key, snap: &Snapshot, d: Option<dna::Feature>) -> String {
    match k.0 {
        b'd' => d.map_or(String::new(), |d| format!("{} · {}", d.tone(), d.quality())),
        b's' => format!(
            "{} · {}",
            ["平缓", "适中", "强劲"][((k.1 - 1) / 3) as usize],
            ["柔和", "均衡", "明亮"][((k.1 - 1) % 3) as usize]
        ),
        b'g' => snap.labels[2].clone(),
        b'a' => snap.labels[0].clone(),
        _ => String::new(),
    }
}
#[derive(Default)]
struct Interest {
    label: String,
    days: HashSet<i64>,
    recent: HashSet<i64>,
}
#[derive(Default)]
struct Trial {
    at: i64,
    matched: [bool; 7],
    present: [bool; 7],
    skip: bool,
    active: bool,
    liked: bool,
    replay: bool,
    discovery: bool,
}
#[derive(Default, Serialize)]
#[serde(rename_all = "camelCase")]
struct Metrics {
    starts: i64,
    quick_skips: i64,
    sessions: i64,
    five_plays: i64,
    discoveries: i64,
    new_likes: i64,
    eligible: i64,
    replays: i64,
}
#[derive(Default)]
pub(in crate::sources::store::personal) struct Dna {
    data: Arc<HashMap<i64, dna::Feature>>,
    events: HashMap<String, dna::Feature>,
    older: HashMap<String, sound::Feature>,
    entry: Option<Arc<mirror::Entry>>,
    weights: [i64; 7],
    samples: [i64; 7],
    mode: String,
    adaptive: bool,
    signals: BTreeMap<Key, (String, i64)>,
    interests: HashMap<Key, Interest>,
    muted_names: HashMap<Key, String>,
    history: [HashMap<u64, (i64, i64, i64)>; 7],
    trials: BTreeMap<(String, bool), Trial>,
    metrics: Metrics,
    last: i64,
    streak: i64,
    five: bool,
    status: &'static str,
    explore_delta: i64,
}
impl Dna {
    pub(super) fn initialize(&mut self, store: &Store) -> ApiResult<()> {
        self.data = store.dna_index()?;
        self.entry = store.mirror_entry();
        self.weights = BASE;
        self.mode = "manual".into();
        self.adaptive = true;
        Ok(())
    }
    pub(super) fn rule(&mut self, k: &str, v: &str, stamp: i64, reset: i64) {
        match k {
            MODE => self.mode = v.to_owned(),
            SWITCH => self.adaptive = v == "1",
            _ if k.starts_with(PLAY) && v.len() <= 256 && sound::valid_hash(&k[PLAY.len()..]) => {
                if let Ok(f) = serde_json::from_str::<dna::Feature>(v) {
                    if f.valid() {
                        self.events.insert(k[PLAY.len()..].into(), f);
                    }
                }
            }
            _ if k.starts_with(EVIDENCE) && v.len() <= 192 && sound::valid_hash(&k[EVIDENCE.len()..]) => {
                if let Ok(f) = serde_json::from_str::<sound::Feature>(v) {
                    if f.valid() {
                        self.older.insert(k[EVIDENCE.len()..].into(), f);
                    }
                }
            }
            _ if stamp > reset && v != "0" => {
                if let Some(id) = k.strip_prefix(GROUP).and_then(Key::parse) {
                    self.signals.insert(id, (v.to_owned(), stamp));
                }
            }
            _ => {}
        }
    }
    #[allow(clippy::too_many_arguments)]
    pub(super) fn observe(
        &mut self,
        id: i64,
        e: &PendingPlay,
        snap: &Snapshot,
        tags: Traits,
        base: Option<sound::Feature>,
        day: i64,
        now: i64,
        active: bool,
        skip: bool,
        liked: i64,
        excluded: bool,
    ) {
        let rec = !e.rec_section.is_empty() && valid_rec(&e.rec_section, &e.rec_bucket, &e.rec_batch);
        let age = now - e.at;
        if age < 30 * DAY {
            if !rec {
                self.streak = 0;
                self.last = 0;
            } else {
                let m = &mut self.metrics;
                if self.last == 0 || e.at - self.last > 1800 {
                    m.sessions += 1;
                    self.streak = 0;
                    self.five = false;
                }
                self.last = e.at + (e.played_ms / 1000).clamp(0, 86400);
                m.starts += 1;
                if skip {
                    self.streak = 0;
                    m.quick_skips += 1
                } else {
                    self.streak += 1;
                    if !self.five && self.streak >= 5 {
                        m.five_plays += 1;
                        self.five = true;
                    }
                }
            }
        }
        if excluded {
            return;
        }
        let hash = if self.events.is_empty() && self.older.is_empty() {
            String::new()
        } else {
            util::sha256_hex(&e.play_id)
        };
        let base = self.older.get(&hash).copied().or(base);
        let extra = self.events.get(&hash).copied().or_else(|| {
            self.data.get(&id).copied().filter(|_| {
                self.entry
                    .as_ref()
                    .and_then(|x| x.track(id))
                    .is_some_and(|t| sonic::same_track(t, &e.title, &e.artist, &e.album, e.duration_ms))
            })
        });
        let keys = groups(&tags, base, extra);
        let mut ignored = false;
        for k in keys {
            if self.signal(k) == "mute" {
                self.muted_names.entry(k).or_insert_with(|| title(k, snap, extra));
                ignored = true;
            }
        }
        if ignored {
            return;
        }
        let v = axes(&tags, base, extra);
        if age < 90 * DAY {
            if let Some(t) = self.trials.get_mut(&(snap.key.clone(), age < 30 * DAY)) {
                t.replay |= active && !skip && e.at > t.at && e.at - t.at <= 7 * DAY;
            } else if rec {
                // Measure affinity *before* the recommendation. A replay may
                // reward that trial, never retroactively change its predictors.
                let matched = std::array::from_fn(|i| self.history[i].contains_key(&v[i]));
                let discovery = e.rec_bucket == "explore" && (liked == 0 || liked > e.at);
                self.trials.insert(
                    (snap.key.clone(), age < 30 * DAY),
                    Trial {
                        at: e.at,
                        matched,
                        present: v.map(|x| x > 0),
                        skip,
                        active,
                        liked: liked > e.at && liked <= now,
                        discovery,
                        ..Default::default()
                    },
                );
            }
        }
        if !active || skip {
            return;
        }
        for (i, &k) in v.iter().enumerate() {
            if k == 0 {
                continue;
            }
            let h = self.history[i].entry(k).or_insert((i64::MIN, 0, 0));
            if h.0 != day {
                h.0 = day;
                h.1 += 1;
                h.2 += i64::from(age < 30 * DAY);
            }
        }
        for k in keys {
            if k.1 == 0 || self.signal(k) == "mute" {
                continue;
            }
            let row = self.interests.entry(k).or_insert_with(|| Interest {
                label: title(k, snap, extra),
                ..Default::default()
            });
            row.days.insert(day);
            if age < 30 * DAY {
                row.recent.insert(day);
            }
        }
    }
    pub(super) fn finish(&mut self, now: i64) {
        let (mut hit, mut miss) = ([(0i64, 0i64); 7], [(0i64, 0i64); 7]);
        let (mut positive, mut negative, mut n) = (0, 0, 0);
        let mut periods = [(0i64, 0i64); 2];
        for t in self.trials.values() {
            let age = now - t.at;
            if age < 30 * DAY {
                if age >= 7 * DAY {
                    self.metrics.eligible += 1;
                    self.metrics.replays += i64::from(t.replay)
                }
                if t.discovery {
                    self.metrics.discoveries += 1;
                    self.metrics.new_likes += i64::from(t.liked);
                    positive += i64::from(t.liked || t.replay);
                    negative += i64::from(t.skip);
                }
            }
            let reward = if t.liked || t.replay {
                4
            } else if t.skip {
                -3
            } else if t.active {
                1
            } else {
                continue;
            };
            let p = &mut periods[usize::from(age < 14 * DAY)];
            p.0 += reward;
            p.1 += 1;
            n += 1;
            for i in 0..7 {
                if !t.present[i] {
                    continue;
                }
                let q = if t.matched[i] { &mut hit[i] } else { &mut miss[i] };
                q.0 += reward;
                q.1 += 1;
                self.samples[i] += 1;
            }
        }
        let discoveries = self.metrics.discoveries;
        if discoveries >= 5 {
            self.explore_delta = if negative * 3 >= discoveries {
                -6
            } else if positive * 4 >= discoveries {
                5
            } else {
                0
            };
        }
        let [(old, a), (recent, b)] = periods;
        let worse = a >= 6 && b >= 6 && recent * a + 2 * a * b < old * b;
        self.status = if !self.adaptive {
            "使用基础权重，保留学习记录"
        } else if n < 8 {
            "正在积累推荐反馈，暂用基础权重"
        } else if worse {
            self.explore_delta = self.explore_delta.min(0);
            "近两周推荐效果回落，暂时恢复基础权重"
        } else {
            let mut lift = [0i64; 7];
            for i in 0..7 {
                let ((yes, y), (no, z)) = (hit[i], miss[i]);
                if y >= 2 && z >= 2 {
                    lift[i] = ((yes * z - no * y) * 3 / (y * z + 2 * (y + z))).clamp(-8, 8);
                }
            }
            // Center the signal on measured axes, including those whose
            // responses were neutral. A consistently positive predictor
            // doesn't require a consistently negative one to change ranks.
            let eligible = self.samples.iter().filter(|&&x| x >= 4).count() as i64;
            let mean = lift.iter().sum::<i64>();
            if eligible >= 2 {
                for (i, value) in lift.iter_mut().enumerate() {
                    if self.samples[i] >= 4 {
                        let centered = *value * eligible - mean;
                        *value = ((centered + centered.signum() * (eligible / 2)) / eligible).clamp(-8, 8);
                    }
                }
            }
            // Pairwise transfers preserve 100% and leave unobserved axes alone.
            for i in 0..7 {
                for j in 0..7 {
                    if lift[i] > 0 && lift[j] < 0 {
                        let step = lift[i].min(-lift[j]).min(self.weights[j] - 3);
                        self.weights[i] += step;
                        self.weights[j] -= step;
                        lift[i] -= step;
                        lift[j] += step;
                    }
                }
            }
            if self.weights == BASE {
                "各项偏好的差异还不明显，沿用基础权重"
            } else {
                "根据近 90 天的快跳、主动收听、红心和复听调整"
            }
        };
        self.events = HashMap::new();
        self.older = HashMap::new();
        self.trials.clear();
    }
    pub fn adjust(&self, mut t: Tuning) -> Tuning {
        let delta = match self.mode.as_str() {
            "curious" => 10,
            "steady" => -10,
            "auto" => self.explore_delta,
            _ => 0,
        };
        if t.explore == 0 || t.explore == 100 || delta == 0 {
            return t;
        }
        let donor = if t.familiar >= t.rediscover {
            &mut t.familiar
        } else {
            &mut t.rediscover
        };
        let step = delta.clamp(1 - t.explore, *donor - 1);
        *donor -= step;
        t.explore += step;
        t
    }
    fn signal(&self, k: Key) -> &str {
        self.signals.get(&k).map_or("", |v| v.0.as_str())
    }
    pub fn has_group(&self, k: &str) -> bool {
        Key::parse(k).is_some_and(|id| self.interests.contains_key(&id))
    }
    pub fn get(&self, id: i64) -> Option<dna::Feature> {
        self.data.get(&id).copied()
    }
    pub fn matches(&self, k: &str, id: i64, tags: &Traits, base: Option<sound::Feature>) -> bool {
        let Some(key) = Key::parse(k) else { return false };
        groups(tags, base, self.get(id)).contains(&key)
    }
    pub fn score(&self, id: i64, tags: &Traits, base: Option<sound::Feature>) -> i64 {
        if self.weights == BASE && self.signals.is_empty() {
            return 0;
        }
        let extra = self.get(id);

        let mut explicit = 0;
        for k in groups(tags, base, extra) {
            explicit += match self.signal(k) {
                "more" => 65,
                "less" => -95,
                "mute" => return -180,
                _ => 0,
            };
        }
        let mut delta = 0;
        for (i, k) in axes(tags, base, extra).into_iter().enumerate() {
            if let Some(&(_, all, recent)) = self.history[i].get(&k) {
                delta += (self.weights[i] - BASE[i]) * (all.min(3) + recent.min(3));
            }
        }
        explicit.clamp(-140, 90) + delta.clamp(-64, 64)
    }
    pub fn discovery(&self, id: i64, tags: &Traits, base: Option<sound::Feature>) -> i64 {
        let unseen = tags[0] != 0 && !self.history[0].contains_key(&tags[0]);
        let k = group(tags, base, self.get(id));
        let days = self.interests.get(&k).map_or(0, |x| x.days.len().min(6) as i64);
        let adjacent = days >= 2 || self.history[1].contains_key(&tags[2]);
        // This is confined to the discovery pool. With a sparse history,
        // wait for an intentional return before trusting an acoustic match.
        let measured = if k.0 == b'd' && days >= 2 { 12 + 3 * days } else { 0 };
        measured
            + match self.mode.as_str() {
                "steady" if adjacent => 25,
                "curious" if unseen && adjacent => 35,
                "auto" if unseen && adjacent => self.explore_delta * 4,
                _ => 0,
            }
    }
    pub fn session(&self, id: i64, from: i64) -> i64 {
        let Some((a, b)) = self.get(id).zip(self.get(from)) else {
            return 0;
        };
        let diff = |x: u8, y: u8| i64::from(x.abs_diff(y));
        let d = (diff(a.warmth, b.warmth)
            + diff(a.attack, b.attack)
            + diff(a.variation, b.variation)
            + diff(a.texture, b.texture))
            / 4;
        (25 - d).max(0)
    }
    pub fn render(&self) -> Value {
        let mut list: Vec<_> = self.interests.iter().collect();
        list.sort_unstable_by_key(|(k, v)| (std::cmp::Reverse(v.days.len()), k.0 != b'd', **k));
        let long: Vec<_> = list
            .iter()
            .take(6)
            .map(|(_, v)| json!({"label":v.label,"days":v.days.len()}))
            .collect();
        let mut choices = list.clone();
        choices.sort_by_key(|(k, _)| match k.0 {
            b'd' => 0,
            b's' => 1,
            b'g' => 2,
            _ => 3,
        });
        let groups: Vec<_> = choices
            .iter()
            .take(8)
            .map(|(k, v)| {
                let reason = format!("共 {} 天主动听过，近 30 天有 {} 天", v.days.len(), v.recent.len());
                json!({"key":k.name(),"label":v.label,"days":v.days.len(),"signal":self.signal(**k),"reason":reason})
            })
            .collect();
        list.sort_unstable_by_key(|(k, v)| (std::cmp::Reverse(v.recent.len()), **k));
        let recent: Vec<_> = list
            .iter()
            .filter(|(_, v)| !v.recent.is_empty())
            .take(6)
            .map(|(_, v)| json!({"label":v.label,"days":v.recent.len()}))
            .collect();
        let mut votes: Vec<_> = self.signals.iter().collect();
        votes.sort_unstable_by_key(|(k, (_, t))| (std::cmp::Reverse(*t), **k));
        let feedback: Vec<_> = votes
            .iter()
            .map(|(k, (s, t))| {
                let label = self
                    .interests
                    .get(k)
                    .map(|x| x.label.as_str())
                    .or_else(|| self.muted_names.get(k).map(String::as_str))
                    .unwrap_or("音乐组合");
                let op = match s.as_str() {
                    "mute" => "忽略",
                    "more" => "多推荐",
                    _ => "少推荐",
                };
                json!({"key":format!("{GROUP}{}",k.name()),"label":format!("{label} · {op}"),"version":t})
            })
            .collect();
        let weights:Vec<_>=AXES.iter().enumerate().map(|(i,(k,label))|{
            json!({"key":k,"label":label,"percent":self.weights[i],"base":BASE[i],"samples":self.samples[i]})
        }).collect();
        json!({"analyzed":self.data.len(),"total":self.entry.as_ref().map_or(0,|e|e.tracks.len()),"exploration":self.mode,"adaptive":self.adaptive,
            "weights":weights,"longTerm":long,"recent":recent,"groups":groups,"feedback":feedback,"metrics":self.metrics,"status":self.status})
    }
}
