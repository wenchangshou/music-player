use super::*;
use std::collections::BTreeMap;

mod deep;

const LIMIT: usize = 10;
pub(in crate::sources::store::personal) type Keys = [u64; 10];
fn token(i: usize, s: &str) -> u64 {
    if s.is_empty() {
        return 0;
    }
    let mut h = DefaultHasher::new();
    i.hash(&mut h);
    s.to_lowercase().hash(&mut h);
    h.finish().max(1)
}
fn tokens(l: &[String; 10]) -> Keys {
    std::array::from_fn(|i| token(i, &l[i]))
}
#[derive(Default)]
struct Window {
    plays: i64,
    days: HashSet<i64>,
    counts: [HashMap<u64, (String, u32)>; 10],
}
impl Window {
    fn add(&mut self, day: i64, labels: &[String; 10], keys: &Keys) {
        self.plays += 1;
        self.days.insert(day);
        for (i, &k) in keys.iter().enumerate() {
            if k != 0 {
                self.counts[i].entry(k).or_insert_with(|| (labels[i].clone(), 0)).1 += 1;
            }
        }
    }
    fn render(&self, muted: &HashSet<u64>) -> Value {
        let mut v = json!({"plays":self.plays,"days":self.days.len()});
        for (i, d) in DIMENSIONS.iter().enumerate() {
            let mut list: Vec<_> = self.counts[i]
                .iter()
                .filter(|(k, _)| !muted.contains(k))
                .map(|(_, x)| x)
                .collect();
            list.sort_unstable_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
            v[*d] = Value::Array(
                list.into_iter()
                    .take(LIMIT)
                    .map(|(name, count)| json!({"name":name,"count":count}))
                    .collect(),
            );
        }
        v
    }
}
#[derive(Default)]
struct Habit {
    // Independently bounded evidence keeps a week of plays from burying
    // established interests and years of history from drowning out new ones.
    scores: [i64; 3],
    time: [i64; 5],
    weekend: i64,
    success: i64,
    returned: bool,
}
#[derive(Default)]
struct Outcome {
    at: i64,
    category: usize,
    excluded: bool,
    id: i64,
    effective: bool,
    skipped: bool,
    replayed: bool,
    liked: bool,
    tags: Keys,
}
#[derive(Clone, Copy, Default)]
struct Totals {
    recommended: i64,
    eligible: i64,
    replayed: i64,
    liked: i64,
    accepted: i64,
    skipped: i64,
}
impl Totals {
    fn add(&mut self, out: &Outcome, now: i64) {
        self.recommended += 1;
        self.liked += i64::from(out.liked);
        self.accepted += i64::from(out.effective);
        self.skipped += i64::from(out.skipped);
        if out.at <= now - 7 * DAY {
            self.eligible += 1;
            self.replayed += i64::from(out.replayed);
        }
    }
    fn quality(self) -> i64 {
        // Shrink sparse observations towards a neutral response. A passive
        // completion has much less effect than coming back of one's own accord.
        (self.accepted * 10 + self.liked * 35 - self.skipped * 35) / (self.recommended + 6)
            + self.replayed * 50 / (self.eligible + 6)
    }
}
#[derive(Default)]
pub(in crate::sources::store::personal) struct Model {
    now: i64,
    deep: deep::Deep,
    pub sound: sonic::Taste,
    pub dna: adaptive::Dna,
    windows: [Window; 3],
    hours: [i64; 5],
    now_period: usize,
    weekend: bool,
    muted: HashSet<u64>,
    muted_rows: Vec<Value>,
    ignored: Vec<(i64, i64)>,
    factors: HashMap<u64, Habit>,
    seen: i64,
    totals: Totals,
    by_bucket: [Totals; 3],
    discoveries: Vec<(i64, i64)>,
    successes: HashSet<i64>,
    pub hifi: bool,
    pub reset_version: i64,
}
fn percentage(a: i64, b: i64) -> i64 {
    if b == 0 {
        0
    } else {
        (a * 100 + b / 2) / b
    }
}
impl Model {
    pub fn keys(t: &mirror::MTrack) -> Keys {
        tokens(&labels(t, "", ""))
    }
    pub fn enrich(keys: &mut Keys, language: &str, performer: &str) {
        if !language.is_empty() {
            keys[4] = token(4, &version_language("", "", language).1)
        }
        if !performer.is_empty() {
            keys[8] = token(8, &label(performer))
        }
    }
    pub fn muted(&self, k: u64) -> bool {
        self.muted.contains(&k)
    }
    pub fn period_label(&self) -> &'static str {
        PERIODS[self.now_period]
    }
    pub fn returned(&self, id: i64) -> bool {
        self.successes.contains(&id)
    }
    pub fn context(&self, keys: &Keys) -> i64 {
        if !self.deep.enabled {
            return 0;
        }
        let mut bonus = 0;
        for &k in keys {
            if k == 0 || self.muted(k) {
                continue;
            }
            if let Some(h) = self.factors.get(&k) {
                let times = h.time[self.now_period];
                if times >= 2 && times * 5 >= h.time.iter().sum::<i64>() * 2 {
                    bonus += times.min(6) * 2
                }
                if self.weekend && h.weekend >= 2 && h.weekend * 2 >= h.time.iter().sum() {
                    bonus += h.weekend.min(6)
                }
            }
        }
        bonus.min(30) + self.scene_bonus(keys)
    }
    pub fn boost(&self, keys: &Keys) -> (i64, Option<&'static str>) {
        let mut best = (0, None);
        let mut total = 0;
        for (i, &k) in keys.iter().enumerate() {
            if k == 0 || self.muted(k) {
                continue;
            }
            let Some(h) = self.factors.get(&k) else { continue };
            let weight = [5, 4, 3, 2, 2, 3, 4, 3, 3, 3][i];
            let points = (h.scores.iter().sum::<i64>() * weight / 10 + (h.success.min(5) * 6)).clamp(-12, 60);
            if points > best.0 {
                best = (
                    points,
                    Some(if h.returned {
                        "你曾主动重听同类推荐"
                    } else if h.success > 0 {
                        "你曾给同类推荐点过红心"
                    } else {
                        [
                            "你常听这位歌手",
                            "你常听这张专辑",
                            "你常听这种风格",
                            "符合你偏爱的发行年代",
                            "符合你偏爱的语言",
                            "你常选这种录音版本",
                            "你常听这位作曲家的作品",
                            "你常听这位指挥的录音",
                            "你常听这位演奏家",
                            "你常听这个乐团",
                        ][i]
                    }),
                );
            }
            total += points;
        }
        (total.clamp(-40, 125), best.1)
    }
    pub fn effective(&self, tuning: &Tuning) -> Tuning {
        self.dna.adjust(self.base_effective(tuning))
    }
    fn base_effective(&self, tuning: &Tuning) -> Tuning {
        let mut next = tuning.clone();
        if !tuning.smart_mix || self.totals.recommended < 12 {
            return next;
        }
        let mut mix = [tuning.familiar, tuning.rediscover, tuning.explore];
        let active: Vec<_> = (0..3)
            .filter(|&i| mix[i] > 0 && self.by_bucket[i].recommended >= 3)
            .collect();
        if active.len() < 2 {
            return next;
        }
        let quality = |i: &usize| self.by_bucket[*i].quality();
        let high = *active.iter().max_by_key(|i| quality(i)).unwrap();
        let low = *active.iter().min_by_key(|i| quality(i)).unwrap();
        let delta = ((quality(&high) - quality(&low)) / 3).clamp(0, 10).min(mix[low] - 1);
        mix[low] -= delta;
        mix[high] += delta;
        [next.familiar, next.rediscover, next.explore] = mix;
        next
    }
    pub fn mix_json(&self, t: &Tuning) -> Value {
        let adjusted = self.effective(t);
        json!({"familiar":adjusted.familiar,"rediscover":adjusted.rediscover,"explore":adjusted.explore,"adaptive":adjusted!=*t})
    }
    fn ignore(&self, at: i64) -> bool {
        self.ignored.iter().any(|&(a, b)| at >= a && at <= b)
    }
    pub(super) fn render(&self, store: &Store, prefs: &Preferences) -> Value {
        let items: Vec<_> = self
            .discoveries
            .iter()
            .filter_map(|(_, id)| {
                if prefs.excluded.contains(id) {
                    return None;
                }
                let mut t = store.get_remote_track(*id)?;
                prefs.decorate(&mut t);
                t["reason"] = json!(if self.returned(*id) {
                    "推荐后你又主动听过"
                } else {
                    "你喜欢的推荐歌曲"
                });
                Some(t)
            })
            .take(12)
            .collect();
        let hours: Vec<_> = self
            .hours
            .iter()
            .enumerate()
            .map(|(i, n)| json!({"name":PERIODS[i],"count":n}))
            .collect();
        let t = &self.totals;
        json!({"windows":{"week":self.windows[0].render(&self.muted),"quarter":self.windows[1].render(&self.muted),"lifetime":self.windows[2].render(&self.muted)},
           "hours":hours,"muted":self.muted_rows,"period":self.period_label(),"discoveries":items,
           "stats":{"seen":self.seen,"recommended":t.recommended,"eligible":t.eligible,"replayed":t.replayed,"liked":t.liked,
             "replayRate":percentage(t.replayed,t.eligible),"likeRate":percentage(t.liked,t.recommended)}})
    }
    fn rules(&mut self, db: &Connection, user: &str, now: i64, detail: bool) -> rusqlite::Result<()> {
        // clear: sorts before mute: and seen:. A reset must also cover an
        // older correction arriving from a peer that was offline during reset.
        // A linked peer may have received a pause after it reported
        // visible cards. Apply the account's pause interval on either host.
        if detail {
            let mut pauses = db.prepare(
                "SELECT started_at,until-1 FROM user_learning_pauses
                WHERE username=? AND until>started_at AND until>=?",
            )?;
            let intervals = pauses.query_map(params![user, now - 90 * DAY], |r| {
                Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?))
            })?;
            self.ignored.extend(intervals.collect::<rusqlite::Result<Vec<_>>>()?);
        }
        let mut reset = 0_i64;
        let mut stmt = db.prepare(
            "SELECT subject,value,updated_at FROM user_learning WHERE username=? AND (subject<? OR (subject>='sound:' AND subject<'sound;')) ORDER BY subject",
        )?;
        // Home ranking never uses impressions as negative votes. Skip
        // reading those rows entirely unless rendering profile statistics.
        let mut rows = stmt.query([user, if detail { "t" } else { "s" }])?;
        while let Some(row) = rows.next()? {
            let subject = row.get::<_, String>(0)?;
            let val = row.get::<_, String>(1)?;
            if !subject.starts_with("sound:play:")
                && !subject.starts_with("dna:play:")
                && !subject.starts_with("dna:evidence:")
                && !valid_edit(&subject, &val)
            {
                continue;
            }
            if let Some(to) = subject.strip_prefix("clear:") {
                self.reset_version = self.reset_version.max(row.get(2)?);
                self.ignored.push((val.parse().unwrap(), to.parse().unwrap()));
                if val == "0" {
                    reset = reset.max(row.get(2)?);
                }
            } else if subject.starts_with("dna:") {
                self.dna.rule(&subject, &val, row.get(2)?, reset);
            } else if subject.starts_with("sound:") {
                self.sound.rule(subject, &val, row.get(2)?, now, reset);
            } else if subject.starts_with("deep:") {
                let stamp = row.get::<_, i64>(2)?;
                if subject == corrections::SCENE || stamp > reset {
                    self.apply_correction(subject, &val, stamp, now, detail);
                }
            } else if let Some(s) = subject.strip_prefix("mute:") {
                if val == "1" && row.get::<_, i64>(2)? > reset {
                    let (dim, name) = s.split_once(':').unwrap();
                    let i = DIMENSIONS.iter().position(|&d| d == dim).unwrap();
                    self.muted.insert(token(i, name));
                    self.muted_rows.push(json!({"dimension":dim,"name":name}));
                }
            } else if subject.starts_with("seen:") {
                let at = val.parse::<i64>().unwrap();
                if at >= now - 90 * DAY && at <= now && !self.ignore(at) {
                    self.seen += 1
                }
            }
        }
        Ok(())
    }
    pub fn load(
        store: &Store,
        user: &str,
        now: i64,
        body: &Value,
        tuning: &Tuning,
        prefs: &Preferences,
        detail: bool,
    ) -> ApiResult<Self> {
        let user = user.trim().to_lowercase();
        let client_now = now + offset(body, now) * 60;
        let mut m = Model {
            now,
            now_period: period(client_now),
            weekend: weekend(client_now),
            hifi: body["hiFi"] == true,
            ..Default::default()
        };
        m.deep.enabled = true;
        m.sound.initialize(store)?;
        m.dna.initialize(store)?;
        let db = store.read_db();
        m.rules(&db, &user, now, detail)?;
        let mut pending = super::super::super::cross_sync::pending_learning(&db, &user)?;
        // pending_learning already removes play IDs present in the database.
        let mut outcomes = BTreeMap::<String, Outcome>::new();
        let mut voted = HashSet::new();
        let mut stmt=db.prepare("SELECT track_id,play_id,played_at,played_ms,duration_ms,
            CASE WHEN EXISTS(SELECT 1 FROM user_learning_pauses u WHERE u.username=p.username AND p.played_at>=u.started_at AND p.played_at<u.until)
                THEN 'paused' ELSE intent END,
            ended,end_reason,rec_section,rec_bucket,rec_batch,learn_meta,title,artist,album
           FROM play_events p WHERE username=? AND track_id<0 AND (play_id<>'' OR device<>'')
            AND (played_ms>=3000 OR end_reason='skip')
            ORDER BY played_at,play_id,id")?;
        let mut rows = stmt.query([&user])?;
        pending.sort_by(|a, b| (a.at, &a.play_id).cmp(&(b.at, &b.play_id)));
        let mut pending = pending.into_iter().peekable();
        while let Some(row) = rows.next()? {
            let e = PendingPlay {
                peer_liked_at: 0,
                peer_excluded: false,
                play_id: row.get(1)?,
                at: row.get(2)?,
                played_ms: row.get(3)?,
                duration_ms: row.get(4)?,
                intent: row.get(5)?,
                ended: row.get(6)?,
                end_reason: row.get(7)?,
                rec_section: row.get(8)?,
                rec_bucket: row.get(9)?,
                rec_batch: row.get(10)?,
                meta: row.get(11)?,
                title: row.get(12)?,
                artist: row.get(13)?,
                album: row.get(14)?,
            };
            while pending.peek().is_some_and(|p| (p.at, &p.play_id) < (e.at, &e.play_id)) {
                let p = pending.next().unwrap();
                m.observe(0, p, now, detail, tuning, prefs, &mut voted, &mut outcomes);
            }
            m.observe(row.get(0)?, e, now, detail, tuning, prefs, &mut voted, &mut outcomes);
        }
        for p in pending {
            m.observe(0, p, now, detail, tuning, prefs, &mut voted, &mut outcomes);
        }
        for (_, out) in outcomes {
            m.totals.add(&out, now);
            m.by_bucket[out.category].add(&out, now);
            if (out.replayed || out.liked) && !out.excluded {
                if out.id < 0 {
                    m.discoveries.push((out.at, out.id));
                    if out.replayed {
                        m.successes.insert(out.id);
                    }
                }
                for k in out.tags {
                    if k != 0 {
                        let habit = m.factors.entry(k).or_default();
                        habit.success += 1;
                        habit.returned |= out.replayed;
                    }
                }
            }
        }
        m.discoveries.sort_unstable_by(|a, b| b.cmp(a));
        m.dna.finish(now);
        m.sound.finish(m.deep.enabled.then_some(m.now_period));
        Ok(m)
    }

    #[allow(clippy::too_many_arguments)]
    fn observe(
        &mut self,
        id: i64,
        e: PendingPlay,
        now: i64,
        detail: bool,
        tuning: &Tuning,
        prefs: &Preferences,
        voted: &mut HashSet<(String, i64)>,
        outcomes: &mut BTreeMap<String, Outcome>,
    ) {
        if e.intent == "paused" || self.ignore(e.at) || e.at > now || e.at <= 0 || self.ignored_play(&e.play_id) {
            self.break_chain();
            return;
        }
        let effective = e.played_ms >= threshold(e.duration_ms);
        let skip = e.end_reason == "skip" && !effective && e.played_ms < 30_000;
        if !effective && !skip {
            self.break_chain();
            return;
        }
        let data = serde_json::from_str::<Snapshot>(&e.meta).unwrap_or_else(|_| {
            let mut data = Snapshot {
                key: key(&e.title, &e.artist, &e.album),
                ..Default::default()
            };
            data.labels[0] = label(&e.artist);
            data.labels[1] = label(&e.album);
            data
        });
        let d = e.at + data.offset * 60;
        let day = d.div_euclid(DAY);
        let tags = tokens(&data.labels);
        let age = now - e.at;
        let active = matches!(e.intent.as_str(), "search" | "manual" | "replay");
        let liked_at = e.peer_liked_at.max(prefs.liked_at.get(&id).copied().unwrap_or(0));
        // Existing hearts remain strong preferences. Only a new heart after
        // the recommendation is evidence that the recommendation worked.
        let likes = liked_at > e.at && liked_at <= now;
        let excluded = e.peer_excluded || prefs.excluded.contains(&id);
        let clean_tags = tags.map(|k| if self.muted(k) { 0 } else { k });
        self.dna.observe(
            id,
            &e,
            &data,
            clean_tags,
            self.sound.evidence(id, &e),
            day,
            now,
            active,
            skip,
            liked_at,
            excluded,
        );
        self.observe_deep(
            &e, &data, tags, effective, skip, active, liked_at, excluded, detail, now,
        );
        if age <= 90 * DAY {
            let first = outcomes.get_mut(&data.key);
            if let Some(out) = first {
                if effective && active && e.at > out.at && e.at - out.at <= 7 * DAY {
                    out.replayed = true;
                }
                out.liked |= liked_at > out.at && liked_at <= now;
            } else if !e.rec_section.is_empty() && valid_rec(&e.rec_section, &e.rec_bucket, &e.rec_batch) {
                let category = BUCKETS.iter().position(|&b| b == e.rec_bucket).unwrap();
                outcomes.insert(
                    data.key.clone(),
                    Outcome {
                        at: e.at,
                        id,
                        category,
                        excluded,
                        effective,
                        skipped: skip,
                        liked: likes,
                        tags,
                        ..Default::default()
                    },
                );
            }
        }
        if effective && detail {
            self.hours[period(d)] += 1;
            for (window, days) in self.windows.iter_mut().zip([7, 90, i64::MAX / DAY]) {
                if age < days * DAY {
                    window.add(day, &data.labels, &tags);
                }
            }
        }
        if excluded || skip {
            return;
        }
        // Passive queue play alone never teaches a style. A manual return
        // after a recommendation is stronger than any number of autoplay loops.
        if e.intent == "auto" || !voted.insert((data.key, day)) {
            return;
        }
        let (weights, caps) = match tuning.taste.as_str() {
            "recent" => ([12, 5, 1], [45, 30, 15]),
            "longTerm" => ([5, 6, 5], [15, 25, 50]),
            _ => ([9, 5, 2], [30, 30, 30]),
        };
        let window = if age < 7 * DAY {
            0
        } else if age < 30 * DAY {
            1
        } else {
            2
        };
        let points = weights[window]
            + i64::from(e.ended && e.duration_ms > 0 && e.played_ms * 10 >= e.duration_ms * 8) * 2
            + i64::from(matches!(e.intent.as_str(), "search" | "replay")) * 3;
        self.sound
            .observe(id, &e, points + if liked_at > 0 { 4 } else { 0 }, day, period(d));
        for k in tags {
            if k == 0 {
                continue;
            }
            let h = self.factors.entry(k).or_default();
            h.scores[window] = (h.scores[window] + points).min(caps[window]);
            if active && age < 90 * DAY {
                h.time[period(d)] += 1;
                if weekend(d) {
                    h.weekend += 1
                }
            }
        }
    }
}
