use super::bundle::{self, version, Bundle, ARCH, MANIFEST_LIMIT, RUNTIME};
use anyhow::{ensure, Result};
use parking_lot::Mutex;
use reqwest::blocking::Client;
use serde_json::{json, Value};
use std::{
    fs::{self, File},
    io::{BufRead, BufReader, Read, Write},
    os::unix::net::{UnixListener, UnixStream},
    path::{Path, PathBuf},
    sync::{
        mpsc::{self, Receiver, Sender},
        Arc,
    },
    thread,
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use tempfile::NamedTempFile;

const CHECK_EVERY: Duration = Duration::from_secs(6 * 3600);
const RETRY: Duration = Duration::from_secs(900);
const FIRST_CHECK: Duration = Duration::from_secs(5);

pub struct Controller {
    pub store: PathBuf,
    pub key: Vec<u8>,
    pub builtin: String,
    state: Mutex<Value>,
    checks: Sender<()>,
    upgrades: Sender<Bundle>,
    ready: Mutex<Option<Bundle>>,
}

fn endpoint() -> Result<String> {
    let base = std::env::var("LR_QNAP_UPDATE_ORIGIN").unwrap_or_else(|_| "https://stream.5ifly.art".into());
    let u = url::Url::parse(base.trim())?;
    let local = matches!(u.host(),Some(url::Host::Ipv4(ip)) if ip.is_loopback())
        || matches!(u.host(),Some(url::Host::Ipv6(ip)) if ip.is_loopback());
    ensure!(
        (u.scheme() == "https" || (local && u.scheme() == "http"))
            && u.host().is_some()
            && u.username().is_empty()
            && u.password().is_none()
            && u.path() == "/"
            && u.query().is_none()
            && u.fragment().is_none(),
        "更新地址必须是 HTTPS 站点根地址"
    );
    Ok(format!("{}/updates/qnap/{ARCH}", u.origin().ascii_serialization()))
}

impl Controller {
    pub fn start(
        store: PathBuf,
        key: Vec<u8>,
        builtin: String,
        socket: &Path,
    ) -> Result<(Arc<Self>, Receiver<Bundle>, Receiver<()>)> {
        let (checks, rx) = mpsc::channel();
        let (upgrades, actions) = mpsc::channel();
        let state = Mutex::new(
            json!({"state":"installing","enabled":true,"currentVersion":builtin,"lastChecked":0,"message":""}),
        );
        let ctrl = Arc::new(Self {
            store,
            key,
            builtin,
            state,
            checks,
            upgrades,
            ready: Mutex::new(None),
        });
        let listener = UnixListener::bind(socket)?;
        let c = ctrl.clone();
        thread::Builder::new().name("ota-admin".into()).spawn(move || {
            for connection in listener.incoming().flatten() {
                let _ = c.serve(connection);
            }
        })?;
        Ok((ctrl, actions, rx))
    }

    fn serve(&self, mut stream: UnixStream) -> Result<()> {
        stream.set_read_timeout(Some(Duration::from_secs(1)))?;
        stream.set_write_timeout(Some(Duration::from_secs(1)))?;
        let mut line = Vec::new();
        BufReader::new((&stream).take(1025)).read_until(b'\n', &mut line)?;
        ensure!(line.len() <= 1024 && line.last() == Some(&b'\n'), "无效操作");
        let request: Value = serde_json::from_slice(&line)?;
        let mut state = self.state.lock();
        let err = |message: &str| json!({"error":message,"status":409});
        let mut upgrade = None;
        let reply = match request["action"].as_str() {
            Some("status") => state.clone(),
            Some("check")
                if matches!(
                    state["state"].as_str(),
                    Some("idle" | "ready" | "rollback" | "error" | "incompatible" | "unpublished")
                ) =>
            {
                state["state"] = json!("checking");
                state["message"] = json!("");
                self.checks.send(())?;
                state.clone()
            }
            Some("upgrade") if state["state"] == "ready" => {
                if let Some(candidate) = self
                    .ready
                    .lock()
                    .as_ref()
                    .filter(|b| request["sha256"] == b.meta.sha256 && request["version"] == b.meta.version)
                {
                    state["state"] = json!("installing");
                    state["message"] = json!("正在准备备份并切换服务");
                    upgrade = Some(candidate.clone());
                    state.clone()
                } else {
                    err("待升级的版本已变化，请刷新后再试")
                }
            }
            _ => err("当前状态不允许此操作，请刷新后再试"),
        };
        let mut encoded = serde_json::to_vec(&reply)?;
        encoded.push(b'\n');
        let sent = stream.write_all(&encoded);
        if let Some(candidate) = upgrade {
            if sent.is_ok() {
                self.upgrades.send(candidate)?;
            } else {
                state["state"] = json!("ready");
            }
        }
        Ok(sent?)
    }

    pub fn running(&self, current: &str, phase: &str, message: &str) {
        let mut state = self.state.lock();
        *state = json!({"enabled":true, "currentVersion":current, "state":phase,
            "message":message, "lastChecked":state["lastChecked"]});
        *self.ready.lock() = None;
    }

    pub fn rollback(&self, current: &str) {
        self.running(
            current,
            "rollback",
            "上次升级或启动未通过检查，已回退。请查看容器日志，排查后可点「立即检查」重试",
        );
    }

    fn failed_release(&self, current: &str) -> Option<Bundle> {
        self.cached("failed.json")
            .filter(|b| version(&b.meta.version).ok() > version(current).ok())
    }

    fn show(&self, b: &Bundle, phase: &str, message: &str) {
        let mut st = self.state.lock();
        st["state"] = json!(phase);
        st["version"] = json!(b.meta.version);
        st["sha256"] = json!(b.meta.sha256);
        st["size"] = json!(b.meta.size);
        st["notes"] = json!(b.meta.notes);
        st["downloaded"] = json!(if phase == "ready" { b.meta.size } else { 0 });
        st["message"] = json!(message);
        *self.ready.lock() = if phase == "ready" { Some(b.clone()) } else { None };
    }

    fn get(client: &Client, url: String) -> Result<reqwest::blocking::Response> {
        let resp = client.get(url).send()?;
        ensure!(resp.status().as_u16() == 200, "更新服务返回 {}", resp.status());
        Ok(resp)
    }

    pub fn cached(&self, name: &str) -> Option<Bundle> {
        Bundle::load(&self.store.join(name), &self.key).ok()
    }

    pub fn collect_old(&self) {
        let keep: Vec<_> = ["active.json", "previous.json", "ready.json"]
            .iter()
            .filter_map(|n| self.cached(n))
            .map(|b| b.path(&self.store))
            .collect();
        if let Ok(entries) = fs::read_dir(&self.store) {
            for file in entries.flatten() {
                let name = file.file_name();
                let Some(sha) = name.to_str().and_then(|s| s.strip_suffix(".tar.gz")) else {
                    continue;
                };
                if sha.len() == 64 && sha.bytes().all(|b| b.is_ascii_hexdigit()) && !keep.contains(&file.path()) {
                    let _ = fs::remove_file(file.path());
                }
            }
        }
    }

    fn check(&self, current: &str, manual: bool) -> Result<()> {
        let origin = endpoint()?;
        let client = Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .connect_timeout(Duration::from_secs(8))
            .timeout(Duration::from_secs(240))
            .build()?;
        let manifest = client.get(format!("{origin}/latest.json")).send()?;
        if manifest.status() == 404 {
            let staged = self.ready.lock().clone();
            if let Some(b) = staged {
                self.show(&b, "ready", "更新源尚未发布，仍可安装已验证的本地版本");
            } else if self.failed_release(current).is_some() {
                self.rollback(current);
            } else {
                self.running(
                    current,
                    "unpublished",
                    "更新源尚未发布，稍后会自动检查。听音室可正常使用",
                );
            }
            return Ok(());
        }
        ensure!(manifest.status() == 200, "更新服务返回 {}", manifest.status());
        let b = Bundle::signed(bundle::limited(manifest, MANIFEST_LIMIT)?, &self.key)?;
        if !manual
            && self
                .failed_release(current)
                .is_some_and(|old| old.meta.sha256 == b.meta.sha256)
        {
            self.rollback(current);
            return Ok(());
        }
        if version(&b.meta.version)? <= version(current)? {
            let _ = fs::remove_file(self.store.join("ready.json"));
            self.collect_old();
            self.running(current, "idle", "当前已是最新版本");
            return Ok(());
        }
        if b.meta.min_runtime > RUNTIME {
            self.show(&b, "incompatible", "需要更新 QNAP 基础镜像，本次未安装");
            return Ok(());
        }
        if b.check_cache(&self.store).is_err() {
            self.show(&b, "downloading", "正在下载更新包");
            let resp = Self::get(&client, format!("{origin}/{}.tar.gz", b.meta.sha256))?;
            let mut tmp = NamedTempFile::new_in(&self.store)?;
            b.verify(resp, &mut tmp, |n| self.state.lock()["downloaded"] = json!(n))?;
            tmp.as_file().sync_all()?;
            tmp.persist(b.path(&self.store))?;
            File::open(&self.store)?.sync_all()?;
        }
        self.show(&b, "verifying", "正在核对签名和文件");
        drop(b.extract(&self.store)?);
        bundle::atomic(&self.store.join("ready.json"), &b.envelope)?;
        let _ = fs::remove_file(self.store.join("failed.json"));
        self.collect_old();
        self.show(&b, "ready", "已下载并通过签名验证，等待管理员升级");
        Ok(())
    }

    pub fn start_checks(self: &Arc<Self>, rx: Receiver<()>) {
        let c = self.clone();
        thread::spawn(move || {
            // Preserve a verified download across a NAS reboot, even offline.
            let cached = c.cached("ready.json");
            let current = c.state.lock()["currentVersion"].as_str().unwrap().to_string();
            if c.failed_release(&current).is_some() {
                c.rollback(&current);
            } else if let Some(b) = cached.filter(|b| {
                version(&b.meta.version).ok() > version(&current).ok()
                    && b.meta.min_runtime <= RUNTIME
                    && b.check_cache(&c.store).is_ok()
            }) {
                let mut st = c.state.lock();
                if st["state"] == "idle" {
                    st["state"] = json!("verifying");
                    drop(st);
                    c.show(&b, "ready", "已验证本地更新包，等待管理员升级");
                }
            }
            let mut delay = FIRST_CHECK;
            loop {
                let manual = rx.recv_timeout(delay).is_ok();
                let current = {
                    let mut st = c.state.lock();
                    if st["state"] == "installing" || (st["state"] == "checking" && !manual) {
                        delay = Duration::from_secs(30);
                        continue;
                    }
                    st["state"] = json!("checking");
                    st["message"] = json!("");
                    st["currentVersion"].as_str().unwrap().to_string()
                };
                let checked = c.check(&current, manual);
                let mut st = c.state.lock();
                st["lastChecked"] = json!(SystemTime::now()
                    .duration_since(UNIX_EPOCH)
                    .unwrap_or_default()
                    .as_secs());
                if let Err(e) = checked {
                    eprintln!("QNAP update check: {e:#}");
                    if st["state"] == "checking" && c.ready.lock().is_some() {
                        st["state"] = json!("ready");
                        st["message"] = json!("检查失败，仍可安装已验证的本地版本");
                    } else if !manual && c.failed_release(&current).is_some() {
                        st["state"] = json!("rollback");
                        st["message"] = json!("上次升级已回退，本次更新检查失败。请检查网络和容器日志");
                    } else {
                        st["state"] = json!("error");
                        st["message"] = json!("检查或验证失败，当前服务未变更。请检查网络、存储空间和发布包");
                    }
                    delay = RETRY;
                } else {
                    delay = CHECK_EVERY;
                }
            }
        });
    }
}
