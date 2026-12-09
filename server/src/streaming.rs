//! Unified cloud streaming hub (port of `streaming_services.py`): TIDAL device login, Hi-Res
//! token broker and DASH manifests; Qobuz multi-account pool with round-robin failover,
//! cooldowns and signed file URLs; NetEase via the catalogue gateway; overseas proxy.

use crate::sources::Store;
use crate::text::rx;
use crate::util::{self, ApiError, ApiResult};
use base64::Engine;
use parking_lot::{Mutex, ReentrantMutex, RwLock};
use regex::Regex;
use reqwest::blocking::{Client, RequestBuilder, Response};
use serde_json::{json, Map, Value};
use std::collections::{HashMap, HashSet};
use std::sync::{Arc, LazyLock};
use std::time::Duration;

pub const QOBUZ_ID_BASE: i64 = 1 << 51;
pub const NETEASE_ID_BASE: i64 = 1 << 52;
const UA: &str = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36";
const TIDAL_HIRES_CID: &str = "6BDSRdpK9hqEBTgU";
const TIDAL_HIRES_SEC: &str = "xeuPmY7nbpZ9IIbLAcQ93shka1VNheUAqN6IcszjTG8=";

fn tidal_default_client() -> (String, String) {
    let raw = base64::engine::general_purpose::STANDARD
        .decode("NE4zbjZRMXg5NUxMNUs3cDtvS09YZkpXMzcxY1g2eGFaMFB5aGdHTkJkTkxsQlpkNEFLS1lvdWdNamlrPQ==")
        .unwrap_or_default();
    let s = String::from_utf8_lossy(&raw).into_owned();
    let (a, b) = s.split_once(';').unwrap_or(("", ""));
    (a.to_string(), b.to_string())
}

/// ('local'|'tidal'|'qobuz'|'netease', native id)
pub fn classify_online_track_id(tid: i64) -> (&'static str, i64) {
    if tid < 0 {
        ("local", tid)
    } else if tid >= NETEASE_ID_BASE {
        ("netease", tid - NETEASE_ID_BASE)
    } else if tid >= QOBUZ_ID_BASE {
        ("qobuz", tid - QOBUZ_ID_BASE)
    } else {
        ("tidal", tid)
    }
}

pub fn normalize_proxy_url(raw: &str) -> ApiResult<String> {
    let mut val = raw.trim().to_string();
    if val.is_empty() {
        return Ok(String::new());
    }
    if !val.contains("://") {
        val = format!("http://{val}");
    }
    let u = url::Url::parse(&val).map_err(|_| ApiError::bad("代理地址需包含主机与端口，例如 http://127.0.0.1:7890"))?;
    match u.scheme() {
        "socks5" => val = format!("socks5h://{}", &val["socks5://".len()..]),
        "http" | "https" | "socks5h" => {}
        _ => return util::fail(400, "代理协议仅支持 http://, https:// 或 socks5://"),
    }
    if u.host_str().unwrap_or("").is_empty() || u.port().is_none() {
        return util::fail(400, "代理地址需包含主机与端口，例如 http://127.0.0.1:7890");
    }
    Ok(val)
}

static NUMBER_TPL: LazyLock<Regex> = LazyLock::new(|| rx(r"\$Number(?:%0(\d+)d)?\$"));

/// Ordered [init, seg1, …] URLs and codec from a TIDAL DASH MPD.
pub fn parse_tidal_dash_segments(mpd: &str) -> ApiResult<(Vec<String>, String)> {
    let doc = roxmltree::Document::parse(mpd).map_err(|e| ApiError::new(502, format!("DASH 清单解析失败: {e}")))?;
    let tag = |n: &roxmltree::Node| n.tag_name().name().to_string();
    let el = |n: roxmltree::Node<'_, '_>| n.is_element();
    let root = doc.root_element();
    let mut best: Option<(i64, roxmltree::Node, String, Option<roxmltree::Node>)> = None;
    for period in root.children().filter(|n| el(*n) && tag(n) == "Period") {
        let mut p_base = String::new();
        for ch in period.children().filter(|n| el(*n) && tag(n) == "BaseURL") {
            if let Some(t) = ch.text() {
                p_base = t.trim().to_string();
            }
        }
        for aset in period.children().filter(|n| el(*n) && tag(n) == "AdaptationSet") {
            let mime = aset.attribute("mimeType").or(aset.attribute("contentType")).unwrap_or("").to_lowercase();
            if !mime.is_empty() && !mime.contains("audio") {
                continue;
            }
            let mut a_base = p_base.clone();
            let mut a_seg = None;
            for ch in aset.children().filter(|n| el(*n)) {
                match tag(&ch).as_str() {
                    "BaseURL" => {
                        if let Some(t) = ch.text() {
                            a_base = t.trim().to_string();
                        }
                    }
                    "SegmentTemplate" => a_seg = Some(ch),
                    _ => {}
                }
            }
            for rep in aset.children().filter(|n| el(*n) && tag(n) == "Representation") {
                let bw: i64 = rep.attribute("bandwidth").and_then(|b| b.parse().ok()).unwrap_or(0);
                let codecs = rep.attribute("codecs").unwrap_or("").to_lowercase();
                let score = bw + if codecs == "flac" { 10_000_000 } else { 0 };
                if best.as_ref().map(|b| score > b.0).unwrap_or(true) {
                    best = Some((score, rep, a_base.clone(), a_seg));
                }
            }
        }
    }
    let (_, rep, mut base_url, mut seg) = best.ok_or_else(|| ApiError::new(502, "DASH 清单中未找到音频音轨"))?;
    let codecs = rep.attribute("codecs").unwrap_or("flac").to_lowercase();
    let rep_id = rep.attribute("id").unwrap_or("").to_string();
    let rep_bw = rep.attribute("bandwidth").unwrap_or("").to_string();
    for ch in rep.children().filter(|n| el(*n)) {
        match tag(&ch).as_str() {
            "BaseURL" => {
                if let Some(t) = ch.text() {
                    base_url = t.trim().to_string();
                }
            }
            "SegmentTemplate" => seg = Some(ch),
            _ => {}
        }
    }
    let seg = seg.ok_or_else(|| ApiError::new(502, "DASH 清单缺少 SegmentTemplate"))?;
    let fill = |tpl: &str, num: i64, t: i64| -> String {
        let mut out = tpl.replace("$RepresentationID$", &rep_id).replace("$Bandwidth$", &rep_bw);
        out = NUMBER_TPL
            .replace_all(&out, |c: &regex::Captures| match c.get(1) {
                Some(w) => format!("{:0width$}", num, width = w.as_str().parse().unwrap_or(0)),
                None => num.to_string(),
            })
            .into_owned();
        out = out.replace("$Time$", &t.to_string());
        if !base_url.is_empty() && !out.starts_with("http://") && !out.starts_with("https://") {
            if let Ok(b) = url::Url::parse(&base_url) {
                if let Ok(j) = b.join(&out) {
                    return j.to_string();
                }
            }
        }
        out
    };
    let init = seg.attribute("initialization").unwrap_or("");
    let media = seg.attribute("media").unwrap_or("");
    let start: i64 = seg.attribute("startNumber").and_then(|s| s.parse().ok()).unwrap_or(1);
    if media.is_empty() {
        return util::fail(502, "DASH SegmentTemplate 缺少 media 模板");
    }
    let mut urls = vec![fill(if init.is_empty() { media } else { init }, 0, 0)];
    let timeline = seg.children().find(|n| el(*n) && tag(n) == "SegmentTimeline").ok_or_else(|| ApiError::new(502, "DASH 清单缺少 SegmentTimeline"))?;
    let (mut num, mut t) = (start, 0i64);
    for s in timeline.children().filter(|n| el(*n) && tag(n) == "S") {
        if let Some(tv) = s.attribute("t").and_then(|v| v.parse().ok()) {
            t = tv;
        }
        let d: i64 = s.attribute("d").and_then(|v| v.parse().ok()).unwrap_or(0);
        let r: i64 = s.attribute("r").and_then(|v| v.parse().ok()).unwrap_or(0);
        for _ in 0..(1 + r.max(0)) {
            urls.push(fill(media, num, t));
            num += 1;
            t += d;
        }
    }
    Ok((urls, codecs))
}

fn g(v: &Value, k: &str) -> Value {
    v.get(k).cloned().unwrap_or(Value::Null)
}

fn obj_or_empty(v: Option<&Value>) -> Value {
    match v {
        Some(o @ Value::Object(m)) if !m.is_empty() => o.clone(),
        _ => json!({}),
    }
}

fn first_of(v: &Value, keys: &[&str]) -> String {
    keys.iter().map(|k| util::s(v, k)).find(|s| !s.is_empty()).unwrap_or_default()
}

fn khz(sr: i64) -> String {
    let k = sr as f64 / 1000.0;
    if k == k.trunc() {
        format!("{}", k as i64)
    } else {
        let s = format!("{k}");
        s
    }
}

fn year_of(date: &str) -> String {
    if date.chars().count() >= 4 {
        date.chars().take(4).collect()
    } else {
        String::new()
    }
}

pub fn format_tidal_track(item: &Value, album_fallback: Option<&Value>) -> Option<Value> {
    let item = match item.get("item") {
        Some(i @ Value::Object(_)) => i,
        _ => item,
    };
    let tid = util::i(item, "id", 0);
    if tid <= 0 {
        return None;
    }
    let mut title = util::s(item, "title");
    let ver = util::st(item, "version");
    if !ver.is_empty() && ver.to_lowercase() != "null" && !title.contains(&ver) {
        title = format!("{title} ({ver})");
    }
    let artist = {
        let a = obj_or_empty(item.get("artist"));
        if a.as_object().map(|m| m.is_empty()).unwrap_or(true) {
            obj_or_empty(util::as_arr(item.get("artists")).first())
        } else {
            a
        }
    };
    let artist_name = util::s(&artist, "name");
    let album = {
        let a = obj_or_empty(item.get("album"));
        if a.as_object().map(|m| m.is_empty()).unwrap_or(true) {
            obj_or_empty(album_fallback)
        } else {
            a
        }
    };
    let tags: Vec<String> = util::as_arr(item.get("mediaMetadata").and_then(|m| m.get("tags"))).iter().map(util::py_str).collect();
    let aq = util::s(item, "audioQuality");
    let hires = tags.iter().any(|t| t == "HIRES_LOSSLESS" || t == "HI_RES_LOSSLESS") || aq == "HI_RES_LOSSLESS" || aq == "HIRES_LOSSLESS";
    let lossless = hires || tags.iter().any(|t| t == "LOSSLESS") || aq == "LOSSLESS";
    let rel = {
        let s = util::s(item, "streamStartDate");
        if s.is_empty() { util::s(&album, "releaseDate") } else { s }
    };
    Some(json!({
        "id": tid, "kind": "tidal", "source": "TIDAL", "isLocal": false, "title": title, "artist": artist_name,
        "artist_id": util::s(&artist, "id"), "album": util::s(&album, "title"), "album_id": util::s(&album, "id"),
        "albumArtist": artist_name, "cover": util::s(&album, "cover"), "duration": util::i(item, "duration", 0),
        "trackNumber": util::i(item, "trackNumber", 0), "discNumber": util::i(item, "volumeNumber", 1),
        "year": year_of(&rel), "isrc": util::s(item, "isrc"), "copyright": util::s(item, "copyright"),
        "lossless": lossless, "qualityLabel": if hires { "Max" } else if lossless { "High" } else { "" },
        "streamUrl": format!("/api/stream/{tid}"),
    }))
}

pub fn format_tidal_collection(item: &Value, kind: &str) -> Option<Value> {
    let item = match item.get("item") {
        Some(i @ Value::Object(_)) => i,
        _ => item,
    };
    let cid = if kind == "PLAYLIST" { util::py_str(&g(item, "uuid")) } else { util::s(item, "id") };
    if cid.is_empty() {
        return None;
    }
    let title = if kind == "ARTIST" { util::py_str(&g(item, "name")) } else { util::s(item, "title") };
    let artist = {
        let a = obj_or_empty(item.get("artist"));
        if a.as_object().map(|m| m.is_empty()).unwrap_or(true) { obj_or_empty(util::as_arr(item.get("artists")).first()) } else { a }
    };
    let author = util::s(&artist, "name");
    let year = year_of(&util::s(item, "releaseDate"));
    let sub = format!("{author} · {year}").trim_matches(|c| c == ' ' || c == '·').to_string();
    let cover = match kind {
        "PLAYLIST" => first_of(item, &["squareImage", "image"]),
        "ARTIST" => first_of(item, &["picture", "selectedAlbumCoverFallback"]),
        _ => util::s(item, "cover"),
    };
    let tags: Vec<String> = util::as_arr(item.get("mediaMetadata").and_then(|m| m.get("tags"))).iter().map(util::py_str).collect();
    let q = if tags.iter().any(|t| t == "HIRES_LOSSLESS" || t == "HI_RES_LOSSLESS") { "Max" } else if tags.iter().any(|t| t == "LOSSLESS") { "High" } else { "" };
    Some(json!({
        "id": cid, "uuid": if kind == "PLAYLIST" { cid.clone() } else { String::new() }, "kind": "tidal", "source": "tidal",
        "sourceName": "TIDAL", "title": title, "name": title, "artist": author, "year": year, "subtitle": sub,
        "cover": cover, "qualityLabel": q, "volumes": util::i(item, "numberOfVolumes", 1),
    }))
}

static PERF_SPLIT: LazyLock<Regex> = LazyLock::new(|| rx(r"\s+-\s+"));

pub fn format_qobuz_track(t: &Value, album_ctx: Option<&Value>) -> Option<Value> {
    let raw_id = util::i(t, "id", 0);
    if raw_id <= 0 {
        return None;
    }
    let qid = QOBUZ_ID_BASE + raw_id;
    let album = {
        let a = obj_or_empty(t.get("album"));
        if a.as_object().map(|m| m.is_empty()).unwrap_or(true) { obj_or_empty(album_ctx) } else { a }
    };
    let mut title = util::s(t, "title");
    let ver = util::st(t, "version");
    if !ver.is_empty() && ver.to_lowercase() != "null" && !title.contains(&ver) {
        title = format!("{title} ({ver})");
    }
    let work = util::st(t, "work");
    let mut part = String::new();
    if !work.is_empty() && work.to_lowercase() != "null" && !title.to_lowercase().starts_with(&work.to_lowercase()) {
        part = title.clone();
        title = format!("{work}: {title}");
    }
    let perf = {
        let p = obj_or_empty(t.get("performer"));
        if p.as_object().map(|m| m.is_empty()).unwrap_or(true) { obj_or_empty(album.get("artist")) } else { p }
    };
    let artist_name = util::s(&perf, "name");
    let img = obj_or_empty(album.get("image"));
    let cover = first_of(&img, &["large", "small", "thumbnail"]).replace("_230.", "_600.");
    let bd = util::i(t, "maximum_bit_depth", 16);
    let sr = util::py_round(util::f(t, "maximum_sampling_rate", 44.1) * 1000.0);
    let comp = {
        let c = obj_or_empty(t.get("composer"));
        if c.as_object().map(|m| m.is_empty()).unwrap_or(true) { obj_or_empty(album.get("composer")) } else { c }
    };
    let mut composer = util::st(&comp, "name");
    let (mut conductor, mut ensemble) = (String::new(), String::new());
    let performers = util::s(t, "performers");
    if !performers.is_empty() && performers.to_lowercase() != "null" {
        let (mut conds, mut enss) = (vec![], vec![]);
        for seg in PERF_SPLIT.split(&performers) {
            let Some((person, role)) = seg.split_once(',') else { continue };
            let (person, rlow) = (person.trim(), role.trim().to_lowercase());
            if person.is_empty() {
                continue;
            }
            if rlow.contains("conductor") || rlow.contains("direction") {
                conds.push(person.to_string());
            } else if ["orchestra", "ensemble", "choir", "quartet", "philharmon"].iter().any(|w| rlow.contains(w)) {
                enss.push(person.to_string());
            } else if rlow.contains("composer") && composer.is_empty() {
                composer = person.to_string();
            }
        }
        conductor = conds.join(" / ");
        ensemble = enss.join(" / ");
    }
    let rel = util::s(&album, "release_date_original");
    let aa = util::s(&obj_or_empty(album.get("artist")), "name");
    Some(json!({
        "id": qid, "kind": "qobuz", "source": "Qobuz", "isLocal": false, "title": title, "artist": artist_name,
        "album": util::s(&album, "title"), "qobuz_album": util::s(&album, "id"),
        "albumArtist": if aa.is_empty() { artist_name.clone() } else { aa },
        "cover": cover, "duration": util::i(t, "duration", 0), "trackNumber": util::i(t, "track_number", 0),
        "discNumber": util::i(t, "media_number", 1), "year": year_of(&rel),
        "genre": util::s(&obj_or_empty(album.get("genre")), "name"), "label": util::s(&obj_or_empty(album.get("label")), "name"),
        "isrc": util::s(t, "isrc"), "composer": composer, "work": if work.to_lowercase() != "null" { work.clone() } else { String::new() },
        "part": part, "conductor": conductor, "ensemble": ensemble, "bitDepth": bd, "sampleRate": sr, "lossless": bd >= 16,
        "qualityLabel": if bd > 16 || sr > 48000 { format!("Hi-Res {bd}/{}k", khz(sr)) } else { "CD".into() },
        "streamUrl": format!("/api/stream/{qid}"),
    }))
}

pub fn format_qobuz_collection(c: &Value, kind: &str) -> Option<Value> {
    let raw = util::s(c, "id");
    if raw.is_empty() {
        return None;
    }
    let cid = format!("qobuz:{raw}");
    let k = kind.to_uppercase();
    let img = obj_or_empty(c.get("image"));
    let mut cover = first_of(&img, &["large", "small", "thumbnail"]).replace("_230.", "_600.");
    let (title, sub, author, year);
    if k == "ARTIST" {
        title = util::s(c, "name");
        sub = "Qobuz 艺人".to_string();
        author = title.clone();
        year = String::new();
    } else if k == "PLAYLIST" {
        title = util::s(c, "name");
        if cover.is_empty() {
            if let Some(i) = util::as_arr(c.get("images300")).first() {
                cover = util::py_str(i);
            }
        }
        author = util::s(&obj_or_empty(c.get("owner")), "name");
        year = String::new();
        sub = author.clone();
    } else {
        let mut t = util::s(c, "title");
        let ver = util::st(c, "version");
        if !ver.is_empty() && ver.to_lowercase() != "null" && !t.contains(&ver) {
            t = format!("{t} ({ver})");
        }
        title = t;
        author = util::s(&obj_or_empty(c.get("artist")), "name");
        year = year_of(&util::s(c, "release_date_original"));
        sub = format!("{author} · {year}").trim_matches(|ch| ch == ' ' || ch == '·').to_string();
    }
    Some(json!({
        "id": cid, "uuid": if k == "PLAYLIST" { cid.clone() } else { String::new() }, "kind": "qobuz", "source": "qobuz",
        "sourceName": "Qobuz", "title": title, "name": title, "artist": author, "year": year, "subtitle": sub, "cover": cover,
        "volumes": util::i(c, "media_count", 1).max(1),
    }))
}

pub fn format_netease_track(s: &Value) -> Option<Value> {
    let raw = util::i(s, "id", 0);
    if raw <= 0 {
        return None;
    }
    let nid = NETEASE_ID_BASE + raw;
    let artists = {
        let a = util::as_arr(s.get("ar"));
        if a.is_empty() { util::as_arr(s.get("artists")) } else { a }
    };
    let artist_name = artists.iter().filter(|a| util::b(a, "name")).map(|a| util::s(a, "name")).collect::<Vec<_>>().join(" / ");
    let alb = {
        let a = obj_or_empty(s.get("al"));
        if a.as_object().map(|m| m.is_empty()).unwrap_or(true) { obj_or_empty(s.get("album")) } else { a }
    };
    let dur_ms = {
        let d = util::i(s, "dt", 0);
        if d != 0 { d } else { util::i(s, "duration", 0) }
    };
    let has_hr = util::b(s, "hr");
    let has_sq = util::b(s, "sq") || has_hr;
    let cd = {
        let c = util::s(s, "cd");
        let c = if c.is_empty() { "1".to_string() } else { c };
        let head = c.split('/').next().unwrap_or("").to_string();
        if !head.is_empty() && head.chars().all(|ch| ch.is_ascii_digit()) { head.parse::<i64>().unwrap_or(1).max(if head == "0" { 0 } else { 1 }) } else { 1 }
    };
    Some(json!({
        "id": nid, "kind": "netease", "source": "网易云", "isNetease": true, "isLocal": false, "title": util::s(s, "name"),
        "artist": artist_name, "album": util::s(&alb, "name"), "cover": util::s(&alb, "picUrl"),
        "duration": if dur_ms > 1000 { util::py_round(dur_ms as f64 / 1000.0) } else { dur_ms },
        "trackNumber": util::i(s, "no", 0), "discNumber": cd, "lossless": has_sq,
        "qualityLabel": if has_hr { "Hi-Res" } else if has_sq { "SQ" } else { "" }, "streamUrl": format!("/api/stream/{nid}"),
    }))
}

pub fn format_netease_collection(c: &Value, kind: &str) -> Option<Value> {
    let raw = util::s(c, "id");
    if raw.is_empty() {
        return None;
    }
    let title = util::s(c, "name");
    let cover = first_of(c, &["picUrl", "coverImgUrl", "img1v1Url"]);
    let a = {
        let x = obj_or_empty(c.get("artist"));
        if x.as_object().map(|m| m.is_empty()).unwrap_or(true) { obj_or_empty(c.get("creator")) } else { x }
    };
    let author = first_of(&a, &["name", "nickname"]);
    Some(json!({
        "id": raw, "uuid": if kind.to_uppercase() == "PLAYLIST" { raw.clone() } else { String::new() }, "kind": "netease",
        "source": "netease", "sourceName": "网易云", "title": title, "name": title, "artist": author,
        "subtitle": if author.is_empty() { "网易云精选".to_string() } else { author.clone() }, "cover": cover,
    }))
}

fn map_tracks(items: &[Value], f: impl Fn(&Value) -> Option<Value>) -> Vec<Value> {
    items.iter().filter_map(f).collect()
}

static BUNDLE: LazyLock<Regex> = LazyLock::new(|| rx(r#"<script src="(/resources/[\d.]+-[a-z]\d{3}/bundle\.js)"></script>"#));
static APP: LazyLock<Regex> = LazyLock::new(|| rx(r#"production:\{api:\{appId:"(\d{9})",appSecret:"(\w{32})""#));
static PK: LazyLock<Regex> = LazyLock::new(|| rx(r#"authenticate\(\{privateKey:"(\w+)""#));
static SEED: LazyLock<Regex> = LazyLock::new(|| rx(r#"[a-z]\.initialSeed\("([\w=]+)",window\.utimezone\.([a-z]+)\)"#));
static SECRET_OK: LazyLock<Regex> = LazyLock::new(|| rx(r"^\w{16,64}$"));
static CODE_AUTH: LazyLock<Regex> = LazyLock::new(|| rx(r"(?:[?&]|^)code_autorisation=([^&#\s]+)"));
static HDR_TOKEN: LazyLock<Regex> = LazyLock::new(|| rx(r#"(?i)X-User-Auth-Token\s*[:=]\s*['"]?([A-Za-z0-9._~+-]{20,512})"#));
static BARE_TOKEN: LazyLock<Regex> = LazyLock::new(|| rx(r"^[A-Za-z0-9._~+-]{20,512}$"));
static MD5_HEX: LazyLock<Regex> = LazyLock::new(|| rx(r"^[0-9a-f]{32}$"));
static MUSIC_U: LazyLock<Regex> = LazyLock::new(|| rx(r"MUSIC_U=([A-Za-z0-9._~%+-]+)"));
static SESSION_PAT: LazyLock<Regex> = LazyLock::new(|| rx(r"^[A-Za-z0-9._~%+-]{16,4096}$"));

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ProxyScopes {
    pub tidal: bool,
    pub qobuz: bool,
    pub netease: bool,
    pub lyrics: bool,
    pub ai: bool,
}

impl Default for ProxyScopes {
    fn default() -> Self {
        Self { tidal: true, qobuz: true, netease: false, lyrics: false, ai: false }
    }
}

impl ProxyScopes {
    pub fn from_value(v: Option<&Value>, base: Self) -> Self {
        let Some(obj) = v.and_then(Value::as_object) else {
            return base;
        };
        let pick = |k: &str, def: bool| obj.get(k).map(util::truthy).unwrap_or(def);
        Self {
            tidal: pick("tidal", base.tidal),
            qobuz: pick("qobuz", base.qobuz),
            netease: pick("netease", base.netease),
            lyrics: pick("lyrics", base.lyrics),
            ai: pick("ai", base.ai),
        }
    }

    pub fn to_json(self) -> Value {
        json!({
            "tidal": self.tidal,
            "qobuz": self.qobuz,
            "netease": self.netease,
            "lyrics": self.lyrics,
            "ai": self.ai,
        })
    }

    pub fn matches(self, scope: &str) -> bool {
        match scope.to_ascii_lowercase().as_str() {
            "tidal" => self.tidal,
            "qobuz" => self.qobuz,
            "netease" => self.netease,
            "lyrics" | "lrclib" => self.lyrics,
            "ai" => self.ai,
            _ => false,
        }
    }
}

/// Resolves the effective proxy URL for a given scope directly from stored KV config.
pub fn resolve_proxy_url_for(store: &Store, scope: &str) -> String {
    let cfg = store.get_kv_json("streaming_proxy");
    if !util::b(&cfg, "enabled") {
        return String::new();
    }
    let url = util::s(&cfg, "url");
    if url.is_empty() {
        return String::new();
    }
    let scopes = ProxyScopes::from_value(cfg.get("scopes"), ProxyScopes::default());
    if scopes.matches(scope) { url } else { String::new() }
}

pub struct StreamingHub {
    store: Arc<Store>,
    lock: ReentrantMutex<()>,
    pub netease: Arc<crate::legacy::NeteaseGateway>,
    overseas: RwLock<Client>,
    proxy_enabled: RwLock<bool>,
    proxy_scopes: RwLock<ProxyScopes>,
    pub direct: Client,
    tidal_grant: Mutex<Option<Value>>,
    netease_grant: Mutex<Option<Value>>,
    qobuz_refresh_lock: Mutex<()>,
    qobuz_rr: Mutex<usize>,
    /// Bounded region-affinity cache: native Qobuz track_id -> regions where it was found/streamable.
    qobuz_track_regions: Mutex<HashMap<i64, Vec<String>>>,
    /// Bounded region-affinity cache: raw Qobuz album_id -> regions where it was found.
    qobuz_album_regions: Mutex<HashMap<String, Vec<String>>>,
}

fn rt_err(msg: impl Into<String>) -> ApiError {
    ApiError::new(502, msg)
}

impl StreamingHub {
    pub fn new(store: Arc<Store>, netease: Arc<crate::legacy::NeteaseGateway>) -> Arc<Self> {
        let direct = Client::builder().no_proxy().user_agent(UA).connect_timeout(Duration::from_secs(8)).timeout(None::<Duration>).build().expect("client");
        let hub = Arc::new(Self {
            store,
            lock: ReentrantMutex::new(()),
            netease,
            overseas: RwLock::new(direct.clone()),
            proxy_enabled: RwLock::new(false),
            proxy_scopes: RwLock::new(ProxyScopes::default()),
            direct,
            tidal_grant: Mutex::new(None),
            netease_grant: Mutex::new(None),
            qobuz_refresh_lock: Mutex::new(()),
            qobuz_rr: Mutex::new(0),
            qobuz_track_regions: Mutex::new(HashMap::new()),
            qobuz_album_regions: Mutex::new(HashMap::new()),
        });
        hub.apply_saved_proxy();
        let me = hub.clone();
        std::thread::Builder::new()
            .name("qobuz-token-keepalive".into())
            .spawn(move || {
                std::thread::sleep(Duration::from_secs(15));
                loop {
                    let _ = me.qobuz_refresh_session(false);
                    std::thread::sleep(Duration::from_secs(1500));
                }
            })
            .ok();
        hub
    }

    /// The client used when proxy is active (honours the configured proxy URL).
    pub fn overseas(&self) -> Client {
        self.overseas.read().clone()
    }

    /// Whether the given scope (`tidal`, `qobuz`, `netease`, `lyrics`, `ai`) currently routes through proxy.
    pub fn uses_proxy(&self, scope: &str) -> bool {
        *self.proxy_enabled.read() && self.proxy_scopes.read().matches(scope)
    }

    /// Returns the proxied client if proxy is enabled for `scope`, otherwise the direct client.
    pub fn client_for(&self, scope: &str) -> Client {
        if self.uses_proxy(scope) {
            self.overseas.read().clone()
        } else {
            self.direct.clone()
        }
    }

    pub fn tidal_client(&self) -> Client {
        self.client_for("tidal")
    }

    pub fn qobuz_client(&self) -> Client {
        self.client_for("qobuz")
    }

    pub fn netease_client(&self) -> Client {
        self.client_for("netease")
    }

    pub fn lyrics_client(&self) -> Client {
        self.client_for("lyrics")
    }

    // ------------------------------------------------------------------ proxy

    pub fn get_proxy_config(&self) -> Value {
        let cfg = self.store.get_kv_json("streaming_proxy");
        let scopes = ProxyScopes::from_value(cfg.get("scopes"), ProxyScopes::default());
        json!({
            "enabled": util::b(&cfg, "enabled"),
            "url": util::s(&cfg, "url"),
            "scopes": scopes.to_json(),
        })
    }

    fn build_client(proxy: &str) -> Client {
        let mut b = Client::builder().no_proxy().user_agent(UA).connect_timeout(Duration::from_secs(12)).timeout(None::<Duration>).pool_max_idle_per_host(24);
        if !proxy.is_empty() {
            if let Ok(p) = reqwest::Proxy::all(proxy) {
                b = b.proxy(p);
            }
        }
        b.build().expect("client")
    }

    fn apply_saved_proxy(&self) {
        let cfg = self.get_proxy_config();
        let enabled = util::b(&cfg, "enabled");
        let raw_url = util::s(&cfg, "url");
        let active = enabled && !raw_url.is_empty();
        let scopes = ProxyScopes::from_value(cfg.get("scopes"), ProxyScopes::default());
        let url = if active { raw_url } else { String::new() };
        *self.overseas.write() = Self::build_client(&url);
        *self.proxy_enabled.write() = active;
        *self.proxy_scopes.write() = scopes;
        self.netease.set_proxy(if active && scopes.netease { &url } else { "" });
    }

    pub fn save_proxy_config(&self, enabled: bool, raw_url: &str, scopes: Option<&Value>) -> ApiResult<Value> {
        let clean = if raw_url.trim().is_empty() { String::new() } else { normalize_proxy_url(raw_url)? };
        if enabled && clean.is_empty() {
            return util::fail(400, "启用代理时请填写代理地址（例如 http://127.0.0.1:7890 或 socks5://127.0.0.1:1080）");
        }
        let existing_cfg = self.store.get_kv_json("streaming_proxy");
        let existing_scopes = ProxyScopes::from_value(existing_cfg.get("scopes"), ProxyScopes::default());
        let next_scopes = ProxyScopes::from_value(scopes, existing_scopes);
        let cfg = json!({
            "enabled": enabled && !clean.is_empty(),
            "url": clean,
            "scopes": next_scopes.to_json(),
        });
        self.store.set_kv("streaming_proxy", &util::to_json(&cfg));
        self.apply_saved_proxy();
        Ok(cfg)
    }

    pub fn test_proxy(&self, raw_url: &str, enabled: bool, scopes: Option<&Value>) -> ApiResult<Value> {
        let clean = if raw_url.trim().is_empty() { String::new() } else { normalize_proxy_url(raw_url)? };
        let existing_cfg = self.store.get_kv_json("streaming_proxy");
        let existing_scopes = ProxyScopes::from_value(existing_cfg.get("scopes"), ProxyScopes::default());
        let eff_scopes = ProxyScopes::from_value(scopes, existing_scopes);
        let active = enabled && !clean.is_empty();
        let build_probe = |use_proxy: bool| -> ApiResult<Client> {
            let mut b = Client::builder().no_proxy().redirect(reqwest::redirect::Policy::none()).timeout(Duration::from_secs(14));
            if use_proxy && !clean.is_empty() {
                if let Ok(p) = reqwest::Proxy::all(&clean) {
                    b = b.proxy(p);
                }
            }
            Ok(b.build()?)
        };
        let proxied_c = build_probe(active)?;
        let direct_c = build_probe(false)?;
        let mut results = Map::new();
        for (name, scope, u) in [
            ("TIDAL", "tidal", "https://auth.tidal.com"),
            ("Qobuz", "qobuz", "https://www.qobuz.com"),
            ("网易云", "netease", "https://music.163.com"),
            ("LRCLIB", "lyrics", "https://lrclib.net"),
        ] {
            let via_proxy = active && eff_scopes.matches(scope);
            // Always test TIDAL & Qobuz; test NetEase/LRCLIB when their proxy scope is turned on
            if (scope == "netease" || scope == "lyrics") && !via_proxy {
                continue;
            }
            let c = if via_proxy { &proxied_c } else { &direct_c };
            let t0 = std::time::Instant::now();
            let v = match c.get(u).send() {
                Ok(r) => json!({
                    "ok": r.status().as_u16() < 500,
                    "status": r.status().as_u16(),
                    "ms": t0.elapsed().as_millis() as i64,
                    "via": if via_proxy { "proxy" } else { "direct" },
                }),
                Err(e) => json!({
                    "ok": false,
                    "error": util::clip(&e.to_string(), 120),
                    "via": if via_proxy { "proxy" } else { "direct" },
                }),
            };
            results.insert(name.into(), v);
        }
        Ok(json!({
            "proxy": if active { clean } else { "直连".into() },
            "scopes": eff_scopes.to_json(),
            "results": results,
        }))
    }

    pub fn status_summary(&self) -> Value {
        let tidal = self.load_session("tidal_session");
        let qobuz = self.load_session("qobuz_session");
        let netease = self.load_session("netease_session");
        let now = util::now_secs();
        let pool = normalize_qobuz_pool(&qobuz, now);
        let active: Vec<&Value> = pool.iter().filter(|a| util::s(a, "status") == "active").collect();
        let primary = active.first().cloned().cloned().or_else(|| pool.first().cloned()).unwrap_or(json!({}));
        let mut active_regions: Vec<String> = Vec::new();
        for a in &active {
            let r = normalize_region(&util::s(a, "country"));
            if !r.is_empty() && !active_regions.contains(&r) {
                active_regions.push(r);
            }
        }
        let accounts: Vec<Value> = pool
            .iter()
            .map(|a| {
                let st = { let s = util::s(a, "status"); if s.is_empty() { "active".to_string() } else { s } };
                json!({
                    "id": a["id"], "name": first_of(a, &["name", "user_id", "id"]), "label": util::s(a, "label"),
                    "country": util::s(a, "country"), "hires": util::b(a, "hires"), "status": st,
                    "usedCount": util::i(a, "used_count", 0), "lastError": util::s(a, "last_error"),
                    "cooldownLeft": if st == "cooldown" { (util::i(a, "cooldown_until", 0) - now).max(0) } else { 0 },
                })
            })
            .collect();
        json!({
            "proxy": self.get_proxy_config(),
            "tidal": {
                "loggedIn": util::b(&tidal, "access_token"), "userId": util::s(&tidal, "user_id"),
                "country": util::s(&tidal, "country_code"), "username": util::s(&tidal, "username"),
                "hiRes": util::b(&tidal, "hires_token") || util::b(&tidal, "refresh_token"),
            },
            "qobuz": {
                "loggedIn": !active.is_empty(), "expired": !pool.is_empty() && active.is_empty(), "activeCount": active.len(),
                "totalCount": pool.len(), "name": util::s(&primary, "name"), "label": util::s(&primary, "label"),
                "country": util::s(&primary, "country"), "activeRegions": active_regions,
                "hiRes": if !active.is_empty() { active.iter().any(|a| util::b(a, "hires")) } else { util::b(&primary, "hires") },
                "refreshedAt": util::i(&primary, "refreshed_at", 0), "accounts": accounts,
            },
            "netease": {"loggedIn": util::b(&netease, "session"), "uid": util::s(&netease, "uid"), "nickname": util::s(&netease, "nickname")},
        })
    }

    fn load_session(&self, key: &str) -> Value {
        match self.store.get_kv_json(key) {
            v @ Value::Object(_) => v,
            _ => json!({}),
        }
    }

    fn save_session(&self, key: &str, v: &Value) {
        self.store.set_kv(key, &util::to_json(v));
    }

    // ------------------------------------------------------------------ TIDAL

    pub fn tidal_logout(&self) -> Value {
        self.store.set_kv("tidal_session", "{}");
        *self.tidal_grant.lock() = None;
        self.status_summary()
    }

    pub fn tidal_device_start(&self) -> ApiResult<Value> {
        let (cid, _) = tidal_default_client();
        let resp = self
            .tidal_client()
            .post("https://auth.tidal.com/v1/oauth2/device_authorization")
            .form(&[("client_id", cid.as_str()), ("scope", "r_usr+w_usr+w_sub")])
            .timeout(Duration::from_secs(25))
            .send()?;
        if resp.status().as_u16() >= 400 {
            return Err(rt_err(format!("TIDAL 设备码请求失败 (HTTP {})，请检查海外代理是否可用", resp.status().as_u16())));
        }
        let data: Value = resp.json()?;
        let mut uri = first_of(&data, &["verificationUriComplete", "verificationUri"]);
        if uri.is_empty() {
            uri = "https://link.tidal.com".into();
        }
        if !uri.starts_with("http") {
            uri = format!("https://{uri}");
        }
        let expires = util::i(&data, "expiresIn", 300);
        *self.tidal_grant.lock() = Some(json!({
            "device_code": data["deviceCode"], "user_code": data["userCode"], "verification_uri": uri,
            "expires_at": util::now_f64() + expires as f64, "interval": util::i(&data, "interval", 5),
        }));
        Ok(json!({"userCode": data["userCode"], "verificationUri": uri, "expiresIn": expires}))
    }

    pub fn tidal_device_poll(&self) -> ApiResult<Value> {
        let grant = self.tidal_grant.lock().clone();
        let grant = match grant {
            Some(g) if util::f(&g, "expires_at", 0.0) >= util::now_f64() => g,
            _ => {
                *self.tidal_grant.lock() = None;
                return Err(rt_err("设备码已过期，请重新点击获取"));
            }
        };
        let (cid, sec) = tidal_default_client();
        let resp = self
            .tidal_client()
            .post("https://auth.tidal.com/v1/oauth2/token")
            .basic_auth(&cid, Some(&sec))
            .form(&[
                ("client_id", cid.as_str()),
                ("device_code", &util::s(&grant, "device_code")),
                ("grant_type", "urn:ietf:params:oauth:grant-type:device_code"),
                ("scope", "r_usr+w_usr+w_sub"),
            ])
            .timeout(Duration::from_secs(25))
            .send()?;
        let status = resp.status().as_u16();
        if status == 400 || status == 401 {
            let j: Value = resp.json().unwrap_or(json!({}));
            let err = util::s(&j, "error");
            if err == "authorization_pending" || err == "slow_down" {
                return Ok(json!({"pending": true, "userCode": grant["user_code"], "verificationUri": grant["verification_uri"]}));
            }
            *self.tidal_grant.lock() = None;
            return Err(rt_err(format!("TIDAL 授权失败: {}", if err.is_empty() { status.to_string() } else { err })));
        }
        if status >= 400 {
            return Err(rt_err(format!("TIDAL 授权失败 (HTTP {status})")));
        }
        let tok: Value = resp.json()?;
        let user = obj_or_empty(tok.get("user"));
        let sess = json!({
            "access_token": tok["access_token"], "refresh_token": util::s(&tok, "refresh_token"),
            "expires_at": util::now_secs() + util::i(&tok, "expires_in", 86400), "user_id": util::s(&user, "userId"),
            "country_code": nz(&util::s(&user, "countryCode").to_uppercase(), "US"),
            "username": first_of(&user, &["username", "email", "userId"]), "hires_token": "", "hires_expires_at": 0,
        });
        self.save_session("tidal_session", &sess);
        *self.tidal_grant.lock() = None;
        let _ = self.ensure_tidal_hires_token();
        Ok(json!({"pending": false, "status": self.status_summary()}))
    }

    pub fn tidal_login_token(&self, access_token: &str, refresh_token: &str) -> ApiResult<Value> {
        let mut at = access_token.trim().to_string();
        if at.to_lowercase().starts_with("bearer ") {
            at = at[7..].trim().to_string();
        }
        if at.is_empty() {
            return util::fail(400, "Access Token 不能为空");
        }
        let resp = self.tidal_client().get("https://api.tidal.com/v1/sessions").bearer_auth(&at).timeout(Duration::from_secs(25)).send()?;
        if resp.status().as_u16() >= 400 {
            return Err(rt_err(format!("TIDAL Token 验证失败 (HTTP {})", resp.status().as_u16())));
        }
        let info: Value = resp.json()?;
        let sess = json!({
            "access_token": at, "refresh_token": refresh_token.trim(), "expires_at": util::now_secs() + 86400,
            "user_id": util::s(&info, "userId"),
            "country_code": nz(&util::s(&info, "countryCode").to_uppercase(), "US"),
            "username": util::s(&info, "userId"), "hires_token": "", "hires_expires_at": 0,
        });
        self.save_session("tidal_session", &sess);
        if !refresh_token.trim().is_empty() {
            let _ = self.ensure_tidal_hires_token();
        }
        Ok(self.status_summary())
    }

    /// (access token, country, user id)
    pub fn ensure_tidal_token(&self, force_refresh: bool) -> ApiResult<(String, String, String)> {
        let _g = self.lock.lock();
        let mut sess = self.load_session("tidal_session");
        if !util::b(&sess, "access_token") {
            return Err(rt_err("请先在「流媒体账号与代理」中登录 TIDAL"));
        }
        let now = util::now_secs();
        if (force_refresh || util::i(&sess, "expires_at", 0) <= now + 90) && util::b(&sess, "refresh_token") {
            let (cid, sec) = tidal_default_client();
            if let Ok(resp) = self
                .tidal_client()
                .post("https://auth.tidal.com/v1/oauth2/token")
                .basic_auth(&cid, Some(&sec))
                .form(&[("client_id", cid.as_str()), ("refresh_token", &util::s(&sess, "refresh_token")), ("grant_type", "refresh_token"), ("scope", "r_usr+w_usr+w_sub")])
                .timeout(Duration::from_secs(25))
                .send()
            {
                if resp.status().as_u16() == 200 {
                    let d: Value = resp.json().unwrap_or(json!({}));
                    sess["access_token"] = d["access_token"].clone();
                    sess["expires_at"] = json!(now + util::i(&d, "expires_in", 86400));
                    if util::b(&d, "refresh_token") {
                        sess["refresh_token"] = d["refresh_token"].clone();
                    }
                    self.save_session("tidal_session", &sess);
                }
            }
        }
        let country = { let c = util::s(&sess, "country_code"); if c.is_empty() { "US".into() } else { c } };
        Ok((util::s(&sess, "access_token"), country, util::s(&sess, "user_id")))
    }

    pub fn ensure_tidal_hires_token(&self) -> String {
        let _g = self.lock.lock();
        let mut sess = self.load_session("tidal_session");
        let now = util::now_secs();
        if util::b(&sess, "hires_token") && util::i(&sess, "hires_expires_at", 0) > now + 90 {
            return util::s(&sess, "hires_token");
        }
        if !util::b(&sess, "refresh_token") {
            return String::new();
        }
        let resp = self
            .tidal_client()
            .post("https://auth.tidal.com/v1/oauth2/token")
            .form(&[
                ("client_id", TIDAL_HIRES_CID),
                ("client_secret", TIDAL_HIRES_SEC),
                ("refresh_token", &util::s(&sess, "refresh_token")),
                ("grant_type", "refresh_token"),
                ("scope", "r_usr+w_usr"),
            ])
            .timeout(Duration::from_secs(25))
            .send();
        if let Ok(r) = resp {
            if r.status().as_u16() == 200 {
                let d: Value = r.json().unwrap_or(json!({}));
                sess["hires_token"] = d["access_token"].clone();
                sess["hires_expires_at"] = json!(now + util::i(&d, "expires_in", 86400));
                self.save_session("tidal_session", &sess);
                return util::s(&sess, "hires_token");
            }
        }
        String::new()
    }

    pub fn tidal_api(&self, method: &str, path: &str, params: &[(&str, String)], form: Option<&[(&str, String)]>) -> ApiResult<Value> {
        let (mut token, country, user) = self.ensure_tidal_token(false)?;
        let path = path.replace("{user}", &user);
        let mut q: Vec<(String, String)> = params.iter().map(|(k, v)| (k.to_string(), v.clone())).collect();
        if !q.iter().any(|(k, _)| k == "countryCode") {
            q.push(("countryCode".into(), country));
        }
        let url = format!("https://api.tidal.com/v1/{}", path.trim_start_matches('/'));
        let send = |tok: &str| -> ApiResult<Response> {
            let m = reqwest::Method::from_bytes(method.as_bytes()).unwrap_or(reqwest::Method::GET);
            let mut rb = self.tidal_client().request(m, &url).query(&q).bearer_auth(tok).timeout(Duration::from_secs(30));
            if let Some(f) = form {
                rb = rb.form(f);
            }
            Ok(rb.send()?)
        };
        let mut resp = send(&token)?;
        if resp.status().as_u16() == 401 {
            token = self.ensure_tidal_token(true)?.0;
            resp = send(&token)?;
        }
        let status = resp.status().as_u16();
        let body = resp.bytes()?;
        if status >= 400 {
            let j: Value = serde_json::from_slice(&body).unwrap_or(json!({}));
            let msg = first_of(&j, &["userMessage", "error"]);
            return Err(rt_err(format!("TIDAL 请求失败 (HTTP {status}){}", if msg.is_empty() { String::new() } else { format!(": {msg}") })));
        }
        Ok(if body.is_empty() { json!({}) } else { serde_json::from_slice(&body).unwrap_or(json!({})) })
    }

    pub fn tidal_search_tracks(&self, query: &str, offset: i64) -> ApiResult<Vec<Value>> {
        let country = normalize_region(&util::s(&self.load_session("tidal_session"), "country_code"));
        let region = if country.is_empty() { "US".to_string() } else { country };
        let r = self.tidal_api("GET", "search", &[("types", "TRACKS".into()), ("query", query.into()), ("limit", "50".into()), ("offset", offset.to_string())], None)?;
        let mut tracks = map_tracks(util::as_arr(r.get("tracks").and_then(|t| t.get("items"))), |x| format_tidal_track(x, None));
        for tr in &mut tracks {
            tr["region"] = json!(region);
            tr["regions"] = json!([region]);
        }
        Ok(tracks)
    }

    pub fn tidal_collections(&self, kind: &str, query: &str, offset: i64) -> ApiResult<Vec<Value>> {
        let country = normalize_region(&util::s(&self.load_session("tidal_session"), "country_code"));
        let region = if country.is_empty() { "US".to_string() } else { country };
        let k = if kind.is_empty() { "ALBUM".to_string() } else { kind.to_uppercase() };
        let items = if !query.trim().is_empty() {
            let (st, key) = match k.as_str() {
                "ARTIST" => ("ARTISTS", "artists"),
                "PLAYLIST" => ("PLAYLISTS", "playlists"),
                _ => ("ALBUMS", "albums"),
            };
            let r = self.tidal_api("GET", "search", &[("types", st.into()), ("query", query.into()), ("limit", "40".into()), ("offset", offset.to_string())], None)?;
            util::as_arr(r.get(key).and_then(|t| t.get("items"))).to_vec()
        } else {
            let sub = match k.as_str() {
                "ARTIST" => "artists",
                "PLAYLIST" => "playlists",
                _ => "albums",
            };
            let r = self.tidal_api("GET", &format!("users/{{user}}/favorites/{sub}"), &[("limit", "50".into()), ("offset", offset.to_string())], None)?;
            util::as_arr(r.get("items")).to_vec()
        };
        Ok(items
            .iter()
            .filter_map(|x| {
                let mut col = format_tidal_collection(x, &k)?;
                col["region"] = json!(region);
                col["regions"] = json!([region]);
                Some(col)
            })
            .collect())
    }

    pub fn tidal_collection_tracks(&self, kind: &str, cid: &str, offset: i64) -> ApiResult<Vec<Value>> {
        let k = if kind.is_empty() { "ALBUM".to_string() } else { kind.to_uppercase() };
        let mut album_meta = None;
        let r = match k.as_str() {
            "ALBUM" => {
                album_meta = Some(self.tidal_api("GET", &format!("albums/{cid}"), &[], None)?);
                self.tidal_api("GET", &format!("albums/{cid}/tracks"), &[("limit", "100".into()), ("offset", offset.to_string())], None)?
            }
            "ARTIST" => self.tidal_api("GET", &format!("artists/{cid}/toptracks"), &[("limit", "50".into()), ("offset", offset.to_string())], None)?,
            _ => self.tidal_api("GET", &format!("playlists/{cid}/tracks"), &[("limit", "100".into()), ("offset", offset.to_string())], None)?,
        };
        Ok(map_tracks(util::as_arr(r.get("items")), |x| format_tidal_track(x, album_meta.as_ref())))
    }

    pub fn tidal_artist_albums(&self, artist_id: &str) -> ApiResult<Vec<Value>> {
        let r = self.tidal_api("GET", &format!("artists/{artist_id}/albums"), &[("limit", "50".into()), ("offset", "0".into())], None)?;
        Ok(util::as_arr(r.get("items")).iter().filter_map(|x| format_tidal_collection(x, "ALBUM")).collect())
    }

    pub fn tidal_favorites(&self, offset: i64) -> ApiResult<Value> {
        let r = self.tidal_api(
            "GET",
            "users/{user}/favorites/tracks",
            &[("limit", "50".into()), ("offset", offset.to_string()), ("order", "DATE".into()), ("orderDirection", "DESC".into())],
            None,
        )?;
        let tracks = map_tracks(util::as_arr(r.get("items")), |x| format_tidal_track(x, None));
        let total = { let t = util::i(&r, "totalNumberOfItems", 0); if t != 0 { t } else { tracks.len() as i64 } };
        let n = tracks.len() as i64;
        let next = if offset + n < total && n > 0 { offset + n } else { -1 };
        Ok(json!({"tracks": tracks, "total": total, "next": next}))
    }

    pub fn tidal_toggle_favorite(&self, track_id: i64, enabled: bool) -> ApiResult<Value> {
        if enabled {
            self.tidal_api("POST", "users/{user}/favorites/tracks", &[], Some(&[("trackIds", track_id.to_string())]))?;
        } else {
            self.tidal_api("DELETE", &format!("users/{{user}}/favorites/tracks/{track_id}"), &[], None)?;
        }
        Ok(json!({"ok": true}))
    }

    pub fn tidal_track_info(&self, track_id: i64) -> ApiResult<Value> {
        let raw = self.tidal_api("GET", &format!("tracks/{track_id}"), &[], None)?;
        let mut tr = format_tidal_track(&raw, None).ok_or_else(|| rt_err("找不到该 TIDAL 曲目"))?;
        if let Ok(Value::Array(credits)) = self.tidal_api("GET", &format!("tracks/{track_id}/credits"), &[], None) {
            for e in credits {
                let rtype = util::s(&e, "type").to_lowercase();
                let names: Vec<String> = util::as_arr(e.get("contributors")).iter().map(|c| util::s(c, "name")).filter(|n| !n.is_empty()).collect();
                if names.is_empty() {
                    continue;
                }
                let joined = names.join(" / ");
                if rtype.contains("composer") && !util::b(&tr, "composer") {
                    tr["composer"] = json!(joined);
                } else if rtype.contains("conductor") && !util::b(&tr, "conductor") {
                    tr["conductor"] = json!(joined);
                } else if (rtype.contains("orchestra") || rtype.contains("ensemble")) && !util::b(&tr, "ensemble") {
                    tr["ensemble"] = json!(joined);
                }
            }
        }
        Ok(tr)
    }

    pub fn tidal_lyrics(&self, track_id: i64) -> Value {
        match self.tidal_api("GET", &format!("tracks/{track_id}/lyrics"), &[], None) {
            Ok(r) => {
                let sub = util::st(&r, "subtitles");
                let lyr = util::st(&r, "lyrics");
                json!({"lyrics": if sub.is_empty() { lyr } else { sub.clone() }, "subtitles": sub})
            }
            Err(_) => json!({"lyrics": "", "subtitles": ""}),
        }
    }

    pub fn tidal_resolve_stream(&self, track_id: i64, quality: &str) -> ApiResult<Value> {
        let (token, country, _) = self.ensure_tidal_token(false)?;
        let hires = if quality == "HI_RES_LOSSLESS" { self.ensure_tidal_hires_token() } else { String::new() };
        let url = format!("https://api.tidal.com/v1/tracks/{track_id}/playbackinfopostpaywall");
        let get = |tok: &str, q: &str| -> ApiResult<(u16, Value)> {
            let r = self
                .tidal_client()
                .get(&url)
                .query(&[("playbackmode", "STREAM"), ("assetpresentation", "FULL"), ("audioquality", q), ("countryCode", &country)])
                .bearer_auth(tok)
                .timeout(Duration::from_secs(30))
                .send()?;
            let s = r.status().as_u16();
            Ok((s, r.json().unwrap_or(json!({}))))
        };
        let mut res = None;
        if !hires.is_empty() {
            let (s, j) = get(&hires, quality)?;
            let aq = util::s(&j, "audioQuality");
            if !(s == 401 || s == 403 || (s == 200 && aq != "HI_RES_LOSSLESS" && aq != "LOSSLESS")) {
                res = Some((s, j));
            }
        }
        let (mut s, mut info) = match res {
            Some(r) => r,
            None => get(&token, quality)?,
        };
        if s >= 400 && quality == "HI_RES_LOSSLESS" {
            (s, info) = get(&token, "LOSSLESS")?;
        }
        if s >= 400 && (quality == "LOSSLESS" || quality == "LOW") {
            (s, info) = get(&token, "HIGH")?;
        }
        if s >= 400 {
            return Err(rt_err(format!("TIDAL 音频流获取失败 (HTTP {s})")));
        }
        let bd = util::i(&info, "bitDepth", 16);
        let sr = util::i(&info, "sampleRate", 44100);
        let aq = util::s(&info, "audioQuality");
        let mmime = util::s(&info, "manifestMimeType");
        let manifest = base64::engine::general_purpose::STANDARD.decode(util::s(&info, "manifest")).map_err(|_| rt_err("TIDAL 清单解码失败"))?;
        let tier = if bd > 16 || sr > 48000 { "Max · Hi-Res" } else { "High" };
        if mmime == "application/dash+xml" {
            let (urls, codecs) = parse_tidal_dash_segments(&String::from_utf8_lossy(&manifest))?;
            let is_flac = codecs == "flac";
            let res = if is_flac {
                format!("{tier} FLAC · {bd} bit / {} kHz", khz(sr))
            } else if aq == "LOW" {
                "96k AAC".to_string()
            } else {
                "320k AAC".to_string()
            };
            return Ok(json!({
                "kind": "dash", "urls": urls, "codecs": codecs, "ext": if is_flac { "flac" } else { "m4a" },
                "bitDepth": if is_flac { bd } else { 0 }, "sampleRate": sr, "audioQuality": aq, "resolution": res,
            }));
        }
        let m: Value = serde_json::from_slice(&manifest).map_err(|_| rt_err("TIDAL 清单解析失败"))?;
        let enc = { let e = util::s(&m, "encryptionType"); if e.is_empty() { "NONE".to_string() } else { e } };
        if enc != "NONE" {
            return Err(rt_err("TIDAL 返回了加密流，无法无损直出"));
        }
        let url = util::as_arr(m.get("urls")).first().map(util::py_str).unwrap_or_default();
        let mime = { let x = util::s(&m, "mimeType"); if x.is_empty() { "audio/flac".to_string() } else { x.to_lowercase() } };
        let ext = if mime.contains("flac") { "flac" } else if mime.contains("mp4") { "m4a" } else { "aac" };
        let is_lossless = ext == "flac";
        let res = if is_lossless {
            format!("{tier} FLAC · {bd} bit / {} kHz", khz(sr))
        } else if aq == "LOW" {
            "96k AAC".to_string()
        } else {
            "320k AAC".to_string()
        };
        Ok(json!({
            "kind": "direct", "url": url, "mime": mime, "ext": ext,
            "bitDepth": if is_lossless { bd } else { 0 }, "sampleRate": sr, "audioQuality": aq,
            "resolution": res,
        }))
    }

    // ------------------------------------------------------------------ Qobuz

    fn persist_qobuz_pool(&self, sess: &mut Value, pool: Vec<Value>) {
        let active: Vec<&Value> = pool.iter().filter(|a| util::s(a, "status") == "active").collect();
        let head = active.first().cloned().cloned().or_else(|| pool.first().cloned());
        let n_active = active.len();
        if let Some(o) = sess.as_object_mut() {
            o.insert("accounts".into(), Value::Array(pool.clone()));
            match head {
                Some(h) => {
                    o.insert("token".into(), h["token"].clone());
                    for (k, src) in [("user_id", "user_id"), ("name", "name"), ("label", "label"), ("country", "country")] {
                        o.insert(k.into(), json!(util::s(&h, src)));
                    }
                    o.insert("hires".into(), json!(util::b(&h, "hires")));
                    o.insert("auth_expired".into(), json!(n_active == 0));
                    o.insert("refreshed_at".into(), json!(util::i(&h, "refreshed_at", 0)));
                }
                None => {
                    for k in ["token", "user_id", "name", "label", "country", "hires", "auth_expired", "refreshed_at"] {
                        o.remove(k);
                    }
                }
            }
        }
        self.save_session("qobuz_session", sess);
    }

    pub fn active_qobuz_count(&self) -> usize {
        let _g = self.lock.lock();
        normalize_qobuz_pool(&self.load_session("qobuz_session"), util::now_secs()).iter().filter(|a| util::s(a, "status") == "active").count()
    }

    pub fn qobuz_remove_account(&self, account_id: &str) -> Value {
        let target = account_id.trim();
        {
            let _g = self.lock.lock();
            let mut sess = self.load_session("qobuz_session");
            let mut pool = normalize_qobuz_pool(&sess, util::now_secs());
            if target == "__dead__" {
                pool.retain(|a| ["active", "cooldown"].contains(&util::s(a, "status").as_str()));
            } else if !target.is_empty() {
                pool.retain(|a| util::s(a, "id") != target);
            }
            self.persist_qobuz_pool(&mut sess, pool);
        }
        self.status_summary()
    }

    pub fn qobuz_logout(&self) -> Value {
        {
            let _g = self.lock.lock();
            let old = self.load_session("qobuz_session");
            let mut kept = Map::new();
            for k in ["app_id", "secrets", "secret", "private_key", "scraped_at"] {
                if let Some(v) = old.get(k) {
                    kept.insert(k.into(), v.clone());
                }
            }
            self.save_session("qobuz_session", &Value::Object(kept));
        }
        self.status_summary()
    }

    fn ensure_qobuz_app_credentials(&self, force: bool) -> ApiResult<(String, Vec<String>)> {
        let mut sess = self.load_session("qobuz_session");
        let now = util::now_secs();
        if !force && util::b(&sess, "app_id") && util::b(&sess, "secrets") && now - util::i(&sess, "scraped_at", 0) < 3 * 86400 {
            let secret = util::s(&sess, "secret");
            let mut c = if secret.is_empty() { vec![] } else { vec![secret.clone()] };
            c.extend(util::as_arr(sess.get("secrets")).iter().map(util::py_str).filter(|s| *s != secret));
            return Ok((util::s(&sess, "app_id"), c));
        }
        let html = self.qobuz_client().get("https://play.qobuz.com/login").timeout(Duration::from_secs(32)).send()?.text()?;
        let bundle = BUNDLE.captures(&html).ok_or_else(|| rt_err("无法获取 Qobuz Web 播放器脚本，请检查代理或网络"))?[1].to_string();
        let js = self.qobuz_client().get(format!("https://play.qobuz.com{bundle}")).timeout(Duration::from_secs(47)).send()?.text()?;
        let app = APP.captures(&js).ok_or_else(|| rt_err("Qobuz 脚本中未找到 app_id"))?;
        let app_id = app[1].to_string();
        let fallback_secret = app[2].to_string();
        let private_key = PK.captures(&js).map(|c| c[1].to_string()).unwrap_or_else(|| "6lz8C03UDIC7".into());
        let mut zones: Vec<String> = Vec::new();
        let mut seeds: std::collections::HashMap<String, Vec<String>> = Default::default();
        for c in SEED.captures_iter(&js) {
            let z = c[2].to_string();
            if !seeds.contains_key(&z) {
                zones.push(z.clone());
            }
            seeds.insert(z, vec![c[1].to_string()]);
        }
        if zones.len() >= 2 {
            zones.swap(0, 1);
        }
        let zone_pat = zones
            .iter()
            .map(|z| {
                let mut c = z.chars();
                c.next().map(|f| f.to_uppercase().collect::<String>() + c.as_str()).unwrap_or_default()
            })
            .collect::<Vec<_>>()
            .join("|");
        let mut out: Vec<String> = Vec::new();
        if !zone_pat.is_empty() {
            let re = rx(&format!(r#"name:"\w+/({zone_pat})",info:"([\w=]+)",extras:"([\w=]+)""#));
            for c in re.captures_iter(&js) {
                let zl = c[1].to_lowercase();
                if let Some(v) = seeds.get_mut(&zl) {
                    v.push(c[2].to_string());
                    v.push(c[3].to_string());
                }
            }
        }
        for z in &zones {
            let joined: String = seeds[z].concat();
            if joined.len() > 44 {
                if let Ok(dec) = base64::engine::general_purpose::STANDARD.decode(&joined[..joined.len() - 44]) {
                    if let Ok(sec) = String::from_utf8(dec) {
                        if SECRET_OK.is_match(&sec) && !out.contains(&sec) {
                            out.push(sec);
                        }
                    }
                }
            }
        }
        if out.is_empty() {
            out.push(fallback_secret);
        }
        sess["app_id"] = json!(app_id);
        sess["secrets"] = json!(out);
        sess["private_key"] = json!(private_key);
        sess["scraped_at"] = json!(now);
        self.save_session("qobuz_session", &sess);
        Ok((app_id, out))
    }

    pub fn qobuz_oauth_url(&self) -> ApiResult<Value> {
        let (app_id, _) = self.ensure_qobuz_app_credentials(false)?;
        Ok(json!({
            "oauthUrl": format!("https://www.qobuz.com/signin/oauth?ext_app_id={app_id}&redirect_url=https%3A%2F%2Fplay.qobuz.com%2Fdiscover"),
            "webPlayerUrl": "https://play.qobuz.com/login",
        }))
    }

    fn qobuz_headers(rb: RequestBuilder, app_id: &str, token: &str, extended: bool) -> RequestBuilder {
        let mut rb = rb
            .header("X-App-Id", app_id)
            .header("Origin", "https://play.qobuz.com")
            .header("Referer", "https://play.qobuz.com/")
            .header("Accept", "application/json, text/plain, */*");
        if extended {
            rb = rb
                .header("Accept-Language", "fr-FR,fr;q=0.9,en-US;q=0.7")
                .header("Sec-Fetch-Site", "same-site")
                .header("Sec-Fetch-Mode", "cors")
                .header("Sec-Fetch-Dest", "empty");
        } else {
            rb = rb.header("Accept-Language", "fr-FR,fr;q=0.9,en-US;q=0.8,en;q=0.7");
        }
        if !token.is_empty() {
            rb = rb.header("X-User-Auth-Token", token);
        }
        rb
    }

    fn refresh_single_qobuz_account(&self, acct: &mut Value, app_id: &str, force: bool) -> bool {
        let tok = util::st(acct, "token");
        if tok.is_empty() {
            return false;
        }
        let now = util::now_secs();
        if !force && now - util::i(acct, "refreshed_at", 0) < 1200 {
            return util::s(acct, "status") == "active";
        }
        let rb = self
            .qobuz_client()
            .post("https://www.qobuz.com/api.json/0.2/user/login")
            .query(&[("app_id", app_id), ("extra", "partner")])
            .form(&[("extra", "partner")])
            .timeout(Duration::from_secs(32));
        if let Ok(resp) = Self::qobuz_headers(rb, app_id, &tok, false).send() {
            let s = resp.status().as_u16();
            let j: Value = resp.json().unwrap_or(json!({}));
            match s {
                200 => {
                    let nt = util::st(&j, "user_auth_token");
                    if !nt.is_empty() {
                        acct["token"] = json!(nt);
                    }
                    if let Some(u @ Value::Object(_)) = j.get("user") {
                        let cred = obj_or_empty(u.get("credential"));
                        let params = obj_or_empty(cred.get("parameters"));
                        let lbl = {
                            let l = first_of(&cred, &["label", "description"]);
                            let l = if l.is_empty() { util::s(&params, "shortLabel") } else { l };
                            if l.is_empty() { util::s(acct, "label") } else { l }
                        };
                        let low = lbl.to_lowercase();
                        acct["hires"] = json!(util::b(&params, "hires_streaming") || low.contains("studio") || low.contains("sublime") || util::b(acct, "hires"));
                        acct["label"] = json!(lbl);
                        let name = { let n = first_of(u, &["email", "login", "display_name"]); if n.is_empty() { util::s(acct, "name") } else { n } };
                        acct["name"] = json!(name);
                        let c = { let c = first_of(u, &["country_code", "countryCode"]); if c.is_empty() { util::s(acct, "country") } else { c } };
                        acct["country"] = json!(c);
                    }
                    acct["status"] = json!("active");
                    acct["refreshed_at"] = json!(now);
                    acct["last_error"] = json!("");
                    return true;
                }
                401 => {
                    acct["status"] = json!("expired");
                    acct["last_error"] = json!("HTTP 401 令牌过期");
                    return false;
                }
                403 if util::s(&j, "error_code") == "USER_BLOCKED" || util::s(&j, "message").to_lowercase().contains("blocked") => {
                    acct["status"] = json!("blocked");
                    acct["last_error"] = json!("USER_BLOCKED 官方封禁");
                    return false;
                }
                _ => {}
            }
        }
        util::s(acct, "status") == "active"
    }

    pub fn qobuz_refresh_session(&self, force: bool) -> bool {
        let _r = self.qobuz_refresh_lock.lock();
        let Ok((app_id, _)) = self.ensure_qobuz_app_credentials(false) else { return false };
        let mut pool = {
            let _g = self.lock.lock();
            normalize_qobuz_pool(&self.load_session("qobuz_session"), util::now_secs())
        };
        if pool.is_empty() {
            return false;
        }
        let (mut any_ok, mut updates) = (false, Vec::<(String, i64, Value)>::new());
        for acct in pool.iter_mut() {
            if !["active", "cooldown"].contains(&util::s(acct, "status").as_str()) && !force {
                continue;
            }
            let prev_refreshed = util::i(acct, "refreshed_at", 0);
            let prev = (acct.get("token").cloned(), acct.get("status").cloned(), acct.get("refreshed_at").cloned());
            if self.refresh_single_qobuz_account(acct, &app_id, force) {
                any_ok = true;
            }
            if (acct.get("token").cloned(), acct.get("status").cloned(), acct.get("refreshed_at").cloned()) != prev {
                updates.push((util::s(acct, "id"), prev_refreshed, acct.clone()));
            }
            std::thread::sleep(Duration::from_millis(300));
        }
        if !updates.is_empty() {
            let _g = self.lock.lock();
            let mut cur = self.load_session("qobuz_session");
            let mut latest = normalize_qobuz_pool(&cur, util::now_secs());
            if merge_qobuz_refresh_updates(&mut latest, &updates) {
                self.persist_qobuz_pool(&mut cur, latest);
            }
        }
        any_ok
    }

    fn update_pool_account(&self, acct_id: &str, f: impl FnOnce(&mut Value)) {
        let _g = self.lock.lock();
        let mut sess = self.load_session("qobuz_session");
        let mut pool = normalize_qobuz_pool(&sess, util::now_secs());
        if let Some(a) = pool.iter_mut().find(|a| util::s(a, "id") == acct_id) {
            f(a);
        }
        self.persist_qobuz_pool(&mut sess, pool);
    }

    fn record_track_region(&self, native_id: i64, region: &str) {
        let r = normalize_region(region);
        if native_id <= 0 || r.is_empty() {
            return;
        }
        let mut map = self.qobuz_track_regions.lock();
        if map.len() >= 4096 && !map.contains_key(&native_id) {
            let drop_n = map.len() / 2;
            let keys: Vec<i64> = map.keys().take(drop_n).copied().collect();
            for k in keys {
                map.remove(&k);
            }
        }
        let entry = map.entry(native_id).or_default();
        if !entry.contains(&r) {
            if entry.len() >= 8 {
                entry.remove(0);
            }
            entry.push(r);
        }
    }

    fn preferred_track_regions(&self, native_id: i64) -> Vec<String> {
        self.qobuz_track_regions.lock().get(&native_id).cloned().unwrap_or_default()
    }

    fn record_album_region(&self, raw_album_id: &str, region: &str) {
        let aid = raw_album_id.trim();
        let r = normalize_region(region);
        if aid.is_empty() || r.is_empty() {
            return;
        }
        let mut map = self.qobuz_album_regions.lock();
        if map.len() >= 4096 && !map.contains_key(aid) {
            let drop_n = map.len() / 2;
            let keys: Vec<String> = map.keys().take(drop_n).cloned().collect();
            for k in keys {
                map.remove(&k);
            }
        }
        let entry = map.entry(aid.to_string()).or_default();
        if !entry.contains(&r) {
            if entry.len() >= 8 {
                entry.remove(0);
            }
            entry.push(r);
        }
    }

    fn preferred_album_regions(&self, raw_album_id: &str) -> Vec<String> {
        self.qobuz_album_regions.lock().get(raw_album_id.trim()).cloned().unwrap_or_default()
    }

    fn qobuz_attempt_account(
        &self,
        app_id: &str,
        path: &str,
        params: &[(&str, String)],
        post: bool,
        count_usage: bool,
        acct: &mut Value,
    ) -> QobuzAttempt {
        let send = |tok: &str| -> Result<Response, String> {
            let mut q: Vec<(String, String)> = vec![("app_id".into(), app_id.to_string())];
            q.extend(params.iter().map(|(k, v)| (k.to_string(), v.clone())));
            let url = format!("https://www.qobuz.com/api.json/0.2/{}", path.trim_start_matches('/'));
            let rb = if post { self.qobuz_client().post(&url).form(&q) } else { self.qobuz_client().get(&url).query(&q) };
            Self::qobuz_headers(rb.timeout(Duration::from_secs(32)), app_id, tok, true)
                .send()
                .map_err(|e| format!("连接 Qobuz 失败: {e}"))
        };
        let aid = util::s(acct, "id");
        if path != "user/login"
            && util::now_secs() - util::i(acct, "refreshed_at", 0) > 1500
            && self.refresh_single_qobuz_account(acct, app_id, false)
        {
            let snap = acct.clone();
            self.update_pool_account(&aid, |a| merge_into(a, &snap));
        }
        let resp = match send(&util::s(acct, "token")) {
            Ok(r) => r,
            Err(e) => return QobuzAttempt::NetErr(e),
        };
        let status = resp.status().as_u16();
        let retry_after = resp.headers().get("Retry-After").and_then(|v| v.to_str().ok()).and_then(|v| v.parse::<i64>().ok());
        let j: Value = resp.json().unwrap_or(json!({}));
        if status == 200 {
            if count_usage && !util::b(&j, "sample") {
                self.update_pool_account(&aid, |a| {
                    a["used_count"] = json!(util::i(a, "used_count", 0) + 1);
                    a["last_error"] = json!("");
                });
            }
            return QobuzAttempt::Ok(j);
        }
        let msg = util::s(&j, "message");
        let code = util::s(&j, "error_code");
        if status == 429 {
            let cd = retry_after.unwrap_or(120).clamp(60, 600);
            self.update_pool_account(&aid, |a| {
                a["status"] = json!("cooldown");
                a["cooldown_until"] = json!(util::now_secs() + cd);
                a["last_error"] = json!(format!("HTTP 429 限流冷却({cd}s)"));
            });
            return QobuzAttempt::RetryOther(format!("Qobuz 请求频率受限 (HTTP 429)，账号已进入 {cd}s 冷却"));
        }
        if status == 401 && path != "user/login" {
            if self.refresh_single_qobuz_account(acct, app_id, true) {
                let snap = acct.clone();
                self.update_pool_account(&aid, |a| merge_into(a, &snap));
                if let Ok(r2) = send(&util::s(acct, "token")) {
                    if r2.status().as_u16() == 200 {
                        let d2: Value = r2.json().unwrap_or(json!({}));
                        if count_usage && !util::b(&d2, "sample") {
                            self.update_pool_account(&aid, |a| a["used_count"] = json!(util::i(a, "used_count", 0) + 1));
                        }
                        return QobuzAttempt::Ok(d2);
                    }
                }
            }
            self.update_pool_account(&aid, |a| {
                a["status"] = json!("expired");
                a["last_error"] = json!("HTTP 401 令牌失效");
            });
            return QobuzAttempt::RetryOther("Qobuz 号池账号登录令牌已过期 (HTTP 401)，请补充或更新 localuser".into());
        }
        if code == "USER_BLOCKED" || msg.to_lowercase().contains("account is blocked") {
            self.update_pool_account(&aid, |a| {
                a["status"] = json!("blocked");
                a["last_error"] = json!("USER_BLOCKED 官方封禁");
            });
            return QobuzAttempt::RetryOther("Qobuz 号池内所有账号均已被官方风控封禁 (USER_BLOCKED)，请添加新的 Qobuz 账号".into());
        }
        QobuzAttempt::HttpErr(
            status,
            format!("Qobuz 请求失败 (HTTP {status}){}", if msg.is_empty() { String::new() } else { format!(": {msg}") }),
        )
    }

    fn qobuz_active_region_groups(&self, preferred_regions: &[String], prefer_hires: bool) -> ApiResult<Vec<(String, Vec<Value>)>> {
        let pool = {
            let _g = self.lock.lock();
            let mut sess = self.load_session("qobuz_session");
            let pool = normalize_qobuz_pool(&sess, util::now_secs());
            if pool.is_empty() {
                return Err(rt_err("请先在「流媒体账号与代理」中添加 Qobuz 账号"));
            }
            self.persist_qobuz_pool(&mut sess, pool.clone());
            pool
        };
        let rr_start = {
            let mut rr = self.qobuz_rr.lock();
            let cur = *rr;
            if !pool.is_empty() {
                *rr = (cur + 1) % pool.len();
            }
            cur
        };
        let groups = group_qobuz_pool_by_region(&pool, rr_start, preferred_regions, prefer_hires);
        if groups.is_empty() {
            return Err(rt_err("Qobuz 号池内暂无可用账号（均已过期或被风控封禁），请补充新的 Qobuz 账号"));
        }
        Ok(groups)
    }

    /// Query one active account per distinct region in parallel and return all successful (region, response) pairs.
    fn qobuz_call_all_regions(&self, path: &str, params: &[(&str, String)]) -> ApiResult<Vec<(String, Value)>> {
        let (app_id, _) = self.ensure_qobuz_app_credentials(false)?;
        let groups = self.qobuz_active_region_groups(&[], false)?;
        if groups.len() == 1 {
            let region = groups[0].0.clone();
            let val = self.qobuz_call(path, params, true, false, "", false)?;
            return Ok(vec![(region, val)]);
        }
        let results: Vec<Result<(String, Value), String>> = std::thread::scope(|s| {
            let handles: Vec<_> = groups
                .into_iter()
                .map(|(region, mut accounts)| {
                    let app_id = app_id.as_str();
                    s.spawn(move || {
                        let mut last_err = String::new();
                        for acct in accounts.iter_mut() {
                            match self.qobuz_attempt_account(app_id, path, params, false, false, acct) {
                                QobuzAttempt::Ok(v) => return Ok((region, v)),
                                QobuzAttempt::RetryOther(e) => last_err = e,
                                QobuzAttempt::HttpErr(_, e) | QobuzAttempt::NetErr(e) => return Err(e),
                            }
                        }
                        Err(if last_err.is_empty() { "Qobuz 请求失败".into() } else { last_err })
                    })
                })
                .collect();
            handles
                .into_iter()
                .map(|h| h.join().unwrap_or_else(|_| Err("Qobuz 分区查询线程异常".into())))
                .collect()
        });
        let mut ok_list = Vec::new();
        let mut first_err = String::new();
        for r in results {
            match r {
                Ok(pair) => ok_list.push(pair),
                Err(e) if first_err.is_empty() => first_err = e,
                Err(_) => {}
            }
        }
        if ok_list.is_empty() {
            return Err(rt_err(if first_err.is_empty() { "Qobuz 多区查询失败".into() } else { first_err }));
        }
        Ok(ok_list)
    }

    /// Call an endpoint preferring specific regions first, failing over across other regions on 403/404.
    fn qobuz_call_region_failover(
        &self,
        path: &str,
        params: &[(&str, String)],
        preferred_regions: &[String],
        prefer_hires: bool,
    ) -> ApiResult<(String, Value)> {
        let (app_id, _) = self.ensure_qobuz_app_credentials(false)?;
        let groups = self.qobuz_active_region_groups(preferred_regions, prefer_hires)?;
        let mut last_err = String::new();
        for (region, mut accounts) in groups {
            for acct in accounts.iter_mut() {
                match self.qobuz_attempt_account(&app_id, path, params, false, false, acct) {
                    QobuzAttempt::Ok(v) => return Ok((region, v)),
                    QobuzAttempt::RetryOther(e) => last_err = e,
                    QobuzAttempt::HttpErr(403 | 404, e) => {
                        last_err = e;
                        break; // Geo-restricted or missing in this region; try next region.
                    }
                    QobuzAttempt::HttpErr(_, e) | QobuzAttempt::NetErr(e) => return Err(rt_err(e)),
                }
            }
        }
        Err(rt_err(if last_err.is_empty() { "Qobuz 请求失败".into() } else { last_err }))
    }

    /// Call the Qobuz API. Authenticated calls round-robin across the active account pool with
    /// failover on 429 (cooldown), 401 (renew once, then expire) and USER_BLOCKED (quarantine).
    pub fn qobuz_call(&self, path: &str, params: &[(&str, String)], auth_required: bool, post: bool, fixed_token: &str, count_usage: bool) -> ApiResult<Value> {
        let (app_id, _) = self.ensure_qobuz_app_credentials(false)?;
        let send = |tok: &str| -> ApiResult<Response> {
            let mut q: Vec<(String, String)> = vec![("app_id".into(), app_id.clone())];
            q.extend(params.iter().map(|(k, v)| (k.to_string(), v.clone())));
            let url = format!("https://www.qobuz.com/api.json/0.2/{}", path.trim_start_matches('/'));
            let rb = if post { self.qobuz_client().post(&url).form(&q) } else { self.qobuz_client().get(&url).query(&q) };
            Ok(Self::qobuz_headers(rb.timeout(Duration::from_secs(32)), &app_id, tok, true).send()?)
        };
        let fail_msg = |status: u16, j: &Value| -> ApiError {
            let msg = util::s(j, "message");
            if util::s(j, "error_code") == "USER_BLOCKED" || msg.to_lowercase().contains("account is blocked") {
                return rt_err("该 Qobuz 账号已被官方风控封禁 (USER_BLOCKED)");
            }
            rt_err(format!("Qobuz 请求失败 (HTTP {status}){}", if msg.is_empty() { String::new() } else { format!(": {msg}") }))
        };
        if !auth_required || !fixed_token.is_empty() {
            let resp = send(if auth_required { fixed_token } else { "" })?;
            let s = resp.status().as_u16();
            let j: Value = resp.json().unwrap_or(json!({}));
            if s >= 400 {
                return Err(fail_msg(s, &j));
            }
            return Ok(j);
        }
        let mut tried: HashSet<String> = HashSet::new();
        let mut last_err = String::new();
        let prefer_hires = path == "track/getFileUrl";
        for _ in 0..16 {
            let acct = {
                let _g = self.lock.lock();
                let mut sess = self.load_session("qobuz_session");
                let pool = normalize_qobuz_pool(&sess, util::now_secs());
                if pool.is_empty() {
                    return Err(rt_err("请先在「流媒体账号与代理」中添加 Qobuz 账号"));
                }
                let picked = self.pick_next_qobuz_account(&pool, &tried, prefer_hires);
                if picked.is_some() {
                    self.persist_qobuz_pool(&mut sess, pool);
                }
                picked
            };
            let Some(mut acct) = acct else {
                return Err(rt_err(if last_err.is_empty() { "Qobuz 号池内暂无可用账号（均已过期或被风控封禁），请补充新的 Qobuz 账号".to_string() } else { last_err }));
            };
            tried.insert(util::s(&acct, "id"));
            match self.qobuz_attempt_account(&app_id, path, params, post, count_usage, &mut acct) {
                QobuzAttempt::Ok(j) => return Ok(j),
                QobuzAttempt::RetryOther(e) => {
                    last_err = e;
                    continue;
                }
                QobuzAttempt::HttpErr(_, e) | QobuzAttempt::NetErr(e) => return Err(rt_err(e)),
            }
        }
        Err(rt_err(if last_err.is_empty() { "Qobuz 号池请求失败".to_string() } else { last_err }))
    }

    fn pick_next_qobuz_account(&self, pool: &[Value], exclude: &HashSet<String>, prefer_hires: bool) -> Option<Value> {
        let n = pool.len();
        if n == 0 {
            return None;
        }
        let mut rr = self.qobuz_rr.lock();
        let mut cands: Vec<(usize, &Value)> = (0..n)
            .map(|o| (*rr + o) % n)
            .map(|i| (i, &pool[i]))
            .filter(|(_, a)| util::s(a, "status") == "active" && !exclude.contains(&util::s(a, "id")))
            .collect();
        if cands.is_empty() {
            return None;
        }
        if prefer_hires {
            let h: Vec<(usize, &Value)> = cands.iter().filter(|(_, a)| util::b(a, "hires")).cloned().collect();
            if !h.is_empty() {
                cands = h;
            }
        }
        let (idx, a) = cands[0];
        *rr = (idx + 1) % n;
        Some(a.clone())
    }

    fn verify_and_upsert_qobuz_entry(&self, chunk: &str, fallback_uid: &str) -> ApiResult<(Value, bool)> {
        let parsed = parse_qobuz_paste(chunk);
        self.ensure_qobuz_app_credentials(false)?;
        let sess = self.load_session("qobuz_session");
        let (mut tok, uid);
        if util::b(&parsed, "code") {
            let pk = { let p = util::s(&sess, "private_key"); if p.is_empty() { "6lz8C03UDIC7".to_string() } else { p } };
            let cb = self.qobuz_call("oauth/callback", &[("code", util::s(&parsed, "code")), ("private_key", pk)], false, false, "", false)?;
            tok = first_of(&cb, &["token", "user_auth_token"]).trim().to_string();
            uid = { let u = first_of(&cb, &["user_id", "userId"]); if u.is_empty() { fallback_uid.to_string() } else { u } }.trim().to_string();
            if tok.is_empty() {
                return Err(rt_err("Qobuz 授权码已失效或已被网页端消费，请复制 localuser 内容登录"));
            }
        } else if util::b(&parsed, "token") {
            tok = util::s(&parsed, "token");
            uid = if fallback_uid.is_empty() { util::s(&parsed, "user_id") } else { fallback_uid.to_string() }.trim().to_string();
        } else {
            return util::fail(400, "无法识别粘贴的 Qobuz 凭证，请粘贴 play.qobuz.com 的 localuser 内容或 X-User-Auth-Token");
        }
        let mut user: Option<Value> = None;
        if !uid.is_empty() {
            match self.qobuz_call("user/get", &[("user_id", uid.clone())], true, false, &tok, false) {
                Ok(u) => user = Some(u).filter(util::truthy),
                Err(e) if e.message.contains("USER_BLOCKED") || e.message.contains("401") => return Err(e),
                Err(_) => {}
            }
        }
        if user.is_none() {
            match self.qobuz_call("user/login", &[("extra", "partner".into())], true, true, &tok, false) {
                Ok(res) => {
                    user = res.get("user").cloned().filter(util::truthy);
                    if util::b(&res, "user_auth_token") {
                        tok = util::st(&res, "user_auth_token");
                    }
                }
                Err(e) if e.message.contains("USER_BLOCKED") => return Err(e),
                Err(_) => {}
            }
        }
        if user.is_none() {
            self.qobuz_call("favorite/getUserFavorites", &[("type", "albums".into()), ("limit", "1".into())], true, false, &tok, false)?;
            user = Some(match parsed.get("user_obj") {
                Some(u @ Value::Object(_)) => u.clone(),
                _ => json!({"id": uid, "name": if uid.is_empty() { format!("Qobuz-{}", util::clip(&tok, 6)) } else { uid.clone() }}),
            });
        }
        Ok(self.upsert_qobuz_pool_account(&tok, &user.unwrap_or(json!({}))))
    }

    pub fn qobuz_login(&self, email: &str, password: &str, user_auth_token: &str, user_id: &str) -> ApiResult<Value> {
        let raw = user_auth_token.trim();
        if !raw.is_empty() {
            let chunks = split_qobuz_batch_paste(raw);
            let (mut added, mut updated, mut errors, mut names) = (0usize, 0usize, Vec::<String>::new(), Vec::<String>::new());
            for ch in &chunks {
                match self.verify_and_upsert_qobuz_entry(ch, if chunks.len() == 1 { user_id } else { "" }) {
                    Ok((entry, is_new)) => {
                        if is_new {
                            added += 1;
                        } else {
                            updated += 1;
                        }
                        let nm = util::s(&entry, "name");
                        let cc = util::s(&entry, "country");
                        let desc = if !cc.is_empty() { format!("{nm} ({cc})") } else { nm };
                        if !desc.is_empty() {
                            names.push(desc);
                        }
                    }
                    Err(e) => errors.push(e.message),
                }
            }
            if added == 0 && updated == 0 && !errors.is_empty() {
                return Err(rt_err(errors[0].clone()));
            }
            let mut st = self.status_summary();
            st["addedCount"] = json!(added);
            st["updatedCount"] = json!(updated);
            st["importedNames"] = json!(names);
            if !errors.is_empty() {
                st["partialErrors"] = json!(errors);
            }
            return Ok(st);
        }
        if email.trim().is_empty() || password.is_empty() {
            return util::fail(400, "请先在 play.qobuz.com 登录并粘贴 localuser / Token（支持多行批量导入多个账号）");
        }
        let pwd = if MD5_HEX.is_match(password) { password.to_string() } else { util::md5_hex(password) };
        let res = self
            .qobuz_call("user/login", &[("email", email.trim().into()), ("password", pwd)], false, false, "", false)
            .map_err(|e| {
                if e.message.contains("401") || e.message.to_lowercase().contains("authentication is required") {
                    rt_err("Qobuz 官方现已停用第三方密码直连 API（即使密码正确也会返回 401）。请点击「1. 打开 Qobuz 网页版登录」，再复制 localuser 或 Token 粘贴加入号池！")
                } else {
                    e
                }
            })?;
        let tok = util::s(&res, "user_auth_token");
        if tok.is_empty() {
            return Err(rt_err("Qobuz 登录未返回有效 Token"));
        }
        let (entry, is_new) = self.upsert_qobuz_pool_account(&tok, &obj_or_empty(res.get("user")));
        let mut st = self.status_summary();
        st["addedCount"] = json!(usize::from(is_new));
        st["updatedCount"] = json!(usize::from(!is_new));
        let nm = util::s(&entry, "name");
        let cc = util::s(&entry, "country");
        let desc = if !cc.is_empty() { format!("{nm} ({cc})") } else { nm };
        st["importedNames"] = json!(if desc.is_empty() { vec![] } else { vec![desc] });
        Ok(st)
    }

    fn upsert_qobuz_pool_account(&self, token: &str, user: &Value) -> (Value, bool) {
        let cred = user.get("credential").cloned().unwrap_or(Value::Null);
        let params = obj_or_empty(cred.get("parameters"));
        let label = { let l = first_of(&cred, &["label", "description"]); if l.is_empty() { util::s(&params, "shortLabel") } else { l } };
        let low = label.to_lowercase();
        let is_hires = util::b(&params, "hires_streaming") || low.contains("studio") || low.contains("sublime") || !util::truthy(&cred);
        let uid = util::st(user, "id");
        let disp = {
            let d = first_of(user, &["email", "login", "display_name", "name"]);
            if !d.is_empty() { d } else if !uid.is_empty() { uid.clone() } else { format!("Qobuz-{}", util::clip(token, 6)) }
        };
        let country = first_of(user, &["country_code", "countryCode"]);
        let aid = if !uid.is_empty() { format!("qbz_{uid}") } else { format!("qbz_{}", &util::sha1_hex(format!("{disp}:{token}"))[..10]) };
        let now = util::now_secs();
        let _g = self.lock.lock();
        let mut sess = self.load_session("qobuz_session");
        let mut pool = normalize_qobuz_pool(&sess, now);
        let pos = pool.iter().position(|e| (!uid.is_empty() && util::s(e, "user_id") == uid) || util::s(e, "id") == aid || util::s(e, "token") == token);
        let (entry, is_new) = match pos {
            Some(i) => {
                let m = &mut pool[i];
                let keep = |m: &Value, k: &str, new: &str| if new.is_empty() { util::s(m, k) } else { new.to_string() };
                let (u2, l2, c2) = (keep(m, "user_id", &uid), keep(m, "label", &label), keep(m, "country", &country));
                for (k, v) in [
                    ("id", json!(aid)), ("token", json!(token)), ("user_id", json!(u2)), ("name", json!(disp)), ("label", json!(l2)),
                    ("country", json!(c2)), ("hires", json!(is_hires)), ("status", json!("active")), ("cooldown_until", json!(0)),
                    ("refreshed_at", json!(now)), ("last_error", json!("")),
                ] {
                    m[k] = v;
                }
                (m.clone(), false)
            }
            None => {
                let e = json!({
                    "id": aid, "token": token, "user_id": uid, "name": disp, "label": label, "country": country, "hires": is_hires,
                    "status": "active", "cooldown_until": 0, "refreshed_at": now, "used_count": 0, "last_error": "",
                });
                pool.push(e.clone());
                (e, true)
            }
        };
        self.persist_qobuz_pool(&mut sess, pool);
        (entry, is_new)
    }

    pub fn qobuz_search_tracks(&self, query: &str, offset: i64) -> ApiResult<Vec<Value>> {
        let per_region = self.qobuz_call_all_regions(
            "catalog/search",
            &[("query", query.into()), ("type", "tracks".into()), ("limit", "50".into()), ("offset", offset.to_string())],
        )?;
        let mut buckets: Vec<(String, Vec<(Value, bool)>)> = Vec::with_capacity(per_region.len());
        for (region, r) in per_region {
            let mut items = Vec::new();
            for raw in util::as_arr(r.get("tracks").and_then(|t| t.get("items"))) {
                let streamable = raw.get("streamable").and_then(Value::as_bool).unwrap_or(true);
                if let Some(tr) = format_qobuz_track(raw, None) {
                    if streamable {
                        let (_, native) = classify_online_track_id(util::i(&tr, "id", 0));
                        self.record_track_region(native, &region);
                    }
                    let aid = util::s(&tr, "qobuz_album");
                    if !aid.is_empty() {
                        self.record_album_region(&aid, &region);
                    }
                    items.push((tr, streamable));
                }
            }
            buckets.push((region, items));
        }
        Ok(merge_qobuz_tracks(buckets))
    }

    pub fn qobuz_collections(&self, kind: &str, query: &str, offset: i64) -> ApiResult<Vec<Value>> {
        let k = if kind.is_empty() { "ALBUM".to_string() } else { kind.to_uppercase() };
        let mut qtype = match k.as_str() {
            "ARTIST" => "artists",
            "PLAYLIST" => "playlists",
            _ => "albums",
        };
        let per_region = if !query.trim().is_empty() {
            self.qobuz_call_all_regions(
                "catalog/search",
                &[("query", query.into()), ("type", qtype.into()), ("limit", "40".into()), ("offset", offset.to_string())],
            )?
        } else {
            qtype = "albums";
            self.qobuz_call_all_regions("album/getFeatured", &[("type", "new-releases-full".into()), ("limit", "40".into())])?
        };
        let mut buckets: Vec<(String, Vec<Value>)> = Vec::with_capacity(per_region.len());
        for (region, r) in per_region {
            let mut items = Vec::new();
            for raw in util::as_arr(r.get(qtype).and_then(|t| t.get("items"))) {
                if let Some(col) = format_qobuz_collection(raw, &k) {
                    if qtype == "albums" {
                        let raw_id = util::s(&col, "id");
                        let raw_id = raw_id.strip_prefix("qobuz:").unwrap_or(&raw_id);
                        self.record_album_region(raw_id, &region);
                    }
                    items.push(col);
                }
            }
            buckets.push((region, items));
        }
        Ok(merge_qobuz_collections(buckets))
    }

    pub fn qobuz_collection_tracks(&self, kind: &str, cid: &str, offset: i64) -> ApiResult<Vec<Value>> {
        let raw = cid.strip_prefix("qobuz:").unwrap_or(cid).to_string();
        match (if kind.is_empty() { "ALBUM".to_string() } else { kind.to_uppercase() }).as_str() {
            "ALBUM" => {
                let pref = self.preferred_album_regions(&raw);
                let (app_id, _) = self.ensure_qobuz_app_credentials(false)?;
                let groups = self.qobuz_active_region_groups(&pref, false)?;
                let mut best: Option<(String, Vec<Value>)> = None;
                let mut last_err = String::new();
                for (region, mut accounts) in groups {
                    for acct in accounts.iter_mut() {
                        match self.qobuz_attempt_account(
                            &app_id,
                            "album/get",
                            &[("album_id", raw.clone()), ("limit", "500".into())],
                            false,
                            false,
                            acct,
                        ) {
                            QobuzAttempt::Ok(alb) => {
                                let raw_items = util::as_arr(alb.get("tracks").and_then(|t| t.get("items")));
                                let any_streamable = raw_items.iter().any(|x| x.get("streamable").and_then(Value::as_bool).unwrap_or(true));
                                let mapped = map_tracks(raw_items, |x| format_qobuz_track(x, Some(&alb)));
                                if !mapped.is_empty() && any_streamable {
                                    self.record_album_region(&raw, &region);
                                    for tr in &mapped {
                                        let (_, native) = classify_online_track_id(util::i(tr, "id", 0));
                                        self.record_track_region(native, &region);
                                    }
                                    return Ok(mapped);
                                }
                                if !mapped.is_empty() && best.is_none() {
                                    best = Some((region.clone(), mapped));
                                }
                                break; // Try another region where album tracks may be streamable.
                            }
                            QobuzAttempt::RetryOther(e) => last_err = e,
                            QobuzAttempt::HttpErr(403 | 404, e) => {
                                last_err = e;
                                break;
                            }
                            QobuzAttempt::HttpErr(_, e) | QobuzAttempt::NetErr(e) => return Err(rt_err(e)),
                        }
                    }
                }
                if let Some((region, mapped)) = best {
                    self.record_album_region(&raw, &region);
                    return Ok(mapped);
                }
                Err(rt_err(if last_err.is_empty() { "找不到该 Qobuz 专辑".into() } else { last_err }))
            }
            "ARTIST" => {
                let per_region = self.qobuz_call_all_regions(
                    "artist/get",
                    &[("artist_id", raw), ("extra", "tracks".into()), ("limit", "50".into())],
                )?;
                let mut buckets = Vec::with_capacity(per_region.len());
                for (region, a) in per_region {
                    let mut items = Vec::new();
                    for raw_t in util::as_arr(a.get("tracks").and_then(|t| t.get("items"))) {
                        let streamable = raw_t.get("streamable").and_then(Value::as_bool).unwrap_or(true);
                        if let Some(tr) = format_qobuz_track(raw_t, None) {
                            if streamable {
                                let (_, native) = classify_online_track_id(util::i(&tr, "id", 0));
                                self.record_track_region(native, &region);
                            }
                            items.push((tr, streamable));
                        }
                    }
                    buckets.push((region, items));
                }
                Ok(merge_qobuz_tracks(buckets))
            }
            _ => {
                let (region, p) = self.qobuz_call_region_failover(
                    "playlist/get",
                    &[("playlist_id", raw), ("extra", "tracks".into()), ("limit", "100".into()), ("offset", offset.to_string())],
                    &[],
                    false,
                )?;
                let mapped = map_tracks(util::as_arr(p.get("tracks").and_then(|t| t.get("items"))), |x| format_qobuz_track(x, None));
                for tr in &mapped {
                    let (_, native) = classify_online_track_id(util::i(tr, "id", 0));
                    self.record_track_region(native, &region);
                }
                Ok(mapped)
            }
        }
    }

    pub fn qobuz_artist_albums(&self, cid: &str) -> ApiResult<Vec<Value>> {
        let raw = cid.strip_prefix("qobuz:").unwrap_or(cid).to_string();
        let per_region = self.qobuz_call_all_regions(
            "artist/get",
            &[("artist_id", raw), ("extra", "albums".into()), ("limit", "80".into())],
        )?;
        let mut buckets: Vec<(String, Vec<Value>)> = Vec::with_capacity(per_region.len());
        for (region, a) in per_region {
            let mut items = Vec::new();
            for raw_alb in util::as_arr(a.get("albums").and_then(|t| t.get("items"))) {
                if let Some(col) = format_qobuz_collection(raw_alb, "ALBUM") {
                    let id_str = util::s(&col, "id");
                    let raw_id = id_str.strip_prefix("qobuz:").unwrap_or(&id_str);
                    self.record_album_region(raw_id, &region);
                    items.push(col);
                }
            }
            buckets.push((region, items));
        }
        Ok(merge_qobuz_collections(buckets))
    }

    pub fn qobuz_track_info(&self, track_id: i64) -> ApiResult<Value> {
        let (_, native) = classify_online_track_id(track_id);
        let pref = self.preferred_track_regions(native);
        let (region, raw) = self.qobuz_call_region_failover("track/get", &[("track_id", native.to_string())], &pref, false)?;
        if raw.get("streamable").and_then(Value::as_bool).unwrap_or(true) {
            self.record_track_region(native, &region);
        }
        format_qobuz_track(&raw, None).ok_or_else(|| rt_err("找不到该 Qobuz 曲目"))
    }

    pub fn qobuz_resolve_stream(&self, track_id: i64, format_id: i64) -> ApiResult<Value> {
        let (_, native) = classify_online_track_id(track_id);
        let pref = self.preferred_track_regions(native);
        let mut last_err = String::new();
        for round in 0..2 {
            let (app_id, secrets) = self.ensure_qobuz_app_credentials(round > 0)?;
            let groups = self.qobuz_active_region_groups(&pref, true)?;
            for sec in secrets {
                let mut sig_failed = false;
                let mut any_sample_or_geo = false;
                for (region, mut accounts) in groups.clone() {
                    for acct in accounts.iter_mut() {
                        let ts = util::now_secs().to_string();
                        let sig = util::md5_hex(format!("trackgetFileUrlformat_id{format_id}intentstreamtrack_id{native}{ts}{sec}"));
                        let params = [
                            ("request_ts", ts),
                            ("request_sig", sig),
                            ("track_id", native.to_string()),
                            ("format_id", format_id.to_string()),
                            ("intent", "stream".into()),
                        ];
                        match self.qobuz_attempt_account(&app_id, "track/getFileUrl", &params, false, true, acct) {
                            QobuzAttempt::Ok(res) => {
                                let mut sess = self.load_session("qobuz_session");
                                if util::s(&sess, "secret") != sec {
                                    sess["secret"] = json!(sec);
                                    self.save_session("qobuz_session", &sess);
                                }
                                let url = util::s(&res, "url");
                                if url.is_empty() || util::b(&res, "sample") {
                                    any_sample_or_geo = true;
                                    last_err = "Qobuz 当前区域仅返回试听片段或无完整版版权".into();
                                    break; // Try the next region in the pool!
                                }
                                self.record_track_region(native, &region);
                                let mime = { let m = util::s(&res, "mime_type"); if m.is_empty() { "audio/flac".to_string() } else { m.to_lowercase() } };
                                let ext = if mime.contains("flac") { "flac" } else { "mp3" };
                                let bd = util::i(&res, "bit_depth", if ext == "flac" { 16 } else { 0 });
                                let sr = util::py_round(util::f(&res, "sampling_rate", 44.1) * 1000.0);
                                let label = if bd != 0 { format!("Qobuz {} · {bd} bit / {} kHz", ext.to_uppercase(), khz(sr)) } else { format!("Qobuz {}", ext.to_uppercase()) };
                                return Ok(json!({
                                    "kind": "direct", "url": url, "mime": mime, "ext": ext,
                                    "bitDepth": bd, "sampleRate": sr, "resolution": label,
                                    "region": region, "overseas": true
                                }));
                            }
                            QobuzAttempt::RetryOther(e) => {
                                last_err = e;
                                continue;
                            }
                            QobuzAttempt::HttpErr(400, e) => {
                                last_err = e;
                                sig_failed = true;
                                break;
                            }
                            QobuzAttempt::HttpErr(_, e) if e.to_lowercase().contains("signature") => {
                                last_err = e;
                                sig_failed = true;
                                break;
                            }
                            QobuzAttempt::HttpErr(403 | 404, e) => {
                                any_sample_or_geo = true;
                                last_err = e;
                                break; // Geo-restricted in this region; try next region!
                            }
                            QobuzAttempt::HttpErr(_, e) | QobuzAttempt::NetErr(e) => return Err(rt_err(e)),
                        }
                    }
                    if sig_failed {
                        break;
                    }
                }
                if !sig_failed {
                    if any_sample_or_geo {
                        return Err(rt_err("Qobuz 各区账号均仅返回试听片段或无该曲目完整版版权"));
                    }
                    return Err(rt_err(if last_err.is_empty() { "Qobuz 流解析失败".into() } else { last_err }));
                }
            }
        }
        Err(rt_err(format!("Qobuz 签名密钥失效: {last_err}")))
    }

    // ------------------------------------------------------------------ NetEase

    pub fn netease_logout(&self) -> Value {
        self.save_session("netease_session", &json!({}));
        *self.netease_grant.lock() = None;
        self.status_summary()
    }

    fn netease_get(&self, endpoint: &str, params: &[(&str, String)], extra: &[(&str, String)]) -> ApiResult<Value> {
        let sess = self.load_session("netease_session");
        let session = util::s(&sess, "session");
        let mut q = url::form_urlencoded::Serializer::new(String::new());
        for (k, v) in params {
            q.append_pair(k, v);
        }
        let proof = extra.iter().find(|(k, _)| k.eq_ignore_ascii_case("X-Netease-QR-Proof")).map(|(_, v)| v.as_str());
        let path = format!("{}{}", crate::legacy::NETEASE_PREFIX, endpoint.trim_start_matches('/'));
        self.netease
            .fetch(&path, &q.finish(), (!session.is_empty()).then_some(session.as_str()), proof)
            .map_err(|(s, msg)| rt_err(format!("网易云请求失败 (HTTP {s}){}", if msg.is_empty() { String::new() } else { format!(": {msg}") })))
    }

    pub fn netease_qr_start(&self) -> ApiResult<Value> {
        let res = self.netease_get("login/qr/start", &[], &[])?;
        let qr_raw = util::s(&res, "qr");
        let proof = util::s(&res, "proof");
        if qr_raw.is_empty() || proof.is_empty() {
            return Err(rt_err("获取网易云登录二维码失败"));
        }
        let unikey = proof.split('.').next().unwrap_or("");
        let (img, url) = if qr_raw.starts_with("data:image/") { (qr_raw.clone(), format!("https://music.163.com/login?codekey={unikey}")) } else { (String::new(), qr_raw) };
        *self.netease_grant.lock() = Some(json!({"proof": proof, "qr": url, "created_at": util::now_f64()}));
        Ok(json!({"qrUrl": url, "qrImg": img}))
    }

    pub fn netease_qr_poll(&self) -> ApiResult<Value> {
        let grant = self.netease_grant.lock().clone();
        let grant = match grant {
            Some(g) if util::now_f64() - util::f(&g, "created_at", 0.0) <= 300.0 => g,
            _ => {
                *self.netease_grant.lock() = None;
                return Err(rt_err("二维码已过期，请重新获取"));
            }
        };
        let res = self.netease_get("login/qr/poll", &[], &[("X-Netease-QR-Proof", util::s(&grant, "proof"))])?;
        let code = util::i(&res, "code", 0);
        let sv = util::s(&res, "session");
        if code == 803 && !sv.is_empty() {
            *self.netease_grant.lock() = None;
            return self.netease_login_cookie(&sv);
        }
        if code == 800 {
            *self.netease_grant.lock() = None;
            return Err(rt_err("二维码已失效，请重新获取"));
        }
        Ok(json!({"pending": true, "code": code}))
    }

    pub fn netease_login_cookie(&self, raw: &str) -> ApiResult<Value> {
        let raw = raw.trim();
        let music_u = MUSIC_U.captures(raw).map(|c| c[1].to_string()).unwrap_or_else(|| raw.to_string());
        if !SESSION_PAT.is_match(&music_u) {
            return util::fail(400, "请输入有效的网易云 MUSIC_U 值或完整 Cookie");
        }
        let mut sess = json!({"session": music_u, "uid": "", "nickname": "网易云已登录"});
        self.save_session("netease_session", &sess);
        if let Ok(acc) = self.netease_get("user/account", &[], &[]) {
            let uid = util::s(&obj_or_empty(acc.get("account")), "id");
            let nick = util::st(&obj_or_empty(acc.get("profile")), "nickname");
            sess["uid"] = json!(uid);
            sess["nickname"] = json!(if !nick.is_empty() { nick } else if !uid.is_empty() { format!("UID {uid}") } else { "网易云会员".into() });
            self.save_session("netease_session", &sess);
        }
        Ok(json!({"pending": false, "status": self.status_summary()}))
    }

    pub fn netease_recommended(&self) -> ApiResult<Value> {
        let sess = self.load_session("netease_session");
        let mut cols = Vec::new();
        if util::b(&sess, "uid") {
            if let Ok(up) = self.netease_get("user/playlist", &[("uid", util::s(&sess, "uid")), ("limit", "30".into()), ("offset", "0".into())], &[]) {
                cols.extend(util::as_arr(up.get("playlist")).iter().filter_map(|p| format_netease_collection(p, "PLAYLIST")));
            }
        }
        let res = self.netease_get("personalized", &[("limit", "24".into())], &[])?;
        cols.extend(util::as_arr(res.get("result")).iter().filter_map(|p| format_netease_collection(p, "PLAYLIST")));
        Ok(json!({"collections": cols}))
    }

    pub fn netease_search_tracks(&self, query: &str, offset: i64) -> ApiResult<Vec<Value>> {
        let r = self.netease_get("cloudsearch", &[("keywords", query.into()), ("type", "1".into()), ("limit", "50".into()), ("offset", offset.to_string())], &[])?;
        Ok(map_tracks(util::as_arr(r.get("result").and_then(|x| x.get("songs"))), format_netease_track))
    }

    pub fn netease_collections(&self, kind: &str, query: &str, offset: i64) -> ApiResult<Vec<Value>> {
        let k = if kind.is_empty() { "ALBUM".to_string() } else { kind.to_uppercase() };
        let (st, key) = match k.as_str() {
            "ARTIST" => ("100", "artists"),
            "PLAYLIST" => ("1000", "playlists"),
            _ => ("10", "albums"),
        };
        let r = self.netease_get("cloudsearch", &[("keywords", query.into()), ("type", st.into()), ("limit", "40".into()), ("offset", offset.to_string())], &[])?;
        Ok(util::as_arr(r.get("result").and_then(|x| x.get(key))).iter().filter_map(|x| format_netease_collection(x, &k)).collect())
    }

    pub fn netease_collection_tracks(&self, kind: &str, cid: &str, offset: i64) -> ApiResult<Vec<Value>> {
        let clean = cid.strip_prefix("netease:").unwrap_or(cid).to_string();
        match (if kind.is_empty() { "ALBUM".to_string() } else { kind.to_uppercase() }).as_str() {
            "ALBUM" => {
                let r = self.netease_get("album", &[("id", clean)], &[])?;
                let alb = obj_or_empty(r.get("album"));
                Ok(util::as_arr(r.get("songs"))
                    .iter()
                    .filter_map(|s| {
                        let mut s = s.clone();
                        if util::truthy(&alb) && !util::b(&s, "al") {
                            s["al"] = alb.clone();
                        }
                        format_netease_track(&s)
                    })
                    .collect())
            }
            "ARTIST" => {
                let r = self.netease_get("artists", &[("id", clean)], &[])?;
                Ok(map_tracks(util::as_arr(r.get("hotSongs")), format_netease_track))
            }
            _ => {
                let r = self.netease_get("playlist/track/all", &[("id", clean), ("limit", "50".into()), ("offset", offset.to_string())], &[])?;
                Ok(map_tracks(util::as_arr(r.get("songs")), format_netease_track))
            }
        }
    }

    pub fn netease_artist_albums(&self, cid: &str) -> ApiResult<Vec<Value>> {
        let clean = cid.strip_prefix("netease:").unwrap_or(cid).to_string();
        let r = self.netease_get("artist/album", &[("id", clean), ("limit", "50".into()), ("offset", "0".into())], &[])?;
        Ok(util::as_arr(r.get("hotAlbums")).iter().filter_map(|x| format_netease_collection(x, "ALBUM")).collect())
    }

    pub fn netease_lyrics(&self, track_id: i64) -> Value {
        let (_, native) = classify_online_track_id(track_id);
        match self.netease_get("lyric", &[("id", native.to_string())], &[]) {
            Ok(r) => {
                let lrc = util::st(&obj_or_empty(r.get("lrc")), "lyric");
                let t = util::st(&obj_or_empty(r.get("tlyric")), "lyric");
                let merged = if !lrc.is_empty() && !t.is_empty() { format!("{lrc}\n{t}").trim().to_string() } else if lrc.is_empty() { t } else { lrc };
                json!({"lyrics": merged, "subtitles": merged})
            }
            Err(_) => json!({"lyrics": "", "subtitles": ""}),
        }
    }

    pub fn netease_resolve_stream(&self, track_id: i64, level: &str) -> ApiResult<Value> {
        let (_, native) = classify_online_track_id(track_id);
        let r = self.netease_get("song/url/v1", &[("id", native.to_string()), ("level", level.into())], &[])?;
        let data = util::as_arr(r.get("data")).first().cloned().unwrap_or(json!({}));
        let url = util::s(&data, "url");
        if url.is_empty() || util::b(&data, "freeTrialInfo") {
            return Err(rt_err(if util::b(&data, "freeTrialInfo") { "网易云仅返回试听片段，请登录黑胶 VIP 账号" } else { "网易云暂无该曲目音源版权" }));
        }
        let ext = { let e = util::s(&data, "type"); if e.is_empty() { "flac".to_string() } else { e.to_lowercase() } };
        let br = util::i(&data, "br", 0);
        let sr = util::i(&data, "sr", 44100);
        let mime = match ext.as_str() {
            "flac" => "audio/flac".to_string(),
            "mp3" => "audio/mpeg".to_string(),
            e => format!("audio/{e}"),
        };
        let lvl = { let l = util::s(&data, "level"); if l.is_empty() { level.to_string() } else { l } };
        Ok(json!({
            "kind": "direct", "url": url, "mime": mime, "ext": ext,
            "bitDepth": if lvl == "hires" || lvl == "jymaster" { 24 } else if ext == "flac" { 16 } else { 0 },
            "sampleRate": sr, "bitrate": br,
            "resolution": format!("网易云 {} · {} {}kbps", lvl.to_uppercase(), ext.to_uppercase(), util::py_round(br as f64 / 1000.0)),
            "overseas": false,
        }))
    }
}

/// `s or default`
fn nz(s: &str, d: &str) -> String {
    if s.is_empty() { d.to_string() } else { s.to_string() }
}

fn merge_into(a: &mut Value, src: &Value) {
    if let (Some(dst), Some(s)) = (a.as_object_mut(), src.as_object()) {
        for (k, v) in s {
            dst.insert(k.clone(), v.clone());
        }
    }
}

enum QobuzAttempt {
    Ok(Value),
    RetryOther(String),
    HttpErr(u16, String),
    NetErr(String),
}

pub fn normalize_region(s: &str) -> String {
    s.trim().to_uppercase()
}

/// Group active accounts in the Qobuz pool by normalized region code (up to 8 regions).
/// Preferred regions come first, then remaining regions rotated from `rr_start`.
/// Within each region, Hi-Res accounts come first when `prefer_hires` is true.
pub fn group_qobuz_pool_by_region(
    pool: &[Value],
    rr_start: usize,
    preferred_regions: &[String],
    prefer_hires: bool,
) -> Vec<(String, Vec<Value>)> {
    let n = pool.len();
    if n == 0 {
        return vec![];
    }
    let mut order: Vec<String> = Vec::new();
    let mut by_region: HashMap<String, Vec<Value>> = HashMap::new();
    for o in 0..n {
        let a = &pool[(rr_start + o) % n];
        if util::s(a, "status") != "active" {
            continue;
        }
        let r = normalize_region(&util::s(a, "country"));
        if !by_region.contains_key(&r) {
            order.push(r.clone());
        }
        by_region.entry(r).or_default().push(a.clone());
    }
    if by_region.is_empty() {
        return vec![];
    }
    let mut final_order: Vec<String> = Vec::new();
    for p in preferred_regions {
        let pr = normalize_region(p);
        if by_region.contains_key(&pr) && !final_order.contains(&pr) {
            final_order.push(pr);
        }
    }
    for r in order {
        if !final_order.contains(&r) {
            final_order.push(r);
        }
    }
    final_order.truncate(8);
    let mut out = Vec::with_capacity(final_order.len());
    for r in final_order {
        if let Some(mut accts) = by_region.remove(&r) {
            if prefer_hires {
                accts.sort_by_key(|a| if util::b(a, "hires") { 0 } else { 1 });
            }
            out.push((r, accts));
        }
    }
    out
}

/// Rank-interleaved deduplicating merge of tracks from multiple Qobuz regions.
/// Preserves streamable & higher-resolution copies when the same track appears in multiple regions,
/// and records all regions where each track is available in `regions` (and `region`).
pub fn merge_qobuz_tracks(per_region: Vec<(String, Vec<(Value, bool)>)>) -> Vec<Value> {
    let max_len = per_region.iter().map(|(_, v)| v.len()).max().unwrap_or(0);
    let mut out: Vec<(Value, bool, Vec<String>)> = Vec::new();
    let mut index: HashMap<i64, usize> = HashMap::new();
    for rank in 0..max_len {
        for (region, items) in &per_region {
            let Some((tr, streamable)) = items.get(rank) else { continue };
            let tid = util::i(tr, "id", 0);
            if tid == 0 {
                continue;
            }
            let r = normalize_region(region);
            if let Some(&pos) = index.get(&tid) {
                let (cur, cur_stream, cur_regs) = &mut out[pos];
                if !r.is_empty() && !cur_regs.contains(&r) {
                    cur_regs.push(r);
                }
                let cur_score = (*cur_stream as i64, util::i(cur, "bitDepth", 0), util::i(cur, "sampleRate", 0));
                let new_score = (*streamable as i64, util::i(tr, "bitDepth", 0), util::i(tr, "sampleRate", 0));
                if new_score > cur_score {
                    *cur = tr.clone();
                    *cur_stream = *streamable;
                }
            } else {
                let pos = out.len();
                let regs = if r.is_empty() { vec![] } else { vec![r] };
                out.push((tr.clone(), *streamable, regs));
                index.insert(tid, pos);
            }
        }
    }
    out.into_iter()
        .map(|(mut tr, _, regs)| {
            if !regs.is_empty() {
                tr["region"] = json!(regs[0]);
                tr["regions"] = json!(regs);
            }
            tr
        })
        .collect()
}

/// Rank-interleaved deduplicating merge of collections (albums/artists/playlists) from multiple regions.
pub fn merge_qobuz_collections(per_region: Vec<(String, Vec<Value>)>) -> Vec<Value> {
    let max_len = per_region.iter().map(|(_, v)| v.len()).max().unwrap_or(0);
    let mut out: Vec<(Value, Vec<String>)> = Vec::new();
    let mut index: HashMap<String, usize> = HashMap::new();
    for rank in 0..max_len {
        for (region, items) in &per_region {
            let Some(col) = items.get(rank) else { continue };
            let cid = util::s(col, "id");
            if cid.is_empty() {
                continue;
            }
            let r = normalize_region(region);
            if let Some(&pos) = index.get(&cid) {
                let (cur, cur_regs) = &mut out[pos];
                if !r.is_empty() && !cur_regs.contains(&r) {
                    cur_regs.push(r);
                }
                if util::s(cur, "cover").is_empty() && !util::s(col, "cover").is_empty() {
                    cur["cover"] = col["cover"].clone();
                }
            } else {
                let pos = out.len();
                let regs = if r.is_empty() { vec![] } else { vec![r] };
                out.push((col.clone(), regs));
                index.insert(cid, pos);
            }
        }
    }
    out.into_iter()
        .map(|(mut col, regs)| {
            if !regs.is_empty() {
                col["region"] = json!(regs[0]);
                col["regions"] = json!(regs);
            }
            col
        })
        .collect()
}

pub fn normalize_qobuz_pool(sess: &Value, now: i64) -> Vec<Value> {
    let mut pool = Vec::new();
    match sess.get("accounts") {
        Some(Value::Array(list)) => {
            for item in list {
                if item.is_object() && util::b(item, "token") {
                    let mut a = item.clone();
                    if util::s(&a, "status") == "cooldown" && util::i(&a, "cooldown_until", 0) <= now {
                        a["status"] = json!("active");
                        a["cooldown_until"] = json!(0);
                        a["last_error"] = json!("");
                    }
                    pool.push(a);
                }
            }
        }
        _ => {
            if util::b(sess, "token") {
                let tok = util::s(sess, "token");
                let uid = util::s(sess, "user_id");
                let aid = if uid.is_empty() { format!("qbz_{}", &util::sha1_hex(&tok)[..10]) } else { format!("qbz_{uid}") };
                let expired = util::b(sess, "auth_expired");
                pool.push(json!({
                    "id": aid, "token": tok, "user_id": uid,
                    "name": nz(&nz(&util::s(sess, "name"), &uid), "Qobuz Account"),
                    "label": util::s(sess, "label"), "country": util::s(sess, "country"), "hires": util::b(sess, "hires"),
                    "status": if expired { "expired" } else { "active" }, "cooldown_until": 0,
                    "refreshed_at": util::i(sess, "refreshed_at", 0), "used_count": 0,
                    "last_error": if expired { "账号受限或已过期" } else { "" },
                }));
            }
        }
    }
    pool
}

/// Merge refreshed account snapshots back into the latest persisted pool without clobbering
/// accounts added or updated concurrently while the background refresh HTTP calls were in flight.
pub fn merge_qobuz_refresh_updates(latest: &mut [Value], updates: &[(String, i64, Value)]) -> bool {
    let mut changed = false;
    for (aid, prev_refreshed, snap) in updates {
        if let Some(dst) = latest.iter_mut().find(|a| util::s(a, "id") == *aid) {
            // If the account was freshly imported/updated while refresh was running, keep the newer credential.
            if util::i(dst, "refreshed_at", 0) > *prev_refreshed {
                continue;
            }
            for k in ["token", "status", "refreshed_at", "label", "hires", "name", "country", "last_error"] {
                if let Some(v) = snap.get(k) {
                    dst[k] = v.clone();
                }
            }
            changed = true;
        }
    }
    changed
}

/// Extract {'code'|'token', 'user_id', 'user_obj'} from any pasted Qobuz string.
pub fn parse_qobuz_paste(raw: &str) -> Value {
    let s = raw.trim();
    if s.is_empty() {
        return json!({});
    }
    if let Some(c) = CODE_AUTH.captures(s) {
        return json!({"code": crate::sources::unquote(&c[1])});
    }
    let mut un = s.to_string();
    if un.len() >= 2 && un.starts_with('\'') && un.ends_with('\'') {
        un = un[1..un.len() - 1].trim().to_string();
    }
    fn walk(v: &Value) -> (String, String, Option<Value>) {
        match v {
            Value::String(s) => {
                let t = s.trim();
                if t.starts_with('{') && t.ends_with('}') {
                    if let Ok(p) = serde_json::from_str::<Value>(t) {
                        return walk(&p);
                    }
                }
                (String::new(), String::new(), None)
            }
            Value::Object(_) => {
                let mut tok = first_of(v, &["token", "user_auth_token"]).trim().to_string();
                let mut uid = first_of(v, &["id", "user_id", "userId"]).trim().to_string();
                let mut uobj = if ["display_name", "credential", "login", "email"].iter().any(|k| util::b(v, k)) { Some(v.clone()) } else { None };
                for k in ["infos", "user", "localuser", "data"] {
                    if let Some(sub) = v.get(k) {
                        let (t, u, o) = walk(sub);
                        if tok.is_empty() {
                            tok = t;
                        }
                        if uid.is_empty() {
                            uid = u;
                        }
                        if uobj.is_none() {
                            uobj = o;
                        }
                    }
                }
                (tok, uid, uobj)
            }
            _ => (String::new(), String::new(), None),
        }
    }
    if (un.starts_with('{') && un.ends_with('}')) || (un.starts_with('"') && un.ends_with('"')) {
        if let Ok(p) = serde_json::from_str::<Value>(&un) {
            let (tok, uid, uobj) = walk(&p);
            if !tok.is_empty() {
                return json!({"token": tok, "user_id": uid, "user_obj": uobj});
            }
        }
    }
    if let Some(c) = HDR_TOKEN.captures(s) {
        return json!({"token": &c[1]});
    }
    let clean = s.trim_matches(|c| c == '\'' || c == '"' || c == ' ');
    if BARE_TOKEN.is_match(clean) {
        return json!({"token": clean});
    }
    json!({})
}

pub fn split_qobuz_batch_paste(raw: &str) -> Vec<String> {
    let s = raw.trim();
    if s.is_empty() {
        return vec![];
    }
    let lines: Vec<&str> = s.lines().map(str::trim).filter(|l| !l.is_empty()).collect();
    if lines.len() > 1 {
        let valid: Vec<String> = lines.iter().filter(|l| util::truthy(&parse_qobuz_paste(l))).map(|l| l.to_string()).collect();
        if valid.len() >= 2 {
            return valid;
        }
    }
    vec![s.to_string()]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ids_and_pastes() {
        assert_eq!(classify_online_track_id(-5), ("local", -5));
        assert_eq!(classify_online_track_id(QOBUZ_ID_BASE + 7), ("qobuz", 7));
        assert_eq!(classify_online_track_id(NETEASE_ID_BASE + 9), ("netease", 9));
        assert_eq!(parse_qobuz_paste("https://x/?code_autorisation=abc%20d")["code"], "abc d");
        let p = parse_qobuz_paste(r#"'{"infos":{"token":"T0123456789abcdefghij","id":42,"email":"a@b"}}'"#);
        assert_eq!(p["token"], "T0123456789abcdefghij");
        assert_eq!(p["user_id"], "42");
        assert_eq!(normalize_proxy_url("socks5://127.0.0.1:1080").unwrap(), "socks5h://127.0.0.1:1080");
        assert!(normalize_proxy_url("127.0.0.1").is_err());
        let (a, b) = tidal_default_client();
        assert!(!a.is_empty() && !b.is_empty());
    }

    #[test]
    fn dash_manifest() {
        let mpd = r#"<?xml version="1.0"?><MPD xmlns="urn:mpeg:dash:schema:mpd:2011"><Period><AdaptationSet mimeType="audio/mp4">
<Representation id="FLAC,0" codecs="flac" bandwidth="900000"><SegmentTemplate initialization="https://c/x/0.mp4" media="https://c/x/$Number$.mp4" startNumber="1">
<SegmentTimeline><S d="176128" r="2"/><S d="1000"/></SegmentTimeline></SegmentTemplate></Representation></AdaptationSet></Period></MPD>"#;
        let (urls, codec) = parse_tidal_dash_segments(mpd).unwrap();
        assert_eq!(codec, "flac");
        assert_eq!(urls.len(), 5);
        assert_eq!(urls[4], "https://c/x/4.mp4");
    }

    #[test]
    fn multi_region_pool_grouping_and_merge() {
        let pool = vec![
            json!({"id": "us1", "country": "US", "hires": false, "status": "active"}),
            json!({"id": "us2", "country": "us", "hires": true, "status": "active"}),
            json!({"id": "jp1", "country": "JP", "hires": true, "status": "active"}),
            json!({"id": "fr1", "country": "FR", "hires": true, "status": "expired"}),
            json!({"id": "de1", "country": "DE", "hires": true, "status": "active"}),
        ];
        // Preferred JP comes first; expired FR excluded; US prefers hires account us2 over us1
        let groups = group_qobuz_pool_by_region(&pool, 0, &["jp".to_string()], true);
        let region_names: Vec<&str> = groups.iter().map(|(r, _)| r.as_str()).collect();
        assert_eq!(region_names, vec!["JP", "US", "DE"]);
        assert_eq!(groups[1].1[0]["id"], "us2");
        assert_eq!(groups[1].1[1]["id"], "us1");

        // Merge tracks across US & JP:
        // - track 100 in both US (16/44.1) and JP (24/96) -> deduped, keeps 24/96 & regions ["US", "JP"]
        // - track 200 only in JP -> kept with regions ["JP"]
        // - track 300 only in US -> kept with regions ["US"]
        let merged = merge_qobuz_tracks(vec![
            (
                "US".into(),
                vec![
                    (json!({"id": QOBUZ_ID_BASE + 100, "title": "Shared", "bitDepth": 16, "sampleRate": 44100}), true),
                    (json!({"id": QOBUZ_ID_BASE + 300, "title": "US Only", "bitDepth": 24, "sampleRate": 48000}), true),
                ],
            ),
            (
                "JP".into(),
                vec![
                    (json!({"id": QOBUZ_ID_BASE + 200, "title": "JP Exclusive", "bitDepth": 24, "sampleRate": 96000}), true),
                    (json!({"id": QOBUZ_ID_BASE + 100, "title": "Shared HiRes", "bitDepth": 24, "sampleRate": 96000}), true),
                ],
            ),
        ]);
        assert_eq!(merged.len(), 3);
        // Rank 0 interleaved: US#0 (100), JP#0 (200), US#1 (300)
        assert_eq!(merged[0]["id"], QOBUZ_ID_BASE + 100);
        assert_eq!(merged[0]["bitDepth"], 24);
        assert_eq!(merged[0]["regions"], json!(["US", "JP"]));
        assert_eq!(merged[1]["id"], QOBUZ_ID_BASE + 200);
        assert_eq!(merged[1]["regions"], json!(["JP"]));
        assert_eq!(merged[2]["id"], QOBUZ_ID_BASE + 300);
        assert_eq!(merged[2]["regions"], json!(["US"]));

        // Merge collections across regions
        let cols = merge_qobuz_collections(vec![
            ("US".into(), vec![json!({"id": "qobuz:a1", "title": "Alb 1", "cover": ""})]),
            (
                "JP".into(),
                vec![
                    json!({"id": "qobuz:a2", "title": "JP Alb", "cover": "https://c/2.jpg"}),
                    json!({"id": "qobuz:a1", "title": "Alb 1", "cover": "https://c/1.jpg"}),
                ],
            ),
        ]);
        assert_eq!(cols.len(), 2);
        assert_eq!(cols[0]["id"], "qobuz:a1");
        assert_eq!(cols[0]["cover"], "https://c/1.jpg");
        assert_eq!(cols[0]["regions"], json!(["US", "JP"]));
        assert_eq!(cols[1]["id"], "qobuz:a2");
        assert_eq!(cols[1]["regions"], json!(["JP"]));
    }

    #[test]
    fn proxy_scopes_default_and_override() {
        let def = ProxyScopes::default();
        assert!(def.matches("tidal"));
        assert!(def.matches("qobuz"));
        assert!(!def.matches("netease"));
        assert!(!def.matches("lyrics"));
        assert!(!def.matches("ai"));

        // Scenario: TIDAL direct, Qobuz via proxy, AI via proxy
        let raw = json!({"tidal": false, "qobuz": true, "ai": true});
        let parsed = ProxyScopes::from_value(Some(&raw), def);
        assert!(!parsed.matches("tidal"));
        assert!(parsed.matches("qobuz"));
        assert!(!parsed.matches("netease"));
        assert!(!parsed.matches("lyrics"));
        assert!(parsed.matches("ai"));

        // Partial update preserves previous fields
        let patch = json!({"lyrics": true});
        let updated = ProxyScopes::from_value(Some(&patch), parsed);
        assert!(!updated.matches("tidal"));
        assert!(updated.matches("qobuz"));
        assert!(updated.matches("lyrics"));
        assert!(updated.matches("ai"));
    }

    #[test]
    fn qobuz_refresh_merge_preserves_concurrently_added_and_updated_accounts() {
        let mut latest = vec![
            json!({"id": "qbz_1", "token": "old1", "status": "active", "refreshed_at": 100}),
            json!({"id": "qbz_2", "token": "fresh2", "status": "active", "refreshed_at": 250}),
            json!({"id": "qbz_3", "token": "new3", "status": "active", "refreshed_at": 260}),
        ];
        let updates = vec![
            ("qbz_1".into(), 100, json!({"id": "qbz_1", "token": "refreshed1", "status": "active", "refreshed_at": 200})),
            // qbz_2 was re-imported concurrently with refreshed_at=250 > prev 100 -> must NOT be reverted!
            ("qbz_2".into(), 100, json!({"id": "qbz_2", "token": "stale2", "status": "expired", "refreshed_at": 200})),
            // qbz_deleted was removed concurrently -> must NOT be resurrected!
            ("qbz_deleted".into(), 100, json!({"id": "qbz_deleted", "token": "x", "status": "active", "refreshed_at": 200})),
        ];
        assert!(merge_qobuz_refresh_updates(&mut latest, &updates));
        assert_eq!(latest.len(), 3);
        assert_eq!(latest[0]["token"], "refreshed1");
        assert_eq!(latest[1]["token"], "fresh2");
        assert_eq!(latest[1]["status"], "active");
        assert_eq!(latest[2]["id"], "qbz_3");
        assert_eq!(latest[2]["token"], "new3");
    }
}
