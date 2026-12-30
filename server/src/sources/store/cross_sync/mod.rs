//! A single, opt-in link per user. Home always dials out to an administrator-
//! configured origin. No local account password, cookie or device token crosses it.
use super::*;
use crate::auth::{Auth, NAME_RE};
use changes::{Merge, Page, PAGE};
use matching::Catalog;
use serde::{Deserialize, Serialize};
use std::io::Read;

mod changes;
mod features;
mod journal;
mod matching;
mod transport;
pub(super) use changes::pending_learning;
pub(super) use journal::{detach, install};

const DEFAULT_CLOUD: &str = "https://stream.5ifly.art";
struct Link {
    home: bool,
    secret: String,
    origin: String,
    sent: i64,
    received: i64,
    last_sync: i64,
    error: String,
    remote_pending: i64,
}
impl Link {
    fn get(db: &Connection, user: &str) -> rusqlite::Result<Option<Self>> {
        db.query_row(
            "SELECT home,secret,origin,sent,received,last_sync,error,remote_pending FROM ps_links WHERE username=?",
            [user],
            |r| {
                Ok(Self {
                    home: r.get(0)?,
                    secret: r.get(1)?,
                    origin: r.get(2)?,
                    sent: r.get(3)?,
                    received: r.get(4)?,
                    last_sync: r.get(5)?,
                    error: r.get(6)?,
                    remote_pending: r.get(7)?,
                })
            },
        )
        .optional()
    }
    fn create(db: &Connection, user: &str, home: bool, secret: &str, origin: &str) -> ApiResult<()> {
        if db.execute(
            "INSERT OR IGNORE INTO ps_links(username,home,secret,origin) VALUES(?,?,?,?)",
            params![user, home, secret, origin],
        )? == 0
        {
            return util::fail(409, "账号已绑定，请先解绑");
        }
        db.execute("DELETE FROM ps_invites WHERE username=?", [user])?;
        journal::seed(db, user)?;
        Ok(())
    }
}

pub(super) struct State {
    instance: String,
    catalog: Mutex<Option<(String, Arc<Catalog>)>>,
    active: Mutex<HashSet<String>>,
}
impl Default for State {
    fn default() -> Self {
        Self {
            instance: util::token_hex(16),
            catalog: Mutex::new(None),
            active: Mutex::new(HashSet::new()),
        }
    }
}

fn cloud_origin() -> ApiResult<String> {
    let base = std::env::var("LR_PERSONAL_SYNC_ORIGIN").unwrap_or_else(|_| DEFAULT_CLOUD.into());
    let bad = || ApiError::bad("服务器的跨服同步地址配置无效");
    let url = url::Url::parse(base.trim()).map_err(|_| bad())?;
    let local = matches!(url.host(),Some(url::Host::Ipv4(ip)) if ip.is_loopback())
        || matches!(url.host(),Some(url::Host::Ipv6(ip)) if ip.is_loopback());
    if !(url.scheme() == "https" || (local && url.scheme() == "http"))
        || url.host().is_none()
        || !url.username().is_empty()
        || url.password().is_some()
        || url.path() != "/"
        || url.query().is_some()
        || url.fragment().is_some()
    {
        return Err(bad());
    }
    Ok(url.origin().ascii_serialization())
}
fn need_permission(auth: &Auth, user: &str) -> ApiResult<()> {
    if !NAME_RE.is_match(user) || !auth.can_sync_library(user) {
        return util::fail(403, "账号不可用或没有曲库权限");
    }
    Ok(())
}
fn not_linked() -> ApiError {
    ApiError::new(401, "跨服授权已失效，请重新绑定")
}
fn invalid_code() -> ApiError {
    ApiError::bad("绑定码无效、已过期或两边账号不同")
}
fn digest(token: &str) -> String {
    util::sha256_hex(format!("personal-sync/v1/{token}"))
}
fn pending(db: &Connection, user: &str) -> rusqlite::Result<i64> {
    db.query_row(
        "SELECT (SELECT count(*) FROM ps_pending WHERE username=?1) + (SELECT count(*) FROM ps_deferred WHERE username=?1)",
        [user],
        |r| r.get(0),
    )
}
fn status(db: &Connection, user: &str) -> ApiResult<Value> {
    let link = Link::get(db, user)?;
    let mut out = json!({"ok":true,"username":user,"linked":false,"role":"unlinked",
      "canIssue":true,"canLink":true,"cloudOrigin":cloud_origin()?,"lastSync":0,"error":"","pending":0});
    if let Some(l) = link {
        out["role"] = json!(if l.home { "home" } else { "cloud" });
        out["linked"] = json!(true);
        out["canIssue"] = json!(false);
        out["canLink"] = json!(false);
        out["lastSync"] = json!(l.last_sync);
        out["error"] = json!(l.error);
        out["pending"] = json!(pending(db, user)?.saturating_add(l.remote_pending));
        out["cloudOrigin"] = json!(l.origin);
    }
    Ok(out)
}

fn issue(db: &Connection, user: &str) -> ApiResult<Value> {
    let mut out = status(db, user)?;
    if out["linked"] == true {
        return util::fail(409, "请先解除当前绑定");
    }
    const SYMBOLS: &[u8; 32] = b"ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    let code: String = util::random_bytes(12)
        .iter()
        .map(|&b| SYMBOLS[(b & 31) as usize] as char)
        .collect();
    let expires = util::now_secs() + 600;
    db.execute(
        "INSERT OR REPLACE INTO ps_invites(username,digest,expires) VALUES(?,?,?)",
        params![user, digest(&code), expires],
    )?;
    out["code"] = json!(code);
    out["expiresAt"] = json!(expires);
    Ok(out)
}

impl Store {
    fn exclusive<T>(&self, user: &str, f: impl FnOnce() -> ApiResult<T>) -> ApiResult<T> {
        if !self.cross_sync.active.lock().insert(user.to_string()) {
            return util::fail(409, "正在同步，请稍后刷新");
        }
        struct Release<'a>(&'a State, &'a str);
        impl Drop for Release<'_> {
            fn drop(&mut self) {
                self.0.active.lock().remove(self.1);
            }
        }
        let _release = Release(&self.cross_sync, user);
        f()
    }
    pub(crate) fn personal_sync_account(&self, auth: &Auth, username: &str, request: &Value) -> ApiResult<Value> {
        let user = &username.trim().to_lowercase();
        let expected = util::st(request, "expectedUsername").to_lowercase();
        if !expected.is_empty() && expected != *user {
            return util::fail(409, "当前账号已变化，请重新打开跨服同步");
        }
        let action = util::st(request, "action");
        if action == "status" {
            let mut info = status(&self.read_db(), user)?;
            if let Err(e) = need_permission(auth, user) {
                // The authenticated owner must still be able to revoke a link.
                if info["linked"] != true {
                    return Err(e);
                }
                info["pending"] = json!(0);
                info["error"] = json!("曲库权限已暂停，仍可解除绑定");
            }
            return Ok(info);
        }
        if action != "unlink" {
            need_permission(auth, user)?;
        }
        self.exclusive(user, || {
            match action.as_str() {
                "issue" => return issue(&self.db(), user),
                "link" => {
                    if Link::get(&self.read_db(), user)?.is_some() {
                        return util::fail(409, "请先解除当前绑定");
                    }
                    let code: String = util::st(request, "code")
                        .chars()
                        .filter(|c| !c.is_whitespace() && *c != '-')
                        .collect::<String>()
                        .to_ascii_uppercase();
                    if code.len() != 12 || !code.bytes().all(|b| b.is_ascii_alphanumeric()) {
                        return Err(invalid_code());
                    }
                    let secret = util::token_urlsafe(32);
                    let origin = cloud_origin()?;
                    let reply = transport::send(
                        &origin,
                        &secret,
                        user,
                        json!({"action":"claim","code":code,"instance":self.cross_sync.instance}),
                    )?;
                    if reply["linked"] != true || reply["username"] != user.as_str() {
                        return Err(invalid_code());
                    }
                    need_permission(auth, user)?;
                    let mut db = self.db();
                    let tx = db.transaction()?;
                    Link::create(&tx, user, true, &secret, &origin)?;
                    tx.commit()?;
                }
                "sync" => {}
                "unlink" => {
                    let mut db = self.db();
                    let tx = db.transaction()?;
                    detach(&tx, user)?;
                    tx.commit()?;
                    drop(db);
                    self.flush_revocations(Some(user));
                    return status(&self.read_db(), user);
                }
                _ => return util::fail(400, "未知跨服同步操作"),
            }
            self.sync_home(auth, user, 1)?;
            status(&self.read_db(), user)
        })
    }

    fn claim(&self, auth: &Auth, user: &str, token: &str, body: &Value) -> ApiResult<Value> {
        if body["instance"] == self.cross_sync.instance || util::st(body, "instance").len() != 32 {
            return util::fail(400, "请在 Home 输入云端生成的绑定码");
        }
        let mut db = self.db();
        let tx = db.transaction()?;
        let code = util::st(body, "code");
        let accepted = tx.execute(
            "DELETE FROM ps_invites WHERE username=? AND digest=? AND expires>? AND attempts<8",
            params![user, digest(&code), util::now_secs()],
        )? == 1;
        if !accepted {
            tx.execute(
                "UPDATE ps_invites SET attempts=attempts+1 WHERE username=? AND attempts<8",
                [user],
            )?;
            tx.commit()?;
            return Err(invalid_code());
        }
        need_permission(auth, user)?;
        Link::create(&tx, user, false, &digest(token), &cloud_origin()?)?;
        tx.commit()?;
        Ok(json!({"linked":true,"username":user}))
    }

    pub(crate) fn personal_sync_peer(&self, auth: &Auth, authorization: &str, body: &Value) -> ApiResult<Value> {
        let token = authorization
            .strip_prefix("Bearer ")
            .filter(|t| t.len() == 43 && t.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-'))
            .ok_or_else(not_linked)?;
        let user = util::st(body, "username");
        if !NAME_RE.is_match(&user) || body["protocol"] != 1 {
            return Err(not_linked());
        }
        let action = util::st(body, "action");
        if action == "claim" {
            return self.claim(auth, &user, token, body);
        }
        let hash = digest(token);
        self.exclusive(&user, || {
            let link = Link::get(&self.read_db(), &user)?
                .filter(|l| !l.home && l.secret == hash)
                .ok_or_else(not_linked)?;
            if action == "unlink" {
                let mut db = self.db();
                let tx = db.transaction()?;
                detach(&tx, &user)?;
                tx.commit()?;
                return Ok(json!({"ok":true}));
            }
            if action != "exchange" {
                return util::fail(400, "未知跨服请求");
            }
            need_permission(auth, &user)?;
            let after = body["after"]
                .as_i64()
                .filter(|v| *v >= 0)
                .ok_or_else(|| ApiError::bad("同步游标无效"))?;
            let mut req: Exchange =
                serde_json::from_value(body["data"].clone()).map_err(|_| ApiError::bad("同步数据格式错误"))?;
            req.restrict_features(auth, &user);
            let out = self.exchange(&user, &link, req, after)?;
            Ok(json!({"data":out}))
        })
    }
}

#[derive(Serialize, Deserialize, Default)]
struct Exchange {
    page: Page,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    features: Option<features::Features>,
    #[serde(default, rename = "dnaFeatures", skip_serializing_if = "Option::is_none")]
    dna_features: Option<features::Features>,
    pending: i64,
}

impl Exchange {
    fn restrict_features(&mut self, auth: &Auth, user: &str) {
        if !features::share(auth, user) {
            self.features = None;
            self.dna_features = None;
        }
    }

    // Each feature stream is optional during rollout. If present it can
    // acknowledge only the exact page just sent for that stream.
    fn valid_feature_ack(&self, sent: &Self) -> bool {
        [
            (&self.features, &sent.features),
            (&self.dna_features, &sent.dna_features),
        ]
        .into_iter()
        .all(|(reply, request)| {
            reply
                .as_ref()
                .is_none_or(|batch| request.as_ref().is_some_and(|out| batch.after == out.cursor))
        })
    }
}

impl Store {
    fn sync_catalog(&self) -> ApiResult<(String, Arc<Catalog>)> {
        let revision = format!(
            "{}:{}:{}",
            self.cross_sync.instance,
            self.files_revision.load(Ordering::SeqCst),
            self.mirror.revision(DEVICE_ID).unwrap_or_default()
        );
        let mut cache = self.cross_sync.catalog.lock();
        if let Some((cached, idx)) = cache.as_ref() {
            if *cached == revision {
                return Ok((revision, idx.clone()));
            }
        }
        let idx = Arc::new(Catalog::load(&self.read_db())?);
        *cache = Some((revision.clone(), idx.clone()));
        Ok((revision, idx))
    }

    fn outgoing(&self, user: &str, link: &Link, share_features: bool) -> ApiResult<Exchange> {
        let (revision, catalog) = self.sync_catalog()?;
        let mut db = self.db();
        let tx = db.transaction()?;
        let mut page = Page::read(&tx, user, link.sent, &catalog, &revision)?;
        let (features, dna_features) = if share_features {
            (
                Some(features::SOUND.offer(&tx, user, &mut page)?),
                Some(features::DNA.offer(&tx, user, &mut page)?),
            )
        } else {
            (None, None)
        };
        let count = pending(&tx, user)?;
        tx.commit()?;
        Ok(Exchange {
            page,
            features,
            dna_features,
            pending: count,
        })
    }

    // All incoming edits, pending matches and the acknowledged cursor are one
    // SQLite commit. The HTTP request is never made while holding a DB lock.
    fn exchange(&self, user: &str, link: &Link, input: Exchange, cursor: i64) -> ApiResult<Exchange> {
        if input.page.len() > PAGE
            || (input.features.is_some() && !input.page.offers_sound())
            || (input.dna_features.is_some() && !input.page.offers_dna())
            || input.page.cursor < 0
            || input.pending < 0
            || (link.home && input.page.cursor < link.received)
        {
            return util::fail(400, "跨服同步批次无效");
        }
        let (revision, catalog) = self.sync_catalog()?;
        let index = self.mirror_entry().map(|e| self.recording_index(&e)).transpose()?;
        let mut db = self.db();
        let tx = db.transaction()?;
        if !Link::get(&tx, user)?.is_some_and(|l| l.secret == link.secret && l.home == link.home) {
            return Err(not_linked());
        }
        tx.execute("INSERT INTO ps_applying VALUES(?)", [user])?;
        let mut merger = Merge {
            advanced: Vec::new(),
            db: &tx,
            user,
            home: link.home,
            catalog: &catalog,
            versions: index.as_deref(),
            revision: &revision,
        };
        let mut changed = merger.lessons(&input.page)?;
        let retry = {
            let mut q = tx.prepare("SELECT payload FROM ps_pending WHERE username=? AND attempted<>? LIMIT ?")?;
            let rows = q.query_map(params![user, revision, PAGE], |r| r.get::<_, String>(0))?;
            rows.collect::<rusqlite::Result<Vec<_>>>()?
        };
        for raw in retry {
            let change = serde_json::from_str(&raw).map_err(|_| ApiError::internal("待匹配记录损坏"))?;
            changed |= merger.apply(&change)?;
        }
        for c in &input.page.changes {
            changed |= merger.apply(c)?;
        }
        tx.execute("DELETE FROM ps_applying WHERE username=?", [user])?;
        // An UPDATE may advance an old checkpoint to a completed play or a
        // quick skip without changing the worker high-water mark. Only after
        // leaving receive mode may local evidence enter the outbound journal.
        for (id, play_id) in merger.advanced {
            super::personal::learning::capture(self, &tx, user, id, &play_id)?;
        }
        let replay = journal::confirm_extensions(&tx, user, link, cursor, &input.page)?;
        let mut page = if link.home {
            let mut local = Page::default();
            local.more = replay;
            local
        } else {
            Page::read(&tx, user, cursor, &catalog, &revision)?
        };
        let features = features::SOUND.exchange(&tx, user, link.home, input.features, &mut page)?;
        let dna_features = features::DNA.exchange(&tx, user, link.home, input.dna_features, &mut page)?;
        tx.execute(
            "UPDATE ps_links SET sent=?,received=?,last_sync=?,error='',remote_pending=? WHERE username=?",
            params![cursor, input.page.cursor, util::now_secs(), input.pending, user],
        )?;
        let count = pending(&tx, user)?;
        tx.commit()?;
        drop(db);
        if changed {
            self.personal_changed(user);
            self.tuning(user)?;
        }
        Ok(Exchange {
            page,
            features,
            dna_features,
            pending: count,
        })
    }
}

#[cfg(test)]
mod tests;
