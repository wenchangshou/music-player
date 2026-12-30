//! Materialize a small, portable metadata snapshot at playback. Global catalog
//! indexes only contain song attributes. All learning stays scoped to a login.
use super::*;
use serde::{Deserialize, Serialize};
use std::hash::{DefaultHasher, Hash, Hasher};

mod adaptive;
mod corrections;
mod profile;
mod sonic;
pub(super) use profile::Model;
pub(in crate::sources::store) use sonic::capture;
pub(in crate::sources::store) use sonic::sound_history;

pub(super) const DIMENSIONS: [&str; 10] = [
    "artists",
    "albums",
    "genres",
    "decades",
    "languages",
    "versions",
    "composers",
    "conductors",
    "performers",
    "orchestras",
];
const PERIODS: [&str; 5] = ["清晨", "白天", "下午", "晚间", "深夜"];
const BUCKETS: [&str; 3] = ["familiar", "rediscover", "explore"];
const SECTIONS: [&str; 18] = [
    "radio",
    "mix",
    "familiar",
    "explore",
    "frequent",
    "rediscover",
    "memories",
    "daily",
    "repeat",
    "gems",
    "newPicks",
    "night",
    "hifi",
    "oldAlbums",
    "now",
    "rising",
    "forYou",
    "fromTrack",
];

#[derive(Default, Debug)]
pub(in crate::sources::store) struct PendingPlay {
    pub play_id: String,
    pub peer_liked_at: i64,
    pub peer_excluded: bool,
    pub at: i64,
    pub played_ms: i64,
    pub duration_ms: i64,
    pub intent: String,
    pub ended: bool,
    pub end_reason: String,
    pub rec_section: String,
    pub rec_bucket: String,
    pub rec_batch: String,
    pub meta: String,
    pub title: String,
    pub artist: String,
    pub album: String,
}

fn valid_batch(b: &str) -> bool {
    (1..=128).contains(&b.len()) && b.bytes().all(|x| x.is_ascii_alphanumeric() || x == b'-' || x == b'_')
}

pub(in crate::sources::store) fn valid_rec(section: &str, bucket: &str, batch: &str) -> bool {
    (section.is_empty() && bucket.is_empty() && batch.is_empty())
        || (SECTIONS.contains(&section) && BUCKETS.contains(&bucket) && valid_batch(batch))
}
pub(super) fn recommendation(body: &Value) -> (&str, &str, &str) {
    let get = |name: &str| body[name].as_str().unwrap_or("");
    let r = (get("recSection"), get("recBucket"), get("recBatch"));
    if valid_rec(r.0, r.1, r.2) {
        r
    } else {
        ("", "", "")
    }
}
fn clean(v: &str) -> bool {
    !v.trim().is_empty()
        && !v.trim_start().starts_with(['/', '~'])
        && !v.contains("://")
        && !v.contains('\\')
        && v.len() <= 192
        && !v.chars().any(char::is_control)
}
fn nonnegative(v: &str) -> Option<i64> {
    v.parse::<i64>()
        .ok()
        .filter(|n| *n >= 0 && *n <= 253402300799 && n.to_string() == v)
}
pub(in crate::sources::store) fn valid_edit(key: &str, value: &str) -> bool {
    if key.starts_with("dna:") {
        return adaptive::valid(key, value);
    }
    if key.starts_with("sound:") {
        return sonic::valid(key, value);
    }
    if key.starts_with("deep:") {
        return corrections::valid(key, value);
    }
    if key == "radio:mode" {
        return Store::valid_radio_mode(value);
    }
    if key.len() > 240 {
        return false;
    }
    if let Some(f) = key.strip_prefix("mute:") {
        return matches!(value, "0" | "1")
            && f.split_once(':')
                .is_some_and(|(dim, label)| DIMENSIONS.contains(&dim) && clean(label));
    }
    if let Some(s) = key.strip_prefix("clear:") {
        return nonnegative(s)
            .zip(nonnegative(value))
            .is_some_and(|(to, from)| from <= to);
    }
    if let Some(hash) = key.strip_prefix("seen:") {
        return hash.len() == 64 && hash.bytes().all(|c| c.is_ascii_hexdigit()) && nonnegative(value).is_some();
    }
    false
}

pub(super) fn offset(body: &Value, at: i64) -> i64 {
    body["utcOffset"]
        .as_i64()
        .filter(|o| (-720..=840).contains(o))
        .unwrap_or_else(|| {
            chrono::DateTime::from_timestamp(at, 0)
                .map(|d| d.with_timezone(&chrono::Local).offset().local_minus_utc() as i64 / 60)
                .unwrap_or(0)
        })
}
fn period(ts: i64) -> usize {
    match ts.rem_euclid(DAY) / 3600 {
        5..=8 => 0,
        9..=12 => 1,
        13..=17 => 2,
        18..=21 => 3,
        _ => 4,
    }
}
fn weekend(ts: i64) -> bool {
    (ts.div_euclid(DAY) + 3).rem_euclid(7) >= 5
}

#[derive(Default, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Snapshot {
    // Use a fixed vocabulary so peer data cannot smuggle arbitrary metadata.
    labels: [String; 10],
    key: String,
    offset: i64,
}
pub(in crate::sources::store) fn valid_meta(raw: &str) -> bool {
    raw.is_empty()
        || (raw.len() <= 4096
            && serde_json::from_str::<Snapshot>(raw).is_ok_and(|s| {
                s.key.len() == 64
                    && s.key.bytes().all(|c| c.is_ascii_hexdigit())
                    && (-720..=840).contains(&s.offset)
                    && s.labels.iter().all(|v| v.is_empty() || clean(v))
            }))
}

fn label(s: &str) -> String {
    let text = s.trim();
    if matches!(
        text.to_ascii_lowercase().as_str(),
        "" | "unknown"
            | "unknown album"
            | "unknown artist"
            | "various artists"
            | "群星"
            | "未知"
            | "未知歌手"
            | "未知专辑"
            | "未知艺术家"
            | "其它"
            | "其他"
            | "none"
    ) {
        return String::new();
    }
    if text.starts_with(['/', '~']) || text.contains("://") || text.contains('\\') {
        return String::new();
    }
    text.chars()
        .filter(|c| !c.is_control())
        .scan(0, |n, c| {
            *n += c.len_utf8();
            (*n <= 192).then_some(c)
        })
        .collect::<String>()
        .trim()
        .to_string()
}

fn decade(year: &str) -> String {
    year.get(..4)
        .and_then(|y| y.parse::<u16>().ok())
        .filter(|y| (1000..=2100).contains(y))
        .map(|y| format!("{} 年代", y / 10 * 10))
        .unwrap_or_default()
}
fn version_language(title: &str, album: &str, lang: &str) -> (String, String) {
    let text = format!("{title} {album}").to_lowercase();
    let words: Vec<_> = text.split(|c: char| !c.is_alphanumeric()).collect();
    let has = |term: &str| words.contains(&term);
    let version = if text.contains("演唱会") || text.contains("演唱會") {
        "演唱会"
    } else if has("live") || has("concert") || text.contains("现场") || text.contains("現場") {
        "现场版"
    } else if text.contains("remaster") || text.contains("重制") || text.contains("重製") {
        "重制版"
    } else if has("remix") || text.contains("混音") {
        "混音版"
    } else if has("acoustic") || has("unplugged") || text.contains("不插电") {
        "不插电"
    } else if has("studio") || text.contains("录音室") {
        "录音室版"
    } else {
        ""
    };
    let lang = match lang.trim().to_ascii_lowercase().as_str() {
        "yue" | "cantonese" | "粤语" | "粵語" => "粤语",
        "zh-cn" | "cmn" | "mandarin" | "国语" | "國語" | "普通话" => "国语",
        "zh" | "chi" | "zho" | "chinese" => "中文",
        "en" | "eng" | "english" => "英语",
        "ja" | "jpn" | "japanese" => "日语",
        "ko" | "kor" | "korean" => "韩语",
        _ if text.contains("粤语") || text.contains("粵語") || has("cantonese") => "粤语",
        _ if text.contains("国语版") || text.contains("國語版") || has("mandarin") => "国语",
        _ if text.contains("英文版") || text.contains("英语版") => "英语",
        _ if text.contains("日语版") || text.contains("日文版") => "日语",
        _ => lang,
    };
    (version.to_string(), label(lang))
}
fn key(title: &str, artist: &str, album: &str) -> String {
    util::sha256_hex(format!(
        "{}\n{}\n{}",
        title.trim().to_lowercase(),
        artist.trim().to_lowercase(),
        album.trim().to_lowercase()
    ))
}
fn labels(t: &mirror::MTrack, language: &str, performer: &str) -> [String; 10] {
    let (v, l) = version_language(&t.title, &t.album, language);
    let a = label(if t.artist.is_empty() {
        &t.album_artist
    } else {
        &t.artist
    });
    let solo = if !performer.is_empty() {
        label(performer)
    } else if t.classical == 1 && t.artist != t.composer && t.artist != t.conductor && t.artist != t.ensemble {
        a.clone()
    } else {
        String::new()
    };
    [
        a,
        label(&t.album),
        label(&mirror::heur::canonical_genre(&t.genre)),
        decade(&t.year),
        l,
        v,
        label(&t.composer),
        label(&t.conductor),
        solo,
        label(&t.ensemble),
    ]
}
pub(super) fn metadata(meta: &Value, body: &Value, at: i64) -> String {
    let field = |k| util::st(meta, k);
    let t = mirror::MTrack {
        title: field("title"),
        artist: field("artist"),
        album: field("album"),
        album_artist: field("albumArtist"),
        genre: field("genre"),
        composer: field("composer"),
        year: field("year"),
        conductor: field("conductor"),
        ensemble: util::or(field("ensemble"), &field("orchestra")),
        classical: i64::from(util::b(meta, "classical")),
        ..Default::default()
    };
    let snap = Snapshot {
        labels: labels(
            &t,
            &util::or(field("language"), &field("lang")),
            &util::or(field("performer"), &field("soloist")),
        ),
        key: key(&t.title, &t.artist, &t.album),
        offset: offset(body, at),
    };
    serde_json::to_string(&snap).unwrap_or_default()
}

// Portable volume upgrades run once. Never attribute a replaced file's new tags
// to its old play, and only bring across the fields needed by the model.
pub(in crate::sources::store) fn install(db: &Connection) -> rusqlite::Result<()> {
    let tx = db.unchecked_transaction()?;
    if !tx.query_row(
        "SELECT EXISTS(SELECT 1 FROM pragma_table_info('user_tuning') WHERE name='smart_mix')",
        [],
        |r| r.get::<_, bool>(0),
    )? {
        tx.execute_batch("ALTER TABLE user_tuning ADD COLUMN smart_mix INTEGER NOT NULL DEFAULT 0")?;
    }
    for col in ["end_reason", "rec_section", "rec_bucket", "rec_batch", "learn_meta"] {
        if !tx.query_row(
            "SELECT EXISTS(SELECT 1 FROM pragma_table_info('play_events') WHERE name=?)",
            [col],
            |r| r.get::<_, bool>(0),
        )? {
            tx.execute_batch(&format!(
                "ALTER TABLE play_events ADD COLUMN {col} TEXT NOT NULL DEFAULT ''"
            ))?;
        }
    }
    tx.execute_batch(
        "CREATE INDEX IF NOT EXISTS idx_missing_snapshots ON play_events(id) WHERE learn_meta='' AND track_id<0",
    )?;
    {
        let mut query=tx.prepare("SELECT p.id,p.title,p.artist,p.album,p.genre,p.composer,p.played_at,s.meta_json
            FROM play_events p LEFT JOIN source_tracks s ON p.track_id=s.id WHERE p.learn_meta='' AND p.track_id<0 AND p.id>? ORDER BY p.id LIMIT 128")?;
        let mut update = tx.prepare("UPDATE play_events SET learn_meta=? WHERE id=?")?;
        let mut cursor = 0;
        loop {
            let mut rows = query.query([cursor])?;
            let mut page = Vec::new();
            while let Some(row) = rows.next()? {
                let mut raw = row
                    .get::<_, Option<String>>(7)?
                    .map(|s| Value::Object(parse_meta(&s)))
                    .unwrap_or_else(|| json!({}));
                let title = row.get::<_, String>(1)?;
                let artist = row.get::<_, String>(2)?;
                let album = row.get::<_, String>(3)?;
                if title != util::st(&raw, "title")
                    || artist != util::st(&raw, "artist")
                    || album != util::st(&raw, "album")
                {
                    raw = json!({"title":title,"artist":artist,"album":album,"genre":row.get::<_,String>(4)?,"composer":row.get::<_,String>(5)?});
                }
                cursor = row.get(0)?;
                page.push((cursor, metadata(&raw, &Value::Null, row.get(6)?)));
            }
            drop(rows);
            if page.is_empty() {
                break;
            }
            for (id, snapshot) in page {
                update.execute(params![snapshot, id])?;
            }
        }
    }
    tx.commit()
}

pub(super) fn save(db: &Connection, user: &str, subject: &str, value: &str) -> rusqlite::Result<usize> {
    db.execute("INSERT INTO user_learning(username,subject,value,updated_at) VALUES(?,?,?,?)
        ON CONFLICT(username,subject) DO UPDATE SET value=excluded.value,updated_at=MAX(updated_at+1,excluded.updated_at)
        WHERE user_learning.value!=excluded.value",params![user,subject,value,util::now_ms()])
}

impl Store {
    pub(crate) fn carry_recommendation(source: &Value, track: &mut Value) {
        if let Some(obj) = track.as_object_mut() {
            for field in ["recSection", "recBucket", "recBatch"] {
                obj.remove(field);
            }
        }
        let (s, b, id) = recommendation(source);
        if !s.is_empty() && util::i(track, "id", 0) < 0 {
            track["recSection"] = json!(s);
            track["recBucket"] = json!(b);
            track["recBatch"] = json!(id);
        }
    }
    pub(crate) fn personal_seen(&self, username: &str, body: &Value) -> ApiResult<Value> {
        let user = username.trim().to_lowercase();
        if !crate::auth::NAME_RE.is_match(&user) {
            return util::fail(401, "请登录");
        }
        if (!SECTIONS.contains(&util::st(body, "section").as_str())
            && !matches!(
                body["section"].as_str(),
                Some("soundGems" | "potential" | "missed" | "years" | "newVoices" | "secondChance" | "dnaGroup")
            ))
            || !valid_batch(&util::st(body, "batchId"))
        {
            return util::fail(400, "推荐批次无效");
        }
        let ids = body["ids"]
            .as_array()
            .filter(|v| !v.is_empty() && v.len() <= 30)
            .ok_or_else(|| ApiError::bad("推荐曲目无效"))?;
        let Some(catalog) = self.mirror_entry() else {
            return Ok(json!({"ok":true,"recorded":0}));
        };
        let now = util::now_secs();
        let mut db = self.db();
        let tx = db.transaction()?;
        if tuning::learning_paused(&tx, &user, now)? {
            return Ok(json!({"ok":true,"recorded":0}));
        }
        let mut count = 0;
        let mut put=tx.prepare("INSERT INTO user_learning(username,subject,value,updated_at) VALUES(?,?,?,?)
            ON CONFLICT(username,subject) DO UPDATE SET value=excluded.value,updated_at=MAX(updated_at+1,excluded.updated_at)
            WHERE CAST(user_learning.value AS INTEGER) <= ?")?;
        for id in ids {
            let Some(t) = id.as_i64().filter(|&n| n < 0).and_then(|n| catalog.track(n)) else {
                continue;
            };
            let subject = format!("seen:{}", key(&t.title, &t.artist, &t.album));
            count += put.execute(params![user, subject, now.to_string(), util::now_ms(), now - 3600])?;
        }
        drop(put);
        tx.commit()?;
        Ok(json!({"ok":true,"recorded":count}))
    }
}

impl Store {
    pub(crate) fn personal_profile(&self, username: &str, body: &Value) -> ApiResult<Value> {
        let user = username.trim().to_lowercase();
        if !crate::auth::NAME_RE.is_match(&user) {
            return util::fail(401, "请登录");
        }
        let edit = util::st(body, "edit");
        let now = util::now_secs();
        if edit == "dna" {
            let model = Model::load(
                self,
                &user,
                now,
                body,
                &self.tuning(&user)?,
                &self.preferences(&user)?,
                false,
            )?;
            if !model.dna.has_group(&util::st(body, "dnaKey")) {
                return util::fail(400, "音乐组合已变化，请刷新后再试");
            }
        }
        if !edit.is_empty() {
            let mut db = self.db();
            let tx = db.transaction()?;
            match edit.as_str() {
                "dna" | "undoDna" | "dnaAdaptive" | "dnaExploration" => adaptive::edit(&tx, &user, body)?,
                "sound" | "transition" | "undoSound" => sonic::edit(self, &tx, &user, body)?,
                "deep" | "scene" | "undoDeep" => corrections::edit(self, &tx, &user, body, now)?,
                "mute" | "unmute" => {
                    let dim = util::st(body, "dimension");
                    let name = util::st(body, "name");
                    let subject = format!("mute:{dim}:{name}");
                    if !valid_edit(&subject, "1") {
                        return util::fail(400, "画像维度或名称无效");
                    }
                    save(&tx, &user, &subject, if edit == "mute" { "1" } else { "0" })?;
                }
                "clearWeek" | "reset" => {
                    // Keep a time boundary, not a delete. Delayed reports and
                    // linked peers cannot reintroduce a forgotten interval.
                    let from = if edit == "reset" { 0 } else { now - 7 * DAY };
                    let subject = format!("clear:{now}");
                    let before = tx
                        .query_row(
                            "SELECT CAST(value AS INTEGER) FROM user_learning WHERE username=? AND subject=?",
                            params![user, subject],
                            |r| r.get::<_, i64>(0),
                        )
                        .optional()?;
                    save(&tx, &user, &subject, &before.unwrap_or(from).min(from).to_string())?;
                    if edit == "reset" {
                        tx.execute("UPDATE user_learning SET value='0',updated_at=MAX(updated_at+1,?) WHERE username=? AND subject LIKE 'mute:%' AND value='1'",
                           params![util::now_ms(),user])?;
                    }
                }
                _ => return util::fail(400, "未知画像操作"),
            }
            tx.commit()?;
            self.personal_changed(&user);
        }
        let tuning = self.tuning(&user)?;
        let prefs = self.preferences(&user)?;
        let model = Model::load(self, &user, now, body, &tuning, &prefs, true)?;
        Ok(
            json!({"ok":true,"learningSupported":true,"tuning":tuning,"profile":model.render(self,&prefs),
         "dnaSupported":true,"dna":model.dna.render(),"deepSupported":true,"deep":model.deep_json(),"soundSupported":true,"sound":model.sound.summary(true),
         "effectiveMix":model.mix_json(&tuning),"personalRevision":self.personal_revision(&user)}),
        )
    }
}
