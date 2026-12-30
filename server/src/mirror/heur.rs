//! Classical-music identity heuristics for mirrored libraries (from `library_mirror.py`):
//! composer/performer detection, work/movement parsing, movement clustering, edition tokens,
//! regional facets and artist splitting. Every function mirrors its Python original so the
//! shelves render identically after the switch to Rust.

use super::MTrack;
use crate::labels;
use crate::text::{self, ascii_fold, clen, cslice_from, grp, grp_name, name_key, re_match, rx};
use regex::Regex;
use serde::Deserialize;
use serde_json::{json, Value};
use std::collections::{BTreeSet, HashMap, HashSet};
use std::sync::LazyLock;

// ------------------------------------------------------------------------------------------
// Tables
// ------------------------------------------------------------------------------------------

#[derive(Deserialize)]
struct Tables {
    composers: Vec<(String, String, Vec<String>)>,
    performer_labels: Vec<(Vec<String>, String)>,
    confirmed_releases: Vec<(String, i64, i64, i64, String, String)>,
    release_cast: Vec<(String, Vec<(String, String)>)>,
    work_cast: Vec<(String, String, Vec<(String, String)>)>,
}

static TABLES: LazyLock<Tables> =
    LazyLock::new(|| serde_json::from_str(include_str!("../../data/mirror_tables.json")).expect("mirror tables"));

#[derive(Deserialize)]
struct ComposerEras {
    era_order: Vec<String>,
    by_key: HashMap<String, (String, String)>,
    by_alias: HashMap<String, (String, String)>,
}

static COMPOSER_ERAS: LazyLock<ComposerEras> =
    LazyLock::new(|| serde_json::from_str(include_str!("../../data/composer_eras.json")).expect("composer eras"));

pub fn era_order() -> &'static [String] {
    &COMPOSER_ERAS.era_order
}

pub const FORM_ORDER: &[&str] = &[
    "交响曲",
    "协奏曲",
    "奏鸣曲",
    "室内乐",
    "独奏与组曲",
    "管弦与芭蕾",
    "声乐与歌剧",
    "宗教与合唱",
];

pub fn form_order() -> &'static [&'static str] {
    FORM_ORDER
}

pub fn composer_english_name(key: &str, name: &str) -> String {
    if let Some((_, right)) = name.split_once(" · ") {
        let r = right.trim();
        if !r.is_empty() && r.chars().any(|c| c.is_ascii_alphabetic()) {
            return r.to_string();
        }
    }
    let k = key.trim().to_lowercase();
    for (tk, tlabel, _) in TABLES.composers.iter() {
        if tk.to_lowercase() == k || tk.replace('-', "_") == k.replace('-', "_") {
            if let Some((_, right)) = tlabel.split_once(" · ") {
                return right.trim().to_string();
            }
        }
    }
    if name.chars().any(|c| c.is_ascii_alphabetic()) {
        return name.trim().to_string();
    }
    name.trim().to_string()
}

pub fn classical_streaming_query(comp_key: &str, comp_name: &str, work_title: &str) -> String {
    let eng_comp = composer_english_name(comp_key, comp_name);
    if work_title.trim().is_empty() {
        return eng_comp;
    }
    static CAT_RE: LazyLock<Regex> = LazyLock::new(|| {
        rx(r"(?i)\b((?:Hob\.?\s*[IVX]+[a-z]?\s*:\s*\d+[a-z]?|(?:BWV|HWV|RV|WoO|KV|K|Op|D|S|L|M|CD|WAB|JB|TrV|TWV|Wq|Anh|SZ|BB|MWV|WWV|Kk)\s*\.?\s*\d+(?::\d+)?[a-z]?))\b")
    });
    if let Some(m) = CAT_RE.find(work_title) {
        let code = m.as_str().trim();
        if !eng_comp.is_empty() {
            return format!("{eng_comp} {code}");
        }
        return code.to_string();
    }
    let clean_work = work_title.split(['（', '(']).next().unwrap_or(work_title).trim();
    if !eng_comp.is_empty() {
        format!("{eng_comp} {clean_work}")
    } else {
        clean_work.to_string()
    }
}

pub fn classify_work_form(title: &str) -> &'static str {
    let s = title.trim().to_lowercase();
    if s.is_empty() {
        return "";
    }
    let has = |keys: &[&str]| keys.iter().any(|k| s.contains(k));
    if has(&["交响曲", "交响诗", "交响变奏", "交响舞曲", "交响组曲", "symphony", "symphonic", "sinfonia"]) {
        return "交响曲";
    }
    if has(&["协奏曲", "小协奏曲", "大协奏曲", "concerto", "concertino"]) {
        return "协奏曲";
    }
    if has(&["四重奏", "三重奏", "五重奏", "六重奏", "七重奏", "八重奏", "二重奏", "室内乐", "quartet", "trio", "quintet", "sextet", "octet", "duo"]) {
        return "室内乐";
    }
    if has(&["奏鸣曲", "小奏鸣曲", "sonata", "sonatina"]) {
        return "奏鸣曲";
    }
    if has(&[
        "弥撒", "安魂曲", "受难曲", "清唱剧", "康塔塔", "圣母悼歌", "圣母颂", "经文歌", "众赞歌", "圣咏",
        "弥赛亚", "诗篇", "赞美诗", "圣歌", "耶稣", "救主", "bwv 6",
        "mass", "requiem", "passion", "cantata", "oratorio", "stabat", "magnificat", "te deum", "ave maria",
        "messiah", "psalm", "hymn", "chorale", "salve", "vespers", "gloria", "kyrie", "credo", "agnus dei",
    ]) {
        return "宗教与合唱";
    }
    if has(&[
        "歌剧", "咏叹调", "序曲", "前奏曲与爱之死", "女武神", "特里斯坦", "莱茵的黄金", "齐格弗里德", "众神的黄昏",
        "帕西法尔", "罗恩格林", "汤豪瑟", "纽伦堡", "漂泊的荷兰人", "尼伯龙根", "奥赛罗", "托斯卡", "蝴蝶夫人",
        "波希米亚人", "图兰朵", "卡门", "茶花女", "魔笛", "费加罗", "唐璜", "弄臣", "阿依达",
        "艺术歌曲", "声乐", "合唱", "歌曲", "之歌", "民歌", "恋歌", "连篇歌曲", "幕",
        "opera", "aria", "lieder", "lied", "song", "chanson", "melodie", "mélodie", "overture", "vocalise",
    ]) {
        return "声乐与歌剧";
    }
    if has(&[
        "前奏曲", "赋格", "练习曲", "夜曲", "叙事曲", "谐谑曲", "圆舞曲", "玛祖卡", "波兰舞曲", "即兴曲",
        "变奏曲", "主题与变奏", "组曲", "帕蒂塔", "托卡塔", "幻想曲", "狂想曲", "创意曲", "平均律", "哥德堡",
        "音乐的奉献", "赋格的艺术", "镜子", "幽默曲", "无伴奏", "键盘", "管风琴", "羽管键琴", "钢琴",
        "大提琴组曲", "小提琴帕蒂塔", "prelude", "prélude", "fugue", "etude", "étude", "nocturne", "ballade",
        "scherzo", "waltz", "mazurka", "polonaise", "impromptu", "variations", "suite", "partita", "toccata",
        "fantasia", "rhapsody", "piano", "keyboard", "organ", "invention", "well-tempered", "goldberg",
        "bagatelle", "arabesque", "berceuse", "barcarolle", "humoresque",
    ]) {
        return "独奏与组曲";
    }
    if has(&[
        "芭蕾", "舞曲", "管弦乐", "小夜曲", "嬉游曲", "进行曲", "间奏曲", "音诗", "田园", "随想曲",
        "船歌", "摇篮曲", "哀歌", "悲歌", "浪漫曲", "大海", "图画展览会", "波莱罗", "达芙妮", "春之祭",
        "火鸟", "彼得鲁什卡", "天鹅湖", "胡桃夹子", "睡美人", "水上音乐", "焰火", "动物狂欢节", "行星",
        "四季", "查拉图斯特拉", "蒂尔", "英雄生涯", "水仙女", "游戏",
        "ballet", "dance", "orchestr", "serenade", "divertimento", "march", "intermezzo", "capriccio",
        "elegy", "romance", "bolero", "firebird", "rite of spring", "pictures at an exhibition",
        "carnival of the animals", "water music", "planets", "four seasons",
    ]) {
        return "管弦与芭蕾";
    }
    ""
}

pub fn composer_era_years(key: &str, name: &str) -> (String, String) {
    let k = key.trim().to_lowercase();
    if !k.is_empty() {
        if let Some(v) = COMPOSER_ERAS.by_key.get(&k) {
            return v.clone();
        }
        let k_under = k.replace('-', "_");
        if let Some(v) = COMPOSER_ERAS.by_key.get(&k_under) {
            return v.clone();
        }
        let k_dash = k.replace('_', "-");
        if let Some(v) = COMPOSER_ERAS.by_key.get(&k_dash) {
            return v.clone();
        }
    }
    let trimmed = name.trim();
    if !trimmed.is_empty() {
        let lower = trimmed.to_lowercase();
        if let Some(v) = COMPOSER_ERAS.by_alias.get(&lower) {
            return v.clone();
        }
        for sep in [" · ", " / ", "·", "/"] {
            if trimmed.contains(sep) {
                for part in trimmed.split(sep) {
                    let p = part.trim().to_lowercase();
                    if let Some(v) = COMPOSER_ERAS.by_alias.get(&p) {
                        return v.clone();
                    }
                    let pf = ascii_fold(part.trim());
                    if let Some(v) = COMPOSER_ERAS.by_alias.get(&pf) {
                        return v.clone();
                    }
                }
            }
        }
        let folded = ascii_fold(trimmed);
        if let Some(v) = COMPOSER_ERAS.by_alias.get(&folded) {
            return v.clone();
        }
    }
    (String::new(), String::new())
}

pub type Pair = (String, String);

pub fn composers() -> &'static [(String, String, Vec<String>)] {
    &TABLES.composers
}

static COMPOSER_FOLDED: LazyLock<Vec<(String, String, Vec<String>)>> = LazyLock::new(|| {
    TABLES.composers.iter().map(|(k, l, a)| (k.clone(), l.clone(), a.iter().map(|x| ascii_fold(x)).collect())).collect()
});

static PERFORMER_BY_FOLD: LazyLock<HashMap<String, String>> = LazyLock::new(|| {
    let mut m = HashMap::new();
    for (aliases, label) in TABLES.performer_labels.iter() {
        for a in aliases {
            m.entry(performer_fold(a)).or_insert_with(|| label.clone());
        }
    }
    m
});

// ------------------------------------------------------------------------------------------
// Regexes
// ------------------------------------------------------------------------------------------

macro_rules! re {
    ($name:ident, $pat:expr) => {
        static $name: LazyLock<Regex> = LazyLock::new(|| rx($pat));
    };
}

re!(ARTIST_SEP, r"(?i)\s*(?:~|;|；|、|\s/\s|\s+(?:feat\.?|ft\.|featuring)\s+)\s*");
re!(CJK, r"[\x{4e00}-\x{9fff}\x{3040}-\x{30ff}\x{ac00}-\x{d7af}]");
re!(CJK_COMMA, r"\s*[,，]\s*");
re!(SPACES, r"\s+");
re!(CLASSICAL_GENRE, r"(?i)古典|歌剧|室内乐|协奏曲|交响|奏鸣曲|巴洛克|classical|baroque|opera|symphon|concerto|chamber|orchestral");
re!(CLASSICAL_CAT, r"(?i)\b(Op\.?\s?\d|BWV\s?\d|KV?\.?\s?\d{2,3}|Hob\.|RV\s?\d|HWV\s?\d|WoO\s?\d)");
re!(CLASSICAL_CHOIR, r"(?i)Choir|Chorus|\bChor\b|\bChorale\b|Singverein|合唱团");
re!(
    CLASSICAL_ENSEMBLE,
    r"(?i)Orchestr|Philharmoni|Symphon|Sinfoni|Quartet|Quartett|Ensemble|Choir|Consort|Staatskapelle|\bBay Brass\b|Academy of St\.? Martin in the Fields|交响乐团|爱乐|室内乐团|四重奏|合唱团|管弦乐团"
);
re!(POP_ROCK_FOLK, r"(?i)pop|rock|hip-hop|jazz|folk");
re!(POP_ROCK, r"(?i)pop|rock|hip-hop|jazz");
re!(
    WORK_ROMAN,
    r"(?i)^(.+?)\s*[-–—]\s*((?:[IVX]+\.|No\.\s*\d+|Mov\.|Allegro|Adagio|Andante|Presto|Largo|Lento|Scherzo|Finale|Moderato|Vivace|Menuetto|Minuet|Rondo|Grave|Maestoso).*)$"
);
re!(
    CONDUCTOR_HINT,
    r"(?i)Karajan|Abbado|Bernstein|Solti|Böhm|Bohm|Furtwängler|Toscanini|Klemperer|Haitink|Rattle|Barenboim|Dudamel|Muti|Boulez|Chailly|Jansons|Nelsons|Thielemann|Gergiev|Ozawa|Mehta|Maazel|Szell|Reiner|Walter|Beecham|Barbirolli|Gardiner|Harnoncourt|Pinnock|Hogwood|Savall|Herreweghe|Suzuki|Koopman|\bHans Graf\b|\bMichael Tilson Thomas\b|汉斯·格拉夫|卡拉扬|阿巴多|伯恩斯坦|索尔蒂|富特文格勒|克伦佩勒|拉特尔|巴伦博伊姆|小泽征尔"
);
re!(PERF_DASHES, r"[\x{2010}\x{2011}\x{2012}\x{2013}\x{2014}\x{2212}]");
re!(COMMA_SPLIT, r"\s*,\s*");
re!(
    MOVEMENT_HEAD,
    r"(?i)^(?:([IVXLCDM]{1,6})\s*[.、]\s*|第\s*([一二三四五六七八九十]{1,3}|\d{1,2})\s*乐章\s*|(?:No\.?|Mov(?:ement)?\.?)\s*(\d{1,2})\s*[.、:：\-–—]?\s*|(\d{1,2})\s*[.、]\s*)(.*)$"
);
re!(
    TEMPO_START,
    r"(?i)^(?:allegro|adagio|andante|andantino|largo|larghetto|presto|prestissimo|moderato|vivace|grave|lento|menuetto|minuet|scherzo|rondo|finale|overture|prelude|prélude|allemande|courante|corrente|sarabande|gigue|giga|gavotte|gavottes|aria|fugue|fuga|chaconne|passacaglia|pastorale|capriccio|maestoso|adagietto|menuet|menuets|minuets|bourree|bourrée|bourée|bouree|praeludium)\b"
);
re!(
    WORK_FORM,
    r"(?i)\b(symphony|concerto|sonata|quartet|quintet|suite|partita|mass|requiem|opera|oratorio|cantata|op\.?\s*\d|bwv|hwv|\brv\b|k\.?\s*\d+)\b|交响|协奏|奏鸣|组曲|弥撒|安魂|歌剧"
);
re!(GENERIC_DISC, r"(?i)^(cd|disc|disk)\s*\d+$|^第?\s*\d+\s*碟$");
re!(
    CATALOGUE_CODE,
    r"(?i)\b(Hob\.?\s*[IVX]+[a-z]?\s*:\s*\d+[a-z]?|Op(?:us|\.)?\s*\d+[a-z]?(?:\s*,?\s*(?:No\.?|Nr\.?)\s*\d+|\s*/\s*\d+)?|BWV\s*\d+[a-z]?|KV?\.?\s*\d+[a-z]?|RV\s*\d+[a-z]?|HWV\s*\d+[a-z]?|WWV\s*\d+[a-z]?|WAB\s*\d+[a-z]?|WoO\s*\d+[a-z]?|TWV\s*\d+(?:\s*:\s*[A-Za-z0-9]+)?|MWV\s*[A-Z]\s*\d+|Sz\.?\s*\d+[a-z]?|Wq\.?\s*\d+[a-z]?|Kk\.?\s*\d+|CD\s*\d+[a-z]?|H\.\s*\d+|S\.\s*\d{2,4}|D\.\s*\d{2,4}|[LM]\.\s*\d+|JB\s*\d+(?:\s*:\s*\d+)?|TrV\s*\d+)\b"
);
re!(NO_BEFORE, r"(?i)\bno\.?\s*(\d+)\b");
re!(LARGE_FORM, r"(?i)symphon|concerto|交响|协奏");
re!(
    ACT,
    r"(?i)(?:[,.;:/\s]+)\s*(?:(?:act|tableau|akt|atto)\s+(?:[ivx]+|\d+)(?:\s*[,.;:/\-–—]?\s*(?:scene|scena|szene)s?\s+(?:[ivx]+|\d+)(?:\s*(?:,|&|and|und|-|–|—)\s*(?:[ivx]+|\d+))*)?|(?:scene|scena|szene)s?\s+(?:[ivx]+|\d+)(?:\s*(?:,|&|and|und|-|–|—)\s*(?:[ivx]+|\d+))*)\b"
);
re!(PIECE_SIDE, r"(?i)^(?:no\.?\s*\d+|nocturne|etude|étude|waltz|mazurka|impromptu|polonaise|ballade|prelude|prélude)\b");
re!(MASS_SECTION, r"(?i)\b(kyrie|gloria|credo|sanctus|benedictus|agnus|osanna|introitus|dona nobis)\b");
re!(VARIATION_LABEL, r"(?i)^(aria\b|variation\b|variatio\b)");
re!(REHEARSAL_MARK, r"(?i)[（(\[][^()（）\[\]]*(?:\brehearsals?\b|排练|排練)[^()（）\[\]]*[）)\]]");
re!(VERSION_MARK, r"(?i)\((?:(?:19|20)\d{2}\s+(?:version|recording)|recorded\s+(?:19|20)\d{2})\)");
re!(DASHED_ROMAN, r"-{2,}\s*([lLiIvVxX]{1,6})\s*[.、]\s*");
re!(ROMAN_SUFFIX, r"^(?P<stem>.+?)\s+(?P<roman>I{1,3}|IV|VI{0,3}|IX|XI{0,3}|X)$");
re!(NUMBERED_SECTION, r"(?i)^(spring|summer|autumn|winter|fall)\s+\d+$");
re!(
    COLLECTION_ALBUM,
    r"(?i)[;&]|\s+(?:&|and|und|et)\s+|\b(?:symphonies|concertos|sonatas|quartets|preludes|nocturnes|etudes|études|retrospective|gala|recital)\b"
);
re!(MASS_ALBUM, r"(?i)mass|missa|requiem|弥撒|安魂");
re!(CATALOGUE_SPAN, r"(?i)\b(?:op|bwv|kv?|rv|hwv|woo|h|s|d)\.?\s*\d+[a-z]?\s*[-–—]\s*\d+");
re!(VARIATION_WORD, r"(?i)variation|variatio");
re!(LEADING_COMPOSER, r"^(.{2,36}?)\s*[:：]\s+(.+)$");
re!(LEADING_CREDIT, r"^(.{2,32}?)\s*[:：]\s+(.+)$");
re!(LOWER_WORDS3, r"[a-z]{3,}");
re!(ALBUM_FORMS, r"(?i)\b(symphony|symphonie|concerto|sonata|quartet|quintet|mass|missa|requiem)\b");
re!(ALPHA5, r"[A-Za-z]{5,}");
re!(LEAD_SEPS, r"^[\s:：\-–—/]+");
re!(IN_WORD, r"(?i)^in\b");
re!(INTERIOR_DANCE, r"\b(allemande|courante|corrente|sarabande|gigue|giga|menuet|minuet|bourr?ee|gavotte)\b");
re!(OPENING_MOVEMENT, r"^(prelude|preludio|praeludium|ouverture|overture|intrada|sinfonia|toccata)\b");
re!(ALBUM_CREDIT, r"^(.{2,40}?)\s*[:：]\s+\S");
re!(ALBUM_WORK_SEPARATOR, r"[&,，;；/|–—]|\s-\s");
re!(NUMBERED_OVERTURE, r"(?i)^overture\s+no\.?\s*\d+$");
re!(CLEAN_ALBUM, r"^(.{2,40}?)\s*[:：]\s+(.+)$");
re!(PARENS, r"\([^)]*\)");
re!(NON_KEY_CHARS, r"[^a-z0-9\x{4e00}-\x{9fff}]+");
re!(WS_DOT, r"[\s.]");
re!(PRELUDE_FORM, r"\b(?:prelude|preludio|praeludium)\b");
re!(FUGUE_FORM, r"\b(?:fugue|fuga)\b");
re!(PRELUDE_START, r"^(?:prelude|preludio|praeludium)\b");
re!(FUGUE_START, r"^(?:fugue|fuga)\b");
re!(VARIATION_NUM, r"\b(?:variation|variatio)\s*(\d+)\b");
re!(VARIATION_OPEN, r"^(?:aria|theme|variatio(?:n)?\s*1)\b");
re!(COMPOSER_REST, r"^[\s:：,.\-–—]");
re!(HIRAGANA, r"[\x{3040}-\x{30ff}]");
re!(HANGUL, r"[\x{ac00}-\x{d7af}]");
re!(CYRILLIC, r"[\x{0400}-\x{04ff}]");
re!(CJK_HAN, r"[\x{4e00}-\x{9fff}]");
re!(NORDIC_CHAR, r"[øæþðåØÆÞÐÅ]");
re!(LATIN_CHAR, r"[A-Za-z]");
re!(YEAR_4, r"(19\d{2}|20\d{2})");

static REGION_GENRE_RULES: LazyLock<Vec<(Regex, &'static str)>> = LazyLock::new(|| {
    vec![
        (rx(r"(?i)华语|国语|粤语|闽南语|台语|民乐|古风|戏曲|中国|台湾|香港|内地|港台|mandopop|cantopop|c-pop|chinese"), "华语/中国"),
        (rx(r"(?i)日本|日系|日语|动漫|二次元|j-?pop|j-?rock|anime|japanese|city\s*pop"), "日本"),
        (rx(r"(?i)韩国|韩语|韩剧|k-?pop|k-?indie|korean"), "韩国"),
        (rx(r"(?i)泰国|泰语|thai(?:land)?"), "泰国"),
        (rx(r"(?i)印度|indian|bollywood"), "印度"),
        (rx(r"(?i)北欧|冰岛|瑞典|挪威|丹麦|芬兰|nordic|iceland|swed|norw|danish|finnish"), "北欧"),
        (rx(r"(?i)英伦|英国|britpop|british"), "英国"),
        (rx(r"(?i)美国|美式|americana"), "美国"),
        (rx(r"(?i)法国|法语|chanson|french"), "法国"),
        (rx(r"(?i)德国|德语|krautrock|german"), "德国"),
        (rx(r"(?i)意大利|italian"), "意大利"),
        (rx(r"(?i)西班牙|拉丁|flamenco|spanish|latin|bossa\s*nova|brazil"), "拉丁/西语"),
        (rx(r"(?i)俄罗斯|俄语|russian"), "俄罗斯"),
    ]
});
static REGION_CREDIT_RULES: LazyLock<Vec<(Regex, &'static str)>> = LazyLock::new(|| {
    vec![
        (rx(r"(?i)冰岛|iceland|sigur\s*r[oó]s|bj[oö]rk|[oó]lafur\s*arnalds|m[uú]m\b"), "北欧"),
        (rx(r"(?i)瑞典|挪威|丹麦|芬兰|r[oö]yksopp|opeth|kent\b|katatonia|wardruna|aurora\b|ef\b|pg\.lost"), "北欧"),
        (rx(r"(?i)日本|tokyo|kyoto|osaka|japan|toe\b|mono\b|envy\b|lite\b|mouse on the keys|world'?s end girlfriend|久石让|坂本龙一|椎名林檎|宇多田光|米津玄师|中岛美雪|玉置浩二|松任谷由实"), "日本"),
        (rx(r"(?i)韩国|seoul|korea|hyukoh|bts\b|blackpink|iu\b"), "韩国"),
        (rx(r"[\x{3040}-\x{30ff}]"), "日本"),
        (rx(r"[\x{ac00}-\x{d7af}]"), "韩国"),
        (rx(r"[\x{0400}-\x{04ff}]"), "俄语/东欧"),
    ]
});

const ROMANS: [&str; 20] = [
    "i", "ii", "iii", "iv", "v", "vi", "vii", "viii", "ix", "x", "xi", "xii", "xiii", "xiv", "xv", "xvi", "xvii", "xviii", "xix", "xx",
];
const CN_DIGITS: &str = "一二三四五六七八九十";

// ------------------------------------------------------------------------------------------
// Performers & composers
// ------------------------------------------------------------------------------------------

fn performer_fold(text: &str) -> String {
    let t = PERF_DASHES.replace_all(text, "-");
    let t = t.replace(['\'', '’', 'ʼ'], "");
    ascii_fold(&t)
}

fn lookup_performer(text: &str) -> Option<String> {
    let folded = performer_fold(text);
    if folded.is_empty() {
        return None;
    }
    PERFORMER_BY_FOLD.get(&folded).cloned()
}

/// Chinese name with the original credit kept after it.
pub fn display_performer(name: &str) -> String {
    let text = name.trim();
    if text.is_empty() || CJK.is_match(text) {
        return text.to_string();
    }
    if let Some(found) = lookup_performer(text) {
        return if found == text { text.to_string() } else { format!("{found} · {text}") };
    }
    if text.contains(',') {
        let parts: Vec<&str> = COMMA_SPLIT.split(text).map(str::trim).filter(|p| !p.is_empty()).collect();
        let shown: Vec<String> = parts.iter().map(|p| display_performer(p)).collect();
        if shown.iter().zip(parts.iter()).any(|(a, b)| a != b) {
            return shown.join("、");
        }
    }
    text.to_string()
}

fn composer_alias_matches(low: &str, key: &str, alias: &str) -> bool {
    if matches!(key, "field" | "bruch" | "tormis") && alias.is_ascii() {
        // Require word boundaries. "Ian Bousfield" and "John Fielding" are unrelated.
        return low.match_indices(alias).any(|(i, _)| {
            !low[..i].chars().next_back().is_some_and(char::is_alphanumeric)
                && !low[i + alias.len()..].chars().next().is_some_and(char::is_alphanumeric)
        });
    }
    low.contains(alias)
}

pub fn match_classical_composer(text: &str) -> Option<Pair> {
    if text.is_empty() {
        return None;
    }
    let low = text.to_lowercase();
    for (key, label, aliases) in TABLES.composers.iter() {
        if aliases.iter().any(|a| composer_alias_matches(&low, key, a)) {
            return Some((key.clone(), label.clone()));
        }
    }
    None
}

pub fn is_classical(t: &MTrack) -> bool {
    if t.classical == 1 {
        return true;
    }
    if t.classical == 0 {
        return false;
    }
    let genre = &t.genre;
    if !genre.is_empty() && CLASSICAL_GENRE.is_match(genre) {
        return true;
    }
    let hay = format!("{} {}", t.title, t.album);
    let people = format!("{} {}", t.artist, t.album_artist);
    if CLASSICAL_CAT.is_match(&hay) {
        return true;
    }
    if !POP_ROCK_FOLK.is_match(genre)
        && (match_classical_composer(&format!("{} {people} {hay}", t.composer)).is_some()
            || verified_album_composer(&t.album).is_some())
    {
        return true;
    }
    if (CLASSICAL_ENSEMBLE.is_match(&people) || CLASSICAL_CHOIR.is_match(&people)) && !POP_ROCK.is_match(genre) {
        return true;
    }
    false
}

// ------------------------------------------------------------------------------------------
// Work / movement parsing
// ------------------------------------------------------------------------------------------

pub type Head = (i64, String);

/// Return (index, body) when the whole title is a movement label. Index 0 is an unnumbered tempo.
pub fn movement_head(title: &str) -> Option<Head> {
    let text = title.trim();
    if text.is_empty() || clen(text) > 96 || CATALOGUE_CODE.is_match(text) {
        return None;
    }
    if let Some(m) = re_match(&MOVEMENT_HEAD, text) {
        let body = grp(&m, 5).trim().to_string();
        if WORK_FORM.is_match(&body) {
            return None;
        }
        if !grp(&m, 1).is_empty() {
            let low = grp(&m, 1).to_lowercase();
            return ROMANS.iter().position(|r| *r == low).map(|i| (i as i64 + 1, body));
        }
        if !grp(&m, 2).is_empty() {
            let token = grp(&m, 2);
            let index = if token.chars().all(|c| c.is_ascii_digit()) {
                token.parse().unwrap_or(0)
            } else {
                CN_DIGITS.chars().position(|c| token == c.to_string()).map(|i| i as i64 + 1).unwrap_or(0)
            };
            return if index != 0 { Some((index, body)) } else { None };
        }
        if !grp(&m, 3).is_empty() {
            if IN_WORD.is_match(&body) || !TEMPO_START.is_match(&body) {
                return None;
            }
            return Some((grp(&m, 3).parse().unwrap_or(0), body));
        }
        if !grp(&m, 4).is_empty() && TEMPO_START.is_match(&body) {
            return Some((grp(&m, 4).parse().unwrap_or(0), body));
        }
        return None;
    }
    if TEMPO_START.is_match(text) && !WORK_FORM.is_match(text) && !NUMBERED_OVERTURE.is_match(text) {
        return Some((0, text.to_string()));
    }
    None
}

fn movement_body(title: &str) -> String {
    match movement_head(title) {
        Some((_, body)) if !body.is_empty() => name_key(&body),
        _ => name_key(title),
    }
}

fn strip_leading_composer(title: &str) -> String {
    let text = title.trim();
    if let Some(m) = re_match(&LEADING_COMPOSER, text) {
        if match_classical_composer(grp(&m, 1)).is_some() && movement_head(grp(&m, 1)).is_none() {
            return grp(&m, 2).trim().to_string();
        }
    }
    text.to_string()
}

/// "Op. 64--l." is "Op. 64: I." when a lower-case L was substituted for I.
fn normalize_dashed_roman(title: &str) -> String {
    DASHED_ROMAN
        .replace_all(title, |c: &regex::Captures| {
            let token = c[1].to_lowercase().replace('l', "i");
            format!(": {}. ", token.to_uppercase())
        })
        .into_owned()
}

/// A leading "Surname:" is the credit, not the work. "Gloria :" is a section and stays.
fn strip_leading_credit(title: &str, names: &str) -> String {
    let text = strip_leading_composer(title);
    if text != title.trim() {
        return strip_leading_credit(&text, names);
    }
    let Some(m) = re_match(&LEADING_CREDIT, &text) else { return text };
    let left = grp(&m, 1).trim();
    let right = grp(&m, 2).trim();
    if CATALOGUE_CODE.is_match(left) || WORK_FORM.is_match(left) || movement_head(left).is_some() {
        return text.clone();
    }
    let folded_left = ascii_fold(left);
    let words: Vec<&str> = LOWER_WORDS3.find_iter(&folded_left).map(|m| m.as_str()).collect();
    let credits = ascii_fold(names);
    if !words.is_empty()
        && words.len() <= 3
        && words.iter().all(|w| rx(&format!(r"\b{}\b", text::escape(w))).is_match(&credits))
    {
        return right.to_string();
    }
    text.clone()
}

const TARTINI_MOZART: &str = r#"Tartini: Violin Sonata "Devil's Trill" - Mozart: Violin Sonata, K. 454"#;
const DEVILS_TRILL: &str = r#"Violin Sonata in G Minor "Devil's Trill""#;

/// Only one piece on a mixed album may carry a catalogue number. Distinguish separate
/// "Composer: Work" credits from an ampersand inside a single title (e.g. Prelude & Fugue).
fn has_distinct_album_credits(album: &str) -> bool {
    if album.matches([':', '：']).nth(1).is_none() {
        return false;
    }
    let mut credits = ALBUM_WORK_SEPARATOR.split(album).filter_map(album_composer_credit);
    let Some((first, _)) = credits.next() else { return false };
    credits.any(|(key, _)| key != first)
}

/// True when the album title names one symphony, mass or catalogued work, not a collection.
fn album_names_one_work(album: &str) -> bool {
    if album.trim().eq_ignore_ascii_case(TARTINI_MOZART) || has_distinct_album_credits(album) { return false; }
    let cleaned = clean_album_title(album);
    if cleaned.is_empty() || CATALOGUE_SPAN.is_match(&cleaned) || COLLECTION_ALBUM.is_match(&cleaned) {
        return false;
    }
    if let Some((_, rest)) = cleaned.split_once(',') {
        if match_classical_composer(rest).is_some() {
            return false;
        }
    }
    let codes = CATALOGUE_CODE.find_iter(&cleaned).count();
    if codes > 1 {
        return false;
    }
    if codes == 1 {
        return true;
    }
    ALBUM_FORMS.find_iter(&cleaned).count() == 1
}

fn without_act(work: &str) -> String {
    let replaced = ACT.replace_all(work, "");
    let cleaned = text::strip_chars(replaced.trim(), " ,:-–—");
    if cleaned.is_empty() {
        work.to_string()
    } else {
        cleaned.to_string()
    }
}

fn shares_album_words(work: &str, album: &str) -> bool {
    let ww: HashSet<String> = ALPHA5.find_iter(work).map(|m| m.as_str().to_lowercase()).collect();
    let aw: HashSet<String> = ALPHA5.find_iter(album).map(|m| m.as_str().to_lowercase()).collect();
    if ww.intersection(&aw).next().is_some() {
        return true;
    }
    let stems: HashSet<String> = aw.iter().filter(|w| w.ends_with('s')).map(|w| w[..w.len() - 1].to_string()).collect();
    ww.intersection(&stems).next().is_some()
}

/// A section, variation or mass movement joins the one work named by the album.
fn belongs_with_album_work(work: &str, album: &str) -> bool {
    if shares_album_words(work, album) {
        return true;
    }
    if VARIATION_LABEL.is_match(work) {
        return true;
    }
    MASS_ALBUM.is_match(album) && MASS_SECTION.is_match(work)
}

/// A catalogue range is a collection, so it must not identify one work. Returns the code text
/// and its code-point span (positions refer to the span-stripped text, as in Python).
fn catalogue_in(text: &str) -> Option<(String, usize, usize)> {
    let stripped = CATALOGUE_SPAN.replace_all(text, " ");
    let c = CATALOGUE_CODE.captures(&stripped)?;
    let m0 = c.get(0)?;
    let start = stripped[..m0.start()].chars().count();
    let end = stripped[..m0.end()].chars().count();
    Some((c[1].to_string(), start, end))
}

/// A section title such as 'Requiem (Introitus)' joins the single work named by the album.
fn adopt_album_catalogue(work: &str, movement: &str, album: &str) -> (String, String) {
    // This release also writes Mozart's K. 454 into the unrelated Tartini work tag.
    if album.trim().eq_ignore_ascii_case(TARTINI_MOZART) {
        let clean = work.strip_suffix(", K. 454").unwrap_or(work);
        if clean.eq_ignore_ascii_case(DEVILS_TRILL) {
            return (format!("{DEVILS_TRILL}, B. g5"), movement.to_string());
        }
        return (without_act(work), movement.to_string());
    }
    if catalogue_in(work).is_some() || CATALOGUE_SPAN.is_match(album) {
        return (without_act(work), movement.to_string());
    }
    let codes: Vec<regex::Captures> = CATALOGUE_CODE.captures_iter(album).collect();
    if codes.len() != 1 || !belongs_with_album_work(work, album) || has_distinct_album_credits(album) {
        return (without_act(work), movement.to_string());
    }
    let mut cleaned = clean_album_title(album);
    if !CATALOGUE_CODE.is_match(&cleaned) {
        cleaned = format!("{}, {}", work, &codes[0][1]);
    }
    let section = if !movement.is_empty() && movement != cleaned { movement.to_string() } else { work.to_string() };
    (without_act(&cleaned), section)
}

/// Split `text` at the first `:` / `：` that does NOT fall inside a catalogue number
/// (e.g. `Hob. XVI:52`, `JB 1:105`, `TWV 51:D7`).
fn split_work_colon(text: &str) -> Option<(String, String)> {
    let spans: Vec<(usize, usize)> = CATALOGUE_CODE.find_iter(text).map(|m| (m.start(), m.end())).collect();
    for (idx, ch) in text.char_indices() {
        if ch != ':' && ch != '：' {
            continue;
        }
        if spans.iter().any(|&(s, e)| idx >= s && idx < e) {
            continue;
        }
        let left = text[..idx].trim();
        let right = text[idx + ch.len_utf8()..].trim();
        if !left.is_empty() && !right.is_empty() {
            return Some((left.to_string(), right.to_string()));
        }
    }
    None
}

pub fn parse_work_movement(title: &str, album: &str, work_tag: &str, part_tag: &str, names: &str) -> (String, String) {
    let tagged = work_tag.trim();
    if !tagged.is_empty() && movement_head(tagged).is_none() {
        let mut movement = part_tag.trim().to_string();
        if movement.is_empty() {
            let stripped = title;
            if stripped.to_lowercase().starts_with(&tagged.to_lowercase()) && clen(stripped) > clen(tagged) {
                movement = LEAD_SEPS.replace(cslice_from(stripped, clen(tagged)), "").trim().to_string();
            } else if !stripped.is_empty() && stripped.to_lowercase() != tagged.to_lowercase() {
                movement = stripped.to_string();
            }
        }
        let mv = if movement.is_empty() { title.to_string() } else { movement };
        return adopt_album_catalogue(tagged, &mv, album);
    }
    let raw = normalize_dashed_roman(title.trim());
    let t = strip_leading_credit(&raw, names);
    // "II. Adagio - Presto" is one movement. The dash is inside the tempo, not a work separator.
    if movement_head(&t).is_some() {
        return (t.clone(), t);
    }
    if let Some((left, right)) = split_work_colon(&t) {
        if clen(&left) >= 3 {
            // "Nocturnes, Op. 27: No. 1" is one piece. "Book 1: Prelude … BWV 846" is that prelude.
            if PIECE_SIDE.is_match(&right) && !CATALOGUE_CODE.is_match(&right) {
                let head = movement_head(&right);
                let piece = match &head {
                    None => true,
                    Some((_, body)) => !body.is_empty() && IN_WORD.is_match(body),
                };
                if piece {
                    return adopt_album_catalogue(&t, &t, album);
                }
            }
            if CATALOGUE_CODE.is_match(&right) && !CATALOGUE_CODE.is_match(&left) {
                return parse_work_movement(&right, album, "", "", names);
            }
            // "Gloria : Quoniam…" is a section of the mass named by the album.
            return adopt_album_catalogue(&left, &right, album);
        }
    }
    if let Some(m) = re_match(&WORK_ROMAN, &t) {
        if clen(grp(&m, 1).trim()) >= 3 {
            return (grp(&m, 1).trim().to_string(), grp(&m, 2).trim().to_string());
        }
    }
    let work = if !t.is_empty() {
        t.clone()
    } else if !album.is_empty() {
        album.to_string()
    } else {
        "未知作品".to_string()
    };
    adopt_album_catalogue(&work, &t, album)
}

/// A new dance cycle starts when an opening movement returns after later dances.
fn opens_new_cycle(body: &str, current: &[&Prep]) -> bool {
    if current.is_empty() {
        return false;
    }
    let folded = ascii_fold(body);
    if ["fugue", "fuga", "赋格"].iter().any(|w| folded.contains(w)) {
        return false;
    }
    if !OPENING_MOVEMENT.is_match(&folded) {
        return false;
    }
    current
        .iter()
        .any(|item| INTERIOR_DANCE.is_match(&ascii_fold(item.head.as_ref().map(|h| h.1.as_str()).unwrap_or(""))))
}

/// 'Brahms : The Four Symphonies' names Brahms. A name merely inside the title does not.
fn album_composer_credit(album: &str) -> Option<Pair> {
    let m = re_match(&ALBUM_CREDIT, album.trim())?;
    let named = composers_named(grp(&m, 1));
    if named.len() == 1 {
        Some(named[0].clone())
    } else {
        None
    }
}

pub fn clean_album_title(album: &str) -> String {
    let mut text = album.trim().to_string();
    if let Some(m) = re_match(&CLEAN_ALBUM, &text) {
        if match_classical_composer(grp(&m, 1)).is_some() {
            text = grp(&m, 2).trim().to_string();
        }
    }
    let folded = ascii_fold(&text);
    for (_, _, tokens) in COMPOSER_FOLDED.iter() {
        if tokens.contains(&folded) {
            return String::new();
        }
    }
    text
}

fn season_name(titles: &[&str]) -> Option<&'static str> {
    if titles.len() < 3 {
        return None;
    }
    let (first, second, third) = (movement_body(titles[0]), movement_body(titles[1]), movement_body(titles[2]));
    if first == "allegro" && second.starts_with("largo") && third.contains("pastorale") {
        return Some("春 · La Primavera, RV 269");
    }
    if first.contains("non molto") && second.starts_with("adagio") && third.contains("presto") {
        return Some("夏 · L'estate, RV 315");
    }
    if first == "allegro" && second.contains("adagio molto") && third == "allegro" {
        return Some("秋 · L'autunno, RV 293");
    }
    if first.contains("non molto") && second.starts_with("largo") && third == "allegro" {
        return Some("冬 · L'inverno, RV 297");
    }
    None
}

fn capriccio_name(titles: &[&str]) -> Option<&'static str> {
    titles.iter().any(|t| movement_body(t).contains("capriccio")).then_some("随想协奏曲")
}

pub fn work_key(composer_key: &str, title: &str, album: &str, ordinal: usize, disambiguate: bool) -> String {
    let comp = if composer_key.is_empty() { "unknown" } else { composer_key };
    let probe = if comp == "unknown" { "work" } else { comp };
    let clean = title.trim();
    let mut key = match catalogue_in(clean) {
        Some((code_txt, start, end)) if probe != "unknown" => {
            let mut code = WS_DOT.replace_all(&code_txt.to_lowercase(), "").replace(',', "#");
            let digit_at = |s: &str, i: usize| s.chars().nth(i).map(|c| c.is_ascii_digit()).unwrap_or(false);
            if code.starts_with("kv") && clen(&code) > 2 && digit_at(&code, 2) {
                code = format!("k{}", &code[2..]);
            }
            if code.starts_with("opus") && clen(&code) > 4 && digit_at(&code, 4) {
                code = format!("op{}", &code[4..]);
            }
            let mut sub = String::new();
            if !code.contains("no") && !LARGE_FORM.is_match(clean) {
                let before = text::cslice_to(clean, start);
                let after = cslice_from(clean, end);
                let number = NO_BEFORE.captures(before).or_else(|| NO_BEFORE.captures(after));
                if let Some(n) = number {
                    sub = format!("#no{}", &n[1]);
                }
            }
            format!("{probe}::cat:{code}{sub}")
        }
        _ => {
            let norm = ascii_fold(&name_key(&PARENS.replace_all(clean, " ")));
            let norm = NON_KEY_CHARS.replace_all(&norm, " ");
            let mut norm = SPACES.replace_all(&norm, " ").trim().to_string();
            if norm.is_empty() {
                norm = crate::util::sha1_hex(clean.as_bytes())[..10].to_string();
            }
            format!("{probe}::title:{norm}")
        }
    };
    if disambiguate {
        key = format!("{key}\0{}#{ordinal}", name_key(album));
    }
    if comp == "unknown" {
        if let Some(sep) = key.find("::") {
            key = format!("unknown{}", &key[sep..]);
        }
    }
    key
}

// ------------------------------------------------------------------------------------------
// Identity resolution
// ------------------------------------------------------------------------------------------

#[derive(Debug, Clone)]
pub struct Prep {
    pub index: usize,
    pub work: String,
    pub movement: String,
    pub head: Option<Head>,
    pub only: bool,
}

#[derive(Debug, Clone)]
pub struct Resolved {
    pub work: String,
    pub movement: String,
    pub key: String,
    pub composer: Option<Pair>,
    pub performers: Option<Vec<(String, String)>>,
}

pub type Hints = HashMap<i64, Pair>;

fn disc_or_1(t: &MTrack) -> i64 {
    if t.disc_number != 0 {
        t.disc_number
    } else {
        1
    }
}

fn track_or_big(t: &MTrack) -> i64 {
    if t.track_number != 0 {
        t.track_number
    } else {
        1_000_000_000
    }
}

fn album_artist_key(t: &MTrack) -> String {
    format!("{}\0{}", name_key(&t.album), name_key(&t.album_artist))
}

/// The recital 'Firedove' also contains a piece called Firedove. The prelude pair is not that piece.
fn album_title_is_also_a_piece(tracks: &[&MTrack], prepared: &[Prep], sample: &MTrack) -> bool {
    let album = name_key(&clean_album_title(&sample.album));
    if album.is_empty() {
        return false;
    }
    let sa = name_key(&sample.album);
    let saa = name_key(&sample.album_artist);
    prepared.iter().any(|item| {
        let t = tracks[item.index];
        name_key(&t.album) == sa && name_key(&t.album_artist) == saa && name_key(&t.title) == album
    })
}

/// A track exported without a composer tag keeps the composer of the same work beside it.
fn fill_missing_composer(tracks: &[&MTrack], prepared: &[Prep], hints: &mut Hints) {
    let mut order: Vec<(String, String)> = Vec::new();
    let mut groups: HashMap<(String, String), Vec<usize>> = HashMap::new();
    for (pi, item) in prepared.iter().enumerate() {
        let k = (name_key(&tracks[item.index].album), name_key(&item.work));
        if !groups.contains_key(&k) {
            order.push(k.clone());
        }
        groups.entry(k).or_default().push(pi);
    }
    for k in order {
        let items = &groups[&k];
        let known: Vec<String> = items
            .iter()
            .filter_map(|pi| composers_named(&tracks[prepared[*pi].index].composer).first().map(|p| p.0.clone()))
            .collect();
        let uniq: HashSet<&String> = known.iter().collect();
        if uniq.len() != 1 {
            continue;
        }
        let hint_key = &known[0];
        let Some(hint) = TABLES.composers.iter().find(|c| &c.0 == hint_key) else { continue };
        for pi in items {
            let t = tracks[prepared[*pi].index];
            if composers_named(&t.composer).is_empty() {
                hints.insert(t.id, (hint.0.clone(), hint.1.clone()));
            }
        }
    }
}

/// Cues on an album that names exactly one work belong to that work.
fn claim_single_work_albums(tracks: &[&MTrack], prepared: &mut [Prep]) {
    for item in prepared.iter_mut() {
        let t = tracks[item.index];
        if !album_names_one_work(&t.album) || catalogue_in(&item.work).is_some() {
            continue;
        }
        let cleaned = clean_album_title(&t.album);
        if cleaned.is_empty() {
            continue;
        }
        item.work = without_act(&cleaned);
        if !t.title.is_empty() {
            item.movement = t.title.clone();
        }
        item.only = false;
        item.head = None;
    }
}

/// "Street Song I/II/III", and "Spring 1 … Winter 3", are one work's sections.
fn join_shared_sections(tracks: &[&MTrack], prepared: &mut [Prep]) {
    let mut roman_order = Vec::new();
    let mut roman_groups: HashMap<(String, String, String), Vec<usize>> = HashMap::new();
    let mut numbered_order = Vec::new();
    let mut numbered: HashMap<(String, String), Vec<usize>> = HashMap::new();
    for (pi, item) in prepared.iter().enumerate() {
        let t = tracks[item.index];
        let album = name_key(&t.album);
        let artist = name_key(&t.album_artist);
        let work = item.work.trim();
        if let Some(m) = ROMAN_SUFFIX.captures(work) {
            if catalogue_in(work).is_none() && movement_head(work).is_none() {
                let k = (album.clone(), artist.clone(), name_key(grp_name(&m, "stem")));
                if !roman_groups.contains_key(&k) {
                    roman_order.push(k.clone());
                }
                roman_groups.entry(k).or_default().push(pi);
            }
        }
        if NUMBERED_SECTION.is_match(work) {
            let k = (album, artist);
            if !numbered.contains_key(&k) {
                numbered_order.push(k.clone());
            }
            numbered.entry(k).or_default().push(pi);
        }
    }
    for k in roman_order {
        let mut items = roman_groups[&k].clone();
        if items.len() < 2 {
            continue;
        }
        items.sort_by_key(|pi| {
            let t = tracks[prepared[*pi].index];
            (disc_or_1(t), track_or_big(t))
        });
        let discs: HashSet<i64> = items.iter().map(|pi| disc_or_1(tracks[prepared[*pi].index])).collect();
        let numbers: Vec<i64> = items.iter().map(|pi| tracks[prepared[*pi].index].track_number).collect();
        let contiguous = discs.len() == 1 && numbers.iter().enumerate().all(|(i, n)| *n == numbers[0] + i as i64);
        if !contiguous {
            continue;
        }
        let first_work = prepared[items[0]].work.trim().to_string();
        let stem = ROMAN_SUFFIX.captures(&first_work).map(|m| grp_name(&m, "stem").trim().to_string()).unwrap_or_default();
        for pi in items {
            let title = tracks[prepared[pi].index].title.clone();
            let item = &mut prepared[pi];
            item.work = stem.clone();
            if !title.is_empty() {
                item.movement = title;
            }
            item.only = false;
            item.head = None;
        }
    }
    for k in numbered_order {
        let items = numbered[&k].clone();
        if items.len() < 4 {
            continue;
        }
        let cleaned = clean_album_title(&tracks[prepared[items[0]].index].album);
        if cleaned.is_empty() {
            continue;
        }
        for pi in items {
            let title = tracks[prepared[pi].index].title.clone();
            let item = &mut prepared[pi];
            item.work = cleaned.clone();
            if !title.is_empty() {
                item.movement = title;
            }
            item.only = false;
            item.head = None;
        }
    }
}

fn form_flags(text: &str) -> (bool, bool) {
    let folded = ascii_fold(text);
    (PRELUDE_FORM.is_match(&folded), FUGUE_FORM.is_match(&folded) || text.contains("赋格"))
}

fn is_prelude_fugue_pair(body: &str, other: &str) -> bool {
    let (lp, lf) = form_flags(body);
    let (rp, rf) = form_flags(other);
    (lp && !lf && rf) || (lf && !lp && rp)
}

/// A bare Prelude inherits the BWV of the Fugue beside it, and the reverse.
fn inherit_catalogue_partner(tracks: &[&MTrack], prepared: &mut [Prep]) {
    let mut order = Vec::new();
    let mut by_album: HashMap<String, Vec<usize>> = HashMap::new();
    for (pi, item) in prepared.iter().enumerate() {
        let k = album_artist_key(tracks[item.index]);
        if !by_album.contains_key(&k) {
            order.push(k.clone());
        }
        by_album.entry(k).or_default().push(pi);
    }
    for k in order {
        let mut items = by_album[&k].clone();
        items.sort_by_key(|pi| {
            let it = &prepared[*pi];
            let t = tracks[it.index];
            (disc_or_1(t), track_or_big(t), it.index)
        });
        for idx in 0..items.len() {
            let pi = items[idx];
            {
                let item = &prepared[pi];
                if !item.only || !matches!(item.head, Some((0, _))) {
                    continue;
                }
            }
            let mut neighbors = Vec::new();
            if idx + 1 < items.len() {
                neighbors.push(items[idx + 1]);
            }
            if idx > 0 {
                neighbors.push(items[idx - 1]);
            }
            for ni in neighbors {
                let (n_only, n_work) = (prepared[ni].only, prepared[ni].work.clone());
                if n_only || catalogue_in(&n_work).is_none() {
                    continue;
                }
                let body_raw = prepared[pi].head.as_ref().map(|h| h.1.clone()).unwrap_or_default();
                if !is_prelude_fugue_pair(&body_raw, &n_work) {
                    continue;
                }
                let mut work = n_work.clone();
                let body = ascii_fold(&body_raw);
                if PRELUDE_START.is_match(&body) && FUGUE_START.is_match(&ascii_fold(&work)) {
                    work = format!("Prelude and {work}");
                    prepared[ni].work = work.clone();
                }
                let title = tracks[prepared[pi].index].title.clone();
                let item = &mut prepared[pi];
                item.work = work;
                if !title.is_empty() {
                    item.movement = title;
                }
                item.only = false;
                item.head = None;
                break;
            }
        }
    }
}

/// Give every track a work title. Movement-only titles are regrouped by album order.
pub fn resolve_classical_identities(tracks: &[&MTrack], hints: &mut Hints) -> HashMap<i64, Resolved> {
    let mut prepared: Vec<Prep> = Vec::with_capacity(tracks.len());
    for (index, t) in tracks.iter().enumerate() {
        let title = t.title.trim().to_string();
        let mut work_tag = t.work.trim().to_string();
        if movement_head(&work_tag).is_some() && clen(&work_tag) < 48 {
            work_tag.clear();
        }
        let names = format!("{} {} {}", t.composer, t.artist, t.album_artist);
        let (work, movement) = parse_work_movement(&title, &t.album, &work_tag, &t.part, &names);
        let head = if work_tag.is_empty() && work == title { movement_head(&title) } else { None };
        prepared.push(Prep {
            index,
            only: head.is_some(),
            head,
            movement: if movement.is_empty() { title.clone() } else { movement },
            work,
        });
    }
    inherit_catalogue_partner(tracks, &mut prepared);
    claim_single_work_albums(tracks, &mut prepared);
    join_shared_sections(tracks, &mut prepared);
    fill_missing_composer(tracks, &prepared, hints);

    let mut disc_order = Vec::new();
    let mut by_disc: HashMap<String, Vec<usize>> = HashMap::new();
    for (pi, item) in prepared.iter().enumerate() {
        if !item.only {
            continue;
        }
        let k = album_artist_key(tracks[item.index]);
        if !by_disc.contains_key(&k) {
            disc_order.push(k.clone());
        }
        by_disc.entry(k).or_default().push(pi);
    }
    let mut album_order = Vec::new();
    let mut by_album: HashMap<String, Vec<Vec<usize>>> = HashMap::new();
    for k in disc_order {
        let mut items = by_disc[&k].clone();
        items.sort_by_key(|pi| {
            let it = &prepared[*pi];
            let t = tracks[it.index];
            (disc_or_1(t), track_or_big(t), it.index)
        });
        let mut clusters: Vec<Vec<usize>> = Vec::new();
        let mut current: Vec<usize> = Vec::new();
        let mut last = 0;
        for pi in items {
            let (index, body) = prepared[pi].head.clone().unwrap_or((0, String::new()));
            let numbered_restart = index > 0 && last > 0 && index <= last;
            let cur_refs: Vec<&Prep> = current.iter().map(|c| &prepared[*c]).collect();
            if !current.is_empty() && (numbered_restart || opens_new_cycle(&body, &cur_refs)) {
                clusters.push(std::mem::take(&mut current));
                last = 0;
            }
            current.push(pi);
            if index > 0 {
                last = index;
            }
        }
        if !current.is_empty() {
            clusters.push(current);
        }
        if clusters.is_empty() {
            continue;
        }
        let ak = album_artist_key(tracks[prepared[clusters[0][0]].index]);
        if !by_album.contains_key(&ak) {
            album_order.push(ak.clone());
        }
        by_album.entry(ak).or_default().extend(clusters);
    }

    let mut resolved: HashMap<i64, Resolved> = HashMap::new();
    for item in prepared.iter() {
        if item.only {
            continue;
        }
        let t = tracks[item.index];
        let (ck, _) = extract_composer(t, hints);
        resolved.insert(
            t.id,
            Resolved {
                work: item.work.clone(),
                movement: item.movement.clone(),
                key: work_key(&ck, &item.work, "", 0, false),
                composer: None,
                performers: None,
            },
        );
    }

    for ak in album_order {
        let mut clusters = by_album.remove(&ak).unwrap_or_default();
        clusters.sort_by_key(|c| {
            let it = &prepared[c[0]];
            let t = tracks[it.index];
            (disc_or_1(t), track_or_big(t), it.index)
        });
        let total = clusters.len();
        for (i, cluster) in clusters.iter().enumerate() {
            let ordinal = i + 1;
            let titles: Vec<&str> = cluster.iter().map(|pi| tracks[prepared[*pi].index].title.as_str()).collect();
            let first = tracks[prepared[cluster[0]].index];
            let subtitle = first.disc_subtitle.trim();
            let generic_sub =
                subtitle.is_empty() || GENERIC_DISC.is_match(subtitle) || subtitle.to_lowercase() == first.album.trim().to_lowercase();
            let season = season_name(&titles);
            let album = clean_album_title(&first.album);
            let mut disambiguate = false;
            let title: String = if let Some(s) = season {
                s.to_string()
            } else if !generic_sub {
                subtitle.to_string()
            } else if total == 1
                && !album.is_empty()
                && !COLLECTION_ALBUM.is_match(&album)
                && !album_title_is_also_a_piece(tracks, &prepared, first)
            {
                album.clone()
            } else if let Some(c) = capriccio_name(&titles) {
                disambiguate = true;
                c.to_string()
            } else if !album.is_empty() {
                disambiguate = true;
                format!("{album} · 第{ordinal}部")
            } else {
                disambiguate = true;
                format!("第{ordinal}部")
            };
            let composer: Option<Pair> = season.map(|_| ("vivaldi".to_string(), "维瓦尔第 · Antonio Vivaldi".to_string()));
            let comp_key = match &composer {
                Some(c) => c.0.clone(),
                None => extract_composer(first, hints).0,
            };
            let key = work_key(&comp_key, &title, &first.album, ordinal, disambiguate);
            for pi in cluster {
                let it = &prepared[*pi];
                let t = tracks[it.index];
                resolved.insert(
                    t.id,
                    Resolved {
                        work: title.clone(),
                        movement: if t.title.is_empty() { it.movement.clone() } else { t.title.clone() },
                        key: key.clone(),
                        composer: composer.clone(),
                        performers: None,
                    },
                );
            }
        }
    }
    apply_confirmed_releases(tracks, &mut resolved);
    resolved
}

fn composer_pair(key: &str) -> Pair {
    for (k, l, _) in TABLES.composers.iter() {
        if k == key {
            return (k.clone(), l.clone());
        }
    }
    (key.to_string(), key.to_string())
}

fn apply_confirmed_releases(tracks: &[&MTrack], resolved: &mut HashMap<i64, Resolved>) {
    let mut table: HashMap<String, Vec<&(String, i64, i64, i64, String, String)>> = HashMap::new();
    for r in TABLES.confirmed_releases.iter() {
        table.entry(name_key(&r.0)).or_default().push(r);
    }
    for t in tracks {
        let Some(ranges) = table.get(&name_key(&t.album)) else { continue };
        let disc = if t.disc_number != 0 { t.disc_number } else { 1 };
        let number = t.track_number;
        for (_, spec_disc, start, end, composer, work) in ranges.iter().map(|r| (&r.0, r.1, r.2, r.3, &r.4, &r.5)) {
            if disc == spec_disc && start <= number && number <= end {
                let (ck, cl) = composer_pair(composer);
                let album_nk = name_key(&t.album);
                let mut cast: Vec<(String, String)> = Vec::new();
                for (album, people) in TABLES.release_cast.iter() {
                    if name_key(album) == album_nk {
                        cast.extend(people.iter().cloned());
                    }
                }
                for (album, titled, people) in TABLES.work_cast.iter() {
                    if titled == work && name_key(album) == album_nk {
                        cast.extend(people.iter().cloned());
                    }
                }
                resolved.insert(
                    t.id,
                    Resolved {
                        work: work.clone(),
                        movement: t.title.clone(),
                        key: work_key(&ck, work, "", 0, false),
                        composer: Some((ck, cl)),
                        performers: Some(cast),
                    },
                );
                break;
            }
        }
    }
}

pub type Credit = (String, String, String);

/// Release credits lead. A name already on the release is not repeated from the file.
pub fn merge_performers(tagged: Vec<Credit>, confirmed: Option<&Vec<(String, String)>>) -> Vec<Credit> {
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    for (name, role) in confirmed.into_iter().flatten() {
        let key = name_key(name);
        if key.is_empty() || seen.contains(&key) {
            continue;
        }
        seen.insert(key.clone());
        out.push((key, name.clone(), role.clone()));
    }
    for item in tagged {
        if seen.contains(&item.0) {
            continue;
        }
        seen.insert(item.0.clone());
        out.push(item);
    }
    out
}

pub fn performer_line(credits: &[Credit]) -> String {
    let names: Vec<String> = credits.iter().map(|(_, n, _)| display_performer(n)).collect();
    if names.len() > 8 {
        return format!("{} 等", names[..8].join(" · "));
    }
    names.join(" · ")
}

fn version_label(title: &str) -> String {
    match VERSION_MARK.find(title) {
        Some(m) => SPACES.replace_all(&m.as_str().to_lowercase(), " ").into_owned(),
        None => String::new(),
    }
}

/// A variation set that starts again inside one album is another performance.
fn variation_cycles(group: &[&MTrack]) -> Vec<usize> {
    let album = &group[0].album;
    let sample = group.iter().take(12).map(|t| t.title.as_str()).collect::<Vec<_>>().join(" ");
    if !VARIATION_WORD.is_match(album) && !VARIATION_WORD.is_match(&sample) {
        return vec![1; group.len()];
    }
    let mut cycles = Vec::with_capacity(group.len());
    let mut cycle = 1;
    let mut seen_interior = false;
    for t in group {
        let title = ascii_fold(&t.title);
        let number = VARIATION_NUM.captures(&title).and_then(|c| c[1].parse::<i64>().ok());
        let interior = title.contains("da capo") || number.map(|n| n > 1).unwrap_or(false);
        let opening = !title.contains("da capo") && VARIATION_OPEN.is_match(&title);
        if opening && seen_interior {
            cycle += 1;
            seen_interior = false;
        }
        cycles.push(cycle);
        if interior {
            seen_interior = true;
        }
    }
    cycles
}

/// A second complete performance in one album stays separate from the first.
pub fn performance_tokens(tracks: &[&MTrack]) -> HashMap<i64, String> {
    let mut order = Vec::new();
    let mut groups: HashMap<String, Vec<&MTrack>> = HashMap::new();
    for t in tracks {
        let k = name_key(&t.album);
        if !groups.contains_key(&k) {
            order.push(k.clone());
        }
        groups.entry(k).or_default().push(t);
    }
    let mut tokens = HashMap::new();
    for k in order {
        let mut group = groups.remove(&k).unwrap_or_default();
        group.sort_by_key(|t| (disc_or_1(t), track_or_big(t), t.id));
        let cycles = variation_cycles(&group);
        let mut labels: Vec<String> = group.iter().map(|t| version_label(&t.title)).collect();
        let mut positions: HashMap<(i64, i64), Vec<usize>> = HashMap::new();
        for (i, t) in group.iter().enumerate() {
            positions.entry((disc_or_1(t), t.track_number)).or_default().push(i);
        }
        for idxs in positions.values() {
            if idxs.len() < 2 {
                continue;
            }
            if idxs.iter().any(|i| !labels[*i].is_empty()) && idxs.iter().any(|i| labels[*i].is_empty()) {
                for i in idxs {
                    if labels[*i].is_empty() {
                        labels[*i] = "plain".into();
                    }
                }
            }
        }
        let uniq: BTreeSet<usize> = cycles.iter().cloned().collect();
        for cycle in uniq {
            let idxs: Vec<usize> = cycles.iter().enumerate().filter(|(_, c)| **c == cycle).map(|(i, _)| i).collect();
            let same_disc = |a: usize, b: usize| disc_or_1(group[a]) == disc_or_1(group[b]);
            if idxs.len() >= 2 {
                for pos in (0..idxs.len() - 1).rev() {
                    let (cur, nxt) = (idxs[pos], idxs[pos + 1]);
                    if same_disc(cur, nxt) && labels[cur].is_empty() && !labels[nxt].is_empty() {
                        labels[cur] = labels[nxt].clone();
                    }
                }
            }
            for pos in 1..idxs.len() {
                let (cur, prev) = (idxs[pos], idxs[pos - 1]);
                if same_disc(cur, prev) && labels[cur].is_empty() && !labels[prev].is_empty() {
                    labels[cur] = labels[prev].clone();
                }
            }
        }
        let repeated = cycles.iter().max().map(|m| *m > 1).unwrap_or(false);
        for ((t, label), cycle) in group.iter().zip(labels.iter()).zip(cycles.iter()) {
            let mut token = label.clone();
            if repeated {
                token = if !label.is_empty() { format!("{label}\0cycle{cycle}") } else { format!("cycle{cycle}") };
            }
            // Bonus rehearsals belong to the release, but not the concert performance.
            // Apply after the same-disc edition propagation to avoid tagging the entire disc.
            if REHEARSAL_MARK.is_match(&t.title) {
                token.push_str("\0rehearsal");
            }
            if !token.is_empty() {
                tokens.insert(t.id, token);
            }
        }
    }
    tokens
}

/// A composer credit leads the title. A surname inside the sentence does not.
fn composer_credit_in_text(text: &str) -> Option<Pair> {
    let raw = text.trim();
    if raw.is_empty() {
        return None;
    }
    let folded = ascii_fold(raw);
    let mut best: Option<(usize, &String, &String)> = None;
    for (key, label, tokens) in COMPOSER_FOLDED.iter() {
        for token in tokens {
            let tl = clen(token);
            if token.is_empty() || best.map(|b| tl <= b.0).unwrap_or(false) {
                continue;
            }
            if folded == *token {
                best = Some((tl, key, label));
                continue;
            }
            if !folded.starts_with(token.as_str()) {
                continue;
            }
            let rest = &folded[token.len()..];
            let first = rest.chars().next();
            if rest.is_empty() || first.map(|c| c.is_alphabetic()).unwrap_or(false) || !COMPOSER_REST.is_match(rest) {
                continue;
            }
            best = Some((tl, key, label));
        }
    }
    best.map(|b| (b.1.clone(), b.2.clone()))
}

pub fn composers_named(text: &str) -> Vec<Pair> {
    let mut found: Vec<Pair> = Vec::new();
    let low = text.to_lowercase();
    if low.is_empty() {
        return found;
    }
    for (key, label, aliases) in TABLES.composers.iter() {
        if aliases.iter().any(|a| composer_alias_matches(&low, key, a)) && !found.iter().any(|f| &f.0 == key) {
            found.push((key.clone(), label.clone()));
        }
    }
    found
}

// Tilson Thomas also conducts many other composers. Never infer him as the composer
// just because his name appears among the artists or somewhere in an album title.
fn tilson_thomas() -> Pair {
    ("tilson_thomas".into(), "迈克尔·蒂尔森·托马斯 · Michael Tilson Thomas".into())
}

fn verified_album_composer(album: &str) -> Option<Pair> {
    match ascii_fold(album.trim()).as_str() {
        "grace: the music of michael tilson thomas" => Some(tilson_thomas()),
        "rubinstein collection, vol. 49: chopin: nocturnes" => Some(composer_pair("chopin")),
        "dvorak in prague: a celebration" | "dvorak in prague: a celebration (remastered)" => Some(composer_pair("dvorak")),
        _ => None,
    }
}

/// On these mixed releases only the catalogue number distinguishes the composer.
/// Skip conflicts between the track title and work tag rather than guessing from order.
fn mixed_release_composer(t: &MTrack) -> Option<Pair> {
    let keys: &[(&str, &str)] = match t.album.trim().to_lowercase().as_str() {
        "liszt: sonata in b minor, schumann: kreisleriana, arabesque" => {
            &[("s178", "liszt"), ("op16", "schumann"), ("op18", "schumann")]
        }
        "rachmaninoff & prokofiev: cello sonatas" => &[("op19", "rachmaninoff"), ("op119", "prokofiev")],
        _ => return None,
    };
    let mut matched = None;
    for text in [&t.work, &t.title] {
        if CATALOGUE_SPAN.is_match(text) { return None; }
        for hit in CATALOGUE_CODE.captures_iter(text) {
            let normalized = WS_DOT.replace_all(&hit[1], "").to_lowercase().replacen("opus", "op", 1);
            let code = normalized.split("no").next()?.trim_end_matches(',');
            let candidate = keys.iter().find(|(n, _)| *n == code)?;
            if matched.is_some_and(|prev| prev != candidate) { return None; }
            matched = Some(candidate);
        }
    }
    matched.map(|(_, key)| composer_pair(key))
}

/// The composer written on the track beats a different name merely mentioned by the album.
pub fn extract_composer(t: &MTrack, hints: &Hints) -> Pair {
    let tagged = t.composer.trim();
    let titled = composer_credit_in_text(&t.title).or_else(|| composer_credit_in_text(&t.work));
    if !tagged.is_empty() && !matches!(tagged.to_lowercase().as_str(), "unknown" | "unknown composer" | "未知作曲家") {
        if tagged.eq_ignore_ascii_case("Michael Tilson Thomas") || tagged == "迈克尔·蒂尔森·托马斯" {
            return tilson_thomas();
        }
        let named = composers_named(tagged);
        if named.len() > 1 {
            if let Some(tt) = titled.filter(|tt| named.iter().any(|n| n.0 == tt.0)) {
                return tt;
            }
            let joined = named.iter().map(|(_, l)| l.split(" · ").next().unwrap_or("").to_string()).collect::<Vec<_>>().join("、");
            return (named[0].0.clone(), joined);
        }
        if let Some(first) = named.first() {
            return first.clone();
        }
        let head = split_artists(tagged);
        let name = head.first().cloned().unwrap_or_else(|| tagged.to_string());
        let k = name_key(&name);
        return (if k.is_empty() { "unknown".into() } else { k }, name);
    }
    if let Some(tt) = titled {
        return tt;
    }
    if let Some(hint) = hints.get(&t.id) {
        return hint.clone();
    }
    if let Some(credit) = verified_album_composer(&t.album).or_else(|| mixed_release_composer(t)) {
        return credit;
    }
    let album_named = composers_named(&t.album);
    let album_hit = if album_named.len() == 1 && !COLLECTION_ALBUM.is_match(&t.album) { Some(album_named[0].clone()) } else { None };
    let artist_named = composers_named(&t.album_artist);
    if let Some(a) = &album_hit {
        if artist_named.len() == 1 && artist_named[0].0 != a.0 {
            return artist_named[0].clone();
        }
        return a.clone();
    }
    for field in [&t.album_artist, &t.artist] {
        if let Some(n) = composers_named(field).into_iter().next() {
            return n;
        }
    }
    if album_named.len() == 1 {
        if let Some(credit) = album_composer_credit(&t.album) {
            return credit;
        }
    }
    let raw_src = if !t.album_artist.is_empty() {
        &t.album_artist
    } else if !t.artist.is_empty() {
        &t.artist
    } else {
        "未知作曲家"
    };
    let raw = raw_src.trim();
    let parts = split_artists(raw);
    let name = parts.first().cloned().unwrap_or_else(|| "未知作曲家".into());
    let k = name_key(&name);
    (if k.is_empty() { "unknown".into() } else { k }, name)
}

pub fn extract_performers(t: &MTrack, composer_key: &str) -> Vec<Credit> {
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    let tagged_keys = |credit: &str| split_artists(credit).iter().map(|s| name_key(s)).collect::<HashSet<_>>();
    let conductors = tagged_keys(&t.conductor);
    let ensembles = tagged_keys(&t.ensemble);
    for credit in [&t.artist, &t.album_artist, &t.conductor, &t.ensemble] {
        for name in split_artists(credit) {
            let k = name_key(&name);
            if k.is_empty() || !seen.insert(k.clone()) {
                continue;
            }
            let role = if conductors.contains(&k) {
                "指挥"
            } else if CLASSICAL_CHOIR.is_match(&name) {
                "合唱团"
            } else if ensembles.contains(&k) || CLASSICAL_ENSEMBLE.is_match(&name) {
                "乐团"
            } else if match_classical_composer(&name).is_some_and(|hit| hit.0 == composer_key) {
                continue;
            } else if CONDUCTOR_HINT.is_match(&name) {
                "指挥"
            } else {
                "演奏家"
            };
            out.push((k, name, role.to_string()));
        }
    }
    out
}

pub fn split_artists(credit: &str) -> Vec<String> {
    let c = credit.trim();
    if c.is_empty() {
        return vec![];
    }
    let mut names = Vec::new();
    let mut seen = HashSet::new();
    for part in ARTIST_SEP.split(c) {
        let pieces: Vec<&str> = if CJK.is_match(part) { CJK_COMMA.split(part).collect() } else { vec![part] };
        for piece in pieces {
            let cleaned = SPACES.replace_all(piece.trim(), " ").into_owned();
            if !cleaned.is_empty() {
                let k = name_key(&cleaned);
                if seen.insert(k) {
                    names.push(cleaned);
                }
            }
        }
    }
    names
}

// ------------------------------------------------------------------------------------------
// Shelf grouping & facets
// ------------------------------------------------------------------------------------------

pub type Group = (String, String, String);

/// Display equivalent catalogue spellings together without modifying source tags.
pub(crate) fn canonical_genre(raw: &str) -> String {
    let value = raw.trim();
    let label = match value.to_lowercase().as_str() {
        "alternatif et indé" | "alternative & indie" | "另类与独立" => "另类与独立",
        "asie" | "asia" | "亚洲音乐" => "亚洲音乐",
        "classique" | "classical" | "古典" => "古典",
        "bandes originales de films" | "film soundtracks" | "电影原声" => "电影原声",
        "électronique" | "electronic" | "电子" => "电子",
        "post-rock" | "post rock" | "后摇" => "后摇",
        "rock progressif" | "progressive rock" | "前卫摇滚" => "前卫摇滚",
        "musiques du monde" | "world" | "世界音乐" => "世界音乐",
        "new age" | "新世纪" => "新世纪",
        "folk" | "民谣" => "民谣",
        "divers" | "miscellaneous" | "杂项" => "杂项",
        _ => value,
    };
    label.to_string()
}

pub fn group_for(t: &MTrack, category: i64) -> Group {
    if category == 3 || category == 4 {
        return groups_for(t, category).remove(0);
    }
    let album_artist = t.album_artist.trim();
    let detail_of = || if !album_artist.is_empty() { album_artist.to_string() } else { t.artist.trim().to_string() };
    if category == 1 {
        let album_raw = t.album.trim();
        let detail = detail_of();
        if !album_raw.is_empty() {
            let dk = name_key(album_artist);
            return (format!("{}\0{dk}", name_key(album_raw)), album_raw.to_string(), detail);
        }
        let label = "未知专辑";
        return (format!("{label}\0{detail}").to_lowercase(), label.to_string(), detail);
    }
    let label = if category == 5 {
        if t.genre.trim().is_empty() { "未知流派".to_string() } else { canonical_genre(&t.genre) }
    } else if t.year.is_empty() {
        "未知年份".to_string()
    } else {
        t.year.clone()
    };
    (format!("{label}\0").to_lowercase(), label, String::new())
}

pub fn groups_for(t: &MTrack, category: i64) -> Vec<Group> {
    if category != 3 && category != 4 {
        return vec![group_for(t, category)];
    }
    let credit = if category == 3 { &t.artist } else { &t.album_artist };
    let mut names = split_artists(credit);
    if names.is_empty() {
        names = vec![if category == 3 { "未知艺人".into() } else { "未知专辑艺人".into() }];
    }
    names.into_iter().map(|n| (format!("{}\0", name_key(&n)), n, String::new())).collect()
}

pub fn in_group(t: &MTrack, group_key: &str, category: i64) -> bool {
    if category == 1 && group_key.ends_with('\0') {
        return groups_for(t, category)
            .iter()
            .any(|g| g.0 == group_key || g.0.starts_with(group_key));
    }
    groups_for(t, category).iter().any(|g| g.0 == group_key)
}

pub fn album_display_artist(members: &[&MTrack], fallback: &str) -> String {
    let mut counts: HashMap<String, usize> = HashMap::new();
    let mut labels: HashMap<String, String> = HashMap::new();
    for m in members {
        let raw = if !m.album_artist.is_empty() { m.album_artist.trim() } else { m.artist.trim() };
        if raw.is_empty() {
            continue;
        }
        let k = raw.to_lowercase();
        *counts.entry(k.clone()).or_insert(0) += 1;
        labels.entry(k).or_insert_with(|| raw.to_string());
    }
    if counts.is_empty() {
        return fallback.to_string();
    }
    let mut ranked: Vec<(&String, &usize)> = counts.iter().collect();
    ranked.sort_by(|a, b| b.1.cmp(a.1).then_with(|| a.0.cmp(b.0)));
    if ranked.len() == 1 {
        return labels[ranked[0].0].clone();
    }
    let total: usize = counts.values().sum();
    let (top_k, top_n) = ranked[0];
    if top_n * 2 >= total {
        return labels[top_k].clone();
    }
    for va in ["various artists", "群星", "合辑"] {
        if counts.contains_key(va) {
            return labels[va].clone();
        }
    }
    if ranked.len() <= 3 {
        return ranked.iter().take(2).map(|(k, _)| labels[*k].clone()).collect::<Vec<_>>().join(" / ");
    }
    format!("{} 等 {} 位艺人", labels[top_k], ranked.len())
}

/// Return explicit country/region if set, otherwise infer a clean region bucket.
pub fn infer_region(t: &MTrack) -> String {
    let explicit = text::cslice_to(t.country_explicit.trim(), 64).trim().to_string();
    if !explicit.is_empty() {
        return explicit;
    }
    let genre = t.genre.trim();
    if !genre.is_empty() {
        for (re, label) in REGION_GENRE_RULES.iter() {
            if re.is_match(genre) {
                return label.to_string();
            }
        }
    }
    let artist_part = format!("{} {}", t.album_artist, t.artist).trim().to_string();
    let album_part = t.album.trim();
    let title_part = t.title.trim();
    let credit_text = format!("{artist_part} {album_part}").trim().to_string();
    for (re, label) in REGION_CREDIT_RULES.iter() {
        if re.is_match(&credit_text) {
            return label.to_string();
        }
    }
    if HIRAGANA.is_match(title_part) {
        return "日本".into();
    }
    if HANGUL.is_match(title_part) {
        return "韩国".into();
    }
    if CYRILLIC.is_match(title_part) {
        return "俄语/东欧".into();
    }
    if NORDIC_CHAR.is_match(&credit_text) {
        return "北欧".into();
    }
    if CJK_HAN.is_match(&artist_part) || CJK_HAN.is_match(album_part) || CJK_HAN.is_match(title_part) {
        return "华语/中国".into();
    }
    if LATIN_CHAR.is_match(&artist_part) || LATIN_CHAR.is_match(album_part) || LATIN_CHAR.is_match(title_part) {
        return "欧美/国际".into();
    }
    String::new()
}

pub fn album_dominant_field(members: &[&MTrack], field: fn(&MTrack) -> &str) -> String {
    let mut order: Vec<String> = Vec::new();
    let mut counts: HashMap<String, usize> = HashMap::new();
    let mut labels: HashMap<String, String> = HashMap::new();
    for m in members {
        let v = field(m).trim();
        if v.is_empty() {
            continue;
        }
        let k = v.to_lowercase();
        if !counts.contains_key(&k) {
            order.push(k.clone());
        }
        *counts.entry(k.clone()).or_insert(0) += 1;
        labels.entry(k).or_insert_with(|| v.to_string());
    }
    // max() keeps the first maximal element in insertion order.
    let mut best: Option<(&String, (usize, i64))> = None;
    for k in order.iter() {
        let score = (counts[k], -(clen(k) as i64));
        if best.map(|b| score > b.1).unwrap_or(true) {
            best = Some((k, score));
        }
    }
    best.map(|b| labels[b.0].clone()).unwrap_or_default()
}

pub fn decade_of_year(year: &str) -> String {
    let Some(m) = YEAR_4.captures(year) else { return String::new() };
    let yr: i64 = m[1].parse().unwrap_or(0);
    if yr < 1970 {
        return "1960s及以前".into();
    }
    format!("{}s", (yr / 10) * 10)
}

/// Per-track keys are immutable for a given normalized track. The local mirror keeps
/// them across uploads so regrouping in source order never repeats credit splitting,
/// album normalization, translation, date parsing or classical detection.
pub(super) struct TrackFacets {
    pub album: String,
    pub standard: bool,
    pub hi_res: bool,
    genre: String,
    genre_label: String,
    country: String,
    artists: Vec<ArtistFacet>,
    decade: String,
}

struct ArtistFacet {
    key: String,
    name: String,
    label: String,
    orig: String,
}

impl TrackFacets {
    pub fn new(t: &MTrack) -> Self {
        let mut row = Self {
            album: group_for(t, 1).0,
            standard: !is_classical(t),
            hi_res: false,
            genre: String::new(),
            genre_label: String::new(),
            country: String::new(),
            artists: Vec::new(),
            decade: String::new(),
        };
        if !row.standard {
            return row;
        }
        row.hi_res = super::is_hi_res(t);
        row.genre_label = canonical_genre(&t.genre);
        row.genre = row.genre_label.to_lowercase();
        row.country = t.country.trim().to_lowercase();
        row.decade = decade_of_year(&t.year);
        let credit = if !t.album_artist.is_empty() { t.album_artist.trim() } else { t.artist.trim() };
        let names = split_artists(credit);
        let origs = if t.orig_credit.is_empty() { vec![] } else { split_artists(t.orig_credit.trim()) };
        let aligned = origs.len() == names.len();
        for (i, name) in names.into_iter().enumerate() {
            let key = name_key(&name);
            if key.is_empty() || row.artists.iter().any(|a| a.key == key) {
                continue;
            }
            // Credits translated as a whole may split differently. In that case index
            // the complete original credit for each contributing artist.
            let orig = if aligned { origs[i].clone() } else { t.orig_credit.trim().to_string() };
            let label = labels::display_credit(&name);
            row.artists.push(ArtistFacet { key, name, label, orig });
        }
        row
    }
}

/// Count facets in source order. The first spelling of a name wins, even after a
/// source reorder, and each album is counted once per genre and country.
pub(super) fn aggregate_facets<'a>(rows: impl Iterator<Item = (&'a MTrack, &'a TrackFacets)>) -> (usize, Value) {
    #[derive(Default)]
    struct Counter<'a> {
        items: HashMap<&'a str, (&'a str, usize, HashSet<&'a str>)>,
    }
    impl<'a> Counter<'a> {
        fn add(&mut self, key: &'a str, label: &'a str, album: &'a str) {
            let (_, count, albums) = self.items.entry(key).or_insert_with(|| (label, 0, HashSet::new()));
            *count += 1;
            albums.insert(album);
        }

        fn ranked(self, limit: usize) -> Vec<Value> {
            let mut items: Vec<_> = self.items.into_iter().collect();
            items.sort_unstable_by(|(ka, (_, na, _)), (kb, (_, nb, _))| nb.cmp(na).then_with(|| ka.cmp(kb)));
            items.into_iter().take(limit).map(|(_, (label, count, albums))| {
                json!({"value": label, "label": label, "count": count, "albums": albums.len()})
            }).collect()
        }
    }
    let mut albums = HashSet::new();
    let mut genres = Counter::default();
    let mut countries = Counter::default();
    let mut empty_genre = 0usize;
    let mut hi_res = 0usize;
    let mut artist_idx = HashMap::new();
    let mut artists: Vec<(&ArtistFacet, usize, Vec<&str>)> = Vec::new();
    let mut decades: HashMap<&str, usize> = HashMap::new();
    for (t, row) in rows {
        albums.insert(&row.album);
        if !row.standard {
            continue;
        }
        hi_res += usize::from(row.hi_res);
        if row.genre.is_empty() {
            empty_genre += 1;
        } else {
            genres.add(&row.genre, &row.genre_label, &row.album);
        }
        if !row.country.is_empty() {
            countries.add(&row.country, t.country.trim(), &row.album);
        }
        for artist in &row.artists {
            let i = *artist_idx.entry(&artist.key).or_insert_with(|| {
                artists.push((artist, 0, Vec::new()));
                artists.len() - 1
            });
            let (_, count, orig) = &mut artists[i];
            *count += 1;
            if !artist.orig.is_empty() && !orig.contains(&artist.orig.as_str()) {
                orig.push(&artist.orig);
            }
        }
        if !row.decade.is_empty() {
            *decades.entry(&row.decade).or_default() += 1;
        }
    }
    let mut genres_out = genres.ranked(200);
    if empty_genre > 0 {
        genres_out.push(json!({"value": "__empty__", "label": "未分类流派", "count": empty_genre, "albums": 0}));
    }
    let countries_out = countries.ranked(60);
    artists.sort_by_cached_key(|(a, n, _)| (std::cmp::Reverse(*n), a.label.to_lowercase()));
    let artists_out: Vec<Value> = artists.into_iter().take(1000).map(|(a, count, orig)| {
        let search = format!("{} {} {}", a.name, a.label, orig.join(" ")).trim_end().to_lowercase();
        json!({"value": a.name, "label": a.label, "search": search, "count": count})
    }).collect();
    let decades_out: Vec<Value> = ["2020s", "2010s", "2000s", "1990s", "1980s", "1970s", "1960s及以前"]
        .iter()
        .filter(|d| decades.get(**d).copied().unwrap_or(0) > 0)
        .map(|d| json!({"value": d, "label": d, "count": decades[*d]}))
        .collect();
    (albums.len(), json!({"genres": genres_out, "countries": countries_out, "artists": artists_out,
                         "decades": decades_out, "hiResCount": hi_res}))
}

/// Precompute genre/country/artist/decade facet counts across standard (non-classical) tracks.
pub fn build_local_facets(tracks: &[std::sync::Arc<MTrack>]) -> Value {
    let rows: Vec<_> = tracks.iter().map(|t| TrackFacets::new(t)).collect();
    let (_, mut facets) = aggregate_facets(tracks.iter().map(|t| t.as_ref()).zip(rows.iter()));
    facets.as_object_mut().unwrap().remove("hiResCount");
    facets
}

#[cfg(test)]
mod classical_credit_tests {
    use super::*;

    #[test]
    fn name_variants_resolve_without_matching_field_as_a_common_word() {
        for (key, years, aliases) in [
            ("field", "1782–1837", ["John Field", "约翰·菲尔德", "Field, John"]),
            ("bruch", "1838–1920", ["Max Bruch", "马克斯·布鲁赫", "Bruch, Max"]),
            ("dvorak", "1841–1904", ["Antonín Dvorák", "Dvořák", "Dvorak"]),
            ("tchaikovsky", "1840–1893", ["Pyotr Illitch Tchaïkovski", "Tchaikovski", "Tchaikovsky"]),
            ("shostakovich", "1906–1975", ["Dimitri Shostakovitch", "Shostakovich", "肖斯塔科维奇"]),
            ("tormis", "1930–2017", ["Veljo Tormis", "Tormis", "托尔米斯"]),
            ("saint-saens", "1835–1921", ["Saint-Saëns", "Saint-Saens", "圣-桑"]),
        ] {
            for alias in aliases {
                let track = MTrack { composer: alias.into(), ..Default::default() };
                let (found, name) = extract_composer(&track, &Hints::new());
                assert_eq!(found, key, "{alias}");
                assert_eq!(composer_era_years(&found, &name).1, years);
                assert_eq!(match_classical_composer(alias).unwrap().0, key, "{alias}");
            }
        }
        for text in ["Field Recordings", "Ian Bousfield", "Academy of St Martin in the Fields", "John Fielding", "Max Bruchner"] {
            assert!(match_classical_composer(text).is_none(), "{text}");
            assert!(composers_named(text).is_empty(), "{text}");
        }
        assert!(!is_classical(&MTrack { title: "Field Recordings".into(), classical: -1, ..Default::default() }));
    }

    #[test]
    fn verified_releases_supply_only_missing_composers() {
        for (album, artist, key) in [
            ("Grace: The Music of Michael Tilson Thomas", "Bay Brass", "tilson_thomas"),
            ("Rubinstein Collection, Vol. 49: Chopin: Nocturnes", "Arthur Rubinstein", "chopin"),
            ("Dvorák in Prague: A Celebration", "Seiji Ozawa", "dvorak"),
            ("Dvořák in Prague: A Celebration (Remastered)", "Rudolf Firkusny", "dvorak"),
            ("Dvorák: Piano Trios", "Emanuel Ax", "dvorak"),
        ] {
            let mut t = MTrack { album: album.into(), artist: artist.into(), classical: -1, ..Default::default() };
            assert!(is_classical(&t));
            assert_eq!(extract_composer(&t, &Hints::new()).0, key);
            t.composer = "Caroline Shaw".into();
            assert_eq!(extract_composer(&t, &Hints::new()).0, "caroline shaw");
            t.composer = "Mozart".into();
            assert_eq!(extract_composer(&t, &Hints::new()).0, "mozart");
        }
        let mut t = MTrack { artist: "Michael Tilson Thomas".into(), album: "Mahler: Symphony No. 7".into(), ..Default::default() };
        assert_eq!(extract_composer(&t, &Hints::new()).0, "mahler");
        t.album = "Dvorák: Cello Concerto / Tchaikovsky: Variations on a Rococo Theme".into();
        t.composer = "Tchaikovsky".into();
        assert_eq!(extract_composer(&t, &Hints::new()).0, "tchaikovsky");
        t.composer.clear();
        assert_ne!(extract_composer(&t, &Hints::new()).0, "dvorak");
        assert!(verified_album_composer("Rubinstein Collection, Vol. 48: Chopin: Nocturnes").is_none());
        assert!(verified_album_composer("Grace: The Music of Michael Tilson Thomas & Friends").is_none());
    }

    #[test]
    fn tartini_does_not_inherit_the_mozart_sonata_number() {
        let contaminated = format!("{DEVILS_TRILL}, K. 454");
        let (work, _) = parse_work_movement("II. Allegro", TARTINI_MOZART, &contaminated, "II. Allegro", "");
        assert_eq!(work, format!("{DEVILS_TRILL}, B. g5"));
        assert!(!album_names_one_work(TARTINI_MOZART));
        let mozart = "Violin Sonata in B-Flat Major, K. 454";
        assert_eq!(adopt_album_catalogue(mozart, "", TARTINI_MOZART).0, mozart);
        assert_eq!(adopt_album_catalogue(&contaminated, "", "Other album").0, contaminated);
    }

    #[test]
    fn mixed_album_keeps_tormis_overture_out_of_shostakovich_tenth() {
        let symphony = "Shostakovich: Symphony No. 10 in E Minor, Op. 93";
        let overture = "Tormis: Overture No. 2";
        let album = format!("{symphony} & {overture}");
        let tracks: Vec<MTrack> = ["I. Moderato", "II. Allegro", "III. Allegretto", "IV. Andante - Allegro", ""]
            .iter().enumerate().map(|(i, movement)| MTrack {
                id: i as i64 + 1,
                track_number: i as i64 + 1,
                album: album.clone(),
                artist: "Cincinnati Symphony Orchestra".into(),
                title: if movement.is_empty() { overture.into() } else { format!("{symphony}: {movement}") },
                ..Default::default()
            }).collect();
        let refs: Vec<_> = tracks.iter().collect();
        let mut hints = Hints::new();
        let resolved = resolve_classical_identities(&refs, &mut hints);
        for id in 1..=4 {
            assert_eq!(resolved[&id].key, "shostakovich::cat:op93");
        }
        assert_eq!(resolved[&5].work, "Overture No. 2");
        assert_eq!(resolved[&5].key, "tormis::title:overture no 2");
        assert_eq!(extract_composer(&tracks[4], &hints).0, "tormis");
        assert!(movement_head("Overture No. 2").is_none());
        assert!(movement_head("Overture").is_some());
    }

    #[test]
    fn catalogue_adoption_distinguishes_composer_credits_from_title_punctuation() {
        for separator in [" & ", " / ", " - ", "; "] {
            let album = format!("Mozart: Requiem K. 626{separator}Bach: Cantata");
            assert!(!album_names_one_work(&album));
            assert_eq!(adopt_album_catalogue("Cantata", "", &album).0, "Cantata");
        }
        let single = "Bach: Prelude & Fugue in C Major, BWV 846";
        assert_eq!(adopt_album_catalogue("Prelude", "", single).0, "Prelude & Fugue in C Major, BWV 846");
    }

    #[test]
    fn mixed_releases_use_only_the_verified_catalogue_numbers() {
        let piano = "Liszt: Sonata in B Minor, Schumann: Kreisleriana, Arabesque";
        let cello = "Rachmaninoff & Prokofiev: Cello Sonatas";
        for (album, title, key) in [
            (piano, "《钢琴奏鸣曲》b小调 S. 178", "liszt"),
            (piano, "Kreisleriana, Op. 16, No. 2", "schumann"),
            (piano, "Arabesque in C Major, Op. 18 (Leicht und zart)", "schumann"),
            (cello, "Cello Sonata in G minor, Op. 19: II. Allegro", "rachmaninoff"),
            (cello, "《大提琴奏鸣曲》C大调 Op.119", "prokofiev"),
        ] {
            let mut track = MTrack {
                title: title.into(), album: album.into(), artist: if album == piano { "陈萨" } else { "Emanuel Ax" }.into(),
                ..Default::default()
            };
            assert_eq!(extract_composer(&track, &Hints::new()).0, key);
            track.work = title.into();
            track.title = "II. Andante".into();
            assert_eq!(extract_composer(&track, &Hints::new()).0, key);
            track.composer = "Clara Wieck".into();
            assert_eq!(extract_composer(&track, &Hints::new()).0, "clara wieck");
        }
        for (album, work, title) in [
            (cello, "Sonata, Op. 19", "Sonata, Op. 119"),
            (cello, "", "Op. 190"),
            (cello, "", "Op. 19a"),
            (piano, "", "Op. 19"),
            ("Other album", "S. 178", "Andante"),
        ] {
            let track = MTrack { album: album.into(), work: work.into(), title: title.into(), ..Default::default() };
            assert!(mixed_release_composer(&track).is_none());
        }
    }

    #[test]
    fn explicit_roles_override_guessing_and_keep_original_artist_keys() {
        let t = MTrack {
            artist: "Emanuel Ax / Alex Doe / Aurora / Phoenix Chorale / Hans Graf / Seiji Ozawa".into(),
            conductor: "Alex Doe".into(), ensemble: "Aurora / Phoenix Chorale".into(), ..Default::default()
        };
        let credits = extract_performers(&t, "mozart");
        let roles: Vec<_> = credits.iter().map(|(k, _, r)| (k.as_str(), r.as_str())).collect();
        assert_eq!(roles, [
            ("emanuel ax", "演奏家"), ("alex doe", "指挥"), ("aurora", "乐团"),
            ("phoenix chorale", "合唱团"), ("hans graf", "指挥"), ("seiji ozawa", "指挥"),
        ]);
        assert_eq!(display_performer("Emanuel Ax"), "艾克斯 · Emanuel Ax");
        assert_eq!(display_performer("Seiji Ozawa"), "小泽征尔 · Seiji Ozawa");
    }

    #[test]
    fn opera_act_scene_umlaut_keys_and_expanded_composers() {
        // Opera Act + Scene must not leak ". Scene I" into work title
        let (w1, p1) = parse_work_movement(
            "Giulio Cesare, HWV 17, Act I. Scene I: Coro \"Viva il nostro alcide\"",
            "Handel: Giulio Cesare",
            "",
            "",
            "Handel",
        );
        assert_eq!(w1, "Giulio Cesare, HWV 17");
        assert_eq!(p1, "Coro \"Viva il nostro alcide\"");

        let (w2, p2) = parse_work_movement(
            "Giulio Cesare, HWV 17, Act I. Scene I, II & III: Recitativo",
            "Handel: Giulio Cesare",
            "",
            "",
            "Handel",
        );
        assert_eq!(w2, "Giulio Cesare, HWV 17");
        assert_eq!(p2, "Recitativo");

        // German umlauts fold cleanly into ASCII letters instead of dropping to spaces
        assert_eq!(work_key("wagner", "Götterdämmerung", "", 0, false), "wagner::title:gotterdammerung");
        assert_eq!(work_key("wagner", "Die Walküre", "", 0, false), "wagner::title:die walkure");

        // Expanded composer aliases & era mappings (Johann Strauss II does not collide with Richard Strauss)
        assert_eq!(match_classical_composer("Modeste Moussorgski").unwrap().0, "mussorgsky");
        assert_eq!(match_classical_composer("Johann Strauss II").unwrap().0, "johann_strauss_ii");
        assert_eq!(match_classical_composer("Richard Strauss").unwrap().0, "strauss");
        assert_eq!(match_classical_composer("Johann Pachelbel").unwrap().0, "pachelbel");
        assert_eq!(composer_era_years("pachelbel", "Johann Pachelbel").0, "巴洛克");
        assert_eq!(composer_era_years("johann_strauss_ii", "Johann Strauss II").0, "浪漫主义");
        assert_eq!(composer_era_years("", "Ólafur Arnalds").0, "印象与现代");
    }
}
