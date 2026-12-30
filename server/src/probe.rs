//! Lightweight streaming audio header & tag parser (port of `audio_probe.py`).
//!
//! Extracts lossless audio specifications and rich tags (including classical WORK, PART,
//! COMPOSER, CONDUCTOR, ENSEMBLE) from FLAC, MP3 (ID3v2), DSF, WAV and M4A/OGG prefixes,
//! plus the FFmpeg-based true-lossless / loudness analyzer used by the health center.

use crate::text::{grp, re_match, rx};
use crate::util::{self, jf};
use regex::Regex;
use serde_json::{json, Map, Value};
use std::collections::HashMap;
use std::path::Path;
use std::process::{Command, Stdio};
use std::sync::LazyLock;
use std::time::Duration;

pub const AUDIO_EXTENSIONS: &[&str] = &[
    ".flac", ".wav", ".mp3", ".m4a", ".aac", ".alac", ".ogg", ".oga", ".opus", ".dsf", ".dff", ".ape", ".wv", ".aif", ".aiff", ".wma",
];
pub const BROWSER_NATIVE_EXTENSIONS: &[&str] = &[".flac", ".wav", ".mp3", ".m4a", ".aac", ".ogg", ".oga", ".opus"];
pub const TRANSCODE_FLAC_EXTENSIONS: &[&str] = &[".dsf", ".dff", ".ape", ".wv", ".wma", ".aif", ".aiff", ".alac"];

pub fn mime_by_ext(ext: &str) -> Option<&'static str> {
    Some(match ext {
        ".flac" => "audio/flac",
        ".wav" => "audio/wav",
        ".mp3" => "audio/mpeg",
        ".m4a" => "audio/mp4",
        ".aac" => "audio/aac",
        ".ogg" | ".oga" | ".opus" => "audio/ogg",
        ".dsf" => "audio/dsf",
        ".dff" => "audio/dff",
        ".ape" => "audio/ape",
        ".wv" => "audio/wavpack",
        ".aif" | ".aiff" => "audio/aiff",
        ".wma" => "audio/x-ms-wma",
        _ => return None,
    })
}

pub fn format_by_ext(ext: &str) -> Option<(&'static str, bool)> {
    Some(match ext {
        ".flac" => ("FLAC", true),
        ".wav" => ("WAV", true),
        ".alac" => ("ALAC", true),
        ".m4a" => ("AAC/ALAC", false),
        ".aac" => ("AAC", false),
        ".mp3" => ("MP3", false),
        ".ogg" | ".oga" => ("OGG", false),
        ".opus" => ("OPUS", false),
        ".dsf" | ".dff" => ("DSD", true),
        ".ape" => ("APE", true),
        ".wv" => ("WavPack", true),
        ".aif" | ".aiff" => ("AIFF", true),
        ".wma" => ("WMA", false),
        _ => return None,
    })
}

/// `os.path.splitext(name)[1].lower()`
pub fn ext_of(name: &str) -> String {
    let base = name.rsplit('/').next().unwrap_or(name);
    let trimmed = base.trim_start_matches('.');
    match trimmed.rfind('.') {
        Some(i) => trimmed[i..].to_lowercase(),
        None => String::new(),
    }
}

/// `os.path.splitext(name)[0]`
pub fn stem_of(name: &str) -> &str {
    let ext = ext_of(name);
    if ext.is_empty() {
        name
    } else {
        &name[..name.len() - ext.len()]
    }
}

pub fn is_audio_filename(name: &str) -> bool {
    !name.is_empty() && !name.starts_with('.') && AUDIO_EXTENSIONS.contains(&ext_of(name).as_str())
}

static FILENAME_NUM: LazyLock<Regex> =
    LazyLock::new(|| rx(r"(?i)^(?:(?:CD|Disc|Disk)?\s*(\d{1,2})\s*[-._]\s*)?(\d{1,3})\s*(?:[-._)\s]+)\s*(.+)$"));
static DISC_FOLDER: LazyLock<Regex> =
    LazyLock::new(|| rx(r"(?i)^(?:CD|Disc|Disk)\s*0*(\d{1,2})(?:\b|\s*[-:：_]\s*(.*))?$|^第\s*(\d{1,2})\s*碟$"));
static YEAR: LazyLock<Regex> = LazyLock::new(|| rx(r"\b((?:19|20)\d{2})\b"));
static CLEAN_YEAR: LazyLock<Regex> = LazyLock::new(|| rx(r"^\s*((?:19|20)\d{2})"));
static DB_FLOAT: LazyLock<Regex> = LazyLock::new(|| rx(r"([+-]?\d+(?:\.\d+)?)"));

/// Returns (format, badge, summary).
pub fn format_audio_spec(audio_format: &str, sample_rate: i64, bit_depth: i64, bitrate: i64, lossless: bool) -> (String, String, String) {
    let mut fmt = audio_format.to_uppercase();
    match fmt.as_str() {
        "AUDIO/FLAC" | "FLAC" => fmt = "FLAC".into(),
        "AUDIO/MPEG" | "MP3" => fmt = "MP3".into(),
        "AUDIO/WAV" | "AUDIO/X-WAV" | "WAV" => fmt = "WAV".into(),
        "AUDIO/MP4" | "AUDIO/MP4A-LATM" => fmt = if lossless { "ALAC".into() } else { "M4A".into() },
        _ => {}
    }
    if fmt == "DSD" || sample_rate >= 2_800_000 {
        let mult = if sample_rate >= 2_800_000 { util::py_round(sample_rate as f64 / 44100.0) } else { 64 };
        let label = if [64, 128, 256, 512, 1024].contains(&mult) { format!("DSD{mult}") } else { "DSD".into() };
        return (label.clone(), label.clone(), format!("{label} · 无损转流 FLAC"));
    }
    let mut rate_str = String::new();
    if sample_rate > 0 {
        let khz = sample_rate as f64 / 1000.0;
        rate_str = if khz == khz.trunc() { format!("{}kHz", khz as i64) } else { format!("{khz:.1}kHz") };
    }
    if bit_depth > 0 && !rate_str.is_empty() {
        let badge = format!("{bit_depth}-bit/{rate_str}");
        let summary = if !fmt.is_empty() { format!("{fmt} · {bit_depth}-bit / {}", rate_str.replace("kHz", " kHz")) } else { badge.clone() };
        return (fmt, badge, summary);
    }
    if !rate_str.is_empty() {
        let badge = format!("{fmt} {rate_str}").trim().to_string();
        let summary = if !fmt.is_empty() { format!("{fmt} · {}", rate_str.replace("kHz", " kHz")) } else { rate_str.clone() };
        return (fmt, badge, summary);
    }
    if bitrate >= 1000 {
        let kbps = util::py_round(bitrate as f64 / 1000.0);
        let badge = format!("{kbps}kbps");
        let summary = if !fmt.is_empty() { format!("{fmt} · {kbps} kbps") } else { badge.clone() };
        return (fmt, badge, summary);
    }
    (fmt.clone(), fmt.clone(), fmt)
}

/// Derive clean initial metadata purely from folder hierarchy and filename.
pub fn parse_path_heuristics(rel_path: &str, file_name: &str, classical: bool) -> Map<String, Value> {
    let ext = ext_of(file_name);
    let stem = stem_of(file_name).trim().to_string();
    let (fmt, lossless) = match format_by_ext(&ext) {
        Some((f, l)) => (f.to_string(), l),
        None => (ext.trim_start_matches('.').to_uppercase(), false),
    };
    let mut disc_num = 0i64;
    let mut track_num = 0i64;
    let mut title = stem.clone();
    if let Some(m) = re_match(&FILENAME_NUM, &stem) {
        if !grp(&m, 1).is_empty() {
            disc_num = grp(&m, 1).parse().unwrap_or(0);
        }
        track_num = grp(&m, 2).parse().unwrap_or(0);
        title = grp(&m, 3).trim().to_string();
    }
    if title.contains("_ ") {
        title = title.replace("_ ", ": ");
    }
    let normalized = rel_path.replace('\\', "/");
    let parts: Vec<&str> = normalized.split('/').map(str::trim).filter(|p| !p.is_empty()).collect();
    let mut dirs: Vec<&str> = if parts.is_empty() { vec![] } else { parts[..parts.len() - 1].to_vec() };
    let mut disc_subtitle = String::new();
    if let Some(last) = dirs.last() {
        if let Some(dm) = re_match(&DISC_FOLDER, last) {
            let d_val = if !grp(&dm, 1).is_empty() { grp(&dm, 1) } else { grp(&dm, 3) };
            if !d_val.is_empty() && disc_num == 0 {
                disc_num = d_val.parse().unwrap_or(0);
            }
            if !grp(&dm, 2).is_empty() {
                disc_subtitle = grp(&dm, 2).trim().to_string();
            }
            dirs.pop();
        }
    }
    let mut album = dirs.last().map(|s| s.to_string()).unwrap_or_else(|| "未分类专辑".into());
    let mut artist = if dirs.len() >= 2 { dirs[dirs.len() - 2].to_string() } else { String::new() };
    if album.contains("_ ") {
        album = album.replace("_ ", ": ");
    }
    if let Some((left, right)) = album.clone().split_once(" - ") {
        if artist.is_empty() {
            artist = left.trim().to_string();
            album = right.trim().to_string();
        } else if left.trim().to_lowercase() == artist.to_lowercase() {
            album = right.trim().to_string();
        }
    }
    let year = YEAR.captures(&album).map(|c| c[1].to_string()).unwrap_or_default();
    let (fmt_norm, badge, summary) = format_audio_spec(&fmt, 0, 0, 0, lossless);
    let mut m = Map::new();
    m.insert("title".into(), json!(if title.is_empty() { stem.clone() } else { title }));
    m.insert("artist".into(), json!(artist));
    m.insert("album".into(), json!(album));
    m.insert("albumArtist".into(), json!(artist));
    m.insert("genre".into(), json!(if classical { "Classical" } else { "" }));
    m.insert("year".into(), json!(year));
    m.insert("duration".into(), json!(0));
    m.insert("trackNumber".into(), json!(track_num));
    m.insert("discNumber".into(), json!(disc_num));
    m.insert("lossless".into(), json!(lossless));
    m.insert("audioFormat".into(), json!(fmt_norm));
    m.insert("audioBadge".into(), json!(badge));
    m.insert("audioSummary".into(), json!(summary));
    m.insert("bitDepth".into(), json!(0));
    m.insert("sampleRate".into(), json!(0));
    m.insert("bitrate".into(), json!(0));
    m.insert("classical".into(), json!(if classical { 1 } else { 0 }));
    for k in ["composer", "work", "part", "conductor", "ensemble"] {
        m.insert(k.into(), json!(""));
    }
    m.insert("discSubtitle".into(), json!(disc_subtitle));
    m
}

fn clean_year(val: &str) -> String {
    CLEAN_YEAR.captures(val).map(|c| c[1].to_string()).unwrap_or_default()
}

pub fn parse_int_slash(val: &str) -> i64 {
    if val.is_empty() {
        return 0;
    }
    val.split('/').next().unwrap_or("").trim().parse::<i64>().map(|v| v.max(0)).unwrap_or(0)
}

fn parse_db_float(val: &str) -> Option<f64> {
    if val.is_empty() {
        return None;
    }
    let m = DB_FLOAT.captures(val)?;
    m[1].parse::<f64>().ok().map(|f| util::py_round_n(f, 2))
}

fn parse_r128_q78(val: &str) -> Option<f64> {
    if val.is_empty() {
        return None;
    }
    val.trim().parse::<i64>().ok().map(|v| util::py_round_n(v as f64 / 256.0 + 5.0, 2))
}

type Tags = HashMap<String, Vec<String>>;

fn apply_tag_map(tags: &Tags, out: &mut Map<String, Value>) {
    let first = |keys: &[&str]| -> String {
        for k in keys {
            if let Some(vals) = tags.get(*k) {
                if !vals.is_empty() {
                    let joined = vals.iter().map(|v| v.trim()).filter(|v| !v.is_empty()).collect::<Vec<_>>().join("、");
                    if !joined.is_empty() {
                        return joined;
                    }
                }
            }
        }
        String::new()
    };
    for (dst, keys) in [
        ("title", &["title"][..]),
        ("artist", &["artist"][..]),
        ("album", &["album"][..]),
        ("albumArtist", &["albumartist", "album artist", "album_artist"][..]),
        ("genre", &["genre"][..]),
    ] {
        let v = first(keys);
        if !v.is_empty() {
            out.insert(dst.into(), json!(v));
        }
    }
    let yr = clean_year(&first(&["date", "year", "originaldate"]));
    if !yr.is_empty() {
        out.insert("year".into(), json!(yr));
    }
    let tn = parse_int_slash(&first(&["tracknumber", "track"]));
    if tn > 0 {
        out.insert("trackNumber".into(), json!(tn));
    }
    let dn = parse_int_slash(&first(&["discnumber", "disc"]));
    if dn > 0 {
        out.insert("discNumber".into(), json!(dn));
    }
    for (dst, keys) in [
        ("composer", &["composer"][..]),
        ("work", &["work", "contentgroup", "grouping"][..]),
        ("part", &["part", "movementname", "movement"][..]),
        ("conductor", &["conductor"][..]),
        ("ensemble", &["ensemble", "orchestra", "band"][..]),
        ("label", &["label", "organization", "publisher", "recordlabel"][..]),
        ("producer", &["producer", "producedby"][..]),
        ("engineer", &["engineer", "mixer", "mastering", "recordingengineer"][..]),
        ("discSubtitle", &["discsubtitle", "setsubtitle"][..]),
        ("lyricist", &["lyricist", "writer"][..]),
        ("arranger", &["arranger", "remixer"][..]),
        ("isrc", &["isrc"][..]),
    ] {
        let v = first(keys);
        if !v.is_empty() {
            out.insert(dst.into(), json!(v));
        }
    }
    let bpm = parse_int_slash(&first(&["bpm", "tbpm"]));
    if (20..=320).contains(&bpm) {
        out.insert("bpm".into(), json!(bpm));
    }
    let emb_lrc = first(&["lyrics", "unsyncedlyrics", "uslt", "syncedlyrics"]);
    if emb_lrc.len() >= 12 {
        out.insert("embeddedLyrics".into(), json!(util::clip(&emb_lrc, 32_768)));
    }
    let tg = parse_db_float(&first(&["replaygain_track_gain"])).or_else(|| parse_r128_q78(&first(&["r128_track_gain"])));
    if let Some(v) = tg {
        out.insert("rgTrackGain".into(), jf(v));
    }
    let ag = parse_db_float(&first(&["replaygain_album_gain"])).or_else(|| parse_r128_q78(&first(&["r128_album_gain"])));
    if let Some(v) = ag {
        out.insert("rgAlbumGain".into(), jf(v));
    }
    if let Some(v) = parse_db_float(&first(&["replaygain_track_peak"])).filter(|v| *v > 0.0) {
        out.insert("rgTrackPeak".into(), jf(v));
    }
    if let Some(v) = parse_db_float(&first(&["replaygain_album_peak"])).filter(|v| *v > 0.0) {
        out.insert("rgAlbumPeak".into(), jf(v));
    }
}

fn u32_le(b: &[u8], at: usize) -> Option<u32> {
    b.get(at..at + 4).map(|s| u32::from_le_bytes([s[0], s[1], s[2], s[3]]))
}

fn u32_be(b: &[u8], at: usize) -> Option<u32> {
    b.get(at..at + 4).map(|s| u32::from_be_bytes([s[0], s[1], s[2], s[3]]))
}

fn parse_vorbis_comment(body: &[u8], out: &mut Map<String, Value>) {
    if body.len() < 8 {
        return;
    }
    let mut off = 0usize;
    let Some(vendor_len) = u32_le(body, off) else { return };
    off += 4 + vendor_len as usize;
    let Some(count) = u32_le(body, off) else { return };
    off += 4;
    let mut tags: Tags = HashMap::new();
    for _ in 0..count.min(256) {
        let Some(len) = u32_le(body, off) else { break };
        off += 4;
        let len = len as usize;
        if off + len > body.len() {
            break;
        }
        let raw = String::from_utf8_lossy(&body[off..off + len]).into_owned();
        off += len;
        if let Some((k, v)) = raw.split_once('=') {
            tags.entry(k.trim().to_lowercase()).or_default().push(v.trim().to_string());
        }
    }
    apply_tag_map(&tags, out);
}

/// Parse FLAC STREAMINFO and VORBIS_COMMENT blocks from prefix bytes.
pub fn parse_flac_header(data: &[u8], file_size: i64) -> Map<String, Value> {
    let mut out = Map::new();
    if data.len() < 42 || &data[..4] != b"fLaC" {
        return out;
    }
    out.insert("audioFormat".into(), json!("FLAC"));
    out.insert("lossless".into(), json!(true));
    let mut pos = 4usize;
    while pos + 4 <= data.len() {
        let header = data[pos];
        let is_last = header & 0x80 != 0;
        let block_type = header & 0x7f;
        let length = ((data[pos + 1] as usize) << 16) | ((data[pos + 2] as usize) << 8) | data[pos + 3] as usize;
        pos += 4;
        if pos + length > data.len() {
            if block_type == 4 {
                parse_vorbis_comment(&data[pos..], &mut out);
            }
            break;
        }
        let body = &data[pos..pos + length];
        pos += length;
        if block_type == 0 && body.len() >= 18 {
            let packed = u64::from_be_bytes(body[10..18].try_into().unwrap());
            let sample_rate = ((packed >> 44) & 0xFFFFF) as i64;
            let bit_depth = (((packed >> 36) & 0x1F) + 1) as i64;
            let total_samples = (packed & 0xF_FFFF_FFFF) as i64;
            if sample_rate > 0 {
                out.insert("sampleRate".into(), json!(sample_rate));
            }
            if bit_depth > 0 {
                out.insert("bitDepth".into(), json!(bit_depth));
            }
            if sample_rate > 0 && total_samples > 0 {
                let dur = util::py_round(total_samples as f64 / sample_rate as f64);
                out.insert("duration".into(), json!(dur));
                if file_size > 0 && dur > 0 {
                    out.insert("bitrate".into(), json!((file_size * 8) / dur));
                }
            }
        } else if block_type == 4 {
            parse_vorbis_comment(body, &mut out);
            if out.contains_key("sampleRate") {
                break;
            }
        }
        if is_last {
            break;
        }
    }
    let g = |k: &str| out.get(k).and_then(Value::as_i64).unwrap_or(0);
    let (fmt, badge, summary) = format_audio_spec("FLAC", g("sampleRate"), g("bitDepth"), g("bitrate"), true);
    out.insert("audioFormat".into(), json!(fmt));
    out.insert("audioBadge".into(), json!(badge));
    out.insert("audioSummary".into(), json!(summary));
    out
}

/// Extract embedded JPEG/PNG front cover from FLAC bytes (if present).
pub fn extract_flac_picture(data: &[u8]) -> Option<Vec<u8>> {
    if data.len() < 42 || &data[..4] != b"fLaC" {
        return None;
    }
    let mut pos = 4usize;
    while pos + 4 <= data.len() {
        let header = data[pos];
        let is_last = header & 0x80 != 0;
        let block_type = header & 0x7f;
        let length = ((data[pos + 1] as usize) << 16) | ((data[pos + 2] as usize) << 8) | data[pos + 3] as usize;
        pos += 4;
        if pos + length > data.len() {
            break;
        }
        if block_type == 6 && length > 32 {
            let pic = &data[pos..pos + length];
            let mut off = 4usize;
            let mime_len = u32_be(pic, off)? as usize;
            off += 4 + mime_len;
            if off + 4 > pic.len() {
                return None;
            }
            let desc_len = u32_be(pic, off)? as usize;
            off += 4 + desc_len + 16;
            if off + 4 <= pic.len() {
                let img_len = u32_be(pic, off)? as usize;
                off += 4;
                if img_len > 0 && img_len <= pic.len() - off {
                    return Some(pic[off..off + img_len].to_vec());
                }
            }
        }
        pos += length;
        if is_last {
            break;
        }
    }
    None
}

fn decode_utf16(raw: &[u8], big_endian_default: bool) -> String {
    let (mut be, mut body) = (big_endian_default, raw);
    if raw.len() >= 2 {
        if raw[0] == 0xFF && raw[1] == 0xFE {
            be = false;
            body = &raw[2..];
        } else if raw[0] == 0xFE && raw[1] == 0xFF {
            be = true;
            body = &raw[2..];
        }
    }
    let units: Vec<u16> = body
        .chunks_exact(2)
        .map(|c| if be { u16::from_be_bytes([c[0], c[1]]) } else { u16::from_le_bytes([c[0], c[1]]) })
        .collect();
    String::from_utf16_lossy(&units)
}

fn latin1(raw: &[u8]) -> String {
    raw.iter().map(|b| *b as char).collect()
}

fn decode_id3_text(payload: &[u8]) -> String {
    if payload.is_empty() {
        return String::new();
    }
    let raw = &payload[1..];
    let text = match payload[0] {
        0 => latin1(raw),
        // Python's "utf-16" codec assumes little-endian without a BOM on little-endian hosts.
        1 => decode_utf16(raw, false),
        2 => decode_utf16(raw, true),
        _ => String::from_utf8_lossy(raw).into_owned(),
    };
    text.trim_matches('\0').replace('\0', " / ").trim().to_string()
}

/// Parse ID3v2.3 / ID3v2.4 text tags from MP3 / DSF prefix.
pub fn parse_id3_header(data: &[u8]) -> Map<String, Value> {
    let mut out = Map::new();
    if data.len() < 14 || &data[..3] != b"ID3" {
        return out;
    }
    let ver_major = data[3];
    let syncsafe = |b: &[u8]| ((b[0] as usize & 0x7f) << 21) | ((b[1] as usize & 0x7f) << 14) | ((b[2] as usize & 0x7f) << 7) | (b[3] as usize & 0x7f);
    let tag_size = syncsafe(&data[6..10]);
    let end = data.len().min(10 + tag_size);
    let mut pos = 10usize;
    let mut tags: Tags = HashMap::new();
    let frame_map = |fid: &str| -> Option<&'static str> {
        Some(match fid {
            "TIT2" => "title",
            "TPE1" => "artist",
            "TALB" => "album",
            "TPE2" => "albumartist",
            "TCON" => "genre",
            "TYER" => "year",
            "TDRC" => "date",
            "TRCK" => "tracknumber",
            "TPOS" => "discnumber",
            "TCOM" => "composer",
            "TIT1" | "GRP1" => "work",
            "MVNM" => "part",
            "TPE3" => "conductor",
            "TPUB" => "label",
            "TSST" => "discsubtitle",
            "TEXT" => "lyricist",
            "TPE4" => "arranger",
            "TBPM" => "bpm",
            "TSRC" => "isrc",
            "TDOR" => "originaldate",
            _ => return None,
        })
    };
    while pos + 10 <= end {
        let fid: String = data[pos..pos + 4].iter().filter(|b| b.is_ascii()).map(|b| *b as char).collect();
        if fid.is_empty() || !fid.chars().all(|c| c.is_alphanumeric()) {
            break;
        }
        let fsize = if ver_major == 4 { syncsafe(&data[pos + 4..pos + 8]) } else { u32_be(data, pos + 4).unwrap_or(0) as usize };
        pos += 10;
        if fsize == 0 || pos + fsize > data.len() {
            break;
        }
        let fbody = &data[pos..pos + fsize];
        pos += fsize;
        if fid == "USLT" && fbody.len() >= 5 {
            // USLT: [encoding(1)] [lang(3)] [content descriptor + null] [lyrics text]
            let enc = fbody[0];
            let body = &fbody[4..];
            let text = match enc {
                0 | 3 => {
                    let split = body.iter().position(|b| *b == 0).map(|i| i + 1).unwrap_or(0);
                    let raw = &body[split..];
                    if enc == 0 { latin1(raw) } else { String::from_utf8_lossy(raw).into_owned() }
                }
                1 | 2 => {
                    let full = decode_utf16(body, enc == 2);
                    full.split_once('\0').map(|(_, v)| v.to_string()).unwrap_or(full)
                }
                _ => String::new(),
            };
            let cleaned = text.trim_matches('\0').trim().to_string();
            if cleaned.len() >= 12 {
                tags.entry("uslt".to_string()).or_default().push(cleaned);
            }
            continue;
        }
        if (fid == "TIPL" || fid == "IPLS") && fbody.len() >= 3 {
            // Pairs of null-separated role + person strings (e.g. "producer\0Name\0engineer\0Name")
            let enc = fbody[0];
            let raw_t = &fbody[1..];
            let full = match enc {
                0 => latin1(raw_t),
                3 => String::from_utf8_lossy(raw_t).into_owned(),
                1 | 2 => decode_utf16(raw_t, enc == 2),
                _ => String::new(),
            };
            let parts: Vec<&str> = full.split('\0').map(str::trim).filter(|s| !s.is_empty()).collect();
            for pair in parts.chunks_exact(2) {
                let role = pair[0].to_lowercase();
                let person = pair[1].to_string();
                if role.contains("produc") {
                    tags.entry("producer".to_string()).or_default().push(person);
                } else if role.contains("engin") || role.contains("mix") || role.contains("master") {
                    tags.entry("engineer".to_string()).or_default().push(person);
                } else if role.contains("arrang") {
                    tags.entry("arranger".to_string()).or_default().push(person);
                }
            }
            continue;
        }
        if fid == "TXXX" && fbody.len() >= 3 {
            let enc = fbody[0];
            let raw_t = &fbody[1..];
            let kv: Option<(String, String)> = match enc {
                0 | 3 => {
                    let split = raw_t.iter().position(|b| *b == 0);
                    split.map(|i| {
                        let (k, v) = (&raw_t[..i], &raw_t[i + 1..]);
                        let v = {
                            let mut end = v.len();
                            while end > 0 && v[end - 1] == 0 {
                                end -= 1;
                            }
                            &v[..end]
                        };
                        if enc == 0 {
                            (latin1(k).trim().to_lowercase(), latin1(v).trim().to_string())
                        } else {
                            (String::from_utf8_lossy(k).trim().to_lowercase(), String::from_utf8_lossy(v).trim().to_string())
                        }
                    })
                }
                1 | 2 => {
                    let full = decode_utf16(raw_t, enc == 2);
                    full.split_once('\0').map(|(k, v)| (k.trim().to_lowercase(), v.trim_matches(|c| c == '\0' || c == ' ').trim().to_string()))
                }
                _ => None,
            };
            if let Some((k, v)) = kv {
                if !k.is_empty() && !v.is_empty() {
                    tags.entry(k).or_default().push(v);
                }
            }
            continue;
        }
        if let Some(mapped) = frame_map(&fid) {
            let val = decode_id3_text(fbody);
            if !val.is_empty() {
                tags.entry(mapped.to_string()).or_default().push(val);
            }
        }
    }
    apply_tag_map(&tags, &mut out);
    out
}

/// The front cover (or else the first picture) in an ID3v2.3/2.4 tag: an MP3's head or a DSF's tail.
pub fn extract_id3_picture(data: &[u8]) -> Option<Vec<u8>> {
    if data.len() < 10 || &data[..3] != b"ID3" || !(3..=4).contains(&data[3]) {
        return None;
    }
    let syncsafe = |b: &[u8]| ((b[0] as usize & 0x7f) << 21) | ((b[1] as usize & 0x7f) << 14) | ((b[2] as usize & 0x7f) << 7) | (b[3] as usize & 0x7f);
    let v4 = data[3] == 4;
    let end = data.len().min(10 + syncsafe(&data[6..10]));
    let mut pos = 10usize;
    if data[5] & 0x40 != 0 && pos + 4 <= end {
        pos += if v4 { syncsafe(&data[pos..pos + 4]) } else { u32_be(data, pos)? as usize + 4 };
    }
    let mut found: Option<Vec<u8>> = None;
    while pos + 10 <= end {
        if data[pos] == 0 {
            break;
        }
        let size = if v4 { syncsafe(&data[pos + 4..pos + 8]) } else { u32_be(data, pos + 4)? as usize };
        let body_at = pos + 10;
        if size == 0 || body_at + size > end {
            break;
        }
        if &data[pos..pos + 4] == b"APIC" && size > 4 {
            let body = &data[body_at..body_at + size];
            let enc = body[0];
            let mut off = 1 + body[1..].iter().position(|b| *b == 0)? + 1; // MIME type
            let kind = *body.get(off)?;
            off += 1;
            if enc == 1 || enc == 2 {
                while off + 1 < body.len() && !(body[off] == 0 && body[off + 1] == 0) {
                    off += 2;
                }
                off += 2;
            } else {
                off += body[off..].iter().position(|b| *b == 0)? + 1;
            }
            if off < body.len() && (found.is_none() || kind == 3) {
                found = Some(body[off..].to_vec());
                if kind == 3 {
                    break;
                }
            }
        }
        pos = body_at + size;
    }
    found
}

/// Where a DSF file keeps its ID3v2 tag (at the end of the file), from the 'DSD ' chunk.
pub fn dsf_metadata_offset(header: &[u8], file_size: i64) -> Option<u64> {
    if header.len() < 28 || &header[..4] != b"DSD " {
        return None;
    }
    let p = u64::from_le_bytes(header[20..28].try_into().ok()?);
    if p < 92 || (file_size > 0 && p >= file_size as u64) {
        return None;
    }
    Some(p)
}

/// Adds the tags of a DSF file's trailing ID3v2 block to what its header gave. "dsfTags"
/// records that the tail was read, so files probed before this existed can be found again.
pub fn merge_dsf_tail(probed: &mut Map<String, Value>, tail: &[u8]) {
    for (k, v) in parse_id3_header(tail) {
        probed.entry(k).or_insert(v);
    }
    probed.insert("dsfTags".into(), json!(1));
}

/// Parse Sony DSF ('DSD ' + 'fmt ') header.
pub fn parse_dsf_header(data: &[u8]) -> Map<String, Value> {
    let mut out = Map::new();
    if data.len() < 80 || &data[..4] != b"DSD " || &data[28..32] != b"fmt " {
        return out;
    }
    let sample_rate = u32_le(data, 56).unwrap_or(0) as i64;
    let sample_count = u64::from_le_bytes(data[64..72].try_into().unwrap()) as f64;
    let duration = if sample_rate > 0 && sample_count > 0.0 { util::py_round(sample_count / sample_rate as f64) } else { 0 };
    let (fmt, badge, summary) = format_audio_spec("DSD", sample_rate, 1, 0, true);
    out.insert("audioFormat".into(), json!(fmt));
    out.insert("audioBadge".into(), json!(badge));
    out.insert("audioSummary".into(), json!(summary));
    out.insert("sampleRate".into(), json!(sample_rate));
    out.insert("bitDepth".into(), json!(1));
    out.insert("duration".into(), json!(duration));
    out.insert("lossless".into(), json!(true));
    out
}

/// Parse Philips DSDIFF (.dff: 'FRM8' + 'DSD ' + 'PROP'/'FS  '/'CHNL'/'DSD '/'ID3 ') header bytes.
pub fn parse_dff_header(data: &[u8], file_size: i64) -> Map<String, Value> {
    let mut out = Map::new();
    if data.len() < 28 || &data[..4] != b"FRM8" || &data[12..16] != b"DSD " {
        return out;
    }
    let mut pos = 16usize;
    let mut sample_rate = 0i64;
    let mut channels = 2i64;
    let mut dsd_data_bytes = 0u64;
    while pos + 12 <= data.len() {
        let cid = &data[pos..pos + 4];
        let csize = u64::from_be_bytes(data[pos + 4..pos + 12].try_into().unwrap());
        let body_start = pos + 12;
        if cid == b"PROP" && body_start + 4 <= data.len() && &data[body_start..body_start + 4] == b"SND " {
            let prop_end = (body_start as u64).saturating_add(csize).min(data.len() as u64) as usize;
            let mut p = body_start + 4;
            while p + 12 <= prop_end {
                let scid = &data[p..p + 4];
                let scsize = u64::from_be_bytes(data[p + 4..p + 12].try_into().unwrap()) as usize;
                let sb = p + 12;
                if scid == b"FS  " && sb + 4 <= prop_end {
                    sample_rate = u32_be(data, sb).unwrap_or(0) as i64;
                } else if scid == b"CHNL" && sb + 2 <= prop_end {
                    let ch = u16::from_be_bytes([data[sb], data[sb + 1]]) as i64;
                    if ch > 0 {
                        channels = ch;
                    }
                }
                let next_p = sb.saturating_add(scsize).saturating_add(scsize & 1);
                if next_p <= p {
                    break;
                }
                p = next_p;
            }
        } else if cid == b"DSD " {
            dsd_data_bytes = csize;
            break;
        } else if cid == b"ID3 " && body_start < data.len() {
            let end = (body_start as u64).saturating_add(csize).min(data.len() as u64) as usize;
            for (k, v) in parse_id3_header(&data[body_start..end]) {
                out.entry(k).or_insert(v);
            }
        }
        let next = (body_start as u64).saturating_add(csize).saturating_add(csize & 1);
        if next <= pos as u64 || next > data.len() as u64 {
            break;
        }
        pos = next as usize;
    }
    let data_bytes = if dsd_data_bytes > 0 {
        dsd_data_bytes
    } else if file_size > 256 {
        (file_size as u64).saturating_sub(256)
    } else {
        0
    };
    let duration = if sample_rate > 0 && channels > 0 && data_bytes > 0 {
        util::py_round((data_bytes as f64 * 8.0) / (sample_rate as f64 * channels as f64))
    } else {
        0
    };
    let (fmt, badge, summary) = format_audio_spec("DSD", sample_rate, 1, 0, true);
    out.insert("audioFormat".into(), json!(fmt));
    out.insert("audioBadge".into(), json!(badge));
    out.insert("audioSummary".into(), json!(summary));
    if sample_rate > 0 {
        out.insert("sampleRate".into(), json!(sample_rate));
    }
    out.insert("bitDepth".into(), json!(1));
    if duration > 0 {
        out.insert("duration".into(), json!(duration));
    }
    out.insert("lossless".into(), json!(true));
    out
}

/// Find the byte offset of a trailing 'ID3 ' chunk in a DSDIFF (.dff) file by walking top-level
/// chunk headers using minimal range reads (skips the multi-hundred-MB 'DSD ' payload).
pub fn dff_metadata_offset_with_reader<F>(head: &[u8], file_size: i64, mut read_at: F) -> Option<u64>
where
    F: FnMut(u64, usize) -> Option<Vec<u8>>,
{
    if head.len() < 28 || &head[..4] != b"FRM8" || &head[12..16] != b"DSD " {
        return None;
    }
    let limit = if file_size > 0 { file_size as u64 } else { u64::MAX };
    let mut pos = 16u64;
    for _ in 0..32 {
        if pos.saturating_add(12) > limit {
            break;
        }
        let hdr = if (pos as usize) + 12 <= head.len() {
            head[pos as usize..pos as usize + 12].to_vec()
        } else {
            read_at(pos, 12)?
        };
        if hdr.len() < 12 {
            break;
        }
        let cid = &hdr[..4];
        let csize = u64::from_be_bytes(hdr[4..12].try_into().ok()?);
        let body = pos + 12;
        if cid == b"ID3 " {
            return Some(body);
        }
        let next = body.saturating_add(csize).saturating_add(csize & 1);
        if next <= pos || next >= limit {
            break;
        }
        pos = next;
    }
    None
}

/// Walk FLAC metadata block headers via minimal range reads to find VORBIS_COMMENT even when
/// large leading PICTURE blocks push it past the initial 64 KB prefix read.
pub fn probe_flac_vorbis_with_reader<F>(head: &[u8], mut read_at: F, out: &mut Map<String, Value>)
where
    F: FnMut(u64, usize) -> Option<Vec<u8>>,
{
    if head.len() < 8 || &head[..4] != b"fLaC" {
        return;
    }
    let mut pos = 4u64;
    for _ in 0..64 {
        let hdr = if (pos as usize) + 4 <= head.len() {
            head[pos as usize..pos as usize + 4].to_vec()
        } else {
            match read_at(pos, 4) {
                Some(b) if b.len() == 4 => b,
                _ => break,
            }
        };
        let is_last = hdr[0] & 0x80 != 0;
        let btype = hdr[0] & 0x7f;
        let len = ((hdr[1] as usize) << 16) | ((hdr[2] as usize) << 8) | (hdr[3] as usize);
        let body_at = pos + 4;
        if btype == 4 && len > 0 && len <= 1024 * 1024 {
            if (body_at as usize) + len > head.len() {
                if let Some(body) = read_at(body_at, len) {
                    parse_vorbis_comment(&body, out);
                }
            }
            break;
        }
        pos = body_at + len as u64;
        if is_last {
            break;
        }
    }
}

pub fn parse_wav_header(data: &[u8], file_size: i64) -> Map<String, Value> {
    let mut out = Map::new();
    if data.len() < 44 || &data[..4] != b"RIFF" || &data[8..12] != b"WAVE" {
        return out;
    }
    let mut pos = 12usize;
    let (mut sample_rate, mut bit_depth, mut byte_rate) = (0i64, 0i64, 0i64);
    while pos + 8 <= data.len() {
        let cid = &data[pos..pos + 4];
        let csize = u32_le(data, pos + 4).unwrap_or(0) as usize;
        pos += 8;
        if cid == b"fmt " && pos + 16 <= data.len() {
            sample_rate = u32_le(data, pos + 4).unwrap_or(0) as i64;
            byte_rate = u32_le(data, pos + 8).unwrap_or(0) as i64;
            bit_depth = u16::from_le_bytes([data[pos + 14], data[pos + 15]]) as i64;
            break;
        }
        pos += csize + (csize & 1);
    }
    let duration = if byte_rate > 0 && file_size > 44 { util::py_round((file_size - 44).max(0) as f64 / byte_rate as f64) } else { 0 };
    let (fmt, badge, summary) = format_audio_spec("WAV", sample_rate, bit_depth, byte_rate * 8, true);
    out.insert("audioFormat".into(), json!(fmt));
    out.insert("audioBadge".into(), json!(badge));
    out.insert("audioSummary".into(), json!(summary));
    out.insert("sampleRate".into(), json!(sample_rate));
    out.insert("bitDepth".into(), json!(bit_depth));
    out.insert("bitrate".into(), json!(byte_rate * 8));
    out.insert("duration".into(), json!(duration));
    out.insert("lossless".into(), json!(true));
    out
}

/// M4A / OGG / Opus via lofty on the in-memory prefix (mutagen in the Python version).
fn probe_container(header: &[u8], ext: &str) -> Map<String, Value> {
    use lofty::file::{AudioFile, TaggedFileExt};
    use lofty::tag::{Accessor, ItemKey};
    let mut out = Map::new();
    let cursor = std::io::Cursor::new(header.to_vec());
    let Ok(probe) = lofty::probe::Probe::new(cursor).guess_file_type() else { return out };
    let Ok(file) = probe.read() else { return out };
    let props = file.properties();
    let ftype = file.file_type();
    let mut sr = props.sample_rate().unwrap_or(0) as i64;
    let mut bd = props.bit_depth().unwrap_or(0) as i64;
    let mut br = props.audio_bitrate().unwrap_or(0) as i64 * 1000;
    let dur = util::py_round(props.duration().as_secs_f64());
    let mut is_alac = false;
    if matches!(ftype, lofty::file::FileType::Mp4) {
        // mutagen reports the codec; ALAC bitrate is the PCM rate and AAC carries a 16-bit sample size.
        let mut c = std::io::Cursor::new(header.to_vec());
        if let Ok(mp4) = <lofty::mp4::Mp4File as AudioFile>::read_from(&mut c, lofty::config::ParseOptions::new()) {
            let p = mp4.properties();
            is_alac = matches!(p.codec(), lofty::mp4::Mp4Codec::ALAC);
            if is_alac {
                br = sr * bd.max(16) * p.channels() as i64;
            }
        }
        if bd == 0 {
            bd = 16;
        }
    }
    if matches!(ftype, lofty::file::FileType::Opus) {
        sr = 0;
    }
    let fmt_name = if is_alac { "ALAC".to_string() } else { format_by_ext(ext).map(|f| f.0.to_string()).unwrap_or_else(|| ext.trim_start_matches('.').to_uppercase()) };
    let lossless = is_alac || format_by_ext(ext).map(|f| f.1).unwrap_or(false);
    let (fmt, badge, summary) = format_audio_spec(&fmt_name, sr, bd, br, lossless);
    out.insert("audioFormat".into(), json!(fmt));
    out.insert("audioBadge".into(), json!(badge));
    out.insert("audioSummary".into(), json!(summary));
    out.insert("sampleRate".into(), json!(sr));
    out.insert("bitDepth".into(), json!(bd));
    out.insert("bitrate".into(), json!(br));
    out.insert("duration".into(), json!(dur));
    out.insert("lossless".into(), json!(lossless));
    if let Some(tag) = file.primary_tag().or_else(|| file.first_tag()) {
        let mut tmap: Tags = HashMap::new();
        let mut put = |k: &str, v: Option<String>| {
            if let Some(v) = v.filter(|s| !s.is_empty()) {
                tmap.insert(k.to_string(), vec![v]);
            }
        };
        put("title", tag.title().map(|s| s.into_owned()));
        put("artist", tag.artist().map(|s| s.into_owned()));
        put("album", tag.album().map(|s| s.into_owned()));
        put("albumartist", tag.get_string(&ItemKey::AlbumArtist).map(String::from));
        put("genre", tag.genre().map(|s| s.into_owned()));
        put("date", tag.get_string(&ItemKey::RecordingDate).or_else(|| tag.get_string(&ItemKey::Year)).map(String::from));
        put("tracknumber", tag.track().map(|v| v.to_string()).or_else(|| tag.get_string(&ItemKey::TrackNumber).map(String::from)));
        put("discnumber", tag.disk().map(|v| v.to_string()).or_else(|| tag.get_string(&ItemKey::DiscNumber).map(String::from)));
        put("composer", tag.get_string(&ItemKey::Composer).map(String::from));
        put("work", tag.get_string(&ItemKey::Work).or_else(|| tag.get_string(&ItemKey::ContentGroup)).map(String::from));
        put("part", tag.get_string(&ItemKey::Movement).map(String::from));
        put("conductor", tag.get_string(&ItemKey::Conductor).map(String::from));
        put("ensemble", tag.get_string(&ItemKey::Unknown("ENSEMBLE".into())).map(String::from));
        put("label", tag.get_string(&ItemKey::Label).or_else(|| tag.get_string(&ItemKey::Publisher)).map(String::from));
        put("producer", tag.get_string(&ItemKey::Producer).map(String::from));
        put("engineer", tag.get_string(&ItemKey::Engineer).or_else(|| tag.get_string(&ItemKey::MixEngineer)).map(String::from));
        put("discsubtitle", tag.get_string(&ItemKey::SetSubtitle).map(String::from));
        put("lyricist", tag.get_string(&ItemKey::Lyricist).map(String::from));
        put("arranger", tag.get_string(&ItemKey::Arranger).map(String::from));
        put("isrc", tag.get_string(&ItemKey::Isrc).map(String::from));
        put("bpm", tag.get_string(&ItemKey::Bpm).or_else(|| tag.get_string(&ItemKey::IntegerBpm)).map(String::from));
        put("lyrics", tag.get_string(&ItemKey::Lyrics).map(String::from));
        put("replaygain_track_gain", tag.get_string(&ItemKey::ReplayGainTrackGain).map(String::from));
        put("replaygain_album_gain", tag.get_string(&ItemKey::ReplayGainAlbumGain).map(String::from));
        put("replaygain_track_peak", tag.get_string(&ItemKey::ReplayGainTrackPeak).map(String::from));
        put("replaygain_album_peak", tag.get_string(&ItemKey::ReplayGainAlbumPeak).map(String::from));
        apply_tag_map(&tmap, &mut out);
    }
    out
}

/// Inspect up to 64–128 KB of audio prefix bytes and return extracted tag/spec fields.
pub fn probe_header_bytes(header: &[u8], file_name: &str, file_size: i64) -> Map<String, Value> {
    if header.is_empty() {
        return Map::new();
    }
    let ext = ext_of(file_name);
    if header.starts_with(b"fLaC") || ext == ".flac" {
        return parse_flac_header(header, file_size);
    }
    if header.starts_with(b"DSD ") || ext == ".dsf" {
        return parse_dsf_header(header);
    }
    if (header.starts_with(b"FRM8") && header.get(12..16) == Some(b"DSD ")) || ext == ".dff" {
        return parse_dff_header(header, file_size);
    }
    if header.starts_with(b"RIFF") && header.get(8..12) == Some(b"WAVE") {
        return parse_wav_header(header, file_size);
    }
    if header.starts_with(b"ID3") || ext == ".mp3" {
        let mut out = parse_id3_header(header);
        out.entry("audioFormat").or_insert(json!("MP3"));
        out.entry("lossless").or_insert(json!(false));
        let g = |k: &str| out.get(k).and_then(Value::as_i64).unwrap_or(0);
        let (_, badge, summary) = format_audio_spec("MP3", g("sampleRate"), 0, g("bitrate"), false);
        out.entry("audioBadge").or_insert(json!(badge));
        out.entry("audioSummary").or_insert(json!(summary));
        return out;
    }
    std::panic::catch_unwind(|| probe_container(header, &ext)).unwrap_or_default()
}

/// Merge probed fields into a base meta, skipping empty values (`v not in ("", 0, None)`;
/// Python's `False == 0` means `False` is skipped too, except `lossless` for seed merges).
pub fn merge_probed(base: &mut Map<String, Value>, probed: &Map<String, Value>, allow_lossless_false: bool) {
    for (k, v) in probed {
        let empty = match v {
            Value::Null => true,
            Value::String(s) => s.is_empty(),
            Value::Number(n) => n.as_f64() == Some(0.0),
            Value::Bool(false) => !(allow_lossless_false && k == "lossless"),
            _ => false,
        };
        if !empty {
            base.insert(k.clone(), v.clone());
        }
    }
}

// ------------------------------------------------------------------------------------------
// FFmpeg integrity / loudness analysis
// ------------------------------------------------------------------------------------------

static RMS: LazyLock<Regex> = LazyLock::new(|| rx(r"RMS level dB:\s*([+-]?\d+(?:\.\d+)?|-inf)"));
static LUFS_I: LazyLock<Regex> = LazyLock::new(|| rx(r"Integrated loudness:\s*\n\s*I:\s*([+-]?\d+(?:\.\d+)?)\s*LUFS"));
static LRA: LazyLock<Regex> = LazyLock::new(|| rx(r"Loudness range:\s*\n\s*LRA:\s*([+-]?\d+(?:\.\d+)?)\s*LU"));
static TRUE_PEAK: LazyLock<Regex> = LazyLock::new(|| rx(r"True peak:\s*\n\s*Peak:\s*([+-]?\d+(?:\.\d+)?)\s*dBFS"));

pub fn which(bin: &str) -> Option<std::path::PathBuf> {
    std::env::var_os("PATH")?.to_str()?.split(':').map(|d| Path::new(d).join(bin)).find(|p| p.is_file())
}

/// Run a command with a timeout, returning (stdout, stderr).
pub fn run_with_timeout(cmd: &mut Command, timeout: Duration) -> Option<(String, String)> {
    use std::io::Read;
    let mut child = cmd.stdin(Stdio::null()).stdout(Stdio::piped()).stderr(Stdio::piped()).spawn().ok()?;
    let mut stdout = child.stdout.take()?;
    let mut stderr = child.stderr.take()?;
    let out_t = std::thread::spawn(move || {
        let mut s = String::new();
        let _ = stdout.read_to_string(&mut s);
        s
    });
    let err_t = std::thread::spawn(move || {
        let mut s = String::new();
        let _ = stderr.read_to_string(&mut s);
        s
    });
    let deadline = std::time::Instant::now() + timeout;
    loop {
        match child.try_wait() {
            Ok(Some(_)) => break,
            Ok(None) if std::time::Instant::now() < deadline => std::thread::sleep(Duration::from_millis(50)),
            _ => {
                let _ = child.kill();
                let _ = child.wait();
                return None;
            }
        }
    }
    Some((out_t.join().unwrap_or_default(), err_t.join().unwrap_or_default()))
}

fn extract_ffmpeg_rms(stderr: &str) -> Option<f64> {
    let raw = RMS.captures_iter(stderr).last()?.get(1)?.as_str().to_string();
    if raw == "-inf" {
        return Some(-120.0);
    }
    raw.parse::<f64>().ok().map(|v| util::py_round_n(v, 1))
}

fn run_band_rms(ffmpeg: &Path, file: &str, ss: f64, dur: f64, afilter: &str) -> Option<f64> {
    let mut cmd = Command::new(ffmpeg);
    cmd.args(["-hide_banner", "-nostats"]);
    if ss > 0.0 {
        cmd.args(["-ss", &format!("{ss:.2}")]);
    }
    cmd.args(["-t", &format!("{dur:.2}"), "-i", file, "-vn", "-af", &format!("{afilter},astats=metadata=0:reset=0"), "-f", "null", "-"]);
    let (_, err) = run_with_timeout(&mut cmd, Duration::from_secs(18))?;
    extract_ffmpeg_rms(&err)
}

/// Measure full-track EBU R128 loudness (LUFS), True Peak (dBTP), ReplayGain track gain/peak,
/// and estimated DR in a single FFmpeg pass (capped at 15 min for marathon tracks).
pub fn measure_full_loudness(file_path: &str) -> Option<(f64, f64, f64, f64, Option<f64>)> {
    let ffmpeg = which("ffmpeg")?;
    if file_path.is_empty() || !Path::new(file_path).is_file() {
        return None;
    }
    let mut cmd = Command::new(&ffmpeg);
    cmd.args(["-hide_banner", "-nostats", "-t", "900", "-i", file_path, "-vn", "-af", "ebur128=peak=true", "-f", "null", "-"]);
    let (_, err) = run_with_timeout(&mut cmd, Duration::from_secs(60))?;
    let grab = |re: &Regex| re.captures(&err).and_then(|c| c[1].parse::<f64>().ok()).map(|v| util::py_round_n(v, 1));
    let lufs = grab(&LUFS_I).filter(|l| *l > -60.0)?;
    let lra = grab(&LRA);
    let tp = grab(&TRUE_PEAK).unwrap_or(-1.0);
    let rg_gain = util::py_round_n((-18.0 - lufs).clamp(-18.0, 12.0), 2);
    let rg_peak = util::py_round_n(10f64.powf(tp / 20.0).clamp(0.0001, 2.0), 4);
    let dr = Some(util::py_round_n(((tp - lufs) * 0.85).clamp(1.0, 25.0), 1)).or(lra);
    Some((lufs, tp, rg_gain, rg_peak, dr))
}

/// Measure up to 4 spectral bands in a single FFmpeg `asplit` filtergraph invocation.
fn run_bands_rms_single_pass(ffmpeg: &Path, file: &str, ss: f64, dur: f64, sr: i64) -> (Option<f64>, Option<f64>, Option<f64>, Option<f64>) {
    let want_hi = sr >= 44100;
    let want_ultra = sr >= 88200;
    let count = 1 + if want_hi { 2 } else { 0 } + if want_ultra { 1 } else { 0 };
    if count == 1 {
        let mid = run_band_rms(ffmpeg, file, ss, dur, "firequalizer=delay=0.04:gain_entry='entry(0,-120);entry(900,-120);entry(1000,0);entry(8000,0);entry(8200,-120)'");
        return (mid, None, None, None);
    }
    let mut fc = format!("[0:a]asplit={count}");
    let mut labels = vec!["[b0]"];
    if want_hi {
        labels.push("[b1]");
        labels.push("[b2]");
    }
    if want_ultra {
        labels.push("[b3]");
    }
    for l in &labels {
        fc.push_str(l);
    }
    fc.push_str(";[b0]firequalizer=delay=0.04:gain_entry='entry(0,-120);entry(900,-120);entry(1000,0);entry(8000,0);entry(8200,-120)',astats=metadata=0:reset=0[o0]");
    if want_hi {
        fc.push_str(";[b1]firequalizer=delay=0.04:gain_entry='entry(0,-120);entry(16000,-120);entry(16600,0);entry(20500,0);entry(21000,-120)',astats=metadata=0:reset=0[o1]");
        fc.push_str(";[b2]firequalizer=delay=0.05:gain_entry='entry(0,-120);entry(19700,-120);entry(20200,0);entry(21700,0);entry(21950,-120)',astats=metadata=0:reset=0[o2]");
    }
    if want_ultra {
        fc.push_str(";[b3]firequalizer=delay=0.04:gain_entry='entry(0,-120);entry(22600,-120);entry(23400,0);entry(46000,0)',astats=metadata=0:reset=0[o3]");
    }
    let mut cmd = Command::new(ffmpeg);
    cmd.args(["-hide_banner", "-nostats"]);
    if ss > 0.0 {
        cmd.args(["-ss", &format!("{ss:.2}")]);
    }
    cmd.args(["-t", &format!("{dur:.2}"), "-i", file, "-vn", "-filter_complex", &fc]);
    cmd.args(["-map", "[o0]"]);
    if want_hi {
        cmd.args(["-map", "[o1]", "-map", "[o2]"]);
    }
    if want_ultra {
        cmd.args(["-map", "[o3]"]);
    }
    cmd.args(["-f", "null", "-"]);
    if let Some((_, err)) = run_with_timeout(&mut cmd, Duration::from_secs(24)) {
        let mut vals: Vec<f64> = RMS
            .captures_iter(&err)
            .filter_map(|c| {
                let s = c[1].trim();
                if s == "-inf" { Some(-120.0) } else { s.parse::<f64>().ok().map(|v| util::py_round_n(v, 1)) }
            })
            .collect();
        // FFmpeg prints Overall RMS for each filter instance in order; if counts match, use single-pass results.
        if vals.len() >= count {
            let tail = vals.split_off(vals.len() - count);
            let mid = tail.first().copied();
            let hi16 = if want_hi { tail.get(1).copied() } else { None };
            let hi19 = if want_hi { tail.get(2).copied() } else { None };
            let ultra = if want_ultra { tail.get(3).copied() } else { None };
            return (mid, hi16, hi19, ultra);
        }
    }
    // Safe fallback to sequential per-band runs if FFmpeg output layout differs.
    let mid = run_band_rms(ffmpeg, file, ss, dur, "firequalizer=delay=0.04:gain_entry='entry(0,-120);entry(900,-120);entry(1000,0);entry(8000,0);entry(8200,-120)'");
    let hi16 = if want_hi { run_band_rms(ffmpeg, file, ss, dur, "firequalizer=delay=0.04:gain_entry='entry(0,-120);entry(16000,-120);entry(16600,0);entry(20500,0);entry(21000,-120)'") } else { None };
    let hi19 = if want_hi { run_band_rms(ffmpeg, file, ss, dur, "firequalizer=delay=0.05:gain_entry='entry(0,-120);entry(19700,-120);entry(20200,0);entry(21700,0);entry(21950,-120)'") } else { None };
    let ultra = if want_ultra { run_band_rms(ffmpeg, file, ss, dur, "firequalizer=delay=0.04:gain_entry='entry(0,-120);entry(22600,-120);entry(23400,0);entry(46000,0)'") } else { None };
    (mid, hi16, hi19, ultra)
}

/// Fast FFmpeg true-lossless spectral bandwidth + full-track EBU R128 loudness / DR analyzer.
pub fn analyze_audio_integrity(file_path: &str, sample_rate: i64, bit_depth: i64, duration: f64, audio_format: &str) -> Map<String, Value> {
    let mut out = Map::new();
    let Some(ffmpeg) = which("ffmpeg") else { return out };
    if file_path.is_empty() || !Path::new(file_path).is_file() {
        return out;
    }
    let (mut sr, mut bd, mut dur_total) = (sample_rate, bit_depth, duration);
    let mut fmt = if audio_format.is_empty() { ext_of(file_path).trim_start_matches('.').to_uppercase() } else { audio_format.to_uppercase() };
    if let Some(ffprobe) = which("ffprobe") {
        if sr <= 0 || dur_total <= 0.0 {
            let mut cmd = Command::new(ffprobe);
            cmd.args([
                "-v", "error", "-select_streams", "a:0", "-show_entries", "stream=sample_rate,bits_per_raw_sample,duration,codec_name",
                "-of", "default=noprint_wrappers=1", file_path,
            ]);
            if let Some((stdout, _)) = run_with_timeout(&mut cmd, Duration::from_secs(10)) {
                for line in stdout.lines() {
                    let Some((k, v)) = line.split_once('=') else { continue };
                    let v = v.trim();
                    let digits = !v.is_empty() && v.chars().all(|c| c.is_ascii_digit());
                    match k {
                        "sample_rate" if digits && sr <= 0 => sr = v.parse().unwrap_or(0),
                        "bits_per_raw_sample" if digits && bd <= 0 => bd = v.parse().unwrap_or(0),
                        "duration" if dur_total <= 0.0 => dur_total = v.parse().unwrap_or(dur_total),
                        "codec_name" if !v.is_empty() && audio_format.is_empty() => fmt = v.to_uppercase(),
                        _ => {}
                    }
                }
            }
        }
    }
    let mut slice = if dur_total > 0.0 { dur_total.min(14.0) } else { 14.0 };
    if slice < 1.0 {
        slice = 14.0;
    }
    let ss = if dur_total > 20.0 { (dur_total * 0.30).min(dur_total - slice - 1.0).max(0.0) } else { 0.0 };
    let (mut lufs, mut lra, mut true_peak) = (None, None, None);
    {
        // Measure full-track EBU R128 loudness & true peak (capped at 15 min) so dynamic
        // classical tracks get accurate ReplayGain instead of a 14s sample estimate.
        let mut cmd = Command::new(&ffmpeg);
        cmd.args(["-hide_banner", "-nostats", "-t", "900", "-i", file_path, "-vn", "-af", "ebur128=peak=true", "-f", "null", "-"]);
        if let Some((_, err)) = run_with_timeout(&mut cmd, Duration::from_secs(45)) {
            let grab = |re: &Regex| re.captures(&err).and_then(|c| c[1].parse::<f64>().ok()).map(|v| util::py_round_n(v, 1));
            lufs = grab(&LUFS_I);
            lra = grab(&LRA);
            true_peak = grab(&TRUE_PEAK);
        }
    }
    let (mid, hi16, hi19, ultra) = run_bands_rms_single_pass(&ffmpeg, file_path, ss, slice, sr);
    let lossless_fmt = ["FLAC", "ALAC", "WAV", "DSD", "DSF", "DFF", "APE", "WV", "AIFF", "PCM"].contains(&fmt.as_str())
        || fmt.contains("FLAC")
        || fmt.contains("ALAC")
        || fmt.contains("DSD");
    let (verdict, label, cutoff): (&str, String, f64);
    if !lossless_fmt {
        verdict = "lossy";
        label = format!("有损格式 ({fmt})");
        cutoff = if hi16.map(|v| v > -78.0).unwrap_or(false) { 16.0 } else { 15.0 };
    } else if mid.map(|m| m < -48.0).unwrap_or(true) {
        verdict = "soft_natural";
        label = "柔音自然滚降".into();
        cutoff = if sr > 0 { util::py_round_n((sr as f64 / 2000.0).min(20.0), 1) } else { 16.0 };
    } else if sr >= 88200 {
        let m = mid.unwrap();
        let ultra_drop = match (hi16, ultra) {
            (Some(h), Some(u)) => h - u,
            _ => 0.0,
        };
        let has_ultra = ultra.map(|u| u > -76.0 && (u - m) > -42.0).unwrap_or(false) && ultra_drop < 20.0;
        let has_cd = hi16.map(|h| h > -74.0 && (h - m) > -46.0).unwrap_or(false);
        if has_ultra {
            verdict = "hires_verified";
            label = "Hi-Res 真母带".into();
            cutoff = util::py_round_n((sr as f64 / 2000.0).min(44.0), 1);
        } else if has_cd {
            verdict = "upsampled_hires";
            label = "疑似 CD 升频".into();
            cutoff = if hi19.map(|v| v > -78.0).unwrap_or(false) { 21.0 } else { 19.0 };
        } else {
            verdict = "suspect_lossy";
            label = "疑似有损转制".into();
            cutoff = 15.5;
        }
    } else {
        let m = mid.unwrap();
        let drop = match (hi16, hi19) {
            (Some(a), Some(b)) => a - b,
            _ => 0.0,
        };
        let has_hi19 = hi19.map(|h| h > -74.0 && (h - m) > -42.0).unwrap_or(false) && drop < 14.0;
        let has_hi16 = hi16.map(|h| h > -72.0 && (h - m) > -42.0).unwrap_or(false);
        if has_hi19 {
            verdict = "cd_verified";
            label = "CD 真无损".into();
            cutoff = 21.5;
        } else if m > -38.0 && (hi16.map(|h| h < -76.0).unwrap_or(false) || (hi19.is_some() && drop >= 14.0)) {
            verdict = "suspect_lossy";
            label = "疑似有损转制".into();
            cutoff = if hi16.map(|h| h > -68.0).unwrap_or(false) { 16.5 } else { 15.0 };
        } else if has_hi16 {
            verdict = "cd_verified";
            label = "CD 真无损".into();
            cutoff = 19.0;
        } else {
            verdict = "soft_natural";
            label = "柔音自然滚降".into();
            cutoff = 16.5;
        }
    }
    if let Some(l) = lufs.filter(|l| *l > -60.0) {
        out.insert("lufs".into(), jf(l));
        out.insert("rgTrackGain".into(), jf(util::py_round_n((-18.0 - l).clamp(-18.0, 12.0), 2)));
    }
    if let Some(tp) = true_peak {
        out.insert("truePeakDb".into(), jf(tp));
        out.insert("rgTrackPeak".into(), jf(util::py_round_n(10f64.powf(tp / 20.0).min(2.0), 4)));
    }
    let mut dr = None;
    if let (Some(tp), Some(l)) = (true_peak, lufs.filter(|l| *l > -60.0)) {
        dr = Some(util::py_round_n(((tp - l) * 0.85).clamp(1.0, 25.0), 1));
    } else if let Some(r) = lra {
        dr = Some(r);
    }
    if let Some(d) = dr {
        out.insert("dr".into(), jf(d));
    }
    let opt = |v: Option<f64>| v.map(jf).unwrap_or(Value::Null);
    out.insert(
        "losslessCheck".into(),
        json!({
            "verdict": verdict, "label": label, "cutoffKhz": jf(cutoff), "midDb": opt(mid), "hi16Db": opt(hi16),
            "hi19Db": opt(hi19), "ultraDb": opt(ultra), "lufs": opt(lufs), "lra": opt(lra), "truePeakDb": opt(true_peak),
            "dr": opt(dr), "sampleRate": sr, "bitDepth": bd, "checkedAt": util::now_secs(),
        }),
    );
    out
}

/// Bucket raw mono 16-bit PCM samples into `bins` normalized waveform bar heights `[8..=100]`.
pub fn compute_waveform_bins(samples: &[i16], bins: usize) -> Vec<u8> {
    let bins = bins.clamp(16, 400);
    if samples.is_empty() {
        return vec![];
    }
    let total = samples.len();
    let mut raw = Vec::with_capacity(bins);
    let mut max_val = 0.0f64;
    for i in 0..bins {
        let s0 = (i * total) / bins;
        let s1 = (((i + 1) * total) / bins).max(s0 + 1).min(total);
        let mut sum_sq = 0.0f64;
        let mut peak = 0.0f64;
        for &s in &samples[s0..s1] {
            let v = (s as f64 / 32768.0).abs();
            sum_sq += v * v;
            if v > peak {
                peak = v;
            }
        }
        let n = (s1 - s0).max(1) as f64;
        let rms = (sum_sq / n).sqrt();
        // Blend RMS and peak so classical dynamics remain sculpted and legible.
        let val = rms * 0.68 + peak * 0.32;
        if val > max_val {
            max_val = val;
        }
        raw.push(val);
    }
    let scale = if max_val > 1e-5 { max_val } else { 1.0 };
    raw.into_iter()
        .map(|v| {
            let norm = (v / scale).clamp(0.0, 1.0).powf(0.76);
            (8.0 + norm * 92.0).round().clamp(8.0, 100.0) as u8
        })
        .collect()
}

/// Compute TT-style Dynamic Range (DR) in dB from mono 16-bit PCM samples.
/// Splits into 3-second windows, takes the 2nd-highest window peak against the RMS
/// of the top 20% loudest windows, returning a value rounded to 1 decimal place.
pub fn compute_dynamic_range(samples: &[i16], sample_rate: usize) -> Option<f64> {
    let sr = sample_rate.max(1000);
    let block_len = sr * 3;
    if samples.len() < sr * 2 {
        return None;
    }
    let mut blocks: Vec<(f64, f64)> = Vec::new();
    for chunk in samples.chunks(block_len) {
        if chunk.len() < sr {
            continue;
        }
        let mut sum_sq = 0.0f64;
        let mut peak = 0.0f64;
        for &s in chunk {
            let v = (s as f64 / 32768.0).abs();
            sum_sq += v * v;
            if v > peak {
                peak = v;
            }
        }
        let rms = (sum_sq / chunk.len() as f64).sqrt();
        if rms > 1e-4 && peak > 1e-4 {
            blocks.push((rms, peak));
        }
    }
    if blocks.is_empty() {
        return None;
    }
    let mut rms_sorted: Vec<f64> = blocks.iter().map(|b| b.0).collect();
    rms_sorted.sort_by(|a, b| b.partial_cmp(a).unwrap_or(std::cmp::Ordering::Equal));
    let top_n = ((rms_sorted.len() as f64 * 0.20).ceil() as usize).max(1);
    let top_rms = (rms_sorted[..top_n].iter().map(|r| r * r).sum::<f64>() / top_n as f64).sqrt();
    if top_rms <= 1e-6 {
        return None;
    }
    let mut peaks_sorted: Vec<f64> = blocks.iter().map(|b| b.1).collect();
    peaks_sorted.sort_by(|a, b| b.partial_cmp(a).unwrap_or(std::cmp::Ordering::Equal));
    let ref_peak = if peaks_sorted.len() >= 2 { peaks_sorted[1] } else { peaks_sorted[0] };
    if ref_peak <= top_rms {
        return Some(1.0);
    }
    let dr = 20.0 * (ref_peak / top_rms).log10();
    Some(util::py_round_n(dr.clamp(1.0, 28.0), 1))
}

/// Extract BOTH a Roon-style waveform envelope AND TT-style Dynamic Range (DR)
/// in a single fast FFmpeg decode pass (mono 8kHz s16le, ~80–150ms per track).
pub fn analyze_waveform_and_dr(file_path: &str, bins: usize) -> Option<(Vec<u8>, Option<f64>)> {
    let ffmpeg = which("ffmpeg")?;
    let out = Command::new(ffmpeg)
        .args(["-v", "error", "-nostdin", "-i", file_path, "-vn", "-ac", "1", "-ar", "8000", "-f", "s16le", "-"])
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .output()
        .ok()?;
    if !out.status.success() || out.stdout.len() < 4 {
        return None;
    }
    let bytes = &out.stdout;
    let n_samples = bytes.len() / 2;
    let mut samples = Vec::with_capacity(n_samples);
    for chunk in bytes.chunks_exact(2) {
        samples.push(i16::from_le_bytes([chunk[0], chunk[1]]));
    }
    let peaks = compute_waveform_bins(&samples, bins);
    if peaks.is_empty() {
        return None;
    }
    let dr = compute_dynamic_range(&samples, 8000);
    Some((peaks, dr))
}

/// Extract a Roon-style waveform envelope via FFmpeg (reuses single-pass analyzer).
pub fn extract_waveform_peaks(file_path: &str, bins: usize) -> Option<Vec<u8>> {
    analyze_waveform_and_dr(file_path, bins).map(|(p, _)| p)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn spec_and_paths() {
        assert_eq!(format_audio_spec("FLAC", 96000, 24, 0, true).1, "24-bit/96kHz");
        assert_eq!(format_audio_spec("FLAC", 44100, 16, 0, true).2, "FLAC · 16-bit / 44.1 kHz");
        assert_eq!(format_audio_spec("DSD", 2822400, 1, 0, true).0, "DSD64");
        let m = parse_path_heuristics("Artist/Album (1999)/CD2/03 - Song_ Live.flac", "03 - Song_ Live.flac", false);
        assert_eq!(m["title"], "Song: Live");
        assert_eq!(m["discNumber"], 2);
        assert_eq!(m["trackNumber"], 3);
        assert_eq!(m["year"], "1999");
        assert_eq!(ext_of("a.b.FLAC"), ".flac");
        assert_eq!(ext_of(".hidden"), "");
    }

    #[test]
    fn dsf_tags_at_end_of_file() {
        let mut head = vec![0u8; 92];
        head[..4].copy_from_slice(b"DSD ");
        head[4..12].copy_from_slice(&28u64.to_le_bytes());
        head[20..28].copy_from_slice(&5000u64.to_le_bytes());
        head[28..32].copy_from_slice(b"fmt ");
        assert_eq!(dsf_metadata_offset(&head, 6000), Some(5000));
        assert_eq!(dsf_metadata_offset(&head, 4000), None);
        // ID3v2.3 with one TIT2 frame
        let text = "Clair de lune".as_bytes();
        let mut frame = b"TIT2".to_vec();
        frame.extend_from_slice(&((text.len() + 1) as u32).to_be_bytes());
        frame.extend_from_slice(&[0, 0, 0]);
        frame.extend_from_slice(text);
        let mut tag = b"ID3\x03\x00\x00".to_vec();
        let n = frame.len() as u32;
        tag.extend_from_slice(&[((n >> 21) & 0x7f) as u8, ((n >> 14) & 0x7f) as u8, ((n >> 7) & 0x7f) as u8, (n & 0x7f) as u8]);
        tag.extend_from_slice(&frame);
        let mut probed = Map::new();
        probed.insert("audioFormat".into(), json!("DSD64"));
        merge_dsf_tail(&mut probed, &tag);
        assert_eq!(probed["title"], "Clair de lune");
        assert_eq!(probed["audioFormat"], "DSD64");
        assert_eq!(probed["dsfTags"], 1);
    }

    #[test]
    fn id3_front_cover() {
        let picture = |kind: u8, image: &[u8]| {
            let mut body = vec![0u8];
            body.extend_from_slice(b"image/jpeg\0");
            body.push(kind);
            body.extend_from_slice(b"desc\0");
            body.extend_from_slice(image);
            let mut frame = b"APIC".to_vec();
            frame.extend_from_slice(&(body.len() as u32).to_be_bytes());
            frame.extend_from_slice(&[0, 0]);
            frame.extend_from_slice(&body);
            frame
        };
        let mut frames = picture(4, b"back");
        frames.extend(picture(3, b"front"));
        let mut tag = b"ID3\x03\x00\x00".to_vec();
        let n = frames.len() as u32;
        tag.extend_from_slice(&[((n >> 21) & 0x7f) as u8, ((n >> 14) & 0x7f) as u8, ((n >> 7) & 0x7f) as u8, (n & 0x7f) as u8]);
        tag.extend_from_slice(&frames);
        assert_eq!(extract_id3_picture(&tag).as_deref(), Some(&b"front"[..]));
        assert_eq!(extract_id3_picture(&tag[..tag.len() - 20]).as_deref(), Some(&b"back"[..]));
        assert_eq!(extract_id3_picture(b"fLaC0000000000"), None);
    }

    #[test]
    fn waveform_bins_normalize_and_preserve_dynamics() {
        let mut pcm = vec![0i16; 4000];
        for s in pcm[0..2000].iter_mut() {
            *s = 3000;
        }
        for s in pcm[2000..4000].iter_mut() {
            *s = 28000;
        }
        let bins = compute_waveform_bins(&pcm, 40);
        assert_eq!(bins.len(), 40);
        assert!(bins[0] >= 8 && bins[0] < 60);
        assert!(bins[39] >= 95 && bins[39] <= 100);
    }

    #[test]
    fn dynamic_range_distinguishes_brickwalled_from_dynamic() {
        // 12 seconds at 8kHz: brickwalled constant square wave -> DR ~ 1
        let loud = vec![24000i16; 8000 * 12];
        let dr_loud = compute_dynamic_range(&loud, 8000).unwrap();
        assert!(dr_loud <= 3.0, "expected low DR, got {dr_loud}");

        // 12 seconds at 8kHz: mostly quiet with sharp musical transients -> DR >= 10
        let mut dyn_pcm = vec![1800i16; 8000 * 12];
        for sec in 0..12 {
            let base = sec * 8000;
            for k in 0..80 {
                dyn_pcm[base + k] = 28000;
            }
        }
        let dr_dyn = compute_dynamic_range(&dyn_pcm, 8000).unwrap();
        assert!(dr_dyn >= 10.0, "expected high DR, got {dr_dyn}");
    }
}
