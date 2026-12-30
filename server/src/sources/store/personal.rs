//! Listening data is private to a player account. Never put it into the shared mirror.
use super::*;

pub(crate) const LIKES: &str = "♥ 我喜欢的音乐";
const DAY: i64 = 86_400;
const PREVIEW: usize = 30;

mod feedback;
pub(super) mod learning;
mod picks;
mod radio;
pub(crate) mod tuning;
use tuning::Tuning;
mod versions;
use feedback::Preferences;
pub(super) use picks::Catalog;
pub(super) use versions::IndexCache;

#[derive(Default)]
pub(super) struct Revision {
    change: i64,
    expires: i64,
}

#[derive(Default, Clone, Copy)]
struct Listening {
    last: i64,
    sequence: i64,
    // The raw history includes private listening. All learned signals, even
    // quick skips and recency penalties, must exclude those sessions.
    last_rated: i64,
    week_signal: i64,
    past_signal: i64,
    week_exposures: i64,
    half_year: i64,
    year_ago: i64,
    last_effective: i64,
    days: i64,
    month: i64,
    skips: i64,
    signal: i64,
    manual_days: i64,
    completions: i64,
    week_plays: i64,
    night_days: i64,
    active_days: i64,
    week_days: i64,
}

impl Listening {
    // Votes are capped by day first, then by age band. A long play history
    // cannot permanently drown out a change in taste.
    fn affinity(&self, tuning: &Tuning) -> i64 {
        let recent = self.signal.min(90) + self.week_signal.min(42);
        let long_term = self.past_signal.min(84)
            + self.active_days.min(12) * 2
            + self.manual_days.min(6) * 2
            + self.completions.min(6);
        match tuning.taste.as_str() {
            "recent" => recent + long_term / 6,
            "longTerm" => recent / 3 + long_term,
            _ => (recent * 2 + long_term) / 3,
        }
    }
}

// Selection and seek events have no listening time. Legacy clients sometimes reported
// an entire track at selection with an empty device. Those rows remain in history only.
const EFFECTIVE: &str = "intent <> 'paused' AND (play_id <> '' OR device <> '') AND played_ms >= 3000
    AND (played_ms >= MAX(30000,MIN(120000,(duration_ms+9)/10)) OR (duration_ms > 0 AND played_ms >= (duration_ms + 1) / 2))";

// The same effective-play gate is used by the SQL history and Rust profile.
// Longer recordings need up to two minutes, short interludes at least three seconds.
fn threshold(ms: i64) -> i64 {
    if ms <= 0 {
        30_000
    } else {
        ((ms + 9) / 10).clamp(30_000, 120_000).min((ms + 1) / 2).max(3000)
    }
}

impl Store {
    // Library revisions are shared, listening revisions must never reveal another
    // account's activity. A restart builds a fresh library revision as well.
    pub(crate) fn personal_revision(&self, username: &str) -> String {
        let current = {
            let mut revisions = self.personal_revisions.lock();
            let state = revisions.entry(username.trim().to_lowercase()).or_default();
            if state.expires > 0 && state.expires <= util::now_secs() {
                state.expires = 0;
                state.change = util::now_ms().max(state.change + 1);
            }
            state.change
        };
        format!(
            "{}-{}-{}-{}-{current}",
            self.dna_revision(),
            self.sound_revision(),
            self.files_revision.load(Ordering::SeqCst),
            // Refresh the rolling cooldown even if every device stays idle.
            chrono::Local::now().format("%Y-%m-%dT%H")
        )
    }

    pub(super) fn personal_changed(&self, user: &str) {
        let mut revisions = self.personal_revisions.lock();
        let previous = revisions.entry(user.to_string()).or_default();
        previous.change = util::now_ms().max(previous.change + 1);
    }

    // Before account-specific likes, only a single-account library has an
    // unambiguous owner. Import once, so an unlike survives a restart.
    pub(crate) fn import_legacy_likes(&self, users: &[String]) -> ApiResult<()> {
        let mut db = self.db();
        let tx = db.transaction()?;
        if tx.execute(
            "INSERT OR IGNORE INTO kv_store(key,value) VALUES('personal_likes_migrated_v1','1')",
            [],
        )? > 0
        {
            if let [user] = users {
                tx.execute(
                    "INSERT OR IGNORE INTO user_favorites(username,track_id,created_at)
                    SELECT ?1, id, 0 FROM source_tracks WHERE favorite=1 AND NOT EXISTS(
                        SELECT 1 FROM user_archive_only WHERE username=?1 AND track_id=source_tracks.id)",
                    [user],
                )?;
            }
        }
        tx.commit()?;
        Ok(())
    }

    pub(crate) fn record_listening(&self, username: &str, body: &Value) -> ApiResult<Value> {
        let user = username.trim().to_lowercase();
        let id = util::i(body, "trackId", util::i(body, "id", 0));
        let played = util::i(body, "playedMs", 0).clamp(0, DAY * 1000);
        let device = util::clip(&util::or(util::st(body, "device"), "client"), 64);
        let play_id = util::st(body, "playId");
        let intent = match body["intent"].as_str() {
            Some(s @ ("auto" | "manual" | "replay" | "search")) => s,
            _ => "",
        };
        let ended = body["ended"].as_bool().unwrap_or(false);
        if id == 0 || play_id.len() > 128 {
            return util::fail(400, "无效的播放记录");
        }
        let skip = !ended && id < 0 && !play_id.is_empty() && body["endReason"] == "skip";
        if played < 3000 && !(skip && played > 0) {
            return Ok(json!({"ok":true,"recorded":false}));
        }
        let now = util::now_secs();
        let at = util::i(body, "playedAt", now).clamp(1, now);
        let mut db = self.db();
        let tx = db.transaction()?;
        let rec = learning::recommendation(body);
        let read_event = |r: &rusqlite::Row<'_>| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?));
        let existing: Option<(i64, i64, i64, i64, bool, String)> = if !play_id.is_empty() {
            tx.query_row(
                "SELECT id,track_id,played_ms,duration_ms,ended,intent FROM play_events WHERE username=? AND play_id=? AND play_id<>''",
                params![user, play_id],
                read_event,
            )
            .optional()?
        } else {
            // Older clients without a session ID: scope their short retry window by account.
            tx.query_row(
                "SELECT id,track_id,played_ms,duration_ms,ended,intent FROM play_events WHERE username=? AND track_id=? AND device=? AND play_id=''
                AND played_at BETWEEN ? AND ? ORDER BY played_at DESC LIMIT 1",
                params![user, id, device, at - 90, at + 90],
                read_event,
            )
            .optional()?
        };
        let signal_changed;
        if let Some((row, track, previous, duration, was_ended, was_intent)) = existing {
            if track != id {
                return util::fail(409, "播放记录与曲目不匹配");
            }
            let threshold = threshold(duration);
            let finish_threshold = duration.saturating_mul(9).saturating_add(9) / 10;
            signal_changed = (previous < threshold && played >= threshold)
                || (previous < finish_threshold && played >= finish_threshold)
                || skip
                || (!was_ended && ended)
                || (was_intent.is_empty() && !intent.is_empty());
            tx.execute(
                "UPDATE play_events SET played_ms=MAX(played_ms,?),ended=MAX(ended,?),
                intent=CASE WHEN intent='' THEN ? ELSE intent END,
                end_reason=CASE WHEN ended OR ? THEN '' WHEN ? THEN 'skip' ELSE end_reason END,
                rec_section=CASE WHEN rec_section='' THEN ? ELSE rec_section END,
                rec_bucket=CASE WHEN rec_section='' THEN ? ELSE rec_bucket END,
                rec_batch=CASE WHEN rec_section='' THEN ? ELSE rec_batch END WHERE id=?",
                params![played, ended, intent, ended, skip, rec.0, rec.1, rec.2, row],
            )?;
        } else {
            signal_changed = true;
            // Resolve the state at the start of this play, including delayed
            // offline uploads. Subsequent checkpoints keep the initial decision.
            let intent = if id < 0 && tuning::learning_paused(&tx, &user, at)? {
                "paused"
            } else {
                intent
            };
            let meta = if id < 0 {
                let raw: Option<String> = tx
                    .query_row("SELECT meta_json FROM source_tracks WHERE id=?", [id], |r| r.get(0))
                    .optional()?;
                let Some(raw) = raw else {
                    return util::fail(404, "曲目已不在媒体库");
                };
                Value::Object(parse_meta(&raw))
            } else {
                body["track"].clone()
            };
            let duration = (util::f(&meta, "duration", 0.0) * 1000.0).round() as i64;
            let duration = if duration > 0 {
                duration
            } else {
                util::i(&meta, "durationMs", util::i(body, "durationMs", 0))
            }
            .clamp(0, DAY * 1000);
            let fmt = util::or(
                util::s(&meta, "audioFormat"),
                &util::or(util::s(&meta, "format"), &util::s(&meta, "qualityLabel")),
            );
            let snapshot = if id < 0 {
                learning::metadata(&meta, body, at)
            } else {
                String::new()
            };
            tx.execute("INSERT INTO play_events(track_id,title,artist,composer,album,genre,duration_ms,played_ms,sample_rate,bit_depth,fmt,device,username,played_at,play_id,intent,ended,end_reason,rec_section,rec_bucket,rec_batch,learn_meta)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", params![id,
                    util::clip(&util::s(&meta,"title"),180),util::clip(&util::s(&meta,"artist"),180),
                    util::clip(&util::s(&meta,"composer"),180),util::clip(&util::s(&meta,"album"),180),
                    util::clip(&util::s(&meta,"genre"),80),duration,played,util::i(&meta,"sampleRate",0),
                    util::i(&meta,"bitDepth",0),util::clip(&fmt.to_uppercase(),24),device,user,at,play_id,intent,ended,
                    if skip { "skip" } else { "" }, rec.0,rec.1,rec.2,snapshot])?;
            if id < 0 {
                // Retained for library administration and pre-existing backup tools only.
                tx.execute(
                    "INSERT INTO recent_plays(track_id, played_at) VALUES(?,?)
                    ON CONFLICT(track_id) DO UPDATE SET played_at=MAX(played_at,excluded.played_at)",
                    params![id, at],
                )?;
            }
        }
        if signal_changed {
            learning::capture(self, &tx, &user, id, &play_id)?;
        }
        tx.commit()?;
        if signal_changed && id < 0 {
            self.personal_changed(&user);
        }
        Ok(json!({"ok":true,"recorded":true}))
    }

    pub(crate) fn user_play_counts(&self, username: &str) -> ApiResult<HashMap<i64, i64>> {
        let db = self.read_db();
        let mut st = db.prepare(&format!(
            "SELECT track_id,COUNT(*) FROM play_events WHERE username=? AND track_id<0 AND {EFFECTIVE} GROUP BY track_id"
        ))?;
        let rows = st.query_map([username.trim().to_lowercase()], |r| Ok((r.get(0)?, r.get(1)?)))?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    pub(crate) fn user_last_plays(&self, username: &str) -> ApiResult<HashMap<i64, i64>> {
        let db = self.read_db();
        let mut st = db.prepare(&format!(
            "SELECT track_id,MAX(played_at) FROM play_events WHERE username=? AND track_id<0 AND {EFFECTIVE} GROUP BY track_id"
        ))?;
        let rows = st.query_map([username.trim().to_lowercase()], |r| Ok((r.get(0)?, r.get(1)?)))?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    pub(crate) fn user_recent(&self, username: &str, limit: i64) -> ApiResult<Vec<(i64, i64)>> {
        let db = self.read_db();
        let mut st = db.prepare(
            "SELECT track_id,MAX(played_at) AS last FROM play_events
            WHERE username=? AND track_id<0 AND played_ms>=3000 AND (play_id<>'' OR device<>'')
            GROUP BY track_id ORDER BY last DESC, MAX(id) DESC LIMIT ?",
        )?;
        let rows = st.query_map(params![username.trim().to_lowercase(), limit.clamp(1, 500)], |r| {
            Ok((r.get(0)?, r.get(1)?))
        })?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    pub(crate) fn recent_for_user(&self, username: &str, limit: i64) -> ApiResult<Vec<Value>> {
        let prefs = self.preferences(username)?;
        Ok(self
            .user_recent(username, limit)?
            .into_iter()
            .filter_map(|(id, _)| {
                let mut t = self.get_remote_track(id)?;
                prefs.decorate(&mut t);
                Some(t)
            })
            .collect())
    }

    fn listening_days(&self, username: &str, now: i64) -> ApiResult<HashMap<i64, Listening>> {
        // Each track gets at most one vote per calendar day, across all devices.
        let db = self.read_db();
        let mut stmt = db.prepare(&format!(
            "WITH history AS (
                SELECT id,track_id,played_at,play_id,device,played_ms,duration_ms,ended,end_reason,
                  CASE WHEN json_valid(learn_meta) THEN
                    CASE WHEN json_extract(learn_meta,'$.offset') BETWEEN -720 AND 840
                         THEN printf('%+d minutes',json_extract(learn_meta,'$.offset')) ELSE 'localtime' END
                    ELSE 'localtime' END AS local_offset,
                  CASE WHEN intent='paused' OR EXISTS (
                    SELECT 1 FROM user_learning x WHERE x.username=?1 AND x.subject='deep:ignore:'||play_id AND x.value!='0')
                  OR EXISTS (
                    SELECT 1 FROM user_learning l WHERE l.username=?1 AND l.subject >= 'clear:' AND l.subject < 'clear;'
                    AND played_at BETWEEN CAST(l.value AS INTEGER) AND CAST(substr(l.subject,7) AS INTEGER))
                  OR EXISTS (SELECT 1 FROM user_learning_pauses u WHERE u.username=?1 AND played_at>=u.started_at AND played_at<u.until)
                  THEN 'paused' ELSE intent END AS intent
                FROM play_events WHERE username=?1 AND track_id<0 AND (played_ms>=3000 OR end_reason='skip') AND (play_id<>'' OR device<>'')),
             events AS (SELECT id,track_id,played_at,play_id,intent,
                    date(played_at,'unixepoch',local_offset) AS day, strftime('%H',played_at,'unixepoch',local_offset) AS hour,
                    ({EFFECTIVE}) AS listened, CASE WHEN played_ms<30000 THEN end_reason ELSE '' END AS end_reason,
                    duration_ms>0 AND (played_ms*10 >= duration_ms*9 OR (ended AND played_ms*10>=duration_ms*8)) AS complete
                FROM history),
             days AS (SELECT track_id,day,MAX(id) AS seq,MAX(played_at) AS played_at,
                    MAX(played_at) FILTER(WHERE listened) AS effective_at,
                    MAX(played_at) FILTER(WHERE intent!='paused' AND (listened OR end_reason='skip')) AS rated_at,
                    MAX(listened) AS listened, MAX(listened AND intent!='auto') AS active,
                    MAX(end_reason='skip' AND intent!='paused' AND played_at BETWEEN ?3 AND ?2) AS finished,
                    MAX(listened * (CASE intent WHEN 'auto' THEN 1 WHEN 'manual' THEN 8
                        WHEN 'replay' THEN 11 WHEN 'search' THEN 11 ELSE 4 END + complete * CASE WHEN intent='auto' THEN 1 ELSE 3 END)) AS signal,
                    MAX(listened AND intent IN ('manual','search','replay')) AS manual,
                    MAX(listened AND complete AND intent!='auto') AS completed,
                    COUNT(*) FILTER(WHERE listened AND intent!='auto' AND played_at>=?3) AS repeats,
                    COUNT(*) FILTER(WHERE listened AND played_at>=?3) AS exposures,
                    MAX(listened AND intent!='auto' AND (hour>='22' OR hour<'05')) AS night
                FROM events GROUP BY track_id,day)
             SELECT track_id, MAX(played_at),COALESCE(MAX(effective_at),0),
                COUNT(*) FILTER(WHERE listened),
                COUNT(*) FILTER(WHERE listened AND day>=date(?2,'unixepoch','localtime','-29 days')),
                COUNT(*) FILTER(WHERE NOT listened AND finished), MAX(seq),
                SUM(CASE WHEN day>=date(?2,'unixepoch','localtime','-29 days') THEN signal ELSE 0 END),
                SUM(manual),SUM(completed),SUM(repeats),SUM(night),SUM(active),COUNT(*) FILTER(WHERE effective_at>=?3),
                COALESCE(MAX(rated_at),0), SUM(CASE WHEN effective_at>=?3 THEN signal ELSE 0 END),
                SUM(signal * CASE WHEN day>=date(?2,'unixepoch','localtime','-29 days') THEN 0
                    WHEN effective_at>=?2-90*86400 THEN 4 WHEN effective_at>=?2-365*86400 THEN 2 ELSE 1 END) / 4,
                SUM(exposures),
                COUNT(*) FILTER(WHERE active AND effective_at BETWEEN ?2-213*86400 AND ?2-153*86400),
                COUNT(*) FILTER(WHERE active AND effective_at BETWEEN ?2-410*86400 AND ?2-320*86400)
             FROM days GROUP BY track_id"
        ))?;
        let rows = stmt.query_map(params![username.trim().to_lowercase(), now, now - 7 * DAY], |r| {
            Ok((
                r.get(0)?,
                Listening {
                    last: r.get(1)?,
                    last_effective: r.get(2)?,
                    days: r.get(3)?,
                    month: r.get(4)?,
                    skips: r.get(5)?,
                    sequence: r.get(6)?,
                    signal: r.get(7)?,
                    manual_days: r.get(8)?,
                    completions: r.get(9)?,
                    week_plays: r.get(10)?,
                    night_days: r.get(11)?,
                    active_days: r.get(12)?,
                    week_days: r.get(13)?,
                    last_rated: r.get(14)?,
                    week_signal: r.get(15)?,
                    past_signal: r.get(16)?,
                    week_exposures: r.get(17)?,
                    half_year: r.get(18)?,
                    year_ago: r.get(19)?,
                },
            ))
        })?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    pub(crate) fn personal_home(&self, username: &str, body: &Value) -> ApiResult<Value> {
        let revision = self.personal_revision(username);
        if util::st(body, "ifRevision") == revision && util::st(body, "section").is_empty() {
            return Ok(json!({"ok":true, "unchanged":true, "personalRevision":revision}));
        }
        let now = util::now_secs();
        let library = self.mirror_entry();
        let mut prefs = self.preferences(username)?;
        let available = |id: &i64| library.as_ref().is_some_and(|e| e.track(*id).is_some());
        prefs.favorites.retain(available);
        prefs.archive.retain(available);
        let mut history = self.listening_days(username, now)?;
        history.retain(|id, _| available(id));
        let tuning = self.tuning(username)?;
        let versions = match library.as_ref() {
            Some(e) => Arc::new(self.weighted_versions(e, &prefs, &history, &tuning)?),
            None => Arc::new(mirror::versions::VersionView::default()),
        };
        self.cache_search_versions(&username.trim().to_lowercase(), &revision, &versions);
        let model = learning::Model::load(self, username, now, body, &tuning, &prefs, false)?;
        let effective = model.effective(&tuning);
        let sound_filter = body["soundFilter"].as_str().unwrap_or("all");
        if !matches!(sound_filter, "all" | "artist" | "fresh" | "hifi") {
            return util::fail(400, "未知听感筛选");
        }
        let group = if body["section"] == "dnaGroup" {
            let k = util::st(body, "dnaKey");
            if !model.dna.has_group(&k) {
                return util::fail(400, "音乐组合已变化，请刷新后再试");
            }
            k
        } else {
            String::new()
        };
        let picks = self.personal_picks(
            library.as_ref(),
            &prefs,
            &history,
            now,
            &versions,
            &effective,
            &model,
            util::i(body, "seedId", 0),
            sound_filter,
            &group,
        )?;
        let batch = util::sha256_hex(format!(
            "{}:{}:{}:{}",
            revision,
            model.period_label(),
            model.hifi,
            util::i(body, "seedId", 0)
        ))[..24]
            .to_owned();
        let section = util::st(body, "section");
        let mut out = json!({"ok":true,"personalRevision":revision,"favoriteIds":prefs.favorites,"archiveIds":prefs.archive,"counts":{}});
        out["dnaSupported"] = json!(true);
        out["soundSupported"] = json!(true);
        out["sound"] = model.sound.summary(false);
        let seed_sound = model.sound.get(util::i(body, "seedId", 0));
        out["seedSound"] = json!(seed_sound.map(|v| v.render()));
        out["soundFallback"] = json!(seed_sound.is_none() && section == "fromTrack");
        out["tuning"] = json!(tuning);
        out["effectiveMix"] = model.mix_json(&tuning);
        out["learningSupported"] = json!(true);
        out["deepSupported"] = json!(true);
        out["scene"] = model.scene_json();
        out["learningResetVersion"] = json!(model.reset_version);
        out["radioSupported"] = json!(true);
        out["radio"] = self.radio_settings(username)?;
        out["batchId"] = json!(batch);
        out["personalSyncSupported"] = json!(true);
        prefs.feedback_json(&mut out);
        versions.snapshot(&mut out);
        for (&name, ids) in &picks.shelves {
            let render = |id: &i64| {
                let t = library.as_ref()?.track(*id)?;
                let mut v = Value::Object(to_remote_track(t, &library.as_ref()?.art_secret));
                let h = history.get(id).copied().unwrap_or_default();
                let reason = if name == "memories" {
                    picks.reason(name, *id, h, &prefs, now)
                } else if versions.preferred(*id) == *id
                    && !matches!(name, "recent" | "favorites" | "excluded" | "oldAlbums")
                {
                    "你偏爱的版本".to_string()
                } else {
                    picks.reason(name, *id, h, &prefs, now)
                };
                if !matches!(name, "favorites" | "recent" | "excluded") {
                    let key = versions.key(*id);
                    v["recSection"] = json!(match name {
                        "soundGems" | "missed" => "gems",
                        "potential" | "dnaGroup" => "forYou",
                        "years" => "memories",
                        "newVoices" => "fromTrack",
                        "secondChance" => "rediscover",
                        _ => name,
                    });
                    v["recBucket"] = json!(if picks.old.contains(&key) {
                        "rediscover"
                    } else if picks.known.contains(&key) {
                        "familiar"
                    } else {
                        "explore"
                    });
                    v["recBatch"] = json!(batch);
                }
                if let Some(d) = model.dna.get(*id) {
                    v["enhanced"] = d.render();
                }
                if let Some(measured) = model.sound.get(*id) {
                    v["sound"] = measured.render();
                }
                v["isLocal"] = json!(true);
                // Mobile can play a newly added track before its library delta arrives.
                // Explicit false keeps standard tracks with a conductor out of classical downloads.
                v["classical"] = json!(t.classical == 1);
                v["reason"] = json!(reason);
                v["listenDays"] = json!(h.month);
                v["lastPlayedAt"] = json!(h.last);
                prefs.decorate(&mut v);
                versions.decorate(&mut v);
                Some(v)
            };
            out["counts"][name] = json!(ids.len());
            out[name] = Value::Array(ids.iter().take(PREVIEW).filter_map(render).collect());
            if section == name {
                let offset = util::i(body, "offset", 0).max(0) as usize;
                let limit = util::i(body, "limit", PREVIEW as i64).clamp(1, 200) as usize;
                out["total"] = json!(ids.len());
                out["tracks"] = Value::Array(ids.iter().skip(offset).take(limit).filter_map(render).collect());
            }
        }
        if !section.is_empty() && out.get("total").is_none() {
            return util::fail(400, "未知的个人听音栏目");
        }
        Ok(out)
    }
}
