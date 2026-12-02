//! Chinese labels for the local album shelf (port of `album_labels.py`).
//!
//! Keys stay the original tag text. These names are only substituted in query results, so
//! files, embedded tags and download matching are unchanged.

use crate::text::{self, name_key, rx};
use regex::Regex;
use serde::Deserialize;
use std::collections::{HashMap, HashSet};
use std::sync::LazyLock;

#[derive(Deserialize)]
struct Tables {
    artists: Vec<(String, String)>,
    albums: Vec<(String, String, String)>,
    stop: Vec<String>,
    words: Vec<(String, String)>,
    by_title: Vec<(String, String)>,
}

struct Labels {
    artists: HashMap<String, String>,
    albums: HashMap<(String, String), String>,
    stop: HashSet<String>,
    words: HashMap<String, String>,
    by_title: HashMap<String, String>,
}

static LABELS: LazyLock<Labels> = LazyLock::new(|| {
    let t: Tables = serde_json::from_str(include_str!("../data/label_tables.json")).expect("label tables");
    Labels {
        artists: t.artists.into_iter().collect(),
        albums: t.albums.into_iter().map(|(a, b, v)| ((a, b), v)).collect(),
        stop: t.stop.into_iter().collect(),
        words: t.words.into_iter().collect(),
        by_title: t.by_title.into_iter().collect(),
    }
});

static GLOSS_PUNCT: LazyLock<Regex> = LazyLock::new(|| rx(r"[()\[\]{}:：,，.。!！?？/&+\-–—]+"));
static LATIN: LazyLock<Regex> = LazyLock::new(|| rx(r"[A-Za-z]"));
static CREDIT_SEP: LazyLock<Regex> = LazyLock::new(|| rx(r"\s*(?:~|;|；|、|\s/\s)\s*"));

pub fn display_artist(name: &str) -> String {
    let t = name.trim();
    if t.is_empty() {
        return t.to_string();
    }
    LABELS.artists.get(&name_key(t)).cloned().unwrap_or_else(|| t.to_string())
}

/// Translate an English album title when most content words are known.
fn gloss_album(title: &str) -> String {
    let raw = title.trim();
    if raw.is_empty() || text::has_han(raw) {
        return raw.to_string();
    }
    let cleaned = GLOSS_PUNCT.replace_all(raw, " ");
    let key = name_key(&cleaned);
    let words: Vec<&str> = key.split(' ').filter(|w| !w.is_empty()).collect();
    if words.is_empty() {
        return raw.to_string();
    }
    let content: Vec<&&str> = words.iter().filter(|w| !LABELS.stop.contains(**w) && !text::is_digits(w)).collect();
    if content.is_empty() {
        return raw.to_string();
    }
    let mut known = 0;
    let mut parts: Vec<String> = Vec::new();
    for w in &words {
        if LABELS.stop.contains(*w) || text::is_digits(w) {
            if text::is_digits(w) {
                parts.push(w.to_string());
            }
            continue;
        }
        match LABELS.words.get(*w) {
            Some(zh) => {
                known += 1;
                if !zh.is_empty() {
                    parts.push(zh.clone());
                }
            }
            None => parts.push(w.to_string()),
        }
    }
    if content.len() > 2 || known != content.len() {
        return raw.to_string();
    }
    if parts.iter().filter(|p| text::has_han(p)).any(|p| text::clen(p) < 2) {
        return raw.to_string();
    }
    let shown = parts.concat();
    let shown = shown.trim();
    if shown.is_empty() {
        raw.to_string()
    } else {
        shown.to_string()
    }
}

pub fn display_album(album: &str, artist: &str) -> String {
    let title = album.trim();
    if title.is_empty() {
        return title.to_string();
    }
    let artist_key = name_key(artist);
    let album_key = name_key(title);
    let exact = LABELS
        .albums
        .get(&(artist_key, album_key.clone()))
        .filter(|s| !s.is_empty())
        .or_else(|| LABELS.by_title.get(&album_key).filter(|s| !s.is_empty()));
    match exact {
        Some(e) => with_original(e, title),
        None => with_original(&gloss_album(title), title),
    }
}

/// Show Chinese first, then the stored title, when the two differ.
fn with_original(zh: &str, original: &str) -> String {
    let zh = zh.trim();
    let original = original.trim();
    if zh.is_empty() {
        return original.to_string();
    }
    if original.is_empty() || zh == original || zh.contains(original) {
        return zh.to_string();
    }
    if text::has_han(original) && !LATIN.is_match(original) {
        return original.to_string();
    }
    format!("{zh}-{original}")
}

pub fn display_credit(credit: &str) -> String {
    let t = credit.trim();
    if t.is_empty() {
        return t.to_string();
    }
    let parts: Vec<&str> = CREDIT_SEP.split(t).map(str::trim).filter(|p| !p.is_empty()).collect();
    if parts.len() <= 1 {
        return display_artist(t);
    }
    let shown: Vec<String> = parts.iter().map(|p| display_artist(p)).collect();
    if shown.iter().zip(parts.iter()).all(|(a, b)| a == b) {
        return t.to_string();
    }
    shown.join(" / ")
}

/// Extra Chinese text so a Chinese query still hits the original tags.
pub fn search_aliases(title: &str, artist: &str, album: &str, album_artist: &str) -> String {
    let mut bits: Vec<String> = Vec::new();
    let aa_or_artist = if album_artist.is_empty() { artist } else { album_artist };
    for (raw, shown) in [
        (artist, display_credit(artist)),
        (album_artist, display_credit(album_artist)),
        (album, display_album(album, aa_or_artist)),
    ] {
        if !shown.is_empty() && shown != raw.trim() {
            bits.push(shown);
        }
    }
    if !title.is_empty() {
        let shown_title = display_album(title, aa_or_artist);
        if shown_title != title.trim() {
            bits.push(shown_title);
        }
    }
    bits.join(" ")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn labels() {
        assert_eq!(display_artist("Yo-Yo Ma"), "马友友");
        assert_eq!(display_credit("Yo-Yo Ma / Nobody"), "马友友 / Nobody");
        assert_eq!(display_album("Animals", ""), "动物-Animals");
        assert_eq!(display_album("Bach Cello Suites", ""), "Bach Cello Suites");
    }
}
