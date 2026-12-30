//! CUE sheet parser (WAV+CUE / FLAC+CUE / APE+CUE / WV+CUE) with automatic CJK encoding
//! detection (UTF-8 / UTF-16 / GB18030 / Big5 / Shift-JIS) and audio image matching.

use crate::probe;
use crate::sources::drivers::DirEntry;
use crate::util;
use serde_json::{json, Map, Value};

#[derive(Debug, Clone)]
pub struct CueTrack {
    pub number: u32,
    pub title: String,
    pub performer: String,
    pub composer: String,
    pub file_name: String,
    pub start_sec: f64,
    /// `None` for the last track of a FILE block until the image duration is probed.
    pub end_sec: Option<f64>,
    pub rg_track_gain: Option<f64>,
    pub rg_track_peak: Option<f64>,
}

#[derive(Debug, Clone, Default)]
pub struct CueSheet {
    pub title: String,
    pub performer: String,
    pub composer: String,
    pub date: String,
    pub genre: String,
    pub disc_number: i64,
    pub rg_album_gain: Option<f64>,
    pub rg_album_peak: Option<f64>,
    pub tracks: Vec<CueTrack>,
}

fn cjk_decode_score(s: &str, is_sjis: bool) -> i64 {
    let mut score = 0i64;
    let mut kana = 0i64;
    let mut non_ascii = 0i64;
    for ch in s.chars() {
        if ch == '\u{FFFD}' {
            score -= 50;
            continue;
        }
        if ch.is_ascii() {
            continue;
        }
        non_ascii += 1;
        let cp = ch as u32;
        if (0x3040..=0x309F).contains(&cp) || (0x30A0..=0x30FF).contains(&cp) {
            kana += 1;
            score += if is_sjis { 8 } else { 2 };
        } else if (0x4E00..=0x9FFF).contains(&cp) {
            // Common CJK Unified Ideographs
            score += 3;
        } else if (0x3000..=0x303F).contains(&cp) || (0xFF00..=0xFF5E).contains(&cp) {
            // Fullwidth punctuation / CJK symbols
            score += 2;
        } else if (0xFF61..=0xFF9F).contains(&cp) {
            // Halfwidth katakana: rare in genuine CUE text, very common in GB/Big5 misdecoded as Shift-JIS
            score -= 4;
        } else if (0xE000..=0xF8FF).contains(&cp) || (0x3400..=0x4DBF).contains(&cp) {
            // Private Use Area or CJK Extension A (frequently produced by wrong CJK decoding)
            score -= 6;
        } else {
            // Cyrillic/Greek/Box-drawing/rare Latin often produced when Big5/Shift-JIS is decoded as GB18030
            score -= 5;
        }
    }
    if is_sjis && non_ascii > 0 && kana == 0 {
        // Without any hiragana/katakana, Shift-JIS should not beat GB18030/Big5 on pure Han text
        score -= 4;
    }
    score
}

/// Decode raw CUE bytes to UTF-8 text, handling UTF-8 BOM, UTF-16 LE/BE BOM, strict UTF-8,
/// and disambiguating GB18030 / Big5 / Shift-JIS when non-UTF-8 CJK bytes are present.
pub fn decode_cue_bytes(bytes: &[u8]) -> String {
    if bytes.starts_with(&[0xEF, 0xBB, 0xBF]) {
        return String::from_utf8_lossy(&bytes[3..]).into_owned();
    }
    if bytes.starts_with(&[0xFF, 0xFE]) {
        let (s, _, _) = encoding_rs::UTF_16LE.decode(&bytes[2..]);
        return s.into_owned();
    }
    if bytes.starts_with(&[0xFE, 0xFF]) {
        let (s, _, _) = encoding_rs::UTF_16BE.decode(&bytes[2..]);
        return s.into_owned();
    }
    if let Ok(s) = std::str::from_utf8(bytes) {
        return s.to_string();
    }
    let (gb, _, gb_err) = encoding_rs::GB18030.decode(bytes);
    let (big5, _, big5_err) = encoding_rs::BIG5.decode(bytes);
    let (sjis, _, sjis_err) = encoding_rs::SHIFT_JIS.decode(bytes);
    let mut best: Option<(i64, String)> = None;
    for (text, had_err, is_sjis, bias) in [
        (&gb, gb_err, false, 1i64), // Slight tie-breaker in favor of GB18030 for Simplified CUE rips
        (&big5, big5_err, false, 0i64),
        (&sjis, sjis_err, true, 0i64),
    ] {
        let sc = cjk_decode_score(text, is_sjis) + bias - if had_err { 200 } else { 0 };
        if best.as_ref().is_none_or(|(b, _)| sc > *b) {
            best = Some((sc, text.clone().into_owned()));
        }
    }
    best.map(|(_, s)| s).unwrap_or_else(|| gb.into_owned())
}

/// Parse a `MM:SS:FF` (75 CD frames/sec) timestamp into seconds.
pub fn parse_cue_time(raw: &str) -> Option<f64> {
    let parts: Vec<&str> = raw.trim().split(':').collect();
    if parts.len() != 3 {
        return None;
    }
    let mm: f64 = parts[0].parse().ok()?;
    let ss: f64 = parts[1].parse().ok()?;
    let ff: f64 = parts[2].parse().ok()?;
    if mm < 0.0 || ss < 0.0 || ff < 0.0 {
        return None;
    }
    Some(mm * 60.0 + ss + ff / 75.0)
}

fn unquote(s: &str) -> String {
    let t = s.trim();
    if t.len() >= 2 && t.starts_with('"') && t.ends_with('"') {
        t[1..t.len() - 1].replace("\\\"", "\"").trim().to_string()
    } else {
        t.to_string()
    }
}

/// Parse the argument of `FILE "name" WAVE` or `FILE name.wav WAVE`.
fn parse_file_arg(rest: &str) -> String {
    let t = rest.trim();
    if let Some(after_open) = t.strip_prefix('"') {
        if let Some(end) = after_open.rfind('"') {
            return after_open[..end].trim().to_string();
        }
    }
    // Unquoted: strip trailing type keyword (WAVE/MP3/AIFF/BINARY/MOTOROLA/FLAC)
    match t.rsplit_once(char::is_whitespace) {
        Some((name, _kind)) => name.trim().to_string(),
        None => t.to_string(),
    }
}

fn extract_year(raw: &str) -> String {
    let t = unquote(raw);
    for tok in t.split(|c: char| !c.is_ascii_digit()) {
        if tok.len() == 4 {
            if let Ok(y) = tok.parse::<i32>() {
                if (1900..=2099).contains(&y) {
                    return tok.to_string();
                }
            }
        }
    }
    t
}

/// Parse a CUE sheet from raw bytes.
pub fn parse_cue_bytes(bytes: &[u8]) -> CueSheet {
    let text = decode_cue_bytes(bytes);
    parse_cue_text(&text)
}

pub fn parse_cue_text(text: &str) -> CueSheet {
    let mut sheet = CueSheet::default();
    let mut current_file = String::new();

    #[derive(Clone)]
    struct RawTrack {
        number: u32,
        is_audio: bool,
        title: String,
        performer: String,
        composer: String,
        file_name: String,
        index01: Option<f64>,
        index00: Option<f64>,
        rg_track_gain: Option<f64>,
        rg_track_peak: Option<f64>,
    }

    let parse_cue_db = |raw: &str| -> Option<f64> {
        let s = unquote(raw);
        let tok = s.split_whitespace().next()?;
        tok.trim_end_matches("dB").trim_end_matches("db").trim_end_matches("DB").parse::<f64>().ok()
    };

    let mut raw_tracks: Vec<RawTrack> = Vec::new();

    for raw_line in text.lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        let (kw_raw, rest) = match line.split_once(char::is_whitespace) {
            Some((k, r)) => (k, r.trim()),
            None => (line, ""),
        };
        let kw = kw_raw.to_ascii_uppercase();
        match kw.as_str() {
            "REM" => {
                let (sub_raw, val) = match rest.split_once(char::is_whitespace) {
                    Some((k, v)) => (k, v.trim()),
                    None => continue,
                };
                match sub_raw.to_ascii_uppercase().as_str() {
                    "DATE" => {
                        if sheet.date.is_empty() {
                            sheet.date = extract_year(val);
                        }
                    }
                    "GENRE" => {
                        if sheet.genre.is_empty() {
                            sheet.genre = unquote(val);
                        }
                    }
                    "DISCNUMBER" => {
                        if sheet.disc_number == 0 {
                            sheet.disc_number = unquote(val).parse::<i64>().unwrap_or(0).max(0);
                        }
                    }
                    "COMPOSER" => {
                        let c = unquote(val);
                        if let Some(tr) = raw_tracks.last_mut() {
                            if tr.composer.is_empty() {
                                tr.composer = c;
                            }
                        } else if sheet.composer.is_empty() {
                            sheet.composer = c;
                        }
                    }
                    "REPLAYGAIN_ALBUM_GAIN" => {
                        if sheet.rg_album_gain.is_none() {
                            sheet.rg_album_gain = parse_cue_db(val);
                        }
                    }
                    "REPLAYGAIN_ALBUM_PEAK" => {
                        if sheet.rg_album_peak.is_none() {
                            sheet.rg_album_peak = parse_cue_db(val).filter(|v| *v > 0.0);
                        }
                    }
                    "REPLAYGAIN_TRACK_GAIN" => {
                        if let Some(tr) = raw_tracks.last_mut() {
                            if tr.rg_track_gain.is_none() {
                                tr.rg_track_gain = parse_cue_db(val);
                            }
                        }
                    }
                    "REPLAYGAIN_TRACK_PEAK" => {
                        if let Some(tr) = raw_tracks.last_mut() {
                            if tr.rg_track_peak.is_none() {
                                tr.rg_track_peak = parse_cue_db(val).filter(|v| *v > 0.0);
                            }
                        }
                    }
                    _ => {}
                }
            }
            "SONGWRITER" => {
                let c = unquote(rest);
                if let Some(tr) = raw_tracks.last_mut() {
                    if tr.composer.is_empty() {
                        tr.composer = c;
                    }
                } else if sheet.composer.is_empty() {
                    sheet.composer = c;
                }
            }
            "FILE" => {
                let fname = parse_file_arg(rest);
                if !fname.is_empty() {
                    current_file = fname;
                }
            }
            "TRACK" => {
                let mut parts = rest.split_whitespace();
                let num = parts.next().and_then(|s| s.parse::<u32>().ok()).unwrap_or(0);
                let kind = parts.next().unwrap_or("AUDIO").to_ascii_uppercase();
                raw_tracks.push(RawTrack {
                    number: num,
                    is_audio: kind == "AUDIO",
                    title: String::new(),
                    performer: String::new(),
                    composer: String::new(),
                    file_name: current_file.clone(),
                    index01: None,
                    index00: None,
                    rg_track_gain: None,
                    rg_track_peak: None,
                });
            }
            "TITLE" => {
                let val = unquote(rest);
                if let Some(tr) = raw_tracks.last_mut() {
                    if tr.title.is_empty() {
                        tr.title = val;
                    }
                } else if sheet.title.is_empty() {
                    sheet.title = val;
                }
            }
            "PERFORMER" => {
                let val = unquote(rest);
                if let Some(tr) = raw_tracks.last_mut() {
                    if tr.performer.is_empty() {
                        tr.performer = val;
                    }
                } else if sheet.performer.is_empty() {
                    sheet.performer = val;
                }
            }
            "INDEX" => {
                if let Some(tr) = raw_tracks.last_mut() {
                    let mut parts = rest.split_whitespace();
                    let idx_num = parts.next().unwrap_or("");
                    let ts = parts.next().and_then(parse_cue_time);
                    if let Some(secs) = ts {
                        match idx_num {
                            "01" | "1" => tr.index01 = Some(secs),
                            "00" | "0" => tr.index00 = Some(secs),
                            _ => {}
                        }
                    }
                }
            }
            _ => {}
        }
    }

    let audio_tracks: Vec<RawTrack> = raw_tracks
        .into_iter()
        .filter(|t| t.is_audio && (t.index01.is_some() || t.index00.is_some()) && !t.file_name.is_empty())
        .collect();

    for (i, tr) in audio_tracks.iter().enumerate() {
        let start = tr.index01.or(tr.index00).unwrap_or(0.0);
        let end = audio_tracks.get(i + 1).and_then(|next| {
            if next.file_name.eq_ignore_ascii_case(&tr.file_name) {
                let next_start = next.index01.or(next.index00)?;
                (next_start > start).then_some(next_start)
            } else {
                None
            }
        });
        let num = if tr.number > 0 { tr.number } else { (i + 1) as u32 };
        let title = if tr.title.is_empty() { format!("Track {num:02}") } else { tr.title.clone() };
        let performer = if tr.performer.is_empty() { sheet.performer.clone() } else { tr.performer.clone() };
        let composer = if tr.composer.is_empty() { sheet.composer.clone() } else { tr.composer.clone() };
        sheet.tracks.push(CueTrack {
            number: num,
            title,
            performer,
            composer,
            file_name: tr.file_name.clone(),
            start_sec: start,
            end_sec: end,
            rg_track_gain: tr.rg_track_gain,
            rg_track_peak: tr.rg_track_peak,
        });
    }

    sheet
}

/// Match a CUE `FILE "..."` target against the audio files present in the same directory.
///
/// Strategy:
/// 1. Exact case-insensitive filename match (after normalizing path separators / basename).
/// 2. Same filename stem with another lossless/audio extension (handles `.wav` CUE pointing at re-encoded `.flac`/`.ape`/`.wv`).
/// 3. If the CUE references only one FILE and the directory has only one audio file, match it automatically.
pub fn resolve_cue_file<'a>(
    cue_file_ref: &str,
    cue_stem: &str,
    single_file_cue: bool,
    audio_in_dir: &'a [DirEntry],
) -> Option<&'a DirEntry> {
    let base = cue_file_ref.replace('\\', "/");
    let base = base.rsplit('/').next().unwrap_or(&base).trim();
    if base.is_empty() {
        return None;
    }
    let base_low = base.to_lowercase();
    // 1. Exact case-insensitive filename match
    if let Some(hit) = audio_in_dir.iter().find(|e| e.name.to_lowercase() == base_low) {
        return Some(hit);
    }
    // 2. Same stem with another audio extension (e.g. CUE says .wav, file is .flac/.ape/.wv)
    let ref_stem = probe::stem_of(base).to_lowercase();
    if !ref_stem.is_empty() {
        if let Some(hit) = audio_in_dir.iter().find(|e| probe::stem_of(&e.name).to_lowercase() == ref_stem) {
            return Some(hit);
        }
    }
    // 3. Match by CUE file's own stem (e.g. `Album.cue` + `Album.flac`)
    let cue_stem_low = cue_stem.to_lowercase();
    if !cue_stem_low.is_empty() {
        if let Some(hit) = audio_in_dir.iter().find(|e| probe::stem_of(&e.name).to_lowercase() == cue_stem_low) {
            return Some(hit);
        }
    }
    // 4. Single-image folder fallback: 1 FILE in CUE and 1 audio file in directory
    if single_file_cue && audio_in_dir.len() == 1 {
        return audio_in_dir.first();
    }
    None
}

/// Build the metadata map for one virtual CUE track, preserving audio spec defaults from the image file.
pub fn build_cue_track_meta(
    sheet: &CueSheet,
    track: &CueTrack,
    cue_rel_path: &str,
    audio_entry: &DirEntry,
    is_classical: bool,
    has_lrc: bool,
) -> Map<String, Value> {
    let mut base = probe::parse_path_heuristics(&audio_entry.rel_path, &audio_entry.name, is_classical);
    base.insert("title".into(), json!(track.title));
    if !track.performer.is_empty() {
        base.insert("artist".into(), json!(track.performer));
    }
    if !sheet.performer.is_empty() {
        base.insert("albumArtist".into(), json!(sheet.performer));
    }
    if !sheet.title.is_empty() {
        base.insert("album".into(), json!(sheet.title));
    }
    if !track.composer.is_empty() {
        base.insert("composer".into(), json!(track.composer));
    }
    if !sheet.date.is_empty() {
        base.insert("year".into(), json!(sheet.date));
    }
    if !sheet.genre.is_empty() {
        base.insert("genre".into(), json!(sheet.genre));
    }
    base.insert("trackNumber".into(), json!(track.number as i64));
    if sheet.disc_number > 0 {
        base.insert("discNumber".into(), json!(sheet.disc_number));
    }
    base.insert("cueSheet".into(), json!(cue_rel_path));
    base.insert("cueTrack".into(), json!(track.number as i64));
    base.insert("cueStart".into(), util::jf((track.start_sec * 1000.0).round() / 1000.0));
    if let Some(end) = track.end_sec {
        base.insert("cueEnd".into(), util::jf((end * 1000.0).round() / 1000.0));
        let dur = (end - track.start_sec).round().max(1.0) as i64;
        base.insert("duration".into(), json!(dur));
    } else {
        base.insert("duration".into(), json!(0));
    }
    base.insert("classical".into(), json!(is_classical as i64));
    base.insert("lyrics".into(), json!(if has_lrc { "synced" } else { "none" }));
    if let Some(v) = track.rg_track_gain {
        base.insert("rgTrackGain".into(), util::jf(v));
    }
    if let Some(v) = track.rg_track_peak {
        base.insert("rgTrackPeak".into(), util::jf(v));
    }
    if let Some(v) = sheet.rg_album_gain {
        base.insert("rgAlbumGain".into(), util::jf(v));
    }
    if let Some(v) = sheet.rg_album_peak {
        base.insert("rgAlbumPeak".into(), util::jf(v));
    }
    base
}

/// Merge probed audio technical specs from the underlying image file into a CUE virtual track's
/// metadata without overwriting its CUE title/artist/album/trackNumber. Also computes the final
/// track's duration and `cueEnd` from the image's total duration.
pub fn merge_image_probe_into_cue_track(meta: &mut Map<String, Value>, probed: &Map<String, Value>) {
    for k in ["audioFormat", "audioBadge", "audioSummary", "sampleRate", "bitDepth", "bitrate", "lossless"] {
        if let Some(v) = probed.get(k) {
            let empty = match v {
                Value::Null => true,
                Value::String(s) => s.is_empty(),
                Value::Number(n) => n.as_f64() == Some(0.0),
                Value::Bool(false) => k != "lossless",
                _ => false,
            };
            if !empty {
                meta.insert(k.into(), v.clone());
            }
        }
    }
    let cue_start = meta.get("cueStart").and_then(Value::as_f64).unwrap_or(0.0);
    let cue_end = meta.get("cueEnd").and_then(Value::as_f64).unwrap_or(0.0);
    let img_dur = probed.get("duration").and_then(Value::as_f64).unwrap_or(0.0);
    if cue_end <= cue_start && img_dur > cue_start {
        meta.insert("cueEnd".into(), util::jf((img_dur * 1000.0).round() / 1000.0));
        let dur = (img_dur - cue_start).round().max(1.0) as i64;
        meta.insert("duration".into(), json!(dur));
    }
}

/// Returns `(cue_start_sec, Option<cue_end_sec>)` when `meta` describes a CUE virtual track.
pub fn cue_bounds(meta: &Map<String, Value>) -> Option<(f64, Option<f64>)> {
    let has_cue = meta.get("cueTrack").and_then(Value::as_i64).unwrap_or(0) > 0
        || meta.contains_key("cueSheet");
    if !has_cue {
        return None;
    }
    let start = meta.get("cueStart").and_then(Value::as_f64).unwrap_or(0.0).max(0.0);
    let end = meta.get("cueEnd").and_then(Value::as_f64).filter(|e| *e > start);
    Some((start, end))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_gb18030_eac_wav_cue() {
        let sample = concat!(
            "REM DATE 2026\r\n",
            "REM COMMENT ExactAudioCopy v1.1\r\n",
            "PERFORMER \"须弥乐团\"\r\n",
            "TITLE \"鼓宴·须弥三国HQⅡ\"\r\n",
            "FILE \"须弥乐团 - 鼓宴·须弥三国HQⅡ.wav\" WAVE\r\n",
            "  TRACK 01 AUDIO\r\n",
            "    TITLE \"三国·须弥\"\r\n",
            "    INDEX 01 00:00:00\r\n",
            "  TRACK 02 AUDIO\r\n",
            "    TITLE \"单骑\"\r\n",
            "    INDEX 01 04:57:14\r\n",
            "  TRACK 03 AUDIO\r\n",
            "    TITLE \"迅雷疾风\"\r\n",
            "    INDEX 01 09:58:42\r\n",
        );
        let (encoded, _, _) = encoding_rs::GB18030.encode(sample);
        let sheet = parse_cue_bytes(&encoded);
        assert_eq!(sheet.title, "鼓宴·须弥三国HQⅡ");
        assert_eq!(sheet.performer, "须弥乐团");
        assert_eq!(sheet.date, "2026");
        assert_eq!(sheet.tracks.len(), 3);
        assert_eq!(sheet.tracks[0].title, "三国·须弥");
        assert_eq!(sheet.tracks[0].start_sec, 0.0);
        assert!((sheet.tracks[0].end_sec.unwrap() - (4.0 * 60.0 + 57.0 + 14.0 / 75.0)).abs() < 1e-4);
        assert_eq!(sheet.tracks[1].title, "单骑");
        assert!((sheet.tracks[1].end_sec.unwrap() - (9.0 * 60.0 + 58.0 + 42.0 / 75.0)).abs() < 1e-4);
        assert_eq!(sheet.tracks[2].title, "迅雷疾风");
        assert!(sheet.tracks[2].end_sec.is_none());
    }

    #[test]
    fn resolves_reencoded_flac_from_wav_cue() {
        let dir = vec![DirEntry {
            name: "Album.flac".into(),
            rel_path: "Artist/Album/Album.flac".into(),
            is_dir: false,
            size: 300_000_000,
            etag: String::new(),
            mtime: String::new(),
        }];
        let matched = resolve_cue_file("Album.wav", "Album", true, &dir);
        assert_eq!(matched.map(|e| e.name.as_str()), Some("Album.flac"));
    }

    #[test]
    fn merges_image_probe_without_clobbering_cue_title() {
        let sheet = parse_cue_text(
            "PERFORMER \"须弥乐团\"\nTITLE \"鼓宴\"\nFILE \"a.wav\" WAVE\nTRACK 01 AUDIO\nTITLE \"单骑\"\nINDEX 01 05:00:00\n",
        );
        let ae = DirEntry {
            name: "a.wav".into(),
            rel_path: "a/a.wav".into(),
            is_dir: false,
            size: 600_000_000,
            etag: String::new(),
            mtime: String::new(),
        };
        let mut meta = build_cue_track_meta(&sheet, &sheet.tracks[0], "a/a.cue", &ae, false, false);
        let mut probed = Map::new();
        probed.insert("title".into(), json!("WRONG IMAGE TITLE"));
        probed.insert("duration".into(), json!(600));
        probed.insert("sampleRate".into(), json!(44100));
        probed.insert("bitDepth".into(), json!(16));
        probed.insert("audioFormat".into(), json!("WAV"));
        probed.insert("audioBadge".into(), json!("CD 16/44.1"));
        probed.insert("lossless".into(), json!(true));
        merge_image_probe_into_cue_track(&mut meta, &probed);

        assert_eq!(meta["title"], "单骑");
        assert_eq!(meta["duration"], 300); // 600 - 300
        assert_eq!(meta["sampleRate"], 44100);
        assert_eq!(meta["bitDepth"], 16);
        assert_eq!(cue_bounds(&meta), Some((300.0, Some(600.0))));
    }

    #[test]
    fn scans_local_wav_cue_with_artwork_and_slices_lossless() {
        let base = std::env::temp_dir().join(format!("lr_cue_e2e_{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&base);
        let data_dir = base.join("data");
        let music_dir = base.join("music");
        let album_dir = music_dir.join("须弥乐团《鼓宴》[WAV+CUE]");
        let art_dir = album_dir.join("Artwork");
        std::fs::create_dir_all(&data_dir).unwrap();
        std::fs::create_dir_all(&art_dir).unwrap();

        // Write a tiny valid 4-second 16-bit 44.1kHz stereo PCM WAV image
        let sample_rate: u32 = 44100;
        let channels: u16 = 2;
        let bits: u16 = 16;
        let total_secs: u32 = 4;
        let data_bytes: u32 = sample_rate * (channels as u32) * ((bits / 8) as u32) * total_secs;
        let mut wav = Vec::with_capacity(44 + data_bytes as usize);
        wav.extend_from_slice(b"RIFF");
        wav.extend_from_slice(&(36 + data_bytes).to_le_bytes());
        wav.extend_from_slice(b"WAVE");
        wav.extend_from_slice(b"fmt ");
        wav.extend_from_slice(&16u32.to_le_bytes());
        wav.extend_from_slice(&1u16.to_le_bytes()); // PCM
        wav.extend_from_slice(&channels.to_le_bytes());
        wav.extend_from_slice(&sample_rate.to_le_bytes());
        let byte_rate = sample_rate * (channels as u32) * ((bits / 8) as u32);
        wav.extend_from_slice(&byte_rate.to_le_bytes());
        wav.extend_from_slice(&(channels * (bits / 8)).to_le_bytes());
        wav.extend_from_slice(&bits.to_le_bytes());
        wav.extend_from_slice(b"data");
        wav.extend_from_slice(&data_bytes.to_le_bytes());
        wav.resize(44 + data_bytes as usize, 0);
        let wav_path = album_dir.join("album.wav");
        std::fs::write(&wav_path, &wav).unwrap();

        // Write GB18030 CUE splitting the 4s WAV into 2 tracks (0-2s, 2-4s)
        let cue_str = concat!(
            "REM DATE 2026\r\n",
            "PERFORMER \"须弥乐团\"\r\n",
            "TITLE \"鼓宴·须弥三国HQⅡ\"\r\n",
            "FILE \"album.wav\" WAVE\r\n",
            "  TRACK 01 AUDIO\r\n",
            "    TITLE \"三国·须弥\"\r\n",
            "    INDEX 01 00:00:00\r\n",
            "  TRACK 02 AUDIO\r\n",
            "    TITLE \"单骑\"\r\n",
            "    INDEX 01 00:02:00\r\n",
        );
        let (gb_bytes, _, _) = encoding_rs::GB18030.encode(cue_str);
        std::fs::write(album_dir.join("album.cue"), &gb_bytes).unwrap();
        std::fs::write(art_dir.join("cover.jpg"), &[0xFF, 0xD8, 0xFF, 0xD9]).unwrap();

        let store = crate::sources::store::Store::open(&data_dir).unwrap();
        let saved = store
            .save_source(&json!({
                "name": "LocalCUE",
                "kind": "local",
                "libraryType": "standard",
                "rateLimited": false,
                "config": { "path": music_dir.to_string_lossy() }
            }))
            .unwrap();
        let sid = util::s(&saved, "id");
        let scan = store.scan_source_sync(&sid).unwrap();
        assert_eq!(util::i(&scan, "total", 0), 2);

        let recs = store.all_records();
        assert_eq!(recs.len(), 2);
        assert_eq!(recs[0].meta["title"], "三国·须弥");
        assert_eq!(recs[0].meta["album"], "鼓宴·须弥三国HQⅡ");
        assert_eq!(recs[0].meta["artist"], "须弥乐团");
        assert_eq!(recs[0].meta["year"], "2026");
        assert_eq!(recs[0].meta["duration"], 2);
        assert_eq!(recs[0].meta["sampleRate"], 44100);
        assert_eq!(recs[0].meta["bitDepth"], 16);
        assert!(recs[0].cover_rel_path.ends_with("Artwork/cover.jpg"));

        assert_eq!(recs[1].meta["title"], "单骑");
        assert_eq!(recs[1].meta["duration"], 2); // computed from WAV total 4s - 2s
        assert!(recs[1].cover_rel_path.ends_with("Artwork/cover.jpg"));

        // Verify incremental rescan preserves both CUE virtual tracks
        let scan2 = store.scan_source_sync(&sid).unwrap();
        assert_eq!(util::i(&scan2, "total", 0), 2);
        assert_eq!(store.all_records().len(), 2);

        // Verify FFmpeg lossless FLAC slice extraction on Track 02
        let out_flac = base.join("track02.flac");
        let (st, en) = cue_bounds(&recs[1].meta).unwrap();
        crate::audio::extract_cue_slice_to_file(&wav_path, &out_flac, st, en, "cue").unwrap();
        let flac_bytes = std::fs::read(&out_flac).unwrap();
        assert!(flac_bytes.starts_with(b"fLaC"));
        let probed = probe::probe_header_bytes(&flac_bytes, "track02.flac", flac_bytes.len() as i64);
        assert_eq!(probed["sampleRate"], 44100);
        assert_eq!(probed["bitDepth"], 16);
        assert_eq!(probed["duration"], 2);

        // Also verify against the user's real WAV+CUE folder if present on disk (read-only)
        let real_dir = std::path::Path::new("/home/wcs/Downloads/须弥乐团《鼓宴·须弥三国HQⅡ》头版限量编号2026[WAV+CUE]");
        if real_dir.is_dir() {
            let real_data = base.join("real_data");
            std::fs::create_dir_all(&real_data).unwrap();
            let rstore = crate::sources::store::Store::open(&real_data).unwrap();
            let rs = rstore
                .save_source(&json!({
                    "name": "RealCueTest",
                    "kind": "local",
                    "libraryType": "standard",
                    "rateLimited": false,
                    "config": { "path": real_dir.to_string_lossy() }
                }))
                .unwrap();
            let rsid = util::s(&rs, "id");
            let rscan = rstore.scan_source_sync(&rsid).unwrap();
            assert_eq!(util::i(&rscan, "total", 0), 11);
            let rrecs = rstore.all_records();
            assert_eq!(rrecs.len(), 11);
            assert_eq!(rrecs[0].meta["title"], "三国·须弥");
            assert_eq!(rrecs[10].meta["title"], "归沧浪");
            assert_eq!(rrecs[0].meta["album"], "鼓宴·须弥三国HQⅡ");
            assert_eq!(rrecs[0].meta["artist"], "须弥乐团");
            assert_eq!(rrecs[0].meta["year"], "2026");
            assert_eq!(rrecs[0].meta["sampleRate"], 44100);
            assert_eq!(rrecs[0].meta["bitDepth"], 16);
            assert!(rrecs[0].cover_rel_path.ends_with("Artwork/cover.jpg"));
            assert!(rrecs[10].meta["duration"].as_i64().unwrap_or(0) > 100);
        }

        let _ = std::fs::remove_dir_all(&base);
    }
}
