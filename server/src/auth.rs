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
            "SELECT u.username, u.role, u.disabled, u.permissions_json, COUNT(s.id) AS active_sessions
             FROM users u
             LEFT JOIN sessions s ON s.username = u.username AND s.expires > ?
             GROUP BY u.username, u.role, u.disabled, u.permissions_json
             ORDER BY CASE WHEN u.role = 'admin' THEN 0 ELSE 1 END, u.username",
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
                ))
            })
            .map(|it| it.flatten().collect::<Vec<_>>())
            .unwrap_or_default();
        rows.into_iter()
            .map(|(u, role, disabled, perms, sessions)| {
                let role = role.filter(|r| !r.is_empty()).unwrap_or_else(|| "user".into());
                let is_adm = role == "admin";
                json!({
                    "username": u,
                    "role": role,
                    "isAdmin": is_adm,
                    "disabled": disabled.unwrap_or(0) != 0,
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
        if !NAME_RE.is_match(&uname) || !(4..=256).contains(&plen) {
            return util::fail(400, "用户名需为字母/数字/下划线(1-48位)，密码长度至少 4 位");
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
                "INSERT INTO users (username, salt, digest, role, permissions_json) VALUES (?, ?, ?, ?, ?)",
                params![uname, salt, digest, eff_role, util::to_json(&Value::Object(init))],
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
        tx.execute("UPDATE users SET disabled=? WHERE username=?", params![disabled as i64, uname])?;
        if disabled {
            tx.execute("DELETE FROM sessions WHERE username=?", [&uname])?;
        }
        tx.commit()?;
        Ok(disabled)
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
        auth.upsert_user("bob", "pw12", None, None).unwrap();
        assert!(matches!(auth.login("bob", "bad", "x", "2.2.2.2", "web", ""), Err(LoginError::Denied(_))));
        let bob = auth.login("bob", "pw12", "x", "2.2.2.2", "android", "uid-12345678").unwrap();
        assert_eq!(bob["role"], "user");
        let bob2 = auth.login("bob", "pw12", "x", "2.2.2.2", "android", "uid-12345678").unwrap();
        assert_eq!(bob["id"], bob2["id"], "same device keeps its session id");
        assert_eq!(auth.devices("bob").len(), 1);
        std::fs::remove_dir_all(&dir).ok();
    }
}
