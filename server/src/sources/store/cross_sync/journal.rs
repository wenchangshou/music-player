//! A coalescing, per-account outbox. Temporary triggers belong to the only
//! writer connection and see the same transaction as the original edit.
//! The durable rows contain pointers and clocks, not copies of every track.
use super::*;

pub(in crate::sources::store) fn install(db: &Connection) -> rusqlite::Result<()> {
    db.execute_batch(
        "
    CREATE TABLE IF NOT EXISTS ps_links(
        username TEXT PRIMARY KEY, home INTEGER NOT NULL, secret TEXT NOT NULL, origin TEXT NOT NULL,
        sent INTEGER NOT NULL DEFAULT 0, received INTEGER NOT NULL DEFAULT 0,
        last_sync INTEGER NOT NULL DEFAULT 0, error TEXT NOT NULL DEFAULT '', remote_pending INTEGER NOT NULL DEFAULT 0);
    CREATE TABLE IF NOT EXISTS ps_invites(
        username TEXT PRIMARY KEY, digest TEXT NOT NULL, expires INTEGER NOT NULL, attempts INTEGER NOT NULL DEFAULT 0);
    CREATE TABLE IF NOT EXISTS ps_revoke(secret TEXT PRIMARY KEY, username TEXT NOT NULL, origin TEXT NOT NULL);
    CREATE TABLE IF NOT EXISTS ps_log(
        seq INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT NOT NULL, kind TEXT NOT NULL, subject TEXT NOT NULL,
        stamp INTEGER NOT NULL, incoming INTEGER NOT NULL, UNIQUE(username,kind,subject));
    CREATE INDEX IF NOT EXISTS ps_out ON ps_log(username,incoming,seq);
    CREATE TABLE IF NOT EXISTS ps_pending(
        username TEXT NOT NULL, kind TEXT NOT NULL, ref TEXT NOT NULL, payload TEXT NOT NULL, attempted TEXT NOT NULL,
        PRIMARY KEY(username,kind,ref));
    CREATE TABLE IF NOT EXISTS ps_deferred(
        username TEXT NOT NULL, kind TEXT NOT NULL, subject TEXT NOT NULL, attempted TEXT NOT NULL,
        PRIMARY KEY(username,kind,subject));
    CREATE TABLE IF NOT EXISTS ps_refs(
        username TEXT NOT NULL, track_id INTEGER NOT NULL, metadata TEXT NOT NULL, PRIMARY KEY(username,track_id));
    CREATE TABLE IF NOT EXISTS ps_learning_ack(
        username TEXT PRIMARY KEY, confirmed INTEGER NOT NULL);
    CREATE TABLE IF NOT EXISTS ps_radio_ack(
        username TEXT PRIMARY KEY, confirmed INTEGER NOT NULL);
    CREATE TABLE IF NOT EXISTS ps_deep_ack(
        username TEXT PRIMARY KEY, confirmed INTEGER NOT NULL);
    CREATE TABLE IF NOT EXISTS ps_sound_ack(
        username TEXT PRIMARY KEY, confirmed INTEGER NOT NULL);
    CREATE TABLE IF NOT EXISTS ps_feature_cursor(
        username TEXT PRIMARY KEY, sent INTEGER NOT NULL, received INTEGER NOT NULL);
    CREATE TABLE IF NOT EXISTS ps_dna_ack(
        username TEXT PRIMARY KEY, confirmed INTEGER NOT NULL);
    CREATE TABLE IF NOT EXISTS ps_dna_cursor(
        username TEXT PRIMARY KEY, sent INTEGER NOT NULL, received INTEGER NOT NULL);
    -- An older binary can also unlink/rebind after a rollback. Keep its
    -- DELETE FROM ps_links from leaving a valid-looking feature handshake.
    CREATE TRIGGER IF NOT EXISTS ps_sound_unlink AFTER DELETE ON ps_links
    BEGIN
      DELETE FROM ps_sound_ack WHERE username=OLD.username;
      DELETE FROM ps_feature_cursor WHERE username=OLD.username;
    END;
    CREATE TRIGGER IF NOT EXISTS ps_dna_unlink AFTER DELETE ON ps_links
    BEGIN
      DELETE FROM ps_dna_ack WHERE username=OLD.username;
      DELETE FROM ps_dna_cursor WHERE username=OLD.username;
    END;
    CREATE TEMP TABLE IF NOT EXISTS ps_applying (username TEXT PRIMARY KEY);",
    )?;
    // The triggers only journal linked accounts. A tombstone is read as an
    // absent source row. Repeated checkpoints supersede earlier unsent ones.
    for (table, kind, key) in [
        ("user_favorites", "'affinity'", "track_id"),
        ("user_archive_only", "'affinity'", "track_id"),
        (
            "user_music_feedback",
            "CASE @.kind WHEN 'disliked' THEN 'affinity' WHEN 'similar' THEN 'affinity' ELSE @.kind END",
            "subject",
        ),
        ("user_tuning", "'tuning'", "username"),
        ("user_tuning", "'smartMix'", "username"),
        ("user_learning", "'learning'", "subject"),
        ("user_learning_pauses", "'pause'", "started_at"),
        ("play_events", "'play'", "id"),
    ] {
        for op in ["INSERT", "UPDATE", "DELETE"] {
            // Learning corrections and resets are retained as tombstones.
            if matches!(table, "play_events" | "user_learning") && op == "DELETE" {
                continue;
            }
            let row = if op == "DELETE" { "OLD" } else { "NEW" };
            let kind = kind.replace('@', row);
            // Pausing only increments the client revision. Publishing a stale
            // mix in that transaction could revert an unrelated offline edit.
            let trigger = if kind == "'smartMix'" { "smart_mix" } else { table };
            let changed = match (trigger, op) {
                // Keep smart_mix on its own clock: an older client editing only
                // the three manual ratios cannot overwrite an offline toggle.
                ("smart_mix", "INSERT") => "AND NEW.smart_mix<>0",
                ("smart_mix", "UPDATE") => "AND OLD.smart_mix<>NEW.smart_mix",
                ("user_tuning", "UPDATE") => {
                    "AND (OLD.familiar,OLD.rediscover,OLD.explore,OLD.taste,OLD.fatigue)
                    IS NOT (NEW.familiar,NEW.rediscover,NEW.explore,NEW.taste,NEW.fatigue)"
                }
                ("user_tuning", "INSERT") => {
                    "AND (NEW.familiar,NEW.rediscover,NEW.explore,NEW.taste,NEW.fatigue)
                    IS NOT (60,20,20,'balanced','balanced')"
                }
                _ => "",
            };
            let stamp = if table == "user_learning" {
                "NEW.updated_at"
            } else {
                "CAST(unixepoch('subsec')*1000 AS INTEGER)"
            };
            let sql = format!(
                "CREATE TEMP TRIGGER IF NOT EXISTS ps_{trigger}_{op} AFTER {op} ON main.{table}
              WHEN EXISTS(SELECT 1 FROM ps_links WHERE username={row}.username)
               {changed}
               AND NOT EXISTS(SELECT 1 FROM ps_applying WHERE username={row}.username)
              BEGIN
                INSERT INTO ps_log(username,kind,subject,stamp,incoming)
                  VALUES({row}.username,{kind},CAST({row}.{key} AS TEXT),{stamp},0)
                ON CONFLICT(username,kind,subject) DO UPDATE SET
                  seq=excluded.seq,stamp=MAX(stamp+1,excluded.stamp),incoming=0;
              END;"
            );
            db.execute_batch(&sql)?;
        }
    }
    Ok(())
}

// Seed once inside the binding transaction. A missing old favorite is not
// evidence of an unlike. Earlier clients did not timestamp mix changes.
pub(super) fn seed(db: &Connection, user: &str) -> rusqlite::Result<()> {
    for (kind, key, stamp, source, filter) in [
        (
            "tuning",
            "username",
            "1",
            "user_tuning",
            "(familiar,rediscover,explore,taste,fatigue) IS NOT (60,20,20,'balanced','balanced')",
        ),
        ("smartMix", "username", "1", "user_tuning", "smart_mix<>0"),
        (
            "learning",
            "subject",
            "updated_at",
            "user_learning",
            "subject NOT GLOB 'sound:play:*' AND subject NOT GLOB 'dna:play:*' AND subject NOT GLOB 'dna:evidence:*'",
        ),
        ("pause", "started_at", "started_at*1000", "user_learning_pauses", "1"),
        (
            "preferredVersion",
            "subject",
            "value",
            "user_music_feedback",
            "kind='preferredVersion'",
        ),
        ("affinity", "track_id", "created_at*1000", "user_favorites", "1"),
        ("affinity", "track_id", "created_at*1000", "user_archive_only", "1"),
        (
            "affinity",
            "subject",
            "1",
            "user_music_feedback",
            "kind IN ('disliked','similar')",
        ),
        ("snooze", "subject", "1", "user_music_feedback", "kind='snooze'"),
        ("artist", "subject", "1", "user_music_feedback", "kind='artist'"),
        (
            "play",
            "id",
            "played_at*1000",
            "play_events",
            "played_ms>=3000 OR (played_ms>0 AND end_reason='skip')",
        ),
        // Seed potentially numerous per-play snapshots behind existing
        // preferences and playback. Old peers can consume their usual rows first.
        (
            "learning",
            "subject",
            "updated_at",
            "user_learning",
            "subject GLOB 'sound:play:*'",
        ),
        (
            "learning",
            "subject",
            "updated_at",
            "user_learning",
            "subject GLOB 'dna:play:*' OR subject GLOB 'dna:evidence:*'",
        ),
    ] {
        db.execute(
            &format!(
                "INSERT OR IGNORE INTO ps_log(username,kind,subject,stamp,incoming)
          SELECT username,'{kind}',CAST({key} AS TEXT),max(1,{stamp}),0 FROM {source} WHERE username=? AND ({filter})"
            ),
            [user],
        )?;
    }
    Ok(())
}

// A previous release advances the normal cursor without acknowledging
// fields it did not understand. Only requeue affected local rows on upgrade.
// Keeping the original stamp preserves ordering across retries.
pub(super) fn confirm_extensions(
    db: &Connection,
    user: &str,
    link: &Link,
    ack: i64,
    page: &Page,
) -> rusqlite::Result<bool> {
    let learning = confirm(
        db,
        user,
        link,
        ack,
        page.offers_learning(),
        "ps_learning_ack",
        "kind IN ('play','smartMix','learning')",
    )?;
    let radio = confirm(
        db,
        user,
        link,
        ack,
        page.offers_radio(),
        "ps_radio_ack",
        "((kind='learning' AND subject='radio:mode') OR (kind='play' AND EXISTS(
           SELECT 1 FROM play_events p WHERE p.id=CAST(ps_log.subject AS INTEGER)
            AND p.username=ps_log.username AND p.rec_section='radio')))",
    )?;
    // Existing play rows already carry learning snapshots and UTC offsets.
    // Only resend the independent preferences, corrections and cancellations.
    let deep = confirm(
        db,
        user,
        link,
        ack,
        page.offers_deep(),
        "ps_deep_ack",
        "kind='learning' AND subject GLOB 'deep:*'",
    )?;
    let sound = confirm(
        db,
        user,
        link,
        ack,
        page.offers_sound(),
        "ps_sound_ack",
        "kind='learning' AND subject GLOB 'sound:*'",
    )?;
    let dna = confirm(
        db,
        user,
        link,
        ack,
        page.offers_dna(),
        "ps_dna_ack",
        "kind='learning' AND subject GLOB 'dna:*'",
    )?;
    Ok(learning || radio || deep || sound || dna)
}

fn confirm(
    db: &Connection,
    user: &str,
    link: &Link,
    ack: i64,
    supported: bool,
    table: &'static str,
    affected: &'static str,
) -> rusqlite::Result<bool> {
    if !supported {
        db.execute(&format!("DELETE FROM {table} WHERE username=?"), [user])?;
        return Ok(false);
    }
    let confirmed: Option<i64> = db
        .query_row(
            &format!("SELECT confirmed FROM {table} WHERE username=?"),
            [user],
            |r| r.get(0),
        )
        .optional()?;
    // Cloud learns the cursor for its last response only in the *next*
    // request. That response may already have gone to an older Home.
    let prior = if !link.home && confirmed.is_none() {
        ack
    } else {
        link.sent
    };
    let confirmed = confirmed.unwrap_or_default();
    let replay = if confirmed < prior {
        db.execute(
            &format!(
                "INSERT INTO ps_log(username,kind,subject,stamp,incoming)
             SELECT username,kind,subject,stamp,0 FROM ps_log
             WHERE username=? AND incoming=0 AND seq>? AND seq<=? AND {affected}
             ORDER BY seq ON CONFLICT(username,kind,subject) DO UPDATE SET seq=excluded.seq"
            ),
            params![user, confirmed, prior],
        )? > 0
    } else {
        false
    };
    db.execute(
        &format!(
            "INSERT INTO {table}(username,confirmed) VALUES(?,?)
         ON CONFLICT(username) DO UPDATE SET confirmed=max(confirmed,excluded.confirmed)"
        ),
        params![user, ack],
    )?;
    Ok(replay)
}

pub(in crate::sources::store) fn detach(db: &Connection, user: &str) -> rusqlite::Result<()> {
    db.execute(
        "INSERT OR IGNORE INTO ps_revoke(secret,username,origin)
               SELECT secret,username,origin FROM ps_links WHERE username=? AND home=1",
        [user],
    )?;
    for table in [
        "ps_links",
        "ps_invites",
        "ps_log",
        "ps_pending",
        "ps_deferred",
        "ps_refs",
        "ps_learning_ack",
        "ps_radio_ack",
        "ps_deep_ack",
        "ps_sound_ack",
        "ps_feature_cursor",
        "ps_dna_ack",
        "ps_dna_cursor",
    ] {
        db.execute(&format!("DELETE FROM {table} WHERE username=?"), [user])?;
    }
    Ok(())
}

impl Store {
    /// A portable backup can be restored on another host. Keep actual listening
    /// data, but never make an exported copy a second authorized sync worker.
    pub(crate) fn strip_personal_sync(db: &Connection) -> rusqlite::Result<()> {
        db.execute_batch(
            "PRAGMA secure_delete=ON;
            DROP TABLE IF EXISTS ps_links;
            DROP TABLE IF EXISTS ps_invites;
            DROP TABLE IF EXISTS ps_revoke;
            DROP TABLE IF EXISTS ps_pending;
            DROP TABLE IF EXISTS ps_log;
            DROP TABLE IF EXISTS ps_deferred;
            DROP TABLE IF EXISTS ps_refs;
            DROP TABLE IF EXISTS ps_learning_ack;
            DROP TABLE IF EXISTS ps_radio_ack;
            DROP TABLE IF EXISTS ps_deep_ack;
            DROP TABLE IF EXISTS ps_sound_ack;
            DROP TABLE IF EXISTS ps_feature_cursor;
            DROP TABLE IF EXISTS ps_dna_ack;
            DROP TABLE IF EXISTS ps_dna_cursor;",
        )
    }
}
