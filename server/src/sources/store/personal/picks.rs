//! Ranking is deterministic per local date, shared by all clients. Only the
//! read-only catalog index is shared across accounts. A listener's scores are
//! derived from that account's data on each changed revision.
use super::*;
use std::cmp::Reverse;
use std::collections::{BTreeMap, BinaryHeap};
use std::sync::Weak;

mod radio;

#[derive(Default, Clone, Copy)]
struct Features {
    artist: u32,
    album: u32,
    genre: u32,
    composer: u32,
    hifi: bool,
    traits: [u64; 10],
    identity: u64,
    added: i64,
}
pub(in crate::sources::store) struct Catalog {
    entry: Weak<mirror::Entry>,
    features: Arc<Vec<Features>>,
}

fn token<K: Eq + std::hash::Hash>(index: &mut HashMap<K, u32>, key: K) -> u32 {
    let next = index.len() as u32 + 1;
    *index.entry(key).or_insert(next)
}

impl Store {
    // The mirror is immutable. A rescan creates a new Arc and invalidates this
    // compact index, avoiding repeated per-track string comparisons on playback.
    fn features(&self, entry: &Arc<mirror::Entry>) -> ApiResult<Arc<Vec<Features>>> {
        let mut cache = self.personal_features.lock();
        if let Some(current) = cache.as_ref() {
            if current.entry.ptr_eq(&Arc::downgrade(entry)) {
                return Ok(current.features.clone());
            }
        }
        let mut features = Vec::with_capacity(entry.tracks.len());
        let mut albums = HashMap::new();
        let mut names = HashMap::new();
        let mut name = |v: String| if v.is_empty() { 0 } else { token(&mut names, v) };
        for t in &entry.tracks {
            features.push(Features {
                artist: name(feedback::artist(t)),
                album: feedback::album(t).map(|k| token(&mut albums, k)).unwrap_or_default(),
                genre: name(mirror::heur::canonical_genre(&t.genre).to_lowercase()),
                composer: name(t.composer.trim().to_lowercase()),
                traits: learning::Model::keys(t),
                identity: learning::Model::identity(t),
                hifi: t.lossless || mirror::is_hi_res(t),
                added: 0,
            });
        }
        let db = self.read_db();
        // The mirror has no explicit language or soloist column. Read those
        // optional tags once per catalog revision, never once per playback.
        {
            let mut tags = db.prepare(
                r#"SELECT id,coalesce(json_extract(meta_json,'$.language'),json_extract(meta_json,'$.lang'),''),
                coalesce(json_extract(meta_json,'$.performer'),json_extract(meta_json,'$.soloist'),'')
                FROM source_tracks WHERE (instr(meta_json,'"language"') OR instr(meta_json,'"lang"') OR
                    instr(meta_json,'"performer"') OR instr(meta_json,'"soloist"')) AND json_valid(meta_json)"#,
            )?;
            let mut rows = tags.query([])?;
            while let Some(row) = rows.next()? {
                if let Some(&index) = entry.by_id.get(&row.get::<_, i64>(0)?) {
                    learning::Model::enrich(
                        &mut features[index].traits,
                        row.get_ref(1)?.as_str().unwrap_or_default(),
                        row.get_ref(2)?.as_str().unwrap_or_default(),
                    );
                }
            }
        }
        let mut q = db.prepare("SELECT track_id,added_at FROM track_arrivals")?;
        let mut rows = q.query([])?;
        while let Some(row) = rows.next()? {
            if let Some(&index) = entry.by_id.get(&row.get::<_, i64>(0)?) {
                features[index].added = row.get(1)?;
            }
        }
        let features = Arc::new(features);
        *cache = Some(Catalog {
            entry: Arc::downgrade(entry),
            features: features.clone(),
        });
        Ok(features)
    }
}

#[derive(Default)]
struct Taste {
    artists: HashMap<u32, i64>,
    albums: HashMap<u32, i64>,
    genres: HashMap<u32, i64>,
    composers: HashMap<u32, i64>,
}
impl Taste {
    fn add(&mut self, f: Features, weight: i64) {
        for (idx, k) in [
            (&mut self.artists, f.artist),
            (&mut self.albums, f.album),
            (&mut self.genres, f.genre),
            (&mut self.composers, f.composer),
        ] {
            if k != 0 {
                *idx.entry(k).or_default() += weight;
            }
        }
    }
    fn affinity(&self, f: Features) -> (i64, &'static str) {
        let artist = self.artists.get(&f.artist).copied().unwrap_or_default().min(60);
        let album = self.albums.get(&f.album).copied().unwrap_or_default().min(60);
        let genre = self.genres.get(&f.genre).copied().unwrap_or_default().min(50);
        let composer = self.composers.get(&f.composer).copied().unwrap_or_default().min(50);
        let reason = if album > 0 {
            "来自你喜欢的专辑"
        } else if artist > 0 {
            "你熟悉的歌手，没听过的歌"
        } else if composer > 0 {
            "你常听的作曲家"
        } else if genre > 0 {
            "与你的听歌风格相近"
        } else {
            "曲库中还没听过的歌"
        };
        (artist * 4 + album * 5 + composer * 3 + genre, reason)
    }
}

// Map the durable recording keys to this host's preferred editions once per
// request. Values remain account-local; never cache them with the catalog.
fn resting(
    model: &learning::Model,
    e: &mirror::Entry,
    features: &[Features],
    versions: &mirror::versions::VersionView,
) -> HashMap<i64, i64> {
    let mut rest = HashMap::new();
    if model.has_rest() {
        for (t, f) in e.tracks.iter().zip(features) {
            let n = model.rest(f.identity);
            if n > 0 {
                let old = rest.entry(versions.key(t.id)).or_insert(0i64);
                *old = (*old).max(n);
            }
        }
    }
    rest
}
fn adaptive_cost(model: &learning::Model, f: Features, repeat: i64, level: &str) -> i64 {
    let repeat = if model.intentional_repeat(f.identity) {
        repeat / 3
    } else {
        repeat
    };
    repeat + model.fatigue(&f.traits, f.identity, level)
}

// Stable tie-breaker, independent of insertion order, including when multiple
// devices ask for the same list at the same time.
fn jitter(id: i64, day: i32) -> u64 {
    let mut v = (id as u64).wrapping_mul(0x9e3779b97f4a7c15) ^ (day as u64);
    v = (v ^ (v >> 30)).wrapping_mul(0xbf58476d1ce4e5b9);
    v = (v ^ (v >> 27)).wrapping_mul(0x94d049bb133111eb);
    v ^ (v >> 31)
}

// Bounded candidate pools keep discovery cheap even for a very large library.
#[derive(Default)]
struct Pool(BinaryHeap<Reverse<(i64, u64, i64)>>);
impl Pool {
    fn push(&mut self, id: i64, score: i64, day: i32) {
        let item = (score, jitter(id, day), id);
        if self.0.len() < 150 {
            self.0.push(Reverse(item));
        } else if let Some(mut lowest) = self.0.peek_mut() {
            if item > lowest.0 {
                *lowest = Reverse(item);
            }
        }
    }
    fn finish(self, feature: &impl Fn(i64) -> Features, versions: &mirror::versions::VersionView) -> Vec<i64> {
        let mut ids = Vec::new();
        let mut rest = Vec::new();
        let mut counts = HashMap::<u32, usize>::new();
        // Apply the preview limit after deduplication so repeat releases
        // do not crowd distinct recordings out of a shelf.
        let mut recordings = HashSet::new();
        for Reverse((_, _, id)) in self.0.into_sorted_vec() {
            if !recordings.insert(versions.key(id)) {
                continue;
            }
            let artist = feature(id).artist;
            let count = counts.entry(artist).or_default();
            if artist == 0 || *count < 3 {
                ids.push(id);
                *count += 1;
            } else {
                rest.push(id);
            }
        }
        ids.extend(rest);
        ids.truncate(PREVIEW);
        spread(&mut ids, feature);
        ids
    }
}

fn spread(ids: &mut [i64], feature: &impl Fn(i64) -> Features) {
    for i in 1..ids.len() {
        let previous = feature(ids[i - 1]).artist;
        if previous != 0 && feature(ids[i]).artist == previous {
            if let Some(j) = (i + 1..ids.len()).find(|&j| feature(ids[j]).artist != previous) {
                ids.swap(i, j);
            }
        }
    }
}

// This is a penalty on the recording, not the file. A recent loop of the
// deluxe edition should not promote the same recording on a compilation.
#[derive(Default)]
struct Exposure {
    affinity: i64,
    last: i64,
    plays: i64,
    days: i64,
}

impl Exposure {
    fn penalty(&self, level: &str, now: i64) -> i64 {
        if level == "off" || self.plays == 0 {
            return 0;
        }
        let hours = (now - self.last).max(0) / 3600;
        let repeat_cost = (self.plays - 2).clamp(0, 12) * 7 + (self.days - 2).max(0) * 4;
        let base = repeat_cost * (168 - hours).max(0) / 168 + (24 - hours).max(0) / 2;
        match level {
            "gentle" => base / 2,
            "strong" => base * 2,
            _ => base,
        }
    }
}

// Smooth weighted round robin keeps short listening sessions close to the
// desired ratio as well. Empty buckets give their slots to enabled buckets.
fn blend(tuning: &Tuning, familiar: &[i64], old: &[i64], discoveries: &[i64], limit: usize) -> Vec<i64> {
    let weights = [tuning.familiar, tuning.rediscover, tuning.explore];
    let buckets = [familiar, old, discoveries];
    let mut positions = [0; 3];
    let mut debt = [0i64; 3];
    let mut ids = Vec::with_capacity(limit);
    while ids.len() < limit {
        let mut chosen: Option<usize> = None;
        let mut sum = 0;
        for i in 0..3 {
            if positions[i] == buckets[i].len() || weights[i] == 0 {
                continue;
            }
            debt[i] += weights[i];
            sum += weights[i];
            if chosen.is_none_or(|c| debt[i] > debt[c]) {
                chosen = Some(i);
            }
        }
        let Some(i) = chosen else { break };
        ids.push(buckets[i][positions[i]]);
        positions[i] += 1;
        debt[i] -= sum;
    }
    ids
}

const SHELVES: [&str; 26] = [
    "potential",
    "missed",
    "years",
    "newVoices",
    "secondChance",
    "soundGems",
    "now",
    "rising",
    "forYou",
    "fromTrack",
    "mix",
    "familiar",
    "explore",
    "frequent",
    "favorites",
    "rediscover",
    "memories",
    "recent",
    "daily",
    "repeat",
    "gems",
    "newPicks",
    "night",
    "hifi",
    "oldAlbums",
    "excluded",
];

pub(super) struct Picks {
    pub shelves: BTreeMap<&'static str, Vec<i64>>,
    reasons: HashMap<i64, &'static str>,
    scene: HashMap<i64, String>,
    seed: String,
    linked: HashSet<i64>,
    close: HashSet<i64>,
    pub known: HashSet<i64>,
    pub old: HashSet<i64>,
    memories: HashMap<i64, &'static str>,
}

impl Picks {
    pub fn reason(&self, name: &str, id: i64, h: Listening, prefs: &Preferences, now: i64) -> String {
        match name {
            "now" if self.scene.contains_key(&id) => return self.scene[&id].clone(),
            "potential" => return "还没常听，与你偏爱的歌手、风格或听感相近".into(),
            "missed" => return "在曲库里待了一段时间，还没认真听过".into(),
            "years" => return "曾在不同日子主动听过，已有半年没听了".into(),
            "newVoices" => return "熟悉的听感，换一位不常听的歌手".into(),
            "secondChance" => return "曾主动听过一天，隔一段时间再听听".into(),
            "dnaGroup" => return "来自你选中的音乐 DNA 组合".into(),
            "soundGems" => return "你很少听到，节奏或音色贴近你的听感偏好".into(),
            "fromTrack" if self.close.contains(&id) => return format!("节奏、音色或能量接近《{}》", self.seed),
            "fromTrack" if self.linked.contains(&id) => {
                return format!("你在不同日子听过《{}》后，又主动选了这首", self.seed)
            }
            "fromTrack" => return format!("和《{}》有相近的歌手、曲风或录音特征", self.seed),
            "rising" => return "近期你开始频繁主动播放".into(),
            "frequent" => return format!("近 30 天听了 {} 天", h.month),
            "favorites" => return "你点过红心".into(),
            "rediscover" => return format!("{} 天没听了", (now - h.last_effective) / DAY),
            "memories" => return self.memories.get(&id).copied().unwrap_or("曾经常听的歌曲").into(),
            "repeat" => return format!("近 7 天听了 {} 次", h.week_plays),
            "night" => return format!("有 {} 个夜晚听过", h.night_days),
            "hifi" => return "你偏好的无损或高解析录音".into(),
            "newPicks" => return "近 30 天入库，符合你的偏好".into(),
            "oldAlbums" => return "这张专辑至少 60 天没听了".into(),
            "excluded" | "recent" => {
                let mut tags = Vec::<String>::new();
                if prefs.archive.contains(&id) {
                    tags.push("仅收录".into());
                }
                if prefs.disliked.contains(&id) {
                    tags.push("不喜欢".into());
                }
                if prefs.muted.contains(&id) {
                    tags.push("已屏蔽歌手".into());
                }
                if let Some(until) = prefs.snoozed.get(&id) {
                    tags.push(format!("暂停推荐，剩余 {} 天", (until - now + DAY - 1) / DAY));
                }
                if !tags.is_empty() {
                    return tags.join(" · ");
                }
                if now - h.last < DAY {
                    return "最近播放".into();
                }
                return format!("{} 天前播放", (now - h.last) / DAY);
            }
            _ => {}
        }
        if let Some(why) = self.reasons.get(&id) {
            return (*why).into();
        }
        if h.last_effective > 0 && h.last_effective <= now - 60 * DAY {
            return format!("{} 天没听了", (now - h.last_effective) / DAY);
        }
        if h.manual_days >= 2 {
            return format!("有 {} 天主动点播", h.manual_days);
        }
        if prefs.liked.contains(&id) {
            return "你点过红心".into();
        }
        if h.month >= 2 {
            return format!("近 30 天听了 {} 天", h.month);
        }
        if h.completions > 0 {
            return "曾经完整听过".into();
        }
        if prefs.similar.contains(&id) {
            return "你想多听这类歌".into();
        }
        "最近听过".into()
    }
}

impl Store {
    pub(super) fn personal_picks(
        &self,
        entry: Option<&Arc<mirror::Entry>>,
        prefs: &Preferences,
        history: &HashMap<i64, Listening>,
        now: i64,
        versions: &mirror::versions::VersionView,
        tuning: &Tuning,
        model: &learning::Model,
        seed: i64,
        sound_filter: &str,
        group: &str,
    ) -> ApiResult<Picks> {
        let mut result = Picks {
            shelves: SHELVES.into_iter().map(|s| (s, Vec::new())).collect(),
            reasons: HashMap::new(),
            scene: HashMap::new(),
            seed: String::new(),
            linked: HashSet::new(),
            close: HashSet::new(),
            known: HashSet::new(),
            old: HashSet::new(),
            memories: HashMap::new(),
        };
        if !group.is_empty() {
            result.shelves.insert("dnaGroup", Vec::new());
        }
        let Some(e) = entry else { return Ok(result) };
        let features = self.features(e)?;
        let feature = |id: i64| features[e.by_id[&id]];
        let day = chrono::Datelike::num_days_from_ce(&chrono::Local::now());
        let dna_score = |id| model.dna.score(id, &feature(id).traits, model.sound.get(id));
        let in_group = |id| !group.is_empty() && model.dna.matches(group, id, &feature(id).traits, model.sound.get(id));
        let mut potential = Pool::default();
        let mut missed = Pool::default();
        let mut years = Pool::default();
        let mut voices = Pool::default();
        let mut again = Pool::default();
        let mut selected = Pool::default();
        let mut recent: Vec<_> = history.keys().copied().collect();
        recent.sort_unstable_by_key(|id| Reverse((history[id].last, history[id].sequence)));
        let mut excluded: Vec<_> = prefs
            .excluded
            .iter()
            .copied()
            .filter(|id| e.by_id.contains_key(id))
            .collect();
        excluded.sort_unstable_by_key(|id| {
            (
                !prefs.snoozed.contains_key(id),
                !prefs.disliked.contains(id),
                !prefs.archive.contains(id),
                *id,
            )
        });
        let eligible = |id: &i64| !prefs.excluded.contains(id) && !history.get(id).is_some_and(|h| h.skips >= 2);
        let mut frequent = Vec::new();
        let mut old = Vec::new();
        let mut taste = Taste::default();
        let mut album_last = HashMap::<u32, i64>::new();
        let mut familiar = Pool::default();
        let mut hifi = Pool::default();
        let mut repeat = Pool::default();
        let mut night = Pool::default();
        let mut mix_familiar = Pool::default();
        let mut memories = Pool::default();
        let mut daily_known = Pool::default();
        let mut rising = Pool::default();
        let mut similar_tracks = Pool::default();
        let mut matches = Pool::default();
        let stat = |id: &i64| history.get(id).copied().unwrap_or_default();
        let mut heard = HashMap::<i64, Exposure>::new();
        for (&id, h) in history {
            if h.last_effective == 0 {
                continue;
            }
            let seen = heard.entry(versions.key(id)).or_default();
            // A preferred pressing can be different from the one the user
            // listened to. Reuse the strongest evidence across eligible
            // releases, without summing the same day's votes multiple times.
            if eligible(&id) {
                seen.affinity = seen.affinity.max(h.affinity(tuning));
            }
            seen.last = seen.last.max(h.last_effective);
            seen.plays += h.week_exposures;
            seen.days = seen.days.max(h.week_days);
        }
        let resting = resting(model, e, &features, versions);
        let fatigue = |id| {
            let key = versions.key(id);
            let repeat = heard
                .get(&key)
                .map(|h| h.penalty(&tuning.fatigue, now))
                .unwrap_or_default();
            adaptive_cost(model, feature(id), repeat, &tuning.fatigue) + resting.get(&key).copied().unwrap_or_default()
        };
        let score = |id: &i64| {
            heard.get(&versions.key(*id)).map(|h| h.affinity).unwrap_or_default()
                + i64::from(prefs.liked.contains(id)) * 36
                + i64::from(prefs.similar.contains(id)) * 12
                + i64::from(model.returned(*id)) * 12
        };
        for &id in &recent {
            let h = history[&id];
            let album = feature(id).album;
            if album != 0 && h.last_effective > 0 {
                let latest = album_last.entry(album).or_default();
                *latest = (*latest).max(h.last_effective);
            }
            if !eligible(&id) {
                continue;
            }
            if h.month >= 2 {
                frequent.push(id);
            }
            if h.last_effective > 0
                && heard[&versions.key(id)].last <= now - 60 * DAY
                && (h.active_days >= 2 || prefs.liked.contains(&id))
            {
                old.push(id);
                if h.half_year.max(h.year_ago) >= 2 {
                    memories.push(
                        id,
                        h.half_year.max(h.year_ago) * 8 + i64::from(prefs.liked.contains(&id)) * 3,
                        day,
                    );
                }
            }
            let gain = h.week_signal - (h.signal - h.week_signal).max(0) / 3;
            if h.week_plays >= 2 && gain > 0 {
                rising.push(id, gain + h.week_days.min(7) * 3 - fatigue(id) / 2, day);
            }
            if h.week_plays >= 2 {
                repeat.push(id, h.week_plays, day);
            }
            if h.night_days > 0 {
                night.push(id, h.night_days * 12 + score(&id) / 4, day);
            }
        }
        frequent.sort_by_key(|id| Reverse((score(id), history[id].last_rated, *id)));
        old.sort_by_key(|id| {
            Reverse((
                i64::from(prefs.liked.contains(id)) * 45
                    + history[id].active_days.min(30)
                    + dna_score(*id)
                    + model.feedback_score(&feature(*id).traits)
                    - fatigue(*id),
                jitter(*id, day),
            ))
        });
        let old_keys: HashSet<_> = old.iter().map(|&id| versions.key(id)).collect();
        let mut seeds: HashSet<_> = recent.iter().copied().filter(|id| history[id].last_rated > 0).collect();
        seeds.extend(prefs.favorites.iter().copied());
        seeds.extend(prefs.similar.iter().copied());
        let known_recordings: HashSet<_> = seeds.iter().map(|id| versions.key(*id)).collect();
        for id in seeds {
            if !eligible(&id) || !e.by_id.contains_key(&id) {
                continue;
            }
            let h = stat(&id);
            let like = prefs.liked.contains(&id);
            let similar = prefs.similar.contains(&id);
            if !like && !similar && h.active_days == 0 && h.days < 2 {
                continue;
            }
            let f = feature(id);
            let preference = score(&id);
            let weight =
                preference + model.feedback_score(&f.traits) + model.sound.score(id) + dna_score(id) - fatigue(id);
            if let Some(reason) = model.feedback_reason(&f.traits) {
                result.reasons.insert(id, reason);
            }
            if !old_keys.contains(&versions.key(id)) {
                mix_familiar.push(id, weight, day);
            }
            familiar.push(id, weight, day);
            daily_known.push(id, weight / 3 + (jitter(id, day) % 30) as i64, day);
            if f.hifi {
                hifi.push(id, weight, day);
            }
            // Only intentional or explicitly liked music drives exploration.
            if h.active_days > 0 || like || similar {
                let mut learn = f;
                if model.muted(f.traits[0]) {
                    learn.artist = 0;
                }
                if model.muted(f.traits[1]) {
                    learn.album = 0;
                }
                if model.muted(f.traits[2]) {
                    learn.genre = 0;
                }
                if model.muted(f.traits[6]) {
                    learn.composer = 0;
                }
                taste.add(learn, (preference.max(0) / 6).min(15) + if similar { 35 } else { 2 });
            }
        }

        let seed_id = if seed < 0 && e.by_id.contains_key(&seed) {
            Some(seed)
        } else {
            recent
                .iter()
                .filter(|id| eligible(id) && history[id].last_effective > 0)
                .max_by_key(|id| history[id].last_effective)
                .copied()
                .or_else(|| prefs.favorites.first().copied())
        };
        if let Some(id) = seed_id {
            result.seed = util::clip(&e.track(id).unwrap().title, 70);
        }
        let anchor = seed_id.map(|id| (versions.key(id), feature(id)));
        let mut explore = Pool::default();
        let mut gems = Pool::default();
        let mut sound_gems = Pool::default();
        let sound_match = |id: i64| match sound_filter {
            "artist" => anchor.is_some_and(|(_, base)| {
                base.artist != 0 && feature(id).artist != 0 && base.artist != feature(id).artist
            }),
            "fresh" => !known_recordings.contains(&versions.key(id)),
            "hifi" => feature(id).hifi,
            _ => true,
        };
        let mut new_picks = Pool::default();
        let mut related = Pool::default();
        let mut old_albums = HashMap::<u32, Vec<i64>>::new();
        for (t, &f) in e.tracks.iter().zip(features.iter()) {
            let id = t.id;
            if !eligible(&id) {
                continue;
            }
            if album_last.get(&f.album).is_some_and(|&at| at <= now - 60 * DAY) {
                old_albums.entry(f.album).or_default().push(id);
            }
            if let Some((key, base)) = anchor {
                if key != versions.key(id) && sound_match(id) {
                    let mut similarity = 0;
                    for (i, (a, b)) in base.traits.iter().zip(f.traits).enumerate() {
                        if *a != 0 && *a == b && !model.muted(b) {
                            similarity += [8, 4, 5, 1, 1, 2, 8, 6, 6, 5][i];
                        }
                    }
                    let link = model.linked(base.identity, f.identity);
                    let artist_link = model.linked_artist(base.traits[0], f.traits[0]);
                    if link > 0 {
                        result.linked.insert(id);
                    }
                    let proximity = seed_id.and_then(|s| model.sound.similarity(s, id));
                    if proximity.is_some_and(|p| p >= 40) {
                        result.close.insert(id);
                    }
                    if proximity.map_or(similarity >= 5 || link > 0 || artist_link > 0, |p| p >= 25)
                        && (seed_id.and_then(|s| model.sound.get(s)).is_none() || proximity.is_some())
                    {
                        similar_tracks.push(
                            id,
                            proximity.map_or(similarity * 8, |p| p * 4 + similarity)
                                + model.sound.score(id) / 2
                                + dna_score(id)
                                + link
                                + artist_link
                                + score(&id).min(50) / 4
                                + model.feedback_score(&f.traits)
                                - fatigue(id),
                            day,
                        );
                    }
                }
            }
            let sound = model.sound.score(id);
            let dna = dna_score(id);
            let key = versions.key(id);
            let h = stat(&id);
            if in_group(id) {
                selected.push(
                    id,
                    score(&id) + sound + dna + model.feedback_score(&f.traits) - fatigue(id),
                    day,
                );
            }
            if let Some(past) = heard.get(&key) {
                if h.active_days >= 2 && past.last <= now - 180 * DAY {
                    years.push(id, score(&id) + dna + sound - fatigue(id), day);
                } else if h.active_days == 1
                    && past.last <= now - 14 * DAY
                    && !prefs.liked.contains(&id)
                    && h.skips == 0
                {
                    again.push(
                        id,
                        dna + sound + model.boost(&f.traits).0 + model.feedback_score(&f.traits) - fatigue(id),
                        day,
                    );
                }
            }
            if sound >= 17 && (!heard.contains_key(&versions.key(id)) || old_keys.contains(&versions.key(id))) {
                sound_gems.push(id, sound * 2 + model.feedback_score(&f.traits) - fatigue(id), day);
            }
            if known_recordings.contains(&versions.key(id)) {
                continue;
            }
            let (base, _) = taste.affinity(f);
            let (extra, _) = model.boost(&f.traits);
            let continuity = anchor.map_or(0, |(_, base)| model.linked_artist(base.traits[0], f.traits[0]));
            let discovery = model.dna.discovery(id, &f.traits, model.sound.get(id));
            let affinity =
                base + sound + dna + discovery + extra + continuity + model.feedback_score(&f.traits) - fatigue(id);
            if affinity > 0
                && h.skips == 0
                && !heard.contains_key(&key)
                && (extra > 0 || base > 0 || sound >= 17 || dna > 0 || discovery > 0)
            {
                potential.push(
                    id,
                    affinity + model.context(&f.traits) + (jitter(id, day) % 20) as i64,
                    day,
                );
                if f.added > 0 && f.added <= now - 60 * DAY {
                    missed.push(id, affinity, day);
                }
                if f.artist != 0
                    && !taste.artists.contains_key(&f.artist)
                    && (sound >= 17 || dna > 0 || discovery > 0 || taste.genres.contains_key(&f.genre))
                {
                    voices.push(id, affinity + sound, day);
                }
            }
            if affinity > 0 {
                matches.push(id, affinity + model.context(&f.traits), day);
            }
            explore.push(id, affinity, day);
            if affinity > 0 {
                related.push(id, affinity, day);
                if f.added >= now - 30 * DAY {
                    new_picks.push(id, affinity, day);
                }
                if taste.albums.contains_key(&f.album) || taste.artists.contains_key(&f.artist) {
                    gems.push(id, affinity, day);
                }
            }
        }
        let mut albums: Vec<_> = old_albums.into_iter().filter(|(_, ids)| ids.len() >= 2).collect();
        albums.sort_by_key(|(k, _)| (album_last[k], jitter(*k as i64, day)));
        let mut album_tracks = Vec::new();
        for (_, mut ids) in albums {
            ids.sort_by_key(|id| {
                let t = &e.tracks[e.by_id[id]];
                (t.disc_number, t.track_number, e.by_id[id])
            });
            album_tracks.extend(ids);
            if album_tracks.len() >= 30 {
                break;
            }
        }
        let mut known = familiar.finish(&feature, versions);
        let regular = mix_familiar.finish(&feature, versions);
        let related = related.finish(&feature, versions);
        let explore = explore.finish(&feature, versions);
        let mut old_seen = HashSet::new();
        old.retain(|&id| old_seen.insert(versions.key(id)));
        // Keep a default cold start empty until we have a personal signal.
        // A listener who specifically asks for a discovery-heavy mix can
        // start even before there are enough familiar or forgotten tracks.
        let anchors = if tuning.familiar > 0 { regular.len() } else { 0 }
            + if tuning.rediscover > 0 { old.len().min(20) } else { 0 };
        let default_mix = (tuning.familiar, tuning.rediscover, tuning.explore) == (60, 20, 20);
        let discovery_cap = match (anchors, tuning.explore) {
            (_, 0) => 0,
            (0, _) if default_mix => 0,
            (0, _) | (_, 100) => 20,
            // Limit the number of unfamiliar songs when the user's collection
            // has too few familiar songs to fill all twenty slots.
            (_, percent) => (anchors * percent as usize / (100 - percent) as usize).max(1),
        };
        let mut mix = blend(tuning, &regular, &old, &explore[..discovery_cap.min(explore.len())], 20);
        spread(&mut mix, &feature);

        let mut daily = daily_known.finish(&feature, versions);
        daily.retain(|id| !old_keys.contains(&versions.key(*id)));
        let mut daily = blend(tuning, &daily, &old, &related, PREVIEW);
        spread(&mut daily, &feature);
        // Restarting a station should not start the song just heard again.
        // Keep it available for small libraries, placing the freshest plays
        // last. Explicit lists (hearts, repeat and recent) keep their order.
        for ids in [&mut known, &mut mix, &mut daily] {
            ids.sort_by_key(|id| {
                let last = stat(id)
                    .last_rated
                    .max(heard.get(&versions.key(*id)).map(|h| h.last).unwrap_or_default());
                let cooldown = match tuning.fatigue.as_str() {
                    "off" => 0,
                    "gentle" => 1,
                    "strong" => 12,
                    _ => 4,
                };
                if last > now - cooldown * 3600 {
                    last
                } else {
                    0
                }
            });
        }
        // Keep the user's bucket counts, vary order according to this session.
        let mut now_list = mix.clone();
        let mut context = HashMap::new();
        for (i, &id) in mix.iter().enumerate() {
            let f = feature(id);
            let time = model.context(&f.traits);
            let hifi = model.hifi && f.hifi;
            let link = anchor.map_or(0, |(_, base)| model.linked(base.identity, f.identity));
            let bonus = time + link + model.feedback_score(&f.traits) + if hifi { 12 } else { 0 };
            if link > 0 {
                result
                    .scene
                    .insert(id, format!("你常在《{}》后主动选择这首歌", result.seed));
            } else if let Some(reason) = model.feedback_reason(&f.traits) {
                result.scene.insert(id, reason.into());
            } else if time > 0 {
                result
                    .scene
                    .insert(id, format!("{}常听的歌手或风格", model.period_label()));
            } else if hifi {
                result.scene.insert(id, "适合当前设备的无损录音".into());
            } else if model.returned(id) {
                result.scene.insert(id, "推荐后你又主动听过".into());
            }
            context.insert(id, bonus - (i as i64) * 2 - fatigue(id));
        }
        now_list.sort_by_key(|id| Reverse(context[id]));
        spread(&mut now_list, &feature);
        let matches = matches.finish(&feature, versions);
        let gems = gems.finish(&feature, versions);
        for &id in explore.iter().chain(&related).chain(&gems).chain(&matches) {
            let f = feature(id);
            let (score, reason) = taste.affinity(f);
            let (boost, extra) = model.boost(&f.traits);
            let why = if model.sound.score(id) >= (score + boost).max(17) {
                "节奏或音色贴近你的听感偏好"
            } else if anchor.is_some_and(|(_, base)| model.linked_artist(base.traits[0], f.traits[0]) > 0) {
                "你经常接着听这位歌手"
            } else if boost > score {
                extra.unwrap_or(reason)
            } else {
                reason
            };
            result
                .reasons
                .insert(id, model.feedback_reason(&f.traits).unwrap_or(why));
        }
        let mut top = potential.finish(&feature, versions);
        top.truncate(5);
        for (name, ids) in [
            ("potential", top),
            ("missed", missed.finish(&feature, versions)),
            ("years", years.finish(&feature, versions)),
            ("newVoices", voices.finish(&feature, versions)),
            ("secondChance", again.finish(&feature, versions)),
            ("dnaGroup", selected.finish(&feature, versions)),
            ("soundGems", sound_gems.finish(&feature, versions)),
            ("now", now_list),
            ("rising", rising.finish(&feature, versions)),
            ("forYou", matches),
            ("fromTrack", similar_tracks.finish(&feature, versions)),
            ("mix", mix),
            ("familiar", known),
            ("explore", explore),
            ("daily", daily),
            ("gems", gems),
            ("newPicks", new_picks.finish(&feature, versions)),
            ("oldAlbums", album_tracks),
            ("repeat", repeat.finish(&feature, versions)),
            ("hifi", hifi.finish(&feature, versions)),
            ("night", night.finish(&feature, versions)),
            ("recent", recent),
            ("excluded", excluded),
            ("rediscover", old),
            ("memories", memories.finish(&feature, versions)),
            ("frequent", frequent),
            ("favorites", prefs.favorites.clone()),
        ] {
            if name == "dnaGroup" && group.is_empty() {
                continue;
            }
            // Keep real history, exact hearts and album sequences intact. For
            // generated shelves expose a recording once, honoring user exclusions.
            let mut seen = HashSet::new();
            let ids = if matches!(name, "favorites" | "recent" | "excluded" | "oldAlbums") {
                ids
            } else {
                ids.into_iter()
                    .filter_map(|id| {
                        if !seen.insert(versions.key(id)) {
                            return None;
                        }
                        let picked = versions.recommend(id, |alt| {
                            eligible(&alt)
                                && (name != "dnaGroup" || in_group(alt))
                                && (name != "missed"
                                    || (feature(alt).added > 0 && feature(alt).added <= now - 60 * DAY))
                                && (name != "newVoices"
                                    || (feature(alt).artist != 0 && !taste.artists.contains_key(&feature(alt).artist)))
                                && (name != "soundGems" || model.sound.score(alt) >= 17)
                                && (name != "fromTrack"
                                    || (sound_match(alt)
                                        && seed_id.and_then(|s| model.sound.get(s)).is_none_or(|_| {
                                            seed_id
                                                .and_then(|s| model.sound.similarity(s, alt))
                                                .is_some_and(|p| p >= 25)
                                        })))
                                && (name != "hifi" || feature(alt).hifi)
                                && (name != "newPicks" || feature(alt).added >= now - 30 * DAY)
                        });
                        if picked != id {
                            if result.close.contains(&id) {
                                result.close.insert(picked);
                            }
                            if result.linked.contains(&id) {
                                result.linked.insert(picked);
                            }
                            if let Some(reason) = result.reasons.get(&id).copied() {
                                result.reasons.insert(picked, reason);
                            }
                            if let Some(reason) = result.scene.get(&id).cloned() {
                                result.scene.insert(picked, reason);
                            }
                        }
                        if name == "memories" {
                            let h = stat(&id);
                            let period = if h.half_year >= h.year_ago {
                                "半年前常听，最近 60 天没听"
                            } else {
                                "一年前常听，最近 60 天没听"
                            };
                            result.memories.insert(picked, period);
                        }
                        Some(picked)
                    })
                    .collect()
            };
            result.shelves.insert(name, ids);
        }
        result.old = old_keys;
        result.known = known_recordings;
        Ok(result)
    }
}
