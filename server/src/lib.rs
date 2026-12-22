//! 听音室 unified backend (Rust): web player, relay hub, library mirror, downloads, AI gateway.
pub const BUILD_VERSION: &str = env!("LR_BUILD_VERSION");
pub const BUILD_GIT_SHA: &str = env!("LR_GIT_SHA");

pub mod auth;
pub mod catalogue;
pub mod labels;
pub mod mirror;
pub mod relay;
pub mod text;
pub mod util;
pub mod probe;
pub mod cue;
pub mod sources;
pub mod streaming;
pub mod reply;
pub mod audio;
pub mod ai;
pub mod services;
pub mod downloads;
pub mod health;
pub mod classical_directory_preview;
#[cfg(target_os = "linux")]
pub mod classical_physical_manifest;
#[cfg(target_os = "linux")]
pub mod classical_physical_jobs;
pub mod zh_names;
pub mod archive;
pub mod engine;
pub mod mcp;
pub mod central;
pub mod legacy;
pub mod server;
pub mod netease;
pub mod dlna;
