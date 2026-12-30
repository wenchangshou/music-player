//! Multi-target Hi-Res download manager (port of `download_manager.py`):
//! TIDAL / Qobuz / NetEase → local / WebDAV / SMB sources, with persistent jobs, a 4-worker
//! pool, Qobuz anti-ban pacing (gap / burst rest / hourly cap per pool size), resumable 8 MB
//! range downloads, DASH remux, cover + lyrics + tag embedding and FUSE failover uploads.

mod history;
mod inventory;
use crate::probe;
use crate::sources::{DownloadIngest, Driver, Store};
use crate::streaming::{classify_online_track_id, StreamingHub};
use crate::text::rx;
use crate::util::{self, ApiResult};
use parking_lot::{Condvar, Mutex};
use rand::Rng;
use regex::Regex;
use reqwest::blocking::Client;
use serde_json::{json, Map, Value};
use std::collections::{BTreeMap, HashMap, HashSet, VecDeque};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::Path;
use std::sync::{Arc, LazyLock};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

// Reuse the catalogue's genre, composer and catalogue-number rules rather than
// treating any nonempty WORK or CONDUCTOR credit as proof of classical music.
fn download_is_classical(track: &Value) -> bool {
    crate::mirror::normalize_track(track)
        .map(|t| crate::mirror::heur::is_classical(&t))
        .unwrap_or(false)
}

fn classical_destination(settings: &Value, track: &Value, explicit: &str) -> ApiResult<String> {
    let sources = util::as_arr(settings.get("sources"));
    if !explicit.is_empty() {
        if sources.iter().any(|s| util::s(s, "id") == explicit) {
            return Ok(explicit.to_string());
        }
        return util::fail(400, "指定的下载目标源不可用，请重新选择");
    }
    if util::b(settings, "autoRouteClassical") && download_is_classical(track) {
        let id = util::s(settings, "classicalSourceId");
        if sources.iter().any(|s| util::s(s, "id") == id && util::s(s, "libraryType") == "classical") {
            return Ok(id);
        }
        return util::fail(400, "未配置可用的古典下载目标，请在下载设置中选择古典馆目录");
    }
    let id = util::s(settings, "targetSourceId");
    if sources.iter().any(|s| util::s(s, "id") == id) {
        return Ok(id);
    }
    util::fail(400, "尚未配置可用的下载存储目标源，请先在「音源管理」添加本地目录、WebDAV 或 Samba")
}

// A preview must not present the standard default as the destination for all
// tracks when automatic routing can send them elsewhere.
fn preview_destinations(settings: &Value, explicit: &str, tracks: Option<&[Value]>) -> String {
    let sources = util::as_arr(settings.get("sources"));
    let label = |id: &str| sources.iter().find(|s| util::s(s, "id") == id)
        .map(|s| format!("{} [{}]", util::s(s, "name"), util::s(s, "kind").to_uppercase()));
    if !explicit.is_empty() {
        return match label(explicit) {
            Some(s) => format!("指定下载目标：\n📁 {s}"),
            None => "指定的下载目标不可用，加入队列时将报错。".into(),
        };
    }
    if let Some(items) = tracks.filter(|items| !items.is_empty()) {
        let mut destinations: BTreeMap<String, usize> = BTreeMap::new();
        let mut unresolved = 0;
        for track in items {
            match classical_destination(settings, track, "").ok().and_then(|id| label(&id)) {
                Some(s) => *destinations.entry(s).or_default() += 1,
                None => unresolved += 1,
            }
        }
        let mut lines = vec!["根据当前曲目信息预计保存到：".to_string()];
        for (name, count) in destinations { lines.push(format!("📁 {name}：{count} 首")); }
        if unresolved > 0 { lines.push(format!("{unresolved} 首的目标不可用，加入队列时将报错。")); }
        lines.push("加入队列时会重新确认目标；具体结果以任务详情为准。".into());
        return lines.join("\n");
    }
    let standard = label(&util::s(settings, "targetSourceId")).unwrap_or_else(|| "未配置".into());
    if !util::b(settings, "autoRouteClassical") {
        return format!("默认下载目标：\n📁 {standard}");
    }
    let classical = label(&util::s(settings, "classicalSourceId")).unwrap_or_else(|| "未配置（识别为古典时无法加入队列）".into());
    format!("尚未逐首确认目标；加入队列时按曲目信息分流：\n📁 古典：{classical}\n📁 其他或无法识别：{standard}")
}
static BAD_CHARS: LazyLock<Regex> = LazyLock::new(|| rx(r#"[\\/:*?"<>|\x00-\x1f]+"#));
static SPACES: LazyLock<Regex> = LazyLock::new(|| rx(r"\s+"));
static TIDAL_UUID: LazyLock<Regex> = LazyLock::new(|| rx(r"^[0-9a-fA-F-]{36}$"));
static CONTENT_RANGE: LazyLock<Regex> = LazyLock::new(|| rx(r"(?i)^bytes\s+(\d+)-(\d+)/(\d+|\*)"));
static PREVIEW_FETCH_ACTIVE: AtomicBool = AtomicBool::new(false);

fn collection_tracks(hub: &StreamingHub, src: &str, kind: &str, id: &str) -> ApiResult<Vec<Value>> {
    if src == "qobuz" || id.starts_with("qobuz:") {
        hub.qobuz_collection_tracks(kind, id, 0)
    } else if src == "netease" {
        hub.netease_collection_tracks(kind, id, 0)
    } else {
        hub.tidal_collection_tracks(kind, id, 0)
    }
}

struct Profile {
    gap: (f64, f64),
    burst_every: usize,
    burst_rest: (f64, f64),
    hourly_cap: usize,
}

fn profile(mode: &str) -> Profile {
    match mode {
        "strict" => Profile { gap: (18.0, 34.0), burst_every: 10, burst_rest: (55.0, 85.0), hourly_cap: 45 },
        "fast" => Profile { gap: (2.0, 4.0), burst_every: 0, burst_rest: (0.0, 0.0), hourly_cap: 0 },
        _ => Profile { gap: (8.0, 16.0), burst_every: 15, burst_rest: (35.0, 55.0), hourly_cap: 90 },
    }
}

pub fn sanitize_filename(name: &str, fallback: &str) -> String {
    let c = BAD_CHARS.replace_all(name.trim(), "_");
    let c = SPACES.replace_all(&c, " ");
    let c = c.trim().trim_matches(|ch| ch == ' ' || ch == '.');
    if c.is_empty() {
        fallback.to_string()
    } else {
        util::clip(c, 120)
    }
}

/// Square-crop and resize a cover to a 1000×1000 JPEG (quality 93).
pub fn format_cover_1000_jpeg(raw: &[u8]) -> Option<Vec<u8>> {
    if raw.is_empty() {
        return None;
    }
    match image::load_from_memory(raw) {
        Ok(img) => {
            let rgb = img.to_rgb8();
            let (w, h) = rgb.dimensions();
            let edge = w.min(h);
            let sq = if w != h && edge > 0 { image::imageops::crop_imm(&rgb, (w - edge) / 2, (h - edge) / 2, edge, edge).to_image() } else { rgb };
            let sized = if sq.dimensions() != (1000, 1000) { image::imageops::resize(&sq, 1000, 1000, image::imageops::FilterType::Lanczos3) } else { sq };
            let mut out = Vec::new();
            image::codecs::jpeg::JpegEncoder::new_with_quality(&mut out, 93).encode_image(&sized).ok()?;
            Some(out)
        }
        Err(_) => raw.starts_with(&[0xff, 0xd8, 0xff]).then(|| raw.to_vec()),
    }
}

/// Spec-compliant (RFC 9639) streaming FLAC metadata rewriter.
/// Avoids `lofty 0.22.4`'s FLAC write bug where missing end-PADDING causes `last_block_info`
/// to overwrite the first audio frame's `0xFF` sync byte while leaving `is_last=1` on SEEKTABLE.
fn write_flac_metadata(path: &Path, new_tags: &[(&str, String)], cover: Option<&[u8]>) -> anyhow::Result<()> {
    use std::io::{BufReader, BufWriter, Read, Seek, SeekFrom, Write};

    const MAX_BLOCK: usize = 0x00FF_FFFF;

    let mut src = BufReader::new(std::fs::File::open(path)?);
    let mut magic = [0u8; 4];
    src.read_exact(&mut magic)?;
    if &magic != b"fLaC" {
        anyhow::bail!("not a FLAC file");
    }

    let mut streaminfo: Option<Vec<u8>> = None;
    let mut preserved: Vec<(u8, Vec<u8>)> = Vec::new();
    let mut existing_vendor = String::new();
    let mut existing_comments: Vec<(String, String)> = Vec::new();
    let mut existing_pictures: Vec<Vec<u8>> = Vec::new();

    loop {
        let mut hdr = [0u8; 4];
        src.read_exact(&mut hdr)?;
        let is_last = (hdr[0] & 0x80) != 0;
        let btype = hdr[0] & 0x7F;
        let blen = ((hdr[1] as usize) << 16) | ((hdr[2] as usize) << 8) | (hdr[3] as usize);
        if btype == 127 {
            anyhow::bail!("invalid FLAC metadata block type 127");
        }
        let mut payload = vec![0u8; blen];
        src.read_exact(&mut payload)?;

        match btype {
            0 => {
                if payload.len() != 34 {
                    anyhow::bail!("invalid STREAMINFO length {}", payload.len());
                }
                streaminfo = Some(payload);
            }
            1 => {} // old PADDING will be replaced with a clean trailing PADDING block
            4 => {
                // Parse Vorbis Comments so we preserve vendor + any extra tags (e.g. ReplayGain)
                if payload.len() >= 8 {
                    let vlen = u32::from_le_bytes(payload[0..4].try_into().unwrap()) as usize;
                    if 4 + vlen + 4 <= payload.len() {
                        if let Ok(v) = std::str::from_utf8(&payload[4..4 + vlen]) {
                            if !v.is_empty() {
                                existing_vendor = v.to_string();
                            }
                        }
                        let mut off = 4 + vlen;
                        let count = u32::from_le_bytes(payload[off..off + 4].try_into().unwrap()) as usize;
                        off += 4;
                        for _ in 0..count.min(4096) {
                            if off + 4 > payload.len() {
                                break;
                            }
                            let clen = u32::from_le_bytes(payload[off..off + 4].try_into().unwrap()) as usize;
                            off += 4;
                            if off + clen > payload.len() {
                                break;
                            }
                            if let Ok(entry) = std::str::from_utf8(&payload[off..off + clen]) {
                                if let Some((k, v)) = entry.split_once('=') {
                                    existing_comments.push((k.to_string(), v.to_string()));
                                }
                            }
                            off += clen;
                        }
                    }
                }
            }
            6 => {
                // Keep non-front-cover pictures; if no new cover is given, keep existing front cover too
                let pic_type = if payload.len() >= 4 {
                    u32::from_be_bytes(payload[0..4].try_into().unwrap())
                } else {
                    0
                };
                if cover.is_none() || pic_type != 3 {
                    existing_pictures.push(payload);
                }
            }
            _ => {
                // Preserve SEEKTABLE (3), APPLICATION (2), CUESHEET (5), etc. untouched
                preserved.push((btype, payload));
            }
        }
        if is_last {
            break;
        }
    }

    let Some(si) = streaminfo else {
        anyhow::bail!("missing STREAMINFO block");
    };
    let audio_offset = src.stream_position()?;

    // Verify audio frames actually start with a valid FLAC frame sync (0xFF 0xF8..0xFB)
    let mut sync = [0u8; 2];
    src.read_exact(&mut sync)?;
    if sync[0] != 0xFF || (sync[1] & 0xFC) != 0xF8 {
        anyhow::bail!("unexpected audio sync {:02x} {:02x} at offset {audio_offset}", sync[0], sync[1]);
    }
    src.seek(SeekFrom::Start(audio_offset))?;

    // Merge Vorbis Comments (new_tags override matching keys case-insensitively)
    let override_keys: HashSet<String> = new_tags
        .iter()
        .filter(|(_, v)| !v.is_empty() && v != "0")
        .map(|(k, _)| k.to_ascii_uppercase())
        .collect();
    let mut final_comments: Vec<(String, String)> = existing_comments
        .into_iter()
        .filter(|(k, _)| !override_keys.contains(&k.to_ascii_uppercase()))
        .collect();
    for (k, v) in new_tags {
        if !v.is_empty() && v != "0" {
            final_comments.push(((*k).to_string(), v.clone()));
        }
    }

    let mut vc = Vec::new();
    let vendor = if existing_vendor.is_empty() { "ListeningRoom" } else { existing_vendor.as_str() };
    vc.extend_from_slice(&(vendor.len() as u32).to_le_bytes());
    vc.extend_from_slice(vendor.as_bytes());
    vc.extend_from_slice(&(final_comments.len() as u32).to_le_bytes());
    for (k, v) in &final_comments {
        let entry = format!("{k}={v}");
        vc.extend_from_slice(&(entry.len() as u32).to_le_bytes());
        vc.extend_from_slice(entry.as_bytes());
    }

    let mut blocks: Vec<(u8, Vec<u8>)> = Vec::new();
    blocks.push((0, si));
    if vc.len() <= MAX_BLOCK {
        blocks.push((4, vc));
    }
    if let Some(jpeg) = cover {
        let mime = b"image/jpeg";
        let desc = b"Cover (front)";
        let mut pic = Vec::with_capacity(32 + mime.len() + desc.len() + jpeg.len());
        pic.extend_from_slice(&3u32.to_be_bytes()); // Cover (front)
        pic.extend_from_slice(&(mime.len() as u32).to_be_bytes());
        pic.extend_from_slice(mime);
        pic.extend_from_slice(&(desc.len() as u32).to_be_bytes());
        pic.extend_from_slice(desc);
        pic.extend_from_slice(&0u32.to_be_bytes()); // width
        pic.extend_from_slice(&0u32.to_be_bytes()); // height
        pic.extend_from_slice(&0u32.to_be_bytes()); // color depth
        pic.extend_from_slice(&0u32.to_be_bytes()); // indexed colors
        pic.extend_from_slice(&(jpeg.len() as u32).to_be_bytes());
        pic.extend_from_slice(jpeg);
        if pic.len() <= MAX_BLOCK {
            blocks.push((6, pic));
        }
    }
    for pic in existing_pictures {
        if pic.len() <= MAX_BLOCK {
            blocks.push((6, pic));
        }
    }
    for (bt, p) in preserved {
        if p.len() <= MAX_BLOCK {
            blocks.push((bt, p));
        }
    }
    blocks.push((1, vec![0u8; 1024])); // Clean trailing PADDING block

    let tmp_path = path.with_extension("flac.tagtmp");
    let write_res = (|| -> anyhow::Result<()> {
        let mut dst = BufWriter::new(std::fs::File::create(&tmp_path)?);
        dst.write_all(b"fLaC")?;
        let last_idx = blocks.len() - 1;
        for (i, (btype, payload)) in blocks.iter().enumerate() {
            let hdr0 = (*btype & 0x7F) | if i == last_idx { 0x80 } else { 0 };
            let len = payload.len() as u32;
            dst.write_all(&[hdr0, ((len >> 16) & 0xFF) as u8, ((len >> 8) & 0xFF) as u8, (len & 0xFF) as u8])?;
            dst.write_all(payload)?;
        }
        std::io::copy(&mut src, &mut dst)?;
        dst.flush()?;
        Ok(())
    })();
    drop(src);
    if let Err(e) = write_res {
        let _ = std::fs::remove_file(&tmp_path);
        return Err(e);
    }
    std::fs::rename(&tmp_path, path)?;
    Ok(())
}

/// Fast, strict RFC 9639 FLAC container check run right after tagging and before moving/uploading
/// any downloaded FLAC to local disk or 115 Cloud. Rejects truncated blocks, premature `is_last`,
/// or a missing `0xFF 0xF8..0xFB` first audio frame sync so a corrupted file can never enter the library.
pub fn verify_flac_container(path: &Path) -> anyhow::Result<()> {
    use std::io::{BufReader, Read, Seek, SeekFrom};

    let meta = std::fs::metadata(path)?;
    if meta.len() < 46 {
        anyhow::bail!("FLAC 文件过小 ({} bytes)", meta.len());
    }
    let mut r = BufReader::new(std::fs::File::open(path)?);
    let mut magic = [0u8; 4];
    r.read_exact(&mut magic)?;
    if &magic != b"fLaC" {
        anyhow::bail!("缺少 fLaC 文件头");
    }
    let mut saw_streaminfo = false;
    loop {
        let mut hdr = [0u8; 4];
        r.read_exact(&mut hdr)?;
        let is_last = (hdr[0] & 0x80) != 0;
        let btype = hdr[0] & 0x7F;
        let blen = ((hdr[1] as u64) << 16) | ((hdr[2] as u64) << 8) | (hdr[3] as u64);
        if btype == 127 {
            anyhow::bail!("非法 FLAC 元数据块类型 127");
        }
        if btype == 0 {
            if blen != 34 {
                anyhow::bail!("STREAMINFO 长度异常 ({blen})");
            }
            saw_streaminfo = true;
        }
        r.seek(SeekFrom::Current(blen as i64))?;
        if is_last {
            break;
        }
    }
    if !saw_streaminfo {
        anyhow::bail!("缺少 STREAMINFO 元数据块");
    }
    let audio_pos = r.stream_position()?;
    if audio_pos + 2 > meta.len() {
        anyhow::bail!("FLAC 缺少音频帧数据");
    }
    let mut sync = [0u8; 2];
    r.read_exact(&mut sync)?;
    if sync[0] != 0xFF || (sync[1] & 0xFC) != 0xF8 {
        anyhow::bail!("FLAC 首帧同步头损坏 ({:02x} {:02x} @ {audio_pos})", sync[0], sync[1]);
    }
    Ok(())
}

const NETEASE_DOWNLOAD_LEVEL: &str = "lossless";

fn netease_download_stream(info: Value) -> ApiResult<Value> {
    if !util::s(&info, "reportedLevel").eq_ignore_ascii_case(NETEASE_DOWNLOAD_LEVEL)
        || !util::s(&info, "ext").eq_ignore_ascii_case("flac")
        || util::i(&info, "sampleRate", 0) >= 192_000
    {
        return util::fail(422, "网易云仅接受普通无损 FLAC，拒绝增强档、192 kHz 及有损音源");
    }
    Ok(info)
}

fn validate_netease_header(head: &[u8]) -> anyhow::Result<()> {
    let info = probe::probe_header_bytes(head, "track.flac", 0);
    let rate = info.get("sampleRate").and_then(Value::as_i64).unwrap_or(0);
    if !head.starts_with(b"fLaC") || !(1..192_000).contains(&rate) {
        anyhow::bail!("网易云 FLAC 采样率不符合要求（{rate} Hz），已拒绝保存");
    }
    Ok(())
}

fn validate_download_format(platform: &str, ext: &str) -> anyhow::Result<()> {
    if platform == "netease" && !ext.eq_ignore_ascii_case("flac") {
        anyhow::bail!("网易云未返回无损 FLAC（返回格式：{}），已拒绝下载", ext);
    }
    Ok(())
}

fn normalize_requested_quality(raw: &str) -> String {
    match raw.trim().to_uppercase().as_str() {
        "" | "BEST" => String::new(),
        "MAX" | "HI_RES_LOSSLESS" | "HIRES_LOSSLESS" | "HI-RES" | "27" => "HI_RES_LOSSLESS".into(),
        "7" | "24/96" | "HI_RES_96" => "QOBUZ_7".into(),
        "HIGH" | "LOSSLESS" | "CD" | "SQ" | "6" => "LOSSLESS".into(),
        "LOW" | "AAC" | "EXHIGH" | "320K" => "HIGH".into(),
        "LOW96" | "LOW_96" | "STANDARD" | "128K" | "5" | "MP3" => "LOW".into(),
        "DOLBY_ATMOS" | "ATMOS" => "DOLBY_ATMOS".into(),
        "SONY_360RA" | "360" => "SONY_360RA".into(),
        other => other.into(),
    }
}

fn requested_quality_allows_lossy(req_q: &str) -> bool {
    matches!(req_q, "HIGH" | "LOW")
}

fn tidal_stream_quality_for(req_q: &str) -> &'static str {
    match req_q {
        "LOSSLESS" => "LOSSLESS",
        "HIGH" => "HIGH",
        "LOW" => "LOW",
        _ => "HI_RES_LOSSLESS",
    }
}

fn qobuz_format_for(req_q: &str) -> i64 {
    match req_q {
        "QOBUZ_7" => 7,
        "LOSSLESS" => 6,
        "HIGH" | "LOW" => 5,
        _ => 27,
    }
}

fn netease_level_for(req_q: &str) -> &'static str {
    match req_q {
        "HIGH" => "exhigh",
        "LOW" => "standard",
        _ => NETEASE_DOWNLOAD_LEVEL,
    }
}

/// Embed audiophile tags and the cover into FLAC / MP3 files.
pub fn embed_audio_metadata(path: &Path, ext: &str, track: &Value, cover: Option<&[u8]>) {
    let s = |k: &str| util::s(track, k);
    let aa = { let a = s("albumArtist"); if a.is_empty() { s("artist") } else { a } };

    if ext == "flac" {
        let rg_db = |k: &str| {
            track.get(k).and_then(Value::as_f64).map(|v| format!("{v:+.2} dB")).unwrap_or_default()
        };
        let rg_pk = |k: &str| {
            track.get(k).and_then(Value::as_f64).filter(|v| *v > 0.0).map(|v| format!("{v:.6}")).unwrap_or_default()
        };
        let tags = [
            ("TITLE", s("title")),
            ("ARTIST", s("artist")),
            ("ALBUM", s("album")),
            ("ALBUMARTIST", aa),
            ("TRACKNUMBER", s("trackNumber")),
            ("DISCNUMBER", s("discNumber")),
            ("DATE", s("year")),
            ("GENRE", s("genre")),
            ("COMPOSER", s("composer")),
            ("WORK", s("work")),
            ("MOVEMENTNAME", s("part")),
            ("CONDUCTOR", s("conductor")),
            ("ENSEMBLE", s("ensemble")),
            ("LABEL", s("label")),
            ("PRODUCER", s("producer")),
            ("ENGINEER", s("engineer")),
            ("ISRC", s("isrc")),
            ("COPYRIGHT", s("copyright")),
            ("REPLAYGAIN_TRACK_GAIN", rg_db("rgTrackGain")),
            ("REPLAYGAIN_TRACK_PEAK", rg_pk("rgTrackPeak")),
            ("REPLAYGAIN_ALBUM_GAIN", rg_db("rgAlbumGain")),
            ("REPLAYGAIN_ALBUM_PEAK", rg_pk("rgAlbumPeak")),
        ];
        if let Err(e) = write_flac_metadata(path, &tags, cover) {
            tracing::warn!(path = %path.display(), err = %e, "FLAC metadata embed skipped (keeping original audio intact)");
        }
        return;
    }

    if ext != "mp3" {
        return;
    }

    use lofty::config::WriteOptions;
    use lofty::file::TaggedFileExt;
    use lofty::picture::{MimeType, Picture, PictureType};
    use lofty::tag::{ItemKey, Tag, TagExt, TagType};
    let _ = (|| -> Option<()> {
        let tag_type = TagType::Id3v2;
        let mut tf = lofty::read_from_path(path).ok()?;
        if tf.tag(tag_type).is_none() {
            tf.insert_tag(Tag::new(tag_type));
        }
        let tag = tf.tag_mut(tag_type)?;
        let mut set = |key: ItemKey, v: String| {
            if !v.is_empty() && v != "0" {
                tag.insert_text(key, v);
            }
        };
        set(ItemKey::TrackTitle, s("title"));
        set(ItemKey::TrackArtist, s("artist"));
        set(ItemKey::AlbumTitle, s("album"));
        set(ItemKey::AlbumArtist, aa);
        set(ItemKey::TrackNumber, s("trackNumber"));
        set(ItemKey::DiscNumber, s("discNumber"));
        set(ItemKey::RecordingDate, s("year"));
        set(ItemKey::Genre, s("genre"));
        set(ItemKey::Composer, s("composer"));
        set(ItemKey::Work, s("work"));
        set(ItemKey::Movement, s("part"));
        set(ItemKey::Conductor, s("conductor"));
        set(ItemKey::Publisher, s("label"));
        set(ItemKey::Isrc, s("isrc"));
        if let Some(c) = cover {
            tag.remove_picture_type(PictureType::CoverFront);
            tag.push_picture(Picture::new_unchecked(PictureType::CoverFront, Some(MimeType::Jpeg), Some("Cover (front)".into()), c.to_vec()));
        }
        tag.save_to_path(path, WriteOptions::default()).ok()
    })();
}

// A single consumer can coalesce consecutive tracks even with one transfer slot.
// The first item's deadline never slides forward as more tracks arrive.
const INGEST_LIMIT: usize = 12;
const INGEST_WINDOW: Duration = Duration::from_millis(2400);
const PLAYBACK_WINDOW: Duration = Duration::from_secs(4);

struct PendingIngest {
    item: DownloadIngest,
    ready: Instant,
    deadline: Instant,
}

// Only this persistence-only representation includes probe results. No pending
// data enters a job map returned by list/info, including on crash recovery.
#[derive(serde::Serialize)]
struct JobSnapshot<'a> {
    #[serde(flatten)]
    job: &'a Map<String, Value>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pending_ingest: Option<&'a DownloadIngest>,
}

#[derive(Default, Clone)]
struct ExpandProgress {
    active: bool,
    label: String,
    done: usize,
    total: usize,
    queued: usize,
    skipped: usize,
    failed: usize,
}

#[derive(Default)]
struct Inner {
    pending: HashMap<String, PendingIngest>,
    committing: HashSet<String>,
    jobs: HashMap<String, Map<String, Value>>,
    order: Vec<String>,
    cancel: HashSet<String>,
    pause_requeue: HashSet<String>,
    paused_auth: HashSet<String>,
    uploaded_covers: HashSet<String>,
    cover_cache: HashMap<String, Vec<u8>>,
    revision: i64,
    active_qobuz: usize,
    qobuz_streak: usize,
    qobuz_next_at: f64,
    qobuz_reason: String,
    qobuz_recent: VecDeque<f64>,
    parallel: usize,
    qobuz_mode: String,
    paused: bool,
    active_workers: usize,
    expanding: ExpandProgress,
}

pub struct Downloads {
    store: Arc<Store>,
    hub: Arc<StreamingHub>,
    staging: std::path::PathBuf,
    inner: Mutex<Inner>,
    persist_lock: Mutex<i64>,
    wake: Condvar,
}

static EPOCH: LazyLock<Instant> = LazyLock::new(Instant::now);
fn mono() -> f64 {
    EPOCH.elapsed().as_secs_f64()
}

fn jget<'a>(j: &'a Map<String, Value>, k: &str) -> &'a Value {
    j.get(k).unwrap_or(&Value::Null)
}

fn jstate(j: &Map<String, Value>) -> String {
    util::py_str(jget(j, "state"))
}

fn jtrack(j: &Map<String, Value>) -> i64 {
    util::py_int(jget(j, "track"), 0)
}

fn reset_job(j: &mut Map<String, Value>) {
    j.insert("state".into(), json!("queued"));
    for (k, v) in [("stage", json!("")), ("bytes", json!(0)), ("total", json!(0)), ("speedBps", json!(0)), ("error", json!(""))] {
        j.insert(k.into(), v);
    }
}

fn err_msg(e: &anyhow::Error) -> String {
    match e.downcast_ref::<util::ApiError>() {
        Some(a) => a.message.clone(),
        None => e.to_string(),
    }
}

struct TransferMeter {
    sample: (Instant, i64),
    burst: (Instant, i64),
    speed: f64,
}

impl TransferMeter {
    fn new() -> Self {
        let start = (Instant::now(), 0);
        Self { sample: start, burst: start, speed: 0.0 }
    }

    // Bound work spent updating queue JSON. During playback, space out fast
    // bursts of staging and target I/O, without delaying slower transfers.
    fn observe(&mut self, bytes: i64, total: i64, playing: bool) -> Option<i64> {
        if bytes < self.sample.1 || bytes < self.burst.1 {
            *self = Self::new();
        }
        if bytes - self.burst.1 >= 512 * 1024 {
            if playing {
                let pause = Duration::from_millis(16).saturating_sub(self.burst.0.elapsed());
                if !pause.is_zero() {
                    std::thread::sleep(pause);
                }
            }
            self.burst = (Instant::now(), bytes);
        }
        if total > 0 && bytes >= total {
            return Some(0);
        }
        let elapsed = self.sample.0.elapsed().as_secs_f64();
        if elapsed < 0.15 {
            return None;
        }
        let inst = (bytes - self.sample.1) as f64 / elapsed;
        self.speed = if self.speed <= 0.0 { inst } else { self.speed * 0.55 + inst * 0.45 };
        self.sample = (Instant::now(), bytes);
        Some(self.speed.round() as i64)
    }
}

fn transfer_rates(j: &Map<String, Value>) -> (i64, i64) {
    if jget(j, "state") != "transferring" {
        return (0, 0);
    }
    let total = util::py_int(jget(j, "total"), 0);
    if total > 0 && util::py_int(jget(j, "bytes"), 0) >= total {
        return (0, 0);
    }
    let speed = util::py_int(jget(j, "speedBps"), 0).max(0);
    match jget(j, "stage").as_str() {
        Some("downloading") => (speed, 0),
        Some("uploading") => (0, speed),
        _ => (0, 0),
    }
}

fn worker_limit(configured: usize, playing: bool) -> usize {
    if playing { 1 } else { configured }
}

impl Inner {
    fn take_persist_snapshot(&mut self) -> Option<(i64, String)> {
        self.revision += 1;
        let rev = self.revision;
        self.snapshot().ok().map(|snap| (rev, snap))
    }

    fn snapshot(&self) -> serde_json::Result<String> {
        let start = self.order.len().saturating_sub(5000);
        let jobs: Vec<_> = self.order.iter().enumerate().filter_map(|(index, id)| {
            let job = self.jobs.get(id)?;
            let pending_ingest = self.pending.get(id).map(|p| &p.item);
            let active = matches!(jstate(job).as_str(), "" | "queued" | "preparing" | "transferring" | "waiting");
            (index >= start || active || pending_ingest.is_some()).then_some(JobSnapshot { job, pending_ingest })
        }).collect();
        serde_json::to_string(&jobs)
    }

    fn restore(&mut self, mut j: Map<String, Value>) {
        let id = util::py_str(jget(&j, "id"));
        if id.is_empty() || self.jobs.contains_key(&id) {
            return;
        }
        if matches!(jstate(&j).as_str(),"preparing"|"transferring"){
            history::note(&mut j,"服务重启，任务中断",None);
        }
        let pending = j.remove("pending_ingest").and_then(|v| serde_json::from_value::<DownloadIngest>(v).ok());
        j.insert("speedBps".into(), json!(0));
        j.insert("stage".into(), json!(""));
        if let Some(item) = pending {
            self.pending.insert(id.clone(), PendingIngest { item, ready: Instant::now(), deadline: Instant::now() });
            if jget(&j, "state") == "transferring" || (!self.paused && jget(&j, "state") == "queued") {
                j.insert("state".into(), json!("transferring"));
                // The upsert may already have committed when the process died.
                // Replay the same source/path; never fetch or upload it again.
                j.insert("stage".into(), json!("database"));
            }
        } else if matches!(jget(&j, "state").as_str(), Some("transferring" | "preparing")) {
            reset_job(&mut j);
        }
        self.jobs.insert(id.clone(), j);
        self.order.push(id);
    }

    fn park_running(&mut self) {
        let running: Vec<_> = self.jobs.iter()
            .filter(|(_, j)| matches!(jget(j, "state").as_str(), Some("preparing" | "transferring")))
            .map(|(id, _)| id.clone()).collect();
        for id in running {
            if !self.committing.contains(&id) && !self.queue_pending(&id) {
                // Only the interrupted worker consumes this marker. Resume
                // may arrive first, while the old transfer is still unwinding.
                self.pause_requeue.insert(id.clone());
                self.cancel.insert(id);
            }
        }
    }

    fn queue_pending(&mut self, id: &str) -> bool {
        let Some(p) = self.pending.get_mut(id) else { return false };
        let Some(j) = self.jobs.get_mut(id) else { return false };
        p.ready = Instant::now();
        p.deadline = p.ready;
        if jstate(j)=="failed" {
            history::note(j,"手动重试入库，不重新传输",None);
        }
        j.remove("indexRetries");
        j.insert("state".into(), json!(if self.paused { "queued" } else { "transferring" }));
        j.insert("stage".into(), json!(if self.paused { "" } else { "database" }));
        j.insert("failure".into(), json!(""));
        j.insert("error".into(), json!(""));
        true
    }

    fn stage_ingest(&mut self, id: &str, item: DownloadIngest, resolution: &str, playing: bool) -> anyhow::Result<()> {
        if self.cancel.contains(id) {
            anyhow::bail!("已取消");
        }
        let j = self.jobs.get_mut(id).filter(|j| jget(j, "state") == "transferring").ok_or_else(|| anyhow::anyhow!("已取消"))?;
        j.insert("stage".into(), json!("database"));
        j.insert("speedBps".into(), json!(0));
        history::note(j,"等待入库",Some(item.file_size));
        j.insert("savedPath".into(), json!(item.rel_path));
        j.insert("resolution".into(), json!(resolution));
        let ready = Instant::now();
        let deadline = ready + if playing { PLAYBACK_WINDOW } else { INGEST_WINDOW };
        self.pending.insert(id.into(), PendingIngest { item, ready, deadline });
        Ok(())
    }

    fn ready_count(&self) -> usize {
        self.pending.keys().filter(|id| self.jobs.get(*id).is_some_and(|j| jget(j, "state") == "transferring")).count()
    }

    fn ingest_batch(&mut self) -> Result<Vec<String>, Duration> {
        let now = Instant::now();
        let mut delay = Duration::MAX;
        let mut ready: Vec<_> = self.pending.iter().filter_map(|(id, p)| {
            let j = self.jobs.get(id)?;
            if jget(j, "state") != "transferring" || self.committing.contains(id) {return None;}
            if p.ready > now {delay = delay.min(p.ready - now); return None;}
            Some((p.ready, id))
        }).collect();
        ready.sort_unstable();
        let Some(&(_, id)) = ready.first() else { return Err(delay) };
        let first_job = &self.jobs[id];
        let batch = jget(first_job, "batch");
        let album = jget(first_job, "album");
        let deadline = self.pending[id].deadline;
        if ready.len() < INGEST_LIMIT && Instant::now() < deadline {
            // Skip the delay for a single track and for an album's last track.
            let more = self.jobs.iter().any(|(other, j)| {
                !self.pending.contains_key(other)
                    && (matches!(jget(j, "state").as_str(), Some("preparing" | "transferring"))
                        || (!self.paused && jget(j, "state") == "queued" && !self.paused_auth.contains(classify_online_track_id(jtrack(j)).0)))
                    && ((util::truthy(batch) && jget(j, "batch") == batch)
                        || (util::truthy(album) && jget(j, "album") == album && jget(j, "artist") == jget(first_job, "artist")))
            });
            if more {
                return Err(deadline.saturating_duration_since(Instant::now()));
            }
        }
        let ids: Vec<_> = ready.into_iter().take(INGEST_LIMIT).map(|(_, id)| id.clone()).collect();
        // Cancellation and pause can still park an item while it is waiting,
        // but never report it cancelled once the transaction has begun.
        self.committing.extend(ids.iter().cloned());
        Ok(ids)
    }

    fn finish_ingest(&mut self, id: &str, result: ApiResult<i64>) {
        self.committing.remove(id);
        let Some(j) = self.jobs.get_mut(id) else { return };
        match &result {
            Ok(_) => history::note(j,"入库成功",None),
            Err(e) => history::note(j,&format!("入库失败 · {}",history::reason(&e.message)),None),
        }
        if result.is_err() { j.insert("failureStage".into(), json!("indexing")); } else { j.remove("failureStage"); }
        j.insert("stage".into(), json!(""));
        j.insert("speedBps".into(), json!(0));
        match result {
            Ok(_) => {
                self.pending.remove(id);
                j.insert("state".into(), json!("complete"));
                j.insert("completedAt".into(), json!(util::now_ms()));
            }
            Err(err) => {
                // Repeat only the local indexing operation, never a transfer.
                let retries = util::py_int(jget(j, "indexRetries"), 0);
                if (0..2).contains(&retries) && inventory::transient(&err.message) {
                    if let Some(p) = self.pending.get_mut(id) {
                        p.ready = Instant::now() + Duration::from_secs(if retries == 0 { 2 } else { 8 });
                        p.deadline = p.ready;
                        history::note(j, if retries == 0 {"2 秒后重试入库"}else{"8 秒后重试入库"},None);
                        j.insert("indexRetries".into(), json!(retries + 1));
                        j.insert("stage".into(), json!("database"));
                        j.insert("state".into(), json!(if self.paused {"queued"} else {"transferring"}));
                        return;
                    }
                }
                // Retain the uploaded file and metadata for an explicit retry.
                j.insert("state".into(), json!("failed"));
                j.insert("failure".into(), json!("other"));
                j.insert("error".into(), json!(err.message));
            }
        }
    }
}

impl Downloads {
    pub fn new(store: Arc<Store>, hub: Arc<StreamingHub>) -> Arc<Self> {
        let staging = store.data_dir.join("dl_staging");
        let _ = std::fs::create_dir_all(&staging);
        // Reclaim orphaned staging directories/files left behind by crashes or SIGKILL.
        if let Ok(rd) = std::fs::read_dir(&staging) {
            let mut removed = 0usize;
            for entry in rd.flatten() {
                let p = entry.path();
                let ok = if p.is_dir() {
                    std::fs::remove_dir_all(&p).is_ok()
                } else {
                    std::fs::remove_file(&p).is_ok()
                };
                if ok {
                    removed += 1;
                }
            }
            if removed > 0 {
                tracing::info!(removed, path = %staging.display(), "Cleaned orphaned download staging entries on startup");
            }
        }
        let me = Arc::new(Self {
            store,
            hub,
            staging,
            inner: Mutex::new(Inner { revision: 1, ..Default::default() }),
            persist_lock: Mutex::new(0),
            wake: Condvar::new(),
        });
        let cfg = me.get_settings();
        {
            let mut i = me.inner.lock();
            i.parallel = util::i(&cfg, "parallel", 2).clamp(1, 4) as usize;
            i.qobuz_mode = util::s(&cfg, "qobuzSafeMode");
            i.paused = util::b(&cfg, "paused");
            if let Value::Array(arr) = me.store.get_kv_json("download_jobs_v1") {
                for job in arr {
                    if let Value::Object(j) = job {
                        i.restore(j);
                    }
                }
            }
        }
        let consumer = me.clone();
        std::thread::Builder::new().name("dl-ingest".into()).spawn(move || consumer.ingest_loop()).expect("start download ingest worker");
        for n in 0..4 {
            let w = me.clone();
            std::thread::Builder::new().name(format!("dl-worker-{n}")).spawn(move || w.worker_loop()).ok();
        }
        me
    }

    pub fn revision(&self) -> i64 {
        self.inner.lock().revision
    }

    // ------------------------------------------------------------------ settings & routing

    pub fn get_settings(&self) -> Value {
        let cfg = self.store.get_kv_json("download_settings");
        let sources: Vec<Value> = self.store.list_sources(true).into_iter().filter(|s| util::b(s, "enabled")).collect();
        let std_default = sources
            .iter()
            .find(|s| util::s(s, "libraryType") != "classical")
            .or(sources.first())
            .map(|s| util::s(s, "id"))
            .unwrap_or_default();
        let cls_default = sources.iter().find(|s| util::s(s, "libraryType") == "classical").map(|s| util::s(s, "id")).unwrap_or_default();
        let valid: HashSet<String> = sources.iter().map(|s| util::s(s, "id")).collect();
        let mut target = util::s(&cfg, "targetSourceId");
        if !valid.contains(&target) {
            target = std_default;
        }
        let mut cls = util::s(&cfg, "classicalSourceId");
        if cls.is_empty() {
            cls = cls_default;
        } else if !sources.iter().any(|s| util::s(s, "id") == cls && util::s(s, "libraryType") == "classical") {
            cls.clear();
        }
        let mut q = util::or(util::s(&cfg, "qobuzSafeMode"), "balanced").to_lowercase();
        if !["strict", "balanced", "fast"].contains(&q.as_str()) {
            q = "balanced".into();
        }
        json!({
            "targetSourceId": target, "classicalSourceId": cls,
            "autoRouteClassical": util::b_or(&cfg, "autoRouteClassical", true),
            "parallel": util::py_int(cfg.get("parallel").unwrap_or(&json!(2)), 2).clamp(1, 4),
            "qobuzSafeMode": q, "paused": util::b(&cfg, "paused"),
            "sources": sources.iter().map(|s| json!({"id": s["id"], "name": s["name"], "kind": s["kind"], "libraryType": s["libraryType"]})).collect::<Vec<_>>(),
        })
    }

    pub fn save_settings(&self, update: &Value) -> Value {
        let cur = self.get_settings();
        let pick = |k: &str| update.get(k).cloned().unwrap_or_else(|| cur[k].clone());
        let mut q = util::py_str(&pick("qobuzSafeMode")).to_lowercase();
        if !["strict", "balanced", "fast"].contains(&q.as_str()) {
            q = util::s(&cur, "qobuzSafeMode");
        }
        let merged = json!({
            "targetSourceId": util::py_str(&pick("targetSourceId")),
            "classicalSourceId": util::py_str(&pick("classicalSourceId")),
            "autoRouteClassical": util::truthy(&pick("autoRouteClassical")),
            "parallel": util::py_int(&pick("parallel"), 2).clamp(1, 4),
            "qobuzSafeMode": q,
            "paused": util::truthy(&update.get("paused").cloned().unwrap_or_else(|| cur.get("paused").cloned().unwrap_or(json!(false)))),
        });
        self.store.set_kv("download_settings", &util::to_json(&merged));
        let routing_changed = ["targetSourceId", "classicalSourceId", "autoRouteClassical"].iter().any(|k| merged[*k] != cur[*k]);
        let pending = {
            let mut i = self.inner.lock();
            let mut dirty = false;
            i.parallel = util::i(&merged, "parallel", 2) as usize;
            i.paused = util::b(&merged, "paused");
            if i.paused && util::b(update, "stopRunning") {
                // Park waiting files before waking the consumer, under the
                // same lock as the pause flag. Started transactions drain.
                i.park_running();
                dirty = true;
            } else if !i.paused {
                let waiting: Vec<_> = i.pending.keys().filter(|id| jget(&i.jobs[*id], "state") == "queued").cloned().collect();
                for id in waiting {
                    i.queue_pending(&id);
                }
            }
            if i.qobuz_mode != q {
                i.qobuz_mode = q.clone();
                if q == "fast" {
                    i.qobuz_next_at = i.qobuz_next_at.min(mono() + 2.0);
                    i.qobuz_reason.clear();
                }
            }
            if routing_changed {
                let ids: Vec<String> = i.jobs.keys().cloned().collect();
                for id in ids {
                    let (st, meta) = { let j = &i.jobs[&id]; (jstate(j), jget(j, "trackMeta").clone()) };
                    if (st == "queued" || st == "waiting") && !i.pending.contains_key(&id) && util::py_str(jget(&i.jobs[&id], "explicitTargetSourceId")).is_empty() {
                        if let Ok(sid) = self.pick_target(&meta, "") {
                            let label = self.target_label(&sid);
                            let j = i.jobs.get_mut(&id).unwrap();
                            if util::py_str(jget(j, "targetSourceId")) != sid {
                                j.insert("targetSourceId".into(), json!(sid));
                                j.insert("targetLabel".into(), json!(label));
                                dirty = true;
                            }
                        }
                    }
                }
            }
            if dirty { i.take_persist_snapshot() } else { None }
        };
        self.flush_persist(pending);
        self.wake.notify_all();
        self.get_settings()
    }

    fn target_label(&self, sid: &str) -> String {
        match self.store.get_source_raw(sid) {
            Some(s) => format!("{} ({})", s.name, s.kind.to_uppercase()),
            None => sid.to_string(),
        }
    }

    fn find_failover_source(&self, failed: &str) -> Option<String> {
        let failed_cfg = self.store.get_source_raw(failed).map(|s| serde_json::to_string(&s.config).unwrap_or_default().to_lowercase()).unwrap_or_default();
        let failed_type = self.store.get_source_raw(failed).map(|s| s.library_type).unwrap_or_default();
        let sources: Vec<Value> = self.store.list_sources(true).into_iter().filter(|s| util::b(s, "enabled") && util::s(s, "id") != failed && util::s(s, "libraryType") == failed_type).collect();
        let cfg_of = |s: &Value| serde_json::to_string(s.get("config").unwrap_or(&Value::Null)).unwrap_or_default().to_lowercase();
        if failed_cfg.contains("115") {
            let (mut local, mut remote) = (vec![], vec![]);
            for s in &sources {
                let c = cfg_of(s);
                if util::s(s, "kind") == "webdav" && c.contains("115") {
                    if c.contains("127.0.0.1") || c.contains("localhost") { local.push(util::s(s, "id")) } else { remote.push(util::s(s, "id")) }
                }
            }
            for cand in local {
                if self.store.get_driver(&cand).ok().map(|d| d.test_connection().is_ok()).unwrap_or(false) {
                    return Some(cand);
                }
            }
            if let Some(r) = remote.first() {
                return Some(r.clone());
            }
        }
        if failed_cfg.contains("baidu") || failed_cfg.contains("百度") {
            for s in &sources {
                let c = cfg_of(s);
                if util::s(s, "kind") == "webdav" && (c.contains("baidu") || c.contains("百度")) && c.contains("音乐下载") {
                    return Some(util::s(s, "id"));
                }
            }
        }
        let def = util::s(&self.get_settings(), "targetSourceId");
        (!def.is_empty() && def != failed && sources.iter().any(|s| util::s(s, "id") == def)).then_some(def)
    }

    fn pick_target(&self, track: &Value, explicit: &str) -> ApiResult<String> {
        classical_destination(&self.get_settings(), track, explicit)
    }

    fn flush_persist(&self, pending: Option<(i64, String)>) {
        let Some((rev, snap)) = pending else { return };
        let mut last_rev = self.persist_lock.lock();
        if rev > *last_rev {
            self.store.set_kv("download_jobs_v1", &snap);
            *last_rev = rev;
        }
    }

    pub fn has_active(&self) -> bool {
        self.inner.lock().jobs.values().any(|j| ["queued", "preparing", "transferring"].contains(&jstate(j).as_str()))
    }

    fn retarget(&self, j: &mut Map<String, Value>) {
        if let Ok(sid) = self.pick_target(jget(j, "trackMeta"), &util::py_str(jget(j, "explicitTargetSourceId"))) {
            j.insert("targetLabel".into(), json!(self.target_label(&sid)));
            j.insert("targetSourceId".into(), json!(sid));
        }
    }

    // ------------------------------------------------------------------ enqueue & control

    fn collection(&self, src: &str, kind: &str, id: &str) -> ApiResult<Vec<Value>> {
        collection_tracks(&self.hub, src, kind, id)
    }

    fn preview_album_tracks(&self, src: &str, id: &str) -> Option<Vec<Value>> {
        // One bounded background request prevents a slow provider from hanging
        // the confirmation dialog or spawning an unbounded number of workers.
        if PREVIEW_FETCH_ACTIVE.compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire).is_err() {
            return None;
        }
        struct Reset;
        impl Drop for Reset { fn drop(&mut self) { PREVIEW_FETCH_ACTIVE.store(false, Ordering::Release); } }
        let hub = self.hub.clone();
        let src = src.to_string();
        let id = id.to_string();
        let (tx, rx) = std::sync::mpsc::sync_channel(1);
        if std::thread::Builder::new().name("dl-preview".into()).spawn(move || {
            let _reset = Reset;
            let _ = tx.send(collection_tracks(&hub, &src, "ALBUM", &id));
        }).is_err() {
            PREVIEW_FETCH_ACTIVE.store(false, Ordering::Release);
            return None;
        }
        rx.recv_timeout(Duration::from_secs(8)).ok().and_then(Result::ok)
    }

    fn track_for_id(&self, tid: i64, body: Option<&Value>) -> ApiResult<Value> {
        match classify_online_track_id(tid).0 {
            "qobuz" => self.hub.qobuz_track_info(tid),
            "netease" => {
                let b = body.cloned().unwrap_or(json!({}));
                let title = util::s(&b, "title");
                Ok(json!({
                    "id": tid, "kind": "netease", "source": "网易云",
                    "title": if title.is_empty() { format!("网易云曲目 {tid}") } else { title },
                    "artist": util::s(&b, "artist"), "album": util::s(&b, "album"),
                }))
            }
            _ => self.hub.tidal_track_info(tid),
        }
    }

    fn enqueue_tracks_batch(&self, tracks: &[Value], batch: &str, explicit: &str, req_quality: &str) -> ApiResult<(usize, usize)> {
        let (mut queued, mut skipped) = (0, 0);
        let mut i = self.inner.lock();
        let mut active: HashSet<i64> =
            i.jobs.values().filter(|j| ["queued", "preparing", "transferring", "complete"].contains(&jstate(j).as_str())).map(jtrack).collect();
        // Resolve all new destinations before inserting anything: an unavailable
        // classical target must not leave a partially queued album behind.
        let mut planned = Vec::new();
        for tr in tracks {
            let tid = util::py_int(tr.get("id").unwrap_or(&Value::Null), 0);
            if tid == 0 || active.contains(&tid) {
                skipped += 1;
                continue;
            }
            let sid = self.pick_target(tr, explicit)?;
            active.insert(tid);
            planned.push((tr, tid, sid));
        }
        for (tr, tid, sid) in planned {
            let plat = classify_online_track_id(tid).0;
            let pname = match plat {
                "netease" => "网易云",
                "qobuz" => "Qobuz",
                _ => "TIDAL",
            };
            let q_label = if !req_quality.is_empty() {
                match req_quality {
                    "HI_RES_LOSSLESS" => "Max".to_string(),
                    "QOBUZ_7" => "Hi-Res 24/96".to_string(),
                    "LOSSLESS" => "High (无损)".to_string(),
                    "HIGH" => "Low (高品)".to_string(),
                    "LOW" => "Low (标准)".to_string(),
                    "DOLBY_ATMOS" => "Dolby Atmos".to_string(),
                    "SONY_360RA" => "360 Audio".to_string(),
                    _ => util::or(util::s(tr, "qualityLabel"), "无损 FLAC"),
                }
            } else {
                util::or(util::s(tr, "qualityLabel"), "无损 FLAC")
            };
            let jid = format!("dl_{tid}_{}", &util::token_hex(3));
            let job = json!({
                "id": jid, "track": tid, "title": util::s(tr, "title"), "artist": util::s(tr, "artist"),
                "album": util::s(tr, "album"), "cover": util::s(tr, "cover"), "source": pname,
                "quality": q_label, "requestedQuality": req_quality, "resolution": "", "state": "queued",
                "stage": "", "bytes": 0, "total": 0, "speedBps": 0, "priority": 0,
                "batch": if batch.is_empty() { util::s(tr, "album") } else { batch.to_string() },
                "targetSourceId": sid, "targetLabel": self.target_label(&sid), "explicitTargetSourceId": explicit, "savedPath": "", "error": "",
                "failure": "", "attempts": 0, "trackMeta": tr, "createdAt": util::now_secs(),
            });
            if let Value::Object(m) = job {
                i.jobs.insert(jid.clone(), m);
            }
            i.order.push(jid);
            queued += 1;
        }
        let pending = if queued > 0 { i.take_persist_snapshot() } else { None };
        drop(i);
        self.flush_persist(pending);
        if batch.starts_with("alb:") && !tracks.is_empty() {
            self.store.set_kv(&format!("album_manifest:{batch}"), &util::to_json(&inventory::manifest(tracks)));
        }
        if queued > 0 {
            self.wake.notify_all();
        }
        Ok((queued, skipped))
    }

    pub fn enqueue_request(self: &Arc<Self>, body: &Value) -> ApiResult<Value> {
        let explicit = util::st(body, "targetSourceId");
        let src = util::st(body, "source").to_lowercase();
        let kind = util::st(body, "kind").to_uppercase();
        let req_quality = normalize_requested_quality(&util::st(body, "quality"));
        let mut tracks: Vec<Value> = Vec::new();
        let mut batch = String::new();
        let nonempty_list = |k: &str| matches!(body.get(k), Some(Value::Array(a)) if !a.is_empty());
        if kind == "TRACK" && (body.get("track").map(Value::is_object).unwrap_or(false) || body.get("id").map(|v| !v.is_null()).unwrap_or(false)) {
            match body.get("track") {
                Some(t @ Value::Object(_)) if util::b(t, "id") => tracks.push(t.clone()),
                _ => {
                    if let Some(id) = body.get("id").filter(|v| !v.is_null()) {
                        tracks.push(self.track_for_id(util::py_int(id, 0), Some(body))?);
                    }
                }
            }
        } else if util::b(body, "collection") && (kind == "ALBUM" || kind == "PLAYLIST") {
            let cid = util::s(body, "collection");
            batch = format!("{}:{}:{cid}", if kind == "PLAYLIST" { "pl" } else { "alb" }, util::or(src.clone(), "tidal"));
            tracks.extend(self.collection(&src, &kind, &cid)?);
        }
        let explicit_tracks = nonempty_list("netease") || nonempty_list("qobuz") || nonempty_list("ids");
        if tracks.is_empty() && explicit_tracks {
            for k in ["netease", "qobuz"] {
                tracks.extend(util::as_arr(body.get(k)).iter().cloned());
            }
            for raw in util::as_arr(body.get("ids")) {
                let tid = util::py_int(raw, 0);
                tracks.push(match classify_online_track_id(tid).0 {
                    "netease" => json!({"id": tid, "kind": "netease", "source": "网易云", "title": format!("网易云曲目 {tid}")}),
                    _ => self.track_for_id(tid, None)?,
                });
            }
        } else if tracks.is_empty() && util::b(body, "album") {
            let aid = util::s(body, "album");
            batch = format!("alb:{}:{aid}", util::or(src.clone(), "tidal"));
            tracks.extend(self.collection(&src, "ALBUM", &aid)?);
        } else if tracks.is_empty() && nonempty_list("albums") {
            // Support unlimited artist/multi-album downloads; each entry may be an ID string
            // or `{ id, quality }` so multi-spec albums can carry their chosen edition & quality.
            let mut album_specs: Vec<(String, String)> = Vec::new();
            let mut seen_aids = HashSet::new();
            for a in util::as_arr(body.get("albums")) {
                let (aid, aq) = if let Some(obj) = a.as_object() {
                    let id = obj.get("id").map(util::py_str).unwrap_or_default().trim().to_string();
                    let q = obj.get("quality").map(util::py_str).unwrap_or_default();
                    let q_norm = if q.is_empty() { req_quality.clone() } else { normalize_requested_quality(&q) };
                    (id, q_norm)
                } else {
                    (util::py_str(a).trim().to_string(), req_quality.clone())
                };
                if !aid.is_empty() && seen_aids.insert(aid.clone()) {
                    album_specs.push((aid, aq));
                }
            }
            if album_specs.is_empty() {
                return util::fail(400, "没有找到可下载的专辑");
            }
            // Large batches (> 5 albums) expand asynchronously in the background so HTTP requests
            // never time out and workers begin downloading the first albums immediately.
            if album_specs.len() > 5 {
                let total_albums = album_specs.len();
                let label = util::or(util::st(body, "title"), &format!("{total_albums} 张专辑"));
                {
                    let mut i = self.inner.lock();
                    i.expanding = ExpandProgress {
                        active: true,
                        label: label.clone(),
                        done: 0,
                        total: total_albums,
                        queued: 0,
                        skipped: 0,
                        failed: 0,
                    };
                    i.revision += 1;
                }
                let me = self.clone();
                let src_bg = src.clone();
                let explicit_bg = explicit.clone();
                std::thread::Builder::new()
                    .name("dl-expand-albums".into())
                    .spawn(move || {
                        let pace = Duration::from_millis(if src_bg == "qobuz" { 250 } else { 120 });
                        for (idx, (aid, aq)) in album_specs.into_iter().enumerate() {
                            if idx > 0 {
                                std::thread::sleep(pace);
                            }
                            let bkey = format!("alb:{}:{aid}", util::or(src_bg.clone(), "tidal"));
                            match me.collection(&src_bg, "ALBUM", &aid) {
                                Ok(alb_tracks) if !alb_tracks.is_empty() => {
                                    match me.enqueue_tracks_batch(&alb_tracks, &bkey, &explicit_bg, &aq) {
                                        Ok((q, sk)) => {
                                            let mut i = me.inner.lock();
                                            i.expanding.done += 1;
                                            i.expanding.queued += q;
                                            i.expanding.skipped += sk;
                                            i.revision += 1;
                                        }
                                        Err(_) => {
                                            let mut i = me.inner.lock();
                                            i.expanding.done += 1;
                                            i.expanding.failed += 1;
                                            i.revision += 1;
                                        }
                                    }
                                }
                                _ => {
                                    let mut i = me.inner.lock();
                                    i.expanding.done += 1;
                                    i.expanding.failed += 1;
                                    i.revision += 1;
                                }
                            }
                        }
                        let mut i = me.inner.lock();
                        i.expanding.active = false;
                        i.revision += 1;
                    })
                    .ok();
                let mut res = self.list_jobs(300);
                res["queued"] = json!(0);
                res["skipped"] = json!(0);
                res["expanding"] = json!(true);
                res["queuedAlbums"] = json!(total_albums);
                return Ok(res);
            }
            let (mut total_q, mut total_sk) = (0usize, 0usize);
            for (aid, aq) in &album_specs {
                let alb_tracks = self.collection(&src, "ALBUM", aid)?;
                let bkey = format!("alb:{}:{aid}", util::or(src.clone(), "tidal"));
                let (q, sk) = self.enqueue_tracks_batch(&alb_tracks, &bkey, &explicit, aq)?;
                total_q += q;
                total_sk += sk;
            }
            let mut res = self.list_jobs(300);
            res["queued"] = json!(total_q);
            res["skipped"] = json!(total_sk);
            return Ok(res);
        } else if tracks.is_empty() && util::b(body, "playlist") {
            let pid = util::s(body, "playlist");
            batch = format!("pl:{}:{pid}", util::or(src.clone(), "tidal"));
            tracks.extend(self.collection(&src, "PLAYLIST", &pid)?);
        }
        if tracks.is_empty() {
            return util::fail(400, "没有找到可下载的曲目");
        }
        let (queued, skipped) = self.enqueue_tracks_batch(&tracks, &batch, &explicit, &req_quality)?;
        let mut res = self.list_jobs(300);
        res["queued"] = json!(queued);
        res["skipped"] = json!(skipped);
        Ok(res)
    }

    pub fn list_jobs(&self, limit: i64) -> Value {
        self.list_jobs_in(limit, "")
    }

    /// Which tab of the phone's download page a job belongs to: active (paused included),
    /// complete, or failed (failed and cancelled).
    fn job_group(j: &Map<String, Value>) -> &'static str {
        match jstate(j).as_str() {
            "" | "queued" | "preparing" | "transferring" | "waiting" => "active",
            "complete" => "complete",
            "cancelled" if ["已暂停", "纯本地模式已暂停", "纯本地模式，已暂停"].contains(&util::py_str(jget(j, "error")).as_str()) => "active",
            "cancelled" | "failed" => "failed",
            _ => "complete",
        }
    }

    /// The list, only the jobs of one tab when `group` is active/complete/failed. The reply
    /// counts every tab over all jobs ("groupCounts"), so a capped list still shows true totals.
    pub fn list_jobs_in(&self, limit: i64, group: &str) -> Value {
        let settings = self.get_settings();
        let i = self.inner.lock();
        let (mut n_active, mut n_trans, mut n_failed, mut n_complete) = (0, 0, 0, 0);
        let (mut download_bps, mut write_bps) = (0i64, 0i64);
        let mut scored: Vec<(i64, i64, i64, &Map<String, Value>)> = Vec::new();
        let (mut g_active, mut g_complete, mut g_failed) = (0usize, 0usize, 0usize);
        for (fifo, id) in i.order.iter().enumerate() {
            let Some(j) = i.jobs.get(id) else { continue };
            let g = Self::job_group(j);
            match g {
                "active" => g_active += 1,
                "complete" => g_complete += 1,
                _ => g_failed += 1,
            }
            let st = { let s = jstate(j); if s.is_empty() { "queued".to_string() } else { s } };
            let pri = util::py_int(jget(j, "priority"), 0);
            let fifo = fifo as i64;
            let (rank, tie) = match st.as_str() {
                "transferring" => {
                    n_active += 1;
                    n_trans += 1;
                    let (down, write) = transfer_rates(j);
                    download_bps += down;
                    write_bps += write;
                    (0, fifo)
                }
                "preparing" => {
                    n_active += 1;
                    n_trans += 1;
                    (1, fifo)
                }
                "queued" | "waiting" => {
                    n_active += 1;
                    (2, fifo)
                }
                "failed" | "cancelled" => {
                    n_failed += 1;
                    (3, -fifo)
                }
                _ => {
                    n_complete += 1;
                    let c = util::py_int(jget(j, "completedAt"), 0);
                    (4, -(if c != 0 { c } else { fifo }))
                }
            };
            if group.is_empty() || group == g {
                scored.push((rank, -pri, tie, j));
            }
        }
        scored.sort_by_key(|x| (x.0, x.1, x.2));
        let cap = limit.clamp(1, 5000) as usize;
        let wait = if i.active_qobuz == 0 { util::py_round(i.qobuz_next_at - mono()).max(0) } else { 0 };
        let mut shown_cd = false;
        let mut items = Vec::new();
        for (idx, (_, _, _, j)) in scored.iter().take(cap).enumerate() {
            let tm = jget(j, "trackMeta");
            let mut p: Map<String, Value> = j.iter().filter(|(k, _)| *k != "trackMeta" && *k != "history").map(|(k, v)| (k.clone(), v.clone())).collect();
            let tn = util::i(tm, "trackNumber", 0);
            if jstate(j)=="failed" {
                p.insert("diagnosis".into(),json!(inventory::diagnosis(jget(j,"error").as_str().unwrap_or_default())));
                p.insert("nativeId".into(),json!(classify_online_track_id(jtrack(j)).1));
            }
            p.insert("order".into(), json!(if tn != 0 { tn } else { idx as i64 + 1 }));
            p.insert("finished".into(), json!(util::py_int(jget(j, "completedAt"), 0)));
            p.insert("version".into(), json!(util::s(tm, "version")));
            p.insert("canLower".into(), json!(false));
            let st = jstate(j);
            let (down, write) = transfer_rates(j);
            p.insert("speedBps".into(), json!(down + write));
            if matches!(jget(j, "stage").as_str(), Some("sidecars" | "database" | "indexing")) {
                // Older clients render a percentage for any positive total.
                // The real file size remains available via info and on completion.
                p.insert("total".into(), json!(0));
            }
            let pv = Value::Object(p.clone());
            if util::b(&pv, "targetLabel") && st == "complete" {
                p.insert("resolution".into(), json!(format!("{} → {}", util::or(util::s(&pv, "resolution"), "FLAC"), util::s(&pv, "targetLabel"))));
            } else if i.paused && st == "queued" && !util::b(&pv, "resolution") {
                p.insert("resolution".into(), json!("⏸ 队列已暂停"));
            } else if !shown_cd && !i.paused && wait > 0 && st == "queued" && classify_online_track_id(jtrack(j)).0 == "qobuz" && !i.paused_auth.contains("qobuz") {
                shown_cd = true;
                let reason = util::or(i.qobuz_reason.clone(), "防封护航随机间隔");
                let text = if wait >= 60 { format!("🛡️ {reason} · {}分{:02}秒后自动拉取", wait / 60, wait % 60) } else { format!("🛡️ {reason} · {wait}秒后自动拉取") };
                p.insert("resolution".into(), json!(text));
            }
            items.push(Value::Object(p));
        }
        let qobuz_paused = i.paused_auth.contains("qobuz");
        let expanding = if i.expanding.active {
            json!({
                "active": true, "label": i.expanding.label, "done": i.expanding.done, "total": i.expanding.total,
                "queued": i.expanding.queued, "skipped": i.expanding.skipped, "failed": i.expanding.failed,
            })
        } else {
            Value::Null
        };
        json!({
            "jobs": items, "total": g_active + g_complete + g_failed, "matched": scored.len(), "group": group,
            "groupCounts": {"all": g_active + g_complete + g_failed, "active": g_active, "complete": g_complete, "failed": g_failed},
            "counts": {"all": g_active + g_complete + g_failed, "active": n_active, "failed": n_failed, "complete": n_complete},
            "perTrack": true, "transferring": n_trans, "speedBps": download_bps, "paused": i.paused,
            "downloadBps": download_bps, "writeBps": write_bps,
            "qobuzCooldownSec": if i.paused || qobuz_paused { 0 } else { wait },
            "qobuzCooldownReason": if i.paused || wait <= 0 { String::new() } else { util::or(i.qobuz_reason.clone(), "防封护航随机间隔") },
            "parallel": i.parallel, "maxParallel": 4, "revision": i.revision, "settings": settings,
            "expanding": expanding,
        })
    }

    fn extract_ids(body: &Value) -> Vec<String> {
        match body.get("ids") {
            Some(Value::Array(a)) if !a.is_empty() => a.iter().filter(|x| !x.is_null()).map(util::py_str).filter(|s| !s.is_empty()).collect(),
            _ => match body.get("id") {
                Some(v) if !v.is_null() && !util::py_str(v).is_empty() => vec![util::py_str(v)],
                _ => vec![],
            },
        }
    }

    pub fn handle_action(&self, body: &Value) -> ApiResult<Value> {
        let action = util::or(util::s(body, "action"), "list");
        let limit = util::i(body, "limit", 300);
        let group = match util::s(body, "group").as_str() {
            g @ ("active" | "complete" | "failed") => g.to_string(),
            _ => String::new(),
        };
        match action.as_str() {
            "list" => Ok(self.list_jobs_in(limit, &group)),
            "marks" => {
                let i = self.inner.lock();
                let mut tracks = Map::new();
                for j in i.jobs.values() {
                    if jstate(j) == "complete" {
                        let tid = util::py_str(jget(j, "track"));
                        if !tid.is_empty() {
                            let jv = Value::Object(j.clone());
                            let res = util::or(util::or(util::s(&jv, "resolution"), &util::s(&jv, "quality")), "无损");
                            tracks.insert(tid, json!(format!("已下载 · {}", res.split('→').next().unwrap_or("").trim())));
                        }
                    }
                }
                Ok(json!({"marks": {"tracks": tracks, "albums": {}, "namedAlbums": {}, "namedHashes": ""}}))
            }
            "settings" => Ok(match body.get("save").filter(|v| util::truthy(v)) {
                Some(s) => json!({"settings": self.save_settings(s)}),
                None => json!({"settings": self.get_settings()}),
            }),
            "preview" => {
                let st = self.get_settings();
                let explicit = util::st(body, "targetSourceId");
                let src = util::st(body, "source").to_lowercase();
                let kind = util::st(body, "kind").to_uppercase();
                let album = if util::b(body, "album") { util::st(body, "album") }
                    else if kind == "ALBUM" { util::st(body, "collection") } else { String::new() };
                // Use the same collection and routing functions as enqueue. If metadata
                // cannot be loaded, describe the policy rather than inventing a result.
                let tracks = if !explicit.is_empty() { None }
                    else if !album.is_empty() { self.preview_album_tracks(&src, &album) }
                    else { body.get("track").filter(|t| t.is_object()).map(|t| vec![t.clone()]) };
                let destination = preview_destinations(&st, &explicit, tracks.as_deref());
                let req_q = normalize_requested_quality(&util::st(body, "quality"));
                let q_desc = match req_q.as_str() {
                    "HI_RES_LOSSLESS" => "Max（Hi-Res 无损 FLAC）",
                    "QOBUZ_7" => "Hi-Res 24-bit/96kHz FLAC",
                    "LOSSLESS" => "High（CD 16-bit 无损 FLAC）",
                    "HIGH" => "Low（高品 AAC / 320k）",
                    "LOW" => "Low（标准音质）",
                    "DOLBY_ATMOS" => "Dolby Atmos",
                    "SONY_360RA" => "360 Reality Audio",
                    _ => "最高可用无损音质（Hi-Res / FLAC）",
                };
                let album_cnt = util::as_arr(body.get("albums")).len();
                let batch_note = if album_cnt > 5 {
                    format!("\n（共 {album_cnt} 张专辑，将在后台分批展开曲目并立即开始下载，不限制数量）")
                } else {
                    String::new()
                };
                Ok(json!({"preview": {"queue": album_cnt.max(1), "unavailable": [], "summary": format!("将以{q_desc}下载，自动内嵌 1000×1000 封面与歌词。\n{destination}{batch_note}")}}))
            }
            "parallel" => {
                self.save_settings(&json!({"parallel": util::py_int(body.get("count").unwrap_or(&json!(2)), 2).clamp(1, 4)}));
                Ok(self.list_jobs_in(limit, &group))
            }
            "pause" | "pause-all" => {
                let ids = if action == "pause" { Self::extract_ids(body) } else { vec![] };
                if !ids.is_empty() {
                    let mut skipped = 0;
                    let pending = {
                        let mut i = self.inner.lock();
                        for id in &ids {
                            let ok = i.jobs.get(id).map(|j| ["queued", "preparing", "transferring", "waiting"].contains(&jstate(j).as_str())).unwrap_or(false);
                            if ok && !i.committing.contains(id) {
                                i.cancel.insert(id.clone());
                                let j = i.jobs.get_mut(id).unwrap();
                                if jstate(j)!="queued" { history::note(j,"已暂停",None); }
                                j.insert("state".into(), json!("cancelled"));
                                j.insert("stage".into(), json!(""));
                                j.insert("speedBps".into(), json!(0));
                                j.insert("error".into(), json!("已暂停"));
                            } else {
                                skipped += 1;
                            }
                        }
                        i.take_persist_snapshot()
                    };
                    self.flush_persist(pending);
                    self.wake.notify_all();
                    let mut r = self.list_jobs_in(limit, &group);
                    r["skipped"] = json!(skipped);
                    return Ok(r);
                }
                self.save_settings(&json!({"paused": true, "stopRunning": util::b_or(body, "stopRunning", true)}));
                Ok(self.list_jobs_in(limit, &group))
            }
            "resume" | "resume-all" => {
                let pending = {
                    let mut i = self.inner.lock();
                    let ids: Vec<String> = i.jobs.keys().cloned().collect();
                    let mut resumed = false;
                    for id in ids {
                        let ok = { let j = &i.jobs[&id]; jstate(j) == "cancelled" && ["已暂停", "纯本地模式已暂停"].contains(&util::py_str(jget(j, "error")).as_str()) };
                        if ok {
                            i.cancel.remove(&id);
                            if i.queue_pending(&id) {
                                resumed = true;
                                continue;
                            }
                            let mut j = i.jobs.remove(&id).unwrap();
                            reset_job(&mut j);
                            self.retarget(&mut j);
                            i.jobs.insert(id, j);
                            resumed = true;
                        }
                    }
                    if resumed { i.take_persist_snapshot() } else { None }
                };
                self.flush_persist(pending);
                self.save_settings(&json!({"paused": false}));
                Ok(self.list_jobs_in(limit, &group))
            }
            "info" => {
                let ids = Self::extract_ids(body);
                let i = self.inner.lock();
                let Some(j) = ids.first().and_then(|id| i.jobs.get(id)) else { return Ok(json!({"info": {"error": "任务不存在"}})) };
                let jv = Value::Object(j.clone());
                let tm = jget(j, "trackMeta");
                let saved = util::s(&jv, "savedPath");
                let st = jstate(j);
                let base = saved.rsplit('/').next().unwrap_or("").to_string();
                let name = if base.is_empty() { format!("{}.flac", util::s(&jv, "title")) } else { base };
                let path = if !saved.is_empty() { saved.clone() } else if st == "preparing" || st == "transferring" { "正在下载写入中".to_string() } else { "排队等待写入".to_string() };
                let size = { let t = util::i(&jv, "total", 0); if t != 0 { t } else { util::i(&jv, "bytes", 0) } };
                Ok(json!({"info": {
                    "history": jv["history"], "historySerial":jv["historySerial"],
                    "diagnosis": if st=="failed" {inventory::diagnosis(&util::s(&jv,"error"))} else {""},
                    "nativeId": classify_online_track_id(jtrack(j)).1,
                    "id": jv["id"], "track": jv["track"], "name": name, "path": path,
                    "folder": util::s(&jv, "targetLabel"), "mime": "audio/flac",
                    "sampleRate": util::i(tm, "sampleRate", 0), "bitDepth": util::i(tm, "bitDepth", 0), "duration": util::i(tm, "duration", 0),
                    "size": size,
                    "resolution": util::or(util::s(&jv, "resolution"), &util::s(&jv, "quality")), "verifiedLossless": true,
                    "album": util::s(&jv, "album"), "albumArtist": util::or(util::s(tm, "albumArtist"), &util::s(&jv, "artist")),
                    "number": util::i(tm, "trackNumber", 0), "disc": util::i(tm, "discNumber", 1), "date": util::s(tm, "year"),
                    "source": util::s(&jv, "source"), "error": util::s(&jv, "error"), "attempts": util::i(&jv, "attempts", 1),
                }}))
            }
            "prioritize" => {
                let ids: HashSet<String> = Self::extract_ids(body).into_iter().collect();
                let batch = util::s(body, "batch");
                let (moved, pending) = {
                    let mut i = self.inner.lock();
                    let max_p = i.jobs.values().map(|j| util::py_int(jget(j, "priority"), 0)).max().unwrap_or(0) + 1;
                    let mut m = 0;
                    for (id, j) in i.jobs.iter_mut() {
                        if jstate(j) == "queued" && (ids.contains(id) || (!batch.is_empty() && util::py_str(jget(j, "batch")) == batch)) {
                            j.insert("priority".into(), json!(max_p));
                            m += 1;
                        }
                    }
                    (m, i.take_persist_snapshot())
                };
                self.flush_persist(pending);
                let mut r = self.list_jobs_in(limit, &group);
                r["prioritized"] = json!(moved);
                Ok(r)
            }
            "cancel" | "retry" | "remove" | "lower" => {
                let ids = Self::extract_ids(body);
                let mut skipped = 0;
                let pending = {
                    let mut i = self.inner.lock();
                    for id in ids {
                        let Some(st) = i.jobs.get(&id).map(jstate) else { continue };
                        match action.as_str() {
                            "cancel" => {
                                if ["queued", "preparing", "transferring"].contains(&st.as_str()) && !i.committing.contains(&id) {
                                    i.pending.remove(&id);
                                    i.cancel.insert(id.clone());
                                    let j = i.jobs.get_mut(&id).unwrap();
                                    if st!="queued" { history::note(j,"用户已取消",None); }
                                    j.insert("state".into(), json!("cancelled"));
                                    j.insert("stage".into(), json!(""));
                                    j.insert("speedBps".into(), json!(0));
                                    j.insert("error".into(), json!("用户已取消"));
                                } else {
                                    skipped += 1;
                                }
                            }
                            "retry" | "lower" => {
                                if st == "failed" || st == "cancelled" {
                                    let plat = classify_online_track_id(jtrack(&i.jobs[&id])).0.to_string();
                                    i.paused_auth.remove(&plat);
                                    i.cancel.remove(&id);
                                    if i.queue_pending(&id) {
                                        continue;
                                    }
                                    let mut j = i.jobs.remove(&id).unwrap();
                                    self.retarget(&mut j);
                                    reset_job(&mut j);
                                    i.jobs.insert(id, j);
                                } else {
                                    skipped += 1;
                                }
                            }
                            _ => {
                                if st == "transferring" || st == "preparing" {
                                    skipped += 1;
                                } else {
                                    i.pending.remove(&id);
                                    i.jobs.remove(&id);
                                    i.order.retain(|x| *x != id);
                                }
                            }
                        }
                    }
                    i.take_persist_snapshot()
                };
                self.flush_persist(pending);
                self.wake.notify_all();
                let mut r = self.list_jobs_in(limit, &group);
                r["skipped"] = json!(skipped);
                Ok(r)
            }
            "clear" => {
                let pending = {
                    let mut i = self.inner.lock();
                    let drop: Vec<String> = i.jobs.iter().filter(|(_, j)| ["complete", "failed", "cancelled"].contains(&jstate(j).as_str())).map(|(k, _)| k.clone()).collect();
                    for id in drop {
                        i.pending.remove(&id);
                        i.jobs.remove(&id);
                        i.order.retain(|x| *x != id);
                    }
                    i.take_persist_snapshot()
                };
                self.flush_persist(pending);
                Ok(self.list_jobs_in(limit, &group))
            }
            "album-check" => self.audit(&util::s(body,"batch"), util::b(body,"all")),
            "album-repair" => {
                let batch = util::s(body, "batch");
                let mut repaired = 0;
                let pending = if !batch.is_empty() {
                    let mut i = self.inner.lock();
                    let ids: Vec<String> = i.jobs.keys().cloned().collect();
                    for id in ids {
                        let ok = { let j = &i.jobs[&id]; util::py_str(jget(j, "batch")) == batch && ["failed", "cancelled"].contains(&jstate(j).as_str()) };
                        if ok {
                            i.cancel.remove(&id);
                            if !i.queue_pending(&id) {
                                reset_job(i.jobs.get_mut(&id).unwrap());
                            }
                            repaired += 1;
                        }
                    }
                    if repaired > 0 { i.take_persist_snapshot() } else { None }
                } else {
                    None
                };
                self.flush_persist(pending);
                self.wake.notify_all();
                let mut r = self.list_jobs_in(limit, &group);
                r["repaired"] = json!(repaired);
                Ok(r)
            }
            _ => Ok(self.list_jobs_in(limit, &group)),
        }
    }

    /// Clear the auth pause for a platform and re-queue jobs that failed on authentication.
    pub fn on_platform_reauthenticated(&self, platform: &str) -> i64 {
        let plat = platform.trim().to_lowercase();
        let mut resumed = 0;
        let pending = {
            let mut i = self.inner.lock();
            i.paused_auth.remove(&plat);
            let ids: Vec<String> = i.jobs.keys().cloned().collect();
            for id in ids {
                let ok = {
                    let j = &i.jobs[&id];
                    let e = util::py_str(jget(j, "error")).to_lowercase();
                    jstate(j) == "failed"
                        && classify_online_track_id(jtrack(j)).0 == plat
                        && ["401", "authentication", "令牌已过期", "请先在", "签名密钥失效", "user_blocked", "风控封禁"].iter().any(|k| e.contains(k))
                };
                if ok && !i.pending.contains_key(&id) {
                    let mut j = i.jobs.remove(&id).unwrap();
                    self.retarget(&mut j);
                    reset_job(&mut j);
                    i.jobs.insert(id, j);
                    resumed += 1;
                }
            }
            if resumed > 0 { i.take_persist_snapshot() } else { None }
        };
        self.flush_persist(pending);
        self.wake.notify_all();
        resumed
    }

    // ------------------------------------------------------------------ worker pool

    fn schedule_qobuz_cooldown(&self, i: &mut Inner, extra: f64, reason: &str) {
        let now = mono();
        while i.qobuz_recent.front().map(|t| *t <= now - 3600.0).unwrap_or(false) {
            i.qobuz_recent.pop_front();
        }
        let prof = profile(&i.qobuz_mode);
        let n = self.hub.active_qobuz_count().max(1);
        let mut rng = rand::thread_rng();
        if extra > 0.0 {
            i.qobuz_next_at = i.qobuz_next_at.max(now + extra);
            i.qobuz_reason = util::or(reason.to_string(), "Qobuz 限流退避");
            return;
        }
        let cap = prof.hourly_cap * n;
        if cap > 0 && i.qobuz_recent.len() >= cap {
            let oldest = *i.qobuz_recent.front().unwrap();
            let wait = ((oldest + 3605.0) - now + rng.gen_range(5.0..25.0)).max(30.0);
            i.qobuz_next_at = i.qobuz_next_at.max(now + wait);
            i.qobuz_reason = format!("号池小时安全配额保护({cap}首/h)");
            return;
        }
        let burst = prof.burst_every * n;
        if burst > 0 && i.qobuz_streak > 0 && i.qobuz_streak % burst == 0 {
            let rest = (rng.gen_range(prof.burst_rest.0..prof.burst_rest.1) / (1.0 + 0.35 * (n as f64 - 1.0))).max(12.0);
            i.qobuz_next_at = i.qobuz_next_at.max(now + rest);
            i.qobuz_reason = format!("满{burst}首切碟保号小憩");
            return;
        }
        let (lo, hi) = ((prof.gap.0 / n as f64).max(1.8), (prof.gap.1 / n as f64).max(3.5));
        let gap = if hi > lo { rng.gen_range(lo..hi) } else { lo };
        i.qobuz_next_at = i.qobuz_next_at.max(now + gap);
        i.qobuz_reason = if n > 1 { format!("{n}号轮询防封间隔") } else { "防封护航随机间隔".into() };
    }

    fn next_queued(&self, i: &mut Inner) -> Option<(String, Map<String, Value>)> {
        if i.paused || i.active_workers >= worker_limit(i.parallel, self.store.prefer_playback()) || i.ready_count() >= INGEST_LIMIT * 2 {
            return None;
        }
        let now = mono();
        while i.qobuz_recent.front().map(|t| *t <= now - 3600.0).unwrap_or(false) {
            i.qobuz_recent.pop_front();
        }
        let prof = profile(&i.qobuz_mode);
        let n = self.hub.active_qobuz_count().max(1);
        let cap = prof.hourly_cap * n;
        if cap > 0 && i.qobuz_recent.len() >= cap {
            let wait = (i.qobuz_recent[0] + 3605.0) - now;
            if wait > 0.0 {
                i.qobuz_next_at = i.qobuz_next_at.max(now + wait);
                i.qobuz_reason = format!("号池小时安全配额保护({cap}首/h)");
            }
        }
        let max_q = i.parallel.min(n);
        let mut best: Option<(String, i64)> = None;
        for id in &i.order {
            let Some(j) = i.jobs.get(id) else { continue };
            if jstate(j) != "queued" || i.pending.contains_key(id) {
                continue;
            }
            let plat = classify_online_track_id(jtrack(j)).0;
            if i.paused_auth.contains(plat) {
                continue;
            }
            if plat == "qobuz" && (i.active_qobuz >= max_q || now < i.qobuz_next_at) {
                continue;
            }
            let pri = util::py_int(jget(j, "priority"), 0);
            if best.as_ref().map(|b| pri > b.1).unwrap_or(true) {
                best = Some((id.clone(), pri));
            }
        }
        let (id, _) = best?;
        let j = i.jobs.get_mut(&id).unwrap();
        let plat = classify_online_track_id(jtrack(j)).0;
        j.insert("state".into(), json!("preparing"));
        j.remove("failureStage");
        j.insert("stage".into(), json!("resolving"));
        j.insert("bytes".into(), json!(0));
        j.insert("total".into(), json!(0));
        j.insert("speedBps".into(), json!(0));
        let attempts = util::py_int(jget(j, "attempts"), 0) + 1;
        j.insert("attempts".into(), json!(attempts));
        j.insert("error".into(), json!(""));
        history::start(j);
        let snap = j.clone();
        i.active_workers += 1;
        if plat == "qobuz" {
            i.active_qobuz += 1;
        }
        i.revision += 1;
        Some((id, snap))
    }

    fn ingest_loop(self: Arc<Self>) {
        loop {
            let (ids, items) = {
                let mut i = self.inner.lock();
                let ids = match i.ingest_batch() {
                    Ok(ids) => ids,
                    Err(Duration::MAX) => {
                        self.wake.wait(&mut i);
                        continue;
                    }
                    Err(delay) => {
                        self.wake.wait_for(&mut i, delay);
                        continue;
                    }
                };
                for id in &ids {
                    if let Some(j) = i.jobs.get_mut(id) { history::note(j,"开始入库",None); }
                }
                let items: Vec<_> = ids.iter().map(|id| i.pending[id].item.clone()).collect();
                (ids, items)
            };
            // No queue lock across either SQLite writes or mirror publication.
            let results = self.store.ingest_download_batch(&items, || {
                let mut i = self.inner.lock();
                for id in &ids {
                    if let Some(j) = i.jobs.get_mut(id) {
                        j.insert("stage".into(), json!("indexing"));
                    }
                }
                i.revision += 1;
            });
            let pending = {
                let mut i = self.inner.lock();
                let mut results = results.into_iter();
                for id in ids {
                    i.finish_ingest(&id, results.next().unwrap_or_else(|| util::fail(500, "缺少曲库入库结果")));
                }
                i.take_persist_snapshot()
            };
            self.flush_persist(pending);
            self.wake.notify_all();
        }
    }

    fn worker_loop(self: Arc<Self>) {
        loop {
            let ((id, job), checkpoint) = {
                let mut i = self.inner.lock();
                match self.next_queued(&mut i) {
                    Some(x) => {
                        i.cancel.remove(&x.0);
                        i.pause_requeue.remove(&x.0);
                        (x, i.take_persist_snapshot())
                    }
                    None => {
                        let now = mono();
                        let wait = if i.qobuz_next_at > now { (i.qobuz_next_at - now).clamp(0.4, 3.0) } else { 5.0 };
                        self.wake.wait_for(&mut i, Duration::from_secs_f64(wait));
                        continue;
                    }
                }
            };
            self.flush_persist(checkpoint);
            let plat = classify_online_track_id(jtrack(&job)).0;
            let res = self.execute_job(&id, &job);
            let pending = {
                let mut i = self.inner.lock();
                let mut pending = None;
                match res {
                    Ok(()) => {
                        if plat == "qobuz" {
                            i.qobuz_streak += 1;
                            i.qobuz_recent.push_back(mono());
                            self.schedule_qobuz_cooldown(&mut i, 0.0, "");
                            i.revision += 1;
                        }
                    }
                    Err(e) => {
                        let msg = err_msg(&e);
                        let paused = i.pause_requeue.contains(&id);
                        if let Some(j)=i.jobs.get_mut(&id) {
                            if jstate(j)!="cancelled" {
                                if paused {
                                    history::note(j, "已暂停", None);
                                } else {
                                    history::note(j, &format!("失败 · {}",history::reason(&msg)), None);
                                }
                            }
                        }
                        if i.pause_requeue.remove(&id) {
                            i.cancel.remove(&id);
                            if i.jobs.get(&id).map(|j| jstate(j) != "cancelled").unwrap_or(false) {
                                let mut j = i.jobs.remove(&id).unwrap();
                                reset_job(&mut j);
                                let a = util::py_int(jget(&j, "attempts"), 1);
                                j.insert("attempts".into(), json!((a - 1).max(0)));
                                self.retarget(&mut j);
                                i.jobs.insert(id.clone(), j);
                            }
                            pending = i.take_persist_snapshot();
                        } else {
                            let low = msg.to_lowercase();
                            let rate = low.contains("http 429") || low.contains("频率受限") || low.contains("http 503");
                            let auth = ["http 401", "authentication is required", "令牌已过期", "user_blocked", "account is blocked", "风控封禁"].iter().any(|k| low.contains(k));
                            let attempts = i.jobs.get(&id).map(|j| util::py_int(jget(j, "attempts"), 1)).unwrap_or(1);
                            let live = i.jobs.get(&id).map(|j| jstate(j) != "cancelled").unwrap_or(false);
                            if rate && plat == "qobuz" && attempts <= 4 {
                                let backoff = rand::thread_rng().gen_range(75.0..120.0);
                                self.schedule_qobuz_cooldown(&mut i, backoff, "Qobuz 429 限流退避");
                                if live {
                                    history::note(i.jobs.get_mut(&id).unwrap(),"限流或服务繁忙，自动重新排队",None);
                                    reset_job(i.jobs.get_mut(&id).unwrap());
                                }
                            } else {
                                if auth {
                                    i.paused_auth.insert(plat.to_string());
                                }
                                if live {
                                    let j = i.jobs.get_mut(&id).unwrap();
                                    let failure_stage = jget(j, "stage").clone();
                                    j.insert("failureStage".into(), failure_stage);
                                    j.insert("state".into(), json!("failed"));
                                    j.insert("stage".into(), json!(""));
                                    j.insert("speedBps".into(), json!(0));
                                    j.insert("error".into(), json!(msg));
                                    let failure = if low.contains("vip") || low.contains("订阅") || low.contains("试听") || low.contains("登录") || auth {
                                        "member"
                                    } else if low.contains("版权") {
                                        "unavailable"
                                    } else {
                                        "other"
                                    };
                                    j.insert("failure".into(), json!(failure));
                                }
                            }
                            pending = i.take_persist_snapshot();
                        }
                    }
                }
                i.active_workers = i.active_workers.saturating_sub(1);
                if plat == "qobuz" {
                    i.active_qobuz = i.active_qobuz.saturating_sub(1);
                }
                pending
            };
            self.flush_persist(pending);
            self.wake.notify_all();
        }
    }

    fn cancelled(&self, id: &str) -> bool {
        self.inner.lock().cancel.contains(id)
    }

    fn set_job(&self, id: &str, kv: &[(&str, Value)]) {
        let mut i = self.inner.lock();
        if i.cancel.contains(id) {
            return;
        }
        if let Some(j) = i.jobs.get_mut(id) {
            for (k, v) in kv {
                j.insert(k.to_string(), v.clone());
            }
            if kv.iter().any(|(k,_)| *k=="stage"){history::note(j,"进入阶段",None);}
        }
    }

    fn fetch_cover(&self, track: &Value) -> Option<Vec<u8>> {
        let raw = util::st(track, "cover");
        if raw.is_empty() {
            return None;
        }
        if let Some(c) = self.inner.lock().cover_cache.get(&raw) {
            return Some(c.clone());
        }
        let (url, client) = if TIDAL_UUID.is_match(&raw) {
            (format!("https://resources.tidal.com/images/{}/1280x1280.jpg", raw.replace('-', "/")), self.hub.tidal_client())
        } else if raw.contains("tidal.com") {
            (raw.clone(), self.hub.tidal_client())
        } else if raw.contains("qobuz") {
            (raw.replace("_600.", "_max."), self.hub.qobuz_client())
        } else {
            (raw.clone(), self.hub.netease_client())
        };
        let get = |u: &str| client.get(u).timeout(Duration::from_secs(35)).send().ok().filter(|r| r.status().as_u16() == 200).and_then(|r| r.bytes().ok());
        let body = get(&url).or_else(|| if url.contains("_max.") { get(&raw) } else { None })?;
        let formatted = format_cover_1000_jpeg(&body)?;
        let mut i = self.inner.lock();
        if i.cover_cache.len() > 48 {
            i.cover_cache.clear();
        }
        i.cover_cache.insert(raw, formatted.clone());
        Some(formatted)
    }

    fn fetch_lrc(&self, tid: i64, plat: &str, track: &Value) -> String {
        let l = match plat {
            "tidal" => util::st(&self.hub.tidal_lyrics(tid), "lyrics"),
            "netease" => util::st(&self.hub.netease_lyrics(tid), "lyrics"),
            _ => String::new(),
        };
        if !l.is_empty() {
            return l;
        }
        let q = format!("{} {}", util::s(track, "title"), util::s(track, "artist")).trim().to_string();
        if q.is_empty() {
            return String::new();
        }
        let lrc_client = self.hub.lyrics_client();
        lrclib_search(&lrc_client, &q, 8)
            .into_iter()
            .take(3)
            .find_map(|it| { let s = util::st(&it, "syncedLyrics"); (!s.is_empty()).then_some(s) })
            .unwrap_or_default()
    }

    #[allow(clippy::too_many_arguments)]
    fn download_resumable(&self, client: &Client, url: &str, dest: &Path, plat: &str, id: &str, progress: &mut dyn FnMut(i64, i64), re_resolve: &dyn Fn() -> ApiResult<String>, chunked: bool) -> anyhow::Result<i64> {
        const CHUNK: i64 = 8 * 1024 * 1024;
        let mut wf = std::fs::OpenOptions::new().create(true).write(true).truncate(true).open(dest)?;
        let mut cur = url.to_string();
        let (mut total, mut downloaded, mut use_range, mut force_close) = (0i64, 0i64, chunked, false);
        let (mut errs, mut retries, mut re_resolved) = (0, 0, 0);
        loop {
            if self.cancelled(id) {
                anyhow::bail!("已取消");
            }
            let step = (|| -> anyhow::Result<bool> {
                let mut rb = client.get(&cur).header("Accept-Encoding", "identity").timeout(Duration::from_secs(75));
                if plat == "qobuz" {
                    rb = rb.header("Referer", "https://play.qobuz.com/");
                }
                if force_close {
                    rb = rb.header("Connection", "close");
                }
                if use_range {
                    let end = if total > 0 { (total - 1).min(downloaded + CHUNK - 1) } else { downloaded + CHUNK - 1 };
                    rb = rb.header("Range", format!("bytes={downloaded}-{end}"));
                } else if downloaded > 0 {
                    rb = rb.header("Range", format!("bytes={downloaded}-"));
                }
                let mut r = rb.send().map_err(|e| e.without_url())?;
                let status = r.status().as_u16();
                self.trace_event(id,&format!("HTTP {status}"),Some(downloaded));
                if [401, 403, 410].contains(&status) && re_resolved < 2 {
                    re_resolved += 1;
                    cur = re_resolve().map_err(|e| anyhow::anyhow!(e.message))?;
                    force_close = true;
                    std::thread::sleep(Duration::from_millis(800));
                    return Ok(false);
                }
                if status == 416 {
                    if total > 0 && downloaded >= total {
                        return Ok(true);
                    }
                    downloaded = 0;
                    total = 0;
                    wf.set_len(0)?;
                    use_range = false;
                    force_close = true;
                    return Ok(false);
                }
                if status >= 400 {
                    anyhow::bail!("{status} Client Error: HTTP {status}");
                }
                if status == 206 {
                    let cr = r.headers().get("Content-Range").and_then(|v| v.to_str().ok()).unwrap_or("").trim().to_string();
                    if let Some(c) = CONTENT_RANGE.captures(&cr) {
                        let cs: i64 = c[1].parse().unwrap_or(0);
                        if let Ok(t) = c[3].parse::<i64>() {
                            if t > 0 {
                                total = t;
                                self.set_job(id, &[("total", json!(total))]);
                            }
                        }
                        if cs != downloaded {
                            downloaded = cs;
                            wf.set_len(downloaded as u64)?;
                        }
                    }
                } else {
                    if downloaded > 0 {
                        downloaded = 0;
                        wf.set_len(0)?;
                    }
                    let cl = r.headers().get("Content-Length").and_then(|v| v.to_str().ok()).and_then(|v| v.parse::<i64>().ok()).unwrap_or(0);
                    if cl > 0 {
                        total = cl;
                        self.set_job(id, &[("total", json!(total))]);
                    }
                }
                wf.seek(SeekFrom::Start(downloaded as u64))?;
                let mut chunk_bytes = 0;
                let mut buf = vec![0u8; 131_072];
                loop {
                    if self.cancelled(id) {
                        anyhow::bail!("已取消");
                    }
                    let n = r.read(&mut buf)?;
                    if n == 0 {
                        break;
                    }
                    wf.write_all(&buf[..n])?;
                    chunk_bytes += n as i64;
                    downloaded += n as i64;
                    progress(downloaded, total);
                }
                wf.flush()?;
                if status == 200 {
                    if total > 0 && downloaded < total {
                        anyhow::bail!("连接提前断开：已读取 {downloaded}/{total} 字节");
                    }
                    return Ok(true);
                }
                if chunk_bytes > 0 {
                    errs = 0;
                    force_close = false;
                }
                if total > 0 && downloaded >= total {
                    return Ok(true);
                }
                if chunk_bytes == 0 {
                    if total > 0 && downloaded < total {
                        anyhow::bail!("分片返回空数据：{downloaded}/{total}");
                    }
                    return Ok(true);
                }
                Ok(false)
            })();
            match step {
                Ok(true) => return Ok(downloaded),
                Ok(false) => continue,
                Err(e) => {
                    let m = e.to_string();
                    self.trace_event(id,&format!("传输中断 · {}",history::reason(&m)),Some(downloaded));
                    if m.contains("已取消") || ["400 ", "401 ", "403 ", "404 ", "410 ", "429 "].iter().any(|c| m.starts_with(c)) {
                        return Err(e);
                    }
                    errs += 1;
                    retries += 1;
                    if errs > 6 || retries > 16 {
                        return Err(e);
                    }
                    self.trace_event(id,&format!("传输重试 {retries}"),Some(downloaded));
                    if errs == 3 && re_resolved < 2 {
                        if let Ok(u) = re_resolve() {
                            cur = u;
                            re_resolved += 1;
                        }
                    }
                    force_close = true;
                    use_range = true;
                    std::thread::sleep(Duration::from_secs_f64((0.8 * errs as f64).min(5.0)));
                }
            }
        }
    }

    fn execute_job(&self, id: &str, job: &Map<String, Value>) -> anyhow::Result<()> {
        let tid = jtrack(job);
        let plat = classify_online_track_id(tid).0;
        let mut track = jget(job, "trackMeta").clone();
        if !track.is_object() {
            track = json!({});
        }
        let merge_nonempty = |track: &mut Value, extra: ApiResult<Value>| {
            if let Ok(Value::Object(m)) = extra {
                for (k, v) in m {
                    if util::truthy(&v) {
                        track[k] = v;
                    }
                }
            }
        };
        if plat == "tidal" && !util::b(&track, "isrc") {
            merge_nonempty(&mut track, self.hub.tidal_track_info(tid));
        } else if plat == "qobuz" && (!util::b(&track, "title") || !util::b(&track, "album")) {
            merge_nonempty(&mut track, self.hub.qobuz_track_info(tid));
        }
        if self.cancelled(id) {
            anyhow::bail!("已取消");
        }
        let req_q = normalize_requested_quality(&util::py_str(jget(job, "requestedQuality")));
        let allow_lossy = requested_quality_allows_lossy(&req_q);
        let resolve = || -> ApiResult<Value> {
            match plat {
                "tidal" => self.hub.tidal_resolve_stream(tid, tidal_stream_quality_for(&req_q)),
                "qobuz" => self.hub.qobuz_resolve_stream(tid, qobuz_format_for(&req_q)),
                _ => {
                    let level = netease_level_for(&req_q);
                    let res = self.hub.netease_resolve_stream(tid, level)?;
                    if allow_lossy { Ok(res) } else { netease_download_stream(res) }
                }
            }
        };
        let sinfo = resolve().map_err(|e| anyhow::anyhow!(e.message))?;
        self.trace_event(id,"解析成功",None);
        let overseas = plat != "netease";
        let ext = util::or(util::s(&sinfo, "ext"), "flac");
        if !allow_lossy {
            validate_download_format(plat, &ext)?;
        }
        let mut upd = vec![
            ("state", json!("transferring")),
            ("stage", json!("downloading")),
            ("bytes", json!(0)),
            ("speedBps", json!(0)),
            ("resolution", json!(util::or(util::s(&sinfo, "resolution"), &ext.to_uppercase()))),
        ];
        for k in ["title", "artist", "album"] {
            if util::b(&track, k) {
                upd.push((k, track[k].clone()));
            }
        }
        self.set_job(id, &upd);
        let client = self.hub.client_for(plat);
        let tmp_root = self.staging.join(format!("job_{}", util::token_hex(6)));
        std::fs::create_dir_all(&tmp_root)?;
        let result = (|| -> anyhow::Result<()> {
            let audio = tmp_root.join(format!("audio.{ext}"));
            let mut meter = TransferMeter::new();
            let mut progress = |cur: i64, total: i64| {
                if let Some(speed) = meter.observe(cur, total, self.store.prefer_playback()) {
                    self.set_job(id, &[("bytes", json!(cur)), ("total", json!(total)), ("speedBps", json!(speed))]);
                }
            };
            if util::s(&sinfo, "kind") == "dash" {
                let urls: Vec<String> = util::as_arr(sinfo.get("urls")).iter().map(util::py_str).collect();
                let fmp4 = tmp_root.join("segments.mp4");
                let mut wf = std::fs::File::create(&fmp4)?;
                let (mut est, mut downloaded) = (0i64, 0i64);
                for (idx, u) in urls.iter().enumerate() {
                    let mut seg: Option<Vec<u8>> = None;
                    let mut last_err = String::new();
                    for attempt in 0..4 {
                        if self.cancelled(id) {
                            anyhow::bail!("已取消");
                        }
                        let mut rb = client.get(u).header("Accept-Encoding", "identity").timeout(Duration::from_secs(57));
                        if attempt > 0 {
                            rb = rb.header("Connection", "close");
                        }
                        match rb.send().and_then(|r| r.error_for_status()).and_then(|r| r.bytes()) {
                            Ok(b) => {
                                seg = Some(b.to_vec());
                                break;
                            }
                            Err(e) => {
                                let code=e.status().map(|c|format!("HTTP {}",c.as_u16())).unwrap_or_else(||history::reason(&e.to_string()));
                                self.trace_event(id,&format!("分段 {} 第 {} 次失败 · {code}",idx+1,attempt+1),Some(downloaded));
                                last_err = e.to_string();
                                if attempt < 3 {
                                    std::thread::sleep(Duration::from_secs_f64((0.8 * (attempt + 1) as f64).min(4.0)));
                                }
                            }
                        }
                    }
                    let seg = seg.ok_or_else(|| anyhow::anyhow!(last_err))?;
                    wf.write_all(&seg)?;
                    downloaded += seg.len() as i64;
                    if idx >= 1 && est == 0 {
                        est = (downloaded / idx as i64).max(65536);
                    }
                    let est_total = if idx + 1 == urls.len() { downloaded } else if est > 0 { downloaded.max(est * urls.len() as i64) } else { 0 };
                    progress(downloaded, est_total);
                }
                drop(wf);
                if ext == "flac" {
                    self.set_job(id, &[("stage", json!("remuxing")), ("speedBps", json!(0))]);
                    let mut cmd = std::process::Command::new("ffmpeg");
                    cmd.args(["-y", "-hide_banner", "-loglevel", "error", "-i"]).arg(&fmp4).args(["-vn", "-c:a", "flac", "-compression_level", "5"]).arg(&audio);
                    let ok = probe::run_with_timeout(&mut cmd, Duration::from_secs(180)).is_some() && audio.is_file();
                    if !ok {
                        anyhow::bail!("FLAC 重封装失败");
                    }
                } else {
                    std::fs::rename(&fmp4, &audio)?;
                }
            } else {
                let rr = || {
                    self.trace_event(id,"开始重新解析地址",None);
                    let result=resolve().map(|s| util::s(&s, "url"));
                    match &result {
                        Ok(_) => self.trace_event(id,"重新解析成功",None),
                        Err(e) => self.trace_event(id,&format!("重新解析失败 · {}",history::reason(&e.message)),None),
                    }
                    result
                };
                self.download_resumable(&client, &util::s(&sinfo, "url"), &audio, plat, id, &mut progress, &rr, overseas)?;
            }
            let fsize = std::fs::metadata(&audio).map(|m| m.len() as i64).unwrap_or(0);
            self.trace_event(id,"传输结束",Some(fsize));
            if fsize < 1024 {
                anyhow::bail!("下载的音频文件为空或损坏");
            }
            if plat == "netease" && !allow_lossy {
                let mut header = [0u8; 42];
                std::fs::File::open(&audio)?.read_exact(&mut header)?;
                validate_netease_header(&header)?;
            }
            if self.cancelled(id) {
                anyhow::bail!("已取消");
            }
            self.set_job(id, &[("stage", json!("tagging")), ("speedBps", json!(0))]);
            let cover = self.fetch_cover(&track);
            embed_audio_metadata(&audio, &ext, &track, cover.as_deref());
            if ext == "flac" {
                if let Err(e) = verify_flac_container(&audio) {
                    anyhow::bail!("FLAC 完整性校验失败（已拦截入库，避免写入损坏文件）: {e}");
                }
            }
            let lrc = self.fetch_lrc(tid, plat, &track);
            let fsize = std::fs::metadata(&audio).map(|m| m.len() as i64).unwrap_or(fsize);
            let mut head = Vec::new();
            std::fs::File::open(&audio)?.take(65536).read_to_end(&mut head)?;
            let probed = probe::probe_header_bytes(&head, &format!("track.{ext}"), fsize);
            let mut merged = track.as_object().cloned().unwrap_or_default();
            merged.insert("libraryOriginTrack".into(), json!(jtrack(job)));
            probe::merge_probed(&mut merged, &probed, false);
            let mv = Value::Object(merged.clone());
            let integ = probe::analyze_audio_integrity(
                &audio.to_string_lossy(),
                util::i(&mv, "sampleRate", 0),
                util::i(&mv, "bitDepth", 0),
                util::f(&mv, "duration", 0.0),
                &util::or(util::s(&mv, "audioFormat"), &ext.to_uppercase()),
            );
            if let Some(lc) = integ.get("losslessCheck") {
                merged.insert("losslessCheck".into(), lc.clone());
            }
            for k in ["lufs", "truePeakDb", "dr"] {
                if let Some(v) = integ.get(k).filter(|v| !v.is_null()) {
                    merged.insert(k.into(), v.clone());
                }
            }
            for k in ["rgTrackGain", "rgTrackPeak"] {
                if !merged.contains_key(k) {
                    if let Some(v) = integ.get(k).filter(|v| !v.is_null()) {
                        merged.insert(k.into(), v.clone());
                    }
                }
            }
            if self.cancelled(id) {
                anyhow::bail!("已取消");
            }
            self.trace_event(id,"文件处理完成",Some(fsize));
            self.set_job(id, &[("stage", json!("uploading")), ("bytes", json!(0)), ("total", json!(fsize)), ("speedBps", json!(0))]);
            let mut target_sid = util::py_str(jget(job, "targetSourceId"));
            {
                let cur_sid = self.inner.lock().jobs.get(id).map(|j| util::py_str(jget(j, "targetSourceId")));
                if let Some(s) = cur_sid.filter(|s| !s.is_empty()) {
                    target_sid = s;
                }
            }
            let mut drv: Arc<dyn Driver> = self.store.get_driver(&target_sid).map_err(|e| anyhow::anyhow!(e.message))?;
            let mv = Value::Object(merged.clone());
            let artist_dir = sanitize_filename(&util::or(util::s(&mv, "albumArtist"), &util::s(&mv, "artist")), "Unknown Artist");
            let artist_dir = if artist_dir.is_empty() { "Unknown Artist".to_string() } else { artist_dir };
            let album_name = sanitize_filename(&util::or(util::s(&mv, "album"), "Singles"), "Unknown");
            let album_dir = format!("{artist_dir}/{artist_dir} - {album_name}");
            let disc = util::i(&mv, "discNumber", 1);
            let trk = util::i(&mv, "trackNumber", 0);
            let title = sanitize_filename(&util::or(util::s(&mv, "title"), &format!("Track_{tid}")), "Unknown");
            let prefix = if disc > 1 && trk > 0 { format!("{disc}-{trk:02}. ") } else if trk > 0 { format!("{trk:02}. ") } else { String::new() };
            let stem = format!("{album_dir}/{prefix}{title}");
            let audio_rel = format!("{stem}.{ext}");
            let mut cover_rel = if cover.is_some() { format!("{album_dir}/cover.jpg") } else { String::new() };
            let mut lrc_rel = if lrc.is_empty() { String::new() } else { format!("{stem}.lrc") };
            let mime = probe::mime_by_ext(&format!(".{ext}")).unwrap_or("application/octet-stream");
            let up_state = Mutex::new(TransferMeter::new());
            let up_progress = |sent: u64, tot: u64| {
                let total = if tot > 0 { tot as i64 } else { fsize };
                let speed = up_state.lock().observe(sent as i64, total, self.store.prefer_playback());
                if let Some(speed) = speed {
                    self.set_job(id, &[("bytes", json!(sent)), ("total", json!(total)), ("speedBps", json!(speed))]);
                }
            };
            if let Err(e) = drv.upload_file(&audio_rel, &audio, mime, Some(&up_progress), 0) {
                if self.cancelled(id) {
                    anyhow::bail!("已取消");
                }
                // A destination explicitly chosen by the user must never be
                // silently replaced with a different source after a write error.
                if !util::py_str(jget(job, "explicitTargetSourceId")).is_empty() {
                    return Err(e);
                }
                let errno = e.downcast_ref::<std::io::Error>().and_then(|io| io.raw_os_error());
                let txt = e.to_string().to_lowercase();
                let fuse_dead = matches!(errno, Some(5 | 95 | 107 | 131))
                    || ["operation not supported", "transport endpoint", "not recoverable", "errno 95", "os error 95", "os error 107", "os error 5)"].iter().any(|k| txt.contains(k));
                let failed_is_classical = self.store.get_source_raw(&target_sid).map(|s| s.library_type == "classical").unwrap_or(false);
                let alt = if fuse_dead { self.find_failover_source(&target_sid) } else { None };
                let Some(alt) = alt else { return Err(e) };
                let alt_drv = self.store.get_driver(&alt).map_err(|e| anyhow::anyhow!(e.message))?;
                self.set_job(id, &[("bytes", json!(0)), ("speedBps", json!(0))]);
                *up_state.lock() = TransferMeter::new();
                alt_drv.upload_file(&audio_rel, &audio, mime, Some(&up_progress), 0)?;
                target_sid = alt.clone();
                drv = alt_drv;
                self.set_job(id, &[("targetSourceId", json!(alt)), ("targetLabel", json!(self.target_label(&alt)))]);
                if !failed_is_classical && util::s(&self.get_settings(), "targetSourceId") != alt {
                    self.save_settings(&json!({"targetSourceId": alt}));
                }
            }
            if self.cancelled(id) {
                anyhow::bail!("已取消");
            }
            self.trace_event(id,"存储写入完成",Some(fsize));
            self.set_job(id, &[("stage", json!("sidecars")), ("bytes", json!(fsize)), ("total", json!(fsize)), ("speedBps", json!(0))]);
            if let Some(c) = &cover {
                let key = format!("{target_sid}:{cover_rel}");
                if !self.inner.lock().uploaded_covers.contains(&key) {
                    let ctmp = tmp_root.join("cover.jpg");
                    std::fs::write(&ctmp, c)?;
                    if drv.upload_file(&cover_rel, &ctmp, "image/jpeg", None, 0).is_ok() {
                        let mut i = self.inner.lock();
                        if i.uploaded_covers.len() >= 4096 {
                            i.uploaded_covers.clear();
                        }
                        i.uploaded_covers.insert(key);
                    } else {
                        cover_rel.clear();
                    }
                }
            }
            if !lrc.is_empty() && drv.write_text(&lrc_rel, &lrc).is_err() {
                lrc_rel.clear();
            }
            let resolution = util::or(util::or(util::s(&mv, "audioBadge"), &util::s(&sinfo, "resolution")), &ext.to_uppercase());
            let item = DownloadIngest { source_id: target_sid, rel_path: audio_rel, file_size: fsize, cover_rel, lrc_rel, meta: merged };
            let pending = {
                let mut i = self.inner.lock();
                i.stage_ingest(id, item, &resolution, self.store.prefer_playback())?;
                i.take_persist_snapshot()
            };
            self.flush_persist(pending);
            Ok(())
        })();
        let _ = std::fs::remove_dir_all(&tmp_root);
        result
    }
}

/// LRCLIB search (`https://lrclib.net/api/search?q=`).
pub fn lrclib_search(client: &Client, q: &str, timeout_secs: u64) -> Vec<Value> {
    client
        .get("https://lrclib.net/api/search")
        .query(&[("q", q)])
        .header("User-Agent", "ListeningRoomWeb/1.0")
        .timeout(Duration::from_secs(timeout_secs))
        .send()
        .ok()
        .and_then(|r| r.json::<Value>().ok())
        .and_then(|v| v.as_array().cloned())
        .unwrap_or_default()
}

#[cfg(test)]
mod tests {
    fn queued(i: &mut Inner, id: &str) {
        let job = json!({"id":id,"batch":"album:42","state":"queued","stage":"","speedBps":0});
        i.restore(job.as_object().unwrap().clone());
    }

    fn staged(i: &mut Inner, id: &str, playing: bool) {
        if !i.jobs.contains_key(id) {
            queued(i, id);
        }
        i.jobs.get_mut(id).unwrap().insert("state".into(), json!("transferring"));
        let item = DownloadIngest {
            source_id: "local".into(),
            rel_path: format!("album/{id}.flac"),
            file_size: 4096,
            cover_rel: "album/cover.jpg".into(),
            lrc_rel: String::new(),
            meta: json!({"title":id, "probe":"private"}).as_object().unwrap().clone(),
        };
        i.stage_ingest(id, item, "FLAC", playing).unwrap();
    }

    #[test]
    fn ingest_leaves_single_tracks_and_tail_latency_free() {
        for playing in [false, true] {
            let mut i = Inner::default();
            staged(&mut i, "one", playing);
            assert_eq!(i.ingest_batch().unwrap(), ["one"]);
            assert_eq!(jstate(&i.jobs["one"]), "transferring");
            assert!(i.committing.contains("one"));
            i.finish_ingest("one", Ok(42));
            assert_eq!(jstate(&i.jobs["one"]), "complete");
            assert!(i.pending.is_empty());
            assert_eq!(i.ingest_batch(), Err(Duration::MAX));
        }
    }

    #[test]
    fn inventory_retries_only_transient_index_errors_twice() {
        let mut i = Inner::default();
        staged(&mut i, "local", false);
        for n in 1..=2 {
            assert_eq!(i.ingest_batch().unwrap(), ["local"]);
            i.finish_ingest("local", util::fail(500, "database is locked"));
            assert_eq!(i.jobs["local"]["indexRetries"], n);
            assert!(i.ingest_batch().unwrap_err() > Duration::ZERO);
            i.pending.get_mut("local").unwrap().ready = Instant::now();
        }
        assert_eq!(i.ingest_batch().unwrap(), ["local"]);
        i.finish_ingest("local", util::fail(500, "database is locked"));
        assert_eq!(jstate(&i.jobs["local"]), "failed");
        staged(&mut i, "denied", false);
        i.finish_ingest("denied", util::fail(403, "HTTP 403"));
        assert_eq!(jstate(&i.jobs["denied"]), "failed");
    }

    #[test]
    fn ingest_coalesces_serial_downloads_and_bounds_wait_and_size() {
        for playing in [false, true] {
            let mut i = Inner { parallel: 1, ..Default::default() };
            queued(&mut i, "two");
            queued(&mut i, "three");
            staged(&mut i, "one", playing);
            let max_wait = if playing { PLAYBACK_WINDOW } else { INGEST_WINDOW };
            assert!(i.ingest_batch().unwrap_err() <= max_wait);
            let deadline = i.pending["one"].deadline;
            staged(&mut i, "two", playing);
            assert_eq!(i.pending["one"].deadline, deadline);
            assert!(i.ingest_batch().is_err());
            i.pending.get_mut("one").unwrap().deadline = Instant::now();
            assert_eq!(i.ingest_batch().unwrap(), ["one", "two"]);
            i.finish_ingest("one", Ok(1));
            i.finish_ingest("two", util::fail(400, "missing source"));
            assert!(i.pending.contains_key("two"));
            assert_eq!(jstate(&i.jobs["two"]), "failed");
            assert!(i.queue_pending("two"));
            staged(&mut i, "three", playing);
            assert_eq!(i.ingest_batch().unwrap(), ["two", "three"]);
        }
        let mut i = Inner::default();
        for k in 0..INGEST_LIMIT + 2 {
            staged(&mut i, &format!("track{k}"), false);
        }
        assert_eq!(i.ingest_batch().unwrap().len(), INGEST_LIMIT);
    }

    #[test]
    fn ingest_recovers_private_payload_without_retransferring_or_resuming_paused_jobs() {
        let mut i = Inner::default();
        staged(&mut i, "one", false);
        staged(&mut i, "two", false);
        i.paused = true;
        assert!(i.queue_pending("two"));
        assert_eq!(i.ingest_batch().unwrap(), ["one"]);
        i.jobs.get_mut("one").unwrap().insert("stage".into(), json!("indexing"));
        let mut restart = Inner { paused: true, ..Default::default() };
        let restored: Vec<Map<String, Value>> = serde_json::from_str(&i.snapshot().unwrap()).unwrap();
        for j in restored {
            restart.restore(j);
        }
        assert!(!serde_json::to_string(&restart.jobs).unwrap().contains("private"));
        assert_eq!(restart.pending["one"].item.meta["probe"], "private");
        assert_eq!(restart.jobs["one"]["stage"], "database");
        assert_eq!(restart.ingest_batch().unwrap(), ["one"]);
        assert_eq!(restart.jobs["two"]["state"], "queued");
        restart.paused = false;
        assert!(restart.queue_pending("two"));
        assert_eq!(restart.ingest_batch().unwrap(), ["two"]);
        restart.finish_ingest("one", Ok(1));
        restart.finish_ingest("two", Ok(2));
        assert!(!restart.snapshot().unwrap().contains("pending_ingest"));
    }

    #[test]
    fn pause_parks_waiting_files_and_interrupts_workers_but_drains_a_commit() {
        let mut i = Inner::default();
        staged(&mut i, "committing", false);
        assert_eq!(i.ingest_batch().unwrap(), ["committing"]);
        staged(&mut i, "pending", false);
        queued(&mut i, "downloading");
        i.jobs.get_mut("downloading").unwrap().insert("state".into(), json!("transferring"));
        i.paused = true;
        i.park_running();
        assert!(i.cancel.contains("downloading") && i.pause_requeue.contains("downloading"));
        assert_eq!(i.jobs["pending"]["state"], "queued");
        assert_eq!(i.jobs["committing"]["state"], "transferring");
        assert_eq!(i.ingest_batch(), Err(Duration::MAX));
        i.finish_ingest("committing", Ok(1));
        i.paused = false;
        assert!(i.queue_pending("pending"));
        assert_eq!(i.ingest_batch().unwrap(), ["pending"]);
        assert!(i.pause_requeue.contains("downloading"));
    }

    #[test]
    fn playback_limits_workers_without_stalling_and_rates_are_per_stage() {
        assert_eq!(worker_limit(4, true), 1);
        assert_eq!(worker_limit(4, false), 4);
        assert_eq!(worker_limit(1, true), 1);
        let mut j = json!({"state":"transferring", "speedBps":120, "bytes":10, "total":100});
        for (stage, rates) in [
            ("downloading", (120, 0)), ("uploading", (0, 120)), ("tagging", (0, 0)),
            ("sidecars", (0, 0)), ("database", (0, 0)), ("indexing", (0, 0)),
        ] {
            j["stage"] = json!(stage);
            assert_eq!(transfer_rates(j.as_object().unwrap()), rates);
            j["bytes"] = json!(100);
            assert_eq!(transfer_rates(j.as_object().unwrap()), (0, 0));
            j["bytes"] = json!(10);
        }
    }

    #[test]
    fn netease_only_standard_lossless() {
        for level in ["lossless", "jymaster", "jyeffect", "sky", "hires", "exhigh", ""] {
            let info = json!({"reportedLevel":level,"ext":"flac","sampleRate":44100});
            assert_eq!(netease_download_stream(info).is_ok(), level == "lossless");
        }
        assert!(netease_download_stream(json!({"reportedLevel":"lossless","ext":"flac","sampleRate":192000})).is_err());
        assert!(netease_download_stream(json!({"reportedLevel":"lossless","ext":"mp3"})).is_err());
        let mut head = [0u8; 42];
        assert!(validate_netease_header(&head).is_err());
        head[..8].copy_from_slice(b"fLaC\x80\0\0\x22");
        for rate in [0u64, 44100, 48000, 192000, 384000] {
            head[18..26].copy_from_slice(&((rate << 44) | (15 << 36)).to_be_bytes());
            assert_eq!(validate_netease_header(&head).is_ok(), matches!(rate, 44100 | 48000));
        }
    }
    #[test]
    fn requested_quality_maps_all_platforms() {
        assert_eq!(normalize_requested_quality(""), "");
        assert_eq!(normalize_requested_quality("BEST"), "");
        assert_eq!(normalize_requested_quality("Max"), "HI_RES_LOSSLESS");
        assert_eq!(normalize_requested_quality("High"), "LOSSLESS");
        assert_eq!(normalize_requested_quality("Low"), "HIGH");
        assert_eq!(normalize_requested_quality("7"), "QOBUZ_7");
        assert_eq!(normalize_requested_quality("6"), "LOSSLESS");
        assert_eq!(normalize_requested_quality("5"), "LOW");
        assert_eq!(tidal_stream_quality_for(""), "HI_RES_LOSSLESS");
        assert_eq!(tidal_stream_quality_for("LOSSLESS"), "LOSSLESS");
        assert_eq!(tidal_stream_quality_for("HIGH"), "HIGH");
        assert_eq!(qobuz_format_for(""), 27);
        assert_eq!(qobuz_format_for("QOBUZ_7"), 7);
        assert_eq!(qobuz_format_for("LOSSLESS"), 6);
        assert_eq!(qobuz_format_for("LOW"), 5);
        assert!(!requested_quality_allows_lossy("LOSSLESS"));
        assert!(requested_quality_allows_lossy("HIGH"));
        assert!(requested_quality_allows_lossy("LOW"));
    }

    #[test]
    fn netease_download_rejects_lossy_formats() {
        assert!(super::validate_download_format("netease", "flac").is_ok());
        assert!(super::validate_download_format("netease", "FLAC").is_ok());
        assert!(super::validate_download_format("netease", "mp3").is_err());
        assert!(super::validate_download_format("netease", "aac").is_err());
        assert!(super::validate_download_format("qobuz", "mp3").is_ok());
    }
    use super::*;

    #[test]
    fn classical_download_routing_uses_classification_and_respects_explicit_target() {
        let cfg = json!({"autoRouteClassical": true, "targetSourceId": "pop", "classicalSourceId": "classical",
            "sources": [{"id":"pop", "libraryType":"standard"}, {"id":"classical", "libraryType":"classical"}]});
        let classical = json!({"id":1,"genre":"Classical","title":"Adagio"});
        let rock = json!({"id":2,"genre":"Rock","title":"Opera House", "work":"A Rock Song", "conductor":"Someone"});
        let bach = json!({"id":3,"title":"Goldberg Variations, BWV 988", "artist":"J. S. Bach"});
        assert_eq!(classical_destination(&cfg, &classical, "").unwrap(), "classical");
        assert_eq!(classical_destination(&cfg, &bach, "").unwrap(), "classical");
        assert_eq!(classical_destination(&cfg, &rock, "").unwrap(), "pop");
        assert_eq!(classical_destination(&cfg, &classical, "pop").unwrap(), "pop");
        assert!(classical_destination(&cfg, &classical, "missing").is_err());
        let mut disabled = cfg.clone();
        disabled["autoRouteClassical"] = json!(false);
        assert_eq!(classical_destination(&disabled, &classical, "").unwrap(), "pop");
        let mut missing = cfg.clone();
        missing["classicalSourceId"] = json!("pop");
        assert!(classical_destination(&missing, &classical, "").is_err());
    }

    #[test]
    fn download_preview_reports_actual_per_track_targets_or_uncertainty() {
        let cfg = json!({"autoRouteClassical": true, "targetSourceId": "pop", "classicalSourceId": "classical",
            "sources": [{"id":"pop", "name":"Standard", "kind":"local", "libraryType":"standard"},
                        {"id":"classical", "name":"Classical", "kind":"local", "libraryType":"classical"}]});
        let tracks: Vec<Value> = (1..=21).map(|id| json!({"id":id,"genre":"Classical","title":"Schubert"})).collect();
        let summary = preview_destinations(&cfg, "", Some(&tracks));
        assert!(summary.contains("Classical [LOCAL]：21 首"));
        assert!(!summary.contains("Standard [LOCAL]"));
        let mixed = vec![tracks[0].clone(), json!({"id":22,"genre":"Rock","title":"Song"})];
        let summary = preview_destinations(&cfg, "", Some(&mixed));
        assert!(summary.contains("Classical [LOCAL]：1 首"));
        assert!(summary.contains("Standard [LOCAL]：1 首"));
        assert!(preview_destinations(&cfg, "pop", Some(&tracks)).contains("指定下载目标：\n📁 Standard [LOCAL]"));
        assert!(preview_destinations(&cfg, "gone", Some(&tracks)).contains("不可用"));
        let unknown = preview_destinations(&cfg, "", None);
        assert!(unknown.contains("尚未逐首确认目标"));
        assert!(unknown.contains("古典：Classical [LOCAL]"));
        assert!(unknown.contains("其他或无法识别：Standard [LOCAL]"));
        let mut invalid = cfg.clone();
        invalid["classicalSourceId"] = json!("");
        assert!(preview_destinations(&invalid, "", Some(&tracks)).contains("21 首的目标不可用"));
    }

    #[test]
    fn filenames() {
        assert_eq!(sanitize_filename(" a/b:c? ", "X"), "a_b_c_");
        assert_eq!(sanitize_filename("  ..  ", "X"), "X");
    }

    #[test]
    fn flac_metadata_writer_never_corrupts_seektable_or_first_audio_frame() {
        let dir = std::env::temp_dir().join(format!("lr-flac-test-{}", util::token_hex(4)));
        std::fs::create_dir_all(&dir).unwrap();

        let fake_streaminfo = [0x12u8; 34];
        let fake_seektable = vec![0xAAu8; 558]; // 31 seekpoints, exact layout of Toundra (I)
        let fake_audio: Vec<u8> = vec![0xFF, 0xF8, 0x59, 0x18, 0x00, 0x6B, 0x40, 0x00, 0x11, 0x22, 0x33, 0x44];
        let fake_jpeg: Vec<u8> = vec![0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46];

        // Case 1: STREAMINFO + SEEKTABLE (is_last=1) with NO PADDING (exact lofty 0.22.4 bug trigger)
        let mut raw = Vec::new();
        raw.extend_from_slice(b"fLaC");
        raw.extend_from_slice(&[0x00, 0x00, 0x00, 34]); // STREAMINFO, is_last=0
        raw.extend_from_slice(&fake_streaminfo);
        let slen = fake_seektable.len() as u32;
        raw.extend_from_slice(&[0x83, ((slen >> 16) & 0xFF) as u8, ((slen >> 8) & 0xFF) as u8, (slen & 0xFF) as u8]); // SEEKTABLE, is_last=1
        raw.extend_from_slice(&fake_seektable);
        raw.extend_from_slice(&fake_audio);

        let p = dir.join("bajamar.flac");
        std::fs::write(&p, &raw).unwrap();
        let track = json!({
            "title": "Bajamar", "artist": "Toundra", "album": "(I)",
            "albumArtist": "Toundra", "trackNumber": 1, "year": "2008", "genre": "Rock"
        });
        embed_audio_metadata(&p, "flac", &track, Some(&fake_jpeg));

        let out = std::fs::read(&p).unwrap();
        assert_eq!(&out[..4], b"fLaC");
        let mut pos = 4usize;
        let mut seen_types = Vec::new();
        loop {
            let hdr = out[pos];
            let is_last = (hdr & 0x80) != 0;
            let btype = hdr & 0x7F;
            let blen = ((out[pos + 1] as usize) << 16) | ((out[pos + 2] as usize) << 8) | (out[pos + 3] as usize);
            seen_types.push((btype, blen, is_last));
            pos += 4 + blen;
            if is_last {
                break;
            }
        }
        // Only the final block (PADDING) has is_last=true; SEEKTABLE is preserved with is_last=false!
        assert!(seen_types.iter().take(seen_types.len() - 1).all(|(_, _, last)| !last));
        assert_eq!(seen_types.last().unwrap().0, 1);
        assert!(seen_types.last().unwrap().2);
        assert!(seen_types.iter().any(|(bt, bl, last)| *bt == 3 && *bl == 558 && !last));
        // Audio frames are 100% bit-for-bit identical starting with 0xFF 0xF8!
        assert_eq!(&out[pos..], fake_audio.as_slice());

        // Case 2: STREAMINFO-only (is_last=1)
        let mut raw2 = Vec::new();
        raw2.extend_from_slice(b"fLaC");
        raw2.extend_from_slice(&[0x80, 0x00, 0x00, 34]); // STREAMINFO, is_last=1
        raw2.extend_from_slice(&fake_streaminfo);
        raw2.extend_from_slice(&fake_audio);
        let p2 = dir.join("si_only.flac");
        std::fs::write(&p2, &raw2).unwrap();
        embed_audio_metadata(&p2, "flac", &track, Some(&fake_jpeg));
        let out2 = std::fs::read(&p2).unwrap();
        assert_eq!(out2[4] & 0x80, 0, "STREAMINFO must clear is_last");
        let mut pos2 = 4usize;
        loop {
            let is_last = (out2[pos2] & 0x80) != 0;
            let blen = ((out2[pos2 + 1] as usize) << 16) | ((out2[pos2 + 2] as usize) << 8) | (out2[pos2 + 3] as usize);
            pos2 += 4 + blen;
            if is_last {
                break;
            }
        }
        assert_eq!(&out2[pos2..], fake_audio.as_slice());
        assert!(verify_flac_container(&p).is_ok());
        assert!(verify_flac_container(&p2).is_ok());

        // Case 3: Verify lofty 0.22.4 corrupted FLAC is caught and rejected by pre-upload gate!
        let mut bad = Vec::new();
        bad.extend_from_slice(b"fLaC");
        bad.extend_from_slice(&[0x00, 0x00, 0x00, 34]);
        bad.extend_from_slice(&fake_streaminfo);
        bad.extend_from_slice(&[0x83, 0x00, 0x00, 18]); // premature is_last=1 on SEEKTABLE
        bad.extend_from_slice(&[0u8; 18]);
        bad.extend_from_slice(&[0x81, 0x00, 0x04, 0x00]); // spliced PADDING
        bad.extend_from_slice(&[0u8; 1024]);
        bad.extend_from_slice(&[0x03, 0xF8, 0x59, 0x18]); // corrupted sync byte
        let p_bad = dir.join("corrupt.flac");
        std::fs::write(&p_bad, &bad).unwrap();
        assert!(verify_flac_container(&p_bad).is_err());

        std::fs::remove_dir_all(&dir).ok();
    }
}
