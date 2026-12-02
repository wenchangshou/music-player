//! Text helpers that reproduce the Python string semantics the library heuristics rely on:
//! NFKD accent folding, NFKC keys, traditional→simplified Chinese folding, `re.match`
//! anchoring, and code-point based slicing.

use regex::{Captures, Regex};
use std::sync::{LazyLock, OnceLock};
use unicode_normalization::char::canonical_combining_class;
use unicode_normalization::UnicodeNormalization;

/// Compile a pattern (panics on a bad literal pattern — these are all static).
pub fn rx(pat: &str) -> Regex {
    Regex::new(pat).unwrap_or_else(|e| panic!("bad regex {pat:?}: {e}"))
}

/// `re.match(pattern, text)` — the match must start at position 0.
pub fn re_match<'t>(re: &Regex, text: &'t str) -> Option<Captures<'t>> {
    re.captures(text).filter(|c| c.get(0).map(|m| m.start() == 0).unwrap_or(false))
}

pub fn re_is_match_start(re: &Regex, text: &str) -> bool {
    re.find(text).map(|m| m.start() == 0).unwrap_or(false)
}

/// Group text or "" (Python `match.group(n) or ""`).
pub fn grp<'a>(c: &'a Captures, n: usize) -> &'a str {
    c.get(n).map(|m| m.as_str()).unwrap_or("")
}

pub fn grp_name<'a>(c: &'a Captures, n: &str) -> &'a str {
    c.name(n).map(|m| m.as_str()).unwrap_or("")
}

/// `unicodedata.normalize("NFKD", s)` without combining marks, lowercased.
pub fn ascii_fold(text: &str) -> String {
    let folded: String = text.nfkd().filter(|c| canonical_combining_class(*c) == 0).collect();
    folded.to_lowercase()
}

pub fn nfkc(text: &str) -> String {
    text.nfkc().collect()
}

static SPACES: LazyLock<Regex> = LazyLock::new(|| rx(r"\s+"));
static HAN: LazyLock<Regex> = LazyLock::new(|| rx(r"[\x{4e00}-\x{9fff}]"));

pub fn collapse_spaces(text: &str) -> String {
    SPACES.replace_all(text, " ").into_owned()
}

pub fn has_han(text: &str) -> bool {
    HAN.is_match(text)
}

fn opencc() -> Option<&'static ferrous_opencc::OpenCC> {
    static CC: OnceLock<Option<ferrous_opencc::OpenCC>> = OnceLock::new();
    CC.get_or_init(|| ferrous_opencc::OpenCC::from_config(ferrous_opencc::config::BuiltinConfig::T2s).ok())
        .as_ref()
}

/// Fold traditional Chinese into simplified so both scripts share one name.
pub fn to_simplified(text: &str) -> String {
    if text.is_empty() || !has_han(text) {
        return text.to_string();
    }
    match opencc() {
        Some(cc) => {
            let out = cc.convert(text);
            if out.is_empty() {
                text.to_string()
            } else {
                out
            }
        }
        None => text.to_string(),
    }
}

/// `name_key` / `album_labels._key`: NFKC, simplified Chinese, single spaces, lowercase.
pub fn name_key(value: &str) -> String {
    if value.is_empty() {
        return String::new();
    }
    let folded = to_simplified(nfkc(value).trim());
    collapse_spaces(&folded).to_lowercase()
}

/// Python `str.isdigit()` for the ASCII/decimal digits these heuristics see.
pub fn is_digits(s: &str) -> bool {
    !s.is_empty() && s.chars().all(|c| c.is_numeric() && c.to_digit(10).is_some() || c.is_ascii_digit())
}

/// Python `str.strip(chars)`.
pub fn strip_chars<'a>(s: &'a str, chars: &str) -> &'a str {
    s.trim_matches(|c| chars.contains(c))
}

/// Code-point length (Python `len(str)`).
pub fn clen(s: &str) -> usize {
    s.chars().count()
}

/// Python `s[start:]` on code points.
pub fn cslice_from(s: &str, start: usize) -> &str {
    match s.char_indices().nth(start) {
        Some((i, _)) => &s[i..],
        None => "",
    }
}

/// Python `s[:end]` on code points.
pub fn cslice_to(s: &str, end: usize) -> &str {
    match s.char_indices().nth(end) {
        Some((i, _)) => &s[..i],
        None => s,
    }
}

/// Python `regex.split` (no capture groups in the pattern).
pub fn re_split<'a>(re: &Regex, text: &'a str) -> Vec<&'a str> {
    re.split(text).collect()
}

/// Escape for embedding in a pattern (`re.escape`).
pub fn escape(s: &str) -> String {
    regex::escape(s)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn folding() {
        assert_eq!(ascii_fold("Dvořák Händel"), "dvorak handel");
        assert_eq!(name_key("  張學友   Live "), "张学友 live");
        assert_eq!(cslice_from("巴赫abc", 2), "abc");
        assert_eq!(cslice_to("巴赫abc", 2), "巴赫");
    }
}
