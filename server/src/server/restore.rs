use super::{backup, AppState, Reply, Req, Session};
use crate::util;
use anyhow::{ensure, Result};
use rusqlite::Connection;
use serde_json::{json, Value};
use std::{
    fs,
    io::{self, Read, Write},
    path::Path,
    sync::Mutex,
    time::{Duration, Instant},
};

const MAX: u64 = 8 << 30;
pub(super) static RESTARTING: std::sync::atomic::AtomicBool =
    std::sync::atomic::AtomicBool::new(false);
static UPLOAD: Mutex<Option<Upload>> = Mutex::new(None);

pub(super) fn busy() -> bool {
    RESTARTING.load(std::sync::atomic::Ordering::SeqCst)
        || UPLOAD.try_lock().map_or(true, |slot| {
            slot.as_ref().is_some_and(|u| u.checking || u.updated.elapsed().as_secs() < 1800)
        })
}

struct Upload {
    id: String,
    owner: String,
    updated: Instant,
    temp: tempfile::TempDir,
    size: u64,
    offset: u64,
    preview: Option<Value>,
    error: Option<String>,
    checking: bool,
}

fn inspect(dir: &Path, local: bool) -> Result<Value> {
    let file = dir.join("upload");
    let mut archive = tar::Archive::new(
        flate2::read::MultiGzDecoder::new(fs::File::open(&file)?).take((16 << 30) + 1),
    );
    let mut covers = 0;
    let mut total: u64 = 0;
    let mut skipped = std::collections::HashSet::new();
    for item in archive.entries()? {
        let mut entry = item?;
        let path = entry
            .path()?
            .to_str()
            .ok_or_else(|| anyhow::anyhow!("path"))?
            .to_owned();
        let path = path.trim_end_matches('/');
        let kind = entry.header().entry_type();
        if kind.is_dir() {
            ensure!(matches!(
                path,
                "data" | "config" | "data/mirror_artwork" | "data/ext_art_cache"
            ));
            continue;
        }
        ensure!(kind.is_file());
        total = total.checked_add(entry.size()).ok_or_else(|| anyhow::anyhow!("归档大小溢出"))?;
        ensure!(total <= 15 << 30);
        let dest = match path {
            "data/web_player.sqlite3"
            | "data/web_accounts.sqlite3"
            | "data/library_mirror.sqlite3"
            | "data/relay_mirror.db" => &path[5..],
            "config/config.json" => {
                ensure!(entry.size() <= 8 << 20);
                "config.json"
            }
            "check.sh" | "compose.yaml" => {
                ensure!(skipped.insert(path.to_owned()) && entry.size() < 64 << 20);
                continue;
            }
            _ => {
                let parts = path.split('/').collect::<Vec<_>>();
                ensure!(
                    matches!(&parts[..],["data","mirror_artwork"|"ext_art_cache",name] if !matches!(*name,"."|".."|"") && !name.contains('\\'))
                );
                covers += 1;
                ensure!(covers <= 250000 && entry.size() <= 64 << 20);
                fs::create_dir_all(dir.join(parts[1]))?;
                &path[5..]
            }
        };
        let mut out = fs::File::create_new(dir.join(dest))?;
        ensure!(io::copy(&mut entry, &mut out)? == entry.size());
    }
    let mut stream = archive.into_inner();
    io::copy(&mut stream, &mut io::sink())?;
    ensure!(stream.limit() > 0);
    let config: Value = serde_json::from_slice(&fs::read(dir.join("config.json"))?)?;
    ensure!(config.is_object());
    let open = |name: &str| -> Result<Connection> {
        let db = Connection::open_with_flags(
            dir.join(name),
            rusqlite::OpenFlags::SQLITE_OPEN_READ_WRITE,
        )?;
        db.execute_batch("PRAGMA trusted_schema=OFF;PRAGMA cache_size=-4096;")?;
        ensure!(db.query_row("PRAGMA quick_check", [], |r| r.get::<_, String>(0))? == "ok");
        Ok(db)
    };
    let count = |db: &Connection, sql: &str| db.query_row(sql, [], |r| r.get::<_, i64>(0));
    for name in ["library_mirror.sqlite3", "relay_mirror.db"] {
        open(name)?.prepare("SELECT * FROM mirror_tracks LIMIT 1")?;
    }
    let auth = open("web_accounts.sqlite3")?;
    ensure!(
        count(
            &auth,
            "SELECT count(*) FROM users WHERE role='admin' AND disabled=0 AND pending=0"
        )? > 0
    );
    auth.execute("DELETE FROM sessions", [])?;
    let users = count(&auth, "SELECT count(*) FROM users")?;
    let mut db = open("web_player.sqlite3")?;
    crate::sources::Store::strip_personal_sync(&db)?;
    if local {
        backup::convert(&mut db)?;
    }
    let tracks = count(&db, "SELECT count(*) FROM source_tracks")?;
    let sources = count(&db, "SELECT count(*) FROM sources")?;
    let paths = db
        .prepare("SELECT json_extract(config_json,'$.path') FROM sources WHERE kind='local'")?
        .query_map([], |r| r.get::<_, String>(0))?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let missing: Vec<_> = paths.iter().filter(|p| !Path::new(p).is_dir()).collect();
    fs::remove_file(file)?;
    Ok(
        json!({"users":users,"tracks":tracks,"sources":sources,"covers":covers,"missing":missing,"local":paths.len()}),
    )
}

pub(super) fn request(st: &AppState, r: &Req, s: &Session) -> Reply {
    let Some(root) = &st.restore_root else {
        return Reply::error(403, "此服务未启用恢复，请使用新版 NAS 镜像");
    };
    if r.h("x-restore-request") != "1" || r.h("sec-fetch-site") == "cross-site" {
        return Reply::error(403, "请从管理后台操作");
    }
    if RESTARTING.load(std::sync::atomic::Ordering::SeqCst) {
        return Reply::error(409, "正在重启");
    }
    let action = r.q("action");
    let mut slot = match UPLOAD.try_lock() {
        Ok(g) => g,
        Err(_) => return Reply::error(409, "正在校验，请稍后再试"),
    };
    let info = || serde_json::from_slice::<Value>(&r.body).unwrap_or_default();
    if action == "start" {
        let body = info();
        let password = util::s(&body, "password");
        let ip = r.client_ip();
        if password.is_empty()
            || password.len() > 1024
            || st
                .eng
                .auth
                .confirm_password(s.username.clone(), &password, &ip)
                .is_err()
        {
            return Reply::error(403, "管理员密码错误或尝试过于频繁");
        }
        let size = body["size"].as_u64().unwrap_or(0);
        if !(1..=MAX).contains(&size) {
            return Reply::error(400, "请选择 8 GiB 以内的完整备份包");
        }
        if let Some((_, avail, _)) = crate::audio::cache_disk(root) {
            let need = size.saturating_mul(2).saturating_add(256 << 20);
            if avail < need {
                return Reply::error(
                    507,
                    &format!(
                        "磁盘剩余空间不足（当前可用 {} MiB，恢复需要约 {} MiB）",
                        avail >> 20,
                        need >> 20
                    ),
                );
            }
        }
        if slot.as_ref().is_some_and(|u| u.checking) {
            return Reply::error(409, "正在校验上传的备份，请稍候");
        }
        if slot
            .as_ref()
            .is_some_and(|u| u.owner != s.id && u.updated.elapsed().as_secs() < 1800)
        {
            return Reply::error(409, "其他管理员正在恢复");
        }
        let Ok(temp) = tempfile::Builder::new()
            .prefix(".lr-upload-")
            .tempdir_in(root)
        else {
            return Reply::error(500, "无法写入数据目录");
        };
        let id = util::token_hex(16);
        *slot = Some(Upload {
            id: id.clone(),
            owner: s.id.clone(),
            updated: Instant::now(),
            temp,
            size,
            offset: 0,
            preview: None,
            error: None,
            checking: false,
        });
        let timer_id = id.clone();
        std::thread::spawn(move || loop {
            std::thread::sleep(Duration::from_secs(300));
            if let Ok(mut slot) = UPLOAD.lock() {
                if slot.as_ref().is_none_or(|u| u.id != timer_id) {
                    break;
                }
                if slot
                    .as_ref()
                    .is_some_and(|u| !u.checking && u.updated.elapsed().as_secs() >= 1800)
                {
                    *slot = None;
                    break;
                }
            }
        });
        return r.json(200, &json!({"id":id}));
    }
    let Some(up) = slot.as_mut().filter(|u| {
        u.id == r.h("x-restore-id") && u.owner == s.id && u.updated.elapsed().as_secs() < 1800
    }) else {
        return Reply::error(409, "上传会话已失效，请重新选择备份");
    };
    up.updated = Instant::now();
    match action {
        "cancel" => {
            if up.checking {
                return Reply::error(409, "正在校验备份，请等待校验结束");
            }
            *slot = None;
            r.json(200, &json!({"ok":true}))
        }
        "chunk" if up.preview.is_none() && up.offset < up.size => {
            if r.h("x-offset").parse::<u64>().ok() != Some(up.offset)
                || r.body.is_empty()
                || up.offset + r.body.len() as u64 > up.size
            {
                return Reply::error(400, "分片位置错误");
            }
            if fs::OpenOptions::new()
                .create(true)
                .append(true)
                .open(up.temp.path().join("upload"))
                .and_then(|mut f| f.write_all(&r.body))
                .is_err()
            {
                *slot = None;
                return Reply::error(500, "写入失败，请检查存储空间");
            }
            up.offset += r.body.len() as u64;
            r.json(200, &json!({"offset":up.offset}))
        }
        "inspect" if up.offset == up.size && up.preview.is_none() && !up.checking => {
            up.checking = true;
            let local = info()["qnap"] == true;
            let id = up.id.clone();
            let path = up.temp.path().to_owned();
            std::thread::spawn(move || {
                let result = inspect(&path, local);
                if let Ok(mut slot) = UPLOAD.lock() {
                    if let Some(u) = slot.as_mut().filter(|u| u.id == id) {
                        u.checking = false;
                        match result {
                            Ok(v) => {
                                u.preview = Some(v);
                                u.error = None;
                            }
                            Err(e) => {
                                tracing::warn!("restore validation: {e}");
                                u.preview = Some(Value::Null);
                                u.error = Some(util::clip(&e.to_string(), 200));
                            }
                        }
                    }
                }
            });
            r.json(202, &json!({"checking":true}))
        }
        "status" if up.checking => r.json(202, &json!({"checking":true})),
        "status" if up.preview.is_some() => {
            if let Some(v @ Value::Object(_)) = &up.preview {
                r.json(200, v)
            } else {
                let detail = up.error.clone().unwrap_or_default();
                *slot = None;
                let msg = if detail.is_empty() {
                    "校验失败，请检查完整备份、管理员账号及剩余空间".to_string()
                } else {
                    format!("校验失败（{detail}），请检查完整备份、管理员账号及剩余空间")
                };
                Reply::error(400, &msg)
            }
        }
        "apply" if matches!(up.preview, Some(Value::Object(_))) && info()["confirm"] == true => {
            let Ok(guard) = backup::RUNNING.try_lock() else {
                return Reply::error(409, "请等待备份下载完成");
            };
            let dest = root.join(format!(".lr-version-{}", up.id));
            if fs::rename(up.temp.path(), dest).is_err() {
                return Reply::error(500, "无法保存恢复版本");
            }
            let id = up.id.clone();
            st.eng
                .logs
                .add("INFO", "backup", "确认恢复并重启服务", &s.username);
            st.eng.checkpoint_all_wals();
            RESTARTING.store(true, std::sync::atomic::Ordering::SeqCst);
            drop(guard);
            std::thread::spawn(move || {
                std::thread::sleep(Duration::from_secs(2));
                #[cfg(unix)]
                {
                    use std::os::unix::process::CommandExt;
                    if let Ok(exe) = std::env::current_exe() {
                        let err = std::process::Command::new(exe)
                            .args(std::env::args_os().skip(1))
                            .env("LR_RESTORE_CANDIDATE", id)
                            .exec();
                        tracing::error!("restore restart failed: {err}");
                    }
                }
                std::process::exit(1);
            });
            *slot = None;
            r.json(200, &json!({"ok":true}))
        }
        _ => Reply::error(400, "恢复步骤或上传长度不正确"),
    }
}
