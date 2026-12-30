//! Queue-sized, session-aware recommendations. Every batch is recomputed from
//! the current catalog, not from a truncated or previously displayed shelf.
use super::super::radio::Session;
use super::*;
use mirror::versions::VersionView;

const BATCH: usize = 6;
const BUCKETS: [&str; 3] = ["familiar", "rediscover", "explore"];

#[derive(Default)]
struct Evidence {
    exposure: Exposure,
    heart: bool,
    similar: bool,
    manual: i64,
    nights: i64,
    active: i64,
}

impl Evidence {
    fn bucket(&self, now: i64) -> usize {
        if self.exposure.last > 0 && self.exposure.last <= now - 60 * DAY && (self.heart || self.active >= 2) {
            1
        } else if self.heart || self.similar || self.exposure.last > 0 {
            0
        } else {
            2
        }
    }
}

// The profile has stable typed keys (artist, album, style, era, language,
// version and classical credits). Aggregate the short window once per request.
#[derive(Default)]
struct Mood(HashMap<u64, i64>);
impl Mood {
    fn add(&mut self, f: Features, weight: i64) {
        for (i, k) in f.traits.into_iter().enumerate() {
            if k != 0 {
                *self.0.entry(k).or_default() += weight * [8, 5, 6, 1, 1, 1, 7, 5, 5, 5][i];
            }
        }
    }
    fn score(&self, f: Features) -> i64 {
        if self.0.is_empty() {
            return 0;
        }
        f.traits
            .iter()
            .filter_map(|k| self.0.get(k))
            .map(|&x| x.clamp(-190, 150))
            .sum::<i64>()
            .clamp(-320, 260)
    }
}

#[derive(Clone, Copy)]
struct Pick<'a> {
    id: i64,
    score: i64,
    bucket: usize,
    work: Option<(&'a mirror::Work, &'a mirror::Perf)>,
}

impl Pick<'_> {
    fn len(&self) -> usize {
        self.work.map_or(1, |(_, p)| p.tracks.len())
    }
    fn ids(&self) -> impl Iterator<Item = i64> + '_ {
        let first = self.work.is_none().then_some(self.id);
        first.into_iter().chain(
            self.work
                .into_iter()
                .flat_map(|(_, p)| p.tracks.iter().map(|(t, _)| t.id)),
        )
    }
}

impl Store {
    #[allow(clippy::too_many_arguments)]
    pub(in crate::sources::store::personal) fn radio_batch(
        &self,
        user: &str,
        body: &Value,
        s: &Session,
        e: &Arc<mirror::Entry>,
        batch: &str,
        now: i64,
        tuning: &Tuning,
    ) -> ApiResult<Vec<Value>> {
        let prefs = self.preferences(user)?;
        let history = self.listening_days(user, now)?;
        let model = learning::Model::load(self, user, now, body, tuning, &prefs, false)?;
        let group = util::st(body, "dnaKey");
        if !group.is_empty() && (s.mode != "smart" || !model.dna.has_group(&group)) {
            return util::fail(400, "音乐组合不可用，请刷新后再试");
        }
        let tuning = model.effective(tuning);
        let versions = self.weighted_versions(e, &prefs, &history, &tuning)?;
        let features = self.features(e)?;
        let feature = |id: i64| features[e.by_id[&id]];
        let key = |id: i64| versions.key(id);
        let resting = resting(&model, e, &features, &versions);
        let mut omit: HashSet<_> = s
            .omit
            .iter()
            .chain(&s.recent)
            .chain(&s.skips)
            .copied()
            .map(key)
            .collect();
        if s.seed < 0 {
            omit.insert(key(s.seed));
        }
        // Profile corrections also apply to implicit signals in this session.
        // An explicit request for a song like the seed remains intentional.
        let filtered = |id| {
            let mut f = feature(id);
            for k in &mut f.traits {
                if model.muted(*k) {
                    *k = 0
                }
            }
            f
        };
        let mut mood = Mood::default();
        let mut add = |id, w| {
            if e.by_id.contains_key(&id) {
                mood.add(filtered(id), w)
            }
        };
        for (i, &id) in s.recent.iter().rev().enumerate().take(6) {
            if !s.skips.contains(&id) {
                add(id, 6 - i as i64);
            }
        }
        for &id in &s.boosts {
            add(id, 13)
        }
        for &id in &s.skips {
            add(id, -15)
        }
        let anchor = if s.seed < 0 {
            s.seed
        } else {
            s.recent.last().copied().unwrap_or_default()
        };
        let seed = util::i(body, "soundSeedId", 0);
        let transition = util::i(body, "transitionId", 0);
        let tail = if e.by_id.contains_key(&transition) {
            transition
        } else if e.by_id.contains_key(&anchor) {
            anchor
        } else {
            seed
        };
        if seed < 0 && e.by_id.contains_key(&seed) {
            omit.insert(key(seed));
        }
        if transition < 0 && e.by_id.contains_key(&transition) {
            omit.insert(key(transition));
        }
        let source = e
            .by_id
            .contains_key(&anchor)
            .then(|| feature(anchor))
            .filter(|_| !s.skips.contains(&anchor) && s.steer != "switch");
        let mut steer = Mood::default();
        if e.by_id.contains_key(&anchor) && matches!(s.steer.as_str(), "more" | "switch") {
            steer.add(
                feature(anchor),
                match s.steer.as_str() {
                    "switch" => -35,
                    "more" => 35,
                    _ => 0,
                },
            );
        }
        let mut evidence = HashMap::<i64, Evidence>::new();
        for (&id, h) in &history {
            if h.skips >= 2 {
                omit.insert(key(id));
            }
            if h.last_effective <= 0 || !e.by_id.contains_key(&id) {
                continue;
            }
            let ev = evidence.entry(key(id)).or_default();
            ev.exposure.last = ev.exposure.last.max(h.last_effective);
            ev.exposure.plays += h.week_exposures;
            ev.exposure.days = ev.exposure.days.max(h.week_days);
            if !prefs.excluded.contains(&id) {
                ev.exposure.affinity = ev.exposure.affinity.max(h.affinity(&tuning));
                ev.active = ev.active.max(h.active_days);
                ev.manual = ev.manual.max(h.manual_days);
                ev.nights = ev.nights.max(h.night_days);
            }
        }
        let mut favorites = Mood::default();
        for &id in prefs.liked.union(&prefs.similar) {
            if !e.by_id.contains_key(&id) || prefs.excluded.contains(&id) {
                continue;
            }
            let ev = evidence.entry(key(id)).or_default();
            ev.heart |= prefs.liked.contains(&id);
            ev.similar |= prefs.similar.contains(&id);
            favorites.add(filtered(id), if prefs.similar.contains(&id) { 8 } else { 3 });
        }
        let empty = Evidence::default();
        let stat = |id| evidence.get(&key(id)).unwrap_or(&empty);
        let weights = [tuning.familiar, tuning.rediscover, tuning.explore];
        let mode = s.mode.as_str();
        let in_group = |id| group.is_empty() || model.dna.matches(&group, id, &feature(id).traits, model.sound.get(id));
        let allowed =
            |id| !omit.contains(&key(id)) && !prefs.excluded.contains(&id) && (mode != "hifi" || feature(id).hifi);
        let salt = rand::random::<i32>();
        let score = |id: i64| -> Option<Pick<'_>> {
            if !allowed(id) {
                return None;
            }
            let ev = stat(id);
            let bucket = ev.bucket(now);
            let f = feature(id);
            let (taste, _) = model.boost(&f.traits);
            let mut points = ev.exposure.affinity.min(90)
                + taste
                + model.sound.score(id)
                + model.dna.score(id, &f.traits, model.sound.get(id))
                + if bucket == 2 {
                    model.dna.discovery(id, &f.traits, model.sound.get(id))
                } else {
                    0
                }
                + if s.steer == "switch" {
                    0
                } else {
                    let positive = s
                        .recent
                        .iter()
                        .rev()
                        .take(8)
                        .filter(|x| !s.skips.contains(x))
                        .map(|&x| model.dna.session(id, x))
                        .sum::<i64>()
                        / 4;
                    let avoid = s
                        .skips
                        .iter()
                        .rev()
                        .take(4)
                        .map(|&x| model.dna.session(id, x))
                        .sum::<i64>();
                    (positive - avoid).clamp(-65, 40)
                }
                + if s.steer == "switch" {
                    0
                } else {
                    model.sound.similarity(seed, id).unwrap_or(0) * 4
                }
                + model.context(&f.traits)
                + favorites.score(f).min(85)
                + i64::from(ev.heart) * 75
                + i64::from(ev.similar) * 28
                + i64::from(model.returned(id)) * 26
                + i64::from(model.hifi && f.hifi) * 12
                + model.feedback_score(&f.traits)
                + source.map_or(0, |a| {
                    model.linked(a.identity, f.identity) + model.linked_artist(a.traits[0], f.traits[0])
                })
                - adaptive_cost(&model, f, ev.exposure.penalty(&tuning.fatigue, now), &tuning.fatigue)
                - resting.get(&key(id)).copied().unwrap_or_default()
                + (jitter(id, salt) % 19) as i64;
            match mode {
                "night" => points += ev.nights.min(8) * 28,
                "hifi" => points += i64::from(mirror::is_hi_res(e.track(id)?)) * 45,
                "favorites" => points += ev.manual.min(8) * 12,
                "nostalgia" => points += ((now - ev.exposure.last) / DAY).clamp(0, 730) / 10,
                _ => {}
            }
            points += match s.steer.as_str() {
                "switch" if s.skips.len() >= 2 => mood.score(f) * 2 + steer.score(f) / 3,
                "switch" | "more" => mood.score(f) / 5 + steer.score(f) * 2,
                "explore" => mood.score(f) + i64::from(bucket == 2) * 300,
                _ => mood.score(f),
            };
            Some(Pick {
                id,
                score: points,
                bucket,
                work: None,
            })
        };
        let accept = |p: &Pick<'_>| match mode {
            "smart" => weights[p.bucket] > 0 && in_group(p.id),
            "favorites" => {
                let ev = stat(p.id);
                ev.heart || ev.active >= 2 || ev.manual >= 2
            }
            "nostalgia" => p.bucket == 1,
            "gems" => p.bucket == 2,
            _ => true,
        };
        let mut pool = Vec::new();
        let index = self.mirror.classical_index(e);
        let recording_choices: HashMap<String, String> =
            serde_json::from_str(&self.get_kv(&format!("classical_preferred_v1:{user}"), "{}")).unwrap_or_default();
        let mut classical = HashSet::with_capacity(index.track_count);
        for work in &index.works {
            let preferred = work.preferred(&recording_choices);
            let best = work
                .perf_list
                .iter()
                .filter_map(|perf| {
                    classical.extend(perf.tracks.iter().map(|(t, _)| t.id));
                    if perf.tracks.is_empty() || perf.tracks.len() > 96 {
                        return None;
                    }
                    let mut best = None;
                    let mut prefer = false;
                    for (t, _) in &perf.tracks {
                        let item = score(t.id)?;
                        if (mode == "smart" && weights[item.bucket] == 0)
                            || (mode == "gems" && item.bucket != 2)
                            || (mode == "nostalgia" && stat(t.id).exposure.last > now - 60 * DAY)
                        {
                            return None;
                        }
                        prefer |= versions.preferred(t.id) == t.id;
                        if accept(&item) && best.is_none_or(|b: Pick| item.score > b.score) {
                            best = Some(item)
                        }
                    }
                    let mut chosen = best?;
                    chosen.work = Some((work, perf));
                    Some((preferred.is_some_and(|p| std::ptr::eq(p, perf)), prefer, chosen))
                })
                .max_by_key(|(preferred, prefer, p)| (*preferred, *prefer, p.score));
            if let Some((_, _, chosen)) = best {
                pool.push(chosen);
            }
        }
        if mode != "classical" {
            for t in &e.tracks {
                if classical.contains(&t.id) || t.classical == 1 {
                    continue;
                }
                if let Some(item) = score(t.id).filter(accept) {
                    if versions.recommend(t.id, |other| {
                        allowed(other) && in_group(other) && !classical.contains(&other)
                    }) == t.id
                    {
                        pool.push(item);
                    }
                }
            }
        }
        let chosen = choose(
            pool,
            &versions,
            feature,
            &weights,
            mode == "smart",
            s.steer.as_str(),
            tail,
            e,
            |from, to| {
                if s.steer == "switch" {
                    0
                } else {
                    model.sound.join(from, to) + model.dna.session(from, to)
                }
            },
        );
        let mut out = Vec::new();
        for pick in chosen {
            let work_group = pick.work.map(|_| util::token_hex(8));
            for id in pick.ids() {
                let t = e.track(id).unwrap();
                let f = feature(id);
                let h = history.get(&id).copied().unwrap_or_default();
                let ev = stat(id);
                let mut track = Value::Object(to_remote_track(t, &e.art_secret));
                if let Some(v) = model.dna.get(id) {
                    track["enhanced"] = v.render();
                }
                if let Some(feature) = model.sound.get(id) {
                    track["sound"] = feature.render();
                }
                track["isLocal"] = json!(true);
                track["classical"] = json!(pick.work.is_some());
                track["recSection"] = json!("radio");
                track["recBucket"] = json!(BUCKETS[ev.bucket(now)]);
                track["recBatch"] = json!(batch);
                track["listenDays"] = json!(h.month);
                track["lastPlayedAt"] = json!(h.last);
                let reason = if let Some((work, perf)) = pick.work {
                    track["radioWork"] = json!(work_group);
                    format!(
                        "{} · 《{}》按曲序播放，共 {} 轨",
                        util::clip(&work.composer, 32),
                        util::clip(&work.title, 58),
                        perf.tracks.len()
                    )
                } else if !group.is_empty() {
                    "来自你选中的音乐 DNA 组合".to_owned()
                } else if s.steer == "more" && steer.score(f) > 0 {
                    format!("延续《{}》的风格", util::clip(&e.track(anchor).unwrap().title, 60))
                } else if s.steer != "switch" && model.sound.similarity(seed, id).is_some_and(|p| p >= 40) {
                    format!("听感接近《{}》", util::clip(&e.track(seed).unwrap().title, 60))
                } else if source.is_some_and(|a| model.linked(a.identity, f.identity) > 0) {
                    format!(
                        "你常在《{}》之后主动选这首歌",
                        util::clip(&e.track(anchor).unwrap().title, 60)
                    )
                } else if let Some(why) = model.feedback_reason(&f.traits) {
                    why.into()
                } else if model.context(&f.traits) >= 20 {
                    format!("你在{}常听的歌手或风格", model.period_label())
                } else if mode == "hifi" {
                    if mirror::is_hi_res(t) {
                        "高解析录音"
                    } else {
                        "无损录音"
                    }
                    .to_string()
                } else if mode == "night" && ev.nights > 0 {
                    format!("有 {} 个夜晚听过这首歌", ev.nights)
                } else if ev.bucket(now) == 1 {
                    format!("已有 {} 天没听这首歌", (now - ev.exposure.last) / DAY)
                } else if versions.preferred(id) == id {
                    "你偏爱的录音版本".into()
                } else if ev.heart {
                    "你点过红心的歌".into()
                } else if ev.manual > 0 {
                    format!("你曾在 {} 天主动点播这首歌", ev.manual)
                } else if mood.score(f) > 0 {
                    "和你这次听的歌有相近的风格".into()
                } else if let Some(why) = model.boost(&f.traits).1 {
                    why.into()
                } else if ev.exposure.last > 0 {
                    if now - ev.exposure.last < DAY {
                        "最近一天听过的歌".to_string()
                    } else {
                        format!("上次听是 {} 天前", (now - ev.exposure.last) / DAY)
                    }
                } else {
                    format!("曲库中还没听过的歌 · {}", util::clip(&t.album, 42))
                        .trim_end_matches(" · ")
                        .to_string()
                };
                track["reason"] = json!(reason);
                prefs.decorate(&mut track);
                versions.decorate(&mut track);
                out.push(track);
            }
        }
        Ok(out)
    }
}

// Use weighted slots only in the mixed station. Never fragment a work to meet
// the nominal batch size. A complete performance is one programming decision.
#[allow(clippy::too_many_arguments)]
fn choose<'a>(
    mut pool: Vec<Pick<'a>>,
    versions: &VersionView,
    feature: impl Fn(i64) -> Features,
    weights: &[i64; 3],
    mixed: bool,
    steer: &str,
    anchor: i64,
    entry: &mirror::Entry,
    join: impl Fn(i64, i64) -> i64,
) -> Vec<Pick<'a>> {
    let mut tail = anchor;
    let mut last = entry.by_id.get(&anchor).map(|_| feature(anchor)).unwrap_or_default();
    let mut debt = [0; 3];
    let mut played = HashSet::new();
    let mut artists = HashMap::<u32, i64>::new();
    let mut out = Vec::new();
    let mut count = 0;
    while count < BATCH && !pool.is_empty() {
        let mut best = [None; 3];
        for (i, p) in pool.iter().enumerate() {
            let k = if mixed { p.bucket } else { 0 };
            let f = feature(p.id);
            let rank = p.score + join(tail, p.ids().next().unwrap_or(p.id))
                - if last.artist != 0 && last.artist == f.artist {
                    155
                } else {
                    0
                }
                - if last.album != 0 && last.album == f.album {
                    225
                } else {
                    0
                }
                - artists.get(&f.artist).copied().unwrap_or_default() * 70;
            if best[k].is_none_or(|(v, _)| rank > v) {
                best[k] = Some((rank, i))
            }
        }
        let mut total = 0;
        for i in 0..3 {
            if best[i].is_some() {
                let weight = if !mixed {
                    1
                } else if steer == "explore" && i == 2 {
                    200
                } else {
                    weights[i]
                };
                debt[i] += weight;
                total += weight;
            }
        }
        let Some(k) = (0..3).filter(|&i| best[i].is_some()).max_by_key(|&i| {
            let (rank, _) = best[i].unwrap();
            if count == 0 && matches!(steer, "more" | "switch") {
                rank
            } else {
                debt[i]
            }
        }) else {
            break;
        };
        debt[k] -= total;
        let p = pool.swap_remove(best[k].unwrap().1);
        count += p.len();
        tail = p.ids().last().unwrap_or(p.id);
        last = feature(tail);
        if last.artist != 0 {
            *artists.entry(last.artist).or_default() += 1;
        }
        played.extend(p.ids().map(|id| versions.key(id)));
        pool.retain(|other| other.ids().all(|id| !played.contains(&versions.key(id))));
        out.push(p);
    }
    out
}
