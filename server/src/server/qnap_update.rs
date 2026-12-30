//! Public, content-addressed QNAP releases and a local admin-only controller.
//! The server forwards only an action and the exact artifact the admin approved.
use super::{admin, backup, restore, AppState, Reply, Req};
use serde_json::{json, Value};
use std::fs::File;
use std::io::{self, Read};
use std::path::Path;

fn digest(s: &str) -> bool {
    s.len() == 64 && s.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn valid_version(s: &str) -> bool {
    s.len() <= 32
        && s.split('.').count() == 3
        && s.split('.')
            .all(|n| !n.is_empty() && n.bytes().all(|b| b.is_ascii_digit()) && n.parse::<u32>().is_ok())
}

fn busy_reason(st: &AppState) -> &'static str {
    let eng = &st.eng;
    if restore::busy() {
        "备份正在上传或恢复，请稍后升级"
    } else if backup::RUNNING.try_lock().is_err() {
        "正在备份，请稍后升级"
    } else if eng.store.prefer_playback() || eng.cache.active_jobs() > 0 {
        "正在播放或缓存音乐，请暂停并稍候再升级"
    } else if eng.downloads.has_active() {
        "正在下载音乐，请等待下载完成后升级"
    } else if eng.store.is_scanning() || eng.store.try_index_edit_guard().is_none() {
        "曲库正在扫描或整理，请稍后升级"
    } else {
        ""
    }
}

fn command(r: &Req, body: Option<&Value>) -> Result<Value, Reply> {
    let Some(body) = body else {
        return Ok(json!({"action":"status"}));
    };
    let mime = r.h("content-type").split(';').next().unwrap_or("").trim();
    if r.h("x-qnap-update") != "1"
        || !matches!(r.h("sec-fetch-site"), "" | "none" | "same-origin")
        || !mime.eq_ignore_ascii_case("application/json")
    {
        return Err(Reply::error(403, "请从本机管理后台发起升级操作"));
    }
    let fields = body.as_object().map_or(0, |o| o.len());
    match body["action"].as_str() {
        Some("check") if fields == 1 => Ok(json!({"action":"check"})),
        Some("upgrade")
            if fields == 3
                && body["version"].as_str().is_some_and(valid_version)
                && body["sha256"].as_str().is_some_and(digest) =>
        {
            Ok(json!({"action":"upgrade", "version":body["version"], "sha256":body["sha256"]}))
        }
        _ => Err(Reply::error(400, "升级操作或版本信息无效，请刷新后再试")),
    }
}

pub(super) fn handle(st: &AppState, r: &Req, body: Option<&Value>) -> Reply {
    let session = match admin(st, r) {
        Ok(s) => s,
        Err(e) => return e,
    };
    let request = match command(r, body) {
        Ok(cmd) => cmd,
        Err(e) => return e,
    };
    let socket = std::env::var_os("LR_QNAP_UPDATE_SOCKET").filter(|s| cfg!(unix) && !s.is_empty());
    let Some(socket) = socket else {
        return if body.is_none() {
            r.json(200, &json!({"enabled":false}))
        } else {
            Reply::error(404, "当前服务未启用 QNAP 升级")
        };
    };
    let busy = busy_reason(st);
    if request["action"] == "upgrade" && !busy.is_empty() {
        return Reply::error(409, busy);
    }
    let Ok(mut response @ Value::Object(_)) = invoke(Path::new(&socket), &request) else {
        return Reply::error(503, "暂时无法连接本机升级服务，请稍后刷新");
    };
    if let Some(error) = response["error"].as_str() {
        let status = response["status"]
            .as_u64()
            .filter(|n| (400..600).contains(n))
            .unwrap_or(502);
        return Reply::error(status as u16, error);
    }
    if request["action"] == "upgrade" {
        let version = request["version"].as_str().unwrap_or_default();
        st.eng.logs.add(
            "INFO",
            "update",
            &format!("请求升级 QNAP 至 {version}"),
            &session.username,
        );
    }
    response["enabled"] = json!(true);
    response["busy"] = json!(!busy.is_empty());
    response["busyReason"] = json!(busy);
    r.json(200, &response)
}

// Routes execute on axum's blocking pool. Use its reactor to enforce a single
// deadline across connect, write and read, including a full socket backlog.
#[cfg(unix)]
fn invoke(socket: &Path, request: &Value) -> io::Result<Value> {
    use std::os::unix::fs::FileTypeExt;
    use std::time::Duration;
    use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
    use tokio::net::UnixStream;
    use tokio::runtime::{Builder, Handle};

    if !socket.is_absolute() || !socket.symlink_metadata()?.file_type().is_socket() {
        return Err(io::Error::from(io::ErrorKind::InvalidInput));
    }
    let exchange = async {
        const LIMIT: u64 = 64 * 1024;
        let mut stream = UnixStream::connect(socket).await?;
        let mut data = serde_json::to_vec(request)?;
        data.push(b'\n');
        stream.write_all(&data).await?;
        data.clear();
        BufReader::new(stream.take(LIMIT + 1))
            .read_until(b'\n', &mut data)
            .await?;
        if data.len() > LIMIT as usize || !data.ends_with(b"\n") {
            return Err(io::Error::from(io::ErrorKind::InvalidData));
        }
        Ok(serde_json::from_slice(&data)?)
    };
    let deadline = async { tokio::time::timeout(Duration::from_secs(3), exchange).await? };
    match Handle::try_current() {
        Ok(handle) => handle.block_on(deadline),
        Err(_) => Builder::new_current_thread().enable_all().build()?.block_on(deadline),
    }
}

#[cfg(not(unix))]
fn invoke(_: &Path, _: &Value) -> io::Result<Value> {
    Err(io::Error::from(io::ErrorKind::Unsupported))
}

#[cfg(unix)]
fn open_release(root: &Path, arch: &str, name: &str) -> io::Result<File> {
    use std::ffi::CString;
    use std::os::fd::{AsRawFd, FromRawFd};
    use std::os::unix::fs::OpenOptionsExt;

    // Resolve each component against an already-open directory. Reading from
    // the same descriptor that was checked avoids reopen races on publication.
    let mut dir = File::options()
        .read(true)
        .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW)
        .open(root)?;
    for (part, flag) in [
        ("qnap", libc::O_DIRECTORY),
        (arch, libc::O_DIRECTORY),
        (name, libc::O_NONBLOCK),
    ] {
        let path = CString::new(part)?;
        let flags = libc::O_RDONLY | libc::O_CLOEXEC | libc::O_NOFOLLOW | flag;
        // SAFETY: dir and the NUL-terminated path remain live across openat.
        let fd = unsafe { libc::openat(dir.as_raw_fd(), path.as_ptr(), flags) };
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: openat returned a new descriptor, transferred exactly once.
        dir = unsafe { File::from_raw_fd(fd) };
    }
    Ok(dir)
}

#[cfg(not(unix))]
fn open_release(root: &Path, arch: &str, name: &str) -> io::Result<File> {
    let dir = root.join("qnap");
    let arch = dir.join(arch);
    let file = arch.join(name);
    for path in [root, &dir, &arch, &file] {
        if path.symlink_metadata()?.is_symlink() {
            return Err(io::Error::from(io::ErrorKind::InvalidInput));
        }
    }
    File::open(file)
}

pub(super) fn release(root: &Path, path: &str, head: bool) -> Reply {
    let missing = || Reply::error(404, "暂无此 QNAP 更新包");
    let Some((arch, name)) = path.strip_prefix("/updates/qnap/").and_then(|s| s.split_once('/')) else {
        return missing();
    };
    if !matches!(arch, "amd64" | "arm64") {
        return missing();
    }
    let (limit, mime, cache) = if name == "latest.json" {
        (32 * 1024, "application/json", "no-store")
    } else if name.strip_suffix(".tar.gz").is_some_and(digest) {
        (
            128 * 1024 * 1024,
            "application/gzip",
            "public, max-age=31536000, immutable",
        )
    } else {
        return missing();
    };
    let Ok(file) = open_release(root, arch, name) else {
        return missing();
    };
    let Ok(meta) = file.metadata() else { return missing() };
    if !meta.is_file() || !(1..=limit).contains(&meta.len()) {
        return missing();
    }
    let reply = Reply::new(200)
        .header("Content-Type", mime)
        .header("Content-Length", meta.len().to_string())
        .header("Cache-Control", cache);
    if head {
        return reply;
    }
    let (stream, tx) = Reply::stream(200);
    std::thread::spawn(move || {
        let mut reader = file.take(meta.len());
        let mut buf = vec![0; 128 * 1024];
        while let Ok(n) = reader.read(&mut buf) {
            if n == 0 || !tx.send(&buf[..n]) {
                break;
            }
        }
    });
    reply.with_body(stream.body)
}
