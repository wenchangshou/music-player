//! Account-private sound evidence. A play snapshot only has meaning when
//! joined to that account's matching, non-ignored, effective play.
use super::*;
use sound::Feature;

const TRANSITION: &str = "sound:transition";
fn group(s: &str) -> Option<(&'static str, &'static str)> {
    Some(match s {
        "tempo" => ("tempo", "喜欢这种节奏"),
        "fast" => ("tempo", "节奏太快"),
        "tone" => ("tone", "喜欢这种音色"),
        "bass" => ("bass", "喜欢这种低频"),
        "heavy" => ("bass", "低频太重"),
        "dynamics" => ("dynamics", "喜欢这种动态"),
        "flat" => ("dynamics", "太单调"),
        "quiet" => ("quiet", "喜欢这种安静感"),
        "noisy" => ("quiet", "太吵"),
        "overall" => ("overall", "喜欢这种听感"),
        "today" => ("today", "24 小时内少推荐这种听感"),
        _ => return None,
    })
}
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Vote {
    signal: String,
    name: String,
    feature: Feature,
}

pub(super) fn valid(subject: &str, value: &str) -> bool {
    if subject == TRANSITION {
        return matches!(value, "natural" | "steady" | "rise" | "relax");
    }
    if let Some(hash) = subject.strip_prefix("sound:play:") {
        return sound::valid_feature(hash, value);
    }
    let Some((g, key)) = subject.strip_prefix("sound:fb:").and_then(|s| s.split_once(':')) else {
        return false;
    };
    if value.len() > 1024 || !sound::valid_hash(key) || !group(g).is_some_and(|(name, _)| name == g) {
        return false;
    }
    value == "0"
        || serde_json::from_str::<Vote>(value)
            .is_ok_and(|v| v.feature.valid() && clean(&v.name) && group(&v.signal).is_some_and(|(k, _)| k == g))
}

pub(super) fn edit(store: &Store, db: &Connection, user: &str, body: &Value) -> ApiResult<()> {
    match body["edit"].as_str() {
        Some("transition") => {
            let mode = util::st(body, "mode");
            if !valid(TRANSITION, &mode) {
                return util::fail(400, "未知电台过渡方式");
            }
            save(db, user, TRANSITION, &mode)?;
        }
        Some("undoSound") => {
            let key = util::st(body, "key");
            let version = body["version"]
                .as_i64()
                .filter(|&v| v > 0)
                .ok_or_else(|| ApiError::bad("缺少反馈版本"))?;
            if !valid(&key, "0") {
                return util::fail(400, "无效听感反馈");
            }
            if db.execute(
                "UPDATE user_learning SET value='0',updated_at=MAX(updated_at+1,?)
                WHERE username=? AND subject=? AND updated_at=? AND value!='0'",
                params![util::now_ms(), user, key, version],
            )? == 0
            {
                return util::fail(409, "反馈已变化，请刷新后再试");
            }
        }
        Some("sound") => {
            let id = body["id"]
                .as_i64()
                .filter(|&id| id < 0)
                .ok_or_else(|| ApiError::bad("缺少曲目"))?;
            let signal = util::st(body, "signal");
            let (g, _) = group(&signal).ok_or_else(|| ApiError::bad("未知听感反馈"))?;
            let entry = store.mirror_entry().ok_or_else(|| ApiError::bad("曲库未就绪"))?;
            let t = entry.track(id).ok_or_else(|| ApiError::not_found("曲目不存在"))?;
            let missing = || ApiError::new(409, "歌曲还没有听感分析结果");
            let key = sound::recording(t).ok_or_else(missing)?;
            let raw: Option<String> = db
                .query_row("SELECT value FROM sound_features WHERE recording=?", [&key], |r| {
                    r.get(0)
                })
                .optional()?;
            let feature = raw
                .and_then(|s| serde_json::from_str::<Feature>(&s).ok())
                .filter(|v| v.valid())
                .ok_or_else(missing)?;
            let subject = format!("sound:fb:{g}:{key}");
            let name = label(&t.title);
            let value = serde_json::to_string(&Vote {
                signal,
                name: if name.is_empty() { "这首歌".to_owned() } else { name },
                feature,
            })
            .unwrap();
            if !valid(&subject, &value) {
                return util::fail(400, "听感反馈无效");
            }
            // A repeat "today" restarts its 24h TTL. An explicit repeat after
            // reset is a fresh vote even when its payload is unchanged.
            db.execute(
                "INSERT INTO user_learning VALUES(?,?,?,?) ON CONFLICT(username,subject)
                DO UPDATE SET value=excluded.value,updated_at=MAX(updated_at+1,excluded.updated_at)",
                params![user, subject, value, util::now_ms()],
            )?;
        }
        _ => return util::fail(400, "无效操作"),
    }
    Ok(())
}

// Use the same eligibility rules for new playback and late analysis.
// Keep passive and skipped recommendations out of the old positive-only channel.
fn evidence_query(filter: &str) -> String {
    format!("SELECT username,play_id,title,artist,album,duration_ms,
      (intent<>'auto' AND ({EFFECTIVE})) AS positive FROM play_events p
      WHERE {filter} AND play_id<>'' AND intent<>'paused'
      AND (positive OR (rec_section<>'' AND (({EFFECTIVE}) OR (end_reason='skip' AND played_ms<30000))))
      AND NOT EXISTS(SELECT 1 FROM user_learning_pauses u WHERE u.username=p.username AND p.played_at>=u.started_at AND p.played_at<u.until)")
}
pub(in crate::sources::store) fn sound_history(
    db: &Connection,
    t: &mirror::MTrack,
    base: Option<String>,
    enhanced: Option<String>,
) -> rusqlite::Result<()> {
    let mut q = db.prepare(&evidence_query("track_id=?"))?;
    let mut rows = q.query([t.id])?;
    while let Some(r) = rows.next()? {
        remember(db, t, r, base.as_deref(), enhanced.as_deref())?;
    }
    Ok(())
}
// A reused file ID cannot turn an old listening event into a vote
// for the new recording occupying the same path.
pub(super) fn same_track(t: &mirror::MTrack, title: &str, artist: &str, album: &str, duration: i64) -> bool {
    let matches = |s: &str, v: &str| s.trim().eq_ignore_ascii_case(util::clip(v, 180).trim());
    matches(title, &t.title)
        && matches(artist, &t.artist)
        && matches(album, &t.album)
        && (duration == 0 || duration.abs_diff(t.duration.saturating_mul(1000)) <= 1000)
}
fn remember(
    db: &Connection,
    t: &mirror::MTrack,
    r: &rusqlite::Row,
    base: Option<&str>,
    enhanced: Option<&str>,
) -> rusqlite::Result<()> {
    if !same_track(
        t,
        &r.get::<_, String>(2)?,
        &r.get::<_, String>(3)?,
        &r.get::<_, String>(4)?,
        r.get(5)?,
    ) {
        return Ok(());
    }
    let user = r.get::<_, String>(0)?;
    let hash = util::sha256_hex(r.get::<_, String>(1)?);
    let prefix = if r.get::<_, bool>(6)? {
        "sound:play"
    } else {
        "dna:evidence"
    };
    for (key, value) in [(prefix, base), ("dna:play", enhanced)] {
        if let Some(value) = value {
            db.execute("INSERT INTO user_learning(username,subject,value,updated_at) VALUES(?,?,?,?) ON CONFLICT(username,subject) DO NOTHING",params![user,format!("{key}:{hash}"),value,util::now_ms()])?;
        }
    }
    Ok(())
}
pub(in crate::sources::store) fn capture(
    store: &Store,
    db: &Connection,
    user: &str,
    id: i64,
    play_id: &str,
) -> rusqlite::Result<()> {
    if play_id.is_empty() || id >= 0 {
        return Ok(());
    }
    let Some(entry) = store.mirror_entry() else {
        return Ok(());
    };
    let Some(t) = entry.track(id) else { return Ok(()) };
    let Some(key) = sound::recording(t) else { return Ok(()) };
    let mut q = db.prepare(&evidence_query("track_id=? AND username=? AND play_id=?"))?;
    let mut rows = q.query(params![id, user, play_id])?;
    if let Some(r) = rows.next()? {
        let (base,enhanced):(Option<String>,Option<String>)=db.query_row("SELECT (SELECT value FROM sound_features WHERE recording=?1),(SELECT value FROM dna_features WHERE recording=?1)",[key],|r|Ok((r.get(0)?,r.get(1)?)))?;
        remember(db, t, r, base.as_deref(), enhanced.as_deref())?;
    }
    Ok(())
}
#[derive(Default)]
struct Cluster {
    sums: [i64; 7],
    weight: i64,
    beats: i64,
    days: HashSet<i64>,
    periods: [i64; 5],
}
impl Cluster {
    fn add(&mut self, v: Feature, weight: i64, when: (i64, usize)) {
        self.weight += weight;
        if v.bpm > 0 {
            self.beats += weight
        }
        for (s, x) in self
            .sums
            .iter_mut()
            .zip([v.energy, v.brightness, v.bass, v.dynamics, v.pulse, v.shape, v.bpm])
        {
            *s += weight * i64::from(x)
        }
        let (day, p) = when;
        self.days.insert(day);
        self.periods[p] += weight;
    }
    fn center(&self) -> Feature {
        let [energy, brightness, bass, dynamics, pulse, shape, _] = self.sums.map(|x| (x / self.weight.max(1)) as u8);
        Feature {
            v: 1,
            energy,
            brightness,
            bass,
            dynamics,
            pulse,
            shape,
            bpm: (self.sums[6] / self.beats.max(1)) as u8,
        }
    }
}
#[derive(Default)]
pub(in crate::sources::store::personal) struct Taste {
    pub data: Arc<HashMap<i64, Feature>>,
    total: usize,
    mode: String,
    entry: Option<Arc<mirror::Entry>>,
    clusters: Vec<Cluster>,
    centers: Vec<(Feature, i64)>,
    events: HashMap<String, Feature>,
    votes: Vec<(i64, String, Vote)>,
}
impl Taste {
    pub fn initialize(&mut self, store: &Store) -> ApiResult<()> {
        self.data = store.sound_index()?;
        self.entry = store.mirror_entry();
        self.total = self.entry.as_ref().map_or(0, |e| e.tracks.len());
        self.mode = "natural".to_owned();
        Ok(())
    }
    pub fn rule(&mut self, key: String, value: &str, stamp: i64, now: i64, reset: i64) {
        if key == TRANSITION {
            self.mode = value.to_owned();
            return;
        }
        if let Some(hash) = key.strip_prefix("sound:play:") {
            if sound::valid_hash(hash) && value.len() <= 192 {
                if let Ok(v) = serde_json::from_str::<Feature>(value) {
                    if v.valid() {
                        self.events.insert(hash.to_owned(), v);
                    }
                }
            }
            return;
        }
        if stamp <= reset || value == "0" {
            return;
        }
        if let Ok(v) = serde_json::from_str::<Vote>(value) {
            if v.signal != "today" || stamp / 1000 + DAY > now {
                self.votes.push((stamp, key, v));
            }
        }
    }
    pub fn observe(&mut self, id: i64, e: &PendingPlay, points: i64, day: i64, p: usize) {
        if let Some(v) = self.evidence(id, e) {
            self.learn(v, points, (day, p))
        }
    }
    pub(super) fn evidence(&self, id: i64, e: &PendingPlay) -> Option<Feature> {
        let snapshot = if self.events.is_empty() {
            None
        } else {
            self.events.get(&util::sha256_hex(&e.play_id))
        };
        snapshot
            .or_else(|| {
                self.data.get(&id).filter(|_| {
                    self.entry
                        .as_ref()
                        .and_then(|e| e.track(id))
                        .is_some_and(|t| same_track(t, &e.title, &e.artist, &e.album, e.duration_ms))
                })
            })
            .copied()
    }
    fn learn(&mut self, v: Feature, points: i64, when: (i64, usize)) {
        let nearest = self
            .clusters
            .iter()
            .enumerate()
            .map(|(i, c)| (c.center().distance(v), i))
            .min();
        // Keep distinct listening modes, even when the average of two modes
        // would describe a song this listener never chose.
        if let Some((d, i)) = nearest.filter(|(d, _)| *d <= 19 || self.clusters.len() >= 6) {
            if d <= 32 {
                self.clusters[i].add(v, points, when)
            }
        } else {
            let mut c = Cluster::default();
            c.add(v, points, when);
            self.clusters.push(c);
        }
    }
    pub fn finish(&mut self, scene: Option<usize>) {
        self.clusters.sort_by_key(|c| std::cmp::Reverse(c.weight));
        self.centers = self
            .clusters
            .iter()
            .map(|c| {
                let bonus = scene
                    .filter(|&p| c.days.len() >= 2 && c.periods[p] * 2 >= c.weight)
                    .map_or(0, |_| 8);
                (c.center(), (c.weight / 3).min(16) + bonus)
            })
            .collect();
        self.votes.sort_unstable_by(|a, b| (b.0, &b.1).cmp(&(a.0, &a.1)));
    }
    pub fn get(&self, id: i64) -> Option<Feature> {
        self.data.get(&id).copied()
    }
    pub fn summary(&self, detail: bool) -> Value {
        let mut v = json!({"analyzed":self.data.len(),"total":self.total,"transition":self.mode});
        if detail {
            v["profiles"] = Value::Array(
                self.clusters
                    .iter()
                    .map(|c| {
                        let f = c.center();
                        let when = (0..5)
                            .max_by_key(|&p| c.periods[p])
                            .filter(|&p| c.periods[p] * 2 >= c.weight && c.days.len() >= 2)
                            .map_or("日常", |p| PERIODS[p]);
                        let tags = f.tags();
                        json!({"label":format!("{} · {}",when,tags[0]),"tags":tags,"days":c.days.len(),"bpm":f.bpm})
                    })
                    .collect(),
            );
            v["feedback"] = Value::Array(
                self.votes
                    .iter()
                    .map(|(version, key, x)| {
                        json!({"key":key,"version":version,
                "label":format!("《{}》 · {}",x.name,group(&x.signal).unwrap().1)})
                    })
                    .collect(),
            );
        }
        v
    }
    pub fn score(&self, id: i64) -> i64 {
        let Some(v) = self.get(id) else { return 0 };
        let taste = self
            .centers
            .iter()
            .map(|&(c, weight)| (48 - 2 * v.distance(c) + weight).max(0))
            .max()
            .unwrap_or(0);
        let mut explicit = 0;
        let mut rest = 0;
        for (_, _, x) in self.votes.iter().take(96) {
            let a = x.feature;
            let d = |a: u8, b: u8| i64::from(a.abs_diff(b));
            let beat = if v.bpm == 0 || a.bpm == 0 {
                d(v.pulse, a.pulse)
            } else {
                (2 * d(v.bpm, a.bpm) + d(v.pulse, a.pulse)) / 3
            };
            let (distance, sign) = match x.signal.as_str() {
                "tempo" => (beat, 1),
                "tone" => (d(v.brightness, a.brightness), 1),
                "bass" => (d(v.bass, a.bass), 1),
                "quiet" => (d(v.energy, a.energy), 1),
                "dynamics" => (d(v.dynamics, a.dynamics), 1),
                "noisy" => (i64::from(a.energy.saturating_sub(v.energy)), -2),
                "heavy" => (i64::from(a.bass.saturating_sub(v.bass)), -2),
                "fast" if a.bpm > 0 && v.bpm > 0 => (i64::from(a.bpm.saturating_sub(v.bpm)), -2),
                "fast" => (beat, -2),
                "flat" => (i64::from(v.dynamics.saturating_sub(a.dynamics)), -2),
                "today" => {
                    if v.distance(a) <= 17 {
                        rest = 180
                    }
                    continue;
                }
                _ => (v.distance(a), 1),
            };
            explicit += sign * (48 - 2 * distance).max(0)
        }
        taste + explicit.clamp(-125, 80) - rest
    }
    pub fn similarity(&self, from: i64, to: i64) -> Option<i64> {
        self.get(from)
            .zip(self.get(to))
            .map(|(a, b)| 100 - (a.distance(b) * 3).min(100))
    }
    pub fn join(&self, from: i64, to: i64) -> i64 {
        let Some((a, b)) = self.get(from).zip(self.get(to)) else {
            return 0;
        };
        let delta = i64::from(b.energy) - i64::from(a.energy);
        let distance = a.distance(b);
        match self.mode.as_str() {
            "steady" => 85 - 4 * distance - delta.abs(),
            "rise" => 95 - 2 * distance - 4 * (delta - 10).abs(),
            "relax" => 95 - 2 * distance - 4 * (delta + 10).abs(),
            _ => 40 - 2 * distance - (delta.abs() - 15).max(0),
        }
        .max(-110)
    }
}
