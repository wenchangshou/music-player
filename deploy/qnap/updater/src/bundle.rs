//! The public key lives in the image, never in a downloaded manifest or /data.
//! Only a private, verified copy of a bundle can be extracted for execution.
use anyhow::{bail, ensure, Context, Result};
use base64::{engine::general_purpose::STANDARD, Engine};
use flate2::read::GzDecoder;
use ring::{digest, signature};
use serde::Deserialize;
use std::{
    collections::HashSet,
    fs::{self, File, OpenOptions},
    io::{self, Read, Write},
    os::unix::fs::{OpenOptionsExt, PermissionsExt},
    path::{Path, PathBuf},
};
use tempfile::{NamedTempFile, TempDir};

pub const MANIFEST_LIMIT: u64 = 32 * 1024;
pub const RUNTIME: u16 = 1;
const COMPRESSED: u64 = 128 * 1024 * 1024;
const UNPACKED: u64 = 256 * 1024 * 1024;
pub const ARCH: &str = match std::env::consts::ARCH.as_bytes() {
    b"x86_64" => "amd64",
    b"aarch64" => "arm64",
    _ => "unsupported",
};

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Envelope {
    payload: String,
    signature: String,
}

#[derive(Deserialize, Debug, Clone)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Release {
    schema: u8,
    arch: String,
    pub version: String,
    pub min_runtime: u16,
    pub size: u64,
    pub sha256: String,
    pub notes: String,
}

pub fn version(value: &str) -> Result<[u16; 3]> {
    let mut parts = value.split('.');
    let mut v = [0; 3];
    for n in &mut v {
        let s = parts.next().context("版本号不完整")?;
        *n = s.parse()?;
        ensure!(s == n.to_string(), "版本号格式错误");
    }
    ensure!(parts.next().is_none(), "版本号格式错误");
    Ok(v)
}

fn regular(path: &Path) -> Result<File> {
    let f = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    ensure!(f.metadata()?.is_file(), "更新文件异常");
    Ok(f)
}

pub fn limited(input: impl Read, limit: u64) -> Result<Vec<u8>> {
    let mut buf = vec![];
    input.take(limit + 1).read_to_end(&mut buf)?;
    ensure!(buf.len() as u64 <= limit, "更新清单超出长度限制");
    Ok(buf)
}

pub fn atomic(path: &Path, data: &[u8]) -> Result<()> {
    let dir = path.parent().context("更新目录无效")?;
    let mut tmp = NamedTempFile::new_in(dir)?;
    tmp.write_all(data)?;
    tmp.as_file().sync_all()?;
    tmp.persist(path)?;
    File::open(dir)?.sync_all()?;
    Ok(())
}

#[derive(Clone)]
pub struct Bundle {
    pub meta: Release,
    pub envelope: Vec<u8>,
}
impl Bundle {
    pub fn signed(bytes: Vec<u8>, key: &[u8]) -> Result<Self> {
        ensure!(bytes.len() <= MANIFEST_LIMIT as usize, "更新清单过大");
        let wire: Envelope = serde_json::from_slice(&bytes)?;
        let payload = STANDARD.decode(wire.payload)?;
        signature::UnparsedPublicKey::new(&signature::ED25519, key)
            .verify(&payload, &STANDARD.decode(wire.signature)?)
            .map_err(|_| anyhow::anyhow!("更新清单签名不匹配"))?;
        let meta: Release = serde_json::from_slice(&payload)?;
        ensure!(
            meta.schema == 1 && meta.arch == ARCH && ARCH != "unsupported",
            "更新包机型不匹配"
        );
        version(&meta.version)?;
        ensure!(
            meta.min_runtime > 0
                && (1..=COMPRESSED).contains(&meta.size)
                && meta.notes.len() <= 4000
                && meta.sha256.len() == 64
                && meta
                    .sha256
                    .bytes()
                    .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)),
            "更新清单字段不合法"
        );
        Ok(Self { meta, envelope: bytes })
    }

    pub fn load(path: &Path, key: &[u8]) -> Result<Self> {
        Self::signed(limited(regular(path)?, MANIFEST_LIMIT)?, key)
    }
    pub fn path(&self, store: &Path) -> PathBuf {
        store.join(format!("{}.tar.gz", self.meta.sha256))
    }

    pub fn verify(&self, mut src: impl Read, mut out: impl Write, mut progress: impl FnMut(u64)) -> Result<()> {
        let mut ctx = digest::Context::new(&digest::SHA256);
        let mut count = 0;
        let mut block = [0; 65536];
        loop {
            let n = src.read(&mut block)?;
            if n == 0 {
                break;
            }
            count += n as u64;
            ensure!(count <= self.meta.size, "下载文件大于清单声明");
            ctx.update(&block[..n]);
            out.write_all(&block[..n])?;
            progress(count);
        }
        ensure!(
            count == self.meta.size && hex::encode(ctx.finish().as_ref()) == self.meta.sha256,
            "软件包校验失败"
        );
        Ok(())
    }

    pub fn check_cache(&self, store: &Path) -> Result<()> {
        self.verify(regular(&self.path(store))?, io::sink(), |_| {})
    }

    pub fn extract(&self, store: &Path) -> Result<TempDir> {
        ensure!(self.meta.min_runtime <= RUNTIME, "需更新基础镜像");
        let private = tempfile::Builder::new().prefix("lr-app-").tempdir()?;
        let mut spool = tempfile::tempfile_in(private.path())?;
        self.verify(regular(&self.path(store))?, &mut spool, |_| {})?;
        std::io::Seek::rewind(&mut spool)?;
        unpack(spool, private.path())?;
        Ok(private)
    }
}

fn approved(path: &str) -> bool {
    if path == "server" {
        return true;
    }
    if !(path.starts_with("assets/") || path.starts_with("admin/dist/"))
        || path.contains('\\')
        || path.chars().any(|c| c.is_control())
        || path.split('/').any(|c| c.starts_with('.') || c.is_empty())
    {
        return false;
    }
    matches!(
        path.rsplit('.').next().unwrap_or("").to_ascii_lowercase().as_str(),
        "html"
            | "js"
            | "css"
            | "svg"
            | "jpg"
            | "jpeg"
            | "png"
            | "webp"
            | "ico"
            | "woff"
            | "woff2"
            | "ttf"
            | "gif"
            | "avif"
            | "mjs"
    )
}
fn unpack(source: impl Read, dir: &Path) -> Result<()> {
    let mut archive = tar::Archive::new(GzDecoder::new(source).take(UNPACKED + 16 * 1024 * 1024));
    let mut seen = HashSet::new();
    let mut remaining = UNPACKED;
    for file in archive.entries()? {
        let mut file = file?;
        if !file.header().entry_type().is_file() {
            bail!("软件包包含链接或特殊文件")
        }
        let name = std::str::from_utf8(&file.path_bytes())?.to_owned();
        ensure!(
            approved(&name) && seen.len() < 8192 && seen.insert(name.clone()),
            "软件包路径不合法或重复"
        );
        remaining = remaining.checked_sub(file.size()).context("解压包过大")?;
        let dest = dir.join(&name);
        fs::create_dir_all(dest.parent().unwrap())?;
        let mut output = File::create_new(&dest)?;
        let written = io::copy(&mut file, &mut output)?;
        ensure!(written == file.size(), "软件包不完整");
        output.set_permissions(fs::Permissions::from_mode(if name == "server" { 0o700 } else { 0o600 }))?;
    }
    for name in [
        "server",
        "assets/app.js",
        "assets/index.html",
        "assets/room.webp",
        "admin/dist/index.html",
    ] {
        ensure!(
            seen.contains(name) && dir.join(name).metadata()?.len() > 0,
            "更新包缺少 {name}"
        );
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn numeric_versions() {
        assert!(version("0.8.10").unwrap() > version("0.8.9").unwrap());
        for s in ["1.0", "0.001.2", "0.0.1-pre", "-1.0.0", "65536.0.0", "0.1.2.3"] {
            assert!(version(s).is_err())
        }
    }
    #[test]
    fn allowed_paths() {
        for name in ["server", "admin/dist/assets/app.js", "assets/room.webp"] {
            assert!(approved(name))
        }
        for name in [
            "../server",
            "/tmp/x",
            "./server",
            "admin/dist/../app.js",
            "assets//x.js",
            "assets/.secret.js",
            "assets/evil\\test.js",
            "/etc/shadow",
            "assets/key.pem",
            "admin/app.js",
        ] {
            assert!(!approved(name))
        }
    }
    #[test]
    fn verifies_before_parsing() {
        use ring::{
            rand::SystemRandom,
            signature::{Ed25519KeyPair, KeyPair},
        };
        let sk =
            Ed25519KeyPair::from_pkcs8(Ed25519KeyPair::generate_pkcs8(&SystemRandom::new()).unwrap().as_ref()).unwrap();
        let data = b"sample";
        let raw=serde_json::to_vec(&serde_json::json!({"schema":1,"arch":ARCH,"minRuntime":1,"version":"0.9.0","size":data.len(),"sha256":hex::encode(digest::digest(&digest::SHA256,data).as_ref()),"notes":"example"})).unwrap();
        let wire = serde_json::to_vec(
            &serde_json::json!({"payload":STANDARD.encode(&raw),"signature":STANDARD.encode(sk.sign(&raw))}),
        )
        .unwrap();
        assert!(Bundle::signed(wire.clone(), &[0u8; 32]).is_err());
        let b = Bundle::signed(wire, sk.public_key().as_ref()).unwrap();
        assert!(b.verify(&data[..], io::sink(), |_| {}).is_ok());
        assert!(b.verify(&b"samplE"[..], io::sink(), |_| {}).is_err());
        assert!(b.verify(&b"sample!"[..], io::sink(), |_| {}).is_err());
    }
}
