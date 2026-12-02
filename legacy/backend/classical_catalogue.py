"""Chinese display names for classical works.

The catalogue is consulted by description (composer and the wording already
parsed from tags). It never rewrites files, track titles, or work keys.
"""
import re
import unicodedata


def _fold(text):
    folded = unicodedata.normalize("NFKD", text or "")
    return "".join(ch for ch in folded if not unicodedata.combining(ch)).lower()


_CATALOGUE = re.compile(
    r"(?i)\b(Op(?:us|\.)?\s*\d+[a-z]?(?:\s*,?\s*No\.?\s*\d+)?"
    r"|BWV\s*\d+[a-z]?|KV?\.?\s*\d+[a-z]?|RV\s*\d+[a-z]?|HWV\s*\d+[a-z]?|WWV\s*\d+[a-z]?"
    r"|WoO\s*\d+[a-z]?|H\.\s*\d+|S\.\s*\d{2,4}|D\.\s*\d{2,4}|[LM]\.\s*\d+|JB\s*\d+|TrV\s*\d+)\b"
)
_KEY = re.compile(
    r"(?i)\b([A-G])(?:\s*-\s*|\s+)?(flat|sharp)?\s*(major|minor)\b"
)
_NUMBER = re.compile(r"(?i)\b(?:no\.?|nr\.?)\s*(\d+)\b")
_BOOK = re.compile(r"(?i)\bbook\s*(\d+)\b")
_ORDINAL = re.compile(r"·\s*第(\d+)部\s*$")
_INDEX = re.compile(
    r"^(?:[IVXLCDM]{1,6}\s*[.、]\s*|第\s*(?:[一二三四五六七八九十]{1,3}|\d{1,2})\s*乐章\s*)",
    re.IGNORECASE,
)
_PAIR = re.compile(
    r"^((?:menuet|minuet|menuetto|bourree|bouree|gavotte|courante|corrente|allemande|sarabande|gigue|giga)s?)"
    r"\s+([0-9]+|i{1,3}|iv|vi{0,3})\.?\s+(?:and|&)\s+([0-9]+|i{1,3}|iv|vi{0,3})\.?$"
)

# Canonical names keyed by composer and catalogue code. The description still
# has to contain that code; nothing here invents a number the tags do not have.
_CANON = {
    ("bach", "bwv988"): "《哥德堡变奏曲》BWV 988",
    ("bach", "bwv232"): "《b小调弥撒》BWV 232",
    ("bach", "bwv1007"): "《无伴奏大提琴组曲》第1首 G大调 BWV 1007",
    ("bach", "bwv1008"): "《无伴奏大提琴组曲》第2首 d小调 BWV 1008",
    ("bach", "bwv1009"): "《无伴奏大提琴组曲》第3首 C大调 BWV 1009",
    ("bach", "bwv1010"): "《无伴奏大提琴组曲》第4首 降E大调 BWV 1010",
    ("bach", "bwv1011"): "《无伴奏大提琴组曲》第5首 c小调 BWV 1011",
    ("bach", "bwv1012"): "《无伴奏大提琴组曲》第6首 D大调 BWV 1012",
    ("vivaldi", "rv269"): "《四季·春》RV 269",
    ("vivaldi", "rv315"): "《四季·夏》RV 315",
    ("vivaldi", "rv293"): "《四季·秋》RV 293",
    ("vivaldi", "rv297"): "《四季·冬》RV 297",
}

_NICKNAMES = (
    (re.compile(r"well[-\s]?tempered clavier"), "平均律键盘曲集"),
    (re.compile(r"goldberg variations"), "哥德堡变奏曲"),
    (re.compile(r"brandenburg concerto"), "勃兰登堡协奏曲"),
    (re.compile(r"(?:the )?art of (?:the )?fugue|die kunst der fuge"), "赋格的艺术"),
    (re.compile(r"musical offering|musikalisches opfer"), "音乐的奉献"),
    (re.compile(r"butterfly lovers"), "梁祝"),
    (re.compile(r"turandot"), "图兰朵"),
    (re.compile(r"also sprach zarathustra"), "查拉图斯特拉如是说"),
    (re.compile(r"till eulenspiegel"), "蒂尔的恶作剧"),
    (re.compile(r"\bdon juan\b"), "唐璜"),
    (re.compile(r"\bsalome\b"), "莎乐美"),
    (re.compile(r"ma vlast"), "我的祖国"),
    (re.compile(r"kreisleriana"), "克莱斯勒偶记"),
    (re.compile(r"\bcarnaval\b"), "狂欢节"),
    (re.compile(r"swan lake"), "天鹅湖"),
    (re.compile(r"sleeping beauty"), "睡美人"),
    (re.compile(r"gaspard de la nuit"), "夜之幽灵"),
    (re.compile(r"midsummer night"), "仲夏夜之梦"),
    (re.compile(r"symphonie fantastique"), "幻想交响曲"),
    (re.compile(r"annees de pelerinage"), "旅行岁月"),
    (re.compile(r"\bfinlandia\b"), "芬兰颂"),
    (re.compile(r"turangalila"), "图伦加利拉交响曲"),
    (re.compile(r"missa solemnis"), "庄严弥撒"),
    (re.compile(r"das rheingold"), "莱茵的黄金"),
    (re.compile(r"die walkure"), "女武神"),
    (re.compile(r"\bsiegfried\b"), "齐格弗里德"),
    (re.compile(r"gotterdammerung"), "众神的黄昏"),
    (re.compile(r"les sylphides"), "仙女们"),
    (re.compile(r"wanderer"), "流浪者幻想曲"),
    (re.compile(r"thais"), "冥想曲"),
    (re.compile(r"zigeunerweisen"), "吉普赛之歌"),
    (re.compile(r"tashkurgan"), "阳光照耀着塔什库尔干"),
    (re.compile(r"moments musicaux"), "音乐瞬间"),
    (re.compile(r"images for orchestra|\bimages pour orchestre\b"), "管弦乐意象"),
    (re.compile(r"boutique fantasque"), "奇妙的玩具店"),
    (re.compile(r"\bcopp[eé]lia\b"), "葛蓓莉亚"),
    (re.compile(r"\bgiselle\b"), "吉赛尔"),
    (re.compile(r"lerchenmusik"), "云雀音乐"),
    (re.compile(r"szeroka woda"), "宽阔的河"),
    (re.compile(r"land of winter"), "冬日之地"),
    (re.compile(r"new four seasons|vivaldi recomposed"), "新四季"),
    (re.compile(r"\beroica\b|\bh[eé]ro[iï]que\b"), "英雄交响曲"),
    (re.compile(r"\bpastoral\b"), "田园交响曲"),
    (re.compile(r"\bchoral\b"), "合唱交响曲"),
    (re.compile(r"path[eé]tique"), "悲怆交响曲"),
    (re.compile(r"winter daydreams|winter dreams|winter reveries"), "冬日的梦"),
    (re.compile(r"little russian"), "小俄罗斯交响曲"),
    (re.compile(r"\bpolish\b"), "波兰交响曲"),
    (re.compile(r"marche slave|slavonic march|slawischer marsch"), "斯拉夫进行曲"),
    (re.compile(r"capriccio italien|capriccio italian"), "意大利随想曲"),
    (re.compile(r"\bhamlet\b"), "哈姆雷特"),
)

_FORMS = (
    ("symphonie", "交响曲"),
    ("symphony", "交响曲"),
    ("concerto", "协奏曲"),
    ("sonatine", "小奏鸣曲"),
    ("sonata", "奏鸣曲"),
    ("partita", "帕蒂塔"),
    ("suite", "组曲"),
    ("mass", "弥撒"),
    ("requiem", "安魂曲"),
    ("variation", "变奏曲"),
    ("quartet", "四重奏"),
    ("quintet", "五重奏"),
    ("trio", "三重奏"),
    ("rondo", "回旋曲"),
    ("nocturne", "夜曲"),
    ("etude", "练习曲"),
    ("waltz", "圆舞曲"),
    ("mazurka", "玛祖卡"),
    ("impromptu", "即兴曲"),
    ("polonaise", "波洛奈兹"),
    ("ballade", "叙事曲"),
    ("prelude", "前奏曲"),
    ("fugue", "赋格"),
    ("toccata", "托卡塔"),
    ("cantata", "康塔塔"),
    ("oratorio", "清唱剧"),
    ("opera", "歌剧"),
    ("serenade", "小夜曲"),
    ("overture", "序曲"),
    ("adagio", "柔板"),
)
_INSTRUMENTS = (
    ("violin", "小提琴"),
    ("cello", "大提琴"),
    ("viola", "中提琴"),
    ("piano", "钢琴"),
    ("harpsichord", "羽管键琴"),
    ("flute", "长笛"),
    ("oboe", "双簧管"),
    ("clarinet", "单簧管"),
    ("trumpet", "小号"),
    ("organ", "管风琴"),
    ("guitar", "吉他"),
    ("string", "弦乐"),
)
_DANCES = {
    "prelude": "前奏曲",
    "preludio": "前奏曲",
    "praeludium": "前奏曲",
    "allemande": "阿勒曼德",
    "courante": "库朗特",
    "corrente": "库朗特",
    "sarabande": "萨拉班德",
    "menuet": "小步舞曲",
    "minuet": "小步舞曲",
    "menuetto": "小步舞曲",
    "bourree": "布列",
    "bouree": "布列",
    "gavotte": "加沃特",
    "gigue": "吉格",
    "giga": "吉格",
    "aria": "咏叹调",
    "fugue": "赋格",
    "fuga": "赋格",
    "chaconne": "恰空",
    "passacaglia": "帕萨卡利亚",
    "toccata": "托卡塔",
}
_TEMPOS = (
    ("prestissimo", "最急板"),
    ("allegro", "快板"),
    ("andantino", "小行板"),
    ("andante", "行板"),
    ("adagio", "柔板"),
    ("larghetto", "小广板"),
    ("largo", "广板"),
    ("presto", "急板"),
    ("moderato", "中板"),
    ("vivace", "活板"),
    ("grave", "庄板"),
    ("lento", "慢板"),
    ("scherzo", "谐谑曲"),
    ("rondo", "回旋曲"),
    ("finale", "终曲"),
    ("maestoso", "庄严"),
    ("capriccio", "随想"),
)
_BOOKS = "一二三四五六七八九十"
_ROMAN = {"1": "I", "2": "II", "3": "III", "4": "IV", "5": "V", "6": "VI"}


def display_work(composer_key, title):
    """Chinese work title for a description that has already been grouped."""
    text = (title or "").strip()
    if not text:
        return text
    code = _code(text)
    if code:
        canon = _CANON.get(((composer_key or "").lower(), code[0]))
        if canon:
            return canon
    named = _nickname(text)
    folded_title = _fold(text)
    if re.search(r"\bprelude\b", folded_title) and re.search(r"\b(fugue|fuga)\b", folded_title):
        piece = _piece("前奏曲与赋格", text)
        return f"《{piece}》" if piece else text
    if named and named[0] == "平均律键盘曲集" and not _code(text):
        book = _BOOK.search(text)
        if book:
            return f"《平均律键盘曲集》第{_book_label(book.group(1))}册"
        return "《平均律键盘曲集》"
    built = _structural(text, named[0] if named else "")
    if built:
        return built
    if named:
        return f"《{named[0]}》{named[1]}".strip()
    return text


def display_movement(label):
    """Chinese movement line. Unknown wording stays as written on the file."""
    raw = (label or "").strip()
    if not raw:
        return raw
    body = _INDEX.sub("", raw).strip()
    folded = _fold(body)
    pair = _PAIR.match(folded)
    if pair:
        dance = pair.group(1)
        if dance not in _DANCES and dance.endswith("s"):
            dance = dance[:-1]
        return f"{_DANCES[dance]} {_roman(pair.group(2))} 与 {_roman(pair.group(3))}"
    if re.search(r"\bprelude\b", folded) and re.search(r"\b(fugue|fuga)\b", folded):
        return _piece("前奏曲与赋格", body)
    variation = re.match(r"^(?:variation|variatio)\s*(\d+)\b", folded)
    if variation:
        return f"变奏 {variation.group(1)}"
    if folded == "aria":
        return "咏叹调"
    if folded.startswith("aria da capo"):
        return "咏叹调（返始）"
    word = folded.split(" ", 1)[0] if folded else ""
    if word in _DANCES and not _CATALOGUE.search(body) and not _KEY.search(body):
        return _DANCES[word]
    tempo = _tempo_phrase(body)
    if tempo:
        return tempo
    if _CATALOGUE.search(body) or _KEY.search(body):
        piece = _structural(body, "")
        if piece:
            return piece.replace("《", "").replace("》", "")
    return raw


def _code(title):
    match = _CATALOGUE.search(title or "")
    if not match:
        return None
    display = re.sub(r"\s+", " ", match.group(1).strip())
    norm = re.sub(r"[\s.]", "", display.lower()).replace(",", "")
    if norm.startswith("kv") and len(norm) > 2 and norm[2].isdigit():
        norm = "k" + norm[2:]
    if norm.startswith("opus") and len(norm) > 4 and norm[4].isdigit():
        norm = "op" + norm[4:]
        display = re.sub(r"(?i)^opus", "Op.", display)
    return norm, _pretty(display)


def _pretty(code):
    code = re.sub(r"(?i)^bwv\s*", "BWV ", code)
    code = re.sub(r"(?i)^hwv\s*", "HWV ", code)
    code = re.sub(r"(?i)^rv\s*", "RV ", code)
    code = re.sub(r"(?i)^woo\s*", "WoO ", code)
    code = re.sub(r"(?i)^kv\.?\s*", "K. ", code)
    code = re.sub(r"(?i)^k\.?\s*", "K. ", code)
    code = re.sub(r"(?i)^op\.?\s*", "Op. ", code)
    code = re.sub(r"(?i)^wwv\s*", "WWV ", code)
    code = re.sub(r"(?i)^jb\s*", "JB ", code)
    code = re.sub(r"(?i)^trv\s*", "TrV ", code)
    code = re.sub(r"(?i)^([sdlmh])\.\s*", lambda match: match.group(1).upper() + ". ", code)
    return re.sub(r"\s+", " ", code).strip()


def _nickname(title):
    folded = _fold(title)
    for pattern, name in _NICKNAMES:
        if pattern.search(folded):
            code = _code(title)
            return name, (code[1] if code else "")
    return None


def _structural(title, nickname):
    ordinal = _ORDINAL.search(title)
    body = _ORDINAL.sub("", title).strip()
    folded = _fold(body)
    form = ""
    if re.search(r"sinfonia\s+concertante", folded):
        form = "交响协奏曲"
    if not form:
        for word, label in _FORMS:
            if re.search(rf"\b{word}s?\b", folded):
                form = label
                break
    if nickname:
        form = nickname
    if not form:
        return None
    instrument = []
    for word, label in _INSTRUMENTS:
        if re.search(rf"\b{word}s?\b", folded) and label not in instrument:
            instrument.append(label)
    instrument = "与".join(instrument[:3])
    solo = bool(re.search(r"unaccompanied|for solo|\bsolo\b", folded))
    key = _key(body)
    number = _NUMBER.search(body)
    code = _code(body)
    if solo and form == "组曲":
        name = f"无伴奏{instrument}{form}"
    elif form in _NICK_NAMES:
        name = form
    else:
        name = f"{instrument}{form}"
    if form in ("弥撒", "安魂曲") and key and not number:
        head = f"《{key}{form}》"
        key = ""
    else:
        head = f"《{name}》"
    if number:
        head += f"第{number.group(1)}首"
    elif ordinal:
        head += f"第{ordinal.group(1)}部"
    else:
        book = _BOOK.search(body)
        if book:
            head += f"第{_book_label(book.group(1))}册"
    tail = " ".join(part for part in (key, code[1] if code else "") if part)
    if not tail:
        return head
    if head.endswith("》"):
        return f"{head}{tail}"
    return f"{head} {tail}"


_NICK_NAMES = {name for _, name in _NICKNAMES}


def _key(title):
    match = _KEY.search(title or "")
    if not match:
        return ""
    letter, accidental, mode = match.group(1), match.group(2), match.group(3)
    prefix = "降" if accidental and accidental.lower().startswith("f") else ("升" if accidental else "")
    if mode.lower().startswith("maj"):
        return f"{prefix}{letter.upper()}大调"
    return f"{prefix}{letter.lower()}小调"


def _book_label(number):
    value = int(number)
    if 1 <= value <= len(_BOOKS):
        return _BOOKS[value - 1]
    return str(value)


def _roman(token):
    token = token.upper()
    return _ROMAN.get(token, token)


def _piece(name, body):
    number = _NUMBER.search(body)
    key = _key(body)
    code = _code(body)
    head = name + (f"第{number.group(1)}首" if number else "")
    tail = " ".join(part for part in (key, code[1] if code else "") if part)
    return f"{head} {tail}".strip()


def _tempo_phrase(body):
    parts = re.split(r"\s+[-–—]\s+", body)
    translated = [_tempo_segment(part) for part in parts]
    if not any(translated):
        return None
    return " - ".join(item if item else part.strip() for item, part in zip(translated, parts))


def _tempo_segment(segment):
    folded = _fold(segment)
    if re.search(r"\bscherzo\b", folded) and re.search(r"\ballegro\b", folded):
        return "谐谑曲（快板）"
    base = ""
    for word, label in _TEMPOS:
        if re.search(rf"\b{word}\b", folded):
            base = label
            break
    if not base:
        return None
    if "pastorale" in folded and base == "快板":
        return "田园快板"
    if "non molto" in folded:
        return f"不太快的{base}" if base == "快板" else f"不太{base}"
    if re.search(r"\bmolto\b", folded):
        return f"甚{base}"
    if "con brio" in folded:
        return f"有活力的{base}"
    if "con moto" in folded:
        return f"稍快的{base}"
    return base
