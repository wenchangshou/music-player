//! Offline copies for manual recovery. The supervisor stops the old server
//! before this runs, and never replaces the live databases with these files.
use crate::bundle;
use anyhow::{bail, ensure, Context, Result};
use rusqlite::{
    backup::{Backup, StepResult},
    Connection, OpenFlags,
};
use serde_json::{json, Value};
use std::{
    fs::{self, File, OpenOptions},
    io::{self, Write},
    os::unix::fs::{MetadataExt, OpenOptionsExt, PermissionsExt},
    path::Path,
    time::Duration,
};

const DATABASES: [&str; 4] = [
    "web_player.sqlite3",
    "web_accounts.sqlite3",
    "library_mirror.sqlite3",
    "relay_mirror.db",
];
const MARKER: &str = "backup.json";
const KIND: &str = "lr-qnap-snapshot-v1";

// For SQLite, check sidecars too. O_NOFOLLOW on the main database alone
// doesn't cover every file SQLite can access when replaying WAL frames.
fn regular(path: &Path) -> Result<Option<u64>> {
    match path.symlink_metadata() {
        Ok(meta) => {
            ensure!(meta.is_file() && meta.nlink() == 1, "备份路径不是独立普通文件");
            Ok(Some(meta.len()))
        }
        Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(err) => Err(err.into()),
    }
}

fn small_file(path: &Path) -> Result<Option<Vec<u8>>> {
    if regular(path)?.is_none() {
        return Ok(None);
    }
    let f = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    Ok(Some(bundle::limited(f, 1024)?))
}

fn active_directory(root: &Path) -> Result<String> {
    ensure!(root.symlink_metadata()?.is_dir(), "数据目录异常");
    let Some(raw) = small_file(&root.join(".lr-current"))? else {
        return Ok(".".into());
    };
    let id = std::str::from_utf8(&raw)?.trim();
    ensure!(
        id.len() == 32 && id.bytes().all(|b| b.is_ascii_hexdigit()),
        "恢复目录标识无效"
    );
    let name = format!(".lr-version-{id}");
    ensure!(root.join(&name).symlink_metadata()?.is_dir(), "恢复目录异常");
    Ok(name)
}

fn copy_db(dir: &Path, target: &Path, name: &str) -> Result<()> {
    let source = dir.join(name);
    ensure!(regular(&source)?.unwrap_or(0) >= 100, "数据库缺失或为空");
    for suffix in ["-wal", "-shm", "-journal"] {
        regular(&dir.join(format!("{name}{suffix}")))?;
    }
    let src = Connection::open_with_flags(
        &source,
        OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NOFOLLOW,
    )?;
    src.busy_timeout(Duration::from_secs(2))?;
    let dest = target.join(name);
    let file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(&dest)?;
    let mut dst = Connection::open_with_flags(
        &dest,
        OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_NOFOLLOW,
    )?;
    {
        let job = Backup::new(&src, &mut dst)?;
        loop {
            match job.step(1024)? {
                StepResult::More => continue,
                StepResult::Done => break,
                _ => bail!("数据库仍在使用，已中止升级"),
            }
        }
    }
    // Keep each copy self-contained even when the source runs in WAL mode.
    dst.query_row("PRAGMA journal_mode=DELETE", [], |_| Ok(()))?;
    let check: String = dst.query_row("PRAGMA quick_check", [], |row| row.get(0))?;
    ensure!(check == "ok", "备份完整性检查失败");
    dst.close().map_err(|(_, err)| err)?;
    file.sync_all()?;
    Ok(())
}

fn prune(store: &Path, previous: &[u8]) -> Result<()> {
    let meta: Value = serde_json::from_slice(previous)?;
    let name = meta["directory"].as_str().context("备份目录标识缺失")?;
    let id = name.strip_prefix("backup-").context("备份目录标识错误")?;
    ensure!(
        id.len() == 16 && id.bytes().all(|b| b.is_ascii_alphanumeric()),
        "备份目录标识错误"
    );
    let old = store.join(name);
    ensure!(old.symlink_metadata()?.is_dir(), "原备份目录异常");
    ensure!(
        small_file(&old.join(MARKER))?.as_deref() == Some(previous),
        "原备份标识不匹配"
    );
    // Never recursively remove a directory or touch unknown files.
    for db in DATABASES {
        ensure!(regular(&old.join(db))?.is_some(), "原备份不完整");
    }
    ensure!(fs::read_dir(&old)?.count() == DATABASES.len() + 1, "原备份含其他文件");
    for db in DATABASES {
        fs::remove_file(old.join(db))?;
    }
    fs::remove_file(old.join(MARKER))?;
    fs::remove_dir(old)?;
    Ok(())
}

pub fn backup(root: &Path, store: &Path, version: &str) -> Result<()> {
    bundle::version(version)?;
    let active = active_directory(root)?;
    let store_meta = store.symlink_metadata()?;
    ensure!(
        store_meta.is_dir() && store_meta.mode() & 0o077 == 0,
        "升级目录权限不安全"
    );
    let pointer = store.join(MARKER);
    let previous = small_file(&pointer)?;
    if let Some(bytes) = &previous {
        ensure!(
            serde_json::from_slice::<Value>(bytes)?["type"] == KIND,
            "已有其他备份记录"
        );
    }
    let tmp = tempfile::Builder::new()
        .prefix("backup-")
        .rand_bytes(16)
        .permissions(fs::Permissions::from_mode(0o700))
        .tempdir_in(store)?;
    for name in DATABASES {
        copy_db(&root.join(&active), tmp.path(), name).with_context(|| format!("备份 {name} 失败"))?;
    }
    let name = tmp
        .path()
        .file_name()
        .and_then(|s| s.to_str())
        .context("备份目录异常")?;
    let data = serde_json::to_vec(&json!({"type": KIND, "directory": name, "version": version, "dataDir": active}))?;
    bundle::atomic(&tmp.path().join(MARKER), &data)?;
    let store_dir = File::open(store)?;
    store_dir.sync_all()?;
    // Leave TempDir cleanup armed on disk-full and rename errors. Disarm it
    // immediately after publication, even if the final directory sync fails.
    let mut next = tempfile::NamedTempFile::new_in(store)?;
    next.write_all(&data)?;
    next.as_file().sync_all()?;
    next.persist(&pointer)?;
    let _completed = tmp.keep();
    store_dir.sync_all()?;
    if let Some(bytes) = previous.filter(|bytes| *bytes != data) {
        if let Err(err) = prune(store, &bytes) {
            eprintln!("保留原升级备份：{err}");
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{os::unix::fs::symlink, path::PathBuf};

    fn populate(dir: &Path, value: i32) -> Result<()> {
        for db in DATABASES {
            let conn = Connection::open(dir.join(db))?;
            conn.execute("CREATE TABLE marker (n INTEGER)", [])?;
            conn.execute("INSERT INTO marker VALUES (?)", [value])?;
        }
        Ok(())
    }

    fn setup() -> Result<(tempfile::TempDir, PathBuf)> {
        let root = tempfile::tempdir()?;
        let store = root.path().join(".lr-updates");
        fs::create_dir(&store)?;
        fs::set_permissions(&store, fs::Permissions::from_mode(0o700))?;
        populate(root.path(), 1)?;
        Ok((root, store))
    }

    fn current(store: &Path, version: &str, value: i32) -> Result<PathBuf> {
        let bytes = fs::read(store.join(MARKER))?;
        let meta: Value = serde_json::from_slice(&bytes)?;
        assert_eq!(meta["version"], version);
        let dir = store.join(meta["directory"].as_str().unwrap());
        assert_eq!(fs::read(dir.join(MARKER))?, bytes);
        for db in DATABASES {
            let conn = Connection::open_with_flags(dir.join(db), OpenFlags::SQLITE_OPEN_READ_ONLY)?;
            let n: i32 = conn.query_row("SELECT n FROM marker", [], |row| row.get(0))?;
            assert_eq!(n, value);
        }
        Ok(dir)
    }

    #[test]
    fn selects_restored_data_and_retains_only_latest_valid_copy() -> Result<()> {
        let (tmp, store) = setup()?;
        let root = tmp.path();
        backup(root, &store, "0.8.6")?;
        let old = current(&store, "0.8.6", 1)?;
        let id = "ab".repeat(16);
        let restored = root.join(format!(".lr-version-{id}"));
        fs::create_dir(&restored)?;
        populate(&restored, 2)?;
        fs::write(root.join(".lr-current"), format!("{id}\n"))?;
        backup(root, &store, "0.8.7")?;
        assert!(!old.exists());
        let last = current(&store, "0.8.7", 2)?;
        fs::write(restored.join(DATABASES[3]), [42u8; 4096])?;
        assert!(backup(root, &store, "0.8.8").is_err());
        assert_eq!(current(&store, "0.8.7", 2)?, last);
        assert_eq!(fs::read_dir(&store)?.count(), 2);
        Ok(())
    }

    #[test]
    fn includes_committed_wal_and_preserves_unrecognized_files() -> Result<()> {
        let (tmp, store) = setup()?;
        let mut live = Vec::new();
        for db in DATABASES {
            let conn = Connection::open(tmp.path().join(db))?;
            conn.execute_batch("PRAGMA journal_mode=WAL; UPDATE marker SET n = 3;")?;
            live.push(conn);
        }
        backup(tmp.path(), &store, "0.8.6")?;
        let old = current(&store, "0.8.6", 3)?;
        fs::write(old.join("keep"), b"user")?;
        backup(tmp.path(), &store, "0.8.7")?;
        assert_eq!(fs::read(old.join("keep"))?, b"user");
        let next = current(&store, "0.8.7", 3)?;
        fs::remove_file(next.join(MARKER))?;
        backup(tmp.path(), &store, "0.8.8")?;
        assert!(next.join(DATABASES[0]).is_file());
        Ok(())
    }

    #[test]
    fn rejects_invalid_pointer_links_and_missing_databases() -> Result<()> {
        let (tmp, store) = setup()?;
        let root = tmp.path();
        let pointer = root.join(".lr-current");
        let id = "ef".repeat(16);
        fs::write(&pointer, "../invalid")?;
        assert!(backup(root, &store, "0.8.6").is_err());
        fs::write(&pointer, &id)?;
        symlink(root, root.join(format!(".lr-version-{id}")))?;
        assert!(backup(root, &store, "0.8.6").is_err());
        fs::remove_file(pointer)?;
        let wal = root.join(format!("{}-wal", DATABASES[0]));
        symlink(root.join(DATABASES[1]), &wal)?;
        assert!(backup(root, &store, "0.8.6").is_err());
        fs::remove_file(wal)?;
        let main = root.join(DATABASES[0]);
        fs::remove_file(&main)?;
        assert!(backup(root, &store, "0.8.6").is_err());
        symlink(root.join(DATABASES[1]), main)?;
        assert!(backup(root, &store, "0.8.6").is_err());
        assert_eq!(fs::read_dir(store)?.count(), 0);
        Ok(())
    }
}
