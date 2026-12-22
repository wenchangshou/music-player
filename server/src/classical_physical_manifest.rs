//! Read-only inventory for the three expressly authorized classical roots.
//! This module has no arbitrary-path entry point and does not modify files.
//! Linux openat2 is required: without RESOLVE_NO_XDEV, same-device bind mounts
//! cannot be distinguished safely from ordinary directories.

#![cfg(target_os = "linux")]

use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, HashMap, HashSet};
use std::ffi::{CString, OsStr};
use std::fs::{self, File};
use std::io::{self, Read};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::MetadataExt;
use std::path::Path;
use std::sync::{Arc, atomic::{AtomicBool, Ordering}};

const MAX_CUE_BYTES: u64 = 2 * 1024 * 1024;
const MAX_ENTRIES: usize = 50_000;
const MAX_PATH_BYTES: usize = 4096;
const MAX_CUE_REFS: usize = 16;

#[derive(Clone, Copy, Debug)]
pub enum ApprovedRoot {
    Classical,
    SonyClassical,
    Classical3,
}

impl ApprovedRoot {
    pub fn from_exact_path(path: &str) -> Option<Self> {
        match path {
            "/music/music/Classical" => Some(Self::Classical),
            "/music/music/索尼精选/古典" => Some(Self::SonyClassical),
            "/music/music/Classical3" => Some(Self::Classical3),
            _ => None,
        }
    }
    fn path(self) -> &'static str {
        match self {
            Self::Classical => "/music/music/Classical",
            Self::SonyClassical => "/music/music/索尼精选/古典",
            Self::Classical3 => "/music/music/Classical3",
        }
    }
}

#[repr(C)]
struct OpenHow {
    flags: u64,
    mode: u64,
    resolve: u64,
}
const NO_XDEV: u64 = 0x01;
const NO_MAGICLINKS: u64 = 0x02;
const NO_SYMLINKS: u64 = 0x04;
const BENEATH: u64 = 0x08;

fn open_child(parent: &OwnedFd, name: &OsStr, directory: bool) -> io::Result<OwnedFd> {
    let name =
        CString::new(name.as_bytes()).map_err(|_| io::Error::from(io::ErrorKind::InvalidInput))?;
    // O_PATH inspects the inode without opening devices, FIFOs, or sockets.
    let mut flags = libc::O_PATH | libc::O_NOFOLLOW | libc::O_CLOEXEC;
    if directory {
        flags |= libc::O_DIRECTORY;
    }
    let how = OpenHow {
        flags: flags as u64,
        mode: 0,
        resolve: NO_XDEV | NO_MAGICLINKS | NO_SYMLINKS | BENEATH,
    };
    let fd = unsafe {
        libc::syscall(
            libc::SYS_openat2,
            parent.as_raw_fd(),
            name.as_ptr(),
            &how,
            std::mem::size_of::<OpenHow>(),
        )
    };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(unsafe { OwnedFd::from_raw_fd(fd as i32) })
}

fn open_root(path: &str) -> io::Result<OwnedFd> {
    let slash = CString::new("/").unwrap();
    let fd = unsafe {
        libc::open(
            slash.as_ptr(),
            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_CLOEXEC,
        )
    };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    let mut current = unsafe { OwnedFd::from_raw_fd(fd) };
    for piece in Path::new(path).components() {
        if let std::path::Component::Normal(part) = piece {
            let c = CString::new(part.as_bytes())
                .map_err(|_| io::Error::from(io::ErrorKind::InvalidInput))?;
            let next = unsafe {
                libc::openat(
                    current.as_raw_fd(),
                    c.as_ptr(),
                    libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC,
                )
            };
            if next < 0 {
                return Err(io::Error::last_os_error());
            }
            current = unsafe { OwnedFd::from_raw_fd(next) };
        }
    }
    Ok(current)
}

fn kind(name: &str) -> &'static str {
    let extension = Path::new(name)
        .extension()
        .and_then(OsStr::to_str)
        .unwrap_or("")
        .to_ascii_lowercase();
    match extension.as_str() {
        "cue" => "cue",
        "flac" | "wav" | "ape" | "wv" | "aiff" | "aif" | "alac" | "m4a" | "mp3" | "ogg"
        | "opus" | "dsf" | "dff" | "wma" => "audio",
        "jpg" | "jpeg" | "png" | "webp" | "gif" | "lrc" | "txt" | "log" | "nfo" | "pdf" | "m3u"
        | "m3u8" | "json" | "md" => "sidecar",
        _ => "other",
    }
}

fn same(a: &fs::Metadata, b: &fs::Metadata) -> bool {
    a.dev() == b.dev()
        && a.ino() == b.ino()
        && a.len() == b.len()
        && a.mtime() == b.mtime()
        && a.mtime_nsec() == b.mtime_nsec()
        && a.ctime() == b.ctime()
        && a.ctime_nsec() == b.ctime_nsec()
}

fn cue_reference(cue: &str, raw: &str) -> Option<String> {
    let text = raw.replace('\\', "/");
    if text.starts_with('/') || text.as_bytes().get(1) == Some(&b':') {
        return None;
    }
    let mut parts: Vec<&str> = cue
        .rsplit_once('/')
        .map(|(dir, _)| dir.split('/').collect())
        .unwrap_or_default();
    for part in text.split('/') {
        match part {
            "" | "." => {}
            ".." => return None,
            _ => parts.push(part),
        }
    }
    Some(parts.join("/"))
}

struct Collector {
    files: Vec<Value>,
    dirs: Vec<String>,
    errors: Vec<Value>,
    seen_dirs: HashSet<(u64, u64)>,
    seen_files: HashMap<(u64, u64), (u64, i64, i64)>,
    hash: bool,
    visited: usize,
    cancel: Option<Arc<AtomicBool>>,
    cancellation_recorded: bool,
}
impl Collector {
    fn error(&mut self, path: &str, error: impl ToString) {
        self.errors
            .push(json!({"path":path,"error":error.to_string()}));
    }
    fn cancelled(&mut self, path: &str) -> bool {
        if self.cancel.as_ref().is_some_and(|flag| flag.load(Ordering::Relaxed)) {
            if !self.cancellation_recorded {
                self.error(path, "inventory cancelled");
                self.cancellation_recorded = true;
            }
            return true;
        }
        false
    }
    fn walk(&mut self, fd: OwnedFd, rel: &str) {
        if self.cancelled(rel) { return; }
        if !rel.is_empty() && rel.split('/').count() > 128 {
            self.error(rel, "directory depth limit exceeded");
            return;
        }
        let cloned = match fd.try_clone() {
            Ok(x) => x,
            Err(e) => {
                self.error(rel, e);
                return;
            }
        };
        let metadata = match File::from(cloned).metadata() {
            Ok(m) => m,
            Err(e) => {
                self.error(rel, e);
                return;
            }
        };
        if !self.seen_dirs.insert((metadata.dev(), metadata.ino())) {
            self.error(rel, "directory identity already visited");
            return;
        }
        self.dirs.push(rel.to_string());
        let path = format!("/proc/self/fd/{}", fd.as_raw_fd());
        let entries = match fs::read_dir(path) {
            Ok(x) => x,
            Err(e) => {
                self.error(rel, e);
                return;
            }
        };
        let mut names = Vec::new();
        for item in entries {
            if self.cancelled(rel) { return; }
            if self.visited.saturating_add(names.len()) >= MAX_ENTRIES {
                self.error(rel, "entry limit exceeded while listing directory");
                return;
            }
            match item {
                Ok(item) => names.push(item.file_name()),
                Err(e) => self.error(rel, e),
            }
        }
        names.sort();
        for name in names {
            if self.cancelled(rel) { return; }
            if self.visited >= MAX_ENTRIES {
                self.error(rel, "entry limit exceeded");
                return;
            }
            self.visited += 1;
            let Some(name_str) = name.to_str() else {
                self.error(rel, "non-UTF-8 filename skipped");
                continue;
            };
            let child_rel = if rel.is_empty() {
                name_str.to_owned()
            } else {
                format!("{rel}/{name_str}")
            };
            if child_rel.len() > MAX_PATH_BYTES {
                self.error(rel, "child path exceeds inventory limit");
                continue;
            }
            // A file opened without O_DIRECTORY remains bounded by openat2's
            // NO_XDEV and NO_SYMLINKS regardless of races in directory entries.
            let child = match open_child(&fd, &name, false) {
                Ok(x) => x,
                Err(e) => {
                    self.error(&child_rel, e);
                    continue;
                }
            };
            let pinned = File::from(child);
            let before = match pinned.metadata() {
                Ok(x) => x,
                Err(e) => {
                    self.error(&child_rel, e);
                    continue;
                }
            };
            if before.is_dir() {
                self.walk(pinned.into(), &child_rel);
                continue;
            }
            if !before.is_file() {
                self.error(&child_rel, "non-regular file skipped");
                continue;
            }
            // Reopen the already validated, pinned regular inode. Do not
            // reopen the directory entry, which can change between syscalls.
            let mut file = match File::open(format!("/proc/self/fd/{}", pinned.as_raw_fd())) {
                Ok(file) => file,
                Err(e) => {
                    self.error(&child_rel, e);
                    continue;
                }
            };
            match file.metadata() {
                Ok(opened) if same(&before, &opened) => {}
                Ok(_) => {
                    self.error(&child_rel, "file changed before opening");
                    continue;
                }
                Err(e) => {
                    self.error(&child_rel, e);
                    continue;
                }
            }
            let key = (before.dev(), before.ino());
            if let Some(previous) = self.seen_files.get(&key) {
                if *previous != (before.len(), before.mtime(), before.mtime_nsec()) {
                    self.error(&child_rel, "inconsistent inode metadata");
                }
            } else {
                self.seen_files
                    .insert(key, (before.len(), before.mtime(), before.mtime_nsec()));
            }
            let ty = kind(name_str);
            let mut hash = Sha256::new();
            let mut cue = Vec::new();
            if ty == "cue" && before.len() > MAX_CUE_BYTES {
                self.error(&child_rel, "CUE exceeds 2 MiB");
            }
            let mut read_failed = false;
            if self.hash || (ty == "cue" && before.len() <= MAX_CUE_BYTES) {
                let mut buf = [0u8; 65536];
                loop {
                    if self.cancelled(&child_rel) { return; }
                    match file.read(&mut buf) {
                        Ok(0) => break,
                        Ok(n) => {
                            if self.hash {
                                hash.update(&buf[..n]);
                            }
                            if ty == "cue" && cue.len() <= MAX_CUE_BYTES as usize {
                                cue.extend_from_slice(&buf[..n]);
                            }
                        }
                        Err(e) => {
                            self.error(&child_rel, e);
                            read_failed = true;
                            break;
                        }
                    }
                }
            }
            if read_failed {
                continue;
            }
            let after = match file.metadata() {
                Ok(x) => x,
                Err(e) => {
                    self.error(&child_rel, e);
                    continue;
                }
            };
            if !same(&before, &after) {
                self.error(&child_rel, "file changed during read");
                continue;
            }
            let mut value = json!({"path":child_rel,"kind":ty,"size":before.len(),"mtime":before.mtime(),"mtimeNanos":before.mtime_nsec(),"device":before.dev(),"inode":before.ino(),"linkCount":before.nlink()});
            if self.hash {
                value["sha256"] = json!(hex::encode(hash.finalize()));
            }
            if ty == "cue" && before.len() <= MAX_CUE_BYTES {
                let (decoded, _, err) = encoding_rs::UTF_8.decode(&cue);
                let decoded = if err {
                    let (text, _, bad) = encoding_rs::GB18030.decode(&cue);
                    if bad {
                        self.error(&child_rel, "CUE encoding unsupported");
                    }
                    text.into_owned()
                } else {
                    decoded.into_owned()
                };
                let re = regex::Regex::new(r#"(?i)^\s*FILE\s+(?:"([^"]+)"|(\S+))\s+\S+"#).unwrap();
                let mut refs = Vec::new();
                for line in decoded.trim_start_matches('\u{feff}').lines() {
                    if let Some(caps) = re.captures(line) {
                        let raw = caps.get(1).or_else(|| caps.get(2)).unwrap().as_str();
                        let path = cue_reference(&child_rel,raw);
                        if refs.len() >= MAX_CUE_REFS || raw.len() > 512 || path.as_ref().is_some_and(|p|p.len()>2048) {
                            self.error(&child_rel,"CUE reference limit exceeded");
                            break;
                        }
                        refs.push(json!({"raw":raw,"path":path}));
                    } else {
                        let line = line.trim_start();
                        if line
                            .get(..4)
                            .is_some_and(|prefix| prefix.eq_ignore_ascii_case("FILE"))
                            && line[4..].chars().next().is_none_or(char::is_whitespace)
                        {
                            self.error(&child_rel, "malformed CUE FILE reference");
                        }
                    }
                }
                if refs.is_empty() {
                    self.error(&child_rel, "CUE has no recognized file reference");
                }
                value["references"] = json!(refs);
            }
            self.files.push(value);
        }
        match File::from(fd).metadata() {
            Ok(after) if same(&metadata, &after) => {}
            Ok(_) => self.error(rel, "directory changed during inventory"),
            Err(e) => self.error(rel, e),
        }
    }
}

/// Called only after resolving an enabled local classical source to one of the
/// exact approved roots. No caller-controlled filesystem paths are accepted.
pub fn scan_approved(root: ApprovedRoot, hash_files: bool) -> io::Result<Value> {
    let fd = open_root(root.path())?;
    scan_open_root(fd, root.path(), hash_files)
}

pub fn scan_approved_cancellable(root: ApprovedRoot, hash_files: bool, cancel: Arc<AtomicBool>) -> io::Result<Value> {
    let fd = open_root(root.path())?;
    scan_open_root_inner(fd, root.path(), hash_files, Some(cancel))
}

fn scan_open_root(fd: OwnedFd, label: &str, hash_files: bool) -> io::Result<Value> {
    scan_open_root_inner(fd, label, hash_files, None)
}

fn scan_open_root_inner(fd: OwnedFd, label: &str, hash_files: bool, cancel: Option<Arc<AtomicBool>>) -> io::Result<Value> {
    // Probe before enumerating; ENOSYS/EINVAL/EOPNOTSUPP must fail closed.
    let _probe = open_child(&fd, OsStr::new("."), true)?;
    let mut c = Collector {
        files: Vec::new(),
        dirs: Vec::new(),
        errors: Vec::new(),
        seen_dirs: HashSet::new(),
        seen_files: HashMap::new(),
        hash: hash_files,
        visited: 0,
        cancel,
        cancellation_recorded: false,
    };
    c.walk(fd, "");
    let files: BTreeMap<String, String> = c
        .files
        .iter()
        .filter_map(|v| {
            Some((
                v["path"].as_str()?.to_owned(),
                v["kind"].as_str()?.to_owned(),
            ))
        })
        .collect();
    let mut cue_errors = Vec::new();
    for f in &c.files {
        if let Some(refs) = f["references"].as_array() {
            for r in refs {
                let target = r["path"].as_str();
                if target.and_then(|p| files.get(p)).map(String::as_str) != Some("audio") {
                    cue_errors.push(f["path"].as_str().unwrap_or("").to_owned());
                }
            }
        }
    }
    for path in cue_errors { c.error(&path, "CUE reference is unsafe, missing, or not audio"); }
    Ok(
        json!({"root":label,"readOnly":true,"complete":c.errors.is_empty(),"hashCalculated":hash_files,"directories":c.dirs,"files":c.files,"errors":c.errors,"identityNote":"Device/inode are hints only on network filesystems; do not use for automatic deletion."}),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;
    #[test]
    fn cancellation_marks_inventory_incomplete_without_visiting_entries() {
        let tmp = tempfile::tempdir().unwrap();
        fs::write(tmp.path().join("track.flac"), b"test").unwrap();
        let fd = open_root(tmp.path().to_str().unwrap()).unwrap();
        let cancel = Arc::new(AtomicBool::new(true));
        let result = scan_open_root_inner(fd, "test", false, Some(cancel)).unwrap();
        assert_eq!(result["complete"], false);
        assert!(result["files"].as_array().unwrap().is_empty());
        assert!(result["errors"].to_string().contains("cancelled"));
    }
    #[test]
    fn whitelist_is_exact() {
        assert!(ApprovedRoot::from_exact_path("/music/music/Classical").is_some());
        assert!(ApprovedRoot::from_exact_path("/music/music/Classical/").is_none());
        assert!(ApprovedRoot::from_exact_path("/music/music/Classical/../Classical3").is_none());
    }
    #[test]
    fn temporary_inventory_handles_cue_and_sidecars() {
        let t = tempfile::tempdir().unwrap();
        fs::write(t.path().join("record.flac"), b"audio").unwrap();
        fs::write(t.path().join("record.cue"), "FILE \"record.flac\" WAVE\n").unwrap();
        fs::write(t.path().join("cover.jpg"), b"cover").unwrap();
        let fd = open_root(t.path().to_str().unwrap()).unwrap();
        let r = scan_open_root(fd, "test", true).unwrap();
        assert_eq!(r["complete"], true);
        assert_eq!(r["files"].as_array().unwrap().len(), 3);
        assert!(r["files"]
            .as_array()
            .unwrap()
            .iter()
            .all(|x| x["sha256"].as_str().is_some()));
    }
    #[test]
    fn refuses_symlink_and_bad_cue() {
        let t = tempfile::tempdir().unwrap();
        symlink("/etc", t.path().join("outside")).unwrap();
        fs::write(t.path().join("bad.cue"), "FILE \"../outside.flac\" WAVE\n").unwrap();
        let r = scan_open_root(
            open_root(t.path().to_str().unwrap()).unwrap(),
            "test",
            false,
        )
        .unwrap();
        assert_eq!(r["complete"], false);
        assert!(r["errors"].as_array().unwrap().len() >= 2);
    }
    #[test]
    fn cue_bom_and_missing_reference_are_reported() {
        let t = tempfile::tempdir().unwrap();
        fs::write(t.path().join("track.flac"), b"one").unwrap();
        fs::write(
            t.path().join("good.cue"),
            "\u{feff}FILE \"track.flac\" WAVE\n",
        )
        .unwrap();
        fs::write(t.path().join("bad.cue"), "FILE \"missing.flac\" WAVE\n").unwrap();
        let r = scan_open_root(
            open_root(t.path().to_str().unwrap()).unwrap(),
            "test",
            false,
        )
        .unwrap();
        assert_eq!(r["complete"], false);
        let errors = r["errors"].as_array().unwrap();
        assert!(errors.iter().any(|error| error["path"] == "bad.cue"));
        assert!(!errors.iter().any(|error| error["path"] == "good.cue"));
    }
    #[test]
    fn fifo_is_skipped_without_opening_it() {
        let t = tempfile::tempdir().unwrap();
        let path = CString::new(t.path().join("pipe").as_os_str().as_bytes()).unwrap();
        assert_eq!(unsafe { libc::mkfifo(path.as_ptr(), 0o600) }, 0);
        let r = scan_open_root(
            open_root(t.path().to_str().unwrap()).unwrap(),
            "test",
            false,
        )
        .unwrap();
        assert_eq!(r["complete"], false);
        assert_eq!(r["files"].as_array().unwrap().len(), 0);
    }
    #[test]
    fn refuses_symlink_in_root_components() {
        let t = tempfile::tempdir().unwrap();
        fs::create_dir(t.path().join("real")).unwrap();
        symlink("real", t.path().join("alias")).unwrap();
        assert!(open_root(t.path().join("alias").to_str().unwrap()).is_err());
    }
}
