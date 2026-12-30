//! Only portable, account-owned data crosses the link. Never send a source
//! path, account credential, negative library ID, or an entire mirror.
use super::super::personal::{learning, tuning::Tuning};
use super::*;
use crate::mirror::versions::RecordingIndex;
use matching::{Catalog, TrackRef};
use serde::{Deserialize, Serialize};

pub(super) const PAGE: usize = 128;
// Keep playback evidence optional and outside TrackRef. 0.8.6 accepts new
// fields on Play but strictly validates the recording identity schema.
#[derive(Serialize, Deserialize, Clone, Default)]
#[serde(default, rename_all = "camelCase", deny_unknown_fields)]
struct Evidence {
    end_reason: String,
    section: String,
    bucket: String,
    batch: String,
    meta: String,
}
impl Evidence {
    // 0.8.7 accepts only its original recommendation sections. Keep the
    // bucket, batch and outcomes on that peer as a regular mix, with a
    // marker outside its strictly validated evidence object for newer peers.
    fn section(&self, radio: bool) -> &str {
        if radio {
            "radio"
        } else {
            &self.section
        }
    }
    fn valid(&self, played: i64, radio: bool) -> bool {
        matches!(self.end_reason.as_str(), "" | "skip")
            && (played >= 3000 || (played > 0 && self.end_reason == "skip"))
            && (!radio || self.section == "mix")
            && learning::valid_rec(self.section(radio), &self.bucket, &self.batch)
            && (self.meta.is_empty() || (self.meta.len() <= 4096 && learning::valid_meta(&self.meta)))
    }
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Lesson {
    subject: String,
    value: String,
    stamp: i64,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct SmartMix {
    enabled: bool,
    stamp: i64,
}
impl Lesson {
    fn valid(&self) -> bool {
        (1..=240).contains(&self.subject.len())
            && self.value.len() <= 1024
            && (1..=util::now_ms() + 86_400_000).contains(&self.stamp)
            && learning::valid_edit(&self.subject, &self.value)
    }
}

#[derive(Serialize, Deserialize, Clone)]
#[serde(tag = "type", rename_all = "camelCase")]
enum Edit {
    Tuning {
        settings: Value,
    },
    Pause {
        start: i64,
        until: i64,
    },
    Artist {
        artist: String,
        muted: bool,
    },
    Affinity {
        liked: i64,
        archived: i64,
        disliked: bool,
        similar: bool,
    },
    Snooze {
        until: i64,
    },
    PreferredVersion {
        selected: bool,
    },
    Play {
        id: String,
        at: i64,
        played: i64,
        ended: bool,
        device: String,
        intent: String,
        legacy: bool,
        online: bool,
        #[serde(default)]
        evidence: Evidence,
        #[serde(default, skip_serializing_if = "std::ops::Not::not")]
        radio: bool,
    },
}

#[derive(Serialize, Deserialize, Clone)]
pub(super) struct Change {
    // An opaque per-link key lets a later cancellation replace a queued
    // selection even when the receiver cannot identify the song yet.
    key: String,
    stamp: i64,
    #[serde(skip_serializing_if = "Option::is_none")]
    track: Option<TrackRef>,
    edit: Edit,
}

fn invalid() -> ApiError {
    ApiError::bad("无效的同步数据")
}
fn clean_text(s: &str, max: usize) -> bool {
    s.len() <= max && !s.chars().any(char::is_control) && !s.contains("://") && !s.starts_with('/') && !s.contains('\\')
}
fn flag(db: &Connection, u: &str, k: &str, id: &str) -> rusqlite::Result<i64> {
    Ok(db
        .query_row(
            "SELECT value FROM user_music_feedback WHERE username=? AND kind=? AND subject=?",
            params![u, k, id],
            |r| r.get(0),
        )
        .optional()?
        .unwrap_or(0))
}

fn build(
    db: &Connection,
    catalog: &Catalog,
    user: &str,
    kind: &str,
    subject: &str,
    stamp: i64,
) -> ApiResult<Option<Change>> {
    let number = || subject.parse::<i64>().map_err(|_| invalid());
    let mut track = None;
    if matches!(kind, "affinity" | "snooze" | "preferredVersion") {
        let id = number()?;
        track = catalog.get(id).cloned();
        if track.is_none() {
            let old: Option<String> = db
                .query_row(
                    "SELECT metadata FROM ps_refs WHERE username=? AND track_id=?",
                    params![user, id],
                    |r| r.get(0),
                )
                .optional()?;
            track = old.and_then(|b| serde_json::from_str(&b).ok());
        }
        if track.is_none() {
            return Ok(None);
        }
    }
    let edit = match kind {
        "tuning" => Edit::Tuning {
            settings: json!(Tuning::load(db, user, util::now_secs())?),
        },
        "pause" => {
            let start = number()?;
            let until = db
                .query_row(
                    "SELECT until FROM user_learning_pauses WHERE username=? AND started_at=?",
                    params![user, start],
                    |r| r.get(0),
                )
                .optional()?
                .unwrap_or(start);
            Edit::Pause { start, until }
        }
        "artist" if clean_text(subject, 768) => Edit::Artist {
            artist: subject.into(),
            muted: flag(db, user, kind, subject)? != 0,
        },
        "affinity" => {
            let id = number()?;
            let liked = db
                .query_row(
                    "SELECT max(1,created_at) FROM user_favorites WHERE username=? AND track_id=?",
                    params![user, id],
                    |r| r.get(0),
                )
                .optional()?
                .unwrap_or(0);
            let archived = db
                .query_row(
                    "SELECT max(1,created_at) FROM user_archive_only WHERE username=? AND track_id=?",
                    params![user, id],
                    |r| r.get(0),
                )
                .optional()?
                .unwrap_or(0);
            Edit::Affinity {
                liked,
                archived,
                disliked: flag(db, user, "disliked", subject)? != 0,
                similar: flag(db, user, "similar", subject)? != 0,
            }
        }
        "snooze" => Edit::Snooze {
            until: flag(db, user, kind, subject)?,
        },
        "preferredVersion" => Edit::PreferredVersion {
            selected: flag(db, user, kind, subject)? != 0,
        },
        "play" => {
            let event = db
                .query_row(
                    "SELECT track_id,play_id,played_at,played_ms,ended,device,intent,title,artist,album,duration_ms,
                            end_reason,rec_section,rec_bucket,rec_batch,learn_meta
                 FROM play_events WHERE username=? AND id=?",
                    params![user, number()?],
                    |r| {
                        let tid: i64 = r.get(0)?;
                        let saved = TrackRef {
                            title: r.get(7)?,
                            artist: r.get(8)?,
                            album: r.get(9)?,
                            duration_ms: r.get(10)?,
                            online_id: tid.max(0),
                            ..Default::default()
                        };
                        Ok((
                            tid,
                            r.get::<_, String>(1)?,
                            r.get::<_, i64>(2)?,
                            r.get::<_, i64>(3)?,
                            r.get::<_, bool>(4)?,
                            r.get::<_, String>(5)?,
                            r.get::<_, String>(6)?,
                            saved,
                            Evidence {
                                end_reason: r.get(11)?,
                                section: r.get(12)?,
                                bucket: r.get(13)?,
                                batch: r.get(14)?,
                                meta: r.get(15)?,
                            },
                        ))
                    },
                )
                .optional()?;
            let Some((tid, mut id, at, played, ended, mut device, mut intent, saved, mut evidence)) = event else {
                return Ok(None);
            };
            let radio = evidence.section == "radio";
            if radio {
                evidence.section = "mix".into();
            }
            if !evidence.valid(played, radio) {
                return Ok(None);
            }
            // A rescan can reuse a path (and its negative ID) for a different
            // recording. Never substitute today's catalog for yesterday's listen.
            let agrees =
                |old: &str, new: &str| old.is_empty() || crate::text::name_key(old) == crate::text::name_key(new);
            track = Some(
                catalog
                    .get(tid)
                    .filter(|cur| {
                        agrees(&saved.title, &cur.title)
                            && agrees(&saved.artist, &cur.artist)
                            && agrees(&saved.album, &cur.album)
                            && (saved.duration_ms == 0
                                || cur.duration_ms == 0
                                || saved.duration_ms.abs_diff(cur.duration_ms) <= 2000)
                    })
                    .cloned()
                    .unwrap_or(saved),
            );
            let legacy = id.is_empty();
            if !clean_text(&device, 256) {
                device = "client".into();
            }
            if !matches!(intent.as_str(), "auto" | "manual" | "replay" | "search" | "paused") {
                intent.clear();
            }
            if legacy || !clean_text(&id, 128) {
                id = format!("legacy-{}", util::sha256_hex(format!("{subject}/{at}/{device}/{id}")));
            }
            // On a fresh binding the receiving server may echo an imported
            // legacy event back to its source, which still has an empty play_id.
            let legacy = legacy
                || id
                    .strip_prefix("legacy-")
                    .is_some_and(|v| v.len() == 64 && v.bytes().all(|b| b.is_ascii_hexdigit()));
            Edit::Play {
                id,
                at,
                played: played.clamp(0, 86_400_000),
                ended,
                device,
                intent,
                legacy,
                online: tid > 0,
                evidence,
                radio,
            }
        }
        _ => return Ok(None),
    };
    if track.as_ref().is_some_and(|t| !t.valid()) {
        return Ok(None);
    }
    Ok(Some(Change {
        key: util::sha256_hex(format!("{kind}:{subject}")),
        stamp,
        track,
        edit,
    }))
}

#[derive(Serialize, Deserialize, Default)]
pub(super) struct Page {
    pub(super) cursor: i64,
    pub(super) changes: Vec<Change>,
    pub(super) more: bool,
    // An empty array advertises support. Older peers ignore this whole field,
    // so the ordinary history/likes stream continues to work during a rollout.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    learning: Option<Vec<Lesson>>,
    #[serde(default, rename = "smartMix", skip_serializing_if = "Option::is_none")]
    smart_mix: Option<SmartMix>,
    // Never put a new subject into the 0.8.7 learning array. An old reader
    // rejects the entire batch on encountering an unknown subject there.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    radio: Option<Vec<Lesson>>,
    // 0.8.8 validates the entire learning and radio arrays. A separate
    // optional array lets it keep exchanging everything it understands.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    deep: Option<Vec<Lesson>>,
    // 0.8.9 rejects any non-deep subject in its deep array.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    sound: Option<Vec<Lesson>>,
    // 0.8.10 can still handle first-generation sound snapshots while
    // ignoring the new per-account evidence, preferences and votes.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    dna: Option<Vec<Lesson>>,
}
impl Page {
    pub(super) fn offers_learning(&self) -> bool {
        self.learning.is_some()
    }
    pub(super) fn offers_radio(&self) -> bool {
        self.radio.is_some()
    }
    pub(super) fn offers_deep(&self) -> bool {
        self.deep.is_some()
    }
    pub(super) fn offers_sound(&self) -> bool {
        self.sound.is_some()
    }
    pub(super) fn offers_dna(&self) -> bool {
        self.dna.is_some()
    }
    pub(super) fn len(&self) -> usize {
        self.changes
            .len()
            .saturating_add(self.learning.as_ref().map_or(0, Vec::len))
            .saturating_add(self.radio.as_ref().map_or(0, Vec::len))
            .saturating_add(self.deep.as_ref().map_or(0, Vec::len))
            .saturating_add(self.sound.as_ref().map_or(0, Vec::len))
            .saturating_add(self.dna.as_ref().map_or(0, Vec::len))
            .saturating_add(usize::from(self.smart_mix.is_some()))
    }
    pub(super) fn read(db: &Connection, user: &str, after: i64, catalog: &Catalog, revision: &str) -> ApiResult<Self> {
        // If an outbound song had no usable metadata (offline/disabled source),
        // give it a fresh sequence on the next scan without blocking other rows.
        db.execute(
            "INSERT INTO ps_log(username,kind,subject,stamp,incoming)
            SELECT l.username,l.kind,l.subject,l.stamp,0 FROM ps_deferred d
              JOIN ps_log l USING(username,kind,subject)
             WHERE d.username=? AND d.attempted<>? AND l.incoming=0 AND l.seq<=? LIMIT ?
            ON CONFLICT(username,kind,subject) DO UPDATE SET seq=excluded.seq",
            params![user, revision, after, PAGE],
        )?;
        let mut q = db.prepare(
            "SELECT seq,kind,subject,stamp FROM ps_log WHERE username=? AND incoming=0 AND seq>? ORDER BY seq LIMIT ?",
        )?;
        let mut rows = q.query(params![user, after, PAGE + 1])?;
        let mut page = Self {
            cursor: after,
            learning: Some(Vec::new()),
            radio: Some(Vec::new()),
            deep: Some(Vec::new()),
            sound: Some(Vec::new()),
            dna: Some(Vec::new()),
            ..Default::default()
        };
        let mut size = 0;
        while let Some(r) = rows.next()? {
            if size == PAGE {
                page.more = true;
                break;
            }
            size += 1;
            page.cursor = r.get(0)?;
            let kind = r.get::<_, String>(1)?;
            let subject = r.get::<_, String>(2)?;
            if kind == "smartMix" {
                page.smart_mix = Some(SmartMix {
                    enabled: Tuning::load(db, user, util::now_secs())?.smart_mix,
                    stamp: r.get(3)?,
                });
                db.execute(
                    "DELETE FROM ps_deferred WHERE username=? AND kind=? AND subject=?",
                    params![user, kind, subject],
                )?;
                continue;
            }
            if kind == "learning" {
                let value: Option<String> = db
                    .query_row(
                        "SELECT value FROM user_learning WHERE username=? AND subject=?",
                        params![user, subject],
                        |r| r.get(0),
                    )
                    .optional()?;
                if let Some(value) = value {
                    let lesson = Lesson {
                        subject: subject.clone(),
                        value,
                        stamp: r.get(3)?,
                    };
                    if lesson.valid() {
                        let dest = if subject.starts_with("dna:") {
                            &mut page.dna
                        } else if subject.starts_with("sound:") {
                            &mut page.sound
                        } else if subject.starts_with("deep:") {
                            &mut page.deep
                        } else if subject == "radio:mode" {
                            &mut page.radio
                        } else {
                            &mut page.learning
                        };
                        dest.get_or_insert_default().push(lesson);
                    }
                }
                db.execute(
                    "DELETE FROM ps_deferred WHERE username=? AND kind=? AND subject=?",
                    params![user, kind, subject],
                )?;
                continue;
            }
            if let Some(c) = build(db, catalog, user, &kind, &subject, r.get(3)?)? {
                if let (Some(t), Ok(id)) = (&c.track, subject.parse::<i64>()) {
                    if kind != "play" {
                        remember(db, user, id, t)?;
                    }
                }
                db.execute(
                    "DELETE FROM ps_deferred WHERE username=? AND kind=? AND subject=?",
                    params![user, kind, subject],
                )?;
                page.changes.push(c);
            } else {
                db.execute(
                    "INSERT OR REPLACE INTO ps_deferred(username,kind,subject,attempted) VALUES(?,?,?,?)",
                    params![user, kind, subject, revision],
                )?;
            }
        }
        Ok(page)
    }
}

fn remember(db: &Connection, user: &str, id: i64, t: &TrackRef) -> rusqlite::Result<()> {
    db.execute(
        "INSERT INTO ps_refs(username,track_id,metadata) VALUES(?,?,?)
      ON CONFLICT(username,track_id) DO UPDATE SET metadata=excluded.metadata WHERE metadata<>excluded.metadata",
        params![user, id, json!(t).to_string()],
    )?;
    Ok(())
}

/// Learn from the peer's portable metadata while a recording has no local
/// match. No local ID is fabricated. Promotion from ps_pending to play_events
/// is atomic and the same play_id never contributes twice.
pub(in crate::sources::store) fn pending_learning(
    db: &Connection,
    user: &str,
) -> rusqlite::Result<Vec<learning::PendingPlay>> {
    // Only match the exact unresolved edition from the same peer. Apply
    // exclusions to the model while retaining the original play history.
    // Heart time is in seconds, independent of the LWW edit clock in ms.
    #[derive(Default)]
    struct Flags {
        stamp: i64,
        liked_at: i64,
        excluded: bool,
        snooze_stamp: i64,
        until: i64,
    }
    let mut flags = HashMap::<TrackRef, Flags>::new();
    let mut prefs = db.prepare("SELECT payload FROM ps_pending WHERE username=? AND kind IN ('affinity','snooze')")?;
    let mut rows = prefs.query([user])?;
    while let Some(row) = rows.next()? {
        if let Ok(Change {
            track: Some(t),
            edit,
            stamp,
            ..
        }) = serde_json::from_slice::<Change>(row.get_ref(0)?.as_bytes()?)
        {
            let f = flags.entry(t).or_default();
            match edit {
                Edit::Affinity {
                    liked,
                    archived,
                    disliked,
                    ..
                } if stamp > f.stamp => {
                    f.stamp = stamp;
                    f.liked_at = liked;
                    f.excluded = archived > 0 || disliked;
                }
                Edit::Snooze { until } if stamp > f.snooze_stamp => {
                    f.snooze_stamp = stamp;
                    f.until = until;
                }
                _ => {}
            }
        }
    }
    let now = util::now_secs();
    let mut artists = db.prepare("SELECT subject FROM user_music_feedback WHERE username=? AND kind='artist'")?;
    let muted = artists
        .query_map([user], |r| r.get(0))?
        .collect::<rusqlite::Result<HashSet<String>>>()?;
    // A paused song is a boundary in an otherwise consecutive sequence, even
    // when only the remote library has the file. Model::observe breaks the
    // chain before using any of its metadata, durations or preference signals.
    let mut query = db.prepare(
        "SELECT p.payload, EXISTS(SELECT 1 FROM user_learning_pauses t WHERE t.username=p.username
             AND json_extract(p.payload,'$.edit.at')>=t.started_at AND json_extract(p.payload,'$.edit.at')<t.until)
         FROM ps_pending p WHERE p.username=? AND p.kind='play' AND json_valid(p.payload)
         AND NOT EXISTS(SELECT 1 FROM play_events e WHERE e.username=p.username AND e.play_id<>''
             AND e.play_id=json_extract(p.payload,'$.edit.id'))",
    )?;
    let mut out = std::collections::BTreeMap::<String, learning::PendingPlay>::new();
    let mut rows = query.query([user])?;
    while let Some(r) = rows.next()? {
        let Ok(Change {
            track: Some(t),
            edit:
                Edit::Play {
                    id,
                    at,
                    played,
                    ended,
                    intent,
                    device,
                    legacy,
                    online: false,
                    evidence,
                    radio,
                },
            ..
        }) = serde_json::from_slice::<Change>(r.get_ref(0)?.as_bytes()?)
        else {
            continue;
        };
        if !t.valid() || !evidence.valid(played, radio) || (legacy && device.is_empty()) {
            continue;
        }
        let paused = intent == "paused" || r.get::<_, bool>(1)?;
        let f = flags.get(&t);
        let p = learning::PendingPlay {
            peer_liked_at: f.map_or(0, |v| v.liked_at),
            peer_excluded: f.is_some_and(|v| v.excluded || v.until > now)
                || (!muted.is_empty() && muted.contains(&t.artist.trim().to_lowercase())),
            play_id: id.clone(),
            at,
            played_ms: played,
            duration_ms: t.duration_ms,
            intent: if paused { "paused".into() } else { intent },
            ended,
            end_reason: evidence.end_reason,
            rec_section: if radio { "radio".into() } else { evidence.section },
            rec_bucket: evidence.bucket,
            rec_batch: evidence.batch,
            meta: evidence.meta,
            title: t.title,
            artist: t.artist,
            album: t.album,
        };
        if out.get(&id).is_none_or(|b| b.played_ms < played) {
            out.insert(id, p);
        }
    }
    Ok(out.into_values().collect())
}

pub(super) struct Merge<'a> {
    pub advanced: Vec<(i64, String)>,
    pub db: &'a Connection,
    pub user: &'a str,
    pub home: bool,
    pub catalog: &'a Catalog,
    pub versions: Option<&'a RecordingIndex>,
    pub revision: &'a str,
}

impl Merge<'_> {
    pub(super) fn lessons(&self, page: &Page) -> ApiResult<bool> {
        let radio = page.radio.as_deref().unwrap_or_default();
        let deep = page.deep.as_deref().unwrap_or_default();
        let sound = page.sound.as_deref().unwrap_or_default();
        let dna = page.dna.as_deref().unwrap_or_default();
        let mut subjects = HashSet::new();
        if radio.len() > 1
            || radio.iter().any(|e| e.subject != "radio:mode")
            || (page.offers_radio() && !page.offers_learning())
            || (page.offers_deep() && !page.offers_radio())
            || (page.offers_sound() && !page.offers_deep())
            || (page.offers_dna() && !page.offers_sound())
            || dna
                .iter()
                .any(|e| !e.subject.starts_with("dna:") || !subjects.insert(&e.subject))
            || sound
                .iter()
                .any(|e| !e.subject.starts_with("sound:") || !subjects.insert(&e.subject))
            || deep
                .iter()
                .any(|e| !e.subject.starts_with("deep:") || !subjects.insert(&e.subject))
        {
            return Err(invalid());
        }
        let Some(changes) = &page.learning else {
            return Ok(false);
        };
        if changes.iter().any(|e| {
            e.subject == "radio:mode"
                || e.subject.starts_with("deep:")
                || e.subject.starts_with("sound:")
                || e.subject.starts_with("dna:")
        }) {
            return Err(invalid());
        }
        let mut changed = false;
        if let Some(s) = &page.smart_mix {
            if !(1..=util::now_ms() + 86_400_000).contains(&s.stamp) {
                return Err(invalid());
            }
            if self.newer("smartMix", self.user, s.stamp)? {
                let mut current = Tuning::load(self.db, self.user, util::now_secs())?;
                if current.smart_mix != s.enabled {
                    current.smart_mix = s.enabled;
                    current.version += 1;
                    current.save(self.db, self.user)?;
                    changed = true;
                }
                self.mark("smartMix", self.user, s.stamp)?;
            }
        }
        for lesson in changes.iter().chain(radio).chain(deep).chain(sound).chain(dna) {
            if !lesson.valid() {
                return Err(invalid());
            }
            let Lesson { subject, value, stamp } = lesson;
            if subject.starts_with("clear:") {
                // Two devices can choose the same end second. An overlapping
                // "last week" operation must never shrink a full reset.
                let current = self
                    .db
                    .query_row(
                        "SELECT value FROM user_learning WHERE username=? AND subject=?",
                        params![self.user, subject],
                        |r| r.get::<_, String>(0),
                    )
                    .optional()?;
                if let Some(previous) = current {
                    if value != "0" && previous == "0" {
                        continue;
                    }
                    if (value != "0" || previous == "0") && !self.newer("learning", subject, *stamp)? {
                        continue;
                    }
                }
            } else if !self.newer("learning", subject, *stamp)? {
                continue;
            }
            self.db.execute(
                "INSERT INTO user_learning(username,subject,value,updated_at) VALUES(?,?,?,?)
                 ON CONFLICT(username,subject) DO UPDATE SET value=excluded.value,updated_at=excluded.updated_at",
                params![self.user, subject, value, stamp],
            )?;
            self.mark("learning", subject, *stamp)?;
            changed = true;
        }
        Ok(changed)
    }
    fn newer(&self, kind: &str, subject: &str, stamp: i64) -> rusqlite::Result<bool> {
        let seen: Option<(i64, bool)> = self
            .db
            .query_row(
                "SELECT stamp,incoming FROM ps_log WHERE username=? AND kind=? AND subject=?",
                params![self.user, kind, subject],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        // In a tie between independent clocks the cloud wins on both peers.
        Ok(seen.is_none_or(|(old, incoming)| stamp > old || (old == stamp && !incoming && self.home)))
    }
    fn mark(&self, kind: &str, subject: &str, stamp: i64) -> rusqlite::Result<()> {
        self.db.execute(
            "DELETE FROM ps_deferred WHERE username=? AND kind=? AND subject=?",
            params![self.user, kind, subject],
        )?;
        self.db.execute(
            "INSERT INTO ps_log(username,kind,subject,stamp,incoming) VALUES(?,?,?,?,1)
          ON CONFLICT(username,kind,subject) DO UPDATE SET stamp=excluded.stamp,incoming=1",
            params![self.user, kind, subject, stamp],
        )?;
        Ok(())
    }
    fn feedback(&self, kind: &str, subject: &str, value: i64) -> rusqlite::Result<()> {
        let args = params![self.user, kind, subject];
        if value == 0 {
            self.db.execute(
                "DELETE FROM user_music_feedback WHERE username=? AND kind=? AND subject=?",
                args,
            )?;
        } else {
            self.db.execute(
                "INSERT INTO user_music_feedback(username,kind,subject,value) VALUES(?,?,?,?)
             ON CONFLICT(username,kind,subject) DO UPDATE SET value=excluded.value",
                params![self.user, kind, subject, value],
            )?;
        }
        Ok(())
    }
    fn play(&mut self, tid: i64, track: &TrackRef, edit: &Edit) -> ApiResult<bool> {
        let Edit::Play {
            id,
            at,
            played,
            ended,
            device,
            intent,
            legacy,
            evidence,
            radio,
            ..
        } = edit
        else {
            return Err(invalid());
        };
        let user = self.user;
        let db = self.db;
        let section = evidence.section(*radio);
        let read = |r: &rusqlite::Row<'_>| Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?, r.get::<_, String>(2)?));
        let mut existing = db
            .query_row(
                "SELECT id,track_id,learn_meta FROM play_events WHERE username=? AND play_id=? AND play_id<>''",
                params![user, id],
                read,
            )
            .optional()?;
        if existing.is_none() && *legacy {
            existing = db.query_row(
                "SELECT id,track_id,learn_meta FROM play_events WHERE username=? AND track_id=? AND played_at=? AND device=? AND play_id='' LIMIT 1",
                params![user,tid,at,device],read).optional()?;
        }
        let paused = intent == "paused"
            || (*legacy && device.is_empty())
            || super::super::personal::tuning::learning_paused(db, user, *at)?;
        if let Some((row, old_tid, old_meta)) = existing {
            if old_tid != tid {
                return Ok(false);
            }
            // A 0.8.6 receiver can only backfill from its own tags and time
            // zone. Prefer the originating device's snapshot on replay. When
            // both peers reported the same session locally, converge by a
            // deterministic comparison of the two nonempty snapshots.
            let replace = !evidence.meta.is_empty()
                && old_meta != evidence.meta
                && ((evidence.meta.len(), &evidence.meta) > (old_meta.len(), &old_meta)
                    || !db.query_row(
                        "SELECT EXISTS(SELECT 1 FROM ps_log WHERE username=? AND kind='play' AND subject=?)",
                        params![user, row.to_string()],
                        |r| r.get::<_, bool>(0),
                    )?);
            let changed = db.execute(
                "UPDATE play_events SET played_ms=max(played_ms,?1),ended=max(ended,?2),
                intent=CASE WHEN ?3 THEN 'paused' WHEN intent='' THEN ?4 ELSE intent END,
                end_reason=CASE WHEN ended OR ?2 THEN '' ELSE max(end_reason,?6) END,
                rec_section=CASE WHEN rec_section='' OR (rec_section='mix' AND ?7='radio' AND rec_bucket=?8 AND rec_batch=?9)
                    THEN ?7 ELSE rec_section END,
                rec_bucket=CASE WHEN rec_section='' THEN ?8 ELSE rec_bucket END,
                rec_batch=CASE WHEN rec_section='' THEN ?9 ELSE rec_batch END,
                learn_meta=CASE WHEN ?11 THEN ?10 ELSE learn_meta END
                WHERE id=?5 AND (played_ms<?1 OR ended<?2 OR (?3 AND intent<>'paused') OR (intent='' AND ?4<>'')
                    OR (NOT ended AND end_reason='' AND ?6='skip') OR (rec_section='' AND ?7<>'')
                    OR (rec_section='mix' AND ?7='radio' AND rec_bucket=?8 AND rec_batch=?9) OR ?11)",
                params![
                    played,
                    ended,
                    paused,
                    intent,
                    row,
                    evidence.end_reason,
                    section,
                    evidence.bucket,
                    evidence.batch,
                    evidence.meta,
                    replace
                ],
            )?;
            if changed > 0 && !paused && !*legacy {
                self.advanced.push((tid, id.clone()));
            }
            return Ok(changed > 0);
        }
        // A legacy event without a device was recorded at selection rather
        // than playback. Keep it visible but do not teach the recommender.
        let intent = if paused { "paused" } else { intent.as_str() };
        db.execute("INSERT INTO play_events(username,track_id,play_id,played_at,played_ms,ended,device,intent,title,artist,album,duration_ms,sample_rate,bit_depth,
          end_reason,rec_section,rec_bucket,rec_batch,learn_meta)
          VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",params![user,tid,id,at,played,ended,device,intent,track.title,track.artist,track.album,track.duration_ms,track.sample_rate,track.bit_depth,
          evidence.end_reason,section,evidence.bucket,evidence.batch,evidence.meta])?;
        Ok(true)
    }
    pub(super) fn apply(&mut self, c: &Change) -> ApiResult<bool> {
        let db = self.db;
        let u = self.user;
        let now = util::now_secs();
        if c.stamp < 1
            || c.stamp > util::now_ms() + 86_400_000
            || c.key.len() != 64
            || !c.key.bytes().all(|b| b.is_ascii_hexdigit())
        {
            return Err(invalid());
        }
        let kind = match &c.edit {
            Edit::Tuning { .. } => "tuning",
            Edit::Pause { .. } => "pause",
            Edit::Artist { .. } => "artist",
            Edit::Affinity {
                liked,
                archived,
                disliked,
                similar,
            } => {
                // Unresolved hearts already contribute to recommendations.
                // Check them before the catalog lookup can queue a pending row.
                if [liked, archived].iter().any(|v| !(0..=now + 86400).contains(v))
                    || (*liked > 0 && (*archived > 0 || *disliked))
                    || (*similar && (*disliked || *archived > 0))
                {
                    return Err(invalid());
                }
                "affinity"
            }
            Edit::PreferredVersion { .. } => "preferredVersion",
            Edit::Snooze { until } => {
                if !(0..=now + 31 * 86400).contains(until) {
                    return Err(invalid());
                }
                "snooze"
            }
            Edit::Play {
                id,
                device,
                at,
                played,
                intent,
                ended,
                evidence,
                radio,
                ..
            } => {
                if id.is_empty()
                    || !clean_text(id, 128)
                    || !clean_text(device, 256)
                    || !(1..=now + 86400).contains(at)
                    || !(0..=86_400_000).contains(played)
                    || !matches!(intent.as_str(), "" | "manual" | "replay" | "search" | "auto" | "paused")
                    || (*ended && !evidence.end_reason.is_empty())
                {
                    return Err(invalid());
                }
                // Old peers may echo a record without its explicit skip flag.
                if *played < 3000 && evidence.end_reason.is_empty() {
                    return Ok(false);
                }
                if !evidence.valid(*played, *radio) {
                    return Err(invalid());
                }
                "play"
            }
        };
        let mut tid = 0;
        let subject = match &c.edit {
            Edit::Tuning { .. } => u.to_string(),
            Edit::Pause { start, .. } => start.to_string(),
            Edit::Artist { artist, .. } if !artist.is_empty() && clean_text(artist, 768) => artist.clone(),
            Edit::Artist { .. } => return Err(invalid()),
            _ => {
                let tr = c.track.as_ref().filter(|t| t.valid()).ok_or_else(invalid)?;
                let resolved = if matches!(c.edit, Edit::Play { online: true, .. }) && tr.online_id > 0 {
                    Some(tr.online_id)
                } else if kind == "preferredVersion" {
                    self.catalog.resolve_edition(tr)
                } else {
                    self.catalog.resolve(tr)
                };
                let Some(id) = resolved else {
                    // Delayed pre-cancellation pages must not bring a pending
                    // heart back while the recording is still unavailable.
                    // Equal stamps can enrich old evidence after an upgrade.
                    let stored = db.execute(
                        "INSERT INTO ps_pending(username,kind,ref,payload,attempted) VALUES(?,?,?,?,?)
                        ON CONFLICT(username,kind,ref) DO UPDATE SET payload=excluded.payload,attempted=excluded.attempted
                        WHERE json_extract(ps_pending.payload,'$.stamp')<=?6",
                        params![u, kind, c.key, json!(c).to_string(), self.revision, c.stamp],
                    )?;
                    return Ok(stored > 0 && matches!(kind, "play" | "affinity" | "snooze"));
                };
                tid = id;
                db.execute(
                    "DELETE FROM ps_pending WHERE username=? AND kind=? AND ref=?",
                    params![u, kind, c.key],
                )?;
                if kind == "play" {
                    return self.play(id, tr, &c.edit);
                }
                remember(db, u, id, self.catalog.get(id).unwrap_or(tr))?;
                id.to_string()
            }
        };
        if !self.newer(kind, &subject, c.stamp)? {
            return Ok(false);
        }
        match &c.edit {
            Edit::Tuning { settings } => {
                let mut updated = Tuning::settings(settings)?;
                let current = Tuning::load(db, u, now)?;
                // This may come from a version which never saw smart_mix.
                // The separate learning edit carries the authoritative value.
                updated.smart_mix = current.smart_mix;
                updated.version = current.version + 1;
                updated.save(db, u)?;
            }
            Edit::Pause { start, until } => {
                if !(1..=now + 86400).contains(start) || *until < *start || *until > *start + 7200 {
                    return Err(invalid());
                }
                db.execute(
                    "INSERT INTO user_learning_pauses(username,started_at,until) VALUES(?,?,?)
                    ON CONFLICT(username,started_at) DO UPDATE SET until=excluded.until",
                    params![u, start, until],
                )?;
                let mut settings = Tuning::load(db, u, now)?;
                settings.version += 1;
                settings.save(db, u)?;
                db.execute("UPDATE play_events SET intent='paused' WHERE username=? AND played_at>=? AND played_at<? AND intent<>'paused'",params![u,start,until])?;
            }
            Edit::Artist { muted, .. } => self.feedback(kind, &subject, *muted as i64)?,
            Edit::Snooze { until } => self.feedback(kind, &subject, *until)?,
            Edit::Affinity {
                liked,
                archived,
                disliked,
                similar,
            } => {
                for (table, at) in [("user_favorites", liked), ("user_archive_only", archived)] {
                    if *at > 0 {
                        db.execute(
                            &format!(
                                "INSERT INTO {table}(username,track_id,created_at) VALUES(?,?,?)
                         ON CONFLICT(username,track_id) DO UPDATE SET created_at=excluded.created_at"
                            ),
                            params![u, tid, at],
                        )?;
                    } else {
                        db.execute(
                            &format!("DELETE FROM {table} WHERE username=? AND track_id=?"),
                            params![u, tid],
                        )?;
                    }
                }
                self.feedback("disliked", &subject, *disliked as i64)?;
                self.feedback("similar", &subject, *similar as i64)?;
            }
            Edit::PreferredVersion { selected } => {
                if *selected {
                    if let Some(group) = self.versions.and_then(|idx| idx.group(tid)) {
                        for other in group.iter().filter(|&&t| t != tid) {
                            let key = other.to_string();
                            if flag(db, u, kind, &key)? > 0 && !self.newer(kind, &key, c.stamp)? {
                                return Ok(false);
                            }
                        }
                        for other in group.iter().filter(|&&t| t != tid) {
                            let key = other.to_string();
                            if flag(db, u, kind, &key)? > 0 {
                                self.feedback(kind, &key, 0)?;
                                self.mark(kind, &key, c.stamp)?;
                            }
                        }
                    }
                }
                self.feedback(kind, &subject, if *selected { c.stamp } else { 0 })?;
            }
            Edit::Play { .. } => unreachable!(),
        }
        self.mark(kind, &subject, c.stamp)?;
        Ok(true)
    }
}
