//! Bounded, independent pages of measured recording features. One sequence
//! per analysis type and library. A received row never enters the outbox, even
//! after a restart, a new account pairing or a portable backup restore.
use super::*;

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Measurement {
    recording: String,
    value: String,
}

#[derive(Serialize, Deserialize, Default)]
#[serde(deny_unknown_fields)]
pub(super) struct Features {
    pub(super) cursor: i64,
    pub(super) after: i64,
    rows: Vec<Measurement>,
}

/// Only an administrator can publish into a cache shared by other listeners.
/// Both servers independently check their local account at the HTTP boundary.
pub(super) fn share(auth: &Auth, user: &str) -> bool {
    auth.get_user_role(user) == "admin"
}

// These fixed, server-owned names are the only SQL identifiers interpolated
// below. Never select a table or validator using a field from the peer.
pub(super) struct Channel {
    prefix: &'static str,
    cursors: &'static str,
    validate: fn(&str, &str) -> bool,
}
pub(super) const SOUND: Channel = Channel {
    prefix: "sound",
    cursors: "ps_feature_cursor",
    validate: sound::valid_feature,
};
pub(super) const DNA: Channel = Channel {
    prefix: "dna",
    cursors: "ps_dna_cursor",
    validate: dna::valid_feature,
};

impl Channel {
    fn read(&self, db: &Connection, sent: i64, received: i64, more: &mut bool) -> rusqlite::Result<Features> {
        let prefix = self.prefix;
        let mut q = db.prepare(&format!(
            "SELECT c.revision,s.recording,s.value FROM {prefix}_changes c
             JOIN {prefix}_features s USING(recording)
             WHERE c.revision>? AND s.local=1 ORDER BY c.revision LIMIT ?"
        ))?;
        let mut rows = q.query(params![sent, PAGE + 1])?;
        let mut out = Features {
            cursor: sent,
            after: received,
            rows: Vec::new(),
        };
        let mut remaining = PAGE;
        while let Some(r) = rows.next()? {
            if remaining == 0 {
                *more = true;
                return Ok(out);
            }
            remaining -= 1;
            out.cursor = r.get(0)?;
            let m = Measurement {
                recording: r.get(1)?,
                value: r.get(2)?,
            };
            // Omit a corrupt cache entry without trapping the peer on this page.
            if (self.validate)(&m.recording, &m.value) {
                out.rows.push(m);
            }
        }
        // Skip all trailing remote-only revisions once. This prevents a peer
        // with a remote-only library from rescanning the cache on every sync.
        out.cursor = db.query_row(
            &format!("SELECT max(?,revision) FROM {prefix}_control WHERE id=1"),
            [out.cursor],
            |r| r.get(0),
        )?;
        Ok(out)
    }

    fn position(&self, db: &Connection, user: &str) -> rusqlite::Result<Option<(i64, i64)>> {
        db.query_row(
            &format!("SELECT sent,received FROM {} WHERE username=?", self.cursors),
            [user],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()
    }

    pub(super) fn offer(&self, db: &Connection, user: &str, page: &mut Page) -> rusqlite::Result<Features> {
        // Probe with an empty page until Cloud has confirmed the extension and
        // the necessary permission. Older servers never see the library dump.
        match self.position(db, user)? {
            None => Ok(Features::default()),
            Some((sent, received)) => self.read(db, sent, received, &mut page.more),
        }
    }

    pub(super) fn exchange(
        &self,
        db: &Connection,
        user: &str,
        home: bool,
        input: Option<Features>,
        page: &mut Page,
    ) -> ApiResult<Option<Features>> {
        let cursors = self.cursors;
        let prefix = self.prefix;
        let Some(batch) = input else {
            // Rollback or lost privilege. Negotiate afresh if sharing resumes.
            db.execute(&format!("DELETE FROM {cursors} WHERE username=?"), [user])?;
            return Ok(None);
        };
        let mut keys = HashSet::new();
        if batch.cursor < 0
            || batch.after < 0
            || batch.rows.len() > PAGE
            || batch.rows.len() as i64 > batch.cursor
            || batch
                .rows
                .iter()
                .any(|m| !(self.validate)(&m.recording, &m.value) || !keys.insert(&m.recording))
        {
            return util::fail(400, "无效的听感分析数据");
        }
        let position = self.position(db, user)?;
        let (_, received) = position.unwrap_or_default();
        // Cloud may get the same request again after committing but before its
        // HTTP response reaches Home. Never apply an older page over a newer one.
        if batch.cursor > received {
            let mut put = db.prepare(&format!(
                "INSERT INTO {prefix}_features(recording,value,updated_at,local) VALUES(?,?,?,0)
             ON CONFLICT(recording) DO UPDATE SET value=excluded.value,updated_at=excluded.updated_at
             WHERE local=0 AND value<>excluded.value"
            ))?;
            let now = util::now_ms();
            for m in &batch.rows {
                put.execute(params![m.recording, m.value, now])?;
            }
        }
        db.execute(
            &format!(
                "INSERT INTO {cursors}(username,sent,received) VALUES(?,?,?)
         ON CONFLICT(username) DO UPDATE SET sent=excluded.sent,received=max(received,excluded.received)"
            ),
            params![user, batch.after, batch.cursor],
        )?;
        if home {
            // A full backlog can start in this same worker cycle after the probe.
            if position.is_none() {
                page.more |= db.query_row(
                    &format!("SELECT EXISTS(SELECT 1 FROM {prefix}_features WHERE local=1)"),
                    [],
                    |r| r.get::<_, bool>(0),
                )?;
            }
            Ok(None)
        } else {
            Ok(Some(self.read(db, batch.after, batch.cursor, &mut page.more)?))
        }
    }
}
