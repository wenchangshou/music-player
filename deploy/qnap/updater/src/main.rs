//! QNAP PID 1. Network activity can only stage a package. Only the local
//! authenticated admin route can request a change to the active version.
mod bundle;
mod control;
mod snapshot;

use anyhow::{bail, ensure, Context, Result};
use bundle::{version, Bundle};
use control::Controller;
use reqwest::blocking::Client;
use signal_hook::consts::{SIGINT, SIGTERM};
use std::{
    env,
    ffi::OsString,
    fs::{self, File},
    io,
    os::unix::{
        fs::{DirBuilderExt, OpenOptionsExt},
        process::CommandExt,
    },
    path::{Path, PathBuf},
    process::{Child, Command, ExitCode},
    sync::{
        atomic::{AtomicBool, Ordering},
        mpsc::RecvTimeoutError,
        Arc,
    },
    thread,
    time::{Duration, Instant},
};
use tempfile::TempDir;

const SERVER: &str = "/usr/local/bin/listening-room";
const POLL: Duration = Duration::from_millis(200);

fn option(args: &[OsString], name: &str, var: &str, default: &str) -> String {
    for (i, v) in args.iter().enumerate() {
        if v == name {
            if let Some(value) = args.get(i + 1) {
                return value.to_string_lossy().into_owned();
            }
        }
        if let Some(value) = v.to_string_lossy().strip_prefix(&format!("{name}=")) {
            return value.to_string();
        }
    }
    env::var(var).unwrap_or_else(|_| default.into())
}

struct App {
    version: String,
    installed: Option<(Bundle, TempDir)>,
}
impl App {
    fn prepare(c: &Controller, b: Bundle) -> Result<Self> {
        ensure!(version(&b.meta.version)? > version(&c.builtin)?, "已被内置版本取代");
        let dir = b.extract(&c.store)?;
        Ok(Self {
            version: b.meta.version.clone(),
            installed: Some((b, dir)),
        })
    }
    fn record(&self, c: &Controller, name: &str) -> Result<()> {
        let path = c.store.join(name);
        if let Some((b, _)) = &self.installed {
            bundle::atomic(&path, &b.envelope)
        } else {
            match fs::remove_file(path) {
                Ok(()) => File::open(&c.store)?.sync_all()?,
                Err(e) if e.kind() == io::ErrorKind::NotFound => {}
                Err(e) => return Err(e.into()),
            }
            Ok(())
        }
    }
    fn command(&self, rt: &Runtime) -> Command {
        let mut command = if let Some((_, dir)) = &self.installed {
            let mut cmd = Command::new(dir.path().join("server"));
            cmd.env("TIDAL_REMOTE_ASSETS", dir.path().join("assets"))
                .env("LISTENING_ROOM_ADMIN_ASSETS", dir.path().join("admin"));
            // clap flags override the environment. Do not mix the new binary
            // with web pages from a previous image's explicit asset path.
            let mut args = rt.args.iter();
            while let Some(arg) = args.next() {
                let value = arg.to_string_lossy();
                if value == "--assets" || value == "--admin-assets" {
                    args.next();
                } else if !value.starts_with("--assets=") && !value.starts_with("--admin-assets=") {
                    cmd.arg(arg);
                }
            }
            cmd
        } else {
            let mut cmd = Command::new(SERVER);
            cmd.args(&rt.args);
            cmd
        };
        command
            .env("LR_QNAP_UPDATE_SOCKET", &rt.socket)
            .env("WEB_PLAYER_DATA_DIR", &rt.root)
            .process_group(0);
        command
    }
}

struct Runtime {
    root: PathBuf,
    socket: PathBuf,
    args: Vec<OsString>,
    quit: Arc<AtomicBool>,
    url: String,
    http: Client,
}
impl Runtime {
    fn stopping(&self) -> bool {
        self.quit.load(Ordering::Relaxed)
    }

    fn healthy(&self, expected: &str) -> Result<()> {
        let get = |path: &str| self.http.get(format!("{}{path}", self.url)).send();
        let res = get("/health")?;
        ensure!(
            res.status() == 200
                && res
                    .headers()
                    .get("x-server-version")
                    .and_then(|v| v.to_str().ok())
                    .is_some_and(|s| s.starts_with(&format!("{expected}-"))),
            "启动版本不匹配"
        );
        let value: serde_json::Value = serde_json::from_slice(&bundle::limited(res, 4096)?)?;
        ensure!(value["ok"] == true, "健康检查未通过");
        for path in ["/app.js", "/admin/"] {
            ensure!(
                self.http.head(format!("{}{path}", self.url)).send()?.status() == 200,
                "资源不可用 {path}"
            );
        }
        ensure!(get("/admin/api/qnap-update")?.status() == 401, "升级接口未就绪");
        Ok(())
    }

    fn start(&self, app: &App) -> Result<Child> {
        ensure!(!self.stopping(), "容器正在停止");
        let mut child = app.command(self).spawn().context("无法启动应用")?;
        let deadline = Instant::now() + Duration::from_secs(90);
        loop {
            if let Some(status) = child.try_wait()? {
                bail!("服务 {} 提前退出 {status}", app.version)
            }
            if self.stopping() {
                stop(&mut child)?;
                bail!("容器正在停止")
            }
            match self.healthy(&app.version) {
                Ok(()) => {
                    thread::sleep(POLL);
                    if let Some(status) = child.try_wait()? {
                        bail!("应用启动后退出 {status}")
                    }
                    eprintln!("QNAP Home {} ready", app.version);
                    return Ok(child);
                }
                Err(e) if Instant::now() >= deadline => {
                    stop(&mut child)?;
                    return Err(e.context("启动检查超时"));
                }
                Err(_) => thread::sleep(POLL),
            }
        }
    }

    fn boot(&self, c: &Controller) -> Result<(App, Child)> {
        let mut failed = false;
        if c.store.join("active.json").try_exists()? {
            for name in ["active.json", "previous.json"] {
                let Some(b) = c.cached(name) else {
                    failed = true;
                    continue;
                };
                if version(&b.meta.version)? <= version(&c.builtin)? {
                    break;
                }
                let running = App::prepare(c, b.clone()).and_then(|app| {
                    c.running(&app.version, "installing", "正在启动服务");
                    self.start(&app).map(|child| (app, child))
                });
                match running {
                    Ok((app, child)) => {
                        if failed {
                            app.record(c, "active.json")?
                        }
                        status(c, &app, failed);
                        return Ok((app, child));
                    }
                    Err(e) => {
                        if self.stopping() {
                            return Err(e);
                        }
                        if name == "active.json" {
                            let _ = bundle::atomic(&c.store.join("failed.json"), &b.envelope);
                        }
                        failed = true;
                        eprintln!("QNAP {name}: {e:#}");
                    }
                }
            }
        }
        let app = App {
            version: c.builtin.clone(),
            installed: None,
        };
        c.running(&app.version, "installing", "正在启动服务");
        let child = self.start(&app)?;
        app.record(c, "active.json")?;
        status(c, &app, failed);
        Ok((app, child))
    }

    fn install(&self, c: &Controller, app: &mut App, child: &mut Child, approved: Bundle) -> Result<()> {
        // Recheck the administrator's precise artifact before touching the live service.
        let prepared = (|| {
            let b = Bundle::signed(approved.envelope, &c.key)?;
            ensure!(version(&b.meta.version)? > version(&app.version)?, "版本已变化");
            App::prepare(c, b)
        })();
        let candidate = match prepared {
            Ok(a) => a,
            Err(e) => {
                eprintln!("QNAP preflight: {e:#}");
                c.running(&app.version, "error", "安装前校验失败，当前服务未变更。请重新检查更新");
                return Ok(());
            }
        };
        if self.stopping() {
            return Ok(());
        }
        stop(child)?;
        let attempt = (|| -> Result<Child> {
            snapshot::backup(&self.root, &c.store, &app.version).context("升级前备份失败")?;
            let mut new = self.start(&candidate)?;
            if let Err(e) = app
                .record(c, "previous.json")
                .and_then(|_| candidate.record(c, "active.json"))
            {
                stop(&mut new)?;
                app.record(c, "active.json")?;
                return Err(e.context("更新版本记录失败"));
            }
            Ok(new)
        })();
        let _ = fs::remove_file(c.store.join("ready.json"));
        match attempt {
            Ok(new) => {
                *child = new;
                *app = candidate;
                let _ = fs::remove_file(c.store.join("failed.json"));
                c.collect_old();
                c.running(&app.version, "idle", "升级完成，服务已恢复");
            }
            Err(e) => {
                eprintln!("QNAP rollback: {e:#}");
                if self.stopping() {
                    return Ok(());
                }
                let _ = candidate.record(c, "failed.json");
                *child = self.start(app)?;
                c.rollback(&app.version);
            }
        }
        Ok(())
    }
}

fn status(c: &Controller, app: &App, failed: bool) {
    if failed {
        c.running(&app.version, "rollback", "已安装版本无法启动，已回退到可用版本")
    } else {
        c.running(&app.version, "idle", "")
    }
}

fn stop(child: &mut Child) -> Result<()> {
    if child.try_wait()?.is_some() {
        return Ok(());
    }
    // Allow the server to finish requests and checkpoint SQLite WALs.
    let pid = child.id() as libc::pid_t;
    unsafe {
        libc::kill(pid, SIGTERM);
    }
    let until = Instant::now() + Duration::from_secs(20);
    while Instant::now() < until {
        if child.try_wait()?.is_some() {
            // Also stop any remaining transcoders in the old process group.
            unsafe {
                libc::kill(-pid, libc::SIGTERM);
            }
            return Ok(());
        }
        thread::sleep(Duration::from_millis(80));
    }
    unsafe {
        libc::kill(-pid, libc::SIGKILL);
    }
    child.wait()?;
    Ok(())
}

fn lock_store(store: &Path) -> Result<File> {
    match fs::DirBuilder::new().mode(0o700).create(store) {
        Ok(()) => {}
        Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {}
        Err(e) => return Err(e.into()),
    }
    let lock = File::options()
        .read(true)
        .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW)
        .open(store)?;
    lock.try_lock()
        .context("此数据目录已由其他升级服务使用，或不支持文件锁")?;
    Ok(lock)
}

fn run(args: Vec<OsString>, quit: Arc<AtomicBool>) -> Result<ExitCode> {
    let root = PathBuf::from(option(&args, "--data-dir", "WEB_PLAYER_DATA_DIR", "/data"));
    let port: u16 = option(&args, "--port", "WEB_PLAYER_PORT", "8880").parse()?;
    let host = option(&args, "--host", "WEB_PLAYER_HOST", "0.0.0.0");
    let host = match host.as_str() {
        "0.0.0.0" => "127.0.0.1",
        "[::]" => "[::1]",
        h => h,
    };
    let builtin = fs::read_to_string("/etc/listening-room/builtin.version")?
        .trim()
        .to_string();
    version(&builtin)?;
    let key = fs::read("/etc/listening-room/update.pub")?;
    ensure!(key.len() == 32, "镜像更新公钥无效");
    fs::create_dir_all(&root)?;
    let store = root.join(".lr-updates");
    let _lock = lock_store(&store)?;
    let private = tempfile::Builder::new().prefix("lr-controller-").tempdir()?;
    let socket = private.path().join("update.sock");
    let (c, actions, checks) = Controller::start(store, key, builtin, &socket)?;
    let http = Client::builder()
        .no_proxy()
        .timeout(Duration::from_secs(2))
        .redirect(reqwest::redirect::Policy::none())
        .build()?;
    let rt = Runtime {
        root,
        args,
        quit,
        socket,
        http,
        url: format!("http://{host}:{port}"),
    };
    let (mut app, mut child) = rt.boot(&c)?;
    c.start_checks(checks);
    while !rt.stopping() {
        if let Some(exit) = child.try_wait()? {
            eprintln!("QNAP Home exited: {exit}");
            return Ok(ExitCode::from(exit.code().unwrap_or(1) as u8));
        }
        match actions.recv_timeout(POLL) {
            Ok(b) => {
                thread::sleep(Duration::from_millis(400));
                rt.install(&c, &mut app, &mut child, b)?;
            }
            Err(RecvTimeoutError::Timeout) => {}
            Err(RecvTimeoutError::Disconnected) => break,
        }
    }
    stop(&mut child)?;
    Ok(ExitCode::SUCCESS)
}

fn main() -> Result<ExitCode> {
    let args: Vec<_> = env::args_os().skip(1).collect();
    if args.iter().any(|v| {
        matches!(
            v.to_string_lossy().split('=').next(),
            Some("--help" | "-h" | "--scan-source" | "--version")
        )
    }) {
        return Err(Command::new(SERVER).args(args).exec().into());
    }
    let quit = Arc::new(AtomicBool::new(false));
    for sig in [SIGINT, SIGTERM] {
        signal_hook::flag::register(sig, quit.clone())?;
    }
    match run(args, quit.clone()) {
        Err(_) if quit.load(Ordering::Relaxed) => Ok(ExitCode::SUCCESS),
        result => result,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn exclusive_real_store() {
        let t = tempfile::tempdir().unwrap();
        let path = t.path().join("store");
        let lock = lock_store(&path).unwrap();
        assert!(lock_store(&path).is_err());
        drop(lock);
        std::os::unix::fs::symlink(path, t.path().join("alias")).unwrap();
        assert!(lock_store(&t.path().join("alias")).is_err());
    }
}
