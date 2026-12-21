use super::{AppState, Reply};
use crate::reply::Body;
use anyhow::{ensure, Result};
use flate2::{write::GzEncoder, Compression};
use rusqlite::{backup::Backup, Connection, OpenFlags};
use std::{
    fs,
    io::{self, Write},
    path::Path,
    sync::Mutex,
    time::Duration,
};
use tokio::sync::mpsc;

pub(super) static RUNNING: Mutex<()> = Mutex::new(());
type Sender = mpsc::Sender<io::Result<bytes::Bytes>>;
struct Sink(Sender);
impl Write for Sink {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.0
            .blocking_send(Ok(bytes::Bytes::copy_from_slice(buf)))
            .map_err(|_| io::Error::from(io::ErrorKind::BrokenPipe))?;
        Ok(buf.len())
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

pub(super) fn download(st: &AppState, qnap: bool) -> Reply {
    let dir = st.eng.store.data_dir.clone();
    let config = st.backup_config.clone();
    let (tx, rx) = mpsc::channel(16);
    let (ready, start) = std::sync::mpsc::channel();
    std::thread::spawn(move || {
        let Ok(_guard) = RUNNING.try_lock() else {
            return;
        };
        if super::restore::RESTARTING.load(std::sync::atomic::Ordering::SeqCst) { return; }
        if ready.send(()).is_err() {
            return;
        }
        if let Err(err) = pack(&dir, &config, qnap, Sink(tx.clone())) {
            tracing::warn!("backup interrupted: {err}");
            let _ = tx.blocking_send(Err(io::Error::other("backup interrupted")));
        }
    });
    if start.recv().is_err() {
        return Reply::error(409, "已有备份正在下载");
    }
    Reply::new(200)
        .header("Content-Type", "application/gzip")
        .header(
            "Content-Disposition",
            "attachment; filename=listening-room.tar.gz",
        )
        .header("Cache-Control", "private, no-store")
        .header("X-Accel-Buffering", "no")
        .with_body(Body::Stream(rx))
}

pub(super) fn convert(db: &mut Connection) -> Result<()> {
    let tx = db.transaction()?;
    let rows = tx
        .prepare(
            "SELECT id,json_extract(config_json,'$.subpath') FROM sources WHERE kind='webdav'",
        )?
        .query_map([], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, Option<String>>(1)?))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    for (id, path) in rows {
        let Some(rel) = path.as_deref().and_then(|p| p.strip_prefix("/115/")) else {
            continue;
        };
        ensure!(!rel.split('/').any(|s| s == ".."), "invalid mount");
        tx.execute("UPDATE sources SET kind='local',rate_limited=0,last_error='',config_json=json_object('path',?1) WHERE id=?2",
            rusqlite::params![format!("/music/{rel}"),id])?;
    }
    tx.commit()?;
    Ok(())
}

fn pack(dir: &Path, config: &serde_json::Value, qnap: bool, out: impl Write) -> Result<()> {
    let tmp = tempfile::tempdir_in(dir)?;
    let mut tar = tar::Builder::new(GzEncoder::new(out, Compression::fast()));
    tar.follow_symlinks(false);
    let cfg = tmp.path().join("config.json");
    fs::write(&cfg, serde_json::to_vec(config)?)?;
    tar.append_path_with_name(cfg, "config/config.json")?;
    for name in [
        "web_player.sqlite3",
        "web_accounts.sqlite3",
        "library_mirror.sqlite3",
        "relay_mirror.db",
    ] {
        let file = tmp.path().join(name);
        let src = Connection::open_with_flags(
            dir.join(name),
            OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NOFOLLOW,
        )?;
        let _ = src.pragma_update(None, "busy_timeout", 5000);
        let mut dst = Connection::open(&file)?;
        let _ = dst.pragma_update(None, "busy_timeout", 5000);
        Backup::new(&src, &mut dst)?.run_to_completion(1024, Duration::from_millis(5), None)?;
        drop(src);
        if name == "web_accounts.sqlite3" {
            dst.execute("DELETE FROM sessions", [])?;
        }
        if qnap && name == "web_player.sqlite3" {
            convert(&mut dst)?;
        }
        if name == "library_mirror.sqlite3" || name == "relay_mirror.db" {
            let _ = dst.execute_batch("DROP TABLE IF EXISTS mirror_tracks_fts;");
            let freelist: i64 = dst.query_row("PRAGMA freelist_count", [], |r| r.get(0)).unwrap_or(0);
            if freelist > 512 {
                let _ = dst.execute_batch("PRAGMA auto_vacuum = INCREMENTAL; VACUUM;");
            }
        }
        ensure!(dst.query_row("PRAGMA quick_check", [], |r| r.get::<_, String>(0))? == "ok");
        dst.close().map_err(|(_, e)| e)?;
        tar.append_path_with_name(&file, format!("data/{name}"))?;
        fs::remove_file(file)?;
    }
    for name in ["mirror_artwork", "ext_art_cache"] {
        let base = dir.join(name);
        if !base.try_exists()? || base.is_symlink() {
            continue;
        }
        for entry in fs::read_dir(&base)? {
            let entry = match entry {
                Ok(e) => e,
                Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
                Err(e) => return Err(e.into()),
            };
            let is_file = match entry.file_type() {
                Ok(ft) => ft.is_file(),
                Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
                Err(e) => return Err(e.into()),
            };
            if is_file {
                match tar.append_path_with_name(
                    entry.path(),
                    Path::new("data").join(name).join(entry.file_name()),
                ) {
                    Ok(()) => {}
                    Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
                    Err(e) => return Err(e.into()),
                }
            }
        }
    }
    tar.into_inner()?.finish()?;
    Ok(())
}
