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

pub fn is_han(c: char) -> bool {
    ('\u{4e00}'..='\u{9fff}').contains(&c) || ('\u{3400}'..='\u{4dbf}').contains(&c)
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

/// Build lowercase space-separated pinyin full & initial tokens for Chinese text so
/// users can search "周杰伦" with "zhoujielun" or "zjl", and "月之暗面" with "yzam".
pub fn pinyin_terms(text: &str) -> String {
    use pinyin::ToPinyin;
    if text.is_empty() || !has_han(text) {
        return String::new();
    }
    let simp = to_simplified(text);
    let mut full = String::with_capacity(simp.len() * 2);
    let mut initials = String::with_capacity(simp.len());
    let mut in_ascii_word = false;
    for ch in simp.chars() {
        if let Some(py) = ch.to_pinyin() {
            in_ascii_word = false;
            let plain = py.plain();
            full.push_str(plain);
            if let Some(first) = plain.chars().next() {
                initials.push(first);
            }
        } else if ch.is_ascii_alphanumeric() {
            let low = ch.to_ascii_lowercase();
            full.push(low);
            if !in_ascii_word {
                initials.push(low);
                in_ascii_word = true;
            }
        } else {
            in_ascii_word = false;
            if !full.ends_with(' ') && !full.is_empty() {
                full.push(' ');
            }
            if !initials.ends_with(' ') && !initials.is_empty() {
                initials.push(' ');
            }
        }
    }
    let f_trim = full.trim();
    let i_trim = initials.trim();
    let f_joined: String = f_trim.chars().filter(|c| !c.is_whitespace()).collect();
    let i_joined: String = i_trim.chars().filter(|c| !c.is_whitespace()).collect();
    let mut parts: Vec<&str> = Vec::new();
    if !f_trim.is_empty() {
        parts.push(f_trim);
    }
    if !f_joined.is_empty() && f_joined != f_trim {
        parts.push(&f_joined);
    }
    if !i_trim.is_empty() && i_trim != f_trim {
        parts.push(i_trim);
    }
    if !i_joined.is_empty() && i_joined != i_trim && i_joined != f_joined {
        parts.push(&i_joined);
    }
    parts.join(" ")
}

/// First A–Z index bucket for a Chinese or Latin name (skips leading punctuation/brackets).
pub fn alpha_bucket(text: &str) -> char {
    use pinyin::ToPinyin;
    let simp = to_simplified(text);
    for ch in simp.chars() {
        if ch.is_ascii_alphabetic() {
            return ch.to_ascii_uppercase();
        }
        if let Some(py) = ch.to_pinyin() {
            if let Some(first) = py.plain().chars().next() {
                if first.is_ascii_alphabetic() {
                    return first.to_ascii_uppercase();
                }
            }
        }
        if ch.is_ascii_digit() {
            return '#';
        }
    }
    '#'
}

/// Pinyin-aware lowercase sort key so Chinese & Latin names interleave naturally by A–Z.
pub fn sort_key_pinyin(text: &str) -> String {
    use pinyin::ToPinyin;
    let simp = to_simplified(text.trim());
    let mut out = String::with_capacity(simp.len() * 2);
    for ch in simp.chars() {
        if let Some(py) = ch.to_pinyin() {
            out.push_str(py.plain());
            out.push(' ');
        } else {
            for lc in ch.to_lowercase() {
                out.push(lc);
            }
        }
    }
    collapse_spaces(&out).trim().to_string()
}

#[cfg(test)]
mod pinyin_tests {
    use super::*;

    #[test]
    fn pinyin_search_and_alpha_bucket_work() {
        let terms = pinyin_terms("周杰伦");
        assert!(terms.contains("zhoujielun"), "got: {terms}");
        assert!(terms.contains("zjl"), "got: {terms}");
        assert_eq!(alpha_bucket("周杰伦"), 'Z');
        assert_eq!(alpha_bucket("《月之暗面》"), 'Y');
        assert_eq!(alpha_bucket("Pink Floyd"), 'P');
        assert_eq!(alpha_bucket("1989"), '#');
        assert!(sort_key_pinyin("贝多芬") < sort_key_pinyin("周杰伦"));
    }
}

/// Escape for embedding in a pattern (`re.escape`).
pub fn escape(s: &str) -> String {
    regex::escape(s)
}

// ==========================================================================================
// Broad Bilingual & Fuzzy Search Engine (Simplified/Traditional, Diacritic Folding,
// Punctuation-Insensitive Compact Matching, Built-in + Live zh_name_dict Bidirectional
// Synonym Expansion, and Tier-2 Partial/Bigram Relevance Scoring)
// ==========================================================================================

/// Fold traditional→simplified, strip Latin accents/diacritics (Dvořák → dvorak),
/// lowercase, and normalize separators to single spaces.
pub fn search_norm(text: &str) -> String {
    if text.is_empty() {
        return String::new();
    }
    let simp = to_simplified(text);
    let folded = ascii_fold(&simp);
    let mut out = String::with_capacity(folded.len());
    let mut prev_space = true;
    for ch in folded.chars() {
        let keep = ch.is_alphanumeric() || ('\u{4e00}'..='\u{9fff}').contains(&ch);
        if keep {
            out.push(ch);
            prev_space = false;
        } else if !prev_space {
            out.push(' ');
            prev_space = true;
        }
    }
    out.trim().to_string()
}

/// Remove all whitespace and punctuation from `search_norm(text)` so `"op. 9"`, `"op 9"`,
/// `"op9"`, `"ac/dc"`, `"acdc"` all normalize identically.
pub fn search_compact(text: &str) -> String {
    search_norm(text).chars().filter(|c| !c.is_whitespace()).collect()
}

/// Curated bidirectional bilingual synonym groups for Classical & Popular music.
const BILINGUAL_GROUPS: &[&[&str]] = &[
    // Classical composers
    &["beethoven", "贝多芬"],
    &["mozart", "莫扎特", "莫札特"],
    &["bach", "巴赫", "巴哈"],
    &["chopin", "肖邦", "萧邦"],
    &["tchaikovsky", "柴可夫斯基", "柴科夫斯基", "老柴"],
    &["rachmaninoff", "rachmaninov", "拉赫玛尼诺夫", "拉赫马尼诺夫", "拉赫"],
    &["debussy", "德彪西", "德布西"],
    &["ravel", "拉威尔"],
    &["mahler", "马勒"],
    &["brahms", "勃拉姆斯", "布拉姆斯"],
    &["schubert", "舒伯特"],
    &["schumann", "舒曼"],
    &["haydn", "海顿"],
    &["liszt", "李斯特"],
    &["vivaldi", "维瓦尔第", "韦瓦第"],
    &["dvorak", "德沃夏克", "德弗札克"],
    &["sibelius", "西贝柳斯"],
    &["prokofiev", "普罗科菲耶夫"],
    &["shostakovich", "肖斯塔科维奇", "萧斯塔科维奇", "老肖"],
    &["stravinsky", "斯特拉文斯基"],
    &["mendelssohn", "门德尔松", "孟德尔颂"],
    &["handel", "亨德尔", "韩德尔"],
    &["wagner", "瓦格纳", "华格纳"],
    &["verdi", "威尔第"],
    &["puccini", "普契尼"],
    &["rossini", "罗西尼"],
    &["paganini", "帕格尼尼"],
    &["elgar", "埃尔加", "艾尔加"],
    &["holst", "霍尔斯特"],
    &["strauss", "施特劳斯", "斯特劳斯"],
    &["bruckner", "布鲁克纳"],
    &["bartok", "巴托克"],
    &["saint saens", "圣桑"],
    &["faure", "福雷"],
    &["satie", "萨蒂"],
    &["grieg", "格里格"],
    &["berlioz", "柏辽兹"],
    &["bizet", "比才"],
    &["mussorgsky", "穆索尔斯基"],
    &["rimsky korsakov", "里姆斯基科萨科夫"],
    &["albeniz", "阿尔贝尼兹"],
    &["piazzolla", "皮亚佐拉"],
    // Conductors, soloists, orchestras & labels
    &["karajan", "卡拉扬"],
    &["abbado", "阿巴多"],
    &["bernstein", "伯恩斯坦"],
    &["solti", "索尔蒂"],
    &["furtwangler", "富特文格勒"],
    &["kleiber", "克莱伯"],
    &["celibidache", "切利比达克"],
    &["mravinsky", "穆拉文斯基"],
    &["bohm", "伯姆"],
    &["bavaria", "巴伐利亚"],
    &["berliner philharmoniker", "berlin philharmonic", "柏林爱乐"],
    &["wiener philharmoniker", "vienna philharmonic", "维也纳爱乐"],
    &["london symphony", "lso", "伦敦交响"],
    &["concertgebouw", "皇家音乐厅管弦乐团", "阿姆斯特丹皇家音乐厅"],
    &["argerich", "阿格里奇"],
    &["pollini", "波利尼"],
    &["richter", "里赫特", "李赫特"],
    &["horowitz", "霍洛维茨"],
    &["gould", "古尔德"],
    &["rubinstein", "鲁宾斯坦"],
    &["zimerman", "齐默尔曼"],
    &["brendel", "布伦德尔"],
    &["ashkenazy", "阿什肯纳齐"],
    &["heifetz", "海菲兹"],
    &["oistrakh", "奥伊斯特拉赫"],
    &["perlman", "帕尔曼"],
    &["mutter", "穆特"],
    &["du pre", "杜普蕾"],
    &["rostropovich", "罗斯特罗波维奇"],
    &["yo yo ma", "马友友"],
    &["lang lang", "郎朗"],
    &["yuja wang", "王羽佳"],
    &["deutsche grammophon", "dg", "德意志留声机"],
    &["decca", "迪卡"],
    &["philips", "飞利浦"],
    // Classical forms & iconic works
    &["symphony", "交响曲", "交响乐"],
    &["concerto", "协奏曲"],
    &["sonata", "奏鸣曲"],
    &["nocturne", "夜曲"],
    &["prelude", "前奏曲"],
    &["etude", "练习曲"],
    &["waltz", "圆舞曲", "华尔兹"],
    &["quartet", "四重奏"],
    &["quintet", "五重奏"],
    &["trio", "三重奏"],
    &["requiem", "安魂曲"],
    &["mass", "弥撒"],
    &["opera", "歌剧"],
    &["overture", "序曲"],
    &["suite", "组曲"],
    &["variations", "变奏曲"],
    &["rhapsody", "狂想曲"],
    &["fantasia", "fantasy", "幻想曲"],
    &["serenade", "小夜曲"],
    &["ballade", "叙事曲"],
    &["impromptu", "即兴曲"],
    &["piano", "钢琴"],
    &["violin", "小提琴"],
    &["cello", "大提琴"],
    &["flute", "长笛"],
    &["guitar", "吉他"],
    &["moonlight", "月光"],
    &["pastoral", "田园"],
    &["eroica", "英雄"],
    &["fate", "destiny", "命运"],
    &["new world", "新世界", "自新大陆"],
    &["four seasons", "四季"],
    &["goldberg", "哥德堡", "戈德堡"],
    &["well tempered", "平均律"],
    &["swan lake", "天鹅湖"],
    &["nutcracker", "胡桃夹子"],
    &["planets", "行星组曲"],
    &["pictures at an exhibition", "图画展览会"],
    &["bolero", "波莱罗"],
    &["clair de lune", "月光"],
    // Popular / Rock / Jazz / Film / C-Pop / J-Pop
    &["jay chou", "周杰伦"],
    &["jj lin", "林俊杰"],
    &["eason chan", "陈奕迅"],
    &["faye wong", "王菲"],
    &["gem", "邓紫棋"],
    &["jacky cheung", "张学友"],
    &["leslie cheung", "张国荣"],
    &["andy lau", "刘德华"],
    &["aaron kwok", "郭富城"],
    &["leon lai", "黎明"],
    &["teresa teng", "邓丽君"],
    &["tsai chin", "蔡琴"],
    &["david tao", "陶喆"],
    &["wang leehom", "leehom", "王力宏"],
    &["mayday", "五月天"],
    &["sodagreen", "苏打绿"],
    &["joe hisaishi", "久石让"],
    &["ryuichi sakamoto", "坂本龙一"],
    &["yiruma", "李闰珉"],
    &["ludovico einaudi", "einaudi", "鲁多维科艾奥迪", "艾奥迪"],
    &["hans zimmer", "汉斯季默"],
    &["john williams", "约翰威廉姆斯"],
    &["ennio morricone", "莫里康内"],
    &["beatles", "披头士", "甲壳虫"],
    &["pink floyd", "平克弗洛伊德"],
    &["queen", "皇后乐队", "皇后"],
    &["coldplay", "酷玩", "酷玩乐队", "冷玩"],
    &["radiohead", "电台司令"],
    &["nirvana", "涅槃"],
    &["led zeppelin", "齐柏林飞艇"],
    &["rolling stones", "滚石"],
    &["eagles", "老鹰乐队", "老鹰"],
    &["carpenters", "木匠乐队", "卡朋特"],
    &["michael jackson", "迈克尔杰克逊"],
    &["taylor swift", "泰勒斯威夫特", "泰勒", "霉霉"],
    &["adele", "阿黛尔"],
    &["billie eilish", "比莉艾利什", "碧梨"],
    &["ed sheeran", "艾德希兰", "黄老板"],
    &["bruno mars", "布鲁诺马尔斯", "火星哥"],
    &["linkin park", "林肯公园"],
    &["maroon 5", "魔力红"],
    &["imagine dragons", "梦龙"],
    &["oasis", "绿洲"],
    &["secret garden", "神秘园"],
    &["bandari", "班得瑞"],
    &["norah jones", "诺拉琼斯"],
    &["miles davis", "迈尔斯戴维斯"],
    &["bill evans", "比尔埃文斯"],
    &["chet baker", "切特贝克"],
    &["john coltrane", "约翰科尔特兰"],
    &["ella fitzgerald", "艾拉菲茨杰拉德"],
    &["frank sinatra", "弗兰克辛纳屈"],
    &["diana krall", "戴安娜克瑞儿"],
    // Chinese/Arabic numeral aliases
    &["第一", "第1", "no 1", "no1"],
    &["第二", "第2", "no 2", "no2"],
    &["第三", "第3", "no 3", "no3"],
    &["第四", "第4", "no 4", "no4"],
    &["第五", "第5", "no 5", "no5"],
    &["第六", "第6", "no 6", "no6"],
    &["第七", "第7", "no 7", "no7"],
    &["第八", "第8", "no 8", "no8"],
    &["第九", "第9", "no 9", "no9"],
    &["第十", "第10", "no 10", "no10"],
];

fn split_mixed_tokens(norm: &str) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for raw_tok in norm.split_whitespace() {
        let mut cur = String::new();
        let mut prev_kind = 0u8; // 1=han, 2=latin, 3=digit
        for ch in raw_tok.chars() {
            let k = if ('\u{4e00}'..='\u{9fff}').contains(&ch) {
                1
            } else if ch.is_ascii_digit() {
                3
            } else {
                2
            };
            if prev_kind != 0 && k != prev_kind && !cur.is_empty() {
                out.push(std::mem::take(&mut cur));
            }
            cur.push(ch);
            prev_kind = k;
        }
        if !cur.is_empty() {
            out.push(cur);
        }
    }
    out
}

fn push_unique(vec: &mut Vec<String>, s: String) {
    let t = s.trim();
    if t.is_empty() {
        return;
    }
    if !vec.iter().any(|x| x == t) {
        vec.push(t.to_string());
    }
}

fn expand_token_aliases(tok: &str, extra_dict: &[(String, String)]) -> Vec<String> {
    let mut variants = vec![tok.to_string()];
    let tok_compact: String = tok.chars().filter(|c| !c.is_whitespace()).collect();
    if !tok_compact.is_empty() && tok_compact != tok {
        variants.push(tok_compact.clone());
    }
    // Check built-in bilingual synonym groups
    for group in BILINGUAL_GROUPS {
        let hit = group.iter().any(|&term| {
            let tc: String = term.chars().filter(|c| !c.is_whitespace()).collect();
            term == tok
                || tc == tok_compact
                || (tok.chars().count() >= 2 && term.contains(tok))
                || (term.chars().count() >= 2 && tok.contains(term))
        });
        if hit {
            for &term in *group {
                push_unique(&mut variants, term.to_string());
                let tc: String = term.chars().filter(|c| !c.is_whitespace()).collect();
                if tc != term {
                    push_unique(&mut variants, tc);
                }
            }
        }
    }
    // Check live zh_name_dict / zh_name_changes pairs (bidirectional!)
    if tok.chars().count() >= 2 {
        let mut added_dict = 0usize;
        for (orig, val) in extra_dict {
            if added_dict >= 12 {
                break;
            }
            let on = search_norm(orig);
            let vn = search_norm(val);
            if on.is_empty() || vn.is_empty() || on == vn {
                continue;
            }
            let oc: String = on.chars().filter(|c| !c.is_whitespace()).collect();
            let vc: String = vn.chars().filter(|c| !c.is_whitespace()).collect();
            if on == tok || oc == tok_compact || (tok.chars().count() >= 3 && (on.contains(tok) || tok.contains(&on))) {
                push_unique(&mut variants, vn);
                push_unique(&mut variants, vc);
                added_dict += 1;
            } else if vn == tok || vc == tok_compact || (tok.chars().count() >= 2 && (vn.contains(tok) || tok.contains(&vn))) {
                push_unique(&mut variants, on);
                push_unique(&mut variants, oc);
                added_dict += 1;
            }
        }
    }
    variants
}

/// Broad query matcher supporting bilingual synonyms, diacritic folding, punctuation-stripped
/// compact forms, pinyin, and Tier-2 partial/bigram fallback scoring.
pub struct BroadQuery {
    pub raw_norm: String,
    pub compact: String,
    pub token_groups: Vec<Vec<String>>,
    pub han_bigrams: Vec<String>,
}

impl BroadQuery {
    pub fn parse(raw: &str, extra_dict: &[(String, String)]) -> Self {
        let raw_norm = search_norm(raw);
        let compact: String = raw_norm.chars().filter(|c| !c.is_whitespace()).collect();
        let raw_tokens = split_mixed_tokens(&raw_norm);
        let mut token_groups: Vec<Vec<String>> = Vec::with_capacity(raw_tokens.len());
        for tok in &raw_tokens {
            token_groups.push(expand_token_aliases(tok, extra_dict));
        }
        // Also expand the whole phrase if it matches a multi-word bilingual phrase (e.g. "pink floyd", "new world")
        let whole_aliases = if raw_tokens.len() >= 2 {
            expand_token_aliases(&raw_norm, extra_dict)
        } else {
            vec![]
        };
        if whole_aliases.len() > 2 && token_groups.len() <= 3 {
            // Attach whole-phrase alias check as a fast alternate match
            let mut merged = whole_aliases;
            push_unique(&mut merged, raw_norm.clone());
            if !compact.is_empty() {
                push_unique(&mut merged, compact.clone());
            }
            // If whole phrase itself is a known single entity (e.g. "pink floyd" -> "平克弗洛伊德"),
            // allow matching that single entity directly in addition to individual tokens!
            if merged.iter().any(|v| has_han(v)) && !has_han(&raw_norm) {
                token_groups = vec![merged];
            } else if merged.iter().any(|v| !has_han(v)) && has_han(&raw_norm) && raw_tokens.len() == 1 {
                token_groups = vec![merged];
            }
        }

        // Overlapping 2-char Han bigrams for Tier-2 broad fallback when exact Chinese wording differs
        let han_chars: Vec<char> = raw_norm.chars().filter(|c| ('\u{4e00}'..='\u{9fff}').contains(c)).collect();
        let mut han_bigrams = Vec::new();
        if han_chars.len() >= 2 {
            for w in han_chars.windows(2) {
                let bg: String = w.iter().collect();
                push_unique(&mut han_bigrams, bg);
            }
        }
        Self { raw_norm, compact, token_groups, han_bigrams }
    }

    pub fn is_empty(&self) -> bool {
        self.token_groups.is_empty()
    }

    /// Tier-1 strict match: every token group hits via at least one bilingual/normalized variant.
    pub fn matches_strict(&self, hay: &str, hay_compact: &str) -> bool {
        if self.token_groups.is_empty() {
            return true;
        }
        self.token_groups.iter().all(|group| {
            group.iter().any(|v| hay.contains(v.as_str()) || (!hay_compact.is_empty() && hay_compact.contains(v.as_str())))
        })
    }

    /// Tier-2 broad relevance score (0 = not relevant). Used when Tier-1 returns 0 hits so
    /// slightly different translations or extra words still surface matching library tracks.
    pub fn broad_score(&self, hay: &str, hay_compact: &str) -> u32 {
        if self.token_groups.is_empty() {
            return 0;
        }
        let mut score: u32 = 0;
        let mut matched_groups: usize = 0;
        for group in &self.token_groups {
            if let Some(best) = group
                .iter()
                .filter(|v| hay.contains(v.as_str()) || (!hay_compact.is_empty() && hay_compact.contains(v.as_str())))
                .map(|v| v.chars().count())
                .max()
            {
                matched_groups += 1;
                // Weight longer / Chinese tokens higher than single digits
                score += if best >= 3 { 30 } else if best == 2 { 22 } else { 8 };
            }
        }
        // Require at least half the token groups (or ≥1 substantial token) to match
        let need_groups = (self.token_groups.len() + 1) / 2;
        if matched_groups >= need_groups && score >= 20 {
            return score + (matched_groups as u32) * 10;
        }
        // Fallback for slightly differently worded Chinese titles/artists (e.g. "蓝色多瑙河圆舞曲" vs "蓝色多瑙河")
        if self.han_bigrams.len() >= 2 {
            let mut bg_hits = 0u32;
            for bg in &self.han_bigrams {
                if hay.contains(bg.as_str()) {
                    bg_hits += 1;
                }
            }
            if bg_hits >= 2 || (self.han_bigrams.len() == 2 && bg_hits >= 1 && score > 0) {
                return score + bg_hits * 14;
            }
        }
        0
    }
}

/// Produce an alternate-script query for online platforms (e.g. Chinese→English for TIDAL/Qobuz,
/// or English→Chinese for NetEase) when the primary query returns 0 hits.
pub fn alternate_script_query(raw: &str, prefer_latin: bool, extra_dict: &[(String, String)]) -> Option<String> {
    let norm = search_norm(raw);
    if norm.is_empty() {
        return None;
    }
    let whole = expand_token_aliases(&norm, extra_dict);
    if let Some(hit) = whole.iter().find(|v| {
        let is_han = has_han(v);
        if prefer_latin { !is_han && v.chars().count() >= 3 } else { is_han && v.chars().count() >= 2 }
    }) {
        if hit != &norm {
            return Some(hit.clone());
        }
    }
    let tokens = split_mixed_tokens(&norm);
    let mut changed = false;
    let mut rebuilt = Vec::with_capacity(tokens.len());
    for tok in &tokens {
        let alts = expand_token_aliases(tok, extra_dict);
        if let Some(hit) = alts.iter().find(|v| {
            let is_han = has_han(v);
            if prefer_latin { !is_han && v.chars().count() >= 2 } else { is_han && v.chars().count() >= 2 }
        }) {
            if hit != tok {
                changed = true;
                rebuilt.push(hit.clone());
                continue;
            }
        }
        rebuilt.push(tok.clone());
    }
    if changed { Some(rebuilt.join(" ")) } else { None }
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

    #[test]
    fn broad_bilingual_and_fuzzy_search_works() {
        let dict = vec![("Hotel California".to_string(), "加州旅馆".to_string())];
        // Diacritics & bilingual composer + form + numeral
        let hay_beeth = search_norm("Ludwig van Beethoven — Symphony No. 5 in C Minor");
        let cmp_beeth = search_compact("Ludwig van Beethoven — Symphony No. 5 in C Minor");
        let q1 = BroadQuery::parse("贝多芬 第五交响曲", &dict);
        assert!(q1.matches_strict(&hay_beeth, &cmp_beeth));

        // Diacritic folding
        let hay_dv = search_norm("Antonín Dvořák: Symphony No. 9 New World");
        let cmp_dv = search_compact("Antonín Dvořák: Symphony No. 9 New World");
        let q2 = BroadQuery::parse("dvorak 新世界", &dict);
        assert!(q2.matches_strict(&hay_dv, &cmp_dv));

        // Live zh_name_dict bidirectional matching
        let hay_hc = search_norm("Eagles - Hotel California (Live)");
        let cmp_hc = search_compact("Eagles - Hotel California (Live)");
        let q3 = BroadQuery::parse("老鹰 加州旅馆", &dict);
        assert!(q3.matches_strict(&hay_hc, &cmp_hc));

        // Alternative translation wording ("冷玩" -> "Coldplay")
        let hay_cp = search_norm("Coldplay - Yellow");
        let cmp_cp = search_compact("Coldplay - Yellow");
        let q4 = BroadQuery::parse("冷玩 yellow", &dict);
        assert!(q4.matches_strict(&hay_cp, &cmp_cp));

        // Tier-2 broad fallback when extra unmatched word is added
        let q5 = BroadQuery::parse("冷玩 yellow 现场无损版", &dict);
        assert!(!q5.matches_strict(&hay_cp, &cmp_cp));
        assert!(q5.broad_score(&hay_cp, &cmp_cp) >= 40);

        // Online alternate script query translation
        assert_eq!(alternate_script_query("平克弗洛伊德", true, &dict).as_deref(), Some("pink floyd"));
        assert_eq!(alternate_script_query("加州旅馆", true, &dict).as_deref(), Some("hotel california"));
    }
}
