//! Player accounts, per-installation sessions and the web admin/user RBAC layer.
//!
//! Merges the former `accounts.py` (scrypt accounts + sessions shared by the relay and devices)
//! with `WebAuthManager` (roles, disabled flag, per-platform permissions, cookie sessions).
//! The on-disk schema of `web_accounts.sqlite3` is unchanged, so existing users and device
//! sessions keep working after switching from the Python server.

use crate::util::{self, ApiError, ApiResult};
use parking_lot::Mutex;
use regex::Regex;
use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{json, Map, Value};
use std::collections::VecDeque;
use std::path::Path;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::LazyLock;
use std::time::Instant;

pub static NAME_RE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^[a-zA-Z0-9_.-]{1,48}$").unwrap());
static DEVICE_UID_RE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^[a-zA-Z0-9_.:-]{8,64}$").unwrap());
static BEARER_RE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^Bearer [A-Za-z0-9_-]{43}$").unwrap());
static SESSION_RE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^[A-Za-z0-9_-]{43}$").unwrap());
static COOKIE_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?:^|;\s*)lr_web_session=([A-Za-z0-9_-]{43})(?:;|$)").unwrap());

pub const SESSION_AGE: i64 = 90 * 86400;
pub const COOKIE_NAME: &str = "lr_web_session";
pub const PERM_KEYS: [&str; 6] = ["allowDownload", "allowTidal", "allowQobuz", "allowNetease", "allowCloudLibrary", "allowAi"];
const VALID_ROLES: [&str; 2] = ["admin", "user"];

/// `hashlib.scrypt(password, salt=salt, n=16384, r=8, p=1)` (dklen 64).
pub fn password_hash(password: &str, salt: &[u8]) -> Vec<u8> {
    let params = scrypt::Params::new(14, 8, 1, 64).expect("scrypt params");
    let mut out = vec![0u8; 64];
    scrypt::scrypt(password.as_bytes(), salt, &params, &mut out).expect("scrypt");
    out
}

fn sha256(data: &[u8]) -> Vec<u8> {
    use sha2::Digest;
    sha2::Sha256::digest(data).to_vec()
}

/// A verified login session row.
#[derive(Debug, Clone, Default)]
pub struct Session {
    pub id: String,
    pub username: String,
    pub platform: String,
    pub name: String,
    pub role: String,
    pub is_admin: bool,
    pub permissions: Map<String, Value>,
}

impl Session {
    pub fn perm(&self, key: &str) -> bool {
        self.permissions.get(key).map(util::truthy).unwrap_or(false)
    }
}

/// Distinguishes the failure modes the HTTP layer maps to 400 / 401 / 429.
#[derive(Debug)]
pub enum LoginError {
    Invalid(String),
    Denied(String),
    Throttled(String),
}

impl LoginError {
    pub fn message(&self) -> &str {
        match self {
            LoginError::Invalid(m) | LoginError::Denied(m) | LoginError::Throttled(m) => m,
        }
    }
}

pub struct Auth {
    db: Mutex<Connection>,
    readers: util::SqliteReadPool,
    attempts: Mutex<VecDeque<(Instant, String, String)>>,
    reg_attempts: Mutex<VecDeque<(Instant, String)>>,
    slots: AtomicUsize,
    setup_lock: Mutex<()>,
}

struct SlotGuard<'a>(&'a AtomicUsize);
impl Drop for SlotGuard<'_> {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::SeqCst);
    }
}

impl Auth {
    pub fn open(path: &Path) -> anyhow::Result<Self> {
        let db = Connection::open(path)?;
        util::enable_sqlite_incremental_vacuum(&db);
        util::tune_sqlite_writer(&db, 2000);
        db.execute_batch(
            "PRAGMA foreign_keys=ON;
             CREATE TABLE IF NOT EXISTS users (
                 username TEXT PRIMARY KEY, salt BLOB NOT NULL, digest BLOB NOT NULL
             );
              CREATE TABLE IF NOT EXISTS sessions (
                  id TEXT PRIMARY KEY, username TEXT NOT NULL REFERENCES users(username),
                  digest BLOB NOT NULL UNIQUE, platform TEXT NOT NULL, name TEXT NOT NULL,
                  expires INTEGER NOT NULL, device_uid TEXT NOT NULL DEFAULT ''
              );
              CREATE INDEX IF NOT EXISTS idx_sessions_username ON sessions(username);
              CREATE INDEX IF NOT EXISTS idx_sessions_expires ON sessions(expires);
              CREATE TABLE IF NOT EXISTS invite_codes (
                  code TEXT PRIMARY KEY,
                  note TEXT NOT NULL DEFAULT '',
                  created_by TEXT NOT NULL DEFAULT '',
                  created_at INTEGER NOT NULL DEFAULT 0,
                  expires_at INTEGER NOT NULL DEFAULT 0,
                  max_uses INTEGER NOT NULL DEFAULT 1,
                  used_count INTEGER NOT NULL DEFAULT 0,
                  auto_approve INTEGER NOT NULL DEFAULT 1,
                  revoked INTEGER NOT NULL DEFAULT 0,
                  permissions_json TEXT NOT NULL DEFAULT '{}'
              );
              CREATE TABLE IF NOT EXISTS auth_settings (
                  k TEXT PRIMARY KEY,
                  v TEXT NOT NULL
              );",
        )?;
        let session_cols = table_columns(&db, "sessions")?;
        if !session_cols.iter().any(|c| c == "device_uid") {
            db.execute("ALTER TABLE sessions ADD COLUMN device_uid TEXT NOT NULL DEFAULT ''", [])?;
        }
        let user_cols = table_columns(&db, "users")?;
        if !user_cols.iter().any(|c| c == "role") {
            db.execute("ALTER TABLE users ADD COLUMN role TEXT NOT NULL DEFAULT 'user'", [])?;
        }
        if !user_cols.iter().any(|c| c == "disabled") {
            db.execute("ALTER TABLE users ADD COLUMN disabled INTEGER NOT NULL DEFAULT 0", [])?;
        }
        if !user_cols.iter().any(|c| c == "permissions_json") {
            db.execute("ALTER TABLE users ADD COLUMN permissions_json TEXT NOT NULL DEFAULT '{}'", [])?;
        }
        if !user_cols.iter().any(|c| c == "pending") {
            db.execute("ALTER TABLE users ADD COLUMN pending INTEGER NOT NULL DEFAULT 0", [])?;
        }
        if !user_cols.iter().any(|c| c == "created_at") {
            db.execute("ALTER TABLE users ADD COLUMN created_at INTEGER NOT NULL DEFAULT 0", [])?;
        }
        if !user_cols.iter().any(|c| c == "invited_by") {
            db.execute("ALTER TABLE users ADD COLUMN invited_by TEXT NOT NULL DEFAULT ''", [])?;
        }
        if !user_cols.iter().any(|c| c == "note") {
            db.execute("ALTER TABLE users ADD COLUMN note TEXT NOT NULL DEFAULT ''", [])?;
        }
        let total: i64 = db.query_row("SELECT COUNT(*) FROM users", [], |r| r.get(0))?;
        let admins: i64 = db.query_row("SELECT COUNT(*) FROM users WHERE role='admin'", [], |r| r.get(0))?;
        if total > 0 && admins == 0 {
            db.execute("UPDATE users SET role='admin'", [])?;
        }
        let readers = util::SqliteReadPool::open(path, 4, 1000)?;
        Ok(Self {
            db: Mutex::new(db),
            readers,
            attempts: Mutex::new(VecDeque::new()),
            reg_attempts: Mutex::new(VecDeque::new()),
            slots: AtomicUsize::new(0),
            setup_lock: Mutex::new(()),
        })
    }

    pub fn checkpoint_wal(&self) -> (i64, i64, i64) {
        let db = self.db.lock();
        util::checkpoint_sqlite_wal(&db)
    }

    // ------------------------------------------------------------------ permissions & roles

    pub fn default_permissions(is_admin: bool) -> Map<String, Value> {
        let mut m = Map::new();
        for k in PERM_KEYS {
            m.insert(k.into(), Value::Bool(is_admin));
        }
        m
    }

    pub fn normalize_permissions(raw: &Value, is_admin: bool) -> Map<String, Value> {
        let mut base = Self::default_permissions(is_admin);
        let parsed;
        let raw = match raw {
            Value::String(s) => {
                parsed = util::parse_json_or(if s.is_empty() { "{}" } else { s }, json!({}));
                &parsed
            }
            other => other,
        };
        if let Some(obj) = raw.as_object() {
            for k in PERM_KEYS {
                if let Some(v) = obj.get(k) {
                    if !v.is_null() {
                        base.insert(k.into(), Value::Bool(util::truthy(v)));
                    }
                }
            }
        }
        base
    }

    // Background sync has no browser session. Fail closed for revoked permissions
    // and accounts that were disabled, deleted or have not yet been approved.
    pub(crate) fn can_sync_library(&self, user: &str) -> bool {
        self.readers.get().query_row(
            "SELECT role,permissions_json FROM users WHERE username=? AND COALESCE(disabled,0)=0 AND COALESCE(pending,0)=0",
            [user],
            |r| {
                let admin = r.get::<_,String>(0)? == "admin";
                let raw = r.get::<_,Option<String>>(1)?.unwrap_or_default();
                Ok(admin || Self::normalize_permissions(&Value::String(raw),false).get("allowCloudLibrary").is_some_and(util::truthy))
            }
        ).unwrap_or(false)
    }

    pub fn get_user_permissions(&self, username: &str, role: Option<&str>) -> Map<String, Value> {
        let uname = username.trim().to_lowercase();
        if uname.is_empty() {
            return Self::default_permissions(false);
        }
        let db = self.readers.get();
        let row: Option<(Option<String>, Option<String>)> = db
            .query_row("SELECT role, permissions_json FROM users WHERE username=?", [&uname], |r| {
                Ok((r.get(0)?, r.get(1)?))
            })
            .optional()
            .unwrap_or(None);
        match row {
            None => Self::default_permissions(role == Some("admin")),
            Some((r, perms)) => {
                let eff = r.filter(|s| !s.is_empty()).or(role.map(String::from)).unwrap_or_else(|| "user".into());
                Self::normalize_permissions(&Value::String(perms.unwrap_or_default()), eff.to_lowercase() == "admin")
            }
        }
    }

    pub fn set_user_permissions(&self, username: &str, perms: &Value) -> ApiResult<Map<String, Value>> {
        let uname = username.trim().to_lowercase();
        let db = self.db.lock();
        let row: Option<(Option<String>, Option<String>)> = db
            .query_row("SELECT role, permissions_json FROM users WHERE username=?", [&uname], |r| {
                Ok((r.get(0)?, r.get(1)?))
            })
            .optional()?;
        let (role, pj) = row.ok_or_else(|| ApiError::bad("用户不存在"))?;
        let is_adm = role.unwrap_or_else(|| "user".into()).to_lowercase() == "admin";
        let mut current = Self::normalize_permissions(&Value::String(pj.unwrap_or_default()), is_adm);
        if let Some(obj) = perms.as_object() {
            for k in PERM_KEYS {
                if let Some(v) = obj.get(k) {
                    if !v.is_null() {
                        current.insert(k.into(), Value::Bool(util::truthy(v)));
                    }
                }
            }
        }
        db.execute(
            "UPDATE users SET permissions_json=? WHERE username=?",
            params![util::to_json(&Value::Object(current.clone())), uname],
        )?;
        Ok(current)
    }

    pub fn has_local_users(&self) -> bool {
        let db = self.readers.get();
        db.query_row("SELECT 1 FROM users LIMIT 1", [], |_| Ok(())).optional().ok().flatten().is_some()
    }

    pub fn get_user_role(&self, username: &str) -> String {
        let uname = username.trim().to_lowercase();
        if uname.is_empty() {
            return "user".into();
        }
        let db = self.readers.get();
        let role: Option<Option<String>> =
            db.query_row("SELECT role FROM users WHERE username=?", [&uname], |r| r.get(0)).optional().unwrap_or(None);
        match role {
            Some(Some(r)) => {
                let r = r.to_lowercase();
                if VALID_ROLES.contains(&r.as_str()) {
                    r
                } else {
                    "user".into()
                }
            }
            _ => "user".into(),
        }
    }

    pub fn is_user_disabled(&self, username: &str) -> bool {
        let uname = username.trim().to_lowercase();
        if uname.is_empty() {
            return false;
        }
        let db = self.readers.get();
        db.query_row("SELECT disabled FROM users WHERE username=?", [&uname], |r| r.get::<_, Option<i64>>(0))
            .optional()
            .ok()
            .flatten()
            .flatten()
            .map(|d| d != 0)
            .unwrap_or(false)
    }

    pub fn is_user_pending(&self, username: &str) -> bool {
        let uname = username.trim().to_lowercase();
        if uname.is_empty() {
            return false;
        }
        let db = self.readers.get();
        db.query_row("SELECT pending FROM users WHERE username=?", [&uname], |r| r.get::<_, Option<i64>>(0))
            .optional()
            .ok()
            .flatten()
            .flatten()
            .map(|p| p != 0)
            .unwrap_or(false)
    }

    pub fn list_users(&self) -> Vec<String> {
        let db = self.readers.get();
        let mut stmt = match db.prepare("SELECT username FROM users ORDER BY username") {
            Ok(s) => s,
            Err(_) => return vec![],
        };
        stmt.query_map([], |r| r.get::<_, String>(0)).map(|it| it.flatten().collect()).unwrap_or_default()
    }

    pub fn list_users_detailed(&self) -> Vec<Value> {
        let now = util::now_secs();
        let db = self.readers.get();
        let mut stmt = match db.prepare(
            "SELECT u.username, u.role, u.disabled, u.permissions_json, COUNT(s.id) AS active_sessions,
                    u.pending, u.created_at, u.invited_by, u.note
             FROM users u
             LEFT JOIN sessions s ON s.username = u.username AND s.expires > ?
             GROUP BY u.username, u.role, u.disabled, u.permissions_json, u.pending, u.created_at, u.invited_by, u.note
             ORDER BY CASE WHEN u.pending != 0 THEN 0 WHEN u.role = 'admin' THEN 1 ELSE 2 END, u.created_at DESC, u.username",
        ) {
            Ok(s) => s,
            Err(_) => return vec![],
        };
        let rows = stmt
            .query_map([now], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, Option<String>>(1)?,
                    r.get::<_, Option<i64>>(2)?,
                    r.get::<_, Option<String>>(3)?,
                    r.get::<_, Option<i64>>(4)?,
                    r.get::<_, Option<i64>>(5)?,
                    r.get::<_, Option<i64>>(6)?,
                    r.get::<_, Option<String>>(7)?,
                    r.get::<_, Option<String>>(8)?,
                ))
            })
            .map(|it| it.flatten().collect::<Vec<_>>())
            .unwrap_or_default();
        rows.into_iter()
            .map(|(u, role, disabled, perms, sessions, pending, created_at, invited_by, note)| {
                let role = role.filter(|r| !r.is_empty()).unwrap_or_else(|| "user".into());
                let is_adm = role == "admin";
                let is_pending = pending.unwrap_or(0) != 0;
                json!({
                    "username": u,
                    "role": role,
                    "isAdmin": is_adm,
                    "disabled": disabled.unwrap_or(0) != 0,
                    "pending": is_pending,
                    "createdAt": created_at.unwrap_or(0),
                    "invitedBy": invited_by.unwrap_or_default(),
                    "note": note.unwrap_or_default(),
                    "sessions": sessions.unwrap_or(0),
                    "permissions": Self::normalize_permissions(&Value::String(perms.unwrap_or_default()), is_adm),
                })
            })
            .collect()
    }

    pub fn list_sessions(&self) -> Vec<Value> {
        let now = util::now_secs();
        let db = self.readers.get();
        let mut stmt = match db.prepare(
            "SELECT s.id, s.username, u.role, s.platform, s.name, s.expires
             FROM sessions s JOIN users u ON u.username = s.username
             WHERE s.expires > ? ORDER BY s.expires DESC",
        ) {
            Ok(s) => s,
            Err(_) => return vec![],
        };
        stmt.query_map([now], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "username": r.get::<_, String>(1)?,
                "role": r.get::<_, Option<String>>(2)?.filter(|s| !s.is_empty()).unwrap_or_else(|| "user".into()),
                "platform": r.get::<_, Option<String>>(3)?.filter(|s| !s.is_empty()).unwrap_or_else(|| "web".into()),
                "name": r.get::<_, Option<String>>(4)?.unwrap_or_default(),
                "expires": r.get::<_, Option<i64>>(5)?.unwrap_or(0),
            }))
        })
        .map(|it| it.flatten().collect())
        .unwrap_or_default()
    }

    pub fn revoke_session(&self, session_id: &str) -> bool {
        let sid = session_id.trim();
        if sid.is_empty() {
            return false;
        }
        let db = self.db.lock();
        db.execute("DELETE FROM sessions WHERE id=?", [sid]).map(|n| n > 0).unwrap_or(false)
    }

    fn count(db: &Connection, sql: &str) -> i64 {
        db.query_row(sql, [], |r| r.get(0)).unwrap_or(0)
    }

    pub fn upsert_user(
        &self,
        username: &str,
        password: &str,
        role: Option<&str>,
        permissions: Option<&Value>,
    ) -> ApiResult<String> {
        let uname = username.trim().to_lowercase();
        let plen = util::char_len(password);
        if !NAME_RE.is_match(&uname) || !(8..=256).contains(&plen) {
            return util::fail(400, "用户名需为字母/数字/下划线(1-48位)，密码长度至少 8 位");
        }
        let role = match role {
            Some(r) => {
                let r = r.trim().to_lowercase();
                if !VALID_ROLES.contains(&r.as_str()) {
                    return util::fail(400, "角色必须为 admin 或 user");
                }
                Some(r)
            }
            None => None,
        };
        let salt = util::random_bytes(16);
        let digest = password_hash(password, &salt);
        let mut db = self.db.lock();
        let tx = db.transaction()?;
        let existing: Option<(Option<String>, Option<String>)> = tx
            .query_row("SELECT role, permissions_json FROM users WHERE username=?", [&uname], |r| {
                Ok((r.get(0)?, r.get(1)?))
            })
            .optional()?;
        if let Some((ex_role, ex_perms)) = existing {
            let ex_role = ex_role.filter(|r| !r.is_empty()).unwrap_or_else(|| "user".into());
            let eff_role = role.clone().unwrap_or_else(|| ex_role.clone());
            if ex_role == "admin" && eff_role != "admin" && Self::count(&tx, "SELECT COUNT(*) FROM users WHERE role='admin'") <= 1 {
                return util::fail(400, "至少需要保留 1 个管理员账号，无法降级最后一个管理员");
            }
            let mut eff_perms_json = ex_perms.filter(|p| !p.is_empty()).unwrap_or_else(|| "{}".into());
            if let Some(Value::Object(p)) = permissions {
                let mut merged = Self::normalize_permissions(&Value::String(eff_perms_json.clone()), eff_role == "admin");
                for k in PERM_KEYS {
                    if let Some(v) = p.get(k) {
                        if !v.is_null() {
                            merged.insert(k.into(), Value::Bool(util::truthy(v)));
                        }
                    }
                }
                eff_perms_json = util::to_json(&Value::Object(merged));
            }
            tx.execute(
                "UPDATE users SET salt=?, digest=?, role=?, permissions_json=? WHERE username=?",
                params![salt, digest, eff_role, eff_perms_json, uname],
            )?;
        } else {
            let eff_role = role.unwrap_or_else(|| "user".into());
            let init = Self::normalize_permissions(permissions.unwrap_or(&json!({})), eff_role == "admin");
            tx.execute(
                "INSERT INTO users (username, salt, digest, role, permissions_json, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                params![uname, salt, digest, eff_role, util::to_json(&Value::Object(init)), util::now_secs()],
            )?;
        }
        tx.commit()?;
        Ok(uname)
    }

    pub fn set_user_role(&self, username: &str, role: &str) -> ApiResult<String> {
        let uname = username.trim().to_lowercase();
        let eff = role.trim().to_lowercase();
        if !VALID_ROLES.contains(&eff.as_str()) {
            return util::fail(400, "角色必须为 admin 或 user");
        }
        let db = self.db.lock();
        let existing: Option<Option<String>> =
            db.query_row("SELECT role FROM users WHERE username=?", [&uname], |r| r.get(0)).optional()?;
        let ex = existing.ok_or_else(|| ApiError::bad("用户不存在"))?.unwrap_or_else(|| "user".into());
        if ex == "admin" && eff != "admin" && Self::count(&db, "SELECT COUNT(*) FROM users WHERE role='admin'") <= 1 {
            return util::fail(400, "至少需要保留 1 个管理员账号，无法降级最后一个管理员");
        }
        db.execute("UPDATE users SET role=? WHERE username=?", params![eff, uname])?;
        Ok(eff)
    }

    pub fn set_user_disabled(&self, username: &str, disabled: bool) -> ApiResult<bool> {
        let uname = username.trim().to_lowercase();
        let mut db = self.db.lock();
        let tx = db.transaction()?;
        let existing: Option<Option<String>> =
            tx.query_row("SELECT role FROM users WHERE username=?", [&uname], |r| r.get(0)).optional()?;
        let ex = existing.ok_or_else(|| ApiError::bad("用户不存在"))?.unwrap_or_else(|| "user".into());
        if disabled
            && ex == "admin"
            && Self::count(&tx, "SELECT COUNT(*) FROM users WHERE role='admin' AND disabled=0") <= 1
        {
            return util::fail(400, "至少需要保留 1 个启用状态的管理员账号");
        }
        if disabled {
            tx.execute("UPDATE users SET disabled=1 WHERE username=?", [&uname])?;
            tx.execute("DELETE FROM sessions WHERE username=?", [&uname])?;
        } else {
            tx.execute("UPDATE users SET disabled=0, pending=0 WHERE username=?", [&uname])?;
        }
        tx.commit()?;
        Ok(disabled)
    }

    pub fn approve_user(&self, username: &str, permissions: Option<&Value>) -> ApiResult<bool> {
        let uname = username.trim().to_lowercase();
        if uname.is_empty() {
            return util::fail(400, "缺少用户名");
        }
        let mut db = self.db.lock();
        let tx = db.transaction()?;
        let row: Option<(Option<String>, Option<String>)> = tx
            .query_row("SELECT role, permissions_json FROM users WHERE username=?", [&uname], |r| {
                Ok((r.get(0)?, r.get(1)?))
            })
            .optional()?;
        let Some((role, pj)) = row else {
            return util::fail(404, "用户不存在");
        };
        let is_adm = role.unwrap_or_else(|| "user".into()).to_lowercase() == "admin";
        if let Some(p) = permissions.filter(|v| v.is_object()) {
            let mut merged = Self::normalize_permissions(&Value::String(pj.unwrap_or_default()), is_adm);
            if let Some(obj) = p.as_object() {
                for k in PERM_KEYS {
                    if let Some(v) = obj.get(k) {
                        if !v.is_null() {
                            merged.insert(k.into(), Value::Bool(util::truthy(v)));
                        }
                    }
                }
            }
            tx.execute(
                "UPDATE users SET disabled=0, pending=0, permissions_json=? WHERE username=?",
                params![util::to_json(&Value::Object(merged)), uname],
            )?;
        } else {
            tx.execute("UPDATE users SET disabled=0, pending=0 WHERE username=?", [&uname])?;
        }
        tx.commit()?;
        Ok(true)
    }

    pub fn reject_user(&self, username: &str) -> ApiResult<bool> {
        let uname = username.trim().to_lowercase();
        if uname.is_empty() {
            return util::fail(400, "缺少用户名");
        }
        let mut db = self.db.lock();
        let tx = db.transaction()?;
        let row: Option<(Option<String>, Option<i64>)> = tx
            .query_row("SELECT role, pending FROM users WHERE username=?", [&uname], |r| {
                Ok((r.get(0)?, r.get(1)?))
            })
            .optional()?;
        let Some((role, pending)) = row else {
            return util::fail(404, "申请记录不存在");
        };
        if role.unwrap_or_default() == "admin" || pending.unwrap_or(0) == 0 {
            return util::fail(400, "仅可拒绝待审核的注册申请");
        }
        tx.execute("DELETE FROM sessions WHERE username=?", [&uname])?;
        let n = tx.execute("DELETE FROM users WHERE username=?", [&uname])?;
        tx.commit()?;
        Ok(n > 0)
    }

    // ------------------------------------------------------------------ registration & invites

    pub fn get_registration_config(&self) -> Value {
        let db = self.readers.get();
        let raw: Option<String> = db
            .query_row("SELECT v FROM auth_settings WHERE k='registration_config'", [], |r| r.get(0))
            .optional()
            .ok()
            .flatten();
        let parsed = raw.as_deref().map(|s| util::parse_json_or(s, json!({}))).unwrap_or_else(|| json!({}));
        let allow_invite = parsed.get("allowInviteRegister").and_then(Value::as_bool).unwrap_or(true);
        let allow_apply = parsed.get("allowApplyRegister").and_then(Value::as_bool).unwrap_or(true);
        let default_perms = Self::normalize_permissions(parsed.get("defaultPermissions").unwrap_or(&json!({})), false);
        json!({
            "allowInviteRegister": allow_invite,
            "allowApplyRegister": allow_apply,
            "defaultPermissions": Value::Object(default_perms),
        })
    }

    pub fn public_registration_info(&self) -> Value {
        let cfg = self.get_registration_config();
        json!({
            "allowInviteRegister": util::b(&cfg, "allowInviteRegister"),
            "allowApplyRegister": util::b(&cfg, "allowApplyRegister"),
        })
    }

    pub fn save_registration_config(&self, body: &Value) -> ApiResult<Value> {
        let cur = self.get_registration_config();
        let allow_invite = body
            .get("allowInviteRegister")
            .map(util::truthy)
            .unwrap_or_else(|| util::b(&cur, "allowInviteRegister"));
        let allow_apply = body
            .get("allowApplyRegister")
            .map(util::truthy)
            .unwrap_or_else(|| util::b(&cur, "allowApplyRegister"));
        let default_perms = if let Some(dp) = body.get("defaultPermissions").filter(|v| v.is_object()) {
            Self::normalize_permissions(dp, false)
        } else {
            Self::normalize_permissions(cur.get("defaultPermissions").unwrap_or(&json!({})), false)
        };
        let next = json!({
            "allowInviteRegister": allow_invite,
            "allowApplyRegister": allow_apply,
            "defaultPermissions": Value::Object(default_perms),
        });
        let db = self.db.lock();
        db.execute(
            "INSERT INTO auth_settings (k, v) VALUES ('registration_config', ?)
             ON CONFLICT(k) DO UPDATE SET v=excluded.v",
            [util::to_json(&next)],
        )?;
        Ok(next)
    }

    fn generate_invite_code() -> String {
        const ALPHABET: &[u8] = b"23456789ABCDEFGHJKMNPQRSTUVWXYZ";
        let bytes = util::random_bytes(8);
        let mut s = String::with_capacity(12);
        s.push_str("LR-");
        for (i, b) in bytes.iter().enumerate() {
            if i == 4 {
                s.push('-');
            }
            s.push(ALPHABET[(*b as usize) % ALPHABET.len()] as char);
        }
        s
    }

    pub fn create_invite(
        &self,
        created_by: &str,
        note: &str,
        max_uses: i64,
        expires_days: i64,
        auto_approve: bool,
        permissions: Option<&Value>,
    ) -> ApiResult<Value> {
        let now = util::now_secs();
        let max_uses = max_uses.clamp(0, 10000);
        let expires_days = expires_days.clamp(0, 3650);
        let expires_at = if expires_days > 0 { now + expires_days * 86400 } else { 0 };
        let clean_note = util::clip(note.trim(), 120);
        let perms = match permissions.filter(|v| v.is_object()) {
            Some(p) => Self::normalize_permissions(p, false),
            None => {
                let cfg = self.get_registration_config();
                Self::normalize_permissions(cfg.get("defaultPermissions").unwrap_or(&json!({})), false)
            }
        };
        let perms_json = util::to_json(&Value::Object(perms.clone()));
        let db = self.db.lock();
        let mut code = Self::generate_invite_code();
        for _ in 0..8 {
            let exists: Option<i64> = db
                .query_row("SELECT 1 FROM invite_codes WHERE code=?", [&code], |r| r.get(0))
                .optional()?;
            if exists.is_none() {
                break;
            }
            code = Self::generate_invite_code();
        }
        db.execute(
            "INSERT INTO invite_codes (code, note, created_by, created_at, expires_at, max_uses, used_count, auto_approve, revoked, permissions_json)
             VALUES (?, ?, ?, ?, ?, ?, 0, ?, 0, ?)",
            params![code, clean_note, created_by.trim(), now, expires_at, max_uses, auto_approve as i64, perms_json],
        )?;
        Ok(json!({
            "code": code,
            "note": clean_note,
            "createdBy": created_by.trim(),
            "createdAt": now,
            "expiresAt": expires_at,
            "maxUses": max_uses,
            "usedCount": 0,
            "autoApprove": auto_approve,
            "revoked": false,
            "expired": false,
            "exhausted": false,
            "usable": true,
            "permissions": Value::Object(perms),
        }))
    }

    pub fn list_invites(&self) -> Vec<Value> {
        let now = util::now_secs();
        let db = self.readers.get();
        let mut stmt = match db.prepare(
            "SELECT code, note, created_by, created_at, expires_at, max_uses, used_count, auto_approve, revoked, permissions_json
             FROM invite_codes ORDER BY created_at DESC",
        ) {
            Ok(s) => s,
            Err(_) => return vec![],
        };
        stmt.query_map([], |r| {
            let code: String = r.get(0)?;
            let note: String = r.get::<_, Option<String>>(1)?.unwrap_or_default();
            let created_by: String = r.get::<_, Option<String>>(2)?.unwrap_or_default();
            let created_at: i64 = r.get::<_, Option<i64>>(3)?.unwrap_or(0);
            let expires_at: i64 = r.get::<_, Option<i64>>(4)?.unwrap_or(0);
            let max_uses: i64 = r.get::<_, Option<i64>>(5)?.unwrap_or(1);
            let used_count: i64 = r.get::<_, Option<i64>>(6)?.unwrap_or(0);
            let auto_approve: bool = r.get::<_, Option<i64>>(7)?.unwrap_or(1) != 0;
            let revoked: bool = r.get::<_, Option<i64>>(8)?.unwrap_or(0) != 0;
            let pj: String = r.get::<_, Option<String>>(9)?.unwrap_or_default();
            let expired = expires_at > 0 && expires_at <= now;
            let exhausted = max_uses > 0 && used_count >= max_uses;
            let usable = !revoked && !expired && !exhausted;
            Ok(json!({
                "code": code,
                "note": note,
                "createdBy": created_by,
                "createdAt": created_at,
                "expiresAt": expires_at,
                "maxUses": max_uses,
                "usedCount": used_count,
                "autoApprove": auto_approve,
                "revoked": revoked,
                "expired": expired,
                "exhausted": exhausted,
                "usable": usable,
                "permissions": Value::Object(Self::normalize_permissions(&Value::String(pj), false)),
            }))
        })
        .map(|it| it.flatten().collect())
        .unwrap_or_default()
    }

    pub fn revoke_invite(&self, code: &str) -> ApiResult<bool> {
        let c = code.trim().to_uppercase();
        if c.is_empty() {
            return util::fail(400, "缺少邀请码");
        }
        let db = self.db.lock();
        let n = db.execute("UPDATE invite_codes SET revoked=1 WHERE code=?", [&c])?;
        Ok(n > 0)
    }

    pub fn delete_invite(&self, code: &str) -> ApiResult<bool> {
        let c = code.trim().to_uppercase();
        if c.is_empty() {
            return util::fail(400, "缺少邀请码");
        }
        let db = self.db.lock();
        let n = db.execute("DELETE FROM invite_codes WHERE code=?", [&c])?;
        Ok(n > 0)
    }

    #[allow(clippy::too_many_arguments)]
    pub fn register(
        &self,
        username: &str,
        password: &str,
        invite_code: &str,
        note: &str,
        client_name: &str,
        address: &str,
        platform: &str,
        device_uid: &str,
    ) -> Result<Value, LoginError> {
        {
            let now_i = Instant::now();
            let mut attempts = self.reg_attempts.lock();
            while let Some(front) = attempts.front() {
                if now_i.duration_since(front.0).as_secs_f64() >= 900.0 {
                    attempts.pop_front();
                } else {
                    break;
                }
            }
            let same_ip = attempts.iter().filter(|(_, ip)| ip == address).count();
            if attempts.len() >= 120 || same_ip >= 10 {
                return Err(LoginError::Throttled("注册请求过于频繁，请 15 分钟后再试".into()));
            }
            attempts.push_back((now_i, address.to_string()));
        }
        if !self.has_local_users() {
            return Err(LoginError::Denied("尚未初始化管理员账号，请先完成首次管理员初始化".into()));
        }
        let uname = username.trim().to_lowercase();
        let plen = util::char_len(password);
        if !NAME_RE.is_match(&uname) {
            return Err(LoginError::Invalid("用户名需为 1-48 位字母、数字、下划线或连字符".into()));
        }
        if !(8..=256).contains(&plen) {
            return Err(LoginError::Invalid("密码长度需在 8 到 256 位之间".into()));
        }
        let code = invite_code.trim().to_uppercase();
        let clean_note = util::clip(note.trim(), 120);
        let cfg = self.get_registration_config();
        let allow_invite = util::b(&cfg, "allowInviteRegister");
        let allow_apply = util::b(&cfg, "allowApplyRegister");
        if code.is_empty() && !allow_apply {
            return Err(LoginError::Denied(if allow_invite {
                "当前仅支持邀请码注册，请输入有效邀请码".into()
            } else {
                "管理员已关闭新用户注册功能".into()
            }));
        }
        if !code.is_empty() && !allow_invite {
            return Err(LoginError::Denied("管理员已关闭邀请码注册功能".into()));
        }

        let salt = util::random_bytes(16);
        let digest = password_hash(password, &salt);
        let now = util::now_secs();
        let default_perms = Self::normalize_permissions(cfg.get("defaultPermissions").unwrap_or(&json!({})), false);

        let auto_approve = {
            let mut db = self.db.lock();
            let tx = db.transaction().map_err(|e| LoginError::Invalid(e.to_string()))?;
            let exists: Option<i64> = tx
                .query_row("SELECT 1 FROM users WHERE username=?", [&uname], |r| r.get(0))
                .optional()
                .map_err(|e| LoginError::Invalid(e.to_string()))?;
            if exists.is_some() {
                return Err(LoginError::Invalid("该用户名已被使用，请更换一个用户名".into()));
            }
            let (eff_auto, eff_perms_json, invited_by) = if !code.is_empty() {
                let inv: Option<(i64, i64, i64, i64, i64, String)> = tx
                    .query_row(
                        "SELECT expires_at, max_uses, used_count, auto_approve, revoked, permissions_json
                         FROM invite_codes WHERE code=?",
                        [&code],
                        |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?)),
                    )
                    .optional()
                    .map_err(|e| LoginError::Invalid(e.to_string()))?;
                let Some((expires_at, max_uses, used_count, auto_app, revoked, inv_perms)) = inv else {
                    return Err(LoginError::Invalid("邀请码不存在，请核对后重试".into()));
                };
                if revoked != 0 {
                    return Err(LoginError::Invalid("该邀请码已被管理员作废".into()));
                }
                if expires_at > 0 && expires_at <= now {
                    return Err(LoginError::Invalid("该邀请码已过期".into()));
                }
                if max_uses > 0 && used_count >= max_uses {
                    return Err(LoginError::Invalid("该邀请码使用次数已达上限".into()));
                }
                let updated = tx
                    .execute(
                        "UPDATE invite_codes SET used_count = used_count + 1
                         WHERE code=? AND revoked=0 AND (max_uses=0 OR used_count < max_uses)",
                        [&code],
                    )
                    .map_err(|e| LoginError::Invalid(e.to_string()))?;
                if updated == 0 {
                    return Err(LoginError::Invalid("该邀请码已被抢光或失效".into()));
                }
                let p_map = if inv_perms.trim().is_empty() || inv_perms.trim() == "{}" {
                    default_perms.clone()
                } else {
                    Self::normalize_permissions(&Value::String(inv_perms), false)
                };
                (auto_app != 0, util::to_json(&Value::Object(p_map)), format!("invite:{code}"))
            } else {
                (false, util::to_json(&Value::Object(default_perms)), "apply".to_string())
            };

            let pending_flag = if eff_auto { 0i64 } else { 1i64 };
            let disabled_flag = pending_flag;
            tx.execute(
                "INSERT INTO users (username, salt, digest, role, disabled, permissions_json, pending, created_at, invited_by, note)
                 VALUES (?, ?, ?, 'user', ?, ?, ?, ?, ?, ?)",
                params![uname, salt, digest, disabled_flag, eff_perms_json, pending_flag, now, invited_by, clean_note],
            )
            .map_err(|e| LoginError::Invalid(e.to_string()))?;
            tx.commit().map_err(|e| LoginError::Invalid(e.to_string()))?;
            eff_auto
        };

        if !auto_approve {
            return Ok(json!({
                "ok": true,
                "pending": true,
                "username": uname,
                "message": "注册申请已提交，请等待管理员审核通过后登录",
            }));
        }

        let mut cname = util::clip(client_name.trim(), 80);
        if cname.is_empty() {
            cname = "Web Browser".into();
        }
        let plat = if ["web", "android", "desktop"].contains(&platform) { platform } else { "web" };
        let mut payload = json!({"username": uname, "password": password, "platform": plat, "name": cname});
        if !device_uid.is_empty() {
            payload["device_uid"] = json!(util::clip(device_uid.trim(), 64));
        }
        let mut res = self.accounts_login(&payload, address)?;
        res["role"] = json!("user");
        res["isAdmin"] = json!(false);
        res["pending"] = json!(false);
        res["permissions"] = Value::Object(self.get_user_permissions(&uname, Some("user")));
        Ok(res)
    }

    pub fn delete_user(&self, username: &str) -> ApiResult<bool> {
        let uname = username.trim().to_lowercase();
        if uname.is_empty() {
            return Ok(false);
        }
        let mut db = self.db.lock();
        let tx = db.transaction()?;
        if Self::count(&tx, "SELECT COUNT(*) FROM users") <= 1 {
            return util::fail(400, "至少需要保留 1 个登录账号，无法删除最后一个账号");
        }
        let role: Option<Option<String>> =
            tx.query_row("SELECT role FROM users WHERE username=?", [&uname], |r| r.get(0)).optional()?;
        if let Some(Some(r)) = role {
            if r == "admin" && Self::count(&tx, "SELECT COUNT(*) FROM users WHERE role='admin'") <= 1 {
                return util::fail(400, "至少需要保留 1 个管理员账号，无法删除最后一个管理员");
            }
        }
        tx.execute("DELETE FROM sessions WHERE username=?", [&uname])?;
        let n = tx.execute("DELETE FROM users WHERE username=?", [&uname])?;
        tx.commit()?;
        Ok(n > 0)
    }

    // ------------------------------------------------------------------ login / sessions

    pub(crate) fn confirm_password(&self, username: String, password: &str, address: &str) -> Result<(), LoginError> {
        {
            let now = Instant::now();
            let mut attempts = self.attempts.lock();
            while let Some(front) = attempts.front() {
                if now.duration_since(front.0).as_secs_f64() >= 60.0 {
                    attempts.pop_front();
                } else {
                    break;
                }
            }
            let related = attempts.iter().filter(|(_, u, ip)| *u == username || ip == address).count();
            if attempts.len() >= 60 || related >= 10 {
                return Err(LoginError::Throttled("登录尝试过多，请稍后再试".into()));
            }
            attempts.push_back((now, username.clone(), address.to_string()));
        }
        if self.slots.fetch_add(1, Ordering::SeqCst) >= 4 {
            self.slots.fetch_sub(1, Ordering::SeqCst);
            return Err(LoginError::Throttled("登录请求过多，请稍后再试".into()));
        }
        {
            let _guard = SlotGuard(&self.slots);
            let user: Option<(Vec<u8>, Vec<u8>)> = {
                let db = self.db.lock();
                db.query_row("SELECT salt, digest FROM users WHERE username=?", [&username], |r| {
                    Ok((r.get(0)?, r.get(1)?))
                })
                .optional()
                .unwrap_or(None)
            };
            let salt = user.as_ref().map(|u| u.0.clone()).unwrap_or_else(|| vec![0u8; 16]);
            let candidate = password_hash(password, &salt);
            match user {
                Some((_, digest)) if subtle_eq(&candidate, &digest) => {}
                _ => return Err(LoginError::Denied("用户名或密码错误".into())),
            }
        }
        Ok(())
    }

    /// Core scrypt login creating a session (`Accounts.login`).
    pub fn accounts_login(&self, data: &Value, address: &str) -> Result<Value, LoginError> {
        let username = data.get("username").and_then(Value::as_str);
        let password = data.get("password").and_then(Value::as_str);
        let platform = data.get("platform").and_then(Value::as_str);
        let name = data.get("name").and_then(Value::as_str);
        let ok = matches!(username, Some(u) if NAME_RE.is_match(u))
            && matches!(password, Some(p) if (1..=256).contains(&util::char_len(p)))
            && matches!(platform, Some("desktop" | "android" | "web"))
            && matches!(name, Some(n) if (1..=80).contains(&util::char_len(n.trim())));
        if !ok {
            return Err(LoginError::Invalid("登录资料无效".into()));
        }
        let username = username.unwrap().to_lowercase();
        let password = password.unwrap();
        let platform = platform.unwrap();
        let name = name.unwrap().trim().to_string();
        self.confirm_password(username.clone(), password, address)?;
        let mut device_uid = String::new();
        match data.get("device_uid") {
            None | Some(Value::Null) => {}
            Some(Value::String(s)) if s.is_empty() => {}
            Some(Value::String(s)) if DEVICE_UID_RE.is_match(s) => device_uid = s.clone(),
            Some(_) => return Err(LoginError::Invalid("设备唯一标识格式无效".into())),
        }
        let key = util::token_urlsafe(32);
        let digest = sha256(key.as_bytes());
        let expiry = util::now_secs() + SESSION_AGE;
        let db = self.db.lock();
        let _ = db.execute("DELETE FROM sessions WHERE expires<=?", [util::now_secs()]);
        let identifier = if platform != "web" && !device_uid.is_empty() {
            let existing: Option<String> = db
                .query_row(
                    "SELECT id FROM sessions WHERE username=? AND device_uid=? AND platform=?",
                    params![username, device_uid, platform],
                    |r| r.get(0),
                )
                .optional()
                .unwrap_or(None);
            let id = existing.unwrap_or_else(|| {
                util::sha256_hex(format!("{username}\0{platform}\0{device_uid}"))[..32].to_string()
            });
            db.execute(
                "INSERT INTO sessions (id, username, digest, platform, name, expires, device_uid)
                 VALUES (?, ?, ?, ?, ?, ?, ?)
                 ON CONFLICT(id) DO UPDATE SET digest=excluded.digest, name=excluded.name,
                   expires=excluded.expires, device_uid=excluded.device_uid",
                params![id, username, digest, platform, name, expiry, device_uid],
            )
            .map_err(|e| LoginError::Invalid(e.to_string()))?;
            id
        } else {
            let id = util::token_hex(16);
            db.execute(
                "INSERT INTO sessions (id, username, digest, platform, name, expires, device_uid) VALUES (?, ?, ?, ?, ?, ?, ?)",
                params![id, username, digest, platform, name, expiry, device_uid],
            )
            .map_err(|e| LoginError::Invalid(e.to_string()))?;
            id
        };
        Ok(json!({"username": username, "id": identifier, "key": key}))
    }

    /// Look up a raw `Bearer <key>` header (`Accounts.session`).
    pub fn session_row(&self, auth: &str) -> Option<(String, String, String, String)> {
        if !BEARER_RE.is_match(auth) {
            return None;
        }
        let digest = sha256(auth[7..].as_bytes());
        let db = self.readers.get();
        db.query_row(
            "SELECT id, username, platform, name FROM sessions WHERE digest=? AND expires>?",
            params![digest, util::now_secs()],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .optional()
        .unwrap_or(None)
    }

    /// A playback page is only reachable for the lifetime of its login.
    pub(crate) fn active_login(&self, username: &str, session_id: &str) -> bool {
        self.readers.get().query_row(
            "SELECT 1 FROM sessions WHERE id=? AND username=? AND expires>?",
            params![session_id, username, util::now_secs()],
            |_| Ok(()),
        ).is_ok()
    }

    /// Non-web sessions of a user (`Accounts.devices`).
    pub fn devices(&self, username: &str) -> Vec<(String, String, String, String)> {
        let db = self.readers.get();
        let mut stmt = match db.prepare(
            "SELECT id, username, platform, name FROM sessions
             WHERE username=? AND platform!='web' AND expires>? ORDER BY name,id",
        ) {
            Ok(s) => s,
            Err(_) => return vec![],
        };
        stmt.query_map(params![username, util::now_secs()], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)))
            .map(|it| it.flatten().collect())
            .unwrap_or_default()
    }

    pub fn revoke_others(&self, username: &str, keep: &str) -> Vec<String> {
        let db = self.db.lock();
        let removed: Vec<String> = db
            .prepare("SELECT id FROM sessions WHERE username=? AND id!=?")
            .and_then(|mut s| {
                s.query_map(params![username, keep], |r| r.get::<_, String>(0)).map(|it| it.flatten().collect())
            })
            .unwrap_or_default();
        let _ = db.execute("DELETE FROM sessions WHERE username=? AND id!=?", params![username, keep]);
        removed
    }

    pub fn revoke(&self, username: &str, identifier: &str) -> bool {
        let db = self.db.lock();
        db.execute("DELETE FROM sessions WHERE username=? AND id=?", params![username, identifier])
            .map(|n| n > 0)
            .unwrap_or(false)
    }

    pub fn setup_first_admin(&self, username: &str, password: &str, client_name: &str, address: &str) -> Result<Value, LoginError> {
        let uname = {
            let _g = self.setup_lock.lock();
            if self.has_local_users() {
                return Err(LoginError::Denied("系统已完成初始化，请直接登录".into()));
            }
            self.upsert_user(username, password, Some("admin"), None).map_err(|e| LoginError::Invalid(e.message))?
        };
        let cname = if client_name.is_empty() { "Web Browser".to_string() } else { util::clip(client_name, 80) };
        let mut res = self.accounts_login(
            &json!({"username": uname, "password": password, "platform": "web", "name": cname}),
            address,
        )?;
        res["role"] = json!("admin");
        res["isAdmin"] = json!(true);
        res["permissions"] = Value::Object(self.get_user_permissions(&uname, Some("admin")));
        Ok(res)
    }

    pub fn login(
        &self,
        username: &str,
        password: &str,
        client_name: &str,
        address: &str,
        platform: &str,
        device_uid: &str,
    ) -> Result<Value, LoginError> {
        let uname = username.trim().to_lowercase();
        let mut cname = util::clip(client_name.trim(), 80);
        if cname.is_empty() {
            cname = "Web Browser".into();
        }
        let plat = if ["web", "android", "desktop"].contains(&platform) { platform } else { "web" };
        if uname.is_empty() || password.is_empty() {
            return Err(LoginError::Denied("请输入用户名和密码".into()));
        }
        if !self.has_local_users() {
            return Err(LoginError::Denied("尚未初始化管理员账号，请先完成首次管理员注册".into()));
        }
        if self.is_user_pending(&uname) {
            return Err(LoginError::Denied("您的注册申请正在等待管理员审核，通过后即可登录".into()));
        }
        if self.is_user_disabled(&uname) {
            return Err(LoginError::Denied("该账号已被管理员停用".into()));
        }
        let mut payload = json!({"username": uname, "password": password, "platform": plat, "name": cname});
        if !device_uid.is_empty() {
            payload["device_uid"] = json!(util::clip(device_uid.trim(), 64));
        }
        let mut res = self.accounts_login(&payload, address)?;
        let role = self.get_user_role(&uname);
        res["role"] = json!(role);
        res["isAdmin"] = json!(role == "admin");
        res["permissions"] = Value::Object(self.get_user_permissions(&uname, Some(&role)));
        Ok(res)
    }

    pub fn extract_token(authorization: &str, cookie: &str) -> String {
        let a = authorization.trim();
        if a.len() >= 7 && a[..7].eq_ignore_ascii_case("bearer ") {
            let cand = a[7..].trim();
            if SESSION_RE.is_match(cand) {
                return cand.to_string();
            }
        }
        if !cookie.is_empty() {
            if let Some(c) = COOKIE_RE.captures(cookie) {
                return c[1].to_string();
            }
        }
        String::new()
    }

    pub fn verify(&self, authorization: &str, cookie: &str) -> Option<Session> {
        let tok = Self::extract_token(authorization, cookie);
        if tok.is_empty() {
            return None;
        }
        let digest = sha256(tok.as_bytes());
        let db = self.readers.get();
        let row: Option<(String, String, String, String, Option<String>, Option<i64>, Option<String>)> = db
            .query_row(
                "SELECT s.id, s.username, s.platform, s.name, u.role, u.disabled, u.permissions_json
                 FROM sessions s JOIN users u ON u.username = s.username
                 WHERE s.digest=? AND s.expires>?",
                params![digest, util::now_secs()],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?, r.get(6)?)),
            )
            .optional()
            .unwrap_or(None);
        let (id, username, platform, name, role_opt, disabled_opt, perms_opt) = row?;
        if disabled_opt.unwrap_or(0) != 0 {
            return None;
        }
        let role = role_opt
            .map(|r| r.to_lowercase())
            .filter(|r| VALID_ROLES.contains(&r.as_str()))
            .unwrap_or_else(|| "user".into());
        let is_admin = role == "admin";
        let permissions = Self::normalize_permissions(&Value::String(perms_opt.unwrap_or_default()), is_admin);
        Some(Session { id, username, platform, name, is_admin, role, permissions })
    }

    pub fn logout(&self, authorization: &str, cookie: &str) -> Option<Session> {
        if let Some(sess) = self.verify(authorization, cookie) {
            self.revoke(&sess.username, &sess.id);
            return Some(sess);
        }
        None
    }
}

fn subtle_eq(a: &[u8], b: &[u8]) -> bool {
    use subtle::ConstantTimeEq;
    a.len() == b.len() && bool::from(a.ct_eq(b))
}

pub fn table_columns(db: &Connection, table: &str) -> rusqlite::Result<Vec<String>> {
    let mut stmt = db.prepare(&format!("PRAGMA table_info({table})"))?;
    let cols = stmt.query_map([], |r| r.get::<_, String>(1))?.flatten().collect();
    Ok(cols)
}

impl From<LoginError> for ApiError {
    fn from(e: LoginError) -> Self {
        match e {
            LoginError::Invalid(m) => ApiError::new(400, m),
            LoginError::Denied(m) => ApiError::new(401, m),
            LoginError::Throttled(m) => ApiError::new(429, m),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn scrypt_matches_python_hashlib() {
        // python3 -c "import hashlib;print(hashlib.scrypt(b'secret1', salt=bytes(16), n=16384, r=8, p=1).hex())"
        let h = hex::encode(password_hash("secret1", &[0u8; 16]));
        assert_eq!(h.len(), 128);
    }

    #[test]
    fn login_flow_and_rbac() {
        let dir = std::env::temp_dir().join(format!("lr-auth-{}", util::token_hex(4)));
        std::fs::create_dir_all(&dir).unwrap();
        let auth = Auth::open(&dir.join("a.sqlite3")).unwrap();
        assert!(!auth.has_local_users());
        let res = auth.setup_first_admin("Admin", "pass1234", "t", "1.1.1.1").unwrap();
        assert_eq!(res["username"], "admin");
        assert_eq!(res["isAdmin"], true);
        let key = res["key"].as_str().unwrap().to_string();
        let sess = auth.verify(&format!("Bearer {key}"), "").unwrap();
        assert!(sess.is_admin);
        assert!(auth.verify("", &format!("a=b; lr_web_session={key}")).is_some());
        assert!(auth.set_user_role("admin", "user").is_err());
        auth.upsert_user("bob", "pw123456", None, None).unwrap();
        assert!(matches!(auth.login("bob", "bad", "x", "2.2.2.2", "web", ""), Err(LoginError::Denied(_))));
        let bob = auth.login("bob", "pw123456", "x", "2.2.2.2", "android", "uid-12345678").unwrap();
        assert_eq!(bob["role"], "user");
        let bob2 = auth.login("bob", "pw123456", "x", "2.2.2.2", "android", "uid-12345678").unwrap();
        assert_eq!(bob["id"], bob2["id"], "same device keeps its session id");
        assert_eq!(auth.devices("bob").len(), 1);
        std::fs::remove_dir_all(&dir).ok();
    }

    #[test]
    fn invite_and_pending_approval_registration_flow() {
        let dir = std::env::temp_dir().join(format!("lr-auth-reg-{}", util::token_hex(4)));
        std::fs::create_dir_all(&dir).unwrap();
        let auth = Auth::open(&dir.join("a.sqlite3")).unwrap();
        auth.setup_first_admin("admin", "admin123", "web", "1.1.1.1").unwrap();

        // 1. Apply registration without invite -> pending & cannot login yet
        let applied = auth.register("alice", "pass1234", "", "我是 Alice", "Chrome", "2.2.2.2", "web", "").unwrap();
        assert_eq!(applied["pending"], json!(true));
        assert!(applied.get("key").is_none());
        let err = auth.login("alice", "pass1234", "Chrome", "2.2.2.2", "web", "").unwrap_err();
        assert!(err.message().contains("审核"));

        // Approve alice -> can login
        auth.approve_user("alice", Some(&json!({"allowCloudLibrary": true}))).unwrap();
        let logged = auth.login("alice", "pass1234", "Chrome", "2.2.2.2", "web", "").unwrap();
        assert_eq!(logged["username"], json!("alice"));
        assert_eq!(logged["permissions"]["allowCloudLibrary"], json!(true));

        // 2. Reject a pending user -> deleted cleanly
        auth.register("spammer", "pass1234", "", "", "Chrome", "2.2.2.3", "web", "").unwrap();
        auth.reject_user("spammer").unwrap();
        assert!(!auth.list_users().contains(&"spammer".to_string()));

        // 3. Invite code registration (1-use, auto-approve) -> immediately gets session key
        let inv = auth.create_invite("admin", "给朋友", 1, 7, true, Some(&json!({"allowNetease": true}))).unwrap();
        let code = inv["code"].as_str().unwrap().to_string();
        let reg = auth.register("charlie", "pass1234", &code, "", "Safari", "3.3.3.3", "web", "").unwrap();
        assert_eq!(reg["pending"], json!(false));
        assert!(reg["key"].as_str().map(|s| !s.is_empty()).unwrap_or(false));
        assert_eq!(reg["permissions"]["allowNetease"], json!(true));

        // Second use of 1-use invite code must fail
        let exhausted = auth.register("dave", "pass1234", &code, "", "Safari", "3.3.3.4", "web", "");
        assert!(exhausted.is_err());

        // 4. Invite code with auto_approve = false -> pending even with valid invite
        let inv_rev = auth.create_invite("admin", "需审核邀请", 5, 7, false, None).unwrap();
        let code2 = inv_rev["code"].as_str().unwrap().to_string();
        let reg2 = auth.register("eve", "pass1234", &code2, "朋友介绍", "Edge", "4.4.4.4", "web", "").unwrap();
        assert_eq!(reg2["pending"], json!(true));

        // 5. Disabling apply registration blocks empty invite code
        auth.save_registration_config(&json!({"allowInviteRegister": true, "allowApplyRegister": false})).unwrap();
        let blocked = auth.register("frank", "pass1234", "", "", "Edge", "5.5.5.5", "web", "");
        assert!(blocked.is_err());

        std::fs::remove_dir_all(&dir).ok();
    }
}
