use std::path::Path;
use std::process::Command;

fn read_android_version() -> Option<String> {
    let gradle = Path::new("../android/app/build.gradle");
    if !gradle.is_file() {
        return None;
    }
    println!("cargo:rerun-if-changed=../android/app/build.gradle");
    let text = std::fs::read_to_string(gradle).ok()?;
    for line in text.lines() {
        let t = line.trim();
        if let Some(rest) = t.strip_prefix("versionName") {
            let val = rest.trim().trim_matches(|c| c == '\'' || c == '"');
            if !val.is_empty() {
                return Some(val.to_string());
            }
        }
    }
    None
}

fn read_git_sha() -> Option<String> {
    let head_path = Path::new("../.git/HEAD");
    if head_path.is_file() {
        println!("cargo:rerun-if-changed=../.git/HEAD");
        if let Ok(head) = std::fs::read_to_string(head_path) {
            if let Some(ref_rel) = head.trim().strip_prefix("ref:") {
                let ref_path = Path::new("../.git").join(ref_rel.trim());
                if ref_path.is_file() {
                    println!("cargo:rerun-if-changed={}", ref_path.display());
                }
            }
        }
    }
    let out = Command::new("git")
        .args(["rev-parse", "--short=7", "HEAD"])
        .output()
        .ok()?;
    if !out.status.success() {
        return None;
    }
    let sha = String::from_utf8_lossy(&out.stdout).trim().to_string();
    if sha.is_empty() { None } else { Some(sha) }
}

fn main() {
    println!("cargo:rerun-if-env-changed=LR_BUILD_VERSION");
    println!("cargo:rerun-if-env-changed=LR_GIT_SHA");

    let version = std::env::var("LR_BUILD_VERSION")
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .or_else(read_android_version)
        .unwrap_or_else(|| env!("CARGO_PKG_VERSION").to_string());

    let git_sha = std::env::var("LR_GIT_SHA")
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty() && s != "unknown")
        .or_else(read_git_sha)
        .unwrap_or_else(|| "unknown".to_string());

    println!("cargo:rustc-env=LR_BUILD_VERSION={version}");
    println!("cargo:rustc-env=LR_GIT_SHA={git_sha}");
}
