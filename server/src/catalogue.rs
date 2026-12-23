//! Chinese display names for classical works (port of `classical_catalogue.py`).
//!
//! The catalogue is consulted by description (composer and the wording already parsed from
//! tags). It never rewrites files, track titles, or work keys.

use crate::text::{ascii_fold as fold, grp, re_match, rx};
use regex::Regex;
use serde::Deserialize;
use std::collections::{HashMap, HashSet};
use std::sync::LazyLock;

pub static CATALOGUE: LazyLock<Regex> = LazyLock::new(|| {
    rx(r"(?i)\b(Hob\.?\s*[IVX]+[a-z]?\s*:\s*\d+[a-z]?|Op(?:us|\.)?\s*\d+[a-z]?(?:\s*,?\s*(?:No\.?|Nr\.?)\s*\d+|\s*/\s*\d+)?|BWV\s*\d+[a-z]?|KV?\.?\s*\d+[a-z]?|RV\s*\d+[a-z]?|HWV\s*\d+[a-z]?|WWV\s*\d+[a-z]?|WAB\s*\d+[a-z]?|WoO\s*\d+[a-z]?|TWV\s*\d+(?:\s*:\s*[A-Za-z0-9]+)?|MWV\s*[A-Z]\s*\d+|Sz\.?\s*\d+[a-z]?|Wq\.?\s*\d+[a-z]?|Kk\.?\s*\d+|CD\s*\d+[a-z]?|H\.\s*\d+|S\.\s*\d{2,4}|D\.\s*\d{2,4}|[LM]\.\s*\d+|JB\s*\d+(?:\s*:\s*\d+)?|TrV\s*\d+)\b")
});
static KEY: LazyLock<Regex> = LazyLock::new(|| rx(r"(?i)\b([A-G])(?:\s*-\s*|\s+)?(flat|sharp)?\s*(major|minor)\b"));
static NUMBER: LazyLock<Regex> = LazyLock::new(|| rx(r"(?i)\b(?:no\.?|nr\.?)\s*(\d+)\b"));
static BOOK: LazyLock<Regex> = LazyLock::new(|| rx(r"(?i)\bbook\s*(\d+)\b"));
static ORDINAL: LazyLock<Regex> = LazyLock::new(|| rx(r"·\s*第(\d+)部\s*$"));
static INDEX: LazyLock<Regex> =
    LazyLock::new(|| rx(r"(?i)^(?:[IVXLCDM]{1,6}\s*[.、]\s*|第\s*(?:[一二三四五六七八九十]{1,3}|\d{1,2})\s*乐章\s*)"));
static PAIR: LazyLock<Regex> = LazyLock::new(|| {
    rx(r"^((?:menuet|minuet|menuetto|bourree|bouree|gavotte|courante|corrente|allemande|sarabande|gigue|giga)s?)\s+([0-9]+|i{1,3}|iv|vi{0,3})\.?\s+(?:and|&)\s+([0-9]+|i{1,3}|iv|vi{0,3})\.?$")
});
static PRELUDE_W: LazyLock<Regex> = LazyLock::new(|| rx(r"\bprelude\b"));
static FUGUE_W: LazyLock<Regex> = LazyLock::new(|| rx(r"\b(fugue|fuga)\b"));
static VARIATION: LazyLock<Regex> = LazyLock::new(|| rx(r"^(?:variation|variatio)\s*(\d+)\b"));
static SPACES: LazyLock<Regex> = LazyLock::new(|| rx(r"\s+"));
static WS_DOT: LazyLock<Regex> = LazyLock::new(|| rx(r"[\s.]"));
static OPUS_HEAD: LazyLock<Regex> = LazyLock::new(|| rx(r"(?i)^opus"));
static SINFONIA_CONC: LazyLock<Regex> = LazyLock::new(|| rx(r"sinfonia\s+concertante"));
static SOLO: LazyLock<Regex> = LazyLock::new(|| rx(r"unaccompanied|for solo|\bsolo\b"));
static TEMPO_SPLIT: LazyLock<Regex> = LazyLock::new(|| rx(r"\s+[-–—]\s+"));
static SCHERZO_W: LazyLock<Regex> = LazyLock::new(|| rx(r"\bscherzo\b"));
static ALLEGRO_W: LazyLock<Regex> = LazyLock::new(|| rx(r"\ballegro\b"));
static MOLTO_W: LazyLock<Regex> = LazyLock::new(|| rx(r"\bmolto\b"));

static PRETTY: LazyLock<Vec<(Regex, &'static str)>> = LazyLock::new(|| {
    vec![
        (rx(r"(?i)^hob\.?\s*"), "Hob. "),
        (rx(r"(?i)^bwv\s*"), "BWV "),
        (rx(r"(?i)^hwv\s*"), "HWV "),
        (rx(r"(?i)^rv\s*"), "RV "),
        (rx(r"(?i)^woo\s*"), "WoO "),
        (rx(r"(?i)^kv\.?\s*"), "K. "),
        (rx(r"(?i)^k\.?\s*"), "K. "),
        (rx(r"(?i)^op\.?\s*"), "Op. "),
        (rx(r"(?i)^wwv\s*"), "WWV "),
        (rx(r"(?i)^wab\s*"), "WAB "),
        (rx(r"(?i)^twv\s*"), "TWV "),
        (rx(r"(?i)^mwv\s*"), "MWV "),
        (rx(r"(?i)^sz\.?\s*"), "Sz. "),
        (rx(r"(?i)^wq\.?\s*"), "Wq. "),
        (rx(r"(?i)^kk\.?\s*"), "Kk. "),
        (rx(r"(?i)^cd\s*"), "CD "),
        (rx(r"(?i)^jb\s*"), "JB "),
        (rx(r"(?i)^trv\s*"), "TrV "),
    ]
});
static OP_NR: LazyLock<Regex> = LazyLock::new(|| rx(r"(?i)(?:,?\s*nr\.?\s*|/\s*)(\d+)$"));
static COLON_WS: LazyLock<Regex> = LazyLock::new(|| rx(r"\s*:\s*"));
static PRETTY_LETTER: LazyLock<Regex> = LazyLock::new(|| rx(r"(?i)^([sdlmh])\.\s*"));

#[derive(Deserialize)]
struct Tables {
    canon: Vec<(String, String, String)>,
    nicknames: Vec<(String, String)>,
    forms: Vec<(String, String)>,
    instruments: Vec<(String, String)>,
    dances: Vec<(String, String)>,
    tempos: Vec<(String, String)>,
}

struct Catalogue {
    canon: HashMap<(String, String), String>,
    nicknames: Vec<(Regex, String)>,
    nick_names: HashSet<String>,
    forms: Vec<(Regex, String)>,
    instruments: Vec<(Regex, String)>,
    dances: HashMap<String, String>,
    tempos: Vec<(Regex, String)>,
}

static CAT: LazyLock<Catalogue> = LazyLock::new(|| {
    let t: Tables = serde_json::from_str(include_str!("../data/catalogue_tables.json")).expect("catalogue tables");
    Catalogue {
        canon: t.canon.into_iter().map(|(c, k, v)| ((c, k), v)).collect(),
        nick_names: t.nicknames.iter().map(|(_, n)| n.clone()).collect(),
        nicknames: t.nicknames.into_iter().map(|(p, n)| (rx(&p), n)).collect(),
        forms: t.forms.into_iter().map(|(w, l)| (rx(&format!(r"\b{w}s?\b")), l)).collect(),
        instruments: t.instruments.into_iter().map(|(w, l)| (rx(&format!(r"\b{w}s?\b")), l)).collect(),
        dances: t.dances.into_iter().collect(),
        tempos: t.tempos.into_iter().map(|(w, l)| (rx(&format!(r"\b{w}\b")), l)).collect(),
    }
});

const BOOKS: [&str; 10] = ["一", "二", "三", "四", "五", "六", "七", "八", "九", "十"];

/// Chinese work title for a description that has already been grouped.
pub fn display_work(composer_key: &str, title: &str) -> String {
    let text = title.trim();
    if text.is_empty() {
        return text.to_string();
    }
    if let Some((norm, _)) = code(text) {
        if let Some(c) = CAT.canon.get(&(composer_key.to_lowercase(), norm)) {
            return c.clone();
        }
    }
    let named = nickname(text);
    let folded_title = fold(text);
    if PRELUDE_W.is_match(&folded_title) && FUGUE_W.is_match(&folded_title) {
        let p = piece("前奏曲与赋格", text);
        return if p.is_empty() { text.to_string() } else { format!("《{p}》") };
    }
    if let Some((n, _)) = &named {
        if n == "平均律键盘曲集" && code(text).is_none() {
            if let Some(b) = BOOK.captures(text) {
                return format!("《平均律键盘曲集》第{}册", book_label(&b[1]));
            }
            return "《平均律键盘曲集》".into();
        }
    }
    let nick = named.as_ref().map(|n| n.0.as_str()).unwrap_or("");
    if let Some(built) = structural(text, nick) {
        return built;
    }
    if let Some((n, c)) = named {
        return format!("《{n}》{c}").trim().to_string();
    }
    text.to_string()
}

/// Chinese movement line. Unknown wording stays as written on the file.
pub fn display_movement(label: &str) -> String {
    let raw = label.trim();
    if raw.is_empty() {
        return raw.to_string();
    }
    let body_owned = INDEX.replace(raw, "");
    let body = body_owned.trim();
    let folded = fold(body);
    if let Some(p) = PAIR.captures(&folded) {
        let mut dance = p[1].to_string();
        if !CAT.dances.contains_key(&dance) && dance.ends_with('s') {
            dance.pop();
        }
        let label = CAT.dances.get(&dance).cloned().unwrap_or_default();
        return format!("{} {} 与 {}", label, roman(&p[2]), roman(&p[3]));
    }
    if PRELUDE_W.is_match(&folded) && FUGUE_W.is_match(&folded) {
        return piece("前奏曲与赋格", body);
    }
    if let Some(v) = re_match(&VARIATION, &folded) {
        return format!("变奏 {}", grp(&v, 1));
    }
    if folded == "aria" {
        return "咏叹调".into();
    }
    if folded.starts_with("aria da capo") {
        return "咏叹调（返始）".into();
    }
    let word = folded.split(' ').next().unwrap_or("");
    if let Some(d) = CAT.dances.get(word) {
        if !CATALOGUE.is_match(body) && !KEY.is_match(body) {
            return d.clone();
        }
    }
    if let Some(t) = tempo_phrase(body) {
        return t;
    }
    if CATALOGUE.is_match(body) || KEY.is_match(body) {
        if let Some(p) = structural(body, "") {
            return p.replace('《', "").replace('》', "");
        }
    }
    raw.to_string()
}

/// (normalized code, pretty display) of the first catalogue number in `title`.
pub fn code(title: &str) -> Option<(String, String)> {
    let m = CATALOGUE.captures(title)?;
    let mut display = SPACES.replace_all(m[1].trim(), " ").into_owned();
    display = COLON_WS.replace_all(&display, ":").into_owned();
    if display.to_lowercase().starts_with("op") && OP_NR.is_match(&display) {
        display = OP_NR.replace(&display, " No. $1").into_owned();
    }
    let mut norm = WS_DOT.replace_all(&display.to_lowercase(), "").replace(',', "");
    let third_digit = |s: &str, i: usize| s.chars().nth(i).map(|c| c.is_ascii_digit()).unwrap_or(false);
    if norm.starts_with("kv") && norm.chars().count() > 2 && third_digit(&norm, 2) {
        norm = format!("k{}", &norm[2..]);
    }
    if norm.starts_with("opus") && norm.chars().count() > 4 && third_digit(&norm, 4) {
        norm = format!("op{}", &norm[4..]);
        display = OPUS_HEAD.replace(&display, "Op.").into_owned();
    }
    Some((norm, pretty(&display)))
}

fn pretty(code: &str) -> String {
    let mut c = code.to_string();
    for (re, rep) in PRETTY.iter() {
        c = re.replace(&c, *rep).into_owned();
    }
    c = PRETTY_LETTER.replace(&c, |m: &regex::Captures| format!("{}. ", m[1].to_uppercase())).into_owned();
    SPACES.replace_all(&c, " ").trim().to_string()
}

fn nickname(title: &str) -> Option<(String, String)> {
    let folded = fold(title);
    for (re, name) in CAT.nicknames.iter() {
        if re.is_match(&folded) {
            let c = code(title).map(|c| c.1).unwrap_or_default();
            return Some((name.clone(), c));
        }
    }
    None
}

fn structural(title: &str, nickname: &str) -> Option<String> {
    let ordinal = ORDINAL.captures(title).map(|c| c[1].to_string());
    let body_owned = ORDINAL.replace(title, "");
    let body = body_owned.trim();
    let folded = fold(body);
    let mut form = String::new();
    if SINFONIA_CONC.is_match(&folded) {
        form = "交响协奏曲".into();
    }
    if form.is_empty() {
        if let Some((_, l)) = CAT.forms.iter().find(|(re, _)| re.is_match(&folded)) {
            form = l.clone();
        }
    }
    if !nickname.is_empty() {
        form = nickname.to_string();
    }
    if form.is_empty() {
        return None;
    }
    let mut instrument: Vec<String> = Vec::new();
    for (re, label) in CAT.instruments.iter() {
        if re.is_match(&folded) && !instrument.contains(label) {
            instrument.push(label.clone());
        }
    }
    let instrument = instrument.iter().take(3).cloned().collect::<Vec<_>>().join("与");
    let solo = SOLO.is_match(&folded);
    let mut key = key_of(body);
    let number = NUMBER.captures(body).map(|c| c[1].to_string());
    let code = code(body);
    let name = if solo && form == "组曲" {
        format!("无伴奏{instrument}{form}")
    } else if CAT.nick_names.contains(&form) {
        form.clone()
    } else {
        format!("{instrument}{form}")
    };
    let mut head;
    if (form == "弥撒" || form == "安魂曲") && !key.is_empty() && number.is_none() {
        head = format!("《{key}{form}》");
        key = String::new();
    } else {
        head = format!("《{name}》");
    }
    if let Some(n) = number {
        head.push_str(&format!("第{n}首"));
    } else if let Some(o) = ordinal {
        head.push_str(&format!("第{o}部"));
    } else if let Some(b) = BOOK.captures(body) {
        head.push_str(&format!("第{}册", book_label(&b[1])));
    }
    let tail = [key.as_str(), code.as_ref().map(|c| c.1.as_str()).unwrap_or("")]
        .iter()
        .filter(|p| !p.is_empty())
        .cloned()
        .collect::<Vec<_>>()
        .join(" ");
    if tail.is_empty() {
        return Some(head);
    }
    if head.ends_with('》') {
        Some(format!("{head}{tail}"))
    } else {
        Some(format!("{head} {tail}"))
    }
}

fn key_of(title: &str) -> String {
    let Some(m) = KEY.captures(title) else { return String::new() };
    let letter = &m[1];
    let accidental = m.get(2).map(|x| x.as_str()).unwrap_or("");
    let mode = m[3].to_lowercase();
    let prefix = if !accidental.is_empty() && accidental.to_lowercase().starts_with('f') {
        "降"
    } else if !accidental.is_empty() {
        "升"
    } else {
        ""
    };
    if mode.starts_with("maj") {
        format!("{prefix}{}大调", letter.to_uppercase())
    } else {
        format!("{prefix}{}小调", letter.to_lowercase())
    }
}

fn book_label(number: &str) -> String {
    match number.parse::<usize>() {
        Ok(v) if (1..=BOOKS.len()).contains(&v) => BOOKS[v - 1].to_string(),
        Ok(v) => v.to_string(),
        Err(_) => number.to_string(),
    }
}

fn roman(token: &str) -> String {
    let t = token.to_uppercase();
    match t.as_str() {
        "1" => "I".into(),
        "2" => "II".into(),
        "3" => "III".into(),
        "4" => "IV".into(),
        "5" => "V".into(),
        "6" => "VI".into(),
        _ => t,
    }
}

fn piece(name: &str, body: &str) -> String {
    let number = NUMBER.captures(body).map(|c| format!("第{}首", &c[1])).unwrap_or_default();
    let key = key_of(body);
    let code = code(body).map(|c| c.1).unwrap_or_default();
    let head = format!("{name}{number}");
    let tail = [key.as_str(), code.as_str()].iter().filter(|p| !p.is_empty()).cloned().collect::<Vec<_>>().join(" ");
    format!("{head} {tail}").trim().to_string()
}

fn tempo_phrase(body: &str) -> Option<String> {
    let parts: Vec<&str> = TEMPO_SPLIT.split(body).collect();
    let translated: Vec<Option<String>> = parts.iter().map(|p| tempo_segment(p)).collect();
    if translated.iter().all(|t| t.is_none()) {
        return None;
    }
    Some(
        translated
            .into_iter()
            .zip(parts.iter())
            .map(|(t, p)| t.unwrap_or_else(|| p.trim().to_string()))
            .collect::<Vec<_>>()
            .join(" - "),
    )
}

fn tempo_segment(segment: &str) -> Option<String> {
    let folded = fold(segment);
    if SCHERZO_W.is_match(&folded) && ALLEGRO_W.is_match(&folded) {
        return Some("谐谑曲（快板）".into());
    }
    let base = CAT.tempos.iter().find(|(re, _)| re.is_match(&folded)).map(|(_, l)| l.clone())?;
    if folded.contains("pastorale") && base == "快板" {
        return Some("田园快板".into());
    }
    if folded.contains("non molto") {
        return Some(if base == "快板" { format!("不太快的{base}") } else { format!("不太{base}") });
    }
    if MOLTO_W.is_match(&folded) {
        return Some(format!("甚{base}"));
    }
    if folded.contains("con brio") {
        return Some(format!("有活力的{base}"));
    }
    if folded.contains("con moto") {
        return Some(format!("稍快的{base}"));
    }
    Some(base)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn works_and_movements() {
        assert_eq!(display_work("bach", "Goldberg Variations, BWV 988"), "《哥德堡变奏曲》BWV 988");
        assert_eq!(display_movement("I. Allegro con brio"), "有活力的快板");
        assert_eq!(display_movement("Menuets I & II"), "小步舞曲 I 与 II");
        assert_eq!(display_work("beethoven", "Symphony No. 5 in C minor, Op. 67"), "《交响曲》第5首 c小调 Op. 67");
        assert_eq!(code("Haydn: Piano Sonata in E-flat major, Hob. XVI:52").unwrap(), ("hobxvi:52".into(), "Hob. XVI:52".into()));
        assert_eq!(code("Bruckner: Symphony No. 7, WAB 107").unwrap(), ("wab107".into(), "WAB 107".into()));
        assert_eq!(code("Debussy: La Mer, CD 109").unwrap(), ("cd109".into(), "CD 109".into()));
        assert_eq!(code("Smetana: String Quartet No. 1, JB 1:105").unwrap(), ("jb1:105".into(), "JB 1:105".into()));
        assert_eq!(code("Beethoven: Piano Sonata Op. 27, Nr. 2").unwrap().0, "op27no2");
        assert_eq!(code("Beethoven: Piano Sonata Op. 27/2").unwrap().0, "op27no2");
    }
}
